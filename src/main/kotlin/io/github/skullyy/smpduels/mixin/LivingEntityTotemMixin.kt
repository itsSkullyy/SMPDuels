package io.github.skullyy.smpduels.mixin

import io.github.skullyy.smpduels.DuelManager
import net.minecraft.world.entity.LivingEntity
import net.minecraft.world.damagesource.DamageSource
import net.minecraft.server.level.ServerPlayer
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable

/** Counts totem pops for duels. tryUseDeathProtector returns true when a totem (or any death-protection item) saved the entity. */
@Mixin(LivingEntity::class)
class LivingEntityTotemMixin {
    /** A totem that's banned in the duel doesn't save anyone (it could be pulled out of a restock box mid-fight). */
    @Inject(method = ["checkTotemDeathProtection"], at = [At("HEAD")], cancellable = true)
    private fun smpduelsDuelBannedTotem(source: DamageSource, cir: CallbackInfoReturnable<Boolean>) {
        val self = (this as Any) as? ServerPlayer ?: return
        if (DuelManager.deathProtectorBanned(self)) cir.returnValue = false
    }

    @Inject(method = ["checkTotemDeathProtection"], at = [At("RETURN")])
    private fun smpduelsDuelTotemPop(source: DamageSource, cir: CallbackInfoReturnable<Boolean>) {
        if (!cir.returnValue) return
        val self = (this as Any) as? ServerPlayer ?: return
        DuelManager.onTotemPop(self)
    }
}
