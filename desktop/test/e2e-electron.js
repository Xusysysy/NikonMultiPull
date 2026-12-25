'use strict';
/**
 * Electron E2E：启动应用 → 仿真 3 台相机 → 逐台 PIN 配对 → 拍新照片 → 验证自动下载落盘
 * 运行：node test/e2e-electron.js（需要先 npm i，Electron 二进制已就绪）
 */
const { _electron: electron } = require('playwright');
const path = require('node:path');
const fs = require('node:fs');
const os = require('node:os');

const OUT = path.join(os.tmpdir(), 'nmp-e2e-downloads');
fs.rmSync(OUT, { recursive: true, force: true });
fs.mkdirSync(OUT, { recursive: true });

(async () => {
  const app = await electron.launch({
    executablePath: path.join(__dirname, '..', 'node_modules', 'electron', 'dist', 'electron.exe'),
    args: [path.join(__dirname, '..')],
  });
  const page = await app.firstWindow();
  page.on('pageerror', (e) => console.error('[pageerror]', e.message));
  await page.waitForSelector('.tabs');
  await page.waitForTimeout(600);
  // 保存目录指向临时目录，避免污染用户图库
  await page.evaluate((dir) => window.nmp.updateSettings({ saveDir: dir }), OUT);
  await page.click('#btnSim');
  await page.waitForFunction(() => document.querySelectorAll('.card').length === 3, null, { timeout: 8000 });
  for (let i = 0; i < 3; i++) {
    await page.locator('.card [data-act="pair"]').first().click();
    await page.fill('#pinInput', '1234');
    await page.click('#pinOk');
    await page.waitForFunction(() => document.querySelector('#modalPin').classList.contains('hidden'), null, { timeout: 8000 });
    await page.waitForTimeout(2500);
  }
  await page.waitForFunction(() => [...document.querySelectorAll('.card .badge')].filter((b) => b.classList.contains('ONLINE')).length === 3, null, { timeout: 15000 });
  await page.click('#btnShoot');
  await page.waitForFunction(() => {
    const done = [...document.querySelectorAll('#recordsBody tr[data-key] .badge')].filter((b) => b.classList.contains('DONE'));
    return done.length >= 6;
  }, null, { timeout: 60000 });
  // 等待文件真正落盘（重命名完成后记录即为 DONE；这里再轮询确认，避免读取时序问题）
  let files = [];
  const deadline = Date.now() + 20000;
  do {
    files = [];
    (function walk(d) {
      for (const f of fs.readdirSync(d, { withFileTypes: true })) {
        const p = path.join(d, f.name);
        if (f.isDirectory()) walk(p); else files.push(p);
      }
    })(OUT);
    const jpgs = files.filter((f) => f.toLowerCase().endsWith('.jpg')); if (jpgs.length >= 6) break;
    await page.waitForTimeout(300);
  } while (Date.now() < deadline);
  console.log('E2E_DONE files=' + files.length);
  for (const f of files) console.log('  ' + path.relative(OUT, f) + ' ' + fs.statSync(f).size);
  console.log('SUMMARY: ' + (await page.textContent('#summary')));
  await app.close();
  const jpgs = files.filter((f) => f.toLowerCase().endsWith('.jpg'));
  console.log('JPG=' + jpgs.length + ' PART=' + files.filter((f) => f.endsWith('.part')).length);
  if (jpgs.length < 6) { console.error('E2E_FAIL: completed JPG < 6'); process.exit(1); }
  console.log('E2E_PASS');
})().catch((e) => { console.error('E2E_FAIL', e); process.exit(1); });
