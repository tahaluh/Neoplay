package com.miofeather.neoplay.voice

import com.miofeather.neoplay.api.network.RecordablePayload
import net.minecraft.network.FriendlyByteBuf
import net.minecraft.network.protocol.common.custom.CustomPacketPayload
import net.minecraft.resources.ResourceLocation

/** Archive-only payload: the viewer consumes it before vanilla decoding; never sent over TCP. */
class VoiceFramePayload(val frame: VoiceFrame) : CustomPacketPayload, RecordablePayload {
    override fun type() = TYPE
    override fun shouldRecord() = true
    override fun record(buf: FriendlyByteBuf) { buf.writeBytes(frame.encode()) }
    companion object {
        const val ID = "neoplay:voice_opus_v1"
        val TYPE = CustomPacketPayload.Type<VoiceFramePayload>(ResourceLocation.parse(ID))
    }
}
