package io.github.skullyy.smpduels

import net.minecraft.network.protocol.game.ClientboundSoundPacket
import net.minecraft.network.protocol.game.ClientboundSetSubtitleTextPacket
import net.minecraft.network.protocol.game.ClientboundSetTitlesAnimationPacket
import net.minecraft.network.protocol.game.ClientboundSetTitleTextPacket
import net.minecraft.core.Holder
import net.minecraft.server.level.ServerPlayer
import net.minecraft.sounds.SoundSource
import net.minecraft.sounds.SoundEvent
import net.minecraft.network.chat.ClickEvent
import net.minecraft.network.chat.HoverEvent
import net.minecraft.network.chat.MutableComponent
import net.minecraft.network.chat.Component
import net.minecraft.ChatFormatting

/** Small helpers so duel messages look consistent everywhere. */
object DuelText {
    private val PREFIX: Component = Component.literal("⚔ ").withStyle(ChatFormatting.GOLD)

    fun prefixed(body: Component): MutableComponent = Component.empty().append(PREFIX).append(body)

    fun info(msg: String): MutableComponent = prefixed(Component.literal(msg).withStyle(ChatFormatting.YELLOW))
    fun error(msg: String): MutableComponent = prefixed(Component.literal(msg).withStyle(ChatFormatting.RED))

    fun button(label: String, color: ChatFormatting, command: String, hover: String): MutableComponent =
        Component.literal("[$label]").withStyle(color, ChatFormatting.BOLD).withStyle {
            it.withClickEvent(ClickEvent.RunCommand(command))
                .withHoverEvent(HoverEvent.ShowText(Component.literal(hover)))
        }

    fun title(player: ServerPlayer, title: Component, subtitle: Component? = null, fadeIn: Int = 0, stay: Int = 25, fadeOut: Int = 5) {
        val handler = player.connection
        handler.send(ClientboundSetTitlesAnimationPacket(fadeIn, stay, fadeOut))
        handler.send(ClientboundSetSubtitleTextPacket(subtitle ?: Component.empty()))
        handler.send(ClientboundSetTitleTextPacket(title))
    }

    fun sound(player: ServerPlayer, sound: Holder<SoundEvent>, pitch: Float = 1f, volume: Float = 1f) {
        player.connection.send(
            ClientboundSoundPacket(sound, SoundSource.PLAYERS, player.x, player.y, player.z, volume, pitch, player.random.nextLong())
        )
    }

    fun sound(player: ServerPlayer, sound: SoundEvent, pitch: Float = 1f, volume: Float = 1f) =
        sound(player, Holder.direct(sound), pitch, volume)

    fun formatTime(ticks: Int): String {
        val total = (ticks / 20).coerceAtLeast(0)
        return "%d:%02d".format(total / 60, total % 60)
    }

    fun hearts(health: Float): String = "%.1f".format(health / 2f)
}
