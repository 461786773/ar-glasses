#!/usr/bin/env python3
"""
伪造眼镜端 TCP 服务，只为了在 Pad 上验证「握手 → 帧头 → 解码 → 上屏」这一段。

它按《G520-眼镜端投屏-方案与开发交接》§7.1–§7.3 发字节：
    Pad  → 眼镜：  "G520CAST 1 <token>\\n"
    眼镜 → Pad：   {"w":..,"h":..,"fps":..,"codec":"avc1"}\\n
    config 帧：    {"w":..,"h":..,"fps":..,"sps":"<base64>","pps":"<base64>"}
    video 帧：     16 字节大端头 + 单个 Annex-B 访问单元

不做鉴权校验（token 只打印），不处理多观众，仅供联调。

用法：
    python3 fake_glasses.py --h264 stream.h264 [--port 8090] [--fps 30] [--loop]
"""

import argparse
import base64
import json
import socket
import struct
import time

TYPE_CONFIG, TYPE_VIDEO, TYPE_END = 1, 2, 3
FLAG_KEYFRAME = 1


def split_nals(data):
    """按起始码切出 (nal_type, nal_bytes)，nal_bytes 去掉起始码。"""
    starts = []
    i = 0
    n = len(data)
    while i + 2 < n:
        if data[i] == 0 and data[i + 1] == 0 and data[i + 2] == 1:
            starts.append(i + 3)
            i += 3
        else:
            i += 1
    out = []
    for idx, s in enumerate(starts):
        end = starts[idx + 1] - 3 if idx + 1 < len(starts) else n
        if end > s:
            out.append((data[s] & 0x1F, data[s:end]))
    return out


class BitReader:
    def __init__(self, buf):
        self.buf = buf
        self.pos = 0

    def u(self, k):
        v = 0
        for _ in range(k):
            byte = self.buf[self.pos >> 3]
            bit = (byte >> (7 - (self.pos & 7))) & 1
            v = (v << 1) | bit
            self.pos += 1
        return v

    def ue(self):
        zeros = 0
        while self.u(1) == 0:
            zeros += 1
            if zeros > 32:
                return 0
        return (1 << zeros) - 1 + self.u(zeros)


def first_mb_in_slice(nal):
    """slice 头的第一个 ue(v)；nal 已去掉起始码，首位是 nal header。"""
    if len(nal) < 2:
        return 0
    return BitReader(nal[1:]).ue()


def split_aus(data):
    """把 Annex-B 流切成访问单元；每个 AU 至少含一个 VCL NAL。"""
    nals = split_nals(data)
    sps = pps = None
    for nal_type, nal in nals:
        if nal_type == 7 and sps is None:
            sps = nal
        elif nal_type == 8 and pps is None:
            pps = nal

    aus = []
    cur = []
    saw_vcl = False
    for nal_type, nal in nals:
        is_vcl = 1 <= nal_type <= 5
        # 新的 VCL 且 first_mb_in_slice == 0：上一帧结束
        if is_vcl and saw_vcl and first_mb_in_slice(nal) == 0:
            aus.append(cur)
            cur = []
            saw_vcl = False
        cur.append((nal_type, nal))
        if is_vcl:
            saw_vcl = True
    if cur:
        aus.append(cur)
    return sps, pps, aus


def is_keyframe(au):
    return any(t == 5 for t, _ in au)


def packed_au(au):
    return b"".join(b"\x00\x00\x00\x01" + nal for _, nal in au)


def send_frame(conn, ftype, flags, pts_ms, payload):
    header = struct.pack(">BBHII", ftype, flags, 0, pts_ms & 0xFFFFFFFF, len(payload))[:12] + struct.pack(">I", 0)
    conn.sendall(header + payload)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--h264", required=True)
    ap.add_argument("--port", type=int, default=8090)
    ap.add_argument("--fps", type=int, default=30)
    ap.add_argument("--width", type=int, default=1280)
    ap.add_argument("--height", type=int, default=720)
    ap.add_argument("--loop", action="store_true")
    args = ap.parse_args()

    raw = open(args.h264, "rb").read()
    sps, pps, aus = split_aus(raw)
    print(f"解析到 {len(aus)} 个访问单元，SPS={len(sps) if sps else 0}B PPS={len(pps) if pps else 0}B")

    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("0.0.0.0", args.port))
    srv.listen(1)
    print(f"监听 {args.port}，等 Pad 连接…")

    conn, addr = srv.accept()
    conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
    print(f"来自 {addr}")

    line = b""
    while not line.endswith(b"\n"):
        chunk = conn.recv(1)
        if not chunk:
            print("对端提前断开")
            return
        line += chunk
    print(f"握手：{line.decode('ascii', 'replace').strip()}")

    hello = json.dumps({
        "w": args.width, "h": args.height, "fps": args.fps, "codec": "avc1"
    }).encode() + b"\n"
    conn.sendall(hello)

    config = json.dumps({
        "w": args.width,
        "h": args.height,
        "fps": args.fps,
        "sps": base64.b64encode(sps).decode() if sps else None,
        "pps": base64.b64encode(pps).decode() if pps else None,
    }).encode()
    send_frame(conn, TYPE_CONFIG, 0, 0, config)
    print("已发 config 帧，开始推流")

    interval = 1.0 / max(1, args.fps)
    pts = 0
    try:
        while True:
            t0 = time.time()
            for au in aus:
                payload = packed_au(au)
                key = is_keyframe(au)
                send_frame(conn, TYPE_VIDEO, FLAG_KEYFRAME if key else 0, pts, payload)
                pts += int(interval * 1000)
                time.sleep(interval)
            print(f"一轮结束，累计 {pts} ms")
            if not args.loop:
                break
        send_frame(conn, TYPE_END, 0, 0, b"bye")
        print("已发 end 帧")
    except (BrokenPipeError, ConnectionResetError) as e:
        print(f"连接结束：{e}")
    finally:
        conn.close()
        srv.close()


if __name__ == "__main__":
    main()
