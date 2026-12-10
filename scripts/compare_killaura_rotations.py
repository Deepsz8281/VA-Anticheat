#!/usr/bin/env python3
"""Compare local VA+ rotation captures from verified PvP sessions, without writing a model."""

import argparse
import json
import math
from collections import Counter, defaultdict
from collections.abc import Sequence
from dataclasses import dataclass
from pathlib import Path
from statistics import mean, median
from uuid import UUID


SIDE_TICKS = 3
WINDOW_TICKS = 2 * SIDE_TICKS + 1
MIN_WINDOWS = 8  # coverage floor, not a cheat threshold
LABELS = ('legit', 'killaura')
STATUSES = ('COMPLETE', 'NO_TICK_END', 'TIMING_GAP', 'MULTIPLE_LOOKS', 'MULTIPLE_ATTACKS',
            'TARGET_SWITCH', 'UNSAFE_LOOK')
Vector = tuple[float, ...]


@dataclass(frozen=True)
class Session:
    path: Path
    player: str
    label: str
    key: UUID
    protocol: int
    coverage: Counter[str]
    vector: Vector | None


def numeric(value: object, low: float, high: float) -> bool:
    return type(value) in (int, float) and low <= value <= high


def decode(row: object) -> tuple[UUID, int, int, str, float, dict[int, tuple[float, float]]]:
    if (not isinstance(row, dict) or row.get('kind') != 'killaura-rotation'
            or type(row.get('schemaVersion')) is not int or row['schemaVersion'] != 1
            or not isinstance(row.get('session'), str)
            or type(row.get('protocol')) is not int or type(row.get('tick')) is not int or row['tick'] < 0
            or row.get('status') not in STATUSES or not numeric(row.get('yawMiss'), 0.0, 1.0)
            or row.get('centerLook') not in ('NONE', 'BEFORE_ATTACK', 'AFTER_ATTACK')
            or not isinstance(row.get('looks'), list)):
        raise ValueError('expected VA+ rotation capture schema v1')

    looks = {}
    previous = -SIDE_TICKS - 1
    for sample in row['looks']:
        if (not isinstance(sample, list) or len(sample) != 3 or type(sample[0]) is not int
                or not previous < sample[0] <= SIDE_TICKS or not numeric(sample[1], -180.0, 180.0)
                or not numeric(sample[2], -180.0, 180.0)):
            raise ValueError('invalid or unordered rotation sample')
        previous, yaw, pitch = sample
        looks[previous] = (yaw, pitch)
    if (row['status'] != 'COMPLETE' and looks) or (0 in looks) != (row['centerLook'] != 'NONE'):
        raise ValueError('inconsistent diagnostic status or centre look')
    return UUID(row['session']), row['protocol'], row['tick'], row['status'], row['yawMiss'], looks


def features(looks: dict[int, tuple[float, float]]) -> Vector | None:
    before, after = range(-SIDE_TICKS, 0), range(1, SIDE_TICKS + 1)
    if any(offset not in looks for part in (before, after) for offset in part):
        return None
    result = []
    for part in (before, after):
        # The first actual look anchors the following two deltas. Its own delta may start
        # outside this run. Never differentiate across a missing look or across the attack.
        _, left, right = (looks[offset] for offset in part)
        a, b = math.hypot(*left), math.hypot(*right)
        total = a + b
        if total > 0:
            result.extend(((b - a) / total, math.hypot(right[0] - left[0], right[1] - left[1]) / total))
        else:
            result.extend((0.0, 0.0))  # two genuine zero-delta observations, not missing data
    return tuple(result)


def read_session(path: Path, player: str, label: str) -> Session:
    key = protocol = None
    last_tick = last_window = -WINDOW_TICKS
    coverage: Counter[str] = Counter()
    vectors = []
    with path.open(encoding='utf-8-sig') as stream:
        for line_number, line in enumerate(stream, 1):
            if not line.strip():
                continue
            try:
                session, version, tick, status, yaw_miss, looks = decode(json.loads(line))
                if key is None:
                    key, protocol = session, version
                if key != session or protocol != version or tick <= last_tick:
                    raise ValueError('mixed capture sessions, duplicate or unordered attack ticks')
            except ValueError as error:
                raise ValueError(f'{path.name}:{line_number}: {error}') from error
            last_tick = tick
            coverage[status] += 1
            if status != 'COMPLETE' or yaw_miss != 0.0:
                continue
            coverage['yaw-fit'] += 1
            vector = features(looks)
            if vector is None:
                coverage['missing-looks'] += 1
            elif tick - last_window < WINDOW_TICKS:
                coverage['overlap'] += 1
            else:
                last_window = tick
                vectors.append(vector)
    if key is None:
        raise ValueError(f'{path.name}: no capture rows')
    coverage['usable'] = len(vectors)
    vector = tuple(map(median, zip(*vectors))) if len(vectors) >= MIN_WINDOWS else None
    return Session(path, player, label, key, protocol, coverage, vector)


def centroids(sessions: Sequence[Session], held_out: str) -> dict[str, Vector]:
    by_player: dict[tuple[str, str], list[Vector]] = defaultdict(list)
    for session in sessions:
        if session.player != held_out and session.vector is not None:
            by_player[session.label, session.player].append(session.vector)
    by_label: dict[str, list[Vector]] = defaultdict(list)
    for (label, _), samples in by_player.items():
        by_label[label].append(tuple(map(mean, zip(*samples))))
    return {label: tuple(map(mean, zip(*vectors))) for label, vectors in by_label.items()}


def report(sessions: Sequence[Session]) -> None:
    print('Only yaw-fit attacks (yawMiss=0 at receipt); not the full v2 window or a live flag rate.')
    for session in sessions:
        counts = session.coverage
        reasons = ', '.join(f'{status}={counts[status]}' for status in STATUSES[1:] if counts[status])
        detail = f'; {reasons}' if reasons else ''
        print(f'{session.path.name} [{session.player}, {session.label}, protocol {session.protocol}]: '
              f'{counts["COMPLETE"]}/{sum(counts[s] for s in STATUSES)} complete; '
              f'{counts["yaw-fit"]} yaw-fit, {counts["missing-looks"]} missing looks, '
              f'{counts["overlap"]} overlapping, {counts["usable"]} usable{detail}')

    protocols: dict[int, list[Session]] = defaultdict(list)
    for session in sessions:
        protocols[session.protocol].append(session)
    for protocol, group in sorted(protocols.items()):
        cases = [s for s in group if s.vector is not None]
        players = {label: {s.player for s in cases if s.label == label} for label in LABELS}
        if protocol <= 0 or any(len(players[label]) < 2 for label in LABELS):
            print(f'Protocol {protocol}: no independent holdout; need a known protocol and '
                  f'at least two distinct players per label with {MIN_WINDOWS}+ usable windows per session.')
            continue
        print(f'Protocol {protocol}: leave-one-player-out; each line is a separate session.')
        outcomes: Counter[tuple[str, str]] = Counter()
        for session in cases:
            fit = centroids(cases, session.player)
            legit = math.dist(session.vector, fit['legit'])
            aura = math.dist(session.vector, fit['killaura'])
            predicted = 'tie' if math.isclose(legit, aura, abs_tol=1e-12) else ('killaura' if aura < legit else 'legit')
            outcomes[session.label, predicted] += 1
            print(f'  {session.path.name}: {session.label} -> {predicted}')
        for label in LABELS:
            print(f'  {label}: {outcomes[label, "legit"]} legit, {outcomes[label, "killaura"]} killaura, '
                  f'{outcomes[label, "tie"]} ties')


def main(argv: Sequence[str] | None = None) -> None:
    parser = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    for label in LABELS:
        parser.add_argument(f'--{label}', metavar='PLAYER=SESSION', action='extend', nargs='+', default=[],
                            help=f'verified {label} capture; use the same alias for all sessions by one person')
    args = parser.parse_args(argv)
    if not args.legit and not args.killaura:
        parser.error('supply at least one labelled capture')
    sessions, seen = [], set()
    try:
        for label in LABELS:
            for operand in getattr(args, label):
                player, _, path = operand.partition('=')
                if not player.strip() or not path:
                    raise ValueError(f'{operand!r}: expected PLAYER=SESSION')
                session = read_session(Path(path), player.strip().casefold(), label)
                if session.key in seen:
                    raise ValueError(f'{session.path.name}: same capture used more than once')
                sessions.append(session)
                seen.add(session.key)
        report(sessions)
    except (OSError, ValueError) as error:
        parser.error(str(error))


if __name__ == '__main__':
    main()
