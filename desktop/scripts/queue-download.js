'use strict';
/**
 * 真机下载验证（Connect to PC + Auto send 模式）：
 *   InitCommand → InitEvent → OpenSession
 *   → 0x9010(0x2001) NEXT_TRANSFER（取自动发送队列里的文件，阻塞直到有文件入队）
 *   → GetObjectInfo(handle)
 *   → 0x101B GetPartialObject(handle, offset, size) 分块下载
 * 用法：node scripts/queue-download.js [host] [port] [outDir] [timeoutSec]
 */
const net = require('node:net');
const fs = require('node:fs');
const path = require('node:path');

const HOST = process.argv[2] || '10.234.123.133';
const PORT = Number(process.argv[3] || 15740);
const OUT_DIR = process.argv[4] || path.join(__dirname, '..', 'out-real');
const WAIT_SEC = Number(process.argv[5] || 60);
const GUID_FILE = path.join(__dirname, '..', '.pair-guid');

const le32 = (v) => { const b = Buffer.alloc(4); b.writeUInt32LE(v >>> 0, 0); return b; };
const wrap = (t, p) => Buffer.concat([le32(p.length + 8), le32(t), p]);
const hex = (b, n = 160) => Buffer.from(b).toString('hex').slice(0, n);

class Frames {
  constructor(sock) {
    this.sock = sock; this.buf = Buffer.alloc(0); this.q = []; this.pending = null; this.closed = false;
    sock.on('data', (c) => { this.buf = Buffer.concat([this.buf, c]); this._pump(); });
    sock.on('close', () => { this.closed = true; this._fail(new Error('closed')); });
    sock.on('error', (e) => this._fail(e));
  }
  _pump() {
    for (;;) {
      if (this.buf.length < 8) break;
      const len = this.buf.readUInt32LE(0);
      if (len < 8 || len > 64 * 1024 * 1024) { this._fail(new Error('bad frame length ' + len)); return; }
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
      const t = setTimeout(() => { if (this.pending) { this.pending = null; reject(new Error('读取超时')); } }, timeoutMs);
      this.pending = { resolve: (f) => { clearTimeout(t); resolve(f); }, reject: (e) => { clearTimeout(t); reject(e); } };
    });
  }
}
function connectRaw(host, port) {
  return new Promise((resolve, reject) => {
    const s = net.createConnection({ host, port }); s.setNoDelay(true);
    s.once('connect', () => resolve(s)); s.once('error', reject);
    setTimeout(() => { s.destroy(); reject(new Error('连接超时')); }, 4000);
  });
}

(async () => {
  const guid = Buffer.from(fs.readFileSync(GUID_FILE, 'utf8').trim(), 'hex');
  console.log(`目标 ${HOST}:${PORT} GUID=${guid.toString('hex')}`);
  const cs = await connectRaw(HOST, PORT);
  const cmd = new Frames(cs);
  // InitCommandRequest：GUID(16) + UTF-16LE name + NUL + u32 0x00010000
  const nameBytes = Buffer.concat([Buffer.from('NikonMultiPull', 'utf16le'), Buffer.from([0, 0])]);
  cs.write(wrap(1, Buffer.concat([guid, nameBytes, le32(0x00010000)])));
  const ack = await cmd.next(5000);
  if (ack.type !== 2) { console.log('Init 失败 type=' + ack.type, ack.payload.toString('hex')); process.exit(1); }
  const conn = ack.payload.readUInt32LE(0);
  let camName = '';
  for (let o = 20; o + 1 < ack.payload.length - 4; o += 2) { const c = ack.payload.readUInt16LE(o); if (!c) break; camName += String.fromCharCode(c); }
  console.log(`InitCommandAck conn=${conn} camera=${JSON.stringify(camName)}`);

  // 事件通道 + 读循环（应答 PROBE_REQ，打印 EVENT）
  const es = await connectRaw(HOST, PORT);
  const evt = new Frames(es);
  es.write(wrap(3, le32(conn)));
  const eack = await evt.next(3000);
  console.log('InitEventAck type=' + eack.type);
  (async () => {
    for (;;) {
      try {
        const f = await evt.next(600000);
        if (f.type === 13) { // PROBE_REQ → PROBE_RESP
          es.write(wrap(14, Buffer.alloc(0)));
        } else if (f.type === 8) {
          const code = f.payload.readUInt16LE(0);
          console.log(`[event] code=0x${code.toString(16)} hex=${hex(f.payload, 60)}`);
        } else if (f.type !== 4) {
          console.log(`[evt] type=${f.type} len=${f.payload.length}`);
        }
      } catch { break; }
    }
  })();

  let tx = 1;
  async function op(opcode, params = [], timeoutMs = 8000, onFrame) {
    const my = tx++;
    cs.write(wrap(6, Buffer.concat([le32(0), Buffer.from([opcode & 0xff, (opcode >> 8) & 0xff]), le32(my), ...params.map(le32)])));
    let data = Buffer.alloc(0);
    let startTotal = -1;
    for (;;) {
      const f = await cmd.next(timeoutMs);
      if (f.type === 9) {
        if (f.payload.length >= 12 && f.payload.readUInt32LE(8) === 0) startTotal = f.payload.readUInt32LE(4);
        if (f.payload.length >= 8 && f.payload.readUInt32LE(0) !== my) { /* 旧帧 */ }
        continue;
      }
      if (f.type === 10 || f.type === 12) {
        const t = f.payload.readUInt32LE(0);
        if (t === my) data = Buffer.concat([data, f.payload.subarray(4)]);
        onFrame?.(f, data.length);
        continue;
      }
      if (f.type === 7) {
        const code = f.payload.readUInt16LE(0), rtx = f.payload.readUInt32LE(2);
        if (rtx !== my) continue;
        return { code, data, startTotal };
      }
      if (f.type === 8) { /* 命令通道上的事件，忽略 */ continue; }
      console.log('  [cmd] 其他帧 type=' + f.type + ' hex=' + hex(f.payload, 60));
    }
  }

  let r = await op(0x1002, [1]);
  if (r.code !== 0x2001) throw new Error('OpenSession 失败 0x' + r.code.toString(16));
  console.log('OpenSession OK');

  console.log(`\n等待自动发送队列（0x9010 参数 0x2001，最长 ${WAIT_SEC}s）… 请确认相机已开启“自动发送”并用相机快门拍了一张`);
  r = await op(0x9010, [0x2001], WAIT_SEC * 1000);
  console.log(`0x9010 code=0x${r.code.toString(16)} data=${r.data.length}B hex=${hex(r.data, 200)}`);
  if (r.code !== 0x2001 || r.data.length < 10) {
    console.log('未取到队列项');
    await op(0x1003, []).catch(() => {});
    cs.destroy(); es.destroy();
    return;
  }
  const d = r.data;
  const flag = d[0];
  const handle = d.readUInt32LE(1);
  const pathLen = d[5];
  const relPath = d.subarray(6, 6 + pathLen * 2).toString('utf16le').replace(/\0+$/, '');
  const sizeOff = 6 + pathLen * 2;
  const size = d.readUInt32LE(sizeOff);
  console.log(`队列项: flag=${flag} handle=0x${handle.toString(16)} path=${JSON.stringify(relPath)} size=${size}`);

  r = await op(0x1008, [handle]);
  console.log(`GetObjectInfo code=0x${r.code.toString(16)} data=${r.data.length}B`);
  if (r.code === 0x2001 && r.data.length >= 53) {
    const o = r.data;
    const fmt = o.readUInt16LE(4);
    const sz = o.readUInt32LE(8);
    const flen = o[52];
    const fname = o.subarray(53, 53 + flen * 2).toString('utf16le').replace(/\0+$/, '');
    console.log(`  format=0x${fmt.toString(16)} size=${sz} filename=${JSON.stringify(fname)}`);
  }

  // 分块下载（0x101B）：官方 8MiB，这里用 2MiB
  const CHUNK = 2 * 1024 * 1024;
  const base = path.basename(relPath) || `handle-${handle}.bin`;
  const safeName = base.replace(/[\\/:*?"<>|]/g, '_');
  fs.mkdirSync(OUT_DIR, { recursive: true });
  const outFile = path.join(OUT_DIR, safeName);
  const fd = fs.openSync(outFile, 'w');
  let done = 0;
  try {
    while (done < size) {
      const want = Math.min(CHUNK, size - done);
      const p = await op(0x101B, [handle, done, want], 30000);
      if (p.code !== 0x2001) { console.log(`GetPartialObject offset=${done} code=0x${p.code.toString(16)}`); break; }
      if (p.data.length === 0) { console.log('数据为空，提前结束'); break; }
      fs.writeSync(fd, p.data);
      done += p.data.length;
      console.log(`  已下载 ${done}/${size} (${(done / size * 100).toFixed(1)}%)`);
    }
  } finally { fs.closeSync(fd); }
  console.log(`下载结束：${done}/${size} → ${outFile}`);
  if (done === size) {
    const crypto = require('node:crypto');
    const sha = crypto.createHash('sha256').update(fs.readFileSync(outFile)).digest('hex');
    console.log(`完整文件 sha256=${sha}`);
  }
  await op(0x1003, []).catch(() => {});
  cs.destroy(); es.destroy();
  setTimeout(() => process.exit(done === size ? 0 : 2), 200);
})().catch((e) => { console.error('ERR', e.message); setTimeout(() => process.exit(1), 100); });
