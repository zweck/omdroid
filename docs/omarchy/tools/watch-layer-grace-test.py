#!/usr/bin/env python3
"""Run the real watcher loop through mobile layer transitions on a stable monitor."""
import importlib.util
from pathlib import Path
import sys
import unittest

sys.dont_write_bytecode = True
HERE = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location('watch_sim', HERE / 'watch-fast-refit-test.py')
sim = importlib.util.module_from_spec(spec)
spec.loader.exec_module(sim)


class LayerGraceTest(unittest.TestCase):
    def run_case(self, missing, duration=24):
        recovered = []
        def state(t):
            return {'root': (2800, 1752), 'monitors': sim.monitor(2800, 1752),
                    'layers': sim.layers(1400, 876, 1400, dock=bool(recovered) or not missing(t)),
                    'clients': [{'workspace': {'name': '1'}, 'fullscreen': 0}]}
        return sim.run_sim(sim.DEFAULT_WATCH, duration, state, act_hook=recovered.append)

    def test_single_missing_sample_after_long_steady_state_does_not_restart(self):
        result = self.run_case(lambda t: 1012 <= t < 1012.25)
        self.assertTrue(result['marker'])
        self.assertEqual([], result['acts'])

    def test_separate_transitions_do_not_accumulate_into_a_fault(self):
        result = self.run_case(lambda t: 1012 <= t < 1015 or 1016 <= t < 1019)
        self.assertEqual([], result['acts'])

    def test_persistently_missing_bottom_layer_still_recovers_after_full_grace(self):
        result = self.run_case(lambda t: t >= 1012)
        self.assertEqual(1, len(result['acts']))
        self.assertGreaterEqual(result['acts'][0], 1017)
        self.assertLessEqual(result['acts'][0], 1017.25)


if __name__ == '__main__':
    unittest.main(verbosity=2)
