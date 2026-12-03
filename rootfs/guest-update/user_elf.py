#!/usr/bin/env python3
"""Compare declared library dependencies of additional user packages/programs.

This does not execute inspected programs. It detects newly unresolved DT_NEEDED
names; it does not prove symbol ABI, dlopen, or application behavior.
"""
from collections import deque
from functools import lru_cache
import fnmatch
import os
from pathlib import Path, PurePosixPath
import posixpath
import re
import subprocess


def fields(path):
    return {block.splitlines()[0].strip('%'): block.splitlines()[1:]
            for block in path.read_text().strip().split('\n\n') if block.strip()}


def snapshot(root, managed_packages):
    root = Path(root)
    owners = {}
    for desc in (root / 'var/lib/pacman/local').glob('*/desc'):
        name = fields(desc)['NAME'][0]
        for path in fields(desc.with_name('files')).get('FILES', []):
            if path and not path.endswith('/'):
                owners[path] = name

    @lru_cache(maxsize=None)
    def resolve(name):
        pending, resolved, hops = deque(PurePosixPath('/' + name.lstrip('/')).parts[1:]), [], 0
        while pending:
            part = pending.popleft()
            if part == '..':
                if resolved:
                    resolved.pop()
                continue
            if part == '.':
                continue
            path = root.joinpath(*resolved, part)
            if path.is_symlink():
                hops += 1
                if hops > 40:
                    return None
                target = PurePosixPath(path.readlink())
                if target.is_absolute():
                    resolved = []
                    parts = target.parts[1:]
                else:
                    parts = target.parts
                pending.extendleft(reversed(parts))
            else:
                resolved.append(part)
        return root.joinpath(*resolved)

    search = ['/etc/phoshdroid/lib', '/opt/omarchy-android/mesa/root/usr/lib',
              '/opt/omarchy-android/aquamarine/lib', '/usr/lib', '/lib', '/usr/local/lib']
    seen = set()
    def includes(pattern):
        parents = ['/']
        for part in PurePosixPath(posixpath.normpath('/' + pattern.lstrip('/'))).parts[1:]:
            expanded = []
            for parent in parents:
                if any(character in part for character in '*?['):
                    directory = resolve(parent)
                    if directory is not None and directory.is_dir():
                        expanded.extend(parent.rstrip('/') + '/' + child.name for child in directory.iterdir()
                                        if fnmatch.fnmatchcase(child.name, part))
                else:
                    expanded.append(parent.rstrip('/') + '/' + part)
            parents = expanded
        return parents

    def config(name):
        if name in seen:
            return
        if len(seen) >= 128:
            raise ValueError('Too many dynamic-loader configuration includes')
        seen.add(name)
        path = resolve(name)
        if path is None or not path.is_file():
            return
        for line in path.read_text().splitlines():
            line = line.partition('#')[0].strip()
            if line.startswith('include '):
                pattern = line.split(None, 1)[1]
                pattern = pattern if pattern.startswith('/') else str(PurePosixPath(name).parent / pattern)
                for include in includes(pattern):
                    config(include)
            elif line.startswith('/'):
                search.append(line)
    config('/etc/ld.so.conf')

    # Package-managed extra applications can live outside the usual user
    # prefixes. Unowned programs are inspected in these conventional locations;
    # runtime mounts and the updater's retained backups are deliberately absent.
    candidates = {name for name, owner in owners.items() if owner not in managed_packages}
    for prefix in ['usr', 'opt', 'home', 'root', 'srv', 'app']:
        if (root / prefix).is_symlink():
            continue
        for directory, _, names in os.walk(root / prefix, followlinks=False):
            for name in names:
                relative = (Path(directory) / name).relative_to(root).as_posix()
                if relative not in owners:
                    candidates.add(relative)
    objects = {}
    for name in sorted(candidates):
        relative = PurePosixPath(name)
        if relative.is_absolute() or '..' in relative.parts:
            raise ValueError('Invalid package file path')
        path = resolve('/' + relative.as_posix())
        if path is None or not path.is_file():
            continue
        with path.open('rb') as stream:
            header = stream.read(20)
        if len(header) < 20 or header[:4] != b'\x7fELF' or header[5] not in {1, 2}:
            continue
        if int.from_bytes(header[16:18], 'little' if header[5] == 1 else 'big') not in {2, 3}:
            continue
        inspected = subprocess.run(['readelf', '-dW', str(path)], capture_output=True, text=True, timeout=15)
        if inspected.returncode:
            raise ValueError('Cannot inspect user ELF: /' + name + ': ' + inspected.stderr)
        needed = re.findall(r'\(NEEDED\).*?\[(.*?)\]', inspected.stdout)
        rpaths = re.findall(r'\((?:RPATH|RUNPATH)\).*?\[(.*?)\]', inspected.stdout)
        origin = '/' + path.relative_to(root).parent.as_posix()
        directories = [part.replace('${ORIGIN}', origin).replace('$ORIGIN', origin)
                       for value in rpaths for part in value.split(':')] + search
        def exists(dependency):
            paths = [dependency] if dependency.startswith('/') else [p + '/' + dependency for p in directories if p.startswith('/')]
            return any((target := resolve(candidate)) is not None and target.is_file() for candidate in paths)
        objects['/' + name] = {'owner': owners.get(name), 'needed': needed,
                               'missing': [library for library in needed if not exists(library)]}
    return {'format': 1, 'scope': 'Extra package ELFs and unowned programs under /usr, /opt, /home, /root, /srv and /app; declared dependencies only',
            'objects': objects}


def newly_missing(before, after):
    previous = {(name, library) for name, record in before['objects'].items() for library in record['missing']}
    return [{'path': name, 'owner': record['owner'], 'library': library}
            for name, record in after['objects'].items() for library in record['missing']
            if (name, library) not in previous]
