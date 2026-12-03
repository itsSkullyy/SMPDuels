package io.github.skullyy.smpduels

import net.minecraft.server.network.ServerPlayerEntity

/**
 * Whitelist approach: blocks /home, /tpa, /spawn etc. from any mod without needing to know their names.
 * Applies to duelists, spectators (a spectator using /home would be flying around in spectator mode), and in PVP
 * server mode to combat-tagged players.
 */
object DuelCommandGate {
    fun allows(player: ServerPlayerEntity, command: String): Boolean {
        val spectating = DuelSpectate.isSpectating(player.uuid)
        val combat = DuelProtection.commandBlockedByCombat(player)
        if (DuelManager.duelOf(player.uuid) == null && !spectating && combat <= 0) return true
        val root = command.trimStart('/').substringBefore(' ').substringAfter(':').lowercase()
        if (Duels.config.commandWhitelist.any { it.equals(root, ignoreCase = true) }) return true
        player.sendMessage(DuelText.error(when {
            spectating -> "You can't use /$root while spectating. /duel leave first."
            DuelManager.duelOf(player.uuid) != null -> "You can't use /$root during a duel."
            else -> "You can't use /$root while in combat (${combat}s)."
        }))
        return false
    }
}
