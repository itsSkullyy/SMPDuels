package io.github.skullyy.smpduels

import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback
import net.fabricmc.fabric.api.entity.event.v1.ServerEntityWorldChangeEvents
import net.fabricmc.fabric.api.entity.event.v1.ServerPlayerEvents
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents
import net.fabricmc.loader.api.FabricLoader
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.spongepowered.asm.mixin.MixinEnvironment

/** Entry point for the duels feature. See docs/DUELS_DESIGN.md. */
object Duels {
    const val MOD_ID = "smpduels"
    val LOGGER: Logger = LoggerFactory.getLogger("SMP Duels")

    lateinit var config: DuelConfig

    fun register() {
        LegacyData.moveConfig()
        config = DuelConfig.load()

        DuelRules.register()
        CommandRegistrationCallback.EVENT.register { dispatcher, _, _ -> DuelCommand.register(dispatcher) }

        ServerLifecycleEvents.SERVER_STARTING.register(LegacyData::moveWorldData)
        ServerLifecycleEvents.SERVER_STARTED.register(DuelManager::init)
        if (FabricLoader.getInstance().isDevelopmentEnvironment) {
            // Dev only: force-load every mixin target now so a broken injection fails at startup, not on first player join.
            ServerLifecycleEvents.SERVER_STARTED.register { MixinEnvironment.getCurrentEnvironment().audit() }
        }
        ServerLifecycleEvents.SERVER_STOPPING.register { DuelManager.onServerStopping() }
        ServerTickEvents.END_SERVER_TICK.register { DuelManager.tick() }
        ServerPlayConnectionEvents.JOIN.register { handler, _, _ -> DuelManager.onJoin(handler.player) }
        ServerPlayConnectionEvents.DISCONNECT.register { handler, _ -> DuelManager.onDisconnect(handler.player) }
        // The client drops packet-only entities (placed leaderboards) on respawn and dimension change: resend them.
        ServerPlayerEvents.AFTER_RESPAWN.register { _, newPlayer, _ -> DuelBoards.forget(newPlayer) }
        ServerEntityWorldChangeEvents.AFTER_PLAYER_CHANGE_WORLD.register { player, _, _ -> DuelBoards.forget(player) }
    }
}
