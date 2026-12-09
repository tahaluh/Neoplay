package com.miofeather.neoplay.recorder

import com.mojang.authlib.GameProfile
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import com.miofeather.neoplay.ServerReplay
import com.miofeather.neoplay.api.network.RecordablePayload
import com.miofeather.neoplay.chunk.ChunkRecorder
import com.miofeather.neoplay.config.ReplayConfig
import com.miofeather.neoplay.player.PlayerRecorder
import com.miofeather.neoplay.util.DebugPacketData
import com.miofeather.neoplay.util.FileUtils
import com.miofeather.neoplay.util.ReplayMarker
import com.miofeather.neoplay.util.ReplayOptimizerUtils
import com.miofeather.neoplay.util.getDebugName
import com.miofeather.neoplay.writer.ReplayWriter
import com.miofeather.neoplay.writer.ReplayWriter.Companion.broadcastToOpsAndConsole
import net.minecraft.network.ConnectionProtocol
import net.minecraft.network.ProtocolInfo
import net.minecraft.network.RegistryFriendlyByteBuf
import net.minecraft.network.protocol.Packet
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket
import net.minecraft.network.protocol.configuration.ConfigurationProtocols
import net.minecraft.network.protocol.game.ClientboundBundlePacket
import net.minecraft.network.protocol.game.GameProtocols
import net.minecraft.network.protocol.login.ClientboundGameProfilePacket
import net.minecraft.network.protocol.login.LoginProtocols
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.phys.Vec2
import net.minecraft.world.phys.Vec3
import org.apache.commons.lang3.builder.StandardToStringStyle
import org.apache.commons.lang3.builder.ToStringBuilder
import org.jetbrains.annotations.ApiStatus.Internal
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CompletableFuture
import kotlin.math.max
import kotlin.time.Duration.Companion.milliseconds

/**
 * Base class for server-side replay recorders.
 *
 * The recorder owns lifecycle, timing, limits and protocol state. The concrete
 * [ReplayWriter] owns the actual replay container format.
 */
abstract class ReplayRecorder(
    val server: MinecraftServer,
    val profile: GameProfile,
    recordings: Path,
    fileNamePrefix: String = "",
    encoding: com.miofeather.neoplay.writer.ReplayWriterType = ServerReplay.config.defaultEncoding
) {
    private val packets by lazy { Object2ObjectOpenHashMap<String, DebugPacketData>() }

    @Suppress("LeakingThis")
    protected val writer: ReplayWriter = encoding.create(recordings, fileNamePrefix).invoke(this)

    private var start: Long = 0

    private var protocol: ProtocolInfo<*> = LoginProtocols.CLIENTBOUND
    private var lastPacket = 0L

    private var lastCompressedSize = 0L
    private var lastRawSize = 0L
    private var startTimeOfLastSize = System.currentTimeMillis() - 1
    private var endTimeOfLastSize = System.currentTimeMillis()
    private var currentSizeFuture: CompletableFuture<Long>? = null
    private var isCheckingSize = false

    private var nextFileCheckTime = System.currentTimeMillis() + DEFAULT_FILE_CHECK_TIME_MS

    internal var started = false
        private set

    private var ignore = false

    /**
     * The number of markers that have been added to the recording.
     */
    val markers: Int
        get() = this.writer.markers

    /**
     * The directory at which temporary replay files are stored.
     */
    val location: Path
        get() = this.writer.path

    val locations: Collection<Path>
        get() = this.writer.recoveryPaths

    /**
     * Whether the replay recorder has stopped and is no longer recording any packets.
     */
    val stopped: Boolean
        get() = this.writer.closed

    /**
     * The [UUID] of the player the recording is of.
     */
    val recordingPlayerUUID: UUID
        get() = this.profile.id

    /**
     * Whether this recorder is currently paused.
     */
    open val paused: Boolean
        get() = false

    /**
     * The level that the replay recording is currently in.
     */
    abstract val level: ServerLevel

    /**
     * The current position of the recorder.
     */
    abstract val position: Vec3

    /**
     * The current rotation of the recorder.
     */
    abstract val rotation: Vec2

    /**
     * Records an outgoing clientbound packet to the replay file.
     */
    open fun record(outgoing: Packet<*>) {
        if (this.ignore || this.stopped) {
            return
        }
        if (!this.started) {
            throw IllegalStateException("Cannot record packets if recorder not started")
        }

        val safe = this.server.isSameThread
        if (ServerReplay.config.debug && !safe) {
            ServerReplay.logger.warn("Trying to record packet off-thread ${outgoing.getDebugName()}")
        }

        if (safe && ReplayOptimizerUtils.optimisePackets(this, outgoing)) {
            return
        }

        if (outgoing is ClientboundBundlePacket) {
            for (packet in outgoing.subPackets()) {
                this.record(packet)
            }
            return
        }

        if (this.writer.prePacketRecord(outgoing) || !this.canRecordPacket(outgoing)) {
            return
        }

        val protocol = this.protocol
        val timestamp = this.getTimestamp()
        this.lastPacket = timestamp

        this.writer.writePacket(outgoing, protocol, timestamp, !safe).thenAccept { saved ->
            if (ServerReplay.config.debug && saved != null) {
                val type = outgoing.getDebugName()
                this.packets.getOrPut(type) { DebugPacketData(type, 0, 0) }.increment(saved)
            }
        }.exceptionally { exception ->
            ServerReplay.logger.error("Failed to write packet ${outgoing.getDebugName()}", exception)
            null
        }

        this.writer.postPacketRecord(outgoing)
        this.calculateAndCheckFileSize()
        this.checkDuration()
    }

    /**
     * Tries to start this replay recorder.
     */
    fun start(restart: Boolean = false): Boolean {
        if (this.started) {
            return false
        }

        return try {
            if (this.initialize()) {
                this.logStart(restart)
                true
            } else {
                this.onClosing(this.close(false))
                false
            }
        } catch (e: Exception) {
            ServerReplay.logger.error("启动回放录制 ${this.getName()} 失败", e)
            if (!this.stopped) {
                this.onClosing(this.close(false))
            }
            false
        }
    }

    @JvmOverloads
    fun logStart(restart: Boolean = false) {
        this.writer.broadcastToOpsAndConsole("${if (restart) "已重新开始" else "已开始"}录制 ${this.getName()}")
    }

    /**
     * Stops the replay recorder and returns a future completed after save/close.
     */
    @JvmOverloads
    fun stop(save: Boolean = true): CompletableFuture<Long> {
        if (this.stopped) {
            return CompletableFuture.failedFuture(IllegalStateException("Cannot stop replay after already stopped"))
        }

        if (ServerReplay.config.debug) {
            this.writer.broadcastToOpsAndConsole("回放 ${this.getName()} 调试包统计：\n${this.getDebugPacketData()}")
        }

        val future = this.close(save && this.protocol.id() == ConnectionProtocol.PLAY)
        this.onClosing(future)
        return future
    }

    @JvmOverloads
    fun addMarker(
        name: String? = null,
        position: Vec3 = this.position,
        rotation: Vec2 = this.rotation,
        time: Int = this.getTimestamp().toInt()
    ) {
        this.writer.writeMarker(ReplayMarker(name, position, rotation, time.toLong()))
    }

    /**
     * Total elapsed wall time since recording started.
     */
    fun getTotalRecordingTime(): Long {
        return System.currentTimeMillis() - this.start
    }

    fun getRawRecordingSize(): Long {
        return this.writer.getRawRecordingSize()
    }

    fun getCompressedRecordingSize(force: Boolean = false): CompletableFuture<Long> {
        val current = this.currentSizeFuture
        if (current != null) {
            return current
        }

        if (!force && !this.shouldRecalculateFileSize()) {
            return CompletableFuture.completedFuture(this.lastCompressedSize)
        }

        val future = CompletableFuture.supplyAsync {
            val recordingTime = this.getTotalRecordingTime()
            this.startTimeOfLastSize = System.currentTimeMillis()
            val compressed = this.writer.getCompressedRecordingSize()
            this.server.execute {
                this.checkFileSize(compressed, this.lastCompressedSize, this.endTimeOfLastSize, recordingTime)
            }
            this.lastRawSize = this.getRawRecordingSize()
            this.lastCompressedSize = compressed
            this.endTimeOfLastSize = System.currentTimeMillis()
            this.currentSizeFuture = null
            compressed
        }
        this.currentSizeFuture = future
        return future
    }

    fun getStatusWithSize(): CompletableFuture<String> {
        val builder = ToStringBuilder(this, StandardToStringStyle().apply {
            fieldSeparator = ", "
            fieldNameValueSeparator = " = "
            isUseClassName = false
            isUseIdentityHashCode = false
        })
        val seconds = this.getTotalRecordingTime() / 1000
        val hours = seconds / 3600
        val minutes = seconds % 3600 / 60
        val secs = seconds % 60
        val time = "%02d:%02d:%02d".format(hours, minutes, secs)
        builder.append("名称", this.getName())
        builder.append("时长", time)

        this.appendToStatus(builder)

        if (this.writer is com.miofeather.neoplay.writer.rolling.RollingReplayWriter) builder.append("rolling", this.writer.status())
        builder.append("原始大小", FileUtils.formatSize(this.getRawRecordingSize()))
        if (ServerReplay.config.includeCompressedReplaySizeInStatus) {
            return this.getCompressedRecordingSize().thenApply {
                "${builder.append("压缩大小", FileUtils.formatSize(it))}"
            }
        }
        return CompletableFuture.completedFuture(builder.toString())
    }

    open fun getTimestamp(): Long {
        return this.getTotalRecordingTime()
    }

    open fun shouldHidePlayerFromTabList(player: ServerPlayer): Boolean {
        return false
    }

    protected open fun appendToStatus(builder: ToStringBuilder) {
        val duration = this.nextFileCheckTime - System.currentTimeMillis()
        if (duration > 0) {
            builder.append("下次大小检查", duration.milliseconds.toString())
        }
    }

    open fun addMetadata(map: MutableMap<String, JsonElement>) {
        map["name"] = JsonPrimitive(this.getName())
        map["settings"] = ReplayConfig.toJson(ServerReplay.config.copy(replayServerIp = "hidden"))
        map["time"] = JsonPrimitive(System.currentTimeMillis())

        map["start_of_last_file_check"] = JsonPrimitive(this.startTimeOfLastSize)
        map["end_of_last_file_check"] = JsonPrimitive(this.endTimeOfLastSize)
        map["last_raw_size"] = JsonPrimitive(this.lastRawSize)
        map["last_compressed_size"] = JsonPrimitive(this.lastCompressedSize)
        map["next_file_check"] = JsonPrimitive(this.nextFileCheckTime)
    }

    abstract fun getName(): String

    protected abstract fun initialize(): Boolean

    protected abstract fun restart(): Boolean

    protected abstract fun onClosing(future: CompletableFuture<Long>)

    abstract fun getViewingCommand(): String

    protected open fun canRecordPacket(packet: Packet<*>): Boolean {
        if (packet is ClientboundCustomPayloadPacket) {
            val payload = packet.payload
            if (payload.type().id.namespace == "voicechat") return false
            if (payload is RecordablePayload && !payload.shouldRecord()) {
                return false
            }
        }
        return true
    }

    fun ignore(block: () -> Unit) {
        val previous = this.ignore
        try {
            this.ignore = true
            block()
        } finally {
            this.ignore = previous
        }
    }

    @Internal
    fun getDebugPacketData(): String {
        return this.packets.values
            .sortedByDescending { it.size }
            .joinToString(separator = "\n", transform = DebugPacketData::format)
    }

    @Internal
    fun afterLogin() {
        if (!this.started) {
            this.started = true
            this.start = System.currentTimeMillis()
        }

        this.protocol = LoginProtocols.CLIENTBOUND
        this.record(ClientboundGameProfilePacket(this.profile, false))
        this.protocol = ConfigurationProtocols.CLIENTBOUND
    }

    @Internal
    fun afterConfigure() {
        this.protocol = GameProtocols.CLIENTBOUND_TEMPLATE.bind(RegistryFriendlyByteBuf.decorator(this.server.registryAccess()))
    }

    @Internal
    abstract fun takeSnapshot()

    @Internal
    fun tick() {
        this.writer.tick()
    }

    protected fun shouldWriteLocalPlayer(): Boolean {
        return this.writer.requiresLocalPlayerSpawn
    }

    protected fun writePlayer(player: ServerPlayer, packets: Collection<Packet<*>>) {
        this.writer.writePlayer(player, packets)
    }

    protected fun writeCachedChunk(pos: ChunkPos): Boolean {
        return this.writer.writeCachedChunk(pos)
    }

    private fun checkDuration() {
        val maxDuration = ServerReplay.config.maxDuration
        if (!maxDuration.isPositive()) {
            return
        }

        if (this.getTimestamp().milliseconds > maxDuration) {
            this.stop(true)
            this.writer.broadcastToOpsAndConsole(
                "录制 ${this.getName()} 已超过时长限制 ${maxDuration}，已自动停止。"
            )
            if (ServerReplay.config.restartAfterMaxDuration) {
                this.restart()
            }
        }
    }

    private fun shouldRecalculateFileSize(): Boolean {
        val increase = this.getRawRecordingSize() / this.lastRawSize.toDouble()
        if (increase > 1.1) {
            if (ServerReplay.config.debug) {
                ServerReplay.logger.info("Recalculating file size, file ratio: $increase")
            }
            return true
        }

        val now = System.currentTimeMillis()
        val lastTimeTaken = this.endTimeOfLastSize - this.startTimeOfLastSize
        if (this.endTimeOfLastSize + lastTimeTaken * 0.75 > now) {
            if (ServerReplay.config.debug) {
                ServerReplay.logger.info("Recalculating file size, last check was at ${this.endTimeOfLastSize}ms")
            }
            return true
        }
        return false
    }

    private fun calculateAndCheckFileSize() {
        val maxFileSize = ServerReplay.config.maxFileSize
        if (maxFileSize.bytes <= 0 || this.isCheckingSize) {
            return
        }

        if (System.currentTimeMillis() < this.nextFileCheckTime) {
            val increase = this.getRawRecordingSize() / this.lastRawSize.toDouble()
            if (increase < 1.4 || this.getTotalRecordingTime() < DEFAULT_FILE_CHECK_TIME_MS) {
                return
            }
        }

        this.isCheckingSize = true
        this.getCompressedRecordingSize(true).thenRunAsync({
            this.isCheckingSize = false
        }, this.server)
    }

    private fun checkFileSize(
        compressed: Long,
        previousCompressed: Long,
        previousEndTime: Long,
        totalRecordingTime: Long
    ) {
        val maxFileSize = ServerReplay.config.maxFileSize
        if (maxFileSize.bytes <= 0) {
            return
        }

        if (compressed > maxFileSize.bytes) {
            this.stop(true)
            this.writer.broadcastToOpsAndConsole(
                "录制 ${this.getName()} 已超过最大文件大小 ${maxFileSize.raw}，已自动停止。"
            )
            if (ServerReplay.config.restartAfterMaxFileSize) {
                this.restart()
            }
        } else {
            val lDelta = compressed / totalRecordingTime.toDouble()
            val sDelta = (compressed - previousCompressed) / (this.startTimeOfLastSize - previousEndTime).toDouble()
            val remaining = maxFileSize.bytes - compressed
            val estimatedDelta = (lDelta + sDelta) * 0.75

            val estimatedTime = max((remaining / estimatedDelta).toLong(), DEFAULT_FILE_CHECK_TIME_MS)
            this.nextFileCheckTime = this.startTimeOfLastSize + estimatedTime
            if (ServerReplay.config.debug) {
                val timeUntilNextCheck = (this.nextFileCheckTime - System.currentTimeMillis()).milliseconds.toString()
                ServerReplay.logger.info(
                    "Checked compress filesize to be ${FileUtils.formatSize(compressed)}, checking next file size in $timeUntilNextCheck"
                )
            }
        }
    }

    internal fun isPlayProtocol(): Boolean = this.protocol.id() == ConnectionProtocol.PLAY

    fun saveClip(seconds: Int): CompletableFuture<Path> {
        val rolling = this.writer as? com.miofeather.neoplay.writer.rolling.RollingReplayWriter
            ?: return CompletableFuture.failedFuture(IllegalStateException("Recorder is not using rolling_replay_mod"))
        return rolling.saveClip(seconds)
    }

    private fun close(save: Boolean): CompletableFuture<Long> {
        return this.writer.close(this.lastPacket, save)
    }

    companion object {
        private const val DEFAULT_FILE_CHECK_TIME_MS = 30_000L
    }
}
