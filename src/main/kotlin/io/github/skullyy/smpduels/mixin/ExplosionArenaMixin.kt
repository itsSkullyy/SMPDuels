package io.github.skullyy.smpduels.mixin

import io.github.skullyy.smpduels.arena.ArenaManager
import io.github.skullyy.smpduels.wild.WildManager
import net.minecraft.core.BlockPos
import net.minecraft.world.level.ServerExplosion
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo

/**
 * Arena blocks can't be blown up unless a duel is being fought in it. Otherwise a creeper or TNT outside a duel could
 * break arena blocks, someone picks up the drops, and the next reset puts the blocks back (a dupe).
 */
@Mixin(ServerExplosion::class)
class ExplosionArenaMixin {
    @Inject(method = ["interactWithBlocks"], at = [At("HEAD")])
    private fun smpduelsProtectArena(positions: MutableList<BlockPos>, ci: CallbackInfo) {
        val self = (this as Any) as ServerExplosion
        val world = self.level()
        val center = self.center()
        positions.removeIf { ArenaManager.isExplosionProtected(world, it) || WildManager.isExplosionBlocked(world, center, it) }
    }
}
