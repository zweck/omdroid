#!/usr/bin/env python3
"""Build the pinned PRoot fixes against the verified Termux dependency prefix."""
from __future__ import annotations

import hashlib
import json
import os
from pathlib import Path
import re
import shlex
import shutil
import subprocess
import tarfile
import tempfile
import urllib.request

ROOT = Path(__file__).resolve().parent


def sha(path):
    with Path(path).open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def build(prefix, cache, ndk, packages):
    """Replace only bin/proot and its loader; return their source provenance."""
    lock_path = ROOT / 'lock.json'
    lock = json.loads(lock_path.read_text())
    if lock['format'] != 1 or not re.fullmatch(r'[0-9a-f]{40}', lock['commit']):
        raise ValueError('Unsupported PRoot source lock')
    ndk = Path(ndk).resolve()
    properties = dict(tuple(part.strip() for part in line.split('=', 1))
                      for line in (ndk / 'source.properties').read_text().splitlines() if '=' in line)
    if properties.get('Pkg.Revision') != lock['ndk_version']:
        raise ValueError('PRoot requires NDK ' + lock['ndk_version'])
    dependencies = [p for p in packages if p['package'] in lock['dependencies']]
    if sorted(p['package'] for p in dependencies) != sorted(lock['dependencies']):
        raise ValueError('Missing locked PRoot build dependencies')
    base_proot = next((p for p in packages if p['package'] == 'proot'), None)
    if base_proot is None or base_proot['version'] != lock['upstream_version']:
        raise ValueError('Refresh the PRoot source lock when changing the base PRoot package')
    archive = Path(cache) / ('proot-' + lock['commit'] + '.tar.gz')
    if not archive.exists() or sha(archive) != lock['sha256']:
        partial = archive.with_suffix('.partial')
        with urllib.request.urlopen(lock['url'], timeout=120) as source, partial.open('wb') as target:
            shutil.copyfileobj(source, target)
        if sha(partial) != lock['sha256']:
            raise ValueError('PRoot source checksum mismatch')
        partial.replace(archive)
    for patch in lock['patches']:
        if sha(ROOT / patch['file']) != patch['sha256']:
            raise ValueError('PRoot patch checksum mismatch: ' + patch['file'])
    compiler = ndk / 'toolchains/llvm/prebuilt/linux-x86_64/bin'
    with tempfile.TemporaryDirectory(prefix='omdroid-proot-') as temporary:
        directory = Path(temporary)
        with tarfile.open(archive) as source:
            source.extractall(directory, filter='data')
        tree = directory / ('proot-' + lock['commit'])
        for patch in lock['patches']:
            subprocess.run(['git', 'apply', str(ROOT / patch['file'])], cwd=tree, check=True)
        prefix = Path(prefix).resolve()
        environment = os.environ.copy()
        # No host include/library/compiler settings or parent Git version may
        # change this Android build. Path maps keep artifacts independent of
        # the temporary build directory while retaining useful debug symbols.
        for name in ('CPATH', 'C_INCLUDE_PATH', 'CPLUS_INCLUDE_PATH', 'LIBRARY_PATH', 'MAKEFLAGS', 'MFLAGS'):
            environment.pop(name, None)
        environment.update({
            'SOURCE_DATE_EPOCH': str(lock['source_date_epoch']),
            'LC_ALL': 'C',
            'CPPFLAGS': shlex.join(['-DARG_MAX=131072', '-DVERSION="v' + lock['version'] + '"', '-I' + str(prefix / 'include')]),
            'CFLAGS': shlex.join(['-g', '-fno-omit-frame-pointer', '-ffile-prefix-map=' + str(directory) + '=/usr/src/proot',
                                  '-ffile-prefix-map=' + str(prefix) + '=/usr/src/termux-prefix',
                                  '-fdebug-compilation-dir=/usr/src/proot']),
            'LDFLAGS': shlex.join(['-L' + str(prefix / 'lib'), '-Wl,-z,max-page-size=16384', '-Wl,--build-id=sha1']),
            'LOADER_LDFLAGS': '-Wl,-z,max-page-size=16384',
        })
        command = ['make', '-j6', 'GIT=false',
                   'CC=' + shlex.quote(str(compiler / (lock['target'] + '-clang'))),
                   'STRIP=' + shlex.quote(str(compiler / 'llvm-strip')),
                   'OBJCOPY=' + shlex.quote(str(compiler / 'llvm-objcopy')),
                   'OBJDUMP=' + shlex.quote(str(compiler / 'llvm-objdump')),
                   'PROOT_WITH_LIBANDROID_SHMEM=true', 'HAS_LOADER_32BIT=',
                   'PROOT_UNBUNDLE_LOADER=/data/data/com.termux/files/usr/libexec/proot']
        subprocess.run(command, cwd=tree / 'src', env=environment, check=True)
        artifacts = {}
        for source_name, target_name in [('proot', 'bin/proot'), ('loader/loader', 'libexec/proot/loader')]:
            binary = tree / 'src' / source_name
            subprocess.run([str(compiler / 'llvm-strip'), '--strip-unneeded', str(binary)], check=True)
            target = prefix / target_name
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(binary, target)
            target.chmod(0o755)
            artifacts[target_name] = sha(target)
        # Keep the matching source license alongside existing package notices.
        notice = prefix / 'share/doc/proot/omdroid-source-COPYING'
        notice.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(tree / 'COPYING', notice)
    return {'lock_sha256': sha(lock_path), 'builder_sha256': sha(__file__), 'source': lock,
            'dependencies': dependencies, 'compiler_sha256': sha(compiler / 'clang'),
            'artifacts': artifacts}
