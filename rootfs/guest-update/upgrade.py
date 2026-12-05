#!/usr/bin/env python3
"""Upgrade a stopped, unpublished guest clone through a signed transaction.

The host must create /var/lib/omdroid/update-stage.json on that clone and set
OMDROID_GUEST_UPDATE to the verified bundle cohort. This script never publishes
an active root. The host verifies the result before doing that separately.
"""
import argparse
import ctypes
import fnmatch
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import re
import shutil
import stat
import subprocess
import tarfile
import time

from plan import choose_file_manager, merge_repositories, runtime_target_id, provider_replacements
import user_elf
from desktop_defaults import folio_defaults
from gtk_defaults import apply as gtk_defaults
from browser_defaults import apply as browser_defaults


def digest(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def run(command, capture=False, check=True):
    print('+ ' + ' '.join(command), flush=True)
    return subprocess.run(command, text=True, capture_output=capture, check=check)


def verify_inputs(inputs, cohort):
    manifest = json.loads((inputs / 'manifest.json').read_text())
    recorded = manifest.pop('cohort')
    actual = hashlib.sha256(json.dumps(manifest, sort_keys=True, separators=(',', ':')).encode()).hexdigest()
    if manifest.get('format') != 1 or actual != recorded or recorded != cohort:
        raise ValueError('Migration bundle identity mismatch')
    for collection in ['files', 'links']:
        for name, expected in manifest[collection].items():
            parts = PurePosixPath(name)
            if parts.is_absolute() or '..' in parts.parts:
                raise ValueError('Invalid bundle path')
            path = inputs / name
            if collection == 'files':
                if path.is_symlink() or not path.is_file() or digest(path) != expected:
                    raise ValueError('Migration input checksum mismatch: ' + name)
            elif not path.is_symlink() or str(path.readlink()) != expected:
                raise ValueError('Migration input link mismatch: ' + name)
    return manifest


def inventory():
    output = run(['pacman', '-Q'], capture=True).stdout
    return dict(line.split(' ', 1) for line in output.splitlines())


def package_owners(database=Path('/var/lib/pacman/local')):
    owned = set()
    for file in database.glob('*/files'):
        fields = {block.splitlines()[0]: block.splitlines()[1:]
                  for block in file.read_text().strip().split('\n\n') if block.strip()}
        owned.update(fields.get('%FILES%', []))
    return owned


def protected_targets(config, inputs, versions, before):
    """Never let explicit package targets override a user's IgnorePkg/Group."""
    def option(name):
        return run(['pacman-conf', '--config', str(config), name], capture=True).stdout.split()

    patterns, ignored_groups = option('IgnorePkg'), set(option('IgnoreGroup'))
    groups = {}
    if ignored_groups:
        for database in (inputs / 'repositories').glob('*.db'):
            with tarfile.open(database) as archive:
                for member in archive:
                    if not member.name.endswith('/desc'):
                        continue
                    body = archive.extractfile(member).read().decode()
                    fields = {block.splitlines()[0]: block.splitlines()[1:]
                              for block in body.strip().split('\n\n')}
                    name = fields['%NAME%'][0]
                    groups.setdefault(name, set()).update(fields.get('%GROUPS%', []))
    protected = {name for name in versions if any(fnmatch.fnmatchcase(name, p) for p in patterns)
                 or ignored_groups.intersection(groups.get(name, set()))}
    incompatible = sorted(name for name in protected if before.get(name) != versions[name])
    if incompatible:
        raise ValueError('User package pins require a separate migration plan: ' + ', '.join(incompatible))
    return protected


def replace_database(sync, state, source, name):
    # A signature for the previous database must not be paired with the newly
    # checksum-verified snapshot. Keep both old files for inspection/rollback.
    for suffix in ['.db', '.db.sig']:
        old = sync / (name + suffix)
        if os.path.lexists(old):
            old.rename(state / (name + suffix + '.before'))
    shutil.copyfile(source, sync / (name + '.db'))


def check_signature_policy(config):
    """Includes must not silently weaken the generated transaction policy."""
    base = ['pacman-conf', '--config', str(config)]
    repositories = run(base + ['--repo-list'], capture=True).stdout.splitlines()
    for name in [None] + repositories:
        command = base + (['--repo', name] if name else []) + ['SigLevel']
        values = set(run(command, capture=True).stdout.split())
        if not {'PackageRequired', 'PackageTrustedOnly'}.issubset(values) or values.intersection({'PackageNever', 'PackageOptional', 'PackageTrustAll'}):
            raise ValueError('Package signature policy was overridden: ' + (name or 'options'))


def retire_legacy_files(root, legacy, owners, move_unowned):
    for name, expected in legacy['retired_unowned_files'].items():
        parts = PurePosixPath(name)
        if parts.is_absolute() or '..' in parts.parts:
            raise ValueError('Invalid legacy payload path')
        path = root / name
        if name not in owners and os.path.lexists(path):
            if path.is_symlink() or not path.is_file() or digest(path) != expected:
                raise ValueError('Customized legacy runtime requires a separate migration plan: ' + name)
            move_unowned(name)


def package_caches(config, staging):
    # Image packaging may omit empty cache directories. Pacman's explicit
    # --cachedir rejects those paths, so reuse only directories that exist.
    configured = run(['pacman-conf', '--config', str(config), 'CacheDir'], capture=True).stdout.splitlines()
    return [str(staging)] + [directory for directory in configured if Path(directory).is_dir()]


def graphics_directory_modes(package, root=Path('/')):
    """Record inherited modes; pacman intentionally preserves existing dirs."""
    modes = {}
    with tarfile.open(package) as archive:
        for member in archive:
            name = PurePosixPath(member.name)
            if name.is_absolute() or '..' in name.parts:
                raise ValueError('Invalid graphics package path')
            path = root / name
            if member.isdir() and not path.is_symlink() and path.is_dir():
                modes['/' + name.as_posix()] = stat.S_IMODE(path.stat().st_mode)
    return modes


def refresh_unchanged_graphics(pacman, installed_version, locked_version):
    # --needed skips an unchanged graphics version, including file metadata
    # altered by Android extraction/overlay sync. Restore the signed package
    # on this unpublished clone before the strict integrity check. A changed
    # version already participates in the full dependency transaction above.
    if installed_version == locked_version:
        run(pacman + ['-S', '--noconfirm', '--', 'omdroid-graphics-runtime'])


def validate_graphics(package, before_modes, root=Path('/')):
    """Verify signed payload bytes; permit only proven inherited dir modes."""
    checked = run(['pacman', '-Qkk', 'omdroid-graphics-runtime'], capture=True, check=False)
    print(checked.stdout + checked.stderr, end='', flush=True)
    inherited = {}
    for line in checked.stderr.splitlines():
        warning = re.fullmatch(r'warning: omdroid-graphics-runtime: (/.*) \(Permissions mismatch\)', line)
        if warning is None:
            raise ValueError('Unexpected graphics integrity diagnostic: ' + line)
        name = warning[1]
        path = root / name.lstrip('/')
        mode = stat.S_IMODE(path.stat().st_mode)
        if path.is_symlink() or not path.is_dir() or before_modes.get(name) != mode or mode & 0o500 != 0o500:
            raise ValueError('Graphics integrity changed beyond an inherited directory mode: ' + name)
        inherited[name] = mode
    summary = re.fullmatch(r'omdroid-graphics-runtime: (\d+) total files, (\d+) altered files\s*', checked.stdout)
    if checked.returncode not in {0, 1} or summary is None or int(summary[2]) != len(inherited):
        raise ValueError('Graphics package integrity check failed')
    hashes, hardlinks = {}, []
    counts = {'files': 0, 'symlinks': 0, 'directories': 0, 'hardlinks': 0}
    with tarfile.open(package, 'r|*') as archive:
        for member in archive:
            if member.name in {'.PKGINFO', '.BUILDINFO', '.MTREE', '.INSTALL'}:
                continue
            name = PurePosixPath(member.name)
            if name.is_absolute() or '..' in name.parts or not name.parts or name.parts[0] not in {'etc', 'opt', 'usr'}:
                raise ValueError('Invalid graphics payload member: ' + member.name)
            path = root / name
            if member.isdir():
                if path.is_symlink() or not path.is_dir():
                    raise ValueError('Graphics directory mismatch: ' + str(name))
                counts['directories'] += 1
            elif member.issym():
                if not path.is_symlink() or str(path.readlink()) != member.linkname:
                    raise ValueError('Graphics symlink mismatch: ' + str(name))
                counts['symlinks'] += 1
            elif member.isfile():
                with archive.extractfile(member) as stream:
                    expected = hashlib.file_digest(stream, 'sha256').hexdigest()
                if path.is_symlink() or not path.is_file() or digest(path) != expected:
                    raise ValueError('Graphics content mismatch: ' + str(name))
                hashes[name.as_posix()] = expected
                counts['files'] += 1
            elif member.islnk():
                hardlinks.append((path, member.linkname))
            else:
                raise ValueError('Unsupported graphics payload member: ' + str(name))
    for path, target in hardlinks:
        if target not in hashes or not path.is_file() or digest(path) != hashes[target]:
            raise ValueError('Graphics hardlink content mismatch: ' + str(path))
        counts['hardlinks'] += 1
    if sum(counts.values()) != int(summary[1]):
        raise ValueError('Graphics package member count mismatch')
    return {'contents_match_signed_archive': True, 'checked': counts, 'inherited_directory_modes': inherited}


def report_progress(state, stage):
    """Publish a small stage record atomically; it never signals validation."""
    if stage not in {'checking_packages', 'downloading', 'installing', 'verifying', 'settings'}:
        raise ValueError('Unknown update stage')
    temporary = state / 'progress.properties.new'
    temporary.write_text('format=1\nstage=' + stage + '\n')
    temporary.replace(state / 'progress.properties')
    print('OMDROID_GUEST_UPDATE_STAGE ' + stage, flush=True)


def apply(inputs, cohort):
    if os.geteuid() != 0 or os.environ.get('OMDROID_GUEST_UPDATE') != cohort:
        raise ValueError('Expected the explicit fake-root staged update environment')
    stage_file = Path('/var/lib/omdroid/update-stage.json')
    stage = json.loads(stage_file.read_text())
    if stage.get('format') != 1 or stage.get('cohort') != cohort or not stage.get('source_root') or not stage.get('candidate_root') or stage['source_root'] == stage['candidate_root']:
        raise ValueError('This root was not prepared as an isolated migration clone')
    manifest = verify_inputs(inputs, cohort)
    lock = json.loads((inputs / 'guest-packages.lock.json').read_text())
    target_id = runtime_target_id(lock, manifest['graphics_version'], manifest['graphics_manifest_sha256'])
    if manifest.get('target_id') != target_id:
        raise ValueError('The required package target does not match the verified bundle')
    state = Path('/var/lib/omdroid/updates') / cohort
    state.mkdir(parents=True, exist_ok=False)
    report_progress(state, 'checking_packages')
    graphics = inputs / 'graphics' / manifest['graphics_package']
    directory_modes = graphics_directory_modes(graphics)
    (state / 'graphics-directory-modes-before.json').write_text(json.dumps(directory_modes, indent=2) + '\n')
    before = inventory()
    (state / 'packages-before.json').write_text(json.dumps(before, indent=2) + '\n')
    run(['pacman', '-Dk'])
    original = Path('/etc/pacman.conf').read_text()
    (state / 'pacman.conf.before').write_text(original)
    # Retain each user's package manager options and custom repositories.
    # The temporary transaction config makes every package signature required.
    servers = {'omdroid-runtime': 'file://' + str(inputs / 'graphics')}
    servers.update({name: record['url'].rsplit('/', 1)[0] for name, record in lock['repositories'].items()})
    config = state / 'pacman.conf.transaction'
    config.write_text(merge_repositories(original, servers, transaction=True))
    check_signature_policy(config)
    sync = Path('/var/lib/pacman/sync')
    sync.mkdir(parents=True, exist_ok=True)
    for name in lock['repositories']:
        replace_database(sync, state, inputs / 'repositories' / (name + '.db'), name)
    replace_database(sync, state, inputs / 'graphics/omdroid-runtime.db', 'omdroid-runtime')
    # Public trust material is checksum-pinned by the reviewed APK bundle.
    # Install the keyring packages normally in the later signed transaction.
    for package in lock['packages']:
        if package['name'] in {'archlinuxarm-keyring', 'omarchy-keyring'}:
            run(['bsdtar', '-xf', str(inputs / 'keyrings' / package['filename']), '-C', '/', 'usr/share/pacman/keyrings/'])
    run(['pacman-key', '--populate', 'archlinuxarm', 'omarchy'])
    run(['pacman-key', '--add', str(inputs / 'graphics-key.asc')])
    run(['pacman-key', '--lsign-key', manifest['graphics_fingerprint']])
    pacman = ['pacman', '--config', str(config)]
    if 'nautilus' in before:
        name = 'nautilus'
        closure = run(pacman + ['-Rc', '--print', '--noconfirm', '--print-format', '%n', '--', name], capture=True).stdout.splitlines()
        manager = choose_file_manager(name, closure)
        held = run(['pacman-conf', '--config', str(config), 'HoldPkg'], capture=True).stdout.split()
        if protected_targets(config, inputs, {name: before[name]}, before) or name in held:
            manager = {'manager': 'nautilus', 'remove': [], 'retain': sorted(set(closure))}
    else:
        manager = choose_file_manager(None, [])
    targets = [p['name'] for p in lock['packages'] if p['name'] != 'folio' or manager['manager'] == 'folio']
    targets.append('omdroid-graphics-runtime')
    versions = {p['name']: p['version'] for p in lock['packages'] if p['name'] in targets}
    versions['omdroid-graphics-runtime'] = manifest['graphics_version']
    alternate_versions = {name: before[name] for name in ['noto-fonts-cjk', 'jack2'] if name in before}
    protected_alternatives = set(protected_targets(config, inputs, alternate_versions, before))
    protected_alternatives.update(run(['pacman-conf', '--config', str(config), 'HoldPkg'], capture=True).stdout.split())
    alternatives = provider_replacements(before, targets, protected_alternatives)
    retained_targets = set(alternatives['retain'].values())
    targets = [name for name in targets if name not in retained_targets]
    versions = {name: version for name, version in versions.items() if name not in retained_targets}
    # Only enable conflict answers when a reviewed provider transition is
    # needed. Dependency enforcement stays enabled; an unrelated removal later
    # rejects this unpublished clone instead of becoming a user-visible change.
    conflict_answers = ['--ask=4'] if alternatives['replace'] else []
    protected = protected_targets(config, inputs, versions, before)
    targets = [name for name in targets if name not in protected]
    print('Checking additional user-program ELF dependencies before update...', flush=True)
    user_elf_before = user_elf.snapshot(Path('/'), set(versions))
    (state / 'user-elf-before.json').write_text(json.dumps(user_elf_before, indent=2) + '\n')
    # -u includes additional repo-installed user applications; the frozen
    # image's package list alone would leave those on an incompatible old ABI.
    plan_text = run(pacman + ['-Sup', '--needed', '--noconfirm', '--print-format', '%n\t%v\t%l', '--'] + targets, capture=True).stdout
    rows = [line.split('\t') for line in plan_text.splitlines() if line.strip()]
    if any(len(row) != 3 or not all(row) for row in rows):
        raise ValueError('Unexpected pacman transaction plan')
    planned = [dict(zip(['name', 'version', 'url'], row)) for row in rows]
    alpm = ctypes.CDLL('libalpm.so')
    alpm.alpm_pkg_vercmp.argtypes = [ctypes.c_char_p, ctypes.c_char_p]
    alpm.alpm_pkg_vercmp.restype = ctypes.c_int
    for package in planned:
        current = before.get(package['name'])
        if current is not None and alpm.alpm_pkg_vercmp(current.encode(), package['version'].encode()) > 0:
            raise ValueError('Refusing to downgrade newer installed package: ' + package['name'])
    (state / 'plan.json').write_text(json.dumps({'packages': planned, 'file_manager': manager,
                                               'provider_replacements': alternatives}, indent=2) + '\n')
    cache = state / 'packages'
    cache.mkdir()
    caches = package_caches(config, cache)
    cached_pacman = pacman + [value for directory in caches for value in ['--cachedir', directory]]
    # Complete downloads/signature checks before replacing any executable.
    report_progress(state, 'downloading')
    run(cached_pacman + conflict_answers + ['-Suw', '--needed', '--noconfirm', '--'] + targets)
    report_progress(state, 'installing')
    if manager['remove']:
        run(pacman + ['-R', '--noconfirm', '--'] + manager['remove'])
    owners = package_owners()
    backups = state / 'unregistered-files'

    def move_unowned(name):
        path = Path('/') / name
        if name in owners or not os.path.lexists(path):
            return
        target = backups / name
        target.parent.mkdir(parents=True, exist_ok=True)
        path.rename(target)

    # Old Android bundles extracted these files without registering packages.
    # Preserve every colliding file on the clone; never use broad --overwrite.
    for package in lock['packages']:
        if package['name'] not in {'cage', 'wlroots0.20', 'libliftoff', 'archlinuxarm-keyring', 'omarchy-keyring'}:
            continue
        filename = next((Path(directory) / package['filename'] for directory in caches
                         if (Path(directory) / package['filename']).is_file()), None)
        if filename is None:
            continue
        names = run(['bsdtar', '-tf', str(filename)], capture=True).stdout.splitlines()
        for name in names:
            if not name.startswith('.') and not name.endswith('/'):
                move_unowned(name)
    names = run(['bsdtar', '-tf', str(graphics)], capture=True).stdout.splitlines()
    for name in names:
        if not name.startswith('.') and not name.endswith('/'):
            move_unowned(name)
    move_unowned('etc/phoshdroid/lib/libaquamarine.so.13')
    legacy = json.loads((inputs / 'legacy-files.json').read_text())
    retire_legacy_files(Path('/'), legacy, owners, move_unowned)
    # The new graphics package participates in this same dependency solve;
    # old exact ABI requirements never block updating the official libraries.
    run(cached_pacman + conflict_answers + ['-Su', '--needed', '--noconfirm', '--'] + targets)
    refresh_unchanged_graphics(cached_pacman, before.get('omdroid-graphics-runtime'), manifest['graphics_version'])
    report_progress(state, 'verifying')
    run(['pacman', '-Dk'])
    integrity = validate_graphics(graphics, directory_modes)
    (state / 'graphics-integrity.json').write_text(json.dumps(integrity, indent=2) + '\n')
    after = inventory()
    for package in lock['packages']:
        if package['name'] in retained_targets:
            continue
        if package['name'] == 'folio' and manager['manager'] != 'folio':
            continue
        if after.get(package['name']) != package['version']:
            raise ValueError('Post-update version mismatch: ' + package['name'])
    if after.get('omdroid-graphics-runtime') != manifest['graphics_version'] or digest(Path('/usr/share/omdroid/graphics-runtime.json')) != manifest['graphics_manifest_sha256']:
        raise ValueError('Post-update graphics cohort mismatch')
    removed = before.keys() - after.keys() - set(manager['remove']) - alternatives['replace'].keys()
    if removed:
        raise ValueError('Unexpected removed user packages: ' + ', '.join(sorted(removed)))
    print('Checking additional user-program ELF dependencies after update...', flush=True)
    user_elf_after = user_elf.snapshot(Path('/'), set(versions))
    failures = user_elf.newly_missing(user_elf_before, user_elf_after)
    (state / 'user-elf-after.json').write_text(json.dumps(user_elf_after, indent=2) + '\n')
    (state / 'user-elf-newly-missing.json').write_text(json.dumps(failures, indent=2) + '\n')
    if failures:
        raise ValueError('User programs require a current-library rebuild before publishing this clone: ' +
                         '; '.join(row['path'] + ' needs ' + row['library'] for row in failures[:8]))
    Path('/etc/pacman.conf').write_text(merge_repositories(original,
        {name: record['url'].rsplit('/', 1)[0] for name, record in lock['repositories'].items()}))
    report_progress(state, 'settings')
    desktop_defaults = folio_defaults(Path('/'), after)
    browser_configuration = browser_defaults(Path('/'), after)
    gtk_configuration = gtk_defaults(Path('/'))
    # This is still an unpublished clone. Its host must confirm a successful
    # desktop boot before exposing the root to document-provider writers.
    Path('/usr/share/omdroid/runtime-target').write_text(target_id + '\n')
    receipt = {'format': 1, 'cohort': cohort, 'target_id': target_id, 'completed_at': int(time.time()),
        'before_count': len(before), 'after_count': len(after), 'file_manager': manager,
        'provider_replacements': alternatives,
        'desktop_defaults': desktop_defaults,
        'browser_defaults': browser_configuration,
        'gtk_defaults': gtk_configuration,
        'packages': after, 'status': 'validated-unpublished'}
    (state / 'receipt.json').write_text(json.dumps(receipt, indent=2) + '\n')
    (state / 'receipt.properties').write_text('format=1\ncohort=' + cohort + '\nstatus=validated-unpublished\n')
    print('OMDROID_GUEST_UPDATE_VALIDATED ' + cohort, flush=True)


if __name__ == '__main__':
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--inputs', type=Path, required=True)
    p.add_argument('--cohort', required=True)
    a = p.parse_args()
    apply(a.inputs.resolve(), a.cohort)
