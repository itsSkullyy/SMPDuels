package io.github.skullyy.smpduels.arena

import io.github.skullyy.smpduels.Duels
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.UUID
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.ExperienceOrb
import net.minecraft.world.entity.item.ItemEntity
import net.minecraft.world.entity.player.Player
import net.minecraft.world.entity.projectile.Projectile
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.NbtUtils
import net.minecraft.nbt.NbtIo
import net.minecraft.nbt.ListTag
import net.minecraft.nbt.NbtAccounter
import net.minecraft.nbt.StringTag
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.resources.ResourceKey
import net.minecraft.core.registries.Registries
import net.minecraft.server.level.ServerLevel
import net.minecraft.resources.Identifier
import net.minecraft.core.BlockPos
import net.minecraft.world.phys.AABB
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.Level

/**
 * A saved copy of every block (and block entity) in a box, used to put a duel area back the way it was.
 *
 * Restoring is a diff: each position is compared with the saved state and only changed blocks are written, so a
 * typical reset touches a few hundred blocks and finishes in a tick or two. The work is spread over ticks with a budget.
 */
class RegionSnapshot(
    val world: ResourceKey<Level>,
    val min: BlockPos,
    val sizeX: Int,
    val sizeY: Int,
    val sizeZ: Int,
    private val palette: List<BlockState>,
    private val blocks: IntArray,
    /** Block entity data by block index. */
    private val blockEntities: Map<Int, CompoundTag>,
    /** Entities that were already there when the snapshot was taken (item frames, armor stands, ...). Cleanup leaves them alone. */
    val keepEntities: Set<UUID>,
) {
    val volume get() = blocks.size
    val max: BlockPos get() = min.offset(sizeX - 1, sizeY - 1, sizeZ - 1)

    /** The region as an entity box (block corners, so it covers the full max block). */
    fun box(): AABB = AABB(min.x.toDouble(), min.y.toDouble(), min.z.toDouble(), (min.x + sizeX).toDouble(), (min.y + sizeY).toDouble(),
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
    fun relocated(world: ResourceKey<Level>, newMin: BlockPos): RegionSnapshot =
        RegionSnapshot(world, newMin, sizeX, sizeY, sizeZ, palette, blocks, blockEntities, emptySet())

    private fun posOf(index: Int, out: BlockPos.MutableBlockPos): BlockPos.MutableBlockPos {
        val x = index % sizeX
        val z = (index / sizeX) % sizeZ
        val y = index / (sizeX * sizeZ)
        return out.set(min.x + x, min.y + y, min.z + z)
    }

    /**
     * Puts the region back over several ticks. Bottom layer first, so falling blocks always have their support.
     * Only positions where [include] is true are touched (the arena itself, not the stands around it).
     */
    inner class Restore(private val level: ServerLevel, private val include: (BlockPos) -> Boolean = { true }) {
        private var cursor = 0
        var changed = 0
            private set
        val done get() = cursor >= volume
        val progress get() = if (volume == 0) 1f else cursor.toFloat() / volume

        /** Checks up to [maxChecks] positions and rewrites up to [maxSets] of them. Returns true when finished. */
        fun step(maxChecks: Int, maxSets: Int): Boolean {
            val pos = BlockPos.MutableBlockPos()
            var checks = 0
            var sets = 0
            while (cursor < volume && checks < maxChecks && sets < maxSets) {
                posOf(cursor, pos)
                val want = palette[blocks[cursor]]
                if (include(pos) && level.getBlockState(pos) != want) {
                    level.setBlock(pos, want, FLAGS)
                    blockEntities[cursor]?.let { restoreBlockEntity(pos.immutable(), want, it) }
                    sets++
                    changed++
                }
                cursor++
                checks++
            }
            return done
        }

        private fun restoreBlockEntity(pos: BlockPos, state: BlockState, nbt: CompoundTag) {
            val be = BlockEntity.loadStatic(pos, state, nbt.copy(), level.registryAccess()) ?: return
            level.setBlockEntity(be)
            level.sendBlockUpdated(pos, state, state, Block.UPDATE_CLIENTS)
        }
    }

    fun writeNbt(): CompoundTag {
        val nbt = CompoundTag()
        nbt.putInt("version", 1)
        nbt.putString("dimension", world.identifier().toString())
        nbt.putIntArray("min", intArrayOf(min.x, min.y, min.z))
        nbt.putIntArray("size", intArrayOf(sizeX, sizeY, sizeZ))
        nbt.put("palette", ListTag().also { list -> palette.forEach { list.add(NbtUtils.writeBlockState(it)) } })
        nbt.putIntArray("blocks", blocks)
        nbt.put("blockEntities", ListTag().also { list ->
            blockEntities.forEach { (index, data) -> list.add(CompoundTag().also { it.putInt("index", index); it.put("data", data) }) }
        })
        nbt.put("keepEntities", ListTag().also { list -> keepEntities.forEach { list.add(StringTag.valueOf(it.toString())) } })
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
        private const val FLAGS = Block.UPDATE_CLIENTS or Block.UPDATE_KNOWN_SHAPE or Block.UPDATE_SUPPRESS_DROPS or Block.UPDATE_SKIP_BLOCK_ENTITY_SIDEEFFECTS

        /** Entities that are leftovers of a fight rather than part of the build. These are never kept. */
        fun isDebris(entity: Entity): Boolean = entity is ItemEntity || entity is ExperienceOrb || entity is Projectile

        fun capture(level: ServerLevel, a: BlockPos, b: BlockPos): RegionSnapshot {
            val min = BlockPos(minOf(a.x, b.x), minOf(a.y, b.y), minOf(a.z, b.z))
            val sx = maxOf(a.x, b.x) - min.x + 1
            val sy = maxOf(a.y, b.y) - min.y + 1
            val sz = maxOf(a.z, b.z) - min.z + 1

            val palette = ArrayList<BlockState>()
            val index = HashMap<BlockState, Int>()
            val blocks = IntArray(sx * sy * sz)
            val bes = HashMap<Int, CompoundTag>()
            val pos = BlockPos.MutableBlockPos()
            var i = 0
            for (y in 0 until sy) for (z in 0 until sz) for (x in 0 until sx) {
                pos.set(min.x + x, min.y + y, min.z + z)
                val state = level.getBlockState(pos)
                blocks[i] = index.getOrPut(state) { palette += state; palette.size - 1 }
                if (state.hasBlockEntity()) {
                    level.getBlockEntity(pos)?.let { bes[i] = it.saveWithFullMetadata(level.registryAccess()) }
                }
                i++
            }

            val snap = RegionSnapshot(level.dimension(), min, sx, sy, sz, palette, blocks, bes, emptySet())
            val keep = level.getEntities(null, snap.box()) { it !is Player && !isDebris(it) }.map { it.uuid }.toSet()
            return RegionSnapshot(level.dimension(), min, sx, sy, sz, palette, blocks, bes, keep)
        }

        fun load(path: Path): RegionSnapshot? {
            if (!Files.exists(path)) return null
            return try {
                val nbt = NbtIo.readCompressed(path, NbtAccounter.unlimitedHeap())
                val dim = ResourceKey.create(Registries.DIMENSION, Identifier.parse(nbt.getStringOr("dimension", "minecraft:overworld")))
                val m = nbt.getIntArray("min").orElseThrow()
                val s = nbt.getIntArray("size").orElseThrow()
                val palette = nbt.getListOrEmpty("palette").map { NbtUtils.readBlockState(BuiltInRegistries.BLOCK, it as CompoundTag) }
                val blocks = nbt.getIntArray("blocks").orElseThrow()
                require(blocks.size == s[0] * s[1] * s[2]) { "block count doesn't match the region size" }
                require(blocks.all { it in palette.indices }) { "block refers to a missing palette entry" }
                val bes = HashMap<Int, CompoundTag>()
                nbt.getListOrEmpty("blockEntities").forEach { el ->
                    val c = el as CompoundTag
                    bes[c.getIntOr("index", -1)] = c.getCompoundOrEmpty("data")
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
