#!/bin/bash
# Builds the Omarchy guest rootfs asset for the APK.
#
# Source: the upstream Omarchy-Android release bundle (MIT), sha256-pinned in
# docs/omarchy/payload-findings.md. Its rootfs.tar.xz is repacked to zstd
# (OMDROID_IMAGE_CODEC=gzip switches back) with this project's overlay applied;
# AssetExtractor picks the decoder from the stream's magic bytes.
#
# Two variants, one pipeline:
#   --variant full   (default) the Omarchy desktop guest -> app/src/main/assets/rootfs.bin
#   --variant agent            the headless TensorFold guest -> app/src/main/assets/rootfs-agent.bin
#
# The agent variant is what the standalone Omdroid Agent flavour (`tensorfold`)
# ships: bash, coreutils, Python 3, the Vulkan loader plus the freedreno ICD,
# the /etc/phoshdroid/ai tree and the fake-root broker with its sudo client,
# with the desktop compositor, shell, browser,
# fonts and GUI toolkits left out. AGENT_EXCLUDE_PATHS below is the whole
# difference beyond the overlay. Both variants prepare the signed package
# cohort; the agent variant removes desktop programs before archiving. rootfs/verify-agent-image.sh proves an agent
# image carries the session's runtime and no desktop payload; the packager runs
# it on every agent build and :app:assembleTensorfoldDebug runs it before it
# packages assets, so a wrong image fails the build instead of the phone.
#
# Set OMDROID_GRAPHICS_PACKAGE, OMDROID_GRAPHICS_KEY and
# OMDROID_GRAPHICS_FINGERPRINT, then run:
# ./rootfs/package-omarchy-rootfs.sh [--bundle PATH] [--variant full|agent]
# Requires ~6 GB free (staging copy + compressed output).

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
PROJECT_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
ASSETS_DIR="$PROJECT_DIR/app/src/main/assets"
OVERLAY_DIR="$SCRIPT_DIR/overlay"
CACHE_DIR="${OMARCHY_PAYLOAD_DIR:-$HOME/omarchy-payload}"
BUNDLE="$CACHE_DIR/omarchy-android-aarch64-0.1.1.bundle.tar"
BUNDLE_SHA256="7e9f1cd67533bc0d3988b5cb3831aef52f1527dd90391d9d868ed9345021cdb2"

# Archive codec and level for the guest image. AssetExtractor picks the decoder
# from the stream's own magic bytes, so a gzip image keeps working (the
# bootstrap stays gzip either way). zstd -19 --long=26 measured 28% smaller than
# gzip -6 and 3x faster to decode here; the 64 MiB window captures 6.9% of the
# 7.4% the maximum window buys while needing ~70 MB to decode instead of ~140 MB
# (docs/omarchy/r10-image-size.md).
IMAGE_CODEC="${OMDROID_IMAGE_CODEC:-zstd}"
ZSTD_LEVEL="${OMDROID_ZSTD_LEVEL:-19}"
ZSTD_EXTRA="${OMDROID_ZSTD_EXTRA:---long=26}"

VARIANT="full"
while [ $# -gt 0 ]; do
    case "$1" in
        --bundle)
            [ $# -ge 2 ] || { echo "ERROR: --bundle needs a path" >&2; exit 2; }
            BUNDLE="$2"
            shift 2
            ;;
        --variant)
            [ $# -ge 2 ] || { echo "ERROR: --variant needs full or agent" >&2; exit 2; }
            VARIANT="$2"
            shift 2
            ;;
        *)
            echo "ERROR: unknown argument: $1" >&2
            echo "usage: $0 [--bundle PATH] [--variant full|agent]" >&2
            exit 2
            ;;
    esac
done
case "$VARIANT" in
    full) OUTPUT="$ASSETS_DIR/rootfs.bin" ;;
    agent) OUTPUT="$ASSETS_DIR/rootfs-agent.bin" ;;
    *)
        echo "ERROR: unknown variant '$VARIANT' (expected full or agent)" >&2
        exit 2
        ;;
esac

: "${OMDROID_GRAPHICS_PACKAGE:?Set the signed current graphics package path}"
: "${OMDROID_GRAPHICS_KEY:?Set its public signing-key path}"
: "${OMDROID_GRAPHICS_FINGERPRINT:?Set its reviewed public-key fingerprint}"

echo "=== Omarchy rootfs packager ($VARIANT) ==="

if [ ! -f "$BUNDLE" ]; then
    mkdir -p "$CACHE_DIR"
    echo "Downloading Omarchy release bundle (~1.2 GB)..."
    curl -L --fail --retry 3 \
        "https://github.com/BlackFireAlex/omarchy-android/releases/download/v0.1.1/omarchy-android-aarch64-0.1.1.bundle.tar" \
        -o "$BUNDLE"
fi

actual="$(sha256sum "$BUNDLE" | awk '{print $1}')"
if [ "$actual" != "$BUNDLE_SHA256" ]; then
    echo "ERROR: bundle checksum mismatch:" >&2
    echo "  expected $BUNDLE_SHA256" >&2
    echo "  actual   $actual" >&2
    exit 1
fi

WORK="$(mktemp -d "${TMPDIR:-/tmp}/omarchy-rootfs.XXXXXX")"
cleanup() {
    # The rootfs contains read-only directories and setuid binaries; make the
    # staging tree writable for the current user before deleting it.
    chmod -R u+rwX "$WORK" 2>/dev/null || true
    rm -rf "$WORK"
}
trap cleanup EXIT

echo "Extracting bundle rootfs.tar.xz..."
tar -xf "$BUNDLE" -C "$WORK" ./rootfs.tar.xz
mkdir -p "$WORK/stage"
xz -dc "$WORK/rootfs.tar.xz" | tar -xf - -C "$WORK/stage"
rm -f "$WORK/rootfs.tar.xz"

# The archive's top-level directory entry is mode 0555 and carries root-only
# paths and setuid binaries. As an unprivileged user, tar cannot write into a
# read-only root and skips some entries, so make the whole tree writable first.
chmod -R u+rwX "$WORK/stage"
chmod 755 "$WORK/stage"

# Headless TensorFold session tree (launched directly as
# /etc/phoshdroid/ai/omdroid-ai.sh; not a desktop start.sh hook tree). Both
# variants install it: the desktop image carries it as an extra entry point, and
# the agent image exists for it. docs/omarchy/tools/ai-mode-test.sh runs this
# function on its own, so keep it self-contained (it reads only OVERLAY_DIR and
# WORK) and keep the mode list here.
install_ai_overlay() {
    if [ -d "$OVERLAY_DIR/etc/phoshdroid/ai" ]; then
        cp -a "$OVERLAY_DIR/etc/phoshdroid/ai" "$WORK/stage/etc/phoshdroid/ai"
        chmod 755 "$WORK/stage/etc/phoshdroid/ai/omdroid-ai.sh" \
            "$WORK/stage/etc/phoshdroid/ai/qwen-demo-server.py"
        chmod 644 "$WORK/stage/etc/phoshdroid/ai/models.json"
        # Belt and braces: a host-side import of the proxy writes __pycache__ here.
        find "$WORK/stage/etc/phoshdroid" \( -name '__pycache__' -o -name '*.pyc' \) \
            -prune -exec rm -rf {} + 2>/dev/null || true
        if [ -f "$WORK/stage/etc/phoshdroid/ai/bin/vulkan_tf" ]; then
            chmod 755 "$WORK/stage/etc/phoshdroid/ai/bin/vulkan_tf"
        fi
        # llama.cpp backend (docs/omarchy/llamacpp-backend.md): llama-server and the
        # licence texts MIT requires beside it.
        if [ -f "$WORK/stage/etc/phoshdroid/ai/bin/llama-server" ]; then
            chmod 755 "$WORK/stage/etc/phoshdroid/ai/bin/llama-server"
        fi
        if [ -d "$WORK/stage/etc/phoshdroid/ai/bin/licenses" ]; then
            chmod 755 "$WORK/stage/etc/phoshdroid/ai/bin/licenses"
            find "$WORK/stage/etc/phoshdroid/ai/bin/licenses" -type f -exec chmod 644 {} +
        fi
        if [ -f "$WORK/stage/etc/phoshdroid/ai/bin/README.md" ]; then
            chmod 644 "$WORK/stage/etc/phoshdroid/ai/bin/README.md"
        fi
        # The frontend ships only its committed build: sources, the lockfile and the
        # Node build config belong to the repository, not to the guest image.
        if [ -d "$WORK/stage/etc/phoshdroid/ai/web" ]; then
            rm -rf \
                "$WORK/stage/etc/phoshdroid/ai/web/node_modules" \
                "$WORK/stage/etc/phoshdroid/ai/web/src" \
                "$WORK/stage/etc/phoshdroid/ai/web/scripts" \
                "$WORK/stage/etc/phoshdroid/ai/web/verify" \
                "$WORK/stage/etc/phoshdroid/ai/web/package.json" \
                "$WORK/stage/etc/phoshdroid/ai/web/package-lock.json" \
                "$WORK/stage/etc/phoshdroid/ai/web/tsconfig.json" \
                "$WORK/stage/etc/phoshdroid/ai/web/vite.config.ts"
        fi
        echo "Installed /etc/phoshdroid/ai: $(cd "$WORK/stage/etc/phoshdroid/ai" && printf '%s\n' * | tr '\n' ' ' | sed 's/ $//')"
    fi
}

# Fake root, the same in both variants (docs/omarchy/launch-contract.md section 7):
# the broker the host's second proot runs (omdroid-rootd.py), the sudo client,
# the transport every broker client imports (omdroid_root.py; the full variant's
# fakeroot shim is the other client) and the image-time /usr/local/bin/sudo link.
# The host starts a broker for the desktop session and for the headless agent
# session alike, and each session entry (start.sh, ai/omdroid-ai.sh) relinks
# sudo when it starts, so an updated install whose overlay sync only rewrote
# /etc/phoshdroid picks the client up too. Self-contained like
# install_ai_overlay (it reads only OVERLAY_DIR and WORK), so a harness can run
# it against a scratch stage.
install_root_broker() {
    local file
    for file in omdroid-rootd.py omdroid_root.py sudo; do
        cp -a "$OVERLAY_DIR/etc/phoshdroid/$file" "$WORK/stage/etc/phoshdroid/$file"
        chmod 755 "$WORK/stage/etc/phoshdroid/$file"
    done
    mkdir -p "$WORK/stage/usr/local/bin"
    ln -sfn "/etc/phoshdroid/sudo" "$WORK/stage/usr/local/bin/sudo"
    echo "Installed fake root: /etc/phoshdroid/omdroid-rootd.py omdroid_root.py sudo, /usr/local/bin/sudo -> /etc/phoshdroid/sudo"
}

install_bwrap_shim() {
    # glycin, which gdk-pixbuf uses to decode SVG icons, runs its loader under
    # bwrap. bwrap cannot create user namespaces under proot: it exits 1 with
    # "Can't read /proc/sys/kernel/overflowuid", the icon never loads, and GTK
    # aborts the whole process on its first fatal icon assertion - Brave died
    # opening the save-image dialog this way. Nothing in this sandbox can use
    # bwrap's isolation, so install the shim that discards the flags and execs
    # the payload, and keep the real binary beside it.
    install -Dm755 "$OVERLAY_DIR/etc/phoshdroid/bwrap-shim.sh" "$WORK/stage/etc/phoshdroid/bwrap-shim.sh"
    bash "$OVERLAY_DIR/etc/phoshdroid/complete/omdroid-bwrap.sh" "$WORK/stage"
}

# The signed graphics transaction has already created bin/ and lib/. Merge
# directory contents, otherwise cp nests bin/bin and leaves helpers missing.
# APK-synced copies of package-owned binaries must match the signed payload.
install_native_overlay() {
    local file tree
    for file in lib/libaquamarine.so.15 bin/omdroid-text-focus-cursor.so; do
        if ! cmp -s "$OVERLAY_DIR/etc/phoshdroid/$file" "$WORK/stage/etc/phoshdroid/$file"; then
            echo "ERROR: native overlay differs from signed graphics package: $file" >&2
            return 1
        fi
    done
    for tree in bin lib; do
        cp -a "$OVERLAY_DIR/etc/phoshdroid/$tree/." "$WORK/stage/etc/phoshdroid/$tree/"
    done
}

# Package migrations read the pinned desktop scripts even when constructing
# a headless image. Build them before the transaction; agent pruning below
# removes the entire desktop payload from the final archive.
python3 "$SCRIPT_DIR/package-desktop.py" --cache "$CACHE_DIR" --install-to "$WORK/stage"

# Apply the frozen official cohort and the Android graphics package through
# pacman. This replaces the former raw extraction of unregistered compositor
# libraries and makes the new image match the audited runtime.
python3 "$SCRIPT_DIR/upgrade-guest.py" \
    --root "$WORK/stage" \
    --cache "${OMDROID_PACKAGE_CACHE:-$CACHE_DIR/locked-guest-packages}" \
    --graphics-package "$OMDROID_GRAPHICS_PACKAGE" \
    --graphics-key "$OMDROID_GRAPHICS_KEY" \
    --graphics-fingerprint "$OMDROID_GRAPHICS_FINGERPRINT" \
    --manifest-out "$PROJECT_DIR/app/src/main/assets/guest-runtime.properties"
rm -f "$WORK/stage/etc/phoshdroid/guest-packages.txt"

# Existing installs need the same signed cohort as a complete package update;
# replacing desktop.bin alone cannot migrate their system libraries.
python3 "$SCRIPT_DIR/guest-update/bundle.py" \
    --cache "${OMDROID_PACKAGE_CACHE:-$CACHE_DIR/locked-guest-packages}" \
    --output "$WORK/guest-update" \
    --graphics-package "$OMDROID_GRAPHICS_PACKAGE" \
    --graphics-key "$OMDROID_GRAPHICS_KEY" \
    --graphics-fingerprint "$OMDROID_GRAPHICS_FINGERPRINT"
for update_asset in guest-update.bin guest-update.properties; do
    install -m 644 "$WORK/guest-update/$update_asset" "$PROJECT_DIR/app/src/main/assets/$update_asset.new"
    mv "$PROJECT_DIR/app/src/main/assets/$update_asset.new" "$PROJECT_DIR/app/src/main/assets/$update_asset"
done


echo "Applying overlay ($VARIANT variant) ..."
mkdir -p "$WORK/stage/etc/phoshdroid"
if [ "$VARIANT" = "agent" ]; then
    # The headless session is the only consumer of an agent overlay: proot binds
    # the fake /proc files, omdroid-ai.sh runs out of /etc/phoshdroid/ai, and the
    # host starts the fake-root broker next to it, so the broker, its sudo client
    # and the /usr/local/bin/sudo link come too (install_root_broker). Everything
    # else in etc/phoshdroid/ is desktop scaffolding (session scripts, build
    # shims, the UI installer, the Omamobile trees). The host's GuestOverlay sync
    # still writes the whole tree from the APK on every cold start, so a stripped
    # image never leaves those scripts missing at run time; the image simply does
    # not carry them twice.
    cp -a "$OVERLAY_DIR/etc/phoshdroid/fake-proc" "$WORK/stage/etc/phoshdroid/fake-proc"
    install_ai_overlay
    install_root_broker
else
    cp -a "$OVERLAY_DIR/etc/phoshdroid/start.sh" "$WORK/stage/etc/phoshdroid/start.sh"
    cp -a "$OVERLAY_DIR/etc/phoshdroid/session-child.sh" "$WORK/stage/etc/phoshdroid/session-child.sh"
    cp -a "$OVERLAY_DIR/etc/phoshdroid/omarchy-plugin-index.sh" "$WORK/stage/etc/phoshdroid/omarchy-plugin-index.sh"
    cp -a "$OVERLAY_DIR/etc/phoshdroid/fit-x11.py" "$WORK/stage/etc/phoshdroid/fit-x11.py"
    cp -a "$OVERLAY_DIR/etc/phoshdroid/omarchy-watch.py" "$WORK/stage/etc/phoshdroid/omarchy-watch.py"
    cp -a "$OVERLAY_DIR/etc/phoshdroid/fake-proc" "$WORK/stage/etc/phoshdroid/fake-proc"
    # UI mode: the switch reader/installer plus the Omamobile plugin trees it links
    # into ~/.config/omarchy/plugins at session start (docs/omarchy/r5-mobile-ui-report.md).
    cp -a "$OVERLAY_DIR/etc/phoshdroid/omdroid-ui.sh" "$WORK/stage/etc/phoshdroid/omdroid-ui.sh"
    cp -a "$OVERLAY_DIR/etc/phoshdroid/omamobile" "$WORK/stage/etc/phoshdroid/omamobile"
    # Fallback wallpapers and startup repair for missing theme backgrounds or a
    # dangling current/background symlink.
    cp -a "$OVERLAY_DIR/etc/phoshdroid/omdroid-backgrounds.sh" "$WORK/stage/etc/phoshdroid/omdroid-backgrounds.sh"
    cp -a "$OVERLAY_DIR/etc/phoshdroid/backgrounds" "$WORK/stage/etc/phoshdroid/backgrounds"
    # Fake root for Omarchy's scripts: the broker the host's second proot runs, the
    # sudo client and their transport, plus the /usr/local/bin/sudo link; the same
    # function installs them in the agent variant (install_root_broker).
    install_root_broker
    # bwrap cannot sandbox anything under proot, and glycin aborts GTK apps when it
    # fails; replace it with the flag-discarding shim (install_bwrap_shim).
    install_bwrap_shim
    # uv is supplied by the signed, locked official package transaction.
    # Build tools: the fakeroot shim makepkg calls for packaging (the other client
    # of the broker protocol in omdroid_root.py) and the yay shim that installs
    # yay-bin on first use (docs/omarchy/r6b-yay-report.md).
    cp -a "$OVERLAY_DIR/etc/phoshdroid/fakeroot" "$WORK/stage/etc/phoshdroid/fakeroot"
    cp -a "$OVERLAY_DIR/etc/phoshdroid/yay" "$WORK/stage/etc/phoshdroid/yay"
    # Hard-link repair for guests an older extractor left without their hard-link
    # members (docs/omarchy/r6-sudo-report.md). hardlinks.txt lists them as
    # member<TAB>target and must match the image this script builds.
    cp -a "$OVERLAY_DIR/etc/phoshdroid/omdroid-repair-links.sh" "$WORK/stage/etc/phoshdroid/omdroid-repair-links.sh"
    cp -a "$OVERLAY_DIR/etc/phoshdroid/hardlinks.txt" "$WORK/stage/etc/phoshdroid/hardlinks.txt"
    # Current Arch Linux ARM mirror list, installed over the image's stale 2020 copy
    # by bin/omdroid-net-prep.py at session start (docs/omarchy/guest-dns.md).
    cp -a "$OVERLAY_DIR/etc/phoshdroid/pacman-mirrorlist" "$WORK/stage/etc/phoshdroid/pacman-mirrorlist"
    # aquamarine with wl_touch (lib/README.md). start.sh puts /etc/phoshdroid/lib first
    # in LD_LIBRARY_PATH; the image copy in /opt/omarchy-android/aquamarine stays as is.
    # The passive text-focus sensor and its supervisor (docs/omarchy/ime-text-focus.md).
    # start.sh runs the supervisor; the binary is built by rootfs/build-text-focus.sh.
    install_native_overlay
    # Apply signed package updates through pacman on the first guest start, using
    # the same payload as an APK update. Keep the package database authoritative.
    cp -a "$OVERLAY_DIR/etc/phoshdroid/packages" "$WORK/stage/etc/phoshdroid/packages"
    cp -a "$OVERLAY_DIR/etc/phoshdroid/omdroid-text-focus-run.sh" "$WORK/stage/etc/phoshdroid/omdroid-text-focus-run.sh"
    cp -a "$OVERLAY_DIR/etc/phoshdroid/omdroid-text-focus-a11y-run.sh" "$WORK/stage/etc/phoshdroid/omdroid-text-focus-a11y-run.sh"
    # Per-feature trees (mem, share, complete, audio), each optional; start.sh runs the
    # session-start.sh hook of every tree that has one.
    for tree in mem share complete audio; do
        if [ -d "$OVERLAY_DIR/etc/phoshdroid/$tree" ]; then
            cp -a "$OVERLAY_DIR/etc/phoshdroid/$tree" "$WORK/stage/etc/phoshdroid/$tree"
        fi
    done
    bash "$OVERLAY_DIR/etc/phoshdroid/complete/omdroid-uwsm.sh" "$WORK/stage"
    # Headless TensorFold session tree; see install_ai_overlay above.
    install_ai_overlay
    chmod 755 "$WORK/stage/etc/phoshdroid/start.sh" "$WORK/stage/etc/phoshdroid/session-child.sh" \
        "$WORK/stage/etc/phoshdroid/omarchy-plugin-index.sh" \
        "$WORK/stage/etc/phoshdroid/omarchy-watch.py" \
        "$WORK/stage/etc/phoshdroid/omdroid-ui.sh" \
        "$WORK/stage/etc/phoshdroid/omdroid-backgrounds.sh" \
        "$WORK/stage/etc/phoshdroid/omdroid-text-focus-run.sh" \
        "$WORK/stage/etc/phoshdroid/omdroid-text-focus-a11y-run.sh" \
        "$WORK/stage/etc/phoshdroid/fakeroot" \
        "$WORK/stage/etc/phoshdroid/yay" \
        "$WORK/stage/etc/phoshdroid/omdroid-repair-links.sh"
    chmod 755 "$WORK/stage/etc/phoshdroid/bin/omdroid-text-focus" \
        "$WORK/stage/etc/phoshdroid/bin/omdroid-text-focus-a11y" \
        "$WORK/stage/etc/phoshdroid/bin/omdroid-text-focus-cursor-run.sh"
    chmod 644 "$WORK/stage/etc/phoshdroid/bin/omdroid-text-focus-cursor.so"
    # The vendored helpers go on the session PATH through /usr/local/bin, so the
    # bar and the launcher find them by bare name. The symlinks are image-time; the
    # scripts they point at are APK-synced into /etc/phoshdroid every start.
    chmod 755 "$WORK/stage/etc/phoshdroid/omamobile/bin"/*
    python3 "$SCRIPT_DIR/package-desktop.py" --prepare-overlay "$WORK/stage"
    mkdir -p "$WORK/stage/usr/local/bin"
    for helper in omamobile-launch omamobile-home omamobile-browser-setup \
        omamobile-cell-watch omamobile-call-watch; do
        ln -sfn "/etc/phoshdroid/omamobile/bin/$helper" "$WORK/stage/usr/local/bin/$helper"
    done
    # sudo: its image-time link is made by install_root_broker above; start.sh
    # relinks it every session so an updated install whose overlay sync only
    # rewrote /etc/phoshdroid picks it up too.
    # fakeroot and yay: same pattern. /usr/local/bin comes first in the session
    # PATH, so the shims win over the real fakeroot that base-devel installs and
    # over any /usr/bin/yay the AUR package leaves behind.
    ln -sfn "/etc/phoshdroid/fakeroot" "$WORK/stage/usr/local/bin/fakeroot"
    ln -sfn "/etc/phoshdroid/yay" "$WORK/stage/usr/local/bin/yay"


fi

# The remaining pmOS-era overlay pieces (pmroot, gschema override, Firefox
# prefs) are Phosh-specific and are deliberately not installed here.

# Prune what no process in the session reads (docs/omarchy/r10-image-size.md).
# The session runs with LC_ALL=C.UTF-8, so no gettext catalog is ever loaded; it
# reads no man/info/doc pages; and Qt apps here install no translator. NEVER add
# usr/include or *.a here: yay builds AUR packages against the headers and static
# libs, and libc_nonshared.a is named by the libc.so linker script. The agent
# variant strips both below, because nothing in that image builds anything.
# OMDROID_PRUNE=0 packs the unpruned tree, which is the baseline the equivalence
# check in docs/omarchy/r10-image-size.md compares against.
if [ "${OMDROID_PRUNE:-1}" = "0" ]; then
    echo "Prune skipped (OMDROID_PRUNE=0)"
else
    echo "Pruning docs, non-English translations and the Python test suite..."
    for prune_dir in usr/share/doc usr/share/man usr/share/info usr/share/gtk-doc usr/share/help; do
        rm -rf "${WORK:?}/stage/$prune_dir"
    done
    # gettext catalogs: keep en*, drop every other language (and their now-empty
    # LC_MESSAGES directories).
    find "$WORK/stage/usr/share/locale" -type f -name '*.mo' \
        ! -path '*/locale/en/*' ! -path '*/locale/en_*/*' -delete 2>/dev/null || true
    find "$WORK/stage/usr/share/locale" -mindepth 2 -type d -empty -delete 2>/dev/null || true
    # Qt's own translations (usr/share/qt6/translations); English is compiled in, the
    # *_en.qm files are kept because they are free.
    find "$WORK/stage/usr/share/qt6/translations" -maxdepth 1 -type f -name '*.qm' \
        ! -name '*_en.qm' -delete 2>/dev/null || true
    # The Python standard library's test suite; nothing imports it.
    rm -rf "$WORK/stage"/usr/lib/python3*/test
fi

# The agent variant carries the headless TensorFold runtime and nothing the
# desktop needs. Each entry is a path inside the guest; a trailing `*` names a
# family (the same glob shape as AGENT_EXCLUDE_PATHS in review terms), and an
# entry that is not there is skipped, so the list can name paths from several
# bundle revisions. The rationale for a group is the comment above it; every
# exclusion is checked by rootfs/verify-agent-image.sh, which fails the build if
# a required path disappears or a desktop path survives.
AGENT_EXCLUDE_PATHS=(
    # --- desktop compositor and shell: cage/wlroots, Hyprland, Quickshell, the
    # --- Omarchy shell payload and the two Android-patched compositor stages ---
    usr/bin/Hyprland
    usr/bin/hyprland
    usr/bin/hyprctl
    usr/bin/hyprcursor-util
    usr/bin/hyprland-dialog
    usr/bin/hyprland-donate-screen
    usr/bin/hyprland-run
    usr/bin/hyprland-update-screen
    usr/bin/hyprland-welcome
    usr/bin/hyprpm
    usr/bin/hyprwayland-scanner
    usr/bin/hyprwire-scanner
    usr/bin/start-hyprland
    usr/bin/cage
    usr/bin/quickshell
    usr/bin/qs
    usr/bin/swaybg
    usr/bin/foot
    usr/bin/Xwayland
    usr/lib/libhyprcursor.so*
    usr/lib/libhyprgraphics.so*
    usr/lib/libhyprlang.so*
    usr/lib/libhyprtoolkit.so*
    usr/lib/libhyprutils.so*
    usr/lib/libhyprwire.so*
    usr/lib/libliftoff.so*
    usr/lib/libwlroots-0.20.so
    usr/lib/qt6
    usr/share/qt6
    usr/lib/libQt6*
    usr/share/hypr
    usr/share/omarchy
    usr/share/licenses/cage
    usr/share/licenses/hyprland
    usr/share/licenses/hyprland-guiutils
    usr/share/licenses/quickshell
    usr/share/pkgconfig/hyprland.pc
    usr/share/applications/org.quickshell.desktop
    usr/share/libalpm/hooks/quickshell-check.hook
    usr/share/xdg-desktop-portal/hyprland-portals.conf
    usr/share/wayland-sessions
    opt/omarchy-android/hyprland
    opt/omarchy-android/aquamarine
    home/omarchy/.config/hypr
    home/omarchy/.config/hyprland-preview-share-picker
    home/omarchy/.config/omarchy
    home/omarchy/.config/quickshell
    home/omarchy/.local/state/omarchy
    home/omarchy/.local/share/applications
    etc/skel/.local/share/nvim
    # --- browsers: the agent UI is an Android WebView on the host side ---
    usr/lib/chromium
    usr/bin/chromium
    usr/bin/chromedriver
    usr/share/licenses/chromium
    usr/share/applications/chromium.desktop
    usr/share/metainfo/chromium.appdata.xml
    home/omarchy/.config/chromium
    home/omarchy/.config/chromium-flags.conf
    usr/share/bash-completion
    # --- fonts: the agent image renders no guest-side text at all. The chat UI
    # --- is HTML drawn by Android's WebView on the host and the engine is
    # --- headless, so even the desktop's default family is dead weight here. ---
    usr/share/fonts
    # --- GTK/Qt shell data and the desktop's file manager and PDF preview ---
    usr/share/gir-1.0
    usr/lib/girepository-1.0
    usr/share/icons
    usr/lib/glycin-loaders
    usr/share/glycin-loaders
    usr/lib/gtk-3.0
    usr/lib/gtk-4.0
    usr/share/gtk-3.0
    usr/share/gtk-4.0
    usr/bin/nautilus
    usr/bin/nautilus-autorun-software
    usr/lib/nautilus
    usr/share/nautilus
    usr/bin/evince
    usr/bin/evince-previewer
    usr/bin/evince-thumbnailer
    usr/lib/evince
    usr/share/evince
    usr/bin/glycin-thumbnailer
    usr/bin/gtk4-encode-symbolic-svg
    usr/bin/rsvg-convert
    # --- documents and media: nothing in the agent opens a PDF, an image or an
    # --- audio/video stream ---
    usr/lib/gstreamer-1.0
    usr/lib/libgs.so*
    usr/share/ghostscript
    usr/lib/ImageMagick-7.1.2
    usr/share/ImageMagick-7
    usr/lib/poppler
    usr/share/poppler
    usr/lib/libteflon.so*
    usr/lib/libav*
    usr/lib/libsw*
    usr/lib/libx264*
    usr/lib/libx265*
    usr/lib/libaom*
    usr/lib/libvpx*
    usr/bin/mpv
    usr/bin/x264
    usr/bin/aomenc
    usr/bin/aomdec
    usr/bin/vpxenc
    usr/bin/h264enc
    usr/bin/xgettext
    usr/bin/msg*
    usr/share/gettext
    # --- build-time payload: no compiler, linker or package build runs here ---
    usr/include
    usr/lib/cmake
    usr/share/cmake
    usr/lib/pkgconfig
    usr/share/pkgconfig
    usr/lib/*.a
    usr/bin/as
    usr/bin/ld
    usr/bin/ld.bfd
    usr/bin/ld.gold
    usr/bin/objdump
    usr/bin/readelf
    usr/bin/dwp
    usr/bin/captree
    usr/bin/gprofng*
    usr/bin/eu-*
    usr/lib/python3.14/site-packages
    usr/lib/libPyImath_Python3_14-3_2.so.30.3.2.3
    usr/lib/perl5
    usr/share/perl5
    usr/bin/perl
    usr/bin/perl*
    # git stays: an agent that can clone and diff is useful, and it is already in the pinned
    # bundle. Only the GUI helper goes; gitk needs Tk, which the image does not carry.
    usr/bin/gitk
    usr/share/git-core
    # VapourSynth ships a CLI whose python module went with the site-packages strip, so the
    # command exists and can never succeed. A model that finds it retries it; remove the whole
    # package rather than leave a broken tool on PATH.
    usr/bin/vapoursynth
    usr/lib/libvapoursynth*
    usr/share/fish/vendor_conf.d/vapoursynth.fish
    usr/share/licenses/vapoursynth
    usr/share/mime/packages/vapoursynth.xml
    etc/profile.d/vapoursynth.sh
    # --- guest services: no systemd, no udev, no package database ---
    usr/lib/systemd
    usr/share/systemd
    usr/bin/systemctl
    usr/bin/systemd-*
    usr/lib/udev
    var/lib/pacman
    # --- the guest distro's Mesa software stack: the agent's Vulkan path is the
    # --- Vulkan loader in usr/lib plus the patched stage in /opt (ICD, turnip,
    # --- gallium); the distro's OpenGL driver build and OpenCL kernels are unused
    usr/lib/libgallium-26.2.1-arch1.1.so
    usr/lib/libLLVM*
    usr/share/clc
    usr/share/drirc.d
    # --- ALSA UCM device profiles (USB audio). No agent process opens an audio
    # --- device, and one profile is a Teufel "CAGE-PRO" whose name would trip
    # --- the CAGE assertion in rootfs/verify-agent-image.sh. ---
    usr/share/alsa/ucm2
)

if [ "$VARIANT" = "agent" ]; then
    mkdir -p "$WORK/agent-runtime-metadata"
    cp -a "$WORK/stage/var/lib/pacman/local/"omdroid-graphics-runtime-* "$WORK/agent-runtime-metadata/"
    echo "Stripping the desktop payload (${#AGENT_EXCLUDE_PATHS[@]} entries)..."
    excluded_report="$WORK/agent-exclude-report.txt"
    : > "$excluded_report"
    shopt -s nullglob
    for entry in "${AGENT_EXCLUDE_PATHS[@]}"; do
        matches=( "$WORK/stage"/$entry )
        present=()
        for match in "${matches[@]}"; do
            # A literal entry gets no nullglob treatment, so an absent path still
            # arrives here; an entry may also name a path this bundle revision
            # does not have, which is why the list is allowed to over-name.
            if [ -e "$match" ] || [ -L "$match" ]; then
                present+=("$match")
            fi
        done
        if [ ${#present[@]} -eq 0 ]; then
            continue
        fi
        size_kib="$(du -skc "${present[@]}" 2>/dev/null | tail -1 | awk '{print $1}' || true)"
        printf '%8d KiB  %s\n' "${size_kib:-0}" "$entry" >> "$excluded_report"
        rm -rf "${present[@]}"
    done
    shopt -u nullglob
    # The host checks this signed cohort before touching an existing root.
    # Keep its descriptor, without the package records for removed programs.
    mkdir -p "$WORK/stage/var/lib/pacman/local"
    for runtime_package in "$WORK/agent-runtime-metadata/"*; do
        package_name="${runtime_package##*/}"
        mkdir -p "$WORK/stage/var/lib/pacman/local/$package_name"
        cp "$runtime_package/desc" "$WORK/stage/var/lib/pacman/local/$package_name/desc"
    done
    echo "Top excluded paths:"
    sort -rn "$excluded_report" | head -20
    echo "Excluded total: $(awk '{sum += $1} END {print sum}' "$excluded_report") KiB"
fi

# A later `pacman -S` would put the pruned bulk straight back, so the image's
# pacman.conf gets matching NoExtract globs. pacman's globs cannot express
# "everything except en", so a new install skips all catalogs; that is fine
# because nothing in the session reads one (LC_ALL=C.UTF-8). `pacman -Qk` will
# now report the pruned paths as missing (docs/omarchy/r10-image-size.md).
NOEXTRACT="NoExtract   = usr/share/doc/* usr/share/man/* usr/share/info/* usr/share/gtk-doc/* usr/share/help/* usr/share/locale/*/LC_MESSAGES/*.mo usr/share/qt6/translations/*.qm usr/lib/python3*/test/*"
awk -v line="$NOEXTRACT" '
    $0 == "#NoExtract   =" {
        print "# Omdroid image: docs and non-English translations are pruned at packaging"
        print "# time (rootfs/package-omarchy-rootfs.sh); these globs keep a later"
        print "# pacman -S from extracting the bulk again."
        print line
        next
    }
    { print }
' "$WORK/stage/etc/pacman.conf" > "$WORK/stage/etc/pacman.conf.new"
mv "$WORK/stage/etc/pacman.conf.new" "$WORK/stage/etc/pacman.conf"

# Numeric root ownership in every tar header: a plain tar -cf records the
# user and group name of the builder on each of the ~70,000 members, and the
# extractor never applies owners anyway (an Android app cannot chown).
python3 "$SCRIPT_DIR/package-image.py" --root "$WORK/stage" --output "$OUTPUT" \
    --codec "$IMAGE_CODEC" --zstd-level "$ZSTD_LEVEL" --zstd-extra="$ZSTD_EXTRA"
if [ "$IMAGE_CODEC" = "zstd" ]; then TAR_CODEC="--zstd"; else TAR_CODEC="-z"; fi

# The agent image is asserted before the script reports success: a wrong image
# must fail here, not on the phone.
if [ "$VARIANT" = "agent" ]; then
    "$SCRIPT_DIR/verify-agent-image.sh" "$OUTPUT"
fi

echo "Wrote $OUTPUT"
ls -lh "$OUTPUT"
sha256sum "$OUTPUT"
echo "Members: $(tar "$TAR_CODEC" -tf "$OUTPUT" | wc -l)"
