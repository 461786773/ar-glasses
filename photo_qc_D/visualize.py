# -*- coding: utf-8 -*-
"""生成自包含 HTML 功能检测台（数据内联, 缩略图相对路径, 离线可用）"""
import os
import json

TEMPLATE = r"""<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>照片质检与事件聚类 · 功能检测台</title>
<style>
:root{
  --paper:#f4f6f9; --card:#ffffff; --ink:#1a2b45; --sub:#5b6b82;
  --line:#dfe5ec; --accent:#0e7c66;
  --keep:#178a50; --review:#c77e0a; --reject:#c43d3d;
  --mono:Consolas,"Courier New",monospace;
}
*{box-sizing:border-box;margin:0;padding:0}
body{background:var(--paper);color:var(--ink);
  font:14px/1.7 "Segoe UI","Microsoft YaHei","Noto Sans SC",sans-serif}
header{background:var(--ink);color:#fff;padding:18px 28px 14px}
header h1{font-size:20px;font-weight:700;letter-spacing:.5px}
header .meta{color:#9fb0c8;font-size:12px;margin-top:2px;font-family:var(--mono)}
.stats{display:flex;gap:10px;flex-wrap:wrap;margin-top:12px}
.stat{background:#243a5e;border-radius:8px;padding:6px 14px;min-width:86px}
.stat b{display:block;font-size:20px;font-family:var(--mono)}
.stat span{font-size:11px;color:#9fb0c8}
.stat.keep b{color:#5fd39a}.stat.review b{color:#f0b45a}.stat.reject b{color:#f08a8a}
nav{display:flex;gap:4px;background:#fff;border-bottom:1px solid var(--line);
  padding:0 28px;position:sticky;top:0;z-index:20}
nav button{border:0;background:none;padding:12px 18px;font-size:14px;cursor:pointer;
  color:var(--sub);border-bottom:3px solid transparent;font-weight:600}
nav button.on{color:var(--accent);border-bottom-color:var(--accent)}
main{padding:20px 28px 60px;max-width:1500px;margin:0 auto}
.toolbar{display:flex;gap:10px;flex-wrap:wrap;align-items:center;margin-bottom:16px}
.chip{border:1px solid var(--line);background:#fff;border-radius:20px;padding:4px 14px;
  cursor:pointer;font-size:13px;color:var(--sub)}
.chip.on{background:var(--ink);color:#fff;border-color:var(--ink)}
input[type=search],select{border:1px solid var(--line);border-radius:8px;padding:6px 10px;
  font-size:13px;background:#fff;color:var(--ink)}
input[type=search]{min-width:200px}
.grid{display:grid;grid-template-columns:repeat(auto-fill,minmax(230px,1fr));gap:14px}
.card{background:var(--card);border:1px solid var(--line);border-radius:10px;overflow:hidden;
  cursor:pointer;transition:box-shadow .15s}
.card:hover{box-shadow:0 4px 14px rgba(26,43,69,.14)}
.ph{position:relative;aspect-ratio:4/3;background:#e8ecf1}
.ph img{width:100%;height:100%;object-fit:cover;display:block}
.stamp{position:absolute;top:8px;right:8px;font-size:11px;font-weight:700;color:#fff;
  padding:2px 9px;border-radius:4px;transform:rotate(3deg);letter-spacing:1px;
  box-shadow:0 1px 4px rgba(0,0,0,.3)}
.stamp.keep{background:var(--keep)}.stamp.review{background:var(--review)}.stamp.reject{background:var(--reject)}
.cb{padding:8px 10px 10px}
.cb .fn{font-family:var(--mono);font-size:12px;font-weight:700}
.cb .rs{font-size:12px;color:var(--reject);min-height:18px}
.cb .rs.ok{color:var(--keep)}
.cb .mt{font-family:var(--mono);font-size:11px;color:var(--sub);margin-top:3px}
.evcard{background:#fff;border:1px solid var(--line);border-radius:10px;margin-bottom:14px;overflow:hidden}
.evhead{display:flex;gap:14px;align-items:baseline;padding:10px 14px;border-bottom:1px solid var(--line);flex-wrap:wrap}
.evhead b{font-family:var(--mono);color:var(--accent);font-size:15px}
.evhead span{font-size:12px;color:var(--sub);font-family:var(--mono)}
.evstrip{display:flex;gap:8px;padding:12px 14px;overflow-x:auto}
.evstrip .th{flex:0 0 150px;cursor:pointer}
.evstrip img{width:150px;height:112px;object-fit:cover;border-radius:6px;border:1px solid var(--line);display:block}
.evstrip .fn{font-family:var(--mono);font-size:10px;color:var(--sub);text-align:center;margin-top:2px}
.lab{background:#fff;border:1px solid var(--line);border-radius:10px;padding:18px 20px;margin-bottom:16px}
.lab h3{font-size:15px;margin-bottom:4px}
.lab p{font-size:12px;color:var(--sub);margin-bottom:12px}
.sliders{display:grid;grid-template-columns:repeat(auto-fill,minmax(260px,1fr));gap:12px 26px}
.sl label{display:flex;justify-content:space-between;font-size:12px;color:var(--sub)}
.sl label b{font-family:var(--mono);color:var(--ink)}
.sl input[type=range]{width:100%;accent-color:var(--accent)}
.labcounts{margin-top:14px;font-family:var(--mono);font-size:13px}
.labcounts .d{color:var(--reject);font-weight:700}
button.act{border:1px solid var(--accent);color:var(--accent);background:#fff;border-radius:8px;
  padding:6px 14px;cursor:pointer;font-size:13px;font-weight:600}
button.act:hover{background:var(--accent);color:#fff}
.modal{position:fixed;inset:0;background:rgba(16,24,38,.72);display:none;z-index:50;
  align-items:center;justify-content:center;padding:24px}
.modal.on{display:flex}
.mbox{background:#fff;border-radius:12px;max-width:860px;width:100%;max-height:92vh;overflow:auto;
  display:grid;grid-template-columns:minmax(280px,460px) 1fr}
.mbox img{width:100%;height:100%;object-fit:cover;display:block}
.minfo{padding:18px 20px}
.minfo h3{font-family:var(--mono);font-size:16px;margin-bottom:6px}
.minfo .v{font-size:13px;font-weight:700;margin-bottom:10px}
table.mx{width:100%;border-collapse:collapse;font-family:var(--mono);font-size:12px}
table.mx td{border-bottom:1px solid var(--line);padding:3px 6px}
table.mx td:first-child{color:var(--sub)}
.mclose{margin-top:14px}
.empty{color:var(--sub);padding:40px;text-align:center}
.note{font-size:12px;color:var(--sub);margin-bottom:12px}
@media (max-width:760px){.mbox{grid-template-columns:1fr}.mbox img{max-height:44vh}}
@media (prefers-reduced-motion:reduce){*{transition:none!important}}
</style>
</head>
<body>
<header>
  <h1>照片质检与事件聚类 · 功能检测台</h1>
  <div class="meta" id="meta"></div>
  <div class="stats" id="stats"></div>
</header>
<nav>
  <button data-t="qc" class="on">质检总览</button>
  <button data-t="reject">废片复核</button>
  <button data-t="events">事件聚类</button>
  <button data-t="lab">阈值实验</button>
</nav>
<main>
  <section id="tab-qc">
    <div class="toolbar">
      <button class="chip on" data-f="all">全部</button>
      <button class="chip" data-f="keep">keep</button>
      <button class="chip" data-f="review">review</button>
      <button class="chip" data-f="reject">reject</button>
      <button class="chip" data-f="mis">人工≠算法</button>
      <select id="reasonSel"><option value="">全部原因</option></select>
      <input type="search" id="q" placeholder="搜索文件名…">
      <span class="note" id="qcCount"></span>
    </div>
    <div class="grid" id="qcGrid"></div>
  </section>
  <section id="tab-reject" hidden>
    <p class="note">阶段1判废清单。点击卡片查看完整指标，核对是否误判；误判样本可反馈用于阈值校准。</p>
    <div class="grid" id="rejGrid"></div>
  </section>
  <section id="tab-events" hidden>
    <div class="toolbar">
      <input type="search" id="evq" placeholder="搜索文件名 / 事件号…">
      <select id="evSize"><option value="0">全部规模</option><option value="2">≥2 张</option><option value="3">≥3 张</option><option value="5">≥5 张</option></select>
      <span class="note" id="evNote"></span>
    </div>
    <div id="evList"></div>
  </section>
  <section id="tab-lab" hidden>
    <div class="lab">
      <h3>阈值实验台（客户端实时重算，不影响服务端结果）</h3>
      <p>拖动滑块修改判废阈值，下方实时显示新判定与服务端判定的差异样本，用于功能检测与阈值校准。聚类阈值 cos_thr 在服务端 pipeline.py --cos-thr 调整。注：实验台仅重算经典规则，阶段1.5 模型判定(p_bad)不参与客户端重算。</p>
      <div class="sliders" id="sliders"></div>
      <div class="labcounts" id="labCounts"></div>
      <div style="margin-top:12px"><button class="act" id="labReset">恢复服务端阈值</button></div>
    </div>
    <p class="note">判定发生变化的样本（服务端 → 实验值）：</p>
    <div class="grid" id="labGrid"></div>
  </section>
</main>
<div class="modal" id="modal"><div class="mbox">
  <img id="mImg" alt="照片预览">
  <div class="minfo">
    <h3 id="mName"></h3>
    <div class="v" id="mVerdict"></div>
    <table class="mx" id="mMetrics"></table>
    <div class="mclose"><button class="act" id="mClose">关闭 (Esc)</button></div>
  </div>
</div></div>
<script>
const DATA = __DATA__;
const T0 = Object.assign({}, DATA.thresholds);
let T = Object.assign({}, T0);
const state = {tab:'qc', f:'all', reason:'', q:'', evq:'', evSize:0};
const $ = s => document.querySelector(s);
const VL = {keep:'保留', review:'复检', reject:'废片'};
const VC = {keep:'var(--keep)', review:'var(--review)', reject:'var(--reject)'};
const GTN = {sharp:'清晰', mid:'中间', reject:'废片'};
const GTV = {sharp:'keep', mid:'review', reject:'reject'};
function isMis(im){ const g=GTV[(im.gt||{}).quality]; return g && g!==im.verdict; }

function verdictJS(m, t){
  const r = [];
  if(m.grad95 < t.grad95 || m.lap_var < t.lap) r.push('模糊');
  if(m.mean_l < t.mean_lo || m.mean_l > t.mean_hi) r.push('曝光');
  if(m.over > t.over) r.push('过曝');
  if(m.edges < t.edges && m.texture < t.texture) r.push('遮挡/纯色');
  if(m.entropy < t.entropy && m.std_l < t.std_low) r.push('低信息量');
  if(m.std_l > 0 && m.noise_ratio > t.noise && m.std_l < t.std_cap) r.push('噪声伪清晰');
  if(m.aniso > t.aniso && m.block_med < t.aniso_bm) r.push('方向性运动模糊');
  if(r.length) return {v:'reject', r};
  if(m.grad95 < t.review_grad95 || m.lap_var < t.review_lap) return {v:'review', r:['轻度模糊嫌疑']};
  return {v:'keep', r:[]};
}
function card(im, extra){
  const v = extra ? extra.v : im.verdict, rs = extra ? extra.r : im.reasons;
  const m = im.metrics;
  const gt = im.gt||{};
  const mis = isMis(im);
  const gtTxt = gt.quality ? `人工:${GTN[gt.quality]}${gt.event!==''&&gt.event!==undefined?`/事件${gt.event}`:''}` : '人工:未标';
  return `<div class="card" data-f="${im.file}" style="${mis?'border-color:var(--reject);border-width:2px':''}">
    <div class="ph"><img loading="lazy" src="${im.thumb}" alt="${im.file} ${VL[v]}">
      <span class="stamp ${v}">${VL[v]}</span></div>
    <div class="cb"><div class="fn">${im.file}</div>
      <div class="rs ${v==='keep'?'ok':''}">${rs.join(' + ')||'—'}</div>
      <div class="mt" style="${mis?'color:var(--reject);font-weight:700':''}">${gtTxt}${mis?' ≠算法':''}</div>
      <div class="mt">g95=${m.grad95.toFixed(1)} lap=${m.lap_var.toFixed(0)} nr=${m.noise_ratio.toFixed(2)} std=${m.std_l.toFixed(1)}${m.p_bad>0?` p=${m.p_bad.toFixed(2)}`:''}</div>
      ${extra?`<div class="mt" style="color:var(--accent)">服务端:${VL[im.verdict]} → 实验:${VL[v]}</div>`:''}
    </div></div>`;
}
function renderStats(){
  const s = DATA.stats;
  const lab = DATA.images.filter(im=>(im.gt||{}).quality);
  const agree = lab.filter(im=>!isMis(im)).length;
  const qp = DATA.quality_params || {};
  const qtxt = qp.algo ? ` · 质量${qp.algo}${qp.requested&&qp.requested!==qp.algo?`(请求${qp.requested}回退)`:''} ${qp.model||''}${qp.uses_metrics?' +17维':''}` : '';
  $('#meta').textContent = `${DATA.src} · 生成 ${DATA.generated_at} · 质检${DATA.timings.qc_s}s / 嵌入${DATA.timings.embed_s}s / 聚类${DATA.timings.cluster_s}s · ${DATA.cluster_params.model} cos_thr=${DATA.cluster_params.cos_thr}${qtxt}`;
  $('#stats').innerHTML = [
    ['总图数', s.total, ''], ['保留', s.keep, 'keep'], ['复检', s.review, 'review'],
    ['废片', s.reject, 'reject'], ['事件', s.events, ''],
    ['人工一致', lab.length?`${agree}/${lab.length}`:'-', ''],
    ['测试耗时', (DATA.total_s||0)+'s', '']].map(
    x=>`<div class="stat ${x[2]}"><b>${x[1]}</b><span>${x[0]}</span></div>`).join('');
}
function renderQC(){
  const list = DATA.images.filter(im=>{
    if(state.f==='mis' && !isMis(im)) return false;
    if(state.f!=='all' && state.f!=='mis' && im.verdict!==state.f) return false;
    if(state.reason && !im.reasons.includes(state.reason)) return false;
    if(state.q && !im.file.toLowerCase().includes(state.q)) return false;
    return true;
  });
  $('#qcCount').textContent = `${list.length} / ${DATA.images.length} 张`;
  $('#qcGrid').innerHTML = list.map(im=>card(im)).join('') || '<div class="empty">无匹配</div>';
}
function renderReject(){
  const list = DATA.images.filter(im=>im.verdict==='reject');
  $('#rejGrid').innerHTML = list.map(im=>card(im)).join('') || '<div class="empty">无废片</div>';
}
function renderEvents(){
  const evs = DATA.events.filter(e=>{
    if(e.count < state.evSize) return false;
    if(state.evq && !e.id.includes(state.evq) && !e.files.some(f=>f.toLowerCase().includes(state.evq))) return false;
    return true;
  });
  $('#evNote').textContent = `${evs.length} / ${DATA.events.length} 个事件 · 废片不参与聚类`;
  $('#evList').innerHTML = evs.map(e=>`<div class="evcard">
    <div class="evhead"><b>${e.id}</b><span>${e.count} 张</span><span>${e.start} → ${e.end}</span></div>
    <div class="evstrip">${e.files.map(f=>{
      const im = DATA.images.find(x=>x.file===f);
      return `<div class="th" data-f="${f}"><img loading="lazy" src="${im.thumb}" alt="${f}"><div class="fn">${f}</div></div>`;
    }).join('')}</div></div>`).join('') || '<div class="empty">无匹配事件</div>';
}
const SLIDERS = [
  ['grad95','模糊: grad95 下限',5,100,1],
  ['lap','模糊: lap_var 下限',10,200,5],
  ['noise','噪声伪清晰: noise_ratio',0.2,2,0.05],
  ['std_cap','噪声伪清晰: std_l 上限',10,60,1],
  ['entropy','低信息量: 熵上限',3,7,0.1],
  ['review_grad95','复检: grad95 上限',30,120,1],
];
function renderLab(){
  $('#sliders').innerHTML = SLIDERS.map(s=>`<div class="sl">
    <label>${s[1]} <b id="lv-${s[0]}">${T[s[0]]}</b></label>
    <input type="range" data-k="${s[0]}" min="${s[2]}" max="${s[3]}" step="${s[4]}" value="${T[s[0]]}">
  </div>`).join('');
  $('#sliders').querySelectorAll('input').forEach(inp=>{
    inp.oninput = ()=>{ T[inp.dataset.k] = parseFloat(inp.value);
      $('#lv-'+inp.dataset.k).textContent = inp.value; labRecalc(); };
  });
  labRecalc();
}
function labRecalc(){
  const cnt = {keep:0, review:0, reject:0}; const changed = [];
  DATA.images.forEach(im=>{
    const r = verdictJS(im.metrics, T); cnt[r.v]++;
    if(r.v !== im.verdict) changed.push([im, r]);
  });
  $('#labCounts').innerHTML = `实验判定: keep=${cnt.keep} review=${cnt.review} reject=${cnt.reject} · <span class="d">${changed.length} 张与服务端不同</span>`;
  $('#labGrid').innerHTML = changed.map(x=>card(x[0], x[1])).join('') || '<div class="empty">无差异</div>';
}
function openModal(f){
  const im = DATA.images.find(x=>x.file===f); if(!im) return;
  $('#mImg').src = im.thumb; $('#mImg').alt = im.file;
  $('#mName').textContent = im.file;
  $('#mVerdict').innerHTML = `<span style="color:${VC[im.verdict]}">${VL[im.verdict]}</span> · ${im.reasons.join(' + ')||'无'} · 事件 ${im.event} · ${im.mtime}`
    + `<br>人工: ${GTN[(im.gt||{}).quality]||'未标'} · 人工事件 ${(im.gt||{}).event??'-'} ${isMis(im)?'<b style="color:var(--reject)">≠ 算法判定</b>':''}`;
  const L = {grad95:'梯度95分位(清晰度)', lap_var:'Laplacian方差', tenengrad:'Tenengrad梯度能量',
    mean_l:'平均亮度', std_l:'对比度(std)', over:'过曝比(≥250)', under:'死黑比(≤10)',
    entropy:'灰度熵', edges:'Canny边缘密度', texture:'高频纹理能量',
    colorfulness:'色彩丰富度', noise_ratio:'噪声比(texture/std)', aniso:'方向梯度能量比', block_med:'分块清晰度中位数', bpp:'字节/像素', p_bad:'模型废片概率'};
  $('#mMetrics').innerHTML = Object.keys(L).map(k=>
    `<tr><td>${L[k]}</td><td>${im.metrics[k]}</td></tr>`).join('');
  $('#modal').classList.add('on');
}
document.addEventListener('click', e=>{
  const c = e.target.closest('[data-f]');
  if(c && !c.classList.contains('chip')){ openModal(c.dataset.f); return; }
});
$('#mClose').onclick = ()=> $('#modal').classList.remove('on');
$('#modal').onclick = e=>{ if(e.target.id==='modal') $('#modal').classList.remove('on'); };
document.addEventListener('keydown', e=>{ if(e.key==='Escape') $('#modal').classList.remove('on'); });
document.querySelectorAll('nav button').forEach(b=>{
  b.onclick = ()=>{
    document.querySelectorAll('nav button').forEach(x=>x.classList.remove('on'));
    b.classList.add('on'); state.tab = b.dataset.t;
    ['qc','reject','events','lab'].forEach(t=>$('#tab-'+t).hidden = t!==state.tab);
    if(state.tab==='lab') renderLab();
  };
});
document.querySelectorAll('.chip[data-f]').forEach(c=>{
  c.onclick = ()=>{ document.querySelectorAll('.chip[data-f]').forEach(x=>x.classList.remove('on'));
    c.classList.add('on'); state.f = c.dataset.f; renderQC(); };
});
const reasons = [...new Set(DATA.images.flatMap(im=>im.reasons))];
$('#reasonSel').innerHTML += reasons.map(r=>`<option>${r}</option>`).join('');
$('#reasonSel').onchange = e=>{ state.reason = e.target.value; renderQC(); };
$('#q').oninput = e=>{ state.q = e.target.value.toLowerCase(); renderQC(); };
$('#evq').oninput = e=>{ state.evq = e.target.value.toLowerCase(); renderEvents(); };
$('#evSize').onchange = e=>{ state.evSize = parseInt(e.target.value); renderEvents(); };
$('#labReset').onclick = ()=>{ T = Object.assign({}, T0); renderLab(); };
renderStats(); renderQC(); renderReject(); renderEvents();
</script>
</body>
</html>
"""


def build_html(results, out_dir):
    html = TEMPLATE.replace("__DATA__", json.dumps(results, ensure_ascii=False))
    path = os.path.join(out_dir, "photo-qc-report.html")
    with open(path, "w", encoding="utf-8") as fp:
        fp.write(html)
    return path
