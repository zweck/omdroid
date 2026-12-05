#!/usr/bin/env python3
"""Exercise command discovery through the packaged Android launcher symlink."""
import json
import os
from pathlib import Path
import subprocess
import tarfile
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[3]
PAYLOAD = Path(os.environ.get("OMDROID_DESKTOP_PAYLOAD", ROOT / "app/src/main/assets/desktop.bin"))


class DesktopCliTest(unittest.TestCase):
    def test_symlinked_launcher_keeps_packaged_and_system_commands(self):
        with tempfile.TemporaryDirectory() as directory:
            work = Path(directory)
            tree = work / "packaged desktop"
            with tarfile.open(PAYLOAD) as archive:
                archive.extractall(tree, filter="data")
            launcher = work / "omarchy"
            launcher.symlink_to(tree / "bin/omarchy")
            system = work / "system commands"
            system.mkdir()
            command = system / "omarchy-probe"
            command.write_text('#!/bin/bash\n# omarchy:summary=Test system command discovery\nprintf "%s\\n" "$@"\n')
            command.chmod(0o755)
            env = os.environ | {
                "OMARCHY_PATH": str(tree), "OMARCHY_PROOT": "1",
                "OMARCHY_SYSTEM_BIN_DIR": str(system),
                "OMARCHY_PACKAGED_BIN_DIR": str(tree / "bin"),
                "PATH": str(tree / "bin") + os.pathsep + os.environ["PATH"],
            }
            version = json.loads((ROOT / "rootfs/desktop.lock.json").read_text())["version"]
            for args, expected in [
                (["version"], version + "\n"),
                (["probe", "two words", "literal; $x"], "two words\nliteral; $x\n"),
            ]:
                with self.subTest(args=args):
                    result = subprocess.run([str(launcher), *args], env=env,
                                            capture_output=True, text=True, timeout=15)
                    self.assertEqual(0, result.returncode, result.stderr)
                    self.assertEqual(expected, result.stdout)


if __name__ == "__main__":
    unittest.main()
