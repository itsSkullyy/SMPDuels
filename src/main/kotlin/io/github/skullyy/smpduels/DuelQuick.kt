package io.github.skullyy.smpduels

import io.github.skullyy.smpduels.data.DuelSavedState
import io.github.skullyy.smpduels.model.DuelLocation
import io.github.skullyy.smpduels.model.DuelSettings
import io.github.skullyy.smpduels.model.Matchup
import io.github.skullyy.smpduels.model.Member
import io.github.skullyy.smpduels.model.Stakes
import io.github.skullyy.smpduels.model.WinCondition
import io.github.skullyy.smpduels.wild.WildManager
import java.util.UUID
import kotlin.math.abs
import net.minecraft.entity.boss.BossBar
import net.minecraft.entity.boss.ServerBossBar
import net.minecraft.server.MinecraftServer
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.sound.SoundEvents
import net.minecraft.text.Text
import net.minecraft.util.Formatting

/**
 * `/duel quick`: the quick wild queue. Join, get matched with the next player looking for a fight, look at their kit
 * for a few seconds (Ready Up), and you're teleported to a ready spot in the wild.
 *
 * Rules are fixed (DuelConfig.quick*): Keep inventories, no wager, never Loot (you're fighting someone you didn't
 * choose). Quick duels count as normal open duels for stats and tiers. While queued you can keep playing.
 * With three or more waiting, the closest tiers are paired.
 */
object DuelQuick {
    private class Entry(val uuid: UUID, var joinedTick: Int) {
        val bar = ServerBossBar(Text.literal("Quick wild duel"), BossBar.Color.BLUE, BossBar.Style.PROGRESS)
    }

    private lateinit var server: MinecraftServer
    private val config get() = Duels.config
    private val now get() = server.ticks
    private val entries = ArrayList<Entry>()
    private val cooldownUntil = HashMap<UUID, Int>()
    private var lastAnnounce = -100_000

    fun init(server: MinecraftServer) {
        this.server = server
        entries.forEach { it.bar.clearPlayers() }
        entries.clear()
        cooldownUntil.clear()
        lastAnnounce = -100_000
    }

    private fun player(uuid: UUID) = server.playerManager.getPlayer(uuid)
    fun isQueued(uuid: UUID): Boolean = this::server.isInitialized && entries.any { it.uuid == uuid }

    fun settings(): DuelSettings = DuelSettings(
        location = DuelLocation.WILD,
        winCondition = WinCondition.byId(config.quickWinCondition) ?: WinCondition.DEATH,
        stakes = Stakes.KEEP,
        wager = false,
        timeLimitMinutes = config.quickTimeLimitMinutes.coerceAtLeast(0),
        allowSpectators = true,
    )

    /** `/duel quick`: join (or, if already queued, show where you are). */
    fun join(player: ServerPlayerEntity) {
        if (isQueued(player.uuid)) return status(player)
        val problem = when {
            !config.quickEnabled -> "Quick duels are disabled on this server."
            !WildManager.enabled() -> "Wild duels are disabled on this server."
            DuelManager.paused -> "Duels are paused by an admin right now."
            (cooldownUntil[player.uuid] ?: 0) > now -> "You left a quick duel just now; you can queue again in ${((cooldownUntil[player.uuid]!! - now) + 19) / 20}s."
            else -> DuelManager.ineligibleReason(player, false)?.let { "You can't duel right now: $it." }
        }
        if (problem != null) return player.sendMessage(DuelText.error(problem))
        val entry = Entry(player.uuid, now)
        entries += entry
        entry.bar.addPlayer(player)
        val s = settings()
        player.sendMessage(DuelText.prefixed(Text.literal("You're in the quick wild duel queue. ").formatted(Formatting.AQUA, Formatting.BOLD))
            .append(DuelText.button("Leave", Formatting.RED, "/duel leave", "Leave the queue")))
        player.sendMessage(Text.literal("   ${s.winCondition.label} · Keep inventories · ${if (s.timeLimitMinutes > 0) "${s.timeLimitMinutes} min" else "no time limit"} · " +
            "you can keep playing until someone's found.").formatted(Formatting.GRAY))
        DuelText.sound(player, SoundEvents.BLOCK_NOTE_BLOCK_CHIME, 1.4f)
        refreshBars()
        if (entries.size == 1) announce(player)
        match()
    }

    fun leave(player: ServerPlayerEntity) {
        val e = entries.firstOrNull { it.uuid == player.uuid } ?: return player.sendMessage(DuelText.error("You're not in the quick duel queue."))
        remove(e)
        player.sendMessage(DuelText.info("You left the quick duel queue."))
    }

    private fun status(player: ServerPlayerEntity) {
        val e = entries.firstOrNull { it.uuid == player.uuid } ?: return
        player.sendMessage(DuelText.info("Still looking for an opponent (${DuelText.formatTime(now - e.joinedTick)}, ${entries.size} waiting). ")
            .append(DuelText.button("Leave", Formatting.RED, "/duel leave", "Leave the queue")))
    }

    private fun remove(e: Entry) {
        entries.remove(e)
        e.bar.clearPlayers()
        refreshBars()
    }

    /** "⚡ Skullyy wants a quick wild duel! [Fight]" to everyone else, at most every quickAnnounceCooldownSeconds. */
    private fun announce(player: ServerPlayerEntity) {
        if (!config.quickAnnounce || now - lastAnnounce < config.quickAnnounceCooldownSeconds * 20) return
        lastAnnounce = now
        val text = DuelText.prefixed(Text.literal("⚡ ${player.name.string} wants a quick wild duel! ").formatted(Formatting.AQUA))
            .append(DuelText.button("Fight", Formatting.GREEN, "/duel quick", "Join the quick duel queue"))
        server.playerManager.playerList.filter { it.uuid != player.uuid }.forEach { it.sendMessage(text) }
    }

    private fun refreshBars() {
        for (e in entries) {
            e.bar.name = Text.literal("⚡ Quick wild duel · looking for an opponent · ${DuelText.formatTime(now - e.joinedTick)}" +
                (if (entries.size > 1) " · ${entries.size} waiting" else "")).formatted(Formatting.AQUA)
            e.bar.percent = 1f
        }
    }

    /** Rough skill for pairing: the Open-ladder conservative score (unranked players count as average). */
    private fun skill(uuid: UUID): Double {
        val stats = DuelSavedState.get(server).stats[uuid] ?: return 1350.0
        val r = DuelRanked.peek(stats, Ladder.OPEN) ?: return 1350.0
        return if (r.games < config.placementMatches) 1350.0 else DuelRanked.conservative(r)
    }

    /** Pairs up whoever can duel right now: the longest-waiting player with the closest skill among the rest. */
    private fun match() {
        if (!config.quickEnabled || DuelManager.paused) return
        val ready = entries.filter { e ->
            val p = player(e.uuid) ?: return@filter false
            DuelManager.ineligibleReason(p, true) == null && DuelManager.wildLimitError(DuelLocation.WILD, p, null) == null
        }
        if (ready.size < 2) return
        val first = ready.first()
        val others = ready.drop(1)
        val second = if (others.size == 1) others[0] else others.minBy { abs(skill(it.uuid) - skill(first.uuid)) }
        val a = player(first.uuid) ?: return
        val b = player(second.uuid) ?: return
        remove(first)
        remove(second)
        for (p in listOf(a, b)) {
            val other = if (p === a) b else a
            DuelText.title(p, Text.literal("Opponent found!").formatted(Formatting.GOLD, Formatting.BOLD),
                Text.literal("vs ${other.name.string}").formatted(Formatting.YELLOW), stay = 30)
            DuelText.sound(p, SoundEvents.BLOCK_NOTE_BLOCK_PLING, 1.6f)
        }
        val matchup = Matchup(listOf(Member(a.uuid, a.name.string, 0), Member(b.uuid, b.name.string, 1)), settings(), now, quick = true)
        DuelManager.startMatchup(matchup)
    }

    /**
     * A quick duel's lobby was called off. Whoever caused it waits quickDeclineCooldownSeconds; everyone else goes back
     * to the front of the queue. Server-side failures (no wild spot ready) requeue everyone.
     */
    fun onLobbyCancelled(matchup: Matchup, blame: Collection<UUID>, serverFault: Boolean) {
        for (m in matchup.members) {
            val p = player(m.uuid) ?: continue
            if (!serverFault && m.uuid in blame) {
                cooldownUntil[m.uuid] = now + config.quickDeclineCooldownSeconds.coerceAtLeast(0) * 20
                continue
            }
            if (isQueued(m.uuid)) continue
            val e = Entry(m.uuid, now - 20 * 60) // waited long already: front of the queue
            entries.add(0, e)
            e.bar.addPlayer(p)
            p.sendMessage(DuelText.info(if (serverFault) "You're back in the quick duel queue." else "Your opponent didn't ready up. You're back at the front of the quick duel queue.")
                .append(Text.literal(" ")).append(DuelText.button("Leave", Formatting.RED, "/duel leave", "Leave the queue")))
        }
        refreshBars()
    }

    fun onDisconnect(player: ServerPlayerEntity) {
        entries.firstOrNull { it.uuid == player.uuid }?.let(::remove)
    }

    fun tick() {
        if (!this::server.isInitialized || entries.isEmpty()) return
        if (now % 20 != 0) return
        entries.filter { player(it.uuid) == null }.forEach(::remove)
        if (!config.quickEnabled) {
            entries.toList().forEach { e -> player(e.uuid)?.sendMessage(DuelText.error("Quick duels were turned off.")); remove(e) }
            return
        }
        refreshBars()
        match()
        if (now % 1200 == 0) cooldownUntil.values.removeIf { it <= now }
    }
}
