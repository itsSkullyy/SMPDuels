package io.github.skullyy.smpduels.arena

import io.github.skullyy.smpduels.DuelStakes
import io.github.skullyy.smpduels.mixin.ItemEntityThrowerAccessor
import io.github.skullyy.smpduels.mixin.ProjectileOwnerAccessor
import java.util.UUID
import net.minecraft.entity.AreaEffectCloudEntity
import net.minecraft.entity.ExperienceOrbEntity
import net.minecraft.entity.FallingBlockEntity
import net.minecraft.entity.ItemEntity
import net.minecraft.entity.TntEntity
import net.minecraft.entity.decoration.ArmorStandEntity
import net.minecraft.entity.decoration.EndCrystalEntity
import net.minecraft.entity.mob.Monster
import net.minecraft.entity.player.PlayerEntity
import net.minecraft.entity.projectile.PersistentProjectileEntity
import net.minecraft.entity.projectile.ProjectileEntity
import net.minecraft.entity.vehicle.VehicleEntity
import net.minecraft.item.ItemStack
import net.minecraft.server.MinecraftServer
import net.minecraft.server.world.ServerWorld
import net.minecraft.util.math.BlockPos
import net.minecraft.util.math.Box

/** Fight leftovers in a rolled-back area (arena or wild site): who threw what, and clearing it. */
object RegionDebris {
    fun throwerOf(item: ItemEntity): UUID? = (item as ItemEntityThrowerAccessor).smpduelsGetThrower()?.uuid
    fun ownerOf(projectile: ProjectileEntity): UUID? = (projectile as ProjectileOwnerAccessor).smpduelsGetOwnerRef()?.uuid

    /**
     * Items someone threw (and arrows/tridents that could be picked up) go back to whoever threw them, through the
     * normal delivery (inventory, else /duel spoils, even offline). Block drops, XP, crystals, TNT, falling blocks,
     * boats/minecarts, armor stands and hostile mobs are deleted. Pets, animals and [keep] are left alone.
     */
    fun cleanup(server: MinecraftServer, level: ServerWorld, box: Box, keep: Set<UUID>, include: (BlockPos) -> Boolean, where: String) {
        val give = HashMap<UUID, MutableList<ItemStack>>()
        val entities = level.getOtherEntities(null, box) { it !is PlayerEntity && it.uuid !in keep && include(it.blockPos) }
        for (e in entities) {
            when (e) {
                is ItemEntity -> throwerOf(e)?.let { give.getOrPut(it) { ArrayList() } += e.stack.copy() }
                is PersistentProjectileEntity -> {
                    val owner = ownerOf(e)
                    if (owner != null && e.pickupType == PersistentProjectileEntity.PickupPermission.ALLOWED) {
                        give.getOrPut(owner) { ArrayList() } += e.itemStack.copy()
                    }
                }
                is ProjectileEntity, is ExperienceOrbEntity, is EndCrystalEntity, is TntEntity, is FallingBlockEntity,
                is AreaEffectCloudEntity, is VehicleEntity, is ArmorStandEntity, is Monster -> {}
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
    fun removeBlockDrops(level: ServerWorld, box: Box, include: (BlockPos) -> Boolean) {
        level.getEntitiesByClass(ItemEntity::class.java, box) { throwerOf(it) == null && include(it.blockPos) }.forEach { it.discard() }
    }
}
