'use strict';
/**
 * 真机端到端验证（桌面端 CameraManager 全流程）：
 * 用已配对 GUID 连接相机 → 等待 ObjectAdded → 0x9010 取队列 → 0x1008 GetObjectInfo →
 * 0x101B 分块下载 → .part 续传 → 落盘；等所有队列项处理完再退出（不打断进行中的下载）。
 * 用法：node scripts/real-camera-wait.js [host] [port] [timeoutSec] [minDone]
 */
const path = require('node:path');
const fs = require('node:fs');
const os = require('node:os');
const crypto = require('node:crypto');
const { CameraManager } = require('../src/main/manager');

const HOST = process.argv[2] || '10.234.123.133';
const PORT = Number(process.argv[3] || 15740);
const TIMEOUT_SEC = Number(process.argv[4] || 120);
const MIN_DONE = Number(process.argv[5] || 1);
const guidHex = fs.readFileSync(path.join(__dirname, '..', '.pair-guid'), 'utf8').trim();
const outDir = path.join(__dirname, '..', 'out-real');
const stateFile = path.join(os.tmpdir(), `nmp-real-state-${Date.now()}.json`);
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

(async () => {
  console.log(`[real] 目标 ${HOST}:${PORT} guid=${guidHex.slice(0, 8)}… 保存目录=${outDir}`);
  const manager = new CameraManager({ saveDir: outDir, stateFile });
  manager.log = (level, msg, extra) => {
    const entry = { at: Date.now(), level, msg, extra };
    manager.logs.push(entry);
    console.log(`[${level}] ${msg}`);
  };
  manager.addCamera({ id: 'real-z6iii', host: HOST, port: PORT, name: 'Nikon Z6III', guidHex, paired: true });
  manager.save();
  await manager.start();

  const deadline = Date.now() + TIMEOUT_SEC * 1000;
  let lastCount = 0;
  let lastChange = Date.now();
  let doneRecs = [];
  while (Date.now() < deadline) {
    await sleep(300);
    const actors = [...manager.cameras.values()];
    doneRecs = [...manager.records.values()].filter((r) => r.status === 'DONE');
    const busy = actors.some((a) => a.pendingHints > 0 || a.retryHandles.length > 0 || a.workerRunning || a.state === 'DOWNLOADING' || a.state === 'CONNECTING');
    if (doneRecs.length !== lastCount) { lastCount = doneRecs.length; lastChange = Date.now(); }
    if (doneRecs.length >= MIN_DONE && !busy && Date.now() - lastChange > 2500) break;
  }
  if (!doneRecs.length) {
    console.log('[real] 超时：未收到新的照片（请确认相机在「连接到计算机」界面、自动发送开启，并用快门拍了一张）');
    await manager.stop();
    process.exit(2);
  }
  for (const done of doneRecs) {
    const file = path.join(manager.saveDir(), done.finalPath);
    const size = fs.existsSync(file) ? fs.statSync(file).size : -1;
    const sha = size > 0 ? crypto.createHash('sha256').update(fs.readFileSync(file)).digest('hex') : '';
    console.log(`[real] 自动拉取成功: ${done.finalPath} (${size} 字节) sha256=${sha}`);
    console.log(`[real] 记录: camera=${done.cameraId} handle=0x${Number(done.handle).toString(16)} file=${done.originalFilename}`);
  }
  const others = [...manager.records.values()].filter((r) => r.status !== 'DONE');
  for (const r of others) console.log(`[real] 未完成记录: ${r.originalFilename} status=${r.status} err=${r.error}`);
  await manager.stop();
  setTimeout(() => process.exit(0), 300);
})().catch((e) => { console.error('[real] ERR', e.stack || e); process.exit(1); });
