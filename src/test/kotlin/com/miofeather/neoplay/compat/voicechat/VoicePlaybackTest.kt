package com.miofeather.neoplay.compat.voicechat

import com.miofeather.neoplay.voice.*
import de.maxhenkel.voicechat.api.*
import de.maxhenkel.voicechat.api.events.*
import de.maxhenkel.voicechat.api.packets.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import java.util.UUID
import java.util.function.Consumer

class VoicePlaybackTest {
    private inline fun <reified T> proxy(noinline call: (String, Array<out Any?>) -> Any?): T =
        Proxy.newProxyInstance(T::class.java.classLoader,arrayOf(T::class.java)) { _,method,args -> call(method.name,args ?: emptyArray()) } as T

    @Test fun `public API sends original opus only to the viewer and closes streams on seek and exit`() {
        val sent=mutableListOf<Pair<VoicechatConnection,SoundPacket>>()
        fun builder(spatial: Boolean): Any {
            val values=HashMap<String,Any?>()
            val type=if(spatial) LocationalSoundPacket.Builder::class.java else StaticSoundPacket.Builder::class.java
            lateinit var result: Any
            result=Proxy.newProxyInstance(type.classLoader,arrayOf(type)) { _,method,args ->
                if(method.name=="build") {
                    val soundType=if(spatial) LocationalSoundPacket::class.java else StaticSoundPacket::class.java
                    Proxy.newProxyInstance(soundType.classLoader,arrayOf(soundType)) { _,m,_ ->
                        val key=m.name.removePrefix("get").replaceFirstChar { it.lowercase() }
                        values[key]
                    }
                } else { values[method.name]=args?.firstOrNull(); result }
            }
            return result
        }
        val api=proxy<VoicechatServerApi> { name,args -> when(name) {
            "createPacket" -> proxy<ConvertablePacket> { method,_ -> builder(method=="locationalSoundPacketBuilder") }
            "createPosition" -> proxy<Position> { method,_ -> when(method) { "getX" -> args[0]; "getY" -> args[1]; "getZ" -> args[2]; else -> null } }
            "sendLocationalSoundPacketTo", "sendStaticSoundPacketTo" -> { sent.add((args[0] as VoicechatConnection) to (args[1] as SoundPacket)); null }
            else -> null
        } }
        val callbacks=HashMap<Class<*>,MutableList<Consumer<Any>>>()
        val registration=proxy<EventRegistration> { name,args ->
            if(name=="registerEvent") {
                @Suppress("UNCHECKED_CAST")
                callbacks.getOrPut(args[0] as Class<*>) { mutableListOf() }.add(args[1] as Consumer<Any>)
            }
            null
        }
        val plugin=ReplayVoicechatPlugin(); plugin.registerEvents(registration)
        val started=proxy<VoicechatServerStartedEvent> { name,_ -> if(name=="getVoicechat") api else null }
        callbacks[VoicechatServerStartedEvent::class.java]!!.forEach { it.accept(started) }
        val viewer=UUID.randomUUID(); val connection=proxy<VoicechatConnection> { _,_ -> null }
        plugin.beginConnection(viewer,connection)
        val frame=VoiceFrame(UUID.randomUUID(),UUID.randomUUID(),99,true,1.0,2.0,3.0,32f,byteArrayOf(1,2,3))
        plugin.play(viewer,frame); plugin.play(viewer,frame.copy(sequence=100))
        assertEquals(2,sent.size)
        assertTrue(sent.all { it.first === connection })
        assertArrayEquals(frame.opus,sent.first().second.opusEncodedData)
        assertEquals(sent[0].second.channelId,sent[1].second.channelId)
        assertEquals(0,sent[0].second.sequenceNumber)
        assertEquals(1,sent[1].second.sequenceNumber)
        assertEquals(viewer,sent[0].second.sender)
        val location=sent.first().second as LocationalSoundPacket
        assertEquals(3.0,location.position.z)
        assertEquals(32f,location.distance)
        plugin.play(viewer,frame.copy(sender=UUID.randomUUID()))
        assertNotEquals(sent[0].second.channelId,sent.last().second.channelId)
        assertEquals(0,sent.last().second.sequenceNumber)
        plugin.play(viewer,frame.copy(sequence=101))
        assertEquals(2,sent.last().second.sequenceNumber)
        plugin.reset(viewer)
        assertEquals(0,sent.last().second.opusEncodedData.size)
        plugin.play(viewer,frame)
        assertNotEquals(sent[0].second.channelId,sent.last().second.channelId)
        assertEquals(0,sent.last().second.sequenceNumber)
        plugin.end(viewer); val total=sent.size; plugin.play(viewer,frame)
        assertEquals(total,sent.size)
        plugin.shutdown()
    }
}
