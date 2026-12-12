#!/usr/bin/env python3
"""Check shell launch and the real startup reveal gates without a compositor."""
import json
import os
from pathlib import Path
import subprocess
import tarfile
import tempfile
import unittest

from test_background_startup import PAYLOAD, function


class AndroidStartupCoverTest(unittest.TestCase):
    def test_only_native_first_launch_starts_a_separate_cover(self):
        with tarfile.open(PAYLOAD) as archive:
            launcher = archive.extractfile("bin/omarchy-launch-shell").read()
        for android, consumed, expected in [(True, False, 1), (True, True, 1),
                                             (False, False, 2), (False, True, 1)]:
            with self.subTest(android=android, consumed=consumed), tempfile.TemporaryDirectory() as tmp:
                home = Path(tmp)
                scripts = home / "bin"
                scripts.mkdir()
                command = home / "launch"
                command.write_bytes(launcher)
                log = home / "calls"
                mock = """#!/usr/bin/python3
import json,os,sys
from pathlib import Path
name=Path(sys.argv[0]).name
if name=='systemd-cat':
    args=sys.argv[sys.argv.index('--')+1:]
    os.execvp(args[0],args)
if name=='quickshell':
    with open(os.environ['TEST_LOG'],'a') as stream:
        stream.write(json.dumps(sys.argv[1:])+'\\n')
"""
                for name in ["quickshell", "systemd-cat", "dbus-update-activation-environment"]:
                    path = scripts / name
                    path.write_text(mock)
                    path.chmod(0o755)
                state = home / ".local/state/omarchy"
                state.mkdir(parents=True)
                if consumed:
                    (state / "background-intro.session-id").write_text("test-session")
                env = os.environ | {"HOME": tmp, "XDG_RUNTIME_DIR": tmp,
                    "OMARCHY_PATH": "/fixture", "HYPRLAND_INSTANCE_SIGNATURE": "test-session",
                    "OMARCHY_SESSION_ID": "test-session", "OMARCHY_PROOT": "1" if android else "0",
                    "TEST_LOG": str(log), "PATH": str(scripts) + ":" + os.environ["PATH"]}
                subprocess.run(["bash", str(command)], env=env, check=True,
                               capture_output=True, timeout=10)
                calls = [json.loads(line) for line in log.read_text().splitlines()]
                self.assertEqual(len(calls), expected)
                self.assertIn(["-n", "-p", "/fixture/shell"], calls)
                self.assertEqual(["-n", "-p", "/fixture/shell/startup-cover.qml"] in calls,
                                 not android and not consumed)

    def test_android_retains_media_bar_and_frame_readiness_gates(self):
        with tarfile.open(PAYLOAD) as archive:
            source = archive.extractfile("shell/services/BackgroundIntro.qml").read().decode()
        functions = [function(source, name) for name in ["revealStartup", "endStartup"]]
        script = r"""
const assert = require('node:assert/strict');
const vm = require('node:vm');
const functions = INPUT;
function state(extra={}) {
  const s={startupPending:true,startupRevealing:false,startupMediaReady:true,
    desktopReady:true,startupReadyFrames:2,externalStartupCover:false,
    startupCoverSeen:false,startupCoverTries:0,startupCoverMaxTries:20,
    sent:[],startupCover:{send(message){s.sent.push(message);return true;}},...extra};
  vm.createContext(s);vm.runInContext(functions.join('\n'),s);return s;
}
for (const blocked of [{startupMediaReady:false},{desktopReady:false},{startupReadyFrames:1}]) {
  const s=state(blocked);s.revealStartup();
  assert.equal(s.startupPending,true);assert.equal(s.startupRevealing,false);
  assert.equal(s.sent.length,0);
}
const android=state();android.revealStartup();
assert.equal(android.startupPending,false);assert.equal(android.startupRevealing,false);
assert.equal(android.sent.length,0,'no wait for an absent socket');
const native=state({externalStartupCover:true});native.revealStartup();
assert.equal(native.startupPending,true);assert.equal(native.startupRevealing,true);
assert.deepEqual(native.sent,['reveal']);native.endStartup();assert.equal(native.startupPending,false);
for (const seen of [false,true]) {
  const s=state({externalStartupCover:true,startupCoverSeen:seen});
  s.startupCover.send=()=>false;s.revealStartup();
  assert.equal(s.startupPending,!seen,'native retry/disconnect behavior remains intact');
}
console.log('PASS: Android readiness gates and native cover handshake');
""".replace("INPUT", json.dumps(functions))
        result = subprocess.run(["node", "-"], input=script, text=True,
                                capture_output=True, timeout=10)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)


if __name__ == "__main__":
    unittest.main()
