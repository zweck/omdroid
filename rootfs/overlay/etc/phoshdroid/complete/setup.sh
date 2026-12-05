#!/bin/bash
# Persistent Omdroid setup (called by setup-cache.py): Omarchy features that mean nothing, or fail
# silently, under proot and Android. Run by start.sh once per session, after
# session.env, as a plain bash script (not sourced). Successful work is cached by its caller.
#
# Parts, each with its own switch in ~/.config/omdroid/session.env:
#   OMDROID_COMPLETE=0         turns every part off (restores what this hook changed)
#   OMDROID_COMPLETE_POWER=0   Logout, Reboot, Shutdown, Suspend and Lock keep Omarchy's own
#                              scripts (which fail silently here: no systemd, no uwsm)
#   OMDROID_COMPLETE_IDLE=guest  keep Omarchy's idle screensaver and idle lock on (default
#                              android: Android owns the screen timeout and the lock)
#   OMDROID_COMPLETE_MENU=0    leave the System menu as Omarchy ships it
#   OMDROID_COMPLETE_TERMINAL=0  no xdg-terminal-exec shim (the image has none, so every
#                              script that opens a terminal through it fails)
#   OMDROID_COMPLETE_TERMINAL_QUERY=0  keep the image's omarchy-default-terminal link
#                              (in Omarchy 4.6.0-rc1 bare palette queries fall back to
#                              xdg-terminal-exec --print-id and launch foot)
#   OMDROID_COMPLETE_EDITOR=0  keep Omarchy default editor (nvim, which the image lacks)
#   OMDROID_COMPLETE_BANNERS=0 keep Hyprland start-up warning banners
#   OMDROID_COMPLETE_CLIPBOARD=0  no clipboard bridge between the guest Wayland
#                              clipboard and the X display Android talks to
#   OMDROID_COMPLETE_BROWSER=0 keep the image's brave launcher (which aborts here: the
#                              sandbox helper cannot be root-owned 4755 inside proot)
#   OMDROID_CHROMIUM_WAYLAND=1 run Chromium as a Wayland client so its text fields reach
#                              the session's text-focus sensor (a rendering change: off)
#   OMDROID_COMPLETE_AGENTS=0 keep the bundled agent panel's PRoot suppression and
#                              original launchers (Codex execution consent is separate)
# Every change is key-level and reversible; the state lives in ~/.local/state/omdroid/complete.
D=${OMDROID_COMPLETE_DIR:-/etc/phoshdroid/complete}
BIN=${OMDROID_COMPLETE_BIN:-/usr/local/bin}
USRBIN=${OMDROID_COMPLETE_USRBIN:-/usr/bin}
OMARCHY_BIN=${OMDROID_COMPLETE_OMARCHY_BIN:-/usr/share/omarchy/bin}
STATE=$HOME/.local/state/omdroid/complete
LOG=${OMDROID_COMPLETE_LOG:-/tmp/omdroid-complete.log}
: > "$LOG" 2> /dev/null || LOG=/dev/null
# Keep both logs without creating a pipeline for every status line under proot.
say() {
    printf 'complete: %s\n' "$*"
    printf 'complete: %s\n' "$*" >> "$LOG"
}

set -o pipefail
setup_failed=0
chmod 755 "$D"/bin/* "$D"/*.py "$D"/*.sh 2> /dev/null || setup_failed=1

all=${OMDROID_COMPLETE:-1}
power=${OMDROID_COMPLETE_POWER:-1}
idle=${OMDROID_COMPLETE_IDLE:-android}
menu=${OMDROID_COMPLETE_MENU:-1}
terminal=${OMDROID_COMPLETE_TERMINAL:-1}
terminal_query=${OMDROID_COMPLETE_TERMINAL_QUERY:-1}
editor=${OMDROID_COMPLETE_EDITOR:-1}
banners=${OMDROID_COMPLETE_BANNERS:-1}
brave=${OMDROID_COMPLETE_BRAVE:-1}
clipboard=${OMDROID_COMPLETE_CLIPBOARD:-1}
browser=${OMDROID_COMPLETE_BROWSER:-1}
agents=${OMDROID_COMPLETE_AGENTS:-1}
[ "$all" = 0 ] && { power=0; idle=guest; menu=0; terminal=0; terminal_query=0; editor=0; banners=0; clipboard=0; browser=0; agents=0; }
# --- power and session entries -------------------------------------------------
# The omarchy-* names are links in /usr/local/bin to /usr/share/omarchy/bin (set at image
# time), so a link here wins over them in PATH and over any keybinding that calls them.
# systemctl keeps the real binary for every verb that is not a power verb.
link_ours() { # $1 name, $2 target
    ln -sfn "$2" "$BIN/$1" || setup_failed=1
}
if [ "$power" != 0 ]; then
    for n in lock logout reboot shutdown; do
        link_ours "omarchy-system-$n" "$D/bin/omarchy-system-$n"
    done
    link_ours omdroid-session "$D/bin/omdroid-session"
    link_ours systemctl "$D/bin/systemctl"
    say "power: session wrappers linked"
else
    for n in lock logout reboot shutdown; do
        if [ "$(readlink "$BIN/omarchy-system-$n" 2> /dev/null)" = "$D/bin/omarchy-system-$n" ]; then
            ln -sfn "$OMARCHY_BIN/omarchy-system-$n" "$BIN/omarchy-system-$n" || setup_failed=1
        fi
    done
    [ "$(readlink "$BIN/systemctl" 2> /dev/null)" = "$D/bin/systemctl" ] && { rm -f "$BIN/systemctl" || setup_failed=1; }
    say "power: Omarchy scripts kept (switch off)"
fi

# --- idle lock and screensaver ---------------------------------------------------
# Omarchy idle service: after 150 s the screensaver (needs a terminal chooser and ttfx,
# neither is in the guest) and after 300 s the lock (needs /etc/pam.d/omarchy-lock-password,
# absent, so the shell answers missing-pam and nothing locks). Android owns both, and the
# guest sees no input whenever another Android app is on top, so the idle cycle would fire
# all the time. Omarchy own switch is the stay-awake indicator file; the record says who
# created it, so a later choice of the user (toggle, or the switch above) is respected.
flag=$HOME/.local/state/omarchy/indicators/stay-awake
ours=$STATE/stay-awake.ours
mkdir -p "$STATE" 2> /dev/null || setup_failed=1
if [ "$idle" != guest ]; then
    if [ ! -e "$ours" ]; then
        if [ -e "$flag" ]; then
            echo preexisting > "$ours" || setup_failed=1
        else
            { mkdir -p "$(dirname "$flag")" && : > "$flag" && echo created > "$ours"; } || setup_failed=1
        fi
        say "idle: Android owns the lock and screen timeout; stay-awake flag $(cat "$ours")"
    fi
else
    if [ "$(cat "$ours" 2> /dev/null)" = created ]; then
        rm -f "$flag" "$ours" || setup_failed=1
        say "idle: guest idle lock and screensaver back on (switch)"
    fi
fi

# --- the System menu -------------------------------------------------------------
if [ "$menu" != 0 ]; then
    python3 "$D/omdroid-menu-ext.py" apply 2>&1 | tee -a "$LOG" || setup_failed=1
else
    python3 "$D/omdroid-menu-ext.py" remove 2>&1 | tee -a "$LOG" || setup_failed=1
fi

# --- Brave -----------------------------------------------------------------------
# brave-bin aborts before a window because proot cannot give it a setuid sandbox helper
# (the mode does not survive the image being packed and extracted). Its wrapper reads
# ~/.config/brave-flags.conf, so one marked block gets it started; only when it is installed.
if [ "$brave" != 0 ] && command -v brave > /dev/null 2>&1; then
    python3 "$D/omdroid-brave-flags.py" apply 2>&1 | tee -a "$LOG" || setup_failed=1
elif [ "$brave" = 0 ] && [ -e "$HOME/.config/brave-flags.conf" ]; then
    python3 "$D/omdroid-brave-flags.py" remove 2>&1 | tee -a "$LOG" || setup_failed=1
fi

# --- terminal shim, default editor, start-up banners --------------------------------
# xdg-terminal-exec: only while no real one is installed.
real_xte=${OMDROID_COMPLETE_REAL_XTE:-/usr/bin/xdg-terminal-exec}
if [ "$terminal" != 0 ] && [ ! -x "$real_xte" ]; then
    link_ours xdg-terminal-exec "$D/bin/xdg-terminal-exec"
    say "terminal: xdg-terminal-exec runs foot"
else
    [ "$(readlink "$BIN/xdg-terminal-exec" 2> /dev/null)" = "$D/bin/xdg-terminal-exec" ] && { rm -f "$BIN/xdg-terminal-exec" || setup_failed=1; }
fi

# omarchy-default-terminal: the palette's GUARD_READERS runs it bare and expects the
# default terminal name on stdout, but in Omarchy 4.6.0-rc1 bare calls fall back to
# xdg-terminal-exec --print-id (which our shim runs as foot) when xdg-terminals.list is
# absent. Only replace an empty slot, our own link, or the image-time link into
# $OMARCHY_BIN; never overwrite a file or custom link the owner put in /usr/local/bin.
tq_link=$BIN/omarchy-default-terminal
tq_ours=$D/bin/omarchy-default-terminal-query
tq_real=$OMARCHY_BIN/omarchy-default-terminal
tq_cur=$(readlink "$tq_link" 2> /dev/null || true)
if [ "$terminal_query" != 0 ]; then
    if { [ ! -e "$tq_link" ] && [ ! -L "$tq_link" ]; } || [ "$tq_cur" = "$tq_ours" ] || [ "$tq_cur" = "$tq_real" ]; then
        link_ours omarchy-default-terminal "$tq_ours"
        say "terminal-query: omarchy-default-terminal answers bare queries without launching foot"
    else
        say "terminal-query: kept existing $tq_link (foreign)"
    fi
else
    if [ "$tq_cur" = "$tq_ours" ]; then
        if [ -e "$tq_real" ]; then
            ln -sfn "$tq_real" "$tq_link" || setup_failed=1
            say "terminal-query: restored original omarchy-default-terminal link (switch off)"
        else
            rm -f "$tq_link" || setup_failed=1
            say "terminal-query: removed stub link (switch off)"
        fi
    fi
fi

# Default editor: Omarchy launches nvim unless ~/.local/state/omarchy/defaults/editor names
# another; the image has nano and no nvim. Written only when that file is absent, recorded,
# and taken away again when it still says nano and nvim has appeared.
edfile=$HOME/.local/state/omarchy/defaults/editor
edours=$STATE/editor.ours
nvim_cmd=${OMDROID_COMPLETE_NVIM:-nvim}
nano_cmd=${OMDROID_COMPLETE_NANO:-nano}
if [ "$editor" != 0 ] && ! command -v "$nvim_cmd" > /dev/null 2>&1 && command -v "$nano_cmd" > /dev/null 2>&1; then
    if [ ! -e "$edfile" ] && [ ! -e "$edours" ]; then
        { mkdir -p "$(dirname "$edfile")" && echo nano > "$edfile" && echo created > "$edours"; } || setup_failed=1
        say "editor: default editor nano (nvim is not installed)"
    fi
else
    if [ "$(cat "$edours" 2> /dev/null)" = created ] && [ "$(cat "$edfile" 2> /dev/null)" = nano ]; then
        rm -f "$edfile" "$edours" || setup_failed=1
        say "editor: default editor file removed"
    fi
fi

# Hyprland start-up banners: a marked block in the user's looknfeel.lua, before Hyprland starts.
if [ "$banners" != 0 ]; then
    python3 "$D/omdroid-hypr-block.py" apply 2>&1 | tee -a "$LOG" || setup_failed=1
else
    python3 "$D/omdroid-hypr-block.py" remove 2>&1 | tee -a "$LOG" || setup_failed=1
fi
# --- browsers ------------------------------------------------------------------------
# No member of the Chromium family can sandbox itself inside proot: the helper must be
# root-owned mode 4755 and the zygote needs user namespaces, neither of which exists
# here. A bare brave therefore aborts before a window appears, and the next launch says
# it quit unexpectedly. The image's Chromium only works because Omarchy's own launcher
# passes the flags (omarchy-launch-browser's proot branch). One launcher covers the
# family: it takes the name it was called by, and only names the image actually has are
# linked, so /usr/local/bin/brave and /usr/local/bin/chromium both get the flags from
# a desktop entry, the menu, omarchy-launch-browser or a terminal.
browser=${OMDROID_COMPLETE_BROWSER:-1}
browsers="brave chromium google-chrome-stable microsoft-edge-stable vivaldi-stable opera"
if [ "$browser" != 0 ]; then
    for name in $browsers; do
        [ -x "$USRBIN/$name" ] && link_ours "$name" "$D/bin/chromium-proot"
    done
    # Text focus (docs/omarchy/ime-text-focus-host.md). Chromium reaches the compositor's
    # text-input protocol only as a Wayland client started with --enable-wayland-ime, and the
    # only launch path a hook can cover is the user's own flags file: Arch's /usr/bin/chromium
    # launcher reads it, while a desktop entry runs /usr/bin/chromium by absolute path and
    # cannot be shadowed from /usr/local/bin. The image's file pins --ozone-platform=x11, and
    # an X11 client cannot reach the protocol (the image's Xwayland has no text-input bridge),
    # so OMDROID_CHROMIUM_WAYLAND=1 also moves the platform. That is a rendering change, hence
    # off: the flag on its own is inert until the platform moves.
    if [ "${OMDROID_CHROMIUM_WAYLAND:-0}" = 1 ]; then
        python3 "$D/omdroid-chromium-flags.py" apply --wayland 2>&1 | tee -a "$LOG" || setup_failed=1
    else
        python3 "$D/omdroid-chromium-flags.py" apply 2>&1 | tee -a "$LOG" || setup_failed=1
    fi
    say "browser: chromium-family browsers launch with the sandbox off (proot)"
else
    for name in $browsers; do
        [ "$(readlink "$BIN/$name" 2> /dev/null)" = "$D/bin/chromium-proot" ] && { rm -f "$BIN/$name" || setup_failed=1; }
    done
    python3 "$D/omdroid-chromium-flags.py" remove 2>&1 | tee -a "$LOG" || setup_failed=1
    say "browser: the image launchers kept (switch)"
fi

# --- curated package installation -------------------------------------------------
# Agent account setup has no stdin terminal. Native polkit cannot authorize a
# package install under PRoot; the managed wrapper uses our existing sudo broker.
pkg_link=$BIN/omarchy-pkg-add-curated
pkg_ours=$D/bin/omarchy-pkg-add-curated
pkg_real=$OMARCHY_BIN/omarchy-pkg-add-curated
pkg_current=$(readlink "$pkg_link" 2> /dev/null || true)
if [ "$all" != 0 ]; then
    if { [ ! -e "$pkg_link" ] && [ ! -L "$pkg_link" ]; } || [ "$pkg_current" = "$pkg_ours" ] || [ "$pkg_current" = "$pkg_real" ] || [ "$pkg_current" = "$USRBIN/omarchy-pkg-add-curated" ]; then
        link_ours omarchy-pkg-add-curated "$pkg_ours"
        say "packages: curated installs use the guest broker"
    else
        say "packages: kept existing $pkg_link (foreign)"
    fi
elif [ "$pkg_current" = "$pkg_ours" ]; then
    if [ -e "$pkg_real" ]; then
        ln -sfn "$pkg_real" "$pkg_link" || setup_failed=1
    elif [ -e "$USRBIN/omarchy-pkg-add-curated" ]; then
        ln -sfn "$USRBIN/omarchy-pkg-add-curated" "$pkg_link" || setup_failed=1
    else
        rm -f "$pkg_link" || setup_failed=1
    fi
fi

# --- native agent panel and standalone Codex ---------------------------------------
# Use the panel's own discovery, refresh timer and collectors. No new widget,
# periodic helper, downloads, sign-in or execution permission is enabled here.
if [ "$agents" != 0 ]; then
    link_ours omdroid-codex "$D/bin/omdroid-codex"
    agents_operation=apply
else
    agents_operation=remove
fi
if agents_output=$(python3 "$D/agents-override.py" "$agents_operation" --omarchy "$(dirname "$OMARCHY_BIN")" 2>&1); then
    agents_result=complete
else
    agents_result='incomplete; see diagnostics above'
    setup_failed=1
fi
if [ -n "$agents_output" ]; then
    while IFS= read -r line; do say "$line"; done <<< "$agents_output"
fi
say "agents: $agents_operation $agents_result"
if [ "$agents" = 0 ]; then
    [ "$(readlink "$BIN/omdroid-codex" 2> /dev/null)" = "$D/bin/omdroid-codex" ] && { rm -f "$BIN/omdroid-codex" || setup_failed=1; }
fi

exit "$setup_failed"
