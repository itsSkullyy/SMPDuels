package io.github.skullyy.smpduels.arena

import io.github.skullyy.smpduels.Duels
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.UUID
import net.minecraft.block.Block
import net.minecraft.block.BlockState
import net.minecraft.block.entity.BlockEntity
import net.minecraft.entity.Entity
import net.minecraft.entity.ExperienceOrbEntity
import net.minecraft.entity.ItemEntity
import net.minecraft.entity.player.PlayerEntity
import net.minecraft.entity.projectile.ProjectileEntity
import net.minecraft.nbt.NbtCompound
import net.minecraft.nbt.NbtHelper
import net.minecraft.nbt.NbtIo
import net.minecraft.nbt.NbtList
import net.minecraft.nbt.NbtSizeTracker
import net.minecraft.nbt.NbtString
import net.minecraft.registry.Registries
import net.minecraft.registry.RegistryKey
import net.minecraft.registry.RegistryKeys
import net.minecraft.server.world.ServerWorld
import net.minecraft.util.Identifier
import net.minecraft.util.math.BlockPos
import net.minecraft.util.math.Box
import net.minecraft.util.math.ChunkPos
import net.minecraft.world.World

/**
 * A saved copy of every block (and block entity) in a box, used to put a duel area back the way it was.
 *
 * Restoring is a diff: each position is compared with the saved state and only changed blocks are written, so a
 * typical reset touches a few hundred blocks and finishes in a tick or two. The work is spread over ticks with a budget.
 */
class RegionSnapshot(
    val world: RegistryKey<World>,
    val min: BlockPos,
    val sizeX: Int,
    val sizeY: Int,
    val sizeZ: Int,
    private val palette: List<BlockState>,
    private val blocks: IntArray,
    /** Block entity data by block index. */
    private val blockEntities: Map<Int, NbtCompound>,
    /** Entities that were already there when the snapshot was taken (item frames, armor stands, ...). Cleanup leaves them alone. */
    val keepEntities: Set<UUID>,
) {
    val volume get() = blocks.size
    val max: BlockPos get() = min.add(sizeX - 1, sizeY - 1, sizeZ - 1)

    /** The region as an entity box (block corners, so it covers the full max block). */
    fun box(): Box = Box(min.x.toDouble(), min.y.toDouble(), min.z.toDouble(), (min.x + sizeX).toDouble(), (min.y + sizeY).toDouble(),
        (min.z + sizeZ).toDouble())

    fun contains(pos: BlockPos): Boolean =
        pos.x >= min.x && pos.x < min.x + sizeX && pos.y >= min.y && pos.y < min.y + sizeY && pos.z >= min.z && pos.z < min.z + sizeZ

    /** The saved block at [pos], or null outside the region. */
    fun stateAt(pos: BlockPos): BlockState? {
        if (!contains(pos)) return null
        val i = (pos.y - min.y) * sizeX * sizeZ + (pos.z - min.z) * sizeX + (pos.x - min.x)
        return palette[blocks[i]]
    }

    fun chunks(): List<ChunkPos> {
        val out = ArrayList<ChunkPos>()
        for (cx in (min.x shr 4)..((min.x + sizeX - 1) shr 4)) for (cz in (min.z shr 4)..((min.z + sizeZ - 1) shr 4)) out += ChunkPos(cx, cz)
        return out
    }

    /** The same blocks placed somewhere else (kit maps paste one template into many slots). */
    fun relocated(world: RegistryKey<World>, newMin: BlockPos): RegionSnapshot =
        RegionSnapshot(world, newMin, sizeX, sizeY, sizeZ, palette, blocks, blockEntities, emptySet())

    private fun posOf(index: Int, out: BlockPos.Mutable): BlockPos.Mutable {
        val x = index % sizeX
        val z = (index / sizeX) % sizeZ
        val y = index / (sizeX * sizeZ)
        return out.set(min.x + x, min.y + y, min.z + z)
    }

    /**
     * Puts the region back over several ticks. Bottom layer first, so falling blocks always have their support.
     * Only positions where [include] is true are touched (the arena itself, not the stands around it).
     */
    inner class Restore(private val level: ServerWorld, private val include: (BlockPos) -> Boolean = { true }) {
        private var cursor = 0
        var changed = 0
            private set
        val done get() = cursor >= volume
        val progress get() = if (volume == 0) 1f else cursor.toFloat() / volume

        /** Checks up to [maxChecks] positions and rewrites up to [maxSets] of them. Returns true when finished. */
        fun step(maxChecks: Int, maxSets: Int): Boolean {
            val pos = BlockPos.Mutable()
            var checks = 0
            var sets = 0
            while (cursor < volume && checks < maxChecks && sets < maxSets) {
                posOf(cursor, pos)
                val want = palette[blocks[cursor]]
                if (include(pos) && level.getBlockState(pos) != want) {
                    level.setBlockState(pos, want, FLAGS)
                    blockEntities[cursor]?.let { restoreBlockEntity(pos.toImmutable(), want, it) }
                    sets++
                    changed++
                }
                cursor++
                checks++
            }
            return done
        }

        private fun restoreBlockEntity(pos: BlockPos, state: BlockState, nbt: NbtCompound) {
            val be = BlockEntity.createFromNbt(pos, state, nbt.copy(), level.registryManager) ?: return
            level.addBlockEntity(be)
            level.updateListeners(pos, state, state, Block.NOTIFY_LISTENERS)
        }
    }

    fun writeNbt(): NbtCompound {
        val nbt = NbtCompound()
        nbt.putInt("version", 1)
        nbt.putString("dimension", world.value.toString())
        nbt.putIntArray("min", intArrayOf(min.x, min.y, min.z))
        nbt.putIntArray("size", intArrayOf(sizeX, sizeY, sizeZ))
        nbt.put("palette", NbtList().also { list -> palette.forEach { list.add(NbtHelper.fromBlockState(it)) } })
        nbt.putIntArray("blocks", blocks)
        nbt.put("blockEntities", NbtList().also { list ->
            blockEntities.forEach { (index, data) -> list.add(NbtCompound().also { it.putInt("index", index); it.put("data", data) }) }
        })
        nbt.put("keepEntities", NbtList().also { list -> keepEntities.forEach { list.add(NbtString.of(it.toString())) } })
        return nbt
    }

    fun save(path: Path) {
        Files.createDirectories(path.parent)
        // Write to a temp file first so a crash mid-write never leaves a half-written snapshot.
        val tmp = path.resolveSibling(path.fileName.toString() + ".tmp")
        NbtIo.writeCompressed(writeNbt(), tmp)
        Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    companion object {
        /** Notify clients, don't drop anything, don't spill containers being replaced, keep half-blocks (doors, beds) intact. */
        private const val FLAGS = Block.NOTIFY_LISTENERS or Block.FORCE_STATE or Block.SKIP_DROPS or Block.SKIP_BLOCK_ENTITY_REPLACED_CALLBACK

        /** Entities that are leftovers of a fight rather than part of the build. These are never kept. */
        fun isDebris(entity: Entity): Boolean = entity is ItemEntity || entity is ExperienceOrbEntity || entity is ProjectileEntity

        fun capture(level: ServerWorld, a: BlockPos, b: BlockPos): RegionSnapshot {
            val min = BlockPos(minOf(a.x, b.x), minOf(a.y, b.y), minOf(a.z, b.z))
            val sx = maxOf(a.x, b.x) - min.x + 1
            val sy = maxOf(a.y, b.y) - min.y + 1
            val sz = maxOf(a.z, b.z) - min.z + 1

            val palette = ArrayList<BlockState>()
            val index = HashMap<BlockState, Int>()
            val blocks = IntArray(sx * sy * sz)
            val bes = HashMap<Int, NbtCompound>()
            val pos = BlockPos.Mutable()
            var i = 0
            for (y in 0 until sy) for (z in 0 until sz) for (x in 0 until sx) {
                pos.set(min.x + x, min.y + y, min.z + z)
                val state = level.getBlockState(pos)
                blocks[i] = index.getOrPut(state) { palette += state; palette.size - 1 }
                if (state.hasBlockEntity()) {
                    level.getBlockEntity(pos)?.let { bes[i] = it.createNbtWithIdentifyingData(level.registryManager) }
                }
                i++
            }

            val snap = RegionSnapshot(level.registryKey, min, sx, sy, sz, palette, blocks, bes, emptySet())
            val keep = level.getOtherEntities(null, snap.box()) { it !is PlayerEntity && !isDebris(it) }.map { it.uuid }.toSet()
            return RegionSnapshot(level.registryKey, min, sx, sy, sz, palette, blocks, bes, keep)
        }

        fun load(path: Path): RegionSnapshot? {
            if (!Files.exists(path)) return null
            return try {
                val nbt = NbtIo.readCompressed(path, NbtSizeTracker.ofUnlimitedBytes())
                val dim = RegistryKey.of(RegistryKeys.WORLD, Identifier.of(nbt.getString("dimension", "minecraft:overworld")))
                val m = nbt.getIntArray("min").orElseThrow()
                val s = nbt.getIntArray("size").orElseThrow()
                val palette = nbt.getListOrEmpty("palette").map { NbtHelper.toBlockState(Registries.BLOCK, it as NbtCompound) }
                val blocks = nbt.getIntArray("blocks").orElseThrow()
                require(blocks.size == s[0] * s[1] * s[2]) { "block count doesn't match the region size" }
                require(blocks.all { it in palette.indices }) { "block refers to a missing palette entry" }
                val bes = HashMap<Int, NbtCompound>()
                nbt.getListOrEmpty("blockEntities").forEach { el ->
                    val c = el as NbtCompound
                    bes[c.getInt("index", -1)] = c.getCompoundOrEmpty("data")
                }
                val keep = nbt.getListOrEmpty("keepEntities").mapNotNull { runCatching { UUID.fromString(it.asString().orElse("")) }.getOrNull() }.toSet()
                RegionSnapshot(dim, BlockPos(m[0], m[1], m[2]), s[0], s[1], s[2], palette, blocks, bes, keep)
            } catch (e: Exception) {
                Duels.LOGGER.error("Could not read the arena snapshot at {}", path, e)
                null
            }
        }
    }
}
