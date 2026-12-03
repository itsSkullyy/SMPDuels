package io.github.skullyy.smpduels

import eu.pb4.sgui.api.elements.GuiElementBuilder
import eu.pb4.sgui.api.gui.SimpleGui
import java.util.UUID
import net.minecraft.entity.EquipmentSlot
import net.minecraft.item.Item
import net.minecraft.item.ItemStack
import net.minecraft.item.Items
import net.minecraft.screen.ScreenHandlerType
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.text.Text
import net.minecraft.util.Formatting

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
    val effects: List<Text>,
    val pops: Int,
    val totemsLeft: Int,
) {
    companion object {
        fun capture(player: ServerPlayerEntity, viewers: Set<UUID>, now: Int, pops: Int, healthOverride: Float? = null): InventorySnapshot {
            val inv = player.inventory
            return InventorySnapshot(
                owner = player.uuid,
                ownerName = player.name.string,
                viewers = viewers,
                createdTick = now,
                main = (0 until 36).map { inv.getStack(it).copy() },
                armor = listOf(EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET)
                    .map { player.getEquippedStack(it).copy() },
                offhand = player.offHandStack.copy(),
                health = healthOverride ?: player.health,
                absorption = player.absorptionAmount,
                food = player.hungerManager.foodLevel,
                effects = player.statusEffects.map { effect ->
                    Text.empty().append(effect.effectType.value().name)
                        .append(Text.literal(" " + romanLevel(effect.amplifier + 1) + " " + DuelText.formatTime(effect.duration)))
                        .formatted(Formatting.GRAY)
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
    fun open(viewer: ServerPlayerEntity, title: Text? = null, onBack: (() -> Unit)? = null) {
        val gui = SimpleGui(ScreenHandlerType.GENERIC_9X6, viewer, false)
        gui.title = title ?: Text.literal("$ownerName's inventory (end of duel)")

        // Row 1: armor, offhand, vitals
        armor.forEachIndexed { i, stack -> gui.setSlot(i, display(stack, Items.GRAY_STAINED_GLASS_PANE, "Empty armor slot")) }
        gui.setSlot(5, display(offhand, Items.GRAY_STAINED_GLASS_PANE, "Empty offhand"))

        gui.setSlot(6, GuiElementBuilder(Items.GLISTERING_MELON_SLICE)
            .setName(Text.literal("Health ❤ ${DuelText.hearts(health)}").formatted(Formatting.RED))
            .apply { if (absorption > 0) addLoreLine(Text.literal("Absorption +${DuelText.hearts(absorption)} ❤").formatted(Formatting.GOLD)) }
            .addLoreLine(Text.literal("Food $food / 20").formatted(Formatting.GRAY)))
        gui.setSlot(7, GuiElementBuilder(Items.TOTEM_OF_UNDYING)
            .setName(Text.literal("Totems").formatted(Formatting.YELLOW))
            .addLoreLine(Text.literal("Popped: $pops").formatted(Formatting.GRAY))
            .addLoreLine(Text.literal("Left: $totemsLeft").formatted(Formatting.GRAY))
            .setCount(totemsLeft.coerceIn(1, 64)))
        gui.setSlot(8, GuiElementBuilder(Items.POTION)
            .setName(Text.literal(if (effects.isEmpty()) "No active effects" else "Active effects").formatted(Formatting.LIGHT_PURPLE))
            .apply { effects.forEach { addLoreLine(it) } }
            .hideDefaultTooltip())

        // Rows 2-4: main inventory (slots 9-35), row 5: hotbar (0-8)
        for (i in 9 until 36) gui.setSlot(i, display(main[i], null, null))
        for (i in 0 until 9) gui.setSlot(36 + i, display(main[i], null, null))

        // Row 6: filler + close
        for (i in 45 until 54) gui.setSlot(i, GuiElementBuilder(Items.BLACK_STAINED_GLASS_PANE).hideTooltip())
        if (onBack != null) {
            gui.setSlot(49, GuiElementBuilder(Items.ARROW).setName(Text.literal("Back").formatted(Formatting.YELLOW))
                .setCallback { _, _, _ -> onBack() })
        } else {
            gui.setSlot(49, GuiElementBuilder(Items.BARRIER).setName(Text.literal("Close").formatted(Formatting.RED))
                .setCallback { _, _, _ -> gui.close() })
        }

        gui.open()
    }

    /** Display-only element: SGUI elements can't be taken out of the menu. */
    private fun display(stack: ItemStack, emptyIcon: Item?, emptyName: String?): GuiElementBuilder =
        if (stack.isEmpty) {
            if (emptyIcon == null) GuiElementBuilder(Items.AIR)
            else GuiElementBuilder(emptyIcon).setName(Text.literal(emptyName ?: "").formatted(Formatting.DARK_GRAY))
        } else {
            GuiElementBuilder.from(stack.copy())
        }
}
