#!/usr/bin/env python3
"""Bundle verified migration metadata, public trust material and graphics.

Official application packages stay in the signed repositories and are fetched
by the staged guest's complete pacman transaction. Nothing is installed here.
"""
import argparse
import hashlib
import importlib.util
import json
from pathlib import Path
import re
import shutil
import subprocess
import tarfile
import tempfile

from plan import runtime_target_id

HERE = Path(__file__).resolve().parent
ROOTFS = HERE.parent


def load(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def bundle(cache, output, graphics, key, fingerprint):
    upgrade = load('guest_upgrade', ROOTFS / 'upgrade-guest.py')
    archive = load('guest_archive', ROOTFS / 'package-bootstrap.py')
    if not re.fullmatch('[0-9A-F]{40}', fingerprint):
        raise ValueError('An explicit public-key fingerprint is required')
    if output.exists():
        raise ValueError('Use a new bundle output directory')
    signature = graphics.with_name(graphics.name + '.sig')
    if not signature.is_file():
        raise ValueError('The graphics detached signature is required')
    metadata = subprocess.check_output(['bsdtar', '-xOf', str(graphics), '.PKGINFO'], text=True)
    fields = dict(line.split(' = ', 1) for line in metadata.splitlines() if ' = ' in line)
    if fields.get('pkgname') != 'omdroid-graphics-runtime' or fields.get('arch') != 'aarch64':
        raise ValueError('Wrong graphics package identity')
    requirements = dict(line.split('=', 1) for line in
        (ROOTFS.parent / 'app/src/main/assets/guest-runtime.properties').read_text().splitlines() if '=' in line)
    graphics_manifest = subprocess.check_output(['bsdtar', '-xOf', str(graphics), 'usr/share/omdroid/graphics-runtime.json'])
    if fields['pkgver'] != requirements['graphics_version'] or hashlib.sha256(graphics_manifest).hexdigest() != requirements['graphics_manifest_sha256']:
        raise ValueError('Graphics package does not match the APK requirement')
    target_id = runtime_target_id(json.loads((ROOTFS / 'guest-packages.lock.json').read_text()),
                                  fields['pkgver'], requirements['graphics_manifest_sha256'])
    if requirements.get('target_id') != target_id:
        raise ValueError('Package target does not match the APK requirement; regenerate the image requirement')
    with tempfile.TemporaryDirectory(prefix='omdroid-update-key-') as temporary:
        home = Path(temporary)
        listing = subprocess.check_output(['gpg', '--homedir', str(home), '--batch', '--with-colons', '--show-keys', str(key)], text=True)
        fingerprints = [line.split(':')[9] for line in listing.splitlines() if line.startswith('fpr:')]
        if not fingerprints or fingerprints[0] != fingerprint or '\nsec:' in '\n' + listing:
            raise ValueError('Public signing-key fingerprint mismatch')
        keyring = home / 'public.gpg'
        subprocess.run(['gpg', '--homedir', str(home), '--batch', '--yes', '--output', str(keyring), '--dearmor', str(key)], check=True)
        subprocess.run(['gpgv', '--homedir', str(home), '--keyring', str(keyring), str(signature), str(graphics)], check=True)
    lock = json.loads((ROOTFS / 'guest-packages.lock.json').read_text())
    keyrings = [p for p in lock['packages'] if p['name'] in {'archlinuxarm-keyring', 'omarchy-keyring'}]
    if len(keyrings) != 2:
        raise ValueError('Both official keyring packages must be locked')
    upgrade.fetch_packages({'repositories': lock['repositories'], 'packages': keyrings}, cache)
    output.mkdir(parents=True)
    stage = output / 'inputs'
    stage.mkdir()
    (stage / 'repositories').mkdir()
    (stage / 'keyrings').mkdir()
    repository = stage / 'graphics'
    repository.mkdir()
    shutil.copy2(ROOTFS / 'guest-packages.lock.json', stage / 'guest-packages.lock.json')
    for name in ['plan.py', 'upgrade.py', 'user_elf.py', 'desktop_defaults.py',
                 'browser_defaults.py', 'browser_frames.py', 'gtk_defaults.py', 'legacy-files.json']:
        shutil.copy2(HERE / name, stage / name)
    shutil.copy2(key, stage / 'graphics-key.asc')
    for name in lock['repositories']:
        shutil.copy2(cache / 'repositories' / (name + '.db'), stage / 'repositories' / (name + '.db'))
    for package in keyrings:
        for suffix in ['', '.sig']:
            shutil.copy2(cache / (package['filename'] + suffix), stage / 'keyrings' / (package['filename'] + suffix))
    shutil.copy2(graphics, repository / graphics.name)
    shutil.copy2(signature, repository / signature.name)
    subprocess.run(['repo-add', '--include-sigs', str(repository / 'omdroid-runtime.db.tar.gz'), str(repository / graphics.name)], check=True)
    # repo-add timestamps its archive members at invocation time. Normalize
    # these generated databases so identical inputs retain the same cohort.
    for database in repository.glob('*.tar.gz'):
        with tempfile.TemporaryDirectory(prefix='omdroid-update-db-') as temporary:
            tree = Path(temporary)
            with tarfile.open(database) as tar:
                tar.extractall(tree, filter='data')
            archive.archive_tree(tree, database)
    descriptor = {'format': 1, 'target_id': target_id, 'graphics_package': graphics.name, 'graphics_version': fields['pkgver'],
        'graphics_fingerprint': fingerprint, 'graphics_manifest_sha256': requirements['graphics_manifest_sha256'],
        'target_frozen_utc': lock['target_frozen_utc'],
        'files': {p.relative_to(stage).as_posix(): upgrade.sha256(p)
                  for p in sorted(stage.rglob('*')) if p.is_file() and not p.is_symlink()},
        'links': {p.relative_to(stage).as_posix(): str(p.readlink())
                  for p in sorted(stage.rglob('*')) if p.is_symlink()}}
    canonical = json.dumps(descriptor, sort_keys=True, separators=(',', ':')).encode()
    cohort = hashlib.sha256(canonical).hexdigest()
    descriptor['cohort'] = cohort
    (stage / 'manifest.json').write_text(json.dumps(descriptor, indent=2) + '\n')
    archive.archive_tree(stage, output / 'guest-update.bin')
    (output / 'guest-update.properties').write_text('format=1\ncohort=' + cohort +
        '\nsha256=' + upgrade.sha256(output / 'guest-update.bin') +
        '\nbytes=' + str((output / 'guest-update.bin').stat().st_size) +
        '\nexpanded_bytes=' + str(sum(p.stat().st_size for p in stage.rglob('*') if p.is_file() and not p.is_symlink())) + '\n')
    print('Verified migration inputs bundled:', output / 'guest-update.bin', flush=True)


if __name__ == '__main__':
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--cache', type=Path, required=True)
    p.add_argument('--output', type=Path, required=True)
    p.add_argument('--graphics-package', type=Path, required=True)
    p.add_argument('--graphics-key', type=Path, required=True)
    p.add_argument('--graphics-fingerprint', required=True)
    a = p.parse_args()
    bundle(a.cache.resolve(), a.output.resolve(), a.graphics_package.resolve(), a.graphics_key.resolve(), a.graphics_fingerprint.upper())
