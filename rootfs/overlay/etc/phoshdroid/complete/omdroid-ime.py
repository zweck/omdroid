#!/usr/bin/env python3
"""Receive Android IME edits over an app-UID-restricted, memory-only transport.

The nested Xlorie/cage keyboard carries physical keycodes, not committed Unicode.
Wayland clients receive virtual keyboard input; XWayland clients use their focused
X keyboard with temporary mappings. Neither route touches clipboard or field text.
"""
import ctypes as C
import fcntl
import json
import os
from pathlib import Path
import re
import select
import socket
import struct
import subprocess
import sys
import time
import uuid

RUNTIME = Path(os.environ.get('XDG_RUNTIME_DIR', '/run/user/1000'))
MAX_FRAME = 65536
MAGIC = 0x4F494D31
# Android keycode -> X11 evdev keycode, Wayland keysym name. Physical keys never use this table.
KEYS = {19: (111, 'Up'), 20: (116, 'Down'), 21: (113, 'Left'), 22: (114, 'Right'),
        61: (23, 'Tab'), 62: (65, 'space'), 66: (36, 'Return'), 67: (22, 'BackSpace'),
        111: (9, 'Escape'), 112: (119, 'Delete'), 122: (110, 'Home'), 123: (115, 'End'),
        92: (112, 'Prior'), 93: (117, 'Next')}


def decode_request(data):
    if len(data) > MAX_FRAME:
        raise ValueError('frame')
    value = json.loads(data)
    if not isinstance(value, dict) or type(value.get('v')) is not int or value.get('v') != 1:
        raise ValueError('version')
    if not isinstance(value.get('focus'), str) or not re.fullmatch(r'[0-9a-f]{32}', value['focus']):
        raise ValueError('focus')
    if value.get('op') == 'edit':
        if set(value) != {'v', 'focus', 'op', 'before', 'after', 'text'}:
            raise ValueError('fields')
        for key in ('before', 'after'):
            if type(value[key]) is not int or not 0 <= value[key] <= 4096:
                raise ValueError('count')
        text = value['text']
        if not isinstance(text, str) or len(text) > 8192 or any(ord(ch) < 32 and ch not in '\n\r\t' for ch in text):
            raise ValueError('text')
        text.encode('utf-8', 'strict')
    elif value.get('op') == 'key':
        if set(value) != {'v', 'focus', 'op', 'code', 'pressed'}:
            raise ValueError('fields')
        if type(value['code']) is not int or value['code'] not in KEYS or type(value['pressed']) is not bool:
            raise ValueError('key')
    else:
        raise ValueError('operation')
    return value


def read_exact(stream, size):
    data = bytearray()
    while len(data) < size:
        part = stream.recv(size - len(data))
        if not part:
            raise EOFError()
        data.extend(part)
    return bytes(data)


def ipc(path, command):
    with socket.socket(socket.AF_UNIX) as stream:
        stream.settimeout(1)
        stream.connect(str(path))
        stream.sendall(command.encode())
        data = bytearray()
        while part := stream.recv(65536):
            data.extend(part)
            if len(data) > 1024 * 1024:
                raise ValueError('IPC response')
        return bytes(data)


class Focus:
    def __init__(self, instance):
        self.instance = instance
        self.identity = None
        self.token = ''
        self.target = {}

    def refresh(self, invalidate=False):
        target = json.loads(ipc(self.instance / '.socket.sock', 'j/activewindow'))
        # Native text-input focus also covers a Wayland layer above an X11 window.
        try:
            wayland_field = (RUNTIME / 'omdroid-text-focus').read_text().startswith('1 ')
        except OSError:
            wayland_field = False
        use_x11 = bool(target.get('xwayland')) and not wayland_field
        identity = (target.get('address', ''), target.get('pid', 0), use_x11)
        if invalidate or identity != self.identity:
            self.identity = identity
            self.token = uuid.uuid4().hex
            temp = RUNTIME / 'omdroid-ime-focus.tmp'
            temp.write_text(self.token)
            temp.replace(RUNTIME / 'omdroid-ime-focus')
        self.target = {'pid': target.get('pid', 0), 'x11': use_x11}
        return self.target


class XKeyboard:
    def __init__(self):
        self.x = x = C.CDLL('libX11.so.6')
        self.xt = xt = C.CDLL('libXtst.so.6')
        D, I, U = C.c_void_p, C.c_int, C.c_ulong
        x.XOpenDisplay.argtypes = [C.c_char_p]; x.XOpenDisplay.restype = D
        x.XCloseDisplay.argtypes = [D]
        x.XGetInputFocus.argtypes = [D, C.POINTER(U), C.POINTER(I)]
        x.XInternAtom.argtypes = [D, C.c_char_p, I]; x.XInternAtom.restype = U
        x.XGetWindowProperty.argtypes = [D, U, U, C.c_long, C.c_long, I, U, C.POINTER(U), C.POINTER(I), C.POINTER(U), C.POINTER(U), C.POINTER(D)]
        x.XQueryTree.argtypes = [D, U, C.POINTER(U), C.POINTER(U), C.POINTER(D), C.POINTER(C.c_uint)]
        x.XGetKeyboardMapping.argtypes = [D, C.c_ubyte, I, C.POINTER(I)]; x.XGetKeyboardMapping.restype = C.POINTER(U)
        x.XChangeKeyboardMapping.argtypes = [D, I, I, C.POINTER(U), I]
        x.XSync.argtypes = [D, I]; x.XFree.argtypes = [D]
        xt.XTestFakeKeyEvent.argtypes = [D, C.c_uint, I, U]
        display = os.environ.get('DISPLAY', '')
        if not re.fullmatch(r':\d+', display) or display == ':0':
            raise ValueError('inner X display unavailable')
        self.display = x.XOpenDisplay(display.encode())
        if not self.display:
            raise OSError('X display unavailable')
        self.pid_atom = x.XInternAtom(self.display, b'_NET_WM_PID', 0)
        # A window may disappear between focus queries. Keep Xlib from exiting the
        # process before temporary mappings have been restored.
        self.errors = 0
        def error_handler(display, event):
            self.errors += 1
            return 0
        self.error_callback = C.CFUNCTYPE(I, D, D)(error_handler)
        x.XSetErrorHandler.argtypes = [D]; x.XSetErrorHandler.restype = D
        self.old_error_handler = x.XSetErrorHandler(C.cast(self.error_callback, D))

    def focused_pid(self):
        window, revert = C.c_ulong(), C.c_int()
        self.x.XGetInputFocus(self.display, C.byref(window), C.byref(revert))
        for _ in range(16):
            if window.value <= 1:
                return None
            actual, fmt, count, remaining, data = C.c_ulong(), C.c_int(), C.c_ulong(), C.c_ulong(), C.c_void_p()
            self.x.XGetWindowProperty(self.display, window, self.pid_atom, 0, 1, 0, 6,
                                      C.byref(actual), C.byref(fmt), C.byref(count), C.byref(remaining), C.byref(data))
            if data:
                try:
                    if fmt.value == 32 and count.value == 1:
                        return C.cast(data, C.POINTER(C.c_ulong))[0]
                finally:
                    self.x.XFree(data)
            root, parent, children, number = C.c_ulong(), C.c_ulong(), C.c_void_p(), C.c_uint()
            if not self.x.XQueryTree(self.display, window, C.byref(root), C.byref(parent), C.byref(children), C.byref(number)):
                return None
            if children:
                self.x.XFree(children)
            if parent.value == window.value or parent.value == root.value:
                return None
            window = parent
        return None

    def key(self, code, pressed):
        if not self.xt.XTestFakeKeyEvent(self.display, code, int(pressed), 0):
            raise OSError('X key event rejected')

    def press(self, code):
        self.key(code, True); self.key(code, False)

    def edit(self, request, pid):
        if pid <= 1 or self.focused_pid() != pid:
            raise ValueError('X focus changed')
        if request['op'] == 'key':
            if request['pressed']: self.press(KEYS[request['code']][0])
            self.x.XSync(self.display, 0)
            return
        chars = list(dict.fromkeys(ch for ch in request['text'] if ch not in '\n\r\t'))
        if len(chars) > 120:
            # Bound each temporary map, retaining every character of a larger IME commit.
            chunk, unique = '', set()
            first = True
            for ch in request['text']:
                if ch not in unique and len(unique) == 120:
                    self.edit(request | {'before': request['before'] if first else 0,
                                         'after': request['after'] if first else 0, 'text': chunk}, pid)
                    first = False
                    chunk, unique = '', set()
                chunk += ch; unique.add(ch)
            if chunk:
                self.edit(request | {'before': request['before'] if first else 0,
                                     'after': request['after'] if first else 0, 'text': chunk}, pid)
            return
        width = C.c_int()
        raw = self.x.XGetKeyboardMapping(self.display, 8, 248, C.byref(width))
        if not raw:
            raise OSError('X keymap unavailable')
        original = list(raw[:248 * width.value]); self.x.XFree(raw)
        # Select XTEST before modifying the core map; its first event otherwise replaces it.
        empty = next((code for code in range(8, 256)
                      if not any(original[(code - 8) * width.value:(code - 7) * width.value])), None)
        if empty is None:
            raise ValueError('no neutral X key')
        self.press(empty); self.x.XSync(self.display, 0)
        for _ in range(request['before']): self.press(22)
        for _ in range(request['after']): self.press(119)
        # Each distinct character gets a stable key for the entire edit. Do not remap one
        # key between adjacent characters: X clients consume keymaps asynchronously.
        codes = list(range(135, 255))[:len(chars)]
        saved = original[(135 - 8) * width.value:(135 - 8 + len(chars)) * width.value]
        mappings = []
        for ch in chars:
            sym = ord(ch) if ord(ch) < 256 else 0x01000000 | ord(ch)
            mappings.extend([sym] * width.value)
        errors = self.errors
        try:
            # One map notification per batch. Updating individual keys floods the
            # client with synchronous keymap refreshes; it can still be processing
            # those when the old map is restored and lose the entire commit.
            if chars:
                self.x.XChangeKeyboardMapping(self.display, 135, width.value,
                                               (C.c_ulong * len(mappings))(*mappings), len(chars))
            self.x.XSync(self.display, 0)
            if self.errors != errors:
                raise OSError('X keymap rejected')
            if self.focused_pid() != pid:
                raise ValueError('X focus changed')
            mapping = dict(zip(chars, codes))
            for ch in request['text']:
                self.press({'\n': 36, '\r': 36, '\t': 23}.get(ch, mapping.get(ch)))
            self.x.XSync(self.display, 0)
            # Keep mappings alive while clients consume MappingNotify and KeyPress events.
            time.sleep(.05)
        finally:
            if chars:
                self.x.XChangeKeyboardMapping(self.display, 135, width.value,
                                               (C.c_ulong * len(saved))(*saved), len(chars))
            self.x.XSync(self.display, 0)

    def close(self):
        self.x.XCloseDisplay(self.display)
        self.x.XSetErrorHandler(self.old_error_handler)


def wayland_edit(request):
    helper = '/etc/phoshdroid/bin/omdroid-ime-type'
    if request['op'] == 'key':
        if not request['pressed']:
            return
        args = [helper, '--key', KEYS[request['code']][1]]
        text = b''
    else:
        args = [helper, str(request['before']), str(request['after'])]
        text = request['text'].encode()
    subprocess.run(args, input=text, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=10, check=True)


def launch():
    # Launch as a Hyprland child, so DISPLAY and WAYLAND_DISPLAY name its inner servers.
    for _ in range(240):
        for lock in sorted((RUNTIME / 'hypr').glob('*/hyprland.lock'), key=lambda p: p.stat().st_mtime, reverse=True):
            try:
                result = ipc(lock.parent / '.socket.sock', '/eval hl.exec_cmd([[python3 /etc/phoshdroid/complete/omdroid-ime.py --supervise > /tmp/omdroid-ime.log 2>&1]])')
                if result.strip() == b'ok': return
            except (OSError, ValueError):
                pass
        time.sleep(.5)
    raise OSError('compositor unavailable')


def main():
    os.umask(0o077)
    role = 'launch' if '--launch' in sys.argv else 'supervisor' if '--supervise' in sys.argv else 'client'
    guard = (RUNTIME / ('omdroid-ime-' + role + '.lock')).open('w')
    try: fcntl.flock(guard, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except BlockingIOError: return
    if not (RUNTIME / 'omdroid-ime-endpoint').is_file(): return
    if '--launch' in sys.argv:
        launch(); return
    if '--supervise' in sys.argv:
        while (RUNTIME / 'omdroid-ime-endpoint').is_file():
            subprocess.run([sys.executable, str(Path(__file__).resolve())], check=False)
            time.sleep(1)
        return
    signature = os.environ.get('HYPRLAND_INSTANCE_SIGNATURE', '')
    if not re.fullmatch(r'[0-9a-zA-Z_-]+', signature): raise ValueError('instance')
    instance = RUNTIME / 'hypr' / signature
    focus = Focus(instance)
    xkeyboard = None
    while True:
        try:
            endpoint = (RUNTIME / 'omdroid-ime-endpoint').read_text().strip()
            if not re.fullmatch(r'omdroid\.ime\.\d+\.[0-9a-f-]{36}', endpoint): raise ValueError('endpoint')
            with socket.socket(socket.AF_UNIX) as host, socket.socket(socket.AF_UNIX) as events:
                host.settimeout(3); host.connect('\0' + endpoint)
                events.settimeout(1); events.connect(str(instance / '.socket2.sock'))
                focus.refresh(True); host.sendall(struct.pack('!I', MAGIC))
                while True:
                    readable, _, _ = select.select([host, events], [], [])
                    if events in readable:
                        event = events.recv(65536)
                        if not event: raise EOFError()
                        if any(name in event for name in [b'activewindowv2>>', b'openlayer>>', b'closelayer>>']):
                            focus.refresh(True)
                    if host not in readable: continue
                    size = struct.unpack('!I', read_exact(host, 4))[0]
                    if not 0 < size <= MAX_FRAME: raise ValueError('frame')
                    data = read_exact(host, size)
                    accepted = False
                    stage = 'validation'
                    try:
                        request = decode_request(data)
                        stage = 'focus'
                        target = focus.refresh()
                        if request['focus'] != focus.token: raise ValueError('focus changed')
                        stage = 'delivery'
                        if target['x11']:
                            if xkeyboard is None: xkeyboard = XKeyboard()
                            xkeyboard.edit(request, target['pid'])
                        else:
                            wayland_edit(request)
                        accepted = True
                    except (ValueError, OSError, subprocess.SubprocessError):
                        # Never log input, keysyms, candidate text, or window titles.
                        print('ime: edit rejected during ' + stage, file=sys.stderr, flush=True)
                    host.sendall(bytes([int(accepted)]))
        except (OSError, EOFError, ValueError):
            if xkeyboard is not None: xkeyboard.close(); xkeyboard = None
            if not (RUNTIME / 'omdroid-ime-endpoint').exists(): return
            time.sleep(1)


if __name__ == '__main__':
    try: main()
    except (OSError, ValueError):
        print('ime: bridge unavailable', file=sys.stderr)
        raise SystemExit(1)
