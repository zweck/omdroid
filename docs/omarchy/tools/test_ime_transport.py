#!/usr/bin/env python3
"""Host tests for the shipped IME framing and input validation (no keyboard injection)."""
import importlib.util
import json
from pathlib import Path
import socket
import threading
import unittest
from unittest.mock import patch

SOURCE = Path(__file__).resolve().parents[3] / 'rootfs/overlay/etc/phoshdroid/complete/omdroid-ime.py'
spec = importlib.util.spec_from_file_location('ime_transport', SOURCE)
ime = importlib.util.module_from_spec(spec)
spec.loader.exec_module(ime)


def edit(**changes):
    return {'v': 1, 'focus': 'a' * 32, 'op': 'edit', 'before': 5, 'after': 0, 'text': '你好🙂'} | changes


class ProtocolTests(unittest.TestCase):
    def decode(self, value):
        return ime.decode_request(json.dumps(value).encode())

    def test_chinese_candidate_and_supplementary_character_survive_transport(self):
        self.assertEqual(self.decode(edit()), edit())

    def test_rejects_invalid_edit_without_executing_it(self):
        for value in [edit(before=-1), edit(after=4097), edit(before=True), edit(text='a\0b'),
                      edit(text='\ud800'), edit(text=42), edit(focus=''), edit(v=2),
                      edit(v=True), edit(text='\x1b'), edit(op='exec'), edit(command='rm -rf /')]:
            with self.subTest(value=value), self.assertRaises(ValueError):
                self.decode(value)

    def test_rejects_truncated_and_oversized_messages(self):
        with self.assertRaises(ValueError): ime.decode_request(b'{')
        with self.assertRaises(ValueError): ime.decode_request(b' ' * (ime.MAX_FRAME + 1))

    def test_control_keys_are_an_allowlist(self):
        value = {'v': 1, 'focus': 'a' * 32, 'op': 'key', 'code': 67, 'pressed': True}
        self.assertEqual(self.decode(value), value)
        for changes in [{'code': 9999}, {'pressed': 1}, {'code': '67'}]:
            with self.assertRaises(ValueError): self.decode(value | changes)

    def test_fragmented_stream_is_reassembled_and_eof_is_an_error(self):
        a, b = socket.socketpair()
        with a, b:
            a.settimeout(2); b.settimeout(2)
            def writer():
                for value in [b'a', b'bc', b'de']: a.sendall(value)
                a.shutdown(socket.SHUT_WR)
            worker = threading.Thread(target=writer)
            worker.start()
            self.assertEqual(ime.read_exact(b, 5), b'abcde')
            with self.assertRaises(EOFError): ime.read_exact(b, 1)
            worker.join()

    def test_wayland_text_is_never_in_command_line_or_clipboard(self):
        with patch.object(ime.subprocess, 'run') as run:
            ime.wayland_edit(edit())
        args, options = run.call_args
        self.assertNotIn('你好🙂', args[0])
        self.assertEqual(options['input'], '你好🙂'.encode())
        self.assertEqual(args[0][1:], ['5', '0'])
        self.assertNotIn('shell', options)

    def test_key_release_never_creates_a_second_wayland_stroke(self):
        with patch.object(ime.subprocess, 'run') as run:
            ime.wayland_edit({'op': 'key', 'code': 67, 'pressed': False})
        run.assert_not_called()


if __name__ == '__main__':
    unittest.main()
