package io.github.skullyy.smpduels

import io.github.skullyy.smpduels.arena.ArenaManager
import io.github.skullyy.smpduels.data.DuelSavedState
import io.github.skullyy.smpduels.kit.KitManager
import io.github.skullyy.smpduels.kit.KitMaps
import io.github.skullyy.smpduels.kit.KitQueue
import io.github.skullyy.smpduels.model.Duel
import io.github.skullyy.smpduels.model.DuelLocation
import io.github.skullyy.smpduels.model.DuelPhase
import io.github.skullyy.smpduels.model.DuelRequest
import io.github.skullyy.smpduels.model.DuelSettings
import io.github.skullyy.smpduels.model.EndReason
import io.github.skullyy.smpduels.model.Matchup
import io.github.skullyy.smpduels.model.Participant
import io.github.skullyy.smpduels.model.Spot
import io.github.skullyy.smpduels.model.Stakes
import io.github.skullyy.smpduels.model.WinCondition
import io.github.skullyy.smpduels.wild.WildManager
import io.github.skullyy.smpduels.wild.WildSearch
import java.util.UUID
import net.minecraft.component.DataComponentTypes
import net.minecraft.entity.attribute.EntityAttributeModifier
import net.minecraft.entity.attribute.EntityAttributes
import net.minecraft.entity.damage.DamageSource
import net.minecraft.item.ItemStack
import net.minecraft.item.Items
import net.minecraft.registry.Registries
import net.minecraft.server.MinecraftServer
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.sound.SoundEvents
import net.minecraft.text.ClickEvent
import net.minecraft.text.HoverEvent
import net.minecraft.text.Text
import net.minecraft.util.Formatting
import net.minecraft.util.Identifier
import net.minecraft.util.math.BlockPos
import net.minecraft.util.math.Vec3d
import net.minecraft.world.GameMode

/**
 * Owns every request and running duel. All methods run on the server thread.
 *
 * Lifecycle: request → accept → COUNTDOWN (frozen, no damage) → FIGHTING → ENDING (results shown,
 * no damage) → players returned to where they stood before the duel.
 */
object DuelManager {
    private val FREEZE_ID: Identifier = Identifier.of(Duels.MOD_ID, "duel_freeze")

    internal lateinit var server: MinecraftServer
    internal val config get() = Duels.config

    internal val requests = ArrayList<DuelRequest>()
    internal val cooldownUntil = HashMap<Pair<UUID, UUID>, Int>()
    private val duels = ArrayList<Duel>()
    internal val duelByPlayer = HashMap<UUID, Duel>()
    private val combatTaggedAt = HashMap<UUID, Int>()
    private val immuneUntil = HashMap<UUID, Int>()
    private val forfeitPromptAt = HashMap<UUID, Int>()
    internal val huds = HashMap<Duel, DuelHud>()
    internal val lobbies = ArrayList<DuelLobby>()
    internal val lobbyByPlayer = HashMap<UUID, DuelLobby>()
    /** Post-match inventory snapshots, keyed by the snapshot owner. */
    internal val snapshots = HashMap<UUID, InventorySnapshot>()

    /** Players who must wait before another wild duel (one was called off before the fight). */
    internal val wildCooldownUntil = HashMap<UUID, Int>()
    internal val lockNoticeAt = HashMap<UUID, Int>()

    enum class InventoryLock { PENDING_REQUEST, WAGER, READY_UP }
    /** Set by /duel admin uninstall-check: no new duels until /duel admin resume. */
    var paused = false
        private set

    internal val now get() = server.ticks
    internal fun state() = DuelSavedState.get(server)

    fun init(server: MinecraftServer) {
        this.server = server
        DuelRanked.checkSeason(server)
        requests.clear(); cooldownUntil.clear(); duels.clear(); duelByPlayer.clear()
        combatTaggedAt.clear(); immuneUntil.clear(); forfeitPromptAt.clear(); huds.clear(); snapshots.clear()
        lobbies.clear(); lobbyByPlayer.clear(); wildCooldownUntil.clear()
        paused = false
        DuelSpectate.init(server)
        DuelBoards.init(server)
        DuelTeams.init(server)
        DuelDraft.init(server)
        DuelQuick.init(server)
        KitManager.init(server)
        KitMaps.init(server)
        KitQueue.init(server)
        // Wagers still in escrow belong to duels a crash interrupted: give them back.
        DuelStakes.refundAllEscrow(server)
        DuelQueue.init(server)
        ArenaManager.init(server)
        WildManager.init(server)
    }

    // Queries

    fun duelOf(uuid: UUID): Duel? = duelByPlayer[uuid]
    fun isImmune(uuid: UUID): Boolean = (immuneUntil[uuid] ?: return false) > now
    /** A lobby (wager table / Ready Up) reserves the arena so it is still free when the fight starts. */
    fun isArenaBusy(): Boolean = arenaDuel() != null || arenaLobbyActive() || ArenaManager.isResetting()
    fun arenaDuel(): Duel? = duels.firstOrNull { it.settings.location == DuelLocation.ARENA }
    fun arenaLobbyActive(): Boolean = lobbies.any { it.settings.location == DuelLocation.ARENA }
    fun player(uuid: UUID): ServerPlayerEntity? = server.playerManager.getPlayer(uuid)
    fun activeDuels(): List<Duel> = duels
    fun hudOf(duel: Duel): DuelHud? = huds[duel]
    fun inLobby(uuid: UUID): Boolean = lobbyByPlayer.containsKey(uuid)
    fun hardcoreAvailable(): Boolean = this::server.isInitialized && DuelHardcore.available(server)

    fun tagCombat(uuid: UUID) {
        if (duelByPlayer.containsKey(uuid)) return
        combatTaggedAt[uuid] = now
    }

    fun combatSecondsLeft(uuid: UUID): Int {
        val at = combatTaggedAt[uuid] ?: return 0
        val left = at + config.combatTagSeconds * 20 - now
        return if (left > 0) (left + 19) / 20 else 0
    }

    /** Why [player] can't duel right now ("in combat for 5 more seconds"), or null if they can. */
    fun ineligibleReasonIgnoringReservation(player: ServerPlayerEntity): String? = ineligibleReason(player, false, ignoreReservation = true)

    fun ineligibleReason(player: ServerPlayerEntity, ignoreQueue: Boolean, ignoreReservation: Boolean = false): String? = when {
        player.isDead || player.isRemoved -> "not alive"
        duelByPlayer.containsKey(player.uuid) -> "already in a duel"
        lobbyByPlayer.containsKey(player.uuid) -> "setting up another duel"
        !ignoreQueue && DuelQueue.isQueued(player.uuid) -> "waiting in the duel queue"
        !ignoreQueue && DuelQuick.isQueued(player.uuid) -> "waiting in the quick duel queue"
        !ignoreQueue && KitQueue.isQueued(player.uuid) -> "waiting in a kit queue"
        KitManager.hasStash(player.uuid) && !duelByPlayer.containsKey(player.uuid) -> "your items from a kit match haven't been given back yet (ask an admin)"
        !ignoreReservation && DuelTeams.isReserved(player.uuid) -> "waiting for a team duel to start"
        // A spectator counts as the game mode they'll go back to (they're sent home before their duel starts).
        (DuelSpectate.originalMode(player.uuid) ?: player.gameMode) != GameMode.SURVIVAL -> "not in Survival mode"
        player.isSleeping -> "sleeping"
        player.hasVehicle() -> "riding something"
        combatSecondsLeft(player.uuid) > 0 -> "in combat for ${combatSecondsLeft(player.uuid)} more seconds"
        else -> null
    }

    /** Returns why [player] can't duel right now, or null if they can. */
    internal fun eligibilityError(player: ServerPlayerEntity, self: Boolean): String? {
        val why = ineligibleReason(player, false) ?: return null
        return "${if (self) "You" else player.name.string} can't duel right now: $why."
    }

    /** For the queue: why a queued player can't take their turn right now ("Steve is in combat for 5 more seconds"). */
    fun queueTurnProblem(player: ServerPlayerEntity): String? =
        ineligibleReason(player, true)?.let { "${player.name.string} is $it" }

    // Duel lifecycle

    /**
     * Where each team member starts: the team's spawn, with teammates spread sideways (1.2 blocks apart) as long as
     * there's room; otherwise everyone on the spawn itself.
     */
    private fun teamSpawns(base: Spot, count: Int): List<Spot> {
        if (count <= 1) return listOf(base)
        val world = server.getWorld(base.world) ?: return List(count) { base }
        val yaw = Math.toRadians(base.yaw.toDouble())
        val rx = Math.cos(yaw); val rz = Math.sin(yaw)
        val offsets = listOf(0.0, -1.2, 1.2, -2.4, 2.4)
        return (0 until count).map { i ->
            val o = offsets.getOrElse(i) { 0.0 }
            val pos = base.pos.add(rx * o, 0.0, rz * o)
            val feet = BlockPos.ofFloored(pos)
            val free = world.getBlockState(feet).getCollisionShape(world, feet).isEmpty &&
                world.getBlockState(feet.up()).getCollisionShape(world, feet.up()).isEmpty
            if (free) base.copy(pos = pos) else base
        }
    }

    internal fun startDuel(matchup: Matchup, players: List<ServerPlayerEntity>, search: WildSearch?, wagerPairs: List<Pair<UUID, UUID>>,
                          kitSlot: KitMaps.Slot? = null) {
        val settings = matchup.settings
        val arena = state().arena
        val site = search?.site
        val bases = if (kitSlot != null) listOf(kitSlot.spawn(1), kitSlot.spawn(2))
            else listOf(site?.spawn1 ?: arena.spawn1!!, site?.spawn2 ?: arena.spawn2!!)
        val spawns = HashMap<UUID, Spot>()
        for (t in 0..1) {
            val team = matchup.team(t)
            teamSpawns(bases[t], team.size).forEachIndexed { i, spot -> spawns[team[i].uuid] = spot }
        }
        val byId = players.associateBy { it.uuid }
        val duel = Duel(
            matchup.members.map { m ->
                val p = byId[m.uuid]!!
                Participant(m.uuid, p.name.string, Spot.of(p), spawns[m.uuid]!!, p.ip, m.team)
            },
            settings,
            now,
        )
        duel.wagerPairs = wagerPairs

        // Kit duels: everyone's own items go to disk first, then they get the kit. If anyone's can't be saved, nobody fights.
        val kit = settings.kit
        if (kit != null) {
            val equipped = ArrayList<ServerPlayerEntity>()
            for (p in players) {
                if (KitManager.equip(p, kit)) { equipped += p; continue }
                equipped.forEach { KitManager.restore(it) }
                players.forEach { it.sendMessage(DuelText.error("Duel cancelled: ${p.name.string}'s items couldn't be saved safely, so nobody was given the kit.")) }
                refundWagers(matchup.uuids)
                KitMaps.unholdForLobby(kitSlot)
                KitMaps.release(kitSlot)
                return
            }
        }

        // Own-inventory duels: anything banned goes to /duel spoils for the fight (it never cancels the duel).
        if (kit == null) for (p in players) {
            val moved = DuelBans.confiscate(server, p, settings)
            if (moved.isNotEmpty()) p.sendMessage(DuelText.info("Banned in this duel, so it's in your /duel spoils for now: ${moved.joinToString(", ")}"))
        }

        // Persist return points BEFORE moving anyone, so a crash at any point after this still sends them home.
        duel.participants.forEach { state().setReturn(it.uuid, it.returnPoint) }
        // Save the area BEFORE anyone arrives, so the rollback restores it exactly.
        if (settings.location == DuelLocation.ARENA) ArenaManager.onDuelStart(duel)
        if (search != null) WildManager.onDuelStart(duel, search)
        if (kitSlot != null) {
            KitMaps.unholdForLobby(kitSlot)
            KitMaps.onDuelStart(duel, kitSlot)
        }

        duels += duel
        duel.participants.forEach { duelByPlayer[it.uuid] = duel }
        for (p in players) dropRequestsInvolving(p.uuid, "${p.name.string} started another duel")

        for (part in duel.participants) {
            val player = byId[part.uuid] ?: continue
            player.closeHandledScreen()
            teleport(player, part.spawn)
            if (config.healOnStart) heal(player)
            freeze(player, true)
            if (duel.isTeam) {
                val mates = duel.teammatesOf(part.uuid).joinToString(" & ") { it.name }
                player.sendMessage(DuelText.prefixed(Text.literal("${settings.teamSize}v${settings.teamSize} team duel: ").formatted(Formatting.GOLD, Formatting.BOLD)
                    .append(Text.literal("you" + (if (mates.isNotEmpty()) " & $mates" else "")).formatted(Formatting.BLUE))
                    .append(Text.literal(" vs ").formatted(Formatting.GRAY))
                    .append(Text.literal(duel.opponentsOf(part.uuid).joinToString(" & ") { it.name }).formatted(Formatting.RED))))
            } else {
                player.sendMessage(DuelText.prefixed(Text.literal("Duel vs ${duel.opponentOf(part.uuid).name}").formatted(Formatting.GOLD, Formatting.BOLD)))
            }
            player.sendMessage(Text.literal("   " + settings.summary()).formatted(Formatting.GRAY))
            player.sendMessage(Text.literal("   " + settings.winCondition.explanation).formatted(Formatting.DARK_GRAY))
            when {
                settings.freeplay -> player.sendMessage(Text.literal("   Freeplay: rounds keep going until one of you leaves with /duel forfeit. " +
                    "The round score decides the result, and it's never rated.").formatted(Formatting.DARK_GRAY))
                settings.multiRound -> player.sendMessage(Text.literal("   First to ${settings.roundsToWin} round wins takes the match. Drawn rounds are replayed.").formatted(Formatting.DARK_GRAY))
                kit != null -> player.sendMessage(Text.literal("   Forfeit with /duel forfeit.").formatted(Formatting.DARK_GRAY))
                else -> player.sendMessage(Text.literal("   Items you use are gone for real. Forfeit with /duel forfeit.").formatted(Formatting.DARK_GRAY))
            }
            if (site != null) {
                player.sendMessage(Text.literal("   Wild duel at ${site.cx}, ${site.cz}: stay inside the border. " +
                    "Everything here is put back afterwards.").formatted(Formatting.DARK_GRAY))
            }
        }
        if (site != null) WildManager.afterTeleport(duel)
        if (kitSlot != null) KitMaps.afterTeleport(duel)
        huds[duel] = DuelHud(duel).also { it.start() }
        announceStart(duel)
    }

    internal fun announced(mode: ResultBroadcast, duel: Duel): Boolean = when (mode) {
        ResultBroadcast.ALL -> true
        ResultBroadcast.STAKES_ONLY -> duel.settings.stakes.takesLoot || duel.settings.wager
        ResultBroadcast.NONE -> false
    }

    /** "Steve vs Alex is starting in the arena! [Spectate]" to everyone else. Private duels are never announced. */
    private fun announceStart(duel: Duel) {
        if (!duel.settings.allowSpectators || !config.spectatorsEnabled || !announced(config.broadcastStarts, duel)) return
        val where = if (duel.settings.location == DuelLocation.WILD) "in the wild" else "in the arena"
        val text = DuelText.prefixed(
            Text.literal("${duel.title()} is starting $where! ").formatted(Formatting.YELLOW).styled {
                it.withHoverEvent(HoverEvent.ShowText(Text.literal(duel.settings.summary())))
            }
        ).append(DuelText.button("Spectate", Formatting.AQUA, "/duel spectate ${duel.a.name}", "Watch the duel"))
        server.playerManager.playerList.filter { !duel.has(it.uuid) }.forEach { it.sendMessage(text) }
    }

    fun tick() {
        if (!this::server.isInitialized) return
        expireRequests()
        for (lobby in lobbies.toList()) {
            val search = lobby.search
            when {
                search?.failed != null -> cancelLobby(lobby, search.failed!!, serverFault = true)
                now - lobby.stageStartTick >= lobby.timeoutTicks() ->
                    if (lobby.stage == DuelLobby.Stage.LOCATING) cancelLobby(lobby,
                        "no spot in the wild was ready in time (that's on the server, not you)", serverFault = true)
                    else cancelLobby(lobby, "time ran out", blame = lobby.notReady())
                lobby.stage == DuelLobby.Stage.LOCATING && (search?.site != null || lobby.kitSlot?.ready == true) -> startFromLobby(lobby)
                else -> lobby.tick()
            }
        }
        for (duel in duels.toList()) {
            if (duel.phase != DuelPhase.ENDING) huds[duel]?.tick()
            when (duel.phase) {
                DuelPhase.COUNTDOWN -> tickCountdown(duel)
                DuelPhase.FIGHTING -> tickFight(duel)
                DuelPhase.ENDING -> if (now - duel.phaseStartTick >= config.endTeleportDelaySeconds * 20) finish(duel)
            }
        }
        DuelRestocks.tick(server)
        if (now % 20 == 0) for (duel in duels) if (duel.settings.kit == null && duel.phase == DuelPhase.FIGHTING) sweepBans(duel)
        ArenaManager.tick()
        WildManager.tick()
        DuelSpectate.tick()
        DuelBoards.tick()
        DuelTeams.tick()
        DuelDraft.tick()
        DuelQuick.tick()
        KitManager.tick()
        KitMaps.tick()
        KitQueue.tick()
        DuelQueue.tick(!paused && ArenaManager.isReady() && !isArenaBusy())
        forfeitPromptAt.entries.removeIf { now - it.value > 200 }
        immuneUntil.entries.removeIf { it.value <= now }
        if (now % 1200 == 0) DuelRanked.checkSeason(server)
        if (now % 200 == 0) {
            snapshots.values.removeIf { now - it.createdTick > config.snapshotMinutes * 60 * 20 }
            wildCooldownUntil.values.removeIf { it <= now }
        }
    }

    private fun expireRequests() {
        val timeout = config.requestTimeoutSeconds * 20
        val expired = requests.filter { now - it.createdTick >= timeout }
        if (expired.isEmpty()) return
        requests.removeAll(expired.toSet())
        for (r in expired) {
            player(r.sender)?.sendMessage(DuelText.info("Your duel request to ${r.targetName} expired."))
            player(r.target)?.sendMessage(DuelText.info("The duel request from ${r.senderName} expired."))
        }
    }

    private fun tickCountdown(duel: Duel) {
        if (duel.roundResetting) {
            // The map copy is still being put back: hold everyone at their spawns.
            duel.phaseStartTick = now
            if (KitMaps.roundReady(duel)) duel.roundResetting = false
            for (part in duel.participants) {
                val player = player(part.uuid) ?: continue
                if (player.entityPos.squaredDistanceTo(part.spawn.pos) > 1.0) teleport(player, part.spawn, keepRotation = true)
            }
            return
        }
        val total = (if (duel.round > 1) config.kitRoundCountdownSeconds.coerceAtLeast(1) else config.countdownSeconds) * 20
        val elapsed = now - duel.phaseStartTick
        if (elapsed >= total) return startFight(duel)

        for (part in duel.participants) {
            val player = player(part.uuid) ?: continue
            // Movement is frozen via attributes, but knockback or lag can still shift a player; snap them back.
            if (player.entityPos.squaredDistanceTo(part.spawn.pos) > 1.0) teleport(player, part.spawn, keepRotation = true)

            if (elapsed % 20 == 0) {
                val secondsLeft = (total - elapsed + 19) / 20
                val color = when (secondsLeft) { 1 -> Formatting.RED; 2 -> Formatting.GOLD; 3 -> Formatting.YELLOW; else -> Formatting.GREEN }
                val sub = if (duel.settings.multiRound) "${duel.settings.roundsLabel} · Round ${duel.round} · ${roundScore(duel)}"
                    else "vs ${duel.opponentsOf(part.uuid).joinToString(" & ") { it.name }}"
                DuelText.title(player, Text.literal(secondsLeft.toString()).formatted(color, Formatting.BOLD),
                    Text.literal(sub).formatted(Formatting.GRAY))
                DuelText.sound(player, SoundEvents.BLOCK_NOTE_BLOCK_PLING, 0.8f + 0.1f * (5 - secondsLeft.coerceAtMost(5)))
            }
        }
    }

    private fun startFight(duel: Duel) {
        duel.phase = DuelPhase.FIGHTING
        duel.phaseStartTick = now
        duel.fightStartTick = now
        if (duel.settings.location == DuelLocation.ARENA) ArenaManager.onFightStart()
        val bans = DuelBans.forSettings(duel.settings)
        for (part in duel.participants) {
            val player = player(part.uuid) ?: continue
            freeze(player, false)
            clearPearls(player)
            // Effects banned in this duel that were already active (e.g. drank Turtle Master before the challenge).
            if (bans.effects.isNotEmpty()) player.activeStatusEffects.keys.filter(bans::effectBanned).forEach { player.removeStatusEffect(it) }
            DuelText.title(player, Text.literal("FIGHT!").formatted(Formatting.RED, Formatting.BOLD), fadeIn = 0, stay = 15, fadeOut = 10)
            DuelText.sound(player, SoundEvents.BLOCK_NOTE_BLOCK_PLING, 2.0f)
        }
        DuelSpectate.spectatorsOf(duel).forEach {
            DuelText.title(it, Text.literal("FIGHT!").formatted(Formatting.RED, Formatting.BOLD),
                Text.literal(duel.title()).formatted(Formatting.GRAY), fadeIn = 0, stay = 15, fadeOut = 10)
        }
    }

    private fun tickFight(duel: Duel) {
        if (duel.isTeam) return tickTeamFight(duel)
        // Lethal hits are collected during the tick and resolved here, so a mutual kill is a draw.
        if (duel.pendingLosers.isNotEmpty()) {
            if (duel.pendingLosers.size >= 2) return endRound(duel, null, EndReason.DOUBLE_KO)
            val loser = duel.pendingLosers.first()
            val reason = if (loser in duel.poppedOut) EndReason.POPPED_OUT else EndReason.DEFEATED
            return endRound(duel, duel.opponentOf(loser).uuid, reason)
        }

        val fightTicks = now - duel.fightStartTick
        val limit = duel.settings.timeLimitMinutes * 60 * 20
        if (limit > 0 && fightTicks >= limit) return endOnTime(duel)

        if (fightTicks % 10 == 0) {
            val clock = if (limit > 0) "⏱ " + DuelText.formatTime(limit - fightTicks) + " left" else "⏱ " + DuelText.formatTime(fightTicks)
            val urgent = limit > 0 && limit - fightTicks <= 30 * 20
            for (part in duel.participants) {
                player(part.uuid)?.sendMessage(Text.literal(clock).formatted(if (urgent) Formatting.RED else Formatting.GRAY), true)
            }
            val watchers = DuelSpectate.spectatorsOf(duel)
            if (watchers.isNotEmpty()) {
                val bar = Text.literal("👁 ${duel.title()} · ").formatted(Formatting.AQUA)
                    .append(Text.literal(clock).formatted(if (urgent) Formatting.RED else Formatting.GRAY))
                    .append(Text.literal(" · /duel leave").formatted(Formatting.DARK_GRAY))
                watchers.forEach { it.sendMessage(bar, true) }
            }
        }
    }

    /** Time ran out: fewer pops wins, then higher remaining health fraction, otherwise draw. */
    private fun endOnTime(duel: Duel) {
        fun fraction(uuid: UUID) = player(uuid)?.let { it.health / it.maxHealth } ?: 0f
        val fa = fraction(duel.a.uuid)
        val fb = fraction(duel.b.uuid)
        val winner = when {
            duel.a.pops < duel.b.pops -> duel.a.uuid
            duel.b.pops < duel.a.pops -> duel.b.uuid
            fa > fb -> duel.a.uuid
            fb > fa -> duel.b.uuid
            else -> null
        }
        // Nobody dies permanently because a clock ran out.
        endRound(duel, if (duel.settings.stakes == Stakes.HARDCORE) null else winner, EndReason.TIME_LIMIT)
    }

    private fun roundScore(duel: Duel): String =
        "${duel.a.name} ${duel.roundWinsOf(duel.a.uuid)}–${duel.roundWinsOf(duel.b.uuid)} ${duel.b.name}"

    /**
     * A round of a first-to kit match is over. Whoever reaches [DuelSettings.roundsToWin] wins the duel; otherwise the
     * next round starts (a drawn round is replayed). Normal duels end straight away.
     */
    private fun endRound(duel: Duel, winner: UUID?, reason: EndReason) {
        val s = duel.settings
        if (!s.multiRound) return endDuel(duel, winner, reason)
        duel.roundsPlayed++
        if (winner != null) duel.roundWins.merge(winner, 1, Int::plus)
        if (!s.freeplay) {
            if (winner != null && duel.roundWinsOf(winner) >= s.roundsToWin) return endDuel(duel, winner, reason)
            // Safety net for endless drawn rounds (double KOs, time-outs): after twice the longest possible match,
            // whoever leads takes it, else it's a draw.
            if (duel.roundsPlayed >= (s.roundsToWin * 2 - 1) * 2) return endDuel(duel, roundLeader(duel), reason)
        }
        val headline = winner?.let { Text.literal("${duel.get(it)!!.name} takes round ${duel.round}").formatted(Formatting.GOLD, Formatting.BOLD) }
            ?: Text.literal("Round ${duel.round} is a draw").formatted(Formatting.GRAY, Formatting.BOLD)
        val sub = Text.literal(if (winner == null) "Replaying it · ${roundScore(duel)}" else roundScore(duel)).formatted(Formatting.GRAY)
        for (uuid in viewersOf(duel)) player(uuid)?.let { DuelText.title(it, headline, sub, stay = 40) }
        tellDuel(duel, DuelText.prefixed(headline.copy().append(Text.literal("  ${roundScore(duel)}").formatted(Formatting.GRAY))))
        if (s.freeplay) {
            val leave = DuelText.prefixed(Text.literal("Freeplay: the next round is coming. ").formatted(Formatting.GRAY))
                .append(DuelText.button("Leave", Formatting.RED, "/duel forfeit", "End freeplay here; the round score decides the result"))
            duel.participants.forEach { player(it.uuid)?.sendMessage(leave) }
        }
        startNextRound(duel)
    }

    /** Whoever has won more rounds, or null if level. */
    private fun roundLeader(duel: Duel): UUID? {
        val a = duel.roundWinsOf(duel.a.uuid)
        val b = duel.roundWinsOf(duel.b.uuid)
        return when { a > b -> duel.a.uuid; b > a -> duel.b.uuid; else -> null }
    }

    /** Freeplay ends when either player leaves (forfeit or disconnect): the round score decides it. */
    private fun leaveFreeplay(duel: Duel, leaver: UUID) {
        duel.leftBy = duel.get(leaver)?.name
        endDuel(duel, roundLeader(duel), EndReason.LEFT_FREEPLAY)
    }

    /** Back to the spawns with a fresh kit while the map copy is put back; the countdown starts once it's ready. */
    private fun startNextRound(duel: Duel) {
        val kit = duel.settings.kit ?: return
        duel.priorFightTicks += if (duel.fightStartTick >= 0) now - duel.fightStartTick else 0
        duel.fightStartTick = -1
        duel.round++
        duel.pendingLosers.clear()
        duel.poppedOut.clear()
        duel.phase = DuelPhase.COUNTDOWN
        duel.phaseStartTick = now
        duel.roundResetting = true
        for (part in duel.participants) {
            part.pops = 0
            val p = player(part.uuid) ?: continue
            clearPearls(p)
            KitManager.regive(p, kit)
            teleport(p, part.spawn)
            p.onLanding()
            freeze(p, true)
        }
        KitMaps.resetForRound(duel)
    }

    /** Ender pearls [player] still has in the air are removed, so a late landing can't pull them anywhere. */
    fun clearPearls(player: ServerPlayerEntity) {
        player.enderPearls.toList().forEach { it.discard() }
    }

    /** Every second of an own-inventory fight: banned things picked up (or pulled out of a restock box) go to spoils. */
    private fun sweepBans(duel: Duel) {
        for (part in duel.participants) {
            if (part.eliminated) continue
            val p = player(part.uuid) ?: continue
            val moved = DuelBans.confiscate(server, p, duel.settings)
            if (moved.isNotEmpty()) p.sendMessage(DuelText.info("Banned in this duel, moved to your /duel spoils: ${moved.joinToString(", ")}"))
        }
    }

    /** A banned totem in [player]'s hand mustn't save them (called from the totem mixin). */
    fun deathProtectorBanned(player: ServerPlayerEntity): Boolean {
        val duel = duelByPlayer[player.uuid] ?: return false
        return DuelBans.deathProtectorBanned(player, duel.settings)
    }

    /** Placed restock boxes back to their owners; [lootTo] gets a loser's under Loot/Hardcore (if their inventory is full). */
    internal fun returnRestocks(duel: Duel, lootTo: UUID?) {
        DuelRestocks.collect(server, duel).forEach { (owner, items) ->
            DuelRestocks.giveBack(owner, items) { left ->
                if (lootTo != null && owner != lootTo) DuelStakes.deliver(server, lootTo, left,
                    "of loot from ${duel.get(owner)?.name ?: "your opponent"}'s placed boxes")
                else DuelStakes.deliver(server, owner, left, "from your placed boxes")
            }
        }
    }

    fun endDuel(duel: Duel, winner: UUID?, reason: EndReason) {
        if (duel.isTeam) return endTeamDuel(duel, winner?.let { duel.get(it)?.team }, reason)
        if (duel.phase == DuelPhase.ENDING) return
        duel.fightTicks = duel.priorFightTicks + if (duel.fightStartTick >= 0) now - duel.fightStartTick else 0
        duel.phase = DuelPhase.ENDING
        duel.phaseStartTick = now
        duel.winner = winner
        duel.winnerTeam = winner?.let { duel.get(it)?.team }
        duel.endReason = reason
        duel.pendingLosers.clear()
        duel.roundResetting = false
        // Restock boxes go back first, so under Loot they're part of what the loser is carrying.
        returnRestocks(duel, if (duel.settings.stakes.takesLoot) winner else null)
        duel.participants.forEach { part -> player(part.uuid)?.let(::clearPearls) }

        huds.remove(duel)?.stop()
        val watchers = DuelSpectate.spectatorsOf(duel)
        val viewers = duel.participants.map { it.uuid }.toSet() + watchers.map { it.uuid }
        for (part in duel.participants) {
            val player = player(part.uuid) ?: continue
            part.finalHealth = if (winner != null && winner != part.uuid && reason == EndReason.DEFEATED) 0f else player.health
            // Snapshot before healing so it shows the real end-of-fight state.
            snapshots[part.uuid] = InventorySnapshot.capture(player, viewers, now, part.pops, part.finalHealth)
            freeze(player, false)
            if (config.healOnEnd) heal(player)
            if (config.clearEffectsOnEnd) player.clearStatusEffects()
        }

        val changes = DuelStats.record(server, duel)

        for (part in duel.participants) {
            val player = player(part.uuid) ?: continue
            when (winner) {
                null -> {
                    DuelText.title(player, Text.literal("DRAW").formatted(Formatting.GRAY, Formatting.BOLD),
                        Text.literal(reasonText(duel)).formatted(Formatting.GRAY), stay = 50)
                    DuelText.sound(player, SoundEvents.BLOCK_NOTE_BLOCK_BASS, 1f)
                }
                part.uuid -> {
                    DuelText.title(player, Text.literal("VICTORY").formatted(Formatting.GOLD, Formatting.BOLD),
                        Text.literal(reasonText(duel)).formatted(Formatting.YELLOW), stay = 50)
                    DuelText.sound(player, SoundEvents.UI_TOAST_CHALLENGE_COMPLETE, 1f, 0.6f)
                }
                else -> {
                    DuelText.title(player, Text.literal("DEFEAT").formatted(Formatting.RED, Formatting.BOLD),
                        Text.literal(reasonText(duel)).formatted(Formatting.GRAY), stay = 50)
                    DuelText.sound(player, SoundEvents.ENTITY_WITHER_DEATH, 1.2f, 0.4f)
                }
            }
            buildSummary(duel, part.uuid, changes[part.uuid]).forEach(player::sendMessage)
        }
        for (watcher in watchers) {
            val headline = winner?.let { Text.literal("${duel.get(it)!!.name} wins").formatted(Formatting.GOLD, Formatting.BOLD) }
                ?: Text.literal("DRAW").formatted(Formatting.GRAY, Formatting.BOLD)
            DuelText.title(watcher, headline, Text.literal(reasonText(duel)).formatted(Formatting.GRAY), stay = 50)
            buildSummary(duel, watcher.uuid, null).forEach(watcher::sendMessage)
        }

        applyStakes(duel)
        broadcastResult(duel, changes)
    }

    /** The server-wide result line (per [DuelConfig.broadcastResults]) and win-streak news. */
    private fun broadcastResult(duel: Duel, changes: Map<UUID, DuelStats.Change>) {
        if (!DuelStats.counts(duel)) return
        val winner = duel.winner?.let { duel.get(it) }
        val loser = duel.winner?.let { duel.opponentOf(it) }
        val others = server.playerManager.playerList.filter { !duel.has(it.uuid) }

        if (announced(config.broadcastResults, duel)) {
            val details = Text.literal(duel.settings.summary()).formatted(Formatting.GRAY)
                .append(Text.literal("\n" + reasonText(duel)).formatted(Formatting.WHITE))
                .append(Text.literal("\nDuration ${DuelText.formatTime(duel.fightTicks)} · Pops ${duel.a.pops}–${duel.b.pops}" +
                    " · Hits ${duel.a.hits}–${duel.b.hits}").formatted(Formatting.GRAY))
                .append(Text.literal("\nClick for ${(winner ?: duel.a).name}'s stats").formatted(Formatting.DARK_GRAY))
            val body = if (winner == null || loser == null) {
                Text.literal("${duel.a.name} and ${duel.b.name} drew their duel.").formatted(Formatting.YELLOW)
            } else {
                Text.literal(winner.name).formatted(Formatting.GREEN, Formatting.BOLD)
                    .append(Text.literal(" defeated ").formatted(Formatting.YELLOW))
                    .append(Text.literal(loser.name).formatted(Formatting.RED))
                    .append(Text.literal(" in a duel" + (if (winner.finalHealth > 0f) " with ❤ ${DuelText.hearts(winner.finalHealth)} left" else "") + "!").formatted(Formatting.YELLOW))
                    .apply {
                        if (duel.settings.stakes == Stakes.LOOT) append(Text.literal(" (Loot)").formatted(Formatting.RED))
                        if (duel.settings.stakes == Stakes.HARDCORE) append(Text.literal(" (Hardcore)").formatted(Formatting.DARK_RED))
                        if (duel.settings.wager) append(Text.literal(" (Wager)").formatted(Formatting.GOLD))
                    }
            }
            val text = DuelText.prefixed(body.styled {
                it.withHoverEvent(HoverEvent.ShowText(details))
                    .withClickEvent(ClickEvent.RunCommand("/duel stats ${(winner ?: duel.a).name}"))
            })
            others.forEach { it.sendMessage(text) }
        }

        for (part in duel.participants) DuelStats.tierUpNews(part.name, changes[part.uuid])?.let { server.playerManager.broadcast(it, false) }

        val every = config.broadcastStreakEvery
        if (every <= 0 || winner == null || loser == null) return
        val streak = changes[winner.uuid]?.streak ?: 0
        val broken = changes[loser.uuid]?.brokenStreak ?: 0
        val news = when {
            broken >= every -> "💔 ${winner.name} ended ${loser.name}'s $broken-duel win streak!"
            streak >= every && streak % every == 0 -> "🔥 ${winner.name} is on a $streak-duel win streak!"
            else -> null
        } ?: return
        server.playerManager.broadcast(DuelText.prefixed(Text.literal(news).formatted(Formatting.GOLD, Formatting.BOLD)), false)
    }

    /** Loot and wager payouts. Runs once per duel, after the snapshots (which show what the loser had). */
    private fun applyStakes(duel: Duel) {
        val winner = duel.winner
        val loserId = winner?.let { duel.opponentOf(it).uuid }

        if (duel.settings.stakes.takesLoot && winner != null && loserId != null) {
            val loser = player(loserId)
            if (loser == null) {
                // Not loaded (shouldn't happen, disconnects are handled while still loaded): take it on their next login.
                state().addOwedLoot(loserId, winner, duel.get(winner)!!.name, duel.get(loserId)!!.name)
                Duels.LOGGER.warn("Loot duel ended but loser {} was not loaded; loot will be taken on their next login", loserId)
            } else {
                val loot = DuelStakes.collectLoot(loser)
                loser.sendMessage(DuelText.error("${duel.get(winner)!!.name} took your ${loot.size} stack${if (loot.size == 1) "" else "s"} of loot."))
                DuelStakes.deliver(server, winner, loot, "of loot from ${duel.get(loserId)!!.name}")
            }
            if (duel.settings.stakes == Stakes.HARDCORE) {
                // Applied after they're sent home (finish), or on their next login if they're gone.
                DuelHardcore.onLost(server, loser, loserId, player(winner), duel.get(winner)!!.name)
            }
        }

        if (duel.settings.wager) {
            if (winner != null) DuelStakes.payWagers(server, winner, duel.a.uuid, duel.b.uuid)
            else refundWagers(listOf(duel.a.uuid, duel.b.uuid))
        }
    }

    private fun reasonText(duel: Duel): String {
        val winner = duel.winner?.let { duel.get(it) }
        val loser = duel.winner?.let { duel.opponentOf(it) }
        return when (duel.endReason) {
            EndReason.DEFEATED -> "${winner!!.name} defeated ${loser!!.name}"
            EndReason.POPPED_OUT -> if (duel.settings.winCondition == WinCondition.TOTEMS_EXHAUSTED) {
                "${loser!!.name} ran out of totems"
            } else {
                "${loser!!.name} popped ${loser.pops} totem${if (loser.pops == 1) "" else "s"}"
            }
            EndReason.FORFEIT -> "${loser?.name ?: "A player"} forfeited"
            EndReason.DISCONNECT -> "${loser?.name ?: "A player"} disconnected"
            EndReason.TIME_LIMIT -> when {
                winner == null && duel.settings.stakes == Stakes.HARDCORE -> "Time's up: hardcore duels are a draw on time"
                winner == null -> "Time's up, dead even"
                winner.pops != loser!!.pops -> "Time's up, ${winner.name} popped fewer totems"
                else -> "Time's up, ${winner.name} had more health"
            }
            EndReason.DOUBLE_KO -> "Both players fell at once"
            EndReason.VOTE_DRAW -> "Called a draw"
            EndReason.LEFT_FREEPLAY -> "${duel.leftBy ?: "A player"} left freeplay" + (if (winner == null) ", rounds level" else "")
            EndReason.CANCELLED -> "Duel cancelled"
            EndReason.ADMIN -> "Ended by an admin"
            EndReason.SERVER_STOP -> "Server shutting down"
            null -> ""
        }
    }

    private fun buildSummary(duel: Duel, viewer: UUID, change: DuelStats.Change?): List<Text> {
        val line = Text.literal("━━━━━━━━━━━ Duel over ━━━━━━━━━━━").formatted(Formatting.GOLD)
        val result: Text = duel.winner?.let { w ->
            val win = duel.get(w)!!
            val lose = duel.opponentOf(w)
            Text.literal(" Winner: ").formatted(Formatting.GRAY)
                .append(Text.literal(win.name).formatted(Formatting.GREEN, Formatting.BOLD))
                .append(Text.literal(" (❤ ${DuelText.hearts(win.finalHealth)})").formatted(Formatting.RED))
                .append(Text.literal("   Loser: ").formatted(Formatting.GRAY))
                .append(Text.literal(lose.name).formatted(Formatting.RED))
        } ?: Text.literal(" Draw").formatted(Formatting.GRAY, Formatting.BOLD)
        val reason = Text.literal(" " + reasonText(duel)).formatted(Formatting.DARK_GRAY)
        val stats = Text.literal(
            " Duration ${DuelText.formatTime(duel.fightTicks)} · Pops ${duel.a.pops}–${duel.b.pops} · Hits ${duel.a.hits}–${duel.b.hits}" +
                " · Damage ${DuelText.hearts(duel.a.damageDealt)}–${DuelText.hearts(duel.b.damageDealt)} ❤" +
                "  (${duel.a.name}–${duel.b.name})"
        ).formatted(Formatting.GRAY)
        val me = duel.get(viewer)
        val bottom = Text.literal("━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━").formatted(Formatting.GOLD)
        val rounds = duel.settings.roundsLabel?.let { Text.literal(" $it · rounds ${roundScore(duel)}").formatted(Formatting.YELLOW) }
        if (me == null) {
            // A spectator: both inventories.
            val buttons = Text.literal(" ")
                .append(DuelText.button("View ${duel.a.name}'s inventory", Formatting.AQUA, "/duel inventory ${duel.a.name}",
                    "See what ${duel.a.name} had left"))
                .append(Text.literal("  "))
                .append(DuelText.button("View ${duel.b.name}'s", Formatting.AQUA, "/duel inventory ${duel.b.name}",
                    "See what ${duel.b.name} had left"))
            return listOfNotNull(line, result, reason, rounds, stats, buttons, bottom)
        }
        val opp = duel.opponentOf(viewer)
        val buttons = Text.literal(" ")
            .append(DuelText.button("View ${opp.name}'s inventory", Formatting.AQUA, "/duel inventory ${opp.name}", "See what ${opp.name} had left"))
            .append(Text.literal("  "))
            .append(DuelText.button("View yours", Formatting.DARK_AQUA, "/duel inventory ${me.name}", "See what you had left"))
        val lines = listOfNotNull(line, result, reason, rounds, stats).toMutableList()
        if (change != null) {
            DuelStats.summaryLine(change)?.let { lines += it }
            when {
                change.streak >= 2 -> lines += Text.literal(" ${change.streak} wins in a row 🔥").formatted(Formatting.GOLD)
                change.brokenStreak >= 2 -> lines += Text.literal(" Your ${change.brokenStreak}-win streak ended").formatted(Formatting.GRAY)
            }
        }
        if (duel.settings.stakes == Stakes.HARDCORE && duel.winner != null && duel.winner != viewer) {
            lines += Text.literal(" ☠ You lost a hardcore duel.").formatted(Formatting.DARK_RED, Formatting.BOLD)
        }
        lines += buttons
        lines += bottom
        return lines
    }

    /** End of the ENDING phase: send everyone home and free the arena. */
    private fun finish(duel: Duel) {
        DuelSpectate.onDuelFinished(duel)
        DuelRestocks.onDuelFinished(duel)
        for (part in duel.participants) {
            duelByPlayer.remove(part.uuid)
            // Offline players keep their saved return point and are sent home when they log in.
            player(part.uuid)?.let {
                clearPearls(it)
                if (part.eliminated) leaveEliminatedSpectating(it)
                // Kit duels: the kit goes, their own items come back (offline: on their next login).
                if (duel.settings.kit != null) KitManager.restore(it)
                returnPlayer(it)
                DuelHardcore.applyIfPending(it)
            }
        }
        duels.remove(duel)
        if (duel.settings.location == DuelLocation.ARENA) {
            DuelQueue.recordSlot(now - duel.createdTick)
            ArenaManager.onDuelFinished(duel)
        }
        if (duel.settings.location == DuelLocation.WILD) WildManager.onDuelFinished(duel)
        if (duel.settings.location == DuelLocation.KIT) KitMaps.onDuelFinished(duel)
        DuelDraft.startIfPending(duel)
    }

    internal fun viewersOf(duel: Duel): Set<UUID> = duel.participants.map { it.uuid }.toSet() + DuelSpectate.spectatorsOf(duel).map { it.uuid }

    /** Tells everyone in (or watching) the duel. */
    internal fun tellDuel(duel: Duel, text: Text) {
        duel.participants.forEach { player(it.uuid)?.sendMessage(text) }
        DuelSpectate.spectatorsOf(duel).forEach { it.sendMessage(text) }
    }


    // In-fight events

    /**
     * Called from the player death mixin, after any totem has already failed to save them.
     * Returns true if the death must be cancelled (the player is in a duel).
     */
    /** Kit maps: [player] fell off the map. That counts as a lethal hit; they're put back on their spawn meanwhile. */
    fun voidOut(player: ServerPlayerEntity) {
        val duel = duelByPlayer[player.uuid] ?: return
        val part = duel.get(player.uuid) ?: return
        teleport(player, part.spawn)
        player.velocity = Vec3d.ZERO
        player.fallDistance = 0.0
        if (duel.phase != DuelPhase.FIGHTING) return
        duel.pendingLosers += player.uuid
        tellDuelOrBoth(duel, DuelText.prefixed(Text.literal("☠ ${part.name} fell off the map!").formatted(Formatting.RED)))
    }

    private fun tellDuelOrBoth(duel: Duel, text: Text) {
        duel.participants.forEach { player(it.uuid)?.sendMessage(text) }
        DuelSpectate.spectatorsOf(duel).forEach { it.sendMessage(text) }
    }

    fun interceptDeath(player: ServerPlayerEntity, @Suppress("UNUSED_PARAMETER") source: DamageSource): Boolean {
        val duel = duelByPlayer[player.uuid] ?: return false
        player.health = 1f
        if (duel.phase == DuelPhase.FIGHTING) duel.pendingLosers += player.uuid
        return true
    }

    fun recordHit(attacker: UUID, victim: UUID, damage: Float) {
        val duel = duelByPlayer[victim] ?: return
        if (duel.phase != DuelPhase.FIGHTING || !duel.has(attacker) || attacker == victim) return
        // Friendly fire doesn't count toward hits, damage or kill credit.
        if (duel.sameTeam(attacker, victim)) return
        val part = duel.get(attacker) ?: return
        part.hits++
        part.damageDealt += damage
        duel.get(victim)?.let {
            it.damageFrom.merge(attacker, damage, Float::plus)
            it.lastAttacker = attacker
            it.lastAttackTick = now
        }
    }

    /** From the eating mixin: team duels count golden apples eaten (kill rewards refund a share). */
    fun onConsume(player: ServerPlayerEntity, stack: ItemStack) {
        if (stack.isEmpty) return
        val duel = duelByPlayer[player.uuid] ?: return
        if (!duel.isTeam || duel.phase != DuelPhase.FIGHTING) return
        val id = Registries.ITEM.getId(stack.item).toString()
        duel.get(player.uuid)?.eaten?.merge(id, 1, Int::plus)
    }

    /** Called from the totem mixin after a totem has saved [player]. */
    fun onTotemPop(player: ServerPlayerEntity) {
        val duel = duelByPlayer[player.uuid] ?: return
        if (duel.phase != DuelPhase.FIGHTING) return
        val part = duel.get(player.uuid) ?: return
        part.pops++

        val condition = duel.settings.winCondition
        val left = countTotems(player)
        val out = when (condition) {
            WinCondition.DEATH -> false
            WinCondition.TOTEMS_EXHAUSTED -> left == 0
            else -> part.pops >= condition.popLimit
        }
        val detail = when (condition) {
            WinCondition.DEATH -> "$left left"
            WinCondition.TOTEMS_EXHAUSTED -> if (left == 0) "none left!" else "$left left"
            else -> "${part.pops}/${condition.popLimit}"
        }
        val msg = DuelText.prefixed(
            Text.literal("${part.name} popped a totem! ").formatted(Formatting.YELLOW)
                .append(Text.literal("($detail)").formatted(if (out) Formatting.RED else Formatting.GRAY))
        )
        duel.participants.forEach { player(it.uuid)?.sendMessage(msg) }
        DuelSpectate.spectatorsOf(duel).forEach { it.sendMessage(msg) }

        if (out) {
            duel.pendingLosers += player.uuid
            duel.poppedOut += player.uuid
        }
    }

    fun countTotems(player: ServerPlayerEntity): Int {
        val inv = player.inventory
        var count = 0
        for (i in 0 until inv.size()) {
            val stack = inv.getStack(i)
            if (stack.contains(DataComponentTypes.DEATH_PROTECTION)) count += stack.count
            // Totems in a bundle can be taken out mid-fight. Shulker boxes can't be opened in a fight, so they don't count.
            stack.get(DataComponentTypes.BUNDLE_CONTENTS)?.iterate()?.forEach { if (it.contains(DataComponentTypes.DEATH_PROTECTION)) count += it.count }
        }
        return count
    }

    fun openSnapshot(viewer: ServerPlayerEntity, name: String) {
        val snap = snapshots.values.firstOrNull { it.ownerName.equals(name, ignoreCase = true) && viewer.uuid in it.viewers }
            ?: return viewer.sendMessage(DuelText.error("No recent duel inventory for $name. They're kept for ${config.snapshotMinutes} minutes."))
        snap.open(viewer)
    }

    fun forfeit(player: ServerPlayerEntity, confirmed: Boolean) {
        val duel = duelByPlayer[player.uuid] ?: return player.sendMessage(DuelText.error("You're not in a duel."))
        if (duel.phase != DuelPhase.ENDING && duel.settings.freeplay) return leaveFreeplay(duel, player.uuid)
        when (duel.phase) {
            DuelPhase.ENDING -> return player.sendMessage(DuelText.error("This duel is already over."))
            // Before the first round nothing has happened yet: it's called off. Between rounds it's a real forfeit.
            DuelPhase.COUNTDOWN -> if (duel.round <= 1) {
                if (!duel.isTeam) DuelStats.recordDodge(server, duel, player.uuid)
                endDuel(duel, null, EndReason.CANCELLED)
                return
            }
            DuelPhase.FIGHTING -> if (duel.get(player.uuid)?.eliminated == true) return player.sendMessage(DuelText.error("You're already out."))
        }
        val promptedAt = forfeitPromptAt[player.uuid]
        if (!confirmed || promptedAt == null) {
            forfeitPromptAt[player.uuid] = now
            val warning = if (duel.settings.stakes == Stakes.HARDCORE) "Forfeiting a HARDCORE duel means you ${DuelHardcore.fateForYou()}. "
                else "Forfeiting counts as a loss. "
            player.sendMessage(
                DuelText.info(warning)
                    .append(DuelText.button("Confirm forfeit", Formatting.RED, "/duel forfeit confirm", "Give up this duel"))
            )
            return
        }
        forfeitPromptAt.remove(player.uuid)
        if (duel.isTeam) {
            // Team duels: giving up takes you out; your team fights on.
            eliminate(duel, player.uuid, EndReason.FORFEIT)
            checkTeamWin(duel)
            return
        }
        endDuel(duel, duel.opponentOf(player.uuid).uuid, EndReason.FORFEIT)
    }

    fun adminEnd(target: ServerPlayerEntity): Boolean {
        val duel = duelByPlayer[target.uuid] ?: return false
        endDuel(duel, null, EndReason.ADMIN)
        return true
    }

    // Connection / server events

    fun onDisconnect(player: ServerPlayerEntity) {
        DuelQueue.onDisconnect(player)
        DuelProtection.onDisconnect(player)
        DuelSpectate.onDisconnect(player)
        DuelBoards.forget(player)
        DuelTeams.onDisconnect(player)
        DuelQuick.onDisconnect(player)
        KitQueue.onDisconnect(player)
        dropRequestsInvolving(player.uuid, "${player.name.string} left the game")
        lobbyByPlayer[player.uuid]?.let { cancelLobby(it, "${player.name.string} left the game", blame = listOf(player.uuid)) }
        val duel = duelByPlayer[player.uuid] ?: return
        duel.get(player.uuid)?.online = false
        huds[duel]?.removeViewer(player)
        when {
            duel.phase == DuelPhase.ENDING -> {}
            duel.settings.freeplay -> leaveFreeplay(duel, player.uuid)
            duel.phase == DuelPhase.COUNTDOWN && duel.round <= 1 -> {
                if (!duel.isTeam) DuelStats.recordDodge(server, duel, player.uuid)
                endDuel(duel, null, EndReason.CANCELLED)
            }
            // Mid-fight, or between rounds of a best-of: leaving loses the match.
            duel.isTeam -> onTeamDisconnect(duel, player)
            else -> endDuel(duel, duel.opponentOf(player.uuid).uuid, EndReason.DISCONNECT)
        }
        freeze(player, false)
    }

    fun onJoin(player: ServerPlayerEntity) {
        DuelStakes.notifyOnJoin(player)
        DuelStats.onJoin(player)
        DuelSpectate.onJoin(player)
        KitManager.onJoin(player)
        DuelQueue.onJoin(player)
        collectOwedLoot(player)
        // Still in an ENDING duel (quick relog): finish() will return them.
        if (duelByPlayer.containsKey(player.uuid)) return
        if (state().pendingReturns.containsKey(player.uuid)) {
            returnPlayer(player)
            player.sendMessage(DuelText.info("Your duel ended while you were away. You've been returned to where you were."))
        }
        // Lost a hardcore duel by leaving mid-fight: the death happens now.
        DuelHardcore.applyIfPending(player)
    }

    /** A Loot duel was lost while this player wasn't loaded: take the loot now and send it to the winner. */
    private fun collectOwedLoot(player: ServerPlayerEntity) {
        val owed = state().takeOwedLoot(player.uuid) ?: return
        val loot = DuelStakes.collectLoot(player)
        DuelStakes.deliver(server, owed.winner, loot, "of loot from ${owed.loserName}")
        player.sendMessage(DuelText.error("You lost a Loot duel to ${owed.winnerName} while you were away: they took your ${loot.size} stack${if (loot.size == 1) "" else "s"}."))
    }

    // Admin: uninstall check

    /** `/duel admin uninstall-check`: pause new duels and list everything the mod still holds. */
    fun uninstallCheck(admin: ServerPlayerEntity) {
        paused = true
        val st = state()
        fun name(uuid: UUID): String = player(uuid)?.name?.string
            ?: st.stats[uuid]?.name
            ?: server.apiServices.nameToIdCache().getByUuid(uuid).map { it.name() }.orElse(uuid.toString().take(8))
        val lines = ArrayList<Pair<String, Boolean>>() // text, ok
        fun check(label: String, items: Collection<String>) {
            lines += (if (items.isEmpty()) "$label: none" else "$label: ${items.joinToString(", ")}") to items.isEmpty()
        }
        check("Duels running", duels.map { it.title() })
        check("Duels being set up", lobbies.map { it.matchup.title() })
        check("Queued pairs", DuelQueue.pairs())
        check("Wagers held (escrow)", st.escrow.map { (u, items) -> "${name(u)} (${items.size} stacks)" })
        check("Spoils not collected", st.spoils.map { (u, items) -> "${name(u)} (${items.size} stacks)" })
        check("Players to send back on login", st.pendingReturns.keys.map(::name))
        check("Spectators to send back on login", st.spectators.keys.map(::name))
        check("Loot owed (taken on login)", st.owedLoot.keys.map(::name))
        check("Arena reset", if (ArenaManager.isResetting() || st.arena.needsReset) listOf("pending") else emptyList())
        check("Wild areas to roll back", WildManager.pendingRollbacks())

        admin.sendMessage(DuelText.prefixed(Text.literal("Uninstall check").formatted(Formatting.GOLD, Formatting.BOLD)))
        admin.sendMessage(Text.literal("   New duels are paused. ").formatted(Formatting.GRAY)
            .append(DuelText.button("Resume", Formatting.GREEN, "/duel admin resume", "Allow duels again")))
        for ((text, ok) in lines) {
            admin.sendMessage(Text.literal("   ${if (ok) "✔" else "✖"} $text").formatted(if (ok) Formatting.GREEN else Formatting.RED))
        }
        val safe = lines.all { it.second }
        admin.sendMessage(Text.literal(if (safe) "   Safe to uninstall: the mod holds nothing." else
            "   Not safe yet: wait for duels and resets to finish, and have the players above log in (and collect spoils). Run this again to re-check.")
            .formatted(if (safe) Formatting.GREEN else Formatting.YELLOW))
    }

    fun resume(admin: ServerPlayerEntity) {
        paused = false
        admin.sendMessage(DuelText.info("Duels are allowed again."))
    }

    fun onServerStopping() {
        if (!this::server.isInitialized) return
        for (lobby in lobbies.toList()) cancelLobby(lobby, "the server is shutting down", serverFault = true)
        for (duel in duels.toList()) {
            endDuel(duel, null, EndReason.SERVER_STOP)
            finish(duel)
        }
        DuelSpectate.stopAll()
        // Put the arena back now so the world is saved clean.
        ArenaManager.finishResetNow()
        WildManager.finishAllNow()
    }

    // Player helpers

    private fun returnPlayer(player: ServerPlayerEntity) {
        val spot = state().pendingReturns[player.uuid] ?: return
        freeze(player, false)
        teleportHome(player, spot)
        state().clearReturn(player.uuid)
    }

    /** Sends a player back to a saved spot (world spawn if that dimension is gone) with a few seconds of immunity. */
    fun teleportHome(player: ServerPlayerEntity, spot: Spot) {
        if (!teleport(player, spot)) {
            val world = server.overworld
            val spawn = world.spawnPoint.pos
            player.teleport(world, spawn.x + 0.5, spawn.y.toDouble(), spawn.z + 0.5, emptySet(), player.yaw, player.pitch, false)
        }
        immuneUntil[player.uuid] = now + config.returnImmunitySeconds * 20
    }

    private fun teleport(player: ServerPlayerEntity, spot: Spot, keepRotation: Boolean = false): Boolean {
        val world = server.getWorld(spot.world) ?: return false
        if (player.hasVehicle()) player.stopRiding()
        val yaw = if (keepRotation) player.yaw else spot.yaw
        val pitch = if (keepRotation) player.pitch else spot.pitch
        player.teleport(world, spot.pos.x, spot.pos.y, spot.pos.z, emptySet(), yaw, pitch, false)
        player.onLanding()
        return true
    }

    internal fun heal(player: ServerPlayerEntity) {
        player.health = player.maxHealth
        player.hungerManager.foodLevel = 20
        player.hungerManager.saturationLevel = 5f
        player.extinguish()
        player.air = player.maxAir
        player.onLanding()
    }

    internal fun freeze(player: ServerPlayerEntity, frozen: Boolean) {
        for (attr in listOf(EntityAttributes.MOVEMENT_SPEED, EntityAttributes.JUMP_STRENGTH)) {
            val inst = player.getAttributeInstance(attr) ?: continue
            inst.removeModifier(FREEZE_ID)
            if (frozen) {
                inst.addTemporaryModifier(EntityAttributeModifier(FREEZE_ID, -1.0, EntityAttributeModifier.Operation.ADD_MULTIPLIED_TOTAL))
            }
        }
    }
}
