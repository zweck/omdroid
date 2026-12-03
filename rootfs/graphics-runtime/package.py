#!/usr/bin/env python3
"""Assemble a rebuilt graphics stage and derive its pacman ABI requirements.

Creates a reviewable payload, manifest and PKGBUILD in a new output directory.
Does not sign, install or replace the APK's previously validated inputs.
"""
import argparse
import hashlib
import importlib.util
import json
import posixpath
from pathlib import Path
import re
import shutil
import subprocess

HERE = Path(__file__).resolve().parent
CRITICAL = {
    'hyprland': 'opt/omarchy-android/hyprland/bin/Hyprland',
    'aquamarine': 'etc/phoshdroid/lib/libaquamarine.so.15',
    'titlebars': 'usr/lib/omarchy-hyprland-titlebars/titlebars.so',
    'cursor': 'etc/phoshdroid/bin/omdroid-text-focus-cursor.so',
    'mesa': 'opt/omarchy-android/mesa/root/usr/lib/libgallium-27.0.0-devel.so',
}


def digest(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def fields(path):
    return {block.splitlines()[0].strip('%'): block.splitlines()[1:]
            for block in path.read_text().strip().split('\n\n') if block.strip()}


def inspect_elf(path):
    with path.open('rb') as stream:
        header = stream.read(20)
    if header[:4] != b'\x7fELF':
        return None
    if header[4:6] != b'\x02\x01' or int.from_bytes(header[18:20], 'little') != 183:
        raise ValueError('Expected aarch64 ELF: ' + str(path))
    dynamic = subprocess.check_output(['readelf', '-dW', str(path)], text=True)
    return {'needed': re.findall(r'\(NEEDED\).*?\[(.*?)\]', dynamic),
            'soname': re.findall(r'\(SONAME\).*?\[(.*?)\]', dynamic)}


def configure_vulkan(stage):
    """Keep the session's ICD path valid after relocating Mesa under /opt."""
    mesa = stage / 'opt/omarchy-android/mesa'
    driver = mesa / 'root/usr/lib/libvulkan_freedreno.so'
    if not driver.is_file():
        raise ValueError('Missing bundled freedreno driver')
    manifest = json.loads((mesa / 'root/usr/share/vulkan/icd.d/freedreno_icd.aarch64.json').read_text())
    manifest['ICD']['library_path'] = '/' + driver.relative_to(stage).as_posix()
    target = mesa / 'freedreno_icd.json'
    target.write_text(json.dumps(manifest, indent=2) + '\n')
    return {'path': target.relative_to(stage).as_posix(), 'sha256': digest(target)}


def assemble(stages, sysroot, output, version, release):
    if not re.fullmatch(r'[0-9][A-Za-z0-9.+_]*', version) or release < 1:
        raise ValueError('Invalid package version/release')
    output.mkdir(parents=True, exist_ok=False)
    stage = output / 'payload'
    stage.mkdir()
    for source in stages:
        for path in sorted(source.rglob('*')):
            relative = path.relative_to(source)
            if relative.parts[0] not in {'opt', 'usr', 'etc'}:
                raise ValueError('Unexpected stage path: ' + str(relative))
            target = stage / relative
            if path.is_symlink():
                if target.is_symlink() and target.readlink() == path.readlink():
                    continue
                target.symlink_to(path.readlink())
            elif path.is_dir():
                target.mkdir(exist_ok=True)
            elif path.is_file():
                if target.exists() and digest(target) != digest(path):
                    raise ValueError('Conflicting stage file: ' + str(relative))
                shutil.copy2(path, target)
            else:
                raise ValueError('Unsupported stage member: ' + str(relative))
    vulkan_configuration = configure_vulkan(stage)
    # Installed absolute links name guest paths, e.g. /opt/.../Hyprland.
    # Resolve those inside the payload rather than against the build host.
    for link in stage.rglob('*'):
        if not link.is_symlink():
            continue
        current = link.relative_to(stage).as_posix()
        for _ in range(40):
            target = stage / current
            if not target.is_symlink():
                if not target.exists():
                    raise ValueError('Unresolved payload symlink: ' + str(link.relative_to(stage)))
                break
            name = target.readlink().as_posix()
            current = posixpath.normpath(name.lstrip('/') if name.startswith('/') else posixpath.join(posixpath.dirname(current), name))
            if current == '..' or current.startswith('../'):
                raise ValueError('Symlink escapes payload: ' + str(link.relative_to(stage)))
        else:
            raise ValueError('Payload symlink cycle: ' + str(link.relative_to(stage)))
    licenses = stage / 'usr/share/licenses/omdroid-graphics-runtime'
    for name in ['aquamarine-LICENSE', 'hyprland-LICENSE', 'titlebars-LICENSE', 'titlebars-LICENSE.MIT', 'mesa-license.rst']:
        if not (licenses / name).is_file():
            raise ValueError('Missing license: ' + name)
    artifacts, all_needed, internal = [], set(), set()
    for path in sorted(stage.rglob('*')):
        if path.is_symlink() or not path.is_file():
            continue
        elf = inspect_elf(path)
        if elf is not None:
            all_needed.update(elf['needed'])
            internal.update(elf['soname'])
            artifacts.append({'path': path.relative_to(stage).as_posix(), 'sha256': digest(path), **elf})
    for component, name in CRITICAL.items():
        if not any(record['path'] == name for record in artifacts):
            raise ValueError('Missing critical ELF: ' + component)
    owners = {}
    for desc in (sysroot / 'var/lib/pacman/local').glob('*/desc'):
        package = fields(desc)
        if package['NAME'] == ['omdroid-graphics-runtime']:
            continue
        for name in fields(desc.with_name('files')).get('FILES', []):
            if name.startswith('usr/lib/') and not name.endswith('/'):
                owners[name] = package
    proof = []
    for soname in sorted(all_needed - internal):
        owner = owners.get('usr/lib/' + soname)
        if owner is None:
            raise ValueError('Missing package owner for ELF dependency: ' + soname)
        name, package_version = owner['NAME'][0], owner['VERSION'][0]
        dependency = next((provide for provide in owner.get('PROVIDES', [])
            if (match := re.fullmatch(r'(.+\.so)=([^-]+)-64', provide))
            and soname == match[1] + '.' + match[2]), None)
        reason = 'official SONAME dependency'
        if dependency is None:
            dependency = name + ('>=' if name == 'glibc' else '=') + package_version
            reason = 'glibc backward-compatible ABI' if name == 'glibc' else 'no official SONAME provider; rebuild/revalidate with package changes'
        proof.append(dict(soname=soname, package=name, version=package_version, dependency=dependency, reason=reason))
    source = json.loads((HERE / 'sources.json').read_text())
    titlebars_version = source['components']['titlebars']['version']
    if not re.fullmatch(r'[0-9][A-Za-z0-9.+_]*', titlebars_version):
        raise ValueError('Invalid titlebars provider version')
    manifest = dict(format=1, source=source, artifacts=artifacts, dependencies=proof,
                    configurations=[vulkan_configuration])
    metadata = stage / 'usr/share/omdroid'
    metadata.mkdir(parents=True, exist_ok=True)
    (metadata / 'graphics-runtime.json').write_text(json.dumps(manifest, indent=2) + '\n')
    (output / 'abi-dependencies.json').write_text(json.dumps(proof, indent=2) + '\n')
    spec = importlib.util.spec_from_file_location('archive', HERE.parent / 'package-bootstrap.py')
    archive = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(archive)
    payload = output / 'omdroid-graphics-runtime.tar.gz'
    archive.archive_tree(stage, payload)
    recipe = f"""# Generated from a reviewed source build; sign and test before distribution.
pkgname=omdroid-graphics-runtime
pkgver={version}
pkgrel={release}
pkgdesc='Omdroid Android graphics runtime with explicit ABI requirements'
arch=('aarch64')
url='https://github.com/zweck/omdroid'
license=('BSD-3-Clause' 'MIT')
options=('!strip' '!debug')
provides=('omarchy-hyprland-titlebars={titlebars_version}')
conflicts=('omarchy-hyprland-titlebars')
"""
    recipe += 'depends=(\n' + ''.join("  '" + d + "'\n" for d in sorted({p['dependency'] for p in proof})) + ')\n'
    recipe += "source=('omdroid-graphics-runtime.tar.gz')\nsha256sums=('" + digest(payload) + "')\n"
    recipe += 'package() {\n  cp -a opt etc usr "$pkgdir/"\n}\n'
    (output / 'PKGBUILD').write_text(recipe)
    shutil.copy2(HERE / 'makepkg-aarch64.conf', output / 'makepkg-aarch64.conf')
    (output / 'payload.json').write_text(json.dumps(dict(format=1, sha256=digest(payload), bytes=payload.stat().st_size,
        graphics_manifest_sha256=digest(metadata / 'graphics-runtime.json'), build_inputs=manifest), indent=2) + '\n')
    print(f'{len(artifacts)} ARM ELFs; {len({p["dependency"] for p in proof})} dependency constraints; {payload}')


if __name__ == '__main__':
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--stage', type=Path, action='append', required=True)
    p.add_argument('--sysroot', type=Path, required=True)
    p.add_argument('--output', type=Path, required=True)
    p.add_argument('--version', required=True)
    p.add_argument('--release', type=int, default=1)
    a = p.parse_args()
    assemble([path.resolve() for path in a.stage], a.sysroot.resolve(), a.output.resolve(), a.version, a.release)
