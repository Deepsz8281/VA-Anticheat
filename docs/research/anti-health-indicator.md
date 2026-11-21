# Anti-health-indicator prevention

## Integration

`HealthIndicatorModule` runs last in VA+'s outbound tracker list. The existing
`OutboundStateListener` skips cancelled packets and invokes it at MONITOR priority;
VA+'s preceding trackers and detection checks still consume the real packet values.
This is information suppression, **not a detection check**: viewing a health value
cannot be inferred from incoming packets, so this module produces no violations,
punishments or setbacks.

Settings live in the top-level `anti-health-indicator` section in
`src/main/resources/config.yml`. They are part of the validated configuration
snapshot and are applied atomically with `/ac reload`. It is independent of
category switches and the detection bypass `ac.bypass`. The explicit permission
`ac.healthindicator.bypass` receives real data (default: false; permission changes
are refreshed by the existing connection listener).

## Packet channels and defaults

* Entity metadata: living entities get fake positive health, players get zero
  absorption and score, and air supply is hidden. Defaults include mobs
  (`players-only: false`) and randomized positive health (`health.randomize: true`).
  For a fixed player-only filter, set `players-only: true` and
  `health.randomize: false`.
* Equipment: optional stack amount, durability and enchantment obfuscation; existing
  defaults enable these. The own equipment is untouched and broken elytras retain
  their damage.
* Player-info updates: optional game-mode obfuscation; spectators and the viewer's
  own entry remain unchanged.
* Scoreboard objectives and score updates: automatically recognize the HEARTS
  render type. Other players' score values become -1. The viewer's own scores,
  unrelated objectives and removal packets are preserved. Protected scores have
  custom entry display names and number formats stripped because these components
  may contain the real number independently of the numeric score. Protected
  objective number formats are stripped as well.
* Own food saturation: optional, **off by default**. Own health/food values are not
  changed by health protection.

### Numeric health scoreboards

The objective packet includes the render type but **not the server-side criterion**.
An integer-rendered objective with criterion `health` cannot be distinguished from
kills or money using packet data alone. List its exact name explicitly:

```yaml
anti-health-indicator:
  enabled: true
  hearts-scoreboard: true
  scoreboard-objectives: [health, hp]
```

Only list health objectives. The `hearts-scoreboard` switch controls both automatic
and explicitly configured objectives. Names are case-sensitive.

## Compatibility and state

* PacketEvents 2.14 decodes the server protocol, not the viewer's original client
  protocol. Health is index 9 on supported servers; player absorption/score are
  15/16 before 1.21.9 and 17/18 thereafter. Expected numeric types are checked.
* Only known, previously spawned living entities are eligible. Unknown and
  nonliving entities are not guessed at or modified.
* The viewer's own entity, its current mount, wolves, withers and ender dragons
  retain real entity metadata. Zero health is retained for death animations.
  Iron golems retain their visible crack stage instead of exact health.
* Real mount health is cached before rewriting and re-sent through the normal
  outbound pipeline on mount/dismount, preserving the rider's health bar.
* Bookkeeping continues while disabled or bypassed so enabling protection does
  not require re-spawning every entity. Destroy packets discard old IDs.
* Entity state clears immediately on join/respawn, not when a later latency marker
  acknowledges a world reset. Scoreboard state survives respawns and clears on a
  new join. Per-viewer state is released with `PlayerData` on disconnect.
* Metadata entries are copied before rewriting; references retained by earlier
  trackers keep the real values.

## Limitations and live checklist

Protection cannot erase values already received before enabling it; new settings
affect subsequent packets. Rejoin for a clean client cache when validating.
Deliberately public health scoreboards show fake remote values; this is an intended
visible change, not a promise of identical vanilla rendering. Arbitrary nametags,
chat messages, custom payloads and boss-bar text from other plugins are not parsed
for health information. Hurt animations, deaths and other normal combat cues still
allow clients to estimate health. Another plugin rewriting packets after VA+'s
MONITOR handler can also defeat this filter.

Automated tests exercise rewrite rules and PacketEvents send-event dispatch,
cancellation, self/unknown/nonliving entities, bypass/reload behavior, metadata
copying, objective lifecycle, explicit integer objectives, formatted score leaks,
entity-ID reuse, world resets and mount resynchronization. They do not establish
live Minecraft compatibility.

Before production rollout, test two viewers (one bypassed) on 1.21.1 and a server
with the 1.21.9+ metadata layout, including ViaVersion clients where used:

1. Damage, healing, absorption, totem pop and death; own HUD must remain correct.
2. HEARTS and numeric `health` objectives; unrelated and own scores must stay real.
3. Objective render-type changes, removal, fixed number formats and respawn.
4. Mount/dismount, wolf tails, boss visuals and iron-golem crack stages.
5. Equipment glint and durability, especially broken elytras and custom items.
6. Enable/disable/reload and dedicated bypass permission changes; check logs for
   outbound parsing errors and verify the receiving client's packets.

## Behavioral reference

User-supplied reference: [Bram1903/AntiHealthIndicator](https://github.com/Bram1903/AntiHealthIndicator),
revision `3faa951b8295b371d9f67e7838ad1406b36c5605` (GPL-3.0).
The inspected `MetadataSpoofer`, `ScoreboardSpoofer` and `MetadataIndex` describe
the relevant packet channels, server-version indexes and vanilla visual exceptions.
The explicit integer-objective handling and formatted-score filtering here extend
the examined reference behavior.
