package io.github.skullyy.smpduels

import eu.pb4.sgui.api.elements.GuiElementBuilder
import eu.pb4.sgui.api.gui.SimpleGui
import io.github.skullyy.smpduels.data.DuelSavedState
import io.github.skullyy.smpduels.kit.KitManager
import java.util.UUID
import net.minecraft.entity.ItemEntity
import net.minecraft.item.ItemStack
import net.minecraft.item.Items
import net.minecraft.screen.ScreenHandlerType
import net.minecraft.server.MinecraftServer
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.server.world.ServerWorld
import net.minecraft.sound.SoundEvents
import net.minecraft.text.Text
import net.minecraft.util.Formatting

/**
 * Moving items between players for loot and wagers, and the spoils stash.
 *
 * Invariant: every item is always in exactly one place (a player inventory, escrow, or a spoils stash).
 * Items are never dropped on the ground and never put in physical containers.
 */
object DuelStakes {

    private fun state(server: MinecraftServer) = DuelSavedState.get(server)

    // Delivery

    /**
     * Gives [items] to [uuid]: straight into their inventory if they're online, anything that doesn't fit
     * (or everything, if offline) into their spoils stash. Returns how many stacks went to the stash.
     */
    fun deliver(server: MinecraftServer, uuid: UUID, items: List<ItemStack>, what: String): Int {
        val real = items.filterNot { it.isEmpty || KitManager.isKitItem(it) }
        if (real.isEmpty()) return 0
        val player = server.playerManager.getPlayer(uuid)
        val leftover = ArrayList<ItemStack>()
        // Wearing a kit (their own items are in the kit stash): the inventory is wiped when the match ends, so anything
        // given now would be lost. It all waits in spoils instead.
        if (player != null && !player.isDisconnected && !KitManager.hasStash(uuid)) {
            for (stack in real) {
                val copy = stack.copy()
                player.inventory.insertStack(copy)
                if (!copy.isEmpty) leftover += copy
            }
            player.currentScreenHandler.sendContentUpdates()
        } else {
            leftover += real
        }
        if (leftover.isNotEmpty()) state(server).addSpoils(uuid, leftover)

        player?.let {
            val stored = Text.literal(" (${leftover.size} stack${if (leftover.size == 1) "" else "s"} sent to ").formatted(Formatting.GRAY)
                .append(DuelText.button("/duel spoils", Formatting.AQUA, "/duel spoils", "Open your spoils stash"))
                .append(Text.literal(")").formatted(Formatting.GRAY))
            val msg = DuelText.prefixed(Text.literal("+${real.size} stack${if (real.size == 1) "" else "s"} $what").formatted(Formatting.GREEN))
            if (leftover.isNotEmpty()) msg.append(stored)
            it.sendMessage(msg)
        }
        return leftover.size
    }

    // Loot

    /**
     * Takes everything the loser is carrying: main inventory, armor, offhand, any stack on their cursor, their 2x2
     * crafting grid, and items they threw on the ground nearby during the fight.
     */
    fun collectLoot(loser: ServerPlayerEntity): List<ItemStack> {
        val out = ArrayList<ItemStack>()

        for (handler in linkedSetOf(loser.currentScreenHandler, loser.playerScreenHandler)) {
            val cursor = handler.cursorStack
            if (!cursor.isEmpty) {
                out += cursor.copy()
                handler.cursorStack = ItemStack.EMPTY
            }
        }

        val grid = loser.playerScreenHandler.craftingInput
        for (i in 0 until grid.size()) {
            val stack = grid.removeStack(i)
            if (!stack.isEmpty) out += stack
        }

        val inv = loser.inventory
        for (i in 0 until inv.size()) {
            val stack = inv.removeStack(i)
            if (!stack.isEmpty) out += stack
        }

        val world = loser.entityWorld as ServerWorld
        val thrown = world.getEntitiesByClass(ItemEntity::class.java, loser.boundingBox.expand(64.0)) {
            it.isAlive && it.owner?.uuid == loser.uuid
        }
        for (item in thrown) {
            out += item.stack.copy()
            item.discard()
        }

        loser.currentScreenHandler.sendContentUpdates()
        loser.playerScreenHandler.sendContentUpdates()
        return out
    }

    // Escrow

    /** Startup: anything still in escrow belongs to a duel that never finished (crash), so it goes back to its owner. */
    fun refundAllEscrow(server: MinecraftServer) {
        val st = state(server)
        // Team-duel loot won before a crash: it was won, so it goes to the killer.
        for (killer in st.heldLoot.keys.toList()) {
            val items = st.takeHeldLoot(killer)
            st.addSpoils(killer, items)
            Duels.LOGGER.info("Moved {} stacks of held team-duel loot to {}'s duel spoils after an unfinished duel", items.size, killer)
        }
        for (owner in st.escrow.keys.toList()) {
            val items = st.takeEscrow(owner)
            st.addSpoils(owner, items)
            Duels.LOGGER.info("Refunded {} wagered stacks to {}'s duel spoils after an unfinished duel", items.size, owner)
        }
    }

    fun refundEscrow(server: MinecraftServer, owner: UUID) {
        val items = state(server).takeEscrow(owner)
        deliver(server, owner, items, "wager returned")
    }

    fun payWagers(server: MinecraftServer, winner: UUID, a: UUID, b: UUID) {
        val items = state(server).takeEscrow(a) + state(server).takeEscrow(b)
        deliver(server, winner, items, "from the wager")
    }

    // Spoils stash

    fun notifyOnJoin(player: ServerPlayerEntity) {
        val st = state(player.entityWorld.server!!)
        st.removeKitSpoils(player.uuid)
        val count = st.spoils[player.uuid]?.size ?: 0
        if (count == 0) return
        player.sendMessage(
            DuelText.info("You have $count stack${if (count == 1) "" else "s"} of duel spoils waiting. ")
                .append(DuelText.button("Open", Formatting.AQUA, "/duel spoils", "Open your spoils stash"))
        )
    }

    fun openSpoils(player: ServerPlayerEntity, page: Int = 0) {
        val server = player.entityWorld.server ?: return
        // Mid-duel it would work like a portable ender chest (pull in fresh gear / stash loot before losing).
        if (DuelManager.duelOf(player.uuid) != null) return player.sendMessage(DuelText.error("You can't open your spoils during a duel."))
        state(server).removeKitSpoils(player.uuid)
        val gui = SimpleGui(ScreenHandlerType.GENERIC_9X6, player, false)
        var currentPage = page

        lateinit var render: () -> Unit
        render = render@{
            val st = state(server)
            val items = st.spoils[player.uuid] ?: emptyList<ItemStack>()
            val pages = ((items.size + 44) / 45).coerceAtLeast(1)
            currentPage = currentPage.coerceIn(0, pages - 1)
            gui.title = Text.literal("Duel spoils" + if (pages > 1) " (${currentPage + 1}/$pages)" else "")

            for (i in 0 until 54) gui.clearSlot(i)
            val start = currentPage * 45
            for (slot in 0 until 45) {
                val index = start + slot
                if (index >= items.size) break
                val stack = items[index]
                gui.setSlot(slot, GuiElementBuilder.from(stack.copy())
                    .addLoreLine(Text.empty())
                    .addLoreLine(Text.literal("Click to take").formatted(Formatting.YELLOW))
                    .setCallback { _, _, _ ->
                        withdraw(player, index)
                        render()
                    })
            }
            for (i in 45 until 54) gui.setSlot(i, GuiElementBuilder(Items.BLACK_STAINED_GLASS_PANE).hideTooltip())
            if (currentPage > 0) gui.setSlot(45, GuiElementBuilder(Items.ARROW).setName(Text.literal("Previous page"))
                .setCallback { _, _, _ -> currentPage--; render() })
            if (currentPage < pages - 1) gui.setSlot(53, GuiElementBuilder(Items.ARROW).setName(Text.literal("Next page"))
                .setCallback { _, _, _ -> currentPage++; render() })
            gui.setSlot(48, GuiElementBuilder(Items.BOOK)
                .setName(Text.literal("Duel spoils").formatted(Formatting.GOLD, Formatting.BOLD))
                .addLoreLine(Text.literal("Loot and wagers that didn't fit in").formatted(Formatting.GRAY))
                .addLoreLine(Text.literal("your inventory end up here.").formatted(Formatting.GRAY))
                .addLoreLine(Text.literal("You can only take items out.").formatted(Formatting.DARK_GRAY)))
            gui.setSlot(50, GuiElementBuilder(Items.HOPPER)
                .setName(Text.literal("Take everything that fits").formatted(Formatting.GREEN))
                .setCallback { _, _, _ ->
                    val list = state(server).spoils[player.uuid] ?: return@setCallback
                    for (i in list.indices.reversed()) withdraw(player, i, quiet = true)
                    render()
                })
        }
        render()
        gui.open()
    }

    /** Moves as much of stash entry [index] into the player's inventory as fits. */
    private fun withdraw(player: ServerPlayerEntity, index: Int, quiet: Boolean = false) {
        val server = player.entityWorld.server ?: return
        val st = state(server)
        val list = st.spoils[player.uuid] ?: return
        if (index !in list.indices) return
        // Wearing a kit: it would land in the kit inventory and be wiped with it when the match ends.
        if (KitManager.hasStash(player.uuid)) {
            if (!quiet) player.sendMessage(DuelText.error("You can't take spoils while wearing a kit."))
            return
        }
        val stack = list[index]
        val copy = stack.copy()
        player.inventory.insertStack(copy)
        val moved = stack.count - copy.count
        if (moved <= 0) {
            if (!quiet) {
                player.sendMessage(DuelText.error("Your inventory is full."), true)
                DuelText.sound(player, SoundEvents.BLOCK_NOTE_BLOCK_BASS, 0.6f)
            }
            return
        }
        stack.count = copy.count
        st.spoilsChanged(player.uuid)
        player.currentScreenHandler.sendContentUpdates()
        if (!quiet) DuelText.sound(player, SoundEvents.ENTITY_ITEM_PICKUP, 1.2f, 0.5f)
    }
}
