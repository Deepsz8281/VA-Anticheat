# TruthfulAC combat comparison

Reviewed on 2026-11-19 against [TawnyE/TruthfulAC](https://github.com/TawnyE/TruthfulAC),
commit [`2f5bf5d97dea57c174b8d87e81dfbe8bf4c74f4b`](https://github.com/TawnyE/TruthfulAC/tree/2f5bf5d97dea57c174b8d87e81dfbe8bf4c74f4b).

This is a source-level comparison, **not** a measured detection-rate/false-positive benchmark.
The repository was archived at the time of review. References below are files under
`src/main/java/ret/tawny/truthful/checks/impl/combat/` at that commit.

## Decisions: no duplicate checks

| TruthfulAC signal | Existing VA+ coverage / decision |
| --- | --- |
| `killaura/KillAuraB.java`: sprint direction | Covered by `SprintCheck` (raw forward input) and `SilentRotationCheck` (stable yaw, plain ground, velocity grace). Keep those rather than adding an attack-time movement-vector threshold. |
| `KillAuraB`: KeepSprint, speed above 0.30 after a hit | Not ported. An attack packet is not proof of a successful sprint-knockback hit or of the exact slowdown phase. A fixed speed floor is not a vanilla physics proof. Correct support needs successful-hit correlation and attack slowdown candidates in prediction. |
| `killaura/KillAuraC.java`: snap then stop | Previously missing as a distinct heuristic. Added as optional `AimCheck` **snap-stop**, requiring independent attack-after-jump episodes, a next-tick stop on both axes and multiple complete batches. The file's comment mentions linear aim, but its implementation only tests snap/stop. |
| `killaura/KillAuraD.java`: pitch lock / vertical snap | Not ported. Horizontal swipes can legitimately leave pitch unchanged; vertical swipes can leave yaw unchanged. These are not proofs of silent rotation. Existing snap-return and movement-correlation checks remain. |
| `killaura/KillAuraE.java`: wall hits | Already `ThroughWallCheck` plus shared `BlockSight`, with unknown-world handling. TruthfulAC's target latency handling is useful but its single rewind sample and stepping along the look ray are not an unambiguous upgrade. VA+'s wall check still lacks a full acknowledged/interpolated target-history model; that remains a follow-up, not a claimed fix here. |
| `killaura/KillAuraF.java`: miniature critical jumps | Already `CriticalsCheck`, backed by prediction, head-room validation, attributes and velocity exemptions. No second flag for the same hop. |
| `killaura/KillAuraG.java`: 3 targets in 500ms / switch under 50ms | Already stronger evidence via `KillauraCheck`'s exact in-client-tick multi-target signal. Rapid legitimate target switching and network batching make a receive-time target-count rule unsafe as an additional flag. |
| `killaura/KillAuraH.java`: low variance, 50ms quantization, whole-number CPS | Regularity below the old 16-CPS gate was missing. Added optional **regular** to `AutoclickerCheck`, using longer independent windows and relative variance. Do **not** import 50ms quantization or whole-number CPS as evidence: ordinary client ticks create those patterns. |
| `aim/AimA.java`, `aim/AimB.java`: mouse-grid checks | Existing `AimCheck`/`SensitivityEstimator`. An unresolved grid is not evidence by itself (controllers/cinematic input); keep the learnt-grid policy. No duplicate GCD flag. |
| `aim/AimC.java`: constant yaw changes | Previously missing for grid-aligned scripted rotation. Added optional **constant** to `AimCheck`. Uses signed yaw **and** pitch deltas, comparison against the first sample, consecutive client ticks, at least 3 attack ticks and a longer streak. |
| `autoclicker/AutoClickerA.java`, `AutoClickerB.java`: relative variance / identical delays | Relative variance added to the existing autoclicker, not separate overlapping flags. Exact nanosecond timestamps are preserved. Pauses, exemptions and packet batches now break the sample session. |
| `autoclicker/AutoClickerC.java`, `AutoClickerD.java`: hard CPS / tiny delays | Not ported as cheat proofs. Human drag/butterfly clicking, hardware double clicks and batched packets can cross receive-time limits. |
| `autoclicker/AutoClickerE.java`: delay GCD | Not ported: client tick quantization can create the same grid. |
| `crystal/CrystalAuraA.java`, `anchor/AnchorAuraA.java`: fast place-break / charge-detonate | Not ported as receive-time flags. Fast crystal/anchor PvP and packet batching can be legitimate; positional matching alone does not prove automation. Existing combat angles, snap/lock, no-swing, Post and world-interaction checks remain. |

## Implementation

- `src/main/java/dev/vaplus/anticheat/check/impl/combat/CombatRotationPatterns.java`:
  bounded, allocation-free per-player pattern state composed into `AimCheck`.
- `AimCheck`: `constant` and `snap-stop` use the **existing Aim descriptor, buffer, VL,
  permissions, alerts and punishment pipeline**. No extra Check registrations.
- `AutoclickerCheck`: the original high-CPS test still uses its newest 20 samples.
  Optional `regular` uses up to 40 samples and adds at most one buffer increment per
  non-overlapping window. It ignores lower-CPS windows with at least 85% of intervals
  within 5ms of the 50ms tick grid.
- A gap over 500ms, an interval below 10ms, a non-increasing timestamp, exemption or
  settings reload clears autoclicker sample history. Invalid delays are not removed and
  then spliced into an artificially clean window. This protection is active by default.
- Aim patterns ignore extra rotation packets in the same tick, missing consecutive ticks,
  extreme yaw values, pitch near the clamp, teleports and vehicles. Isolated snap/stop
  episodes separated by more than 100 ticks do not accumulate.

## Configuration / safe rollout

The three new heuristics are **off by default**, both in code fallbacks and bundled YAML.
They are not impossible-input proofs: deliberate constant mouse movement or repeated
human flicks can match them. They have not been calibrated against live legitimate PvP.
Existing Aim/GCD/lock/snap and high-CPS behaviour stays enabled as before.

For an initial trial, set these options in `plugins/VAPlus/config.yml` and use `/ac reload`:

```yaml
checks:
  aim:
    options:
      log-only: true
      check-constant: true
      constant-min-ticks: 30
      check-snap-stop: true
      snap-stop-window: 8
      snap-stop-min: 6
  autoclicker:
    options:
      log-only: true
      check-regular: true
      regular-min-cps: 8.0
      regular-max-cv: 0.04
      regular-min-samples: 40
```

Merge these options into existing sections; do not replace the complete config.
`log-only` affects **the entire Aim/Autoclicker check**, including its existing signals.
It records alerts/logs/metrics but suppresses configured punishments and setbacks.
Use `/ac debug aim <player>` and `/ac debug autoclicker <player>` for inspection.

## Validation and limitations

`CombatRotationPatternsTest` covers constant signed rotations, changing/reversing deltas,
free look, short swipes, multiple packets per tick, skipped ticks, repeated stops, attack
ordering, moving pitch, isolated episodes, reset, clamps and disabled options.
`CombatPatternIntegrationTest` verifies integration into the existing Aim/Autoclicker
pipelines, independent timing windows, normal 50ms-grid input, noisy input, pauses,
exemptions, reload and bundled defaults. Existing combat tests exercise unchanged signals.

Synthetic tests establish intended software behaviour, **not** false-positive safety on
real servers. Randomized automation can bypass these heuristics; tick-quantized lower-CPS
automation is intentionally not distinguished from vanilla timing.

## Source and license

TruthfulAC's [`LICENSE.md`](https://github.com/TawnyE/TruthfulAC/blob/2f5bf5d97dea57c174b8d87e81dfbe8bf4c74f4b/LICENSE.md)
is a custom license with monetization, redistribution and attribution restrictions.
No TruthfulAC source files, method bodies, resources or dependencies were copied into
VA+. The changes implement the selected general detection concepts in VA+'s existing
architecture. This note records the research source; it is not a legal determination
about derivative-work status or distribution rights.
