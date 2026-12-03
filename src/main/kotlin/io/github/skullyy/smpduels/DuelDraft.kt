package io.github.skullyy.smpduels

import eu.pb4.sgui.api.elements.GuiElementBuilder
import eu.pb4.sgui.api.gui.SimpleGui
import io.github.skullyy.smpduels.data.DuelSavedState
import io.github.skullyy.smpduels.model.Duel
import io.github.skullyy.smpduels.model.Participant
import java.util.UUID
import net.minecraft.component.DataComponentTypes
import net.minecraft.item.ItemStack
import net.minecraft.item.Items
import net.minecraft.screen.ScreenHandlerType
import net.minecraft.server.MinecraftServer
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.sound.SoundEvents
import net.minecraft.text.Text
import net.minecraft.util.Formatting

/**
 * POOL wagers (DuelConfig.teamWagerMode = POOL): after a team duel, the winning team drafts from everyone's wagers,
 * one item per turn (most kills first, then most damage), [DuelConfig.draftPickSeconds] per pick. If time runs out
 * the most valuable item left is picked for them; offline winners' picks go to their /duel spoils.
 *
 * The items stay in escrow (saved) until picked, so a crash mid-draft returns what's left to its original owners.
 */
object DuelDraft {
    private lateinit var server: MinecraftServer
    private val config get() = Duels.config
    private val now get() = server.ticks
    private fun state() = DuelSavedState.get(server)

    private class Draft(val pickers: List<UUID>, val names: Map<UUID, String>, val owners: List<UUID>) {
        var turn = 0
        var deadline = 0
        var gui: SimpleGui? = null
        val picker get() = pickers[turn % pickers.size]
    }

    /** Duel ended with a winner: drafted once everyone is back home (DuelManager.finish). */
    private val pending = HashMap<Duel, Draft>()
    private val active = ArrayList<Draft>()

    fun init(server: MinecraftServer) {
        this.server = server
        pending.clear()
        active.clear()
    }

    fun queue(duel: Duel, winnerTeam: Int) {
        val pickers = duel.team(winnerTeam).sortedWith(compareByDescending<Participant> { it.kills }
            .thenByDescending { it.damageDealt }).map { it.uuid }
        pending[duel] = Draft(pickers, duel.participants.associate { it.uuid to it.name }, duel.participants.map { it.uuid })
    }

    fun startIfPending(duel: Duel) {
        val d = pending.remove(duel) ?: return
        if (pool(d).isEmpty()) return
        active += d
        val order = d.pickers.joinToString(" → ") { d.names[it] ?: "?" }
        d.owners.forEach { player(it)?.sendMessage(DuelText.prefixed(Text.literal("Wager draft: $order take turns picking from the pool.").formatted(Formatting.GOLD))) }
        beginTurn(d)
    }

    private fun player(uuid: UUID) = server.playerManager.getPlayer(uuid)

    /** Everything still in the pool, as (owner, stack). The stacks are the escrow's own objects. */
    private fun pool(d: Draft): List<Pair<UUID, ItemStack>> =
        d.owners.flatMap { o -> (state().escrow[o] ?: emptyList()).filterNot { it.isEmpty }.map { o to it } }

    /** A rough "how good is this": rarity, then enchantments, then stack size. */
    private fun value(stack: ItemStack): Int {
        val rarity = stack.rarity.ordinal
        val enchants = stack.get(DataComponentTypes.ENCHANTMENTS)?.enchantmentEntries?.sumOf { it.intValue } ?: 0
        return rarity * 1000 + enchants * 50 + stack.count
    }

    private fun beginTurn(d: Draft) {
        if (pool(d).isEmpty()) return finish(d)
        d.deadline = now + config.draftPickSeconds.coerceAtLeast(5) * 20
        val p = player(d.picker)
        if (p == null) return autoPick(d)
        p.sendMessage(DuelText.prefixed(Text.literal("Your pick! ").formatted(Formatting.GREEN, Formatting.BOLD))
            .append(DuelText.button("Open the pool", Formatting.AQUA, "/duel draft", "Pick an item")))
        DuelText.sound(p, SoundEvents.BLOCK_NOTE_BLOCK_PLING, 1.6f)
        open(p)
    }

    private fun take(d: Draft, owner: UUID, stack: ItemStack) {
        val st = state()
        val list = st.escrow[owner] ?: return
        if (!list.remove(stack)) return
        if (list.isEmpty()) st.escrow.remove(owner)
        st.markDirty()
        val picker = d.picker
        DuelStakes.deliver(server, picker, listOf(stack), "from the wager draft")
        val msg = DuelText.info("${d.names[picker]} picked ${stack.count}× ${stack.name.string}.")
        d.owners.forEach { player(it)?.sendMessage(msg) }
        d.gui?.let { if (it.isOpen) it.close() }
        d.gui = null
        d.turn++
        beginTurn(d)
    }

    private fun autoPick(d: Draft) {
        val best = pool(d).maxByOrNull { value(it.second) } ?: return finish(d)
        take(d, best.first, best.second)
    }

    private fun finish(d: Draft) {
        active.remove(d)
        d.gui?.let { if (it.isOpen) it.close() }
        d.owners.forEach { player(it)?.sendMessage(DuelText.info("The wager draft is done.")) }
    }

    fun tick() {
        if (!this::server.isInitialized || active.isEmpty()) return
        for (d in active.toList()) {
            if (pool(d).isEmpty()) { finish(d); continue }
            if (now >= d.deadline) autoPick(d)
            else if ((d.deadline - now) % 100 == 0) {
                player(d.picker)?.sendMessage(Text.literal("⏳ Your draft pick: ${(d.deadline - now) / 20}s left (/duel draft)").formatted(Formatting.YELLOW), true)
            }
        }
    }

    /** `/duel draft`: the pool menu (only the current picker can take something). */
    fun open(viewer: ServerPlayerEntity) {
        val d = active.firstOrNull { viewer.uuid in it.owners } ?: return viewer.sendMessage(DuelText.error("You're not in a wager draft."))
        val gui = SimpleGui(ScreenHandlerType.GENERIC_9X6, viewer, false)
        val mine = d.picker == viewer.uuid
        gui.title = Text.literal(if (mine) "Your pick" else "Wager pool · ${d.names[d.picker]} is picking")
        val pool = pool(d)
        pool.take(45).forEachIndexed { i, (owner, stack) ->
            val e = GuiElementBuilder.from(stack.copy())
                .addLoreLine(Text.empty())
                .addLoreLine(Text.literal("Wagered by ${d.names[owner]}").formatted(Formatting.DARK_GRAY))
            if (mine) e.addLoreLine(Text.literal("Click to take").formatted(Formatting.GREEN))
                .setCallback { _, _, _ -> if (d.picker == viewer.uuid) take(d, owner, stack) }
            gui.setSlot(i, e)
        }
        for (i in 45 until 54) gui.setSlot(i, GuiElementBuilder(Items.BLACK_STAINED_GLASS_PANE).hideTooltip())
        gui.setSlot(49, GuiElementBuilder(Items.CLOCK)
            .setName(Text.literal("${(d.deadline - now).coerceAtLeast(0) / 20}s to pick").formatted(Formatting.GOLD, Formatting.BOLD))
            .addLoreLine(Text.literal("${pool.size} item${if (pool.size == 1) "" else "s"} left · order: ${d.pickers.joinToString(" → ") { d.names[it] ?: "?" }}").formatted(Formatting.GRAY))
            .addLoreLine(Text.literal("Out of time: the best item left is picked for you.").formatted(Formatting.DARK_GRAY)))
        if (mine) d.gui = gui
        gui.open()
    }
}
