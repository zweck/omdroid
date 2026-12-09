#!/usr/bin/env python3
# Image copy of docs/omarchy/tech-demos/qwen/qwen-demo-server.py (original lives there).
"""Serve a local chat client for the TensorFold engine and proxy its OpenAI API.

Why a proxy: the engine listens on 127.0.0.1:8080 and a page loaded from it cannot call it
cross-origin without CORS headers. Serving this UI and forwarding chat requests keeps everything
same-origin, so Brave and Android WebView need nothing special.

Single-user local app on loopback only. Conversations are stored as atomic JSON files under
$HOME/.local/share/tensorfold/chats/.

stdlib only. Run: python3 qwen-demo-server.py [--host 127.0.0.1] [--port 8081] [--unix-socket <path>]
      [--engine http://127.0.0.1:8080 | --engine unix:/run/user/1000/omdroid-llama.sock]

Loopback TCP to a server inside the Omdroid guest hangs on the phone (measured), so the engine can
be reached over an AF_UNIX socket (`--engine unix:<path>`) and the UI can also be served on one
(`--unix-socket <path>`); both default to the loopback forms of the desktop guest.
"""
import argparse
import datetime
import errno
import hashlib
import http.client
import io
import json
import mimetypes
import os
import re
import select
import shutil
import signal
import socket
import socketserver
import stat
import struct
import subprocess
import tempfile
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

DEFAULT_SYSTEM = ""
DEFAULT_TEMPERATURE = 0.0
DEFAULT_MAX_TOKENS = 256
DEFAULT_SEED = None
DEFAULT_MODEL = "qwen3.5-9b"
MAX_REQUEST_BYTES = 2 * 1024 * 1024
CHAT_ID_RE = re.compile(r"^[A-Za-z0-9_-]{1,64}$")
TOOL_STATUSES = ("ok", "error", "denied", "stopped")
TOOL_APPROVALS = ("approve", "auto", "deny", "timeout", "stopped", "policy")
TOOL_PROTOCOLS = ("json_tool", "sh_fence")

# The agent's device tool: the app publishes an abstract socket name here, and the proxy sends
# one length-prefixed JSON frame per action. Same transport as the IME bridge.
DEVICE_ENDPOINT_NAME = "omdroid-device-endpoint"
DEVICE_TIMEOUT_S = 15.0
DEVICE_MAX_REQUEST = 65536
DEVICE_MAX_REPLY = 262144
DEVICE_MAX_TEXT = 8192
DEVICE_MAX_URL = 2048
DEVICE_MAX_TITLE = 128
DEVICE_MAX_BODY = 1024
DEVICE_MAX_SUBJECT = 200
DEVICE_MAX_PACKAGE = 255
DEVICE_ACTIONS = (
    "device_info",
    "list_apps",
    "open_app",
    "open_url",
    "share",
    "clipboard_get",
    "clipboard_set",
    "notify",
    "volume",
    "torch",
    "vibrate",
    "open_settings",
)
DEVICE_VOLUME_STREAMS = ("media", "ring", "alarm", "call")
DEVICE_SETTINGS_PAGES = (
    "wifi",
    "bluetooth",
    "battery",
    "apps",
    "display",
    "sound",
    "location",
    "data_usage",
    "notifications",
)
DEVICE_ARG_KEYS = {
    "device_info": frozenset(),
    "list_apps": frozenset(),
    "open_app": frozenset({"package", "query"}),
    "open_url": frozenset({"url"}),
    "share": frozenset({"text", "subject"}),
    "clipboard_get": frozenset(),
    "clipboard_set": frozenset({"text"}),
    "notify": frozenset({"title", "body"}),
    "volume": frozenset({"stream", "percent"}),
    "torch": frozenset({"on"}),
    "vibrate": frozenset({"ms"}),
    "open_settings": frozenset({"page"}),
}

AGENT_MAX_STEPS = 6
AGENT_COMMAND_TIMEOUT_S = 60.0
AGENT_DECISION_TIMEOUT_S = 300.0
AGENT_OUTPUT_MAX_BYTES = 8 * 1024
AGENT_DECISIONS = ("approve", "deny", "auto")
AGENT_ROOT_PREFLIGHT_TIMEOUT_S = 5.0
# The engine behind this proxy is resident: one llama-server, started with the session, kept across
# messages and chats (docs/omarchy/llamacpp-backend.md, "Warm engine"). These are its lifecycle knobs.
ENGINE_IDLE_TIMEOUT_S = 900.0
ENGINE_START_TIMEOUT_S = 300.0
ENGINE_RESTART_TIMEOUT_S = 60.0
ENGINE_HEALTH_PROBE_TIMEOUT_S = 1.5
ENGINE_WARMUP_MAX_TOKENS = 1
# A restored prefix counts as reused when the warm-up took at least this share of it from the cache.
ENGINE_PREFIX_STATE_MIN_CACHED = 0.9
ENGINE_PREFIX_STATE_TIMEOUT_S = 120.0
ENGINE_PREFIX_STATE_PREFIX = "prefix-"
# The idle slot, prefix and conversation, is written once the engine has been quiet for this long
# after a turn, so an engine that is released or killed later comes back with the conversation in its
# KV cache. A shorter wait loses less to a kill; every save writes the whole slot (~82 KB per token).
ENGINE_CONVERSATION_STATE_PREFIX = "conversation-"
ENGINE_CONVERSATION_IDLE_S = 60.0
ENGINE_STATE_LOADING = "loading"
ENGINE_STATE_WARM = "warm"
ENGINE_STATE_COLD = "cold"
ENGINE_STATE_OFFLINE = "offline"
ENGINE_LIFECYCLE_STATES = ("running", "cold", "crashed", "restarting", "failed", "stopped")
ROOT_HELPER_HINT = "the guest sudo helper (/etc/phoshdroid/sudo, normally linked at /usr/local/bin/sudo)"
# Per-session root broker token shared with omdroid-rootd.py and omdroid_root.py.
# Inside the guest, XDG_RUNTIME_DIR (/run/user/1000) maps to <prefix>/tmp/omarchy-runtime.
ROOT_BROKER_TOKEN_NAME = "omdroid-root.token"
ROOT_BROKER_TOKEN_FILE_ENV = "OMDROID_ROOTD_TOKEN_FILE"
ROOT_BROKER_TOKEN_FIELD = "token"
ROOT_BROKER_MAX_TOKEN_BYTES = 4096
ROOT_BROKER_STRIPPED_ENV = frozenset({"OMDROID_ROOTD_TOKEN", "OMDROID_ROOTD_TOKEN_FILE"})
_ROOT_BROKER_UNAUTH_LOGGED = False
NOTICE_PROSE_AND_COMMAND = "the model replied with text and a command; nothing was run"
NOTICE_MULTIPLE_FENCES = "the model replied with multiple fenced blocks; nothing was run"
AGENT_SYSTEM_PROMPT = (
    "You can talk, and you can act: run commands on this phone's Linux guest, or work the phone\n"
    "itself. Decide which, per message.\n"
    "\n"
    "THE DECISION comes first, before anything else:\n"
    "- conversation (a greeting, thanks, small talk, an opinion, an explanation, a question about\n"
    "  yourself or about this chat) -> answer in plain prose, with NO tool block.\n"
    "- machine work in the guest (the user wants something looked at, changed, installed, started\n"
    "  or run on the Linux side) -> reply with exactly one shell tool block.\n"
    "- a phone action (open an app or a settings page, volume, torch, clipboard, share, notify,\n"
    "  vibrate) -> reply with exactly one device tool block.\n"
    "When in doubt, choose prose. A needless tool call costs the user an approval dialog; a prose\n"
    "answer costs nothing. If you can answer from general knowledge, answer. Only reach for a tool\n"
    "when the answer depends on this machine or on this phone.\n"
    "\n"
    "Two tool schemas, one per tool:\n"
    "shell, for the Linux guest:\n"
    '{"tool": "shell", "command": "<one shell command>", "root": true, "why": "<short reason>"}\n'
    "- command: required non-empty string with one shell command (or short script). It runs as the\n"
    "  unprivileged user omarchy, in their home directory.\n"
    '- root: optional boolean, normally omitted. Set true only for a command that needs administrator\n'
    "  rights (installing packages, writing outside your home, system services). A root command always\n"
    "  asks the user first and can never be auto-run.\n"
    "- why: optional short reason.\n"
    "device, for the phone itself:\n"
    '{"tool": "device", "action": "<action>", "args": {<its args>}, "why": "<short reason>"}\n'
    "- action and args, exactly these and no others:\n"
    '  device_info {}    battery, storage, memory, network, ringer, volume, screen, time\n'
    '  list_apps {}      apps you can open: package and label\n'
    '  open_app {"package": "..."} or {"query": "label words"}   exactly one of the two\n'
    '  open_url {"url": "https://..."}   http or https only\n'
    '  share {"text": "...", "subject": "..."}\n'
    "  clipboard_get {}  the clipboard text\n"
    '  clipboard_set {"text": "..."}\n'
    '  notify {"title": "...", "body": "..."}\n'
    '  volume {"stream": "media", "percent": 0-100}   stream: media, ring, alarm, call\n'
    '  torch {"on": true}   the camera light; false turns it off\n'
    '  vibrate {"ms": 1-5000}\n'
    '  open_settings {"page": "wifi"}   page: wifi, bluetooth, battery, apps, display, sound,\n'
    '                                   location, data_usage, notifications\n'
    "- why: required on a device call, a short reason the user reads on the approval card. Every\n"
    "  device call asks the user before it runs, exactly like a shell command.\n"
    "\n"
    "How to call it: reply with ONLY ONE ```json fenced block containing one tool object, with NO text\n"
    "before or after it and NO second fence. Any prose outside the fence means nothing is run.\n"
    "\n"
    "Rules:\n"
    "- Use shell for the Linux guest and device for the phone. Never claim you did something you\n"
    "  have no result for: every call comes back as a result or an error, and a call with no result\n"
    "  did not happen.\n"
    "- One tool block per reply, with nothing outside the fence and no second fence.\n"
    "- Do not chain calls: after a tool result, answer in prose unless another call is genuinely\n"
    "  needed.\n"
    "- Never put sudo inside command. A command containing sudo or touching /etc/phoshdroid without\n"
    '  "root": true is blocked; ask with "root": true instead and keep the command itself free of sudo.\n'
    "- Command output is returned to you. Act on it; do not repeat it verbatim.\n"
    "- When the task is finished, or no command is needed, reply in plain prose with no fence.\n"
    "\n"
    "What this machine has (do not invent anything else):\n"
    "- python3 and pip in a private virtual environment bootstrapped offline; git, curl, jq, ssh, less,\n"
    "  nano, grep, find, tar, gzip, sed, awk and the usual coreutils.\n"
    "- No unzip (use python3 -m zipfile -e <file> <dir>), no ripgrep (use grep -r), no node, no\n"
    "  compiler, and no package database: pacman cannot install anything.\n"
    "- No third-party Python packages are installed. pip install <name> works if you need one;\n"
    "  install it in the same command that uses it, and ask before anything large.\n"
    "- If a task needs software that is not there, say which and ask the user. Do not try five\n"
    "  different ways to install it.\n"
    "- You can reach the network from the shell: curl, git and pip work. Anything about the current\n"
    "  world - news, prices, versions, releases, weather, scores - is not in your training data and\n"
    "  must be fetched. Never answer that you cannot browse; use curl. The guest has no browser, so\n"
    "  fetch a feed or an API and read the text.\n"
    "\n"
    "Examples:\n"
    "User: Hi\n"
    "Assistant: Hi! What would you like to do?\n"
    "\n"
    "User: Thanks, that is everything for now.\n"
    "Assistant: Any time.\n"
    "\n"
    "User: How does a hard link differ from a symbolic link?\n"
    "Assistant: A hard link is another name for the same inode, so the data survives until the last\n"
    "name is removed. A symbolic link is a separate file that stores a path, so it breaks if the target\n"
    "goes away.\n"
    "\n"
    "User: What is the latest news in tech?\n"
    "Assistant:\n"
    "```json\n"
    '{"tool": "shell", "command": "curl -s https://hnrss.org/frontpage | sed -n '
    "'s:.*<title>\\(.*\\)</title>.*:\\1:p'"
    ' | head -12", "why": "Fetch the current tech headlines"}\n'
    "```\n"
    "\n"
    "User: How much disk space is free?\n"
    "Assistant:\n"
    "```json\n"
    '{"tool": "shell", "command": "df -h", "why": "Check available disk space"}\n'
    "```\n"
    "\n"
    "User: Open the Settings app\n"
    "Assistant:\n"
    "```json\n"
    '{"tool": "device", "action": "open_app", "args": {"package": "com.android.settings"}, "why": "Open Settings"}\n'
    "```\n"
    "\n"
    "User: Set the media volume to 30 percent\n"
    "Assistant:\n"
    "```json\n"
    '{"tool": "device", "action": "volume", "args": {"stream": "media", "percent": 30}, "why": "Lower the media volume"}\n'
    "```\n"
    "\n"
    "User: Install htop\n"
    "Assistant:\n"
    "```json\n"
    '{"tool": "shell", "command": "pacman -S --noconfirm htop", "root": true, "why": "Install htop"}\n'
    "```"
)

STATIC_MIME_TYPES = {
    ".html": "text/html; charset=utf-8",
    ".htm": "text/html; charset=utf-8",
    ".js": "application/javascript; charset=utf-8",
    ".mjs": "application/javascript; charset=utf-8",
    ".css": "text/css; charset=utf-8",
    ".json": "application/json; charset=utf-8",
    ".map": "application/json; charset=utf-8",
    ".svg": "image/svg+xml",
    ".png": "image/png",
    ".jpg": "image/jpeg",
    ".jpeg": "image/jpeg",
    ".gif": "image/gif",
    ".webp": "image/webp",
    ".ico": "image/x-icon",
    ".woff": "font/woff",
    ".woff2": "font/woff2",
    ".ttf": "font/ttf",
    ".otf": "font/otf",
    ".wasm": "application/wasm",
    ".txt": "text/plain; charset=utf-8",
}

THINK_BLOCK_RE = re.compile(r"<think>[\s\S]*?</think>", re.IGNORECASE)
FENCE_OPEN_RE = re.compile(r"^\s{0,3}(`{3,})[ \t]*([^\s`]*)[ \t]*([^`]*?)[ \t]*$")
POLICY_PHOSHDROID_RE = re.compile(r"/etc/+phoshdroid(?:/|\b|$)")
POLICY_SUDO_RE = re.compile(
    r"(?:^|[;&|(`'\"\n])\s*(?:(?:env|command|exec|nohup)\s+)*"
    r"(?:[A-Za-z_][A-Za-z0-9_]*=\S*\s+)*"
    r"(?:/[^\s'\"`;&|]*/)?sudo(?:\s|$|[;&|)'\"])"
)
# A command that itself starts with sudo (after any VAR=value prefixes) is run
# as written for a root call; otherwise the proxy wraps it in the sudo client.
SUDO_LEAD_RE = re.compile(
    r"^\s*(?:(?:[A-Za-z_][A-Za-z0-9_]*=\S*)\s+)*(?:env\s+)?(?:/[^\s'\";&|]*/)?sudo(?:\s|$)"
)


def now_iso():
    return datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%S.%f")[:-3] + "Z"


def get_home_dir():
    return os.environ.get("HOME") or os.path.expanduser("~")


def get_chats_dir():
    return os.path.join(get_home_dir(), ".local", "share", "tensorfold", "chats")


def get_prefs_path():
    return os.path.join(get_home_dir(), ".local", "share", "tensorfold", "ui-prefs.json")


def build_system_prompt(user_system, agent_mode=False):
    base = str(user_system or "").strip()
    if not agent_mode:
        return base
    if base:
        return base + "\n\n" + AGENT_SYSTEM_PROMPT
    return AGENT_SYSTEM_PROMPT


def warmup_system_prompt():
    """The byte-stable prefix every agent turn starts with, prefilled once at startup.

    It must equal the first message `_build_upstream_messages(chat, agent_mode=True)` sends, or the
    warm-up caches nothing the user's turn can reuse. A per-request change anywhere in front of this
    string (a timestamp, a session id) throws the whole KV prefix away: measured cold prefill is
    ~95-110 ms per token, so 200 tokens of system prompt cost ~20 s of TTFT.
    """
    return build_system_prompt(None, agent_mode=True)


def guess_static_mime(path):
    _, ext = os.path.splitext(path)
    ctype = STATIC_MIME_TYPES.get(ext.lower())
    if ctype:
        return ctype
    guessed, _ = mimetypes.guess_type(path)
    if guessed:
        if guessed.startswith("text/") or guessed in ("application/javascript", "application/json"):
            return guessed + "; charset=utf-8"
        return guessed
    return "application/octet-stream"


def _strict_json_object_pairs(pairs):
    obj = {}
    for k, v in pairs:
        if k in obj:
            raise ValueError("duplicate JSON key: %s" % k)
        obj[k] = v
    return obj


def _reject_json_constant(val):
    raise ValueError("non-standard JSON constant: %s" % val)


class _DeviceArgError(Exception):
    """One device action's argument failed validation; code is the tool_error the model sees."""

    def __init__(self, code, message):
        super().__init__(message)
        self.code = code


def _device_token(args, key, limit):
    if key not in args:
        raise _DeviceArgError("missing_arg", "missing arg: %s" % key)
    value = args[key]
    if not isinstance(value, str):
        raise _DeviceArgError("invalid_arg", "%s must be a string" % key)
    text = value.strip()
    if not text:
        raise _DeviceArgError("invalid_arg", "%s must not be empty" % key)
    if len(text) > limit:
        raise _DeviceArgError("invalid_arg", "%s is longer than %d characters" % (key, limit))
    return text


def _device_text(args, key, limit, allow_empty=False):
    if key not in args:
        raise _DeviceArgError("missing_arg", "missing arg: %s" % key)
    value = args[key]
    if not isinstance(value, str):
        raise _DeviceArgError("invalid_arg", "%s must be a string" % key)
    if not allow_empty and not value.strip():
        raise _DeviceArgError("invalid_arg", "%s must not be empty" % key)
    if len(value) > limit:
        raise _DeviceArgError("invalid_arg", "%s is longer than %d characters" % (key, limit))
    return value


def _device_int(args, key, low, high):
    if key not in args:
        raise _DeviceArgError("missing_arg", "missing arg: %s" % key)
    value = args[key]
    # bool is an int in Python; the wire schema allows a JSON boolean only where documented.
    if isinstance(value, bool) or not isinstance(value, int):
        raise _DeviceArgError("invalid_arg", "%s must be an integer" % key)
    if value < low or value > high:
        raise _DeviceArgError("invalid_arg", "%s must be between %d and %d" % (key, low, high))
    return value


def _device_flag(args, key):
    if key not in args:
        raise _DeviceArgError("missing_arg", "missing arg: %s" % key)
    if not isinstance(args[key], bool):
        raise _DeviceArgError("invalid_arg", "%s must be a boolean" % key)
    return args[key]


def _device_enum(args, key, allowed):
    text = _device_token(args, key, 32).lower()
    if text not in allowed:
        raise _DeviceArgError("invalid_arg", "%s must be one of %s" % (key, ", ".join(allowed)))
    return text


def _device_url(args):
    url = _device_token(args, "url", DEVICE_MAX_URL)
    parts = urllib.parse.urlsplit(url)
    if parts.scheme.lower() not in ("http", "https") or not parts.netloc:
        raise _DeviceArgError("bad_url", "url must be an absolute http or https URL")
    return url


def _device_build_args(action, args):
    out = {}
    if action in ("device_info", "list_apps", "clipboard_get"):
        return out
    if action == "open_app":
        has_package = "package" in args
        has_query = "query" in args
        if has_package == has_query:
            raise _DeviceArgError("invalid_args", "open_app needs exactly one of package or query")
        if has_package:
            out["package"] = _device_token(args, "package", DEVICE_MAX_PACKAGE)
        else:
            out["query"] = _device_token(args, "query", DEVICE_MAX_PACKAGE)
    elif action == "open_url":
        out["url"] = _device_url(args)
    elif action == "share":
        out["text"] = _device_text(args, "text", DEVICE_MAX_TEXT)
        if "subject" in args:
            out["subject"] = _device_text(args, "subject", DEVICE_MAX_SUBJECT)
    elif action == "clipboard_set":
        out["text"] = _device_text(args, "text", DEVICE_MAX_TEXT, allow_empty=True)
    elif action == "notify":
        out["title"] = _device_text(args, "title", DEVICE_MAX_TITLE)
        out["body"] = _device_text(args, "body", DEVICE_MAX_BODY, allow_empty=True) if "body" in args else ""
    elif action == "volume":
        out["stream"] = _device_enum(args, "stream", DEVICE_VOLUME_STREAMS)
        out["percent"] = _device_int(args, "percent", 0, 100)
    elif action == "torch":
        out["on"] = _device_flag(args, "on")
    elif action == "vibrate":
        out["ms"] = _device_int(args, "ms", 1, 5000)
    elif action == "open_settings":
        out["page"] = _device_enum(args, "page", DEVICE_SETTINGS_PAGES)
    return out


def validate_device_args(action, args):
    """Validate one device action's arguments.

    Returns (code, normalized_args, message): code is "ok" with the normalized
    (trimmed, defaulted) argument dict, or an error code the model is shown as a
    tool_error. The schema is closed: unknown actions and unexpected keys never
    reach the app.
    """
    if action not in DEVICE_ACTIONS:
        return "unknown_action", None, "unknown device action: %s" % action
    if not isinstance(args, dict):
        return "invalid_args", None, "args must be a JSON object"
    extra = set(args.keys()) - DEVICE_ARG_KEYS[action]
    if extra:
        return "invalid_args", None, "unexpected arg(s) for %s: %s" % (action, ", ".join(sorted(extra)))
    try:
        return "ok", _device_build_args(action, args), None
    except _DeviceArgError as error:
        return error.code, None, str(error)


_INVALID_WHY = object()


def _tool_reason(obj):
    """The optional "why" string, None when absent, or _INVALID_WHY when it is not a string."""
    if "why" not in obj or obj["why"] is None:
        return None
    if not isinstance(obj["why"], str):
        return _INVALID_WHY
    return obj["why"].strip() or None


def _parse_json_tool_call(body):
    """Strictly parse a ```json fence body as a tool call.

    Two tools share the fence: the guest shell ({"tool":"shell","command":...},
    optional "root") and the phone ({"tool":"device","action":...,"args":{...}}).
    The device schema is closed here too: an unknown action or illegal argument
    still parses as a tool attempt and is answered with a tool_error, never run.

    Returns (status, call, reason). call is None unless status is "ok", and then:
      {"tool": "shell", "command": str, "root": bool}
      {"tool": "device", "action": str, "args": dict}
      {"tool": "device", "action": str, "args": dict, "error": code, "message": msg}
    """
    raw = str(body or "").strip()
    if not raw:
        return "invalid_json", None, None
    try:
        obj = json.loads(
            raw,
            object_pairs_hook=_strict_json_object_pairs,
            parse_constant=_reject_json_constant,
        )
    except Exception:
        return "invalid_json", None, None
    if not isinstance(obj, dict):
        return "not_object", None, None
    keys = set(obj.keys())
    tool = obj.get("tool")
    if not isinstance(tool, str):
        return "wrong_tool", None, None
    if tool == "shell":
        if not ({"tool", "command"} <= keys <= {"tool", "command", "why", "root"}):
            return "invalid_keys", None, None
        cmd = obj.get("command")
        if not isinstance(cmd, str) or not cmd.strip():
            return "empty_command", None, None
        reason = _tool_reason(obj)
        if reason is _INVALID_WHY:
            return "invalid_why", None, None
        root = False
        if "root" in obj:
            if not isinstance(obj["root"], bool):
                return "invalid_root", None, None
            root = obj["root"]
        return "ok", {"tool": "shell", "command": cmd.strip(), "root": root}, reason
    if tool == "device":
        if not ({"tool", "action"} <= keys <= {"tool", "action", "args", "why"}):
            return "invalid_keys", None, None
        action = obj.get("action")
        if not isinstance(action, str) or not action.strip():
            return "invalid_action", None, None
        reason = _tool_reason(obj)
        if reason is _INVALID_WHY:
            return "invalid_why", None, None
        action = action.strip()
        args = obj.get("args", {})
        code, normalized, message = validate_device_args(action, args)
        call = {
            "tool": "device",
            "action": action,
            "args": normalized if code == "ok" else (args if isinstance(args, dict) else {}),
        }
        if code != "ok":
            call["error"] = code
            call["message"] = message
        return "ok", call, reason
    return "wrong_tool", None, None


def parse_agent_reply(text):
    """Parse a model reply under the v2 tool protocol.

    Decision table (after stripping closed <think>...</think> blocks):
    - 0 closed fences (plain prose, empty, or unclosed fence):
        -> command=None, protocol=None, notice=None (plain chat)
    - 1 closed ```json fence, NO prose outside, strict schema match:
        -> command=<cmd>, protocol="json_tool", reason=<why|None>, root=<bool>, notice=None
    - 1 closed ```json fence, NO prose outside, invalid JSON / wrong tool / bad keys / empty command:
        -> command=None, protocol=None, notice=None (plain chat, not a tool call)
    - 1 closed ```sh fence, NO prose outside, non-empty body (backwards tolerance):
        -> command=<cmd>, protocol="sh_fence", reason=None, notice=None
    - 1 closed ```sh fence, NO prose outside, empty body:
        -> command=None, protocol=None, notice=None (plain chat)
    - 1 closed valid ```json tool fence OR non-empty ```sh fence WITH prose outside:
        -> command=None, protocol=None, notice=NOTICE_PROSE_AND_COMMAND
    - 1 closed non-tool fence (e.g. ```python, untagged ```, or non-tool ```json):
        -> command=None, protocol=None, notice=None (plain chat)
    - 2+ closed fences (with at least one valid ```json tool or non-empty ```sh fence):
        -> command=None, protocol=None, notice=NOTICE_MULTIPLE_FENCES
    - 2+ closed non-tool fences:
        -> command=None, protocol=None, notice=None (plain chat)
    """
    cleaned = THINK_BLOCK_RE.sub("", str(text or ""))
    lines = cleaned.replace("\r\n", "\n").replace("\r", "\n").split("\n")
    fences = []
    outside_lines = []
    i = 0
    n = len(lines)
    while i < n:
        match = FENCE_OPEN_RE.match(lines[i])
        if not match:
            outside_lines.append(lines[i])
            i += 1
            continue
        open_idx = i
        ticks = len(match.group(1))
        lang = (match.group(2) or "").strip().lower()
        info_extra = (match.group(3) or "").strip()
        close_re = re.compile(r"^\s{0,3}`{" + str(ticks) + r",}\s*$")
        i += 1
        body = []
        closed = False
        while i < n:
            if close_re.match(lines[i]):
                closed = True
                i += 1
                break
            body.append(lines[i])
            i += 1
        if closed:
            fences.append({
                "lang": lang,
                "info_extra": info_extra,
                "body": "\n".join(body),
            })
        else:
            outside_lines.extend(lines[open_idx:i])

    has_prose = any(line.strip() for line in outside_lines)

    def _result(command=None, protocol=None, reason=None, notice=None, reject_reason=None, protocol_violation=None, root=False, tool=None, device=None, device_error=None):
        return {
            "command": command,
            "protocol": protocol,
            "reason": reason,
            "root": bool(root),
            "notice": notice,
            "fence_count": len(fences),
            "has_prose": has_prose,
            "reject_reason": reject_reason,
            "protocol_violation": protocol_violation,
            "tool": tool,
            "device": device,
            "device_error": device_error,
        }

    def _classify_fence(fence):
        if fence["info_extra"]:
            return {"proto": None, "reject": "info_extra"}
        if fence["lang"] == "json":
            st, call, why = _parse_json_tool_call(fence["body"])
            if st != "ok" or call is None:
                return {"proto": None, "reject": st}
            if call["tool"] == "device":
                entry = {"proto": "json_tool", "tool": "device", "reason": why}
                if "error" in call:
                    entry["device_error"] = {
                        "action": call["action"],
                        "args": call["args"],
                        "error": call["error"],
                        "message": call["message"],
                    }
                else:
                    entry["device"] = {"action": call["action"], "args": call["args"]}
                return entry
            return {"proto": "json_tool", "tool": "shell", "command": call["command"], "root": call["root"], "reason": why}
        if fence["lang"] == "sh":
            cmd = fence["body"].strip()
            if cmd:
                return {"proto": "sh_fence", "tool": "shell", "command": cmd}
            return {"proto": None, "reject": "empty_sh"}
        return {"proto": None, "reject": "non_tool_lang"}

    if not fences:
        return _result()

    classified = [_classify_fence(f) for f in fences]
    has_command_fence = any(entry.get("proto") is not None for entry in classified)

    if len(fences) >= 2:
        if has_command_fence:
            return _result(
                notice=NOTICE_MULTIPLE_FENCES,
                reject_reason="multiple_fences",
                protocol_violation="multiple_fences",
            )
        return _result(reject_reason="multiple_non_tool_fences")

    entry = classified[0]
    if entry.get("proto") is None:
        return _result(reject_reason=entry.get("reject"))
    if has_prose:
        return _result(
            notice=NOTICE_PROSE_AND_COMMAND,
            reject_reason="prose_with_command",
            protocol_violation="prose_with_command",
        )
    return _result(
        command=entry.get("command"),
        protocol=entry["proto"],
        reason=entry.get("reason"),
        root=bool(entry.get("root")),
        tool=entry.get("tool", "shell"),
        device=entry.get("device"),
        device_error=entry.get("device_error"),
    )


extract_shell_command = parse_agent_reply


def validate_agent_command(command, root=False):
    """Return a denial reason string if a command violates guest safety policy, else None.

    A `root: true` call is the model asking to run through the guest sudo client; the
    owner's approval is the authorisation, so sudo and /etc/phoshdroid are allowed there.
    Without it the call is an ordinary unprivileged command and both stay hard-denied.
    """
    cmd = str(command or "").strip()
    if not cmd:
        return "Blocked by policy: empty command."
    if root:
        return None
    if POLICY_PHOSHDROID_RE.search(cmd):
        return "Blocked by policy: model commands may not touch /etc/phoshdroid without root."
    if POLICY_SUDO_RE.search(cmd):
        return "Blocked by policy: sudo is not permitted without an explicit root request."
    return None


def default_root_token_path(env=None):
    """Default per-session root broker token path inside the guest runtime dir."""
    environ = os.environ if env is None else env
    runtime_dir = environ.get("XDG_RUNTIME_DIR") or "/run/user/1000"
    return os.path.join(runtime_dir, ROOT_BROKER_TOKEN_NAME)


def root_token_path(env=None):
    """Resolve the active root broker token file path (env override or default)."""
    environ = os.environ if env is None else env
    explicit = environ.get(ROOT_BROKER_TOKEN_FILE_ENV)
    if explicit:
        return explicit
    return default_root_token_path(environ)


def read_root_broker_token(path=None, env=None):
    """Read the per-session root broker token without following symlinks or logging it.

    Returns `(token, status)` where `status` is `"present"`, `"absent"`, or `"unreadable"`.
    """
    target = path if path is not None else root_token_path(env)
    if not target:
        return None, "absent"
    flags = os.O_RDONLY | getattr(os, "O_NOFOLLOW", 0)
    try:
        fd = os.open(target, flags)
    except FileNotFoundError:
        return None, "absent"
    except OSError:
        return None, "unreadable"
    try:
        st = os.fstat(fd)
        if not stat.S_ISREG(st.st_mode):
            return None, "unreadable"
        if st.st_size <= 0 or st.st_size > ROOT_BROKER_MAX_TOKEN_BYTES:
            return None, "unreadable"
        raw = os.read(fd, ROOT_BROKER_MAX_TOKEN_BYTES + 1)
    except OSError:
        return None, "unreadable"
    finally:
        try:
            os.close(fd)
        except OSError:
            pass
    if len(raw) > ROOT_BROKER_MAX_TOKEN_BYTES:
        return None, "unreadable"
    try:
        token = raw.decode("ascii").strip()
    except UnicodeDecodeError:
        return None, "unreadable"
    if not token or any(ch.isspace() or ord(ch) < 0x21 or ord(ch) > 0x7E for ch in token):
        return None, "unreadable"
    return token, "present"


def _log_root_token_status(status, resolved_path, log=None):
    global _ROOT_BROKER_UNAUTH_LOGGED
    sink = log if log is not None else (lambda msg: print(msg, flush=True))
    if status == "absent":
        if not _ROOT_BROKER_UNAUTH_LOGGED:
            _ROOT_BROKER_UNAUTH_LOGGED = True
            sink(
                "demo: INFO: root broker token file absent (%s); root calls are unauthenticated"
                % resolved_path
            )
    elif status == "unreadable":
        sink("demo: WARN: root broker token file unreadable (%s); omitting token" % resolved_path)


def shape_root_broker_request(request, token_file=None, env=None, log=None):
    """Return a copy of a broker request with the top-level `"token"` field attached when available.

    - Token file present & readable: attaches top-level `"token"` (never logged).
    - Token file absent: omits `"token"` and logs once at INFO that root calls are unauthenticated.
    - Token file unreadable/invalid: omits `"token"` so a token-requiring broker fails closed.
    Also strips secret token env vars from forwarded `env` / `env_extra` mappings.
    """
    shaped = dict(request)
    for env_key in ("env", "env_extra"):
        mapping = shaped.get(env_key)
        if isinstance(mapping, dict):
            shaped[env_key] = {
                k: v for k, v in mapping.items() if k not in ROOT_BROKER_STRIPPED_ENV
            }
    resolved = token_file if token_file is not None else root_token_path(env)
    token, status = read_root_broker_token(path=resolved, env=env)
    if status == "present":
        shaped[ROOT_BROKER_TOKEN_FIELD] = token
    else:
        shaped.pop(ROOT_BROKER_TOKEN_FIELD, None)
        _log_root_token_status(status, resolved, log=log)
    return shaped


def _root_subprocess_env(token_file=None, env=None, log=None):
    """Build subprocess env for an approved root helper invocation (never puts raw token in env)."""
    base = dict(os.environ if env is None else env)
    base.pop("OMDROID_ROOTD_TOKEN", None)
    resolved = token_file if token_file is not None else root_token_path(base)
    _, status = read_root_broker_token(path=resolved, env=base)
    if status != "present":
        _log_root_token_status(status, resolved, log=log)
    if token_file is not None:
        base[ROOT_BROKER_TOKEN_FILE_ENV] = token_file
    return base


def _unprivileged_subprocess_env(env=None):
    """Strip root broker token env vars from unprivileged model shell executions."""
    base = dict(os.environ if env is None else env)
    for key in ROOT_BROKER_STRIPPED_ENV:
        base.pop(key, None)
    return base


def resolve_sudo_path(sudo_path=None):
    """The guest sudo client to use for root calls, or None when it is not installed."""
    candidate = sudo_path if sudo_path else shutil.which("sudo")
    if not candidate:
        return None
    if not (os.path.isfile(candidate) and os.access(candidate, os.X_OK)):
        return None
    return candidate


def check_root_helper(sudo_path=None, timeout=AGENT_ROOT_PREFLIGHT_TIMEOUT_S, token_file=None):
    """Probe the guest sudo client and its broker. Returns (ok, reason).

    A missing client, a broker that is not running and a broker that never answers all
    end with a one-line reason, so a root call fails cleanly instead of hanging.
    """
    path = resolve_sudo_path(sudo_path)
    if path is None:
        return False, "not installed (%s)" % ROOT_HELPER_HINT
    try:
        proc = subprocess.run(
            [path, "-n", "/bin/true"],
            stdin=subprocess.DEVNULL,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            env=_root_subprocess_env(token_file=token_file),
            timeout=max(0.5, float(timeout)),
            start_new_session=True,
        )
    except subprocess.TimeoutExpired:
        return False, "the root broker did not answer within %gs" % float(timeout)
    except Exception as error:
        return False, "could not start %s: %s" % (ROOT_HELPER_HINT, error)
    output = ""
    if proc.stdout is not None:
        output = proc.stdout.decode("utf-8", "replace").strip()
    if proc.returncode != 0:
        reason = output.splitlines()[-1].strip() if output else ""
        if not reason:
            reason = "the sudo client exited %s" % (proc.returncode,)
        return False, reason
    return True, None


def build_root_argv(command, sudo_path):
    """argv that runs `command` as fake root through the guest sudo client."""
    cmd = str(command or "").strip()
    if SUDO_LEAD_RE.match(cmd):
        # The model asked for sudo itself; run it as written so the client keeps
        # its own option parsing (a second sudo layer would route through the
        # broker again from inside root).
        return ["/bin/bash", "-lc", cmd]
    return [sudo_path, "-n", "/bin/bash", "-lc", cmd]


def _trim_utf8_end(buf):
    if not buf:
        return b""
    n = len(buf)
    i = n - 1
    while i >= max(0, n - 4) and (buf[i] & 0xC0) == 0x80:
        i -= 1
    if i < 0:
        return b""
    lead = buf[i]
    if lead < 0x80:
        expected = 1
    elif (lead & 0xE0) == 0xC0:
        expected = 2
    elif (lead & 0xF0) == 0xE0:
        expected = 3
    elif (lead & 0xF8) == 0xF0:
        expected = 4
    else:
        return buf
    if n - i < expected:
        return buf[:i]
    return buf


def _trim_utf8_start(buf):
    i = 0
    n = len(buf)
    while i < n and (buf[i] & 0xC0) == 0x80:
        i += 1
    return buf[i:]


def _shrink_head_text(text, max_bytes):
    if len(text.encode("utf-8")) <= max_bytes:
        return text
    out = text
    while out and len(out.encode("utf-8")) > max_bytes:
        cut = max(1, (len(out.encode("utf-8")) - max_bytes) // 3)
        out = out[:-cut]
    return out


def _shrink_tail_text(text, max_bytes):
    if len(text.encode("utf-8")) <= max_bytes:
        return text
    out = text
    while out and len(out.encode("utf-8")) > max_bytes:
        cut = max(1, (len(out.encode("utf-8")) - max_bytes) // 3)
        out = out[cut:]
    return out


def _assemble_capped(head_buf, tail_buf, total_bytes, max_bytes):
    marker_tpl = "\n... [output truncated: omitted %d of %d bytes] ...\n"
    marker_est = len((marker_tpl % (total_bytes, total_bytes)).encode("utf-8"))
    avail = max(0, max_bytes - marker_est)
    head_budget = avail // 2
    tail_budget = avail - head_budget

    h_raw = _trim_utf8_end(head_buf[:head_budget]) if head_budget > 0 else b""
    t_raw = _trim_utf8_start(tail_buf[-tail_budget:]) if tail_budget > 0 else b""

    h_txt = _shrink_head_text(h_raw.decode("utf-8", errors="replace"), head_budget)
    t_txt = _shrink_tail_text(t_raw.decode("utf-8", errors="replace"), tail_budget)

    kept_bytes = len(h_txt.encode("utf-8")) + len(t_txt.encode("utf-8"))
    omitted = max(0, total_bytes - kept_bytes)
    marker = marker_tpl % (omitted, total_bytes)
    return h_txt + marker + t_txt


def cap_output(data, max_bytes=AGENT_OUTPUT_MAX_BYTES):
    """Cap command output to max_bytes (UTF-8), keeping head, tail, and a middle marker."""
    limit = max(128, int(max_bytes))
    if isinstance(data, bytes):
        raw = data
    else:
        raw = str(data or "").encode("utf-8", errors="replace")
    if len(raw) <= limit:
        text = raw.decode("utf-8", errors="replace")
        if len(text.encode("utf-8")) <= limit:
            return text
        raw = text.encode("utf-8")
    half = limit // 2
    return _assemble_capped(raw[:half], raw[-half:], len(raw), limit)


class BoundedOutputCollector:
    """Stream-cap bytes in O(max_bytes) RAM while preserving exact head and tail."""

    def __init__(self, max_bytes=AGENT_OUTPUT_MAX_BYTES):
        self.max_bytes = max(128, int(max_bytes))
        self.total_bytes = 0
        self._overflow = False
        self._raw = bytearray()
        self._head = bytearray()
        self._tail = bytearray()
        self._head_cap = self.max_bytes // 2
        self._tail_cap = self.max_bytes // 2

    def feed(self, chunk):
        if not chunk:
            return
        self.total_bytes += len(chunk)
        if not self._overflow:
            if len(self._raw) + len(chunk) <= self.max_bytes:
                self._raw.extend(chunk)
                return
            self._overflow = True
            combined = bytes(self._raw) + chunk
            self._raw.clear()
            self._head = bytearray(combined[:self._head_cap])
            self._tail = bytearray(combined[-self._tail_cap:])
            return
        if len(chunk) >= self._tail_cap:
            self._tail = bytearray(chunk[-self._tail_cap:])
        else:
            keep = self._tail_cap - len(chunk)
            if keep < len(self._tail):
                del self._tail[:len(self._tail) - keep]
            self._tail.extend(chunk)

    def finalize(self):
        if not self._overflow:
            return cap_output(bytes(self._raw), self.max_bytes)
        return _assemble_capped(bytes(self._head), bytes(self._tail), self.total_bytes, self.max_bytes)


def _kill_process_group(proc):
    pgid = proc.pid
    try:
        os.killpg(pgid, signal.SIGTERM)
    except (ProcessLookupError, PermissionError, OSError):
        return
    deadline = time.monotonic() + 0.35
    while time.monotonic() < deadline:
        proc.poll()
        try:
            os.killpg(pgid, 0)
        except ProcessLookupError:
            return
        except PermissionError:
            break
        time.sleep(0.02)
    try:
        os.killpg(pgid, signal.SIGKILL)
    except (ProcessLookupError, PermissionError, OSError):
        pass


def run_shell_command(
    command,
    cwd=None,
    timeout=AGENT_COMMAND_TIMEOUT_S,
    max_output_bytes=AGENT_OUTPUT_MAX_BYTES,
    cancel_event=None,
    allow_root=False,
    root=False,
    sudo_path=None,
    token_file=None,
):
    """Run a single command with process-group isolation, timeout, and an 8 KB cap.

    Unprivileged calls run in /bin/bash -lc. A root call is executed through the guest
    sudo client (the fake-root broker) after a short probe, so a missing client or a
    stopped broker fails in one line instead of hanging.
    """
    run_cwd = cwd if cwd is not None else os.path.expanduser("~")
    if not (allow_root or root) and hasattr(os, "geteuid") and os.geteuid() == 0:
        return {
            "status": "denied",
            "exit_code": None,
            "output": "Blocked by policy: refusing to run model commands as root (uid 0).",
            "timed_out": False,
            "cancelled": False,
            "cwd": run_cwd,
        }
    policy_err = validate_agent_command(command, root=root)
    if policy_err is not None:
        return {
            "status": "denied",
            "exit_code": None,
            "output": policy_err,
            "timed_out": False,
            "cancelled": False,
            "cwd": run_cwd,
        }
    if cancel_event is not None and cancel_event.is_set():
        return {
            "status": "stopped",
            "exit_code": None,
            "output": "[stopped by user]",
            "timed_out": False,
            "cancelled": True,
            "cwd": run_cwd,
        }

    if root:
        sudo = resolve_sudo_path(sudo_path)
        if sudo is None:
            return {
                "status": "error",
                "exit_code": None,
                "output": "Root command was not run: not installed (%s)" % ROOT_HELPER_HINT,
                "timed_out": False,
                "cancelled": False,
                "cwd": run_cwd,
            }
        helper_ok, helper_why = check_root_helper(sudo, token_file=token_file)
        if not helper_ok:
            return {
                "status": "error",
                "exit_code": None,
                "output": "Root command was not run: %s" % helper_why,
                "timed_out": False,
                "cancelled": False,
                "cwd": run_cwd,
            }
        argv = build_root_argv(command, sudo)
        child_env = _root_subprocess_env(token_file=token_file)
    else:
        argv = ["/bin/bash", "-lc", command]
        child_env = _unprivileged_subprocess_env()

    try:
        proc = subprocess.Popen(
            argv,
            cwd=run_cwd,
            env=child_env,
            stdin=subprocess.DEVNULL,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            start_new_session=True,
        )
    except Exception as error:
        return {
            "status": "error",
            "exit_code": -1,
            "output": "Failed to launch command: %s" % error,
            "timed_out": False,
            "cancelled": False,
            "cwd": run_cwd,
        }

    collector = BoundedOutputCollector(max_output_bytes)
    stdout_pipe = proc.stdout

    def _reader():
        try:
            while True:
                chunk = stdout_pipe.read(4096)
                if not chunk:
                    break
                collector.feed(chunk)
        except Exception:
            pass
        finally:
            try:
                stdout_pipe.close()
            except Exception:
                pass

    reader_thread = threading.Thread(target=_reader, daemon=True)
    reader_thread.start()

    timeout_s = max(0.05, float(timeout))
    deadline = time.monotonic() + timeout_s
    timed_out = False
    cancelled = False

    while True:
        rc = proc.poll()
        if rc is not None:
            break
        if cancel_event is not None and cancel_event.is_set():
            cancelled = True
            break
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            timed_out = True
            break
        step_sleep = min(0.05, remaining)
        if cancel_event is not None:
            if cancel_event.wait(step_sleep):
                cancelled = True
                break
        else:
            time.sleep(step_sleep)

    if timed_out or cancelled:
        _kill_process_group(proc)
        try:
            proc.wait(timeout=2.0)
        except subprocess.TimeoutExpired:
            try:
                proc.kill()
                proc.wait(timeout=1.0)
            except Exception:
                pass

    reader_thread.join(timeout=2.0)
    if reader_thread.is_alive():
        try:
            stdout_pipe.close()
        except Exception:
            pass
        reader_thread.join(timeout=0.5)

    captured = collector.finalize()
    rc = proc.returncode

    if timed_out or cancelled:
        note = ("[timed out after %gs]" % round(timeout_s, 2)) if timed_out else "[stopped by user]"
        combined = (captured.rstrip("\n") + "\n" + note) if captured else note
        if len(combined.encode("utf-8")) > max_output_bytes:
            combined = cap_output(combined, max_output_bytes)
        return {
            "status": "stopped",
            "exit_code": rc,
            "output": combined,
            "timed_out": timed_out,
            "cancelled": cancelled,
            "cwd": run_cwd,
        }

    status = "ok" if rc == 0 else "error"
    return {
        "status": status,
        "exit_code": rc,
        "output": captured,
        "timed_out": False,
        "cancelled": False,
        "cwd": run_cwd,
    }


def device_endpoint_path(env=None):
    """Where the app publishes its device socket name (inside the guest runtime dir)."""
    environ = os.environ if env is None else env
    runtime_dir = environ.get("XDG_RUNTIME_DIR") or "/run/user/1000"
    return os.path.join(runtime_dir, DEVICE_ENDPOINT_NAME)


def device_display_command(action, args):
    """One-line rendering of a device call for the approval card and the chat store."""
    try:
        rendered = json.dumps(args or {}, ensure_ascii=False, sort_keys=True, separators=(",", ":"))
    except Exception:
        rendered = "{}"
    line = "device: %s %s" % (action or "", rendered)
    if len(line) > 300:
        line = line[:299] + "\u2026"
    return line


def device_result_text(reply):
    """The tool output the model reads: a self-describing, bounded JSON document."""
    if not isinstance(reply, dict):
        reply = {"ok": False, "error": "bad_reply", "message": "the app returned no reply"}
    if reply.get("ok") is True:
        body = {"ok": True, "result": reply.get("result") if isinstance(reply.get("result"), dict) else {}}
    else:
        body = {
            "ok": False,
            "error": str(reply.get("error") or "failed"),
            "message": str(reply.get("message") or ""),
        }
        if isinstance(reply.get("candidates"), list):
            body["candidates"] = reply["candidates"][:8]
    text = json.dumps(body, ensure_ascii=False, sort_keys=True)
    if len(text) > DEVICE_MAX_REPLY:
        text = text[:DEVICE_MAX_REPLY]
    return text


def _device_args_snapshot(args):
    """A bounded copy of device args for the chat store: primitives only, short strings."""
    out = {}
    if not isinstance(args, dict):
        return out
    for key, value in list(args.items())[:16]:
        if not isinstance(key, str) or len(key) > 32:
            continue
        if isinstance(value, bool) or isinstance(value, int):
            out[key] = value
        elif isinstance(value, str) and len(value) <= DEVICE_MAX_TEXT:
            out[key] = value
    return out


def _device_read_exact(sock, count, deadline):
    chunks = []
    remaining = count
    while remaining > 0:
        left = deadline - time.monotonic()
        if left <= 0:
            raise socket.timeout("device reply timed out")
        sock.settimeout(left)
        chunk = sock.recv(remaining)
        if not chunk:
            raise OSError("the app closed the connection")
        chunks.append(chunk)
        remaining -= len(chunk)
    return b"".join(chunks)


def call_device(action, args, timeout=DEVICE_TIMEOUT_S, endpoint=None):
    """Send one device action to the app bridge and return its reply as a dict.

    Never raises for an expected failure: a missing endpoint, a dead socket, a
    timeout or a malformed reply all come back as {"ok": False, "error": ...}, so
    the agent loop always has a tool result to hand the model.
    """
    path = endpoint or device_endpoint_path()
    try:
        with open(path, "r", encoding="utf-8") as handle:
            name = handle.read().strip()
    except OSError:
        return {
            "ok": False,
            "error": "bridge_unavailable",
            "message": "the Omdroid Agent app is not serving the device bridge",
        }
    if not name:
        return {"ok": False, "error": "bridge_unavailable", "message": "the device endpoint file is empty"}
    request_id = uuid.uuid4().hex
    payload = json.dumps(
        {"v": 1, "id": request_id, "action": action, "args": args or {}},
        ensure_ascii=False,
    ).encode("utf-8")
    if len(payload) > DEVICE_MAX_REQUEST:
        return {"ok": False, "error": "too_large", "message": "the request exceeds %d bytes" % DEVICE_MAX_REQUEST}
    deadline = time.monotonic() + max(0.1, float(timeout))
    sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    try:
        sock.settimeout(max(0.1, deadline - time.monotonic()))
        sock.connect("\0" + name)
        sock.sendall(struct.pack(">I", len(payload)) + payload)
        header = _device_read_exact(sock, 4, deadline)
        (length,) = struct.unpack(">I", header)
        if length <= 0 or length > DEVICE_MAX_REPLY:
            return {"ok": False, "error": "bad_reply", "message": "the reply length is out of range"}
        body = _device_read_exact(sock, length, deadline)
    except socket.timeout:
        return {"ok": False, "error": "timeout", "message": "the app did not answer in time"}
    except OSError as error:
        return {"ok": False, "error": "bridge_unavailable", "message": str(error)}
    finally:
        try:
            sock.close()
        except OSError:
            pass
    try:
        reply = json.loads(body.decode("utf-8", "replace"))
    except Exception:
        return {"ok": False, "error": "bad_reply", "message": "the reply is not JSON"}
    if not isinstance(reply, dict) or reply.get("id") != request_id:
        return {"ok": False, "error": "bad_reply", "message": "the reply does not match the request"}
    return reply


def format_tool_result_for_model(item):
    """Format a persisted tool attempt as a plain user-role turn for Qwen3.5."""
    status = str(item.get("status") or "ok")
    approval = item.get("approval")
    exit_code = item.get("exit_code")
    out = str(item.get("output") or "")
    violation = item.get("protocol_violation")

    if item.get("tool") == "device":
        action = str(item.get("action") or "")
        if status == "denied":
            if approval == "policy":
                body = "Device action %s blocked (status: denied):\n%s" % (action, out or "Not permitted.")
            else:
                body = "The user denied this device action. Do not retry it without asking; continue with a plain reply."
        elif status == "stopped":
            body = "Device action %s stopped (status: stopped):\n%s" % (action, out or "(no result)")
        elif status == "error":
            body = "Device action %s failed (status: error):\n%s" % (action, out or "(no result)")
        else:
            body = "Device action %s executed (status: ok):\n%s" % (action, out or "(no result)")
        return body

    if status == "denied":
        if approval == "policy":
            body = "Command blocked by policy (status: denied):\n" + (out or "Not permitted.")
        else:
            body = "The user denied this command. Do not retry it without asking; continue with a plain reply."
    elif status == "stopped":
        code_str = str(exit_code) if isinstance(exit_code, int) else "none"
        body = "Command stopped (status: stopped, exit_code: %s):\n%s" % (code_str, out or "(no output)")
    elif status == "error":
        code_str = str(exit_code) if isinstance(exit_code, int) else "unknown"
        body = "Command failed (status: error, exit_code: %s):\n%s" % (code_str, out or "(no output)")
    else:
        code_str = str(exit_code) if isinstance(exit_code, int) else "0"
        body = "Command executed (status: ok, exit_code: %s):\n%s" % (code_str, out or "(no output)")

    if violation == "multiple_sh_blocks":
        body += "\nNote: your reply contained multiple sh blocks; only the first was considered. Reply with at most one ```sh block per turn."
    if item.get("root") is True and status in ("ok", "error", "stopped"):
        body += "\nNote: this command ran with root privileges through the guest sudo helper."
    return body


def derive_title(text):
    cleaned = re.sub(r"\s+", " ", str(text or "")).strip()
    if not cleaned:
        return "New chat"
    if len(cleaned) > 48:
        return cleaned[:47].rstrip() + "\u2026"
    return cleaned


def parse_temperature(val, default=DEFAULT_TEMPERATURE):
    if val is None or val == "":
        return float(default)
    if isinstance(val, bool):
        raise ValueError("temperature must be a number")
    num = float(val)
    if num != num or num in (float("inf"), float("-inf")):
        raise ValueError("temperature must be finite")
    if num < 0.0:
        return 0.0
    if num > 2.0:
        return 2.0
    return round(num, 4)


def parse_max_tokens(val, default=DEFAULT_MAX_TOKENS):
    if val is None or val == "":
        return int(default)
    if isinstance(val, bool):
        raise ValueError("max_tokens must be an integer")
    num = int(val)
    if num < 1:
        return 1
    if num > 4096:
        return 4096
    return num


def parse_seed(val):
    if val is None or val == "":
        return None
    if isinstance(val, bool):
        raise ValueError("seed must be an integer")
    return int(val)


def find_models_json(override=None):
    here = os.path.dirname(os.path.abspath(__file__))
    candidates = [
        override,
        os.environ.get("TENSORFOLD_MODELS_JSON"),
        os.path.join(here, "models.json"),
        "/etc/phoshdroid/ai/models.json",
        os.path.normpath(os.path.join(here, "..", "..", "..", "..", "rootfs", "overlay", "etc", "phoshdroid", "ai", "models.json")),
    ]
    for path in candidates:
        if path and os.path.isfile(path):
            return path
    return None


def read_configured_model_path():
    cfg = os.path.join(get_home_dir(), ".config", "omdroid", "ai-model")
    if not os.path.isfile(cfg):
        return None
    try:
        with open(cfg, "r", encoding="utf-8") as fh:
            line = fh.readline().strip()
        return line or None
    except OSError:
        return None


def load_catalogue(override=None):
    path = find_models_json(override)
    if not path:
        return []
    try:
        with open(path, "r", encoding="utf-8") as fh:
            data = json.load(fh)
    except Exception:
        return []
    raw_models = data.get("models") if isinstance(data, dict) else None
    if not isinstance(raw_models, list):
        return []
    models_root = os.path.join(get_home_dir(), "models")
    out = []
    for entry in raw_models:
        if not isinstance(entry, dict):
            continue
        mid = str(entry.get("id") or "").strip()
        mpath = str(entry.get("path") or "").strip()
        if not mid or not mpath:
            continue
        safe_path = ("/" not in mpath) and ("\\" not in mpath) and (mpath not in (".", ".."))
        installed = bool(safe_path and os.path.isdir(os.path.join(models_root, mpath)))
        out.append({
            "id": mid,
            "name": str(entry.get("name") or mid),
            "arch": str(entry.get("arch") or ""),
            "weights_gib": entry.get("weights_gib"),
            "path": mpath,
            "status": str(entry.get("status") or ""),
            "licence": str(entry.get("licence") or ""),
            "installed": installed,
        })
    return out


def engine_error_message(raw):
    """A one-line message from an engine error payload (dict, JSON text or plain text)."""
    if isinstance(raw, str):
        text = raw.strip()
        try:
            raw = json.loads(text)
        except ValueError:
            return text or "engine error"
    if isinstance(raw, dict):
        nested = raw.get("error")
        inner = nested if isinstance(nested, dict) else raw
        message = str(inner.get("message") or inner.get("type") or "").strip() or "engine error"
        code = inner.get("code")
        return "%s (%s)" % (message, code) if code is not None else message
    if raw is None:
        return "engine error"
    return str(raw)


def classify_engine_sse_line(line):
    """Classify one line of the engine's /v1/chat/completions SSE stream.

    Returns (kind, value):
      ("token", text)    a content delta;
      ("done", None)     data: [DONE];
      ("error", message) an engine error frame. llama-server ends a failed stream with
                         `data: {"error": {...}}` and no [DONE]; older builds send an
                         `error: {...}` field line instead. Both are surfaced, never dropped;
      ("other", None)    everything else: SSE comments (llama-server's keep-alive pings),
                         role-only or empty deltas, reasoning deltas, unparseable data.
    The caller feeds whole lines; urllib's line iterator has already joined frames split
    across network chunks.
    """
    if not line:
        return ("other", None)
    if line.startswith("error:"):
        return ("error", engine_error_message(line[6:]))
    if not line.startswith("data:"):
        return ("other", None)
    body = line[5:].strip()
    if not body:
        return ("other", None)
    if body == "[DONE]":
        return ("done", None)
    try:
        parsed = json.loads(body)
    except ValueError:
        return ("other", None)
    if not isinstance(parsed, dict):
        return ("other", None)
    if parsed.get("error"):
        return ("error", engine_error_message(parsed["error"]))
    choices = parsed.get("choices")
    first = choices[0] if isinstance(choices, list) and choices else None
    delta = first.get("delta") if isinstance(first, dict) else None
    piece = delta.get("content") if isinstance(delta, dict) else None
    if isinstance(piece, str) and piece:
        return ("token", piece)
    return ("other", None)


def engine_timings(line):
    """The `timings` object llama-server puts on the last SSE frame of a completion, or None.

    `prompt_n` is the tokens it prefilled, `cache_n` the ones it reused from the slot's KV cache
    (`prompt_n - cache_n` were actually computed). A cached turn shows cache_n close to prompt_n and
    a TTFT in the hundreds of milliseconds instead of tens of seconds.
    """
    if not line.startswith("data:"):
        return None
    body = line[5:].strip()
    if not body or body == "[DONE]":
        return None
    try:
        parsed = json.loads(body)
    except ValueError:
        return None
    if not isinstance(parsed, dict):
        return None
    timings = parsed.get("timings")
    return timings if isinstance(timings, dict) else None


def timing_int(timings, *keys):
    """First integer-valued key in `timings` (llama-server has renamed these across releases)."""
    for key in keys:
        value = (timings or {}).get(key)
        if isinstance(value, bool):
            continue
        if isinstance(value, int):
            return value
    return None


def turn_stats(tokens, ttft_s, tok_per_sec, total_s, timings=None):
    """One turn's telemetry: TTFT is the number the user feels, cache_n says whether it was warm."""
    stats = {
        "tokens": tokens,
        "ttft_s": ttft_s,
        "tok_per_sec": tok_per_sec,
        "total_s": total_s,
    }
    prompt_tokens = timing_int(timings, "prompt_n", "prompt_tokens")
    cached_tokens = timing_int(timings, "cache_n", "cached_tokens")
    if prompt_tokens is not None:
        stats["prompt_tokens"] = prompt_tokens
    if cached_tokens is not None:
        stats["cached_tokens"] = cached_tokens
    print(
        "demo: turn ttft=%ss prompt=%s cached=%s tokens=%s tok/s=%s"
        % (ttft_s, prompt_tokens, cached_tokens, tokens, tok_per_sec),
        flush=True,
    )
    return stats


def default_engine_status_path():
    """Default atomic engine lifecycle file written by omdroid-ai.sh."""
    return os.path.join(get_home_dir(), ".local", "state", "omdroid", "engine", "engine.status")


def _parse_optional_int(value):
    if isinstance(value, int) and not isinstance(value, bool):
        return value
    return None


def parse_engine_status(raw):
    """Parse an engine.status JSON dict into normalized lifecycle fields, or None if invalid.

    Consumes the schema written atomically by `omdroid-ai.sh`:
      {state, recoverable, exit_code, crashes, max_crashes, backoff_s, pid, reason, updated_at}
    """
    if not isinstance(raw, dict):
        return None
    raw_state = raw.get("state")
    if not isinstance(raw_state, str):
        return None
    state = raw_state.strip().lower()
    if not state:
        return None
    raw_recoverable = raw.get("recoverable")
    if isinstance(raw_recoverable, bool):
        recoverable = raw_recoverable
    else:
        recoverable = state in ("running", "cold", "crashed", "restarting")
    crashes = _parse_optional_int(raw.get("crashes"))
    if crashes is None or crashes < 0:
        crashes = 0
    backoff_s = _parse_optional_int(raw.get("backoff_s"))
    if backoff_s is not None and backoff_s < 0:
        backoff_s = 0
    max_crashes = _parse_optional_int(raw.get("max_crashes"))
    if max_crashes is not None and max_crashes < 0:
        max_crashes = None
    raw_reason = raw.get("reason")
    reason = raw_reason.strip() if isinstance(raw_reason, str) and raw_reason.strip() else None
    return {
        "state": state,
        "recoverable": recoverable,
        "exit_code": _parse_optional_int(raw.get("exit_code")),
        "crashes": crashes,
        "max_crashes": max_crashes,
        "backoff_s": backoff_s,
        "pid": _parse_optional_int(raw.get("pid")),
        "reason": reason,
        "updated_at": _parse_optional_int(raw.get("updated_at")),
    }


def read_engine_status(path):
    """Read and parse `engine.status` at `path`, returning None when missing or unreadable."""
    if not path or not os.path.isfile(path):
        return None
    try:
        with open(path, "r", encoding="utf-8") as fh:
            raw = json.load(fh)
    except (OSError, ValueError, UnicodeDecodeError):
        return None
    return parse_engine_status(raw)


def map_engine_status(
    status_record,
    proxy_state=None,
    engine_up=False,
    model=None,
    detail=None,
    error=None,
    release_pending=False,
):
    """Pure mapping from `engine.status` + proxy state + health probe to (/api/status HTTP code, JSON body).

    Keeps the legacy bare `{"model": ...}` / `{"error": ...}` shape when neither `engine.status`
    nor `EngineState` is active, and exposes `{state, recoverable, exit_code, crashes, reason}`
    (plus `max_crashes` / `backoff_s` when present) whenever `engine.status` or `EngineState` is
    active so a recoverably crashed engine reports HTTP 200 (`recoverable: True`) instead of a
    dead session.
    """
    if release_pending and proxy_state == ENGINE_STATE_COLD:
        return 200, {
            "model": model,
            "engine_state": ENGINE_STATE_COLD,
            "state": "cold",
            "recoverable": True,
            "exit_code": status_record.get("exit_code") if status_record else None,
            "crashes": status_record.get("crashes", 0) if status_record else 0,
            "reason": "released",
            "detail": detail or "engine releasing",
        }

    if status_record is not None:
        lc_state = status_record["state"]
        recoverable = status_record["recoverable"]
        exit_code = status_record["exit_code"]
        crashes = status_record["crashes"]
        reason = status_record["reason"]
        lifecycle = {
            "state": lc_state,
            "recoverable": recoverable,
            "exit_code": exit_code,
            "crashes": crashes,
            "reason": reason,
        }
        if status_record.get("max_crashes") is not None:
            lifecycle["max_crashes"] = status_record["max_crashes"]
        if status_record.get("backoff_s") is not None:
            lifecycle["backoff_s"] = status_record["backoff_s"]

        if lc_state == "crashed":
            code_txt = str(exit_code) if exit_code is not None else "unknown"
            reason_txt = (", %s" % reason) if reason else ""
            if recoverable:
                msg = "engine exited (code %s%s); recoverable on next message" % (code_txt, reason_txt)
                return 200, {
                    "model": model,
                    "engine_state": ENGINE_STATE_COLD,
                    "detail": msg,
                    **lifecycle,
                }
            msg = "engine crashed (code %s%s); not recoverable" % (code_txt, reason_txt)
            return 503, {
                "error": msg,
                "engine_state": ENGINE_STATE_OFFLINE,
                "detail": msg,
                **lifecycle,
            }

        if lc_state == "cold":
            return 200, {
                "model": model,
                "engine_state": ENGINE_STATE_COLD,
                "detail": detail or reason or "engine cold",
                **lifecycle,
            }

        if lc_state == "restarting":
            return 503, {
                "error": "engine restarting",
                "engine_state": ENGINE_STATE_LOADING,
                "detail": detail or "restarting engine",
                **lifecycle,
            }

        if lc_state in ("failed", "stopped") or not recoverable:
            err_msg = (
                "engine failed after crash limit"
                if lc_state == "failed"
                else "engine stopped"
            )
            return 503, {
                "error": err_msg,
                "engine_state": ENGINE_STATE_OFFLINE,
                "detail": detail or err_msg,
                **lifecycle,
            }

        # Active/running lifecycle state: still gate readiness on initial warm-up and health probe.
        if proxy_state == ENGINE_STATE_LOADING:
            return 503, {
                "error": "engine loading",
                "engine_state": ENGINE_STATE_LOADING,
                "detail": detail or "waiting for the engine",
                **lifecycle,
            }
        if engine_up:
            return 200, {
                "model": model,
                "engine_state": ENGINE_STATE_WARM,
                "detail": detail or "engine answers",
                **lifecycle,
            }
        err_msg = error or "engine not answering yet"
        return 503, {
            "error": err_msg,
            "engine_state": ENGINE_STATE_LOADING,
            "detail": detail or err_msg,
            **lifecycle,
        }

    # No engine.status file: preserve existing proxy_state / bare-engine semantics.
    if proxy_state == ENGINE_STATE_COLD:
        return 200, {
            "model": model,
            "engine_state": ENGINE_STATE_COLD,
            "state": "cold",
            "recoverable": True,
            "exit_code": None,
            "crashes": 0,
            "reason": None,
            "detail": detail,
        }
    if proxy_state == ENGINE_STATE_LOADING:
        return 503, {
            "error": "engine loading",
            "engine_state": ENGINE_STATE_LOADING,
            "state": "loading",
            "recoverable": True,
            "exit_code": None,
            "crashes": 0,
            "reason": None,
            "detail": detail,
        }
    if engine_up:
        if proxy_state is None:
            return 200, {"model": model}
        return 200, {
            "model": model,
            "engine_state": proxy_state,
            "state": "running",
            "recoverable": True,
            "exit_code": None,
            "crashes": 0,
            "reason": None,
            "detail": detail,
        }
    if proxy_state is None:
        return 503, {"error": error or "engine unavailable"}
    return 503, {
        "error": error or "engine unavailable",
        "engine_state": proxy_state,
        "state": proxy_state,
        "recoverable": True,
        "exit_code": None,
        "crashes": 0,
        "reason": None,
        "detail": detail,
    }

def file_sha256(path, chunk=1 << 20):
    """The sha256 of a file, read in 1 MiB pieces."""
    digest = hashlib.sha256()
    with open(path, "rb") as fh:
        while True:
            block = fh.read(chunk)
            if not block:
                break
            digest.update(block)
    return digest.hexdigest()


def slot_action_ms(reply, key):
    """The engine's own time for a slot save or restore, from the reply's `timings`, or None."""
    timings = reply.get("timings") if isinstance(reply, dict) else None
    value = timings.get(key) if isinstance(timings, dict) else None
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        return None
    return round(float(value), 1)


class EngineState:
    """Where the engine behind this proxy is: loading, warm, or cold.

    The session script (`/etc/phoshdroid/ai/omdroid-ai.sh`) owns the process; this object is the only
    thing that knows whether it is worth keeping. Control files in `control_dir` carry the
    decisions, so neither side needs the other's pid or library:

      engine.release  written here (or by Android memory trim) to stop the engine and free RAM
      engine.want     written here when a request needs a cold or recoverably crashed engine
      engine.restart  written here when a warm engine stops answering a short health probe
      engine.status   written atomically by the script with lifecycle state, exit code, and crashes
      engine.pid      written by the script, informational (the UI shows the process it talks to)

    A start is a warm state only after the prefix warm-up has been sent (`warm_up`), so the first
    real message already finds the system prompt in the KV cache instead of prefilling it cold.

    The prefix is computed once per model, not once per start. With `kv_dir` (the directory the
    engine was given as `--slot-save-path`) the first warm-up saves the slot it just prefilled, and
    every later engine launch loads that file back instead: a file read where the prefill costs
    about 90 ms per token. `kv_key` names what the state belongs to (model files, engine binary,
    launch); the prefix's own hash is the other half of the file name, so a state is only ever
    offered to the engine and the prompt that produced it. The prefix file holds the system prompt
    and the fixed warm-up turn, never a conversation: its save runs under `_ready_lock`, before any
    chat request can reach the slot.

    A second file holds the idle slot, the prefix with the conversation after it. It is written once
    the engine has been quiet for `conversation_idle_s` after a turn, and the next engine launch
    loads it in place of the bare prefix: the chat the user comes back to continues without its
    history being prefilled again, and a new chat still finds the prefix.
    """

    def __init__(
        self,
        engine,
        control_dir,
        idle_timeout_s=ENGINE_IDLE_TIMEOUT_S,
        start_timeout_s=ENGINE_START_TIMEOUT_S,
        restart_timeout_s=ENGINE_RESTART_TIMEOUT_S,
        health_probe_timeout_s=ENGINE_HEALTH_PROBE_TIMEOUT_S,
        log=print,
        kv_dir=None,
        kv_key="",
        conversation_idle_s=ENGINE_CONVERSATION_IDLE_S,
    ):
        self.engine = engine
        self.control_dir = control_dir
        self.idle_timeout_s = float(idle_timeout_s)
        self.start_timeout_s = float(start_timeout_s)
        self.restart_timeout_s = float(restart_timeout_s)
        self.health_probe_timeout_s = float(health_probe_timeout_s)
        self.log = log
        self.state = ENGINE_STATE_LOADING
        self.model = None
        self.detail = "waiting for the engine"
        self.last_request_at = time.monotonic()
        self.last_turn = {}
        self.streams = 0
        self.warmup_ttft_s = None
        self.warmup_prompt_tokens = None
        self.kv_dir = kv_dir or None
        self.kv_key = str(kv_key or "")
        self.prefix_state = {}
        self.conversation_idle_s = float(conversation_idle_s)
        self.conversation_state = {}
        self._slot_dirty = False  # a request reached the slot since it was last saved or restored
        self._slot_on_prefix = False  # the slot's last request started with the warm-up prefix
        self._conversation_drops = 0
        self._prefix_engine = None  # the engine launch (pid) whose slot was given the prefix
        self._lock = threading.RLock()
        self._ready_lock = threading.Lock()
        self._stop = threading.Event()
        self._warm_lock = threading.Lock()
        self._warm_thread = None
        self._last_warm_at = None

    # -- prefix warming -----------------------------------------------------------------------
    WARM_REUSE_S = 45.0

    def warm_prefix_async(self):
        """Re-prefill the agent-mode system prompt in the background.

        Every mode switch changes the prompt prefix, so the engine's cached KV state no longer
        matches and the next agent turn pays the whole prefill before its first token (the agent
        system prompt is a few thousand characters, and cold prefill measured ~95-110 ms/token).
        The UI calls this when the agent toggle flips, so that cost lands in the seconds between
        enabling the mode and pressing send instead of inside the turn the user is waiting for.

        Returns True when a warm-up was started. False when one is already running, one finished
        within WARM_REUSE_S, or the engine is not answering yet.
        """
        now = time.monotonic()
        with self._warm_lock:
            if self._warm_thread is not None and self._warm_thread.is_alive():
                return False
            if self._last_warm_at is not None and now - self._last_warm_at < self.WARM_REUSE_S:
                return False
            self._last_warm_at = now
            self._warm_thread = threading.Thread(
                target=self.warm_up,
                kwargs={"announce": False},
                name="agent-prefix-warm",
                daemon=True,
            )
            self._warm_thread.start()
            return True

    # -- control files -------------------------------------------------------------------------
    def _path(self, name):
        return os.path.join(self.control_dir, name)

    def want_path(self):
        return self._path("engine.want")

    def release_path(self):
        return self._path("engine.release")

    def restart_path(self):
        return self._path("engine.restart")

    def status_path(self):
        return self._path("engine.status")

    def pid_path(self):
        return self._path("engine.pid")

    def read_status(self):
        if not self.control_dir:
            return None
        return read_engine_status(self.status_path())

    def _write_marker(self, path):
        try:
            os.makedirs(self.control_dir, exist_ok=True)
            with open(path, "w") as fh:
                fh.write("%d\n" % int(time.time()))
        except OSError as error:
            self.log("demo: could not write engine control file %s: %s" % (path, error))

    def _read_pid(self):
        try:
            with open(self.pid_path()) as fh:
                return int(fh.read().strip() or "0") or None
        except (OSError, ValueError):
            return None

    # -- state ---------------------------------------------------------------------------------
    def _set_state(self, state, detail):
        with self._lock:
            if self.state != state:
                self.log("demo: engine %s -> %s (%s)" % (self.state, state, detail))
            self.state = state
            self.detail = detail

    def snapshot(self):
        status = self.read_status()
        release_pending = bool(self.control_dir and os.path.exists(self.release_path()))
        pid = status["pid"] if (status is not None and status.get("pid") is not None) else self._read_pid()
        with self._lock:
            return {
                "state": self.state,
                "detail": self.detail,
                "model": self.model,
                "idle_timeout_s": self.idle_timeout_s,
                "idle_for_s": round(time.monotonic() - self.last_request_at, 1),
                "warmup_ttft_s": self.warmup_ttft_s,
                "warmup_prompt_tokens": self.warmup_prompt_tokens,
                "prefix_state": dict(self.prefix_state),
                "conversation_state": dict(self.conversation_state),
                "last_turn": dict(self.last_turn),
                "pid": pid,
                "status": status,
                "release_pending": release_pending,
            }

    def note_request(self):
        """Count one chat request as activity: the idle clock restarts here."""
        self.last_request_at = time.monotonic()

    def note_turn(self, stats):
        """Record one finished turn's TTFT (and cache numbers) as the engine's last known work."""
        with self._lock:
            self.last_turn = dict(stats or {})
            self.streams = max(0, self.streams - 1)
        self.note_request()

    def begin_stream(self):
        """A turn is being generated: the engine must not be released under it, however slow it is."""
        with self._lock:
            self.streams += 1
            self.last_request_at = time.monotonic()

    def note_slot(self, payload):
        """A completion is about to replace what the slot holds: remember what it starts with.

        Only a slot whose last request began with the warm-up prefix is worth keeping: loaded into
        the next engine launch it serves a new agent chat as well as the saved prefix would.
        """
        messages = payload.get("messages") if isinstance(payload, dict) else None
        first = messages[0] if isinstance(messages, list) and messages and isinstance(messages[0], dict) else {}
        on_prefix = first.get("role") == "system" and first.get("content") == warmup_system_prompt()
        with self._lock:
            self._slot_on_prefix = on_prefix
            self._slot_dirty = True

    def should_release(self, now=None):
        """True when the engine has been warm and unused for the whole idle timeout."""
        now = time.monotonic() if now is None else now
        with self._lock:
            busy = self.streams > 0
        return (
            self.control_dir is not None
            and self.idle_timeout_s > 0
            and not busy
            and self.state == ENGINE_STATE_WARM
            and now - self.last_request_at >= self.idle_timeout_s
        )

    def release(self):
        """Ask the session to stop the engine; the proxy keeps serving and marks itself cold."""
        with self._lock:
            if self.state != ENGINE_STATE_WARM:
                return False
            detail = "released after %ds without a message" % int(self.idle_timeout_s)
            pid = self._read_pid()
            # The marker first: the state is what /api/status reports, and it must not say cold
            # before the session has been told to stop the engine.
            self._write_marker(self.release_path())
            self.state = ENGINE_STATE_COLD
            self.detail = detail
        self.log(
            "demo: engine idle for %ds, releasing it (pid %s): the next message reloads the model"
            % (int(self.idle_timeout_s), pid or "unknown")
        )
        return True

    # -- engine probes -------------------------------------------------------------------------
    def engine_models(self, timeout=1.5):
        """The ids from the engine's /v1/models, or None when it is not answering."""
        try:
            with open_engine(self.engine, "/v1/models", timeout=timeout) as resp:
                models = json.loads(resp.read())
        except urllib.error.HTTPError as error:
            error.close()
            return None
        except Exception:
            return None
        data = models.get("data") if isinstance(models, dict) else None
        if not isinstance(data, list):
            return None
        return [m.get("id") for m in data if isinstance(m, dict)]

    def _wait_for_engine(self, deadline, abort_on_unrecoverable=True):
        while time.monotonic() < deadline and not self._stop.is_set():
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                break
            ids = self.engine_models(timeout=min(self.health_probe_timeout_s, max(0.2, remaining)))
            if ids is not None:
                if ids and self.model != ids[0]:
                    self.model = ids[0]
                return True
            if abort_on_unrecoverable and self.control_dir:
                status = self.read_status()
                if (
                    status is not None
                    and not status["recoverable"]
                    and status["state"] in ("failed", "stopped")
                    and not os.path.exists(self.restart_path())
                ):
                    return False
            time.sleep(0.2)
        return False

    def ensure_ready(self):
        """Make the engine answer, relaunching a cold/crashed one or restarting a hung warm one.

        A warm engine is confirmed with one short `/v1/models` health probe:
        - If cold or recoverably crashed (per proxy state or `engine.status`), write `engine.want`
          before waiting so `omdroid-ai.sh` relaunches it.
        - If warm (and `engine.status` does not say cold/crashed/failed/stopped) yet the health
          probe fails, write `engine.restart` and wait bounded (`restart_timeout_s`) instead of
          spinning for the full `start_timeout_s` (300 s).
        - If `engine.status` reports an unrecoverable terminal state (`failed`/`stopped`), fail
          fast without spinning.
        """
        with self._ready_lock:
            ids = self.engine_models(timeout=self.health_probe_timeout_s)
            if ids is not None:
                if ids and self.model != ids[0]:
                    self.model = ids[0]
                if self.state != ENGINE_STATE_WARM:
                    self._set_state(ENGINE_STATE_WARM, "engine answers")
                self.note_request()
                return True

            status = self.read_status()
            lc_state = status["state"] if status is not None else None
            lc_recoverable = status["recoverable"] if status is not None else True

            if status is not None and not lc_recoverable and lc_state in ("failed", "stopped"):
                detail = (
                    "engine failed after crash limit (exit %s)" % status["exit_code"]
                    if lc_state == "failed"
                    else "engine stopped"
                )
                self._set_state(ENGINE_STATE_COLD, detail)
                return False

            if self.state == ENGINE_STATE_COLD or (
                status is not None and lc_recoverable and lc_state in ("cold", "crashed")
            ):
                if self.control_dir:
                    self.log("demo: engine is %s; asking the session to relaunch" % (lc_state or "cold"))
                    self._write_marker(self.want_path())
                self._set_state(ENGINE_STATE_LOADING, "waiting for the engine to load the model")
                if self._wait_for_engine(time.monotonic() + self.start_timeout_s):
                    self._restore_slot_for_new_launch()
                    self._set_state(ENGINE_STATE_WARM, "engine answers")
                    self.note_request()
                    return True
                self._set_state(
                    ENGINE_STATE_COLD if self.control_dir else ENGINE_STATE_LOADING,
                    "engine did not answer within %ds" % int(self.start_timeout_s),
                )
                return False

            if self.state == ENGINE_STATE_WARM:
                if self.control_dir:
                    self.log("demo: warm engine failed short health probe; writing engine.restart")
                    self._write_marker(self.restart_path())
                self._set_state(ENGINE_STATE_LOADING, "restarting unresponsive engine")
                wait_s = min(self.restart_timeout_s, self.start_timeout_s)
                if self._wait_for_engine(time.monotonic() + wait_s):
                    self._restore_slot_for_new_launch()
                    self._set_state(ENGINE_STATE_WARM, "engine answers")
                    self.note_request()
                    return True
                self._set_state(
                    ENGINE_STATE_COLD if self.control_dir else ENGINE_STATE_LOADING,
                    "engine did not answer after restart within %ds" % int(wait_s),
                )
                return False

            self._set_state(ENGINE_STATE_LOADING, "waiting for the engine to load the model")
            if self._wait_for_engine(time.monotonic() + self.start_timeout_s):
                self._restore_slot_for_new_launch()
                self._set_state(ENGINE_STATE_WARM, "engine answers")
                self.note_request()
                return True
            self._set_state(
                ENGINE_STATE_COLD if self.control_dir else ENGINE_STATE_LOADING,
                "engine did not answer within %ds" % int(self.start_timeout_s),
            )
            return False

    # -- prefix state on disk ------------------------------------------------------------------
    def _prefix_due(self):
        """True when the running engine launch has not been given the prefix yet."""
        return self._prefix_engine != (self._read_pid() or 0)

    def _prefix_given(self):
        self._prefix_engine = self._read_pid() or 0

    def _restore_slot_for_new_launch(self):
        """Give a relaunched engine the saved conversation, or else the saved prefix, before a message.

        Called with `_ready_lock` held, after an engine had to be waited for. That engine may be a
        new process with an empty slot; a process that kept its pid kept its slot and is left alone.
        """
        if not self._prefix_due():
            return
        restored, source = self.restore_conversation(), "conversation"
        if not restored:
            restored, source = self.restore_prefix(), "disk"
        self._prefix_given()
        if restored:
            with self._lock:
                self.prefix_state = dict(restored, source=source)

    def _state_identity(self, prefix=None):
        """What a state file belongs to: the launch key and the hash of the prefix it starts with."""
        prefix = warmup_system_prompt() if prefix is None else prefix
        digest = hashlib.sha256(prefix.encode("utf-8")).hexdigest()[:16]
        return "%s-%s" % (self.kv_key or "nokey", digest)

    def prefix_state_name(self, prefix=None):
        """The file, inside the engine's --slot-save-path, that holds this prefix's KV state."""
        return "%s%s.bin" % (ENGINE_PREFIX_STATE_PREFIX, self._state_identity(prefix))

    def conversation_state_name(self, prefix=None):
        """The file that holds the idle slot: the same prefix with a conversation after it."""
        return "%s%s.bin" % (ENGINE_CONVERSATION_STATE_PREFIX, self._state_identity(prefix))

    def _slot_action(self, action, filename):
        with open_engine(
            self.engine,
            "/slots/0?action=%s" % action,
            data=json.dumps({"filename": filename}).encode("utf-8"),
            headers={"content-type": "application/json"},
            timeout=ENGINE_PREFIX_STATE_TIMEOUT_S,
        ) as resp:
            reply = json.loads(resp.read())
        return reply if isinstance(reply, dict) else {}

    def _remove_quietly(self, *paths):
        for path in paths:
            try:
                os.unlink(path)
            except OSError:
                pass

    def _restore_state(self, name, what):
        """Load one saved KV state into the engine's slot; None when nothing was loaded.

        A file that is missing, fails its digest or is refused by the engine is never an error: it is
        dropped where it is known to be bad, and the caller goes on exactly as if it had not existed.
        """
        if not self.kv_dir:
            return None
        path = os.path.join(self.kv_dir, name)
        if not os.path.isfile(path):
            return None
        started = time.monotonic()
        try:
            with open(path + ".sha256") as fh:
                expected = fh.read().split()[0]
        except (OSError, IndexError):
            expected = None
        try:
            actual = file_sha256(path)
        except OSError:
            actual = None
        digest_ms = int((time.monotonic() - started) * 1000)
        if expected is None or actual != expected:
            self.log("demo: saved %s state %s does not match its digest; dropping it" % (what, name))
            self._remove_quietly(path, path + ".sha256")
            return None
        try:
            reply = self._slot_action("restore", name)
        except urllib.error.HTTPError as refusal:
            refusal.close()
            self.log("demo: the engine refused the saved %s state (HTTP %s); dropping it" % (what, refusal.code))
            self._remove_quietly(path, path + ".sha256")
            return None
        except Exception as failure:
            self.log("demo: could not restore the %s state (%s)" % (what, failure))
            return None
        tokens = timing_int(reply, "n_restored")
        if not tokens:
            self.log("demo: the engine restored no tokens from %s; dropping it" % name)
            self._remove_quietly(path, path + ".sha256")
            return None
        result = {
            "tokens": tokens,
            "bytes": timing_int(reply, "n_read"),
            "restore_ms": int((time.monotonic() - started) * 1000),
            "digest_ms": digest_ms,
            "engine_ms": slot_action_ms(reply, "restore_ms"),
        }
        self.log(
            "demo: %s state restored from disk: %d tokens, %s bytes in %d ms"
            % (what, tokens, result["bytes"], result["restore_ms"])
        )
        return result

    def restore_prefix(self, prefix=None):
        """Load the saved KV state of the prefix into the engine's slot; None when nothing was loaded."""
        return self._restore_state(self.prefix_state_name(prefix), "prefix")

    def restore_conversation(self, prefix=None):
        """Load the slot as the last idle save left it: the prefix and the conversation after it."""
        restored = self._restore_state(self.conversation_state_name(prefix), "conversation")
        if restored:
            with self._lock:
                self._slot_dirty = False
                self._slot_on_prefix = True
        return restored

    def _save_state(self, name, expect_tokens=()):
        """Have the engine write its slot to `name`, digest the file and rename both into place.

        Returns (result, None), or (None, the failure) with nothing partial left behind.
        """
        path = os.path.join(self.kv_dir, name)
        part = path + ".part"
        started = time.monotonic()
        try:
            reply = self._slot_action("save", name + ".part")
            tokens = timing_int(reply, "n_saved")
            if not tokens:
                raise ValueError("the engine saved no tokens")
            if expect_tokens and not any(abs(tokens - want) <= 2 for want in expect_tokens):
                raise ValueError(
                    "the slot holds %d tokens, the warm-up accounts for %s"
                    % (tokens, " or ".join(str(want) for want in expect_tokens))
                )
            digest = file_sha256(part)
            with open(path + ".sha256.part", "w") as fh:
                fh.write("%s  %s\n" % (digest, name))
            os.replace(part, path)
            os.replace(path + ".sha256.part", path + ".sha256")
        except Exception as failure:
            if isinstance(failure, urllib.error.HTTPError):
                failure.close()
            self._remove_quietly(part, path + ".sha256.part")
            return None, failure
        return {
            "tokens": tokens,
            "bytes": timing_int(reply, "n_written"),
            "save_ms": int((time.monotonic() - started) * 1000),
            "engine_ms": slot_action_ms(reply, "save_ms"),
        }, None

    def _drop_other_states(self, identity):
        """Remove every state file that belongs to another model, launch or prompt, and any leftover."""
        kinds = (ENGINE_PREFIX_STATE_PREFIX, ENGINE_CONVERSATION_STATE_PREFIX)
        try:
            for other in os.listdir(self.kv_dir):
                if other.startswith(kinds) and (identity not in other or other.endswith(".part")):
                    self._remove_quietly(os.path.join(self.kv_dir, other))
        except OSError:
            pass

    def save_prefix(self, prefix=None, expect_tokens=()):
        """Write the slot the warm-up just prefilled to disk, for every later engine launch.

        `expect_tokens` are the token counts the warm-up itself can account for. A slot that holds
        anything else was reached by another request in between, and is not kept.
        """
        if not self.kv_dir:
            return None
        result, failure = self._save_state(self.prefix_state_name(prefix), expect_tokens)
        if result is None:
            self.log("demo: could not save the prefix state (%s); the next start prefills again" % failure)
            return None
        # One prefix on disk, and no conversation built on another one: a file for another model,
        # launch or prompt can never be loaded again.
        self._drop_other_states(self._state_identity(prefix))
        self.log(
            "demo: prefix state saved: %d tokens, %s bytes in %d ms; later starts load it instead of prefilling"
            % (result["tokens"], result["bytes"], result["save_ms"])
        )
        return result

    def conversation_save_due(self, now=None, idle_s=None):
        """True when the slot holds a finished turn that is not on disk yet, and nothing is using it."""
        now = time.monotonic() if now is None else now
        idle_s = self.conversation_idle_s if idle_s is None else idle_s
        with self._lock:
            return bool(
                self.kv_dir
                and self.conversation_idle_s > 0
                and self._slot_dirty
                and self._slot_on_prefix
                and self.streams == 0
                and self.state == ENGINE_STATE_WARM
                and now - self.last_request_at >= idle_s
            )

    def save_conversation(self, force=False):
        """Write the idle slot to disk, so the next engine launch continues the conversation warm.

        One attempt per change of the slot: a save that fails is not tried again until another turn
        has run. `force` skips the wait, for an engine that is about to be released.
        """
        with self._ready_lock:
            if not self.conversation_save_due(idle_s=0.0 if force else None):
                return None
            with self._lock:
                drops = self._conversation_drops
            name = self.conversation_state_name()
            result, failure = self._save_state(name)
            with self._lock:
                self._slot_dirty = False
                dropped = drops != self._conversation_drops
                self.conversation_state = dict(result or {}) if not dropped else {}
            if result is None:
                self.log(
                    "demo: could not save the conversation state (%s); a relaunched engine prefills it again" % failure
                )
                return None
            if dropped:
                # Its chat was deleted while the file was being written.
                path = os.path.join(self.kv_dir, name)
                self._remove_quietly(path, path + ".sha256")
                return None
            self.log(
                "demo: conversation state saved: %d tokens, %s bytes in %d ms; a relaunched engine loads it"
                % (result["tokens"], result["bytes"], result["save_ms"])
            )
            return result

    def drop_conversation(self):
        """Forget the saved conversation: a chat was deleted, and its tokens must not outlive it.

        The slot in memory may still hold that chat, so it is not written again until another
        request has replaced it.
        """
        with self._lock:
            self._conversation_drops += 1
            self._slot_dirty = False
            self.conversation_state = {}
        if self.kv_dir:
            path = os.path.join(self.kv_dir, self.conversation_state_name())
            self._remove_quietly(path, path + ".sha256")

    # -- warm-up -------------------------------------------------------------------------------
    def warm_up(self, announce=True):
        """Prefill the stable system prefix once, so the first real message hits the KV cache.

        `announce=False` re-warms the same prefix without touching engine state: the agent
        toggle uses it to hide a cold prefill behind the user's own typing.

        A conversation the last engine left on disk comes first. It starts with the same prefix, so
        it serves a new chat as well, and a continued one without prefilling its history; no warm-up
        request follows it, because that request would cut the slot back to the prefix.

        Otherwise the prefix comes from its own saved state when there is one (a file read), and is
        prefilled (~90 ms per token) and saved when there is none. The same one-token completion is
        sent either way: after a restore it is the proof that the engine reuses the restored tokens.
        """
        if not self._wait_for_engine(time.monotonic() + self.start_timeout_s):
            if announce:
                self._set_state(ENGINE_STATE_LOADING, "engine did not answer")
            return False
        prefix = warmup_system_prompt()
        # The lock keeps chat requests off the slot until the prefix is in it and saved, so the
        # prefix file never holds anything but the prefix and this fixed turn.
        with self._ready_lock:
            conversation = self.restore_conversation(prefix) if self._prefix_due() else None
            if conversation:
                self._prefix_given()
                with self._lock:
                    self.prefix_state = dict(conversation, source="conversation")
                error = None
            else:
                error = self._warm_prefix(prefix)
        self.note_request()
        if announce:
            self._set_state(ENGINE_STATE_WARM, "warm-up finished")
        if conversation:
            self.log(
                "demo: no warm-up request: the restored conversation holds the prefix (%d tokens in the slot)"
                % conversation["tokens"]
            )
            return True
        if error:
            self.log("demo: warm-up failed (%s); the first message pays the cold prefill" % error)
        else:
            self.log(
                "demo: warm-up %sms, prompt %s tokens (%d chars of system prompt): the first message starts warm"
                % (
                    int((self.warmup_ttft_s or 0) * 1000),
                    self.warmup_prompt_tokens if self.warmup_prompt_tokens is not None else "?",
                    len(prefix),
                )
            )
        return True

    def _warm_prefix(self, prefix):
        """Restore or prefill the prefix, with `_ready_lock` held; returns the warm-up's error, if any."""
        restored = self.restore_prefix(prefix) if self._prefix_due() else None
        started = time.monotonic()
        first_token, error, evaluated, cached = self._warm_up_request(prefix)
        self._prefix_given()
        if evaluated is not None:
            self.warmup_prompt_tokens = evaluated
        if first_token is not None:
            self.warmup_ttft_s = round(first_token - started, 2)
        from_disk = bool(
            restored
            and not error
            and cached is not None
            and cached >= ENGINE_PREFIX_STATE_MIN_CACHED * restored["tokens"]
        )
        if restored and not error and not from_disk:
            self.log(
                "demo: the restored prefix state was not reused (%s of %s tokens cached); prefilled again"
                % (cached, restored["tokens"])
            )
            stale = os.path.join(self.kv_dir, self.prefix_state_name(prefix))
            self._remove_quietly(stale, stale + ".sha256")
        saved = None
        if (
            self.kv_dir
            and not error
            and not from_disk
            and evaluated is not None
            and not os.path.isfile(os.path.join(self.kv_dir, self.prefix_state_name(prefix)))
        ):
            # llama-server reports the tokens it evaluated and the ones it reused separately.
            saved = self.save_prefix(prefix, expect_tokens=(evaluated + (cached or 0), evaluated))
        if from_disk:
            with self._lock:
                self.prefix_state = dict(restored, source="disk")
        elif saved:
            with self._lock:
                self.prefix_state = dict(saved, source="prefill")
        return error

    def _warm_up_request(self, prefix):
        """One one-token completion on the prefix: (first token time, error, tokens evaluated, tokens cached)."""
        payload = {
            "model": self.model or DEFAULT_MODEL,
            "messages": [
                {"role": "system", "content": prefix},
                {"role": "user", "content": "Warm the prompt cache."},
            ],
            "max_tokens": ENGINE_WARMUP_MAX_TOKENS,
            "temperature": 0,
            "stream": True,
            "cache_prompt": True,
        }
        first_token = None
        error = None
        evaluated = None
        cached = None
        try:
            with open_engine(
                self.engine,
                "/v1/chat/completions",
                data=json.dumps(payload).encode("utf-8"),
                headers={"content-type": "application/json", "accept": "text/event-stream"},
                timeout=max(30.0, self.start_timeout_s),
            ) as resp:
                for raw in resp:
                    line = raw.decode("utf-8", "replace").rstrip("\r\n")
                    timings = engine_timings(line)
                    if timings:
                        evaluated = timing_int(timings, "prompt_n", "prompt_tokens")
                        cached = timing_int(timings, "cache_n", "cached_tokens")
                    kind, value = classify_engine_sse_line(line)
                    if kind == "error":
                        error = value
                        break
                    # TTFT is the first token; the loop keeps reading only for the final frame's
                    # timings (max_tokens is 1, so this is one more frame, not a generation).
                    if kind == "token" and first_token is None:
                        first_token = time.monotonic()
                    if kind == "done":
                        break
        except Exception as failure:
            error = str(failure)
        return first_token, error, evaluated, cached

    # -- threads -------------------------------------------------------------------------------
    def _idle_tick(self):
        if self.conversation_save_due():
            self.save_conversation()
        if self.should_release():
            # An idle release shorter than the save wait: write the conversation before it goes.
            self.save_conversation(force=True)
            self.release()

    def _idle_loop(self):
        waits = [w for w in (self.idle_timeout_s, self.conversation_idle_s if self.kv_dir else 0) if w > 0]
        interval = min(5.0, max(0.05, min(waits) / 4.0)) if waits else 5.0
        while not self._stop.wait(interval):
            self._idle_tick()

    def start(self, warmup=True):
        if warmup:
            threading.Thread(target=self.warm_up, name="engine-warmup", daemon=True).start()
        threading.Thread(target=self._idle_loop, name="engine-idle", daemon=True).start()
        return self

    def stop(self):
        self._stop.set()


class _UnixHTTPConnection(http.client.HTTPConnection):
    """HTTP/1.1 on an AF_UNIX stream socket: the engine transport inside the Omdroid guest."""

    def __init__(self, socket_path, timeout):
        super().__init__("localhost", timeout=timeout)
        self._socket_path = socket_path

    def connect(self):
        sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        sock.settimeout(self.timeout)
        try:
            sock.connect(self._socket_path)
        except OSError:
            sock.close()
            raise
        self.sock = sock


def engine_unix_path(engine):
    """The AF_UNIX path named by an engine spec (`unix:/path` or a bare absolute path), else None."""
    if engine.startswith("unix:"):
        return engine[len("unix:"):]
    if engine.startswith("/"):
        return engine
    return None


def engine_base_url(engine):
    """The URL prefix of an engine spec; a unix socket keeps `localhost` as the Host header."""
    if engine_unix_path(engine) is not None:
        return "http://localhost"
    return engine.rstrip("/")


class EngineResponse:
    """One engine HTTP response as a context manager; closing it also closes a unix connection."""

    def __init__(self, response, connection=None):
        self._response = response
        self._connection = connection

    def __enter__(self):
        return self

    def __exit__(self, *exc):
        self.close()
        return False

    def __iter__(self):
        return iter(self._response)

    def read(self, *args):
        return self._response.read(*args)

    def close(self):
        try:
            self._response.close()
        finally:
            if self._connection is not None:
                self._connection.close()


def open_engine(engine, path, data=None, headers=None, timeout=600):
    """One request to the engine, returning an EngineResponse.

    A TCP engine (`http://host:port`) goes through urllib as it always did. `unix:/path` is a plain
    HTTP exchange on an AF_UNIX connection, because loopback TCP to a listener inside the Omdroid
    guest hangs on the phone while unix sockets complete (measured on the Galaxy Z Fold). Status
    codes >= 400 raise urllib.error.HTTPError in both modes, so callers keep one error path.
    """
    headers = dict(headers or {})
    socket_path = engine_unix_path(engine)
    if socket_path is None:
        req = urllib.request.Request(engine_base_url(engine) + path, data=data, headers=headers)
        return EngineResponse(urllib.request.urlopen(req, timeout=timeout))
    conn = _UnixHTTPConnection(socket_path, timeout=timeout)
    method = "POST" if data is not None else "GET"
    try:
        conn.request(method, path, body=data, headers=headers)
        response = conn.getresponse()
    except Exception:
        conn.close()
        raise
    if response.status >= 400:
        body = response.read()
        status, reason, response_headers = response.status, response.reason, response.headers
        response.close()
        conn.close()
        raise urllib.error.HTTPError(
            engine_base_url(engine) + path, status, reason, response_headers, io.BytesIO(body)
        )
    return EngineResponse(response, conn)


class ThreadingUnixHTTPServer(socketserver.ThreadingMixIn, socketserver.UnixStreamServer):
    """The same HTTP handler over an AF_UNIX socket, so a guest client can reach the UI."""

    daemon_threads = True

    def get_request(self):
        request, _ = super().get_request()
        # BaseHTTPRequestHandler reads client_address for its log lines; a socket has no peer tuple.
        return request, ("unix", 0)


_UNSUPPORTED_DIR_FSYNC_ERRNOS = tuple(
    code
    for code in (
        getattr(errno, "EINVAL", None),
        getattr(errno, "EBADF", None),
        getattr(errno, "ENOTSUP", None),
        getattr(errno, "EOPNOTSUPP", None),
    )
    if code is not None
)


def _fsync_dir(directory):
    """Fsync a directory descriptor so renames/unlinks inside it survive power loss or LMK kills."""
    if not directory or not os.path.isdir(directory):
        return
    flags = os.O_RDONLY | getattr(os, "O_DIRECTORY", 0)
    dir_fd = None
    try:
        dir_fd = os.open(directory, flags)
        os.fsync(dir_fd)
    except OSError as error:
        if error.errno not in _UNSUPPORTED_DIR_FSYNC_ERRNOS:
            raise
    finally:
        if dir_fd is not None:
            try:
                os.close(dir_fd)
            except OSError:
                pass


def _prune_stale_temps(directory):
    """Remove leftover `.tmp-*` regular files in `directory` from interrupted atomic writes."""
    if not directory or not os.path.isdir(directory):
        return []
    pruned = []
    for name in sorted(os.listdir(directory)):
        if not name.startswith(".tmp-"):
            continue
        full = os.path.join(directory, name)
        if os.path.islink(full) or not os.path.isfile(full):
            continue
        try:
            os.unlink(full)
            pruned.append(name)
        except FileNotFoundError:
            continue
        except OSError as error:
            print("demo: could not prune stale temp %s: %s" % (full, error), flush=True)
    if pruned:
        _fsync_dir(directory)
    return pruned


def _quarantine_file(path, reason):
    """Move a corrupt JSON file into `<parent>/.corrupt/` so subsequent reads do not 500."""
    parent = os.path.dirname(path)
    base = os.path.basename(path)
    corrupt_dir = os.path.join(parent, ".corrupt")
    try:
        os.makedirs(corrupt_dir, exist_ok=True)
        dest = os.path.join(corrupt_dir, base)
        if os.path.exists(dest):
            stem, ext = os.path.splitext(base)
            stamp = "%d-%s" % (int(time.time() * 1000), uuid.uuid4().hex[:6])
            dest = os.path.join(corrupt_dir, "%s-%s%s" % (stem, stamp, ext))
        os.replace(path, dest)
        _fsync_dir(corrupt_dir)
        _fsync_dir(parent)
        print("demo: quarantined corrupt file %s -> %s (%s)" % (path, dest, reason), flush=True)
        return dest
    except FileNotFoundError:
        return None
    except OSError as error:
        print("demo: failed to quarantine corrupt file %s (%s): %s" % (path, reason, error), flush=True)
        return None


class ChatStore:
    """Thread-safe atomic JSON chat store under $HOME/.local/share/tensorfold/chats/."""

    def __init__(self, base_dir=None):
        self._base_dir = base_dir
        self._lock = threading.RLock()

    @property
    def root(self):
        return self._base_dir if self._base_dir is not None else get_chats_dir()

    def _path_for(self, chat_id):
        if not isinstance(chat_id, str) or not CHAT_ID_RE.match(chat_id):
            raise ValueError("invalid chat id")
        return os.path.join(self.root, chat_id + ".json")

    def _atomic_write(self, path, data):
        directory = os.path.dirname(path)
        os.makedirs(directory, exist_ok=True)
        fd, tmp_path = tempfile.mkstemp(prefix=".tmp-", suffix=".json", dir=directory)
        try:
            with os.fdopen(fd, "w", encoding="utf-8") as fh:
                json.dump(data, fh, ensure_ascii=False, indent=2)
                fh.write("\n")
                fh.flush()
                os.fsync(fh.fileno())
            os.replace(tmp_path, path)
            _fsync_dir(directory)
        except Exception:
            try:
                os.unlink(tmp_path)
            except OSError:
                pass
            raise

    def _normalize_message(self, item, fallback_ts):
        if not isinstance(item, dict):
            return None
        mtype = str(item.get("type") or item.get("role") or "")
        if mtype not in ("user", "assistant", "tool"):
            return None
        ts = str(item.get("ts") or fallback_ts)
        if mtype == "tool":
            status = str(item.get("status") or "ok")
            if status not in TOOL_STATUSES:
                status = "error"
            raw_ec = item.get("exit_code")
            exit_code = raw_ec if (isinstance(raw_ec, int) and not isinstance(raw_ec, bool)) else None
            msg = {
                "type": "tool",
                "role": "tool",
                "command": str(item.get("command") if item.get("command") is not None else ""),
                "output": str(item.get("output") if item.get("output") is not None else ""),
                "status": status,
                "exit_code": exit_code,
                "ts": ts,
            }
            approval = item.get("approval")
            if isinstance(approval, str) and approval in TOOL_APPROVALS:
                msg["approval"] = approval
            cwd = item.get("cwd")
            if isinstance(cwd, str) and cwd:
                msg["cwd"] = cwd
            protocol = item.get("protocol")
            if isinstance(protocol, str) and protocol in TOOL_PROTOCOLS:
                msg["protocol"] = protocol
            reason = item.get("reason")
            if isinstance(reason, str) and reason:
                msg["reason"] = reason
            violation = item.get("protocol_violation")
            if isinstance(violation, str) and violation:
                msg["protocol_violation"] = violation
            if item.get("root") is True:
                msg["root"] = True
            if item.get("tool") == "device":
                action = str(item.get("action") or "")
                if action in DEVICE_ACTIONS:
                    msg["tool"] = "device"
                    msg["action"] = action
                    msg["args"] = _device_args_snapshot(item.get("args"))
            return msg
        msg = {
            "type": mtype,
            "role": mtype,
            "content": str(item.get("content") if item.get("content") is not None else ""),
            "ts": ts,
        }
        if mtype == "assistant":
            msg["truncated"] = bool(item.get("truncated", False))
            if isinstance(item.get("stats"), dict):
                msg["stats"] = item["stats"]
        return msg

    def _normalize(self, raw, chat_id):
        ts = now_iso()
        messages = []
        raw_msgs = raw.get("messages")
        if isinstance(raw_msgs, list):
            for item in raw_msgs:
                norm = self._normalize_message(item, ts)
                if norm is not None:
                    messages.append(norm)
        return {
            "id": str(raw.get("id") or chat_id),
            "title": str(raw.get("title") or "New chat"),
            "created": str(raw.get("created") or ts),
            "updated": str(raw.get("updated") or raw.get("created") or ts),
            "system": str(raw.get("system") if raw.get("system") is not None else DEFAULT_SYSTEM),
            "temperature": parse_temperature(raw.get("temperature", DEFAULT_TEMPERATURE)),
            "max_tokens": parse_max_tokens(raw.get("max_tokens", DEFAULT_MAX_TOKENS)),
            "seed": parse_seed(raw.get("seed", DEFAULT_SEED)),
            "model": str(raw.get("model") or ""),
            "auto_run": bool(raw.get("auto_run", False)),
            "messages": messages,
        }

    def prune_stale_temps(self):
        with self._lock:
            return _prune_stale_temps(self.root)

    def list_chats(self):
        with self._lock:
            directory = self.root
            if not os.path.isdir(directory):
                return []
            items = []
            for name in os.listdir(directory):
                if not name.endswith(".json") or name.startswith("."):
                    continue
                cid = name[:-5]
                if not CHAT_ID_RE.match(cid):
                    continue
                path = os.path.join(directory, name)
                try:
                    with open(path, "r", encoding="utf-8") as fh:
                        raw = json.load(fh)
                    if not isinstance(raw, dict):
                        _quarantine_file(path, "root JSON value is not an object")
                        continue
                    chat = self._normalize(raw, cid)
                    items.append({
                        "id": chat["id"],
                        "title": chat["title"],
                        "updated": chat["updated"],
                        "message_count": len(chat["messages"]),
                        "auto_run": bool(chat.get("auto_run", False)),
                    })
                except FileNotFoundError:
                    continue
                except Exception as error:
                    _quarantine_file(path, str(error))
                    continue
            items.sort(key=lambda c: c["updated"], reverse=True)
            return items

    def create(
        self,
        title=None,
        system=None,
        temperature=None,
        max_tokens=None,
        seed=None,
        model=None,
        auto_run=False,
    ):
        with self._lock:
            cid = uuid.uuid4().hex[:16]
            ts = now_iso()
            clean_title = str(title or "").strip()[:120] or "New chat"
            chat = {
                "id": cid,
                "title": clean_title,
                "created": ts,
                "updated": ts,
                "system": str(system) if system is not None else DEFAULT_SYSTEM,
                "temperature": parse_temperature(temperature) if temperature is not None else DEFAULT_TEMPERATURE,
                "max_tokens": parse_max_tokens(max_tokens) if max_tokens is not None else DEFAULT_MAX_TOKENS,
                "seed": parse_seed(seed),
                "model": str(model).strip() if model else "",
                "auto_run": bool(auto_run),
                "messages": [],
            }
            self._atomic_write(self._path_for(cid), chat)
            return chat

    def get(self, chat_id):
        with self._lock:
            path = self._path_for(chat_id)
            if not os.path.isfile(path):
                return None
            try:
                with open(path, "r", encoding="utf-8") as fh:
                    raw = json.load(fh)
                if not isinstance(raw, dict):
                    _quarantine_file(path, "root JSON value is not an object")
                    return None
                return self._normalize(raw, chat_id)
            except FileNotFoundError:
                return None
            except Exception as error:
                _quarantine_file(path, str(error))
                return None

    def update(self, chat_id, fields):
        with self._lock:
            chat = self.get(chat_id)
            if chat is None:
                return None
            if "title" in fields and fields["title"] is not None:
                title = str(fields["title"]).strip()
                chat["title"] = title[:120] if title else "New chat"
            if "system" in fields and fields["system"] is not None:
                chat["system"] = str(fields["system"])
            if "temperature" in fields and fields["temperature"] is not None:
                chat["temperature"] = parse_temperature(fields["temperature"])
            if "max_tokens" in fields and fields["max_tokens"] is not None:
                chat["max_tokens"] = parse_max_tokens(fields["max_tokens"])
            if "seed" in fields:
                chat["seed"] = parse_seed(fields["seed"])
            if "model" in fields and fields["model"] is not None:
                chat["model"] = str(fields["model"]).strip()
            if "auto_run" in fields and fields["auto_run"] is not None:
                if not isinstance(fields["auto_run"], bool):
                    raise ValueError("auto_run must be a boolean")
                chat["auto_run"] = fields["auto_run"]
            if "truncate_to" in fields and fields["truncate_to"] is not None:
                if isinstance(fields["truncate_to"], bool):
                    raise ValueError("truncate_to must be an integer")
                idx = int(fields["truncate_to"])
                if idx < 0 or idx > len(chat["messages"]):
                    raise ValueError("truncate_to out of range")
                chat["messages"] = chat["messages"][:idx]
            chat["updated"] = now_iso()
            self._atomic_write(self._path_for(chat_id), chat)
            return chat

    def append_message(
        self,
        chat_id,
        role,
        content="",
        truncated=False,
        stats=None,
        auto_title=False,
        command=None,
        output=None,
        status=None,
        exit_code=None,
        approval=None,
        cwd=None,
        protocol=None,
        reason=None,
        protocol_violation=None,
        root=None,
        tool=None,
        action=None,
        args=None,
    ):
        with self._lock:
            chat = self.get(chat_id)
            if chat is None:
                return None
            if role not in ("user", "assistant", "tool"):
                raise ValueError("invalid message type")
            if role == "tool":
                st = str(status if status is not None else "ok")
                if st not in TOOL_STATUSES:
                    raise ValueError("invalid tool status")
                ec_val = None
                if exit_code is not None:
                    if isinstance(exit_code, bool):
                        raise ValueError("exit_code must be an integer")
                    ec_val = int(exit_code)
                msg = {
                    "type": "tool",
                    "role": "tool",
                    "command": str(command if command is not None else ""),
                    "output": str(output if output is not None else ""),
                    "status": st,
                    "exit_code": ec_val,
                    "ts": now_iso(),
                }
                if approval is not None:
                    ap = str(approval)
                    if ap not in TOOL_APPROVALS:
                        raise ValueError("invalid tool approval")
                    msg["approval"] = ap
                if cwd:
                    msg["cwd"] = str(cwd)
                if protocol is not None:
                    pr = str(protocol)
                    if pr not in TOOL_PROTOCOLS:
                        raise ValueError("invalid tool protocol")
                    msg["protocol"] = pr
                if reason:
                    msg["reason"] = str(reason)
                if protocol_violation:
                    msg["protocol_violation"] = str(protocol_violation)
                if root is True:
                    msg["root"] = True
                if tool == "device":
                    msg["tool"] = "device"
                    if action is not None:
                        msg["action"] = str(action)
                    msg["args"] = _device_args_snapshot(args)
            else:
                msg = {
                    "type": role,
                    "role": role,
                    "content": str(content),
                    "ts": now_iso(),
                }
                if role == "assistant":
                    msg["truncated"] = bool(truncated)
                    if stats is not None:
                        msg["stats"] = stats
            chat["messages"].append(msg)
            if auto_title and role == "user" and chat["title"] in ("", "New chat"):
                chat["title"] = derive_title(content)
            chat["updated"] = now_iso()
            self._atomic_write(self._path_for(chat_id), chat)
            return chat

    def prepare_turn(
        self,
        chat_id=None,
        prompt=None,
        system=None,
        temperature=None,
        max_tokens=None,
        seed=None,
        seed_set=False,
        model=None,
        regenerate=False,
        edit_index=None,
    ):
        with self._lock:
            if chat_id:
                chat = self.get(chat_id)
                if chat is None:
                    return None
            else:
                if regenerate:
                    raise ValueError("chat_id required for regenerate")
                chat = self.create()

            if system is not None:
                chat["system"] = str(system)
            if temperature is not None:
                chat["temperature"] = parse_temperature(temperature)
            if max_tokens is not None:
                chat["max_tokens"] = parse_max_tokens(max_tokens)
            if seed_set:
                chat["seed"] = parse_seed(seed)
            if model is not None and str(model).strip():
                chat["model"] = str(model).strip()

            if regenerate:
                while chat["messages"] and (chat["messages"][-1].get("type") or chat["messages"][-1].get("role")) in ("assistant", "tool"):
                    chat["messages"].pop()
                if not chat["messages"] or (chat["messages"][-1].get("type") or chat["messages"][-1].get("role")) != "user":
                    raise ValueError("no user message to regenerate")
            else:
                text = str(prompt or "").strip()
                if not text:
                    raise ValueError("empty prompt")
                if edit_index is not None:
                    if isinstance(edit_index, bool):
                        raise ValueError("edit_index must be an integer")
                    idx = int(edit_index)
                    if idx < 0 or idx > len(chat["messages"]):
                        raise ValueError("edit_index out of range")
                    chat["messages"] = chat["messages"][:idx]
                chat["messages"].append({
                    "type": "user",
                    "role": "user",
                    "content": text,
                    "ts": now_iso(),
                })
                if chat["title"] in ("", "New chat"):
                    chat["title"] = derive_title(text)

            chat["updated"] = now_iso()
            self._atomic_write(self._path_for(chat["id"]), chat)
            return chat

    def delete(self, chat_id):
        with self._lock:
            path = self._path_for(chat_id)
            if not os.path.isfile(path):
                return False
            os.unlink(path)
            _fsync_dir(os.path.dirname(path))
            return True


class UiPrefsStore:
    """Thread-safe atomic JSON store for local UI preferences (works when WebView DOM storage is off)."""

    def __init__(self, path=None):
        self._path = path
        self._lock = threading.RLock()

    @property
    def path(self):
        return self._path if self._path is not None else get_prefs_path()

    def prune_stale_temps(self):
        with self._lock:
            return _prune_stale_temps(os.path.dirname(self.path))

    def get(self):
        with self._lock:
            p = self.path
            data = {}
            if os.path.isfile(p):
                try:
                    with open(p, "r", encoding="utf-8") as fh:
                        raw = json.load(fh)
                    if isinstance(raw, dict):
                        data = raw
                    else:
                        _quarantine_file(p, "ui prefs JSON root is not an object")
                except FileNotFoundError:
                    data = {}
                except Exception as error:
                    _quarantine_file(p, str(error))
                    data = {}
            return {
                "agent_intro_seen": bool(data.get("agent_intro_seen", False)),
            }

    def update(self, fields):
        with self._lock:
            cur = self.get()
            if "agent_intro_seen" in fields:
                if not isinstance(fields["agent_intro_seen"], bool):
                    raise ValueError("agent_intro_seen must be a boolean")
                cur["agent_intro_seen"] = fields["agent_intro_seen"]
            p = self.path
            directory = os.path.dirname(p)
            os.makedirs(directory, exist_ok=True)
            fd, tmp_path = tempfile.mkstemp(prefix=".tmp-", suffix=".json", dir=directory)
            try:
                with os.fdopen(fd, "w", encoding="utf-8") as fh:
                    json.dump(cur, fh, ensure_ascii=False, indent=2)
                    fh.write("\n")
                    fh.flush()
                    os.fsync(fh.fileno())
                os.replace(tmp_path, p)
                _fsync_dir(directory)
            except Exception:
                try:
                    os.unlink(tmp_path)
                except OSError:
                    pass
                raise
            return cur


class PendingDecision:
    def __init__(self, cmd_id, run_id, chat_id, command, cwd):
        self.cmd_id = cmd_id
        self.run_id = run_id
        self.chat_id = chat_id
        self.command = command
        self.cwd = cwd
        self.event = threading.Event()
        self.decision = None


class AgentRun:
    def __init__(self, run_id, chat_id):
        self.run_id = run_id
        self.chat_id = chat_id
        self.cancel_event = threading.Event()
        self.done_event = threading.Event()
        self._upstream_lock = threading.Lock()
        self._upstream = None

    def set_upstream(self, upstream):
        with self._upstream_lock:
            self._upstream = upstream

    def cancel(self):
        self.cancel_event.set()
        with self._upstream_lock:
            up = self._upstream
            self._upstream = None
        if up is not None:
            try:
                up.close()
            except Exception:
                pass


class AgentCoordinator:
    """Tracks active agent runs and pending command approvals across HTTP threads."""

    def __init__(self):
        self._lock = threading.Lock()
        self._runs = {}
        self._pending = {}

    def start_run(self, chat_id):
        run = AgentRun(uuid.uuid4().hex[:12], chat_id)
        with self._lock:
            self._runs[run.run_id] = run
        return run

    def finish_run(self, run_id):
        with self._lock:
            run = self._runs.pop(run_id, None)
            stale = [cid for cid, p in self._pending.items() if p.run_id == run_id]
            for cid in stale:
                p = self._pending.pop(cid, None)
                if p is not None:
                    p.event.set()
        if run is not None:
            run.done_event.set()

    def stop_run(self, run_id=None, chat_id=None, wait_timeout=2.0):
        matched = []
        with self._lock:
            if run_id:
                run = self._runs.get(run_id)
                if run is not None:
                    matched.append(run)
            elif chat_id:
                for run in self._runs.values():
                    if run.chat_id == chat_id:
                        matched.append(run)
            for run in matched:
                for p in self._pending.values():
                    if p.run_id == run.run_id:
                        p.event.set()
        for run in matched:
            run.cancel()
        if matched and wait_timeout and wait_timeout > 0:
            deadline = time.monotonic() + float(wait_timeout)
            for run in matched:
                rem = deadline - time.monotonic()
                if rem <= 0:
                    break
                run.done_event.wait(timeout=rem)
        return len(matched) > 0

    def create_pending(self, run_id, chat_id, command, cwd):
        cmd_id = uuid.uuid4().hex[:12]
        pending = PendingDecision(cmd_id, run_id, chat_id, command, cwd)
        with self._lock:
            self._pending[cmd_id] = pending
        return pending

    def remove_pending(self, cmd_id):
        with self._lock:
            self._pending.pop(cmd_id, None)

    def submit_decision(self, cmd_id, decision):
        if decision not in AGENT_DECISIONS:
            return 400, {"error": "decision must be approve, deny, or auto"}
        if not isinstance(cmd_id, str) or not cmd_id.strip():
            return 400, {"error": "missing command id"}
        with self._lock:
            pending = self._pending.get(cmd_id)
            if pending is None:
                return 404, {"error": "no pending command with that id"}
            if pending.decision is not None:
                return 409, {"error": "decision already recorded"}
            pending.decision = decision
            pending.event.set()
            return 200, {
                "id": cmd_id,
                "decision": decision,
                "chat_id": pending.chat_id,
                "status": "accepted",
            }


PAGE = r"""<!doctype html>
<html lang="en">
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover">
<meta name="color-scheme" content="light dark">
<title>Omdroid Agent &middot; Local Chat</title>
<style>
  :root {
    color-scheme: light dark;
    --bg: #F6F7FC;
    --surface: #FFFFFF;
    --surface-variant: #EDEFFA;
    --primary: #2336B8;
    --on-primary: #FFFFFF;
    --primary-container: #DFE4FF;
    --on-primary-container: #101A6B;
    --accent: #B02E6E;
    --on-surface: #0B1030;
    --on-surface-variant: #4A5170;
    --outline: #C9CFE8;
    --err-bg: #FDECF2;
    --err-text: #7A103D;
    --code-bg: #E6E9F7;
    --scrim: rgba(5, 7, 31, 0.45);
  }
  @media (prefers-color-scheme: dark) {
    :root {
      --bg: #05071F;
      --surface: #10142F;
      --surface-variant: #1B2145;
      --primary: #4C5BF5;
      --on-primary: #FFFFFF;
      --primary-container: #232B7A;
      --on-primary-container: #E8EAF6;
      --accent: #E85D9E;
      --on-surface: #E8EAF6;
      --on-surface-variant: #A9B0D0;
      --outline: #2B3260;
      --err-bg: #2A1226;
      --err-text: #FFD6E5;
      --code-bg: #0A0D24;
      --scrim: rgba(0, 0, 0, 0.62);
    }
  }
  * { box-sizing: border-box; }
  html, body { height: 100%; margin: 0; }
  body {
    font: 15px/1.5 ui-sans-serif, system-ui, -apple-system, sans-serif;
    background: var(--bg);
    color: var(--on-surface);
    display: flex;
    height: 100vh;
    height: 100dvh;
    overflow: hidden;
  }

  /* Sidebar */
  #scrim {
    display: none;
    position: fixed;
    inset: 0;
    background: var(--scrim);
    z-index: 20;
  }
  #scrim.open { display: block; }
  aside#sidebar {
    width: 272px;
    flex: 0 0 272px;
    background: var(--surface);
    border-right: 1px solid var(--outline);
    display: flex;
    flex-direction: column;
    min-height: 0;
    z-index: 30;
    transition: margin-left 0.18s ease, transform 0.18s ease;
  }
  aside#sidebar.collapsed { margin-left: -272px; }
  .sb-head {
    padding: 12px;
    border-bottom: 1px solid var(--outline);
    display: flex;
    gap: 8px;
    align-items: center;
  }
  .sb-head .new-btn {
    flex: 1;
    padding: 9px 12px;
    border-radius: 10px;
    border: 0;
    background: var(--primary);
    color: var(--on-primary);
    font: inherit;
    font-weight: 600;
    cursor: pointer;
    text-align: left;
  }
  .sb-head .new-btn:hover { filter: brightness(1.06); }
  .sb-close {
    display: none;
    padding: 8px 10px;
    border-radius: 10px;
    border: 1px solid var(--outline);
    background: var(--surface-variant);
    color: var(--on-surface);
    font: inherit;
    cursor: pointer;
  }
  #chat-list {
    flex: 1;
    overflow-y: auto;
    padding: 8px;
    display: flex;
    flex-direction: column;
    gap: 4px;
  }
  .chat-empty-list {
    padding: 18px 10px;
    font-size: 13px;
    color: var(--on-surface-variant);
    text-align: center;
  }
  .chat-item {
    border-radius: 10px;
    padding: 8px 10px;
    border: 1px solid transparent;
    cursor: pointer;
    display: flex;
    flex-direction: column;
    gap: 4px;
    background: transparent;
    color: var(--on-surface);
  }
  .chat-item:hover { background: var(--surface-variant); }
  .chat-item.active {
    background: var(--primary-container);
    color: var(--on-primary-container);
    border-color: var(--primary);
  }
  .chat-row {
    display: flex;
    align-items: center;
    gap: 6px;
    min-width: 0;
  }
  .chat-title {
    flex: 1;
    min-width: 0;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
    font-size: 14px;
    font-weight: 500;
  }
  .chat-time {
    font-size: 11px;
    color: var(--on-surface-variant);
  }
  .chat-item.active .chat-time { color: var(--on-primary-container); opacity: 0.8; }
  .chat-tools {
    display: flex;
    gap: 4px;
    flex-shrink: 0;
  }
  .icon-btn {
    padding: 3px 6px;
    border-radius: 6px;
    border: 1px solid var(--outline);
    background: var(--surface);
    color: var(--on-surface-variant);
    font-size: 12px;
    line-height: 1.2;
    cursor: pointer;
  }
  .icon-btn:hover { color: var(--on-surface); border-color: var(--primary); }
  .icon-btn.danger:hover { color: var(--err-text); background: var(--err-bg); border-color: var(--accent); }
  .inline-edit-row, .confirm-row {
    display: flex;
    gap: 4px;
    align-items: center;
    margin-top: 2px;
  }
  .inline-edit-row input {
    flex: 1;
    min-width: 0;
    padding: 5px 8px;
    border-radius: 7px;
    border: 1px solid var(--primary);
    background: var(--surface);
    color: var(--on-surface);
    font: inherit;
    font-size: 13px;
  }
  .confirm-row span { font-size: 12px; color: var(--err-text); font-weight: 600; flex: 1; }
  .sb-foot {
    padding: 10px 12px;
    border-top: 1px solid var(--outline);
    font-size: 11px;
    color: var(--on-surface-variant);
  }

  /* Main column */
  main {
    flex: 1;
    min-width: 0;
    display: flex;
    flex-direction: column;
    height: 100%;
    overflow: hidden;
  }
  header {
    position: relative;
    padding: 11px 12px 9px;
    background: var(--surface);
    border-bottom: 1px solid var(--outline);
    display: flex;
    align-items: center;
    gap: 8px;
    flex-wrap: wrap;
  }
  header::before {
    content: "";
    position: absolute;
    top: 0;
    left: 0;
    right: 0;
    height: 3px;
    background: linear-gradient(90deg, var(--primary), var(--accent));
  }
  .hdr-left {
    display: flex;
    align-items: center;
    gap: 8px;
    min-width: 0;
    flex: 1 1 180px;
  }
  .hdr-titles { min-width: 0; }
  h1 {
    margin: 0;
    font-size: 16px;
    font-weight: 650;
    letter-spacing: 0.2px;
    color: var(--on-surface);
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }
  .sub {
    margin-top: 1px;
    font-size: 11.5px;
    color: var(--on-surface-variant);
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }
  .hdr-controls {
    display: flex;
    align-items: center;
    gap: 6px;
    flex-wrap: wrap;
  }
  .tool-btn {
    padding: 6px 10px;
    border-radius: 9px;
    border: 1px solid var(--outline);
    background: var(--surface-variant);
    color: var(--on-surface);
    font: inherit;
    font-size: 13px;
    font-weight: 500;
    cursor: pointer;
    white-space: nowrap;
  }
  .tool-btn:hover { border-color: var(--primary); }
  .tool-btn.active {
    background: var(--primary-container);
    color: var(--on-primary-container);
    border-color: var(--primary);
  }
  select#model-select {
    max-width: 220px;
    padding: 6px 8px;
    border-radius: 9px;
    border: 1px solid var(--outline);
    background: var(--surface-variant);
    color: var(--on-surface);
    font: inherit;
    font-size: 13px;
  }
  .export-wrap { position: relative; }
  .export-menu {
    display: none;
    position: absolute;
    right: 0;
    top: calc(100% + 4px);
    min-width: 168px;
    background: var(--surface);
    border: 1px solid var(--outline);
    border-radius: 10px;
    box-shadow: 0 8px 24px rgba(0, 0, 0, 0.2);
    padding: 4px;
    z-index: 40;
  }
  .export-menu.open { display: flex; flex-direction: column; gap: 2px; }
  .export-menu button {
    width: 100%;
    text-align: left;
    padding: 8px 10px;
    border: 0;
    border-radius: 7px;
    background: transparent;
    color: var(--on-surface);
    font: inherit;
    font-size: 13px;
    cursor: pointer;
  }
  .export-menu button:hover { background: var(--surface-variant); }

  /* Parameters panel */
  #settings-panel {
    display: none;
    background: var(--surface);
    border-bottom: 1px solid var(--outline);
    padding: 12px 14px;
    flex-direction: column;
    gap: 10px;
    max-height: 50vh;
    overflow-y: auto;
  }
  #settings-panel.open { display: flex; }
  .param-field { display: flex; flex-direction: column; gap: 4px; }
  .param-field label {
    font-size: 12px;
    font-weight: 600;
    color: var(--on-surface-variant);
    display: flex;
    justify-content: space-between;
    align-items: center;
  }
  .param-field textarea, .param-field input[type="number"] {
    padding: 8px 10px;
    border-radius: 9px;
    border: 1px solid var(--outline);
    background: var(--surface-variant);
    color: var(--on-surface);
    font: inherit;
    font-size: 13.5px;
  }
  .param-field textarea { resize: vertical; min-height: 58px; }
  .param-grid {
    display: grid;
    grid-template-columns: repeat(auto-fit, minmax(150px, 1fr));
    gap: 10px;
    align-items: end;
  }
  .range-row { display: flex; gap: 8px; align-items: center; }
  .range-row input[type="range"] { flex: 1; accent-color: var(--primary); }
  .range-row input[type="number"] { width: 68px; }
  .param-foot {
    display: flex;
    justify-content: space-between;
    align-items: center;
    gap: 8px;
    flex-wrap: wrap;
  }
  .param-note { font-size: 11.5px; color: var(--on-surface-variant); }

  /* Chat log */
  #log {
    flex: 1;
    overflow-y: auto;
    padding: 16px;
    display: flex;
    flex-direction: column;
    gap: 14px;
  }
  .empty-state {
    margin: auto;
    max-width: 460px;
    text-align: center;
    padding: 24px 18px;
    border-radius: 16px;
    background: var(--surface);
    border: 1px solid var(--outline);
  }
  .empty-state h2 { margin: 0 0 6px; font-size: 18px; color: var(--on-surface); }
  .empty-state p { margin: 4px 0; font-size: 13.5px; color: var(--on-surface-variant); }

  .msg-wrap {
    display: flex;
    flex-direction: column;
    max-width: min(92%, 780px);
    gap: 4px;
  }
  .msg-wrap.me { align-self: flex-end; align-items: flex-end; }
  .msg-wrap.it, .msg-wrap.tool { align-self: flex-start; align-items: flex-start; width: min(94%, 780px); }
  .msg {
    padding: 10px 14px;
    border-radius: 14px;
    word-wrap: break-word;
    overflow-wrap: anywhere;
    max-width: 100%;
  }
  .msg.me {
    background: var(--primary);
    color: var(--on-primary);
    border-bottom-right-radius: 4px;
    white-space: pre-wrap;
  }
  .msg.it {
    background: var(--surface);
    color: var(--on-surface);
    border: 1px solid var(--outline);
    border-bottom-left-radius: 4px;
    width: 100%;
  }
  .msg.tool {
    background: var(--code-bg);
    color: var(--on-surface);
    border: 1px solid var(--outline);
    border-radius: 12px;
    width: 100%;
    padding: 0;
    overflow: hidden;
  }
  .tool-head {
    display: flex;
    align-items: center;
    gap: 6px;
    flex-wrap: wrap;
    padding: 7px 10px;
    background: var(--surface-variant);
    border-bottom: 1px solid var(--outline);
    font-size: 12px;
  }
  .tool-meta {
    flex: 1;
    min-width: 0;
    font-size: 11.5px;
    color: var(--on-surface-variant);
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .tool-cmd-pre {
    margin: 0;
    padding: 8px 12px;
    font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
    font-size: 12.5px;
    line-height: 1.45;
    white-space: pre-wrap;
    overflow-x: auto;
    color: var(--on-surface);
    background: var(--code-bg);
  }
  .tool-status {
    padding: 1px 7px;
    border-radius: 99px;
    font-size: 10.5px;
    font-weight: 650;
    text-transform: uppercase;
    flex-shrink: 0;
  }
  .tool-status.st-pending { background: var(--err-bg); color: var(--err-text); border: 1px solid var(--accent); }
  .tool-status.st-approved { background: var(--primary); color: var(--on-primary); }
  .tool-status.st-ok { background: var(--primary-container); color: var(--on-primary-container); }
  .tool-status.st-error, .tool-status.st-denied { background: var(--err-bg); color: var(--err-text); }
  .tool-status.st-stopped { background: var(--surface); color: var(--on-surface-variant); border: 1px solid var(--outline); }
  .tool-badge-auto {
    padding: 1px 6px;
    border-radius: 99px;
    font-size: 10px;
    font-weight: 650;
    text-transform: uppercase;
    background: var(--err-bg);
    color: var(--err-text);
    border: 1px solid var(--accent);
    flex-shrink: 0;
  }
  .tool-note {
    padding: 6px 10px;
    font-size: 11.5px;
    background: var(--err-bg);
    color: var(--err-text);
    border-top: 1px solid var(--outline);
  }
  .tool-actions {
    display: flex;
    gap: 8px;
    flex-wrap: wrap;
    align-items: center;
    padding: 8px 10px;
    background: var(--surface);
    border-top: 1px solid var(--outline);
  }
  .btn-approve {
    padding: 6px 12px;
    border-radius: 8px;
    border: 0;
    background: var(--primary);
    color: var(--on-primary);
    font: inherit;
    font-size: 12.5px;
    font-weight: 600;
    cursor: pointer;
  }
  .btn-deny {
    padding: 6px 12px;
    border-radius: 8px;
    border: 1px solid var(--outline);
    background: var(--surface-variant);
    color: var(--on-surface);
    font: inherit;
    font-size: 12.5px;
    font-weight: 500;
    cursor: pointer;
  }
  .btn-auto {
    padding: 6px 12px;
    border-radius: 8px;
    border: 1px solid var(--accent);
    background: var(--err-bg);
    color: var(--err-text);
    font: inherit;
    font-size: 12.5px;
    font-weight: 600;
    cursor: pointer;
  }
  .btn-approve[disabled], .btn-deny[disabled], .btn-auto[disabled] {
    opacity: 0.5;
    cursor: default;
  }
  .tool-details {
    border-top: 1px solid var(--outline);
  }
  .tool-details summary {
    padding: 6px 10px;
    font-size: 12px;
    color: var(--on-surface-variant);
    background: var(--surface-variant);
    cursor: pointer;
    user-select: none;
  }
  .tool-out {
    margin: 0;
    padding: 9px 12px;
    overflow-x: auto;
    font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
    font-size: 12.5px;
    line-height: 1.45;
    white-space: pre-wrap;
    border-top: 1px solid var(--outline);
  }
  .chat-auto-pill {
    display: inline-block;
    padding: 0 5px;
    border-radius: 99px;
    font-size: 9.5px;
    font-weight: 700;
    text-transform: uppercase;
    background: var(--err-bg);
    color: var(--err-text);
    border: 1px solid var(--accent);
    flex-shrink: 0;
  }
  .msg.err {
    background: var(--err-bg);
    color: var(--err-text);
    border-color: var(--accent);
  }
  .msg-actions {
    display: flex;
    gap: 6px;
    align-items: center;
    flex-wrap: wrap;
    padding: 0 2px;
  }
  .act-btn {
    padding: 3px 8px;
    border-radius: 7px;
    border: 1px solid var(--outline);
    background: var(--surface);
    color: var(--on-surface-variant);
    font: inherit;
    font-size: 11.5px;
    cursor: pointer;
  }
  .act-btn:hover { color: var(--on-surface); border-color: var(--primary); }
  .act-btn[disabled] { opacity: 0.45; cursor: default; }
  .meta {
    font-size: 11px;
    color: var(--on-surface-variant);
    margin-top: 6px;
    display: flex;
    align-items: center;
    gap: 6px;
    flex-wrap: wrap;
  }
  .badge-trunc {
    display: inline-block;
    padding: 1px 6px;
    border-radius: 99px;
    background: var(--err-bg);
    color: var(--err-text);
    border: 1px solid var(--accent);
    font-size: 10.5px;
    font-weight: 600;
  }

  /* Inline user message editor */
  .edit-box {
    width: min(88vw, 640px);
    display: flex;
    flex-direction: column;
    gap: 6px;
    background: var(--surface);
    border: 1px solid var(--primary);
    border-radius: 12px;
    padding: 10px;
  }
  .edit-box textarea {
    width: 100%;
    min-height: 70px;
    padding: 8px 10px;
    border-radius: 8px;
    border: 1px solid var(--outline);
    background: var(--surface-variant);
    color: var(--on-surface);
    font: inherit;
    resize: vertical;
  }
  .edit-box .edit-btns { display: flex; gap: 6px; justify-content: flex-end; }
  .btn-primary {
    padding: 6px 12px;
    border-radius: 8px;
    border: 0;
    background: var(--primary);
    color: var(--on-primary);
    font: inherit;
    font-size: 13px;
    font-weight: 600;
    cursor: pointer;
  }

  /* Markdown typography inside assistant bubble */
  .md-body > :first-child { margin-top: 0; }
  .md-body > :last-child { margin-bottom: 0; }
  .md-body p { margin: 0.45em 0; }
  .md-body h1, .md-body h2, .md-body h3, .md-body h4, .md-body h5, .md-body h6 {
    margin: 0.7em 0 0.35em;
    line-height: 1.3;
    font-weight: 650;
  }
  .md-body h1 { font-size: 1.3em; }
  .md-body h2 { font-size: 1.18em; }
  .md-body h3 { font-size: 1.08em; }
  .md-body h4, .md-body h5, .md-body h6 { font-size: 1em; }
  .md-body ul, .md-body ol { margin: 0.4em 0; padding-left: 1.45em; }
  .md-body li { margin: 0.2em 0; }
  .md-body blockquote {
    margin: 0.5em 0;
    padding: 4px 10px;
    border-left: 3px solid var(--primary);
    background: var(--surface-variant);
    border-radius: 0 8px 8px 0;
    color: var(--on-surface-variant);
  }
  .md-body hr {
    border: 0;
    border-top: 1px solid var(--outline);
    margin: 0.8em 0;
  }
  .md-body a { color: var(--primary); text-decoration: underline; }
  .md-body code {
    font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
    font-size: 0.9em;
    background: var(--code-bg);
    padding: 1px 5px;
    border-radius: 5px;
  }
  .code-block {
    margin: 0.6em 0;
    border: 1px solid var(--outline);
    border-radius: 10px;
    overflow: hidden;
    background: var(--code-bg);
  }
  .code-head {
    display: flex;
    justify-content: space-between;
    align-items: center;
    padding: 5px 10px;
    background: var(--surface-variant);
    border-bottom: 1px solid var(--outline);
    font-size: 11.5px;
    color: var(--on-surface-variant);
  }
  .code-lang { font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace; }
  .code-copy {
    padding: 2px 8px;
    border-radius: 6px;
    border: 1px solid var(--outline);
    background: var(--surface);
    color: var(--on-surface);
    font: inherit;
    font-size: 11px;
    cursor: pointer;
  }
  .code-copy:hover { border-color: var(--primary); }
  .code-block pre {
    margin: 0;
    padding: 10px 12px;
    overflow-x: auto;
  }
  .code-block pre code {
    background: transparent;
    padding: 0;
    border-radius: 0;
    font-size: 13px;
    line-height: 1.45;
    white-space: pre;
  }

  /* Auto-run warning banner */
  #autorun-banner {
    display: none;
    align-items: center;
    justify-content: space-between;
    gap: 8px;
    flex-wrap: wrap;
    padding: 7px 12px;
    background: var(--err-bg);
    color: var(--err-text);
    border-top: 1px solid var(--accent);
    font-size: 12.5px;
  }
  #autorun-banner.visible { display: flex; }

  /* Agent one-time modal */
  #agent-modal-backdrop {
    display: none;
    position: fixed;
    inset: 0;
    background: var(--scrim);
    z-index: 60;
    align-items: center;
    justify-content: center;
    padding: 16px;
  }
  #agent-modal-backdrop.open { display: flex; }
  .modal-card {
    width: min(100%, 460px);
    background: var(--surface);
    color: var(--on-surface);
    border: 1px solid var(--outline);
    border-radius: 14px;
    padding: 18px;
    box-shadow: 0 12px 36px rgba(0, 0, 0, 0.35);
    display: flex;
    flex-direction: column;
    gap: 10px;
  }
  .modal-card h2 { margin: 0; font-size: 16.5px; }
  .modal-card p { margin: 0; font-size: 13.5px; color: var(--on-surface-variant); }
  .modal-card ul { margin: 2px 0; padding-left: 1.25em; font-size: 13px; color: var(--on-surface); }
  .modal-card li { margin: 4px 0; }
  .modal-warn {
    padding: 9px 11px;
    border-radius: 9px;
    background: var(--err-bg);
    color: var(--err-text);
    border: 1px solid var(--accent);
    font-size: 12.5px;
  }
  .modal-btns {
    display: flex;
    justify-content: flex-end;
    gap: 8px;
    margin-top: 4px;
  }

  /* Composer */
  form#f {
    display: flex;
    gap: 8px;
    align-items: flex-end;
    padding: 10px 12px calc(10px + env(safe-area-inset-bottom));
    border-top: 1px solid var(--outline);
    background: var(--surface);
  }
  button#agent-toggle {
    min-height: 44px;
    padding: 0 11px;
    border-radius: 12px;
    border: 1px solid var(--outline);
    background: var(--surface-variant);
    color: var(--on-surface-variant);
    font: inherit;
    font-size: 12.5px;
    font-weight: 600;
    cursor: pointer;
    flex-shrink: 0;
    white-space: nowrap;
  }
  button#agent-toggle:hover { border-color: var(--primary); color: var(--on-surface); }
  button#agent-toggle.on {
    background: var(--primary-container);
    color: var(--on-primary-container);
    border-color: var(--primary);
  }
  button#agent-toggle.on.autorun-on {
    background: var(--err-bg);
    color: var(--err-text);
    border-color: var(--accent);
  }
  textarea#q {
    flex: 1;
    min-height: 44px;
    max-height: 160px;
    padding: 10px 13px;
    border-radius: 12px;
    border: 1px solid var(--outline);
    background: var(--surface-variant);
    color: var(--on-surface);
    font: inherit;
    line-height: 1.4;
    resize: none;
    overflow-y: auto;
  }
  textarea#q::placeholder { color: var(--on-surface-variant); opacity: 1; }
  textarea#q:focus { outline: 2px solid var(--primary); outline-offset: -1px; }
  button#send {
    min-height: 44px;
    padding: 0 18px;
    border-radius: 12px;
    border: 0;
    background: var(--primary);
    color: var(--on-primary);
    font: inherit;
    font-weight: 650;
    cursor: pointer;
    flex-shrink: 0;
  }
  button#send.stopping { background: var(--accent); }
  button#send[disabled] { background: var(--surface-variant); color: var(--on-surface-variant); cursor: default; }

  @media (max-width: 767px) {
    aside#sidebar {
      position: fixed;
      top: 0;
      bottom: 0;
      left: 0;
      margin-left: 0;
      transform: translateX(-100%);
      box-shadow: 0 8px 32px rgba(0, 0, 0, 0.35);
    }
    aside#sidebar.collapsed { margin-left: 0; transform: translateX(-100%); }
    aside#sidebar.mobile-open { transform: translateX(0); }
    .sb-close { display: inline-block; }
    select#model-select { max-width: 150px; }
  }
</style>

<div id="scrim"></div>
<aside id="sidebar" aria-label="Conversations">
  <div class="sb-head">
    <button type="button" id="new-chat" class="new-btn">+ New chat</button>
    <button type="button" id="close-sb" class="sb-close" aria-label="Close sidebar">&#x2715;</button>
  </div>
  <div id="chat-list"></div>
  <div class="sb-foot">Local only &middot; saved on device</div>
</aside>

<main>
  <header>
    <div class="hdr-left">
      <button type="button" id="toggle-sb" class="tool-btn" aria-label="Toggle conversations">&#x2630;</button>
      <div class="hdr-titles">
        <h1 id="page-title">Omdroid Agent &middot; Local Chat</h1>
        <div class="sub" id="status">checking engine&hellip;</div>
      </div>
    </div>
    <div class="hdr-controls">
      <select id="model-select" aria-label="Model"></select>
      <button type="button" id="toggle-params" class="tool-btn">Parameters</button>
      <div class="export-wrap">
        <button type="button" id="export-btn" class="tool-btn">Export</button>
        <div id="export-menu" class="export-menu" role="menu">
          <button type="button" id="export-md">Download Markdown (.md)</button>
          <button type="button" id="export-json">Download JSON (.json)</button>
        </div>
      </div>
    </div>
  </header>

  <section id="settings-panel" aria-label="Conversation parameters">
    <div class="param-field">
      <label for="sys-prompt">System prompt</label>
      <textarea id="sys-prompt" rows="2" placeholder="Optional instructions sent before the conversation"></textarea>
    </div>
    <div class="param-grid">
      <div class="param-field">
        <label for="temp-num"><span>Temperature</span><span id="temp-label">0</span></label>
        <div class="range-row">
          <input type="range" id="temp-range" min="0" max="2" step="0.1" value="0">
          <input type="number" id="temp-num" min="0" max="2" step="0.1" value="0">
        </div>
      </div>
      <div class="param-field">
        <label for="max-tokens">Max tokens</label>
        <input type="number" id="max-tokens" min="1" max="4096" step="16" value="256">
      </div>
      <div class="param-field">
        <label for="seed-input">Seed (optional)</label>
        <input type="number" id="seed-input" step="1" placeholder="auto">
      </div>
    </div>
    <div class="param-foot">
      <span id="param-note" class="param-note">Saved per conversation.</span>
      <button type="button" id="reset-params" class="tool-btn">Reset to defaults</button>
    </div>
  </section>

  <div id="log"></div>

  <div id="autorun-banner" role="alert">
    <span><strong>Auto-run is ON for this chat</strong> &mdash; model shell commands will execute without asking.</span>
    <button type="button" id="disable-autorun" class="act-btn">Turn off auto-run</button>
  </div>

  <form id="f">
    <button type="button" id="agent-toggle" aria-pressed="false" title="Allow the model to propose shell commands with your approval">Agent: Off</button>
    <textarea id="q" rows="1" placeholder="Ask the local model something (Enter to send, Shift+Enter for newline)" autocomplete="off" autocapitalize="sentences"></textarea>
    <button type="submit" id="send">Send</button>
  </form>
</main>

<div id="agent-modal-backdrop" role="dialog" aria-modal="true" aria-labelledby="agent-modal-title">
  <div class="modal-card">
    <h2 id="agent-modal-title">Enable Agent mode (shell access)?</h2>
    <p>Agent mode lets the local model propose bash commands in your guest home directory.</p>
    <ul>
      <li>Runs unprivileged as <strong>omarchy</strong> &mdash; never root, never sudo, never <code>/etc/phoshdroid</code>.</li>
      <li>Every command pauses for your <strong>Approve</strong> or <strong>Deny</strong> decision by default.</li>
      <li>Capped at 6 steps per turn, 60 s per command, and 8 KB of output.</li>
    </ul>
    <div class="modal-warn">
      <strong>About auto-run:</strong> &ldquo;Auto-run this chat&rdquo; skips future prompts in that conversation only. Your home directory holds the 5.6 GB model weights and Omarchy config, so only enable auto-run when you accept that risk.
    </div>
    <div class="modal-btns">
      <button type="button" id="agent-modal-cancel" class="tool-btn">Cancel</button>
      <button type="button" id="agent-modal-confirm" class="btn-primary">Enable Agent mode</button>
    </div>
  </div>
</div>

<script>
const DEFAULTS = { system: '', temperature: 0, max_tokens: 256, seed: null };

const sidebar = document.getElementById('sidebar');
const scrim = document.getElementById('scrim');
const toggleSbBtn = document.getElementById('toggle-sb');
const closeSbBtn = document.getElementById('close-sb');
const newChatBtn = document.getElementById('new-chat');
const chatListEl = document.getElementById('chat-list');
const pageTitleEl = document.getElementById('page-title');
const statusEl = document.getElementById('status');
const modelSelect = document.getElementById('model-select');
const toggleParamsBtn = document.getElementById('toggle-params');
const settingsPanel = document.getElementById('settings-panel');
const sysPromptEl = document.getElementById('sys-prompt');
const tempRangeEl = document.getElementById('temp-range');
const tempNumEl = document.getElementById('temp-num');
const tempLabelEl = document.getElementById('temp-label');
const maxTokensEl = document.getElementById('max-tokens');
const seedInputEl = document.getElementById('seed-input');
const paramNoteEl = document.getElementById('param-note');
const resetParamsBtn = document.getElementById('reset-params');
const exportBtn = document.getElementById('export-btn');
const exportMenu = document.getElementById('export-menu');
const exportMdBtn = document.getElementById('export-md');
const exportJsonBtn = document.getElementById('export-json');
const logEl = document.getElementById('log');
const form = document.getElementById('f');
const inputEl = document.getElementById('q');
const sendBtn = document.getElementById('send');
const agentToggleBtn = document.getElementById('agent-toggle');
const autorunBanner = document.getElementById('autorun-banner');
const disableAutorunBtn = document.getElementById('disable-autorun');
const agentModalBackdrop = document.getElementById('agent-modal-backdrop');
const agentModalCancelBtn = document.getElementById('agent-modal-cancel');
const agentModalConfirmBtn = document.getElementById('agent-modal-confirm');

const state = {
  chats: [],
  currentChat: null,
  models: [],
  engineUp: false,
  engineModel: null,
  contextLength: null,
  draftSettings: { system: '', temperature: 0, max_tokens: 256, seed: null, model: '' },
  renamingId: null,
  confirmDeleteId: null,
  editingMsgIdx: null,
  activeCtrl: null,
  activeRunId: null,
  activeIsAgent: false,
  lastStopPromise: null,
  agentMode: false,
  agentIntroSeen: false,
  saveTimer: null
};

function isMobile() {
  return window.innerWidth < 768;
}

function openMobileSidebar() {
  sidebar.classList.add('mobile-open');
  scrim.classList.add('open');
}

function closeMobileSidebar() {
  sidebar.classList.remove('mobile-open');
  scrim.classList.remove('open');
}

toggleSbBtn.addEventListener('click', () => {
  if (isMobile()) {
    if (sidebar.classList.contains('mobile-open')) closeMobileSidebar();
    else openMobileSidebar();
  } else {
    sidebar.classList.toggle('collapsed');
  }
});
closeSbBtn.addEventListener('click', closeMobileSidebar);
scrim.addEventListener('click', closeMobileSidebar);

function copyText(text, btn) {
  const done = () => {
    if (!btn) return;
    const prev = btn.textContent;
    btn.textContent = 'Copied';
    setTimeout(() => { btn.textContent = prev; }, 1400);
  };
  if (navigator.clipboard && navigator.clipboard.writeText) {
    navigator.clipboard.writeText(text).then(done).catch(() => fallbackCopy(text, done));
  } else {
    fallbackCopy(text, done);
  }
}

function fallbackCopy(text, onDone) {
  const ta = document.createElement('textarea');
  ta.value = text;
  ta.setAttribute('readonly', '');
  ta.style.position = 'fixed';
  ta.style.opacity = '0';
  document.body.appendChild(ta);
  ta.select();
  try { document.execCommand('copy'); } catch (_) {}
  document.body.removeChild(ta);
  if (onDone) onDone();
}

function isSafeUrl(raw) {
  const trimmed = String(raw || '').trim();
  if (!trimmed) return false;
  return /^(?:https?:\/\/|mailto:)/i.test(trimmed);
}

// Pure DOM markdown renderer: builds elements with createElement and textContent only.
function appendInline(parent, text) {
  const str = String(text || '');
  let i = 0;
  const n = str.length;
  let plain = '';

  const flush = () => {
    if (plain) {
      parent.appendChild(document.createTextNode(plain));
      plain = '';
    }
  };

  while (i < n) {
    const ch = str[i];

    // Escaped punctuation
    if (ch === '\\' && i + 1 < n && /[\\`*_{}\[\]()#+\-.!~]/.test(str[i + 1])) {
      plain += str[i + 1];
      i += 2;
      continue;
    }

    // Inline code
    if (ch === '`') {
      let ticks = 1;
      while (i + ticks < n && str[i + ticks] === '`') ticks++;
      const closeIdx = str.indexOf('`'.repeat(ticks), i + ticks);
      if (closeIdx !== -1) {
        flush();
        const code = document.createElement('code');
        code.textContent = str.slice(i + ticks, closeIdx);
        parent.appendChild(code);
        i = closeIdx + ticks;
        continue;
      }
    }

    // Link [label](url)
    if (ch === '[') {
      const closeBracket = str.indexOf(']', i + 1);
      if (closeBracket !== -1 && str[closeBracket + 1] === '(') {
        const closeParen = str.indexOf(')', closeBracket + 2);
        if (closeParen !== -1) {
          const label = str.slice(i + 1, closeBracket);
          const href = str.slice(closeBracket + 2, closeParen).trim();
          if (isSafeUrl(href)) {
            flush();
            const a = document.createElement('a');
            a.href = href;
            a.target = '_blank';
            a.rel = 'noopener noreferrer';
            appendInline(a, label);
            parent.appendChild(a);
            i = closeParen + 1;
            continue;
          }
        }
      }
    }

    // Bold + italic ***...*** or ___...___
    if ((str.startsWith('***', i) || str.startsWith('___', i))) {
      const marker = str.slice(i, i + 3);
      const end = str.indexOf(marker, i + 3);
      if (end > i + 3) {
        flush();
        const strong = document.createElement('strong');
        const em = document.createElement('em');
        appendInline(em, str.slice(i + 3, end));
        strong.appendChild(em);
        parent.appendChild(strong);
        i = end + 3;
        continue;
      }
    }

    // Bold **...** or __...__
    if (str.startsWith('**', i) || str.startsWith('__', i)) {
      const marker = str.slice(i, i + 2);
      const end = str.indexOf(marker, i + 2);
      if (end > i + 2) {
        flush();
        const strong = document.createElement('strong');
        appendInline(strong, str.slice(i + 2, end));
        parent.appendChild(strong);
        i = end + 2;
        continue;
      }
    }

    // Strikethrough ~~...~~
    if (str.startsWith('~~', i)) {
      const end = str.indexOf('~~', i + 2);
      if (end > i + 2) {
        flush();
        const del = document.createElement('del');
        appendInline(del, str.slice(i + 2, end));
        parent.appendChild(del);
        i = end + 2;
        continue;
      }
    }

    // Italic *...* or _..._ (avoid splitting snake_case identifiers)
    if (ch === '*' || ch === '_') {
      const prevChar = i > 0 ? str[i - 1] : '';
      const nextChar = i + 1 < n ? str[i + 1] : '';
      const okStart = nextChar && !/\s/.test(nextChar) && (ch === '*' || !/[A-Za-z0-9]/.test(prevChar));
      if (okStart) {
        let end = i + 1;
        while (end < n) {
          const found = str.indexOf(ch, end);
          if (found === -1) { end = -1; break; }
          const beforeEnd = str[found - 1];
          const afterEnd = found + 1 < n ? str[found + 1] : '';
          if (!/\s/.test(beforeEnd) && (ch === '*' || !/[A-Za-z0-9]/.test(afterEnd))) {
            end = found;
            break;
          }
          end = found + 1;
        }
        if (end > i + 1) {
          flush();
          const em = document.createElement('em');
          appendInline(em, str.slice(i + 1, end));
          parent.appendChild(em);
          i = end + 1;
          continue;
        }
      }
    }

    plain += ch;
    i += 1;
  }
  flush();
}

function makeCodeBlock(lang, codeText) {
  const wrap = document.createElement('div');
  wrap.className = 'code-block';
  const head = document.createElement('div');
  head.className = 'code-head';
  const label = document.createElement('span');
  label.className = 'code-lang';
  label.textContent = lang || 'code';
  const btn = document.createElement('button');
  btn.type = 'button';
  btn.className = 'code-copy';
  btn.textContent = 'Copy';
  btn.addEventListener('click', () => copyText(codeText, btn));
  head.appendChild(label);
  head.appendChild(btn);

  const pre = document.createElement('pre');
  const code = document.createElement('code');
  code.textContent = codeText;
  pre.appendChild(code);

  wrap.appendChild(head);
  wrap.appendChild(pre);
  return wrap;
}

function isBlockStart(line) {
  return (
    /^\s*(`{3,}|~{3,})/.test(line) ||
    /^\s*#{1,6}\s+/.test(line) ||
    /^\s*(?:[-*_]\s*){3,}$/.test(line) ||
    /^\s*>\s?/.test(line) ||
    /^\s*[-*+]\s+/.test(line) ||
    /^\s*\d+[.)]\s+/.test(line)
  );
}

function renderMarkdown(source) {
  const frag = document.createDocumentFragment();
  const lines = String(source || '').replace(/\r\n?/g, '\n').split('\n');
  let i = 0;

  while (i < lines.length) {
    const line = lines[i];

    // Blank line
    if (!line.trim()) {
      i++;
      continue;
    }

    // Fenced code block
    const fence = line.match(/^\s*(`{3,}|~{3,})\s*([^\s`~]*)/);
    if (fence) {
      const markerChar = fence[1][0];
      const markerLen = fence[1].length;
      const lang = fence[2] || '';
      i++;
      const buf = [];
      const closeRe = new RegExp('^\\s*' + markerChar + '{' + markerLen + ',}\\s*$');
      while (i < lines.length && !closeRe.test(lines[i])) {
        buf.push(lines[i]);
        i++;
      }
      if (i < lines.length && closeRe.test(lines[i])) i++;
      frag.appendChild(makeCodeBlock(lang, buf.join('\n')));
      continue;
    }

    // Horizontal rule
    if (/^\s*(?:[-*_]\s*){3,}$/.test(line)) {
      frag.appendChild(document.createElement('hr'));
      i++;
      continue;
    }

    // Heading
    const heading = line.match(/^\s*(#{1,6})\s+(.*?)\s*#*\s*$/);
    if (heading) {
      const h = document.createElement('h' + heading[1].length);
      appendInline(h, heading[2]);
      frag.appendChild(h);
      i++;
      continue;
    }

    // Blockquote
    if (/^\s*>\s?/.test(line)) {
      const qLines = [];
      while (i < lines.length && /^\s*>\s?/.test(lines[i])) {
        qLines.push(lines[i].replace(/^\s*>\s?/, ''));
        i++;
      }
      const bq = document.createElement('blockquote');
      bq.appendChild(renderMarkdown(qLines.join('\n')));
      frag.appendChild(bq);
      continue;
    }

    // Unordered list
    if (/^\s*[-*+]\s+/.test(line)) {
      const ul = document.createElement('ul');
      while (i < lines.length && /^\s*[-*+]\s+/.test(lines[i])) {
        const li = document.createElement('li');
        appendInline(li, lines[i].replace(/^\s*[-*+]\s+/, ''));
        ul.appendChild(li);
        i++;
      }
      frag.appendChild(ul);
      continue;
    }

    // Ordered list
    if (/^\s*\d+[.)]\s+/.test(line)) {
      const ol = document.createElement('ol');
      while (i < lines.length && /^\s*\d+[.)]\s+/.test(lines[i])) {
        const li = document.createElement('li');
        appendInline(li, lines[i].replace(/^\s*\d+[.)]\s+/, ''));
        ol.appendChild(li);
        i++;
      }
      frag.appendChild(ol);
      continue;
    }

    // Paragraph
    const pLines = [];
    while (i < lines.length && lines[i].trim() && !isBlockStart(lines[i])) {
      pLines.push(lines[i]);
      i++;
    }
    const p = document.createElement('p');
    pLines.forEach((pl, idx) => {
      if (idx > 0) p.appendChild(document.createElement('br'));
      appendInline(p, pl);
    });
    frag.appendChild(p);
  }
  return frag;
}

function formatShortTime(iso) {
  if (!iso) return '';
  const d = new Date(iso);
  if (isNaN(d.getTime())) return '';
  const now = new Date();
  if (d.toDateString() === now.toDateString()) {
    return d.toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' });
  }
  return d.toLocaleDateString([], { month: 'short', day: 'numeric' });
}

function formatStatsText(stats, truncated) {
  if (!stats) return truncated ? 'stopped' : '';
  const parts = [];
  if (typeof stats.tokens === 'number') parts.push(stats.tokens + ' tok');
  if (stats.ttft_s !== null && stats.ttft_s !== undefined) parts.push('first token ' + Number(stats.ttft_s).toFixed(1) + ' s');
  if (typeof stats.tok_per_sec === 'number' && stats.tokens > 0) parts.push(Number(stats.tok_per_sec).toFixed(1) + ' tok/s');
  if (typeof stats.total_s === 'number') parts.push(Number(stats.total_s).toFixed(1) + ' s total');
  return parts.join(' \u00b7 ');
}

function updateParamButtonBadge() {
  const src = state.currentChat || state.draftSettings;
  const customized = Boolean(
    (src.system || '').trim() ||
    Number(src.temperature || 0) !== DEFAULTS.temperature ||
    Number(src.max_tokens || DEFAULTS.max_tokens) !== DEFAULTS.max_tokens ||
    (src.seed !== null && src.seed !== undefined && src.seed !== '')
  );
  toggleParamsBtn.textContent = customized ? 'Parameters \u2022' : 'Parameters';
}

function syncSettingsControls() {
  const src = state.currentChat || state.draftSettings;
  sysPromptEl.value = src.system || '';
  const temp = src.temperature !== undefined && src.temperature !== null ? Number(src.temperature) : DEFAULTS.temperature;
  tempRangeEl.value = String(temp);
  tempNumEl.value = String(temp);
  tempLabelEl.textContent = String(temp);
  maxTokensEl.value = String(src.max_tokens || DEFAULTS.max_tokens);
  seedInputEl.value = (src.seed !== null && src.seed !== undefined) ? String(src.seed) : '';
  syncModelSelectValue();
  updateParamButtonBadge();
  updateParamNote();
}

function updateParamNote() {
  const bits = ['Saved per conversation'];
  if (state.contextLength) {
    bits.push('engine context window: ' + state.contextLength + ' tokens (fixed at launch)');
  }
  paramNoteEl.textContent = bits.join(' \u00b7 ') + '.';
}

function readSettingsFromControls() {
  let temp = parseFloat(tempNumEl.value);
  if (isNaN(temp)) temp = DEFAULTS.temperature;
  temp = Math.max(0, Math.min(2, temp));
  let maxTok = parseInt(maxTokensEl.value, 10);
  if (isNaN(maxTok)) maxTok = DEFAULTS.max_tokens;
  maxTok = Math.max(1, Math.min(4096, maxTok));
  const rawSeed = seedInputEl.value.trim();
  const seed = rawSeed === '' ? null : parseInt(rawSeed, 10);
  return {
    system: sysPromptEl.value,
    temperature: temp,
    max_tokens: maxTok,
    seed: (seed !== null && !isNaN(seed)) ? seed : null,
    model: modelSelect.value || ''
  };
}

function scheduleSaveSettings() {
  const vals = readSettingsFromControls();
  if (state.currentChat) {
    Object.assign(state.currentChat, vals);
  } else {
    Object.assign(state.draftSettings, vals);
  }
  updateParamButtonBadge();
  if (!state.currentChat) return;
  if (state.saveTimer) clearTimeout(state.saveTimer);
  const cid = state.currentChat.id;
  state.saveTimer = setTimeout(() => {
    fetch('/api/chats/' + encodeURIComponent(cid), {
      method: 'PATCH',
      headers: { 'content-type': 'application/json' },
      body: JSON.stringify(vals)
    }).then(r => r.ok ? r.json() : null).then(updated => {
      if (updated && state.currentChat && state.currentChat.id === updated.id) {
        state.currentChat.updated = updated.updated;
      }
    }).catch(() => {});
  }, 250);
}

tempRangeEl.addEventListener('input', () => {
  tempNumEl.value = tempRangeEl.value;
  tempLabelEl.textContent = tempRangeEl.value;
  scheduleSaveSettings();
});
tempNumEl.addEventListener('input', () => {
  const v = parseFloat(tempNumEl.value);
  if (!isNaN(v)) {
    const clamped = Math.max(0, Math.min(2, v));
    tempRangeEl.value = String(clamped);
    tempLabelEl.textContent = String(clamped);
  }
  scheduleSaveSettings();
});
sysPromptEl.addEventListener('input', scheduleSaveSettings);
maxTokensEl.addEventListener('change', scheduleSaveSettings);
seedInputEl.addEventListener('change', scheduleSaveSettings);
modelSelect.addEventListener('change', () => {
  scheduleSaveSettings();
  updateStatusLine();
});

resetParamsBtn.addEventListener('click', () => {
  sysPromptEl.value = DEFAULTS.system;
  tempRangeEl.value = String(DEFAULTS.temperature);
  tempNumEl.value = String(DEFAULTS.temperature);
  tempLabelEl.textContent = String(DEFAULTS.temperature);
  maxTokensEl.value = String(DEFAULTS.max_tokens);
  seedInputEl.value = '';
  scheduleSaveSettings();
});

toggleParamsBtn.addEventListener('click', () => {
  const open = settingsPanel.classList.toggle('open');
  toggleParamsBtn.classList.toggle('active', open);
});

exportBtn.addEventListener('click', (e) => {
  e.stopPropagation();
  exportMenu.classList.toggle('open');
});
document.addEventListener('click', () => exportMenu.classList.remove('open'));
exportMenu.addEventListener('click', (e) => e.stopPropagation());

function slugifyTitle(title) {
  const s = String(title || 'chat').toLowerCase().replace(/[^a-z0-9]+/g, '-').replace(/^-+|-+$/g, '');
  return (s || 'chat').slice(0, 48);
}

function downloadBlob(filename, content, mime) {
  const blob = new Blob([content], { type: mime });
  const url = URL.createObjectURL(blob);
  const a = document.createElement('a');
  a.href = url;
  a.download = filename;
  document.body.appendChild(a);
  a.click();
  document.body.removeChild(a);
  setTimeout(() => URL.revokeObjectURL(url), 1000);
}

function buildMarkdownExport(chat) {
  const lines = [];
  lines.push('# ' + (chat.title || 'New chat'));
  lines.push('');
  if (chat.model) lines.push('- **Model:** ' + chat.model);
  if (chat.updated) lines.push('- **Updated:** ' + chat.updated);
  lines.push('- **Temperature:** ' + chat.temperature);
  lines.push('- **Max tokens:** ' + chat.max_tokens);
  if (chat.seed !== null && chat.seed !== undefined) lines.push('- **Seed:** ' + chat.seed);
  if (chat.system && chat.system.trim()) {
    lines.push('');
    lines.push('## System');
    lines.push('');
    lines.push(chat.system.trim());
  }
  (chat.messages || []).forEach((m) => {
    const mtype = m.type || m.role || 'assistant';
    lines.push('');
    if (mtype === 'tool') {
      lines.push('## Tool (' + (m.status || 'ok') + ')');
      lines.push('');
      lines.push('```sh');
      lines.push(m.command || '');
      lines.push('```');
      if (m.output) {
        lines.push('');
        lines.push('```');
        lines.push(m.output);
        lines.push('```');
      }
      return;
    }
    lines.push('## ' + (mtype === 'user' ? 'User' : 'Assistant'));
    lines.push('');
    lines.push(m.content || '');
    const metaBits = [];
    if (m.truncated) metaBits.push('truncated');
    const st = formatStatsText(m.stats, false);
    if (st) metaBits.push(st);
    if (metaBits.length) {
      lines.push('');
      lines.push('*' + metaBits.join(' \u00b7 ') + '*');
    }
  });
  lines.push('');
  return lines.join('\n');
}

exportMdBtn.addEventListener('click', () => {
  exportMenu.classList.remove('open');
  const chat = state.currentChat || Object.assign({ id: 'draft', title: 'New chat', messages: [] }, readSettingsFromControls());
  downloadBlob(slugifyTitle(chat.title) + '.md', buildMarkdownExport(chat), 'text/markdown;charset=utf-8');
});

exportJsonBtn.addEventListener('click', () => {
  exportMenu.classList.remove('open');
  const chat = state.currentChat || Object.assign({ id: 'draft', title: 'New chat', messages: [] }, readSettingsFromControls());
  downloadBlob(slugifyTitle(chat.title) + '.json', JSON.stringify(chat, null, 2) + '\n', 'application/json;charset=utf-8');
});

function renderModelsPicker() {
  modelSelect.textContent = '';
  if (!state.models.length) {
    const opt = document.createElement('option');
    opt.value = '';
    opt.textContent = state.engineModel ? ('Engine: ' + state.engineModel) : 'No models in catalogue';
    modelSelect.appendChild(opt);
    return;
  }
  state.models.forEach((m) => {
    const opt = document.createElement('option');
    opt.value = m.id;
    const tag = m.installed ? 'installed' : 'not installed';
    const size = m.weights_gib ? (' \u00b7 ' + m.weights_gib + ' GiB') : '';
    opt.textContent = m.name + size + ' (' + tag + ')';
    modelSelect.appendChild(opt);
  });
  syncModelSelectValue();
}

function syncModelSelectValue() {
  if (!state.models.length) return;
  const preferred = (state.currentChat && state.currentChat.model) || state.draftSettings.model;
  if (preferred && state.models.some(m => m.id === preferred)) {
    modelSelect.value = preferred;
    return;
  }
  const firstInstalled = state.models.find(m => m.installed);
  if (firstInstalled) {
    modelSelect.value = firstInstalled.id;
  } else if (state.models[0]) {
    modelSelect.value = state.models[0].id;
  }
}

function updateStatusLine() {
  if (state.engineUp) {
    const base = state.engineModel ? ('serving ' + state.engineModel) : 'engine up';
    statusEl.textContent = state.contextLength ? (base + ' \u00b7 ctx ' + state.contextLength) : base;
  } else {
    statusEl.textContent = 'engine offline \u00b7 history and settings available';
  }
}

function renderSidebar() {
  chatListEl.textContent = '';
  if (!state.chats.length) {
    const empty = document.createElement('div');
    empty.className = 'chat-empty-list';
    empty.textContent = 'No conversations yet.';
    chatListEl.appendChild(empty);
    return;
  }
  const activeId = state.currentChat ? state.currentChat.id : null;
  state.chats.forEach((item) => {
    const row = document.createElement('div');
    row.className = 'chat-item' + (item.id === activeId ? ' active' : '');

    if (state.renamingId === item.id) {
      const editRow = document.createElement('div');
      editRow.className = 'inline-edit-row';
      const inp = document.createElement('input');
      inp.type = 'text';
      inp.value = item.title || '';
      inp.maxLength = 120;
      const saveB = document.createElement('button');
      saveB.type = 'button';
      saveB.className = 'icon-btn';
      saveB.textContent = 'Save';
      const cancelB = document.createElement('button');
      cancelB.type = 'button';
      cancelB.className = 'icon-btn';
      cancelB.textContent = 'Cancel';

      const commit = () => renameChat(item.id, inp.value);
      saveB.addEventListener('click', (e) => { e.stopPropagation(); commit(); });
      cancelB.addEventListener('click', (e) => { e.stopPropagation(); state.renamingId = null; renderSidebar(); });
      inp.addEventListener('click', (e) => e.stopPropagation());
      inp.addEventListener('keydown', (e) => {
        if (e.key === 'Enter') { e.preventDefault(); commit(); }
        if (e.key === 'Escape') { state.renamingId = null; renderSidebar(); }
      });

      editRow.appendChild(inp);
      editRow.appendChild(saveB);
      editRow.appendChild(cancelB);
      row.appendChild(editRow);
      chatListEl.appendChild(row);
      setTimeout(() => { inp.focus(); inp.select(); }, 0);
      return;
    }

    const top = document.createElement('div');
    top.className = 'chat-row';
    const titleSpan = document.createElement('span');
    titleSpan.className = 'chat-title';
    titleSpan.textContent = item.title || 'New chat';
    top.appendChild(titleSpan);
    if (item.auto_run) {
      const autoPill = document.createElement('span');
      autoPill.className = 'chat-auto-pill';
      autoPill.textContent = 'auto';
      autoPill.title = 'Auto-run enabled for this chat';
      top.appendChild(autoPill);
    }

    const tools = document.createElement('div');
    tools.className = 'chat-tools';
    const renBtn = document.createElement('button');
    renBtn.type = 'button';
    renBtn.className = 'icon-btn';
    renBtn.textContent = 'Rename';
    renBtn.addEventListener('click', (e) => {
      e.stopPropagation();
      state.confirmDeleteId = null;
      state.renamingId = item.id;
      renderSidebar();
    });
    const delBtn = document.createElement('button');
    delBtn.type = 'button';
    delBtn.className = 'icon-btn danger';
    delBtn.textContent = 'Del';
    delBtn.addEventListener('click', (e) => {
      e.stopPropagation();
      state.renamingId = null;
      state.confirmDeleteId = (state.confirmDeleteId === item.id) ? null : item.id;
      renderSidebar();
    });
    tools.appendChild(renBtn);
    tools.appendChild(delBtn);
    top.appendChild(tools);
    row.appendChild(top);

    const timeEl = document.createElement('div');
    timeEl.className = 'chat-time';
    timeEl.textContent = formatShortTime(item.updated);
    row.appendChild(timeEl);

    if (state.confirmDeleteId === item.id) {
      const conf = document.createElement('div');
      conf.className = 'confirm-row';
      const msg = document.createElement('span');
      msg.textContent = 'Delete chat?';
      const yesB = document.createElement('button');
      yesB.type = 'button';
      yesB.className = 'icon-btn danger';
      yesB.textContent = 'Delete';
      const noB = document.createElement('button');
      noB.type = 'button';
      noB.className = 'icon-btn';
      noB.textContent = 'Keep';
      yesB.addEventListener('click', (e) => { e.stopPropagation(); deleteChat(item.id); });
      noB.addEventListener('click', (e) => { e.stopPropagation(); state.confirmDeleteId = null; renderSidebar(); });
      conf.appendChild(msg);
      conf.appendChild(yesB);
      conf.appendChild(noB);
      row.appendChild(conf);
    }

    row.addEventListener('click', () => {
      if (state.currentChat && state.currentChat.id === item.id) {
        closeMobileSidebar();
        return;
      }
      selectChat(item.id);
      closeMobileSidebar();
    });

    chatListEl.appendChild(row);
  });
}

function updateAgentControls() {
  const autoOn = Boolean(state.currentChat && state.currentChat.auto_run);
  agentToggleBtn.classList.toggle('on', state.agentMode);
  agentToggleBtn.classList.toggle('autorun-on', state.agentMode && autoOn);
  agentToggleBtn.setAttribute('aria-pressed', state.agentMode ? 'true' : 'false');
  if (state.agentMode) {
    agentToggleBtn.textContent = autoOn ? 'Agent: Auto' : 'Agent: On';
  } else {
    agentToggleBtn.textContent = 'Agent: Off';
  }
  autorunBanner.classList.toggle('visible', autoOn);
}

function openAgentIntroModal() {
  agentModalBackdrop.classList.add('open');
  agentModalConfirmBtn.focus();
}

function closeAgentIntroModal() {
  agentModalBackdrop.classList.remove('open');
}

async function confirmAgentIntro() {
  state.agentIntroSeen = true;
  state.agentMode = true;
  closeAgentIntroModal();
  updateAgentControls();
  try {
    await fetch('/api/prefs', {
      method: 'POST',
      headers: { 'content-type': 'application/json' },
      body: JSON.stringify({ agent_intro_seen: true })
    });
  } catch (_) {}
}

agentToggleBtn.addEventListener('click', () => {
  if (state.agentMode) {
    state.agentMode = false;
    updateAgentControls();
    return;
  }
  if (!state.agentIntroSeen) {
    openAgentIntroModal();
    return;
  }
  state.agentMode = true;
  updateAgentControls();
});

agentModalCancelBtn.addEventListener('click', closeAgentIntroModal);
agentModalConfirmBtn.addEventListener('click', confirmAgentIntro);
agentModalBackdrop.addEventListener('click', (e) => {
  if (e.target === agentModalBackdrop) closeAgentIntroModal();
});
document.addEventListener('keydown', (e) => {
  if (e.key === 'Escape' && agentModalBackdrop.classList.contains('open')) {
    closeAgentIntroModal();
  }
});

disableAutorunBtn.addEventListener('click', async () => {
  if (!state.currentChat) return;
  const cid = state.currentChat.id;
  try {
    const r = await fetch('/api/chats/' + encodeURIComponent(cid), {
      method: 'PATCH',
      headers: { 'content-type': 'application/json' },
      body: JSON.stringify({ auto_run: false })
    });
    if (r.ok) {
      const updated = await r.json();
      if (state.currentChat && state.currentChat.id === updated.id) {
        state.currentChat.auto_run = Boolean(updated.auto_run);
        state.currentChat.updated = updated.updated;
      }
      updateAgentControls();
      loadChats(false);
    }
  } catch (_) {}
});

function formatOutputSummary(output) {
  const txt = String(output || '');
  const lines = txt ? txt.split('\n').length : 0;
  const bytes = new TextEncoder().encode(txt).length;
  return 'Output (' + lines + (lines === 1 ? ' line' : ' lines') + ', ' + bytes + ' B)';
}

async function submitCommandDecision(cmdId, decision, cardCtrl) {
  cardCtrl.setBusy(true, 'Sending ' + decision + '\u2026');
  try {
    const r = await fetch('/api/agent/decision', {
      method: 'POST',
      headers: { 'content-type': 'application/json' },
      body: JSON.stringify({ id: cmdId, decision: decision })
    });
    if (!r.ok) {
      let msg = 'HTTP ' + r.status;
      try {
        const j = await r.json();
        if (j && j.error) msg = j.error;
      } catch (_) {}
      cardCtrl.setError('Decision failed: ' + msg);
      cardCtrl.setBusy(false);
    }
  } catch (err) {
    cardCtrl.setError('Decision failed: ' + (err && err.message ? err.message : err));
    cardCtrl.setBusy(false);
  }
}

function createToolCard(initial) {
  const data = Object.assign({
    id: null,
    command: '',
    output: '',
    status: 'ok',
    exit_code: null,
    approval: null,
    cwd: '',
    protocol_violation: null
  }, initial || {});

  const wrap = document.createElement('div');
  wrap.className = 'msg-wrap tool';
  const card = document.createElement('div');
  card.className = 'msg tool';
  wrap.appendChild(card);

  const head = document.createElement('div');
  head.className = 'tool-head';
  const badge = document.createElement('span');
  const autoBadge = document.createElement('span');
  autoBadge.className = 'tool-badge-auto';
  autoBadge.textContent = 'auto';
  const metaSpan = document.createElement('span');
  metaSpan.className = 'tool-meta';
  const copyCmd = document.createElement('button');
  copyCmd.type = 'button';
  copyCmd.className = 'code-copy';
  copyCmd.textContent = 'Copy';
  copyCmd.addEventListener('click', () => {
    const full = (data.command || '') + (data.output ? ('\n' + data.output) : '');
    copyText(full, copyCmd);
  });
  head.appendChild(badge);
  head.appendChild(autoBadge);
  head.appendChild(metaSpan);
  head.appendChild(copyCmd);
  card.appendChild(head);

  const cmdPre = document.createElement('pre');
  cmdPre.className = 'tool-cmd-pre';
  card.appendChild(cmdPre);

  const noteEl = document.createElement('div');
  noteEl.className = 'tool-note';
  card.appendChild(noteEl);

  const actionsEl = document.createElement('div');
  actionsEl.className = 'tool-actions';
  const approveBtn = document.createElement('button');
  approveBtn.type = 'button';
  approveBtn.className = 'btn-approve';
  approveBtn.textContent = 'Approve';
  const denyBtn = document.createElement('button');
  denyBtn.type = 'button';
  denyBtn.className = 'btn-deny';
  denyBtn.textContent = 'Deny';
  const autoBtn = document.createElement('button');
  autoBtn.type = 'button';
  autoBtn.className = 'btn-auto';
  autoBtn.textContent = 'Auto-run this chat';
  const actionHint = document.createElement('span');
  actionHint.className = 'tool-meta';
  actionsEl.appendChild(approveBtn);
  actionsEl.appendChild(denyBtn);
  actionsEl.appendChild(autoBtn);
  actionsEl.appendChild(actionHint);
  card.appendChild(actionsEl);

  const detailsEl = document.createElement('details');
  detailsEl.className = 'tool-details';
  const summaryEl = document.createElement('summary');
  const outPre = document.createElement('pre');
  outPre.className = 'tool-out';
  detailsEl.appendChild(summaryEl);
  detailsEl.appendChild(outPre);
  card.appendChild(detailsEl);

  let errorNote = '';

  const ctrl = {
    wrap: wrap,
    setBusy(busy, label) {
      approveBtn.disabled = busy;
      denyBtn.disabled = busy;
      autoBtn.disabled = busy;
      actionHint.textContent = busy ? (label || 'Working\u2026') : '';
    },
    setError(msg) {
      errorNote = msg || '';
      paint();
    },
    update(patch) {
      Object.assign(data, patch || {});
      errorNote = '';
      paint();
    }
  };

  approveBtn.addEventListener('click', () => {
    if (data.id) submitCommandDecision(data.id, 'approve', ctrl);
  });
  denyBtn.addEventListener('click', () => {
    if (data.id) submitCommandDecision(data.id, 'deny', ctrl);
  });
  autoBtn.addEventListener('click', () => {
    if (data.id) submitCommandDecision(data.id, 'auto', ctrl);
  });

  function paint() {
    const allowed = ['pending', 'approved', 'denied', 'ok', 'error', 'stopped'];
    const st = allowed.includes(String(data.status || '')) ? String(data.status) : 'error';
    badge.className = 'tool-status st-' + st;
    badge.textContent = st;
    autoBadge.style.display = (data.approval === 'auto') ? '' : 'none';

    const bits = [];
    if (st === 'approved') bits.push('running\u2026');
    if (st === 'pending') bits.push('awaiting approval');
    if (typeof data.exit_code === 'number') bits.push('exit ' + data.exit_code);
    if (data.cwd) bits.push(data.cwd);
    metaSpan.textContent = bits.join(' \u00b7 ');

    cmdPre.textContent = '$ ' + (data.command || '');

    const notes = [];
    if (data.protocol_violation === 'multiple_sh_blocks') {
      notes.push('Protocol notice: model sent multiple sh blocks; only the first was considered.');
    }
    if (errorNote) notes.push(errorNote);
    if (notes.length) {
      noteEl.style.display = '';
      noteEl.textContent = notes.join(' ');
    } else {
      noteEl.style.display = 'none';
    }

    const showActions = st === 'pending' && Boolean(data.id);
    actionsEl.style.display = showActions ? 'flex' : 'none';
    if (showActions) {
      approveBtn.disabled = false;
      denyBtn.disabled = false;
      autoBtn.disabled = false;
      actionHint.textContent = '';
    }

    if (data.output) {
      detailsEl.style.display = '';
      summaryEl.textContent = formatOutputSummary(data.output);
      outPre.textContent = data.output;
      const lineCount = String(data.output).split('\n').length;
      detailsEl.open = lineCount <= 12;
    } else {
      detailsEl.style.display = 'none';
    }
  }

  paint();
  return ctrl;
}

function renderMessages() {
  logEl.textContent = '';
  const chat = state.currentChat;
  pageTitleEl.textContent = (chat && chat.title && chat.title !== 'New chat') ? chat.title : 'Omdroid Agent \u00b7 Local Chat';
  updateAgentControls();
  const msgs = chat ? (chat.messages || []) : [];

  if (!msgs.length) {
    const card = document.createElement('div');
    card.className = 'empty-state';
    const h2 = document.createElement('h2');
    h2.textContent = 'Omdroid Agent Local Chat';
    const p1 = document.createElement('p');
    p1.textContent = 'Conversations and settings are stored locally on this device.';
    const p2 = document.createElement('p');
    p2.textContent = 'Press Enter to send, Shift+Enter for a newline.';
    card.appendChild(h2);
    card.appendChild(p1);
    card.appendChild(p2);
    logEl.appendChild(card);
    return;
  }

  msgs.forEach((m, idx) => {
    const mtype = m.type || m.role || 'assistant';
    if (mtype === 'tool') {
      const toolCtrl = createToolCard(m);
      logEl.appendChild(toolCtrl.wrap);
      return;
    }

    const isUser = mtype === 'user';
    const wrap = document.createElement('div');
    wrap.className = 'msg-wrap ' + (isUser ? 'me' : 'it');

    if (isUser && state.editingMsgIdx === idx) {
      const box = document.createElement('div');
      box.className = 'edit-box';
      const ta = document.createElement('textarea');
      ta.value = m.content || '';
      const btns = document.createElement('div');
      btns.className = 'edit-btns';
      const cancelB = document.createElement('button');
      cancelB.type = 'button';
      cancelB.className = 'tool-btn';
      cancelB.textContent = 'Cancel';
      const saveB = document.createElement('button');
      saveB.type = 'button';
      saveB.className = 'btn-primary';
      saveB.textContent = 'Save & resend';
      cancelB.addEventListener('click', () => {
        state.editingMsgIdx = null;
        renderMessages();
      });
      saveB.addEventListener('click', () => {
        const nextText = ta.value.trim();
        if (!nextText) return;
        state.editingMsgIdx = null;
        streamTurn({ prompt: nextText, editIndex: idx });
      });
      btns.appendChild(cancelB);
      btns.appendChild(saveB);
      box.appendChild(ta);
      box.appendChild(btns);
      wrap.appendChild(box);
      logEl.appendChild(wrap);
      setTimeout(() => { ta.focus(); }, 0);
      return;
    }

    const bubble = document.createElement('div');
    bubble.className = 'msg ' + (isUser ? 'me' : 'it');
    if (isUser) {
      bubble.textContent = m.content || '';
    } else {
      const body = document.createElement('div');
      body.className = 'md-body';
      if (m.content) {
        body.appendChild(renderMarkdown(m.content));
      } else {
        body.textContent = '(empty answer)';
      }
      bubble.appendChild(body);
      const statsStr = formatStatsText(m.stats, m.truncated);
      if (statsStr || m.truncated) {
        const metaEl = document.createElement('div');
        metaEl.className = 'meta';
        if (statsStr) {
          const sp = document.createElement('span');
          sp.textContent = statsStr;
          metaEl.appendChild(sp);
        }
        if (m.truncated) {
          const badge = document.createElement('span');
          badge.className = 'badge-trunc';
          badge.textContent = 'truncated';
          metaEl.appendChild(badge);
        }
        bubble.appendChild(metaEl);
      }
    }
    wrap.appendChild(bubble);

    const actions = document.createElement('div');
    actions.className = 'msg-actions';
    const copyB = document.createElement('button');
    copyB.type = 'button';
    copyB.className = 'act-btn';
    copyB.textContent = 'Copy';
    copyB.addEventListener('click', () => copyText(m.content || '', copyB));
    actions.appendChild(copyB);

    if (isUser) {
      const editB = document.createElement('button');
      editB.type = 'button';
      editB.className = 'act-btn';
      editB.textContent = 'Edit';
      editB.disabled = Boolean(state.activeCtrl);
      editB.addEventListener('click', () => {
        if (state.activeCtrl) return;
        state.editingMsgIdx = idx;
        renderMessages();
      });
      actions.appendChild(editB);

      if (idx === msgs.length - 1) {
        const retryB = document.createElement('button');
        retryB.type = 'button';
        retryB.className = 'act-btn';
        retryB.textContent = 'Generate';
        retryB.disabled = Boolean(state.activeCtrl);
        retryB.addEventListener('click', () => {
          if (state.activeCtrl) return;
          streamTurn({ regenerate: true });
        });
        actions.appendChild(retryB);
      }
    } else if (idx === msgs.length - 1) {
      const regenB = document.createElement('button');
      regenB.type = 'button';
      regenB.className = 'act-btn';
      regenB.textContent = 'Regenerate';
      regenB.disabled = Boolean(state.activeCtrl);
      regenB.addEventListener('click', () => {
        if (state.activeCtrl) return;
        streamTurn({ regenerate: true });
      });
      actions.appendChild(regenB);
    }

    wrap.appendChild(actions);
    logEl.appendChild(wrap);
  });

  logEl.scrollTop = logEl.scrollHeight;
}

async function loadChats(autoSelect) {
  try {
    const r = await fetch('/api/chats');
    if (!r.ok) return;
    const data = await r.json();
    state.chats = data.chats || [];
    if (autoSelect) {
      if (state.chats.length > 0) {
        await selectChat(state.chats[0].id);
        return;
      }
      state.currentChat = null;
      syncSettingsControls();
      renderMessages();
    }
    renderSidebar();
  } catch (_) {}
}

function clearPendingSave() {
  if (state.saveTimer) {
    clearTimeout(state.saveTimer);
    state.saveTimer = null;
  }
}

function stopActiveRun() {
  if (!state.activeCtrl) return;
  const runId = state.activeRunId;
  const chatId = state.currentChat ? state.currentChat.id : null;
  if (runId || (state.activeIsAgent && chatId)) {
    state.lastStopPromise = fetch('/api/agent/stop', {
      method: 'POST',
      headers: { 'content-type': 'application/json' },
      body: JSON.stringify({ run_id: runId || undefined, chat_id: chatId || undefined }),
      keepalive: true
    }).catch(() => {});
  }
  state.activeCtrl.abort();
}

async function selectChat(chatId) {
  clearPendingSave();
  stopActiveRun();
  state.editingMsgIdx = null;
  state.renamingId = null;
  state.confirmDeleteId = null;
  try {
    const r = await fetch('/api/chats/' + encodeURIComponent(chatId));
    if (!r.ok) return;
    state.currentChat = await r.json();
    syncSettingsControls();
    renderSidebar();
    renderMessages();
  } catch (_) {}
}

async function createChat() {
  clearPendingSave();
  stopActiveRun();
  state.editingMsgIdx = null;
  const vals = readSettingsFromControls();
  try {
    const r = await fetch('/api/chats', {
      method: 'POST',
      headers: { 'content-type': 'application/json' },
      body: JSON.stringify({
        title: 'New chat',
        system: vals.system,
        temperature: vals.temperature,
        max_tokens: vals.max_tokens,
        seed: vals.seed,
        model: vals.model
      })
    });
    if (!r.ok) return null;
    const chat = await r.json();
    state.currentChat = chat;
    await loadChats(false);
    syncSettingsControls();
    renderMessages();
    closeMobileSidebar();
    inputEl.focus();
    return chat;
  } catch (_) {
    return null;
  }
}

async function renameChat(chatId, newTitle) {
  const clean = String(newTitle || '').trim();
  state.renamingId = null;
  if (!clean) {
    renderSidebar();
    return;
  }
  try {
    const r = await fetch('/api/chats/' + encodeURIComponent(chatId), {
      method: 'PATCH',
      headers: { 'content-type': 'application/json' },
      body: JSON.stringify({ title: clean })
    });
    if (r.ok) {
      const updated = await r.json();
      if (state.currentChat && state.currentChat.id === updated.id) {
        state.currentChat.title = updated.title;
        state.currentChat.updated = updated.updated;
        pageTitleEl.textContent = updated.title;
      }
      await loadChats(false);
      return;
    }
  } catch (_) {}
  renderSidebar();
}

async function deleteChat(chatId) {
  clearPendingSave();
  state.confirmDeleteId = null;
  if (state.activeCtrl && state.currentChat && state.currentChat.id === chatId) {
    stopActiveRun();
  }
  try {
    const r = await fetch('/api/chats/' + encodeURIComponent(chatId), { method: 'DELETE' });
    if (r.ok) {
      const wasCurrent = state.currentChat && state.currentChat.id === chatId;
      await loadChats(false);
      if (wasCurrent) {
        if (state.chats.length > 0) {
          await selectChat(state.chats[0].id);
        } else {
          state.currentChat = null;
          syncSettingsControls();
          renderMessages();
        }
      }
    }
  } catch (_) {}
  renderSidebar();
}

newChatBtn.addEventListener('click', () => createChat());

async function loadPrefs() {
  try {
    const r = await fetch('/api/prefs');
    if (!r.ok) return;
    const d = await r.json();
    state.agentIntroSeen = Boolean(d && d.agent_intro_seen);
  } catch (_) {}
}

async function loadStatusAndModels() {
  fetch('/api/status').then(r => r.ok ? r.json() : Promise.reject()).then(d => {
    state.engineUp = true;
    state.engineModel = d.model || null;
    updateStatusLine();
  }).catch(() => {
    state.engineUp = false;
    state.engineModel = null;
    updateStatusLine();
  });

  fetch('/api/models').then(r => r.ok ? r.json() : null).then(d => {
    if (!d) return;
    state.models = d.models || [];
    if (d.engine_up) {
      state.engineUp = true;
      if (d.active_model) state.engineModel = d.active_model;
    }
    if (d.context_length) state.contextLength = d.context_length;
    renderModelsPicker();
    updateStatusLine();
    updateParamNote();
  }).catch(() => {});
}

function autoResizeInput() {
  inputEl.style.height = 'auto';
  inputEl.style.height = Math.min(inputEl.scrollHeight, 160) + 'px';
}

inputEl.addEventListener('input', autoResizeInput);
inputEl.addEventListener('keydown', (e) => {
  if (e.key === 'Enter' && !e.shiftKey && !e.isComposing) {
    e.preventDefault();
    if (!state.activeCtrl) {
      const text = inputEl.value.trim();
      if (text) {
        inputEl.value = '';
        autoResizeInput();
        streamTurn({ prompt: text });
      }
    }
  }
});

sendBtn.addEventListener('click', (e) => {
  if (state.activeCtrl) {
    e.preventDefault();
    stopActiveRun();
  }
});

form.addEventListener('submit', (e) => {
  e.preventDefault();
  if (state.activeCtrl) return;
  const text = inputEl.value.trim();
  if (!text) return;
  inputEl.value = '';
  autoResizeInput();
  streamTurn({ prompt: text });
});

function createLiveAssistantBubble(initialMeta) {
  const wrap = document.createElement('div');
  wrap.className = 'msg-wrap it';
  const bubble = document.createElement('div');
  bubble.className = 'msg it';
  const bodyEl = document.createElement('div');
  bodyEl.className = 'md-body';
  const metaEl = document.createElement('div');
  metaEl.className = 'meta';
  metaEl.textContent = initialMeta || 'waiting for first token\u2026';
  bubble.appendChild(bodyEl);
  bubble.appendChild(metaEl);
  wrap.appendChild(bubble);
  logEl.appendChild(wrap);
  logEl.scrollTop = logEl.scrollHeight;
  return { wrap, bubble, bodyEl, metaEl };
}

async function streamTurn(opts) {
  if (state.activeCtrl) return;
  clearPendingSave();
  const settings = readSettingsFromControls();
  const agentMode = Boolean(state.agentMode);

  if (!state.currentChat) {
    const created = await createChat();
    if (!created) return;
  }

  const chat = state.currentChat;
  Object.assign(chat, settings);
  if (opts.regenerate) {
    while (chat.messages.length && ['assistant', 'tool'].includes(chat.messages[chat.messages.length - 1].type || chat.messages[chat.messages.length - 1].role)) {
      chat.messages.pop();
    }
    if (!chat.messages.length || (chat.messages[chat.messages.length - 1].type || chat.messages[chat.messages.length - 1].role) !== 'user') return;
  } else {
    if (typeof opts.editIndex === 'number') {
      chat.messages = chat.messages.slice(0, opts.editIndex);
    }
    chat.messages.push({ type: 'user', role: 'user', content: opts.prompt, ts: new Date().toISOString() });
    if (!chat.title || chat.title === 'New chat') {
      const clean = opts.prompt.replace(/\s+/g, ' ').trim();
      chat.title = clean.length > 48 ? (clean.slice(0, 47).trim() + '\u2026') : (clean || 'New chat');
    }
  }

  renderMessages();

  const ctrl = new AbortController();
  state.activeCtrl = ctrl;
  state.activeRunId = null;
  state.activeIsAgent = agentMode;
  sendBtn.textContent = 'Stop';
  sendBtn.classList.add('stopping');

  const reqBody = {
    chat_id: chat.id,
    system: settings.system,
    temperature: settings.temperature,
    max_tokens: settings.max_tokens,
    seed: settings.seed,
    model: settings.model
  };
  if (agentMode) reqBody.agent = true;
  if (opts.regenerate) {
    reqBody.regenerate = true;
  } else {
    reqBody.prompt = opts.prompt;
    if (typeof opts.editIndex === 'number') reqBody.edit_index = opts.editIndex;
  }

  if (!agentMode) {
    const live = createLiveAssistantBubble('waiting for first token\u2026');
    const t0 = performance.now();
    let first = null;
    let tokens = 0;
    let answer = '';
    let renderPending = false;

    const paintAnswer = () => {
      renderPending = false;
      live.bodyEl.textContent = '';
      live.bodyEl.appendChild(renderMarkdown(answer));
      logEl.scrollTop = logEl.scrollHeight;
    };

    let finishedOk = false;
    let wasAborted = false;

    try {
      const r = await fetch('/api/chat/stream', {
        method: 'POST',
        headers: { 'content-type': 'application/json' },
        body: JSON.stringify(reqBody),
        signal: ctrl.signal
      });
      if (!r.ok || !r.body) {
        let detail = 'HTTP ' + r.status;
        try {
          const ej = await r.json();
          if (ej && ej.error) detail = ej.error;
        } catch (_) {}
        throw new Error(detail);
      }

      const reader = r.body.getReader();
      const dec = new TextDecoder();
      let buf = '';
      for (;;) {
        const chunk = await reader.read();
        if (chunk.done) break;
        buf += dec.decode(chunk.value, { stream: true });
        let cut;
        while ((cut = buf.indexOf('\n\n')) >= 0) {
          const frame = buf.slice(0, cut);
          buf = buf.slice(cut + 2);
          const line = frame.split('\n').filter(l => l.startsWith('data: '))[0];
          if (!line) continue;
          const data = line.slice(6).trim();
          if (!data || data === '[DONE]') continue;
          let j = null;
          try { j = JSON.parse(data); } catch (_) { continue; }
          const piece = ((((j.choices || [])[0] || {}).delta) || {}).content || '';
          if (!piece) continue;
          if (first === null) first = performance.now();
          answer += piece;
          tokens += 1;
          if (!renderPending) {
            renderPending = true;
            requestAnimationFrame(paintAnswer);
          }
          if (tokens === 1 || tokens % 3 === 0) {
            const el = (performance.now() - first) / 1000;
            live.metaEl.textContent = tokens + ' tok \u00b7 ' + (tokens / Math.max(el, 0.001)).toFixed(1) + ' tok/s';
          }
        }
      }
      paintAnswer();
      const secs = Number(((performance.now() - t0) / 1000).toFixed(2));
      const ttft = first === null ? null : Number(((first - t0) / 1000).toFixed(2));
      const decode = first === null ? 0 : (performance.now() - first) / 1000;
      const tps = tokens > 0 ? Number((tokens / Math.max(decode, 0.001)).toFixed(1)) : 0;
      chat.messages.push({
        type: 'assistant',
        role: 'assistant',
        content: answer,
        ts: new Date().toISOString(),
        truncated: false,
        stats: { tokens: tokens, ttft_s: ttft, tok_per_sec: tps, total_s: secs }
      });
      finishedOk = true;
    } catch (err) {
      if (err && err.name === 'AbortError') {
        wasAborted = true;
        paintAnswer();
        if (answer) {
          const secs = Number(((performance.now() - t0) / 1000).toFixed(2));
          const ttft = first === null ? null : Number(((first - t0) / 1000).toFixed(2));
          const decode = first === null ? 0 : (performance.now() - first) / 1000;
          const tps = tokens > 0 ? Number((tokens / Math.max(decode, 0.001)).toFixed(1)) : 0;
          chat.messages.push({
            type: 'assistant',
            role: 'assistant',
            content: answer,
            ts: new Date().toISOString(),
            truncated: true,
            stats: { tokens: tokens, ttft_s: ttft, tok_per_sec: tps, total_s: secs }
          });
        }
      } else {
        live.bubble.classList.add('err');
        live.bodyEl.textContent = 'request failed: ' + (err && err.message ? err.message : err);
        live.metaEl.textContent = '';
      }
    } finally {
      if (state.activeCtrl === ctrl) {
        state.activeCtrl = null;
        state.activeRunId = null;
        state.activeIsAgent = false;
        sendBtn.textContent = 'Send';
        sendBtn.classList.remove('stopping');
      }
      if ((finishedOk || wasAborted) && state.currentChat && state.currentChat.id === chat.id) {
        renderMessages();
      }
      loadChats(false);
      inputEl.focus();
    }
    return;
  }

  // Agent mode stream: handles multi-step deltas, command approval pauses, and results.
  let liveStep = createLiveAssistantBubble('Agent starting\u2026');
  let stepFirst = null;
  let stepTokens = 0;
  let stepAnswer = '';
  let stepRenderPending = false;
  let stepNum = 1;
  let maxSteps = 6;
  const liveCards = {};
  let agentFailed = false;

  const paintStep = () => {
    stepRenderPending = false;
    if (!liveStep) return;
    liveStep.bodyEl.textContent = '';
    liveStep.bodyEl.appendChild(renderMarkdown(stepAnswer));
    logEl.scrollTop = logEl.scrollHeight;
  };

  try {
    const r = await fetch('/api/chat/stream', {
      method: 'POST',
      headers: { 'content-type': 'application/json' },
      body: JSON.stringify(reqBody),
      signal: ctrl.signal
    });
    if (!r.ok || !r.body) {
      let detail = 'HTTP ' + r.status;
      try {
        const ej = await r.json();
        if (ej && ej.error) detail = ej.error;
      } catch (_) {}
      throw new Error(detail);
    }

    const hdrRunId = r.headers.get('x-agent-run-id');
    if (hdrRunId) state.activeRunId = hdrRunId;

    const reader = r.body.getReader();
    const dec = new TextDecoder();
    let buf = '';

    for (;;) {
      const chunk = await reader.read();
      if (chunk.done) break;
      buf += dec.decode(chunk.value, { stream: true });
      let cut;
      while ((cut = buf.indexOf('\n\n')) >= 0) {
        const frame = buf.slice(0, cut);
        buf = buf.slice(cut + 2);
        const line = frame.split('\n').filter(l => l.startsWith('data: '))[0];
        if (!line) continue;
        const data = line.slice(6).trim();
        if (!data || data === '[DONE]') continue;
        let j = null;
        try { j = JSON.parse(data); } catch (_) { continue; }
        const etype = j.type;

        if (etype === 'agent_start') {
          if (j.run_id) state.activeRunId = j.run_id;
          if (typeof j.max_steps === 'number') maxSteps = j.max_steps;
          if (typeof j.auto_run === 'boolean') {
            chat.auto_run = j.auto_run;
            updateAgentControls();
          }
        } else if (etype === 'step_start') {
          stepNum = j.step || stepNum;
          if (typeof j.max_steps === 'number') maxSteps = j.max_steps;
          stepFirst = null;
          stepTokens = 0;
          stepAnswer = '';
          stepRenderPending = false;
          if (!liveStep) {
            liveStep = createLiveAssistantBubble('Step ' + stepNum + '/' + maxSteps + ' \u00b7 waiting for first token\u2026');
          } else {
            liveStep.metaEl.textContent = 'Step ' + stepNum + '/' + maxSteps + ' \u00b7 waiting for first token\u2026';
          }
        } else if (etype === 'delta') {
          const piece = j.content || '';
          if (!piece) continue;
          if (!liveStep) {
            liveStep = createLiveAssistantBubble('Step ' + stepNum + '/' + maxSteps);
          }
          if (stepFirst === null) stepFirst = performance.now();
          stepAnswer += piece;
          stepTokens += 1;
          if (!stepRenderPending) {
            stepRenderPending = true;
            requestAnimationFrame(paintStep);
          }
          if (stepTokens === 1 || stepTokens % 3 === 0) {
            const el = (performance.now() - stepFirst) / 1000;
            liveStep.metaEl.textContent = 'Step ' + stepNum + '/' + maxSteps + ' \u00b7 ' + stepTokens + ' tok \u00b7 ' + (stepTokens / Math.max(el, 0.001)).toFixed(1) + ' tok/s';
          }
        } else if (etype === 'step_done') {
          if (j.has_command) {
            if (liveStep && liveStep.wrap.parentNode) {
              liveStep.wrap.parentNode.removeChild(liveStep.wrap);
            }
            liveStep = null;
          } else if (liveStep) {
            paintStep();
            liveStep.metaEl.textContent = formatStatsText(j.stats, false);
            liveStep = null;
          }
        } else if (etype === 'command_request') {
          const cardCtrl = createToolCard({
            id: j.id,
            command: j.command,
            cwd: j.cwd,
            status: j.auto_run ? 'approved' : 'pending',
            approval: j.auto_run ? 'auto' : null,
            protocol_violation: j.protocol_violation || null
          });
          liveCards[j.id] = cardCtrl;
          logEl.appendChild(cardCtrl.wrap);
          logEl.scrollTop = logEl.scrollHeight;
        } else if (etype === 'chat_updated') {
          if (typeof j.auto_run === 'boolean') {
            chat.auto_run = j.auto_run;
            updateAgentControls();
            loadChats(false);
          }
        } else if (etype === 'command_status') {
          const cardCtrl = liveCards[j.id];
          if (cardCtrl) {
            cardCtrl.update({ status: j.status, approval: j.approval });
            logEl.scrollTop = logEl.scrollHeight;
          }
        } else if (etype === 'command_result') {
          let cardCtrl = liveCards[j.id];
          if (!cardCtrl) {
            cardCtrl = createToolCard({
              id: j.id,
              command: j.command,
              cwd: j.cwd,
              status: j.status,
              exit_code: j.exit_code,
              output: j.output,
              approval: j.approval,
              protocol_violation: j.protocol_violation || null
            });
            liveCards[j.id] = cardCtrl;
            logEl.appendChild(cardCtrl.wrap);
          } else {
            cardCtrl.update({
              status: j.status,
              exit_code: j.exit_code,
              output: j.output,
              approval: j.approval,
              cwd: j.cwd,
              protocol_violation: j.protocol_violation || null
            });
          }
          logEl.scrollTop = logEl.scrollHeight;
        } else if (etype === 'notice') {
          if (j.text) {
            const noteB = createLiveAssistantBubble('');
            noteB.bodyEl.textContent = j.text;
            noteB.metaEl.textContent = 'notice';
          }
        } else if (etype === 'agent_error') {
          agentFailed = true;
          const errBubble = liveStep || createLiveAssistantBubble('');
          errBubble.bubble.classList.add('err');
          errBubble.bodyEl.textContent = 'agent error: ' + (j.error || 'unknown error');
          errBubble.metaEl.textContent = '';
          liveStep = null;
        } else if (etype === 'agent_done') {
          if (j.message && j.reason === 'step_limit') {
            const noteB = createLiveAssistantBubble('');
            noteB.bodyEl.textContent = j.message;
            noteB.metaEl.textContent = 'step limit';
          }
        }
      }
    }
  } catch (err) {
    if (!err || err.name !== 'AbortError') {
      agentFailed = true;
      const errBubble = liveStep || createLiveAssistantBubble('');
      errBubble.bubble.classList.add('err');
      errBubble.bodyEl.textContent = 'request failed: ' + (err && err.message ? err.message : err);
      errBubble.metaEl.textContent = '';
    }
  } finally {
    if (state.activeCtrl === ctrl) {
      state.activeCtrl = null;
      state.activeRunId = null;
      state.activeIsAgent = false;
      sendBtn.textContent = 'Send';
      sendBtn.classList.remove('stopping');
    }
    if (state.lastStopPromise) {
      const sp = state.lastStopPromise;
      state.lastStopPromise = null;
      try { await sp; } catch (_) {}
    }
    if (!agentFailed && state.currentChat && state.currentChat.id === chat.id) {
      try {
        const refreshed = await fetch('/api/chats/' + encodeURIComponent(chat.id));
        if (refreshed.ok && state.currentChat && state.currentChat.id === chat.id) {
          state.currentChat = await refreshed.json();
          syncSettingsControls();
          renderMessages();
        }
      } catch (_) {
        renderMessages();
      }
    }
    loadChats(false);
    inputEl.focus();
  }
}

loadPrefs();
loadStatusAndModels();
loadChats(true);
updateAgentControls();
</script>
"""


class Handler(BaseHTTPRequestHandler):
    engine = "http://127.0.0.1:8080"
    store = ChatStore()
    prefs = UiPrefsStore()
    agent_coordinator = AgentCoordinator()
    models_json_path = None
    web_dir = None  # defaults to <dir of this script>/web
    agent_max_steps = AGENT_MAX_STEPS
    agent_command_timeout_s = AGENT_COMMAND_TIMEOUT_S
    agent_decision_timeout_s = AGENT_DECISION_TIMEOUT_S
    agent_output_max_bytes = AGENT_OUTPUT_MAX_BYTES
    agent_sudo_path = None  # defaults to the first executable sudo on PATH
    agent_root_token_file = None  # override for tests; defaults to OMDROID_ROOTD_TOKEN_FILE or $XDG_RUNTIME_DIR/omdroid-root.token
    engine_state = None  # an EngineState for a llama.cpp session; None keeps the old behaviour
    engine_status_path = None  # override for tests; defaults to engine_state.status_path() or ~/.local/state/omdroid/engine/engine.status

    def log_message(self, fmt, *args):  # keep the guest log readable
        print("demo: " + (fmt % args), flush=True)

    def _json(self, code, payload):
        body = json.dumps(payload).encode("utf-8")
        self.send_response(code)
        self.send_header("content-type", "application/json; charset=utf-8")
        self.send_header("content-length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def _engine_ready(self):
        """True when a chat request may go to the engine; a cold engine is relaunched first."""
        state = self.engine_state
        if state is None:
            return True
        return state.ensure_ready()

    def _engine_unavailable(self, chat_id=None):
        state = self.engine_state
        body = {
            "error": "the engine is not answering",
            "detail": (state.snapshot().get("detail") if state is not None else None),
        }
        if chat_id:
            body["chat_id"] = chat_id
        self._json(503, body)

    def _note_engine_request(self):
        if self.engine_state is not None:
            self.engine_state.note_request()

    def _note_turn(self, stats):
        if self.engine_state is not None:
            self.engine_state.note_turn(stats)

    def _read_json_body(self):
        raw_len = self.headers.get("content-length")
        if not raw_len:
            return {}
        try:
            length = int(raw_len)
        except ValueError:
            raise ValueError("invalid content-length")
        if length < 0 or length > MAX_REQUEST_BYTES:
            raise ValueError("request body too large")
        if length == 0:
            return {}
        raw = self.rfile.read(length)
        if not raw:
            return {}
        try:
            obj = json.loads(raw.decode("utf-8"))
        except Exception:
            raise ValueError("invalid json body")
        if not isinstance(obj, dict):
            raise ValueError("json body must be an object")
        return obj

    def _parse_chat_id(self, path):
        if not path.startswith("/api/chats/"):
            return None
        tail = path[len("/api/chats/"):]
        if not tail or "/" in tail:
            return ""
        return urllib.parse.unquote(tail)

    def _engine(self, path, payload=None, timeout=600):
        data = json.dumps(payload).encode("utf-8") if payload is not None else None
        if payload is not None and self.engine_state is not None:
            self.engine_state.note_slot(payload)
        with open_engine(
            self.engine, path, data=data, headers={"content-type": "application/json"}, timeout=timeout
        ) as resp:
            return json.loads(resp.read())

    def _build_upstream_messages(self, chat, agent_mode=False):
        msgs = []
        system = build_system_prompt(chat.get("system"), agent_mode=agent_mode)
        if system:
            msgs.append({"role": "system", "content": system})
        for item in chat.get("messages") or []:
            mtype = item.get("type") or item.get("role")
            if mtype in ("user", "assistant"):
                msgs.append({"role": mtype, "content": item.get("content") or ""})
            elif mtype == "tool":
                cmd = item.get("command") or ""
                if item.get("tool") == "device":
                    call_obj = {
                        "tool": "device",
                        "action": item.get("action") or "",
                        "args": item.get("args") or {},
                    }
                else:
                    call_obj = {"tool": "shell", "command": cmd}
                if item.get("reason"):
                    call_obj["why"] = item["reason"]
                if item.get("root") is True:
                    call_obj["root"] = True
                msgs.append({
                    "role": "assistant",
                    "content": "```json\n%s\n```" % json.dumps(call_obj, ensure_ascii=False),
                })
                msgs.append({"role": "user", "content": format_tool_result_for_model(item)})
        return msgs

    def _open_upstream_stream(self, payload):
        self._note_engine_request()
        if self.engine_state is not None:
            self.engine_state.note_slot(payload)
        data = json.dumps(payload).encode("utf-8")
        upstream = open_engine(
            self.engine,
            "/v1/chat/completions",
            data=data,
            headers={
                "content-type": "application/json",
                "accept": "text/event-stream",
            },
            timeout=600,
        )
        if self.engine_state is not None:
            self.engine_state.begin_stream()
        return upstream

    def _client_disconnected(self, run):
        if run.cancel_event.is_set():
            return True
        try:
            sock = self.connection
            readable, _, _ = select.select([sock], [], [], 0)
            if readable:
                peek = sock.recv(1, socket.MSG_PEEK)
                if peek == b"":
                    run.cancel()
                    return True
        except OSError:
            run.cancel()
            return True
        return False

    # SSE wire protocol emitted by POST /api/chat/stream:
    #
    # 1. Non-agent mode (agent=false/omitted, _stream_engine):
    #    - HTTP header `x-chat-id: <chat_id>`
    #    - Forwards raw OpenAI SSE frames: `data: {"choices":[{"delta":{"content":"..."}}]}\n\n`
    #    - Terminated by `data: [DONE]\n\n`
    #
    # 2. Agent mode (agent=true, _stream_agent_loop):
    #    - HTTP headers `x-chat-id: <chat_id>` and `x-agent-run-id: <run_id>`
    #    - Every event is `data: {"type": "<name>", ...}\n\n` (terminated by `data: [DONE]\n\n`),
    #      preserving the existing event names (which differ from the draft names in
    #      contract-agent-v2.md as noted in parentheses):
    #      * `agent_start`:     {run_id, chat_id, title, max_steps, auto_run}  (contract: `chat`)
    #      * `step_start`:      {run_id, step, max_steps}                      (not in contract table)
    #      * `delta`:           {step, content}                                (contract: `token`/`text`)
    #      * `step_done`:       {step, has_command, content?, protocol?, reason?, stats} (not in contract table)
    #      * `notice`:          {step, text, reason?}                          (matches contract `notice`)
    #      * `command_request`: {id, run_id, chat_id, step, command, cwd, auto_run, protocol, reason?, timeout_s?, root?, tool?, action?, args?}
    #                           (contract: `tool_request`; protocol in json_tool|sh_fence; root: true only
    #                            for an explicit root request, which always waits for approval;
    #                            tool/action/args only for the device tool, where `command` is the
    #                            one-line card label)
    #      * `chat_updated`:    {chat_id, auto_run}                            (not in contract table)
    #      * `command_status`:  {id, step, status: "approved", approval}       (not in contract table)
    #      * `command_result`:  {id, run_id, chat_id, step, command, cwd, status, approval, exit_code, output, timed_out, protocol, reason?, root?, tool?, action?, args?}
    #                           (contract: `tool_result`; approval also includes `stopped`)
    #      * `agent_error`:     {step, error, detail?}                         (not in contract table)
    #      * `agent_done`:      {run_id, reason, steps, message?}
    #                           (contract: `done`; reason in completed|step_limit|stopped|error|decision_timeout)
    #    - Keepalive comments `: keepalive\n\n` while awaiting approval or running a command.
    def _send_sse_json(self, event, run):
        try:
            line = "data: " + json.dumps(event, ensure_ascii=False) + "\n\n"
            self.wfile.write(line.encode("utf-8"))
            self.wfile.flush()
            return True
        except (BrokenPipeError, ConnectionResetError, OSError):
            run.cancel()
            return False

    def _send_sse_comment(self, text, run):
        try:
            self.wfile.write((": " + text + "\n\n").encode("utf-8"))
            self.wfile.flush()
            return True
        except (BrokenPipeError, ConnectionResetError, OSError):
            run.cancel()
            return False

    def _send_sse_done(self, run):
        try:
            self.wfile.write(b"data: [DONE]\n\n")
            self.wfile.flush()
            return True
        except (BrokenPipeError, ConnectionResetError, OSError):
            run.cancel()
            return False

    def _stream_agent_step(self, upstream, step, run):
        t0 = time.monotonic()
        first_tok = None
        tokens = 0
        answer_parts = []
        aborted = False
        stream_error = None
        last_timings = None

        run.set_upstream(upstream)
        try:
            with upstream as response:
                for raw in response:
                    if run.cancel_event.is_set():
                        aborted = True
                        break
                    line = raw.decode("utf-8", "replace").rstrip("\r\n")
                    timings = engine_timings(line)
                    if timings:
                        last_timings = timings
                    kind, piece = classify_engine_sse_line(line)
                    if kind == "error":
                        stream_error = piece
                        print("demo: agent engine error mid-stream: %s" % piece, flush=True)
                        break
                    if kind != "token":
                        continue
                    if first_tok is None:
                        first_tok = time.monotonic()
                    tokens += 1
                    answer_parts.append(piece)
                    if not self._send_sse_json({"type": "delta", "step": step, "content": piece}, run):
                        aborted = True
                        break
        except (BrokenPipeError, ConnectionResetError):
            aborted = True
            run.cancel()
        except Exception as error:
            if run.cancel_event.is_set():
                aborted = True
            else:
                aborted = True
                stream_error = str(error)
                print("demo: agent upstream stream interrupted: %s" % error, flush=True)
        finally:
            run.set_upstream(None)

        if not aborted and self._client_disconnected(run):
            aborted = True

        now_t = time.monotonic()
        total_s = round(now_t - t0, 2)
        ttft_s = round(first_tok - t0, 2) if first_tok is not None else None
        decode_s = (now_t - first_tok) if first_tok is not None else 0.0
        tok_per_sec = round(tokens / max(decode_s, 0.001), 1) if tokens > 0 else 0.0
        stats = turn_stats(tokens, ttft_s, tok_per_sec, total_s, last_timings)
        self._note_turn(stats)
        return "".join(answer_parts), stats, aborted, stream_error

    def _stream_agent_loop(self, chat):
        chat_id = chat["id"]
        max_steps = max(1, int(self.agent_max_steps))
        cmd_timeout = float(self.agent_command_timeout_s)
        decision_timeout = float(self.agent_decision_timeout_s)
        max_out_bytes = int(self.agent_output_max_bytes)

        if not self._engine_ready():
            self._engine_unavailable(chat_id)
            return

        run = self.agent_coordinator.start_run(chat_id)
        headers_sent = False

        try:
            for step in range(1, max_steps + 1):
                if headers_sent and self._client_disconnected(run):
                    break

                cur_chat = self.store.get(chat_id) or chat
                payload = {
                    "model": cur_chat.get("model") or DEFAULT_MODEL,
                    "messages": self._build_upstream_messages(cur_chat, agent_mode=True),
                    "max_tokens": cur_chat["max_tokens"],
                    "temperature": cur_chat["temperature"],
                    "stream": True,
                    # Reuse the slot's KV prefix every turn: the system prompt and the turns before
                    # this one are byte-identical, so llama-server only prefills the new message.
                    "cache_prompt": True,
                }
                if cur_chat.get("seed") is not None:
                    payload["seed"] = cur_chat["seed"]

                try:
                    upstream = self._open_upstream_stream(payload)
                except urllib.error.HTTPError as error:
                    err_msg = "engine HTTP %s" % error.code
                    detail = error.read()[:400].decode(errors="replace")
                    if not headers_sent:
                        self._json(502, {"error": err_msg, "detail": detail, "chat_id": chat_id})
                    else:
                        self._send_sse_json({"type": "agent_error", "step": step, "error": err_msg, "detail": detail}, run)
                        self._send_sse_json({"type": "agent_done", "run_id": run.run_id, "reason": "error", "steps": step}, run)
                        self._send_sse_done(run)
                    return
                except Exception as error:
                    if not headers_sent:
                        self._json(502, {"error": str(error), "chat_id": chat_id})
                    else:
                        self._send_sse_json({"type": "agent_error", "step": step, "error": str(error)}, run)
                        self._send_sse_json({"type": "agent_done", "run_id": run.run_id, "reason": "error", "steps": step}, run)
                        self._send_sse_done(run)
                    return

                if not headers_sent:
                    self.send_response(200)
                    self.send_header("content-type", "text/event-stream; charset=utf-8")
                    self.send_header("cache-control", "no-cache")
                    self.send_header("x-accel-buffering", "no")
                    self.send_header("x-chat-id", chat_id)
                    self.send_header("x-agent-run-id", run.run_id)
                    self.send_header("connection", "close")
                    self.end_headers()
                    headers_sent = True
                    if not self._send_sse_json({
                        "type": "agent_start",
                        "run_id": run.run_id,
                        "chat_id": chat_id,
                        "title": cur_chat.get("title"),
                        "max_steps": max_steps,
                        "auto_run": bool(cur_chat.get("auto_run", False)),
                    }, run):
                        try:
                            upstream.close()
                        except Exception:
                            pass
                        return

                if not self._send_sse_json({
                    "type": "step_start",
                    "run_id": run.run_id,
                    "step": step,
                    "max_steps": max_steps,
                }, run):
                    try:
                        upstream.close()
                    except Exception:
                        pass
                    return

                step_text, stats, aborted, stream_error = self._stream_agent_step(upstream, step, run)

                if stream_error:
                    if step_text:
                        self.store.append_message(chat_id, "assistant", step_text, truncated=True, stats=stats)
                    self._send_sse_json({"type": "agent_error", "step": step, "error": stream_error}, run)
                    self._send_sse_json({"type": "agent_done", "run_id": run.run_id, "reason": "error", "steps": step}, run)
                    self._send_sse_done(run)
                    return

                if aborted or run.cancel_event.is_set():
                    if step_text:
                        self.store.append_message(chat_id, "assistant", step_text, truncated=True, stats=stats)
                    self._send_sse_json({"type": "agent_done", "run_id": run.run_id, "reason": "stopped", "steps": step}, run)
                    self._send_sse_done(run)
                    return

                extracted = parse_agent_reply(step_text)
                command = extracted["command"]
                protocol = extracted["protocol"]
                reason = extracted["reason"]
                root = bool(extracted.get("root"))
                notice = extracted["notice"]
                violation = extracted["protocol_violation"]
                tool = extracted.get("tool")
                device_call = extracted.get("device")
                device_error = extracted.get("device_error")
                # Everything that persists or streams a device call carries the same three
                # fields, so the chat page and the model's next turn rebuild what was asked.
                call_fields = {}
                if tool == "device":
                    if device_call is not None:
                        call_fields = {"tool": "device", "action": device_call["action"], "args": device_call["args"]}
                        command = device_display_command(device_call["action"], device_call["args"])
                    elif device_error is not None:
                        call_fields = {"tool": "device", "action": device_error["action"], "args": device_error["args"]}
                        command = device_display_command(device_error["action"], device_error["args"])

                if command is None and device_call is None and device_error is None:
                    self.store.append_message(chat_id, "assistant", step_text, truncated=False, stats=stats)
                    self._send_sse_json({
                        "type": "step_done",
                        "step": step,
                        "has_command": False,
                        "content": step_text,
                        "stats": stats,
                    }, run)
                    if notice:
                        notice_ev = {
                            "type": "notice",
                            "step": step,
                            "text": notice,
                        }
                        if extracted.get("reject_reason"):
                            notice_ev["reason"] = extracted["reject_reason"]
                        self._send_sse_json(notice_ev, run)
                    self._send_sse_json({
                        "type": "agent_done",
                        "run_id": run.run_id,
                        "reason": "completed",
                        "steps": step,
                    }, run)
                    self._send_sse_done(run)
                    return

                step_done_ev = {
                    "type": "step_done",
                    "step": step,
                    "has_command": True,
                    "protocol": protocol,
                    "protocol_violation": violation,
                    "stats": stats,
                }
                if reason:
                    step_done_ev["reason"] = reason
                if tool == "device":
                    step_done_ev["tool"] = "device"
                if not self._send_sse_json(step_done_ev, run):
                    return

                run_cwd = "" if tool == "device" else os.path.expanduser("~")
                if device_error is not None:
                    policy_err = "Blocked by validation: %s" % (device_error.get("message") or device_error.get("error"))
                elif tool == "device":
                    policy_err = None
                else:
                    policy_err = validate_agent_command(command, root=root)
                if policy_err is not None:
                    cmd_id = uuid.uuid4().hex[:12]
                    self.store.append_message(
                        chat_id,
                        "tool",
                        command=command,
                        output=policy_err,
                        status="denied",
                        exit_code=None,
                        approval="policy",
                        cwd=run_cwd,
                        protocol=protocol,
                        reason=reason,
                        protocol_violation=violation,
                        root=root,
                        **call_fields,
                    )
                    policy_ev = {
                        "type": "command_result",
                        "id": cmd_id,
                        "run_id": run.run_id,
                        "chat_id": chat_id,
                        "step": step,
                        "command": command,
                        "cwd": run_cwd,
                        "status": "denied",
                        "approval": "policy",
                        "exit_code": None,
                        "output": policy_err,
                        "timed_out": False,
                        "protocol": protocol,
                        "protocol_violation": violation,
                        **call_fields,
                    }
                    if reason:
                        policy_ev["reason"] = reason
                    if not self._send_sse_json(policy_ev, run):
                        return
                    if step == max_steps:
                        limit_msg = "Stopped after reaching the %d-step agent limit." % max_steps
                        self.store.append_message(chat_id, "assistant", limit_msg, truncated=True)
                        self._send_sse_json({
                            "type": "agent_done",
                            "run_id": run.run_id,
                            "reason": "step_limit",
                            "steps": step,
                            "message": limit_msg,
                        }, run)
                        self._send_sse_done(run)
                        return
                    continue

                cur_chat = self.store.get(chat_id) or cur_chat
                auto_run = bool(cur_chat.get("auto_run", False))

                # A root request always asks, even in an auto-run chat.
                if auto_run and not root:
                    cmd_id = uuid.uuid4().hex[:12]
                    approval = "auto"
                    req_ev = {
                        "type": "command_request",
                        "id": cmd_id,
                        "run_id": run.run_id,
                        "chat_id": chat_id,
                        "step": step,
                        "command": command,
                        "cwd": run_cwd,
                        "auto_run": True,
                        "protocol": protocol,
                        "protocol_violation": violation,
                        **call_fields,
                    }
                    if reason:
                        req_ev["reason"] = reason
                    if not self._send_sse_json(req_ev, run):
                        return
                    if not self._send_sse_json({
                        "type": "command_status",
                        "id": cmd_id,
                        "step": step,
                        "status": "approved",
                        "approval": "auto",
                    }, run):
                        return
                else:
                    pending = self.agent_coordinator.create_pending(run.run_id, chat_id, command, run_cwd)
                    cmd_id = pending.cmd_id
                    req_ev = {
                        "type": "command_request",
                        "id": cmd_id,
                        "run_id": run.run_id,
                        "chat_id": chat_id,
                        "step": step,
                        "command": command,
                        "cwd": run_cwd,
                        "auto_run": False,
                        "timeout_s": int(decision_timeout),
                        "protocol": protocol,
                        "protocol_violation": violation,
                        **call_fields,
                    }
                    if root:
                        req_ev["root"] = True
                    if reason:
                        req_ev["reason"] = reason
                    if not self._send_sse_json(req_ev, run):
                        self.agent_coordinator.remove_pending(cmd_id)
                        return

                    wait_deadline = time.monotonic() + decision_timeout
                    last_ping = time.monotonic()
                    decision = None
                    decision_timed_out = False

                    while True:
                        if pending.event.wait(timeout=0.1):
                            decision = pending.decision
                            break
                        if self._client_disconnected(run):
                            break
                        now_m = time.monotonic()
                        if now_m >= wait_deadline:
                            decision_timed_out = True
                            break
                        if now_m - last_ping >= 2.0:
                            if not self._send_sse_comment("keepalive", run):
                                break
                            last_ping = now_m

                    self.agent_coordinator.remove_pending(cmd_id)

                    if decision is None:
                        if decision_timed_out:
                            out_msg = "Approval timed out after %ds." % int(decision_timeout)
                            ap = "timeout"
                            done_reason = "decision_timeout"
                        else:
                            out_msg = "Stopped before execution."
                            ap = "stopped"
                            done_reason = "stopped"
                        self.store.append_message(
                            chat_id,
                            "tool",
                            command=command,
                            output=out_msg,
                            status="stopped",
                            exit_code=None,
                            approval=ap,
                            cwd=run_cwd,
                            protocol=protocol,
                            reason=reason,
                            protocol_violation=violation,
                            root=root,
                            **call_fields,
                        )
                        stopped_ev = {
                            "type": "command_result",
                            "id": cmd_id,
                            "run_id": run.run_id,
                            "chat_id": chat_id,
                            "step": step,
                            "command": command,
                            "cwd": run_cwd,
                            "status": "stopped",
                            "approval": ap,
                            "exit_code": None,
                            "output": out_msg,
                            "timed_out": decision_timed_out,
                            "protocol": protocol,
                            "protocol_violation": violation,
                            **call_fields,
                        }
                        if root:
                            stopped_ev["root"] = True
                        if reason:
                            stopped_ev["reason"] = reason
                        self._send_sse_json(stopped_ev, run)
                        self._send_sse_json({
                            "type": "agent_done",
                            "run_id": run.run_id,
                            "reason": done_reason,
                            "steps": step,
                        }, run)
                        self._send_sse_done(run)
                        return

                    if decision == "deny":
                        deny_msg = "The user denied this device action." if tool == "device" else "The user denied this command."
                        self.store.append_message(
                            chat_id,
                            "tool",
                            command=command,
                            output=deny_msg,
                            status="denied",
                            exit_code=None,
                            approval="deny",
                            cwd=run_cwd,
                            protocol=protocol,
                            reason=reason,
                            protocol_violation=violation,
                            root=root,
                            **call_fields,
                        )
                        deny_ev = {
                            "type": "command_result",
                            "id": cmd_id,
                            "run_id": run.run_id,
                            "chat_id": chat_id,
                            "step": step,
                            "command": command,
                            "cwd": run_cwd,
                            "status": "denied",
                            "approval": "deny",
                            "exit_code": None,
                            "output": deny_msg,
                            "timed_out": False,
                            "protocol": protocol,
                            "protocol_violation": violation,
                            **call_fields,
                        }
                        if root:
                            deny_ev["root"] = True
                        if reason:
                            deny_ev["reason"] = reason
                        if not self._send_sse_json(deny_ev, run):
                            return
                        if step == max_steps:
                            limit_msg = "Stopped after reaching the %d-step agent limit." % max_steps
                            self.store.append_message(chat_id, "assistant", limit_msg, truncated=True)
                            self._send_sse_json({
                                "type": "agent_done",
                                "run_id": run.run_id,
                                "reason": "step_limit",
                                "steps": step,
                                "message": limit_msg,
                            }, run)
                            self._send_sse_done(run)
                            return
                        continue

                    if decision == "auto" and root:
                        # A root card has no auto-run option, so an "auto" answer can
                        # only approve this one command; it never enables auto-run.
                        approval = "approve"
                    elif decision == "auto":
                        approval = "auto"
                        self.store.update(chat_id, {"auto_run": True})
                        if not self._send_sse_json({
                            "type": "chat_updated",
                            "chat_id": chat_id,
                            "auto_run": True,
                        }, run):
                            return
                    else:
                        approval = "approve"

                    if not self._send_sse_json({
                        "type": "command_status",
                        "id": cmd_id,
                        "step": step,
                        "status": "approved",
                        "approval": approval,
                    }, run):
                        return

                # Execute the approved/auto-run call in a worker thread so this thread can
                # monitor client disconnects and emit keepalives without concurrent socket writes.
                exec_box = {}
                exec_done = threading.Event()

                def _run_cmd():
                    try:
                        if device_call is not None:
                            reply = call_device(device_call["action"], device_call["args"])
                            ok = isinstance(reply, dict) and reply.get("ok") is True
                            exec_box["res"] = {
                                "status": "ok" if ok else "error",
                                "exit_code": None,
                                "output": device_result_text(reply),
                                "timed_out": False,
                                "cancelled": False,
                                "cwd": run_cwd,
                            }
                        else:
                            exec_box["res"] = run_shell_command(
                                command,
                                cwd=run_cwd,
                                timeout=cmd_timeout,
                                max_output_bytes=max_out_bytes,
                                cancel_event=run.cancel_event,
                                root=root,
                                sudo_path=self.agent_sudo_path,
                                token_file=self.agent_root_token_file,
                            )
                    finally:
                        exec_done.set()

                exec_thread = threading.Thread(target=_run_cmd, daemon=True)
                exec_thread.start()
                last_ping = time.monotonic()
                while not exec_done.wait(timeout=0.1):
                    if self._client_disconnected(run):
                        break
                    now_m = time.monotonic()
                    if now_m - last_ping >= 1.5:
                        if not self._send_sse_comment("keepalive", run):
                            break
                        last_ping = now_m
                exec_thread.join(timeout=5.0)

                res = exec_box.get("res") or {
                    "status": "stopped",
                    "exit_code": None,
                    "output": "[stopped by user]",
                    "timed_out": False,
                    "cancelled": True,
                    "cwd": run_cwd,
                }

                self.store.append_message(
                    chat_id,
                    "tool",
                    command=command,
                    output=res["output"],
                    status=res["status"],
                    exit_code=res["exit_code"],
                    approval=approval,
                    cwd=res["cwd"],
                    protocol=protocol,
                    reason=reason,
                    protocol_violation=violation,
                    root=root,
                    **call_fields,
                )

                result_ev = {
                    "type": "command_result",
                    "id": cmd_id,
                    "run_id": run.run_id,
                    "chat_id": chat_id,
                    "step": step,
                    "command": command,
                    "cwd": res["cwd"],
                    "status": res["status"],
                    "approval": approval,
                    "exit_code": res["exit_code"],
                    "output": res["output"],
                    "timed_out": bool(res.get("timed_out")),
                    "protocol": protocol,
                    "protocol_violation": violation,
                    **call_fields,
                }
                if root:
                    result_ev["root"] = True
                if reason:
                    result_ev["reason"] = reason
                self._send_sse_json(result_ev, run)

                if res.get("cancelled") or run.cancel_event.is_set():
                    self._send_sse_json({
                        "type": "agent_done",
                        "run_id": run.run_id,
                        "reason": "stopped",
                        "steps": step,
                    }, run)
                    self._send_sse_done(run)
                    return

                if step == max_steps:
                    limit_msg = "Stopped after reaching the %d-step agent limit." % max_steps
                    self.store.append_message(chat_id, "assistant", limit_msg, truncated=True)
                    self._send_sse_json({
                        "type": "agent_done",
                        "run_id": run.run_id,
                        "reason": "step_limit",
                        "steps": step,
                        "message": limit_msg,
                    }, run)
                    self._send_sse_done(run)
                    return
        finally:
            self.agent_coordinator.finish_run(run.run_id)

    def _stream_engine(self, payload, chat_id=None):
        if not self._engine_ready():
            self._engine_unavailable(chat_id)
            return
        try:
            upstream = self._open_upstream_stream(payload)
        except urllib.error.HTTPError as error:
            out = {
                "error": "engine HTTP %s" % error.code,
                "detail": error.read()[:400].decode(errors="replace"),
            }
            if chat_id:
                out["chat_id"] = chat_id
            self._json(502, out)
            return
        except Exception as error:
            out = {"error": str(error)}
            if chat_id:
                out["chat_id"] = chat_id
            self._json(502, out)
            return

        self.send_response(200)
        self.send_header("content-type", "text/event-stream; charset=utf-8")
        self.send_header("cache-control", "no-cache")
        self.send_header("x-accel-buffering", "no")
        if chat_id:
            self.send_header("x-chat-id", chat_id)
        self.send_header("connection", "close")
        self.end_headers()

        t0 = time.monotonic()
        first_tok = None
        tokens = 0
        answer_parts = []
        aborted = False
        engine_error = None
        last_timings = None
        deferred_done = None

        try:
            with upstream as response:
                for raw in response:
                    line = raw.decode("utf-8", "replace").rstrip("\r\n")
                    if not line:
                        continue
                    timings = engine_timings(line)
                    if timings:
                        last_timings = timings
                    kind, value = classify_engine_sse_line(line)
                    if kind == "error":
                        # The web UI renders {"type": "error"} events and drops an OpenAI error
                        # frame, so translate it rather than forward it; llama-server sends no
                        # [DONE] after one, and neither does this.
                        engine_error = value
                        print("demo: engine error mid-stream: %s" % value, flush=True)
                        event = {"type": "error", "error": "Engine error", "detail": value}
                        try:
                            self.wfile.write(("data: " + json.dumps(event, ensure_ascii=False) + "\n\n").encode("utf-8"))
                            self.wfile.flush()
                        except (BrokenPipeError, ConnectionResetError, OSError):
                            aborted = True
                        break
                    if kind == "done":
                        # Held until the turn is persisted below: a client that reads the chat the
                        # instant the stream ends must find the assistant message there, and this
                        # line is the client's only signal that the stream is over.
                        deferred_done = line
                        continue
                    piece = value if kind == "token" else ""
                    try:
                        self.wfile.write((line + "\n\n").encode("utf-8"))
                        self.wfile.flush()
                    except (BrokenPipeError, ConnectionResetError, OSError):
                        aborted = True
                        break
                    if piece:
                        if first_tok is None:
                            first_tok = time.monotonic()
                        tokens += 1
                        answer_parts.append(piece)
        except (BrokenPipeError, ConnectionResetError):
            aborted = True
        except Exception as error:
            aborted = True
            print("demo: upstream stream interrupted: %s" % error, flush=True)

        if not aborted:
            try:
                so_err = self.connection.getsockopt(socket.SOL_SOCKET, socket.SO_ERROR)
                if so_err != 0:
                    aborted = True
            except OSError:
                aborted = True

        now_t = time.monotonic()
        total_s = round(now_t - t0, 2)
        ttft_s = round(first_tok - t0, 2) if first_tok is not None else None
        decode_s = (now_t - first_tok) if first_tok is not None else 0.0
        tok_per_sec = round(tokens / max(decode_s, 0.001), 1) if tokens > 0 else 0.0
        stats = turn_stats(tokens, ttft_s, tok_per_sec, total_s, last_timings)
        self._note_turn(stats)
        answer = "".join(answer_parts)

        if chat_id and (answer or not aborted):
            try:
                self.store.append_message(
                    chat_id,
                    "assistant",
                    answer,
                    truncated=aborted or engine_error is not None,
                    stats=stats,
                )
            except Exception as error:
                print("demo: failed to persist assistant message: %s" % error, flush=True)

        if deferred_done is not None:
            try:
                self.wfile.write((deferred_done + "\n\n").encode("utf-8"))
                self.wfile.flush()
            except (BrokenPipeError, ConnectionResetError, OSError):
                aborted = True

        if aborted:
            print("demo: client disconnected mid-stream after %d chunks" % tokens, flush=True)
        else:
            print("demo: stream finished, %d chunks" % tokens, flush=True)

    def _get_web_dir(self):
        if self.web_dir is not None:
            return self.web_dir
        return os.path.join(os.path.dirname(os.path.abspath(__file__)), "web")

    def _is_within_dir(self, candidate_real, root_real):
        try:
            return os.path.commonpath([root_real, candidate_real]) == root_real
        except ValueError:
            return False

    def _get_web_root_if_built(self):
        web_dir = self._get_web_dir()
        if not web_dir or not os.path.isdir(web_dir):
            return None
        real_root = os.path.realpath(web_dir)
        index_real = os.path.realpath(os.path.join(real_root, "index.html"))
        if not self._is_within_dir(index_real, real_root):
            return None
        if not os.path.isfile(index_real):
            return None
        return real_root

    def _send_bytes(self, code, body, content_type, cache_control=None):
        self.send_response(code)
        self.send_header("content-type", content_type)
        self.send_header("content-length", str(len(body)))
        self.send_header("x-content-type-options", "nosniff")
        if cache_control:
            self.send_header("cache-control", cache_control)
        self.end_headers()
        self.wfile.write(body)

    def _serve_static(self, raw_path):
        if "\x00" in raw_path:
            self._json(400, {"error": "invalid path"})
            return
        decoded = urllib.parse.unquote(raw_path)
        if "\x00" in decoded or "\\" in decoded:
            self._json(403, {"error": "forbidden"})
            return
        if ".." in decoded.split("/"):
            self._json(403, {"error": "forbidden"})
            return
        if decoded == "/api" or decoded.startswith("/api/"):
            self._json(404, {"error": "not found"})
            return

        real_root = self._get_web_root_if_built()
        if real_root is None:
            if decoded in ("/", "/index.html"):
                self._send_bytes(200, PAGE.encode("utf-8"), "text/html; charset=utf-8", cache_control="no-cache")
            elif decoded == "/favicon.ico":
                self.send_response(204)
                self.end_headers()
            else:
                self._json(404, {"error": "not found"})
            return

        if decoded in ("/", "/index.html"):
            rel = "index.html"
            cache_control = "no-cache"
        else:
            rel = decoded.lstrip("/")
            if not rel:
                self._json(404, {"error": "not found"})
                return
            if decoded.startswith("/assets/"):
                cache_control = "public, max-age=31536000, immutable"
            elif rel.lower().endswith((".html", ".htm")):
                cache_control = "no-cache"
            else:
                cache_control = "public, max-age=3600"

        candidate = os.path.realpath(os.path.join(real_root, rel))
        if not self._is_within_dir(candidate, real_root) or candidate == real_root:
            self._json(403, {"error": "forbidden"})
            return
        if os.path.isdir(candidate):
            self._json(404, {"error": "not found"})
            return
        if not os.path.isfile(candidate):
            if decoded == "/favicon.ico":
                self.send_response(204)
                self.end_headers()
                return
            self._json(404, {"error": "not found"})
            return

        try:
            with open(candidate, "rb") as fh:
                body = fh.read()
        except OSError:
            self._json(404, {"error": "not found"})
            return

        self._send_bytes(200, body, guess_static_mime(candidate), cache_control=cache_control)

    def _handle_api_get(self, path):
        if path == "/api/status":
            state = self.engine_state
            snap = state.snapshot() if state is not None else None
            if snap is not None:
                status_record = snap.get("status")
            else:
                status_file = (
                    self.engine_status_path
                    if self.engine_status_path is not None
                    else default_engine_status_path()
                )
                status_record = read_engine_status(status_file)
            proxy_state = snap["state"] if snap is not None else None
            release_pending = bool(snap.get("release_pending")) if snap is not None else False

            skip_probe = (
                release_pending
                or (
                    status_record is not None
                    and status_record["state"] in ("cold", "crashed", "restarting", "failed", "stopped")
                )
                or (status_record is None and proxy_state in (ENGINE_STATE_COLD, ENGINE_STATE_LOADING))
                or (
                    status_record is not None
                    and status_record["state"] == "running"
                    and proxy_state == ENGINE_STATE_LOADING
                )
            )

            engine_up = False
            model = snap.get("model") if snap is not None else None
            probe_error = None
            if not skip_probe:
                probe_timeout = (
                    state.health_probe_timeout_s
                    if state is not None
                    else (ENGINE_HEALTH_PROBE_TIMEOUT_S if status_record is not None else 10)
                )
                try:
                    models = self._engine("/v1/models", timeout=probe_timeout)
                    ids = [m.get("id") for m in models.get("data", [])]
                    model = ids[0] if ids else model
                    engine_up = True
                except Exception as error:
                    probe_error = str(error)

            code, body = map_engine_status(
                status_record=status_record,
                proxy_state=proxy_state,
                engine_up=engine_up,
                model=model,
                detail=snap.get("detail") if snap is not None else None,
                error=probe_error,
                release_pending=release_pending,
            )
            if snap is not None and code == 200:
                body.update({
                    "idle_timeout_s": snap.get("idle_timeout_s"),
                    "warmup_ttft_s": snap.get("warmup_ttft_s"),
                    "prefix_state": snap.get("prefix_state"),
                    "conversation_state": snap.get("conversation_state"),
                    "last_turn": snap.get("last_turn"),
                })
            self._json(code, body)
        elif path == "/api/models":
            catalogue = load_catalogue(self.models_json_path)
            active_model = None
            context_length = None
            engine_up = False
            try:
                models = self._engine("/v1/models", timeout=1.5)
                data = models.get("data") or []
                engine_up = True
                if data and isinstance(data[0], dict):
                    active_model = data[0].get("id")
                    ctx = data[0].get("context_length")
                    if isinstance(ctx, int) and ctx > 0:
                        context_length = ctx
            except Exception:
                pass
            state = self.engine_state
            body = {
                "models": catalogue,
                "active_model": active_model,
                "configured_path": read_configured_model_path(),
                "context_length": context_length,
                "engine_up": engine_up,
            }
            if state is not None:
                snap = state.snapshot()
                _, mapped = map_engine_status(
                    status_record=snap.get("status"),
                    proxy_state=snap["state"],
                    engine_up=engine_up,
                    model=active_model or snap.get("model"),
                    detail=snap.get("detail"),
                    release_pending=bool(snap.get("release_pending")),
                )
                body["engine_state"] = mapped.get("engine_state", snap["state"])
                body["engine_detail"] = mapped.get("detail", snap.get("detail"))
                body["warmup_ttft_s"] = snap.get("warmup_ttft_s")
                body["idle_timeout_s"] = snap.get("idle_timeout_s")
                body["last_turn"] = snap.get("last_turn")
                if snap.get("status") is not None:
                    for key in ("state", "recoverable", "exit_code", "crashes", "reason"):
                        if key in mapped:
                            body[key] = mapped[key]
            self._json(200, body)
        elif path == "/api/prefs":
            self._json(200, self.prefs.get())
        elif path == "/api/chats":
            self._json(200, {"chats": self.store.list_chats()})
        elif path.startswith("/api/chats/"):
            chat_id = self._parse_chat_id(path)
            try:
                chat = self.store.get(chat_id)
            except ValueError as error:
                self._json(400, {"error": str(error)})
                return
            if chat is None:
                self._json(404, {"error": "chat not found"})
                return
            self._json(200, chat)
        else:
            self._json(404, {"error": "not found"})

    def do_GET(self):
        path = urllib.parse.urlsplit(self.path).path
        if path == "/api" or path.startswith("/api/"):
            self._handle_api_get(path)
            return
        self._serve_static(path)

    def do_POST(self):
        path = urllib.parse.urlsplit(self.path).path
        if path == "/api/agent/decision":
            try:
                body = self._read_json_body()
            except ValueError as error:
                self._json(400, {"error": str(error)})
                return
            code, res = self.agent_coordinator.submit_decision(body.get("id"), body.get("decision"))
            self._json(code, res)
            return

        if path == "/api/agent/stop":
            try:
                body = self._read_json_body()
            except ValueError as error:
                self._json(400, {"error": str(error)})
                return
            stopped = self.agent_coordinator.stop_run(
                run_id=body.get("run_id"),
                chat_id=body.get("chat_id"),
            )
            self._json(200, {"stopped": stopped})
            return

        if path == "/api/prefs":
            try:
                body = self._read_json_body()
                updated = self.prefs.update(body)
            except ValueError as error:
                self._json(400, {"error": str(error)})
                return
            self._json(200, updated)
            return

        if path == "/api/chats":
            try:
                body = self._read_json_body()
                chat = self.store.create(
                    title=body.get("title"),
                    system=body.get("system"),
                    temperature=body.get("temperature"),
                    max_tokens=body.get("max_tokens"),
                    seed=body.get("seed"),
                    model=body.get("model"),
                )
            except ValueError as error:
                self._json(400, {"error": str(error)})
                return
            self._json(201, chat)
            return

        if path == "/api/agent/warm":
            state = self.engine_state
            started = bool(state and state.warm_prefix_async())
            self._json(202, {"warming": started})
            return

        if path == "/api/chat/stream":
            try:
                body = self._read_json_body()
                chat = self.store.prepare_turn(
                    chat_id=body.get("chat_id"),
                    prompt=body.get("prompt"),
                    system=body.get("system") if "system" in body else None,
                    temperature=body.get("temperature") if "temperature" in body else None,
                    max_tokens=body.get("max_tokens") if "max_tokens" in body else None,
                    seed=body.get("seed"),
                    seed_set="seed" in body,
                    model=body.get("model") if "model" in body else None,
                    regenerate=bool(body.get("regenerate")),
                    edit_index=body.get("edit_index") if "edit_index" in body else None,
                )
            except ValueError as error:
                self._json(400, {"error": str(error)})
                return
            if chat is None:
                self._json(404, {"error": "chat not found"})
                return
            if bool(body.get("agent")):
                self._stream_agent_loop(chat)
                return
            payload = {
                "model": chat.get("model") or DEFAULT_MODEL,
                "messages": self._build_upstream_messages(chat, agent_mode=False),
                "max_tokens": chat["max_tokens"],
                "temperature": chat["temperature"],
                "stream": True,
                "cache_prompt": True,
            }
            if chat.get("seed") is not None:
                payload["seed"] = chat["seed"]
            self._stream_engine(payload, chat_id=chat["id"])
            return

        if path == "/api/chat":
            try:
                body = self._read_json_body()
                prompt = (body.get("prompt") or "").strip()
                if not prompt:
                    self._json(400, {"error": "empty prompt"})
                    return
                msgs = []
                system = str(body.get("system") or "").strip()
                if system:
                    msgs.append({"role": "system", "content": system})
                msgs.append({"role": "user", "content": prompt})
                payload = {
                    "model": body.get("model") or DEFAULT_MODEL,
                    "messages": msgs,
                    "max_tokens": parse_max_tokens(body.get("max_tokens")),
                    "temperature": parse_temperature(body.get("temperature")),
                    "cache_prompt": True,
                }
                seed = parse_seed(body.get("seed"))
                if seed is not None:
                    payload["seed"] = seed
                if not self._engine_ready():
                    self._engine_unavailable()
                    return
                reply = self._engine("/v1/chat/completions", payload)
                choice = (reply.get("choices") or [{}])[0]
                answer = (choice.get("message") or {}).get("content", "")
                usage = reply.get("usage") or {}
                self._json(200, {
                    "answer": answer,
                    "completion_tokens": usage.get("completion_tokens"),
                    "tokens_per_sec": reply.get("tokens_per_sec") or usage.get("tok_per_sec"),
                })
            except ValueError as error:
                self._json(400, {"error": str(error)})
            except urllib.error.HTTPError as error:
                self._json(502, {
                    "error": "engine HTTP %s" % error.code,
                    "detail": error.read()[:400].decode(errors="replace"),
                })
            except Exception as error:
                self._json(502, {"error": str(error)})
            return

        self._json(404, {"error": "not found"})

    def do_PATCH(self):
        path = urllib.parse.urlsplit(self.path).path
        if path == "/api/prefs":
            try:
                body = self._read_json_body()
                updated = self.prefs.update(body)
            except ValueError as error:
                self._json(400, {"error": str(error)})
                return
            self._json(200, updated)
            return
        if not path.startswith("/api/chats/"):
            self._json(404, {"error": "not found"})
            return
        chat_id = self._parse_chat_id(path)
        try:
            body = self._read_json_body()
            chat = self.store.update(chat_id, body)
        except ValueError as error:
            self._json(400, {"error": str(error)})
            return
        if chat is None:
            self._json(404, {"error": "chat not found"})
            return
        self._json(200, chat)

    def do_DELETE(self):
        path = urllib.parse.urlsplit(self.path).path
        if not path.startswith("/api/chats/"):
            self._json(404, {"error": "not found"})
            return
        chat_id = self._parse_chat_id(path)
        self.agent_coordinator.stop_run(chat_id=chat_id)
        try:
            deleted = self.store.delete(chat_id)
        except ValueError as error:
            self._json(400, {"error": str(error)})
            return
        if not deleted:
            self._json(404, {"error": "chat not found"})
            return
        if self.engine_state is not None:
            self.engine_state.drop_conversation()
        self._json(200, {"deleted": chat_id})


def prune_startup_temps(store=None, prefs=None):
    """Prune stale `.tmp-*` files left behind by interrupted writes in chat and prefs dirs."""
    active_store = store if store is not None else Handler.store
    active_prefs = prefs if prefs is not None else Handler.prefs
    pruned_chats = active_store.prune_stale_temps()
    pruned_prefs = active_prefs.prune_stale_temps()
    total = len(pruned_chats) + len(pruned_prefs)
    if total:
        print("demo: pruned %d stale .tmp-* file(s) at startup" % total, flush=True)
    return {"chats": pruned_chats, "prefs": pruned_prefs}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--host", default="127.0.0.1")
    ap.add_argument("--port", type=int, default=8081)
    ap.add_argument("--unix-socket", default="", help="also serve the UI on this AF_UNIX path")
    ap.add_argument("--engine", default="http://127.0.0.1:8080")
    ap.add_argument(
        "--engine-control",
        default="",
        help="directory where omdroid-ai.sh and this proxy hand engine start/stop requests to each other",
    )
    ap.add_argument(
        "--engine-idle-timeout",
        type=float,
        default=ENGINE_IDLE_TIMEOUT_S,
        help="seconds without a chat before the engine is released to give its memory back (0: keep it)",
    )
    ap.add_argument("--no-engine-warmup", action="store_true", help="do not prefill the system prefix at startup")
    ap.add_argument(
        "--engine-kv-dir",
        default="",
        help="the engine's --slot-save-path: the system prefix's KV state is saved there once and loaded on later starts",
    )
    ap.add_argument(
        "--engine-kv-key",
        default="",
        help="what a saved state belongs to (model files, engine binary, launch), as omdroid-ai.sh computed it",
    )
    ap.add_argument(
        "--engine-conversation-idle",
        type=float,
        default=ENGINE_CONVERSATION_IDLE_S,
        help="seconds of quiet after a turn before the idle conversation's KV state is saved (0: never)",
    )
    args = ap.parse_args()
    prune_startup_temps(Handler.store, Handler.prefs)
    Handler.engine = args.engine if engine_unix_path(args.engine) is not None else args.engine.rstrip("/")
    if args.engine_control:
        state = EngineState(
            Handler.engine,
            args.engine_control,
            idle_timeout_s=args.engine_idle_timeout,
            kv_dir=args.engine_kv_dir,
            kv_key=args.engine_kv_key,
            conversation_idle_s=args.engine_conversation_idle,
        )
        Handler.engine_state = state
        print(
            "demo: engine control %s, idle release %gs" % (args.engine_control, args.engine_idle_timeout),
            flush=True,
        )
        state.start(warmup=not args.no_engine_warmup)
    srv = ThreadingHTTPServer((args.host, args.port), Handler)
    print("demo: serving on http://%s:%d (engine %s)" % (args.host, args.port, Handler.engine), flush=True)
    unix_srv = None
    if args.unix_socket:
        if os.path.exists(args.unix_socket):
            os.unlink(args.unix_socket)
        unix_srv = ThreadingUnixHTTPServer(args.unix_socket, Handler)
        threading.Thread(target=unix_srv.serve_forever, daemon=True).start()
        print("demo: also serving on unix:%s" % args.unix_socket, flush=True)
    try:
        srv.serve_forever()
    finally:
        if unix_srv is not None:
            unix_srv.shutdown()
            unix_srv.server_close()
            try:
                os.unlink(args.unix_socket)
            except OSError:
                pass


if __name__ == "__main__":
    main()
