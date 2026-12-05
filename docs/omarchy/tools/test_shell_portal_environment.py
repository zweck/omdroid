#!/usr/bin/env python3
"""Run the packaged shell launcher through the inherited flock entry point."""
import json
import os
from pathlib import Path
import subprocess
import sys
import tarfile
import tempfile
import time
import unittest

PAYLOAD = Path(sys.argv.pop(1)) if len(sys.argv) > 1 else Path(__file__).resolve().parents[3] / 'app/src/main/assets/desktop.bin'
VARIABLES = ['WAYLAND_DISPLAY', 'DISPLAY', 'XDG_CURRENT_DESKTOP', 'XDG_SESSION_TYPE', 'XDG_RUNTIME_DIR']


class ShellPortalEnvironmentTest(unittest.TestCase):
    def launch(self, restarted):
        with tempfile.TemporaryDirectory() as directory:
            home = Path(directory)
            commands = home / 'bin'
            commands.mkdir()
            with tarfile.open(PAYLOAD) as archive:
                launcher = commands / 'omarchy-launch-shell'
                launcher.write_bytes(archive.extractfile('bin/omarchy-launch-shell').read())
                launcher.chmod(0o755)
            importer = commands / 'dbus-update-activation-environment'
            importer.write_text('#!/usr/bin/python3\nimport json,os,sys\nfrom pathlib import Path\n'
                + 'assert sys.argv[1:] == ' + repr(VARIABLES) + '\n'
                + 'Path(os.environ["HOME"],"imported.json").write_text(json.dumps({k:os.environ[k] for k in sys.argv[1:]}))\n')
            importer.chmod(0o755)
            client = commands / 'quickshell'
            client.write_text('#!/usr/bin/python3\nimport json,os,sys\nfrom pathlib import Path\n'
                + 'home=Path(os.environ["HOME"])\n'
                + 'data=json.loads((home/"imported.json").read_text())\n'
                + 'assert all(data[k]==os.environ[k] for k in data)\n'
                + 'name="cover" if sys.argv[-1].endswith("startup-cover.qml") else "shell"\n'
                + '(home/(name+".json")).write_text(json.dumps(data))\n')
            client.chmod(0o755)
            # A deliberately broken launcher must not query the host compositor.
            control = commands / 'hyprctl'
            control.write_text('#!/bin/sh\nexit 1\n')
            control.chmod(0o755)
            if restarted:
                marker = home / '.local/state/omarchy/background-intro.session-id'
                marker.parent.mkdir(parents=True)
                marker.write_text('test-session\n')
            env = os.environ | {'HOME': str(home), 'PATH': str(commands)+':/usr/bin:/bin',
                'OMARCHY_PATH': str(home/'desktop'), 'OMARCHY_PROOT': '1',
                'WAYLAND_DISPLAY': 'wayland-compositor-test', 'DISPLAY': ':77',
                'XDG_CURRENT_DESKTOP': 'Hyprland', 'XDG_SESSION_TYPE': 'wayland',
                'XDG_RUNTIME_DIR': str(home), 'OMARCHY_SESSION_ID': 'test-session'}
            subprocess.run(['flock', '-n', str(home/'shell.lock'), str(launcher)],
                           env=env, check=True, capture_output=True, timeout=10)
            expected = ['shell'] if restarted else ['cover', 'shell']
            for _ in range(100):
                if all((home/(name+'.json')).exists() for name in expected):
                    break
                time.sleep(.01)
            for name in expected:
                self.assertEqual(json.loads((home/(name+'.json')).read_text()), {key:env[key] for key in VARIABLES})
            if restarted:
                self.assertFalse((home/'cover.json').exists())

    def test_inherited_entry_publishes_before_cover_and_shell(self):
        self.launch(False)

    def test_shell_restart_publishes_current_compositor_environment(self):
        self.launch(True)


if __name__ == '__main__':
    unittest.main()
