"""Repair distribution defaults after package replacement in an unpublished root."""
import hashlib
import os
from pathlib import Path
import re
import stat
import tempfile

# Exact launcher from the frozen base image; custom launchers are never retired.
NAUTILUS_LAUNCHER_SHA256 = 'cd9091be34841513e7a613f0061c9f32a0a7dbc8658eedf278bb9777de27ccfa'


def ordinary(root, relative):
    path = root
    for part in Path(relative).parts:
        path = path / part
        if path.is_symlink():
            return None
    return path if path.is_file() else None


def folio_defaults(root, installed):
    """Keep retained Nautilus/custom choices; repair only its retired defaults."""
    root = Path(root)
    if 'nautilus' in installed or 'folio' not in installed:
        return {'status': 'package choice preserved'}
    if not ordinary(root, 'usr/share/applications/folio.desktop'):
        raise ValueError('Folio package lacks its desktop entry')
    relative = 'home/omarchy/.local/share/applications/org.gnome.Nautilus.desktop'
    launcher = ordinary(root, relative)
    # A linked directory/file also belongs to the user. Do not follow it or
    # change associations to a possibly customized launcher it contains.
    current = root
    for part in Path(relative).parts:
        current /= part
        if current.is_symlink():
            return {'status': 'linked launcher preserved'}
    if launcher and hashlib.sha256(launcher.read_bytes()).hexdigest() != NAUTILUS_LAUNCHER_SHA256:
        return {'status': 'custom launcher preserved'}
    changed = []
    for relative in ['home/omarchy/.config/mimeapps.list',
                     'home/omarchy/.local/share/applications/mimeapps.list']:
        path = ordinary(root, relative)
        if not path or path.stat().st_size > 1024 * 1024:
            continue
        before = path.read_bytes()
        lines = before.splitlines(keepends=True)
        section = b''
        output = []
        for line in lines:
            stripped = line.strip()
            if stripped.startswith(b'['):
                section = stripped
            if section in {b'[Default Applications]', b'[Added Associations]'}:
                line = re.sub(rb'^(inode/directory[ \t]*=[ \t]*)org\.gnome\.Nautilus\.desktop(;?)([ \t]*\r?\n|[ \t]*)$',
                              rb'\1folio.desktop\2\3', line)
            output.append(line)
        after = b''.join(output)
        if after == before:
            continue
        fd, temporary = tempfile.mkstemp(prefix='.omdroid-mime-', dir=path.parent)
        try:
            with os.fdopen(fd, 'wb') as stream:
                stream.write(after)
                stream.flush()
                os.fchmod(stream.fileno(), stat.S_IMODE(path.stat().st_mode))
                os.fsync(stream.fileno())
            os.replace(temporary, path)
        finally:
            Path(temporary).unlink(missing_ok=True)
        changed.append(relative)
    if launcher:
        launcher.unlink()
    return {'status': 'folio defaults checked', 'retired_stock_launcher': launcher is not None,
            'associations_updated': changed}
