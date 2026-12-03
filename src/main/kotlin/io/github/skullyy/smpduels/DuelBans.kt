package io.github.skullyy.smpduels

import io.github.skullyy.smpduels.data.DuelSavedState
import io.github.skullyy.smpduels.model.DuelSettings
import net.minecraft.component.DataComponentTypes
import net.minecraft.component.type.BundleContentsComponent
import net.minecraft.component.type.ContainerComponent
import net.minecraft.entity.effect.StatusEffect
import net.minecraft.entity.effect.StatusEffectCategory
import net.minecraft.item.ItemStack
import net.minecraft.item.Items
import net.minecraft.registry.Registries
import net.minecraft.registry.entry.RegistryEntry
import net.minecraft.server.MinecraftServer
import net.minecraft.server.network.ServerPlayerEntity

/**
 * What's banned in a duel: the server-wide lists (DuelConfig.bannedItems etc.) plus the per-duel toggles the
 * challenger switched on. Carrying banned things never stops a duel: at the start of the fight (and every second
 * during it) they're moved to the owner's /duel spoils, and using them is blocked (using, eating, placing, attacking,
 * effects, totem saves).
 */
object DuelBans {
    private val config get() = Duels.config

    class BanSet(
        val items: Set<String>,
        val potions: Set<String>,
        val effects: Set<String>,
        val enchantments: Set<String>,
        val harmfulPotions: Boolean = false,
        val harmfulArrows: Boolean = false,
    ) {
        val isEmpty get() = items.isEmpty() && potions.isEmpty() && effects.isEmpty() && enchantments.isEmpty() && !harmfulPotions && !harmfulArrows

        /** Why [stack] itself is banned ("Mace", "Breach on Netherite Sword"), or null. Doesn't look inside it. */
        fun selfReason(stack: ItemStack): String? {
            if (stack.isEmpty || isEmpty) return null
            if (Registries.ITEM.getId(stack.item).toString() in items) return stack.name.string
            stack.get(DataComponentTypes.POTION_CONTENTS)?.let { contents ->
                val potionId = contents.potion().flatMap { it.key }.map { it.value.toString() }.orElse(null)
                if (potionId != null && potionId in potions) return stack.name.string
                val isPotion = stack.isOf(Items.POTION) || stack.isOf(Items.SPLASH_POTION) || stack.isOf(Items.LINGERING_POTION)
                for (effect in contents.effects) {
                    if (effectBanned(effect.effectType)) return "${stack.name.string} (${effect.effectType.value().name.string})"
                    val harmful = effect.effectType.value().category == StatusEffectCategory.HARMFUL
                    if (harmful && harmfulPotions && isPotion) return "${stack.name.string} (debuff potion)"
                    if (harmful && harmfulArrows && stack.isOf(Items.TIPPED_ARROW)) return "${stack.name.string} (debuff arrow)"
                }
            }
            stack.get(DataComponentTypes.ENCHANTMENTS)?.enchantments?.forEach { enchantment ->
                val id = enchantment.key.map { it.value.toString() }.orElse(null)
                if (id != null && id in enchantments) return "${enchantment.value().description().string} on ${stack.name.string}"
            }
            return null
        }

        /** Why [stack] is banned, looking inside bundles too, or null. */
        fun reason(stack: ItemStack): String? {
            selfReason(stack)?.let { return it }
            if (stack.isEmpty || isEmpty) return null
            stack.get(DataComponentTypes.BUNDLE_CONTENTS)?.iterate()?.forEach { inner -> reason(inner)?.let { return "$it (in a bundle)" } }
            return null
        }

        fun effectBanned(effect: RegistryEntry<StatusEffect>): Boolean =
            effects.isNotEmpty() && effect.key.map { it.value.toString() in effects }.orElse(false)
    }

    fun toggles() = config.duelRuleToggles.filter { it.id.isNotBlank() }

    fun forSettings(settings: DuelSettings): BanSet {
        val on = toggles().filter { it.id in settings.bans }
        val kitBans = settings.kit?.let { config.kits[it]?.bannedItems } ?: emptyList()
        return BanSet(
            items = (config.bannedItems + on.flatMap { it.items } + kitBans).toSet(),
            potions = (config.bannedPotions + on.flatMap { it.potions }).toSet(),
            effects = (config.bannedEffects + on.flatMap { it.effects }).toSet(),
            enchantments = (config.bannedEnchantments + on.flatMap { it.enchantments }).toSet(),
            harmfulPotions = on.any { it.harmfulPotions },
            harmfulArrows = on.any { it.harmfulArrows },
        )
    }

    /** Shulker boxes count only when they can be opened mid-fight (Restocks); otherwise what's inside can't be reached. */
    private fun opensShulkers(settings: DuelSettings) = settings.restocks && config.restocksEnabled

    /**
     * Takes [stack] apart: the banned pieces go into [out], what's allowed is returned (EMPTY if nothing). Looks inside
     * bundles, and inside shulker boxes when [shulkers].
     */
    private fun strip(stack: ItemStack, bans: BanSet, shulkers: Boolean, out: MutableList<ItemStack>): ItemStack {
        if (stack.isEmpty) return stack
        if (bans.selfReason(stack) != null) { out += stack.copy(); return ItemStack.EMPTY }
        stack.get(DataComponentTypes.BUNDLE_CONTENTS)?.let { bundle ->
            val inner = bundle.iterateCopy().toList()
            val before = out.size
            val kept = inner.map { strip(it, bans, shulkers, out) }.filter { !it.isEmpty }
            if (out.size != before) {
                val copy = stack.copy()
                copy.set(DataComponentTypes.BUNDLE_CONTENTS, BundleContentsComponent(kept))
                return copy
            }
        }
        if (shulkers) stack.get(DataComponentTypes.CONTAINER)?.let { container ->
            val slots = container.stream().toList()
            val before = out.size
            val kept = slots.map { strip(it, bans, shulkers, out) }
            if (out.size != before) {
                val copy = stack.copy()
                copy.set(DataComponentTypes.CONTAINER, ContainerComponent.fromStacks(kept))
                return copy
            }
        }
        return stack
    }

    /** Everything banned that [player] is carrying for [settings] (inventory, armor, offhand, cursor), by name. Nothing is changed. */
    fun carried(player: ServerPlayerEntity, settings: DuelSettings): List<String> {
        if (settings.kit != null) return emptyList()
        val bans = forSettings(settings)
        if (bans.isEmpty) return emptyList()
        val out = ArrayList<ItemStack>()
        val inv = player.inventory
        for (i in 0 until inv.size()) strip(inv.getStack(i).copy(), bans, opensShulkers(settings), out)
        strip(player.currentScreenHandler.cursorStack.copy(), bans, opensShulkers(settings), out)
        return out.groupBy { it.name.string }.map { (name, stacks) -> val n = stacks.sumOf { it.count }; if (n > 1) "$name ×$n" else name }
    }

    /** "Your Totem of Undying ×2 will be moved to /duel spoils for this fight." or null. */
    fun warning(player: ServerPlayerEntity, settings: DuelSettings, self: Boolean): String? {
        val items = carried(player, settings)
        if (items.isEmpty()) return null
        val whose = if (self) "Your" else "${player.name.string}'s"
        return "$whose ${items.joinToString(", ")} ${if (items.size == 1) "is" else "are"} banned in this duel and will be moved to /duel spoils for the fight."
    }

    /**
     * Moves every banned thing [player] carries into their /duel spoils (saved with the world before anything is removed,
     * so a crash can't lose it). Own-inventory duels only. Returns how the moved items read, for a message.
     */
    fun confiscate(server: MinecraftServer, player: ServerPlayerEntity, settings: DuelSettings): List<String> {
        if (settings.kit != null) return emptyList()
        val bans = forSettings(settings)
        if (bans.isEmpty) return emptyList()
        val shulkers = opensShulkers(settings)
        val inv = player.inventory
        val moved = ArrayList<ItemStack>()
        val replace = HashMap<Int, ItemStack>()
        for (i in 0 until inv.size()) {
            val stack = inv.getStack(i)
            if (stack.isEmpty) continue
            val before = moved.size
            val kept = strip(stack, bans, shulkers, moved)
            if (moved.size != before) replace[i] = kept
        }
        val cursor = player.currentScreenHandler.cursorStack
        var newCursor: ItemStack? = null
        if (!cursor.isEmpty) {
            val before = moved.size
            val kept = strip(cursor, bans, shulkers, moved)
            if (moved.size != before) newCursor = kept
        }
        if (moved.isEmpty()) return emptyList()
        // Into spoils first, then off the player.
        val state = DuelSavedState.get(server)
        state.addSpoils(player.uuid, moved)
        replace.forEach { (slot, stack) -> inv.setStack(slot, stack) }
        newCursor?.let { player.currentScreenHandler.cursorStack = it }
        player.currentScreenHandler.sendContentUpdates()
        player.playerScreenHandler.sendContentUpdates()
        return moved.groupBy { it.name.string }.map { (name, stacks) -> val n = stacks.sumOf { it.count }; if (n > 1) "$name ×$n" else name }
    }

    /** A death-protection item (totem) in either hand that's banned in [player]'s duel: it mustn't save them. */
    fun deathProtectorBanned(player: ServerPlayerEntity, settings: DuelSettings): Boolean {
        val bans = forSettings(settings)
        if (bans.isEmpty) return false
        return listOf(player.mainHandStack, player.offHandStack).any {
            it.get(DataComponentTypes.DEATH_PROTECTION) != null && bans.selfReason(it) != null
        }
    }

    /** Whether the health bossbar and hearts above heads are shown in a duel with [settings]. */
    fun healthShown(settings: DuelSettings): Boolean = when (config.healthIndicators) {
        HealthIndicators.ALWAYS -> true
        HealthIndicators.NEVER -> false
        HealthIndicators.PER_DUEL -> settings.healthDisplay
    }

    /** Lines for menus: the server-wide bans and the ones switched on for this duel. */
    fun describe(settings: DuelSettings): List<String> {
        val lines = ArrayList<String>()
        val global = (config.bannedItems + config.bannedPotions + config.bannedEffects + config.bannedEnchantments)
            .map { it.substringAfter(':').replace('_', ' ') }
        if (global.isNotEmpty()) lines += "Always banned: ${global.joinToString(", ")}"
        val on = toggles().filter { it.id in settings.bans }.map { it.name }
        lines += if (on.isEmpty()) "No extra bans for this duel" else "Banned this duel: ${on.joinToString(", ")}"
        if (settings.kit == null && on.isNotEmpty()) lines += "Banned items you carry go to /duel spoils for the fight"
        if (settings.restocks) lines += "Restocks: shulker boxes and ender chests allowed"
        lines += if (healthShown(settings)) "Health display: on" else "Health display: off"
        return lines
    }
}
