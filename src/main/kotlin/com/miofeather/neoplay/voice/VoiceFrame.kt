package com.miofeather.neoplay.voice

import java.io.*
import java.util.UUID

/** Compressed voice, never authentication secrets or a live UDP packet. */
data class VoiceFrame(
    val sender: UUID, val channel: UUID, val sequence: Long,
    val spatial: Boolean, val x: Double, val y: Double, val z: Double,
    val distance: Float, val opus: ByteArray, val audience: Set<UUID> = emptySet()
) {
    init {
        require(opus.size <= MAX_OPUS)
        require(audience.size <= MAX_AUDIENCE)
        require(x.isFinite() && y.isFinite() && z.isFinite())
        require(distance.isFinite() && distance in 0f..1024f)
    }

    fun encode(): ByteArray = ByteArrayOutputStream().also { bytes ->
        DataOutputStream(bytes).use { out ->
            out.writeByte(1)
            out.uuid(sender); out.uuid(channel); out.writeLong(sequence)
            out.writeBoolean(spatial)
            out.writeDouble(x); out.writeDouble(y); out.writeDouble(z); out.writeFloat(distance)
            out.writeShort(audience.size); audience.forEach { out.uuid(it) }
            out.writeShort(opus.size); out.write(opus)
        }
    }.toByteArray()

    companion object {
        const val MAX_OPUS = 8192
        const val MAX_AUDIENCE = 128
        const val MAX_BYTES = 8300 + MAX_AUDIENCE * 16
        fun decode(bytes: ByteArray): VoiceFrame {
            require(bytes.size <= MAX_BYTES)
            DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                require(input.readUnsignedByte() == 1) { "Unsupported voice frame version" }
                val sender = input.uuid(); val channel = input.uuid(); val sequence = input.readLong()
                val spatial = input.readBoolean()
                val x = input.readDouble(); val y = input.readDouble(); val z = input.readDouble()
                val distance = input.readFloat()
                val count = input.readUnsignedShort(); require(count <= MAX_AUDIENCE)
                val audience = (0 until count).map { input.uuid() }.toSet()
                val size = input.readUnsignedShort(); require(size <= MAX_OPUS)
                val opus = ByteArray(size); input.readFully(opus)
                require(input.available() == 0) { "Trailing voice frame data" }
                return VoiceFrame(sender, channel, sequence, spatial, x, y, z, distance, opus, audience)
            }
        }
        private fun DataOutputStream.uuid(id: UUID) { writeLong(id.mostSignificantBits); writeLong(id.leastSignificantBits) }
        private fun DataInputStream.uuid() = UUID(readLong(), readLong())
    }
}
