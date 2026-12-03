#!/usr/bin/env python3
"""The signed package must carry a descriptor that loads its relocated driver."""
import hashlib
import importlib.util
import json
from pathlib import Path
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[3]
SPEC = importlib.util.spec_from_file_location("graphics_package", ROOT / "rootfs/graphics-runtime/package.py")
PACKAGE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(PACKAGE)


class VulkanManifestTest(unittest.TestCase):
    def test_relocated_descriptor_preserves_version_and_requires_its_driver(self):
        with tempfile.TemporaryDirectory() as directory:
            stage = Path(directory)
            mesa = stage / "opt/omarchy-android/mesa"
            source = mesa / "root/usr/share/vulkan/icd.d/freedreno_icd.aarch64.json"
            source.parent.mkdir(parents=True)
            original = {"file_format_version": "1.0.1", "ICD": {
                "api_version": "1.4.368", "library_arch": "64", "library_path": "/usr/lib/libvulkan_freedreno.so"}}
            source.write_text(json.dumps(original))
            with self.assertRaisesRegex(ValueError, "Missing bundled freedreno driver"):
                PACKAGE.configure_vulkan(stage)
            driver = mesa / "root/usr/lib/libvulkan_freedreno.so"
            driver.parent.mkdir(parents=True)
            driver.write_bytes(b"driver fixture")
            record = PACKAGE.configure_vulkan(stage)
            payload = (stage / record["path"]).read_bytes()
            actual = json.loads(payload)
            self.assertEqual("/opt/omarchy-android/mesa/root/usr/lib/libvulkan_freedreno.so", actual["ICD"].pop("library_path"))
            original["ICD"].pop("library_path")
            self.assertEqual(original, actual)
            self.assertEqual(hashlib.sha256(payload).hexdigest(), record["sha256"])
            self.assertEqual(record, PACKAGE.configure_vulkan(stage))


if __name__ == "__main__":
    unittest.main()
