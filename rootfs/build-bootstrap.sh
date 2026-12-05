#!/bin/bash
# Build the locked Android host prefix and native executable closure.
set -euo pipefail
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
PKG_CACHE="${TERMUX_PKG_CACHE:-$HOME/.cache/omdroid/termux-packages}"
python3 "$SCRIPT_DIR/package-host-runtime.py" --cache "$PKG_CACHE" --patchelf "${PATCHELF:-patchelf}"
python3 "$SCRIPT_DIR/package-bootstrap.py" --cache "$PKG_CACHE" "$@"
