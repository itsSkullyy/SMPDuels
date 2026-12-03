package io.github.skullyy.smpduels.mixin

import net.minecraft.world.item.component.ResolvableProfile
import net.minecraft.world.entity.decoration.Mannequin
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.gen.Invoker

/** The mannequin's setters are private; placed leaderboards use them to dress the top-3 statues (packet-only). */
@Mixin(Mannequin::class)
interface MannequinAccessor {
    @Invoker("setProfile")
    fun smpduelsSetProfile(profile: ResolvableProfile)

    @Invoker("setHideDescription")
    fun smpduelsSetHideDescription(hide: Boolean)
}
