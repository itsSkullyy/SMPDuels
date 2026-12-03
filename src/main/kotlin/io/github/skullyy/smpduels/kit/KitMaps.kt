package io.github.skullyy.smpduels.kit

import com.google.gson.GsonBuilder
import com.google.gson.reflect.TypeToken
import io.github.skullyy.smpduels.DuelManager
import io.github.skullyy.smpduels.DuelText
import io.github.skullyy.smpduels.Duels
import io.github.skullyy.smpduels.arena.RegionSnapshot
import io.github.skullyy.smpduels.model.Duel
import io.github.skullyy.smpduels.model.DuelPhase
import io.github.skullyy.smpduels.model.Spot
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.CompletableFuture
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.monster.Enemy
import net.minecraft.world.entity.player.Player
import net.minecraft.network.protocol.game.ClientboundInitializeBorderPacket
import net.minecraft.resources.ResourceKey
import net.minecraft.core.registries.Registries
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerPlayer
import net.minecraft.server.level.TicketType
import net.minecraft.server.level.ServerLevel
import net.minecraft.network.chat.Component
import net.minecraft.ChatFormatting
import net.minecraft.resources.Identifier
import net.minecraft.world.level.storage.LevelResource
import net.minecraft.core.BlockPos
import net.minecraft.world.phys.AABB
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.phys.Vec3
import net.minecraft.world.level.Level
import net.minecraft.world.level.border.WorldBorder

/**
 * Kit maps. Admins build small maps (about 60×60) anywhere and save them as templates. Kit matches are fought on
 * copies in an empty void dimension (`smpduels:duel_maps`, shipped as a datapack inside the mod, vanilla dimension type
 * so vanilla clients are fine). Each template has [DuelConfig.kitMapSlots] slots on a grid (one map every 1024 blocks
 * along x, slots every 256 along z); a slot's copy is checked/pasted while the players are in Ready Up and reset
 * afterwards with the same diff restore as the arena. The SMP is never touched.
 *
 * During a match: a personal border around the map, players can't leave it sideways, falling more than
 * [DuelConfig.kitVoidFallBlocks] below the map counts as dying, and hostile mobs are cleared.
 */
object KitMaps {
    val DIM: ResourceKey<Level> = ResourceKey.create(Registries.DIMENSION, Identifier.fromNamespaceAndPath(Duels.MOD_ID, "duel_maps"))
    private const val MAX_SIZE = 128
    private const val PAD = 8
    private const val BASE_Y = 64

    private lateinit var server: MinecraftServer
    private val config get() = Duels.config
    private val now get() = server.tickCount
    private val GSON = GsonBuilder().setPrettyPrinting().create()

    /** A saved template. Spawn offsets are relative to the template's lowest corner. */
    data class MapMeta(
        var name: String = "",
        var index: Int = 0,
        /** Kit ids this map is used for (empty = every kit). */
        var kits: MutableList<String> = ArrayList(),
        var sizeX: Int = 0, var sizeY: Int = 0, var sizeZ: Int = 0,
        var s1x: Double = 0.0, var s1y: Double = 0.0, var s1z: Double = 0.0, var s1yaw: Float = 0f,
        var s2x: Double = 0.0, var s2y: Double = 0.0, var s2z: Double = 0.0, var s2yaw: Float = 0f,
    )

    /** One copy of a map. */
    class Slot internal constructor(val map: MapMeta, val index: Int) {
        val origin: BlockPos get() = BlockPos(map.index * 1024 + 64, BASE_Y, index * 256 + 64)
        val box: AABB get() = AABB(origin.x.toDouble(), origin.y.toDouble(), origin.z.toDouble(),
            (origin.x + map.sizeX).toDouble(), (origin.y + map.sizeY).toDouble(), (origin.z + map.sizeZ).toDouble())
        val centerX get() = origin.x + map.sizeX / 2.0
        val centerZ get() = origin.z + map.sizeZ / 2.0
        internal var busy = false
        internal var job: Job? = null
        internal var future: CompletableFuture<*>? = null
        internal var ticketTick = 0
        internal val lastInside = HashMap<UUID, Vec3>()
        /** Ready once the map copy is in place (Ready Up waits on this). */
        val ready get() = busy && future == null && job == null

        fun spawn(n: Int): Spot =
            if (n == 1) Spot(DIM, Vec3(origin.x + map.s1x, origin.y + map.s1y, origin.z + map.s1z), map.s1yaw, 0f)
            else Spot(DIM, Vec3(origin.x + map.s2x, origin.y + map.s2y, origin.z + map.s2z), map.s2yaw, 0f)
    }

    /** Puts a slot back to exactly the template: diff restore of the map, then clears anything that ended up around it. */
    internal class Job(val restore: RegionSnapshot.Restore, val pad: BlockPos, val padMax: BlockPos, val skip: AABB) {
        var cursor = 0L
        val total get() = (padMax.x - pad.x + 1).toLong() * (padMax.y - pad.y + 1) * (padMax.z - pad.z + 1)
    }

    private val maps = LinkedHashMap<String, MapMeta>()
    private val templates = HashMap<String, RegionSnapshot>()
    private val slots = HashMap<String, MutableList<Slot>>()
    private val active = HashMap<Duel, Slot>()
    private class Selection { var world: ResourceKey<Level>? = null; var pos1: BlockPos? = null; var pos2: BlockPos? = null; var spawn1: Spot? = null; var spawn2: Spot? = null }
    private val selections = HashMap<UUID, Selection>()

    private fun dir() = server.getWorldPath(LevelResource.ROOT).resolve(Duels.MOD_ID).resolve("maps")
    fun world(): ServerLevel? = if (this::server.isInitialized) server.getLevel(DIM) else null

    fun init(server: MinecraftServer) {
        this.server = server
        maps.clear(); templates.clear(); slots.clear(); active.clear(); selections.clear()
        val file = dir().resolve("maps.json")
        if (Files.exists(file)) {
            try {
                val type = object : TypeToken<List<MapMeta>>() {}.type
                val list: List<MapMeta> = Files.newBufferedReader(file).use { GSON.fromJson(it, type) } ?: emptyList()
                list.forEach { maps[it.name] = it }
            } catch (e: Exception) {
                Duels.LOGGER.error("Could not read kit maps {}", file, e)
            }
        }
        if (world() == null) Duels.LOGGER.warn("The kit map dimension smpduels:duel_maps isn't loaded; kit duels are unavailable")
    }

    private fun saveMeta() {
        try {
            val file = dir().resolve("maps.json")
            Files.createDirectories(file.parent)
            val tmp = file.resolveSibling("maps.json.tmp")
            Files.newBufferedWriter(tmp).use { GSON.toJson(maps.values.toList(), it) }
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (e: Exception) {
            Duels.LOGGER.error("Could not save kit maps", e)
        }
    }

    private fun template(name: String): RegionSnapshot? =
        templates[name] ?: RegionSnapshot.load(dir().resolve("$name.nbt"))?.also { templates[name] = it }

    fun mapsFor(kit: String): List<MapMeta> = maps.values.filter { it.kits.isEmpty() || kit in it.kits }

    /** Why kit [kit] can't be played right now, or null. */
    fun unavailableReason(kit: String): String? = when {
        world() == null -> "The kit map dimension isn't loaded on this server."
        mapsFor(kit).isEmpty() -> "There are no maps for ${KitManager.name(kit)} yet. Ask an admin."
        else -> null
    }

    // Slots

    private fun slotsOf(map: MapMeta): MutableList<Slot> {
        val list = slots.getOrPut(map.name) { ArrayList() }
        while (list.size < config.kitMapSlots.coerceIn(1, 64)) list += Slot(map, list.size)
        return list
    }

    /** Takes a free copy of a random map for [kit] and starts getting it ready. Null if every slot is busy. */
    fun reserve(kit: String): Slot? {
        val level = world() ?: return null
        val free = mapsFor(kit).flatMap { slotsOf(it) }.filter { !it.busy }
        val slot = free.shuffled().firstOrNull() ?: return null
        val snap = template(slot.map.name) ?: return null
        slot.busy = true
        slot.lastInside.clear()
        val center = ChunkPos.containing(BlockPos.containing(slot.centerX, 0.0, slot.centerZ))
        slot.future = level.chunkSource.addTicketAndLoadWithRadius(TicketType.PORTAL, center, radius(slot))
        slot.ticketTick = now
        slot.job = makeJob(level, slot, snap)
        return slot
    }

    private fun radius(slot: Slot) = (maxOf(slot.map.sizeX, slot.map.sizeZ) / 2 + PAD + 15) / 16 + 1

    private fun makeJob(level: ServerLevel, slot: Slot, snap: RegionSnapshot): Job {
        val placed = snap.relocated(DIM, slot.origin)
        val o = slot.origin
        return Job(placed.Restore(level), o.offset(-PAD, -32, -PAD),
            o.offset(slot.map.sizeX - 1 + PAD, slot.map.sizeY - 1 + 16, slot.map.sizeZ - 1 + PAD), slot.box)
    }

    /** The lobby was called off before the fight. The copy stays as it is (reset happens before the next use anyway). */
    fun release(slot: Slot?) {
        slot ?: return
        slot.busy = false
        slot.future = null
        slot.job = null
    }

    private fun step(level: ServerLevel, slot: Slot): Boolean {
        val job = slot.job ?: return true
        val budget = config.rollbackBlocksPerTick.coerceAtLeast(64)
        if (!job.restore.done) { job.restore.step(budget * 16, budget); return false }
        // Clear the space around the map (lava or water that ran off it, blocks built out over the edge).
        val pos = BlockPos.MutableBlockPos()
        val sx = job.padMax.x - job.pad.x + 1
        val sz = job.padMax.z - job.pad.z + 1
        var checks = 0
        var sets = 0
        while (job.cursor < job.total && checks < budget * 16 && sets < budget) {
            val i = job.cursor
            pos.set(job.pad.x + (i % sx).toInt(), job.pad.y + (i / (sx.toLong() * sz)).toInt(), job.pad.z + ((i / sx) % sz).toInt())
            job.cursor++
            checks++
            if (job.skip.contains(pos.x + 0.5, pos.y + 0.5, pos.z + 0.5)) continue
            if (!level.getBlockState(pos).isAir) { level.setBlock(pos, Blocks.AIR.defaultBlockState(), 2 or 16); sets++ }
        }
        return job.cursor >= job.total
    }

    // Matches

    fun onDuelStart(duel: Duel, slot: Slot) {
        active[duel] = slot
        duel.participants.forEach { slot.lastInside[it.uuid] = it.spawn.pos }
        world()?.let { level -> clearMobs(level, slot) }
    }

    fun afterTeleport(duel: Duel) {
        val slot = active[duel] ?: return
        duel.participants.forEach { p -> DuelManager.player(p.uuid)?.let { sendBorder(it, slot) } }
    }

    /** After the players went home: reset the copy (it stays busy until that's done). */
    fun onDuelFinished(duel: Duel) {
        val slot = active.remove(duel) ?: return
        val level = world() ?: return release(slot)
        val snap = template(slot.map.name) ?: return release(slot)
        clearEntities(level, slot)
        slot.job = makeJob(level, slot, snap)
        slot.future = null
    }

    fun slotOf(duel: Duel): Slot? = active[duel]

    /**
     * Between rounds: puts the copy back to the template while the players wait at their spawns (drops, arrows and
     * pearls are cleared first). [Slot.ready] is false until it's done.
     */
    fun resetForRound(duel: Duel) {
        val slot = active[duel] ?: return
        val level = world() ?: return
        val snap = template(slot.map.name) ?: return
        clearEntities(level, slot)
        slot.lastInside.clear()
        duel.participants.forEach { slot.lastInside[it.uuid] = it.spawn.pos }
        slot.job = makeJob(level, slot, snap)
    }

    /** Whether the copy for [duel] is fully in place (always true for duels without one). */
    fun roundReady(duel: Duel): Boolean = active[duel]?.let { it.job == null } ?: true

    fun fightArea(duel: Duel): Pair<ServerLevel, AABB>? {
        val slot = active[duel] ?: return null
        return (world() ?: return null) to slot.box
    }

    private fun sendBorder(player: ServerPlayer, slot: Slot) {
        val border = WorldBorder()
        border.setCenter(slot.centerX, slot.centerZ)
        border.setSize(maxOf(slot.map.sizeX, slot.map.sizeZ).toDouble())
        border.setWarningBlocks(0)
        border.setWarningTime(0)
        player.connection.send(ClientboundInitializeBorderPacket(border))
    }

    private fun clearMobs(level: ServerLevel, slot: Slot) {
        level.getEntities(null, slot.box.inflate(16.0)) { it is Enemy }.forEach { it.discard() }
    }

    /** Everything that isn't a player goes: drops, arrows, crystals, mobs (kit items must never be kept). */
    private fun clearEntities(level: ServerLevel, slot: Slot) {
        level.getEntities(null, slot.box.inflate(PAD.toDouble(), 32.0, PAD.toDouble())) { it !is Player }.forEach(Entity::discard)
    }

    fun tick() {
        if (!this::server.isInitialized) return
        val level = world() ?: return
        for (list in slots.values) for (slot in list) {
            if (!slot.busy && slot.job == null) continue
            if (now - slot.ticketTick >= 100) {
                level.chunkSource.addTicketWithRadius(TicketType.PORTAL, ChunkPos.containing(BlockPos.containing(slot.centerX, 0.0, slot.centerZ)), radius(slot))
                slot.ticketTick = now
            }
            val f = slot.future
            if (f != null) { if (!f.isDone) continue; slot.future = null }
            if (slot.job != null && step(level, slot)) {
                slot.job = null
                // A finished reset (no duel waiting on it) frees the slot.
                if (active.values.none { it === slot } && !reservedByLobby(slot)) slot.busy = false
            }
        }
        for ((duel, slot) in active.entries.toList()) {
            if (duel.phase == DuelPhase.ENDING) continue
            for (part in duel.participants) {
                val p = DuelManager.player(part.uuid) ?: continue
                if (part.eliminated) continue
                val pos = p.position()
                val box = slot.box
                val inside = p.level() === level && pos.x >= box.minX && pos.x <= box.maxX && pos.z >= box.minZ && pos.z <= box.maxZ
                if (inside && pos.y < box.minY - config.kitVoidFallBlocks) {
                    // Fell off the map.
                    DuelManager.voidOut(p)
                    continue
                }
                if (inside) { slot.lastInside[part.uuid] = pos; continue }
                val back = slot.lastInside[part.uuid] ?: part.spawn.pos
                p.teleportTo(level, back.x, back.y, back.z, emptySet(), p.yRot, p.xRot, false)
                p.deltaMovement = Vec3.ZERO
                p.resetFallDistance()
                sendBorder(p, slot)
            }
            if (now % 20 == 0) clearMobs(level, slot)
            if (now % 100 == 0) afterTeleport(duel)
        }
    }

    /** Slots a lobby is holding (busy, no duel yet): they stay busy after their prepare job. */
    private val lobbyHeld = HashSet<Slot>()
    private fun reservedByLobby(slot: Slot) = slot in lobbyHeld
    fun holdForLobby(slot: Slot) { lobbyHeld += slot }
    fun unholdForLobby(slot: Slot?) { slot?.let { lobbyHeld -= it } }

    /**
     * Breaking in a kit match: the same rules as building, and only blocks placed during the match. The map itself
     * (anything still the same block as in the template) can't be broken.
     */
    fun breakError(player: ServerPlayer, world: Level, pos: BlockPos): String? {
        editError(player, world, pos)?.let { return it }
        val duel = DuelManager.duelOf(player.uuid) ?: return null
        if (duel.settings.kit == null) return null
        val slot = active[duel] ?: return null
        val snap = template(slot.map.name) ?: return null
        val o = slot.origin
        val original = snap.stateAt(snap.min.offset(pos.x - o.x, pos.y - o.y, pos.z - o.z)) ?: return null
        return if (!original.isAir && world.getBlockState(pos).block == original.block) "You can only break blocks placed during the match." else null
    }

    /** Kit duelists can only build in kits that allow it, and only on the map. */
    fun editError(player: ServerPlayer, world: Level, pos: BlockPos): String? {
        val duel = DuelManager.duelOf(player.uuid) ?: return null
        val kit = duel.settings.kit ?: return null
        val s = KitManager.settings(kit)
        if (s?.allowBuilding != true) return "Building is off in ${KitManager.name(kit)} duels."
        val slot = active[duel] ?: return null
        return if (world.dimension() == DIM && slot.box.inflate(0.0, 16.0, 0.0).contains(pos.x + 0.5, pos.y + 0.5,
            pos.z + 0.5)) null else "You can't build off the map."
    }

    // Admin

    private fun sel(admin: ServerPlayer) = selections.getOrPut(admin.uuid) { Selection() }

    fun adminCorner(admin: ServerPlayer, n: Int, pos: BlockPos) {
        val s = sel(admin)
        if (s.world != null && s.world != admin.level().dimension()) { s.pos1 = null; s.pos2 = null; s.spawn1 = null; s.spawn2 = null }
        s.world = admin.level().dimension()
        if (n == 1) s.pos1 = pos else s.pos2 = pos
        admin.sendSystemMessage(DuelText.info("Kit map corner $n set to ${pos.x}, ${pos.y}, ${pos.z}." + sizeText(s)))
    }

    private fun sizeText(s: Selection): String {
        val a = s.pos1 ?: return ""
        val b = s.pos2 ?: return ""
        return " Size ${kotlin.math.abs(a.x - b.x) + 1}×${kotlin.math.abs(a.y - b.y) + 1}×${kotlin.math.abs(a.z - b.z) + 1}."
    }

    fun adminSpawn(admin: ServerPlayer, n: Int) {
        val s = sel(admin)
        s.world = admin.level().dimension()
        val spot = Spot.of(admin)
        if (n == 1) s.spawn1 = spot else s.spawn2 = spot
        admin.sendSystemMessage(DuelText.info("Kit map spawn $n set where you stand, facing your way."))
    }

    fun adminSave(admin: ServerPlayer, name: String, kits: List<String>) {
        val s = sel(admin)
        val a = s.pos1; val b = s.pos2; val s1 = s.spawn1; val s2 = s.spawn2
        if (a == null || b == null || s1 == null || s2 == null) return admin.sendSystemMessage(DuelText.error("Set pos1, pos2, spawn1 and spawn2 first (/duel admin map ...)."))
        if (!name.matches(Regex("[a-z0-9_]{1,32}"))) return admin.sendSystemMessage(DuelText.error("Map names: lowercase letters, numbers and _ (up to 32)."))
        val unknown = kits.filter { it !in config.kits.keys }
        if (unknown.isNotEmpty()) return admin.sendSystemMessage(DuelText.error("Unknown kits: ${unknown.joinToString()}. Kits: ${config.kits.keys.joinToString()}"))
        val level = server.getLevel(s.world ?: return) ?: return
        val min = BlockPos(minOf(a.x, b.x), minOf(a.y, b.y), minOf(a.z, b.z))
        val max = BlockPos(maxOf(a.x, b.x), maxOf(a.y, b.y), maxOf(a.z, b.z))
        val size = max.subtract(min).offset(1, 1, 1)
        if (size.x > MAX_SIZE || size.y > MAX_SIZE || size.z > MAX_SIZE) return admin.sendSystemMessage(DuelText.error("Too big: kit maps can be at most $MAX_SIZE blocks each way (about 60×60 is ideal)."))
        fun inside(p: Vec3) = p.x >= min.x && p.x < max.x + 1 && p.y >= min.y && p.y < max.y + 1 && p.z >= min.z && p.z < max.z + 1
        if (!inside(s1.pos) || !inside(s2.pos)) return admin.sendSystemMessage(DuelText.error("Both spawns must be inside the corners."))
        if (maps[name]?.let { m -> slots[m.name]?.any { it.busy } } == true) return admin.sendSystemMessage(DuelText.error("That map is in use right now; try again when its matches end."))
        val snap = RegionSnapshot.capture(level, min, max)
        try {
            snap.save(dir().resolve("$name.nbt"))
        } catch (e: Exception) {
            Duels.LOGGER.error("Could not save kit map {}", name, e)
            return admin.sendSystemMessage(DuelText.error("Couldn't save the map (see the server log)."))
        }
        val index = maps[name]?.index ?: ((maps.values.maxOfOrNull { it.index } ?: -1) + 1)
        maps[name] = MapMeta(name, index, kits.toMutableList(), size.x, size.y, size.z,
            s1.pos.x - min.x, s1.pos.y - min.y, s1.pos.z - min.z, s1.yaw, s2.pos.x - min.x, s2.pos.y - min.y, s2.pos.z - min.z, s2.yaw)
        templates[name] = snap
        slots.remove(name) // copies are rebuilt from the new template on next use
        saveMeta()
        admin.sendSystemMessage(DuelText.info("Saved kit map '$name' (${size.x}×${size.y}×${size.z}) for " +
            (if (kits.isEmpty()) "every kit" else kits.joinToString { KitManager.name(it) }) + "."))
    }

    fun adminKits(admin: ServerPlayer, name: String, kits: List<String>) {
        val m = maps[name] ?: return admin.sendSystemMessage(DuelText.error("No kit map '$name'."))
        val list = if (kits.size == 1 && kits[0] == "all") emptyList() else kits
        val unknown = list.filter { it !in config.kits.keys }
        if (unknown.isNotEmpty()) return admin.sendSystemMessage(DuelText.error("Unknown kits: ${unknown.joinToString()}."))
        m.kits = list.toMutableList()
        saveMeta()
        admin.sendSystemMessage(DuelText.info("'$name' is now used for ${if (list.isEmpty()) "every kit" else list.joinToString { KitManager.name(it) }}."))
    }

    fun adminRemove(admin: ServerPlayer, name: String) {
        val m = maps[name] ?: return admin.sendSystemMessage(DuelText.error("No kit map '$name'."))
        if (slots[m.name]?.any { it.busy } == true) return admin.sendSystemMessage(DuelText.error("That map is in use right now."))
        maps.remove(name); templates.remove(name); slots.remove(name)
        Files.deleteIfExists(dir().resolve("$name.nbt"))
        saveMeta()
        admin.sendSystemMessage(DuelText.info("Removed kit map '$name'. (Its old copies stay in the void dimension, unused.)"))
    }

    fun adminList(admin: ServerPlayer) {
        if (maps.isEmpty()) return admin.sendSystemMessage(DuelText.info("No kit maps yet. Build one, then /duel admin map pos1, pos2, spawn1, spawn2, save <name> [kits]."))
        admin.sendSystemMessage(DuelText.prefixed(Component.literal("Kit maps").withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD)))
        for (m in maps.values) {
            val busy = slots[m.name]?.count { it.busy } ?: 0
            admin.sendSystemMessage(Component.literal("   ${m.name} · ${m.sizeX}×${m.sizeY}×${m.sizeZ} · " +
                (if (m.kits.isEmpty()) "every kit" else m.kits.joinToString { KitManager.name(it) }) + " · $busy/${config.kitMapSlots} in use  ").withStyle(ChatFormatting.GRAY)
                .append(DuelText.button("View", ChatFormatting.AQUA, "/duel admin map view ${m.name}", "Teleport to a copy of it")))
        }
        if (world() == null) admin.sendSystemMessage(Component.literal("   ⚠ The smpduels:duel_maps dimension isn't loaded.").withStyle(ChatFormatting.RED))
    }

    /** `/duel admin map view <name>`: pastes slot 0 if needed and teleports the admin (creative/spectator) above it. */
    fun adminView(admin: ServerPlayer, name: String) {
        val m = maps[name] ?: return admin.sendSystemMessage(DuelText.error("No kit map '$name'."))
        val level = world() ?: return admin.sendSystemMessage(DuelText.error("The kit map dimension isn't loaded."))
        if (!admin.isCreative && !admin.isSpectator) return admin.sendSystemMessage(DuelText.error("Switch to creative or spectator mode first."))
        val slot = slotsOf(m)[0]
        if (!slot.busy && slot.job == null) {
            template(m.name)?.let { slot.job = makeJob(level, slot, it) }
        }
        admin.teleportTo(level, slot.centerX, slot.origin.y + m.sizeY + 4.0, slot.centerZ, emptySet(), admin.yRot, 60f, false)
        admin.sendSystemMessage(DuelText.info("Viewing a copy of '$name' (it may take a moment to appear)."))
    }
}
