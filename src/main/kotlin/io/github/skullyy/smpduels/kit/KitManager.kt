package io.github.skullyy.smpduels.kit

import com.google.gson.GsonBuilder
import eu.pb4.sgui.api.elements.GuiElementBuilder
import eu.pb4.sgui.api.gui.SimpleGui
import io.github.skullyy.smpduels.DuelManager
import io.github.skullyy.smpduels.DuelText
import io.github.skullyy.smpduels.Duels
import io.github.skullyy.smpduels.KitSettings
import io.github.skullyy.smpduels.LegacyData
import io.github.skullyy.smpduels.data.DuelSavedState
import io.github.skullyy.smpduels.model.DuelPhase
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.UUID
import net.minecraft.core.component.DataComponents
import net.minecraft.world.item.component.Consumable
import net.minecraft.world.food.FoodProperties
import net.minecraft.world.item.component.CustomData
import net.minecraft.world.item.component.ResolvableProfile
import net.minecraft.world.item.component.UseCooldown
import net.minecraft.world.item.enchantment.Enchantment
import net.minecraft.world.item.enchantment.Enchantments
import net.minecraft.world.effect.MobEffectInstance
import net.minecraft.world.item.Item
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.item.consume_effects.ApplyStatusEffectsConsumeEffect
import net.minecraft.world.item.ItemUseAnimation
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.NbtIo
import net.minecraft.nbt.ListTag
import net.minecraft.nbt.NbtOps
import net.minecraft.nbt.NbtAccounter
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.resources.ResourceKey
import net.minecraft.core.registries.Registries
import net.minecraft.world.inventory.MenuType
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerPlayer
import net.minecraft.sounds.SoundEvents
import net.minecraft.network.chat.Component
import net.minecraft.ChatFormatting
import net.minecraft.resources.Identifier
import net.minecraft.world.level.storage.LevelResource

/**
 * Preset kits: what's in them, players' layouts, handing them out and taking them back.
 *
 * **Inventory safety** (the biggest risk in the whole mod): before a kit match, everything the player has (41 slots,
 * crafting grid, cursor, XP, effects, health, hunger) is written **to disk** (`kitstash/<uuid>.nbt`), and only then is
 * the inventory cleared and the kit given. Afterwards the kit is cleared and the stash restored exactly; after a crash
 * or disconnect it's restored on the next login. Every kit item is tagged (`custom_data: smpduels_kit`), and tagged
 * items found on anyone not in a kit match are deleted (login and every 5 seconds), so kit items can never leave a match.
 */
object KitManager {
    const val KIT_TAG = "smpduels_kit"
    const val HEAD_TAG = "smpduels_golden_head"
    /** PlayerInventory: 0–35 main (0–8 hotbar), 36 feet, 37 legs, 38 chest, 39 head, 40 offhand. */
    const val SLOTS = 41

    private lateinit var server: MinecraftServer
    private val config get() = Duels.config
    private val GSON = GsonBuilder().setPrettyPrinting().create()

    private val contents = HashMap<String, List<ItemStack>>()
    private val layouts = HashMap<String, MutableMap<String, IntArray>>()

    private fun dir(): Path = server.getWorldPath(LevelResource.ROOT).resolve(Duels.MOD_ID).resolve("kits")
    private fun stashFile(uuid: UUID): Path = server.getWorldPath(LevelResource.ROOT).resolve(Duels.MOD_ID).resolve("kitstash").resolve("$uuid.nbt")
    private fun ops() = server.registryAccess().createSerializationContext(NbtOps.INSTANCE)

    fun init(server: MinecraftServer) {
        this.server = server
        contents.clear()
        layouts.clear()
        val file = dir().resolve("layouts.json")
        if (Files.exists(file)) {
            try {
                // Read by hand: Gson's reflection can't build Kotlin IntArray values inside a generic map type.
                val root = Files.newBufferedReader(file).use { com.google.gson.JsonParser.parseReader(it) }
                if (root.isJsonObject) for ((u, kits) in root.asJsonObject.entrySet()) {
                    if (!kits.isJsonObject) continue
                    val m = HashMap<String, IntArray>()
                    for ((kit, arr) in kits.asJsonObject.entrySet()) {
                        if (!arr.isJsonArray) continue
                        runCatching { arr.asJsonArray.map { it.asInt }.toIntArray() }.getOrNull()?.let { m[kit] = it }
                    }
                    if (m.isNotEmpty()) layouts[u] = m
                }
            } catch (e: Exception) {
                Duels.LOGGER.error("Could not read kit layouts {}", file, e)
            }
        }
    }

    // Kits

    fun ids(): List<String> = if (config.kitsEnabled) config.kits.keys.toList() else emptyList()
    fun settings(id: String?): KitSettings? = id?.let { config.kits[it] }
    fun name(id: String?): String = settings(id)?.name?.ifBlank { null } ?: id ?: "?"
    fun icon(id: String): Item = Identifier.tryParse(settings(id)?.icon ?: "")?.let { BuiltInRegistries.ITEM.getValue(it) }?.takeIf { it != Items.AIR } ?: Items.CHEST

    /** The kit's 41 slots (copies are made when giving). Loaded from disk, or the built-in default. */
    fun contents(id: String): List<ItemStack> = contents.getOrPut(id) { load(id) ?: defaultKit(id) }

    private fun load(id: String): List<ItemStack>? {
        val file = dir().resolve("$id.nbt")
        if (!Files.exists(file)) return null
        return try {
            val nbt = NbtIo.readCompressed(file, NbtAccounter.unlimitedHeap())
            val list = ItemStack.OPTIONAL_CODEC.listOf().parse(ops(), nbt.get("items")).getOrThrow()
            List(SLOTS) { list.getOrElse(it) { ItemStack.EMPTY } }
        } catch (e: Exception) {
            Duels.LOGGER.error("Could not read kit {} ({}); using the default", id, file, e)
            null
        }
    }

    private fun save(id: String, items: List<ItemStack>) {
        val file = dir().resolve("$id.nbt")
        Files.createDirectories(file.parent)
        val nbt = CompoundTag()
        nbt.put("items", ItemStack.OPTIONAL_CODEC.listOf().encodeStart(ops(), items).getOrThrow())
        val tmp = file.resolveSibling("$id.nbt.tmp")
        NbtIo.writeCompressed(nbt, tmp)
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        contents[id] = items
    }

    private fun ench(key: ResourceKey<Enchantment>) = server.registryAccess().lookupOrThrow(Registries.ENCHANTMENT).getOrThrow(key)
    private fun item(item: Item, count: Int = 1, vararg enchants: Pair<ResourceKey<Enchantment>, Int>): ItemStack =
        ItemStack(item, count).also { s -> enchants.forEach { (k, l) -> s.enchant(ench(k), l) } }

    /**
     * Starting points only (the exact loadouts of the servers you're copying aren't published): set the real ones with
     * /duel admin kit set <id> while holding the kit.
     */
    fun defaultKit(id: String): List<ItemStack> {
        val s = MutableList(SLOTS) { ItemStack.EMPTY }
        fun armor(helmet: Item, chest: Item, legs: Item, boots: Item, prot: Int) {
            val p = if (prot > 0) arrayOf(Enchantments.PROTECTION to prot) else emptyArray()
            s[39] = item(helmet, 1, *p); s[38] = item(chest, 1, *p); s[37] = item(legs, 1, *p); s[36] = item(boots, 1, *p)
        }
        when (id) {
            "sword" -> {
                armor(Items.DIAMOND_HELMET, Items.DIAMOND_CHESTPLATE, Items.DIAMOND_LEGGINGS, Items.DIAMOND_BOOTS, 1)
                s[0] = item(Items.DIAMOND_SWORD, 1, Enchantments.SHARPNESS to 1)
            }
            "axe" -> {
                armor(Items.DIAMOND_HELMET, Items.DIAMOND_CHESTPLATE, Items.DIAMOND_LEGGINGS, Items.DIAMOND_BOOTS, 1)
                s[0] = item(Items.DIAMOND_AXE); s[1] = item(Items.DIAMOND_SWORD); s[2] = item(Items.CROSSBOW); s[3] = item(Items.BOW)
                s[8] = item(Items.ARROW, 16); s[40] = item(Items.SHIELD)
            }
            "uhc" -> {
                armor(Items.DIAMOND_HELMET, Items.DIAMOND_CHESTPLATE, Items.IRON_LEGGINGS, Items.DIAMOND_BOOTS, 2)
                s[0] = item(Items.DIAMOND_SWORD, 1, Enchantments.SHARPNESS to 2)
                s[1] = item(Items.FISHING_ROD)
                s[2] = item(Items.BOW, 1, Enchantments.POWER to 2)
                s[3] = item(Items.GOLDEN_APPLE, 6)
                s[4] = goldenHead(3)
                s[5] = item(Items.WATER_BUCKET); s[6] = item(Items.LAVA_BUCKET)
                s[7] = item(Items.COBBLESTONE, 64); s[8] = item(Items.OAK_PLANKS, 64)
                s[9] = item(Items.ARROW, 32); s[10] = item(Items.COOKED_BEEF, 32)
                s[11] = item(Items.DIAMOND_AXE); s[12] = item(Items.DIAMOND_PICKAXE)
                s[13] = item(Items.WATER_BUCKET); s[14] = item(Items.LAVA_BUCKET)
            }
            else -> armor(Items.IRON_HELMET, Items.IRON_CHESTPLATE, Items.IRON_LEGGINGS, Items.IRON_BOOTS, 0).also { s[0] = item(Items.IRON_SWORD) }
        }
        return s
    }

    /**
     * A golden head: shows a player head (the [DuelConfig.goldenHeadSkin] player's skin) and is eaten like an apple,
     * with [DuelConfig.goldenHeadEffects]. Works on vanilla clients through item components; the base item can't be placed.
     */
    fun goldenHead(count: Int): ItemStack {
        val stack = ItemStack(Items.GOLD_NUGGET, count)
        stack.set(DataComponents.ITEM_MODEL, Identifier.withDefaultNamespace("player_head"))
        if (config.goldenHeadSkin.isNotBlank()) stack.set(DataComponents.PROFILE, ResolvableProfile.createUnresolved(config.goldenHeadSkin))
        stack.set(DataComponents.CUSTOM_NAME, Component.literal("Golden Head").withStyle(ChatFormatting.GOLD).withStyle { it.withItalic(false) })
        val effects = config.goldenHeadEffects.mapNotNull { line ->
            val parts = line.trim().split(Regex("\\s+"))
            val effect = Identifier.tryParse(parts.getOrNull(0) ?: "")?.let { BuiltInRegistries.MOB_EFFECT.get(it).orElse(null) } ?: return@mapNotNull null
            MobEffectInstance(effect, (parts.getOrNull(1)?.toIntOrNull() ?: 5) * 20, parts.getOrNull(2)?.toIntOrNull() ?: 0)
        }
        // No FOOD component: heads give no hunger and can be eaten on a full bar. 0 s = swallowed instantly on right-click.
        val eat = config.goldenHeadEatSeconds.coerceIn(0f, 10f)
        stack.set(DataComponents.CONSUMABLE, Consumable.builder().consumeSeconds(eat)
            .animation(if (eat > 0f) ItemUseAnimation.EAT else ItemUseAnimation.NONE)
            .onConsume(ApplyStatusEffectsConsumeEffect(effects, 1f)).build())
        if (config.goldenHeadCooldownSeconds > 0) stack.set(DataComponents.USE_COOLDOWN, UseCooldown(config.goldenHeadCooldownSeconds))
        stack.set(DataComponents.ENCHANTMENT_GLINT_OVERRIDE, true)
        stack.update(DataComponents.CUSTOM_DATA, CustomData.EMPTY) { c -> c.update { it.putBoolean(HEAD_TAG, true) } }
        return stack
    }

    /** A copy of a kit item; golden heads are rebuilt so they always follow the current config (effects, cooldown, skin). */
    private fun fresh(stack: ItemStack): ItemStack =
        if (hasTag(stack, HEAD_TAG, LegacyData.OLD_HEAD_TAG)) goldenHead(stack.count)
        else stack.copy()

    private fun tag(stack: ItemStack): ItemStack {
        if (stack.isEmpty) return stack
        stack.update(DataComponents.CUSTOM_DATA, CustomData.EMPTY) { c -> c.update { it.putBoolean(KIT_TAG, true) } }
        return stack
    }

    private fun untag(stack: ItemStack): ItemStack {
        val data = stack.get(DataComponents.CUSTOM_DATA) ?: return stack
        val nbt = data.copyTag()
        if (!nbt.contains(KIT_TAG) && !nbt.contains(LegacyData.OLD_KIT_TAG)) return stack
        nbt.remove(KIT_TAG)
        nbt.remove(LegacyData.OLD_KIT_TAG)
        if (nbt.isEmpty) stack.remove(DataComponents.CUSTOM_DATA) else stack.set(DataComponents.CUSTOM_DATA, CustomData.of(nbt))
        return stack
    }

    fun isKitItem(stack: ItemStack): Boolean = hasTag(stack, KIT_TAG, LegacyData.OLD_KIT_TAG)

    /** Items tagged before the rename carry the old key. */
    private fun hasTag(stack: ItemStack, tag: String, oldTag: String): Boolean {
        if (stack.isEmpty) return false
        val nbt = stack.get(DataComponents.CUSTOM_DATA)?.copyTag() ?: return false
        return nbt.contains(tag) || nbt.contains(oldTag)
    }

    // Layouts

    /** layout[inventorySlot] = which kit slot goes there (0–35). Armor and offhand never move. */
    fun layout(uuid: UUID, id: String): IntArray {
        val saved = layouts[uuid.toString()]?.get(id)
        if (saved != null && saved.size == 36 && saved.sorted() == (0 until 36).toList()) return saved.copyOf()
        return IntArray(36) { it }
    }

    private fun saveLayout(uuid: UUID, id: String, layout: IntArray?) {
        val m = layouts.getOrPut(uuid.toString()) { HashMap() }
        if (layout == null) m.remove(id) else m[id] = layout.copyOf()
        try {
            val file = dir().resolve("layouts.json")
            Files.createDirectories(file.parent)
            val tmp = file.resolveSibling("layouts.json.tmp")
            Files.newBufferedWriter(tmp).use { GSON.toJson(layouts, it) }
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (e: Exception) {
            Duels.LOGGER.error("Could not save kit layouts", e)
        }
    }

    /**
     * `/duel kit edit <kit>`: arrange the kit your way. Click an item, then click where it should go (they swap).
     * Nothing here is a real item, so nothing can be taken out.
     */
    fun openEditor(player: ServerPlayer, id: String, back: (() -> Unit)? = null) {
        if (id !in ids()) return player.sendSystemMessage(DuelText.error("Unknown kit. Kits: ${ids().joinToString()}"))
        val kit = contents(id)
        val arr = layout(player.uuid, id)
        var selected: Int? = null
        val gui = SimpleGui(MenuType.GENERIC_9x6, player, false)
        gui.title = Component.literal("Edit ${name(id)} layout")
        lateinit var render: () -> Unit
        fun guiToSlot(i: Int) = if (i < 27) i + 9 else i - 27
        render = {
            for (i in 0 until 54) gui.clearSlot(i)
            for (i in 0 until 36) {
                val slot = guiToSlot(i)
                val stack = kit[arr[slot]]
                val e = if (stack.isEmpty) GuiElementBuilder(Items.STAINED_GLASS_PANE.lightGray()).setName(Component.literal(if (slot < 9) "Hotbar ${slot + 1}" else "Empty").withStyle(ChatFormatting.DARK_GRAY))
                    else GuiElementBuilder.from(fresh(stack))
                if (selected == slot) e.glow().addLoreLine(Component.literal("Selected: click where it should go").withStyle(ChatFormatting.GREEN))
                e.setCallback { _, _, _, _ ->
                    val sel = selected
                    if (sel == null) { if (!stack.isEmpty) selected = slot }
                    else { val t = arr[sel]; arr[sel] = arr[slot]; arr[slot] = t; selected = null }
                    DuelText.sound(player, SoundEvents.UI_BUTTON_CLICK, 1.2f, 0.4f)
                    render()
                }
                gui.setSlot(i, e)
            }
            for (i in 36 until 54) gui.setSlot(i, GuiElementBuilder(Items.STAINED_GLASS_PANE.black()).hideTooltip())
            listOf(39 to "Helmet", 38 to "Chestplate", 37 to "Leggings", 36 to "Boots", 40 to "Offhand").forEachIndexed { i, (slot, label) ->
                val stack = kit[slot]
                gui.setSlot(37 + i, if (stack.isEmpty) GuiElementBuilder(Items.STAINED_GLASS_PANE.lightGray()).setName(Component.literal("No ${label.lowercase()}").withStyle(ChatFormatting.DARK_GRAY))
                    else GuiElementBuilder.from(fresh(stack)).addLoreLine(Component.literal("$label (fixed)").withStyle(ChatFormatting.DARK_GRAY)))
            }
            gui.setSlot(45, GuiElementBuilder(Items.CONCRETE.red()).setName(Component.literal("Cancel").withStyle(ChatFormatting.RED, ChatFormatting.BOLD))
                .setCallback { _, _, _, _ -> if (back != null) back() else gui.close() })
            gui.setSlot(48, GuiElementBuilder(Items.BARRIER).setName(Component.literal("Reset to default").withStyle(ChatFormatting.GRAY))
                .setCallback { _, _, _, _ -> for (i in 0 until 36) arr[i] = i; selected = null; render() })
            gui.setSlot(49, GuiElementBuilder(Items.BOOK).setName(Component.literal("How to edit").withStyle(ChatFormatting.WHITE, ChatFormatting.BOLD))
                .addLoreLine(Component.literal("Click an item, then click where it").withStyle(ChatFormatting.GRAY))
                .addLoreLine(Component.literal("should go: they swap. The bottom row").withStyle(ChatFormatting.GRAY))
                .addLoreLine(Component.literal("of the top part is your hotbar.").withStyle(ChatFormatting.GRAY)))
            gui.setSlot(53, GuiElementBuilder(Items.CONCRETE.lime()).setName(Component.literal("Save layout").withStyle(ChatFormatting.GREEN, ChatFormatting.BOLD))
                .setCallback { _, _, _, _ ->
                    saveLayout(player.uuid, id, arr)
                    player.sendSystemMessage(DuelText.info("Saved your ${name(id)} layout."))
                    if (back != null) back() else gui.close()
                })
        }
        render()
        gui.open()
    }

    /** Read-only view of a kit as laid out for [viewer]. */
    fun preview(viewer: ServerPlayer, id: String, back: (() -> Unit)? = null) {
        if (id !in ids()) return viewer.sendSystemMessage(DuelText.error("Unknown kit. Kits: ${ids().joinToString()}"))
        val kit = contents(id)
        val arr = layout(viewer.uuid, id)
        val s = settings(id)
        val gui = SimpleGui(MenuType.GENERIC_9x6, viewer, false)
        gui.title = Component.literal("${name(id)} kit")
        for (i in 0 until 36) {
            val slot = if (i < 27) i + 9 else i - 27
            val stack = kit[arr[slot]]
            if (!stack.isEmpty) gui.setSlot(i, GuiElementBuilder.from(fresh(stack)))
        }
        for (i in 36 until 54) gui.setSlot(i, GuiElementBuilder(Items.STAINED_GLASS_PANE.black()).hideTooltip())
        listOf(39, 38, 37, 36, 40).forEachIndexed { i, slot -> if (!kit[slot].isEmpty) gui.setSlot(37 + i, GuiElementBuilder.from(fresh(kit[slot]))) }
        gui.setSlot(49, GuiElementBuilder(Items.BOOK).setName(Component.literal("${name(id)} rules").withStyle(ChatFormatting.WHITE, ChatFormatting.BOLD))
            .addLoreLine(Component.literal(if (s?.hunger.equals("LOCKED", true)) "Hunger locked (food ${s?.food}, saturation ${s?.saturation})" else "Normal hunger").withStyle(ChatFormatting.GRAY))
            .addLoreLine(Component.literal(if (s?.naturalRegen == false) "No natural regeneration" else "Natural regeneration on").withStyle(ChatFormatting.GRAY))
            .addLoreLine(Component.literal(if (s?.allowBuilding == true) "Building allowed" else "No building").withStyle(ChatFormatting.GRAY)))
        if (back != null) gui.setSlot(45,
            GuiElementBuilder(Items.ARROW).setName(Component.literal("Back").withStyle(ChatFormatting.YELLOW)).setCallback { _, _, _, _ -> back() })
        gui.open()
    }

    // Admin

    /** `/duel admin kit set <id>`: the kit becomes exactly what the admin is carrying (inventory, armor, offhand). */
    fun adminSet(admin: ServerPlayer, id: String) {
        if (id !in config.kits.keys) return admin.sendSystemMessage(DuelText.error("Unknown kit. Add it to \"kits\" in smpduels.json first. Kits: ${config.kits.keys.joinToString()}"))
        val items = List(SLOTS) { untag(admin.inventory.getItem(it).copy()) }
        try {
            save(id, items)
        } catch (e: Exception) {
            Duels.LOGGER.error("Could not save kit {}", id, e)
            return admin.sendSystemMessage(DuelText.error("Couldn't save the kit (see the server log)."))
        }
        admin.sendSystemMessage(DuelText.info("The ${name(id)} kit is now what you're carrying (${items.count { !it.isEmpty }} stacks). Players' layouts still apply."))
    }

    fun adminReset(admin: ServerPlayer, id: String) {
        if (id !in config.kits.keys) return admin.sendSystemMessage(DuelText.error("Unknown kit."))
        Files.deleteIfExists(dir().resolve("$id.nbt"))
        contents.remove(id)
        admin.sendSystemMessage(DuelText.info("The ${name(id)} kit is back to the built-in default."))
    }

    /** `/duel admin kit goldenhead [n]`: golden heads for building kits (creative mode only, so it can't be used to make items in survival). */
    fun adminGoldenHead(admin: ServerPlayer, count: Int) {
        if (!admin.isCreative) return admin.sendSystemMessage(DuelText.error("Switch to creative mode to get golden heads for a kit."))
        admin.inventory.add(goldenHead(count.coerceIn(1, 64)))
        admin.sendSystemMessage(DuelText.info("Here are $count golden heads."))
    }

    // Stash and kit giving

    fun hasStash(uuid: UUID): Boolean = this::server.isInitialized && Files.exists(stashFile(uuid))

    private fun inKitDuel(uuid: UUID) = DuelManager.duelOf(uuid)?.settings?.kit != null

    /**
     * Saves everything [player] has to disk, then swaps their inventory for kit [id] in their layout. Returns false (and
     * changes nothing) if the stash couldn't be written.
     */
    fun equip(player: ServerPlayer, id: String): Boolean {
        player.closeContainer()
        val inv = player.inventory
        val extras = ArrayList<ItemStack>()
        val grid = player.inventoryMenu.craftSlots
        for (i in 0 until grid.getContainerSize()) grid.getItem(i).takeIf { !it.isEmpty }?.let { extras += it.copy() }
        player.inventoryMenu.carried.takeIf { !it.isEmpty }?.let { extras += it.copy() }

        val nbt = CompoundTag()
        try {
            nbt.put("items", ItemStack.OPTIONAL_CODEC.listOf().encodeStart(ops(), List(SLOTS) { inv.getItem(it).copy() }).getOrThrow())
            nbt.put("extras", ItemStack.OPTIONAL_CODEC.listOf().encodeStart(ops(), extras).getOrThrow())
            nbt.put("effects", MobEffectInstance.CODEC.listOf().encodeStart(ops(),
                player.activeEffects.map { MobEffectInstance(it) }).getOrThrow())
            nbt.putInt("xpLevel", player.experienceLevel)
            nbt.putFloat("xpProgress", player.experienceProgress)
            nbt.putInt("xpTotal", player.totalExperience)
            nbt.putFloat("health", player.health)
            nbt.putInt("food", player.foodData.foodLevel)
            nbt.putFloat("saturation", player.foodData.saturationLevel)
            nbt.putInt("fire", player.remainingFireTicks)
            nbt.putInt("air", player.airSupply)
            val file = stashFile(player.uuid)
            Files.createDirectories(file.parent)
            val tmp = file.resolveSibling(file.fileName.toString() + ".tmp")
            NbtIo.writeCompressed(nbt, tmp)
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (e: Exception) {
            Duels.LOGGER.error("Could not stash {}'s inventory for a kit duel", player.name.string, e)
            return false
        }

        // Saved: now swap.
        for (i in 0 until grid.getContainerSize()) grid.setItem(i, ItemStack.EMPTY)
        player.inventoryMenu.setCarried(ItemStack.EMPTY)
        inv.clearContent()
        give(player, id)
        return true
    }

    /**
     * Between rounds of a kit match: a fresh kit in their layout, full health and the kit's hunger. Their own items stay
     * in the stash. Everything they carry is thrown away, untagged things included: in a kit match it all came from the
     * kit (empty buckets and bottles, mined blocks, crafted items), so keeping any of it would turn rounds into free loot.
     */
    fun regive(player: ServerPlayer, id: String) {
        if (!Files.exists(stashFile(player.uuid))) return
        val inv = player.inventory
        val grid = player.inventoryMenu.craftSlots
        // Emptied before closing, or closing would drop the held stack on the ground.
        player.containerMenu.setCarried(ItemStack.EMPTY)
        player.closeContainer()
        for (i in 0 until grid.getContainerSize()) grid.setItem(i, ItemStack.EMPTY)
        player.inventoryMenu.setCarried(ItemStack.EMPTY)
        inv.clearContent()
        give(player, id)
        // A fresh round starts without last round's cooldowns (golden heads, pearls, wind charges...).
        val cooldowns = player.cooldowns
        for (i in 0 until inv.getContainerSize()) inv.getItem(i).takeIf { !it.isEmpty && cooldowns.isOnCooldown(it) }?.let { cooldowns.removeCooldown(cooldowns.getCooldownGroup(it)) }
    }

    private fun give(player: ServerPlayer, id: String) {
        val inv = player.inventory
        player.removeAllEffects()
        val kit = contents(id)
        val arr = layout(player.uuid, id)
        for (slot in 0 until 36) inv.setItem(slot, tag(fresh(kit[arr[slot]])))
        for (slot in 36 until SLOTS) inv.setItem(slot, tag(fresh(kit[slot])))
        player.health = player.maxHealth
        val s = settings(id)
        player.foodData.foodLevel = s?.food?.coerceIn(0, 20) ?: 20
        player.foodData.setSaturation(s?.saturation?.coerceIn(0f, 20f) ?: 5f)
        player.clearFire()
        player.airSupply = player.maxAirSupply
        player.containerMenu.broadcastChanges()
        player.inventoryMenu.broadcastChanges()
    }

    /** Clears the kit and puts back exactly what [player] had. Returns false if they had no stash (or it can't be read). */
    fun restore(player: ServerPlayer): Boolean {
        val file = stashFile(player.uuid)
        if (!Files.exists(file)) return false
        val nbt = try {
            NbtIo.readCompressed(file, NbtAccounter.unlimitedHeap())
        } catch (e: Exception) {
            Duels.LOGGER.error("Could not read {}'s kit stash {}; leaving it for an admin", player.name.string, file, e)
            return false
        }
        val items = ItemStack.OPTIONAL_CODEC.listOf().parse(ops(), nbt.get("items") ?: ListTag()).result().orElse(null)
        if (items == null) {
            Duels.LOGGER.error("{}'s kit stash {} has unreadable items; leaving it for an admin", player.name.string, file)
            return false
        }
        val extras = ItemStack.OPTIONAL_CODEC.listOf().parse(ops(), nbt.get("extras") ?: ListTag()).result().orElse(emptyList())
        val effects = MobEffectInstance.CODEC.listOf().parse(ops(), nbt.get("effects") ?: ListTag()).result().orElse(emptyList())

        player.closeContainer()
        val inv = player.inventory
        val grid = player.inventoryMenu.craftSlots
        for (i in 0 until grid.getContainerSize()) grid.setItem(i, ItemStack.EMPTY)
        player.inventoryMenu.setCarried(ItemStack.EMPTY)
        inv.clearContent()
        for (slot in 0 until minOf(SLOTS, items.size)) inv.setItem(slot, items[slot])
        val leftover = ArrayList<ItemStack>()
        for (stack in extras) {
            val copy = stack.copy()
            inv.add(copy)
            if (!copy.isEmpty) leftover += copy
        }
        if (leftover.isNotEmpty()) DuelSavedState.get(server).addSpoils(player.uuid, leftover)

        player.removeAllEffects()
        effects.forEach { player.addEffect(it) }
        player.setExperienceLevels(nbt.getIntOr("xpLevel", 0))
        player.experienceProgress = nbt.getFloatOr("xpProgress", 0f)
        player.totalExperience = nbt.getIntOr("xpTotal", 0)
        player.health = nbt.getFloatOr("health", player.maxHealth).coerceIn(1f, player.maxHealth)
        player.foodData.foodLevel = nbt.getIntOr("food", 20)
        player.foodData.setSaturation(nbt.getFloatOr("saturation", 5f))
        player.remainingFireTicks = nbt.getIntOr("fire", 0)
        player.airSupply = nbt.getIntOr("air", player.maxAirSupply)
        player.containerMenu.broadcastChanges()
        player.inventoryMenu.broadcastChanges()
        try { Files.deleteIfExists(file) } catch (e: Exception) { Duels.LOGGER.warn("Could not delete {}", file, e) }
        return true
    }

    /** Login: a kit match ended while they were away (disconnect or crash), so their real inventory comes back now. */
    fun onJoin(player: ServerPlayer) {
        if (inKitDuel(player.uuid)) return
        if (restore(player)) player.sendSystemMessage(DuelText.info("Your kit match ended while you were away. Your own items are back."))
        purge(player)
    }

    /** Deletes kit items from someone who isn't in a kit match (inventory, ender chest, cursor). */
    private fun purge(player: ServerPlayer) {
        var removed = 0
        val inv = player.inventory
        for (i in 0 until inv.getContainerSize()) if (isKitItem(inv.getItem(i))) { inv.setItem(i, ItemStack.EMPTY); removed++ }
        val ender = player.enderChestInventory
        for (i in 0 until ender.getContainerSize()) if (isKitItem(ender.getItem(i))) { ender.setItem(i, ItemStack.EMPTY); removed++ }
        if (isKitItem(player.containerMenu.carried)) { player.containerMenu.setCarried(ItemStack.EMPTY); removed++ }
        if (removed > 0) {
            Duels.LOGGER.info("Removed {} kit item stacks from {} (not in a kit match)", removed, player.name.string)
            player.containerMenu.broadcastChanges()
        }
    }

    /** From the food mixin: UHC (naturalRegen = false) players don't heal from food during their kit match. */
    fun noNaturalRegen(uuid: UUID): Boolean {
        if (!this::server.isInitialized) return false
        val duel = DuelManager.duelOf(uuid) ?: return false
        return settings(duel.settings.kit)?.naturalRegen == false
    }

    fun tick() {
        if (!this::server.isInitialized) return
        // Hunger rules for kit matches.
        for (duel in DuelManager.activeDuels()) {
            val s = settings(duel.settings.kit) ?: continue
            if (duel.phase == DuelPhase.ENDING || !s.hunger.equals("LOCKED", ignoreCase = true)) continue
            for (part in duel.participants) {
                val p = DuelManager.player(part.uuid) ?: continue
                p.foodData.foodLevel = s.food.coerceIn(0, 20)
                p.foodData.setSaturation(s.saturation.coerceIn(0f, 20f))
            }
        }
        // Kit items never leave a kit match.
        if (server.tickCount % 100 == 0) {
            for (p in server.playerList.players) {
                if (inKitDuel(p.uuid) || hasStash(p.uuid)) continue
                purge(p)
            }
        }
    }
}
