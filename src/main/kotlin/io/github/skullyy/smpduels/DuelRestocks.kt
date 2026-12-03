package io.github.skullyy.smpduels

import eu.pb4.sgui.api.elements.GuiElementBuilder
import eu.pb4.sgui.api.gui.SimpleGui
import io.github.skullyy.smpduels.model.Duel
import io.github.skullyy.smpduels.model.DuelPhase
import java.util.UUID
import net.minecraft.block.Block
import net.minecraft.block.Blocks
import net.minecraft.block.EnderChestBlock
import net.minecraft.block.ShulkerBoxBlock
import net.minecraft.block.entity.ShulkerBoxBlockEntity
import net.minecraft.item.ItemStack
import net.minecraft.item.Items
import net.minecraft.registry.RegistryKey
import net.minecraft.screen.ScreenHandlerType
import net.minecraft.server.MinecraftServer
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.sound.SoundEvents
import net.minecraft.text.Text
import net.minecraft.util.Formatting
import net.minecraft.util.math.BlockPos
import net.minecraft.world.World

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
    class Placed(val world: RegistryKey<World>, val pos: BlockPos, val owner: UUID, val ender: Boolean)
    private class Pending(val duel: Duel, val placed: Placed, val tick: Int)

    private val config get() = Duels.config
    private val placed = HashMap<Duel, MutableList<Placed>>()
    private val pending = ArrayList<Pending>()

    fun allowed(duel: Duel): Boolean = duel.settings.restocks && config.restocksEnabled && duel.settings.kit == null

    fun isRestockBlock(block: Block?): Boolean = block is ShulkerBoxBlock || block is EnderChestBlock

    /** A duelist is placing a shulker box / ender chest at [pos]; it's tracked once the block is really there (next tick). */
    fun onPlaceAttempt(duel: Duel, player: ServerPlayerEntity, world: World, pos: BlockPos, block: Block) {
        val server = world.server ?: return
        pending += Pending(duel, Placed(world.registryKey, pos.toImmutable(), player.uuid, block is EnderChestBlock), server.ticks)
    }

    fun tick(server: MinecraftServer) {
        if (pending.isEmpty()) return
        val now = server.ticks
        val iter = pending.iterator()
        while (iter.hasNext()) {
            val p = iter.next()
            val block = server.getWorld(p.placed.world)?.getBlockState(p.placed.pos)?.block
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
    fun at(duel: Duel, world: World, pos: BlockPos): Placed? {
        val p = placed[duel]?.firstOrNull { it.world == world.registryKey && it.pos == pos } ?: return null
        val block = world.getBlockState(pos).block
        return if (isRestockBlock(block) && (block is EnderChestBlock) == p.ender) p else null
    }

    fun mayUse(duel: Duel, player: ServerPlayerEntity, p: Placed): Boolean =
        p.owner == player.uuid || duel.sameTeam(p.owner, player.uuid)

    fun ownerName(duel: Duel, p: Placed): String = duel.get(p.owner)?.name ?: "someone"

    /** A take-only view of [player]'s ender chest: click a stack to move it into your inventory. */
    fun openEnderChest(player: ServerPlayerEntity) {
        val ec = player.enderChestInventory
        val gui = SimpleGui(ScreenHandlerType.GENERIC_9X3, player, false)
        gui.title = Text.literal("Ender chest · take only")
        lateinit var render: () -> Unit
        render = {
            for (i in 0 until 27) {
                val stack = ec.getStack(i)
                if (stack.isEmpty) {
                    gui.clearSlot(i)
                    continue
                }
                gui.setSlot(i, GuiElementBuilder.from(stack.copy())
                    .addLoreLine(Text.empty())
                    .addLoreLine(Text.literal("Click to take").formatted(Formatting.YELLOW))
                    .setCallback { _, _, _ ->
                        val current = ec.getStack(i)
                        if (current.isEmpty) return@setCallback render()
                        val give = current.copy()
                        player.inventory.insertStack(give)
                        if (give.count == current.count) {
                            player.sendMessage(DuelText.error("Your inventory is full."), true)
                        } else {
                            ec.setStack(i, give)
                            DuelText.sound(player, SoundEvents.ENTITY_ITEM_PICKUP, 1.2f, 0.5f)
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
            val world = server.getWorld(p.world) ?: continue
            val state = world.getBlockState(p.pos)
            val stack = when {
                p.ender && state.block is EnderChestBlock -> ItemStack(Items.ENDER_CHEST)
                !p.ender && state.block is ShulkerBoxBlock -> {
                    val s = ItemStack(state.block.asItem())
                    (world.getBlockEntity(p.pos) as? ShulkerBoxBlockEntity)?.let { be ->
                        s.applyComponentsFrom(be.createComponentMap())
                        be.clear()
                    }
                    s
                }
                else -> null
            } ?: continue
            world.setBlockState(p.pos, Blocks.AIR.defaultState, 3)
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
            player.inventory.insertStack(give)
            if (!give.isEmpty) left += give
        }
        player.playerScreenHandler.sendContentUpdates()
        player.sendMessage(DuelText.info("Your placed ${if (items.size == 1) "box was" else "boxes were"} picked back up."))
        if (left.isNotEmpty()) overflow(left)
    }

    fun onDuelFinished(duel: Duel) {
        placed.remove(duel)
        pending.removeIf { it.duel === duel }
    }
}
