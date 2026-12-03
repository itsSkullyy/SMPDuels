package io.github.skullyy.smpduels.mixin

import io.github.skullyy.smpduels.DuelManager
import net.minecraft.entity.LivingEntity
import net.minecraft.server.network.ServerPlayerEntity
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo

/** Team duels count the golden apples each player eats, so a kill can refund a share of them. */
@Mixin(LivingEntity::class)
class ConsumeDuelMixin {
    @Inject(method = ["consumeItem"], at = [At("HEAD")])
    private fun smpduelsDuelConsume(ci: CallbackInfo) {
        val self = (this as Any) as? ServerPlayerEntity ?: return
        if (!self.isUsingItem) return
        DuelManager.onConsume(self, self.activeItem)
    }
}
