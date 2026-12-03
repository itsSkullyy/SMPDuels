package io.github.skullyy.smpduels

import net.minecraft.network.packet.s2c.play.PlaySoundS2CPacket
import net.minecraft.network.packet.s2c.play.SubtitleS2CPacket
import net.minecraft.network.packet.s2c.play.TitleFadeS2CPacket
import net.minecraft.network.packet.s2c.play.TitleS2CPacket
import net.minecraft.registry.entry.RegistryEntry
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.sound.SoundCategory
import net.minecraft.sound.SoundEvent
import net.minecraft.text.ClickEvent
import net.minecraft.text.HoverEvent
import net.minecraft.text.MutableText
import net.minecraft.text.Text
import net.minecraft.util.Formatting

/** Small helpers so duel messages look consistent everywhere. */
object DuelText {
    private val PREFIX: Text = Text.literal("⚔ ").formatted(Formatting.GOLD)

    fun prefixed(body: Text): MutableText = Text.empty().append(PREFIX).append(body)

    fun info(msg: String): MutableText = prefixed(Text.literal(msg).formatted(Formatting.YELLOW))
    fun error(msg: String): MutableText = prefixed(Text.literal(msg).formatted(Formatting.RED))

    fun button(label: String, color: Formatting, command: String, hover: String): MutableText =
        Text.literal("[$label]").formatted(color, Formatting.BOLD).styled {
            it.withClickEvent(ClickEvent.RunCommand(command))
                .withHoverEvent(HoverEvent.ShowText(Text.literal(hover)))
        }

    fun title(player: ServerPlayerEntity, title: Text, subtitle: Text? = null, fadeIn: Int = 0, stay: Int = 25, fadeOut: Int = 5) {
        val handler = player.networkHandler
        handler.sendPacket(TitleFadeS2CPacket(fadeIn, stay, fadeOut))
        handler.sendPacket(SubtitleS2CPacket(subtitle ?: Text.empty()))
        handler.sendPacket(TitleS2CPacket(title))
    }

    fun sound(player: ServerPlayerEntity, sound: RegistryEntry<SoundEvent>, pitch: Float = 1f, volume: Float = 1f) {
        player.networkHandler.sendPacket(
            PlaySoundS2CPacket(sound, SoundCategory.PLAYERS, player.x, player.y, player.z, volume, pitch, player.random.nextLong())
        )
    }

    fun sound(player: ServerPlayerEntity, sound: SoundEvent, pitch: Float = 1f, volume: Float = 1f) =
        sound(player, RegistryEntry.of(sound), pitch, volume)

    fun formatTime(ticks: Int): String {
        val total = (ticks / 20).coerceAtLeast(0)
        return "%d:%02d".format(total / 60, total % 60)
    }

    fun hearts(health: Float): String = "%.1f".format(health / 2f)
}
