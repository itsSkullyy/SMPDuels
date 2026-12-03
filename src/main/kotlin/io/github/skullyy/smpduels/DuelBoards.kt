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
import net.minecraft.component.type.ProfileComponent
import net.minecraft.entity.Entity
import net.minecraft.entity.EntityType
import net.minecraft.entity.decoration.DisplayEntity
import net.minecraft.entity.decoration.MannequinEntity
import net.minecraft.network.packet.s2c.play.EntitiesDestroyS2CPacket
import net.minecraft.network.packet.s2c.play.EntityS2CPacket
import net.minecraft.network.packet.s2c.play.EntitySetHeadYawS2CPacket
import net.minecraft.network.packet.s2c.play.EntitySpawnS2CPacket
import net.minecraft.network.packet.s2c.play.EntityTrackerUpdateS2CPacket
import net.minecraft.server.MinecraftServer
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.server.world.ServerWorld
import net.minecraft.text.ClickEvent
import net.minecraft.text.HoverEvent
import net.minecraft.text.MutableText
import net.minecraft.text.Text
import net.minecraft.util.Formatting
import net.minecraft.util.math.AffineTransformation
import net.minecraft.util.math.MathHelper
import net.minecraft.util.math.Vec3d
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
 * Text displays draw upward from their position (0.25 blocks per line at scale 1), so the layout is: statues at the
 * base, their name tags up to about raise + 2.6, then the "You" line, then the board above it. Every number is
 * adjustable per board with `/duel admin board edit`.
 */
object DuelBoards {
    private lateinit var server: MinecraftServer
    private val config get() = Duels.config
    private val now get() = server.ticks
    private fun state() = DuelSavedState.get(server)

    /** Mannequin eye height, and where vanilla draws a name tag (entity height + 0.5) plus its own line. */
    private const val EYE = 1.62
    private const val NAME_TAG_TOP = 1.8 + 0.5 + 0.3

    private class Live(val data: BoardData, val world: ServerWorld) {
        val main = DisplayEntity.TextDisplayEntity(EntityType.TEXT_DISPLAY, world)
        val mine = DisplayEntity.TextDisplayEntity(EntityType.TEXT_DISPLAY, world)
        val statues = List(3) { MannequinEntity(EntityType.MANNEQUIN, world) }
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
        fun mainPos(): Vec3d = base.add(0.0, mainHeight(), 0.0)
        fun minePos(): Vec3d = base.add(0.0, youHeight(), 0.0)
        fun statuePos(i: Int): Vec3d {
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
                d.setBillboardMode(DisplayEntity.BillboardMode.CENTER)
                d.setLineWidth(300)
                d.setViewRange(2.0f)
                d.setTransformation(AffineTransformation(null, null, Vector3f(scale, scale, scale), null))
                if (data.background) {
                    d.setBackground(0x60000000)
                } else {
                    d.setBackground(0)
                    d.setDisplayFlags(DisplayEntity.TextDisplayEntity.SHADOW_FLAG)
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
        val world = server.getWorld(data.world) ?: return Duels.LOGGER.warn("Duel board {} is in a missing dimension {}", data.id, data.world.value)
        live += Live(data, world)
    }

    /** Leaderboard data changed; boards refresh within a few seconds. */
    fun markDirty() { dirty = true }

    /** A player respawned, changed dimension or left: their client dropped the entities, so send them again next time. */
    fun forget(player: ServerPlayerEntity) = live.forEach { it.viewers.remove(player.uuid); it.lastLook.remove(player.uuid) }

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

    private fun title(b: Live): MutableText =
        if (b.data.title.isBlank()) Text.literal("⚔ DUEL LEADERBOARD ⚔").formatted(Formatting.GOLD, Formatting.BOLD)
        else Text.literal(b.data.title.replace('&', '§'))

    private fun refresh(b: Live) {
        b.entries = DuelStats.board(server, b.kind)
        val rows = b.data.rows.coerceIn(3, 15)
        val text = title(b).append(Text.literal("\n" + b.kind.label).formatted(Formatting.AQUA))
        if (b.entries.isEmpty()) {
            text.append(Text.literal("\n\nNobody here yet").formatted(Formatting.GRAY))
        }
        b.entries.take(rows).forEachIndexed { i, e ->
            val color = when (i) { 0 -> Formatting.GOLD; 1 -> Formatting.WHITE; 2 -> Formatting.RED; else -> Formatting.GRAY }
            text.append(Text.literal("\n#${i + 1} ").formatted(color, Formatting.BOLD))
                .append(Text.literal(e.stats.name).formatted(Formatting.WHITE))
                .append(Text.literal("  ").formatted(Formatting.DARK_GRAY))
                .append(e.value)
        }
        text.append(Text.literal("\n/duel top for more").formatted(Formatting.DARK_GRAY))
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
                    (s as Any as MannequinAccessor).smpduelsSetProfile(ProfileComponent.ofDynamic(e.uuid))
                    s.customName = Text.literal("#${i + 1} ").formatted(Formatting.GOLD, Formatting.BOLD)
                        .append(Text.literal(e.stats.name).formatted(Formatting.WHITE)).append(Text.literal("  ")).append(e.value)
                }
            }
        }
        for (uuid in b.viewers.toList()) {
            val p = server.playerManager.getPlayer(uuid) ?: continue
            sendData(p, b.main)
            if (b.data.podium) b.statues.forEach { sendData(p, it) }
            sendMine(p, b)
        }
    }

    private fun mineText(p: ServerPlayerEntity, b: Live): Text {
        val rank = b.entries.indexOfFirst { it.uuid == p.uuid }
        return if (rank >= 0) Text.literal("You: #${rank + 1}  ").formatted(Formatting.GREEN).append(b.entries[rank].value)
        else Text.literal("You: " + DuelStats.notOnBoard(server, b.kind, p.uuid)).formatted(Formatting.GRAY)
    }

    // Statues look at players

    private fun angleByte(deg: Double): Int = MathHelper.floor(deg * 256.0 / 360.0) and 0xFF

    /** Each viewer sees the statues turn their heads (and bodies, following) toward them. */
    private fun lookAtViewers(b: Live) {
        for (uuid in b.viewers) {
            val p = server.playerManager.getPlayer(uuid) ?: continue
            val eye = p.eyePos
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
                p.networkHandler.sendPacket(EntityS2CPacket.Rotate(s.id, y.toByte(), pt.toByte(), true))
                p.networkHandler.sendPacket(EntitySetHeadYawS2CPacket(s, y.toByte()))
            }
        }
    }

    // Packets

    private fun updateViewers(b: Live) {
        val inside = config.boardViewDistance.coerceIn(8, 128).toDouble()
        val outside = inside + 16
        val center = b.minePos()
        b.viewers.removeIf { uuid -> (server.playerManager.getPlayer(uuid)?.entityWorld !== b.world).also { gone -> if (gone) b.lastLook.remove(uuid) } }
        for (p in b.world.players) {
            val d2 = p.entityPos.squaredDistanceTo(center)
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

    private fun spawn(p: ServerPlayerEntity, e: Entity, pos: Vec3d, yaw: Float) {
        e.setPosition(pos.x, pos.y, pos.z)
        p.networkHandler.sendPacket(EntitySpawnS2CPacket(e.id, e.uuid, pos.x, pos.y, pos.z, 0f, yaw, e.type, 0, Vec3d.ZERO, yaw.toDouble()))
        sendData(p, e)
    }

    private fun sendData(p: ServerPlayerEntity, e: Entity) {
        e.dataTracker.changedEntries?.let { p.networkHandler.sendPacket(EntityTrackerUpdateS2CPacket(e.id, it)) }
    }

    /** The per-viewer line: set this viewer's text on the shared entity and send its full data to them alone. */
    private fun sendMine(p: ServerPlayerEntity, b: Live) {
        b.mine.setText(mineText(p, b))
        sendData(p, b.mine)
    }

    private fun show(p: ServerPlayerEntity, b: Live) {
        spawn(p, b.main, b.mainPos(), 0f)
        spawn(p, b.mine, b.minePos(), 0f)
        sendMine(p, b)
        if (b.data.podium) b.statues.forEachIndexed { i, s -> spawn(p, s, b.statuePos(i), b.data.yaw) }
        b.lastLook.remove(p.uuid)
    }

    private fun hide(p: ServerPlayerEntity, b: Live) {
        p.networkHandler.sendPacket(EntitiesDestroyS2CPacket(*b.all().map { it.id }.toIntArray()))
    }

    private fun hideAll(b: Live) {
        for (uuid in b.viewers) server.playerManager.getPlayer(uuid)?.let { hide(it, b) }
        b.viewers.clear()
        b.lastLook.clear()
    }

    // Admin

    private fun kinds(): List<String> = BoardKind.entries.map { it.id } + "cycle"
    fun kindIds(): List<String> = kinds()
    val settingNames = listOf("height", "yougap", "spacing", "raise", "scale", "rows", "podium", "look", "background", "title")

    /** `/duel admin board place <kind> [rows]`: at the admin's feet; the statues face the way they look. */
    fun place(admin: ServerPlayerEntity, kindId: String, rows: Int) {
        val kind = kindId.lowercase()
        if (kind !in kinds()) return admin.sendMessage(DuelText.error("Unknown board. Use: ${kinds().joinToString()}"))
        val st = state()
        val id = (st.boards.maxOfOrNull { it.id } ?: 0) + 1
        val data = BoardData(id, admin.entityWorld.registryKey, admin.entityPos, admin.yaw, kind, rows.coerceIn(3, 15), true)
        st.boards += data
        st.markDirty()
        activate(data)
        dirty = true
        lastRefresh = -10_000
        admin.sendMessage(DuelText.info("Placed leaderboard #$id."))
        edit(admin, id)
    }

    private fun nearest(admin: ServerPlayerEntity): BoardData? =
        state().boards.filter { it.world == admin.entityWorld.registryKey }
            .minByOrNull { it.pos.squaredDistanceTo(admin.entityPos) }
            ?.takeIf { it.pos.squaredDistanceTo(admin.entityPos) <= 400.0 }

    private fun find(admin: ServerPlayerEntity, id: Int?): BoardData? {
        val data = if (id == null) nearest(admin) else state().boards.firstOrNull { it.id == id }
        if (data == null) admin.sendMessage(DuelText.error(if (id == null) "No leaderboard within 20 blocks. Use /duel admin board list." else "No leaderboard #$id."))
        return data
    }

    private fun replace(old: BoardData, new: BoardData?) {
        live.filter { it.data.id == old.id }.forEach { hideAll(it); live.remove(it) }
        val st = state()
        val index = st.boards.indexOfFirst { it.id == old.id }
        if (index >= 0) st.boards.removeAt(index)
        if (new != null) { st.boards.add(if (index >= 0) index else st.boards.size, new); activate(new) }
        st.markDirty()
        dirty = true
        lastRefresh = -10_000
    }

    fun remove(admin: ServerPlayerEntity, id: Int?) {
        val data = find(admin, id) ?: return
        replace(data, null)
        admin.sendMessage(DuelText.info("Removed leaderboard #${data.id}."))
    }

    fun move(admin: ServerPlayerEntity, id: Int?) {
        val data = find(admin, id) ?: return
        replace(data, data.copy(world = admin.entityWorld.registryKey, pos = admin.entityPos, yaw = admin.yaw))
        admin.sendMessage(DuelText.info("Moved leaderboard #${data.id} here (statues face the way you're looking)."))
    }

    fun togglePodium(admin: ServerPlayerEntity, id: Int?) = set(admin, id, "podium", "toggle")

    fun setRows(admin: ServerPlayerEntity, id: Int, rows: Int) = set(admin, id, "rows", rows.toString())

    /**
     * `/duel admin board set <id> <setting> <value>`. Numbers can be absolute ("3.5") or relative ("+0.1", "-0.1");
     * toggles take on/off/toggle; height takes "auto"; title takes any text ("&" colour codes) or "default".
     */
    fun set(admin: ServerPlayerEntity, id: Int?, setting: String, value: String) {
        val data = find(admin, id) ?: return
        fun num(current: Double, min: Double, max: Double): Double? {
            val v = value.trim()
            val parsed = v.toDoubleOrNull() ?: return null.also { admin.sendMessage(DuelText.error("'$v' isn't a number.")) }
            val result = if (v.startsWith("+") || (v.startsWith("-") && setting != "height")) current + parsed else parsed
            return (Math.round(result.coerceIn(min, max) * 100) / 100.0)
        }
        fun flag(current: Boolean): Boolean? = when (value.lowercase()) {
            "on", "true", "yes" -> true
            "off", "false", "no" -> false
            "toggle", "" -> !current
            else -> null.also { admin.sendMessage(DuelText.error("Use on, off or toggle.")) }
        }
        val updated = when (setting.lowercase()) {
            "height" -> if (value.equals("auto", ignoreCase = true)) data.copy(height = -1.0) else {
                // Relative changes start from wherever the text is now, even in automatic mode.
                val current = live.firstOrNull { it.data.id == data.id }?.mainHeight() ?: 3.0
                val v = value.trim()
                val parsed = v.toDoubleOrNull() ?: return admin.sendMessage(DuelText.error("'$v' isn't a number."))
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
            else -> return admin.sendMessage(DuelText.error("Unknown setting. Use: ${settingNames.joinToString()}"))
        }
        replace(data, updated)
        edit(admin, data.id)
    }

    /** `/duel admin board edit [id]`: a chat panel with clickable nudge buttons for every setting. */
    fun edit(admin: ServerPlayerEntity, id: Int?) {
        val data = find(admin, id) ?: return
        val b = live.firstOrNull { it.data.id == data.id }
        val cmd = "/duel admin board set ${data.id}"
        fun btn(label: String, run: String, hover: String, color: Formatting = Formatting.YELLOW): MutableText =
            Text.literal("[$label]").formatted(color).styled {
                it.withClickEvent(ClickEvent.RunCommand(run)).withHoverEvent(HoverEvent.ShowText(Text.literal(hover)))
            }
        fun row(label: String, value: String, setting: String, step: String, extra: MutableText? = null): Text {
            val t = Text.literal("   $label ").formatted(Formatting.GRAY)
                .append(Text.literal(value).formatted(Formatting.WHITE)).append(Text.literal("  "))
                .append(btn("−", "$cmd $setting -$step", "−$step")).append(Text.literal(" "))
                .append(btn("+", "$cmd $setting +$step", "+$step"))
            if (extra != null) t.append(Text.literal(" ")).append(extra)
            return t
        }
        fun toggle(label: String, on: Boolean, setting: String): MutableText =
            Text.literal("$label ").formatted(Formatting.GRAY)
                .append(btn(if (on) "ON" else "OFF", "$cmd $setting toggle", "Click to switch", if (on) Formatting.GREEN else Formatting.RED))

        admin.sendMessage(DuelText.prefixed(Text.literal("Leaderboard #${data.id} · ${data.kind}").formatted(Formatting.GOLD, Formatting.BOLD)
            .append(Text.literal("  (click to adjust; changes show instantly)").formatted(Formatting.DARK_GRAY))))
        val h = b?.mainHeight() ?: 0.0
        admin.sendMessage(row("Text height", "%.2f".format(h) + if (data.height < 0) " (auto)" else "", "height", "0.1",
            btn("auto", "$cmd height auto", "Just above the statues' name tags", Formatting.AQUA)))
        admin.sendMessage(row("Gap above \"You\" line", "%.2f".format(data.youGap), "yougap", "0.05"))
        admin.sendMessage(row("Text size", "%.2f".format(data.scale), "scale", "0.1"))
        admin.sendMessage(row("Rows", "${data.rows}", "rows", "1"))
        admin.sendMessage(row("Statue spacing", "%.2f".format(data.spacing), "spacing", "0.1"))
        admin.sendMessage(row("#1 raised by", "%.2f".format(data.raise), "raise", "0.1"))
        admin.sendMessage(Text.literal("   ").append(toggle("Podium", data.podium, "podium")).append(Text.literal("   "))
            .append(toggle("Statues look at players", data.look, "look")).append(Text.literal("   "))
            .append(toggle("Background", data.background, "background")))
        admin.sendMessage(Text.literal("   Title ").formatted(Formatting.GRAY)
            .append(if (data.title.isBlank()) Text.literal("default").formatted(Formatting.WHITE) else Text.literal(data.title.replace('&', '§')))
            .append(Text.literal("  "))
            .append(Text.literal("[change]").formatted(Formatting.YELLOW).styled {
                it.withClickEvent(ClickEvent.SuggestCommand("$cmd title ")).withHoverEvent(HoverEvent.ShowText(Text.literal("Type a title; & colour codes work")))
            })
            .append(Text.literal(" ")).append(btn("default", "$cmd title default", "Back to ⚔ DUEL LEADERBOARD ⚔", Formatting.AQUA)))
        admin.sendMessage(Text.literal("   ")
            .append(btn("Move here", "/duel admin board move ${data.id}", "Move it to where you stand, facing your way", Formatting.AQUA))
            .append(Text.literal(" "))
            .append(btn("Remove", "/duel admin board remove ${data.id}", "Remove this board", Formatting.RED)))
    }

    fun list(admin: ServerPlayerEntity) {
        val boards = state().boards
        if (boards.isEmpty()) return admin.sendMessage(DuelText.info("No leaderboards placed. Stand somewhere and run /duel admin board place <board>."))
        admin.sendMessage(DuelText.prefixed(Text.literal("Placed leaderboards").formatted(Formatting.GOLD, Formatting.BOLD)))
        for (b in boards) {
            val where = "%s %.0f, %.0f, %.0f".format(b.world.value.path, b.pos.x, b.pos.y, b.pos.z)
            admin.sendMessage(Text.literal("   #${b.id} ${b.kind} · ${b.rows} rows · podium ${if (b.podium) "on" else "off"} · $where  ").formatted(Formatting.GRAY)
                .append(DuelText.button("Edit", Formatting.YELLOW, "/duel admin board edit ${b.id}", "Adjust this board"))
                .append(Text.literal(" "))
                .append(DuelText.button("Remove", Formatting.RED, "/duel admin board remove ${b.id}", "Remove this board")))
        }
    }
}
