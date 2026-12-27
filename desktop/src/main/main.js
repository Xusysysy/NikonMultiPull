'use strict';
/** Electron 主进程：窗口 + IPC + CameraManager + 局域网扫描（无仿真/无 Fake 相机） */
const { app, BrowserWindow, ipcMain, dialog, shell, Notification } = require('electron');
const path = require('node:path');
const fs = require('node:fs');
const { CameraManager } = require('./manager');
const discovery = require('./discovery');

let win = null;
let manager = null;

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
    width: 1100, height: 760, minWidth: 860, minHeight: 600,
    title: 'NikonMultiPull — 多机尼康相机无线自动回传',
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
  manager = new CameraManager({ saveDir: defaultSaveDir(), stateFile: stateFile() });
  manager.settings.saveDir = manager.settings.saveDir || defaultSaveDir();
  manager.on('state', () => broadcast());
  manager.on('log', (e) => { if (win && !win.isDestroyed()) win.webContents.send('log', e); });
  manager.start();
}

// ---------- IPC ----------
function registerIpc() {
  ipcMain.handle('state:get', () => manager.snapshot());

  // 局域网扫描：本机各网卡所在 /24 的 15740 端口整段并发 TCP 探活（不发 PTP 握手，不干扰相机）
  ipcMain.handle('camera:scan', async () => {
    const subnets = discovery.localSubnets();
    const tests = [];
    for (const s of subnets) {
      const base = s.address.split('.').slice(0, 3).join('.');
      for (let i = 1; i <= 254; i++) tests.push(`${base}.${i}`);
    }
    let probes = await discovery.probeHosts(tests, manager.settings.cameraPort, 1000, 48);
    let online = probes.filter((p) => p.online).map((p) => p.host);
    if (!online.length) {
      // 补扫一轮：更长超时 + 更低并发（Wi-Fi 冷启动/省电时首包 RTT 可能 200ms+）
      probes = await discovery.probeHosts(tests, manager.settings.cameraPort, 1600, 24);
      online = probes.filter((p) => p.online).map((p) => p.host);
    }
    const list = online.map((h) => {
      const existing = [...manager.cameras.values()].find((a) => a.profile.host === h && a.profile.port === manager.settings.cameraPort);
      return { host: h, port: manager.settings.cameraPort, name: h, known: !!existing, paired: existing ? existing.profile.paired : false };
    });
    manager.log('info', `扫描完成：发现 ${list.length} 个开放 ${manager.settings.cameraPort} 端口的地址`);
    return list;
  });

  ipcMain.handle('camera:addManual', async (_e, { host, port, name }) => {
    const h = String(host || '').trim();
    if (!h) return { ok: false, error: 'IP 不能为空' };
    const p = Number(port) || manager.settings.cameraPort;
    const online = await discovery.tcpProbe(h, p, 1200);
    const actor = manager.addCamera({ host: h, port: p, name: name || h });
    return { ok: true, online, cameraId: actor.profile.id };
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

  ipcMain.handle('camera:remove', (_e, { cameraId }) => { manager.removeCamera(cameraId); return true; });

  ipcMain.handle('camera:discardQueue', (_e, { cameraId }) => manager.discardQueue(cameraId));

  ipcMain.handle('settings:update', (_e, patch) => { manager.updateSettings(patch || {}); return manager.settings; });

  ipcMain.handle('settings:chooseDir', async () => {
    const r = await dialog.showOpenDialog(win, { properties: ['openDirectory', 'createDirectory'], defaultPath: manager.saveDir() });
    if (!r.canceled && r.filePaths[0]) { manager.updateSettings({ saveDir: r.filePaths[0] }); return { ok: true, saveDir: r.filePaths[0] }; }
    return { ok: false };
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
