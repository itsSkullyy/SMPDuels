package io.github.skullyy.smpduels

import io.github.skullyy.smpduels.data.DuelSavedState
import java.util.Date
import java.util.UUID
import net.minecraft.server.BannedPlayerEntry
import net.minecraft.server.MinecraftServer
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.sound.SoundEvents
import net.minecraft.text.Text
import net.minecraft.util.Formatting
import net.minecraft.world.GameMode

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
    private fun totalXp(player: ServerPlayerEntity): Int {
        var points = 0
        for (level in 0 until player.experienceLevel) points += when {
            level >= 30 -> 112 + (level - 30) * 9
            level >= 15 -> 37 + (level - 15) * 5
            else -> 7 + level * 2
        }
        return points + (player.experienceProgress * player.nextLevelExperience).toInt()
    }

    /** Called with the loser still loaded, right after Loot was taken. Records the death and moves XP if configured. */
    fun onLost(server: MinecraftServer, loser: ServerPlayerEntity?, loserId: UUID, winner: ServerPlayerEntity?, winnerName: String) {
        if (config.hardcoreXpToWinner && loser != null) {
            val xp = totalXp(loser)
            if (xp > 0) {
                loser.setExperienceLevel(0)
                loser.setExperiencePoints(0)
                winner?.addExperience(xp)
            }
        }
        DuelSavedState.get(server).addHardcoreDeath(loserId, winnerName)
    }

    /** Applies a pending hardcore death to [player] if they have one. Call after they've been returned home. */
    fun applyIfPending(player: ServerPlayerEntity) {
        val server = player.entityWorld.server ?: return
        val winnerName = DuelSavedState.get(server).takeHardcoreDeath(player.uuid) ?: return
        val name = player.name.string
        server.playerManager.broadcast(Text.literal("☠ $name was slain by $winnerName in a hardcore duel").formatted(Formatting.WHITE), false)
        server.playerManager.playerList.forEach { DuelText.sound(it, SoundEvents.ENTITY_LIGHTNING_BOLT_THUNDER, 1f, 0.6f) }
        when (config.hardcoreDeathAction) {
            HardcoreDeathAction.SPECTATOR -> {
                player.changeGameMode(GameMode.SPECTATOR)
                DuelText.title(player, Text.literal("You died!").formatted(Formatting.RED, Formatting.BOLD),
                    Text.literal("Lost a hardcore duel to $winnerName").formatted(Formatting.GRAY), stay = 80)
                player.sendMessage(DuelText.error("You lost a hardcore duel to $winnerName. You're now a spectator for good."))
            }
            HardcoreDeathAction.BAN -> {
                val reason = "Lost a hardcore duel to $winnerName"
                server.playerManager.userBanList.add(BannedPlayerEntry(player.playerConfigEntry, Date(), "Duels", null, reason))
                player.networkHandler.disconnect(Text.literal("☠ $reason.\nYou are dead on this server.").formatted(Formatting.RED))
            }
        }
    }
}
