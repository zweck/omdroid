#!/usr/bin/env python3
"""Host checks for Android-backed mobile quick-settings controls and request parity."""
import importlib.util
from pathlib import Path
import re
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.dont_write_bytecode = True
ROOT = Path(__file__).resolve().parents[3]
ANDROID_DIR = ROOT / "rootfs/overlay/etc/phoshdroid/omamobile/plugins/omdroid.android"
QS_QML = ROOT / "rootfs/overlay/etc/phoshdroid/omamobile/plugins/omamobile.quicksettings/QuickSettings.qml"
REQUESTS_KT = ROOT / "app/src/main/kotlin/com/phoshdroid/app/settings/AndroidControlRequests.kt"

spec = importlib.util.spec_from_file_location("android_control", ANDROID_DIR / "android-control.py")
android_control = importlib.util.module_from_spec(spec)
spec.loader.exec_module(android_control)


def parse_kotlin_actions(path: Path) -> set[str]:
    text = path.read_text()
    match = re.search(r"val actions\s*=\s*setOf\((.*?)\)", text, re.S)
    assert match, "Could not find AndroidControlRequests.actions"
    return set(re.findall(r'"([^"]+)"', match.group(1)))


class MobileQuickSettingsTest(unittest.TestCase):
    def test_android_control_actions_match_host_allowlist(self):
        host_actions = parse_kotlin_actions(REQUESTS_KT)
        self.assertEqual(host_actions, set(android_control.ACTIONS))
        for required in ("torch-on", "torch-off", "keyboard", "rotation-lock", "rotation-auto"):
            self.assertIn(required, host_actions)

    def test_android_control_writes_valid_requests_and_rejects_invalid(self):
        with tempfile.TemporaryDirectory() as directory:
            req_dir = Path(directory) / "requests"
            req_dir.mkdir()
            for action in ("torch-on", "torch-off", "keyboard"):
                with patch.object(android_control, "Path", return_value=req_dir), \
                        patch.object(sys, "argv", ["android-control.py", action]):
                    self.assertEqual(0, android_control.main())
            files = sorted(req_dir.glob("*.request"))
            self.assertEqual(3, len(files))
            self.assertEqual({"torch-on\n", "torch-off\n", "keyboard\n"}, {f.read_text() for f in files})
            self.assertEqual([], list(req_dir.glob("*.new")))

            for bad in ("torch-toggle", "torch", "evil;cmd", ""):
                with patch.object(sys, "argv", ["android-control.py", bad]):
                    self.assertEqual(2, android_control.main())

    def test_quicksettings_wires_android_volume_torch_keyboard_and_skips_linux_probes(self):
        qml = QS_QML.read_text()
        self.assertIn('android.wifiDetails.networkName || android.t("connected")', qml)
        self.assertIn('android.open(pendingValue ? "torch-on" : "torch-off")', qml)
        self.assertIn('android.open("keyboard")', qml)
        self.assertIn('omarchy-proot-audio", "volume"', qml)
        self.assertIn('omarchy-proot-audio", "mute-toggle"', qml)
        self.assertIn('visible: android.hosted && root.expanded && !audio.available', qml)
        self.assertIn('visible: root.expanded && (!android.hosted || audio.available)', qml)
        self.assertIn('PwObjectTracker { objects: !android.hosted && audio.sink ? [audio.sink] : [] }', qml)
        self.assertIn('PwObjectTracker { objects: !android.hosted && mic.source ? [mic.source] : [] }', qml)
        # All Linux-only hardware probes must short-circuit under android.hosted.
        self.assertGreaterEqual(qml.count("if (android.hosted) return"), 7)


if __name__ == "__main__":
    result = unittest.main(exit=False)
    if result.result.wasSuccessful():
        print("VERDICT: PASS")
        sys.exit(0)
    print("VERDICT: FAIL")
    sys.exit(1)
