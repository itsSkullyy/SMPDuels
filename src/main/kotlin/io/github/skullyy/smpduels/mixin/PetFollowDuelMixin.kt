package io.github.skullyy.smpduels.mixin

import io.github.skullyy.smpduels.DuelManager
import net.minecraft.entity.passive.TameableEntity
import net.minecraft.server.network.ServerPlayerEntity
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo

/**
 * Pets don't teleport to an owner who is in a duel (a wolf following its owner would otherwise pop into the arena or
 * the wild border and fight for them). They stay where they are and catch up after the duel.
 */
@Mixin(TameableEntity::class)
class PetFollowDuelMixin {
    @Inject(method = ["tryTeleportToOwner"], at = [At("HEAD")], cancellable = true)
    private fun smpduelsNoDuelTeleport(ci: CallbackInfo) {
        val owner = ((this as Any) as TameableEntity).owner as? ServerPlayerEntity ?: return
        if (DuelManager.duelOf(owner.uuid) != null) ci.cancel()
    }
}
