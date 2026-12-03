package io.github.skullyy.smpduels.mixin

import net.minecraft.component.type.ProfileComponent
import net.minecraft.entity.decoration.MannequinEntity
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.gen.Invoker

/** The mannequin's setters are private; placed leaderboards use them to dress the top-3 statues (packet-only). */
@Mixin(MannequinEntity::class)
interface MannequinAccessor {
    @Invoker("setMannequinProfile")
    fun smpduelsSetProfile(profile: ProfileComponent)

    @Invoker("setHideDescription")
    fun smpduelsSetHideDescription(hide: Boolean)
}
