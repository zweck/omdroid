#!/bin/bash
# Compatibility entry point for the current pinned Android graphics builder.
# Requires an explicit disposable sysroot, host tools, source cache and work dir.
# See rootfs/graphics-runtime/README.md. Build the full cohort without --component
# using graphics-runtime/build.py when changing a library ABI.
set -euo pipefail
script_dir=$(cd -- "$(dirname -- "$0")" && pwd)
exec python3 "$script_dir/graphics-runtime/build.py" --component aquamarine "$@"
