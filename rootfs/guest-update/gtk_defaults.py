"""Apply the stock-only mainline GTK layout migration on unpublished guests."""
import json
import os
from pathlib import Path
import stat
import subprocess

SCRIPT = r'''
import json,subprocess
def setting(*args):
    return subprocess.check_output(['gsettings', *args], text=True).strip()
schema='org.gnome.desktop.wm.preferences'
before=setting('get',schema,'button-layout')
status='custom layout preserved'
if before=="'appmenu:close'":
    subprocess.run(['gsettings','set',schema,'button-layout',':'],check=True)
    status='stock layout migrated'
elif before=="':'":
    status='already migrated'
after=setting('get',schema,'button-layout')
if status=='stock layout migrated' and after!="':'":
    raise RuntimeError('GTK layout write did not persist')
print(json.dumps({'status':status,'before':before,'after':after}))
'''


def apply(root, run_guest=None):
    """The caller must own a stopped build stage or unpublished migration clone.

    Use the real dconf backend in a private session, never edit the binary
    settings file directly. A host image builder supplies its guest runner.
    """
    root = Path(root)
    relative = Path('home/omarchy/.config/dconf/user')
    path = root
    for part in relative.parts:
        path /= part
        if path.is_symlink():
            return {'status': 'linked settings path preserved'}
        if path.exists() and path != root / relative and not path.is_dir():
            return {'status': 'custom settings path preserved'}
    if path.exists() and not path.is_file():
        return {'status': 'non-file settings preserved'}
    mode = stat.S_IMODE(path.stat().st_mode) if path.exists() else None
    command = ['env', 'HOME=/home/omarchy', 'XDG_CONFIG_HOME=/home/omarchy/.config',
               'GSETTINGS_BACKEND=dconf', 'GIO_USE_VFS=local',
               'dbus-run-session', '--', 'python3', '-c', SCRIPT]
    if run_guest is None:
        if root != Path('/'):
            raise ValueError('A non-root build stage needs an explicit guest runner')
        output = subprocess.check_output(command, text=True, timeout=30)
    else:
        output = run_guest(command)
    result = json.loads(output)
    # dconf replaces its database atomically. Retain an existing file's mode.
    if mode is not None and result['status'] == 'stock layout migrated':
        if path.is_symlink() or not path.is_file():
            raise RuntimeError('Settings path changed during staged migration')
        os.chmod(path, mode)
    return result
