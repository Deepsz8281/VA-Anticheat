# VA-Anticheat

[![CI](https://github.com/Deepsz8281/VA-Anticheat/actions/workflows/ci.yml/badge.svg)](https://github.com/Deepsz8281/VA-Anticheat/actions/workflows/ci.yml)

Prediction-based anticheat for Paper, Purpur and Folia, focused on movement and combat.
Built on [PacketEvents](https://github.com/retrooper/packetevents).

## Features

- **Movement simulation** that replays vanilla physics per tick and flags what no legal input explains
- **73 checks** in five categories, with per-check settings
- **Anti health indicator**: hides health, absorption, armor values, equipment details and game modes of other
  entities from cheat clients
- **Anti ESP / anti freecam**: players behind walls and buried containers stay hidden from the client
  until it could see them
- **Client mod blocking**: cheat clients and forbidden mods that announce themselves by brand or
  plugin channel are flagged; a blocked channel kicks with a "remove this mod" message
- **Xray obfuscation**, setbacks, violation logs (SQLite or MySQL/MariaDB) and a profiler
- Reload everything at runtime with `/ac reload`

## Checks

| Category | Checks |
|---|---|
| Movement | Speed, Fly, Prediction, NoFall, Step, HighJump, FastLadder, Spider, Jesus, Phase, NoSlow, Sprint, Velocity, Elytra, Vehicle, NoWeb, EntitySpeed, SafeWalk, AntiHunger |
| Combat | Reach, Hitbox, Killaura, KillAura Model, KillAura Rotation Capture, Aim, SilentRotation, Triggerbot, Autoclicker, Criticals, Mace, ThroughWall, ESP, Interact, Baritone, Backtrack, KeepSprint, AutoPot, CrystalAura, InteractReach |
| Packet | BadPackets, Timer, Blink, Post, Crasher, MultiActions, PacketOrder, Chat, ClientBrand, ClientMods, PingSpoof, AntiAFK, NoRotate |
| World | Scaffold, Nuker, BlockReach, Breaking, FastBreak, FastPlace, FastUse, GhostHand, Freecam, FreecamPattern, FreecamBait, Xray, AutoFish, Tower |
| Inventory | InventoryMove, ChestStealer, AutoArmor, AutoTotem, AutoTool, InventoryManager |

Every check can be tuned or disabled under `checks.<id>` in `config.yml`.

New and experimental checks ship in shadow mode (`options.log-only: true`): they alert and log but
never set back or punish. Watch them with `/ac metrics <check>` on your server and remove
`log-only` once the false-positive rate is acceptable. Shipped in shadow mode: NoWeb, EntitySpeed,
SafeWalk, AntiHunger, Backtrack, KeepSprint, AutoPot, CrystalAura, InteractReach, PingSpoof,
AntiAFK, NoRotate, AutoFish, Tower, AutoTotem, AutoTool, InventoryManager.

The experimental [KillAura model](docs/KILLAURA-MODEL.md) is opt-in and only runs in shadow mode.
The separate [rotation capture](docs/KILLAURA-ROTATIONS.md) only records local test data; it never flags.

ClientMods kicks only when a blocked plugin channel is registered. A match on the client brand
alone is flagged without a kick, because brand patterns match anywhere in the brand; set
`checks.clientmods.options.kick-on-brand: true` to kick on brand matches too.

Anti-health-indicator prevention is configured separately under `anti-health-indicator`.
Health scoreboards rendered as numbers need their objective names listed in
`anti-health-indicator.scoreboard-objectives`; HEARTS objectives are recognized automatically.
See [behavior, exceptions and the live-test checklist](docs/research/anti-health-indicator.md).

## Requirements

- Paper, Purpur or Folia 1.21+ (including 26.x)
- [PacketEvents](https://modrinth.com/plugin/packetevents) 2.14+
- Java 21

## Installation

1. Download or build `VAPlus-<version>.jar`.
2. Put it and PacketEvents into the server's `plugins/` folder.
3. Start the server and edit `plugins/VAPlus/config.yml` and `messages.yml`.

The full walkthrough (permissions, database, updating, troubleshooting) is in the
[Installation Guide](docs/INSTALLATION.md).

## Documentation

| Page | Contents |
|---|---|
| [Installation Guide](docs/INSTALLATION.md) | Requirements, installing, first start, database, updating, troubleshooting |
| [Configuration](docs/CONFIGURATION.md) | Global settings, per-check settings, punishments, anti health indicator, storage |
| [Checks](docs/CHECKS.md) | All checks with id, category and what they detect |
| [Commands and Permissions](docs/COMMANDS.md) | `/ac` sub-commands and permission nodes |

## Building

Requires Java 21 and Maven 3.9+.

```sh
git clone https://github.com/Deepsz8281/VA-Anticheat.git
cd VA-Anticheat
mvn -B package
```

The jar is written to `target/`.

### Developer build

`mvn -B -Pdev package` builds `target/VAPlus-<version>-dev.jar`. It adds `/spawnbot` (permission
`ac.dev.spawnbot`, op): real server-side test players that stand AFK, take vanilla damage and
knockback but never die, and heal after 3 seconds without damage. The anticheat ignores them.
`/spawnbot [name]`, `/spawnbot remove <name|all>`, `/spawnbot list`. Paper/Purpur only (not Folia).
Never run the developer jar on a production server.

## Commands

| Command | Description |
|---|---|
| `/ac alerts` | Toggle alerts |
| `/ac info <player>` | Show a player's state and violations |
| `/ac brand <player>` | Show which client (brand, mod channels) and version a player uses |
| `/ac logs <player> [page]` | Show the violation log |
| `/ac profile` | Show check timings |
| `/ac metrics [check\|reset]` | Flags per check and engine state; with a check: false-positive view (shadow flags, single-flag players, top players) |
| `/ac debug <check\|all> [player]` | Debug output of checks |
| `/ac reload` | Reload `config.yml` and `messages.yml` |

Aliases: `/vaplus`, `/anticheat`.

## Permissions

| Permission | Default | Description |
|---|---|---|
| `ac.alerts` | op | Receive alerts, view player info and logs |
| `ac.admin` | op | Reload, profile, metrics and debug (includes `ac.alerts`) |
| `ac.bypass` | false | Exempt from all checks |
| `ac.healthindicator.bypass` | false | See real health and equipment of other entities |
