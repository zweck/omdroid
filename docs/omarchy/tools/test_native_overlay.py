#!/usr/bin/env python3
"""Exercise image overlay installation after the signed graphics transaction."""
from pathlib import Path
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[3]
SOURCE = (ROOT / "rootfs/package-omarchy-rootfs.sh").read_text()
FUNCTION = SOURCE[SOURCE.index("install_native_overlay() {"):].split("\n}", 1)[0] + "\n}"


class NativeOverlayTest(unittest.TestCase):
    def test_merges_existing_directories_and_rejects_unsigned_replacements(self):
        for invalid in (None, "changed", "missing"):
            with self.subTest(invalid=invalid), tempfile.TemporaryDirectory() as directory:
                work = Path(directory)
                overlay = work / "overlay/etc/phoshdroid"
                stage = work / "stage/etc/phoshdroid"
                for tree in (overlay, stage):
                    for name in ("lib/libaquamarine.so.15", "bin/omdroid-text-focus-cursor.so"):
                        path = tree / name
                        path.parent.mkdir(parents=True, exist_ok=True)
                        path.write_bytes(b"signed binary")
                helper = overlay / "bin/omdroid-text-focus"
                helper.write_bytes(b"focus helper")
                helper.chmod(0o755)
                (overlay / "lib/README.md").write_text("attribution")
                (stage / "bin/package-only").write_text("retain me")
                signed = stage / "lib/libaquamarine.so.15"
                if invalid == "changed":
                    signed.write_bytes(b"different signed binary")
                elif invalid == "missing":
                    signed.unlink()
                result = subprocess.run(["bash", "-euc", FUNCTION +
                    '\nWORK="$1"; OVERLAY_DIR="$1/overlay"; install_native_overlay',
                    "test", str(work)], capture_output=True, text=True)
                if invalid:
                    self.assertNotEqual(0, result.returncode)
                    self.assertIn("differs from signed graphics package", result.stderr)
                    self.assertFalse((stage / "bin/omdroid-text-focus").exists())
                else:
                    self.assertEqual(0, result.returncode, result.stderr)
                    self.assertEqual(helper.read_bytes(), (stage / "bin/omdroid-text-focus").read_bytes())
                    self.assertEqual(0o755, (stage / "bin/omdroid-text-focus").stat().st_mode & 0o777)
                    self.assertEqual("attribution", (stage / "lib/README.md").read_text())
                    self.assertEqual("retain me", (stage / "bin/package-only").read_text())
                    self.assertEqual(b"signed binary", signed.read_bytes())
                    self.assertFalse((stage / "bin/bin").exists())
                    self.assertFalse((stage / "lib/lib").exists())


if __name__ == "__main__":
    unittest.main()
