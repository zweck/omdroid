#!/bin/bash
# Repack the guest image with the overlay, then build and unit-test the APK.
# Touches nothing on the tablet. Log: /tmp/omarchy-build-chain.log
# usage: build-chain.sh [--no-repack]
set -euo pipefail
[ "$#" -le 1 ] || { echo "usage: build-chain.sh [--no-repack]" >&2; exit 2; }
case "${1:-}" in
  ""|--no-repack) ;;
  *) echo "usage: build-chain.sh [--no-repack]" >&2; exit 2 ;;
esac
cd "$(dirname "$0")/../../.." || exit 1
LOG=/tmp/omarchy-build-chain.log
exec 3>&1
trap 'build_status=$?; tail -40 "$LOG" >&3; exit "$build_status"' EXIT
A=app/src/main/assets/rootfs.bin
O=rootfs/overlay/etc/phoshdroid
APK=app/build/outputs/apk/omdroid/debug/app-omdroid-debug.apk
{
  echo "== $(date +%T) pinned host runtime"
  python3 rootfs/fetch-pinned-host.py || exit 1
  if [ "${1:-}" != "--no-repack" ]; then
    echo "== $(date +%T) repack"
    rc=0
    ./rootfs/package-omarchy-rootfs.sh > /tmp/omarchy-repack.log 2>&1 || rc=$?
    echo "repack rc=$rc"
    tail -4 /tmp/omarchy-repack.log
    [ "$rc" = 0 ] || exit "$rc"
  fi
  echo "== $(date +%T) verify image members"
  # The image is zstd from R10 on (gzip through 0.0.17); pick the tar codec from
  # the stream's magic bytes, the same rule AssetExtractor uses.
  case "$(od -An -tx1 -N4 "$A" | tr -d ' \n')" in
    28b52ffd) TAROPT="--zstd" ;;
    *) TAROPT="-z" ;;
  esac
  echo "image codec: $( [ "$TAROPT" = "--zstd" ] && echo zstd || echo gzip )"
  tar "$TAROPT" -tf "$A" > /tmp/omarchy-members.txt 2>/dev/null
  echo "members=$(wc -l < /tmp/omarchy-members.txt)"
  graphics_members=$(grep -cE '^(\./)?(usr/bin/cage|usr/lib/libwlroots-0\.20\.so)$' /tmp/omarchy-members.txt || true)
  echo "cage+wlroots members (want 2): $graphics_members"
  [ "$graphics_members" = 2 ] || exit 1
  bad=0
  for f in start.sh session-child.sh fit-x11.py omarchy-watch.py omarchy-plugin-index.sh; do
    member=$(grep -E "^(\./)?etc/phoshdroid/$f$" /tmp/omarchy-members.txt)
    [ "$(printf '%s\n' "$member" | wc -l)" = 1 ] || exit 1
    i=$(tar "$TAROPT" -xOf "$A" "$member" 2>/dev/null | sha256sum | cut -c1-16)
    r=$(sha256sum "$O/$f" | cut -c1-16)
    m=$(tar "$TAROPT" -tvf "$A" "$member" 2>/dev/null | cut -c1-10)
    if [ "$i" = "$r" ]; then echo "image==repo $f $i $m"; else echo "IMAGE!=REPO $f image=$i repo=$r"; bad=1; fi
  done
  echo "overlay scripts in image: $([ $bad = 0 ] && echo MATCH || echo MISMATCH)"
  [ "$bad" = 0 ] || exit 1
  sha256sum "$A"
  echo "== $(date +%T) assembleOmdroidDebug"
  # An incremental package step appends to the old APK and doubles its size,
  # so the old output must be gone before assembling. Delete in place: moving
  # 3 GB into /tmp (a tmpfs with a quota) fails and leaves the old APK behind.
  rm -f "$APK"
  rc=0
  ./gradlew :app:assembleOmdroidDebug -Dorg.gradle.jvmargs="-Xmx10g -Dfile.encoding=UTF-8" --console=plain > /tmp/gradle-assemble.log 2>&1 || rc=$?
  echo "assemble rc=$rc"
  grep -m12 -E "^e: |BUILD (SUCCESSFUL|FAILED)" /tmp/gradle-assemble.log || true
  [ "$rc" = 0 ] || exit "$rc"
  ls -la --time-style=+%T "$APK"
  echo "apk bytes=$(stat -c %s "$APK") assets bytes=$(( $(stat -c %s "$A") + $(stat -c %s app/src/main/assets/bootstrap.bin) ))"
  python3 docs/omarchy/tools/verify-overlay-apk.py "$APK" || exit 1
  sha256sum "$APK"
  echo "== $(date +%T) unit tests"
  rc=0
  ./gradlew :app:test -Dorg.gradle.jvmargs="-Xmx6g -Dfile.encoding=UTF-8" --console=plain > /tmp/gradle-test.log 2>&1 || rc=$?
  echo "test rc=$rc"
  grep -m8 -E "BUILD (SUCCESSFUL|FAILED)|FAILED$" /tmp/gradle-test.log || true
  [ "$rc" = 0 ] || exit "$rc"
  python3 docs/omarchy/tools/unit-count.py
  echo "ALLDONE $(date +%Y-%m-%dT%T)"
} > "$LOG" 2>&1
