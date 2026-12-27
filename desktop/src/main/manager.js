'use strict';
/**
 * NikonMultiPull 桌面端服务（Electron 主进程与 CLI 共用，不依赖 Electron）。
 *
 * 基于实测的 Z6III PTP/IP 协议（小端）：
 *  - 连接：InitCommandRequest(持久化 GUID) → InitCommandAck → 事件通道 → OpenSession
 *  - 配对：0x952B → 0x935A(0x2001)（PIN 显示在相机屏幕上，不经网络传输）
 *  - 下载（「连接到计算机」+ 自动发送）：连接就绪后一直挂起 0x9010 NEXT_TRANSFER(0x2001)，
 *    相机有文件入队即返回记录 → 0x1008 GetObjectInfo（未就绪退避重试）→
 *    0x101B GetPartialObject(handle, offset, size) 分块 → .part 断点续传 → 原子重命名
 *  - 断线（含相机掉电/休眠）：TCP keepalive 发现连接失效 → 关闭旧会话 → 退避重连（无限重试），
 *    重连后再次挂起 0x9010，相机把未下完的文件重新入队 → 按本地 .part 偏移续传
 *  - 多机：每台相机一个独立 CameraActor（独立协程/连接/队列/轮询）；一台掉线或出错不影响其它相机
 *  - 去重键 cameraId|handle|filename|size；重名文件追加 _1/_2 不覆盖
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

// 0x9010 挂起时长：相机会在有文件入队时才回复（可能几分钟/几小时）；连接存活由 TCP keepalive 保障
const NEXT_TRANSFER_IDLE_MS = 24 * 3600 * 1000;

const DEFAULT_SETTINGS = {
  saveDir: '',
  cameraPort: 15740,
  transferTimeoutMs: 120000, // 0x101B 单块读取超时（相机忙连拍/写卡时可能几十秒无响应）
  chunkBytes: 1024 * 1024,
  objectNotReadyRetries: 8,
  objectNotReadyBackoffMs: 400,
  reconnectBackoffMs: [1000, 2000, 5000, 10000],
  singleFolder: false, // 多机照片传到同一个文件夹：忽略机器与日期差异，平铺到保存目录
};

/** 需要重连才能恢复的错误码（会话已失步或连接已断，不能在同一会话继续发命令） */
const BROKEN_CODES = new Set(['SESSION_DISCONNECTED', 'OPERATION_TIMEOUT', 'DOWNLOAD_INTERRUPTED']);

class CameraActor {
  constructor(manager, profile) {
    this.manager = manager;
    this.profile = profile; // {id, name, serial, model, host, port, guidHex, paired, autoPull, lastOnlineAt, lastError}
    this.state = profile.paired ? 'OFFLINE' : 'UNPAIRED';
    this.session = null;
    this.stats = { downloaded: 0, failed: 0, lastPhoto: null };
    this.lastError = null;
    this.transfer = null; // {filename, bytes, size, speedBps} 当前下载进度/速度（与连接状态分离，避免「下载中/已连接」闪烁）
    this.speedBps = 0;
    this.lastSpeedBytes = 0;
    this.lastSpeedTs = 0;
    this.discardUntilMs = 0; // 丢弃窗口：窗口内相机队列交出的文件读出但不保存
    this.stopped = true;
    this.backoffIdx = 0;
    this._loopPromise = null;
    this._pairing = false;
  }

  log(level, msg, extra) { this.manager.log(level, `[cam ${this.profile.name || this.profile.id}] ${msg}`, extra); }

  emitState() { this.manager.emit('state'); }

  setState(s, error) {
    if (this.state !== s) this.state = s;
    if (error !== undefined) { this.lastError = error; this.profile.lastError = error; }
    this.emitState();
  }

  /** 启动 Actor：有 GUID 就进入连接/重连循环；首次需在相机配对界面点「配对」 */
  start() {
    if (this._pairing) return;
    this.stopped = false;
    if (!this.profile.paired || !this.profile.guidHex) { this.setState('UNPAIRED'); return; }
    this._kickLoop();
  }

  _kickLoop() {
    if (this.stopped || this._loopPromise) return;
    this._loopPromise = this._loop()
      .catch((e) => this.log('error', `循环异常: ${e.stack || e}`))
      .finally(() => { this._loopPromise = null; });
  }

  stop() {
    this.stopped = true;
    const s = this.session;
    this.session = null;
    if (s) { s.onDisconnect = null; s.onEvent = null; try { s.close(); } catch { /* ignore */ } }
    this.setState('OFFLINE');
  }

  /** 连接 → 挂起 0x9010 服务队列 → 断开/失败 → 退避重连（无限，直到 stop） */
  async _loop() {
    while (!this.stopped) {
      const s = this.manager.settings;
      const port = this.profile.port || s.cameraPort;
      this.setState('CONNECTING');
      const session = new PtpIpSession({ host: this.profile.host, port, log: (m) => this.log('debug', m) });
      let connected = false;
      try {
        const r = await session.connect(this.profile.guidHex);
        if (this.stopped) { try { await session.close(); } catch { /* ignore */ } return; }
        connected = true;
        this.session = session;
        this.profile.cameraName = r.cameraName || this.profile.name;
        this.profile.lastOnlineAt = Date.now();
        this.profile.lastError = null;
        this.backoffIdx = 0;
        this.lastError = null;
        this.setState('ONLINE');
        this.log('info', `已连接 ${r.cameraName}（GUID ${this.profile.guidHex.slice(0, 8)}…）`);
        session.onEvent = (ev) => this._onEvent(ev);
        session.onDisconnect = (err) => { if (this.session === session) this.session = null; this.lastError = err.message; };
        await this._serve(session);
      } catch (e) {
        if (!this.stopped) { this.lastError = e.message; this.profile.lastError = e.message; }
      } finally {
        if (this.session === session) this.session = null;
        session.onDisconnect = null; session.onEvent = null;
        try { await session.close(); } catch { /* ignore */ }
      }
      if (this.stopped) return;
      this.queueLength = 0;
      this.setState('OFFLINE', this.lastError || undefined);
      const delays = this.manager.settings.reconnectBackoffMs;
      const d = delays[Math.min(this.backoffIdx, delays.length - 1)];
      this.backoffIdx++;
      this.log('info', `${connected ? '会话断开' : '连接失败'}（${this.lastError || ''}），${d}ms 后重试`);
      await sleep(d);
    }
  }

  /** 丢弃队列中照片：进入丢弃窗口（4s，每丢一项延长 2.5s）；清理本地未完成记录与 .part；返回是否在线 */
  discardQueue() {
    const connected = !this.stopped && !!this.session;
    this.discardUntilMs = Date.now() + 4000;
    this.log('info', '丢弃队列中照片：相机自动发送队列里的照片将不被保存');
    this._clearLocalPending().catch(() => {});
    return connected;
  }

  _isDiscarding() { return Date.now() < this.discardUntilMs; }

  async _clearLocalPending() {
    const saveDir = this.manager.saveDir();
    for (const rec of [...this.manager.records.values()]) {
      if (rec.cameraId !== this.profile.id || rec.status === 'DONE') continue;
      if (rec.finalPath) { try { await fsp.rm(path.join(saveDir, `${rec.finalPath}.part`), { force: true }); } catch { /* ignore */ } }
      this.manager.records.delete(rec.dedupeKey);
    }
    this.manager.save();
    this.emitState();
  }

  async _discardLocal(queueRecord) {
    const key = N.dedupeKey({ cameraId: this.profile.id, handle: queueRecord.handle, filename: queueRecord.filename, size: queueRecord.size });
    const rec = this.manager.records.get(key);
    if (rec && rec.status !== 'DONE') {
      if (rec.finalPath) { try { await fsp.rm(path.join(this.manager.saveDir(), `${rec.finalPath}.part`), { force: true }); } catch { /* ignore */ } }
      this.manager.records.delete(key);
      this.manager.save();
      this.emitState();
    }
  }

  /** 开始传输（或丢弃/去重读出）：重置速度采样并立即推给 UI（显示「下载中」） */
  beginTransfer(filename, size, bytes) {
    this.speedBps = 0;
    this.lastSpeedBytes = bytes;
    this.lastSpeedTs = Date.now();
    this.transfer = { filename, bytes, size, speedBps: 0 };
    this.emitState();
  }

  /** 推进传输：按 250ms 窗口算瞬时速度并平滑（EMA 0.6/0.4），节流推给 UI */
  advanceTransfer(filename, bytes, size) {
    const now = Date.now();
    const dt = now - this.lastSpeedTs;
    if (dt >= 250) {
      const inst = Math.max(0, Math.round(((bytes - this.lastSpeedBytes) * 1000) / dt));
      this.speedBps = this.speedBps <= 0 ? inst : Math.round((this.speedBps * 6 + inst * 4) / 10);
      this.lastSpeedBytes = bytes;
      this.lastSpeedTs = now;
      this.transfer = { filename, bytes, size, speedBps: this.speedBps };
      this.emitState();
    }
  }

  /** 会话就绪后：一直挂起 0x9010 NEXT_TRANSFER；相机给出文件就下载（会话失步/断开则抛错交给 _loop 重连） */
  async _serve(session) {
    let skipStreak = 0;
    for (;;) {
      if (this.stopped || this.session !== session) return;
      const rec = await session.nextTransfer({ timeoutMs: NEXT_TRANSFER_IDLE_MS });
      if (!rec) { await sleep(500); continue; } // DeviceBusy：队列暂空，稍后再挂起
      if (this._isDiscarding()) {
        // 丢弃模式：读出数据但不落盘（相机侧完成该项并清空队列），窗口内连续丢弃
        this.log('info', `丢弃队列项：${rec.path}（不保存）`);
        await this._discardLocal(rec);
        this.beginTransfer(rec.filename, rec.size, 0);
        try {
          await this._drainObject(session, rec.handle, rec.size, rec.filename);
        } finally {
          this.transfer = null;
          this.emitState();
          this.discardUntilMs = Math.max(this.discardUntilMs, Date.now() + 2500);
        }
        continue;
      }
      this.log('info', `自动发送队列：${rec.path}（handle=0x${Number(rec.handle).toString(16)}，${rec.size} 字节）`);
      let outcome = null;
      try {
        outcome = await this._download(session, rec);
      } catch (e) {
        this.log('warn', `下载 ${rec.path} 失败: ${e.code || ''} ${e.message}`);
        // 会话失步/断开：不能在同一会话继续发命令（相机会复位连接），交给 _loop 重连后续传
        if (BROKEN_CODES.has(e.code)) throw e;
        // 其它（如 PTP 错误）：会话仍正常，继续挂起 0x9010
      } finally {
        this.transfer = null;
        this.emitState();
      }
      if (outcome === 'skipped') {
        skipStreak++;
        if (skipStreak >= 3) throw Object.assign(new Error('相机重复下发已下载的队列项，重连同步'), { code: 'SESSION_DISCONNECTED' });
      } else {
        skipStreak = 0;
      }
    }
  }

  /** 完整读出对象数据并丢弃（不落盘）：用于「丢弃队列」与「已下载项的重复下发」，让相机完成该队列项 */
  async _drainObject(session, handle, size, filename) {
    const s = this.manager.settings;
    const name = filename || this.transfer?.filename || `handle-${handle}`;
    let offset = 0;
    while (offset < size) {
      if (this.stopped || this.session !== session) throw Object.assign(new Error('会话已断开'), { code: 'SESSION_DISCONNECTED' });
      const want = Math.min(s.chunkBytes, size - offset);
      const chunk = await session.getPartialObject(handle, offset, want, { timeoutMs: s.transferTimeoutMs });
      if (!chunk || chunk.length === 0) throw Object.assign(new Error('GetPartialObject 返回空数据'), { code: 'DOWNLOAD_INTERRUPTED' });
      offset += chunk.length;
      this.advanceTransfer(name, offset, size);
    }
  }

  /** 按队列记录下载：GetObjectInfo(未就绪退避重试) → 去重 → 0x101B 分块 + .part 续传 → 原子重命名 */
  async _download(session, queueRecord) {
    const s = this.manager.settings;
    const handle = queueRecord.handle;
    // 1) GetObjectInfo（未就绪退避重试；会话类错误直接抛出）
    let info = null;
    const maxRetry = s.objectNotReadyRetries;
    for (let i = 0; i <= maxRetry; i++) {
      if (this.stopped || this.session !== session) throw Object.assign(new Error('会话已断开'), { code: 'SESSION_DISCONNECTED' });
      info = await session.getObjectInfo(handle);
      if (info) break;
      if (i < maxRetry) await sleep(Math.min(8000, s.objectNotReadyBackoffMs * Math.pow(2, Math.min(i, 5))));
    }
    if (!info) {
      const filename = queueRecord.filename || `handle-${handle}`;
      const key = N.dedupeKey({ cameraId: this.profile.id, handle, filename, size: queueRecord.size || 0 });
      if (!this.manager.records.has(key)) {
        const rec = this.manager.newRecord(this, handle, filename, queueRecord.size || 0);
        rec.status = 'FAILED'; rec.error = 'OBJECT_NOT_READY'; rec.updatedAt = Date.now();
        this.manager.records.set(key, rec);
        this.manager.save(); this.emitState();
      }
      this.stats.failed++;
      this.lastError = '对象长时间未就绪';
      return null;
    }
    const filename = info.filename || queueRecord.filename || `handle-${handle}`;
    const size = info.size || queueRecord.size || 0;
    const cameraId = this.profile.id;
    const key = N.dedupeKey({ cameraId, handle, filename, size });
    const existing = this.manager.records.get(key);
    if (existing && existing.status === 'DONE' && existing.finalPath && fs.existsSync(path.join(this.manager.saveDir(), existing.finalPath))) {
      // 已下载过的项被相机重新下发：把数据读完并丢弃（让相机完成该项），不重复保存
      this.log('debug', `去重：已下载 ${filename}（读出并丢弃，让相机完成队列项）`);
      this.beginTransfer(filename, size, 0);
      try { await this._drainObject(session, handle, size, filename); } finally { this.transfer = null; this.emitState(); }
      return 'skipped';
    }
    const cameraName = session.cameraName || this.profile.cameraName || this.profile.name;
    let rec = existing || this.manager.newRecord(this, handle, filename, size);
    rec.dedupeKey = key;
    rec.originalFilename = filename;
    rec.size = size;
    rec.status = 'DOWNLOADING';
    rec.error = null;
    rec.updatedAt = Date.now();
    if (!rec.finalPath) {
      const target = N.targetRelPath(
        { id: this.profile.id, name: cameraName, serial: this.profile.serial || this.profile.id },
        { filename, size }, Date.now(),
        (rel) => this.manager.existsFileOrRecord(rel, key),
        !!s.singleFolder,
      );
      rec.finalPath = target.relPath;
    }
    this.manager.records.set(key, rec);
    this.manager.save();
    this.emitState();

    const destAbs = path.join(this.manager.saveDir(), rec.finalPath);
    const partAbs = `${destAbs}.part`;
    rec.tempPath = path.basename(partAbs);
    await fsp.mkdir(path.dirname(destAbs), { recursive: true });

    let offset = 0;
    let discarded = false;
    try {
      const st = await fsp.stat(partAbs);
      if (st.isFile() && st.size <= size) offset = st.size; else if (st.size > size) { await fsp.rm(partAbs, { force: true }); offset = 0; }
    } catch { /* 无 .part */ }
    this.beginTransfer(filename, size, offset);
    let fd = null;
    try {
      fd = await fsp.open(partAbs, offset > 0 ? 'r+' : 'w+');
      await fd.truncate(offset);
      while (offset < size) {
        if (this.stopped || this.session !== session) throw Object.assign(new Error('会话已断开'), { code: 'SESSION_DISCONNECTED' });
        if (this._isDiscarding()) discarded = true;
        const want = Math.min(s.chunkBytes, size - offset);
        const chunk = await session.getPartialObject(handle, offset, want, { timeoutMs: s.transferTimeoutMs });
        if (!chunk || chunk.length === 0) throw Object.assign(new Error('GetPartialObject 返回空数据'), { code: 'DOWNLOAD_INTERRUPTED' });
        offset += chunk.length;
        if (!discarded) {
          await fd.write(chunk, 0, chunk.length, offset - chunk.length);
          rec.bytes = offset;
          this.advanceTransfer(filename, offset, size);
          this.manager.emit('progress', { dedupeKey: key, written: offset, total: size });
        }
      }
      await fd.close(); fd = null;
      if (discarded) {
        // 下载途中点了「丢弃队列」：继续读完（上面循环已读完），丢弃本地 .part 与记录
        try { await fsp.rm(partAbs, { force: true }); } catch { /* ignore */ }
        this.manager.records.delete(key);
        this.manager.save();
        this.transfer = null;
        this.emitState();
        this.log('info', `已丢弃队列项 ${filename}（不保存）`);
        return 'discarded';
      }
      if (offset !== size) throw Object.assign(new Error(`数据长度不符：期望 ${size}，实得 ${offset}`), { code: 'DOWNLOAD_INTERRUPTED' });
      // 原子重命名（同目录 rename）
      try {
        await fsp.rename(partAbs, destAbs);
      } catch (e) {
        throw Object.assign(new Error(`重命名失败: ${e.message}`), { code: 'STORAGE_FAILED' });
      }
    } catch (e) {
      if (fd) { try { await fd.close(); } catch { /* ignore */ } }
      rec.bytes = offset;
      rec.attempts = (rec.attempts || 0) + 1;
      rec.updatedAt = Date.now();
      if (BROKEN_CODES.has(e.code) || e.code === 'STORAGE_FAILED') {
        // 中断：.part 保留，重连后相机重新入队、按 offset 续传
        rec.status = e.code === 'STORAGE_FAILED' ? 'FAILED' : 'PAUSED';
        rec.error = e.code === 'STORAGE_FAILED' ? `STORAGE_FAILED: ${e.message}` : `${e.code}: ${e.message}`;
      } else {
        rec.status = 'FAILED';
        rec.error = `${e.code || ''} ${e.message}`.trim();
      }
      this.manager.records.set(key, rec);
      this.manager.save();
      this.emitState();
      throw e;
    }
    rec.status = 'DONE';
    rec.bytes = size;
    rec.error = null;
    rec.finishedAt = Date.now();
    rec.updatedAt = Date.now();
    this.manager.records.set(key, rec);
    this.manager.save();
    this.stats.downloaded++;
    this.stats.lastPhoto = { dedupeKey: key, finalPath: rec.finalPath, filename, at: Date.now(), size };
    this.lastError = null;
    this.transfer = null;
    this.log('info', `下载完成 ${cameraName}/${filename} → ${rec.finalPath}`);
    return 'done';
  }

  _onEvent(ev) {
    this.manager.emit('event', { cameraId: this.profile.id, ...ev });
    if (ev.eventCode !== PTP.ObjectAdded) this.log('debug', `事件 0x${Number(ev.eventCode).toString(16)} params=${JSON.stringify(ev.params)}`);
    // 下载完全由 0x9010 驱动，这里只做日志/事件转发（ObjectAdded 的 handle 与队列记录 handle 并不相同）
  }

  /**
   * 首次配对（相机需停留在「连接到计算机」的配对界面，屏幕会显示 PIN）：
   * 新 GUID → GetDeviceInfo → OpenSession → 0x952B → 0x935A(0x2001) → CloseSession；
   * 成功后保存 GUID，并进入连接/重连循环（相机确认后自动连上）。
   */
  async pair() {
    this._pairing = true;
    this.setState('PAIRING');
    const guidHex = F.randomGuid().toString('hex');
    const session = new PtpIpSession({ host: this.profile.host, port: this.profile.port || this.manager.settings.cameraPort, log: (m) => this.log('debug', m) });
    try {
      const r = await session.pair(guidHex);
      this.profile.guidHex = guidHex;
      this.profile.paired = true;
      if (r.cameraName) this.profile.cameraName = r.cameraName;
      this.profile.lastOnlineAt = Date.now();
      this.profile.lastError = null;
      this.manager.save();
      this.log('info', `配对成功，GUID=${guidHex.slice(0, 8)}…（相机已记住本机；请在相机屏幕按 OK 确认「配对完成」）`);
      this._pairing = false;
      this.stopped = false;
      this.backoffIdx = 0;
      this._kickLoop();
      return { guidHex, cameraName: this.profile.cameraName };
    } catch (e) {
      this._pairing = false;
      try { await session.close(); } catch { /* ignore */ }
      this.setState('UNPAIRED', e.message);
      throw e;
    }
  }
}

class CameraManager extends EventEmitter {
  constructor({ saveDir, stateFile } = {}) {
    super();
    this.stateFile = stateFile || path.join(saveDir || process.cwd(), 'desktop-state.json');
    this.defaultSaveDir = saveDir || path.join(require('node:os').homedir(), 'Pictures', 'NikonMultiPull');
    this.settings = { ...DEFAULT_SETTINGS, saveDir: this.defaultSaveDir };
    this.cameras = new Map();
    this.records = new Map();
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
      // 仿真相机（fake-*）是临时模拟，不跨进程持久化
      for (const p of raw.profiles || []) {
        if (String(p.id).startsWith('fake-')) continue;
        this.cameras.set(p.id, new CameraActor(this, p));
      }
      for (const r of raw.records || []) {
        if (String(r.cameraId).startsWith('fake-')) continue;
        if (r.status === 'DOWNLOADING') { r.status = 'PAUSED'; r.error = '应用退出时下载未完成（重连后自动续传）'; }
        this.records.set(r.dedupeKey, r);
      }
      this.log('info', `已加载状态：${this.cameras.size} 台相机，${this.records.size} 条记录`);
    } catch { /* 首次运行 */ }
  }

  save() {
    const data = {
      settings: this.settings,
      profiles: [...this.cameras.values()].map((a) => a.profile),
      records: [...this.records.values()],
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
    this.save();
  }

  /** 丢弃某台相机队列中尚未保存的照片（相机自动发送队列 + 本地未完成记录） */
  discardQueue(cameraId) {
    const a = this.cameras.get(cameraId);
    return a ? a.discardQueue() : false;
  }

  updateSettings(patch) {
    Object.assign(this.settings, patch || {});
    this.save();
    this.emit('state');
  }

  snapshot() {
    const cams = [...this.cameras.values()].map((a) => ({
      id: a.profile.id, name: a.profile.cameraName || a.profile.name, serial: a.profile.serial,
      host: a.profile.host, port: a.profile.port, paired: a.profile.paired, state: a.state,
      lastOnlineAt: a.profile.lastOnlineAt, lastError: a.profile.lastError,
      downloaded: a.stats.downloaded, lastPhoto: a.stats.lastPhoto, transfer: a.transfer,
    }));
    return {
      cameras: cams,
      records: [...this.records.values()].map((r) => ({ ...r, tempPath: r.tempPath ? path.basename(r.tempPath) : null })),
      settings: this.settings,
      logs: this.logs.slice(-300),
      saveDir: this.saveDir(),
    };
  }
}

module.exports = { CameraManager, CameraActor, DEFAULT_SETTINGS };
