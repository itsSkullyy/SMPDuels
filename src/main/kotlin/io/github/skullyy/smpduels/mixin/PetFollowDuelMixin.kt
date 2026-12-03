package io.github.skullyy.smpduels.mixin

import io.github.skullyy.smpduels.DuelManager
import net.minecraft.world.entity.TamableAnimal
import net.minecraft.server.level.ServerPlayer
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo

/**
 * Pets don't teleport to an owner who is in a duel (a wolf following its owner would otherwise pop into the arena or
 * the wild border and fight for them). They stay where they are and catch up after the duel.
 */
@Mixin(TamableAnimal::class)
class PetFollowDuelMixin {
    @Inject(method = ["tryToTeleportToOwner"], at = [At("HEAD")], cancellable = true)
    private fun smpduelsNoDuelTeleport(ci: CallbackInfo) {
        val owner = ((this as Any) as TamableAnimal).owner as? ServerPlayer ?: return
        if (DuelManager.duelOf(owner.uuid) != null) ci.cancel()
    }
}
