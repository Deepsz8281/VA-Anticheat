# KillAura model (experimental)

`killaura-model` is a separate combat check. It does not change the rule-based `killaura` or `aim`
checks. The Java plugin loads a bundled similarity model fitted only to confirmed KillAura attacks.
It does not need Python, a client mod, or the training recordings at runtime.

The separate [rotation study](KILLAURA-ROTATIONS.md) can collect fresh look sequences without
changing this model or producing violations.

## Try it on a test server

The check is disabled by default. Add or update this section in `plugins/VAPlus/config.yml`:

```yaml
checks:
  killaura-model:
    enabled: true
    options:
      log-only: true
```

Run `/ac reload`, then use `/ac metrics killaura-model` for shadow flags or
`/ac debug killaura-model <player>` for individual window scores (`v2 similarity=…`). It will not score without
`log-only: true`. It never cancels attacks, sets back players, or runs configured punishments.
It uses VA+'s existing attack pipeline, which handles the 1.21.x entity interaction packet but
does not currently dispatch the dedicated `ATTACK` packet introduced in 26.1.

The model scores non-overlapping windows of eight attacks on the same tracked player. Its inputs
are the mean horizontal aim error beyond a conservative hitbox allowance, the average gap between
attack packets, and the variation of those gaps. An immediate look update can excuse an apparent
miss. Two consecutive windows need both a high score and aim error to produce a report; cadence
alone is not sufficient. The score is closeness to the nearest of up to eight learned profiles on
a 0–1 scale. Each profile averages a group of training windows. A high score is not proof of
cheating, and a low score does not establish that a player is legitimate.

## Training and held-out coverage

All 629 attacks in the three test-bot recordings were confirmed as KillAura, including the 42
with a matched vanilla client action. No client-action markers or pre-existing trainer flags were
used for labels or features. One incomplete final JSON line was ignored; no complete attack was lost.

| Session start (UTC) | KillAura attacks | Complete windows | Windows passing the aim gate | Candidate windows when this session was held out |
|---|---:|---:|---:|---:|
| 19:40:40 | 272 | 33 | 3 | 3 / 33 |
| 19:43:04 | 297 | 35 | 24 | 2 / 35 |
| 19:45:30 | 60 | 7 | 2 | 0 / 7 |
| Total | 629 | 75 | 29 | 5 / 75 |

Each holdout refit uses only the other two sessions. The counts measure how many individual
KillAura windows met both the similarity and aim requirements, not how many live alerts would
fire. Most windows did not meet both requirements, and one session had no candidate windows.
All recordings came from the same lab with an empty hand. No verified cheat-free PvP sessions were
available, so the false-positive rate is unknown. Compare against separate cheat-free and KillAura
sessions across players, weapons, and latencies before drawing conclusions about live accuracy.

## Retrain locally

The trainer uses only the Python 3.10+ standard library. Supply only confirmed KillAura sessions to
`--killaura`; all bot attacks in those files are treated as KillAura. Do not use mixed recordings.
Optional `--legit clean-one.jsonl clean-two.jsonl` inputs must be separate, verified cheat-free
sessions. They are used only for comparison, never for fitting or setting the threshold. Holdouts
always exclude an entire session, not a random subset of its windows.

```powershell
py -3 scripts/train_killaura.py --killaura aura-one.jsonl aura-two.jsonl --output src/main/resources/models/killaura-v2.properties
mvn -B clean package
```

The resulting JAR contains the aggregated similarity profiles, not the raw recordings.
