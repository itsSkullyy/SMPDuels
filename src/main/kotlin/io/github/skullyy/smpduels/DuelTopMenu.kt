package io.github.skullyy.smpduels

import eu.pb4.sgui.api.elements.GuiElementBuilder
import eu.pb4.sgui.api.gui.SimpleGui
import io.github.skullyy.smpduels.DuelStats.BoardKind
import kotlin.math.roundToInt
import net.minecraft.world.item.Items
import net.minecraft.world.inventory.MenuType
import net.minecraft.server.level.ServerPlayer
import net.minecraft.sounds.SoundEvents
import net.minecraft.network.chat.Component
import net.minecraft.ChatFormatting

/**
 * `/duel top`: the leaderboard as a chest menu.
 *
 *   row 0     tabs: Overall · Open · Sword · Axe · UHC · Wins · Streak
 *   rows 1–4  36 player heads per page, in rank order (skins load on the player's side from their UUID)
 *   row 5     ◀ previous · info · you (jumps to your page) · close · next ▶
 *
 * Clicking a head shows that player's full stats card in chat.
 */
object DuelTopMenu {
    private const val PER_PAGE = 36
    private const val FIRST = 9

    fun open(viewer: ServerPlayer, initial: BoardKind) {
        val server = viewer.level().server ?: return
        val gui = SimpleGui(MenuType.GENERIC_9x6, viewer, false)
        var kind = initial
        var page = 0
        var entries = DuelStats.board(server, kind)

        lateinit var render: () -> Unit
        fun click() = DuelText.sound(viewer, SoundEvents.UI_BUTTON_CLICK, 1.2f, 0.4f)

        render = {
            gui.title = Component.literal("Duel leaderboard · ${kind.label}")
            for (i in 0 until gui.size) gui.setSlot(i, GuiElementBuilder(Items.STAINED_GLASS_PANE.gray()).hideTooltip())
            for (i in 45 until 54) gui.setSlot(i, GuiElementBuilder(Items.STAINED_GLASS_PANE.black()).hideTooltip())

            // Tabs
            BoardKind.entries.forEachIndexed { i, k ->
                val selected = k == kind
                val tab = GuiElementBuilder(k.icon)
                    .setName(Component.literal((if (selected) "▶ " else "") + k.label).withStyle(if (selected) ChatFormatting.YELLOW else ChatFormatting.GRAY,
                        ChatFormatting.BOLD))
                    .addLoreLine(Component.literal(when {
                        k.ladder != null -> "Ranked by tier, then hidden rating."
                        k == BoardKind.WINS -> "Most duels won."
                        else -> "Longest win streak ever."
                    }).withStyle(ChatFormatting.DARK_GRAY))
                    .hideDefaultTooltip()
                if (selected) tab.glow() else tab.setCallback { _, _, _, _ ->
                    kind = k; page = 0; entries = DuelStats.board(server, kind); click(); render()
                }
                gui.setSlot(i, tab)
            }

            // Player heads
            val pages = ((entries.size + PER_PAGE - 1) / PER_PAGE).coerceAtLeast(1)
            page = page.coerceIn(0, pages - 1)
            if (entries.isEmpty()) {
                gui.setSlot(FIRST + 22, GuiElementBuilder(Items.PAPER)
                    .setName(Component.literal(if (kind.ladder != null) "Nobody is ranked here yet" else "Nobody has finished a duel yet").withStyle(ChatFormatting.GRAY))
                    .addLoreLine(Component.literal(if (kind.ladder != null) "Tiers appear after ${Duels.config.placementMatches} rated duels." else "Challenge someone with /duel <player>.")
                        .withStyle(ChatFormatting.DARK_GRAY)))
            }
            entries.drop(page * PER_PAGE).take(PER_PAGE).forEachIndexed { i, e ->
                val rank = page * PER_PAGE + i + 1
                gui.setSlot(FIRST + i, headFor(e, rank, e.uuid == viewer.uuid).setCallback { _, _, _, _ ->
                    gui.close()
                    DuelStats.showStats(viewer, e.stats.name)
                })
            }

            // Bottom row
            if (page > 0) gui.setSlot(45, GuiElementBuilder(Items.ARROW).setName(Component.literal("◀ Previous page").withStyle(ChatFormatting.WHITE))
                .setCallback { _, _, _, _ -> page--; click(); render() })
            if (page < pages - 1) gui.setSlot(53, GuiElementBuilder(Items.ARROW).setName(Component.literal("Next page ▶").withStyle(ChatFormatting.WHITE))
                .setCallback { _, _, _, _ -> page++; click(); render() })
            gui.setSlot(47, GuiElementBuilder(Items.BOOK)
                .setName(Component.literal("${kind.label} · page ${page + 1}/$pages").withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD))
                .addLoreLine(Component.literal("${entries.size} player${if (entries.size == 1) "" else "s"} listed").withStyle(ChatFormatting.GRAY))
                .addLoreLine(Component.literal("Click a head for that player's stats.").withStyle(ChatFormatting.DARK_GRAY)))

            val mine = entries.indexOfFirst { it.uuid == viewer.uuid }
            val you = GuiElementBuilder(Items.PLAYER_HEAD).setProfile(viewer.uuid)
                .setName(Component.literal("You").withStyle(ChatFormatting.GREEN, ChatFormatting.BOLD))
            if (mine >= 0) {
                val e = entries[mine]
                you.addLoreLine(Component.literal("#${mine + 1} · ").withStyle(ChatFormatting.GRAY).append(e.value))
                    .addLoreLine(Component.literal("Click to jump to your page").withStyle(ChatFormatting.DARK_GRAY))
                    .setCallback { _, _, _, _ -> page = mine / PER_PAGE; click(); render() }
            } else {
                you.addLoreLine(Component.literal(DuelStats.notOnBoard(server, kind, viewer.uuid)).withStyle(ChatFormatting.GRAY))
            }
            gui.setSlot(49, you)
            gui.setSlot(51, GuiElementBuilder(Items.BARRIER).setName(Component.literal("Close").withStyle(ChatFormatting.RED))
                .setCallback { _, _, _, _ -> gui.close() })
        }
        render()
        gui.open()
    }

    private fun headFor(e: DuelStats.BoardEntry, rank: Int, you: Boolean): GuiElementBuilder {
        val s = e.stats
        val color = when (rank) { 1 -> ChatFormatting.GOLD; 2 -> ChatFormatting.WHITE; 3 -> ChatFormatting.RED; else -> if (you) ChatFormatting.GREEN else ChatFormatting.YELLOW }
        val winRate = if (s.duels > 0) (s.wins * 100.0 / s.duels).roundToInt() else 0
        val head = GuiElementBuilder(Items.PLAYER_HEAD).setProfile(e.uuid)
            .setName(Component.literal("#$rank ${s.name}" + if (you) " (you)" else "").withStyle(color, ChatFormatting.BOLD))
            .addLoreLine(Component.empty().append(e.value))
        if (e.tier != null && e.progress != null) {
            head.addLoreLine(Component.literal("${e.progress}% to ${Tier.entries[e.tier.ordinal + 1].name}").withStyle(ChatFormatting.GRAY))
        }
        head.addLoreLine(Component.empty())
            .addLoreLine(Component.literal("${s.wins}W · ${s.losses}L · ${s.draws}D ($winRate%)").withStyle(ChatFormatting.GRAY))
            .addLoreLine(Component.literal("Streak ${s.streak} · best ${s.bestStreak}").withStyle(ChatFormatting.GRAY))
            .addLoreLine(Component.empty())
            .addLoreLine(Component.literal("Click for full stats").withStyle(ChatFormatting.DARK_GRAY))
        if (rank <= 3) head.glow()
        return head
    }
}
