package io.github.skullyy.smpduels

import net.minecraft.SharedConstants
import net.minecraft.server.Bootstrap
import org.junit.jupiter.api.Test
import org.spongepowered.asm.mixin.MixinEnvironment

/**
 * Applies every mixin to the real game classes. A target method that was renamed or changed its parameters makes this
 * fail here, instead of crashing a server on startup.
 */
class MixinTest {
    @Test
    fun allMixinsApply() {
        SharedConstants.tryDetectVersion()
        Bootstrap.bootStrap()
        MixinEnvironment.getCurrentEnvironment().audit()
    }
}
