package io.github.skullyy.smpduels

import eu.pb4.sgui.api.elements.GuiElementBuilder
import eu.pb4.sgui.api.gui.SimpleGui
import io.github.skullyy.smpduels.DuelStats.BoardKind
import kotlin.math.roundToInt
import net.minecraft.item.Items
import net.minecraft.screen.ScreenHandlerType
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.sound.SoundEvents
import net.minecraft.text.Text
import net.minecraft.util.Formatting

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

    fun open(viewer: ServerPlayerEntity, initial: BoardKind) {
        val server = viewer.entityWorld.server ?: return
        val gui = SimpleGui(ScreenHandlerType.GENERIC_9X6, viewer, false)
        var kind = initial
        var page = 0
        var entries = DuelStats.board(server, kind)

        lateinit var render: () -> Unit
        fun click() = DuelText.sound(viewer, SoundEvents.UI_BUTTON_CLICK, 1.2f, 0.4f)

        render = {
            gui.title = Text.literal("Duel leaderboard · ${kind.label}")
            for (i in 0 until gui.size) gui.setSlot(i, GuiElementBuilder(Items.GRAY_STAINED_GLASS_PANE).hideTooltip())
            for (i in 45 until 54) gui.setSlot(i, GuiElementBuilder(Items.BLACK_STAINED_GLASS_PANE).hideTooltip())

            // Tabs
            BoardKind.entries.forEachIndexed { i, k ->
                val selected = k == kind
                val tab = GuiElementBuilder(k.icon)
                    .setName(Text.literal((if (selected) "▶ " else "") + k.label).formatted(if (selected) Formatting.YELLOW else Formatting.GRAY,
                        Formatting.BOLD))
                    .addLoreLine(Text.literal(when {
                        k.ladder != null -> "Ranked by tier, then hidden rating."
                        k == BoardKind.WINS -> "Most duels won."
                        else -> "Longest win streak ever."
                    }).formatted(Formatting.DARK_GRAY))
                    .hideDefaultTooltip()
                if (selected) tab.glow() else tab.setCallback { _, _, _ ->
                    kind = k; page = 0; entries = DuelStats.board(server, kind); click(); render()
                }
                gui.setSlot(i, tab)
            }

            // Player heads
            val pages = ((entries.size + PER_PAGE - 1) / PER_PAGE).coerceAtLeast(1)
            page = page.coerceIn(0, pages - 1)
            if (entries.isEmpty()) {
                gui.setSlot(FIRST + 22, GuiElementBuilder(Items.PAPER)
                    .setName(Text.literal(if (kind.ladder != null) "Nobody is ranked here yet" else "Nobody has finished a duel yet").formatted(Formatting.GRAY))
                    .addLoreLine(Text.literal(if (kind.ladder != null) "Tiers appear after ${Duels.config.placementMatches} rated duels." else "Challenge someone with /duel <player>.")
                        .formatted(Formatting.DARK_GRAY)))
            }
            entries.drop(page * PER_PAGE).take(PER_PAGE).forEachIndexed { i, e ->
                val rank = page * PER_PAGE + i + 1
                gui.setSlot(FIRST + i, headFor(e, rank, e.uuid == viewer.uuid).setCallback { _, _, _ ->
                    gui.close()
                    DuelStats.showStats(viewer, e.stats.name)
                })
            }

            // Bottom row
            if (page > 0) gui.setSlot(45, GuiElementBuilder(Items.ARROW).setName(Text.literal("◀ Previous page").formatted(Formatting.WHITE))
                .setCallback { _, _, _ -> page--; click(); render() })
            if (page < pages - 1) gui.setSlot(53, GuiElementBuilder(Items.ARROW).setName(Text.literal("Next page ▶").formatted(Formatting.WHITE))
                .setCallback { _, _, _ -> page++; click(); render() })
            gui.setSlot(47, GuiElementBuilder(Items.BOOK)
                .setName(Text.literal("${kind.label} · page ${page + 1}/$pages").formatted(Formatting.GOLD, Formatting.BOLD))
                .addLoreLine(Text.literal("${entries.size} player${if (entries.size == 1) "" else "s"} listed").formatted(Formatting.GRAY))
                .addLoreLine(Text.literal("Click a head for that player's stats.").formatted(Formatting.DARK_GRAY)))

            val mine = entries.indexOfFirst { it.uuid == viewer.uuid }
            val you = GuiElementBuilder(Items.PLAYER_HEAD).setProfile(viewer.uuid)
                .setName(Text.literal("You").formatted(Formatting.GREEN, Formatting.BOLD))
            if (mine >= 0) {
                val e = entries[mine]
                you.addLoreLine(Text.literal("#${mine + 1} · ").formatted(Formatting.GRAY).append(e.value))
                    .addLoreLine(Text.literal("Click to jump to your page").formatted(Formatting.DARK_GRAY))
                    .setCallback { _, _, _ -> page = mine / PER_PAGE; click(); render() }
            } else {
                you.addLoreLine(Text.literal(DuelStats.notOnBoard(server, kind, viewer.uuid)).formatted(Formatting.GRAY))
            }
            gui.setSlot(49, you)
            gui.setSlot(51, GuiElementBuilder(Items.BARRIER).setName(Text.literal("Close").formatted(Formatting.RED))
                .setCallback { _, _, _ -> gui.close() })
        }
        render()
        gui.open()
    }

    private fun headFor(e: DuelStats.BoardEntry, rank: Int, you: Boolean): GuiElementBuilder {
        val s = e.stats
        val color = when (rank) { 1 -> Formatting.GOLD; 2 -> Formatting.WHITE; 3 -> Formatting.RED; else -> if (you) Formatting.GREEN else Formatting.YELLOW }
        val winRate = if (s.duels > 0) (s.wins * 100.0 / s.duels).roundToInt() else 0
        val head = GuiElementBuilder(Items.PLAYER_HEAD).setProfile(e.uuid)
            .setName(Text.literal("#$rank ${s.name}" + if (you) " (you)" else "").formatted(color, Formatting.BOLD))
            .addLoreLine(Text.empty().append(e.value))
        if (e.tier != null && e.progress != null) {
            head.addLoreLine(Text.literal("${e.progress}% to ${Tier.entries[e.tier.ordinal + 1].name}").formatted(Formatting.GRAY))
        }
        head.addLoreLine(Text.empty())
            .addLoreLine(Text.literal("${s.wins}W · ${s.losses}L · ${s.draws}D ($winRate%)").formatted(Formatting.GRAY))
            .addLoreLine(Text.literal("Streak ${s.streak} · best ${s.bestStreak}").formatted(Formatting.GRAY))
            .addLoreLine(Text.empty())
            .addLoreLine(Text.literal("Click for full stats").formatted(Formatting.DARK_GRAY))
        if (rank <= 3) head.glow()
        return head
    }
}
