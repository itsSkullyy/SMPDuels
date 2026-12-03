package io.github.skullyy.smpduels.arena

import com.mojang.serialization.Codec
import com.mojang.serialization.codecs.RecordCodecBuilder
import java.util.BitSet
import java.util.stream.LongStream
import net.minecraft.server.level.ServerLevel
import net.minecraft.core.BlockPos

/**
 * The part of the arena the fight happens in, as a set of floor columns plus a floor and ceiling height.
 * Any shape works: it's whatever columns are marked. Duelists are kept inside the columns (at any height, so a
 * wind charge over the ceiling is fine); outsiders are only moved out if they are in the columns *below* the ceiling,
 * so people can watch from the stands and from above.
 *
 * The column grid uses the same x/z frame as the arena's build box, so a zone always lies inside the area that resets.
 */
class FightZone(
    /** "detect", "circle" (for the info screen). */
    val kind: String,
    val minX: Int,
    val minZ: Int,
    val sizeX: Int,
    val sizeZ: Int,
    val floorY: Int,
    val ceilingY: Int,
    private val columns: BitSet,
) {
    val columnCount get() = columns.cardinality()

    fun contains(x: Int, z: Int): Boolean {
        val dx = x - minX
        val dz = z - minZ
        if (dx < 0 || dz < 0 || dx >= sizeX || dz >= sizeZ) return false
        return columns[dz * sizeX + dx]
    }

    /** Below the ceiling inside the zone: where outsiders aren't allowed during a fight. Pits a few blocks deep count too. */
    fun containsBelowCeiling(x: Int, y: Int, z: Int): Boolean = y in (floorY - 4)..ceilingY && contains(x, z)

    fun withCeiling(y: Int) = FightZone(kind, minX, minZ, sizeX, sizeZ, floorY, y, columns)

    private var arenaColumns: BitSet? = null
    private var arenaMargin = -1

    /**
     * The arena itself: the zone's columns plus [margin] blocks around them (the walls). Only this part of the build
     * area is reset and protected; the stands beyond it are normal SMP land.
     */
    fun inArena(x: Int, z: Int, margin: Int): Boolean {
        val dx = x - minX
        val dz = z - minZ
        if (dx < 0 || dz < 0 || dx >= sizeX || dz >= sizeZ) return false
        if (arenaMargin != margin || arenaColumns == null) {
            val out = BitSet(sizeX * sizeZ)
            var i = columns.nextSetBit(0)
            while (i >= 0) {
                val cx = i % sizeX
                val cz = i / sizeX
                for (oz in maxOf(0, cz - margin)..minOf(sizeZ - 1, cz + margin)) {
                    for (ox in maxOf(0, cx - margin)..minOf(sizeX - 1, cx + margin)) out.set(oz * sizeX + ox)
                }
                i = columns.nextSetBit(i + 1)
            }
            arenaColumns = out
            arenaMargin = margin
        }
        return arenaColumns!![dz * sizeX + dx]
    }

    fun sameFrame(minX: Int, minZ: Int, sizeX: Int, sizeZ: Int) =
        this.minX == minX && this.minZ == minZ && this.sizeX == sizeX && this.sizeZ == sizeZ

    /** Edge columns (in the zone, next to one that isn't), for drawing the outline. */
    fun edgeColumns(): List<Pair<Int, Int>> {
        val out = ArrayList<Pair<Int, Int>>()
        for (dz in 0 until sizeZ) for (dx in 0 until sizeX) {
            val x = minX + dx
            val z = minZ + dz
            if (!contains(x, z)) continue
            if (!contains(x + 1, z) || !contains(x - 1, z) || !contains(x, z + 1) || !contains(x, z - 1)) out += x to z
        }
        return out
    }

    companion object {
        private val BITS: Codec<BitSet> = Codec.LONG_STREAM.xmap({ BitSet.valueOf(it.toArray()) }, { LongStream.of(*it.toLongArray()) })

        val CODEC: Codec<FightZone> = RecordCodecBuilder.create { i ->
            i.group(
                Codec.STRING.fieldOf("kind").forGetter { it.kind },
                Codec.INT.fieldOf("minX").forGetter { it.minX },
                Codec.INT.fieldOf("minZ").forGetter { it.minZ },
                Codec.INT.fieldOf("sizeX").forGetter { it.sizeX },
                Codec.INT.fieldOf("sizeZ").forGetter { it.sizeZ },
                Codec.INT.fieldOf("floorY").forGetter { it.floorY },
                Codec.INT.fieldOf("ceilingY").forGetter { it.ceilingY },
                BITS.fieldOf("columns").forGetter { it.columns },
            ).apply(i, ::FightZone)
        }

        /** A circle of [radius] around ([cx], [cz]), clipped to the build box. */
        fun circle(box: BlockBox, cx: Double, cz: Double, radius: Double, floorY: Int, ceilingY: Int): FightZone {
            val bits = BitSet(box.sizeX * box.sizeZ)
            val r2 = radius * radius
            for (dz in 0 until box.sizeZ) for (dx in 0 until box.sizeX) {
                val x = box.minX + dx + 0.5 - cx
                val z = box.minZ + dz + 0.5 - cz
                if (x * x + z * z <= r2) bits.set(dz * box.sizeX + dx)
            }
            return FightZone("circle", box.minX, box.minZ, box.sizeX, box.sizeZ, floorY, ceilingY, bits)
        }

        /**
         * Finds the fight area from the build itself: spreads through open space from the spawns, bounded by the
         * arena's walls, and picks the highest ceiling at which the space is still closed in. Returns the zone, or why not.
         */
        fun detect(level: ServerLevel, box: BlockBox, rawSeeds: List<BlockPos>, gates: Set<Long> = emptySet()): DetectResult {
            if (rawSeeds.isEmpty()) return DetectResult.Failed("Set spawn1 and spawn2 first; detection starts from them.")
            // A spawn standing on a slab or path block floors into that block; start one up instead.
            fun open(p: BlockPos) = p.asLong() in gates || open(level, p)
            val seeds = rawSeeds.map { if (!open(it) && open(it.above())) it.above() else it }
            for (s in seeds) {
                if (!box.contains(s)) return DetectResult.Failed("Spawn at ${s.x}, ${s.y}, ${s.z} is outside the build area (pos1/pos2).")
                if (!open(s)) return DetectResult.Failed("Spawn at ${s.x}, ${s.y}, ${s.z} is inside a block.")
            }
            val floorY = seeds.minOf { it.y }
            val bottom = maxOf(box.minY, floorY - 4)

            // Leaking is monotonic in the ceiling (more height = more room to get out), so binary search the highest closed one.
            var lo = seeds.maxOf { it.y } + 1   // at least 2 blocks of headroom at every spawn
            var hi = box.maxY
            if (lo > hi) return DetectResult.Failed("The build area (pos1/pos2) must reach at least 2 blocks above the spawns.")
            val first = fill(level, box, seeds, bottom, lo, gates)
            if (first is Fill.Leak) {
                return DetectResult.Failed("The arena isn't closed in: open space reaches the edge of the build area near " +
                    "${first.at.x}, ${first.at.y}, ${first.at.z}. Close the gap (doors count as open), widen pos1/pos2, or use a circle.")
            }
            var best = first as Fill.Closed
            var bestTop = lo
            // The ceiling is the top of the walls: the highest height at which the floor footprint hasn't grown. Above it the
            // fill spills over the wall (into the stands, or out), which adds a whole ring of columns at once. A little
            // growth is allowed for niches and arches in the walls.
            val baseCount = best.columns.cardinality()
            val limit = baseCount + maxOf(4, baseCount / 50)
            while (lo < hi) {
                val mid = (lo + hi + 1) / 2
                val f = fill(level, box, seeds, bottom, mid, gates)
                if (f is Fill.Closed && f.columns.cardinality() <= limit) { best = f; bestTop = mid; lo = mid } else hi = mid - 1
            }
            val unreached = seeds.filterNot { best.columns[(it.z - box.minZ) * box.sizeX + (it.x - box.minX)] }
            if (unreached.isNotEmpty()) {
                return DetectResult.Failed("The two spawns aren't in the same enclosed area. If they start in closed rooms, " +
                    "mark each room's door with /duel admin arena gate add so detection can see through it.")
            }
            val zone = FightZone("detect", box.minX, box.minZ, box.sizeX, box.sizeZ, floorY, bestTop, best.columns)
            return DetectResult.Found(zone, roofed = bestTop >= box.maxY)
        }

        private fun open(level: ServerLevel, pos: BlockPos) = level.getBlockState(pos).getCollisionShape(level, pos).isEmpty

        private sealed interface Fill {
            class Closed(val columns: BitSet) : Fill
            class Leak(val at: BlockPos) : Fill
        }

        /** 3D flood fill of open blocks (and gates) between [bottom] and [top]. Reaching the side of the build box is a leak. */
        private fun fill(level: ServerLevel, box: BlockBox, seeds: List<BlockPos>, bottom: Int, top: Int, gates: Set<Long>): Fill {
            val sy = top - bottom + 1
            val layer = box.sizeX * box.sizeZ
            val visited = BitSet(layer * sy)
            val columns = BitSet(layer)
            val queue = IntArrayQueue()
            fun index(x: Int, y: Int, z: Int) = (y - bottom) * layer + (z - box.minZ) * box.sizeX + (x - box.minX)
            val pos = BlockPos.MutableBlockPos()

            for (s in seeds) {
                val i = index(s.x, s.y, s.z)
                if (!visited[i]) { visited.set(i); queue.add(i) }
            }
            while (queue.isNotEmpty()) {
                val i = queue.poll()
                val y = i / layer + bottom
                val rem = i % layer
                val z = rem / box.sizeX + box.minZ
                val x = rem % box.sizeX + box.minX
                columns.set(rem)
                if (x == box.minX || x == box.maxX || z == box.minZ || z == box.maxZ) return Fill.Leak(BlockPos(x, y, z))
                for (d in 0 until 6) {
                    val nx = x + DX[d]; val ny = y + DY[d]; val nz = z + DZ[d]
                    if (ny < bottom || ny > top) continue
                    val ni = index(nx, ny, nz)
                    if (visited[ni]) continue
                    visited.set(ni)
                    pos.set(nx, ny, nz)
                    if (pos.asLong() in gates || open(level, pos)) queue.add(ni)
                }
            }
            return Fill.Closed(columns)
        }

        private val DX = intArrayOf(1, -1, 0, 0, 0, 0)
        private val DY = intArrayOf(0, 0, 1, -1, 0, 0)
        private val DZ = intArrayOf(0, 0, 0, 0, 1, -1)
    }

    sealed interface DetectResult {
        class Found(val zone: FightZone, val roofed: Boolean) : DetectResult
        class Failed(val reason: String) : DetectResult
    }
}

/** Inclusive integer box (the arena's build area). */
data class BlockBox(val minX: Int, val minY: Int, val minZ: Int, val maxX: Int, val maxY: Int, val maxZ: Int) {
    val sizeX get() = maxX - minX + 1
    val sizeZ get() = maxZ - minZ + 1
    fun contains(p: BlockPos) = p.x in minX..maxX && p.y in minY..maxY && p.z in minZ..maxZ

    companion object {
        fun of(a: BlockPos, b: BlockPos) = BlockBox(minOf(a.x, b.x), minOf(a.y, b.y), minOf(a.z, b.z), maxOf(a.x, b.x), maxOf(a.y, b.y),
            maxOf(a.z, b.z))
    }
}

/** Growable int ring buffer for the flood fill (avoids boxing millions of Integers). */
private class IntArrayQueue {
    private var data = IntArray(1024)
    private var head = 0
    private var tail = 0
    fun isNotEmpty() = head != tail
    fun add(v: Int) {
        data[tail] = v
        tail = (tail + 1) and (data.size - 1)
        if (tail == head) {
            val bigger = IntArray(data.size * 2)
            val n = data.size - head
            System.arraycopy(data, head, bigger, 0, n)
            System.arraycopy(data, 0, bigger, n, head)
            head = 0
            tail = data.size
            data = bigger
        }
    }
    fun poll(): Int {
        val v = data[head]
        head = (head + 1) and (data.size - 1)
        return v
    }
}
