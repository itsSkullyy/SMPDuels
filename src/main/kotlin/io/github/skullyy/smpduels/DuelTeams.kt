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
import net.minecraft.item.Items
import net.minecraft.screen.ScreenHandlerType
import net.minecraft.server.MinecraftServer
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.sound.SoundEvents
import net.minecraft.text.Text
import net.minecraft.util.Formatting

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
    private val now get() = server.ticks
    private fun state() = DuelSavedState.get(server)

    private val requests = ArrayList<TeamRequest>()
    private var nextId = 1

    fun init(server: MinecraftServer) {
        this.server = server
        requests.clear()
    }

    private fun player(uuid: UUID) = server.playerManager.getPlayer(uuid)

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
    fun openSetup(leader: ServerPlayerEntity, opponent: ServerPlayerEntity?, base: DuelSettings? = null) {
        if (!config.teamDuelsEnabled) return leader.sendMessage(DuelText.error("Team duels are disabled on this server."))
        DuelManager.ineligibleReason(leader, false)?.let { return leader.sendMessage(DuelText.error("You can't start a team duel right now: $it.")) }
        val defaults = base ?: DuelSettings(
            location = DuelManager.availableLocations().firstOrNull() ?: DuelLocation.WILD,
            timeLimitMinutes = config.defaultTimeLimitMinutes,
        )
        val draft = Draft(defaults.copy(teamSize = defaults.teamSize.coerceIn(2, 3)))
        draft.teams[0][0] = Member(leader.uuid, leader.name.string, 0)
        if (opponent != null && opponent.uuid != leader.uuid) draft.teams[1][0] = Member(opponent.uuid, opponent.name.string, 1)
        openDraft(leader, draft)
    }

    private fun openDraft(leader: ServerPlayerEntity, draft: Draft) {
        val gui = SimpleGui(ScreenHandlerType.GENERIC_9X6, leader, false)
        gui.title = Text.literal("Team duel · ${draft.settings.teamSize}v${draft.settings.teamSize}")
        var sendArmed = false
        lateinit var render: () -> Unit
        fun click() = DuelText.sound(leader, SoundEvents.UI_BUTTON_CLICK, 1.2f, 0.4f)

        render = {
            gui.title = Text.literal("Team duel · ${draft.settings.teamSize}v${draft.settings.teamSize}")
            for (i in 0 until 54) gui.setSlot(i, GuiElementBuilder(Items.GRAY_STAINED_GLASS_PANE).hideTooltip())
            for (i in 18 until 27) gui.setSlot(i, GuiElementBuilder(Items.BLACK_STAINED_GLASS_PANE).hideTooltip())
            gui.setSlot(4, GuiElementBuilder(Items.BLACK_STAINED_GLASS_PANE).hideTooltip())
            gui.setSlot(13, GuiElementBuilder(Items.BLACK_STAINED_GLASS_PANE).hideTooltip())

            for (t in 0..1) {
                val base = if (t == 0) 0 else 5
                gui.setSlot(base, GuiElementBuilder(if (t == 0) Items.BLUE_BANNER else Items.RED_BANNER)
                    .setName(Text.literal(if (t == 0) "Your team" else "Opponents").formatted(if (t == 0) Formatting.BLUE else Formatting.RED,
                        Formatting.BOLD))
                    .addLoreLine(Text.literal("Click a + to invite someone.").formatted(Formatting.GRAY)))
                for (i in 0 until 3) {
                    val slot = base + 1 + i
                    if (i >= draft.settings.teamSize) {
                        gui.setSlot(slot, GuiElementBuilder(Items.LIGHT_GRAY_STAINED_GLASS_PANE)
                            .setName(Text.literal("${draft.settings.teamSize}v${draft.settings.teamSize}: no third player").formatted(Formatting.DARK_GRAY)))
                        continue
                    }
                    val m = draft.teams[t][i]
                    if (m == null) {
                        gui.setSlot(slot, GuiElementBuilder(if (t == 0) Items.LIGHT_BLUE_DYE else Items.PINK_DYE)
                            .setName(Text.literal("+ Invite a ${if (t == 0) "teammate" else "player"}").formatted(Formatting.GREEN, Formatting.BOLD))
                            .addLoreLine(Text.literal("Pick from everyone online.").formatted(Formatting.GRAY))
                            .setCallback { _, _, _ -> click(); openPicker(leader, draft, t, i) { openDraft(leader, draft) } })
                    } else if (m.uuid == leader.uuid) {
                        gui.setSlot(slot, GuiElementBuilder(Items.PLAYER_HEAD).setProfile(m.uuid)
                            .setName(Text.literal("${m.name} (you, leader)").formatted(Formatting.BLUE, Formatting.BOLD)))
                    } else {
                        gui.setSlot(slot, GuiElementBuilder(Items.PLAYER_HEAD).setProfile(m.uuid)
                            .setName(Text.literal(m.name).formatted(if (t == 0) Formatting.BLUE else Formatting.RED, Formatting.BOLD))
                            .addLoreLine(Text.literal(player(m.uuid)?.let { DuelManager.ineligibleReason(it, false) }?.let { "⚠ can't duel right now: $it" } ?: "Ready to be invited")
                                .formatted(Formatting.GRAY))
                            .addLoreLine(Text.literal("Click to remove").formatted(Formatting.DARK_GRAY))
                            .setCallback { _, _, _ -> draft.teams[t][i] = null; click(); render() })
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

            gui.setSlot(45, GuiElementBuilder(Items.RED_CONCRETE).setName(Text.literal("Cancel").formatted(Formatting.RED, Formatting.BOLD))
                .setCallback { _, _, _ -> gui.close() })
            gui.setSlot(49, summary(draft.settings))
            val missing = (0..1).sumOf { t -> draft.teams[t].take(draft.settings.teamSize).count { it == null } }
            val hardcore = draft.settings.stakes == Stakes.HARDCORE
            val send = when {
                missing > 0 -> GuiElementBuilder(Items.GRAY_CONCRETE)
                    .setName(Text.literal("Invite $missing more player${if (missing == 1) "" else "s"}").formatted(Formatting.GRAY, Formatting.BOLD))
                hardcore && sendArmed -> GuiElementBuilder(Items.RED_CONCRETE)
                    .setName(Text.literal("Click again to send").formatted(Formatting.DARK_RED, Formatting.BOLD))
                    .addLoreLine(Text.literal("☠ HARDCORE: every eliminated player ${DuelHardcore.fate()}.").formatted(Formatting.RED))
                    .glow()
                else -> GuiElementBuilder(Items.LIME_CONCRETE)
                    .setName(Text.literal("Send invites").formatted(Formatting.GREEN, Formatting.BOLD))
                    .addLoreLine(Text.literal("Everyone gets an invite in chat and").formatted(Formatting.GRAY))
                    .addLoreLine(Text.literal("must accept. Expires in ${config.teamRequestTimeoutSeconds}s.").formatted(Formatting.GRAY))
                    .apply { if (hardcore) addLoreLine(Text.literal("☠ Hardcore: you'll be asked to confirm.").formatted(Formatting.RED)) }
            }
            gui.setSlot(53, send.setCallback { _, _, _ ->
                if (missing > 0) return@setCallback DuelText.sound(leader, SoundEvents.BLOCK_NOTE_BLOCK_BASS, 0.6f)
                if (hardcore && !sendArmed) {
                    sendArmed = true
                    DuelText.sound(leader, SoundEvents.BLOCK_NOTE_BLOCK_BASS, 1.4f, 0.6f)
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
            .setName(Text.literal("Rules").formatted(Formatting.WHITE, Formatting.BOLD))
            .addLoreLine(Text.literal(settings.summary()).formatted(Formatting.GRAY))
            .addLoreLine(Text.empty())
            .addLoreLine(Text.literal("• A player is out when they'd lose a 1v1.").formatted(Formatting.GRAY))
            .addLoreLine(Text.literal("• Out players watch until the end.").formatted(Formatting.GRAY))
            .addLoreLine(Text.literal("• Last team standing wins.").formatted(Formatting.GRAY))
            .addLoreLine(Text.literal("• Items you use are gone for real.").formatted(Formatting.GRAY))
            .addLoreLine(Text.literal("• Everyone returns to where they were after.").formatted(Formatting.GRAY))
        if (config.killRewardsEnabled) item.addLoreLine(Text.literal("• A kill repairs your armor a bit and refunds").formatted(Formatting.GRAY))
            .addLoreLine(Text.literal("  some of the golden apples you've eaten.").formatted(Formatting.GRAY))
        if (settings.stakes.takesLoot) item.addLoreLine(Text.literal("• LOOT: an eliminated player's items go to their killer.").formatted(Formatting.RED))
        if (settings.stakes == Stakes.HARDCORE) item.addLoreLine(Text.literal("• HARDCORE: every eliminated player ${DuelHardcore.fate()}.").formatted(Formatting.DARK_RED))
        item.addLoreLine(Text.literal(if (config.teamDuelsRated) "• Rated (changes tiers)" else "• Team duels don't change tiers").formatted(Formatting.DARK_GRAY))
        return item.hideDefaultTooltip()
    }

    /** Pick a player for one slot. Only online players not already in the draft; ones who can't duel are shown but greyed out. */
    private fun openPicker(leader: ServerPlayerEntity, draft: Draft, team: Int, index: Int, back: () -> Unit) {
        val gui = SimpleGui(ScreenHandlerType.GENERIC_9X6, leader, false)
        gui.title = Text.literal(if (team == 0) "Invite a teammate" else "Invite an opponent")
        var page = 0
        lateinit var render: () -> Unit
        render = {
            for (i in 0 until 54) gui.clearSlot(i)
            val candidates = server.playerManager.playerList.filter { it.uuid != leader.uuid && !draft.has(it.uuid) }.sortedBy { it.name.string.lowercase() }
            val pages = ((candidates.size + 44) / 45).coerceAtLeast(1)
            page = page.coerceIn(0, pages - 1)
            if (candidates.isEmpty()) {
                gui.setSlot(22, GuiElementBuilder(Items.PAPER).setName(Text.literal("Nobody else is online").formatted(Formatting.GRAY)))
            }
            candidates.drop(page * 45).take(45).forEachIndexed { i, p ->
                val problem = DuelManager.ineligibleReason(p, false)
                    ?: (if (state().requestsDisabled.contains(p.uuid)) "not accepting duel requests" else null)
                    ?: (if (pendingFor(p.uuid) != null) "already invited to a team duel" else null)
                val head = GuiElementBuilder(Items.PLAYER_HEAD).setProfile(p.uuid)
                    .setName(Text.literal(p.name.string).formatted(if (problem == null) Formatting.WHITE else Formatting.DARK_GRAY, Formatting.BOLD))
                if (problem != null) {
                    head.addLoreLine(Text.literal("Can't duel right now: $problem").formatted(Formatting.RED))
                } else {
                    head.addLoreLine(Text.literal("Click to invite").formatted(Formatting.GREEN))
                        .setCallback { _, _, _ ->
                            draft.teams[team][index] = Member(p.uuid, p.name.string, team)
                            DuelText.sound(leader, SoundEvents.UI_BUTTON_CLICK, 1.2f, 0.4f)
                            back()
                        }
                }
                gui.setSlot(i, head)
            }
            for (i in 45 until 54) gui.setSlot(i, GuiElementBuilder(Items.BLACK_STAINED_GLASS_PANE).hideTooltip())
            gui.setSlot(45, GuiElementBuilder(Items.ARROW).setName(Text.literal("Back").formatted(Formatting.YELLOW)).setCallback { _, _, _ -> back() })
            if (page > 0) gui.setSlot(48,
                GuiElementBuilder(Items.ARROW).setName(Text.literal("◀ Previous page")).setCallback { _, _, _ -> page--; render() })
            if (page < pages - 1) gui.setSlot(50,
                GuiElementBuilder(Items.ARROW).setName(Text.literal("Next page ▶")).setCallback { _, _, _ -> page++; render() })
        }
        render()
        gui.open()
    }

    // Invites

    /** Why this team duel can't be sent, or null. */
    private fun sendError(leader: ServerPlayerEntity, members: List<Member>, settings: DuelSettings): String? {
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

    private fun send(leader: ServerPlayerEntity, members: List<Member>, settings: DuelSettings) {
        sendError(leader, members, settings)?.let { return leader.sendMessage(DuelText.error(it)) }
        val request = TeamRequest(nextId++, members, settings, now)
        requests += request
        val title = "${request.toMatchup().teamNames(0)} vs ${request.toMatchup().teamNames(1)}"
        for (m in request.pending()) {
            val p = player(m.uuid) ?: continue
            val side = if (m.team == 0) "with ${leader.name.string}" else "against ${leader.name.string}'s team"
            p.sendMessage(DuelText.prefixed(Text.literal("${leader.name.string} invited you to a ${settings.teamSize}v${settings.teamSize} team duel ($side)!").formatted(Formatting.YELLOW, Formatting.BOLD)))
            p.sendMessage(Text.literal("   $title").formatted(Formatting.WHITE))
            p.sendMessage(Text.literal("   " + settings.summary()).formatted(Formatting.GRAY))
            if (settings.stakes == Stakes.LOOT) p.sendMessage(Text.literal("   ⚠ LOOT: if you're eliminated, whoever got you takes everything you're carrying.").formatted(Formatting.RED, Formatting.BOLD))
            if (settings.stakes == Stakes.HARDCORE) p.sendMessage(Text.literal("   ☠ HARDCORE: if you're eliminated you lose everything AND ${DuelHardcore.fate()}.").formatted(Formatting.DARK_RED, Formatting.BOLD))
            if (settings.wager) p.sendMessage(Text.literal("   ⚖ Wager: everyone puts items up first.").formatted(Formatting.GOLD))
            val leaderName = leader.name.string
            p.sendMessage(Text.literal("   ")
                .append(DuelText.button("✔ Accept", Formatting.GREEN, "/duel accept $leaderName", "Accept the team duel"))
                .append(Text.literal("  "))
                .append(DuelText.button("👁 View", Formatting.AQUA, "/duel view $leaderName", "See the teams and rules"))
                .append(Text.literal("  "))
                .append(DuelText.button("✖ Decline", Formatting.RED, "/duel decline $leaderName",
                    "Decline (cancels the team duel for everyone)"))
                .append(Text.literal("  expires in ${config.teamRequestTimeoutSeconds}s").formatted(Formatting.DARK_GRAY)))
            DuelText.sound(p, SoundEvents.BLOCK_NOTE_BLOCK_PLING, 1.5f)
        }
        leader.sendMessage(DuelText.info("Team duel invites sent. It starts when everyone accepts. ")
            .append(DuelText.button("Cancel", Formatting.GRAY, "/duel cancel", "Call it off")))
        leader.sendMessage(Text.literal("   🔒 Your inventory is locked until it starts or is called off.").formatted(Formatting.DARK_GRAY))
    }

    fun hasInvite(player: ServerPlayerEntity, leaderName: String?): Boolean =
        requests.any { it.has(player.uuid) && (leaderName == null || it.leader.name.equals(leaderName, ignoreCase = true)) }

    private fun find(player: ServerPlayerEntity, leaderName: String?): TeamRequest? {
        val r = requests.filter { it.has(player.uuid) && (leaderName == null || it.leader.name.equals(leaderName, ignoreCase = true)) }.maxByOrNull { it.createdTick }
        if (r == null) player.sendMessage(DuelText.error(if (leaderName == null) "You have no team duel invites." else "No team duel invite from $leaderName."))
        return r
    }

    private fun notifyAll(r: TeamRequest, text: Text) = r.members.forEach { player(it.uuid)?.sendMessage(text) }

    /** `/duel team accept [leader] [confirm|hardcore]` (and the menu's Accept). */
    fun accept(player: ServerPlayerEntity, leaderName: String?, confirmed: Boolean = false, hardcoreConfirmed: Boolean = false) {
        val r = find(player, leaderName) ?: return
        if (player.uuid in r.accepted) return player.sendMessage(DuelText.info("You've already accepted. Waiting for ${r.pending().joinToString(", ") { it.name }}."))
        DuelManager.ineligibleReason(player, false)?.let { return player.sendMessage(DuelText.error("You can't duel right now: $it.")) }
        DuelBans.warning(player, r.settings, self = true)?.let { player.sendMessage(DuelText.info(it)) }
        val leader = r.leader.name
        if (r.settings.stakes.takesLoot && !confirmed) {
            player.sendMessage(DuelText.prefixed(Text.literal("This is a ${if (r.settings.stakes == Stakes.HARDCORE) "HARDCORE" else "LOOT"} team duel: " +
                "if you're eliminated, whoever got you takes everything you're carrying. ").formatted(Formatting.RED))
                .append(DuelText.button("Confirm accept", Formatting.RED, "/duel accept $leader confirm", "Accept the team duel")))
            return
        }
        if (r.settings.stakes == Stakes.HARDCORE && !hardcoreConfirmed) {
            player.sendMessage(DuelText.prefixed(Text.literal("☠ Last warning: if you're eliminated, you ${DuelHardcore.fateForYou()}. ").formatted(Formatting.DARK_RED, Formatting.BOLD))
                .append(DuelText.button("I understand, accept", Formatting.DARK_RED, "/duel accept $leader hardcore",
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
            player.sendMessage(DuelText.error("Not yet: $problem. Click Accept again in a moment."))
            return
        }
        requests.remove(r)
        r.members.forEach { DuelManager.dropRequestsInvolving(it.uuid, "${it.name} is starting a team duel") }
        notifyAll(r, DuelText.info("Everyone accepted. Team duel starting!"))
        DuelManager.startMatchup(r.toMatchup())
    }

    /** `/duel team decline [leader]`: calls it off for everyone. */
    fun decline(player: ServerPlayerEntity, leaderName: String?) {
        val r = find(player, leaderName) ?: return
        requests.remove(r)
        notifyAll(r, DuelText.error("Team duel called off: ${player.name.string} declined."))
    }

    /** `/duel team cancel`: the leader (or anyone in it) calls off their pending team duel. */
    fun cancel(player: ServerPlayerEntity): Boolean {
        val r = pendingFor(player.uuid) ?: return false
        requests.remove(r)
        notifyAll(r, DuelText.error("Team duel called off by ${player.name.string}."))
        return true
    }

    /** `/duel team view [leader]`: the teams and rules, read-only, with Accept / Decline. */
    fun view(player: ServerPlayerEntity, leaderName: String?) {
        val r = find(player, leaderName) ?: return
        val gui = SimpleGui(ScreenHandlerType.GENERIC_9X6, player, false)
        gui.title = Text.literal("${r.leader.name}'s team duel")
        var clicks = 0
        lateinit var render: () -> Unit
        render = {
            for (i in 0 until 54) gui.setSlot(i, GuiElementBuilder(Items.GRAY_STAINED_GLASS_PANE).hideTooltip())
            for (i in 18 until 27) gui.setSlot(i, GuiElementBuilder(Items.BLACK_STAINED_GLASS_PANE).hideTooltip())
            val myTeam = r.members.first { it.uuid == player.uuid }.team
            for (t in 0..1) {
                val base = if (t == 0) 0 else 5
                gui.setSlot(base, GuiElementBuilder(if (t == 0) Items.BLUE_BANNER else Items.RED_BANNER)
                    .setName(Text.literal(if (t == myTeam) "Your team" else "Opponents").formatted(if (t == 0) Formatting.BLUE else Formatting.RED,
                        Formatting.BOLD)))
                r.members.filter { it.team == t }.forEachIndexed { i, m ->
                    val accepted = m.uuid in r.accepted
                    val p = player(m.uuid)
                    val head = if (p != null) DuelMenus.kitHead(p, m.name, player, { render(); gui.open() })
                        else GuiElementBuilder(Items.SKELETON_SKULL).setName(Text.literal("${m.name} (offline)").formatted(Formatting.DARK_GRAY))
                    head.addLoreLine(Text.literal(if (accepted) "Accepted ✔" else "Hasn't answered yet").formatted(if (accepted) Formatting.GREEN else Formatting.GRAY))
                    if (accepted) head.glow()
                    gui.setSlot(base + 1 + i, head)
                }
            }
            DuelMenus.teamSettingsRow(gui, r.settings, null)
            gui.setSlot(40, DuelMenus.rulesItem(gui, r.settings, null))
            gui.setSlot(45, GuiElementBuilder(Items.RED_CONCRETE).setName(Text.literal("Decline").formatted(Formatting.RED, Formatting.BOLD))
                .addLoreLine(Text.literal("Calls it off for everyone.").formatted(Formatting.GRAY))
                .setCallback { _, _, _ -> gui.close(); decline(player, r.leader.name) })
            gui.setSlot(49, summary(r.settings))
            val needed = when (r.settings.stakes) { Stakes.KEEP -> 0; Stakes.LOOT -> 1; Stakes.HARDCORE -> 2 }
            val accept = when {
                player.uuid in r.accepted -> GuiElementBuilder(Items.LIME_STAINED_GLASS_PANE).setName(Text.literal("Accepted ✔").formatted(Formatting.GREEN, Formatting.BOLD))
                clicks == 0 -> GuiElementBuilder(Items.LIME_CONCRETE).setName(Text.literal("Accept").formatted(Formatting.GREEN, Formatting.BOLD))
                clicks == 1 -> GuiElementBuilder(Items.RED_CONCRETE).setName(Text.literal("Click again to accept").formatted(Formatting.RED,
                    Formatting.BOLD))
                    .addLoreLine(Text.literal("If you're eliminated, your killer takes everything.").formatted(Formatting.RED)).glow()
                else -> GuiElementBuilder(Items.WITHER_SKELETON_SKULL).setName(Text.literal("Last chance: accept a HARDCORE duel").formatted(Formatting.DARK_RED, Formatting.BOLD))
                    .addLoreLine(Text.literal("If you're eliminated, you ${DuelHardcore.fateForYou()}.").formatted(Formatting.RED)).glow()
            }
            gui.setSlot(53, accept.setCallback { _, _, _ ->
                if (player.uuid in r.accepted) return@setCallback
                if (clicks < needed) { clicks++; DuelText.sound(player, SoundEvents.BLOCK_NOTE_BLOCK_BASS, 1.4f - 0.3f * clicks, 0.6f); return@setCallback render() }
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

    fun onDisconnect(player: ServerPlayerEntity) {
        for (r in requests.filter { it.has(player.uuid) }) {
            requests.remove(r)
            notifyAll(r, DuelText.error("Team duel called off: ${player.name.string} left the game."))
        }
    }

    /** The other duel commands (1v1 challenges, accepting other duels) treat pending team-duel players as busy. */
    fun pendingTitle(uuid: UUID): String? = pendingFor(uuid)?.let { "${it.leader.name}'s team duel" }
}
