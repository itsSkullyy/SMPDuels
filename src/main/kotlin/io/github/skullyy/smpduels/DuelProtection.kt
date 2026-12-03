package io.github.skullyy.smpduels

import io.github.skullyy.smpduels.model.DuelPhase
import java.util.UUID
import net.minecraft.entity.Entity
import net.minecraft.entity.LivingEntity
import net.minecraft.entity.Tameable
import net.minecraft.entity.damage.DamageSource
import net.minecraft.entity.damage.DamageTypes
import net.minecraft.entity.effect.StatusEffectCategory
import net.minecraft.entity.effect.StatusEffectInstance
import net.minecraft.entity.projectile.ProjectileEntity
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.server.world.ServerWorld
import net.minecraft.text.Text
import net.minecraft.util.Formatting
import net.minecraft.util.math.BlockPos
import net.minecraft.util.math.Vec3d
import net.minecraft.world.GameMode
import net.minecraft.world.World

/**
 * Server mode rules (DuelConfig.serverMode).
 *
 * PEACEFUL: players can only hurt each other inside a duel. Beyond direct hits this covers everything a player can
 * cause: projectiles, potions and tipped arrows, explosions (crystals, TNT, respawn anchors and beds they set off),
 * explosion and wind-charge knockback, pets, fishing-rod pulls and Channeling lightning. Fire and lava can't be traced
 * back to a player, so they can't be used near other players instead.
 *
 * PVP: PvP works everywhere; the combat tag also blocks commands, and logging out while tagged can kill you.
 *
 * Either way, nobody outside a duel can harm a duelist, and duelists can't harm anyone outside their duel.
 */
object DuelProtection {
    private val config get() = Duels.config

    fun peaceful(): Boolean = config.serverMode == ServerMode.PEACEFUL

    /** The player behind [entity]: the player themselves, a projectile's owner, or a pet's owner. */
    fun responsible(entity: Entity?): ServerPlayerEntity? = when (entity) {
        is ServerPlayerEntity -> entity
        is ProjectileEntity -> entity.owner as? ServerPlayerEntity
        is Tameable -> entity.owner as? ServerPlayerEntity
        else -> null
    }

    /** True if [causer] may not harm [victim] in any way (damage, knockback, pulls, harmful effects, lightning). */
    fun blocks(victim: ServerPlayerEntity, causer: ServerPlayerEntity?): Boolean {
        if (causer == null || causer.uuid == victim.uuid) return false
        val victimDuel = DuelManager.duelOf(victim.uuid)
        val causerDuel = DuelManager.duelOf(causer.uuid)
        if (victimDuel != null || causerDuel != null) {
            if (victimDuel == null || victimDuel !== causerDuel || victimDuel.phase != DuelPhase.FIGHTING || victimDuel.vote != null) return true
            if (victimDuel.get(causer.uuid)?.eliminated == true || victimDuel.get(victim.uuid)?.eliminated == true) return true
            // Team duels: teammates only with friendly fire on.
            return victimDuel.sameTeam(victim.uuid, causer.uuid) && !victimDuel.settings.friendlyFire
        }
        return peaceful()
    }

    /** From the status-effect mixin: refuse banned effects for duelists, and harmful effects [blocks] says no to. */
    fun blocksEffect(target: LivingEntity, effect: StatusEffectInstance, source: Entity?): Boolean {
        val victim = target as? ServerPlayerEntity ?: return false
        DuelManager.duelOf(victim.uuid)?.let { duel ->
            if (DuelBans.forSettings(duel.settings).effectBanned(effect.effectType)) return true
        }
        if (effect.effectType.value().category != StatusEffectCategory.HARMFUL) return false
        return blocks(victim, responsible(source))
    }

    // Respawn anchors and beds

    /**
     * Anchor and bed explosions have no attacker in vanilla. Remember who just used one, so the explosion can be
     * blamed on them (and kept off everyone else) in PEACEFUL mode.
     */
    private class Trigger(val uuid: UUID, val world: World, val pos: BlockPos, val tick: Int)
    private val triggers = ArrayList<Trigger>()

    fun recordRespawnPointUse(player: ServerPlayerEntity, pos: BlockPos) {
        val now = player.entityWorld.server?.ticks ?: return
        triggers.removeIf { now - it.tick > 2 }
        triggers += Trigger(player.uuid, player.entityWorld, pos.toImmutable(), now)
    }

    /** Who set off the respawn-point explosion behind [source] (at [pos]), if anyone just did. */
    fun respawnPointCauser(world: World, pos: Vec3d?, source: DamageSource?): ServerPlayerEntity? {
        if (source == null || !source.isOf(DamageTypes.BAD_RESPAWN_POINT) || pos == null) return null
        val server = world.server ?: return null
        val now = server.ticks
        val hit = triggers.lastOrNull { it.world === world && now - it.tick <= 2 && it.pos.toCenterPos().squaredDistanceTo(pos) <= 9.0 } ?: return null
        return server.playerManager.getPlayer(hit.uuid)
    }

    // Fire and lava near players (PEACEFUL)

    /** Why [player] may not start a fire or pour lava at [pos], or null. Only in PEACEFUL mode, outside duels. */
    fun fireError(player: ServerPlayerEntity, pos: BlockPos): String? {
        if (!peaceful() || DuelManager.duelOf(player.uuid) != null || player.isCreative) return null
        val reach = config.peacefulFireDistance.coerceAtLeast(0).toDouble()
        if (reach <= 0) return null
        val center = pos.toCenterPos()
        val near = player.entityWorld.players.firstOrNull {
            it !== player && (it as? ServerPlayerEntity)?.gameMode.let { m -> m == GameMode.SURVIVAL || m == GameMode.ADVENTURE } &&
                it.entityPos.squaredDistanceTo(center) <= reach * reach
        } ?: return null
        return "Too close to ${near.name.string} to use fire or lava here."
    }

    // Combat logging (PVP)

    /** PVP mode: logging out while combat-tagged (outside a duel) can be punished with a normal death. */
    fun onDisconnect(player: ServerPlayerEntity) {
        if (peaceful() || config.combatLogPunishment != CombatLogPunishment.KILL) return
        if (DuelManager.duelOf(player.uuid) != null || player.isDead || player.isCreative || player.isSpectator) return
        if (DuelManager.combatSecondsLeft(player.uuid) <= 0) return
        val world = player.entityWorld as? ServerWorld ?: return
        player.kill(world)
        world.server?.playerManager?.broadcast(
            DuelText.prefixed(Text.literal("${player.name.string} logged out in combat and died.").formatted(Formatting.RED)), false)
    }

    /** PVP mode: while combat-tagged, only the duel command whitelist works. */
    fun commandBlockedByCombat(player: ServerPlayerEntity): Int =
        if (peaceful() || DuelManager.duelOf(player.uuid) != null) 0 else DuelManager.combatSecondsLeft(player.uuid)
}
