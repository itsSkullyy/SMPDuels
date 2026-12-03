package io.github.skullyy.smpduels.mixin

import net.minecraft.entity.Entity
import net.minecraft.entity.ItemEntity
import net.minecraft.entity.LazyEntityReference
import net.minecraft.entity.projectile.ProjectileEntity
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.gen.Accessor

/** Who threw a dropped item, even if they are offline (getOwner() only finds loaded entities). */
@Mixin(ItemEntity::class)
interface ItemEntityThrowerAccessor {
    @Accessor("thrower")
    fun smpduelsGetThrower(): LazyEntityReference<Entity>?
}

/** Who fired a projectile (e.g. a trident), even if they are offline. */
@Mixin(ProjectileEntity::class)
interface ProjectileOwnerAccessor {
    @Accessor("owner")
    fun smpduelsGetOwnerRef(): LazyEntityReference<Entity>?
}
