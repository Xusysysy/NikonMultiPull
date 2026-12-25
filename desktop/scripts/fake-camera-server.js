'use strict';
/**
 * 独立 Fake PTP/IP 相机服务器（真机不在手边时用于验证 tools/nikon_pull.py 等客户端）。
 * 用法：node scripts/fake-camera-server.js [port=15740] [size=2621440] [file=DSC_9001.NEF] [delayMs=2500] [lifetimeMs=60000]
 * 行为：监听 127.0.0.1:port（配对模式，任何新 GUID 均可 0x952B→0x935A 配对）；
 *       启动后 delayMs 毫秒往自动发送队列放一张照片并推 ObjectAdded。
 */
const crypto = require('node:crypto');
const { FakeCamera } = require('../src/server/fake-camera');

const port = Number(process.argv[2] || 15740);
const size = Number(process.argv[3] || 2621440);
const filename = process.argv[4] || 'DSC_9001.NEF';
const delayMs = Number(process.argv[5] || 2500);
const lifetimeMs = Number(process.argv[6] || 60000);

(async () => {
  const cam = new FakeCamera({ name: 'Nikon Z6III(仿真)', serial: 'FAKE-PY-1' });
  await cam.start(port);
  const h = cam.addObject(filename, size, { readyAfterMs: 300 });
  const sha = crypto.createHash('sha256').update(cam.objects.get(h).data).digest('hex');
  console.log(`[fake] listening 127.0.0.1:${cam.port} name=${cam.name} handle=0x${h.toString(16)} file=${filename} size=${size} sha256=${sha}`);
  setTimeout(() => { console.log(`[fake] emitObjectAdded handle=0x${h.toString(16)}`); cam.emitObjectAdded(h, 100); }, delayMs);
  setTimeout(async () => { await cam.stop(); console.log('[fake] bye'); process.exit(0); }, lifetimeMs);
})().catch((e) => { console.error('[fake] ERR', e); process.exit(1); });
