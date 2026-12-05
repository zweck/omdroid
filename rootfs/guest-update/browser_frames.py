"""Mainline browser frame defaults, restricted to a stopped unpublished guest."""
import json
import math
import os
from pathlib import Path
import stat
import tempfile

BROWSERS = ('chromium', 'google-chrome', 'google-chrome-beta', 'google-chrome-unstable',
            'BraveSoftware/Brave-Browser', 'BraveSoftware/Brave-Browser-Beta',
            'BraveSoftware/Brave-Browser-Nightly', 'BraveSoftware/Brave-Origin',
            'BraveSoftware/Brave-Origin-Beta', 'BraveSoftware/Brave-Origin-Nightly',
            'microsoft-edge', 'microsoft-edge-dev')


def invalid_constant(value):
    raise ValueError('Non-JSON numeric constant')


def finite_float(value):
    number = float(value)
    if not math.isfinite(number):
        raise ValueError('JSON number outside representable range')
    return number


def linked(root, path):
    current = root
    for part in path.relative_to(root).parts:
        current /= part
        if current.is_symlink():
            return True
    return False


def write_preferences(path, value):
    mode = stat.S_IMODE(path.stat().st_mode) if path.exists() else 0o600
    fd, temporary = tempfile.mkstemp(prefix='.omdroid-frame-', dir=path.parent)
    try:
        with os.fdopen(fd, 'w') as stream:
            json.dump(value, stream, ensure_ascii=False, separators=(',', ':'), allow_nan=False)
            stream.write('\n')
            stream.flush()
            os.fchmod(stream.fileno(), mode)
            os.fsync(stream.fileno())
        os.replace(temporary, path)
    finally:
        Path(temporary).unlink(missing_ok=True)


def apply(root, browsers=BROWSERS):
    """Apply only on validated build stages/clones, never a running profile.

    Mirror migrations 1795870526/1795964473 without native reboot provisioning.
    The caller has already stopped all writers and validated the titlebar runtime.
    Links and explicit user choices are preserved; no profile data is logged.
    """
    root = Path(root)
    config = root / 'home/omarchy/.config'
    outcomes = {}
    for browser in browsers:
        directory = config / browser
        if linked(root, directory) or not directory.is_dir():
            continue
        default = directory / 'Default/Preferences'
        marker = directory / 'First Run'
        if (not default.exists() and not linked(root, default) and not linked(root, marker)
                and (not default.parent.exists() or default.parent.is_dir())):
            default.parent.mkdir(exist_ok=True)
            write_preferences(default, {'browser': {'custom_chrome_frame': False}})
            if not marker.exists():
                with marker.open('xb') as stream:
                    stream.flush()
                    os.fsync(stream.fileno())
            outcomes[str(default.relative_to(config))] = 'created default profile'
        for profile in sorted(directory.iterdir()):
            path = profile / 'Preferences'
            if linked(root, path) or not path.is_file():
                continue
            name = str(path.relative_to(config))
            if path.stat().st_size > 16 * 1024 * 1024:
                outcomes[name] = 'oversized; preserved'
                continue
            try:
                value = json.loads(path.read_text(), parse_constant=invalid_constant, parse_float=finite_float)
            except (ValueError, UnicodeError):
                outcomes[name] = 'invalid JSON; preserved'
                continue
            if not isinstance(value, dict):
                outcomes[name] = 'non-object; preserved'
                continue
            frame = value.get('browser', {})
            if not isinstance(frame, dict) or 'custom_chrome_frame' in frame:
                outcomes.setdefault(name, 'explicit choice or non-object browser; preserved')
                continue
            frame['custom_chrome_frame'] = False
            value['browser'] = frame
            write_preferences(path, value)
            outcomes[name] = 'enabled system frame'
    return outcomes
