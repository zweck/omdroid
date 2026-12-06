#!/usr/bin/env python3
"""Host test: fast refit timing and X11 event wakeup without a compositor.

Drives the real `evaluate()`, `poll_interval()`, `wait_for_tick()` and `main()`
from `omarchy-watch.py` (and `wait_next()` from `fit-x11.py`) with fabricated
monitor/layer data and a simulated clock. No device, no compositor, no root.

Checks:
  1. evaluate() + poll_interval(): steady state schedules 250 ms; a root change
     with no change to the monitor schedules <= 50 ms; drops back to 250 ms once
     settled (and after HOT_S even if stuck).
  2. main() root-change refit: steady state sleeps 250 ms with <= 0.5 IPC/s;
     on a keyboard root shrink with monitor unchanged, the next evaluation is
     scheduled within 50 ms (not 250 ms), fit_monitor runs, no shell restart
     occurs, and steady cadence returns after the size holds.
  3. main() rapid toggle inside STABLE_S: while waiting for STABLE_S (1.5 s)
     with monitor unchanged, evaluations stay <= 50 ms and fit_monitor still
     respects STABLE_S.
  4. Safety invariants: LAYERS_GRACE (5.0 s), ready marker gating, and bounded
     cooldown (RETRY_CAP = 3, return to 250 ms after HOT_S) are preserved.
  5. Real select() wakeup in omarchy-watch.py (wait_for_tick) and fit-x11.py
     (wait_next): idle blocks for the full timeout; an event wakes immediately.

usage: watch-fast-refit-test.py [--watch PATH] [--fit PATH]
exit: 0 all checks pass, 1 any check failed
"""
import argparse
import importlib.util
import os
import shutil
import sys
import tempfile
import threading
import time
import types

# Importing guest overlay scripts must not leave __pycache__ inside the overlay.
sys.dont_write_bytecode = True

HERE = os.path.dirname(os.path.realpath(__file__))
DEFAULT_WATCH = os.path.normpath(os.path.join(
    HERE, "..", "..", "..", "rootfs", "overlay", "etc", "phoshdroid", "omarchy-watch.py"))
DEFAULT_FIT = os.path.normpath(os.path.join(
    HERE, "..", "..", "..", "rootfs", "overlay", "etc", "phoshdroid", "fit-x11.py"))


def load_module(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    if spec is None or spec.loader is None:
        raise SystemExit(f"cannot load {path}")
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def monitor(w, h, scale=2.0):
    return [{
        "name": "WL-1",
        "width": w,
        "height": h,
        "scale": scale,
        "refreshRate": 120.0,
        "disabled": False,
        "activeWorkspace": {"name": "1"},
    }]


def layers(bg_w, bg_h, bar_w, dock=True):
    lvl0 = [{"namespace": "omarchy-background", "w": bg_w, "h": bg_h}]
    lvl2 = [{"namespace": "omarchy-bar", "w": bar_w, "h": 44}]
    if dock:
        lvl2.append({"namespace": "omamobile-dock", "w": bar_w, "h": 72})
    return {"WL-1": {"levels": {"0": lvl0, "2": lvl2}}}


class Stop(Exception):
    pass


class Clock:
    """Simulated monotonic/wall clock that records every (t, delay) sleep."""

    def __init__(self, start, end, on_tick=None):
        self.t = start
        self.end = end
        self.on_tick = on_tick
        self.sleeps = []

    def monotonic(self):
        return self.t

    def time(self):
        return self.t

    def localtime(self, secs=None):
        return time.gmtime(self.t if secs is None else secs)

    def strftime(self, fmt, tm=None):
        return time.strftime(fmt, self.localtime() if tm is None else tm)

    def sleep(self, seconds):
        self.sleeps.append((self.t, seconds))
        self.t = round(self.t + seconds, 6)
        if self.on_tick is not None:
            self.on_tick(self.t)
        if self.t >= self.end:
            raise Stop()


def run_sim(watch_path, duration, state_fn, fit_hook=None, act_hook=None,
            start=1000.0):
    """Run a fresh watch module's main() under simulated time and fake IPC."""
    tmp = tempfile.mkdtemp(prefix="watch-fast-refit.")
    try:
        os.makedirs(os.path.join(tmp, "hypr", "s1"), exist_ok=True)
        w = load_module("omarchy_watch_sim", watch_path)
        w.RUNTIME = tmp
        w.MARKER = os.path.join(tmp, "omarchy-ready")
        w.LOG_PATH = os.path.join(tmp, "watch.log")
        w.FAIL_PATH = os.path.join(tmp, "shell-restart-failed")
        w.UI_FILE = os.path.join(tmp, "ui")
        w.UI_PIN = os.path.join(tmp, "ui-pin")
        w.UI_SCALE = os.path.join(tmp, "ui-scale")
        w.EXHAUSTED[:] = []
        w.RECOVERED[:] = []
        w.ACT_TIMES[:] = []
        w.PENDING_RESTART[:] = []

        logs = []
        real_log = w.log

        def capture_log(line):
            logs.append(str(line))
            return real_log(line)

        w.log = capture_log  # type: ignore[attr-defined]

        queries = []
        fits = []
        acts = []
        marker_at = []

        def on_tick(t):
            if not marker_at and os.path.exists(w.MARKER):
                marker_at.append(t)

        clock = Clock(start, start + duration, on_tick=on_tick)
        w.time = clock
        w.xroot = lambda: state_fn(clock.t)["root"]

        def fake_hypr(what, sig, timeout=2.0):
            queries.append((clock.t, what))
            s = state_fn(clock.t)
            if what == "monitors":
                return s["monitors"]
            if what == "layers":
                return s["layers"]
            if what == "clients":
                return s.get("clients", [])
            return None

        def fake_fit(st, timeout=10, scale=None):
            fits.append((clock.t, st["mon"], st["target"]))
            if fit_hook is not None:
                fit_hook(clock.t, st)
            return f"monitor fit {st['target'][0]}x{st['target'][1]} rc=0"

        def fake_act():
            acts.append(clock.t)
            if act_hook is not None:
                act_hook(clock.t)
            return "omarchy-restart-shell rc=0"

        w.hypr = fake_hypr
        w.fit_monitor = fake_fit
        w.act = fake_act
        w.settle = lambda timeout=8.0, mode=None: 0.1
        try:
            w.main()
        except Stop:
            pass
        return {
            "w": w,
            "sleeps": clock.sleeps,
            "queries": queries,
            "fits": fits,
            "acts": acts,
            "logs": logs,
            "marker": os.path.exists(w.MARKER),
            "marker_at": marker_at[0] if marker_at else None,
        }
    finally:
        shutil.rmtree(tmp, ignore_errors=True)


def check_evaluate_and_policy(watch_path):
    """Check 1: real evaluate() + poll_interval() decision."""
    w = load_module("omarchy_watch_unit", watch_path)
    if not hasattr(w, "poll_interval"):
        print("FAIL  1. evaluate()+poll_interval(): poll_interval not present (fixed POLL=%.0fms)"
              % (w.POLL * 1000))
        return False
    tmp = tempfile.mkdtemp(prefix="watch-fast-unit.")
    try:
        os.makedirs(os.path.join(tmp, "hypr", "s1"), exist_ok=True)
        w.RUNTIME = tmp
        st_steady = w.evaluate((3200, 2136), (monitor(3200, 2136), layers(1600, 1068, 1600)))
        st_changed = w.evaluate((3200, 1246), (monitor(3200, 2136), layers(1600, 1068, 1600)))
        st_fitted = w.evaluate((3200, 1246), (monitor(3200, 1246), layers(1600, 1068, 1600)))
    finally:
        shutil.rmtree(tmp, ignore_errors=True)

    d_steady = w.poll_interval(100.0, 0.0, 0.0, st_steady)
    d_root_change = w.poll_interval(100.0, 100.0 + w.FAST_S, 100.0 + w.HOT_S, st_changed)
    d_still_unfit = w.poll_interval(100.0 + w.FAST_S + 0.5, 100.0 + w.FAST_S, 100.0 + w.HOT_S, st_changed)
    d_settled = w.poll_interval(100.0 + w.FAST_S + 0.5, 100.0 + w.FAST_S, 100.0 + w.HOT_S, st_fitted)
    d_expired = w.poll_interval(100.0 + w.HOT_S + 0.5, 100.0 + w.FAST_S, 100.0 + w.HOT_S, st_changed)

    ok = (
        st_steady["mon_is_root"] is True
        and st_changed["mon_is_root"] is False
        and st_fitted["mon_is_root"] is True
        and st_fitted["bg_ok"] is True
        and d_steady == w.POLL == 0.25
        and d_root_change <= 0.05
        and d_still_unfit <= 0.05
        and d_settled == w.POLL == 0.25
        and d_expired == w.POLL == 0.25
    )
    print(f"{'PASS' if ok else 'FAIL'}  1. evaluate()+poll_interval(): "
          f"steady={d_steady*1000:.0f}ms root_change={d_root_change*1000:.0f}ms "
          f"unfit_hot={d_still_unfit*1000:.0f}ms settled={d_settled*1000:.0f}ms "
          f"expired={d_expired*1000:.0f}ms")
    return ok


def check_root_change_schedule(watch_path):
    """Check 2: main() schedules <= 50 ms on root change with monitor unchanged."""
    start = 1000.0
    change_at = start + 10.0
    mon_update_at = [None]

    def state_fn(t):
        root = (3200, 1246) if t >= change_at else (3200, 2136)
        mon_sz = (3200, 1246) if (mon_update_at[0] is not None and t >= mon_update_at[0]) else (3200, 2136)
        return {
            "root": root,
            "monitors": monitor(*mon_sz),
            "layers": layers(1600, 1068, 1600),
        }

    def fit_hook(t, st):
        # Monitor catches up 80 ms after fit_monitor is called.
        mon_update_at[0] = t + 0.08

    sim = run_sim(watch_path, 35.0, state_fn, fit_hook=fit_hook, start=start)
    fast_s = getattr(sim["w"], "FAST_S", 2.0)
    pre_sleeps = [d for t, d in sim["sleeps"] if start + 1.0 <= t < change_at]
    post_sleeps = [(t, d) for t, d in sim["sleeps"] if t >= change_at]
    settled_sleeps = [d for t, d in sim["sleeps"] if t >= change_at + fast_s + 0.5]
    pre_queries = [t for t, q in sim["queries"] if q == "monitors" and start + 0.5 <= t < change_at]
    late_queries = [t for t, q in sim["queries"] if q == "monitors" and t >= change_at + sim["w"].HOT_S + 1.0]

    first_delay = post_sleeps[0][1] if post_sleeps else None
    second_delay = post_sleeps[1][1] if len(post_sleeps) > 1 else None
    pre_rate = len(pre_queries) / 9.5
    late_rate = len(late_queries) / 14.0

    ok = (
        sim["marker"]
        and sim["marker_at"] is not None and sim["marker_at"] - start <= 0.3
        and all(d == 0.25 for d in pre_sleeps)
        and first_delay is not None and first_delay <= 0.05
        and second_delay is not None and second_delay <= 0.05
        and len(sim["fits"]) == 1
        and len(sim["acts"]) == 0
        and settled_sleeps and all(d == 0.25 for d in settled_sleeps)
        and pre_rate <= 0.55
        and late_rate <= 0.55
    )
    print(f"{'PASS' if ok else 'FAIL'}  2. main() keyboard root shrink (mon unchanged): "
          f"first_next={first_delay*1000:.0f}ms second_next={second_delay*1000:.0f}ms "
          f"fits={len(sim['fits'])} acts={len(sim['acts'])} "
          f"settled={settled_sleeps[0]*1000:.0f}ms idle_ipc={late_rate:.2f}/s")
    return ok


def check_rapid_toggle_stable_s(watch_path):
    """Check 3: rapid root change inside STABLE_S stays <= 50 ms and keeps STABLE_S."""
    start = 1000.0
    shrink_at = start + 10.0
    grow_at = start + 10.50
    mon_sz = [(3200, 2136)]
    mon_changed_at = [None]

    def state_fn(t):
        if t < shrink_at:
            root = (3200, 2136)
        elif t < grow_at:
            root = (3200, 1246)
        else:
            root = (3200, 2136)
        return {
            "root": root,
            "monitors": monitor(*mon_sz[0]),
            "layers": layers(1600, 1068, 1600),
        }

    def fit_hook(t, st):
        mon_sz[0] = st["target"]
        if mon_changed_at[0] is None:
            mon_changed_at[0] = t

    sim = run_sim(watch_path, 20.0, state_fn, fit_hook=fit_hook, start=start)
    # After grow_at (t=1010.50), mon is (3200, 1246) which became active at ~1010.05
    # (first tick after fit at 1010.00). STABLE_S=1.5 means the 2nd fit must wait
    # until ~1011.55, while every evaluation during that wait is <= 50 ms.
    wait_sleeps = [d for t, d in sim["sleeps"] if grow_at <= t < grow_at + 1.0]
    second_fit_t = sim["fits"][1][0] if len(sim["fits"]) >= 2 else None
    ok = (
        len(sim["fits"]) == 2
        and len(sim["acts"]) == 0
        and wait_sleeps and all(d <= 0.05 for d in wait_sleeps)
        and second_fit_t is not None
        and (second_fit_t - (shrink_at + 0.05)) >= 1.5 - 1e-6
        and (second_fit_t - (shrink_at + 0.05)) <= 1.56
    )
    span = (second_fit_t - (shrink_at + 0.05)) if second_fit_t is not None else -1.0
    print(f"{'PASS' if ok else 'FAIL'}  3. rapid toggle inside STABLE_S: "
          f"wait_ticks={len(wait_sleeps)} max_sleep={max(wait_sleeps)*1000:.0f}ms "
          f"second_fit_after={span:.2f}s (want 1.50..1.55s) acts={len(sim['acts'])}")
    return ok


def check_safety_invariants(watch_path):
    """Check 4: LAYERS_GRACE, ready marker gating, and stuck-mismatch cooldown."""
    start = 1000.0
    # 4a: background lags 3.0 s (< LAYERS_GRACE 5.0 s) after keyboard dismissal -> 0 restarts.
    grow_at = start + 5.0

    def state_lag_ok(t):
        if t < grow_at:
            return {"root": (3200, 1246), "monitors": monitor(3200, 1246),
                    "layers": layers(1600, 623, 1600)}
        bg_h = 623 if t < grow_at + 3.0 else 1068
        return {"root": (3200, 2136), "monitors": monitor(3200, 2136),
                "layers": layers(1600, bg_h, 1600)}

    sim_lag = run_sim(watch_path, 15.0, state_lag_ok, start=start)
    ok_4a = len(sim_lag["acts"]) == 0

    # 4b: genuinely stale background past LAYERS_GRACE (5.0 s) -> acts only >= 5.0 s.
    def state_stale(t):
        if t < grow_at:
            return {"root": (3200, 1246), "monitors": monitor(3200, 1246),
                    "layers": layers(1600, 623, 1600)}
        return {"root": (3200, 2136), "monitors": monitor(3200, 2136),
                "layers": layers(800, 500, 1600)}

    sim_stale = run_sim(watch_path, 14.0, state_stale, start=start)
    first_act_delay = (sim_stale["acts"][0] - grow_at) if sim_stale["acts"] else -1.0
    ok_4b = len(sim_stale["acts"]) >= 1 and 5.0 <= first_act_delay <= 5.5

    # 4c: ready marker NOT written while layers are stale, written once layers fit.
    ready_fix_at = start + 1.5

    def state_boot(t):
        bg_h = 500 if t < ready_fix_at else 1068
        return {"root": (3200, 2136), "monitors": monitor(3200, 2136),
                "layers": layers(1600, bg_h, 1600)}

    sim_boot = run_sim(watch_path, 4.0, state_boot, start=start)
    ok_4c = (
        sim_boot["marker"]
        and sim_boot["marker_at"] is not None
        and sim_boot["marker_at"] >= ready_fix_at
    )

    # 4d: stuck monitor never updates -> caps at RETRY_CAP=3 and cools down to 250 ms.
    change_at = start + 5.0

    def state_stuck(t):
        root = (3200, 1246) if t >= change_at else (3200, 2136)
        return {"root": root, "monitors": monitor(3200, 2136),
                "layers": layers(1600, 1068, 1600)}

    sim_stuck = run_sim(watch_path, 25.0, state_stuck, start=start)
    tail_sleeps = [d for t, d in sim_stuck["sleeps"] if t >= start + 22.0]
    ok_4d = (
        len(sim_stuck["fits"]) == 3
        and tail_sleeps and all(d == 0.25 for d in tail_sleeps)
    )

    ok = ok_4a and ok_4b and ok_4c and ok_4d
    print(f"{'PASS' if ok else 'FAIL'}  4. safety invariants: "
          f"lag3s_acts={len(sim_lag['acts'])} stale_act_at=+{first_act_delay:.2f}s "
          f"marker_gated={ok_4c} stuck_fits={len(sim_stuck['fits'])} "
          f"cooldown={tail_sleeps[0]*1000:.0f}ms")
    return ok


def _make_fake_x11(rfd):
    """Fake X11 XPending/XNextEvent backed by a non-blocking pipe read end."""
    os.set_blocking(rfd, False)
    buf = bytearray()

    def refill():
        try:
            chunk = os.read(rfd, 256)
            if chunk:
                buf.extend(chunk)
        except BlockingIOError:
            pass

    def xpending(dpy):
        refill()
        return len(buf)

    def xnextevent(dpy, ev_ptr):
        refill()
        if buf:
            buf.pop(0)
        return 0

    return types.SimpleNamespace(XPending=xpending, XNextEvent=xnextevent)


def check_x11_select_wakeup(watch_path, fit_path):
    """Check 5: real select() wakeup on pipe fd for both omarchy-watch and fit-x11."""
    # 5a: omarchy-watch.wait_for_tick
    w = load_module("omarchy_watch_ev", watch_path)
    if not hasattr(w, "wait_for_tick"):
        print("FAIL  5. X11 select() wakeup: omarchy-watch has no wait_for_tick")
        return False
    f = load_module("fit_x11_ev", fit_path)
    if not hasattr(f, "wait_next"):
        print("FAIL  5. X11 select() wakeup: fit-x11 has no wait_next")
        return False
    rfd, wfd = os.pipe()
    try:
        w.x11 = _make_fake_x11(rfd)
        w._DPY = 1
        w._XFD = rfd
        w._X_EVENTS = True
        w.XEVENTS = True

        t0 = time.monotonic()
        woke_idle = w.wait_for_tick(0.12)
        idle_ms = (time.monotonic() - t0) * 1000.0

        def send_later():
            time.sleep(0.02)
            os.write(wfd, b"E")

        th = threading.Thread(target=send_later, daemon=True)
        t1 = time.monotonic()
        th.start()
        woke_ev = w.wait_for_tick(0.25)
        ev_ms = (time.monotonic() - t1) * 1000.0
        th.join(1.0)
    finally:
        os.close(rfd)
        os.close(wfd)

    # 5b: fit-x11.wait_next
    rfd2, wfd2 = os.pipe()
    try:
        f.x11 = _make_fake_x11(rfd2)
        f.XEVENTS = True

        t2 = time.monotonic()
        fit_idle = f.wait_next(1, rfd2, 0.12)
        fit_idle_ms = (time.monotonic() - t2) * 1000.0

        def send_later2():
            time.sleep(0.02)
            os.write(wfd2, b"E")

        th2 = threading.Thread(target=send_later2, daemon=True)
        t3 = time.monotonic()
        th2.start()
        fit_ev = f.wait_next(1, rfd2, 0.25)
        fit_ev_ms = (time.monotonic() - t3) * 1000.0
        th2.join(1.0)
    finally:
        os.close(rfd2)
        os.close(wfd2)

    ok = (
        woke_idle is False and 100.0 <= idle_ms <= 220.0
        and woke_ev is True and ev_ms < 100.0
        and fit_idle is False and 100.0 <= fit_idle_ms <= 220.0
        and fit_ev is True and fit_ev_ms < 100.0
    )
    print(f"{'PASS' if ok else 'FAIL'}  5. X11 select() wakeup: "
          f"watch idle={idle_ms:.0f}ms ev={ev_ms:.0f}ms (woke={woke_ev}); "
          f"fit-x11 idle={fit_idle_ms:.0f}ms ev={fit_ev_ms:.0f}ms (woke={fit_ev})")
    return ok


def main():
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--watch", default=DEFAULT_WATCH)
    ap.add_argument("--fit", default=DEFAULT_FIT)
    args = ap.parse_args()

    results = [
        check_evaluate_and_policy(args.watch),
        check_root_change_schedule(args.watch),
        check_rapid_toggle_stable_s(args.watch),
        check_safety_invariants(args.watch),
        check_x11_select_wakeup(args.watch, args.fit),
    ]
    passed = sum(1 for r in results if r)
    total = len(results)
    verdict = "PASS" if passed == total else "FAIL"
    print(f"VERDICT: {verdict} ({passed}/{total} checks)")
    return 0 if passed == total else 1


if __name__ == "__main__":
    sys.exit(main())
