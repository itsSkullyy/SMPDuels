package io.github.skullyy.smpduels

import io.github.skullyy.smpduels.DuelStats.BoardKind
import io.github.skullyy.smpduels.data.BoardData
import io.github.skullyy.smpduels.data.DuelSavedState
import io.github.skullyy.smpduels.mixin.MannequinAccessor
import java.util.UUID
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import net.minecraft.world.item.component.ResolvableProfile
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.EntityType
import net.minecraft.world.entity.EntityTypes
import net.minecraft.world.entity.Display
import net.minecraft.world.entity.decoration.Mannequin
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket
import net.minecraft.network.protocol.game.ClientboundMoveEntityPacket
import net.minecraft.network.protocol.game.ClientboundRotateHeadPacket
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerPlayer
import net.minecraft.server.level.ServerLevel
import net.minecraft.network.chat.ClickEvent
import net.minecraft.network.chat.HoverEvent
import net.minecraft.network.chat.MutableComponent
import net.minecraft.network.chat.Component
import net.minecraft.ChatFormatting
import com.mojang.math.Transformation
import net.minecraft.util.Mth
import net.minecraft.world.phys.Vec3
import org.joml.Vector3f

/**
 * Leaderboards placed in the world (`/duel admin board ...`), the way PvP servers do holograms, but with vanilla
 * display entities so players need no mods.
 *
 * Everything is **packet-only**: the entities are never added to the world, so nothing is saved in chunks and nothing
 * is left behind if the mod is removed. Each board is:
 *  - a text display with the title and the top N rows (always faces the viewer),
 *  - a second text display under it with a line only that viewer sees ("You: #23 · Tier C"),
 *  - optionally a podium of three mannequins wearing the top 3 players' skins (#2 left, #1 centre and raised, #3 right),
 *    which turn to look at each player (every player sees them looking at themselves).
 *
 * Component displays draw upward from their position (0.25 blocks per line at scale 1), so the layout is: statues at the
 * base, their name tags up to about raise + 2.6, then the "You" line, then the board above it. Every number is
 * adjustable per board with `/duel admin board edit`.
 */
object DuelBoards {
    private lateinit var server: MinecraftServer
    private val config get() = Duels.config
    private val now get() = server.tickCount
    private fun state() = DuelSavedState.get(server)

    /** Mannequin eye height, and where vanilla draws a name tag (entity height + 0.5) plus its own line. */
    private const val EYE = 1.62
    private const val NAME_TAG_TOP = 1.8 + 0.5 + 0.3

    private class Live(val data: BoardData, val world: ServerLevel) {
        val main = Display.TextDisplay(EntityTypes.TEXT_DISPLAY, world)
        val mine = Display.TextDisplay(EntityTypes.TEXT_DISPLAY, world)
        val statues = List(3) { Mannequin(EntityTypes.MANNEQUIN, world) }
        val viewers = HashSet<UUID>()
        /** Last head rotation sent to each viewer for each statue (yaw, pitch bytes), to only send changes. */
        val lastLook = HashMap<UUID, IntArray>()
        var cycleIndex = 0
        var kind: BoardKind = BoardKind.byId(data.kind) ?: BoardKind.OVERALL
        var entries: List<DuelStats.BoardEntry> = emptyList()

        val cycles get() = data.kind.equals("cycle", ignoreCase = true)
        val base get() = data.pos

        /** Bottom of the "You" line. Automatic: just above the tallest statue's name tag. */
        fun youHeight(): Double =
            if (data.height >= 0) data.height - data.youGap
            else if (data.podium) data.raise + NAME_TAG_TOP else 0.5
        fun mainHeight(): Double = if (data.height >= 0) data.height else youHeight() + data.youGap
        fun mainPos(): Vec3 = base.add(0.0, mainHeight(), 0.0)
        fun minePos(): Vec3 = base.add(0.0, youHeight(), 0.0)
        fun statuePos(i: Int): Vec3 {
            // Sideways relative to the direction the admin faced when placing the board.
            val yaw = Math.toRadians(data.yaw.toDouble())
            val rx = cos(yaw); val rz = sin(yaw)
            return when (i) {
                0 -> base.add(0.0, data.raise, 0.0)
                1 -> base.add(-rx * data.spacing, 0.0, -rz * data.spacing)
                else -> base.add(rx * data.spacing, 0.0, rz * data.spacing)
            }
        }
        fun all(): List<Entity> = if (data.podium) listOf(main, mine) + statues else listOf(main, mine)

        init {
            val scale = data.scale.coerceIn(0.25, 4.0).toFloat()
            for (d in listOf(main, mine)) {
                d.setBillboardConstraints(Display.BillboardConstraints.CENTER)
                d.setLineWidth(300)
                d.setViewRange(2.0f)
                d.setTransformation(Transformation(null, null, Vector3f(scale, scale, scale), null))
                if (data.background) {
                    d.setBackgroundColor(0x60000000)
                } else {
                    d.setBackgroundColor(0)
                    d.setFlags(Display.TextDisplay.FLAG_SHADOW)
                }
            }
            for (s in statues) {
                (s as Any as MannequinAccessor).smpduelsSetHideDescription(true)
                s.isCustomNameVisible = true
            }
        }
    }

    private val live = ArrayList<Live>()
    private var dirty = true
    private var lastRefresh = -10_000

    fun init(server: MinecraftServer) {
        this.server = server
        live.clear()
        state().boards.forEach(::activate)
        dirty = true
    }

    private fun activate(data: BoardData) {
        val world = server.getLevel(data.world) ?: return Duels.LOGGER.warn("Duel board {} is in a missing dimension {}", data.id, data.world.identifier())
        live += Live(data, world)
    }

    /** Leaderboard data changed; boards refresh within a few seconds. */
    fun markDirty() { dirty = true }

    /** A player respawned, changed dimension or left: their client dropped the entities, so send them again next time. */
    fun forget(player: ServerPlayer) = live.forEach { it.viewers.remove(player.uuid); it.lastLook.remove(player.uuid) }

    fun tick() {
        if (!this::server.isInitialized || live.isEmpty()) return
        val cycle = config.boardCycleSeconds.coerceAtLeast(3) * 20
        if (now % cycle == 0) live.filter { it.cycles }.forEach { nextCycle(it); refresh(it) }
        val due = now - lastRefresh >= config.boardRefreshSeconds.coerceAtLeast(10) * 20 || (dirty && now - lastRefresh >= 100)
        if (due) {
            lastRefresh = now
            dirty = false
            live.forEach(::refresh)
        }
        if (now % 10 == 0) live.forEach(::updateViewers)
        if (now % 2 == 0) live.filter { it.data.podium && it.data.look }.forEach(::lookAtViewers)
    }

    // Content

    private fun nextCycle(b: Live) {
        val kinds = BoardKind.entries.filter { it == BoardKind.OVERALL || DuelStats.board(server, it).isNotEmpty() }
            .filter { it != BoardKind.OPEN } // identical to Overall until kit ladders exist
        b.cycleIndex = (b.cycleIndex + 1) % kinds.size
        b.kind = kinds[b.cycleIndex]
    }

    private fun title(b: Live): MutableComponent =
        if (b.data.title.isBlank()) Component.literal("⚔ DUEL LEADERBOARD ⚔").withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD)
        else Component.literal(b.data.title.replace('&', '§'))

    private fun refresh(b: Live) {
        b.entries = DuelStats.board(server, b.kind)
        val rows = b.data.rows.coerceIn(3, 15)
        val text = title(b).append(Component.literal("\n" + b.kind.label).withStyle(ChatFormatting.AQUA))
        if (b.entries.isEmpty()) {
            text.append(Component.literal("\n\nNobody here yet").withStyle(ChatFormatting.GRAY))
        }
        b.entries.take(rows).forEachIndexed { i, e ->
            val color = when (i) { 0 -> ChatFormatting.GOLD; 1 -> ChatFormatting.WHITE; 2 -> ChatFormatting.RED; else -> ChatFormatting.GRAY }
            text.append(Component.literal("\n#${i + 1} ").withStyle(color, ChatFormatting.BOLD))
                .append(Component.literal(e.stats.name).withStyle(ChatFormatting.WHITE))
                .append(Component.literal("  ").withStyle(ChatFormatting.DARK_GRAY))
                .append(e.value)
        }
        text.append(Component.literal("\n/duel top for more").withStyle(ChatFormatting.DARK_GRAY))
        b.main.setText(text)

        if (b.data.podium) {
            b.statues.forEachIndexed { i, s ->
                val e = b.entries.getOrNull(i)
                if (e == null) {
                    s.isInvisible = true
                    s.isCustomNameVisible = false
                } else {
                    s.isInvisible = false
                    s.isCustomNameVisible = true
                    (s as Any as MannequinAccessor).smpduelsSetProfile(ResolvableProfile.createUnresolved(e.uuid))
                    s.customName = Component.literal("#${i + 1} ").withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD)
                        .append(Component.literal(e.stats.name).withStyle(ChatFormatting.WHITE)).append(Component.literal("  ")).append(e.value)
                }
            }
        }
        for (uuid in b.viewers.toList()) {
            val p = server.playerList.getPlayer(uuid) ?: continue
            sendData(p, b.main)
            if (b.data.podium) b.statues.forEach { sendData(p, it) }
            sendMine(p, b)
        }
    }

    private fun mineText(p: ServerPlayer, b: Live): Component {
        val rank = b.entries.indexOfFirst { it.uuid == p.uuid }
        return if (rank >= 0) Component.literal("You: #${rank + 1}  ").withStyle(ChatFormatting.GREEN).append(b.entries[rank].value)
        else Component.literal("You: " + DuelStats.notOnBoard(server, b.kind, p.uuid)).withStyle(ChatFormatting.GRAY)
    }

    // Statues look at players

    private fun angleByte(deg: Double): Int = Mth.floor(deg * 256.0 / 360.0) and 0xFF

    /** Each viewer sees the statues turn their heads (and bodies, following) toward them. */
    private fun lookAtViewers(b: Live) {
        for (uuid in b.viewers) {
            val p = server.playerList.getPlayer(uuid) ?: continue
            val eye = p.eyePosition
            val last = b.lastLook.getOrPut(uuid) { IntArray(6) { -1 } }
            b.statues.forEachIndexed { i, s ->
                val from = b.statuePos(i).add(0.0, EYE, 0.0)
                val dx = eye.x - from.x
                val dy = eye.y - from.y
                val dz = eye.z - from.z
                val yaw = Math.toDegrees(atan2(dz, dx)) - 90.0
                val pitch = -Math.toDegrees(atan2(dy, sqrt(dx * dx + dz * dz)))
                val y = angleByte(yaw)
                val pt = angleByte(pitch.coerceIn(-60.0, 60.0))
                if (last[i * 2] == y && last[i * 2 + 1] == pt) return@forEachIndexed
                last[i * 2] = y; last[i * 2 + 1] = pt
                p.connection.send(ClientboundMoveEntityPacket.Rot(s.id, y.toByte(), pt.toByte(), true))
                p.connection.send(ClientboundRotateHeadPacket(s, y.toByte()))
            }
        }
    }

    // Packets

    private fun updateViewers(b: Live) {
        val inside = config.boardViewDistance.coerceIn(8, 128).toDouble()
        val outside = inside + 16
        val center = b.minePos()
        b.viewers.removeIf { uuid -> (server.playerList.getPlayer(uuid)?.level() !== b.world).also { gone -> if (gone) b.lastLook.remove(uuid) } }
        for (p in b.world.players()) {
            val d2 = p.position().distanceToSqr(center)
            if (p.uuid !in b.viewers && d2 <= inside * inside) {
                b.viewers += p.uuid
                show(p, b)
            } else if (p.uuid in b.viewers && d2 > outside * outside) {
                b.viewers -= p.uuid
                b.lastLook.remove(p.uuid)
                hide(p, b)
            }
        }
    }

    private fun spawn(p: ServerPlayer, e: Entity, pos: Vec3, yaw: Float) {
        e.setPos(pos.x, pos.y, pos.z)
        p.connection.send(ClientboundAddEntityPacket(e.id, e.uuid, pos.x, pos.y, pos.z, 0f, yaw, e.type, 0, Vec3.ZERO, yaw.toDouble()))
        sendData(p, e)
    }

    private fun sendData(p: ServerPlayer, e: Entity) {
        e.entityData.nonDefaultValues?.let { p.connection.send(ClientboundSetEntityDataPacket(e.id, it)) }
    }

    /** The per-viewer line: set this viewer's text on the shared entity and send its full data to them alone. */
    private fun sendMine(p: ServerPlayer, b: Live) {
        b.mine.setText(mineText(p, b))
        sendData(p, b.mine)
    }

    private fun show(p: ServerPlayer, b: Live) {
        spawn(p, b.main, b.mainPos(), 0f)
        spawn(p, b.mine, b.minePos(), 0f)
        sendMine(p, b)
        if (b.data.podium) b.statues.forEachIndexed { i, s -> spawn(p, s, b.statuePos(i), b.data.yaw) }
        b.lastLook.remove(p.uuid)
    }

    private fun hide(p: ServerPlayer, b: Live) {
        p.connection.send(ClientboundRemoveEntitiesPacket(*b.all().map { it.id }.toIntArray()))
    }

    private fun hideAll(b: Live) {
        for (uuid in b.viewers) server.playerList.getPlayer(uuid)?.let { hide(it, b) }
        b.viewers.clear()
        b.lastLook.clear()
    }

    // Admin

    private fun kinds(): List<String> = BoardKind.entries.map { it.id } + "cycle"
    fun kindIds(): List<String> = kinds()
    val settingNames = listOf("height", "yougap", "spacing", "raise", "scale", "rows", "podium", "look", "background", "title")

    /** `/duel admin board place <kind> [rows]`: at the admin's feet; the statues face the way they look. */
    fun place(admin: ServerPlayer, kindId: String, rows: Int) {
        val kind = kindId.lowercase()
        if (kind !in kinds()) return admin.sendSystemMessage(DuelText.error("Unknown board. Use: ${kinds().joinToString()}"))
        val st = state()
        val id = (st.boards.maxOfOrNull { it.id } ?: 0) + 1
        val data = BoardData(id, admin.level().dimension(), admin.position(), admin.yRot, kind, rows.coerceIn(3, 15), true)
        st.boards += data
        st.setDirty()
        activate(data)
        dirty = true
        lastRefresh = -10_000
        admin.sendSystemMessage(DuelText.info("Placed leaderboard #$id."))
        edit(admin, id)
    }

    private fun nearest(admin: ServerPlayer): BoardData? =
        state().boards.filter { it.world == admin.level().dimension() }
            .minByOrNull { it.pos.distanceToSqr(admin.position()) }
            ?.takeIf { it.pos.distanceToSqr(admin.position()) <= 400.0 }

    private fun find(admin: ServerPlayer, id: Int?): BoardData? {
        val data = if (id == null) nearest(admin) else state().boards.firstOrNull { it.id == id }
        if (data == null) admin.sendSystemMessage(DuelText.error(if (id == null) "No leaderboard within 20 blocks. Use /duel admin board list." else "No leaderboard #$id."))
        return data
    }

    private fun replace(old: BoardData, new: BoardData?) {
        live.filter { it.data.id == old.id }.forEach { hideAll(it); live.remove(it) }
        val st = state()
        val index = st.boards.indexOfFirst { it.id == old.id }
        if (index >= 0) st.boards.removeAt(index)
        if (new != null) { st.boards.add(if (index >= 0) index else st.boards.size, new); activate(new) }
        st.setDirty()
        dirty = true
        lastRefresh = -10_000
    }

    fun remove(admin: ServerPlayer, id: Int?) {
        val data = find(admin, id) ?: return
        replace(data, null)
        admin.sendSystemMessage(DuelText.info("Removed leaderboard #${data.id}."))
    }

    fun move(admin: ServerPlayer, id: Int?) {
        val data = find(admin, id) ?: return
        replace(data, data.copy(world = admin.level().dimension(), pos = admin.position(), yaw = admin.yRot))
        admin.sendSystemMessage(DuelText.info("Moved leaderboard #${data.id} here (statues face the way you're looking)."))
    }

    fun togglePodium(admin: ServerPlayer, id: Int?) = set(admin, id, "podium", "toggle")

    fun setRows(admin: ServerPlayer, id: Int, rows: Int) = set(admin, id, "rows", rows.toString())

    /**
     * `/duel admin board set <id> <setting> <value>`. Numbers can be absolute ("3.5") or relative ("+0.1", "-0.1");
     * toggles take on/off/toggle; height takes "auto"; title takes any text ("&" colour codes) or "default".
     */
    fun set(admin: ServerPlayer, id: Int?, setting: String, value: String) {
        val data = find(admin, id) ?: return
        fun num(current: Double, min: Double, max: Double): Double? {
            val v = value.trim()
            val parsed = v.toDoubleOrNull() ?: return null.also { admin.sendSystemMessage(DuelText.error("'$v' isn't a number.")) }
            val result = if (v.startsWith("+") || (v.startsWith("-") && setting != "height")) current + parsed else parsed
            return (Math.round(result.coerceIn(min, max) * 100) / 100.0)
        }
        fun flag(current: Boolean): Boolean? = when (value.lowercase()) {
            "on", "true", "yes" -> true
            "off", "false", "no" -> false
            "toggle", "" -> !current
            else -> null.also { admin.sendSystemMessage(DuelText.error("Use on, off or toggle.")) }
        }
        val updated = when (setting.lowercase()) {
            "height" -> if (value.equals("auto", ignoreCase = true)) data.copy(height = -1.0) else {
                // Relative changes start from wherever the text is now, even in automatic mode.
                val current = live.firstOrNull { it.data.id == data.id }?.mainHeight() ?: 3.0
                val v = value.trim()
                val parsed = v.toDoubleOrNull() ?: return admin.sendSystemMessage(DuelText.error("'$v' isn't a number."))
                val h = if (v.startsWith("+") || v.startsWith("-")) current + parsed else parsed
                data.copy(height = Math.round(h.coerceIn(0.0, 20.0) * 100) / 100.0)
            }
            "yougap" -> data.copy(youGap = num(data.youGap, 0.0, 3.0) ?: return)
            "spacing" -> data.copy(spacing = num(data.spacing, 0.5, 5.0) ?: return)
            "raise" -> data.copy(raise = num(data.raise, 0.0, 3.0) ?: return)
            "scale" -> data.copy(scale = num(data.scale, 0.25, 4.0) ?: return)
            "rows" -> data.copy(rows = (num(data.rows.toDouble(), 3.0, 15.0) ?: return).toInt())
            "podium" -> data.copy(podium = flag(data.podium) ?: return)
            "look" -> data.copy(look = flag(data.look) ?: return)
            "background" -> data.copy(background = flag(data.background) ?: return)
            "title" -> data.copy(title = if (value.equals("default", ignoreCase = true)) "" else value.take(80))
            else -> return admin.sendSystemMessage(DuelText.error("Unknown setting. Use: ${settingNames.joinToString()}"))
        }
        replace(data, updated)
        edit(admin, data.id)
    }

    /** `/duel admin board edit [id]`: a chat panel with clickable nudge buttons for every setting. */
    fun edit(admin: ServerPlayer, id: Int?) {
        val data = find(admin, id) ?: return
        val b = live.firstOrNull { it.data.id == data.id }
        val cmd = "/duel admin board set ${data.id}"
        fun btn(label: String, run: String, hover: String, color: ChatFormatting = ChatFormatting.YELLOW): MutableComponent =
            Component.literal("[$label]").withStyle(color).withStyle {
                it.withClickEvent(ClickEvent.RunCommand(run)).withHoverEvent(HoverEvent.ShowText(Component.literal(hover)))
            }
        fun row(label: String, value: String, setting: String, step: String, extra: MutableComponent? = null): Component {
            val t = Component.literal("   $label ").withStyle(ChatFormatting.GRAY)
                .append(Component.literal(value).withStyle(ChatFormatting.WHITE)).append(Component.literal("  "))
                .append(btn("−", "$cmd $setting -$step", "−$step")).append(Component.literal(" "))
                .append(btn("+", "$cmd $setting +$step", "+$step"))
            if (extra != null) t.append(Component.literal(" ")).append(extra)
            return t
        }
        fun toggle(label: String, on: Boolean, setting: String): MutableComponent =
            Component.literal("$label ").withStyle(ChatFormatting.GRAY)
                .append(btn(if (on) "ON" else "OFF", "$cmd $setting toggle", "Click to switch", if (on) ChatFormatting.GREEN else ChatFormatting.RED))

        admin.sendSystemMessage(DuelText.prefixed(Component.literal("Leaderboard #${data.id} · ${data.kind}").withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD)
            .append(Component.literal("  (click to adjust; changes show instantly)").withStyle(ChatFormatting.DARK_GRAY))))
        val h = b?.mainHeight() ?: 0.0
        admin.sendSystemMessage(row("Text height", "%.2f".format(h) + if (data.height < 0) " (auto)" else "", "height", "0.1",
            btn("auto", "$cmd height auto", "Just above the statues' name tags", ChatFormatting.AQUA)))
        admin.sendSystemMessage(row("Gap above \"You\" line", "%.2f".format(data.youGap), "yougap", "0.05"))
        admin.sendSystemMessage(row("Text size", "%.2f".format(data.scale), "scale", "0.1"))
        admin.sendSystemMessage(row("Rows", "${data.rows}", "rows", "1"))
        admin.sendSystemMessage(row("Statue spacing", "%.2f".format(data.spacing), "spacing", "0.1"))
        admin.sendSystemMessage(row("#1 raised by", "%.2f".format(data.raise), "raise", "0.1"))
        admin.sendSystemMessage(Component.literal("   ").append(toggle("Podium", data.podium, "podium")).append(Component.literal("   "))
            .append(toggle("Statues look at players", data.look, "look")).append(Component.literal("   "))
            .append(toggle("Background", data.background, "background")))
        admin.sendSystemMessage(Component.literal("   Title ").withStyle(ChatFormatting.GRAY)
            .append(if (data.title.isBlank()) Component.literal("default").withStyle(ChatFormatting.WHITE) else Component.literal(data.title.replace('&', '§')))
            .append(Component.literal("  "))
            .append(Component.literal("[change]").withStyle(ChatFormatting.YELLOW).withStyle {
                it.withClickEvent(ClickEvent.SuggestCommand("$cmd title ")).withHoverEvent(HoverEvent.ShowText(Component.literal("Type a title; & colour codes work")))
            })
            .append(Component.literal(" ")).append(btn("default", "$cmd title default", "Back to ⚔ DUEL LEADERBOARD ⚔", ChatFormatting.AQUA)))
        admin.sendSystemMessage(Component.literal("   ")
            .append(btn("Move here", "/duel admin board move ${data.id}", "Move it to where you stand, facing your way", ChatFormatting.AQUA))
            .append(Component.literal(" "))
            .append(btn("Remove", "/duel admin board remove ${data.id}", "Remove this board", ChatFormatting.RED)))
    }

    fun list(admin: ServerPlayer) {
        val boards = state().boards
        if (boards.isEmpty()) return admin.sendSystemMessage(DuelText.info("No leaderboards placed. Stand somewhere and run /duel admin board place <board>."))
        admin.sendSystemMessage(DuelText.prefixed(Component.literal("Placed leaderboards").withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD)))
        for (b in boards) {
            val where = "%s %.0f, %.0f, %.0f".format(b.world.identifier().path, b.pos.x, b.pos.y, b.pos.z)
            admin.sendSystemMessage(Component.literal("   #${b.id} ${b.kind} · ${b.rows} rows · podium ${if (b.podium) "on" else "off"} · $where  ").withStyle(ChatFormatting.GRAY)
                .append(DuelText.button("Edit", ChatFormatting.YELLOW, "/duel admin board edit ${b.id}", "Adjust this board"))
                .append(Component.literal(" "))
                .append(DuelText.button("Remove", ChatFormatting.RED, "/duel admin board remove ${b.id}", "Remove this board")))
        }
    }
}
