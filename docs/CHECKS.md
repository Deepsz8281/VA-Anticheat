# Checks

VA+ has 73 checks in five categories. The **id** is the key under `checks:` in `config.yml` and the
name used by `/ac debug`.

Checks marked *experimental* are heuristic. Their alerts use the `alert-experimental` message, so
staff can tell them apart. Run them with `options.log-only: true` first (see
[Configuration](CONFIGURATION.md#per-check-settings)).

Some checks need data that only 1.21.2+ clients send (tick-end and player-input packets). They are
marked *1.21.2+*; older clients are simply not judged by them.

## Movement

Default profile `movement`. Movement checks can set the player back.

| Id | Name | Detects | Notes |
|---|---|---|---|
| `speed` | Speed | Horizontal movement faster than the simulation or the physical limit allows | Limit signal 1.21.2+ |
| `fly` | Fly | Vertical movement the movement simulation cannot explain (fly, glide, fast fall) | |
| `prediction` | Prediction | Fresh growth in cumulative position error beyond the engine's accumulated uncertainty | experimental; a stale residual does not count again |
| `nofall` | NoFall | On-ground claims that contradict the simulated ground state; a spoof that cancels fall damage flags at once | |
| `step` | Step | Rising more than step height or jump velocity in one tick | |
| `fastladder` | FastLadder | Climbing ladders, vines or scaffolding faster than vanilla | |
| `highjump` | HighJump | Jumping higher than the jump velocity allows (high jump, air jump) | |
| `spider` | Spider | Climbing walls without a climbable block | experimental |
| `jesus` | Jesus | Standing or walking on water or lava | experimental |
| `phase` | Phase | Moving into or through solid blocks | experimental |
| `noslow` | NoSlow | Full speed while using an item | experimental |
| `sprint` | Sprint | Sprinting without forward input, with 6 or less food, started while blind, into a wall, while gliding or in shallow water | omni and wall 1.21.2+ |
| `velocity` | Velocity | Hit and explosion knockback that does not show up in the movement (anti-KB), also with a hit back, a sneak toggle or a faked collision flag in the knockback tick; knockback markers split around a movement every time flag | Distance signal partly 1.21.2+ |
| `elytra` | Elytra | Gliding that hovers or keeps climbing without a boost; glide starts vanilla refuses (already gliding, without jump, too often, without elytra, flying, on the ground, levitation, vehicle, water) | experimental, jump and frequency 1.21.2+ |
| `vehicle` | Vehicle | BoatFly, vehicle speed, mount high jump, impossible steering, mount jumps and paddle packets | experimental |
| `noweb` | NoWeb | Moving through cobwebs or sweet berry bushes without the vanilla slowdown | experimental, log-only by default |
| `entityspeed` | EntitySpeed | Ridden horses, donkeys and mules faster than their own speed attribute allows | experimental, log-only by default |
| `safewalk` | SafeWalk | Stopping at block edges without sneaking (SafeWalk), sneak taps always at the last moment (Eagle) | experimental, 1.21.2+, log-only by default |
| `antihunger` | AntiHunger | Running faster than the walking maximum on the ground without telling the server about the sprint (no food cost) | experimental, log-only by default, 1.21.2+ |

## Combat

Default profile `combat`. Packet-based combat checks only judge targets the server actually sent to the player.

| Id | Name | Detects | Notes |
|---|---|---|---|
| `reach` | Reach | Attacks from beyond vanilla reach (lag-compensated; held ping markers are judged against the whole history) | |
| `hitbox` | Hitbox | Hits whose target box the look ray does not touch (hitbox expansion such as Meteor's Hitboxes, also when most hits land normally) | experimental, 1.21.2+ |
| `killaura` | Killaura | Attacks outside the look direction, while using items, in GUIs or without swing | experimental |
| `killaura-model` | KillAura Model | [Similarity to recorded KillAura aim and timing patterns](KILLAURA-MODEL.md) | experimental, opt-in, log-only |
| `killaura-rotation` | KillAura Rotation Capture | [Local look-packet sequences around PvP attacks](KILLAURA-ROTATIONS.md) | opt-in for one test account, log-only required; no flags |
| `aim` | Aim | Rotations off the mouse grid, locked on the hitbox centre or snapping back | experimental |
| `silentrotation` | SilentRotation | Sent rotations that differ from the camera | experimental, movement signal 1.21.2+ |
| `triggerbot` | Triggerbot | Attacks the instant the crosshair reaches a target | experimental |
| `autoclicker` | Autoclicker | Inhumanly constant click rates | experimental |
| `criticals` | Criticals | Attacks after a faked take-off (packet crits), or after a same-tick burst of in-place airborne packets (Meteor Packet/NCP/mace crit modes, 1.21.2+ clients) | experimental |
| `mace` | Mace | Mace hits backed by a fake fall | experimental |
| `interact` | Interact | Interacting with the own entity, hit points outside the target, several hit points per tick | |
| `baritone` | Baritone | Bot-like pitch-only rotations off the mouse grid | experimental |
| `through-wall` | ThroughWall | Hits on players fully behind opaque blocks | experimental |
| `cobweb-cover` | CobwebCover | Direct attacks blocked by full cobweb cover | on by default; server rule, not proof of cheating; alerts and logs without combat mitigation |
| `esp` | ESP | Keeps aiming at players hidden behind blocks | experimental |
| `backtrack` | Backtrack | Round trip that rises only while fighting (backtrack, combat fake lag) | experimental, log-only by default |
| `keepsprint` | KeepSprint | No x0.6 slowdown after a full-strength sprint hit on a player | experimental, log-only by default, 1.21.2+ |
| `autopot` | AutoPot | Silent look-down throws: the pitch snaps to the feet for an item use and snaps back (auto potion, auto soup) | experimental, log-only by default |
| `crystalaura` | CrystalAura | Repeated instant crystal attacks and clean placement/break cycles on the same base | experimental, log-only by default; the loop requires log-only and client tick ends (1.21.2+) |
| `interactreach` | InteractReach | Right-clicking entities (vehicles, villagers, armor stands) beyond the entity interaction range | experimental, log-only by default |

**CrystalAura diagnostics:** `/ac debug crystalaura <player>` distinguishes `spawn-reaction` from
`place-break-loop`. The latter covers automation such as
[Argon's AutoCrystal](https://github.com/LvStrnggg/argon/blob/738e75f0623581ffbbc116656835352f8df9eb22/src/main/java/dev/lvstrng/argon/module/modules/combat/AutoCrystal.java):
it pairs a main-hand block use with a crystal spawn at that base and looks for both fast attacks
after spawn receipt and fast replacements after removal receipt. Normal action swings are allowed;
extra clicks, mismatched crystals and timing gaps break the chain. It does not use ping or CPS alone.
The packet match does not prove who placed a crystal, and skilled manual Crystal PvP can look
similar. The new signal is for observation only, not proof of a cheat or a client fingerprint.

## Packet

Default profile `packet`.

| Id | Name | Detects | Notes |
|---|---|---|---|
| `badpackets` | BadPackets | Invalid or duplicate packets, including block sequences and inconsistent resource-pack replies (see config for all signals) | some signals 1.21.2+; pre-use movement re-syncs and server-forced slot changes are accounted for |
| `timer` | Timer | Client ticks faster or slower than real time, several movement packets per tick, banking time by withholding pings | tick order and negative 1.21.2+; the pre-use position re-sync and teleport answers are not counted as extra movement |
| `blink` | Blink | Movement packets held back and released in a burst | experimental |
| `post` | Post | Attacks and interactions sent after the movement packet of the same tick | experimental, 1.21.2+ |
| `multiactions` | MultiActions | Digging or swinging while using an item, closing GUIs while moving, block and entity in one tick, acting while rowing | experimental |
| `chat` | Chat | Blank suggestion requests, untrimmed or slash chat messages, chatting while moving or with hidden chat | moving 1.21.2+ |
| `clientbrand` | ClientBrand | Blocked (configurable) or malformed client brands | |
| `clientmods` | ClientMods | Cheat clients and forbidden mods announced by brand or registered plugin channels (Wurst, Meteor, LiquidBounce, Aristois, Impact, Future, Inertia, Sigma, RusherHack, World Downloader, Baritone, Freecam, X-Ray); a channel match kicks with a "remove this mod" message, a brand-only match is flagged without a kick unless `kick-on-brand: true` (brand patterns are substrings); flags a faked vanilla brand | |
| `packetorder` | PacketOrder | Contradictory action order, skipped marker answers and chunk acknowledgements without an outstanding batch | experimental; timing rules score at most once per observed tick (1.21.2+); slot timing is debug only |
| `pingspoof` | PingSpoof | Keep-alive and ping-marker round trips that disagree (fake ping, held transactions) | experimental, log-only by default |
| `antiafk` | AntiAFK | Swings, jumps or spins repeated with clock precision (AFK bots) | experimental, log-only by default |
| `norotate` | NoRotate | Answering a server teleport with the old rotation instead of the teleport's | log-only by default |
| `crasher` | Crasher | Packets that can only lag or crash the server (they are dropped): floods, oversized packets, invalid clicks, books, positions beyond the world limit, creative packets outside creative, lectern clicks, negative sequences, bundle indexes, long anvil names | |

**Argon-related BadPackets signals** require matching client and server protocol numbers:

- `signal=anchor-sequence`: a zero-sequence main-hand use on a confirmed respawn anchor after a
  positive sequence. A pending or unknown anchor cannot produce this label. The sample is not
  counted again as a generic `sequence` violation.
- `signal=pack-spoof`: an accept/load pair using the player's UUID, which must not match any pack ID
  offered in configuration or play. The server must have observed offer history since login and
  recently sent a play offer with no matching reply. Reports at most once per connection.

These patterns came from an Argon source review, not a live packet capture. They identify packet
behavior, not a specific client. PacketOrder likewise uses actual sent chunk batches rather than
pong timing and preserves the context of two-hand fallback across a pre-use movement re-sync.

## World

Default profile `world`.

| Id | Name | Detects | Notes |
|---|---|---|---|
| `scaffold` | Scaffold | Invalid faces, implausible face/cursor/reach geometry, confirmed air clicks and different confirmed targets or faces with the same hand in one observed tick | experimental; geometry needs known eye history and stable world/attributes; `ray`, `snap` and `duplicate-rotation` are debug only |
| `breaking` | Breaking | Digging air or liquids, invalid faces, without swing, hidden faces, crafted aborts | |
| `blockreach` | BlockReach | Digging blocks beyond the interaction range | |
| `nuker` | Nuker | Several blocks per tick or blocks outside the crosshair | Multi signal 1.21.2+ |
| `fastbreak` | FastBreak | Breaking blocks faster than vanilla allows | |
| `fastplace` | FastPlace | Placing blocks faster than a vanilla client can click | |
| `fastuse` | FastUse | Item uses faster than a vanilla client can send them | 1.21.2+ |
| `ghosthand` | GhostHand | Block interactions through a wall of opaque blocks | experimental |
| `freecam` | Freecam | Block interactions that do not match the look direction | |
| `freecam-pattern` | FreecamPattern | Frozen head rotation and body while movement keys are held; places baits | experimental, ghost-input 1.21.2+ |
| `freecam-bait` | FreecamBait | Digs towards fake blocks buried in rock that are only visible through walls | experimental |
| `xray` | Xray | Mining ores that were completely hidden; can also hide them | experimental |
| `autofish` | AutoFish | Reeling in bites with inhumanly fast or constant reaction times | experimental, log-only by default |
| `tower` | Tower | Pillaring straight up faster than jumping allows | experimental, log-only by default, 1.21.2+ |

## Inventory

Default profile `inventory`.

| Id | Name | Detects | Notes |
|---|---|---|---|
| `inventorymove` | InventoryMove | Moving or turning while a container is open | experimental |
| `cheststealer` | ChestStealer | Emptying containers inhumanly fast or evenly | experimental |
| `autoarmor` | AutoArmor | Superhuman armor, totem and offhand handling | experimental |
| `autototem` | AutoTotem | Repeated rapid totem equips with consistent delays | experimental, log-only by default |
| `autotool` | AutoTool | A known hotbar slot switch, attack or dig start, and return to the original slot in one observed tick | experimental, 1.21.2+, log-only by default; `same-tick` is debug only |
| `inventorymanager` | InventoryManager | Sorting or cleaning the own inventory in bursts or a machine-even cadence | experimental, log-only by default |

## Not a check: protections

| Feature | Config | What it does |
|---|---|---|
| Anti health indicator | `anti-health-indicator` | Hides health, absorption, armor values, equipment details and game modes of others |
| Anti xray | `checks.xray.options.obfuscate` | Replaces fully enclosed ores in chunk packets |
| Anti ESP: players | `checks.esp.options.hide-players` | Parks players the viewer cannot see far away on its client, so ESP, tracers and freecam show nothing (1.21.2+ server and client; a riding viewer looks from its vehicle; never spectators, passengers, glowing or players within `hide-min-distance`) |
| Anti ESP: containers | `checks.xray.options.hide-containers` | Sends roofed chests, barrels, shulker boxes, ender chests, spawners, hoppers, droppers and dispensers as a fake block until the viewer could see them; always real within `container-safe-distance` |
| Crasher | `checks.crasher` | Drops crash and lag packets before the server handles them |
| Combat mitigation | `mitigation.combat` | Drops a player's attacks for a moment after an eligible combat violation at or above `min-vl` (not CobwebCover or shadow flags); the checks keep judging them |
| Cobweb melee cover | `combat-rules.block-attacks-through-cobwebs` | Cancels player melee and sweep hits when intervening cobwebs fully cover the target hitbox. Allows visible edges and skips unverifiable cover without loading chunks or reading other regions. Direct attempts flag once via `cobweb-cover`; damage-only paths and sweep hits do not flag. On by default, with no default punishment. |
| Replay recording | `-Dvaplus.record=<file>` | Records movement, attacks, block interactions and server block changes for the replay harness |
