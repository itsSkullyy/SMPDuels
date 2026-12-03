package io.github.skullyy.smpduels

import io.github.skullyy.smpduels.arena.ArenaManager
import io.github.skullyy.smpduels.kit.KitMaps
import io.github.skullyy.smpduels.model.DuelPhase
import io.github.skullyy.smpduels.wild.WildManager
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents
import net.fabricmc.fabric.api.event.player.AttackEntityCallback
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents
import net.fabricmc.fabric.api.event.player.UseBlockCallback
import net.fabricmc.fabric.api.event.player.UseEntityCallback
import net.fabricmc.fabric.api.event.player.UseItemCallback
import net.minecraft.block.BedBlock
import net.minecraft.block.BlockEntityProvider
import net.minecraft.block.EnderChestBlock
import net.minecraft.block.RespawnAnchorBlock
import net.minecraft.entity.Entity
import net.minecraft.entity.Tameable
import net.minecraft.entity.damage.DamageSource
import net.minecraft.entity.mob.Monster
import net.minecraft.entity.player.PlayerEntity
import net.minecraft.inventory.Inventory
import net.minecraft.item.BlockItem
import net.minecraft.item.BucketItem
import net.minecraft.item.ItemStack
import net.minecraft.item.Items
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.util.ActionResult
import net.minecraft.util.hit.BlockHitResult
import net.minecraft.util.hit.HitResult

/**
 * Everything a duelist is or isn't allowed to do, plus keeping outsiders out of the fight.
 * No kit restrictions: any item can be used, and items can be dropped. Containers and the ender chest
 * stay blocked so gear can't be stashed mid-fight, except boxes placed under the Restocks rule (see DuelRestocks).
 */
object DuelRules {

    fun register() {
        ServerLivingEntityEvents.ALLOW_DAMAGE.register { entity, source, _ -> allowDamage(entity, source) }
        ServerLivingEntityEvents.AFTER_DAMAGE.register { entity, source, _, taken, _ ->
            val victim = entity as? ServerPlayerEntity ?: return@register
            val attacker = responsiblePlayer(source.attacker)
            if (attacker != null && attacker.uuid != victim.uuid) {
                DuelManager.recordHit(attacker.uuid, victim.uuid, taken)
                DuelManager.tagCombat(attacker.uuid)
                DuelManager.tagCombat(victim.uuid)
            } else if (source.attacker is Monster) {
                DuelManager.tagCombat(victim.uuid)
            }
        }

        UseBlockCallback.EVENT.register { player, world, hand, hit ->
            // Arena protection: outsiders can't build in it or open its containers; duelists can't build outside it.
            if (player is ServerPlayerEntity) {
                val stack = player.getStackInHand(hand)
                WildManager.bannedItemError(player, stack)?.let { actionBar(player, it); return@register ActionResult.FAIL }
                bannedInDuel(player, stack)?.let { actionBar(player, it); return@register ActionResult.FAIL }
                val block = world.getBlockState(hit.blockPos).block
                if (block is RespawnAnchorBlock || block is BedBlock) DuelProtection.recordRespawnPointUse(player, hit.blockPos)
                if (stack.isOf(Items.FLINT_AND_STEEL) || stack.isOf(Items.FIRE_CHARGE)) {
                    DuelProtection.fireError(player, hit.blockPos.offset(hit.side))?.let { actionBar(player, it); return@register ActionResult.FAIL }
                }
                if (stack.item is BlockItem) {
                    val placeAt = if (world.getBlockState(hit.blockPos).isReplaceable) hit.blockPos else hit.blockPos.offset(hit.side)
                    (ArenaManager.editError(player, world, placeAt) ?: WildManager.editError(player, world, placeAt)
                        ?: KitMaps.editError(player, world, placeAt))
                        ?.let { actionBar(player, it); return@register ActionResult.FAIL }
                }
                val ownRestock = DuelManager.duelOf(player.uuid)?.let { DuelRestocks.at(it, world, hit.blockPos) } != null
                if (!player.isCreative && !ownRestock && ArenaManager.inRegion(world, hit.blockPos) &&
                    (world.getBlockEntity(hit.blockPos) is Inventory || world.getBlockState(hit.blockPos).block is EnderChestBlock)) {
                    actionBar(player, "Containers in the duel arena can't be used.")
                    return@register ActionResult.FAIL
                }
            }
            if (player is ServerPlayerEntity && DuelManager.inventoryLock(player.uuid) != null) {
                val pos = hit.blockPos
                val placing = (player.getStackInHand(hand).item as? BlockItem)?.block
                if (world.getBlockEntity(pos) is Inventory || world.getBlockState(pos).block is EnderChestBlock) {
                    DuelManager.lockNotice(player, "Can't open containers")
                    return@register ActionResult.FAIL
                }
                if (placing is BlockEntityProvider) {
                    DuelManager.lockNotice(player, "Can't place that")
                    return@register ActionResult.FAIL
                }
            }
            val duel = DuelManager.duelOf(player.uuid) ?: return@register ActionResult.PASS
            if (duel.phase != DuelPhase.FIGHTING) return@register ActionResult.FAIL
            val pos = hit.blockPos
            val held = player.getStackInHand(hand)
            // Restocks: a box placed this duel. Sneaking with something in hand places against it instead.
            val restock = DuelRestocks.at(duel, world, pos)
            if (restock != null && player is ServerPlayerEntity && !(player.isSneaking && !held.isEmpty)) {
                if (!DuelRestocks.mayUse(duel, player, restock)) {
                    actionBar(player, "That's ${DuelRestocks.ownerName(duel, restock)}'s ${if (restock.ender) "ender chest" else "shulker box"}.")
                    return@register ActionResult.FAIL
                }
                if (restock.ender) {
                    DuelRestocks.openEnderChest(player)
                    return@register ActionResult.SUCCESS
                }
                return@register ActionResult.PASS
            }
            if (world.getBlockEntity(pos) is Inventory || world.getBlockState(pos).block is EnderChestBlock) {
                actionBar(player, "Containers are disabled during duels.")
                return@register ActionResult.FAIL
            }
            val placing = (held.item as? BlockItem)?.block
            if (placing is BlockEntityProvider) {
                if (player is ServerPlayerEntity && DuelRestocks.allowed(duel) && DuelRestocks.isRestockBlock(placing)) {
                    val placeAt = if (world.getBlockState(pos).isReplaceable) pos else pos.offset(hit.side)
                    DuelRestocks.onPlaceAttempt(duel, player, world, placeAt, placing)
                    return@register ActionResult.PASS
                }
                actionBar(player, if (DuelRestocks.isRestockBlock(placing)) "Restocks are off in this duel." else "You can't place that during a duel.")
                return@register ActionResult.FAIL
            }
            ActionResult.PASS
        }

        UseItemCallback.EVENT.register { player, _, hand ->
            if (player is ServerPlayerEntity) {
                val stack = player.getStackInHand(hand)
                WildManager.bannedItemError(player, stack)?.let { actionBar(player, it); return@register ActionResult.FAIL }
                bannedInDuel(player, stack)?.let { actionBar(player, it); return@register ActionResult.FAIL }
                if (stack.isOf(Items.LAVA_BUCKET)) {
                    val hit = player.raycast(player.blockInteractionRange, 0f, false)
                    val at = (hit as? BlockHitResult)?.takeIf { it.type != HitResult.Type.MISS }?.let { it.blockPos.offset(it.side) }
                    at?.let { DuelProtection.fireError(player, it) }?.let { actionBar(player, it); return@register ActionResult.FAIL }
                }
                if (player.getStackInHand(hand).item is BucketItem) {
                    (ArenaManager.bucketError(player) ?: WildManager.bucketError(player))?.let { actionBar(player, it); return@register ActionResult.FAIL }
                }
            }
            val duel = DuelManager.duelOf(player.uuid) ?: return@register ActionResult.PASS
            if (duel.phase != DuelPhase.FIGHTING) return@register ActionResult.FAIL
            // Chorus fruit is allowed unless banned (the arena, wild border and kit maps all keep duelists inside).
            ActionResult.PASS
        }

        UseEntityCallback.EVENT.register { player, _, _, entity, _ ->
            if (entity is PlayerEntity) return@register ActionResult.PASS
            // Trading, item frames, armor stands, chest animals would all move items in or out of a locked inventory.
            if (player is ServerPlayerEntity && DuelManager.inventoryLock(player.uuid) != null) {
                DuelManager.lockNotice(player, "Can't do that")
                return@register ActionResult.FAIL
            }
            if (DuelManager.duelOf(player.uuid) == null) ActionResult.PASS else ActionResult.FAIL
        }

        AttackEntityCallback.EVENT.register { player, _, hand, _, _ ->
            val duel = DuelManager.duelOf(player.uuid)
            if (duel != null && duel.phase != DuelPhase.FIGHTING) return@register ActionResult.FAIL
            if (player is ServerPlayerEntity) {
                bannedInDuel(player, player.getStackInHand(hand))?.let { actionBar(player, it); return@register ActionResult.FAIL }
            }
            ActionResult.PASS
        }

        PlayerBlockBreakEvents.BEFORE.register { world, player, pos, _, _ ->
            val duel = DuelManager.duelOf(player.uuid)
            if (duel != null && duel.phase != DuelPhase.FIGHTING) return@register false
            val restock = duel?.let { DuelRestocks.at(it, world, pos) }
            if (duel != null && restock != null && player is ServerPlayerEntity && !DuelRestocks.mayUse(duel, player, restock)) {
                actionBar(player, "You can't break ${DuelRestocks.ownerName(duel, restock)}'s ${if (restock.ender) "ender chest" else "shulker box"}.")
                return@register false
            }
            val error = (player as? ServerPlayerEntity)?.let { ArenaManager.editError(it, world, pos) ?: WildManager.editError(it, world, pos)
                ?: KitMaps.breakError(it, world, pos) }
            if (error != null) actionBar(player, error)
            error == null
        }
    }

    /** The player behind a hit: the player themselves, or the owner of their tamed pet. Projectiles already report their owner as attacker. */
    private fun responsiblePlayer(attacker: Entity?): ServerPlayerEntity? = DuelProtection.responsible(attacker)

    /** Why [stack] can't be used in [player]'s duel right now, or null (also null outside duels). */
    private fun bannedInDuel(player: ServerPlayerEntity, stack: ItemStack): String? {
        val duel = DuelManager.duelOf(player.uuid) ?: return null
        val reason = DuelBans.forSettings(duel.settings).reason(stack) ?: return null
        return "$reason is banned in this duel."
    }

    private fun allowDamage(entity: Entity, source: DamageSource): Boolean {
        val attacker = responsiblePlayer(source.attacker)
        val attackerDuel = attacker?.let { DuelManager.duelOf(it.uuid) }

        if (entity is ServerPlayerEntity) {
            if (DuelManager.isImmune(entity.uuid)) return false
            // Setting up a duel (wager table, Ready Up, finding a wild spot): nothing can hurt you or your gear.
            if (DuelManager.inLobby(entity.uuid)) return false
            val duel = DuelManager.duelOf(entity.uuid)
            if (duel != null) {
                // Not fighting yet / any more, or paused for a team draw vote.
                if (duel.phase != DuelPhase.FIGHTING || duel.vote != null) return false
                if (duel.get(entity.uuid)?.eliminated == true) return false
                if (attacker == null || attacker.uuid == entity.uuid) return true
                // Only people in this duel (still in the fight) may hurt a duelist; teammates only with friendly fire.
                val attackerPart = duel.get(attacker.uuid) ?: return false
                if (attackerPart.eliminated) return false
                return !duel.sameTeam(attacker.uuid, entity.uuid) || duel.settings.friendlyFire
            }
            // Duelists can't hurt anyone outside their duel.
            if (attackerDuel != null) return false
            // PEACEFUL server mode: no player may hurt another outside a duel, directly or indirectly.
            val causer = attacker ?: DuelProtection.respawnPointCauser(entity.entityWorld, source.position, source)
            return !(causer != null && DuelProtection.blocks(entity, causer))
        }

        // Non-player victims: duelists may only hurt hostile mobs.
        if (attackerDuel != null) return entity is Monster
        return true
    }

    private fun actionBar(player: PlayerEntity, msg: String) {
        (player as? ServerPlayerEntity)?.sendMessage(DuelText.error(msg), true)
    }
}
