package com.miofeather.neoplay.viewer

import net.minecraft.network.protocol.Packet
import net.minecraft.network.protocol.common.ClientboundDisconnectPacket
import net.minecraft.network.protocol.common.ClientboundPingPacket
import net.minecraft.network.protocol.common.ClientboundKeepAlivePacket
import net.minecraft.network.protocol.common.ServerboundKeepAlivePacket
import net.minecraft.network.protocol.game.ServerboundChatCommandPacket
import net.minecraft.network.protocol.game.ServerboundChatCommandSignedPacket

object ReplayViewerPackets {
    private val ALLOWED_SERVERBOUND: Set<Class<out Packet<*>>> = setOf(
        ServerboundChatCommandPacket::class.java,
        ServerboundChatCommandSignedPacket::class.java,
        ServerboundKeepAlivePacket::class.java
    )
    private val ALLOWED_CLIENTBOUND: Set<Class<out Packet<*>>> = setOf(
        ClientboundKeepAlivePacket::class.java
    )

    /** Captured connection IDs are stale; only the live connection may send these. */
    @JvmStatic
    fun shouldReplay(packet: Packet<*>): Boolean = packet !is ClientboundKeepAlivePacket &&
        packet !is ClientboundPingPacket && packet !is ClientboundDisconnectPacket

    internal fun isLiveVoicePayload(payload: net.minecraft.network.protocol.common.custom.CustomPacketPayload): Boolean =
        payload.type().id.namespace == "voicechat"

    @JvmStatic
    fun clientboundBypass(packet: Packet<*>): Boolean {
        return ALLOWED_CLIENTBOUND.contains(packet::class.java) ||
            (packet is net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket && isLiveVoicePayload(packet.payload))
    }

    @JvmStatic
    fun serverboundBypass(packet: Packet<*>): Boolean {
        return ALLOWED_SERVERBOUND.contains(packet::class.java) ||
            (packet is net.minecraft.network.protocol.common.ServerboundCustomPayloadPacket && isLiveVoicePayload(packet.payload))
    }
}