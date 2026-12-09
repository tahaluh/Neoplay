package com.miofeather.neoplay.writer.rolling

import com.google.gson.Gson
import com.miofeather.neoplay.ServerReplay
import com.miofeather.neoplay.recorder.ReplayRecorder
import com.miofeather.neoplay.util.DateTimeUtils
import com.miofeather.neoplay.util.FileUtils
import com.miofeather.neoplay.writer.ReplayWriter
import com.miofeather.neoplay.writer.ReplayWriter.Companion.encodePacket
import com.replaymod.replaystudio.replay.ReplayMetaData
import io.netty.buffer.Unpooled
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import net.minecraft.DetectedVersion
import net.minecraft.SharedConstants
import net.minecraft.network.FriendlyByteBuf
import net.minecraft.network.ProtocolInfo
import net.minecraft.network.protocol.Packet
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket
import net.minecraft.world.entity.EntityType
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import kotlin.io.path.name
import kotlin.io.path.fileSize

/** Opt-in memory-only MCPR recorder. Saves only requested clips; ordinary encodings are unchanged. */
class RollingReplayWriter(override val recorder: ReplayRecorder, override val path: Path) : ReplayWriter {
    private val config = ServerReplay.config.rollingBuffer.also { it.validate() }
    private val buffer = RollingPacketBuffer(config.seconds * 1000L, config.maxBytesPerRecorder, sharedPool(config.maxBytesTotal))
    private var initial = true
    private var nextCheckpoint = 0L
    @Volatile private var disabled: String? = null
    private val players = java.util.concurrent.ConcurrentHashMap.newKeySet<String>().apply { add(recorder.profile.id.toString()) }
    private val createdAt = System.currentTimeMillis()
    @Volatile override var closed = false
        private set
    override val recoveryPaths: Collection<Path> get() = emptyList()
    init { buffer.beginCheckpoint(0) }

    override fun tick() {
        if (closed || disabled != null || !recorder.isPlayProtocol()) return
        try {
            if (initial) {
                buffer.commitCheckpoint(); initial = false
                nextCheckpoint = recorder.getTimestamp() + config.checkpointSeconds * 1000L +
                    Math.floorMod(recorder.profile.id.hashCode(), 5000)
            } else if (recorder.getTimestamp() >= nextCheckpoint) {
                buffer.beginCheckpoint(recorder.getTimestamp())
                recorder.takeSnapshot()
                buffer.commitCheckpoint()
                nextCheckpoint = recorder.getTimestamp() + config.checkpointSeconds * 1000L
            }
        } catch (e: Exception) { disable(e) }
    }
    override fun writePacket(packet: Packet<*>, protocol: ProtocolInfo<*>, timestamp: Long, offThread: Boolean): CompletableFuture<Int?> {
        if (closed || disabled != null) return CompletableFuture.completedFuture(0)
        val buf = FriendlyByteBuf(Unpooled.buffer())
        return try {
            encodePacket(packet, protocol, buf)
            val bytes = ByteArray(buf.readableBytes()); buf.getBytes(buf.readerIndex(), bytes)
            val name = packet.javaClass.simpleName
            val voice = packet is net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket &&
                packet.payload is com.miofeather.neoplay.voice.VoiceFramePayload
            val transient = voice || listOf("Sound", "Particle", "Chat", "Title", "Animate", "LevelEvent", "DamageEvent").any(name::contains)
            buffer.append(timestamp, bytes, transient)
            if (packet is ClientboundAddEntityPacket && packet.type == EntityType.PLAYER) players.add(packet.uuid.toString())
            CompletableFuture.completedFuture(bytes.size)
        } catch (e: Exception) {
            disable(e); CompletableFuture.completedFuture(0)
        } finally { buf.release() }
    }
    private fun disable(error: Exception) {
        if (disabled == null) {
            disabled = error.message ?: error.javaClass.simpleName
            buffer.close()
            ServerReplay.logger.error("Rolling recorder ${recorder.getName()} disabled safely: $disabled", error)
        }
    }
    fun status(): String = disabled?.let { "disabled: $it" }
        ?: "${buffer.bytes()} bytes buffered, up to ${config.seconds}s; checkpoint ${config.checkpointSeconds}s"

    fun saveClip(seconds: Int): CompletableFuture<Path> {
        if (closed || disabled != null || initial) return CompletableFuture.failedFuture(IllegalStateException(disabled ?: "Buffer is not ready"))
        if (seconds !in 1..config.seconds) return CompletableFuture.failedFuture(IllegalArgumentException("Choose 1..${config.seconds} seconds"))
        if (!exportPermit.tryAcquire()) return CompletableFuture.failedFuture(IllegalStateException("Another clip is being saved; try again shortly"))
        try {
            val clip = buffer.clip(recorder.getTimestamp(), seconds * 1000L)
            val output = FileUtils.findNextAvailable(path.parent.resolve(path.name + "-clip-${seconds}s-${System.nanoTime()}.mcpr"))
            val meta = ReplayMetaData().apply {
                isSingleplayer = false; serverName = ServerReplay.config.worldName
                customServerName = ServerReplay.config.serverName; duration = clip.duration.toInt()
                date = createdAt + clip.start; mcVersion = DetectedVersion.BUILT_IN.name
                fileFormat = "MCPR"; fileFormatVersion = ReplayMetaData.CURRENT_FILE_FORMAT_VERSION
                setProtocolVersion(SharedConstants.getProtocolVersion())
                generator = "Neoplay ${ServerReplay.version} rolling buffer"
                this.players = this@RollingReplayWriter.players.toTypedArray()
            }
            val extra = HashMap<String, JsonElement>(); recorder.addMetadata(extra)
            extra["location"] = JsonPrimitive(path.toString())
            extra["requested_clip_seconds"] = JsonPrimitive(seconds)
            extra["actual_clip_millis"] = JsonPrimitive(clip.duration)
            val metadata = Gson().toJson(meta); val serverMetadata = JsonObject(extra).toString()
            val future = CompletableFuture.supplyAsync({
                ReplayClipFile.write(output, clip, metadata, serverMetadata, config.minFreeDiskBytes); output
            }, exporter)
            pendingExport = future
            return future.whenComplete { _, _ -> exportPermit.release() }
        } catch (e: Exception) {
            exportPermit.release(); return CompletableFuture.failedFuture(e)
        }
    }
    override fun getRawRecordingSize(): Long = buffer.bytes()
    override fun getOutputPath(): Path = path.parent.resolve(path.name + ".mcpr")
    override fun close(duration: Long, save: Boolean): CompletableFuture<Long> {
        closed = true; buffer.close()
        // Rolling mode is explicitly memory-only: unsaved history is discarded on stop/logout.
        return CompletableFuture.completedFuture(0)
    }
    companion object {
        private var pool: RollingPacketBuffer.Pool? = null
        private val exporter = Executors.newSingleThreadExecutor { r -> Thread(r, "neoplay-clip-export").apply { isDaemon = true } }
        private val exportPermit = Semaphore(1)
        @Volatile private var pendingExport: CompletableFuture<Path>? = null
        fun awaitExports() {
            try { pendingExport?.join() } catch (e: Exception) { ServerReplay.logger.error("Could not finish replay clip during shutdown", e) }
        }
        @Synchronized private fun sharedPool(bytes: Long): RollingPacketBuffer.Pool {
            if (pool == null || synchronized(pool!!) { pool!!.buffers.isEmpty() }) pool = RollingPacketBuffer.Pool(bytes)
            return pool!!
        }
        fun dated(recordings: Path, prefix: String): (ReplayRecorder) -> RollingReplayWriter {
            val date = prefix + DateTimeUtils.getFormattedDate()
            return { RollingReplayWriter(it, FileUtils.findNextAvailable(recordings.resolve(date))) }
        }
    }
}
