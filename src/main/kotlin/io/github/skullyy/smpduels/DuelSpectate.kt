package io.github.skullyy.smpduels

import eu.pb4.sgui.api.elements.GuiElementBuilder
import eu.pb4.sgui.api.gui.SimpleGui
import io.github.skullyy.smpduels.arena.ArenaManager
import io.github.skullyy.smpduels.data.DuelSavedState
import io.github.skullyy.smpduels.data.SpectatorReturn
import io.github.skullyy.smpduels.kit.KitMaps
import io.github.skullyy.smpduels.model.Duel
import io.github.skullyy.smpduels.model.DuelLocation
import io.github.skullyy.smpduels.model.DuelPhase
import io.github.skullyy.smpduels.model.Spot
import io.github.skullyy.smpduels.wild.WildManager
import java.util.UUID
import kotlin.math.atan2
import kotlin.math.sqrt
import net.minecraft.entity.effect.StatusEffects
import net.minecraft.item.Items
import net.minecraft.screen.ScreenHandlerType
import net.minecraft.server.MinecraftServer
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.server.world.ServerWorld
import net.minecraft.text.Text
import net.minecraft.util.Formatting
import net.minecraft.util.math.Box
import net.minecraft.util.math.MathHelper
import net.minecraft.util.math.Vec3d
import net.minecraft.world.GameMode

/**
 * `/duel spectate`: watch a duel in spectator mode.
 *
 * The player's spot and game mode are saved (on disk) before they're moved, and they're put back exactly there when
 * they `/duel leave`, when the duel ends, or on their next login after a disconnect or crash. Spectators are kept in
 * the fight area plus [DuelConfig.spectatorMargin] blocks, can't use the spectator-menu teleport, and can only use the
 * duel command whitelist, so spectating can't be used to scout bases or as a free teleport.
 */
object DuelSpectate {
    private lateinit var server: MinecraftServer
    private val config get() = Duels.config
    private val now get() = server.ticks
    private fun state() = DuelSavedState.get(server)

    /** Spectator → the duel they're watching. Only online players; the saved record covers everyone else. */
    private val watching = HashMap<UUID, Duel>()
    private val lastInside = HashMap<UUID, Vec3d>()
    private val noticeAt = HashMap<UUID, Int>()

    fun init(server: MinecraftServer) {
        this.server = server
        watching.clear(); lastInside.clear(); noticeAt.clear()
    }

    fun isSpectating(uuid: UUID): Boolean = watching.containsKey(uuid)
    fun spectatorsOf(duel: Duel): List<ServerPlayerEntity> =
        watching.entries.filter { it.value === duel }.mapNotNull { DuelManager.player(it.key) }

    /** The game mode a spectator will go back to, or null if they aren't spectating. Used for duel eligibility. */
    fun originalMode(uuid: UUID): GameMode? = if (this::server.isInitialized) state().spectators[uuid]?.gameMode else null

    private fun watchable(): List<Duel> =
        DuelManager.activeDuels().filter { it.settings.allowSpectators && it.phase != DuelPhase.ENDING }

    // Commands

    /** `/duel spectate`: a menu of the duels that can be watched (or straight in if there's only one). */
    fun openList(player: ServerPlayerEntity) {
        if (!config.spectatorsEnabled) return player.sendMessage(DuelText.error("Spectating is disabled on this server."))
        val duels = watchable()
        if (duels.isEmpty()) return player.sendMessage(DuelText.info("No duels to watch right now."))
        if (duels.size == 1) return spectate(player, duels[0])

        val gui = SimpleGui(ScreenHandlerType.GENERIC_9X3, player, false)
        gui.title = Text.literal("Watch a duel")
        for (i in 0 until gui.size) gui.setSlot(i, GuiElementBuilder(Items.GRAY_STAINED_GLASS_PANE).hideTooltip())
        duels.take(gui.size).forEachIndexed { i, duel ->
            val pa = DuelManager.player(duel.a.uuid)
            val item = GuiElementBuilder(Items.PLAYER_HEAD)
                .setName(Text.literal(duel.title()).formatted(Formatting.GOLD, Formatting.BOLD))
                .addLoreLine(Text.literal(duel.settings.summary()).formatted(Formatting.GRAY))
                .addLoreLine(Text.literal(status(duel)).formatted(Formatting.YELLOW))
                .addLoreLine(Text.literal(if (duel.isTeam) "Still standing: ${duel.alive(0).size} vs ${duel.alive(1).size}"
                    else "${duel.a.name} ❤ ${DuelText.hearts(pa?.health ?: 0f)}   ${duel.b.name} ❤ ${DuelText.hearts(DuelManager.player(duel.b.uuid)?.health ?: 0f)}").formatted(Formatting.RED))
                .addLoreLine(Text.literal("👁 ${spectatorsOf(duel).size} watching").formatted(Formatting.DARK_GRAY))
                .addLoreLine(Text.empty())
                .addLoreLine(Text.literal("Click to watch").formatted(Formatting.GREEN))
                .setCallback { _, _, _ ->
                    gui.close()
                    spectate(player, duel)
                }
            pa?.let { item.setProfile(it.gameProfile) }
            gui.setSlot(i, item)
        }
        gui.open()
    }

    /** `/duel spectate <player>`: watch the duel [target] is fighting in (or watching). */
    fun spectatePlayer(player: ServerPlayerEntity, target: ServerPlayerEntity) {
        val duel = DuelManager.duelOf(target.uuid) ?: watching[target.uuid]
            ?: return player.sendMessage(DuelText.error("${target.name.string} isn't in a duel."))
        spectate(player, duel)
    }

    private fun status(duel: Duel): String = when (duel.phase) {
        DuelPhase.COUNTDOWN -> "Starting..."
        DuelPhase.FIGHTING -> "Fighting for ${DuelText.formatTime(now - duel.fightStartTick)}"
        DuelPhase.ENDING -> "Just ended"
    }

    private fun spectateError(player: ServerPlayerEntity, duel: Duel): String? = when {
        !config.spectatorsEnabled -> "Spectating is disabled on this server."
        duel.has(player.uuid) -> "You're in that duel!"
        DuelManager.duelOf(player.uuid) != null -> "You're in a duel."
        DuelManager.inLobby(player.uuid) -> "You're setting up a duel."
        duel !in DuelManager.activeDuels() || duel.phase == DuelPhase.ENDING -> "That duel has ended."
        !duel.settings.allowSpectators -> "That duel is private."
        watching[player.uuid] === duel -> "You're already watching that duel."
        isSpectating(player.uuid) -> null // switching duels: already safely saved
        player.isDead || player.isSleeping -> "You can't spectate right now."
        DuelManager.combatSecondsLeft(player.uuid) > 0 -> "You can't spectate while in combat (${DuelManager.combatSecondsLeft(player.uuid)}s)."
        player.fallDistance > 3.0 -> "You can't spectate while falling."
        // Spectators can't be hurt, so spectating mustn't be a way to wait out danger.
        player.isOnFire || player.isInLava -> "You can't spectate while burning."
        player.hasStatusEffect(StatusEffects.POISON) || player.hasStatusEffect(StatusEffects.WITHER) -> "You can't spectate while poisoned or withering."
        player.air < player.maxAir -> "You can't spectate while out of breath."
        player.health < config.spectateMinHearts * 2f -> "You need at least ${config.spectateMinHearts} hearts to spectate."
        player.gameMode == GameMode.SPECTATOR -> "You're already in spectator mode."
        else -> null
    }

    fun spectate(player: ServerPlayerEntity, duel: Duel) {
        spectateError(player, duel)?.let { return player.sendMessage(DuelText.error(it)) }
        val (world, _) = area(duel) ?: return player.sendMessage(DuelText.error("That duel can't be watched right now."))

        val previous = watching[player.uuid]
        if (previous != null) {
            DuelManager.hudOf(previous)?.removeSpectator(player)
        } else {
            // Save where they are BEFORE moving them, so a crash at any point still sends them home.
            state().setSpectator(player.uuid, SpectatorReturn(Spot.of(player), player.gameMode ?: GameMode.SURVIVAL))
            player.closeHandledScreen()
            if (player.hasVehicle()) player.stopRiding()
            player.changeGameMode(GameMode.SPECTATOR)
        }
        watching[player.uuid] = duel
        lastInside.remove(player.uuid)
        player.setCameraEntity(player)

        val view = viewpoint(duel, world)
        player.teleport(world, view.pos.x, view.pos.y, view.pos.z, emptySet(), view.yaw, view.pitch, false)
        DuelManager.hudOf(duel)?.addSpectator(player)
        WildManager.siteOf(duel)?.let { WildManager.sendBorder(player, it) }

        player.sendMessage(
            DuelText.prefixed(Text.literal("👁 Watching ${duel.title()}. ").formatted(Formatting.AQUA))
                .append(DuelText.button("Leave", Formatting.GRAY, "/duel leave", "Go back to where you were"))
        )
        player.sendMessage(Text.literal("   Left-click a duelist to see through their eyes, sneak to stop.").formatted(Formatting.DARK_GRAY))
        val note = DuelText.prefixed(Text.literal("👁 ${player.name.string} is watching.").formatted(Formatting.DARK_GRAY))
        duel.participants.forEach { DuelManager.player(it.uuid)?.sendMessage(note) }
    }

    /** `/duel leave`. */
    fun leave(player: ServerPlayerEntity) {
        if (!isSpectating(player.uuid) && !state().spectators.containsKey(player.uuid)) {
            return player.sendMessage(DuelText.error("You're not spectating a duel."))
        }
        stop(player)
        player.sendMessage(DuelText.info("Stopped spectating. You're back where you were."))
    }

    /** Puts a spectator back where they were, in their old game mode. Safe to call for anyone. */
    fun stop(player: ServerPlayerEntity) {
        val duel = watching.remove(player.uuid)
        lastInside.remove(player.uuid)
        if (duel != null) DuelManager.hudOf(duel)?.removeSpectator(player)
        val record = state().spectators[player.uuid] ?: return
        player.setCameraEntity(player)
        player.changeGameMode(record.gameMode)
        DuelManager.teleportHome(player, record.spot)
        if (duel != null && duel.settings.location == DuelLocation.WILD) WildManager.sendRealBorder(player)
        state().clearSpectator(player.uuid)
    }

    // Lifecycle

    /** The duel is over and its players are about to be sent home: send its spectators home first. */
    fun onDuelFinished(duel: Duel) {
        for (uuid in watching.filterValues { it === duel }.keys.toList()) {
            val player = DuelManager.player(uuid)
            if (player == null) { watching.remove(uuid); continue }
            stop(player)
        }
    }

    fun onJoin(player: ServerPlayerEntity) {
        if (!state().spectators.containsKey(player.uuid)) return
        stop(player)
        player.sendMessage(DuelText.info("You were spectating a duel when you left. You've been put back where you were."))
    }

    /** They keep their saved record and are put back on their next login. */
    fun onDisconnect(player: ServerPlayerEntity) {
        val duel = watching.remove(player.uuid) ?: return
        lastInside.remove(player.uuid)
        DuelManager.hudOf(duel)?.removeSpectator(player)
    }

    fun stopAll() {
        if (!this::server.isInitialized) return
        for (uuid in watching.keys.toList()) DuelManager.player(uuid)?.let(::stop)
        watching.clear()
    }

    /** Called from [DuelManager.beginLobby] and the like: a spectator who starts a duel is sent home first. */
    fun stopIfSpectating(uuid: UUID) {
        if (!this::server.isInitialized || !state().spectators.containsKey(uuid)) return
        DuelManager.player(uuid)?.let {
            stop(it)
            it.sendMessage(DuelText.info("Stopped spectating: your duel is starting."))
        }
    }

    /** Keeps every spectator inside their duel's area and in spectator mode. */
    fun tick() {
        if (watching.isEmpty()) return
        for ((uuid, duel) in watching.toList()) {
            val player = DuelManager.player(uuid) ?: continue
            if (!player.isSpectator) {
                // Someone changed their game mode (an admin, another mod): stop cleanly rather than leave them stranded.
                stop(player)
                player.sendMessage(DuelText.info("Stopped spectating."))
                continue
            }
            val (world, box) = area(duel) ?: continue
            val pos = player.entityPos
            if (player.entityWorld === world && box.contains(pos)) {
                lastInside[uuid] = pos
                continue
            }
            player.setCameraEntity(player)
            val back = lastInside[uuid]
            if (back != null) {
                player.teleport(world, back.x, back.y, back.z, emptySet(), player.yaw, player.pitch, false)
            } else {
                val view = viewpoint(duel, world)
                player.teleport(world, view.pos.x, view.pos.y, view.pos.z, emptySet(), view.yaw, view.pitch, false)
            }
            notice(player)
        }
    }

    private fun notice(player: ServerPlayerEntity) {
        val last = noticeAt[player.uuid]
        if (last != null && now - last < 40) return
        noticeAt[player.uuid] = now
        player.sendMessage(DuelText.error("You can't leave the duel while spectating. /duel leave to go back."), true)
    }

    // Geometry

    /** Where spectators of [duel] may be: the fight area plus a margin. */
    private fun area(duel: Duel): Pair<ServerWorld, Box>? {
        val margin = config.spectatorMargin.coerceIn(0, 64).toDouble()
        val (world, box) = when (duel.settings.location) {
            DuelLocation.ARENA -> ArenaManager.fightArea()
            DuelLocation.WILD -> WildManager.fightArea(duel)
            DuelLocation.KIT -> KitMaps.fightArea(duel)
        } ?: return null
        return world to Box(box.minX - margin, box.minY - 2, box.minZ - margin, box.maxX + margin, box.maxY + 16, box.maxZ + margin)
    }

    /** A spot beside the two duelists, a little above them, looking at the middle of the fight. */
    private fun viewpoint(duel: Duel, world: ServerWorld): Spot {
        // The middle of each team (players still standing, or everyone), so team duels are framed too.
        fun centre(t: Int): Vec3d {
            val team = duel.alive(t).ifEmpty { duel.team(t) }
            val spots = team.map { part -> DuelManager.player(part.uuid)?.takeIf { it.entityWorld === world }?.entityPos ?: part.spawn.pos }
            return Vec3d(spots.sumOf { it.x } / spots.size, spots.sumOf { it.y } / spots.size, spots.sumOf { it.z } / spots.size)
        }
        val a = centre(0)
        val b = centre(1)
        val mid = Vec3d((a.x + b.x) / 2, (a.y + b.y) / 2 + 1, (a.z + b.z) / 2)
        val dx = b.x - a.x
        val dz = b.z - a.z
        val len = sqrt(dx * dx + dz * dz)
        val (px, pz) = if (len < 0.5) 1.0 to 0.0 else -dz / len to dx / len
        val box = area(duel)?.second
        var pos = Vec3d(mid.x + px * 9, mid.y + 5, mid.z + pz * 9)
        if (box != null) {
            pos = Vec3d(
                MathHelper.clamp(pos.x, box.minX + 1, box.maxX - 1),
                MathHelper.clamp(pos.y, box.minY + 1, box.maxY - 1),
                MathHelper.clamp(pos.z, box.minZ + 1, box.maxZ - 1),
            )
        }
        val lx = mid.x - pos.x
        val ly = mid.y - pos.y
        val lz = mid.z - pos.z
        val yaw = (Math.toDegrees(atan2(lz, lx)) - 90.0).toFloat()
        val pitch = (-Math.toDegrees(atan2(ly, sqrt(lx * lx + lz * lz)))).toFloat()
        return Spot(world.registryKey, pos, yaw, pitch)
    }
}
