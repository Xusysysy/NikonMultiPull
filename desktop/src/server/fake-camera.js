'use strict';
/**
 * Fake PTP/IP 相机（Node，用于桌面端测试与界面仿真）。
 *
 * 与真实 Z6III（"连接到计算机" 模式）一致的协议约定（全部小端）：
 *  - 握手 InitCommandRequest/Ack/InitFail，事件通道 InitEventRequest→InitEventAck，ProbeReq→ProbeResp
 *  - 配对：0x952B → 相机屏幕显示 PIN → 0x935A(0x2001) 确认，相机记住该 GUID（本 Fake 中 PIN 固定为 1234，仅显示用）
 *  - "连接到计算机" 模式：GetObjectInfo/GetObject 对未解锁对象返回 0x200F(AccessDenied)
 *  - 自动发送队列：0x9010(NEXT_TRANSFER, 参数 0x2001) 取出队首文件并解锁该对象；随后 GetObjectInfo 可读，
 *    0x101B(GetPartialObject, handle, offset, size) 按偏移分块读取
 *  - ObjectAdded(0x4002) 事件经事件通道推送；0x90C7 GetEvent 轮询也可取到（与真机一致，两条通道都可能到达）
 *  - 故障注入：readyAfterMs（对象未就绪）、failDownloadAfterBytes（0x101B 读到阈值后断开连接）、dropConnections()（断线）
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
  const head = Buffer.concat([
    F.u32(0x00010001), F.u16(format), F.u16(0), F.u32(size),
    F.u16(0), F.u32(0), F.u32(0), F.u32(0), F.u32(width), F.u32(height), F.u32(24),
    F.u32(0), F.u16(0), F.u32(0), F.u32(0),
  ]);
  return Buffer.concat([
    head, F.encodePtpString(filename), F.encodePtpString('20261225T120000'), F.encodePtpString('20261225T120000'), F.encodePtpString(''),
  ]);
}

class FakeCamera {
  constructor(opts = {}) {
    this.name = opts.name || 'Nikon Z6III';
    this.serial = opts.serial || `SN${Math.floor(Math.random() * 1e8)}`;
    this.guid = F.randomGuid();
    this.pin = opts.pin || '1234'; // 仅用于界面提示，协议中 PIN 不经网络传输
    this.pairedGuids = new Set(opts.pairedGuids || []);
    this.pairingMode = opts.pairingMode !== false; // 默认处于配对界面，接受新 GUID
    this.pendingGuid = null;
    this.port = 0;
    this.objects = new Map(); // handle -> {handle, filename, data, readyAt, unlocked}
    this.queue = [];          // 自动发送队列（handle）
    this.nextHandle = 1;
    this.eventQueue = [];     // 待 0x90C7 轮询取走的事件
    this.eventSockets = new Map(); // connId -> socket
    this.nextTransferWaiters = [];
    this.failDownloadAfterBytes = null; // 0x101B 累计读取达到该字节数后断开连接（模拟下载中断）
    this._servedForInterrupt = 0;
    this.nextTransferTimeoutMs = opts.nextTransferTimeoutMs ?? 5000; // 0x9010 队列空时的阻塞时间
    this.requeueOnDisconnect = opts.requeueOnDisconnect !== false; // 断线时把未下完的队首对象放回队列（测试续传用）
    this.server = null;
    this.sockets = new Set();
    this.stats = { initRequests: 0, commands: 0, eventPolls: 0, nextTransfers: 0, partialReads: 0, downloads: 0 };
    this._downloadInProgress = null; // {handle, offset}
    this.online = true;
  }

  addObject(filename, size, { readyAfterMs = 0, data = null, queued = true, format } = {}) {
    const handle = this.nextHandle++;
    const buf = data || jpegBytes(`${this.serial}:${handle}`, size);
    this.objects.set(handle, { handle, filename, data: buf, readyAt: Date.now() + readyAfterMs, unlocked: false, format });
    if (queued) {
      this.queue.push(handle);
      this.stats.downloads++;
      this._wakeNextTransfer();
    }
    return handle;
  }

  /** 推 ObjectAdded 事件（可延迟）：同时走事件通道与 0x90C7 轮询（客户端按 handle 去重） */
  emitObjectAdded(handle, delayMs = 0) {
    this._scheduleEvent(PTP.ObjectAdded, [handle], delayMs);
  }

  emitEvent(eventCode, params = [], delayMs = 0) {
    this._scheduleEvent(eventCode, params, delayMs);
  }

  _scheduleEvent(eventCode, params, delayMs) {
    const ev = { eventCode, params, at: Date.now() + delayMs, sentToSocket: false };
    this.eventQueue.push(ev);
    const timer = setTimeout(() => {
      ev.sentToSocket = true;
      this._pushEventToSockets(eventCode, params);
    }, Math.max(0, delayMs));
    timer.unref?.();
  }

  _pushEventToSockets(code, params) {
    for (const sock of this.eventSockets.values()) {
      if (sock.destroyed) continue;
      try { sock.write(F.encodeEvent(code, 0, params)); } catch { /* ignore */ }
    }
  }

  _takeDueEvents() {
    const now = Date.now();
    const ready = this.eventQueue.filter((e) => e.at <= now);
    if (ready.length) this.eventQueue = this.eventQueue.filter((e) => e.at > now);
    return ready;
  }

  _wakeNextTransfer() {
    while (this.nextTransferWaiters.length && this.queue.length) {
      const w = this.nextTransferWaiters.shift();
      w();
    }
  }

  async start(port = 0, host = '127.0.0.1') {
    this.server = net.createServer((sock) => this._onConn(sock));
    await new Promise((res, rej) => {
      this.server.once('error', rej);
      this.server.listen(port, host, () => { this.port = this.server.address().port; res(); });
    });
    return this.port;
  }

  async stop() {
    for (const s of this.sockets) s.destroy();
    this.sockets.clear();
    this.eventSockets.clear();
    this.nextTransferWaiters.length = 0;
    await new Promise((res) => this.server?.close(() => res()));
  }

  /** 模拟断线：杀掉所有连接（相机仍在线，客户端可重连） */
  dropConnections() {
    for (const s of this.sockets) s.destroy();
    this.sockets.clear();
    this.eventSockets.clear();
    this.nextTransferWaiters.length = 0;
  }

  _onConn(sock) {
    this.sockets.add(sock);
    sock.on('error', () => { /* 对端 RST 忽略 */ });
    sock.on('close', () => {
      this.sockets.delete(sock);
      for (const [k, v] of this.eventSockets) if (v === sock) this.eventSockets.delete(k);
      // 断线时把未下完的队首对象放回队列，便于续传测试
      if (this.requeueOnDisconnect && this._downloadInProgress) {
        const { handle, offset } = this._downloadInProgress;
        const obj = this.objects.get(handle);
        if (obj && offset < obj.data.length) {
          obj.unlocked = false;
          if (!this.queue.includes(handle)) this.queue.unshift(handle);
          this._downloadInProgress = null;
          this._servedForInterrupt = 0;
        }
      }
    });
    sock.setNoDelay(true);
    let buf = Buffer.alloc(0);
    const st = { sock, connId: 0, role: null, sessionOpen: false, pendingTransfers: new Set() };

    sock.on('data', (chunk) => {
      buf = Buffer.concat([buf, chunk]);
      for (;;) {
        let p;
        try { p = F.tryParsePacket(buf); } catch { sock.destroy(); return; }
        if (!p) break;
        buf = buf.subarray(p.length);
        try { this._onPacket(st, p); } catch { sock.destroy(); }
      }
    });
  }

  _onPacket(st, p) {
    const { sock } = st;
    const send = (b) => { if (!sock.destroyed) sock.write(b); };

    if (p.type === PTPIP.InitCommandRequest) {
      this.stats.initRequests++;
      const r = F.decodeInitCommandRequest(p.payload);
      const hex = r.guid.toString('hex');
      const known = this.pairedGuids.has(hex);
      if (known) {
        st.connId = Math.floor(Math.random() * 0x7fffffff) + 1;
        send(F.encodeInitCommandAck(st.connId, this.guid, this.name));
      } else if (this.pairingMode) {
        this.pendingGuid = hex;
        st.connId = Math.floor(Math.random() * 0x7fffffff) + 1;
        send(F.encodeInitCommandAck(st.connId, this.guid, this.name));
      } else {
        send(F.encodeInitFail(0x00000001)); // 需要配对（相机不在配对界面）
      }
      return;
    }
    if (p.type === PTPIP.InitEventRequest) {
      const r = F.decodeInitEventRequest(p.payload);
      st.role = 'evt';
      st.connId = r.connectionNumber;
      this.eventSockets.set(r.connectionNumber, sock);
      send(F.encodeInitEventAck());
      return;
    }
    if (p.type === PTPIP.ProbeRequest) {
      send(F.encodeProbeResponse());
      return;
    }
    if (p.type === PTPIP.OperationRequest) {
      this.stats.commands++;
      this._handleOperation(st, F.decodeOperationRequest(p.payload));
    }
  }

  _handleOperation(st, req) {
    const { sock } = st;
    const tx = req.transactionId;
    const send = (b) => { if (!sock.destroyed) sock.write(b); };
    const resp = (code, params = []) => send(F.encodeOperationResponse(code, tx, params));
    const sendData = (data) => {
      send(F.encodeStartData(data.length, tx));
      send(F.encodeData(data, tx));
      send(F.encodeEndData(tx));
    };

    switch (req.opcode) {
      case PTP.OpenSession:
        st.sessionOpen = true;
        resp(PTP.OK);
        return;
      case PTP.CloseSession:
        resp(PTP.OK);
        return;
      case PTP.GetDeviceInfo: {
        const data = Buffer.concat([
          F.u16(100), F.encodePtpString('Nikon'), F.encodePtpString(this.name), F.encodePtpString(this.serial),
        ]);
        sendData(data);
        resp(PTP.OK);
        return;
      }
      case PTP.PairRequest: { // 0x952B：相机屏幕显示 PIN
        if (!this.pendingGuid) { resp(PTP.GeneralError); return; }
        // 实测 0x952B 返回 8 字节信息块（PIN 不在网络上传输，仅供界面显示）
        sendData(Buffer.from([0x04, 0x00, 0x00, 0x00, 0x06, 0x02, 0x01, 0x00]));
        resp(PTP.OK);
        return;
      }
      case PTP.PairConfirm: { // 0x935A(0x2001)：相机记住 GUID
        if (!this.pendingGuid || req.params[0] !== PTP.OK) { resp(PTP.ParameterNotSupported); return; }
        this.pairedGuids.add(this.pendingGuid);
        this.pendingGuid = null;
        resp(PTP.OK);
        return;
      }
      case PTP.GetObjectHandles: {
        const handles = [...this.objects.keys()].sort((a, b) => a - b);
        const data = Buffer.concat([F.u32(handles.length), ...handles.map((h) => F.u32(h))]);
        sendData(data);
        resp(PTP.OK);
        return;
      }
      case PTP.GetObjectInfo: {
        const obj = this.objects.get(req.params[0]);
        if (!obj) { resp(PTP.InvalidObjectHandle); return; }
        if (!obj.unlocked) { resp(PTP.AccessDenied); return; } // 未进入自动发送队列/未解锁：0x200F
        if (Date.now() < obj.readyAt) { resp(PTP.InvalidObjectHandle); return; } // 对象未就绪
        sendData(encodeObjectInfo({ filename: obj.filename, size: obj.data.length, format: obj.format ?? 0x3801 }));
        resp(PTP.OK);
        return;
      }
      case PTP.GetObject: {
        const obj = this.objects.get(req.params[0]);
        if (!obj) { resp(PTP.InvalidObjectHandle); return; }
        if (!obj.unlocked) { resp(PTP.AccessDenied); return; }
        if (Date.now() < obj.readyAt) { resp(PTP.InvalidObjectHandle); return; }
        sendData(obj.data);
        resp(PTP.OK);
        return;
      }
      case PTP.GetPartialObject: { // 0x101B [handle, offset, size]
        const [handle, offset, size] = req.params;
        const obj = this.objects.get(handle);
        if (!obj) { resp(PTP.InvalidObjectHandle); return; }
        if (!obj.unlocked) { resp(PTP.AccessDenied); return; }
        if (Date.now() < obj.readyAt) { resp(PTP.InvalidObjectHandle); return; }
        if (this.failDownloadAfterBytes != null && this._servedForInterrupt >= this.failDownloadAfterBytes) {
          // 已到中断阈值：后续请求直接断开连接（模拟下载中断）
          sock.destroy();
          return;
        }
        this.stats.partialReads++;
        let len = Math.min(size >>> 0, Math.max(0, obj.data.length - offset));
        if (this.failDownloadAfterBytes != null) {
          const remain = Math.max(0, this.failDownloadAfterBytes - this._servedForInterrupt);
          if (remain < len) len = remain;
        }
        const chunk = obj.data.subarray(offset, offset + len);
        sendData(chunk);
        this._servedForInterrupt += len;
        this._downloadInProgress = { handle, offset: offset + len };
        if (offset + len >= obj.data.length) this._downloadInProgress = null;
        if (this.failDownloadAfterBytes != null && this._servedForInterrupt >= this.failDownloadAfterBytes && offset + len < obj.data.length) {
          resp(PTP.OK);
          setTimeout(() => sock.destroy(), 20); // 模拟下载中断
          return;
        }
        resp(PTP.OK);
        return;
      }
      case PTP.NextTransfer: { // 0x9010(0x2001)：取自动发送队列
        if (req.params[0] !== PTP.OK) { resp(PTP.ParameterNotSupported); return; }
        this.stats.nextTransfers++;
        const take = () => {
          if (!this.queue.length) return false;
          const handle = this.queue.shift();
          const obj = this.objects.get(handle);
          if (!obj) return false;
          obj.unlocked = true;
          const rel = `DCIM/100NMP/${obj.filename}`;
          const pathUnits = Buffer.from(rel + '\0', 'utf16le');
          const pathLen = pathUnits.length / 2;
          const record = Buffer.concat([
            Buffer.from([2]), F.u32(handle), Buffer.from([pathLen]), pathUnits, F.u32(obj.data.length),
            F.encodePtpString('20261225T120000'), F.encodePtpString('20261225T120000'), F.encodePtpString(''),
          ]);
          sendData(record);
          resp(PTP.OK);
          return true;
        };
        if (take()) return;
        // 队列为空：等待入队（阻塞），超时返回 DeviceBusy
        let done = false;
        const waiter = () => {
          if (done) return;
          done = true;
          clearTimeout(timer);
          if (!take()) resp(PTP.DeviceBusy);
        };
        const timer = setTimeout(() => {
          const i = this.nextTransferWaiters.indexOf(waiter);
          if (i >= 0) this.nextTransferWaiters.splice(i, 1);
          if (!done) { done = true; resp(PTP.DeviceBusy); }
        }, this.nextTransferTimeoutMs);
        timer.unref?.();
        this.nextTransferWaiters.push(waiter);
        return;
      }
      case PTP.GetEvent: { // 0x90C7
        this.stats.eventPolls++;
        const due = this._takeDueEvents();
        const parts = [F.u16(due.length)];
        for (const e of due) {
          parts.push(F.u16(e.eventCode), F.u32(e.params[0] ?? 0));
        }
        sendData(Buffer.concat(parts));
        resp(PTP.OK);
        return;
      }
      case PTP.GetStorageIDs:
        sendData(Buffer.concat([F.u32(1), F.u32(0x00010001)]));
        resp(PTP.OK);
        return;
      default:
        resp(PTP.OperationNotSupported);
    }
  }
}

module.exports = { FakeCamera, jpegBytes, encodeObjectInfo };
