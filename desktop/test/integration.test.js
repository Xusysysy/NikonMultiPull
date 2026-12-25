'use strict';
/** 集成测试：FakeCamera + PtpIpSession —— 握手/配对/重连/事件/未就绪重试/下载中断续传/多相机隔离 */
const test = require('node:test');
const assert = require('node:assert/strict');
const F = require('../src/ptpip/frames');
const { FakeCamera } = require('../src/server/fake-camera');
const { PtpIpSession } = require('../src/ptpip/session');
const D = require('../src/ptpip/downloader');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');

async function waitFor(fn, timeoutMs = 3000, step = 20) {
  const t0 = Date.now();
  for (;;) {
    const v = await fn();
    if (v) return v;
    if (Date.now() - t0 > timeoutMs) throw new Error('waitFor 超时');
    await new Promise((r) => setTimeout(r, step));
  }
}

test('首次连接无 GUID/PIN → PAIRING_REQUIRED；错误 PIN → PAIRING_FAILED', async () => {
  const cam = new FakeCamera({ pin: '4321' });
  await cam.start();
  const s = new PtpIpSession({ host: '127.0.0.1', port: cam.port });
  await assert.rejects(s.connect({}), (e) => e.code === 'PAIRING_REQUIRED');
  await assert.rejects(s.connect({ pin: '0000' }), (e) => e.code === 'PAIRING_FAILED');
  const r = await s.connect({ pin: '4321' });
  assert.equal(r.pairedNow, true);
  assert.ok(r.friendlyName.length > 0);
  await s.shutdown();
  await cam.stop();
});

test('配对后凭持久化 GUID 重连，无需 PIN', async () => {
  const cam = new FakeCamera({ pin: '4321' });
  await cam.start();
  const s = new PtpIpSession({ host: '127.0.0.1', port: cam.port });
  const r = await s.connect({ pin: '4321' });
  await s.shutdown();
  const s2 = new PtpIpSession({ host: '127.0.0.1', port: cam.port });
  const r2 = await s2.connect({ guidHex: r.guidHex });
  assert.equal(r2.pairedNow, false);
  assert.ok(cam.stats.initRequests >= 2);
  const h = await s2.getObjectHandles();
  assert.ok(Array.isArray(h));
  await s2.shutdown();
  await cam.stop();
});

test('GetEvent 轮询收到延迟 ObjectAdded；对象未就绪需退避重试才可读', async () => {
  const cam = new FakeCamera({ pin: '1234' });
  await cam.start();
  const s = new PtpIpSession({ host: '127.0.0.1', port: cam.port });
  const events = [];
  s.onEvent = (e) => events.push(e);
  await s.connect({ pin: '1234' });
  const h = cam.addObject('DSC_0001.JPG', 64 * 1024, { readyAfterMs: 300 });
  cam.emitObjectAdded(h, 100);
  await s.pollEvents();
  await waitFor(() => events.some((e) => e.eventCode === F.PTP.ObjectAdded && e.params[0] === h), 2000);
  // 未就绪：GetObjectInfo 返回错误码
  const a = await s.getObjectInfo(h);
  assert.equal(a.ready, false);
  await new Promise((r) => setTimeout(r, 400));
  const b = await s.getObjectInfo(h);
  assert.equal(b.ready, true);
  assert.equal(b.info.filename, 'DSC_0001.JPG');
  assert.equal(b.info.size, 64 * 1024);
  await s.shutdown();
  await cam.stop();
});

test('ObjectAdded 可能不推送：通过 GetObjectHandles 对账发现新对象', async () => {
  const cam = new FakeCamera({ pin: '1234' });
  await cam.start();
  const s = new PtpIpSession({ host: '127.0.0.1', port: cam.port });
  await s.connect({ pin: '1234' });
  const h1 = cam.addObject('a.jpg', 1000);
  const h2 = cam.addObject('b.jpg', 2000);
  const handles = await s.getObjectHandles();
  assert.deepEqual(handles, [h1, h2]);
  await s.shutdown();
  await cam.stop();
});

test('GetObject 完整下载 + 校验内容', async () => {
  const cam = new FakeCamera({ pin: '1234' });
  await cam.start();
  const s = new PtpIpSession({ host: '127.0.0.1', port: cam.port });
  await s.connect({ pin: '1234' });
  const h = cam.addObject('x.jpg', 2 * 1024 * 1024);
  const original = cam.objects.get(h).data;
  const chunks = [];
  const r = await s.getObject(h, { onChunk: (c) => chunks.push(Buffer.from(c)) });
  assert.equal(r.total, original.length);
  assert.deepEqual(Buffer.concat(chunks), original);
  await s.shutdown();
  await cam.stop();
});

test('下载中断：连接被相机断开 → downloadToFile 保留 .part；重连后续传完成', async () => {
  const cam = new FakeCamera({ pin: '1234' });
  await cam.start();
  const s = new PtpIpSession({ host: '127.0.0.1', port: cam.port });
  const r = await s.connect({ pin: '1234' });
  const h = cam.addObject('big.jpg', 3 * 1024 * 1024);
  const data = cam.objects.get(h).data;
  cam.failDownloadAfterBytes = 900 * 1024;
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'nmp-int-'));
  const dest = path.join(dir, 'big.jpg');
  let disconnected = false;
  s.onDisconnect = () => { disconnected = true; };
  await assert.rejects(D.downloadToFile({
    destAbs: dest, size: data.length,
    fetch: async (onChunk) => s.getObject(h, { onChunk }),
  }));
  await waitFor(() => disconnected, 2000);
  assert.equal(fs.existsSync(dest), false);
  assert.equal(fs.statSync(`${dest}.part`).size, 900 * 1024);

  cam.failDownloadAfterBytes = null;
  const s2 = new PtpIpSession({ host: '127.0.0.1', port: cam.port });
  await s2.connect({ guidHex: r.guidHex });
  const progress = [];
  const res = await D.downloadToFile({
    destAbs: dest, size: data.length,
    fetch: async (onChunk) => s2.getObject(h, { onChunk }),
    onProgress: (b, t) => progress.push([b, t]),
  });
  assert.equal(res.size, data.length);
  assert.deepEqual(fs.readFileSync(dest), data);
  assert.equal(progress[progress.length - 1][0], data.length);
  assert.equal(fs.existsSync(`${dest}.part`), false);
  fs.rmSync(dir, { recursive: true, force: true });
  await s2.shutdown();
  await cam.stop();
});

test('3 台相机同时在线，各自 ObjectAdded 并发下载互不影响', async () => {
  const cams = [new FakeCamera({ name: 'Nikon Z6II', serial: 'SN1', pin: '1111' }),
    new FakeCamera({ name: 'Nikon Z7', serial: 'SN2', pin: '2222' }),
    new FakeCamera({ name: 'Nikon Z9', serial: 'SN3', pin: '3333' })];
  for (const c of cams) await c.start();
  const sessions = cams.map((c) => new PtpIpSession({ host: '127.0.0.1', port: c.port }));
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'nmp-3cam-'));
  await Promise.all(sessions.map((s, i) => s.connect({ pin: cams[i].pin })));
  const hs = cams.map((c, i) => c.addObject(`DSC_100${i}.JPG`, 512 * 1024, { readyAfterMs: 50 }));
  const results = await Promise.all(sessions.map(async (s, i) => {
    const evs = [];
    s.onEvent = (e) => evs.push(e);
    cams[i].emitObjectAdded(hs[i], 20);
    await s.pollEvents();
    await waitFor(() => evs.some((e) => e.eventCode === F.PTP.ObjectAdded), 2000);
    await waitFor(async () => (await s.getObjectInfo(hs[i])).ready, 2000);
    const dest = path.join(dir, `cam${i}.jpg`);
    return D.downloadToFile({ destAbs: dest, size: 512 * 1024, fetch: async (onChunk) => s.getObject(hs[i], { onChunk }) });
  }));
  for (const [i, res] of results.entries()) {
    assert.deepEqual(fs.readFileSync(res.destAbs), cams[i].objects.get(hs[i]).data);
  }
  fs.rmSync(dir, { recursive: true, force: true });
  await Promise.all(sessions.map((s) => s.shutdown()));
  await Promise.all(cams.map((c) => c.stop()));
});

test('一台相机断线不影响其余相机会话', async () => {
  const a = new FakeCamera({ pin: '1234', serial: 'A' });
  const b = new FakeCamera({ pin: '1234', serial: 'B' });
  await a.start(); await b.start();
  const sa = new PtpIpSession({ host: '127.0.0.1', port: a.port });
  const sb = new PtpIpSession({ host: '127.0.0.1', port: b.port });
  await sa.connect({ pin: '1234' }); await sb.connect({ pin: '1234' });
  let aDropped = false;
  sa.onDisconnect = () => { aDropped = true; };
  a.dropConnections();
  await waitFor(() => aDropped, 2000);
  assert.ok(Array.isArray(await sb.getObjectHandles()));
  await sb.shutdown(); await sa.shutdown();
  await a.stop(); await b.stop();
});
