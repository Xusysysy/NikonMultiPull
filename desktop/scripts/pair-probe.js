'use strict';
/**
 * 真机配对探针（Z6III 等 LE PTP/IP 实现）：
 *   1) InitCommandRequest（LE，持久化 GUID）→ InitCommandAck
 *   2) InitEventRequest（事件通道）→ InitEventAck
 *   3) OpenSession → OK
 *   4) 0x952B 请求配对 → 相机屏幕显示 PIN，响应数据携带同一 PIN（u32 位数 + 每数字 1 字节）
 *   5) 0x935A (param 0x2001) 确认配对 → 相机记住该 GUID
 *
 * 用法：node scripts/pair-probe.js [host] [port]
 */
const net = require('node:net');
const crypto = require('node:crypto');
const fs = require('node:fs');
const path = require('node:path');

const HOST = process.argv[2] || process.env.NMP_HOST || '10.234.123.133';
const PORT = Number(process.argv[3] || process.env.NMP_PORT || 15740);
const GUID_FILE = path.join(__dirname, '..', '.pair-guid');

function le32(v) { const b = Buffer.alloc(4); b.writeUInt32LE(v >>> 0, 0); return b; }
function ptpStr(s) {
  const chars = [...s];
  const b = Buffer.alloc(1 + (chars.length + 1) * 2);
  b[0] = chars.length + 1;
  let o = 1;
  for (const c of chars) { b.writeUInt16LE(c.codePointAt(0), o); o += 2; }
  return b;
}
function wrap(type, payload) { return Buffer.concat([le32(payload.length + 8), le32(type), payload]); }
function hex(b, n = 200) { return Buffer.from(b).toString('hex').slice(0, n); }

function loadGuid() {
  try {
    const h = fs.readFileSync(GUID_FILE, 'utf8').trim();
    if (h.length === 32) return Buffer.from(h, 'hex');
  } catch { /* 首次 */ }
  const g = Buffer.alloc(16);
  g[0] = 0x4e; g[1] = 0x4d; g[2] = 0x50; g[3] = 0x01;
  crypto.randomBytes(12).copy(g, 4);
  fs.writeFileSync(GUID_FILE, g.toString('hex'));
  return g;
}

/** 累积读取 LE 帧：{type, payload} */
class FrameStream {
  constructor(sock) {
    this.sock = sock;
    this.buf = Buffer.alloc(0);
    this.q = [];
    this.pending = null;
    this.closed = false;
    sock.on('data', (c) => { this.buf = Buffer.concat([this.buf, c]); this._pump(); });
    sock.on('close', () => { this.closed = true; this._fail(new Error('对端关闭连接')); });
    sock.on('error', (e) => this._fail(e));
  }
  _pump() {
    for (;;) {
      if (this.buf.length < 8) break;
      const len = this.buf.readUInt32LE(0);
      const type = this.buf.readUInt32LE(4);
      if (len < 8 || len > 16 * 1024 * 1024) { this._fail(new Error('非法帧长度 ' + len)); return; }
      if (this.buf.length < len) break;
      const payload = this.buf.subarray(8, len);
      this.buf = this.buf.subarray(len);
      this.q.push({ type, payload });
    }
    this._drain();
  }
  _drain() {
    if (this.pending && this.q.length) {
      const p = this.pending; this.pending = null;
      p.resolve(this.q.shift());
    }
  }
  _fail(e) {
    this.error = e;
    if (this.pending) { const p = this.pending; this.pending = null; p.reject(e); }
  }
  next(timeoutMs = 5000) {
    if (this.q.length) return Promise.resolve(this.q.shift());
    if (this.closed) return Promise.reject(this.error || new Error('closed'));
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => { if (this.pending) { this.pending = null; reject(new Error('读取超时')); } }, timeoutMs);
      this.pending = {
        resolve: (f) => { clearTimeout(timer); resolve(f); },
        reject: (e) => { clearTimeout(timer); reject(e); },
      };
    });
  }
}

function connectRaw(host, port) {
  return new Promise((resolve, reject) => {
    const s = net.createConnection({ host, port });
    s.setNoDelay(true);
    const t = setTimeout(() => { s.destroy(); reject(new Error('连接超时')); }, 4000);
    s.once('connect', () => { clearTimeout(t); resolve(s); });
    s.once('error', (e) => { clearTimeout(t); reject(e); });
  });
}

class PtpClient {
  constructor(cmdSock, evtSock) {
    this.cmdSock = cmdSock;
    this.evtSock = evtSock;
    this.cmd = new FrameStream(cmdSock);
    this.evt = new FrameStream(evtSock);
    this.tx = 1;
  }
  static async open(host, port, guid) {
    const cmdSock = await connectRaw(host, port);
    const cmd = new FrameStream(cmdSock);
    // InitCommandRequest（LE）
    const name = 'NikonMultiPull';
    const pl = Buffer.concat([guid, ptpStr(name), le32(1), le32(0)]);
    cmdSock.write(wrap(1, pl));
    const f = await cmd.next(5000);
    console.log(`[init] 收到 type=${f.type} len=${f.payload.length} hex=${hex(f.payload)}`);
    if (f.type === 5) {
      const reason = f.payload.readUInt32LE(0);
      throw new Error(`InitFail reason=0x${reason.toString(16)}（相机拒绝握手：可能还在等待配对确认/已关闭向导）`);
    }
    if (f.type !== 2) throw new Error(`握手收到意外帧 type=${f.type}`);
    const conn = f.payload.readUInt32LE(0);
    const camGuid = f.payload.subarray(4, 20);
    // 设备名按 UTF-16LE 尽量解析（此固件的 Ack 不带长度前缀）
    let camName = '';
    const rest = f.payload.subarray(20);
    for (let i = 0; i + 1 < rest.length; i += 2) {
      const c = rest.readUInt16LE(i);
      if (c === 0) break;
      camName += String.fromCharCode(c);
    }
    console.log(`[init] InitCommandAck conn=${conn} camGuid=${camGuid.toString('hex')} camName=${JSON.stringify(camName)}`);
    // 事件通道
    const evtSock = await connectRaw(host, port);
    const evt = new FrameStream(evtSock);
    evtSock.write(wrap(3, le32(conn)));
    const ef = await evt.next(3000);
    console.log(`[evt] InitEventAck type=${ef.type} len=${ef.payload.length} hex=${hex(ef.payload)}`);
    void cmd;
    return new PtpClient(cmdSock, evtSock);
  }

  /** 发送 OperationRequest 并收集响应（含数据阶段） */
  async op(opcode, params = [], timeoutMs = 6000) {
    const tx = this.tx++;
    const payload = Buffer.concat([le32(0), Buffer.from([opcode & 0xff, (opcode >> 8) & 0xff]), le32(tx), ...params.map(le32)]);
    console.log(`[op] 发送 opcode=0x${opcode.toString(16)} tx=${tx} params=${JSON.stringify(params)}`);
    this.cmdSock.write(wrap(6, payload));
    let data = Buffer.alloc(0);
    let startTotal = -1;
    for (;;) {
      const f = await this.cmd.next(timeoutMs);
      if (f.type === 9) { // StartData
        startTotal = f.payload.readUInt32LE(0);
        console.log(`[op]   StartData total=${startTotal} tx=${f.payload.readUInt32LE(4)}`);
        data = Buffer.alloc(0);
      } else if (f.type === 10) { // Data
        data = Buffer.concat([data, f.payload.subarray(4)]);
      } else if (f.type === 12) { // EndData
        console.log(`[op]   EndData tx=${f.payload.readUInt32LE(0)} 累计数据 ${data.length}B`);
      } else if (f.type === 7) { // OperationResponse
        const code = f.payload.readUInt16LE(0);
        const rtx = f.payload.readUInt32LE(2);
        const rparams = [];
        for (let o = 6; o + 4 <= f.payload.length; o += 4) rparams.push(f.payload.readUInt32LE(o));
        console.log(`[op]   OperationResponse code=0x${code.toString(16)} tx=${rtx} params=${JSON.stringify(rparams)}`);
        if (rtx !== tx) continue; // 旧事务，忽略
        return { code, params: rparams, data, startTotal };
      } else if (f.type === 8) { // Event（走命令通道的情况，兜底打印）
        console.log(`[op]   事件(命令通道) hex=${hex(f.payload)}`);
      } else {
        console.log(`[op]   未知帧 type=${f.type} hex=${hex(f.payload)}`);
      }
    }
  }
}

(async () => {
  console.log(`目标 ${HOST}:${PORT}`);
  const guid = loadGuid();
  console.log(`使用持久化 GUID: ${guid.toString('hex')}`);
  let client;
  try {
    client = await PtpClient.open(HOST, PORT, guid);
  } catch (e) {
    console.error(`[fail] 握手失败: ${e.message}`);
    process.exit(1);
  }
  try {
    // 1) OpenSession
    const open = await client.op(0x1002, [1]);
    if (open.code !== 0x2001) throw new Error(`OpenSession 失败 0x${open.code.toString(16)}`);
    // 2) GetDeviceInfo（确认会话）
    const dev = await client.op(0x1001, []);
    console.log(`[dev] GetDeviceInfo code=0x${dev.code.toString(16)} data=${dev.data.length}B 头=${hex(dev.data, 80)}`);
    // 3) 0x952B 请求配对 → 相机显示 PIN，响应携带 PIN
    console.log('\n=== 请求配对：0x952B（相机屏幕应显示 PIN）===');
    const pair = await client.op(0x952b, [], 15000);
    console.log(`[pair] 0x952B code=0x${pair.code.toString(16)} data=${pair.data.length}B hex=${hex(pair.data, 64)}`);
    if (pair.code === 0x2001 || pair.data.length >= 4) {
      // 解析 PIN：u32 位数 + 每数字 1 字节
      const n = pair.data.length >= 4 ? pair.data.readUInt32LE(0) : 0;
      let pin = '';
      if (n > 0 && n <= 32 && pair.data.length >= 4 + n) {
        for (let i = 0; i < n; i++) pin += String(pair.data[4 + i]);
        console.log(`>>> 相机屏幕显示的 PIN 应为: ${pin}（请核对相机屏幕）`);
      } else {
        console.log('>>> 未能按“u32 位数 + 数字字节”解析，原始数据见上（请把相机屏幕上的 PIN 告诉我们）');
      }
      // 4) 0x935A 确认配对
      console.log('\n=== 确认配对：0x935A 参数 0x2001 ===');
      const confirm = await client.op(0x935a, [0x2001], 10000);
      console.log(`[pair] 0x935A code=0x${confirm.code.toString(16)} params=${JSON.stringify(confirm.params)} data=${confirm.data.length}B`);
      if (confirm.code === 0x2001) {
        console.log(`>>> 配对成功！相机已记住 GUID=${guid.toString('hex')}（下次直接带此 GUID 连接即可，无需再配对）`);
      } else {
        console.log(`>>> 0x935A 返回 0x${confirm.code.toString(16)}，配对未完成`);
      }
    } else {
      console.log(`>>> 0x952B 返回 0x${pair.code.toString(16)}，无法开始配对`);
    }
  } catch (e) {
    console.error(`[fail] ${e.message}`);
  } finally {
    client?.cmdSock.destroy();
    client?.evtSock.destroy();
    setTimeout(() => process.exit(0), 300);
  }
})();
