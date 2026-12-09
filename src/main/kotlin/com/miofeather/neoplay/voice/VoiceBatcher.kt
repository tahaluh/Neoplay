package com.miofeather.neoplay.voice

import java.util.UUID

/** One archive frame per emission, even if the live voice server delivered it to many listeners. */
internal class VoiceBatcher {
    private data class Key(val channel: UUID, val sender: UUID, val sequence: Long, val spatial: Boolean,
                           val x: Double, val y: Double, val z: Double, val distance: Float)
    data class Batch(val frame: VoiceFrame, val recipients: MutableSet<UUID> = LinkedHashSet())
    private val batches = LinkedHashMap<Key, Batch>()
    fun add(receiver: UUID, frame: VoiceFrame) {
        val key = Key(frame.channel, frame.sender, frame.sequence, frame.spatial, frame.x, frame.y, frame.z, frame.distance)
        batches.getOrPut(key) { Batch(frame) }.recipients.add(receiver)
    }
    fun values(): Collection<Batch> = batches.values
}
