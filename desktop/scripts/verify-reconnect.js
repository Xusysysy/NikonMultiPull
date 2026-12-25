'use strict';
/** 用已保存 GUID 重连 → OpenSession → GetObjectHandles/GetObjectInfo 原始解析验证
 *  用法：node scripts/verify-reconnect.js [host] [port]
 */
const net = require('node:net');
const fs = require('node:fs');
const path = require('node:path');

const HOST = process.argv[2] || '10.234.123.133';
const PORT = Number(process.argv[3] || 15740);
const GUID_FILE = path.join(__dirname, '..', '.pair-guid');

const le32 = (v) => { const b = Buffer.alloc(4); b.writeUInt32LE(v >>> 0, 0); return b; };
const ptpStr = (s) => {
  const chars = [...s];
  const b = Buffer.alloc(1 + (chars.length + 1) * 2);
  b[0] = chars.length + 1;
  let o = 1;
  for (const c of chars) { b.writeUInt16LE(c.codePointAt(0), o); o += 2; }
  return b;
};
const wrap = (type, payload) => Buffer.concat([le32(payload.length + 8), le32(type), payload]);
const hex = (b, n = 256) => Buffer.from(b).toString('hex').slice(0, n);

class Frames {
  constructor(sock) {
    this.buf = Buffer.alloc(0); this.q = []; this.pending = null; this.closed = false;
    sock.on('data', (c) => { this.buf = Buffer.concat([this.buf, c]); this._pump(); });
    sock.on('close', () => { this.closed = true; this._fail(new Error('closed')); });
    sock.on('error', (e) => this._fail(e));
  }
  _pump() {
    for (;;) {
      if (this.buf.length < 8) break;
      const len = this.buf.readUInt32LE(0);
      if (len < 8 || len > 32 * 1024 * 1024) { this._fail(new Error('bad len ' + len)); return; }
      if (this.buf.length < len) break;
      const type = this.buf.readUInt32LE(4);
      this.q.push({ type, payload: this.buf.subarray(8, len) });
      this.buf = this.buf.subarray(len);
    }
    this._drain();
  }
  _drain() { if (this.pending && this.q.length) { const p = this.pending; this.pending = null; p.resolve(this.q.shift()); } }
  _fail(e) { this.error = e; if (this.pending) { const p = this.pending; this.pending = null; p.reject(e); } }
  next(timeoutMs = 8000) {
    if (this.q.length) return Promise.resolve(this.q.shift());
    if (this.closed) return Promise.reject(this.error || new Error('closed'));
    return new Promise((resolve, reject) => {
      const t = setTimeout(() => { if (this.pending) { this.pending = null; reject(new Error('recv timeout')); } }, timeoutMs);
      this.pending = { resolve: (f) => { clearTimeout(t); resolve(f); }, reject: (e) => { clearTimeout(t); reject(e); } };
    });
  }
}
function connect(host, port) {
  return new Promise((resolve, reject) => {
    const s = net.createConnection({ host, port }); s.setNoDelay(true);
    s.once('connect', () => resolve(s)); s.once('error', reject);
    setTimeout(() => { s.destroy(); reject(new Error('connect timeout')); }, 4000);
  });
}

(async () => {
  const guid = Buffer.from(fs.readFileSync(GUID_FILE, 'utf8').trim(), 'hex');
  const cmdSock = await connect(HOST, PORT);
  const cmd = new Frames(cmdSock);
  cmdSock.write(wrap(1, Buffer.concat([guid, ptpStr('NikonMultiPull'), le32(1), le32(0)])));
  const ack = await cmd.next(5000);
  if (ack.type !== 2) { console.log('init 失败 type', ack.type, hex(ack.payload)); process.exit(1); }
  const conn = ack.payload.readUInt32LE(0);
  console.log('InitCommandAck conn=' + conn + '（已保存 GUID 直接通过，无需配对）');

  const evtSock = await connect(HOST, PORT);
  const evt = new Frames(evtSock);
  evtSock.write(wrap(3, le32(conn)));
  const eack = await evt.next(3000);
  console.log('InitEventAck type=' + eack.type);

  let tx = 1;
  async function op(opcode, params = [], timeoutMs = 8000) {
    const myTx = tx++;
    cmdSock.write(wrap(6, Buffer.concat([le32(0), Buffer.from([opcode & 0xff, (opcode >> 8) & 0xff]), le32(myTx), ...params.map(le32)])));
    let data = Buffer.alloc(0);
    let startTotal = -1;
    for (;;) {
      const f = await cmd.next(timeoutMs);
      if (f.type === 9) { // StartData: 本固件布局 tx(u32) + total(u32) + 0(u32)
        const a = f.payload.readUInt32LE(0), b = f.payload.readUInt32LE(4);
        // 兼容两种布局：标准 total+tx 与本机 tx+total
        if (a === myTx && b <= 64 * 1024 * 1024) { startTotal = b; }
        else { startTotal = a; }
        console.log(`  StartData raw=${hex(f.payload)} → total=${startTotal}`);
      } else if (f.type === 10) { // Data
        data = Buffer.concat([data, f.payload.subarray(4)]);
      } else if (f.type === 12) { // EndData: payload = tx(4) + data（本机把数据放在 EndData 里）
        const t = f.payload.readUInt32LE(0);
        if (t === myTx) data = Buffer.concat([data, f.payload.subarray(4)]);
        console.log(`  EndData tx=${t} payload=${f.payload.length} 累计=${data.length}`);
      } else if (f.type === 7) {
        const code = f.payload.readUInt16LE(0), rtx = f.payload.readUInt32LE(2);
        if (rtx !== myTx) continue;
        const paramsOut = [];
        for (let o = 6; o + 4 <= f.payload.length; o += 4) paramsOut.push(f.payload.readUInt32LE(o));
        return { code, params: paramsOut, data, startTotal };
      } else {
        console.log(`  忽略帧 type=${f.type} hex=${hex(f.payload, 80)}`);
      }
    }
  }

  let r = await op(0x1002, [1]);
  console.log('OpenSession code=0x' + r.code.toString(16));
  r = await op(0x1007, [0xffffffff, 0, 0]);
  console.log('GetObjectHandles code=0x' + r.code.toString(16) + ' data=' + r.data.length + 'B head=' + hex(r.data, 64));
  // 尝试两种解析：带 count 前缀 / 纯句柄数组
  const handles = [];
  const n = r.data.length >= 4 ? r.data.readUInt32LE(0) : 0;
  if (n > 0 && 4 + n * 4 === r.data.length) {
    for (let i = 0; i < n; i++) handles.push(r.data.readUInt32LE(4 + i * 4));
    console.log('解析：count(' + n + ') + 句柄数组');
  } else {
    for (let o = 0; o + 4 <= r.data.length; o += 4) handles.push(r.data.readUInt32LE(o));
    console.log('解析：纯句柄数组');
  }
  console.log('句柄数量:', handles.length, '前 8 个:', handles.slice(0, 8).map((h) => '0x' + h.toString(16)));
  const h0 = handles[0];
  r = await op(0x1008, [h0]);
  console.log('GetObjectInfo(0x' + h0.toString(16) + ') code=0x' + r.code.toString(16) + ' data=' + r.data.length + 'B');
  console.log('  hex=' + hex(r.data, 220));
  if (r.code === 0x2001 && r.data.length >= 54) {
    const d = r.data;
    const size = d.readUInt32LE(8);
    let off = 52;
    const cnt = d[off]; off += 1;
    let name = '';
    for (let i = 0; i < cnt - 1; i++) { name += String.fromCharCode(d.readUInt16LE(off)); off += 2; }
    console.log(`  filename=${JSON.stringify(name)} size=${size}`);
  }

  // GetEvent 0x90C7 轮询
  r = await op(0x90c7, [], 5000);
  console.log('GetEvent code=0x' + r.code.toString(16) + ' data=' + r.data.length + 'B hex=' + hex(r.data, 120));

  cmdSock.destroy(); evtSock.destroy();
  setTimeout(() => process.exit(0), 200);
})().catch((e) => { console.error('ERR', e.message); process.exit(1); });
