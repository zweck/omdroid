#!/usr/bin/env python3
"""Cross-build the owned Wayland IME helper against the locked ARM sysroot."""
import argparse
import os
from pathlib import Path
import shlex
import subprocess
import tempfile

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('--sysroot', required=True, type=Path)
parser.add_argument('--linker', required=True, type=Path)
parser.add_argument('--output', required=True, type=Path)
args = parser.parse_args()
root = args.sysroot.resolve()
source = Path(__file__).resolve().parent
protocol = source / 'protocols/virtual-keyboard-unstable-v1.xml'
env = os.environ | {'PKG_CONFIG_SYSROOT_DIR': str(root), 'PKG_CONFIG_LIBDIR': str(root / 'usr/lib/pkgconfig')}
flags = shlex.split(subprocess.check_output(['pkg-config', '--cflags', '--libs', 'wayland-client'], env=env, text=True))
with tempfile.TemporaryDirectory() as temporary:
    build = Path(temporary)
    header = build / 'virtual-keyboard-unstable-v1-client-protocol.h'
    code = build / 'virtual-keyboard-unstable-v1-protocol.c'
    subprocess.run(['wayland-scanner', 'client-header', protocol, header], check=True)
    subprocess.run(['wayland-scanner', 'private-code', protocol, code], check=True)
    subprocess.run(['clang', '--target=aarch64-unknown-linux-gnu', '--sysroot=' + str(root),
                    '--gcc-toolchain=' + str(root / 'usr'), '--ld-path=' + str(args.linker.absolute()),
                    '-std=c11', '-O2', '-Wall', '-Wextra', '-Werror', '-fPIE', '-pie',
                    '-ffile-prefix-map=' + str(source) + '=/usr/src/omdroid/text-input',
                    '-ffile-prefix-map=' + str(build) + '=/usr/src/omdroid/text-input/generated',
                    '-I' + str(build), str(source / 'omdroid-ime-type.c'), str(code),
                    '-o', str(args.output.resolve()), *flags], env=env, check=True)
