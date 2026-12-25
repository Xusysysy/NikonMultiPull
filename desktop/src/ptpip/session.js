'use strict';
/**
 * PTP/IP 会话状态机（命令通道 + 事件通道）。
 * 状态：DISCONNECTED → CONNECTING → INIT → (PAIRING) → OPENING_SESSION → READY
 * 错误分类：CONNECT_FAILED / CONNECT_TIMEOUT / PAIRING_FAILED / PAIRING_REQUIRED /
 *           INIT_FAILED / SESSION_DISCONNECTED / EVENT_TIMEOUT / TIMEOUT / PTP_ERROR
 */
const net = require('node:net');
const crypto = require('node:crypto');
const F = require('./frames');
const { PTPIP, PTP, PtpError } = F;

const SESSION_STATE = {
  DISCONNECTED: 'DISCONNECTED',
  CONNECTING: 'CONNECTING',
  INIT: 'INIT',
  PAIRING: 'PAIRING',
  OPENING_SESSION: 'OPENING_SESSION',
  READY: 'READY',
};

/** 按包长切帧的累积器 */
class PacketReader {
  constructor(onPacket) {
    this.buf = Buffer.alloc(0);
    this.onPacket = onPacket;
  }
  push(chunk) {
    this.buf = this.buf.length ? Buffer.concat([this.buf, chunk]) : chunk;
    for (;;) {
      const p = F.tryParsePacket(this.buf);
      if (!p) break;
      this.buf = this.buf.subarray(p.length);
      this.onPacket(p);
    }
  }
}

/** 命令通道：串行事务（一条命令一个 transactionId，等待 OperationResponse/StartData/Data/EndData） */
/** 命令通道：串行事务（一条命令一个 transactionId，等待 OperationResponse/StartData/Data/EndData） */
class CommandChannel {
  constructor(socket, log = () => {}) {
    this.socket = socket;
    this.log = log;
    this.tx = 1;
    this.queue = [];
    this.current = null;
    this.closed = false;
    this.reader = new PacketReader((p) => this._onPacket(p));
    socket.on('data', (c) => this.reader.push(c));
    socket.on('close', () => this._failAll(new PtpError('命令通道已关闭', 'SESSION_DISCONNECTED')));
    socket.on('error', (e) => this._failAll(new PtpError(`命令通道错误: ${e.message}`, 'SESSION_DISCONNECTED')));
  }

  _failAll(err) {
    this.closed = true;
    if (this.current) {
      clearTimeout(this.current.timer);
      const cur = this.current;
      this.current = null;
      cur.reject(err);
    }
    while (this.queue.length) Object.assign(this.queue.shift(), { error: err }).reject(err);
  }

  _finish(cur, r) {
    if (this.current !== cur) return;
    this.current = null;
    clearTimeout(cur.timer);
    const data = cur.chunks ? Buffer.concat(cur.chunks) : Buffer.alloc(0);
    cur.resolve({
      responseCode: r.responseCode,
      params: r.params,
      data,
      transactionId: cur.transactionId,
      startTotal: cur.startTotal,
    });
    this._next();
  }

  _onPacket(p) {
    const cur = this.current;
    if (!cur) return;
    // 只接受事务号匹配的帧：同一 socket 上残留的旧帧不得污染当前事务
    if (p.type === PTPIP.OperationResponse) {
      const r = F.decodeOperationResponse(p.payload);
      if (r.transactionId !== cur.transactionId) return;
      if (cur.pending) { cur.pending.then(() => this._finish(cur, r)); return; }
      this._finish(cur, r);
    } else if (p.type === PTPIP.StartData) {
      const s = F.decodeStartData(p.payload);
      if (s.transactionId !== cur.transactionId) return;
      cur.startTotal = s.totalLength;
      cur.chunks = [];
      cur.received = 0;
    } else if (p.type === PTPIP.Data && cur.chunks) {
      const d = F.decodeData(p.payload);
      if (d.transactionId !== cur.transactionId) return;
      cur.chunks.push(Buffer.from(d.data));
      cur.received += d.data.length;
      // 背压：回调可返回 Promise（写盘）。暂停 socket 读取，写入完成再恢复
      let ret;
      try { ret = cur.onData?.(d.data, cur.received, cur.startTotal); } catch (e) { cur.error = e; return; }
      if (ret && typeof ret.then === 'function') {
        cur.pending = ret.catch(() => {});
        this.socket.pause();
        cur.pending.then(() => { cur.pending = null; this.socket.resume(); });
      }
    } else if (p.type === PTPIP.EndData) {
      const e = F.decodeEndData(p.payload);
      if (e.transactionId === cur.transactionId) cur.endData = true;
    }
  }

  /**
   * 发送操作请求。
   * opts: { timeoutMs, onData(chunk, received, total), dataPhase }
   * 返回 Promise<{responseCode, params, data, transactionId}>
   */
  send(opcode, params = [], opts = {}) {
    return new Promise((resolve, reject) => {
      const run = () => {
        if (this.closed) return reject(new PtpError('命令通道已关闭', 'SESSION_DISCONNECTED'));
        const transactionId = this.tx++;
        const timeoutMs = opts.timeoutMs ?? 8000;
        const entry = {
          transactionId, opcode, onData: opts.onData, chunks: null, startTotal: null, received: 0,
          resolve, reject, timer: null, pending: null, error: null,
        };
        entry.timer = setTimeout(() => {
          if (this.current === entry) {
            this.current = null;
            reject(new PtpError(`操作 0x${opcode.toString(16)} 超时(${timeoutMs}ms)`, 'TIMEOUT'));
            this._next();
          }
        }, timeoutMs);
        this.current = entry;
        this.socket.write(F.encodeOperationRequest(opcode, transactionId, params, opts.dataPhase ? 1 : 0));
      };
      this.queue.push({ run, resolve, reject });
      if (!this.current) this._next();
    });
  }

  _next() {
    const n = this.queue.shift();
    if (n) n.run();
  }
}

/** 事件通道：接收 Event 帧并分发给订阅者 */
class EventChannel {
  constructor(socket, log = () => {}) {
    this.socket = socket;
    this.log = log;
    this.handlers = new Set();
    this.reader = new PacketReader((p) => this._onPacket(p));
    socket.on('data', (c) => this.reader.push(c));
    socket.on('close', () => this.emit({ kind: 'channelClosed' }));
    socket.on('error', (e) => this.log('event channel error', e.message));
  }
  onEvent(fn) { this.handlers.add(fn); return () => this.handlers.delete(fn); }
  emit(ev) {
    for (const h of [...this.handlers]) {
      try { h(ev); } catch (e) { this.log('event handler error', e); }
    }
  }
  _onPacket(p) {
    if (p.type === PTPIP.Event) {
      const e = F.decodeEvent(p.payload);
      this.emit({ kind: 'event', eventCode: e.eventCode, transactionId: e.transactionId, params: e.params });
    } else if (p.type === PTPIP.InitEventAck || p.type === PTPIP.InitCommandAck) {
      this.emit({ kind: 'initEventAck' });
    } else {
      this.emit({ kind: 'unknown', type: p.type, payload: p.payload });
    }
  }
}

function guidToHex(guid) { return Buffer.from(guid).toString('hex'); }
function hexToGuid(hex) { return Buffer.from(hex, 'hex'); }

/**
 * ObjectInfo 解析（CIPA PTP 1.1 表）：
 * 0 storageId u32 | 4 format u16 | 6 protection u16 | 8 compressedSize u32 | 12 thumbFormat u16 |
 * 14 thumbSize u32 | 18 thumbWidth u32 | 22 thumbHeight u32 | 26 imageWidth u32 | 30 imageHeight u32 |
 * 34 bitDepth u32 | 38 parentObject u32 | 42 associationType u16 | 44 associationDesc u32 |
 * 48 sequenceNumber u32 | 52 filename string ...
 */
function parseObjectInfo(buf) {
  const storageId = buf.readUInt32BE(0);
  const objectFormat = buf.readUInt16BE(4);
  const size = buf.readUInt32BE(8);
  const thumbSize = buf.readUInt32BE(14);
  const imageWidth = buf.readUInt32BE(26);
  const imageHeight = buf.readUInt32BE(30);
  const parentObject = buf.readUInt32BE(38);
  const filename = F.decodePtpString(buf, 52).value;
  return { storageId, objectFormat, size, thumbSize, imageWidth, imageHeight, parentObject, filename };
}

class PtpIpSession {
  /**
   * @param {{host:string, port?:number, log?:Function}} opts
   */
  constructor({ host, port = 15740, log = () => {} } = {}) {
    this.host = host;
    this.port = port;
    this.log = log;
    this.state = SESSION_STATE.DISCONNECTED;
    this.cmd = null;
    this.evt = null;
    this.cmdSock = null;
    this.evtSock = null;
    this.connectionNumber = 0;
    this.cameraGuid = null;
    this.cameraName = '';
    this.sessionId = 0;
    this.connectTimeoutMs = 5000;
    this.cmdTimeoutMs = 8000;
    this.onState = null;
    this.onEvent = null;
    this.onDisconnect = null;
  }

  setState(s, detail) {
    this.state = s;
    try { this.onState?.(s, detail); } catch { /* ignore */ }
  }

  _connect() {
    return new Promise((resolve, reject) => {
      const socket = net.createConnection({ host: this.host, port: this.port });
      socket.setNoDelay(true);
      socket.on('error', () => { /* 错误已由 once('error') 或 close 处理，避免未监听导致进程崩溃 */ });
      const timer = setTimeout(() => {
        socket.destroy();
        reject(new PtpError(`连接 ${this.host}:${this.port} 超时`, 'CONNECT_TIMEOUT'));
      }, this.connectTimeoutMs);
      socket.once('connect', () => { clearTimeout(timer); resolve(socket); });
      socket.once('error', (e) => { clearTimeout(timer); reject(new PtpError(`连接失败: ${e.message}`, 'CONNECT_FAILED')); });
    });
  }

  _initCommand(socket, guidHex, friendlyName) {
    return new Promise((resolve, reject) => {
      const guid = hexToGuid(guidHex);
      const frame = F.encodeInitCommandRequest(guid, friendlyName);
      const reader = new PacketReader((p) => {
        try {
          if (p.type === PTPIP.InitCommandAck) {
            cleanup();
            resolve(F.decodeInitCommandAck(p.payload));
          } else if (p.type === PTPIP.InitFail) {
            cleanup();
            reject(new PtpError(`InitFail 0x${F.decodeInitFail(p.payload).reason.toString(16)}`, 'INIT_FAILED'));
          }
        } catch (e) { cleanup(); reject(e); }
      });
      const onData = (c) => reader.push(c);
      const onClose = () => { cleanup(); reject(new PtpError('InitCommand 连接被关闭', 'SESSION_DISCONNECTED')); };
      const onError = (e) => { cleanup(); reject(new PtpError(`InitCommand 错误: ${e.message}`, 'INIT_FAILED')); };
      const timer = setTimeout(() => { cleanup(); reject(new PtpError('InitCommand 超时', 'EVENT_TIMEOUT')); }, this.cmdTimeoutMs);
      const cleanup = () => {
        clearTimeout(timer);
        socket.off('data', onData); socket.off('close', onClose); socket.off('error', onError);
      };
      socket.on('data', onData);
      socket.on('close', onClose);
      socket.on('error', onError);
      socket.write(frame);
    });
  }

  _initEvent(socket, connectionNumber) {
    return new Promise((resolve) => {
      let settled = false;
      const done = () => { if (!settled) { settled = true; clearTimeout(timer); socket.off('data', onData); resolve(); } };
      const timer = setTimeout(done, 1500);
      const onData = (chunk) => {
        // 任何来自事件通道的首包（InitEventAck 或随后的 Event 帧）都视为握手完成
        try {
          if (F.tryParsePacket(chunk)) done();
        } catch { done(); }
      };
      socket.on('data', onData);
      socket.write(F.encodeInitEventRequest(connectionNumber));
    });
  }

  /**
   * 建立完整会话：
   *  - 若给了 guidHex 且相机接受 → 直接 READY（无需 PIN）
   *  - 否则若给了 pin → 用 "pin:<PIN>" 重新握手完成配对 → READY，并返回 guidHex
   *  - 两者都无 → 抛 PAIRING_REQUIRED
   * @param {{guidHex?: string, pin?: string, friendlyName?: string}} opts
   * @returns {Promise<{guidHex: string, friendlyName: string, connectionNumber: number, pairedNow: boolean}>}
   */
  async connect(opts = {}) {
    this.setState(SESSION_STATE.CONNECTING);
    const cmdSock = await this._connect();
    this.cmdSock = cmdSock;
    this.setState(SESSION_STATE.INIT);
    const friendlyName = opts.friendlyName || 'NikonMultiPull';
    let ack = null;
    const guidHex = opts.guidHex;

    if (guidHex) {
      try {
        ack = await this._initCommand(cmdSock, guidHex, friendlyName);
      } catch (e) {
        const code = e && e.code;
        cmdSock.destroy();
        this._reset();
        if (code === 'INIT_FAILED' && opts.pin != null) {
          this.log('init command rejected for stored guid', e.message);
          return this._connectWithPin(opts);
        }
        if (code === 'INIT_FAILED') throw new PtpError('相机不接受已保存的 GUID，需要 PIN 配对', 'PAIRING_REQUIRED');
        throw e;
      }
      return this._afterInitAck(cmdSock, ack, { guidHex, pairedNow: false });
    }
    if (opts.pin != null) {
      cmdSock.destroy();
      this._reset();
      return this._connectWithPin(opts);
    }
    cmdSock.destroy();
    this._reset();
    throw new PtpError('首次连接需要 PIN 配对', 'PAIRING_REQUIRED');
  }

  async _connectWithPin(opts) {
    const cmdSock = await this._connect();
    this.cmdSock = cmdSock;
    this.setState(SESSION_STATE.PAIRING);
    const guid = crypto.randomBytes(16);
    guid.writeUInt32BE(0x4e4d5001, 0); // "NMP\1" 标识本项目生成
    const guidHex = guid.toString('hex');
    let ack;
    try {
      ack = await this._initCommand(cmdSock, guidHex, `pin:${opts.pin}`);
    } catch (e) {
      cmdSock.destroy();
      this._reset();
      throw new PtpError(`PIN 配对失败: ${e.message}`, 'PAIRING_FAILED');
    }
    return this._afterInitAck(cmdSock, ack, { guidHex, pairedNow: true });
  }

  async _afterInitAck(cmdSock, ack, { guidHex, pairedNow }) {
    this.connectionNumber = ack.connectionNumber;
    this.cameraGuid = ack.guid;
    this.cameraName = ack.friendlyName;
    const evtSock = await this._connect();
    this.evtSock = evtSock;
    this.setState(SESSION_STATE.OPENING_SESSION);
    await this._initEvent(evtSock, this.connectionNumber);
    this.evt = new EventChannel(evtSock, this.log);
    const myEvtSock = evtSock;
    this.evt.onEvent((ev) => {
      // 旧连接异步到达的 close 不得影响新会话
      if (this.evtSock !== myEvtSock) return;
      if (ev.kind === 'channelClosed') this._handleDrop();
      else if (ev.kind === 'event') this.onEvent?.(ev);
    });
    this.cmd = new CommandChannel(cmdSock, this.log);
    const myCmdSock = cmdSock;
    cmdSock.on('close', () => { if (this.cmdSock === myCmdSock) this._handleDrop(); });

    this.sessionId = (Math.floor(Math.random() * 0x7fffffff) + 1) >>> 0;
    const r = await this.operation(PTP.OpenSession, [this.sessionId]);
    if (r.responseCode !== PTP.OK) {
      this._reset();
      this.setState(SESSION_STATE.DISCONNECTED);
      throw new PtpError(`OpenSession 失败 0x${r.responseCode.toString(16)}`, 'SESSION_OPEN_FAILED');
    }
    this.setState(SESSION_STATE.READY);
    return { guidHex, friendlyName: ack.friendlyName, connectionNumber: this.connectionNumber, pairedNow };
  }

  _handleDrop() {
    if (this.state === SESSION_STATE.DISCONNECTED) return;
    const prev = this.state;
    this._reset();
    this.setState(SESSION_STATE.DISCONNECTED);
    if (prev === SESSION_STATE.READY) {
      this.onDisconnect?.(new PtpError('相机会话断开', 'SESSION_DISCONNECTED'));
    }
  }

  /** 立即销毁所有 socket，不发送 CloseSession（用于重连/断开场景，避免复用被对端 RST 的连接） */
  _reset() {
    const cs = this.cmdSock; const es = this.evtSock;
    this.cmdSock = null;
    this.evtSock = null;
    this.cmd = null;
    this.evt = null;
    this.connectionNumber = 0;
    // 清空事件/命令通道的内部状态，避免残留的定时器与回调影响后续会话
    try { cs?.destroy(); } catch { /* ignore */ }
    try { es?.destroy(); } catch { /* ignore */ }
  }

  /** 断开并等待两个 socket 真正关闭，确保不残留句柄（测试/退出时用） */
  async shutdown() {
    const sockets = [this.cmdSock, this.evtSock].filter(Boolean);
    this._reset();
    this.setState(SESSION_STATE.DISCONNECTED);
    await Promise.all(sockets.map((s) => new Promise((res) => {
      if (s.destroyed && s.closed) return res();
      s.once('close', res);
      // 兜底：强制关闭
      setTimeout(res, 200);
    })));
  }

  async close() {
    const cs = this.cmdSock; const es = this.evtSock;
    // 不再共用连接做 CloseSession：直接销毁，避免与下一次 _connect 竞争/复用
    this._reset();
    this.setState(SESSION_STATE.DISCONNECTED);
    void cs; void es;
  }

  /** 发送一条命令（内部走串行队列） */
  operation(opcode, params = [], opts = {}) {
    if (!this.cmd) return Promise.reject(new PtpError('未连接', 'SESSION_DISCONNECTED'));
    return this.cmd.send(opcode, params, { timeoutMs: opts.timeoutMs ?? this.cmdTimeoutMs, ...opts });
  }

  /** 枚举对象句柄 */
  async getObjectHandles(storageId = 0xffffffff, format = 0, parent = 0) {
    const r = await this.operation(PTP.GetObjectHandles, [storageId, format, parent]);
    if (r.responseCode !== PTP.OK) throw new PtpError(`GetObjectHandles 失败 0x${r.responseCode.toString(16)}`, 'PTP_ERROR');
    const out = [];
    for (let i = 0; i + 4 <= r.data.length; i += 4) out.push(r.data.readUInt32BE(i));
    return out;
  }

  /** GetObjectInfo；对象未就绪返回 {ready:false, responseCode} */
  async getObjectInfo(handle) {
    const r = await this.operation(PTP.GetObjectInfo, [handle]);
    if (r.responseCode !== PTP.OK || r.data.length < 54) {
      return { ready: false, responseCode: r.responseCode, info: null };
    }
    const info = parseObjectInfo(r.data);
    if (info.size <= 0) return { ready: false, responseCode: r.responseCode, info };
    return { ready: true, responseCode: r.responseCode, info };
  }

  /**
   * 下载对象到分块回调。
   * onChunk 返回 false 表示调用方不再需要剩余数据（如续传丢弃前缀）。
   * 返回 {responseCode, total}
   */
  async getObject(handle, { onChunk, timeoutMs = 120000 } = {}) {
    const r = await this.operation(PTP.GetObject, [handle], {
      timeoutMs,
      onData: (chunk) => {
        // 分块回调必须等待写入完成（返回 Promise）——命令通道会串行等待再处理下一帧
        return onChunk ? onChunk(chunk) : undefined;
      },
    });
    if (r.responseCode !== PTP.OK) throw new PtpError(`GetObject 失败 0x${r.responseCode.toString(16)}`, 'PTP_ERROR');
    return { responseCode: r.responseCode, total: r.startTotal ?? r.data.length };
  }

  /** 轮询 GetEvent：事件本身经事件通道异步到达；本调用只取相机响应 */
  async pollEvents(timeoutMs = 2000) {
    const r = await this.operation(0x90c7, [], { timeoutMs });
    if (r.responseCode !== PTP.OK) throw new PtpError(`GetEvent 失败 0x${r.responseCode.toString(16)}`, 'PTP_ERROR');
  }
}

module.exports = {
  SESSION_STATE, PacketReader, CommandChannel, EventChannel, PtpIpSession,
  parseObjectInfo, guidToHex, hexToGuid,
};
