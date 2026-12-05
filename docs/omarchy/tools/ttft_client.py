
import json, socket, sys, time

def request(sockpath, payload):
    body = json.dumps(payload).encode()
    req = (b"POST /v1/chat/completions HTTP/1.1\r\nHost: localhost\r\n"
           b"Content-Type: application/json\r\nAccept: text/event-stream\r\n"
           b"Content-Length: " + str(len(body)).encode() + b"\r\nConnection: close\r\n\r\n") + body
    s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    tc0 = time.time()
    s.connect(sockpath)
    tc1 = time.time()
    t0 = time.time()
    s.sendall(req)
    buf = b""; headers_done = False
    first = last = None; ndeltas = 0; usage = None; timings = None; finish = None
    while True:
        chunk = s.recv(65536)
        if not chunk:
            break
        now = time.time()
        buf += chunk
        if not headers_done:
            i = buf.find(b"\r\n\r\n")
            if i >= 0:
                headers_done = True
                buf = buf[i+4:]
        if headers_done:
            while b"\n" in buf:
                line, buf = buf.split(b"\n", 1)
                line = line.strip()
                if not line.startswith(b"data:"):
                    continue
                data = line[5:].strip()
                if data == b"[DONE]":
                    continue
                try:
                    obj = json.loads(data)
                except Exception:
                    continue
                if obj.get("timings"):
                    timings = obj["timings"]
                if obj.get("usage"):
                    usage = obj["usage"]
                ch = obj.get("choices") or []
                if ch:
                    if ch[0].get("finish_reason"):
                        finish = ch[0]["finish_reason"]
                    d = (ch[0].get("delta") or {}).get("content")
                    if d:
                        if first is None:
                            first = now
                        last = now
                        ndeltas += 1
    t1 = time.time()
    s.close()
    out = {
        "ttft_ms": None if first is None else round((first - t0) * 1000.0, 1),
        "total_ms": round((t1 - t0) * 1000.0, 1),
        "connect_ms": round((tc1 - tc0) * 1000.0, 2),
        "deltas": ndeltas,
        "finish": finish,
        "usage": usage,
        "timings": timings,
        "ok": first is not None,
    }
    return out

def main():
    sock = sys.argv[1]
    plan = json.load(open(sys.argv[2]))
    tag = sys.argv[3] if len(sys.argv) > 3 else "unknown"
    for rq in plan["requests"]:
        payload = {
            "messages": [{"role": "user", "content": rq["prompt"]}],
            "max_tokens": rq.get("max_tokens", 12),
            "temperature": 0.0,
            "stream": True,
            "stream_options": {"include_usage": True},
            "cache_prompt": rq.get("cache_prompt", True),
            "ignore_eos": rq.get("ignore_eos", True),
        }
        res = request(sock, payload)
        res["tag"] = tag
        res["label"] = rq["label"]
        res["cache_prompt_req"] = payload["cache_prompt"]
        print(json.dumps(res), flush=True)

main()
