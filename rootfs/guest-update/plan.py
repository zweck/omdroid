#!/usr/bin/env python3
"""Preservation decisions shared by the staged guest update and its tests."""
import hashlib
import json
import re

SERVER_COMMENT = '# Omdroid mainline package source.\n'


def runtime_target_id(lock, graphics_version, graphics_manifest_sha256):
    """Identify the required package set separately from updater-code revisions."""
    target = {'format': 1, 'packages': {p['name']: p['version'] for p in lock['packages']},
              'graphics_version': graphics_version, 'graphics_manifest_sha256': graphics_manifest_sha256}
    return hashlib.sha256(json.dumps(target, sort_keys=True, separators=(',', ':')).encode()).hexdigest()


def provider_replacements(installed, targets, protected):
    """Replace two tested base-image alternatives unless the user protects them."""
    replace, retain = {}, {}
    for old, new in [('noto-fonts-cjk', 'noto-fonts-cjk-vf'), ('jack2', 'pipewire-jack')]:
        if old in installed and new in targets:
            (retain if old in protected else replace)[old] = new
    return {'replace': replace, 'retain': retain}


def merge_repositories(original, servers, transaction=False):
    """Add mainline servers while retaining user options and custom repositories.

    Transaction configuration requires package signatures even if a retained
    custom repository permits unsigned packages in the user's normal config.
    IgnorePkg/IgnoreGroup/NoUpgrade stay intact: incompatible pins must stop the
    staged transaction, never be silently removed.
    """
    blocks = []
    preamble = []
    for line in original.splitlines(keepends=True):
        active = line.partition('#')[0].strip()
        if active.startswith('['):
            match = re.fullmatch(r'\[([A-Za-z0-9_.-]+)\]', active)
            if not match:
                raise ValueError('Unsupported repository header')
            name = match[1]
            if any(block['name'] == name for block in blocks):
                raise ValueError('Duplicate repository section: ' + name)
            blocks.append({'name': name, 'header': line, 'body': []})
        elif blocks:
            blocks[-1]['body'].append(line)
        else:
            preamble.append(line)
    if not blocks or blocks[0]['name'] != 'options':
        raise ValueError('Expected an options section before repositories')
    if not {'omarchy', 'core', 'extra'}.issubset(servers):
        raise ValueError('The three locked mainline repositories are required')
    for name, server in servers.items():
        if not re.fullmatch('[A-Za-z0-9_.-]+', name) or '\n' in server or '\r' in server:
            raise ValueError('Invalid repository metadata')
    existing = {block['name'] for block in blocks}
    # Insert missing mainline entries before the first existing official repo;
    # custom repositories placed ahead of those retain their priority.
    position = next((i for i, block in enumerate(blocks) if block['name'] in servers), len(blocks))
    for name in servers:
        if name not in existing:
            blocks.insert(position, {'name': name, 'header': f'[{name}]\n', 'body': ['\n']})
            position += 1
    for block in blocks:
        name = block['name']
        if name in servers:
            wanted = 'Server = ' + servers[name] + '\n'
            block['body'] = [line for line in block['body'] if line != SERVER_COMMENT and line != wanted]
            block['body'][:0] = [SERVER_COMMENT, wanted]
        if transaction:
            controlled = {'SigLevel', 'LocalFileSigLevel', 'RemoteFileSigLevel'}
            extra = ['SigLevel = Required DatabaseOptional\n']
            if name == 'options':
                controlled |= {'DownloadUser', 'DisableSandboxSyscalls', 'DisableSandboxFilesystem'}
                extra += ['LocalFileSigLevel = Required\n', 'RemoteFileSigLevel = Required\n',
                          'DownloadUser = root\n', 'DisableSandboxSyscalls\n', 'DisableSandboxFilesystem\n']
            kept = []
            for line in block['body']:
                active = line.partition('#')[0].strip()
                key, _, value = active.partition('=')
                key, value = key.strip(), value.strip()
                if name == 'options' and key in {'RootDir', 'DBPath', 'GPGDir'}:
                    expected = {'RootDir': '/', 'DBPath': '/var/lib/pacman', 'GPGDir': '/etc/pacman.d/gnupg'}[key]
                    if value.rstrip('/') != expected.rstrip('/'):
                        raise ValueError('Custom ' + key + ' requires an explicit migration plan')
                if key not in controlled:
                    kept.append(line)
            block['body'] = extra + kept
    return ''.join(preamble) + ''.join(block['header'] + ''.join(block['body']) for block in blocks)


def choose_file_manager(nautilus_package, removal_closure):
    """Retain every dependent app; replace only an unneeded Nautilus itself.

    The caller obtains removal_closure from pacman's print-only reverse
    dependency check. It must execute a non-cascading removal of exactly the
    returned list so any newly added dependent stops the transaction.
    """
    if nautilus_package is None:
        return {'manager': 'folio', 'remove': [], 'retain': []}
    closure = set(removal_closure)
    if nautilus_package not in closure:
        raise ValueError('Incomplete reverse dependency plan')
    dependents = sorted(closure - {nautilus_package})
    if dependents:
        return {'manager': 'nautilus', 'remove': [], 'retain': sorted(closure)}
    return {'manager': 'folio', 'remove': [nautilus_package], 'retain': []}
