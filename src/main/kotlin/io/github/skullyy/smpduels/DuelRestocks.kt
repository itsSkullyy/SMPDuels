package io.github.skullyy.smpduels

import eu.pb4.sgui.api.elements.GuiElementBuilder
import eu.pb4.sgui.api.gui.SimpleGui
import io.github.skullyy.smpduels.model.Duel
import io.github.skullyy.smpduels.model.DuelPhase
import java.util.UUID
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.EnderChestBlock
import net.minecraft.world.level.block.ShulkerBoxBlock
import net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.resources.ResourceKey
import net.minecraft.world.inventory.MenuType
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerPlayer
import net.minecraft.sounds.SoundEvents
import net.minecraft.network.chat.Component
import net.minecraft.ChatFormatting
import net.minecraft.core.BlockPos
import net.minecraft.world.level.Level

/**
 * Restocks (a per-duel rule, own-inventory duels only): duelists may place shulker boxes and ender chests and open them
 * mid-fight. Only the owner and their teammates can open or break a placed one.
 *
 * - A placed ender chest opens a take-only view of the player's own ender chest, so gear can be pulled out but nothing can
 *   be hidden in it (that would dodge Loot stakes).
 * - When the owner is out (team duels) or the duel ends, every placed box still standing is turned back into an item
 *   (a shulker keeps its contents) and goes back to its owner. It's part of what they brought, so under Loot / Hardcore
 *   a loser's boxes go to the winner like the rest of their inventory.
 */
object DuelRestocks {
    class Placed(val world: ResourceKey<Level>, val pos: BlockPos, val owner: UUID, val ender: Boolean)
    private class Pending(val duel: Duel, val placed: Placed, val tick: Int)

    private val config get() = Duels.config
    private val placed = HashMap<Duel, MutableList<Placed>>()
    private val pending = ArrayList<Pending>()

    fun allowed(duel: Duel): Boolean = duel.settings.restocks && config.restocksEnabled && duel.settings.kit == null

    fun isRestockBlock(block: Block?): Boolean = block is ShulkerBoxBlock || block is EnderChestBlock

    /** A duelist is placing a shulker box / ender chest at [pos]; it's tracked once the block is really there (next tick). */
    fun onPlaceAttempt(duel: Duel, player: ServerPlayer, world: Level, pos: BlockPos, block: Block) {
        val server = world.server ?: return
        pending += Pending(duel, Placed(world.dimension(), pos.immutable(), player.uuid, block is EnderChestBlock), server.tickCount)
    }

    fun tick(server: MinecraftServer) {
        if (pending.isEmpty()) return
        val now = server.tickCount
        val iter = pending.iterator()
        while (iter.hasNext()) {
            val p = iter.next()
            val block = server.getLevel(p.placed.world)?.getBlockState(p.placed.pos)?.block
            val live = p.duel.phase != DuelPhase.ENDING && p.duel in DuelManager.activeDuels()
            if (live && isRestockBlock(block) && (block is EnderChestBlock) == p.placed.ender) {
                val list = placed.getOrPut(p.duel) { ArrayList() }
                if (list.none { it.world == p.placed.world && it.pos == p.placed.pos }) list += p.placed
                iter.remove()
            } else if (!live || now - p.tick > 2) {
                iter.remove()
            }
        }
    }

    /** The tracked box at [pos] in [duel], if one is still there. */
    fun at(duel: Duel, world: Level, pos: BlockPos): Placed? {
        val p = placed[duel]?.firstOrNull { it.world == world.dimension() && it.pos == pos } ?: return null
        val block = world.getBlockState(pos).block
        return if (isRestockBlock(block) && (block is EnderChestBlock) == p.ender) p else null
    }

    fun mayUse(duel: Duel, player: ServerPlayer, p: Placed): Boolean =
        p.owner == player.uuid || duel.sameTeam(p.owner, player.uuid)

    fun ownerName(duel: Duel, p: Placed): String = duel.get(p.owner)?.name ?: "someone"

    /** A take-only view of [player]'s ender chest: click a stack to move it into your inventory. */
    fun openEnderChest(player: ServerPlayer) {
        val ec = player.enderChestInventory
        val gui = SimpleGui(MenuType.GENERIC_9x3, player, false)
        gui.title = Component.literal("Ender chest · take only")
        lateinit var render: () -> Unit
        render = {
            for (i in 0 until 27) {
                val stack = ec.getItem(i)
                if (stack.isEmpty) {
                    gui.clearSlot(i)
                    continue
                }
                gui.setSlot(i, GuiElementBuilder.from(stack.copy())
                    .addLoreLine(Component.empty())
                    .addLoreLine(Component.literal("Click to take").withStyle(ChatFormatting.YELLOW))
                    .setCallback { _, _, _, _ ->
                        val current = ec.getItem(i)
                        if (current.isEmpty) return@setCallback render()
                        val give = current.copy()
                        player.inventory.add(give)
                        if (give.count == current.count) {
                            player.sendSystemMessage(DuelText.error("Your inventory is full."), true)
                        } else {
                            ec.setItem(i, give)
                            DuelText.sound(player, SoundEvents.ITEM_PICKUP, 1.2f, 0.5f)
                        }
                        render()
                    })
            }
        }
        render()
        gui.open()
    }

    /**
     * Takes [owner]'s placed boxes (everyone's if null) out of the world as items, a shulker with its contents.
     * Boxes that were already broken (or replaced) are skipped.
     */
    fun collect(server: MinecraftServer, duel: Duel, owner: UUID? = null): Map<UUID, List<ItemStack>> {
        val list = placed[duel] ?: return emptyMap()
        val out = HashMap<UUID, MutableList<ItemStack>>()
        val iter = list.iterator()
        while (iter.hasNext()) {
            val p = iter.next()
            if (owner != null && p.owner != owner) continue
            iter.remove()
            val world = server.getLevel(p.world) ?: continue
            val state = world.getBlockState(p.pos)
            val stack = when {
                p.ender && state.block is EnderChestBlock -> ItemStack(Items.ENDER_CHEST)
                !p.ender && state.block is ShulkerBoxBlock -> {
                    val s = ItemStack(state.block.asItem())
                    (world.getBlockEntity(p.pos) as? ShulkerBoxBlockEntity)?.let { be ->
                        s.applyComponents(be.collectComponents())
                        be.clearContent()
                    }
                    s
                }
                else -> null
            } ?: continue
            world.setBlock(p.pos, Blocks.AIR.defaultBlockState(), 3)
            out.getOrPut(p.owner) { ArrayList() } += stack
        }
        if (list.isEmpty()) placed.remove(duel)
        return out
    }

    /** Puts [items] in [owner]'s inventory; what doesn't fit (or everything, if they're offline) goes to [overflow]. */
    fun giveBack(owner: UUID, items: List<ItemStack>, overflow: (List<ItemStack>) -> Unit) {
        if (items.isEmpty()) return
        val player = DuelManager.player(owner)
        if (player == null) return overflow(items)
        val left = ArrayList<ItemStack>()
        for (item in items) {
            val give = item.copy()
            player.inventory.add(give)
            if (!give.isEmpty) left += give
        }
        player.inventoryMenu.broadcastChanges()
        player.sendSystemMessage(DuelText.info("Your placed ${if (items.size == 1) "box was" else "boxes were"} picked back up."))
        if (left.isNotEmpty()) overflow(left)
    }

    fun onDuelFinished(duel: Duel) {
        placed.remove(duel)
        pending.removeIf { it.duel === duel }
    }
}
