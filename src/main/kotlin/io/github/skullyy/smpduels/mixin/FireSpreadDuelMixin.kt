package io.github.skullyy.smpduels.mixin

import io.github.skullyy.smpduels.kit.KitMaps
import net.minecraft.block.FireBlock
import net.minecraft.util.math.BlockPos
import net.minecraft.util.math.random.Random
import net.minecraft.world.World
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo

/** Fire (from lava or flint and steel) can't burn kit map blocks away mid-match. It still burns players. */
@Mixin(FireBlock::class)
class FireSpreadDuelMixin {
    @Inject(method = ["trySpreadingFire"], at = [At("HEAD")], cancellable = true)
    private fun smpduelsNoBurningKitMaps(world: World, pos: BlockPos, spreadFactor: Int, random: Random, currentAge: Int, ci: CallbackInfo) {
        if (world.registryKey == KitMaps.DIM) ci.cancel()
    }
}
