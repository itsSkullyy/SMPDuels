package io.github.skullyy.smpduels

import com.google.gson.GsonBuilder
import java.io.IOException
import java.nio.file.Files
import net.fabricmc.loader.api.FabricLoader

enum class ResultBroadcast { ALL, STAKES_ONLY, NONE }

/** PEACEFUL: players can only hurt each other inside duels. PVP: PvP everywhere, with a stricter combat tag. */
enum class ServerMode { PEACEFUL, PVP }

/** What happens to a player who logs out while combat-tagged (PVP mode only). */
enum class CombatLogPunishment { KILL, NONE }

/** AUTO: the Hardcore stake is offered only when the server is in hardcore mode. */
enum class HardcoreDuels { AUTO, ON, OFF }

/** What losing a hardcore duel does: SPECTATOR (like vanilla hardcore) or BAN (vanilla ban list, undone with /pardon). */
enum class HardcoreDeathAction { SPECTATOR, BAN }

/** Team duel wagers: PAIRS (each player has a 1v1 wager with a random opponent) or POOL (one table; winners draft). */
enum class TeamWagerMode { PAIRS, POOL }

/**
 * One preset kit. The items themselves are set in game with /duel admin kit set <id> (saved with the world);
 * these are the rules that go with it.
 */
data class KitSettings(
    var name: String = "",
    /** Item shown in menus. */
    var icon: String = "minecraft:diamond_sword",
    /** LOCKED: food and saturation are held at [food] / [saturation] all fight. NORMAL: hunger works as usual. */
    var hunger: String = "LOCKED",
    var food: Int = 20,
    var saturation: Float = 0f,
    /** false: no healing from a full hunger bar at all (sword, axe, UHC); only golden apples, heads and potions heal. */
    var naturalRegen: Boolean = false,
    /** Whether players can place and break blocks in this kit's matches. */
    var allowBuilding: Boolean = false,
    /** Items that can't be used in this kit's matches, on top of the server-wide bans. */
    var bannedItems: List<String> = emptyList(),
)

/** ALWAYS / NEVER for every duel, or PER_DUEL: the challenger picks in the Rules menu. */
enum class HealthIndicators { ALWAYS, NEVER, PER_DUEL }

/**
 * One ban the challenger can switch on for a single duel (the setup menu's Rules page). Every list is optional, e.g.
 * Turtle Master bans three potions. Ids are namespaced: "minecraft:mace".
 */
data class RuleToggle(
    var id: String = "",
    var name: String = "",
    /** Item shown in the Rules menu. */
    var icon: String = "minecraft:barrier",
    var items: List<String> = emptyList(),
    var potions: List<String> = emptyList(),
    var effects: List<String> = emptyList(),
    var enchantments: List<String> = emptyList(),
    /** Drinkable, splash and lingering potions with any harmful effect (Poison, Weakness, Slowness, Harming...). */
    var harmfulPotions: Boolean = false,
    /** Tipped arrows with any harmful effect. */
    var harmfulArrows: Boolean = false,
)

/** Rule toggles added in config v4 (appended to older config files that don't have them yet). */
val NEW_TOGGLES_V4: List<RuleToggle> = listOf(
    RuleToggle("totem", "Totems", "minecraft:totem_of_undying", items = listOf("minecraft:totem_of_undying")),
    RuleToggle("shield", "Shields", "minecraft:shield", items = listOf("minecraft:shield")),
    RuleToggle("ender_pearl", "Ender pearls", "minecraft:ender_pearl", items = listOf("minecraft:ender_pearl")),
    RuleToggle("chorus_fruit", "Chorus fruit", "minecraft:chorus_fruit", items = listOf("minecraft:chorus_fruit")),
    RuleToggle("wind_charge", "Wind charges", "minecraft:wind_charge", items = listOf("minecraft:wind_charge")),
    RuleToggle("elytra", "Elytra", "minecraft:elytra", items = listOf("minecraft:elytra")),
    RuleToggle("firework", "Fireworks", "minecraft:firework_rocket", items = listOf("minecraft:firework_rocket")),
    RuleToggle("bows", "Bows & arrows", "minecraft:bow",
        items = listOf("minecraft:bow", "minecraft:crossbow", "minecraft:arrow", "minecraft:spectral_arrow", "minecraft:tipped_arrow")),
    RuleToggle("spear", "Spears", "minecraft:iron_spear", items = listOf("minecraft:wooden_spear", "minecraft:stone_spear", "minecraft:copper_spear",
        "minecraft:iron_spear", "minecraft:golden_spear", "minecraft:diamond_spear", "minecraft:netherite_spear")),
    RuleToggle("cobweb", "Cobwebs", "minecraft:cobweb", items = listOf("minecraft:cobweb")),
    RuleToggle("xp_bottle", "XP bottles", "minecraft:experience_bottle", items = listOf("minecraft:experience_bottle")),
    RuleToggle("debuff_potions", "Debuff potions", "minecraft:splash_potion", harmfulPotions = true),
    RuleToggle("debuff_arrows", "Debuff arrows", "minecraft:tipped_arrow", harmfulArrows = true),
)

/**
 * Server config for duels, stored separately from the main mod config in config/smpduels.json.
 * Every field needs a default so that older config files keep working when new options are added.
 */
data class DuelConfig(
    /** PEACEFUL (PvP only in duels, including crystals, TNT, potions, pets, rods...) or PVP (PvP everywhere). */
    var serverMode: ServerMode = ServerMode.PEACEFUL,
    /** PVP mode: logging out while combat-tagged. KILL = a normal death where they stood (items drop). */
    var combatLogPunishment: CombatLogPunishment = CombatLogPunishment.KILL,
    /** PEACEFUL mode: lava, fire and flint can't be used this close to another player (fire damage can't be traced to a player). */
    var peacefulFireDistance: Int = 4,

    var requestTimeoutSeconds: Int = 60,
    var requestCooldownSeconds: Int = 10,
    var countdownSeconds: Int = 5,
    var combatTagSeconds: Int = 15,
    var endTeleportDelaySeconds: Int = 3,
    var returnImmunitySeconds: Int = 3,

    /** 0 = no time limit. */
    var defaultTimeLimitMinutes: Int = 0,
    /** Choices offered in the duel menu (0 = no limit). */
    var timeLimitOptionsMinutes: List<Int> = listOf(0, 5, 10, 15),
    /** Win condition ids offered to players: death, pop1, pop2, pop3, totems. */
    var enabledWinConditions: List<String> = listOf("death", "pop1", "pop2", "pop3", "totems"),

    /** Height of the bottom of the duel label (name + health, it stands in for the nametag) above a duelist's head (blocks). */
    var healthLabelOffset: Float = 0.25f,
    /** Lets the challenger turn on Restocks (place/open shulker boxes and ender chests mid-fight) in the Rules menu. */
    var restocksEnabled: Boolean = true,
    /** How long the post-match "[View inventory]" snapshots stay available. */
    var snapshotMinutes: Int = 10,

    var lootEnabled: Boolean = true,
    var wagersEnabled: Boolean = true,
    /** How long players get to fill the wager table before the duel is cancelled. */
    var wagerTimeoutSeconds: Int = 120,
    /** How long both players get to click Ready in the final Ready Up menu. */
    var readyTimeoutSeconds: Int = 45,

    /** How many changed blocks the arena reset may write per tick. Unchanged blocks are only compared, which is much cheaper. */
    var rollbackBlocksPerTick: Int = 4096,
    /** Largest fight area (in blocks) /duel admin arena save accepts. 2,000,000 is e.g. 140 × 100 × 140. */
    var arenaMaxVolume: Int = 2_000_000,
    /**
     * With a shaped fight zone, how many blocks around it count as the arena itself (its walls): reset after each
     * duel and protected. Everything else in the build area (the stands) is normal land players can build on.
     */
    var arenaWallMargin: Int = 2,

    /** Locations offered in the duel menu: ARENA, WILD. */
    var enabledLocations: List<String> = listOf("ARENA", "WILD"),
    /** Wild duels happen at a random spot this far from world spawn (blocks), in the overworld. */
    var wildMinDistance: Int = 2000,
    var wildMaxDistance: Int = 8000,
    /** Side length of the square border around a wild duel. */
    var wildBorderSize: Int = 40,
    /** Most height difference allowed in the ground inside the border (trees don't count). */
    var wildMaxSlope: Int = 10,
    /** Skip chunks players have spent more than this many ticks in (6000 = 5 minutes): someone's base or farm. */
    var wildMaxInhabitedTicks: Int = 6000,
    /** Spots that look good on paper get loaded and checked properly; give up after this many. */
    var wildSearchAttempts: Int = 8,
    /** If no spot is ready this long after both players clicked Ready, the duel is cancelled. */
    var wildSearchTimeoutSeconds: Int = 30,
    /** Remove hostile mobs around a wild duel (at the start and while it runs). */
    var wildClearHostiles: Boolean = true,
    /** Items that can't be used in wild duels (fire and lava can spread past the area that gets rolled back). */
    var wildBannedItems: List<String> = listOf("minecraft:lava_bucket", "minecraft:flint_and_steel", "minecraft:fire_charge"),
    /** Most of a wild spot that may be water (ponds, streams), in percent. */
    var wildMaxWaterPercent: Int = 25,
    /** A wild spot counts as flat when this % of it is within wildMaxSlope blocks (one boulder or knoll doesn't spoil it). */
    var wildFlatPercent: Int = 90,

    // Wild spot pool: spots are scouted ahead of time and reused, so wild duels start instantly
    var wildPoolEnabled: Boolean = true,
    /** Ready 1v1 spots to keep on hand. */
    var wildPoolSize: Int = 12,
    /** Ready spots to keep for each team size (2v2, 3v3), when team duels are on. */
    var wildTeamPoolSize: Int = 2,
    /** The background scout checks at most one new spot this often (it generates a few chunks each time). */
    var wildScoutIntervalSeconds: Int = 20,
    /** The scout only works while the server's average tick takes less than this (ms); 50 = the server is at its limit. */
    var wildScoutMaxMspt: Int = 40,
    /** After a duel a spot rests this long before it's used again. */
    var wildSiteRestMinutes: Int = 10,

    // Quick wild queue (/duel quick): match with the next player, fixed simple rules, start straight away
    var quickEnabled: Boolean = true,
    /** Win condition id for quick duels: death, pop1, pop2, pop3, totems. Stakes are always Keep, never a wager. */
    var quickWinCondition: String = "death",
    var quickTimeLimitMinutes: Int = 5,
    /** Quick duels get a short Ready Up to look at the opponent's kit. */
    var quickReadySeconds: Int = 10,
    /** Tell the server when someone is waiting alone ("X wants a quick wild duel! [Fight]"), at most this often. */
    var quickAnnounce: Boolean = true,
    var quickAnnounceCooldownSeconds: Int = 120,
    /** Someone who declines or lets the quick Ready Up run out waits this long before queueing again. */
    var quickDeclineCooldownSeconds: Int = 30,

    /** After a wild duel is called off before the fight, both players wait this long before another wild duel (stops chunk-generation spam). */
    var wildCancelCooldownSeconds: Int = 60,
    /** Wild spot searches allowed at the same time, and wild duels (searching + fighting) in total. */
    var maxConcurrentWildSearches: Int = 3,
    var maxConcurrentWildDuels: Int = 4,

    /** Health bossbars and hearts above heads. */
    var healthIndicators: HealthIndicators = HealthIndicators.PER_DUEL,
    /** Banned in every duel. Items by id; potions by potion id (covers drinkable, splash, lingering and tipped arrows). */
    var bannedItems: List<String> = emptyList(),
    var bannedPotions: List<String> = emptyList(),
    /** Removed from duelists if they get them anyway. */
    var bannedEffects: List<String> = emptyList(),
    var bannedEnchantments: List<String> = emptyList(),
    /** Bans the challenger can switch on for one duel. */
    var duelRuleToggles: List<RuleToggle> = listOf(
        RuleToggle("mace", "Mace", "minecraft:mace", items = listOf("minecraft:mace")),
        RuleToggle("tnt_minecart", "TNT minecarts", "minecraft:tnt_minecart", items = listOf("minecraft:tnt_minecart")),
        RuleToggle("enchanted_golden_apple", "Enchanted golden apples", "minecraft:enchanted_golden_apple",
            items = listOf("minecraft:enchanted_golden_apple")),
        RuleToggle("turtle_master", "Turtle Master potions", "minecraft:turtle_helmet",
            potions = listOf("minecraft:turtle_master", "minecraft:long_turtle_master", "minecraft:strong_turtle_master")),
        RuleToggle("end_crystal", "End crystals", "minecraft:end_crystal", items = listOf("minecraft:end_crystal")),
        RuleToggle("respawn_anchor", "Respawn anchors", "minecraft:respawn_anchor", items = listOf("minecraft:respawn_anchor")),
    ) + NEW_TOGGLES_V4,

    /** Players can't spectate below this health (hearts), or while burning, poisoned, withering, in lava or drowning. */
    var spectateMinHearts: Int = 6,

    var healOnStart: Boolean = true,
    var healOnEnd: Boolean = true,
    var clearEffectsOnEnd: Boolean = false,

    /** Root command names (no slash) a player may run while in a duel. */
    var commandWhitelist: List<String> = listOf("duel", "msg", "tell", "w", "r", "me", "list"),

    /** Which finished duels are announced to the whole server. */
    var broadcastResults: ResultBroadcast = ResultBroadcast.ALL,
    /** Which starting duels are announced (with a [Spectate] button). Private duels are never announced. */
    var broadcastStarts: ResultBroadcast = ResultBroadcast.ALL,
    /** Announce win streaks every this many wins in a row (5, 10, 15...), and when someone ends one. 0 = off. */
    var broadcastStreakEvery: Int = 5,

    /** Lets players watch duels with /duel spectate. Duels marked Private can never be watched. */
    var spectatorsEnabled: Boolean = true,
    /** How far spectators may fly outside the fight area (blocks). */
    var spectatorMargin: Int = 8,

    // Hardcore duels
    var hardcoreDuels: HardcoreDuels = HardcoreDuels.AUTO,
    var hardcoreDeathAction: HardcoreDeathAction = HardcoreDeathAction.SPECTATOR,
    /** Also give the loser's XP to the winner (vanilla deaths drop some XP). */
    var hardcoreXpToWinner: Boolean = false,

    // Ranked: hidden Glicko-2 rating, letter tiers
    /** Glicko-2 system constant: how fast a player's volatility can change (0.3–1.2; lower = steadier). */
    var ratingTau: Double = 0.5,
    /** Lowest conservative score (rating − 2 × deviation) for each tier. Below E is F. */
    var tierThresholds: Map<String, Int> = linkedMapOf("S" to 1800, "A" to 1650, "B" to 1500, "C" to 1350, "D" to 1200, "E" to 1050),
    /** Rated duels on a ladder before a tier is shown (Unranked until then). */
    var placementMatches: Int = 5,
    /** A tier is only lost once the score drops this far below its floor... */
    var demotionBuffer: Int = 30,
    /** ...and never in the first this-many rated duels after a promotion. */
    var promotionProtectionMatches: Int = 3,
    /** Keep S for the top N players of a ladder only (0 = anyone above the S threshold). */
    var sTierMaxPlayers: Int = 0,
    /** Two players get one rated duel per this many hours; later duels still count for wins and losses. */
    var ratedPairCooldownHours: Int = 24,
    /** A duel is only rated if both players landed a hit, or the fight lasted at least this long. */
    var ratedMinFightSeconds: Int = 20,
    /** Rate duels between two accounts on the same IP address (alts). */
    var ratedSameIp: Boolean = false,
    /** How much a dominant win counts extra: a win scores 1 − w + w × dominance (0 = plain win/loss). */
    var performanceWeight: Double = 0.2,
    /** Reaching these tiers on the Overall ladder is announced to the server. */
    var broadcastTierUps: List<String> = listOf("S", "A"),
    /** Season length in days; each new season raises everyone's rating deviation to 200 (a soft reset). 0 = no seasons. */
    var seasonLengthDays: Int = 0,

    // Team duels
    var teamDuelsEnabled: Boolean = true,
    /** Everyone invited to a team duel must accept within this time. */
    var teamRequestTimeoutSeconds: Int = 120,
    var teamWagerMode: TeamWagerMode = TeamWagerMode.PAIRS,
    /** POOL wagers: seconds each winner gets to pick an item before one is picked for them. */
    var draftPickSeconds: Int = 20,
    /** Last stand: the last player of a team gets Resistance (this level) while at least this many opponents are alive. */
    var lastStandResistanceLevel: Int = 1,
    var lastStandMinOpponents: Int = 2,
    /** Kill rewards in team duels: the killer's armor gets this % of its max durability back... */
    var killRewardsEnabled: Boolean = true,
    var killRepairPercent: Int = 25,
    /** ...and between these % of the golden apples / heads they've eaten this duel back, scaled by their share of the team's damage. */
    var killRefundMinPercent: Int = 10,
    var killRefundMaxPercent: Int = 50,
    /** Wild team duels: border side = base + per-player × players per team (2v2 = 150, 3v3 = 175). */
    var teamWildBorderBase: Int = 100,
    var teamWildBorderPerPlayer: Int = 25,
    /** Team duels are chaotic, so they don't change tiers unless this is on. */
    var teamDuelsRated: Boolean = false,
    /** Whether the Hardcore stake is offered for team duels (each eliminated player dies). */
    var hardcoreTeamDuels: Boolean = true,
    /** After a disconnect, the remaining players get this long to vote on a draw. */
    var drawVoteSeconds: Int = 20,

    // Kits
    var kitsEnabled: Boolean = true,
    /** Kit id → its rules. The ids sword, axe and uhc have their own tiers and leaderboards. */
    var kits: Map<String, KitSettings> = linkedMapOf(
        "sword" to KitSettings("Sword", "minecraft:diamond_sword", "LOCKED", 20, 0f, false, false),
        "axe" to KitSettings("Axe", "minecraft:diamond_axe", "LOCKED", 20, 0f, false, false),
        "uhc" to KitSettings("UHC", "minecraft:golden_apple", "NORMAL", 20, 5f, false, true),
    ),
    /**
     * Golden heads (UHC), modelled on the MCPvP-style head: eaten instantly, Regeneration III for 5 s (4 hearts) and
     * Absorption I for 2 min, no food. Skin = a player name; effects = "effect seconds amplifier" (amplifier 0 = level I).
     */
    var goldenHeadSkin: String = "BigBaby55",
    /** Kit queues: first to this many round wins (1 to 99). Direct kit challenges pick their own (or Freeplay). */
    var kitQueueRounds: Int = 2,
    /** Countdown before rounds 2+ of a kit match (the first round uses countdownSeconds). */
    var kitRoundCountdownSeconds: Int = 3,

    /**
     * Extra top-level commands, shortcut to /duel subcommands: name -> /duel subcommand. Remove an entry to turn it
     * off. A name another mod (or vanilla) already uses is skipped. Changes need a restart.
     */
    var commandShortcuts: Map<String, String> = linkedMapOf("spec" to "spectate", "kits" to "kits", "spoils" to "spoils", "forfeit" to "forfeit"),
    var goldenHeadEffects: List<String> = listOf("minecraft:regeneration 5 2", "minecraft:absorption 120 0"),
    var goldenHeadCooldownSeconds: Float = 10f,
    /** 0 = eaten instantly on right-click (no eating animation); 1.6 = as long as a golden apple. */
    var goldenHeadEatSeconds: Float = 0f,
    /** Bumped when shipped defaults change, so old config files can be updated where they still hold the old defaults. */
    var configVersion: Int = 0,
    /** Kit matches at once per map template (each gets its own copy of the map). */
    var kitMapSlots: Int = 8,
    /** Falling this far below a kit map counts as dying. */
    var kitVoidFallBlocks: Int = 16,
    /** Kit queue matches use these rules (direct kit challenges pick their own). */
    var kitQueueWinCondition: String = "death",
    var kitQueueTimeLimitMinutes: Int = 10,
    var kitQueueReadySeconds: Int = 10,
    /** Ranked kit queue: allowed rating gap at first, and how much it widens every 10 seconds of waiting. */
    var kitRankedStartWindow: Int = 100,
    var kitRankedWidenPer10s: Int = 50,
    /** Two players already rated against each other today are matched anyway (unrated) after waiting this long. */
    var kitRankedUnratedAfterSeconds: Int = 60,
    /** Wagers in kit duels (the kit itself is never at stake). */
    var kitWagersEnabled: Boolean = false,

    // Placed leaderboards
    /** How often placed boards refresh (they also refresh a few seconds after any duel). */
    var boardRefreshSeconds: Int = 60,
    /** "cycle" boards switch leaderboard this often. */
    var boardCycleSeconds: Int = 10,
    /** Players see a board within this many blocks. */
    var boardViewDistance: Int = 48,
) {
    companion object {
        private val GSON = GsonBuilder().setPrettyPrinting().create()
        private val PATH = FabricLoader.getInstance().configDir.resolve("smpduels.json")
        const val CONFIG_VERSION = 6

        fun load(): DuelConfig {
            val config = try {
                if (Files.exists(PATH)) {
                    Files.newBufferedReader(PATH).use { GSON.fromJson(it, DuelConfig::class.java) }
                } else null
            } catch (e: Exception) {
                Duels.LOGGER.warn("Could not read {}, using defaults", PATH, e)
                null
            } ?: DuelConfig()

            config.migrate()
            config.save()
            return config
        }
    }

    /**
     * Updates values that are still exactly the old shipped defaults (anything an admin changed is left alone).
     * v2: sword/axe kits have no saturation and no natural regen; golden heads are instant, Regen III 5 s, 10 s cooldown.
     */
    private fun migrate() {
        if (configVersion >= CONFIG_VERSION) return
        val changed = ArrayList<String>()
        if (configVersion < 2) {
            for (id in listOf("sword", "axe")) {
                val k = kits[id] ?: continue
                if (k.hunger.equals("LOCKED", true) && k.saturation == 5f && k.naturalRegen) {
                    k.saturation = 0f; k.naturalRegen = false
                    changed += "$id kit: saturation 0, natural regen off"
                }
            }
            if (goldenHeadEffects == listOf("minecraft:regeneration 10 1", "minecraft:absorption 120 0")) {
                goldenHeadEffects = listOf("minecraft:regeneration 5 2", "minecraft:absorption 120 0")
                changed += "golden head effects: Regeneration III 5 s + Absorption I 2 min"
            }
            if (goldenHeadCooldownSeconds == 1f) {
                goldenHeadCooldownSeconds = 10f
                changed += "golden head cooldown: 10 s"
            }
        }
        if (configVersion < 3 && goldenHeadSkin == "PhantomTupac") {
            goldenHeadSkin = "BigBaby55"
            changed += "golden head skin: BigBaby55"
        }
        if (configVersion < 4) {
            if (healthLabelOffset == 0.2f) {
                healthLabelOffset = 0.6f
                changed += "health label above the nametag (healthLabelOffset 0.6)"
            }
            val have = duelRuleToggles.map { it.id }.toSet()
            val add = NEW_TOGGLES_V4.filter { it.id !in have }
            if (add.isNotEmpty()) {
                duelRuleToggles = duelRuleToggles + add
                changed += "added rule toggles: ${add.joinToString { it.id }}"
            }
        }
        if (configVersion < 5 && (healthLabelOffset == 0.6f || healthLabelOffset == 0.2f)) {
            healthLabelOffset = 0.25f
            changed += "duel label (name + health) where the nametag goes (healthLabelOffset 0.25)"
        }
        if (configVersion < 6 && configVersion > 0 && kitQueueRounds > 1) {
            // Rounds changed from "best of N" to "first to N": keep the same match length (best of 3 = first to 2).
            val old = kitQueueRounds
            kitQueueRounds = old / 2 + 1
            changed += "kit queues: best of $old is now first to $kitQueueRounds (kitQueueRounds)"
        }
        configVersion = CONFIG_VERSION
        if (changed.isNotEmpty()) Duels.LOGGER.info("Updated smpduels.json defaults: {}", changed.joinToString("; "))
    }

    fun save() {
        try {
            Files.createDirectories(PATH.parent)
            Files.newBufferedWriter(PATH).use { GSON.toJson(this, it) }
        } catch (e: IOException) {
            // config directory unwritable; keep running with in-memory values
        }
    }
}
