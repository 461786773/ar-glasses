#!/usr/bin/env python3
"""
算法实验室 · 本地服务

用法：
    python3 server.py            # 自动选端口并打开浏览器
    python3 server.py --port 8770 --no-open

端点：
    GET  /                     页面
    GET  /static/*             静态资源
    GET  /api/sample           直接加载内置样例（g520-photos-20261204）
    POST /api/run              上传若干图片（multipart/form-data）
    POST /api/run-zip          上传一个 zip 图片包（application/zip）
"""
from __future__ import annotations

import argparse
import io
import json
import os
import re
import socket
import sys
import threading
import time
import webbrowser
import zipfile
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlparse

sys.path.insert(0, str(Path(__file__).resolve().parent))
import algo  # noqa: E402

ROOT = Path(__file__).resolve().parent
STATIC = ROOT / "static"
SAMPLE_DIR = Path(os.environ.get("G520_SAMPLE_DIR",
                                ROOT.parent.parent / "g520-photos-20261204"))

NUMERIC = {
    "maxSide": int, "qualityScale": float, "timeWindowS": float,
    "narrativeWindowS": float, "minInliers": int, "orbNfeatures": int,
    "orbNfeaturesFull": int, "hdbscanK": int, "hdbscanSamples": int,
}
BOOLEAN = {"useTimeBucket"}
TEXT = {"ssimScope"}

DEFAULTS = {
    "maxSide": 1280, "qualityScale": 1.0, "timeWindowS": 120.0,
    "narrativeWindowS": 1800.0, "minInliers": 15, "orbNfeatures": 500,
    "orbNfeaturesFull": 1000, "hdbscanK": 4, "hdbscanSamples": 2,
    "useTimeBucket": True, "ssimScope": "all",
}

# 样例结果缓存：同参数重复点"加载样例"直接命中，便于反复调阈值演示
_SAMPLE_CACHE: dict[str, dict] = {}


def parse_params(qs: dict) -> dict:
    params = dict(DEFAULTS)
    for key, caster in NUMERIC.items():
        if key in qs:
            try:
                params[key] = caster(qs[key][0])
            except (TypeError, ValueError):
                pass
    for key in BOOLEAN:
        if key in qs:
            params[key] = qs[key][0].lower() not in ("0", "false", "no")
    for key in TEXT:
        if key in qs:
            params[key] = qs[key][0]
    return params


# ---------------------------------------------------------------- multipart

def parse_multipart(body: bytes, content_type: str):
    match = re.search(r'boundary="?([^";,]+)"?', content_type or "")
    if not match:
        return []
    sep = b"--" + match.group(1).encode()
    parts = []
    for chunk in body.split(sep)[1:]:
        if chunk.startswith(b"--"):
            break
        chunk = chunk[2:] if chunk.startswith(b"\r\n") else chunk.lstrip(b"\r\n")
        head, _, data = chunk.partition(b"\r\n\r\n")
        if not head or not data:
            continue
        if data.endswith(b"\r\n"):
            data = data[:-2]
        name_m = re.search(rb'name="([^"]*)"', head)
        file_m = re.search(rb'filename="([^"]*)"', head)
        parts.append({
            "field": name_m.group(1).decode("utf-8", "replace") if name_m else "",
            "filename": file_m.group(1).decode("utf-8", "replace") if file_m else None,
            "data": data,
        })
    return parts


def is_image(name: str) -> bool:
    return Path(name).suffix.lower() in algo.IMG_EXTS


# ---------------------------------------------------------------- meta 时间戳

def parse_ts_value(value) -> float | None:
    if value is None:
        return None
    if isinstance(value, (int, float)):
        # 毫秒 or 秒
        return float(value) / 1000.0 if value > 1e11 else float(value)
    text = str(value).strip()
    for fmt in ("%Y-%m-%d %H:%M:%S", "%Y/%m/%d %H:%M:%S", "%Y-%m-%dT%H:%M:%S"):
        try:
            return time.mktime(time.strptime(text, fmt))
        except ValueError:
            continue
    try:
        return float(text) / 1000.0
    except ValueError:
        return None


def collect_meta(blobs):
    """blobs: [(filename, bytes)] -> {filename: ts}, {stem: ts}"""
    by_file, by_stem = {}, {}
    for name, data in blobs:
        if not name.lower().endswith(".json"):
            continue
        try:
            doc = json.loads(data.decode("utf-8", "replace"))
        except Exception:  # noqa: BLE001
            continue
        candidates = [doc]
        if isinstance(doc, list):
            candidates = doc
        raw = doc.get("raw") if isinstance(doc, dict) else None
        if isinstance(raw, str):
            try:
                candidates.append(json.loads(raw))
            except Exception:  # noqa: BLE001
                pass
        ts = None
        for cand in candidates:
            if not isinstance(cand, dict):
                continue
            for key in ("timestamp_ms", "timestamp", "time", "shotAt", "captured_at"):
                if key in cand:
                    ts = parse_ts_value(cand[key])
                    if ts is not None:
                        break
            if ts is not None:
                break
        if ts is None:
            continue
        base = Path(name).name
        by_file[base] = ts
        by_stem[Path(base).stem] = ts
        f = doc.get("file") if isinstance(doc, dict) else None
        pid = doc.get("photo_id") if isinstance(doc, dict) else None
        if f:
            by_file[Path(f).name] = ts
        if pid:
            by_stem[str(pid)] = ts
    return by_file, by_stem


# ---------------------------------------------------------------- 任务入口

def run_images(entries, params):
    """entries: [(filename, bytes, ts_or_None, ts_source)]"""
    result = algo.run_job(entries, params)
    result["ranAt"] = int(time.time() * 1000)
    return result


def run_zip(body: bytes, params: dict):
    try:
        zf = zipfile.ZipFile(io.BytesIO(body))
    except Exception as exc:  # noqa: BLE001
        return {"ok": False, "error": f"无法解析 zip: {exc}"}

    entries, meta_blobs = [], []
    skipped = []
    for info in zf.infolist():
        if info.is_dir():
            continue
        name = info.filename
        base = Path(name).name
        if base.startswith(".") or "__MACOSX" in name:
            continue
        try:
            data = zf.read(info)
        except Exception as exc:  # noqa: BLE001
            skipped.append({"name": name, "reason": f"读取失败: {exc}"})
            continue
        if base.lower().endswith(".json"):
            meta_blobs.append((name, data))
            continue
        if not is_image(base):
            continue
        try:
            mtime = time.mktime(tuple(info.date_time) + (0, 0, -1))
        except Exception:  # noqa: BLE001
            mtime = None
        entries.append((base, data, None, "zip-mtime", mtime))

    by_file, by_stem = collect_meta(meta_blobs)
    final = []
    for base, data, _ts, _src, mtime in entries:
        if base in by_file:
            final.append((base, data, by_file[base], "meta"))
        elif Path(base).stem in by_stem:
            final.append((base, data, by_stem[Path(base).stem], "meta"))
        elif mtime is not None and mtime > 0:
            final.append((base, data, mtime, "zip-mtime"))
        else:
            final.append((base, data, None, "none"))

    if not final:
        return {"ok": False, "error": "zip 里没有找到图片（支持 jpg/png/webp/bmp/tif）",
                "skipped": skipped}
    final.sort(key=lambda x: x[0])
    result = run_images([(n, d, t, s) for n, d, t, s in final], params)
    result["skipped"] = result.get("skipped", []) + skipped
    return result


def run_multipart(body: bytes, ctype: str, params: dict):
    parts = parse_multipart(body, ctype)
    images, meta_blobs, skipped = [], [], []
    for part in parts:
        fn = part.get("filename")
        if not fn:
            continue
        base = Path(fn).name
        if base.startswith(".") or "__MACOSX" in fn:
            continue
        if base.lower().endswith(".json"):
            meta_blobs.append((fn, part["data"]))
        elif base.lower().endswith(".zip"):
            return run_zip(part["data"], params)
        elif is_image(base):
            images.append((base, part["data"]))
        else:
            skipped.append({"name": base, "reason": "不支持的扩展名"})

    if not images:
        return {"ok": False, "error": "没有收到图片文件", "skipped": skipped}

    by_file, by_stem = collect_meta(meta_blobs)
    final = []
    for idx, (base, data) in enumerate(images):
        if base in by_file:
            final.append((base, data, by_file[base], "meta"))
        elif Path(base).stem in by_stem:
            final.append((base, data, by_stem[Path(base).stem], "meta"))
        else:
            final.append((base, data, None, "none"))
    result = run_images(final, params)
    result["skipped"] = result.get("skipped", []) + skipped
    return result


def run_sample(params: dict):
    if not SAMPLE_DIR.is_dir():
        return {"ok": False, "error": f"样例目录不存在: {SAMPLE_DIR}"}
    key = json.dumps(params, sort_keys=True)
    if key in _SAMPLE_CACHE:
        cached = dict(_SAMPLE_CACHE[key])
        cached["cached"] = True
        return cached

    images = sorted([p for p in SAMPLE_DIR.iterdir() if p.suffix.lower() in algo.IMG_EXTS])
    meta_blobs = []
    meta_dir = SAMPLE_DIR / "meta"
    if meta_dir.is_dir():
        meta_blobs = [(p.name, p.read_bytes()) for p in meta_dir.iterdir() if p.suffix == ".json"]
    by_file, by_stem = collect_meta(meta_blobs)
    final = []
    for p in images:
        ts = by_file.get(p.name) or by_stem.get(p.stem)
        final.append((p.name, p.read_bytes(), ts, "meta" if ts is not None else "none"))
    result = run_images(final, params)
    result["sampleDir"] = str(SAMPLE_DIR)
    if result.get("ok"):
        _SAMPLE_CACHE[key] = result
    return result


# ---------------------------------------------------------------- HTTP

class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server_version = "AlgoLab/1.0"

    def log_message(self, fmt, *args):  # noqa: D401
        if "--verbose" in sys.argv:
            super().log_message(fmt, *args)

    # -- helpers
    def _send(self, code, body: bytes, ctype="application/json; charset=utf-8", extra=None):
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("Access-Control-Allow-Origin", "*")
        for k, v in (extra or {}).items():
            self.send_header(k, v)
        self.end_headers()
        try:
            self.wfile.write(body)
        except (BrokenPipeError, ConnectionResetError):
            pass

    def _json(self, obj, code=200):
        self._send(code, json.dumps(obj, ensure_ascii=False, default=_plain).encode("utf-8"))

    def _read_body(self):
        length = int(self.headers.get("Content-Length") or 0)
        if length <= 0:
            return b""
        buf = bytearray()
        while len(buf) < length:
            chunk = self.rfile.read(min(1 << 20, length - len(buf)))
            if not chunk:
                break
            buf.extend(chunk)
        return bytes(buf)

    # -- routes
    def do_GET(self):  # noqa: N802
        parsed = urlparse(self.path)
        path = parsed.path
        qs = parse_qs(parsed.query)

        if path in ("/", "/index.html"):
            return self._static("index.html")
        if path.startswith("/static/"):
            return self._static(path[len("/static/"):])
        if path == "/api/health":
            count = 0
            exists = SAMPLE_DIR.is_dir()
            if exists:
                count = sum(1 for p in SAMPLE_DIR.iterdir()
                            if p.suffix.lower() in algo.IMG_EXTS)
            return self._json({"ok": True, "sampleDir": str(SAMPLE_DIR),
                               "sampleCount": count, "sampleExists": exists,
                               "opencv": algo.cv2.__version__})
        if path == "/api/sample":
            t0 = time.time()
            try:
                result = run_sample(parse_params(qs))
            except Exception as exc:  # noqa: BLE001
                import traceback
                traceback.print_exc()
                return self._json({"ok": False, "error": f"{type(exc).__name__}: {exc}"}, 500)
            result["wallMs"] = round((time.time() - t0) * 1000)
            return self._json(result)

        self._json({"ok": False, "error": "not found"}, 404)

    def do_POST(self):  # noqa: N802
        parsed = urlparse(self.path)
        qs = parse_qs(parsed.query)
        params = parse_params(qs)

        if parsed.path not in ("/api/run", "/api/run-zip"):
            return self._json({"ok": False, "error": "not found"}, 404)

        body = self._read_body()
        if not body:
            return self._json({"ok": False, "error": "请求体为空"}, 400)

        t0 = time.time()
        try:
            if parsed.path == "/api/run-zip":
                result = run_zip(body, params)
            else:
                result = run_multipart(body, self.headers.get("Content-Type", ""), params)
        except Exception as exc:  # noqa: BLE001
            import traceback
            traceback.print_exc()
            return self._json({"ok": False, "error": f"{type(exc).__name__}: {exc}"}, 500)

        result["wallMs"] = round((time.time() - t0) * 1000)
        return self._json(result)

    def do_OPTIONS(self):  # noqa: N802
        self._send(204, b"", "text/plain", {
            "Access-Control-Allow-Methods": "GET,POST,OPTIONS",
            "Access-Control-Allow-Headers": "Content-Type",
        })

    def _static(self, rel: str):
        target = (STATIC / rel).resolve()
        if not str(target).startswith(str(STATIC.resolve())) or not target.is_file():
            return self._send(404, b"not found", "text/plain; charset=utf-8")
        ctype = {
            ".html": "text/html; charset=utf-8",
            ".js": "application/javascript; charset=utf-8",
            ".css": "text/css; charset=utf-8",
            ".svg": "image/svg+xml",
            ".png": "image/png",
            ".ico": "image/x-icon",
        }.get(target.suffix.lower(), "application/octet-stream")
        self._send(200, target.read_bytes(), ctype)


def _plain(obj):
    if hasattr(obj, "item"):
        return obj.item()
    if hasattr(obj, "tolist"):
        return obj.tolist()
    return str(obj)


def free_port(preferred: int) -> int:
    for port in range(preferred, preferred + 40):
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
            s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            try:
                s.bind(("127.0.0.1", port))
                return port
            except OSError:
                continue
    raise SystemExit("找不到可用端口")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--port", type=int, default=8770)
    ap.add_argument("--no-open", action="store_true")
    ap.add_argument("--verbose", action="store_true")
    args = ap.parse_args()

    port = free_port(args.port)
    server = ThreadingHTTPServer(("127.0.0.1", port), Handler)
    server.daemon_threads = True
    url = f"http://127.0.0.1:{port}/"

    print("=" * 62)
    print("  G520 算法实验室")
    print(f"  打开: {url}")
    print(f"  样例: {SAMPLE_DIR}")
    print(f"  OpenCV: {algo.cv2.__version__}")
    print("  Ctrl+C 停止")
    print("=" * 62)

    if not args.no_open:
        threading.Timer(0.8, lambda: webbrowser.open(url)).start()

    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("\n已停止")
    finally:
        server.server_close()


if __name__ == "__main__":
    main()
