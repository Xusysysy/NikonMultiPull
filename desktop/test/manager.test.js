'use strict';
/**
 * CameraManager 级测试（真机同款模型）：
 *  - 连接就绪后一直挂起 0x9010（不依赖 ObjectAdded 事件）→ 队列里的照片自动下载
 *  - 多相机：每台独立连接/队列/重连；一台掉线或停机不影响其它相机
 *  - 相机掉线重连（模拟关机再开机）：自动重连后继续收图
 *  - 下载中断（连接被复位）→ 自动重连 → 相机重新入队 → .part 断点续传 → 完整落盘
 *  - 同名文件不覆盖（_1 后缀）
 */
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { CameraManager } = require('../src/main/manager');
const { FakeCamera } = require('../src/server/fake-camera');

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
async function waitFor(fn, timeoutMs = 10000, step = 50) {
  const t0 = Date.now();
  for (;;) {
    const v = await fn();
    if (v) return v;
    if (Date.now() - t0 > timeoutMs) throw new Error('waitFor 超时');
    await sleep(step);
  }
}

function setup() {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'nmp-mgr-'));
  const saveDir = path.join(dir, 'saved');
  fs.mkdirSync(saveDir, { recursive: true });
  const stateFile = path.join(dir, 'state.json');
  const manager = new CameraManager({ saveDir, stateFile });
  manager.updateSettings({ reconnectBackoffMs: [100, 200, 400], chunkBytes: 1024 * 1024, objectNotReadyRetries: 6, objectNotReadyBackoffMs: 50 });
  return { dir, saveDir, stateFile, manager };
}
const readRec = (dir, rel) => fs.readFileSync(path.join(dir, rel));
const recs = (manager) => [...manager.records.values()];

test('多相机：3 台同时在线，各自新照片并发自动下载（不依赖 ObjectAdded 事件）', async () => {
  const { dir, saveDir, manager } = setup();
  const cams = [0, 1, 2].map((i) => new FakeCamera({ name: `Nikon Z6III #${i + 1}`, serial: `SN-${i + 1}` }));
  for (const c of cams) await c.start();
  await manager.start();
  const actors = cams.map((c, i) => manager.addCamera({ host: '127.0.0.1', port: c.port, name: c.name, serial: c.serial, id: `cam-${i + 1}` }));
  try {
    for (const a of actors) await a.pair();
    await waitFor(() => actors.every((a) => a.state === 'ONLINE'), 8000);
    // 只入队，不推 ObjectAdded：验证 0x9010 常驻挂起能直接取到
    const handles = cams.map((c, i) => c.addObject(`DSC_100${i}.NEF`, 400 * 1024 + i * 777));
    await waitFor(() => recs(manager).filter((r) => r.status === 'DONE').length === 3, 15000);
    for (let i = 0; i < 3; i++) {
      const rec = recs(manager).find((r) => r.cameraId === `cam-${i + 1}` && r.status === 'DONE');
      assert.ok(rec, `cam-${i + 1} 应有 DONE 记录`);
      assert.ok(rec.finalPath.endsWith(`DSC_100${i}_cam-${i + 1}.NEF`), rec.finalPath);
      assert.deepEqual(readRec(saveDir, rec.finalPath), cams[i].objects.get(handles[i]).data);
    }
    assert.equal(actors[0].stats.downloaded, 1);
    assert.equal(actors[1].stats.downloaded, 1);
    assert.equal(actors[2].stats.downloaded, 1);
  } finally {
    await manager.stop();
    for (const c of cams) await c.stop().catch(() => {});
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('多相机：一台掉线/关机不影响其它相机；重新上线后自动重连并继续收图', async () => {
  const { dir, saveDir, manager } = setup();
  const cams = [0, 1, 2].map((i) => new FakeCamera({ name: `Nikon Z6III #${i + 1}`, serial: `SN-${i + 1}` }));
  for (const c of cams) await c.start();
  const ports = cams.map((c) => c.port);
  await manager.start();
  const actors = cams.map((c, i) => manager.addCamera({ host: '127.0.0.1', port: c.port, name: c.name, serial: c.serial, id: `cam-${i + 1}` }));
  let cam1b = null;
  try {
    for (const a of actors) await a.pair();
    await waitFor(() => actors.every((a) => a.state === 'ONLINE'), 8000);

    // 相机 1 掉电：停掉 fake（连接被断开，之后 15740 端口不再监听）
    await cams[0].stop();
    await waitFor(() => actors[0].state !== 'ONLINE', 5000);
    assert.equal(actors[1].state, 'ONLINE');
    assert.equal(actors[2].state, 'ONLINE');

    // 其余相机照常工作
    const h2 = cams[1].addObject('DSC_2001.NEF', 128 * 1024);
    await waitFor(() => recs(manager).some((r) => r.cameraId === 'cam-2' && r.status === 'DONE'), 8000);
    const rec2 = recs(manager).find((r) => r.cameraId === 'cam-2' && r.status === 'DONE');
    assert.deepEqual(readRec(saveDir, rec2.finalPath), cams[1].objects.get(h2).data);

    // 相机 1 "重新开机"：同端口起一个新的 fake（配对模式接受已保存 GUID）
    cam1b = new FakeCamera({ name: 'Nikon Z6III #1', serial: 'SN-1' });
    await cam1b.start(ports[0]);
    await waitFor(() => actors[0].state === 'ONLINE', 10000);
    const h1 = cam1b.addObject('DSC_2002.NEF', 96 * 1024);
    await waitFor(() => recs(manager).some((r) => r.cameraId === 'cam-1' && r.status === 'DONE'), 8000);
    const rec1 = recs(manager).find((r) => r.cameraId === 'cam-1' && r.status === 'DONE');
    assert.deepEqual(readRec(saveDir, rec1.finalPath), cam1b.objects.get(h1).data);
  } finally {
    await manager.stop();
    for (const c of cams) await c.stop().catch(() => {});
    if (cam1b) await cam1b.stop().catch(() => {});
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('下载中断（连接被相机复位）→ 自动重连 → 相机重新入队 → .part 断点续传完成', async () => {
  const { dir, saveDir, manager } = setup();
  const cam = new FakeCamera({ name: 'Nikon Z6III', serial: 'SN-RESUME' });
  await cam.start();
  await manager.start();
  const actor = manager.addCamera({ host: '127.0.0.1', port: cam.port, name: cam.name, serial: cam.serial, id: 'cam-r' });
  try {
    await actor.pair();
    await waitFor(() => actor.state === 'ONLINE', 8000);
    const size = 1536 * 1024;
    const h = cam.addObject('DSC_RESUME.NEF', size);
    const original = Buffer.from(cam.objects.get(h).data);
    cam.failDownloadAfterBytes = 900 * 1024; // 读到 900KB 后连接被复位（模拟相机断开）
    await waitFor(() => recs(manager).some((r) => r.cameraId === 'cam-r' && r.status === 'DONE'), 20000);
    const rec = recs(manager).find((r) => r.cameraId === 'cam-r' && r.status === 'DONE');
    const file = path.join(saveDir, rec.finalPath);
    assert.equal(fs.statSync(file).size, size);
    assert.deepEqual(fs.readFileSync(file), original);
    assert.equal(fs.existsSync(`${file}.part`), false, '完成后不应残留 .part');
    assert.ok((rec.attempts || 0) >= 1, '应经历至少一次中断');
  } finally {
    await manager.stop();
    await cam.stop().catch(() => {});
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('同名文件冲突：两次不同 handle 的 same.jpg 各自落盘（_1 后缀，不覆盖）', async () => {
  const { dir, saveDir, manager } = setup();
  const cam = new FakeCamera({ name: 'Nikon Z6III', serial: 'SN-C' });
  await cam.start();
  await manager.start();
  const actor = manager.addCamera({ host: '127.0.0.1', port: cam.port, name: cam.name, serial: cam.serial, id: 'cam-c' });
  try {
    await actor.pair();
    await waitFor(() => actor.state === 'ONLINE', 8000);
    const h1 = cam.addObject('same.jpg', 10 * 1024);
    const h2 = cam.addObject('same.jpg', 12 * 1024);
    await waitFor(() => recs(manager).filter((r) => r.cameraId === 'cam-c' && r.status === 'DONE').length === 2, 10000);
    const done = recs(manager).filter((r) => r.cameraId === 'cam-c' && r.status === 'DONE');
    const paths = done.map((r) => r.finalPath).sort();
    assert.equal(paths.length, 2);
    assert.ok(paths.some((p) => p.endsWith('same_cam-c.jpg')), paths.join(','));
    assert.ok(paths.some((p) => p.endsWith('same_cam-c_1.jpg')), paths.join(','));
    assert.deepEqual(readRec(saveDir, done.find((r) => r.finalPath.endsWith('same_cam-c.jpg')).finalPath), cam.objects.get(h1).data);
    assert.deepEqual(readRec(saveDir, done.find((r) => r.finalPath.endsWith('same_cam-c_1.jpg')).finalPath), cam.objects.get(h2).data);
  } finally {
    await manager.stop();
    await cam.stop().catch(() => {});
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('去重：同一队列项重复下发（相机重发同一 handle/文件）不会重复下载', async () => {
  const { dir, saveDir, manager } = setup();
  const cam = new FakeCamera({ name: 'Nikon Z6III', serial: 'SN-D' });
  await cam.start();
  await manager.start();
  const actor = manager.addCamera({ host: '127.0.0.1', port: cam.port, name: cam.name, serial: cam.serial, id: 'cam-d' });
  try {
    await actor.pair();
    await waitFor(() => actor.state === 'ONLINE', 8000);
    const h = cam.addObject('dup.jpg', 32 * 1024);
    await waitFor(() => recs(manager).filter((r) => r.cameraId === 'cam-d' && r.status === 'DONE').length === 1, 8000);
    const rec = recs(manager).find((r) => r.cameraId === 'cam-d' && r.status === 'DONE');
    // 再往队列里塞一次同一对象（模拟相机重发已下完的项）：应识别为已下载并跳过
    cam.queue.push(h);
    await sleep(1500);
    assert.equal(recs(manager).filter((r) => r.cameraId === 'cam-d' && r.status === 'DONE').length, 1);
    assert.equal(actor.stats.downloaded, 1);
    assert.equal(fs.statSync(path.join(saveDir, rec.finalPath)).size, 32 * 1024);
  } finally {
    await manager.stop();
    await cam.stop().catch(() => {});
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('单文件夹模式：忽略机器与日期，照片直接平铺到保存目录根', async () => {
  const { dir, saveDir, manager } = setup();
  manager.updateSettings({ singleFolder: true });
  const cam = new FakeCamera({ name: 'Nikon Z6III', serial: 'SN-FLAT' });
  await cam.start();
  await manager.start();
  const actor = manager.addCamera({ host: '127.0.0.1', port: cam.port, name: cam.name, serial: cam.serial, id: '10.234.123.133:15740' });
  try {
    await actor.pair();
    await waitFor(() => actor.state === 'ONLINE', 8000);
    const h = cam.addObject('DSC_0700.NEF', 64 * 1024);
    await waitFor(() => recs(manager).some((r) => r.status === 'DONE'), 15000);
    const done = recs(manager).find((r) => r.status === 'DONE');
    // 平铺：没有相机/日期子目录，文件名中的 cameraId 冒号被清洗
    assert.equal(done.finalPath, 'DSC_0700_10.234.123.133_15740.NEF');
    assert.ok(fs.existsSync(path.join(saveDir, done.finalPath)));
    assert.deepEqual(fs.readFileSync(path.join(saveDir, done.finalPath)), cam.objects.get(h).data);
  } finally {
    await manager.stop(); await cam.stop().catch(() => {}); fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('丢弃队列：窗口内入队的照片读出但不保存，窗口过期后恢复正常下载', async () => {
  const { dir, saveDir, manager } = setup();
  const cam = new FakeCamera({ name: 'Nikon Z6III', serial: 'SN-DROP' });
  await cam.start();
  await manager.start();
  const actor = manager.addCamera({ host: '127.0.0.1', port: cam.port, name: cam.name, serial: cam.serial, id: 'cam-drop' });
  try {
    await actor.pair();
    await waitFor(() => actor.state === 'ONLINE', 8000);
    const before = cam.stats.partialReads;
    assert.equal(actor.discardQueue(), true);
    cam.addObject('drop1.jpg', 40 * 1024);
    cam.addObject('drop2.jpg', 44 * 1024);
    await waitFor(() => cam.stats.partialReads >= before + 2, 15000);
    assert.equal(recs(manager).filter((r) => r.status === 'DONE').length, 0, '丢弃窗口内不应保存');
    await sleep(4600); // 等丢弃窗口过期
    const h3 = cam.addObject('keep.jpg', 48 * 1024);
    await waitFor(() => recs(manager).some((r) => r.status === 'DONE'), 15000);
    const done = recs(manager).filter((r) => r.status === 'DONE');
    assert.equal(done.length, 1);
    assert.ok(done[0].finalPath.endsWith('keep_cam-drop.jpg'));
    assert.deepEqual(fs.readFileSync(path.join(saveDir, done[0].finalPath)), cam.objects.get(h3).data);
  } finally {
    await manager.stop(); await cam.stop().catch(() => {}); fs.rmSync(dir, { recursive: true, force: true });
  }
});
