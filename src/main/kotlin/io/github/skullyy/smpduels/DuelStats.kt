package io.github.skullyy.smpduels

import io.github.skullyy.smpduels.data.DuelSavedState
import io.github.skullyy.smpduels.data.PlayerStats
import io.github.skullyy.smpduels.model.Duel
import io.github.skullyy.smpduels.model.EndReason
import io.github.skullyy.smpduels.model.WinCondition
import java.util.UUID
import kotlin.math.roundToInt
import net.minecraft.world.item.Item
import net.minecraft.world.item.Items
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerPlayer
import net.minecraft.network.chat.ClickEvent
import net.minecraft.network.chat.HoverEvent
import net.minecraft.network.chat.MutableComponent
import net.minecraft.network.chat.Component
import net.minecraft.ChatFormatting

/**
 * Win/loss records and streaks, plus the ranked tiers (DuelRanked), `/duel stats` and `/duel top`.
 *
 * A duel counts for wins/losses once the fight has started and it ends with a result: a win, a loss (including
 * forfeits and disconnects) or a draw. Duels cancelled during the countdown, ended by an admin or cut short by a
 * shutdown don't count. Whether it is also *rated* is decided by [DuelRanked] (anti-farming rules).
 */
object DuelStats {
    /** Every leaderboard: one per ladder (ranked by tier), plus wins and streaks. Used by /duel top and placed boards. */
    enum class BoardKind(val id: String, val label: String, val ladder: Ladder?, val icon: Item) {
        OVERALL("overall", "Overall tiers", Ladder.OVERALL, Items.NETHER_STAR),
        OPEN("open", "Open duel tiers", Ladder.OPEN, Items.IRON_SWORD),
        SWORD("sword", "Sword tiers", Ladder.SWORD, Items.DIAMOND_SWORD),
        AXE("axe", "Axe tiers", Ladder.AXE, Items.DIAMOND_AXE),
        UHC("uhc", "UHC tiers", Ladder.UHC, Items.GOLDEN_APPLE),
        WINS("wins", "Most wins", null, Items.GOLD_INGOT),
        STREAK("streak", "Best win streak", null, Items.BLAZE_POWDER);

        companion object {
            /** "tier" and "rating" (older names) mean Overall. */
            fun byId(id: String?): BoardKind? =
                if (id.equals("tier", ignoreCase = true) || id.equals("rating", ignoreCase = true)) OVERALL
                else entries.firstOrNull { it.id.equals(id, ignoreCase = true) }
        }
    }

    /** One row of a leaderboard. [value] is what's shown ("Tier S", "12 wins"); [tier] is set on tier boards. */
    class BoardEntry(val uuid: UUID, val stats: PlayerStats, val tier: Tier?, val value: Component, val progress: Int?)

    /** What one counted duel did to a player's record, for the post-match summary. */
    class Change(
        val streak: Int,
        val brokenStreak: Int,
        /** Null when the duel was rated; otherwise why not ("already had a rated duel vs Steve today ..."). */
        val unratedReason: String?,
        /** The Overall ladder change, when rated. */
        val overall: DuelRanked.LadderChange?,
    )

    private val config get() = Duels.config
    private fun state(server: MinecraftServer) = DuelSavedState.get(server)

    fun counts(duel: Duel): Boolean = duel.fightStartTick >= 0 &&
        duel.endReason !in setOf(EndReason.CANCELLED, EndReason.ADMIN, EndReason.SERVER_STOP, null)

    private fun statsFor(server: MinecraftServer, uuid: UUID, name: String): PlayerStats =
        state(server).stats.getOrPut(uuid) { PlayerStats(name) }.also { it.name = name }

    /** Ladders a duel is rated on. Open duels: Open + Overall (kit duels add their own ladder). */
    private fun laddersFor(duel: Duel): List<Ladder> {
        val kit = duel.settings.kit ?: return listOf(Ladder.OPEN, Ladder.OVERALL)
        return listOfNotNull(Ladder.byId(kit), Ladder.OVERALL)
    }

    /** Why a finished, counted duel isn't rated, or null if it is. */
    fun unratedReason(server: MinecraftServer, duel: Duel): String? {
        if (duel.settings.freeplay) return "freeplay"
        if (duel.settings.unrated) return "unranked queue"
        DuelRanked.preUnratedReason(server, duel.a.uuid, duel.b.uuid, duel.b.name, duel.a.ip, duel.b.ip)?.let { return it }
        val fought = (duel.a.hits > 0 && duel.b.hits > 0) || duel.fightTicks >= config.ratedMinFightSeconds * 20
        if (!fought) return "too short to be rated (both players need a hit, or ${config.ratedMinFightSeconds}s of fighting)"
        return null
    }

    /** Records a finished duel. Returns what changed per player, or an empty map if the duel doesn't count. */
    fun record(server: MinecraftServer, duel: Duel): Map<UUID, Change> {
        if (!counts(duel)) return emptyMap()
        val a = statsFor(server, duel.a.uuid, duel.a.name)
        val b = statsFor(server, duel.b.uuid, duel.b.name)
        // Touch the ladders before the counters change: players from before ratings get their Elo carried over here,
        // and brand-new players (no duels yet) must not be mistaken for them.
        for (ladder in laddersFor(duel)) { DuelRanked.rating(a, ladder); DuelRanked.rating(b, ladder) }
        val before = mapOf(duel.a.uuid to a.streak, duel.b.uuid to b.streak)

        for ((part, s) in listOf(duel.a to a, duel.b to b)) {
            val opp = duel.opponentOf(part.uuid)
            s.pops += part.pops
            s.popsCaused += opp.pops
            s.hits += part.hits
            s.damage += part.damageDealt.toDouble()
            s.fightTicks += duel.fightTicks.toLong()
            s.lastDuel = System.currentTimeMillis()
            s.modes.merge(duel.settings.winCondition.id, 1, Int::plus)
            when (duel.winner) {
                null -> s.draws++
                part.uuid -> { s.wins++; s.streak++; s.bestStreak = maxOf(s.bestStreak, s.streak) }
                else -> { s.losses++; s.streak = 0 }
            }
        }

        val unrated = unratedReason(server, duel)
        var changesA: List<DuelRanked.LadderChange> = emptyList()
        var changesB: List<DuelRanked.LadderChange> = emptyList()
        if (unrated == null) {
            val scoreA = when (duel.winner) {
                null -> 0.5
                duel.a.uuid -> DuelRanked.winnerScore(duel, duel.a.uuid)
                else -> 1.0 - DuelRanked.winnerScore(duel, duel.b.uuid)
            }
            val (ca, cb) = DuelRanked.rate(a, b, laddersFor(duel), scoreA)
            changesA = ca; changesB = cb
            DuelRanked.markPairRated(server, duel.a.uuid, duel.b.uuid)
        }
        state(server).setDirty()
        changed()

        return mapOf(
            duel.a.uuid to Change(a.streak, if (a.streak == 0) before[duel.a.uuid]!! else 0, unrated,
                changesA.firstOrNull { it.ladder == Ladder.OVERALL }),
            duel.b.uuid to Change(b.streak, if (b.streak == 0) before[duel.b.uuid]!! else 0, unrated,
                changesB.firstOrNull { it.ladder == Ladder.OVERALL }),
        )
    }

    /** Team duels: their own wins/losses/draws, kills and deaths, and (only if DuelConfig.teamDuelsRated) tiers. */
    fun recordTeam(server: MinecraftServer, duel: Duel) {
        if (!counts(duel)) return
        val all = duel.participants.associateWith { statsFor(server, it.uuid, it.name) }
        for ((part, s) in all) {
            when (duel.winnerTeam) {
                null -> s.team.draws++
                part.team -> s.team.wins++
                else -> s.team.losses++
            }
            s.team.kills += part.kills
            if (part.eliminated) s.team.deaths++
            s.lastDuel = System.currentTimeMillis()
        }
        if (config.teamDuelsRated) {
            for ((part, s) in all) {
                val score = when (duel.winnerTeam) { null -> 0.5; part.team -> 1.0; else -> 0.0 }
                val opponents = all.filterKeys { it.team != part.team }.values.toList()
                DuelRanked.rateAgainstTeam(s, opponents, score)
            }
        }
        state(server).setDirty()
        changed()
    }

    /**
     * Someone left (disconnected or forfeited) during the countdown of a duel that would have been rated: a rated
     * loss for them and a rated win for the other player. Wins/losses aren't changed (the duel never started).
     */
    fun recordDodge(server: MinecraftServer, duel: Duel, leaver: UUID) {
        val other = duel.opponentOf(leaver)
        val leaverPart = duel.get(leaver) ?: return
        if (DuelRanked.preUnratedReason(server, leaver, other.uuid, other.name, leaverPart.ip, other.ip) != null) return
        val sl = statsFor(server, leaver, leaverPart.name)
        val so = statsFor(server, other.uuid, other.name)
        DuelRanked.rate(sl, so, laddersFor(duel), 0.0)
        DuelRanked.markPairRated(server, leaver, other.uuid)
        state(server).setDirty()
        changed()
        DuelManager.player(leaver)?.sendSystemMessage(DuelText.error("Leaving a rated duel during the countdown counts as a rated loss."))
        DuelManager.player(other.uuid)?.sendSystemMessage(DuelText.info("${leaverPart.name} left during the countdown: it counts as a rated win for you."))
    }

    /** "Rated" or "Unrated: ..." for menus and requests, before the duel. */
    fun ratedPreview(server: MinecraftServer, a: ServerPlayer, b: ServerPlayer): String =
        DuelRanked.preUnratedReason(server, a.uuid, b.uuid, b.name.string, a.ipAddress, b.ipAddress)?.let { "Unrated: $it" } ?: "Rated"

    /** Keeps the stored name current so offline lookups by name work after a rename. */
    fun onJoin(player: ServerPlayer) {
        val server = player.level().server ?: return
        val s = state(server).stats[player.uuid] ?: return
        if (s.name != player.name.string) {
            s.name = player.name.string
            state(server).setDirty()
        }
    }

    fun names(server: MinecraftServer): List<String> = state(server).stats.values.map { it.name }

    private fun find(server: MinecraftServer, name: String): Pair<UUID, PlayerStats>? {
        server.playerList.getPlayer(name)?.let { p -> state(server).stats[p.uuid]?.let { return p.uuid to it } }
        return state(server).stats.entries.filter { it.value.name.equals(name, ignoreCase = true) }
            .maxByOrNull { it.value.lastDuel }?.toPair()
    }

    /** Tier shown for a player on [ladder], honouring sTierMaxPlayers (S only for the top N). */
    private fun shownTier(server: MinecraftServer, uuid: UUID, stats: PlayerStats, ladder: Ladder): Tier? {
        val tier = DuelRanked.displayTier(DuelRanked.peek(stats, ladder)) ?: return null
        val cap = config.sTierMaxPlayers
        if (tier != Tier.S || cap <= 0) return tier
        val sPlayers = state(server).stats.entries
            .mapNotNull { (u, s) -> DuelRanked.peek(s, ladder)?.takeIf { DuelRanked.displayTier(it) == Tier.S }?.let { u to DuelRanked.conservative(it) } }
            .sortedByDescending { it.second }
        return if (sPlayers.indexOfFirst { it.first == uuid } in 0 until cap) Tier.S else Tier.A
    }

    /** A whole leaderboard in rank order. Tier boards only list players who finished their placements. */
    fun board(server: MinecraftServer, kind: BoardKind): List<BoardEntry> {
        val all = state(server).stats.entries.filter { it.value.duels > 0 }.map { it.toPair() }
        val ladder = kind.ladder
        if (ladder != null) {
            return all
                .mapNotNull { (u, s) -> shownTier(server, u, s, ladder)?.let { Triple(u, s, it) } }
                .sortedWith(compareByDescending<Triple<UUID, PlayerStats, Tier>> { it.third }
                    .thenByDescending { DuelRanked.conservative(DuelRanked.peek(it.second, ladder)!!) }
                    .thenBy { it.second.name.lowercase() })
                .map { (u, s, t) -> BoardEntry(u, s, t, t.text(), DuelRanked.progress(DuelRanked.peek(s, ladder)!!, t)) }
        }
        val sorted = when (kind) {
            BoardKind.STREAK -> all.sortedWith(compareByDescending<Pair<UUID, PlayerStats>> { it.second.bestStreak }
                .thenByDescending { it.second.streak }.thenByDescending { it.second.wins }.thenBy { it.second.name.lowercase() })
            else -> all.sortedWith(compareByDescending<Pair<UUID, PlayerStats>> { it.second.wins }.thenBy { it.second.name.lowercase() })
        }
        return sorted.map { (u, s) ->
            val value = if (kind == BoardKind.STREAK) "${s.bestStreak} in a row" + (if (s.streak > 0) " (now ${s.streak})" else "")
                else "${s.wins} win${if (s.wins == 1) "" else "s"}"
            BoardEntry(u, s, null, Component.literal(value).withStyle(ChatFormatting.YELLOW), null)
        }
    }

    /** What [uuid] shows on [kind] when they're not on it yet: "Unranked (2/5 placement duels)" / "No duels yet". */
    fun notOnBoard(server: MinecraftServer, kind: BoardKind, uuid: UUID): String {
        val s = state(server).stats[uuid] ?: return "No duels yet"
        val ladder = kind.ladder ?: return "No duels yet"
        val games = DuelRanked.peek(s, ladder)?.games ?: 0
        return "Unranked ($games/${config.placementMatches} placement duels)"
    }

    /** Leaderboards changed (a duel was recorded, stats reset, a season started): placed boards refresh soon. */
    private fun changed() = DuelBoards.markDirty()

    // Summary line

    /** The post-match line about tiers, e.g. "Tier B · 64% to A (▲5%)", "Promoted to Tier A!", "Placement 3/5". */
    fun summaryLine(change: Change): Component? {
        change.unratedReason?.let { return Component.literal(" Unrated: $it").withStyle(ChatFormatting.DARK_GRAY) }
        val c = change.overall ?: return null
        val line = Component.literal(" ")
        when {
            c.after == null -> line.append(Component.literal("Placement ${c.games.coerceAtMost(config.placementMatches)}/${config.placementMatches}").withStyle(ChatFormatting.GRAY))
                .append(Component.literal(" · your tier appears after ${config.placementMatches} rated duels").withStyle(ChatFormatting.DARK_GRAY))
            c.event == DuelRanked.TierEvent.PLACED -> line.append(Component.literal("Placed in ").withStyle(ChatFormatting.YELLOW)).append(c.after.text())
                .append(Component.literal(" 🎉").withStyle(ChatFormatting.YELLOW))
            c.event == DuelRanked.TierEvent.PROMOTED -> line.append(Component.literal("Promoted to ").withStyle(ChatFormatting.GOLD)).append(c.after.text())
                .append(Component.literal("! 🎉").withStyle(ChatFormatting.GOLD))
            c.event == DuelRanked.TierEvent.DEMOTED -> line.append(Component.literal("Dropped to ").withStyle(ChatFormatting.RED)).append(c.after.text())
            else -> {
                line.append(c.after.text())
                val p = c.progressAfter
                if (p != null) {
                    line.append(Component.literal(" · $p% to ${Tier.entries[c.after.ordinal + 1].name}").withStyle(ChatFormatting.GRAY))
                    val before = c.progressBefore
                    if (before != null && c.before == c.after && before != p) {
                        val d = p - before
                        line.append(Component.literal(if (d > 0) " (▲$d%)" else " (▼${-d}%)").withStyle(if (d > 0) ChatFormatting.GREEN else ChatFormatting.RED))
                    }
                } else line.append(Component.literal(" · top tier").withStyle(ChatFormatting.GRAY))
            }
        }
        return line
    }

    /** Server-wide news for reaching a tier in DuelConfig.broadcastTierUps (Overall ladder). */
    fun tierUpNews(name: String, change: Change?): Component? {
        val c = change?.overall ?: return null
        if (c.event != DuelRanked.TierEvent.PROMOTED && c.event != DuelRanked.TierEvent.PLACED) return null
        val tier = c.after ?: return null
        if (config.broadcastTierUps.none { it.equals(tier.name, ignoreCase = true) }) return null
        return DuelText.prefixed(Component.literal("🏆 $name reached ").withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD).append(tier.text())
            .append(Component.literal("!").withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD)))
    }

    // /duel stats

    fun showStats(viewer: ServerPlayer, name: String?) {
        val server = viewer.level().server ?: return
        val lookup = name ?: viewer.name.string
        val (uuid, s) = find(server, lookup)
            ?: return viewer.sendSystemMessage(DuelText.error(if (name == null) "You haven't finished a duel yet." else "$lookup hasn't finished a duel yet."))
        val winRate = if (s.duels > 0) (s.wins * 100.0 / s.duels).roundToInt() else 0
        val favourite = s.modes.maxByOrNull { it.value }?.key?.let { WinCondition.byId(it)?.label }

        fun row(vararg parts: String): Component {
            val t = Component.literal(" ")
            parts.toList().chunked(2).forEachIndexed { i, (label, value) ->
                if (i > 0) t.append(Component.literal("   "))
                t.append(Component.literal("$label ").withStyle(ChatFormatting.GRAY)).append(Component.literal(value).withStyle(ChatFormatting.WHITE))
            }
            return t
        }

        viewer.sendSystemMessage(Component.literal("━━━━━━━━ ${s.name}'s duel stats ━━━━━━━━").withStyle(ChatFormatting.GOLD))
        // Tiers: Overall always, other ladders once played.
        for (ladder in Ladder.entries) {
            val r = DuelRanked.peek(s, ladder)
            if (ladder != Ladder.OVERALL && (r == null || r.games == 0)) continue
            viewer.sendSystemMessage(tierRow(server, uuid, s, ladder))
        }
        viewer.sendSystemMessage(row("Record", "${s.wins}W · ${s.losses}L · ${s.draws}D ($winRate%)", "Duels", "${s.duels}"))
        if (s.team.duels > 0) viewer.sendSystemMessage(row("Team duels", "${s.team.wins}W · ${s.team.losses}L · ${s.team.draws}D",
            "Kills", "${s.team.kills}", "Deaths", "${s.team.deaths}"))
        viewer.sendSystemMessage(row("Win streak", if (s.streak > 0) "${s.streak} 🔥" else "0", "Best", "${s.bestStreak}"))
        viewer.sendSystemMessage(row("Totems popped", "${s.pops}", "Made opponents pop", "${s.popsCaused}"))
        viewer.sendSystemMessage(row("Hits", "%,d".format(s.hits), "Damage", "%,d ❤".format((s.damage / 2).roundToInt()),
            "Fight time", DuelText.formatTime((s.fightTicks.coerceAtMost(Int.MAX_VALUE.toLong())).toInt())))
        favourite?.let { viewer.sendSystemMessage(row("Favourite mode", it)) }
        if (uuid != viewer.uuid) {
            DuelManager.player(uuid)?.let { other ->
                viewer.sendSystemMessage(Component.literal(" " + ratedPreview(server, viewer, other) + " for a duel between you two.").withStyle(ChatFormatting.DARK_GRAY))
            }
        }
        viewer.sendSystemMessage(Component.literal(" ")
            .append(DuelText.button("Leaderboard", ChatFormatting.AQUA, "/duel top", "Open the leaderboard"))
            .apply {
                if (uuid != viewer.uuid && DuelManager.player(uuid) != null) {
                    append(Component.literal("  ")).append(DuelText.button("Challenge", ChatFormatting.GREEN, "/duel ${s.name}", "Open the duel menu"))
                }
            })
        viewer.sendSystemMessage(Component.literal("━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━").withStyle(ChatFormatting.GOLD))
    }

    private fun tierRow(server: MinecraftServer, uuid: UUID, s: PlayerStats, ladder: Ladder): Component {
        val r = DuelRanked.peek(s, ladder)
        val line = Component.literal(" ${ladder.label} ").withStyle(ChatFormatting.GRAY)
        val tier = shownTier(server, uuid, s, ladder)
        if (r == null || tier == null) {
            val games = r?.games ?: 0
            line.append(Component.literal("Unranked").withStyle(ChatFormatting.DARK_GRAY, ChatFormatting.BOLD))
                .append(Component.literal(" ($games/${config.placementMatches} placement duels)").withStyle(ChatFormatting.DARK_GRAY))
        } else {
            line.append(tier.text())
            val kind = BoardKind.entries.first { it.ladder == ladder }
            val rank = board(server, kind).indexOfFirst { it.uuid == uuid } + 1
            if (rank > 0) line.append(Component.literal(" #$rank").withStyle(ChatFormatting.WHITE))
            DuelRanked.progress(r,
                tier)?.let { line.append(Component.literal(" · $it% to ${Tier.entries[tier.ordinal + 1].name}").withStyle(ChatFormatting.GRAY)) }
            if (DuelRanked.atRisk(r, tier)) line.append(Component.literal(" ⚠ at risk").withStyle(ChatFormatting.RED))
        }
        Tier.byName(r?.seasonTier)?.let { line.append(Component.literal("  last season: ").withStyle(ChatFormatting.DARK_GRAY)).append(Component.literal(it.name).withStyle(it.color)) }
        return line
    }

    // /duel top

    /** `/duel top [board]`: the leaderboard menu (DuelTopMenu). */
    fun showTop(viewer: ServerPlayer, boardId: String?) {
        val kind = if (boardId == null) BoardKind.OVERALL else BoardKind.byId(boardId)
            ?: return viewer.sendSystemMessage(DuelText.error("Unknown leaderboard. Use: ${BoardKind.entries.joinToString { it.id }}"))
        DuelTopMenu.open(viewer, kind)
    }

    // Admin

    /** Wipes one player's record. Returns the stored name, or null if they had none. */
    fun reset(server: MinecraftServer, name: String): String? {
        val (uuid, s) = find(server, name) ?: return null
        state(server).stats.remove(uuid)
        state(server).setDirty()
        changed()
        return s.name
    }

    /** `/duel admin rating <player> [ladder]`: the hidden numbers. */
    fun adminRating(admin: ServerPlayer, name: String, ladderId: String?) {
        val server = admin.level().server ?: return
        val (_, s) = find(server, name) ?: return admin.sendSystemMessage(DuelText.error("$name has no duel stats."))
        val ladders = if (ladderId == null) Ladder.entries else listOfNotNull(Ladder.byId(ladderId)
            ?: return admin.sendSystemMessage(DuelText.error("Unknown ladder. Use: ${Ladder.entries.joinToString { it.id }}")))
        admin.sendSystemMessage(DuelText.prefixed(Component.literal("${s.name}'s hidden ratings").withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD)))
        for (ladder in ladders) {
            val r = DuelRanked.peek(s, ladder) ?: continue
            admin.sendSystemMessage(Component.literal("   ${ladder.label}: ").withStyle(ChatFormatting.GRAY).append(Component.literal(DuelRanked.describeRaw(r)).withStyle(ChatFormatting.WHITE)))
        }
    }
}
