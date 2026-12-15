'use strict';

/* ============================================================ 基础工具 */

const $ = (sel, root = document) => root.querySelector(sel);
const $$ = (sel, root = document) => Array.from(root.querySelectorAll(sel));

const esc = (s) => String(s ?? '').replace(/[&<>"']/g, (c) => (
  { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]
));
const fmt = (n, d = 2) => (n === null || n === undefined || Number.isNaN(Number(n)))
  ? '—' : Number(n).toFixed(d);
const pct = (n, d = 0) => (n === null || n === undefined) ? '—' : (Number(n) * 100).toFixed(d) + '%';
const kb = (n) => n > 1048576 ? (n / 1048576).toFixed(1) + ' MB' : Math.round(n / 1024) + ' KB';
const shortName = (name) => {
  const base = String(name).replace(/\.[^.]+$/, '');
  return base.length > 16 ? base.slice(-16) : base;
};
const keyOf = (p) => p.a + '|' + p.b;
const clamp = (v, lo, hi) => Math.min(hi, Math.max(lo, v));

let toastTimer = null;
function toast(msg) {
  const t = $('#toast');
  t.textContent = msg;
  t.hidden = false;
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => { t.hidden = true; }, 2600);
}

/* ============================================================ 判定逻辑
 * 与 algo.py 的 decide() 逐行对应：复刻 HybridDetector 的
 * runOrbPath + runClipPath + mergePair。 */

function decide(p, r) {
  const g = p.orb || {};
  const cov = g.coverage || 0;
  const inl = g.inliers || 0;
  const ratio = g.inlierRatio || 0;
  const ssim = (p.ssim === null || p.ssim === undefined) ? null : p.ssim;
  const cos = p.cos || 0;
  const sceneClip = !!p.sameCluster || cos >= 0.82;

  const clipD = () => {
    if (p.sameCluster) return 0.5 + 0.5 * Math.min(1, cos);
    if (cos >= 0.90) return 0.4 + 0.6 * cos;
    if (cos >= 0.82) return 0.25;
    return 0;
  };

  let hard = false, orbD = 0, orbStatus = 'distinct', stage = '';

  if (!(p.sources && p.sources.length)) {
    stage = '无召回（时间 / 哈希都未命中）';
  } else if (r.mode === 'current') {
    const minCov = (g.minCovCur !== undefined && g.minCovCur !== null) ? g.minCovCur : 0.40;
    const ratioThr = (g.ratioThrCur !== undefined && g.ratioThrCur !== null) ? g.ratioThrCur : 0.45;
    const ssimEff = (inl < 25 && cov >= minCov) ? ssim : null;

    if (g.skipSsim) {
      hard = true; orbD = 0.95;
      stage = '现状：stable 几何快路径（跳过 SSIM）';
    } else if (inl >= 25 && ratio >= ratioThr && cov >= minCov) {
      hard = true;
      orbD = Math.min(1, ssimEff === null ? 0.7 : ssimEff);
      stage = '现状：内点 + 覆盖率（SSIM 未参与）';
    } else if (ssimEff !== null && ssimEff >= 0.97 && cov >= minCov) {
      hard = true; orbD = Math.min(1, ssimEff);
      stage = '现状：SSIM ≥ 0.97';
    } else if (ssimEff !== null) {
      if (ssimEff >= 0.80) { orbD = 0.2 + 0.8 * ssimEff; orbStatus = 'soft_similar'; stage = '现状：SSIM 软相似'; }
      else stage = '现状：SSIM 判独立';
    } else {
      orbD = 0.3; orbStatus = 'unknown_low_confidence';
      stage = '现状：未算 SSIM → 低置信度';
    }
  } else {
    const minCov = Number(r.minCov);
    const ratioThr = Number(r.ratioThr);
    const reqSsim = !!r.requireSsim;
    const ssimHard = Number(r.ssimHard);
    const softSsim = Number(r.softSsim);

    if (r.allowStableSkip && g.skipSsim) {
      hard = true; orbD = 0.95; stage = '自定义：stable 快路径';
    } else if (inl >= 25 && ratio >= ratioThr && cov >= minCov &&
               (!reqSsim || (ssim !== null && ssim >= ssimHard))) {
      hard = true;
      orbD = Math.min(1, ssim === null ? 0.7 : ssim);
      stage = reqSsim
        ? `内点 + 覆盖 ≥ ${fmt(minCov)} + SSIM ≥ ${fmt(ssimHard, 3)}`
        : `内点 + 覆盖 ≥ ${fmt(minCov)}`;
    } else if (ssim !== null && ssim >= softSsim) {
      orbD = 0.2 + 0.8 * ssim; orbStatus = 'soft_similar';
      stage = `SSIM ≥ ${fmt(softSsim)} 软相似`;
    } else {
      stage = `不满足硬门（内点 ${inl} / 覆盖 ${fmt(cov, 3)}）`;
    }
  }

  if (hard) return { status: 'hard_excluded', dMmr: Math.max(orbD, clipD()), hard: true, scene: false, stage };
  if (orbStatus === 'unknown_low_confidence' && sceneClip) {
    return { status: 'similar_scene', dMmr: Math.max(orbD, clipD()), hard: false, scene: true, stage: stage + ' → CLIP 相似场景兜底' };
  }
  if (orbStatus === 'unknown_low_confidence') {
    return { status: 'unknown_low_confidence', dMmr: orbD, hard: false, scene: sceneClip, stage };
  }
  if (sceneClip) {
    return { status: 'similar_scene', dMmr: Math.max(orbD, clipD()), hard: false, scene: true, stage: stage + ' → 相似场景' };
  }
  return { status: 'distinct', dMmr: Math.max(orbD, clipD()), hard: false, scene: false, stage };
}

/* ============================================================ 状态 */

const PRESETS = {
  current: { mode: 'current' },
  fixedB: { mode: 'fixed', minCov: 0.25, ratioThr: 0.45, requireSsim: false, allowStableSkip: false, ssimHard: 0.90, softSsim: 0.80 },
  fixedC: { mode: 'fixed', minCov: 0.25, ratioThr: 0.45, requireSsim: true, allowStableSkip: false, ssimHard: 0.90, softSsim: 0.80 },
};

const S = {
  result: null,
  imgMap: new Map(),
  rules: { ...PRESETS.current },
  preset: 'current',
  dec: new Map(),
  groups: [],
  stats: null,
  selKey: null,
  sortKey: 'inliers',
  sortDir: -1,
  filter: 'all',
  lastRun: null,
  timer: null,
};

/* ============================================================ 参数读写 */

function readParams() {
  const num = (id, dflt) => {
    const v = parseFloat($('#' + id).value);
    return Number.isFinite(v) ? v : dflt;
  };
  return {
    maxSide: Math.round(num('p_maxSide', 1280)),
    timeWindowS: num('p_timeWindowS', 120),
    narrativeWindowS: num('p_narrativeWindowS', 1800),
    minInliers: Math.round(num('p_minInliers', 15)),
    orbNfeatures: Math.round(num('p_orbNfeatures', 500)),
    orbNfeaturesFull: Math.round(num('p_orbNfeaturesFull', 1000)),
    hdbscanK: Math.round(num('p_hdbscanK', 4)),
    hdbscanSamples: Math.round(num('p_hdbscanSamples', 2)),
    qualityScale: clamp(num('p_qualityScale', 1), 0.2, 1),
    ssimScope: $('#p_ssimScope').value,
    useTimeBucket: $('#p_useTimeBucket').checked,
  };
}

function qsFromParams(p) {
  const q = new URLSearchParams();
  Object.entries(p).forEach(([k, v]) => q.set(k, typeof v === 'boolean' ? String(v) : String(v)));
  return q.toString();
}

/* ============================================================ 进度 */

function startStatus(title, detail) {
  $('#status').hidden = false;
  $('#statusTitle').textContent = title;
  $('#statusDetail').textContent = detail;
  $('#errorBox').hidden = true;
  const t0 = Date.now();
  $('#statusTimer').textContent = '0.0s';
  clearInterval(S.timer);
  S.timer = setInterval(() => {
    $('#statusTimer').textContent = ((Date.now() - t0) / 1000).toFixed(1) + 's';
  }, 100);
}

function stopStatus() {
  clearInterval(S.timer);
  S.timer = null;
  $('#status').hidden = true;
}

function showError(msg) {
  const box = $('#errorBox');
  box.textContent = msg;
  box.hidden = false;
}

/* ============================================================ 运行 */

async function postJSON(url, body, contentType) {
  const res = await fetch(url, {
    method: 'POST',
    headers: body ? { 'Content-Type': contentType } : {},
    body: body || undefined,
  });
  const text = await res.text();
  let json;
  try { json = JSON.parse(text); } catch (_) {
    throw new Error(`服务端返回非 JSON（HTTP ${res.status}）:\n${text.slice(0, 300)}`);
  }
  if (!json.ok) throw new Error(json.error || '未知错误');
  return json;
}

async function getJSON(url) {
  const res = await fetch(url);
  const text = await res.text();
  let json;
  try { json = JSON.parse(text); } catch (_) {
    throw new Error(`服务端返回非 JSON（HTTP ${res.status}）:\n${text.slice(0, 300)}`);
  }
  if (!json.ok) throw new Error(json.error || '未知错误');
  return json;
}

async function runSample() {
  S.lastRun = { type: 'sample' };
  startStatus('正在加载样例并运行算法…', `${window.__sampleHint || '内置样例'} · 首次约 20 秒`);
  try {
    const json = await getJSON('/api/sample?' + qsFromParams(readParams()));
    onResult(json);
  } catch (e) {
    showError('运行失败：' + e.message);
  } finally {
    stopStatus();
  }
}

async function runZip(file) {
  S.lastRun = { type: 'zip', file };
  startStatus('正在上传并解析 zip…', file.name + ' · ' + kb(file.size));
  try {
    const json = await postJSON('/api/run-zip?' + qsFromParams(readParams()), file, 'application/zip');
    onResult(json);
  } catch (e) {
    showError('运行失败：' + e.message);
  } finally {
    stopStatus();
  }
}

async function runFiles(files) {
  const zip = files.find((f) => /\.zip$/i.test(f.name));
  if (zip) return runZip(zip);

  const fd = new FormData();
  let count = 0;
  for (const f of files) {
    if (/\.zip$/i.test(f.name)) continue;
    fd.append('file', f, f.name);
    count++;
  }
  if (!count) { showError('没有可用的图片文件'); return; }

  S.lastRun = { type: 'files', files };
  startStatus(`正在上传 ${count} 个文件并运行算法…`, '解码 → 质量 → ORB → 判定');
  try {
    const json = await postJSON('/api/run?' + qsFromParams(readParams()), fd, undefined);
    onResult(json);
  } catch (e) {
    showError('运行失败：' + e.message);
  } finally {
    stopStatus();
  }
}

function rerun() {
  if (!S.lastRun) return;
  if (S.lastRun.type === 'sample') return runSample();
  if (S.lastRun.type === 'zip') return runZip(S.lastRun.file);
  if (S.lastRun.type === 'files') return runFiles(S.lastRun.files);
}

/* ============================================================ 结果处理 */

const DATA_URL = 'data:image/jpeg;base64,';

function onResult(json) {
  // 服务端回的是裸 base64，这里统一补成 data URL
  for (const im of json.images) {
    if (im.thumb && !im.thumb.startsWith('data:')) im.thumb = DATA_URL + im.thumb;
    if (im.preview && !im.preview.startsWith('data:')) im.preview = DATA_URL + im.preview;
  }

  S.result = json;
  S.imgMap = new Map(json.images.map((i) => [i.id, i]));
  S.selKey = null;

  if (json.skipped && json.skipped.length) {
    toast(`跳过 ${json.skipped.length} 个文件：` + json.skipped.map((s) => s.name).slice(0, 2).join('、'));
  }
  $('#results').hidden = false;
  applyRules();
  renderAll();
  $('#results').scrollIntoView({ behavior: 'smooth', block: 'start' });
}

function applyRules() {
  S.dec.clear();
  for (const p of S.result.pairs) S.dec.set(keyOf(p), decide(p, S.rules));
  S.groups = buildGroups();
  S.stats = computeStats();
}

/* -------- 分组：hard_excluded 边的连通分量 -------- */
function buildGroups() {
  const ids = S.result.images.map((i) => i.id);
  const par = new Map(ids.map((i) => [i, i]));
  const find = (x) => {
    while (par.get(x) !== x) { par.set(x, par.get(par.get(x))); x = par.get(x); }
    return x;
  };
  const hardPairs = S.result.pairs.filter((p) => S.dec.get(keyOf(p)).hard);
  for (const p of hardPairs) {
    const ra = find(p.a), rb = find(p.b);
    if (ra !== rb) par.set(rb, ra);
  }
  const buckets = new Map();
  for (const id of ids) {
    const r = find(id);
    if (!buckets.has(r)) buckets.set(r, []);
    buckets.get(r).push(id);
  }
  const groups = [...buckets.values()].map((members) => {
    const scored = members.map((id) => ({ id, q: S.imgMap.get(id).quality.score }))
      .sort((x, y) => y.q - x.q);
    const keep = scored[0].id;
    const drops = scored.slice(1).map((s) => s.id);
    const inner = hardPairs.filter((p) => members.includes(p.a) && members.includes(p.b));
    return { members, keep, drops, inner, size: members.length };
  });
  groups.sort((a, b) => b.size - a.size || a.keep.localeCompare(b.keep));
  return groups;
}

function pairRisk(p) {
  const ssim = p.ssim;
  const cov = (p.orb && p.orb.coverage) || 0;
  if (ssim !== null && ssim !== undefined) return ssim < 0.80;
  return cov < 0.10;
}

function computeStats() {
  const total = S.result.images.length;
  const hard = S.result.pairs.filter((p) => S.dec.get(keyOf(p)).hard);
  const riskyPairs = hard.filter(pairRisk);
  const multi = S.groups.filter((g) => g.size > 1);
  const kept = total - multi.reduce((s, g) => s + g.drops.length, 0);

  // 疑似误删：非保留图，且与任何保留图之间没有"扎实"的重复证据
  let suspicious = 0;
  const suspiciousIds = [];
  for (const g of multi) {
    for (const drop of g.drops) {
      const solid = g.inner.some((p) => {
        const other = p.a === drop ? p.b : p.a;
        if (other !== g.keep) return false;
        const ssim = p.ssim;
        const cov = (p.orb && p.orb.coverage) || 0;
        const ovl = (p.orb && p.orb.overlap) || 0;
        return (ssim !== null && ssim !== undefined && ssim >= 0.85) ||
               (ssim === null && cov >= 0.25 && ovl >= 0.5);
      });
      if (!solid) { suspicious++; suspiciousIds.push(drop); }
    }
  }
  return {
    total, pairs: S.result.pairs.length, hard: hard.length,
    riskyPairs: riskyPairs.length, kept, removed: total - kept,
    suspicious, suspiciousIds,
    scene: S.result.pairs.filter((p) => S.dec.get(keyOf(p)).status === 'similar_scene').length,
    riskRemoved: hard.filter(pairRisk).length,
  };
}

/* ============================================================ 渲染 */

function renderAll() {
  renderSummary();
  renderRulebar();
  renderOverview();
  renderQuality();
  renderMatrix();
  renderGroups();
  renderCompare();
  renderData();
}

function renderSummary() {
  const st = S.stats;
  const d = S.result.durationMs || {};
  const secs = ((d.total || 0) / 1000).toFixed(1);
  const keptPct = st.total ? st.kept / st.total : 0;
  $('#summary').innerHTML = `
    <div class="stat accent"><div class="k">图片</div><div class="v">${st.total}</div><div class="s">${st.pairs} 对两两比对</div></div>
    <div class="stat ${st.hard ? 'bad' : 'good'}"><div class="k">判重复</div><div class="v">${st.hard}</div><div class="s">相似场景 ${st.scene} 对</div></div>
    <div class="stat ${keptPct > 0.8 ? 'good' : 'warn'}"><div class="k">去重后保留</div><div class="v">${st.kept}<span class="muted" style="font-size:14px">/${st.total}</span></div><div class="s">删除 ${st.removed} 张</div></div>
    <div class="stat ${st.suspicious ? 'bad' : 'good'}"><div class="k">疑似误删</div><div class="v">${st.suspicious}</div><div class="s">${st.riskRemoved} 对证据不足</div></div>
    <div class="stat"><div class="k">耗时</div><div class="v">${secs}<span class="muted" style="font-size:14px">s</span></div><div class="s">解码 ${(d.decode || 0)}ms · 去重 ${(d.dedup || 0)}ms</div></div>
  `;
}

function renderRulebar() {
  const st = S.stats;
  $('#ruleSummary').textContent = `判重复 ${st.hard} 对 · 保留 ${st.kept}/${st.total} 张`;
  $$('#presets button').forEach((b) => b.classList.toggle('active', b.dataset.mode === S.preset));

  const isCurrent = S.preset === 'current';
  const fixed = S.rules.mode === 'fixed';
  $('#r_minCov').disabled = !fixed;
  $('#r_ratioThr').disabled = !fixed;
  $('#c_requireSsim').disabled = !fixed;
  $('#c_allowStableSkip').disabled = !fixed;
  $('#r_ssimHard').disabled = !fixed || !S.rules.requireSsim;
  $('#r_softSsim').disabled = !fixed;

  $('#v_minCov').textContent = isCurrent ? '自动(×scale⁶)' : fmt(S.rules.minCov);
  $('#v_ratioThr').textContent = isCurrent ? '自动' : fmt(S.rules.ratioThr);
  $('#v_ssimHard').textContent = fmt(S.rules.ssimHard, 3);
  $('#v_softSsim').textContent = fmt(S.rules.softSsim);
  if (fixed) {
    $('#r_minCov').value = S.rules.minCov;
    $('#r_ratioThr').value = S.rules.ratioThr;
    $('#r_ssimHard').value = S.rules.ssimHard;
    $('#r_softSsim').value = S.rules.softSsim;
    $('#c_requireSsim').checked = S.rules.requireSsim;
    $('#c_allowStableSkip').checked = S.rules.allowStableSkip;
  }
}

function verdictText() {
  const st = S.stats;
  const modeName = { current: '现状（保留原 Bug）', fixedB: '修复 B（只修覆盖率门）', fixedC: '修复 C（覆盖率门 + 强制 SSIM）' }[S.preset] || '自定义';
  const bad = st.suspicious > 0;
  const cls = bad ? 'bad' : 'good';
  return `<div class="callout ${cls}">
    <b>${modeName}</b> · 判重复 <b>${st.hard}</b> 对，去重后保留 <b>${st.kept}/${st.total}</b> 张。
    ${bad
      ? `其中 <b>${st.suspicious}</b> 张属于"证据不足却被删"——它们与保留图之间没有任何 SSIM ≥ 0.85 或覆盖率 ≥ 25% 的重复证据，<b>高度疑似误删</b>。`
      : `每一张被删的图都有 SSIM ≥ 0.85 或覆盖率 ≥ 25% 的重复证据，删除依据充分。`}
    ${st.riskyPairs ? `另有 ${st.riskyPairs} 对被判重复但证据偏弱（SSIM < 0.80 或覆盖率 < 10%）。` : ''}
  </div>`;
}

function tileHTML(id, role) {
  const im = S.imgMap.get(id);
  if (!im) return '';
  const cls = role === 'keep' ? 'keep' : role === 'drop' ? 'drop' : '';
  const mark = role === 'keep' ? '保留' : role === 'drop' ? '删除' : '';
  return `<div class="tile ${cls}" title="${esc(im.name)}">
      <img src="${im.thumb}" data-zoom="${im.id}" alt="${esc(im.name)}">
      <div class="cap"><span>${esc(shortName(im.name))}</span><span>${mark || fmt(im.quality.score, 2)}</span></div>
    </div>`;
}

function renderOverview() {
  const st = S.stats;
  const multi = S.groups.filter((g) => g.size > 1);
  const keepIds = S.groups.map((g) => g.keep).filter(Boolean);

  const groupChips = multi.length
    ? multi.map((g) => {
        const risky = g.inner.some(pairRisk);
        return `<div class="group">
          <div class="group-head">
            <span class="gid">簇 ${esc(shortName(S.imgMap.get(g.keep).name))}</span>
            <span class="badge keep">保留 1</span>
            <span class="badge hard">删 ${g.drops.length}</span>
            ${risky ? '<span class="badge risky">含弱证据</span>' : ''}
            <span class="muted sm">内部 ${g.inner.length} 对判重</span>
          </div>
          <div class="group-strip">
            <div class="gcard keep" title="${esc(S.imgMap.get(g.keep).name)}">
              <img src="${S.imgMap.get(g.keep).thumb}" data-zoom="${g.keep}" alt="">
              <div class="cap"><span>${esc(shortName(S.imgMap.get(g.keep).name))}</span><span>${fmt(S.imgMap.get(g.keep).quality.score, 2)}</span></div>
            </div>
            ${g.drops.map((id) => `<div class="gcard dup" title="${esc(S.imgMap.get(id).name)}">
              <img src="${S.imgMap.get(id).thumb}" data-zoom="${id}" alt="">
              <div class="cap"><span>${esc(shortName(S.imgMap.get(id).name))}</span><span>${fmt(S.imgMap.get(id).quality.score, 2)}</span></div>
            </div>`).join('')}
          </div>
        </div>`;
      }).join('')
    : `<div class="callout good">没有任何一对被判为重复，${st.total} 张全部保留。</div>`;

  const order = (id) => keepIds.includes(id) ? 0 : 1;
  const sortedIds = S.result.images.map((i) => i.id).sort((a, b) => order(a) - order(b));

  $('#pane-overview').innerHTML = `
    ${verdictText()}
    <div class="card">
      <h3>去重结论 <span class="muted sm">绿框=保留 · 红框=删除</span></h3>
      <div class="strip">${sortedIds.map((id) => tileHTML(id, keepIds.includes(id) ? 'keep' : 'drop')).join('')}</div>
    </div>
    <div class="card">
      <h3>重复簇 <span class="muted sm">${multi.length} 个</span></h3>
      ${groupChips}
    </div>
    <div class="card">
      <h3>为什么会被判重复</h3>
      <table>
        <thead><tr><th>判定路径</th><th class="num">对数</th><th>说明</th></tr></thead>
        <tbody>${stageTableRows()}</tbody>
      </table>
    </div>
  `;
}

function stageTableRows() {
  const map = new Map();
  for (const p of S.result.pairs) {
    const d = S.dec.get(keyOf(p));
    if (!d.hard) continue;
    const k = d.stage;
    map.set(k, (map.get(k) || 0) + 1);
  }
  const rows = [...map.entries()].sort((a, b) => b[1] - a[1]);
  if (!rows.length) return '<tr><td colspan="3" class="muted">无</td></tr>';
  return rows.map(([k, v]) => {
    const hint = k.includes('跳过 SSIM') || k.includes('SSIM 未参与')
      ? 'SSIM 未参与判定，仅凭内点/覆盖率就判死'
      : k.includes('SSIM ≥')
        ? 'SSIM 参与，证据相对充分'
        : '按当前规则判定';
    return `<tr><td>${esc(k)}</td><td class="num">${v}</td><td class="muted">${hint}</td></tr>`;
  }).join('');
}

function renderQuality() {
  const imgs = [...S.result.images].sort((a, b) => b.quality.score - a.quality.score);
  const n = imgs.length;

  // QualityBackend 的合成分实际落在 0.5~0.8 区间，用绝对阈值会出现"全黄"，
  // 因此按本批次内的分位着色（前 30% 绿、后 30% 黄），数值仍显示绝对值。
  const rankOf = new Map(imgs.map((im, i) => [im.id, i]));

  const bars = imgs.map((im) => {
    const q = im.quality;
    const r = rankOf.get(im.id) / Math.max(1, n - 1);
    const cls = r <= 0.3 ? 'hi' : r >= 0.7 ? 'lo' : '';
    const w = clamp(q.score * 100, 2, 100);
    return `<div class="qrow">
      <div class="name" title="${esc(im.name)}">${esc(shortName(im.name))}</div>
      <div class="qbar"><i class="${cls}" style="width:${w}%"></i></div>
      <div class="val mono">${fmt(q.score, 3)}</div>
    </div>`;
  }).join('');

  const rows = imgs.map((im) => {
    const q = im.quality;
    return `<tr>
      <td>${esc(shortName(im.name))}</td>
      <td class="num">${fmt(q.score, 3)}</td>
      <td class="num">${fmt(q.laplacianVariance, 1)}</td>
      <td class="num">${fmt(q.blockedLaplacian, 1)}</td>
      <td class="num">${fmt(q.tenengrad, 0)}</td>
      <td class="num">${pct(q.darkRatio, 1)}</td>
      <td class="num">${pct(q.brightRatio, 1)}</td>
      <td class="num">${fmt(q.motionPenalty, 2)}</td>
      <td>${q.gatePass ? '<span class="badge keep">通过</span>' : `<span class="badge hard">${esc(q.gateReasons.join(','))}</span>`}</td>
    </tr>`;
  }).join('');

  $('#pane-quality').innerHTML = `
    <div class="card">
      <h3>质量分排序 <span class="muted sm">QualityBackend · 越高越好 · 条长=绝对分</span></h3>
      ${bars}
    </div>
    <div class="card">
      <h3>明细</h3>
      <div class="tablewrap"><table>
        <thead><tr>
          <th>图片</th><th class="num">score</th><th class="num">lapVar</th>
          <th class="num">blockedLap</th><th class="num">tenengrad</th>
          <th class="num">暗部</th><th class="num">高光</th><th class="num">拖影</th><th>曝光门控</th>
        </tr></thead>
        <tbody>${rows}</tbody>
      </table></div>
    </div>
  `;
}

function renderMatrix() {
  const imgs = S.result.images;
  const n = imgs.length;
  if (n > 60) {
    $('#pane-matrix').innerHTML = `<div class="callout info">图片共 ${n} 张，矩阵过大（${n}×${n}），请用"逐对对比"查看明细。</div>`;
    return;
  }
  const idx = new Map(imgs.map((im, i) => [im.id, i]));
  const cells = [];
  cells.push('<div class="cell diag"></div>');
  for (let j = 0; j < n; j++) cells.push(`<div class="h">${esc(shortName(imgs[j].name).slice(-6))}</div>`);
  for (let i = 0; i < n; i++) {
    cells.push(`<div class="h">${esc(shortName(imgs[i].name).slice(-6))}</div>`);
    for (let j = 0; j < n; j++) {
      if (i === j) { cells.push('<div class="cell diag"></div>'); continue; }
      const a = imgs[i].id, b = imgs[j].id;
      const p = S.result.pairs.find((x) => (x.a === a && x.b === b) || (x.a === b && x.b === a));
      if (!p) { cells.push('<div class="cell"></div>'); continue; }
      const d = S.dec.get(keyOf(p));
      const cls = d.hard ? 'hard' : d.status === 'similar_scene' ? 'scene' : d.status === 'soft_similar' ? 'soft' : 'distinct';
      const tip = `${imgs[i].name} × ${imgs[j].name}\n判定：${labelOf(d.status)}\n${d.stage}\n内点 ${p.orb.inliers} · 覆盖 ${fmt(p.orb.coverage, 3)} · SSIM ${p.ssim === null ? '未算' : fmt(p.ssim, 3)} · 余弦 ${fmt(p.cos, 3)}`;
      cells.push(`<div class="cell ${cls} ${S.selKey === keyOf(p) ? 'sel' : ''}" data-pair="${keyOf(p)}" title="${esc(tip)}"></div>`);
    }
  }
  const size = 22;
  $('#pane-matrix').innerHTML = `
    <div class="card">
      <h3>配对矩阵 <span class="muted sm">${n}×${n} · 点格子看明细</span></h3>
      <div class="matrix-wrap">
        <div class="matrix" style="grid-template-columns: ${size}px repeat(${n}, ${size}px);">${cells.join('')}</div>
      </div>
      <div class="legend">
        <span><i style="background:var(--red)"></i>判重复</span>
        <span><i style="background:color-mix(in srgb, var(--amber) 85%, #ffffff)"></i>相似场景</span>
        <span><i style="background:var(--bg-elev-2)"></i>独立</span>
      </div>
    </div>
  `;
}

function labelOf(status) {
  return ({
    hard_excluded: '判重复', similar_scene: '相似场景', soft_similar: '软相似',
    unknown_low_confidence: '低置信度', distinct: '独立',
  })[status] || status;
}

function badgeOf(status) {
  const cls = ({ hard_excluded: 'hard', similar_scene: 'scene', soft_similar: 'soft', unknown_low_confidence: 'unknown' })[status] || 'distinct';
  return `<span class="badge ${cls}">${labelOf(status)}</span>`;
}

function renderGroups() {
  const multi = S.groups.filter((g) => g.size > 1);
  if (!multi.length) {
    $('#pane-groups').innerHTML = `<div class="card"><div class="callout good">没有重复簇，全部 ${S.stats.total} 张独立保留。</div></div>`;
    return;
  }
  const html = multi.map((g, i) => {
    const risky = g.inner.some(pairRisk);
    const dropRows = g.drops.map((id) => {
      const rel = g.inner.find((p) => p.a === id || p.b === id);
      const ssim = rel ? rel.ssim : null;
      const cov = rel ? (rel.orb.coverage || 0) : 0;
      return `<tr>
        <td>${esc(shortName(S.imgMap.get(id).name))}</td>
        <td class="num">${fmt(S.imgMap.get(id).quality.score, 3)}</td>
        <td class="num">${ssim === null || ssim === undefined ? '未算' : fmt(ssim, 3)}</td>
        <td class="num">${pct(cov, 1)}</td>
        <td>${ssim !== null && ssim !== undefined && ssim < 0.80 ? '<span class="badge risky">证据弱</span>' : '<span class="muted">—</span>'}</td>
      </tr>`;
    }).join('');
    return `<div class="group">
      <div class="group-head">
        <span class="gid">簇 ${i + 1}</span>
        <span class="badge keep">保留 ${esc(shortName(S.imgMap.get(g.keep).name))}</span>
        <span class="badge hard">删除 ${g.drops.length}</span>
        ${risky ? '<span class="badge risky">含弱证据</span>' : ''}
      </div>
      <div class="group-strip">
        <div class="gcard keep" title="${esc(S.imgMap.get(g.keep).name)}">
          <img src="${S.imgMap.get(g.keep).thumb}" data-zoom="${g.keep}" alt="">
          <div class="cap"><span>${esc(shortName(S.imgMap.get(g.keep).name))}</span><span>${fmt(S.imgMap.get(g.keep).quality.score, 2)}</span></div>
        </div>
        ${g.drops.map((id) => `<div class="gcard dup" title="${esc(S.imgMap.get(id).name)}">
          <img src="${S.imgMap.get(id).thumb}" data-zoom="${id}" alt="">
          <div class="cap"><span>${esc(shortName(S.imgMap.get(id).name))}</span><span>${fmt(S.imgMap.get(id).quality.score, 2)}</span></div>
        </div>`).join('')}
      </div>
      <div style="margin-top:10px">
        <table>
          <thead><tr><th>被删图片</th><th class="num">质量分</th><th class="num">SSIM</th><th class="num">覆盖率</th><th>证据</th></tr></thead>
          <tbody>${dropRows}</tbody>
        </table>
      </div>
    </div>`;
  }).join('');
  $('#pane-groups').innerHTML = `<div class="card"><h3>重复簇明细 <span class="muted sm">${multi.length} 个簇</span></h3>${html}</div>`;
}

/* -------- 逐对对比 -------- */

function filteredPairs() {
  let list = S.result.pairs.map((p) => ({ p, d: S.dec.get(keyOf(p)) }));
  if (S.filter === 'hard') list = list.filter((x) => x.d.hard);
  else if (S.filter === 'scene') list = list.filter((x) => x.d.status === 'similar_scene');
  else if (S.filter === 'distinct') list = list.filter((x) => x.d.status === 'distinct');
  else if (S.filter === 'risky') list = list.filter((x) => x.d.hard && pairRisk(x.p));

  const get = (x) => {
    switch (S.sortKey) {
      case 'inliers': return x.p.orb.inliers || 0;
      case 'coverage': return x.p.orb.coverage || 0;
      case 'ssim': return x.p.ssim === null ? -1 : x.p.ssim;
      case 'cos': return x.p.cos || 0;
      case 'dt': return x.p.dt;
      case 'dmr': return x.d.dMmr;
      default: return 0;
    }
  };
  list.sort((a, b) => (get(a) - get(b)) * S.sortDir);
  return list;
}

function renderCompare() {
  const list = filteredPairs();
  if (!S.selKey && list.length) S.selKey = keyOf(list[0].p);

  const th = (key, label) =>
    `<th class="num" data-sort="${key}">${label}${S.sortKey === key ? `<span class="arrow">${S.sortDir > 0 ? '▲' : '▼'}</span>` : ''}</th>`;

  const rows = list.map(({ p, d }) => `
    <tr class="clickable ${S.selKey === keyOf(p) ? 'sel' : ''}" data-pair="${keyOf(p)}">
      <td>${esc(shortName(S.imgMap.get(p.a).name))}</td>
      <td>${esc(shortName(S.imgMap.get(p.b).name))}</td>
      <td class="num">${fmt(p.dt, 0)}s</td>
      <td class="num">${p.orb.inliers || 0}</td>
      <td class="num">${pct(p.orb.coverage, 1)}</td>
      <td class="num">${p.ssim === null || p.ssim === undefined ? '<span class="muted">未算</span>' : fmt(p.ssim, 3)}</td>
      <td class="num">${fmt(p.cos, 3)}</td>
      <td>${badgeOf(d.status)}</td>
    </tr>`).join('');

  const filters = [
    ['all', `全部 ${S.result.pairs.length}`],
    ['hard', `判重复 ${S.stats.hard}`],
    ['risky', `证据弱 ${S.stats.riskyPairs}`],
    ['scene', `相似场景 ${S.stats.scene}`],
    ['distinct', '独立'],
  ].map(([k, label]) => `<button class="ghost sm ${S.filter === k ? 'on' : ''}" data-filter="${k}">${label}</button>`).join('');

  const sel = S.result.pairs.find((p) => keyOf(p) === S.selKey);
  let detail = '<div class="callout info">点下方表格任意一行查看两张图的并排对比与全部指标。</div>';
  if (sel) {
    const d = S.dec.get(keyOf(sel));
    const ia = S.imgMap.get(sel.a), ib = S.imgMap.get(sel.b);
    const g = sel.orb || {};
    const metric = (k, v) => `<div class="metric"><div class="k">${k}</div><div class="v">${v}</div></div>`;
    detail = `
      <div class="card">
        <h3>
          ${esc(shortName(ia.name))} × ${esc(shortName(ib.name))}
          ${badgeOf(d.status)}
          ${d.hard && pairRisk(sel) ? '<span class="badge risky">证据弱</span>' : ''}
        </h3>
        <div class="cmp-grid">
          <div class="cmp-side">
            <img src="${ia.preview}" data-zoom="${ia.id}" alt="">
            <div class="cap"><span>${esc(ia.name)}</span><span class="mono">Q ${fmt(ia.quality.score, 3)}</span></div>
          </div>
          <div class="cmp-side">
            <img src="${ib.preview}" data-zoom="${ib.id}" alt="">
            <div class="cap"><span>${esc(ib.name)}</span><span class="mono">Q ${fmt(ib.quality.score, 3)}</span></div>
          </div>
        </div>
        <div class="metrics">
          ${metric('Δt', fmt(sel.dt, 0) + 's')}
          ${metric('感知哈希', sel.hamming + ' / 256')}
          ${metric('ORB 内点', g.inliers || 0)}
          ${metric('互匹配', g.mutual || 0)}
          ${metric('内点比', fmt(g.inlierRatio, 3))}
          ${metric('覆盖率', pct(g.coverage, 1))}
          ${metric('重叠率', pct(g.overlap, 1))}
          ${metric('对齐 SSIM', sel.ssim === null || sel.ssim === undefined ? '未算' : fmt(sel.ssim, 4))}
          ${metric('CLIP 余弦', fmt(sel.cos, 4))}
          ${metric('dMmr', fmt(d.dMmr, 3))}
        </div>
        <div class="callout info" style="margin-top:12px">
          <b>判定路径：</b>${esc(d.stage)}<br>
          <span class="muted sm">召回来源：${(sel.sources || []).join(' + ') || '无'} · 几何原因：${esc(g.reason || '—')} · 覆盖率门 ${fmt(g.minCovCur, 4)} · 内点比门 ${fmt(g.ratioThrCur, 3)}</span>
        </div>
      </div>`;
  }

  $('#pane-compare').innerHTML = `
    <div class="card">
      <h3>配对筛选 <span class="muted sm">共 ${S.result.pairs.length} 对</span></h3>
      <div class="picker">${filters}</div>
    </div>
    ${detail}
    <div class="card">
      <h3>配对明细 <span class="muted sm">点表头排序 · 点行看对比</span></h3>
      <div class="tablewrap" style="max-height:48vh">
        <table>
          <thead><tr>
            <th>A</th><th>B</th>${th('dt', 'Δt')}${th('inliers', '内点')}
            ${th('coverage', '覆盖')}${th('ssim', 'SSIM')}${th('cos', '余弦')}<th>判定</th>
          </tr></thead>
          <tbody>${rows || '<tr><td colspan="8" class="muted">该筛选下没有记录</td></tr>'}</tbody>
        </table>
      </div>
    </div>
  `;
}

/* -------- 数据 / 校验 -------- */

function consistency() {
  let mismatch = 0, checked = 0;
  for (const p of S.result.pairs) {
    if (!p.current) continue;
    const mine = decide(p, { mode: 'current' });
    checked++;
    if (mine.status !== p.current.status || Math.abs(mine.dMmr - p.current.dMmr) > 0.02) mismatch++;
  }
  return { checked, mismatch };
}

function renderData() {
  const r = S.result;
  const c = consistency();
  const p = r.params || {};
  const d = r.durationMs || {};
  const tsSources = {};
  for (const im of r.images) tsSources[im.tsSource] = (tsSources[im.tsSource] || 0) + 1;

  const warn = (r.warnings || []).length
    ? `<div class="callout warn"><b>警告</b><br>${r.warnings.map(esc).join('<br>')}</div>` : '';
  const sk = (r.skipped || []).length
    ? `<div class="callout bad"><b>跳过 ${r.skipped.length} 个文件</b><br>${r.skipped.slice(0, 20).map((s) => `${esc(s.name)} — ${esc(s.reason)}`).join('<br>')}</div>` : '';

  $('#pane-data').innerHTML = `
    <div class="card">
      <h3>参数与耗时</h3>
      <div class="metrics">
        <div class="metric"><div class="k">resizeScale</div><div class="v">${fmt(r.resizeScale, 4)}</div></div>
        <div class="metric"><div class="k">maxSide</div><div class="v">${p.maxSide}</div></div>
        <div class="metric"><div class="k">timeWindowS</div><div class="v">${p.timeWindowS}</div></div>
        <div class="metric"><div class="k">minInliers</div><div class="v">${p.minInliers}</div></div>
        <div class="metric"><div class="k">SSIM 范围</div><div class="v" style="font-size:13px">${esc(r.ssimScope || p.ssimScope)}</div></div>
        <div class="metric"><div class="k">解码</div><div class="v">${d.decode || 0}ms</div></div>
        <div class="metric"><div class="k">去重</div><div class="v">${d.dedup || 0}ms</div></div>
        <div class="metric"><div class="k">总耗时</div><div class="v">${((d.total || 0) / 1000).toFixed(1)}s</div></div>
      </div>
      <div class="muted sm" style="margin-top:10px">
        时间戳来源：${Object.entries(tsSources).map(([k, v]) => `${k}×${v}`).join(' · ') || '—'}
        ${Object.keys(tsSources).includes('order') ? '（"order" 表示无 meta/EXIF，按文件顺序推算，时间召回可能失真）' : ''}
      </div>
    </div>

    <div class="card">
      <h3>一致性校验 <span class="muted sm">页面复算 vs 服务端"现状"判定</span></h3>
      <div class="callout ${c.mismatch ? 'bad' : 'good'}">
        ${c.checked} 对中 <b>${c.checked - c.mismatch}</b> 对完全一致${c.mismatch ? `，<b>${c.mismatch}</b> 对不一致（判定逻辑可能存在偏差）` : '，页面与服务端判定逻辑一致'}。
      </div>
      ${warn}${sk}
    </div>

    <div class="card">
      <h3>导出</h3>
      <div class="dl-row">
        <button class="ghost" id="dlJson">完整 JSON</button>
        <button class="ghost" id="dlPairs">配对 CSV</button>
        <button class="ghost" id="dlQuality">质量 CSV</button>
      </div>
    </div>

    <div class="card">
      <h3>原始结果（截断预览）</h3>
      <pre class="json">${esc(JSON.stringify({
        params: r.params, resizeScale: r.resizeScale, counts: r.counts,
        durationMs: r.durationMs,
        images: r.images.slice(0, 3).map((i) => ({ ...i, thumb: '<base64>', preview: '<base64>' })),
        pairs: r.pairs.slice(0, 4).map((pp) => ({ ...pp, orb: pp.orb })),
      }, null, 2))}</pre>
    </div>
  `;
}

/* ============================================================ 导出 */

function download(name, text, mime = 'application/json') {
  const blob = new Blob([text], { type: mime + ';charset=utf-8' });
  const a = document.createElement('a');
  a.href = URL.createObjectURL(blob);
  a.download = name;
  a.click();
  setTimeout(() => URL.revokeObjectURL(a.href), 4000);
}

function exportJSON() {
  const payload = {
    tool: 'G520 algo-lab',
    exportedAt: new Date().toISOString(),
    rules: S.rules,
    preset: S.preset,
    stats: S.stats,
    groups: S.groups.map((g) => ({ keep: g.keep, drops: g.drops, size: g.size })),
    result: S.result,
    decisions: S.result.pairs.map((p) => ({ a: p.a, b: p.b, ...S.dec.get(keyOf(p)) })),
  };
  download(`algo-lab-${Date.now()}.json`, JSON.stringify(payload, null, 2));
}

function exportPairsCSV() {
  const head = ['a', 'b', 'dt', 'hamming', 'inliers', 'mutual', 'inlierRatio', 'coverage',
    'overlap', 'ssim', 'cos', 'status', 'hard', 'dMmr', 'stage'];
  const lines = [head.join(',')];
  for (const p of S.result.pairs) {
    const d = S.dec.get(keyOf(p));
    const row = [p.a, p.b, fmt(p.dt, 1), p.hamming, p.orb.inliers, p.orb.mutual,
      fmt(p.orb.inlierRatio, 4), fmt(p.orb.coverage, 4), fmt(p.orb.overlap, 4),
      p.ssim === null ? '' : fmt(p.ssim, 4), fmt(p.cos, 4), d.status, d.hard ? 1 : 0,
      fmt(d.dMmr, 4), '"' + String(d.stage).replace(/"/g, '""') + '"'];
    lines.push(row.join(','));
  }
  download(`pairs-${Date.now()}.csv`, lines.join('\n'), 'text/csv');
}

function exportQualityCSV() {
  const head = ['id', 'name', 'score', 'lapVar', 'blockedLap', 'tenengrad', 'darkRatio',
    'brightRatio', 'motionPenalty', 'gatePass', 'gateReasons'];
  const lines = [head.join(',')];
  for (const im of S.result.images) {
    const q = im.quality;
    lines.push([im.id, '"' + im.name + '"', fmt(q.score, 4), fmt(q.laplacianVariance, 2),
      fmt(q.blockedLaplacian, 2), fmt(q.tenengrad, 2), fmt(q.darkRatio, 4),
      fmt(q.brightRatio, 4), fmt(q.motionPenalty, 4), q.gatePass ? 1 : 0,
      '"' + (q.gateReasons || []).join('|') + '"'].join(','));
  }
  download(`quality-${Date.now()}.csv`, lines.join('\n'), 'text/csv');
}

/* ============================================================ 事件绑定 */

function setPreset(mode) {
  S.preset = mode;
  S.rules = { ...PRESETS[mode] };
  applyRules();
  renderAll();
}

function bind() {
  // 主题
  $('#themeBtn').addEventListener('click', () => {
    const light = document.documentElement.dataset.theme === 'light';
    document.documentElement.dataset.theme = light ? '' : 'light';
    $('#themeBtn').textContent = light ? '浅色' : '深色';
  });

  // 参数面板
  $('#paramsToggle').addEventListener('click', () => {
    const body = $('#paramsBody');
    const open = body.hidden;
    body.hidden = !open;
    $('#paramsToggle').setAttribute('aria-expanded', String(open));
  });
  $('#rerunBtn').addEventListener('click', rerun);

  // 选择文件
  $('#pickFiles').addEventListener('click', () => $('#fileInput').click());
  $('#pickDir').addEventListener('click', () => $('#dirInput').click());
  $('#loadSample').addEventListener('click', runSample);
  $('#fileInput').addEventListener('change', (e) => {
    if (e.target.files.length) runFiles(Array.from(e.target.files));
    e.target.value = '';
  });
  $('#dirInput').addEventListener('change', (e) => {
    if (e.target.files.length) runFiles(Array.from(e.target.files));
    e.target.value = '';
  });

  // 拖拽
  const dz = $('#dropzone');
  ['dragenter', 'dragover'].forEach((ev) => dz.addEventListener(ev, (e) => {
    e.preventDefault(); dz.classList.add('drag');
  }));
  ['dragleave', 'drop'].forEach((ev) => dz.addEventListener(ev, (e) => {
    e.preventDefault(); dz.classList.remove('drag');
  }));
  dz.addEventListener('drop', async (e) => {
    const items = e.dataTransfer.items;
    if (items && items.length && items[0].webkitGetAsEntry) {
      const files = [];
      const walk = async (entry, path = '') => {
        if (entry.isFile) {
          const f = await new Promise((res, rej) => entry.file(res, rej));
          Object.defineProperty(f, 'name', { value: path + f.name });
          files.push(f);
        } else if (entry.isDirectory) {
          const reader = entry.createReader();
          const entries = await new Promise((res) => reader.readEntries(res, () => res([])));
          for (const en of entries) await walk(en, path + entry.name + '/');
        }
      };
      const entries = [];
      for (const it of items) {
        const en = it.webkitGetAsEntry();
        if (en) entries.push(en);
      }
      for (const en of entries) await walk(en);
      if (files.length) return runFiles(files);
    }
    if (e.dataTransfer.files.length) runFiles(Array.from(e.dataTransfer.files));
  });

  // 预设
  $('#presets').addEventListener('click', (e) => {
    const btn = e.target.closest('button[data-mode]');
    if (btn) setPreset(btn.dataset.mode);
  });

  // 滑块
  const onSlider = () => {
    S.rules.mode = 'fixed';
    S.preset = 'custom';
    S.rules.minCov = parseFloat($('#r_minCov').value);
    S.rules.ratioThr = parseFloat($('#r_ratioThr').value);
    S.rules.ssimHard = parseFloat($('#r_ssimHard').value);
    S.rules.softSsim = parseFloat($('#r_softSsim').value);
    S.rules.requireSsim = $('#c_requireSsim').checked;
    S.rules.allowStableSkip = $('#c_allowStableSkip').checked;
    applyRules();
    renderAll();
  };
  ['#r_minCov', '#r_ratioThr', '#r_ssimHard', '#r_softSsim'].forEach((s) => {
    $(s).addEventListener('input', onSlider);
  });
  ['#c_requireSsim', '#c_allowStableSkip'].forEach((s) => {
    $(s).addEventListener('change', onSlider);
  });

  // 标签页
  $('#tabs').addEventListener('click', (e) => {
    const btn = e.target.closest('button[data-tab]');
    if (!btn) return;
    $$('#tabs button').forEach((b) => b.classList.toggle('active', b === btn));
    ['overview', 'quality', 'matrix', 'groups', 'compare', 'data'].forEach((t) => {
      $('#pane-' + t).hidden = t !== btn.dataset.tab;
    });
  });

  // 结果区代理
  $('#results').addEventListener('click', (e) => {
    const zoom = e.target.closest('[data-zoom]');
    if (zoom) {
      const im = S.imgMap.get(zoom.dataset.zoom);
      if (im) { $('#lightboxImg').src = im.preview; $('#lightbox').hidden = false; }
      return;
    }
    const filt = e.target.closest('[data-filter]');
    if (filt) { S.filter = filt.dataset.filter; renderCompare(); return; }

    const sorter = e.target.closest('th[data-sort]');
    if (sorter) {
      const k = sorter.dataset.sort;
      if (S.sortKey === k) S.sortDir *= -1; else { S.sortKey = k; S.sortDir = -1; }
      renderCompare();
      return;
    }

    const pairEl = e.target.closest('[data-pair]');
    if (pairEl) {
      S.selKey = pairEl.dataset.pair;
      $$('#tabs button').forEach((b) => b.classList.toggle('active', b.dataset.tab === 'compare'));
      ['overview', 'quality', 'matrix', 'groups', 'compare', 'data'].forEach((t) => {
        $('#pane-' + t).hidden = t !== 'compare';
      });
      renderCompare();
      renderMatrix();
      $('#pane-compare').scrollIntoView({ behavior: 'smooth', block: 'start' });
      return;
    }

    if (e.target.id === 'dlJson') return exportJSON();
    if (e.target.id === 'dlPairs') return exportPairsCSV();
    if (e.target.id === 'dlQuality') return exportQualityCSV();
  });

  $('#exportBtn').addEventListener('click', exportJSON);
  $('#lightbox').addEventListener('click', () => { $('#lightbox').hidden = true; });
  document.addEventListener('keydown', (e) => {
    if (e.key === 'Escape') $('#lightbox').hidden = true;
  });
}

/* ============================================================ 启动 */

async function boot() {
  bind();
  try {
    const h = await getJSON('/api/health');
    $('#engineChip').textContent = 'OpenCV ' + h.opencv;
    const btn = $('#loadSample');
    if (h.sampleExists && h.sampleCount > 1) {
      btn.textContent = `加载样例（${h.sampleCount} 张）`;
      btn.disabled = false;
      window.__sampleHint = `${h.sampleCount} 张`;
    } else {
      btn.textContent = '样例不可用';
      btn.disabled = true;
      btn.title = '未找到样例目录，请直接上传图片';
    }
  } catch (_) {
    $('#engineChip').textContent = '服务未连接';
  }
}

boot();
