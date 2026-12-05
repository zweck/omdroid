#!/usr/bin/env python3
"""Fresh and existing guests use the same bwrap adapter without losing the real binary."""
from pathlib import Path
import os
import shutil
import subprocess
import tempfile
import unittest

SOURCE = Path(__file__).resolve().parents[3] / 'rootfs/overlay/etc/phoshdroid'


class BwrapOverlayTests(unittest.TestCase):
    def test_missing_or_failing_checksum_tool_still_installs_and_preserves_original(self):
        for checksum in ['missing', 'failing']:
            with self.subTest(checksum=checksum), tempfile.TemporaryDirectory() as temporary:
                root = Path(temporary)
                shim = root / 'etc/phoshdroid/bwrap-shim.sh'
                shim.parent.mkdir(parents=True)
                shutil.copyfile(SOURCE / 'bwrap-shim.sh', shim)
                binary = root / 'usr/bin/bwrap'
                binary.parent.mkdir(parents=True)
                binary.write_text('original binary')
                commands = root / 'commands'
                commands.mkdir()
                for name in ['mkdir', 'dirname', 'grep', 'mv', 'install']:
                    (commands / name).symlink_to(shutil.which(name))
                if checksum == 'failing':
                    failing = commands / 'sha256sum'
                    failing.write_text('#!/bin/sh\nexit 1\n')
                    failing.chmod(0o755)
                subprocess.run([shutil.which('bash'), str(SOURCE / 'complete/omdroid-bwrap.sh'), str(root)],
                               env=os.environ | {'PATH': str(commands)}, check=True)
                self.assertEqual(binary.read_bytes(), shim.read_bytes())
                self.assertEqual(binary.with_name('bwrap.real').read_text(), 'original binary')

    def test_updates_and_retries_preserve_the_original_program(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            shim = root / 'etc/phoshdroid/bwrap-shim.sh'
            shim.parent.mkdir(parents=True)
            shutil.copyfile(SOURCE / 'bwrap-shim.sh', shim)
            binary = root / 'usr/bin/bwrap'
            binary.parent.mkdir(parents=True)
            binary.write_bytes(b'original bwrap binary\x00')
            command = ['bash', str(SOURCE / 'complete/omdroid-bwrap.sh'), str(root)]
            subprocess.run(command, check=True)
            backup = binary.with_name('bwrap.real')
            self.assertEqual(backup.read_bytes(), b'original bwrap binary\x00')
            self.assertEqual(binary.read_bytes(), shim.read_bytes())
            self.assertEqual(binary.stat().st_mode & 0o777, 0o755)
            previous = binary.stat().st_mtime_ns
            subprocess.run(command, check=True)
            self.assertEqual(binary.stat().st_mtime_ns, previous)
            shim.write_bytes(shim.read_bytes() + b'\n# updated shim\n')
            subprocess.run(command, check=True)
            self.assertEqual(binary.read_bytes(), shim.read_bytes())
            self.assertEqual(backup.read_bytes(), b'original bwrap binary\x00')
            binary.write_bytes(b'package manager upgraded bwrap')
            subprocess.run(command, check=True)
            self.assertEqual(backup.read_bytes(), b'package manager upgraded bwrap')
            result = subprocess.run([str(binary), '--ro-bind', '/', '/', '--', '/bin/echo', 'shim-ok'],
                                    check=True, capture_output=True, text=True)
            self.assertEqual(result.stdout.strip(), 'shim-ok')


if __name__ == '__main__':
    unittest.main()
