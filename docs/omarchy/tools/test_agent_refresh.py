#!/usr/bin/env python3
"""Exercise the packaged collector scheduler with real concurrent child processes."""
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[3]
PAYLOAD = Path(os.environ.get("OMDROID_DESKTOP_PAYLOAD", ROOT / "app/src/main/assets/desktop.bin"))

COLLECTOR = '''#!{python}
import fcntl,json,os,pathlib,sys,time
root=pathlib.Path(os.environ["REFRESH_TEST_ROOT"])
name=pathlib.Path(sys.argv[0]).name.removeprefix("omarchy-agent-usage-")
def event(kind):
    with (root/"lock").open("a") as lock:
        fcntl.flock(lock,fcntl.LOCK_EX)
        with (root/"events").open("a") as out:
            out.write(json.dumps(dict(kind=kind,name=name,args=sys.argv[1:],refresh=os.environ.get("OMARCHY_AGENT_USAGE_REFRESH_AT")))+"\\n")
event("start")
try:
    time.sleep(float(os.environ.get("REFRESH_TEST_DELAY","0.08")))
    if name in os.environ.get("REFRESH_TEST_FAIL","").split(","): sys.exit(3)
    if name in os.environ.get("REFRESH_TEST_INVALID","").split(","): print("invalid-json")
    else: print(json.dumps(dict(id=name)))
finally:
    event("end")
'''


class AgentRefreshTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        self.bin = self.root / "bin"
        self.bin.mkdir()
        self.updater = self.bin / "omarchy-agent-usage-update"
        with tarfile.open(PAYLOAD) as archive:
            self.updater.write_bytes(archive.extractfile("bin/omarchy-agent-usage-update").read())
        # Validate records without depending on the runner's jq installation.
        jq = self.bin / "jq"
        jq.write_text(f"#!{sys.executable}\nimport json,sys\njson.load(sys.stdin)\n")
        jq.chmod(0o755)
        self.env = dict(os.environ, HOME=str(self.root), XDG_STATE_HOME=str(self.root / "state"),
                        OMARCHY_PATH=str(self.root), OMARCHY_PROOT="1",
                        REFRESH_TEST_ROOT=str(self.root), PATH=str(self.bin) + ":" + os.environ["PATH"])

    def collectors(self, count):
        for i in range(count):
            p = self.bin / f"omarchy-agent-usage-provider{i:02}"
            p.write_text(COLLECTOR.format(python=sys.executable))
            p.chmod(0o755)

    def run_update(self, *args, **environment):
        result = subprocess.run(["bash", str(self.updater), *args], env=dict(self.env, **environment),
                                capture_output=True, text=True, timeout=15)
        events = [json.loads(line) for line in (self.root / "events").read_text().splitlines()]
        live, peak = set(), 0
        for event in events:
            if event["kind"] == "start":
                self.assertNotIn(event["name"], live)
                live.add(event["name"])
                peak = max(peak, len(live))
            else:
                live.remove(event["name"])
        self.assertFalse(live, "updater returned before every collector finished")
        return result, events, peak

    def records(self):
        return {p.stem: json.loads(p.read_text()) for p in (self.root / "state/omarchy/agents/usage").glob("*.json")}

    def test_android_refresh_bounds_parallelism_and_keeps_every_provider(self):
        self.collectors(23)
        result, events, peak = self.run_update()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(2, peak)
        self.assertEqual(23, len(self.records()))
        starts = [e for e in events if e["kind"] == "start"]
        self.assertEqual(23, len(starts))
        self.assertEqual(1, len({e["refresh"] for e in starts}))
        self.assertTrue(starts[0]["refresh"])

    def test_filters_and_force_flags_reach_only_selected_collectors(self):
        self.collectors(8)
        result, events, peak = self.run_update("--force", "--limits-only", "--except", "provider02",
                                              "provider00", "provider02", "provider07")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertLessEqual(peak, 2)
        starts = [e for e in events if e["kind"] == "start"]
        self.assertEqual({"provider00", "provider07"}, {e["name"] for e in starts})
        self.assertTrue(all(e["args"] == ["--force", "--limits-only"] for e in starts))

    def test_fast_failures_do_not_lose_exit_status_or_skip_remaining_collectors(self):
        self.collectors(12)
        result, events, peak = self.run_update(REFRESH_TEST_DELAY="0", REFRESH_TEST_FAIL="provider00,provider08",
                                              REFRESH_TEST_INVALID="provider03")
        self.assertEqual(1, result.returncode, result.stderr)
        self.assertLessEqual(peak, 2)
        self.assertEqual(12, sum(e["kind"] == "start" for e in events))
        self.assertEqual(9, len(self.records()))
        self.assertTrue({"provider00", "provider03", "provider08"}.isdisjoint(self.records()))

    def test_native_refresh_retains_current_mainline_two_worker_limit(self):
        self.collectors(8)
        result, events, peak = self.run_update(OMARCHY_PROOT="0", REFRESH_TEST_DELAY="0.2")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(2, peak)
        self.assertEqual(8, len(self.records()))


@unittest.skipUnless(shutil.which("quickshell"), "QML gate tests require Quickshell")
class RefreshGateTest(unittest.TestCase):
    def run_gate(self, hosted=True, manual=False, periodic=False, warm_cache=False):
        with tempfile.TemporaryDirectory(prefix="omdroid-gate-") as temporary:
            root = Path(temporary)
            with tarfile.open(PAYLOAD) as archive:
                archive.extractall(root, members=[m for m in archive if m.name.startswith("shell/")], filter="data")
            # The APK installs at /usr/share/omarchy; this isolated runtime uses
            # its own tree, including the preferred module source paths.
            for module in (root / "shell").rglob("qmldir"):
                module.write_text(module.read_text().replace("prefer /usr/share/omarchy/", f"prefer {root}/"))
            (root / "shell/shell.qml").write_text('''//@ pragma OmarchyLoadPatch
import QtQuick
import Quickshell
import qs.Commons
import "plugins/agents" as Agents
ShellRoot {
  Agents.Main {
    id: usage
    refreshIntervalSec: Quickshell.env("GATE_PERIODIC") === "1" ? 1 : 900
  }
  Timer { interval: 250; running: true; onTriggered: {
    console.log("GATE-CLOSED", Date.now(), usage.initialRefreshPending)
    if (Quickshell.env("GATE_MANUAL") === "1") usage.refreshAll(true)
  }}
  Timer { interval: 750; running: true; onTriggered: {
    console.log("GATE-OPEN", Date.now()); Startup.ready = true
  }}
  Timer { interval: 1250; running: true; onTriggered: Startup.ready = false }
  Timer { interval: 1500; running: true; onTriggered: Startup.ready = true }
  Timer { interval: 2300; running: true; onTriggered: Qt.quit() }
}
''')
            binary = root / "bin"
            binary.mkdir()
            updater = binary / "omarchy-agent-usage-update"
            updater.write_text(f'''#!{sys.executable}
import json,os,sys,time
with open(os.environ["GATE_RECORD"],"a") as out:
    out.write(json.dumps(dict(time=time.time_ns()//1000000,args=sys.argv[1:]))+"\\n")
''')
            updater.chmod(0o755)
            runtime = root / "run"
            runtime.mkdir(mode=0o700)
            env = dict(os.environ, HOME=str(root), XDG_CONFIG_HOME=str(root / "config"),
                       XDG_CACHE_HOME=str(root / "cache"), XDG_STATE_HOME=str(root / "state"),
                       XDG_RUNTIME_DIR=str(runtime), QT_QPA_PLATFORM="offscreen", QT_QUICK_BACKEND="software",
                       QSG_RENDER_LOOP="basic", QS_DISABLE_CRASH_HANDLER="1", OMARCHY_PATH=str(root),
                       OMARCHY_PROOT="1" if hosted else "0", GATE_MANUAL="1" if manual else "0",
                       GATE_PERIODIC="1" if periodic else "0",
                       GATE_RECORD=str(root / "updates.jsonl"), PATH=str(binary) + ":" + os.environ["PATH"])
            env.pop("WAYLAND_DISPLAY", None)
            if warm_cache:
                # The host's newer Omarchy-patched Quickshell recognizes this
                # pragma; the pinned Android 0.3.1 runtime does not.
                entry = root / "shell/shell.qml"
                entry.write_text(entry.read_text().replace("//@ pragma OmarchyLoadPatch\n", ""))
                env["QT_LOGGING_RULES"] = "qt.qml.diskcache.debug=true"
                first = subprocess.run(["quickshell", "-p", str(root / "shell")], env=env,
                                       capture_output=True, text=True, timeout=15)
                self.assertEqual(0, first.returncode, first.stdout + first.stderr)
                (root / "updates.jsonl").unlink()
            result = subprocess.run(["quickshell", "-p", str(root / "shell")], env=env,
                                    capture_output=True, text=True, timeout=15)
            log = result.stdout + result.stderr
            self.assertEqual(0, result.returncode, log)
            self.assertNotIn("Failed to load configuration", log)
            if warm_cache:
                startup_url = (root / "shell/Commons/Startup.qml").as_uri()
                self.assertIn(f'QUrl("{startup_url}")', log)
                self.assertNotRegex(log, r'Error (?:loading|saving cached version of)[^\n]*Startup\.qml')
            closed = int(re.search(r"GATE-CLOSED (\d+)", log)[1])
            opened = int(re.search(r"GATE-OPEN (\d+)", log)[1])
            updates = [json.loads(line) for line in (root / "updates.jsonl").read_text().splitlines()]
            self.assertEqual(2 if periodic else 1, len(updates), "readiness changes must not repeat the initial update")
            if periodic:
                self.assertGreaterEqual(updates[1]["time"] - updates[0]["time"], 900)
            return closed, opened, updates[0]

    def test_shared_readiness_uses_disk_cache_across_processes(self):
        closed, opened, update = self.run_gate(warm_cache=True)
        self.assertGreaterEqual(update["time"], opened)

    def test_android_automatic_refresh_waits_for_readiness(self):
        closed, opened, update = self.run_gate()
        self.assertGreaterEqual(update["time"], opened)
        self.assertEqual([], update["args"])

    def test_explicit_refresh_satisfies_pending_initial_refresh(self):
        closed, opened, update = self.run_gate(manual=True)
        self.assertGreaterEqual(update["time"], closed)
        self.assertLess(update["time"], opened)
        self.assertEqual(["--force"], update["args"])

    def test_native_refresh_does_not_wait_for_android_readiness(self):
        closed, opened, update = self.run_gate(hosted=False)
        self.assertLess(update["time"], closed)

    def test_periodic_refresh_continues_after_initial_refresh(self):
        self.run_gate(periodic=True)


if __name__ == "__main__":
    unittest.main()
