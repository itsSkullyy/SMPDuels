package io.github.skullyy.smpduels.mixin

import io.github.skullyy.smpduels.DuelCommandGate
import io.github.skullyy.smpduels.DuelSpectate
import net.minecraft.network.message.LastSeenMessageList
import net.minecraft.network.packet.c2s.play.ChatCommandSignedC2SPacket
import net.minecraft.network.packet.c2s.play.SpectatorTeleportC2SPacket
import net.minecraft.server.network.ServerPlayNetworkHandler
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo

/** Blocks non-whitelisted commands typed by players who are in a duel (only player-typed commands, not console/functions). */
@Mixin(ServerPlayNetworkHandler::class)
class ServerPlayNetworkHandlerDuelMixin {

    @Inject(method = ["executeCommand"], at = [At("HEAD")], cancellable = true)
    private fun smpduelsDuelGateUnsigned(command: String, ci: CallbackInfo) {
        val handler = (this as Any) as ServerPlayNetworkHandler
        if (!DuelCommandGate.allows(handler.player, command)) ci.cancel()
    }

    @Inject(method = ["handleCommandExecution"], at = [At("HEAD")], cancellable = true)
    private fun smpduelsDuelGateSigned(packet: ChatCommandSignedC2SPacket, lastSeen: LastSeenMessageList, ci: CallbackInfo) {
        val handler = (this as Any) as ServerPlayNetworkHandler
        if (!DuelCommandGate.allows(handler.player, packet.command())) ci.cancel()
    }

    /** Duel spectators can't use the spectator menu's "teleport to player" (it would let them fly anywhere). */
    @Inject(method = ["onSpectatorTeleport"], at = [At("HEAD")], cancellable = true)
    private fun smpduelsDuelSpectatorTeleport(packet: SpectatorTeleportC2SPacket, ci: CallbackInfo) {
        val handler = (this as Any) as ServerPlayNetworkHandler
        if (DuelSpectate.isSpectating(handler.player.uuid)) ci.cancel()
    }
}
