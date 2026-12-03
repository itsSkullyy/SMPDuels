package io.github.skullyy.smpduels

import io.github.skullyy.smpduels.model.Duel
import io.github.skullyy.smpduels.model.Participant
import io.github.skullyy.smpduels.model.WinCondition
import io.netty.buffer.Unpooled
import java.util.UUID
import net.minecraft.world.entity.EntityType
import net.minecraft.world.entity.EntityTypes
import net.minecraft.world.BossEvent
import net.minecraft.server.level.ServerBossEvent
import net.minecraft.world.entity.Display
import net.minecraft.network.FriendlyByteBuf
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket
import net.minecraft.network.protocol.game.ClientboundSetPassengersPacket
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket
import net.minecraft.server.level.ServerPlayer
import net.minecraft.network.chat.MutableComponent
import net.minecraft.network.chat.Component
import net.minecraft.ChatFormatting
import com.mojang.math.Transformation
import net.minecraft.world.phys.Vec3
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

    private inner class Label(val host: UUID, val display: Display.TextDisplay) {
        /** Last text sent to each viewer. */
        val sent = HashMap<UUID, String>()
    }

    /** Bar showing each participant. */
    private val bars = HashMap<UUID, ServerBossEvent>()
    private val labels = HashMap<UUID, Label>()
    private var ticks = 0

    private fun player(uuid: UUID) = DuelManager.player(uuid)
    private fun spectators() = DuelSpectate.spectatorsOf(duel)

    /** Watches everything: spectators, and duelists who are already out. */
    private fun isWatcher(uuid: UUID) = duel.get(uuid)?.eliminated ?: true

    /** Who sees [target]'s bar: their opponents still fighting, plus everyone watching. */
    private fun barViewers(target: Participant): List<ServerPlayer> =
        duel.participants.filter { it.uuid != target.uuid && (it.team != target.team || it.eliminated) }.mapNotNull { player(it.uuid) } + spectators()

    /** Who sees [host]'s label: everyone in or watching the duel except the host. */
    private fun labelViewers(host: UUID): List<ServerPlayer> =
        duel.participants.filter { it.uuid != host }.mapNotNull { player(it.uuid) } + spectators()

    fun start() {
        // Health display off for this duel (server setting or the duel's Rules): no bars or labels at all.
        if (!DuelBans.healthShown(duel.settings)) return
        for (part in duel.participants) {
            val player = player(part.uuid) ?: continue
            val bar = ServerBossEvent(UUID.randomUUID(), Component.empty(), BossEvent.BossBarColor.GREEN, BossEvent.BossBarOverlay.NOTCHED_10)
            bars[part.uuid] = bar
            barViewers(part).forEach(bar::addPlayer)

            val display = Display.TextDisplay(EntityTypes.TEXT_DISPLAY, player.level())
            display.setBillboardConstraints(Display.BillboardConstraints.CENTER)
            display.setTransformation(Transformation(Vector3f(0f, Duels.config.healthLabelOffset, 0f), null, null, null))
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
            bar.progress = pct
            bar.color = when {
                pct > 0.5f -> BossEvent.BossBarColor.GREEN
                pct > 0.25f -> BossEvent.BossBarColor.YELLOW
                else -> BossEvent.BossBarColor.RED
            }
            bar.name = Component.literal(part.name).withStyle(ChatFormatting.WHITE, ChatFormatting.BOLD)
                .append(Component.literal("   "))
                .append(healthText(p))
                .append(popsText(part.pops))
        }

        for (label in labels.values) {
            val host = player(label.host) ?: continue
            val part = duel.get(label.host) ?: continue
            for (viewer in labelViewers(label.host)) {
                val ally = !isWatcher(viewer.uuid) && duel.sameTeam(viewer.uuid, label.host)
                val hidden = host.isInvisibleTo(viewer)
                val text = if (hidden) Component.empty() else labelText(host, part, ally)
                val plain = (if (hidden) "h" else if (ally) "a" else "e") + text.string
                if (!force && label.sent[viewer.uuid] == plain) continue
                label.sent[viewer.uuid] = plain
                label.display.setText(text)
                label.display.setBackgroundColor(if (hidden) 0 else DEFAULT_BACKGROUND)
                label.display.entityData.nonDefaultValues?.let { viewer.connection.send(ClientboundSetEntityDataPacket(label.display.id, it)) }
            }
        }
    }

    fun stop() {
        bars.values.forEach(ServerBossEvent::removeAllPlayers)
        bars.clear()
        val ids = labels.values.map { it.display.id }.toIntArray()
        if (ids.isNotEmpty()) {
            val packet = ClientboundRemoveEntitiesPacket(*ids)
            (duel.participants.mapNotNull { player(it.uuid) } + spectators()).forEach { it.connection.send(packet) }
        }
        labels.clear()
    }

    /** Team duels: [victim] is out. Their bar and label go away, and they now see every bar like a spectator. */
    fun onEliminated(victim: Participant) {
        bars.remove(victim.uuid)?.removeAllPlayers()
        labels.remove(victim.uuid)?.let { label ->
            val packet = ClientboundRemoveEntitiesPacket(label.display.id)
            (duel.participants.mapNotNull { player(it.uuid) } + spectators()).forEach { it.connection.send(packet) }
        }
        val p = player(victim.uuid) ?: return
        bars.values.forEach { it.addPlayer(p) }
        // They'll now see their own teammates' labels as a watcher (neutral colour): resend.
        labels.values.forEach { it.sent.remove(victim.uuid) }
    }

    /** A spectator joined: show them every bar and label. */
    fun addSpectator(player: ServerPlayer) {
        bars.values.forEach { it.addPlayer(player) }
        for (label in labels.values) {
            label.sent.remove(player.uuid)
            spawnLabel(label, player)
        }
        update(force = false)
    }

    /** A spectator left: take the bars and labels away again. */
    fun removeSpectator(player: ServerPlayer) {
        bars.values.forEach { it.removePlayer(player) }
        val ids = labels.values.map { it.display.id }.toIntArray()
        if (ids.isNotEmpty()) player.connection.send(ClientboundRemoveEntitiesPacket(*ids))
        labels.values.forEach { it.sent.remove(player.uuid) }
    }

    /** A player left mid-duel: drop their HUD so packets don't go to a closed connection. */
    fun removeViewer(player: ServerPlayer) {
        bars.values.forEach { it.removePlayer(player) }
        labels.values.forEach { it.sent.remove(player.uuid) }
    }

    private fun spawnLabel(label: Label, viewer: ServerPlayer) {
        val host = player(label.host) ?: return
        val d = label.display
        val pos: Vec3 = host.position().add(0.0, host.bbHeight.toDouble(), 0.0)
        d.setPos(pos.x, pos.y, pos.z)
        viewer.connection.send(ClientboundAddEntityPacket(d.id, d.uuid, pos.x, pos.y, pos.z, 0f, 0f, EntityTypes.TEXT_DISPLAY, 0, Vec3.ZERO, 0.0))
        d.entityData.nonDefaultValues?.let { viewer.connection.send(ClientboundSetEntityDataPacket(d.id, it)) }
        sendMount(label, viewer)
    }

    private fun sendMount(label: Label, viewer: ServerPlayer) {
        val host = player(label.host) ?: return
        viewer.connection.send(passengersPacket(host.id, label.display.id))
    }

    private fun labelText(player: ServerPlayer, part: Participant, ally: Boolean): MutableComponent =
        Component.empty().append(player.displayName ?: Component.literal(part.name)).append(Component.literal("\n"))
            .append(healthText(player, if (ally) ChatFormatting.GREEN else ChatFormatting.RED).append(popsText(part.pops)))

    private fun healthText(player: ServerPlayer?, color: ChatFormatting = ChatFormatting.RED): MutableComponent {
        val health = player?.health ?: 0f
        val text = Component.literal("❤ ${DuelText.hearts(health)}").withStyle(color)
        val absorption = player?.absorptionAmount ?: 0f
        if (absorption > 0f) text.append(Component.literal(" +${DuelText.hearts(absorption)}").withStyle(ChatFormatting.GOLD))
        return text
    }

    private fun popsText(pops: Int): MutableComponent {
        val limit = duel.settings.winCondition.popLimit
        if (pops == 0 && limit == 0 && duel.settings.winCondition == WinCondition.DEATH) return Component.empty()
        val count = if (limit > 0) "$pops/$limit" else "$pops"
        return Component.literal("  ☠ $count").withStyle(ChatFormatting.YELLOW)
    }

    companion object {
        /** The text display's default background (the same dark box as a nametag). */
        private const val DEFAULT_BACKGROUND = 0x40000000

        /** ClientboundSetPassengersPacket only has a constructor taking a real entity, so build it through its codec. */
        private fun passengersPacket(vehicleId: Int, vararg passengerIds: Int): ClientboundSetPassengersPacket {
            val buf = FriendlyByteBuf(Unpooled.buffer())
            buf.writeVarInt(vehicleId)
            buf.writeVarIntArray(passengerIds)
            return ClientboundSetPassengersPacket.STREAM_CODEC.decode(buf)
        }
    }
}
