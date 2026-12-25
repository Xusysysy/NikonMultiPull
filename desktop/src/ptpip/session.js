'use strict';
/**
 * Nikon PTP/IP 会话（Z6III "连接到计算机" 模式实测协议，小端）。
 *
 * 连接流程（与官方 Wireless Transmitter Utility 一致）：
 *  1) TCP 连 15740 → InitCommandRequest（持久化 GUID）→ InitCommandAck / InitFail
 *  2) 第二条 TCP（事件通道）→ InitEventRequest(conn) → InitEventAck
 *  3) 命令通道 OpenSession(1) → OK
 *  4) 事件通道需应答相机的 ProbeReq（type 13 → 14），并每 8s 发 ProbeReq 保活
 *  配对（首次，相机处于配对界面）：
 *    InitCommandRequest（新 GUID）→ GetDeviceInfo → OpenSession → 0x952B → 0x935A(0x2001) → CloseSession
 *    （PIN 只在相机屏幕显示，不在网络上传输；0x935A 成功后相机记住该 GUID）
 * 下载（Connect to PC + 自动发送）：
 *    0x9010(0x2001) NEXT_TRANSFER（阻塞至有文件入队）→ 0x1008 GetObjectInfo →
 *    0x101B GetPartialObject(handle, offset, size) 分块读取
 */
const net = require('node:net');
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

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

/** 带超时的帧队列 */
class FrameStream {
  constructor(socket, log = () => {}) {
    this.socket = socket;
    this.log = log;
    this.buf = Buffer.alloc(0);
    this.queue = [];
    this.waiter = null;
    this.closed = false;
    this.error = null;
    socket.on('data', (c) => this._push(c));
    socket.on('close', () => this._fail(new PtpError('连接已关闭', 'SESSION_DISCONNECTED')));
    socket.on('error', (e) => this._fail(new PtpError(`连接错误: ${e.message}`, 'SESSION_DISCONNECTED')));
  }
  _push(chunk) {
    this.buf = this.buf.length ? Buffer.concat([this.buf, chunk]) : chunk;
    for (;;) {
      let p;
      try { p = F.tryParsePacket(this.buf); } catch (e) { this._fail(e); return; }
      if (!p) break;
      this.buf = this.buf.subarray(p.length);
      this.queue.push(p);
    }
    this._drain();
  }
  _drain() {
    if (this.waiter && this.queue.length) {
      const w = this.waiter; this.waiter = null;
      w.resolve(this.queue.shift());
    }
  }
  _fail(err) {
    this.closed = true;
    if (!this.error) this.error = err;
    if (this.waiter) { const w = this.waiter; this.waiter = null; w.reject(err); }
  }
  next(timeoutMs = 8000) {
    if (this.queue.length) return Promise.resolve(this.queue.shift());
    if (this.closed) return Promise.reject(this.error || new PtpError('连接已关闭', 'SESSION_DISCONNECTED'));
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        if (this.waiter) { this.waiter = null; reject(new PtpError(`读取超时(${timeoutMs}ms)`, 'TIMEOUT')); }
      }, timeoutMs);
      this.waiter = {
        resolve: (f) => { clearTimeout(timer); resolve(f); },
        reject: (e) => { clearTimeout(timer); reject(e); },
      };
    });
  }
  send(buf) {
    if (this.closed) throw this.error || new PtpError('连接已关闭', 'SESSION_DISCONNECTED');
    this.socket.write(buf);
  }
  close() { try { this.socket.destroy(); } catch { /* ignore */ } }
}

class PtpIpSession {
  constructor({ host, port = 15740, log = () => {} } = {}) {
    this.host = host;
    this.port = port;
    this.log = log;
    this.state = SESSION_STATE.DISCONNECTED;
    this.cmdSock = null;
    this.evtSock = null;
    this.cmd = null;
    this.evt = null;
    this.tx = 1;
    this.connectionNumber = 0;
    this.cameraName = '';
    this.cameraGuid = null;
    this.onState = null;
    this.onEvent = null;
    this.onDisconnect = null;
    this._opChain = Promise.resolve();
    this._probeTimer = null;
    this._closing = false;
  }

  setState(s) {
    this.state = s;
    try { this.onState?.(s); } catch { /* ignore */ }
  }

  _tcp() {
    return new Promise((resolve, reject) => {
      const s = net.createConnection({ host: this.host, port: this.port });
      s.setNoDelay(true);
      s.on('error', () => { /* 错误由 close 流程处理，避免未监听崩溃 */ });
      const timer = setTimeout(() => { s.destroy(); reject(new PtpError(`连接 ${this.host}:${this.port} 超时`, 'CONNECT_TIMEOUT')); }, 5000);
      s.once('connect', () => {
        clearTimeout(timer);
        // TCP keepalive：相机掉电/休眠（无 FIN 的半开连接）约 10s 内发现，触发 close → 自动重连
        try { s.setKeepAlive(true, 4000); } catch { /* ignore */ }
        resolve(s);
      });
      s.once('close', () => { clearTimeout(timer); reject(new PtpError('连接被关闭', 'CONNECT_FAILED')); });
    });
  }

  async _openChannels(guidHex, friendlyName) {
    this.setState(SESSION_STATE.CONNECTING);
    const cmdSock = await this._tcp();
    this.cmdSock = cmdSock;
    this.cmd = new FrameStream(cmdSock, this.log);
    this.setState(SESSION_STATE.INIT);
    const guid = Buffer.from(guidHex, 'hex');
    if (guid.length !== 16) throw new PtpError('GUID 必须 16 字节', 'BAD_GUID');
    this.cmd.send(F.encodeInitCommandRequest(guid, friendlyName));
    const f = await this.cmd.next(6000);
    if (f.type === PTPIP.InitFail) {
      const reason = F.decodeInitFail(f.payload).reason;
      this._destroy();
      throw new PtpError(`相机拒绝连接(InitFail 0x${reason.toString(16)})：该 GUID 未配对或相机不在配对界面`, 'PAIRING_REQUIRED');
    }
    if (f.type !== PTPIP.InitCommandAck) {
      this._destroy();
      throw new PtpError(`握手收到意外帧 0x${f.type.toString(16)}`, 'PROTOCOL_ERROR');
    }
    const ack = F.decodeInitCommandAck(f.payload);
    this.connectionNumber = ack.connectionNumber;
    this.cameraName = ack.friendlyName;
    this.cameraGuid = ack.guid;
    cmdSock.on('close', () => this._handleDisconnect());

    // 事件通道（必须在 OpenSession 前建立）
    const evtSock = await this._tcp();
    this.evtSock = evtSock;
    this.evt = new FrameStream(evtSock, this.log);
    evtSock.on('close', () => this._handleDisconnect());
    this.evt.send(F.encodeInitEventRequest(this.connectionNumber));
    const ef = await this.evt.next(3000);
    if (ef.type !== PTPIP.InitEventAck) {
      this._destroy();
      throw new PtpError(`事件通道握手失败 0x${ef.type.toString(16)}`, 'PROTOCOL_ERROR');
    }
    this._startEventLoop();
    this._startProbeLoop();
    return ack;
  }

  _startEventLoop() {
    this._evtLoop = (async () => {
      try {
        for (;;) {
          const f = await this.evt.next(30 * 60 * 1000);
          if (f.type === PTPIP.ProbeRequest) {
            try { this.evt.send(F.encodeProbeResponse()); } catch { /* ignore */ }
          } else if (f.type === PTPIP.Event) {
            const e = F.decodeEvent(f.payload);
            try { this.onEvent?.({ eventCode: e.eventCode, params: e.params }); } catch { /* ignore */ }
          } else if (f.type === PTPIP.ProbeResponse || f.type === PTPIP.Cancel) {
            // 忽略
          } else {
            this.log(`事件通道未知帧 0x${f.type.toString(16)} len=${f.payload.length} hex=${f.payload.toString('hex').slice(0, 64)}`);
          }
        }
      } catch { /* 连接关闭，由 socket close 处理 */ }
    })();
  }

  _startProbeLoop() {
    clearInterval(this._probeTimer);
    this._probeTimer = setInterval(() => {
      try { if (this.evt && !this._closing) this.evt.send(F.encodeProbeRequest()); } catch { /* ignore */ }
    }, 8000);
    this._probeTimer.unref?.();
  }

  _handleDisconnect() {
    if (this._closing) return;
    if (this.state === SESSION_STATE.DISCONNECTED) return;
    this._destroy();
    this.setState(SESSION_STATE.DISCONNECTED);
    try { this.onDisconnect?.(new PtpError('相机会话断开', 'SESSION_DISCONNECTED')); } catch { /* ignore */ }
  }

  _destroy() {
    clearInterval(this._probeTimer);
    this._probeTimer = null;
    const cs = this.cmdSock; const es = this.evtSock;
    this.cmdSock = null; this.evtSock = null; this.cmd = null; this.evt = null;
    try { cs?.destroy(); } catch { /* ignore */ }
    try { es?.destroy(); } catch { /* ignore */ }
  }

  /** 用已配对 GUID 建立完整会话（READY） */
  async connect(guidHex, { friendlyName = 'NikonMultiPull' } = {}) {
    try {
      await this._openChannels(guidHex, friendlyName);
      this.setState(SESSION_STATE.OPENING_SESSION);
      const r = await this.op(PTP.OpenSession, [1], { timeoutMs: 8000 });
      if (r.code !== PTP.OK) throw new PtpError(`OpenSession 失败 0x${r.code.toString(16)}`, 'SESSION_OPEN_FAILED');
      this.setState(SESSION_STATE.READY);
      this.log(`会话就绪 camera=${this.cameraName} conn=${this.connectionNumber}`);
      return { guidHex, cameraName: this.cameraName, connectionNumber: this.connectionNumber };
    } catch (e) {
      this._closing = true;
      this._destroy();
      this.setState(SESSION_STATE.DISCONNECTED);
      this._closing = false;
      throw e;
    }
  }

  /**
   * 首次配对（相机需处于「连接到计算机」配对界面，此时相机接受新 GUID）：
   * InitCommandRequest(新 GUID) → GetDeviceInfo → OpenSession → 0x952B → 0x935A(0x2001) → CloseSession
   * 返回相机记住的 GUID。
   */
  async pair(guidHex, { friendlyName = 'NikonMultiPull' } = {}) {
    try {
      this.setState(SESSION_STATE.PAIRING);
      await this._openChannels(guidHex, friendlyName);
      try { await this.op(PTP.GetDeviceInfo, [], { timeoutMs: 5000 }); } catch { /* 部分固件可跳过 */ }
      const r = await this.op(PTP.OpenSession, [1], { timeoutMs: 8000 });
      if (r.code !== PTP.OK) throw new PtpError(`OpenSession 失败 0x${r.code.toString(16)}`, 'PAIRING_FAILED');
      await this.op(PTP.PairRequest, [], { timeoutMs: 10000 }); // 0x952B：相机屏幕显示 PIN
      const confirm = await this.op(PTP.PairConfirm, [PTP.OK], { timeoutMs: 10000 }); // 0x935A(0x2001)：相机记住 GUID
      if (confirm.code !== PTP.OK) throw new PtpError(`相机拒绝配对 0x${confirm.code.toString(16)}`, 'PAIRING_FAILED');
      try { await this.op(PTP.CloseSession, [], { timeoutMs: 2000 }); } catch { /* 配对成功后相机可能已挂断 */ }
      this._closing = true;
      this._destroy();
      this.setState(SESSION_STATE.DISCONNECTED);
      this._closing = false;
      return { guidHex, cameraName: this.cameraName };
    } catch (e) {
      this._closing = true;
      this._destroy();
      this.setState(SESSION_STATE.DISCONNECTED);
      this._closing = false;
      if (e instanceof PtpError) throw e;
      throw new PtpError(e.message, 'PAIRING_FAILED');
    }
  }

  /** 发送一条命令并等待最终响应（内部按顺序串行，与相机一致） */
  op(opcode, params = [], { timeoutMs = 8000, onData } = {}) {
    const run = () => this._opNow(opcode, params, { timeoutMs, onData });
    const p = this._opChain.then(run, run);
    this._opChain = p.then(() => {}, () => {});
    return p;
  }

  async _opNow(opcode, params, { timeoutMs = 8000, onData } = {}) {
    if (!this.cmd || this.state === SESSION_STATE.DISCONNECTED) throw new PtpError('未连接', 'SESSION_DISCONNECTED');
    const tx = this.tx++;
    this.cmd.send(F.encodeOperationRequest(opcode, tx, params));
    let data = Buffer.alloc(0);
    let startTotal = -1;
    const deadline = Date.now() + timeoutMs;
    for (;;) {
      const remain = Math.max(200, deadline - Date.now());
      let f;
      try {
        f = await this.cmd.next(remain);
      } catch (e) {
        if (e.code === 'TIMEOUT') throw new PtpError(`操作 0x${opcode.toString(16)} 超时(${timeoutMs}ms)`, 'OPERATION_TIMEOUT');
        throw e;
      }
      if (f.type === PTPIP.StartData) {
        const s = F.decodeStartData(f.payload);
        if (s.transactionId === tx) startTotal = s.totalLength;
      } else if (f.type === PTPIP.Data || f.type === PTPIP.EndData) {
        const d = f.type === PTPIP.Data ? F.decodeData(f.payload) : F.decodeEndData(f.payload);
        if (d.transactionId === tx && d.data.length) {
          data = Buffer.concat([data, d.data]);
          onData?.(d.data, data.length, startTotal);
        }
      } else if (f.type === PTPIP.OperationResponse) {
        const r = F.decodeOperationResponse(f.payload);
        if (r.transactionId !== tx) continue;
        return { code: r.responseCode, params: r.params, data, startTotal };
      } else if (f.type === PTPIP.ProbeRequest) {
        try { this.cmd.send(F.encodeProbeResponse()); } catch { /* ignore */ }
      } else if (f.type === PTPIP.ProbeResponse || f.type === PTPIP.Cancel) {
        // 忽略
      } else {
        this.log(`命令通道未知帧 0x${f.type.toString(16)} len=${f.payload.length}`);
      }
    }
  }

  async close() {
    this._closing = true;
    try {
      if (this.state === SESSION_STATE.READY) {
        await Promise.race([this.op(PTP.CloseSession, [], { timeoutMs: 1500 }), sleep(1500)]);
      }
    } catch { /* ignore */ }
    this._destroy();
    this.setState(SESSION_STATE.DISCONNECTED);
    this._closing = false;
  }

  // ---------- 高层操作 ----------
  /** GetObjectInfo：仅对已解锁（0x9010 交出）的对象有效；失败/未就绪返回 null */
  async getObjectInfo(handle) {
    try {
      const r = await this.op(PTP.GetObjectInfo, [handle]);
      if (r.code !== PTP.OK || r.data.length < 54) return null;
      const info = F.parseObjectInfo(r.data);
      if (!info.size) return null;
      return info;
    } catch (e) {
      // 连接断开 / 命令超时：会话已不可继续（不能在同一会话继续发命令），交给上层重连
      if (e.code === 'SESSION_DISCONNECTED' || e.code === 'OPERATION_TIMEOUT') throw e;
      return null;
    }
  }

  /**
   * 0x9010 NEXT_TRANSFER：取自动发送队列里最早的一项（阻塞直到有文件入队或超时）。
   * 返回 {flag, handle, path, filename, size}；超时返回 null（调用方视为相机队列暂空）。
   */
  async nextTransfer({ timeoutMs = 60000 } = {}) {
    const r = await this.op(PTP.NextTransfer, [PTP.OK], { timeoutMs });
    if (r.code !== PTP.OK) return null;
    return F.parseNextTransfer(r.data);
  }

  /** 0x101B GetPartialObject：按偏移读取已解锁对象的字节 */
  async getPartialObject(handle, offset, size, { timeoutMs = 30000 } = {}) {
    const r = await this.op(PTP.GetPartialObject, [handle, offset, size], { timeoutMs });
    if (r.code !== PTP.OK) throw new PtpError(`GetPartialObject 失败 0x${r.code.toString(16)}`, 'PTP_ERROR');
    return r.data;
  }

  /** 0x90C7 GetEvent 轮询：返回 [{eventCode, params}]（同时事件也会走事件通道） */
  async pollEvents() {
    try {
      const r = await this.op(PTP.GetEvent, [], { timeoutMs: 3000 });
      if (r.code !== PTP.OK) return [];
      return F.parseEventList(r.data);
    } catch (e) {
      if (e.code === 'SESSION_DISCONNECTED') throw e;
      return [];
    }
  }

  /** 诊断：GetDeviceInfo 原始数据 */
  async getDeviceInfo() {
    const r = await this.op(PTP.GetDeviceInfo, []);
    if (r.code !== PTP.OK) throw new PtpError(`GetDeviceInfo 失败 0x${r.code.toString(16)}`, 'PTP_ERROR');
    return r.data;
  }
}

module.exports = { SESSION_STATE, FrameStream, PtpIpSession };
