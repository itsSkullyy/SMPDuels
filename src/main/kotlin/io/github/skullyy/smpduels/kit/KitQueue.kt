package io.github.skullyy.smpduels.kit

import eu.pb4.sgui.api.elements.GuiElementBuilder
import eu.pb4.sgui.api.gui.SimpleGui
import io.github.skullyy.smpduels.DuelBans
import io.github.skullyy.smpduels.DuelManager
import io.github.skullyy.smpduels.DuelRanked
import io.github.skullyy.smpduels.DuelText
import io.github.skullyy.smpduels.Duels
import io.github.skullyy.smpduels.Ladder
import io.github.skullyy.smpduels.data.DuelSavedState
import io.github.skullyy.smpduels.model.DuelLocation
import io.github.skullyy.smpduels.model.DuelSettings
import io.github.skullyy.smpduels.model.Matchup
import io.github.skullyy.smpduels.model.Member
import io.github.skullyy.smpduels.model.Stakes
import io.github.skullyy.smpduels.model.WinCondition
import io.github.skullyy.smpduels.startMatchup
import java.util.UUID
import kotlin.math.abs
import net.minecraft.entity.boss.BossBar
import net.minecraft.entity.boss.ServerBossBar
import net.minecraft.item.Items
import net.minecraft.screen.ScreenHandlerType
import net.minecraft.server.MinecraftServer
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.sound.SoundEvents
import net.minecraft.text.Text
import net.minecraft.util.Formatting

/**
 * The kit queues: per kit, a Ranked queue (real matchmaking on the kit's hidden rating) and an Unranked queue
 * (first come, first served, never changes tiers). `/duel kits` is the menu for all of it.
 *
 * Ranked: the allowed rating gap starts at [DuelConfig.kitRankedStartWindow] and widens by [DuelConfig.kitRankedWidenPer10s]
 * every 10 seconds of waiting. Two players already rated against each other today are skipped, until both have waited
 * [DuelConfig.kitRankedUnratedAfterSeconds] (then they're matched anyway, unrated).
 */
object KitQueue {
    private class Entry(val uuid: UUID, val kit: String, val ranked: Boolean, var joinedTick: Int) {
        val bar = ServerBossBar(Text.empty(), BossBar.Color.PURPLE, BossBar.Style.PROGRESS)
    }

    private lateinit var server: MinecraftServer
    private val config get() = Duels.config
    private val now get() = server.ticks
    private val entries = ArrayList<Entry>()

    fun init(server: MinecraftServer) {
        this.server = server
        entries.forEach { it.bar.clearPlayers() }
        entries.clear()
    }

    private fun player(uuid: UUID) = server.playerManager.getPlayer(uuid)
    fun isQueued(uuid: UUID): Boolean = this::server.isInitialized && entries.any { it.uuid == uuid }
    fun count(kit: String, ranked: Boolean) = entries.count { it.kit == kit && it.ranked == ranked }

    fun settings(kit: String, ranked: Boolean) = DuelSettings(
        location = DuelLocation.KIT,
        winCondition = WinCondition.byId(config.kitQueueWinCondition) ?: WinCondition.DEATH,
        stakes = Stakes.KEEP,
        wager = false,
        timeLimitMinutes = config.kitQueueTimeLimitMinutes.coerceAtLeast(0),
        allowSpectators = true,
        kit = kit,
        unrated = !ranked,
        rounds = config.kitQueueRounds.coerceIn(1, DuelSettings.MAX_ROUNDS),
    )

    private fun ladder(kit: String) = Ladder.byId(kit) ?: Ladder.OVERALL

    private fun rating(uuid: UUID, kit: String): Double {
        val stats = DuelSavedState.get(server).stats[uuid] ?: return 1500.0
        return DuelRanked.peek(stats, ladder(kit))?.mu ?: 1500.0
    }

    fun join(player: ServerPlayerEntity, kit: String, ranked: Boolean) {
        val problem = when {
            !config.kitsEnabled -> "Kits are disabled on this server."
            kit !in KitManager.ids() -> "Unknown kit. Kits: ${KitManager.ids().joinToString()}"
            DuelManager.paused -> "Duels are paused by an admin right now."
            else -> KitMaps.unavailableReason(kit)
        }
        if (problem != null) return player.sendMessage(DuelText.error(problem))
        entries.firstOrNull { it.uuid == player.uuid }?.let { remove(it) }
        DuelManager.ineligibleReason(player, false)?.let { return player.sendMessage(DuelText.error("You can't duel right now: $it.")) }
        val e = Entry(player.uuid, kit, ranked, now)
        entries += e
        e.bar.addPlayer(player)
        refreshBars()
        player.sendMessage(DuelText.prefixed(Text.literal("You're in the ${KitManager.name(kit)} ${if (ranked) "ranked" else "unranked"} queue. ").formatted(Formatting.LIGHT_PURPLE, Formatting.BOLD))
            .append(DuelText.button("Leave", Formatting.RED, "/duel leave", "Leave the queue")))
        player.sendMessage(Text.literal("   You can keep playing; your items are kept safe while you fight with the kit.").formatted(Formatting.DARK_GRAY))
        DuelText.sound(player, SoundEvents.BLOCK_NOTE_BLOCK_CHIME, 1.2f)
        match()
    }

    fun leave(player: ServerPlayerEntity) {
        val e = entries.firstOrNull { it.uuid == player.uuid } ?: return player.sendMessage(DuelText.error("You're not in a kit queue."))
        remove(e)
        player.sendMessage(DuelText.info("You left the ${KitManager.name(e.kit)} queue."))
    }

    private fun remove(e: Entry) {
        entries.remove(e)
        e.bar.clearPlayers()
    }

    private fun window(e: Entry): Double =
        config.kitRankedStartWindow + config.kitRankedWidenPer10s * ((now - e.joinedTick) / 200).toDouble()

    private fun refreshBars() {
        for (e in entries) {
            val waited = DuelText.formatTime(now - e.joinedTick)
            val extra = if (e.ranked) " · looking within ±${window(e).toInt()}" else ""
            e.bar.name = Text.literal("⚔ ${KitManager.name(e.kit)} · ${if (e.ranked) "Ranked" else "Unranked"} · $waited$extra · " +
                "${count(e.kit, e.ranked)} queued").formatted(Formatting.LIGHT_PURPLE)
            e.bar.percent = 1f
        }
    }

    private fun match() {
        if (DuelManager.paused) return
        for (kit in KitManager.ids()) for (ranked in listOf(true, false)) {
            val ready = entries.filter { e ->
                e.kit == kit && e.ranked == ranked && player(e.uuid)?.let { DuelManager.ineligibleReason(it, true) == null } == true
            }
            if (ready.size < 2) continue
            val pair = if (!ranked) ready[0] to ready[1] else bestRankedPair(kit, ready) ?: continue
            val slot = KitMaps.reserve(kit) ?: continue // every map copy busy: try again next second
            val a = player(pair.first.uuid) ?: run { KitMaps.release(slot); continue }
            val b = player(pair.second.uuid) ?: run { KitMaps.release(slot); continue }
            remove(pair.first)
            remove(pair.second)
            val sameDay = ranked && DuelRanked.pairCooldownMs(server, a.uuid, b.uuid) > 0
            for (p in listOf(a, b)) {
                val other = if (p === a) b else a
                DuelText.title(p, Text.literal("Opponent found!").formatted(Formatting.GOLD, Formatting.BOLD),
                    Text.literal("${KitManager.name(kit)} vs ${other.name.string}").formatted(Formatting.YELLOW), stay = 30)
                DuelText.sound(p, SoundEvents.BLOCK_NOTE_BLOCK_PLING, 1.6f)
                if (sameDay) p.sendMessage(DuelText.info("You two already had a rated duel today, so this one is unrated."))
            }
            val matchup = Matchup(listOf(Member(a.uuid, a.name.string, 0), Member(b.uuid, b.name.string, 1)), settings(kit, ranked), now,
                kitQueue = "$kit:${if (ranked) "ranked" else "unranked"}")
            DuelManager.startMatchup(matchup, slot)
        }
    }

    /** The closest-rated pair whose windows overlap; pairs rated together today wait unratedAfter first. */
    private fun bestRankedPair(kit: String, ready: List<Entry>): Pair<Entry, Entry>? {
        var best: Pair<Entry, Entry>? = null
        var bestGap = Double.MAX_VALUE
        val unratedAfter = config.kitRankedUnratedAfterSeconds * 20
        for (i in ready.indices) for (j in i + 1 until ready.size) {
            val x = ready[i]; val y = ready[j]
            val gap = abs(rating(x.uuid, kit) - rating(y.uuid, kit))
            if (gap > maxOf(window(x), window(y))) continue
            if (DuelRanked.pairCooldownMs(server, x.uuid, y.uuid) > 0 &&
                (now - x.joinedTick < unratedAfter || now - y.joinedTick < unratedAfter)) continue
            if (gap < bestGap) { best = x to y; bestGap = gap }
        }
        return best
    }

    /** A queue match's Ready Up was called off: whoever caused it leaves the queue, the other goes back to the front. */
    fun onLobbyCancelled(matchup: Matchup, blame: Collection<UUID>, serverFault: Boolean) {
        val (kit, mode) = matchup.kitQueue?.split(":")?.let { it[0] to it.getOrElse(1) { "ranked" } } ?: return
        for (m in matchup.members) {
            val p = player(m.uuid) ?: continue
            if (!serverFault && m.uuid in blame) continue
            if (isQueued(m.uuid)) continue
            val e = Entry(m.uuid, kit, mode == "ranked", now - 20 * 60)
            entries.add(0, e)
            e.bar.addPlayer(p)
            p.sendMessage(DuelText.info("You're back at the front of the ${KitManager.name(kit)} queue. ")
                .append(DuelText.button("Leave", Formatting.RED, "/duel leave", "Leave the queue")))
        }
        refreshBars()
    }

    fun onDisconnect(player: ServerPlayerEntity) {
        entries.firstOrNull { it.uuid == player.uuid }?.let(::remove)
    }

    fun tick() {
        if (!this::server.isInitialized || entries.isEmpty() || now % 20 != 0) return
        entries.filter { player(it.uuid) == null }.forEach(::remove)
        refreshBars()
        match()
    }

    // /duel kits

    fun openMenu(player: ServerPlayerEntity) {
        if (!config.kitsEnabled || KitManager.ids().isEmpty()) return player.sendMessage(DuelText.error("Kits are disabled on this server."))
        val gui = SimpleGui(ScreenHandlerType.GENERIC_9X5, player, false)
        gui.title = Text.literal("Kit duels")
        lateinit var render: () -> Unit
        render = {
            for (i in 0 until gui.size) gui.setSlot(i, GuiElementBuilder(Items.GRAY_STAINED_GLASS_PANE).hideTooltip())
            val stats = DuelSavedState.get(server).stats[player.uuid]
            KitManager.ids().take(4).forEachIndexed { row, kit ->
                val base = row * 9
                val tier = stats?.let { DuelRanked.displayTier(DuelRanked.peek(it, ladder(kit))) }
                val games = stats?.let { DuelRanked.peek(it, ladder(kit))?.games } ?: 0
                val unavailable = KitMaps.unavailableReason(kit)
                gui.setSlot(base, GuiElementBuilder(KitManager.icon(kit))
                    .setName(Text.literal(KitManager.name(kit)).formatted(Formatting.GOLD, Formatting.BOLD))
                    .addLoreLine(if (tier != null) Text.literal("Your tier: ").formatted(Formatting.GRAY).append(tier.text())
                        else Text.literal("Unranked ($games/${config.placementMatches} placement duels)").formatted(Formatting.DARK_GRAY))
                    .addLoreLine(Text.literal("${count(kit, true)} in ranked · ${count(kit, false)} in unranked").formatted(Formatting.GRAY))
                    .apply { if (unavailable != null) addLoreLine(Text.literal(unavailable).formatted(Formatting.RED)) })
                val queued = entries.firstOrNull { it.uuid == player.uuid }
                fun queueButton(slot: Int, ranked: Boolean) {
                    val here = queued != null && queued.kit == kit && queued.ranked == ranked
                    val item = GuiElementBuilder(if (ranked) Items.DIAMOND else Items.IRON_INGOT)
                        .setName(Text.literal(if (here) "In queue ✔ (click to leave)" else if (ranked) "Ranked queue" else "Unranked queue")
                            .formatted(if (ranked) Formatting.AQUA else Formatting.WHITE, Formatting.BOLD))
                        .addLoreLine(Text.literal(if (ranked) "Matched by your ${KitManager.name(kit)} rating; changes tiers." else "First come, first served; never changes tiers.").formatted(Formatting.GRAY))
                        .addLoreLine(Text.literal("${count(kit, ranked)} waiting").formatted(Formatting.DARK_GRAY))
                    if (here) item.glow()
                    item.setCallback { _, _, _ ->
                        if (here) leave(player) else join(player, kit, ranked)
                        DuelText.sound(player, SoundEvents.UI_BUTTON_CLICK, 1.2f, 0.4f)
                        render()
                    }
                    gui.setSlot(slot, item)
                }
                queueButton(base + 2, true)
                queueButton(base + 3, false)
                gui.setSlot(base + 6, GuiElementBuilder(Items.CHEST).setName(Text.literal("Preview kit").formatted(Formatting.YELLOW))
                    .setCallback { _, _, _ -> KitManager.preview(player, kit) { render(); gui.open() } })
                gui.setSlot(base + 7, GuiElementBuilder(Items.ANVIL).setName(Text.literal("Edit layout").formatted(Formatting.YELLOW))
                    .addLoreLine(Text.literal("Arrange where each item goes.").formatted(Formatting.GRAY))
                    .setCallback { _, _, _ -> KitManager.openEditor(player, kit) { render(); gui.open() } })
            }
            gui.setSlot(40, GuiElementBuilder(Items.BOOK).setName(Text.literal("Kit duels").formatted(Formatting.WHITE, Formatting.BOLD))
                .addLoreLine(Text.literal("Fight with a preset kit on a small map.").formatted(Formatting.GRAY))
                .addLoreLine(Text.literal("Your own items are saved and given back").formatted(Formatting.GRAY))
                .addLoreLine(Text.literal("after the match, even after a crash.").formatted(Formatting.GRAY))
                .addLoreLine(Text.literal("Challenge someone directly: /duel <player>,").formatted(Formatting.DARK_GRAY))
                .addLoreLine(Text.literal("then pick a kit with the Kit button.").formatted(Formatting.DARK_GRAY)))
            gui.setSlot(44, GuiElementBuilder(Items.BARRIER).setName(Text.literal("Close").formatted(Formatting.RED)).setCallback { _, _, _ -> gui.close() })
        }
        render()
        gui.open()
    }

    /** Ladder of a kit duel (sword/axe/uhc have their own; any other kit counts on Overall only). */
    fun ladderOf(kit: String?): Ladder? = kit?.let { Ladder.byId(it) }
}
