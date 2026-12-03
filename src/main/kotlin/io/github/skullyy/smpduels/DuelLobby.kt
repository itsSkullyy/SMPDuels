package io.github.skullyy.smpduels

import eu.pb4.sgui.api.ClickType
import eu.pb4.sgui.api.elements.GuiElementBuilder
import eu.pb4.sgui.api.gui.SimpleGui
import io.github.skullyy.smpduels.data.DuelSavedState
import io.github.skullyy.smpduels.kit.KitManager
import io.github.skullyy.smpduels.kit.KitMaps
import io.github.skullyy.smpduels.model.Matchup
import io.github.skullyy.smpduels.model.Stakes
import io.github.skullyy.smpduels.wild.WildSearch
import java.util.UUID
import net.minecraft.component.DataComponentTypes
import net.minecraft.component.type.ContainerComponent
import net.minecraft.inventory.Inventory
import net.minecraft.inventory.SimpleInventory
import net.minecraft.item.ItemStack
import net.minecraft.item.Items
import net.minecraft.registry.tag.ItemTags
import net.minecraft.screen.ScreenHandlerType
import net.minecraft.screen.slot.Slot
import net.minecraft.server.MinecraftServer
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.sound.SoundEvents
import net.minecraft.text.Text
import net.minecraft.util.Formatting
import net.minecraft.util.collection.DefaultedList

/**
 * The step between "accepted" and "teleported". Every player is reserved, their inventories are locked, and the
 * arena is held while they go through:
 *  1. WAGER (only if wagers are on): put items on the table, from the inventory, ender chest or inside shulker boxes.
 *     1v1: you and your opponent. Team duels (DuelConfig.teamWagerMode): PAIRS = each player wagers against one random
 *     opponent, as in a 1v1; POOL = everyone's items go into one pool that the winning team drafts from.
 *  2. READY: a final Ready Up showing every kit, the rules and the wagers. Everyone must click Ready.
 *
 * Cancels (and returns every wagered item) if a menu is closed, someone logs out, the timer runs out, someone tries to
 * drop an item during Ready Up, or anyone's items change during Ready Up.
 */
class DuelLobby(val matchup: Matchup, private val server: MinecraftServer, createdTick: Int) {
    enum class Stage { WAGER, READY, LOCATING }

    var stage = Stage.WAGER
        private set
    var stageStartTick = createdTick
        private set
    /** Wild duels: the spot search, started when the lobby opens so it's usually done by the time everyone is ready. */
    var search: WildSearch? = null
    /** Kit duels: the map copy reserved for this match (pasted while everyone is in Ready Up). */
    var kitSlot: KitMaps.Slot? = null

    val settings get() = matchup.settings
    val members: List<UUID> = matchup.uuids
    private val isTeam = matchup.isTeam
    private val pool = isTeam && Duels.config.teamWagerMode == TeamWagerMode.POOL

    /**
     * Wager partners. 1v1: the two players. Team PAIRS: each team-0 player with a random team-1 player.
     * Empty for POOL. Passed on to the duel so the payout knows the pairs.
     */
    val wagerPairs: List<Pair<UUID, UUID>> = when {
        !isTeam -> listOf(matchup.team(0)[0].uuid to matchup.team(1)[0].uuid)
        pool -> emptyList()
        else -> matchup.team(0).map { it.uuid }.zip(matchup.team(1).map { it.uuid }.shuffled())
    }
    private fun partner(uuid: UUID): UUID? = wagerPairs.firstOrNull { it.first == uuid || it.second == uuid }
        ?.let { if (it.first == uuid) it.second else it.first }
    /** 1v1 only: the other player. */
    fun other(uuid: UUID): UUID = members.first { it != uuid }
    fun nameOf(uuid: UUID) = matchup.nameOf(uuid)
    fun allPlayers(): List<ServerPlayerEntity> = members.mapNotNull(::player)

    /** Set while the mod itself closes menus, so onClose doesn't treat it as a player cancelling. */
    private var closingOnPurpose = false
    /** The main menu (wager table or Ready Up) for each player. */
    private val guis = HashMap<UUID, SimpleGui>()
    /**
     * Players currently in a sub-menu of the lobby (wager picker, full-inventory view). Their main menu was replaced,
     * not closed. If they Esc out of the sub-menu, tick() puts them back on the main menu.
     */
    private val inSubMenu = HashSet<UUID>()

    // wager
    private val tables = HashMap<UUID, SimpleInventory>()
    private val wagerReady = HashSet<UUID>()
    private var readyLockedUntil = 0
    /** After lock-in the tables are empty and escrow (saved state) is the only copy of the wagers. */
    private var locked = false

    // ready up
    private val finalReady = HashSet<UUID>()
    private val shownItems = HashMap<UUID, List<Pair<ItemStack, Int>>>()

    private fun player(uuid: UUID) = server.playerManager.getPlayer(uuid)
    private val now get() = server.ticks
    private fun state() = DuelSavedState.get(server)

    fun timeoutTicks(): Int = 20 * when (stage) {
        Stage.WAGER -> Duels.config.wagerTimeoutSeconds
        Stage.READY -> when {
            matchup.quick -> Duels.config.quickReadySeconds.coerceAtLeast(5)
            matchup.kitQueue != null -> Duels.config.kitQueueReadySeconds.coerceAtLeast(5)
            else -> Duels.config.readyTimeoutSeconds
        }
        Stage.LOCATING -> Duels.config.wildSearchTimeoutSeconds
    }
    /** Who hasn't clicked Ready yet (blamed when Ready Up times out). */
    fun notReady(): List<UUID> = if (stage == Stage.READY) members.filter { it !in finalReady } else members.filter { it !in wagerReady }

    fun secondsLeft(): Int = ((stageStartTick + timeoutTicks() - now + 19) / 20).coerceAtLeast(0)

    fun start() {
        if (settings.wager) openWager() else openReady()
    }

    // Wager table

    private fun openWager() {
        stage = Stage.WAGER
        stageStartTick = now
        for (uuid in members) {
            val table = SimpleInventory(TABLE_SIZE)
            table.addListener { onTableChanged(uuid) }
            tables[uuid] = table
        }
        for (uuid in members) {
            val viewer = player(uuid) ?: continue
            val title = partner(uuid)?.let { "Wager vs ${nameOf(it)}" } ?: "Wager pool"
            val gui = mainGui(viewer, ScreenHandlerType.GENERIC_9X6, title)
            guis[uuid] = gui
            // Your side: real slots backed by your table, so items move like in a chest (drag or shift-click).
            val table = tables[uuid]!!
            for (i in 0 until TABLE_SIZE) gui.setSlotRedirect(mySlot(i), Slot(table, i, 0, 0))
            renderWager(uuid)
            gui.open()
        }
        notifyAll(DuelText.info(when {
            !isTeam -> "Put your wager on the table, then click Ready. The winner takes both sides."
            pool -> "Put your wager in the pool, then click Ready. The winning team drafts from the whole pool."
            else -> "Put your wager on the table, then click Ready. You're wagering against one opponent: if your team wins, you take both sides."
        }))
    }

    private fun onTableChanged(owner: UUID) {
        if (locked || stage != Stage.WAGER) return
        // Anti-scam: any change un-readies everyone and locks the Ready button briefly.
        if (wagerReady.isNotEmpty()) notifyAll(DuelText.info("A wager changed, everyone must click Ready again."))
        wagerReady.clear()
        readyLockedUntil = now + READY_LOCK_TICKS
        // Mirror into saved escrow so a crash right now still returns these items.
        state().setEscrow(owner, tables[owner]!!.heldStacks)
        members.forEach(::renderWager)
    }

    private fun renderWager(uuid: UUID) {
        if (stage != Stage.WAGER) return
        val gui = guis[uuid] ?: return
        val viewer = player(uuid) ?: return
        val partnerId = partner(uuid)

        for (row in 0 until 5) gui.setSlot(row * 9 + 4, GuiElementBuilder(Items.BLACK_STAINED_GLASS_PANE).hideTooltip())
        // The right side: your wager partner's table, or (pool) everyone else's items.
        val right: List<ItemStack> = if (partnerId != null) tables[partnerId]?.heldStacks ?: emptyList()
            else members.filter { it != uuid }.flatMap { tables[it]?.heldStacks ?: emptyList() }.filterNot { it.isEmpty }
        gui.setSlot(22, GuiElementBuilder(Items.GOLD_INGOT)
            .setName(Text.literal(if (partnerId != null) "← Yours   ·   ${nameOf(partnerId)}'s →" else "← Yours   ·   The rest of the pool →").formatted(Formatting.GOLD))
            .apply { if (partnerId == null && right.size > TABLE_SIZE) addLoreLine(Text.literal("+${right.size - TABLE_SIZE} more stacks in the pool").formatted(Formatting.GRAY)) })
        for (i in 0 until TABLE_SIZE) {
            val stack = right.getOrNull(i) ?: ItemStack.EMPTY
            gui.setSlot(theirSlot(i), if (stack.isEmpty) GuiElementBuilder(Items.AIR) else GuiElementBuilder.from(stack.copy()))
        }

        for (i in 45 until 54) gui.setSlot(i, GuiElementBuilder(Items.GRAY_STAINED_GLASS_PANE).hideTooltip())
        gui.setSlot(45, GuiElementBuilder(Items.RED_CONCRETE)
            .setName(Text.literal("Cancel duel").formatted(Formatting.RED, Formatting.BOLD))
            .addLoreLine(Text.literal("Everyone gets their items back.").formatted(Formatting.GRAY))
            .setCallback { _, _, _ -> DuelManager.cancelLobby(this, "${nameOf(uuid)} cancelled", blame = listOf(uuid)) })

        gui.setSlot(46, GuiElementBuilder(Items.ENDER_CHEST)
            .setName(Text.literal("Add from…").formatted(Formatting.LIGHT_PURPLE, Formatting.BOLD))
            .addLoreLine(Text.literal("Pick items from your inventory,").formatted(Formatting.GRAY))
            .addLoreLine(Text.literal("ender chest, or inside shulker boxes.").formatted(Formatting.GRAY))
            .addLoreLine(Text.literal("Works even with a full inventory.").formatted(Formatting.GRAY))
            .setCallback { _, _, _ -> openPicker(uuid, PickerView.ENDER_CHEST) })

        val lockLeft = readyLockedUntil - now
        val mine = uuid in wagerReady
        val readyButton = when {
            mine -> GuiElementBuilder(Items.LIME_STAINED_GLASS_PANE)
                .setName(Text.literal("Ready ✔").formatted(Formatting.GREEN, Formatting.BOLD))
                .addLoreLine(Text.literal("Click to un-ready.").formatted(Formatting.GRAY))
            lockLeft > 0 -> GuiElementBuilder(Items.GRAY_CONCRETE)
                .setName(Text.literal("Wager changed, wait ${(lockLeft + 19) / 20}s").formatted(Formatting.GRAY))
            else -> GuiElementBuilder(Items.LIME_CONCRETE)
                .setName(Text.literal("Ready").formatted(Formatting.GREEN, Formatting.BOLD))
                .addLoreLine(Text.literal("Lock in what's on the table now.").formatted(Formatting.GRAY))
        }
        gui.setSlot(48, readyButton.setCallback { _, _, _ -> clickWagerReady(uuid, viewer) })

        val how = GuiElementBuilder(Items.BOOK).setName(Text.literal("How wagers work").formatted(Formatting.WHITE, Formatting.BOLD))
            .addLoreLine(Text.literal("• Put items on your side (left), or use").formatted(Formatting.GRAY))
            .addLoreLine(Text.literal("  Add from… for your ender chest / shulkers.").formatted(Formatting.GRAY))
        when {
            !isTeam -> how.addLoreLine(Text.literal("• Winner takes both sides.").formatted(Formatting.GRAY))
            pool -> how.addLoreLine(Text.literal("• Everything goes into one pool. The winning").formatted(Formatting.GRAY))
                .addLoreLine(Text.literal("  team takes turns picking items from it.").formatted(Formatting.GRAY))
            else -> how.addLoreLine(Text.literal("• You wager against ${partnerId?.let(::nameOf) ?: "?"}. If your team").formatted(Formatting.GRAY))
                .addLoreLine(Text.literal("  wins, you take both sides.").formatted(Formatting.GRAY))
        }
        how.addLoreLine(Text.literal("• Draw or cancel: items come back to you.").formatted(Formatting.GRAY))
            .addLoreLine(Text.literal("• Any change un-readies everyone.").formatted(Formatting.GRAY))
            .addLoreLine(Text.literal("• Wagered items aren't in your fight kit.").formatted(Formatting.GRAY))
            .addLoreLine(Text.empty())
            .addLoreLine(Text.literal("Closes in ${secondsLeft()}s").formatted(Formatting.DARK_GRAY))
        gui.setSlot(49, how)

        if (!isTeam && partnerId != null) {
            val theirs = partnerId in wagerReady
            gui.setSlot(50, GuiElementBuilder(if (theirs) Items.LIME_DYE else Items.GRAY_DYE)
                .setName(Text.literal("${nameOf(partnerId)}: ${if (theirs) "Ready ✔" else "Not ready"}")
                    .formatted(if (theirs) Formatting.GREEN else Formatting.GRAY)))
        } else {
            gui.setSlot(50, readyCount(wagerReady))
        }
    }

    /** "Ready: 3/4" with who's still missing. */
    private fun readyCount(ready: Set<UUID>): GuiElementBuilder {
        val all = ready.size == members.size
        val item = GuiElementBuilder(if (all) Items.LIME_DYE else Items.GRAY_DYE)
            .setName(Text.literal("Ready: ${ready.size}/${members.size}").formatted(if (all) Formatting.GREEN else Formatting.GRAY, Formatting.BOLD))
        members.forEach { u ->
            item.addLoreLine(Text.literal((if (u in ready) "✔ " else "… ") + nameOf(u)).formatted(if (u in ready) Formatting.GREEN else Formatting.GRAY))
        }
        return item
    }

    private fun clickWagerReady(uuid: UUID, viewer: ServerPlayerEntity) {
        if (uuid in wagerReady) {
            wagerReady -= uuid
        } else {
            if (readyLockedUntil > now) {
                DuelText.sound(viewer, SoundEvents.BLOCK_NOTE_BLOCK_BASS, 0.6f)
                return
            }
            wagerReady += uuid
            DuelText.sound(viewer, SoundEvents.UI_BUTTON_CLICK, 1.2f, 0.4f)
        }
        if (wagerReady.size == members.size) {
            lockWagers()
            return openReady()
        }
        members.forEach(::renderWager)
    }

    /** Everyone ready: the table contents become escrow and the tables are emptied so nothing can be taken back. */
    private fun lockWagers() {
        locked = true
        for ((owner, table) in tables) {
            state().setEscrow(owner, table.heldStacks)
            table.clear()
        }
    }

    /** Cancel during the wager table: give every item on the tables back to its owner. */
    fun refundTables() {
        // Once locked, the tables are empty and escrow is the only copy; DuelManager refunds escrow separately.
        if (locked) return
        locked = true
        for ((owner, table) in tables) {
            val items = table.heldStacks.filterNot { it.isEmpty }.map(ItemStack::copy)
            table.clear()
            state().takeEscrow(owner)
            DuelStakes.deliver(server, owner, items, "wager returned")
        }
        tables.clear()
    }

    // Wager picker (inventory / ender chest / shulker)

    private enum class PickerView { INVENTORY, ENDER_CHEST, SHULKER }

    /** Where a shulker box being browsed lives, plus a copy to make sure it's still the same box on every click. */
    private data class ShulkerRef(val inEnderChest: Boolean, val slot: Int, var expected: ItemStack)

    private fun openPicker(uuid: UUID, initial: PickerView) {
        val viewer = player(uuid) ?: return
        val gui = SimpleGui(ScreenHandlerType.GENERIC_9X6, viewer, false)
        gui.title = Text.literal("Add to your wager")
        var view = initial
        var shulker: ShulkerRef? = null

        lateinit var render: () -> Unit
        render = render@{
            if (stage != Stage.WAGER || locked) return@render
            for (i in 0 until 54) gui.clearSlot(i)

            val source: List<ItemStack> = when (view) {
                PickerView.INVENTORY -> (9 until 36).map { viewer.inventory.getStack(it) } + (0 until 9).map { viewer.inventory.getStack(it) }
                PickerView.ENDER_CHEST -> (0 until viewer.enderChestInventory.size()).map { viewer.enderChestInventory.getStack(it) }
                PickerView.SHULKER -> shulker?.let { ref -> resolveShulker(viewer, ref)?.let(::shulkerContents) } ?: run {
                    view = if (shulker?.inEnderChest == true) PickerView.ENDER_CHEST else PickerView.INVENTORY
                    shulker = null
                    viewer.sendMessage(DuelText.error("That shulker box moved."), true)
                    return@render render()
                }
            }

            val renderedView = view
            source.forEachIndexed { displayIndex, stack ->
                if (stack.isEmpty) return@forEachIndexed
                val isShulker = renderedView != PickerView.SHULKER && isShulkerBox(stack)
                val element = GuiElementBuilder.from(stack.copy())
                    .addLoreLine(Text.empty())
                    .addLoreLine(Text.literal("Left-click: wager the whole stack").formatted(Formatting.YELLOW))
                    .addLoreLine(Text.literal(if (isShulker) "Right-click: look inside" else "Right-click: wager 1").formatted(Formatting.YELLOW))
                    .setCallback { _, type, _ ->
                        val slot = when (renderedView) {
                            PickerView.INVENTORY -> if (displayIndex < 27) displayIndex + 9 else displayIndex - 27
                            else -> displayIndex
                        }
                        if (isShulker && type.isRight) {
                            val inEnder = renderedView == PickerView.ENDER_CHEST
                            val inv: Inventory = if (inEnder) viewer.enderChestInventory else viewer.inventory
                            shulker = ShulkerRef(inEnder, slot, inv.getStack(slot).copy())
                            view = PickerView.SHULKER
                        } else {
                            pick(viewer, renderedView, slot, shulker, type)
                        }
                        render()
                    }
                gui.setSlot(displayIndex, element)
            }

            // Row 5 divider + header, row 6 navigation
            for (i in 36 until 45) gui.setSlot(i, GuiElementBuilder(Items.BLACK_STAINED_GLASS_PANE).hideTooltip())
            for (i in 45 until 54) gui.setSlot(i, GuiElementBuilder(Items.GRAY_STAINED_GLASS_PANE).hideTooltip())
            val header = when (view) {
                PickerView.INVENTORY -> "Your inventory"
                PickerView.ENDER_CHEST -> "Your ender chest"
                PickerView.SHULKER -> "Inside: " + (shulker?.expected?.name?.string ?: "Shulker box")
            }
            gui.setSlot(40, GuiElementBuilder(Items.NAME_TAG).setName(Text.literal(header).formatted(Formatting.AQUA, Formatting.BOLD))
                .addLoreLine(Text.literal("Items go straight onto your side of the table.").formatted(Formatting.GRAY)))

            gui.setSlot(45, GuiElementBuilder(Items.ARROW)
                .setName(Text.literal(if (view == PickerView.SHULKER) "Back" else "Back to the wager table").formatted(Formatting.YELLOW))
                .setCallback { _, _, _ ->
                    if (view == PickerView.SHULKER) {
                        view = if (shulker?.inEnderChest == true) PickerView.ENDER_CHEST else PickerView.INVENTORY
                        shulker = null
                        render()
                    } else {
                        backToMain(uuid)
                    }
                })
            gui.setSlot(47, GuiElementBuilder(Items.CHEST)
                .setName(Text.literal("Inventory").formatted(Formatting.WHITE, Formatting.BOLD))
                .apply { if (view == PickerView.INVENTORY) glow() }
                .setCallback { _, _, _ -> view = PickerView.INVENTORY; shulker = null; render() })
            gui.setSlot(48, GuiElementBuilder(Items.ENDER_CHEST)
                .setName(Text.literal("Ender chest").formatted(Formatting.LIGHT_PURPLE, Formatting.BOLD))
                .apply { if (view == PickerView.ENDER_CHEST) glow() }
                .setCallback { _, _, _ -> view = PickerView.ENDER_CHEST; shulker = null; render() })
            val onTable = tables[uuid]?.heldStacks?.count { !it.isEmpty } ?: 0
            gui.setSlot(50, GuiElementBuilder(Items.GOLD_INGOT)
                .setName(Text.literal("On your side: $onTable / $TABLE_SIZE stacks").formatted(Formatting.GOLD)))
            gui.setSlot(53, GuiElementBuilder(Items.BOOK)
                .setName(Text.literal("How to use").formatted(Formatting.WHITE, Formatting.BOLD))
                .addLoreLine(Text.literal("Left-click an item: wager the whole stack").formatted(Formatting.GRAY))
                .addLoreLine(Text.literal("Right-click an item: wager 1").formatted(Formatting.GRAY))
                .addLoreLine(Text.literal("Right-click a shulker box: look inside").formatted(Formatting.GRAY))
                .addLoreLine(Text.literal("To take something back, use the table.").formatted(Formatting.DARK_GRAY)))
        }

        inSubMenu += uuid
        render()
        gui.open()
    }

    /** Moves items from a picker source straight onto [viewer]'s table. */
    private fun pick(viewer: ServerPlayerEntity, view: PickerView, slot: Int, shulker: ShulkerRef?, type: ClickType) {
        val table = tables[viewer.uuid] ?: return
        if (view == PickerView.SHULKER) {
            val ref = shulker ?: return
            val box = resolveShulker(viewer, ref) ?: return
            val contents = DefaultedList.ofSize(SHULKER_SIZE, ItemStack.EMPTY)
            box.getOrDefault(DataComponentTypes.CONTAINER, ContainerComponent.DEFAULT).copyTo(contents)
            val stack = contents.getOrNull(slot)?.takeIf { !it.isEmpty } ?: return
            val moved = moveToTable(viewer, table, stack, if (type.isRight) 1 else stack.count)
            if (moved > 0) {
                box.set(DataComponentTypes.CONTAINER, ContainerComponent.fromStacks(contents))
                ref.expected = box.copy()
                (if (ref.inEnderChest) viewer.enderChestInventory else viewer.inventory).markDirty()
            }
        } else {
            val inv: Inventory = if (view == PickerView.ENDER_CHEST) viewer.enderChestInventory else viewer.inventory
            val stack = inv.getStack(slot).takeIf { !it.isEmpty } ?: return
            val moved = moveToTable(viewer, table, stack, if (type.isRight) 1 else stack.count)
            if (moved > 0) inv.markDirty()
        }
        viewer.currentScreenHandler.sendContentUpdates()
    }

    /** Adds up to [amount] of [source] to the table and removes exactly what fit from [source]. Returns the amount moved. */
    private fun moveToTable(viewer: ServerPlayerEntity, table: SimpleInventory, source: ItemStack, amount: Int): Int {
        val leftover = table.addStack(source.copyWithCount(amount))
        val moved = amount - leftover.count
        if (moved <= 0) {
            viewer.sendMessage(DuelText.error("Your side of the table is full."), true)
            DuelText.sound(viewer, SoundEvents.BLOCK_NOTE_BLOCK_BASS, 0.6f)
            return 0
        }
        source.decrement(moved)
        DuelText.sound(viewer, SoundEvents.ENTITY_ITEM_PICKUP, 1.2f, 0.4f)
        return moved
    }

    private fun resolveShulker(viewer: ServerPlayerEntity, ref: ShulkerRef): ItemStack? {
        val inv: Inventory = if (ref.inEnderChest) viewer.enderChestInventory else viewer.inventory
        val stack = inv.getStack(ref.slot)
        return stack.takeIf { isShulkerBox(it) && ItemStack.areEqual(it, ref.expected) }
    }

    private fun shulkerContents(box: ItemStack): List<ItemStack> {
        val contents = DefaultedList.ofSize(SHULKER_SIZE, ItemStack.EMPTY)
        box.getOrDefault(DataComponentTypes.CONTAINER, ContainerComponent.DEFAULT).copyTo(contents)
        return contents
    }

    private fun isShulkerBox(stack: ItemStack) = stack.isIn(ItemTags.SHULKER_BOXES)

    // Ready up

    private fun openReady() {
        closeAll()
        stage = Stage.READY
        stageStartTick = now
        finalReady.clear()
        for (uuid in members) shownItems[uuid] = player(uuid)?.let(::itemSignature) ?: emptyList()
        for (uuid in members) {
            val viewer = player(uuid) ?: continue
            val title = when {
                isTeam -> "Ready up · ${settings.teamSize}v${settings.teamSize}"
                matchup.quick -> "Quick duel vs ${nameOf(other(uuid))}"
                else -> "Ready up vs ${nameOf(other(uuid))}"
            }
            val gui = mainGui(viewer, ScreenHandlerType.GENERIC_9X6, title)
            guis[uuid] = gui
            renderReady(uuid)
            gui.open()
        }
        notifyAll(DuelText.info(if (isTeam) "Final check: look over everyone's kit and click Ready. Closing the menu or dropping an item cancels."
            else "Final check: look over both kits and click Ready. Closing the menu or dropping an item cancels."))
    }

    private fun renderReady(uuid: UUID) {
        if (stage != Stage.READY) return
        val gui = guis[uuid] ?: return
        val viewer = player(uuid) ?: return
        val reopen = { backToMain(uuid) }
        val beforeView = { inSubMenu += uuid; Unit }

        for (i in 0 until 54) gui.setSlot(i, GuiElementBuilder(Items.GRAY_STAINED_GLASS_PANE).hideTooltip())
        for (i in 18 until 27) gui.setSlot(i, GuiElementBuilder(Items.BLACK_STAINED_GLASS_PANE).hideTooltip())
        if (isTeam) {
            // One row per team: banner + every player's head (click a head to see their whole kit).
            for (t in 0..1) {
                val row = t * 9
                val mine = matchup.member(uuid)?.team == t
                gui.setSlot(row, GuiElementBuilder(if (t == 0) Items.BLUE_BANNER else Items.RED_BANNER)
                    .setName(Text.literal(if (mine) "Your team" else "Opponents").formatted(if (t == 0) Formatting.BLUE else Formatting.RED,
                        Formatting.BOLD)))
                matchup.team(t).forEachIndexed { i, m ->
                    val p = player(m.uuid) ?: return@forEachIndexed
                    val ready = m.uuid in finalReady
                    gui.setSlot(row + 1 + i * 2, DuelMenus.kitHead(p, if (m.uuid == uuid) "You" else m.name, viewer, reopen, beforeView)
                        .addLoreLine(Text.empty())
                        .addLoreLine(Text.literal(if (ready) "Ready ✔" else "Not ready").formatted(if (ready) Formatting.GREEN else Formatting.GRAY))
                        .apply { if (ready) glow() })
                }
            }
            DuelMenus.teamSettingsRow(gui, settings, null)
            gui.setSlot(36, DuelMenus.rulesItem(gui, settings, null))
        } else if (settings.kit != null) {
            // Kit duel: both get the same kit, so show the players and the kit instead of their own items.
            val kit = settings.kit ?: return
            members.forEachIndexed { i, m ->
                val p = player(m) ?: return@forEachIndexed
                val ready = m in finalReady
                gui.setSlot(i * 9 + 1, GuiElementBuilder(Items.PLAYER_HEAD).setProfile(p.gameProfile)
                    .setName(Text.literal(if (m == uuid) "You" else nameOf(m)).formatted(Formatting.GOLD, Formatting.BOLD))
                    .addLoreLine(Text.literal(if (ready) "Ready ✔" else "Not ready").formatted(if (ready) Formatting.GREEN else Formatting.GRAY)))
            }
            gui.setSlot(5, GuiElementBuilder(KitManager.icon(kit))
                .setName(Text.literal("${KitManager.name(kit)} kit").formatted(Formatting.AQUA, Formatting.BOLD))
                .addLoreLine(Text.literal("You both fight with this kit.").formatted(Formatting.GRAY))
                .addLoreLine(Text.literal("Your own items are saved and given").formatted(Formatting.GRAY))
                .addLoreLine(Text.literal("back after the match.").formatted(Formatting.GRAY))
                .addLoreLine(Text.literal("Click to see it in your layout").formatted(Formatting.DARK_GRAY))
                .setCallback { _, _, _ -> beforeView(); KitManager.preview(viewer, kit, reopen) })
            DuelMenus.settingsRow(gui, settings, null, spectatorSlot = 40, rulesSlot = 36)
        } else {
            val a = members[0]
            val b = members[1]
            player(a)?.let { DuelMenus.kitRow(gui, 0, it, if (uuid == a) "Your kit" else "${nameOf(a)}'s kit", viewer, reopen, beforeView) }
            player(b)?.let { DuelMenus.kitRow(gui, 9, it, if (uuid == b) "Your kit" else "${nameOf(b)}'s kit", viewer, reopen, beforeView) }
            DuelMenus.settingsRow(gui, settings, null, spectatorSlot = 40, rulesSlot = 36)
        }

        if (settings.wager) {
            val partnerId = partner(uuid)
            if (partnerId != null) {
                gui.setSlot(38, wagerButton(viewer, listOf(uuid), "Your wager", reopen, beforeView))
                gui.setSlot(42, wagerButton(viewer, listOf(partnerId), "${nameOf(partnerId)}'s wager", reopen, beforeView))
            } else {
                gui.setSlot(38, wagerButton(viewer, listOf(uuid), "Your wager", reopen, beforeView))
                gui.setSlot(42, wagerButton(viewer, members, "The whole pool", reopen, beforeView))
            }
        }

        gui.setSlot(45, GuiElementBuilder(Items.RED_CONCRETE)
            .setName(Text.literal("Cancel duel").formatted(Formatting.RED, Formatting.BOLD))
            .setCallback { _, _, _ -> DuelManager.cancelLobby(this, "${nameOf(uuid)} cancelled", blame = listOf(uuid)) })
        if (isTeam) {
            gui.setSlot(47, readyCount(finalReady))
        } else {
            val theirs = other(uuid) in finalReady
            gui.setSlot(47, GuiElementBuilder(if (theirs) Items.LIME_DYE else Items.GRAY_DYE)
                .setName(Text.literal("${nameOf(other(uuid))}: ${if (theirs) "Ready ✔" else "Not ready"}")
                    .formatted(if (theirs) Formatting.GREEN else Formatting.GRAY)))
        }
        gui.setSlot(49, GuiElementBuilder(Items.BOOK)
            .setName(Text.literal("Ready up").formatted(Formatting.WHITE, Formatting.BOLD))
            .addLoreLine(Text.literal(if (isTeam) "Everyone must click Ready to fight." else "Both players must click Ready to fight.").formatted(Formatting.GRAY))
            .apply {
                if (settings.stakes == Stakes.HARDCORE) {
                    addLoreLine(Text.literal("☠ HARDCORE: ${if (isTeam) "everyone eliminated" else "the loser"} ${DuelHardcore.fate()}.").formatted(Formatting.DARK_RED, Formatting.BOLD))
                    glow()
                }
                if (!isTeam) {
                    val other = player(other(uuid))
                    if (other != null) DuelStats.ratedPreview(server, viewer, other).let {
                        addLoreLine(Text.literal("⚖ $it").formatted(if (it == "Rated") Formatting.AQUA else Formatting.DARK_GRAY))
                    }
                } else if (!Duels.config.teamDuelsRated) {
                    addLoreLine(Text.literal("⚖ Team duels don't change tiers").formatted(Formatting.DARK_GRAY))
                }
            }
            .addLoreLine(Text.literal("The duel is cancelled if anyone:").formatted(Formatting.GRAY))
            .addLoreLine(Text.literal(" • closes this menu").formatted(Formatting.GRAY))
            .addLoreLine(Text.literal(" • tries to drop an item").formatted(Formatting.GRAY))
            .addLoreLine(Text.literal(" • gains or loses any item").formatted(Formatting.GRAY))
            .addLoreLine(Text.literal("Moving items around your own inventory is fine.").formatted(Formatting.DARK_GRAY))
            .addLoreLine(Text.empty())
            .addLoreLine(Text.literal("Closes in ${secondsLeft()}s").formatted(Formatting.DARK_GRAY)))
        val mine = uuid in finalReady
        gui.setSlot(53, GuiElementBuilder(if (mine) Items.LIME_STAINED_GLASS_PANE else Items.LIME_CONCRETE)
            .setName(Text.literal(if (mine) "Ready ✔" else "Ready").formatted(Formatting.GREEN, Formatting.BOLD))
            .addLoreLine(Text.literal(if (mine) "Click to un-ready." else "Agree to fight with these kits.").formatted(Formatting.GRAY))
            .apply { if (mine) glow() }
            .setCallback { _, _, _ ->
                if (uuid in finalReady) finalReady -= uuid else finalReady += uuid
                DuelText.sound(viewer, SoundEvents.UI_BUTTON_CLICK, 1.2f, 0.4f)
                if (finalReady.size == members.size) return@setCallback DuelManager.startFromLobby(this)
                members.forEach(::renderReady)
            })
    }

    /**
     * Everyone ready, but the wild spot isn't found yet. Menus close; inventories stay locked and watched exactly like in
     * Ready Up until the spot is ready (DuelManager then starts the duel).
     */
    fun startLocating() {
        closeAll()
        stage = Stage.LOCATING
        stageStartTick = now
        notifyAll(DuelText.info(if (settings.kit != null) "Everyone's ready! Getting the map ready…" else "Everyone's ready! Finding a spot in the wild… Keep your items as they are."))
    }

    private fun wagerButton(viewer: ServerPlayerEntity, owners: List<UUID>, label: String, reopen: () -> Unit,
        beforeView: () -> Unit): GuiElementBuilder {
        val items = owners.flatMap { state().escrow[it] ?: emptyList() }
        return GuiElementBuilder(if (items.isEmpty()) Items.GLASS_BOTTLE else Items.GOLD_INGOT)
            .setName(Text.literal("$label: ${items.size} stack${if (items.size == 1) "" else "s"}").formatted(Formatting.GOLD, Formatting.BOLD))
            .addLoreLine(Text.literal("Click to see every item.").formatted(Formatting.GRAY))
            .setCallback { _, _, _ ->
                beforeView()
                val list = SimpleGui(ScreenHandlerType.GENERIC_9X6, viewer, false)
                list.title = Text.literal(label)
                items.take(53).forEachIndexed { i, stack -> list.setSlot(i, GuiElementBuilder.from(stack.copy())) }
                list.setSlot(53, GuiElementBuilder(Items.ARROW).setName(Text.literal("Back").formatted(Formatting.YELLOW))
                    .setCallback { _, _, _ -> reopen() })
                list.open()
            }
    }

    /**
     * Everything a player holds, as (item, total count) pairs, ignoring which slot it's in. Includes cursor stacks and the
     * 2x2 crafting grid so picking an item up with the mouse doesn't count as a change.
     */
    private fun itemSignature(player: ServerPlayerEntity): List<Pair<ItemStack, Int>> {
        val out = ArrayList<Pair<ItemStack, Int>>()
        fun add(stack: ItemStack) {
            if (stack.isEmpty) return
            val i = out.indexOfFirst { ItemStack.areItemsAndComponentsEqual(it.first, stack) }
            if (i >= 0) out[i] = out[i].first to out[i].second + stack.count else out += stack.copyWithCount(1) to stack.count
        }
        val inv = player.inventory
        for (i in 0 until inv.size()) add(inv.getStack(i))
        add(player.currentScreenHandler.cursorStack)
        if (player.currentScreenHandler !== player.playerScreenHandler) add(player.playerScreenHandler.cursorStack)
        val grid = player.playerScreenHandler.craftingInput
        for (i in 0 until grid.size()) add(grid.getStack(i))
        return out
    }

    private fun sameItems(x: List<Pair<ItemStack, Int>>, y: List<Pair<ItemStack, Int>>): Boolean =
        x.size == y.size && x.all { (stack, count) -> y.any { ItemStack.areItemsAndComponentsEqual(it.first, stack) && it.second == count } }

    // Shared

    fun tick() {
        // Esc'd out of a sub-menu: put them back on the main menu.
        for (uuid in inSubMenu.toList()) {
            val p = player(uuid) ?: continue
            if (p.currentScreenHandler === p.playerScreenHandler) backToMain(uuid)
        }

        when (stage) {
            Stage.WAGER -> if ((now - stageStartTick) % 10 == 0) members.forEach(::renderWager)
            Stage.READY -> {
                for (uuid in members) {
                    val p = player(uuid) ?: continue
                    if (!sameItems(shownItems[uuid] ?: emptyList(), itemSignature(p))) {
                        return DuelManager.cancelLobby(this, "${nameOf(uuid)}'s items changed", blame = listOf(uuid))
                    }
                }
                if ((now - stageStartTick) % 10 == 0) members.forEach(::renderReady)
            }
            Stage.LOCATING -> {
                for (uuid in members) {
                    val p = player(uuid) ?: continue
                    if (!sameItems(shownItems[uuid] ?: emptyList(), itemSignature(p))) {
                        return DuelManager.cancelLobby(this, "${nameOf(uuid)}'s items changed", blame = listOf(uuid))
                    }
                }
                if ((now - stageStartTick) % 20 == 0) {
                    val dots = ".".repeat(((now - stageStartTick) / 20) % 3 + 1)
                    val what = if (settings.kit != null) "Getting the map ready" else "Finding a spot in the wild"
                    allPlayers().forEach { it.sendMessage(Text.literal("🔎 $what$dots").formatted(Formatting.AQUA), true) }
                }
            }
        }
    }

    private fun backToMain(uuid: UUID) {
        val gui = guis[uuid] ?: return
        when (stage) {
            Stage.WAGER -> renderWager(uuid)
            Stage.READY -> renderReady(uuid)
            Stage.LOCATING -> return
        }
        gui.open()
        inSubMenu -= uuid
    }

    fun closeAll() {
        closingOnPurpose = true
        try {
            for (uuid in members) {
                val p = player(uuid) ?: continue
                guis[uuid]?.let { if (it.isOpen) it.close() }
                // A sub-menu (picker, inventory view) is open instead of the main menu.
                if (uuid in inSubMenu && p.currentScreenHandler !== p.playerScreenHandler) p.closeHandledScreen()
            }
        } finally {
            closingOnPurpose = false
        }
        guis.clear()
        inSubMenu.clear()
    }

    fun notifyAll(text: Text) = members.forEach { player(it)?.sendMessage(text) }

    private fun mainGui(viewer: ServerPlayerEntity, type: ScreenHandlerType<*>, title: String): SimpleGui {
        val gui = object : SimpleGui(type, viewer, false) {
            override fun onClose() {
                if (closingOnPurpose || viewer.uuid in inSubMenu) return
                DuelManager.cancelLobby(this@DuelLobby, "${viewer.name.string} closed the menu", blame = listOf(viewer.uuid))
            }
        }
        gui.title = Text.literal(title)
        return gui
    }

    companion object {
        /** 4 columns x 5 rows per side. */
        const val TABLE_SIZE = 20
        private const val SHULKER_SIZE = 27
        private const val READY_LOCK_TICKS = 60

        private fun mySlot(i: Int) = (i / 4) * 9 + (i % 4)
        private fun theirSlot(i: Int) = (i / 4) * 9 + 5 + (i % 4)
    }
}
