#!/usr/bin/env python3
"""Check the broker's legacy protection and handoff to pacman's ABI solver."""
import importlib.machinery
import importlib.util
import os
from pathlib import Path
import pwd
import subprocess
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[3]


def load(name, filename):
    loader = importlib.machinery.SourceFileLoader(name, str(ROOT / "rootfs/overlay/etc/phoshdroid" / filename))
    spec = importlib.util.spec_from_loader(name, loader)
    module = importlib.util.module_from_spec(spec)
    loader.exec_module(module)
    return module


broker = load("rootd_upgrade", "omdroid-rootd.py")
yay = load("yay_upgrade", "yay")


class UpgradeTest(unittest.TestCase):
    def test_legacy_guest_refuses_upgrade_and_managed_guest_reaches_pacman(self):
        for args in [["pacman", "-Syu"], ["/usr/bin/pacman", "--sync", "--sysupgrade"]]:
            for managed in [False, True]:
                with self.subTest(args=args, managed=managed), patch.dict(os.environ, {}, clear=True), \
                     patch.object(broker, "resolve_user", return_value=pwd.getpwuid(os.getuid())), \
                     patch.object(broker, "managed_graphics", return_value=managed), \
                     patch.object(broker, "refuse_upgrade") as refuse, patch.object(broker, "run_pipes") as run:
                    broker.run(object(), {"argv": args, "cwd": "/tmp"})
                    self.assertEqual(not managed, refuse.called)
                    self.assertEqual(managed, run.called)

    def test_query_and_single_install_do_not_require_registered_graphics(self):
        for args in [["pacman", "-Qu"], ["pacman", "-S", "foot"]]:
            with patch.dict(os.environ, {}, clear=True), \
                 patch.object(broker, "resolve_user", return_value=pwd.getpwuid(os.getuid())), \
                 patch.object(broker, "managed_graphics", side_effect=AssertionError("not needed")), \
                 patch.object(broker, "run_pipes") as run:
                broker.run(object(), {"argv": args, "cwd": "/tmp"})
                self.assertTrue(run.called)

    def test_package_database_failure_keeps_legacy_protection(self):
        for error in [FileNotFoundError(), subprocess.TimeoutExpired("pacman", 10)]:
            with patch.object(broker.subprocess, "run", side_effect=error):
                self.assertFalse(broker.managed_graphics())

    def test_official_yay_receives_upgrade_and_install_arguments_unchanged(self):
        for args in [[], ["-Syu"], ["-S", "some-aur-app"]]:
            with patch.object(yay.os.path, "isfile", return_value=True), \
                 patch.object(yay.os, "access", return_value=True), patch.object(yay.os, "execv") as execute:
                yay.main(args)
                execute.assert_called_once_with("/usr/bin/yay", ["/usr/bin/yay"] + args)


if __name__ == "__main__":
    unittest.main()
