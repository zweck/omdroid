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

import http.client
import importlib.util
import json
import os
import shutil
import signal
import socket
import stat
import subprocess
import sys
import tempfile
import threading
import time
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


def write_shim(path, body):
    path.write_text("#!/bin/bash\n" + body)
    path.chmod(0o755)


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
        text = (AI / "omdroid-ai.sh").read_text().replace("/etc/phoshdroid/ai", str(self.stage))
        self.script = self.stage / "omdroid-ai.sh"
        self.script.write_text(text)
        shutil.copy(AI / "qwen-demo-server.py", self.stage / "qwen-demo-server.py")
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
case "${SHIM_MODE:-}" in kill9) kill -9 $$ ;; esac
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

    def run_script(self, **env_extra):
        env = {"HOME": str(self.home), "PATH": os.environ.get("PATH", "/usr/bin:/bin"), "LANG": "C.UTF-8"}
        env.update(env_extra)
        return subprocess.run(["bash", str(self.script)], env=env, capture_output=True, text=True, timeout=60)

    def read_lines(self, name):
        p = self.home / name
        return p.read_text().splitlines() if p.exists() else None

    def test_the_launch_file_becomes_exactly_that_argv_and_pager_environment(self):
        text = self.write_launch_file()
        result = self.run_script()
        self.assertEqual(result.returncode, 0, result.stderr)
        expected_args = [l[len("arg="):] for l in text.splitlines() if l.startswith("arg=")]
        self.assertEqual(self.read_lines("llama-argv"), expected_args)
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
        self.assertIsNone(self.read_lines("llama-argv"))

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


@unittest.skipUnless(qemu_ready(), "needs qemu-aarch64 binfmt, an aarch64 sysroot and a qwen4exp fixture GGUF")
class RealLlamaServerThroughTheRealScript(unittest.TestCase):
    """The committed aarch64 llama-server under qemu-user, launched by omdroid-ai.sh from the golden file."""

    def test_loads_with_the_pager_streams_through_the_proxy_and_stops_with_the_session(self):
        root = Path(tempfile.mkdtemp(dir=TMP))
        home, stage = root / "home", root / "ai"
        (stage / "bin").mkdir(parents=True)
        shutil.copy(AI / "bin/llama-server", stage / "bin/llama-server")
        shutil.copy(AI / "qwen-demo-server.py", stage / "qwen-demo-server.py")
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
        script.write_text((AI / "omdroid-ai.sh").read_text()
                          .replace("/etc/phoshdroid/ai", str(stage))
                          .replace("--port 8081", "--port %d" % proxy_port))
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


if __name__ == "__main__":
    try:
        unittest.main(verbosity=2)
    finally:
        shutil.rmtree(TMP, ignore_errors=True)
