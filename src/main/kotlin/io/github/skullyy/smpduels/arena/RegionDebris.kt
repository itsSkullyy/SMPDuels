package io.github.skullyy.smpduels.arena

import io.github.skullyy.smpduels.DuelStakes
import io.github.skullyy.smpduels.mixin.ItemEntityThrowerAccessor
import io.github.skullyy.smpduels.mixin.ProjectileOwnerAccessor
import java.util.UUID
import net.minecraft.world.entity.AreaEffectCloud
import net.minecraft.world.entity.ExperienceOrb
import net.minecraft.world.entity.item.FallingBlockEntity
import net.minecraft.world.entity.item.ItemEntity
import net.minecraft.world.entity.item.PrimedTnt
import net.minecraft.world.entity.decoration.ArmorStand
import net.minecraft.world.entity.boss.enderdragon.EndCrystal
import net.minecraft.world.entity.monster.Enemy
import net.minecraft.world.entity.player.Player
import net.minecraft.world.entity.projectile.arrow.AbstractArrow
import net.minecraft.world.entity.projectile.Projectile
import net.minecraft.world.entity.vehicle.VehicleEntity
import net.minecraft.world.item.ItemStack
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerLevel
import net.minecraft.core.BlockPos
import net.minecraft.world.phys.AABB

/** Fight leftovers in a rolled-back area (arena or wild site): who threw what, and clearing it. */
object RegionDebris {
    fun throwerOf(item: ItemEntity): UUID? = (item as ItemEntityThrowerAccessor).smpduelsGetThrower()?.uuid
    fun ownerOf(projectile: Projectile): UUID? = (projectile as ProjectileOwnerAccessor).smpduelsGetOwnerRef()?.uuid

    /**
     * Items someone threw (and arrows/tridents that could be picked up) go back to whoever threw them, through the
     * normal delivery (inventory, else /duel spoils, even offline). Block drops, XP, crystals, TNT, falling blocks,
     * boats/minecarts, armor stands and hostile mobs are deleted. Pets, animals and [keep] are left alone.
     */
    fun cleanup(server: MinecraftServer, level: ServerLevel, box: AABB, keep: Set<UUID>, include: (BlockPos) -> Boolean, where: String) {
        val give = HashMap<UUID, MutableList<ItemStack>>()
        val entities = level.getEntities(null, box) { it !is Player && it.uuid !in keep && include(it.blockPosition()) }
        for (e in entities) {
            when (e) {
                is ItemEntity -> throwerOf(e)?.let { give.getOrPut(it) { ArrayList() } += e.item.copy() }
                is AbstractArrow -> {
                    val owner = ownerOf(e)
                    if (owner != null && e.pickup == AbstractArrow.Pickup.ALLOWED) {
                        give.getOrPut(owner) { ArrayList() } += e.pickupItemStackOrigin.copy()
                    }
                }
                is Projectile, is ExperienceOrb, is EndCrystal, is PrimedTnt, is FallingBlockEntity,
                is AreaEffectCloud, is VehicleEntity, is ArmorStand, is Enemy -> {}
                else -> continue
            }
            e.discard()
        }
        for ((owner, items) in give) {
            val list = items.filterNot { it.isEmpty }
            if (list.isNotEmpty()) DuelStakes.deliver(server, owner, list, "left behind in $where")
        }
    }

    /** Block drops can't be kept (the blocks come back), so they vanish before anyone can pick them up. */
    fun removeBlockDrops(level: ServerLevel, box: AABB, include: (BlockPos) -> Boolean) {
        level.getEntitiesOfClass(ItemEntity::class.java, box) { throwerOf(it) == null && include(it.blockPosition()) }.forEach { it.discard() }
    }
}
