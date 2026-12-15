# -*- coding: utf-8 -*-
"""常驻 worker: 启动时导入一次依赖(warm), 循环读 stdin JSON 请求跑管线, 避免每次重导 torch。
由 app_server 管理; 手动调试: echo {"src":...,"out":...} | python worker.py
"""
import sys
import os
import json
import time
import io
import contextlib

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
# 注意: 重依赖导入放在 __main__ 守卫内, 避免 qc 进程池 spawn 子进程重导 torch


def main():
    import pipeline  # warm: 一次性导入 torch/torchvision/cv2/sklearn
    import cluster
    import classify
    for line in sys.stdin:
        line = line.strip()
        if not line:
            continue
        req = json.loads(line)
        argv = ["pipeline.py", "--src", req["src"], "--out", req["out"]]
        if req.get("no_feedback", True):
            argv.append("--no-feedback")
        if req.get("copy"):
            argv.append("--copy")
        if req.get("quality_algo"):
            argv += ["--quality-algo", str(req["quality_algo"])]
        sys.argv = argv
        t0 = time.perf_counter()
        err = None
        try:
            with contextlib.redirect_stdout(io.StringIO()):
                pipeline.main()
        except SystemExit:
            pass
        except Exception as e:
            err = str(e)
        wall = round(time.perf_counter() - t0, 2)
        rj = os.path.join(req["out"], "results.json")
        if err or not os.path.exists(rj):
            print(json.dumps({"ok": False, "error": err or "no results"}), flush=True)
            continue
        r = json.load(open(rj, encoding="utf-8"))
        print(json.dumps({"ok": True, "timings": r["timings"], "total_s": r.get("total_s"),
                          "stats": r["stats"], "generated_at": r["generated_at"],
                          "quality_algo": r.get("quality_algo", "base"),
                          "quality_algo_requested": r.get("quality_algo_requested", "base"),
                          "quality_params": r.get("quality_params"),
                          "wall_s": wall}), flush=True)


if __name__ == "__main__":
    main()
