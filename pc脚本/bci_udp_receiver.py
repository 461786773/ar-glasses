import argparse
import csv
import json
import os
import socket
import time
from collections import Counter
from datetime import datetime

ap = argparse.ArgumentParser(description="BCI UDP receiver")
ap.add_argument("-p", "--port", type=int, default=9000, help="UDP port, default 9000")
ap.add_argument("-d", "--dir", default=".", help="save dir, default current dir")
ap.add_argument("-q", "--quiet", action="store_true", help="do not print each packet")
args = ap.parse_args()

os.makedirs(args.dir, exist_ok=True)
stamp = time.strftime("%Y%m%d_%H%M%S")


def path(name):
    return os.path.join(args.dir, name + "_" + stamp)


jsonl_path = path("bci") + ".jsonl"
result_path = path("bci_result") + ".csv"
raw_path = path("bci_raw") + ".csv"
raw_frames_path = path("bci_raw_frames") + ".csv"
summary_path = path("bci_summary") + ".txt"

jsonl = open(jsonl_path, "w", encoding="utf-8")
res_f = open(result_path, "w", newline="", encoding="utf-8")
raw_f = open(raw_path, "w", newline="", encoding="utf-8")
frames_f = open(raw_frames_path, "w", newline="", encoding="utf-8")
res_w, raw_w, frames_w = csv.writer(res_f), csv.writer(raw_f), csv.writer(frames_f)
res_w.writerow(["recv_time", "seq", "tick", "quality", "emotion", "confidence", "artifact", "valid"])
raw_w.writerow(["recv_time", "seq", "t_ms", "value"])
frames_w.writerow(["recv_time", "seq", "tick", "rate", "sample_count", "samples"])

sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
sock.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 4 * 1024 * 1024)
sock.bind(("0.0.0.0", args.port))
sock.settimeout(1.0)  # let Ctrl+C work on Windows

last_seq = {"result": None, "raw": None}
lost = {"result": 0, "raw": 0}
count = {"result": 0, "raw": 0}
quality_counts = Counter()
valid_emotions = []
sample_count = 0
sample_min = None
sample_max = None
sender_endpoints = set()
started_at = time.time()
last_flush = time.time()
print("listening on UDP %d, saving to %s" % (args.port, os.path.abspath(args.dir)))

try:
    while True:
        try:
            data, addr = sock.recvfrom(65535)
        except socket.timeout:
            data = None
        now = time.time()
        if now - last_flush > 2:
            for f in (jsonl, res_f, raw_f, frames_f):
                f.flush()
            last_flush = now
        if data is None:
            continue

        try:
            m = json.loads(data.decode("utf-8"))
            t, seq = m.get("type"), m.get("seq")
        except (ValueError, UnicodeDecodeError, AttributeError):
            print("bad packet:", addr, len(data))
            continue
        if t not in count:
            print("unknown type:", t)
            continue

        prev = last_seq[t]
        if isinstance(seq, int):
            if prev is not None:
                if seq > prev + 1:
                    lost[t] += seq - prev - 1
                elif seq <= prev:
                    print("[%s] out of order or duplicate seq=%s prev=%s" % (t, seq, prev))
            last_seq[t] = seq
        count[t] += 1
        sender_endpoints.add((addr[0], addr[1]))

        rec = {"recv": now, "from": addr[0]}
        rec.update(m)
        jsonl.write(json.dumps(rec, ensure_ascii=False) + "\n")

        if t == "result":
            quality = m.get("quality")
            if quality is not None:
                quality_counts[str(quality)] += 1
            emotion = m.get("emotion")
            if m.get("valid") is True and isinstance(emotion, (int, float)):
                valid_emotions.append(emotion)
            res_w.writerow(["%.3f" % now, seq, m.get("tick"), m.get("quality"), m.get("emotion"),
                            m.get("confidence"), m.get("artifact"), m.get("valid")])
            if not args.quiet:
                print("[result] seq=%s quality=%s emotion=%s confidence=%s artifact=%s valid=%s lost=%d" % (
                    seq, m.get("quality"), m.get("emotion"), m.get("confidence"),
                    m.get("artifact"), m.get("valid"), lost["result"]))
        else:
            rate = m.get("rate") or 512
            tick = m.get("tick") or 0
            samples = m.get("samples") or []
            frames_w.writerow([
                "%.3f" % now,
                seq,
                tick,
                rate,
                len(samples),
                json.dumps(samples, ensure_ascii=False, separators=(",", ":")),
            ])
            for i, v in enumerate(samples):
                raw_w.writerow(["%.3f" % now, seq, tick + i * 1000 / rate, v])
                if isinstance(v, (int, float)):
                    sample_count += 1
                    sample_min = v if sample_min is None else min(sample_min, v)
                    sample_max = v if sample_max is None else max(sample_max, v)
            if not args.quiet:
                print("[raw]    seq=%s n=%d %dB lost=%d" % (seq, len(samples), len(data), lost["raw"]))
except KeyboardInterrupt:
    pass
finally:
    for f in (jsonl, res_f, raw_f, frames_f):
        f.flush()
        f.close()

    ended_at = time.time()
    if valid_emotions:
        emotion_stats = "count=%d, min=%s, max=%s, avg=%.3f" % (
            len(valid_emotions), min(valid_emotions), max(valid_emotions),
            sum(valid_emotions) / len(valid_emotions),
        )
    else:
        emotion_stats = "count=0"

    if sample_count:
        sample_stats = "count=%d, min=%s, max=%s" % (sample_count, sample_min, sample_max)
    else:
        sample_stats = "count=0"

    with open(summary_path, "w", encoding="utf-8") as summary:
        summary.write("BCI UDP 接收汇总\n")
        summary.write("开始时间：%s\n" % datetime.fromtimestamp(started_at).astimezone().isoformat(timespec="seconds"))
        summary.write("结束时间：%s\n" % datetime.fromtimestamp(ended_at).astimezone().isoformat(timespec="seconds"))
        summary.write("运行时长：%.1f 秒\n" % (ended_at - started_at))
        summary.write("\n接收包数\n")
        summary.write("result：%d\n" % count["result"])
        summary.write("raw：%d\n" % count["raw"])
        summary.write("合计：%d\n" % sum(count.values()))
        summary.write("\n序号缺口估算\n")
        summary.write("result：%d\n" % lost["result"])
        summary.write("raw：%d\n" % lost["raw"])
        summary.write("\nquality 统计\n")
        if quality_counts:
            for quality, quality_count in sorted(quality_counts.items()):
                summary.write("quality=%s：%d 包\n" % (quality, quality_count))
        else:
            summary.write("无 result 包\n")
        summary.write("\n有效情绪统计\n")
        summary.write(emotion_stats + "\n")
        summary.write("\n原始采样值范围\n")
        summary.write(sample_stats + "\n")
        summary.write("\n发送端\n")
        if sender_endpoints:
            for ip, port in sorted(sender_endpoints):
                summary.write("%s:%d\n" % (ip, port))
        else:
            summary.write("未收到数据包\n")

    print("done. lost:", lost, "received:", count)
    print("saved:", jsonl_path, result_path, raw_path, raw_frames_path, summary_path)
