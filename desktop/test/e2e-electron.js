'use strict';
/**
 * Electron E2E（桌面端新 UI，无仿真入口）：
 * 测试进程内启动一台 Fake 相机（绑定 0.0.0.0:15740）→ 打开 App → 添加设备引导（下一步 → 开始搜索 → 选择在线设备）→
 * 配对/连接成功回到设备页 → Fake 相机入队照片 → 自动回传落盘 → 设置开启「多机照片传到同一个文件夹」→ 平铺保存 →
 * 丢弃队列 → 丢弃窗口内入队的照片不保存 → 移除设备二次确认。
 * 运行：node test/e2e-electron.js
 */
const { _electron: electron } = require('playwright');
const path = require('node:path');
const fs = require('node:fs');
const os = require('node:os');
const crypto = require('node:crypto');
const { FakeCamera } = require('../src/server/fake-camera');

const OUT = path.join(os.tmpdir(), 'nmp-e2e-downloads');
const USER_DATA = path.join(os.tmpdir(), 'nmp-e2e-userdata');
fs.rmSync(OUT, { recursive: true, force: true });
fs.rmSync(USER_DATA, { recursive: true, force: true });
fs.mkdirSync(OUT, { recursive: true });

const localIps = Object.values(os.networkInterfaces()).flat()
  .filter((i) => i && i.family === 'IPv4' && !i.internal).map((i) => i.address);
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

function listFiles(dir, ext) {
  const out = [];
  (function walk(d) {
    for (const f of fs.readdirSync(d, { withFileTypes: true })) {
      const p = path.join(d, f.name);
      if (f.isDirectory()) walk(p); else if (p.toLowerCase().endsWith(ext)) out.push(p);
    }
  })(dir);
  return out;
}
async function waitFor(fn, timeoutMs = 20000, step = 300) {
  const t0 = Date.now();
  for (;;) {
    const v = await fn();
    if (v) return v;
    if (Date.now() - t0 > timeoutMs) return null;
    await sleep(step);
  }
}

(async () => {
  const cam = new FakeCamera({ name: 'Nikon Z6III 仿真', serial: 'E2E-1' });
  await cam.start(15740, '0.0.0.0');

  const app = await electron.launch({
    executablePath: path.join(__dirname, '..', 'node_modules', 'electron', 'dist', 'electron.exe'),
    args: [path.join(__dirname, '..'), `--user-data-dir=${USER_DATA}`],
  });
  const page = await app.firstWindow();
  page.on('pageerror', (e) => console.error('[pageerror]', e.message));
  await page.waitForSelector('#deviceRows');
  await page.waitForFunction(() => !!window.nmp, null, { timeout: 5000 });
  await page.evaluate((dir) => window.nmp.updateSettings({ saveDir: dir, cameraPort: 15740 }), OUT);

  // 1) 添加设备引导：＋ 添加设备 → 下一步 → 开始搜索 → 选择在线设备
  await page.click('.nav-btn[data-nav="wizard"]');
  await page.click('#wizNext');
  await page.click('#wizSearch');
  await page.waitForSelector('.found-item', { timeout: 40000 });
  const items = await page.$$eval('.found-item', (els) => els.map((e) => e.textContent.trim()));
  console.log('FOUND', JSON.stringify(items));
  let picked = false;
  for (const ip of localIps) {
    const idx = items.findIndex((t) => t.includes(ip));
    if (idx >= 0) { await page.locator('.found-item').nth(idx).click(); picked = true; break; }
  }
  if (!picked) throw new Error('扫描结果中未找到本机 IP（Fake 相机 0.0.0.0:15740）');
  // 2) 等待连接成功并自动回到设备页
  await page.waitForFunction(() => document.querySelector('#viewDevices').classList.contains('active') && document.querySelectorAll('.trow').length >= 1, null, { timeout: 40000 });
  await page.waitForFunction(() => document.querySelector('.trow .badge')?.classList.contains('ONLINE'), null, { timeout: 20000 });
  console.log('DEVICE_ONLINE');

  // 3) 相机入队照片 → 自动回传落盘
  const h1 = cam.addObject('DSC_9001.NEF', 2 * 1024 * 1024);
  const f1 = await waitFor(async () => listFiles(OUT, '.nef').find((p) => p.includes('DSC_9001')), 20000);
  if (!f1) throw new Error('DSC_9001 未落盘');
  const orig1 = Buffer.from(cam.objects.get(h1).data);
  if (crypto.createHash('sha256').update(fs.readFileSync(f1)).digest('hex') !== crypto.createHash('sha256').update(orig1).digest('hex')) throw new Error('DSC_9001 内容不一致');
  console.log('DOWNLOADED', path.relative(OUT, f1));

  // 4) 设置：多机照片传到同一个文件夹 → 平铺到保存目录根
  await page.click('.nav-btn[data-nav="settings"]');
  await page.check('#chkSingleFolder');
  await sleep(400);
  cam.addObject('DSC_9002.NEF', 256 * 1024);
  const f2 = await waitFor(async () => listFiles(OUT, '.nef').find((p) => p.includes('DSC_9002')), 20000);
  if (!f2) throw new Error('DSC_9002 未落盘');
  if (path.dirname(f2) !== OUT) throw new Error(`单文件夹模式下应平铺到保存目录根，实际: ${path.relative(OUT, f2)}`);
  console.log('SINGLE_FOLDER_OK', path.relative(OUT, f2));

  // 5) 丢弃队列：窗口内入队的照片读出但不保存
  await page.click('.nav-btn[data-nav="devices"]');
  const before = listFiles(OUT, '.nef').length;
  await page.click('.trow [data-act="discard"]');
  cam.addObject('DSC_9003.NEF', 1024 * 1024);
  await sleep(2200);
  if (listFiles(OUT, '.nef').some((p) => p.includes('DSC_9003'))) throw new Error('丢弃窗口内的照片不应保存');
  // 等丢弃窗口过期后恢复正常下载
  await sleep(4800);
  cam.addObject('DSC_9004.NEF', 128 * 1024);
  const f4 = await waitFor(async () => listFiles(OUT, '.nef').find((p) => p.includes('DSC_9004')), 20000);
  if (!f4) throw new Error('丢弃窗口过期后新照片应正常落盘');
  if (listFiles(OUT, '.nef').length !== before + 1) throw new Error('丢弃后文件数应为 before+1');
  console.log('DISCARD_OK');

  // 6) 移除设备：二次确认
  page.once('dialog', (d) => d.accept());
  await page.click('.trow [data-act="remove"]');
  await page.waitForFunction(() => document.querySelectorAll('.trow').length === 0, null, { timeout: 8000 });
  console.log('REMOVE_CONFIRM_OK');

  console.log('E2E_PASS');
  await app.close();
  await cam.stop();
})().catch(async (e) => { console.error('E2E_FAIL', e); process.exit(1); });
