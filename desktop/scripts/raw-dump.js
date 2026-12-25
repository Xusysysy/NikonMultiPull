'use strict';
/**
 * 已配对设备重连 + 原始帧 dump：验证 LE 会话、数据阶段布局、GetObjectHandles、GetEvent。
 * 用法：node scripts/raw-dump.js [host] [port]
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
const hex = (b, n = 400) => Buffer.from(b).toString('hex').slice(0, n);

function readFrames(buf) {
  const out = [];
  let pos = 0;
  for (;;) {
    if (buf.length - pos < 8) break;
    const len = buf.readUInt32LE(pos);
    if (len < 8 || len > 16 * 1024 * 1024) { out.push({ bad: true, len }); break; }
    if (buf.length - pos < len) break;
    const type = buf.readUInt32LE(pos + 4);
    out.push({ type, payload: buf.subarray(pos + 8, pos + len) });
    pos += len;
  }
  return { frames: out, rest: buf.subarray(pos) };
}

function connect(host, port) {
  return new Promise((resolve, reject) => {
    const s = net.createConnection({ host, port });
    s.setNoDelay(true);
    s.once('connect', () => resolve(s));
    s.once('error', reject);
    setTimeout(() => { s.destroy(); reject(new Error('连接超时')); }, 4000);
  });
}

(async () => {
  const guid = Buffer.from(fs.readFileSync(GUID_FILE, 'utf8').trim(), 'hex');
  console.log('GUID', guid.toString('hex'));
  const cmd = await connect(HOST, PORT);
  let buf = Buffer.alloc(0);
  const cmdFrames = [];
  cmd.on('data', (c) => {
    buf = Buffer.concat([buf, c]);
    const r = readFrames(buf);
    buf = r.rest;
    for (const f of r.frames) cmdFrames.push(f);
  });
  cmd.on('close', () => console.log('[cmd] closed'));
  cmd.write(wrap(1, Buffer.concat([guid, ptpStr('NikonMultiPull'), le32(1), le32(0)])));
  await new Promise((r) => setTimeout(r, 500));
  console.log('[cmd] after init frames:');
  for (const f of cmdFrames) console.log('  type=', f.type, 'len=', f.payload?.length, 'hex=', hex(f.payload));
  const ack = cmdFrames.find((f) => f.type === 2);
  if (!ack) { console.log('无 InitCommandAck，退出'); process.exit(1); }
  const conn = ack.payload.readUInt32LE(0);

  // 事件通道
  const evt = await connect(HOST, PORT);
  let ebuf = Buffer.alloc(0);
  evt.on('data', (c) => {
    ebuf = Buffer.concat([ebuf, c]);
    const r = readFrames(ebuf);
    ebuf = r.rest;
    for (const f of r.frames) console.log('[evt] type=', f.type, 'len=', f.payload?.length, 'hex=', hex(f.payload));
  });
  evt.on('close', () => console.log('[evt] closed'));
  evt.write(wrap(3, le32(conn)));
  await new Promise((r) => setTimeout(r, 300));

  // 命令通道顺序：OpenSession → GetDeviceInfo → GetObjectHandles
  const sendOp = (opcode, tx, params = []) => {
    const pl = Buffer.concat([le32(0), Buffer.from([opcode & 0xff, (opcode >> 8) & 0xff]), le32(tx), ...params.map(le32)]);
    console.log(`>>> op 0x${opcode.toString(16)} tx=${tx} params=${JSON.stringify(params)}`);
    cmd.write(wrap(6, pl));
  };
  cmdFrames.length = 0;
  sendOp(0x1002, 1, [1]);
  await new Promise((r) => setTimeout(r, 600));
  for (const f of cmdFrames.splice(0)) console.log('  <- type=', f.type, 'len=', f.payload?.length, 'hex=', hex(f.payload));

  sendOp(0x1001, 2);
  await new Promise((r) => setTimeout(r, 800));
  for (const f of cmdFrames.splice(0)) console.log('  <- type=', f.type, 'len=', f.payload?.length, 'hex=', hex(f.payload, 600));

  sendOp(0x1007, 3, [0xffffffff, 0, 0]);
  await new Promise((r) => setTimeout(r, 800));
  for (const f of cmdFrames.splice(0)) console.log('  <- type=', f.type, 'len=', f.payload?.length, 'hex=', hex(f.payload, 600));

  // 尝试 Nikon GetEvent 0x90C7
  sendOp(0x90c7, 4);
  await new Promise((r) => setTimeout(r, 1200));
  for (const f of cmdFrames.splice(0)) console.log('  <- type=', f.type, 'len=', f.payload?.length, 'hex=', hex(f.payload, 600));

  cmd.destroy(); evt.destroy();
  setTimeout(() => process.exit(0), 200);
})().catch((e) => { console.error('ERR', e.message); process.exit(1); });
