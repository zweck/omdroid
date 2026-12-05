#!/usr/bin/env python3
"""Prepare isolated graphics build tools and an ARM development sysroot.

The checksum-pinned runtime image is extracted. ARM development packages are
installed through signed pacman; extracted host packages require Arch signatures.
"""
import argparse
import importlib.util
import json
from pathlib import Path
import subprocess
import tempfile
import urllib.parse

HERE = Path(__file__).resolve().parent


def load_upgrade():
    spec = importlib.util.spec_from_file_location('guest_upgrade', HERE.parent / 'upgrade-guest.py')
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def check_runtime(root, lock):
    upgrade = load_upgrade()
    actual = {}
    for desc in (root / 'var/lib/pacman/local').glob('*/desc'):
        fields = upgrade.db_fields(desc)
        actual[fields['NAME'][0]] = fields['VERSION'][0]
    for package in lock['packages']:
        if actual.get(package['name']) != package['version']:
            raise ValueError('Runtime package mismatch: ' + package['name'])
    return actual


def prepare(image, image_sha256, sysroot, host, cache, keyring):
    upgrade = load_upgrade()
    runtime_lock = json.loads((HERE.parent / 'guest-packages.lock.json').read_text())
    build_lock = json.loads((HERE / 'build-dependencies.lock.json').read_text())
    host_lock = json.loads((HERE / 'host-tools.lock.json').read_text())
    if not image.is_file() or upgrade.sha256(image) != image_sha256:
        raise ValueError('Runtime image checksum mismatch')
    if sysroot.exists() or host.exists():
        raise ValueError('Use new sysroot and host-tool directories')
    compiler = subprocess.check_output(['clang++', '--version'], text=True)
    if 'clang version 23.1.5' not in compiler:
        raise ValueError('This build cohort requires Clang 23.1.5')
    cache.mkdir(parents=True, exist_ok=True)
    host.mkdir(parents=True)
    for package in host_lock['tools']:
        target = cache / Path(urllib.parse.urlparse(package['url']).path).name
        upgrade.download(package['url'], target, package['sha256'])
        signature = target.with_name(target.name + '.sig')
        upgrade.download(package['url'] + '.sig', signature)
        subprocess.run(['gpgv', '--keyring', str(keyring), str(signature), str(target)], check=True)
        subprocess.run(['bsdtar', '-xf', str(target), '-C', str(host)], check=True)
    upgrade.fetch_packages({'repositories': {}, 'packages': build_lock['packages']}, cache)
    # Extract from the image rather than copying an installed root: its
    # execute-only helper files cannot be read by a rootless cp process.
    sysroot.mkdir(parents=True)
    subprocess.run(['bsdtar', '-xpf', str(image), '-C', str(sysroot)], check=True)
    check_runtime(sysroot, runtime_lock)
    with tempfile.TemporaryDirectory(prefix='omdroid-graphics-inputs-') as tmp:
        inputs = Path(tmp)
        (inputs / 'pacman.conf').write_text('''[options]
Architecture = aarch64
SigLevel = Required DatabaseOptional
LocalFileSigLevel = Required
DisableSandboxSyscalls
DisableSandboxFilesystem
DownloadUser = root
''')
        command = ['bwrap', '--unshare-user', '--uid', '0', '--gid', '0', '--unshare-pid', '--die-with-parent',
            '--bind', str(sysroot), '/', '--dev', '/dev', '--proc', '/proc', '--tmpfs', '/tmp',
            '--ro-bind', str(cache), '/packages', '--ro-bind', str(inputs), '/build-inputs',
            '--ro-bind', '/usr/bin/qemu-aarch64-static', '/tmp/qemu-aarch64',
            '--clearenv', '--setenv', 'HOME', '/root', '--setenv', 'PATH', '/usr/bin:/bin',
            '--setenv', 'LANG', 'C.UTF-8', '--chdir', '/', '--', '/tmp/qemu-aarch64', '/usr/bin/bash', '-c']
        pacman = ['pacman', '--config', '/build-inputs/pacman.conf', '-U', '--noconfirm']
        subprocess.run(command + ['exec "$@"', 'graphics-build-inputs'] + pacman +
                       ['/packages/' + p['filename'] for p in build_lock['packages']], check=True)
        subprocess.run(command + ['exec pacman -Dk'], check=True)
    check_runtime(sysroot, build_lock)
    record = {
        'format': 1, 'purpose': 'Disposable graphics development sysroot',
        'runtime_image_sha256': image_sha256,
        'runtime_lock_sha256': upgrade.sha256(HERE.parent / 'guest-packages.lock.json'),
        'build_lock_sha256': upgrade.sha256(HERE / 'build-dependencies.lock.json'),
        'host_lock_sha256': upgrade.sha256(HERE / 'host-tools.lock.json'),
        'compiler': compiler,
    }
    # The filesystem package makes / mode 0555. Keep package modes intact;
    # write build metadata beside the disposable root instead of inside it.
    sysroot.with_name(sysroot.name + '.build.json').write_text(json.dumps(record, indent=2) + '\n')
    (host / '.omdroid-build-tools.json').write_text(json.dumps(record, indent=2) + '\n')
    print('Verified build inputs prepared from the runtime image', flush=True)


if __name__ == '__main__':
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--runtime-image', type=Path, required=True)
    p.add_argument('--image-sha256', required=True)
    p.add_argument('--sysroot', type=Path, required=True)
    p.add_argument('--host-tools', type=Path, required=True)
    p.add_argument('--cache', type=Path, required=True)
    p.add_argument('--arch-keyring', type=Path, default=Path('/usr/share/pacman/keyrings/archlinux.gpg'))
    a = p.parse_args()
    prepare(a.runtime_image.resolve(), a.image_sha256,
            *[x.resolve() for x in [a.sysroot, a.host_tools, a.cache, a.arch_keyring]])
