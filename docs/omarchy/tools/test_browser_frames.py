#!/usr/bin/env python3
"""Verify browser default migration without touching live profiles."""
import json
from pathlib import Path
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[3] / 'rootfs/guest-update'))
import browser_frames


class BrowserFramesTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.profile = self.root / 'home/omarchy/.config/chromium'
        self.profile.mkdir(parents=True)

    def prefs(self, text, name='Default'):
        path = self.profile / name / 'Preferences'
        path.parent.mkdir(exist_ok=True)
        path.write_text(text)
        return path

    def test_first_launch_default_and_existing_marker_are_preserved(self):
        marker = self.profile / 'First Run'
        marker.write_text('existing marker content')
        browser_frames.apply(self.root)
        path = self.profile / 'Default/Preferences'
        self.assertFalse(json.loads(path.read_text())['browser']['custom_chrome_frame'])
        self.assertEqual(marker.read_text(), 'existing marker content')
        before = path.read_bytes()
        browser_frames.apply(self.root)
        self.assertEqual(path.read_bytes(), before)

    def test_unset_frame_preserves_profile_values_and_mode(self):
        value = {'browser': {'other': 42}, 'nested': ['custom', 9007199254740993], 'unicode': '用户'}
        path = self.prefs(json.dumps(value))
        path.chmod(0o640)
        browser_frames.apply(self.root)
        value['browser']['custom_chrome_frame'] = False
        self.assertEqual(json.loads(path.read_text()), value)
        self.assertEqual(path.stat().st_mode & 0o777, 0o640)

    def test_explicit_choices_and_invalid_files_are_byte_preserved(self):
        inputs = ['{"browser":{"custom_chrome_frame":true}}',
                  '{"browser":{"custom_chrome_frame":false}}',
                  '{broken JSON', '[]', '{"browser":42}', '{"value":NaN}', '{"value":1e999}']
        paths = [self.prefs(text, 'Profile '+str(i)) for i,text in enumerate(inputs)]
        browser_frames.apply(self.root)
        self.assertEqual([p.read_text() for p in paths], inputs)

    def test_linked_profile_and_preferences_are_not_followed(self):
        outside = self.root / 'external'
        outside.mkdir()
        path = outside / 'Preferences'
        path.write_text('{}')
        (self.profile / 'Default').symlink_to(outside)
        other = self.profile / 'Profile 1'
        other.mkdir()
        (other / 'Preferences').symlink_to(path)
        browser_frames.apply(self.root)
        self.assertEqual(path.read_text(), '{}')
        self.assertTrue((self.profile / 'Default').is_symlink())

    def test_linked_browser_parent_is_untouched(self):
        path = self.prefs('{}')
        original = self.profile.parent
        moved = original.with_name('custom-config')
        original.rename(moved)
        original.symlink_to(moved)
        browser_frames.apply(self.root)
        self.assertEqual(path.read_text(), '{}')

    def test_non_directory_default_and_linked_first_run_are_preserved(self):
        (self.profile / 'Default').write_text('custom file')
        browser_frames.apply(self.root)
        self.assertEqual((self.profile / 'Default').read_text(), 'custom file')
        (self.profile / 'Default').unlink()
        outside = self.root / 'marker'
        outside.write_text('custom marker')
        (self.profile / 'First Run').symlink_to(outside)
        browser_frames.apply(self.root)
        self.assertFalse((self.profile / 'Default').exists())
        self.assertEqual(outside.read_text(), 'custom marker')

    def test_absent_browser_is_not_installed_or_created(self):
        browser_frames.apply(self.root)
        self.assertFalse((self.profile.parent / 'google-chrome').exists())


if __name__ == '__main__':
    unittest.main()
