package com.miofeather.neoplay.voice

import com.replaymod.replaystudio.protocol.Packet
import com.replaymod.replaystudio.protocol.PacketType
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerPlayer
import java.util.UUID

/** Keeps the main mod loadable when the optional Simple Voice Chat mod is absent. */
object ReplayVoice {
    interface Backend {
        fun tick(server: MinecraftServer)
        fun begin(player: ServerPlayer)
        fun end(viewer: UUID)
        fun reset(viewer: UUID)
        fun play(viewer: UUID, frame: VoiceFrame)
        fun shutdown()
    }
    @Volatile var backend: Backend? = null

    fun tick(server: MinecraftServer) { backend?.tick(server) }
    fun begin(player: ServerPlayer) { backend?.begin(player) }
    fun end(viewer: UUID) { backend?.end(viewer) }
    fun reset(viewer: UUID) { backend?.reset(viewer) }
    fun shutdown() { backend?.shutdown() }

    /** Returns true for our archive record, including corrupt/unsupported frames, so it never reaches clients. */
    fun consume(packet: Packet, viewer: UUID, audible: Boolean, perspective: UUID?): Boolean {
        if (packet.type != PacketType.PluginMessage) return false
        val readable = packet.buf.readableBytes()
        packet.reader().use { reader ->
            val channel = reader.readString()
            // Historical handshakes contain someone else's UDP secret and must never replace the viewer's live connection.
            if (channel.startsWith("voicechat:")) return true
            if (channel != VoiceFramePayload.ID) return false
            if (audible && backend != null) {
                try {
                    val remaining = readable - reader.pos()
                    require(remaining in 0..VoiceFrame.MAX_BYTES)
                    val frame = VoiceFrame.decode(reader.readBytes(remaining))
                    if (shouldPlay(frame, audible, perspective)) backend?.play(viewer, frame)
                } catch (e: Exception) {
                    // Corrupt audio must never abort playback of an otherwise usable replay.
                    org.slf4j.LoggerFactory.getLogger("neoplay").debug("Skipping invalid replay voice frame", e)
                }
            }
            return true
        }
    }

    fun shouldPlay(frame: VoiceFrame, audible: Boolean, perspective: UUID?): Boolean =
        audible && (frame.spatial || frame.audience.isEmpty() || perspective in frame.audience)
}
