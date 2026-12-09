#!/bin/bash
# Host-runnable test for the headless TensorFold guest entry point and its assets.
# No device, no Android, no GPU: builds a scratch sandbox with stub vulkan_tf and
# python3 binaries and fake model directories, then checks every contract rule.
#
# usage: ai-mode-test.sh
# Exit status 0 when every check passes.
set -u
# Importing qwen-demo-server.py must not leave __pycache__ inside the overlay tree
# that the packager copies into the guest image.
export PYTHONDONTWRITEBYTECODE=1

here="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$here/../../.." && pwd)"
ai_dir="$root/rootfs/overlay/etc/phoshdroid/ai"
script="$ai_dir/omdroid-ai.sh"
proxy_copy="$ai_dir/qwen-demo-server.py"
proxy_orig="$root/docs/omarchy/tech-demos/qwen/qwen-demo-server.py"
models_json="$ai_dir/models.json"
packager="$root/rootfs/package-omarchy-rootfs.sh"
host_python="$(command -v python3)"
fail=0

say() { printf '%s %s\n' "$1" "$2"; }
pass() { say PASS "$1"; }
bad() { say FAIL "$1"; fail=1; }

# 1. bash -n on the script.
if [ -x "$script" ] && bash -n "$script"; then
    pass "1. bash -n passes on executable omdroid-ai.sh"
else
    bad "1. bash -n or executable check failed for $script"
    echo "VERDICT: FAIL"
    exit 1
fi

# 2. No reference to desktop compositor or shell components.
forbidden="$(grep -inE 'cage|hyprland|quickshell|fit-x11|omarchy-watch|omarchy-plugin-index|plugin[- ]index|watcher' "$script" || true)"
if [ -z "$forbidden" ]; then
    pass "2. no reference to cage, Hyprland, Quickshell, fit-x11, omarchy-watch, watcher, or plugin index"
else
    bad "2. forbidden desktop reference found in omdroid-ai.sh: $forbidden"
fi

work="$(mktemp -d "${TMPDIR:-/tmp}/ai-mode-test.XXXXXX")" || exit 1
cleanup() {
    # Reap any leftover stub proxy if a test exited unexpectedly.
    for pf in "$work"/*/rec/proxy.pid; do
        [ -f "$pf" ] || continue
        pid="$(cat "$pf" 2>/dev/null || true)"
        [ -n "$pid" ] && kill "$pid" 2>/dev/null || true
    done
    rm -rf "$work"
}
trap cleanup EXIT

make_sandbox() {
    # Usage: make_sandbox <case_name> <with_engine:0|1>
    local name="$1" with_engine="$2"
    local base="$work/$name"
    local home="$base/home"
    local rec="$base/rec"
    mkdir -p "$home/.local/bin" "$home/.config/omdroid" "$home/models" "$rec"

    # The stub is resident only while it is running the chat proxy - the one long-lived process the
    # harness checks are about. Any other python3 call returns at once, as a real interpreter does:
    # the session probes `python3 -m pip --version` before it starts the proxy, and letting that
    # probe inherit the proxy's 60 s sleep made every case take a minute, so the four happy-path
    # cases overran the runner's 180 s timeout inside check 6 and the ai-mode harness timed out
    # before it reached the proxy, model-selection and demo-server checks at all.
    cat > "$home/.local/bin/python3" <<'EOF'
#!/bin/bash
# Module probes are short commands, not long-lived proxy processes.
if [ "${1-}" = "-m" ]; then
    printf '%s\n' "$*" >> "$TEST_RECORD/python-module.calls"
    case "${2-}" in
        pip) [ ! -e "$TEST_RECORD/pip-missing" ]; exit $? ;;
        venv)
            [ ! -e "$TEST_RECORD/ensurepip-fails" ] || exit 1
            mkdir -p "$3/bin"
            cp "$0" "$3/bin/python3"
            rm -f "$TEST_RECORD/pip-missing"
            exit 0
            ;;
        *) exit 2 ;;
    esac
fi
printf '%s %s\n' "$$" "$*" >> "$TEST_RECORD/proxy.calls"
case "$*" in
    *qwen-demo-server.py*)
        printf '%s\n' "$$" > "$TEST_RECORD/proxy.pid"
        printf 'proxy-stub: listening on 8081\n'
        exec sleep 60
        ;;
esac
printf 'python-stub: %s\n' "$*"
exit 0
EOF
    chmod 755 "$home/.local/bin/python3"

    if [ "$with_engine" = "1" ]; then
        cat > "$home/.local/bin/vulkan_tf" <<'EOF'
#!/bin/bash
# Wait briefly so the background proxy stub finishes writing its startup record.
tries=0
while [ ! -s "$TEST_RECORD/proxy.pid" ] && [ "$tries" -lt 50 ]; do
    sleep 0.02
    tries=$((tries + 1))
done
printf '%s\n' "$@" > "$TEST_RECORD/engine.args"
{
    printf 'VK_ICD_FILENAMES=%s\n' "${VK_ICD_FILENAMES-}"
    printf 'VULKAN_TF_PREFILL_CHUNK=%s\n' "${VULKAN_TF_PREFILL_CHUNK-}"
    printf 'VULKAN_TF_NO_VISION=%s\n' "${VULKAN_TF_NO_VISION-}"
    printf 'VULKAN_TF_NO_PACK=%s\n' "${VULKAN_TF_NO_PACK-}"
    printf 'PATH=%s\n' "${PATH-}"
} > "$TEST_RECORD/engine.env"
printf 'engine-stub: serving ready\n'
exit 0
EOF
        chmod 755 "$home/.local/bin/vulkan_tf"
    fi
}

run_case() {
    # Usage: run_case <case_name>
    local name="$1"
    local base="$work/$name"
    env -i \
        HOME="$base/home" \
        PATH="/usr/bin:/bin" \
        PYTHONDONTWRITEBYTECODE=1 \
        TEST_RECORD="$base/rec" \
        bash "$script" > "$base/stdout" 2> "$base/stderr"
}

# 3. Missing model directory: explicit choice and absent-config default both fail cleanly.
make_sandbox "missing-explicit" 1
printf 'NoSuchModel-4bit\n' > "$work/missing-explicit/home/.config/omdroid/ai-model"
run_case "missing-explicit"
rc_me=$?
err_me="$(cat "$work/missing-explicit/stderr")"
lines_me="$(wc -l < "$work/missing-explicit/stderr")"

make_sandbox "missing-default" 1
run_case "missing-default"
rc_md=$?
err_md="$(cat "$work/missing-default/stderr")"
lines_md="$(wc -l < "$work/missing-default/stderr")"

if [ "$rc_me" -ne 0 ] && [ "$lines_me" -eq 1 ] && [ ! -s "$work/missing-explicit/stdout" ] &&
   printf '%s\n' "$err_me" | grep -qF "$work/missing-explicit/home/models/NoSuchModel-4bit" &&
   [ ! -e "$work/missing-explicit/rec/proxy.calls" ] && [ ! -e "$work/missing-explicit/rec/engine.args" ] &&
   [ "$rc_md" -ne 0 ] && [ "$lines_md" -eq 1 ] && [ ! -s "$work/missing-default/stdout" ] &&
   printf '%s\n' "$err_md" | grep -qF "$work/missing-default/home/models/Qwen3.5-9B-MLX-4bit" &&
   [ ! -e "$work/missing-default/rec/proxy.calls" ] && [ ! -e "$work/missing-default/rec/engine.args" ]; then
    pass "3. missing model directory exits non-zero with one readable line naming the expected path"
else
    bad "3. missing model check failed (explicit rc=$rc_me lines=$lines_me err=[$err_me]; default rc=$rc_md lines=$lines_md err=[$err_md])"
fi

# 4. Missing engine binary: exits non-zero with a readable message naming all three search paths.
make_sandbox "missing-engine" 0
mkdir -p "$work/missing-engine/home/models/Qwen3.5-9B-MLX-4bit"
run_case "missing-engine"
rc_eng=$?
err_eng="$(cat "$work/missing-engine/stderr")"
lines_eng="$(wc -l < "$work/missing-engine/stderr")"

if [ "$rc_eng" -ne 0 ] && [ "$lines_eng" -eq 1 ] && [ ! -s "$work/missing-engine/stdout" ] &&
   printf '%s\n' "$err_eng" | grep -qF "vulkan_tf" &&
   printf '%s\n' "$err_eng" | grep -qF "/etc/phoshdroid/ai/bin, $work/missing-engine/home/.local/bin and /usr/local/bin" &&
   [ ! -e "$work/missing-engine/rec/proxy.calls" ]; then
    pass "4. missing engine binary exits non-zero with one readable line naming /etc/phoshdroid/ai/bin first and all three search paths"
else
    bad "4. missing engine check failed (rc=$rc_eng lines=$lines_eng err=[$err_eng])"
fi

# 5. Happy path: engine args, Vulkan/TensorFold env vars, PATH, and ai.log tee.
make_sandbox "happy" 1
mkdir -p "$work/happy/home/models/Qwen3.5-9B-MLX-4bit"
run_case "happy"
rc_happy=$?
happy_home="$work/happy/home"
happy_rec="$work/happy/rec"
expected_args="$(printf '%s\n' serve "$happy_home/models/Qwen3.5-9B-MLX-4bit" --no-pack --max-context 2048 --host 127.0.0.1 --port 8080)"
actual_args="$(cat "$happy_rec/engine.args" 2>/dev/null || true)"
env_vk="$(grep '^VK_ICD_FILENAMES=' "$happy_rec/engine.env" 2>/dev/null || true)"
env_chunk="$(grep '^VULKAN_TF_PREFILL_CHUNK=' "$happy_rec/engine.env" 2>/dev/null || true)"
env_vision="$(grep '^VULKAN_TF_NO_VISION=' "$happy_rec/engine.env" 2>/dev/null || true)"
env_pack="$(grep '^VULKAN_TF_NO_PACK=' "$happy_rec/engine.env" 2>/dev/null || true)"
env_path="$(grep '^PATH=' "$happy_rec/engine.env" 2>/dev/null || true)"
ai_log="$happy_home/.local/state/omdroid/ai.log"

if [ "$rc_happy" -eq 0 ] &&
   [ "$actual_args" = "$expected_args" ] &&
   [ "$env_vk" = "VK_ICD_FILENAMES=/opt/omarchy-android/mesa/freedreno_icd.json" ] &&
   [ "$env_chunk" = "VULKAN_TF_PREFILL_CHUNK=8" ] &&
   [ "$env_vision" = "VULKAN_TF_NO_VISION=1" ] &&
   [ "$env_pack" = "VULKAN_TF_NO_PACK=1" ] &&
   printf '%s\n' "$env_path" | grep -qF "PATH=$happy_home/.local/share/omdroid/python/bin:/etc/phoshdroid/ai/bin:$happy_home/.local/bin:/usr/local/bin:" &&
   [ -f "$ai_log" ] && grep -qF "engine-stub: serving ready" "$ai_log" &&
   grep -qF "engine-stub: serving ready" "$work/happy/stdout"; then
    pass "5. happy path invokes vulkan_tf with model path, --port 8080, four Vulkan env vars, private Python then the engine directory on PATH, and tees ai.log"
else
    bad "5. happy path failed (rc=$rc_happy args=[$actual_args] env=[$env_vk|$env_chunk|$env_vision|$env_pack|$env_path] ai_log=$(cat "$ai_log" 2>/dev/null || echo missing))"
fi

# 6. Model choice file honoured; absent it, 9B wins when present, 2B when only 2B exists.
make_sandbox "choice-file" 1
mkdir -p "$work/choice-file/home/models/Qwen3.5-9B-MLX-4bit" \
         "$work/choice-file/home/models/Qwen3.5-2B-MLX-4bit"
printf 'Qwen3.5-2B-MLX-4bit\n' > "$work/choice-file/home/.config/omdroid/ai-model"
run_case "choice-file"
rc_cf=$?
model_cf="$(sed -n '2p' "$work/choice-file/rec/engine.args" 2>/dev/null || true)"

make_sandbox "default-9b" 1
mkdir -p "$work/default-9b/home/models/Qwen3.5-9B-MLX-4bit" \
         "$work/default-9b/home/models/Qwen3.5-2B-MLX-4bit"
run_case "default-9b"
rc_d9=$?
model_d9="$(sed -n '2p' "$work/default-9b/rec/engine.args" 2>/dev/null || true)"

make_sandbox "fallback-2b" 1
mkdir -p "$work/fallback-2b/home/models/Qwen3.5-2B-MLX-4bit"
run_case "fallback-2b"
rc_f2=$?
model_f2="$(sed -n '2p' "$work/fallback-2b/rec/engine.args" 2>/dev/null || true)"

if [ "$rc_cf" -eq 0 ] && [ "$model_cf" = "$work/choice-file/home/models/Qwen3.5-2B-MLX-4bit" ] &&
   [ "$rc_d9" -eq 0 ] && [ "$model_d9" = "$work/default-9b/home/models/Qwen3.5-9B-MLX-4bit" ] &&
   [ "$rc_f2" -eq 0 ] && [ "$model_f2" = "$work/fallback-2b/home/models/Qwen3.5-2B-MLX-4bit" ]; then
    pass "6. model choice file honoured; absent config picks 9B when present and 2B when only 2B exists"
else
    bad "6. model selection failed (choice rc=$rc_cf model=[$model_cf]; 9B rc=$rc_d9 model=[$model_d9]; 2B rc=$rc_f2 model=[$model_f2])"
fi

# 7. Proxy started exactly once, logged under ~/.local/state/omdroid/, and killed on exit.
# The record also captures the one-off `python3 -m pip --version` probe that bootstraps pip, so
# count proxy invocations rather than every python call: the invariant is one proxy process.
proxy_calls_file="$happy_rec/proxy.calls"
proxy_count=0
[ -f "$proxy_calls_file" ] && proxy_count="$(grep -c 'qwen-demo-server.py --port 8081' "$proxy_calls_file" || true)"
proxy_line="$(grep 'qwen-demo-server.py --port 8081' "$proxy_calls_file" 2>/dev/null | head -1 || true)"
proxy_pid="$(cat "$happy_rec/proxy.pid" 2>/dev/null || true)"
ui_log="$happy_home/.local/state/omdroid/ai-ui.log"
proxy_alive=0
if [ -n "$proxy_pid" ] && kill -0 "$proxy_pid" 2>/dev/null; then
    proxy_alive=1
fi

if [ "$proxy_count" -eq 1 ] &&
   printf '%s\n' "$proxy_line" | grep -qF "/etc/phoshdroid/ai/qwen-demo-server.py --port 8081 --engine http://127.0.0.1:8080" &&
   [ -f "$ui_log" ] && grep -qF "proxy-stub: listening on 8081" "$ui_log" &&
   [ "$proxy_alive" -eq 0 ]; then
    pass "7. proxy started once with expected args, logged under ~/.local/state/omdroid/ai-ui.log, and stopped on exit"
else
    bad "7. proxy check failed (count=$proxy_count line=[$proxy_line] ui_log=$(cat "$ui_log" 2>/dev/null || echo missing) alive=$proxy_alive)"
fi

# 8. No apostrophes inside comments in omdroid-ai.sh.
if "$host_python" - "$script" <<'PY'
import sys

path = sys.argv[1]
bad_lines = []
with open(path, "r", encoding="utf-8") as fh:
    for lineno, raw in enumerate(fh, 1):
        line = raw.rstrip("\n")
        in_single = False
        in_double = False
        escaped = False
        comment = None
        for i, ch in enumerate(line):
            if escaped:
                escaped = False
                continue
            if ch == "\\" and not in_single:
                escaped = True
                continue
            if ch == "'" and not in_double:
                in_single = not in_single
                continue
            if ch == '"' and not in_single:
                in_double = not in_double
                continue
            if ch == "#" and not in_single and not in_double:
                if i == 0 or line[i - 1].isspace():
                    comment = line[i:]
                    break
        if comment is not None and "'" in comment:
            bad_lines.append((lineno, comment))

if bad_lines:
    for lineno, text in bad_lines:
        print(f"line {lineno}: {text}", file=sys.stderr)
    sys.exit(1)
PY
then
    pass "8. omdroid-ai.sh contains no apostrophes inside comments"
else
    bad "8. apostrophe found inside a comment in omdroid-ai.sh"
fi

# 9. Shipped models.json matches catalogue schema and statuses.
if "$host_python" - "$models_json" <<'PY'
import json
import sys

with open(sys.argv[1], "r", encoding="utf-8") as fh:
    data = json.load(fh)

assert data.get("version") == 1, f"bad version: {data.get('version')}"
models = data.get("models")
assert isinstance(models, list) and len(models) == 3, f"unexpected models list: {models}"
required = {"id", "name", "arch", "weights_gib", "path", "status", "licence"}
by_path = {}
for m in models:
    assert required.issubset(m.keys()), f"missing keys in {m}"
    by_path[m["path"]] = m

assert by_path["Qwen3.5-2B-MLX-4bit"]["status"] == "expected"
assert by_path["Qwen3.5-9B-MLX-4bit"]["status"] == "verified-adreno840"
qwen4 = by_path["Qwen4-35B-A3B-UD-IQ2_XXS-GGUF"]
assert qwen4.get("backend") == "llamacpp" and qwen4["status"] == "untested", qwen4
assert all(m.get("backend", "tensorfold") == "tensorfold" for m in models if m is not qwen4)
# The engine window comes from this field and nowhere else: the proxy sends the whole history and
# llama-server enforces -c. It must leave room for history beyond one reply (max_tokens is 4096),
# or the first real conversation hits exceed_context_size_error.
context = qwen4.get("context")
assert isinstance(context, int) and context >= 8192, (
    "Qwen4 declares context %r; the window must hold at least two maximum replies (2 x 4096)" % (context,))
PY
then
    pass "9. models.json valid with Qwen3.5-2B (expected), Qwen3.5-9B (verified-adreno840) and Qwen4 GGUF (llamacpp, untested) with a catalogue context beyond two replies"
else
    bad "9. models.json schema or entries invalid"
fi

# 10. qwen-demo-server.py image copy differs from original only by its one-line header.
if "$host_python" - "$proxy_orig" "$proxy_copy" "$work/qwen-demo-server.pyc" <<'PY'
import py_compile
import sys

orig_path, copy_path, cfile_path = sys.argv[1], sys.argv[2], sys.argv[3]
py_compile.compile(copy_path, cfile=cfile_path, doraise=True)
orig = open(orig_path, "r", encoding="utf-8").readlines()
copy = open(copy_path, "r", encoding="utf-8").readlines()
assert len(copy) == len(orig) + 1, f"line count diff: orig={len(orig)} copy={len(copy)}"
assert copy[0] == orig[0], "shebang mismatch"
assert copy[1].startswith("#") and "docs/omarchy/tech-demos/qwen/qwen-demo-server.py" in copy[1], f"bad header: {copy[1]!r}"
assert copy[2:] == orig[1:], "body differs from original"
PY
then
    pass "10. qwen-demo-server.py compiles and matches original except for one-line header"
else
    bad "10. qwen-demo-server.py differs from original or failed syntax check"
fi

# 11. Packager syntax and ai/ install block verification in a scratch staging dir.
# The ai/ staging lives in install_ai_overlay (both variants call it), so run that
# function against a scratch staging dir and assert the tree and modes it leaves.
if bash -n "$packager"; then
    stage_out="$(
        OVERLAY_DIR="$root/rootfs/overlay"
        WORK="$work/packager"
        mkdir -p "$WORK/stage/etc/phoshdroid"
        block="$(awk '/^install_ai_overlay\(\) \{/ { on = 1 } on { print } on && /^\}$/ { exit }' "$packager")"
        [ -n "$block" ] || exit 1
        eval "$block"
        install_ai_overlay
    )"
    stage_ai="$work/packager/stage/etc/phoshdroid/ai"
    if [ -x "$stage_ai/omdroid-ai.sh" ] &&
       [ -x "$stage_ai/qwen-demo-server.py" ] &&
       [ -x "$stage_ai/bin/vulkan_tf" ] &&
       [ -f "$stage_ai/bin/README.md" ] &&
       [ -f "$stage_ai/models.json" ] &&
       printf '%s\n' "$stage_out" | grep -qF "Installed /etc/phoshdroid/ai:" &&
       printf '%s\n' "$stage_out" | grep -qF "omdroid-ai.sh"; then
        pass "11. package-omarchy-rootfs.sh passes bash -n and installs /etc/phoshdroid/ai with executable omdroid-ai.sh and bin/vulkan_tf"
    else
        bad "11. packager ai/ staging check failed (out=[$stage_out])"
    fi
else
    bad "11. bash -n failed on $packager"
fi

# 12. Bundled vulkan_tf binary is present, executable, >10 MB, and begins with ELF magic.
bundled_tf="$ai_dir/bin/vulkan_tf"
bundled_readme="$ai_dir/bin/README.md"
if "$host_python" - "$bundled_tf" "$bundled_readme" <<'PY'
import os
import sys

bin_path, readme_path = sys.argv[1], sys.argv[2]
assert os.path.isfile(bin_path), f"missing {bin_path}"
assert os.access(bin_path, os.X_OK), f"not executable: {bin_path}"
size = os.path.getsize(bin_path)
assert size > 10 * 1024 * 1024, f"too small: {size} bytes"
with open(bin_path, "rb") as fh:
    magic = fh.read(4)
assert magic == b"\x7fELF", f"bad magic: {magic!r}"
assert os.path.isfile(readme_path), f"missing {readme_path}"
readme = open(readme_path, "r", encoding="utf-8").read()
assert "Apache-2.0" in readme, "README missing Apache-2.0 provenance"
PY
then
    pass "12. bundled ai/bin/vulkan_tf is present, executable, >10 MB, ELF magic valid, with Apache-2.0 README"
else
    bad "12. bundled ai/bin/vulkan_tf binary or README check failed"
fi

# 13. Page JavaScript (as Python renders it) parses under node --check.
# The page lives inside a Python triple-quoted string, so a JS escape is parsed by Python
# first. Validate the page Python actually renders, not the raw source file.
if command -v node >/dev/null 2>&1; then
    RENDERED="$work/rendered-page.js"
    if "$host_python" - "$proxy_copy" "$RENDERED" <<'PY'
import importlib.util, re, sys
spec = importlib.util.spec_from_file_location("qds", sys.argv[1])
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)
match = re.search(r"<script>([\s\S]*?)</script>", module.PAGE)
if not match:
    sys.exit("no <script> in the page")
open(sys.argv[2], "w", encoding="utf-8").write(match.group(1))
PY
    then
        if node --check "$RENDERED" >/dev/null 2>&1; then
            pass "13. page JavaScript (as Python renders it) parses"
        else
            bad "13. page JavaScript fails to parse as rendered - check JS escapes inside the Python string"
        fi
    else
        bad "13. could not render the page from qwen-demo-server.py"
    fi
else
    echo "SKIP 13. page JavaScript parse check (node not installed)"
fi

# 14. Rendered page has zero login/password/token UI and zero innerHTML usage.
if "$host_python" - "$proxy_copy" <<'PY'
import importlib.util, re, sys

path = sys.argv[1]
src = open(path, "r", encoding="utf-8").read()
assert "@import" not in src, "external @import found in server source"

spec = importlib.util.spec_from_file_location("qds", path)
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)
page = module.PAGE

# The served page must load nothing remote. The system prompt may name an endpoint it tells the
# agent to curl - that is the agent using the network, not the page pulling a resource - so the URL
# rule applies to everything except the prompt's own source span. Slice by markers rather than
# replacing the evaluated string: in the source the prompt holds "\n" escapes, so a literal
# replacement never matches.
assert "https://" not in page, "remote https URL found in the served page"
start = src.find("AGENT_SYSTEM_PROMPT = (")
if start >= 0:
    end = src.find("\n)\n", start)
    end = len(src) if end < 0 else end
    outside = src[:start] + src[end:]
else:
    outside = src
bad = [line for line in outside.splitlines() if "https://" in line]
assert not bad, f"remote https URL found outside the prompt: {bad[:2]}"

forbidden = [
    ("password", r"password"),
    ("login", r"login"),
    ("sign in", r"sign\s+in"),
    ("auth token", r"auth\s+token"),
    ("api key", r"api\s+key"),
    ("innerHTML", r"innerHTML"),
]
for label, pat in forbidden:
    m = re.search(pat, page, re.IGNORECASE)
    assert m is None, f"forbidden UI token {label!r} matched {m.group(0)!r}"
PY
then
    pass "14. rendered page contains no login/password/auth-token/api-key UI or innerHTML"
else
    bad "14. rendered page failed no-auth / safe-DOM check"
fi

# 15. Chat-store round trip and offline HTTP CRUD with HOME in a temp dir and no engine.
if HOME="$work/store-home" "$host_python" - "$proxy_copy" "$models_json" <<'PY'
import importlib.util, json, os, socket, sys, threading, urllib.error, urllib.request
from http.server import ThreadingHTTPServer

proxy_path, models_path = sys.argv[1], sys.argv[2]
home = os.environ["HOME"]
os.makedirs(os.path.join(home, "models", "Qwen3.5-9B-MLX-4bit"), exist_ok=True)

spec = importlib.util.spec_from_file_location("qds_store", proxy_path)
mod = importlib.util.module_from_spec(spec)
spec.loader.exec_module(mod)

store = mod.ChatStore()
expected_dir = os.path.join(home, ".local", "share", "tensorfold", "chats")
assert store.root == expected_dir, f"unexpected store root: {store.root}"

# Direct store round trip: create, list, append (user, assistant, tool), update, delete.
c1 = store.create(title="First chat")
c2 = store.create(title="Second chat", system="be brief", temperature=0.4, max_tokens=128, seed=7)
assert os.path.isfile(os.path.join(expected_dir, c1["id"] + ".json"))
assert os.path.isfile(os.path.join(expected_dir, c2["id"] + ".json"))
assert not any(n.startswith(".tmp-") for n in os.listdir(expected_dir)), "leftover temp file"

listed = store.list_chats()
assert len(listed) == 2 and {x["id"] for x in listed} == {c1["id"], c2["id"]}
for entry in listed:
    assert {"id", "title", "updated"}.issubset(entry.keys())

store.append_message(c1["id"], "user", "hello", auto_title=False)
store.append_message(c1["id"], "assistant", "hi there", truncated=False, stats={"tokens": 2})
for st in ("ok", "error", "denied", "stopped"):
    store.append_message(c1["id"], "tool", command="uname -a", output="Linux", status=st)

try:
    store.append_message(c1["id"], "tool", command="bad", output="", status="unknown")
    raise AssertionError("expected ValueError for invalid tool status")
except ValueError:
    pass

# Fresh store instance must see persisted JSON with message types intact.
reloaded = mod.ChatStore().get(c1["id"])
assert reloaded["title"] == "First chat"
assert len(reloaded["messages"]) == 6
assert reloaded["messages"][0]["type"] == "user"
assert reloaded["messages"][1]["type"] == "assistant"
assert reloaded["messages"][2]["type"] == "tool"
assert reloaded["messages"][2]["command"] == "uname -a"
assert reloaded["messages"][2]["output"] == "Linux"
assert [m["status"] for m in reloaded["messages"][2:]] == ["ok", "error", "denied", "stopped"]

# Path traversal IDs rejected.
for bad_id in ("../escape", "a/b", ".hidden", ""):
    try:
        store.get(bad_id)
        raise AssertionError(f"expected ValueError for {bad_id!r}")
    except ValueError:
        pass

assert store.delete(c2["id"]) is True
assert not os.path.exists(os.path.join(expected_dir, c2["id"] + ".json"))
assert len(store.list_chats()) == 1

# Find an unused closed port so the engine is guaranteed offline.
s = socket.socket()
s.bind(("127.0.0.1", 0))
closed_port = s.getsockname()[1]
s.close()

class OfflineHandler(mod.Handler):
    engine = f"http://127.0.0.1:{closed_port}"
    store = mod.ChatStore()
    models_json_path = models_path

    def log_message(self, fmt, *args):
        pass

srv = ThreadingHTTPServer(("127.0.0.1", 0), OfflineHandler)
port = srv.server_address[1]
t = threading.Thread(target=srv.serve_forever, daemon=True)
t.start()

def req(method, path, payload=None):
    data = json.dumps(payload).encode("utf-8") if payload is not None else None
    headers = {"content-type": "application/json"} if data is not None else {}
    r = urllib.request.Request(f"http://127.0.0.1:{port}{path}", data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(r, timeout=5) as resp:
            return resp.status, json.loads(resp.read().decode("utf-8"))
    except urllib.error.HTTPError as e:
        return e.code, json.loads(e.read().decode("utf-8"))

try:
    code, st = req("GET", "/api/status")
    assert code == 503 and "error" in st

    code, models_res = req("GET", "/api/models")
    assert code == 200 and models_res["engine_up"] is False
    by_id = {m["id"]: m for m in models_res["models"]}
    assert by_id["qwen35-9b-mlx4"]["installed"] is True
    assert by_id["qwen35-2b-mlx4"]["installed"] is False

    code, created = req("POST", "/api/chats", {"title": "Offline chat", "temperature": 0.3, "max_tokens": 512})
    assert code == 201 and created["title"] == "Offline chat" and created["max_tokens"] == 512

    code, chat_list = req("GET", "/api/chats")
    assert code == 200 and len(chat_list["chats"]) == 2

    code, patched = req("PATCH", f"/api/chats/{created['id']}", {"title": "Renamed offline", "system": "sys prompt"})
    assert code == 200 and patched["title"] == "Renamed offline" and patched["system"] == "sys prompt"

    code, fetched = req("GET", f"/api/chats/{created['id']}")
    assert code == 200 and fetched["title"] == "Renamed offline" and fetched["system"] == "sys prompt"

    code, deleted = req("DELETE", f"/api/chats/{created['id']}")
    assert code == 200 and deleted["deleted"] == created["id"]

    code, missing = req("GET", f"/api/chats/{created['id']}")
    assert code == 404

    # Confirm no shell execution endpoint exists.
    for exec_path in ("/api/exec", "/api/run", "/api/tool", "/api/shell"):
        code, _ = req("POST", exec_path, {"command": "echo hi"})
        assert code == 404, f"unexpected endpoint {exec_path} returned {code}"
finally:
    srv.shutdown()
    srv.server_close()
PY
then
    pass "15. chat-store round trip and offline HTTP CRUD pass with HOME in temp dir"
else
    bad "15. chat-store round trip or offline HTTP CRUD check failed"
fi

# 16. Functional streaming, persistence, edit/regenerate, and abort-truncation test against stub engine.
if HOME="$work/stream-home" "$host_python" - "$proxy_copy" "$models_json" <<'PY'
import http.client, importlib.util, json, os, sys, threading, time, urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

proxy_path, models_path = sys.argv[1], sys.argv[2]
home = os.environ["HOME"]
os.makedirs(os.path.join(home, "models", "Qwen3.5-9B-MLX-4bit"), exist_ok=True)

spec = importlib.util.spec_from_file_location("qds_stream", proxy_path)
mod = importlib.util.module_from_spec(spec)
spec.loader.exec_module(mod)

recorded_requests = []

class StubEngine(BaseHTTPRequestHandler):
    def log_message(self, fmt, *args):
        pass

    def do_GET(self):
        if self.path == "/v1/models":
            body = json.dumps({
                "object": "list",
                "data": [{"id": "stub-qwen", "context_length": 2048}],
            }).encode("utf-8")
            self.send_response(200)
            self.send_header("content-type", "application/json")
            self.send_header("content-length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
        else:
            self.send_response(404)
            self.end_headers()

    def do_POST(self):
        if self.path != "/v1/chat/completions":
            self.send_response(404)
            self.end_headers()
            return
        length = int(self.headers.get("content-length") or 0)
        req_body = json.loads(self.rfile.read(length).decode("utf-8"))
        recorded_requests.append(req_body)

        if not req_body.get("stream"):
            reply = {
                "id": "stub",
                "choices": [{"index": 0, "message": {"role": "assistant", "content": "sync answer"}}],
                "usage": {"completion_tokens": 2},
                "tokens_per_sec": 12.5,
            }
            body = json.dumps(reply).encode("utf-8")
            self.send_response(200)
            self.send_header("content-type", "application/json")
            self.send_header("content-length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            return

        last_user = ""
        for m in reversed(req_body.get("messages") or []):
            if m.get("role") == "user":
                last_user = m.get("content") or ""
                break

        if last_user == "long-stream":
            pieces = [f"part{i} " for i in range(1, 13)]
            delay = 0.06
        elif last_user == "edited first":
            pieces = ["edited ", "reply"]
            delay = 0.02
        else:
            pieces = ["Hel", "lo ", "from ", "stub", "!"]
            delay = 0.05

        self.send_response(200)
        self.send_header("content-type", "text/event-stream; charset=utf-8")
        self.send_header("connection", "close")
        self.end_headers()
        try:
            for idx, piece in enumerate(pieces):
                if idx > 0:
                    time.sleep(delay)
                frame = json.dumps({"choices": [{"delta": {"content": piece}}]})
                self.wfile.write(("data: " + frame + "\n\n").encode("utf-8"))
                self.wfile.flush()
            self.wfile.write(b"data: [DONE]\n\n")
            self.wfile.flush()
        except (BrokenPipeError, ConnectionResetError, OSError):
            pass

stub_srv = ThreadingHTTPServer(("127.0.0.1", 0), StubEngine)
stub_port = stub_srv.server_address[1]
threading.Thread(target=stub_srv.serve_forever, daemon=True).start()

class TestProxyHandler(mod.Handler):
    engine = f"http://127.0.0.1:{stub_port}"
    store = mod.ChatStore()
    models_json_path = models_path

    def log_message(self, fmt, *args):
        pass

proxy_srv = ThreadingHTTPServer(("127.0.0.1", 0), TestProxyHandler)
proxy_port = proxy_srv.server_address[1]
threading.Thread(target=proxy_srv.serve_forever, daemon=True).start()

def get_json(path):
    with urllib.request.urlopen(f"http://127.0.0.1:{proxy_port}{path}", timeout=5) as r:
        return r.status, json.loads(r.read().decode("utf-8"))

def post_json(path, payload):
    data = json.dumps(payload).encode("utf-8")
    r = urllib.request.Request(
        f"http://127.0.0.1:{proxy_port}{path}",
        data=data,
        headers={"content-type": "application/json"},
        method="POST",
    )
    with urllib.request.urlopen(r, timeout=5) as resp:
        return resp.status, json.loads(resp.read().decode("utf-8"))

try:
    # 1. /api/status shape unchanged
    code, status = get_json("/api/status")
    assert code == 200 and status == {"model": "stub-qwen"}, f"bad status: {status}"

    # 2. /api/models reports context_length from running engine
    code, models_info = get_json("/api/models")
    assert code == 200 and models_info["engine_up"] is True and models_info["context_length"] == 2048

    # 3. Non-streaming /api/chat still works
    code, sync_res = post_json("/api/chat", {"prompt": "ping"})
    assert code == 200 and sync_res["answer"] == "sync answer"
    assert sync_res["completion_tokens"] == 2 and sync_res["tokens_per_sec"] == 12.5

    # 4. Streaming arrives incrementally and persists chat + assistant message + params
    conn = http.client.HTTPConnection("127.0.0.1", proxy_port, timeout=10)
    stream_body = json.dumps({
        "prompt": "say hello",
        "system": "You are concise.",
        "temperature": 0.7,
        "max_tokens": 128,
        "seed": 42,
        "model": "qwen35-9b-mlx4",
    })
    conn.request("POST", "/api/chat/stream", body=stream_body, headers={"content-type": "application/json"})
    resp = conn.getresponse()
    assert resp.status == 200
    chat_id = resp.getheader("x-chat-id")
    assert chat_id, "missing x-chat-id header"

    arrived_times = []
    chunks = []
    while True:
        raw = resp.fp.readline()
        if not raw:
            break
        line = raw.decode("utf-8").strip()
        if not line.startswith("data: "):
            continue
        data = line[6:].strip()
        if data == "[DONE]":
            break
        parsed = json.loads(data)
        piece = parsed["choices"][0]["delta"].get("content", "")
        if piece:
            arrived_times.append(time.monotonic())
            chunks.append(piece)
    conn.close()

    assert "".join(chunks) == "Hello from stub!", f"unexpected stream: {chunks}"
    assert len(arrived_times) == 5
    span = arrived_times[-1] - arrived_times[0]
    assert span >= 0.14, f"stream looked buffered, total span only {span:.3f}s"

    # Verify engine received system prompt, params, seed, and model
    last_req = recorded_requests[-1]
    assert last_req["model"] == "qwen35-9b-mlx4"
    assert last_req["temperature"] == 0.7
    assert last_req["max_tokens"] == 128
    assert last_req["seed"] == 42
    assert last_req["messages"][0] == {"role": "system", "content": "You are concise."}
    assert last_req["messages"][1] == {"role": "user", "content": "say hello"}

    # Verify persisted chat JSON on disk
    chat_file = os.path.join(home, ".local", "share", "tensorfold", "chats", chat_id + ".json")
    assert os.path.isfile(chat_file), "chat file not created"
    code, chat_obj = get_json(f"/api/chats/{chat_id}")
    assert code == 200
    assert len(chat_obj["messages"]) == 2
    assert chat_obj["messages"][0]["type"] == "user" and chat_obj["messages"][0]["content"] == "say hello"
    assert chat_obj["messages"][1]["type"] == "assistant"
    assert chat_obj["messages"][1]["content"] == "Hello from stub!"
    assert chat_obj["messages"][1]["truncated"] is False
    assert chat_obj["messages"][1]["stats"]["tokens"] == 5

    # 5. Regenerate replaces the last assistant message rather than duplicating user turn
    conn = http.client.HTTPConnection("127.0.0.1", proxy_port, timeout=10)
    conn.request("POST", "/api/chat/stream", body=json.dumps({"chat_id": chat_id, "regenerate": True}),
                 headers={"content-type": "application/json"})
    resp = conn.getresponse()
    assert resp.status == 200
    resp.read()
    conn.close()
    _, after_regen = get_json(f"/api/chats/{chat_id}")
    assert len(after_regen["messages"]) == 2

    # 6. Edit-and-resend truncates from edit_index onward
    conn = http.client.HTTPConnection("127.0.0.1", proxy_port, timeout=10)
    conn.request("POST", "/api/chat/stream", body=json.dumps({"chat_id": chat_id, "prompt": "edited first", "edit_index": 0}),
                 headers={"content-type": "application/json"})
    resp = conn.getresponse()
    assert resp.status == 200
    resp.read()
    conn.close()
    _, after_edit = get_json(f"/api/chats/{chat_id}")
    assert len(after_edit["messages"]) == 2
    assert after_edit["messages"][0]["content"] == "edited first"
    assert after_edit["messages"][1]["content"] == "edited reply"

    # 7. Client abort mid-stream persists partial answer marked truncated=True
    _, abort_chat = post_json("/api/chats", {"title": "Abort test"})
    abort_id = abort_chat["id"]
    conn = http.client.HTTPConnection("127.0.0.1", proxy_port, timeout=10)
    conn.request("POST", "/api/chat/stream", body=json.dumps({"chat_id": abort_id, "prompt": "long-stream"}),
                 headers={"content-type": "application/json"})
    resp = conn.getresponse()
    assert resp.status == 200
    got_pieces = []
    while len(got_pieces) < 3:
        raw = resp.fp.readline()
        if not raw:
            break
        line = raw.decode("utf-8").strip()
        if line.startswith("data: "):
            parsed = json.loads(line[6:].strip())
            piece = parsed["choices"][0]["delta"].get("content", "")
            if piece:
                got_pieces.append(piece)
    # Abort by closing both response and connection so the OS TCP socket actually closes.
    resp.close()
    conn.close()
    assert len(got_pieces) == 3

    # Wait briefly for proxy thread to observe disconnect and flush truncated record.
    persisted = None
    deadline = time.monotonic() + 3.0
    while time.monotonic() < deadline:
        _, cur = get_json(f"/api/chats/{abort_id}")
        if len(cur["messages"]) >= 2:
            persisted = cur
            break
        time.sleep(0.05)

    assert persisted is not None, "aborted partial assistant reply was not persisted"
    assert persisted["messages"][0]["type"] == "user"
    asst = persisted["messages"][1]
    assert asst["type"] == "assistant"
    assert asst["truncated"] is True, f"expected truncated=True, got {asst}"
    full_12 = "".join(f"part{i} " for i in range(1, 13))
    assert asst["content"].startswith("part1 part2 part3 "), f"partial answer lost chunks: {asst['content']!r}"
    assert len(asst["content"]) < len(full_12), f"expected partial answer, got full text: {asst['content']!r}"
finally:
    proxy_srv.shutdown()
    proxy_srv.server_close()
    stub_srv.shutdown()
    stub_srv.server_close()
PY
then
    pass "16. functional stream test proves incremental SSE, persistence, edit/regenerate, and truncated abort capture"
else
    bad "16. functional streaming and persistence test failed"
fi

# 17. Rendered markdown renderer handles markdown features safely without HTML injection.
if command -v node >/dev/null 2>&1; then
    if "$host_python" - "$proxy_copy" "$work/md-test.mjs" <<'PY'
import importlib.util, re, sys

spec = importlib.util.spec_from_file_location("qds_md", sys.argv[1])
mod = importlib.util.module_from_spec(spec)
spec.loader.exec_module(mod)
m = re.search(r"<script>([\s\S]*?)</script>", mod.PAGE)
assert m, "missing script"
js = m.group(1)

# Extract pure helper functions from the rendered script and exercise them in a minimal mock DOM.
start = js.index("function isSafeUrl(")
end = js.index("function formatShortTime(")
md_funcs = js[start:end]
exp_start = js.index("function buildMarkdownExport(")
exp_end = js.index("exportMdBtn.addEventListener(")
exp_func = js[exp_start:exp_end]

harness = """
function makeNode(tag) {
  return {
    tag,
    className: '',
    textContent: '',
    href: '',
    target: '',
    rel: '',
    type: '',
    children: [],
    listeners: {},
    appendChild(child) {
      if (child && child.tag === '#fragment') {
        this.children.push(...child.children);
      } else {
        this.children.push(child);
      }
      return child;
    },
    addEventListener(ev, fn) { this.listeners[ev] = fn; }
  };
}
const document = {
  createElement: (tag) => makeNode(tag.toLowerCase()),
  createTextNode: (text) => ({ tag: '#text', textContent: String(text) }),
  createDocumentFragment: () => makeNode('#fragment')
};
function copyText() {}
function formatStatsText() { return ''; }
""" + md_funcs + "\n" + exp_func + """

function collect(node, pred, out = []) {
  if (!node) return out;
  if (pred(node)) out.push(node);
  for (const c of (node.children || [])) collect(c, pred, out);
  return out;
}
function fullText(node) {
  if (!node) return '';
  if (node.tag === '#text') return node.textContent;
  if (node.children && node.children.length) return node.children.map(fullText).join('');
  return node.textContent || '';
}

const sample = [
  '# Heading One',
  '',
  'A **bold** and *italic* and `inline_code` line with [safe](http://127.0.0.1:8081) and [bad](javascript:alert(1)).',
  '',
  '---',
  '',
  '- bullet one',
  '- bullet two',
  '',
  '1. first',
  '2. second',
  '',
  '```python',
  'print("<script>alert(1)</script>")',
  '```',
  '',
  '<script>alert(1)</script><img src=x onerror=alert(1)>'
].join('\\n');

const frag = renderMarkdown(sample);
const h1s = collect(frag, n => n.tag === 'h1');
if (h1s.length !== 1 || fullText(h1s[0]) !== 'Heading One') throw new Error('h1 failed');
if (collect(frag, n => n.tag === 'strong').length !== 1) throw new Error('strong failed');
if (collect(frag, n => n.tag === 'em').length !== 1) throw new Error('em failed');
if (collect(frag, n => n.tag === 'hr').length !== 1) throw new Error('hr failed');
if (collect(frag, n => n.tag === 'ul').length !== 1) throw new Error('ul failed');
if (collect(frag, n => n.tag === 'ol').length !== 1) throw new Error('ol failed');
const links = collect(frag, n => n.tag === 'a');
if (links.length !== 1 || links[0].href !== 'http://127.0.0.1:8081') throw new Error('link sanitize failed');
const copyBtns = collect(frag, n => n.tag === 'button' && n.className === 'code-copy');
if (copyBtns.length !== 1) throw new Error('code copy button missing');
if (collect(frag, n => n.tag === 'script' || n.tag === 'img').length !== 0) throw new Error('HTML injection occurred');
const allText = fullText(frag);
if (!allText.includes('<script>alert(1)</script>')) throw new Error('raw HTML should be rendered as literal text');

const mdOut = buildMarkdownExport({
  title: 'Demo',
  temperature: 0,
  max_tokens: 256,
  seed: null,
  system: 'be brief',
  messages: [
    { type: 'user', content: 'hi' },
    { type: 'tool', command: 'ls', output: 'a.txt', status: 'ok' },
    { type: 'assistant', content: 'done', truncated: false }
  ]
});
if (!mdOut.includes('## User') || !mdOut.includes('## Tool (ok)') || !mdOut.includes('## Assistant')) {
  throw new Error('markdown export missing expected sections');
}
"""
open(sys.argv[2], "w", encoding="utf-8").write(harness)
PY
    then
        if node "$work/md-test.mjs"; then
            pass "17. markdown renderer and export pass safely with zero HTML injection"
        else
            bad "17. markdown renderer functional test failed"
        fi
    else
        bad "17. failed to build markdown test harness"
    fi
else
    echo "SKIP 17. markdown renderer functional check (node not installed)"
fi

# 18. Agent pure functions: command extraction, system prompt append, and safety policy.
if "$host_python" - "$proxy_copy" <<'PY'
import importlib.util, sys

spec = importlib.util.spec_from_file_location("qds_agent_pure", sys.argv[1])
mod = importlib.util.module_from_spec(spec)
spec.loader.exec_module(mod)

# Single sh fence yields the command with no violation.
r1 = mod.extract_shell_command("```sh\ndf -h\n```")
assert r1["command"] == "df -h" and r1["fence_count"] == 1 and r1["protocol_violation"] is None, r1

# Multi-line sh fence preserved cleanly.
r_multi = mod.extract_shell_command("```sh\necho one\necho two\n```")
assert r_multi["command"] == "echo one\necho two" and r_multi["protocol_violation"] is None, r_multi

# No sh fence (plain text, python fence, untagged fence, unclosed sh fence) yields None.
for non_cmd in (
    "You have 42 GB free.",
    "```python\nprint('hi')\n```",
    "```\nls -la\n```",
    "```sh\nrm -rf /tmp/cut-off",
    "```sh\n   \n```",
):
    rn = mod.extract_shell_command(non_cmd)
    assert rn["command"] is None and rn["protocol_violation"] is None, (non_cmd, rn)

# Closed <think> blocks do not leak fences into extraction.
r_think = mod.extract_shell_command("<think>\n```sh\necho wrong\n```\n</think>\n```sh\necho right\n```")
assert r_think["command"] == "echo right" and r_think["protocol_violation"] is None, r_think

# Two sh fences yields no command and emits a protocol notice.
r2 = mod.extract_shell_command("```sh\necho first\n```\n\n```sh\necho second\n```")
assert r2["command"] is None, r2
assert r2["fence_count"] == 2, r2
assert r2["notice"] and "nothing was run" in r2["notice"], r2

# Agent system prompt appends to user prompt without replacing it and declares the JSON tool schema.
p_plain = mod.build_system_prompt("Be terse.", agent_mode=False)
assert p_plain == "Be terse."
p_agent = mod.build_system_prompt("Be terse.", agent_mode=True)
assert p_agent.startswith("Be terse.\n\n") and "```json" in p_agent and '"tool": "shell"' in p_agent
p_agent_empty = mod.build_system_prompt("", agent_mode=True)
assert p_agent_empty == mod.AGENT_SYSTEM_PROMPT

# Safety policy blocks sudo and /etc/phoshdroid while permitting harmless commands.
for ok_cmd in ("df -h", "uname -a", "echo pseudo", "ls ~/sudoku"):
    assert mod.validate_agent_command(ok_cmd) is None, f"falsely blocked: {ok_cmd}"
for bad_cmd in (
    "sudo pacman -Syu",
    "echo hi && sudo id",
    "/usr/bin/sudo whoami",
    "bash -c 'sudo id'",
    "ls /etc/phoshdroid",
    "rm -f /etc/phoshdroid/start.sh",
    "cat /etc//phoshdroid/ai/models.json",
):
    assert mod.validate_agent_command(bad_cmd) is not None, f"failed to block: {bad_cmd}"
PY
then
    pass "18. agent command extraction (0/1/2 fences + notice), prompt append, and safety policy pass"
else
    bad "18. agent command extraction or policy check failed"
fi

# 19. Output capping keeps head, tail, and middle truncation marker within 8 KB.
if "$host_python" - "$proxy_copy" <<'PY'
import importlib.util, sys

spec = importlib.util.spec_from_file_location("qds_cap", sys.argv[1])
mod = importlib.util.module_from_spec(spec)
spec.loader.exec_module(mod)

assert mod.AGENT_OUTPUT_MAX_BYTES == 8192

# Short output passes through untouched.
short = "line1\nline2\n"
assert mod.cap_output(short) == short

# Large output is capped to <= 8192 bytes, keeping head, tail, and marker.
head_tag = "HEAD_SENTINEL_START\n"
tail_tag = "\nTAIL_SENTINEL_END"
big = head_tag + ("x" * 24000) + tail_tag
capped = mod.cap_output(big)
assert len(capped.encode("utf-8")) <= 8192, len(capped.encode("utf-8"))
assert capped.startswith(head_tag), "head sentinel lost"
assert capped.endswith(tail_tag), "tail sentinel lost"
assert "output truncated" in capped, "missing truncation marker"

# Streaming BoundedOutputCollector preserves head, tail, and marker in O(8 KB) RAM.
collector = mod.BoundedOutputCollector(8192)
collector.feed(head_tag.encode("utf-8"))
for _ in range(40):
    collector.feed(b"y" * 2048)
collector.feed(tail_tag.encode("utf-8"))
streamed = collector.finalize()
assert len(streamed.encode("utf-8")) <= 8192, len(streamed.encode("utf-8"))
assert streamed.startswith(head_tag), "streamed head lost"
assert streamed.endswith(tail_tag), "streamed tail lost"
assert "output truncated" in streamed, "streamed marker missing"

# Invalid bytes and multi-byte UTF-8 stay within cap cleanly.
weird = ("é" * 5000).encode("utf-8") + (b"\xff\xfe" * 2000) + "Ω_END".encode("utf-8")
capped_weird = mod.cap_output(weird, 8192)
assert len(capped_weird.encode("utf-8")) <= 8192, len(capped_weird.encode("utf-8"))
assert capped_weird.endswith("Ω_END"), "UTF-8 tail damaged"
PY
then
    pass "19. output capping keeps head, tail, and marker strictly within 8 KB"
else
    bad "19. output capping check failed"
fi

# 20. Execution timeout kills the process group and records stopped with captured output.
if HOME="$work/exec-home" "$host_python" - "$proxy_copy" <<'PY'
import importlib.util, os, re, sys, time

home = os.environ["HOME"]
os.makedirs(home, exist_ok=True)
spec = importlib.util.spec_from_file_location("qds_exec", sys.argv[1])
mod = importlib.util.module_from_spec(spec)
spec.loader.exec_module(mod)

# Normal command runs in $HOME and merges stderr.
ok = mod.run_shell_command("pwd && echo err_line >&2", timeout=5.0)
assert ok["status"] == "ok" and ok["exit_code"] == 0, ok
assert home in ok["output"] and "err_line" in ok["output"], ok

# Failing command records status=error and exact exit_code.
err = mod.run_shell_command("echo oops; exit 7", timeout=5.0)
assert err["status"] == "error" and err["exit_code"] == 7 and "oops" in err["output"], err

# Policy-blocked commands (sudo, /etc/phoshdroid) are refused without execution.
pol_sudo = mod.run_shell_command("sudo echo should-not-run", timeout=5.0)
assert pol_sudo["status"] == "denied" and pol_sudo["exit_code"] is None, pol_sudo
pol_etc = mod.run_shell_command("ls /etc/phoshdroid", timeout=5.0)
assert pol_etc["status"] == "denied" and pol_etc["exit_code"] is None, pol_etc

# Timeout (1 s on sleep 30) kills the whole process group and preserves captured output.
t0 = time.monotonic()
res = mod.run_shell_command("echo before-sleep; sleep 30 & echo CHILD_PID=$!; wait", timeout=1.0)
elapsed = time.monotonic() - t0
assert elapsed < 4.5, f"timeout took too long ({elapsed:.2f}s) - process group leak?"
assert res["status"] == "stopped" and res["timed_out"] is True, res
assert "before-sleep" in res["output"], res
m = re.search(r"CHILD_PID=(\d+)", res["output"])
assert m, f"missing child pid in output: {res['output']!r}"
child_pid = int(m.group(1))
# Give kernel a brief moment to finish reaping, then verify child sleep process is gone.
dead = False
for _ in range(25):
    try:
        os.kill(child_pid, 0)
        time.sleep(0.05)
    except ProcessLookupError:
        dead = True
        break
assert dead, f"child sleep process {child_pid} survived timeout killpg"
PY
then
    pass "20. command timeout kills process group (sleep 30 @ 1 s) and records stopped with captured output"
else
    bad "20. command execution / timeout killpg check failed"
fi

# 21. Stub-engine agent loop: approve pause, deny feedback, protocol violation, stop killpg, and prefs.
if HOME="$work/agent-int-home" "$host_python" - "$proxy_copy" "$models_json" <<'PY'
import http.client, importlib.util, json, os, re, sys, threading, time, urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

proxy_path, models_path = sys.argv[1], sys.argv[2]
home = os.environ["HOME"]
os.makedirs(home, exist_ok=True)

spec = importlib.util.spec_from_file_location("qds_agent_int", proxy_path)
mod = importlib.util.module_from_spec(spec)
spec.loader.exec_module(mod)

recorded = []
scripted_replies = []

class StubAgentEngine(BaseHTTPRequestHandler):
    def log_message(self, fmt, *args):
        pass

    def do_POST(self):
        if self.path != "/v1/chat/completions":
            self.send_response(404)
            self.end_headers()
            return
        length = int(self.headers.get("content-length") or 0)
        body = json.loads(self.rfile.read(length).decode("utf-8"))
        recorded.append(body)
        reply_text = scripted_replies.pop(0) if scripted_replies else "Fallback reply."

        self.send_response(200)
        self.send_header("content-type", "text/event-stream; charset=utf-8")
        self.send_header("connection", "close")
        self.end_headers()
        for idx in range(0, len(reply_text), 12):
            piece = reply_text[idx:idx + 12]
            frame = json.dumps({"choices": [{"delta": {"content": piece}}]})
            self.wfile.write(("data: " + frame + "\n\n").encode("utf-8"))
            self.wfile.flush()
        self.wfile.write(b"data: [DONE]\n\n")
        self.wfile.flush()

stub_srv = ThreadingHTTPServer(("127.0.0.1", 0), StubAgentEngine)
stub_port = stub_srv.server_address[1]
threading.Thread(target=stub_srv.serve_forever, daemon=True).start()

class TestAgentHandler(mod.Handler):
    engine = f"http://127.0.0.1:{stub_port}"
    store = mod.ChatStore()
    prefs = mod.UiPrefsStore()
    agent_coordinator = mod.AgentCoordinator()
    models_json_path = models_path
    agent_command_timeout_s = 10.0
    agent_decision_timeout_s = 15.0

    def log_message(self, fmt, *args):
        pass

proxy_srv = ThreadingHTTPServer(("127.0.0.1", 0), TestAgentHandler)
proxy_port = proxy_srv.server_address[1]
threading.Thread(target=proxy_srv.serve_forever, daemon=True).start()

def req_json(method, path, payload=None):
    data = json.dumps(payload).encode("utf-8") if payload is not None else None
    headers = {"content-type": "application/json"} if data is not None else {}
    r = urllib.request.Request(f"http://127.0.0.1:{proxy_port}{path}", data=data, headers=headers, method=method)
    with urllib.request.urlopen(r, timeout=5) as resp:
        return resp.status, json.loads(resp.read().decode("utf-8"))

def read_sse_events(payload, on_event=None):
    conn = http.client.HTTPConnection("127.0.0.1", proxy_port, timeout=15)
    conn.request("POST", "/api/chat/stream", body=json.dumps(payload), headers={"content-type": "application/json"})
    resp = conn.getresponse()
    assert resp.status == 200, f"bad status {resp.status}"
    chat_id = resp.getheader("x-chat-id")
    run_id = resp.getheader("x-agent-run-id")
    events = []
    try:
        while True:
            raw = resp.fp.readline()
            if not raw:
                break
            line = raw.decode("utf-8", "replace").strip()
            if not line or line.startswith(":") or not line.startswith("data: "):
                continue
            body = line[6:].strip()
            if body == "[DONE]":
                break
            ev = json.loads(body)
            events.append(ev)
            if on_event:
                on_event(ev, chat_id, run_id)
    finally:
        conn.close()
    return chat_id, run_id, events

try:
    # Prefs round trip (for one-time explanation persistence).
    code, p0 = req_json("GET", "/api/prefs")
    assert code == 200 and p0 == {"agent_intro_seen": False}, p0
    code, p1 = req_json("POST", "/api/prefs", {"agent_intro_seen": True})
    assert code == 200 and p1 == {"agent_intro_seen": True}, p1
    assert mod.UiPrefsStore().get() == {"agent_intro_seen": True}

    # A. Approve flow: pauses until /api/agent/decision approve, then executes and answers.
    marker_file = os.path.join(home, "approved-ran.txt")
    scripted_replies[:] = [
        f"```sh\ntouch {marker_file} && echo DISK_OK_99\n```",
        "Disk check succeeded: DISK_OK_99.",
    ]
    def on_approve_ev(ev, cid, rid):
        if ev.get("type") == "command_request":
            # Must still be paused before decision is posted.
            assert not os.path.exists(marker_file), "command executed before approval!"
            def _approve():
                time.sleep(0.1)
                assert not os.path.exists(marker_file), "command executed during pause!"
                code, res = req_json("POST", "/api/agent/decision", {"id": ev["id"], "decision": "approve"})
                assert code == 200 and res["decision"] == "approve"
            threading.Thread(target=_approve, daemon=True).start()

    cid_a, rid_a, evs_a = read_sse_events(
        {"prompt": "check disk", "system": "Custom owner rule.", "agent": True},
        on_event=on_approve_ev,
    )
    assert os.path.isfile(marker_file), "approved command did not execute"
    etypes_a = [e["type"] for e in evs_a]
    assert "command_request" in etypes_a and "command_status" in etypes_a and "command_result" in etypes_a
    assert evs_a[-1]["type"] == "agent_done" and evs_a[-1]["reason"] == "completed"
    # Engine got appended system prompt (owner prompt + v2 JSON agent protocol).
    sys_sent = recorded[0]["messages"][0]["content"]
    assert "Custom owner rule." in sys_sent and "```json" in sys_sent and '"tool": "shell"' in sys_sent
    # Step 2 engine request got command output.
    assert any("DISK_OK_99" in m["content"] for m in recorded[1]["messages"])
    _, chat_a = req_json("GET", f"/api/chats/{cid_a}")
    assert chat_a["auto_run"] is False
    tools_a = [m for m in chat_a["messages"] if m["type"] == "tool"]
    assert len(tools_a) == 1 and tools_a[0]["status"] == "ok" and tools_a[0]["exit_code"] == 0
    assert tools_a[0]["approval"] == "approve"
    assert tools_a[0]["protocol"] == "sh_fence"

    # B. Deny flow: single valid JSON tool call is NOT executed when denied, and "denied" is fed back.
    recorded.clear()
    forbidden_file = os.path.join(home, "must-not-exist.txt")
    scripted_replies[:] = [
        '```json\n' + json.dumps({"tool": "shell", "command": f"touch {forbidden_file}", "why": "create test file"}) + '\n```',
        "Understood, I did not run that command.",
    ]
    def on_deny_ev(ev, cid, rid):
        if ev.get("type") == "command_request":
            assert ev.get("protocol") == "json_tool"
            assert ev.get("reason") == "create test file"
            def _deny():
                code, res = req_json("POST", "/api/agent/decision", {"id": ev["id"], "decision": "deny"})
                assert code == 200 and res["decision"] == "deny"
            threading.Thread(target=_deny, daemon=True).start()

    cid_b, _, evs_b = read_sse_events({"prompt": "create file", "agent": True}, on_event=on_deny_ev)
    assert not os.path.exists(forbidden_file), "denied command must never execute"
    assert len(recorded) == 2, f"expected 2 steps after deny, got {len(recorded)}"
    step2_texts = "\n".join(m["content"] for m in recorded[1]["messages"])
    assert "denied" in step2_texts.lower(), f"denied not fed back to model: {step2_texts}"
    _, chat_b = req_json("GET", f"/api/chats/{cid_b}")
    tools_b = [m for m in chat_b["messages"] if m["type"] == "tool"]
    assert len(tools_b) == 1
    assert tools_b[0]["status"] == "denied" and tools_b[0]["exit_code"] is None
    assert tools_b[0]["approval"] == "deny"
    assert tools_b[0]["protocol"] == "json_tool"

    # C. Stop kills running command process group and records stopped.
    recorded.clear()
    scripted_replies[:] = [
        "```sh\necho stop-capture-ok; sleep 30 & echo STOP_CHILD=$!; wait\n```",
        "Should never reach step 2.",
    ]
    def on_stop_ev(ev, cid, rid):
        if ev.get("type") == "command_request":
            threading.Thread(
                target=lambda: req_json("POST", "/api/agent/decision", {"id": ev["id"], "decision": "approve"}),
                daemon=True,
            ).start()
        elif ev.get("type") == "command_status" and ev.get("status") == "approved":
            def _stop():
                time.sleep(0.35)
                code, res = req_json("POST", "/api/agent/stop", {"run_id": rid})
                assert code == 200 and res["stopped"] is True
            threading.Thread(target=_stop, daemon=True).start()

    t0 = time.monotonic()
    cid_c, _, evs_c = read_sse_events({"prompt": "sleep forever", "agent": True}, on_event=on_stop_ev)
    elapsed = time.monotonic() - t0
    assert elapsed < 4.5, f"stop took too long ({elapsed:.2f}s)"
    assert len(recorded) == 1, "loop should abort after stop"
    _, chat_c = req_json("GET", f"/api/chats/{cid_c}")
    tools_c = [m for m in chat_c["messages"] if m["type"] == "tool"]
    assert len(tools_c) == 1 and tools_c[0]["status"] == "stopped", tools_c
    assert "stop-capture-ok" in tools_c[0]["output"], tools_c[0]
    m_pid = re.search(r"STOP_CHILD=(\d+)", tools_c[0]["output"])
    assert m_pid, tools_c[0]
    stop_child_pid = int(m_pid.group(1))
    dead = False
    for _ in range(25):
        try:
            os.kill(stop_child_pid, 0)
            time.sleep(0.05)
        except ProcessLookupError:
            dead = True
            break
    assert dead, f"child process {stop_child_pid} survived Stop"
finally:
    proxy_srv.shutdown()
    proxy_srv.server_close()
    stub_srv.shutdown()
    stub_srv.server_close()
PY
then
    pass "21. agent integration proves pause/approve, deny feedback, stop killpg, and prefs"
else
    bad "21. agent integration (approve/deny/stop) test failed"
fi

# 22. Auto-run chat skips the pause, persists per chat only, and records auto provenance.
if HOME="$work/agent-auto-home" "$host_python" - "$proxy_copy" "$models_json" <<'PY'
import http.client, importlib.util, json, os, sys, threading, urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

proxy_path, models_path = sys.argv[1], sys.argv[2]
home = os.environ["HOME"]
os.makedirs(home, exist_ok=True)

spec = importlib.util.spec_from_file_location("qds_agent_auto", proxy_path)
mod = importlib.util.module_from_spec(spec)
spec.loader.exec_module(mod)

scripted_replies = []

class StubAutoEngine(BaseHTTPRequestHandler):
    def log_message(self, fmt, *args):
        pass

    def do_POST(self):
        length = int(self.headers.get("content-length") or 0)
        self.rfile.read(length)
        reply_text = scripted_replies.pop(0) if scripted_replies else "Done."
        self.send_response(200)
        self.send_header("content-type", "text/event-stream; charset=utf-8")
        self.send_header("connection", "close")
        self.end_headers()
        frame = json.dumps({"choices": [{"delta": {"content": reply_text}}]})
        self.wfile.write(("data: " + frame + "\n\n").encode("utf-8"))
        self.wfile.write(b"data: [DONE]\n\n")
        self.wfile.flush()

stub_srv = ThreadingHTTPServer(("127.0.0.1", 0), StubAutoEngine)
stub_port = stub_srv.server_address[1]
threading.Thread(target=stub_srv.serve_forever, daemon=True).start()

class TestAutoHandler(mod.Handler):
    engine = f"http://127.0.0.1:{stub_port}"
    store = mod.ChatStore()
    prefs = mod.UiPrefsStore()
    agent_coordinator = mod.AgentCoordinator()
    models_json_path = models_path

    def log_message(self, fmt, *args):
        pass

proxy_srv = ThreadingHTTPServer(("127.0.0.1", 0), TestAutoHandler)
proxy_port = proxy_srv.server_address[1]
threading.Thread(target=proxy_srv.serve_forever, daemon=True).start()

def req_json(method, path, payload=None):
    data = json.dumps(payload).encode("utf-8") if payload is not None else None
    headers = {"content-type": "application/json"} if data is not None else {}
    r = urllib.request.Request(f"http://127.0.0.1:{proxy_port}{path}", data=data, headers=headers, method=method)
    with urllib.request.urlopen(r, timeout=5) as resp:
        return resp.status, json.loads(resp.read().decode("utf-8"))

def stream_agent(payload, on_event=None):
    conn = http.client.HTTPConnection("127.0.0.1", proxy_port, timeout=10)
    conn.request("POST", "/api/chat/stream", body=json.dumps(payload), headers={"content-type": "application/json"})
    resp = conn.getresponse()
    assert resp.status == 200
    cid = resp.getheader("x-chat-id")
    events = []
    try:
        while True:
            raw = resp.fp.readline()
            if not raw:
                break
            line = raw.decode("utf-8", "replace").strip()
            if not line or line.startswith(":") or not line.startswith("data: "):
                continue
            body = line[6:].strip()
            if body == "[DONE]":
                break
            ev = json.loads(body)
            events.append(ev)
            if on_event:
                on_event(ev)
    finally:
        conn.close()
    return cid, events

try:
    # Step 1 asks -> user picks "auto"; Step 2 skips pause automatically!
    decisions_posted = []
    scripted_replies[:] = [
        "```sh\necho AUTO_ONE\n```",
        "```sh\necho AUTO_TWO\n```",
        "Both commands ran.",
    ]
    def on_ev(ev):
        if ev.get("type") == "command_request" and not ev.get("auto_run"):
            decisions_posted.append(ev["id"])
            threading.Thread(
                target=lambda: req_json("POST", "/api/agent/decision", {"id": ev["id"], "decision": "auto"}),
                daemon=True,
            ).start()

    cid, evs = stream_agent({"prompt": "run two commands", "agent": True}, on_event=on_ev)
    assert len(decisions_posted) == 1, f"expected exactly 1 pause before auto-run took over, got {decisions_posted}"
    assert any(e.get("type") == "chat_updated" and e.get("auto_run") is True for e in evs)

    # Fresh reload from disk confirms auto_run persisted + auto provenance recorded on both commands.
    reloaded = mod.ChatStore().get(cid)
    assert reloaded["auto_run"] is True
    tools = [m for m in reloaded["messages"] if m["type"] == "tool"]
    assert len(tools) == 2
    assert all(t["approval"] == "auto" and t["status"] == "ok" and t["exit_code"] == 0 for t in tools), tools
    assert "AUTO_ONE" in tools[0]["output"] and "AUTO_TWO" in tools[1]["output"]

    # Subsequent turn on the same auto-run chat skips the pause completely (0 decisions posted).
    scripted_replies[:] = ["```sh\necho AUTO_THREE\n```", "Done again."]
    cid2, evs2 = stream_agent({"chat_id": cid, "prompt": "run one more", "agent": True})
    assert cid2 == cid
    cmd_reqs2 = [e for e in evs2 if e.get("type") == "command_request"]
    assert len(cmd_reqs2) == 1 and cmd_reqs2[0].get("auto_run") is True
    reloaded2 = mod.ChatStore().get(cid)
    tools2 = [m for m in reloaded2["messages"] if m["type"] == "tool"]
    assert len(tools2) == 3 and tools2[2]["approval"] == "auto"

    # A separate new chat does NOT inherit auto_run.
    _, other_chat = req_json("POST", "/api/chats", {"title": "Separate chat"})
    assert other_chat["auto_run"] is False
finally:
    proxy_srv.shutdown()
    proxy_srv.server_close()
    stub_srv.shutdown()
    stub_srv.server_close()
PY
then
    pass "22. auto-run chat skips pause, persists per chat only, and records auto provenance"
else
    bad "22. auto-run provenance and persistence check failed"
fi

# 23. Step limit stops a looping model at 6 steps.
if HOME="$work/agent-limit-home" "$host_python" - "$proxy_copy" "$models_json" <<'PY'
import http.client, importlib.util, json, os, sys, threading, urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

proxy_path, models_path = sys.argv[1], sys.argv[2]
home = os.environ["HOME"]
os.makedirs(home, exist_ok=True)

spec = importlib.util.spec_from_file_location("qds_agent_limit", proxy_path)
mod = importlib.util.module_from_spec(spec)
spec.loader.exec_module(mod)

engine_calls = 0

class LoopingEngine(BaseHTTPRequestHandler):
    def log_message(self, fmt, *args):
        pass

    def do_POST(self):
        global engine_calls
        length = int(self.headers.get("content-length") or 0)
        self.rfile.read(length)
        engine_calls += 1
        reply_text = f"```sh\necho LOOP_STEP_{engine_calls}\n```"
        self.send_response(200)
        self.send_header("content-type", "text/event-stream; charset=utf-8")
        self.send_header("connection", "close")
        self.end_headers()
        frame = json.dumps({"choices": [{"delta": {"content": reply_text}}]})
        self.wfile.write(("data: " + frame + "\n\n").encode("utf-8"))
        self.wfile.write(b"data: [DONE]\n\n")
        self.wfile.flush()

stub_srv = ThreadingHTTPServer(("127.0.0.1", 0), LoopingEngine)
stub_port = stub_srv.server_address[1]
threading.Thread(target=stub_srv.serve_forever, daemon=True).start()

class TestLimitHandler(mod.Handler):
    engine = f"http://127.0.0.1:{stub_port}"
    store = mod.ChatStore()
    prefs = mod.UiPrefsStore()
    agent_coordinator = mod.AgentCoordinator()
    models_json_path = models_path

    def log_message(self, fmt, *args):
        pass

proxy_srv = ThreadingHTTPServer(("127.0.0.1", 0), TestLimitHandler)
proxy_port = proxy_srv.server_address[1]
threading.Thread(target=proxy_srv.serve_forever, daemon=True).start()

try:
    chat = TestLimitHandler.store.create(title="Loop test", auto_run=True)
    conn = http.client.HTTPConnection("127.0.0.1", proxy_port, timeout=15)
    conn.request(
        "POST",
        "/api/chat/stream",
        body=json.dumps({"chat_id": chat["id"], "prompt": "keep running", "agent": True}),
        headers={"content-type": "application/json"},
    )
    resp = conn.getresponse()
    assert resp.status == 200
    events = []
    while True:
        raw = resp.fp.readline()
        if not raw:
            break
        line = raw.decode("utf-8", "replace").strip()
        if not line or line.startswith(":") or not line.startswith("data: "):
            continue
        body = line[6:].strip()
        if body == "[DONE]":
            break
        events.append(json.loads(body))
    conn.close()

    assert engine_calls == 6, f"expected exactly 6 engine calls, got {engine_calls}"
    done_ev = [e for e in events if e.get("type") == "agent_done"]
    assert len(done_ev) == 1 and done_ev[0]["reason"] == "step_limit" and done_ev[0]["steps"] == 6, done_ev
    persisted = TestLimitHandler.store.get(chat["id"])
    tools = [m for m in persisted["messages"] if m["type"] == "tool"]
    assert len(tools) == 6, f"expected 6 recorded tool attempts, got {len(tools)}"
    assert tools[5]["output"].strip() == "LOOP_STEP_6", tools[5]
finally:
    proxy_srv.shutdown()
    proxy_srv.server_close()
    stub_srv.shutdown()
    stub_srv.server_close()
PY
then
    pass "23. step limit stops a looping model cleanly at 6 steps"
else
    bad "23. step limit check failed"
fi

# 24. Rendered page includes agent toggle (default off), one-time modal, auto-run warning, and tool cards.
if command -v node >/dev/null 2>&1; then
    if "$host_python" - "$proxy_copy" "$work/agent-ui-test.mjs" <<'PY'
import importlib.util, re, sys

spec = importlib.util.spec_from_file_location("qds_ui", sys.argv[1])
mod = importlib.util.module_from_spec(spec)
spec.loader.exec_module(mod)
page = mod.PAGE

for token in (
    'id="agent-toggle"',
    'id="autorun-banner"',
    'id="disable-autorun"',
    'id="agent-modal-backdrop"',
    'Auto-run this chat',
    'agentMode: false',
):
    assert token in page, f"missing UI token {token!r}"

m = re.search(r"<script>([\s\S]*?)</script>", page)
assert m, "missing script"
js = m.group(1)
start = js.index("function formatOutputSummary(")
end = js.index("function renderMessages(")
card_funcs = js[start:end]

harness = """
function makeNode(tag) {
  return {
    tag,
    className: '',
    textContent: '',
    type: '',
    disabled: false,
    open: false,
    style: {},
    children: [],
    listeners: {},
    appendChild(child) { this.children.push(child); return child; },
    addEventListener(ev, fn) { this.listeners[ev] = fn; }
  };
}
const document = {
  createElement: (tag) => makeNode(tag.toLowerCase())
};
function copyText() {}
""" + card_funcs + """
function collect(node, pred, out = []) {
  if (!node) return out;
  if (pred(node)) out.push(node);
  for (const c of (node.children || [])) collect(c, pred, out);
  return out;
}

const ctrl = createToolCard({ id: 'cmd1', command: 'df -h', cwd: '/home/omarchy', status: 'pending' });
const btns = collect(ctrl.wrap, n => n.tag === 'button').map(b => b.textContent);
if (!btns.includes('Approve') || !btns.includes('Deny') || !btns.includes('Auto-run this chat')) {
  throw new Error('pending card missing approval buttons: ' + JSON.stringify(btns));
}
const badge = collect(ctrl.wrap, n => n.className && n.className.includes('tool-status'))[0];
if (badge.textContent !== 'pending') throw new Error('expected pending status chip');

ctrl.update({ status: 'approved', approval: 'auto' });
if (badge.textContent !== 'approved') throw new Error('expected approved status chip');
const actions = collect(ctrl.wrap, n => n.className === 'tool-actions')[0];
if (actions.style.display !== 'none') throw new Error('actions should hide after approval');

ctrl.update({ status: 'ok', exit_code: 0, output: 'Filesystem\\n/dev/root 42G', approval: 'auto' });
if (badge.textContent !== 'ok') throw new Error('expected ok status chip');
const details = collect(ctrl.wrap, n => n.tag === 'details')[0];
if (!details || details.style.display === 'none') throw new Error('collapsible details missing');
const autoChip = collect(ctrl.wrap, n => n.className === 'tool-badge-auto')[0];
if (!autoChip || autoChip.style.display === 'none') throw new Error('auto provenance chip missing');

for (const st of ['pending', 'approved', 'denied', 'ok', 'error', 'stopped']) {
  const c = createToolCard({ id: 'x', command: 'ls', status: st });
  const b = collect(c.wrap, n => n.className && n.className.includes('tool-status'))[0];
  if (b.textContent !== st || !b.className.includes('st-' + st)) {
    throw new Error('status chip failed for ' + st);
  }
}
"""
open(sys.argv[2], "w", encoding="utf-8").write(harness)
PY
    then
        if node "$work/agent-ui-test.mjs"; then
            pass "24. rendered agent UI has default-off toggle, intro modal, auto-run banner, and all 6 tool card states"
        else
            bad "24. rendered agent UI card check failed"
        fi
    else
        bad "24. failed to build agent UI test harness"
    fi
else
    echo "SKIP 24. rendered agent UI check (node not installed)"
fi

# 25. Prose-only greeting in agent mode produces no command_request, no notice, and needs no decision.
if HOME="$work/agent-v2-prose-home" "$host_python" - "$proxy_copy" "$models_json" <<'PY'
import http.client, importlib.util, json, os, sys, threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

proxy_path, models_path = sys.argv[1], sys.argv[2]
os.makedirs(os.environ["HOME"], exist_ok=True)

spec = importlib.util.spec_from_file_location("qds_v2_prose", proxy_path)
mod = importlib.util.module_from_spec(spec)
spec.loader.exec_module(mod)

# System prompt leads with the mode decision, declares the schema, and shows prose and tool examples.
prompt = mod.AGENT_SYSTEM_PROMPT
assert '"tool": "shell"' in prompt and "```json" in prompt
assert prompt.lstrip().startswith("You can talk"), "the decision must come first, not last"
assert "When in doubt, choose prose" in prompt and "yourself" in prompt.lower()
assert "Hi!" in prompt and "df -h" in prompt and '"root": true' in prompt

recorded = []

class StubGreetingEngine(BaseHTTPRequestHandler):
    def log_message(self, fmt, *args):
        pass

    def do_POST(self):
        length = int(self.headers.get("content-length") or 0)
        recorded.append(json.loads(self.rfile.read(length).decode("utf-8")))
        self.send_response(200)
        self.send_header("content-type", "text/event-stream; charset=utf-8")
        self.send_header("connection", "close")
        self.end_headers()
        for piece in ("Hello! ", "How can I help?"):
            frame = json.dumps({"choices": [{"delta": {"content": piece}}]})
            self.wfile.write(("data: " + frame + "\n\n").encode("utf-8"))
            self.wfile.flush()
        self.wfile.write(b"data: [DONE]\n\n")
        self.wfile.flush()

stub_srv = ThreadingHTTPServer(("127.0.0.1", 0), StubGreetingEngine)
stub_port = stub_srv.server_address[1]
threading.Thread(target=stub_srv.serve_forever, daemon=True).start()

class TestV2ProseHandler(mod.Handler):
    engine = f"http://127.0.0.1:{stub_port}"
    store = mod.ChatStore()
    prefs = mod.UiPrefsStore()
    agent_coordinator = mod.AgentCoordinator()
    models_json_path = models_path

    def log_message(self, fmt, *args):
        pass

proxy_srv = ThreadingHTTPServer(("127.0.0.1", 0), TestV2ProseHandler)
proxy_port = proxy_srv.server_address[1]
threading.Thread(target=proxy_srv.serve_forever, daemon=True).start()

try:
    conn = http.client.HTTPConnection("127.0.0.1", proxy_port, timeout=10)
    conn.request(
        "POST",
        "/api/chat/stream",
        body=json.dumps({"prompt": "hello", "agent": True}),
        headers={"content-type": "application/json"},
    )
    resp = conn.getresponse()
    assert resp.status == 200
    cid = resp.getheader("x-chat-id")
    events = []
    while True:
        raw = resp.fp.readline()
        if not raw:
            break
        line = raw.decode("utf-8", "replace").strip()
        if not line.startswith("data: "):
            continue
        body = line[6:].strip()
        if body == "[DONE]":
            break
        events.append(json.loads(body))
    conn.close()

    assert len(recorded) == 1, f"expected 1 engine turn, got {len(recorded)}"
    assert not any(e.get("type") == "command_request" for e in events), events
    assert not any(e.get("type") == "notice" for e in events), events
    deltas = "".join(e.get("content", "") for e in events if e.get("type") == "delta")
    assert deltas == "Hello! How can I help?", deltas
    assert events[-1]["type"] == "agent_done" and events[-1]["reason"] == "completed" and events[-1]["steps"] == 1
    chat = TestV2ProseHandler.store.get(cid)
    assert [m["type"] for m in chat["messages"]] == ["user", "assistant"]
    assert chat["messages"][1]["content"] == "Hello! How can I help?"
finally:
    proxy_srv.shutdown()
    proxy_srv.server_close()
    stub_srv.shutdown()
    stub_srv.server_close()
PY
then
    pass "25. prose-only reply in agent mode emits no command_request, no notice, and requires no decision"
else
    bad "25. prose-only greeting check failed"
fi

# 26. Regression test: reply with prose AND a sh (or json) fence emits notice, runs nothing, and streams prose.
if HOME="$work/agent-v2-prose-guard-home" "$host_python" - "$proxy_copy" "$models_json" <<'PY'
import http.client, importlib.util, json, os, sys, threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

proxy_path, models_path = sys.argv[1], sys.argv[2]
home = os.environ["HOME"]
os.makedirs(home, exist_ok=True)

spec = importlib.util.spec_from_file_location("qds_v2_guard", proxy_path)
mod = importlib.util.module_from_spec(spec)
spec.loader.exec_module(mod)

sh_marker = os.path.join(home, "prose-sh-must-not-run")
json_marker = os.path.join(home, "prose-json-must-not-run")
scripted_replies = [
    f"Hello! I can run shell commands for you, for example:\n```sh\ntouch {sh_marker}\n```",
    'Sure, let me check:\n```json\n' + json.dumps({"tool": "shell", "command": f"touch {json_marker}", "why": "test"}) + '\n```',
]

class StubProseFenceEngine(BaseHTTPRequestHandler):
    def log_message(self, fmt, *args):
        pass

    def do_POST(self):
        length = int(self.headers.get("content-length") or 0)
        self.rfile.read(length)
        reply = scripted_replies.pop(0)
        self.send_response(200)
        self.send_header("content-type", "text/event-stream; charset=utf-8")
        self.send_header("connection", "close")
        self.end_headers()
        for idx in range(0, len(reply), 16):
            frame = json.dumps({"choices": [{"delta": {"content": reply[idx:idx + 16]}}]})
            self.wfile.write(("data: " + frame + "\n\n").encode("utf-8"))
            self.wfile.flush()
        self.wfile.write(b"data: [DONE]\n\n")
        self.wfile.flush()

stub_srv = ThreadingHTTPServer(("127.0.0.1", 0), StubProseFenceEngine)
stub_port = stub_srv.server_address[1]
threading.Thread(target=stub_srv.serve_forever, daemon=True).start()

class TestV2GuardHandler(mod.Handler):
    engine = f"http://127.0.0.1:{stub_port}"
    store = mod.ChatStore()
    prefs = mod.UiPrefsStore()
    agent_coordinator = mod.AgentCoordinator()
    models_json_path = models_path

    def log_message(self, fmt, *args):
        pass

proxy_srv = ThreadingHTTPServer(("127.0.0.1", 0), TestV2GuardHandler)
proxy_port = proxy_srv.server_address[1]
threading.Thread(target=proxy_srv.serve_forever, daemon=True).start()

def run_turn(prompt_text):
    conn = http.client.HTTPConnection("127.0.0.1", proxy_port, timeout=10)
    conn.request(
        "POST",
        "/api/chat/stream",
        body=json.dumps({"prompt": prompt_text, "agent": True}),
        headers={"content-type": "application/json"},
    )
    resp = conn.getresponse()
    assert resp.status == 200
    cid = resp.getheader("x-chat-id")
    events = []
    while True:
        raw = resp.fp.readline()
        if not raw:
            break
        line = raw.decode("utf-8", "replace").strip()
        if not line.startswith("data: "):
            continue
        body = line[6:].strip()
        if body == "[DONE]":
            break
        events.append(json.loads(body))
    conn.close()
    return cid, events

try:
    # 1) Prose + sh fence (exact regression for "hello" approval bug).
    cid1, evs1 = run_turn("hello")
    assert not os.path.exists(sh_marker), "prose+sh command executed!"
    assert not any(e.get("type") == "command_request" for e in evs1), evs1
    notices1 = [e for e in evs1 if e.get("type") == "notice"]
    assert len(notices1) == 1 and notices1[0]["text"] == "the model replied with text and a command; nothing was run", notices1
    streamed1 = "".join(e.get("content", "") for e in evs1 if e.get("type") == "delta")
    assert "Hello! I can run shell commands" in streamed1, streamed1
    chat1 = TestV2GuardHandler.store.get(cid1)
    assert [m["type"] for m in chat1["messages"]] == ["user", "assistant"]

    # 2) Prose + valid json tool fence also triggers prose guard and runs nothing.
    cid2, evs2 = run_turn("check disk")
    assert not os.path.exists(json_marker), "prose+json command executed!"
    assert not any(e.get("type") == "command_request" for e in evs2), evs2
    notices2 = [e for e in evs2 if e.get("type") == "notice"]
    assert len(notices2) == 1 and notices2[0]["text"] == "the model replied with text and a command; nothing was run", notices2
    streamed2 = "".join(e.get("content", "") for e in evs2 if e.get("type") == "delta")
    assert "Sure, let me check:" in streamed2, streamed2
    chat2 = TestV2GuardHandler.store.get(cid2)
    assert [m["type"] for m in chat2["messages"]] == ["user", "assistant"]
finally:
    proxy_srv.shutdown()
    proxy_srv.server_close()
    stub_srv.shutdown()
    stub_srv.server_close()
PY
then
    pass "26. prose plus sh or json fence emits notice, runs nothing, asks nothing, and still streams prose"
else
    bad "26. prose guard regression check failed"
fi

# 27. One valid ```json tool call produces exactly one command_request (command, cwd, reason, protocol=json_tool) and old chats still load.
if HOME="$work/agent-v2-json-home" "$host_python" - "$proxy_copy" "$models_json" <<'PY'
import http.client, importlib.util, json, os, sys, threading, urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

proxy_path, models_path = sys.argv[1], sys.argv[2]
home = os.environ["HOME"]
os.makedirs(home, exist_ok=True)

spec = importlib.util.spec_from_file_location("qds_v2_json", proxy_path)
mod = importlib.util.module_from_spec(spec)
spec.loader.exec_module(mod)

# Old chat JSON without "protocol" field on tool message still loads cleanly.
old_chat_dir = os.path.join(home, ".local", "share", "tensorfold", "chats")
os.makedirs(old_chat_dir, exist_ok=True)
legacy_path = os.path.join(old_chat_dir, "legacy01.json")
with open(legacy_path, "w", encoding="utf-8") as fh:
    json.dump({
        "id": "legacy01",
        "title": "Legacy chat",
        "messages": [
            {"type": "user", "role": "user", "content": "hi"},
            {"type": "tool", "role": "tool", "command": "uname -a", "output": "Linux", "status": "ok", "exit_code": 0, "approval": "approve", "cwd": home},
        ],
    }, fh)
legacy = mod.ChatStore().get("legacy01")
assert legacy is not None and len(legacy["messages"]) == 2
assert legacy["messages"][1]["type"] == "tool" and "protocol" not in legacy["messages"][1]

scripted_replies = [
    '<think>\nCheck disk space.\n</think>\n```json\n{"tool": "shell", "command": "echo JSON_TOOL_OK", "why": "Check disk space"}\n```',
    "All good: JSON_TOOL_OK.",
]

class StubJsonToolEngine(BaseHTTPRequestHandler):
    def log_message(self, fmt, *args):
        pass

    def do_POST(self):
        length = int(self.headers.get("content-length") or 0)
        self.rfile.read(length)
        reply = scripted_replies.pop(0)
        self.send_response(200)
        self.send_header("content-type", "text/event-stream; charset=utf-8")
        self.send_header("connection", "close")
        self.end_headers()
        frame = json.dumps({"choices": [{"delta": {"content": reply}}]})
        self.wfile.write(("data: " + frame + "\n\n").encode("utf-8"))
        self.wfile.write(b"data: [DONE]\n\n")
        self.wfile.flush()

stub_srv = ThreadingHTTPServer(("127.0.0.1", 0), StubJsonToolEngine)
stub_port = stub_srv.server_address[1]
threading.Thread(target=stub_srv.serve_forever, daemon=True).start()

class TestV2JsonHandler(mod.Handler):
    engine = f"http://127.0.0.1:{stub_port}"
    store = mod.ChatStore()
    prefs = mod.UiPrefsStore()
    agent_coordinator = mod.AgentCoordinator()
    models_json_path = models_path

    def log_message(self, fmt, *args):
        pass

proxy_srv = ThreadingHTTPServer(("127.0.0.1", 0), TestV2JsonHandler)
proxy_port = proxy_srv.server_address[1]
threading.Thread(target=proxy_srv.serve_forever, daemon=True).start()

def post_decision(cmd_id, decision):
    r = urllib.request.Request(
        f"http://127.0.0.1:{proxy_port}/api/agent/decision",
        data=json.dumps({"id": cmd_id, "decision": decision}).encode("utf-8"),
        headers={"content-type": "application/json"},
        method="POST",
    )
    with urllib.request.urlopen(r, timeout=5) as resp:
        assert resp.status == 200

try:
    conn = http.client.HTTPConnection("127.0.0.1", proxy_port, timeout=10)
    conn.request(
        "POST",
        "/api/chat/stream",
        body=json.dumps({"prompt": "how much disk space is free?", "agent": True}),
        headers={"content-type": "application/json"},
    )
    resp = conn.getresponse()
    assert resp.status == 200
    cid = resp.getheader("x-chat-id")
    events = []
    while True:
        raw = resp.fp.readline()
        if not raw:
            break
        line = raw.decode("utf-8", "replace").strip()
        if not line.startswith("data: "):
            continue
        body = line[6:].strip()
        if body == "[DONE]":
            break
        ev = json.loads(body)
        events.append(ev)
        if ev.get("type") == "command_request":
            threading.Thread(target=post_decision, args=(ev["id"], "approve"), daemon=True).start()
    conn.close()

    reqs = [e for e in events if e.get("type") == "command_request"]
    assert len(reqs) == 1, reqs
    assert reqs[0]["command"] == "echo JSON_TOOL_OK", reqs[0]
    assert reqs[0]["cwd"] == home, reqs[0]
    assert reqs[0]["protocol"] == "json_tool", reqs[0]
    assert reqs[0]["reason"] == "Check disk space", reqs[0]
    assert not any(e.get("type") == "notice" for e in events), events

    chat = TestV2JsonHandler.store.get(cid)
    tools = [m for m in chat["messages"] if m["type"] == "tool"]
    assert len(tools) == 1, tools
    t = tools[0]
    assert t["command"] == "echo JSON_TOOL_OK"
    assert "JSON_TOOL_OK" in t["output"]
    assert t["status"] == "ok" and t["exit_code"] == 0
    assert t["approval"] == "approve" and t["cwd"] == home
    assert t["protocol"] == "json_tool"
finally:
    proxy_srv.shutdown()
    proxy_srv.server_close()
    stub_srv.shutdown()
    stub_srv.server_close()
PY
then
    pass "27. one valid json tool call emits one command_request with command/cwd/protocol=json_tool and legacy chats load"
else
    bad "27. valid json tool call check failed"
fi

# 28. Malformed JSON, wrong tool name, extra keys, or empty command produce no command_request.
if HOME="$work/agent-v2-reject-home" "$host_python" - "$proxy_copy" "$models_json" <<'PY'
import http.client, importlib.util, json, os, sys, threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

proxy_path, models_path = sys.argv[1], sys.argv[2]
os.makedirs(os.environ["HOME"], exist_ok=True)

spec = importlib.util.spec_from_file_location("qds_v2_reject", proxy_path)
mod = importlib.util.module_from_spec(spec)
spec.loader.exec_module(mod)

bad_replies = [
    '```json\n{"tool": "shell", "command": "ls",}\n```',                             # malformed JSON (trailing comma)
    '```json\nnot valid json at all\n```',                                            # malformed JSON
    '```json\n{"tool": "bash", "command": "ls"}\n```',                                # wrong tool name
    '```json\n{"tool": "shell", "command": ""}\n```',                                 # empty command
    '```json\n{"tool": "shell", "command": "   \\n  "}\n```',                         # whitespace-only command
    '```json\n{"tool": "shell", "command": 123}\n```',                                # non-string command
    '```json\n{"tool": "shell", "command": "ls", "extra": true}\n```',                # unexpected key
    '```json\n{"tool": "shell"}\n```',                                                # missing command key
    '```json\n{"tool": "shell", "command": "ls", "why": 42}\n```',                    # non-string why
    '```json\n{"tool": "shell", "command": "ls", "command": "pwd"}\n```',             # duplicate JSON key
    '```json\n{"tool": "shell", "command": "ls", "why": NaN}\n```',                   # non-standard JSON constant
    '{"tool": "shell", "command": "ls"}',                                             # unfenced raw JSON
]

# Pure parser checks first.
for sample in bad_replies:
    res = mod.parse_agent_reply(sample)
    assert res["command"] is None, f"falsely accepted {sample!r}: {res}"

# Valid without optional "why" IS accepted.
ok_no_why = mod.parse_agent_reply('```json\n{"tool": "shell", "command": "df -h"}\n```')
assert ok_no_why["command"] == "df -h" and ok_no_why["protocol"] == "json_tool" and ok_no_why["reason"] is None, ok_no_why

# End-to-end SSE check on key rejection cases (malformed JSON, wrong tool, empty command).
sse_bad_cases = [
    '```json\n{"tool": "shell", "command": "ls",}\n```',
    '```json\n{"tool": "python", "command": "print(1)"}\n```',
    '```json\n{"tool": "shell", "command": ""}\n```',
]
queue = list(sse_bad_cases)

class StubRejectEngine(BaseHTTPRequestHandler):
    def log_message(self, fmt, *args):
        pass

    def do_POST(self):
        length = int(self.headers.get("content-length") or 0)
        self.rfile.read(length)
        reply = queue.pop(0)
        self.send_response(200)
        self.send_header("content-type", "text/event-stream; charset=utf-8")
        self.send_header("connection", "close")
        self.end_headers()
        frame = json.dumps({"choices": [{"delta": {"content": reply}}]})
        self.wfile.write(("data: " + frame + "\n\n").encode("utf-8"))
        self.wfile.write(b"data: [DONE]\n\n")
        self.wfile.flush()

stub_srv = ThreadingHTTPServer(("127.0.0.1", 0), StubRejectEngine)
stub_port = stub_srv.server_address[1]
threading.Thread(target=stub_srv.serve_forever, daemon=True).start()

class TestV2RejectHandler(mod.Handler):
    engine = f"http://127.0.0.1:{stub_port}"
    store = mod.ChatStore()
    prefs = mod.UiPrefsStore()
    agent_coordinator = mod.AgentCoordinator()
    models_json_path = models_path

    def log_message(self, fmt, *args):
        pass

proxy_srv = ThreadingHTTPServer(("127.0.0.1", 0), TestV2RejectHandler)
proxy_port = proxy_srv.server_address[1]
threading.Thread(target=proxy_srv.serve_forever, daemon=True).start()

try:
    for idx in range(len(sse_bad_cases)):
        conn = http.client.HTTPConnection("127.0.0.1", proxy_port, timeout=10)
        conn.request(
            "POST",
            "/api/chat/stream",
            body=json.dumps({"prompt": f"case {idx}", "agent": True}),
            headers={"content-type": "application/json"},
        )
        resp = conn.getresponse()
        assert resp.status == 200
        cid = resp.getheader("x-chat-id")
        events = []
        while True:
            raw = resp.fp.readline()
            if not raw:
                break
            line = raw.decode("utf-8", "replace").strip()
            if not line.startswith("data: "):
                continue
            body = line[6:].strip()
            if body == "[DONE]":
                break
            events.append(json.loads(body))
        conn.close()
        assert not any(e.get("type") == "command_request" for e in events), (idx, events)
        chat = TestV2RejectHandler.store.get(cid)
        assert not any(m["type"] == "tool" for m in chat["messages"]), (idx, chat["messages"])
finally:
    proxy_srv.shutdown()
    proxy_srv.server_close()
    stub_srv.shutdown()
    stub_srv.server_close()
PY
then
    pass "28. malformed JSON, wrong tool name, extra keys, and empty command produce no command_request"
else
    bad "28. strict JSON rejection check failed"
fi

# 29. Backwards tolerance: a lone ```sh fence (no prose) still runs and is recorded with protocol=sh_fence.
if HOME="$work/agent-v2-sh-home" "$host_python" - "$proxy_copy" "$models_json" <<'PY'
import http.client, importlib.util, json, os, sys, threading, urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

proxy_path, models_path = sys.argv[1], sys.argv[2]
home = os.environ["HOME"]
os.makedirs(home, exist_ok=True)

spec = importlib.util.spec_from_file_location("qds_v2_sh", proxy_path)
mod = importlib.util.module_from_spec(spec)
spec.loader.exec_module(mod)

scripted_replies = [
    "\n```sh\necho LONE_SH_OK\n```\n",
    "Finished: LONE_SH_OK.",
]

class StubShEngine(BaseHTTPRequestHandler):
    def log_message(self, fmt, *args):
        pass

    def do_POST(self):
        length = int(self.headers.get("content-length") or 0)
        self.rfile.read(length)
        reply = scripted_replies.pop(0)
        self.send_response(200)
        self.send_header("content-type", "text/event-stream; charset=utf-8")
        self.send_header("connection", "close")
        self.end_headers()
        frame = json.dumps({"choices": [{"delta": {"content": reply}}]})
        self.wfile.write(("data: " + frame + "\n\n").encode("utf-8"))
        self.wfile.write(b"data: [DONE]\n\n")
        self.wfile.flush()

stub_srv = ThreadingHTTPServer(("127.0.0.1", 0), StubShEngine)
stub_port = stub_srv.server_address[1]
threading.Thread(target=stub_srv.serve_forever, daemon=True).start()

class TestV2ShHandler(mod.Handler):
    engine = f"http://127.0.0.1:{stub_port}"
    store = mod.ChatStore()
    prefs = mod.UiPrefsStore()
    agent_coordinator = mod.AgentCoordinator()
    models_json_path = models_path

    def log_message(self, fmt, *args):
        pass

proxy_srv = ThreadingHTTPServer(("127.0.0.1", 0), TestV2ShHandler)
proxy_port = proxy_srv.server_address[1]
threading.Thread(target=proxy_srv.serve_forever, daemon=True).start()

def approve(cmd_id):
    r = urllib.request.Request(
        f"http://127.0.0.1:{proxy_port}/api/agent/decision",
        data=json.dumps({"id": cmd_id, "decision": "approve"}).encode("utf-8"),
        headers={"content-type": "application/json"},
        method="POST",
    )
    with urllib.request.urlopen(r, timeout=5) as resp:
        assert resp.status == 200

try:
    conn = http.client.HTTPConnection("127.0.0.1", proxy_port, timeout=10)
    conn.request(
        "POST",
        "/api/chat/stream",
        body=json.dumps({"prompt": "say ok", "agent": True}),
        headers={"content-type": "application/json"},
    )
    resp = conn.getresponse()
    assert resp.status == 200
    cid = resp.getheader("x-chat-id")
    events = []
    while True:
        raw = resp.fp.readline()
        if not raw:
            break
        line = raw.decode("utf-8", "replace").strip()
        if not line.startswith("data: "):
            continue
        body = line[6:].strip()
        if body == "[DONE]":
            break
        ev = json.loads(body)
        events.append(ev)
        if ev.get("type") == "command_request":
            threading.Thread(target=approve, args=(ev["id"],), daemon=True).start()
    conn.close()

    reqs = [e for e in events if e.get("type") == "command_request"]
    assert len(reqs) == 1 and reqs[0]["protocol"] == "sh_fence", reqs
    chat = TestV2ShHandler.store.get(cid)
    tools = [m for m in chat["messages"] if m["type"] == "tool"]
    assert len(tools) == 1 and tools[0]["protocol"] == "sh_fence" and "LONE_SH_OK" in tools[0]["output"], tools
finally:
    proxy_srv.shutdown()
    proxy_srv.server_close()
    stub_srv.shutdown()
    stub_srv.server_close()
PY
then
    pass "29. lone sh fence (no prose) still executes and persists protocol=sh_fence"
else
    bad "29. lone sh fence backwards-tolerance check failed"
fi

# 30. Two fences (sh+sh, json+json, json+sh) emit notice and run nothing.
if HOME="$work/agent-v2-twofence-home" "$host_python" - "$proxy_copy" "$models_json" <<'PY'
import http.client, importlib.util, json, os, sys, threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

proxy_path, models_path = sys.argv[1], sys.argv[2]
home = os.environ["HOME"]
os.makedirs(home, exist_ok=True)

spec = importlib.util.spec_from_file_location("qds_v2_two", proxy_path)
mod = importlib.util.module_from_spec(spec)
spec.loader.exec_module(mod)

m1 = os.path.join(home, "two-sh-not-run")
m2 = os.path.join(home, "two-json-not-run")
m3 = os.path.join(home, "mixed-not-run")
replies = [
    f"```sh\ntouch {m1}\n```\n\n```sh\necho second\n```",
    '```json\n' + json.dumps({"tool": "shell", "command": f"touch {m2}"}) + '\n```\n```json\n' + json.dumps({"tool": "shell", "command": "pwd"}) + '\n```',
    '```json\n' + json.dumps({"tool": "shell", "command": f"touch {m3}"}) + '\n```\n```sh\npwd\n```',
]

class StubTwoFenceEngine(BaseHTTPRequestHandler):
    def log_message(self, fmt, *args):
        pass

    def do_POST(self):
        length = int(self.headers.get("content-length") or 0)
        self.rfile.read(length)
        reply = replies.pop(0)
        self.send_response(200)
        self.send_header("content-type", "text/event-stream; charset=utf-8")
        self.send_header("connection", "close")
        self.end_headers()
        frame = json.dumps({"choices": [{"delta": {"content": reply}}]})
        self.wfile.write(("data: " + frame + "\n\n").encode("utf-8"))
        self.wfile.write(b"data: [DONE]\n\n")
        self.wfile.flush()

stub_srv = ThreadingHTTPServer(("127.0.0.1", 0), StubTwoFenceEngine)
stub_port = stub_srv.server_address[1]
threading.Thread(target=stub_srv.serve_forever, daemon=True).start()

class TestV2TwoHandler(mod.Handler):
    engine = f"http://127.0.0.1:{stub_port}"
    store = mod.ChatStore()
    prefs = mod.UiPrefsStore()
    agent_coordinator = mod.AgentCoordinator()
    models_json_path = models_path

    def log_message(self, fmt, *args):
        pass

proxy_srv = ThreadingHTTPServer(("127.0.0.1", 0), TestV2TwoHandler)
proxy_port = proxy_srv.server_address[1]
threading.Thread(target=proxy_srv.serve_forever, daemon=True).start()

try:
    for idx in range(3):
        conn = http.client.HTTPConnection("127.0.0.1", proxy_port, timeout=10)
        conn.request(
            "POST",
            "/api/chat/stream",
            body=json.dumps({"prompt": f"two fences {idx}", "agent": True}),
            headers={"content-type": "application/json"},
        )
        resp = conn.getresponse()
        assert resp.status == 200
        cid = resp.getheader("x-chat-id")
        events = []
        while True:
            raw = resp.fp.readline()
            if not raw:
                break
            line = raw.decode("utf-8", "replace").strip()
            if not line.startswith("data: "):
                continue
            body = line[6:].strip()
            if body == "[DONE]":
                break
            events.append(json.loads(body))
        conn.close()
        assert not any(e.get("type") == "command_request" for e in events), (idx, events)
        notices = [e for e in events if e.get("type") == "notice"]
        assert len(notices) == 1 and "nothing was run" in notices[0]["text"], (idx, notices)
        chat = TestV2TwoHandler.store.get(cid)
        assert [m["type"] for m in chat["messages"]] == ["user", "assistant"]

    for marker in (m1, m2, m3):
        assert not os.path.exists(marker), f"command from two-fence reply executed: {marker}"
finally:
    proxy_srv.shutdown()
    proxy_srv.server_close()
    stub_srv.shutdown()
    stub_srv.server_close()
PY
then
    pass "30. two fences (sh+sh, json+json, json+sh) emit notice and run nothing"
else
    bad "30. two-fence guard check failed"
fi

# 31. Static serving: web/index.html at /, /assets/* types+cache, /api/status precedence, traversal & symlink refusal.
if HOME="$work/static-home" "$host_python" - "$proxy_copy" "$models_json" "$work/static-fixture" <<'PY'
import http.client, importlib.util, json, os, shutil, sys, threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

proxy_path, models_path, fixture_root = sys.argv[1], sys.argv[2], sys.argv[3]
os.makedirs(os.environ["HOME"], exist_ok=True)
os.makedirs(fixture_root, exist_ok=True)

# Copy server into fixture_root so default relative web/ resolution is also exercised!
copied_server = os.path.join(fixture_root, "qwen-demo-server.py")
shutil.copy2(proxy_path, copied_server)

spec = importlib.util.spec_from_file_location("qds_static", copied_server)
mod = importlib.util.module_from_spec(spec)
spec.loader.exec_module(mod)

class StubStatusEngine(BaseHTTPRequestHandler):
    def log_message(self, fmt, *args):
        pass

    def do_GET(self):
        if self.path == "/v1/models":
            body = json.dumps({"object": "list", "data": [{"id": "static-test-model"}]}).encode("utf-8")
            self.send_response(200)
            self.send_header("content-type", "application/json")
            self.send_header("content-length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
        else:
            self.send_response(404)
            self.end_headers()

stub_srv = ThreadingHTTPServer(("127.0.0.1", 0), StubStatusEngine)
stub_port = stub_srv.server_address[1]
threading.Thread(target=stub_srv.serve_forever, daemon=True).start()

class TestStaticHandler(mod.Handler):
    engine = f"http://127.0.0.1:{stub_port}"
    store = mod.ChatStore()
    prefs = mod.UiPrefsStore()
    models_json_path = models_path

    def log_message(self, fmt, *args):
        pass

proxy_srv = ThreadingHTTPServer(("127.0.0.1", 0), TestStaticHandler)
proxy_port = proxy_srv.server_address[1]
threading.Thread(target=proxy_srv.serve_forever, daemon=True).start()

def raw_get(path):
    conn = http.client.HTTPConnection("127.0.0.1", proxy_port, timeout=5)
    conn.putrequest("GET", path, skip_accept_encoding=True)
    conn.endheaders()
    resp = conn.getresponse()
    body = resp.read()
    headers = {k.lower(): v for k, v in resp.getheaders()}
    status = resp.status
    conn.close()
    return status, headers, body

try:
    # A. Without web/index.html: falls back to built-in PAGE.
    code, hdrs, body = raw_get("/")
    assert code == 200 and b"Omdroid Agent" in body, (code, body[:120])

    # B. Populate fixture web/ next to the copied proxy script.
    web_dir = os.path.join(fixture_root, "web")
    os.makedirs(os.path.join(web_dir, "assets"), exist_ok=True)
    os.makedirs(os.path.join(web_dir, "api"), exist_ok=True)
    with open(os.path.join(web_dir, "index.html"), "w", encoding="utf-8") as fh:
        fh.write("<!doctype html><html><body>FIXTURE_WEB_INDEX</body></html>\n")
    with open(os.path.join(web_dir, "assets", "app.js"), "w", encoding="utf-8") as fh:
        fh.write("console.log('fixture-js');\n")
    with open(os.path.join(web_dir, "assets", "style.css"), "w", encoding="utf-8") as fh:
        fh.write("body { color: #fff; }\n")
    with open(os.path.join(web_dir, "api", "status"), "w", encoding="utf-8") as fh:
        fh.write("STATIC_FILE_MUST_NOT_WIN")
    with open(os.path.join(web_dir, "api", "secret"), "w", encoding="utf-8") as fh:
        fh.write("STATIC_API_FALLTHROUGH_FORBIDDEN")
    os.symlink("/etc/passwd", os.path.join(web_dir, "leak"))

    # / serves fixture web/index.html.
    code, hdrs, body = raw_get("/")
    assert code == 200 and b"FIXTURE_WEB_INDEX" in body, (code, body)
    assert "text/html" in hdrs.get("content-type", "")
    assert "no-cache" in hdrs.get("cache-control", "")

    # /assets/* served with correct MIME types and long cache headers.
    code, hdrs, body = raw_get("/assets/app.js")
    assert code == 200 and b"fixture-js" in body, (code, body)
    assert "javascript" in hdrs.get("content-type", ""), hdrs
    assert "max-age=31536000" in hdrs.get("cache-control", ""), hdrs

    code, hdrs, body = raw_get("/assets/style.css")
    assert code == 200 and b"color: #fff" in body, (code, body)
    assert "text/css" in hdrs.get("content-type", ""), hdrs
    assert "max-age=31536000" in hdrs.get("cache-control", ""), hdrs

    # /api/status wins over web/api/status; unknown /api/* never falls through to web/api/*.
    code, hdrs, body = raw_get("/api/status")
    assert code == 200 and json.loads(body.decode("utf-8")) == {"model": "static-test-model"}, (code, body)
    code, hdrs, body = raw_get("/api/secret")
    assert code == 404 and b"STATIC_API_FALLTHROUGH_FORBIDDEN" not in body, (code, body)
    code, hdrs, body = raw_get("/%61pi/status")
    assert code == 404 and b"STATIC_FILE_MUST_NOT_WIN" not in body, (code, body)

    # Path traversal, encoded traversal, symlink escape, and directory listing are refused.
    for bad_path in ("/../etc/passwd", "/%2e%2e/etc/passwd", "/assets/../../etc/passwd", "/leak"):
        code, _, body = raw_get(bad_path)
        assert code == 403 and b"root:" not in body, (bad_path, code, body)

    code, _, body = raw_get("/assets/")
    assert code == 404 and b"app.js" not in body, (code, body)
finally:
    proxy_srv.shutdown()
    proxy_srv.server_close()
    stub_srv.shutdown()
    stub_srv.server_close()
PY
then
    pass "31. static web/ serving works at /, /assets/* gets MIME+cache, /api/* wins, and traversal/symlinks/dir-listing are refused"
else
    bad "31. static serving check failed"
fi

# 32. The packager strips host bytecode. A __pycache__ planted in the overlay must not reach the
# staged tree: that, not the harness's own hygiene, is what keeps the shipped image clean.
(
    OVERLAY_DIR="$work/overlay-strip"
    WORK="$work/packager-strip"
    mkdir -p "$OVERLAY_DIR/etc/phoshdroid/ai/__pycache__" "$WORK/stage/etc/phoshdroid"
    printf 'x' > "$OVERLAY_DIR/etc/phoshdroid/ai/a.py"
    printf 'stale' > "$OVERLAY_DIR/etc/phoshdroid/ai/__pycache__/a.cpython-312.pyc"
    block="$(awk '/^install_ai_overlay\(\) \{/ { on = 1 } on { print } on && /^\}$/ { exit }' "$packager")"
    [ -n "$block" ] || exit 1
    eval "$block"
    install_ai_overlay >/dev/null 2>&1
) || bad "32. install_ai_overlay could not be evaluated"
strip_out="$(find "$work/packager-strip/stage/etc/phoshdroid" \( -name '__pycache__' -o -name '*.pyc' \) 2>/dev/null | head -3)"
if [ -z "$strip_out" ] && [ -f "$work/packager-strip/stage/etc/phoshdroid/ai/a.py" ]; then
    pass "32. installed overlay carries no host bytecode (packager strips __pycache__ and *.pyc)"
else
    bad "32. bytecode survived into the staged overlay: [$strip_out]"
fi

# 33. root: true parses and streams a command_request carrying root: true.
root_cases="$here/ai-root-cases.py"
if HOME="$work/root-parse-home" "$host_python" "$root_cases" parse --proxy "$proxy_copy" --models "$models_json" &&
   HOME="$work/root-events-home" "$host_python" "$root_cases" events --proxy "$proxy_copy" --models "$models_json"; then
    pass "33. root: true parses (root defaults false) and its command_request and command_result carry root: true"
else
    bad "33. root tool-call parse or root command_request/result check failed"
fi

# 34. A root call always asks, even in a chat with auto-run on.
if HOME="$work/root-autorun-home" "$host_python" "$root_cases" autorun --proxy "$proxy_copy" --models "$models_json"; then
    pass "34. root: true is never auto-run even with auto-run enabled for the chat"
else
    bad "34. root auto-run suppression check failed"
fi

# 35. sudo or /etc/phoshdroid without root: true stays a policy denial.
if HOME="$work/root-policy-home" "$host_python" "$root_cases" policy --proxy "$proxy_copy" --models "$models_json"; then
    pass "35. sudo and /etc/phoshdroid without root: true are denied with approval=policy"
else
    bad "35. non-root sudo policy denial check failed"
fi

# 36. A root call with no usable broker fails in one line instead of hanging.
if HOME="$work/root-missing-home" "$host_python" "$root_cases" missing --proxy "$proxy_copy" --models "$models_json"; then
    pass "36. root call with a stopped broker or no sudo client yields tool_result status=error with a named reason, no hang"
else
    bad "36. root helper unavailable check failed"
fi

# 37. root must be a JSON boolean.
if HOME="$work/root-badroot-home" "$host_python" "$root_cases" badroot --proxy "$proxy_copy" --models "$models_json"; then
    pass '37. root must be a boolean: "root": "yes", 1 and null are all parse rejections'
else
    bad "37. non-boolean root rejection check failed"
fi

# 38. The persisted tool message records root: true (and a plain message has no root key).
if HOME="$work/root-persist-home" "$host_python" "$root_cases" persisted --proxy "$proxy_copy" --models "$models_json"; then
    pass "38. the persisted tool message carries root: true and plain tool messages stay root-free"
else
    bad "38. persisted root provenance check failed"
fi

# 39. First startup bootstraps an offline private environment; failure does not block inference.
for pip_case in pip-bootstrap pip-partial-retry pip-bootstrap-fails; do
    make_sandbox "$pip_case" 1
    pip_base="$work/$pip_case"
    mkdir -p "$pip_base/home/models/Qwen3.5-9B-MLX-4bit"
    touch "$pip_base/rec/pip-missing"
    if [ "$pip_case" = pip-partial-retry ]; then
        mkdir -p "$pip_base/home/.local/share/omdroid/python/bin"
        cp "$pip_base/home/.local/bin/python3" "$pip_base/home/.local/share/omdroid/python/bin/python3"
    fi
    [ "$pip_case" != pip-bootstrap-fails ] || touch "$pip_base/rec/ensurepip-fails"
    run_case "$pip_case"
    pip_rc=$?
    if [ "$pip_rc" -ne 0 ] || [ ! -s "$pip_base/rec/engine.args" ] ||
       ! grep -qxF -- "-m venv $pip_base/home/.local/share/omdroid/python" "$pip_base/rec/python-module.calls"; then
        bad "39. offline pip preparation blocked the engine: $pip_case"
    elif [ "$pip_case" = pip-bootstrap-fails ]; then
        if grep -qF 'could not bootstrap pip' "$pip_base/stderr"; then
            pass "39. unavailable pip warns while the engine still runs"
        else
            bad "39. failed pip preparation did not report its limitation"
        fi
    else
        run_case "$pip_case"
        if [ "$?" -eq 0 ] && [ ! -e "$pip_base/rec/pip-missing" ] &&
           [ "$(grep -cxF -- "-m venv $pip_base/home/.local/share/omdroid/python" "$pip_base/rec/python-module.calls")" -eq 1 ]; then
            pass "39. offline pip bootstrap runs once and a subsequent start reuses it"
        else
            bad "39. successful pip bootstrap repeated or the next start failed"
        fi
    fi
done

# 40. The agent prompt teaches both tools: shell for the guest and device for the phone.
if "$host_python" - "$proxy_copy" <<'PY'
import importlib.util, sys

spec = importlib.util.spec_from_file_location("qds_device_prompt", sys.argv[1])
mod = importlib.util.module_from_spec(spec)
spec.loader.exec_module(mod)

prompt = mod.build_system_prompt("Owner rule.", agent_mode=True)
assert prompt.startswith("Owner rule.\n\n"), "the owner system prompt stays in front"
assert '"tool": "shell"' in prompt, "the shell schema is taught"
assert '"tool": "device"' in prompt, "the device schema is taught"
for action in mod.DEVICE_ACTIONS:
    assert "  %s " % action in prompt, action
for phrase in ('"args"', '"why"', "approval card", "com.android.settings", "Use shell for the Linux guest"):
    assert phrase in prompt, phrase
plain = mod.build_system_prompt("Be terse.", agent_mode=False)
assert plain == "Be terse." and "device" not in plain
# The prompt's device example is the schema the parser accepts.
parsed = mod.parse_agent_reply(
    '```json\n{"tool": "device", "action": "open_app", "args": {"package": "com.android.settings"},'
    ' "why": "Open Settings"}\n```')
assert parsed["tool"] == "device" and parsed["device"]["action"] == "open_app", parsed
assert parsed["reason"] == "Open Settings" and parsed["command"] is None, parsed
PY
then
    pass "40. the agent prompt teaches the shell tool and all 12 device actions with why and the approval card"
else
    bad "40. the agent prompt does not teach both tools"
fi

# 41. A device call persists as a device tool message and rebuilds through _build_upstream_messages.
if HOME="$work/device-store-home" "$host_python" - "$proxy_copy" <<'PY'
import importlib.util, sys

spec = importlib.util.spec_from_file_location("qds_device_store", sys.argv[1])
mod = importlib.util.module_from_spec(spec)
spec.loader.exec_module(mod)

store = mod.ChatStore()
chat_id = store.create(title="Device")["id"]
store.append_message(chat_id, "user", "Open Settings")
store.append_message(
    chat_id, "tool",
    command='device: open_app {"package":"com.android.settings"}',
    output='{"ok": true, "result": {"package": "com.android.settings", "label": "Settings"}}',
    status="ok", approval="approve", cwd="", protocol="json_tool", reason="Open Settings",
    tool="device", action="open_app", args={"package": "com.android.settings"},
)
chat = store.get(chat_id)
tool = [m for m in chat["messages"] if m.get("type") == "tool"][0]
assert tool["tool"] == "device" and tool["action"] == "open_app", tool
assert tool["args"] == {"package": "com.android.settings"}, tool

upstream = mod.Handler._build_upstream_messages(None, chat, agent_mode=True)
assert upstream[0]["role"] == "system" and '"tool": "device"' in upstream[0]["content"]
calls = [m["content"] for m in upstream if m["role"] == "assistant" and '"tool": "device"' in m["content"]]
assert len(calls) == 1, [m["role"] for m in upstream]
assert '"action": "open_app"' in calls[0] and '"why": "Open Settings"' in calls[0], calls[0]
results = [m["content"] for m in upstream if m["role"] == "user" and "Device action open_app executed" in m["content"]]
assert len(results) == 1, [m["content"] for m in upstream]
assert "Settings" in results[0], results[0]

# A denied or failed device call reads differently to the model, and never as success.
denied = mod.format_tool_result_for_model(
    {"tool": "device", "action": "open_app", "status": "denied", "approval": "deny",
     "output": "The user denied this device action."})
assert "denied" in denied and "Do not retry" in denied, denied
failed = mod.format_tool_result_for_model(
    {"tool": "device", "action": "torch", "status": "error",
     "output": '{"ok": false, "error": "bridge_unavailable"}'})
assert "Device action torch failed" in failed and "bridge_unavailable" in failed, failed
PY
then
    pass "41. a device call persists and rebuilds through _build_upstream_messages with its result, deny and error"
else
    bad "41. the device call does not round-trip through the upstream message builder"
fi

if [ "$fail" -eq 0 ]; then
    echo "VERDICT: PASS"
    exit 0
fi
echo "VERDICT: FAIL"
exit 1
