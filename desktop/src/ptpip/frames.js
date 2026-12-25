'use strict';
/**
 * PTP/IP 帧编解码（CIPA PTP-IP 1.0）+ PTP 容器。
 * 所有整数均为大端。该模块不依赖 Electron/Node 网络栈，可在 Android 端用相同表格实现。
 */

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
};

const PTP = {
  // 标准操作码
  GetDeviceInfo: 0x1001,
  OpenSession: 0x1002,
  CloseSession: 0x1003,
  GetStorageIDs: 0x1004,
  GetObjectHandles: 0x1007,
  GetObjectInfo: 0x1008,
  GetObject: 0x1009,
  GetThumb: 0x100a,
  DeleteObject: 0x100b,
  // 响应码
  OK: 0x2001,
  GeneralError: 0x2002,
  SessionNotOpen: 0x2003,
  InvalidTransactionID: 0x2004,
  OperationNotSupported: 0x2005,
  IncompleteTransfer: 0x2007,
  InvalidStorageId: 0x2008,
  InvalidObjectHandle: 0x2009,
  StoreNotAvailable: 0x2010,
  InvalidParentObject: 0x2019,
  DeviceBusy: 0xa002,
  // 事件码
  ObjectAdded: 0x4002,
  ObjectRemoved: 0x4006,
  StoreAdded: 0x400d,
  DevicePropChanged: 0xc189,
};

// 尼康扩展操作码（仅已公开/已知的）
const NIKON = {
  SetRemoteMode: 0x9201,
  GetVendorPropCodes: 0x9438,
  GetEvent: 0x90c7,
  GetVendorPropValue: 0x9203,
  ChangeApplicationMode: 0x9435,
  PairingRequest: 0x920008, // 若与机型不符，由适配层记录 0x2005 并降级
};

// 尼康扩展事件码
const NIKON_EVENTS = {
  ObjectAddedEx: 0xc001,
  DevicePropChangedEx: 0xc189,
  CaptureComplete: 0xc002,
};

class PtpError extends Error {
  constructor(message, code) {
    super(message);
    this.name = 'PtpError';
    this.code = code;
  }
}

/** 把 16 位数组转成 UTF-16BE Buffer（PTP 字符串，含或不含结尾 0 均可）。 */
function encodePtpString(str, withNul = true) {
  const s = String(str ?? '');
  const chars = Array.from(s);
  // PTP 字符串：1 字节字符数（含结尾 NUL）+ UTF-16LE 字符 + 0x0000
  const out = Buffer.alloc(1 + (chars.length + (withNul ? 1 : 0)) * 2);
  out.writeUInt8(chars.length + (withNul ? 1 : 0), 0);
  let off = 1;
  for (const ch of chars) {
    out.writeUInt16LE(ch.charCodeAt(0), off);
    off += 2;
  }
  if (withNul) out.writeUInt16LE(0, off);
  return out;
}

/** 读取 PTP 字符串，返回 {value, next} */
function decodePtpString(buf, offset = 0) {
  if (offset >= buf.length) return { value: '', next: offset };
  const count = buf.readUInt8(offset);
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

/**
 * 读取一个“总长度 + 类型”的帧。返回 {length, type, payload, raw}
 * 输入可以是任意长度 buffer；不足时返回 null（由调用方累积）。
 */
function tryParsePacket(buf) {
  if (buf.length < 8) return null;
  const length = buf.readUInt32BE(0);
  if (length < 8) throw new PtpError(`非法包长度 ${length}`, 'BAD_LENGTH');
  if (buf.length < length) return null;
  const type = buf.readUInt32BE(4);
  const raw = buf.subarray(0, length);
  return { length, type, payload: buf.subarray(8, length), raw };
}

/** 从流里切出所有完整包，返回 {packets, rest} */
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

function u32(v) {
  const b = Buffer.alloc(4);
  b.writeUInt32BE(Number(v) >>> 0, 0);
  return b;
}

function encodeInitCommandRequest(guid, friendlyName, major = 1, minor = 0) {
  const g = Buffer.from(guid);
  if (g.length !== 16) throw new PtpError('GUID 必须 16 字节', 'BAD_GUID');
  const name = encodePtpString(friendlyName);
  const payload = Buffer.concat([g, name, u32(major), u32(minor)]);
  return Buffer.concat([u32(payload.length + 8), u32(PTPIP.InitCommandRequest), payload]);
}

function decodeInitCommandRequest(payload) {
  const guid = payload.subarray(0, 16);
  const name = decodePtpString(payload, 16);
  let off = name.next;
  const major = off + 4 <= payload.length ? payload.readUInt32BE(off) : 0;
  const minor = off + 8 <= payload.length ? payload.readUInt32BE(off + 4) : 0;
  return { guid, friendlyName: name.value, major, minor };
}

function encodeInitCommandAck(connectionNumber, guid, friendlyName) {
  const g = Buffer.from(guid);
  const name = encodePtpString(friendlyName);
  const payload = Buffer.concat([u32(connectionNumber), g, name]);
  return Buffer.concat([u32(payload.length + 8), u32(PTPIP.InitCommandAck), payload]);
}

function decodeInitCommandAck(payload) {
  const connectionNumber = payload.readUInt32BE(0);
  const guid = payload.subarray(4, 20);
  const name = decodePtpString(payload, 20);
  return { connectionNumber, guid, friendlyName: name.value };
}

function encodeInitEventRequest(connectionNumber) {
  const payload = u32(connectionNumber);
  return Buffer.concat([u32(payload.length + 8), u32(PTPIP.InitEventRequest), payload]);
}

function decodeInitEventRequest(payload) {
  return { connectionNumber: payload.readUInt32BE(0) };
}

function encodeInitEventAck() {
  return Buffer.concat([u32(8), u32(PTPIP.InitEventAck)]);
}

function encodeInitFail(reason) {
  const payload = u32(reason);
  return Buffer.concat([u32(payload.length + 8), u32(PTPIP.InitFail), payload]);
}

function decodeInitFail(payload) {
  return { reason: payload.length >= 4 ? payload.readUInt32BE(0) : 0 };
}

/** 构造 16 字节 GUID：4 字节前缀 + 12 字节随机（稳定持久化后重复使用）。 */
function makeGuid(randomBytes) {
  const g = Buffer.alloc(16);
  g.writeUInt32BE(0x4e4d5001, 0); // "NMP\1" 标识本项目生成
  Buffer.from(randomBytes).copy(g, 4, 0, 12);
  return g;
}

/** OperationRequest 载荷：dataPhase 1; opcode; transactionId; params... */
function encodeOperationRequest(opcode, transactionId, params = [], dataPhase = 0) {
  const parts = [u32(dataPhase), u16(opcode), u32(transactionId)];
  for (const p of params) parts.push(u32(p));
  const payload = Buffer.concat(parts);
  return Buffer.concat([u32(payload.length + 8), u32(PTPIP.OperationRequest), payload]);
}

function u16(v) {
  const b = Buffer.alloc(2);
  b.writeUInt16BE(Number(v) & 0xffff, 0);
  return b;
}

function decodeOperationRequest(payload) {
  const dataPhase = payload.readUInt32BE(0);
  const opcode = payload.readUInt16BE(4);
  const transactionId = payload.readUInt32BE(6);
  const params = [];
  for (let off = 10; off + 4 <= payload.length; off += 4) params.push(payload.readUInt32BE(off));
  return { dataPhase, opcode, transactionId, params };
}

function encodeOperationResponse(responseCode, transactionId, params = []) {
  const parts = [u16(responseCode), u32(transactionId)];
  for (const p of params) parts.push(u32(p));
  const payload = Buffer.concat(parts);
  return Buffer.concat([u32(payload.length + 8), u32(PTPIP.OperationResponse), payload]);
}

function decodeOperationResponse(payload) {
  const responseCode = payload.readUInt16BE(0);
  const transactionId = payload.readUInt32BE(2);
  const params = [];
  for (let off = 6; off + 4 <= payload.length; off += 4) params.push(payload.readUInt32BE(off));
  return { responseCode, transactionId, params };
}

function encodeEvent(eventCode, transactionId, params = []) {
  const parts = [u32(eventCode), u32(transactionId)];
  for (const p of params) parts.push(u32(p));
  const payload = Buffer.concat(parts);
  return Buffer.concat([u32(payload.length + 8), u32(PTPIP.Event), payload]);
}

function decodeEvent(payload) {
  const eventCode = payload.readUInt32BE(0);
  const transactionId = payload.readUInt32BE(4);
  const params = [];
  for (let off = 8; off + 4 <= payload.length; off += 4) params.push(payload.readUInt32BE(off));
  return { eventCode, transactionId, params };
}

function encodeStartData(totalLength, transactionId) {
  const payload = Buffer.concat([u32(totalLength), u32(transactionId)]);
  return Buffer.concat([u32(payload.length + 8), u32(PTPIP.StartData), payload]);
}

function decodeStartData(payload) {
  return { totalLength: payload.readUInt32BE(0), transactionId: payload.readUInt32BE(4) };
}

function encodeData(data, transactionId) {
  const payload = Buffer.concat([u32(transactionId), data]);
  return Buffer.concat([u32(payload.length + 8), u32(PTPIP.Data), payload]);
}

function decodeData(payload) {
  return { transactionId: payload.readUInt32BE(0), data: payload.subarray(4) };
}

function encodeEndData(transactionId) {
  const payload = u32(transactionId);
  return Buffer.concat([u32(payload.length + 8), u32(PTPIP.EndData), payload]);
}

function decodeEndData(payload) {
  return { transactionId: payload.readUInt32BE(0) };
}

function encodeCancel(transactionId) {
  const payload = u32(transactionId);
  return Buffer.concat([u32(payload.length + 8), u32(PTPIP.Cancel), payload]);
}
function decodeCancel(payload) {
  return { transactionId: payload.readUInt32BE(0) };
}

module.exports = {
  PTPIP, PTP, NIKON, NIKON_EVENTS, PtpError,
  u16, u32,
  encodePtpString, decodePtpString,
  tryParsePacket, splitPackets,
  encodeInitCommandRequest, decodeInitCommandRequest,
  encodeInitCommandAck, decodeInitCommandAck,
  encodeInitEventRequest, decodeInitEventRequest,
  encodeInitEventAck, encodeInitFail, decodeInitFail,
  makeGuid,
  encodeOperationRequest, decodeOperationRequest,
  encodeOperationResponse, decodeOperationResponse,
  encodeEvent, decodeEvent,
  encodeStartData, decodeStartData,
  encodeData, decodeData,
  encodeEndData, decodeEndData,
  encodeCancel, decodeCancel,
};
