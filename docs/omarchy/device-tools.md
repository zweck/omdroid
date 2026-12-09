# The agent's device tool

Omdroid's agent chat (`TensorFoldActivity`) can act on the phone, not only talk: open an app or a
Settings page, change a volume stream or the torch, read and set the clipboard, share text through
Android's chooser, post a notification, vibrate, and report the phone's battery, storage, memory,
network and clock. The agent reaches these through a second tool, `device`, beside the `shell` tool
that runs commands inside the Linux guest.

The proxy (`ai/qwen-demo-server.py`) validates the call, asks the user on the same approval card a
shell command gets, sends it to the app over an abstract Unix socket and feeds the app's JSON reply
back to the model as tool output. A call that fails -- no app, no permission, no flash -- is a tool
error the model reads; it never crashes or hangs the run.

## Actions

| action | args | result |
|---|---|---|
| `device_info` | none | `{battery_percent, charging, free_storage_bytes, mem_available_bytes, network, ringer, volume:{media,ring,alarm}, screen:{w,h}, time_iso, tz}` |
| `list_apps` | none | `{apps:[{package,label}]}`: launcher-visible apps, one per package, sorted by label, at most 400 |
| `open_app` | `package` or `query` | `{package,label}`; a query matches the label case-insensitively, and a single label containing it; `ambiguous` (up to 8 `candidates`) rather than a guess, `unknown_app` if nothing matches |
| `open_url` | `url` | `{url}`; absolute `http`/`https` only (`bad_url`); `no_handler` if no app can open it |
| `share` | `text`, optional `subject` | `{}` through the system share chooser |
| `clipboard_get` | none | `{text}`, capped at 8192 characters |
| `clipboard_set` | `text` | `{}`, capped at 8192 |
| `notify` | `title`, `body` | `{}` on the app's existing notification channel |
| `volume` | `stream` (`media`, `ring`, `alarm`, `call`), `percent` 0-100 | `{stream,percent}`, the percent the phone actually applied |
| `torch` | `on` boolean | `{on}` |
| `vibrate` | `ms` 1-5000 | `{ms}` |
| `open_settings` | `page` (`wifi`, `bluetooth`, `battery`, `apps`, `display`, `sound`, `location`, `data_usage`, `notifications`) | `{}`; `notifications` opens this app's own notification settings |

The action set and each action's argument keys are closed on both sides: the proxy refuses an
action or key it does not know before the approval card, and the app validates again before it
executes anything (`DeviceActions.kt`, pinned by its JVM test). Argument rules: `open_app` takes
exactly one of `package` and `query`; text limits are 8192 for `text`, 2048 for `url`, 128 for
`title`, 1024 for `body`, 200 for `subject`, 255 for `package`/`query`; `percent` is an integer
0-100; `ms` is 1-5000; `stream` and `page` are the enums above.

## Boundaries

- **No other app's data.** There is no notification listener, no SMS, no call log, no contacts, no
  file access and no usage stats. The tool cannot read a message, a photo or another app's storage.
- **Activity launches need the chat on screen.** `open_app`, `open_url`, `share` and `open_settings`
  answer `not_foreground` unless `TensorFoldActivity` is resumed, so a call from a background run
  cannot pull another app off the screen. `clipboard_get`/`clipboard_set`, `notify`, `volume`,
  `torch`, `vibrate`, `device_info` and `list_apps` do not launch anything and work whenever the
  bridge is up.
- **One added permission: `VIBRATE`.** `notify` needs `POST_NOTIFICATIONS` on Android 13+, which
  the app requests and `docs/omarchy/tools/install.sh` grants; without it the call answers
  `not_permission`. The manifest's `<queries>` (launcher intents, `http`/`https` VIEW) are what let
  `list_apps`, `open_app` and `open_url` see other packages at all under Android 11+ visibility.
- **Best-effort hardware.** No flash gives `no_flash`, no vibrator gives `no_vibrator`, a refused
  volume change (Do Not Disturb or policy) gives `blocked`. Nothing is silently skipped.
- **A shell task stays a shell task.** This tool acts on Android; it does not run commands in
  the guest, and a guest command is not a way to touch Android. The prompt tells the model which
  is which.

## Where it lives

- Host: `app/src/main/kotlin/com/phoshdroid/app/agent/DeviceBridge.kt` (socket, uid gate, replies)
  and `DeviceActions.kt` (pure validation and result shaping, unit-tested without a device).
  `TensorFoldActivity` starts the listener in `onCreate`, republishes the endpoint after
  `SessionPrep` wipes the runtime directory, tracks `onResume`/`onPause` for the foreground rule,
  and stops it in `onDestroy`.
- Guest: `rootfs/overlay/etc/phoshdroid/ai/qwen-demo-server.py` -- the `device` tool kind in
  `_parse_json_tool_call`, `validate_device_args`, `call_device` and the agent loop's device branch.
- Endpoint: the host writes the abstract socket name `omdroid.device.<uid>.<uuid>` into
  `<prefix>/tmp/omarchy-runtime/omdroid-device-endpoint`, which the guest reads as
  `/run/user/1000/omdroid-device-endpoint` through the `XDG_RUNTIME_DIR` bind mount.

## Protocol

One connection carries one request: a 4-byte big-endian length followed by that many bytes of
UTF-8 JSON, and the reply in the same shape.

```json
{"v": 1, "id": "<uuid hex>", "action": "open_app", "args": {"package": "com.android.settings"}}
{"v": 1, "id": "<uuid hex>", "ok": true, "result": {"package": "com.android.settings", "label": "Settings"}}
{"v": 1, "id": "<uuid hex>", "ok": false, "error": "unknown_app", "message": "no launcher app matches that package or label"}
```

- Caps: request 64 KiB, reply 256 KiB, guest wait 15 s, host budget 10 s.
- Security is the kernel credential, not the name: the listener drops any connection whose
  `peerCredentials.uid` is not this app's uid. The socket is abstract (a leading NUL) because that
  crosses the PRoot pathname boundary -- the same transport as the IME and voice bridges.
- Guest-side errors without the app: `bridge_unavailable` (no endpoint file, an empty one, a dead
  socket), `timeout`, `bad_reply` (a reply that is not JSON or whose `id` does not match).
- Host-side errors the model may read: `unknown_app`, `ambiguous` (with `candidates`),
  `bad_url`, `no_handler`, `not_permission`, `no_flash`, `no_vibrator`, `not_foreground`,
  `blocked`, `failed`, `timeout`, `too_large`, `bad_request`, plus the validation codes
  `unknown_action`, `invalid_args`, `invalid_arg`, `missing_arg`.

## The approval path

A device call is an agent tool call, so it takes the shell tool's path exactly:

1. The model replies with one fenced `json` block. `_parse_json_tool_call` accepts
   `{"tool": "device", "action": ..., "args": {...}, "why": ...}`; an illegal action or argument
   becomes a `device_error` and is answered to the model without any approval or socket call.
2. The loop emits `command_request` with `tool: "device"`, `action`, `args`, `command` set to the
   one-line rendering `device: <action> {<args>}`, `cwd: ""` and `reason` from `why`. The chat page
   draws the same card it draws for a shell command.
3. `approve` (or `auto` for a chat that has auto-run on) executes it; `deny` answers "The user
   denied this device action"; a decision timeout and `/api/agent/stop` give the shell tool's
   `stopped` outcome. None of those three touch the app: the deny test proves the bridge sees zero
   connections.
4. The reply is persisted as a `tool` message with `tool: "device"`, `action` and `args`, and the
   model's next turn rebuilds the call from it (`_build_upstream_messages`), so it sees what it
   asked for and what came back, not a bare sentence.

## Verifying on a phone, without tapping the screen

`export TABLET_SERIAL=<adb serial>` first; every tool below refuses to run without it. Use
`com.phoshdroid.app` for the Omdroid APK and `com.phoshdroid.tensorfold` for the Agent APK
(`$PKG` below).

```bash
S=$TABLET_SERIAL; PKG=com.phoshdroid.tensorfold
docs/omarchy/tools/install.sh                                  # installs and grants POST_NOTIFICATIONS
adb -s "$S" shell am start -n "$PKG"/.TensorFoldActivity       # the chat activity; no session needed
adb -s "$S" shell run-as "$PKG" cat files/usr/tmp/omarchy-runtime/omdroid-device-endpoint
```

That prints the socket name, which proves the activity published the endpoint. The transport itself
is best exercised from the guest, which is the real client (its proot runs as the app's uid, so the
credential check passes). Write the probe to a file and run it there (both guest tools use the
Omdroid APK's package; for the Agent APK push and run it with `run-as com.phoshdroid.tensorfold`):

```bash
cat > /tmp/device-probe.py <<'PY'
import json, socket, struct
name = open("/run/user/1000/omdroid-device-endpoint").read().strip()
sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
sock.settimeout(5)
sock.connect("\0" + name)
body = json.dumps({"v": 1, "id": "probe", "action": "device_info", "args": {}}).encode()
sock.sendall(struct.pack(">I", len(body)) + body)
length = struct.unpack(">I", sock.recv(4))[0]
print(sock.recv(length).decode())
PY
docs/omarchy/tools/gpush.sh /tmp/device-probe.py /home/omarchy/device-probe.py
docs/omarchy/tools/gx.sh 'python3 /home/omarchy/device-probe.py'
```

It prints a `{"v":1,"id":"probe","ok":true,"result":{...}}` frame with battery, storage, memory,
network, ringer, volumes, screen and time. Swap `action`/`args` for `{"action": "torch", "args":
{"on": true}}` or `{"action": "open_settings", "args": {"page": "wifi"}}` to exercise those; an
`open_*` action while the chat is not in front answers `not_foreground`.

The full agent path, card included, needs the agent session running (tap Start once, then leave
it): from the guest, POST a prompt to the proxy and answer its card.

```bash
docs/omarchy/tools/gx.sh 'curl -sN -H "content-type: application/json" -d "{\"prompt\": \"Open the Settings app\", \"agent\": true}" http://127.0.0.1:8081/api/chat/stream'
```

The stream pauses at a `command_request` event carrying `tool: "device"` and its `id`; whether it
comes from the model is the model's call. Approve it and the phone opens Settings:

```bash
docs/omarchy/tools/gx.sh 'curl -s -H "content-type: application/json" -d "{\"id\": \"<id>\", \"decision\": \"approve\"}" http://127.0.0.1:8081/api/agent/decision'
```

`POST /api/agent/stop` with the run id stops the loop, and `deny` never reaches the app. The
host-side tests (`docs/omarchy/tools/test_llamacpp_backend.py`, `DeviceTool` and
`DeviceThroughTheProxy`) cover the parse, the card, the deny and the frame without a phone.
