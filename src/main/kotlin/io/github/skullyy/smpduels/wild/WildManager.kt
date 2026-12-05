package io.github.skullyy.smpduels.wild

import io.github.skullyy.smpduels.DuelManager
import io.github.skullyy.smpduels.DuelText
import io.github.skullyy.smpduels.Duels
import io.github.skullyy.smpduels.arena.RegionDebris
import io.github.skullyy.smpduels.arena.RegionSnapshot
import io.github.skullyy.smpduels.model.Duel
import io.github.skullyy.smpduels.model.DuelLocation
import io.github.skullyy.smpduels.model.DuelPhase
import io.github.skullyy.smpduels.model.Spot
import io.github.skullyy.smpduels.wildBorderSize
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CompletableFuture
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import net.minecraft.world.level.block.entity.BannerBlockEntity
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.world.level.block.entity.SignBlockEntity
import net.minecraft.world.entity.item.ItemEntity
import net.minecraft.world.entity.monster.Enemy
import net.minecraft.world.entity.player.Player
import net.minecraft.world.Container
import net.minecraft.world.item.ItemStack
import net.minecraft.network.protocol.game.ClientboundInitializeBorderPacket
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.resources.ResourceKey
import net.minecraft.tags.BiomeTags
import net.minecraft.tags.BlockTags
import net.minecraft.tags.FluidTags
import net.minecraft.world.level.chunk.LevelChunk
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerPlayer
import net.minecraft.server.level.TicketType
import net.minecraft.server.level.ServerLevel
import net.minecraft.network.chat.ClickEvent
import net.minecraft.network.chat.HoverEvent
import net.minecraft.network.chat.Component
import net.minecraft.ChatFormatting
import net.minecraft.util.Util
import net.minecraft.world.level.storage.LevelResource
import net.minecraft.world.phys.BlockHitResult
import net.minecraft.world.phys.HitResult
import net.minecraft.core.BlockPos
import net.minecraft.world.phys.AABB
import net.minecraft.world.level.ChunkPos
import net.minecraft.util.Mth
import net.minecraft.world.phys.Vec3
import net.minecraft.world.level.GameType
import net.minecraft.world.level.levelgen.Heightmap
import net.minecraft.world.level.Level
import net.minecraft.world.level.border.WorldBorder

/**
 * A place in the wild for one duel: a square border ([half] blocks each way from the centre) and, around it, the
 * region that is saved and rolled back afterwards (border plus [MARGIN] blocks, from 8 below the lowest ground to 24
 * above the highest).
 */
class WildSite(
    val id: UUID,
    val world: ResourceKey<Level>,
    val cx: Int,
    val cz: Int,
    val half: Int,
    val minY: Int,
    val maxY: Int,
    val spawn1: Spot,
    val spawn2: Spot,
) {
    val regionMin get() = BlockPos(cx - half - MARGIN, minY, cz - half - MARGIN)
    val regionMax get() = BlockPos(cx + half - 1 + MARGIN, maxY, cz + half - 1 + MARGIN)
    fun regionBox() = AABB(regionMin.x.toDouble(), minY.toDouble(), regionMin.z.toDouble(), regionMax.x + 1.0, maxY + 1.0, regionMax.z + 1.0)
    fun inRegion(p: BlockPos) = p.x in regionMin.x..regionMax.x && p.y in minY..maxY && p.z in regionMin.z..regionMax.z
    fun insideBorder(x: Double, z: Double) = x >= cx - half && x < cx + half && z >= cz - half && z < cz + half
    fun columnInsideBorder(x: Int, z: Int) = x >= cx - half && x < cx + half && z >= cz - half && z < cz + half

    companion object {
        /** Blocks around the border that are also rolled back (explosions, water flowing out). */
        const val MARGIN = 8
    }
}

/**
 * A spot search for one duel (or the background scout). Runs over several ticks; [site] or [failed] is set when it's
 * done. Ready spots from the pool are tried first; only when none work does it search the world live.
 */
class WildSearch internal constructor(val players: Set<UUID>, val half: Int, internal val scout: Boolean, internal val startTick: Int) {
    var site: WildSite? = null
        internal set
    var failed: String? = null
        internal set
    val done get() = site != null || failed != null

    internal var prechecks = 0
    internal var loads = 0
    internal var candidate: ChunkPos? = null
    internal var candidateX = 0
    internal var candidateZ = 0
    internal var future: CompletableFuture<*>? = null
    internal var loadStartTick = 0
    internal var ticketTick = 0
    /** Pool spots still to try, least recently used first. */
    internal val poolQueue = ArrayDeque<WildSiteRecord>()
    /** The pool spot being loaded right now. */
    internal var trying: WildSiteRecord? = null
    /** The pool spot this search ended up with (null: found live). */
    internal var fromPool: WildSiteRecord? = null
}

/**
 * Wild duels: a fair, unclaimed spot far from spawn, a personal border only the duelists see, keeping everyone else
 * out, and rolling the area back afterwards. Any number can run at once, as long as they don't overlap.
 *
 * Spots come from a **pool** that a background scout fills slowly while the server is healthy (one candidate every
 * [DuelConfig.wildScoutIntervalSeconds], only when the average tick is under [DuelConfig.wildScoutMaxMspt]). Because the
 * area is rolled back exactly after each duel, a spot goes back into the pool after resting, so wild duels normally
 * start as soon as everyone is ready and almost never generate new terrain. Each reuse is re-checked (someone built
 * there, players hanging around, someone nearby right now). Only if the pool has nothing usable does a duel search live.
 */
object WildManager {
    private lateinit var server: MinecraftServer
    private val config get() = Duels.config
    private val now get() = server.tickCount

    private const val PRECHECKS_PER_TICK = 4
    private const val MAX_PRECHECKS = 400
    private const val LOAD_TIMEOUT_TICKS = 600

    private class Active(val site: WildSite, val snapshot: RegionSnapshot, val record: WildSiteRecord?, val save: CompletableFuture<*>) {
        val lastInside = HashMap<UUID, Vec3>()
        val lastOutside = HashMap<UUID, Vec3>()
        var ticketTick = 0
    }

    private class Job(
        val file: Path,
        val snapshot: RegionSnapshot,
        val restore: RegionSnapshot.Restore,
        val startTick: Int,
        val site: WildSite?,
        val record: WildSiteRecord?,
        val save: CompletableFuture<*>?,
    ) {
        var ticketTick = startTick
    }

    private val searches = ArrayList<WildSearch>()
    private val active = HashMap<Duel, Active>()
    private val jobs = ArrayList<Job>()
    private val noticeAt = HashMap<UUID, Int>()

    // background scout
    private var scout: WildSearch? = null
    private var nextScoutTick = 0
    private var scoutCredits = 0

    // measurements (for /duel admin wild)
    private val rejects = LinkedHashMap<String, Int>()
    private var poolHits = 0
    private var liveHits = 0
    private var failures = 0
    private var scouted = 0
    private var chunkLoads = 0
    private var readyTicksSum = 0L
    private var readyCount = 0
    private var tickNanosAvg = 0.0

    private fun dir() = server.getWorldPath(LevelResource.ROOT).resolve(Duels.MOD_ID).resolve("wild")
    private fun overworld(): ServerLevel = server.overworld()

    fun enabled(): Boolean = config.enabledLocations.any { it.equals("WILD", ignoreCase = true) }

    /** Half the border side for 1v1 duels. */
    private fun defaultHalf() = (config.wildBorderSize / 2).coerceIn(8, 128)

    /** Startup: load the pool; any wild area still on disk belongs to a duel a crash or stop interrupted, so roll it back. */
    fun init(server: MinecraftServer) {
        this.server = server
        searches.clear(); active.clear(); jobs.clear(); noticeAt.clear()
        scout = null; nextScoutTick = 0; scoutCredits = 0
        rejects.clear(); poolHits = 0; liveHits = 0; failures = 0; scouted = 0; chunkLoads = 0; readyTicksSum = 0; readyCount = 0
        WildPool.load(dir().resolve("sites.json"))
        val d = dir()
        if (!Files.isDirectory(d)) return
        Files.list(d).use { stream ->
            for (file in stream.toList()) {
                if (!file.fileName.toString().endsWith(".nbt")) continue
                val snap = RegionSnapshot.load(file)
                if (snap == null) {
                    Duels.LOGGER.error("Unreadable wild duel snapshot {}; leaving it for an admin to check", file)
                    continue
                }
                Duels.LOGGER.info("Rolling back a wild duel area left over from before the restart ({})", file.fileName)
                // If it was a pool spot, it goes back into rotation once restored.
                val record = WildPool.sites.firstOrNull { file.fileName.toString() == "${it.id}.nbt" }
                startRestore(file, snap, record?.toSite(), record, null)
            }
        }
    }

    private fun reject(reason: String): WildSite? {
        rejects.merge(reason, 1, Int::plus)
        return null
    }

    // Searching

    /** [borderSize]: side of the square border; defaults to DuelConfig.wildBorderSize (team duels pass a bigger one). */
    fun startSearch(players: Set<UUID>, borderSize: Int = config.wildBorderSize): WildSearch {
        val search = WildSearch(players, (borderSize / 2).coerceIn(8, 128), false, now)
        if (config.wildPoolEnabled) search.poolQueue.addAll(usableSites(search.half))
        searches += search
        return search
    }

    /** The lobby was cancelled: let go of whatever the search had loaded or found. A good spot found live joins the pool. */
    fun release(search: WildSearch?) {
        search ?: return
        searches.remove(search)
        dropTicket(search)
        val site = search.site
        if (site != null && search.fromPool == null) keepForPool(site)
    }

    /** Chunks around the centre that cover the whole region (the border plus the margin). */
    private fun ticketRadius(half: Int) = (half + WildSite.MARGIN + 15) / 16

    private fun dropTicket(search: WildSearch) {
        val c = search.candidate ?: return
        overworld().chunkSource.removeTicketWithRadius(TicketType.PORTAL, c, ticketRadius(search.half))
        search.candidate = null
        search.future = null
    }

    private fun startLoad(search: WildSearch, x: Int, z: Int) {
        search.candidateX = x
        search.candidateZ = z
        search.candidate = ChunkPos(x shr 4, z shr 4)
        search.loadStartTick = now
        chunkLoads++
        search.future = overworld().chunkSource.addTicketAndLoadWithRadius(TicketType.PORTAL, search.candidate!!, ticketRadius(search.half))
    }

    private fun tickSearch(search: WildSearch) {
        val level = overworld()
        if (search.site != null) {
            // Found, waiting for the lobby: keep the chunks loaded.
            if (now - search.ticketTick >= 100) {
                search.candidate?.let { level.chunkSource.addTicketWithRadius(TicketType.PORTAL, it, ticketRadius(search.half)) }
                search.ticketTick = now
            }
            return
        }
        if (search.failed != null) return

        val future = search.future
        if (future != null) {
            if (!future.isDone) {
                if (now - search.loadStartTick > LOAD_TIMEOUT_TICKS) {
                    reject(if (search.trying != null) "pool spot took too long to load" else "spot took too long to load")
                    search.trying = null
                    dropTicket(search)
                }
                return
            }
            search.future = null
            val trying = search.trying
            search.trying = null
            val site = if (trying != null) revalidate(level, trying, search) else evaluate(level, search.candidateX, search.candidateZ, search)
            if (site != null) {
                search.site = site
                search.fromPool = trying
                search.ticketTick = now
                if (!search.scout) {
                    if (trying != null) poolHits++ else liveHits++
                    readyTicksSum += now - search.startTick
                    readyCount++
                }
                return
            }
            dropTicket(search)
        }

        // Ready spots from the pool first.
        while (search.poolQueue.isNotEmpty()) {
            val rec = search.poolQueue.removeFirst()
            if (rec !in WildPool.sites || !usable(rec, search)) continue
            search.trying = rec
            startLoad(search, rec.cx, rec.cz)
            return
        }

        val maxLoads = if (search.scout) 1 else config.wildSearchAttempts
        if (search.loads >= maxLoads || search.prechecks >= MAX_PRECHECKS) {
            if (!search.scout) failures++
            search.failed = "no spot in the wild was ready (that's on the server, not you). Try again in a moment, or duel in the arena"
            return
        }
        // Cheap checks from the world generator (no chunks loaded); the first spot that passes gets loaded.
        repeat(PRECHECKS_PER_TICK) {
            search.prechecks++
            val spawn = level.respawnData.pos()
            val angle = level.random.nextDouble() * Math.PI * 2
            val minD = config.wildMinDistance.coerceAtLeast(0)
            val maxD = config.wildMaxDistance.coerceAtLeast(minD + 1)
            val dist = minD + level.random.nextDouble() * (maxD - minD)
            val x = spawn.x + (cos(angle) * dist).toInt()
            val z = spawn.z + (sin(angle) * dist).toInt()
            if (precheck(level, x, z, search.half, search)) {
                search.loads++
                startLoad(search, x, z)
                return
            }
        }
    }

    /** Centre and reach (half + margin) of every wild area in use, reserved or kept in the pool. */
    private fun taken(except: WildSearch? = null, exceptRecord: WildSiteRecord? = null): List<Triple<Int, Int, Int>> {
        val out = ArrayList<Triple<Int, Int, Int>>()
        for (s in searches + listOfNotNull(scout)) {
            if (s === except) continue
            val site = s.site
            if (site != null) out += Triple(site.cx, site.cz, site.half + WildSite.MARGIN)
            else if (s.future != null) out += Triple(s.candidateX, s.candidateZ, s.half + WildSite.MARGIN)
        }
        active.values.forEach { out += Triple(it.site.cx, it.site.cz, it.site.half + WildSite.MARGIN) }
        jobs.forEach { out += Triple(it.snapshot.min.x + it.snapshot.sizeX / 2, it.snapshot.min.z + it.snapshot.sizeZ / 2, maxOf(it.snapshot.sizeX, it.snapshot.sizeZ) / 2) }
        return out
    }

    private fun overlaps(x: Int, z: Int, reach: Int, list: List<Triple<Int, Int, Int>>): Boolean =
        list.any { (ox, oz, oReach) -> abs(ox - x) < reach + oReach + 16 && abs(oz - z) < reach + oReach + 16 }

    /** New spots also keep clear of pool spots, so two pooled spots never overlap. */
    private fun overlapsAnything(x: Int, z: Int, reach: Int, except: WildSearch?): Boolean =
        overlaps(x, z, reach, taken(except)) ||
            WildPool.sites.any { abs(it.cx - x) < reach + it.half + WildSite.MARGIN + 16 && abs(it.cz - z) < reach + it.half + WildSite.MARGIN + 16 }

    /** Pool spots another search, duel or rollback is using right now. */
    private fun busyIds(except: WildSearch?): Set<UUID> {
        val out = HashSet<UUID>()
        for (s in searches + listOfNotNull(scout)) {
            if (s === except) continue
            s.trying?.let { out += it.id }
            s.fromPool?.let { out += it.id }
        }
        active.values.forEach { a -> a.record?.let { out += it.id } }
        jobs.forEach { j -> j.record?.let { out += it.id } }
        return out
    }

    private fun usable(rec: WildSiteRecord, search: WildSearch?): Boolean {
        if (rec.id in busyIds(search)) return false
        if (System.currentTimeMillis() - rec.lastUsed < config.wildSiteRestMinutes.coerceAtLeast(0) * 60_000L) return false
        return !overlaps(rec.cx, rec.cz, rec.half + WildSite.MARGIN, taken(search))
    }

    /** Ready pool spots of this size, least recently used first. */
    private fun usableSites(half: Int): List<WildSiteRecord> =
        WildPool.sites.filter { it.half == half && usable(it, null) }.sortedBy { it.lastUsed }

    /** Bigger (team) areas may be a little hillier: +1 block of slope per 4 blocks of half-size over 20. */
    private fun maxSlope(half: Int) = config.wildMaxSlope + (half - 20).coerceAtLeast(0) / 4

    /**
     * Cheap check from the world generator, no chunks loaded. Uses the same limits as the full check (slope, water) on a
     * 4×4 grid of samples, so loading is rarely wasted.
     */
    private fun precheck(level: ServerLevel, x: Int, z: Int, half: Int, search: WildSearch): Boolean {
        val reach = half + WildSite.MARGIN
        if (level.worldBorder.getDistanceToBorder(x.toDouble(),
            z.toDouble()) < reach + 32) { reject("precheck: near the world border"); return false }
        if (overlapsAnything(x, z, reach, search)) { reject("precheck: overlaps another spot"); return false }
        val biome = level.getBiome(BlockPos(x, level.seaLevel, z))
        if (biome.`is`(BiomeTags.IS_OCEAN) || biome.`is`(BiomeTags.IS_DEEP_OCEAN) || biome.`is`(BiomeTags.IS_RIVER) || biome.`is`(BiomeTags.IS_BEACH)) {
            reject("precheck: ocean, river or beach"); return false
        }
        val gen = level.chunkSource.generator
        val noise = level.chunkSource.randomState()
        val steps = intArrayOf(-half, -half / 3, half / 3, half - 1)
        val heights = ArrayList<Int>()
        var wet = 0
        for (dx in steps) for (dz in steps) {
            val surface = gen.getBaseHeight(x + dx, z + dz, Heightmap.Types.WORLD_SURFACE_WG, level, noise)
            val floor = gen.getBaseHeight(x + dx, z + dz, Heightmap.Types.OCEAN_FLOOR_WG, level, noise)
            if (surface != floor) wet++ else heights += surface
        }
        if (wet * 100 > 16 * config.wildMaxWaterPercent || heights.size < 4) { reject("precheck: too much water"); return false }
        heights.sort()
        // Same "most of it is flat" idea as the full check: ignore the single highest and lowest sample.
        val spread = heights[heights.size - 2] - heights[1]
        if (spread > maxSlope(half) + 2) { reject("precheck: too steep"); return false }
        return true
    }

    /** Things players place. Only checked near the surface: buried structures (trial chambers, dungeons) don't count. */
    private fun isPlayerish(be: BlockEntity) = be is Container || be is SignBlockEntity || be is BannerBlockEntity

    private fun maxInhabited(level: ServerLevel, cx: Int, cz: Int, reach: Int): Long {
        var max = 0L
        for (chx in ((cx - reach) shr 4)..((cx + reach) shr 4)) for (chz in ((cz - reach) shr 4)..((cz + reach) shr 4)) {
            val chunk = level.chunkSource.getChunkNow(chx, chz) ?: continue
            max = maxOf(max, chunk.inhabitedTime)
        }
        return max
    }

    /** Someone's chest, sign, bed or banner within the area, from [minY] to [maxY]: a base, village or camp. */
    private fun hasPlayerStuff(level: ServerLevel, cx: Int, cz: Int, reach: Int, minY: Int, maxY: Int): Boolean {
        for (chx in ((cx - reach) shr 4)..((cx + reach) shr 4)) for (chz in ((cz - reach) shr 4)..((cz + reach) shr 4)) {
            val chunk = level.chunkSource.getChunkNow(chx, chz) ?: return true
            for ((pos, be) in chunk.blockEntities) {
                if (pos.y in minY..maxY && abs(pos.x - cx) <= reach && abs(pos.z - cz) <= reach && isPlayerish(be)) return true
            }
            if (hasBed(chunk, cx, cz, reach, minY, maxY)) return true
        }
        return false
    }

    /**
     * Beds have had no block entity since 26.1, so they're found by block. Only chunk sections whose palette has a bed
     * are looked at block by block, which is almost none.
     */
    private fun hasBed(chunk: LevelChunk, cx: Int, cz: Int, reach: Int, minY: Int, maxY: Int): Boolean {
        val baseX = chunk.pos.minBlockX
        val baseZ = chunk.pos.minBlockZ
        chunk.sections.forEachIndexed { i, section ->
            val sectionY = chunk.getSectionYFromSectionIndex(i) shl 4
            if (sectionY + 15 < minY || sectionY > maxY) return@forEachIndexed
            if (section.hasOnlyAir() || !section.maybeHas { it.`is`(BlockTags.BEDS) }) return@forEachIndexed
            for (y in 0..15) {
                if (sectionY + y !in minY..maxY) continue
                for (z in 0..15) {
                    if (abs(baseZ + z - cz) > reach) continue
                    for (x in 0..15) {
                        if (abs(baseX + x - cx) <= reach && section.getBlockState(x, y, z).`is`(BlockTags.BEDS)) return true
                    }
                }
            }
        }
        return false
    }

    private fun someoneNearby(level: ServerLevel, cx: Int, cz: Int, allowed: Set<UUID>): Boolean =
        level.players().any { it.uuid !in allowed && Mth.square(it.x - cx) + Mth.square(it.z - cz) < 96.0 * 96.0 }

    /** Full check of a new spot with its chunks loaded. Returns the site, or null to try somewhere else. */
    private fun evaluate(level: ServerLevel, cx: Int, cz: Int, search: WildSearch): WildSite? {
        val half = search.half
        val reach = half + WildSite.MARGIN
        // Someone could have claimed a nearby spot while this one was loading.
        if (overlapsAnything(cx, cz, reach, search)) return reject("overlaps another spot")
        for (chx in ((cx - reach) shr 4)..((cx + reach) shr 4)) for (chz in ((cz - reach) shr 4)..((cz + reach) shr 4)) {
            if (level.chunkSource.getChunkNow(chx, chz) == null) return reject("chunks didn't load")
        }
        if (maxInhabited(level, cx, cz, reach) > config.wildMaxInhabitedTicks) return reject("players have spent time here")
        if (someoneNearby(level, cx, cz, search.players)) return reject("someone is nearby")

        val heights = ArrayList<Int>((2 * half) * (2 * half))
        var wet = 0
        var total = 0
        val pos = BlockPos.MutableBlockPos()
        for (x in cx - half until cx + half) for (z in cz - half until cz + half) {
            total++
            val top = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z)
            val ground = level.getBlockState(pos.set(x, top - 1, z))
            if (!ground.fluidState.isEmpty) {
                if (ground.fluidState.`is`(FluidTags.LAVA)) return reject("lava")
                wet++
                continue
            }
            if (ground.`is`(BlockTags.LOGS)) continue // tree trunks aren't the ground
            heights += top
        }
        if (heights.isEmpty() || wet * 100 > total * config.wildMaxWaterPercent) return reject("too much water")
        heights.sort()
        val cut = (heights.size * (100 - config.wildFlatPercent.coerceIn(50, 100)) / 200)
        if (heights[heights.size - 1 - cut] - heights[cut] > maxSlope(half)) return reject("too steep")
        val lowest = heights.first()
        val highest = heights.last()
        if (hasPlayerStuff(level, cx, cz, reach, lowest - 8, highest + 16)) return reject("someone's things nearby (chest, bed, sign)")

        // 11 blocks apart for 1v1; further apart in bigger (team) areas.
        val gap = maxOf(6, half / 3)
        val s1 = findSpawn(level, cx - gap, cz, -90f) ?: return reject("no safe place to spawn")
        val s2 = findSpawn(level, cx + gap - 1, cz, 90f) ?: return reject("no safe place to spawn")
        val minY = maxOf(level.minY, lowest - 8)
        val maxY = minOf(level.minY + level.height - 1, highest + 24)
        return WildSite(UUID.randomUUID(), level.dimension(), cx, cz, half, minY, maxY, s1, s2)
    }

    /**
     * Re-check of a pool spot (its chunks are generated already, so loading is cheap). Spots that went bad (built on,
     * hung around in, spawns blocked) leave the pool; a spot that's only busy right now (someone nearby) stays.
     */
    private fun revalidate(level: ServerLevel, rec: WildSiteRecord, search: WildSearch): WildSite? {
        val reach = rec.half + WildSite.MARGIN
        if (overlaps(rec.cx, rec.cz, reach, taken(search))) return reject("pool spot busy")
        for (chx in ((rec.cx - reach) shr 4)..((rec.cx + reach) shr 4)) for (chz in ((rec.cz - reach) shr 4)..((rec.cz + reach) shr 4)) {
            if (level.chunkSource.getChunkNow(chx, chz) == null) return reject("pool spot didn't load")
        }
        if (someoneNearby(level, rec.cx, rec.cz, search.players)) return reject("pool spot: someone is nearby")
        if (!rec.curated) {
            if (maxInhabited(level, rec.cx, rec.cz, reach) - rec.baseline > config.wildMaxInhabitedTicks) {
                WildPool.remove(rec); return reject("pool spot dropped: players have been spending time there")
            }
            if (hasPlayerStuff(level, rec.cx, rec.cz, reach, rec.minY, rec.maxY)) {
                WildPool.remove(rec); return reject("pool spot dropped: someone built there")
            }
        }
        val s1 = rec.spawn1.takeIf { spawnStillSafe(level, it) } ?: findSpawn(level, rec.spawn1.pos.x.toInt(), rec.spawn1.pos.z.toInt(),
            rec.spawn1.yaw)
        val s2 = rec.spawn2.takeIf { spawnStillSafe(level, it) } ?: findSpawn(level, rec.spawn2.pos.x.toInt(), rec.spawn2.pos.z.toInt(),
            rec.spawn2.yaw)
        if (s1 == null || s2 == null) { WildPool.remove(rec); return reject("pool spot dropped: spawns blocked") }
        if (s1 != rec.spawn1 || s2 != rec.spawn2) { rec.spawn1 = s1; rec.spawn2 = s2; WildPool.save() }
        return rec.toSite()
    }

    private fun spawnStillSafe(level: ServerLevel, spot: Spot): Boolean {
        val feet = BlockPos.containing(spot.pos)
        val below = feet.below()
        return level.getBlockState(below).isRedstoneConductor(level, below) &&
            level.getBlockState(feet).getCollisionShape(level, feet).isEmpty &&
            level.getBlockState(feet.above()).getCollisionShape(level, feet.above()).isEmpty &&
            level.getBlockState(feet).fluidState.isEmpty
    }

    /** A safe place to stand near (x, z): solid natural ground, two blocks of air, no water. */
    private fun findSpawn(level: ServerLevel, x: Int, z: Int, yaw: Float): Spot? {
        for (r in 0..3) for (dx in -r..r) for (dz in -r..r) {
            if (maxOf(abs(dx), abs(dz)) != r) continue
            val bx = x + dx
            val bz = z + dz
            val top = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, bx, bz)
            val below = BlockPos(bx, top - 1, bz)
            val ground = level.getBlockState(below)
            if (!ground.isRedstoneConductor(level, below) || ground.`is`(BlockTags.LOGS) || ground.`is`(BlockTags.LEAVES)) continue
            val feet = BlockPos(bx, top, bz)
            val f = level.getBlockState(feet)
            val h = level.getBlockState(feet.above())
            if (!f.getCollisionShape(level, feet).isEmpty || !h.getCollisionShape(level, feet.above()).isEmpty) continue
            if (!f.fluidState.isEmpty || !h.fluidState.isEmpty) continue
            return Spot(level.dimension(), Vec3(bx + 0.5, top.toDouble(), bz + 0.5), yaw, 0f)
        }
        return null
    }

    // Pool and scout

    private fun poolTarget(half: Int): Int = if (half == defaultHalf()) config.wildPoolSize else config.wildTeamPoolSize

    /** A good spot that was found live (or found and not used): keep it if the pool has room. */
    private fun keepForPool(site: WildSite) {
        if (!config.wildPoolEnabled || WildPool.sites.any { it.id == site.id }) return
        if (WildPool.count(site.half) >= poolTarget(site.half)) return
        val level = server.getLevel(site.world) ?: return
        WildPool.add(WildSiteRecord.of(site, maxInhabited(level, site.cx, site.cz, site.half + WildSite.MARGIN)))
    }

    /** Which border size the scout should look for next, or null if every pool is full. */
    private fun neededHalf(): Int? {
        val d = defaultHalf()
        if (WildPool.count(d) < config.wildPoolSize) return d
        if (config.teamDuelsEnabled) {
            for (size in 2..3) {
                val h = (DuelManager.wildBorderSize(size) / 2).coerceIn(8, 128)
                if (WildPool.count(h) < config.wildTeamPoolSize) return h
            }
        }
        return null
    }

    /** One candidate at a time, at most every wildScoutIntervalSeconds, and only while the server has time to spare. */
    private fun tickScout() {
        val s = scout
        if (s != null) {
            tickSearch(s)
            if (s.site != null) {
                val site = s.site!!
                dropTicket(s)
                scout = null
                val level = server.getLevel(site.world)
                if (level != null) WildPool.add(WildSiteRecord.of(site, maxInhabited(level, site.cx, site.cz, site.half + WildSite.MARGIN)))
                scouted++
                nextScoutTick = now + config.wildScoutIntervalSeconds.coerceAtLeast(5) * 20
            } else if (s.failed != null) {
                dropTicket(s)
                scout = null
                nextScoutTick = now + config.wildScoutIntervalSeconds.coerceAtLeast(5) * 20
            }
            return
        }
        if (!config.wildPoolEnabled || !enabled()) return
        val half = neededHalf() ?: if (scoutCredits > 0) defaultHalf() else return
        if (scoutCredits == 0 && now < nextScoutTick) return
        if (server.currentSmoothedTickTime > config.wildScoutMaxMspt) return
        if (scoutCredits > 0) scoutCredits--
        scout = WildSearch(emptySet(), half, true, now)
    }

    // Running duels

    /** Called before the players are teleported: saves the area (memory now, disk in the background) and clears hostile mobs. */
    fun onDuelStart(duel: Duel, search: WildSearch) {
        val site = search.site ?: return
        searches.remove(search) // the duel owns the area (and its chunk ticket) now
        val level = server.getLevel(site.world) ?: return
        val snap = RegionSnapshot.capture(level, site.regionMin, site.regionMax)
        val file = dir().resolve("${site.id}.nbt")
        val save = CompletableFuture.runAsync({
            try {
                snap.save(file)
            } catch (e: Exception) {
                Duels.LOGGER.error("Could not write the wild duel snapshot; the area is still rolled back unless the server crashes", e)
            }
        }, Util.ioPool())
        val a = Active(site, snap, search.fromPool, save)
        duel.participants.forEach { a.lastInside[it.uuid] = it.spawn.pos }
        active[duel] = a
        keepLoaded(level, snap)
        a.ticketTick = now
        if (config.wildClearHostiles) clearHostiles(level, site)
    }

    fun siteOf(duel: Duel): WildSite? = active[duel]?.site

    fun searchCount(): Int = searches.size
    fun activeCount(): Int = active.size

    /** Wild areas still in use or waiting to be rolled back (for /duel admin uninstall-check). */
    fun pendingRollbacks(): List<String> =
        active.values.map { "${it.site.cx}, ${it.site.cz} (fight)" } + jobs.map { "${it.file.fileName} (rolling back)" }

    /** The world and saved region of a running wild duel (for spectators). */
    fun fightArea(duel: Duel): Pair<ServerLevel, AABB>? {
        val site = siteOf(duel) ?: return null
        val world = server.getLevel(site.world) ?: return null
        return world to site.regionBox()
    }

    /** After the teleport: show the border to the duelists only. */
    fun afterTeleport(duel: Duel) {
        val site = active[duel]?.site ?: return
        duel.participants.forEach { p -> DuelManager.player(p.uuid)?.let { sendBorder(it, site) } }
    }

    /** After the players were sent home: real border back, then roll the area back. */
    fun onDuelFinished(duel: Duel) {
        val a = active.remove(duel) ?: return
        duel.participants.forEach { p -> DuelManager.player(p.uuid)?.let(::sendRealBorder) }
        startRestore(dir().resolve("${a.site.id}.nbt"), a.snapshot, a.site, a.record, a.save)
    }

    private fun startRestore(file: Path, snap: RegionSnapshot, site: WildSite?, record: WildSiteRecord?, save: CompletableFuture<*>?) {
        val level = server.getLevel(snap.world) ?: return Duels.LOGGER.error("Wild duel dimension {} is missing; can't roll back", snap.world.identifier())
        keepLoaded(level, snap)
        RegionDebris.cleanup(server, level, snap.box().inflate(1.0), snap.keepEntities, { true }, "a wild duel")
        jobs += Job(file, snap, snap.Restore(level), now, site, record, save)
    }

    private fun keepLoaded(level: ServerLevel, snap: RegionSnapshot) {
        snap.chunks().forEach { level.chunkSource.addTicketWithRadius(TicketType.PORTAL, it, 1) }
    }

    fun finishAllNow() {
        for (job in jobs.toList()) {
            job.restore.step(Int.MAX_VALUE, Int.MAX_VALUE)
            finishJob(job)
        }
    }

    private fun finishJob(job: Job) {
        jobs.remove(job)
        val level = server.getLevel(job.snapshot.world)
        level?.let { RegionDebris.cleanup(server, it, job.snapshot.box().inflate(1.0), job.snapshot.keepEntities, { true }, "a wild duel") }
        // The background save must be done before its file is deleted.
        try { job.save?.join() } catch (_: Exception) {}
        try { Files.deleteIfExists(job.file) } catch (e: Exception) { Duels.LOGGER.warn("Could not delete {}", job.file, e) }
        Duels.LOGGER.info("Wild duel area rolled back: {} blocks restored in {} ticks", job.restore.changed, now - job.startTick)
        // Back to exactly how it was: the spot goes (back) into the pool to rest.
        val site = job.site ?: return
        if (level == null || !config.wildPoolEnabled) return
        val baseline = maxInhabited(level, site.cx, site.cz, site.half + WildSite.MARGIN)
        val rec = job.record?.takeIf { it in WildPool.sites }
        if (rec != null) {
            rec.uses++
            rec.lastUsed = System.currentTimeMillis()
            rec.baseline = baseline
            WildPool.save()
        } else if (WildPool.count(site.half) < poolTarget(site.half)) {
            WildPool.add(WildSiteRecord.of(site, baseline).also { it.uses = 1; it.lastUsed = System.currentTimeMillis() })
        }
    }

    fun tick() {
        if (!this::server.isInitialized) return
        val t0 = System.nanoTime()
        for (s in searches.toList()) tickSearch(s)
        tickScout()

        for ((duel, a) in active.entries.toList()) {
            val level = server.getLevel(a.site.world) ?: continue
            if (now - a.ticketTick >= 100) { keepLoaded(level, a.snapshot); a.ticketTick = now }
            if (duel.phase == DuelPhase.FIGHTING) {
                // Picking up block drops is blocked anyway (blocksPickup), so a sweep every 5 ticks is enough.
                if (now % 5 == 0) RegionDebris.removeBlockDrops(level, a.site.regionBox(), a.site::inRegion)
                contain(duel, a, level)
            }
            if (duel.phase != DuelPhase.ENDING) pushOutsiders(duel, a, level)
            if (config.wildClearHostiles && now % 20 == 0) clearHostiles(level, a.site)
            // Re-send now and then in case anything (e.g. a dimension change packet) replaced it on the client.
            if (now % 100 == 0 && duel.phase != DuelPhase.ENDING) afterTeleport(duel)
        }

        val sets = config.rollbackBlocksPerTick.coerceAtLeast(64)
        for (job in jobs.toList()) {
            val level = server.getLevel(job.snapshot.world) ?: continue
            if (now - job.ticketTick >= 100) { keepLoaded(level, job.snapshot); job.ticketTick = now }
            if (job.restore.step(sets * 16, sets)) finishJob(job)
        }
        tickNanosAvg = tickNanosAvg * 0.98 + (System.nanoTime() - t0) * 0.02
    }

    private fun clearHostiles(level: ServerLevel, site: WildSite) {
        level.getEntities(null, site.regionBox().inflate(16.0)) { it is Enemy }.forEach { it.discard() }
    }

    private fun contain(duel: Duel, a: Active, level: ServerLevel) {
        for (part in duel.participants) {
            val player = DuelManager.player(part.uuid) ?: continue
            val pos = player.position()
            val inside = player.level() === level && a.site.insideBorder(pos.x, pos.z) && pos.y >= a.site.minY - 4 && pos.y <= a.site.maxY + 16
            if (inside) { a.lastInside[part.uuid] = pos; continue }
            val back = a.lastInside[part.uuid] ?: part.spawn.pos
            if (player.isPassenger()) player.stopRiding()
            player.teleportTo(level, back.x, back.y, back.z, emptySet(), player.yRot, player.xRot, false)
            player.deltaMovement = Vec3.ZERO
            player.resetFallDistance()
            sendBorder(player, a.site)
            notice(player, "Stay inside the border!")
        }
    }

    private fun pushOutsiders(duel: Duel, a: Active, level: ServerLevel) {
        val site = a.site
        val near = site.regionBox().inflate(16.0)
        for (player in level.players()) {
            if (duel.has(player.uuid)) continue
            if (player.gameMode() == GameType.CREATIVE || player.gameMode() == GameType.SPECTATOR) continue
            if (!player.boundingBox.intersects(near)) continue
            val p = player.position()
            val inside = site.insideBorder(p.x, p.z) && p.y >= site.minY && p.y <= site.maxY
            if (!inside) {
                if (player.onGround()) a.lastOutside[player.uuid] = p
                continue
            }
            if (player.isPassenger()) player.stopRiding()
            val back = a.lastOutside[player.uuid]
            if (back != null) {
                player.teleportTo(level, back.x, back.y, back.z, emptySet(), player.yRot, player.xRot, false)
            } else {
                var x = p.x
                var z = p.z
                val w = p.x - (site.cx - site.half); val e = (site.cx + site.half) - p.x
                val n = p.z - (site.cz - site.half); val s = (site.cz + site.half) - p.z
                when (minOf(w, e, n, s)) {
                    w -> x = site.cx - site.half - 2.5
                    e -> x = site.cx + site.half + 2.5
                    n -> z = site.cz - site.half - 2.5
                    else -> z = site.cz + site.half + 2.5
                }
                val y = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, Mth.floor(x), Mth.floor(z)).toDouble()
                player.teleportTo(level, x, y, z, emptySet(), player.yRot, player.xRot, false)
            }
            player.deltaMovement = Vec3.ZERO
            player.resetFallDistance()
            notice(player, "A duel is happening here.")
        }
    }

    private fun notice(player: ServerPlayer, msg: String) {
        val last = noticeAt[player.uuid]
        if (last != null && now - last < 40) return
        noticeAt[player.uuid] = now
        player.sendSystemMessage(DuelText.error(msg), true)
    }

    // Borders

    fun sendBorder(player: ServerPlayer, site: WildSite) {
        val border = WorldBorder()
        border.setCenter(site.cx.toDouble(), site.cz.toDouble())
        border.setSize(site.half * 2.0)
        border.setWarningBlocks(0)
        border.setWarningTime(0)
        player.connection.send(ClientboundInitializeBorderPacket(border))
    }

    fun sendRealBorder(player: ServerPlayer) {
        player.connection.send(ClientboundInitializeBorderPacket((player.level() as ServerLevel).worldBorder))
    }

    // Rules

    private fun wildDuel(uuid: UUID): Duel? = DuelManager.duelOf(uuid)?.takeIf { it.settings.location == DuelLocation.WILD }

    /** Any wild area being fought in or rolled back. */
    private fun protectedArea(world: Level, pos: BlockPos): Boolean =
        active.values.any { it.site.world == world.dimension() && it.site.inRegion(pos) } ||
            jobs.any { it.snapshot.world == world.dimension() && it.snapshot.contains(pos) }

    fun editError(player: ServerPlayer, world: Level, pos: BlockPos): String? {
        if (player.isCreative || player.isSpectator) return null
        val duel = wildDuel(player.uuid)
        if (duel != null) {
            val site = active[duel]?.site ?: return null
            val ok = world.dimension() == site.world && site.inRegion(pos) && site.columnInsideBorder(pos.x, pos.z)
            return if (ok) null else "You can't build outside the border."
        }
        return if (protectedArea(world, pos)) "A duel is happening here." else null
    }

    /** Outsiders can't fill or empty a bucket in a wild duel area. */
    fun bucketError(player: ServerPlayer): String? {
        if (player.isCreative || wildDuel(player.uuid) != null || (active.isEmpty() && jobs.isEmpty())) return null
        val hit = player.pick(player.blockInteractionRange(), 0f, true) as? BlockHitResult ?: return null
        if (hit.type != HitResult.Type.BLOCK) return null
        val world = player.level()
        return if (protectedArea(world, hit.blockPos) || protectedArea(world, hit.blockPos.relative(hit.direction))) "A duel is happening here." else null
    }

    fun bannedItemError(player: Player, stack: ItemStack): String? {
        if (stack.isEmpty || wildDuel(player.uuid) == null) return null
        val id = BuiltInRegistries.ITEM.getId(stack.item).toString()
        return if (config.wildBannedItems.any { it.equals(id, ignoreCase = true) }) "${stack.hoverName.string} can't be used in wild duels." else null
    }

    fun blocksPickup(player: Player, item: ItemEntity): Boolean {
        val duel = wildDuel(player.uuid) ?: return false
        val site = active[duel]?.site ?: return false
        return RegionDebris.throwerOf(item) == null && site.inRegion(item.blockPosition())
    }

    /**
     * From the explosion mixin. Explosions inside a wild area can't break blocks outside it (those wouldn't be rolled
     * back), and the area itself can only be damaged during the fight.
     */
    fun isExplosionBlocked(world: Level, center: Vec3, pos: BlockPos): Boolean {
        if (active.isEmpty() && jobs.isEmpty()) return false
        val c = BlockPos.containing(center)
        for ((duel, a) in active) {
            if (a.site.world != world.dimension()) continue
            val inPos = a.site.inRegion(pos)
            if (a.site.inRegion(c) && !inPos) return true
            if (inPos && duel.phase != DuelPhase.FIGHTING) return true
        }
        return jobs.any { it.snapshot.world == world.dimension() && it.snapshot.contains(pos) }
    }

    // Admin

    fun adminInfo(admin: ServerPlayer) {
        val g = ChatFormatting.GRAY
        admin.sendSystemMessage(DuelText.prefixed(Component.literal("Wild duels").withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD)))
        admin.sendSystemMessage(Component.literal("   ${if (enabled()) "Enabled" else "Disabled"} · ${config.wildMinDistance}–${config.wildMaxDistance} blocks from spawn · " +
            "border ${config.wildBorderSize}").withStyle(g))
        val d = defaultHalf()
        fun poolLine(label: String, half: Int, target: Int) {
            val all = WildPool.sites.filter { it.half == half }
            val ready = all.count { usable(it, null) }
            admin.sendSystemMessage(Component.literal("   Pool $label: $ready ready, ${all.size - ready} resting/in use, target $target").withStyle(g))
        }
        poolLine("1v1", d, config.wildPoolSize)
        if (config.teamDuelsEnabled) for (size in 2..3) poolLine("${size}v$size", (DuelManager.wildBorderSize(size) / 2).coerceIn(8, 128),
            config.wildTeamPoolSize)
        admin.sendSystemMessage(Component.literal("   Scout: ${if (scout != null) "checking a spot" else if (neededHalf() == null) "pools full" else "next in ${((nextScoutTick - now).coerceAtLeast(0) + 19) / 20}s"}" +
            (if (server.currentSmoothedTickTime > config.wildScoutMaxMspt) " (paused: server busy, ${"%.1f".format(server.currentSmoothedTickTime)} ms/tick)" else "") +
            " · scouted $scouted since start").withStyle(g))
        admin.sendSystemMessage(Component.literal("   Now: searching ${searches.count { !it.done }} · waiting to start ${searches.count { it.site != null }} · " +
            "fighting ${active.size} · rolling back ${jobs.size}").withStyle(g))
        val avg = if (readyCount > 0) "%.1fs".format(readyTicksSum / 20.0 / readyCount) else "-"
        admin.sendSystemMessage(Component.literal("   Since start: $poolHits from the pool, $liveHits found live, $failures failed · spot ready after $avg on average · " +
            "$chunkLoads chunk loads · ${"%.2f".format(tickNanosAvg / 1_000_000.0)} ms/tick").withStyle(g))
        if (rejects.isNotEmpty()) {
            admin.sendSystemMessage(Component.literal("   Why spots were rejected:").withStyle(g))
            rejects.entries.sortedByDescending { it.value }.take(8).forEach {
                admin.sendSystemMessage(Component.literal("     ${it.value}× ${it.key}").withStyle(ChatFormatting.DARK_GRAY))
            }
        }
        for ((duel, a) in active) {
            admin.sendSystemMessage(Component.literal("   ${duel.title()} at ${a.site.cx}, ${a.site.cz}").withStyle(g))
        }
        admin.sendSystemMessage(Component.literal("   ")
            .append(DuelText.button("Sites", ChatFormatting.AQUA, "/duel admin wild sites", "List pool spots"))
            .append(Component.literal(" "))
            .append(DuelText.button("Scout 5", ChatFormatting.GREEN, "/duel admin wild scout 5", "Check 5 spots now, one after another")))
    }

    /** `/duel admin wild scout [n]`: check n spots now (still one at a time), even if the pool is full. */
    fun adminScout(admin: ServerPlayer, n: Int) {
        scoutCredits += n.coerceIn(1, 50)
        nextScoutTick = now
        admin.sendSystemMessage(DuelText.info("Scouting $scoutCredits spot${if (scoutCredits == 1) "" else "s"}, one at a time. /duel admin wild shows progress."))
    }

    fun adminSites(admin: ServerPlayer) {
        if (WildPool.sites.isEmpty()) return admin.sendSystemMessage(DuelText.info("The pool is empty. The scout fills it over time, or use /duel admin wild scout 5 or /duel admin wild addsite."))
        admin.sendSystemMessage(DuelText.prefixed(Component.literal("Wild spot pool (${WildPool.sites.size})").withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD)))
        val busy = busyIds(null)
        for (rec in WildPool.sites.sortedBy { it.half }) {
            val restLeft = config.wildSiteRestMinutes * 60_000L - (System.currentTimeMillis() - rec.lastUsed)
            val status = when {
                rec.id in busy -> "in use"
                restLeft > 0 -> "resting ${(restLeft / 60_000) + 1}m"
                else -> "ready"
            }
            val spot = rec.spawn1.pos
            admin.sendSystemMessage(Component.literal("   ${rec.id.toString().take(8)} · ${rec.cx}, ${rec.cz} · ${rec.half * 2}×${rec.half * 2} · used ${rec.uses}× · $status" +
                (if (rec.curated) " · added by admin" else "") + "  ").withStyle(ChatFormatting.GRAY)
                .append(Component.literal("[TP]").withStyle(ChatFormatting.AQUA).withStyle {
                    it.withClickEvent(ClickEvent.RunCommand("/tp @s ${spot.x} ${spot.y} ${spot.z}")).withHoverEvent(HoverEvent.ShowText(Component.literal("Teleport to its first spawn")))
                })
                .append(Component.literal(" "))
                .append(DuelText.button("Remove", ChatFormatting.RED, "/duel admin wild removesite ${rec.id.toString().take(8)}",
                    "Take it out of the pool")))
        }
    }

    /**
     * `/duel admin wild addsite`: makes the spot you're standing on a hand-picked pool spot (centred on you). Skips the
     * "unclaimed" checks (you know the area), but still needs two safe spawns.
     */
    fun adminAddSite(admin: ServerPlayer) {
        val level = admin.level() as? ServerLevel ?: return
        if (level.dimension() != Level.OVERWORLD) return admin.sendSystemMessage(DuelText.error("Wild duels happen in the overworld."))
        val half = defaultHalf()
        val cx = Mth.floor(admin.x)
        val cz = Mth.floor(admin.z)
        val reach = half + WildSite.MARGIN
        if (overlapsAnything(cx, cz, reach, null)) return admin.sendSystemMessage(DuelText.error("Too close to another wild spot or a running wild duel."))
        var lowest = Int.MAX_VALUE
        var highest = Int.MIN_VALUE
        for (x in cx - half until cx + half) for (z in cz - half until cz + half) {
            val top = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z)
            lowest = minOf(lowest, top); highest = maxOf(highest, top)
        }
        val gap = maxOf(6, half / 3)
        val s1 = findSpawn(level, cx - gap, cz, -90f)
        val s2 = findSpawn(level, cx + gap - 1, cz, 90f)
        if (s1 == null || s2 == null) return admin.sendSystemMessage(DuelText.error("Couldn't find two safe places to spawn ${gap} blocks either side of you (east-west)."))
        val site = WildSite(UUID.randomUUID(), level.dimension(), cx, cz, half,
            maxOf(level.minY, lowest - 8), minOf(level.minY + level.height - 1, highest + 24), s1, s2)
        WildPool.add(WildSiteRecord.of(site, maxInhabited(level, cx, cz, reach), curated = true))
        admin.sendSystemMessage(DuelText.info("Added this spot to the wild pool (${half * 2}×${half * 2}, ground ${lowest}–$highest)."))
    }

    fun adminRemoveSite(admin: ServerPlayer, idPrefix: String?) {
        val rec = if (idPrefix == null) {
            WildPool.sites.minByOrNull { Mth.square(it.cx - admin.x) + Mth.square(it.cz - admin.z) }
                ?.takeIf { Mth.square(it.cx - admin.x) + Mth.square(it.cz - admin.z) < 128.0 * 128.0 }
        } else WildPool.sites.firstOrNull { it.id.toString().startsWith(idPrefix, ignoreCase = true) }
        if (rec == null) return admin.sendSystemMessage(DuelText.error(if (idPrefix == null) "No pool spot within 128 blocks." else "No pool spot $idPrefix."))
        if (rec.id in busyIds(null)) return admin.sendSystemMessage(DuelText.error("That spot is in use right now; try again after the duel."))
        WildPool.remove(rec)
        admin.sendSystemMessage(DuelText.info("Removed pool spot ${rec.id.toString().take(8)} at ${rec.cx}, ${rec.cz}."))
    }

    fun adminClearSites(admin: ServerPlayer) {
        val busy = busyIds(null)
        val removed = WildPool.sites.count { it.id !in busy }
        WildPool.sites.removeIf { it.id !in busy }
        WildPool.save()
        admin.sendSystemMessage(DuelText.info("Removed $removed pool spot${if (removed == 1) "" else "s"} (spots in use stay until their duel ends)."))
    }
}
