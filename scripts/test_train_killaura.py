import contextlib
import io
import json
import tempfile
import unittest
from pathlib import Path

import train_killaura as trainer


def row(seq, nanos, event, data, segment=0):
    return {'schemaVersion': 1, 'seq': seq, 'elapsedNanos': nanos, 'event': event, 'data': data, 'segment': segment}


def attack(seq, nanos, yaw=0, segment=0):
    return row(seq, nanos, 'attack_attempt', {'target': 'bot',
                                             'player': {'position': {'x': 0, 'z': 0}, 'yaw': yaw},
                                             'bot': {'hitbox': {'minX': -0.3, 'maxX': 0.3,
                                                                'minZ': 2.2, 'maxZ': 2.8}}}, segment)


class TrainerTest(unittest.TestCase):
    def test_client_action_markers_and_trainer_flags_do_not_change_windows(self):
        rows = []
        for i in range(16):
            seq = 4 * i + 1
            t = i * 250_000_000
            matched = i in (7, 15)
            if matched:
                rows.append(row(seq, t, 'client_vanilla_attack', {}))
            rows.append(attack(seq + 1, t, -45))
            rows.append(row(seq + 2, t, 'attack_context', {'attackSeq': seq + 1,
                                                          'matchingClientVanillaAttackSeq': seq if matched else None}))
            if matched:
                rows.append(row(seq + 3, t, 'killaura_flag', {'evidenceSeq': [seq + 1]}))
        windows, count = trainer.windows(rows)
        self.assertEqual(count, 16)
        self.assertEqual(len(windows), 2)
        self.assertEqual((windows, count), trainer.windows([r for r in rows if r['event'] == 'attack_attempt']))

    def test_nominal_feature_scales_and_look_compensation(self):
        rows = [attack(1, 0, -45), row(2, 50_000_000, 'move_packet', {'changesLook': True, 'yaw': 0})]
        self.assertEqual(trainer.yaw_miss(rows[0], rows, 0), 0.0)
        rows[1]['elapsedNanos'] = 76_000_000
        self.assertEqual(trainer.yaw_miss(rows[0], rows, 0), 1.0)
        miss, speed, stability = trainer.features((0.5,) * 8, (200, 300) * 3 + (250,))
        self.assertAlmostEqual(miss, 0.5)
        self.assertAlmostEqual(speed, 13 / 15)
        self.assertAlmostEqual(stability, 1.0 - 0.4 * (6 / 7) ** 0.5)

    def test_does_not_merge_gaps_or_segments(self):
        rows = [attack(i + 1, i * 250_000_000, segment=0 if i < 7 else 1) for i in range(14)]
        self.assertEqual(trainer.windows(rows)[0], [])
        for i, event in enumerate(rows):
            event['segment'] = 0
            if i >= 7:
                event['elapsedNanos'] += 2_000_000_000
        self.assertEqual(trainer.windows(rows)[0], [])

    def test_ignores_incomplete_tail_but_not_corrupt_middle(self):
        event = row(1, 0, 'session_start', {})
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / 'session.jsonl'
            valid = json.dumps(event) + '\n'
            path.write_text(valid + '{"seq":2', encoding='utf-8')
            with contextlib.redirect_stderr(io.StringIO()) as warning:
                self.assertEqual(trainer.read_session(path), [event])
            self.assertIn('incomplete final line', warning.getvalue())
            path.write_text(valid + 'broken\n' + valid, encoding='utf-8')
            with self.assertRaisesRegex(ValueError, 'invalid JSON'):
                trainer.read_session(path)

    def test_fit_only_needs_killaura_and_scores_by_distance_to_nearest_profile(self):
        first, second = (0.2, 0.4, 0.6), (0.8, 0.8, 0.8)
        with self.assertRaisesRegex(ValueError, 'complete KillAura window'):
            trainer.fit([])
        model = trainer.fit([first] * 4 + [second] * 4)
        self.assertEqual(model.profiles, (first, second))
        self.assertAlmostEqual(model.similarity((0.3, 0.4, 0.6)), 0.9)
        self.assertEqual(model.similarity(second), 1.0)
        self.assertEqual(model.similarity((1.0, 0.0, 0.0)), 0.0)
        self.assertTrue(model.candidate(second))
        self.assertFalse(model.candidate((1.0, 0.0, 0.0)))
        self.assertIn('version=2\nfeatures=yaw_miss,attack_speed,cadence_stability', model.properties())

    def test_similarity_without_aim_miss_is_not_a_candidate(self):
        window = (0.0, 0.9, 1.0)
        model = trainer.fit([window])
        self.assertEqual(model.similarity(window), 1.0)
        self.assertFalse(model.candidate(window))

    def test_profiles_are_bounded_and_order_independent(self):
        samples = [(i / 127, (i % 16) / 15, 0.8) for i in range(128)]
        model = trainer.fit(samples)
        self.assertEqual(len(model.profiles), trainer.MAX_PROFILES)
        self.assertEqual(model.properties(), trainer.fit(samples[::-1]).properties())

    def test_cli_holds_out_whole_sessions_and_keeps_legit_out_of_fit(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            first, second, clean = (root / name for name in ('aura-first.jsonl', 'aura-second.jsonl', 'clean.jsonl'))
            for path, yaw in ((first, -45), (second, -15), (clean, 0)):
                path.write_text(''.join(json.dumps(attack(i + 1, i * 250_000_000, yaw)) + '\n' for i in range(8)),
                                encoding='utf-8')

            out = root / 'model.properties'
            args = ['--killaura', str(first), str(second), '--output', str(out)]
            with contextlib.redirect_stdout(io.StringIO()) as holdout:
                trainer.main(args)
            self.assertIn('aura-first.jsonl: 0/1 candidate windows (1 pass aim gate)', holdout.getvalue())
            self.assertIn('aura-second.jsonl: 0/1 candidate windows (1 pass aim gate)', holdout.getvalue())
            self.assertIn('false-positive rate is unknown', holdout.getvalue())
            original = out.read_bytes()

            with contextlib.redirect_stdout(io.StringIO()) as evaluation:
                trainer.main(args + ['--legit', str(clean)])
            self.assertIn('Independent cheat-free comparison', evaluation.getvalue())
            self.assertIn('clean.jsonl: 0/1 candidate windows (0 pass aim gate)', evaluation.getvalue())
            self.assertEqual(out.read_bytes(), original)


if __name__ == '__main__':
    unittest.main()
