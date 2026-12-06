#!/usr/bin/env python3
"""Ready marker, layer-fit and UI-mode watcher for the Omarchy guest session.

Started by start.sh before cage starts. Contract halves:
  * section 2 - write $XDG_RUNTIME_DIR/omarchy-ready once the desktop is really
    drawn: Hyprland answers, one enabled monitor equals the even-rounded X root,
    the layers omarchy-background and omarchy-bar fit its logical size, and in
    the mobile UI the bottom layer (omamobile-dock on an empty workspace, or the
    omamobile-home-strip under an app) is mapped.
    start.sh removes a stale marker; the host removes it too.
  * section 3 - after a live X root change, keep the shell's layers in step with
    the monitor (no session restart, no user action).
  * section 8 - when the mode changes ($HOME/.config/omdroid/ui-pin when it
    names a mode, else $HOME/.config/omdroid/ui, which the host writes on a
    dock/undock), re-apply omdroid-ui.sh and the plugin index, put the monitor
    back on the X root, restart only the shell, then reload Hyprland's config
    (config-only) for the looknfeel half. The session and its windows are never
    touched.
  * launch contract section 4 (F6) - the UI scale follows the display: the host writes
    $HOME/.config/omdroid/ui-scale (1 or 2) for the display the desktop is on, and the
    watcher follows that scale unless the desktop Display panel saved an explicit
    numeric choice in monitors.lua. It applies the choice with the runtime rule for the
    size, then the layer remedy restarts only the shell. OMDROID_SCALE_FOLLOW=0 (in
    session.env) turns it off, and a missing or unreadable file changes nothing.
  * after ready, keep the Hyprland monitor equal to the even-rounded X root:
    monitors.lua builds its mode from the start-time size, so any config reload
    (Hyprland reloads by itself when a config file changes) puts the start-time
    mode back after a dock. A runtime monitor rule (hyprctl eval) undoes it.
  * the mobile UI's bottom layer is judged the same way as the bar and the
    background: when neither the dock nor the home strip is mapped and nothing
    explains it (no drawer, no fullscreen window, no lock), the same shell
    restart is the remedy. Without this the watcher was blind to the dock, so a
    shell that lost it through an Android activity covering the surface stayed
    without one for the rest of the session (r12 preferences excursion).

The X root is the authority for the size; the host hint is never consulted here.
Log: /tmp/omarchy-watch.log (guest /tmp), one line per state change.
Acting on a stale layer is capped per monitor size and logged when it gives up.

Dry run without Hyprland: OMDROID_WATCH_UI_SCRIPT / OMDROID_WATCH_INDEX_SCRIPT
point the switch at a scratch copy, OMDROID_ROOT is honoured by omdroid-ui.sh
itself, and OMARCHY_WATCH_LOG moves the log out of /tmp. `switch_ui(mode)` is the
entry point the dry run calls; with no Hyprland it applies the files and reports
the shell restart as deferred.

Hyprland is queried over its own request socket (`hypr/<signature>/.socket.sock`,
`j/monitors` / `j/layers`), so a poll forks nothing; `hyprctl` stays only for the
state-changing calls and as the fallback when the socket does not answer. The
query runs every tick until the marker is written and for 10 s after a size, mode
or shell change, then once per OMDROID_WATCH_HEARTBEAT (default 2 s). The loop
waits on the X11 display socket (root StructureNotify + RandR screen-change
events) with a 250 ms fallback when idle and drops to 50 ms (`HOT_POLL`) after a
root-size change or while the monitor disagrees with the root.
OMDROID_WATCH_LEGACY=1 restores the old hyprctl-every-tick behaviour;
OMDROID_WATCH_XEVENTS=0 disables X11 event wakeup.
"""
import ctypes
import glob
import json
import os
import re
import select
import shutil
import socket
import subprocess
import time

_REAL_TIME = time

RUNTIME = os.environ.get("XDG_RUNTIME_DIR", "/run/user/1000")
MARKER = os.path.join(RUNTIME, "omarchy-ready")
LOG_PATH = os.environ.get("OMARCHY_WATCH_LOG", "/tmp/omarchy-watch.log")
# A restart that kills the shell instead of bringing it back leaves this behind, so the
# failure outlives the log and the next session can report it.
FAIL_PATH = os.path.join(os.path.expanduser("~"), ".local", "state", "omdroid", "shell-restart-failed")
# How long one recovery launch gets to bring the layers back before this size is left alone.
RECOVER_WAIT = 10.0
# The monitor size whose actions are spent after a lost shell: one-shot, cleared by a new size.
EXHAUSTED = []
POLL = 0.25          # seconds between evaluations in steady state
HOT_POLL = 0.05      # seconds between evaluations while a root change is settling
FAST_S = 2.0         # keep HOT_POLL this long after a root change or monitor fit
STABLE_S = 1.5       # a new monitor size must hold this long before we act
# A layer mismatch gets its own, longer grace. The soft keyboard shrinks the X root, the
# shell's background layer follows the shrink but can lag the growth back, and with the
# STABLE_S grace every keyboard dismissal killed and relaunched the whole shell 2 s later
# (the blink the owner felt). Five seconds costs nothing when a layout is genuinely broken
# (a rotation does not fix itself) and keeps a keyboard toggle away from the remedy.
LAYERS_GRACE = 5.0


def _env_positive(name, default):
    """A positive float from the environment, or `default`."""
    try:
        value = float(os.environ.get(name, ""))
    except ValueError:
        return default
    return value if value > 0 else default


HEARTBEAT = _env_positive("OMDROID_WATCH_HEARTBEAT", 2.0)  # steady-state query interval
HOT_S = 10.0         # query every tick this long after a size, mode or shell change
LEGACY = os.environ.get("OMDROID_WATCH_LEGACY") == "1"  # old hyprctl-every-tick path
XEVENTS = os.environ.get("OMDROID_WATCH_XEVENTS", "1") != "0"  # wake early on X root events
RELAYOUT = os.environ.get("OMDROID_WATCH_RELAYOUT", "1") != "0"  # soft relayout on stale layers
RELAYOUT_CAP = 2     # at most two soft nudges ("0x0" and "auto") per monitor size
RELAYOUT_RETRY_S = 0.25  # wait between soft relayout attempts
LAST_POS = ["auto"]  # last hl.monitor position applied; alternating forces a soft mismatch

RETRY_CAP = 3        # actions per monitor size, then give up loudly
OMARCHY = os.environ.get("OMARCHY_PATH", "/usr/share/omarchy")
ACT = os.environ.get("OMARCHY_WATCH_ACT", "1") == "1"
HOME = os.environ.get("HOME", "/home/omarchy")
UI_FILE = os.path.join(HOME, ".config", "omdroid", "ui")
UI_PIN = os.path.join(HOME, ".config", "omdroid", "ui-pin")
UI_SCALE = os.environ.get("OMDROID_WATCH_SCALE_FILE", os.path.join(HOME, ".config", "omdroid", "ui-scale"))
MONITOR_CONFIG = os.path.join(HOME, ".config", "hypr", "monitors.lua")
SCALE_FOLLOW = os.environ.get("OMDROID_SCALE_FOLLOW", "1") != "0"
UI_SCRIPT = os.environ.get("OMDROID_WATCH_UI_SCRIPT", "/etc/phoshdroid/omdroid-ui.sh")
INDEX_SCRIPT = os.environ.get("OMDROID_WATCH_INDEX_SCRIPT", "/etc/phoshdroid/omarchy-plugin-index.sh")
# The mobile UI's bottom layer (omamobile.launcher): the dock on an empty
# workspace, the home strip under an app. Both are Variants over
# Quickshell.screens and neither is the shell's bar or background, so this
# watcher used to check only those two and could not see the dock stay gone
# after a preferences excursion (r12): the marker, the layer fit and every
# remedy were all happy while the bottom of the screen stayed empty.
BOTTOM_NAMES = ("omamobile-dock", "omamobile-home-strip")
DRAWER = "omamobile-launcher"
LOCK_PREFIX = "omarchy-lock"


def log(msg):
    try:
        with open(LOG_PATH, "a") as fh:
            now = time.time()
            fh.write(time.strftime("%H:%M:%S") +
                     ".%03d " % int((now % 1) * 1000) + msg + "\n")
    except OSError:
        pass


x11 = ctypes.CDLL("libX11.so.6")
Window = ctypes.c_ulong
x11.XOpenDisplay.restype = ctypes.c_void_p
x11.XOpenDisplay.argtypes = [ctypes.c_char_p]
x11.XCloseDisplay.argtypes = [ctypes.c_void_p]
x11.XDefaultRootWindow.restype = Window
x11.XDefaultRootWindow.argtypes = [ctypes.c_void_p]
x11.XGetGeometry.argtypes = [
    ctypes.c_void_p, Window, ctypes.POINTER(Window),
    ctypes.POINTER(ctypes.c_int), ctypes.POINTER(ctypes.c_int),
    ctypes.POINTER(ctypes.c_uint), ctypes.POINTER(ctypes.c_uint),
    ctypes.POINTER(ctypes.c_uint), ctypes.POINTER(ctypes.c_uint),
]
x11.XConnectionNumber.argtypes = [ctypes.c_void_p]
x11.XConnectionNumber.restype = ctypes.c_int
x11.XSelectInput.argtypes = [ctypes.c_void_p, Window, ctypes.c_long]
x11.XSelectInput.restype = ctypes.c_int
x11.XPending.argtypes = [ctypes.c_void_p]
x11.XPending.restype = ctypes.c_int
x11.XNextEvent.argtypes = [ctypes.c_void_p, ctypes.c_void_p]
x11.XNextEvent.restype = ctypes.c_int
x11.XFlush.argtypes = [ctypes.c_void_p]
x11.XFlush.restype = ctypes.c_int
x11.XSetErrorHandler.restype = ctypes.c_void_p
_HANDLER = ctypes.CFUNCTYPE(ctypes.c_int, ctypes.c_void_p, ctypes.c_void_p)(lambda d, e: 0)
x11.XSetErrorHandler(_HANDLER)

STRUCTURE_NOTIFY_MASK = 1 << 17       # ConfigureNotify on the root window itself
RR_SCREEN_CHANGE_NOTIFY_MASK = 1 << 0  # RandR RRScreenChangeNotify on root
_XRANDR = None
try:
    _XRANDR = ctypes.CDLL("libXrandr.so.2")
    _XRANDR.XRRQueryExtension.argtypes = [
        ctypes.c_void_p, ctypes.POINTER(ctypes.c_int), ctypes.POINTER(ctypes.c_int),
    ]
    _XRANDR.XRRQueryExtension.restype = ctypes.c_int
    _XRANDR.XRRSelectInput.argtypes = [ctypes.c_void_p, Window, ctypes.c_int]
    _XRANDR.XRRSelectInput.restype = None
except OSError:
    _XRANDR = None

_DPY = None
_XFD = None
_X_EVENTS = False


def _subscribe_root_events(dpy, root):
    """Select root-only resize events on the existing X11 connection.

    StructureNotifyMask delivers ConfigureNotify when the root window itself is
    resized (never child-window traffic). XRandR's RRScreenChangeNotifyMask is
    added when libXrandr and the RandR extension are present. Returns the X11
    socket fd on success, or None to stay on plain polling.
    """
    if not XEVENTS:
        return None
    try:
        fd = x11.XConnectionNumber(dpy)
        if fd < 0:
            return None
        x11.XSelectInput(dpy, root, STRUCTURE_NOTIFY_MASK)
        if _XRANDR is not None:
            ev_base = ctypes.c_int()
            err_base = ctypes.c_int()
            if _XRANDR.XRRQueryExtension(dpy, ctypes.byref(ev_base), ctypes.byref(err_base)):
                _XRANDR.XRRSelectInput(dpy, root, RR_SCREEN_CHANGE_NOTIFY_MASK)
        x11.XFlush(dpy)
        return fd
    except (OSError, AttributeError):
        return None


def _drain_x_events(dpy, limit=256):
    """Consume all queued X11 events without blocking. Returns count drained."""
    ev = (ctypes.c_long * 24)()
    count = 0
    while count < limit and x11.XPending(dpy) > 0:
        x11.XNextEvent(dpy, ctypes.byref(ev))
        count += 1
    return count


def poll_interval(now, fast_until, hot_until=0.0, st=None):
    """Seconds to wait before the next evaluation.

    Steady state uses POLL (250 ms) so an idle session stays cheap. After a
    root-size change or monitor fit (until fast_until), or while the monitor
    still disagrees with the X root inside the hot window, drop to HOT_POLL
    (50 ms) so the refit and its confirmation do not sit through a 250 ms
    sleep. Once the size has held and the monitor matches, or once hot_until
    expires (so an unrecoverable mismatch never spins), return to POLL.
    """
    if now < fast_until:
        return HOT_POLL
    if (now < hot_until and st and not st.get("missing")
            and not st.get("mon_is_root")):
        return HOT_POLL
    return POLL


def wait_for_tick(delay):
    """Sleep up to `delay` seconds, waking at once on an X root resize event.

    Uses select() on the already-open X11 connection so an idle watcher costs
    no extra CPU while still reacting immediately when Xlorie resizes the root.
    Falls back to time.sleep(delay) when no X display is open, when XEVENTS is
    off, or when a test harness replaces `time` with a simulated clock.
    Returns True if woken by an X event, False on timeout or plain sleep.
    """
    if delay <= 0:
        return False
    if (_DPY is None or _XFD is None or not _X_EVENTS
            or not XEVENTS or time is not _REAL_TIME):
        time.sleep(delay)
        return False
    if _drain_x_events(_DPY) > 0:
        return True
    try:
        ready_fds, _, _ = select.select([_XFD], [], [], delay)
    except (OSError, ValueError):
        time.sleep(delay)
        return False
    if not ready_fds:
        return False
    if _drain_x_events(_DPY) > 0:
        return True
    # Readable fd with no complete X event yet: bound any spurious wakeup.
    time.sleep(min(delay, HOT_POLL))
    return False


def xroot():
    """(width, height) of the X root, or None. Keeps one connection open."""
    global _DPY, _XFD, _X_EVENTS
    if _DPY is None:
        _DPY = x11.XOpenDisplay(os.environ.get("DISPLAY", ":0").encode())
        if not _DPY:
            _DPY = None
            return None
        root = x11.XDefaultRootWindow(_DPY)
        _XFD = _subscribe_root_events(_DPY, root)
        _X_EVENTS = _XFD is not None
    else:
        root = x11.XDefaultRootWindow(_DPY)
    r, x, y = Window(), ctypes.c_int(), ctypes.c_int()
    w, h, bw, depth = (ctypes.c_uint() for _ in range(4))
    ok = x11.XGetGeometry(_DPY, root, ctypes.byref(r), ctypes.byref(x), ctypes.byref(y),
                          ctypes.byref(w), ctypes.byref(h), ctypes.byref(bw), ctypes.byref(depth))
    return (w.value, h.value) if ok else None


def signature():
    """The newest Hyprland instance dir name (this session's IPC signature)."""
    dirs = [d for d in glob.glob(os.path.join(RUNTIME, "hypr", "*")) if os.path.isdir(d)]
    if not dirs:
        return None
    return os.path.basename(max(dirs, key=os.path.getmtime))


def ctl(what, sig, timeout=5):
    exe = shutil.which("hyprctl")
    if not exe:
        return None
    env = dict(os.environ, HYPRLAND_INSTANCE_SIGNATURE=sig)
    try:
        r = subprocess.run([exe, "-j", what], capture_output=True, text=True,
                           timeout=timeout, env=env)
    except (OSError, subprocess.TimeoutExpired):
        return None
    if r.returncode != 0:
        return None
    try:
        return json.loads(r.stdout)
    except ValueError:
        return None


def socket_request(what, sig, timeout=2.0):
    """`j/<what>` on Hyprland's request socket: parsed JSON, or None.

    Hyprland answers and closes the connection, so read to EOF. A missing
    socket, a refused connect, a read timeout or a malformed answer returns
    None, and the caller falls back to `hyprctl` for that call.
    """
    path = os.path.join(RUNTIME, "hypr", sig, ".socket.sock")
    if not os.path.exists(path):
        return None
    sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    sock.settimeout(timeout)
    try:
        sock.connect(path)
        sock.sendall(("j/" + what).encode())
        data = b""
        while True:
            chunk = sock.recv(65536)
            if not chunk:
                break
            data += chunk
    except OSError:
        return None
    finally:
        sock.close()
    try:
        return json.loads(data.decode("utf-8", "replace"))
    except ValueError:
        return None


def socket_eval(lua, sig, timeout=2.0):
    """Send `/eval <lua>` over Hyprland's request socket. Returns reply text, or None."""
    path = os.path.join(RUNTIME, "hypr", sig, ".socket.sock")
    if not os.path.exists(path):
        return None
    if LEGACY:
        exe = shutil.which("hyprctl")
        if not exe:
            return None
        env = dict(os.environ, HYPRLAND_INSTANCE_SIGNATURE=sig)
        try:
            r = subprocess.run([exe, "eval", lua], capture_output=True, text=True,
                               timeout=timeout, env=env)
            return (r.stdout or "").strip() if r.returncode == 0 else f"rc={r.returncode}"
        except (OSError, subprocess.TimeoutExpired):
            return None
    sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    sock.settimeout(timeout)
    try:
        sock.connect(path)
        sock.sendall(("/eval " + lua).encode())
        data = b""
        while True:
            chunk = sock.recv(65536)
            if not chunk:
                break
            data += chunk
    except OSError:
        return None
    finally:
        sock.close()
    return data.decode("utf-8", "replace").strip()


def hypr(what, sig, timeout=2.0):
    """`j/<what>` from Hyprland: the socket first, `hyprctl -j` as the fallback.

    The fallback keeps a protocol surprise at the old behaviour (one hyprctl
    fork for that query); OMDROID_WATCH_LEGACY=1 forces it for the device A/B.
    """
    if not LEGACY:
        value = socket_request(what, sig, timeout)
        if value is not None:
            return value
    return ctl(what, sig)


def surface(it):
    """`WxH` of a layer surface dict, or `none`."""
    if not it:
        return "none"
    return f"{it.get('w')}x{it.get('h')}"


def layer_inventory(st):
    """Every mapped layer namespace with its size, sorted, for the log.

    A readiness fault names only the layer it wants ("bar=none"), which cannot
    say whether the shell drew nothing or drew something under a different
    namespace. Listing what is actually mapped lets one session settle that
    instead of repeating the same missing-bar line until the host times out.
    """
    items = st.get("surf") or {}
    if not items:
        return "none"
    return ", ".join(f"{name} {surface(it)}" for name, it in sorted(items.items()))


def fullscreen_here(st, clients):
    """A real fullscreen window (mode bit 2) on the monitor's active workspace.

    A maximized window reports 1, and the mobile UI keeps its bottom surfaces
    for it; only a real fullscreen window hides both, so only bit 2 skips the
    bottom-layer check. Clients are read only when that check needs them.
    """
    ws = st.get("workspace")
    for c in clients or []:
        if not isinstance(c, dict):
            continue
        if ws and (c.get("workspace") or {}).get("name") not in (None, ws):
            continue
        try:
            if int(c.get("fullscreen") or 0) & 2:
                return True
        except (TypeError, ValueError):
            continue
    return False


def bottom_state(st, mode, clients=None):
    """Is the mobile UI's bottom layer there when it should be? `(verdict, detail)`.

    `ok`      a dock or a home strip is mapped, or the desktop UI is loaded (it
              has no dock of ours, and the watcher has never judged its bottom
              edge).
    `skip`    neither is mapped and that is right: the drawer is open over an
              app (the strip goes away under it), a real fullscreen window is on
              the active workspace (both hide for it), or the screen is locked.
              Restarting the shell here would be a blink for nothing.
    `missing` neither is mapped and nothing explains it: the shell lost its
              bottom layer, which is the fault this check exists for.
    `unknown` the verdict needs the client list and none was passed; the caller
              re-asks with `j/clients` and never acts on a blind reading.
    """
    if mode != "mobile":
        return "ok", "desktop ui"
    surf = st.get("surf") or {}
    for name in BOTTOM_NAMES:
        if name in surf:
            return "ok", name
    if DRAWER in surf:
        return "skip", "drawer open"
    if any(str(n).startswith(LOCK_PREFIX) for n in surf):
        return "skip", "locked"
    if clients is None:
        return "unknown", "needs the client list"
    if fullscreen_here(st, clients):
        return "skip", "fullscreen window"
    return "missing", "no dock and no home strip"


def layers_exact(bg, bar, surf, lw, lh):
    """True when present shell layers match the monitor's exact logical size.

    Unlike `layers_ok` (which allows an oversized wallpaper so the destructive
    shell-restart path never fires on a keyboard shrink), this detects both
    oversized and undersized layers — and bottom-anchored mobile layers left at
    the old monitor height — so the non-destructive soft relayout can update
    them without restarting Quickshell. Returns True when neither background
    nor bar exists (a missing shell belongs to the restart path, not relayout).
    """
    if not bg and not bar:
        return True
    if bg and (abs(bg["w"] - lw) > 1 or abs(bg["h"] - lh) > 1):
        return False
    if bar and abs(bar["w"] - lw) > 1:
        return False
    for name in BOTTOM_NAMES:
        it = (surf or {}).get(name)
        if it and "y" in it and (abs(it["w"] - lw) > 1 or abs((it["y"] + it["h"]) - lh) > 1):
            return False
    return True


def evaluate(root=None, hypr_data=None):
    """One snapshot. Returns a dict; `missing` names what is not there yet.

    `root` and `hypr_data` let the main loop reuse the X reading it already has
    and skip the Hyprland query on ticks where nothing can have changed; the
    defaults read the root and query Hyprland now, which is what the settle and
    switch paths want.
    """
    if root is None:
        root = xroot()
    if not root:
        return {"missing": "no X display"}
    rw, rh = root
    tw, th = rw & ~1, rh & ~1
    sig = signature()
    if not sig:
        return {"missing": "no Hyprland instance dir"}
    if hypr_data is None:
        hypr_data = (hypr("monitors", sig), hypr("layers", sig))
    mons, layers = hypr_data
    if not isinstance(mons, list):
        return {"missing": "Hyprland IPC does not answer"}
    enabled = [m for m in mons if not m.get("disabled")]
    if len(enabled) != 1:
        return {"missing": f"{len(enabled)} enabled monitors"}
    m = enabled[0]
    levels = ((layers or {}).get(m.get("name"), {}) or {}).get("levels", {}) or {}
    surf = {}
    for items in levels.values():
        for it in items or []:
            surf[it.get("namespace")] = it
    scale = m.get("scale") or 1
    lw = int(round(m.get("width", 0) / scale))
    lh = int(round(m.get("height", 0) / scale))
    bg = surf.get("omarchy-background")
    bar = surf.get("omarchy-bar")
    # A background layer LARGER than the monitor is not a fault: it crops, which is
    # what a wallpaper is for. Only a layer smaller than the monitor is stale, and
    # that is what the remedy exists to fix. Exact size was wrong the moment the
    # keyboard could shrink the X root: the background stayed at the session size,
    # the fit test failed, and every keyboard toggle restarted the shell.
    bg_ok = bool(bg) and bg["w"] >= lw - 1 and bg["h"] >= lh - 1
    bar_ok = bool(bar) and abs(bar["w"] - lw) <= 1
    exact = layers_exact(bg, bar, surf, lw, lh)
    return {
        "missing": None,
        "root": (rw, rh),
        "target": (tw, th),
        "mon": (m.get("width"), m.get("height")),
        "scale": scale,
        "hz": m.get("refreshRate"),
        "transform": int(m.get("transform") or 0),
        "logical": (lw, lh),
        "workspace": (m.get("activeWorkspace") or {}).get("name"),
        "surf": surf,
        "bg": bg,
        "bar": bar,
        "mon_is_root": (m.get("width"), m.get("height")) == (tw, th),
        "layers_ok": bg_ok and bar_ok,
        "layers_exact": exact,
        "bg_ok": bg_ok,
        "bar_ok": bar_ok,
    }


def write_marker(st):
    text = f"ready {int(time.time())} {st['mon'][0]}x{st['mon'][1]} scale={st['scale']:g}\n"
    tmp = MARKER + ".tmp"
    with open(tmp, "w") as fh:
        fh.write(text)
    os.replace(tmp, MARKER)


def read_mode(path):
    """`mobile` or `desktop` from one mode file, or None when absent or anything else."""
    try:
        with open(path) as fh:
            value = fh.read().strip()
    except OSError:
        return None
    return value if value in ("mobile", "desktop") else None


def ui_mode(path=None, pin_path=None):
    """The mode the guest applies (contract section 8).

    The user's pin (`~/.config/omdroid/ui-pin`) wins while it names a mode; `auto`,
    missing or anything else defers to the host's `~/.config/omdroid/ui`. Missing
    or unknown there means `mobile`, the same default omdroid-ui.sh uses, so a
    guest started without the host writing either file behaves as before.
    """
    return read_mode(pin_path or UI_PIN) or read_mode(path or UI_FILE) or "mobile"


def configured_scale(path=None):
    """Read the literal scale saved by Omarchy's Display panel; never evaluate Lua.

    The shipped declaration uses the launch environment. The panel replaces it
    with a numeric literal when the user chooses a scale. That explicit choice
    takes precedence over Android's automatic density choice, including 1.6x.
    """
    try:
        with open(path or MONITOR_CONFIG) as fh:
            text = fh.read(65536)
    except (OSError, UnicodeError):
        return None
    match = re.search(
        r"^[ \t]*local[ \t]+omarchy_monitor_scale[ \t]*=[ \t]*([0-9]+(?:\.[0-9]+)?)[ \t]*(?:--[^\n]*)?$",
        text, re.MULTILINE,
    )
    if match:
        value = float(match.group(1))
        if 1 <= value <= 4:
            return value
    return None


def wanted_scale(path=None, monitor_path=None):
    """The panel's explicit scale, otherwise the host's automatic scale (1 or 2).

    The host (DockMonitor, LauncherActivity) writes ~/.config/omdroid/ui-scale for the
    display the desktop is on. Without a desktop selection, a missing or unreadable
    host file, or any value other than 1/2, means None. OMDROID_SCALE_FOLLOW=0 also
    returns None, leaving the start-time/configured scale alone.
    """
    if not SCALE_FOLLOW:
        return None
    manual = configured_scale(monitor_path)
    if manual is not None:
        return manual
    try:
        with open(path or UI_SCALE) as fh:
            value = fh.read().strip()
    except OSError:
        return None
    return {"1": 1, "2": 2}.get(value)


def scale_matches(st, want):
    """True when the monitor already runs the wanted scale (or none is wanted)."""
    return want is None or abs((st.get("scale") or 1) - want) < 0.01


def run_script(path, label, timeout=60):
    """Run one guest script; `label rc=0`, or the failing line, never an exception."""
    if not os.path.exists(path):
        return f"{label} missing ({path})"
    try:
        r = subprocess.run(["bash", path], capture_output=True, text=True, timeout=timeout)
    except (OSError, subprocess.TimeoutExpired) as e:
        return f"{label} failed: {e}"
    if r.returncode != 0:
        tail = (r.stderr or r.stdout or "").strip().splitlines()
        return f"{label} rc={r.returncode}: " + (tail[-1] if tail else "no output")
    return f"{label} rc=0"


def reload_config(sig, timeout=15):
    """`hyprctl reload config-only`, for the looknfeel half of the switch.

    config-only: a full reload re-applies the monitor rule, and monitors.lua
    builds that rule from the START-TIME size, so after a dock it would put the
    session-start mode back (r7 device round: 3200x1970 on a 1920x914 cage).
    """
    exe = shutil.which("hyprctl")
    if not exe or not sig:
        return "hyprctl missing"
    env = dict(os.environ, HYPRLAND_INSTANCE_SIGNATURE=sig)
    try:
        r = subprocess.run([exe, "reload", "config-only"], capture_output=True, text=True,
                           timeout=timeout, env=env)
    except (OSError, subprocess.TimeoutExpired) as e:
        return f"hyprctl reload config-only failed: {e}"
    return f"hyprctl reload config-only rc={r.returncode}"


def fit_monitor(st, timeout=10, scale=None):
    """Put the Hyprland monitor on the even-rounded X root with a runtime rule.

    Hyprland follows cage on its own, but every config reload (an explicit one,
    or Hyprland's autoreload when omdroid-ui.sh edits looknfeel.lua) re-applies
    monitors.lua, whose mode is the size at session start. `hyprctl eval` with
    `hl.monitor` puts the current size back at once (measured on the tablet:
    3200x1970 -> 1920x914 in one call); scale and refresh are kept, unless `scale`
    names the wanted scale (F6): then the same rule carries it. For automatic host
    scaling, GDK_SCALE follows in a second, best-effort call. An explicit desktop
    selection keeps the GTK environment set by monitors.lua instead of rounding
    the monitor scale into a different GTK setting.
    """
    exe = shutil.which("hyprctl")
    sig = signature()
    if not exe or not sig:
        return "monitor fit skipped: no hyprctl or Hyprland instance"
    tw, th = st["target"]
    hz = st.get("hz") or 120.0
    new_scale = st["scale"] if scale is None else scale
    lua = ('hl.monitor({ output = "", mode = "%dx%d@%.3f", position = "auto", '
           'scale = %g, transform = 0 })' % (tw, th, hz, new_scale))
    env = dict(os.environ, HYPRLAND_INSTANCE_SIGNATURE=sig)
    try:
        r = subprocess.run([exe, "eval", lua], capture_output=True, text=True,
                           timeout=timeout, env=env)
    except (OSError, subprocess.TimeoutExpired) as e:
        return f"monitor fit failed: {e}"
    if r.returncode == 0:
        LAST_POS[0] = "auto"
    line = f"monitor fit {tw}x{th} scale {new_scale:g} rc={r.returncode}"
    if scale is not None and abs(scale - st["scale"]) >= 0.01 and configured_scale() is None:
        try:
            r2 = subprocess.run([exe, "eval", 'hl.env("GDK_SCALE", "%d")' % int(round(scale))],
                                capture_output=True, text=True, timeout=timeout, env=env)
            line += f"; GDK_SCALE {int(round(scale))} rc={r2.returncode}"
        except (OSError, subprocess.TimeoutExpired) as e:
            line += f"; GDK_SCALE failed: {e}"
    return line


def relayout_layers(st, sig=None):
    """Trigger Hyprland's soft monitor relayout so xdg_output and layers update.

    On a nested Wayland output resize (cage -> aquamarine SStateEvent), Hyprland
    0.56.1 calls CMonitor::applyMonitorRule() directly and skips
    CMonitorLayoutController::arrange() (CXDGOutputProtocol::updateAllOutputs)
    and IHyprRenderer::arrangeLayersForMonitor(). Re-applying the current mode,
    scale and transform while alternating position between "0x0" and "auto"
    (both place a single monitor at 0,0) produces COMPARISON_SOFT_MISMATCH in
    ensureMonitorStatus(): no modeset, no swapchain rebuild, no shell restart,
    and both xdg_output logical_size and layer configures are emitted at once.
    """
    sig = sig or signature()
    if not sig:
        return "relayout skipped: no Hyprland instance"
    mw, mh = st["mon"]
    hz = st.get("hz") or 120.0
    scale = st.get("scale") or 1
    transform = st.get("transform") or 0
    pos = "0x0" if LAST_POS[0] == "auto" else "auto"
    LAST_POS[0] = pos
    lua = ('hl.monitor({ output = "", mode = "%dx%d@%.3f", position = "%s", '
           'scale = %g, transform = %d })' % (mw, mh, hz, pos, scale, transform))
    reply = socket_eval(lua, sig)
    if reply is None:
        return f"relayout {mw}x{mh} pos={pos} skipped: no socket"
    return f"relayout {mw}x{mh} pos={pos} reply={reply or 'empty'}"


# Non-empty while a UI switch could not restart the shell because of the rate
# limit: the main loop restarts it as soon as the limit allows, so the old UI
# is never left on screen (it used to be dropped for good).
PENDING_RESTART = []


def switch_ui(mode, st=None):
    """Apply a UI mode in place (contract section 8). Returns one summary line.

    Step 1, writing the mode file, is the host's job (or the user's pin) - this
    runs only when the mode already changed. Then, in this order: omdroid-ui.sh
    (idempotent and key-level, so a second run rewrites nothing), the plugin
    index the shell reads instead of scanning, the monitor put back on the X root
    when a config reload moved it (omdroid-ui.sh edits looknfeel.lua and Hyprland
    reloads on its own), a restart of the shell alone (omarchy-restart-shell,
    about 2.4 s; queued when the rate limit is reached, never dropped), and a
    config-only Hyprland reload for the looknfeel.lua block.

    Called directly by the dry run, where there is no Hyprland: the first two
    steps still run and everything after them is reported as deferred.
    """
    parts = [run_script(UI_SCRIPT, "omdroid-ui"), run_script(INDEX_SCRIPT, "plugin-index")]
    if st is None:
        st = evaluate()
    if st.get("missing"):
        parts.append("shell restart deferred: " + st["missing"])
        return "; ".join(parts)
    want = wanted_scale()
    if not st.get("mon_is_root") or not scale_matches(st, want):
        parts.append(fit_monitor(st, scale=want))
        time.sleep(0.5)
    if not ACT:
        parts.append("shell restart off (OMARCHY_WATCH_ACT=0)")
        return "; ".join(parts)
    if not may_act():
        PENDING_RESTART[:] = [mode]
        parts.append("shell restart rate limited (6 per 60 s, 2 s apart), queued")
        return "; ".join(parts)
    PENDING_RESTART[:] = []
    parts.append(act())
    took = settle()
    if took is None:
        verdict, facts = shell_after_failure()
        if verdict == "failed":
            write_failure(facts)
            ok, line = recover(st)
            parts.append("shell restart FAILED (%s), not retried; %s" % (facts, line))
            if not ok:
                mark_exhausted(st)
        else:
            parts.append("layers still do not fit 8 s after the restart (%s)" % facts)
    else:
        parts.append("layers fit again %.1f s after the restart" % took)
    parts.append(reload_config(signature()))
    return "; ".join(parts)


def act():
    """The remedy for layers that stayed behind: restart only the shell.

    Hyprland follows its parent on its own, so only the shell (and therefore
    its layer surfaces) needs to be told about the new size. `hyprctl reload`
    was measured not to move the layers (and it re-applies the start-time mode,
    which is worse after a resize); this was measured to move them.
    """
    exe = os.path.join(OMARCHY, "bin", "omarchy-restart-shell")
    if not os.path.exists(exe):
        return "omarchy-restart-shell missing"
    env = dict(os.environ)
    env.setdefault("OMARCHY_PATH", OMARCHY)
    try:
        r = subprocess.run([exe], capture_output=True, text=True, timeout=60, env=env)
        return f"omarchy-restart-shell rc={r.returncode}"
    except (OSError, subprocess.TimeoutExpired) as e:
        return f"omarchy-restart-shell failed: {e}"


ACT_TIMES = []


def may_act():
    """At most 6 shell restarts per rolling minute, at least 2 s apart.

    omarchy-restart-shell spawns a fresh omarchy-launch-shell, so there is no
    relaunch counter to preserve; the limit only stops a display that keeps
    flapping (a resize every second) from turning into a restart loop.
    """
    now = time.monotonic()
    ACT_TIMES[:] = [t for t in ACT_TIMES if now - t < 60]
    if len(ACT_TIMES) >= 6:
        return False
    if ACT_TIMES and now - ACT_TIMES[-1] < 2.0:
        return False
    ACT_TIMES.append(now)
    return True


def settle(timeout=8.0, mode=None):
    """Wait for the restarted shell to draw its layers again.

    Returns the seconds it took, or None if they are still missing: judging a
    half-built shell would fire another restart at it. The mobile UI's bottom
    layer counts as one of them, so a restart that brings the bar and the
    wallpaper back while the dock stays gone is not mistaken for a fix.
    """
    if mode is None:
        mode = ui_mode()
    t0 = time.monotonic()
    while time.monotonic() - t0 < timeout:
        st = evaluate()
        # "unknown" (needs the client list) never blocks: this wait polls every
        # 0.25 s and must not fork a client query per tick.
        if (not st.get("missing") and st.get("layers_ok")
                and bottom_state(st, mode)[0] != "missing"):
            return time.monotonic() - t0
        time.sleep(0.25)
    return None


def shell_processes():
    """How many Quickshell shell processes run, or None when that cannot be told.

    `omarchy-launch-shell` runs `quickshell -n -p $OMARCHY_PATH/shell` in the background, so a
    restart that leaves none at all has lost the shell; a restart that leaves one is a shell that
    may still be drawing.
    """
    exe = shutil.which("pgrep")
    if not exe:
        return None
    try:
        r = subprocess.run([exe, "-c", "-f", "quickshell .*-p "],
                           capture_output=True, text=True, timeout=5)
    except (OSError, subprocess.TimeoutExpired):
        return None
    if r.returncode == 1:
        return 0
    if r.returncode != 0:
        return None
    try:
        return int((r.stdout or "").strip())
    except ValueError:
        return None


def shell_after_failure():
    """`(verdict, facts)` when a restart did not bring the layers back.

    `failed` means the restart lost the shell (no shell layers at all, or no Quickshell process):
    repeating it would repeat the crash, so the caller stops instead of using the retry budget.
    `unfit` means the layers are there but do not fit yet, which is what the retry is for.
    `unknown` is a reading that cannot decide either way; it is retried like `unfit`, the old
    behaviour, and logged as such.
    """
    st = evaluate()
    if st.get("missing"):
        return "unknown", "no reading: " + st["missing"]
    procs = shell_processes()
    bottom, why = bottom_state(st, ui_mode())
    facts = "layers background=%s bar=%s bottom=%s quickshell=%s" % (
        surface(st.get("bg")), surface(st.get("bar")),
        "ok" if bottom in ("ok", "skip", "unknown") else why,
        "unknown" if procs is None else procs)
    if (st.get("bg") is None and st.get("bar") is None) or procs == 0:
        return "failed", facts
    return "unfit", facts


def write_failure(facts):
    """Record a failed restart on disk (best effort, never fatal)."""
    try:
        os.makedirs(os.path.dirname(FAIL_PATH), exist_ok=True)
        with open(FAIL_PATH, "w") as fh:
            fh.write("%s shell restart failed, not retried: %s\n"
                     % (time.strftime("%Y-%m-%d %H:%M:%S"), facts))
    except OSError:
        pass


def restart_shell():
    """The stock restart: `omarchy-restart-shell` (kill the instances, then dispatch a launch).

    The recovery used to be a bare `omarchy-launch-shell` and never revived a lost shell: 4
    attempts, 0 recoveries, every one `rc=0` with no Quickshell process afterwards (r11 phases 11
    and 12). The restart revived it 3 of 3 in 0.1 s, and the piece it adds is the kill half — the
    stale instance is cleared before Hyprland dispatches the launch. So the recovery is one more
    of the same call, bounded to one: a copy of the retry loop is what the guard exists to stop.
    """
    exe = os.path.join(OMARCHY, "bin", "omarchy-restart-shell")
    if not os.path.exists(exe):
        return "omarchy-restart-shell missing"
    env = dict(os.environ)
    env.setdefault("OMARCHY_PATH", OMARCHY)
    try:
        r = subprocess.run([exe], capture_output=True, text=True, timeout=60, env=env)
        return "omarchy-restart-shell rc=%d" % r.returncode
    except (OSError, subprocess.TimeoutExpired) as e:
        return "omarchy-restart-shell failed: %s" % e


# Monitor sizes whose one recovery restart has been used: never a third restart for one size.
RECOVERED = []


def recover(st):
    """The ONE recovery restart a lost shell authorises. Returns `(ok, one line)`.

    Called only after `shell_after_failure()` said `failed` and the marker was written. Restart
    budget for one size: the attempt that failed plus this one recovery, never a third. A second
    episode on the same size (a recovery already used) goes straight to exhausted.
    """
    key = tuple(st.get("mon") or ())
    if key in RECOVERED:
        write_failure("recovery already used for %dx%d" % (key[0], key[1]) if len(key) > 1 else "recovery already used")
        log("recovery: a recovery restart was already used for %dx%d: no further actions"
            % (key[0] if len(key) > 1 else 0, key[1] if len(key) > 1 else 0))
        return False, "recovery already used for this size, no further actions"
    RECOVERED[:] = [key]
    time.sleep(2)
    log("recovery: one recovery restart after the failed one (%s)" % restart_shell())
    t0 = time.monotonic()
    while time.monotonic() - t0 < RECOVER_WAIT:
        time.sleep(0.5)
        now = evaluate()
        if (not now.get("missing") and now.get("layers_ok")
                and bottom_state(now, ui_mode())[0] != "missing"):
            took = time.monotonic() - t0
            log("recovery: recovered after one recovery restart %.1f s" % took)
            return True, "recovered after one recovery restart %.1f s" % took
    now = evaluate()
    procs = shell_processes()
    bottom, why = bottom_state(now, ui_mode())
    facts = "layers background=%s bar=%s bottom=%s quickshell=%s" % (
        surface(now.get("bg")), surface(now.get("bar")),
        "ok" if bottom in ("ok", "skip", "unknown") else why,
        "unknown" if procs is None else procs)
    write_failure(facts)
    log("recovery: the recovery restart did not bring the layers back (%s): %dx%d is left alone, "
        "no further actions" % (facts, key[0] if len(key) > 1 else 0, key[1] if len(key) > 1 else 0))
    return False, "recovery restart did not bring the layers back (%s), no further actions" % facts


def mark_exhausted(st):
    """No more actions for this monitor size until it changes."""
    EXHAUSTED[:] = [tuple(st.get("mon") or ())]


def main():
    last_ui = ui_mode()
    log("start pid=%d runtime=%s act=%s ui=%s heartbeat=%.1fs legacy=%s hot_poll=%.0fms xevents=%s" %
        (os.getpid(), RUNTIME, "on" if ACT else "off", last_ui, HEARTBEAT,
         "on" if LEGACY else "off", HOT_POLL * 1000, "on" if XEVENTS else "off"))
    ready = False
    last_missing = None
    last_inventory = None
    exhausted_logged = False
    last_key = None
    size_since = time.monotonic()
    last_fault = None
    fault_since = time.monotonic()
    attempts = 0
    fits = 0
    scale_fits = 0
    relayouts = 0
    last_relayout = 0.0
    relayout_pending = False
    last_want = wanted_scale()
    limited = False
    last_root = None
    last_sig = None
    last_query = 0.0
    hot_until = 0.0
    fast_until = 0.0
    hypr_data = None
    while True:
        now = time.monotonic()
        root = xroot()
        if root != last_root:
            # A rotation, a fold, a dock or the soft keyboard: ask Hyprland at
            # once, tick at HOT_POLL while the size settles, and keep querying
            # Hyprland every tick for HOT_S. The first reading is not a change;
            # the pre-ready path already queries every tick.
            if last_root is not None and root is not None:
                hot_until = now + HOT_S
                fast_until = now + FAST_S
            if root is not None:
                last_root = root
        sig = signature()
        if sig != last_sig:
            if last_sig is not None:
                hot_until = now + HOT_S
            last_sig = sig
        # Ask Hyprland while the session is not ready yet, for HOT_S after any
        # change that can move the monitor or the layers, on the steady
        # heartbeat, or until a first answer arrived. Other ticks read only the
        # X root, which forks nothing.
        if (LEGACY or not ready or hypr_data is None or now < hot_until
                or now - last_query >= HEARTBEAT):
            hypr_data = (hypr("monitors", sig) if sig else None,
                         hypr("layers", sig) if sig else None)
            last_query = now
        # The host writes the mode file (and the user may pin one); the switch
        # itself stays in here, where omdroid-ui.sh, the plugin index and the
        # shell live (contract section 8). Checked before the readiness gate so a
        # mode change that arrives while Hyprland is still starting is applied
        # rather than dropped.
        want = wanted_scale()
        if want != last_want:
            log("ui-scale %s -> %s" % (last_want, want))
            last_want = want
            scale_fits = 0
        mode = ui_mode()
        if mode != last_ui:
            log("ui mode %s -> %s, switching in place" % (last_ui, mode))
            log("ui switch: " + switch_ui(mode))
            last_ui = mode
            hot_until = time.monotonic() + HOT_S
            hypr_data = None
        st = evaluate(root, hypr_data)
        if st.get("missing"):
            # Missing observations cannot establish a continuous layer fault.
            last_fault = None
            if st["missing"] != last_missing:
                log("waiting: " + st["missing"])
                last_missing = st["missing"]
            wait_for_tick(poll_interval(time.monotonic(), fast_until, hot_until, st))
            continue
        last_missing = None
        # The mobile UI's bottom layer, judged once per pass so the readiness gate,
        # the remedy and the settle wait all look at the same thing. The client
        # list is read only when neither surface is mapped and the reason decides
        # whether this is a fault (a fullscreen window hides both on purpose).
        bottom, bottom_why = bottom_state(st, mode)
        if bottom == "unknown":
            bottom, bottom_why = bottom_state(st, mode, hypr("clients", sig))
        problem = None
        if not st["layers_ok"]:
            problem = ("layers do not fit %dx%d (background=%s bar=%s, need background at least %dx%d "
                       "bar width %d)" % (st["mon"][0], st["mon"][1], surface(st["bg"]),
                                          surface(st["bar"]), st["logical"][0],
                                          st["logical"][1], st["logical"][0]))
        elif bottom == "missing":
            problem = "the bottom layer is gone (%s)" % bottom_why
        if PENDING_RESTART and ACT and may_act():
            queued = PENDING_RESTART[0]
            PENDING_RESTART[:] = []
            log("ui switch to %s: queued shell restart: %s" % (queued, act()))
            took = settle()
            if took is None:
                verdict, facts = shell_after_failure()
                if verdict == "failed":
                    write_failure(facts)
                    ok, line = recover(st)
                    if not ok:
                        mark_exhausted(st)
                    log("ui switch to %s: shell restart FAILED (%s), not retried; %s"
                        % (queued, facts, line))
                else:
                    log("ui switch to %s: layers still do not fit 8 s after the restart (%s)"
                        % (queued, facts))
            else:
                log("ui switch to %s: layers fit again %.1f s after the restart" % (queued, took))
            hot_until = time.monotonic() + HOT_S
            hypr_data = None
            continue
        key = st["mon"]
        if key != last_key:
            last_key = key
            size_since = time.monotonic()
            attempts = 0
            fits = 0
            scale_fits = 0
            relayouts = 0
            last_relayout = 0.0
            relayout_pending = False
            # A new size is a new attempt, but an exhaustion recorded FOR this size stands: the
            # ui-switch failure and the size change land in the same pass, and clearing it here
            # let a second restart run for the size the guard had just left alone (phase 11,
            # undock 1). Only a different size clears it.
            if EXHAUSTED and EXHAUSTED[0] != key:
                EXHAUSTED[:] = []
                exhausted_logged = False
            if RECOVERED and RECOVERED[0] != key:
                RECOVERED[:] = []
            log("monitor %dx%d scale %g, logical %dx%d, X root %dx%d, "
                "layers background=%s bar=%s" %
                (key[0], key[1], st["scale"], st["logical"][0], st["logical"][1],
                 st["root"][0], st["root"][1], surface(st["bg"]), surface(st["bar"])))
        stable = time.monotonic() - size_since
        # A mapped app swaps the mobile dock for its home strip. The monitor
        # can have been stable for hours when one sample catches that swap.
        # Grace belongs to the observed fault, not just the monitor size.
        fault = (key, st["scale"], sig, mode, problem) if problem else None
        if fault != last_fault:
            last_fault = fault
            fault_since = time.monotonic()
        fault_age = time.monotonic() - fault_since
        if ready and fault is not None:
            # Confirm against fresh layer samples instead of repeatedly aging
            # one cached heartbeat response into a restart decision.
            hot_until = max(hot_until, time.monotonic() + 1.0)
        # What is actually mapped, whenever that set changes and before the
        # marker: the missing-bar line alone cannot distinguish "the shell drew
        # no bar" from "the shell drew a bar under another namespace", and the
        # host only sees the timeout either way.
        if not ready:
            inventory = layer_inventory(st)
            if inventory != last_inventory:
                last_inventory = inventory
                log("layers present: " + inventory)
        # The bottom layer is part of "fully drawn" in the mobile UI: a desktop
        # without its dock is not a desktop the host should hand the screen to.
        mark_ok = st["mon_is_root"] and st["layers_ok"] and problem is None
        if not ready:
            if mark_ok:
                write_marker(st)
                ready = True
                log("ready %dx%d scale %g written" %
                    (st["mon"][0], st["mon"][1], st["scale"]))
            elif not st["mon_is_root"]:
                log("not ready: monitor %dx%d != X root %dx%d (even-rounded)" %
                    (st["mon"][0], st["mon"][1], st["target"][0], st["target"][1]))
            elif problem:
                log("not ready: " + problem)
        elif not st["mon_is_root"]:
            # A config reload put the start-time mode back (see fit_monitor).
            if stable >= STABLE_S and fits < RETRY_CAP:
                fits += 1
                log("monitor %dx%d != X root %dx%d (even-rounded): %s, attempt %d/%d" %
                    (key[0], key[1], st["target"][0], st["target"][1],
                     fit_monitor(st, scale=want), fits, RETRY_CAP))
                size_since = time.monotonic()
                hot_until = size_since + HOT_S
                fast_until = max(fast_until, size_since + FAST_S)
                hypr_data = None
        elif not scale_matches(st, want):
            # F6: the host wants another scale (a dock or undock moved the desktop to a
            # display with another density, or a config reload put the start-time scale
            # back). The same runtime rule as the size fit; the layers then no longer fit
            # the new logical size and the remedy below restarts only the shell.
            if stable >= STABLE_S and scale_fits < RETRY_CAP:
                scale_fits += 1
                log("monitor scale %g != ui-scale %g: %s, attempt %d/%d" %
                    (st["scale"], want, fit_monitor(st, scale=want), scale_fits, RETRY_CAP))
                size_since = time.monotonic()
                hot_until = size_since + HOT_S
                fast_until = max(fast_until, size_since + FAST_S)
                hypr_data = None
        elif RELAYOUT and not st["layers_exact"] and relayouts < RELAYOUT_CAP:
            if relayouts == 0 or time.monotonic() - last_relayout >= RELAYOUT_RETRY_S:
                relayouts += 1
                last_relayout = time.monotonic()
                relayout_pending = True
                log("layers stale for %dx%d (background=%s bar=%s, logical %dx%d): %s, attempt %d/%d" %
                    (key[0], key[1], surface(st["bg"]), surface(st["bar"]),
                     st["logical"][0], st["logical"][1], relayout_layers(st, sig),
                     relayouts, RELAYOUT_CAP))
                hot_until = max(hot_until, last_relayout + 2.0)
                fast_until = max(fast_until, last_relayout + 0.5)
                hypr_data = None
        elif problem is not None and EXHAUSTED and EXHAUSTED[0] == key:
            # A restart lost the shell for this size and the one recovery launch did not bring it
            # back. Nothing more is done here: another restart is the retry the guard forbids.
            if not exhausted_logged:
                log("the desktop is incomplete at %dx%d: this size is left alone after a lost shell "
                    "(no further actions; a new size or the user is the way back)" % key)
                exhausted_logged = True
        elif problem is not None:
            if stable >= LAYERS_GRACE and fault_age >= LAYERS_GRACE:
                if attempts < RETRY_CAP:
                    if ACT and not may_act():
                        # A rate-limited pass is not an attempt: wait for the
                        # limit instead of giving up with stale layers on screen.
                        if not limited:
                            log("%s, restart rate limit reached "
                                "(6 per 60 s, 2 s apart): waiting" % problem)
                            limited = True
                    else:
                        limited = False
                        attempts += 1
                        log("%s: attempt %d/%d" % (problem, attempts, RETRY_CAP))
                        if ACT:
                            log("act: " + act())
                            took = settle()
                            if took is None:
                                verdict, facts = shell_after_failure()
                                if verdict == "failed":
                                    # The restart lost the shell. The failing call is NEVER retried
                                    # (S1: a second stock restart leaves a black screen); exactly one
                                    # fresh launch follows, and if that does not bring the layers
                                    # back the size is exhausted.
                                    write_failure(facts)
                                    log("act: shell restart FAILED (%s): not retrying" % facts)
                                    ok, line = recover(st)
                                    log("act: %s" % line)
                                    if ok:
                                        attempts = 0
                                    else:
                                        attempts = RETRY_CAP + 2
                                        mark_exhausted(st)
                                        exhausted_logged = True
                                else:
                                    log("act: layers still do not fit 8 s after the restart (%s)"
                                        % facts)
                            else:
                                log("act: layers fit again %.1f s after the restart" % took)
                                attempts = 0
                            hot_until = time.monotonic() + HOT_S
                            hypr_data = None
                    size_since = time.monotonic()
                elif attempts == RETRY_CAP:
                    attempts += 1
                    log("giving up on %dx%d after %d attempts (%s)" %
                        (key[0], key[1], RETRY_CAP, problem))
        elif attempts:
            log("the desktop at %dx%d is whole again after %d attempt(s)" %
                (key[0], key[1], attempts))
            attempts = 0
        elif relayout_pending and st["layers_exact"]:
            log("layers fit %dx%d after relayout (background=%s bar=%s)" %
                (key[0], key[1], surface(st["bg"]), surface(st["bar"])))
            relayout_pending = False
        wait_for_tick(poll_interval(time.monotonic(), fast_until, hot_until, st))


if __name__ == "__main__":
    main()
