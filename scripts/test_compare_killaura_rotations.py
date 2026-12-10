import contextlib
import io
import json
import tempfile
import unittest
from pathlib import Path
from uuid import uuid4

import compare_killaura_rotations as comparison


def row(key, tick, start=2, end=8, **updates):
    data = {'kind': 'killaura-rotation', 'schemaVersion': 1, 'session': str(key), 'protocol': 772,
            'tick': tick, 'status': 'COMPLETE', 'yawMiss': 0, 'centerLook': 'NONE',
            'looks': [[-3, 1, 1], [-2, start, 0], [-1, end, 0], [1, 1, 1], [2, end, 0], [3, start, 0]]}
    return data | updates


def write(path, rows):
    path.write_text(''.join(json.dumps(data) + '\n' for data in rows), encoding='utf-8')
    return path


class RotationComparisonTest(unittest.TestCase):
    def test_features_need_actual_neighbors_and_keep_temporal_order(self):
        _, _, _, _, _, looks = comparison.decode(row(uuid4(), 10))
        self.assertEqual(comparison.features(looks), (0.6, 0.6, -0.6, 0.6))
        looks[0] = (180, 90)  # centre packet order cannot affect either side
        self.assertEqual(comparison.features(looks), (0.6, 0.6, -0.6, 0.6))
        del looks[-3]  # the first delta is not used, but its actual look must anchor the other two
        self.assertIsNone(comparison.features(looks))

    def test_coverage_excludes_diagnostics_misses_missing_looks_and_overlapping_windows(self):
        with tempfile.TemporaryDirectory() as directory:
            key = uuid4()
            path = write(Path(directory) / 'test.jsonl', [
                row(key, 10), row(key, 11), row(key, 18, status='MULTIPLE_LOOKS', looks=[]),
                row(key, 19, looks=[]), row(key, 20, yawMiss=0.05), row(key, 21)])
            session = comparison.read_session(path, 'one', 'legit')
            self.assertEqual(session.coverage, {'COMPLETE': 5, 'MULTIPLE_LOOKS': 1, 'yaw-fit': 4,
                                                'overlap': 1, 'missing-looks': 1, 'usable': 2})
            self.assertIsNone(session.vector)

    def test_mixed_sessions_unordered_ticks_and_invalid_look_rows_are_rejected(self):
        key = uuid4()
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / 'test.jsonl'
            for second in (row(uuid4(), 20), row(key, 10), row(key, 20, looks=[[-2, 0, 0], [-2, 0, 0]]),
                           row(key, 20, looks=[[1, float('inf'), 0]]), row(key, 20, centerLook='BEFORE_ATTACK'),
                           {'schemaVersion': 1, 'event': 'attack_attempt'}):
                write(path, [row(key, 10), second])
                with self.subTest(row=second), self.assertRaisesRegex(ValueError, 'test.jsonl:2:'):
                    comparison.read_session(path, 'one', 'legit')

    def test_holdout_excludes_all_sessions_of_the_player_even_across_labels(self):
        with tempfile.TemporaryDirectory() as directory:
            root, sessions = Path(directory), []
            for player, label, start, end in [('A', 'legit', 2, 8), ('A', 'killaura', 2, 8),
                                              ('B', 'legit', 8, 2), ('B', 'killaura', 1, 1)]:
                key = uuid4()
                path = write(root / f'{player}-{label}.jsonl',
                             [row(key, tick, start, end) for tick in range(10, 80, 7)])
                sessions.append(comparison.read_session(path, player, label))
            self.assertEqual(comparison.centroids(sessions, 'A'),
                             {'legit': sessions[2].vector, 'killaura': sessions[3].vector})

    def test_cli_studies_unseen_players_and_rejects_duplicate_files_by_session_id(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            args = []
            for label, sides in [('legit', (2, 8)), ('killaura', (8, 2))]:
                args.append(f'--{label}')
                for index in range(2):
                    key = uuid4()
                    path = write(root / f'{label}-{index}.jsonl',
                                 [row(key, tick, *sides) for tick in range(10, 80, 7)])
                    args.append(f'player-{index}={path}')
            with contextlib.redirect_stdout(io.StringIO()) as output:
                comparison.main(args)
            self.assertIn('leave-one-player-out', output.getvalue())
            self.assertIn('legit: 2 legit, 0 killaura, 0 ties', output.getvalue())
            self.assertIn('killaura: 0 legit, 2 killaura, 0 ties', output.getvalue())

            with contextlib.redirect_stdout(io.StringIO()) as output:
                comparison.main(args[:-1])
            self.assertIn('no independent holdout', output.getvalue())

            duplicate = root / 'duplicate.jsonl'
            duplicate.write_bytes((root / 'legit-0.jsonl').read_bytes())
            with contextlib.redirect_stderr(io.StringIO()) as output, self.assertRaises(SystemExit):
                comparison.main(args + [f'alt={duplicate}'])
            self.assertIn('same capture used more than once', output.getvalue())


if __name__ == '__main__':
    unittest.main()
