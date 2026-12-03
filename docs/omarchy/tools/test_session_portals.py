#!/usr/bin/env python3
"""Check portal registration without overwriting user service configuration."""
import importlib.util
import os
from pathlib import Path
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[3]
SPEC = importlib.util.spec_from_file_location('session_portals', ROOT / 'rootfs/overlay/etc/phoshdroid/bin/omdroid-session-portals.py')
MODULE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(MODULE)


class PortalRegistration(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.home = Path(self.tmp.name) / 'home'
        self.home.mkdir()
        self.sources = Path(self.tmp.name) / 'package-services'
        self.sources.mkdir()
        for name in MODULE.SERVICES:
            (self.sources / name).write_text('[D-BUS Service]\nExec=/usr/lib/example\n')
        self.target = self.home / '.config/omarchy/dbus-services'

    def test_registration_follows_package_updates_without_rewriting_user_entries(self):
        MODULE.prepare(self.home, self.sources)
        before = {p.name: p.lstat().st_ino for p in self.target.iterdir()}
        name = MODULE.SERVICES[0]
        (self.sources / name).write_text('updated package service\n')
        MODULE.prepare(self.home, self.sources)
        self.assertEqual((self.target / name).read_text(), 'updated package service\n')
        self.assertEqual(before, {p.name: p.lstat().st_ino for p in self.target.iterdir()})

    def test_custom_file_and_links_survive(self):
        self.target.mkdir(parents=True)
        names = MODULE.SERVICES
        regular = self.target / names[0]
        regular.write_text('custom frontend\n')
        regular.chmod(0o600)
        external = self.home / 'custom-backend'
        external.write_text('custom backend\n')
        (self.target / names[1]).symlink_to(external)
        (self.target / names[2]).symlink_to('/nonexistent/user-disabled-service')
        MODULE.prepare(self.home, self.sources)
        self.assertEqual(regular.read_text(), 'custom frontend\n')
        self.assertEqual(regular.stat().st_mode & 0o777, 0o600)
        self.assertEqual(os.readlink(self.target / names[1]), str(external))
        self.assertEqual(external.read_text(), 'custom backend\n')
        self.assertEqual(os.readlink(self.target / names[2]), '/nonexistent/user-disabled-service')

    def test_linked_config_directory_is_preserved(self):
        external = self.home / 'external'
        external.mkdir()
        (self.home / '.config').symlink_to(external)
        MODULE.prepare(self.home, self.sources)
        self.assertEqual(list(external.iterdir()), [])

    def test_linked_home_is_preserved(self):
        alias = self.home.parent / 'alias'
        alias.symlink_to(self.home)
        MODULE.prepare(alias, self.sources)
        self.assertEqual(list(self.home.iterdir()), [])

    def test_unavailable_service_does_not_create_a_broken_entry(self):
        missing = MODULE.SERVICES[1]
        (self.sources / missing).unlink()
        MODULE.prepare(self.home, self.sources)
        self.assertFalse((self.target / missing).is_symlink())
        self.assertEqual(len(list(self.target.iterdir())), 2)

    def test_non_directory_config_is_preserved(self):
        (self.home / '.config').write_text('user data\n')
        MODULE.prepare(self.home, self.sources)
        self.assertEqual((self.home / '.config').read_text(), 'user data\n')


if __name__ == '__main__':
    unittest.main()
