#!/usr/bin/env python3
"""Preservation checks for the validated Chromium preset migration."""
import json
from pathlib import Path
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[3] / 'rootfs/guest-update'))
import browser_defaults as migration


class BrowserDefaultsTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.config = self.root / 'home/omarchy/.config'
        self.profile = self.config / 'chromium/Default/Preferences'
        self.profile.parent.mkdir(parents=True)
        self.profile.write_text('{"bookmarks": ["keep"], "browser": {"other": 123}}')
        self.flags = self.config / 'chromium-flags.conf'
        self.stock = (Path(__file__).parent / 'fixtures/legacy-chromium-flags.conf').read_bytes()
        self.flags.write_bytes(self.stock)

    def apply(self):
        return migration.apply(self.root, {'chromium': 'current'})

    def test_stock_migrates_preserving_profile_values_mode_and_repeat(self):
        self.flags.chmod(0o640)
        self.assertEqual(self.apply()['status'], 'stock flags updated')
        self.assertEqual(self.flags.stat().st_mode & 0o777, 0o640)
        prefs = json.loads(self.profile.read_text())
        self.assertEqual(prefs['bookmarks'], ['keep'])
        self.assertEqual(prefs['browser'], {'other': 123, 'custom_chrome_frame': False})
        before = self.flags.read_bytes(), self.profile.read_bytes()
        self.assertEqual(self.apply()['status'], 'current defaults retained')
        self.assertEqual((self.flags.read_bytes(), self.profile.read_bytes()), before)

    def test_existing_managed_ime_block_is_retained_once(self):
        self.flags.write_bytes(self.stock + migration.IME_BLOCK.encode())
        self.assertEqual(self.apply()['status'], 'stock flags updated')
        self.apply()
        self.assertEqual(self.flags.read_text().count(migration.IME_BLOCK), 1)

    def test_custom_flags_leave_flags_and_frame_bytes_unchanged(self):
        for suffix in ['\n--proxy-server=custom\n', '\n# custom choice\n']:
            with self.subTest(suffix=suffix):
                self.flags.write_bytes(self.stock + suffix.encode())
                before = self.flags.read_bytes(), self.profile.read_bytes()
                self.assertEqual(self.apply()['status'], 'custom flags preserved')
                self.assertEqual((self.flags.read_bytes(), self.profile.read_bytes()), before)

    def test_explicit_session_choice_leaves_flags_and_frames_unchanged(self):
        session = self.config / 'omdroid/session.env'
        session.parent.mkdir()
        for value in ['OMDROID_CHROMIUM_WAYLAND=0', 'export CHROMIUM_USER_FLAGS="--ozone-platform=x11"']:
            session.write_text(value + '\n')
            before = self.flags.read_bytes(), self.profile.read_bytes()
            self.assertEqual(self.apply()['status'], 'explicit browser session setting preserved')
            self.assertEqual((self.flags.read_bytes(), self.profile.read_bytes()), before)

    def test_linked_configuration_is_not_followed(self):
        external = self.root / 'outside'
        self.flags.rename(external)
        self.flags.symlink_to(external)
        self.assertEqual(self.apply()['status'], 'linked configuration preserved')
        self.assertEqual(external.read_bytes(), self.stock)

    def test_absent_package_does_not_change_configuration(self):
        before = self.profile.read_bytes()
        migration.apply(self.root, {})
        self.assertEqual(self.flags.read_bytes(), self.stock)
        self.assertEqual(self.profile.read_bytes(), before)

    def test_explicit_frame_and_other_browser_are_preserved(self):
        self.profile.write_text('{"browser": {"custom_chrome_frame": true}}')
        other = self.config / 'google-chrome/Default/Preferences'
        other.parent.mkdir(parents=True)
        other.write_text('{}')
        before = self.profile.read_bytes()
        self.apply()
        self.assertEqual(self.profile.read_bytes(), before)
        self.assertEqual(other.read_text(), '{}')


if __name__ == '__main__':
    unittest.main()
