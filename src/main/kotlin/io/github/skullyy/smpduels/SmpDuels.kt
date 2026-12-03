package io.github.skullyy.smpduels

import net.fabricmc.api.ModInitializer

class SmpDuels : ModInitializer {
    override fun onInitialize() = Duels.register()
}
