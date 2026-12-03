package io.github.skullyy.smpduels.wild

import com.google.gson.GsonBuilder
import com.google.gson.JsonParser
import com.mojang.serialization.Codec
import com.mojang.serialization.JsonOps
import com.mojang.serialization.codecs.RecordCodecBuilder
import io.github.skullyy.smpduels.Duels
import io.github.skullyy.smpduels.model.Spot
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.UUID
import net.minecraft.resources.ResourceKey
import net.minecraft.core.UUIDUtil
import net.minecraft.world.level.Level

/**
 * A checked wild spot kept for reuse. After a duel the area is rolled back to exactly how it was, so the same spot
 * can host the next one (after resting [DuelConfig.wildSiteRestMinutes]). [baseline] is the highest chunk
 * "inhabited time" when it was last checked: if it grows a lot, players have been hanging around there since.
 */
class WildSiteRecord(
    val id: UUID,
    val world: ResourceKey<Level>,
    val cx: Int,
    val cz: Int,
    val half: Int,
    val minY: Int,
    val maxY: Int,
    var spawn1: Spot,
    var spawn2: Spot,
    var uses: Int = 0,
    var lastUsed: Long = 0,
    var baseline: Long = 0,
    /** Added by an admin with /duel admin wild addsite (not scouted). */
    val curated: Boolean = false,
) {
    fun toSite() = WildSite(id, world, cx, cz, half, minY, maxY, spawn1, spawn2)

    companion object {
        fun of(site: WildSite, baseline: Long, curated: Boolean = false) =
            WildSiteRecord(site.id, site.world, site.cx, site.cz, site.half, site.minY, site.maxY, site.spawn1, site.spawn2,
                baseline = baseline, curated = curated)

        val CODEC: Codec<WildSiteRecord> = RecordCodecBuilder.create { i ->
            i.group(
                UUIDUtil.STRING_CODEC.fieldOf("id").forGetter { it.id },
                Level.RESOURCE_KEY_CODEC.fieldOf("world").forGetter { it.world },
                Codec.INT.fieldOf("cx").forGetter { it.cx },
                Codec.INT.fieldOf("cz").forGetter { it.cz },
                Codec.INT.fieldOf("half").forGetter { it.half },
                Codec.INT.fieldOf("minY").forGetter { it.minY },
                Codec.INT.fieldOf("maxY").forGetter { it.maxY },
                Spot.CODEC.fieldOf("spawn1").forGetter { it.spawn1 },
                Spot.CODEC.fieldOf("spawn2").forGetter { it.spawn2 },
                Codec.INT.optionalFieldOf("uses", 0).forGetter { it.uses },
                Codec.LONG.optionalFieldOf("lastUsed", 0L).forGetter { it.lastUsed },
                Codec.LONG.optionalFieldOf("baseline", 0L).forGetter { it.baseline },
                Codec.BOOL.optionalFieldOf("curated", false).forGetter { it.curated },
            ).apply(i, ::WildSiteRecord)
        }
    }
}

/** The saved list of reusable wild spots: `<world>/smpduels/wild/sites.json` (written atomically). */
object WildPool {
    private val GSON = GsonBuilder().setPrettyPrinting().create()
    val sites = ArrayList<WildSiteRecord>()
    private var file: Path? = null

    fun load(path: Path) {
        file = path
        sites.clear()
        if (!Files.exists(path)) return
        try {
            val json = Files.newBufferedReader(path).use { JsonParser.parseReader(it) }
            CODEC_LIST.parse(JsonOps.INSTANCE, json)
                .resultOrPartial { Duels.LOGGER.error("Problem reading {}: {}", path, it) }
                .ifPresent { sites.addAll(it) }
        } catch (e: Exception) {
            Duels.LOGGER.error("Could not read the wild spot pool {}; starting empty", path, e)
        }
    }

    fun save() {
        val path = file ?: return
        try {
            Files.createDirectories(path.parent)
            val json = CODEC_LIST.encodeStart(JsonOps.INSTANCE, sites.toList()).getOrThrow()
            val tmp = path.resolveSibling(path.fileName.toString() + ".tmp")
            Files.newBufferedWriter(tmp).use { GSON.toJson(json, it) }
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (e: Exception) {
            Duels.LOGGER.error("Could not save the wild spot pool {}", path, e)
        }
    }

    fun count(half: Int) = sites.count { it.half == half }

    fun add(record: WildSiteRecord) {
        sites.removeIf { it.id == record.id }
        sites += record
        save()
    }

    fun remove(record: WildSiteRecord) {
        if (sites.remove(record)) save()
    }

    private val CODEC_LIST: Codec<List<WildSiteRecord>> = WildSiteRecord.CODEC.listOf()
}
