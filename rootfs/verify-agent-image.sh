#!/bin/bash
# Asserts that a guest image is the standalone-agent variant.
#
# usage: rootfs/verify-agent-image.sh <image>
#
# The agent image (rootfs/package-omarchy-rootfs.sh --variant agent) carries the
# headless TensorFold runtime, the fake-root broker the host starts next to it
# (with the sudo client and its /usr/local/bin link) and no desktop payload.
# This script is the check for both halves, so a wrong image fails where it is
# built:
#   - the packager calls it before it reports success;
#   - :app:assembleTensorfoldDebug calls it before it packages assets
#     (app/build.gradle.kts, verifyTensorfoldGuestImage).
# A missing required path or a surviving desktop path is exit 1 with FAIL lines
# naming the members; nothing here runs the image, so it is host-only and safe
# on any machine.
#
# The image is read with the same codec sniff as AssetExtractor: zstd for the
# current packager, gzip for an OMDROID_IMAGE_CODEC=gzip build.
set -u

image="${1:-}"
if [ -z "$image" ]; then
    echo "FAIL: usage: $0 <guest-image>" >&2
    exit 2
fi
if [ ! -f "$image" ]; then
    echo "FAIL: no guest image at $image" >&2
    echo "      build it with ./rootfs/package-omarchy-rootfs.sh --variant agent" >&2
    exit 1
fi

magic="$(head -c 4 "$image" | od -An -tx1 | tr -d ' \n')"
case "$magic" in
    28b52ffd) tar_codec=(--zstd) ;;
    1f8b*)    tar_codec=(-z) ;;
    *)
        echo "FAIL: $image is neither zstd nor gzip (magic '$magic')" >&2
        exit 1
        ;;
esac

work="$(mktemp -d "${TMPDIR:-/tmp}/verify-agent-image.XXXXXX")"
trap 'rm -rf "$work"' EXIT
members="$work/members.txt"
tar "${tar_codec[@]}" -tf "$image" > "$work/raw-members.txt"
sed 's#^\(\./\)\{0,1\}#./#' "$work/raw-members.txt" > "$members"
total="$(wc -l < "$members")"

fail=0
pass() { printf 'PASS %s\n' "$1"; }
bad()  { printf 'FAIL %s\n' "$1"; fail=1; }

# What the headless session starts and what proot binds over /proc:
# omdroid-ai.sh -> python3 proxy -> vulkan_tf -> Vulkan loader -> freedreno ICD.
# The host also starts the fake-root broker next to that session (a second
# proot running python3 omdroid-rootd.py), and a root command reaches it through
# /usr/local/bin/sudo -> /etc/phoshdroid/sudo, which imports omdroid_root.py.
required=(
    ./usr/bin/bash
    ./usr/bin/python3
    # pip is bootstrapped offline at session start from this bundled wheel, and git is the one
    # tool the agent is expected to have for real work; both are cheap assertions that the
    # strip list has not quietly taken them away again.
    ./usr/lib/python3.14/ensurepip/_bundled/pip-26.2.2-py3-none-any.whl
    ./usr/bin/git
    ./usr/bin/tee
    ./usr/lib/python3.14/http/server.py
    ./etc/phoshdroid/ai/omdroid-ai.sh
    ./etc/phoshdroid/ai/qwen-demo-server.py
    ./etc/phoshdroid/ai/models.json
    ./etc/phoshdroid/ai/bin/vulkan_tf
    ./etc/phoshdroid/ai/bin/llama-server
    ./etc/phoshdroid/ai/bin/licenses/LICENSE-llama.cpp
    ./etc/phoshdroid/ai/bin/licenses/LICENSE-smolmaxxing
    ./etc/phoshdroid/fake-proc/stat
    ./etc/phoshdroid/fake-proc/meminfo
    ./etc/phoshdroid/fake-proc/loadavg
    ./etc/phoshdroid/fake-proc/uptime
    ./etc/phoshdroid/fake-proc/cpuinfo
    ./etc/phoshdroid/omdroid-rootd.py
    ./etc/phoshdroid/omdroid_root.py
    ./etc/phoshdroid/sudo
    ./usr/local/bin/sudo
    ./opt/omarchy-android/mesa/freedreno_icd.json
    ./opt/omarchy-android/mesa/root/usr/lib/libvulkan_freedreno.so
)
missing=0
for member in "${required[@]}"; do
    if grep -Fxq -- "$member" "$members"; then
        continue
    fi
    missing=$((missing + 1))
    bad "required member missing: $member"
done
[ "$missing" -eq 0 ] && pass "all ${#required[@]} required members present (python3, bash, ai tree, fake-proc, fake root, freedreno ICD)"

# The descriptor must name the relocated driver, not the distro's /usr/lib.
icd_manifest="$(grep -E '^(\./)?opt/omarchy-android/mesa/freedreno_icd\.json$' "$work/raw-members.txt")"
if [ -n "$icd_manifest" ]; then
    tar "${tar_codec[@]}" -xOf "$image" "$icd_manifest" > "$work/icd.json"
    if python3 -c 'import json, sys; assert json.load(open(sys.argv[1]))["ICD"]["library_path"] == "/opt/omarchy-android/mesa/root/usr/lib/libvulkan_freedreno.so"' "$work/icd.json"; then
        pass "freedreno descriptor names the bundled driver"
    else
        bad "freedreno descriptor does not name the bundled driver"
    fi
fi

# Fake root: the sudo on PATH must be a link to the client, made the same way
# as in the desktop image, and the client must be executable because it runs
# through that link (the broker is started as python3 omdroid-rootd.py and the
# transport is imported, so their modes do not matter).
mapfile -t shim_members < <(grep -E '^(\./)?(usr/local/bin/sudo|etc/phoshdroid/sudo)$' "$work/raw-members.txt")
shim_listing=""
if [ "${#shim_members[@]}" -gt 0 ]; then
    shim_listing="$(tar "${tar_codec[@]}" -tvf "$image" "${shim_members[@]}" 2>/dev/null || true)"
fi
link_line="$(printf '%s\n' "$shim_listing" | grep -E ' (\./)?usr/local/bin/sudo -> ' || true)"
shim_line="$(printf '%s\n' "$shim_listing" | grep -E ' (\./)?etc/phoshdroid/sudo$' || true)"
if [ "${link_line:0:1}" = "l" ] && [ "${link_line##* -> }" = "/etc/phoshdroid/sudo" ]; then
    pass "/usr/local/bin/sudo is a symlink to /etc/phoshdroid/sudo"
else
    bad "/usr/local/bin/sudo is not a symlink to /etc/phoshdroid/sudo: ${link_line:-absent}"
fi
case "$shim_line" in
    -rwx*) pass "/etc/phoshdroid/sudo is executable (${shim_line%% *})" ;;
    *) bad "/etc/phoshdroid/sudo is missing or not executable: ${shim_line:-absent}" ;;
esac

# The Vulkan loader: symlink and versioned library. The engine dlopen()s it
# (its only DT_NEEDED is libc), so a loader that is only a dangling symlink
# fails on the phone rather than here.
if grep -Fxq -- "./usr/lib/libvulkan.so.1" "$members" &&
    grep -Eq '^\./usr/lib/libvulkan\.so\.[0-9]+\.[0-9]+\.[0-9]+$' "$members"; then
    pass "Vulkan loader present (/usr/lib/libvulkan.so.1 and its versioned library)"
else
    bad "Vulkan loader missing under /usr/lib (engine dlopen() would fail)"
fi

# The freedreno ICD links 24 libraries (libdrm, libxcb-*, libwayland-client,
# libstdc++, libSPIRV-Tools, ...). A strip that takes one of them out turns into
# a dlopen error on the phone, so resolve every DT_NEEDED against the image.
icd="./opt/omarchy-android/mesa/root/usr/lib/libvulkan_freedreno.so"
if ! grep -Fxq -- "$icd" "$members"; then
    bad "freedreno ICD missing: $icd"
elif ! command -v readelf >/dev/null 2>&1; then
    echo "SKIP freedreno ICD dependency check (readelf not installed)"
else
    archive_icd="$(grep -E '^(\./)?opt/omarchy-android/mesa/root/usr/lib/libvulkan_freedreno\.so$' "$work/raw-members.txt")"
    tar "${tar_codec[@]}" -xf "$image" -C "$work" "$archive_icd"
    unresolved=0
    while IFS= read -r lib; do
        [ -n "$lib" ] || continue
        if grep -Fxq -- "./usr/lib/$lib" "$members" ||
            grep -Fxq -- "./opt/omarchy-android/mesa/root/usr/lib/$lib" "$members"; then
            continue
        fi
        unresolved=$((unresolved + 1))
        bad "freedreno ICD dependency missing from the image: $lib"
    done < <(readelf -d "$work/${icd#./}" | sed -n 's/.*Shared library: \[\(.*\)\]/\1/p')
    [ "$unresolved" -eq 0 ] && pass "every freedreno ICD dependency resolves inside the image"
fi

# No desktop payload. The token has to stand as its own path segment or a
# prefix of one (chromium-flags.conf), so a codec or config that merely
# contains the letters does not count; the ALSA UCM profile named CAGE-PRO is
# stripped by the packager for exactly this check.
for token in cage hyprland quickshell chromium noto-cjk vapoursynth; do
    # License notices are retained with the signed runtime's metadata, even
    # when their component is removed from this image. They are not programs.
    hits="$(grep -Ev '^\./usr/share/licenses/' "$members" | grep -Ei -- "(^|/)${token}([^a-z0-9]|$)" || true)"
    if [ -z "$hits" ]; then
        pass "no $token path"
    else
        bad "$token path found:"
        printf '     %s\n' $hits | head -5
    fi
done

# The payload groups the token check cannot see (fonts, systemd, GIR, the
# desktop toolkit and the Omarchy shell data).
for dir in ./usr/share/fonts/ ./usr/lib/systemd/ ./usr/share/gir-1.0/ ./usr/share/omarchy/ ./usr/lib/qt6/; do
    if grep -Fq -- "$dir" "$members"; then
        bad "desktop payload present: $dir"
    else
        pass "no $dir"
    fi
done

echo "Image: $image"
echo "Members: $total, compressed $(du -h "$image" | awk '{print $1}'), $([ "$fail" -eq 0 ] && echo 'VERDICT: PASS' || echo 'VERDICT: FAIL')"
exit "$fail"
