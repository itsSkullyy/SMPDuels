package io.github.skullyy.smpduels

import eu.pb4.sgui.api.elements.GuiElementBuilder
import eu.pb4.sgui.api.gui.SimpleGui
import java.util.UUID
import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.item.Item
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.inventory.MenuType
import net.minecraft.server.level.ServerPlayer
import net.minecraft.network.chat.Component
import net.minecraft.ChatFormatting

/**
 * Read-only copy of a duelist's inventory and vitals at the moment their duel ended,
 * viewable by either duelist from the post-match summary ("[View inventory]").
 */
class InventorySnapshot(
    val owner: UUID,
    val ownerName: String,
    /** Players allowed to open it (both duelists). */
    val viewers: Set<UUID>,
    val createdTick: Int,
    val main: List<ItemStack>,          // 36 slots, 0-8 = hotbar
    val armor: List<ItemStack>,         // head, chest, legs, feet
    val offhand: ItemStack,
    val health: Float,
    val absorption: Float,
    val food: Int,
    val effects: List<Component>,
    val pops: Int,
    val totemsLeft: Int,
) {
    companion object {
        fun capture(player: ServerPlayer, viewers: Set<UUID>, now: Int, pops: Int, healthOverride: Float? = null): InventorySnapshot {
            val inv = player.inventory
            return InventorySnapshot(
                owner = player.uuid,
                ownerName = player.name.string,
                viewers = viewers,
                createdTick = now,
                main = (0 until 36).map { inv.getItem(it).copy() },
                armor = listOf(EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET)
                    .map { player.getItemBySlot(it).copy() },
                offhand = player.offhandItem.copy(),
                health = healthOverride ?: player.health,
                absorption = player.absorptionAmount,
                food = player.foodData.foodLevel,
                effects = player.activeEffects.map { effect ->
                    Component.empty().append(effect.effect.value().displayName)
                        .append(Component.literal(" " + romanLevel(effect.amplifier + 1) + " " + DuelText.formatTime(effect.duration)))
                        .withStyle(ChatFormatting.GRAY)
                },
                pops = pops,
                totemsLeft = DuelManager.countTotems(player),
            )
        }

        private fun romanLevel(level: Int) = when (level) { 1 -> "I"; 2 -> "II"; 3 -> "III"; 4 -> "IV"; 5 -> "V"; else -> level.toString() }
    }

    /**
     * Opens the read-only view. [title] defaults to the post-duel wording; [onBack] turns the Close button into
     * a Back button (used when previewing a kit from the duel menus).
     */
    fun open(viewer: ServerPlayer, title: Component? = null, onBack: (() -> Unit)? = null) {
        val gui = SimpleGui(MenuType.GENERIC_9x6, viewer, false)
        gui.title = title ?: Component.literal("$ownerName's inventory (end of duel)")

        // Row 1: armor, offhand, vitals
        armor.forEachIndexed { i, stack -> gui.setSlot(i, display(stack, Items.STAINED_GLASS_PANE.gray(), "Empty armor slot")) }
        gui.setSlot(5, display(offhand, Items.STAINED_GLASS_PANE.gray(), "Empty offhand"))

        gui.setSlot(6, GuiElementBuilder(Items.GLISTERING_MELON_SLICE)
            .setName(Component.literal("Health ❤ ${DuelText.hearts(health)}").withStyle(ChatFormatting.RED))
            .apply { if (absorption > 0) addLoreLine(Component.literal("Absorption +${DuelText.hearts(absorption)} ❤").withStyle(ChatFormatting.GOLD)) }
            .addLoreLine(Component.literal("Food $food / 20").withStyle(ChatFormatting.GRAY)))
        gui.setSlot(7, GuiElementBuilder(Items.TOTEM_OF_UNDYING)
            .setName(Component.literal("Totems").withStyle(ChatFormatting.YELLOW))
            .addLoreLine(Component.literal("Popped: $pops").withStyle(ChatFormatting.GRAY))
            .addLoreLine(Component.literal("Left: $totemsLeft").withStyle(ChatFormatting.GRAY))
            .setCount(totemsLeft.coerceIn(1, 64)))
        gui.setSlot(8, GuiElementBuilder(Items.POTION)
            .setName(Component.literal(if (effects.isEmpty()) "No active effects" else "Active effects").withStyle(ChatFormatting.LIGHT_PURPLE))
            .apply { effects.forEach { addLoreLine(it) } }
            .hideDefaultTooltip())

        // Rows 2-4: main inventory (slots 9-35), row 5: hotbar (0-8)
        for (i in 9 until 36) gui.setSlot(i, display(main[i], null, null))
        for (i in 0 until 9) gui.setSlot(36 + i, display(main[i], null, null))

        // Row 6: filler + close
        for (i in 45 until 54) gui.setSlot(i, GuiElementBuilder(Items.STAINED_GLASS_PANE.black()).hideTooltip())
        if (onBack != null) {
            gui.setSlot(49, GuiElementBuilder(Items.ARROW).setName(Component.literal("Back").withStyle(ChatFormatting.YELLOW))
                .setCallback { _, _, _, _ -> onBack() })
        } else {
            gui.setSlot(49, GuiElementBuilder(Items.BARRIER).setName(Component.literal("Close").withStyle(ChatFormatting.RED))
                .setCallback { _, _, _, _ -> gui.close() })
        }

        gui.open()
    }

    /** Display-only element: SGUI elements can't be taken out of the menu. */
    private fun display(stack: ItemStack, emptyIcon: Item?, emptyName: String?): GuiElementBuilder =
        if (stack.isEmpty) {
            if (emptyIcon == null) GuiElementBuilder(Items.AIR)
            else GuiElementBuilder(emptyIcon).setName(Component.literal(emptyName ?: "").withStyle(ChatFormatting.DARK_GRAY))
        } else {
            GuiElementBuilder.from(stack.copy())
        }
}
