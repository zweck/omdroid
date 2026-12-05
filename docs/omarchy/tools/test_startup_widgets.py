#!/usr/bin/env python3
"""Exercise the packaged shell's on-demand widgets and asynchronous load lifecycle."""
import json
import os
from pathlib import Path
import re
import subprocess
import tarfile
import unittest

ROOT = Path(__file__).resolve().parents[3]
PAYLOAD = Path(os.environ.get("OMDROID_DESKTOP_PAYLOAD", ROOT / "app/src/main/assets/desktop.bin"))


def block(source, signature):
    start = source.index(signature)
    opening = source.index("{", start)
    depth = 1
    end = opening + 1
    while depth:
        depth += (source[end] == "{") - (source[end] == "}")
        end += 1
    return source[start:end]


class StartupWidgetsTest(unittest.TestCase):
    def test_on_demand_and_pending_component_lifecycle(self):
        with tarfile.open(PAYLOAD) as archive:
            source = archive.extractfile("shell/shell.qml").read().decode()
        functions = [block(source, "function " + name + "(") for name in (
            "effectiveBarConfig", "syncPluginWidgets", "setPluginWidgetComponent", "loadPluginWidget", "unloadPluginWidgets")]
        script = r'''
const assert = require('node:assert/strict');
const vm = require('node:vm');
const code = INPUT;
function scenario(proot = true, custom = false) {
  const loads = [], widgets = {}, manifests = {}, placed = new Set(['visible']), scheduled = new Set();
  for (const id of ['visible', 'unused']) manifests[id] = {id, name:id, kinds:['bar-widget'], __isFirstParty:true};
  const s = {
    console, Component: {Loading:0, Ready:1, Error:2},
    Quickshell:{env:() => proot ? '1' : '0'},
    pluginWidgetComponents:{}, pluginReloading:false,
    shellConfig:{bar:{slots:placed}}, builtinShellConfig:{bar:{slots:new Set()}},
    Util:{isPlainObject:value=>value !== null && typeof value === 'object'},
    selectedBarId: custom ? 'custom.bar' : 'omarchy.bar', defaultBarId:'omarchy.bar',
    barWidgetRegistry:{widgets, has:id => id in widgets, register:(id,c,m) => widgets[id]={component:c,metadata:m}, unregister:id=>delete widgets[id]},
    pluginRegistry:{installedPlugins:manifests, isEnabled:id=>!!manifests[id], findEntryLocation:(config,id)=>({kind:config.bar.slots.has(id)?'bar':''}), entryPointUrl:m=>'file:///'+m.id+'.qml', pluginLoadFailed:()=>{}},
    Qt:{callLater:f=>scheduled.add(f), createComponent(url) {
      const c={url,status:0,destroyed:false,statusChanged:{connect(f){c.finish=f}},destroy(){this.destroyed=true}};
      loads.push(c); return c;
    }},
  };
  s.shell=s;vm.createContext(s);vm.runInContext(code.functions.join('\n'),s);
  function finish(c) { c.status=1;c.finish(); }
  return {s,loads,placed,manifests,widgets,finish,scheduled};
}
// Only configured slots enter the loader queue, including newly placed widgets.
{
  const t=scenario();t.s.syncPluginWidgets();
  assert.deepEqual(t.loads.map(c=>c.url),['file:///visible.qml']);
  t.s.syncPluginWidgets();assert.equal(t.loads.length,1,'no duplicate in-flight load');
  t.placed.add('unused');t.s.syncPluginWidgets();assert.equal(t.loads.length,2);
  t.loads.forEach(t.finish);assert.deepEqual(Object.keys(t.widgets).sort(),['unused','visible']);
  t.s.syncPluginWidgets();assert.equal(t.loads.length,2,'reuse existing components');
}
// Placement uses the current config even before the QML barConfig binding catches up.
{
  const t=scenario();t.s.barConfig={slots:new Set(['unused'])};t.s.syncPluginWidgets();
  assert.deepEqual(t.loads.map(c=>c.url),['file:///visible.qml']);
  t.s.shellConfig={};t.s.builtinShellConfig={bar:{slots:new Set(['unused'])}};
  t.s.syncPluginWidgets();assert.equal(t.loads.length,2);
}
// Unused metadata remains available across syncs; adding a slot loads it on demand.
{
  const t=scenario();t.s.syncPluginWidgets();t.finish(t.loads[0]);
  assert.equal(t.widgets.unused.component,null);assert.equal(t.widgets.unused.metadata.displayName,'unused');
  t.s.syncPluginWidgets();assert.equal(t.loads.length,1);
  t.placed.add('unused');t.s.syncPluginWidgets();assert.equal(t.loads.length,2);
  t.s.syncPluginWidgets();assert.equal(t.loads.length,2,'no duplicate while deferred widget loads');
  delete t.manifests.unused;t.s.syncPluginWidgets();t.finish(t.loads[1]);
  assert.equal(t.loads[1].destroyed,true);assert.equal(t.widgets.unused,undefined);
  assert.ok(t.widgets.visible);
}
// A removed metadata-only entry disappears, and switching to a custom bar loads its catalogue.
{
  const t=scenario();t.s.syncPluginWidgets();delete t.manifests.unused;t.s.syncPluginWidgets();
  assert.equal(t.widgets.unused,undefined);
  const custom=scenario();custom.s.syncPluginWidgets();custom.s.selectedBarId='custom.bar';
  custom.s.syncPluginWidgets();assert.equal(custom.loads.length,2);
}
// Current Omarchy also defers unplaced widgets natively; custom bars keep their catalogue.
for (const proot of [false,true]) {
  const native=scenario(proot,false);native.s.syncPluginWidgets();assert.equal(native.loads.length,1);
  const custom=scenario(proot,true);custom.s.syncPluginWidgets();assert.equal(custom.loads.length,2);
}
console.log('PASS: placed widgets, config changes, pending loads, removal, native and custom bars');
'''.replace("INPUT", json.dumps(dict(functions=functions)))
        result = subprocess.run(["node", "-"], input=script, capture_output=True, text=True, timeout=15)
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)


if __name__ == "__main__":
    unittest.main()
