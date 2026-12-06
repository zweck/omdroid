#!/bin/bash
# Headless TensorFold session entry point.
# Runs as uid 1000 inside proot without a desktop stack.
# Starts the local chat proxy on 8081 and runs vulkan_tf serve on 8080, or, when the
# host wrote ~/.config/omdroid/ai-engine for a GGUF model, llama-server on the unix socket
# that file names (docs/omarchy/llamacpp-unix-socket.md).

set -u

export HOME="${HOME:-/home/omarchy}"
export USER="${USER:-omarchy}"
export LOGNAME="${LOGNAME:-omarchy}"
export LANG="${LANG:-C.UTF-8}"
export LC_ALL="${LC_ALL:-C.UTF-8}"

AI_BIN_DIR="/etc/phoshdroid/ai/bin"
export PATH="$AI_BIN_DIR:$HOME/.local/bin:/usr/local/bin:${PATH:-/usr/bin:/bin}"

# Fake root: /etc/phoshdroid/sudo is the client of the root broker, the second
# proot (-0) the host app starts next to this session (launch contract section 7).
# Relink it on every start, as the desktop session does, because an updated
# install only rewrites /etc/phoshdroid. chmod because the overlay sync only
# marks .sh and .py files executable and the client has no suffix. Nothing is
# linked when the client is absent, so a dangling sudo never appears on PATH.
if [ -f /etc/phoshdroid/sudo ]; then
    chmod 755 /etc/phoshdroid/sudo 2>/dev/null
    mkdir -p /usr/local/bin 2>/dev/null
    ln -sfn /etc/phoshdroid/sudo /usr/local/bin/sudo 2>/dev/null ||
        echo "omdroid-ai: could not link /usr/local/bin/sudo; root commands are unavailable" >&2
fi

# Honour OMDROID_GPU from the host instead of silently overriding the Vulkan ICD.
# Software mode drops the KGSL ICD; kgsl or an unset value keeps any caller-supplied
# VK_ICD_FILENAMES and otherwise defaults to the bundled freedreno ICD.
case "${OMDROID_GPU:-}" in
    software)
        unset VK_ICD_FILENAMES
        ;;
    kgsl|"")
        export VK_ICD_FILENAMES="${VK_ICD_FILENAMES:-/opt/omarchy-android/mesa/freedreno_icd.json}"
        ;;
    *)
        echo "omdroid-ai: unsupported OMDROID_GPU value: $OMDROID_GPU (expected kgsl or software)" >&2
        exit 1
        ;;
esac
export VULKAN_TF_PREFILL_CHUNK=8
export VULKAN_TF_NO_VISION=1
export VULKAN_TF_NO_PACK=1

MODELS_DIR="$HOME/models"
MODEL_CONFIG="$HOME/.config/omdroid/ai-model"
DEFAULT_MODEL_9B="Qwen3.5-9B-MLX-4bit"
FALLBACK_MODEL_2B="Qwen3.5-2B-MLX-4bit"
PROXY_SCRIPT="/etc/phoshdroid/ai/qwen-demo-server.py"

# Backend. The host writes ENGINE_CONF only for a llama.cpp model and deletes it for a
# TensorFold one, so without the file everything below is the TensorFold path as it was.
# The file is read line by line, never sourced: backend=, port= (the TCP fallback port), env=GGML_MOE_*=value
# (nothing else is exported) and arg= (one llama-server argument per line, in order).
ENGINE_CONF="$HOME/.config/omdroid/ai-engine"
BACKEND="tensorfold"
ENGINE_PORT=8080
LLAMA_ARGS=()
if [ -f "$ENGINE_CONF" ]; then
    while IFS= read -r line || [ -n "$line" ]; do
        case "$line" in
            ""|"#"*) ;;
            backend=*) BACKEND="${line#backend=}" ;;
            port=*) ENGINE_PORT="${line#port=}" ;;
            env=GGML_MOE_*=*)
                kv="${line#env=}"
                case "${kv%%=*}" in
                    *[!A-Z0-9_]*) echo "omdroid-ai: ignoring invalid key in $ENGINE_CONF: ${kv%%=*}" >&2 ;;
                    *) export "$kv" ;;
                esac
                ;;
            arg=*) LLAMA_ARGS+=("${line#arg=}") ;;
            *) echo "omdroid-ai: ignoring unknown line in $ENGINE_CONF: $line" >&2 ;;
        esac
    done < "$ENGINE_CONF"
    if [ "$BACKEND" != "llamacpp" ]; then
        echo "omdroid-ai: unsupported backend in $ENGINE_CONF: $BACKEND (expected llamacpp)" >&2
        exit 1
    fi
    case "$ENGINE_PORT" in
        ""|*[!0-9]*)
            echo "omdroid-ai: invalid port in $ENGINE_CONF: $ENGINE_PORT" >&2
            exit 1
            ;;
    esac
fi

# Engine transport. llama-server listens on an AF_UNIX socket by default because loopback TCP to a
# server inside the guest hangs on the phone (docs/omarchy/llamacpp-unix-socket.md).
# OMDROID_AI_ENGINE_TRANSPORT=tcp is the explicit fallback for a desktop guest, where loopback is
# fine: the launch is rewritten to 127.0.0.1 on the port named in the launch file.
ENGINE_TRANSPORT="${OMDROID_AI_ENGINE_TRANSPORT:-unix}"
case "$ENGINE_TRANSPORT" in
    unix|tcp) ;;
    *)
        echo "omdroid-ai: unsupported OMDROID_AI_ENGINE_TRANSPORT: $ENGINE_TRANSPORT (expected unix or tcp)" >&2
        exit 1
        ;;
esac
ENGINE_SOCKET=""
ENGINE_CLIENT="http://127.0.0.1:$ENGINE_PORT"
ENGINE_DESC="127.0.0.1:$ENGINE_PORT"

if [ -f "$AI_BIN_DIR/vulkan_tf" ] && [ ! -x "$AI_BIN_DIR/vulkan_tf" ]; then
    chmod 755 "$AI_BIN_DIR/vulkan_tf" 2>/dev/null || true
fi

TF_BIN="$(command -v vulkan_tf 2>/dev/null || true)"
if [ -z "$TF_BIN" ] || [ ! -x "$TF_BIN" ]; then
    echo "omdroid-ai: engine binary not found: looked for vulkan_tf in $AI_BIN_DIR, $HOME/.local/bin and /usr/local/bin" >&2
    exit 1
fi

MODEL_CHOICE=""
MODEL_FROM_CONFIG=0
if [ -f "$MODEL_CONFIG" ]; then
    IFS= read -r raw_choice < "$MODEL_CONFIG" || true
    raw_choice="${raw_choice%$'\r'}"
    raw_choice="${raw_choice#"${raw_choice%%[![:space:]]*}"}"
    raw_choice="${raw_choice%"${raw_choice##*[![:space:]]}"}"
    if [ -n "$raw_choice" ]; then
        MODEL_CHOICE="$raw_choice"
        MODEL_FROM_CONFIG=1
    fi
fi

if [ "$MODEL_FROM_CONFIG" -eq 1 ]; then
    case "$MODEL_CHOICE" in
        */*|.|..)
            echo "omdroid-ai: invalid model name in $MODEL_CONFIG: $MODEL_CHOICE" >&2
            exit 1
            ;;
    esac
    MODEL_DIR="$MODELS_DIR/$MODEL_CHOICE"
    if [ ! -d "$MODEL_DIR" ]; then
        echo "omdroid-ai: model directory not found: $MODEL_DIR" >&2
        exit 1
    fi
else
    if [ -d "$MODELS_DIR/$DEFAULT_MODEL_9B" ]; then
        MODEL_CHOICE="$DEFAULT_MODEL_9B"
        MODEL_DIR="$MODELS_DIR/$DEFAULT_MODEL_9B"
    elif [ -d "$MODELS_DIR/$FALLBACK_MODEL_2B" ]; then
        MODEL_CHOICE="$FALLBACK_MODEL_2B"
        MODEL_DIR="$MODELS_DIR/$FALLBACK_MODEL_2B"
    else
        echo "omdroid-ai: model directory not found: $MODELS_DIR/$DEFAULT_MODEL_9B (fallback $MODELS_DIR/$FALLBACK_MODEL_2B also missing)" >&2
        exit 1
    fi
fi

LLAMA_BIN=""
if [ "$BACKEND" = "llamacpp" ]; then
    if [ -f "$AI_BIN_DIR/llama-server" ] && [ ! -x "$AI_BIN_DIR/llama-server" ]; then
        chmod 755 "$AI_BIN_DIR/llama-server" 2>/dev/null || true
    fi
    LLAMA_BIN="$(command -v llama-server 2>/dev/null || true)"
    if [ -z "$LLAMA_BIN" ] || [ ! -x "$LLAMA_BIN" ]; then
        echo "omdroid-ai: engine binary not found: looked for llama-server in $AI_BIN_DIR, $HOME/.local/bin and /usr/local/bin" >&2
        exit 1
    fi
    # The expert pager maps experts at 4 KiB boundaries and aborts at load on larger
    # pages. The app refuses first; this covers every other way in.
    page_size="$(getconf PAGESIZE 2>/dev/null || python3 -c "import os; print(os.sysconf(\"SC_PAGESIZE\"))" 2>/dev/null || true)"
    if [ "$page_size" != "4096" ]; then
        echo "omdroid-ai: refusing to start llama-server: the kernel page size is ${page_size:-unknown} bytes and the expert pager in this build only works with 4096-byte pages" >&2
        exit 1
    fi
    # -lm mmap -nr keeps the weights on the file mapping: without -nr the CPU repack
    # copies K-quant experts into RAM (an OOM for a model larger than RAM) and the
    # pager registers nothing. Refuse a launch file that lost either.
    has_nr=0
    has_mmap=0
    model_arg=""
    prev=""
    for a in "${LLAMA_ARGS[@]}"; do
        case "$a" in -nr|--no-repack) has_nr=1 ;; esac
        if [ "$prev" = "-lm" ] && [ "$a" = "mmap" ]; then has_mmap=1; fi
        if [ "$prev" = "-m" ]; then model_arg="$a"; fi
        prev="$a"
    done
    if [ "$has_nr" -ne 1 ] || [ "$has_mmap" -ne 1 ]; then
        echo "omdroid-ai: refusing to start llama-server without -lm mmap -nr in $ENGINE_CONF" >&2
        exit 1
    fi
    if [ -z "$model_arg" ] || [ ! -f "$model_arg" ]; then
        echo "omdroid-ai: GGUF not found: ${model_arg:-no -m argument in $ENGINE_CONF}" >&2
        exit 1
    fi
    # The socket path travels as the --host argument, which is where llama.cpp itself decides
    # between a TCP address and a unix socket. The proxy is pointed at the same place.
    engine_host=""
    has_port_arg=0
    prev=""
    for a in "${LLAMA_ARGS[@]}"; do
        [ "$prev" = "--host" ] && engine_host="$a"
        [ "$a" = "--port" ] && has_port_arg=1
        prev="$a"
    done
    if [ "$ENGINE_TRANSPORT" = "tcp" ]; then
        tcp_args=()
        skip_next=0
        for a in "${LLAMA_ARGS[@]}"; do
            if [ "$skip_next" -eq 1 ]; then skip_next=0; continue; fi
            case "$a" in
                --host|--port) skip_next=1 ;;
                *) tcp_args+=("$a") ;;
            esac
        done
        LLAMA_ARGS=("${tcp_args[@]}" --host 127.0.0.1 --port "$ENGINE_PORT")
    else
        case "$engine_host" in
            /*) ;;
            *)
                echo "omdroid-ai: --host in $ENGINE_CONF is not a unix socket path: ${engine_host:-missing} (set OMDROID_AI_ENGINE_TRANSPORT=tcp for loopback TCP)" >&2
                exit 1
                ;;
        esac
        if [ "$has_port_arg" -eq 1 ]; then
            echo "omdroid-ai: refusing --port in a unix socket launch ($ENGINE_CONF); set OMDROID_AI_ENGINE_TRANSPORT=tcp for loopback TCP" >&2
            exit 1
        fi
        ENGINE_SOCKET="$engine_host"
        ENGINE_CLIENT="unix:$ENGINE_SOCKET"
        ENGINE_DESC="unix:$ENGINE_SOCKET"
        # A socket file left by a killed session must not survive into this one.
        rm -f "$ENGINE_SOCKET"
    fi
fi

STATE_DIR="$HOME/.local/state/omdroid"
mkdir -p "$STATE_DIR"

# Resident engine control (docs/omarchy/llamacpp-backend.md, "Warm engine"). The proxy decides when
# the engine has been idle and writes engine.release; this script stops llama-server and waits, then
# relaunches it when the proxy writes engine.want for the next message. The files are the whole
# interface, so neither side needs a handle on the other process.
ENGINE_CONTROL="$STATE_DIR/engine"
ENGINE_PID_FILE="$ENGINE_CONTROL/engine.pid"
ENGINE_WANT_FILE="$ENGINE_CONTROL/engine.want"
ENGINE_RELEASE_FILE="$ENGINE_CONTROL/engine.release"
mkdir -p "$ENGINE_CONTROL"
rm -f "$ENGINE_PID_FILE" "$ENGINE_WANT_FILE" "$ENGINE_RELEASE_FILE"

# Idle release, in seconds: OMDROID_AI_ENGINE_IDLE_TIMEOUT_S, else ~/.config/omdroid/ai-engine-idle,
# else 900 (fifteen minutes). 0 keeps the engine resident for the whole session.
ENGINE_IDLE_TIMEOUT="${OMDROID_AI_ENGINE_IDLE_TIMEOUT_S:-}"
if [ -z "$ENGINE_IDLE_TIMEOUT" ]; then
    ENGINE_IDLE_FILE="$HOME/.config/omdroid/ai-engine-idle"
    if [ -f "$ENGINE_IDLE_FILE" ]; then
        IFS= read -r ENGINE_IDLE_TIMEOUT < "$ENGINE_IDLE_FILE" || true
        ENGINE_IDLE_TIMEOUT="${ENGINE_IDLE_TIMEOUT%$'\r'}"
        ENGINE_IDLE_TIMEOUT="${ENGINE_IDLE_TIMEOUT#"${ENGINE_IDLE_TIMEOUT%%[![:space:]]*}"}"
        ENGINE_IDLE_TIMEOUT="${ENGINE_IDLE_TIMEOUT%"${ENGINE_IDLE_TIMEOUT##*[![:space:]]}"}"
    fi
fi
case "$ENGINE_IDLE_TIMEOUT" in
    ""|*[!0-9]*) ENGINE_IDLE_TIMEOUT=900 ;;
esac
UI_LOG="$STATE_DIR/ai-ui.log"
AI_LOG="$STATE_DIR/ai.log"

# Keep Agent packages in a private environment. Arch marks its system Python as externally
# managed, so ensurepip against that interpreter fails even with the bundled offline wheel.
# venv uses that same wheel offline and leaves the packaged Python files unchanged. Retry a
# partial environment, and keep inference available if preparation fails.
PYTHON_ENV="$HOME/.local/share/omdroid/python"
if "$PYTHON_ENV/bin/python3" -m pip --version >/dev/null 2>&1 ||
    { python3 -m venv "$PYTHON_ENV" >> "$STATE_DIR/python-bootstrap.log" 2>&1 &&
      "$PYTHON_ENV/bin/python3" -m pip --version >/dev/null 2>&1; }; then
    export VIRTUAL_ENV="$PYTHON_ENV"
    export PATH="$PYTHON_ENV/bin:$PATH"
else
    echo "omdroid-ai: could not bootstrap pip; python package installs are unavailable (see $STATE_DIR/python-bootstrap.log)" >&2
fi

# The proxy also listens on a unix socket in the session runtime dir, the only transport a guest
# client can use on the phone; the TCP listener on 8081 stays for the desktop guest and the app.
PROXY_SOCKET="${XDG_RUNTIME_DIR:-/run/user/1000}/omdroid-proxy.sock"
PROXY_ARGS=(--port 8081 --engine "$ENGINE_CLIENT" --unix-socket "$PROXY_SOCKET")
if [ "$BACKEND" = "llamacpp" ]; then
    PROXY_ARGS+=(--engine-control "$ENGINE_CONTROL" --engine-idle-timeout "$ENGINE_IDLE_TIMEOUT")
fi
python3 "$PROXY_SCRIPT" "${PROXY_ARGS[@]}" > "$UI_LOG" 2>&1 &
PROXY_PID=$!

ENGINE_PID=""
TEE_PID=""
RELEASE_WATCH_PID=""
cleanup() {
    if [ -n "$RELEASE_WATCH_PID" ]; then
        kill "$RELEASE_WATCH_PID" 2>/dev/null || true
        wait "$RELEASE_WATCH_PID" 2>/dev/null || true
    fi
    if [ -n "$ENGINE_PID" ]; then
        kill "$ENGINE_PID" 2>/dev/null || true
        wait "$ENGINE_PID" 2>/dev/null || true
    fi
    exec 4>&- 2>/dev/null || true
    if [ -n "$TEE_PID" ]; then
        wait "$TEE_PID" 2>/dev/null || true
    fi
    if [ -n "${PROXY_PID:-}" ]; then
        kill "$PROXY_PID" 2>/dev/null || true
        wait "$PROXY_PID" 2>/dev/null || true
    fi
}
trap cleanup EXIT
trap "exit 130" INT
trap "exit 143" TERM

# Tee engine output to ai.log while keeping cleanup traps active so the chat
# proxy always exits when the engine ends or receives a signal.
exec 3>&1
exec 4> >(tee "$AI_LOG" >&3 3>&-)
TEE_PID=$!
exec 3>&-

ENGINE_RC=0
if [ "$BACKEND" = "llamacpp" ]; then
    echo "omdroid-ai: llama-server for $MODEL_CHOICE on $ENGINE_DESC, pager pool ${GGML_MOE_POOL:-unset}, idle release ${ENGINE_IDLE_TIMEOUT}s" >&4
    # The engine is resident: started once here, kept across messages and chats, never restarted per
    # request. It is only stopped when the proxy says it has been idle, and this loop relaunches it
    # when the next message asks for it. A death nobody asked for is a crash, and ends the session
    # exactly as before.
    while :; do
        rm -f "$ENGINE_WANT_FILE"
        (
            exec 4>&-
            exec "$LLAMA_BIN" "${LLAMA_ARGS[@]}"
        ) >&4 2>&1 &
        ENGINE_PID=$!
        printf '%s\n' "$ENGINE_PID" > "$ENGINE_PID_FILE"
        (
            while [ ! -f "$ENGINE_RELEASE_FILE" ]; do sleep 1; done
            kill -TERM "$ENGINE_PID" 2>/dev/null || true
        ) &
        RELEASE_WATCH_PID=$!
        wait "$ENGINE_PID"
        ENGINE_RC=$?
        ENGINE_PID=""
        rm -f "$ENGINE_PID_FILE"
        kill "$RELEASE_WATCH_PID" 2>/dev/null || true
        wait "$RELEASE_WATCH_PID" 2>/dev/null || true
        RELEASE_WATCH_PID=""
        [ -f "$ENGINE_RELEASE_FILE" ] || break
        rm -f "$ENGINE_RELEASE_FILE"
        echo "omdroid-ai: engine released after ${ENGINE_IDLE_TIMEOUT}s without a message (exit $ENGINE_RC); waiting for the next one" >&4
        while [ ! -f "$ENGINE_WANT_FILE" ]; do sleep 1; done
        rm -f "$ENGINE_WANT_FILE"
        echo "omdroid-ai: a message needs the engine; relaunching llama-server" >&4
    done
else
    (
        exec 4>&-
        exec "$TF_BIN" serve "$MODEL_DIR" \
            --no-pack \
            --max-context 2048 \
            --host 127.0.0.1 \
            --port 8080
    ) >&4 2>&1 &
    ENGINE_PID=$!
    exec 4>&-
    wait "$ENGINE_PID"
    ENGINE_RC=$?
    ENGINE_PID=""
fi
exec 4>&-
if [ "$BACKEND" = "llamacpp" ] && [ "$ENGINE_RC" -eq 137 ]; then
    echo "omdroid-ai: llama-server was killed (SIGKILL), most likely by the low-memory killer: lower pager.pool for this model in models.json or close other apps" >&2
fi
exit "$ENGINE_RC"
