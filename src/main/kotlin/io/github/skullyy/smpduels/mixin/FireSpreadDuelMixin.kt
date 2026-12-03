package io.github.skullyy.smpduels.mixin

import io.github.skullyy.smpduels.kit.KitMaps
import net.minecraft.world.level.block.FireBlock
import net.minecraft.core.BlockPos
import net.minecraft.util.RandomSource
import net.minecraft.world.level.Level
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo

/** Fire (from lava or flint and steel) can't burn kit map blocks away mid-match. It still burns players. */
@Mixin(FireBlock::class)
class FireSpreadDuelMixin {
    @Inject(method = ["checkBurnOut"], at = [At("HEAD")], cancellable = true)
    private fun smpduelsNoBurningKitMaps(world: Level, pos: BlockPos, spreadFactor: Int, random: RandomSource, currentAge: Int, ci: CallbackInfo) {
        if (world.dimension() == KitMaps.DIM) ci.cancel()
    }
}
