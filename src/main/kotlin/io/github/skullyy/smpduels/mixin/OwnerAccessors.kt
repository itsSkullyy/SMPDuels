package io.github.skullyy.smpduels.mixin

import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.item.ItemEntity
import net.minecraft.world.entity.EntityReference
import net.minecraft.world.entity.projectile.Projectile
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.gen.Accessor

/** Who threw a dropped item, even if they are offline (getOwner() only finds loaded entities). */
@Mixin(ItemEntity::class)
interface ItemEntityThrowerAccessor {
    @Accessor("thrower")
    fun smpduelsGetThrower(): EntityReference<Entity>?
}

/** Who fired a projectile (e.g. a trident), even if they are offline. */
@Mixin(Projectile::class)
interface ProjectileOwnerAccessor {
    @Accessor("owner")
    fun smpduelsGetOwnerRef(): EntityReference<Entity>?
}
