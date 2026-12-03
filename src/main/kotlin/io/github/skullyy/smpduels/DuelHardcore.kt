package io.github.skullyy.smpduels

import io.github.skullyy.smpduels.data.DuelSavedState
import java.util.Date
import java.util.UUID
import net.minecraft.server.players.UserBanListEntry
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerPlayer
import net.minecraft.sounds.SoundEvents
import net.minecraft.network.chat.Component
import net.minecraft.ChatFormatting
import net.minecraft.world.level.GameType

/**
 * Hardcore duels: Loot, plus the loser is permanently dead.
 *
 * The fight still uses the simulated death (no drops, no respawn screen), so items follow the normal Loot path. Only
 * after the loser has been returned home is the death applied: spectator mode like vanilla hardcore, or a ban.
 * If the loser isn't online then (they disconnected mid-fight, which counts as dying), it's saved and applied on
 * their next login. Crashes, server stops, admin ends, double KOs and time-outs are draws, so nobody dies.
 */
object DuelHardcore {
    private val config get() = Duels.config

    fun available(server: MinecraftServer): Boolean = when (config.hardcoreDuels) {
        HardcoreDuels.ON -> true
        HardcoreDuels.OFF -> false
        HardcoreDuels.AUTO -> server.isHardcore
    }

    /** What the loser gets, for warnings: "dies permanently (spectator mode)" / "is banned". */
    fun fate(): String = when (config.hardcoreDeathAction) {
        HardcoreDeathAction.SPECTATOR -> "dies permanently (spectator mode, like a hardcore death)"
        HardcoreDeathAction.BAN -> "dies permanently and is banned"
    }

    /** The same, addressed to the loser: "you die permanently (spectator mode, ...)". */
    fun fateForYou(): String = when (config.hardcoreDeathAction) {
        HardcoreDeathAction.SPECTATOR -> "die permanently (spectator mode, like a hardcore death)"
        HardcoreDeathAction.BAN -> "die permanently and are banned"
    }

    /** The XP a player is carrying, in points (levels and the current bar). */
    private fun totalXp(player: ServerPlayer): Int {
        var points = 0
        for (level in 0 until player.experienceLevel) points += when {
            level >= 30 -> 112 + (level - 30) * 9
            level >= 15 -> 37 + (level - 15) * 5
            else -> 7 + level * 2
        }
        return points + (player.experienceProgress * player.xpNeededForNextLevel).toInt()
    }

    /** Called with the loser still loaded, right after Loot was taken. Records the death and moves XP if configured. */
    fun onLost(server: MinecraftServer, loser: ServerPlayer?, loserId: UUID, winner: ServerPlayer?, winnerName: String) {
        if (config.hardcoreXpToWinner && loser != null) {
            val xp = totalXp(loser)
            if (xp > 0) {
                loser.setExperienceLevels(0)
                loser.setExperiencePoints(0)
                winner?.giveExperiencePoints(xp)
            }
        }
        DuelSavedState.get(server).addHardcoreDeath(loserId, winnerName)
    }

    /** Applies a pending hardcore death to [player] if they have one. Call after they've been returned home. */
    fun applyIfPending(player: ServerPlayer) {
        val server = player.level().server ?: return
        val winnerName = DuelSavedState.get(server).takeHardcoreDeath(player.uuid) ?: return
        val name = player.name.string
        server.playerList.broadcastSystemMessage(Component.literal("☠ $name was slain by $winnerName in a hardcore duel").withStyle(ChatFormatting.WHITE), false)
        server.playerList.players.forEach { DuelText.sound(it, SoundEvents.LIGHTNING_BOLT_THUNDER, 1f, 0.6f) }
        when (config.hardcoreDeathAction) {
            HardcoreDeathAction.SPECTATOR -> {
                player.setGameMode(GameType.SPECTATOR)
                DuelText.title(player, Component.literal("You died!").withStyle(ChatFormatting.RED, ChatFormatting.BOLD),
                    Component.literal("Lost a hardcore duel to $winnerName").withStyle(ChatFormatting.GRAY), stay = 80)
                player.sendSystemMessage(DuelText.error("You lost a hardcore duel to $winnerName. You're now a spectator for good."))
            }
            HardcoreDeathAction.BAN -> {
                val reason = "Lost a hardcore duel to $winnerName"
                server.playerList.bans.add(UserBanListEntry(player.nameAndId(), Date(), "Duels", null, reason))
                player.connection.disconnect(Component.literal("☠ $reason.\nYou are dead on this server.").withStyle(ChatFormatting.RED))
            }
        }
    }
}
