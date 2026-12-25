'use strict';
/**
 * Fake PTP/IP 多相机测试服务器（Node 版，桌面端验证/集成测试用）。
 *
 * 与真实 PTP/IP 一致的连接模型（CIPA PTP-IP 1.0）：
 *   - 命令通道（一条 TCP）：InitCommandRequest → InitCommandAck（或 InitFail）→ OperationRequest/Response（含数据阶段）
 *   - 事件通道（另一条 TCP）：InitEventRequest(connectionNumber) → InitEventAck → 相机主动下发的 Event 帧（如 ObjectAdded）
 *   - 事件轮询：客户端周期性在命令通道发 Nikon GetEvent(0x90C7)；命令响应沿命令通道返回，
 *     期间到期的事件走事件通道下发（与真实相机行为一致：事件不在命令通道上回）
 *
 * 配对（本项目约定，详见 README）：首个 InitCommandRequest 的 friendlyName 为 "pin:<PIN>" 时校验 PIN，
 * 成功后该 GUID 被记住；后续用同一 GUID 的 InitCommandRequest 无需 PIN。
 */
const net = require('node:net');
const crypto = require('node:crypto');
const F = require('../ptpip/frames');
const { PTPIP, PTP } = F;

function jpegBytes(seed, size) {
  const head = Buffer.from([0xff, 0xd8, 0xff, 0xe0]);
  const body = Buffer.alloc(Math.max(0, size - 4));
  const s = crypto.createHash('sha256').update(String(seed)).digest();
  for (let i = 0; i < body.length; i += s.length) s.copy(body, i);
  return Buffer.concat([head, body]);
}

function encodeObjectInfo({ filename, size, format = 0x3801, width = 4000, height = 3000 }) {
  return Buffer.concat([
    F.u32(0x00010001), F.u16(format), F.u16(0), F.u32(size),
    F.u16(0), F.u32(0), F.u32(0), F.u32(0), F.u32(width), F.u32(height), F.u32(24),
    F.u32(0), F.u16(0), F.u32(0), F.u32(0),
    F.encodePtpString(filename), F.encodePtpString('20250101T000000'),
    F.encodePtpString('20250101T000000'), F.encodePtpString(''),
  ]);
}

class FakeCamera {
  constructor(opts = {}) {
    this.name = opts.name || 'Nikon Z6II';
    this.serial = opts.serial || `SN${Math.floor(Math.random() * 1e8)}`;
    this.guid = F.makeGuid(crypto.randomBytes(12));
    this.pin = opts.pin || '1234';
    this.pairedByGuid = new Map(); // guidHex -> pin
    this.port = 0;
    this.objects = new Map(); // handle -> {handle, filename, data, readyAt}
    this.nextHandle = 1;
    this.eventQueue = []; // {eventCode, params, at}
    this.eventPollTimeoutMs = opts.eventPollTimeoutMs ?? 1200;
    this.failDownloadAfterBytes = null; // 模拟下载中断（dev 时为零长连接）
    this.server = null;
    this.sockets = new Set();
    this.eventSockets = new Map(); // connectionNumber -> socket
    this.stats = { commands: 0, eventPolls: 0, downloads: 0, initRequests: 0 };
  }

  addObject(filename, size, { readyAfterMs = 0, data = null } = {}) {
    const handle = this.nextHandle++;
    this.objects.set(handle, {
      handle, filename,
      data: data || jpegBytes(`${this.serial}:${handle}`, size),
      readyAt: Date.now() + readyAfterMs,
    });
    return handle;
  }

  /** 推 ObjectAdded 事件（可延迟）。事件会在下一次 GetEvent 轮询到期后经事件通道下发 */
  emitObjectAdded(handle, delayMs = 0) {
    this.eventQueue.push({ eventCode: PTP.ObjectAdded, params: [handle], at: Date.now() + delayMs });
  }

  emitEvent(eventCode, params = [], delayMs = 0) {
    this.eventQueue.push({ eventCode, params, at: Date.now() + delayMs });
  }

  /** 取走已到期的事件（eventPollTimeoutMs 后未到期的事件不算到期） */
  takeReadyEvents() {
    const now = Date.now();
    const ready = this.eventQueue.filter((e) => e.at <= now);
    if (ready.length) this.eventQueue = this.eventQueue.filter((e) => e.at > now);
    return ready;
  }

  /** 把事件发到该相机所有已登记的事件通道 */
  pushEventsToEventSockets(events) {
    for (const [connId, evtSock] of this.eventSockets) {
      if (evtSock.destroyed) continue;
      for (const e of events) {
        try { evtSock.write(F.encodeEvent(e.eventCode, 0, e.params)); } catch { /* ignore */ }
      }
    }
  }

  async start(port = 0) {
    this.server = net.createServer((sock) => this._onConn(sock));
    await new Promise((res, rej) => {
      this.server.once('error', rej);
      this.server.listen(port, '127.0.0.1', () => { this.port = this.server.address().port; res(); });
    });
    return this.port;
  }

  async stop() {
    for (const s of this.sockets) s.destroy();
    this.sockets.clear();
    this.eventSockets.clear();
    await new Promise((res) => this.server?.close(() => res()));
  }

  /** 模拟断线：杀掉现有连接（重连后相机仍在线） */
  dropConnections() {
    for (const s of this.sockets) s.destroy();
    this.sockets.clear();
    this.eventSockets.clear();
  }

  _onConn(sock) {
    this.sockets.add(sock);
    sock.on('error', () => { /* 对端 RST 忽略 */ });
    sock.on('close', () => this.sockets.delete(sock));
    sock.setNoDelay(true);
    let buf = Buffer.alloc(0);
    const state = {
      sock, connId: 0, sessionOpen: false, isEventChannel: false, role: null,
      waiters: [],
    };

    sock.on('data', (chunk) => {
      buf = Buffer.concat([buf, chunk]);
      for (;;) {
        const p = F.tryParsePacket(buf);
        if (!p) break;
        buf = buf.subarray(p.length);
        try { this._onPacket(state, p); } catch { sock.destroy(); }
      }
    });
  }

  _onPacket(st, p) {
    const { sock } = st;
    const send = (b) => { if (!sock.destroyed) sock.write(b); };

    if (p.type === PTPIP.InitCommandRequest) {
      const r = F.decodeInitCommandRequest(p.payload);
      this.stats.initRequests++;
      const hex = r.guid.toString('hex');
      const pinMatch = r.friendlyName.match(/^pin:(.*)$/);
      const known = this.pairedByGuid.get(hex);
      if (pinMatch) {
        if (pinMatch[1] === this.pin) {
          this.pairedByGuid.set(hex, pinMatch[1]);
          st.connId = Math.floor(Math.random() * 0x7fffffff) + 1;
          send(F.encodeInitCommandAck(st.connId, this.guid, this.name));
        } else {
          send(F.encodeInitFail(0x200f)); // PIN 错误
        }
      } else if (known) {
        st.connId = Math.floor(Math.random() * 0x7fffffff) + 1;
        send(F.encodeInitCommandAck(st.connId, this.guid, this.name));
      } else {
        send(F.encodeInitFail(0x2005)); // 需要配对
      }
      return;
    }
    if (p.type === PTPIP.InitEventRequest) {
      const r = F.decodeInitEventRequest(p.payload);
      st.isEventChannel = true;
      st.connId = r.connectionNumber;
      this.eventSockets.set(r.connectionNumber, sock);
      send(F.encodeInitEventAck());
      // 事件通道就绪后，立即把已经到期的事件补发
      const ready = this.takeReadyEvents();
      if (ready.length) this.pushEventsToEventSockets(ready);
      return;
    }
    if (p.type === PTPIP.OperationRequest) {
      const r = F.decodeOperationRequest(p.payload);
      this.stats.commands++;
      this._handleOperation(st, r);
    }
  }

  _handleOperation(st, r) {
    const { sock } = st;
    const { opcode, transactionId, params } = r;
    const send = (b) => { if (!sock.destroyed) sock.write(b); };
    const resp = (code, outParams = []) => send(F.encodeOperationResponse(code, transactionId, outParams));
    const sendData = (buf) => {
      send(F.encodeStartData(buf.length, transactionId));
      send(F.encodeData(buf, transactionId));
      send(F.encodeEndData(transactionId));
    };

    switch (opcode) {
      case PTP.OpenSession:
        st.sessionOpen = true;
        resp(PTP.OK);
        return;
      case PTP.CloseSession:
        resp(PTP.OK);
        return;
      case PTP.GetDeviceInfo:
        sendData(Buffer.concat([F.u16(100), F.encodePtpString(this.name), F.encodePtpString(this.serial), F.u16(0)]));
        resp(PTP.OK);
        return;
      case PTP.GetObjectHandles: {
        // PTP 1.1: 数据阶段就是 u32 句柄序列本身，不带数量前缀
        const handles = [...this.objects.keys()].sort((a, b) => a - b);
        sendData(Buffer.concat(handles.map((h) => F.u32(h))));
        resp(PTP.OK);
        return;
      }
      case PTP.GetObjectInfo: {
        const obj = this.objects.get(params[0]);
        if (!obj) { resp(PTP.InvalidObjectHandle); return; }
        if (Date.now() < obj.readyAt) { resp(PTP.InvalidObjectHandle); return; } // 对象未就绪
        sendData(encodeObjectInfo({ filename: obj.filename, size: obj.data.length }));
        resp(PTP.OK);
        return;
      }
      case PTP.GetObject: {
        const obj = this.objects.get(params[0]);
        if (!obj) { resp(PTP.InvalidObjectHandle); return; }
        if (Date.now() < obj.readyAt) { resp(PTP.InvalidObjectHandle); return; }
        this.stats.downloads++;
        const total = obj.data.length;
        const chunk = 512 * 1024;
        send(F.encodeStartData(total, transactionId));
        const limit = this.failDownloadAfterBytes != null ? Math.min(this.failDownloadAfterBytes, total) : total;
        const dropAfter = this.failDownloadAfterBytes != null && limit < total;
        let off = 0;
        const pump = () => {
          if (sock.destroyed) return;
          if (off >= limit) {
            if (dropAfter) { sock.destroy(); return; } // 模拟下载中断
            send(F.encodeEndData(transactionId));
            resp(PTP.OK);
            return;
          }
          const end = Math.min(limit, off + chunk);
          send(F.encodeData(obj.data.subarray(off, end), transactionId));
          off = end;
          setImmediate(pump);
        };
        setImmediate(pump);
        return;
      }
      case 0x90c7: { // Nikon GetEvent：命令响应回命令通道；事件走事件通道
        this.stats.eventPolls++;
        const ready = this.takeReadyEvents();
        if (ready.length) {
          this.pushEventsToEventSockets(ready);
          resp(PTP.OK);
          return;
        }
        // 无事件：挂起直至有事件到期或超时
        const waiter = { done: false };
        const finish = () => {
          if (waiter.done) return;
          waiter.done = true;
          const i = st.waiters.indexOf(waiter);
          if (i >= 0) st.waiters.splice(i, 1);
          const rd = this.takeReadyEvents();
          if (rd.length) this.pushEventsToEventSockets(rd);
          resp(PTP.OK);
        };
        st.waiters.push(waiter);
        const deadline = Date.now() + this.eventPollTimeoutMs;
        const timer = setInterval(() => {
          if (waiter.done) return clearInterval(timer);
          const now = Date.now();
          if (this.eventQueue.some((e) => e.at <= now) || now >= deadline) { clearInterval(timer); finish(); }
        }, 25);
        return;
      }
      default:
        resp(PTP.OperationNotSupported);
    }
  }
}

module.exports = { FakeCamera, jpegBytes, encodeObjectInfo };
