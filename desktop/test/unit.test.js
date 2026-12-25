'use strict';
/** PTP/IP 帧编解码 + 事件解析 + 去重/命名 + 续传 单元测试（node:test） */
const test = require('node:test');
const assert = require('node:assert/strict');
const os = require('node:os');
const fs = require('node:fs');
const path = require('node:path');
const crypto = require('node:crypto');
const F = require('../src/ptpip/frames');
const N = require('../src/ptpip/naming');
const D = require('../src/ptpip/downloader');
const S = require('../src/ptpip/session');

test('帧：OperationRequest 往返', () => {
  const buf = F.encodeOperationRequest(F.PTP.GetObject, 7, [42, 0xffffffff]);
  const p = F.tryParsePacket(buf);
  assert.equal(p.type, F.PTPIP.OperationRequest);
  const r = F.decodeOperationRequest(p.payload);
  assert.deepEqual(r, { dataPhase: 0, opcode: F.PTP.GetObject, transactionId: 7, params: [42, 0xffffffff] });
});

test('帧：OperationResponse / Event / StartData / Data / EndData 往返', () => {
  let p = F.tryParsePacket(F.encodeOperationResponse(F.PTP.OK, 9, [1, 2]));
  assert.equal(p.type, F.PTPIP.OperationResponse);
  assert.deepEqual(F.decodeOperationResponse(p.payload), { responseCode: F.PTP.OK, transactionId: 9, params: [1, 2] });

  p = F.tryParsePacket(F.encodeEvent(F.PTP.ObjectAdded, 3, [123]));
  assert.equal(p.type, F.PTPIP.Event);
  assert.deepEqual(F.decodeEvent(p.payload), { eventCode: F.PTP.ObjectAdded, transactionId: 3, params: [123] });

  p = F.tryParsePacket(F.encodeStartData(1000, 5));
  assert.deepEqual(F.decodeStartData(p.payload), { totalLength: 1000, transactionId: 5 });

  const payload = Buffer.from([1, 2, 3, 4, 5]);
  p = F.tryParsePacket(F.encodeData(payload, 5));
  const d = F.decodeData(p.payload);
  assert.equal(d.transactionId, 5);
  assert.deepEqual(d.data, payload);

  p = F.tryParsePacket(F.encodeEndData(5));
  assert.deepEqual(F.decodeEndData(p.payload), { transactionId: 5 });
});

test('帧：InitCommandRequest/Ack 与 PTP 字符串（UTF-16LE）', () => {
  const guid = F.makeGuid(crypto.randomBytes(12));
  const buf = F.encodeInitCommandRequest(guid, '尼康相机');
  const r = F.decodeInitCommandRequest(F.tryParsePacket(buf).payload);
  assert.deepEqual(r.guid, guid);
  assert.equal(r.friendlyName, '尼康相机');
  assert.equal(r.major, 1);

  const ack = F.decodeInitCommandAck(F.tryParsePacket(F.encodeInitCommandAck(77, guid, 'Nikon Z6II')).payload);
  assert.equal(ack.connectionNumber, 77);
  assert.equal(ack.friendlyName, 'Nikon Z6II');
  assert.deepEqual(ack.guid, guid);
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
  bad.writeUInt32BE(4, 0);
  assert.throws(() => F.tryParsePacket(bad), /非法包长度/);
});

test('事件解析：ObjectAdded 与未知事件', () => {
  const ev = F.decodeEvent(F.tryParsePacket(F.encodeEvent(F.PTP.ObjectAdded, 1, [9])).payload);
  assert.equal(ev.eventCode, 0x4002);
  assert.deepEqual(ev.params, [9]);
  const unknown = F.decodeEvent(F.tryParsePacket(F.encodeEvent(0xbeef, 2, [])).payload);
  assert.equal(unknown.eventCode, 0xbeef);
});

test('对象信息解析字段偏移', () => {
  const info = Buffer.concat([
    F.u32(1), F.u16(0x3801), F.u16(0), F.u32(5555), F.u16(0), F.u32(0), F.u32(0), F.u32(0),
    F.u32(4000), F.u32(3000), F.u32(24), F.u32(0), F.u16(0), F.u32(0), F.u32(0),
    F.encodePtpString('DSC_1234.JPG'), F.encodePtpString(''), F.encodePtpString(''), F.encodePtpString(''),
  ]);
  const p = S.parseObjectInfo(info);
  assert.equal(p.size, 5555);
  assert.equal(p.filename, 'DSC_1234.JPG');
  assert.equal(p.imageWidth, 4000);
  assert.equal(p.imageHeight, 3000);
  assert.equal(p.parentObject, 0);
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

test('续传：中断后 .part 保留，重试从偏移继续且结果一致', async () => {
  const dir = tmpDir();
  const dest = path.join(dir, 'x.jpg');
  const data = crypto.randomBytes(300 * 1024);
  // 第一次：模拟在 120KB 处中断
  let dropped = false;
  await assert.rejects(D.downloadToFile({
    destAbs: dest, size: data.length,
    fetch: async (onChunk) => {
      await onChunk(data.subarray(0, 120 * 1024));
      dropped = true;
      throw new Error('模拟中断');
    },
  }));
  assert.ok(dropped);
  assert.equal(fs.existsSync(dest), false, '未完成不得出现最终文件');
  const part = path.join(dir, 'x.jpg.part');
  assert.equal(fs.statSync(part).size, 120 * 1024);
  // 第二次：完整提供数据，应丢弃前缀 120KB
  let receivedPrefixSkip = 0;
  const res = await D.downloadToFile({
    destAbs: dest, size: data.length,
    fetch: async (onChunk) => { receivedPrefixSkip = 120 * 1024; await onChunk(data); },
  });
  assert.equal(res.size, data.length);
  assert.deepEqual(fs.readFileSync(dest), data);
  assert.equal(fs.existsSync(part), false);
  assert.equal(res.sha256, crypto.createHash('sha256').update(data).digest('hex'));
  void receivedPrefixSkip;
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
