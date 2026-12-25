'use strict';
/**
 * Nikon（Z6III 实测）PTP/IP 帧编解码 —— 小端（little-endian）实现。
 *
 * 实测结论（2026-12-25，Z6III "连接到计算机" 模式，固件界面显示 Z6_3_8026851）：
 *  - 所有整数字段均为小端：帧头 length(u32) + type(u32)、opcode(u16)、transactionId(u32)、
 *    StartData(tx u32 + total u32 + 0 u32)、Data/EndData(tx u32 + data)。
 *  - InitCommandRequest 载荷 = GUID(16) + 友好名(UTF-16LE, 以 0x0000 结尾) + u32(0x00010000)。
 *  - InitCommandAck 载荷 = connId(u32) + 相机 GUID(16) + 相机名(UTF-16LE, NUL 结尾) + 版本(u32)。
 *  - 配对：OpenSession 后调用厂商操作码 0x952B，再调用 0x935A(参数 0x2001)，相机会记住该 GUID。
 *  - "连接到计算机" 模式下卡片对象不可直接浏览（GetObjectInfo/GetObject → 0x200F AccessDenied），
 *    只能通过 0x9010(NEXT_TRANSFER) 取自动发送队列里的文件，再用 0x101B(GetPartialObject) 按偏移读取。
 *  - 事件通道需应答相机的 ProbeReq(type 13 → ProbeResp type 14)，否则相机会断开事件通道。
 */
const crypto = require('node:crypto');

const PTPIP = {
  InitCommandRequest: 0x00000001,
  InitCommandAck: 0x00000002,
  InitEventRequest: 0x00000003,
  InitEventAck: 0x00000004,
  InitFail: 0x00000005,
  OperationRequest: 0x00000006,
  OperationResponse: 0x00000007,
  Event: 0x00000008,
  StartData: 0x00000009,
  Data: 0x0000000a,
  Cancel: 0x0000000b,
  EndData: 0x0000000c,
  ProbeRequest: 0x0000000d,
  ProbeResponse: 0x0000000e,
};

const PTP = {
  GetDeviceInfo: 0x1001,
  OpenSession: 0x1002,
  CloseSession: 0x1003,
  GetStorageIDs: 0x1004,
  GetObjectHandles: 0x1007,
  GetObjectInfo: 0x1008,
  GetObject: 0x1009,
  GetPartialObject: 0x101b,
  // 尼康厂商操作码（实测）
  PairRequest: 0x952b,
  PairConfirm: 0x935a,
  NextTransfer: 0x9010,
  GetEvent: 0x90c7,
  // 响应码
  OK: 0x2001,
  GeneralError: 0x2002,
  SessionNotOpen: 0x2003,
  InvalidTransactionID: 0x2004,
  OperationNotSupported: 0x2005,
  ParameterNotSupported: 0x2006,
  IncompleteTransfer: 0x2007,
  InvalidStorageId: 0x2008,
  InvalidObjectHandle: 0x2009,
  DeviceBusy: 0x2019,
  AccessDenied: 0x200f,
  // 事件码
  ObjectAdded: 0x4002,
  ObjectRemoved: 0x4003,
  StoreAdded: 0x4004,
  StoreRemoved: 0x4005,
  DevicePropChanged: 0x4006,
  DeviceInfoChanged: 0x4008,
  CaptureComplete: 0x400d,
};

class PtpError extends Error {
  constructor(message, code) {
    super(message);
    this.name = 'PtpError';
    this.code = code;
  }
}

// ---------- 小端基础 ----------
function u16(v) { const b = Buffer.alloc(2); b.writeUInt16LE(Number(v) & 0xffff, 0); return b; }
function u32(v) { const b = Buffer.alloc(4); b.writeUInt32LE(Number(v) >>> 0, 0); return b; }
function readU16(b, off) { return b.readUInt16LE(off); }
function readU32(b, off) { return b.readUInt32LE(off); }

/** PTP 字符串：1 字节字符数（含结尾 NUL）+ UTF-16LE 字符 + 0x0000 */
function encodePtpString(str, withNul = true) {
  const chars = Array.from(String(str ?? ''));
  const count = chars.length + (withNul ? 1 : 0);
  const out = Buffer.alloc(1 + count * 2);
  out.writeUInt8(count, 0);
  let off = 1;
  for (const ch of chars) { out.writeUInt16LE(ch.charCodeAt(0), off); off += 2; }
  if (withNul) out.writeUInt16LE(0, off);
  return out;
}

function decodePtpString(buf, offset = 0) {
  if (offset >= buf.length) return { value: '', next: offset };
  const count = buf[offset];
  if (count === 0) return { value: '', next: offset + 1 };
  const chars = [];
  let off = offset + 1;
  for (let i = 0; i < count; i++) {
    if (off + 2 > buf.length) break;
    const c = buf.readUInt16LE(off);
    off += 2;
    if (c !== 0) chars.push(String.fromCharCode(c));
  }
  return { value: chars.join(''), next: off };
}

function wrap(type, payload) {
  return Buffer.concat([u32(payload.length + 8), u32(type), payload]);
}

function tryParsePacket(buf) {
  if (buf.length < 8) return null;
  const length = buf.readUInt32LE(0);
  if (length < 8) throw new PtpError(`非法包长度 ${length}`, 'BAD_LENGTH');
  if (length > 64 * 1024 * 1024) throw new PtpError(`包长度过大 ${length}`, 'BAD_LENGTH');
  if (buf.length < length) return null;
  return { length, type: buf.readUInt32LE(4), payload: buf.subarray(8, length), raw: buf.subarray(0, length) };
}

function splitPackets(buf) {
  const packets = [];
  let rest = buf;
  for (;;) {
    const p = tryParsePacket(rest);
    if (!p) break;
    packets.push(p);
    rest = rest.subarray(p.length);
  }
  return { packets, rest };
}

// ---------- 握手 ----------
/** 生成 16 字节 GUID：前缀 "NMP\1" + 12 字节随机（持久化后重复使用） */
function makeGuid(randomBytes) {
  const g = Buffer.alloc(16);
  g.writeUInt32BE(0x4e4d5001, 0);
  Buffer.from(randomBytes).copy(g, 4, 0, 12);
  return g;
}
function randomGuid() { return makeGuid(crypto.randomBytes(12)); }

/** InitCommandRequest 载荷：GUID(16) + UTF-16LE 名称 + NUL + u32 0x00010000 */
function encodeInitCommandRequest(guid, friendlyName) {
  if (guid.length !== 16) throw new PtpError('GUID 必须 16 字节', 'BAD_GUID');
  const name = Buffer.from(String(friendlyName ?? ''), 'utf16le');
  const payload = Buffer.concat([guid, name, Buffer.from([0, 0]), u32(0x00010000)]);
  return wrap(PTPIP.InitCommandRequest, payload);
}

function decodeInitCommandRequest(payload) {
  const guid = payload.subarray(0, 16);
  let end = 16;
  while (end + 1 < payload.length - 4 && !(payload[end] === 0 && payload[end + 1] === 0)) end += 2;
  const friendlyName = payload.subarray(16, end).toString('utf16le');
  const version = readU32(payload, payload.length - 4);
  return { guid, friendlyName, version };
}

function encodeInitCommandAck(connectionNumber, guid, friendlyName) {
  const name = Buffer.from(String(friendlyName ?? ''), 'utf16le');
  const payload = Buffer.concat([u32(connectionNumber), guid, name, Buffer.from([0, 0]), u32(0x00010000)]);
  return wrap(PTPIP.InitCommandAck, payload);
}

function decodeInitCommandAck(payload) {
  const connectionNumber = readU32(payload, 0);
  const guid = payload.subarray(4, 20);
  const tail = payload.subarray(payload.length - 4);
  const nameEnd = payload.length - 4;
  let end = 20;
  while (end + 1 < nameEnd && !(payload[end] === 0 && payload[end + 1] === 0)) end += 2;
  const friendlyName = payload.subarray(20, end).toString('utf16le');
  return { connectionNumber, guid, friendlyName, version: readU32(tail, 0) };
}

function encodeInitEventRequest(connectionNumber) { return wrap(PTPIP.InitEventRequest, u32(connectionNumber)); }
function decodeInitEventRequest(payload) { return { connectionNumber: readU32(payload, 0) }; }
function encodeInitEventAck() { return wrap(PTPIP.InitEventAck, Buffer.alloc(0)); }
function encodeInitFail(reason) { return wrap(PTPIP.InitFail, u32(reason)); }
function decodeInitFail(payload) { return { reason: payload.length >= 4 ? readU32(payload, 0) : 0 }; }
function encodeProbeRequest() { return wrap(PTPIP.ProbeRequest, Buffer.alloc(0)); }
function encodeProbeResponse() { return wrap(PTPIP.ProbeResponse, Buffer.alloc(0)); }

// ---------- 操作/数据/事件 ----------
/** 载荷：dataPhase(u32) + opcode(u16) + transactionId(u32) + params(u32...) */
function encodeOperationRequest(opcode, transactionId, params = [], dataPhase = 0) {
  const parts = [u32(dataPhase), u16(opcode), u32(transactionId)];
  for (const p of params) parts.push(u32(p));
  return wrap(PTPIP.OperationRequest, Buffer.concat(parts));
}
function decodeOperationRequest(payload) {
  const dataPhase = readU32(payload, 0);
  const opcode = readU16(payload, 4);
  const transactionId = readU32(payload, 6);
  const params = [];
  for (let off = 10; off + 4 <= payload.length; off += 4) params.push(readU32(payload, off));
  return { dataPhase, opcode, transactionId, params };
}

function encodeOperationResponse(responseCode, transactionId, params = []) {
  const parts = [u16(responseCode), u32(transactionId)];
  for (const p of params) parts.push(u32(p));
  return wrap(PTPIP.OperationResponse, Buffer.concat(parts));
}
function decodeOperationResponse(payload) {
  const responseCode = readU16(payload, 0);
  const transactionId = readU32(payload, 2);
  const params = [];
  for (let off = 6; off + 4 <= payload.length; off += 4) params.push(readU32(payload, off));
  return { responseCode, transactionId, params };
}

/** Event 载荷：code(u16) + tx(u32) + params(u32...) */
function encodeEvent(eventCode, transactionId, params = []) {
  const parts = [u16(eventCode), u32(transactionId)];
  for (const p of params) parts.push(u32(p));
  return wrap(PTPIP.Event, Buffer.concat(parts));
}
function decodeEvent(payload) {
  const eventCode = readU16(payload, 0);
  const transactionId = readU32(payload, 2);
  const params = [];
  for (let off = 6; off + 4 <= payload.length; off += 4) params.push(readU32(payload, off));
  return { eventCode, transactionId, params };
}

/** StartData（数据输入，相机→电脑）：tx(u32) + total(u32) + u32(0) */
function encodeStartData(totalLength, transactionId) {
  return wrap(PTPIP.StartData, Buffer.concat([u32(transactionId), u32(totalLength), u32(0)]));
}
function decodeStartData(payload) {
  if (payload.length >= 12) return { transactionId: readU32(payload, 0), totalLength: readU32(payload, 4) };
  return { totalLength: readU32(payload, 0), transactionId: readU32(payload, 4) };
}

function encodeData(data, transactionId) { return wrap(PTPIP.Data, Buffer.concat([u32(transactionId), data])); }
function decodeData(payload) { return { transactionId: readU32(payload, 0), data: payload.subarray(4) }; }
function encodeEndData(transactionId) { return wrap(PTPIP.EndData, u32(transactionId)); }
function decodeEndData(payload) { return { transactionId: readU32(payload, 0), data: payload.subarray(4) }; }
function encodeCancel(transactionId) { return wrap(PTPIP.Cancel, u32(transactionId)); }

// ---------- 业务数据解析 ----------
/** ObjectInfo（LE 字段；filename 在偏移 52，PTP 字符串） */
function parseObjectInfo(buf) {
  const filename = decodePtpString(buf, 52).value;
  return {
    storageId: readU32(buf, 0),
    objectFormat: readU16(buf, 4),
    size: readU32(buf, 8),
    thumbSize: readU32(buf, 14),
    imageWidth: readU32(buf, 26),
    imageHeight: readU32(buf, 30),
    parentObject: readU32(buf, 38),
    filename,
    captureDate: decodePtpString(buf, decodePtpString(buf, 52).next).value,
  };
}

/**
 * 0x9010 (NEXT_TRANSFER) 响应数据（自动发送队列项）：
 *  u8 flag | u32 handle | u8 pathLen | path（UTF-16LE, pathLen 个字符，含 NUL）| u32 size | PTP 日期字符串...
 */
function parseNextTransfer(buf) {
  if (buf.length < 10) return null;
  const flag = buf[0];
  const handle = readU32(buf, 1);
  const pathLen = buf[5];
  const pathEnd = 6 + pathLen * 2;
  if (pathEnd + 4 > buf.length) return null;
  const rawPath = buf.subarray(6, pathEnd).toString('utf16le').replace(/\0+$/, '');
  const size = readU32(buf, pathEnd);
  let next = pathEnd + 4;
  let creation = null;
  let modification = null;
  try { const r = decodePtpString(buf, next); creation = r.value; next = r.next; } catch { /* ignore */ }
  try { const r = decodePtpString(buf, next); modification = r.value; } catch { /* ignore */ }
  const name = rawPath.split('/').pop() || rawPath;
  return { flag, handle, path: rawPath, filename: name, size, creationDate: creation, modificationDate: modification };
}

/** 0x90C7 (GetEvent) 数据：u16 count + count × { u16 code, u32 param } */
function parseEventList(buf) {
  const out = [];
  if (buf.length < 2) return out;
  const count = readU16(buf, 0);
  for (let i = 0; i < count; i++) {
    const o = 2 + i * 6;
    if (o + 6 > buf.length) break;
    out.push({ eventCode: readU16(buf, o), params: [readU32(buf, o + 2)] });
  }
  return out;
}

module.exports = {
  PTPIP, PTP, PtpError,
  u16, u32, readU16, readU32,
  encodePtpString, decodePtpString,
  wrap, tryParsePacket, splitPackets,
  makeGuid, randomGuid,
  encodeInitCommandRequest, decodeInitCommandRequest,
  encodeInitCommandAck, decodeInitCommandAck,
  encodeInitEventRequest, decodeInitEventRequest,
  encodeInitEventAck, encodeInitFail, decodeInitFail,
  encodeProbeRequest, encodeProbeResponse,
  encodeOperationRequest, decodeOperationRequest,
  encodeOperationResponse, decodeOperationResponse,
  encodeEvent, decodeEvent,
  encodeStartData, decodeStartData,
  encodeData, decodeData,
  encodeEndData, decodeEndData, encodeCancel,
  parseObjectInfo, parseNextTransfer, parseEventList,
};
