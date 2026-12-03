#!/bin/bash
set -euo pipefail
python3 - <<'PY'
import os, signal, subprocess, sys, time

start = time.monotonic()
# Exercise ordinary fork/exec/exit reaping and thread-leader handover on exec.
for iteration in range(30):
    status = iteration % 4
    result = subprocess.run(['/bin/bash', '-c', 'exit "$1"', 'child', str(status)], timeout=5)
    assert result.returncode == status, (iteration, result.returncode)
for iteration in range(10):
    program = 'import os,threading,time; threading.Thread(target=lambda: os.execv("/bin/true", ["true"])).start(); time.sleep(10)'
    result = subprocess.run([sys.executable, '-c', program], timeout=5)
    assert result.returncode == 0, result.returncode
children = [subprocess.Popen(['/bin/sleep', '20']) for _ in range(8)]
for child in children:
    child.send_signal(signal.SIGTERM)
for child in children:
    assert child.wait(timeout=5) == -signal.SIGTERM
# Preserve the newer shadow-pipe behavior, including early-reader exit.
result = subprocess.run(['/bin/bash', '-c', 'yes | head -n 1'], capture_output=True, timeout=5)
assert result.returncode == 0 and result.stdout == b'y\n', result
result = subprocess.run(['/bin/bash', '-c', 'read -r line < <(printf "a\\n"); test "$line" = a'], capture_output=True, timeout=5)
assert result.returncode == 0, result
print('LIFECYCLE_PASS children=30 thread_exec=10 signal_exit=8 pipelines=2 seconds=%.3f' % (time.monotonic()-start), flush=True)
PY
