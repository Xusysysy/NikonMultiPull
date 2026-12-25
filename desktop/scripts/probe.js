'use strict';
/** 探针 CLI：验证 PTP/IP（配对 / GetEvent / ObjectAdded / GetObjectInfo / GetObject）
 *  用法：node scripts/probe.js --fake [--pin 1234] [--size 1048576]
 *        node scripts/probe.js --host 192.168.1.50 [--port 15740] [--pin 1234] [--download C:\out]
 */
const path = require('node:path');
const fs = require('node:fs');
const F = require('../src/ptpip/frames');
const { PtpIpSession } = require('../src/ptpip/session');
const { FakeCamera } = require('../src/server/fake-camera');
const N = require('../src/ptpip/naming');

function arg(name, def) {
  const i = process.argv.indexOf(`--${name}`);
  if (i < 0) return def;
  const v = process.argv[i + 1];
  return v && !v.startsWith('--') ? v : true;
}

(async () => {
  const useFake = !!arg('fake', false);
  const pin = arg('pin', null);
  const size = Number(arg('size', 256 * 1024));
  const outDir = arg('download', null);
  let host = arg('host', null);
  let port = Number(arg('port', 15740));
  let cam = null;
  if (useFake) {
    cam = new FakeCamera({ name: 'Nikon Z6II (Fake)', serial: 'FAKE-0001', pin: pin || '1234' });
    await cam.start(0);
    host = '127.0.0.1'; port = cam.port;
    const h = cam.addObject('DSC_0001.JPG', size, { readyAfterMs: 300 });
    cam.emitObjectAdded(h, 200);
    console.log(`[fake] 相机已启动 ${host}:${port} pin=${cam.pin} 对象句柄=${h} 大小=${size}`);
  }
  if (!host) { console.error('需要 --fake 或 --host'); process.exit(2); }
  const session = new PtpIpSession({ host, port, log: (...a) => console.log('[log]', ...a) });
  session.onState = (s) => console.log(`[state] ${s}`);
  session.onEvent = (e) => console.log(`[event] code=0x${e.eventCode.toString(16)} params=${JSON.stringify(e.params)}`);
  try {
    const r = await session.connect(pin ? { pin, friendlyName: 'NikonMultiPull-probe' } : {});
    console.log(`[ok] 会话就绪 camera="${r.friendlyName}" guid=${r.guidHex} pairedNow=${r.pairedNow}`);
    const handles = await session.getObjectHandles();
    console.log(`[handles] ${JSON.stringify(handles)}`);
    // 轮询 GetEvent 拿 ObjectAdded（最多 5 次）
    for (let i = 0; i < 5; i++) await session.pollEvents(1500);
    for (const h of handles) {
      let info = await session.getObjectInfo(h);
      let tries = 0;
      while (!info.ready && tries < 5) {
        await new Promise((res) => setTimeout(res, 300 * (tries + 1)));
        info = await session.getObjectInfo(h);
        tries++;
      }
      if (!info.ready) { console.log(`[info] handle=${h} 未就绪，放弃`); continue; }
      console.log(`[info] handle=${h} name=${info.info.filename} size=${info.info.size}`);
      if (outDir) {
        const D = require('../src/ptpip/downloader');
        fs.mkdirSync(outDir, { recursive: true });
        const target = N.targetRelPath({ id: r.guidHex.slice(0, 8), name: r.friendlyName }, { filename: info.info.filename, size: info.info.size }).relPath;
        const dest = path.join(outDir, target);
        const res = await D.downloadToFile({ destAbs: dest, size: info.info.size, fetch: async (onChunk) => session.getObject(h, { onChunk }) });
        console.log(`[download] ${dest} ${res.size} bytes sha256=${res.sha256.slice(0, 16)}`);
      }
    }
  } catch (e) {
    console.error(`[fail] ${e.code || ''} ${e.message}`);
    process.exitCode = 1;
  } finally {
    await session.shutdown();
    if (cam) await cam.stop();
  }
})();
