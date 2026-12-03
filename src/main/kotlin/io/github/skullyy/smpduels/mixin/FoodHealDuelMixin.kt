package io.github.skullyy.smpduels.mixin

import io.github.skullyy.smpduels.kit.KitManager
import net.minecraft.world.entity.player.Player
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable

/** UHC-style kits (naturalRegen = false): no healing from food during the match, for those players only. */
@Mixin(Player::class)
class FoodHealDuelMixin {
    @Inject(method = ["isHurt"], at = [At("HEAD")], cancellable = true)
    private fun smpduelsNoFoodHeal(cir: CallbackInfoReturnable<Boolean>) {
        val self = (this as Any) as Player
        if (!self.level().isClientSide && KitManager.noNaturalRegen(self.uuid)) cir.returnValue = false
    }
}
