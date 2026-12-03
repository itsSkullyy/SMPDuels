package io.github.skullyy.smpduels.mixin

import io.github.skullyy.smpduels.DuelProtection
import net.minecraft.entity.Entity
import net.minecraft.entity.LightningEntity
import net.minecraft.entity.LivingEntity
import net.minecraft.entity.effect.StatusEffectInstance
import net.minecraft.entity.projectile.FishingBobberEntity
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.server.world.ServerWorld
import net.minecraft.world.explosion.ExplosionBehavior
import net.minecraft.world.explosion.ExplosionImpl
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
@Mixin(ExplosionImpl::class)
class ExplosionKnockbackMixin {
    @Redirect(
        method = ["damageEntities"],
        at = [At(value = "INVOKE", target = "Lnet/minecraft/world/explosion/ExplosionBehavior;getKnockbackModifier(Lnet/minecraft/entity/Entity;)F")],
    )
    private fun smpduelsKnockback(behavior: ExplosionBehavior, entity: Entity): Float {
        val original = behavior.getKnockbackModifier(entity)
        val victim = entity as? ServerPlayerEntity ?: return original
        val self = (this as Any) as ExplosionImpl
        val source = self.damageSource
        val causer = DuelProtection.responsible(source.attacker ?: self.causingEntity)
            ?: DuelProtection.respawnPointCauser(self.world, self.position, source)
        return if (DuelProtection.blocks(victim, causer)) 0f else original
    }
}

/** Fishing rods can't yank players their owner may not harm. */
@Mixin(FishingBobberEntity::class)
class FishingPullMixin {
    @Inject(method = ["pullHookedEntity"], at = [At("HEAD")], cancellable = true)
    private fun smpduelsNoPull(entity: Entity, ci: CallbackInfo) {
        val victim = entity as? ServerPlayerEntity ?: return
        val bobber = (this as Any) as FishingBobberEntity
        if (DuelProtection.blocks(victim, DuelProtection.responsible(bobber.owner))) ci.cancel()
    }
}

/** Channeling lightning summoned by a player doesn't strike players they may not harm. */
@Mixin(Entity::class)
class LightningStrikeMixin {
    @Inject(method = ["onStruckByLightning"], at = [At("HEAD")], cancellable = true)
    private fun smpduelsNoLightning(world: ServerWorld, lightning: LightningEntity, ci: CallbackInfo) {
        val victim = (this as Any) as? ServerPlayerEntity ?: return
        if (DuelProtection.blocks(victim, lightning.channeler)) ci.cancel()
    }
}

/** Harmful effects from players who may not harm the target (splash/lingering potions, tipped arrows), and banned effects in duels. */
@Mixin(LivingEntity::class)
class StatusEffectDuelMixin {
    @Inject(
        method = ["addStatusEffect(Lnet/minecraft/entity/effect/StatusEffectInstance;Lnet/minecraft/entity/Entity;)Z"],
        at = [At("HEAD")],
        cancellable = true,
    )
    private fun smpduelsBlockEffect(effect: StatusEffectInstance, source: Entity?, cir: CallbackInfoReturnable<Boolean>) {
        val self = (this as Any) as LivingEntity
        if (DuelProtection.blocksEffect(self, effect, source)) cir.returnValue = false
    }
}
