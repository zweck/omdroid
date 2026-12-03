#!/usr/bin/env python3
"""Check packaged file launchers when a user's dependents retain Nautilus."""
import json
import os
from pathlib import Path
import subprocess
import sys
import tarfile
import tempfile
import unittest

PAYLOAD = Path(sys.argv.pop(1)) if len(sys.argv) > 1 else Path(__file__).resolve().parents[3] / 'app/src/main/assets/desktop.bin'


class FileManagerTest(unittest.TestCase):
    def run_launcher(self, name, folio, proot):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            with tarfile.open(PAYLOAD) as tar:
                script = tar.extractfile('bin/' + name).read()
            (root / 'launcher').write_bytes(script)
            programs = {
                'setsid': '#!/bin/bash\nexec "$@"\n',
                'nautilus': '#!/bin/bash\nprintf "NAUTILUS:%s\\n" "$*"\n',
                'uwsm-app': '#!/bin/bash\nprintf "UWSM:%s\\n" "$*"\n',
                'omarchy-cmd-terminal-cwd': '#!/bin/bash\nprintf "/home/omarchy/Folder with spaces\\n"\n',
            }
            if folio:
                programs['folio'] = '#!/bin/bash\nprintf "FOLIO:%s\\n" "$*"\n'
            for file, content in programs.items():
                (root / file).write_text(content)
                (root / file).chmod(0o755)
            return subprocess.check_output(['/bin/bash', str(root / 'launcher')],
                env=os.environ | {'PATH': str(root), 'OMARCHY_PROOT': str(int(proot))}, text=True).strip()

    def test_current_image_uses_folio(self):
        self.assertEqual(self.run_launcher('omarchy-launch-files', True, True), 'FOLIO:')

    def test_retained_nautilus_stays_launchable(self):
        self.assertEqual(self.run_launcher('omarchy-launch-files', False, True), 'NAUTILUS:')

    def test_terminal_directory_survives_both_managers(self):
        for folio, label in [(True, 'FOLIO'), (False, 'NAUTILUS')]:
            self.assertEqual(self.run_launcher('omarchy-launch-files-cwd', folio, True),
                             label + ':/home/omarchy/Folder with spaces')

    def test_native_omarchy_still_uses_its_session_launcher(self):
        self.assertEqual(self.run_launcher('omarchy-launch-files', True, False), 'UWSM:-- folio')

    def test_terminal_keeps_native_oom_policy_and_android_argument_routing(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            with tarfile.open(PAYLOAD) as tar:
                (root / 'launcher').write_bytes(tar.extractfile('bin/omarchy-launch-terminal').read())
            (root / 'setsid').write_text('#!/usr/bin/python3\nimport json,sys\nprint(json.dumps(sys.argv[1:]))\n')
            (root / 'terminal').write_text('#!/bin/bash\nexit 0\n')
            for name in ['setsid', 'terminal']:
                (root / name).chmod(0o755)
            config, data = root / 'config', root / 'data'
            config.mkdir()
            (data / 'applications').mkdir(parents=True)
            (config / 'xdg-terminals.list').write_text('terminal.desktop\n')
            (data / 'applications/terminal.desktop').write_text(
                '[Desktop Entry]\nExec=terminal\nX-TerminalArgDir=--directory=\nX-TerminalArgExec=-e\n')
            for proot in [False, True]:
                for fallback in [False, True]:
                    with self.subTest(proot=proot, fallback=fallback):
                        args = ['--hold', 'echo', 'two words'] if fallback else ['-e', 'echo', 'two words']
                        output = subprocess.check_output(['/bin/bash', str(root / 'launcher'),
                            '--dir=/work dir', *args], text=True, env=os.environ | {
                                'PATH': str(root), 'OMARCHY_PROOT': str(int(proot)),
                                'XDG_CONFIG_HOME': str(config), 'XDG_CONFIG_DIRS': str(config),
                                'XDG_DATA_HOME': str(data), 'XDG_DATA_DIRS': str(data),
                                'XDG_CURRENT_DESKTOP': '',
                            })
                        expected = ([] if proot else ['uwsm-app', '-p', 'OOMPolicy=continue', '--'])
                        expected += (['xdg-terminal-exec', '--dir=/work dir', *args] if fallback else
                                     ['terminal', '--directory=/work dir', *args])
                        self.assertEqual(expected, json.loads(output))


if __name__ == '__main__':
    unittest.main()
