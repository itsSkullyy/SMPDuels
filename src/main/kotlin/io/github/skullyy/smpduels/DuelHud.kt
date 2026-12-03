package io.github.skullyy.smpduels

import io.github.skullyy.smpduels.model.Duel
import io.github.skullyy.smpduels.model.Participant
import io.github.skullyy.smpduels.model.WinCondition
import io.netty.buffer.Unpooled
import java.util.UUID
import net.minecraft.entity.EntityType
import net.minecraft.entity.boss.BossBar
import net.minecraft.entity.boss.ServerBossBar
import net.minecraft.entity.decoration.DisplayEntity
import net.minecraft.network.PacketByteBuf
import net.minecraft.network.packet.s2c.play.EntitiesDestroyS2CPacket
import net.minecraft.network.packet.s2c.play.EntityPassengersSetS2CPacket
import net.minecraft.network.packet.s2c.play.EntitySpawnS2CPacket
import net.minecraft.network.packet.s2c.play.EntityTrackerUpdateS2CPacket
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.text.MutableText
import net.minecraft.text.Text
import net.minecraft.util.Formatting
import net.minecraft.util.math.AffineTransformation
import net.minecraft.util.math.Vec3d
import org.joml.Vector3f

/**
 * In-fight HUD for one duel:
 *  - one bossbar per duelist showing their health and pops, shown to their opponents (1v1: your opponent's bar;
 *    team duels: one bar per living opponent) and to spectators and eliminated players (every bar);
 *  - a health label above each duelist's head: red for opponents, green for teammates.
 *
 * The labels are text-display entities that only exist in packets sent to the viewers. They are never added to
 * the world, so nobody else sees them and nothing is saved. Each label is mounted on its player as a passenger so
 * the client moves it with them. Because teammates and opponents see a different colour, each viewer gets their own
 * copy of the label text.
 *
 * The client hides the nametag of any entity that has a passenger, so the label carries the player's name on its top
 * line and stands in for the nametag (for viewers outside the duel nothing changes). An invisible player's label is
 * blank, like a vanilla nametag.
 */
class DuelHud(private val duel: Duel) {

    private inner class Label(val host: UUID, val display: DisplayEntity.TextDisplayEntity) {
        /** Last text sent to each viewer. */
        val sent = HashMap<UUID, String>()
    }

    /** Bar showing each participant. */
    private val bars = HashMap<UUID, ServerBossBar>()
    private val labels = HashMap<UUID, Label>()
    private var ticks = 0

    private fun player(uuid: UUID) = DuelManager.player(uuid)
    private fun spectators() = DuelSpectate.spectatorsOf(duel)

    /** Watches everything: spectators, and duelists who are already out. */
    private fun isWatcher(uuid: UUID) = duel.get(uuid)?.eliminated ?: true

    /** Who sees [target]'s bar: their opponents still fighting, plus everyone watching. */
    private fun barViewers(target: Participant): List<ServerPlayerEntity> =
        duel.participants.filter { it.uuid != target.uuid && (it.team != target.team || it.eliminated) }.mapNotNull { player(it.uuid) } + spectators()

    /** Who sees [host]'s label: everyone in or watching the duel except the host. */
    private fun labelViewers(host: UUID): List<ServerPlayerEntity> =
        duel.participants.filter { it.uuid != host }.mapNotNull { player(it.uuid) } + spectators()

    fun start() {
        // Health display off for this duel (server setting or the duel's Rules): no bars or labels at all.
        if (!DuelBans.healthShown(duel.settings)) return
        for (part in duel.participants) {
            val player = player(part.uuid) ?: continue
            val bar = ServerBossBar(Text.empty(), BossBar.Color.GREEN, BossBar.Style.NOTCHED_10)
            bars[part.uuid] = bar
            barViewers(part).forEach(bar::addPlayer)

            val display = DisplayEntity.TextDisplayEntity(EntityType.TEXT_DISPLAY, player.entityWorld)
            display.setBillboardMode(DisplayEntity.BillboardMode.CENTER)
            display.setTransformation(AffineTransformation(Vector3f(0f, Duels.config.healthLabelOffset, 0f), null, null, null))
            labels[part.uuid] = Label(part.uuid, display)
        }
        for (label in labels.values) labelViewers(label.host).forEach { spawnLabel(label, it) }
        update(force = true)
    }

    /** Called every tick while the duel is running. Cheap: only sends packets when something changed. */
    fun tick() {
        ticks++
        update(force = false)
        // Re-attach every second: the client drops the passenger link whenever it re-tracks the player.
        if (ticks % 20 == 0) labels.values.forEach { l -> labelViewers(l.host).forEach { sendMount(l, it) } }
    }

    private fun update(force: Boolean) {
        for ((uuid, bar) in bars) {
            val part = duel.get(uuid) ?: continue
            val p = player(uuid)
            val health = p?.health ?: 0f
            val max = p?.maxHealth ?: 20f
            val pct = (health / max).coerceIn(0f, 1f)
            bar.percent = pct
            bar.color = when {
                pct > 0.5f -> BossBar.Color.GREEN
                pct > 0.25f -> BossBar.Color.YELLOW
                else -> BossBar.Color.RED
            }
            bar.name = Text.literal(part.name).formatted(Formatting.WHITE, Formatting.BOLD)
                .append(Text.literal("   "))
                .append(healthText(p))
                .append(popsText(part.pops))
        }

        for (label in labels.values) {
            val host = player(label.host) ?: continue
            val part = duel.get(label.host) ?: continue
            for (viewer in labelViewers(label.host)) {
                val ally = !isWatcher(viewer.uuid) && duel.sameTeam(viewer.uuid, label.host)
                val hidden = host.isInvisibleTo(viewer)
                val text = if (hidden) Text.empty() else labelText(host, part, ally)
                val plain = (if (hidden) "h" else if (ally) "a" else "e") + text.string
                if (!force && label.sent[viewer.uuid] == plain) continue
                label.sent[viewer.uuid] = plain
                label.display.setText(text)
                label.display.setBackground(if (hidden) 0 else DEFAULT_BACKGROUND)
                label.display.dataTracker.changedEntries?.let { viewer.networkHandler.sendPacket(EntityTrackerUpdateS2CPacket(label.display.id, it)) }
            }
        }
    }

    fun stop() {
        bars.values.forEach(ServerBossBar::clearPlayers)
        bars.clear()
        val ids = labels.values.map { it.display.id }.toIntArray()
        if (ids.isNotEmpty()) {
            val packet = EntitiesDestroyS2CPacket(*ids)
            (duel.participants.mapNotNull { player(it.uuid) } + spectators()).forEach { it.networkHandler.sendPacket(packet) }
        }
        labels.clear()
    }

    /** Team duels: [victim] is out. Their bar and label go away, and they now see every bar like a spectator. */
    fun onEliminated(victim: Participant) {
        bars.remove(victim.uuid)?.clearPlayers()
        labels.remove(victim.uuid)?.let { label ->
            val packet = EntitiesDestroyS2CPacket(label.display.id)
            (duel.participants.mapNotNull { player(it.uuid) } + spectators()).forEach { it.networkHandler.sendPacket(packet) }
        }
        val p = player(victim.uuid) ?: return
        bars.values.forEach { it.addPlayer(p) }
        // They'll now see their own teammates' labels as a watcher (neutral colour): resend.
        labels.values.forEach { it.sent.remove(victim.uuid) }
    }

    /** A spectator joined: show them every bar and label. */
    fun addSpectator(player: ServerPlayerEntity) {
        bars.values.forEach { it.addPlayer(player) }
        for (label in labels.values) {
            label.sent.remove(player.uuid)
            spawnLabel(label, player)
        }
        update(force = false)
    }

    /** A spectator left: take the bars and labels away again. */
    fun removeSpectator(player: ServerPlayerEntity) {
        bars.values.forEach { it.removePlayer(player) }
        val ids = labels.values.map { it.display.id }.toIntArray()
        if (ids.isNotEmpty()) player.networkHandler.sendPacket(EntitiesDestroyS2CPacket(*ids))
        labels.values.forEach { it.sent.remove(player.uuid) }
    }

    /** A player left mid-duel: drop their HUD so packets don't go to a closed connection. */
    fun removeViewer(player: ServerPlayerEntity) {
        bars.values.forEach { it.removePlayer(player) }
        labels.values.forEach { it.sent.remove(player.uuid) }
    }

    private fun spawnLabel(label: Label, viewer: ServerPlayerEntity) {
        val host = player(label.host) ?: return
        val d = label.display
        val pos: Vec3d = host.entityPos.add(0.0, host.height.toDouble(), 0.0)
        d.setPosition(pos.x, pos.y, pos.z)
        viewer.networkHandler.sendPacket(EntitySpawnS2CPacket(d.id, d.uuid, pos.x, pos.y, pos.z, 0f, 0f, EntityType.TEXT_DISPLAY, 0, Vec3d.ZERO, 0.0))
        d.dataTracker.changedEntries?.let { viewer.networkHandler.sendPacket(EntityTrackerUpdateS2CPacket(d.id, it)) }
        sendMount(label, viewer)
    }

    private fun sendMount(label: Label, viewer: ServerPlayerEntity) {
        val host = player(label.host) ?: return
        viewer.networkHandler.sendPacket(passengersPacket(host.id, label.display.id))
    }

    private fun labelText(player: ServerPlayerEntity, part: Participant, ally: Boolean): MutableText =
        Text.empty().append(player.displayName ?: Text.literal(part.name)).append(Text.literal("\n"))
            .append(healthText(player, if (ally) Formatting.GREEN else Formatting.RED).append(popsText(part.pops)))

    private fun healthText(player: ServerPlayerEntity?, color: Formatting = Formatting.RED): MutableText {
        val health = player?.health ?: 0f
        val text = Text.literal("❤ ${DuelText.hearts(health)}").formatted(color)
        val absorption = player?.absorptionAmount ?: 0f
        if (absorption > 0f) text.append(Text.literal(" +${DuelText.hearts(absorption)}").formatted(Formatting.GOLD))
        return text
    }

    private fun popsText(pops: Int): MutableText {
        val limit = duel.settings.winCondition.popLimit
        if (pops == 0 && limit == 0 && duel.settings.winCondition == WinCondition.DEATH) return Text.empty()
        val count = if (limit > 0) "$pops/$limit" else "$pops"
        return Text.literal("  ☠ $count").formatted(Formatting.YELLOW)
    }

    companion object {
        /** The text display's default background (the same dark box as a nametag). */
        private const val DEFAULT_BACKGROUND = 0x40000000

        /** EntityPassengersSetS2CPacket only has a constructor taking a real entity, so build it through its codec. */
        private fun passengersPacket(vehicleId: Int, vararg passengerIds: Int): EntityPassengersSetS2CPacket {
            val buf = PacketByteBuf(Unpooled.buffer())
            buf.writeVarInt(vehicleId)
            buf.writeIntArray(passengerIds)
            return EntityPassengersSetS2CPacket.CODEC.decode(buf)
        }
    }
}
