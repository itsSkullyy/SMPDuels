package io.github.skullyy.smpduels.mixin

import io.github.skullyy.smpduels.kit.KitManager
import net.minecraft.entity.player.PlayerEntity
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable

/** UHC-style kits (naturalRegen = false): no healing from food during the match, for those players only. */
@Mixin(PlayerEntity::class)
class FoodHealDuelMixin {
    @Inject(method = ["canFoodHeal"], at = [At("HEAD")], cancellable = true)
    private fun smpduelsNoFoodHeal(cir: CallbackInfoReturnable<Boolean>) {
        val self = (this as Any) as PlayerEntity
        if (!self.entityWorld.isClient && KitManager.noNaturalRegen(self.uuid)) cir.returnValue = false
    }
}
