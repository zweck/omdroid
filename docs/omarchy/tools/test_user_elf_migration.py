#!/usr/bin/env python3
"""Use real compiled plugins to check undeclared user ABI regressions."""
import importlib.util
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[3]
spec = importlib.util.spec_from_file_location('user_elf', ROOT / 'rootfs/guest-update/user_elf.py')
audit = importlib.util.module_from_spec(spec)
spec.loader.exec_module(audit)


@unittest.skipUnless(shutil.which('cc') and shutil.which('readelf'), 'C compiler and readelf required')
class UserElfTest(unittest.TestCase):
    def test_old_user_abi_is_detected_and_current_rebuild_clears_it(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory) / 'root'
            lib = root / 'usr/lib'
            lib.mkdir(parents=True)
            source = Path(directory) / 'library.c'
            source.write_text('int fixture(void) { return 1; }\n')
            plugin_source = Path(directory) / 'plugin.c'
            plugin_source.write_text('int fixture(void); int probe(void) { return fixture(); }\n')
            for version in [1, 2]:
                subprocess.run(['cc', '-shared', '-fPIC', '-nostdlib', str(source),
                    '-Wl,-soname,libfixture.so.' + str(version), '-o', str(lib / ('libfixture.so.' + str(version) + '.0'))], check=True)
            (lib / 'libfixture.so.1').symlink_to('/usr/lib/libfixture.so.1.0')
            plugin = root / 'home/omarchy/plugin.so'
            plugin.parent.mkdir(parents=True)
            def build(version):
                subprocess.run(['cc', '-shared', '-fPIC', '-nostdlib', str(plugin_source),
                    str(lib / ('libfixture.so.' + str(version) + '.0')), '-o', str(plugin)], check=True)
            build(1)
            # Extra package-owned files outside the conventional user prefixes
            # must be audited too, even when its metadata names no ABI.
            extra = root / 'custom/plugin.so'
            extra.parent.mkdir()
            shutil.copy2(plugin, extra)
            db = root / 'var/lib/pacman/local/user-plugin-1-1'
            db.mkdir(parents=True)
            (db / 'desc').write_text('%NAME%\nuser-plugin\n\n%VERSION%\n1-1\n')
            (db / 'files').write_text('%FILES%\ncustom/plugin.so\n')
            before = audit.snapshot(root, {'system-library'})
            self.assertEqual([], before['objects']['/home/omarchy/plugin.so']['missing'])
            (lib / 'libfixture.so.1').unlink()
            (lib / 'libfixture.so.2').symlink_to('/usr/lib/libfixture.so.2.0')
            after = audit.snapshot(root, {'system-library'})
            failures = audit.newly_missing(before, after)
            self.assertEqual({'/home/omarchy/plugin.so', '/custom/plugin.so'}, {row['path'] for row in failures})
            self.assertTrue(all(row['library'] == 'libfixture.so.1' for row in failures))
            self.assertEqual('user-plugin', next(row['owner'] for row in failures if row['path'] == '/custom/plugin.so'))
            self.assertEqual([], audit.newly_missing(after, audit.snapshot(root, {'system-library'})))
            build(2)
            shutil.copy2(plugin, extra)
            self.assertEqual([], audit.newly_missing(before, audit.snapshot(root, {'system-library'})))


if __name__ == '__main__':
    unittest.main()
