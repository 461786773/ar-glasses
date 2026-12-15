# -*- coding: utf-8 -*-
"""测试网页服务: 选择图片文件夹 -> 点 Summary -> 跑管线 -> 嵌入报告 + 显示模型运行时间
用法: python app_server.py [--port 8767]
浏览器: http://127.0.0.1:8767/
"""
import os
import re
import json
import time
import subprocess
import sys
import threading
import argparse
from datetime import datetime, timezone, timedelta
from http.server import ThreadingHTTPServer, SimpleHTTPRequestHandler

HERE = os.path.dirname(os.path.abspath(__file__))
RUNS = os.path.join(HERE, "runs")
TZ = timezone(timedelta(hours=8))
ALGO_FILES = {
    "base": "quality_clf.pth",
    "B": "quality_clf_B.pth",
    "D": "quality_clf_D.pth",
}
# E(决策级 stacker) 评估后排除, 权重与训练代码保留供复现, 不进入可选清单
ALGO_NAMES = {"base": "base 基线", "B": "B 头前拼接", "D": "D 双分支"}


def available_algos():
    return {k: os.path.exists(os.path.join(HERE, v)) for k, v in ALGO_FILES.items()}
os.makedirs(RUNS, exist_ok=True)
WORKER = None
WLOCK = threading.Lock()


def start_worker():
    global WORKER
    WORKER = subprocess.Popen([sys.executable, os.path.join(HERE, "worker.py")],
                              stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                              stderr=subprocess.DEVNULL, text=True, encoding="utf-8",
                              env={**os.environ, "PYTHONIOENCODING": "utf-8"})
    return WORKER

TEST_PAGE = r"""<!DOCTYPE html>
<html lang="zh-CN"><head><meta charset="UTF-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>照片质检·事件聚类 测试台</title>
<style>
:root{--ink:#1a2b45;--sub:#5b6b82;--line:#dfe5ec;--accent:#0e7c66;--paper:#f4f6f9}
*{box-sizing:border-box;margin:0;padding:0}
body{background:var(--paper);color:var(--ink);font:14px/1.6 "Segoe UI","Microsoft YaHei",sans-serif}
header{background:var(--ink);color:#fff;padding:16px 26px}
header h1{font-size:18px}
header p{color:#9fb0c8;font-size:12px;margin-top:2px}
.panel{background:#fff;border:1px solid var(--line);border-radius:10px;margin:18px 26px;padding:16px 18px}
.row{display:flex;gap:10px;flex-wrap:wrap;align-items:center}
input[type=text]{flex:1;min-width:260px;border:1px solid var(--line);border-radius:8px;padding:9px 12px;font:13px Consolas,monospace}
select#algo{border:1px solid var(--line);border-radius:8px;padding:9px 10px;font:13px Consolas,monospace;background:#fff;color:var(--ink)}
button#go{background:var(--accent);color:#fff;border:0;border-radius:8px;padding:9px 26px;font-size:15px;font-weight:700;cursor:pointer}
button#cmp{background:#fff;color:var(--accent);border:1px solid var(--accent);border-radius:8px;padding:9px 18px;font-size:14px;font-weight:700;cursor:pointer}
table.cmp{width:100%;border-collapse:collapse;margin-top:12px;font:13px Consolas,monospace}
table.cmp th,table.cmp td{border-bottom:1px solid var(--line);padding:6px 10px;text-align:left}
table.cmp th{color:var(--sub);font-weight:600}
table.cmp td.algo{font-weight:700;color:var(--accent)}
button#go:disabled{opacity:.5;cursor:wait}
label.opt{font-size:12px;color:var(--sub);display:flex;gap:4px;align-items:center}
#status{margin-top:10px;font:13px Consolas,monospace;color:var(--sub);min-height:20px}
#status.err{color:#c43d3d}
.timing{display:flex;gap:10px;flex-wrap:wrap;margin-top:10px}
.timing .t{background:#eef4f2;border:1px solid #cfe3dd;border-radius:8px;padding:6px 14px}
.timing .t b{display:block;font:16px Consolas,monospace;color:var(--accent)}
.timing .t span{font-size:11px;color:var(--sub)}
iframe{width:100%;height:78vh;border:1px solid var(--line);border-radius:10px;background:#fff;margin-top:14px}
.hist{margin-top:12px;font-size:12px;color:var(--sub)}
.hist a{color:var(--accent);margin-right:12px}
</style></head><body>
<header><h1>照片质检 · 事件聚类 测试台</h1>
<p>选择图片文件夹 → Summary → 生成质检/事件报告并显示模型运行时间</p></header>
<div class="panel">
  <div class="row">
    <input type="text" id="path" value="D:\脑电项目\BiAi\测试数据\拍照测试\jilipic" placeholder="图片文件夹绝对路径">
    <select id="algo" title="阶段1.5 质量模型">
      <option value="base">base 基线</option>
      <option value="B">B 头前拼接</option>
      <option value="D">D 双分支</option>
    </select>
    <button id="go">Summary</button>
    <button id="cmp">对比全部</button>
  </div>
  <div class="row" style="margin-top:8px">
    <label class="opt"><input type="checkbox" id="nofb" checked> 干净测试(禁用人工覆盖)</label>
    <label class="opt"><input type="checkbox" id="copy"> 复制分拣结果</label>
  </div>
  <div id="status"></div>
  <div class="timing" id="timing"></div>
  <div id="cmpTable"></div>
  <div class="hist" id="hist"></div>
  <iframe id="frame" hidden></iframe>
</div>
<script>
const $=s=>document.querySelector(s);
async function loadHist(){
  const r=await fetch('/api/runs'); const d=await r.json();
  $('#hist').innerHTML='历史: '+d.map(x=>`<a href="#" data-u="${x.report}">${x.name} (${x.total_s}s)</a>`).join('');
  $('#hist').querySelectorAll('a').forEach(a=>a.onclick=e=>{e.preventDefault();show(a.dataset.u);});
}
function show(u){ $('#frame').hidden=false; $('#frame').src=u; }
async function loadAlgos(){
  try{
    const a=await fetch('/api/algorithms').then(r=>r.json());
    [...$('#algo').options].forEach(o=>{
      if(!a[o.value]){ o.disabled=true; o.textContent += ' (未训练)'; }
    });
  }catch(e){}
}
$('#go').onclick=async()=>{
  const path=$('#path').value.trim();
  if(!path){$('#status').textContent='请输入路径';$('#status').className='err';return;}
  const algo=$('#algo').value;
  $('#go').disabled=true; $('#status').className=''; $('#status').textContent='运行中…';
  $('#timing').innerHTML=''; const t0=performance.now();
  try{
    const r=await fetch('/api/summary',{method:'POST',headers:{'Content-Type':'application/json'},
      body:JSON.stringify({path, no_feedback:$('#nofb').checked, copy:$('#copy').checked, quality_algo:algo})});
    const d=await r.json();
    const wall=((performance.now()-t0)/1000).toFixed(2);
    if(!d.ok){$('#status').textContent='错误: '+d.error;$('#status').className='err';}
    else{
      const eff=d.quality_algo||algo, req=d.quality_algo_requested||algo;
      const fb=eff!==req?` · 请求 ${req} 已回退`:'';
      $('#status').textContent=`完成: ${d.stats.total}张 keep${d.stats.keep}/review${d.stats.review}/reject${d.stats.reject} · ${d.stats.events}事件 · 质量模型 ${eff}${fb} · 生成${d.generated_at}`;
      const T=d.timings;
      $('#timing').innerHTML=[['模型总耗时',d.total_s+'s'],['质检',T.qc_s+'s'],['三分类',T.clf_s+'s'],
        ['嵌入',T.embed_s+'s'],['聚类',T.cluster_s+'s'],['服务端wall',d.wall_s+'s'],['端到端(含IO)',wall+'s']]
        .map(x=>`<div class="t"><b>${x[1]}</b><span>${x[0]}</span></div>`).join('');
      show(d.report); loadHist();
    }
  }catch(e){$('#status').textContent='请求失败: '+e;$('#status').className='err';}
  $('#go').disabled=false;
};
$('#cmp').onclick=async()=>{
  const path=$('#path').value.trim();
  if(!path){$('#status').textContent='请输入路径';$('#status').className='err';return;}
  const opts=[...$('#algo').options].filter(o=>!o.disabled);
  $('#cmp').disabled=true; $('#go').disabled=true; $('#cmpTable').innerHTML='';
  const rows=[];
  for(const o of opts){
    $('#status').className=''; $('#status').textContent=`对比中: ${o.textContent} …`;
    const t0=performance.now();
    try{
      const r=await fetch('/api/summary',{method:'POST',headers:{'Content-Type':'application/json'},
        body:JSON.stringify({path, no_feedback:$('#nofb').checked, copy:false, quality_algo:o.value})});
      const d=await r.json();
      rows.push({algo:o.value, name:o.textContent, d, wall:((performance.now()-t0)/1000).toFixed(2)});
    }catch(e){
      rows.push({algo:o.value, name:o.textContent, d:{ok:false, error:String(e)}, wall:'-'});
    }
  }
  renderCmp(rows); $('#status').textContent=`对比完成: ${rows.length} 个算法`;
  $('#cmp').disabled=false; $('#go').disabled=false;
};
function renderCmp(rows){
  const head=['算法','总图','keep','review','reject','事件','人工一致','模型耗时','端到端','报告'];
  $('#cmpTable').innerHTML='<table class="cmp"><thead><tr>'+
    head.map(h=>`<th>${h}</th>`).join('')+'</tr></thead><tbody>'+
    rows.map(x=>{
      const d=x.d;
      if(!d.ok) return `<tr><td class="algo">${x.name}</td><td colspan="9">错误: ${d.error||'unknown'}</td></tr>`;
      const s=d.stats, g=s.gt_quality_n?`${s.gt_quality_agree}/${s.gt_quality_n}`:'-';
      const eff=d.quality_algo||x.algo;
      return `<tr><td class="algo">${x.name}${eff!==x.algo?` → ${eff}`:''}</td>
        <td>${s.total}</td><td>${s.keep}</td><td>${s.review}</td><td>${s.reject}</td>
        <td>${s.events}</td><td>${g}</td><td>${d.total_s}s</td><td>${x.wall}s</td>
        <td><a href="${d.report}" target="_blank">打开</a></td></tr>`;
    }).join('')+'</tbody></table>';
}
loadAlgos(); loadHist();
</script></body></html>
"""


class Handler(SimpleHTTPRequestHandler):
    def __init__(self, *a, **kw):
        super().__init__(*a, directory=HERE, **kw)

    def _json(self, obj, code=200):
        b = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(b)))
        self.end_headers()
        self.wfile.write(b)

    def do_GET(self):
        p = self.path.split("?")[0]
        if p == "/":
            b = TEST_PAGE.encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Content-Length", str(len(b)))
            self.end_headers()
            self.wfile.write(b)
            return
        if p == "/api/algorithms":
            return self._json(available_algos())
        if p == "/api/runs":
            out = []
            for d in sorted(os.listdir(RUNS), reverse=True):
                rj = os.path.join(RUNS, d, "results.json")
                if os.path.exists(rj):
                    r = json.load(open(rj, encoding="utf-8"))
                    out.append(dict(name=d, report=f"/runs/{d}/photo-qc-report.html",
                                    total_s=r.get("total_s"), stats=r.get("stats")))
            return self._json(out)
        return super().do_GET()

    def do_POST(self):
        if self.path.split("?")[0] != "/api/summary":
            return self.send_error(404)
        n = int(self.headers.get("Content-Length", 0))
        req = json.loads(self.rfile.read(n).decode("utf-8"))
        src = req.get("path", "").strip()
        if not os.path.isdir(src):
            return self._json({"ok": False, "error": f"目录不存在: {src}"})
        algo = str(req.get("quality_algo") or "base")
        if algo not in ALGO_FILES:
            return self._json({"ok": False, "error": f"未知质量算法: {algo}"})
        # 缺失权重的回退交给 pipeline 处理，保留 requested 以便前端显示"已回退"
        name = re.sub(r"[^\w\-]", "_", os.path.basename(src.rstrip("\\/"))) or "src"
        rid = name + "_" + algo + "_" + datetime.now(TZ).strftime("%H%M%S")
        out = os.path.join(RUNS, rid)
        cmd_req = {"src": src, "out": out, "no_feedback": req.get("no_feedback", True),
                   "copy": bool(req.get("copy")), "quality_algo": algo}
        with WLOCK:
            if WORKER is None or WORKER.poll() is not None:
                start_worker()
            WORKER.stdin.write(json.dumps(cmd_req) + "\n")
            WORKER.stdin.flush()
            line = WORKER.stdout.readline()
        if not line:
            return self._json({"ok": False, "error": "worker 无响应"})
        d = json.loads(line)
        if not d.get("ok"):
            return self._json({"ok": False, "error": d.get("error", "unknown")})
        return self._json({"ok": True, "report": f"/runs/{rid}/photo-qc-report.html",
                           "timings": d["timings"], "total_s": d.get("total_s"),
                           "wall_s": d.get("wall_s"),
                           "stats": d["stats"], "generated_at": d["generated_at"],
                           "quality_algo": d.get("quality_algo", algo),
                           "quality_algo_requested": d.get("quality_algo_requested", algo),
                           "quality_params": d.get("quality_params")})

    def log_message(self, *a):
        pass


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--port", type=int, default=8767)
    a = ap.parse_args()
    start_worker()  # 预热: 一次性导入依赖, 后续请求复用
    srv = ThreadingHTTPServer(("127.0.0.1", a.port), Handler)
    print(f"测试台: http://127.0.0.1:{a.port}/")
    srv.serve_forever()


if __name__ == "__main__":
    main()
