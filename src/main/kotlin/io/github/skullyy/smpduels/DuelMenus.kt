package io.github.skullyy.smpduels

import eu.pb4.sgui.api.ClickType
import eu.pb4.sgui.api.elements.GuiElementBuilder
import eu.pb4.sgui.api.gui.SimpleGui
import io.github.skullyy.smpduels.kit.KitManager
import io.github.skullyy.smpduels.kit.KitMaps
import io.github.skullyy.smpduels.model.DuelLocation
import io.github.skullyy.smpduels.model.DuelRequest
import io.github.skullyy.smpduels.model.DuelSettings
import io.github.skullyy.smpduels.model.Stakes
import io.github.skullyy.smpduels.model.WinCondition
import java.util.UUID
import net.minecraft.entity.EquipmentSlot
import net.minecraft.item.Item
import net.minecraft.item.ItemStack
import net.minecraft.item.Items
import net.minecraft.registry.Registries
import net.minecraft.screen.ScreenHandlerType
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.sound.SoundEvents
import net.minecraft.text.Text
import net.minecraft.util.Formatting
import net.minecraft.util.Identifier

/**
 * Chest menus for setting up and answering duels. Layout (5 rows):
 *
 *   row 0  first kit   [head] [helmet] [chest] [legs] [boots] [offhand] [main hand] [ ] [full inventory]
 *   row 1  second kit  (same)
 *   row 2  divider
 *   row 3  settings    [location] [ ] [win condition] [ ] [time limit] [ ] [stakes] [ ] [wager]
 *   row 4  actions     cancel/decline · counter-offer · summary · send/accept
 *
 * Everything is display-only (SGUI elements can't be taken), so no item can leave a player's inventory through these menus.
 */
object DuelMenus {

    private const val KIT_ROW_1 = 0
    private const val KIT_ROW_2 = 9
    private const val SETTINGS_ROW = 27
    private const val ACTION_ROW = 36

    // Setup (challenger)

    /**
     * Challenger's menu. [counterOf] is set when the player is answering someone's request with changed rules;
     * sending then replaces that request.
     */
    fun openSetup(sender: ServerPlayerEntity, targetId: UUID, targetName: String, initial: DuelSettings, counterOf: DuelRequest? = null) {
        val gui = SimpleGui(ScreenHandlerType.GENERIC_9X5, sender, false)
        gui.title = Text.literal(if (counterOf != null) "Counter-offer to $targetName" else "Duel $targetName")
        var settings = initial
        var sendArmed = false

        lateinit var render: () -> Unit
        val reopen = { render(); gui.open(); Unit }
        render = {
            fill(gui)
            kitRow(gui, KIT_ROW_1, sender, "Your kit", sender, reopen)
            val target = DuelManager.player(targetId)
            if (target != null) kitRow(gui, KIT_ROW_2, target, "$targetName's kit", sender, reopen)
            else offlineRow(gui, KIT_ROW_2, targetName)
            settingsRow(gui, settings, onChange = { changed ->
                settings = changed
                sendArmed = false
                DuelText.sound(sender, SoundEvents.UI_BUTTON_CLICK, 1.2f, 0.4f)
                render()
            })

            gui.setSlot(ACTION_ROW, GuiElementBuilder(Items.RED_CONCRETE)
                .setName(Text.literal("Cancel").formatted(Formatting.RED, Formatting.BOLD))
                .setCallback { _, _, _ -> gui.close() })
            gui.setSlot(ACTION_ROW + 4, summaryItem(settings, null, target?.let { ratedLine(sender, it) }))
            if (counterOf == null && Duels.config.teamDuelsEnabled) {
                gui.setSlot(ACTION_ROW + 7, GuiElementBuilder(Items.BLUE_BANNER)
                    .setName(Text.literal("Make it a team duel ▶").formatted(Formatting.BLUE, Formatting.BOLD))
                    .addLoreLine(Text.literal("2v2 or 3v3 with $targetName on the other team.").formatted(Formatting.GRAY))
                    .addLoreLine(Text.literal("Keeps the rules you've picked.").formatted(Formatting.DARK_GRAY))
                    .setCallback { _, _, _ -> DuelTeams.openSetup(sender, DuelManager.player(targetId), settings.copy(teamSize = 2)) })
            }
            val hardcore = settings.stakes == Stakes.HARDCORE
            val send = if (hardcore && sendArmed) {
                GuiElementBuilder(Items.RED_CONCRETE)
                    .setName(Text.literal("Click again to send").formatted(Formatting.DARK_RED, Formatting.BOLD))
                    .addLoreLine(Text.literal("☠ HARDCORE: the loser ${DuelHardcore.fate()}.").formatted(Formatting.RED))
                    .addLoreLine(Text.literal("That could be you.").formatted(Formatting.RED))
                    .glow()
            } else {
                GuiElementBuilder(Items.LIME_CONCRETE)
                    .setName(Text.literal(if (counterOf != null) "Send counter-offer" else "Send challenge").formatted(Formatting.GREEN,
                        Formatting.BOLD))
                    .addLoreLine(Text.literal("$targetName gets a request in chat").formatted(Formatting.GRAY))
                    .addLoreLine(Text.literal("and can view these rules before accepting.").formatted(Formatting.GRAY))
                    .apply { if (hardcore) addLoreLine(Text.literal("☠ Hardcore: you'll be asked to confirm.").formatted(Formatting.RED)) }
            }
            gui.setSlot(ACTION_ROW + 8, send
                .setCallback { _, _, _ ->
                    if (hardcore && !sendArmed) {
                        sendArmed = true
                        DuelText.sound(sender, SoundEvents.BLOCK_NOTE_BLOCK_BASS, 1.4f, 0.6f)
                        render()
                        return@setCallback
                    }
                    gui.close()
                    val target = DuelManager.player(targetId)
                    if (target == null) {
                        sender.sendMessage(DuelText.error("$targetName is no longer online."))
                    } else {
                        DuelManager.sendRequest(sender, target, settings, counterOf)
                    }
                })
        }
        render()
        gui.open()
    }

    // Request view (target)

    fun openRequestView(target: ServerPlayerEntity, request: DuelRequest) {
        val gui = SimpleGui(ScreenHandlerType.GENERIC_9X5, target, false)
        gui.title = Text.literal("${request.senderName} challenged you")

        /** Confirmation clicks so far: Loot needs 1, Hardcore needs 2, before the click that accepts. */
        var acceptClicks = 0
        lateinit var render: () -> Unit
        val reopen = { render(); gui.open(); Unit }
        render = {
            fill(gui)
            val sender = DuelManager.player(request.sender)
            if (sender != null) kitRow(gui, KIT_ROW_1, sender, "${request.senderName}'s kit", target, reopen)
            else offlineRow(gui, KIT_ROW_1, request.senderName)
            kitRow(gui, KIT_ROW_2, target, "Your kit", target, reopen)
            settingsRow(gui, request.settings, null, rulesSlot = ACTION_ROW + 5)

            gui.setSlot(ACTION_ROW, GuiElementBuilder(Items.RED_CONCRETE)
                .setName(Text.literal("Decline").formatted(Formatting.RED, Formatting.BOLD))
                .setCallback { _, _, _ ->
                    gui.close()
                    DuelManager.decline(target, request.senderName)
                })
            gui.setSlot(ACTION_ROW + 2, GuiElementBuilder(Items.YELLOW_CONCRETE)
                .setName(Text.literal("Counter-offer").formatted(Formatting.YELLOW, Formatting.BOLD))
                .addLoreLine(Text.literal("Change the rules and send them back.").formatted(Formatting.GRAY))
                .addLoreLine(Text.literal("This replaces ${request.senderName}'s request.").formatted(Formatting.GRAY))
                .setCallback { _, _, _ -> DuelManager.openCounterOffer(target, request) })
            gui.setSlot(ACTION_ROW + 4, summaryItem(request.settings, request, sender?.let { ratedLine(target, it) }))
            val stakes = request.settings.stakes
            val needed = when (stakes) { Stakes.KEEP -> 0; Stakes.LOOT -> 1; Stakes.HARDCORE -> 2 }
            val accept = when {
                acceptClicks == 0 -> GuiElementBuilder(Items.LIME_CONCRETE)
                    .setName(Text.literal("Accept").formatted(Formatting.GREEN, Formatting.BOLD))
                    .addLoreLine(Text.literal("Next: a final Ready Up with both kits.").formatted(Formatting.GRAY))
                    .addLoreLine(Text.literal("You return here when the duel ends.").formatted(Formatting.GRAY))
                    .apply {
                        if (stakes == Stakes.LOOT) addLoreLine(Text.literal("⚠ Loot duel: you'll be asked to confirm.").formatted(Formatting.RED))
                        if (stakes == Stakes.HARDCORE) addLoreLine(Text.literal("☠ Hardcore duel: you'll be asked to confirm twice.").formatted(Formatting.RED))
                    }
                acceptClicks == 1 -> GuiElementBuilder(Items.RED_CONCRETE)
                    .setName(Text.literal("Click again to accept").formatted(Formatting.RED, Formatting.BOLD))
                    .addLoreLine(Text.literal("If you lose, ${request.senderName}").formatted(Formatting.RED))
                    .addLoreLine(Text.literal("takes everything you're carrying.").formatted(Formatting.RED))
                    .glow()
                else -> GuiElementBuilder(Items.WITHER_SKELETON_SKULL)
                    .setName(Text.literal("Last chance: accept a HARDCORE duel").formatted(Formatting.DARK_RED, Formatting.BOLD))
                    .addLoreLine(Text.literal("If you lose, you ${DuelHardcore.fateForYou()}.").formatted(Formatting.RED))
                    .glow()
            }
            gui.setSlot(ACTION_ROW + 8, accept.setCallback { _, _, _ ->
                if (acceptClicks < needed) {
                    acceptClicks++
                    DuelText.sound(target, SoundEvents.BLOCK_NOTE_BLOCK_BASS, 1.4f - 0.3f * acceptClicks, 0.6f)
                    render()
                    return@setCallback
                }
                gui.close()
                DuelManager.accept(target, request.senderName, confirmed = true, hardcoreConfirmed = true)
            })
        }
        render()
        gui.open()
    }

    // Building blocks

    fun fill(gui: SimpleGui) {
        for (i in 0 until gui.size) gui.setSlot(i, GuiElementBuilder(Items.GRAY_STAINED_GLASS_PANE).hideTooltip())
        for (i in 18 until 27) gui.setSlot(i, GuiElementBuilder(Items.BLACK_STAINED_GLASS_PANE).hideTooltip())
    }

    fun kitRow(
        gui: SimpleGui,
        start: Int,
        owner: ServerPlayerEntity,
        label: String,
        viewer: ServerPlayerEntity,
        reopen: () -> Unit,
        beforeView: () -> Unit = {},
    ) {
        val head = GuiElementBuilder(Items.PLAYER_HEAD)
            .setProfile(owner.gameProfile)
            .setName(Text.literal(label).formatted(Formatting.GOLD, Formatting.BOLD))
            .addLoreLine(Text.literal("❤ ${DuelText.hearts(owner.health)} · Food ${owner.hungerManager.foodLevel}").formatted(Formatting.RED))
        kitCounts(owner).forEach { (name, count) ->
            head.addLoreLine(Text.literal("$name: ").formatted(Formatting.GRAY).append(Text.literal("$count").formatted(Formatting.WHITE)))
        }
        gui.setSlot(start, head)

        val equipment = listOf(
            EquipmentSlot.HEAD to "No helmet", EquipmentSlot.CHEST to "No chestplate",
            EquipmentSlot.LEGS to "No leggings", EquipmentSlot.FEET to "No boots",
            EquipmentSlot.OFFHAND to "Empty offhand", EquipmentSlot.MAINHAND to "Empty hand",
        )
        equipment.forEachIndexed { i, (slot, emptyName) ->
            gui.setSlot(start + 1 + i, itemOrPlaceholder(owner.getEquippedStack(slot), emptyName))
        }

        gui.setSlot(start + 8, GuiElementBuilder(Items.CHEST)
            .setName(Text.literal("View full inventory").formatted(Formatting.AQUA))
            .addLoreLine(Text.literal(
                if (owner.uuid == viewer.uuid) "Everything you're carrying right now"
                else "Everything ${owner.name.string} is carrying right now"
            ).formatted(Formatting.GRAY))
            .setCallback { _, _, _ ->
                beforeView()
                InventorySnapshot.capture(owner, setOf(viewer.uuid), 0, 0)
                    .open(viewer, Text.literal("$label (live)"), reopen)
            })
    }

    private fun offlineRow(gui: SimpleGui, start: Int, name: String) {
        gui.setSlot(start, GuiElementBuilder(Items.SKELETON_SKULL)
            .setName(Text.literal("$name is offline").formatted(Formatting.DARK_GRAY)))
    }

    private val hint = Text.literal("Left-click: next · Right-click: previous").formatted(Formatting.DARK_GRAY)

    /** One player's head for team menus: health, food and key item counts; click to see everything they carry. */
    fun kitHead(owner: ServerPlayerEntity, label: String, viewer: ServerPlayerEntity, reopen: () -> Unit,
        beforeView: () -> Unit = {}): GuiElementBuilder {
        val head = GuiElementBuilder(Items.PLAYER_HEAD)
            .setProfile(owner.gameProfile)
            .setName(Text.literal(label).formatted(Formatting.GOLD, Formatting.BOLD))
            .addLoreLine(Text.literal("❤ ${DuelText.hearts(owner.health)} · Food ${owner.hungerManager.foodLevel}").formatted(Formatting.RED))
        kitCounts(owner).forEach { (name, count) ->
            head.addLoreLine(Text.literal("$name: ").formatted(Formatting.GRAY).append(Text.literal("$count").formatted(Formatting.WHITE)))
        }
        head.addLoreLine(Text.literal("Click to see their whole inventory").formatted(Formatting.DARK_GRAY))
        return head.setCallback { _, _, _ ->
            beforeView()
            InventorySnapshot.capture(owner, setOf(viewer.uuid), 0, 0).open(viewer, Text.literal("$label (live)"), reopen)
        }
    }

    /**
     * Kit: fight with your own inventory, or a preset kit (Sword, Axe, UHC...) on a kit map. Choosing a kit sets the
     * location to the kit map and the stakes to Keep (the kit itself is never at stake).
     */
    fun kitItem(settings: DuelSettings, onChange: ((DuelSettings) -> Unit)?): GuiElementBuilder {
        val c = Duels.config
        val kits = KitManager.ids().filter { KitMaps.unavailableReason(it) == null }
        val options: List<String?> = (listOf<String?>(null) + kits).let { if (settings.kit != null && settings.kit !in it) it + settings.kit else it }
        val kit = settings.kit
        val item = GuiElementBuilder(if (kit == null) Items.CHEST else KitManager.icon(kit))
            .setName(Text.literal("Kit: ${if (kit == null) "Own inventory" else KitManager.name(kit)}").formatted(Formatting.LIGHT_PURPLE,
                Formatting.BOLD))
        if (kit == null) item.addLoreLine(Text.literal("Fight with what you're carrying.").formatted(Formatting.GRAY))
        else item.addLoreLine(Text.literal("You both get the same kit on a kit map.").formatted(Formatting.GRAY))
            .addLoreLine(Text.literal("Your own items are saved and come back after.").formatted(Formatting.GRAY))
        item.addLoreLine(Text.empty())
        options.forEach { item.addLoreLine(optionLine(if (it == null) "Own inventory" else KitManager.name(it), it == kit)) }
        if (kit != null) item.glow()
        if (onChange != null && options.size > 1 && !settings.isTeam) {
            item.addLoreLine(Text.empty()).addLoreLine(hint)
            item.setCallback { _, type, _ ->
                val next = cycle(options, kit, type)
                onChange(if (next == null) settings.copy(kit = null, rounds = 1,
                    location = DuelManager.availableLocations().firstOrNull() ?: DuelLocation.WILD)
                    else settings.copy(kit = next, location = DuelLocation.KIT, stakes = Stakes.KEEP, wager = settings.wager && c.kitWagersEnabled,
                        restocks = false, rounds = if (settings.kit != null) settings.rounds else 1))
            }
        } else if (kits.isEmpty() && kit == null) {
            item.addLoreLine(Text.empty()).addLoreLine(Text.literal("No kit maps are set up yet.").formatted(Formatting.DARK_GRAY))
        }
        return item
    }

    fun locationItem(settings: DuelSettings, onChange: ((DuelSettings) -> Unit)?): GuiElementBuilder {
        if (settings.location == DuelLocation.KIT) {
            return GuiElementBuilder(Items.END_STONE)
                .setName(Text.literal("Location: Kit map").formatted(Formatting.AQUA, Formatting.BOLD))
                .addLoreLine(Text.literal("A small map built for this kit, in its own").formatted(Formatting.GRAY))
                .addLoreLine(Text.literal("dimension. Falling off the map counts as dying.").formatted(Formatting.GRAY))
                .addLoreLine(Text.literal("Pick Own inventory on the Kit button to change.").formatted(Formatting.DARK_GRAY))
        }
        val wild = settings.location == DuelLocation.WILD
        val locations = DuelManager.availableLocations().ifEmpty { listOf(settings.location) }
        val item = GuiElementBuilder(if (wild) Items.GRASS_BLOCK else Items.IRON_BARS)
            .setName(Text.literal("Location: ${if (wild) "Wild" else "Arena"}").formatted(Formatting.AQUA, Formatting.BOLD))
        if (wild) {
            val c = Duels.config
            val size = if (settings.isTeam) c.teamWildBorderBase + c.teamWildBorderPerPlayer * settings.teamSize else c.wildBorderSize
            item.addLoreLine(Text.literal("A random untouched spot ${c.wildMinDistance}–${c.wildMaxDistance}").formatted(Formatting.GRAY))
                .addLoreLine(Text.literal("blocks out, inside a ${size}×$size border only").formatted(Formatting.GRAY))
                .addLoreLine(Text.literal("the duelists can see. Everything is put back after.").formatted(Formatting.GRAY))
                .addLoreLine(Text.literal("No waiting for the arena.").formatted(Formatting.GRAY))
            if (c.wildBannedItems.isNotEmpty()) {
                item.addLoreLine(Text.literal("Not allowed: lava, flint and steel, fire charges.").formatted(Formatting.DARK_GRAY))
            }
        } else {
            item.addLoreLine(Text.literal("The server's duel arena. Nobody else").formatted(Formatting.GRAY))
                .addLoreLine(Text.literal("can interfere with the fight. One duel").formatted(Formatting.GRAY))
                .addLoreLine(Text.literal("at a time; you may have to queue.").formatted(Formatting.GRAY))
        }
        item.addLoreLine(Text.empty())
        locations.forEach { item.addLoreLine(optionLine(if (it == DuelLocation.WILD) "Wild" else "Arena", it == settings.location)) }
        if (onChange != null && locations.size > 1) {
            item.addLoreLine(Text.empty()).addLoreLine(hint)
            item.setCallback { _, type, _ -> onChange(settings.copy(location = cycle(locations, settings.location, type))) }
        }
        return item
    }

    /** Kit 1v1s: first to any number of round wins (left-click adds one, right-click takes one away); below one is Freeplay. */
    fun roundsItem(settings: DuelSettings, onChange: ((DuelSettings) -> Unit)?): GuiElementBuilder {
        val r = settings.rounds.coerceIn(0, DuelSettings.MAX_ROUNDS)
        val free = r <= 0
        val item = GuiElementBuilder(if (free) Items.CLOCK else Items.TARGET).setCount(r.coerceIn(1, DuelSettings.MAX_ROUNDS))
            .setName(Text.literal("Rounds: " + when { free -> "Freeplay"; r == 1 -> "One round"; else -> "First to $r" }).formatted(Formatting.GOLD,
                Formatting.BOLD))
        fun gray(s: String) = item.addLoreLine(Text.literal(s).formatted(Formatting.GRAY))
        when {
            free -> { gray("Rounds keep going until one of you"); gray("leaves with /duel forfeit. The round"); gray("score decides the result. Never rated.") }
            r == 1 -> gray("One fight decides it.")
            else -> {
                gray("The first to win $r rounds takes")
                gray("the match. Drawn rounds are replayed.")
            }
        }
        if (r != 1) { gray("Between rounds the map resets and you"); gray("both get a fresh kit.") }
        if (r != 1) item.glow()
        if (onChange != null) {
            item.addLoreLine(Text.empty())
                .addLoreLine(Text.literal("Left-click: +1 · Right-click: −1").formatted(Formatting.DARK_GRAY))
                .addLoreLine(Text.literal("Shift-click: ±5 · Below 1: Freeplay").formatted(Formatting.DARK_GRAY))
            item.setCallback { _, type, _ ->
                val step = if (type.shift) 5 else 1
                val next = (if (type.isRight) r - step else r + step).coerceIn(0, DuelSettings.MAX_ROUNDS)
                if (next != r) onChange(settings.copy(rounds = next))
            }
        }
        return item
    }

    fun conditionItem(settings: DuelSettings, onChange: ((DuelSettings) -> Unit)?): GuiElementBuilder {
        val conditions = enabledConditions(settings.winCondition)
        val cond = settings.winCondition
        val item = GuiElementBuilder(conditionIcon(cond))
            .setCount(cond.popLimit.coerceAtLeast(1))
            .setName(Text.literal("Win condition: ${cond.label}").formatted(Formatting.YELLOW, Formatting.BOLD))
            .addLoreLine(Text.literal(cond.explanation).formatted(Formatting.GRAY))
        if (settings.isTeam) item.addLoreLine(Text.literal("Team duels: that's when a player is out. Last team standing wins.").formatted(Formatting.GRAY))
        item.addLoreLine(Text.empty())
        conditions.forEach { item.addLoreLine(optionLine(it.label, it == cond)) }
        if (cond == WinCondition.TOTEMS_EXHAUSTED) item.glow()
        if (onChange != null) {
            item.addLoreLine(Text.empty()).addLoreLine(hint)
            item.setCallback { _, type, _ -> onChange(settings.copy(winCondition = cycle(conditions, cond, type))) }
        }
        return item
    }

    fun timeItem(settings: DuelSettings, onChange: ((DuelSettings) -> Unit)?): GuiElementBuilder {
        val times = timeOptions(settings.timeLimitMinutes)
        val minutes = settings.timeLimitMinutes
        val item = GuiElementBuilder(Items.CLOCK)
            .setName(Text.literal("Time limit: ${timeLabel(minutes)}").formatted(Formatting.GOLD, Formatting.BOLD))
        if (settings.isTeam) {
            item.addLoreLine(Text.literal("When time runs out, the team with more").formatted(Formatting.GRAY))
                .addLoreLine(Text.literal("players standing wins, then fewer pops,").formatted(Formatting.GRAY))
                .addLoreLine(Text.literal("then more health. Else a draw.").formatted(Formatting.GRAY))
        } else {
            item.addLoreLine(Text.literal("When time runs out, fewer totem pops").formatted(Formatting.GRAY))
                .addLoreLine(Text.literal("wins, then more health. Else a draw.").formatted(Formatting.GRAY))
        }
        item.addLoreLine(Text.empty())
        times.forEach { item.addLoreLine(optionLine(timeLabel(it), it == minutes)) }
        if (onChange != null) {
            item.addLoreLine(Text.empty()).addLoreLine(hint)
            item.setCallback { _, type, _ -> onChange(settings.copy(timeLimitMinutes = cycle(times, minutes, type))) }
        }
        return item
    }

    /** Keep → Loot → Hardcore (Hardcore only on hardcore servers, see DuelConfig.hardcoreDuels / hardcoreTeamDuels). */
    fun stakesItem(settings: DuelSettings, onChange: ((DuelSettings) -> Unit)?): GuiElementBuilder {
        val config = Duels.config
        val stake = settings.stakes
        val team = settings.isTeam
        val options = buildList {
            add(Stakes.KEEP)
            if (settings.kit != null) return@buildList // the kit itself is never at stake
            if (config.lootEnabled) add(Stakes.LOOT)
            if (DuelManager.hardcoreAvailable() && (!team || config.hardcoreTeamDuels)) add(Stakes.HARDCORE)
            if (stake !in this) add(stake)
        }
        val (icon, color) = when (stake) {
            Stakes.KEEP -> Items.CHEST to Formatting.GREEN
            Stakes.LOOT -> Items.GOLD_BLOCK to Formatting.RED
            Stakes.HARDCORE -> Items.WITHER_SKELETON_SKULL to Formatting.DARK_RED
        }
        val item = GuiElementBuilder(icon).setName(Text.literal("Stakes: ${stake.label}").formatted(color, Formatting.BOLD))
        when {
            stake == Stakes.KEEP -> item.addLoreLine(Text.literal("Everyone keeps what they have left.").formatted(Formatting.GRAY))
                .addLoreLine(Text.literal("Used items are still gone for real.").formatted(Formatting.GRAY))
            team -> {
                item.addLoreLine(Text.literal("Each eliminated player's items go to").formatted(Formatting.GRAY))
                    .addLoreLine(Text.literal("whoever eliminated them (after the duel).").formatted(Formatting.GRAY))
                if (stake == Stakes.HARDCORE) item.addLoreLine(Text.literal("Every eliminated player ${DuelHardcore.fate()}.").formatted(Formatting.RED))
            }
            stake == Stakes.LOOT -> item.addLoreLine(Text.literal("The winner takes EVERYTHING the loser").formatted(Formatting.GRAY))
                .addLoreLine(Text.literal("still has: inventory, armor, offhand.").formatted(Formatting.GRAY))
            else -> item.addLoreLine(Text.literal("The winner takes EVERYTHING the loser").formatted(Formatting.GRAY))
                .addLoreLine(Text.literal("still has, and the loser ${DuelHardcore.fate()}.").formatted(Formatting.RED))
        }
        if (stake == Stakes.HARDCORE) item.addLoreLine(Text.literal("Time-outs, crashes and double KOs are draws.").formatted(Formatting.DARK_GRAY))
        item.addLoreLine(Text.empty())
        options.forEach { item.addLoreLine(optionLine(it.label, it == stake)) }
        if (stake != Stakes.KEEP) item.glow()
        if (onChange != null && options.size > 1) {
            item.addLoreLine(Text.empty()).addLoreLine(hint)
            item.setCallback { _, type, _ -> onChange(settings.copy(stakes = cycle(options, stake, type))) }
        } else if (!config.lootEnabled) {
            item.addLoreLine(Text.empty()).addLoreLine(Text.literal("Loot duels are disabled on this server.").formatted(Formatting.DARK_GRAY))
        }
        return item
    }

    fun wagerItem(settings: DuelSettings, onChange: ((DuelSettings) -> Unit)?): GuiElementBuilder {
        val config = Duels.config
        val wager = settings.wager
        val item = GuiElementBuilder(if (wager) Items.EMERALD else Items.GRAY_DYE)
            .setName(Text.literal("Wager: ${if (wager) "On" else "Off"}").formatted(if (wager) Formatting.GOLD else Formatting.GRAY, Formatting.BOLD))
        when {
            !settings.isTeam -> item.addLoreLine(Text.literal("Before the fight, both players put").formatted(Formatting.GRAY))
                .addLoreLine(Text.literal("items on a table. Winner takes both.").formatted(Formatting.GRAY))
            config.teamWagerMode == TeamWagerMode.POOL -> item.addLoreLine(Text.literal("Everyone puts items into one pool.").formatted(Formatting.GRAY))
                .addLoreLine(Text.literal("The winning team takes turns picking.").formatted(Formatting.GRAY))
            else -> item.addLoreLine(Text.literal("Each player wagers against one random").formatted(Formatting.GRAY))
                .addLoreLine(Text.literal("opponent. Winning team takes both sides.").formatted(Formatting.GRAY))
        }
        item.addLoreLine(Text.literal("Draw or cancel: everyone gets theirs back.").formatted(Formatting.GRAY))
            .addLoreLine(Text.empty())
            .addLoreLine(optionLine("Off", !wager))
            .addLoreLine(optionLine("On", wager))
        if (wager) item.glow()
        if (settings.kit != null && !config.kitWagersEnabled && !wager) {
            item.addLoreLine(Text.empty()).addLoreLine(Text.literal("Wagers are off for kit duels on this server.").formatted(Formatting.DARK_GRAY))
        } else if (onChange != null && (config.wagersEnabled || wager)) {
            item.addLoreLine(Text.empty()).addLoreLine(Text.literal("Click to switch").formatted(Formatting.DARK_GRAY))
            item.setCallback { _, _, _ -> onChange(settings.copy(wager = !wager)) }
        } else if (!config.wagersEnabled) {
            item.addLoreLine(Text.empty()).addLoreLine(Text.literal("Wagers are disabled on this server.").formatted(Formatting.DARK_GRAY))
        }
        return item
    }

    /** Null when spectating is disabled on the server. */
    fun spectatorsItem(settings: DuelSettings, onChange: ((DuelSettings) -> Unit)?): GuiElementBuilder? {
        if (!Duels.config.spectatorsEnabled) return null
        val open = settings.allowSpectators
        val item = GuiElementBuilder(if (open) Items.SPYGLASS else Items.TINTED_GLASS)
            .setName(Text.literal("Spectators: ${if (open) "Allowed" else "Private"}").formatted(if (open) Formatting.AQUA else Formatting.GRAY,
                Formatting.BOLD))
            .addLoreLine(Text.literal(if (open) "Anyone can watch with /duel spectate," else "Nobody can watch, and the duel").formatted(Formatting.GRAY))
            .addLoreLine(Text.literal(if (open) "and the duel may be announced in chat." else "isn't announced in chat.").formatted(Formatting.GRAY))
            .addLoreLine(Text.empty())
            .addLoreLine(optionLine("Allowed", open))
            .addLoreLine(optionLine("Private", !open))
        if (onChange != null) {
            item.addLoreLine(Text.empty()).addLoreLine(Text.literal("Click to switch").formatted(Formatting.DARK_GRAY))
            item.setCallback { _, _, _ -> onChange(settings.copy(allowSpectators = !open)) }
        }
        return item
    }

    /** Rules: bans and health display. Editable in setup menus (opens the Rules page), read-only elsewhere. */
    fun rulesItem(gui: SimpleGui, settings: DuelSettings, onChange: ((DuelSettings) -> Unit)?): GuiElementBuilder {
        val toggled = DuelBans.toggles().count { it.id in settings.bans }
        val item = GuiElementBuilder(if (toggled > 0) Items.IRON_BARS else Items.SHIELD)
            .setName(Text.literal("Rules: ${if (toggled == 0) "no extra bans" else "$toggled ban${if (toggled == 1) "" else "s"}"}" +
                (if (settings.restocks) " · restocks" else "") +
                (if (DuelBans.healthShown(settings)) "" else " · health hidden")).formatted(Formatting.LIGHT_PURPLE, Formatting.BOLD))
        DuelBans.describe(settings).forEach { item.addLoreLine(Text.literal(it).formatted(Formatting.GRAY)) }
        if (onChange != null) {
            item.addLoreLine(Text.empty()).addLoreLine(Text.literal("Click to change").formatted(Formatting.DARK_GRAY))
            item.setCallback { _, _, _ -> openRules(gui, settings) { changed -> onChange(changed) } }
        }
        if (toggled > 0) item.glow()
        return item
    }

    fun settingsRow(
        gui: SimpleGui,
        settings: DuelSettings,
        onChange: ((DuelSettings) -> Unit)?,
        spectatorSlot: Int = ACTION_ROW + 6,
        rulesSlot: Int = ACTION_ROW + 2,
    ) {
        gui.setSlot(SETTINGS_ROW, locationItem(settings, onChange))
        if (Duels.config.kitsEnabled && KitManager.ids().isNotEmpty()) gui.setSlot(SETTINGS_ROW + 1, kitItem(settings, onChange))
        gui.setSlot(SETTINGS_ROW + 2, conditionItem(settings, onChange))
        if (settings.kit != null && !settings.isTeam) gui.setSlot(SETTINGS_ROW + 3, roundsItem(settings, onChange))
        gui.setSlot(SETTINGS_ROW + 4, timeItem(settings, onChange))
        gui.setSlot(SETTINGS_ROW + 6, stakesItem(settings, onChange))
        gui.setSlot(SETTINGS_ROW + 8, wagerItem(settings, onChange))
        spectatorsItem(settings, onChange)?.let { gui.setSlot(spectatorSlot, it) }
        gui.setSlot(rulesSlot, rulesItem(gui, settings, onChange))
    }

    /**
     * Team duels: nine buttons in one row from [start]:
     * Size · Location · Win condition · Time · Stakes · Wager · Friendly fire · Last stand · Spectators.
     */
    fun teamSettingsRow(gui: SimpleGui, settings: DuelSettings, onChange: ((DuelSettings) -> Unit)?, start: Int = 27) {
        val size = GuiElementBuilder(Items.PLAYER_HEAD).setCount(settings.teamSize)
            .setName(Text.literal("Size: ${settings.teamSize}v${settings.teamSize}").formatted(Formatting.WHITE, Formatting.BOLD))
            .addLoreLine(Text.literal("Players per team.").formatted(Formatting.GRAY))
            .addLoreLine(Text.empty())
            .addLoreLine(optionLine("2v2", settings.teamSize == 2))
            .addLoreLine(optionLine("3v3", settings.teamSize == 3))
        if (onChange != null) {
            size.addLoreLine(Text.empty()).addLoreLine(Text.literal("Click to switch (3v3 → 2v2 removes the third players)").formatted(Formatting.DARK_GRAY))
            size.setCallback { _, _, _ -> onChange(settings.copy(teamSize = if (settings.teamSize == 2) 3 else 2)) }
        }
        gui.setSlot(start, size)
        gui.setSlot(start + 1, locationItem(settings, onChange))
        gui.setSlot(start + 2, conditionItem(settings, onChange))
        gui.setSlot(start + 3, timeItem(settings, onChange))
        gui.setSlot(start + 4, stakesItem(settings, onChange))
        gui.setSlot(start + 5, wagerItem(settings, onChange))

        val ff = settings.friendlyFire
        val ffItem = GuiElementBuilder(if (ff) Items.FLINT_AND_STEEL else Items.TOTEM_OF_UNDYING)
            .setName(Text.literal("Friendly fire: ${if (ff) "On" else "Off"}").formatted(if (ff) Formatting.RED else Formatting.GREEN,
                Formatting.BOLD))
            .addLoreLine(Text.literal(if (ff) "Teammates can hurt each other" else "Teammates can't hurt each other").formatted(Formatting.GRAY))
            .addLoreLine(Text.literal("(hits, arrows, crystals, potions).").formatted(Formatting.GRAY))
            .addLoreLine(Text.empty())
            .addLoreLine(optionLine("Off", !ff))
            .addLoreLine(optionLine("On", ff))
        if (onChange != null) {
            ffItem.addLoreLine(Text.empty()).addLoreLine(Text.literal("Click to switch").formatted(Formatting.DARK_GRAY))
            ffItem.setCallback { _, _, _ -> onChange(settings.copy(friendlyFire = !ff)) }
        }
        gui.setSlot(start + 6, ffItem)

        val ls = settings.lastStand
        val c = Duels.config
        val lsItem = GuiElementBuilder(if (ls) Items.SHIELD else Items.WOODEN_SWORD)
            .setName(Text.literal("Last stand: ${if (ls) "On" else "Off"}").formatted(if (ls) Formatting.GOLD else Formatting.GRAY, Formatting.BOLD))
            .addLoreLine(Text.literal("The last player of a team gets").formatted(Formatting.GRAY))
            .addLoreLine(Text.literal("Resistance ${roman(c.lastStandResistanceLevel)} while ${c.lastStandMinOpponents}+ opponents").formatted(Formatting.GRAY))
            .addLoreLine(Text.literal("are still up, so a 1v2 isn't hopeless.").formatted(Formatting.GRAY))
            .addLoreLine(Text.empty())
            .addLoreLine(optionLine("On", ls))
            .addLoreLine(optionLine("Off", !ls))
        if (onChange != null) {
            lsItem.addLoreLine(Text.empty()).addLoreLine(Text.literal("Click to switch").formatted(Formatting.DARK_GRAY))
            lsItem.setCallback { _, _, _ -> onChange(settings.copy(lastStand = !ls)) }
        }
        gui.setSlot(start + 7, lsItem)
        gui.setSlot(start + 8, spectatorsItem(settings, onChange)
            ?: GuiElementBuilder(Items.GRAY_STAINED_GLASS_PANE).setName(Text.literal("Spectating is off on this server").formatted(Formatting.DARK_GRAY)))
    }

    private fun roman(n: Int) = when (n) { 1 -> "I"; 2 -> "II"; 3 -> "III"; 4 -> "IV"; 5 -> "V"; else -> n.toString() }

    /**
     * The Rules page: per-duel bans (DuelConfig.duelRuleToggles) and, when the server allows choosing, the health display.
     * Changes apply straight away; Done goes back to the setup menu.
     */
    fun openRules(parent: SimpleGui, initial: DuelSettings, onChange: (DuelSettings) -> Unit) {
        val player = parent.player
        val gui = SimpleGui(ScreenHandlerType.GENERIC_9X6, player, false)
        gui.title = Text.literal("Duel rules")
        var settings = initial
        lateinit var render: () -> Unit
        render = {
            for (i in 0 until gui.size) gui.setSlot(i, GuiElementBuilder(Items.GRAY_STAINED_GLASS_PANE).hideTooltip())
            DuelBans.toggles().take(36).forEachIndexed { i, toggle ->
                val banned = toggle.id in settings.bans
                val icon = Identifier.tryParse(toggle.icon)?.let { Registries.ITEM.get(it) }
                    ?.takeIf { it != Items.AIR } ?: Items.BARRIER
                val item = GuiElementBuilder(icon)
                    .setName(Text.literal(toggle.name.ifBlank { toggle.id }).formatted(if (banned) Formatting.RED else Formatting.GREEN,
                        Formatting.BOLD))
                    .addLoreLine(Text.literal(if (banned) "✖ Banned in this duel" else "✔ Allowed").formatted(if (banned) Formatting.RED else Formatting.GREEN))
                    .addLoreLine(Text.empty())
                    .addLoreLine(Text.literal("Click to ${if (banned) "allow" else "ban"}").formatted(Formatting.DARK_GRAY))
                    .hideDefaultTooltip()
                    .setCallback { _, _, _ ->
                        if (!banned && toggle.id == "totem" && settings.winCondition != WinCondition.DEATH) {
                            player.sendMessage(DuelText.error("The win condition counts totems. Set it to To the death first."), true)
                            return@setCallback
                        }
                        settings = settings.copy(bans = if (banned) settings.bans - toggle.id else settings.bans + toggle.id)
                        onChange(settings)
                        DuelText.sound(player, SoundEvents.UI_BUTTON_CLICK, 1.2f, 0.4f)
                        render()
                    }
                if (banned) item.glow()
                gui.setSlot(i, item)
            }
            val config = Duels.config
            val global = config.bannedItems + config.bannedPotions + config.bannedEffects + config.bannedEnchantments
            if (global.isNotEmpty()) {
                val info = GuiElementBuilder(Items.BARRIER).setName(Text.literal("Always banned on this server").formatted(Formatting.RED,
                    Formatting.BOLD))
                global.forEach { info.addLoreLine(Text.literal("• " + it.substringAfter(':').replace('_', ' ')).formatted(Formatting.GRAY)) }
                gui.setSlot(39, info)
            }
            if (settings.kit == null) {
                gui.setSlot(36, GuiElementBuilder(Items.PAPER)
                    .setName(Text.literal("Carrying something banned?").formatted(Formatting.YELLOW, Formatting.BOLD))
                    .addLoreLine(Text.literal("It doesn't stop the duel: when the fight").formatted(Formatting.GRAY))
                    .addLoreLine(Text.literal("starts it's moved to your /duel spoils,").formatted(Formatting.GRAY))
                    .addLoreLine(Text.literal("safe from Loot, to collect afterwards.").formatted(Formatting.GRAY)))
            }
            if (settings.kit == null && config.restocksEnabled) {
                val on = settings.restocks
                gui.setSlot(37, GuiElementBuilder(if (on) Items.SHULKER_BOX else Items.ENDER_CHEST)
                    .setName(Text.literal("Restocks: ${if (on) "On" else "Off"}").formatted(if (on) Formatting.LIGHT_PURPLE else Formatting.GRAY,
                        Formatting.BOLD))
                    .addLoreLine(Text.literal("Place and open shulker boxes and ender").formatted(Formatting.GRAY))
                    .addLoreLine(Text.literal("chests mid-fight (only you and teammates").formatted(Formatting.GRAY))
                    .addLoreLine(Text.literal("can open yours; ender chests are take-only).").formatted(Formatting.GRAY))
                    .addLoreLine(Text.literal("Placed boxes come back to you at the end;").formatted(Formatting.GRAY))
                    .addLoreLine(Text.literal("under Loot, a loser's go to the winner.").formatted(Formatting.GRAY))
                    .addLoreLine(Text.empty())
                    .addLoreLine(optionLine("Off", !on))
                    .addLoreLine(optionLine("On", on))
                    .addLoreLine(Text.empty())
                    .addLoreLine(Text.literal("Click to switch").formatted(Formatting.DARK_GRAY))
                    .also { if (on) it.glow() }
                    .setCallback { _, _, _ ->
                        settings = settings.copy(restocks = !on)
                        onChange(settings)
                        DuelText.sound(player, SoundEvents.UI_BUTTON_CLICK, 1.2f, 0.4f)
                        render()
                    })
            }
            if (config.healthIndicators == HealthIndicators.PER_DUEL) {
                val shown = settings.healthDisplay
                gui.setSlot(41, GuiElementBuilder(if (shown) Items.GLISTERING_MELON_SLICE else Items.MELON_SEEDS)
                    .setName(Text.literal("Health display: ${if (shown) "On" else "Off"}").formatted(if (shown) Formatting.RED else Formatting.GRAY,
                        Formatting.BOLD))
                    .addLoreLine(Text.literal("Health bossbars and hearts above heads.").formatted(Formatting.GRAY))
                    .addLoreLine(Text.empty())
                    .addLoreLine(optionLine("On", shown))
                    .addLoreLine(optionLine("Off", !shown))
                    .addLoreLine(Text.empty())
                    .addLoreLine(Text.literal("Click to switch").formatted(Formatting.DARK_GRAY))
                    .setCallback { _, _, _ ->
                        settings = settings.copy(healthDisplay = !shown)
                        onChange(settings)
                        DuelText.sound(player, SoundEvents.UI_BUTTON_CLICK, 1.2f, 0.4f)
                        render()
                    })
            }
            gui.setSlot(49, GuiElementBuilder(Items.LIME_CONCRETE)
                .setName(Text.literal("Done").formatted(Formatting.GREEN, Formatting.BOLD))
                .setCallback { _, _, _ -> parent.open() })
        }
        render()
        gui.open()
    }

    /** "Rated" / "Unrated: ..." for a duel between [viewer] and [other]. */
    private fun ratedLine(viewer: ServerPlayerEntity, other: ServerPlayerEntity): String? =
        viewer.entityWorld.server?.let { DuelStats.ratedPreview(it, viewer, other) }

    private fun summaryItem(settings: DuelSettings, request: DuelRequest?, rated: String? = null): GuiElementBuilder {
        val item = GuiElementBuilder(Items.WRITABLE_BOOK)
            .setName(Text.literal("Rules").formatted(Formatting.WHITE, Formatting.BOLD))
            .addLoreLine(Text.literal(settings.summary()).formatted(Formatting.GRAY))
            .addLoreLine(Text.empty())
            .addLoreLine(Text.literal("• Items you use are gone for real.").formatted(Formatting.GRAY))
            .addLoreLine(Text.literal("• Nobody actually dies or drops loot.").formatted(Formatting.GRAY))
            .addLoreLine(Text.literal("• You return to where you were after.").formatted(Formatting.GRAY))
            .addLoreLine(Text.literal("• Leaving mid-fight counts as a loss.").formatted(Formatting.GRAY))
            .apply {
                if (settings.stakes == Stakes.LOOT) addLoreLine(Text.literal("• LOOT: loser's whole inventory goes to the winner.").formatted(Formatting.RED))
                if (settings.stakes == Stakes.HARDCORE) addLoreLine(Text.literal("• HARDCORE: the winner takes everything and the loser ${DuelHardcore.fate()}.").formatted(Formatting.DARK_RED))
                if (settings.wager) addLoreLine(Text.literal("• WAGER: winner takes both wagers.").formatted(Formatting.GOLD))
            }
            .hideDefaultTooltip()
        if (rated != null) {
            item.addLoreLine(Text.empty()).addLoreLine(Text.literal("⚖ $rated").formatted(if (rated == "Rated") Formatting.AQUA else Formatting.DARK_GRAY))
        }
        if (request != null) {
            item.addLoreLine(Text.empty())
                .addLoreLine(Text.literal("Expires in ${DuelManager.secondsUntilExpiry(request)}s").formatted(Formatting.DARK_GRAY))
        }
        return item
    }

    private fun itemOrPlaceholder(stack: ItemStack, emptyName: String): GuiElementBuilder =
        if (stack.isEmpty) GuiElementBuilder(Items.LIGHT_GRAY_STAINED_GLASS_PANE).setName(Text.literal(emptyName).formatted(Formatting.DARK_GRAY))
        else GuiElementBuilder.from(stack.copy())

    fun optionLine(label: String, selected: Boolean): Text =
        if (selected) Text.literal("▶ $label").formatted(Formatting.GREEN) else Text.literal("  $label").formatted(Formatting.DARK_GRAY)

    fun <T> cycle(options: List<T>, current: T, type: ClickType): T {
        val i = options.indexOf(current).coerceAtLeast(0)
        val step = if (type.isRight) -1 else 1
        return options[(i + step + options.size) % options.size]
    }

    private fun enabledConditions(current: WinCondition): List<WinCondition> {
        val enabled = Duels.config.enabledWinConditions.mapNotNull(WinCondition::byId)
        return WinCondition.entries.filter { it in enabled || it == current }
    }

    private fun timeOptions(current: Int): List<Int> =
        (Duels.config.timeLimitOptionsMinutes + current).filter { it >= 0 }.distinct().sortedWith(compareBy { if (it == 0) Int.MAX_VALUE else it })

    private fun timeLabel(minutes: Int) = if (minutes == 0) "No limit" else "$minutes min"

    private fun conditionIcon(cond: WinCondition): Item = when (cond) {
        WinCondition.DEATH -> Items.WITHER_SKELETON_SKULL
        else -> Items.TOTEM_OF_UNDYING
    }

    /** Fight-relevant item counts shown on a kit's head, in display order. Only non-zero lines are shown. */
    private fun kitCounts(player: ServerPlayerEntity): List<Pair<String, Int>> {
        val groups = linkedMapOf(
            "Totems" to setOf(Items.TOTEM_OF_UNDYING),
            "Golden apples" to setOf(Items.GOLDEN_APPLE),
            "Enchanted golden apples" to setOf(Items.ENCHANTED_GOLDEN_APPLE),
            "Potions" to setOf(Items.POTION, Items.SPLASH_POTION, Items.LINGERING_POTION),
            "End crystals" to setOf(Items.END_CRYSTAL),
            "Obsidian" to setOf(Items.OBSIDIAN),
            "Respawn anchors" to setOf(Items.RESPAWN_ANCHOR),
            "Glowstone" to setOf(Items.GLOWSTONE),
            "Cobwebs" to setOf(Items.COBWEB),
            "Wind charges" to setOf(Items.WIND_CHARGE),
            "XP bottles" to setOf(Items.EXPERIENCE_BOTTLE),
            "Arrows" to setOf(Items.ARROW, Items.SPECTRAL_ARROW, Items.TIPPED_ARROW),
        )
        val counts = HashMap<String, Int>()
        val inv = player.inventory
        for (i in 0 until inv.size()) {
            val stack = inv.getStack(i)
            if (stack.isEmpty) continue
            val group = groups.entries.firstOrNull { stack.item in it.value }?.key ?: continue
            counts.merge(group, stack.count, Int::plus)
        }
        return groups.keys.mapNotNull { name -> counts[name]?.let { name to it } }
    }
}
