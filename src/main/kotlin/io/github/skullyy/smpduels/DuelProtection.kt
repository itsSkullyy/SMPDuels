package io.github.skullyy.smpduels

import io.github.skullyy.smpduels.model.DuelPhase
import java.util.UUID
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.LivingEntity
import net.minecraft.world.entity.OwnableEntity
import net.minecraft.world.damagesource.DamageSource
import net.minecraft.world.damagesource.DamageTypes
import net.minecraft.world.effect.MobEffectCategory
import net.minecraft.world.effect.MobEffectInstance
import net.minecraft.world.entity.projectile.Projectile
import net.minecraft.server.level.ServerPlayer
import net.minecraft.server.level.ServerLevel
import net.minecraft.network.chat.Component
import net.minecraft.ChatFormatting
import net.minecraft.core.BlockPos
import net.minecraft.world.phys.Vec3
import net.minecraft.world.level.GameType
import net.minecraft.world.level.Level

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
    fun responsible(entity: Entity?): ServerPlayer? = when (entity) {
        is ServerPlayer -> entity
        is Projectile -> entity.owner as? ServerPlayer
        is OwnableEntity -> entity.owner as? ServerPlayer
        else -> null
    }

    /** True if [causer] may not harm [victim] in any way (damage, knockback, pulls, harmful effects, lightning). */
    fun blocks(victim: ServerPlayer, causer: ServerPlayer?): Boolean {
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
    fun blocksEffect(target: LivingEntity, effect: MobEffectInstance, source: Entity?): Boolean {
        val victim = target as? ServerPlayer ?: return false
        DuelManager.duelOf(victim.uuid)?.let { duel ->
            if (DuelBans.forSettings(duel.settings).effectBanned(effect.effect)) return true
        }
        if (effect.effect.value().category != MobEffectCategory.HARMFUL) return false
        return blocks(victim, responsible(source))
    }

    // Respawn anchors and beds

    /**
     * Anchor and bed explosions have no attacker in vanilla. Remember who just used one, so the explosion can be
     * blamed on them (and kept off everyone else) in PEACEFUL mode.
     */
    private class Trigger(val uuid: UUID, val world: Level, val pos: BlockPos, val tick: Int)
    private val triggers = ArrayList<Trigger>()

    fun recordRespawnPointUse(player: ServerPlayer, pos: BlockPos) {
        val now = player.level().server?.tickCount ?: return
        triggers.removeIf { now - it.tick > 2 }
        triggers += Trigger(player.uuid, player.level(), pos.immutable(), now)
    }

    /** Who set off the respawn-point explosion behind [source] (at [pos]), if anyone just did. */
    fun respawnPointCauser(world: Level, pos: Vec3?, source: DamageSource?): ServerPlayer? {
        if (source == null || !source.`is`(DamageTypes.BAD_RESPAWN_POINT) || pos == null) return null
        val server = world.server ?: return null
        val now = server.tickCount
        val hit = triggers.lastOrNull { it.world === world && now - it.tick <= 2 && Vec3.atCenterOf(it.pos).distanceToSqr(pos) <= 9.0 } ?: return null
        return server.playerList.getPlayer(hit.uuid)
    }

    // Fire and lava near players (PEACEFUL)

    /** Why [player] may not start a fire or pour lava at [pos], or null. Only in PEACEFUL mode, outside duels. */
    fun fireError(player: ServerPlayer, pos: BlockPos): String? {
        if (!peaceful() || DuelManager.duelOf(player.uuid) != null || player.isCreative) return null
        val reach = config.peacefulFireDistance.coerceAtLeast(0).toDouble()
        if (reach <= 0) return null
        val center = Vec3.atCenterOf(pos)
        val near = player.level().players().firstOrNull {
            it !== player && (it as? ServerPlayer)?.gameMode().let { m -> m == GameType.SURVIVAL || m == GameType.ADVENTURE } &&
                it.position().distanceToSqr(center) <= reach * reach
        } ?: return null
        return "Too close to ${near.name.string} to use fire or lava here."
    }

    // Combat logging (PVP)

    /** PVP mode: logging out while combat-tagged (outside a duel) can be punished with a normal death. */
    fun onDisconnect(player: ServerPlayer) {
        if (peaceful() || config.combatLogPunishment != CombatLogPunishment.KILL) return
        if (DuelManager.duelOf(player.uuid) != null || player.isDeadOrDying || player.isCreative || player.isSpectator) return
        if (DuelManager.combatSecondsLeft(player.uuid) <= 0) return
        val world = player.level() as? ServerLevel ?: return
        player.kill(world)
        world.server?.playerList?.broadcastSystemMessage(
            DuelText.prefixed(Component.literal("${player.name.string} logged out in combat and died.").withStyle(ChatFormatting.RED)), false)
    }

    /** PVP mode: while combat-tagged, only the duel command whitelist works. */
    fun commandBlockedByCombat(player: ServerPlayer): Int =
        if (peaceful() || DuelManager.duelOf(player.uuid) != null) 0 else DuelManager.combatSecondsLeft(player.uuid)
}
