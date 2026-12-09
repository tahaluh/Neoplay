package com.miofeather.neoplay

import com.miofeather.neoplay.api.ServerReplayPluginManager
import com.miofeather.neoplay.chunk.ChunkRecorder
import com.miofeather.neoplay.chunk.ChunkRecorders
import com.miofeather.neoplay.commands.PackCommand
import com.miofeather.neoplay.commands.ReplayCommand
import com.miofeather.neoplay.compat.cmagic.CMagicCompat
import com.miofeather.neoplay.config.ReplayConfig
import com.miofeather.neoplay.http.ReplayHttpServer
import com.miofeather.neoplay.player.PlayerRecorder
import com.miofeather.neoplay.player.PlayerRecorders
import com.miofeather.neoplay.util.processor.RecorderFixerUpper
import net.minecraft.server.MinecraftServer
import net.neoforged.bus.api.IEventBus
import net.neoforged.fml.ModContainer
import net.neoforged.fml.common.Mod
import net.neoforged.neoforge.common.NeoForge
import net.neoforged.neoforge.event.RegisterCommandsEvent
import net.neoforged.neoforge.event.server.ServerStartedEvent
import net.neoforged.neoforge.event.server.ServerStoppingEvent
import net.neoforged.neoforge.event.tick.ServerTickEvent
import org.slf4j.Logger
import org.slf4j.LoggerFactory

@Mod(ServerReplay.MOD_ID)
class ServerReplay(modEventBus: IEventBus, modContainer: ModContainer) {
    init {
        config = ReplayConfig.read()
        version = modContainer.modInfo.version.toString()

        ServerReplayPluginManager.loadPlugins()

        NeoForge.EVENT_BUS.addListener(this::onRegisterCommands)
        NeoForge.EVENT_BUS.addListener(this::onServerStarted)
        NeoForge.EVENT_BUS.addListener(this::onServerStopping)
        NeoForge.EVENT_BUS.addListener(this::onServerTick)

        CMagicCompat.register()
        RecorderFixerUpper.tryFixingUp()
    }

    private fun onRegisterCommands(event: RegisterCommandsEvent) {
        ReplayCommand.register(event.dispatcher)

        if (config.debug) {
            PackCommand.register(event.dispatcher)
        }
    }

    private fun onServerStarted(event: ServerStartedEvent) {
        ReplayHttpServer.start(event.server)
    }

    private fun onServerStopping(event: ServerStoppingEvent) {
        com.miofeather.neoplay.writer.rolling.RollingReplayWriter.awaitExports()
        com.miofeather.neoplay.voice.ReplayVoice.shutdown()
        ReplayHttpServer.stop()
    }

    private fun onServerTick(event: ServerTickEvent.Post) {
        com.miofeather.neoplay.voice.ReplayVoice.tick(event.server)
        PlayerRecorders.recorders().forEach(PlayerRecorder::tick)
        ChunkRecorders.recorders().forEach(ChunkRecorder::tick)
    }

    companion object {
        const val MOD_ID = "neoplay"

        @JvmField
        val logger: Logger = LoggerFactory.getLogger(MOD_ID)

        @JvmStatic
        var version: String = "unknown"
            private set

        @JvmStatic
        var config: ReplayConfig = ReplayConfig()
            private set

        @JvmStatic
        fun getIp(server: MinecraftServer): String {
            val ip = config.replayServerIp ?: "127.0.0.1"
            return "${ip}:${server.port}"
        }

        @JvmStatic
        fun reload() {
            config = ReplayConfig.read()
        }
    }
}
