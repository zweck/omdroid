#!/usr/bin/env python3
"""Keep Qt 6.12 compatibility without rewriting user plugins or QML bodies."""
import importlib.util
from pathlib import Path
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[3]
spec = importlib.util.spec_from_file_location("package_desktop", ROOT / "rootfs/package-desktop.py")
package = importlib.util.module_from_spec(spec)
spec.loader.exec_module(package)


class QtQuickPayloadTest(unittest.TestCase):
    def test_packaged_imports_keep_dynamic_fallback_and_explicit_versions(self):
        with tempfile.TemporaryDirectory() as temp:
            tree = Path(temp)
            shell = tree / "shell"
            shell.mkdir()
            source = '''//@ pragma OmarchyLoadPatch
/* Header comment:
import QtQuick
*/
import QtQuick // default import
import QtQuick as QQ
import QtQuick.Controls
import QtQuick 6.12 as Modern
Item {
  property string example: `
import QtQuick
`
}
'''
            path = shell / "shell.qml"
            path.write_text(source)
            untouched = tree / "user-plugin.qml"
            untouched.write_text("import QtQuick\nItem {}\n")
            self.assertEqual(package.prepare_qtquick_imports(tree), ["shell/shell.qml"])
            text = path.read_text()
            self.assertIn("//@ pragma OmarchyLoadPatch", text)
            self.assertIn("import QtQuick 6.11 // default import", text)
            self.assertIn("import QtQuick 6.11 as QQ", text)
            self.assertIn("import QtQuick.Controls", text)
            self.assertIn("import QtQuick 6.12 as Modern", text)
            self.assertIn("/* Header comment:\nimport QtQuick\n*/", text)
            self.assertIn("`\nimport QtQuick\n`", text)
            self.assertEqual(untouched.read_text(), "import QtQuick\nItem {}\n")
            self.assertEqual(package.prepare_qtquick_imports(tree), [])

    def test_overlay_preparation_excludes_user_plugins(self):
        with tempfile.TemporaryDirectory() as temp:
            tree = Path(temp)
            bundled = tree / "etc/phoshdroid/omamobile/plugins/omamobile.bar/Bar.qml"
            user = tree / "home/omarchy/.config/omarchy/plugins/custom/Panel.qml"
            for path in (bundled, user):
                path.parent.mkdir(parents=True)
                path.write_text("import QtQuick\nItem {}\n")
            self.assertEqual(package.prepare_overlay(tree), [str(bundled.relative_to(tree))])
            self.assertEqual(bundled.read_text(), "import QtQuick 6.11\nItem {}\n")
            self.assertEqual(user.read_text(), "import QtQuick\nItem {}\n")
            self.assertEqual(package.prepare_overlay(tree), [])


if __name__ == "__main__":
    unittest.main()
