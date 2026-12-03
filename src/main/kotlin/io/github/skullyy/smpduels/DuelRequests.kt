package io.github.skullyy.smpduels

import io.github.skullyy.smpduels.DuelManager.InventoryLock
import io.github.skullyy.smpduels.arena.ArenaManager
import io.github.skullyy.smpduels.kit.KitManager
import io.github.skullyy.smpduels.kit.KitMaps
import io.github.skullyy.smpduels.kit.KitQueue
import io.github.skullyy.smpduels.model.Duel
import io.github.skullyy.smpduels.model.DuelLocation
import io.github.skullyy.smpduels.model.DuelRequest
import io.github.skullyy.smpduels.model.DuelSettings
import io.github.skullyy.smpduels.model.Matchup
import io.github.skullyy.smpduels.model.Stakes
import io.github.skullyy.smpduels.model.WinCondition
import io.github.skullyy.smpduels.wild.WildManager
import java.util.UUID
import net.minecraft.world.entity.player.Player
import net.minecraft.server.level.ServerPlayer
import net.minecraft.sounds.SoundEvents
import net.minecraft.network.chat.HoverEvent
import net.minecraft.network.chat.Component
import net.minecraft.ChatFormatting

// Challenges from request to teleport: sending, accepting, the Ready Up lobby, and the inventory lock while one is pending.

/** Why [sender] can't challenge [target] right now, or null. A counter-offer skips the target's toggle and the cooldown. */
internal fun DuelManager.requestError(sender: ServerPlayer, target: ServerPlayer, isCounter: Boolean): String? = when {
    sender.uuid == target.uuid -> "You can't duel yourself."
    paused -> "Duels are paused by an admin right now."
    !arenaAvailable() && !WildManager.enabled() -> "Duels aren't set up on this server yet. Ask an admin."
    !isCounter && state().requestsDisabled.contains(target.uuid) -> "${target.name.string} isn't accepting duel requests."
    requests.any { it.sender == sender.uuid && it.target == target.uuid } ->
        "You already have a pending duel request to ${target.name.string}."
    !isCounter && (cooldownUntil[sender.uuid to target.uuid] ?: 0) > now ->
        "Wait ${((cooldownUntil[sender.uuid to target.uuid]!! - now) + 19) / 20}s before challenging ${target.name.string} again."
    else -> eligibilityError(sender, true) ?: eligibilityError(target, false)
}

internal fun DuelManager.arenaEnabled() = config.enabledLocations.any { it.equals("ARENA", ignoreCase = true) }
fun DuelManager.arenaAvailable() = arenaEnabled() && ArenaManager.isReady()

/** Locations players can pick right now, in menu order. */
fun DuelManager.availableLocations(): List<DuelLocation> = buildList {
    if (arenaAvailable()) add(DuelLocation.ARENA)
    if (WildManager.enabled()) add(DuelLocation.WILD)
}

/** Why [location] can't be used right now, or null. */
/** Wild duels: the per-player cooldown after one was called off, and the server-wide caps. */
fun DuelManager.wildLimitError(location: DuelLocation, a: ServerPlayer, b: ServerPlayer?): String? {
    if (location != DuelLocation.WILD) return null
    for (p in listOfNotNull(a, b)) {
        val until = wildCooldownUntil[p.uuid] ?: continue
        if (until > now) return "${if (p === a) "You" else p.name.string} can't start another wild duel for ${(until - now + 19) / 20}s."
    }
    if (WildManager.searchCount() >= config.maxConcurrentWildSearches.coerceAtLeast(1) ||
        WildManager.searchCount() + WildManager.activeCount() >= config.maxConcurrentWildDuels.coerceAtLeast(1)) {
        return "Too many wild duels are running right now. Try again in a minute, or pick the Arena."
    }
    return null
}

fun DuelManager.locationError(location: DuelLocation): String? = when (location) {
    DuelLocation.ARENA -> when {
        !arenaEnabled() -> "Arena duels are disabled on this server."
        !ArenaManager.isReady() -> "The duel arena hasn't been set up yet. Ask an admin, or pick Wild."
        else -> null
    }
    DuelLocation.WILD -> if (WildManager.enabled()) null else "Wild duels are disabled on this server."
    DuelLocation.KIT -> null // checked per kit (KitMaps.unavailableReason)
}

/** `/duel <player>`: open the setup menu, failing fast if the challenge couldn't be sent anyway. */
fun DuelManager.openSetup(sender: ServerPlayer, target: ServerPlayer) {
    requestError(sender, target, false)?.let { return sender.sendSystemMessage(DuelText.error(it)) }
    val defaults = DuelSettings(location = availableLocations().first(), timeLimitMinutes = config.defaultTimeLimitMinutes)
    DuelMenus.openSetup(sender, target.uuid, target.name.string, defaults)
}

fun DuelManager.sendRequest(sender: ServerPlayer, target: ServerPlayer, settings: DuelSettings, counterOf: DuelRequest?) {
    // Only a counter to a request that is still pending counts as one.
    val counter = counterOf?.takeIf { it in requests && it.sender == target.uuid && it.target == sender.uuid }
    if (counterOf != null && counter == null) {
        return sender.sendSystemMessage(DuelText.error("${target.name.string}'s request is no longer pending."))
    }
    requestError(sender, target, counter != null)?.let { return sender.sendSystemMessage(DuelText.error(it)) }
    locationError(settings.location)?.let { return sender.sendSystemMessage(DuelText.error(it)) }
    wildLimitError(settings.location, sender, null)?.let { return sender.sendSystemMessage(DuelText.error(it)) }
    if (settings.winCondition != WinCondition.DEATH && "totem" in settings.bans) {
        return sender.sendSystemMessage(DuelText.error("Totems are banned, so the win condition has to be To the death."))
    }
    if (settings.restocks && (!config.restocksEnabled || settings.kit != null)) {
        return sender.sendSystemMessage(DuelText.error(if (settings.kit != null) "Restocks are for own-inventory duels only." else "Restocks are disabled on this server."))
    }
    if (settings.stakes == Stakes.LOOT && !config.lootEnabled) return sender.sendSystemMessage(DuelText.error("Loot duels are disabled on this server."))
    if (settings.stakes == Stakes.HARDCORE && !DuelHardcore.available(server)) return sender.sendSystemMessage(DuelText.error("Hardcore duels aren't available on this server."))
    settings.kit?.let { kit -> KitMaps.unavailableReason(kit)?.let { return sender.sendSystemMessage(DuelText.error(it)) } }
    if (settings.kit != null && (settings.stakes != Stakes.KEEP || (settings.wager && !config.kitWagersEnabled))) {
        return sender.sendSystemMessage(DuelText.error("Kit duels are always Keep inventories" + if (!config.kitWagersEnabled) ", with no wager." else "."))
    }
    if (settings.wager && !config.wagersEnabled) return sender.sendSystemMessage(DuelText.error("Wagers are disabled on this server."))

    if (counter != null) requests.remove(counter)
    val request = DuelRequest(sender.uuid, sender.name.string, target.uuid, target.name.string, settings, now)
    requests += request
    cooldownUntil[sender.uuid to target.uuid] = now + config.requestCooldownSeconds * 20

    val senderName = sender.name.string
    val headline = if (counter != null) "$senderName sent a counter-offer to your duel!" else "$senderName challenged you to a duel!"
    target.sendSystemMessage(DuelText.prefixed(Component.literal(headline).withStyle(ChatFormatting.YELLOW, ChatFormatting.BOLD)))
    target.sendSystemMessage(
        Component.literal("   " + settings.summary()).withStyle(ChatFormatting.GRAY).withStyle {
            it.withHoverEvent(HoverEvent.ShowText(Component.literal(settings.winCondition.explanation)))
        }
    )
    if (settings.stakes == Stakes.LOOT) {
        target.sendSystemMessage(Component.literal("   ⚠ LOOT DUEL: the loser loses everything they're carrying.").withStyle(ChatFormatting.RED, ChatFormatting.BOLD))
    }
    if (settings.stakes == Stakes.HARDCORE) {
        target.sendSystemMessage(Component.literal("   ☠ HARDCORE DUEL: the loser loses everything they're carrying AND ${DuelHardcore.fate()}.").withStyle(ChatFormatting.DARK_RED, ChatFormatting.BOLD))
    }
    target.sendSystemMessage(Component.literal("   ⚖ " + DuelStats.ratedPreview(server, target, sender)).withStyle(ChatFormatting.DARK_GRAY))
    if (settings.wager) {
        target.sendSystemMessage(Component.literal("   ⚖ Wager: you both put items on a table first. Winner takes both.").withStyle(ChatFormatting.GOLD))
    }
    target.sendSystemMessage(
        Component.literal("   ")
            .append(DuelText.button("✔ Accept", ChatFormatting.GREEN, "/duel accept $senderName", "Accept the duel"))
            .append(Component.literal("  "))
            .append(DuelText.button("👁 View", ChatFormatting.AQUA, "/duel view $senderName", "See the rules and both kits"))
            .append(Component.literal("  "))
            .append(DuelText.button("✖ Decline", ChatFormatting.RED, "/duel decline $senderName", "Decline the duel"))
            .append(Component.literal("  expires in ${config.requestTimeoutSeconds}s").withStyle(ChatFormatting.DARK_GRAY))
    )
    DuelText.sound(target, SoundEvents.NOTE_BLOCK_PLING, 1.5f)

    sender.sendSystemMessage(
        DuelText.info(if (counter != null) "Counter-offer sent to ${target.name.string}. " else "Duel request sent to ${target.name.string}. ")
            .append(DuelText.button("Cancel", ChatFormatting.GRAY, "/duel cancel", "Withdraw your request"))
    )
    sender.sendSystemMessage(Component.literal("   🔒 Your inventory is locked until they answer: no dropping, picking up or containers.").withStyle(ChatFormatting.DARK_GRAY))
    DuelBans.warning(sender, settings, self = true)?.let { sender.sendSystemMessage(Component.literal("   ⚠ $it").withStyle(ChatFormatting.GOLD)) }
    DuelBans.warning(target, settings, self = true)?.let { target.sendSystemMessage(Component.literal("   ⚠ $it").withStyle(ChatFormatting.GOLD)) }
}

/** `/duel view [player]` and the chat [View] button. */
fun DuelManager.viewRequest(target: ServerPlayer, senderName: String?) {
    val request = findIncoming(target, senderName)
        ?: return target.sendSystemMessage(DuelText.error(
            if (senderName == null) "You have no pending duel requests." else "No pending duel request from $senderName."
        ))
    DuelMenus.openRequestView(target, request)
}

fun DuelManager.openCounterOffer(target: ServerPlayer, request: DuelRequest) {
    if (request !in requests) {
        target.closeContainer()
        return target.sendSystemMessage(DuelText.error("${request.senderName}'s request is no longer pending."))
    }
    DuelMenus.openSetup(target, request.sender, request.senderName, request.settings, counterOf = request)
}

fun DuelManager.secondsUntilExpiry(request: DuelRequest): Int =
    ((request.createdTick + config.requestTimeoutSeconds * 20 - now + 19) / 20).coerceAtLeast(0)

internal fun DuelManager.findIncoming(target: ServerPlayer, senderName: String?): DuelRequest? =
    requests.filter { it.target == target.uuid }
        .filter { senderName == null || it.senderName.equals(senderName, ignoreCase = true) }
        .maxByOrNull { it.createdTick }

fun DuelManager.accept(target: ServerPlayer, senderName: String?, confirmed: Boolean = false, hardcoreConfirmed: Boolean = false) {
    val request = findIncoming(target, senderName)
        ?: return target.sendSystemMessage(DuelText.error(
            if (senderName == null) "You have no pending duel requests." else "No pending duel request from $senderName."
        ))
    val sender = player(request.sender)
    if (sender == null) {
        requests.remove(request)
        return target.sendSystemMessage(DuelText.error("${request.senderName} is no longer online."))
    }

    // Keep the request when the problem is temporary, so they can click Accept again.
    val temporary = when {
        paused -> "Duels are paused by an admin right now."
        request.settings.stakes == Stakes.HARDCORE && !DuelHardcore.available(server) -> "Hardcore duels aren't available on this server."
        request.settings.kit != null && KitMaps.unavailableReason(request.settings.kit) != null -> KitMaps.unavailableReason(request.settings.kit)
        locationError(request.settings.location) != null -> locationError(request.settings.location)
        else -> eligibilityError(target, true) ?: eligibilityError(sender, false)
            ?: wildLimitError(request.settings.location, target, sender)
    }
    if (temporary != null) return target.sendSystemMessage(DuelText.error(temporary))

    if (request.settings.stakes.takesLoot && !confirmed) {
        target.sendSystemMessage(
            DuelText.prefixed(Component.literal("This is a ${if (request.settings.stakes == Stakes.HARDCORE) "HARDCORE" else "LOOT"} duel: " +
                "if you lose, ${request.senderName} takes everything you're carrying. ").withStyle(ChatFormatting.RED))
                .append(DuelText.button("Confirm accept", ChatFormatting.RED, "/duel accept ${request.senderName} confirm", "Accept the duel"))
        )
        return
    }
    if (request.settings.stakes == Stakes.HARDCORE && !hardcoreConfirmed) {
        target.sendSystemMessage(
            DuelText.prefixed(Component.literal("☠ Last warning: if you lose, you ${DuelHardcore.fateForYou()}. ").withStyle(ChatFormatting.DARK_RED,
                ChatFormatting.BOLD))
                .append(DuelText.button("I understand, accept", ChatFormatting.DARK_RED, "/duel accept ${request.senderName} hardcore",
                    "Accept the hardcore duel"))
        )
        return
    }

    requests.remove(request)
    dropRequestsInvolving(request.sender, "${request.senderName} is starting another duel")
    dropRequestsInvolving(request.target, "${request.targetName} is starting another duel")
    // Arena taken (or others already waiting): join the queue. The lobby starts when it's their turn.
    // Wild duels never wait: each gets its own spot.
    startMatchup(Matchup.of(request))
}

/** Everyone agreed (1v1 accept, or every team member accepted): queue for the arena or open the lobby. */
fun DuelManager.startMatchup(matchup: Matchup, kitSlot: KitMaps.Slot? = null) {
    // Arena taken (or others already waiting): join the queue. The lobby starts when it's their turn.
    // Wild and kit duels never wait: each gets its own spot / map copy.
    if (matchup.settings.location == DuelLocation.ARENA && (isArenaBusy() || DuelQueue.size() > 0)) return DuelQueue.join(matchup)
    beginLobby(matchup, kitSlot)
}

/** The queue says it's this matchup's turn (everyone online and eligible, arena free). */
fun DuelManager.startFromQueue(matchup: Matchup) {
    if (matchup.settings.location == DuelLocation.ARENA && isArenaBusy()) return DuelQueue.join(matchup)
    beginLobby(matchup)
}

/** Can this queued matchup switch to a wild duel right now? Null if yes. */
fun DuelManager.wildSwitchError(matchup: Matchup): String? {
    val a = player(matchup.leader.uuid) ?: return "${matchup.leader.name} is offline."
    return wildLimitError(DuelLocation.WILD, a, null)
}

/** Everyone queued agreed to stop waiting for the arena and fight in the wild instead. */
fun DuelManager.switchQueuedToWild(matchup: Matchup) {
    beginLobby(matchup.withSettings(matchup.settings.copy(location = DuelLocation.WILD)))
}

/** Side of the square border for a wild duel with [teamSize] players per team. */
fun DuelManager.wildBorderSize(teamSize: Int): Int =
    if (teamSize > 1) config.teamWildBorderBase + config.teamWildBorderPerPlayer * teamSize else config.wildBorderSize

internal fun DuelManager.beginLobby(matchup: Matchup, givenSlot: KitMaps.Slot? = null) {
    matchup.uuids.forEach(DuelSpectate::stopIfSpectating)
    // Kit duels: take a copy of a kit map now; it gets ready while everyone is in Ready Up.
    val kit = matchup.settings.kit
    val slot = if (kit != null) givenSlot ?: KitMaps.reserve(kit) else null
    if (kit != null && slot == null) {
        val msg = DuelText.error(KitMaps.unavailableReason(kit) ?: "Every copy of the ${KitManager.name(kit)} maps is in use right now. Try again in a moment.")
        matchup.uuids.mapNotNull(::player).forEach { it.sendSystemMessage(msg) }
        return
    }
    val lobby = DuelLobby(matchup, server, now)
    lobby.kitSlot = slot
    slot?.let(KitMaps::holdForLobby)
    lobbies += lobby
    matchup.uuids.forEach { lobbyByPlayer[it] = lobby }
    if (matchup.settings.location == DuelLocation.WILD) {
        lobby.search = WildManager.startSearch(matchup.uuids.toSet(), wildBorderSize(matchup.settings.teamSize))
    }
    lobby.start()
}

// Ready Up lobby (wager table)

/** Both players clicked Ready in the Ready Up menu: re-check and teleport. */
fun DuelManager.startFromLobby(lobby: DuelLobby) {
    if (lobby !in lobbies) return
    val matchup = lobby.matchup
    val players = matchup.uuids.map { player(it) ?: return cancelLobby(lobby, "${matchup.nameOf(it)} left", blame = listOf(it)) }

    // Kit: the map copy may still be pasting. Wait in LOCATING; tick() calls back.
    val kitSlot = lobby.kitSlot
    if (matchup.settings.kit != null) {
        if (kitSlot == null) return cancelLobby(lobby, "no kit map was reserved", serverFault = true)
        if (!kitSlot.ready) {
            if (lobby.stage != DuelLobby.Stage.LOCATING) lobby.startLocating()
            return
        }
    }
    // Wild: the spot may still be loading. Wait in LOCATING (inventories stay locked and watched); tick() calls back.
    val search = lobby.search
    if (matchup.settings.location == DuelLocation.WILD) {
        if (search == null) return cancelLobby(lobby, "no wild spot search was running", serverFault = true)
        search.failed?.let { return cancelLobby(lobby, it, serverFault = true) }
        if (search.site == null) {
            if (lobby.stage != DuelLobby.Stage.LOCATING) lobby.startLocating()
            return
        }
    }

    lobby.closeAll()
    // Re-check right before teleporting (combat, game mode, etc. may have changed during the lobby).
    val problem = players.firstNotNullOfOrNull { eligibilityErrorIgnoringLobby(it, false) }
    removeLobby(lobby)
    if (problem != null) {
        lobby.notifyAll(DuelText.error("Duel cancelled: $problem"))
        refundWagers(matchup.uuids)
        if (search != null) wildCooldown(*matchup.uuids.toTypedArray())
        WildManager.release(search)
        KitMaps.unholdForLobby(kitSlot)
        KitMaps.release(kitSlot)
        return
    }
    startDuel(matchup, players, search, lobby.wagerPairs, kitSlot)
}

/**
 * Calls off a lobby and returns every wager. [serverFault]: the server couldn't do its part (no wild spot ready), so
 * nobody gets the wild cooldown. [blame]: who caused it (quick duels: they wait, everyone else is requeued).
 */
fun DuelManager.cancelLobby(lobby: DuelLobby, reason: String, serverFault: Boolean = false, blame: Collection<UUID> = emptyList()) {
    if (lobby !in lobbies) return
    removeLobby(lobby)
    if (lobby.search != null && !serverFault) wildCooldown(*lobby.members.toTypedArray())
    WildManager.release(lobby.search)
    KitMaps.unholdForLobby(lobby.kitSlot)
    KitMaps.release(lobby.kitSlot)
    lobby.closeAll()
    lobby.refundTables()
    // Wagers already locked into escrow (after the wager table, during Ready Up) go back too.
    refundWagers(lobby.members)
    lobby.notifyAll(DuelText.error("Duel cancelled: $reason."))
    lobby.allPlayers().forEach { DuelText.sound(it, SoundEvents.NOTE_BLOCK_BASS, 0.6f) }
    if (lobby.matchup.quick) DuelQuick.onLobbyCancelled(lobby.matchup, blame, serverFault)
    if (lobby.matchup.kitQueue != null) KitQueue.onLobbyCancelled(lobby.matchup, blame, serverFault)
}

/** A wild duel was called off before the fight: both wait before another (each search can generate chunks). */
internal fun DuelManager.wildCooldown(vararg players: UUID) {
    val until = now + config.wildCancelCooldownSeconds.coerceAtLeast(0) * 20
    players.forEach { wildCooldownUntil[it] = until }
}

internal fun DuelManager.removeLobby(lobby: DuelLobby) {
    lobbies.remove(lobby)
    lobby.members.forEach { lobbyByPlayer.remove(it) }
}

internal fun DuelManager.refundWagers(players: Collection<UUID>) = players.forEach { DuelStakes.refundEscrow(server, it) }

internal fun DuelManager.eligibilityErrorIgnoringLobby(player: ServerPlayer, self: Boolean): String? {
    val lobby = lobbyByPlayer.remove(player.uuid)
    try {
        return eligibilityError(player, self)
    } finally {
        if (lobby != null) lobbyByPlayer[player.uuid] = lobby
    }
}

/**
 * From sending a challenge until the fight starts, a player's items may not enter or leave their inventory
 * (except onto the wager table). Rearranging, eating and fighting are fine.
 */
fun DuelManager.inventoryLock(uuid: UUID): InventoryLock? {
    lobbyByPlayer[uuid]?.let { return if (it.stage == DuelLobby.Stage.READY) InventoryLock.READY_UP else InventoryLock.WAGER }
    if (requests.any { it.sender == uuid } || DuelTeams.isReserved(uuid)) return InventoryLock.PENDING_REQUEST
    return null
}

/** Tells a locked player why something was blocked, at most every 2 seconds. */
fun DuelManager.lockNotice(player: ServerPlayer, what: String) {
    val last = lockNoticeAt[player.uuid]
    if (last != null && now - last < 40) return
    lockNoticeAt[player.uuid] = now
    when (inventoryLock(player.uuid)) {
        InventoryLock.PENDING_REQUEST -> player.sendSystemMessage(
            DuelText.error("🔒 $what: your inventory is locked while your duel request is pending. ")
                .append(DuelText.button("Cancel request", ChatFormatting.GRAY, "/duel cancel", "Withdraw your request and unlock"))
        )
        InventoryLock.WAGER, InventoryLock.READY_UP -> player.sendSystemMessage(DuelText.error("🔒 $what: your inventory is locked while setting up the duel."), true)
        null -> {}
    }
}

/** From the drop mixin. Returns true if the drop must be blocked. Dropping during Ready Up cancels the duel. */
fun DuelManager.onDropAttempt(player: ServerPlayer): Boolean {
    when (inventoryLock(player.uuid) ?: return false) {
        InventoryLock.READY_UP -> lobbyByPlayer[player.uuid]?.let { cancelLobby(it, "${player.name.string} tried to drop an item", blame = listOf(player.uuid)) }
        else -> lockNotice(player, "Can't drop items")
    }
    return true
}

/** From the pickup mixins. Pickups are blocked rather than cancelling, so nobody can cancel your duel by throwing items at you. */
fun DuelManager.blocksPickup(player: Player): Boolean = player is ServerPlayer && inventoryLock(player.uuid) != null

fun DuelManager.decline(target: ServerPlayer, senderName: String?) {
    val request = findIncoming(target, senderName)
        ?: return target.sendSystemMessage(DuelText.error("You have no pending duel requests to decline."))
    requests.remove(request)
    target.sendSystemMessage(DuelText.info("Declined ${request.senderName}'s duel request."))
    player(request.sender)?.sendSystemMessage(DuelText.error("${target.name.string} declined your duel request."))
}

fun DuelManager.cancelOutgoing(sender: ServerPlayer) {
    if (DuelTeams.cancel(sender)) return
    val mine = requests.filter { it.sender == sender.uuid }
    if (mine.isEmpty()) return sender.sendSystemMessage(DuelText.error("You have no outgoing duel requests."))
    requests.removeAll(mine.toSet())
    mine.forEach { player(it.target)?.sendSystemMessage(DuelText.info("${sender.name.string} withdrew their duel request.")) }
    sender.sendSystemMessage(DuelText.info("Duel request withdrawn."))
}

fun DuelManager.toggleRequests(player: ServerPlayer) {
    val enabled = state().toggleRequests(player.uuid)
    player.sendSystemMessage(DuelText.info(if (enabled) "You will now receive duel requests." else "You will no longer receive duel requests."))
}

/** Drops every request involving [uuid], telling the other side why. */
fun DuelManager.dropRequestsInvolving(uuid: UUID, reason: String) {
    val affected = requests.filter { it.sender == uuid || it.target == uuid }
    requests.removeAll(affected.toSet())
    for (r in affected) {
        val otherId = if (r.sender == uuid) r.target else r.sender
        val name = if (r.sender == uuid) r.senderName else r.targetName
        player(otherId)?.sendSystemMessage(DuelText.info("Duel request with $name cancelled: $reason."))
    }
}
