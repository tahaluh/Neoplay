package com.miofeather.neoplay.compat.voicechat

import com.miofeather.neoplay.ServerReplay
import com.miofeather.neoplay.chunk.ChunkRecorders
import com.miofeather.neoplay.player.PlayerRecorders
import com.miofeather.neoplay.voice.*
import de.maxhenkel.voicechat.api.*
import de.maxhenkel.voicechat.api.events.*
import de.maxhenkel.voicechat.api.packets.SoundPacket
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerPlayer
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

@ForgeVoicechatPlugin
class ReplayVoicechatPlugin : VoicechatPlugin, ReplayVoice.Backend {
    private lateinit var api: VoicechatServerApi
    private data class Pending(val receiver: UUID, val frame: VoiceFrame, val positioned: Boolean)
    private data class Stream(val id: UUID = UUID.randomUUID(), var sequence: Long = 0)
    private data class View(val connection: VoicechatConnection, val channels: MutableMap<Pair<UUID, UUID>, Stream> = LinkedHashMap())
    private val pending = ArrayBlockingQueue<Pending>(2048)
    private val views = ConcurrentHashMap<UUID, View>()
    private val dropped = AtomicLong()
    private val sending = ThreadLocal.withInitial { false }

    override fun getPluginId() = "neoplay_voice_replays"
    override fun registerEvents(r: EventRegistration) {
        r.registerEvent(VoicechatServerStartedEvent::class.java, { e -> api = e.voicechat; ReplayVoice.backend = this })
        r.registerEvent(VoicechatServerStoppedEvent::class.java, { shutdown() })
        // Observe after routing/privacy plugins; canceled packets are never captured.
        r.registerEvent(MicrophonePacketEvent::class.java, this::microphone, Int.MIN_VALUE)
        r.registerEvent(EntitySoundPacketEvent::class.java, { e -> capture(e, e.packet, true, null, e.packet.distance) }, Int.MIN_VALUE)
        r.registerEvent(LocationalSoundPacketEvent::class.java, { e -> capture(e, e.packet, true, e.packet.position, e.packet.distance) }, Int.MIN_VALUE)
        r.registerEvent(StaticSoundPacketEvent::class.java, { e -> capture(e, e.packet, false, null, 0f) }, Int.MIN_VALUE)
        // Playback listeners must not leak their microphones into the live game or hear live speech over recorded speech.
        r.registerEvent(MicrophonePacketEvent::class.java, { e -> if(e.senderConnection?.player?.uuid?.let(views::containsKey) == true) e.cancel() }, Int.MAX_VALUE)
        r.registerEvent(EntitySoundPacketEvent::class.java, this::isolate, Int.MAX_VALUE)
        r.registerEvent(LocationalSoundPacketEvent::class.java, this::isolate, Int.MAX_VALUE)
        r.registerEvent(StaticSoundPacketEvent::class.java, this::isolate, Int.MAX_VALUE)
    }
    private fun isolate(e: SoundPacketEvent<*>) {
        if (!sending.get() && e.receiverConnection?.player?.uuid?.let(views::containsKey) == true) e.cancel()
    }
    private fun microphone(e: MicrophonePacketEvent) {
        if (!ServerReplay.config.recordVoiceChat) return
        val c = e.senderConnection ?: return
        val spatial = !c.isInGroup
        val packet = if (spatial) e.packet.entitySoundPacketBuilder().build() else e.packet.staticSoundPacketBuilder().build()
        val distance = if (!spatial) 0f else if (e.packet.isWhispering)
            e.voicechat.serverConfig.getDouble("whisper_distance", e.voicechat.voiceChatDistance / 2).toFloat()
            else e.voicechat.voiceChatDistance.toFloat()
        enqueue(c.player.uuid, packet, spatial, null, distance)
    }
    private fun capture(e: SoundPacketEvent<*>, p: SoundPacket, spatial: Boolean, pos: Position?, distance: Float) {
        if (!ServerReplay.config.recordVoiceChat || sending.get()) return
        val receiver = e.receiverConnection?.player?.uuid ?: return
        enqueue(receiver, p, spatial, pos, distance)
    }
    private fun enqueue(receiver: UUID, p: SoundPacket, spatial: Boolean, pos: Position?, distance: Float) {
        if (p.opusEncodedData.size > VoiceFrame.MAX_OPUS || !distance.isFinite() || distance !in 0f..1024f) return
        val frame = VoiceFrame(p.sender, p.channelId, p.sequenceNumber, spatial,
            pos?.x ?: 0.0, pos?.y ?: 0.0, pos?.z ?: 0.0, distance, p.opusEncodedData.copyOf())
        if (!pending.offer(Pending(receiver, frame, pos != null))) dropped.incrementAndGet()
    }
    override fun tick(server: MinecraftServer) {
        if (!ServerReplay.config.recordVoiceChat) { pending.clear(); return }
        // All Minecraft access, recorder maps, and timestamps stay on the main thread.
        val batches = VoiceBatcher()
        for (i in 0 until 2048) {
            val p = pending.poll() ?: break
            if (views.containsKey(p.receiver)) continue
            val source = server.playerList.getPlayer(p.frame.sender)
            val frame = if (p.positioned || source == null) p.frame else p.frame.copy(x=source.x, y=source.eyeY, z=source.z)
            // Drop unresolved entity locations rather than place voices at the world origin.
            if (frame.spatial && !p.positioned && source == null) continue
            batches.add(p.receiver, frame)
        }
        for (batch in batches.values()) {
            val frame = batch.frame
            val chunkRecipients = LinkedHashMap<com.miofeather.neoplay.chunk.ChunkRecorder, MutableSet<UUID>>()
            for (id in batch.recipients) {
                PlayerRecorders.getByUUID(id)?.let { recorder ->
                    if (recorder.isPlayProtocol()) recorder.record(ClientboundCustomPayloadPacket(VoiceFramePayload(frame)))
                }
                val receiver = server.playerList.getPlayer(id) ?: continue
                for (recorder in ChunkRecorders.containing(receiver.level().dimension(), receiver.chunkPosition())) {
                    chunkRecipients.getOrPut(recorder) { LinkedHashSet() }.add(id)
                }
            }
            for ((recorder, recipients) in chunkRecipients) {
                if (recipients.size >= VoiceFrame.MAX_AUDIENCE) continue
                // The speaker may listen to their own side of a room/radio conversation when followed later.
                recipients.add(frame.sender)
                if (recorder.isPlayProtocol()) recorder.record(ClientboundCustomPayloadPacket(VoiceFramePayload(frame.copy(audience=recipients))))
            }
        }
        val lost = dropped.getAndSet(0)
        if (lost > 0) ServerReplay.logger.warn("Dropped {} voice deliveries because the bounded recording queue was full", lost)
    }
    override fun begin(player: ServerPlayer) {
        // Cache before the replay viewer removes the player from PlayerList.
        val c = api.getConnectionOf(player.uuid) ?: return
        beginConnection(player.uuid, c)
    }
    internal fun beginConnection(viewer: UUID, connection: VoicechatConnection) { views[viewer] = View(connection) }
    override fun end(viewer: UUID) { reset(viewer); views.remove(viewer) }
    override fun reset(viewer: UUID) {
        views[viewer]?.let { view -> synchronized(view) {
            sending.set(true)
            try {
                for (stream in view.channels.values) runCatching {
                    api.sendStaticSoundPacketTo(view.connection,
                        api.createPacket().staticSoundPacketBuilder().sender(viewer).channelId(stream.id)
                            .sequenceNumber(stream.sequence++).opusEncodedData(ByteArray(0)).build())
                }
            } finally { sending.remove(); view.channels.clear() }
        } }
    }
    override fun play(viewer: UUID, frame: VoiceFrame) {
        val view = views[viewer] ?: return
        synchronized(view) {
            if (views[viewer] !== view) return
            val key = frame.sender to frame.channel
            if (key !in view.channels && view.channels.size >= 128) view.channels.remove(view.channels.keys.first())
            val stream = view.channels.getOrPut(key) { Stream() }
            // Sequence numbers are contiguous per Opus stream; interleaved speakers must not create false packet loss.
            val seq = stream.sequence++
            sending.set(true)
            try {
                val packet = api.createPacket()
                if (frame.spatial) {
                    api.sendLocationalSoundPacketTo(view.connection, packet.locationalSoundPacketBuilder()
                        .sender(viewer).channelId(stream.id).sequenceNumber(seq).opusEncodedData(frame.opus)
                        .position(api.createPosition(frame.x, frame.y, frame.z)).distance(frame.distance).build())
                } else {
                    api.sendStaticSoundPacketTo(view.connection, packet.staticSoundPacketBuilder()
                        .sender(viewer).channelId(stream.id).sequenceNumber(seq).opusEncodedData(frame.opus).build())
                }
            } finally { sending.remove() }
        }
    }
    override fun shutdown() { pending.clear(); views.clear(); ReplayVoice.backend = null }
}
