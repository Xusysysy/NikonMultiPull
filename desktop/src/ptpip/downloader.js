'use strict';
/**
 * 下载落盘引擎：分块写 .part → 完成后原子 rename；支持断点续传（.part 已有字节 + GetObject 重新拉取并丢弃前缀）。
 * 约定：GetObject 总是从对象开头返回数据（PTP 标准无 Range）；续传时丢弃已写入的部分。
 */
const fs = require('node:fs');
const fsp = require('node:fs/promises');
const path = require('node:path');
const crypto = require('node:crypto');

class StorageError extends Error {
  constructor(message, code = 'STORAGE_FAILED') { super(message); this.name = 'StorageError'; this.code = code; }
}

class InterruptedError extends Error {
  constructor(message = '下载中断') { super(message); this.name = 'InterruptedError'; this.code = 'DOWNLOAD_INTERRUPTED'; }
}

function sha256File(file) {
  return new Promise((resolve, reject) => {
    const h = crypto.createHash('sha256');
    const s = fs.createReadStream(file);
    s.on('data', (c) => h.update(c));
    s.on('error', reject);
    s.on('end', () => resolve(h.digest('hex')));
  });
}

/**
 * @param {object} opts
 * @param {string} opts.destAbs 目标绝对路径
 * @param {number} opts.size 期望对象大小（来自 ObjectInfo）
 * @param {(offset:number)=>Promise<{total:number}>} opts.fetch
 *        fetch(dropPrefix) 调用方发起 GetObject：必须先调用返回的 onChunk 写入；dropPrefix 为 .part 已有字节
 * @param {(bytes:number, total:number)=>void} [opts.onProgress]
 */
async function downloadToFile({ destAbs, size, fetch, onProgress }) {
  const partAbs = `${destAbs}.part`;
  await fsp.mkdir(path.dirname(destAbs), { recursive: true });
  let offset = 0;
  try {
    const st = await fsp.stat(partAbs);
    if (st.isFile() && st.size > 0 && st.size < size) offset = st.size; // 断点续传
    else if (st.size > size) await fsp.rm(partAbs, { force: true });
    else if (st.size === size) offset = size;
  } catch { /* 没有 .part */ }

  if (offset < size) {
    let written = offset;
    // 用 'r+' 打开（文件不存在则先创建），并用 position 显式写到 offset，保证续传落点正确
    const handle = await fsp.open(partAbs, offset > 0 ? 'r+' : 'w+');
    try {
      await handle.truncate(offset); // 防御性截断到最后确认的偏移（可能上一轮只写了一部分）
      let drop = offset;
      const result = await fetch(async (chunk) => {
        // chunk 是 Buffer 的 subarray 视图：必须指定长度，否则 handle.write 会写到整个底层 ArrayBuffer
        if (drop > 0) {
          if (chunk.length <= drop) { drop -= chunk.length; return; }
          chunk = chunk.subarray(drop);
          drop = 0;
        }
        if (chunk.length > 0) await handle.write(chunk, 0, chunk.length, written);
        written += chunk.length;
        onProgress?.(written, size);
      });
      const startTotal = result?.total ?? size;
      if (written !== size) {
        throw new InterruptedError(`数据长度不符：期望 ${size}，实得 ${written}（startTotal=${startTotal}）`);
      }
    } finally {
      await handle.close();
    }
  }

  // 原子重命名（同目录 rename 覆盖目标不安全：我们保证不含已存在目标；由命名模块冲突处理）
  try {
    await fsp.rename(partAbs, destAbs);
  } catch (e) {
    throw new StorageError(`重命名失败: ${e.message}`);
  }
  return { destAbs, size, sha256: await sha256File(destAbs) };
}

/** 原子写 JSON（写临时文件再重命名） */
async function atomicWriteJson(file, obj) {
  const tmp = `${file}.${process.pid}.tmp`;
  await fsp.mkdir(path.dirname(file), { recursive: true });
  await fsp.writeFile(tmp, JSON.stringify(obj, null, 2), 'utf8');
  await fsp.rename(tmp, file);
}

module.exports = { downloadToFile, sha256File, atomicWriteJson, StorageError, InterruptedError };
