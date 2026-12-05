#!/bin/bash
# guest-dns-check.sh  -- the guest resolver end to end, in the live session.
#
# Pushes docs/omarchy/tools/guest_dns_check.py into the guest and runs it: the
# resolver configuration, a real name lookup, every enabled mirror host, a pacman
# database sync and the duplicate-name check. Read-only apart from `pacman -Syy`.
#
#   TABLET_SERIAL=<serial> docs/omarchy/tools/guest-dns-check.sh
#
# Prints the guest PASS/FAIL lines and returns the guest exit status.
export PATH="$HOME/Android/Sdk/platform-tools:$PATH"
D=${ADB_SERIAL:-${TABLET_SERIAL:?set TABLET_SERIAL to the adb serial of the test device}}
HERE=$(cd "$(dirname "$0")" && pwd)
adb -s "$D" push "$HERE/guest_dns_check.py" /data/local/tmp/guest_dns_check.py >/dev/null
adb -s "$D" shell run-as com.phoshdroid.app cp /data/local/tmp/guest_dns_check.py files/usr/tmp/guest_dns_check.py
"$HERE/gx.sh" 'python3 /tmp/guest_dns_check.py'
