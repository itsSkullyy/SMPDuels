package io.github.skullyy.smpduels

import io.github.skullyy.smpduels.data.DuelSavedState
import io.github.skullyy.smpduels.model.Matchup
import io.github.skullyy.smpduels.wild.WildManager
import java.util.UUID
import net.minecraft.world.BossEvent
import net.minecraft.server.level.ServerBossEvent
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerPlayer
import net.minecraft.sounds.SoundEvents
import net.minecraft.network.chat.Component
import net.minecraft.ChatFormatting

/**
 * First-in, first-out queue for the arena. A pair (or two teams) joins after everyone accepted while the arena is busy, and
 * stays free to roam the SMP (no inventory lock: the wager table and Ready Up only happen once it's their turn, so
 * what they see in Ready Up is what they fight with).
 */
object DuelQueue {
    class Entry(val matchup: Matchup, val joinedTick: Int) {
        val bar = ServerBossEvent(UUID.randomUUID(), Component.literal("Duel queue"), BossEvent.BossBarColor.PURPLE, BossEvent.BossBarOverlay.PROGRESS)
        /** Tick their turn came while one of them couldn't duel; -1 when not waiting. */
        var heldSince = -1
        /** Players who clicked [Switch to Wild]. Everyone must, then they leave the queue and duel in the wild. */
        val wildVotes = HashSet<UUID>()
        fun has(uuid: UUID) = matchup.has(uuid)
        /** "Steve" for a 1v1, "Steve & Alex" for the other team. */
        fun opponentsOf(uuid: UUID): String = matchup.teamNames(1 - (matchup.member(uuid)?.team ?: 0))
    }

    private const val HOLD_TICKS = 120 * 20

    private lateinit var server: MinecraftServer
    private val entries = ArrayList<Entry>()
    /** Rolling average of how long one arena duel takes, for the wait estimate. Starts at 3 minutes. */
    private var avgSlotTicks = 3.0 * 60 * 20

    private val now get() = server.tickCount
    private fun player(uuid: UUID) = server.playerList.getPlayer(uuid)

    fun init(server: MinecraftServer) {
        this.server = server
        entries.forEach { it.bar.removeAllPlayers() }
        entries.clear()
        // Pairs that were queued when the server stopped or crashed: tell them on their next login.
        val st = DuelSavedState.get(server)
        if (st.queued.isNotEmpty()) {
            st.queueNotice.addAll(st.queued)
            st.setQueued(emptySet())
        }
    }

    fun onJoin(player: ServerPlayer) {
        val st = DuelSavedState.get(server)
        if (!st.queueNotice.remove(player.uuid)) return
        st.setDirty()
        player.sendSystemMessage(DuelText.info("The server restarted while you were in the duel queue, so it was cleared. Challenge again with /duel <player>."))
    }

    /** "Steve vs Alex" for each queued pair, in order. */
    fun pairs(): List<String> = entries.map { it.matchup.title() }

    private fun saveQueued() {
        DuelSavedState.get(server).setQueued(entries.flatMap { it.matchup.uuids }.toSet())
    }

    fun size() = entries.size
    fun isQueued(uuid: UUID) = entries.any { it.has(uuid) }

    fun join(matchup: Matchup) {
        val entry = Entry(matchup, now)
        entries += entry
        val pos = entries.size
        for (uuid in matchup.uuids) {
            val p = player(uuid) ?: continue
            entry.bar.addPlayer(p)
            p.sendSystemMessage(DuelText.prefixed(Component.literal("The arena is busy, so you're in the queue vs ${entry.opponentsOf(uuid)}.").withStyle(ChatFormatting.LIGHT_PURPLE)))
            p.sendSystemMessage(
                Component.literal("   You're #$pos (${eta(pos)}). You can keep playing; you'll be pulled in when it's your turn.  ").withStyle(ChatFormatting.GRAY)
                    .append(buttons())
            )
            DuelText.sound(p, SoundEvents.NOTE_BLOCK_CHIME, 1.2f)
        }
        refreshBars()
    }

    fun leave(player: ServerPlayer) {
        val entry = entries.firstOrNull { it.has(player.uuid) } ?: return player.sendSystemMessage(DuelText.error("You're not in the duel queue."))
        remove(entry, "${player.name.string} left the queue")
    }

    fun status(player: ServerPlayer) {
        val index = entries.indexOfFirst { it.has(player.uuid) }
        if (index < 0) {
            val text = if (entries.isEmpty()) "Nobody is waiting for the arena." else "${entries.size} pair(s) are waiting for the arena."
            return player.sendSystemMessage(DuelText.info(text))
        }
        val entry = entries[index]
        player.sendSystemMessage(
            DuelText.info("You're #${index + 1} of ${entries.size} in the queue vs ${entry.opponentsOf(player.uuid)} (${eta(index + 1)}). ")
                .append(buttons())
        )
    }

    private fun buttons(): Component {
        val out = Component.empty()
        if (WildManager.enabled()) {
            out.append(DuelText.button("Switch to Wild ⚡", ChatFormatting.GREEN, "/duel queue wild",
                "Stop waiting: duel at a random spot in the wild instead (everyone must agree)"))
                .append(Component.literal("  "))
        }
        return out.append(DuelText.button("Leave queue", ChatFormatting.RED, "/duel leave", "Give up your spot (cancels this duel)"))
    }

    /** `/duel queue wild`: vote to skip the queue and duel in the wild. Starts once everyone has voted. */
    fun voteWild(player: ServerPlayer) {
        if (!WildManager.enabled()) return player.sendSystemMessage(DuelText.error("Wild duels are disabled on this server."))
        val entry = entries.firstOrNull { it.has(player.uuid) } ?: return player.sendSystemMessage(DuelText.error("You're not in the duel queue."))
        DuelManager.wildSwitchError(entry.matchup)?.let { return player.sendSystemMessage(DuelText.error(it)) }
        entry.wildVotes += player.uuid
        val missing = entry.matchup.uuids.filter { it !in entry.wildVotes }
        if (missing.isNotEmpty()) {
            player.sendSystemMessage(DuelText.info("Asked ${missing.joinToString(", ") { entry.matchup.nameOf(it) }} to switch to a wild duel."))
            missing.forEach { uuid ->
                player(uuid)?.sendSystemMessage(
                    DuelText.info("${player.name.string} wants to stop waiting and duel in the wild instead. ")
                        .append(DuelText.button("Switch to Wild ⚡", ChatFormatting.GREEN, "/duel queue wild", "Duel at a random spot in the wild"))
                )
            }
            return
        }
        entries.remove(entry)
        entry.bar.removeAllPlayers()
        refreshBars()
        entry.matchup.uuids.forEach { player(it)?.sendSystemMessage(DuelText.info("Switching to a wild duel: finding you a spot…")) }
        DuelManager.switchQueuedToWild(entry.matchup)
    }

    fun onDisconnect(player: ServerPlayer) {
        entries.filter { it.has(player.uuid) }.forEach { remove(it, "${player.name.string} left the game") }
    }

    /** One arena duel finished after [ticks]; feeds the wait estimate. */
    fun recordSlot(ticks: Int) {
        avgSlotTicks = avgSlotTicks * 0.7 + ticks.coerceIn(20 * 20, 20 * 60 * 20) * 0.3
    }

    private fun remove(entry: Entry, reason: String) {
        if (!entries.remove(entry)) return
        entry.bar.removeAllPlayers()
        for (uuid in entry.matchup.uuids) {
            player(uuid)?.sendSystemMessage(DuelText.error("Queued duel cancelled: $reason."))
        }
        refreshBars()
    }

    /**
     * Called every tick. When the arena is free, the first pair that can duel right now gets it. A pair where someone
     * can't (in combat, sleeping, ...) keeps its place for up to 2 minutes while the pairs behind it go ahead.
     */
    fun tick(arenaFree: Boolean) {
        if (now % 20 == 0) refreshBars()
        if (!arenaFree) return
        for (entry in entries.toList()) {
            val offline = entry.matchup.members.firstOrNull { player(it.uuid) == null }
            if (offline != null) {
                remove(entry, "${offline.name} is offline")
                continue
            }
            val players = entry.matchup.uuids.mapNotNull(::player)
            val problem = players.firstNotNullOfOrNull { DuelManager.queueTurnProblem(it) }
            if (problem != null) {
                if (entry.heldSince < 0) {
                    entry.heldSince = now
                    players.forEach { it.sendSystemMessage(DuelText.info("It's your turn for the arena, but $problem. Your spot is held for 2 minutes.")) }
                } else if (now - entry.heldSince > HOLD_TICKS) {
                    remove(entry, problem)
                }
                continue
            }
            entries.remove(entry)
            entry.bar.removeAllPlayers()
            refreshBars()
            for (p in players) {
                DuelText.title(p, Component.literal("Your turn!").withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD),
                    Component.literal("The arena is ready").withStyle(ChatFormatting.YELLOW), stay = 30)
                DuelText.sound(p, SoundEvents.NOTE_BLOCK_PLING, 1.6f)
            }
            DuelManager.startFromQueue(entry.matchup)
            return
        }
    }

    private fun eta(position: Int): String {
        val minutes = kotlin.math.ceil((position - 0.5) * avgSlotTicks / 1200.0).toInt().coerceAtLeast(1)
        return "~$minutes min"
    }

    private fun refreshBars() {
        saveQueued()
        val total = entries.size
        entries.forEachIndexed { i, entry ->
            val pos = i + 1
            val held = if (entry.heldSince >= 0) " · waiting for a player" else ""
            entry.bar.name = Component.literal("⚔ Duel queue #$pos of $total · ${entry.matchup.title()} · ${eta(pos)}$held")
            entry.bar.progress = if (total <= 1) 1f else 1f - i.toFloat() / total
        }
    }
}
