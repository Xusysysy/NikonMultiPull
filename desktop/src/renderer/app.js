'use strict';
/* NikonMultiPull 渲染进程（原生 JS，无框架） */
const $ = (sel, root = document) => root.querySelector(sel);
const $$ = (sel, root = document) => [...root.querySelectorAll(sel)];

let S = { cameras: [], records: [], settings: {}, logs: [], saveDir: '' };
let discovered = [];
let recordFilter = 'ALL';
let lastKey = '';
const progressMap = new Map(); // dedupeKey -> {written,total}
let pinTarget = null;

const fmtBytes = (n) => {
  n = Number(n) || 0;
  if (n < 1024) return `${n} B`;
  if (n < 1024 * 1024) return `${(n / 1024).toFixed(1)} KB`;
  if (n < 1024 * 1024 * 1024) return `${(n / 1024 / 1024).toFixed(2)} MB`;
  return `${(n / 1024 / 1024 / 1024).toFixed(2)} GB`;
};
const fmtTime = (t) => (t ? new Date(t).toLocaleTimeString('zh-CN', { hour12: false }) : '—');
const esc = (s) => String(s ?? '').replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
const STATE_LABEL = { ONLINE: '在线', READY: '在线', OFFLINE: '离线', UNPAIRED: '未配对', CONNECTING: '连接中', PAIRING: '配对中', INIT: '初始化', OPENING_SESSION: '打开会话', DOWNLOADING: '下载中', ERROR: '错误' };

function toast(msg, ms = 2600) {
  const el = $('#toast');
  el.textContent = msg;
  el.classList.remove('hidden');
  clearTimeout(el._t);
  el._t = setTimeout(() => el.classList.add('hidden'), ms);
}

/* ---------- 标签页 ---------- */
$$('.tab').forEach((t) => t.addEventListener('click', () => {
  $$('.tab').forEach((x) => x.classList.toggle('active', x === t));
  $$('.panel').forEach((p) => p.classList.toggle('active', p.id === `tab-${t.dataset.tab}`));
}));

/* ---------- 渲染 ---------- */
function render() {
  renderSummary();
  renderDiscovered();
  renderCameras();
  renderRecords();
  renderSettings();
  renderLogs();
}

function renderSummary() {
  const online = S.cameras.filter((c) => ['ONLINE', 'READY', 'DOWNLOADING'].includes(c.state)).length;
  const downloading = S.cameras.filter((c) => c.state === 'DOWNLOADING').length;
  const done = S.records.filter((r) => r.status === 'DONE').length;
  $('#summary').textContent = `在线 ${online}/${S.cameras.length} · 下载中 ${downloading} · 已拉取 ${done}`;
}

function renderDiscovered() {
  const box = $('#discovered');
  if (!discovered.length) { box.innerHTML = ''; return; }
  box.innerHTML = discovered.map((d) => `
    <div class="disc-chip ${d.known ? 'known' : ''}" data-host="${esc(d.host || d.target || '')}" data-port="${d.port}">
      <span>${esc(d.name || d.host || d.target)} · ${esc(d.host || d.target)}:${d.port} <small>(${esc(d.source || 'mdns')})</small></span>
      ${d.known ? `<span class="badge ${d.paired ? 'ONLINE' : 'UNPAIRED'}">${d.paired ? '已添加/已配对' : '已添加/待配对'}</span>` : ''}
    </div>`).join('');
  $$('.disc-chip', box).forEach((chip) => chip.addEventListener('click', async () => {
    if (chip.classList.contains('known')) { toast('该相机已在列表中'); return; }
    const host = chip.dataset.host; const port = Number(chip.dataset.port) || 15740;
    if (!host) { toast('未能解析主机名，请手动添加 IP'); return; }
    const r = await window.nmp.addManual(host, port, chip.querySelector('span')?.textContent?.split(' · ')[0]);
    if (r.ok) toast(`已添加 ${host}:${port}（${r.online ? '端口可达' : '端口未响应，稍后自动重连'}）`);
  }));
}

function cameraCard(c) {
  const canPair = !c.paired || c.state === 'UNPAIRED';
  const last = c.lastPhoto;
  return `
  <div class="card" data-id="${esc(c.id)}">
    <div class="card-head">
      <div>
        <div class="card-title">${esc(c.name || c.id)}</div>
        <div class="card-sub">${esc(c.host || '')}${c.port ? ':' + c.port : ''}${c.serial ? ' · SN ' + esc(c.serial) : ''}</div>
      </div>
      <span class="badge ${esc(c.state)}">${esc(STATE_LABEL[c.state] || c.state)}</span>
    </div>
    <div class="card-meta">
      <div>配对：<b>${c.paired ? '已配对（GUID 已保存）' : '未配对'}</b></div>
      <div>最后在线：<b>${fmtTime(c.lastOnlineAt)}</b></div>
      <div>队列长度：<b>${c.queue}</b></div>
      <div>已拉取：<b>${c.downloaded}</b></div>
    </div>
    <div class="card-err">${c.lastError ? '最后错误：' + esc(c.lastError) : ''}</div>
    <div class="card-last">
      <div class="thumb">${last ? '🖼️' : '📷'}</div>
      <div>${last ? `最近下载：<b>${esc(last.finalPath.split('/').pop())}</b><br>${fmtTime(last.at)} · ${fmtBytes(last.size)}` : '尚未下载照片'}</div>
    </div>
    <div class="card-actions">
      ${canPair ? `<button class="btn primary" data-act="pair">${c.paired ? '重新配对/输入 PIN' : '输入 PIN 配对'}</button>` : ''}
      <label><input type="checkbox" data-act="autoPull" ${c.autoPull ? 'checked' : ''}/> 自动拉取</label>
      ${c.paired && c.state === 'OFFLINE' ? '<button class="btn" data-act="reconnect">立即重连</button>' : ''}
      <button class="btn danger" data-act="remove">移除</button>
    </div>
  </div>`;
}

function renderCameras() {
  const list = $('#cameraList');
  if (!S.cameras.length) { list.innerHTML = '<div class="empty">还没有相机。点「扫描局域网」发现，或「手动添加 IP」，或点击「仿真：3 台相机」在本机 127.0.0.1 模拟 PTP/IP 多相机。</div>'; return; }
  list.innerHTML = S.cameras.map(cameraCard).join('');
  $$('.card', list).forEach((card) => {
    const id = card.dataset.id;
    const act = (name) => card.querySelector(`[data-act="${name}"]`);
    act('pair')?.addEventListener('click', () => openPin(id));
    act('remove')?.addEventListener('click', async () => { await window.nmp.removeCamera(id); toast('已移除'); });
    act('reconnect')?.addEventListener('click', async () => { toast('等待自动重连…'); });
    act('autoPull')?.addEventListener('change', (e) => window.nmp.setAutoPull(id, e.target.checked));
  });
}

function renderRecords() {
  const body = $('#recordsBody');
  let list = [...S.records].sort((a, b) => (b.updatedAt || 0) - (a.updatedAt || 0));
  if (recordFilter !== 'ALL') list = list.filter((r) => r.status === recordFilter);
  if (!list.length) { body.innerHTML = '<tr><td colspan="9"><div class="empty">暂无传输记录</div></td></tr>'; return; }
  body.innerHTML = list.map((r) => {
    const p = progressMap.get(r.dedupeKey);
    const written = p ? p.written : (r.status === 'DONE' ? r.size : r.bytes || 0);
    const total = p ? p.total : r.size || 1;
    const pct = Math.max(0, Math.min(100, Math.round((written / (total || 1)) * 100)));
    return `<tr data-key="${esc(r.dedupeKey)}">
      <td>${esc(r.cameraName || r.cameraId)}</td>
      <td>${esc(r.originalFilename || r.filename)}</td>
      <td>${fmtBytes(r.size)}</td>
      <td><div class="progress"><i style="width:${pct}%"></i></div><small>${pct}% ${fmtBytes(written)}</small></td>
      <td><span class="badge ${esc(r.status)}">${esc(r.status)}</span></td>
      <td>${r.attempts || 0}</td>
      <td title="${esc(r.error || '')}">${esc((r.error || '').slice(0, 60))}</td>
      <td class="path" title="${esc(r.finalPath || '')}">${esc(r.finalPath || '')}</td>
      <td>${r.status === 'FAILED' || r.status === 'PAUSED' ? '<button class="btn" data-act="retry">重试</button>' : ''}</td>
    </tr>`;
  }).join('');
  $$('tr[data-key]', body).forEach((tr) => {
    tr.querySelector('[data-act="retry"]')?.addEventListener('click', async () => {
      const ok = await window.nmp.retryRecord(tr.dataset.key);
      toast(ok ? '已重新排队' : '重试失败：相机不存在');
    });
  });
}

function renderSettings() {
  const s = S.settings || {};
  const set = (id, v) => { const el = $(id); if (el && document.activeElement !== el) el.value = v ?? ''; };
  if (document.activeElement && document.activeElement.closest && document.activeElement.closest('.settings-grid')) { /* 用户正在编辑设置，跳过回填 */ }
  set('#setPoll', s.pollIntervalMs); set('#setReconcile', s.reconcileIntervalMs); set('#setConcurrency', s.downloadConcurrency);
  set('#setPort', s.cameraPort); set('#setNotReadyRetries', s.objectNotReadyRetries); set('#setTimeout', s.transferTimeoutMs);
  set('#setSaveDir', S.saveDir || s.saveDir || '');
  $('#settingsDump').textContent = JSON.stringify({ ...s, saveDir: S.saveDir || s.saveDir }, null, 2);
}

function renderLogs() {
  const view = $('#logView');
  const atBottom = view.scrollTop + view.clientHeight >= view.scrollHeight - 30;
  view.innerHTML = S.logs.map((l) => `<div class="log-${esc(l.level)}">${fmtTime(l.at)} [${esc(l.level)}] ${esc(l.msg)}${l.extra ? ' ' + esc(typeof l.extra === 'string' ? l.extra : JSON.stringify(l.extra)) : ''}</div>`).join('');
  if (atBottom) view.scrollTop = view.scrollHeight;
}

/* ---------- 交互 ---------- */
$('#btnScan').addEventListener('click', async () => {
  $('#btnScan').disabled = true;
  $('#btnScan').textContent = '扫描中…';
  try {
    discovered = await window.nmp.scan();
    renderDiscovered();
    toast(discovered.length ? `发现 ${discovered.length} 个候选` : '未发现相机：可手动添加 IP 或使用仿真模式');
  } finally { $('#btnScan').disabled = false; $('#btnScan').textContent = '扫描局域网'; }
});

$('#btnAdd').addEventListener('click', () => { $('#modalAdd').classList.remove('hidden'); $('#addHost').focus(); });
$('#addCancel').addEventListener('click', () => $('#modalAdd').classList.add('hidden'));
$('#addOk').addEventListener('click', async () => {
  const host = $('#addHost').value.trim();
  const port = Number($('#addPort').value) || 15740;
  const name = $('#addName').value.trim();
  if (!host) { toast('请输入 IP 地址'); return; }
  const r = await window.nmp.addManual(host, port, name || undefined);
  if (r.ok) { $('#modalAdd').classList.add('hidden'); $('#addHost').value = ''; $('#addName').value = ''; toast(`已添加 ${host}:${port}（${r.online ? '端口可达' : '未响应'}）`); }
  else toast(r.error || '添加失败');
});
$('#addHost').addEventListener('keydown', (e) => { if (e.key === 'Enter') $('#addOk').click(); });

$('#btnSim').addEventListener('click', async () => {
  $('#btnSim').disabled = true;
  try {
    const r = await window.nmp.fakeStart(3, '1234', 1024 * 1024 + 300);
    toast(`仿真已启动：3 台相机，PIN=1234。请逐台点「输入 PIN 配对」`);
  } catch (e) { toast('仿真启动失败：' + e.message); }
  finally { $('#btnSim').disabled = false; }
});
$('#btnSimStop').addEventListener('click', async () => { await window.nmp.fakeStop(); toast('仿真已停止'); });
$('#btnShoot').addEventListener('click', async () => {
  const r = await window.nmp.fakeShoot(1);
  toast(r.ok ? `已推送 ${r.objects.length} 个新对象（ObjectAdded）` : (r.error || '请先启动仿真'));
});

/* PIN 对话框 */
function openPin(cameraId) {
  pinTarget = cameraId;
  const c = S.cameras.find((x) => x.id === cameraId);
  $('#pinTitle').textContent = `输入 PIN — ${c ? (c.name || c.id) : cameraId}`;
  $('#pinInput').value = '';
  $('#pinError').textContent = '';
  $('#modalPin').classList.remove('hidden');
  $('#pinInput').focus();
}
$('#pinCancel').addEventListener('click', () => $('#modalPin').classList.add('hidden'));
async function submitPin() {
  if (!pinTarget) return;
  const pin = $('#pinInput').value.trim();
  if (!pin) { $('#pinError').textContent = '请输入 PIN'; return; }
  $('#pinOk').disabled = true;
  $('#pinError').textContent = '正在配对…';
  try {
    const r = await window.nmp.pair(pinTarget, pin);
    if (r.ok) { $('#modalPin').classList.add('hidden'); toast(`配对成功：${r.name}（GUID 已保存）`); window.nmp.notify('NikonMultiPull', `配对成功：${r.name}`); }
    else $('#pinError').textContent = r.code === 'PAIRING_FAILED' ? 'PIN 错误或相机拒绝配对' : (r.error || '配对失败');
  } finally { $('#pinOk').disabled = false; }
}
$('#pinOk').addEventListener('click', submitPin);
$('#pinInput').addEventListener('keydown', (e) => { if (e.key === 'Enter') submitPin(); });

/* 设置 */
$('#btnChooseDir').addEventListener('click', async () => { const r = await window.nmp.chooseDir(); if (r.ok) toast('保存目录已更新'); });
$('#btnOpenDir').addEventListener('click', () => window.nmp.openSaveDir());
$('#btnSaveSettings').addEventListener('click', async () => {
  const patch = {
    pollIntervalMs: Math.max(100, Number($('#setPoll').value) || 500),
    reconcileIntervalMs: Math.max(2000, Number($('#setReconcile').value) || 30000),
    downloadConcurrency: Math.max(1, Math.min(16, Number($('#setConcurrency').value) || 4)),
    cameraPort: Math.max(1, Math.min(65535, Number($('#setPort').value) || 15740)),
    objectNotReadyRetries: Math.max(0, Number($('#setNotReadyRetries').value) || 0),
    transferTimeoutMs: Math.max(5000, Number($('#setTimeout').value) || 120000),
  };
  const r = await window.nmp.updateSettings(patch);
  $('#settingsHint').textContent = `已保存 ${fmtTime(Date.now())}`;
  toast('设置已保存');
  void r;
});
$('#btnExportLogs').addEventListener('click', async () => {
  const r = await window.nmp.exportLogs();
  if (r.ok) toast('日志已导出：' + r.file); else toast('已取消');
});
$$('.chip[data-f]').forEach((c) => c.addEventListener('click', () => {
  recordFilter = c.dataset.f;
  $$('.chip[data-f]').forEach((x) => x.classList.toggle('active', x === c));
  renderRecords();
}));

/* 实时消息 */
window.nmp.onProgress((p) => { progressMap.set(p.dedupeKey, p); });
window.nmp.onEvent((ev) => { if (ev.eventCode === 0x4002) toast(`相机事件：ObjectAdded handle=${ev.params?.[0]}`, 1200); });
window.nmp.onLog(() => {});
window.nmp.onState((snap) => { S = snap; scheduleRender(); });

let raf = null;
function scheduleRender() {
  if (raf) return;
  raf = setTimeout(() => { raf = null; const k = JSON.stringify([S.cameras.map((c) => [c.id, c.state, c.queue, c.downloaded, c.lastError]), S.records.length, S.logs.length]); if (k !== lastKey) lastKey = k; render(); }, 120);
}

/* 启动 */
(async () => {
  S = await window.nmp.getState();
  render();
  setInterval(async () => { try { S = await window.nmp.getState(); render(); } catch { /* ignore */ } }, 800);
  setInterval(render, 800);
})();
