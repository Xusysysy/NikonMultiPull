'use strict';
/**
 * Electron E2E（最简 UI）：启动 → 仿真相机 3 台 → 逐台配对 → 自动拉取预置照片 → 仿真拍摄 → 再拉取
 * 运行：node test/e2e-electron.js
 */
const { _electron: electron } = require('playwright');
const path = require('node:path');
const fs = require('node:fs');
const os = require('node:os');

const OUT = path.join(os.tmpdir(), 'nmp-e2e-downloads');
const USER_DATA = path.join(os.tmpdir(), 'nmp-e2e-userdata');
fs.rmSync(OUT, { recursive: true, force: true });
fs.rmSync(USER_DATA, { recursive: true, force: true });
fs.mkdirSync(OUT, { recursive: true });

const waitJpgs = async (page, n, timeoutMs) => {
  const deadline = Date.now() + timeoutMs;
  let jpgs = [];
  do {
    jpgs = [];
    (function walk(d) {
      for (const f of fs.readdirSync(d, { withFileTypes: true })) {
        const p = path.join(d, f.name);
        if (f.isDirectory()) walk(p); else if (p.toLowerCase().endsWith('.jpg')) jpgs.push(p);
      }
    })(OUT);
    if (jpgs.length >= n) return jpgs;
    await page.waitForTimeout(300);
  } while (Date.now() < deadline);
  return jpgs;
};

(async () => {
  const app = await electron.launch({
    executablePath: path.join(__dirname, '..', 'node_modules', 'electron', 'dist', 'electron.exe'),
    args: [path.join(__dirname, '..'), `--user-data-dir=${USER_DATA}`],
  });
  const page = await app.firstWindow();
  page.on('pageerror', (e) => console.error('[pageerror]', e.message));
  await page.waitForSelector('#cameraList');
  await page.waitForFunction(() => !!window.nmp, null, { timeout: 5000 });
  await page.evaluate((dir) => window.nmp.updateSettings({ saveDir: dir }), OUT);

  await page.click('#btnSim');
  await page.waitForFunction(() => document.querySelectorAll('.card').length === 3, null, { timeout: 8000 });
  for (let i = 0; i < 3; i++) {
    await page.locator('.card [data-act="pair"]').first().click();
    await page.click('#pinOk');
    await page.waitForFunction(() => document.querySelector('#modalPin').classList.contains('hidden'), null, { timeout: 15000 });
    await page.waitForTimeout(400);
  }
  // 3 台都应连上（ONLINE 或正在 DOWNLOADING）
  await page.waitForFunction(() => {
    const badges = [...document.querySelectorAll('.card .badge')];
    return badges.length === 3 && badges.every((b) => b.classList.contains('ONLINE') || b.classList.contains('DOWNLOADING'));
  }, null, { timeout: 20000 });

  // 配对后应自动从自动发送队列下载预置的 3 张照片（新模型：0x9010 常驻挂起，无需事件）
  let jpgs = await waitJpgs(page, 3, 30000);
  if (jpgs.length < 3) { console.error('E2E_FAIL: initial downloaded jpg < 3, got ' + jpgs.length); await app.close(); process.exit(1); }
  await page.waitForTimeout(800);
  await page.click('#btnShoot');
  jpgs = await waitJpgs(page, 6, 30000);
  console.log('E2E_DONE jpg=' + jpgs.length);
  for (const f of jpgs) console.log('  ' + path.relative(OUT, f) + ' ' + fs.statSync(f).size);
  console.log('SUMMARY: ' + (await page.textContent('#summary')));
  await app.close();
  if (jpgs.length < 6) { console.error('E2E_FAIL: downloaded jpg < 6'); process.exit(1); }
  console.log('E2E_PASS');
})().catch((e) => { console.error('E2E_FAIL', e); process.exit(1); });
