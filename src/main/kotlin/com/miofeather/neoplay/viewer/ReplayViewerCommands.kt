package com.miofeather.neoplay.viewer

import com.mojang.brigadier.Command
import com.mojang.brigadier.CommandDispatcher
import com.mojang.brigadier.arguments.FloatArgumentType
import com.mojang.brigadier.arguments.IntegerArgumentType
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.context.CommandContext
import com.mojang.brigadier.tree.RootCommandNode
import com.miofeather.neoplay.util.DateTimeUtils.formatHHMMSS
import com.miofeather.neoplay.viewer.ReplayViewerUtils.getViewingReplay
import net.minecraft.ChatFormatting
import net.minecraft.commands.CommandSource
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.commands.SharedSuggestionProvider
import net.minecraft.commands.arguments.TimeArgument
import net.minecraft.network.chat.Component
import net.minecraft.network.protocol.Packet
import net.minecraft.network.protocol.game.ClientGamePacketListener
import net.minecraft.network.protocol.game.ClientboundCommandsPacket
import net.minecraft.network.protocol.game.ClientboundSystemChatPacket
import java.util.function.Consumer
import kotlin.time.Duration.Companion.milliseconds

object ReplayViewerCommands {
    private val dispatcher = CommandDispatcher<CommandSourceStack>()

    init {
        registerReplayViewCommand()
    }

    fun sendCommandPacket(consumer: Consumer<Packet<ClientGamePacketListener>>) {
        // In vanilla, we would check whether the source has
        // access to the commands, see Commands#fillUsableCommands.
        // Here we just assume all the commands are accessible
        @Suppress("UNCHECKED_CAST")
        consumer.accept(
            ClientboundCommandsPacket(this.dispatcher.root as RootCommandNode<SharedSuggestionProvider>)
        )
    }

    fun handleCommand(command: String, viewer: ReplayViewer) {
        val player = viewer.player
        val source = player.createCommandSourceStack().withSource(ReplayViewerCommandSource(viewer))
        val result = this.dispatcher.parse(command, source)
        player.server.commands.performCommand(result, command)
    }

    private fun registerReplayViewCommand() {
        this.dispatcher.register(
            Commands.literal("replay").then(
                Commands.literal("view").then(
                    Commands.literal("close").executes(::stopViewingReplay)
                ).then(
                    Commands.literal("voice").then(Commands.literal("on").executes { context ->
                        context.source.getReplayViewer().setVoiceEnabled(true)
                        context.source.sendSuccess({ Component.literal("Replay voice enabled (normal speed only).") }, false)
                        Command.SINGLE_SUCCESS
                    }).then(Commands.literal("off").executes { context ->
                        context.source.getReplayViewer().setVoiceEnabled(false)
                        context.source.sendSuccess({ Component.literal("Replay voice muted.") }, false)
                        Command.SINGLE_SUCCESS
                    })
                ).then(
                    Commands.literal("speed").then(
                        Commands.argument("multiplier", FloatArgumentType.floatArg(0.05F)).executes(::setViewingReplaySpeed)
                    )
                ).then(
                    Commands.literal("pause").executes { pauseViewingReplay(it, true) }
                ).then(
                    Commands.literal("unpause").executes { pauseViewingReplay(it, false) }
                ).then(
                    Commands.literal("restart").executes(::restartViewingReplay)
                ).then(
                    Commands.literal("progress").then(
                        Commands.literal("show").executes(::showReplayProgress)
                    ).then(
                        Commands.literal("hide").executes(::hideReplayProgress)
                    )
                ).then(
                    Commands.literal("camera").then(
                        Commands.literal("reset").executes(::resetCamera)
                    )
                ).then(
                    Commands.literal("jump").then(
                        Commands.literal("to").then(
                            Commands.literal("marker").then(
                                Commands.literal("unnamed").then(
                                    Commands.argument("offset", TimeArgument.time(Int.MIN_VALUE)).executes { jumpToMarker(it, name = null) }
                                ).executes { jumpToMarker(it, null, 0) }
                            ).then(
                                Commands.literal("named").then(
                                    Commands.argument("name", StringArgumentType.string()).then(
                                        Commands.argument("offset", TimeArgument.time(Int.MIN_VALUE)).executes(::jumpToMarker)
                                    ).executes { jumpToMarker(it, offset = 0) }
                                )
                            )
                        ).then(
                            Commands.literal("timestamp").then(
                                Commands.argument("time", TimeArgument.time()).executes(::jumpTo)
                            )
                        )
                    )
                ).then(
                    Commands.literal("list").then(
                        Commands.literal("markers").executes(::listMarkers)
                    )
                )
            )
        )
    }

    private fun stopViewingReplay(context: CommandContext<CommandSourceStack>): Int {
        context.source.getReplayViewer().stop()
        return Command.SINGLE_SUCCESS
    }

    private fun setViewingReplaySpeed(context: CommandContext<CommandSourceStack>): Int {
        val speed = FloatArgumentType.getFloat(context, "multiplier")
        val viewer = context.source.getReplayViewer()
        viewer.setSpeed(speed)
        context.source.sendSuccess({
            Component.literal("已将回放速度设置为 $speed。")
        }, false)
        return Command.SINGLE_SUCCESS
    }

    private fun pauseViewingReplay(context: CommandContext<CommandSourceStack>, paused: Boolean): Int {
        val viewer = context.source.getReplayViewer()
        if (viewer.setPaused(paused)) {
            context.source.sendSuccess({
                Component.literal(if (paused) "已暂停回放。" else "已继续回放。")
            }, false)
            return Command.SINGLE_SUCCESS
        }
        context.source.sendFailure(Component.literal(if (paused) "回放已经暂停。" else "回放并未暂停。"))
        return 0
    }

    private fun restartViewingReplay(context: CommandContext<CommandSourceStack>): Int {
        val viewer = context.source.getReplayViewer()
        viewer.restart()
        context.source.sendSuccess({
            Component.literal("已重新开始回放。")
        }, false)
        return Command.SINGLE_SUCCESS
    }

    private fun showReplayProgress(context: CommandContext<CommandSourceStack>): Int {
        val viewer = context.source.getReplayViewer()
        if (viewer.showProgress()) {
            context.source.sendSuccess({
                Component.literal("已显示回放进度条。")
            }, false)
            return Command.SINGLE_SUCCESS
        }
        context.source.sendFailure(Component.literal("回放进度条已经显示。"))
        return 0
    }

    private fun hideReplayProgress(context: CommandContext<CommandSourceStack>): Int {
        val viewer = context.source.getReplayViewer()
        if (viewer.hideProgress()) {
            context.source.sendSuccess({
                Component.literal("已隐藏回放进度条。")
            }, false)
            return Command.SINGLE_SUCCESS
        }
        context.source.sendFailure(Component.literal("回放进度条已经隐藏。"))
        return 0
    }

    private fun resetCamera(context: CommandContext<CommandSourceStack>): Int {
        val viewer = context.source.getReplayViewer()
        viewer.resetCamera()
        context.source.sendSuccess({
            Component.literal("已重置镜头。")
        }, false)
        return Command.SINGLE_SUCCESS
    }

    private fun jumpToMarker(
        context: CommandContext<CommandSourceStack>,
        name: String? = StringArgumentType.getString(context, "name"),
        offset: Int = IntegerArgumentType.getInteger(context, "offset")
    ): Int {
        val viewer = context.source.getReplayViewer()
        if (viewer.jumpToMarker(name, (offset * 50).milliseconds)) {
            context.source.sendSuccess({
                Component.literal("已跳转到标记。")
            }, false)
            return Command.SINGLE_SUCCESS
        }
        context.source.sendFailure(Component.literal("未找到对应标记，或偏移量过大。"))
        return 0
    }

    private fun jumpTo(context: CommandContext<CommandSourceStack>): Int {
        val viewer = context.source.getReplayViewer()
        val time = IntegerArgumentType.getInteger(context, "time")
        if (viewer.jumpTo((time * 50).milliseconds)) {
            context.source.sendSuccess({
                Component.literal("已跳转到指定时间。")
            }, false)
            return Command.SINGLE_SUCCESS
        }
        context.source.sendFailure(Component.literal("指定时间超出了录制范围。"))
        return 0
    }

    private fun listMarkers(context: CommandContext<CommandSourceStack>): Int {
        val viewer = context.source.getReplayViewer()
        val markers = viewer.getMarkers()
        if (markers.isEmpty()) {
            context.source.sendSuccess({ Component.literal("该回放没有标记。") }, false)
            return 0
        }
        val component = Component.empty()
        val iter = viewer.getMarkers().iterator()
        for (marker in iter) {
            val time = marker.time.milliseconds.formatHHMMSS()
            component.append(Component.literal(time).withStyle(ChatFormatting.YELLOW, ChatFormatting.BOLD))
            component.append(": ")
            component.append(Component.literal(marker.name ?: "未命名").withStyle(ChatFormatting.GREEN))
            if (iter.hasNext()) {
                component.append("\n")
            }
        }
        context.source.sendSuccess({ component }, false)
        return Command.SINGLE_SUCCESS
    }

    private fun CommandSourceStack.getReplayViewer(): ReplayViewer {
        val player = this.playerOrException
        return player.connection.getViewingReplay()
            ?: throw IllegalStateException("Player not viewing replay managed to execute this command!?")
    }

    private class ReplayViewerCommandSource(private val viewer: ReplayViewer): CommandSource {
        override fun sendSystemMessage(component: Component) {
            this.viewer.send(ClientboundSystemChatPacket(component, false))
        }

        override fun acceptsSuccess(): Boolean {
            return true
        }

        override fun acceptsFailure(): Boolean {
            return true
        }

        override fun shouldInformAdmins(): Boolean {
            return true
        }
    }
}
