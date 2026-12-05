#!/usr/bin/env python3
"""Preservation tests; --guest requires a marked disposable ARM guest home."""
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[3]
SPEC = importlib.util.spec_from_file_location('gtk_defaults', ROOT / 'rootfs/guest-update/gtk_defaults.py')
MODULE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(MODULE)


class PathPreservation(unittest.TestCase):
    def test_linked_database_is_not_opened(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            database = root / 'home/omarchy/.config/dconf/user'
            database.parent.mkdir(parents=True)
            external = root / 'external'
            external.write_bytes(b'private settings')
            database.symlink_to(external)
            result = MODULE.apply(root)
            self.assertIn('preserved', result['status'])
            self.assertEqual(external.read_bytes(), b'private settings')

    def test_linked_config_is_not_populated(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            home = root / 'home/omarchy'
            home.mkdir(parents=True)
            external = root / 'external'
            external.mkdir()
            (home / '.config').symlink_to(external)
            self.assertIn('preserved', MODULE.apply(root)['status'])
            self.assertEqual(list(external.iterdir()), [])

    def test_stage_cannot_accidentally_run_host_gsettings(self):
        with tempfile.TemporaryDirectory() as folder:
            with self.assertRaises(ValueError):
                MODULE.apply(Path(folder))


def guest_check():
    home = Path('/home/omarchy')
    database = home / '.config/dconf/user'
    assert (home / '.omdroid-gtk-test-fixture').read_text() == 'disposable GTK migration test\n'
    assert not database.exists(), 'Use a fresh disposable home'
    environment = os.environ | {'HOME': str(home), 'XDG_CONFIG_HOME': str(home / '.config'),
                                'GSETTINGS_BACKEND': 'dconf', 'GIO_USE_VFS': 'local'}
    def settings(*args):
        return subprocess.check_output(['dbus-run-session', '--', 'gsettings', *args],
                                       env=environment, text=True, timeout=30).strip()
    schema = 'org.gnome.desktop.wm.preferences'
    settings('set', 'org.gnome.desktop.interface', 'color-scheme', 'prefer-dark')
    database.chmod(0o640)
    first = MODULE.apply(Path('/'))
    assert first['status'] == 'stock layout migrated', first
    assert settings('get', schema, 'button-layout') == "':'"
    assert settings('get', 'org.gnome.desktop.interface', 'color-scheme') == "'prefer-dark'"
    assert database.stat().st_mode & 0o777 == 0o640
    before = hashlib.sha256(database.read_bytes()).hexdigest()
    repeat = MODULE.apply(Path('/'))
    assert repeat['status'] == 'already migrated', repeat
    assert hashlib.sha256(database.read_bytes()).hexdigest() == before
    settings('set', schema, 'button-layout', 'close:minimize,maximize')
    before = hashlib.sha256(database.read_bytes()).hexdigest()
    custom = MODULE.apply(Path('/'))
    assert custom['status'] == 'custom layout preserved', custom
    assert custom['before'] == custom['after'] == "'close:minimize,maximize'"
    assert hashlib.sha256(database.read_bytes()).hexdigest() == before
    print(json.dumps({'result': 'passed', 'stock': first, 'repeat': repeat, 'custom': custom,
                      'unrelated_color_scheme': 'preserved', 'existing_database_mode': 'preserved',
                      'repeat_and_custom_database_bytes': 'unchanged'}, indent=2))


if __name__ == '__main__':
    if sys.argv[1:] == ['--guest']:
        guest_check()
    else:
        unittest.main()
