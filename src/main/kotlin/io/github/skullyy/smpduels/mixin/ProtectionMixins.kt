package io.github.skullyy.smpduels.mixin

import io.github.skullyy.smpduels.DuelProtection
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.LightningBolt
import net.minecraft.world.entity.LivingEntity
import net.minecraft.world.effect.MobEffectInstance
import net.minecraft.world.entity.projectile.FishingHook
import net.minecraft.server.level.ServerPlayer
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.ExplosionDamageCalculator
import net.minecraft.world.level.ServerExplosion
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.Redirect
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable

/**
 * Explosion knockback is applied even when the damage is cancelled (wind charges do no damage at all), so it's
 * zeroed separately for players who may not be harmed by whoever caused the explosion (see [DuelProtection.blocks]).
 */
@Mixin(ServerExplosion::class)
class ExplosionKnockbackMixin {
    @Redirect(
        method = ["hurtEntities"],
        at = [At(value = "INVOKE", target = "Lnet/minecraft/world/level/ExplosionDamageCalculator;getKnockbackMultiplier(Lnet/minecraft/world/entity/Entity;)F")],
    )
    private fun smpduelsKnockback(behavior: ExplosionDamageCalculator, entity: Entity): Float {
        val original = behavior.getKnockbackMultiplier(entity)
        val victim = entity as? ServerPlayer ?: return original
        val self = (this as Any) as ServerExplosion
        val source = self.damageSource
        val causer = DuelProtection.responsible(source.entity ?: self.indirectSourceEntity)
            ?: DuelProtection.respawnPointCauser(self.level(), self.center(), source)
        return if (DuelProtection.blocks(victim, causer)) 0f else original
    }
}

/** Fishing rods can't yank players their owner may not harm. */
@Mixin(FishingHook::class)
class FishingPullMixin {
    @Inject(method = ["pullEntity"], at = [At("HEAD")], cancellable = true)
    private fun smpduelsNoPull(entity: Entity, ci: CallbackInfo) {
        val victim = entity as? ServerPlayer ?: return
        val bobber = (this as Any) as FishingHook
        if (DuelProtection.blocks(victim, DuelProtection.responsible(bobber.owner))) ci.cancel()
    }
}

/** Channeling lightning summoned by a player doesn't strike players they may not harm. */
@Mixin(Entity::class)
class LightningStrikeMixin {
    @Inject(method = ["thunderHit"], at = [At("HEAD")], cancellable = true)
    private fun smpduelsNoLightning(world: ServerLevel, lightning: LightningBolt, ci: CallbackInfo) {
        val victim = (this as Any) as? ServerPlayer ?: return
        if (DuelProtection.blocks(victim, lightning.cause)) ci.cancel()
    }
}

/** Harmful effects from players who may not harm the target (splash/lingering potions, tipped arrows), and banned effects in duels. */
@Mixin(LivingEntity::class)
class StatusEffectDuelMixin {
    @Inject(
        method = ["addEffect(Lnet/minecraft/world/effect/MobEffectInstance;Lnet/minecraft/world/entity/Entity;)Z"],
        at = [At("HEAD")],
        cancellable = true,
    )
    private fun smpduelsBlockEffect(effect: MobEffectInstance, source: Entity?, cir: CallbackInfoReturnable<Boolean>) {
        val self = (this as Any) as LivingEntity
        if (DuelProtection.blocksEffect(self, effect, source)) cir.returnValue = false
    }
}
