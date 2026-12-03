package io.github.skullyy.smpduels.mixin

import io.github.skullyy.smpduels.DuelManager
import io.github.skullyy.smpduels.model.DuelPhase
import io.github.skullyy.smpduels.onDropAttempt
import net.minecraft.entity.ItemEntity
import net.minecraft.entity.damage.DamageSource
import net.minecraft.entity.player.PlayerEntity
import net.minecraft.item.ItemStack
import net.minecraft.server.network.ServerPlayerEntity
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable

@Mixin(ServerPlayerEntity::class)
class ServerPlayerEntityDuelMixin {

    /**
     * Simulated death. onDeath only runs after LivingEntity.damage has already tried a totem,
     * so cancelling here never stops totems from popping (unlike Fabric's ALLOW_DEATH, which fires before the totem check).
     */
    @Inject(method = ["onDeath"], at = [At("HEAD")], cancellable = true)
    private fun smpduelsDuelDeath(source: DamageSource, ci: CallbackInfo) {
        val self = (this as Any) as ServerPlayerEntity
        if (DuelManager.interceptDeath(self, source)) ci.cancel()
    }

    /**
     * Duelists can always hurt each other during the fight, even when the server's vanilla PvP setting is off
     * (the mod decides who may hurt whom; see DuelProtection).
     */
    @Inject(method = ["shouldDamagePlayer"], at = [At("HEAD")], cancellable = true)
    private fun smpduelsDuelPvp(player: PlayerEntity, cir: CallbackInfoReturnable<Boolean>) {
        val self = (this as Any) as ServerPlayerEntity
        val duel = DuelManager.duelOf(self.uuid) ?: return
        if (duel.phase == DuelPhase.FIGHTING && duel.has(player.uuid)) cir.returnValue = true
    }

    /**
     * Inventory lock (pending challenge, wager table, Ready Up). Drops during the fight itself are allowed.
     * Q / Ctrl+Q: cancel outright and resync the slot the client already emptied.
     */
    @Inject(method = ["dropSelectedItem"], at = [At("HEAD")], cancellable = true)
    private fun smpduelsDuelDropSelected(entireStack: Boolean, ci: CallbackInfo) {
        val self = (this as Any) as ServerPlayerEntity
        if (!DuelManager.onDropAttempt(self)) return
        ci.cancel()
        self.currentScreenHandler.syncState()
    }

    /**
     * Every other player-initiated drop (dragging out of a menu, throw key inside a screen) has already removed the
     * stack by the time it reaches dropItem, so put it back in the inventory instead of dropping it.
     */
    @Inject(method = ["dropItem(Lnet/minecraft/item/ItemStack;ZZ)Lnet/minecraft/entity/ItemEntity;"], at = [At("HEAD")], cancellable = true)
    private fun smpduelsDuelDropItem(stack: ItemStack, dropAtSelf: Boolean, retainOwnership: Boolean, cir: CallbackInfoReturnable<ItemEntity?>) {
        if (!retainOwnership || stack.isEmpty) return
        val self = (this as Any) as ServerPlayerEntity
        if (!DuelManager.onDropAttempt(self)) return
        self.inventory.insertStack(stack)
        self.currentScreenHandler.syncState()
        // insertStack leaves any leftover in the stack; only a completely full inventory can leave some, which then drops normally.
        if (stack.isEmpty) cir.returnValue = null
    }
}
