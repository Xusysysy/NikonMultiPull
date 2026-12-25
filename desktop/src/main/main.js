'use strict';
/** Electron 主进程：窗口 + IPC + CameraManager + 发现 + Fake 相机（仿真模式） */
const { app, BrowserWindow, ipcMain, dialog, shell, Notification } = require('electron');
const path = require('node:path');
const fs = require('node:fs');
const os = require('node:os');
const { CameraManager } = require('./manager');
const discovery = require('./discovery');
const { FakeCamera } = require('../server/fake-camera');

let win = null;
let manager = null;
const fakeCameras = [];

function stateFile() {
  const dir = path.join(app.getPath('userData'));
  fs.mkdirSync(dir, { recursive: true });
  return path.join(dir, 'nikonmultipull-state.json');
}

function defaultSaveDir() {
  const p = path.join(app.getPath('pictures'), 'NikonMultiPull');
  fs.mkdirSync(p, { recursive: true });
  return p;
}

function broadcast() {
  if (!win || win.isDestroyed()) return;
  win.webContents.send('state:changed', manager.snapshot());
}

function createWindow() {
  win = new BrowserWindow({
    width: 1280, height: 820, minWidth: 980, minHeight: 640,
    title: 'NikonMultiPull — 多尼康相机无线自动拉取（桌面验证版）',
    backgroundColor: '#0f1115',
    webPreferences: {
      preload: path.join(__dirname, 'preload.js'),
      contextIsolation: true,
      nodeIntegration: false,
      sandbox: false,
    },
  });
  win.loadFile(path.join(__dirname, '..', 'renderer', 'index.html'));
  win.on('closed', () => { win = null; });
}

function initManager() {
  manager = new CameraManager({ saveDir: defaultSaveDir(), stateFile: stateFile(), fakeCameras });
  manager.settings.saveDir = manager.settings.saveDir || defaultSaveDir();
  manager.on('state', () => broadcast());
  manager.on('log', (e) => { if (win && !win.isDestroyed()) win.webContents.send('log', e); });
  manager.on('event', (e) => { if (win && !win.isDestroyed()) win.webContents.send('ptp:event', e); });
  manager.on('progress', (p) => { if (win && !win.isDestroyed()) win.webContents.send('transfer:progress', p); });
  manager.start();
}

// ---------- IPC ----------
function registerIpc() {
  ipcMain.handle('state:get', () => manager.snapshot());

  ipcMain.handle('camera:addManual', async (_e, { host, port, name }) => {
    const h = String(host || '').trim();
    if (!h) return { ok: false, error: 'IP 不能为空' };
    const p = Number(port) || manager.settings.cameraPort;
    const online = await discovery.tcpProbe(h, p, 1200);
    const actor = manager.addCamera({ host: h, port: p, name: name || h });
    return { ok: true, online, cameraId: actor.profile.id };
  });

  ipcMain.handle('camera:scan', async () => {
    const found = [];
    // 1) mDNS
    try { found.push(...(await discovery.mdnsQuery({ timeoutMs: 2500 }))); } catch { /* ignore */ }
    // 2) 本机网段 15740 探活（整段 /24 并发，跳过虚拟网卡；相机可能在任何地址，如 10.234.123.133）
    const subnets = discovery.localSubnets();
    const tests = [];
    for (const s of subnets) {
      const base = s.address.split('.').slice(0, 3).join('.');
      for (let i = 1; i <= 254; i++) tests.push(`${base}.${i}`);
    }
    const probes = await discovery.probeHosts(tests, manager.settings.cameraPort, 250, 96);
    for (const p of probes) if (p.online) found.push({ host: p.host, port: p.port, name: p.host, serial: null, model: null, source: 'tcp-scan' });
    // 去重
    const uniq = new Map();
    for (const f of found) {
      if (!f.host) continue;
      uniq.set(`${f.host}:${f.port}`, { ...f, source: f.source || 'mdns' });
    }
    const list = [...uniq.values()].map((f) => {
      const existing = [...manager.cameras.values()].find((a) => a.profile.host === f.host && a.profile.port === f.port);
      return { ...f, known: !!existing, paired: existing ? existing.profile.paired : false };
    });
    manager.log('info', `扫描完成：${list.length} 个候选${list.length ? '' : '（可切换仿真模式或手动添加 IP）'}`);
    return list;
  });

  ipcMain.handle('camera:pair', async (_e, { cameraId }) => {
    const actor = manager.cameras.get(cameraId);
    if (!actor) return { ok: false, error: '相机不存在' };
    try {
      // 相机需停留在「连接到计算机」配对界面：0x952B → 0x935A(0x2001)，PIN 在相机屏幕显示，不经网络传输
      const r = await actor.pair();
      return { ok: true, guid: r.guidHex, name: r.cameraName };
    } catch (err) {
      return { ok: false, error: err.message, code: err.code };
    }
  });

  ipcMain.handle('camera:setAutoPull', (_e, { cameraId, enabled }) => {
    const actor = manager.cameras.get(cameraId);
    if (!actor) return false;
    actor.profile.autoPull = !!enabled;
    manager.save();
    broadcast();
    return true;
  });

  ipcMain.handle('camera:remove', (_e, { cameraId }) => { manager.removeCamera(cameraId); return true; });

  ipcMain.handle('record:retry', (_e, { dedupeKey }) => manager.retryRecord(dedupeKey));

  ipcMain.handle('settings:update', (_e, patch) => { manager.updateSettings(patch || {}); return manager.settings; });

  ipcMain.handle('settings:chooseDir', async () => {
    const r = await dialog.showOpenDialog(win, { properties: ['openDirectory', 'createDirectory'], defaultPath: manager.saveDir() });
    if (!r.canceled && r.filePaths[0]) { manager.updateSettings({ saveDir: r.filePaths[0] }); return { ok: true, saveDir: r.filePaths[0] }; }
    return { ok: false };
  });

  ipcMain.handle('logs:export', async () => {
    const r = await dialog.showSaveDialog(win, { defaultPath: `nikonmultipull-log-${Date.now()}.json` });
    if (r.canceled || !r.filePath) return { ok: false };
    const data = manager.snapshot();
    fs.writeFileSync(r.filePath, JSON.stringify({ exportedAt: new Date().toISOString(), settings: data.settings, logs: data.logs, cameras: data.cameras, records: data.records }, null, 2), 'utf8');
    return { ok: true, file: r.filePath };
  });

  ipcMain.handle('fake:start', async (_e, { count = 3, pin = '1234', size = 1024 * 1024 } = {}) => {
    for (const fc of fakeCameras) await fc.stop().catch(() => {});
    fakeCameras.length = 0;
    // 清掉上一轮仿真相机（actor 可能还带着旧 GUID/端口在重连），再重建
    for (const id of [...manager.cameras.keys()]) if (id.startsWith('fake-')) manager.removeCamera(id);
    const created = [];
    for (let i = 0; i < count; i++) {
      const fc = new FakeCamera({ name: `Nikon Z6III 仿真#${i + 1}`, serial: `FAKE-000${i + 1}`, pin });
      // 端口冲突自动重试（上一轮仿真可能刚释放端口）
      for (let attempt = 0; ; attempt++) {
        try { await fc.start(0); break; }
        catch (e) { if (attempt >= 4) throw e; await new Promise((r) => setTimeout(r, 150)); }
      }
      fakeCameras.push(fc);
      // 每台相机放一个待拍对象：延迟 800ms 就绪，模拟"拍完立即 ObjectAdded"，并进入自动发送队列
      const h = fc.addObject(`DSC_${String(1000 + i)}.JPG`, size, { readyAfterMs: 800 });
      fc.emitObjectAdded(h, 600 + i * 200);
      const actor = manager.addCamera({ host: '127.0.0.1', port: fc.port, name: fc.name, serial: fc.serial, id: `fake-${i + 1}` });
      actor.profile.paired = false;
      actor.setState('UNPAIRED');
      created.push({ cameraId: actor.profile.id, port: fc.port, name: fc.name, pin });
    }
    manager.save();
    manager.log('info', `仿真模式：已启动 ${count} 台 Fake 相机，请逐台点「配对」（仿真相机默认 PIN=1234，仅界面显示）`);
    return { ok: true, cameras: created, pin };
  });

  ipcMain.handle('fake:stop', async () => {
    for (const fc of fakeCameras) await fc.stop().catch(() => {});
    fakeCameras.length = 0;
    for (const a of manager.cameras.values()) if (a.profile.id.startsWith('fake-')) manager.removeCamera(a.profile.id);
    return true;
  });

  ipcMain.handle('fake:shoot', async (_e, { count = 1 } = {}) => {
    if (!fakeCameras.length) return { ok: false, error: '仿真相机未启动' };
    const out = [];
    for (const fc of fakeCameras) {
      for (let i = 0; i < count; i++) {
        const n = fc.nextHandle;
        const h = fc.addObject(`DSC_${String(2000 + n)}.JPG`, 512 * 1024 + n * 1024, { readyAfterMs: 500 });
        fc.emitObjectAdded(h, 300);
        out.push({ camera: fc.name, handle: h });
      }
    }
    manager.log('info', `仿真拍摄：${out.length} 个新对象已推送`);
    return { ok: true, objects: out };
  });

  ipcMain.handle('app:openSaveDir', () => { shell.openPath(manager.saveDir()); return true; });

  ipcMain.handle('app:notify', (_e, { title, body }) => {
    if (Notification.isSupported()) new Notification({ title, body }).show();
    return true;
  });
}

const gotLock = app.requestSingleInstanceLock();
if (!gotLock) {
  app.quit();
} else {
  app.whenReady().then(() => {
    registerIpc();
    initManager();
    createWindow();
    app.on('activate', () => { if (BrowserWindow.getAllWindows().length === 0) createWindow(); });
  });
  app.on('window-all-closed', () => {
    if (process.platform !== 'darwin') app.quit();
  });
  app.on('before-quit', async () => { try { await manager?.stop(); } catch { /* ignore */ } });
}
