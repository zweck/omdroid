#!/usr/bin/env python3
"""Cross-build the pinned Android graphics sources in a disposable ARM sysroot.

The sysroot must contain the locked guest libraries and listed build dependencies.
It is a build directory, never an installed Android guest. See README.md.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shlex
import shutil
import subprocess
import tarfile
import urllib.request

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[1]


def digest(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def run(args, **kwargs):
    print(shlex.join(map(str, args)), flush=True)
    subprocess.run(list(map(str, args)), check=True, **kwargs)


def prepare(component, record, sources, cache):
    target = sources / component
    stamp = target / '.omdroid-source.json'
    expected = hashlib.sha256(json.dumps(record, sort_keys=True).encode()).hexdigest()
    if target.exists():
        if not stamp.is_file() or json.loads(stamp.read_text()).get('spec_sha256') != expected:
            raise RuntimeError('Use a new source directory: ' + str(target))
        return target
    for key in ['patch', 'git_bundle']:
        if key in record and digest(HERE / record[key]) != record[key + '_sha256']:
            raise RuntimeError('Source input checksum mismatch: ' + key)
    target.mkdir(parents=True)
    if component == 'hyprland':
        run(['git', 'init', target])
        run(['git', '-C', target, 'fetch', '--depth=1', record['source_url'], record['upstream_sha']])
        run(['git', '-C', target, 'bundle', 'verify', HERE / record['git_bundle']])
        run(['git', '-C', target, 'fetch', HERE / record['git_bundle'], 'HEAD'])
        run(['git', '-C', target, 'checkout', '--detach', record['patched_sha']])
    else:
        filename = record.get('archive', 'mesa-' + record.get('sha', '') + '.tar.gz')
        archive = cache / filename
        checksum = record.get('archive_sha256', record.get('sha256'))
        if not archive.is_file():
            partial = archive.with_suffix(archive.suffix + '.partial')
            with urllib.request.urlopen(record.get('source_url', record.get('url')), timeout=120) as stream, partial.open('wb') as output:
                shutil.copyfileobj(stream, output)
            if digest(partial) != checksum:
                raise RuntimeError('Archive checksum mismatch: ' + filename)
            partial.replace(archive)
        if digest(archive) != checksum:
            raise RuntimeError('Archive checksum mismatch: ' + filename)
        with tarfile.open(archive) as tar:
            members = tar.getmembers()
            prefixes = {Path(x.name).parts[0] for x in members if Path(x.name).parts}
            if len(prefixes) != 1:
                raise RuntimeError('Expected one archive source root')
            unpack = sources / ('.unpack-' + component)
            unpack.mkdir()
            tar.extractall(unpack, filter='data')
            for child in (unpack / prefixes.pop()).iterdir():
                shutil.move(child, target / child.name)
            shutil.rmtree(unpack)
        if 'patch' in record:
            run(['git', 'apply', HERE / record['patch']], cwd=target)
    stamp.write_text(json.dumps({'spec_sha256': expected}, indent=2) + '\n')
    return target


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--sysroot', type=Path, required=True, help='Disposable writable ARM build root')
    parser.add_argument('--host-tools', type=Path, required=True, help='Extracted host build tools prefix (contains usr/bin, usr/lib)')
    parser.add_argument('--work', type=Path, required=True)
    parser.add_argument('--cache', type=Path, required=True)
    parser.add_argument('--component', choices=['aquamarine', 'hyprland', 'titlebars', 'cursor', 'mesa', 'all'], default='all')
    parser.add_argument('--jobs', type=int, default=4)
    parser.add_argument('--prepare-only', action='store_true')
    args = parser.parse_args()
    if args.jobs < 1:
        parser.error('--jobs must be positive')
    sysroot, host, work, cache = [p.resolve() for p in (args.sysroot, args.host_tools, args.work, args.cache)]
    if sysroot == Path('/') or not (sysroot / 'usr/include/stdio.h').is_file() or not (sysroot / 'usr/bin/llvm-config').is_file():
        parser.error('Expected the prepared disposable ARM development sysroot')
    work.mkdir(parents=True, exist_ok=True)
    cache.mkdir(parents=True, exist_ok=True)
    sources, stage = work / 'sources', work / 'stage'
    sources.mkdir(exist_ok=True)
    stage.mkdir(exist_ok=True)
    specs = json.loads((HERE / 'sources.json').read_text())['components']
    components = ['aquamarine', 'hyprland', 'titlebars', 'cursor', 'mesa'] if args.component == 'all' else [args.component]
    trees = {name: prepare(name, specs[name], sources, cache) for name in components if name != 'cursor'}
    if 'hyprland' in trees:
        # Git archives omit submodules. The recorded parent commit pins udis86
        # and Tracy; never resolve their moving default branches here.
        run(['git', '-C', trees['hyprland'], 'submodule', 'update', '--init', '--recursive'])
    if args.prepare_only:
        return
    env = os.environ.copy()
    wrappers = work / 'wrappers'
    wrappers.mkdir(exist_ok=True)
    # Host-side generators execute ARM versions through QEMU where necessary.
    for name in ['hyprwayland-scanner', 'llvm-config']:
        wrapper = wrappers / name
        body = '#!/usr/bin/env python3\nimport subprocess,sys\n'
        body += 'command=' + repr(['/usr/bin/qemu-aarch64-static', '-L', str(sysroot), str(sysroot / 'usr/bin' / name)]) + '\n'
        body += 'r=subprocess.run(command+sys.argv[1:],capture_output=True,text=True)\n'
        body += 'text=r.stdout\n'
        if name == 'llvm-config':
            body += 'text=text.replace(' + repr('-I' + str(sysroot / 'usr/include') + ' ') + ', "")\n'
        body += 'sys.stdout.write(text);sys.stderr.write(r.stderr);sys.exit(r.returncode)\n'
        wrapper.write_text(body)
        wrapper.chmod(0o755)
    env.update(PATH=f'{wrappers}:{host}/usr/bin:' + env['PATH'], LD_LIBRARY_PATH=str(host / 'usr/lib'),
               QEMU_LD_PREFIX=str(sysroot), PKG_CONFIG_SYSROOT_DIR=str(sysroot),
               PKG_CONFIG_LIBDIR=':'.join(str(sysroot / p) for p in ['opt/omarchy-android/hyprland/share/pkgconfig', 'opt/omarchy-android/aquamarine/lib/pkgconfig', 'usr/lib/pkgconfig', 'usr/share/pkgconfig']),
               PYTHONPATH=':'.join(map(str, sorted((host / 'usr/lib').glob('python*/site-packages')) + sorted((sysroot / 'usr/lib').glob('python*/site-packages')))))
    # Diagnostics and assert strings must not embed the builder's home path.
    # Clang uses the last matching map: broad home first, specific roots last.
    path_maps = [(Path.home(), '/usr/src/builder'), (REPO, '/usr/src/omdroid'),
                 (work, '/usr/src/omdroid-build'), (host, '/usr/src/toolchain'),
                 (sysroot, '')]
    path_flags = [f'-f{kind}-prefix-map={path}={mapped}'
                  for path, mapped in path_maps for kind in ['file', 'macro']]
    toolchain = work / 'arm.cmake'
    def cmake_string(s):
        return '"' + str(s).replace('\\', '\\\\').replace('"', '\\"') + '"'
    values = dict(CMAKE_SYSTEM_NAME='Linux', CMAKE_SYSTEM_PROCESSOR='aarch64', CMAKE_SYSROOT=sysroot,
                  CMAKE_C_COMPILER='/usr/bin/clang', CMAKE_CXX_COMPILER='/usr/bin/clang++',
                  CMAKE_C_COMPILER_TARGET='aarch64-unknown-linux-gnu', CMAKE_CXX_COMPILER_TARGET='aarch64-unknown-linux-gnu',
                  CMAKE_C_COMPILER_EXTERNAL_TOOLCHAIN=sysroot / 'usr', CMAKE_CXX_COMPILER_EXTERNAL_TOOLCHAIN=sysroot / 'usr',
                  CMAKE_FIND_ROOT_PATH=sysroot, CMAKE_FIND_ROOT_PATH_MODE_PROGRAM='NEVER',
                  CMAKE_FIND_ROOT_PATH_MODE_LIBRARY='ONLY', CMAKE_FIND_ROOT_PATH_MODE_INCLUDE='ONLY', CMAKE_FIND_ROOT_PATH_MODE_PACKAGE='ONLY',
                  CMAKE_CROSSCOMPILING_EMULATOR=f'/usr/bin/qemu-aarch64-static;-L;{sysroot}')
    for language in ['C', 'CXX']:
        values[f'CMAKE_{language}_FLAGS_INIT'] = shlex.join(path_flags)
    for kind in ['EXE', 'SHARED', 'MODULE']:
        values[f'CMAKE_{kind}_LINKER_FLAGS_INIT'] = '-fuse-ld=' + str(host / 'usr/bin/ld.lld')
    toolchain.write_text(''.join(f'set({key} {cmake_string(value)})\n' for key, value in values.items()))
    for name in components:
        build = work / 'build' / name
        if name in ['aquamarine', 'hyprland', 'titlebars']:
            prefix = '/opt/omarchy-android/' + name if name != 'titlebars' else '/usr'
            command = ['cmake', '-S', trees[name], '-B', build, '-G', 'Ninja', '-DCMAKE_BUILD_TYPE=Release',
                       '-DCMAKE_TOOLCHAIN_FILE=' + str(toolchain), '-DCMAKE_INSTALL_PREFIX=' + prefix,
                       '-DCMAKE_C_FLAGS=' + shlex.join(path_flags),
                       '-DCMAKE_CXX_FLAGS=' + shlex.join(path_flags)]
            if name == 'hyprland':
                command += ['-DCMAKE_PREFIX_PATH=' + str(sysroot / 'opt/omarchy-android/aquamarine')]
            run(command, env=env)
            run(['cmake', '--build', build, '-j', args.jobs], env=env)
            run(['cmake', '--install', build], env=env | {'DESTDIR': str(stage)})
            if name in ['aquamarine', 'hyprland']:
                run(['cmake', '--install', build], env=env | {'DESTDIR': str(sysroot)})
            if name == 'aquamarine':
                output = stage / 'etc/phoshdroid/lib/libaquamarine.so.15'
                output.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(stage / 'opt/omarchy-android/aquamarine/lib/libaquamarine.so.0.16.0', output)
        elif name == 'cursor':
            build.mkdir(parents=True, exist_ok=True)
            source = REPO / 'rootfs/text-focus-cursor'
            compiler = ['/usr/bin/clang++', '--target=aarch64-unknown-linux-gnu', '--sysroot=' + str(sysroot),
                        '--gcc-toolchain=' + str(sysroot / 'usr'), '-std=c++26', '-O2', '-fPIC', '-Wall', '-Wextra'] + path_flags
            def pkg(*arguments):
                return shlex.split(subprocess.check_output(['pkgconf', *arguments], env=env, text=True))
            run(compiler + ['-Werror', '-c', source / 'cursor_focus_core.cpp', '-o', build / 'core.o'], env=env)
            run(compiler + ['-Werror'] + pkg('--cflags', 'xcb', 'xcb-xfixes') + ['-c', source / 'xfixes_watcher.cpp', '-o', build / 'xfixes.o'], env=env)
            run(compiler + pkg('--cflags', 'hyprland') + ['-c', source / 'omdroid-text-focus-cursor.cpp', '-o', build / 'plugin.o'], env=env)
            output = stage / 'etc/phoshdroid/bin/omdroid-text-focus-cursor.so'
            output.parent.mkdir(parents=True, exist_ok=True)
            run(compiler + ['--ld-path=' + str(host / 'usr/bin/ld.lld'), '-shared', '-o', output,
                           build / 'core.o', build / 'xfixes.o', build / 'plugin.o'] + pkg('--libs', 'xcb', 'xcb-xfixes') + ['-lpthread'], env=env)
            run(compiler + ['--ld-path=' + str(host / 'usr/bin/ld.lld'), '-Werror', '-rdynamic', '-o', build / 'selftest',
                           source / 'selftest.cpp', source / 'cursor_focus_core.cpp', '-ldl'], env=env)
            qemu = ['/usr/bin/qemu-aarch64-static', '-L', sysroot, '-E', 'LD_LIBRARY_PATH=' + str(sysroot / 'usr/lib')]
            run(qemu + [build / 'selftest', '--self-test'], env=env)
            # Current Hyprland includes dependency ABI versions in the hash;
            # comparing only the compositor Git commit rejects a valid plugin.
            version = (sysroot / 'opt/omarchy-android/hyprland/include/hyprland/src/version.h').read_text()
            definitions = dict(re.findall(r'^#define\s+(\w+)\s+"([^"]*)"', version, re.MULTILINE))
            expected_abi = definitions['GIT_COMMIT_HASH']
            if expected_abi != specs['hyprland']['patched_sha']:
                raise RuntimeError('Build sysroot has different compositor headers')
            for suffix, key in [('aq', 'AQUAMARINE'), ('hu', 'HYPRUTILS'), ('hg', 'HYPRGRAPHICS'), ('hc', 'HYPRCURSOR'), ('hlg', 'HYPRLANG')]:
                expected_abi += '_' + suffix + '_' + definitions[key + '_VERSION'].rsplit('.', 1)[0]
            run(qemu + [build / 'selftest', '--probe-plugin', output, expected_abi], env=env)
        else:
            cross = work / 'arm-meson.ini'
            flags = ['--target=aarch64-unknown-linux-gnu', '--sysroot=' + str(sysroot), '--gcc-toolchain=' + str(sysroot / 'usr')] + path_flags
            cross.write_text('[binaries]\nc = \'/usr/bin/clang\'\ncpp = \'/usr/bin/clang++\'\nar = \'/usr/bin/llvm-ar\'\nstrip = \'/usr/bin/llvm-strip\'\npkg-config = \'/usr/bin/pkgconf\'\n'
                + 'llvm-config = ' + repr(str(wrappers / 'llvm-config')) + '\nexe_wrapper = ' + repr(['/usr/bin/qemu-aarch64-static', '-L', str(sysroot)])
                + '\n[host_machine]\nsystem = \'linux\'\ncpu_family = \'aarch64\'\ncpu = \'aarch64\'\nendian = \'little\'\n[properties]\nneeds_exe_wrapper = true\nsys_root = ' + repr(str(sysroot))
                + '\npkg_config_libdir = ' + repr([str(sysroot / 'usr/lib/pkgconfig'), str(sysroot / 'usr/share/pkgconfig')])
                + '\n[built-in options]\nc_args = ' + repr(flags) + '\ncpp_args = ' + repr(flags)
                + '\nc_link_args = ' + repr(flags + ['-fuse-ld=' + str(host / 'usr/bin/ld.lld')])
                + '\ncpp_link_args = ' + repr(flags + ['-fuse-ld=' + str(host / 'usr/bin/ld.lld')]) + '\n')
            options = ['buildtype=release', 'prefix=/usr', 'libdir=lib', 'platforms=x11,wayland',
                       'gallium-drivers=freedreno,zink,virgl,llvmpipe', 'gallium-va=disabled', 'gallium-mediafoundation=disabled',
                       'vulkan-drivers=freedreno', 'vulkan-layers=', 'egl=enabled', 'gles2=enabled', 'gles1=disabled',
                       'glvnd=enabled', 'glx=dri', 'libunwind=disabled', 'intel-rt=disabled', 'microsoft-clc=disabled',
                       'valgrind=disabled', 'freedreno-kmds=kgsl']
            command = ['meson', 'setup', build, trees['mesa'], '--cross-file', cross] + ['-D' + x for x in options]
            if (build / 'build.ninja').exists():
                command += ['--reconfigure']
            run(command, env=env)
            run(['meson', 'compile', '-C', build, '-j', args.jobs], env=env)
            run(['meson', 'install', '-C', build, '--no-rebuild', '--destdir', stage / 'opt/omarchy-android/mesa/root'], env=env)
    licenses = stage / 'usr/share/licenses/omdroid-graphics-runtime'
    licenses.mkdir(parents=True, exist_ok=True)
    for name, tree in trees.items():
        for filename in (['docs/license.rst'] if name == 'mesa' else ['LICENSE', 'LICENSE.MIT'] if name == 'titlebars' else ['LICENSE']):
            shutil.copy2(tree / filename, licenses / (name + '-' + Path(filename).name))
    (work / ('build-record-' + args.component + '.json')).write_text(json.dumps({'components': components, 'source_specs': specs,
        'sysroot': str(sysroot), 'stage': str(stage), 'compiler': subprocess.check_output(['/usr/bin/clang++', '--version'], text=True)}, indent=2) + '\n')


if __name__ == '__main__':
    main()
