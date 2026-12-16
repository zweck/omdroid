#!/bin/bash
# The guest-side harnesses, runnable on any Linux box with python3 and bash: no device, no Android,
# no GPU. CI runs this as the "guest script harnesses" job, so a change to the overlay scripts is
# caught before an APK is ever built.
# Lua enables the XWayland config-reload check; CI installs it, and bare hosts
# without Lua still run the remaining migration/preservation checks.
#
# A harness belongs here when it exercises real shipped logic (the watcher, the fit rule, the
# session environment, the bookmark hook) against fakes — not when it needs a device or a live
# compositor. Those live in the device rounds under docs/omarchy/ and are run by hand over adb.
#
# Each harness prints its own VERDICT line; this script reports per-test status and fails if any
# fails, so a CI log names the culprit instead of just "exit 1".
#
# usage: run-guest-tests.sh [--list]
set -u
here="$(cd "$(dirname "$0")" && pwd)"

# name:command. Ordered cheapest-first so a quick failure surfaces before the slow ones.
tests=(
  "ime-transport:python3 $here/test_ime_transport.py"
  "mobile-qs:python3 $here/test_mobile_quicksettings.py"
  "bwrap-overlay:python3 $here/test_bwrap_overlay.py"
  "uwsm-launch:python3 $here/test_uwsm_launch.py"
  "curated-install:python3 $here/test_curated_install.py"
  "session-env:bash $here/session-env-test.sh"
  "low-spec-guest:python3 $here/test_low_spec_guest.py"
  "xwayland-display:python3 $here/test_xwayland_display.py"
  "backgrounds:bash $here/backgrounds-test.sh"
  "net-prep:bash $here/net-prep-test.sh"
  "ai-mode:bash $here/ai-mode-test.sh"
  "prefix-state:python3 $here/prefix-state-test.py"
  "setup-cache:python3 -m unittest $here/test_setup_cache.py"
  "complete-hook:bash $here/complete-hook-test.sh"
  "share-hook:python3 $here/share-hook-test.py"
  "watch-bgfit:python3 $here/watch-bgfit-test.py"
  "watch-fast-refit:python3 $here/watch-fast-refit-test.py"
  "watch-relayout:python3 $here/watch-relayout-test.py"
  "watch-ipc:python3 $here/watch-ipc-test.py"
)

if [ "${1:-}" = "--list" ]; then
    for t in "${tests[@]}"; do printf '%s\n' "${t%%:*}"; done
    exit 0
fi

timeout_s="${GUEST_TEST_TIMEOUT:-180}"
failed=0
total=0
declare -a results=()

for t in "${tests[@]}"; do
    name="${t%%:*}"
    cmd="${t#*:}"
    total=$((total + 1))
    out="/tmp/guest-test-$name.log"
    if timeout "$timeout_s" bash -c "$cmd" >"$out" 2>&1; then
        verdict="$(grep -E 'VERDICT|all passed' "$out" | tail -1)"
        results+=("PASS  $name  ${verdict}")
        printf 'PASS  %-16s %s\n' "$name" "$verdict"
    else
        rc=$?
        results+=("FAIL  $name  (exit $rc)")
        printf 'FAIL  %-16s exit %s — last lines:\n' "$name" "$rc"
        tail -12 "$out" | sed 's/^/        /'
        failed=$((failed + 1))
    fi
done

echo
echo "guest harnesses: $((total - failed))/$total passed"
[ "$failed" -eq 0 ] || { echo "VERDICT: FAIL"; exit 1; }
echo "VERDICT: PASS"
