package com.miofeather.neoplay.voice

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.util.UUID
import java.io.EOFException
import com.replaymod.replaystudio.protocol.Packet
import com.replaymod.replaystudio.protocol.PacketType
import com.replaymod.replaystudio.protocol.PacketTypeRegistry
import com.replaymod.replaystudio.lib.viaversion.api.protocol.version.ProtocolVersion
import com.replaymod.replaystudio.lib.viaversion.api.protocol.packet.State
import com.github.steveice10.netty.buffer.Unpooled
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerPlayer

class VoiceFrameTest {
    private val sender = UUID.randomUUID()
    private val recipient = UUID.randomUUID()
    private fun frame(spatial: Boolean = true, audience: Set<UUID> = emptySet()) =
        VoiceFrame(sender, UUID.randomUUID(), 123, spatial, -20.0, 70.5, 33.0, 32f, byteArrayOf(1,2,3), audience)
    private fun packet(f: VoiceFrame): Packet {
        val registry = PacketTypeRegistry.get(ProtocolVersion.getProtocol(767), State.PLAY)
        val packet = Packet(registry, PacketType.PluginMessage, Unpooled.buffer())
        packet.overwrite().use { w -> w.writeString(VoiceFramePayload.ID); w.writeBytes(f.encode()) }
        return packet
    }
    @Test fun `codec preserves opus positions and recipient audience`() {
        val original = frame(false, setOf(sender, recipient)); val decoded = VoiceFrame.decode(original.encode())
        assertEquals(original.copy(opus=decoded.opus), decoded)
        assertArrayEquals(original.opus, decoded.opus)
    }
    @Test fun `frame limits protect allocation and invalid positions`() {
        assertThrows(IllegalArgumentException::class.java) { frame().copy(opus=ByteArray(VoiceFrame.MAX_OPUS+1)) }
        assertThrows(IllegalArgumentException::class.java) { frame().copy(audience=(0..128).map { UUID.randomUUID() }.toSet()) }
        assertThrows(IllegalArgumentException::class.java) { frame().copy(x=Double.NaN) }
        assertThrows(IllegalArgumentException::class.java) { frame().copy(distance=Float.POSITIVE_INFINITY) }
        assertThrows(IllegalArgumentException::class.java) { VoiceFrame.decode(ByteArray(VoiceFrame.MAX_BYTES+1)) }
    }
    @Test fun `invalid version truncation trailing bytes and forged lengths are rejected`() {
        val bytes=frame().encode()
        assertThrows(IllegalArgumentException::class.java) { VoiceFrame.decode(bytes.copyOf().also { it[0]=2 }) }
        assertThrows(EOFException::class.java) { VoiceFrame.decode(bytes.copyOf(bytes.size-1)) }
        assertThrows(IllegalArgumentException::class.java) { VoiceFrame.decode(bytes+byteArrayOf(0)) }
        // header: version + sender/channel UUIDs + sequence + spatial + xyz + distance
        val invalid=bytes.copyOf(); invalid[70]=0x7f; invalid[71]=0xff.toByte()
        assertThrows(IllegalArgumentException::class.java) { VoiceFrame.decode(invalid) }
    }
    @Test fun `spatial voice plays but room and radio require the recorded recipient perspective`() {
        assertTrue(ReplayVoice.shouldPlay(frame(),true,null))
        val room=frame(false,setOf(recipient))
        assertFalse(ReplayVoice.shouldPlay(room,true,null))
        assertFalse(ReplayVoice.shouldPlay(room,true,sender))
        assertTrue(ReplayVoice.shouldPlay(room,true,recipient))
        assertTrue(ReplayVoice.shouldPlay(frame(false),true,null)) // player POV archive
        assertFalse(ReplayVoice.shouldPlay(frame(),false,recipient))
    }
    @Test fun `raw archive voice is intercepted without sending a custom client payload`() {
        val received=mutableListOf<VoiceFrame>()
        ReplayVoice.backend=object: ReplayVoice.Backend {
            override fun tick(server: MinecraftServer) {}
            override fun begin(player: ServerPlayer) {}
            override fun end(viewer: UUID) {}
            override fun reset(viewer: UUID) {}
            override fun play(viewer: UUID,frame: VoiceFrame) { received.add(frame) }
            override fun shutdown() {}
        }
        val p=packet(frame())
        try {
            assertTrue(ReplayVoice.consume(p,recipient,true,null)); assertEquals(1,received.size)
            // Reader is non-destructive: rewind and a second viewer can read the same record.
            assertTrue(ReplayVoice.consume(p,recipient,true,null)); assertEquals(2,received.size)
            assertTrue(ReplayVoice.consume(p,recipient,false,null)); assertEquals(2,received.size)
        } finally { p.release(); ReplayVoice.backend=null }
    }
    @Test fun `fanout is deduplicated without losing recipients or adjacent frames`() {
        val batcher=VoiceBatcher(); val f=frame()
        val listeners=(0 until 16).map { UUID.randomUUID() }
        for (id in listeners) { batcher.add(id,f); batcher.add(id,f) }
        assertEquals(1,batcher.values().size)
        assertEquals(listeners.toSet(),batcher.values().first().recipients)
        batcher.add(recipient,f.copy(sequence=f.sequence+1))
        assertEquals(2,batcher.values().size)
    }
    @Test fun `recorded voice handshakes are discarded even in older archives`() {
        val registry=PacketTypeRegistry.get(ProtocolVersion.getProtocol(767),State.PLAY)
        val p=Packet(registry,PacketType.PluginMessage)
        p.overwrite().use { it.writeString("voicechat:secret"); it.writeBytes(byteArrayOf(1,2,3)) }
        try { assertTrue(ReplayVoice.consume(p,recipient,true,null)) } finally { p.release() }
    }
    @Test fun `archives still play with optional voice chat absent`() {
        ReplayVoice.backend=null
        val p=packet(frame())
        try { assertTrue(ReplayVoice.consume(p,recipient,true,null)) } finally { p.release() }
    }
}
