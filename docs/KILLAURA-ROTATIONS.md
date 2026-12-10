# KillAura rotation study

`killaura-rotation` is an opt-in, local recorder, not a detector. It never produces violations,
alerts, damage changes, setbacks, or punishments. It does not change [`killaura-model` v2](KILLAURA-MODEL.md),
`killaura`, or `aim`. No player data is sent to an inference service.

## Capture on a test server

In `plugins/VAPlus/config.yml`, add or update `killaura-rotation` under the existing `checks:`
section and opt in **one consenting test account**:

```yaml
checks:
  killaura-rotation:
    enabled: true
    options:
      log-only: true
      capture-player: "TestAccount"
```

Run `/ac reload`. Use a native 1.21.2–1.21.x client and server (e.g. 1.21.8), and fight a
tracked player. The recorder requires **observed** `CLIENT_TICK_END` boundaries, not just a
reported protocol version. It uses the existing attack dispatch; the newer dedicated `ATTACK`
packet (26.1) is not currently dispatched. The test account must not have VA+'s bypass permission.

Files appear in `plugins/VAPlus/rotation-captures/<random-session-id>.jsonl` after the first
captured attack. Each reconnect or `/ac reload` starts a new file. Let the last few client ticks
arrive before ending a run, then disable the recorder and reload. Keep each file to one verified
mode/label; do not rely on pre-existing anticheat flags to label a session. Files contain relative
tick offsets, signed angle deltas, protocol, and an approximate horizontal aim miss. They do not
contain account names, player UUIDs, target IDs, IPs, or world positions. Delete recordings when
they are no longer needed. The async writer has a bounded queue and a 20,000-row cap per plugin run;
I/O failures and the cap are reported when recording stops, and queue loss is reported on plugin
shutdown. In these cases the files do not represent the full run.

## What qualifies for comparison

- The window covers three client ticks before and after an attack, as well as the attack tick.
  The anchor is an incoming attack packet against a tracked player, not a confirmed damage event.
  The file preserves whether a look on the attack tick arrived before or after the attack packet.
- Only actual rotation-bearing movement packets produce a look. Missing updates are not zeros.
  Multiple looks or attacks in a tick, target switches, timing gaps, and unsafe angle samples make
  the window diagnostic. Known server corrections, exemptions, combat mitigation by existing checks,
  and resets discard pending data. The timing filter uses packet arrival times and cannot prove
  that a tick boundary was never lost.
- The offline comparison uses only non-overlapping windows with all three actual looks on **each**
  side of the attack and `yawMiss=0` at receipt. `yawMiss` uses the horizontal allowance of a
  tracked snapshot; it does not prove a hitbox hit, handle all view uncertainty, or reproduce v2's
  eight-attack decision. The first look on each side anchors the next two deltas. The script compares
  how turning speed and direction change without assuming a value across a gap. It does not reuse
  the `aim` mouse-grid signal as independent evidence.

Trainer schema-v1 files have move packets but no explicit client tick boundaries. BotRecorder
files have client tick/frame snapshots, not a matching server packet stream. Neither format is
accepted as input for this study. Capture both legitimate and confirmed KillAura runs using the
same recorder and comparable PvP modes, versions, weapons, and latencies. Include fast legitimate
flicks. Use the same alias for **all** sessions by one human, even if they use different accounts
or play both labels.

```powershell
py -3 scripts/compare_killaura_rotations.py --legit player-a=clean-a.jsonl player-b=clean-b.jsonl --killaura player-a=aura-a.jsonl player-b=aura-b.jsonl
```

The script first prints coverage of the **recorded** attacks, including missing looks and filtered
windows, so a sparse recording is not mistaken for a clean result. It only reports a comparison
for known protocols with at least two distinct players per label, each with a session of at least
eight usable windows.
An offline, nearest-centroid baseline holds out **all** sessions of the tested player. It writes
no model, and its results are neither live detection nor false-positive rates. To measure gain
over v2 rather than separation in this aim-aligned subset, compare against paired v2 results on
the same held-out test sessions before considering any enforcement.
