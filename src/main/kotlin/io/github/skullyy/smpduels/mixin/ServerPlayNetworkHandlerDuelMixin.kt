package io.github.skullyy.smpduels.mixin

import io.github.skullyy.smpduels.DuelCommandGate
import io.github.skullyy.smpduels.DuelSpectate
import net.minecraft.network.chat.LastSeenMessages
import net.minecraft.network.protocol.game.ServerboundChatCommandSignedPacket
import net.minecraft.network.protocol.game.ServerboundTeleportToEntityPacket
import net.minecraft.server.network.ServerGamePacketListenerImpl
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo

/** Blocks non-whitelisted commands typed by players who are in a duel (only player-typed commands, not console/functions). */
@Mixin(ServerGamePacketListenerImpl::class)
class ServerPlayNetworkHandlerDuelMixin {

    @Inject(method = ["performUnsignedChatCommand"], at = [At("HEAD")], cancellable = true)
    private fun smpduelsDuelGateUnsigned(command: String, ci: CallbackInfo) {
        val handler = (this as Any) as ServerGamePacketListenerImpl
        if (!DuelCommandGate.allows(handler.player, command)) ci.cancel()
    }

    @Inject(method = ["performSignedChatCommand"], at = [At("HEAD")], cancellable = true)
    private fun smpduelsDuelGateSigned(packet: ServerboundChatCommandSignedPacket, lastSeen: LastSeenMessages, ci: CallbackInfo) {
        val handler = (this as Any) as ServerGamePacketListenerImpl
        if (!DuelCommandGate.allows(handler.player, packet.command())) ci.cancel()
    }

    /** Duel spectators can't use the spectator menu's "teleport to player" (it would let them fly anywhere). */
    @Inject(method = ["handleTeleportToEntityPacket"], at = [At("HEAD")], cancellable = true)
    private fun smpduelsDuelSpectatorTeleport(packet: ServerboundTeleportToEntityPacket, ci: CallbackInfo) {
        val handler = (this as Any) as ServerGamePacketListenerImpl
        if (DuelSpectate.isSpectating(handler.player.uuid)) ci.cancel()
    }
}
