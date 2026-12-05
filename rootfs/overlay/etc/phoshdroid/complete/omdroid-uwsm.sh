#!/bin/bash
# Adopt only the known image shim or our own link; preserve custom launchers.
set -euo pipefail
root=${1:-/}
binary="$root/usr/local/bin/uwsm-app"
backup="$binary.real"
target=/etc/phoshdroid/complete/bin/uwsm-app
legacy=d8c8205d9f9be84b2dccec5e58f19e7bfb2f3e25812701bd7ab606549562c037
if [ "${OMDROID_COMPLETE_UWSM:-1}" = 0 ] || [ "${OMDROID_COMPLETE:-1}" = 0 ]; then
    if [ "$(readlink "$binary" 2>/dev/null || true)" = "$target" ]; then
        if [ -f "$backup" ] && [ ! -L "$backup" ]; then
            cp -p --remove-destination "$backup" "$binary.omdroid-new"
            mv -Tf "$binary.omdroid-new" "$binary"
        else
            # Earlier installs kept no backup; expose the native /usr/bin launcher.
            rm -f "$binary"
        fi
    fi
    exit 0
fi
test -f "$root$target"
if [ "$(readlink "$binary" 2>/dev/null || true)" = "$target" ]; then exit 0; fi
if [ -e "$binary" ] || [ -L "$binary" ]; then
    if [ -L "$binary" ] || [ ! -f "$binary" ] ||
        [ "$(sha256sum < "$binary")" != "$legacy  -" ]; then
        printf 'uwsm-app: keeping custom launcher\n'
        exit 0
    fi
    if [ -e "$backup" ] || [ -L "$backup" ]; then
        if [ -L "$backup" ] || [ ! -f "$backup" ] ||
            [ "$(sha256sum < "$backup")" != "$legacy  -" ]; then
            printf 'uwsm-app: keeping image launcher; backup already exists\n'
            exit 0
        fi
    else
        cp -p --remove-destination "$binary" "$backup.omdroid-new"
        mv -Tf "$backup.omdroid-new" "$backup"
    fi
fi
mkdir -p "$(dirname "$binary")"
ln -sfn "$target" "$binary.omdroid-new"
mv -Tf "$binary.omdroid-new" "$binary"
