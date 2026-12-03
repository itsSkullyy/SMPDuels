package io.github.skullyy.smpduels.mixin

import io.github.skullyy.smpduels.DuelManager
import io.github.skullyy.smpduels.arena.ArenaManager
import io.github.skullyy.smpduels.blocksPickup
import io.github.skullyy.smpduels.wild.WildManager
import net.minecraft.world.entity.item.ItemEntity
import net.minecraft.world.entity.player.Player
import net.minecraft.world.entity.projectile.arrow.AbstractArrow
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo

/**
 * Inventory lock: players setting up a duel can't pick up dropped items.
 * Arena: during a fight, block drops can't be picked up (the reset puts the blocks back).
 */
@Mixin(ItemEntity::class)
class ItemPickupDuelMixin {
    @Inject(method = ["playerTouch"], at = [At("HEAD")], cancellable = true)
    private fun smpduelsDuelBlockPickup(player: Player, ci: CallbackInfo) {
        val item = (this as Any) as ItemEntity
        if (DuelManager.blocksPickup(player) || ArenaManager.blocksPickup(player, item) || WildManager.blocksPickup(player, item)) ci.cancel()
    }
}

/** Inventory lock: ...or arrows / tridents stuck in the ground. */
@Mixin(AbstractArrow::class)
class ProjectilePickupDuelMixin {
    @Inject(method = ["playerTouch"], at = [At("HEAD")], cancellable = true)
    private fun smpduelsDuelBlockProjectilePickup(player: Player, ci: CallbackInfo) {
        if (DuelManager.blocksPickup(player)) ci.cancel()
    }
}
