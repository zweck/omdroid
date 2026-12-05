#!/bin/bash
# Host driver: run the variant matrix sequentially, pulling results after each variant.
set -u
S=/home/phil/.hermes/cache/scratch/omdroid-ime
cd "$S" || exit 1
export TABLET_SERIAL=${TABLET_SERIAL:-192.168.0.123:5555}
ADB=/home/phil/Android/Sdk/platform-tools/adb
PKG=com.phoshdroid.tensorfold
R=files/usr/var/lib/proot-distro/installed-rootfs/omarchy/home/omarchy/bench
RUNLOG=$S/run.log
SYSLOG=$S/sys.log
LIST=${1:-$S/variants.txt}
log() { echo "$(date -u +%FT%T) $*" >> "$RUNLOG"; }
snap() {
  {
    $ADB -s "$TABLET_SERIAL" shell "dumpsys battery | grep -E '^  (level|status|AC powered|temperature)'; for z in /sys/class/thermal/thermal_zone*; do t=\$(cat \$z/type 2>/dev/null); v=\$(cat \$z/temp 2>/dev/null); case \$t in cpu-0-3-0|cpu-1-1-1|qmx-0-0|cpullc-0-0) printf '%s=%s ' \$t \$v;; esac; done" 2>/dev/null | tr '\n' ' '
    echo " | avail_kb=$($ADB -s "$TABLET_SERIAL" shell "grep MemAvailable /proc/meminfo" 2>/dev/null | awk '{print $2}')"
  } >> "$SYSLOG"
}
pull() { $ADB -s "$TABLET_SERIAL" exec-out run-as "$PKG" cat "$R/results.jsonl" > "$S/results.jsonl" 2>/dev/null; }
log "=== driver start list=$LIST"
snap
while read -r tag pool bias readers threads ctx lm kv np plan cool <&3; do
  [ -z "${tag:-}" ] && continue
  case "$tag" in \#*) continue;; esac
  spec="tag=$tag pool=$pool bias=$bias readers=$readers threads=$threads ctx=$ctx lm=$lm kv=$kv np=$np plan=$plan cool=$cool"
  log "START $spec"
  snap
  levels=$($ADB -s "$TABLET_SERIAL" shell "dumpsys battery | grep -E '^  (level|AC powered)'" 2>/dev/null | tr -d ' \r')
  lvl=$(printf '%s' "$levels" | awk -F: '/level/{print $2}')
  ac=$(printf '%s' "$levels" | awk -F: '/AC/{print $2}' | grep -ci true)
  if [ "${lvl:-100}" -lt 8 ] && [ "${ac:-0}" -eq 0 ]; then log "ABORT battery level=$lvl before $tag"; break; fi
  t0=$(date +%s)
  ./rc.sh "$PKG" "cd /home/omarchy/bench && bash bench_variant.sh $spec" > "$S/$tag.rc.log" 2>&1
  rc=$?
  t1=$(date +%s)
  pull
  n=$(grep -c "\"tag\":\"$tag\",\"event\":\"end\"" "$S/results.jsonl" 2>/dev/null)
  log "END $tag rc=$rc dur=$((t1-t0))s end_event=$n"
  if [ "${n:-0}" -eq 0 ] && [ $((t1-t0)) -lt 200 ]; then
    log "RETRY $tag after short failure"
    $ADB -s "$TABLET_SERIAL" connect ${TABLET_SERIAL} >/dev/null 2>&1; sleep 15
    ./rc.sh "$PKG" "cd /home/omarchy/bench && bash bench_variant.sh $spec" >> "$S/$tag.rc.log" 2>&1
    pull
    log "RETRY-END $tag end_event=$(grep -c "\"tag\":\"$tag\",\"event\":\"end\"" "$S/results.jsonl" 2>/dev/null)"
  fi
  snap
done 3< "$LIST"
pull
log "=== driver done"
