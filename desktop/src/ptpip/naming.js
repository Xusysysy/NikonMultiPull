'use strict';
/** 文件命名、去重键、续传偏移、目录日期——纯逻辑，Electron 与 Node 测试共用 */
const crypto = require('node:crypto');
const path = require('node:path');

/** 去重键：cameraUniqueId|objectHandle|filename|size */
function dedupeKey({ cameraId, handle, filename, size }) {
  return `${cameraId}|${handle}|${filename}|${size}`;
}

/** 清理文件名中的非法字符，保持原始名可辨识 */
function sanitizeName(name) {
  const base = String(name || 'unnamed').replace(/[\\/:*?"<>|\u0000-\u001f]/g, '_').trim();
  return base.length ? base : 'unnamed';
}

/** 拆成 stem/ext（保留多段扩展名如 .JPG、.NEF；不把 ".hidden" 当扩展名） */
function splitExt(filename) {
  const clean = sanitizeName(filename);
  const idx = clean.lastIndexOf('.');
  if (idx <= 0) return { stem: clean, ext: '' };
  return { stem: clean.slice(0, idx), ext: clean.slice(idx) };
}

function cameraDirName(camera) {
  const s = sanitizeName(camera.name || camera.serial || 'camera');
  return `${s}_${sanitizeName(camera.serial || camera.id || 'unknown')}`.replace(/\s+/g, '_');
}

function dateDir(ms = Date.now()) {
  const d = new Date(ms);
  const p = (n) => String(n).padStart(2, '0');
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())}`;
}

/**
 * 目标相对路径：NikonMultiPull/<cameraName>/<yyyy-MM-dd>/<originalName>_<cameraId>.<ext>
 * 注意按 PROMPT 的示例 `<originalName>_<cameraId>.<ext>`：cameraId 插入到扩展名之前。
 */
function buildBaseName(originalName, cameraId) {
  const { stem, ext } = splitExt(originalName);
  // cameraId 可能是 `10.234.123.133:15740` 这类含 ':' 的 id：必须清洗，否则 Windows 无法重命名
  return `${stem}_${sanitizeName(cameraId)}${ext}`;
}

/**
 * 解决冲突：若 exists(relPath) 为真，则依次尝试 _1、_2 ...
 * @param {(relPath:string)=>boolean} exists
 */
function resolveConflict(relDir, baseName, exists) {
  const { stem, ext } = splitExt(baseName);
  let candidate = path.posix.join(relDir, baseName);
  let n = 0;
  while (exists(candidate)) {
    n += 1;
    candidate = path.posix.join(relDir, `${stem}_${n}${ext}`);
  }
  return { relPath: candidate, suffix: n };
}

function targetRelPath(camera, info, ms = Date.now(), exists = () => false, singleFolder = false) {
  const base = buildBaseName(info.filename, camera.id);
  // 多机照片传到同一个文件夹：忽略机器与日期差异，直接平铺到保存目录
  if (singleFolder) return resolveConflict('', base, exists);
  const relDir = path.posix.join('NikonMultiPull', cameraDirName(camera), dateDir(ms));
  return resolveConflict(relDir, base, exists);
}

function sha256File(buf) {
  return crypto.createHash('sha256').update(buf).digest('hex');
}

module.exports = {
  dedupeKey, sanitizeName, splitExt, cameraDirName, dateDir, buildBaseName,
  resolveConflict, targetRelPath, sha256File,
};
