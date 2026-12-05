# SMP Duels

_SMP Duels is a server-side duels mod for Fabric SMPs. Players get the convenience of PvP-server duels right on your SMP: fight in an arena, at a random spot in the wild, or on small kit maps with predetermined kits._

### **No client mod needed.**

## ⚠️ Current project status: BETA

Hello! Before you read about this mod, let me clarify that it is currently in **BETA**. It has only been through simple closed testing, so there will be bugs, and I plan to iron them all out before the **full release**. Please keep that in mind, and if you find a bug, report it on the [issue tracker](https://github.com/itsSkullyy/SMP-Duels/issues) or in the [Discord](https://discord.gg/YOUR-INVITE). Both are amazing ways to get things fixed! Anyway, continue reading twin.

---

## Features

### Duels your way
- **Three locations:**
  - **Arena:** a fixed arena built physically in your SMP.
  - **Wild:** a completely random spot on the SMP inside a private border. Every block is rolled back after the duel.
  - **Kit maps:** small built maps in their own dimension. The SMP world is never touched.
- **Win conditions:** to the death, first totem pop, 2 pops, 3 pops, or until someone is out of totems.
- **Stakes:** Keep Inventory, Loot or Hardcore, plus optional item wagers.
- **Duel rules menu:** ban items like totems, shields, pearls, elytra... you get the point. Banned items are safely moved to `/duel spoils` for the fight.
- **Restocks:** place shulker boxes and ender chests mid-fight (only in own-inventory duels).
- **Time limits:** no limit, 5, 10 or 15 minutes.
- **Quick duels:** `/duel quick` puts you in a wild duel with the next player who joins.
- **Peaceful mode (default):** PvP only happens inside duels, so nobody gets jumped. Switch the server to `PVP` mode if you want PvP everywhere.

### Kit duels
- **Kits:** Sword, Axe and UHC. Everyone gets the same loadout, and each player sets their own hotbar layout. Your real SMP items are saved and given back exactly as they were, even after a disconnect or a crash.
- **Rounds:** first to N rounds, with the map reset and a fresh kit between rounds. Or Freeplay: endless rounds until someone leaves.
- **Golden heads:** instant eat, Regeneration III and Absorption, like most PvP servers. Instant-eat gaps are fun, so too bad.
- **No leaks:** kit items can never leave a match or end up in your spoils.

### Competitive
- **Ranked tiers:** every ladder has its own tier, from **F** up to **S**. Ladders: Overall, Open duels, Sword, Axe and UHC. Play 5 placement matches to get your tier, then climb. The rating behind it stays hidden (Glicko-2), and there's anti-farming built in: one rated duel per pair a day, a minimum fight length, and no rating between accounts on the same IP.
- **Queues:** ranked and unranked kit queues, an arena queue, and quick wild duels.
- **Leaderboards:** `/duel top` in game, plus leaderboard displays admins can place in the world.
- **Stats:** wins, losses, streaks and per-kit tiers.

### Team duels
- 2v2 and 3v3, friendly fire on or off, a last-stand buff for the last player alive, and kill rewards.
- Wagers can be paid out in pairs, or pooled and drafted by the winning team one pick at a time.

### Watching and fairness
- **Spectating:** `/duel spectate`, and duel announcements come with a Spectate button.
- **Health display:** your opponent's health in a bossbar and above their head.
- **Protection:** no interference from outsiders, combat tagging, items and arenas restored exactly, and crash-safe return points.

---

## Requirements

| Minecraft | Branch | Fabric Loader | Java |
|---|---|---|---|
| 1.21.11 | [`1.21.11`](https://github.com/itsSkullyy/SMP-Duels/tree/1.21.11) | 0.19.5 or newer | 21 |
| 26.2 | [`26.2`](https://github.com/itsSkullyy/SMP-Duels/tree/26.2) | 0.20.1 or newer | 25 |

- [Fabric API](https://modrinth.com/mod/fabric-api)
- [Fabric Language Kotlin](https://modrinth.com/mod/fabric-language-kotlin)
- Players need nothing installed. SGUI and the Fabric Permissions API are bundled inside the jar.

---

## Getting started (for server owners)

<details>
<summary>Setup guide</summary>

1. Drop the jar (plus the two dependencies) into your server's `mods` folder and restart.
2. The config is created at `config/smpduels.json`.
3. **Arena:** the arena needs the most setup. Run `/duel admin arena` to see what's left, and you should get this:

   ![/duel admin arena setup](https://cdn.modrinth.com/data/cached_images/8808eb99f32cc518d7cbe2a69b05561e75fb1e13.png)

   - Set `pos1` and `pos2` (the corners) and `spawn1` and `spawn2`, and add any gates with `gate add`.
   - Run `/duel admin arena zone detect`. It automatically finds the closed-in fighting area, so arenas can be any shape and still work. (`zone circle <radius>` and `zone ceiling` are there for open arenas.)
   - Run `/duel admin arena save` and the arena is ready for players.
4. **Kit maps (for kit duels):** build a map about 60×60 (128 blocks max each way), then run `/duel admin map pos1`, `pos2`, `spawn1`, `spawn2` and `save <name> [kits]`.
5. **Kits:** fill your inventory with the loadout and run `/duel admin kit set <kit>` to save it as the kit for Sword, Axe or UHC. `/duel admin kit goldenhead` gives you golden heads to put in a kit.
6. **Wild duels:** these mostly work out of the box. Distances, border size and terrain rules are in the config. `/duel admin wild scout` finds spots ahead of time so wild duels start faster.
7. **Leaderboards:** stand where you want one and run `/duel admin board place <board> [rows]`. Boards: `overall`, `open`, `sword`, `axe`, `uhc`, `wins`, `streak`. Use `/duel admin board edit`, `move` and `podium` to tweak it.
8. Test it: challenge a friend with `/duel <player>`.

</details>

---

## Commands

### Players

| Command | What it does |
|---|---|
| `/duel <player>` | Challenge someone (opens the duel menu) |
| `/duel accept` / `decline` / `view [player]` | Answer a duel request or a team invite |
| `/duel cancel` | Withdraw your request or team invite |
| `/duel forfeit` | Give up the current duel (in Freeplay: leave) |
| `/duel kits` | Kit queues, kit previews and your hotbar layouts |
| `/duel quick` | Quick wild duel with the next player who joins |
| `/duel team [player]` | Set up a 2v2 or 3v3 |
| `/duel queue` | Your place in the arena queue |
| `/duel spectate [player]` | Watch a duel |
| `/duel leave` | Stop spectating, or leave any queue |
| `/duel stats [player]` | Tiers, wins, losses and streaks |
| `/duel top [board]` | Leaderboards |
| `/duel spoils` | Collect loot, wagers and moved banned items |
| `/duel toggle` | Turn incoming requests on or off |
| `/duel help` | This list in game (also just `/duel`) |

Shortcuts: `/spec`, `/kits`, `/spoils` and `/forfeit` (change them with `commandShortcuts` in the config).

### Admins

| Command | What it does |
|---|---|
| `/duel admin arena ...` | Arena setup: `pos1`, `pos2`, `spawn1`, `spawn2`, `save`, `show`, `reset`, `zone`, `gate` |
| `/duel admin map ...` | Kit maps: `pos1`, `pos2`, `spawn1`, `spawn2`, `save <name> [kits]`, `kits`, `list`, `view`, `remove` |
| `/duel admin kit ...` | `set <kit>` (from your inventory), `reset <kit>`, `goldenhead [count]` |
| `/duel admin wild ...` | Wild duel spots: `scout`, `sites`, `addsite`, `removesite`, `clearsites` |
| `/duel admin board ...` | Placed leaderboards: `place`, `list`, `move`, `edit`, `set`, `rows`, `podium`, `remove` |
| `/duel admin end <player>` | End someone's duel as a draw |
| `/duel admin rating <player> [ladder]` | See a player's hidden rating |
| `/duel admin stats reset <player>` | Wipe a player's stats |
| `/duel admin resume` | Resume duels after a pause |
| `/duel admin reload` | Reload `smpduels.json` |
| `/duel admin uninstall-check` | Check it's safe to remove the mod |

---

## Permissions

Works with LuckPerms or any permissions mod. Without one, players get every player command and operators (level 2) get the admin commands.

| Permission | Default | Allows |
|---|---|---|
| `smpduels.command.challenge` | everyone | `/duel <player>` |
| `smpduels.command.<name>` | everyone | each player command, e.g. `smpduels.command.quick`, `.kits`, `.team`, `.spectate`, `.stats` |
| `smpduels.admin.<area>` | operators | each admin area: `arena`, `map`, `kit`, `wild`, `board`, `end`, `rating`, `stats`, `resume`, `reload`, `uninstall` |
| `smpduels.admin.*` | operators | every admin command (LuckPerms wildcard) |

---

## Configuration

Everything lives in `config/smpduels.json`. Run `/duel admin reload` after editing it. Some highlights:

| Area | Options |
|---|---|
| **General** | `serverMode` (`PEACEFUL` or `PVP`), `countdownSeconds`, `defaultTimeLimitMinutes`, `timeLimitOptionsMinutes`, `enabledWinConditions`, `healOnStart`, `healOnEnd`, `commandWhitelist` |
| **Stakes** | `lootEnabled`, `wagersEnabled`, `hardcoreDuels` |
| **Kits and rounds** | `kitsEnabled`, `kits`, `kitQueueRounds` (first to N), `kitRoundCountdownSeconds`, `goldenHeadEffects`, `goldenHeadSkin` |
| **Wild** | `wildMinDistance`, `wildMaxDistance`, `wildBorderSize`, `wildBannedItems`, `wildPoolEnabled`, `maxConcurrentWildDuels` |
| **Quick duels** | `quickEnabled`, `quickWinCondition`, `quickTimeLimitMinutes` |
| **Ranked** | `tierThresholds`, `placementMatches`, `ratedPairCooldownHours`, `seasonLengthDays` |
| **Team duels** | `teamDuelsEnabled`, `teamWagerMode`, `killRewardsEnabled`, `teamDuelsRated` |
| **Display** | `healthIndicators`, `healthLabelOffset`, `broadcastResults`, `spectatorsEnabled` |
| **Bans and restocks** | `bannedItems`, `duelRuleToggles`, `restocksEnabled` |

The config updates itself when you install a new version, and your values are kept.

---

## FAQ

**Do players need to install anything?**
No. It's server-side only, so players can just log on and have an easy experience.

**Can players lose items?**
Only in Loot or Hardcore duels they agreed to. Kit duels never touch real items, and banned items go to `/duel spoils` before the match, so no items are lost unless both players consented.

**I moved my server/world and the data is gone.**
Settings are in `config/smpduels.json` and everything else (stats, arenas, kit maps, spoils) is saved in the world folder, so move both. If you're still having issues, come to the [Discord](https://discord.gg/YOUR-INVITE) and I'll try my best to help you out.

**Does it work with Paper/Spigot?**
Not yet. I do plan to port it to Paper and other platforms, but it's hard to build this entire system and port it at the same time. Once the mod is complete and fully polished, it'll be ported.

**Can we contribute to the project?**
Yes! This mod is honestly really complex, and in a lot of ways I bit off more than I can chew. If people want to take this concept in other directions or expand it, that would be amazing for the future of the community and for anyone looking for something like this.

**Why did you make this mod?**
I've played Minecraft SMPs for almost a decade, and Minecraft's game design can only take servers so far. Players like different things, and balancing that is really hard on server owners. This mod aims to avoid some of the bigger problems with PvP on servers: players who aren't as good at PvP, or who simply don't want to be jumped. I know it isn't perfect, but in testing it has made things much more streamlined, given players more chances to have fun, and made SMPs much easier to manage.

---

## Future plans

- Tournament support
- Support for every version from 1.21 to 26.3
- Paper and Spigot support
