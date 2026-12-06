#!/usr/bin/env python3
"""Run the real watcher loop through mobile layer transitions on a stable monitor."""
import importlib.util
import os
import re
import shutil
import tempfile
from pathlib import Path
import sys
import unittest

sys.dont_write_bytecode = True
HERE = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location('watch_sim', HERE / 'watch-fast-refit-test.py')
sim = importlib.util.module_from_spec(spec)
spec.loader.exec_module(sim)

ROOT = HERE.parents[2]
BAR_QML = ROOT / 'rootfs/overlay/etc/phoshdroid/omamobile/plugins/omamobile.bar/Bar.qml'


def bar_layer_namespace():
    """The layer namespace the mobile bar's own window declares in its QML."""
    names = re.findall(r'WlrLayershell\.namespace:\s*"([^"]+)"', BAR_QML.read_text())
    if len(names) != 1:
        raise AssertionError(f'expected exactly one bar window namespace, found {names}')
    return names[0]


def layer_levels(bar_ns, logical=(540, 1260), dock=True):
    """A mobile layer set: the background, an optional bar, and the dock."""
    lvl0 = [{'namespace': 'omarchy-background', 'w': logical[0], 'h': logical[1]}]
    lvl2 = []
    if bar_ns:
        lvl2.append({'namespace': bar_ns, 'w': logical[0], 'h': 44})
    if dock:
        lvl2.append({'namespace': 'omamobile-dock', 'w': logical[0], 'h': 96})
    return {'WL-1': {'levels': {'0': lvl0, '2': lvl2}}}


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


class BarRecognitionTest(unittest.TestCase):
    """Readiness must accept the bar the mobile UI actually draws."""

    def test_readiness_accepts_the_namespace_the_mobile_bar_sets(self):
        ns = bar_layer_namespace()
        w = sim.load_module('omarchy_watch_bar', sim.DEFAULT_WATCH)
        tmp = tempfile.mkdtemp(prefix='watch-bar-ns.')
        try:
            os.makedirs(os.path.join(tmp, 'hypr', 's1'), exist_ok=True)
            w.RUNTIME = tmp
            st = w.evaluate((1080, 2520), (sim.monitor(1080, 2520), layer_levels(ns)))
        finally:
            shutil.rmtree(tmp, ignore_errors=True)
        self.assertEqual((540, 1260), st['logical'])
        self.assertTrue(st['bg_ok'])
        self.assertTrue(st['bar_ok'], f'the watcher does not recognise {ns} as the bar')
        self.assertTrue(st['layers_ok'])

    def test_missing_bar_logs_the_layers_that_are_mapped(self):
        def state(t):
            return {'root': (1080, 2520), 'monitors': sim.monitor(1080, 2520),
                    'layers': layer_levels(None), 'clients': []}
        result = sim.run_sim(sim.DEFAULT_WATCH, 3, state)
        self.assertFalse(result['marker'])
        inventory = [line for line in result['logs'] if line.startswith('layers present:')]
        self.assertTrue(inventory, result['logs'][:5])
        self.assertIn('omamobile-dock', inventory[0])
        self.assertNotIn('omarchy-bar', inventory[0])

    def test_bar_layer_the_mobile_ui_sets_reaches_ready(self):
        ns = bar_layer_namespace()

        def state(t):
            return {'root': (1080, 2520), 'monitors': sim.monitor(1080, 2520),
                    'layers': layer_levels(ns), 'clients': []}
        result = sim.run_sim(sim.DEFAULT_WATCH, 3, state)
        self.assertTrue(result['marker'])


if __name__ == '__main__':
    unittest.main(verbosity=2)
