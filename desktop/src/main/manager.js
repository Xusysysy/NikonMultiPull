'use strict';
/**
 * NikonMultiPull 桌面端服务（Electron 主进程与 CLI 共用，不依赖 Electron）。
 *
 * 基于实测的 Z6III PTP/IP 协议（小端）：
 *  - 连接：InitCommandRequest(持久化 GUID) → InitCommandAck → 事件通道 → OpenSession
 *  - 配对：0x952B → 0x935A(0x2001)（PIN 显示在相机屏幕上，不经网络传输）
 *  - 下载："连接到计算机" + 自动发送 模式；ObjectAdded 事件提示 → 0x9010(NEXT_TRANSFER) 取队首 →
 *          0x1008 GetObjectInfo → 0x101B GetPartialObject 按偏移分块 → .part 续传 → 原子重命名
 *  - 去重（cameraId|handle|filename|size）、命名冲突 _1/_2、全局并发 Semaphore、断线退避重连
 */
const EventEmitter = require('node:events');
const fs = require('node:fs');
const fsp = require('node:fs/promises');
const path = require('node:path');
const { PtpIpSession } = require('../ptpip/session');
const F = require('../ptpip/frames');
const N = require('../ptpip/naming');

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const { PTP } = F;

const DEFAULT_SETTINGS = {
  pollIntervalMs: 500,
  reconcileIntervalMs: 30000, // 仅保留配置项（Connect to PC 模式下卡片浏览被相机禁止，不再周期对账）
  downloadConcurrency: 4,
  saveDir: '',
  cameraPort: 15740,
  transferTimeoutMs: 30000,
  chunkBytes: 1024 * 1024,
  objectNotReadyRetries: 8,
  objectNotReadyBackoffMs: 400,
  reconnectBackoffMs: [1000, 2000, 5000, 10000],
};

class Semaphore {
  constructor(max) { this.max = max; this.active = 0; this.queue = []; }
  setMax(n) { this.max = Math.max(1, n | 0); this._next(); }
  acquire() {
    return new Promise((resolve) => {
      const tryRun = () => { if (this.active < this.max) { this.active++; resolve(() => { this.active--; this._next(); }); } };
      this.queue.push(tryRun); this._next();
    });
  }
  _next() { while (this.active < this.max && this.queue.length) this.queue.shift()(); }
}

class CameraActor {
  constructor(manager, profile) {
    this.manager = manager;
    this.profile = profile; // {id, name, serial, model, host, port, guidHex, paired, autoPull, lastOnlineAt, lastError}
    this.state = profile.paired ? 'OFFLINE' : 'UNPAIRED';
    this.session = null;
    this.seenHandles = new Set();
    this.pendingHints = 0;      // ObjectAdded 提示计数（尚未取走的自动发送队列项）
    this.retryHandles = [];     // 手动重试的 handle
    this.pollTimer = null;
    this.connectTimer = null;
    this.workerRunning = false;
    this.stats = { downloaded: 0, failed: 0, retries: 0, lastPhoto: null };
    this.lastError = null;
    this.stopped = true;
    this.backoffIdx = 0;
  }

  log(level, msg, extra) { this.manager.log(level, `[cam ${this.profile.name || this.profile.id}] ${msg}`, extra); }

  emitState() { this.manager.emit('state'); }

  setState(s, error) {
    if (this.state !== s) this.state = s;
    if (error !== undefined) { this.lastError = error; this.profile.lastError = error; }
    this.emitState();
  }

  /** 启动 Actor：有 GUID 自动连接；首次需在相机配对界面点"配对" */
  start() {
    this.stopped = false;
    if (this.profile.paired && this.profile.guidHex) this._scheduleConnect(0);
    else this.setState('UNPAIRED');
  }

  stop() {
    this.stopped = true;
    clearTimeout(this.connectTimer); clearTimeout(this.pollTimer);
    this.connectTimer = this.pollTimer = null;
    const s = this.session;
    this.session = null;
    if (s) { s.onDisconnect = null; s.onEvent = null; try { s.close(); } catch { /* ignore */ } }
    this.setState('OFFLINE');
  }

  _scheduleConnect(delay) {
    if (this.stopped) return;
    clearTimeout(this.connectTimer);
    this.connectTimer = setTimeout(() => { this.connectTimer = null; this._connectSaved().catch(() => {}); }, delay);
  }

  async connectSaved() {
    if (this.stopped) return;
    const s = this.manager.settings;
    const port = this.profile.port || s.cameraPort;
    this.setState('CONNECTING');
    const session = new PtpIpSession({ host: this.profile.host, port, log: (m) => this.log('debug', m) });
    session.onEvent = (ev) => this._onEvent(ev);
    session.onDisconnect = (err) => {
      if (this.session !== session) return;
      this.session = null;
      clearTimeout(this.pollTimer);
      this.log('warn', `会话断开: ${err.message}`);
      this.setState('OFFLINE', err.message);
      const delays = this.manager.settings.reconnectBackoffMs;
      const d = delays[Math.min(this.backoffIdx, delays.length - 1)];
      this.backoffIdx++;
      this._scheduleConnect(d);
    };
    try {
      const r = await session.connect(this.profile.guidHex);
      if (this.stopped) { await session.close(); return; }
      this.session = session;
      this.profile.cameraName = r.cameraName || this.profile.name;
      this.profile.lastOnlineAt = Date.now();
      this.profile.lastError = null;
      this.backoffIdx = 0;
      this.setState('ONLINE');
      this.log('info', `已连接 ${r.cameraName}（GUID ${this.profile.guidHex.slice(0, 8)}…）`);
      this._startPolling(session);
      // 断线恢复补拉：若有未完成（PAUSED/DOWNLOADING）记录，重连后主动取一次自动发送队列
      // （相机重连后不一定重发 ObjectAdded；队列里若仍有未完成项，0x9010 会直接返回）
      const hasPending = [...this.manager.records.values()].some(
        (rec) => rec.cameraId === this.profile.id && (rec.status === 'PAUSED' || rec.status === 'DOWNLOADING'),
      );
      if (hasPending) {
        this.log('info', `检测到未完成下载记录，重连后主动查询相机自动发送队列`);
        this.pendingHints++;
        this.emitState();
      }
      this._kickWorker();
    } catch (e) {
      try { await session.close(); } catch { /* ignore */ }
      this.session = null;
      this.profile.lastError = e.message;
      this.setState('OFFLINE', e.message);
      const delays = this.manager.settings.reconnectBackoffMs;
      const d = delays[Math.min(this.backoffIdx, delays.length - 1)];
      this.backoffIdx++;
      this.log('info', `连接失败(${e.code || ''})，${d}ms 后重试`);
      this._scheduleConnect(d);
    }
  }

  _connectSaved() { return this.connectSaved(); }

  /**
   * 首次配对（相机需停留在「连接到计算机」的配对界面，屏幕会显示 PIN）：
   * 用新 GUID 走 InitCommand → GetDeviceInfo → OpenSession → 0x952B → 0x935A(0x2001) → CloseSession，
   * 成功后持久化 GUID 并立即连接。
   */
  async pair() {
    const s = this.manager.settings;
    const port = this.profile.port || s.cameraPort;
    this.setState('PAIRING');
    const guidHex = F.randomGuid().toString('hex');
    const session = new PtpIpSession({ host: this.profile.host, port, log: (m) => this.log('debug', m) });
    try {
      const r = await session.pair(guidHex);
      this.profile.guidHex = guidHex;
      this.profile.paired = true;
      if (r.cameraName) this.profile.cameraName = r.cameraName;
      this.profile.lastOnlineAt = Date.now();
      this.profile.lastError = null;
      this.profile.autoPull = this.profile.autoPull !== false;
      this.manager.save();
      this.log('info', `配对成功，GUID=${guidHex.slice(0, 8)}…（相机已记住本机）`);
      // 配对完成后相机可能会短暂拒绝连接，稍等后连接
      await sleep(500);
      this.stopped = false;
      await this.connectSaved();
      return { guidHex, cameraName: this.profile.cameraName };
    } catch (e) {
      try { await session.close(); } catch { /* ignore */ }
      this.setState('UNPAIRED', e.message);
      throw e;
    }
  }

  _onEvent(ev) {
    this.manager.emit('event', { cameraId: this.profile.id, ...ev });
    if (ev.eventCode === PTP.ObjectAdded) {
      const handle = ev.params[0];
      if (handle == null) return;
      if (!this.seenHandles.has(handle)) {
        this.seenHandles.add(handle);
        this.pendingHints++;
        this.log('debug', `ObjectAdded handle=0x${Number(handle).toString(16)}（待取队列 ${this.pendingHints}）`);
        this.emitState();
        this._kickWorker();
      }
    } else {
      this.log('debug', `事件 0x${Number(ev.eventCode).toString(16)} params=${JSON.stringify(ev.params)}`);
    }
  }

  _startPolling(session) {
    clearTimeout(this.pollTimer);
    const tick = async () => {
      if (this.stopped || this.session !== session) return;
      try {
        const events = await session.pollEvents();
        for (const ev of events) this._onEvent(ev);
      } catch { /* 断线由 onDisconnect 处理 */ }
      if (this.stopped || this.session !== session) return;
      this.pollTimer = setTimeout(tick, this.manager.settings.pollIntervalMs);
    };
    tick();
  }

  _kickWorker() {
    if (this.workerRunning || this.stopped) return;
    this.workerRunning = true;
    this._workerLoop()
      .catch((e) => this.log('error', `worker 异常: ${e.stack || e}`))
      .finally(() => {
        this.workerRunning = false;
        // 防止丢失唤醒：worker 退出瞬间若又有新提示/重试，立即重新拉起
        if (!this.stopped && this.session && (this.pendingHints > 0 || this.retryHandles.length > 0)) {
          this._kickWorker();
        }
      });
  }

  /** 传输 worker：处理手动重试队列；或按 ObjectAdded 提示调用 0x9010 取自动发送队列 */
  async _workerLoop() {
    while (!this.stopped && this.session) {
      const session = this.session;
      if (!session) break;
      if (this.retryHandles.length) {
        const handle = this.retryHandles.shift();
        await this._downloadByHandle(session, handle, null).catch((e) => this.log('warn', `重试 handle 0x${handle.toString(16)} 失败: ${e.message}`));
        continue;
      }
      if (this.pendingHints <= 0) break;
      this.pendingHints--;
      this.emitState();
      let rec = null;
      try {
        rec = await session.nextTransfer({ timeoutMs: Math.max(20000, this.manager.settings.transferTimeoutMs * 2) });
      } catch (e) {
        if (e.code === 'SESSION_DISCONNECTED') break;
        this.log('warn', `0x9010 失败: ${e.message}`);
        if (e.code === 'OPERATION_TIMEOUT') break; // 命令通道可能已失步，等待重连
        continue;
      }
      if (!rec) { this.log('debug', '0x9010 未取到队列项（相机忙/空）'); continue; }
      this.log('info', `自动发送队列：${rec.path}（handle=0x${Number(rec.handle).toString(16)}，${rec.size} 字节）`);
      try {
        await this._downloadByHandle(session, rec.handle, rec);
      } catch (e) {
        this.log('warn', `下载 ${rec.path} 失败: ${e.code || ''} ${e.message}`);
        if (this.session !== session) break;
      }
    }
    if (this.session && !this.stopped) this.emitState();
  }

  /** 按 handle 下载（先 GetObjectInfo；未就绪退避重试；0x101B 分块 + .part 续传） */
  async _downloadByHandle(session, handle, queueRecord) {
    const s = this.manager.settings;
    // 1) GetObjectInfo（未就绪时退避重试）
    let info = null;
    const maxRetry = s.objectNotReadyRetries;
    for (let i = 0; i <= maxRetry; i++) {
      if (this.stopped || this.session !== session) throw Object.assign(new Error('会话已断开'), { code: 'SESSION_DISCONNECTED' });
      info = await session.getObjectInfo(handle);
      if (info) break;
      if (i < maxRetry) await sleep(Math.min(8000, s.objectNotReadyBackoffMs * Math.pow(2, Math.min(i, 5))));
    }
    if (!info) {
      const filename = queueRecord?.filename || `handle-${handle}`;
      const key = N.dedupeKey({ cameraId: this.profile.id, handle, filename, size: queueRecord?.size || 0 });
      if (!this.manager.records.has(key)) {
        const rec = this.manager.newRecord(this, handle, filename, queueRecord?.size || 0);
        rec.status = 'FAILED'; rec.error = 'OBJECT_NOT_READY';
        this.manager.records.set(key, rec);
        this.manager.save(); this.emitState();
      }
      this.stats.failed++;
      this.setState(this.session ? 'ONLINE' : 'OFFLINE', '对象长时间未就绪');
      return null;
    }
    const filename = info.filename || queueRecord?.filename || `handle-${handle}`;
    const size = info.size || queueRecord?.size || 0;
    const cameraId = this.profile.id;
    const key = N.dedupeKey({ cameraId, handle, filename, size });
    const existing = this.manager.records.get(key);
    if (existing && existing.status === 'DONE' && existing.finalPath && fs.existsSync(path.join(this.manager.saveDir(), existing.finalPath))) {
      this.log('debug', `去重：已下载 ${filename}`);
      return existing;
    }
    const cameraName = session.cameraName || this.profile.cameraName || this.profile.name;
    let rec = existing || this.manager.newRecord(this, handle, filename, size);
    rec.dedupeKey = key;
    rec.status = 'DOWNLOADING';
    rec.error = null;
    rec.updatedAt = Date.now();
    if (!rec.finalPath) {
      const target = N.targetRelPath(
        { id: this.profile.id, name: cameraName, serial: this.profile.serial || this.profile.id },
        { filename, size }, Date.now(),
        (rel) => this.manager.existsFileOrRecord(rel, key),
      );
      rec.finalPath = target.relPath;
    }
    this.manager.records.set(key, rec);
    this.manager.save();
    this.emitState();
    this.setState('DOWNLOADING');

    const destAbs = path.join(this.manager.saveDir(), rec.finalPath);
    const partAbs = `${destAbs}.part`;
    rec.tempPath = path.basename(partAbs);
    await fsp.mkdir(path.dirname(destAbs), { recursive: true });

    let offset = 0;
    try { const st = await fsp.stat(partAbs); if (st.isFile() && st.size <= size) offset = st.size; else if (st.size > size) { await fsp.rm(partAbs, { force: true }); offset = 0; } } catch { /* 无 .part */ }
    const fd = await fsp.open(partAbs, offset > 0 ? 'r+' : 'w+');
    try {
      await fd.truncate(offset);
      while (offset < size) {
        if (this.stopped || this.session !== session) throw Object.assign(new Error('会话已断开'), { code: 'SESSION_DISCONNECTED' });
        const want = Math.min(s.chunkBytes, size - offset);
        const chunk = await session.getPartialObject(handle, offset, want, { timeoutMs: s.transferTimeoutMs });
        if (!chunk || chunk.length === 0) throw Object.assign(new Error('GetPartialObject 返回空数据'), { code: 'DOWNLOAD_INTERRUPTED' });
        await fd.write(chunk, 0, chunk.length, offset);
        offset += chunk.length;
        rec.bytes = offset;
        this.manager.emit('progress', { dedupeKey: key, written: offset, total: size });
      }
    } finally {
      await fd.close();
    }
    if (offset !== size) throw Object.assign(new Error(`数据长度不符：期望 ${size}，实得 ${offset}`), { code: 'DOWNLOAD_INTERRUPTED' });
    // 原子重命名（同目录 rename）
    try {
      await fsp.rename(partAbs, destAbs);
    } catch (e) {
      throw Object.assign(new Error(`重命名失败: ${e.message}`), { code: 'STORAGE_FAILED' });
    }
    rec.status = 'DONE';
    rec.bytes = size;
    rec.size = size;
    rec.error = null;
    rec.finishedAt = Date.now();
    rec.updatedAt = Date.now();
    this.manager.records.set(key, rec);
    this.manager.save();
    this.stats.downloaded++;
    this.stats.lastPhoto = { dedupeKey: key, finalPath: rec.finalPath, filename, at: Date.now(), size };
    this.lastError = null;
    this.setState('ONLINE');
    this.log('info', `下载完成 ${cameraName}/${filename} → ${rec.finalPath}`);
    return rec;
  }

  /** 手动重试：仅在当前会话仍可读该 handle 时有效（相机未断线） */
  retryRecord(dedupeKey) {
    const rec = this.manager.records.get(dedupeKey);
    if (!rec) return false;
    rec.status = 'QUEUED'; rec.error = null; rec.updatedAt = Date.now();
    this.manager.save();
    if (!this.session) { this.emitState(); return false; }
    if (!this.retryHandles.includes(rec.handle)) this.retryHandles.push(rec.handle);
    this.emitState();
    this._kickWorker();
    return true;
  }
}

class CameraManager extends EventEmitter {
  constructor({ saveDir, stateFile, fakeCameras = [] } = {}) {
    super();
    this.stateFile = stateFile || path.join(saveDir || process.cwd(), 'desktop-state.json');
    this.defaultSaveDir = saveDir || path.join(require('node:os').homedir(), 'Pictures', 'NikonMultiPull');
    this.settings = { ...DEFAULT_SETTINGS, saveDir: this.defaultSaveDir };
    this.cameras = new Map();
    this.records = new Map();
    this.semaphore = new Semaphore(this.settings.downloadConcurrency);
    this.fakeCameras = fakeCameras;
    this.started = false;
    this.logs = [];
    this.load();
  }

  log(level, msg, extra) {
    const entry = { at: Date.now(), level, msg, extra };
    this.logs.push(entry);
    if (this.logs.length > 2000) this.logs.shift();
    this.emit('log', entry);
  }

  saveDir() { return this.settings.saveDir || this.defaultSaveDir; }

  load() {
    try {
      const raw = JSON.parse(fs.readFileSync(this.stateFile, 'utf8'));
      if (raw.settings) Object.assign(this.settings, raw.settings);
      // 仿真相机（fake-*）是临时模拟，不跨进程持久化；否则重启后会带着旧 GUID/端口去重连新仿真相机
      for (const p of raw.profiles || []) {
        if (String(p.id).startsWith('fake-')) continue;
        this.cameras.set(p.id, new CameraActor(this, p));
      }
      for (const r of raw.records || []) {
        if (String(r.cameraId).startsWith('fake-')) continue;
        this.records.set(r.dedupeKey, r);
      }
      this.log('info', `已加载状态：${this.cameras.size} 台相机，${this.records.size} 条记录`);
    } catch { /* 首次运行 */ }
  }

  save() {
    const data = {
      settings: this.settings,
      profiles: [...this.cameras.values()].map((a) => a.profile),
      records: [...this.records.values()].filter((r) => r.status !== 'DOWNLOADING'),
    };
    try {
      fs.mkdirSync(path.dirname(this.stateFile), { recursive: true });
      const tmp = `${this.stateFile}.tmp`;
      fs.writeFileSync(tmp, JSON.stringify(data, null, 2), 'utf8');
      fs.renameSync(tmp, this.stateFile);
    } catch (e) { this.log('error', `保存状态失败: ${e.message}`); }
  }

  newRecord(actor, handle, filename, size) {
    return {
      dedupeKey: N.dedupeKey({ cameraId: actor.profile.id, handle, filename, size }),
      cameraId: actor.profile.id, cameraName: actor.profile.name, handle, originalFilename: filename,
      filename, size, bytes: 0, status: 'QUEUED', attempts: 0, error: null, tempPath: null, finalPath: null,
      sha256: null, suffix: 0, createdAt: Date.now(), updatedAt: Date.now(), finishedAt: null,
    };
  }

  existsFileOrRecord(relPath, dedupeKey) {
    if (fs.existsSync(path.join(this.saveDir(), relPath))) return true;
    for (const r of this.records.values()) {
      if (r.finalPath === relPath && r.dedupeKey !== dedupeKey && r.status !== 'FAILED') return true;
    }
    return false;
  }

  addCamera({ host, port, name, serial, model, guidHex, paired, autoPull = true, id }) {
    const cid = id || `${host}:${port || this.settings.cameraPort}`;
    if (this.cameras.has(cid)) {
      const a = this.cameras.get(cid);
      if (host) a.profile.host = host;
      if (port) a.profile.port = port;
      if (name) a.profile.name = name;
      this.save();
      return a;
    }
    const profile = {
      id: cid, name: name || serial || host, serial: serial || cid, model: model || null,
      host, port: port || this.settings.cameraPort, guidHex: guidHex || null, paired: !!paired,
      autoPull, lastOnlineAt: null, lastError: null,
    };
    const actor = new CameraActor(this, profile);
    this.cameras.set(cid, actor);
    this.save();
    this.emit('state');
    if (this.started) actor.start();
    return actor;
  }

  removeCamera(id) { const a = this.cameras.get(id); if (a) a.stop(); this.cameras.delete(id); this.save(); this.emit('state'); }

  async start() {
    this.started = true;
    for (const a of this.cameras.values()) a.start();
  }

  async stop() {
    this.started = false;
    for (const a of this.cameras.values()) a.stop();
    for (const fc of this.fakeCameras) await fc.stop().catch(() => {});
    this.save();
  }

  /** 手动重试一条失败/暂停记录 */
  retryRecord(dedupeKey) {
    const rec = this.records.get(dedupeKey);
    if (!rec) return false;
    const actor = this.cameras.get(rec.cameraId);
    if (!actor) return false;
    return actor.retryRecord(dedupeKey);
  }

  updateSettings(patch) {
    Object.assign(this.settings, patch);
    this.semaphore.setMax(this.settings.downloadConcurrency);
    this.save();
    this.emit('state');
  }

  snapshot() {
    const cams = [...this.cameras.values()].map((a) => ({
      id: a.profile.id, name: a.profile.cameraName || a.profile.name, serial: a.profile.serial, host: a.profile.host, port: a.profile.port,
      paired: a.profile.paired, autoPull: a.profile.autoPull, state: a.state, lastOnlineAt: a.profile.lastOnlineAt,
      lastError: a.profile.lastError, queue: a.pendingHints + a.retryHandles.length, downloaded: a.stats.downloaded, lastPhoto: a.stats.lastPhoto,
    }));
    return {
      cameras: cams,
      records: [...this.records.values()].map((r) => ({ ...r, tempPath: r.tempPath ? path.basename(r.tempPath) : null })),
      settings: this.settings,
      logs: this.logs.slice(-400),
      saveDir: this.saveDir(),
    };
  }
}

module.exports = { CameraManager, CameraActor, Semaphore, DEFAULT_SETTINGS };
