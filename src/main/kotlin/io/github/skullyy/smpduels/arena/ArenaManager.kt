package io.github.skullyy.smpduels.arena

import io.github.skullyy.smpduels.DuelManager
import io.github.skullyy.smpduels.DuelQueue
import io.github.skullyy.smpduels.DuelStakes
import io.github.skullyy.smpduels.DuelText
import io.github.skullyy.smpduels.Duels
import io.github.skullyy.smpduels.data.DuelSavedState
import io.github.skullyy.smpduels.mixin.ItemEntityThrowerAccessor
import io.github.skullyy.smpduels.mixin.ProjectileOwnerAccessor
import io.github.skullyy.smpduels.model.Duel
import io.github.skullyy.smpduels.model.DuelLocation
import io.github.skullyy.smpduels.model.DuelPhase
import io.github.skullyy.smpduels.model.Spot
import java.nio.file.Path
import java.util.UUID
import net.minecraft.entity.AreaEffectCloudEntity
import net.minecraft.entity.Entity
import net.minecraft.entity.ExperienceOrbEntity
import net.minecraft.entity.FallingBlockEntity
import net.minecraft.entity.ItemEntity
import net.minecraft.entity.TntEntity
import net.minecraft.entity.decoration.ArmorStandEntity
import net.minecraft.entity.decoration.EndCrystalEntity
import net.minecraft.entity.mob.Monster
import net.minecraft.entity.player.PlayerEntity
import net.minecraft.entity.projectile.PersistentProjectileEntity
import net.minecraft.entity.projectile.ProjectileEntity
import net.minecraft.entity.vehicle.VehicleEntity
import net.minecraft.item.ItemStack
import net.minecraft.particle.ParticleTypes
import net.minecraft.registry.RegistryKey
import net.minecraft.server.MinecraftServer
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.server.world.ChunkTicketType
import net.minecraft.server.world.ServerWorld
import net.minecraft.text.Text
import net.minecraft.util.Formatting
import net.minecraft.util.WorldSavePath
import net.minecraft.util.hit.BlockHitResult
import net.minecraft.util.hit.HitResult
import net.minecraft.util.math.BlockPos
import net.minecraft.util.math.Box
import net.minecraft.util.math.Direction
import net.minecraft.util.math.MathHelper
import net.minecraft.util.math.Vec3d
import net.minecraft.world.GameMode
import net.minecraft.world.Heightmap
import net.minecraft.world.World

/**
 * The server's single duel arena: a fight region set by admins, saved as a [RegionSnapshot] and put back after every duel.
 *
 * States: READY → IN USE (a lobby or duel holds it) → RESETTING → READY. While nobody is fighting, the region is
 * protected: survival players can't build in it and explosions don't break it, so nothing taken from it can be duped
 * by the next reset.
 */
object ArenaManager {
    private lateinit var server: MinecraftServer

    var snapshot: RegionSnapshot? = null
        private set
    private var restore: ActiveRestore? = null
    private var restoreStartTick = 0
    private var ticketRefreshTick = 0
    /** Admin who asked for a manual reset, told when it's done. */
    private var resetRequestedBy: UUID? = null

    /** Last position each arena duelist was seen inside the region, to put them back if they get out. */
    private val lastInside = HashMap<UUID, Vec3d>()
    /** Last spot each nearby non-duelist stood on outside the fight zone, to put them back if they walk in. */
    private val lastOutside = HashMap<UUID, Vec3d>()
    private val noticeAt = HashMap<UUID, Int>()
    /** Admins currently seeing the zone outline, until this tick. */
    private val showingUntil = HashMap<UUID, Int>()
    private var outline: List<Pair<Int, Int>>? = null

    private val now get() = server.ticks
    private fun state() = DuelSavedState.get(server)
    private fun arena() = state().arena
    private fun snapshotPath(): Path = server.getSavePath(WorldSavePath.ROOT).resolve(Duels.MOD_ID).resolve("arena.nbt")

    fun init(server: MinecraftServer) {
        this.server = server
        restore = null
        resetRequestedBy = null
        lastInside.clear()
        lastOutside.clear()
        noticeAt.clear()
        showingUntil.clear()
        outline = null
        snapshot = RegionSnapshot.load(snapshotPath())
        if (arena().needsReset) {
            Duels.LOGGER.info("The duel arena was in use when the server stopped; resetting it now")
            beginReset()
        }
    }

    // Status

    /** The saved snapshot only counts if it was taken of the region currently configured. */
    private fun snapshotMatches(): Boolean {
        val snap = snapshot ?: return false
        val a = arena()
        val p1 = a.pos1 ?: return false
        val p2 = a.pos2 ?: return false
        return a.world == snap.world &&
            snap.min == BlockPos(minOf(p1.x, p2.x), minOf(p1.y, p2.y), minOf(p1.z, p2.z)) &&
            snap.max == BlockPos(maxOf(p1.x, p2.x), maxOf(p1.y, p2.y), maxOf(p1.z, p2.z))
    }

    /** Spawns must be inside the fight area, or the "stay inside" check would keep pulling players back to them. */
    fun isReady(): Boolean {
        val a = arena()
        val s1 = a.spawn1 ?: return false
        val s2 = a.spawn2 ?: return false
        return snapshotMatches() && spawnInZone(s1) && spawnInZone(s2)
    }
    fun isResetting(): Boolean = restore != null

    /** What an admin still has to do before the arena can be used. */
    fun missingSetup(): List<String> {
        val a = arena()
        val out = ArrayList<String>()
        if (a.pos1 == null) out += "/duel admin arena pos1 (one corner of the fight area)"
        if (a.pos2 == null) out += "/duel admin arena pos2 (the opposite corner)"
        if (a.spawn1 == null) out += "/duel admin arena spawn1 (stand where player 1 starts)"
        else if (a.hasRegion && !spawnInZone(a.spawn1!!)) out += "/duel admin arena spawn1 again: it's outside the fight zone"
        if (a.spawn2 == null) out += "/duel admin arena spawn2 (stand where player 2 starts)"
        else if (a.hasRegion && !spawnInZone(a.spawn2!!)) out += "/duel admin arena spawn2 again: it's outside the fight zone"
        if (a.hasRegion && !snapshotMatches()) out += "/duel admin arena save (saves the arena so it can be reset)"
        return out
    }

    // Region queries

    /** Only a saved arena is protected and cleaned; before that it's just a pair of spawn points. */
    private fun activeRegion(): RegionSnapshot? = snapshot?.takeIf { snapshotMatches() }

    private fun buildBox(): BlockBox? {
        val a = arena()
        return BlockBox.of(a.pos1 ?: return null, a.pos2 ?: return null)
    }

    /** The shaped fight zone, if one is set and still lines up with the build box. */
    fun zone(): FightZone? {
        val z = arena().zone ?: return null
        val b = buildBox() ?: return null
        return z.takeIf { it.sameFrame(b.minX, b.minZ, b.sizeX, b.sizeZ) }
    }

    /** Is the column (x, z) part of the fight area? Without a zone, the whole build box is. */
    private fun inFightColumns(x: Int, z: Int): Boolean {
        zone()?.let { return it.contains(x, z) }
        val b = buildBox() ?: return false
        return x in b.minX..b.maxX && z in b.minZ..b.maxZ
    }

    private fun spawnInZone(s: Spot): Boolean {
        if (!regionContains(s)) return false
        val p = BlockPos.ofFloored(s.pos)
        return inFightColumns(p.x, p.z)
    }

    /** Inside the saved build area (arena plus stands). */
    private fun inBuildBox(world: World, pos: BlockPos): Boolean {
        val snap = activeRegion() ?: return false
        return world.registryKey == snap.world && snap.contains(pos)
    }

    /**
     * Which positions are the arena itself: with a fight zone, its columns plus [DuelConfig.arenaWallMargin] blocks
     * around them (the walls), full build-area height; without one, the whole build area. Only this part is reset and
     * protected. Captured once so the per-block reset doesn't redo the lookups.
     */
    private fun arenaFilter(): ((BlockPos) -> Boolean)? {
        val snap = activeRegion() ?: return null
        val z = zone() ?: return { snap.contains(it) }
        val margin = Duels.config.arenaWallMargin.coerceAtLeast(0)
        return { snap.contains(it) && z.inArena(it.x, it.z, margin) }
    }

    /** The arena itself (reset and protected). The stands around it are normal land. */
    fun inRegion(world: World, pos: BlockPos): Boolean {
        val snap = activeRegion() ?: return false
        if (world.registryKey != snap.world) return false
        return arenaFilter()?.invoke(pos) ?: false
    }

    private fun inRegion(entity: Entity): Boolean = inRegion(entity.entityWorld, entity.blockPos)

    /** The world and build box of the saved arena (for spectators). */
    fun fightArea(): Pair<ServerWorld, Box>? {
        val snap = activeRegion() ?: return null
        val world = server.getWorld(snap.world) ?: return null
        return world to snap.box()
    }

    private fun fightActive(): Boolean = DuelManager.arenaDuel()?.phase == DuelPhase.FIGHTING
    private fun isArenaDuelist(uuid: UUID): Boolean = DuelManager.duelOf(uuid)?.settings?.location == DuelLocation.ARENA

    /**
     * From the explosion mixin. Outside a fight the arena can't be blown up (its blocks come back, so the drops would be
     * a dupe). During a fight it can, but the fight's explosions can't damage players' builds in the stands around it.
     */
    fun isExplosionProtected(world: World, pos: BlockPos): Boolean =
        if (fightActive()) inBuildBox(world, pos) && !inRegion(world, pos) else inRegion(world, pos)

    /** Why [player] may not break or place a block at [pos], or null if they may. Creative players (admins building) always may. */
    fun editError(player: ServerPlayerEntity, world: World, pos: BlockPos): String? {
        if (player.isCreative || player.isSpectator) return null
        if (isArenaDuelist(player.uuid)) {
            return if (inRegion(world, pos)) null else "You can't build outside the arena."
        }
        return if (inRegion(world, pos)) "The duel arena is protected." else null
    }

    /** Buckets: outsiders can't fill or empty one in the arena (looked-at block, or the space next to it). */
    fun bucketError(player: ServerPlayerEntity): String? {
        if (player.isCreative || isArenaDuelist(player.uuid)) return null
        if (activeRegion() == null) return null
        val hit = player.raycast(player.blockInteractionRange, 0f, true) as? BlockHitResult ?: return null
        if (hit.type != HitResult.Type.BLOCK) return null
        val world = player.entityWorld
        return if (inRegion(world, hit.blockPos) || inRegion(world, hit.blockPos.offset(hit.side))) "The duel arena is protected." else null
    }

    /**
     * From the item pickup mixin. During an arena fight, items nobody threw (block drops, spilled containers) can't be
     * picked up, because the reset will put those blocks back.
     */
    fun blocksPickup(player: PlayerEntity, item: ItemEntity): Boolean =
        isArenaDuelist(player.uuid) && throwerOf(item) == null && inRegion(item)

    private fun throwerOf(item: ItemEntity): UUID? = RegionDebris.throwerOf(item)

    // Duel hooks

    /** Called before anyone is teleported in. */
    fun onDuelStart(duel: Duel) {
        if (activeRegion() != null) {
            arena().needsReset = true
            state().markDirty()
        }
        duel.participants.forEach { lastInside[it.uuid] = it.spawn.pos }
    }

    /**
     * "FIGHT!": open the spawn rooms by removing their gate blocks (with break particles, no drops). The reset puts
     * them back. Gates outside the arena wouldn't be put back, so they're left alone.
     */
    fun onFightStart() {
        val a = arena()
        val level = server.getWorld(a.world ?: return) ?: return
        if (activeRegion() == null) return
        var skipped = 0
        for (pos in a.gates) {
            if (!inRegion(level, pos)) { skipped++; continue }
            if (!level.getBlockState(pos).isAir) level.breakBlock(pos, false)
        }
        if (skipped > 0) Duels.LOGGER.warn("{} arena gate blocks are outside the arena (reset area) and were not opened", skipped)
    }

    /** Called after both players have been sent home. */
    fun onDuelFinished(duel: Duel) {
        duel.participants.forEach { lastInside.remove(it.uuid) }
        lastOutside.clear()
        beginReset()
    }

    fun tick() {
        if (showingUntil.isNotEmpty() && now % 10 == 0) drawOutline()
        restore?.let { r ->
            val level = server.getWorld(r.world) ?: return@let
            if (now - ticketRefreshTick >= 200) keepLoaded(level)
            val sets = Duels.config.rollbackBlocksPerTick.coerceAtLeast(64)
            if (r.restore.step(sets * 16, sets)) finishReset()
        }

        val duel = DuelManager.arenaDuel() ?: return
        val snap = activeRegion() ?: return
        val level = server.getWorld(snap.world) ?: return
        if (duel.phase == DuelPhase.FIGHTING) {
            removeBlockDrops(level, snap)
            containDuelists(duel, level, snap)
        }
        if (duel.phase != DuelPhase.ENDING) pushOutsiders(duel, level, snap)
    }

    /** Server stopping: finish any reset right now so the world is saved clean. */
    fun finishResetNow() {
        val r = restore ?: return
        r.restore.step(Int.MAX_VALUE, Int.MAX_VALUE)
        finishReset()
    }

    // Reset

    private class ActiveRestore(val world: RegistryKey<World>, val restore: RegionSnapshot.Restore)

    private fun beginReset() {
        val snap = activeRegion()
        if (snap == null) {
            // Nothing saved to reset to (old setup without a region): just clear the flag.
            if (arena().needsReset) { arena().needsReset = false; state().markDirty() }
            return
        }
        val level = server.getWorld(snap.world) ?: return Duels.LOGGER.error("Arena dimension {} is missing; can't reset", snap.world.value)
        keepLoaded(level)
        cleanup(level, snap)
        restore = ActiveRestore(snap.world, snap.Restore(level, arenaFilter() ?: { true }))
        restoreStartTick = now
    }

    private fun finishReset() {
        val r = restore ?: return
        restore = null
        val snap = activeRegion()
        val level = server.getWorld(r.world)
        // Anything that fell or dropped while the blocks were going back (sand, items popping off) goes too.
        if (snap != null && level != null) cleanup(level, snap)
        arena().needsReset = false
        state().markDirty()
        val ticks = now - restoreStartTick
        Duels.LOGGER.info("Duel arena reset: {} blocks restored in {} ticks", r.restore.changed, ticks)
        resetRequestedBy?.let { id ->
            server.playerManager.getPlayer(id)?.sendMessage(DuelText.info("Arena reset finished: ${r.restore.changed} blocks restored."))
        }
        resetRequestedBy = null
    }

    /** Keeps the region's chunks loaded while it is being restored (the ticket expires on its own after 15s). */
    private fun keepLoaded(level: ServerWorld) {
        val snap = activeRegion() ?: return
        snap.chunks().forEach { level.chunkManager.addTicket(ChunkTicketType.PORTAL, it, 1) }
        ticketRefreshTick = now
    }

    /**
     * Clears fight debris from the region. Items someone threw (and tridents/arrows that could be picked up) go back
     * to whoever threw them via the normal delivery (inventory, else /duel spoils). Block drops and crystals are deleted.
     * Pets, animals and anything that was there when the arena was saved are left alone.
     */
    private fun cleanup(level: ServerWorld, snap: RegionSnapshot) {
        // Only the arena itself: things lying around in the stands belong to whoever is there.
        val inArena = arenaFilter() ?: return
        RegionDebris.cleanup(server, level, snap.box().expand(1.0), snap.keepEntities, inArena, "the duel arena")
    }

    private fun removeBlockDrops(level: ServerWorld, snap: RegionSnapshot) {
        val inArena = arenaFilter() ?: return
        RegionDebris.removeBlockDrops(level, snap.box(), inArena)
    }

    private fun containDuelists(duel: Duel, level: ServerWorld, snap: RegionSnapshot) {
        val box = snap.box()
        for (part in duel.participants) {
            val player = DuelManager.player(part.uuid) ?: continue
            val pos = player.entityPos
            // Sideways only: flying over the ceiling (wind charge, riptide) is fine, they come back down.
            val inside = player.entityWorld === level &&
                inFightColumns(MathHelper.floor(pos.x), MathHelper.floor(pos.z)) &&
                pos.y >= box.minY - 1 && pos.y <= box.maxY + 16
            if (inside) {
                lastInside[part.uuid] = pos
                continue
            }
            val back = lastInside[part.uuid] ?: part.spawn.pos
            if (player.hasVehicle()) player.stopRiding()
            player.teleport(level, back.x, back.y, back.z, emptySet(), player.yaw, player.pitch, false)
            player.velocity = Vec3d.ZERO
            player.onLanding()
            notice(player, "Stay inside the arena!")
        }
    }

    /**
     * Players who aren't in the fight are kept out of the fight zone below its ceiling. The stands beside it and
     * anything above the ceiling are fine. Someone who walks in goes back to the last spot they stood on outside;
     * if there is none (they were already inside when the duel started), they go just outside the build area.
     */
    private fun pushOutsiders(duel: Duel, level: ServerWorld, snap: RegionSnapshot) {
        val box = snap.box()
        val near = box.expand(16.0)
        val zone = zone()
        for (player in level.players) {
            if (duel.has(player.uuid)) continue
            if (player.gameMode == GameMode.CREATIVE || player.gameMode == GameMode.SPECTATOR) continue
            if (!player.boundingBox.intersects(near)) continue
            val bp = player.blockPos
            val inZone = zone?.containsBelowCeiling(bp.x, bp.y, bp.z) ?: player.boundingBox.intersects(box)
            if (!inZone) {
                // Only spots they stood on, so nobody gets put back in mid-air and falls straight in again.
                if (player.isOnGround) lastOutside[player.uuid] = player.entityPos
                continue
            }
            if (player.hasVehicle()) player.stopRiding()
            val back = lastOutside[player.uuid]
            if (back != null) {
                player.teleport(level, back.x, back.y, back.z, emptySet(), player.yaw, player.pitch, false)
            } else {
                val p = player.entityPos
                var x = p.x
                var z = p.z
                when (minOf(p.x - box.minX, box.maxX - p.x, p.z - box.minZ, box.maxZ - p.z)) {
                    p.x - box.minX -> x = box.minX - 1.5
                    box.maxX - p.x -> x = box.maxX + 1.5
                    p.z - box.minZ -> z = box.minZ - 1.5
                    else -> z = box.maxZ + 1.5
                }
                val y = level.getTopY(Heightmap.Type.MOTION_BLOCKING_NO_LEAVES, MathHelper.floor(x), MathHelper.floor(z)).toDouble()
                player.teleport(level, x, y, z, emptySet(), player.yaw, player.pitch, false)
            }
            player.velocity = Vec3d.ZERO
            player.onLanding()
            notice(player, "A duel is in progress. Watch from outside the fight zone.")
        }
    }

    private fun notice(player: ServerPlayerEntity, msg: String) {
        val last = noticeAt[player.uuid]
        if (last != null && now - last < 40) return
        noticeAt[player.uuid] = now
        player.sendMessage(DuelText.error(msg), true)
    }

    // Admin

    private fun busyReason(): String? = when {
        DuelManager.arenaDuel() != null -> "a duel is using the arena"
        DuelManager.arenaLobbyActive() -> "two players are setting up a duel in it"
        isResetting() -> "it is being reset"
        else -> null
    }

    fun setCorner(admin: ServerPlayerEntity, index: Int, pos: BlockPos) {
        val a = arena()
        val world = admin.entityWorld.registryKey
        if (a.world != null && a.world != world) {
            // Corners must be in the same dimension; starting over in the new one.
            a.pos1 = null; a.pos2 = null
        }
        a.world = world
        if (index == 1) a.pos1 = pos else a.pos2 = pos
        val hadZone = a.zone != null
        if (hadZone && zone() == null) { a.zone = null; outline = null }
        state().markDirty()
        admin.sendMessage(DuelText.info("Arena corner $index set to ${pos.x}, ${pos.y}, ${pos.z}."))
        if (hadZone && a.zone == null) admin.sendMessage(DuelText.error("The fight zone no longer fits the build area and was cleared. Set it again with /duel admin arena zone."))
        sizeLine()?.let(admin::sendMessage)
        if (a.hasRegion) {
            admin.sendMessage(Text.literal("   Run ").formatted(Formatting.GRAY)
                .append(DuelText.button("/duel admin arena save", Formatting.YELLOW, "/duel admin arena save", "Save the arena as it is now"))
                .append(Text.literal(" once the arena is built the way it should look.").formatted(Formatting.GRAY)))
        }
    }

    private fun sizeLine(): Text? {
        val a = arena()
        val p1 = a.pos1 ?: return null
        val p2 = a.pos2 ?: return null
        val sx = kotlin.math.abs(p1.x - p2.x) + 1
        val sy = kotlin.math.abs(p1.y - p2.y) + 1
        val sz = kotlin.math.abs(p1.z - p2.z) + 1
        val volume = sx.toLong() * sy * sz
        val tooBig = volume > Duels.config.arenaMaxVolume
        return Text.literal("   Fight area: $sx × $sy × $sz = %,d blocks".format(volume) + if (tooBig) " (too big, max %,d)".format(Duels.config.arenaMaxVolume) else "")
            .formatted(if (tooBig) Formatting.RED else Formatting.GRAY)
    }

    fun setSpawn(admin: ServerPlayerEntity, index: Int) {
        val spot = Spot.of(admin)
        val a = arena()
        if (index == 1) a.spawn1 = spot else a.spawn2 = spot
        state().markDirty()
        admin.sendMessage(DuelText.info("Arena spawn $index set to %.1f, %.1f, %.1f.".format(spot.pos.x, spot.pos.y, spot.pos.z)))
        if (a.hasRegion && !regionContains(spot)) {
            admin.sendMessage(DuelText.error("That spot is outside the fight area (pos1/pos2). Spawns must be inside it."))
        }
        readyLine(admin)
    }

    private fun regionContains(spot: Spot): Boolean {
        val a = arena()
        val p1 = a.pos1 ?: return false
        val p2 = a.pos2 ?: return false
        if (a.world != spot.world) return false
        val b = BlockPos.ofFloored(spot.pos)
        return b.x in minOf(p1.x, p2.x)..maxOf(p1.x, p2.x) && b.y in minOf(p1.y, p2.y)..maxOf(p1.y, p2.y) && b.z in minOf(p1.z, p2.z)..maxOf(p1.z,
            p2.z)
    }

    fun save(admin: ServerPlayerEntity) {
        val a = arena()
        val world = a.world
        val p1 = a.pos1
        val p2 = a.pos2
        if (world == null || p1 == null || p2 == null) return admin.sendMessage(DuelText.error("Set both corners first: /duel admin arena pos1 and pos2."))
        busyReason()?.let { return admin.sendMessage(DuelText.error("Can't save right now: $it.")) }
        val volume = (kotlin.math.abs(p1.x - p2.x) + 1).toLong() * (kotlin.math.abs(p1.y - p2.y) + 1) * (kotlin.math.abs(p1.z - p2.z) + 1)
        if (volume > Duels.config.arenaMaxVolume) {
            return admin.sendMessage(DuelText.error("The fight area is %,d blocks; the limit is %,d (arenaMaxVolume in the config).".format(volume, Duels.config.arenaMaxVolume)))
        }
        for ((i, s) in listOf(a.spawn1, a.spawn2).withIndex()) {
            if (s != null && !regionContains(s)) return admin.sendMessage(DuelText.error("Spawn ${i + 1} is outside the fight area. Move it inside, or widen pos1/pos2."))
        }
        val level = server.getWorld(world) ?: return admin.sendMessage(DuelText.error("That dimension isn't loaded."))

        val openGates = a.gates.count { level.getBlockState(it).isAir }
        val snap = RegionSnapshot.capture(level, p1, p2)
        try {
            snap.save(snapshotPath())
        } catch (e: Exception) {
            Duels.LOGGER.error("Could not write the arena snapshot", e)
            return admin.sendMessage(DuelText.error("Couldn't write the arena file: ${e.message}. See the server log."))
        }
        snapshot = snap
        a.needsReset = false
        state().markDirty()
        admin.sendMessage(DuelText.info("Arena saved: ${snap.sizeX} × ${snap.sizeY} × ${snap.sizeZ} (%,d blocks). It will be reset to exactly this after every duel.".format(snap.volume)))
        admin.sendMessage(Text.literal("   If you change the arena later, run /duel admin arena save again, or the next reset undoes your changes.").formatted(Formatting.GRAY))
        if (snap.keepEntities.isNotEmpty()) {
            admin.sendMessage(Text.literal("   ${snap.keepEntities.size} entities (item frames, armor stands, ...) are part of the arena and won't be cleared. " +
                "They aren't restored if destroyed, so keep them out of the fight area.").formatted(Formatting.GRAY))
        }
        if (openGates > 0) {
            admin.sendMessage(DuelText.error("$openGates gate block(s) were open (air) when you saved, so the reset will leave them open. " +
                "Close the spawn rooms and save again."))
        }
        readyLine(admin)
    }

    fun forceReset(admin: ServerPlayerEntity) {
        if (activeRegion() == null) return admin.sendMessage(DuelText.error("The arena hasn't been saved yet (/duel admin arena save)."))
        busyReason()?.let { return admin.sendMessage(DuelText.error("Can't reset right now: $it.")) }
        resetRequestedBy = admin.uuid
        admin.sendMessage(DuelText.info("Resetting the arena…"))
        beginReset()
    }

    fun info(admin: ServerPlayerEntity) {
        val a = arena()
        admin.sendMessage(DuelText.prefixed(Text.literal("Duel arena").formatted(Formatting.GOLD, Formatting.BOLD)))
        fun line(label: String, value: String, ok: Boolean) = admin.sendMessage(
            Text.literal("   ${if (ok) "✔" else "✖"} $label: ").formatted(if (ok) Formatting.GREEN else Formatting.RED)
                .append(Text.literal(value).formatted(Formatting.GRAY)))
        fun fmt(p: BlockPos?) = p?.let { "${it.x}, ${it.y}, ${it.z}" } ?: "not set"
        fun fmt(s: Spot?) = s?.let { "%.1f, %.1f, %.1f".format(it.pos.x, it.pos.y, it.pos.z) } ?: "not set"
        line("Corner 1", fmt(a.pos1) + (a.world?.let { "  (${it.value})" } ?: ""), a.pos1 != null)
        line("Corner 2", fmt(a.pos2), a.pos2 != null)
        sizeLine()?.let(admin::sendMessage)
        line("Spawn 1", fmt(a.spawn1), a.spawn1 != null && (!a.hasRegion || spawnInZone(a.spawn1!!)))
        line("Spawn 2", fmt(a.spawn2), a.spawn2 != null && (!a.hasRegion || spawnInZone(a.spawn2!!)))
        val z = zone()
        line("Fight zone", if (z == null) "whole build area (no shape set)" else zoneDescription(z), true)
        if (z != null) {
            admin.sendMessage(Text.literal("   Reset and protected: the zone plus ${Duels.config.arenaWallMargin} blocks around it (walls). " +
                "The rest of the build area is normal land.").formatted(Formatting.GRAY))
        }
        val level = a.world?.let { server.getWorld(it) }
        val outside = if (level == null) 0 else a.gates.count { !inRegion(level, it) && activeRegion() != null }
        line("Spawn room gates", if (a.gates.isEmpty()) "none" else "${a.gates.size} blocks" +
            if (outside > 0) ", $outside outside the arena (won't open)" else "", outside == 0)
        line("Saved", when {
            snapshot == null -> "never"
            snapshotMatches() -> "yes, resets after every duel"
            else -> "out of date (corners changed since the last save)"
        }, snapshotMatches())
        val status = when {
            !isReady() -> "not ready"
            DuelManager.arenaDuel() != null -> "in use: ${DuelManager.arenaDuel()!!.a.name} vs ${DuelManager.arenaDuel()!!.b.name}"
            DuelManager.arenaLobbyActive() -> "reserved (players are getting ready)"
            isResetting() -> "resetting (%d%%)".format((restore!!.restore.progress * 100).toInt())
            else -> "ready"
        }
        admin.sendMessage(Text.literal("   Status: $status · Queue: ${DuelQueue.size()} pair(s)").formatted(Formatting.GRAY))
        readyLine(admin)
    }

    // Fight zone

    private fun zoneDescription(z: FightZone): String {
        val how = if (z.kind == "circle") "circle" else "detected from the walls"
        return "$how, %,d columns, floor y=${z.floorY}, ceiling y=${z.ceilingY}".format(z.columnCount)
    }

    private fun zoneBusy(admin: ServerPlayerEntity): Boolean {
        val busy = busyReason() ?: return false
        admin.sendMessage(DuelText.error("Can't change the fight zone right now: $busy."))
        return true
    }

    private fun setZone(admin: ServerPlayerEntity, z: FightZone?) {
        arena().zone = z
        outline = null
        state().markDirty()
        if (z != null) {
            admin.sendMessage(DuelText.info("Fight zone set: ${zoneDescription(z)}."))
            admin.sendMessage(Text.literal("   Showing it for 10 seconds: white = floor outline, sparks = ceiling. " +
                "Spectators are fine anywhere outside it or above the ceiling.").formatted(Formatting.GRAY))
            show(admin)
        }
        for ((i, s) in listOf(arena().spawn1, arena().spawn2).withIndex()) {
            if (s != null && !spawnInZone(s)) admin.sendMessage(DuelText.error("Spawn ${i + 1} is outside the fight zone; move it inside."))
        }
        readyLine(admin)
    }

    /** `/duel admin arena zone detect`: work the shape out from the arena's walls, starting at the spawns. */
    fun zoneDetect(admin: ServerPlayerEntity) {
        if (zoneBusy(admin)) return
        val box = buildBox() ?: return admin.sendMessage(DuelText.error("Set the build area first: /duel admin arena pos1 and pos2."))
        val level = server.getWorld(arena().world ?: return) ?: return admin.sendMessage(DuelText.error("That dimension isn't loaded."))
        val seeds = listOfNotNull(arena().spawn1, arena().spawn2).filter { it.world == level.registryKey }.map { BlockPos.ofFloored(it.pos) }
        if (seeds.size < 2) return admin.sendMessage(DuelText.error("Set spawn1 and spawn2 inside the arena first; detection starts from them."))
        when (val r = FightZone.detect(level, box, seeds, arena().gates.map { it.asLong() }.toSet())) {
            is FightZone.DetectResult.Failed -> admin.sendMessage(DuelText.error(r.reason))
            is FightZone.DetectResult.Found -> {
                setZone(admin, r.zone)
                if (r.roofed) {
                    admin.sendMessage(Text.literal("   The arena is closed in all the way to the top of the build area, so the ceiling is there. " +
                        "Use /duel admin arena zone ceiling to lower it.").formatted(Formatting.GRAY))
                }
            }
        }
    }

    /** `/duel admin arena zone circle <radius> [height]`, centred where the admin stands. */
    fun zoneCircle(admin: ServerPlayerEntity, radius: Int, height: Int) {
        if (zoneBusy(admin)) return
        val box = buildBox() ?: return admin.sendMessage(DuelText.error("Set the build area first: /duel admin arena pos1 and pos2."))
        if (admin.entityWorld.registryKey != arena().world) return admin.sendMessage(DuelText.error("Stand in the arena's dimension."))
        val c = admin.entityPos
        val floor = admin.blockPos.y
        val z = FightZone.circle(box, c.x, c.z, radius.toDouble(), floor, minOf(floor + height, box.maxY))
        val clipped = c.x - radius < box.minX || c.x + radius > box.maxX + 1 || c.z - radius < box.minZ || c.z + radius > box.maxZ + 1
        if (z.columnCount == 0) return admin.sendMessage(DuelText.error("That circle doesn't overlap the build area."))
        setZone(admin, z)
        if (clipped) admin.sendMessage(DuelText.error("The circle goes past the build area and was cut off at its edge. Widen pos1/pos2 to fit it."))
    }

    /** `/duel admin arena zone ceiling [y]`: outsiders above this height aren't moved out. */
    fun zoneCeiling(admin: ServerPlayerEntity, y: Int) {
        if (zoneBusy(admin)) return
        val z = zone() ?: return admin.sendMessage(DuelText.error("Set a fight zone first: /duel admin arena zone detect or zone circle."))
        if (y <= z.floorY) return admin.sendMessage(DuelText.error("The ceiling has to be above the floor (y=${z.floorY})."))
        setZone(admin, z.withCeiling(y))
    }

    fun zoneClear(admin: ServerPlayerEntity) {
        if (zoneBusy(admin)) return
        arena().zone = null
        outline = null
        state().markDirty()
        admin.sendMessage(DuelText.info("Fight zone cleared: the whole build area is the fight area again."))
        readyLine(admin)
    }

    /** `/duel admin arena show`: outline the fight zone with particles (only this admin sees them) for 10 seconds. */
    fun show(admin: ServerPlayerEntity) {
        if (buildBox() == null) return admin.sendMessage(DuelText.error("Set the build area first: /duel admin arena pos1 and pos2."))
        showingUntil[admin.uuid] = now + 200
        drawOutline()
    }

    private fun drawOutline() {
        showingUntil.entries.removeIf { it.value < now }
        val box = buildBox() ?: return showingUntil.clear()
        val level = server.getWorld(arena().world ?: return) ?: return
        val z = zone()
        val edges = outline ?: (z?.edgeColumns() ?: buildList {
            for (x in box.minX..box.maxX) { add(x to box.minZ); add(x to box.maxZ) }
            for (zz in box.minZ + 1 until box.maxZ) { add(box.minX to zz); add(box.maxX to zz) }
        }).also { outline = it }
        val floor = (z?.floorY ?: box.minY) + 0.1
        val ceiling = (z?.ceilingY ?: box.maxY) + 1.0
        val step = (edges.size / 600 + 1)
        for ((id, _) in showingUntil) {
            val admin = server.playerManager.getPlayer(id) ?: continue
            if (admin.entityWorld !== level) continue
            for (i in edges.indices step step) {
                val (x, zz) = edges[i]
                level.spawnParticles(admin, ParticleTypes.END_ROD, true, false, x + 0.5, floor, zz + 0.5, 1, 0.0, 0.0, 0.0, 0.0)
                level.spawnParticles(admin, ParticleTypes.ELECTRIC_SPARK, true, false, x + 0.5, ceiling, zz + 0.5, 1, 0.0, 0.0, 0.0, 0.0)
            }
            for (g in arena().gates.take(512)) {
                level.spawnParticles(admin, ParticleTypes.HAPPY_VILLAGER, true, false, g.x + 0.5, g.y + 0.5, g.z + 0.5, 2, 0.3, 0.3, 0.3, 0.0)
            }
        }
    }

    // Spawn room gates

    /** The block the admin is looking at, within 10 blocks. */
    private fun lookedAt(admin: ServerPlayerEntity): BlockPos? {
        val hit = admin.raycast(10.0, 0f, false) as? BlockHitResult ?: return null
        return if (hit.type == HitResult.Type.BLOCK) hit.blockPos else null
    }

    /** The connected blocks of the same type as the one at [start] (a door, a wall of glass, a grid of iron bars), max 512. */
    private fun connectedSameBlock(level: ServerWorld, start: BlockPos): Set<BlockPos> {
        val block = level.getBlockState(start).block
        val out = LinkedHashSet<BlockPos>()
        val queue = ArrayDeque<BlockPos>()
        queue += start
        out += start
        while (queue.isNotEmpty() && out.size < 512) {
            val p = queue.removeFirst()
            for (d in Direction.entries) {
                val n = p.offset(d)
                if (n !in out && level.getBlockState(n).isOf(block)) { out += n; queue += n }
            }
        }
        return out
    }

    /** `/duel admin arena gate add`: the door of a spawn room. Removed at "FIGHT!", put back by the reset. */
    fun gateAdd(admin: ServerPlayerEntity) {
        if (zoneBusy(admin)) return
        val a = arena()
        if (a.world != null && admin.entityWorld.registryKey != a.world) return admin.sendMessage(DuelText.error("Stand in the arena's dimension."))
        val pos = lookedAt(admin) ?: return admin.sendMessage(DuelText.error("Look at the block that closes off a spawn room (within 10 blocks)."))
        val level = admin.entityWorld as ServerWorld
        val state = level.getBlockState(pos)
        val blocks = connectedSameBlock(level, pos)
        val added = blocks.count { a.gates.add(it) }
        state().markDirty()
        outline = null
        admin.sendMessage(DuelText.info("Gate added: $added ${state.block.name.string} block(s) (${a.gates.size} gate blocks in total). " +
            "They disappear when the fight starts and come back with the reset."))
        if (blocks.size >= 512) admin.sendMessage(DuelText.error("Stopped at 512 connected blocks; build the gate from a block that isn't used around it."))
        admin.sendMessage(Text.literal("   Build each gate from a block the walls around it don't use, or the selection spreads into the wall. " +
            "Then run zone detect (it can see through gates) and save.").formatted(Formatting.GRAY))
        showingUntil[admin.uuid] = now + 200
        drawOutline()
    }

    fun gateRemove(admin: ServerPlayerEntity) {
        if (zoneBusy(admin)) return
        val pos = lookedAt(admin) ?: return admin.sendMessage(DuelText.error("Look at a gate block (within 10 blocks)."))
        val a = arena()
        if (pos !in a.gates) return admin.sendMessage(DuelText.error("That block isn't part of a gate. /duel admin arena show highlights them in green."))
        val removed = connectedSameBlock(admin.entityWorld as ServerWorld, pos).count { a.gates.remove(it) }
        state().markDirty()
        admin.sendMessage(DuelText.info("Gate removed ($removed blocks). ${a.gates.size} gate blocks left."))
    }

    fun gateClear(admin: ServerPlayerEntity) {
        if (zoneBusy(admin)) return
        arena().gates.clear()
        state().markDirty()
        admin.sendMessage(DuelText.info("All spawn room gates removed."))
    }

    private fun readyLine(admin: ServerPlayerEntity) {
        val missing = missingSetup()
        if (missing.isEmpty()) {
            admin.sendMessage(DuelText.info("The arena is ready for duels."))
        } else {
            admin.sendMessage(Text.literal("   Still to do:").formatted(Formatting.YELLOW))
            missing.forEach { admin.sendMessage(Text.literal("    • $it").formatted(Formatting.GRAY)) }
        }
    }
}
