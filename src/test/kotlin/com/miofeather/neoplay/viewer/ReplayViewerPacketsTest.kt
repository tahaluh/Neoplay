package com.miofeather.neoplay.viewer

import net.minecraft.network.protocol.common.ClientboundKeepAlivePacket
import net.minecraft.network.protocol.common.ClientboundPingPacket
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class ReplayViewerPacketsTest {
    @Test fun `recorded keepalive cannot disconnect the live viewer with an old id`() {
        val packet=ClientboundKeepAlivePacket(1234567L)
        assertFalse(ReplayViewerPackets.shouldReplay(packet))
        assertTrue(ReplayViewerPackets.clientboundBypass(packet),"Live keepalive still bypasses playback filter")
    }
    @Test fun `recorded ping is not sent to the real connection`() {
        assertFalse(ReplayViewerPackets.shouldReplay(ClientboundPingPacket(42)))
    }
    @Test fun `only live voice control payloads can bypass the viewer filter`() {
        fun payload(id: String): net.minecraft.network.protocol.common.custom.CustomPacketPayload {
            return object : net.minecraft.network.protocol.common.custom.CustomPacketPayload {
                override fun type() = net.minecraft.network.protocol.common.custom.CustomPacketPayload.Type<net.minecraft.network.protocol.common.custom.CustomPacketPayload>(net.minecraft.resources.ResourceLocation.parse(id))
            }
        }
        assertTrue(ReplayViewerPackets.isLiveVoicePayload(payload("voicechat:secret")))
        assertTrue(ReplayViewerPackets.isLiveVoicePayload(payload("voicechat:request_secret")))
        assertFalse(ReplayViewerPackets.isLiveVoicePayload(payload("neoplay:voice_opus_v1")))
        assertFalse(ReplayViewerPackets.isLiveVoicePayload(payload("other:world_action")))
    }
}
