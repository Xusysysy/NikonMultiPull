'use strict';
/** 遍历句柄、找有效 ObjectInfo（名称/大小），用于真机下载前验证
 *  用法：node scripts/find-objects.js [host] [port] [maxProbe]
 */
const net = require('node:net');
const fs = require('node:fs');
const path = require('node:path');
const HOST = process.argv[2] || '10.234.123.133';
const PORT = Number(process.argv[3] || 15740);
const MAX_PROBE = Number(process.argv[4] || 60);
const GUID_FILE = path.join(__dirname, '..', '.pair-guid');

const le32 = (v) => { const b = Buffer.alloc(4); b.writeUInt32LE(v >>> 0, 0); return b; };
const ptpStr = (s) => { const c = [...s]; const b = Buffer.alloc(1 + (c.length + 1) * 2); b[0] = c.length + 1; let o = 1; for (const ch of c) { b.writeUInt16LE(ch.codePointAt(0), o); o += 2; } return b; };
const wrap = (type, payload) => Buffer.concat([le32(payload.length + 8), le32(type), payload]);

class Frames {
  constructor(sock) { this.buf = Buffer.alloc(0); this.q = []; this.pending = null; this.closed = false; sock.on('data', (c) => { this.buf = Buffer.concat([this.buf, c]); this._pump(); }); sock.on('close', () => { this.closed = true; this._fail(new Error('closed')); }); sock.on('error', (e) => this._fail(e)); }
  _pump() { for (;;) { if (this.buf.length < 8) break; const len = this.buf.readUInt32LE(0); if (len < 8 || len > 32 * 1024 * 1024) { this._fail(new Error('bad len' + len)); return; } if (this.buf.length < len) break; this.q.push({ type: this.buf.readUInt32LE(4), payload: this.buf.subarray(8, len) }); this.buf = this.buf.subarray(len); } this._drain(); }
  _drain() { if (this.pending && this.q.length) { const p = this.pending; this.pending = null; p.resolve(this.q.shift()); } }
  _fail(e) { if (this.pending) { const p = this.pending; this.pending = null; p.reject(e); } }
  next(t = 5000) { if (this.q.length) return Promise.resolve(this.q.shift()); if (this.closed) return Promise.reject(new Error('closed')); return new Promise((res, rej) => { const tm = setTimeout(() => { if (this.pending) { this.pending = null; rej(new Error('timeout')); } }, t); this.pending = { resolve: (f) => { clearTimeout(tm); res(f); }, reject: (e) => { clearTimeout(tm); rej(e); } }; }); }
}
const connect = (h, p) => new Promise((res, rej) => { const s = net.createConnection({ host: h, port: p }); s.setNoDelay(true); s.once('connect', () => res(s)); s.once('error', rej); setTimeout(() => { s.destroy(); rej(new Error('timeout')); }, 4000); });

(async () => {
  const guid = Buffer.from(fs.readFileSync(GUID_FILE, 'utf8').trim(), 'hex');
  const cs = await connect(HOST, PORT); const cmd = new Frames(cs);
  cs.write(wrap(1, Buffer.concat([guid, ptpStr('NikonMultiPull'), le32(1), le32(0)])));
  const ack = await cmd.next(5000); if (ack.type !== 2) throw new Error('init fail ' + ack.type);
  const conn = ack.payload.readUInt32LE(0);
  const es = await connect(HOST, PORT); const evt = new Frames(es);
  es.write(wrap(3, le32(conn))); await evt.next(3000);

  let tx = 1;
  async function op(opcode, params = [], t = 6000) {
    const my = tx++;
    cs.write(wrap(6, Buffer.concat([le32(0), Buffer.from([opcode & 0xff, (opcode >> 8) & 0xff]), le32(my), ...params.map(le32)])));
    let data = Buffer.alloc(0);
    for (;;) {
      const f = await cmd.next(t);
      if (f.type === 9 || f.type === 10) { if (f.type === 10) data = Buffer.concat([data, f.payload.subarray(4)]); continue; }
      if (f.type === 12) { if (f.payload.readUInt32LE(0) === my) data = Buffer.concat([data, f.payload.subarray(4)]); continue; }
      if (f.type === 7) { const code = f.payload.readUInt16LE(0), rtx = f.payload.readUInt32LE(2); if (rtx !== my) continue; const ps = []; for (let o = 6; o + 4 <= f.payload.length; o += 4) ps.push(f.payload.readUInt32LE(o)); return { code, params: ps, data }; }
      // 其他帧忽略
    }
  }
  const parseInfo = (d) => {
    if (d.length < 54) return null;
    const size = d.readUInt32LE(8);
    let off = 52;
    const cnt = d[off]; off += 1;
    let name = '';
    for (let i = 0; i < cnt - 1; i++) { name += String.fromCharCode(d.readUInt16LE(off)); off += 2; }
    return { size, name, format: d.readUInt16LE(4), width: d.readUInt32LE(26), height: d.readUInt32LE(30) };
  };

  await op(0x1002, [1]);
  const r = await op(0x1007, [0xffffffff, 0, 0]);
  const count = r.data.readUInt32LE(0);
  const handles = [];
  for (let i = 0; i < count && 4 + (i + 1) * 4 <= r.data.length; i++) handles.push(r.data.readUInt32LE(4 + i * 4));
  console.log('句柄总数', handles.length);

  // 采样探测：从头、中间、尾部各取若干
  const idxs = new Set();
  for (let i = 0; i < Math.min(MAX_PROBE, handles.length); i++) idxs.add(i);
  for (let i = Math.max(0, handles.length - 20); i < handles.length; i++) idxs.add(i);
  for (let i = 0; i < 20; i++) idxs.add(Math.floor(handles.length * (i + 1) / 21));
  const found = [];
  for (const i of [...idxs].sort((a, b) => a - b)) {
    const h = handles[i];
    const info = await op(0x1008, [h]);
    if (info.code === 0x2001) {
      const p = parseInfo(info.data);
      console.log(`handle=${h} (0x${h.toString(16)}) OK name=${JSON.stringify(p?.name)} size=${p?.size} fmt=0x${p?.format?.toString(16)} ${p?.width}x${p?.height}`);
      found.push({ handle: h, ...p });
      if (found.length >= 12) break;
    } else if (i < 3) {
      console.log(`handle=${h} (0x${h.toString(16)}) code=0x${info.code.toString(16)} data=${info.data.length}`);
    }
  }
  console.log('有效对象数:', found.length);
  fs.writeFileSync(path.join(__dirname, '..', '.found-objects.json'), JSON.stringify(found, null, 2));
  cs.destroy(); es.destroy();
  setTimeout(() => process.exit(0), 200);
})().catch((e) => { console.error('ERR', e.message); process.exit(1); });
