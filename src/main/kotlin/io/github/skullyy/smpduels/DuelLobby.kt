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
import net.minecraft.core.component.DataComponents
import net.minecraft.world.item.component.ItemContainerContents
import net.minecraft.world.Container
import net.minecraft.world.SimpleContainer
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.tags.ItemTags
import net.minecraft.world.inventory.MenuType
import net.minecraft.world.inventory.Slot
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerPlayer
import net.minecraft.sounds.SoundEvents
import net.minecraft.network.chat.Component
import net.minecraft.ChatFormatting
import net.minecraft.core.NonNullList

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
    fun allPlayers(): List<ServerPlayer> = members.mapNotNull(::player)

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
    private val tables = HashMap<UUID, SimpleContainer>()
    private val wagerReady = HashSet<UUID>()
    private var readyLockedUntil = 0
    /** After lock-in the tables are empty and escrow (saved state) is the only copy of the wagers. */
    private var locked = false

    // ready up
    private val finalReady = HashSet<UUID>()
    private val shownItems = HashMap<UUID, List<Pair<ItemStack, Int>>>()

    private fun player(uuid: UUID) = server.playerList.getPlayer(uuid)
    private val now get() = server.tickCount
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
            // Every change to the table goes through setChanged (what the old change listener hooked).
            val table = object : SimpleContainer(TABLE_SIZE) {
                override fun setChanged() {
                    super.setChanged()
                    onTableChanged(uuid)
                }
            }
            tables[uuid] = table
        }
        for (uuid in members) {
            val viewer = player(uuid) ?: continue
            val title = partner(uuid)?.let { "Wager vs ${nameOf(it)}" } ?: "Wager pool"
            val gui = mainGui(viewer, MenuType.GENERIC_9x6, title)
            guis[uuid] = gui
            // Your side: real slots backed by your table, so items move like in a chest (drag or shift-click).
            val table = tables[uuid]!!
            for (i in 0 until TABLE_SIZE) gui.setSlot(mySlot(i), Slot(table, i, 0, 0))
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
        state().setEscrow(owner, tables[owner]!!.items)
        members.forEach(::renderWager)
    }

    private fun renderWager(uuid: UUID) {
        if (stage != Stage.WAGER) return
        val gui = guis[uuid] ?: return
        val viewer = player(uuid) ?: return
        val partnerId = partner(uuid)

        for (row in 0 until 5) gui.setSlot(row * 9 + 4, GuiElementBuilder(Items.STAINED_GLASS_PANE.black()).hideTooltip())
        // The right side: your wager partner's table, or (pool) everyone else's items.
        val right: List<ItemStack> = if (partnerId != null) tables[partnerId]?.items ?: emptyList()
            else members.filter { it != uuid }.flatMap { tables[it]?.items ?: emptyList() }.filterNot { it.isEmpty }
        gui.setSlot(22, GuiElementBuilder(Items.GOLD_INGOT)
            .setName(Component.literal(if (partnerId != null) "← Yours   ·   ${nameOf(partnerId)}'s →" else "← Yours   ·   The rest of the pool →").withStyle(ChatFormatting.GOLD))
            .apply { if (partnerId == null && right.size > TABLE_SIZE) addLoreLine(Component.literal("+${right.size - TABLE_SIZE} more stacks in the pool").withStyle(ChatFormatting.GRAY)) })
        for (i in 0 until TABLE_SIZE) {
            val stack = right.getOrNull(i) ?: ItemStack.EMPTY
            gui.setSlot(theirSlot(i), if (stack.isEmpty) GuiElementBuilder(Items.AIR) else GuiElementBuilder.from(stack.copy()))
        }

        for (i in 45 until 54) gui.setSlot(i, GuiElementBuilder(Items.STAINED_GLASS_PANE.gray()).hideTooltip())
        gui.setSlot(45, GuiElementBuilder(Items.CONCRETE.red())
            .setName(Component.literal("Cancel duel").withStyle(ChatFormatting.RED, ChatFormatting.BOLD))
            .addLoreLine(Component.literal("Everyone gets their items back.").withStyle(ChatFormatting.GRAY))
            .setCallback { _, _, _, _ -> DuelManager.cancelLobby(this, "${nameOf(uuid)} cancelled", blame = listOf(uuid)) })

        gui.setSlot(46, GuiElementBuilder(Items.ENDER_CHEST)
            .setName(Component.literal("Add from…").withStyle(ChatFormatting.LIGHT_PURPLE, ChatFormatting.BOLD))
            .addLoreLine(Component.literal("Pick items from your inventory,").withStyle(ChatFormatting.GRAY))
            .addLoreLine(Component.literal("ender chest, or inside shulker boxes.").withStyle(ChatFormatting.GRAY))
            .addLoreLine(Component.literal("Works even with a full inventory.").withStyle(ChatFormatting.GRAY))
            .setCallback { _, _, _, _ -> openPicker(uuid, PickerView.ENDER_CHEST) })

        val lockLeft = readyLockedUntil - now
        val mine = uuid in wagerReady
        val readyButton = when {
            mine -> GuiElementBuilder(Items.STAINED_GLASS_PANE.lime())
                .setName(Component.literal("Ready ✔").withStyle(ChatFormatting.GREEN, ChatFormatting.BOLD))
                .addLoreLine(Component.literal("Click to un-ready.").withStyle(ChatFormatting.GRAY))
            lockLeft > 0 -> GuiElementBuilder(Items.CONCRETE.gray())
                .setName(Component.literal("Wager changed, wait ${(lockLeft + 19) / 20}s").withStyle(ChatFormatting.GRAY))
            else -> GuiElementBuilder(Items.CONCRETE.lime())
                .setName(Component.literal("Ready").withStyle(ChatFormatting.GREEN, ChatFormatting.BOLD))
                .addLoreLine(Component.literal("Lock in what's on the table now.").withStyle(ChatFormatting.GRAY))
        }
        gui.setSlot(48, readyButton.setCallback { _, _, _, _ -> clickWagerReady(uuid, viewer) })

        val how = GuiElementBuilder(Items.BOOK).setName(Component.literal("How wagers work").withStyle(ChatFormatting.WHITE, ChatFormatting.BOLD))
            .addLoreLine(Component.literal("• Put items on your side (left), or use").withStyle(ChatFormatting.GRAY))
            .addLoreLine(Component.literal("  Add from… for your ender chest / shulkers.").withStyle(ChatFormatting.GRAY))
        when {
            !isTeam -> how.addLoreLine(Component.literal("• Winner takes both sides.").withStyle(ChatFormatting.GRAY))
            pool -> how.addLoreLine(Component.literal("• Everything goes into one pool. The winning").withStyle(ChatFormatting.GRAY))
                .addLoreLine(Component.literal("  team takes turns picking items from it.").withStyle(ChatFormatting.GRAY))
            else -> how.addLoreLine(Component.literal("• You wager against ${partnerId?.let(::nameOf) ?: "?"}. If your team").withStyle(ChatFormatting.GRAY))
                .addLoreLine(Component.literal("  wins, you take both sides.").withStyle(ChatFormatting.GRAY))
        }
        how.addLoreLine(Component.literal("• Draw or cancel: items come back to you.").withStyle(ChatFormatting.GRAY))
            .addLoreLine(Component.literal("• Any change un-readies everyone.").withStyle(ChatFormatting.GRAY))
            .addLoreLine(Component.literal("• Wagered items aren't in your fight kit.").withStyle(ChatFormatting.GRAY))
            .addLoreLine(Component.empty())
            .addLoreLine(Component.literal("Closes in ${secondsLeft()}s").withStyle(ChatFormatting.DARK_GRAY))
        gui.setSlot(49, how)

        if (!isTeam && partnerId != null) {
            val theirs = partnerId in wagerReady
            gui.setSlot(50, GuiElementBuilder(if (theirs) Items.DYE.lime() else Items.DYE.gray())
                .setName(Component.literal("${nameOf(partnerId)}: ${if (theirs) "Ready ✔" else "Not ready"}")
                    .withStyle(if (theirs) ChatFormatting.GREEN else ChatFormatting.GRAY)))
        } else {
            gui.setSlot(50, readyCount(wagerReady))
        }
    }

    /** "Ready: 3/4" with who's still missing. */
    private fun readyCount(ready: Set<UUID>): GuiElementBuilder {
        val all = ready.size == members.size
        val item = GuiElementBuilder(if (all) Items.DYE.lime() else Items.DYE.gray())
            .setName(Component.literal("Ready: ${ready.size}/${members.size}").withStyle(if (all) ChatFormatting.GREEN else ChatFormatting.GRAY, ChatFormatting.BOLD))
        members.forEach { u ->
            item.addLoreLine(Component.literal((if (u in ready) "✔ " else "… ") + nameOf(u)).withStyle(if (u in ready) ChatFormatting.GREEN else ChatFormatting.GRAY))
        }
        return item
    }

    private fun clickWagerReady(uuid: UUID, viewer: ServerPlayer) {
        if (uuid in wagerReady) {
            wagerReady -= uuid
        } else {
            if (readyLockedUntil > now) {
                DuelText.sound(viewer, SoundEvents.NOTE_BLOCK_BASS, 0.6f)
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
            state().setEscrow(owner, table.items)
            table.clearContent()
        }
    }

    /** Cancel during the wager table: give every item on the tables back to its owner. */
    fun refundTables() {
        // Once locked, the tables are empty and escrow is the only copy; DuelManager refunds escrow separately.
        if (locked) return
        locked = true
        for ((owner, table) in tables) {
            val items = table.items.filterNot { it.isEmpty }.map(ItemStack::copy)
            table.clearContent()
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
        val gui = SimpleGui(MenuType.GENERIC_9x6, viewer, false)
        gui.title = Component.literal("Add to your wager")
        var view = initial
        var shulker: ShulkerRef? = null

        lateinit var render: () -> Unit
        render = render@{
            if (stage != Stage.WAGER || locked) return@render
            for (i in 0 until 54) gui.clearSlot(i)

            val source: List<ItemStack> = when (view) {
                PickerView.INVENTORY -> (9 until 36).map { viewer.inventory.getItem(it) } + (0 until 9).map { viewer.inventory.getItem(it) }
                PickerView.ENDER_CHEST -> (0 until viewer.enderChestInventory.containerSize).map { viewer.enderChestInventory.getItem(it) }
                PickerView.SHULKER -> shulker?.let { ref -> resolveShulker(viewer, ref)?.let(::shulkerContents) } ?: run {
                    view = if (shulker?.inEnderChest == true) PickerView.ENDER_CHEST else PickerView.INVENTORY
                    shulker = null
                    viewer.sendSystemMessage(DuelText.error("That shulker box moved."), true)
                    return@render render()
                }
            }

            val renderedView = view
            source.forEachIndexed { displayIndex, stack ->
                if (stack.isEmpty) return@forEachIndexed
                val isShulker = renderedView != PickerView.SHULKER && isShulkerBox(stack)
                val element = GuiElementBuilder.from(stack.copy())
                    .addLoreLine(Component.empty())
                    .addLoreLine(Component.literal("Left-click: wager the whole stack").withStyle(ChatFormatting.YELLOW))
                    .addLoreLine(Component.literal(if (isShulker) "Right-click: look inside" else "Right-click: wager 1").withStyle(ChatFormatting.YELLOW))
                    .setCallback { _, type, _, _ ->
                        val slot = when (renderedView) {
                            PickerView.INVENTORY -> if (displayIndex < 27) displayIndex + 9 else displayIndex - 27
                            else -> displayIndex
                        }
                        if (isShulker && type.isRight) {
                            val inEnder = renderedView == PickerView.ENDER_CHEST
                            val inv: Container = if (inEnder) viewer.enderChestInventory else viewer.inventory
                            shulker = ShulkerRef(inEnder, slot, inv.getItem(slot).copy())
                            view = PickerView.SHULKER
                        } else {
                            pick(viewer, renderedView, slot, shulker, type)
                        }
                        render()
                    }
                gui.setSlot(displayIndex, element)
            }

            // Row 5 divider + header, row 6 navigation
            for (i in 36 until 45) gui.setSlot(i, GuiElementBuilder(Items.STAINED_GLASS_PANE.black()).hideTooltip())
            for (i in 45 until 54) gui.setSlot(i, GuiElementBuilder(Items.STAINED_GLASS_PANE.gray()).hideTooltip())
            val header = when (view) {
                PickerView.INVENTORY -> "Your inventory"
                PickerView.ENDER_CHEST -> "Your ender chest"
                PickerView.SHULKER -> "Inside: " + (shulker?.expected?.hoverName?.string ?: "Shulker box")
            }
            gui.setSlot(40, GuiElementBuilder(Items.NAME_TAG).setName(Component.literal(header).withStyle(ChatFormatting.AQUA, ChatFormatting.BOLD))
                .addLoreLine(Component.literal("Items go straight onto your side of the table.").withStyle(ChatFormatting.GRAY)))

            gui.setSlot(45, GuiElementBuilder(Items.ARROW)
                .setName(Component.literal(if (view == PickerView.SHULKER) "Back" else "Back to the wager table").withStyle(ChatFormatting.YELLOW))
                .setCallback { _, _, _, _ ->
                    if (view == PickerView.SHULKER) {
                        view = if (shulker?.inEnderChest == true) PickerView.ENDER_CHEST else PickerView.INVENTORY
                        shulker = null
                        render()
                    } else {
                        backToMain(uuid)
                    }
                })
            gui.setSlot(47, GuiElementBuilder(Items.CHEST)
                .setName(Component.literal("Inventory").withStyle(ChatFormatting.WHITE, ChatFormatting.BOLD))
                .apply { if (view == PickerView.INVENTORY) glow() }
                .setCallback { _, _, _, _ -> view = PickerView.INVENTORY; shulker = null; render() })
            gui.setSlot(48, GuiElementBuilder(Items.ENDER_CHEST)
                .setName(Component.literal("Ender chest").withStyle(ChatFormatting.LIGHT_PURPLE, ChatFormatting.BOLD))
                .apply { if (view == PickerView.ENDER_CHEST) glow() }
                .setCallback { _, _, _, _ -> view = PickerView.ENDER_CHEST; shulker = null; render() })
            val onTable = tables[uuid]?.items?.count { !it.isEmpty } ?: 0
            gui.setSlot(50, GuiElementBuilder(Items.GOLD_INGOT)
                .setName(Component.literal("On your side: $onTable / $TABLE_SIZE stacks").withStyle(ChatFormatting.GOLD)))
            gui.setSlot(53, GuiElementBuilder(Items.BOOK)
                .setName(Component.literal("How to use").withStyle(ChatFormatting.WHITE, ChatFormatting.BOLD))
                .addLoreLine(Component.literal("Left-click an item: wager the whole stack").withStyle(ChatFormatting.GRAY))
                .addLoreLine(Component.literal("Right-click an item: wager 1").withStyle(ChatFormatting.GRAY))
                .addLoreLine(Component.literal("Right-click a shulker box: look inside").withStyle(ChatFormatting.GRAY))
                .addLoreLine(Component.literal("To take something back, use the table.").withStyle(ChatFormatting.DARK_GRAY)))
        }

        inSubMenu += uuid
        render()
        gui.open()
    }

    /** Moves items from a picker source straight onto [viewer]'s table. */
    private fun pick(viewer: ServerPlayer, view: PickerView, slot: Int, shulker: ShulkerRef?, type: ClickType) {
        val table = tables[viewer.uuid] ?: return
        if (view == PickerView.SHULKER) {
            val ref = shulker ?: return
            val box = resolveShulker(viewer, ref) ?: return
            val contents = NonNullList.withSize(SHULKER_SIZE, ItemStack.EMPTY)
            box.getOrDefault(DataComponents.CONTAINER, ItemContainerContents.EMPTY).copyInto(contents)
            val stack = contents.getOrNull(slot)?.takeIf { !it.isEmpty } ?: return
            val moved = moveToTable(viewer, table, stack, if (type.isRight) 1 else stack.count)
            if (moved > 0) {
                box.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(contents))
                ref.expected = box.copy()
                (if (ref.inEnderChest) viewer.enderChestInventory else viewer.inventory).setChanged()
            }
        } else {
            val inv: Container = if (view == PickerView.ENDER_CHEST) viewer.enderChestInventory else viewer.inventory
            val stack = inv.getItem(slot).takeIf { !it.isEmpty } ?: return
            val moved = moveToTable(viewer, table, stack, if (type.isRight) 1 else stack.count)
            if (moved > 0) inv.setChanged()
        }
        viewer.containerMenu.broadcastChanges()
    }

    /** Adds up to [amount] of [source] to the table and removes exactly what fit from [source]. Returns the amount moved. */
    private fun moveToTable(viewer: ServerPlayer, table: SimpleContainer, source: ItemStack, amount: Int): Int {
        val leftover = table.addItem(source.copyWithCount(amount))
        val moved = amount - leftover.count
        if (moved <= 0) {
            viewer.sendSystemMessage(DuelText.error("Your side of the table is full."), true)
            DuelText.sound(viewer, SoundEvents.NOTE_BLOCK_BASS, 0.6f)
            return 0
        }
        source.shrink(moved)
        DuelText.sound(viewer, SoundEvents.ITEM_PICKUP, 1.2f, 0.4f)
        return moved
    }

    private fun resolveShulker(viewer: ServerPlayer, ref: ShulkerRef): ItemStack? {
        val inv: Container = if (ref.inEnderChest) viewer.enderChestInventory else viewer.inventory
        val stack = inv.getItem(ref.slot)
        return stack.takeIf { isShulkerBox(it) && ItemStack.matches(it, ref.expected) }
    }

    private fun shulkerContents(box: ItemStack): List<ItemStack> {
        val contents = NonNullList.withSize(SHULKER_SIZE, ItemStack.EMPTY)
        box.getOrDefault(DataComponents.CONTAINER, ItemContainerContents.EMPTY).copyInto(contents)
        return contents
    }

    private fun isShulkerBox(stack: ItemStack) = stack.`is`(ItemTags.SHULKER_BOXES)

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
            val gui = mainGui(viewer, MenuType.GENERIC_9x6, title)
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

        for (i in 0 until 54) gui.setSlot(i, GuiElementBuilder(Items.STAINED_GLASS_PANE.gray()).hideTooltip())
        for (i in 18 until 27) gui.setSlot(i, GuiElementBuilder(Items.STAINED_GLASS_PANE.black()).hideTooltip())
        if (isTeam) {
            // One row per team: banner + every player's head (click a head to see their whole kit).
            for (t in 0..1) {
                val row = t * 9
                val mine = matchup.member(uuid)?.team == t
                gui.setSlot(row, GuiElementBuilder(if (t == 0) Items.BANNER.blue() else Items.BANNER.red())
                    .setName(Component.literal(if (mine) "Your team" else "Opponents").withStyle(if (t == 0) ChatFormatting.BLUE else ChatFormatting.RED,
                        ChatFormatting.BOLD)))
                matchup.team(t).forEachIndexed { i, m ->
                    val p = player(m.uuid) ?: return@forEachIndexed
                    val ready = m.uuid in finalReady
                    gui.setSlot(row + 1 + i * 2, DuelMenus.kitHead(p, if (m.uuid == uuid) "You" else m.name, viewer, reopen, beforeView)
                        .addLoreLine(Component.empty())
                        .addLoreLine(Component.literal(if (ready) "Ready ✔" else "Not ready").withStyle(if (ready) ChatFormatting.GREEN else ChatFormatting.GRAY))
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
                    .setName(Component.literal(if (m == uuid) "You" else nameOf(m)).withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD))
                    .addLoreLine(Component.literal(if (ready) "Ready ✔" else "Not ready").withStyle(if (ready) ChatFormatting.GREEN else ChatFormatting.GRAY)))
            }
            gui.setSlot(5, GuiElementBuilder(KitManager.icon(kit))
                .setName(Component.literal("${KitManager.name(kit)} kit").withStyle(ChatFormatting.AQUA, ChatFormatting.BOLD))
                .addLoreLine(Component.literal("You both fight with this kit.").withStyle(ChatFormatting.GRAY))
                .addLoreLine(Component.literal("Your own items are saved and given").withStyle(ChatFormatting.GRAY))
                .addLoreLine(Component.literal("back after the match.").withStyle(ChatFormatting.GRAY))
                .addLoreLine(Component.literal("Click to see it in your layout").withStyle(ChatFormatting.DARK_GRAY))
                .setCallback { _, _, _, _ -> beforeView(); KitManager.preview(viewer, kit, reopen) })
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

        gui.setSlot(45, GuiElementBuilder(Items.CONCRETE.red())
            .setName(Component.literal("Cancel duel").withStyle(ChatFormatting.RED, ChatFormatting.BOLD))
            .setCallback { _, _, _, _ -> DuelManager.cancelLobby(this, "${nameOf(uuid)} cancelled", blame = listOf(uuid)) })
        if (isTeam) {
            gui.setSlot(47, readyCount(finalReady))
        } else {
            val theirs = other(uuid) in finalReady
            gui.setSlot(47, GuiElementBuilder(if (theirs) Items.DYE.lime() else Items.DYE.gray())
                .setName(Component.literal("${nameOf(other(uuid))}: ${if (theirs) "Ready ✔" else "Not ready"}")
                    .withStyle(if (theirs) ChatFormatting.GREEN else ChatFormatting.GRAY)))
        }
        gui.setSlot(49, GuiElementBuilder(Items.BOOK)
            .setName(Component.literal("Ready up").withStyle(ChatFormatting.WHITE, ChatFormatting.BOLD))
            .addLoreLine(Component.literal(if (isTeam) "Everyone must click Ready to fight." else "Both players must click Ready to fight.").withStyle(ChatFormatting.GRAY))
            .apply {
                if (settings.stakes == Stakes.HARDCORE) {
                    addLoreLine(Component.literal("☠ HARDCORE: ${if (isTeam) "everyone eliminated" else "the loser"} ${DuelHardcore.fate()}.").withStyle(ChatFormatting.DARK_RED, ChatFormatting.BOLD))
                    glow()
                }
                if (!isTeam) {
                    val other = player(other(uuid))
                    if (other != null) DuelStats.ratedPreview(server, viewer, other).let {
                        addLoreLine(Component.literal("⚖ $it").withStyle(if (it == "Rated") ChatFormatting.AQUA else ChatFormatting.DARK_GRAY))
                    }
                } else if (!Duels.config.teamDuelsRated) {
                    addLoreLine(Component.literal("⚖ Team duels don't change tiers").withStyle(ChatFormatting.DARK_GRAY))
                }
            }
            .addLoreLine(Component.literal("The duel is cancelled if anyone:").withStyle(ChatFormatting.GRAY))
            .addLoreLine(Component.literal(" • closes this menu").withStyle(ChatFormatting.GRAY))
            .addLoreLine(Component.literal(" • tries to drop an item").withStyle(ChatFormatting.GRAY))
            .addLoreLine(Component.literal(" • gains or loses any item").withStyle(ChatFormatting.GRAY))
            .addLoreLine(Component.literal("Moving items around your own inventory is fine.").withStyle(ChatFormatting.DARK_GRAY))
            .addLoreLine(Component.empty())
            .addLoreLine(Component.literal("Closes in ${secondsLeft()}s").withStyle(ChatFormatting.DARK_GRAY)))
        val mine = uuid in finalReady
        gui.setSlot(53, GuiElementBuilder(if (mine) Items.STAINED_GLASS_PANE.lime() else Items.CONCRETE.lime())
            .setName(Component.literal(if (mine) "Ready ✔" else "Ready").withStyle(ChatFormatting.GREEN, ChatFormatting.BOLD))
            .addLoreLine(Component.literal(if (mine) "Click to un-ready." else "Agree to fight with these kits.").withStyle(ChatFormatting.GRAY))
            .apply { if (mine) glow() }
            .setCallback { _, _, _, _ ->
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

    private fun wagerButton(viewer: ServerPlayer, owners: List<UUID>, label: String, reopen: () -> Unit,
        beforeView: () -> Unit): GuiElementBuilder {
        val items = owners.flatMap { state().escrow[it] ?: emptyList() }
        return GuiElementBuilder(if (items.isEmpty()) Items.GLASS_BOTTLE else Items.GOLD_INGOT)
            .setName(Component.literal("$label: ${items.size} stack${if (items.size == 1) "" else "s"}").withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD))
            .addLoreLine(Component.literal("Click to see every item.").withStyle(ChatFormatting.GRAY))
            .setCallback { _, _, _, _ ->
                beforeView()
                val list = SimpleGui(MenuType.GENERIC_9x6, viewer, false)
                list.title = Component.literal(label)
                items.take(53).forEachIndexed { i, stack -> list.setSlot(i, GuiElementBuilder.from(stack.copy())) }
                list.setSlot(53, GuiElementBuilder(Items.ARROW).setName(Component.literal("Back").withStyle(ChatFormatting.YELLOW))
                    .setCallback { _, _, _, _ -> reopen() })
                list.open()
            }
    }

    /**
     * Everything a player holds, as (item, total count) pairs, ignoring which slot it's in. Includes cursor stacks and the
     * 2x2 crafting grid so picking an item up with the mouse doesn't count as a change.
     */
    private fun itemSignature(player: ServerPlayer): List<Pair<ItemStack, Int>> {
        val out = ArrayList<Pair<ItemStack, Int>>()
        fun add(stack: ItemStack) {
            if (stack.isEmpty) return
            val i = out.indexOfFirst { ItemStack.isSameItemSameComponents(it.first, stack) }
            if (i >= 0) out[i] = out[i].first to out[i].second + stack.count else out += stack.copyWithCount(1) to stack.count
        }
        val inv = player.inventory
        for (i in 0 until inv.getContainerSize()) add(inv.getItem(i))
        add(player.containerMenu.carried)
        if (player.containerMenu !== player.inventoryMenu) add(player.inventoryMenu.carried)
        val grid = player.inventoryMenu.craftSlots
        for (i in 0 until grid.getContainerSize()) add(grid.getItem(i))
        return out
    }

    private fun sameItems(x: List<Pair<ItemStack, Int>>, y: List<Pair<ItemStack, Int>>): Boolean =
        x.size == y.size && x.all { (stack, count) -> y.any { ItemStack.isSameItemSameComponents(it.first, stack) && it.second == count } }

    // Shared

    fun tick() {
        // Esc'd out of a sub-menu: put them back on the main menu.
        for (uuid in inSubMenu.toList()) {
            val p = player(uuid) ?: continue
            if (p.containerMenu === p.inventoryMenu) backToMain(uuid)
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
                    allPlayers().forEach { it.sendSystemMessage(Component.literal("🔎 $what$dots").withStyle(ChatFormatting.AQUA), true) }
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
                if (uuid in inSubMenu && p.containerMenu !== p.inventoryMenu) p.closeContainer()
            }
        } finally {
            closingOnPurpose = false
        }
        guis.clear()
        inSubMenu.clear()
    }

    fun notifyAll(text: Component) = members.forEach { player(it)?.sendSystemMessage(text) }

    private fun mainGui(viewer: ServerPlayer, type: MenuType<*>, title: String): SimpleGui {
        val gui = object : SimpleGui(type, viewer, false) {
            // SGUI 2 splits closing in two: the player closed it, or something else did (death, another menu). Both
            // count, like the single onClose before.
            override fun onPlayerClose(success: Boolean) = closed()
            override fun onManualClose() = closed()

            private fun closed() {
                if (closingOnPurpose || viewer.uuid in inSubMenu) return
                DuelManager.cancelLobby(this@DuelLobby, "${viewer.name.string} closed the menu", blame = listOf(viewer.uuid))
            }
        }
        gui.title = Component.literal(title)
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
