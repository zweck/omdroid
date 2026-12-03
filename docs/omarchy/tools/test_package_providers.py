#!/usr/bin/env python3
"""Exercise packaged add/missing commands with a custom graphics provider."""
import os
from pathlib import Path
import subprocess
import sys
import tarfile
import tempfile
import unittest

PAYLOAD = Path(sys.argv.pop(1)) if len(sys.argv) > 1 else Path(__file__).resolve().parents[3] / 'app/src/main/assets/desktop.bin'


class PackageProviderTest(unittest.TestCase):
    def run_add(self, proot, provided, queued=False):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            with tarfile.open(PAYLOAD) as tar:
                for name in ['omarchy-pkg-missing', 'omarchy-pkg-add']:
                    (root / name).write_bytes(tar.extractfile('bin/' + name).read())
                    (root / name).chmod(0o755)
            (root / 'pacman').write_text('''#!/bin/bash
case "$1" in
 -Q) [[ -f $FIXTURE/installed ]] ;;
 -T) [[ -f $FIXTURE/installed || $PROVIDED == 1 ]] ;;
 -S) printf '%s\\n' "$*" >> "$FIXTURE/transactions"; : > "$FIXTURE/installed" ;;
 *) exit 99 ;;
esac
''')
            (root / 'sudo').write_text('#!/bin/bash\nexec "$@"\n')
            for name in ['pacman', 'sudo']:
                (root / name).chmod(0o755)
            env = os.environ | {'PATH': str(root), 'FIXTURE': str(root),
                'OMARCHY_PROOT': str(int(proot)), 'PROVIDED': str(int(provided))}
            env.pop('OMARCHY_PKG_DEFER', None)
            env.pop('OMARCHY_PKG_QUEUE_FILE', None)
            args = ['omarchy-hyprland-titlebars']
            if queued:
                (root / 'queue').write_text('omarchy-hyprland-titlebars\n')
                env['OMARCHY_PKG_QUEUE_FILE'] = str(root / 'queue')
                args = []
            subprocess.run(['/bin/bash', str(root / 'omarchy-pkg-add')] + args, env=env, check=True)
            if queued:
                self.assertEqual((root / 'queue').read_text(), '')
            return (root / 'transactions').read_text() if (root / 'transactions').exists() else ''

    def test_android_keeps_current_custom_provider(self):
        self.assertEqual(self.run_add(True, True), '')

    def test_deferred_queue_also_recognizes_provider(self):
        self.assertEqual(self.run_add(True, True, queued=True), '')

    def test_missing_android_package_is_still_installed(self):
        self.assertIn('-S --noconfirm --needed -- omarchy-hyprland-titlebars', self.run_add(True, False))

    def test_native_omarchy_retains_exact_package_selection(self):
        self.assertIn('-S --noconfirm --needed -- omarchy-hyprland-titlebars', self.run_add(False, True))


if __name__ == '__main__':
    unittest.main()
