// SPDX-License-Identifier: MIT
.pragma library

var FLAGS = ["wifiEnabled", "wifiConnected", "bluetoothEnabled", "airplaneMode",
             "rotationLocked", "torchAvailable", "torchEnabled", "powerSave", "charging", "full",
             "wifiNamePermission", "wifiLocationEnabled", "mediaMuted", "mediaVolumeFixed"]

// The snapshot the host publishes (contract section 13): every field's value, and the time the
// host observed it. A field without a finite observation time is dropped, so a malformed file can
// only make a field unknown, never wrong.
function parse(text) {
  if (typeof text !== "string" || text.length > 8192) return ({})
  var raw
  try { raw = JSON.parse(text) } catch (_) { return ({}) }
  if (!raw || raw.schema !== 2 || typeof raw.timestamp !== "number" || !isFinite(raw.timestamp)) return ({})
  var at = raw.observed
  if (!at || typeof at !== "object") return ({})
  var result = {schema: 2, timestamp: raw.timestamp, observed: {}}
  FLAGS.forEach(function(key) {
    if (typeof at[key] !== "number" || !isFinite(at[key])) return
    if (typeof raw[key] !== "boolean") return
    result[key] = raw[key]
    result.observed[key] = at[key]
  })
  var n = raw.batteryPercent
  if (typeof n === "number" && isFinite(n) && n >= 0 && n <= 100
      && typeof at.batteryPercent === "number" && isFinite(at.batteryPercent)) {
    result.batteryPercent = Math.round(n)
    result.observed.batteryPercent = at.batteryPercent
  }
  var ranges = {mediaVolume: [0, 100], wifiSignalDbm: [-126, -1], wifiSignalPercent: [0, 100],
                wifiFrequencyMhz: [1, 100000], wifiLinkSpeedMbps: [1, 100000]}
  Object.keys(ranges).forEach(function(key) {
    var value = raw[key], range = ranges[key]
    if (typeof at[key] !== "number" || !isFinite(at[key])) return
    if (typeof value !== "number" || !isFinite(value) || Math.floor(value) !== value
        || value < range[0] || value > range[1]) return
    result[key] = value
    result.observed[key] = at[key]
  })
  ;["wifiAddress", "wifiGateway", "wifiDns", "wifiIpv4", "wifiIpv6"].forEach(function(key) {
    var value = raw[key]
    if (typeof at[key] !== "number" || !isFinite(at[key])) return
    // IP literals only. These values also reach the stock copy/tooltip sinks;
    // markup and arbitrary text must never enter those components.
    var addresses = typeof value === "string" && value.length <= 256 ? value.split(", ") : []
    var isList = key === "wifiDns" || key === "wifiIpv4" || key === "wifiIpv6"
    if (!addresses.length || addresses.length > (isList ? 4 : 1)
        || !addresses.every(function(s) { return /^[0-9a-fA-F:.]{1,64}$/.test(s) })) return
    result[key] = value
    result.observed[key] = at[key]
  })
  // SSIDs are bounded display text, never a command, rich-text label, or stock tooltip.
  if (typeof raw.wifiName === "string" && raw.wifiName.length > 0 && raw.wifiName.length <= 128
      && !/[\u0000-\u001f\u007f-\u009f\u202a-\u202e\u2066-\u2069]/.test(raw.wifiName)
      && typeof at.wifiName === "number" && isFinite(at.wifiName)) {
    result.wifiName = raw.wifiName
    result.observed.wifiName = at.wifiName
  }
  return result
}

// A field is known while the host's observation of it is younger than TTL_MS. The host
// re-confirms every reading at 8 s, so a value that has not changed stays known; a host that
// stopped publishing expires field by field without the file being rewritten.
var TTL_MS = 10000

function fresh(state, key, now) {
  if (!state || state.schema !== 2 || !state.observed) return false
  var at = state.observed[key]
  return typeof at === "number" && isFinite(at) && now >= at && now - at < TTL_MS
}

// Connection state is independent of optional link metrics. Missing observations
// must not turn into a disconnected/off claim.
function wifiKind(state, now) {
  if (!fresh(state, "wifiEnabled", now)) return "unknown"
  if (state.wifiEnabled === false) return "off"
  if (state.wifiEnabled !== true || !fresh(state, "wifiConnected", now)) return "unknown"
  if (state.wifiConnected === true) return "wifi"
  if (state.wifiConnected === false) return "disconnected"
  return "unknown"
}

function wifiDetails(state, now) {
  var details = {type: "wifi"}
  if (wifiKind(state, now) !== "wifi") return details
  var fields = {wifiAddress: "ip", wifiGateway: "gateway", wifiDns: "dns",
                wifiIpv4: "ipv4", wifiIpv6: "ipv6",
                wifiSignalDbm: "rssi", wifiSignalPercent: "signal",
                wifiFrequencyMhz: "freq", wifiLinkSpeedMbps: "bitrate",
                wifiName: "networkName", wifiNamePermission: "namePermission", wifiLocationEnabled: "locationEnabled"}
  Object.keys(fields).forEach(function(key) {
    if (fresh(state, key, now) && state[key] !== undefined) details[fields[key]] = state[key]
  })
  if (details.namePermission !== true || details.locationEnabled !== true) delete details.networkName
  return details
}

// Feed additional rows into the native panel's InfoLabel/DetailValue grid.
// Host lists are already sorted numerically; keep their order when expanding them.
function addressRows(details) {
  var rows = []
  function append(key) {
    if (!details[key]) return
    details[key].split(", ").forEach(function(value, index) {
      rows.push({kind: index === 0 ? key : "", value: value})
    })
  }
  append("ipv4")
  append("ipv6")
  if (!details.ipv4 && !details.ipv6) append("ip")
  append("gateway")
  append("dns")
  return rows
}

// Bounded scan data is independent of the short-lived connection snapshot.
function parseNetworks(text) {
  if (typeof text !== "string" || text.length > 32768) return ({})
  var raw
  try { raw = JSON.parse(text) } catch (_) { return ({}) }
  if (!raw || raw.schema !== 1 || !isFinite(raw.timestamp) || typeof raw.timestamp !== "number") return ({})
  var result = {timestamp: raw.timestamp, networks: [], scanning: raw.scanning === true}
  if (["idle", "permission", "off", "scanning", "cached", "ready", "unavailable"].indexOf(raw.status) >= 0) result.status = raw.status
  if (typeof raw.joinId === "string" && /^[a-f0-9]{32}$/.test(raw.joinId)) result.joinId = raw.joinId
  if (["confirming", "saved", "exists", "cancelled", "failed", "invalid", "unavailable"].indexOf(raw.joinStatus) >= 0) result.joinStatus = raw.joinStatus
  if (Array.isArray(raw.networks)) raw.networks.slice(0, 32).forEach(function(net) {
    if (!net || typeof net.ssid !== "string" || !net.ssid || net.ssid.length > 32
        || /[\u0000-\u001f\u007f-\u009f\u202a-\u202e\u2066-\u2069]/.test(net.ssid)
        || ["open", "owe", "wpa2", "wpa3", "unsupported"].indexOf(net.security) < 0
        || typeof net.signal !== "number" || !isFinite(net.signal) || net.signal < 0 || net.signal > 100
        || typeof net.seenAt !== "number" || !isFinite(net.seenAt)) return
    result.networks.push({name: net.ssid, androidSecurity: net.security, signalStrength: net.signal / 100, seenAt: net.seenAt})
  })
  ;["rx_bytes", "tx_bytes"].forEach(function(key) {
    if (typeof raw[key] === "number" && isFinite(raw[key]) && raw[key] >= 0 && raw[key] < 9007199254740991) result[key] = raw[key]
  })
  if (raw.internet_ping_ms === "" || (typeof raw.internet_ping_ms === "number" && isFinite(raw.internet_ping_ms) && raw.internet_ping_ms >= 0 && raw.internet_ping_ms < 10000)) result.internet_ping_ms = raw.internet_ping_ms
  return result
}

function networkObjects(snapshot, details, kind, now, security, allowed) {
  if (!allowed) return []
  var connected = kind === "wifi" ? details.networkName : ""
  var networks = (snapshot.networks || []).filter(function(net) {
    return now >= net.seenAt && now - net.seenAt < 120000 && kind !== "off" && kind !== "unknown"
  }).map(function(net) {
    return {name: net.name, security: security[net.androidSecurity], androidSecurity: net.androidSecurity,
            signalStrength: net.signalStrength, connected: net.name === connected, known: net.name === connected}
  })
  if (connected && !networks.some(function(net) { return net.name === connected })) {
    networks.unshift({name: connected, security: security.unsupported, androidSecurity: "unsupported",
                      signalStrength: (details.signal || 0) / 100, connected: true, known: true})
  }
  return networks
}
