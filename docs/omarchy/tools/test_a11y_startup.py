#!/usr/bin/env python3
"""Check the shipped launcher arguments against a real private accessibility bus."""
import os
from pathlib import Path
import re
import shlex
import shutil
import subprocess
import sys
import tempfile
import time
import unittest

ROOT = Path(__file__).resolve().parents[3]


def probe(launcher, arguments):
    import gi
    gi.require_version("Atspi", "2.0")
    from gi.repository import Atspi, GLib

    process = subprocess.Popen([launcher, *arguments], stdout=subprocess.DEVNULL,
                               stderr=subprocess.PIPE, text=True)
    try:
        deadline = time.monotonic() + 10
        while time.monotonic() < deadline:
            result = subprocess.run([
                "gdbus", "call", "--session", "--dest", "org.freedesktop.DBus",
                "--object-path", "/org/freedesktop/DBus", "--method",
                "org.freedesktop.DBus.NameHasOwner", "org.a11y.Bus",
            ], capture_output=True, text=True, timeout=2)
            # Do not auto-activate a second launcher with the host service defaults.
            if result.returncode == 0 and result.stdout.strip() == "(true,)":
                break
            if process.poll() is not None:
                raise RuntimeError("Accessibility launcher exited: " + process.communicate()[1])
            time.sleep(0.05)
        else:
            raise TimeoutError("Accessibility bus never appeared")
        base = ["gdbus", "call", "--session", "--dest", "org.a11y.Bus",
                "--object-path", "/org/a11y/bus", "--method"]
        address = subprocess.check_output(base + ["org.a11y.Bus.GetAddress"], text=True, timeout=2)
        assert address.startswith("('unix:"), address
        # Never reuse a host desktop address from X properties or the environment.
        import ast
        os.environ["AT_SPI_BUS_ADDRESS"] = ast.literal_eval(address)[0]
        # Keep the listener alive, as the production focus watcher does.
        assert Atspi.init() == 0
        assert Atspi.get_desktop(0) is not None
        listener = Atspi.EventListener.new(lambda *args: None, None)
        assert listener.register("object:state-changed:focused")
        version = subprocess.check_output(["pkg-config", "--modversion", "atspi-2"], text=True).strip()
        if tuple(map(int, version.split(".")[:2])) >= (2, 62):
            deadline = time.monotonic() + 3
            while True:
                while GLib.MainContext.default().iteration(False):
                    pass
                enabled = subprocess.check_output(base + ["org.freedesktop.DBus.Properties.Get",
                    "org.a11y.Status", "IsEnabled"], text=True, timeout=2)
                if enabled.strip() == "(<true>,)":
                    break
                if time.monotonic() >= deadline:
                    raise AssertionError(enabled)
                time.sleep(0.05)
        properties = subprocess.check_output(base + ["org.freedesktop.DBus.Properties.GetAll",
            "org.a11y.Status"], text=True, timeout=2)
        # Current AT-SPI removed ScreenReaderEnabled; older versions expose false.
        assert "'ScreenReaderEnabled': <true>" not in properties, properties
        address = subprocess.check_output(base + ["org.a11y.Bus.GetAddress"], text=True, timeout=2)
        assert address.startswith("('unix:"), address
    finally:
        process.terminate()
        try:
            process.wait(timeout=3)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait(timeout=3)


class AccessibilityStartupTest(unittest.TestCase):
    def test_session_enables_accessibility_without_enabling_a_screen_reader(self):
        launcher = next((p for p in ["/usr/lib/at-spi-bus-launcher",
                                    "/usr/libexec/at-spi-bus-launcher"] if Path(p).is_file()), None)
        self.assertIsNotNone(launcher, "Install at-spi2-core to run the real bus check")
        for program in ["dbus-run-session", "gdbus", "pkg-config"]:
            self.assertIsNotNone(shutil.which(program), "Missing " + program)
        source = (ROOT / "rootfs/overlay/etc/phoshdroid/start.sh").read_text()
        calls = re.findall(r"^\s*/usr/lib/at-spi-bus-launcher (.*?) &$", source, re.MULTILINE)
        self.assertEqual(len(calls), 1)
        self.assertIn("export ATSPI_DBUS_IMPLEMENTATION=dbus-daemon", source)
        with tempfile.TemporaryDirectory(prefix="omdroid-a11y-") as home:
            env = os.environ | {"HOME": home, "XDG_CONFIG_HOME": home,
                                "XDG_RUNTIME_DIR": home, "GSETTINGS_BACKEND": "memory",
                                "ATSPI_DBUS_IMPLEMENTATION": "dbus-daemon"}
            for name in ["DISPLAY", "WAYLAND_DISPLAY", "AT_SPI_BUS_ADDRESS"]:
                env.pop(name, None)
            result = subprocess.run(["dbus-run-session", "--", sys.executable, str(Path(__file__).resolve()),
                                     "--probe", launcher, *shlex.split(calls[0])], env=env,
                                    timeout=20, capture_output=True, text=True)
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)


if __name__ == "__main__":
    if len(sys.argv) > 1 and sys.argv[1] == "--probe":
        probe(sys.argv[2], sys.argv[3:])
    else:
        unittest.main()
