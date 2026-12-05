#!/bin/bash
# bench_variant.sh key=value... (tag,pool,bias,readers,threads,ctx,lm,kv,np,plan,cool)
set -u
for opt in "$@"; do case $opt in *=*) declare "${opt%%=*}=${opt#*=}";; *) echo "BAD ARG $opt" >&2; exit 2;; esac; done
TAG=${tag:?}; POOL=${pool:-32}; BIAS=${bias:-0.005}; READERS=${readers:-4}
THREADS=${threads:-4}; CTX=${ctx:-2048}; LM=${lm:-mmap}; KV=${kv:--}; NP=${np:-1}
PLAN=${plan:-plan_full.json}; COOL=${cool:-60}
B=/home/omarchy/bench
MODEL=/home/omarchy/models/Qwen4-35B-A3B-UD-IQ2_XXS-GGUF/Qwen4-35B-A3B-UD-IQ2_XXS-00001-of-00002.gguf
SOCK=/run/user/1000/bench.sock
LOG=$B/$TAG.server.log
RES=$B/results.jsonl
export GGML_MOE_PAGER=1 GGML_MOE_POOL=$POOL GGML_MOE_BIAS=$BIAS GGML_MOE_READERS=$READERS
export HOME=/home/omarchy
rm -f $SOCK
ARGS=(-m $MODEL -lm $LM -nr -ub 8 -cram 0 --no-warmup -fit off -rea off -c $CTX -t $THREADS -np $NP --host $SOCK)
if [ "$KV" != "-" ]; then ARGS+=(-ctk $KV -ctv $KV); fi
find_srv() { for d in /proc/[0-9]*; do [ "$(cat $d/comm 2>/dev/null)" = "llama-server" ] && echo ${d#/proc/}; done; }
for p in $(find_srv); do
  if tr '\0' ' ' < /proc/$p/cmdline 2>/dev/null | grep -q "bench.sock"; then
    echo "{\"tag\":\"$TAG\",\"event\":\"stale_reaped\",\"pid\":$p}" >> $RES
    kill -KILL $p 2>/dev/null
  fi
done
sleep 2
T0=$(date +%s.%N)
/home/omarchy/llama/llama-server "${ARGS[@]}" > $LOG 2>&1 &
SRV=$!
echo "{\"tag\":\"$TAG\",\"event\":\"spawn\",\"pool\":$POOL,\"bias\":$BIAS,\"readers\":$READERS,\"threads\":$THREADS,\"ctx\":$CTX,\"lm\":\"$LM\",\"kv\":\"$KV\",\"np\":$NP,\"plan\":\"$PLAN\",\"ts\":$T0,\"pid\":$SRV}" >> $RES
( while kill -0 $SRV 2>/dev/null; do
    for p in $(find_srv); do
      rss=$(awk '/VmRSS/{print $2}' /proc/$p/status 2>/dev/null)
      echo "$(date +%s) rss_kb=$rss pid=$p" >> $B/$TAG.rss
    done
    sleep 5
  done ) &
SAMPLER=$!
ok=0
for i in $(seq 1 150); do
  if ! kill -0 $SRV 2>/dev/null; then break; fi
  if curl -s -m 2 --unix-socket $SOCK http://localhost/health 2>/dev/null | grep -q ok; then ok=1; break; fi
  sleep 2
done
T1=$(date +%s.%N)
LOAD=$(python3 -c "print(round($T1-$T0,1))")
echo "{\"tag\":\"$TAG\",\"event\":\"ready\",\"ok\":$ok,\"load_s\":$LOAD}" >> $RES
if [ "$ok" = "1" ]; then
  python3 $B/ttft_client.py $SOCK $B/$PLAN "$TAG" > $B/$TAG.requests.jsonl 2> $B/$TAG.client.err
  cat $B/$TAG.requests.jsonl >> $RES
else
  tail -c 400 $LOG | tr -d '\b' >> $B/$TAG.client.err
fi
for p in $(find_srv); do
  hwm=$(awk '/VmHWM/{print $2}' /proc/$p/status 2>/dev/null)
  rss=$(awk '/VmRSS/{print $2}' /proc/$p/status 2>/dev/null)
  rb=$(awk '/^read_bytes/{print $2}' /proc/$p/io 2>/dev/null)
  rc=$(awk '/^rchar/{print $2}' /proc/$p/io 2>/dev/null)
  echo "{\"tag\":\"$TAG\",\"event\":\"postrun\",\"pid\":$p,\"hwm_kb\":$hwm,\"rss_kb\":$rss,\"io_read_bytes\":$rb,\"io_rchar\":$rc}" >> $RES
done
kill -0 $SRV 2>/dev/null && kill -TERM $SRV
for i in $(seq 1 30); do kill -0 $SRV 2>/dev/null || break; sleep 1; done
kill -0 $SRV 2>/dev/null && kill -KILL $SRV
kill $SAMPLER 2>/dev/null
sleep 4
echo "{\"tag\":\"$TAG\",\"event\":\"end\",\"ts\":$(date +%s.%N)}" >> $RES
sleep $COOL
