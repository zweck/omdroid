#!/usr/bin/env python3
"""Package-transition behavior and user-file preservation checks."""
from pathlib import Path
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[3] / 'rootfs/guest-update'))
from desktop_defaults import folio_defaults, NAUTILUS_LAUNCHER_SHA256
import hashlib

STOCK = b'''[Desktop Entry]
Name=Files
Comment=Access and organize files
Keywords=folder;manager;explore;disk;filesystem;nautilus;
Exec=nautilus --new-window %U
Icon=org.gnome.Nautilus
Terminal=false
Type=Application
DBusActivatable=false
StartupNotify=true
Categories=GNOME;GTK;Utility;Core;FileManager;
MimeType=inode/directory;
Actions=new-window;

[Desktop Action new-window]
Name=New Window
Exec=nautilus --new-window
'''


class DesktopDefaultsTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)
        self.launcher = self.write('home/omarchy/.local/share/applications/org.gnome.Nautilus.desktop', STOCK)
        self.mime = self.write('home/omarchy/.config/mimeapps.list',
            b'[Default Applications]\ninode/directory=org.gnome.Nautilus.desktop\ntext/html=custom-browser.desktop\n'
            b'\n[Added Associations]\ninode/directory=org.gnome.Nautilus.desktop;\n')
        self.write('usr/share/applications/folio.desktop', b'[Desktop Entry]\nExec=folio %U\n')

    def write(self, relative, data):
        path = self.root / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(data)
        return path

    def test_stock_transition_preserves_other_defaults_mode_and_repeat(self):
        self.assertEqual(hashlib.sha256(STOCK).hexdigest(), NAUTILUS_LAUNCHER_SHA256)
        self.mime.chmod(0o640)
        result = folio_defaults(self.root, {'folio'})
        self.assertTrue(result['retired_stock_launcher'])
        self.assertFalse(self.launcher.exists())
        self.assertIn(b'inode/directory=folio.desktop\n', self.mime.read_bytes())
        self.assertIn(b'inode/directory=folio.desktop;\n', self.mime.read_bytes())
        self.assertIn(b'text/html=custom-browser.desktop', self.mime.read_bytes())
        self.assertEqual(self.mime.stat().st_mode & 0o777, 0o640)
        before = self.mime.read_bytes()
        folio_defaults(self.root, {'folio'})
        self.assertEqual(before, self.mime.read_bytes())

    def test_retained_nautilus_and_missing_replacement_preserve_all(self):
        before = self.mime.read_bytes()
        for packages in [{'nautilus', 'folio'}, {'nautilus'}, set()]:
            folio_defaults(self.root, packages)
            self.assertEqual(self.launcher.read_bytes(), STOCK)
            self.assertEqual(self.mime.read_bytes(), before)

    def test_custom_launcher_preserves_its_associations(self):
        custom = STOCK.replace(b'Exec=nautilus --new-window %U', b'Exec=my-file-manager %U')
        self.launcher.write_bytes(custom)
        before = self.mime.read_bytes()
        folio_defaults(self.root, {'folio'})
        self.assertEqual(self.launcher.read_bytes(), custom)
        self.assertEqual(self.mime.read_bytes(), before)

    def test_custom_list_and_removed_associations_preserved(self):
        data = b'[Default Applications]\ninode/directory=custom.desktop;org.gnome.Nautilus.desktop;\n[Removed Associations]\ninode/directory=org.gnome.Nautilus.desktop;\n'
        self.mime.write_bytes(data)
        folio_defaults(self.root, {'folio'})
        self.assertEqual(data, self.mime.read_bytes())

    def test_crlf_and_missing_final_newline(self):
        self.mime.write_bytes(b'[Default Applications]\r\ninode/directory=org.gnome.Nautilus.desktop')
        folio_defaults(self.root, {'folio'})
        self.assertEqual(self.mime.read_bytes(), b'[Default Applications]\r\ninode/directory=folio.desktop')

    def test_linked_launcher_and_linked_mime_parent_untouched(self):
        outside = self.write('outside/launcher', STOCK)
        self.launcher.unlink()
        self.launcher.symlink_to(outside)
        before = self.mime.read_bytes()
        folio_defaults(self.root, {'folio'})
        self.assertTrue(self.launcher.is_symlink())
        self.assertEqual(outside.read_bytes(), STOCK)
        self.assertEqual(self.mime.read_bytes(), before)
        self.launcher.unlink()
        self.launcher.write_bytes(STOCK)
        folder = self.mime.parent
        moved = folder.with_name('custom-config')
        folder.rename(moved)
        folder.symlink_to(moved)
        folio_defaults(self.root, {'folio'})
        self.assertEqual(self.mime.read_bytes(), before)

    def test_missing_folio_entry_rejects_before_mutation(self):
        (self.root / 'usr/share/applications/folio.desktop').unlink()
        with self.assertRaises(ValueError):
            folio_defaults(self.root, {'folio'})
        self.assertEqual(self.launcher.read_bytes(), STOCK)


if __name__ == '__main__':
    unittest.main()
