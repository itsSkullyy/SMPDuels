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
import net.minecraft.world.entity.AreaEffectCloud
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.ExperienceOrb
import net.minecraft.world.entity.item.FallingBlockEntity
import net.minecraft.world.entity.item.ItemEntity
import net.minecraft.world.entity.item.PrimedTnt
import net.minecraft.world.entity.decoration.ArmorStand
import net.minecraft.world.entity.boss.enderdragon.EndCrystal
import net.minecraft.world.entity.monster.Enemy
import net.minecraft.world.entity.player.Player
import net.minecraft.world.entity.projectile.arrow.AbstractArrow
import net.minecraft.world.entity.projectile.Projectile
import net.minecraft.world.entity.vehicle.VehicleEntity
import net.minecraft.world.item.ItemStack
import net.minecraft.core.particles.ParticleTypes
import net.minecraft.resources.ResourceKey
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerPlayer
import net.minecraft.server.level.TicketType
import net.minecraft.server.level.ServerLevel
import net.minecraft.network.chat.Component
import net.minecraft.ChatFormatting
import net.minecraft.world.level.storage.LevelResource
import net.minecraft.world.phys.BlockHitResult
import net.minecraft.world.phys.HitResult
import net.minecraft.core.BlockPos
import net.minecraft.world.phys.AABB
import net.minecraft.core.Direction
import net.minecraft.util.Mth
import net.minecraft.world.phys.Vec3
import net.minecraft.world.level.GameType
import net.minecraft.world.level.levelgen.Heightmap
import net.minecraft.world.level.Level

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
    private val lastInside = HashMap<UUID, Vec3>()
    /** Last spot each nearby non-duelist stood on outside the fight zone, to put them back if they walk in. */
    private val lastOutside = HashMap<UUID, Vec3>()
    private val noticeAt = HashMap<UUID, Int>()
    /** Admins currently seeing the zone outline, until this tick. */
    private val showingUntil = HashMap<UUID, Int>()
    private var outline: List<Pair<Int, Int>>? = null

    private val now get() = server.tickCount
    private fun state() = DuelSavedState.get(server)
    private fun arena() = state().arena
    private fun snapshotPath(): Path = server.getWorldPath(LevelResource.ROOT).resolve(Duels.MOD_ID).resolve("arena.nbt")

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
        val p = BlockPos.containing(s.pos)
        return inFightColumns(p.x, p.z)
    }

    /** Inside the saved build area (arena plus stands). */
    private fun inBuildBox(world: Level, pos: BlockPos): Boolean {
        val snap = activeRegion() ?: return false
        return world.dimension() == snap.world && snap.contains(pos)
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
    fun inRegion(world: Level, pos: BlockPos): Boolean {
        val snap = activeRegion() ?: return false
        if (world.dimension() != snap.world) return false
        return arenaFilter()?.invoke(pos) ?: false
    }

    private fun inRegion(entity: Entity): Boolean = inRegion(entity.level(), entity.blockPosition())

    /** The world and build box of the saved arena (for spectators). */
    fun fightArea(): Pair<ServerLevel, AABB>? {
        val snap = activeRegion() ?: return null
        val world = server.getLevel(snap.world) ?: return null
        return world to snap.box()
    }

    private fun fightActive(): Boolean = DuelManager.arenaDuel()?.phase == DuelPhase.FIGHTING
    private fun isArenaDuelist(uuid: UUID): Boolean = DuelManager.duelOf(uuid)?.settings?.location == DuelLocation.ARENA

    /**
     * From the explosion mixin. Outside a fight the arena can't be blown up (its blocks come back, so the drops would be
     * a dupe). During a fight it can, but the fight's explosions can't damage players' builds in the stands around it.
     */
    fun isExplosionProtected(world: Level, pos: BlockPos): Boolean =
        if (fightActive()) inBuildBox(world, pos) && !inRegion(world, pos) else inRegion(world, pos)

    /** Why [player] may not break or place a block at [pos], or null if they may. Creative players (admins building) always may. */
    fun editError(player: ServerPlayer, world: Level, pos: BlockPos): String? {
        if (player.isCreative || player.isSpectator) return null
        if (isArenaDuelist(player.uuid)) {
            return if (inRegion(world, pos)) null else "You can't build outside the arena."
        }
        return if (inRegion(world, pos)) "The duel arena is protected." else null
    }

    /** Buckets: outsiders can't fill or empty one in the arena (looked-at block, or the space next to it). */
    fun bucketError(player: ServerPlayer): String? {
        if (player.isCreative || isArenaDuelist(player.uuid)) return null
        if (activeRegion() == null) return null
        val hit = player.pick(player.blockInteractionRange(), 0f, true) as? BlockHitResult ?: return null
        if (hit.type != HitResult.Type.BLOCK) return null
        val world = player.level()
        return if (inRegion(world, hit.blockPos) || inRegion(world, hit.blockPos.relative(hit.direction))) "The duel arena is protected." else null
    }

    /**
     * From the item pickup mixin. During an arena fight, items nobody threw (block drops, spilled containers) can't be
     * picked up, because the reset will put those blocks back.
     */
    fun blocksPickup(player: Player, item: ItemEntity): Boolean =
        isArenaDuelist(player.uuid) && throwerOf(item) == null && inRegion(item)

    private fun throwerOf(item: ItemEntity): UUID? = RegionDebris.throwerOf(item)

    // Duel hooks

    /** Called before anyone is teleported in. */
    fun onDuelStart(duel: Duel) {
        if (activeRegion() != null) {
            arena().needsReset = true
            state().setDirty()
        }
        duel.participants.forEach { lastInside[it.uuid] = it.spawn.pos }
    }

    /**
     * "FIGHT!": open the spawn rooms by removing their gate blocks (with break particles, no drops). The reset puts
     * them back. Gates outside the arena wouldn't be put back, so they're left alone.
     */
    fun onFightStart() {
        val a = arena()
        val level = server.getLevel(a.world ?: return) ?: return
        if (activeRegion() == null) return
        var skipped = 0
        for (pos in a.gates) {
            if (!inRegion(level, pos)) { skipped++; continue }
            if (!level.getBlockState(pos).isAir) level.destroyBlock(pos, false)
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
            val level = server.getLevel(r.world) ?: return@let
            if (now - ticketRefreshTick >= 200) keepLoaded(level)
            val sets = Duels.config.rollbackBlocksPerTick.coerceAtLeast(64)
            if (r.restore.step(sets * 16, sets)) finishReset()
        }

        val duel = DuelManager.arenaDuel() ?: return
        val snap = activeRegion() ?: return
        val level = server.getLevel(snap.world) ?: return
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

    private class ActiveRestore(val world: ResourceKey<Level>, val restore: RegionSnapshot.Restore)

    private fun beginReset() {
        val snap = activeRegion()
        if (snap == null) {
            // Nothing saved to reset to (old setup without a region): just clear the flag.
            if (arena().needsReset) { arena().needsReset = false; state().setDirty() }
            return
        }
        val level = server.getLevel(snap.world) ?: return Duels.LOGGER.error("Arena dimension {} is missing; can't reset", snap.world.identifier())
        keepLoaded(level)
        cleanup(level, snap)
        restore = ActiveRestore(snap.world, snap.Restore(level, arenaFilter() ?: { true }))
        restoreStartTick = now
    }

    private fun finishReset() {
        val r = restore ?: return
        restore = null
        val snap = activeRegion()
        val level = server.getLevel(r.world)
        // Anything that fell or dropped while the blocks were going back (sand, items popping off) goes too.
        if (snap != null && level != null) cleanup(level, snap)
        arena().needsReset = false
        state().setDirty()
        val ticks = now - restoreStartTick
        Duels.LOGGER.info("Duel arena reset: {} blocks restored in {} ticks", r.restore.changed, ticks)
        resetRequestedBy?.let { id ->
            server.playerList.getPlayer(id)?.sendSystemMessage(DuelText.info("Arena reset finished: ${r.restore.changed} blocks restored."))
        }
        resetRequestedBy = null
    }

    /** Keeps the region's chunks loaded while it is being restored (the ticket expires on its own after 15s). */
    private fun keepLoaded(level: ServerLevel) {
        val snap = activeRegion() ?: return
        snap.chunks().forEach { level.chunkSource.addTicketWithRadius(TicketType.PORTAL, it, 1) }
        ticketRefreshTick = now
    }

    /**
     * Clears fight debris from the region. Items someone threw (and tridents/arrows that could be picked up) go back
     * to whoever threw them via the normal delivery (inventory, else /duel spoils). Block drops and crystals are deleted.
     * Pets, animals and anything that was there when the arena was saved are left alone.
     */
    private fun cleanup(level: ServerLevel, snap: RegionSnapshot) {
        // Only the arena itself: things lying around in the stands belong to whoever is there.
        val inArena = arenaFilter() ?: return
        RegionDebris.cleanup(server, level, snap.box().inflate(1.0), snap.keepEntities, inArena, "the duel arena")
    }

    private fun removeBlockDrops(level: ServerLevel, snap: RegionSnapshot) {
        val inArena = arenaFilter() ?: return
        RegionDebris.removeBlockDrops(level, snap.box(), inArena)
    }

    private fun containDuelists(duel: Duel, level: ServerLevel, snap: RegionSnapshot) {
        val box = snap.box()
        for (part in duel.participants) {
            val player = DuelManager.player(part.uuid) ?: continue
            val pos = player.position()
            // Sideways only: flying over the ceiling (wind charge, riptide) is fine, they come back down.
            val inside = player.level() === level &&
                inFightColumns(Mth.floor(pos.x), Mth.floor(pos.z)) &&
                pos.y >= box.minY - 1 && pos.y <= box.maxY + 16
            if (inside) {
                lastInside[part.uuid] = pos
                continue
            }
            val back = lastInside[part.uuid] ?: part.spawn.pos
            if (player.isPassenger()) player.stopRiding()
            player.teleportTo(level, back.x, back.y, back.z, emptySet(), player.yRot, player.xRot, false)
            player.deltaMovement = Vec3.ZERO
            player.resetFallDistance()
            notice(player, "Stay inside the arena!")
        }
    }

    /**
     * Players who aren't in the fight are kept out of the fight zone below its ceiling. The stands beside it and
     * anything above the ceiling are fine. Someone who walks in goes back to the last spot they stood on outside;
     * if there is none (they were already inside when the duel started), they go just outside the build area.
     */
    private fun pushOutsiders(duel: Duel, level: ServerLevel, snap: RegionSnapshot) {
        val box = snap.box()
        val near = box.inflate(16.0)
        val zone = zone()
        for (player in level.players()) {
            if (duel.has(player.uuid)) continue
            if (player.gameMode() == GameType.CREATIVE || player.gameMode() == GameType.SPECTATOR) continue
            if (!player.boundingBox.intersects(near)) continue
            val bp = player.blockPosition()
            val inZone = zone?.containsBelowCeiling(bp.x, bp.y, bp.z) ?: player.boundingBox.intersects(box)
            if (!inZone) {
                // Only spots they stood on, so nobody gets put back in mid-air and falls straight in again.
                if (player.onGround()) lastOutside[player.uuid] = player.position()
                continue
            }
            if (player.isPassenger()) player.stopRiding()
            val back = lastOutside[player.uuid]
            if (back != null) {
                player.teleportTo(level, back.x, back.y, back.z, emptySet(), player.yRot, player.xRot, false)
            } else {
                val p = player.position()
                var x = p.x
                var z = p.z
                when (minOf(p.x - box.minX, box.maxX - p.x, p.z - box.minZ, box.maxZ - p.z)) {
                    p.x - box.minX -> x = box.minX - 1.5
                    box.maxX - p.x -> x = box.maxX + 1.5
                    p.z - box.minZ -> z = box.minZ - 1.5
                    else -> z = box.maxZ + 1.5
                }
                val y = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, Mth.floor(x), Mth.floor(z)).toDouble()
                player.teleportTo(level, x, y, z, emptySet(), player.yRot, player.xRot, false)
            }
            player.deltaMovement = Vec3.ZERO
            player.resetFallDistance()
            notice(player, "A duel is in progress. Watch from outside the fight zone.")
        }
    }

    private fun notice(player: ServerPlayer, msg: String) {
        val last = noticeAt[player.uuid]
        if (last != null && now - last < 40) return
        noticeAt[player.uuid] = now
        player.sendSystemMessage(DuelText.error(msg), true)
    }

    // Admin

    private fun busyReason(): String? = when {
        DuelManager.arenaDuel() != null -> "a duel is using the arena"
        DuelManager.arenaLobbyActive() -> "two players are setting up a duel in it"
        isResetting() -> "it is being reset"
        else -> null
    }

    fun setCorner(admin: ServerPlayer, index: Int, pos: BlockPos) {
        val a = arena()
        val world = admin.level().dimension()
        if (a.world != null && a.world != world) {
            // Corners must be in the same dimension; starting over in the new one.
            a.pos1 = null; a.pos2 = null
        }
        a.world = world
        if (index == 1) a.pos1 = pos else a.pos2 = pos
        val hadZone = a.zone != null
        if (hadZone && zone() == null) { a.zone = null; outline = null }
        state().setDirty()
        admin.sendSystemMessage(DuelText.info("Arena corner $index set to ${pos.x}, ${pos.y}, ${pos.z}."))
        if (hadZone && a.zone == null) admin.sendSystemMessage(DuelText.error("The fight zone no longer fits the build area and was cleared. Set it again with /duel admin arena zone."))
        sizeLine()?.let(admin::sendSystemMessage)
        if (a.hasRegion) {
            admin.sendSystemMessage(Component.literal("   Run ").withStyle(ChatFormatting.GRAY)
                .append(DuelText.button("/duel admin arena save", ChatFormatting.YELLOW, "/duel admin arena save", "Save the arena as it is now"))
                .append(Component.literal(" once the arena is built the way it should look.").withStyle(ChatFormatting.GRAY)))
        }
    }

    private fun sizeLine(): Component? {
        val a = arena()
        val p1 = a.pos1 ?: return null
        val p2 = a.pos2 ?: return null
        val sx = kotlin.math.abs(p1.x - p2.x) + 1
        val sy = kotlin.math.abs(p1.y - p2.y) + 1
        val sz = kotlin.math.abs(p1.z - p2.z) + 1
        val volume = sx.toLong() * sy * sz
        val tooBig = volume > Duels.config.arenaMaxVolume
        return Component.literal("   Fight area: $sx × $sy × $sz = %,d blocks".format(volume) + if (tooBig) " (too big, max %,d)".format(Duels.config.arenaMaxVolume) else "")
            .withStyle(if (tooBig) ChatFormatting.RED else ChatFormatting.GRAY)
    }

    fun setSpawn(admin: ServerPlayer, index: Int) {
        val spot = Spot.of(admin)
        val a = arena()
        if (index == 1) a.spawn1 = spot else a.spawn2 = spot
        state().setDirty()
        admin.sendSystemMessage(DuelText.info("Arena spawn $index set to %.1f, %.1f, %.1f.".format(spot.pos.x, spot.pos.y, spot.pos.z)))
        if (a.hasRegion && !regionContains(spot)) {
            admin.sendSystemMessage(DuelText.error("That spot is outside the fight area (pos1/pos2). Spawns must be inside it."))
        }
        readyLine(admin)
    }

    private fun regionContains(spot: Spot): Boolean {
        val a = arena()
        val p1 = a.pos1 ?: return false
        val p2 = a.pos2 ?: return false
        if (a.world != spot.world) return false
        val b = BlockPos.containing(spot.pos)
        return b.x in minOf(p1.x, p2.x)..maxOf(p1.x, p2.x) && b.y in minOf(p1.y, p2.y)..maxOf(p1.y, p2.y) && b.z in minOf(p1.z, p2.z)..maxOf(p1.z,
            p2.z)
    }

    fun save(admin: ServerPlayer) {
        val a = arena()
        val world = a.world
        val p1 = a.pos1
        val p2 = a.pos2
        if (world == null || p1 == null || p2 == null) return admin.sendSystemMessage(DuelText.error("Set both corners first: /duel admin arena pos1 and pos2."))
        busyReason()?.let { return admin.sendSystemMessage(DuelText.error("Can't save right now: $it.")) }
        val volume = (kotlin.math.abs(p1.x - p2.x) + 1).toLong() * (kotlin.math.abs(p1.y - p2.y) + 1) * (kotlin.math.abs(p1.z - p2.z) + 1)
        if (volume > Duels.config.arenaMaxVolume) {
            return admin.sendSystemMessage(DuelText.error("The fight area is %,d blocks; the limit is %,d (arenaMaxVolume in the config).".format(volume, Duels.config.arenaMaxVolume)))
        }
        for ((i, s) in listOf(a.spawn1, a.spawn2).withIndex()) {
            if (s != null && !regionContains(s)) return admin.sendSystemMessage(DuelText.error("Spawn ${i + 1} is outside the fight area. Move it inside, or widen pos1/pos2."))
        }
        val level = server.getLevel(world) ?: return admin.sendSystemMessage(DuelText.error("That dimension isn't loaded."))

        val openGates = a.gates.count { level.getBlockState(it).isAir }
        val snap = RegionSnapshot.capture(level, p1, p2)
        try {
            snap.save(snapshotPath())
        } catch (e: Exception) {
            Duels.LOGGER.error("Could not write the arena snapshot", e)
            return admin.sendSystemMessage(DuelText.error("Couldn't write the arena file: ${e.message}. See the server log."))
        }
        snapshot = snap
        a.needsReset = false
        state().setDirty()
        admin.sendSystemMessage(DuelText.info("Arena saved: ${snap.sizeX} × ${snap.sizeY} × ${snap.sizeZ} (%,d blocks). It will be reset to exactly this after every duel.".format(snap.volume)))
        admin.sendSystemMessage(Component.literal("   If you change the arena later, run /duel admin arena save again, or the next reset undoes your changes.").withStyle(ChatFormatting.GRAY))
        if (snap.keepEntities.isNotEmpty()) {
            admin.sendSystemMessage(Component.literal("   ${snap.keepEntities.size} entities (item frames, armor stands, ...) are part of the arena and won't be cleared. " +
                "They aren't restored if destroyed, so keep them out of the fight area.").withStyle(ChatFormatting.GRAY))
        }
        if (openGates > 0) {
            admin.sendSystemMessage(DuelText.error("$openGates gate block(s) were open (air) when you saved, so the reset will leave them open. " +
                "Close the spawn rooms and save again."))
        }
        readyLine(admin)
    }

    fun forceReset(admin: ServerPlayer) {
        if (activeRegion() == null) return admin.sendSystemMessage(DuelText.error("The arena hasn't been saved yet (/duel admin arena save)."))
        busyReason()?.let { return admin.sendSystemMessage(DuelText.error("Can't reset right now: $it.")) }
        resetRequestedBy = admin.uuid
        admin.sendSystemMessage(DuelText.info("Resetting the arena…"))
        beginReset()
    }

    fun info(admin: ServerPlayer) {
        val a = arena()
        admin.sendSystemMessage(DuelText.prefixed(Component.literal("Duel arena").withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD)))
        fun line(label: String, value: String, ok: Boolean) = admin.sendSystemMessage(
            Component.literal("   ${if (ok) "✔" else "✖"} $label: ").withStyle(if (ok) ChatFormatting.GREEN else ChatFormatting.RED)
                .append(Component.literal(value).withStyle(ChatFormatting.GRAY)))
        fun fmt(p: BlockPos?) = p?.let { "${it.x}, ${it.y}, ${it.z}" } ?: "not set"
        fun fmt(s: Spot?) = s?.let { "%.1f, %.1f, %.1f".format(it.pos.x, it.pos.y, it.pos.z) } ?: "not set"
        line("Corner 1", fmt(a.pos1) + (a.world?.let { "  (${it.identifier()})" } ?: ""), a.pos1 != null)
        line("Corner 2", fmt(a.pos2), a.pos2 != null)
        sizeLine()?.let(admin::sendSystemMessage)
        line("Spawn 1", fmt(a.spawn1), a.spawn1 != null && (!a.hasRegion || spawnInZone(a.spawn1!!)))
        line("Spawn 2", fmt(a.spawn2), a.spawn2 != null && (!a.hasRegion || spawnInZone(a.spawn2!!)))
        val z = zone()
        line("Fight zone", if (z == null) "whole build area (no shape set)" else zoneDescription(z), true)
        if (z != null) {
            admin.sendSystemMessage(Component.literal("   Reset and protected: the zone plus ${Duels.config.arenaWallMargin} blocks around it (walls). " +
                "The rest of the build area is normal land.").withStyle(ChatFormatting.GRAY))
        }
        val level = a.world?.let { server.getLevel(it) }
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
        admin.sendSystemMessage(Component.literal("   Status: $status · Queue: ${DuelQueue.size()} pair(s)").withStyle(ChatFormatting.GRAY))
        readyLine(admin)
    }

    // Fight zone

    private fun zoneDescription(z: FightZone): String {
        val how = if (z.kind == "circle") "circle" else "detected from the walls"
        return "$how, %,d columns, floor y=${z.floorY}, ceiling y=${z.ceilingY}".format(z.columnCount)
    }

    private fun zoneBusy(admin: ServerPlayer): Boolean {
        val busy = busyReason() ?: return false
        admin.sendSystemMessage(DuelText.error("Can't change the fight zone right now: $busy."))
        return true
    }

    private fun setZone(admin: ServerPlayer, z: FightZone?) {
        arena().zone = z
        outline = null
        state().setDirty()
        if (z != null) {
            admin.sendSystemMessage(DuelText.info("Fight zone set: ${zoneDescription(z)}."))
            admin.sendSystemMessage(Component.literal("   Showing it for 10 seconds: white = floor outline, sparks = ceiling. " +
                "Spectators are fine anywhere outside it or above the ceiling.").withStyle(ChatFormatting.GRAY))
            show(admin)
        }
        for ((i, s) in listOf(arena().spawn1, arena().spawn2).withIndex()) {
            if (s != null && !spawnInZone(s)) admin.sendSystemMessage(DuelText.error("Spawn ${i + 1} is outside the fight zone; move it inside."))
        }
        readyLine(admin)
    }

    /** `/duel admin arena zone detect`: work the shape out from the arena's walls, starting at the spawns. */
    fun zoneDetect(admin: ServerPlayer) {
        if (zoneBusy(admin)) return
        val box = buildBox() ?: return admin.sendSystemMessage(DuelText.error("Set the build area first: /duel admin arena pos1 and pos2."))
        val level = server.getLevel(arena().world ?: return) ?: return admin.sendSystemMessage(DuelText.error("That dimension isn't loaded."))
        val seeds = listOfNotNull(arena().spawn1, arena().spawn2).filter { it.world == level.dimension() }.map { BlockPos.containing(it.pos) }
        if (seeds.size < 2) return admin.sendSystemMessage(DuelText.error("Set spawn1 and spawn2 inside the arena first; detection starts from them."))
        when (val r = FightZone.detect(level, box, seeds, arena().gates.map { it.asLong() }.toSet())) {
            is FightZone.DetectResult.Failed -> admin.sendSystemMessage(DuelText.error(r.reason))
            is FightZone.DetectResult.Found -> {
                setZone(admin, r.zone)
                if (r.roofed) {
                    admin.sendSystemMessage(Component.literal("   The arena is closed in all the way to the top of the build area, so the ceiling is there. " +
                        "Use /duel admin arena zone ceiling to lower it.").withStyle(ChatFormatting.GRAY))
                }
            }
        }
    }

    /** `/duel admin arena zone circle <radius> [height]`, centred where the admin stands. */
    fun zoneCircle(admin: ServerPlayer, radius: Int, height: Int) {
        if (zoneBusy(admin)) return
        val box = buildBox() ?: return admin.sendSystemMessage(DuelText.error("Set the build area first: /duel admin arena pos1 and pos2."))
        if (admin.level().dimension() != arena().world) return admin.sendSystemMessage(DuelText.error("Stand in the arena's dimension."))
        val c = admin.position()
        val floor = admin.blockPosition().y
        val z = FightZone.circle(box, c.x, c.z, radius.toDouble(), floor, minOf(floor + height, box.maxY))
        val clipped = c.x - radius < box.minX || c.x + radius > box.maxX + 1 || c.z - radius < box.minZ || c.z + radius > box.maxZ + 1
        if (z.columnCount == 0) return admin.sendSystemMessage(DuelText.error("That circle doesn't overlap the build area."))
        setZone(admin, z)
        if (clipped) admin.sendSystemMessage(DuelText.error("The circle goes past the build area and was cut off at its edge. Widen pos1/pos2 to fit it."))
    }

    /** `/duel admin arena zone ceiling [y]`: outsiders above this height aren't moved out. */
    fun zoneCeiling(admin: ServerPlayer, y: Int) {
        if (zoneBusy(admin)) return
        val z = zone() ?: return admin.sendSystemMessage(DuelText.error("Set a fight zone first: /duel admin arena zone detect or zone circle."))
        if (y <= z.floorY) return admin.sendSystemMessage(DuelText.error("The ceiling has to be above the floor (y=${z.floorY})."))
        setZone(admin, z.withCeiling(y))
    }

    fun zoneClear(admin: ServerPlayer) {
        if (zoneBusy(admin)) return
        arena().zone = null
        outline = null
        state().setDirty()
        admin.sendSystemMessage(DuelText.info("Fight zone cleared: the whole build area is the fight area again."))
        readyLine(admin)
    }

    /** `/duel admin arena show`: outline the fight zone with particles (only this admin sees them) for 10 seconds. */
    fun show(admin: ServerPlayer) {
        if (buildBox() == null) return admin.sendSystemMessage(DuelText.error("Set the build area first: /duel admin arena pos1 and pos2."))
        showingUntil[admin.uuid] = now + 200
        drawOutline()
    }

    private fun drawOutline() {
        showingUntil.entries.removeIf { it.value < now }
        val box = buildBox() ?: return showingUntil.clear()
        val level = server.getLevel(arena().world ?: return) ?: return
        val z = zone()
        val edges = outline ?: (z?.edgeColumns() ?: buildList {
            for (x in box.minX..box.maxX) { add(x to box.minZ); add(x to box.maxZ) }
            for (zz in box.minZ + 1 until box.maxZ) { add(box.minX to zz); add(box.maxX to zz) }
        }).also { outline = it }
        val floor = (z?.floorY ?: box.minY) + 0.1
        val ceiling = (z?.ceilingY ?: box.maxY) + 1.0
        val step = (edges.size / 600 + 1)
        for ((id, _) in showingUntil) {
            val admin = server.playerList.getPlayer(id) ?: continue
            if (admin.level() !== level) continue
            for (i in edges.indices step step) {
                val (x, zz) = edges[i]
                level.sendParticles(admin, ParticleTypes.END_ROD, true, false, x + 0.5, floor, zz + 0.5, 1, 0.0, 0.0, 0.0, 0.0)
                level.sendParticles(admin, ParticleTypes.ELECTRIC_SPARK, true, false, x + 0.5, ceiling, zz + 0.5, 1, 0.0, 0.0, 0.0, 0.0)
            }
            for (g in arena().gates.take(512)) {
                level.sendParticles(admin, ParticleTypes.HAPPY_VILLAGER, true, false, g.x + 0.5, g.y + 0.5, g.z + 0.5, 2, 0.3, 0.3, 0.3, 0.0)
            }
        }
    }

    // Spawn room gates

    /** The block the admin is looking at, within 10 blocks. */
    private fun lookedAt(admin: ServerPlayer): BlockPos? {
        val hit = admin.pick(10.0, 0f, false) as? BlockHitResult ?: return null
        return if (hit.type == HitResult.Type.BLOCK) hit.blockPos else null
    }

    /** The connected blocks of the same type as the one at [start] (a door, a wall of glass, a grid of iron bars), max 512. */
    private fun connectedSameBlock(level: ServerLevel, start: BlockPos): Set<BlockPos> {
        val block = level.getBlockState(start).block
        val out = LinkedHashSet<BlockPos>()
        val queue = ArrayDeque<BlockPos>()
        queue += start
        out += start
        while (queue.isNotEmpty() && out.size < 512) {
            val p = queue.removeFirst()
            for (d in Direction.entries) {
                val n = p.relative(d)
                if (n !in out && level.getBlockState(n).`is`(block)) { out += n; queue += n }
            }
        }
        return out
    }

    /** `/duel admin arena gate add`: the door of a spawn room. Removed at "FIGHT!", put back by the reset. */
    fun gateAdd(admin: ServerPlayer) {
        if (zoneBusy(admin)) return
        val a = arena()
        if (a.world != null && admin.level().dimension() != a.world) return admin.sendSystemMessage(DuelText.error("Stand in the arena's dimension."))
        val pos = lookedAt(admin) ?: return admin.sendSystemMessage(DuelText.error("Look at the block that closes off a spawn room (within 10 blocks)."))
        val level = admin.level() as ServerLevel
        val state = level.getBlockState(pos)
        val blocks = connectedSameBlock(level, pos)
        val added = blocks.count { a.gates.add(it) }
        state().setDirty()
        outline = null
        admin.sendSystemMessage(DuelText.info("Gate added: $added ${state.block.name.string} block(s) (${a.gates.size} gate blocks in total). " +
            "They disappear when the fight starts and come back with the reset."))
        if (blocks.size >= 512) admin.sendSystemMessage(DuelText.error("Stopped at 512 connected blocks; build the gate from a block that isn't used around it."))
        admin.sendSystemMessage(Component.literal("   Build each gate from a block the walls around it don't use, or the selection spreads into the wall. " +
            "Then run zone detect (it can see through gates) and save.").withStyle(ChatFormatting.GRAY))
        showingUntil[admin.uuid] = now + 200
        drawOutline()
    }

    fun gateRemove(admin: ServerPlayer) {
        if (zoneBusy(admin)) return
        val pos = lookedAt(admin) ?: return admin.sendSystemMessage(DuelText.error("Look at a gate block (within 10 blocks)."))
        val a = arena()
        if (pos !in a.gates) return admin.sendSystemMessage(DuelText.error("That block isn't part of a gate. /duel admin arena show highlights them in green."))
        val removed = connectedSameBlock(admin.level() as ServerLevel, pos).count { a.gates.remove(it) }
        state().setDirty()
        admin.sendSystemMessage(DuelText.info("Gate removed ($removed blocks). ${a.gates.size} gate blocks left."))
    }

    fun gateClear(admin: ServerPlayer) {
        if (zoneBusy(admin)) return
        arena().gates.clear()
        state().setDirty()
        admin.sendSystemMessage(DuelText.info("All spawn room gates removed."))
    }

    private fun readyLine(admin: ServerPlayer) {
        val missing = missingSetup()
        if (missing.isEmpty()) {
            admin.sendSystemMessage(DuelText.info("The arena is ready for duels."))
        } else {
            admin.sendSystemMessage(Component.literal("   Still to do:").withStyle(ChatFormatting.YELLOW))
            missing.forEach { admin.sendSystemMessage(Component.literal("    • $it").withStyle(ChatFormatting.GRAY)) }
        }
    }
}
