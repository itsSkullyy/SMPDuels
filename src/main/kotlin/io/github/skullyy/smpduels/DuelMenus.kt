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
import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.item.Item
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.world.inventory.MenuType
import net.minecraft.server.level.ServerPlayer
import net.minecraft.sounds.SoundEvents
import net.minecraft.network.chat.Component
import net.minecraft.ChatFormatting
import net.minecraft.resources.Identifier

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
    fun openSetup(sender: ServerPlayer, targetId: UUID, targetName: String, initial: DuelSettings, counterOf: DuelRequest? = null) {
        val gui = SimpleGui(MenuType.GENERIC_9x5, sender, false)
        gui.title = Component.literal(if (counterOf != null) "Counter-offer to $targetName" else "Duel $targetName")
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

            gui.setSlot(ACTION_ROW, GuiElementBuilder(Items.CONCRETE.red())
                .setName(Component.literal("Cancel").withStyle(ChatFormatting.RED, ChatFormatting.BOLD))
                .setCallback { _, _, _, _ -> gui.close() })
            gui.setSlot(ACTION_ROW + 4, summaryItem(settings, null, target?.let { ratedLine(sender, it) }))
            if (counterOf == null && Duels.config.teamDuelsEnabled) {
                gui.setSlot(ACTION_ROW + 7, GuiElementBuilder(Items.BANNER.blue())
                    .setName(Component.literal("Make it a team duel ▶").withStyle(ChatFormatting.BLUE, ChatFormatting.BOLD))
                    .addLoreLine(Component.literal("2v2 or 3v3 with $targetName on the other team.").withStyle(ChatFormatting.GRAY))
                    .addLoreLine(Component.literal("Keeps the rules you've picked.").withStyle(ChatFormatting.DARK_GRAY))
                    .setCallback { _, _, _, _ -> DuelTeams.openSetup(sender, DuelManager.player(targetId), settings.copy(teamSize = 2)) })
            }
            val hardcore = settings.stakes == Stakes.HARDCORE
            val send = if (hardcore && sendArmed) {
                GuiElementBuilder(Items.CONCRETE.red())
                    .setName(Component.literal("Click again to send").withStyle(ChatFormatting.DARK_RED, ChatFormatting.BOLD))
                    .addLoreLine(Component.literal("☠ HARDCORE: the loser ${DuelHardcore.fate()}.").withStyle(ChatFormatting.RED))
                    .addLoreLine(Component.literal("That could be you.").withStyle(ChatFormatting.RED))
                    .glow()
            } else {
                GuiElementBuilder(Items.CONCRETE.lime())
                    .setName(Component.literal(if (counterOf != null) "Send counter-offer" else "Send challenge").withStyle(ChatFormatting.GREEN,
                        ChatFormatting.BOLD))
                    .addLoreLine(Component.literal("$targetName gets a request in chat").withStyle(ChatFormatting.GRAY))
                    .addLoreLine(Component.literal("and can view these rules before accepting.").withStyle(ChatFormatting.GRAY))
                    .apply { if (hardcore) addLoreLine(Component.literal("☠ Hardcore: you'll be asked to confirm.").withStyle(ChatFormatting.RED)) }
            }
            gui.setSlot(ACTION_ROW + 8, send
                .setCallback { _, _, _, _ ->
                    if (hardcore && !sendArmed) {
                        sendArmed = true
                        DuelText.sound(sender, SoundEvents.NOTE_BLOCK_BASS, 1.4f, 0.6f)
                        render()
                        return@setCallback
                    }
                    gui.close()
                    val target = DuelManager.player(targetId)
                    if (target == null) {
                        sender.sendSystemMessage(DuelText.error("$targetName is no longer online."))
                    } else {
                        DuelManager.sendRequest(sender, target, settings, counterOf)
                    }
                })
        }
        render()
        gui.open()
    }

    // Request view (target)

    fun openRequestView(target: ServerPlayer, request: DuelRequest) {
        val gui = SimpleGui(MenuType.GENERIC_9x5, target, false)
        gui.title = Component.literal("${request.senderName} challenged you")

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

            gui.setSlot(ACTION_ROW, GuiElementBuilder(Items.CONCRETE.red())
                .setName(Component.literal("Decline").withStyle(ChatFormatting.RED, ChatFormatting.BOLD))
                .setCallback { _, _, _, _ ->
                    gui.close()
                    DuelManager.decline(target, request.senderName)
                })
            gui.setSlot(ACTION_ROW + 2, GuiElementBuilder(Items.CONCRETE.yellow())
                .setName(Component.literal("Counter-offer").withStyle(ChatFormatting.YELLOW, ChatFormatting.BOLD))
                .addLoreLine(Component.literal("Change the rules and send them back.").withStyle(ChatFormatting.GRAY))
                .addLoreLine(Component.literal("This replaces ${request.senderName}'s request.").withStyle(ChatFormatting.GRAY))
                .setCallback { _, _, _, _ -> DuelManager.openCounterOffer(target, request) })
            gui.setSlot(ACTION_ROW + 4, summaryItem(request.settings, request, sender?.let { ratedLine(target, it) }))
            val stakes = request.settings.stakes
            val needed = when (stakes) { Stakes.KEEP -> 0; Stakes.LOOT -> 1; Stakes.HARDCORE -> 2 }
            val accept = when {
                acceptClicks == 0 -> GuiElementBuilder(Items.CONCRETE.lime())
                    .setName(Component.literal("Accept").withStyle(ChatFormatting.GREEN, ChatFormatting.BOLD))
                    .addLoreLine(Component.literal("Next: a final Ready Up with both kits.").withStyle(ChatFormatting.GRAY))
                    .addLoreLine(Component.literal("You return here when the duel ends.").withStyle(ChatFormatting.GRAY))
                    .apply {
                        if (stakes == Stakes.LOOT) addLoreLine(Component.literal("⚠ Loot duel: you'll be asked to confirm.").withStyle(ChatFormatting.RED))
                        if (stakes == Stakes.HARDCORE) addLoreLine(Component.literal("☠ Hardcore duel: you'll be asked to confirm twice.").withStyle(ChatFormatting.RED))
                    }
                acceptClicks == 1 -> GuiElementBuilder(Items.CONCRETE.red())
                    .setName(Component.literal("Click again to accept").withStyle(ChatFormatting.RED, ChatFormatting.BOLD))
                    .addLoreLine(Component.literal("If you lose, ${request.senderName}").withStyle(ChatFormatting.RED))
                    .addLoreLine(Component.literal("takes everything you're carrying.").withStyle(ChatFormatting.RED))
                    .glow()
                else -> GuiElementBuilder(Items.WITHER_SKELETON_SKULL)
                    .setName(Component.literal("Last chance: accept a HARDCORE duel").withStyle(ChatFormatting.DARK_RED, ChatFormatting.BOLD))
                    .addLoreLine(Component.literal("If you lose, you ${DuelHardcore.fateForYou()}.").withStyle(ChatFormatting.RED))
                    .glow()
            }
            gui.setSlot(ACTION_ROW + 8, accept.setCallback { _, _, _, _ ->
                if (acceptClicks < needed) {
                    acceptClicks++
                    DuelText.sound(target, SoundEvents.NOTE_BLOCK_BASS, 1.4f - 0.3f * acceptClicks, 0.6f)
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
        for (i in 0 until gui.size) gui.setSlot(i, GuiElementBuilder(Items.STAINED_GLASS_PANE.gray()).hideTooltip())
        for (i in 18 until 27) gui.setSlot(i, GuiElementBuilder(Items.STAINED_GLASS_PANE.black()).hideTooltip())
    }

    fun kitRow(
        gui: SimpleGui,
        start: Int,
        owner: ServerPlayer,
        label: String,
        viewer: ServerPlayer,
        reopen: () -> Unit,
        beforeView: () -> Unit = {},
    ) {
        val head = GuiElementBuilder(Items.PLAYER_HEAD)
            .setProfile(owner.gameProfile)
            .setName(Component.literal(label).withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD))
            .addLoreLine(Component.literal("❤ ${DuelText.hearts(owner.health)} · Food ${owner.foodData.foodLevel}").withStyle(ChatFormatting.RED))
        kitCounts(owner).forEach { (name, count) ->
            head.addLoreLine(Component.literal("$name: ").withStyle(ChatFormatting.GRAY).append(Component.literal("$count").withStyle(ChatFormatting.WHITE)))
        }
        gui.setSlot(start, head)

        val equipment = listOf(
            EquipmentSlot.HEAD to "No helmet", EquipmentSlot.CHEST to "No chestplate",
            EquipmentSlot.LEGS to "No leggings", EquipmentSlot.FEET to "No boots",
            EquipmentSlot.OFFHAND to "Empty offhand", EquipmentSlot.MAINHAND to "Empty hand",
        )
        equipment.forEachIndexed { i, (slot, emptyName) ->
            gui.setSlot(start + 1 + i, itemOrPlaceholder(owner.getItemBySlot(slot), emptyName))
        }

        gui.setSlot(start + 8, GuiElementBuilder(Items.CHEST)
            .setName(Component.literal("View full inventory").withStyle(ChatFormatting.AQUA))
            .addLoreLine(Component.literal(
                if (owner.uuid == viewer.uuid) "Everything you're carrying right now"
                else "Everything ${owner.name.string} is carrying right now"
            ).withStyle(ChatFormatting.GRAY))
            .setCallback { _, _, _, _ ->
                beforeView()
                InventorySnapshot.capture(owner, setOf(viewer.uuid), 0, 0)
                    .open(viewer, Component.literal("$label (live)"), reopen)
            })
    }

    private fun offlineRow(gui: SimpleGui, start: Int, name: String) {
        gui.setSlot(start, GuiElementBuilder(Items.SKELETON_SKULL)
            .setName(Component.literal("$name is offline").withStyle(ChatFormatting.DARK_GRAY)))
    }

    private val hint = Component.literal("Left-click: next · Right-click: previous").withStyle(ChatFormatting.DARK_GRAY)

    /** One player's head for team menus: health, food and key item counts; click to see everything they carry. */
    fun kitHead(owner: ServerPlayer, label: String, viewer: ServerPlayer, reopen: () -> Unit,
        beforeView: () -> Unit = {}): GuiElementBuilder {
        val head = GuiElementBuilder(Items.PLAYER_HEAD)
            .setProfile(owner.gameProfile)
            .setName(Component.literal(label).withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD))
            .addLoreLine(Component.literal("❤ ${DuelText.hearts(owner.health)} · Food ${owner.foodData.foodLevel}").withStyle(ChatFormatting.RED))
        kitCounts(owner).forEach { (name, count) ->
            head.addLoreLine(Component.literal("$name: ").withStyle(ChatFormatting.GRAY).append(Component.literal("$count").withStyle(ChatFormatting.WHITE)))
        }
        head.addLoreLine(Component.literal("Click to see their whole inventory").withStyle(ChatFormatting.DARK_GRAY))
        return head.setCallback { _, _, _, _ ->
            beforeView()
            InventorySnapshot.capture(owner, setOf(viewer.uuid), 0, 0).open(viewer, Component.literal("$label (live)"), reopen)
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
            .setName(Component.literal("Kit: ${if (kit == null) "Own inventory" else KitManager.name(kit)}").withStyle(ChatFormatting.LIGHT_PURPLE,
                ChatFormatting.BOLD))
        if (kit == null) item.addLoreLine(Component.literal("Fight with what you're carrying.").withStyle(ChatFormatting.GRAY))
        else item.addLoreLine(Component.literal("You both get the same kit on a kit map.").withStyle(ChatFormatting.GRAY))
            .addLoreLine(Component.literal("Your own items are saved and come back after.").withStyle(ChatFormatting.GRAY))
        item.addLoreLine(Component.empty())
        options.forEach { item.addLoreLine(optionLine(if (it == null) "Own inventory" else KitManager.name(it), it == kit)) }
        if (kit != null) item.glow()
        if (onChange != null && options.size > 1 && !settings.isTeam) {
            item.addLoreLine(Component.empty()).addLoreLine(hint)
            item.setCallback { _, type, _, _ ->
                val next = cycle(options, kit, type)
                onChange(if (next == null) settings.copy(kit = null, rounds = 1,
                    location = DuelManager.availableLocations().firstOrNull() ?: DuelLocation.WILD)
                    else settings.copy(kit = next, location = DuelLocation.KIT, stakes = Stakes.KEEP, wager = settings.wager && c.kitWagersEnabled,
                        restocks = false, rounds = if (settings.kit != null) settings.rounds else 1))
            }
        } else if (kits.isEmpty() && kit == null) {
            item.addLoreLine(Component.empty()).addLoreLine(Component.literal("No kit maps are set up yet.").withStyle(ChatFormatting.DARK_GRAY))
        }
        return item
    }

    fun locationItem(settings: DuelSettings, onChange: ((DuelSettings) -> Unit)?): GuiElementBuilder {
        if (settings.location == DuelLocation.KIT) {
            return GuiElementBuilder(Items.END_STONE)
                .setName(Component.literal("Location: Kit map").withStyle(ChatFormatting.AQUA, ChatFormatting.BOLD))
                .addLoreLine(Component.literal("A small map built for this kit, in its own").withStyle(ChatFormatting.GRAY))
                .addLoreLine(Component.literal("dimension. Falling off the map counts as dying.").withStyle(ChatFormatting.GRAY))
                .addLoreLine(Component.literal("Pick Own inventory on the Kit button to change.").withStyle(ChatFormatting.DARK_GRAY))
        }
        val wild = settings.location == DuelLocation.WILD
        val locations = DuelManager.availableLocations().ifEmpty { listOf(settings.location) }
        val item = GuiElementBuilder(if (wild) Items.GRASS_BLOCK else Items.IRON_BARS)
            .setName(Component.literal("Location: ${if (wild) "Wild" else "Arena"}").withStyle(ChatFormatting.AQUA, ChatFormatting.BOLD))
        if (wild) {
            val c = Duels.config
            val size = if (settings.isTeam) c.teamWildBorderBase + c.teamWildBorderPerPlayer * settings.teamSize else c.wildBorderSize
            item.addLoreLine(Component.literal("A random untouched spot ${c.wildMinDistance}–${c.wildMaxDistance}").withStyle(ChatFormatting.GRAY))
                .addLoreLine(Component.literal("blocks out, inside a ${size}×$size border only").withStyle(ChatFormatting.GRAY))
                .addLoreLine(Component.literal("the duelists can see. Everything is put back after.").withStyle(ChatFormatting.GRAY))
                .addLoreLine(Component.literal("No waiting for the arena.").withStyle(ChatFormatting.GRAY))
            if (c.wildBannedItems.isNotEmpty()) {
                item.addLoreLine(Component.literal("Not allowed: lava, flint and steel, fire charges.").withStyle(ChatFormatting.DARK_GRAY))
            }
        } else {
            item.addLoreLine(Component.literal("The server's duel arena. Nobody else").withStyle(ChatFormatting.GRAY))
                .addLoreLine(Component.literal("can interfere with the fight. One duel").withStyle(ChatFormatting.GRAY))
                .addLoreLine(Component.literal("at a time; you may have to queue.").withStyle(ChatFormatting.GRAY))
        }
        item.addLoreLine(Component.empty())
        locations.forEach { item.addLoreLine(optionLine(if (it == DuelLocation.WILD) "Wild" else "Arena", it == settings.location)) }
        if (onChange != null && locations.size > 1) {
            item.addLoreLine(Component.empty()).addLoreLine(hint)
            item.setCallback { _, type, _, _ -> onChange(settings.copy(location = cycle(locations, settings.location, type))) }
        }
        return item
    }

    /** Kit 1v1s: first to any number of round wins (left-click adds one, right-click takes one away); below one is Freeplay. */
    fun roundsItem(settings: DuelSettings, onChange: ((DuelSettings) -> Unit)?): GuiElementBuilder {
        val r = settings.rounds.coerceIn(0, DuelSettings.MAX_ROUNDS)
        val free = r <= 0
        val item = GuiElementBuilder(if (free) Items.CLOCK else Items.TARGET).setCount(r.coerceIn(1, DuelSettings.MAX_ROUNDS))
            .setName(Component.literal("Rounds: " + when { free -> "Freeplay"; r == 1 -> "One round"; else -> "First to $r" }).withStyle(ChatFormatting.GOLD,
                ChatFormatting.BOLD))
        fun gray(s: String) = item.addLoreLine(Component.literal(s).withStyle(ChatFormatting.GRAY))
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
            item.addLoreLine(Component.empty())
                .addLoreLine(Component.literal("Left-click: +1 · Right-click: −1").withStyle(ChatFormatting.DARK_GRAY))
                .addLoreLine(Component.literal("Shift-click: ±5 · Below 1: Freeplay").withStyle(ChatFormatting.DARK_GRAY))
            item.setCallback { _, type, _, _ ->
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
            .setName(Component.literal("Win condition: ${cond.label}").withStyle(ChatFormatting.YELLOW, ChatFormatting.BOLD))
            .addLoreLine(Component.literal(cond.explanation).withStyle(ChatFormatting.GRAY))
        if (settings.isTeam) item.addLoreLine(Component.literal("Team duels: that's when a player is out. Last team standing wins.").withStyle(ChatFormatting.GRAY))
        item.addLoreLine(Component.empty())
        conditions.forEach { item.addLoreLine(optionLine(it.label, it == cond)) }
        if (cond == WinCondition.TOTEMS_EXHAUSTED) item.glow()
        if (onChange != null) {
            item.addLoreLine(Component.empty()).addLoreLine(hint)
            item.setCallback { _, type, _, _ -> onChange(settings.copy(winCondition = cycle(conditions, cond, type))) }
        }
        return item
    }

    fun timeItem(settings: DuelSettings, onChange: ((DuelSettings) -> Unit)?): GuiElementBuilder {
        val times = timeOptions(settings.timeLimitMinutes)
        val minutes = settings.timeLimitMinutes
        val item = GuiElementBuilder(Items.CLOCK)
            .setName(Component.literal("Time limit: ${timeLabel(minutes)}").withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD))
        if (settings.isTeam) {
            item.addLoreLine(Component.literal("When time runs out, the team with more").withStyle(ChatFormatting.GRAY))
                .addLoreLine(Component.literal("players standing wins, then fewer pops,").withStyle(ChatFormatting.GRAY))
                .addLoreLine(Component.literal("then more health. Else a draw.").withStyle(ChatFormatting.GRAY))
        } else {
            item.addLoreLine(Component.literal("When time runs out, fewer totem pops").withStyle(ChatFormatting.GRAY))
                .addLoreLine(Component.literal("wins, then more health. Else a draw.").withStyle(ChatFormatting.GRAY))
        }
        item.addLoreLine(Component.empty())
        times.forEach { item.addLoreLine(optionLine(timeLabel(it), it == minutes)) }
        if (onChange != null) {
            item.addLoreLine(Component.empty()).addLoreLine(hint)
            item.setCallback { _, type, _, _ -> onChange(settings.copy(timeLimitMinutes = cycle(times, minutes, type))) }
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
            Stakes.KEEP -> Items.CHEST to ChatFormatting.GREEN
            Stakes.LOOT -> Items.GOLD_BLOCK to ChatFormatting.RED
            Stakes.HARDCORE -> Items.WITHER_SKELETON_SKULL to ChatFormatting.DARK_RED
        }
        val item = GuiElementBuilder(icon).setName(Component.literal("Stakes: ${stake.label}").withStyle(color, ChatFormatting.BOLD))
        when {
            stake == Stakes.KEEP -> item.addLoreLine(Component.literal("Everyone keeps what they have left.").withStyle(ChatFormatting.GRAY))
                .addLoreLine(Component.literal("Used items are still gone for real.").withStyle(ChatFormatting.GRAY))
            team -> {
                item.addLoreLine(Component.literal("Each eliminated player's items go to").withStyle(ChatFormatting.GRAY))
                    .addLoreLine(Component.literal("whoever eliminated them (after the duel).").withStyle(ChatFormatting.GRAY))
                if (stake == Stakes.HARDCORE) item.addLoreLine(Component.literal("Every eliminated player ${DuelHardcore.fate()}.").withStyle(ChatFormatting.RED))
            }
            stake == Stakes.LOOT -> item.addLoreLine(Component.literal("The winner takes EVERYTHING the loser").withStyle(ChatFormatting.GRAY))
                .addLoreLine(Component.literal("still has: inventory, armor, offhand.").withStyle(ChatFormatting.GRAY))
            else -> item.addLoreLine(Component.literal("The winner takes EVERYTHING the loser").withStyle(ChatFormatting.GRAY))
                .addLoreLine(Component.literal("still has, and the loser ${DuelHardcore.fate()}.").withStyle(ChatFormatting.RED))
        }
        if (stake == Stakes.HARDCORE) item.addLoreLine(Component.literal("Time-outs, crashes and double KOs are draws.").withStyle(ChatFormatting.DARK_GRAY))
        item.addLoreLine(Component.empty())
        options.forEach { item.addLoreLine(optionLine(it.label, it == stake)) }
        if (stake != Stakes.KEEP) item.glow()
        if (onChange != null && options.size > 1) {
            item.addLoreLine(Component.empty()).addLoreLine(hint)
            item.setCallback { _, type, _, _ -> onChange(settings.copy(stakes = cycle(options, stake, type))) }
        } else if (!config.lootEnabled) {
            item.addLoreLine(Component.empty()).addLoreLine(Component.literal("Loot duels are disabled on this server.").withStyle(ChatFormatting.DARK_GRAY))
        }
        return item
    }

    fun wagerItem(settings: DuelSettings, onChange: ((DuelSettings) -> Unit)?): GuiElementBuilder {
        val config = Duels.config
        val wager = settings.wager
        val item = GuiElementBuilder(if (wager) Items.EMERALD else Items.DYE.gray())
            .setName(Component.literal("Wager: ${if (wager) "On" else "Off"}").withStyle(if (wager) ChatFormatting.GOLD else ChatFormatting.GRAY, ChatFormatting.BOLD))
        when {
            !settings.isTeam -> item.addLoreLine(Component.literal("Before the fight, both players put").withStyle(ChatFormatting.GRAY))
                .addLoreLine(Component.literal("items on a table. Winner takes both.").withStyle(ChatFormatting.GRAY))
            config.teamWagerMode == TeamWagerMode.POOL -> item.addLoreLine(Component.literal("Everyone puts items into one pool.").withStyle(ChatFormatting.GRAY))
                .addLoreLine(Component.literal("The winning team takes turns picking.").withStyle(ChatFormatting.GRAY))
            else -> item.addLoreLine(Component.literal("Each player wagers against one random").withStyle(ChatFormatting.GRAY))
                .addLoreLine(Component.literal("opponent. Winning team takes both sides.").withStyle(ChatFormatting.GRAY))
        }
        item.addLoreLine(Component.literal("Draw or cancel: everyone gets theirs back.").withStyle(ChatFormatting.GRAY))
            .addLoreLine(Component.empty())
            .addLoreLine(optionLine("Off", !wager))
            .addLoreLine(optionLine("On", wager))
        if (wager) item.glow()
        if (settings.kit != null && !config.kitWagersEnabled && !wager) {
            item.addLoreLine(Component.empty()).addLoreLine(Component.literal("Wagers are off for kit duels on this server.").withStyle(ChatFormatting.DARK_GRAY))
        } else if (onChange != null && (config.wagersEnabled || wager)) {
            item.addLoreLine(Component.empty()).addLoreLine(Component.literal("Click to switch").withStyle(ChatFormatting.DARK_GRAY))
            item.setCallback { _, _, _, _ -> onChange(settings.copy(wager = !wager)) }
        } else if (!config.wagersEnabled) {
            item.addLoreLine(Component.empty()).addLoreLine(Component.literal("Wagers are disabled on this server.").withStyle(ChatFormatting.DARK_GRAY))
        }
        return item
    }

    /** Null when spectating is disabled on the server. */
    fun spectatorsItem(settings: DuelSettings, onChange: ((DuelSettings) -> Unit)?): GuiElementBuilder? {
        if (!Duels.config.spectatorsEnabled) return null
        val open = settings.allowSpectators
        val item = GuiElementBuilder(if (open) Items.SPYGLASS else Items.TINTED_GLASS)
            .setName(Component.literal("Spectators: ${if (open) "Allowed" else "Private"}").withStyle(if (open) ChatFormatting.AQUA else ChatFormatting.GRAY,
                ChatFormatting.BOLD))
            .addLoreLine(Component.literal(if (open) "Anyone can watch with /duel spectate," else "Nobody can watch, and the duel").withStyle(ChatFormatting.GRAY))
            .addLoreLine(Component.literal(if (open) "and the duel may be announced in chat." else "isn't announced in chat.").withStyle(ChatFormatting.GRAY))
            .addLoreLine(Component.empty())
            .addLoreLine(optionLine("Allowed", open))
            .addLoreLine(optionLine("Private", !open))
        if (onChange != null) {
            item.addLoreLine(Component.empty()).addLoreLine(Component.literal("Click to switch").withStyle(ChatFormatting.DARK_GRAY))
            item.setCallback { _, _, _, _ -> onChange(settings.copy(allowSpectators = !open)) }
        }
        return item
    }

    /** Rules: bans and health display. Editable in setup menus (opens the Rules page), read-only elsewhere. */
    fun rulesItem(gui: SimpleGui, settings: DuelSettings, onChange: ((DuelSettings) -> Unit)?): GuiElementBuilder {
        val toggled = DuelBans.toggles().count { it.id in settings.bans }
        val item = GuiElementBuilder(if (toggled > 0) Items.IRON_BARS else Items.SHIELD)
            .setName(Component.literal("Rules: ${if (toggled == 0) "no extra bans" else "$toggled ban${if (toggled == 1) "" else "s"}"}" +
                (if (settings.restocks) " · restocks" else "") +
                (if (DuelBans.healthShown(settings)) "" else " · health hidden")).withStyle(ChatFormatting.LIGHT_PURPLE, ChatFormatting.BOLD))
        DuelBans.describe(settings).forEach { item.addLoreLine(Component.literal(it).withStyle(ChatFormatting.GRAY)) }
        if (onChange != null) {
            item.addLoreLine(Component.empty()).addLoreLine(Component.literal("Click to change").withStyle(ChatFormatting.DARK_GRAY))
            item.setCallback { _, _, _, _ -> openRules(gui, settings) { changed -> onChange(changed) } }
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
            .setName(Component.literal("Size: ${settings.teamSize}v${settings.teamSize}").withStyle(ChatFormatting.WHITE, ChatFormatting.BOLD))
            .addLoreLine(Component.literal("Players per team.").withStyle(ChatFormatting.GRAY))
            .addLoreLine(Component.empty())
            .addLoreLine(optionLine("2v2", settings.teamSize == 2))
            .addLoreLine(optionLine("3v3", settings.teamSize == 3))
        if (onChange != null) {
            size.addLoreLine(Component.empty()).addLoreLine(Component.literal("Click to switch (3v3 → 2v2 removes the third players)").withStyle(ChatFormatting.DARK_GRAY))
            size.setCallback { _, _, _, _ -> onChange(settings.copy(teamSize = if (settings.teamSize == 2) 3 else 2)) }
        }
        gui.setSlot(start, size)
        gui.setSlot(start + 1, locationItem(settings, onChange))
        gui.setSlot(start + 2, conditionItem(settings, onChange))
        gui.setSlot(start + 3, timeItem(settings, onChange))
        gui.setSlot(start + 4, stakesItem(settings, onChange))
        gui.setSlot(start + 5, wagerItem(settings, onChange))

        val ff = settings.friendlyFire
        val ffItem = GuiElementBuilder(if (ff) Items.FLINT_AND_STEEL else Items.TOTEM_OF_UNDYING)
            .setName(Component.literal("Friendly fire: ${if (ff) "On" else "Off"}").withStyle(if (ff) ChatFormatting.RED else ChatFormatting.GREEN,
                ChatFormatting.BOLD))
            .addLoreLine(Component.literal(if (ff) "Teammates can hurt each other" else "Teammates can't hurt each other").withStyle(ChatFormatting.GRAY))
            .addLoreLine(Component.literal("(hits, arrows, crystals, potions).").withStyle(ChatFormatting.GRAY))
            .addLoreLine(Component.empty())
            .addLoreLine(optionLine("Off", !ff))
            .addLoreLine(optionLine("On", ff))
        if (onChange != null) {
            ffItem.addLoreLine(Component.empty()).addLoreLine(Component.literal("Click to switch").withStyle(ChatFormatting.DARK_GRAY))
            ffItem.setCallback { _, _, _, _ -> onChange(settings.copy(friendlyFire = !ff)) }
        }
        gui.setSlot(start + 6, ffItem)

        val ls = settings.lastStand
        val c = Duels.config
        val lsItem = GuiElementBuilder(if (ls) Items.SHIELD else Items.WOODEN_SWORD)
            .setName(Component.literal("Last stand: ${if (ls) "On" else "Off"}").withStyle(if (ls) ChatFormatting.GOLD else ChatFormatting.GRAY, ChatFormatting.BOLD))
            .addLoreLine(Component.literal("The last player of a team gets").withStyle(ChatFormatting.GRAY))
            .addLoreLine(Component.literal("Resistance ${roman(c.lastStandResistanceLevel)} while ${c.lastStandMinOpponents}+ opponents").withStyle(ChatFormatting.GRAY))
            .addLoreLine(Component.literal("are still up, so a 1v2 isn't hopeless.").withStyle(ChatFormatting.GRAY))
            .addLoreLine(Component.empty())
            .addLoreLine(optionLine("On", ls))
            .addLoreLine(optionLine("Off", !ls))
        if (onChange != null) {
            lsItem.addLoreLine(Component.empty()).addLoreLine(Component.literal("Click to switch").withStyle(ChatFormatting.DARK_GRAY))
            lsItem.setCallback { _, _, _, _ -> onChange(settings.copy(lastStand = !ls)) }
        }
        gui.setSlot(start + 7, lsItem)
        gui.setSlot(start + 8, spectatorsItem(settings, onChange)
            ?: GuiElementBuilder(Items.STAINED_GLASS_PANE.gray()).setName(Component.literal("Spectating is off on this server").withStyle(ChatFormatting.DARK_GRAY)))
    }

    private fun roman(n: Int) = when (n) { 1 -> "I"; 2 -> "II"; 3 -> "III"; 4 -> "IV"; 5 -> "V"; else -> n.toString() }

    /**
     * The Rules page: per-duel bans (DuelConfig.duelRuleToggles) and, when the server allows choosing, the health display.
     * Changes apply straight away; Done goes back to the setup menu.
     */
    fun openRules(parent: SimpleGui, initial: DuelSettings, onChange: (DuelSettings) -> Unit) {
        val player = parent.player
        val gui = SimpleGui(MenuType.GENERIC_9x6, player, false)
        gui.title = Component.literal("Duel rules")
        var settings = initial
        lateinit var render: () -> Unit
        render = {
            for (i in 0 until gui.size) gui.setSlot(i, GuiElementBuilder(Items.STAINED_GLASS_PANE.gray()).hideTooltip())
            DuelBans.toggles().take(36).forEachIndexed { i, toggle ->
                val banned = toggle.id in settings.bans
                val icon = Identifier.tryParse(toggle.icon)?.let { BuiltInRegistries.ITEM.getValue(it) }
                    ?.takeIf { it != Items.AIR } ?: Items.BARRIER
                val item = GuiElementBuilder(icon)
                    .setName(Component.literal(toggle.name.ifBlank { toggle.id }).withStyle(if (banned) ChatFormatting.RED else ChatFormatting.GREEN,
                        ChatFormatting.BOLD))
                    .addLoreLine(Component.literal(if (banned) "✖ Banned in this duel" else "✔ Allowed").withStyle(if (banned) ChatFormatting.RED else ChatFormatting.GREEN))
                    .addLoreLine(Component.empty())
                    .addLoreLine(Component.literal("Click to ${if (banned) "allow" else "ban"}").withStyle(ChatFormatting.DARK_GRAY))
                    .hideDefaultTooltip()
                    .setCallback { _, _, _, _ ->
                        if (!banned && toggle.id == "totem" && settings.winCondition != WinCondition.DEATH) {
                            player.sendSystemMessage(DuelText.error("The win condition counts totems. Set it to To the death first."), true)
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
                val info = GuiElementBuilder(Items.BARRIER).setName(Component.literal("Always banned on this server").withStyle(ChatFormatting.RED,
                    ChatFormatting.BOLD))
                global.forEach { info.addLoreLine(Component.literal("• " + it.substringAfter(':').replace('_', ' ')).withStyle(ChatFormatting.GRAY)) }
                gui.setSlot(39, info)
            }
            if (settings.kit == null) {
                gui.setSlot(36, GuiElementBuilder(Items.PAPER)
                    .setName(Component.literal("Carrying something banned?").withStyle(ChatFormatting.YELLOW, ChatFormatting.BOLD))
                    .addLoreLine(Component.literal("It doesn't stop the duel: when the fight").withStyle(ChatFormatting.GRAY))
                    .addLoreLine(Component.literal("starts it's moved to your /duel spoils,").withStyle(ChatFormatting.GRAY))
                    .addLoreLine(Component.literal("safe from Loot, to collect afterwards.").withStyle(ChatFormatting.GRAY)))
            }
            if (settings.kit == null && config.restocksEnabled) {
                val on = settings.restocks
                gui.setSlot(37, GuiElementBuilder(if (on) Items.SHULKER_BOX else Items.ENDER_CHEST)
                    .setName(Component.literal("Restocks: ${if (on) "On" else "Off"}").withStyle(if (on) ChatFormatting.LIGHT_PURPLE else ChatFormatting.GRAY,
                        ChatFormatting.BOLD))
                    .addLoreLine(Component.literal("Place and open shulker boxes and ender").withStyle(ChatFormatting.GRAY))
                    .addLoreLine(Component.literal("chests mid-fight (only you and teammates").withStyle(ChatFormatting.GRAY))
                    .addLoreLine(Component.literal("can open yours; ender chests are take-only).").withStyle(ChatFormatting.GRAY))
                    .addLoreLine(Component.literal("Placed boxes come back to you at the end;").withStyle(ChatFormatting.GRAY))
                    .addLoreLine(Component.literal("under Loot, a loser's go to the winner.").withStyle(ChatFormatting.GRAY))
                    .addLoreLine(Component.empty())
                    .addLoreLine(optionLine("Off", !on))
                    .addLoreLine(optionLine("On", on))
                    .addLoreLine(Component.empty())
                    .addLoreLine(Component.literal("Click to switch").withStyle(ChatFormatting.DARK_GRAY))
                    .also { if (on) it.glow() }
                    .setCallback { _, _, _, _ ->
                        settings = settings.copy(restocks = !on)
                        onChange(settings)
                        DuelText.sound(player, SoundEvents.UI_BUTTON_CLICK, 1.2f, 0.4f)
                        render()
                    })
            }
            if (config.healthIndicators == HealthIndicators.PER_DUEL) {
                val shown = settings.healthDisplay
                gui.setSlot(41, GuiElementBuilder(if (shown) Items.GLISTERING_MELON_SLICE else Items.MELON_SEEDS)
                    .setName(Component.literal("Health display: ${if (shown) "On" else "Off"}").withStyle(if (shown) ChatFormatting.RED else ChatFormatting.GRAY,
                        ChatFormatting.BOLD))
                    .addLoreLine(Component.literal("Health bossbars and hearts above heads.").withStyle(ChatFormatting.GRAY))
                    .addLoreLine(Component.empty())
                    .addLoreLine(optionLine("On", shown))
                    .addLoreLine(optionLine("Off", !shown))
                    .addLoreLine(Component.empty())
                    .addLoreLine(Component.literal("Click to switch").withStyle(ChatFormatting.DARK_GRAY))
                    .setCallback { _, _, _, _ ->
                        settings = settings.copy(healthDisplay = !shown)
                        onChange(settings)
                        DuelText.sound(player, SoundEvents.UI_BUTTON_CLICK, 1.2f, 0.4f)
                        render()
                    })
            }
            gui.setSlot(49, GuiElementBuilder(Items.CONCRETE.lime())
                .setName(Component.literal("Done").withStyle(ChatFormatting.GREEN, ChatFormatting.BOLD))
                .setCallback { _, _, _, _ -> parent.open() })
        }
        render()
        gui.open()
    }

    /** "Rated" / "Unrated: ..." for a duel between [viewer] and [other]. */
    private fun ratedLine(viewer: ServerPlayer, other: ServerPlayer): String? =
        viewer.level().server?.let { DuelStats.ratedPreview(it, viewer, other) }

    private fun summaryItem(settings: DuelSettings, request: DuelRequest?, rated: String? = null): GuiElementBuilder {
        val item = GuiElementBuilder(Items.WRITABLE_BOOK)
            .setName(Component.literal("Rules").withStyle(ChatFormatting.WHITE, ChatFormatting.BOLD))
            .addLoreLine(Component.literal(settings.summary()).withStyle(ChatFormatting.GRAY))
            .addLoreLine(Component.empty())
            .addLoreLine(Component.literal("• Items you use are gone for real.").withStyle(ChatFormatting.GRAY))
            .addLoreLine(Component.literal("• Nobody actually dies or drops loot.").withStyle(ChatFormatting.GRAY))
            .addLoreLine(Component.literal("• You return to where you were after.").withStyle(ChatFormatting.GRAY))
            .addLoreLine(Component.literal("• Leaving mid-fight counts as a loss.").withStyle(ChatFormatting.GRAY))
            .apply {
                if (settings.stakes == Stakes.LOOT) addLoreLine(Component.literal("• LOOT: loser's whole inventory goes to the winner.").withStyle(ChatFormatting.RED))
                if (settings.stakes == Stakes.HARDCORE) addLoreLine(Component.literal("• HARDCORE: the winner takes everything and the loser ${DuelHardcore.fate()}.").withStyle(ChatFormatting.DARK_RED))
                if (settings.wager) addLoreLine(Component.literal("• WAGER: winner takes both wagers.").withStyle(ChatFormatting.GOLD))
            }
            .hideDefaultTooltip()
        if (rated != null) {
            item.addLoreLine(Component.empty()).addLoreLine(Component.literal("⚖ $rated").withStyle(if (rated == "Rated") ChatFormatting.AQUA else ChatFormatting.DARK_GRAY))
        }
        if (request != null) {
            item.addLoreLine(Component.empty())
                .addLoreLine(Component.literal("Expires in ${DuelManager.secondsUntilExpiry(request)}s").withStyle(ChatFormatting.DARK_GRAY))
        }
        return item
    }

    private fun itemOrPlaceholder(stack: ItemStack, emptyName: String): GuiElementBuilder =
        if (stack.isEmpty) GuiElementBuilder(Items.STAINED_GLASS_PANE.lightGray()).setName(Component.literal(emptyName).withStyle(ChatFormatting.DARK_GRAY))
        else GuiElementBuilder.from(stack.copy())

    fun optionLine(label: String, selected: Boolean): Component =
        if (selected) Component.literal("▶ $label").withStyle(ChatFormatting.GREEN) else Component.literal("  $label").withStyle(ChatFormatting.DARK_GRAY)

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
    private fun kitCounts(player: ServerPlayer): List<Pair<String, Int>> {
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
        for (i in 0 until inv.getContainerSize()) {
            val stack = inv.getItem(i)
            if (stack.isEmpty) continue
            val group = groups.entries.firstOrNull { stack.item in it.value }?.key ?: continue
            counts.merge(group, stack.count, Int::plus)
        }
        return groups.keys.mapNotNull { name -> counts[name]?.let { name to it } }
    }
}
