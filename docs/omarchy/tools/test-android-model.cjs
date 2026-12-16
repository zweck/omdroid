// Run with node docs/omarchy/tools/test-android-model.cjs.
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const path = require('node:path');
const model = {};
vm.createContext(model);
const file = path.resolve(__dirname, '../../../rootfs/overlay/etc/phoshdroid/omamobile/plugins/omdroid.android/AndroidModel.js');
vm.runInContext(fs.readFileSync(file, 'utf8').replace(/^\.pragma library\s*$/m, ''), model);
const read = raw => model.parse(JSON.stringify(raw));
assert.equal(model.parse('broken').schema, undefined);
assert.equal(model.parse('x'.repeat(9000)).schema, undefined);
// The version before this one carried no per-field observation times; it is not read as if it had.
assert.equal(read({schema: 1, timestamp: 1000}).schema, undefined);
assert.equal(read({schema: 2, timestamp: 1000}).schema, undefined);
assert.equal(read({schema: 2, timestamp: 1000, observed: {wifiEnabled: 'now'}}).wifiEnabled, undefined);
const valid = read({schema: 2, timestamp: 2000, observed: {wifiEnabled: 1000, wifiConnected: 1000, batteryPercent: 1000},
                    wifiEnabled: true, wifiConnected: false, batteryPercent: 76.4});
assert.equal(valid.wifiEnabled, true);
assert.equal(valid.wifiConnected, false);
assert.equal(valid.batteryPercent, 76);
// A field is known for ten seconds from the host's observation of it, and not a moment before it.
assert.equal(model.fresh(valid, 'wifiEnabled', 1001), true);
assert.equal(model.fresh(valid, 'wifiEnabled', 10999), true);
assert.equal(model.fresh(valid, 'wifiEnabled', 11000), false);
assert.equal(model.fresh(valid, 'wifiEnabled', 999), false);
// A field the host never observed is unknown while the rest of the snapshot is fresh, and an
// aged-out reading is unknown rather than a stale false.
assert.equal(model.fresh(valid, 'powerSave', 1001), false);
const aged = read({schema: 2, timestamp: 1000, observed: {wifiEnabled: 1000}, wifiEnabled: false});
assert.equal(model.fresh(aged, 'wifiEnabled', 10999), true);
assert.equal(model.fresh(aged, 'wifiEnabled', 11000), false);
const unsafe = read({schema: 2, timestamp: 1000,
                     observed: {wifiEnabled: 1000, bluetoothEnabled: 1000, batteryPercent: 1000, networkName: 1000},
                     wifiEnabled: '<img src="https://invalid/">', bluetoothEnabled: null, batteryPercent: 101,
                     networkName: '<b>network</b>'});
assert.equal(unsafe.wifiEnabled, undefined);
assert.equal(unsafe.bluetoothEnabled, undefined);
assert.equal(unsafe.batteryPercent, undefined);
assert.equal(unsafe.networkName, undefined);
console.log('Android status model: malformed, stale, unknown, and markup input checks passed');

assert.equal(model.wifiKind(valid, 2000), 'disconnected');
const connected = read({schema: 2, timestamp: 2000,
  observed: {wifiEnabled: 2000, wifiConnected: 2000}, wifiEnabled: true, wifiConnected: true});
assert.equal(model.wifiKind(connected, 2000), 'wifi');
assert.equal(model.wifiKind(connected, 12000), 'unknown');
assert.equal(model.wifiKind(connected, 1999), 'unknown');
assert.equal(model.wifiKind(aged, 2000), 'off');
assert.equal(model.wifiKind(aged, 11000), 'unknown');
assert.equal(model.wifiKind(read({schema: 2, timestamp: 2000,
  observed: {wifiEnabled: 2000}, wifiEnabled: true}), 2000), 'unknown');
assert.equal(model.wifiKind(read({schema: 2, timestamp: 2000,
  observed: {wifiConnected: 2000}, wifiConnected: true}), 2000), 'unknown');
assert.equal(model.wifiKind(unsafe, 2000), 'unknown');
console.log('Desktop Wi-Fi: connected, disconnected, off, partial, and expired observations passed');

const linkFields = {wifiEnabled: true, wifiConnected: true, wifiAddress: '192.0.2.10',
  wifiGateway: '192.0.2.1', wifiDns: '192.0.2.1, 2001:db8::53',
  wifiSignalDbm: -61, wifiSignalPercent: 75, wifiFrequencyMhz: 5785, wifiLinkSpeedMbps: 288};
const linkRaw = {schema: 2, timestamp: 2000, observed: Object.fromEntries(Object.keys(linkFields).map(k => [k, 2000])), ...linkFields};
const link = read(linkRaw);
assert.deepEqual(JSON.parse(JSON.stringify(model.wifiDetails(link, 2000))),
  {type: 'wifi', ip: '192.0.2.10', gateway: '192.0.2.1', dns: '192.0.2.1, 2001:db8::53',
   rssi: -61, signal: 75, freq: 5785, bitrate: 288});
assert.deepEqual(JSON.parse(JSON.stringify(model.wifiDetails(link, 12000))), {type: 'wifi'});
assert.deepEqual(JSON.parse(JSON.stringify(model.wifiDetails(read({...linkRaw, wifiConnected: false}), 2000))), {type: 'wifi'});
const partialLink = read({...linkRaw, observed: {...linkRaw.observed, wifiAddress: -10000}});
assert.equal(model.wifiDetails(partialLink, 2000).ip, undefined);
assert.equal(model.wifiDetails(partialLink, 2000).rssi, -61);
for (const field of ['wifiAddress', 'wifiGateway', 'wifiDns']) {
  for (const bad of ['<img src="https://invalid/">', '192.0.2.1\nrun', 'a'.repeat(257)])
    assert.equal(read({...linkRaw, [field]: bad})[field], undefined);
}
for (const [field, bad] of [['wifiSignalDbm', 0], ['wifiSignalPercent', 101],
  ['wifiFrequencyMhz', -1], ['wifiLinkSpeedMbps', '288']])
  assert.equal(read({...linkRaw, [field]: bad})[field], undefined);
console.log('Wi-Fi details: current link, per-field expiry, disconnect, bounds, and markup rejection passed');

const namedRaw = {...linkRaw, wifiName: '<b>Home & "Wi-Fi"</b>', wifiNamePermission: true, wifiLocationEnabled: true,
  observed: {...linkRaw.observed, wifiName: 2000, wifiNamePermission: 2000, wifiLocationEnabled: 2000}};
assert.equal(model.wifiDetails(read(namedRaw), 2000).networkName, namedRaw.wifiName);
// The runtime adapter sets the native header to PlainText; other stock SSID sinks stay unused.
assert.equal(model.wifiDetails(read(namedRaw), 2000).ssid, undefined);
for (const field of ['wifiNamePermission', 'wifiLocationEnabled']) {
  assert.equal(model.wifiDetails(read({...namedRaw, [field]: false}), 2000).networkName, undefined);
  assert.equal(model.wifiDetails(read({...namedRaw, observed: {...namedRaw.observed, [field]: -10000}}), 2000).networkName, undefined);
}
assert.equal(model.wifiDetails(read({...namedRaw, wifiConnected: false}), 2000).networkName, undefined);
assert.equal(model.wifiDetails(read({...namedRaw, wifiName: null}), 2000).networkName, undefined);
assert.equal(model.wifiDetails(read({...namedRaw, observed: {...namedRaw.observed, wifiName: -10000}}), 2000).networkName, undefined);
for (const bad of ['', 42, 'a'.repeat(129), 'Wi-Fi\nrow', 'Wi-Fi\u202espoof'])
  assert.equal(read({...namedRaw, wifiName: bad}).wifiName, undefined);
console.log('Wi-Fi name: literal markup, permission, Location, disconnect, clearing and expiry checks passed');

const dualRaw = {...linkRaw, wifiIpv4: '192.0.2.10', wifiIpv6: '2001:db8::10, 2001:db8::11',
  observed: {...linkRaw.observed, wifiIpv4: 2000, wifiIpv6: 2000}};
assert.equal(model.wifiDetails(read(dualRaw), 2000).ipv4, '192.0.2.10');
assert.equal(model.wifiDetails(read(dualRaw), 2000).ipv6, '2001:db8::10, 2001:db8::11');
assert.equal(model.wifiDetails(read({...dualRaw, wifiIpv6: null}), 2000).ipv6, undefined);
assert.equal(model.wifiDetails(read({...dualRaw, wifiConnected: false}), 2000).ipv6, undefined);
assert.equal(model.wifiDetails(read({...dualRaw, observed: {...dualRaw.observed, wifiIpv6: -10000}}), 2000).ipv6, undefined);
for (const field of ['wifiIpv4', 'wifiIpv6']) {
  for (const bad of ['<b>address</b>', '2001:db8::1\nrow', 'x'.repeat(257), Array(5).fill('2001:db8::1').join(', ')])
    assert.equal(read({...dualRaw, [field]: bad})[field], undefined);
}
console.log('Dual-stack addresses: separate families, bounded lists, expiry, clearing and disconnect passed');

const rowDetails = {ipv4: '192.0.2.2, 192.0.2.10', ipv6: '2001:db8::f, 2001:db8::10',
  ip: '192.0.2.2', gateway: '192.0.2.1', dns: '192.0.2.53, 2001:db8::53'};
assert.deepEqual(JSON.parse(JSON.stringify(model.addressRows(rowDetails))), [
  {kind: 'ipv4', value: '192.0.2.2'}, {kind: '', value: '192.0.2.10'},
  {kind: 'ipv6', value: '2001:db8::f'}, {kind: '', value: '2001:db8::10'},
  {kind: 'gateway', value: '192.0.2.1'}, {kind: 'dns', value: '192.0.2.53'},
  {kind: '', value: '2001:db8::53'}]);
assert.deepEqual(JSON.parse(JSON.stringify(model.addressRows({ip: '192.0.2.2'}))), [{kind: 'ip', value: '192.0.2.2'}]);
assert.equal(model.addressRows(model.wifiDetails(link, 12000)).length, 0);
assert.equal(model.addressRows(model.wifiDetails(read({...dualRaw, wifiConnected: false}), 2000)).length, 0);
console.log('Native detail rows: numeric order, first-row labels, legacy fallback and stale clearing passed');

// Nearby rows feed the stock widget, expire independently and disappear on revoked access.
const securityTypes = {open: 1, owe: 2, wpa2: 3, wpa3: 4, unsupported: 5};
const scans = model.parseNetworks(JSON.stringify({schema: 1, timestamp: 2000, scanning: false, status: 'ready',
  networks: [{ssid: '<b>Cafe</b>', security: 'wpa2', signal: 80, seenAt: 1500},
             {ssid: 'bad\nname', security: 'open', signal: 99, seenAt: 1500}],
  rx_bytes: 9000, tx_bytes: -1, internet_ping_ms: 12.5}));
assert.equal(scans.networks.length, 1);
assert.equal(scans.networks[0].name, '<b>Cafe</b>'); // literal identity; QML sink must be PlainText.
assert.equal(scans.rx_bytes, 9000);
assert.equal(scans.tx_bytes, undefined);
assert.equal(model.networkObjects(scans, {}, 'disconnected', 2000, securityTypes, false).length, 0);
assert.equal(model.networkObjects(scans, {}, 'off', 2000, securityTypes, true).length, 0);
assert.equal(model.networkObjects(scans, {}, 'disconnected', 122000, securityTypes, true).length, 0);
const connectedRows = model.networkObjects(scans, {networkName: '<b>Cafe</b>'}, 'wifi', 2000, securityTypes, true);
assert.equal(connectedRows.length, 1);
assert.equal(connectedRows[0].connected, true);
assert.equal(connectedRows[0].security, 3);
assert.equal(model.networkObjects(scans, {networkName: 'Current'}, 'wifi', 2000, securityTypes, true)[0].name, 'Current');
assert.equal(model.parseNetworks('x'.repeat(32769)).networks, undefined);
console.log('Android scan model checks passed');

const volume = read({schema: 2, timestamp: 2000,
  observed: {mediaVolume: 1000, mediaMuted: 1000, mediaVolumeFixed: 1000},
  mediaVolume: 33, mediaMuted: false, mediaVolumeFixed: false});
assert.equal(volume.mediaVolume, 33);
assert.equal(volume.mediaMuted, false);
assert.equal(volume.mediaVolumeFixed, false);
assert.equal(model.fresh(volume, 'mediaVolume', 2000), true);
assert.equal(model.fresh(volume, 'mediaVolume', 11000), false);
for (const invalid of [-1, 101, 33.5, '33', null]) {
  const parsed = read({schema: 2, timestamp: 2000, observed: {mediaVolume: 1000}, mediaVolume: invalid});
  assert.equal(parsed.mediaVolume, undefined);
  assert.equal(model.fresh(parsed, 'mediaVolume', 2000), false);
}
console.log('Android audio state: validated volume/mute/fixed observations and expiry passed');

const torch = read({schema: 2, timestamp: 2000,
  observed: {torchAvailable: 1000, torchEnabled: 1000},
  torchAvailable: true, torchEnabled: true});
assert.equal(torch.torchAvailable, true);
assert.equal(torch.torchEnabled, true);
assert.equal(model.fresh(torch, 'torchAvailable', 2000), true);
assert.equal(model.fresh(torch, 'torchEnabled', 10999), true);
assert.equal(model.fresh(torch, 'torchEnabled', 11000), false);
for (const invalid of ['true', 1, null]) {
  const parsed = read({schema: 2, timestamp: 2000, observed: {torchAvailable: 1000, torchEnabled: 1000},
    torchAvailable: invalid, torchEnabled: invalid});
  assert.equal(parsed.torchAvailable, undefined);
  assert.equal(parsed.torchEnabled, undefined);
}
console.log('Android torch state: validated availability/enabled observations and expiry passed');
