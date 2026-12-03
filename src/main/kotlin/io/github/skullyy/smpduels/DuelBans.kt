package io.github.skullyy.smpduels

import io.github.skullyy.smpduels.data.DuelSavedState
import io.github.skullyy.smpduels.model.DuelSettings
import net.minecraft.core.component.DataComponents
import net.minecraft.world.item.component.BundleContents
import net.minecraft.world.item.component.ItemContainerContents
import net.minecraft.world.effect.MobEffect
import net.minecraft.world.effect.MobEffectCategory
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.ItemStackTemplate
import net.minecraft.world.item.Items
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.core.Holder
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerPlayer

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
            if (BuiltInRegistries.ITEM.getId(stack.item).toString() in items) return stack.hoverName.string
            stack.get(DataComponents.POTION_CONTENTS)?.let { contents ->
                val potionId = contents.potion().flatMap { it.unwrapKey() }.map { it.identifier().toString() }.orElse(null)
                if (potionId != null && potionId in potions) return stack.hoverName.string
                val isPotion = stack.`is`(Items.POTION) || stack.`is`(Items.SPLASH_POTION) || stack.`is`(Items.LINGERING_POTION)
                for (effect in contents.allEffects) {
                    if (effectBanned(effect.effect)) return "${stack.hoverName.string} (${effect.effect.value().displayName.string})"
                    val harmful = effect.effect.value().category == MobEffectCategory.HARMFUL
                    if (harmful && harmfulPotions && isPotion) return "${stack.hoverName.string} (debuff potion)"
                    if (harmful && harmfulArrows && stack.`is`(Items.TIPPED_ARROW)) return "${stack.hoverName.string} (debuff arrow)"
                }
            }
            stack.get(DataComponents.ENCHANTMENTS)?.keySet()?.forEach { enchantment ->
                val id = enchantment.unwrapKey().map { it.identifier().toString() }.orElse(null)
                if (id != null && id in enchantments) return "${enchantment.value().description().string} on ${stack.hoverName.string}"
            }
            return null
        }

        /** Why [stack] is banned, looking inside bundles too, or null. */
        fun reason(stack: ItemStack): String? {
            selfReason(stack)?.let { return it }
            if (stack.isEmpty || isEmpty) return null
            stack.get(DataComponents.BUNDLE_CONTENTS)?.itemCopyStream()?.toList()?.forEach { inner -> reason(inner)?.let { return "$it (in a bundle)" } }
            return null
        }

        fun effectBanned(effect: Holder<MobEffect>): Boolean =
            effects.isNotEmpty() && effect.unwrapKey().map { it.identifier().toString() in effects }.orElse(false)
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
        stack.get(DataComponents.BUNDLE_CONTENTS)?.let { bundle ->
            val inner = bundle.itemCopyStream().toList()
            val before = out.size
            val kept = inner.map { strip(it, bans, shulkers, out) }.filter { !it.isEmpty }
            if (out.size != before) {
                val copy = stack.copy()
                copy.set(DataComponents.BUNDLE_CONTENTS, BundleContents(kept.map { ItemStackTemplate.fromNonEmptyStack(it) }))
                return copy
            }
        }
        if (shulkers) stack.get(DataComponents.CONTAINER)?.let { container ->
            val slots = container.allItemsCopyStream().toList()
            val before = out.size
            val kept = slots.map { strip(it, bans, shulkers, out) }
            if (out.size != before) {
                val copy = stack.copy()
                copy.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(kept))
                return copy
            }
        }
        return stack
    }

    /** Everything banned that [player] is carrying for [settings] (inventory, armor, offhand, cursor), by name. Nothing is changed. */
    fun carried(player: ServerPlayer, settings: DuelSettings): List<String> {
        if (settings.kit != null) return emptyList()
        val bans = forSettings(settings)
        if (bans.isEmpty) return emptyList()
        val out = ArrayList<ItemStack>()
        val inv = player.inventory
        for (i in 0 until inv.getContainerSize()) strip(inv.getItem(i).copy(), bans, opensShulkers(settings), out)
        strip(player.containerMenu.carried.copy(), bans, opensShulkers(settings), out)
        return out.groupBy { it.hoverName.string }.map { (name, stacks) -> val n = stacks.sumOf { it.count }; if (n > 1) "$name ×$n" else name }
    }

    /** "Your Totem of Undying ×2 will be moved to /duel spoils for this fight." or null. */
    fun warning(player: ServerPlayer, settings: DuelSettings, self: Boolean): String? {
        val items = carried(player, settings)
        if (items.isEmpty()) return null
        val whose = if (self) "Your" else "${player.name.string}'s"
        return "$whose ${items.joinToString(", ")} ${if (items.size == 1) "is" else "are"} banned in this duel and will be moved to /duel spoils for the fight."
    }

    /**
     * Moves every banned thing [player] carries into their /duel spoils (saved with the world before anything is removed,
     * so a crash can't lose it). Own-inventory duels only. Returns how the moved items read, for a message.
     */
    fun confiscate(server: MinecraftServer, player: ServerPlayer, settings: DuelSettings): List<String> {
        if (settings.kit != null) return emptyList()
        val bans = forSettings(settings)
        if (bans.isEmpty) return emptyList()
        val shulkers = opensShulkers(settings)
        val inv = player.inventory
        val moved = ArrayList<ItemStack>()
        val replace = HashMap<Int, ItemStack>()
        for (i in 0 until inv.getContainerSize()) {
            val stack = inv.getItem(i)
            if (stack.isEmpty) continue
            val before = moved.size
            val kept = strip(stack, bans, shulkers, moved)
            if (moved.size != before) replace[i] = kept
        }
        val cursor = player.containerMenu.carried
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
        replace.forEach { (slot, stack) -> inv.setItem(slot, stack) }
        newCursor?.let { player.containerMenu.setCarried(it) }
        player.containerMenu.broadcastChanges()
        player.inventoryMenu.broadcastChanges()
        return moved.groupBy { it.hoverName.string }.map { (name, stacks) -> val n = stacks.sumOf { it.count }; if (n > 1) "$name ×$n" else name }
    }

    /** A death-protection item (totem) in either hand that's banned in [player]'s duel: it mustn't save them. */
    fun deathProtectorBanned(player: ServerPlayer, settings: DuelSettings): Boolean {
        val bans = forSettings(settings)
        if (bans.isEmpty) return false
        return listOf(player.mainHandItem, player.offhandItem).any {
            it.get(DataComponents.DEATH_PROTECTION) != null && bans.selfReason(it) != null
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
