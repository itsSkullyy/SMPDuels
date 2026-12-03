package io.github.skullyy.smpduels

import java.nio.file.Files
import java.nio.file.Path
import io.github.skullyy.smpduels.data.DuelSavedState
import net.fabricmc.loader.api.FabricLoader
import net.minecraft.server.MinecraftServer
import net.minecraft.world.level.storage.LevelResource

/**
 * The mod was called "untitled" before its first release. Servers that ran those builds have their files under the old
 * names; they're moved once, before anything reads them. Nothing is overwritten: if a new-name file already exists the
 * old one is left alone (and logged).
 */
object LegacyData {
    private const val OLD_ID = "untitled"
    const val OLD_KIT_TAG = "untitled_kit"
    const val OLD_HEAD_TAG = "untitled_golden_head"

    /** config/untitled-duels.json -> config/smpduels.json. Runs before the config is loaded. */
    fun moveConfig() {
        val dir = FabricLoader.getInstance().configDir
        move(dir.resolve("$OLD_ID-duels.json"), dir.resolve("${Duels.MOD_ID}.json"))
    }

    /** World files. Runs on SERVER_STARTING, before the worlds (and the kit map dimension) are loaded. */
    fun moveWorldData(server: MinecraftServer) {
        val world = server.getWorldPath(LevelResource.ROOT)
        // Kits, stashes, kit maps, wild sites and the arena snapshot.
        move(world.resolve("$OLD_ID-duels"), world.resolve(Duels.MOD_ID))
        // Stats, ratings, spoils, return points (saved data). Since 26.1 saved data lives at data/<namespace>/<name>.dat.
        val data = world.resolve("data")
        val savedData = DuelSavedState.ID.withSuffix(".dat").resolveAgainst(data)
        move(data.resolve("${Duels.MOD_ID}.dat"), savedData)
        move(data.resolve("${OLD_ID}_duels.dat"), savedData)
        // The kit map dimension's chunks (copies are rebuilt from the templates anyway; this just saves the first paste).
        move(world.resolve("dimensions").resolve(OLD_ID).resolve("duel_maps"), world.resolve("dimensions").resolve(Duels.MOD_ID).resolve("duel_maps"))
    }

    private fun move(from: Path, to: Path) {
        if (!Files.exists(from)) return
        if (Files.exists(to)) {
            Duels.LOGGER.warn("Found old data at {} but {} already exists; leaving the old one alone", from, to)
            return
        }
        try {
            Files.createDirectories(to.parent)
            Files.move(from, to)
            Duels.LOGGER.info("Moved {} to {} (the mod was renamed to SMP Duels)", from, to)
        } catch (e: Exception) {
            Duels.LOGGER.error("Could not move {} to {}; move it by hand while the server is stopped", from, to, e)
        }
    }
}
