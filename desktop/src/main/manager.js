'use strict';
/**
 * NikonMultiPull 桌面端服务（Electron 主进程与 CLI 共用，不依赖 Electron）。
 *
 * 职责：
 *  - 管理多台相机（每台一个 Actor：连接/配对/事件轮询/对账/下载队列）
 *  - 全局 Semaphore 限制并发下载（默认 4）
 *  - 去重（cameraId|handle|filename|size）、命名（不可覆盖）、.part 续传
 *  - 持久化：state.json（相机 profile + 传输记录）
 */
const EventEmitter = require('node:events');
const fs = require('node:fs');
const fsp = require('node:fs/promises');
const path = require('node:path');
const crypto = require('node:crypto');
const { PtpIpSession } = require('../ptpip/session');
const F = require('../ptpip/frames');
const N = require('../ptpip/naming');
const D = require('../ptpip/downloader');

const DEFAULT_SETTINGS = {
  pollIntervalMs: 500,
  reconcileIntervalMs: 30000,
  downloadConcurrency: 4,
  saveDir: '',
  cameraPort: 15740,
  transferTimeoutMs: 120000,
  objectNotReadyRetries: 6,
  objectNotReadyBackoffMs: 400,
  reconnectBackoffMs: [1000, 2000, 5000, 10000],
};

class Semaphore {
  constructor(max) { this.max = max; this.active = 0; this.queue = []; }
  setMax(n) { this.max = Math.max(1, n | 0); this._next(); }
  acquire() {
    return new Promise((resolve) => {
      const tryRun = () => { if (this.active < this.max) { this.active++; resolve(() => { this.active--; this._next(); }); } else this.queue.push(tryRun); };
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
    this.events = [];       // 最近事件缓存
    this.pending = new Map(); // handle -> {filename, size, fails} 待下载对象
    this.seenHandles = new Set();
    this.pollTimer = null;
    this.reconcileTimer = null;
    this.connectTimer = null;
    this.downloading = false;
    this.stats = { downloaded: 0, failed: 0, retries: 0, lastPhoto: null };
    this.lastError = null;
    this.stopped = true;
    this.backoffIdx = 0;
    this.pairing = null; // {pin, resolve, reject}
  }

  log(level, msg, extra) { this.manager.log(level, `[cam ${this.profile.name || this.profile.id}] ${msg}`, extra); }
  emitState() {
    this.manager.emit('state');
    this.manager.broadcast?.();
  }

  setState(s, error) {
    if (this.state !== s) { this.state = s; }
    if (error !== undefined) { this.lastError = error; this.profile.lastError = error; }
    this.emitState();
  }

  /** 启动 Actor：有 GUID 自动连接；首次需 PIN */
  start() {
    this.stopped = false;
    if (this.profile.paired && this.profile.guidHex) this._scheduleConnect(0);
    else this.setState('UNPAIRED');
  }

  stop() {
    this.stopped = true;
    clearTimeout(this.connectTimer); clearTimeout(this.pollTimer); clearInterval(this.reconcileTimer);
    this.connectTimer = this.pollTimer = this.reconcileTimer = null;
    if (this.session) { const s = this.session; this.session = null; try { s.shutdown(); } catch {} }
    this.setState('OFFLINE');
  }

  _scheduleConnect(delay) {
    if (this.stopped) return;
    clearTimeout(this.connectTimer);
    this.connectTimer = setTimeout(() => { this.connectTimer = null; this._connectNow().catch(() => {}); }, delay);
  }

  async _connectNow() {
    if (this.stopped || this.state === 'READY' || this.state === 'CONNECTING') return;
    this.setState('CONNECTING');
    const session = new PtpIpSession({ host: this.profile.host, port: this.profile.port || this.manager.settings.cameraPort, log: (...a) => this.log('debug', a.join(' ')) });
    session.onEvent = (ev) => this._onEvent(ev);
    session.onDisconnect = (err) => this._onDisconnect(err);
    try {
      const r = await session.connect({ guidHex: this.profile.guidHex });
      if (this.stopped) { await session.shutdown(); return; }
      this.session = session;
      this.profile.cameraName = r.friendlyName || this.profile.name;
      this.profile.lastOnlineAt = Date.now();
      this.profile.lastError = null;
      this.backoffIdx = 0;
      this.setState('ONLINE');
      this._startLoops();
      // 上线后对账一次，补拉离线期间的新对象
      this.reconcile().catch((e) => this.log('warn', `首次对账失败: ${e.message}`));
    } catch (e) {
      try { await session.shutdown(); } catch {}
      this.session = null;
      this.profile.lastError = e.message;
      this.setState('OFFLINE', e.message);
      const delays = this.manager.settings.reconnectBackoffMs;
      const d = delays[Math.min(this.backoffIdx, delays.length - 1)];
      this.backoffIdx++;
      this.log('info', `连接失败(${e.code})，${d}ms 后重试`);
      this._scheduleConnect(d);
    }
  }

  /** 手动配对：用 PIN 走配对流程，成功后持久化 GUID */
  async pair(pin) {
    this.setState('PAIRING');
    const session = new PtpIpSession({ host: this.profile.host, port: this.profile.port || this.manager.settings.cameraPort, log: (...a) => this.log('debug', a.join(' ')) });
    session.onEvent = (ev) => this._onEvent(ev);
    session.onDisconnect = (err) => this._onDisconnect(err);
    try {
      const r = await session.connect({ pin: String(pin), friendlyName: 'NikonMultiPull' });
      this.session = session;
      this.profile.guidHex = r.guidHex;
      this.profile.paired = true;
      this.profile.cameraName = r.friendlyName || this.profile.name;
      this.profile.lastOnlineAt = Date.now();
      this.profile.lastError = null;
      this.profile.autoPull = this.profile.autoPull !== false;
      this.backoffIdx = 0;
      this.manager.save();
      this.setState('ONLINE');
      this._startLoops();
      this.reconcile().catch((e) => this.log('warn', `首次对账失败: ${e.message}`));
      return r;
    } catch (e) {
      try { await session.shutdown(); } catch {}
      this.session = null;
      this.setState('UNPAIRED', e.message);
      throw e;
    }
  }

  _onDisconnect(err) {
    this.session = null;
    clearTimeout(this.pollTimer); clearInterval(this.reconcileTimer);
    this.pollTimer = this.reconcileTimer = null;
    if (this.stopped) return;
    this.log('warn', `会话断开: ${err.message}`);
    this.setState('OFFLINE', err.message);
    const delays = this.manager.settings.reconnectBackoffMs;
    const d = delays[Math.min(this.backoffIdx, delays.length - 1)];
    this.backoffIdx++;
    this._scheduleConnect(d);
  }

  _startLoops() {
    clearTimeout(this.pollTimer); clearInterval(this.reconcileTimer);
    // 事件轮询：默认 500ms；单次调用超时 2s（相机无事件时 GetEvent 可阻塞至超时）
    const poll = async () => {
      if (this.stopped || !this.session) return;
      try {
        await this.session.pollEvents(Math.max(1500, this.manager.settings.pollIntervalMs * 3));
      } catch (e) {
        this.log('warn', `GetEvent 失败: ${e.code || ''} ${e.message}`);
      }
      if (this.stopped || !this.session) return;
      this.pollTimer = setTimeout(poll, this.manager.settings.pollIntervalMs);
    };
    poll();
    this.reconcileTimer = setInterval(() => { this.reconcile().catch((e) => this.log('warn', `对账失败: ${e.message}`)); }, this.manager.settings.reconcileIntervalMs);
  }

  async _onEvent(ev) {
    this.events.push({ at: Date.now(), eventCode: ev.eventCode, params: ev.params });
    if (this.events.length > 200) this.events.shift();
    this.manager.emit('event', { cameraId: this.profile.id, ...ev });
    if (ev.eventCode === F.PTP.ObjectAdded) {
      const handle = ev.params[0];
      if (handle == null) return;
      this._queueHandle(handle);
    } else if (ev.eventCode !== F.PTP.ObjectAdded) {
      // 未知/非 ObjectAdded 事件：仅记录，不猜测字段
      this.log('info', `事件 0x${ev.eventCode.toString(16)} params=${JSON.stringify(ev.params)}`);
    }
  }

  _queueHandle(handle, knownInfo) {
    if (this.seenHandles.has(handle)) {
      // 重复事件：只有之前未成功且已从 pending 移除的才会重新入队
      if (!this.pending.has(handle)) this.log('debug', `忽略重复 ObjectAdded handle=${handle}`);
      return;
    }
    this.seenHandles.add(handle);
    this.pending.set(handle, { filename: knownInfo?.filename, size: knownInfo?.size, fails: 0 });
    this.manager.emit('state');
    this.manager.scheduleDownload(this);
  }

  /** 对账：枚举句柄，补漏 ObjectAdded 丢失的对象 */
  async reconcile() {
    if (!this.session || this.stopped) return;
    const handles = await this.session.getObjectHandles();
    for (const h of handles) {
      if (!this.seenHandles.has(h)) this._queueHandle(h);
    }
    // 清理已移动的对象
    for (const h of [...this.seenHandles]) {
      if (!handles.includes(h) && !this.pending.has(h)) this.seenHandles.delete(h);
    }
    this.manager.emit('state');
  }

  /** 处理 pending 队列中的一个对象（带对象未就绪退避重试） */
  async processOne() {
    if (this.stopped || this.downloading || !this.session || !this.manager.settings) return null;
    const it = this.pending.entries().next();
    if (it.done) return null;
    const [handle, meta] = it.value;
    this.downloading = true;
    try {
      const ready = await this._waitObjectReady(handle, meta);
      if (!ready) {
        // 达到重试上限
        this.pending.delete(handle);
        this.stats.failed++;
        const rec = this.manager.newRecord(this, handle, meta.filename || `handle-${handle}`, 0);
        rec.status = 'FAILED';
        rec.error = 'OBJECT_NOT_READY';
        this.manager.records.set(rec.dedupeKey, rec);
        this.manager.save();
        this.setState(this.state, '对象长时间未就绪');
        return null;
      }
      const { info } = ready;
      const dedupeKey = N.dedupeKey({ cameraId: this.profile.id, handle, filename: info.filename, size: info.size });
      const existing = [...this.manager.records.values()].find((r) => r.dedupeKey === dedupeKey);
      if (existing && existing.status === 'DONE' && fs.existsSync(existing.finalPath)) {
        this.pending.delete(handle);
        return null; // 去重：已下载
      }
      const rec = existing || this.manager.newRecord(this, handle, info.filename, info.size);
      rec.dedupeKey = dedupeKey;
      rec.status = 'DOWNLOADING';
      rec.error = null;
      rec.updatedAt = Date.now();
      if (!(existing && existing.finalPath)) {
        const target = N.targetRelPath({ id: this.profile.id, name: this.profile.cameraName || this.profile.name, serial: this.profile.serial || this.profile.id }, { filename: info.filename, size: info.size }, Date.now(), (rel) => this.manager.existsFileOrRecord(rel, dedupeKey));
        rec.finalPath = target.relPath;
        rec.suffix = target.suffix;
      }
      this.manager.records.set(dedupeKey, rec);
      this.manager.save();
      this.manager.emit('state');
      this.setState('DOWNLOADING');

      const destAbs = path.join(this.manager.saveDir(), rec.finalPath);
      const partAbs = `${destAbs}.part`;
      rec.tempPath = partAbs;
      this.manager.emit('state');

      let bytes = 0;
      const res = await D.downloadToFile({
        destAbs, size: info.size,
        fetch: async (onChunk) => this.session.getObject(handle, { onChunk, timeoutMs: this.manager.settings.transferTimeoutMs }),
        onProgress: (written, total) => {
          bytes = written;
          rec.bytes = written; rec.size = total;
          this.manager.emit('progress', { dedupeKey, written, total });
        },
      });
      rec.status = 'DONE';
      rec.size = res.size;
      rec.sha256 = res.sha256;
      rec.bytes = res.size;
      rec.error = null;
      rec.updatedAt = Date.now();
      rec.finishedAt = Date.now();
      this.pending.delete(handle);
      this.stats.downloaded++;
      this.stats.lastPhoto = { dedupeKey, finalPath: rec.finalPath, filename: info.filename, at: Date.now(), size: res.size };
      this.manager.save();
      this.manager.emit('state');
      this.setState('ONLINE');
      return rec;
    } catch (e) {
      // 下载失败：保留记录与 .part，用于续传/重试
      const key = [...this.manager.records.entries()].find(([, r]) => r.handle === handle && r.cameraId === this.profile.id)?.[0];
      if (key) {
        const rec = this.manager.records.get(key);
        rec.attempts = (rec.attempts || 0) + 1;
        rec.error = `${e.code || 'ERROR'}: ${e.message}`;
        rec.status = e.code === 'DOWNLOAD_INTERRUPTED' || e.code === 'SESSION_DISCONNECTED' ? 'PAUSED' : 'FAILED';
        rec.updatedAt = Date.now();
        if (rec.attempts >= 6) { rec.status = 'FAILED'; this.pending.delete(handle); }
      }
      this.stats.retries++;
      this.manager.save();
      this.manager.emit('state');
      this.setState(this.session ? 'ONLINE' : 'OFFLINE', `${e.code || 'ERROR'}: ${e.message}`);
      return null;
    } finally {
      this.downloading = false;
    }
  }

  async _waitObjectReady(handle, meta) {
    const maxRetries = this.manager.settings.objectNotReadyRetries;
    for (let i = 0; i <= maxRetries; i++) {
      if (!this.session) throw Object.assign(new Error('会话已断开'), { code: 'SESSION_DISCONNECTED' });
      try {
        const r = await this.session.getObjectInfo(handle);
        if (r.ready) return r;
      } catch (e) {
        if (e.code === 'TIMEOUT') { /* 相机忙，重试 */ } else throw e;
      }
      meta.fails = i + 1;
      if (i < maxRetries) {
        const backoff = this.manager.settings.objectNotReadyBackoffMs * Math.pow(2, Math.min(i, 5));
        await new Promise((res) => setTimeout(res, backoff));
      }
    }
    return null;
  }
}

class CameraManager extends EventEmitter {
  constructor({ saveDir, stateFile, fakeCameras = [] } = {}) {
    super();
    this.stateFile = stateFile || path.join(saveDir || process.cwd(), 'desktop-state.json');
    this.defaultSaveDir = saveDir || path.join(require('node:os').homedir(), 'Pictures', 'NikonMultiPull');
    this.settings = { ...DEFAULT_SETTINGS, saveDir: this.defaultSaveDir };
    this.cameras = new Map(); // id -> CameraActor
    this.records = new Map(); // dedupeKey -> record
    this.semaphore = new Semaphore(this.settings.downloadConcurrency);
    this.pendingSchedules = new Set();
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
      for (const p of raw.profiles || []) this.cameras.set(p.id, new CameraActor(this, p));
      for (const r of raw.records || []) this.records.set(r.dedupeKey, r);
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

  /** 添加相机（发现或手动 IP） */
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

  scheduleDownload(actor) {
    if (this.pendingSchedules.has(actor.profile.id)) return;
    this.pendingSchedules.add(actor.profile.id);
    const run = async () => {
      this.pendingSchedules.delete(actor.profile.id);
      const release = await this.semaphore.acquire();
      try {
        if (actor.stopped || !actor.profile.autoPull) return;
        while (!actor.stopped && actor.pending.size > 0 && actor.session) {
          const rec = await actor.processOne();
          if (rec === null && actor.pending.size > 0 && !actor.session) break;
          if (rec === null) { // 可能等待退避后失败，检查 pending 是否变化
            if (actor.pending.size > 0 && actor.downloading === false) {
              // 避免死循环：processOne 返回 null 且未移除项时直接跳出，稍后由定时器/事件重试
              break;
            }
          }
        }
      } finally { release(); }
    };
    run().catch((e) => this.log('error', `下载调度异常: ${e.stack || e}`));
  }

  /** 手动重试一条失败/暂停记录 */
  retryRecord(dedupeKey) {
    const rec = this.records.get(dedupeKey);
    if (!rec) return false;
    const actor = this.cameras.get(rec.cameraId);
    if (!actor) return false;
    rec.status = 'QUEUED'; rec.attempts = 0; rec.error = null; rec.updatedAt = Date.now();
    actor.seenHandles.delete(rec.handle);
    actor.pending.set(rec.handle, { filename: rec.originalFilename, size: rec.size, fails: 0 });
    this.save();
    this.emit('state');
    if (actor.session) this.scheduleDownload(actor);
    return true;
  }

  updateSettings(patch) {
    Object.assign(this.settings, patch);
    this.semaphore.setMax(this.settings.downloadConcurrency);
    this.save();
    for (const a of this.cameras.values()) {
      if (a.session) a._startLoops();
    }
    this.emit('state');
  }

  snapshot() {
    const cams = [...this.cameras.values()].map((a) => ({
      id: a.profile.id, name: a.profile.cameraName || a.profile.name, serial: a.profile.serial, host: a.profile.host, port: a.profile.port,
      paired: a.profile.paired, autoPull: a.profile.autoPull, state: a.state, lastOnlineAt: a.profile.lastOnlineAt,
      lastError: a.profile.lastError, queue: a.pending.size, downloaded: a.stats.downloaded, lastPhoto: a.stats.lastPhoto,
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
