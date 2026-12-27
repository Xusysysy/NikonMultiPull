'use strict';
/* 渲染层：单页最简 UI（相机列表 + 照片列表 + 日志）。所有数据来自 window.nmp.getState()/onState。 */
const $ = (s, r = document) => r.querySelector(s);
const $$ = (s, r = document) => [...r.querySelectorAll(s)];
const esc = (v) => String(v ?? '').replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));

const STATE_LABEL = {
  UNPAIRED: '未配对', CONNECTING: '连接中…', PAIRING: '配对中…', ONLINE: '已连接',
  DOWNLOADING: '下载中…', OFFLINE: '离线·自动重连', ERROR: '出错',
};
const RECORD_LABEL = { QUEUED: '排队中', DOWNLOADING: '下载中', PAUSED: '已暂停·自动续传', FAILED: '失败', DONE: '完成' };

function fmtBytes(n) {
  n = Number(n) || 0;
  if (n < 1024) return `${n} B`;
  if (n < 1024 * 1024) return `${(n / 1024).toFixed(1)} KB`;
  return `${(n / 1024 / 1024).toFixed(2)} MB`;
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

let S = { cameras: [], records: [], logs: [], saveDir: '' };
let pinTarget = null;

function cameraCard(c) {
  const online = c.state === 'ONLINE';
  const needPair = !c.paired || c.state === 'UNPAIRED' || /InitFail|配对/i.test(c.lastError || '');
  return `
  <div class="card" data-id="${esc(c.id)}">
    <div class="card-head">
      <div class="card-title">${esc(c.name || c.id)}</div>
      <span class="badge ${esc(c.state)}">${esc(STATE_LABEL[c.state] || c.state)}</span>
    </div>
    <div class="card-sub">${esc(c.host)}:${esc(c.port)}${c.paired ? ' · 已配对' : ' · 未配对'} · 已拉取 ${c.downloaded || 0} 张</div>
    ${c.transfer ? (() => { const pct = Math.round((c.transfer.bytes * 100) / Math.max(1, c.transfer.size)); return `<div class="card-progress"><div class="progress"><i style="width:${pct}%"></i></div><div class="hint">正在接收 ${esc(c.transfer.filename)} · ${pct}%（${fmtBytes(c.transfer.bytes)} / ${fmtBytes(c.transfer.size)}）</div></div>`; })() : ''}
    ${c.lastError ? `<div class="card-err">${esc(c.lastError)}</div>` : ''}
    <div class="card-actions">
      ${needPair ? '<button class="btn primary" data-act="pair">配对</button>' : ''}
      <button class="btn ghost danger" data-act="remove">移除</button>
      ${online ? '' : '<span class="hint">自动重连中…</span>'}
    </div>
  </div>`;
}

function render() {
  const cams = S.cameras || [];
  const recs = S.records || [];
  const online = cams.filter((c) => c.state === 'ONLINE').length;
  $('#summary').textContent = `在线 ${online}/${cams.length} · 已拉取 ${recs.filter((r) => r.status === 'DONE').length}`;

  const list = $('#cameraList');
  list.innerHTML = cams.length
    ? cams.map(cameraCard).join('')
    : '<div class="empty">还没有相机：点「扫描相机」，或「手动添加 IP」，或「仿真相机」在本机模拟多台相机。</div>';
  $$('.card', list).forEach((card) => {
    const id = card.dataset.id;
    card.querySelector('[data-act="pair"]')?.addEventListener('click', () => openPin(id));
    card.querySelector('[data-act="remove"]')?.addEventListener('click', () => {
      const c = (S.cameras || []).find((x) => x.id === id);
      const nm = c ? (c.name || c.id) : id;
      if (window.confirm(`移除设备「${nm}」？\n将断开连接并删除该设备配置（已保存的照片不受影响）。`)) window.nmp.removeCamera(id);
    });
  });

  $('#saveDirText').textContent = S.saveDir || '';
  const sorted = [...recs].sort((a, b) => (b.updatedAt || 0) - (a.updatedAt || 0));
  $('#photoCount').textContent = sorted.length ? `(${sorted.length})` : '';
  $('#recordsBody').innerHTML = sorted.length
    ? sorted.slice(0, 300).map((r) => `<tr title="${esc(r.finalPath || '')}">
        <td>${esc(r.originalFilename || r.filename)}</td>
        <td>${esc(r.cameraName || r.cameraId)}</td>
        <td>${fmtBytes(r.status === 'DONE' ? r.size : (r.bytes || r.size))}</td>
        <td><span class="rec ${esc(r.status)}">${esc(RECORD_LABEL[r.status] || r.status)}</span></td>
        <td>${fmtTime(r.finishedAt || r.updatedAt)}</td>
      </tr>`).join('')
    : '<tr><td colspan="5"><div class="empty">还没有照片：相机连接后，用相机快门拍照（需开启「自动发送」），照片会自动出现在这里。</div></td></tr>';

  const view = $('#logView');
  view.textContent = (S.logs || []).map((l) => `${fmtTime(l.at)} [${l.level}] ${l.msg}${l.extra ? ' ' + (typeof l.extra === 'string' ? l.extra : JSON.stringify(l.extra)) : ''}`).join('\n');
}

/* ---------- 交互 ---------- */
$('#btnScan').addEventListener('click', async () => {
  const btn = $('#btnScan');
  btn.disabled = true; btn.textContent = '扫描中…';
  try {
    const found = await window.nmp.scan();
    const fresh = (found || []).filter((f) => !f.known);
    for (const f of fresh) await window.nmp.addManual(f.host, f.port, f.host);
    toast(found.length ? `发现 ${found.length} 个地址，新增 ${fresh.length} 台相机` : '没有发现相机：确认相机已进入「连接到计算机」界面');
  } catch (e) { toast('扫描失败：' + e.message); }
  finally { btn.disabled = false; btn.textContent = '扫描相机'; }
});

$('#btnAdd').addEventListener('click', () => { $('#addHost').value = ''; $('#addPort').value = 15740; $('#modalAdd').classList.remove('hidden'); $('#addHost').focus(); });
$('#addCancel').addEventListener('click', () => $('#modalAdd').classList.add('hidden'));
$('#addOk').addEventListener('click', async () => {
  const host = $('#addHost').value.trim();
  if (!host) return;
  const port = Number($('#addPort').value) || 15740;
  const r = await window.nmp.addManual(host, port, host);
  $('#modalAdd').classList.add('hidden');
  toast(r.ok ? `已添加 ${host}:${port}（${r.online ? '端口可达' : '端口无响应，稍后自动重连'}）` : (r.error || '添加失败'));
});
$('#addHost').addEventListener('keydown', (e) => { if (e.key === 'Enter') $('#addOk').click(); });

$('#btnSim').addEventListener('click', async () => {
  try { await window.nmp.fakeStart(3, '1234', 1024 * 1024 + 300); toast('已启动 3 台仿真相机：逐台点「配对」'); }
  catch (e) { toast('仿真启动失败：' + e.message); }
});
$('#btnSimStop').addEventListener('click', async () => { await window.nmp.fakeStop(); toast('仿真已停止'); });
$('#btnShoot').addEventListener('click', async () => {
  const r = await window.nmp.fakeShoot(1);
  toast(r.ok ? `已推送 ${r.objects.length} 张仿真相片` : (r.error || '请先启动仿真相机'));
});

function openPin(cameraId) {
  pinTarget = cameraId;
  const c = (S.cameras || []).find((x) => x.id === cameraId);
  $('#pinTitle').textContent = `配对 — ${c ? (c.name || c.id) : cameraId}`;
  $('#pinError').textContent = '';
  $('#pinOk').disabled = false;
  $('#modalPin').classList.remove('hidden');
}
$('#pinCancel').addEventListener('click', () => $('#modalPin').classList.add('hidden'));
$('#pinOk').addEventListener('click', async () => {
  if (!pinTarget) return;
  $('#pinOk').disabled = true;
  $('#pinError').textContent = '正在配对（相机屏幕出现「配对完成」后按相机上的 OK）…';
  try {
    const r = await window.nmp.pair(pinTarget);
    if (r.ok) {
      $('#modalPin').classList.add('hidden');
      toast(`配对成功：${r.name || ''}，正在连接…`);
      window.nmp.notify('NikonMultiPull', `配对成功：${r.name || ''}`);
    } else {
      $('#pinError').textContent = (r.error || '配对失败') + '（请确认相机停在「连接到计算机」配对界面）';
    }
  } finally { $('#pinOk').disabled = false; }
});

$('#btnChooseDir').addEventListener('click', async () => { const r = await window.nmp.chooseDir(); if (r.ok) toast('保存目录已更新'); });
$('#btnOpenDir').addEventListener('click', () => window.nmp.openSaveDir());

/* 实时刷新 */
let raf = null;
function schedule() { if (raf) return; raf = setTimeout(async () => { raf = null; try { S = await window.nmp.getState(); } catch { /* ignore */ } render(); }, 150); }
window.nmp.onState((snap) => { S = snap; schedule(); });
window.nmp.onLog(() => schedule());

(async () => {
  S = await window.nmp.getState();
  render();
  setInterval(schedule, 1000);
})();
