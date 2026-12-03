package io.github.skullyy.smpduels.data

import com.mojang.serialization.Codec
import com.mojang.serialization.codecs.RecordCodecBuilder
import io.github.skullyy.smpduels.Duels
import io.github.skullyy.smpduels.arena.FightZone
import io.github.skullyy.smpduels.kit.KitManager
import io.github.skullyy.smpduels.model.Spot
import java.util.Optional
import java.util.UUID
import java.util.function.Consumer
import net.minecraft.util.datafix.DataFixTypes
import net.minecraft.world.item.ItemStack
import net.minecraft.resources.Identifier
import net.minecraft.resources.ResourceKey
import net.minecraft.server.MinecraftServer
import net.minecraft.core.UUIDUtil
import net.minecraft.core.BlockPos
import net.minecraft.world.phys.Vec3
import net.minecraft.world.level.GameType
import net.minecraft.world.level.saveddata.SavedData
import net.minecraft.world.level.saveddata.SavedDataType
import net.minecraft.world.level.Level

data class ArenaData(
    var spawn1: Spot? = null,
    var spawn2: Spot? = null,
    /** Fight region corners (inclusive), set with /duel admin arena pos1|pos2. */
    var world: ResourceKey<Level>? = null,
    var pos1: BlockPos? = null,
    var pos2: BlockPos? = null,
    /** Set when a duel starts in the arena, cleared once the reset has finished. Survives crashes so the reset still happens. */
    var needsReset: Boolean = false,
    /** The shaped fight area inside the build box. Null = the whole box is the fight area. */
    var zone: FightZone? = null,
    /** Blocks that seal the spawn rooms. They vanish when the fight starts and come back with the reset. */
    var gates: MutableSet<BlockPos> = LinkedHashSet(),
) {
    val hasRegion get() = world != null && pos1 != null && pos2 != null

    companion object {
        val CODEC: Codec<ArenaData> = RecordCodecBuilder.create { i ->
            i.group(
                Spot.CODEC.optionalFieldOf("spawn1").forGetter { Optional.ofNullable(it.spawn1) },
                Spot.CODEC.optionalFieldOf("spawn2").forGetter { Optional.ofNullable(it.spawn2) },
                Level.RESOURCE_KEY_CODEC.optionalFieldOf("world").forGetter { Optional.ofNullable(it.world) },
                BlockPos.CODEC.optionalFieldOf("pos1").forGetter { Optional.ofNullable(it.pos1) },
                BlockPos.CODEC.optionalFieldOf("pos2").forGetter { Optional.ofNullable(it.pos2) },
                Codec.BOOL.optionalFieldOf("needsReset", false).forGetter { it.needsReset },
                FightZone.CODEC.optionalFieldOf("zone").forGetter { Optional.ofNullable(it.zone) },
                BlockPos.CODEC.listOf().optionalFieldOf("gates", emptyList()).forGetter { it.gates.toList() },
            ).apply(i) { s1, s2, w, p1, p2, reset, zone, gates ->
                ArenaData(s1.orElse(null), s2.orElse(null), w.orElse(null), p1.orElse(null), p2.orElse(null), reset, zone.orElse(null),
                    LinkedHashSet(gates))
            }
        }
    }
}

/**
 * One player's hidden Glicko-2 rating on one ladder (see io.github.skullyy.smpduels.DuelRanked).
 * [mu] and [rd] are on the familiar 1500 scale; [vol] is the Glicko-2 volatility.
 */
class LadderRating(
    var mu: Double = 1500.0,
    var rd: Double = 350.0,
    var vol: Double = 0.06,
    /** Rated matches played on this ladder (placements end at DuelConfig.placementMatches). */
    var games: Int = 0,
    /** Epoch millis of the last rated match (RD grows for every day after it). */
    var lastRated: Long = 0,
    /** The tier last shown, "" while Unranked. Changes only through promotion/demotion rules. */
    var tier: String = "",
    /** Rated matches since the last promotion (demotion protection). */
    var sincePromotion: Int = 0,
    /** Tier at the end of the previous season, "" if none. */
    var seasonTier: String = "",
) {
    companion object {
        val CODEC: Codec<LadderRating> = RecordCodecBuilder.create { i ->
            i.group(
                Codec.DOUBLE.optionalFieldOf("mu", 1500.0).forGetter { it.mu },
                Codec.DOUBLE.optionalFieldOf("rd", 350.0).forGetter { it.rd },
                Codec.DOUBLE.optionalFieldOf("vol", 0.06).forGetter { it.vol },
                Codec.INT.optionalFieldOf("games", 0).forGetter { it.games },
                Codec.LONG.optionalFieldOf("lastRated", 0L).forGetter { it.lastRated },
                Codec.STRING.optionalFieldOf("tier", "").forGetter { it.tier },
                Codec.INT.optionalFieldOf("sincePromotion", 0).forGetter { it.sincePromotion },
                Codec.STRING.optionalFieldOf("seasonTier", "").forGetter { it.seasonTier },
            ).apply(i, ::LadderRating)
        }
    }
}

/** Team duel record, kept apart from 1v1 wins and losses. */
class TeamStats(var wins: Int = 0, var losses: Int = 0, var draws: Int = 0, var kills: Int = 0, var deaths: Int = 0) {
    val duels get() = wins + losses + draws

    companion object {
        val CODEC: Codec<TeamStats> = RecordCodecBuilder.create { i ->
            i.group(
                Codec.INT.optionalFieldOf("wins", 0).forGetter { it.wins },
                Codec.INT.optionalFieldOf("losses", 0).forGetter { it.losses },
                Codec.INT.optionalFieldOf("draws", 0).forGetter { it.draws },
                Codec.INT.optionalFieldOf("kills", 0).forGetter { it.kills },
                Codec.INT.optionalFieldOf("deaths", 0).forGetter { it.deaths },
            ).apply(i, ::TeamStats)
        }
    }
}

/** A player's duel record. Kept forever (until an admin resets it); [name] is refreshed whenever they duel or log in. */
class PlayerStats(
    var name: String,
    var wins: Int = 0,
    var losses: Int = 0,
    var draws: Int = 0,
    /** Current win streak (draws don't break it). */
    var streak: Int = 0,
    var bestStreak: Int = 0,
    /** The old Elo rating. No longer updated; only read once to seed the Glicko-2 ratings. */
    var rating: Double = 1000.0,
    /** Totems this player popped. */
    var pops: Int = 0,
    /** Totems this player made their opponents pop. */
    var popsCaused: Int = 0,
    var hits: Int = 0,
    var damage: Double = 0.0,
    var fightTicks: Long = 0,
    /** Epoch millis of their last counted duel. */
    var lastDuel: Long = 0,
    /** Counted duels per win condition id (death, pop1, ...). */
    val modes: MutableMap<String, Int> = HashMap(),
    /** Hidden ratings by ladder id (overall, open, sword, axe, uhc). */
    val ratings: MutableMap<String, LadderRating> = HashMap(),
    val team: TeamStats = TeamStats(),
) {
    val duels get() = wins + losses + draws

    companion object {
        val CODEC: Codec<PlayerStats> = RecordCodecBuilder.create { i ->
            i.group(
                Codec.STRING.fieldOf("name").forGetter { it.name },
                Codec.INT.optionalFieldOf("wins", 0).forGetter { it.wins },
                Codec.INT.optionalFieldOf("losses", 0).forGetter { it.losses },
                Codec.INT.optionalFieldOf("draws", 0).forGetter { it.draws },
                Codec.INT.optionalFieldOf("streak", 0).forGetter { it.streak },
                Codec.INT.optionalFieldOf("bestStreak", 0).forGetter { it.bestStreak },
                Codec.DOUBLE.optionalFieldOf("rating", 1000.0).forGetter { it.rating },
                Codec.INT.optionalFieldOf("pops", 0).forGetter { it.pops },
                Codec.INT.optionalFieldOf("popsCaused", 0).forGetter { it.popsCaused },
                Codec.INT.optionalFieldOf("hits", 0).forGetter { it.hits },
                Codec.DOUBLE.optionalFieldOf("damage", 0.0).forGetter { it.damage },
                Codec.LONG.optionalFieldOf("fightTicks", 0L).forGetter { it.fightTicks },
                Codec.LONG.optionalFieldOf("lastDuel", 0L).forGetter { it.lastDuel },
                Codec.unboundedMap(Codec.STRING, Codec.INT).optionalFieldOf("modes", emptyMap()).forGetter { it.modes },
                Codec.unboundedMap(Codec.STRING, LadderRating.CODEC).optionalFieldOf("ratings", emptyMap()).forGetter { it.ratings },
                TeamStats.CODEC.optionalFieldOf("team", TeamStats()).forGetter { it.team },
            ).apply(i) { name, w, l, d, st, best, rating, pops, caused, hits, dmg, ticks, last, modes, ratings, team ->
                PlayerStats(name, w, l, d, st, best, rating, pops, caused, hits, dmg, ticks, last, HashMap(modes), HashMap(ratings), team)
            }
        }
    }
}

/** Where a spectator goes back to, and in which game mode. Saved before they're moved, so a crash still sends them home. */
data class SpectatorReturn(val spot: Spot, val gameMode: GameType) {
    companion object {
        val CODEC: Codec<SpectatorReturn> = RecordCodecBuilder.create { i ->
            i.group(
                Spot.CODEC.fieldOf("spot").forGetter(SpectatorReturn::spot),
                GameType.CODEC.optionalFieldOf("gameMode", GameType.SURVIVAL).forGetter(SpectatorReturn::gameMode),
            ).apply(i, ::SpectatorReturn)
        }
    }
}

/** A Loot duel was lost while the loser wasn't loaded: their items are taken on their next login. */
data class OwedLoot(val winner: UUID, val winnerName: String, val loserName: String) {
    companion object {
        val CODEC: Codec<OwedLoot> = RecordCodecBuilder.create { i ->
            i.group(
                UUIDUtil.STRING_CODEC.fieldOf("winner").forGetter(OwedLoot::winner),
                Codec.STRING.fieldOf("winnerName").forGetter(OwedLoot::winnerName),
                Codec.STRING.fieldOf("loserName").forGetter(OwedLoot::loserName),
            ).apply(i, ::OwedLoot)
        }
    }
}

/**
 * A leaderboard placed in the world by an admin (/duel admin board place). Shown with packet-only display entities,
 * so nothing is saved in the world itself. [kind] is a DuelStats.BoardKind id, or "cycle".
 * Layout settings are tweaked with /duel admin board edit.
 */
data class BoardData(
    val id: Int,
    val world: ResourceKey<Level>,
    val pos: Vec3,
    val yaw: Float,
    val kind: String,
    val rows: Int,
    val podium: Boolean,
    /** Height of the bottom of the board text above the base, or -1 = automatic (just above the statues' name tags). */
    val height: Double = -1.0,
    /** Gap between the "You: ..." line and the board text above it. */
    val youGap: Double = 0.3,
    /** Distance of the #2 and #3 statues from #1. */
    val spacing: Double = 1.4,
    /** How much higher #1 stands than #2 and #3. */
    val raise: Double = 0.5,
    /** Text size (1 = normal). */
    val scale: Double = 1.0,
    /** A dark panel behind the text (off = shadowed text only). */
    val background: Boolean = false,
    /** Statues turn to look at each player (each player sees them looking at themselves). */
    val look: Boolean = true,
    /** Custom title ("&" colour codes allowed); "" = "⚔ DUEL LEADERBOARD ⚔". */
    val title: String = "",
) {
    companion object {
        val CODEC: Codec<BoardData> = RecordCodecBuilder.create { i ->
            i.group(
                Codec.INT.fieldOf("id").forGetter(BoardData::id),
                Level.RESOURCE_KEY_CODEC.fieldOf("world").forGetter(BoardData::world),
                Vec3.CODEC.fieldOf("pos").forGetter(BoardData::pos),
                Codec.FLOAT.fieldOf("yaw").forGetter(BoardData::yaw),
                Codec.STRING.fieldOf("kind").forGetter(BoardData::kind),
                Codec.INT.optionalFieldOf("rows", 10).forGetter(BoardData::rows),
                Codec.BOOL.optionalFieldOf("podium", true).forGetter(BoardData::podium),
                Codec.DOUBLE.optionalFieldOf("height", -1.0).forGetter(BoardData::height),
                Codec.DOUBLE.optionalFieldOf("youGap", 0.3).forGetter(BoardData::youGap),
                Codec.DOUBLE.optionalFieldOf("spacing", 1.4).forGetter(BoardData::spacing),
                Codec.DOUBLE.optionalFieldOf("raise", 0.5).forGetter(BoardData::raise),
                Codec.DOUBLE.optionalFieldOf("scale", 1.0).forGetter(BoardData::scale),
                Codec.BOOL.optionalFieldOf("background", false).forGetter(BoardData::background),
                Codec.BOOL.optionalFieldOf("look", true).forGetter(BoardData::look),
                Codec.STRING.optionalFieldOf("title", "").forGetter(BoardData::title),
            ).apply(i, ::BoardData)
        }
    }
}

/**
 * Level-saved duel data. This is what makes duels survive disconnects and crashes:
 * a player's return point is written here before they are teleported into a duel,
 * and only removed once they have been put back.
 */
class DuelSavedState(
    val pendingReturns: MutableMap<UUID, Spot> = HashMap(),
    var arena: ArenaData = ArenaData(),
    val requestsDisabled: MutableSet<UUID> = HashSet(),
    /** Wagered items held by the mod, by owner. Exists from the moment an item is put on the wager table until it is paid out. */
    val escrow: MutableMap<UUID, MutableList<ItemStack>> = HashMap(),
    /** Items owed to a player that didn't fit in their inventory (or arrived while offline). Withdrawn with /duel spoils. */
    val spoils: MutableMap<UUID, MutableList<ItemStack>> = HashMap(),
    val stats: MutableMap<UUID, PlayerStats> = HashMap(),
    /** Players currently spectating (or who logged out / crashed while spectating), and how to put them back. */
    val spectators: MutableMap<UUID, SpectatorReturn> = HashMap(),
    val owedLoot: MutableMap<UUID, OwedLoot> = HashMap(),
    /** Everyone currently in the arena queue (the queue itself isn't saved). */
    val queued: MutableSet<UUID> = HashSet(),
    /** Players whose queued duel was lost to a restart; told on their next login. */
    val queueNotice: MutableSet<UUID> = HashSet(),
    /** "uuidA|uuidB" (sorted) → epoch millis of that pair's last rated duel (one per DuelConfig.ratedPairCooldownHours). */
    val ratedPairs: MutableMap<String, Long> = HashMap(),
    /** Losers of hardcore duels whose death hasn't been applied yet (they weren't online) → winner's name. */
    val hardcoreDeaths: MutableMap<UUID, String> = HashMap(),
    /** Current season number and when it started (epoch millis); 0 = seasons never started. */
    var season: Int = 0,
    var seasonStart: Long = 0,
    /** Leaderboards placed in the world. */
    val boards: MutableList<BoardData> = ArrayList(),
    /** Team duels: loot taken from eliminated players, held for their killers until the duel ends (crash-safe). */
    val heldLoot: MutableMap<UUID, MutableList<ItemStack>> = HashMap(),
) : SavedData() {

    fun holdLoot(killer: UUID, items: List<ItemStack>) {
        val real = items.filterNot { it.isEmpty }.map { it.copy() }
        if (real.isEmpty()) return
        heldLoot.getOrPut(killer) { ArrayList() } += real
        setDirty()
    }

    fun takeHeldLoot(killer: UUID): List<ItemStack> = heldLoot.remove(killer)?.also { setDirty() } ?: emptyList()

    fun addHardcoreDeath(loser: UUID, winnerName: String) {
        hardcoreDeaths[loser] = winnerName
        setDirty()
    }

    fun takeHardcoreDeath(loser: UUID): String? = hardcoreDeaths.remove(loser)?.also { setDirty() }

    fun addOwedLoot(loser: UUID, winner: UUID, winnerName: String, loserName: String) {
        owedLoot[loser] = OwedLoot(winner, winnerName, loserName)
        setDirty()
    }

    fun takeOwedLoot(loser: UUID): OwedLoot? = owedLoot.remove(loser)?.also { setDirty() }

    fun setQueued(players: Set<UUID>) {
        if (queued == players) return
        queued.clear(); queued.addAll(players)
        setDirty()
    }

    fun setSpectator(uuid: UUID, record: SpectatorReturn) {
        spectators[uuid] = record
        setDirty()
    }

    fun clearSpectator(uuid: UUID) {
        if (spectators.remove(uuid) != null) setDirty()
    }

    fun setEscrow(uuid: UUID, items: List<ItemStack>) {
        val copy = items.filterNot { it.isEmpty }.map { it.copy() }.toMutableList()
        if (copy.isEmpty()) escrow.remove(uuid) else escrow[uuid] = copy
        setDirty()
    }

    /** Removes and returns everything held in escrow for [uuid]. */
    fun takeEscrow(uuid: UUID): List<ItemStack> {
        val items = escrow.remove(uuid) ?: return emptyList()
        setDirty()
        return items
    }

    fun spoilsOf(uuid: UUID): MutableList<ItemStack> = spoils.getOrPut(uuid) { ArrayList() }

    /** Kit items never go into spoils, whatever path they took to get here. */
    fun addSpoils(uuid: UUID, items: List<ItemStack>) {
        val list = spoilsOf(uuid)
        for (stack in items) {
            if (stack.isEmpty) continue
            if (KitManager.isKitItem(stack)) {
                Duels.LOGGER.warn("Kept a kit item ({}) out of {}'s duel spoils", stack.item, uuid)
                continue
            }
            list += stack.copy()
        }
        spoilsChanged(uuid)
    }

    /** Deletes kit items already sitting in [uuid]'s spoils (stashed by older versions). Returns how many stacks went. */
    fun removeKitSpoils(uuid: UUID): Int {
        val list = spoils[uuid] ?: return 0
        val before = list.size
        list.removeIf { KitManager.isKitItem(it) }
        val removed = before - list.size
        if (removed > 0) {
            Duels.LOGGER.info("Removed {} kit item stacks from {}'s duel spoils", removed, uuid)
            spoilsChanged(uuid)
        }
        return removed
    }

    /** Call after changing a list returned by [spoilsOf]. */
    fun spoilsChanged(uuid: UUID) {
        spoils[uuid]?.removeIf { it.isEmpty }
        if (spoils[uuid]?.isEmpty() == true) spoils.remove(uuid)
        setDirty()
    }

    fun setReturn(uuid: UUID, spot: Spot) {
        pendingReturns[uuid] = spot
        setDirty()
    }

    fun clearReturn(uuid: UUID) {
        if (pendingReturns.remove(uuid) != null) setDirty()
    }

    fun toggleRequests(uuid: UUID): Boolean {
        val nowDisabled = if (requestsDisabled.remove(uuid)) false else requestsDisabled.add(uuid)
        setDirty()
        return !nowDisabled
    }

    companion object {
        /** Saved at <world>/data/smpduels/duels.dat. */
        val ID: Identifier = Identifier.fromNamespaceAndPath(Duels.MOD_ID, "duels")

        /**
         * One bad item (e.g. from a removed mod) must not make the whole state fail to load, which would also lose
         * everyone's return points. Each stack decodes on its own and failures become EMPTY, which are filtered out.
         */
        private val LENIENT_STACK: Codec<ItemStack> = ItemStack.CODEC.orElse(
            Consumer<String> { error ->
                Duels.LOGGER.error("Dropping an unreadable duel item: {}", error)
            },
            ItemStack.EMPTY,
        )
        private val ITEM_MAP: Codec<Map<UUID, List<ItemStack>>> =
            Codec.unboundedMap(UUIDUtil.STRING_CODEC, LENIENT_STACK.listOf())

        private fun toMutable(map: Map<UUID, List<ItemStack>>): MutableMap<UUID, MutableList<ItemStack>> {
            val out = HashMap<UUID, MutableList<ItemStack>>()
            map.forEach { (k, v) -> v.filterNot { it.isEmpty }.takeIf { it.isNotEmpty() }?.let { out[k] = it.toMutableList() } }
            return out
        }

        private fun forSaving(map: Map<UUID, List<ItemStack>>): Map<UUID, List<ItemStack>> =
            map.mapValues { (_, v) -> v.filterNot { it.isEmpty } }.filterValues { it.isNotEmpty() }

        private val CODEC: Codec<DuelSavedState> = RecordCodecBuilder.create { i ->
            i.group(
                Codec.unboundedMap(UUIDUtil.STRING_CODEC, Spot.CODEC)
                    .optionalFieldOf("pendingReturns", emptyMap())
                    .forGetter { it.pendingReturns },
                ArenaData.CODEC.optionalFieldOf("arena", ArenaData()).forGetter { it.arena },
                UUIDUtil.STRING_CODEC.listOf().optionalFieldOf("requestsDisabled", emptyList())
                    .forGetter { it.requestsDisabled.toList() },
                ITEM_MAP.optionalFieldOf("escrow", emptyMap()).forGetter { forSaving(it.escrow) },
                ITEM_MAP.optionalFieldOf("spoils", emptyMap()).forGetter { forSaving(it.spoils) },
                Codec.unboundedMap(UUIDUtil.STRING_CODEC, PlayerStats.CODEC).optionalFieldOf("stats", emptyMap()).forGetter { it.stats },
                Codec.unboundedMap(UUIDUtil.STRING_CODEC, SpectatorReturn.CODEC).optionalFieldOf("spectators", emptyMap()).forGetter { it.spectators },
                Codec.unboundedMap(UUIDUtil.STRING_CODEC, OwedLoot.CODEC).optionalFieldOf("owedLoot", emptyMap()).forGetter { it.owedLoot },
                UUIDUtil.STRING_CODEC.listOf().optionalFieldOf("queued", emptyList()).forGetter { it.queued.toList() },
                UUIDUtil.STRING_CODEC.listOf().optionalFieldOf("queueNotice", emptyList()).forGetter { it.queueNotice.toList() },
                Codec.unboundedMap(Codec.STRING, Codec.LONG).optionalFieldOf("ratedPairs", emptyMap()).forGetter { it.ratedPairs },
                Codec.unboundedMap(UUIDUtil.STRING_CODEC, Codec.STRING).optionalFieldOf("hardcoreDeaths", emptyMap()).forGetter { it.hardcoreDeaths },
                Codec.INT.optionalFieldOf("season", 0).forGetter { it.season },
                Codec.LONG.optionalFieldOf("seasonStart", 0L).forGetter { it.seasonStart },
                BoardData.CODEC.listOf().optionalFieldOf("boards", emptyList()).forGetter { it.boards },
                ITEM_MAP.optionalFieldOf("heldLoot", emptyMap()).forGetter { forSaving(it.heldLoot) },
            ).apply(i) { returns, arena, disabled, escrow, spoils, stats, spectators, owed, queued, notice, pairs, deaths, season, seasonStart, boards, held ->
                DuelSavedState(HashMap(returns), arena, HashSet(disabled), toMutable(escrow), toMutable(spoils), HashMap(stats),
                    HashMap(spectators), HashMap(owed), HashSet(queued), HashSet(notice), HashMap(pairs), HashMap(deaths), season, seasonStart,
                    ArrayList(boards), toMutable(held))
            }
        }

        private val TYPE = SavedDataType(ID, { DuelSavedState() }, CODEC, DataFixTypes.LEVEL)

        fun get(server: MinecraftServer): DuelSavedState =
            server.dataStorage.computeIfAbsent(TYPE)
    }
}
