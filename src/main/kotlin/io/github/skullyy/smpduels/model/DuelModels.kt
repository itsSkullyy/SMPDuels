package io.github.skullyy.smpduels.model

import com.mojang.serialization.Codec
import com.mojang.serialization.codecs.RecordCodecBuilder
import io.github.skullyy.smpduels.Duels
import java.util.UUID
import net.minecraft.resources.ResourceKey
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.phys.Vec3
import net.minecraft.world.level.Level

/** KIT: a kit duel, fought on a copy of a kit map in the duel_maps dimension. */
enum class DuelLocation { ARENA, WILD, KIT }

enum class WinCondition(val label: String, val id: String, val popLimit: Int) {
    DEATH("To the death", "death", 0),
    POP_1("First to pop 1", "pop1", 1),
    POP_2("First to pop 2", "pop2", 2),
    POP_3("First to pop 3", "pop3", 3),
    TOTEMS_EXHAUSTED("Until out of totems", "totems", 0);

    /** One-line explanation shown in requests and (later) the setup menu. */
    val explanation: String get() = when (this) {
        DEATH -> "Totems pop as normal. You lose when you take a hit no totem can save."
        POP_1, POP_2, POP_3 -> "You lose when your ${ordinalWord(popLimit)} totem pops, or on a hit no totem can save."
        TOTEMS_EXHAUSTED -> "You lose when you pop your last totem, or on a hit no totem can save."
    }

    companion object {
        fun byId(id: String): WinCondition? = entries.firstOrNull { it.id.equals(id, ignoreCase = true) }
        private fun ordinalWord(n: Int) = when (n) { 1 -> "1st"; 2 -> "2nd"; 3 -> "3rd"; else -> "${n}th" }
    }
}

enum class Stakes(val label: String) {
    KEEP("Keep inventories"),
    LOOT("Loot"),
    /** Loot, and the loser is permanently dead (hardcore servers). */
    HARDCORE("Hardcore");

    /** The winner takes the loser's items. */
    val takesLoot get() = this == LOOT || this == HARDCORE
}

/** Rules all players agreed to. */
data class DuelSettings(
    val location: DuelLocation = DuelLocation.ARENA,
    val winCondition: WinCondition = WinCondition.DEATH,
    val stakes: Stakes = Stakes.KEEP,
    val wager: Boolean = false,
    /** 0 = no limit. */
    val timeLimitMinutes: Int,
    val allowSpectators: Boolean = true,
    /** Health bossbars and hearts above heads (only used when the server's healthIndicators is PER_DUEL). */
    val healthDisplay: Boolean = true,
    /** Ids of the per-duel bans (DuelConfig.duelRuleToggles) the challenger switched on. */
    val bans: Set<String> = emptySet(),
    /** Players per team: 1 for a normal duel, 2 or 3 for team duels. */
    val teamSize: Int = 1,
    /** Team duels: whether teammates can hurt each other. */
    val friendlyFire: Boolean = false,
    /** Team duels: the last player standing on a team gets Resistance while outnumbered (DuelConfig.lastStand*). */
    val lastStand: Boolean = true,
    /** Kit duels: the kit id (sword, axe, uhc...). Null = fight with your own inventory. */
    val kit: String? = null,
    /** Never changes tiers (the unranked kit queue). */
    val unrated: Boolean = false,
    /** Own-inventory duels: shulker boxes and ender chests can be placed and opened mid-fight (DuelConfig.restocksEnabled). */
    val restocks: Boolean = false,
    /** Kit duels: first to this many round wins (1 = one fight, up to [MAX_ROUNDS]). 0 = Freeplay: rounds go on until someone leaves. */
    val rounds: Int = 1,
) {
    /** Rounds needed to win the match. */
    val roundsToWin get() = rounds.coerceAtLeast(1)

    /** A kit 1v1 played over several rounds (first to 2+ or Freeplay). */
    val multiRound get() = kit != null && !isTeam && (rounds > 1 || rounds <= 0)

    /** Kit 1v1 with endless rounds until one player leaves; the round score decides it and it's never rated. */
    val freeplay get() = kit != null && !isTeam && rounds <= 0

    /** "First to 3", "Freeplay", or null for one round. */
    val roundsLabel: String? get() = when {
        freeplay -> "Freeplay"
        multiRound -> "First to $rounds"
        else -> null
    }

    val isTeam get() = teamSize > 1

    companion object {
        const val MAX_ROUNDS = 99
    }

    fun summary(): String = buildString {
        if (isTeam) append("${teamSize}v$teamSize · ")
        if (kit != null) append("${Duels.config.kits[kit]?.name ?: kit} kit · ")
        append(when (location) { DuelLocation.ARENA -> "Arena"; DuelLocation.WILD -> "Wild"; DuelLocation.KIT -> "Kit map" })
        append(" · ").append(winCondition.label)
        append(" · ").append(stakes.label)
        if (wager) append(" · Wager")
        append(" · ").append(if (timeLimitMinutes > 0) "$timeLimitMinutes min" else "No time limit")
        if (!allowSpectators) append(" · Private")
        if (bans.isNotEmpty()) append(" · ${bans.size} ban${if (bans.size == 1) "" else "s"}")
        roundsLabel?.let { append(" · ").append(it) }
        if (restocks) append(" · Restocks")
        if (isTeam && friendlyFire) append(" · Friendly fire")
        if (unrated) append(" · Unranked")
    }
}

/** A position + facing in a specific dimension. Used for arena spawns and return points. */
data class Spot(val world: ResourceKey<Level>, val pos: Vec3, val yaw: Float, val pitch: Float) {
    companion object {
        val CODEC: Codec<Spot> = RecordCodecBuilder.create { i ->
            i.group(
                Level.RESOURCE_KEY_CODEC.fieldOf("dimension").forGetter(Spot::world),
                Vec3.CODEC.fieldOf("pos").forGetter(Spot::pos),
                Codec.FLOAT.fieldOf("yaw").forGetter(Spot::yaw),
                Codec.FLOAT.fieldOf("pitch").forGetter(Spot::pitch),
            ).apply(i, ::Spot)
        }

        fun of(player: ServerPlayer): Spot =
            Spot(player.level().dimension(), player.position(), player.yRot, player.xRot)
    }
}

class DuelRequest(
    val sender: UUID,
    val senderName: String,
    val target: UUID,
    val targetName: String,
    val settings: DuelSettings,
    val createdTick: Int,
)

/** One player in a matchup: team 0 is the challenger's side, team 1 the other. */
class Member(val uuid: UUID, val name: String, val team: Int)

/**
 * Who fights whom, with what rules: what the lobby, the queue and the duel start work on. A 1v1 is a matchup with
 * one member per team; team duels have 2 or 3.
 */
class Matchup(
    val members: List<Member>,
    val settings: DuelSettings,
    val createdTick: Int,
    val quick: Boolean = false,
    /** From the kit queue: "sword:ranked" / "uhc:unranked" (short Ready Up; a call-off requeues the other player). */
    val kitQueue: String? = null,
) {
    val isTeam get() = members.size > 2
    val uuids get() = members.map { it.uuid }
    fun team(t: Int) = members.filter { it.team == t }
    fun has(uuid: UUID) = members.any { it.uuid == uuid }
    fun member(uuid: UUID) = members.firstOrNull { it.uuid == uuid }
    fun nameOf(uuid: UUID) = member(uuid)?.name ?: "?"
    /** The challenger (team 0's first member) and, for 1v1, the challenged player. */
    val leader get() = members.first()
    fun teamNames(t: Int) = team(t).joinToString(" & ") { it.name }
    fun title(): String = "${teamNames(0)} vs ${teamNames(1)}"
    fun withSettings(s: DuelSettings) = Matchup(members, s, createdTick, quick, kitQueue)

    companion object {
        fun of(request: DuelRequest) = Matchup(
            listOf(Member(request.sender, request.senderName, 0), Member(request.target, request.targetName, 1)),
            request.settings, request.createdTick,
        )
    }
}

/**
 * A team duel being put together: the leader invited everyone in [members]; the duel starts once all of them have
 * accepted. Everyone who accepted (and the leader) is reserved and inventory-locked while it's pending.
 */
class TeamRequest(val id: Int, val members: List<Member>, val settings: DuelSettings, val createdTick: Int) {
    val leader get() = members.first()
    val accepted = linkedSetOf(members.first().uuid)
    fun pending() = members.filter { it.uuid !in accepted }
    fun has(uuid: UUID) = members.any { it.uuid == uuid }
    fun toMatchup() = Matchup(members, settings, createdTick)
}

enum class DuelPhase { COUNTDOWN, FIGHTING, ENDING }

class Participant(
    val uuid: UUID,
    val name: String,
    val returnPoint: Spot,
    val spawn: Spot,
    val ip: String = "",
    /** 0 or 1. */
    val team: Int = 0,
) {
    var hits = 0
    var damageDealt = 0f
    /** Health when the duel ended, for the summary. */
    var finalHealth = 0f
    var pops = 0
    var online = true

    // Team duels
    /** Knocked out of a team duel: a spectator of it until it ends. */
    var eliminated = false
    var kills = 0
    /** Damage taken from each opponent, for kill credit. */
    val damageFrom = HashMap<UUID, Float>()
    var lastAttacker: UUID? = null
    var lastAttackTick = 0
    /** Golden apples / heads eaten this duel, by item id (kill rewards refund a share). */
    val eaten = HashMap<String, Int>()
}

enum class EndReason { DEFEATED, POPPED_OUT, FORFEIT, DISCONNECT, TIME_LIMIT, DOUBLE_KO, CANCELLED, ADMIN, SERVER_STOP, VOTE_DRAW, LEFT_FREEPLAY }

/** A team duel paused after a disconnect: the remaining players vote on calling it a draw. */
class DrawVote(val endsTick: Int, val voters: Set<UUID>) {
    val draw = HashSet<UUID>()
    val fight = HashSet<UUID>()
}

class Duel(val members: List<Participant>, val settings: DuelSettings, startTick: Int) {
    /** 1v1 duels: the two players (team 0 and team 1). */
    constructor(a: Participant, b: Participant, settings: DuelSettings, startTick: Int) : this(listOf(a, b), settings, startTick)

    val a: Participant get() = members.first { it.team == 0 }
    val b: Participant get() = members.first { it.team == 1 }
    val isTeam get() = members.size > 2
    val createdTick = startTick
    var phase = DuelPhase.COUNTDOWN
    var phaseStartTick = startTick
    var fightStartTick = -1

    /** Players who took a lethal hit this tick. Resolved at the end of the tick so a double KO is a draw. */
    val pendingLosers = linkedSetOf<UUID>()
    /** Subset of [pendingLosers] who lost by reaching the pop limit / running out of totems rather than a lethal hit. */
    val poppedOut = HashSet<UUID>()

    /** 1v1: the winning player. Team duels: the first member of the winning team (see [winnerTeam]). */
    var winner: UUID? = null
    /** 0 or 1, or null for a draw. Set for 1v1 duels too. */
    var winnerTeam: Int? = null
    var endReason: EndReason? = null
    var fightTicks = 0

    /** Team duels: paused for a draw vote after a disconnect (everyone frozen, no damage). */
    var vote: DrawVote? = null
    /** Wager partners from the lobby (1v1: the two players; team PAIRS: random pairs; POOL: empty). */
    var wagerPairs: List<Pair<UUID, UUID>> = emptyList()
    /** Team duels: players already told they're on their last stand. */
    val lastStandTold = HashSet<UUID>()
    /** Team duels: who each eliminated player's loot went to (victim → killer), in order. */
    val kills = ArrayList<Pair<UUID, UUID?>>()

    // Kit rounds (first to N, or Freeplay)
    /** The round being played, from 1. */
    var round = 1
    /** Rounds played so far, draws included (draws are replayed). */
    var roundsPlayed = 0
    val roundWins = HashMap<UUID, Int>()
    /** Fight time of the rounds before this one. */
    var priorFightTicks = 0
    /** Between rounds: the map copy is being put back; the countdown waits for it. */
    var roundResetting = false

    fun roundWinsOf(uuid: UUID) = roundWins[uuid] ?: 0
    /** Freeplay: who left (ended it). */
    var leftBy: String? = null

    val participants get() = members

    fun has(uuid: UUID) = members.any { it.uuid == uuid }
    fun get(uuid: UUID): Participant? = members.firstOrNull { it.uuid == uuid }
    /** 1v1 only: the other player. */
    fun opponentOf(uuid: UUID): Participant = members.first { it.uuid != uuid && it.team != get(uuid)?.team }
    fun team(t: Int) = members.filter { it.team == t }
    fun alive(t: Int) = team(t).filter { !it.eliminated }
    fun opponentsOf(uuid: UUID): List<Participant> { val t = get(uuid)?.team ?: return emptyList(); return members.filter { it.team != t } }
    fun teammatesOf(uuid: UUID): List<Participant> { val t = get(uuid)?.team ?: return emptyList(); return members.filter { it.team == t && it.uuid != uuid } }
    fun sameTeam(x: UUID, y: UUID): Boolean { val tx = get(x)?.team ?: return false; return tx == get(y)?.team }
    fun teamNames(t: Int) = team(t).joinToString(" & ") { it.name }
    fun title(): String = "${teamNames(0)} vs ${teamNames(1)}"
}
