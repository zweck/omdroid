"""Check terminal-free package routing without invoking a real package manager."""
import json
import os
from pathlib import Path
import pty
import subprocess
import tempfile
import unittest

WRAPPER = Path(__file__).resolve().parents[3] / 'rootfs/overlay/etc/phoshdroid/complete/bin/omarchy-pkg-add-curated'


class CuratedInstallTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        self.record = self.root / 'record.json'
        (self.root / 'bin').mkdir()
        for name in ['omarchy-pkg-add', 'omarchy-pkg-add-curated']:
            script = self.root / 'bin' / name
            script.write_text('''#!/usr/bin/env python3
import json, os, sys
from pathlib import Path
Path(os.environ['INSTALL_TEST_RECORD']).write_text(json.dumps({
    'command': Path(sys.argv[0]).name, 'args': sys.argv[1:],
    'stdin_tty': os.isatty(0), 'stdout_tty': os.isatty(1)}))
sys.exit(int(os.environ.get('INSTALL_TEST_STATUS', '0')))
''')
            script.chmod(0o755)
        self.env = dict(os.environ, OMARCHY_PATH=str(self.root), OMARCHY_PROOT='1',
                        INSTALL_TEST_RECORD=str(self.record))

    def test_panel_stdout_pty_and_null_stdin_reach_the_normal_installer(self):
        master, slave = pty.openpty()
        try:
            result = subprocess.run([str(WRAPPER), 'openai-codex'], env=self.env,
                                    stdin=subprocess.DEVNULL, stdout=slave, stderr=slave)
            self.assertEqual(result.returncode, 0)
            self.assertEqual(json.loads(self.record.read_text()), {
                'command': 'omarchy-pkg-add', 'args': ['openai-codex'],
                'stdin_tty': False, 'stdout_tty': True})
        finally:
            os.close(master)
            os.close(slave)

    def test_package_names_and_failure_status_are_preserved(self):
        names = ['openai-codex', 'openai-codex-desktop', 'libc++', 'python3.14']
        result = subprocess.run([str(WRAPPER), *names], env=self.env | {'INSTALL_TEST_STATUS': '37'},
                                stdin=subprocess.DEVNULL, capture_output=True)
        self.assertEqual(result.returncode, 37)
        self.assertEqual(json.loads(self.record.read_text())['args'], names)

    def test_invalid_input_never_calls_a_package_installer(self):
        for args in [[], ['--noconfirm'], ['openai-codex', '--overwrite=*'], ['bad name'], ['$(false)']]:
            with self.subTest(args=args):
                result = subprocess.run([str(WRAPPER), *args], env=self.env, capture_output=True)
                self.assertEqual(result.returncode, 1)
                self.assertFalse(self.record.exists())

    def test_native_route_and_arguments_are_unchanged(self):
        result = subprocess.run([str(WRAPPER), 'openai-codex'], env=self.env | {'OMARCHY_PROOT': '0'},
                                stdin=subprocess.DEVNULL, capture_output=True)
        self.assertEqual(result.returncode, 0)
        recorded = json.loads(self.record.read_text())
        self.assertEqual(recorded['command'], 'omarchy-pkg-add-curated')
        self.assertEqual(recorded['args'], ['openai-codex'])


if __name__ == '__main__':
    unittest.main()
