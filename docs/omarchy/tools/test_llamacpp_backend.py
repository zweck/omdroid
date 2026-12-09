#!/usr/bin/env python3
"""The llama.cpp backend, guest half (docs/omarchy/llamacpp-backend.md).

1. classify_engine_sse_line, the proxy's parser of the engine's SSE lines.
2. The real proxy (qwen-demo-server.py) against a stub that streams the way llama-server does:
   frames split across HTTP chunks (inside `data:`, inside the JSON, inside a UTF-8 character),
   SSE comment pings, role-only and finish deltas, `[DONE]`, error frames in both shapes, and a
   client that hangs up mid-stream (the proxy must hang up on the engine, which cancels it).
3. omdroid-ai.sh with shims for the binaries: the launch file the app writes (the golden that the
   Kotlin LlamaServerLaunchTest renders) becomes exactly that argv and that environment; the
   refusals (page size, -nr missing, GGUF missing, bad port); without the file the TensorFold path
   is unchanged; a SIGKILLed server prints the low-memory hint.
4. Only where qemu-user (binfmt), an aarch64 glibc sysroot and a qwen4exp fixture GGUF exist: the
   llama-server committed in this repo, started by the real omdroid-ai.sh from the golden launch
   file, with the pager on, streamed through the real proxy. Skipped elsewhere (CI).

Run: python3 docs/omarchy/tools/test_llamacpp_backend.py
"""

import hashlib
import http.client
import importlib.util
import json
import os
import re
import shutil
import signal
import socket
import stat
import struct
import subprocess
import sys
import tempfile
import threading
import time
import types
import unittest
import urllib.error
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

sys.dont_write_bytecode = True

REPO = Path(__file__).resolve().parents[3]
AI = REPO / "rootfs/overlay/etc/phoshdroid/ai"
GOLDEN = REPO / "docs/omarchy/tools/fixtures/ai-engine.golden"
GOLDEN_MODEL = "/home/omarchy/models/Qwen4-Test-GGUF/Qwen4-Test-00001-of-00002.gguf"
GOLDEN_SOCKET = "/run/user/1000/omdroid-llama.sock"
GOLDEN_PORT = "41234"
MODEL_DIR_NAME = "Qwen4-Test-GGUF"
MODEL_FILE_NAME = "Qwen4-Test-00001-of-00002.gguf"

SYSROOT = Path(os.environ.get("LLAMACPP_TEST_SYSROOT", str(Path.home() / ".hermes/cache/scratch/qwen4-llamacpp/sysroot")))
FIXTURE = Path(os.environ.get("LLAMACPP_TEST_GGUF", "/home/phil/Development/pentatonic/llama-smolmax/models/qwen4exp-e256-x8.gguf"))

TMP = Path(tempfile.mkdtemp(prefix="llamacpp-backend-test-"))
os.environ["HOME"] = str(TMP / "proxy-home")
os.makedirs(os.environ["HOME"], exist_ok=True)
# Import a copy: importing the overlay file in place would write __pycache__ into the overlay.
shutil.copy(AI / "qwen-demo-server.py", TMP / "qds.py")
_spec = importlib.util.spec_from_file_location("qds_llamacpp", TMP / "qds.py")
qds = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(qds)


def free_port():
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def read_sse(resp, stop_after_tokens=None):
    """Parse a proxy SSE response the way web/src/lib/sse.ts does: data lines only."""
    tokens, events, done = [], [], False
    buf = b""
    while True:
        chunk = resp.read1(4096) if hasattr(resp, "read1") else resp.read(4096)
        if not chunk:
            break
        buf += chunk
        while b"\n" in buf:
            raw, buf = buf.split(b"\n", 1)
            line = raw.decode("utf-8").rstrip("\r").strip()
            if not line.startswith("data:"):
                continue
            payload = line[5:].strip()
            if payload == "[DONE]":
                done = True
                continue
            obj = json.loads(payload)
            events.append(obj)
            if isinstance(obj.get("choices"), list) and obj["choices"]:
                piece = (obj["choices"][0].get("delta") or {}).get("content")
                if piece:
                    tokens.append(piece)
            elif obj.get("type") == "delta" and obj.get("content"):
                tokens.append(obj["content"])
        if stop_after_tokens is not None and len(tokens) >= stop_after_tokens:
            break
    return "".join(tokens), events, done


class ClassifyEngineSseLine(unittest.TestCase):
    c = staticmethod(qds.classify_engine_sse_line)

    def test_content_delta_is_a_token(self):
        self.assertEqual(self.c('data: {"choices":[{"index":0,"delta":{"content":"Hi"}}]}'), ("token", "Hi"))
        self.assertEqual(self.c('data:{"choices":[{"delta":{"content":"no space"}}]}'), ("token", "no space"))

    def test_done_and_everything_that_is_not_text(self):
        self.assertEqual(self.c("data: [DONE]"), ("done", None))
        for line in [
            "", ": ping", ": keep-alive", "event: message", "id: 3", "retry: 100", "data:", "data: ",
            'data: {"choices":[{"delta":{"role":"assistant","content":null}}]}',
            'data: {"choices":[{"delta":{},"finish_reason":"stop"}]}',
            'data: {"choices":[{"delta":{"reasoning_content":"thinking"}}]}',
            'data: {"choices":[]}', 'data: {"error": null}', "data: [1,2]", "data: {not json",
        ]:
            self.assertEqual(self.c(line), ("other", None), line)

    def test_error_frames_of_both_llama_server_shapes(self):
        self.assertEqual(
            self.c('data: {"error":{"code":500,"message":"boom","type":"server_error"}}'), ("error", "boom (500)"))
        self.assertEqual(
            self.c('error: {"code":503,"message":"Loading model","type":"unavailable_error"}'),
            ("error", "Loading model (503)"))
        self.assertEqual(self.c('data: {"error":"context full"}'), ("error", "context full"))
        self.assertEqual(self.c("error: plain words"), ("error", "plain words"))
        self.assertEqual(self.c('data: {"error":{"type":"exceed_context_size_error"}}'), ("error", "exceed_context_size_error"))


SCRIPTS = {
    "split": [
        b": ping\n\n",
        b"da", b'ta: {"choices":[{"delta":{"role":"assistant","content":null}}]}\n\n',
        b'data: {"choices":[{"delta":{"content":"Hel', b'lo, w"}}]}\n\ndata: {"choices":[{"delta":{"con',
        b'tent":"\xc3', b'\xb6rld \xf0\x9f', b'\x8c\x8d"}}]}\n', b"\n",
        b": ping\n\n",
        b'data: {"choices":[{"delta":{},"finish_reason":"stop"}]}\n\n', b"data: [DONE]\n\n",
    ],
    "error-new": [
        b'data: {"choices":[{"delta":{"content":"par"}}]}\n\n', b'data: {"choices":[{"delta":{"content":"tial"}}]}\n\n',
        b'data: {"error":{"code":500,"message":"boom","type":"server_error"}}\n\n',
    ],
    "error-old": [
        b'data: {"choices":[{"delta":{"content":"x"}}]}\n\n',
        b'error: {"code":503,"message":"Loading model","type":"unavailable_error"}\n\n', b"data: [DONE]\n\n",
    ],
}


class StubLlamaServer(BaseHTTPRequestHandler):
    """Streams like llama-server: HTTP/1.1, chunked, one write per chunk."""

    protocol_version = "HTTP/1.1"
    written = {}
    disconnected = {}

    def log_message(self, fmt, *args):
        pass

    def chunk(self, data):
        self.wfile.write(b"%x\r\n" % len(data) + data + b"\r\n")
        self.wfile.flush()

    def do_GET(self):
        body = json.dumps({"object": "list", "data": [{"id": MODEL_DIR_NAME}]}).encode()
        code = 200 if self.path in ("/v1/models", "/health") else 404
        self.send_response(code)
        self.send_header("content-type", "application/json")
        self.send_header("content-length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_POST(self):
        req = json.loads(self.rfile.read(int(self.headers.get("content-length") or 0)) or b"{}")
        last_user = next((m.get("content") or "" for m in reversed(req.get("messages") or []) if m.get("role") == "user"), "")
        name = last_user if last_user in SCRIPTS or last_user == "long" else "split"
        self.send_response(200)
        self.send_header("content-type", "text/event-stream")
        self.send_header("transfer-encoding", "chunked")
        self.send_header("connection", "close")
        self.end_headers()
        frames = SCRIPTS.get(name) or [
            b'data: {"choices":[{"delta":{"content":"t%d "}}]}\n\n' % i for i in range(200)]
        count = 0
        try:
            for data in frames:
                self.chunk(data)
                count += 1
                time.sleep(0.05 if name == "long" else 0.01)
            self.wfile.write(b"0\r\n\r\n")
            self.wfile.flush()
        except (BrokenPipeError, ConnectionResetError, OSError):
            StubLlamaServer.disconnected[name] = count
        StubLlamaServer.written[name] = count


class ProxyAgainstLlamaServerStream(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.stub = ThreadingHTTPServer(("127.0.0.1", 0), StubLlamaServer)
        threading.Thread(target=cls.stub.serve_forever, daemon=True).start()

        class Proxy(qds.Handler):
            engine = "http://127.0.0.1:%d" % cls.stub.server_address[1]
            store = qds.ChatStore()
            models_json_path = str(AI / "models.json")

            def log_message(self, fmt, *args):
                pass

        cls.proxy = ThreadingHTTPServer(("127.0.0.1", 0), Proxy)
        threading.Thread(target=cls.proxy.serve_forever, daemon=True).start()

    @classmethod
    def tearDownClass(cls):
        cls.proxy.shutdown()
        cls.stub.shutdown()

    def stream(self, payload, stop_after_tokens=None):
        conn = http.client.HTTPConnection("127.0.0.1", self.proxy.server_address[1], timeout=30)
        conn.request("POST", "/api/chat/stream", body=json.dumps(payload), headers={"content-type": "application/json"})
        resp = conn.getresponse()
        self.assertEqual(resp.status, 200)
        result = read_sse(resp, stop_after_tokens)
        self.last_response = resp
        return conn, result

    def test_tokens_split_across_chunks_arrive_whole(self):
        conn, (text, events, done) = self.stream({"prompt": "split"})
        conn.close()
        self.assertEqual(text, "Hello, w\u00f6rld \U0001f30d")
        self.assertTrue(done)
        self.assertFalse(any(e.get("type") == "error" for e in events))

    def test_error_frame_mid_stream_reaches_the_ui_as_an_error_event(self):
        conn, (text, events, done) = self.stream({"prompt": "error-new"})
        conn.close()
        self.assertEqual(text, "partial")
        errors = [e for e in events if e.get("type") == "error"]
        self.assertEqual(len(errors), 1, events)
        self.assertEqual(errors[0]["detail"], "boom (500)")
        self.assertFalse(done, "llama-server sends no [DONE] after an error, and the proxy adds none")

    def test_old_style_error_line_is_surfaced_too(self):
        conn, (text, events, _) = self.stream({"prompt": "error-old"})
        conn.close()
        self.assertEqual(text, "x")
        self.assertEqual([e["detail"] for e in events if e.get("type") == "error"], ["Loading model (503)"])

    def test_agent_mode_reports_an_engine_error_as_agent_error(self):
        conn, (_, events, _) = self.stream({"prompt": "error-new", "agent": True})
        conn.close()
        errs = [e for e in events if e.get("type") == "agent_error"]
        self.assertEqual(len(errs), 1, [e.get("type") for e in events])
        self.assertEqual(errs[0]["error"], "boom (500)")

    def test_a_client_that_hangs_up_makes_the_proxy_hang_up_on_the_engine(self):
        conn, (text, _, _) = self.stream({"prompt": "long"}, stop_after_tokens=3)
        self.assertTrue(text.startswith("t0 t1 t2"), text)
        # A connection: close response owns the socket; closing it is the WebView going away.
        self.last_response.close()
        conn.close()
        deadline = time.monotonic() + 10
        while "long" not in StubLlamaServer.disconnected and time.monotonic() < deadline:
            time.sleep(0.05)
        self.assertIn("long", StubLlamaServer.disconnected, "the engine stream was never closed")
        self.assertLess(StubLlamaServer.disconnected["long"], 60, "the engine kept streaming long after the hang-up")


class ProxyOverUnixSockets(unittest.TestCase):
    """The engine leg and the UI leg over AF_UNIX, the loopback transport that works in the guest."""

    def setUp(self):
        self.dir = Path(tempfile.mkdtemp(dir=TMP))

    def start_engine(self):
        sock = str(self.dir / "engine.sock")
        stub = qds.ThreadingUnixHTTPServer(sock, StubLlamaServer)
        threading.Thread(target=stub.serve_forever, daemon=True).start()
        self.addCleanup(stub.server_close)
        self.addCleanup(stub.shutdown)
        return sock

    def start_proxy(self, engine, unix):
        class Proxy(qds.Handler):
            store = qds.ChatStore()
            models_json_path = str(AI / "models.json")

            def log_message(self, fmt, *args):
                pass

        Proxy.engine = engine
        if not unix:
            srv = ThreadingHTTPServer(("127.0.0.1", 0), Proxy)
            threading.Thread(target=srv.serve_forever, daemon=True).start()
            self.addCleanup(srv.server_close)
            self.addCleanup(srv.shutdown)
            return srv.server_address[1]
        sock = str(self.dir / "proxy.sock")
        srv = qds.ThreadingUnixHTTPServer(sock, Proxy)
        threading.Thread(target=srv.serve_forever, daemon=True).start()
        self.addCleanup(srv.server_close)
        self.addCleanup(srv.shutdown)
        return sock

    def stream_through(self, conn):
        conn.request("GET", "/api/status")
        resp = conn.getresponse()
        body = resp.read()
        self.assertEqual(resp.status, 200, body)
        self.assertEqual(json.loads(body)["model"], MODEL_DIR_NAME)
        conn.request("POST", "/api/chat/stream", body=json.dumps({"prompt": "split"}),
                     headers={"content-type": "application/json"})
        resp = conn.getresponse()
        self.assertEqual(resp.status, 200)
        text, events, done = read_sse(resp)
        self.assertEqual(text, "Hello, w\u00f6rld \U0001f30d")
        self.assertTrue(done)
        self.assertFalse([e for e in events if e.get("type") == "error"], events)

    def test_the_proxy_answers_llama_server_over_a_unix_socket(self):
        engine_sock = self.start_engine()
        port = self.start_proxy("unix:" + engine_sock, unix=False)
        conn = http.client.HTTPConnection("127.0.0.1", port, timeout=30)
        try:
            self.stream_through(conn)
        finally:
            conn.close()

    def test_the_whole_chain_runs_on_unix_sockets_like_the_guest(self):
        # The shape the guest actually runs: client -> proxy (unix) -> llama-server (unix).
        engine_sock = self.start_engine()
        proxy_sock = self.start_proxy("unix:" + engine_sock, unix=True)
        conn = qds._UnixHTTPConnection(proxy_sock, timeout=30)
        try:
            self.stream_through(conn)
        finally:
            conn.close()


DEVICE_OPEN_REQUEST = (
    '```json\n{"tool": "device", "action": "open_app", '
    '"args": {"package": "com.android.settings"}, "why": "Open Settings"}\n```'
)
SCRIPTS["device-open"] = [
    ("data: " + json.dumps({"choices": [{"delta": {"content": DEVICE_OPEN_REQUEST}}]}) + "\n\n").encode(),
    b'data: {"choices":[{"delta":{},"finish_reason":"stop"}]}\n\n',
    b"data: [DONE]\n\n",
]


class FakeDeviceBridge:
    """An abstract AF_UNIX socket standing in for the app's DeviceBridge, recording every frame."""

    def __init__(self, reply=None):
        self.name = "omdroid-test-device-%d-%s" % (os.getpid(), os.urandom(6).hex())
        self.reply = reply
        self.frames = []
        self.connections = 0
        self.sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        self.sock.bind("\0" + self.name)
        self.sock.listen(8)
        self.sock.settimeout(0.1)
        self._stop = threading.Event()
        self.thread = threading.Thread(target=self._serve, daemon=True)
        self.thread.start()

    def _serve(self):
        while not self._stop.is_set():
            try:
                conn, _ = self.sock.accept()
            except socket.timeout:
                continue
            except OSError:
                return
            self.connections += 1
            with conn:
                try:
                    (length,) = struct.unpack(">I", self._read(conn, 4))
                    request = json.loads(self._read(conn, length).decode("utf-8"))
                except (OSError, ValueError, struct.error):
                    continue
                self.frames.append(request)
                if callable(self.reply):
                    answer = self.reply(request)
                else:
                    answer = {"v": 1, "id": request.get("id"), "ok": True, "result": {}}
                body = json.dumps(answer).encode("utf-8")
                try:
                    conn.sendall(struct.pack(">I", len(body)) + body)
                except OSError:
                    pass

    @staticmethod
    def _read(conn, count):
        chunks, remaining = [], count
        while remaining > 0:
            chunk = conn.recv(remaining)
            if not chunk:
                raise OSError("the peer closed the frame")
            chunks.append(chunk)
            remaining -= len(chunk)
        return b"".join(chunks)

    def stop(self):
        self._stop.set()
        try:
            self.sock.close()
        except OSError:
            pass
        self.thread.join(timeout=5)


def publish_device_endpoint(runtime, name):
    runtime.mkdir(parents=True, exist_ok=True)
    path = runtime / qds.DEVICE_ENDPOINT_NAME
    path.write_text(name + "\n")
    return path


class RuntimeDirCase(unittest.TestCase):
    """Points XDG_RUNTIME_DIR at a fresh directory, where the app publishes its device endpoint."""

    def setUp(self):
        self.root = Path(tempfile.mkdtemp(dir=TMP))
        self.runtime = self.root / "runtime"
        self.previous_runtime = os.environ.get("XDG_RUNTIME_DIR")
        os.environ["XDG_RUNTIME_DIR"] = str(self.runtime)
        self.addCleanup(self.restore_runtime)

    def restore_runtime(self):
        if self.previous_runtime is None:
            os.environ.pop("XDG_RUNTIME_DIR", None)
        else:
            os.environ["XDG_RUNTIME_DIR"] = self.previous_runtime


class DeviceTool(RuntimeDirCase):
    """The device tool's parser and wire client: a closed schema, bounded errors, one frame shape."""

    def parse(self, obj):
        return qds.parse_agent_reply("```json\n" + json.dumps(obj) + "\n```")

    def test_every_action_parses_with_its_legal_arguments(self):
        table = {
            "device_info": {},
            "list_apps": {},
            "open_app": {"package": "com.android.settings"},
            "open_url": {"url": "https://example.com/a?b=1"},
            "share": {"text": "hello", "subject": "a subject"},
            "clipboard_get": {},
            "clipboard_set": {"text": "copied"},
            "notify": {"title": "Hi", "body": "there"},
            "volume": {"stream": "media", "percent": 30},
            "torch": {"on": True},
            "vibrate": {"ms": 40},
            "open_settings": {"page": "wifi"},
        }
        self.assertEqual(sorted(table), sorted(qds.DEVICE_ACTIONS))
        for action, args in table.items():
            parsed = self.parse({"tool": "device", "action": action, "args": args, "why": "do it"})
            self.assertEqual(parsed["tool"], "device", action)
            self.assertEqual(parsed["protocol"], "json_tool", action)
            self.assertEqual(parsed["reason"], "do it", action)
            self.assertIsNone(parsed["command"], action)
            self.assertIsNone(parsed["device_error"], action)
            self.assertEqual(parsed["device"], {"action": action, "args": args}, action)

    def test_a_call_without_args_and_a_query_selection_parse_too(self):
        bare = self.parse({"tool": "device", "action": "device_info"})
        self.assertEqual(bare["device"], {"action": "device_info", "args": {}})
        by_query = self.parse({"tool": "device", "action": "open_app", "args": {"query": "Settings"}})
        self.assertEqual(by_query["device"], {"action": "open_app", "args": {"query": "Settings"}})
        for stream in qds.DEVICE_VOLUME_STREAMS:
            self.assertEqual(qds.validate_device_args("volume", {"stream": stream.upper(), "percent": 0})[1],
                             {"stream": stream, "percent": 0})

    def test_an_unknown_action_is_a_tool_error_that_runs_nothing(self):
        parsed = self.parse({"tool": "device", "action": "read_sms", "why": "read them"})
        self.assertEqual(parsed["tool"], "device")
        self.assertIsNone(parsed["device"])
        self.assertIsNone(parsed["command"])
        self.assertEqual(parsed["device_error"]["error"], "unknown_action")
        self.assertEqual(parsed["device_error"]["action"], "read_sms")
        self.assertIn("read_sms", parsed["device_error"]["message"])

    def test_only_absolute_http_urls_are_accepted(self):
        for url in ("ftp://example.com/x", "file:///etc/passwd", "javascript:alert(1)", "/relative",
                    "example.com/page", "content://com.android.providers"):
            parsed = self.parse({"tool": "device", "action": "open_url", "args": {"url": url}})
            self.assertIsNone(parsed["device"], url)
            self.assertEqual(parsed["device_error"]["error"], "bad_url", url)
        ok = self.parse({"tool": "device", "action": "open_url", "args": {"url": "http://example.com/x"}})
        self.assertIsNone(ok["device_error"])
        self.assertEqual(ok["device"]["args"], {"url": "http://example.com/x"})

    def test_open_app_needs_exactly_one_of_package_and_query(self):
        for args in ({"package": "com.android.settings", "query": "settings"}, {}):
            parsed = self.parse({"tool": "device", "action": "open_app", "args": args})
            self.assertIsNone(parsed["device"], args)
            self.assertEqual(parsed["device_error"]["error"], "invalid_args", args)

    def test_unexpected_and_out_of_range_arguments_stay_out_of_the_action(self):
        cases = [
            ({"tool": "device", "action": "device_info", "args": {"verbose": True}}, "invalid_args"),
            ({"tool": "device", "action": "torch", "args": {"on": "yes"}}, "invalid_arg"),
            ({"tool": "device", "action": "vibrate", "args": {"ms": 5001}}, "invalid_arg"),
            ({"tool": "device", "action": "volume", "args": {"stream": "music", "percent": 10}}, "invalid_arg"),
            ({"tool": "device", "action": "open_settings", "args": {"page": "developer"}}, "invalid_arg"),
            ({"tool": "device", "action": "notify", "args": {"body": "no title"}}, "missing_arg"),
        ]
        for obj, code in cases:
            parsed = self.parse(obj)
            self.assertIsNone(parsed["device"], obj)
            self.assertEqual(parsed["device_error"]["error"], code, obj)

    def test_a_top_level_key_outside_the_schema_makes_the_block_prose(self):
        parsed = self.parse({"tool": "device", "action": "device_info", "command": "ls"})
        self.assertIsNone(parsed["device"])
        self.assertIsNone(parsed["device_error"])
        self.assertIsNone(parsed["command"])
        self.assertIsNone(parsed["notice"])

    def test_prose_beside_a_device_block_runs_nothing(self):
        reply = "Opening Settings now.\n" + DEVICE_OPEN_REQUEST
        parsed = qds.parse_agent_reply(reply)
        self.assertIsNone(parsed["device"])
        self.assertIsNone(parsed["command"])
        self.assertEqual(parsed["notice"], qds.NOTICE_PROSE_AND_COMMAND)

    def test_two_device_blocks_run_nothing(self):
        parsed = qds.parse_agent_reply(DEVICE_OPEN_REQUEST + "\n\n" + DEVICE_OPEN_REQUEST)
        self.assertIsNone(parsed["device"])
        self.assertEqual(parsed["notice"], qds.NOTICE_MULTIPLE_FENCES)

    def test_a_missing_or_empty_endpoint_file_is_a_tool_error_not_a_hang(self):
        started = time.monotonic()
        reply = qds.call_device("device_info", {})
        self.assertLess(time.monotonic() - started, 5.0)
        self.assertEqual(reply, {"ok": False, "error": "bridge_unavailable",
                                 "message": "the Omdroid Agent app is not serving the device bridge"})
        text = json.loads(qds.device_result_text(reply))
        self.assertEqual((text["ok"], text["error"]), (False, "bridge_unavailable"))
        publish_device_endpoint(self.runtime, "")
        self.assertEqual(qds.call_device("device_info", {})["error"], "bridge_unavailable")
        self.assertIn("empty", qds.call_device("device_info", {})["message"])

    def test_a_dead_endpoint_name_is_a_tool_error_too(self):
        publish_device_endpoint(self.runtime, "omdroid-test-not-listening-%d" % os.getpid())
        reply = qds.call_device("torch", {"on": True}, timeout=2)
        self.assertFalse(reply["ok"])
        self.assertEqual(reply["error"], "bridge_unavailable")

    def test_the_request_frame_is_the_documented_v1_shape(self):
        bridge = FakeDeviceBridge()
        self.addCleanup(bridge.stop)
        publish_device_endpoint(self.runtime, bridge.name)
        reply = qds.call_device("volume", {"stream": "media", "percent": 40}, timeout=5)
        self.assertTrue(reply["ok"], reply)
        self.assertEqual(len(bridge.frames), 1, bridge.frames)
        frame = bridge.frames[0]
        self.assertEqual(sorted(frame), ["action", "args", "id", "v"])
        self.assertEqual((frame["v"], frame["action"], frame["args"]), (1, "volume", {"stream": "media", "percent": 40}))
        self.assertRegex(frame["id"], r"^[0-9a-f]{32}$")
        self.assertEqual(reply["id"], frame["id"], "the reply is matched to the request by id")
        self.assertTrue(reply["ok"])
        self.assertEqual(reply["result"], {})

    def test_a_reply_for_another_request_is_rejected(self):
        bridge = FakeDeviceBridge(reply=lambda req: {"v": 1, "id": "someone-else", "ok": True, "result": {}})
        self.addCleanup(bridge.stop)
        publish_device_endpoint(self.runtime, bridge.name)
        reply = qds.call_device("torch", {"on": True}, timeout=5)
        self.assertEqual(reply["error"], "bad_reply")

    def test_an_app_error_reaches_the_model_as_a_tool_error(self):
        bridge = FakeDeviceBridge(reply=lambda req: {
            "v": 1, "id": req["id"], "ok": False, "error": "unknown_app",
            "message": "no installed app matches that", "candidates": [{"package": "a.b", "label": "B"}]})
        self.addCleanup(bridge.stop)
        publish_device_endpoint(self.runtime, bridge.name)
        text = json.loads(qds.device_result_text(qds.call_device("open_app", {"query": "zzz"}, timeout=5)))
        self.assertEqual((text["ok"], text["error"]), (False, "unknown_app"))
        self.assertEqual(text["candidates"], [{"package": "a.b", "label": "B"}])


class DeviceThroughTheProxy(RuntimeDirCase):
    """The agent loop's side: a device call pauses on the card, and only an approval executes it."""

    @classmethod
    def setUpClass(cls):
        cls.stub = ThreadingHTTPServer(("127.0.0.1", 0), StubLlamaServer)
        threading.Thread(target=cls.stub.serve_forever, daemon=True).start()

    @classmethod
    def tearDownClass(cls):
        cls.stub.shutdown()
        cls.stub.server_close()

    def setUp(self):
        super().setUp()

        class Proxy(qds.Handler):
            store = qds.ChatStore()
            agent_coordinator = qds.AgentCoordinator()
            models_json_path = str(AI / "models.json")
            agent_decision_timeout_s = 20.0

            def log_message(self, fmt, *args):
                pass

        Proxy.engine = "http://127.0.0.1:%d" % self.stub.server_address[1]
        self.proxy = ThreadingHTTPServer(("127.0.0.1", 0), Proxy)
        threading.Thread(target=self.proxy.serve_forever, daemon=True).start()
        self.addCleanup(self.proxy.server_close)
        self.addCleanup(self.proxy.shutdown)

    def decide(self, cmd_id, decision):
        body = json.dumps({"id": cmd_id, "decision": decision}).encode("utf-8")
        request = urllib.request.Request(
            "http://127.0.0.1:%d/api/agent/decision" % self.proxy.server_address[1],
            data=body, headers={"content-type": "application/json"}, method="POST")
        with urllib.request.urlopen(request, timeout=10) as resp:
            self.assertEqual(resp.status, 200, resp.read())

    def agent_turn(self, on_event=None):
        conn = http.client.HTTPConnection("127.0.0.1", self.proxy.server_address[1], timeout=60)
        conn.request("POST", "/api/chat/stream",
                     body=json.dumps({"prompt": "device-open", "agent": True}),
                     headers={"content-type": "application/json"})
        resp = conn.getresponse()
        self.assertEqual(resp.status, 200)
        chat_id = resp.getheader("x-chat-id")
        events = []
        try:
            while True:
                raw = resp.fp.readline()
                if not raw:
                    break
                line = raw.decode("utf-8", "replace").strip()
                if not line.startswith("data:"):
                    continue
                payload = line[5:].strip()
                if payload == "[DONE]":
                    break
                event = json.loads(payload)
                events.append(event)
                if on_event:
                    on_event(event)
        finally:
            conn.close()
        return chat_id, events

    @staticmethod
    def events_of(events, kind):
        return [e for e in events if e.get("type") == kind]

    def test_a_device_call_waits_for_the_card_and_a_deny_never_executes_it(self):
        bridge = FakeDeviceBridge()
        self.addCleanup(bridge.stop)
        publish_device_endpoint(self.runtime, bridge.name)
        seen = {}

        def on_event(event):
            if event.get("type") == "command_request":
                seen["request"] = event
                self.assertEqual(bridge.connections, 0, "the app was called before the user decided")
                self.decide(event["id"], "deny")

        _, events = self.agent_turn(on_event)
        request = seen.get("request")
        self.assertIsNotNone(request, [e.get("type") for e in events])
        self.assertEqual(request["tool"], "device")
        self.assertEqual(request["action"], "open_app")
        self.assertEqual(request["cwd"], "")
        self.assertFalse(request["auto_run"])
        self.assertEqual(request["reason"], "Open Settings")
        self.assertTrue(request["command"].startswith("device: open_app "), request["command"])
        result = self.events_of(events, "command_result")
        self.assertEqual(len(result), 1, [e.get("type") for e in events])
        self.assertEqual((result[0]["status"], result[0]["approval"], result[0]["tool"]),
                         ("denied", "deny", "device"))
        self.assertEqual(self.events_of(events, "agent_done")[-1]["reason"], "completed")
        time.sleep(0.3)
        self.assertEqual(bridge.connections, 0, "a denied device call must never reach the app")
        self.assertEqual(bridge.frames, [])

    def test_an_approved_call_round_trips_and_the_model_sees_the_result(self):
        result_payload = {"package": "com.android.settings", "label": "Settings"}
        bridge = FakeDeviceBridge(reply=lambda req: {"v": 1, "id": req["id"], "ok": True,
                                                     "result": result_payload})
        self.addCleanup(bridge.stop)
        publish_device_endpoint(self.runtime, bridge.name)

        def on_event(event):
            if event.get("type") == "command_request":
                self.decide(event["id"], "approve")

        chat_id, events = self.agent_turn(on_event)
        result = self.events_of(events, "command_result")
        self.assertEqual(len(result), 1, [e.get("type") for e in events])
        self.assertEqual((result[0]["status"], result[0]["approval"]), ("ok", "approve"))
        self.assertEqual(json.loads(result[0]["output"]), {"ok": True, "result": result_payload})
        self.assertEqual(len(bridge.frames), 1)
        frame = bridge.frames[0]
        self.assertEqual((frame["v"], frame["action"], frame["args"]),
                         (1, "open_app", {"package": "com.android.settings"}))
        # The persisted tool message and the model's next turn both rebuild the call from it.
        chat = self.proxy.RequestHandlerClass.store.get(chat_id)
        tools = [m for m in chat["messages"] if m.get("type") == "tool"]
        self.assertEqual(len(tools), 1, chat["messages"])
        self.assertEqual((tools[0]["tool"], tools[0]["action"]), ("device", "open_app"))
        self.assertEqual(tools[0]["args"], {"package": "com.android.settings"})
        upstream = qds.Handler._build_upstream_messages(None, chat, agent_mode=True)
        calls = [m["content"] for m in upstream if m["role"] == "assistant" and '"tool": "device"' in m["content"]]
        self.assertEqual(len(calls), 1, [m["role"] for m in upstream])
        self.assertIn('"action": "open_app"', calls[0])
        self.assertIn('"why": "Open Settings"', calls[0])
        results = [m["content"] for m in upstream if m["role"] == "user" and "Device action open_app executed" in m["content"]]
        self.assertEqual(len(results), 1, [m["content"] for m in upstream])

    def test_an_approved_call_without_the_app_is_a_tool_error_not_a_failure(self):
        def on_event(event):
            if event.get("type") == "command_request":
                self.decide(event["id"], "approve")

        _, events = self.agent_turn(on_event)
        result = self.events_of(events, "command_result")
        self.assertEqual(len(result), 1, [e.get("type") for e in events])
        self.assertEqual(result[0]["status"], "error")
        self.assertEqual(json.loads(result[0]["output"])["error"], "bridge_unavailable")
        self.assertEqual(self.events_of(events, "agent_done")[-1]["reason"], "completed")


def catalogue_contexts():
    """`context` per catalogue entry, from the guest overlay copy the engine is pinned against."""
    document = json.loads((AI / "models.json").read_text())
    return {entry["id"]: entry.get("context") for entry in document["models"]}


class ContextWindowFromTheCatalogue(unittest.TestCase):
    """The window a conversation gets is the catalogue's `context`, and no turn is dropped in front of it.

    `Handler._build_upstream_messages` is the one history assembler: the plain stream
    (`/api/chat/stream`) and the agent loop both call it, and it sends every stored message and lets
    llama-server enforce `-c`. So the only thing that caps a conversation is the catalogue value, and
    that value must hold a conversation well past the old 4096-token choice plus one maximum reply.
    """

    def reply_cap(self):
        # The proxy's own clamp (parse_max_tokens), not a copy of its number: 4096 today.
        return qds.parse_max_tokens(10 ** 9)

    def test_history_past_4096_tokens_reaches_the_engine_whole(self):
        messages = []
        words = 0
        for turn in range(12):
            content = " ".join("w%04d" % (turn * 500 + i) for i in range(500))
            words += 500
            role = "user" if turn % 2 == 0 else "assistant"
            messages.append({"type": role, "role": role, "content": content, "ts": "2026-01-01T00:00:00.000Z"})
        # Every whitespace word is at least one token, so `words` is a lower bound on the real count.
        self.assertGreater(words, 4096, "the probe conversation must be well past the old 4096-token cap")

        chat = {"system": "You are concise.", "messages": messages}
        # Unbound on purpose: the method only reads the module's prompt and formatting helpers.
        upstream = qds.Handler._build_upstream_messages(object.__new__(qds.Handler), chat)

        self.assertEqual(len(upstream), len(messages) + 1, "a message was dropped from the prompt")
        self.assertEqual(upstream[0], {"role": "system", "content": "You are concise."})
        for sent, stored in zip(upstream[1:], messages):
            self.assertEqual(sent["role"], stored["role"])
            self.assertEqual(sent["content"], stored["content"], "history was truncated before the engine")

        for model_id, context in catalogue_contexts().items():
            if context is None:
                continue
            self.assertGreaterEqual(
                context, words + self.reply_cap(),
                "%s declares context %d: too small for %d tokens of history plus a %d-token reply"
                % (model_id, context, words, self.reply_cap()))

    def test_the_catalogue_context_is_not_the_reply_cap(self):
        contexts = {model: value for model, value in catalogue_contexts().items() if value is not None}
        self.assertEqual(len(contexts), 1, "exactly one catalogue entry declares a llama.cpp context")
        model_id, context = next(iter(contexts.items()))
        self.assertEqual(4096, self.reply_cap())
        # A window equal to the reply cap leaves no room for history at all: -c and max_tokens are
        # different numbers and the catalogue must not conflate them.
        self.assertGreaterEqual(context, 2 * self.reply_cap(),
                                "%s conflates the engine context with one maximum reply" % model_id)


def write_shim(path, body):
    path.write_text("#!/bin/bash\n" + body)
    path.chmod(0o755)


# Everything omdroid-ai.sh reads from its own directory (AI_DIR): the script, the proxy it starts,
# the prefix-state helper it sources, and the key module and catalogue it runs to derive the key.
# A harness stages all of them with the guest path rewritten, so a helper added beside the script
# is one line here - the fixture then keeps exercising the real derivation instead of silently
# prefilling because a sibling is missing.
AI_DIR_FILES = ("omdroid-ai.sh", "qwen-demo-server.py", "omdroid-prefix-state.sh", "prefix_state_key.py",
                "models.json")


def stage_ai(stage):
    """Copy the ai tree into `stage` as the guest sees it, `/etc/phoshdroid/ai` -> `stage`."""
    for name in AI_DIR_FILES:
        text = (AI / name).read_text().replace("/etc/phoshdroid/ai", str(stage))
        (stage / name).write_text(text)


class GuestScript(unittest.TestCase):
    """omdroid-ai.sh with the binaries replaced by shims that record what they were given."""

    def setUp(self):
        self.root = Path(tempfile.mkdtemp(dir=TMP))
        self.home = self.root / "home"
        self.stage = self.root / "ai"
        self.socket = self.root / "runtime/llama.sock"
        self.socket.parent.mkdir()
        (self.stage / "bin").mkdir(parents=True)
        (self.home / ".local/bin").mkdir(parents=True)
        (self.home / ".config/omdroid").mkdir(parents=True)
        self.model_dir = self.home / "models" / MODEL_DIR_NAME
        self.model_dir.mkdir(parents=True)
        (self.home / ".config/omdroid/ai-model").write_text(MODEL_DIR_NAME + "\n")
        self.gguf = self.model_dir / MODEL_FILE_NAME
        self.gguf.write_bytes(b"GGUF")
        stage_ai(self.stage)
        self.script = self.stage / "omdroid-ai.sh"
        bin_ = self.home / ".local/bin"
        real_python = shutil.which("python3")
        write_shim(bin_ / "python3", f"""case "$*" in
  *"-m pip --version"*) exit 0 ;;
  *qwen-demo-server.py*) printf '%s\\n' "$0" > "$HOME/proxy-python"; printf '%s\\n' "$@" > "$HOME/proxy-argv"; exec sleep 30 ;;
esac
exec {real_python} "$@"
""")
        # The catch-up runs its proxy inside the offline private Python environment.
        # Keep this argv fixture there too; otherwise a real venv bypasses the shim.
        private_python = self.home / ".local/share/omdroid/python/bin/python3"
        private_python.parent.mkdir(parents=True)
        private_python.symlink_to(bin_ / "python3")
        write_shim(bin_ / "llama-server", """printf '%s\\n' "$@" > "$HOME/llama-argv"
env | grep '^GGML_MOE_' | sort > "$HOME/llama-env"
echo "LD_PRELOAD=${LD_PRELOAD:-unset}" >> "$HOME/llama-env"
echo x >> "$HOME/llama-launches"
case "${SHIM_MODE:-}" in kill9) kill -9 $$ ;; esac
# exec, so a SIGTERM from the script's release watcher reaches this process directly
if [ "${SHIM_LLAMA_SLEEP:-0}" = "1" ]; then exec sleep 30; fi
exit 0
""")
        write_shim(bin_ / "vulkan_tf", """printf '%s\\n' "$@" > "$HOME/tf-argv"
exit 0
""")
        write_shim(bin_ / "getconf", """[ "$1" = PAGESIZE ] && { echo "${SHIM_PAGESIZE:-4096}"; exit 0; }
exec /usr/bin/getconf "$@"
""")

    def write_launch_file(self, transform=None):
        text = GOLDEN.read_text().replace(GOLDEN_MODEL, str(self.gguf)).replace(GOLDEN_SOCKET, str(self.socket))
        if transform:
            text = transform(text)
        (self.home / ".config/omdroid/ai-engine").write_text(text)
        return text

    def script_env(self, **env_extra):
        env = {"HOME": str(self.home), "PATH": os.environ.get("PATH", "/usr/bin:/bin"), "LANG": "C.UTF-8"}
        env.update(env_extra)
        return env

    def run_script(self, **env_extra):
        return subprocess.run(
            ["bash", str(self.script)], env=self.script_env(**env_extra), capture_output=True, text=True, timeout=60
        )

    def read_lines(self, name):
        p = self.home / name
        return p.read_text().splitlines() if p.exists() else None

    def test_the_launch_file_becomes_exactly_that_argv_and_pager_environment(self):
        text = self.write_launch_file()
        result = self.run_script()
        self.assertEqual(result.returncode, 0, result.stderr)
        expected_args = [l[len("arg="):] for l in text.splitlines() if l.startswith("arg=")]
        # The launch file's arguments in order, then the one the script adds: where the engine keeps
        # the prefix state the proxy saves and restores.
        kv_dir = self.home / ".cache/omdroid/engine-kv"
        self.assertEqual(self.read_lines("llama-argv"), expected_args + ["--slot-save-path", str(kv_dir) + "/"])
        self.assertIn(str(self.socket), expected_args, "the engine starts on the runtime unix socket")
        self.assertNotIn("--port", expected_args, "--port is the explicit TCP fallback only")
        self.assertEqual(self.read_lines("llama-env"), [
            "GGML_MOE_BIAS=0.005", "GGML_MOE_OVERLAP=1", "GGML_MOE_PAGER=1", "GGML_MOE_POOL=64", "GGML_MOE_READERS=4",
            "LD_PRELOAD=unset"])
        proxy = self.read_lines("proxy-argv")
        self.assertEqual(self.read_lines("proxy-python"),
                         [str(self.home / ".local/share/omdroid/python/bin/python3")])
        self.assertEqual(proxy[proxy.index("--engine") + 1], "unix:" + str(self.socket))
        self.assertEqual(proxy[proxy.index("--unix-socket") + 1], "/run/user/1000/omdroid-proxy.sock")
        # The resident-engine control channel travels to the proxy, with the idle timeout it applies.
        control = self.home / ".local/state/omdroid/engine"
        self.assertEqual(proxy[proxy.index("--engine-control") + 1], str(control))
        self.assertEqual(proxy[proxy.index("--engine-idle-timeout") + 1], "900")
        self.assertIsNone(self.read_lines("tf-argv"))

    def test_removes_a_stale_socket_before_starting_the_engine(self):
        self.write_launch_file()
        self.socket.write_text("a killed session left this behind")
        result = self.run_script()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertFalse(self.socket.exists(), "a stale socket file must not survive into the session")

    def test_the_tcp_fallback_flag_rewrites_the_launch_to_loopback(self):
        self.write_launch_file()
        result = self.run_script(OMDROID_AI_ENGINE_TRANSPORT="tcp")
        self.assertEqual(result.returncode, 0, result.stderr)
        args = self.read_lines("llama-argv")
        self.assertEqual(args[args.index("--host") + 1], "127.0.0.1")
        self.assertEqual(args[args.index("--port") + 1], GOLDEN_PORT)
        self.assertEqual(args.count("--host"), 1)
        self.assertEqual(args.count("--port"), 1)
        self.assertNotIn(str(self.socket), args)
        proxy = self.read_lines("proxy-argv")
        self.assertEqual(proxy[proxy.index("--engine") + 1], "http://127.0.0.1:" + GOLDEN_PORT)

    def test_refuses_a_tcp_host_unless_the_fallback_is_explicit(self):
        self.write_launch_file(lambda t: t.replace("arg=" + str(self.socket), "arg=127.0.0.1"))
        self.assert_refused(self.run_script(), "not a unix socket path")
        self.write_launch_file(lambda t: t + "arg=--port\narg=" + GOLDEN_PORT + "\n")
        self.assert_refused(self.run_script(), "refusing --port in a unix socket launch")
        self.assert_refused(self.run_script(OMDROID_AI_ENGINE_TRANSPORT="udp"), "unsupported OMDROID_AI_ENGINE_TRANSPORT")

    def test_without_the_launch_file_the_tensorfold_path_is_unchanged(self):
        result = self.run_script()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.read_lines("tf-argv"), [
            "serve", str(self.model_dir), "--no-pack", "--max-context", "2048", "--host", "127.0.0.1", "--port", "8080"])
        proxy = self.read_lines("proxy-argv")
        self.assertEqual(proxy[proxy.index("--engine") + 1], "http://127.0.0.1:8080")
        self.assertNotIn("--engine-control", proxy, "TensorFold keeps the old lifecycle")
        self.assertIsNone(self.read_lines("llama-argv"))

    def kv_arguments(self):
        argv, proxy = self.read_lines("llama-argv"), self.read_lines("proxy-argv")
        return (argv[argv.index("--slot-save-path") + 1], proxy[proxy.index("--engine-kv-dir") + 1],
                proxy[proxy.index("--engine-kv-key") + 1])

    def test_the_engine_and_the_proxy_are_given_the_same_prefix_state_directory(self):
        self.write_launch_file()
        result = self.run_script()
        self.assertEqual(result.returncode, 0, result.stderr)
        slot_path, kv_dir, key = self.kv_arguments()
        self.assertEqual(kv_dir, str(self.home / ".cache/omdroid/engine-kv"))
        self.assertEqual(slot_path, kv_dir + "/")
        self.assertTrue(Path(kv_dir).is_dir(), "llama-server refuses a slot path that is not a directory")
        self.assertRegex(key, r"^[0-9a-f]{16}$")

    def test_the_prefix_state_key_follows_the_model_and_the_launch_but_not_the_threads(self):
        def key(transform=None):
            self.write_launch_file(transform)
            result = self.run_script()
            self.assertEqual(result.returncode, 0, result.stderr)
            return self.kv_arguments()[2]

        base = key()
        self.assertEqual(key(), base, "the same launch gives the same key on every start")
        docked = lambda t: t.replace("arg=-t\narg=4", "arg=-t\narg=6\narg=-C\narg=c0\narg=--cpu-strict\narg=1")
        self.assertIn("arg=--cpu-strict", docked(GOLDEN.read_text()))
        self.assertEqual(key(docked), base, "a docked start keeps the state the handheld start saved")
        golden = GOLDEN.read_text()
        context = re.search(r"\narg=-c\narg=(\d+)\n", golden).group(1)
        # A different window is a different prefill. Read the value out of the golden instead of
        # hard-coding it, so the fixture can follow the shipped catalogue without breaking this.
        self.assertNotEqual(
            key(lambda t: t.replace("arg=-c\narg=%s" % context, "arg=-c\narg=%d" % (int(context) // 2))), base,
            "a different context window must not meet the saved state")
        self.assertNotEqual(key(lambda t: t.replace("GGML_MOE_BIAS=0.005", "GGML_MOE_BIAS=0.02")), base,
                            "the bias reroutes experts, so it changes what a prefill computes")
        self.gguf.write_bytes(b"GGUF, but another file")
        self.assertNotEqual(key(), base, "a replaced model file never meets the old state")

    def test_a_launch_file_that_names_its_own_slot_directory_is_respected(self):
        own = self.root / "own-kv"
        own.mkdir()
        self.write_launch_file(lambda t: t.rstrip("\n") + "\narg=--slot-save-path\narg=%s\n" % own)
        result = self.run_script()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.read_lines("llama-argv").count("--slot-save-path"), 1)
        slot_path, kv_dir, _ = self.kv_arguments()
        self.assertEqual((slot_path, kv_dir), (str(own), str(own)))

    def test_without_a_state_directory_the_engine_starts_as_it_did(self):
        (self.home / ".cache").write_text("a file where the directory should be")
        text = self.write_launch_file()
        result = self.run_script()
        self.assertEqual(result.returncode, 0, result.stderr)
        expected_args = [l[len("arg="):] for l in text.splitlines() if l.startswith("arg=")]
        self.assertEqual(self.read_lines("llama-argv"), expected_args)
        self.assertNotIn("--engine-kv-dir", self.read_lines("proxy-argv"))
        self.assertIn("no prefix state directory", result.stderr)

    def test_the_engine_is_started_once_and_kept_across_the_session(self):
        self.write_launch_file()
        result = self.run_script()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.read_lines("llama-launches"), ["x"], "one engine start per session, never one per message")

    def test_a_released_engine_is_stopped_and_relaunched_for_the_next_message(self):
        self.write_launch_file()
        proc = subprocess.Popen(
            ["bash", str(self.script)], env=self.script_env(SHIM_LLAMA_SLEEP="1"),
            stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True,
        )
        ctl = self.home / ".local/state/omdroid/engine"
        try:
            deadline = time.monotonic() + 20
            while not (self.home / "llama-launches").exists() and time.monotonic() < deadline:
                time.sleep(0.05)
            self.assertTrue((ctl / "engine.pid").exists(), "the script records the engine pid it started")
            (ctl / "engine.release").write_text("1\n")
            # The watcher polls once a second and stops the sleeping engine.
            deadline = time.monotonic() + 15
            while (ctl / "engine.pid").exists() and time.monotonic() < deadline:
                time.sleep(0.1)
            self.assertFalse((ctl / "engine.pid").exists(), "a released engine is stopped")
            self.assertIsNone(proc.poll(), "the session stays up while the engine is released")
            (ctl / "engine.want").write_text("1\n")
            deadline = time.monotonic() + 20
            while time.monotonic() < deadline:
                launches = self.read_lines("llama-launches") or []
                if len(launches) >= 2:
                    break
                time.sleep(0.1)
            self.assertEqual(
                self.read_lines("llama-launches"), ["x", "x"], "the next message relaunches the engine"
            )
        finally:
            proc.send_signal(signal.SIGTERM)
            proc.communicate(timeout=30)
        log = self.home / ".local/state/omdroid/ai.log"
        text = log.read_text() if log.exists() else ""
        self.assertIn("engine released after", text)
        self.assertIn("relaunching llama-server", text)

    def assert_refused(self, result, needle):
        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertIn(needle, result.stderr)
        self.assertIsNone(self.read_lines("llama-argv"), "llama-server must not start")

    def test_refuses_a_16_kib_page_kernel_before_starting_anything(self):
        self.write_launch_file()
        self.assert_refused(self.run_script(SHIM_PAGESIZE="16384"), "the kernel page size is 16384 bytes")
        self.assertIsNone(self.read_lines("proxy-argv"))

    def test_refuses_a_launch_file_without_no_repack(self):
        self.write_launch_file(lambda t: t.replace("arg=-nr\n", ""))
        self.assert_refused(self.run_script(), "without -lm mmap -nr")

    def test_refuses_a_launch_file_without_mmap_loading(self):
        self.write_launch_file(lambda t: t.replace("arg=mmap\n", "arg=none\n"))
        self.assert_refused(self.run_script(), "without -lm mmap -nr")

    def test_refuses_a_missing_gguf(self):
        self.write_launch_file()
        self.gguf.unlink()
        self.assert_refused(self.run_script(), "GGUF not found")

    def test_refuses_a_bad_port_or_backend(self):
        self.write_launch_file(lambda t: t.replace("port=" + GOLDEN_PORT, "port=80x"))
        self.assert_refused(self.run_script(), "invalid port")
        self.write_launch_file(lambda t: t.replace("backend=llamacpp", "backend=vllm"))
        self.assert_refused(self.run_script(), "unsupported backend")

    def test_exports_only_pager_keys(self):
        self.write_launch_file(lambda t: t + "env=LD_PRELOAD=/tmp/x.so\nenv=GGML_MOE_bad=1\n")
        result = self.run_script()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("ignoring unknown line", result.stderr)
        self.assertIn("ignoring invalid key", result.stderr)
        self.assertIn("LD_PRELOAD=unset", self.read_lines("llama-env"))

    def test_a_sigkilled_server_explains_the_likely_cause(self):
        self.write_launch_file()
        result = self.run_script(SHIM_MODE="kill9")
        self.assertEqual(result.returncode, 137)
        self.assertIn("low-memory killer", result.stderr)


def qemu_ready():
    reg = Path("/proc/sys/fs/binfmt_misc/qemu-aarch64")
    try:
        enabled = reg.read_text().splitlines()[0].strip() == "enabled"
    except OSError:
        enabled = False
    return enabled and (SYSROOT / "lib/ld-linux-aarch64.so.1").exists() and FIXTURE.is_file()


class RecordingEngine(BaseHTTPRequestHandler):
    """llama-server's shape with a recorder: /v1/models, /health, and streamed completions with timings."""

    protocol_version = "HTTP/1.1"
    requests = []
    ready = True
    prompt_tokens = 512
    cached_tokens = 480
    # The stand-in for --slot-save-path and the slot behind it: what was saved, what was loaded back.
    slot_dir = None
    slot_tokens = 982
    events = []
    restored = False
    refuse_restore = False
    reuse_restored = True

    @classmethod
    def reset(cls, ready=True):
        cls.requests = []
        cls.ready = ready
        cls.prompt_tokens, cls.cached_tokens = 512, 480
        cls.slot_dir = None
        cls.slot_tokens = 982
        cls.events = []
        cls.restored = False
        cls.refuse_restore = False
        cls.reuse_restored = True

    def _slot(self, action, filename):
        cls = RecordingEngine
        cls.events.append("%s %s" % (action, filename))
        path = Path(cls.slot_dir) / filename if cls.slot_dir else None
        if path is None:
            self._send_json(501, {"error": {"message": "This server does not support slots action."}})
        elif action == "save":
            path.write_bytes(b"KV" * 4096)
            self._send_json(200, {"id_slot": 0, "filename": filename, "n_saved": cls.slot_tokens,
                                  "n_written": 8192, "timings": {"save_ms": 1.5}})
        elif action == "restore" and path.is_file() and not cls.refuse_restore:
            cls.restored = True
            self._send_json(200, {"id_slot": 0, "filename": filename, "n_restored": cls.slot_tokens,
                                  "n_read": path.stat().st_size, "timings": {"restore_ms": 1.5}})
        else:
            self._send_json(400, {"error": {"message": "Unable to restore slot, invalid slot save file"}})

    def log_message(self, fmt, *args):
        pass

    def _send_json(self, code, payload):
        body = json.dumps(payload).encode()
        self.send_response(code)
        self.send_header("content-type", "application/json")
        self.send_header("content-length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        if self.path == "/v1/models":
            if not RecordingEngine.ready:
                self._send_json(503, {"error": "loading"})
                return
            self._send_json(200, {"object": "list", "data": [{"id": MODEL_DIR_NAME}]})
        elif self.path == "/health":
            self._send_json(200 if RecordingEngine.ready else 503, {"status": "ok" if RecordingEngine.ready else "loading"})
        else:
            self._send_json(404, {"error": "not found"})

    def do_POST(self):
        request = json.loads(self.rfile.read(int(self.headers.get("content-length") or 0)) or b"{}")
        if self.path.startswith("/slots/0?action="):
            self._slot(self.path.split("=", 1)[1], request.get("filename") or "")
            return
        RecordingEngine.requests.append(request)
        RecordingEngine.events.append("completion")
        evaluated, cached = RecordingEngine.prompt_tokens, RecordingEngine.cached_tokens
        if RecordingEngine.restored and RecordingEngine.reuse_restored:
            # llama-server evaluates only the tail of a prompt whose prefix is already in the slot.
            evaluated, cached = 4, RecordingEngine.slot_tokens - 4
        self.send_response(200)
        self.send_header("content-type", "text/event-stream")
        self.send_header("transfer-encoding", "chunked")
        self.send_header("connection", "close")
        self.end_headers()
        frames = [
            b'data: {"choices":[{"index":0,"delta":{"role":"assistant","content":"ok"}}]}\n\n',
            b'data: {"choices":[{"index":0,"delta":{},"finish_reason":"stop"}],"timings":{"prompt_n":%d,"cache_n":%d}}\n\n'
            % (evaluated, cached),
            b"data: [DONE]\n\n",
        ]
        try:
            for frame in frames:
                self.wfile.write(b"%x\r\n" % len(frame) + frame + b"\r\n")
                self.wfile.flush()
                time.sleep(0.005)
            self.wfile.write(b"0\r\n\r\n")
            self.wfile.flush()
        except (BrokenPipeError, ConnectionResetError, OSError):
            pass


class EngineLifecycle(unittest.TestCase):
    """EngineState against a live engine: idle release, cold wake, warm-up."""

    def setUp(self):
        RecordingEngine.reset()
        self.stub = ThreadingHTTPServer(("127.0.0.1", 0), RecordingEngine)
        threading.Thread(target=self.stub.serve_forever, daemon=True).start()
        self.addCleanup(self.stub.server_close)
        self.addCleanup(self.stub.shutdown)
        self.control = Path(tempfile.mkdtemp(dir=TMP))
        self.engine = "http://127.0.0.1:%d" % self.stub.server_address[1]

    def state(self, idle=900.0, start=5.0):
        return qds.EngineState(
            self.engine, str(self.control), idle_timeout_s=idle, start_timeout_s=start, log=lambda *_: None
        )

    def test_idle_release_needs_the_whole_timeout_and_a_warm_engine(self):
        state = self.state(idle=30.0)
        state.state = qds.ENGINE_STATE_WARM
        state.last_request_at = 1000.0
        self.assertFalse(state.should_release(now=1029.0))
        self.assertTrue(state.should_release(now=1030.0))
        state.state = qds.ENGINE_STATE_COLD
        self.assertFalse(state.should_release(now=2000.0), "a cold engine is not released twice")
        self.assertFalse(self.state(idle=0).should_release(now=100_000.0), "0 keeps the engine resident")

    def test_an_engine_generating_a_turn_is_never_released_under_it(self):
        state = self.state(idle=0.1)
        state.state = qds.ENGINE_STATE_WARM
        state.begin_stream()
        state.last_request_at = time.monotonic() - 10
        self.assertFalse(state.should_release(), "a slow generation is work, not idleness")
        state.note_turn({"ttft_s": 0.1})
        state.state = qds.ENGINE_STATE_WARM
        state.last_request_at = time.monotonic() - 10
        self.assertTrue(state.should_release())

    def test_release_writes_the_marker_and_turns_cold(self):
        state = self.state()
        state.state = qds.ENGINE_STATE_WARM
        self.assertTrue(state.release())
        self.assertEqual(state.state, qds.ENGINE_STATE_COLD)
        self.assertTrue((self.control / "engine.release").exists())
        self.assertFalse(state.release())

    def test_the_watchdog_releases_an_idle_engine_by_itself(self):
        state = self.state(idle=0.2)
        state.state = qds.ENGINE_STATE_WARM
        state.last_request_at = time.monotonic() - 1.0
        state.start(warmup=False)
        try:
            # release() writes the marker first and flips the state last, so wait for both: polling
            # the file alone can return in the microseconds between the two.
            deadline = time.monotonic() + 5
            while time.monotonic() < deadline:
                if state.state == qds.ENGINE_STATE_COLD and (self.control / "engine.release").exists():
                    break
                time.sleep(0.05)
        finally:
            state.stop()
        self.assertTrue((self.control / "engine.release").exists(), "the watchdog never released the engine")
        self.assertEqual(state.state, qds.ENGINE_STATE_COLD)

    def test_a_cold_engine_is_woken_by_asking_the_session_for_it(self):
        state = self.state()
        state.state = qds.ENGINE_STATE_COLD
        RecordingEngine.ready = False  # the engine is really gone, as after a release
        outcome = {}

        def wake():
            outcome["ready"] = state.ensure_ready()

        worker = threading.Thread(target=wake, daemon=True)
        worker.start()
        deadline = time.monotonic() + 10
        while not (self.control / "engine.want").exists() and time.monotonic() < deadline:
            time.sleep(0.02)
        self.assertTrue((self.control / "engine.want").exists(), "the script relaunches on this file")
        RecordingEngine.ready = True
        worker.join(timeout=15)
        self.assertFalse(worker.is_alive())
        self.assertTrue(outcome.get("ready"))
        self.assertEqual(state.state, qds.ENGINE_STATE_WARM)

    def test_an_engine_that_never_answers_is_not_reported_warm(self):
        state = qds.EngineState(
            "http://127.0.0.1:1", str(self.control), idle_timeout_s=900, start_timeout_s=0.4, log=lambda *_: None
        )
        self.assertFalse(state.ensure_ready())
        self.assertNotEqual(state.state, qds.ENGINE_STATE_WARM)

    def test_the_warm_up_is_the_first_request_and_carries_the_stable_prefix(self):
        state = self.state()
        self.assertTrue(state.warm_up())
        self.assertEqual(state.state, qds.ENGINE_STATE_WARM)
        body = RecordingEngine.requests[0]
        self.assertEqual(body["messages"][0], {"role": "system", "content": qds.warmup_system_prompt()})
        self.assertEqual(body["max_tokens"], 1)
        self.assertIs(body["cache_prompt"], True)
        self.assertIs(body["stream"], True)
        self.assertIsNotNone(state.warmup_ttft_s, "the cold TTFT is telemetry")
        self.assertEqual(state.warmup_prompt_tokens, RecordingEngine.prompt_tokens)

    # -- the prefix state on disk: prefilled once, loaded on every later engine launch --------------

    def kv_state(self, key="0123456789abcdef"):
        if RecordingEngine.slot_dir is None:
            RecordingEngine.slot_dir = Path(tempfile.mkdtemp(dir=TMP))
        RecordingEngine.prompt_tokens, RecordingEngine.cached_tokens = 982, 0  # a cold prefill of the prefix
        self.logs = []
        return qds.EngineState(
            self.engine, str(self.control), idle_timeout_s=900, start_timeout_s=5.0,
            log=self.logs.append, kv_dir=str(RecordingEngine.slot_dir), kv_key=key,
        )

    def new_session(self):
        """What a later start looks like to the engine: an empty slot, and the files still on disk."""
        RecordingEngine.events = []
        RecordingEngine.restored = False
        return self.kv_state()

    def state_files(self):
        return sorted(p.name for p in RecordingEngine.slot_dir.iterdir())

    def assert_digest_matches(self, name):
        saved = RecordingEngine.slot_dir / name
        recorded = (RecordingEngine.slot_dir / (name + ".sha256")).read_text().split()[0]
        self.assertEqual(recorded, hashlib.sha256(saved.read_bytes()).hexdigest())

    def test_the_first_start_prefills_the_prefix_and_saves_it(self):
        state = self.kv_state()
        self.assertTrue(state.warm_up())
        name = state.prefix_state_name()
        self.assertEqual(RecordingEngine.events, ["completion", "save %s.part" % name])
        self.assertEqual(self.state_files(), [name, name + ".sha256"], "renamed into place, nothing partial left")
        self.assert_digest_matches(name)
        self.assertEqual(state.snapshot()["prefix_state"]["source"], "prefill")

    def test_a_later_start_loads_the_prefix_from_disk_instead_of_prefilling_it(self):
        self.kv_state().warm_up()
        state = self.new_session()
        self.assertTrue(state.warm_up())
        name = state.prefix_state_name()
        self.assertEqual(RecordingEngine.events, ["restore " + name, "completion"],
                         "loaded first, proved by the same warm-up request, and not written again")
        self.assertEqual(state.warmup_prompt_tokens, 4, "only the tail of the prompt was evaluated")
        prefix_state = state.snapshot()["prefix_state"]
        self.assertEqual((prefix_state["source"], prefix_state["tokens"]), ("disk", 982))
        self.assertEqual(state.state, qds.ENGINE_STATE_WARM)

    def test_a_state_file_that_fails_its_digest_is_never_offered_to_the_engine(self):
        first = self.kv_state()
        first.warm_up()
        name = first.prefix_state_name()
        (RecordingEngine.slot_dir / name).write_bytes(b"not what was saved")
        state = self.new_session()
        self.assertTrue(state.warm_up())
        self.assertEqual(RecordingEngine.events, ["completion", "save %s.part" % name], "prefilled and saved again")
        self.assertIn("does not match its digest", "\n".join(self.logs))
        self.assert_digest_matches(name)

    def test_a_restored_state_the_engine_does_not_reuse_is_prefilled_and_replaced(self):
        self.kv_state().warm_up()
        state = self.new_session()
        RecordingEngine.reuse_restored = False  # the prompt no longer tokenises to what the file holds
        self.assertTrue(state.warm_up())
        name = state.prefix_state_name()
        self.assertEqual(RecordingEngine.events, ["restore " + name, "completion", "save %s.part" % name])
        self.assertIn("was not reused", "\n".join(self.logs))
        self.assertEqual(state.snapshot()["prefix_state"]["source"], "prefill")
        self.assert_digest_matches(name)

    def test_an_engine_that_refuses_the_state_still_warms_up(self):
        self.kv_state().warm_up()
        state = self.new_session()
        RecordingEngine.refuse_restore = True
        self.assertTrue(state.warm_up())
        name = state.prefix_state_name()
        self.assertEqual(RecordingEngine.events, ["restore " + name, "completion", "save %s.part" % name])
        self.assertEqual(state.state, qds.ENGINE_STATE_WARM)

    def test_another_model_or_prompt_never_gets_this_state(self):
        first = self.kv_state(key="aaaaaaaaaaaaaaaa")
        first.warm_up()
        RecordingEngine.events = []
        RecordingEngine.restored = False
        other = self.kv_state(key="bbbbbbbbbbbbbbbb")
        self.assertNotEqual(other.prefix_state_name(), first.prefix_state_name())
        self.assertNotEqual(other.prefix_state_name("another prompt"), other.prefix_state_name())
        self.assertTrue(other.warm_up())
        self.assertEqual([e.split()[0] for e in RecordingEngine.events], ["completion", "save"])
        name = other.prefix_state_name()
        self.assertEqual(self.state_files(), [name, name + ".sha256"], "one state on disk, the one in use")

    def test_a_slot_another_request_reached_is_not_kept(self):
        state = self.kv_state()
        RecordingEngine.slot_tokens = 1400  # a chat got into the slot between the warm-up and the save
        self.assertTrue(state.warm_up())
        self.assertEqual(self.state_files(), [], "a conversation is never written to the state directory")
        self.assertIn("the slot holds 1400 tokens", "\n".join(self.logs))
        self.assertEqual(state.state, qds.ENGINE_STATE_WARM)

    def test_a_second_warm_up_in_one_engine_life_neither_restores_nor_saves(self):
        state = self.kv_state()
        state.warm_up()
        RecordingEngine.events = []
        self.assertTrue(state.warm_up())
        self.assertEqual(RecordingEngine.events, ["completion"])

    def wake(self, state, between):
        outcome = {}
        worker = threading.Thread(target=lambda: outcome.update(ready=state.ensure_ready()), daemon=True)
        worker.start()
        between()
        RecordingEngine.ready = True
        worker.join(timeout=15)
        self.assertFalse(worker.is_alive())
        self.assertTrue(outcome.get("ready"))

    def test_a_relaunched_engine_gets_the_prefix_back_before_the_message(self):
        state = self.kv_state()
        (self.control / "engine.pid").write_text("100\n")
        state.warm_up()
        self.assertTrue(state.release())
        RecordingEngine.ready = False
        RecordingEngine.events = []
        RecordingEngine.restored = False

        def relaunch():
            deadline = time.monotonic() + 10
            while not (self.control / "engine.want").exists() and time.monotonic() < deadline:
                time.sleep(0.02)
            (self.control / "engine.pid").write_text("200\n")  # the script started a new process

        self.wake(state, relaunch)
        self.assertEqual(RecordingEngine.events, ["restore " + state.prefix_state_name()])
        self.assertEqual(state.snapshot()["prefix_state"]["source"], "disk")

    def test_an_engine_that_kept_its_process_keeps_its_slot(self):
        state = self.kv_state()
        (self.control / "engine.pid").write_text("100\n")
        state.warm_up()
        RecordingEngine.events = []
        RecordingEngine.ready = False  # one slow probe: the process was swapped out while the phone dozed
        self.wake(state, lambda: time.sleep(0.5))
        self.assertEqual(RecordingEngine.events, [], "the conversation in the slot is not replaced by the prefix")

    def test_without_a_state_directory_the_warm_up_is_what_it_was(self):
        state = self.state()
        self.assertTrue(state.warm_up())
        self.assertEqual(RecordingEngine.events, ["completion"])
        self.assertEqual(state.snapshot()["prefix_state"], {})

    # -- the idle conversation ------------------------------------------------------------------
    def agent_turn(self, state, system=None, finished=True):
        """What the proxy tells the state around one turn: the request, the stream, its end."""
        system = qds.warmup_system_prompt() if system is None else system
        state.note_slot({"messages": [{"role": "system", "content": system}, {"role": "user", "content": "hello"}]})
        state.begin_stream()
        if finished:
            state.note_turn({})
        RecordingEngine.slot_tokens = 1400  # the slot now holds the prefix and a conversation

    def talked_state(self, idle=0.01):
        state = self.kv_state()
        state.conversation_idle_s = idle
        (self.control / "engine.pid").write_text("100\n")
        state.warm_up()
        self.agent_turn(state)
        RecordingEngine.events = []
        if idle < 1:
            time.sleep(idle * 3)  # the engine has now been quiet for longer than the save wait
        return state

    def test_an_idle_conversation_is_written_once_per_turn(self):
        state = self.talked_state()
        self.assertTrue(state.conversation_save_due(now=time.monotonic() + 1))
        saved = state.save_conversation()
        self.assertFalse(state.conversation_save_due(now=time.monotonic() + 1), "the slot on disk is the slot in memory")
        self.assertIsNone(state.save_conversation())
        name = state.conversation_state_name()
        self.assertEqual(RecordingEngine.events, ["save %s.part" % name])
        self.assertEqual(saved["tokens"], 1400)
        prefix = state.prefix_state_name()
        self.assertEqual(self.state_files(), sorted([name, name + ".sha256", prefix, prefix + ".sha256"]))
        self.assert_digest_matches(name)
        self.assertEqual(state.snapshot()["conversation_state"]["tokens"], 1400)

    def test_a_conversation_is_not_written_before_the_engine_has_been_quiet(self):
        state = self.talked_state(idle=60.0)
        self.assertFalse(state.conversation_save_due())
        self.assertIsNone(state.save_conversation())
        self.assertEqual(RecordingEngine.events, [])

    def test_a_turn_that_is_still_being_generated_is_not_written(self):
        state = self.talked_state()
        self.agent_turn(state, finished=False)
        self.assertFalse(state.conversation_save_due(now=time.monotonic() + 1))

    def test_a_slot_that_does_not_start_with_the_prefix_is_not_written(self):
        state = self.talked_state()
        self.agent_turn(state, system="You are a pirate.")
        self.assertFalse(state.conversation_save_due(now=time.monotonic() + 1))
        self.assertIsNone(state.save_conversation(force=True))

    def test_a_warm_up_alone_leaves_nothing_to_write(self):
        state = self.kv_state()
        state.conversation_idle_s = 0.01
        state.warm_up()
        self.assertFalse(state.conversation_save_due(now=time.monotonic() + 1))

    def test_a_later_start_loads_the_conversation_and_sends_no_warm_up(self):
        self.talked_state().save_conversation()
        state = self.new_session()
        self.assertTrue(state.warm_up())
        self.assertEqual(
            RecordingEngine.events, ["restore " + state.conversation_state_name()],
            "a warm-up request would cut the restored slot back to the prefix",
        )
        snapshot = state.snapshot()
        self.assertEqual(snapshot["state"], "warm")
        self.assertEqual(snapshot["prefix_state"]["source"], "conversation")
        self.assertEqual(snapshot["prefix_state"]["tokens"], 1400)
        self.assertFalse(state.conversation_save_due(now=time.monotonic() + 1), "nothing new to write")

    def test_a_conversation_file_that_fails_its_digest_falls_back_to_the_prefix(self):
        first = self.talked_state()
        first.save_conversation()
        name = first.conversation_state_name()
        (RecordingEngine.slot_dir / name).write_bytes(b"not what was saved")
        state = self.new_session()
        self.assertTrue(state.warm_up())
        self.assertEqual(RecordingEngine.events, ["restore " + state.prefix_state_name(), "completion"])
        self.assertEqual(state.snapshot()["prefix_state"]["source"], "disk")
        self.assertNotIn(name, self.state_files())
        self.assertNotIn(name + ".sha256", self.state_files())

    def test_an_engine_that_refuses_the_conversation_still_gets_the_prefix(self):
        first = self.talked_state()
        first.save_conversation()
        state = self.new_session()
        refused = state.conversation_state_name()
        original = RecordingEngine._slot

        def refuse_the_conversation(handler, action, filename):
            if action == "restore" and filename == refused:
                RecordingEngine.events.append("refused " + filename)
                handler._send_json(400, {"error": {"message": "Unable to restore slot, invalid slot save file"}})
            else:
                original(handler, action, filename)

        RecordingEngine._slot = refuse_the_conversation
        self.addCleanup(setattr, RecordingEngine, "_slot", original)
        self.assertTrue(state.warm_up())
        self.assertEqual(
            RecordingEngine.events, ["refused " + refused, "restore " + state.prefix_state_name(), "completion"]
        )
        self.assertNotIn(refused, self.state_files())

    def test_a_relaunched_engine_gets_the_conversation_back_before_the_message(self):
        state = self.talked_state()
        state.save_conversation()
        self.assertTrue(state.release())
        RecordingEngine.ready = False
        RecordingEngine.events = []
        RecordingEngine.restored = False

        def relaunch():
            deadline = time.monotonic() + 10
            while not (self.control / "engine.want").exists() and time.monotonic() < deadline:
                time.sleep(0.02)
            (self.control / "engine.pid").write_text("200\n")

        self.wake(state, relaunch)
        self.assertEqual(RecordingEngine.events, ["restore " + state.conversation_state_name()])
        self.assertEqual(state.snapshot()["prefix_state"]["source"], "conversation")

    def test_an_idle_release_shorter_than_the_save_wait_writes_the_conversation_first(self):
        state = self.talked_state(idle=60.0)
        state.idle_timeout_s = 0.01
        time.sleep(0.05)
        state._idle_tick()
        self.assertEqual(RecordingEngine.events, ["save %s.part" % state.conversation_state_name()])
        self.assertTrue((self.control / "engine.release").exists())
        self.assertEqual(state.snapshot()["state"], "cold")

    def test_deleting_a_chat_drops_the_saved_conversation_and_does_not_write_it_again(self):
        state = self.talked_state()
        state.save_conversation()
        name = state.conversation_state_name()
        self.agent_turn(state)
        state.drop_conversation()
        self.assertNotIn(name, self.state_files())
        self.assertNotIn(name + ".sha256", self.state_files())
        self.assertFalse(state.conversation_save_due(now=time.monotonic() + 1), "the slot may still hold the deleted chat")
        self.assertEqual(state.snapshot()["conversation_state"], {})
        self.agent_turn(state)
        self.assertTrue(state.conversation_save_due(now=time.monotonic() + 1), "another turn has replaced it")

    def test_a_new_prefix_state_drops_a_conversation_built_on_another_one(self):
        RecordingEngine.slot_dir = Path(tempfile.mkdtemp(dir=TMP))
        stale = RecordingEngine.slot_dir / "conversation-ffffffffffffffff-0000000000000000.bin"
        stale.write_bytes(b"another model")
        (RecordingEngine.slot_dir / (stale.name + ".sha256")).write_text("0  %s\n" % stale.name)
        state = self.kv_state()
        state.warm_up()
        prefix = state.prefix_state_name()
        self.assertEqual(self.state_files(), [prefix, prefix + ".sha256"])


class WarmEngineThroughTheProxy(unittest.TestCase):
    """The proxy over a warm EngineState: status, prefix stability, telemetry, release and wake."""

    def setUp(self):
        RecordingEngine.reset()
        self.stub = ThreadingHTTPServer(("127.0.0.1", 0), RecordingEngine)
        threading.Thread(target=self.stub.serve_forever, daemon=True).start()
        self.addCleanup(self.stub.server_close)
        self.addCleanup(self.stub.shutdown)
        self.control = Path(tempfile.mkdtemp(dir=TMP))
        self.engine = "http://127.0.0.1:%d" % self.stub.server_address[1]
        self.state = qds.EngineState(self.engine, str(self.control), idle_timeout_s=900, log=lambda *_: None)
        proxy_state = self.state

        class Proxy(qds.Handler):
            engine = self.engine
            store = qds.ChatStore()
            models_json_path = str(AI / "models.json")
            engine_state = proxy_state

            def log_message(self, fmt, *args):
                pass

        self.proxy = ThreadingHTTPServer(("127.0.0.1", 0), Proxy)
        threading.Thread(target=self.proxy.serve_forever, daemon=True).start()
        self.addCleanup(self.proxy.server_close)
        self.addCleanup(self.proxy.shutdown)

    def get(self, path):
        conn = http.client.HTTPConnection("127.0.0.1", self.proxy.server_address[1], timeout=30)
        try:
            conn.request("GET", path)
            resp = conn.getresponse()
            return resp.status, json.loads(resp.read() or b"{}")
        finally:
            conn.close()

    def turn(self, prompt, agent=True, chat_id=None):
        body = {"prompt": prompt, "agent": agent}
        if chat_id:
            body["chat_id"] = chat_id
        conn = http.client.HTTPConnection("127.0.0.1", self.proxy.server_address[1], timeout=60)
        try:
            conn.request("POST", "/api/chat/stream", body=json.dumps(body), headers={"content-type": "application/json"})
            resp = conn.getresponse()
            if resp.status != 200:
                self.fail("chat stream answered %s: %s" % (resp.status, resp.read()))
            chat = resp.getheader("x-chat-id")
            read_sse(resp)
            return chat
        finally:
            conn.close()

    def test_status_is_503_until_the_warm_up_has_run_then_200(self):
        code, body = self.get("/api/status")
        self.assertEqual(code, 503)
        self.assertEqual(body["engine_state"], "loading")
        self.state.warm_up()
        code, body = self.get("/api/status")
        self.assertEqual(code, 200)
        self.assertEqual(body["engine_state"], "warm")
        self.assertEqual(body["model"], MODEL_DIR_NAME)

    def test_two_turns_in_one_chat_send_a_byte_identical_prefix_and_ask_for_the_cache(self):
        self.state.warm_up()
        chat = self.turn("How do I check free disk space?")
        self.turn("And what about the size of a folder?", chat_id=chat)
        turns = RecordingEngine.requests[1:]
        self.assertEqual(len(turns), 2, RecordingEngine.requests)
        first, second = turns[0]["messages"], turns[1]["messages"]
        self.assertEqual(second[: len(first)], first, "the second turn's prompt must extend the first, byte for byte")
        self.assertIs(turns[0]["cache_prompt"], True)
        self.assertIs(turns[1]["cache_prompt"], True)
        self.assertNotIn(False, [r.get("cache_prompt") for r in RecordingEngine.requests])

    def test_a_turn_records_its_ttft_and_the_prompt_cache_numbers(self):
        self.state.warm_up()
        chat_id = self.turn("Hello")
        code, chat = self.get("/api/chats/" + chat_id)
        self.assertEqual(code, 200)
        stats = [m for m in chat["messages"] if m.get("role") == "assistant"][-1]["stats"]
        self.assertIsNotNone(stats["ttft_s"])
        self.assertEqual(stats["prompt_tokens"], RecordingEngine.prompt_tokens)
        self.assertEqual(stats["cached_tokens"], RecordingEngine.cached_tokens)

    def test_an_agent_turn_leaves_a_slot_worth_keeping_and_a_plain_chat_does_not(self):
        RecordingEngine.slot_dir = Path(tempfile.mkdtemp(dir=TMP))
        self.state.kv_dir = str(RecordingEngine.slot_dir)
        self.state.conversation_idle_s = 0.01
        self.state.warm_up()
        self.assertFalse(self.state.conversation_save_due(now=time.monotonic() + 1))
        self.turn("list my files")
        self.assertTrue(self.state.conversation_save_due(now=time.monotonic() + 1))
        self.turn("hello", agent=False)
        self.assertFalse(
            self.state.conversation_save_due(now=time.monotonic() + 1),
            "a chat without the agent prefix has replaced the slot",
        )

    def test_a_released_engine_reports_cold_and_the_next_message_wakes_it(self):
        self.state.warm_up()
        self.assertTrue(self.state.release())
        RecordingEngine.ready = False  # the session stopped the process, as the release asks
        code, body = self.get("/api/status")
        self.assertEqual(code, 200, "the proxy is still serving the chat")
        self.assertEqual(body["engine_state"], "cold")
        code, models = self.get("/api/models")
        self.assertEqual(code, 200)
        self.assertEqual(models["engine_state"], "cold")
        outcome = {}

        def wake_turn():
            try:
                outcome["chat"] = self.turn("Still there?")
            except Exception as error:  # noqa: BLE001 - reported below
                outcome["error"] = error

        worker = threading.Thread(target=wake_turn, daemon=True)
        worker.start()
        deadline = time.monotonic() + 10
        while not (self.control / "engine.want").exists() and time.monotonic() < deadline:
            time.sleep(0.02)
        self.assertTrue((self.control / "engine.want").exists(), "the session is asked to relaunch the engine")
        RecordingEngine.ready = True
        worker.join(timeout=30)
        self.assertFalse(worker.is_alive(), "the next message must be served once the engine is back")
        self.assertNotIn("error", outcome, outcome.get("error"))
        self.assertTrue(outcome.get("chat"))
        self.assertEqual(self.state.state, qds.ENGINE_STATE_WARM)


@unittest.skipUnless(qemu_ready(), "needs qemu-aarch64 binfmt, an aarch64 sysroot and a qwen4exp fixture GGUF")
class RealLlamaServerThroughTheRealScript(unittest.TestCase):
    """The committed aarch64 llama-server under qemu-user, launched by omdroid-ai.sh from the golden file."""

    def test_loads_with_the_pager_streams_through_the_proxy_and_stops_with_the_session(self):
        root = Path(tempfile.mkdtemp(dir=TMP))
        home, stage = root / "home", root / "ai"
        (stage / "bin").mkdir(parents=True)
        shutil.copy(AI / "bin/llama-server", stage / "bin/llama-server")
        stage_ai(stage)
        model_dir = home / "models" / MODEL_DIR_NAME
        model_dir.mkdir(parents=True)
        (home / ".config/omdroid").mkdir(parents=True)
        (home / ".config/omdroid/ai-model").write_text(MODEL_DIR_NAME + "\n")
        gguf = model_dir / MODEL_FILE_NAME
        gguf.symlink_to(FIXTURE)
        # vulkan_tf is never run on this path, but the script checks the engine directory as before.
        write_shim(stage / "bin/vulkan_tf", "exit 99\n")
        port, proxy_port = free_port(), free_port()
        socket_path = str(root / "llama.sock")
        text = (GOLDEN.read_text().replace(GOLDEN_MODEL, str(gguf))
                .replace("port=" + GOLDEN_PORT, "port=%d" % port)
                .replace(GOLDEN_SOCKET, socket_path))
        (home / ".config/omdroid/ai-engine").write_text(text)
        script = stage / "omdroid-ai.sh"
        script.write_text(script.read_text().replace("--port 8081", "--port %d" % proxy_port))
        env = {"HOME": str(home), "PATH": os.environ.get("PATH", "/usr/bin:/bin"), "LANG": "C.UTF-8",
               "QEMU_LD_PREFIX": str(SYSROOT), "GGML_MOE_STATS": "1"}
        proc = subprocess.Popen(["bash", str(script)], env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                start_new_session=True)
        log = home / ".local/state/omdroid/ai.log"
        health_codes, models_codes = [], []
        try:
            deadline = time.monotonic() + 600
            ready = False
            while time.monotonic() < deadline and proc.poll() is None:
                for path, seen in (("/v1/models", models_codes), ("/health", health_codes)):
                    try:
                        with qds.open_engine("unix:" + socket_path, path, timeout=5) as r:
                            r.read()
                            seen.append(200)
                    except urllib.error.HTTPError as e:
                        seen.append(e.code)
                    except OSError:
                        seen.append(None)
                if health_codes and health_codes[-1] == 200:
                    ready = True
                    break
                time.sleep(0.5)
            self.assertTrue(ready, "llama-server never became healthy; log:\n" + (log.read_text()[-3000:] if log.exists() else ""))
            self.assertTrue(Path(socket_path).is_socket(), "llama-server must listen on the unix socket")
            pairs = list(zip(models_codes, health_codes))
            print("\n[real] (/v1/models, /health) per poll until healthy: %s" % pairs, file=sys.stderr)

            conn = http.client.HTTPConnection("127.0.0.1", proxy_port, timeout=300)
            conn.request("POST", "/api/chat/stream", body=json.dumps({"prompt": "Hello"}),
                         headers={"content-type": "application/json"})
            resp = conn.getresponse()
            self.assertEqual(resp.status, 200)
            text_out, events, done = read_sse(resp, stop_after_tokens=4)
            print("[real] first tokens through the proxy: %r (done=%s)" % (text_out, done), file=sys.stderr)
            self.assertFalse([e for e in events if e.get("type") == "error"], events)
            self.assertTrue(text_out or done, events)
            resp.close()
            conn.close()
            # The hang-up must stop generation in the server itself, not only in the proxy.
            deadline = time.monotonic() + 30
            while "cancel task" not in log.read_text() and time.monotonic() < deadline:
                time.sleep(0.5)
            cancel = [l for l in log.read_text().splitlines() if "cancel task" in l]
            print("[real] after the hang-up: %s" % cancel[:1], file=sys.stderr)
            self.assertTrue(cancel, log.read_text()[-2000:])
        finally:
            # SIGTERM to the script only: its trap stops the engine and the proxy, the way a session stop
            # does, and the tee stays up long enough to log the pager's exit statistics.
            proc.send_signal(signal.SIGTERM)
            try:
                proc.wait(timeout=90)
            except subprocess.TimeoutExpired:
                os.killpg(proc.pid, signal.SIGKILL)
                proc.wait()
        time.sleep(1)
        final_log = log.read_text()
        # llama-server hides the library's INFO lines (the `expert pager: N tensors` registration line needs
        # -lv 4), so the proof that the pager served experts is GGML_MOE_STATS's line at exit.
        stats = [l for l in final_log.splitlines() if l.startswith("moe-pager:")]
        print("[real] pager statistics at exit: %s" % stats[:1], file=sys.stderr)
        self.assertTrue(stats and "misses" in stats[0], "no pager statistics:\n" + final_log[-2000:])
        leftovers = []
        for pid in os.listdir("/proc"):
            if pid.isdigit():
                try:
                    cmd = Path("/proc/%s/cmdline" % pid).read_bytes()
                except OSError:
                    continue
                if str(stage).encode() in cmd and b"omdroid-ai.sh" not in cmd:
                    leftovers.append(cmd.replace(b"\0", b" ").decode(errors="replace")[:120])
        self.assertEqual(leftovers, [], "the session left processes behind")

    def stage_real_session(self):
        """A home, a launch file and a copy of the session script that run the real engine under qemu."""
        root = Path(tempfile.mkdtemp(dir=TMP))
        home, stage = root / "home", root / "ai"
        (stage / "bin").mkdir(parents=True)
        shutil.copy(AI / "bin/llama-server", stage / "bin/llama-server")
        stage_ai(stage)
        model_dir = home / "models" / MODEL_DIR_NAME
        model_dir.mkdir(parents=True)
        (home / ".config/omdroid").mkdir(parents=True)
        (home / ".config/omdroid/ai-model").write_text(MODEL_DIR_NAME + "\n")
        gguf = model_dir / MODEL_FILE_NAME
        gguf.symlink_to(FIXTURE)
        write_shim(stage / "bin/vulkan_tf", "exit 99\n")
        port, proxy_port = free_port(), free_port()
        socket_path = str(root / "llama.sock")
        # The fixture declares a 256-token training context and llama-server caps the slot to it, which
        # the 700-odd tokens of the real agent prefix do not fit. Position is rotary, so the declared
        # length is the only thing in the way; the launch file overrides it for this test.
        (home / ".config/omdroid/ai-engine").write_text(
            GOLDEN.read_text().replace(GOLDEN_MODEL, str(gguf))
            .replace("port=" + GOLDEN_PORT, "port=%d" % port).replace(GOLDEN_SOCKET, socket_path).rstrip("\n")
            + "\narg=--override-kv\narg=qwen4exp.context_length=int:4096\n")
        script = stage / "omdroid-ai.sh"
        script.write_text(script.read_text().replace("--port 8081", "--port %d" % proxy_port))
        env = {"HOME": str(home), "PATH": os.environ.get("PATH", "/usr/bin:/bin"), "LANG": "C.UTF-8",
               "QEMU_LD_PREFIX": str(SYSROOT)}
        log = home / ".local/state/omdroid/ai.log"
        ui_log = home / ".local/state/omdroid/ai-ui.log"
        return types.SimpleNamespace(root=root, home=home, script=script, env=env, log=log, ui_log=ui_log,
                                     proxy_port=proxy_port, socket_path=socket_path,
                                     kv=home / ".cache/omdroid/engine-kv")

    def test_the_second_start_loads_the_prefix_the_first_one_saved(self):
        """Two sessions of the real script, proxy and engine: prefill and save, then restore.

        The equivalence check is the first reply after each start, asked for with its token
        log-probabilities: a restored KV state that differed from the prefilled one in any way would
        move them. The times printed are qemu on the fixture model, not a phone.
        """
        s = self.stage_real_session()
        home, script, env, log, ui_log = s.home, s.script, s.env, s.log, s.ui_log
        proxy_port, socket_path = s.proxy_port, s.socket_path

        def tail(path):
            return path.read_text()[-3000:] if path.exists() else "(no %s)" % path.name

        def run_session():
            """Start the session, wait until the app would show the chat, ask the first question, stop."""
            started = time.monotonic()
            proc = subprocess.Popen(["bash", str(script)], env=env, stdout=subprocess.PIPE,
                                    stderr=subprocess.STDOUT, start_new_session=True)
            try:
                status = None
                deadline = time.monotonic() + 900
                while time.monotonic() < deadline and proc.poll() is None:
                    try:
                        conn = http.client.HTTPConnection("127.0.0.1", proxy_port, timeout=5)
                        conn.request("GET", "/api/status")
                        resp = conn.getresponse()
                        body = json.loads(resp.read() or b"{}")
                        conn.close()
                        if resp.status == 200 and body.get("engine_state") == "warm":
                            status = body
                            break
                    except (OSError, ValueError):
                        pass
                    time.sleep(0.25)
                self.assertIsNotNone(status, "never warm; engine log:\n%s\nproxy log:\n%s" % (tail(log), tail(ui_log)))
                warm_s = time.monotonic() - started
                payload = {
                    "messages": [{"role": "system", "content": qds.warmup_system_prompt()},
                                 {"role": "user", "content": "List the files in my home directory."}],
                    "max_tokens": 12, "temperature": 0, "stream": False, "cache_prompt": True,
                    "logprobs": True, "top_logprobs": 1,
                }
                asked = time.monotonic()
                with qds.open_engine("unix:" + socket_path, "/v1/chat/completions",
                                     data=json.dumps(payload).encode(), headers={"content-type": "application/json"},
                                     timeout=600) as r:
                    reply = json.loads(r.read())
                reply_s = time.monotonic() - asked
                choice = reply["choices"][0]
                tokens = [(item.get("token"), item.get("logprob")) for item in (choice.get("logprobs") or {}).get("content") or []]
                return {"status": status, "warm_s": warm_s, "reply_s": reply_s, "tokens": tokens,
                        "text": choice["message"].get("content"), "timings": reply.get("timings") or {},
                        "engine_log": log.read_text()}
            finally:
                proc.send_signal(signal.SIGTERM)
                try:
                    proc.wait(timeout=90)
                except subprocess.TimeoutExpired:
                    os.killpg(proc.pid, signal.SIGKILL)
                    proc.wait()

        def prompt_evals(engine_log):
            return [int(m) for m in re.findall(r"prompt eval time =\s*[0-9.]+ ms /\s*(\d+) tokens", engine_log)]

        first = run_session()
        kv = home / ".cache/omdroid/engine-kv"
        files = sorted(p.name for p in kv.iterdir())
        self.assertEqual(len(files), 2, files)
        state_file = kv / files[0]
        self.assertEqual((kv / files[1]).read_text().split()[0], hashlib.sha256(state_file.read_bytes()).hexdigest())
        saved = first["status"]["prefix_state"]
        self.assertEqual(saved["source"], "prefill", first["status"])
        self.assertEqual(saved["bytes"], state_file.stat().st_size)
        prefix_tokens = saved["tokens"]
        self.assertGreater(prefix_tokens, 500, "the agent system prompt is several hundred tokens")
        self.assertGreaterEqual(prompt_evals(first["engine_log"])[0], prefix_tokens - 2, "the first start prefills the prefix")

        second = run_session()
        loaded = second["status"]["prefix_state"]
        self.assertEqual(loaded["source"], "disk", "proxy log:\n" + tail(ui_log))
        self.assertEqual(loaded["tokens"], prefix_tokens)
        self.assertEqual(sorted(p.name for p in kv.iterdir()), files, "a restored state is not written again")
        evals = prompt_evals(second["engine_log"])
        self.assertLess(max(evals), 0.1 * prefix_tokens, "the second start must not prefill the prefix: %s" % evals)
        self.assertTrue(first["tokens"], first)
        self.assertEqual(second["tokens"], first["tokens"],
                         "the first reply after a restore must be the reply after a prefill, log-probabilities included")
        self.assertEqual(second["timings"].get("cache_n"), first["timings"].get("cache_n"))
        print("\n[real] prefix %d tokens, state file %d bytes (%.1f KiB per token)"
              % (prefix_tokens, state_file.stat().st_size, state_file.stat().st_size / 1024 / prefix_tokens), file=sys.stderr)
        print("[real] start 1 (prefill + save): warm after %.1f s, warm-up %.2f s, save %s ms; first reply %.2f s, cache_n %s"
              % (first["warm_s"], first["status"]["warmup_ttft_s"], saved.get("save_ms"), first["reply_s"],
                 first["timings"].get("cache_n")), file=sys.stderr)
        print("[real] start 2 (restore): warm after %.1f s, warm-up %.2f s, restore %s ms; first reply %.2f s, cache_n %s"
              % (second["warm_s"], second["status"]["warmup_ttft_s"], loaded.get("restore_ms"), second["reply_s"],
                 second["timings"].get("cache_n")), file=sys.stderr)
        print("[real] prompt evals per start: %s then %s; first reply tokens equal: %s"
              % (prompt_evals(first["engine_log"]), evals, [tok for tok, _ in first["tokens"]][:6]), file=sys.stderr)

    def test_a_conversation_survives_an_engine_restart(self):
        """Two sessions of the real script, proxy and engine: a turn, the idle save, the chat continued.

        The second engine is a new process. It must come up holding the first one's slot, send no
        warm-up request, and evaluate only what the second turn adds to the conversation.
        """
        s = self.stage_real_session()
        env = dict(s.env, OMDROID_AI_CONVERSATION_IDLE_S="1")

        def tail(path):
            return path.read_text()[-3000:] if path.exists() else "(no %s)" % path.name

        def api(method, path, body=None):
            conn = http.client.HTTPConnection("127.0.0.1", s.proxy_port, timeout=600)
            try:
                conn.request(method, path, body=json.dumps(body) if body is not None else None,
                             headers={"content-type": "application/json"})
                resp = conn.getresponse()
                if resp.getheader("content-type", "").startswith("text/event-stream"):
                    read_sse(resp)
                    return resp.status, resp.getheader("x-chat-id")
                return resp.status, json.loads(resp.read() or b"{}")
            finally:
                conn.close()

        def start():
            proc = subprocess.Popen(["bash", str(s.script)], env=env, stdout=subprocess.PIPE,
                                    stderr=subprocess.STDOUT, start_new_session=True)
            self.addCleanup(lambda: proc.poll() is None and os.killpg(proc.pid, signal.SIGKILL))
            deadline = time.monotonic() + 900
            while time.monotonic() < deadline and proc.poll() is None:
                try:
                    code, body = api("GET", "/api/status")
                    if code == 200 and body.get("engine_state") == "warm":
                        return proc, body
                except (OSError, ValueError):
                    pass
                time.sleep(0.25)
            self.fail("never warm; engine log:\n%s\nproxy log:\n%s" % (tail(s.log), tail(s.ui_log)))

        def stop(proc):
            proc.send_signal(signal.SIGTERM)
            try:
                proc.wait(timeout=90)
            except subprocess.TimeoutExpired:
                os.killpg(proc.pid, signal.SIGKILL)
                proc.wait()

        def turn(prompt, chat_id=None):
            body = {"prompt": prompt, "agent": True, "max_tokens": 8}
            if chat_id:
                body["chat_id"] = chat_id
            code, chat = api("POST", "/api/chat/stream", body)
            self.assertEqual(code, 200, tail(s.ui_log))
            code, stored = api("GET", "/api/chats/" + chat)
            self.assertEqual(code, 200)
            stats = [m for m in stored["messages"] if m.get("role") == "assistant"][-1].get("stats") or {}
            return chat, stats

        def prompt_evals():
            return [int(m) for m in re.findall(r"prompt eval time =\s*[0-9.]+ ms /\s*(\d+) tokens", s.log.read_text())]

        # A first message long enough that a state holding only the prefix could not account for it.
        question = "List the files in my home directory. " + " ".join(
            "Then tell me which of them changed in week %d." % week for week in range(1, 15))
        proc, status = start()
        try:
            prefix_tokens = status["prefix_state"]["tokens"]
            self.assertEqual(status["prefix_state"]["source"], "prefill", status)
            chat, first = turn(question)
            first_prompt = first["prompt_tokens"] + first.get("cached_tokens", 0)
            self.assertGreater(first_prompt, prefix_tokens + 100, first)
            deadline = time.monotonic() + 120
            saved = []
            while time.monotonic() < deadline and not saved:
                saved = [p for p in s.kv.iterdir() if p.name.startswith("conversation-") and p.name.endswith(".sha256")]
                time.sleep(0.25)
            self.assertTrue(saved, "the idle conversation was never written; proxy log:\n" + tail(s.ui_log))
            state_file = s.kv / saved[0].name[: -len(".sha256")]
            self.assertEqual(saved[0].read_text().split()[0], hashlib.sha256(state_file.read_bytes()).hexdigest())
        finally:
            stop(proc)

        proc, status = start()
        try:
            loaded = status["prefix_state"]
            self.assertEqual(loaded["source"], "conversation", "proxy log:\n" + tail(s.ui_log))
            self.assertGreaterEqual(loaded["tokens"], first_prompt, "the slot holds the first turn, not only the prefix")
            self.assertEqual(prompt_evals(), [], "no warm-up request after a restored conversation")
            _, second = turn("And the hidden ones?", chat_id=chat)
            self.assertGreaterEqual(second.get("cached_tokens", 0), first_prompt - 4,
                                    "the continued chat must reuse the first turn across the restart: %s" % second)
            self.assertLess(second["prompt_tokens"], 0.5 * prefix_tokens, second)
            self.assertLess(max(prompt_evals()), 0.5 * prefix_tokens, "nothing of the prefix or the first turn is prefilled again")
        finally:
            stop(proc)
        print("\n[real] conversation: prefix %d tokens, first prompt %d, state file %d bytes for %d tokens"
              % (prefix_tokens, first_prompt, state_file.stat().st_size, loaded["tokens"]), file=sys.stderr)
        print("[real] after the restart: restore %s ms (engine %s, digest %s); second turn evaluated %s tokens, reused %s"
              % (loaded.get("restore_ms"), loaded.get("engine_ms"), loaded.get("digest_ms"),
                 second["prompt_tokens"], second.get("cached_tokens")), file=sys.stderr)


if __name__ == "__main__":
    try:
        unittest.main(verbosity=2)
    finally:
        shutil.rmtree(TMP, ignore_errors=True)
