#!/usr/bin/env python3
"""Check archive metadata, runtime exclusions and failed-output preservation."""
import importlib.util
import io
import os
from pathlib import Path
import stat
import subprocess
import sys
import tarfile
import tempfile
import unittest

SCRIPT = Path(__file__).resolve().parents[3] / "rootfs/package-image.py"
spec = importlib.util.spec_from_file_location("image_packager", SCRIPT)
packager = importlib.util.module_from_spec(spec)
spec.loader.exec_module(packager)


class ImageTest(unittest.TestCase):
    def test_execute_only_helper_keeps_bytes_and_mode(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            helper = root / "helper"
            helper.write_bytes(b"executable payload")
            helper.chmod(0o4110)
            output = io.BytesIO()
            try:
                packager.write_tar(root, output)
                self.assertEqual(0o4110, stat.S_IMODE(helper.stat().st_mode))
                with tarfile.open(fileobj=io.BytesIO(output.getvalue())) as archive:
                    item = archive.getmember("helper")
                    self.assertEqual(0o4110, item.mode)
                    self.assertEqual((0, 0), (item.uid, item.gid))
                    self.assertEqual(b"executable payload", archive.extractfile(item).read())
            finally:
                helper.chmod(0o600)

    def test_runtime_tree_is_empty_and_user_home_is_kept(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "run").mkdir()
            (root / "run/stale").write_text("runtime")
            (root / "run/locked").mkdir(mode=0)
            (root / "home").mkdir()
            (root / "home/user").write_text("user data")
            output = io.BytesIO()
            try:
                packager.write_tar(root, output)
                with tarfile.open(fileobj=io.BytesIO(output.getvalue())) as archive:
                    self.assertEqual(["home", "home/user", "run"], archive.getnames())
            finally:
                (root / "run/locked").chmod(0o700)

    def test_symlink_targets_and_hardlinks_are_preserved(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "first").write_text("shared content")
            os.link(root / "first", root / "second")
            (root / "symbolic").symlink_to("/usr/bin/some-guest-command")
            output = io.BytesIO()
            packager.write_tar(root, output)
            with tarfile.open(fileobj=io.BytesIO(output.getvalue())) as archive:
                self.assertTrue(archive.getmember("second").islnk())
                self.assertEqual("first", archive.getmember("second").linkname)
                self.assertEqual("/usr/bin/some-guest-command", archive.getmember("symbolic").linkname)

    def test_failed_pack_does_not_replace_previous_image(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            image = root / "rootfs.bin"
            image.write_bytes(b"previous complete image")
            result = subprocess.run([sys.executable, str(SCRIPT), "--root", str(root / "missing"),
                                     "--output", str(image), "--codec", "gzip"], capture_output=True)
            self.assertNotEqual(0, result.returncode)
            self.assertEqual(b"previous complete image", image.read_bytes())
            self.assertFalse(image.with_name("rootfs.bin.partial").exists())

    def test_termination_restores_temporary_read_permission_and_previous_image(self):
        with tempfile.TemporaryDirectory() as directory:
            base = Path(directory)
            root = base / 'guest'
            root.mkdir()
            helper = root / 'helper'
            helper.write_bytes(b'execute only')
            helper.chmod(0o4110)
            image = base / 'rootfs.bin'
            image.write_bytes(b'previous complete image')
            child = '''import importlib.util,os,signal,sys
from pathlib import Path
spec=importlib.util.spec_from_file_location("packager",sys.argv[1])
module=importlib.util.module_from_spec(spec);spec.loader.exec_module(module)
original=Path.open
def interrupted(path,*args,**kwargs):
 if path.name=="helper" and args==("rb",):os.kill(os.getpid(),signal.SIGTERM)
 return original(path,*args,**kwargs)
Path.open=interrupted
sys.argv=[sys.argv[1],"--root",sys.argv[2],"--output",sys.argv[3],"--codec","gzip"]
module.main()
'''
            try:
                result = subprocess.run([sys.executable, '-c', child, str(SCRIPT), str(root), str(image)], capture_output=True)
                self.assertNotEqual(0, result.returncode)
                self.assertEqual(0o4110, stat.S_IMODE(helper.stat().st_mode))
                self.assertEqual(b'previous complete image', image.read_bytes())
                self.assertFalse(image.with_name('rootfs.bin.partial').exists())
            finally:
                helper.chmod(0o600)


if __name__ == "__main__":
    unittest.main()
