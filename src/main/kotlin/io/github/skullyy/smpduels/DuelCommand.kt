package io.github.skullyy.smpduels

import com.mojang.brigadier.CommandDispatcher
import com.mojang.brigadier.arguments.IntegerArgumentType
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.builder.ArgumentBuilder
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import com.mojang.brigadier.context.CommandContext
import com.mojang.brigadier.tree.LiteralCommandNode
import io.github.skullyy.smpduels.arena.ArenaManager
import io.github.skullyy.smpduels.kit.KitManager
import io.github.skullyy.smpduels.kit.KitMaps
import io.github.skullyy.smpduels.kit.KitQueue
import io.github.skullyy.smpduels.wild.WildManager
import java.util.function.Predicate
import me.lucko.fabric.api.permissions.v0.Permissions
import net.minecraft.commands.SharedSuggestionProvider
import net.minecraft.commands.arguments.coordinates.BlockPosArgument
import net.minecraft.commands.arguments.EntityArgument
import net.minecraft.commands.Commands.argument
import net.minecraft.commands.Commands.literal
import net.minecraft.commands.CommandSourceStack
import net.minecraft.server.level.ServerPlayer
import net.minecraft.network.chat.ClickEvent
import net.minecraft.network.chat.HoverEvent
import net.minecraft.network.chat.Component
import net.minecraft.ChatFormatting

/**
 * `/duel` and the optional shortcuts. Every player command has the node `smpduels.command.<name>` (everyone by
 * default) and every admin area `smpduels.admin.<area>` (operators by default), so LuckPerms can switch single
 * features on or off per rank.
 */
object DuelCommand {
    private const val OP_LEVEL = 2
    private val ADMIN_AREAS = listOf("arena", "map", "kit", "wild", "board", "end", "rating", "stats", "resume", "reload", "uninstall")

    private fun perm(name: String): Predicate<CommandSourceStack> = Permissions.require("smpduels.command.$name", true)
    private fun adminPerm(area: String): Predicate<CommandSourceStack> = Permissions.require("smpduels.admin.$area", OP_LEVEL)
    private fun anyAdmin(source: CommandSourceStack) = ADMIN_AREAS.any { Permissions.check(source, "smpduels.admin.$it", OP_LEVEL) }

    private fun cmd(name: String): LiteralArgumentBuilder<CommandSourceStack> = literal(name).requires(perm(name))
    private fun admin(area: String, name: String = area): LiteralArgumentBuilder<CommandSourceStack> = literal(name).requires(adminPerm(area))

    private fun str(ctx: CommandContext<CommandSourceStack>, name: String): String = StringArgumentType.getString(ctx, name)
    private fun int(ctx: CommandContext<CommandSourceStack>, name: String): Int = IntegerArgumentType.getInteger(ctx, name)

    fun register(dispatcher: CommandDispatcher<CommandSourceStack>) {
        val root = literal("duel")
            .executes(::help)
            .then(literal("help").executes(::help))
        playerCommands().forEach { root.then(it) }
        root.then(adminCommands())
        registerShortcuts(dispatcher, dispatcher.register(root))
    }

    private fun playerCommands(): List<ArgumentBuilder<CommandSourceStack, *>> = listOf(
        argument("target", EntityArgument.player())
            .requires(perm("challenge"))
            .executes { ctx -> run(ctx) { p -> DuelManager.openSetup(p, EntityArgument.getPlayer(ctx, "target")) } },

        // accept / decline / view cover both 1v1 requests and team duel invites
        cmd("accept")
            .executes { run(it) { p -> accept(p, null) } }
            .then(nameArg()
                .executes { ctx -> run(ctx) { p -> accept(p, str(ctx, "player")) } }
                .then(literal("confirm").executes { ctx -> run(ctx) { p -> accept(p, str(ctx, "player"), confirmed = true) } })
                .then(literal("hardcore").executes { ctx -> run(ctx) { p -> accept(p, str(ctx, "player"), true, hardcore = true) } })),
        cmd("decline")
            .executes { run(it) { p -> decline(p, null) } }
            .then(nameArg().executes { ctx -> run(ctx) { p -> decline(p, str(ctx, "player")) } }),
        cmd("view")
            .executes { run(it) { p -> view(p, null) } }
            .then(nameArg().executes { ctx -> run(ctx) { p -> view(p, str(ctx, "player")) } }),
        cmd("cancel").executes { run(it) { p -> DuelManager.cancelOutgoing(p) } },
        cmd("forfeit")
            .executes { run(it) { p -> DuelManager.forfeit(p, false) } }
            .then(literal("confirm").executes { run(it) { p -> DuelManager.forfeit(p, true) } }),
        cmd("toggle").executes { run(it) { p -> DuelManager.toggleRequests(p) } },

        cmd("team")
            .executes { run(it) { p -> DuelTeams.openSetup(p, null) } }
            .then(argument("opponent", EntityArgument.player())
                .executes { ctx -> run(ctx) { p -> DuelTeams.openSetup(p, EntityArgument.getPlayer(ctx, "opponent")) } }),
        cmd("quick").executes { run(it) { p -> DuelQuick.join(p) } },
        cmd("kits")
            .executes { run(it) { p -> KitQueue.openMenu(p) } }
            .then(literal("edit").then(kitArg().executes { ctx -> run(ctx) { p -> KitManager.openEditor(p, str(ctx, "kit")) } }))
            .then(literal("preview").then(kitArg().executes { ctx -> run(ctx) { p -> KitManager.preview(p, str(ctx, "kit")) } }))
            .then(literal("queue").then(kitArg()
                .executes { ctx -> run(ctx) { p -> KitQueue.join(p, str(ctx, "kit"), true) } }
                .then(literal("ranked").executes { ctx -> run(ctx) { p -> KitQueue.join(p, str(ctx, "kit"), true) } })
                .then(literal("unranked").executes { ctx -> run(ctx) { p -> KitQueue.join(p, str(ctx, "kit"), false) } }))),
        cmd("queue")
            .executes { run(it) { p -> DuelQueue.status(p) } }
            .then(literal("wild").executes { run(it) { p -> DuelQueue.voteWild(p) } }),
        cmd("leave").executes { run(it) { p -> leave(p) } },

        cmd("spectate")
            .executes { run(it) { p -> DuelSpectate.openList(p) } }
            .then(argument("player", EntityArgument.player())
                .executes { ctx -> run(ctx) { p -> DuelSpectate.spectatePlayer(p, EntityArgument.getPlayer(ctx, "player")) } }),
        cmd("stats")
            .executes { run(it) { p -> DuelStats.showStats(p, null) } }
            .then(statsPlayerArg().executes { ctx -> run(ctx) { p -> DuelStats.showStats(p, str(ctx, "player")) } }),
        cmd("top")
            .executes { run(it) { p -> DuelStats.showTop(p, null) } }
            .then(argument("board", StringArgumentType.word())
                .suggests { _, b -> SharedSuggestionProvider.suggest(DuelStats.BoardKind.entries.map { it.id }, b) }
                .executes { ctx -> run(ctx) { p -> DuelStats.showTop(p, str(ctx, "board")) } }),
        cmd("spoils").executes { run(it) { p -> DuelStakes.openSpoils(p) } },

        // Used by chat buttons during and after fights
        cmd("inventory").then(nameArg().executes { ctx -> run(ctx) { p -> DuelManager.openSnapshot(p, str(ctx, "player")) } }),
        cmd("vote")
            .then(literal("draw").executes { run(it) { p -> DuelManager.vote(p, true) } })
            .then(literal("fight").executes { run(it) { p -> DuelManager.vote(p, false) } }),
        cmd("draft").executes { run(it) { p -> DuelDraft.open(p) } },
    )

    /** A 1v1 request from [name] wins over a team invite from them; with no name, whichever exists. */
    private fun teamInviteFirst(player: ServerPlayer, name: String?) =
        DuelManager.findIncoming(player, name) == null && DuelTeams.hasInvite(player, name)

    private fun accept(player: ServerPlayer, name: String?, confirmed: Boolean = false, hardcore: Boolean = false) =
        if (teamInviteFirst(player, name)) DuelTeams.accept(player, name, confirmed, hardcore)
        else DuelManager.accept(player, name, confirmed, hardcore)

    private fun decline(player: ServerPlayer, name: String?) =
        if (teamInviteFirst(player, name)) DuelTeams.decline(player, name) else DuelManager.decline(player, name)

    private fun view(player: ServerPlayer, name: String?) =
        if (teamInviteFirst(player, name)) DuelTeams.view(player, name) else DuelManager.viewRequest(player, name)

    /** `/duel leave`: out of every queue the player is in, or stop spectating. */
    private fun leave(player: ServerPlayer) {
        var left = false
        if (DuelQuick.isQueued(player.uuid)) { DuelQuick.leave(player); left = true }
        if (KitQueue.isQueued(player.uuid)) { KitQueue.leave(player); left = true }
        if (DuelQueue.isQueued(player.uuid)) { DuelQueue.leave(player); left = true }
        if (!left) DuelSpectate.leave(player)
    }

    private fun adminCommands() = literal("admin")
        .requires(::anyAdmin)
        .then(admin("arena")
            .executes { run(it) { p -> ArenaManager.info(p) } }
            .then(literal("info").executes { run(it) { p -> ArenaManager.info(p) } })
            .then(arenaCorner("pos1", 1))
            .then(arenaCorner("pos2", 2))
            .then(literal("spawn1").executes { run(it) { p -> ArenaManager.setSpawn(p, 1) } })
            .then(literal("spawn2").executes { run(it) { p -> ArenaManager.setSpawn(p, 2) } })
            .then(literal("save").executes { run(it) { p -> ArenaManager.save(p) } })
            .then(literal("show").executes { run(it) { p -> ArenaManager.show(p) } })
            .then(literal("reset").executes { run(it) { p -> ArenaManager.forceReset(p) } })
            .then(literal("gate")
                .then(literal("add").executes { run(it) { p -> ArenaManager.gateAdd(p) } })
                .then(literal("remove").executes { run(it) { p -> ArenaManager.gateRemove(p) } })
                .then(literal("clear").executes { run(it) { p -> ArenaManager.gateClear(p) } }))
            .then(literal("zone")
                .executes { run(it) { p -> ArenaManager.info(p) } }
                .then(literal("detect").executes { run(it) { p -> ArenaManager.zoneDetect(p) } })
                .then(literal("circle")
                    .then(argument("radius", IntegerArgumentType.integer(2, 128))
                        .executes { ctx -> run(ctx) { p -> ArenaManager.zoneCircle(p, int(ctx, "radius"), 8) } }
                        .then(argument("height", IntegerArgumentType.integer(2, 128))
                            .executes { ctx -> run(ctx) { p -> ArenaManager.zoneCircle(p, int(ctx, "radius"), int(ctx, "height")) } })))
                .then(literal("ceiling")
                    .executes { run(it) { p -> ArenaManager.zoneCeiling(p, p.blockPosition().y) } }
                    .then(argument("y", IntegerArgumentType.integer(-64, 320))
                        .executes { ctx -> run(ctx) { p -> ArenaManager.zoneCeiling(p, int(ctx, "y")) } }))
                .then(literal("clear").executes { run(it) { p -> ArenaManager.zoneClear(p) } })))
        .then(admin("map")
            .executes { run(it) { p -> KitMaps.adminList(p) } }
            .then(literal("list").executes { run(it) { p -> KitMaps.adminList(p) } })
            .then(mapCorner("pos1", 1))
            .then(mapCorner("pos2", 2))
            .then(literal("spawn1").executes { run(it) { p -> KitMaps.adminSpawn(p, 1) } })
            .then(literal("spawn2").executes { run(it) { p -> KitMaps.adminSpawn(p, 2) } })
            .then(literal("save").then(argument("name", StringArgumentType.word())
                .executes { ctx -> run(ctx) { p -> KitMaps.adminSave(p, str(ctx, "name"), emptyList()) } }
                .then(kitList().executes { ctx -> run(ctx) { p -> KitMaps.adminSave(p, str(ctx, "name"), kits(ctx)) } })))
            .then(literal("kits").then(argument("name", StringArgumentType.word())
                .then(kitList().executes { ctx -> run(ctx) { p -> KitMaps.adminKits(p, str(ctx, "name"), kits(ctx)) } })))
            .then(literal("remove").then(argument("name", StringArgumentType.word())
                .executes { ctx -> run(ctx) { p -> KitMaps.adminRemove(p, str(ctx, "name")) } }))
            .then(literal("view").then(argument("name", StringArgumentType.word())
                .executes { ctx -> run(ctx) { p -> KitMaps.adminView(p, str(ctx, "name")) } })))
        .then(admin("kit")
            .then(literal("set").then(kitArg(all = true).executes { ctx -> run(ctx) { p -> KitManager.adminSet(p, str(ctx, "kit")) } }))
            .then(literal("reset").then(kitArg(all = true).executes { ctx -> run(ctx) { p -> KitManager.adminReset(p, str(ctx, "kit")) } }))
            .then(literal("goldenhead")
                .executes { run(it) { p -> KitManager.adminGoldenHead(p, 3) } }
                .then(argument("count", IntegerArgumentType.integer(1, 64))
                    .executes { ctx -> run(ctx) { p -> KitManager.adminGoldenHead(p, int(ctx, "count")) } })))
        .then(admin("wild")
            .executes { run(it) { p -> WildManager.adminInfo(p) } }
            .then(literal("scout")
                .executes { run(it) { p -> WildManager.adminScout(p, 5) } }
                .then(argument("count", IntegerArgumentType.integer(1, 50))
                    .executes { ctx -> run(ctx) { p -> WildManager.adminScout(p, int(ctx, "count")) } }))
            .then(literal("sites").executes { run(it) { p -> WildManager.adminSites(p) } })
            .then(literal("addsite").executes { run(it) { p -> WildManager.adminAddSite(p) } })
            .then(literal("removesite")
                .executes { run(it) { p -> WildManager.adminRemoveSite(p, null) } }
                .then(argument("id", StringArgumentType.word())
                    .executes { ctx -> run(ctx) { p -> WildManager.adminRemoveSite(p, str(ctx, "id")) } }))
            .then(literal("clearsites").executes { run(it) { p -> WildManager.adminClearSites(p) } }))
        .then(admin("board")
            .executes { run(it) { p -> DuelBoards.list(p) } }
            .then(literal("list").executes { run(it) { p -> DuelBoards.list(p) } })
            .then(literal("place").then(argument("board", StringArgumentType.word())
                .suggests { _, b -> SharedSuggestionProvider.suggest(DuelBoards.kindIds(), b) }
                .executes { ctx -> run(ctx) { p -> DuelBoards.place(p, str(ctx, "board"), 10) } }
                .then(argument("rows", IntegerArgumentType.integer(3, 15))
                    .executes { ctx -> run(ctx) { p -> DuelBoards.place(p, str(ctx, "board"), int(ctx, "rows")) } })))
            .then(boardAction("remove") { p, id -> DuelBoards.remove(p, id) })
            .then(boardAction("move") { p, id -> DuelBoards.move(p, id) })
            .then(boardAction("edit") { p, id -> DuelBoards.edit(p, id) })
            .then(boardAction("podium") { p, id -> DuelBoards.togglePodium(p, id) })
            .then(literal("set").then(argument("id", IntegerArgumentType.integer(1))
                .then(argument("setting", StringArgumentType.word())
                    .suggests { _, b -> SharedSuggestionProvider.suggest(DuelBoards.settingNames, b) }
                    .executes { ctx -> run(ctx) { p -> DuelBoards.set(p, int(ctx, "id"), str(ctx, "setting"), "toggle") } }
                    .then(argument("value", StringArgumentType.greedyString())
                        .executes { ctx -> run(ctx) { p -> DuelBoards.set(p, int(ctx, "id"), str(ctx, "setting"), str(ctx, "value")) } }))))
            .then(literal("rows").then(argument("id", IntegerArgumentType.integer(1))
                .then(argument("rows", IntegerArgumentType.integer(3, 15))
                    .executes { ctx -> run(ctx) { p -> DuelBoards.setRows(p, int(ctx, "id"), int(ctx, "rows")) } }))))
        .then(admin("end")
            .then(argument("player", EntityArgument.player()).executes { ctx ->
                val target = EntityArgument.getPlayer(ctx, "player")
                if (DuelManager.adminEnd(target)) {
                    ctx.source.sendSuccess({ Component.literal("Ended ${target.name.string}'s duel as a draw.") }, true)
                    1
                } else {
                    ctx.source.sendFailure(Component.literal("${target.name.string} isn't in a duel."))
                    0
                }
            }))
        .then(admin("rating")
            .then(statsPlayerArg()
                .executes { ctx -> run(ctx) { p -> DuelStats.adminRating(p, str(ctx, "player"), null) } }
                .then(argument("ladder", StringArgumentType.word())
                    .suggests { _, b -> SharedSuggestionProvider.suggest(Ladder.entries.map { it.id }, b) }
                    .executes { ctx -> run(ctx) { p -> DuelStats.adminRating(p, str(ctx, "player"), str(ctx, "ladder")) } })))
        .then(admin("stats")
            .then(literal("reset").then(statsPlayerArg().executes { ctx ->
                val name = str(ctx, "player")
                val wiped = DuelStats.reset(ctx.source.server, name)
                if (wiped != null) {
                    ctx.source.sendSuccess({ Component.literal("Reset $wiped's duel stats.") }, true)
                    1
                } else {
                    ctx.source.sendFailure(Component.literal("$name has no duel stats."))
                    0
                }
            })))
        .then(admin("resume").executes { run(it) { p -> DuelManager.resume(p) } })
        .then(admin("reload").executes { ctx ->
            Duels.config = DuelConfig.load()
            ctx.source.sendSuccess({ Component.literal("Reloaded smpduels.json. Command shortcuts change after a restart.") }, true)
            1
        })
        .then(admin("uninstall", "uninstall-check").executes { run(it) { p -> DuelManager.uninstallCheck(p) } })

    // Shortcuts: /spec, /kits, /spoils, /forfeit (config "commandShortcuts")

    private fun registerShortcuts(dispatcher: CommandDispatcher<CommandSourceStack>, duel: LiteralCommandNode<CommandSourceStack>) {
        for ((name, target) in Duels.config.commandShortcuts) {
            val node = duel.getChild(target)
            when {
                node == null -> Duels.LOGGER.warn("Command shortcut /{} points at /duel {}, which doesn't exist", name, target)
                dispatcher.root.getChild(name) != null ->
                    Duels.LOGGER.warn("Not adding the shortcut /{}: another mod or vanilla already has that command", name)
                else -> {
                    val shortcut = literal(name).requires(node.requirement).redirect(node)
                    // Wrap the command: Brigadier treats nodes with the same name, children and command object as equal,
                    // and a shortcut equal to its target becomes a redirect to itself, which clients reject on join.
                    node.command?.let { command -> shortcut.executes { ctx -> command.run(ctx) } }
                    dispatcher.register(shortcut)
                }
            }
        }
    }

    // Argument helpers

    private fun statNames(source: CommandSourceStack): List<String> =
        (source.server.playerList.playerNamesArray.toList() + DuelStats.names(source.server)).distinct()

    private fun statsPlayerArg() = argument("player", StringArgumentType.word())
        .suggests { ctx, b -> SharedSuggestionProvider.suggest(statNames(ctx.source), b) }

    private fun kitArg(all: Boolean = false) = argument("kit", StringArgumentType.word())
        .suggests { _, b -> SharedSuggestionProvider.suggest(if (all) Duels.config.kits.keys else KitManager.ids(), b) }

    private fun kitList() = argument("kits", StringArgumentType.greedyString())
        .suggests { _, b -> SharedSuggestionProvider.suggest(Duels.config.kits.keys, b) }

    private fun kits(ctx: CommandContext<CommandSourceStack>) = str(ctx, "kits").split(" ").filter { it.isNotBlank() }

    private fun nameArg(name: String = "player") = argument(name, StringArgumentType.word())

    private fun boardAction(name: String, action: (ServerPlayer, Int?) -> Unit) = literal(name)
        .executes { run(it) { p -> action(p, null) } }
        .then(argument("id", IntegerArgumentType.integer(1)).executes { ctx -> run(ctx) { p -> action(p, int(ctx, "id")) } })

    private fun mapCorner(name: String, index: Int) = literal(name)
        .executes { run(it) { p -> KitMaps.adminCorner(p, index, p.blockPosition()) } }
        .then(argument("pos", BlockPosArgument.blockPos())
            .executes { ctx -> run(ctx) { p -> KitMaps.adminCorner(p, index, BlockPosArgument.getBlockPos(ctx, "pos")) } })

    /** `/duel admin arena pos1 [x y z]`: a fight-area corner, at the given block or where the admin stands. */
    private fun arenaCorner(name: String, index: Int) = literal(name)
        .executes { run(it) { p -> ArenaManager.setCorner(p, index, p.blockPosition()) } }
        .then(argument("pos", BlockPosArgument.blockPos())
            .executes { ctx -> run(ctx) { p -> ArenaManager.setCorner(p, index, BlockPosArgument.getBlockPos(ctx, "pos")) } })

    private fun help(ctx: CommandContext<CommandSourceStack>): Int {
        val lines = listOf(
            "/duel <player>" to "Challenge someone (opens the duel menu)",
            "/duel accept | decline [player]" to "Answer a duel request or team invite",
            "/duel view [player]" to "See a request's rules before answering",
            "/duel cancel" to "Withdraw your request or team invite",
            "/duel forfeit" to "Give up the current duel (in Freeplay: leave)",
            "/duel kits" to "Kit duels: queues, previews and your layouts",
            "/duel quick" to "Quick wild duel with the next player who joins",
            "/duel team [player]" to "Set up a 2v2 or 3v3",
            "/duel queue" to "Your place in the arena queue",
            "/duel spectate [player]" to "Watch a duel",
            "/duel leave" to "Stop spectating, or leave any queue",
            "/duel stats [player]" to "Tiers, wins, losses and streaks",
            "/duel top [board]" to "Leaderboards",
            "/duel spoils" to "Collect loot, wagers and moved items",
            "/duel toggle" to "Turn incoming requests on or off",
        )
        ctx.source.sendSuccess({ DuelText.prefixed(Component.literal("SMP Duels").withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD)) }, false)
        for ((command, description) in lines) {
            val typed = command.substringBefore(" <").substringBefore(" [").substringBefore(" |") + " "
            ctx.source.sendSuccess({
                Component.literal("  $command").withStyle(ChatFormatting.YELLOW).withStyle {
                    it.withClickEvent(ClickEvent.SuggestCommand(typed)).withHoverEvent(HoverEvent.ShowText(Component.literal("Click to type it")))
                }.append(Component.literal(" - $description").withStyle(ChatFormatting.GRAY))
            }, false)
        }
        return 1
    }

    /** Runs [action] for a player; the console gets an error instead of an exception. */
    private inline fun run(ctx: CommandContext<CommandSourceStack>, action: (ServerPlayer) -> Unit): Int {
        val player = ctx.source.player
        if (player == null) {
            ctx.source.sendFailure(Component.literal("Only players can use this."))
            return 0
        }
        action(player)
        return 1
    }
}
