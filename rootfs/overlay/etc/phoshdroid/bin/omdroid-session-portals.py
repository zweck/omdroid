#!/usr/bin/env python3
"""Expose the validated official portals through Omdroid's curated session bus."""
import json
import os
from pathlib import Path

SERVICES = (
    'org.freedesktop.portal.Desktop.service',
    'org.freedesktop.impl.portal.desktop.gtk.service',
    'org.freedesktop.impl.portal.PermissionStore.service',
)


def prepare(home, service_directory=Path('/usr/share/dbus-1/services')):
    home = Path(home)
    directory = home
    if directory.is_symlink():
        return {'status': 'preserved linked home', 'services': {}}
    for part in ('.config', 'omarchy', 'dbus-services'):
        directory /= part
        if directory.is_symlink() or (directory.exists() and not directory.is_dir()):
            return {'status': 'preserved custom configuration path', 'services': {}}
        directory.mkdir(mode=0o700, exist_ok=True)
    outcomes = {}
    for name in SERVICES:
        source = service_directory / name
        target = directory / name
        if not source.is_file():
            outcomes[name] = 'package service unavailable'
        elif target.is_symlink() and os.readlink(target) == str(source):
            outcomes[name] = 'managed link unchanged'
        else:
            try:
                # Exclusive creation preserves regular files, custom links and
                # deliberate broken links. Package upgrades update the official
                # target, without repeatedly copying into user configuration.
                target.symlink_to(source)
                outcomes[name] = 'created managed link'
            except FileExistsError:
                outcomes[name] = 'existing user service preserved'
    return {'status': 'prepared', 'services': outcomes}


if __name__ == '__main__':
    print('portal services: ' + json.dumps(prepare(Path.home()), sort_keys=True))
