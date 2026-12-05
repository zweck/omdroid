#!/bin/bash
# install.sh [apk]  -- put a build on the tablet and prove it is the one that is installed.
#
# HyperOS refuses `adb install` (INSTALL_FAILED_USER_RESTRICTED), so the APK is pushed to
# /sdcard/Download and installed with Android's own package installer, driven by taps. The tap
# targets are found by text in a uiautomator dump, not by fixed coordinates.
# App data (the extracted guest) survives: this is an update, not a reinstall.
#
# Prints, at the end:
#   INSTALLED sha256=<..> lastUpdateTime=<..>   and  INSTALL: PASS | FAIL <reason>
# PASS means: the installed base.apk has the same sha256 as the local APK.
# Takes 2-4 minutes (1.7 GB push). Call it with a 600 s timeout.
set -u
export PATH="$HOME/Android/Sdk/platform-tools:$PATH"
T=${TABLET_SERIAL:?set TABLET_SERIAL to the adb serial of the test device}
HERE=$(cd "$(dirname "$0")" && pwd)
APK=${1:-$HERE/../../../app/build/outputs/apk/omdroid/debug/app-omdroid-debug.apk}
PKG=com.phoshdroid.app
REMOTE=/sdcard/Download/omdroid-debug.apk
[ -f "$APK" ] || { echo "INSTALL: FAIL no apk at $APK"; exit 1; }
LOCAL_SHA=$(sha256sum "$APK" | cut -d' ' -f1)
echo "apk $(stat -c %s "$APK") bytes sha256=$LOCAL_SHA"

sh_() { adb -s "$T" shell "$@" 2>/dev/null | tr -d '\r'; }
# The grants the app needs after an install, and the proof they landed (r4-input K4, r12
# rotation lock, shared storage default): POST_NOTIFICATIONS for the session notification,
# WRITE_SECURE_SETTINGS for the accessibility service write the launcher does at bootstrap
# (launch: key-capture ...), the WRITE_SETTINGS app-op for the rotation tile's auto-rotate
# switch, and the MANAGE_EXTERNAL_STORAGE app-op for full Android storage sharing at ~/Phone.
# WRITE_SETTINGS and MANAGE_EXTERNAL_STORAGE are not runtime permissions - `pm grant` cannot give
# them - so both are granted via `appops set`, and Settings' Special access page is the manual
# fallback without adb (or if an OEM policy refuses the app-op).
grants() {
    sh_ pm grant "$PKG" android.permission.POST_NOTIFICATIONS
    sh_ pm grant "$PKG" android.permission.WRITE_SECURE_SETTINGS
    sh_ appops set "$PKG" WRITE_SETTINGS allow
    local write_secure_settings write_settings declared
    write_secure_settings=$(sh_ dumpsys package "$PKG" | grep -c 'WRITE_SECURE_SETTINGS: granted=true')
    write_settings=$(sh_ appops get "$PKG" WRITE_SETTINGS | head -1)
    declared=$(sh_ dumpsys package "$PKG" | grep -c 'android.permission.WRITE_SETTINGS')

    local manage_storage_rc=0 manage_storage_err manage_storage_uid_rc=0 manage_storage_uid_err manage_storage manage_storage_granted=0 manage_storage_status
    # Bypass sh_ on purpose: sh_ discards stderr (2>/dev/null), whereas we capture stderr here
    # so a device/OEM refusal reason can be printed instead of silently swallowed.
    manage_storage_err=$(adb -s "$T" shell appops set "$PKG" MANAGE_EXTERNAL_STORAGE allow 2>&1) || manage_storage_rc=$?
    manage_storage_err=$(printf '%s\n' "$manage_storage_err" | tr -d '\r' | awk 'NF { print; exit }')
    manage_storage=$(sh_ appops get "$PKG" MANAGE_EXTERNAL_STORAGE | awk 'NF { s = (s ? s "; " : "") $0 } END { print s }')
    case "$manage_storage" in
        *"Uid mode: MANAGE_EXTERNAL_STORAGE: ignore"*|*"Uid mode: MANAGE_EXTERNAL_STORAGE: deny"*)
            # A prior manual deny in Settings sets uid mode, which overrides package mode;
            # retry with --uid (also bypassing sh_ to capture stderr) and re-read before falling back.
            manage_storage_uid_err=$(adb -s "$T" shell appops set --uid "$PKG" MANAGE_EXTERNAL_STORAGE allow 2>&1) || manage_storage_uid_rc=$?
            manage_storage_uid_err=$(printf '%s\n' "$manage_storage_uid_err" | tr -d '\r' | awk 'NF { print; exit }')
            if [ "$manage_storage_uid_rc" -ne 0 ] || [ -n "$manage_storage_uid_err" ]; then
                manage_storage_rc=$manage_storage_uid_rc
                manage_storage_err=$manage_storage_uid_err
            fi
            manage_storage=$(sh_ appops get "$PKG" MANAGE_EXTERNAL_STORAGE | awk 'NF { s = (s ? s "; " : "") $0 } END { print s }')
            ;;
    esac
    case "$manage_storage" in
        *"Uid mode: MANAGE_EXTERNAL_STORAGE: ignore"*|*"Uid mode: MANAGE_EXTERNAL_STORAGE: deny"*|*"Uid mode: MANAGE_EXTERNAL_STORAGE: errored"*)
            manage_storage_granted=0
            ;;
        *"MANAGE_EXTERNAL_STORAGE: allow"|*"MANAGE_EXTERNAL_STORAGE: allow;"*|*"MANAGE_EXTERNAL_STORAGE: allow "*)
            manage_storage_granted=1
            ;;
    esac
    if [ "$manage_storage_granted" = 1 ]; then
        manage_storage_status="$manage_storage"
    elif [ "$manage_storage_rc" -ne 0 ] || [ -n "$manage_storage_err" ]; then
        manage_storage_status="refused (rc=$manage_storage_rc${manage_storage_err:+: $manage_storage_err}; op=${manage_storage:-unavailable})"
    else
        manage_storage_status="${manage_storage:-unavailable}"
    fi

    echo "GRANTS write_secure_settings granted=$write_secure_settings declared_write_settings=$declared write_settings=${write_settings:-unavailable} manage_external_storage granted=$manage_storage_granted manage_external_storage_op=$manage_storage_status"
    case "$write_settings" in
        *allow*) ;;
        *)
            echo "GRANTS: the WRITE_SETTINGS app-op was not granted; the rotation tile cannot lock rotation."
            echo "        Grant it by hand: Settings > Apps > Omdroid > Special access > Modify system settings > Allow."
            ;;
    esac
    case "$manage_storage_granted" in
        1) ;;
        *)
            echo "GRANTS: the MANAGE_EXTERNAL_STORAGE app-op was not granted ($manage_storage_status); ~/Phone will only open the app's own dirs (Android/data and obb will not open)."
            echo "        Grant it by hand: Settings > Apps > Omdroid > Special access > All files access > Allow (or Omdroid Settings > Storage)."
            ;;
    esac
}
installed_sha() {
    local p
    p=$(sh_ pm path $PKG | head -1 | sed 's/^package://')
    [ -n "$p" ] && sh_ sha256sum "$p" | cut -d' ' -f1
}
# tap_text <regex>: tap the centre of the first node whose text matches. Returns 1 if absent.
tap_text() {
    sh_ uiautomator dump /sdcard/ui.xml >/dev/null
    adb -s "$T" exec-out cat /sdcard/ui.xml 2>/dev/null | python3 "$HERE/uitap.py" "$1" > /tmp/omdroid-tap.txt
    local xy
    xy=$(cat /tmp/omdroid-tap.txt)
    [ -n "$xy" ] || return 1
    # shellcheck disable=SC2086
    sh_ input tap $xy
    echo "tapped '$1' at $xy"
}

if [ "$(installed_sha)" = "$LOCAL_SHA" ]; then
    echo "INSTALLED sha256=$LOCAL_SHA (already installed)"
    grants   # re-applying the grants is how a revoked app-op is restored
    echo "INSTALL: PASS"
    exit 0
fi

# Fast path first: the package manager installs straight from /data/local/tmp, with no taps and no
# DocumentsUI (about 90 s against 4 minutes). It only needs "Install via USB" allowed for the shell,
# and it must not read the APK from /sdcard: system_server has no SELinux access to fuse
# ("Unable to open file", seen 2026-11-24). If it refuses, fall through to the on-device installer.
sh_ appops set com.android.shell REQUEST_INSTALL_PACKAGES allow
echo "== pm install from /data/local/tmp"
adb -s "$T" push "$APK" /data/local/tmp/omdroid-install.apk 2>&1 | tail -1
if sh_ pm install -r -t /data/local/tmp/omdroid-install.apk 2>&1 | grep -qx Success; then
    if [ "$(installed_sha)" = "$LOCAL_SHA" ]; then
        grants
        sh_ rm -f /data/local/tmp/omdroid-install.apk
        echo "INSTALLED sha256=$LOCAL_SHA $(sh_ dumpsys package $PKG | grep -m1 lastUpdateTime | sed 's/^ *//')"
        echo "INSTALL: PASS"
        exit 0
    fi
    echo "pm install said Success but base.apk is $(installed_sha) — falling back"
fi
sh_ rm -f /data/local/tmp/omdroid-install.apk
echo "== falling back to the on-device installer"

sh_ input keyevent KEYCODE_WAKEUP
sh_ wm dismiss-keyguard
sh_ am force-stop $PKG
echo "== push"
adb -s "$T" push "$APK" "$REMOTE" 2>&1 | tail -1
sh_ appops set com.google.android.documentsui REQUEST_INSTALL_PACKAGES allow
sh_ appops set com.android.shell REQUEST_INSTALL_PACKAGES allow
echo "== open the installer"
# Opening the APK document directly is refused for the shell, and a file:// VIEW intent lands on
# other handlers. So: open the Downloads folder in DocumentsUI, filter it to our file with the
# search box (the folder is long and sorted by name), tap the row, then the installer's button.
sh_ am start -a android.intent.action.VIEW \
    -d "content://com.android.externalstorage.documents/document/primary%3ADownload" >/dev/null
sleep 3
tap_text '^Search$' || echo "no Search button (top: $(sh_ dumpsys activity activities | grep -m1 topResumedActivity))"
sleep 1
sh_ input text omdroid-debug
ok=0
for i in $(seq 1 40); do
    if [ "$(installed_sha)" = "$LOCAL_SHA" ]; then ok=1; break; fi
    # In order of appearance: the filtered file row, the installer's question, nothing (copying).
    if ! tap_text '^omdroid-debug\.apk$'; then
        if ! tap_text '^(Update|Install|Continue|Reinstall|Install anyway|Continue installing)$'; then
            # The filter is applied only after Enter, and the first Enter can be swallowed.
            case "$(sh_ dumpsys activity activities | grep -m1 topResumedActivity)" in
                *documentsui*) sh_ input keyevent KEYCODE_ENTER ;;
            esac
        fi
    fi
    sleep 3
done
tap_text '^Done$' || true
sh_ input keyevent KEYCODE_HOME
if [ "$ok" = 1 ]; then
    grants
    sh_ rm -f "$REMOTE"   # 1.7 GB of the user's storage; the next install pushes again
    echo "INSTALLED sha256=$LOCAL_SHA $(sh_ dumpsys package $PKG | grep -m1 lastUpdateTime | sed 's/^ *//')"
    echo "INSTALL: PASS"
else
    echo "installed sha256=$(installed_sha) wanted=$LOCAL_SHA"
    echo "top: $(sh_ dumpsys activity activities | grep -m1 topResumedActivity)"
    echo "INSTALL: FAIL the installer did not finish in 120 s (take a screenshot and look at what it shows)"
    exit 1
fi
