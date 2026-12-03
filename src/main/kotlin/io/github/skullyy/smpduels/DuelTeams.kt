package io.github.skullyy.smpduels

import eu.pb4.sgui.api.elements.GuiElementBuilder
import eu.pb4.sgui.api.gui.SimpleGui
import io.github.skullyy.smpduels.data.DuelSavedState
import io.github.skullyy.smpduels.model.DuelLocation
import io.github.skullyy.smpduels.model.DuelSettings
import io.github.skullyy.smpduels.model.Member
import io.github.skullyy.smpduels.model.Stakes
import io.github.skullyy.smpduels.model.TeamRequest
import java.util.UUID
import net.minecraft.world.item.Items
import net.minecraft.world.inventory.MenuType
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerPlayer
import net.minecraft.sounds.SoundEvents
import net.minecraft.network.chat.Component
import net.minecraft.ChatFormatting

/**
 * Putting team duels (2v2, 3v3) together: the team setup menu with invite slots, the invite picker, and the invites
 * themselves. Once everyone has accepted, the matchup goes through the same queue / lobby / fight as a 1v1
 * (DuelManager.startMatchup); the team-specific fight rules live in DuelManager.
 *
 * Setup menu (6 rows):
 *   row 0     [Your team] you  [+] [+]  │  [Opponents] [+] [+] [+]
 *   row 1–2   dividers
 *   row 3     Size · Location · Win condition · Time · Stakes · Wager · Friendly fire · Last stand · Spectators
 *   row 4     Rules (bans, health display)
 *   row 5     Cancel · rules summary · Send
 */
object DuelTeams {
    private lateinit var server: MinecraftServer
    private val config get() = Duels.config
    private val now get() = server.tickCount
    private fun state() = DuelSavedState.get(server)

    private val requests = ArrayList<TeamRequest>()
    private var nextId = 1

    fun init(server: MinecraftServer) {
        this.server = server
        requests.clear()
    }

    private fun player(uuid: UUID) = server.playerList.getPlayer(uuid)

    /** The leader and everyone who accepted a pending team duel: reserved and inventory-locked. */
    fun isReserved(uuid: UUID): Boolean = this::server.isInitialized && requests.any { uuid in it.accepted }
    private fun pendingFor(uuid: UUID) = requests.firstOrNull { it.has(uuid) }

    // Setup menu

    /** What the leader is putting together: two teams of slots (null = empty), plus the rules. */
    private class Draft(var settings: DuelSettings) {
        val teams = arrayOf(arrayOfNulls<Member>(3), arrayOfNulls<Member>(3))
        fun members(): List<Member> = (0..1).flatMap { t -> teams[t].take(settings.teamSize).filterNotNull() }
        fun has(uuid: UUID) = members().any { it.uuid == uuid }
        fun full() = (0..1).all { t -> teams[t].take(settings.teamSize).all { it != null } }
    }

    /** `/duel team [player]` (or the Team duel button in the 1v1 menu): [opponent] becomes the other team's first player. */
    fun openSetup(leader: ServerPlayer, opponent: ServerPlayer?, base: DuelSettings? = null) {
        if (!config.teamDuelsEnabled) return leader.sendSystemMessage(DuelText.error("Team duels are disabled on this server."))
        DuelManager.ineligibleReason(leader, false)?.let { return leader.sendSystemMessage(DuelText.error("You can't start a team duel right now: $it.")) }
        val defaults = base ?: DuelSettings(
            location = DuelManager.availableLocations().firstOrNull() ?: DuelLocation.WILD,
            timeLimitMinutes = config.defaultTimeLimitMinutes,
        )
        val draft = Draft(defaults.copy(teamSize = defaults.teamSize.coerceIn(2, 3)))
        draft.teams[0][0] = Member(leader.uuid, leader.name.string, 0)
        if (opponent != null && opponent.uuid != leader.uuid) draft.teams[1][0] = Member(opponent.uuid, opponent.name.string, 1)
        openDraft(leader, draft)
    }

    private fun openDraft(leader: ServerPlayer, draft: Draft) {
        val gui = SimpleGui(MenuType.GENERIC_9x6, leader, false)
        gui.title = Component.literal("Team duel · ${draft.settings.teamSize}v${draft.settings.teamSize}")
        var sendArmed = false
        lateinit var render: () -> Unit
        fun click() = DuelText.sound(leader, SoundEvents.UI_BUTTON_CLICK, 1.2f, 0.4f)

        render = {
            gui.title = Component.literal("Team duel · ${draft.settings.teamSize}v${draft.settings.teamSize}")
            for (i in 0 until 54) gui.setSlot(i, GuiElementBuilder(Items.STAINED_GLASS_PANE.gray()).hideTooltip())
            for (i in 18 until 27) gui.setSlot(i, GuiElementBuilder(Items.STAINED_GLASS_PANE.black()).hideTooltip())
            gui.setSlot(4, GuiElementBuilder(Items.STAINED_GLASS_PANE.black()).hideTooltip())
            gui.setSlot(13, GuiElementBuilder(Items.STAINED_GLASS_PANE.black()).hideTooltip())

            for (t in 0..1) {
                val base = if (t == 0) 0 else 5
                gui.setSlot(base, GuiElementBuilder(if (t == 0) Items.BANNER.blue() else Items.BANNER.red())
                    .setName(Component.literal(if (t == 0) "Your team" else "Opponents").withStyle(if (t == 0) ChatFormatting.BLUE else ChatFormatting.RED,
                        ChatFormatting.BOLD))
                    .addLoreLine(Component.literal("Click a + to invite someone.").withStyle(ChatFormatting.GRAY)))
                for (i in 0 until 3) {
                    val slot = base + 1 + i
                    if (i >= draft.settings.teamSize) {
                        gui.setSlot(slot, GuiElementBuilder(Items.STAINED_GLASS_PANE.lightGray())
                            .setName(Component.literal("${draft.settings.teamSize}v${draft.settings.teamSize}: no third player").withStyle(ChatFormatting.DARK_GRAY)))
                        continue
                    }
                    val m = draft.teams[t][i]
                    if (m == null) {
                        gui.setSlot(slot, GuiElementBuilder(if (t == 0) Items.DYE.lightBlue() else Items.DYE.pink())
                            .setName(Component.literal("+ Invite a ${if (t == 0) "teammate" else "player"}").withStyle(ChatFormatting.GREEN, ChatFormatting.BOLD))
                            .addLoreLine(Component.literal("Pick from everyone online.").withStyle(ChatFormatting.GRAY))
                            .setCallback { _, _, _, _ -> click(); openPicker(leader, draft, t, i) { openDraft(leader, draft) } })
                    } else if (m.uuid == leader.uuid) {
                        gui.setSlot(slot, GuiElementBuilder(Items.PLAYER_HEAD).setProfile(m.uuid)
                            .setName(Component.literal("${m.name} (you, leader)").withStyle(ChatFormatting.BLUE, ChatFormatting.BOLD)))
                    } else {
                        gui.setSlot(slot, GuiElementBuilder(Items.PLAYER_HEAD).setProfile(m.uuid)
                            .setName(Component.literal(m.name).withStyle(if (t == 0) ChatFormatting.BLUE else ChatFormatting.RED, ChatFormatting.BOLD))
                            .addLoreLine(Component.literal(player(m.uuid)?.let { DuelManager.ineligibleReason(it, false) }?.let { "⚠ can't duel right now: $it" } ?: "Ready to be invited")
                                .withStyle(ChatFormatting.GRAY))
                            .addLoreLine(Component.literal("Click to remove").withStyle(ChatFormatting.DARK_GRAY))
                            .setCallback { _, _, _, _ -> draft.teams[t][i] = null; click(); render() })
                    }
                }
            }

            DuelMenus.teamSettingsRow(gui, draft.settings, { changed ->
                draft.settings = changed
                sendArmed = false
                click()
                render()
            })
            gui.setSlot(40, DuelMenus.rulesItem(gui, draft.settings) { changed -> draft.settings = changed; render() })

            gui.setSlot(45, GuiElementBuilder(Items.CONCRETE.red()).setName(Component.literal("Cancel").withStyle(ChatFormatting.RED, ChatFormatting.BOLD))
                .setCallback { _, _, _, _ -> gui.close() })
            gui.setSlot(49, summary(draft.settings))
            val missing = (0..1).sumOf { t -> draft.teams[t].take(draft.settings.teamSize).count { it == null } }
            val hardcore = draft.settings.stakes == Stakes.HARDCORE
            val send = when {
                missing > 0 -> GuiElementBuilder(Items.CONCRETE.gray())
                    .setName(Component.literal("Invite $missing more player${if (missing == 1) "" else "s"}").withStyle(ChatFormatting.GRAY, ChatFormatting.BOLD))
                hardcore && sendArmed -> GuiElementBuilder(Items.CONCRETE.red())
                    .setName(Component.literal("Click again to send").withStyle(ChatFormatting.DARK_RED, ChatFormatting.BOLD))
                    .addLoreLine(Component.literal("☠ HARDCORE: every eliminated player ${DuelHardcore.fate()}.").withStyle(ChatFormatting.RED))
                    .glow()
                else -> GuiElementBuilder(Items.CONCRETE.lime())
                    .setName(Component.literal("Send invites").withStyle(ChatFormatting.GREEN, ChatFormatting.BOLD))
                    .addLoreLine(Component.literal("Everyone gets an invite in chat and").withStyle(ChatFormatting.GRAY))
                    .addLoreLine(Component.literal("must accept. Expires in ${config.teamRequestTimeoutSeconds}s.").withStyle(ChatFormatting.GRAY))
                    .apply { if (hardcore) addLoreLine(Component.literal("☠ Hardcore: you'll be asked to confirm.").withStyle(ChatFormatting.RED)) }
            }
            gui.setSlot(53, send.setCallback { _, _, _, _ ->
                if (missing > 0) return@setCallback DuelText.sound(leader, SoundEvents.NOTE_BLOCK_BASS, 0.6f)
                if (hardcore && !sendArmed) {
                    sendArmed = true
                    DuelText.sound(leader, SoundEvents.NOTE_BLOCK_BASS, 1.4f, 0.6f)
                    return@setCallback render()
                }
                gui.close()
                send(leader, draft.members(), draft.settings)
            })
        }
        render()
        gui.open()
    }

    private fun summary(settings: DuelSettings): GuiElementBuilder {
        val item = GuiElementBuilder(Items.WRITABLE_BOOK)
            .setName(Component.literal("Rules").withStyle(ChatFormatting.WHITE, ChatFormatting.BOLD))
            .addLoreLine(Component.literal(settings.summary()).withStyle(ChatFormatting.GRAY))
            .addLoreLine(Component.empty())
            .addLoreLine(Component.literal("• A player is out when they'd lose a 1v1.").withStyle(ChatFormatting.GRAY))
            .addLoreLine(Component.literal("• Out players watch until the end.").withStyle(ChatFormatting.GRAY))
            .addLoreLine(Component.literal("• Last team standing wins.").withStyle(ChatFormatting.GRAY))
            .addLoreLine(Component.literal("• Items you use are gone for real.").withStyle(ChatFormatting.GRAY))
            .addLoreLine(Component.literal("• Everyone returns to where they were after.").withStyle(ChatFormatting.GRAY))
        if (config.killRewardsEnabled) item.addLoreLine(Component.literal("• A kill repairs your armor a bit and refunds").withStyle(ChatFormatting.GRAY))
            .addLoreLine(Component.literal("  some of the golden apples you've eaten.").withStyle(ChatFormatting.GRAY))
        if (settings.stakes.takesLoot) item.addLoreLine(Component.literal("• LOOT: an eliminated player's items go to their killer.").withStyle(ChatFormatting.RED))
        if (settings.stakes == Stakes.HARDCORE) item.addLoreLine(Component.literal("• HARDCORE: every eliminated player ${DuelHardcore.fate()}.").withStyle(ChatFormatting.DARK_RED))
        item.addLoreLine(Component.literal(if (config.teamDuelsRated) "• Rated (changes tiers)" else "• Team duels don't change tiers").withStyle(ChatFormatting.DARK_GRAY))
        return item.hideDefaultTooltip()
    }

    /** Pick a player for one slot. Only online players not already in the draft; ones who can't duel are shown but greyed out. */
    private fun openPicker(leader: ServerPlayer, draft: Draft, team: Int, index: Int, back: () -> Unit) {
        val gui = SimpleGui(MenuType.GENERIC_9x6, leader, false)
        gui.title = Component.literal(if (team == 0) "Invite a teammate" else "Invite an opponent")
        var page = 0
        lateinit var render: () -> Unit
        render = {
            for (i in 0 until 54) gui.clearSlot(i)
            val candidates = server.playerList.players.filter { it.uuid != leader.uuid && !draft.has(it.uuid) }.sortedBy { it.name.string.lowercase() }
            val pages = ((candidates.size + 44) / 45).coerceAtLeast(1)
            page = page.coerceIn(0, pages - 1)
            if (candidates.isEmpty()) {
                gui.setSlot(22, GuiElementBuilder(Items.PAPER).setName(Component.literal("Nobody else is online").withStyle(ChatFormatting.GRAY)))
            }
            candidates.drop(page * 45).take(45).forEachIndexed { i, p ->
                val problem = DuelManager.ineligibleReason(p, false)
                    ?: (if (state().requestsDisabled.contains(p.uuid)) "not accepting duel requests" else null)
                    ?: (if (pendingFor(p.uuid) != null) "already invited to a team duel" else null)
                val head = GuiElementBuilder(Items.PLAYER_HEAD).setProfile(p.uuid)
                    .setName(Component.literal(p.name.string).withStyle(if (problem == null) ChatFormatting.WHITE else ChatFormatting.DARK_GRAY, ChatFormatting.BOLD))
                if (problem != null) {
                    head.addLoreLine(Component.literal("Can't duel right now: $problem").withStyle(ChatFormatting.RED))
                } else {
                    head.addLoreLine(Component.literal("Click to invite").withStyle(ChatFormatting.GREEN))
                        .setCallback { _, _, _, _ ->
                            draft.teams[team][index] = Member(p.uuid, p.name.string, team)
                            DuelText.sound(leader, SoundEvents.UI_BUTTON_CLICK, 1.2f, 0.4f)
                            back()
                        }
                }
                gui.setSlot(i, head)
            }
            for (i in 45 until 54) gui.setSlot(i, GuiElementBuilder(Items.STAINED_GLASS_PANE.black()).hideTooltip())
            gui.setSlot(45, GuiElementBuilder(Items.ARROW).setName(Component.literal("Back").withStyle(ChatFormatting.YELLOW)).setCallback { _, _, _, _ -> back() })
            if (page > 0) gui.setSlot(48,
                GuiElementBuilder(Items.ARROW).setName(Component.literal("◀ Previous page")).setCallback { _, _, _, _ -> page--; render() })
            if (page < pages - 1) gui.setSlot(50,
                GuiElementBuilder(Items.ARROW).setName(Component.literal("Next page ▶")).setCallback { _, _, _, _ -> page++; render() })
        }
        render()
        gui.open()
    }

    // Invites

    /** Why this team duel can't be sent, or null. */
    private fun sendError(leader: ServerPlayer, members: List<Member>, settings: DuelSettings): String? {
        if (!config.teamDuelsEnabled) return "Team duels are disabled on this server."
        if (DuelManager.paused) return "Duels are paused by an admin right now."
        if (pendingFor(leader.uuid) != null) return "You already have a team duel pending. /duel team cancel first."
        if (members.size != settings.teamSize * 2 || members.map { it.uuid }.toSet().size != members.size) return "Fill every slot with a different player."
        DuelManager.locationError(settings.location)?.let { return it }
        DuelManager.wildLimitError(settings.location, leader, null)?.let { return it }
        if (settings.stakes == Stakes.LOOT && !config.lootEnabled) return "Loot duels are disabled on this server."
        if (settings.stakes == Stakes.HARDCORE && !(DuelManager.hardcoreAvailable() && config.hardcoreTeamDuels)) return "Hardcore team duels aren't available on this server."
        if (settings.wager && !config.wagersEnabled) return "Wagers are disabled on this server."
        for (m in members) {
            val p = player(m.uuid) ?: return "${m.name} is no longer online."
            DuelManager.ineligibleReason(p, false)?.let { return "${if (p === leader) "You" else m.name} can't duel right now: $it." }
            if (p !== leader && state().requestsDisabled.contains(m.uuid)) return "${m.name} isn't accepting duel requests."
            if (p !== leader && pendingFor(m.uuid) != null) return "${m.name} is already invited to another team duel."
        }
        return null
    }

    private fun send(leader: ServerPlayer, members: List<Member>, settings: DuelSettings) {
        sendError(leader, members, settings)?.let { return leader.sendSystemMessage(DuelText.error(it)) }
        val request = TeamRequest(nextId++, members, settings, now)
        requests += request
        val title = "${request.toMatchup().teamNames(0)} vs ${request.toMatchup().teamNames(1)}"
        for (m in request.pending()) {
            val p = player(m.uuid) ?: continue
            val side = if (m.team == 0) "with ${leader.name.string}" else "against ${leader.name.string}'s team"
            p.sendSystemMessage(DuelText.prefixed(Component.literal("${leader.name.string} invited you to a ${settings.teamSize}v${settings.teamSize} team duel ($side)!").withStyle(ChatFormatting.YELLOW, ChatFormatting.BOLD)))
            p.sendSystemMessage(Component.literal("   $title").withStyle(ChatFormatting.WHITE))
            p.sendSystemMessage(Component.literal("   " + settings.summary()).withStyle(ChatFormatting.GRAY))
            if (settings.stakes == Stakes.LOOT) p.sendSystemMessage(Component.literal("   ⚠ LOOT: if you're eliminated, whoever got you takes everything you're carrying.").withStyle(ChatFormatting.RED, ChatFormatting.BOLD))
            if (settings.stakes == Stakes.HARDCORE) p.sendSystemMessage(Component.literal("   ☠ HARDCORE: if you're eliminated you lose everything AND ${DuelHardcore.fate()}.").withStyle(ChatFormatting.DARK_RED, ChatFormatting.BOLD))
            if (settings.wager) p.sendSystemMessage(Component.literal("   ⚖ Wager: everyone puts items up first.").withStyle(ChatFormatting.GOLD))
            val leaderName = leader.name.string
            p.sendSystemMessage(Component.literal("   ")
                .append(DuelText.button("✔ Accept", ChatFormatting.GREEN, "/duel accept $leaderName", "Accept the team duel"))
                .append(Component.literal("  "))
                .append(DuelText.button("👁 View", ChatFormatting.AQUA, "/duel view $leaderName", "See the teams and rules"))
                .append(Component.literal("  "))
                .append(DuelText.button("✖ Decline", ChatFormatting.RED, "/duel decline $leaderName",
                    "Decline (cancels the team duel for everyone)"))
                .append(Component.literal("  expires in ${config.teamRequestTimeoutSeconds}s").withStyle(ChatFormatting.DARK_GRAY)))
            DuelText.sound(p, SoundEvents.NOTE_BLOCK_PLING, 1.5f)
        }
        leader.sendSystemMessage(DuelText.info("Team duel invites sent. It starts when everyone accepts. ")
            .append(DuelText.button("Cancel", ChatFormatting.GRAY, "/duel cancel", "Call it off")))
        leader.sendSystemMessage(Component.literal("   🔒 Your inventory is locked until it starts or is called off.").withStyle(ChatFormatting.DARK_GRAY))
    }

    fun hasInvite(player: ServerPlayer, leaderName: String?): Boolean =
        requests.any { it.has(player.uuid) && (leaderName == null || it.leader.name.equals(leaderName, ignoreCase = true)) }

    private fun find(player: ServerPlayer, leaderName: String?): TeamRequest? {
        val r = requests.filter { it.has(player.uuid) && (leaderName == null || it.leader.name.equals(leaderName, ignoreCase = true)) }.maxByOrNull { it.createdTick }
        if (r == null) player.sendSystemMessage(DuelText.error(if (leaderName == null) "You have no team duel invites." else "No team duel invite from $leaderName."))
        return r
    }

    private fun notifyAll(r: TeamRequest, text: Component) = r.members.forEach { player(it.uuid)?.sendSystemMessage(text) }

    /** `/duel team accept [leader] [confirm|hardcore]` (and the menu's Accept). */
    fun accept(player: ServerPlayer, leaderName: String?, confirmed: Boolean = false, hardcoreConfirmed: Boolean = false) {
        val r = find(player, leaderName) ?: return
        if (player.uuid in r.accepted) return player.sendSystemMessage(DuelText.info("You've already accepted. Waiting for ${r.pending().joinToString(", ") { it.name }}."))
        DuelManager.ineligibleReason(player, false)?.let { return player.sendSystemMessage(DuelText.error("You can't duel right now: $it.")) }
        DuelBans.warning(player, r.settings, self = true)?.let { player.sendSystemMessage(DuelText.info(it)) }
        val leader = r.leader.name
        if (r.settings.stakes.takesLoot && !confirmed) {
            player.sendSystemMessage(DuelText.prefixed(Component.literal("This is a ${if (r.settings.stakes == Stakes.HARDCORE) "HARDCORE" else "LOOT"} team duel: " +
                "if you're eliminated, whoever got you takes everything you're carrying. ").withStyle(ChatFormatting.RED))
                .append(DuelText.button("Confirm accept", ChatFormatting.RED, "/duel accept $leader confirm", "Accept the team duel")))
            return
        }
        if (r.settings.stakes == Stakes.HARDCORE && !hardcoreConfirmed) {
            player.sendSystemMessage(DuelText.prefixed(Component.literal("☠ Last warning: if you're eliminated, you ${DuelHardcore.fateForYou()}. ").withStyle(ChatFormatting.DARK_RED, ChatFormatting.BOLD))
                .append(DuelText.button("I understand, accept", ChatFormatting.DARK_RED, "/duel accept $leader hardcore",
                    "Accept the hardcore team duel")))
            return
        }
        r.accepted += player.uuid
        if (r.pending().isNotEmpty()) {
            notifyAll(r, DuelText.info("${player.name.string} accepted the team duel (${r.accepted.size}/${r.members.size}). Waiting for ${r.pending().joinToString(", ") { it.name }}."))
            return
        }
        // Everyone's in. A last check that everyone can still duel (someone may have been hit by a mob meanwhile).
        val problem = r.members.firstNotNullOfOrNull { m ->
            val p = player(m.uuid) ?: return@firstNotNullOfOrNull "${m.name} is offline"
            DuelManager.ineligibleReasonIgnoringReservation(p)?.let { "${m.name} can't duel right now: $it" }
        }
        if (problem != null) {
            r.accepted -= player.uuid
            player.sendSystemMessage(DuelText.error("Not yet: $problem. Click Accept again in a moment."))
            return
        }
        requests.remove(r)
        r.members.forEach { DuelManager.dropRequestsInvolving(it.uuid, "${it.name} is starting a team duel") }
        notifyAll(r, DuelText.info("Everyone accepted. Team duel starting!"))
        DuelManager.startMatchup(r.toMatchup())
    }

    /** `/duel team decline [leader]`: calls it off for everyone. */
    fun decline(player: ServerPlayer, leaderName: String?) {
        val r = find(player, leaderName) ?: return
        requests.remove(r)
        notifyAll(r, DuelText.error("Team duel called off: ${player.name.string} declined."))
    }

    /** `/duel team cancel`: the leader (or anyone in it) calls off their pending team duel. */
    fun cancel(player: ServerPlayer): Boolean {
        val r = pendingFor(player.uuid) ?: return false
        requests.remove(r)
        notifyAll(r, DuelText.error("Team duel called off by ${player.name.string}."))
        return true
    }

    /** `/duel team view [leader]`: the teams and rules, read-only, with Accept / Decline. */
    fun view(player: ServerPlayer, leaderName: String?) {
        val r = find(player, leaderName) ?: return
        val gui = SimpleGui(MenuType.GENERIC_9x6, player, false)
        gui.title = Component.literal("${r.leader.name}'s team duel")
        var clicks = 0
        lateinit var render: () -> Unit
        render = {
            for (i in 0 until 54) gui.setSlot(i, GuiElementBuilder(Items.STAINED_GLASS_PANE.gray()).hideTooltip())
            for (i in 18 until 27) gui.setSlot(i, GuiElementBuilder(Items.STAINED_GLASS_PANE.black()).hideTooltip())
            val myTeam = r.members.first { it.uuid == player.uuid }.team
            for (t in 0..1) {
                val base = if (t == 0) 0 else 5
                gui.setSlot(base, GuiElementBuilder(if (t == 0) Items.BANNER.blue() else Items.BANNER.red())
                    .setName(Component.literal(if (t == myTeam) "Your team" else "Opponents").withStyle(if (t == 0) ChatFormatting.BLUE else ChatFormatting.RED,
                        ChatFormatting.BOLD)))
                r.members.filter { it.team == t }.forEachIndexed { i, m ->
                    val accepted = m.uuid in r.accepted
                    val p = player(m.uuid)
                    val head = if (p != null) DuelMenus.kitHead(p, m.name, player, { render(); gui.open() })
                        else GuiElementBuilder(Items.SKELETON_SKULL).setName(Component.literal("${m.name} (offline)").withStyle(ChatFormatting.DARK_GRAY))
                    head.addLoreLine(Component.literal(if (accepted) "Accepted ✔" else "Hasn't answered yet").withStyle(if (accepted) ChatFormatting.GREEN else ChatFormatting.GRAY))
                    if (accepted) head.glow()
                    gui.setSlot(base + 1 + i, head)
                }
            }
            DuelMenus.teamSettingsRow(gui, r.settings, null)
            gui.setSlot(40, DuelMenus.rulesItem(gui, r.settings, null))
            gui.setSlot(45, GuiElementBuilder(Items.CONCRETE.red()).setName(Component.literal("Decline").withStyle(ChatFormatting.RED, ChatFormatting.BOLD))
                .addLoreLine(Component.literal("Calls it off for everyone.").withStyle(ChatFormatting.GRAY))
                .setCallback { _, _, _, _ -> gui.close(); decline(player, r.leader.name) })
            gui.setSlot(49, summary(r.settings))
            val needed = when (r.settings.stakes) { Stakes.KEEP -> 0; Stakes.LOOT -> 1; Stakes.HARDCORE -> 2 }
            val accept = when {
                player.uuid in r.accepted -> GuiElementBuilder(Items.STAINED_GLASS_PANE.lime()).setName(Component.literal("Accepted ✔").withStyle(ChatFormatting.GREEN, ChatFormatting.BOLD))
                clicks == 0 -> GuiElementBuilder(Items.CONCRETE.lime()).setName(Component.literal("Accept").withStyle(ChatFormatting.GREEN, ChatFormatting.BOLD))
                clicks == 1 -> GuiElementBuilder(Items.CONCRETE.red()).setName(Component.literal("Click again to accept").withStyle(ChatFormatting.RED,
                    ChatFormatting.BOLD))
                    .addLoreLine(Component.literal("If you're eliminated, your killer takes everything.").withStyle(ChatFormatting.RED)).glow()
                else -> GuiElementBuilder(Items.WITHER_SKELETON_SKULL).setName(Component.literal("Last chance: accept a HARDCORE duel").withStyle(ChatFormatting.DARK_RED, ChatFormatting.BOLD))
                    .addLoreLine(Component.literal("If you're eliminated, you ${DuelHardcore.fateForYou()}.").withStyle(ChatFormatting.RED)).glow()
            }
            gui.setSlot(53, accept.setCallback { _, _, _, _ ->
                if (player.uuid in r.accepted) return@setCallback
                if (clicks < needed) { clicks++; DuelText.sound(player, SoundEvents.NOTE_BLOCK_BASS, 1.4f - 0.3f * clicks, 0.6f); return@setCallback render() }
                gui.close()
                accept(player, r.leader.name, confirmed = true, hardcoreConfirmed = true)
            })
        }
        render()
        gui.open()
    }

    // Lifecycle

    fun tick() {
        if (!this::server.isInitialized || requests.isEmpty()) return
        val timeout = config.teamRequestTimeoutSeconds.coerceAtLeast(15) * 20
        for (r in requests.filter { now - it.createdTick >= timeout }) {
            requests.remove(r)
            notifyAll(r, DuelText.error("The team duel invite expired (waiting for ${r.pending().joinToString(", ") { it.name }})."))
        }
    }

    fun onDisconnect(player: ServerPlayer) {
        for (r in requests.filter { it.has(player.uuid) }) {
            requests.remove(r)
            notifyAll(r, DuelText.error("Team duel called off: ${player.name.string} left the game."))
        }
    }

    /** The other duel commands (1v1 challenges, accepting other duels) treat pending team-duel players as busy. */
    fun pendingTitle(uuid: UUID): String? = pendingFor(uuid)?.let { "${it.leader.name}'s team duel" }
}
