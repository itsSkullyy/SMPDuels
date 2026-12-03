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
import net.minecraft.component.DataComponentTypes
import net.minecraft.component.type.ConsumableComponent
import net.minecraft.component.type.FoodComponent
import net.minecraft.component.type.NbtComponent
import net.minecraft.component.type.ProfileComponent
import net.minecraft.component.type.UseCooldownComponent
import net.minecraft.enchantment.Enchantment
import net.minecraft.enchantment.Enchantments
import net.minecraft.entity.effect.StatusEffectInstance
import net.minecraft.item.Item
import net.minecraft.item.ItemStack
import net.minecraft.item.Items
import net.minecraft.item.consume.ApplyEffectsConsumeEffect
import net.minecraft.item.consume.UseAction
import net.minecraft.nbt.NbtCompound
import net.minecraft.nbt.NbtIo
import net.minecraft.nbt.NbtList
import net.minecraft.nbt.NbtOps
import net.minecraft.nbt.NbtSizeTracker
import net.minecraft.registry.Registries
import net.minecraft.registry.RegistryKey
import net.minecraft.registry.RegistryKeys
import net.minecraft.screen.ScreenHandlerType
import net.minecraft.server.MinecraftServer
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.sound.SoundEvents
import net.minecraft.text.Text
import net.minecraft.util.Formatting
import net.minecraft.util.Identifier
import net.minecraft.util.WorldSavePath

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

    private fun dir(): Path = server.getSavePath(WorldSavePath.ROOT).resolve(Duels.MOD_ID).resolve("kits")
    private fun stashFile(uuid: UUID): Path = server.getSavePath(WorldSavePath.ROOT).resolve(Duels.MOD_ID).resolve("kitstash").resolve("$uuid.nbt")
    private fun ops() = server.registryManager.getOps(NbtOps.INSTANCE)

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
    fun icon(id: String): Item = Identifier.tryParse(settings(id)?.icon ?: "")?.let { Registries.ITEM.get(it) }?.takeIf { it != Items.AIR } ?: Items.CHEST

    /** The kit's 41 slots (copies are made when giving). Loaded from disk, or the built-in default. */
    fun contents(id: String): List<ItemStack> = contents.getOrPut(id) { load(id) ?: defaultKit(id) }

    private fun load(id: String): List<ItemStack>? {
        val file = dir().resolve("$id.nbt")
        if (!Files.exists(file)) return null
        return try {
            val nbt = NbtIo.readCompressed(file, NbtSizeTracker.ofUnlimitedBytes())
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
        val nbt = NbtCompound()
        nbt.put("items", ItemStack.OPTIONAL_CODEC.listOf().encodeStart(ops(), items).getOrThrow())
        val tmp = file.resolveSibling("$id.nbt.tmp")
        NbtIo.writeCompressed(nbt, tmp)
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        contents[id] = items
    }

    private fun ench(key: RegistryKey<Enchantment>) = server.registryManager.getOrThrow(RegistryKeys.ENCHANTMENT).getOrThrow(key)
    private fun item(item: Item, count: Int = 1, vararg enchants: Pair<RegistryKey<Enchantment>, Int>): ItemStack =
        ItemStack(item, count).also { s -> enchants.forEach { (k, l) -> s.addEnchantment(ench(k), l) } }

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
        stack.set(DataComponentTypes.ITEM_MODEL, Identifier.ofVanilla("player_head"))
        if (config.goldenHeadSkin.isNotBlank()) stack.set(DataComponentTypes.PROFILE, ProfileComponent.ofDynamic(config.goldenHeadSkin))
        stack.set(DataComponentTypes.CUSTOM_NAME, Text.literal("Golden Head").formatted(Formatting.GOLD).styled { it.withItalic(false) })
        val effects = config.goldenHeadEffects.mapNotNull { line ->
            val parts = line.trim().split(Regex("\\s+"))
            val effect = Identifier.tryParse(parts.getOrNull(0) ?: "")?.let { Registries.STATUS_EFFECT.getEntry(it).orElse(null) } ?: return@mapNotNull null
            StatusEffectInstance(effect, (parts.getOrNull(1)?.toIntOrNull() ?: 5) * 20, parts.getOrNull(2)?.toIntOrNull() ?: 0)
        }
        // No FOOD component: heads give no hunger and can be eaten on a full bar. 0 s = swallowed instantly on right-click.
        val eat = config.goldenHeadEatSeconds.coerceIn(0f, 10f)
        stack.set(DataComponentTypes.CONSUMABLE, ConsumableComponent.builder().consumeSeconds(eat)
            .useAction(if (eat > 0f) UseAction.EAT else UseAction.NONE)
            .consumeEffect(ApplyEffectsConsumeEffect(effects, 1f)).build())
        if (config.goldenHeadCooldownSeconds > 0) stack.set(DataComponentTypes.USE_COOLDOWN, UseCooldownComponent(config.goldenHeadCooldownSeconds))
        stack.set(DataComponentTypes.ENCHANTMENT_GLINT_OVERRIDE, true)
        stack.apply(DataComponentTypes.CUSTOM_DATA, NbtComponent.DEFAULT) { c -> c.apply { it.putBoolean(HEAD_TAG, true) } }
        return stack
    }

    /** A copy of a kit item; golden heads are rebuilt so they always follow the current config (effects, cooldown, skin). */
    private fun fresh(stack: ItemStack): ItemStack =
        if (hasTag(stack, HEAD_TAG, LegacyData.OLD_HEAD_TAG)) goldenHead(stack.count)
        else stack.copy()

    private fun tag(stack: ItemStack): ItemStack {
        if (stack.isEmpty) return stack
        stack.apply(DataComponentTypes.CUSTOM_DATA, NbtComponent.DEFAULT) { c -> c.apply { it.putBoolean(KIT_TAG, true) } }
        return stack
    }

    private fun untag(stack: ItemStack): ItemStack {
        val data = stack.get(DataComponentTypes.CUSTOM_DATA) ?: return stack
        val nbt = data.copyNbt()
        if (!nbt.contains(KIT_TAG) && !nbt.contains(LegacyData.OLD_KIT_TAG)) return stack
        nbt.remove(KIT_TAG)
        nbt.remove(LegacyData.OLD_KIT_TAG)
        if (nbt.isEmpty) stack.remove(DataComponentTypes.CUSTOM_DATA) else stack.set(DataComponentTypes.CUSTOM_DATA, NbtComponent.of(nbt))
        return stack
    }

    fun isKitItem(stack: ItemStack): Boolean = hasTag(stack, KIT_TAG, LegacyData.OLD_KIT_TAG)

    /** Items tagged before the rename carry the old key. */
    private fun hasTag(stack: ItemStack, tag: String, oldTag: String): Boolean {
        if (stack.isEmpty) return false
        val nbt = stack.get(DataComponentTypes.CUSTOM_DATA)?.copyNbt() ?: return false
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
    fun openEditor(player: ServerPlayerEntity, id: String, back: (() -> Unit)? = null) {
        if (id !in ids()) return player.sendMessage(DuelText.error("Unknown kit. Kits: ${ids().joinToString()}"))
        val kit = contents(id)
        val arr = layout(player.uuid, id)
        var selected: Int? = null
        val gui = SimpleGui(ScreenHandlerType.GENERIC_9X6, player, false)
        gui.title = Text.literal("Edit ${name(id)} layout")
        lateinit var render: () -> Unit
        fun guiToSlot(i: Int) = if (i < 27) i + 9 else i - 27
        render = {
            for (i in 0 until 54) gui.clearSlot(i)
            for (i in 0 until 36) {
                val slot = guiToSlot(i)
                val stack = kit[arr[slot]]
                val e = if (stack.isEmpty) GuiElementBuilder(Items.LIGHT_GRAY_STAINED_GLASS_PANE).setName(Text.literal(if (slot < 9) "Hotbar ${slot + 1}" else "Empty").formatted(Formatting.DARK_GRAY))
                    else GuiElementBuilder.from(fresh(stack))
                if (selected == slot) e.glow().addLoreLine(Text.literal("Selected: click where it should go").formatted(Formatting.GREEN))
                e.setCallback { _, _, _ ->
                    val sel = selected
                    if (sel == null) { if (!stack.isEmpty) selected = slot }
                    else { val t = arr[sel]; arr[sel] = arr[slot]; arr[slot] = t; selected = null }
                    DuelText.sound(player, SoundEvents.UI_BUTTON_CLICK, 1.2f, 0.4f)
                    render()
                }
                gui.setSlot(i, e)
            }
            for (i in 36 until 54) gui.setSlot(i, GuiElementBuilder(Items.BLACK_STAINED_GLASS_PANE).hideTooltip())
            listOf(39 to "Helmet", 38 to "Chestplate", 37 to "Leggings", 36 to "Boots", 40 to "Offhand").forEachIndexed { i, (slot, label) ->
                val stack = kit[slot]
                gui.setSlot(37 + i, if (stack.isEmpty) GuiElementBuilder(Items.LIGHT_GRAY_STAINED_GLASS_PANE).setName(Text.literal("No ${label.lowercase()}").formatted(Formatting.DARK_GRAY))
                    else GuiElementBuilder.from(fresh(stack)).addLoreLine(Text.literal("$label (fixed)").formatted(Formatting.DARK_GRAY)))
            }
            gui.setSlot(45, GuiElementBuilder(Items.RED_CONCRETE).setName(Text.literal("Cancel").formatted(Formatting.RED, Formatting.BOLD))
                .setCallback { _, _, _ -> if (back != null) back() else gui.close() })
            gui.setSlot(48, GuiElementBuilder(Items.BARRIER).setName(Text.literal("Reset to default").formatted(Formatting.GRAY))
                .setCallback { _, _, _ -> for (i in 0 until 36) arr[i] = i; selected = null; render() })
            gui.setSlot(49, GuiElementBuilder(Items.BOOK).setName(Text.literal("How to edit").formatted(Formatting.WHITE, Formatting.BOLD))
                .addLoreLine(Text.literal("Click an item, then click where it").formatted(Formatting.GRAY))
                .addLoreLine(Text.literal("should go: they swap. The bottom row").formatted(Formatting.GRAY))
                .addLoreLine(Text.literal("of the top part is your hotbar.").formatted(Formatting.GRAY)))
            gui.setSlot(53, GuiElementBuilder(Items.LIME_CONCRETE).setName(Text.literal("Save layout").formatted(Formatting.GREEN, Formatting.BOLD))
                .setCallback { _, _, _ ->
                    saveLayout(player.uuid, id, arr)
                    player.sendMessage(DuelText.info("Saved your ${name(id)} layout."))
                    if (back != null) back() else gui.close()
                })
        }
        render()
        gui.open()
    }

    /** Read-only view of a kit as laid out for [viewer]. */
    fun preview(viewer: ServerPlayerEntity, id: String, back: (() -> Unit)? = null) {
        if (id !in ids()) return viewer.sendMessage(DuelText.error("Unknown kit. Kits: ${ids().joinToString()}"))
        val kit = contents(id)
        val arr = layout(viewer.uuid, id)
        val s = settings(id)
        val gui = SimpleGui(ScreenHandlerType.GENERIC_9X6, viewer, false)
        gui.title = Text.literal("${name(id)} kit")
        for (i in 0 until 36) {
            val slot = if (i < 27) i + 9 else i - 27
            val stack = kit[arr[slot]]
            if (!stack.isEmpty) gui.setSlot(i, GuiElementBuilder.from(fresh(stack)))
        }
        for (i in 36 until 54) gui.setSlot(i, GuiElementBuilder(Items.BLACK_STAINED_GLASS_PANE).hideTooltip())
        listOf(39, 38, 37, 36, 40).forEachIndexed { i, slot -> if (!kit[slot].isEmpty) gui.setSlot(37 + i, GuiElementBuilder.from(fresh(kit[slot]))) }
        gui.setSlot(49, GuiElementBuilder(Items.BOOK).setName(Text.literal("${name(id)} rules").formatted(Formatting.WHITE, Formatting.BOLD))
            .addLoreLine(Text.literal(if (s?.hunger.equals("LOCKED", true)) "Hunger locked (food ${s?.food}, saturation ${s?.saturation})" else "Normal hunger").formatted(Formatting.GRAY))
            .addLoreLine(Text.literal(if (s?.naturalRegen == false) "No natural regeneration" else "Natural regeneration on").formatted(Formatting.GRAY))
            .addLoreLine(Text.literal(if (s?.allowBuilding == true) "Building allowed" else "No building").formatted(Formatting.GRAY)))
        if (back != null) gui.setSlot(45,
            GuiElementBuilder(Items.ARROW).setName(Text.literal("Back").formatted(Formatting.YELLOW)).setCallback { _, _, _ -> back() })
        gui.open()
    }

    // Admin

    /** `/duel admin kit set <id>`: the kit becomes exactly what the admin is carrying (inventory, armor, offhand). */
    fun adminSet(admin: ServerPlayerEntity, id: String) {
        if (id !in config.kits.keys) return admin.sendMessage(DuelText.error("Unknown kit. Add it to \"kits\" in smpduels.json first. Kits: ${config.kits.keys.joinToString()}"))
        val items = List(SLOTS) { untag(admin.inventory.getStack(it).copy()) }
        try {
            save(id, items)
        } catch (e: Exception) {
            Duels.LOGGER.error("Could not save kit {}", id, e)
            return admin.sendMessage(DuelText.error("Couldn't save the kit (see the server log)."))
        }
        admin.sendMessage(DuelText.info("The ${name(id)} kit is now what you're carrying (${items.count { !it.isEmpty }} stacks). Players' layouts still apply."))
    }

    fun adminReset(admin: ServerPlayerEntity, id: String) {
        if (id !in config.kits.keys) return admin.sendMessage(DuelText.error("Unknown kit."))
        Files.deleteIfExists(dir().resolve("$id.nbt"))
        contents.remove(id)
        admin.sendMessage(DuelText.info("The ${name(id)} kit is back to the built-in default."))
    }

    /** `/duel admin kit goldenhead [n]`: golden heads for building kits (creative mode only, so it can't be used to make items in survival). */
    fun adminGoldenHead(admin: ServerPlayerEntity, count: Int) {
        if (!admin.isCreative) return admin.sendMessage(DuelText.error("Switch to creative mode to get golden heads for a kit."))
        admin.inventory.insertStack(goldenHead(count.coerceIn(1, 64)))
        admin.sendMessage(DuelText.info("Here are $count golden heads."))
    }

    // Stash and kit giving

    fun hasStash(uuid: UUID): Boolean = this::server.isInitialized && Files.exists(stashFile(uuid))

    private fun inKitDuel(uuid: UUID) = DuelManager.duelOf(uuid)?.settings?.kit != null

    /**
     * Saves everything [player] has to disk, then swaps their inventory for kit [id] in their layout. Returns false (and
     * changes nothing) if the stash couldn't be written.
     */
    fun equip(player: ServerPlayerEntity, id: String): Boolean {
        player.closeHandledScreen()
        val inv = player.inventory
        val extras = ArrayList<ItemStack>()
        val grid = player.playerScreenHandler.craftingInput
        for (i in 0 until grid.size()) grid.getStack(i).takeIf { !it.isEmpty }?.let { extras += it.copy() }
        player.playerScreenHandler.cursorStack.takeIf { !it.isEmpty }?.let { extras += it.copy() }

        val nbt = NbtCompound()
        try {
            nbt.put("items", ItemStack.OPTIONAL_CODEC.listOf().encodeStart(ops(), List(SLOTS) { inv.getStack(it).copy() }).getOrThrow())
            nbt.put("extras", ItemStack.OPTIONAL_CODEC.listOf().encodeStart(ops(), extras).getOrThrow())
            nbt.put("effects", StatusEffectInstance.CODEC.listOf().encodeStart(ops(),
                player.statusEffects.map { StatusEffectInstance(it) }).getOrThrow())
            nbt.putInt("xpLevel", player.experienceLevel)
            nbt.putFloat("xpProgress", player.experienceProgress)
            nbt.putInt("xpTotal", player.totalExperience)
            nbt.putFloat("health", player.health)
            nbt.putInt("food", player.hungerManager.foodLevel)
            nbt.putFloat("saturation", player.hungerManager.saturationLevel)
            nbt.putInt("fire", player.fireTicks)
            nbt.putInt("air", player.air)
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
        for (i in 0 until grid.size()) grid.setStack(i, ItemStack.EMPTY)
        player.playerScreenHandler.cursorStack = ItemStack.EMPTY
        inv.clear()
        give(player, id)
        return true
    }

    /**
     * Between rounds of a kit match: a fresh kit in their layout, full health and the kit's hunger. Their own items stay
     * in the stash. Everything they carry is thrown away, untagged things included: in a kit match it all came from the
     * kit (empty buckets and bottles, mined blocks, crafted items), so keeping any of it would turn rounds into free loot.
     */
    fun regive(player: ServerPlayerEntity, id: String) {
        if (!Files.exists(stashFile(player.uuid))) return
        val inv = player.inventory
        val grid = player.playerScreenHandler.craftingInput
        // Emptied before closing, or closing would drop the held stack on the ground.
        player.currentScreenHandler.cursorStack = ItemStack.EMPTY
        player.closeHandledScreen()
        for (i in 0 until grid.size()) grid.setStack(i, ItemStack.EMPTY)
        player.playerScreenHandler.cursorStack = ItemStack.EMPTY
        inv.clear()
        give(player, id)
        // A fresh round starts without last round's cooldowns (golden heads, pearls, wind charges...).
        val cooldowns = player.itemCooldownManager
        for (i in 0 until inv.size()) inv.getStack(i).takeIf { !it.isEmpty && cooldowns.isCoolingDown(it) }?.let { cooldowns.remove(cooldowns.getGroup(it)) }
    }

    private fun give(player: ServerPlayerEntity, id: String) {
        val inv = player.inventory
        player.clearStatusEffects()
        val kit = contents(id)
        val arr = layout(player.uuid, id)
        for (slot in 0 until 36) inv.setStack(slot, tag(fresh(kit[arr[slot]])))
        for (slot in 36 until SLOTS) inv.setStack(slot, tag(fresh(kit[slot])))
        player.health = player.maxHealth
        val s = settings(id)
        player.hungerManager.foodLevel = s?.food?.coerceIn(0, 20) ?: 20
        player.hungerManager.saturationLevel = s?.saturation?.coerceIn(0f, 20f) ?: 5f
        player.extinguish()
        player.air = player.maxAir
        player.currentScreenHandler.sendContentUpdates()
        player.playerScreenHandler.sendContentUpdates()
    }

    /** Clears the kit and puts back exactly what [player] had. Returns false if they had no stash (or it can't be read). */
    fun restore(player: ServerPlayerEntity): Boolean {
        val file = stashFile(player.uuid)
        if (!Files.exists(file)) return false
        val nbt = try {
            NbtIo.readCompressed(file, NbtSizeTracker.ofUnlimitedBytes())
        } catch (e: Exception) {
            Duels.LOGGER.error("Could not read {}'s kit stash {}; leaving it for an admin", player.name.string, file, e)
            return false
        }
        val items = ItemStack.OPTIONAL_CODEC.listOf().parse(ops(), nbt.get("items") ?: NbtList()).result().orElse(null)
        if (items == null) {
            Duels.LOGGER.error("{}'s kit stash {} has unreadable items; leaving it for an admin", player.name.string, file)
            return false
        }
        val extras = ItemStack.OPTIONAL_CODEC.listOf().parse(ops(), nbt.get("extras") ?: NbtList()).result().orElse(emptyList())
        val effects = StatusEffectInstance.CODEC.listOf().parse(ops(), nbt.get("effects") ?: NbtList()).result().orElse(emptyList())

        player.closeHandledScreen()
        val inv = player.inventory
        val grid = player.playerScreenHandler.craftingInput
        for (i in 0 until grid.size()) grid.setStack(i, ItemStack.EMPTY)
        player.playerScreenHandler.cursorStack = ItemStack.EMPTY
        inv.clear()
        for (slot in 0 until minOf(SLOTS, items.size)) inv.setStack(slot, items[slot])
        val leftover = ArrayList<ItemStack>()
        for (stack in extras) {
            val copy = stack.copy()
            inv.insertStack(copy)
            if (!copy.isEmpty) leftover += copy
        }
        if (leftover.isNotEmpty()) DuelSavedState.get(server).addSpoils(player.uuid, leftover)

        player.clearStatusEffects()
        effects.forEach { player.addStatusEffect(it) }
        player.setExperienceLevel(nbt.getInt("xpLevel", 0))
        player.experienceProgress = nbt.getFloat("xpProgress", 0f)
        player.totalExperience = nbt.getInt("xpTotal", 0)
        player.health = nbt.getFloat("health", player.maxHealth).coerceIn(1f, player.maxHealth)
        player.hungerManager.foodLevel = nbt.getInt("food", 20)
        player.hungerManager.saturationLevel = nbt.getFloat("saturation", 5f)
        player.fireTicks = nbt.getInt("fire", 0)
        player.air = nbt.getInt("air", player.maxAir)
        player.currentScreenHandler.sendContentUpdates()
        player.playerScreenHandler.sendContentUpdates()
        try { Files.deleteIfExists(file) } catch (e: Exception) { Duels.LOGGER.warn("Could not delete {}", file, e) }
        return true
    }

    /** Login: a kit match ended while they were away (disconnect or crash), so their real inventory comes back now. */
    fun onJoin(player: ServerPlayerEntity) {
        if (inKitDuel(player.uuid)) return
        if (restore(player)) player.sendMessage(DuelText.info("Your kit match ended while you were away. Your own items are back."))
        purge(player)
    }

    /** Deletes kit items from someone who isn't in a kit match (inventory, ender chest, cursor). */
    private fun purge(player: ServerPlayerEntity) {
        var removed = 0
        val inv = player.inventory
        for (i in 0 until inv.size()) if (isKitItem(inv.getStack(i))) { inv.setStack(i, ItemStack.EMPTY); removed++ }
        val ender = player.enderChestInventory
        for (i in 0 until ender.size()) if (isKitItem(ender.getStack(i))) { ender.setStack(i, ItemStack.EMPTY); removed++ }
        if (isKitItem(player.currentScreenHandler.cursorStack)) { player.currentScreenHandler.cursorStack = ItemStack.EMPTY; removed++ }
        if (removed > 0) {
            Duels.LOGGER.info("Removed {} kit item stacks from {} (not in a kit match)", removed, player.name.string)
            player.currentScreenHandler.sendContentUpdates()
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
                p.hungerManager.foodLevel = s.food.coerceIn(0, 20)
                p.hungerManager.saturationLevel = s.saturation.coerceIn(0f, 20f)
            }
        }
        // Kit items never leave a kit match.
        if (server.ticks % 100 == 0) {
            for (p in server.playerManager.playerList) {
                if (inKitDuel(p.uuid) || hasStash(p.uuid)) continue
                purge(p)
            }
        }
    }
}
