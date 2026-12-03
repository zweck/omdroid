#!/bin/bash
# Headless TensorFold session entry point.
# Runs as uid 1000 inside proot without a desktop stack.
# Starts the local chat proxy on 8081 and runs vulkan_tf serve on 8080.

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

STATE_DIR="$HOME/.local/state/omdroid"
mkdir -p "$STATE_DIR"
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

python3 "$PROXY_SCRIPT" --port 8081 --engine http://127.0.0.1:8080 \
    > "$UI_LOG" 2>&1 &
PROXY_PID=$!

ENGINE_PID=""
TEE_PID=""
cleanup() {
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
rc=$?
ENGINE_PID=""
exit "$rc"
