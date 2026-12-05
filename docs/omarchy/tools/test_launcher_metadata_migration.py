#!/usr/bin/env python3
"""Exercise the shipped webapp migration with user-edited desktop entries."""
import os
from pathlib import Path
import subprocess
import sys
import tarfile
import tempfile
import unittest

PAYLOAD = Path(sys.argv.pop(1)) if len(sys.argv) > 1 else Path(__file__).resolve().parents[3] / 'app/src/main/assets/desktop.bin'


class LauncherMetadataMigrationTest(unittest.TestCase):
    def migrate(self, contents, name='HEY'):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            apps = root / '.local/share/applications'
            apps.mkdir(parents=True)
            launcher = apps / (name + '.desktop')
            launcher.write_text(contents)
            with tarfile.open(PAYLOAD) as archive:
                script = root / 'migration.sh'
                script.write_bytes(archive.extractfile('migrations/1795961905.sh').read())
                helper = root / 'omarchy-webapp-window-class'
                helper.write_bytes(archive.extractfile('bin/omarchy-webapp-window-class').read())
                helper.chmod(0o755)
            env = os.environ | {'HOME': str(root), 'PATH': str(root) + ':' + os.environ['PATH']}
            for _ in range(2):
                subprocess.run(['/bin/bash', str(script)], env=env, check=True, stdout=subprocess.DEVNULL)
            return launcher.read_text()

    def test_missing_final_newline_does_not_merge_desktop_keys(self):
        before = '[Desktop Entry]\nName=HEY\nExec=omarchy-webapp-handler-hey'
        after = self.migrate(before)
        self.assertIn('\nStartupWMClass=chrome-app.hey.com__-Default\n', after)
        self.assertIn('\nExec=omarchy-webapp-handler-hey\n', after)
        self.assertEqual(after.count('StartupWMClass='), 1)

    def test_custom_handler_with_shared_prefix_is_preserved(self):
        before = '[Desktop Entry]\nExec=omarchy-webapp-handler-hey-custom\n'
        self.assertEqual(self.migrate(before), before)

    def test_user_window_class_is_preserved(self):
        before = '[Desktop Entry]\nExec=omarchy-webapp-handler-hey\nStartupWMClass=my-profile\n'
        self.assertEqual(self.migrate(before), before)

    def test_handler_arguments_remain_and_metadata_is_idempotent(self):
        before = '[Desktop Entry]\nExec=omarchy-webapp-handler-zoom %U\n'
        after = self.migrate(before, 'Zoom')
        self.assertTrue(after.startswith(before))
        self.assertEqual(after.count('StartupWMClass=chrome-app.zoom.us__wc_home-Default\n'), 1)


if __name__ == '__main__':
    unittest.main()
