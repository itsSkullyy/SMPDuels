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
import net.minecraft.world.level.block.BedBlock
import net.minecraft.world.level.block.EntityBlock
import net.minecraft.world.level.block.EnderChestBlock
import net.minecraft.world.level.block.RespawnAnchorBlock
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.OwnableEntity
import net.minecraft.world.damagesource.DamageSource
import net.minecraft.world.entity.monster.Enemy
import net.minecraft.world.entity.player.Player
import net.minecraft.world.Container
import net.minecraft.world.item.BlockItem
import net.minecraft.world.item.BucketItem
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.InteractionResult
import net.minecraft.world.phys.BlockHitResult
import net.minecraft.world.phys.HitResult

/**
 * Everything a duelist is or isn't allowed to do, plus keeping outsiders out of the fight.
 * No kit restrictions: any item can be used, and items can be dropped. Containers and the ender chest
 * stay blocked so gear can't be stashed mid-fight, except boxes placed under the Restocks rule (see DuelRestocks).
 */
object DuelRules {

    fun register() {
        ServerLivingEntityEvents.ALLOW_DAMAGE.register { entity, source, _ -> allowDamage(entity, source) }
        ServerLivingEntityEvents.AFTER_DAMAGE.register { entity, source, _, taken, _ ->
            val victim = entity as? ServerPlayer ?: return@register
            val attacker = responsiblePlayer(source.entity)
            if (attacker != null && attacker.uuid != victim.uuid) {
                DuelManager.recordHit(attacker.uuid, victim.uuid, taken)
                DuelManager.tagCombat(attacker.uuid)
                DuelManager.tagCombat(victim.uuid)
            } else if (source.entity is Enemy) {
                DuelManager.tagCombat(victim.uuid)
            }
        }

        UseBlockCallback.EVENT.register { player, world, hand, hit ->
            // Arena protection: outsiders can't build in it or open its containers; duelists can't build outside it.
            if (player is ServerPlayer) {
                val stack = player.getItemInHand(hand)
                WildManager.bannedItemError(player, stack)?.let { actionBar(player, it); return@register InteractionResult.FAIL }
                bannedInDuel(player, stack)?.let { actionBar(player, it); return@register InteractionResult.FAIL }
                val block = world.getBlockState(hit.blockPos).block
                if (block is RespawnAnchorBlock || block is BedBlock) DuelProtection.recordRespawnPointUse(player, hit.blockPos)
                if (stack.`is`(Items.FLINT_AND_STEEL) || stack.`is`(Items.FIRE_CHARGE)) {
                    DuelProtection.fireError(player, hit.blockPos.relative(hit.direction))?.let { actionBar(player, it); return@register InteractionResult.FAIL }
                }
                if (stack.item is BlockItem) {
                    val placeAt = if (world.getBlockState(hit.blockPos).canBeReplaced()) hit.blockPos else hit.blockPos.relative(hit.direction)
                    (ArenaManager.editError(player, world, placeAt) ?: WildManager.editError(player, world, placeAt)
                        ?: KitMaps.editError(player, world, placeAt))
                        ?.let { actionBar(player, it); return@register InteractionResult.FAIL }
                }
                val ownRestock = DuelManager.duelOf(player.uuid)?.let { DuelRestocks.at(it, world, hit.blockPos) } != null
                if (!player.isCreative && !ownRestock && ArenaManager.inRegion(world, hit.blockPos) &&
                    (world.getBlockEntity(hit.blockPos) is Container || world.getBlockState(hit.blockPos).block is EnderChestBlock)) {
                    actionBar(player, "Containers in the duel arena can't be used.")
                    return@register InteractionResult.FAIL
                }
            }
            if (player is ServerPlayer && DuelManager.inventoryLock(player.uuid) != null) {
                val pos = hit.blockPos
                val placing = (player.getItemInHand(hand).item as? BlockItem)?.block
                if (world.getBlockEntity(pos) is Container || world.getBlockState(pos).block is EnderChestBlock) {
                    DuelManager.lockNotice(player, "Can't open containers")
                    return@register InteractionResult.FAIL
                }
                if (placing is EntityBlock) {
                    DuelManager.lockNotice(player, "Can't place that")
                    return@register InteractionResult.FAIL
                }
            }
            val duel = DuelManager.duelOf(player.uuid) ?: return@register InteractionResult.PASS
            if (duel.phase != DuelPhase.FIGHTING) return@register InteractionResult.FAIL
            val pos = hit.blockPos
            val held = player.getItemInHand(hand)
            // Restocks: a box placed this duel. Sneaking with something in hand places against it instead.
            val restock = DuelRestocks.at(duel, world, pos)
            if (restock != null && player is ServerPlayer && !(player.isShiftKeyDown && !held.isEmpty)) {
                if (!DuelRestocks.mayUse(duel, player, restock)) {
                    actionBar(player, "That's ${DuelRestocks.ownerName(duel, restock)}'s ${if (restock.ender) "ender chest" else "shulker box"}.")
                    return@register InteractionResult.FAIL
                }
                if (restock.ender) {
                    DuelRestocks.openEnderChest(player)
                    return@register InteractionResult.SUCCESS
                }
                return@register InteractionResult.PASS
            }
            if (world.getBlockEntity(pos) is Container || world.getBlockState(pos).block is EnderChestBlock) {
                actionBar(player, "Containers are disabled during duels.")
                return@register InteractionResult.FAIL
            }
            val placing = (held.item as? BlockItem)?.block
            if (placing is EntityBlock) {
                if (player is ServerPlayer && DuelRestocks.allowed(duel) && DuelRestocks.isRestockBlock(placing)) {
                    val placeAt = if (world.getBlockState(pos).canBeReplaced()) pos else pos.relative(hit.direction)
                    DuelRestocks.onPlaceAttempt(duel, player, world, placeAt, placing)
                    return@register InteractionResult.PASS
                }
                actionBar(player, if (DuelRestocks.isRestockBlock(placing)) "Restocks are off in this duel." else "You can't place that during a duel.")
                return@register InteractionResult.FAIL
            }
            InteractionResult.PASS
        }

        UseItemCallback.EVENT.register { player, _, hand ->
            if (player is ServerPlayer) {
                val stack = player.getItemInHand(hand)
                WildManager.bannedItemError(player, stack)?.let { actionBar(player, it); return@register InteractionResult.FAIL }
                bannedInDuel(player, stack)?.let { actionBar(player, it); return@register InteractionResult.FAIL }
                if (stack.`is`(Items.LAVA_BUCKET)) {
                    val hit = player.pick(player.blockInteractionRange(), 0f, false)
                    val at = (hit as? BlockHitResult)?.takeIf { it.type != HitResult.Type.MISS }?.let { it.blockPos.relative(it.direction) }
                    at?.let { DuelProtection.fireError(player, it) }?.let { actionBar(player, it); return@register InteractionResult.FAIL }
                }
                if (player.getItemInHand(hand).item is BucketItem) {
                    (ArenaManager.bucketError(player) ?: WildManager.bucketError(player))?.let { actionBar(player, it); return@register InteractionResult.FAIL }
                }
            }
            val duel = DuelManager.duelOf(player.uuid) ?: return@register InteractionResult.PASS
            if (duel.phase != DuelPhase.FIGHTING) return@register InteractionResult.FAIL
            // Chorus fruit is allowed unless banned (the arena, wild border and kit maps all keep duelists inside).
            InteractionResult.PASS
        }

        UseEntityCallback.EVENT.register { player, _, _, entity, _ ->
            if (entity is Player) return@register InteractionResult.PASS
            // Trading, item frames, armor stands, chest animals would all move items in or out of a locked inventory.
            if (player is ServerPlayer && DuelManager.inventoryLock(player.uuid) != null) {
                DuelManager.lockNotice(player, "Can't do that")
                return@register InteractionResult.FAIL
            }
            if (DuelManager.duelOf(player.uuid) == null) InteractionResult.PASS else InteractionResult.FAIL
        }

        AttackEntityCallback.EVENT.register { player, _, hand, _, _ ->
            val duel = DuelManager.duelOf(player.uuid)
            if (duel != null && duel.phase != DuelPhase.FIGHTING) return@register InteractionResult.FAIL
            if (player is ServerPlayer) {
                bannedInDuel(player, player.getItemInHand(hand))?.let { actionBar(player, it); return@register InteractionResult.FAIL }
            }
            InteractionResult.PASS
        }

        PlayerBlockBreakEvents.BEFORE.register { world, player, pos, _, _ ->
            val duel = DuelManager.duelOf(player.uuid)
            if (duel != null && duel.phase != DuelPhase.FIGHTING) return@register false
            val restock = duel?.let { DuelRestocks.at(it, world, pos) }
            if (duel != null && restock != null && player is ServerPlayer && !DuelRestocks.mayUse(duel, player, restock)) {
                actionBar(player, "You can't break ${DuelRestocks.ownerName(duel, restock)}'s ${if (restock.ender) "ender chest" else "shulker box"}.")
                return@register false
            }
            val error = (player as? ServerPlayer)?.let { ArenaManager.editError(it, world, pos) ?: WildManager.editError(it, world, pos)
                ?: KitMaps.breakError(it, world, pos) }
            if (error != null) actionBar(player, error)
            error == null
        }
    }

    /** The player behind a hit: the player themselves, or the owner of their tamed pet. Projectiles already report their owner as attacker. */
    private fun responsiblePlayer(attacker: Entity?): ServerPlayer? = DuelProtection.responsible(attacker)

    /** Why [stack] can't be used in [player]'s duel right now, or null (also null outside duels). */
    private fun bannedInDuel(player: ServerPlayer, stack: ItemStack): String? {
        val duel = DuelManager.duelOf(player.uuid) ?: return null
        val reason = DuelBans.forSettings(duel.settings).reason(stack) ?: return null
        return "$reason is banned in this duel."
    }

    private fun allowDamage(entity: Entity, source: DamageSource): Boolean {
        val attacker = responsiblePlayer(source.entity)
        val attackerDuel = attacker?.let { DuelManager.duelOf(it.uuid) }

        if (entity is ServerPlayer) {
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
            val causer = attacker ?: DuelProtection.respawnPointCauser(entity.level(), source.sourcePosition, source)
            return !(causer != null && DuelProtection.blocks(entity, causer))
        }

        // Non-player victims: duelists may only hurt hostile mobs.
        if (attackerDuel != null) return entity is Enemy
        return true
    }

    private fun actionBar(player: Player, msg: String) {
        (player as? ServerPlayer)?.sendSystemMessage(DuelText.error(msg), true)
    }
}
