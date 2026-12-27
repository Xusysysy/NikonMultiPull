'use strict';
/** 帧编解码（小端 PTP/IP）+ 事件/队列记录解析 + 去重/命名 + 续传 单元测试（node:test） */
const test = require('node:test');
const assert = require('node:assert/strict');
const os = require('node:os');
const fs = require('node:fs');
const path = require('node:path');
const crypto = require('node:crypto');
const F = require('../src/ptpip/frames');
const N = require('../src/ptpip/naming');
const D = require('../src/ptpip/downloader');
const { encodeObjectInfo, jpegBytes } = require('../src/server/fake-camera');

test('帧：OperationRequest 往返（小端）', () => {
  const buf = F.encodeOperationRequest(F.PTP.GetPartialObject, 7, [42, 100, 4096]);
  const p = F.tryParsePacket(buf);
  assert.equal(p.type, F.PTPIP.OperationRequest);
  assert.equal(buf.readUInt32LE(0), buf.length, '长度字段小端');
  const r = F.decodeOperationRequest(p.payload);
  assert.deepEqual(r, { dataPhase: 0, opcode: F.PTP.GetPartialObject, transactionId: 7, params: [42, 100, 4096] });
});

test('帧：OperationResponse / Event / StartData / Data / EndData 往返（小端）', () => {
  let p = F.tryParsePacket(F.encodeOperationResponse(F.PTP.OK, 9, [1, 2]));
  assert.equal(p.type, F.PTPIP.OperationResponse);
  assert.deepEqual(F.decodeOperationResponse(p.payload), { responseCode: F.PTP.OK, transactionId: 9, params: [1, 2] });

  p = F.tryParsePacket(F.encodeEvent(F.PTP.ObjectAdded, 3, [0x09218240]));
  assert.equal(p.type, F.PTPIP.Event);
  assert.deepEqual(F.decodeEvent(p.payload), { eventCode: F.PTP.ObjectAdded, transactionId: 3, params: [0x09218240] });
  // event 载荷布局：code u16 LE @0, tx u32 LE @2
  assert.equal(p.payload.readUInt16LE(0), F.PTP.ObjectAdded);
  assert.equal(p.payload.readUInt32LE(2), 3);

  p = F.tryParsePacket(F.encodeStartData(1000, 5));
  assert.deepEqual(F.decodeStartData(p.payload), { transactionId: 5, totalLength: 1000 });

  const payload = Buffer.from([1, 2, 3, 4, 5]);
  p = F.tryParsePacket(F.encodeData(payload, 5));
  const d = F.decodeData(p.payload);
  assert.equal(d.transactionId, 5);
  assert.deepEqual(d.data, payload);

  p = F.tryParsePacket(F.encodeEndData(5));
  assert.deepEqual(F.decodeEndData(p.payload), { transactionId: 5, data: Buffer.alloc(0) });
});

test('帧：InitCommandRequest/Ack 与 UTF-16LE 名称', () => {
  const guid = F.makeGuid(crypto.randomBytes(12));
  const buf = F.encodeInitCommandRequest(guid, 'NikonMultiPull');
  const r = F.decodeInitCommandRequest(F.tryParsePacket(buf).payload);
  assert.deepEqual(r.guid, guid);
  assert.equal(r.friendlyName, 'NikonMultiPull');
  assert.equal(r.version, 0x00010000);

  const ack = F.decodeInitCommandAck(F.tryParsePacket(F.encodeInitCommandAck(7, guid, 'Z6_3_8026851')).payload);
  assert.equal(ack.connectionNumber, 7);
  assert.equal(ack.friendlyName, 'Z6_3_8026851');
  assert.deepEqual(ack.guid, guid);
  assert.equal(ack.version, 0x00010000);
});

test('帧：PTP 字符串（UTF-16LE，count 含 NUL）', () => {
  const enc = F.encodePtpString('尼康Z6');
  assert.equal(enc[0], 4 + 1);
  assert.equal(enc.readUInt16LE(1), '尼'.charCodeAt(0));
  assert.equal(enc.readUInt16LE(3), '康'.charCodeAt(0));
  const { value, next } = F.decodePtpString(enc);
  assert.equal(value, '尼康Z6');
  assert.equal(next, enc.length);
});

test('帧：不完整包返回 null，splitPackets 处理粘包', () => {
  const a = F.encodeInitEventAck();
  const b = F.encodeInitEventRequest(5);
  const merged = Buffer.concat([a, b]);
  assert.equal(F.tryParsePacket(merged.subarray(0, 5)), null);
  const { packets, rest } = F.splitPackets(Buffer.concat([merged, Buffer.from([0, 0, 1])]));
  assert.equal(packets.length, 2);
  assert.equal(packets[0].type, F.PTPIP.InitEventAck);
  assert.equal(F.decodeInitEventRequest(packets[1].payload).connectionNumber, 5);
  assert.equal(rest.length, 3);
});

test('帧：非法长度抛 BAD_LENGTH', () => {
  const bad = Buffer.alloc(8);
  bad.writeUInt32LE(4, 0);
  assert.throws(() => F.tryParsePacket(bad), /非法包长度/);
});

test('事件解析：ObjectAdded 与未知事件不丢弃', () => {
  const ev = F.decodeEvent(F.tryParsePacket(F.encodeEvent(F.PTP.ObjectAdded, 1, [9])).payload);
  assert.equal(ev.eventCode, 0x4002);
  assert.deepEqual(ev.params, [9]);
  const unknown = F.decodeEvent(F.tryParsePacket(F.encodeEvent(0xbeef, 2, [])).payload);
  assert.equal(unknown.eventCode, 0xbeef);
});

test('0x90C7 GetEvent 列表解析（u16 count + count×{u16 code,u32 param}）', () => {
  const buf = Buffer.alloc(2 + 2 * 6);
  buf.writeUInt16LE(2, 0);
  buf.writeUInt16LE(0x4002, 2); buf.writeUInt32LE(0x09218240, 4);
  buf.writeUInt16LE(0x4006, 8); buf.writeUInt32LE(0x0000500f, 10);
  const list = F.parseEventList(buf);
  assert.deepEqual(list, [
    { eventCode: 0x4002, params: [0x09218240] },
    { eventCode: 0x4006, params: [0x0000500f] },
  ]);
});

test('0x9010 NEXT_TRANSFER 记录解析（flag+handle+path+size）', () => {
  const rel = 'DCIM/134SH___/DSC_0576.NEF';
  const pathUnits = Buffer.from(rel + '\0', 'utf16le');
  const rec = Buffer.concat([
    Buffer.from([2]), F.u32(0x09218240), Buffer.from([pathUnits.length / 2]), pathUnits, F.u32(16589312),
    F.encodePtpString('20261225T120000'), F.encodePtpString('20261225T120000'), F.encodePtpString(''),
  ]);
  const r = F.parseNextTransfer(rec);
  assert.equal(r.flag, 2);
  assert.equal(r.handle, 0x09218240);
  assert.equal(r.path, rel);
  assert.equal(r.filename, 'DSC_0576.NEF');
  assert.equal(r.size, 16589312);
  assert.equal(r.creationDate, '20261225T120000');
});

test('ObjectInfo 解析字段偏移', () => {
  const bytes = encodeObjectInfo({ filename: 'DSC_1234.NEF', size: 5555, format: 0x3000, width: 6000, height: 4000 });
  const p = F.parseObjectInfo(bytes);
  assert.equal(p.size, 5555);
  assert.equal(p.filename, 'DSC_1234.NEF');
  assert.equal(p.imageWidth, 6000);
  assert.equal(p.imageHeight, 4000);
  assert.equal(p.objectFormat, 0x3000);
});

test('去重键包含 相机ID+句柄+文件名+大小', () => {
  const k = N.dedupeKey({ cameraId: 'SN1', handle: 5, filename: 'a.jpg', size: 10 });
  assert.equal(k, 'SN1|5|a.jpg|10');
  assert.notEqual(k, N.dedupeKey({ cameraId: 'SN1', handle: 6, filename: 'a.jpg', size: 10 }));
  assert.notEqual(k, N.dedupeKey({ cameraId: 'SN2', handle: 5, filename: 'a.jpg', size: 10 }));
  assert.notEqual(k, N.dedupeKey({ cameraId: 'SN1', handle: 5, filename: 'b.jpg', size: 10 }));
  assert.notEqual(k, N.dedupeKey({ cameraId: 'SN1', handle: 5, filename: 'a.jpg', size: 11 }));
});

test('命名：相机名+日期目录+originalName_cameraId.ext', () => {
  const rel = N.targetRelPath({ id: 'SN1', name: 'Nikon Z6II', serial: 'SN1' }, { filename: 'DSC_0001.JPG' }, new Date(2025, 0, 2).getTime());
  assert.equal(rel.relPath, 'NikonMultiPull/Nikon_Z6II_SN1/2025-01-02/DSC_0001_SN1.JPG');
  assert.equal(rel.suffix, 0);
});

test('命名：重名追加 _1/_2，不覆盖且保留扩展名', () => {
  const taken = new Set();
  const exists = (p) => taken.has(p);
  const c = { id: 'SN1', name: 'Cam', serial: 'SN1' };
  const t = new Date(2025, 0, 2).getTime();
  const r1 = N.targetRelPath(c, { filename: 'a.png' }, t, exists); taken.add(r1.relPath);
  const r2 = N.targetRelPath(c, { filename: 'a.png' }, t, exists); taken.add(r2.relPath);
  const r3 = N.targetRelPath(c, { filename: 'a.png' }, t, exists);
  assert.equal(r1.relPath, 'NikonMultiPull/Cam_SN1/2025-01-02/a_SN1.png');
  assert.equal(r2.relPath, 'NikonMultiPull/Cam_SN1/2025-01-02/a_SN1_1.png');
  assert.equal(r3.relPath, 'NikonMultiPull/Cam_SN1/2025-01-02/a_SN1_2.png');
  assert.equal(r2.suffix, 1);
});

test('命名：非法字符清理', () => {
  assert.equal(N.sanitizeName('a/b\\c:d*e?f"g<h>i|j.jpg'), 'a_b_c_d_e_f_g_h_i_j.jpg');
  assert.equal(N.splitExt('.hidden').ext, '');
  assert.deepEqual(N.splitExt('DSC.JPG'), { stem: 'DSC', ext: '.JPG' });
});

function tmpDir() { return fs.mkdtempSync(path.join(os.tmpdir(), 'nmp-')); }

test('续传（通用 downloader）：中断后 .part 保留，重试从偏移继续且结果一致', async () => {
  const dir = tmpDir();
  const dest = path.join(dir, 'x.jpg');
  const data = crypto.randomBytes(300 * 1024);
  await assert.rejects(D.downloadToFile({
    destAbs: dest, size: data.length,
    fetch: async (onChunk) => { await onChunk(data.subarray(0, 120 * 1024)); throw new Error('模拟中断'); },
  }));
  assert.equal(fs.existsSync(dest), false, '未完成不得出现最终文件');
  const part = path.join(dir, 'x.jpg.part');
  assert.equal(fs.statSync(part).size, 120 * 1024);
  const res = await D.downloadToFile({ destAbs: dest, size: data.length, fetch: async (onChunk) => { await onChunk(data); } });
  assert.equal(res.size, data.length);
  assert.deepEqual(fs.readFileSync(dest), data);
  assert.equal(res.sha256, crypto.createHash('sha256').update(data).digest('hex'));
  assert.equal(fs.existsSync(part), false);
  fs.rmSync(dir, { recursive: true, force: true });
});

test('续传：.part 已完整则不再拉取数据，直接落盘', async () => {
  const dir = tmpDir();
  const dest = path.join(dir, 'y.jpg');
  const data = crypto.randomBytes(1000);
  fs.writeFileSync(`${dest}.part`, data);
  let fetched = false;
  const res = await D.downloadToFile({ destAbs: dest, size: data.length, fetch: async () => { fetched = true; return { total: data.length }; } });
  assert.equal(fetched, false);
  assert.equal(res.size, 1000);
  assert.deepEqual(fs.readFileSync(dest), data);
  fs.rmSync(dir, { recursive: true, force: true });
});

test('续传：数据长度不符按下载中断处理，不产出最终文件', async () => {
  const dir = tmpDir();
  const dest = path.join(dir, 'z.jpg');
  await assert.rejects(D.downloadToFile({
    destAbs: dest, size: 5000,
    fetch: async (onChunk) => { await onChunk(Buffer.alloc(1000)); return { total: 5000 }; },
  }), /数据长度不符/);
  assert.equal(fs.existsSync(dest), false);
  assert.equal(fs.statSync(`${dest}.part`).size, 1000);
  fs.rmSync(dir, { recursive: true, force: true });
});

// 避免未使用告警
void jpegBytes;

test('命名：cameraId 含冒号（host:port）时文件名被清洗（Windows 可重命名）', () => {
  const base = N.buildBaseName('DSC_0693.NEF', '10.234.123.133:15740');
  assert.equal(base, 'DSC_0693_10.234.123.133_15740.NEF');
  const rel = N.targetRelPath({ id: '10.234.123.133:15740', name: 'Z6', serial: '10.234.123.133:15740' }, { filename: 'DSC_0693.NEF' }, new Date(2025, 0, 2).getTime());
  assert.ok(!rel.relPath.includes(':'), rel.relPath);
});
