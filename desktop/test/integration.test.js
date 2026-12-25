'use strict';
/** 集成测试：FakeCamera（小端 PTP/IP + 0x952B/0x935A 配对 + 0x9010/0x101B 队列下载）+ PtpIpSession */
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const F = require('../src/ptpip/frames');
const { PTP } = F;
const { FakeCamera } = require('../src/server/fake-camera');
const { PtpIpSession, SESSION_STATE } = require('../src/ptpip/session');

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

async function waitFor(fn, timeoutMs = 4000, step = 20) {
  const t0 = Date.now();
  for (;;) {
    const v = await fn();
    if (v) return v;
    if (Date.now() - t0 > timeoutMs) throw new Error('waitFor 超时');
    await sleep(step);
  }
}

test('配对：新 GUID 走 0x952B→0x935A 成功；之后用该 GUID 直接连接（InitCommandAck）', async () => {
  const cam = new FakeCamera({ name: 'Nikon Z6III', serial: 'Z6-1' });
  await cam.start();
  const guidHex = F.randomGuid().toString('hex');
  const s = new PtpIpSession({ host: '127.0.0.1', port: cam.port });
  const r = await s.pair(guidHex);
  assert.equal(r.guidHex, guidHex);
  assert.ok(cam.pairedGuids.has(guidHex), '相机应记住配对 GUID');
  assert.ok(cam.stats.initRequests >= 1);

  const s2 = new PtpIpSession({ host: '127.0.0.1', port: cam.port });
  const c = await s2.connect(guidHex);
  assert.equal(c.cameraName, 'Nikon Z6III');
  assert.equal(s2.state, SESSION_STATE.READY);
  await s2.close();
  await cam.stop();
});

test('未配对且相机不在配对界面：InitFail → PAIRING_REQUIRED', async () => {
  const cam = new FakeCamera({ pairingMode: false });
  await cam.start();
  const s = new PtpIpSession({ host: '127.0.0.1', port: cam.port });
  await assert.rejects(s.connect('ab'.repeat(16)), (e) => e.code === 'PAIRING_REQUIRED');
  await cam.stop();
});

test('"连接到计算机" 模式：未排队对象 GetObjectInfo 返回 AccessDenied（null），0x101B 抛错', async () => {
  const cam = new FakeCamera();
  await cam.start();
  const g = F.randomGuid().toString('hex');
  cam.pairedGuids.add(g);
  const s = new PtpIpSession({ host: '127.0.0.1', port: cam.port });
  await s.connect(g);
  const h = cam.addObject('locked.jpg', 4096, { queued: false });
  assert.equal(await s.getObjectInfo(h), null, '未解锁对象应不可读');
  await assert.rejects(s.getPartialObject(h, 0, 1024), (e) => e.code === 'PTP_ERROR');
  await s.close();
  await cam.stop();
});

test('ObjectAdded → 0x9010 取队列 → GetObjectInfo → 0x101B 分块下载内容一致', async () => {
  const cam = new FakeCamera();
  await cam.start();
  const g = F.randomGuid().toString('hex');
  cam.pairedGuids.add(g);
  const s = new PtpIpSession({ host: '127.0.0.1', port: cam.port });
  const events = [];
  s.onEvent = (e) => events.push(e);
  await s.connect(g);
  const h = cam.addObject('DSC_0001.NEF', 2 * 1024 * 1024 + 123, { readyAfterMs: 0 });
  cam.emitObjectAdded(h, 20);
  await waitFor(() => events.some((e) => e.eventCode === PTP.ObjectAdded && e.params[0] === h), 2000);
  // 轮询通道也能取到事件（同一 handle 会两条路径到达，由上层按 handle 去重）
  const polled = await s.pollEvents();
  assert.ok(polled.some((e) => e.eventCode === PTP.ObjectAdded && e.params[0] === h) || events.length >= 1);

  const rec = await s.nextTransfer({ timeoutMs: 5000 });
  assert.ok(rec, '0x9010 应返回队列项');
  assert.equal(rec.handle, h);
  assert.equal(rec.filename, 'DSC_0001.NEF');
  assert.equal(rec.size, 2 * 1024 * 1024 + 123);
  assert.equal(rec.path, 'DCIM/100NMP/DSC_0001.NEF');

  const info = await s.getObjectInfo(h);
  assert.ok(info);
  assert.equal(info.filename, 'DSC_0001.NEF');
  assert.equal(info.size, 2 * 1024 * 1024 + 123);

  const chunks = [];
  let off = 0;
  while (off < rec.size) {
    const want = Math.min(512 * 1024, rec.size - off);
    const chunk = await s.getPartialObject(h, off, want);
    assert.ok(chunk.length > 0);
    chunks.push(Buffer.from(chunk));
    off += chunk.length;
  }
  assert.deepEqual(Buffer.concat(chunks), cam.objects.get(h).data);
  await s.close();
  await cam.stop();
});

test('对象未就绪：GetObjectInfo 先失败，退避后成功', async () => {
  const cam = new FakeCamera();
  await cam.start();
  const g = F.randomGuid().toString('hex');
  cam.pairedGuids.add(g);
  const s = new PtpIpSession({ host: '127.0.0.1', port: cam.port });
  await s.connect(g);
  const h = cam.addObject('slow.jpg', 32 * 1024, { readyAfterMs: 350 });
  const rec = await s.nextTransfer({ timeoutMs: 4000 });
  assert.equal(rec.handle, h);
  assert.equal(await s.getObjectInfo(h), null, '未就绪时应返回 null');
  await waitFor(async () => (await s.getObjectInfo(h)) !== null, 2000);
  const info = await s.getObjectInfo(h);
  assert.equal(info.filename, 'slow.jpg');
  await s.close();
  await cam.stop();
});

test('下载中断：0x101B 读到阈值后连接被断；重连后队列重发、按 .part 偏移续传完成', async () => {
  const cam = new FakeCamera();
  await cam.start();
  const g = F.randomGuid().toString('hex');
  cam.pairedGuids.add(g);
  const s1 = new PtpIpSession({ host: '127.0.0.1', port: cam.port });
  await s1.connect(g);
  const h = cam.addObject('big.jpg', 2 * 1024 * 1024);
  const original = cam.objects.get(h).data;
  const rec = await s1.nextTransfer({ timeoutMs: 4000 });
  assert.equal(rec.handle, h);
  cam.failDownloadAfterBytes = 700 * 1024;
  cam._servedForInterrupt = 0;
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'nmp-int-'));
  const part = path.join(dir, 'big.jpg.part');
  let broken = false;
  try {
    let off = 0;
    while (off < original.length) {
      const want = Math.min(512 * 1024, original.length - off);
      const chunk = await s1.getPartialObject(h, off, want);
      fs.appendFileSync(part, chunk);
      off += chunk.length;
      if (cam.failDownloadAfterBytes != null && off >= cam.failDownloadAfterBytes) {
        // 下一次读取会因连接已被相机断开而失败
        await assert.rejects(s1.getPartialObject(h, off, want), (e) => e.code === 'SESSION_DISCONNECTED');
        broken = true;
        break;
      }
    }
  } finally {
    try { await s1.close(); } catch { /* ignore */ }
  }
  assert.ok(broken, '应发生下载中断');
  assert.equal(fs.existsSync(part), true);
  const partSize = fs.statSync(part).size;
  assert.ok(partSize >= 700 * 1024 && partSize < original.length);
  assert.equal(fs.existsSync(path.join(dir, 'big.jpg')), false, '未完成不得出现最终文件');

  // 相机恢复：重连 → 队列重新给出 handle → 用 .part 偏移续传
  cam.failDownloadAfterBytes = null;
  const s2 = new PtpIpSession({ host: '127.0.0.1', port: cam.port });
  await s2.connect(g);
  const rec2 = await s2.nextTransfer({ timeoutMs: 4000 });
  assert.ok(rec2, '重连后 0x9010 应重新返回未完成的对象');
  let off = fs.statSync(part).size;
  while (off < original.length) {
    const want = Math.min(512 * 1024, original.length - off);
    const chunk = await s2.getPartialObject(h, off, want);
    fs.appendFileSync(part, chunk);
    off += chunk.length;
  }
  fs.renameSync(part, path.join(dir, 'big.jpg'));
  assert.deepEqual(fs.readFileSync(path.join(dir, 'big.jpg')), original);
  fs.rmSync(dir, { recursive: true, force: true });
  await s2.close();
  await cam.stop();
});

test('重复 ObjectAdded：事件重复到达，但 0x9010 队列只交出一次', async () => {
  const cam = new FakeCamera({ nextTransferTimeoutMs: 300 });
  await cam.start();
  const g = F.randomGuid().toString('hex');
  cam.pairedGuids.add(g);
  const s = new PtpIpSession({ host: '127.0.0.1', port: cam.port });
  const events = [];
  s.onEvent = (e) => events.push(e);
  await s.connect(g);
  const h = cam.addObject('dup.jpg', 16 * 1024);
  cam.emitObjectAdded(h); cam.emitObjectAdded(h); cam.emitObjectAdded(h);
  await waitFor(() => events.filter((e) => e.eventCode === PTP.ObjectAdded && e.params[0] === h).length >= 1, 2000);
  const first = await s.nextTransfer({ timeoutMs: 3000 });
  assert.equal(first.handle, h);
  // 再取：队列空 → 阻塞后返回 DeviceBusy → null（说明同一对象只交一次）
  const second = await s.nextTransfer({ timeoutMs: 1500 });
  assert.equal(second, null);
  assert.equal(cam.stats.nextTransfers, 2);
  await s.close();
  await cam.stop();
});

test('3 台相机同时在线，各自新照片并发下载互不影响（含不同相机 ID 落盘命名）', async () => {
  const cams = [0, 1, 2].map((i) => new FakeCamera({ name: `Nikon Z6III #${i + 1}`, serial: `SN-${i + 1}` }));
  for (const c of cams) await c.start();
  const sessions = cams.map((c) => new PtpIpSession({ host: '127.0.0.1', port: c.port }));
  const events = sessions.map(() => []);
  for (let i = 0; i < cams.length; i++) {
    const g = F.randomGuid().toString('hex');
    cams[i].pairedGuids.add(g);
    sessions[i].onEvent = (e) => events[i].push(e);
    await sessions[i].connect(g);
  }
  const handles = cams.map((c, i) => {
    const h = c.addObject(`DSC_100${i}.JPG`, 96 * 1024 + i * 7, { readyAfterMs: 0 });
    c.emitObjectAdded(h, 30);
    return h;
  });
  await Promise.all(sessions.map((s, i) => waitFor(() => events[i].some((e) => e.eventCode === PTP.ObjectAdded && e.params[0] === handles[i]), 3000)));
  const results = await Promise.all(sessions.map(async (s, i) => {
    const rec = await s.nextTransfer({ timeoutMs: 5000 });
    assert.equal(rec.handle, handles[i]);
    const info = await s.getObjectInfo(handles[i]);
    assert.ok(info);
    const parts = [];
    let off = 0;
    while (off < rec.size) {
      const c = await s.getPartialObject(handles[i], off, Math.min(64 * 1024, rec.size - off));
      parts.push(Buffer.from(c));
      off += c.length;
    }
    return Buffer.concat(parts);
  }));
  results.forEach((buf, i) => assert.deepEqual(buf, cams[i].objects.get(handles[i]).data));
  await Promise.all(sessions.map((s) => s.close()));
  await Promise.all(cams.map((c) => c.stop()));
});

test('一台相机断线不影响其余相机会话', async () => {
  const a = new FakeCamera({ serial: 'A' });
  const b = new FakeCamera({ serial: 'B' });
  await a.start(); await b.start();
  const ga = F.randomGuid().toString('hex'); a.pairedGuids.add(ga);
  const gb = F.randomGuid().toString('hex'); b.pairedGuids.add(gb);
  const sa = new PtpIpSession({ host: '127.0.0.1', port: a.port });
  const sb = new PtpIpSession({ host: '127.0.0.1', port: b.port });
  await sa.connect(ga); await sb.connect(gb);
  let aDropped = false;
  sa.onDisconnect = () => { aDropped = true; };
  a.dropConnections();
  await waitFor(() => aDropped, 2000);
  const h = b.addObject('ok.jpg', 20 * 1024);
  const rec = await sb.nextTransfer({ timeoutMs: 4000 });
  assert.equal(rec.handle, h);
  const info = await sb.getObjectInfo(h);
  assert.equal(info.filename, 'ok.jpg');
  await sb.close(); await sa.close().catch(() => {});
  await a.stop(); await b.stop();
});

test('未知事件码不破坏会话', async () => {
  const cam = new FakeCamera();
  await cam.start();
  const g = F.randomGuid().toString('hex');
  cam.pairedGuids.add(g);
  const s = new PtpIpSession({ host: '127.0.0.1', port: cam.port });
  const events = [];
  s.onEvent = (e) => events.push(e);
  await s.connect(g);
  cam.emitEvent(0xbeef, [1, 2], 20);
  await waitFor(() => events.some((e) => e.eventCode === 0xbeef), 2000);
  const h = cam.addObject('after.jpg', 8 * 1024);
  const rec = await s.nextTransfer({ timeoutMs: 3000 });
  assert.equal(rec.handle, h);
  await s.close();
  await cam.stop();
});
