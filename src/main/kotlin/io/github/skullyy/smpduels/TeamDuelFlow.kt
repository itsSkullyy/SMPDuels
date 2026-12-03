package io.github.skullyy.smpduels

import io.github.skullyy.smpduels.data.SpectatorReturn
import io.github.skullyy.smpduels.model.DrawVote
import io.github.skullyy.smpduels.model.Duel
import io.github.skullyy.smpduels.model.DuelPhase
import io.github.skullyy.smpduels.model.EndReason
import io.github.skullyy.smpduels.model.Participant
import io.github.skullyy.smpduels.model.Stakes
import java.util.UUID
import net.minecraft.entity.EquipmentSlot
import net.minecraft.entity.effect.StatusEffectInstance
import net.minecraft.entity.effect.StatusEffects
import net.minecraft.item.ItemStack
import net.minecraft.item.Items
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.sound.SoundEvents
import net.minecraft.text.ClickEvent
import net.minecraft.text.HoverEvent
import net.minecraft.text.Text
import net.minecraft.util.Formatting
import net.minecraft.world.GameMode

// Team duels (2v2, 3v3): eliminations, kill rewards, last stand, draw votes, and how they end.

internal fun DuelManager.tickTeamFight(duel: Duel) {
    duel.vote?.let {
        duel.fightStartTick++ // the clock stops while paused
        return tickVote(duel, it)
    }
    if (duel.pendingLosers.isNotEmpty()) {
        val losers = duel.pendingLosers.toList()
        duel.pendingLosers.clear()
        for (uuid in losers) eliminate(duel, uuid, if (uuid in duel.poppedOut) EndReason.POPPED_OUT else EndReason.DEFEATED)
        duel.poppedOut.clear()
        if (checkTeamWin(duel)) return
    }

    val fightTicks = now - duel.fightStartTick
    val limit = duel.settings.timeLimitMinutes * 60 * 20
    if (limit > 0 && fightTicks >= limit) return endTeamOnTime(duel)
    if (fightTicks % 20 == 0) lastStand(duel)

    if (fightTicks % 10 == 0) {
        val clock = if (limit > 0) "⏱ " + DuelText.formatTime(limit - fightTicks) + " left" else "⏱ " + DuelText.formatTime(fightTicks)
        val urgent = limit > 0 && limit - fightTicks <= 30 * 20
        for (part in duel.participants) {
            val p = player(part.uuid) ?: continue
            val mine = duel.alive(part.team).size
            val theirs = duel.alive(1 - part.team).size
            val bar = Text.literal(clock).formatted(if (urgent) Formatting.RED else Formatting.GRAY)
                .append(Text.literal("   $mine").formatted(Formatting.BLUE, Formatting.BOLD))
                .append(Text.literal(" vs ").formatted(Formatting.GRAY))
                .append(Text.literal("$theirs").formatted(Formatting.RED, Formatting.BOLD))
            if (part.eliminated) bar.append(Text.literal("   ☠ out · watching").formatted(Formatting.DARK_GRAY))
            p.sendMessage(bar, true)
        }
        val watchers = DuelSpectate.spectatorsOf(duel)
        if (watchers.isNotEmpty()) {
            val bar = Text.literal("👁 ${duel.alive(0).size} vs ${duel.alive(1).size} · ").formatted(Formatting.AQUA)
                .append(Text.literal(clock).formatted(if (urgent) Formatting.RED else Formatting.GRAY))
                .append(Text.literal(" · /duel leave").formatted(Formatting.DARK_GRAY))
            watchers.forEach { it.sendMessage(bar, true) }
        }
    }
}

/** Ends the duel if a team has nobody left standing. Returns true if it ended. */
internal fun DuelManager.checkTeamWin(duel: Duel): Boolean {
    if (duel.phase != DuelPhase.FIGHTING) return false
    val a = duel.alive(0).size
    val b = duel.alive(1).size
    when {
        a == 0 && b == 0 -> endTeamDuel(duel, null, EndReason.DOUBLE_KO)
        a == 0 -> endTeamDuel(duel, 1, EndReason.DEFEATED)
        b == 0 -> endTeamDuel(duel, 0, EndReason.DEFEATED)
        else -> return false
    }
    return true
}

/**
 * Who gets the credit (and the loot) for [victim]: the last opponent who hit them in the last 10 seconds, otherwise
 * whoever did them the most damage, otherwise a random opponent still standing.
 */
internal fun DuelManager.killerOf(duel: Duel, victim: Participant): Participant? {
    val opponents = duel.opponentsOf(victim.uuid)
    victim.lastAttacker?.let { id ->
        if (now - victim.lastAttackTick <= 200) opponents.firstOrNull { it.uuid == id }?.let { return it }
    }
    victim.damageFrom.entries.filter { e -> opponents.any { it.uuid == e.key } }.maxByOrNull { it.value }
        ?.let { e -> return opponents.first { it.uuid == e.key } }
    return opponents.filter { !it.eliminated }.randomOrNull()
}

/**
 * Takes [uuid] out of a team duel: kill credit, their loot held for the killer (Loot/Hardcore), kill rewards, and
 * they become a spectator of the duel until it ends. [leaving]: they're disconnecting (no game-mode change).
 */
internal fun DuelManager.eliminate(duel: Duel, uuid: UUID, reason: EndReason, leaving: Boolean = false) {
    val victim = duel.get(uuid) ?: return
    if (victim.eliminated) return
    victim.eliminated = true
    val killer = killerOf(duel, victim)
    killer?.let { it.kills++ }
    duel.kills += uuid to killer?.uuid
    // Their placed restock boxes come back first, so under Loot the killer gets those too.
    DuelRestocks.collect(server, duel, uuid)[uuid]?.let { items ->
        DuelRestocks.giveBack(uuid, items) { left ->
            if (duel.settings.stakes.takesLoot && killer != null) state().holdLoot(killer.uuid, left)
            else DuelStakes.deliver(server, uuid, left, "from your placed boxes")
        }
    }
    val p = player(uuid)
    if (p != null) {
        clearPearls(p)
        victim.finalHealth = if (reason == EndReason.FORFEIT || reason == EndReason.DISCONNECT) p.health else 0f
        snapshots[uuid] = InventorySnapshot.capture(p, viewersOf(duel), now, victim.pops, victim.finalHealth)
        if (duel.settings.stakes.takesLoot && killer != null) {
            val loot = DuelStakes.collectLoot(p)
            state().holdLoot(killer.uuid, loot)
            p.sendMessage(DuelText.error("${killer.name} gets your ${loot.size} stack${if (loot.size == 1) "" else "s"} after the duel."))
        }
        freeze(p, false)
        p.extinguish()
        p.health = p.maxHealth
        if (!leaving) {
            // Watch the rest of the fight. Saved first, so a crash still puts them back in survival.
            state().setSpectator(uuid, SpectatorReturn(victim.returnPoint, GameMode.SURVIVAL))
            p.changeGameMode(GameMode.SPECTATOR)
            DuelText.title(p, Text.literal("ELIMINATED").formatted(Formatting.RED, Formatting.BOLD),
                Text.literal(if (killer != null) "by ${killer.name} · watching until the end" else "watching until the end").formatted(Formatting.GRAY), stay = 50)
            DuelText.sound(p, SoundEvents.ENTITY_WITHER_DEATH, 1.2f, 0.4f)
        }
    }
    if (killer != null && config.killRewardsEnabled) rewardKill(duel, killer)
    huds[duel]?.onEliminated(victim)

    val how = when (reason) {
        EndReason.FORFEIT -> "gave up"
        EndReason.DISCONNECT -> "left the game"
        EndReason.POPPED_OUT -> "popped out" + (killer?.let { " (${it.name})" } ?: "")
        else -> "was eliminated" + (killer?.let { " by ${it.name}" } ?: "")
    }
    tellDuel(duel, DuelText.prefixed(Text.literal("☠ ${victim.name} $how  ").formatted(Formatting.RED)
        .append(Text.literal("${duel.alive(0).size}").formatted(Formatting.BLUE, Formatting.BOLD))
        .append(Text.literal(" vs ").formatted(Formatting.GRAY))
        .append(Text.literal("${duel.alive(1).size}").formatted(Formatting.RED, Formatting.BOLD))))
}

/** Eliminated players watching their team duel go back to survival (their saved spectator record is cleared). */
internal fun DuelManager.leaveEliminatedSpectating(player: ServerPlayerEntity) {
    if (state().spectators[player.uuid] == null) return
    player.setCameraEntity(player)
    player.changeGameMode(GameMode.SURVIVAL)
    state().clearSpectator(player.uuid)
}

/**
 * A kill in a team duel: the killer's armor gets [DuelConfig.killRepairPercent] of its max durability back, and a share
 * of the golden apples they've eaten this duel (more the bigger their share of their team's damage).
 */
internal fun DuelManager.rewardKill(duel: Duel, killer: Participant) {
    val p = player(killer.uuid) ?: return
    if (killer.eliminated) return
    val repair = config.killRepairPercent.coerceIn(0, 100)
    var repaired = false
    if (repair > 0) {
        for (slot in listOf(EquipmentSlot.HEAD, EquipmentSlot.CHEST,
            EquipmentSlot.LEGS, EquipmentSlot.FEET)) {
            val stack = p.getEquippedStack(slot)
            if (!stack.isDamageable || stack.damage <= 0) continue
            stack.damage = (stack.damage - stack.maxDamage * repair / 100).coerceAtLeast(0)
            repaired = true
        }
    }
    val teamDamage = duel.team(killer.team).sumOf { it.damageDealt.toDouble() }
    val share = if (teamDamage > 0) (killer.damageDealt / teamDamage).coerceIn(0.0, 1.0) else 1.0
    val lo = config.killRefundMinPercent.coerceIn(0, 100)
    val hi = config.killRefundMaxPercent.coerceIn(lo, 100)
    val percent = lo + (hi - lo) * share
    val apples = "minecraft:golden_apple"
    val eaten = killer.eaten[apples] ?: 0
    val refund = (eaten * percent / 100.0).toInt()
    if (refund > 0) {
        killer.eaten[apples] = eaten - refund
        val stack = ItemStack(Items.GOLDEN_APPLE, refund)
        p.inventory.insertStack(stack)
        if (!stack.isEmpty) state().addSpoils(p.uuid, listOf(stack))
        p.currentScreenHandler.sendContentUpdates()
    }
    if (repaired || refund > 0) {
        val parts = listOfNotNull(if (repaired) "armor repaired $repair%" else null,
            if (refund > 0) "+$refund golden apple${if (refund == 1) "" else "s"} back" else null)
        p.sendMessage(DuelText.prefixed(Text.literal("Kill reward: ${parts.joinToString(", ")}").formatted(Formatting.GREEN)), true)
    }
}

/** The last player of a team gets Resistance while outnumbered by at least lastStandMinOpponents. */
internal fun DuelManager.lastStand(duel: Duel) {
    if (!duel.settings.lastStand) return
    for (t in 0..1) {
        val alive = duel.alive(t)
        if (alive.size != 1 || duel.alive(1 - t).size < config.lastStandMinOpponents.coerceAtLeast(1)) continue
        val part = alive[0]
        val p = player(part.uuid) ?: continue
        p.addStatusEffect(StatusEffectInstance(StatusEffects.RESISTANCE,
            50, (config.lastStandResistanceLevel - 1).coerceIn(0, 4), true, false, true))
        if (duel.lastStandTold.add(part.uuid)) {
            p.sendMessage(DuelText.prefixed(Text.literal("Last stand! You get Resistance while you're outnumbered.").formatted(Formatting.GOLD, Formatting.BOLD)))
            DuelText.sound(p, SoundEvents.ITEM_TOTEM_USE, 1.4f, 0.5f)
        }
    }
}

/** Time ran out: more players standing wins, then fewer pops, then more health; otherwise a draw (always for Hardcore). */
internal fun DuelManager.endTeamOnTime(duel: Duel) {
    fun health(t: Int) = duel.alive(t).sumOf { a -> player(a.uuid)?.let { (it.health / it.maxHealth).toDouble() } ?: 0.0 }
    val a = duel.alive(0).size; val b = duel.alive(1).size
    val pa = duel.team(0).sumOf { it.pops }; val pb = duel.team(1).sumOf { it.pops }
    val winner = when {
        a != b -> if (a > b) 0 else 1
        pa != pb -> if (pa < pb) 0 else 1
        health(0) > health(1) -> 0
        health(1) > health(0) -> 1
        else -> null
    }
    endTeamDuel(duel, if (duel.settings.stakes == Stakes.HARDCORE) null else winner, EndReason.TIME_LIMIT)
}

internal fun DuelManager.teamReason(duel: Duel): String {
    val w = duel.winnerTeam
    return when (duel.endReason) {
        EndReason.DEFEATED, EndReason.POPPED_OUT, EndReason.FORFEIT, EndReason.DISCONNECT, EndReason.LEFT_FREEPLAY ->
            if (w != null) "${duel.teamNames(w)} won" else "Draw"
        EndReason.TIME_LIMIT -> when {
            w == null && duel.settings.stakes == Stakes.HARDCORE -> "Time's up: hardcore duels are a draw on time"
            w == null -> "Time's up, dead even"
            else -> "Time's up, ${duel.teamNames(w)} came out ahead"
        }
        EndReason.DOUBLE_KO -> "Both teams fell at once"
        EndReason.VOTE_DRAW -> "Called a draw after a disconnect"
        EndReason.CANCELLED -> "Duel cancelled"
        EndReason.ADMIN -> "Ended by an admin"
        EndReason.SERVER_STOP -> "Server shutting down"
        null -> ""
    }
}

internal fun DuelManager.endTeamDuel(duel: Duel, winnerTeam: Int?, reason: EndReason) {
    if (duel.phase == DuelPhase.ENDING) return
    duel.fightTicks = if (duel.fightStartTick >= 0) now - duel.fightStartTick else 0
    duel.phase = DuelPhase.ENDING
    duel.phaseStartTick = now
    duel.winnerTeam = winnerTeam
    duel.winner = winnerTeam?.let { duel.team(it).first().uuid }
    duel.endReason = reason
    duel.pendingLosers.clear()
    duel.vote = null
    returnRestocks(duel, null)
    duel.participants.forEach { part -> player(part.uuid)?.let(::clearPearls) }

    huds.remove(duel)?.stop()
    val watchers = DuelSpectate.spectatorsOf(duel)
    val viewers = viewersOf(duel)
    for (part in duel.participants) {
        val player = player(part.uuid) ?: continue
        freeze(player, false)
        if (part.eliminated) continue
        part.finalHealth = player.health
        snapshots[part.uuid] = InventorySnapshot.capture(player, viewers, now, part.pops, part.finalHealth)
        if (config.healOnEnd) heal(player)
        if (config.clearEffectsOnEnd) player.clearStatusEffects()
    }

    DuelStats.recordTeam(server, duel)
    val why = teamReason(duel)
    for (part in duel.participants) {
        val player = player(part.uuid) ?: continue
        when (winnerTeam) {
            null -> {
                DuelText.title(player, Text.literal("DRAW").formatted(Formatting.GRAY, Formatting.BOLD), Text.literal(why).formatted(Formatting.GRAY),
                    stay = 50)
                DuelText.sound(player, SoundEvents.BLOCK_NOTE_BLOCK_BASS, 1f)
            }
            part.team -> {
                DuelText.title(player, Text.literal("VICTORY").formatted(Formatting.GOLD, Formatting.BOLD),
                    Text.literal(why).formatted(Formatting.YELLOW), stay = 50)
                DuelText.sound(player, SoundEvents.UI_TOAST_CHALLENGE_COMPLETE, 1f, 0.6f)
            }
            else -> {
                DuelText.title(player, Text.literal("DEFEAT").formatted(Formatting.RED, Formatting.BOLD),
                    Text.literal(why).formatted(Formatting.GRAY), stay = 50)
                DuelText.sound(player, SoundEvents.ENTITY_WITHER_DEATH, 1.2f, 0.4f)
            }
        }
        buildTeamSummary(duel, part.uuid).forEach(player::sendMessage)
    }
    for (watcher in watchers) {
        val headline = winnerTeam?.let { Text.literal("${duel.teamNames(it)} win").formatted(Formatting.GOLD, Formatting.BOLD) }
            ?: Text.literal("DRAW").formatted(Formatting.GRAY, Formatting.BOLD)
        DuelText.title(watcher, headline, Text.literal(why).formatted(Formatting.GRAY), stay = 50)
        buildTeamSummary(duel, watcher.uuid).forEach(watcher::sendMessage)
    }

    applyTeamStakes(duel)
    broadcastTeamResult(duel)
}

internal fun DuelManager.buildTeamSummary(duel: Duel, viewer: UUID): List<Text> {
    val out = ArrayList<Text>()
    out += Text.literal("━━━━━━━━━ Team duel over ━━━━━━━━━").formatted(Formatting.GOLD)
    val w = duel.winnerTeam
    out += if (w == null) Text.literal(" Draw").formatted(Formatting.GRAY, Formatting.BOLD)
        else Text.literal(" Winners: ").formatted(Formatting.GRAY).append(Text.literal(duel.teamNames(w)).formatted(Formatting.GREEN,
            Formatting.BOLD))
    out += Text.literal(" ${teamReason(duel)} · ${DuelText.formatTime(duel.fightTicks)}").formatted(Formatting.DARK_GRAY)
    for (t in 0..1) {
        for (p in duel.team(t)) {
            val killedBy = duel.kills.firstOrNull { it.first == p.uuid }?.second?.let { k -> duel.get(k)?.name }
            val line = Text.literal(" ")
                .append(Text.literal(p.name).formatted(if (t == 0) Formatting.BLUE else Formatting.RED, Formatting.BOLD).styled {
                    it.withClickEvent(ClickEvent.RunCommand("/duel inventory ${p.name}"))
                        .withHoverEvent(HoverEvent.ShowText(Text.literal("See what ${p.name} had left")))
                })
                .append(Text.literal("  ${p.kills} kill${if (p.kills == 1) "" else "s"} · ${p.pops} pop${if (p.pops == 1) "" else "s"} · " +
                    "${p.hits} hits · ${DuelText.hearts(p.damageDealt)} ❤ dealt").formatted(Formatting.GRAY))
            if (p.eliminated) line.append(Text.literal(if (killedBy != null) "  ☠ $killedBy" else "  ☠").formatted(Formatting.DARK_RED))
            out += line
        }
    }
    val me = duel.get(viewer)
    if (me != null) {
        val myKills = duel.kills.count { it.second == viewer }
        if (duel.settings.stakes.takesLoot && myKills > 0) out += Text.literal(" Loot from your kills is yours now.").formatted(Formatting.GREEN)
        if (duel.settings.stakes == Stakes.HARDCORE && me.eliminated && w != null) out += Text.literal(" ☠ You were eliminated in a hardcore duel.").formatted(Formatting.DARK_RED, Formatting.BOLD)
    }
    out += Text.literal(" Click a name to see what they had left.").formatted(Formatting.DARK_GRAY)
    out += Text.literal("━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━").formatted(Formatting.GOLD)
    return out
}

/** Loot from kills (always to the killer), wagers (pairs, pool draft, or refunds on a draw) and hardcore deaths. */
internal fun DuelManager.applyTeamStakes(duel: Duel) {
    for (part in duel.participants) {
        val items = state().takeHeldLoot(part.uuid)
        if (items.isNotEmpty()) DuelStakes.deliver(server, part.uuid, items, "of loot from your kills")
    }
    val w = duel.winnerTeam
    if (duel.settings.wager) {
        when {
            w == null -> refundWagers(duel.participants.map { it.uuid })
            duel.wagerPairs.isEmpty() -> DuelDraft.queue(duel, w)
            else -> for ((x, y) in duel.wagerPairs) {
                val winner = if (duel.get(x)?.team == w) x else y
                DuelStakes.payWagers(server, winner, x, y)
            }
        }
    }
    if (duel.settings.stakes == Stakes.HARDCORE && w != null) {
        for (v in duel.participants.filter { it.eliminated }) {
            val killer = duel.kills.firstOrNull { it.first == v.uuid }?.second?.let { duel.get(it) }
            DuelHardcore.onLost(server, player(v.uuid), v.uuid, killer?.let { player(it.uuid) }, killer?.name ?: duel.teamNames(1 - v.team))
        }
    }
}

internal fun DuelManager.broadcastTeamResult(duel: Duel) {
    if (!DuelStats.counts(duel) || !announced(config.broadcastResults, duel)) return
    val w = duel.winnerTeam
    val size = "${duel.settings.teamSize}v${duel.settings.teamSize}"
    val body = if (w == null) Text.literal("${duel.teamNames(0)} and ${duel.teamNames(1)} drew their $size team duel.").formatted(Formatting.YELLOW)
    else Text.literal(duel.teamNames(w)).formatted(Formatting.GREEN, Formatting.BOLD)
        .append(Text.literal(" defeated ").formatted(Formatting.YELLOW))
        .append(Text.literal(duel.teamNames(1 - w)).formatted(Formatting.RED))
        .append(Text.literal(" in a $size team duel!").formatted(Formatting.YELLOW))
    val details = Text.literal(duel.settings.summary()).formatted(Formatting.GRAY)
        .append(Text.literal("\n" + teamReason(duel)).formatted(Formatting.WHITE))
        .append(Text.literal("\nDuration ${DuelText.formatTime(duel.fightTicks)}").formatted(Formatting.GRAY))
    val text = DuelText.prefixed(body.styled { it.withHoverEvent(HoverEvent.ShowText(details)) })
    server.playerManager.playerList.filter { !duel.has(it.uuid) }.forEach { it.sendMessage(text) }
}

/** A team duelist left mid-fight: they're out, and the rest vote on calling it a draw (the fight pauses). */
internal fun DuelManager.onTeamDisconnect(duel: Duel, player: ServerPlayerEntity) {
    val part = duel.get(player.uuid) ?: return
    part.online = false
    val wasAlive = !part.eliminated
    if (wasAlive) eliminate(duel, player.uuid, EndReason.DISCONNECT, leaving = true)
    // They come back as a normal player (sent home on login), not into the duel.
    duelByPlayer.remove(player.uuid)
    if (!wasAlive || checkTeamWin(duel)) return
    startVote(duel)
}

internal fun DuelManager.startVote(duel: Duel) {
    if (duel.vote != null) return
    val voters = duel.participants.filter { !it.eliminated && it.online }.map { it.uuid }.toSet()
    if (voters.isEmpty()) return
    duel.vote = DrawVote(now + config.drawVoteSeconds.coerceAtLeast(5) * 20, voters)
    voters.forEach { uuid -> player(uuid)?.let { freeze(it, true) } }
    val ask = DuelText.prefixed(Text.literal("A player left. Call it a draw? ").formatted(Formatting.YELLOW, Formatting.BOLD))
        .append(DuelText.button("Vote draw", Formatting.GRAY, "/duel vote draw", "End the duel as a draw (wagers back, loot already won kept)"))
        .append(Text.literal(" "))
        .append(DuelText.button("Keep fighting", Formatting.GREEN, "/duel vote fight", "Carry on"))
    voters.forEach { player(it)?.sendMessage(ask) }
    tellDuel(duel, Text.literal("   The fight is paused for up to ${config.drawVoteSeconds}s while the players vote. More than half must vote draw.").formatted(Formatting.DARK_GRAY))
}

/** `/duel vote draw|fight`. */
fun DuelManager.vote(player: ServerPlayerEntity, draw: Boolean) {
    val duel = duelByPlayer[player.uuid] ?: return player.sendMessage(DuelText.error("You're not in a duel."))
    val vote = duel.vote ?: return player.sendMessage(DuelText.error("There's no vote right now."))
    if (player.uuid !in vote.voters) return player.sendMessage(DuelText.error("Only players still in the fight can vote."))
    vote.draw.remove(player.uuid); vote.fight.remove(player.uuid)
    if (draw) vote.draw += player.uuid else vote.fight += player.uuid
    tellDuel(duel, DuelText.info("${player.name.string} voted ${if (draw) "draw" else "keep fighting"} (${vote.draw.size} draw · ${vote.fight.size} fight)."))
    tickVote(duel, vote)
}

internal fun DuelManager.tickVote(duel: Duel, vote: DrawVote) {
    if (duel.vote !== vote) return
    val voters = vote.voters.filter { v -> player(v) != null && duel.get(v)?.eliminated == false }
    val draws = vote.draw.count { it in voters }
    val fights = vote.fight.count { it in voters }
    when {
        voters.isEmpty() -> resumeFight(duel)
        draws * 2 > voters.size -> endTeamDuel(duel, null, EndReason.VOTE_DRAW)
        fights * 2 >= voters.size || draws + fights >= voters.size || now >= vote.endsTick -> resumeFight(duel)
        (vote.endsTick - now) % 20 == 0 -> voters.forEach {
            player(it)?.sendMessage(Text.literal("⏸ Draw vote: ${(vote.endsTick - now) / 20}s · $draws draw · $fights fight").formatted(Formatting.YELLOW), true)
        }
    }
}

internal fun DuelManager.resumeFight(duel: Duel) {
    duel.vote = null
    duel.participants.filter { !it.eliminated }.forEach { part -> player(part.uuid)?.let { freeze(it, false) } }
    tellDuel(duel, DuelText.info("No draw. Fight on!"))
}
