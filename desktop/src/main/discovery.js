'use strict';
/**
 * 发现：同一局域网内发现尼康 PTP/IP 相机。
 *  - mDNS：查询 _ptp._tcp.local（NSD/mDNS 查询），解析 A 记录与 TXT
 *  - 兜底：用户手动输入 IP；以及 TCP 15740 探活（可配置网段扫描）
 * 注意：mDNS 查询用 dgram 组播实现（无第三方依赖，Electron 主进程可用）。
 */
const dgram = require('node:dgram');
const net = require('node:net');
const os = require('node:os');

/** 构造一个最小 DNS 查询包（type: A=1 / PTR=12 / SRV=33 / TXT=16） */
function encodeDnsName(name) {
  const parts = name.replace(/\.$/, '').split('.').filter(Boolean);
  const bufs = parts.map((p) => { const b = Buffer.from(p, 'utf8'); return Buffer.concat([Buffer.from([b.length]), b]); });
  return Buffer.concat([...bufs, Buffer.from([0])]);
}

function buildQuery(name, qtype) {
  const header = Buffer.alloc(12);
  header.writeUInt16BE(0, 0); // id
  header.writeUInt16BE(0, 2);
  header.writeUInt16BE(1, 4); // QDCOUNT
  const q = Buffer.concat([encodeDnsName(name), Buffer.from([0, qtype, 0, 1])]);
  return Buffer.concat([header, q]);
}

function readName(buf, off) {
  const labels = [];
  let o = off;
  let jumped = false;
  let next = off;
  for (let guard = 0; guard < 64 && o < buf.length; guard++) {
    const len = buf[o];
    if (len === 0) { o++; if (!jumped) next = o; break; }
    if ((len & 0xc0) === 0xc0) { const ptr = ((len & 0x3f) << 8) | buf[o + 1]; if (!jumped) { next = o + 2; jumped = true; } o = ptr; continue; }
    labels.push(buf.subarray(o + 1, o + 1 + len).toString('utf8'));
    o += 1 + len;
    if (!jumped) next = o;
  }
  return { name: labels.join('.'), next };
}

/** 解析 DNS 响应，返回 {a:[], ptr:[], srv:[], txt:[]} */
function parseResponse(buf) {
  const out = { a: [], ptr: [], srv: [], txt: [] };
  if (buf.length < 12) return out;
  const qd = buf.readUInt16BE(4);
  const an = buf.readUInt16BE(6);
  const ns = buf.readUInt16BE(8);
  const ar = buf.readUInt16BE(10);
  let off = 12;
  for (let i = 0; i < qd; i++) { const n = readName(buf, off); off = n.next + 4; }
  const total = an + ns + ar;
  for (let i = 0; i < total; i++) {
    const n = readName(buf, off); off = n.next;
    if (off + 10 > buf.length) break;
    const type = buf.readUInt16BE(off); const cls = buf.readUInt16BE(off + 2); void cls;
    const ttl = buf.readUInt32BE(off + 4);
    const rdlen = buf.readUInt16BE(off + 8);
    const rdataOff = off + 10;
    off = rdataOff + rdlen;
    if (rdlen < 0 || off > buf.length) break;
    if (type === 1 && rdlen === 4) out.a.push({ name: n.name, ip: `${buf[rdataOff]}.${buf[rdataOff + 1]}.${buf[rdataOff + 2]}.${buf[rdataOff + 3]}`, ttl });
    else if (type === 12) out.ptr.push({ name: n.name, target: readName(buf, rdataOff).name, ttl });
    else if (type === 33 && rdlen >= 6) out.srv.push({ name: n.name, priority: buf.readUInt16BE(rdataOff), weight: buf.readUInt16BE(rdataOff + 2), port: buf.readUInt16BE(rdataOff + 4), target: readName(buf, rdataOff + 6).name, ttl });
    else if (type === 16) {
      const txt = [];
      let p = rdataOff;
      while (p < rdataOff + rdlen) { const l = buf[p]; p++; txt.push(buf.subarray(p, p + l).toString('utf8')); p += l; }
      out.txt.push({ name: n.name, txt, ttl });
    }
  }
  return out;
}

/** mDNS 查询：返回 [{host, port, name, serial, model}] */
function mdnsQuery({ service = '_ptp._tcp.local', timeoutMs = 2500, onFound } = {}) {
  return new Promise((resolve) => {
    const found = new Map();
    const sock = dgram.createSocket({ type: 'udp4', reuseAddr: true });
    const wanted = new Set(); // 已发现的 _ptp._tcp 服务实例名（PTR 目标）
    const sendQuery = (name, qtype) => {
      const packet = buildQuery(name, qtype);
      try { sock.send(packet, 5353, '224.0.0.251'); } catch { /* ignore */ }
    };
    sock.on('error', () => {});
    const ensureEntry = (name) => {
      const key = String(name || '').toLowerCase();
      let e = found.get(key);
      if (!e) { e = { serviceInstance: name }; found.set(key, e); }
      return e;
    };
    sock.on('message', (msg) => {
      try {
        const r = parseResponse(msg);
        // PTR：只关心 _ptp._tcp 的服务实例；随后查询其 SRV（同时拿到实例名，用于后到的 SRV/TXT）
        for (const p of r.ptr) {
          if (p.name.toLowerCase() === service.toLowerCase() || p.target.toLowerCase().includes(service.toLowerCase())) {
            wanted.add(p.target.toLowerCase());
            ensureEntry(p.target).serviceInstance = p.target;
            sendQuery(p.target, 33); // SRV
          }
        }
        // SRV：实例名 -> 主机名 + 端口
        for (const s of r.srv) {
          const key = s.name.toLowerCase();
          const interesting = wanted.has(key) || key.includes(service.toLowerCase()) || !wanted.size;
          if (!interesting) continue;
          const entry = ensureEntry(s.name);
          entry.port = s.port; entry.target = s.target;
          sendQuery(s.target, 1); // A
          sendQuery(s.name, 16); // TXT
        }
        // A：主机名 -> IP
        for (const a of r.a) {
          for (const entry of found.values()) {
            if (entry.target && entry.target.toLowerCase() === a.name.toLowerCase()) {
              entry.host = a.ip;
              onFound?.({ ...entry });
            }
          }
        }
        // TXT：序列号/型号等（键名按实际广播，取常见写法）
        for (const t of r.txt) {
          const key = t.name.toLowerCase();
          if (!found.has(key)) continue;
          const entry = found.get(key);
          for (const kv of t.txt) {
            const i = kv.indexOf('=');
            if (i > 0) entry[kv.slice(0, i).toLowerCase()] = kv.slice(i + 1);
          }
        }
      } catch { /* 忽略坏包 */ }
    });
    sock.bind(0, () => {
      try { sock.setBroadcast(true); } catch { /* ignore */ }
      try { sock.addMembership('224.0.0.251'); } catch { /* 某些环境不支持，仍可发送查询 */ }
      sendQuery(service, 12);
      setTimeout(() => sendQuery(service, 12), 700);
    });
    setTimeout(() => {
      try { sock.close(); } catch { /* ignore */ }
      const list = [...found.values()].filter((e) => e.target || e.port);
      resolve(list.map((e) => ({
        host: e.host || null, target: e.target || null, port: e.port || 15740,
        name: (e.serviceinstance || e.serviceInstance || '').replace(/\.?_ptp\._tcp\.local\.?$/i, ''),
        serial: e.serial || e.serialnumber || e.serial_no || null,
        model: e.model || e.modelname || e.model_name || null,
        raw: e,
      })));
    }, timeoutMs);
  });
}

/** TCP 探活（判断 host:port 是否有 PTP/IP 服务在听） */
function tcpProbe(host, port = 15740, timeoutMs = 800) {
  return new Promise((resolve) => {
    const s = net.createConnection({ host, port });
    const done = (ok) => { try { s.destroy(); } catch {} resolve(ok); };
    s.setTimeout(timeoutMs, () => done(false));
    s.once('connect', () => done(true));
    s.once('error', () => done(false));
  });
}

function localSubnets() {
  // 跳过虚拟网卡（WSL/Hyper-V/VMware/VirtualBox/Docker/Tailscale 等），避免扫描范围被无关子网拖慢
  const skip = /vethernet|vmware|virtualbox|vbox|wsl|hyper-v|docker|loopback|tailscale|zerotier|^tun|^tap|bluetooth|蓝牙/i;
  const out = [];
  for (const [name, list] of Object.entries(os.networkInterfaces())) {
    if (skip.test(name)) continue;
    for (const i of list || []) {
      if (i.family === 'IPv4' && !i.internal) out.push({ ...i, name });
    }
  }
  return out;
}

/** 并发探活（默认 64 并发），避免逐台串行导致扫描过慢 */
async function probeHosts(hosts, port = 15740, timeoutMs = 800, concurrency = 64) {
  const list = [...new Set(hosts)];
  const results = new Array(list.length);
  let next = 0;
  const worker = async () => {
    for (;;) {
      const i = next++;
      if (i >= list.length) return;
      const h = list[i];
      const ok = await tcpProbe(h, port, timeoutMs);
      results[i] = { host: h, port, online: ok };
    }
  };
  await Promise.all(Array.from({ length: Math.min(concurrency, list.length) }, () => worker()));
  return results;
}

module.exports = { mdnsQuery, tcpProbe, probeHosts, parseResponse, buildQuery, localSubnets };
