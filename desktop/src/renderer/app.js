'use strict';
/* 渲染层：与手机端同步的最简 UI —— 顶栏 设备 / ＋添加设备 / 设置；
   设备表格（设备 | 状态 | 下载[下载中+速度] | 操作[丢弃队列/移除(二次确认)]）；添加设备分步引导；设置（保存目录 + 多机同文件夹开关 + 日志） */
const $ = (s, r = document) => r.querySelector(s);
const $$ = (s, r = document) => [...r.querySelectorAll(s)];
const esc = (v) => String(v ?? '').replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

const STATE_LABEL = {
  UNPAIRED: '未配对', CONNECTING: '连接中…', PAIRING: '配对中…', ONLINE: '已连接', OFFLINE: '离线·重连中', ERROR: '出错',
};

function fmtBytes(n) {
  n = Number(n) || 0;
  if (n < 1024) return `${n} B`;
  if (n < 1024 * 1024) return `${(n / 1024).toFixed(1)} KB`;
  return `${(n / 1024 / 1024).toFixed(2)} MB`;
}
function fmtSpeed(bps) {
  bps = Number(bps) || 0;
  if (bps <= 0) return '…';
  if (bps < 1024) return `${bps} B/s`;
  if (bps < 1024 * 1024) return `${(bps / 1024).toFixed(1)} KB/s`;
  return `${(bps / 1024 / 1024).toFixed(1)} MB/s`;
}
function fmtTime(t) {
  if (!t) return '';
  const d = new Date(t);
  const p = (x) => String(x).padStart(2, '0');
  return `${p(d.getHours())}:${p(d.getMinutes())}:${p(d.getSeconds())}`;
}
let toastTimer = null;
function toast(msg, ms = 2600) {
  const el = $('#toast');
  el.textContent = msg;
  el.classList.remove('hidden');
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => el.classList.add('hidden'), ms);
}

let S = { cameras: [], records: [], settings: {}, logs: [], saveDir: '' };
let view = 'devices';
const wiz = { step: 0, found: null, scanning: false, selected: null, connecting: false, error: null };

/* ---------- 视图切换 ---------- */
function setView(v) {
  view = v;
  if (v === 'wizard') { wiz.step = 0; wiz.found = null; wiz.scanning = false; wiz.selected = null; wiz.connecting = false; wiz.error = null; }
  $$('.nav-btn').forEach((b) => b.classList.toggle('active', b.dataset.nav === v));
  $$('.view').forEach((el) => el.classList.toggle('active', el.id === 'view' + v[0].toUpperCase() + v.slice(1)));
  render();
}
$$('.nav-btn').forEach((b) => b.addEventListener('click', () => setView(b.dataset.nav)));

/* ---------- 设备页 ---------- */
function deviceRow(c) {
  const online = c.state === 'ONLINE';
  const t = c.transfer;
  const dl = t
    ? `<div class="dl-on">下载中</div><div class="dl-speed">${esc(t.speedBps > 0 ? fmtSpeed(t.speedBps) : '…')}</div>`
    : '<span class="muted">—</span>';
  const needPair = !c.paired || c.state === 'UNPAIRED' || /InitFail|配对/i.test(c.lastError || '');
  return `
  <div class="trow row" data-id="${esc(c.id)}">
    <div class="col-name">
      <div class="name">${esc(c.name || c.id)}</div>
      <div class="sub">${esc(c.host)}:${esc(c.port)} · 已存 ${c.downloaded || 0} 张${needPair ? ' · 未配对' : ''}</div>
      ${c.lastError ? `<div class="err">${esc(c.lastError)}</div>` : ''}
    </div>
    <div class="col-state"><span class="badge ${esc(c.state)}">${esc(STATE_LABEL[c.state] || c.state)}</span></div>
    <div class="col-dl">${dl}</div>
    <div class="col-act">
      <button class="btn sm" data-act="discard" ${online ? '' : 'disabled'}>丢弃队列</button>
      <button class="btn sm danger" data-act="remove">移除</button>
    </div>
  </div>`;
}

function renderDevices() {
  const cams = S.cameras || [];
  const online = cams.filter((c) => c.state === 'ONLINE').length;
  $('#summary').textContent = `在线 ${online}/${cams.length}`;
  $('#deviceCount').textContent = cams.length ? `(${cams.length})` : '';
  const rows = $('#deviceRows');
  if (!cams.length) {
    rows.innerHTML = '<div class="empty">还没有设备：点上方「＋ 添加设备」，按引导连接相机。</div>';
    return;
  }
  rows.innerHTML = cams.map(deviceRow).join('');
  $$('.trow', rows).forEach((row) => {
    const id = row.dataset.id;
    row.querySelector('[data-act="discard"]')?.addEventListener('click', async () => {
      const connected = await window.nmp.discardQueue(id);
      toast(connected ? '已丢弃队列中的照片（不保存）' : '相机未连接：已清理本地未完成记录');
    });
    row.querySelector('[data-act="remove"]')?.addEventListener('click', () => {
      const c = (S.cameras || []).find((x) => x.id === id);
      const nm = c ? (c.name || c.id) : id;
      if (window.confirm(`移除设备「${nm}」？\n将断开连接并删除该设备配置（已保存的照片不受影响）。`)) window.nmp.removeCamera(id);
    });
  });
}

/* ---------- 添加设备引导 ---------- */
function stepLine(no, text) {
  return `<div class="step-line"><span class="step-no">${no}</span><span>${esc(text)}</span></div>`;
}

async function startScan() {
  wiz.scanning = true;
  wiz.found = null;
  render();
  try { wiz.found = await window.nmp.scan(); } catch { wiz.found = []; }
  wiz.scanning = false;
  render();
}

function isConnected(host) {
  return (S.cameras || []).some((c) => c.host === host && (c.state === 'ONLINE' || c.state === 'CONNECTING' || c.state === 'PAIRING'));
}

async function doConnect(dev) {
  // 1) 添加/确保设备存在
  const r = await window.nmp.addManual(dev.host, dev.port, dev.host);
  if (!r.ok) return r.error || '添加失败';
  const id = r.cameraId;
  // 2) 未配对 → 0x952B → 0x935A（相机屏幕显示「配对完成」需在相机上按确定）
  const st0 = await window.nmp.getState();
  const cam = (st0.cameras || []).find((c) => c.id === id);
  if (!cam || !cam.paired) {
    const p = await window.nmp.pair(id);
    if (!p.ok) return p.error || '配对失败';
  }
  // 3) 等相机按确定后连上（ONLINE）
  const deadline = Date.now() + 120000;
  while (Date.now() < deadline) {
    const st = await window.nmp.getState();
    const c = (st.cameras || []).find((x) => x.id === id);
    if (c && c.state === 'ONLINE') return null;
    await sleep(400);
  }
  return '等待相机确认超时（相机屏幕出现「配对完成」时请按【确定】）';
}

async function connectDevice(dev) {
  wiz.selected = dev;
  wiz.step = 3;
  wiz.connecting = true;
  wiz.error = null;
  render();
  const err = await doConnect(dev);
  wiz.connecting = false;
  if (err) { wiz.error = err; render(); return; }
  wiz.step = 4;
  render();
  setTimeout(() => { if (view === 'wizard' && wiz.step === 4) setView('devices'); }, 700);
}

function renderWizard() {
  const body = $('#wizBody');
  const title = $('#wizTitle');
  if (wiz.step === 0) {
    title.textContent = '添加设备 · 第 1 步 / 2：在相机上开启「连接到计算机」';
    body.innerHTML = `
      ${stepLine('1', '让相机连接与电脑相同的 Wi-Fi 局域网（同一路由器 / 热点）。')}
      ${stepLine('2', '在相机上进入：MENU → 网络菜单 → 连接到计算机（连接至 PC），选择连接到网络并确认。')}
      ${stepLine('3', '建议同时开启「选项 → 自动发送」，这样用相机拍照后会自动传到电脑。')}
      <div class="wiz-actions"><button class="btn primary" id="wizNext">下一步</button><button class="btn ghost" id="wizCancel">取消</button></div>`;
    $('#wizNext').onclick = () => { wiz.step = 1; render(); };
    $('#wizCancel').onclick = () => setView('devices');
  } else if (wiz.step === 1) {
    title.textContent = '第 2 步 / 2：让相机进入等待连接界面';
    body.innerHTML = `
      ${stepLine('1', '完成上一步后，相机屏幕会显示相机名称（如 Z6_3_xxxx）并停留在「正在连接到计算机」的等待界面。')}
      ${stepLine('2', '请保持相机停留在该界面（不要退出、不要休眠），然后点下方「开始搜索」。')}
      <div class="wiz-actions"><button class="btn primary" id="wizSearch">开始搜索</button><button class="btn ghost" id="wizBack">上一步</button></div>`;
    $('#wizSearch').onclick = () => { wiz.step = 2; startScan(); };
    $('#wizBack').onclick = () => { wiz.step = 0; render(); };
  } else if (wiz.step === 2) {
    title.textContent = '正在搜索局域网内的相机';
    let inner = '';
    if (wiz.scanning || wiz.found == null) {
      inner = `<div class="scanning"><span class="spinner"></span>扫描 15740 端口（约需 3~10 秒）…</div>`;
    } else if (!wiz.found.length) {
      inner = `<div class="err">未发现相机</div>
        <div class="hint">请确认：<br>• 相机停在「连接到计算机」等待界面（该界面下 15740 端口才开放）<br>• 相机与电脑在同一 Wi-Fi 局域网<br>• 相机没有休眠</div>`;
    } else {
      inner = `<div class="hint">发现 ${wiz.found.length} 个在线设备，点一个进行连接：</div>
        <div class="found-list">${wiz.found.map((d, i) => {
          const conn = isConnected(d.host);
          return `<div class="found-item ${conn ? 'disabled' : ''}" data-i="${i}">
            <div><div class="name">${esc(d.name || d.host)}</div><div class="sub">${esc(d.host)}:${esc(d.port)}</div></div>
            <div class="${conn ? 'muted' : 'link'}">${conn ? '已连接' : '连接'}</div>
          </div>`;
        }).join('')}</div>`;
    }
    body.innerHTML = `${inner}
      <div class="wiz-actions">
        ${(!wiz.scanning && wiz.found != null) ? '<button class="btn" id="wizRescan">重新搜索</button>' : ''}
        <button class="btn ghost" id="wizBack">上一步</button>
      </div>`;
    if (!wiz.scanning && wiz.found) {
      $$('.found-item', body).forEach((el) => el.addEventListener('click', () => {
        if (el.classList.contains('disabled')) return;
        connectDevice(wiz.found[Number(el.dataset.i)]);
      }));
      const rb = $('#wizRescan'); if (rb) rb.onclick = startScan;
    }
    $('#wizBack').onclick = () => { wiz.step = 1; wiz.scanning = false; render(); };
  } else if (wiz.step === 3) {
    const dev = wiz.selected || { host: '', port: 15740 };
    title.textContent = `正在连接 ${dev.host}:${dev.port}`;
    if (wiz.error) {
      body.innerHTML = `<div class="err">连接失败：${esc(wiz.error)}</div>
        <div class="hint">请确认相机仍停在「连接到计算机」界面，然后重试。</div>
        <div class="wiz-actions"><button class="btn primary" id="wizRetry">重试</button><button class="btn ghost" id="wizBack">返回选择设备</button></div>`;
      $('#wizRetry').onclick = () => connectDevice(dev);
      $('#wizBack').onclick = () => { wiz.step = 2; wiz.error = null; render(); };
    } else {
      body.innerHTML = `<div class="scanning"><span class="spinner"></span>连接中…</div>
        <div class="hint">相机屏幕出现「配对完成」时，请在相机上按【确定】。<br>按确定后电脑会自动连上并开始接收相机队列里的照片。</div>`;
    }
  } else {
    title.textContent = '连接成功';
    body.innerHTML = `<div class="success">✓ 已连接 ${esc((wiz.selected || {}).host || '')}</div>`;
  }
}

/* ---------- 设置页 ---------- */
function renderSettings() {
  const s = S.settings || {};
  const chk = $('#chkSingleFolder');
  chk.checked = !!s.singleFolder;
  $('#saveDirText').textContent = S.saveDir || s.saveDir || '';
  const view = $('#logView');
  view.textContent = (S.logs || []).map((l) => `${fmtTime(l.at)} [${l.level}] ${l.msg}`).join('\n');
}
$('#chkSingleFolder').addEventListener('change', async (e) => {
  await window.nmp.updateSettings({ singleFolder: e.target.checked });
  toast(e.target.checked ? '已开启：所有照片保存到同一个文件夹' : '已关闭：按 相机/日期 分文件夹');
});
$('#btnChooseDir').addEventListener('click', async () => { const r = await window.nmp.chooseDir(); if (r.ok) toast('保存目录已更新'); });
$('#btnOpenDir').addEventListener('click', () => window.nmp.openSaveDir());

/* ---------- 渲染入口 ---------- */
function render() {
  renderDevices();
  if (view === 'wizard') renderWizard();
  if (view === 'settings') renderSettings();
}

let raf = null;
function schedule() { if (raf) return; raf = setTimeout(async () => { raf = null; try { S = await window.nmp.getState(); } catch { /* ignore */ } render(); }, 150); }
window.nmp.onState((snap) => { S = snap; schedule(); });
window.nmp.onLog(() => schedule());

(async () => {
  S = await window.nmp.getState();
  render();
  setInterval(schedule, 1000);
})();
