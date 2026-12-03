package io.github.skullyy.smpduels

import io.github.skullyy.smpduels.data.DuelSavedState
import io.github.skullyy.smpduels.data.LadderRating
import io.github.skullyy.smpduels.data.PlayerStats
import io.github.skullyy.smpduels.model.Duel
import io.github.skullyy.smpduels.model.EndReason
import java.util.UUID
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt
import net.minecraft.server.MinecraftServer
import net.minecraft.network.chat.Component
import net.minecraft.ChatFormatting

/** Separate ratings per kind of duel. Every rated 1v1 also counts on OVERALL. */
enum class Ladder(val id: String, val label: String) {
    OVERALL("overall", "Overall"),
    OPEN("open", "Open duels"),
    SWORD("sword", "Sword"),
    AXE("axe", "Axe"),
    UHC("uhc", "UHC");

    companion object {
        fun byId(id: String?): Ladder? = entries.firstOrNull { it.id.equals(id, ignoreCase = true) }
    }
}

/** Visible tiers, lowest first. */
enum class Tier(val color: ChatFormatting) {
    F(ChatFormatting.DARK_GRAY), E(ChatFormatting.GRAY), D(ChatFormatting.WHITE), C(ChatFormatting.GREEN),
    B(ChatFormatting.AQUA), A(ChatFormatting.LIGHT_PURPLE), S(ChatFormatting.GOLD);

    fun text(): Component = Component.literal("Tier $name").withStyle(color, ChatFormatting.BOLD)

    companion object {
        fun byName(name: String?): Tier? = entries.firstOrNull { it.name == name }
    }
}

/**
 * The ranked system: a hidden Glicko-2 rating per ladder, shown only as a letter tier.
 *
 * - Tiers come from the conservative score `CR = rating − 2 × deviation`, so a player's tier climbs as the system
 *   gets surer of them (more games → lower deviation), but never past their real skill.
 * - Unranked until [DuelConfig.placementMatches] rated duels on that ladder.
 * - Promotion is immediate; demotion needs CR [DuelConfig.demotionBuffer] below the tier floor and not within
 *   [DuelConfig.promotionProtectionMatches] duels of a promotion.
 * - Deviation grows every day without a rated duel (capped at 350), so inactive players slowly slide.
 * - Anti-farming: one rated duel per pair per [DuelConfig.ratedPairCooldownHours] across all ladders, a minimum amount
 *   of fighting, and no rating between accounts on the same IP.
 */
object DuelRanked {
    private const val SCALE = 173.7178
    private const val MAX_RD = 350.0
    private const val MIN_RD = 30.0
    private const val DAY_MS = 86_400_000L
    private val config get() = Duels.config

    // Ratings

    /** The player's rating on [ladder], created on first use. Players who only have the old Elo get it carried over once. */
    fun rating(stats: PlayerStats, ladder: Ladder): LadderRating {
        if (stats.ratings.isEmpty() && stats.duels > 0) migrate(stats)
        return stats.ratings.getOrPut(ladder.id) { LadderRating() }
    }

    /** Ratings only read for display, without creating entries. */
    fun peek(stats: PlayerStats, ladder: Ladder): LadderRating? {
        if (stats.ratings.isEmpty() && stats.duels > 0) migrate(stats)
        return stats.ratings[ladder.id]
    }

    /** Old Elo → μ = 1500 + (elo − 1000), RD 200, on Open and Overall. Their duels count as played games. */
    private fun migrate(stats: PlayerStats) {
        for (ladder in listOf(Ladder.OPEN, Ladder.OVERALL)) {
            val r = LadderRating(mu = 1500.0 + (stats.rating - 1000.0), rd = 200.0, games = stats.duels, lastRated = stats.lastDuel)
            if (r.games >= config.placementMatches) r.tier = tierFor(conservative(r)).name
            stats.ratings[ladder.id] = r
        }
    }

    /** Deviation now, including growth for every full day since the last rated duel. */
    fun currentRd(r: LadderRating, nowMs: Long = System.currentTimeMillis()): Double {
        if (r.lastRated <= 0) return r.rd
        val days = ((nowMs - r.lastRated) / DAY_MS).coerceAtLeast(0)
        if (days == 0L) return r.rd
        val phi = r.rd / SCALE
        return min(sqrt(phi * phi + days * r.vol * r.vol) * SCALE, MAX_RD)
    }

    fun conservative(r: LadderRating, nowMs: Long = System.currentTimeMillis()): Double = r.mu - 2 * currentRd(r, nowMs)

    /**
     * One Glicko-2 update of [a] against [b] with score [s] (1 win, 0 loss, 0.5 draw; between for performance).
     * Returns the new (mu, rd, vol) without changing [a], so both players can be updated from the old values.
     */
    private fun glicko(a: LadderRating, b: LadderRating, s: Double, nowMs: Long): Triple<Double, Double, Double> {
        val mu = (a.mu - 1500.0) / SCALE
        val phi = currentRd(a, nowMs) / SCALE
        val sigma = a.vol
        val muJ = (b.mu - 1500.0) / SCALE
        val phiJ = currentRd(b, nowMs) / SCALE

        val g = 1.0 / sqrt(1.0 + 3.0 * phiJ * phiJ / (Math.PI * Math.PI))
        val e = 1.0 / (1.0 + exp(-g * (mu - muJ)))
        val v = 1.0 / (g * g * e * (1.0 - e))
        val delta = v * g * (s - e)

        // New volatility (Glickman's Illinois iteration).
        val tau = config.ratingTau.coerceIn(0.2, 1.5)
        val aLn = ln(sigma * sigma)
        fun f(x: Double): Double {
            val ex = exp(x)
            val d = phi * phi + v + ex
            return ex * (delta * delta - phi * phi - v - ex) / (2 * d * d) - (x - aLn) / (tau * tau)
        }
        var lo = aLn
        var hi: Double
        if (delta * delta > phi * phi + v) {
            hi = ln(delta * delta - phi * phi - v)
        } else {
            var k = 1
            while (f(aLn - k * tau) < 0 && k < 100) k++
            hi = aLn - k * tau
        }
        var fLo = f(lo)
        var fHi = f(hi)
        var guard = 0
        while (abs(hi - lo) > 1e-6 && guard++ < 100) {
            val c = lo + (lo - hi) * fLo / (fHi - fLo)
            val fC = f(c)
            if (fC * fHi < 0) { lo = hi; fLo = fHi } else { fLo /= 2 }
            hi = c; fHi = fC
        }
        val newSigma = exp(lo / 2)

        val phiStar = sqrt(phi * phi + newSigma * newSigma)
        val newPhi = 1.0 / sqrt(1.0 / (phiStar * phiStar) + 1.0 / v)
        val newMu = mu + newPhi * newPhi * g * (s - e)
        return Triple(newMu * SCALE + 1500.0, (newPhi * SCALE).coerceIn(MIN_RD, MAX_RD), newSigma)
    }

    // Tiers

    private fun floors(): List<Pair<Tier, Int>> = Tier.entries.reversed().mapNotNull { t ->
        config.tierThresholds[t.name]?.let { t to it }
    }

    /** The lowest score for [tier]. F's "floor" is one tier-width under E's, for progress bars. */
    fun floor(tier: Tier): Double {
        config.tierThresholds[tier.name]?.let { return it.toDouble() }
        val e = config.tierThresholds["E"] ?: 1050
        val d = config.tierThresholds["D"] ?: 1200
        return (e - (d - e)).toDouble()
    }

    fun tierFor(cr: Double): Tier = floors().firstOrNull { cr >= it.second }?.first ?: Tier.F

    /** The tier to show right now (null = Unranked). Inactivity can drop it below the stored tier. */
    fun displayTier(r: LadderRating?, nowMs: Long = System.currentTimeMillis()): Tier? {
        if (r == null || r.games < config.placementMatches) return null
        val stored = Tier.byName(r.tier) ?: return tierFor(conservative(r, nowMs))
        val cr = conservative(r, nowMs)
        return if (cr < floor(stored) - config.demotionBuffer) minOf(stored, tierFor(cr + config.demotionBuffer)) else stored
    }

    /** Percent of the way from [tier]'s floor to the next tier's (0–99), or null for S. */
    fun progress(r: LadderRating, tier: Tier, nowMs: Long = System.currentTimeMillis()): Int? {
        if (tier == Tier.S) return null
        val next = Tier.entries[tier.ordinal + 1]
        val lo = floor(tier)
        val hi = floor(next)
        if (hi <= lo) return 0
        return (((conservative(r, nowMs) - lo) / (hi - lo)) * 100).toInt().coerceIn(0, 99)
    }

    /** True while the score is under the tier's floor (one bad stretch from demotion). */
    fun atRisk(r: LadderRating, tier: Tier): Boolean = conservative(r) < floor(tier)

    enum class TierEvent { PLACED, PROMOTED, DEMOTED }

    /** After a rated duel: placements, promotion and demotion (with buffer and protection). */
    private fun updateTier(r: LadderRating): TierEvent? {
        if (r.games < config.placementMatches) { r.tier = ""; return null }
        val cr = conservative(r)
        val target = tierFor(cr)
        val current = Tier.byName(r.tier)
        return when {
            current == null -> { r.tier = target.name; r.sincePromotion = 0; TierEvent.PLACED }
            target > current -> { r.tier = target.name; r.sincePromotion = 0; TierEvent.PROMOTED }
            else -> {
                r.sincePromotion++
                if (target < current && r.sincePromotion >= config.promotionProtectionMatches && cr < floor(current) - config.demotionBuffer) {
                    r.tier = minOf(current, tierFor(cr + config.demotionBuffer)).name
                    TierEvent.DEMOTED
                } else null
            }
        }
    }

    /** What one rated duel did to one player's rating on one ladder. */
    class LadderChange(val ladder: Ladder, val before: Tier?, val after: Tier?, val progressBefore: Int?, val progressAfter: Int?,
                       val games: Int, val event: TierEvent?)

    /**
     * Rates one match between [a] and [b] on [ladders]. [scoreA] is a's score (b gets 1 − scoreA).
     * Returns the changes for a and b.
     */
    fun rate(statsA: PlayerStats, statsB: PlayerStats, ladders: List<Ladder>, scoreA: Double): Pair<List<LadderChange>, List<LadderChange>> {
        val now = System.currentTimeMillis()
        val outA = ArrayList<LadderChange>()
        val outB = ArrayList<LadderChange>()
        for (ladder in ladders) {
            val ra = rating(statsA, ladder)
            val rb = rating(statsB, ladder)
            val beforeA = displayTier(ra, now)
            val beforeB = displayTier(rb, now)
            val progA = beforeA?.let { progress(ra, it, now) }
            val progB = beforeB?.let { progress(rb, it, now) }
            val (muA, rdA, volA) = glicko(ra, rb, scoreA, now)
            val (muB, rdB, volB) = glicko(rb, ra, 1.0 - scoreA, now)
            ra.mu = muA; ra.rd = rdA; ra.vol = volA; ra.games++; ra.lastRated = now
            rb.mu = muB; rb.rd = rdB; rb.vol = volB; rb.games++; rb.lastRated = now
            // A stored tier that inactivity already lowered for display is made official before the new result applies.
            beforeA?.let { if (Tier.byName(ra.tier) != null && it < Tier.byName(ra.tier)!!) ra.tier = it.name }
            beforeB?.let { if (Tier.byName(rb.tier) != null && it < Tier.byName(rb.tier)!!) rb.tier = it.name }
            val evA = updateTier(ra)
            val evB = updateTier(rb)
            val afterA = displayTier(ra, now)
            val afterB = displayTier(rb, now)
            outA += LadderChange(ladder, beforeA, afterA, progA, afterA?.let { progress(ra, it, now) }, ra.games, evA)
            outB += LadderChange(ladder, beforeB, afterB, progB, afterB?.let { progress(rb, it, now) }, rb.games, evB)
        }
        return outA to outB
    }

    /**
     * Team duels (only with DuelConfig.teamDuelsRated): rates one player against the average of the other team,
     * on the Overall ladder. Returns the change.
     */
    fun rateAgainstTeam(stats: PlayerStats, opponents: List<PlayerStats>, score: Double): LadderChange? {
        if (opponents.isEmpty()) return null
        val now = System.currentTimeMillis()
        val r = rating(stats, Ladder.OVERALL)
        val opp = opponents.map { rating(it, Ladder.OVERALL) }
        val virtual = LadderRating(mu = opp.map { it.mu }.average(), rd = opp.map { currentRd(it, now) }.average(), lastRated = now)
        val before = displayTier(r, now)
        val progBefore = before?.let { progress(r, it, now) }
        val (mu, rd, vol) = glicko(r, virtual, score, now)
        r.mu = mu; r.rd = rd; r.vol = vol; r.games++; r.lastRated = now
        before?.let { if (Tier.byName(r.tier) != null && it < Tier.byName(r.tier)!!) r.tier = it.name }
        val ev = updateTier(r)
        val after = displayTier(r, now)
        return LadderChange(Ladder.OVERALL, before, after, progBefore, after?.let { progress(r, it, now) }, r.games, ev)
    }

    /** The match score for the winner: 1 − w + w × dominance (forfeits and disconnects are a full 1). */
    fun winnerScore(duel: Duel, winner: UUID): Double {
        if (duel.endReason == EndReason.FORFEIT || duel.endReason == EndReason.DISCONNECT) return 1.0
        val w = duel.get(winner) ?: return 1.0
        val l = duel.opponentOf(winner)
        val parts = ArrayList<Double>()
        parts += (w.finalHealth / 20.0).coerceIn(0.0, 1.0)
        if (w.pops + l.pops > 0) parts += (l.pops - w.pops).coerceIn(0, 3) / 3.0
        val total = w.damageDealt + l.damageDealt
        parts += if (total > 0f) (w.damageDealt / total).toDouble() else 0.5
        val weight = config.performanceWeight.coerceIn(0.0, 0.5)
        return 1.0 - weight + weight * parts.average()
    }

    // Anti-farming

    private fun pairKey(a: UUID, b: UUID): String = if (a.toString() < b.toString()) "$a|$b" else "$b|$a"

    /** Millis until [a] and [b] can have another rated duel (0 = now). */
    fun pairCooldownMs(server: MinecraftServer, a: UUID, b: UUID): Long {
        val last = DuelSavedState.get(server).ratedPairs[pairKey(a, b)] ?: return 0
        val until = last + config.ratedPairCooldownHours.coerceAtLeast(0) * 3_600_000L
        return max(0, until - System.currentTimeMillis())
    }

    fun markPairRated(server: MinecraftServer, a: UUID, b: UUID) {
        val st = DuelSavedState.get(server)
        val now = System.currentTimeMillis()
        val keep = config.ratedPairCooldownHours.coerceAtLeast(0) * 3_600_000L
        st.ratedPairs.values.removeIf { now - it > keep }
        st.ratedPairs[pairKey(a, b)] = now
        st.setDirty()
    }

    fun formatWait(ms: Long): String {
        val minutes = (ms / 60_000).coerceAtLeast(1)
        return if (minutes >= 60) "${(minutes + 59) / 60}h" else "${minutes}m"
    }

    /**
     * Why a duel between [a] and [b] (with [aName]/[bName], IPs [ipA]/[ipB]) won't be rated before it starts, or null.
     * The "enough fighting" rule is checked when it ends.
     */
    fun preUnratedReason(server: MinecraftServer, a: UUID, b: UUID, bName: String, ipA: String, ipB: String): String? {
        val wait = pairCooldownMs(server, a, b)
        if (wait > 0) return "already had a rated duel vs $bName today (next in ${formatWait(wait)})"
        if (!config.ratedSameIp && ipA.isNotEmpty() && ipA == ipB) return "same network as $bName"
        return null
    }

    // Seasons

    /** Starts the first season, or a new one when the current has run its length. Soft reset: RD back up to 200. */
    fun checkSeason(server: MinecraftServer) {
        val days = config.seasonLengthDays
        if (days <= 0) return
        val st = DuelSavedState.get(server)
        val now = System.currentTimeMillis()
        if (st.season == 0 || st.seasonStart == 0L) {
            st.season = 1; st.seasonStart = now; st.setDirty()
            return
        }
        if (now - st.seasonStart < days * DAY_MS) return
        for (stats in st.stats.values) {
            for (r in stats.ratings.values) {
                r.seasonTier = displayTier(r, now)?.name ?: ""
                r.rd = max(currentRd(r, now), 200.0)
                r.lastRated = now
            }
        }
        st.season++
        st.seasonStart = now
        st.setDirty()
        DuelBoards.markDirty()
        server.playerList.broadcastSystemMessage(DuelText.prefixed(
            Component.literal("Duel season ${st.season} has started! Tiers have been soft-reset; last season's tiers are kept as badges.").withStyle(ChatFormatting.GOLD)), false)
    }

    /** Admin view of the raw numbers. */
    fun describeRaw(r: LadderRating): String {
        val now = System.currentTimeMillis()
        return "μ ${r.mu.roundToInt()} · RD ${currentRd(r, now).roundToInt()} (stored ${r.rd.roundToInt()}) · σ ${"%.4f".format(r.vol)} · " +
            "CR ${conservative(r, now).roundToInt()} · games ${r.games} · tier ${displayTier(r, now)?.name ?: "Unranked"}" +
            " (stored ${r.tier.ifEmpty { "-" }}, ${r.sincePromotion} since promotion)"
    }
}
