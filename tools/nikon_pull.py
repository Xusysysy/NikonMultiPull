#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
Nikon Z6III PTP/IP 自动扫描 + 连接 + 拉取验证脚本（纯标准库，无第三方依赖）

流程（对照真机实测协议，全部小端 little-endian）：
  1) 自动扫描：枚举本机各网卡 IPv4 -> 并发探测各自 /24 网段的 15740 端口
     -> 对开放端口发小端 InitCommandRequest 握手，确认是不是尼康 PTP/IP 相机
     （不依赖 mDNS —— Z6III 在「连接到计算机」界面不广播 _ptp._tcp，桌面端扫描因此找不到）
  2) 连接：用已保存 GUID 走 InitCommandRequest -> InitCommandAck -> 事件通道 InitEventRequest/Ack
     -> OpenSession(1)；事件通道自动应答相机 ProbeRequest(13)，并每 8s 发 ProbeRequest 保活
  3) 若相机处于「连接到计算机」配对界面且还没记住本机 GUID（InitFail），可加 --pair 自动走
     0x952B -> 0x935A(0x2001) 配对（相机屏幕会显示 PIN / 配对完成），成功后将 GUID 保存到
     tools/.nikon_guid.json
  4) 接收：相机开启「自动发送」，用相机快门拍照后：
     ObjectAdded(0x4002) 事件 / 0x90C7 GetEvent 轮询
       -> 0x9010 NEXT_TRANSFER(0x2001) 取自动发送队列项（handle/路径/大小）
       -> 0x1008 GetObjectInfo（未就绪退避重试）
       -> 0x101B GetPartialObject(handle, offset, size) 分块下载（.part 续传）
       -> 落到「下载」文件夹：<Downloads>/NikonMultiPull/<相机名>/<文件名>

用法示例：
  python tools/nikon_pull.py                       # 自动扫描 + 连接 + 监听 120 秒
  python tools/nikon_pull.py --watch 600           # 监听 10 分钟（等相机快门拍照）
  python tools/nikon_pull.py --host 10.234.123.133 --watch 300
  python tools/nikon_pull.py --host 10.234.123.133 --pair   # 相机在配对界面时：新 GUID 配对
  python tools/nikon_pull.py --out "D:\\下载"       # 自定义输出目录
退出码：0 正常；2 未发现相机；3 连接/配对失败；4 下载失败
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import select
import socket
import struct
import sys
import threading
import time
from concurrent.futures import ThreadPoolExecutor, as_completed
from pathlib import Path

# ---------- 终端编码 ----------
try:
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    sys.stderr.reconfigure(encoding="utf-8", errors="replace")
except Exception:
    pass

# ---------- 协议常量（实测 Z6III 小端 PTP/IP） ----------
T_INIT_CMD_REQ, T_INIT_CMD_ACK = 1, 2
T_INIT_EVT_REQ, T_INIT_EVT_ACK = 3, 4
T_INIT_FAIL = 5
T_OP_REQ, T_OP_RESP = 6, 7
T_EVENT = 8
T_START_DATA, T_DATA, T_CANCEL, T_END_DATA = 9, 10, 11, 12
T_PROBE_REQ, T_PROBE_RESP = 13, 14

OP_GET_DEVICE_INFO = 0x1001
OP_OPEN_SESSION = 0x1002
OP_CLOSE_SESSION = 0x1003
OP_GET_OBJECT_INFO = 0x1008
OP_GET_PARTIAL_OBJECT = 0x101B
OP_NEXT_TRANSFER = 0x9010
OP_GET_EVENT = 0x90C7
OP_PAIR_REQUEST = 0x952B
OP_PAIR_CONFIRM = 0x935A

RESP_OK = 0x2001
RESP_ACCESS_DENIED = 0x200F
RESP_INVALID_OBJECT_HANDLE = 0x2009
RESP_DEVICE_BUSY = 0x2019
EVT_OBJECT_ADDED = 0x4002

DEFAULT_PORT = 15740


# ---------- 小工具 ----------
def u16(v: int) -> bytes:
    return struct.pack("<H", v & 0xFFFF)


def u32(v: int) -> bytes:
    return struct.pack("<I", v & 0xFFFFFFFF)


def r_u16(b: bytes, o: int) -> int:
    return struct.unpack_from("<H", b, o)[0]


def r_u32(b: bytes, o: int) -> int:
    return struct.unpack_from("<I", b, o)[0]


def frame(ftype: int, payload: bytes = b"") -> bytes:
    return u32(len(payload) + 8) + u32(ftype) + payload


def enc_name(s: str) -> bytes:
    return s.encode("utf-16le") + b"\x00\x00"


def init_cmd_request(guid_hex: str, name: str) -> bytes:
    return frame(T_INIT_CMD_REQ, bytes.fromhex(guid_hex) + enc_name(name) + u32(0x00010000))


def decode_init_ack(p: bytes):
    conn = r_u32(p, 0)
    guid = p[4:20].hex()
    name = p[20:max(20, len(p) - 4)].decode("utf-16le", "ignore").rstrip("\x00")
    ver = r_u32(p, len(p) - 4) if len(p) >= 4 else 0
    return conn, guid, name, ver


def op_request(opcode: int, tx: int, params=(), phase: int = 1) -> bytes:
    payload = u32(phase) + u16(opcode) + u32(tx) + b"".join(u32(x) for x in params)
    return frame(T_OP_REQ, payload)


def decode_op_resp(p: bytes):
    code = r_u16(p, 0)
    tx = r_u32(p, 2)
    params = [r_u32(p, 6 + 4 * i) for i in range(max(0, (len(p) - 6) // 4))]
    return code, tx, params


def decode_event(p: bytes):
    code = r_u16(p, 0)
    tx = r_u32(p, 2)
    params = [r_u32(p, 6 + 4 * i) for i in range(max(0, (len(p) - 6) // 4))]
    return code, tx, params


def parse_ptp_string(b: bytes, off: int):
    """PTP 字符串：1 字节字符数（含 NUL）+ UTF-16LE 字符 + 0x0000；返回 (str, next_off)"""
    if off >= len(b):
        return "", off
    count = b[off]
    if count == 0:
        return "", off + 1
    raw = b[off + 1: off + 1 + count * 2]
    s = raw.decode("utf-16le", "ignore").replace("\x00", "")
    return s, off + 1 + count * 2


def parse_object_info(b: bytes) -> dict:
    if len(b) < 54:
        raise ValueError(f"ObjectInfo 太短: {len(b)}")
    name, _ = parse_ptp_string(b, 52)
    return {
        "storage_id": r_u32(b, 0),
        "format": r_u16(b, 4),
        "size": r_u32(b, 8),
        "width": r_u32(b, 26),
        "height": r_u32(b, 30),
        "parent": r_u32(b, 38),
        "filename": name,
    }


def parse_next_transfer(d: bytes) -> dict | None:
    """0x9010 记录：u8 flag | u32 handle | u8 pathLen | path(UTF-16LE, 含 NUL) | u32 size | 日期串..."""
    if len(d) < 10:
        return None
    flag = d[0]
    handle = r_u32(d, 1)
    path_len = d[5]
    path_end = 6 + path_len * 2
    if path_end + 4 > len(d):
        return None
    path = d[6:path_end].decode("utf-16le", "ignore").rstrip("\x00")
    size = r_u32(d, path_end)
    filename = path.rsplit("/", 1)[-1] if path else f"handle-{handle:08X}"
    return {"flag": flag, "handle": handle, "path": path, "filename": filename, "size": size}


def parse_event_list(d: bytes):
    """0x90C7 GetEvent：u16 count + count × { u16 code, u32 param }"""
    out = []
    if len(d) < 2:
        return out
    count = r_u16(d, 0)
    for i in range(count):
        o = 2 + i * 6
        if o + 6 > len(d):
            break
        out.append((r_u16(d, o), r_u32(d, o + 2)))
    return out


# ---------- 帧连接 ----------
class Conn:
    """带缓冲的帧读取器：支持超时与粘包/半包

    用 select 等待可读（而不是 socket.settimeout）：这样相机掉电（连接半开、无 FIN）时
    TCP keepalive 失败能被 select/getsockopt(SO_ERROR) 及时暴露成 ConnectionError，
    而不是和"我们自己设的读取超时"混在一起被当成 TimeoutError。
    """

    def __init__(self, sock: socket.socket):
        self.sock = sock
        self.buf = bytearray()

    def send(self, data: bytes):
        try:
            self.sock.sendall(data)
        except OSError as e:
            raise ConnectionError(f"发送失败: {e}") from e

    def read_frame(self, timeout: float):
        deadline = time.monotonic() + timeout
        while True:
            if len(self.buf) >= 8:
                ln = r_u32(self.buf, 0)
                ft = r_u32(self.buf, 4)
                if ln < 8 or ln > 64 * 1024 * 1024:
                    raise ValueError(f"非法帧长度 {ln}")
                if len(self.buf) >= ln:
                    payload = bytes(self.buf[8:ln])
                    del self.buf[:ln]
                    return ft, payload
            remain = deadline - time.monotonic()
            if remain <= 0:
                raise TimeoutError("read_frame 超时")
            try:
                r, _, _ = select.select([self.sock], [], [], min(remain, 0.5))
            except (OSError, ValueError) as e:
                raise ConnectionError(f"select 失败: {e}") from e
            if not r:
                # 没数据：检查 socket 是否已出错（keepalive 超时 / 对端复位）
                try:
                    err = self.sock.getsockopt(socket.SOL_SOCKET, socket.SO_ERROR)
                except OSError as e:
                    raise ConnectionError(f"socket 已失效: {e}") from e
                if err:
                    raise ConnectionError(f"socket 错误 {err}: {os.strerror(err)}")
                continue
            try:
                chunk = self.sock.recv(65536)
            except (ConnectionError, OSError) as e:
                raise ConnectionError(f"recv 失败: {e}") from e
            if not chunk:
                raise ConnectionError("对端关闭连接")
            self.buf += chunk


# ---------- 会话 ----------
def enable_keepalive(s: socket.socket, idle_ms: int = 4000, interval_ms: int = 1000, count: int = 5) -> None:
    """开启 TCP keepalive：相机掉电/断网时（无 FIN，连接半开）能在 ~10s 内发现并重连，
    而不是像以前一样永远卡在旧连接上（等待 0x9010 的 recv 阻塞 24 小时）。"""
    try:
        s.setsockopt(socket.SOL_SOCKET, socket.SO_KEEPALIVE, 1)
    except OSError:
        pass
    if sys.platform == "win32" and hasattr(socket, "SIO_KEEPALIVE_VALS"):
        try:
            s.ioctl(socket.SIO_KEEPALIVE_VALS, (1, idle_ms, interval_ms))  # (开关, 空闲毫秒, 间隔毫秒)
            return
        except OSError:
            pass
    for name, val in (("TCP_KEEPIDLE", max(1, idle_ms // 1000)), ("TCP_KEEPINTVL", max(1, interval_ms // 1000)), ("TCP_KEEPCNT", count)):
        if hasattr(socket, name):
            try:
                s.setsockopt(socket.IPPROTO_TCP, getattr(socket, name), val)
            except OSError:
                pass


class InitRejected(Exception):
    pass


class SessionBroken(Exception):
    """会话已不可继续（读取超时 / 连接被复位）；需要断开重连后再续传。"""
    pass


class NikonSession:
    """一台相机的 PTP/IP 会话（小端 + 0x952B/0x935A 配对 + 0x9010/0x101B 队列下载）"""

    def __init__(self, host: str, port: int = DEFAULT_PORT, name: str = "NikonMultiPull-Py", verbose: bool = True):
        self.host = host
        self.port = port
        self.name = name
        self.verbose = verbose
        self.conn_id = 0
        self.camera_name = ""
        self.camera_guid = ""
        self.cmd_sock = None
        self.evt_sock = None
        self.cmd: Conn | None = None
        self.evt: Conn | None = None
        self._lock = threading.Lock()
        self._tx = 1
        self._stop = threading.Event()
        self._evt_thread = None
        self._probe_thread = None
        self._events = []
        self._events_lock = threading.Lock()
        self.ready = False

    def log(self, msg: str):
        if self.verbose:
            print(f"[会话] {msg}", flush=True)

    # ---- 内部 ----
    def _tcp(self, timeout: float = 5.0) -> socket.socket:
        s = socket.create_connection((self.host, self.port), timeout=timeout)
        s.settimeout(None)  # 之后统一用 select 等待；避免 socket 超时和 keepalive 错误混在一起
        try:
            s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        except OSError:
            pass
        enable_keepalive(s)
        return s

    def _open_channels(self, guid_hex: str):
        self.cmd_sock = self._tcp()
        self.cmd = Conn(self.cmd_sock)
        self.cmd.send(init_cmd_request(guid_hex, self.name))
        ft, p = self.cmd.read_frame(6.0)
        if ft == T_INIT_FAIL:
            reason = r_u32(p, 0) if len(p) >= 4 else 0
            raise InitRejected(f"相机拒绝 InitCommandRequest（InitFail reason=0x{reason:x}）："
                               f"本机 GUID 未被相机记住，或相机不在「连接到网络/连接到计算机」配对界面")
        if ft != T_INIT_CMD_ACK:
            raise ValueError(f"握手收到意外帧 0x{ft:x}")
        self.conn_id, self.camera_guid, self.camera_name, _ver = decode_init_ack(p)
        self.log(f"InitCommandAck conn={self.conn_id} camera={self.camera_name}")

        self.evt_sock = self._tcp()
        self.evt = Conn(self.evt_sock)
        self.evt.send(frame(T_INIT_EVT_REQ, u32(self.conn_id)))
        ft, p = self.evt.read_frame(3.0)
        if ft != T_INIT_EVT_ACK:
            raise ValueError(f"事件通道握手失败 0x{ft:x}")
        self._stop.clear()
        self._evt_thread = threading.Thread(target=self._evt_loop, name="ptp-evt", daemon=True)
        self._evt_thread.start()
        self._probe_thread = threading.Thread(target=self._probe_loop, name="ptp-probe", daemon=True)
        self._probe_thread.start()

    def _evt_loop(self):
        while not self._stop.is_set():
            try:
                ft, p = self.evt.read_frame(1.0)
            except TimeoutError:
                continue
            except Exception:
                break
            if ft == T_PROBE_REQ:
                try:
                    self.evt.send(frame(T_PROBE_RESP))
                except Exception:
                    break
            elif ft == T_EVENT:
                try:
                    code, _tx, params = decode_event(p)
                    with self._events_lock:
                        self._events.append((code, params))
                except Exception:
                    pass

    def _probe_loop(self):
        while not self._stop.wait(8.0):
            try:
                self.evt.send(frame(T_PROBE_REQ))
            except Exception:
                break

    def _teardown(self):
        self._stop.set()
        for s in (self.cmd_sock, self.evt_sock):
            try:
                if s:
                    s.close()
            except Exception:
                pass
        self.cmd_sock = self.evt_sock = None
        self.cmd = self.evt = None
        self.ready = False

    # ---- 对外 ----
    def op(self, opcode: int, params=(), timeout: float = 8.0):
        """发送一条命令并等最终响应（命令通道串行）；返回 (code, params, data)"""
        with self._lock:
            if not self.cmd:
                raise ConnectionError("未连接")
            tx = self._tx
            self._tx += 1
            self.cmd.send(op_request(opcode, tx, params))
            data = bytearray()
            deadline = time.monotonic() + timeout
            while True:
                remain = deadline - time.monotonic()
                if remain <= 0:
                    raise TimeoutError(f"操作 0x{opcode:04X} 超时（{timeout:.0f}s）")
                ft, p = self.cmd.read_frame(remain)
                if ft in (T_DATA, T_END_DATA):
                    if len(p) >= 4 and r_u32(p, 0) == tx:
                        data += p[4:]
                elif ft == T_START_DATA:
                    pass
                elif ft == T_OP_RESP:
                    code, rtx, rparams = decode_op_resp(p)
                    if rtx != tx:
                        continue
                    return code, rparams, bytes(data)
                elif ft == T_PROBE_REQ:
                    try:
                        self.cmd.send(frame(T_PROBE_RESP))
                    except Exception:
                        pass

    def connect(self, guid_hex: str):
        self._open_channels(guid_hex)
        code, _p, _d = self.op(OP_OPEN_SESSION, [1], timeout=8.0)
        if code != RESP_OK:
            self._teardown()
            raise ValueError(f"OpenSession 失败 0x{code:04X}")
        self.ready = True
        self.log(f"会话就绪（READY）camera={self.camera_name} conn={self.conn_id}")

    def pair(self, new_guid_hex: str):
        """0x952B → 0x935A(0x2001)：相机屏幕显示 PIN / 「配对完成」，记住该 GUID"""
        self._open_channels(new_guid_hex)
        try:
            try:
                self.op(OP_GET_DEVICE_INFO, [], timeout=5.0)
            except Exception:
                pass
            code, _p, _d = self.op(OP_OPEN_SESSION, [1], timeout=8.0)
            if code != RESP_OK:
                raise ValueError(f"OpenSession 失败 0x{code:04X}")
            code, _p, data = self.op(OP_PAIR_REQUEST, [], timeout=10.0)
            if code != RESP_OK:
                raise ValueError(f"0x952B PairRequest 失败 0x{code:04X}")
            code, _p, _d = self.op(OP_PAIR_CONFIRM, [RESP_OK], timeout=10.0)
            if code != RESP_OK:
                raise ValueError(f"0x935A PairConfirm 失败 0x{code:04X}")
            try:
                self.op(OP_CLOSE_SESSION, [], timeout=2.0)
            except Exception:
                pass
            self._teardown()
        except Exception:
            self._teardown()
            raise

    def close(self):
        try:
            if self.ready:
                self.op(OP_CLOSE_SESSION, [], timeout=1.5)
        except Exception:
            pass
        self._teardown()

    def pop_events(self):
        with self._events_lock:
            ev = self._events[:]
            self._events.clear()
            return ev

    def poll_events(self):
        try:
            code, _p, data = self.op(OP_GET_EVENT, [], timeout=3.0)
        except Exception:
            return []
        if code != RESP_OK:
            return []
        return parse_event_list(data)

    def get_object_info(self, handle: int):
        try:
            code, _p, data = self.op(OP_GET_OBJECT_INFO, [handle], timeout=8.0)
        except TimeoutError:
            raise
        except Exception:
            return None
        if code != RESP_OK or len(data) < 54:
            return None
        info = parse_object_info(data)
        return info if info["size"] > 0 else None

    def next_transfer(self, timeout: float = 60.0):
        code, _p, data = self.op(OP_NEXT_TRANSFER, [RESP_OK], timeout=timeout)
        if code != RESP_OK:
            return None
        return parse_next_transfer(data)

    def get_partial(self, handle: int, offset: int, size: int, timeout: float = 30.0) -> bytes:
        code, _p, data = self.op(OP_GET_PARTIAL_OBJECT, [handle, offset, size], timeout=timeout)
        if code != RESP_OK:
            raise ValueError(f"GetPartialObject 失败 0x{code:04X}（offset={offset}, size={size}）")
        return data


# ---------- 扫描 ----------
def local_ipv4_addresses():
    ips = set()
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ips.add(info[4][0])
    except Exception:
        pass
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("8.8.8.8", 80))
        ips.add(s.getsockname()[0])
        s.close()
    except Exception:
        pass
    return sorted(ip for ip in ips if not ip.startswith("127.") and not ip.startswith("169.254."))


def scan_port_open(hosts, port: int = DEFAULT_PORT, timeout: float = 1.0, workers: int = 48):
    """并发 TCP 探活：只检查端口是否开放（不发 InitCommandRequest，避免相机把半开的握手当成一次失败连接）"""
    def tcp_open(h, tmo):
        try:
            s = socket.create_connection((h, port), timeout=tmo)
            s.close()
            return h
        except OSError:
            return None

    res = []
    with ThreadPoolExecutor(max_workers=max(1, workers)) as ex:
        futs = [ex.submit(tcp_open, h, timeout) for h in hosts]
        for f in as_completed(futs):
            try:
                r = f.result()
            except Exception:
                r = None
            if r:
                res.append(r)
    return res


def scan_network(port: int = DEFAULT_PORT, timeout: float = 1.0, workers: int = 48):
    """枚举本机各网卡所在 /24 -> 并发探测 15740 端口；两轮（第 2 轮超时更长，应对 Wi-Fi 冷启动高延迟）。

    注意：扫描阶段不做 PTP/IP 握手 —— 相机同一时间只接受一个客户端，而且一个发了 InitCommand 又没走完
    OpenSession 的连接会让相机把界面判为「连接失败」并退出。真正的握手只在连接阶段做一次。
    """
    ips = local_ipv4_addresses()
    cidrs, hosts = [], []
    for ip in ips:
        base = ip.rsplit(".", 1)[0]
        cidrs.append(base + ".0/24")
        hosts.extend(f"{base}.{i}" for i in range(1, 255))
    hosts = list(dict.fromkeys(hosts))
    print(f"[扫描] 本机 IPv4: {', '.join(ips) or '(无)'}", flush=True)
    print(f"[扫描] 目标网段: {', '.join(cidrs)}，共 {len(hosts)} 个地址，端口 {port}，并发 {workers}，单次超时 {timeout:.1f}s", flush=True)
    t0 = time.monotonic()
    open_hosts = scan_port_open(hosts, port, timeout, workers)
    print(f"[扫描] 第 1 轮 {time.monotonic() - t0:.1f}s，开放 {port} 的地址: {open_hosts or '(无)'}", flush=True)
    if not open_hosts:
        t0 = time.monotonic()
        open_hosts = scan_port_open(hosts, port, max(1.6, timeout * 1.6), max(16, workers // 2))
        print(f"[扫描] 补扫 {time.monotonic() - t0:.1f}s，开放 {port} 的地址: {open_hosts or '(无)'}", flush=True)
    return open_hosts


# ---------- 文件落盘 ----------
def sanitize_name(name: str) -> str:
    bad = '<>:"/\\|?*\r\n\t'
    s = "".join("_" if c in bad else c for c in (name or "")).strip().rstrip(".")
    return s or "camera"


def download_folder() -> Path:
    home = Path(os.environ.get("USERPROFILE") or str(Path.home()))
    for cand in (home / "Downloads", home / "下载"):
        if cand.is_dir():
            return cand
    return home / "Downloads"


def unique_final_path(directory: Path, filename: str) -> Path:
    p = directory / filename
    if not p.exists():
        return p
    stem, dot, ext = filename.rpartition(".")
    if not dot:
        stem, ext = filename, ""
    i = 1
    while True:
        cand = directory / (f"{stem}_{i}.{ext}" if dot else f"{stem}_{i}")
        if not cand.exists():
            return cand
        i += 1


def download_record(sess: NikonSession, rec: dict, out_dir: Path, chunk: int = 1024 * 1024, chunk_timeout: float = 120.0) -> bool:
    """下载队列项；读取超时/断线等会抛 SessionBroken（调用方重连后从 .part 续传）。"""
    handle = rec["handle"]
    filename = sanitize_name(rec["filename"])
    total = int(rec["size"])

    # 1) GetObjectInfo（对象刚拍完可能还没就绪：指数退避重试）
    info = None
    for i in range(10):
        try:
            info = sess.get_object_info(handle)
        except TimeoutError:
            raise SessionBroken(f"GetObjectInfo 超时（handle=0x{handle:08X}）")
        except (ConnectionError, OSError) as e:
            raise SessionBroken(f"GetObjectInfo 连接断开：{e}")
        if info:
            break
        time.sleep(min(0.4 * (2 ** i), 4.0))
    if not info:
        print(f"[下载] 失败：对象 {filename}（handle=0x{handle:08X}）长时间未就绪", flush=True)
        return False
    size = int(info["size"]) if info.get("size") else total
    name = sanitize_name(info.get("filename") or filename)

    camera_dir = out_dir / sanitize_name(sess.camera_name or sess.host)
    camera_dir.mkdir(parents=True, exist_ok=True)
    final = unique_final_path(camera_dir, name)
    part = final.with_name(final.name + ".part")
    offset = part.stat().st_size if part.exists() else 0
    if offset > size:
        part.unlink()
        offset = 0
    print(f"[下载] {name} ({size:,} 字节, handle=0x{handle:08X}, 从 {offset:,} 续传) -> {final}", flush=True)

    # 2) 0x101B 分块 + .part 续传
    t0 = time.monotonic()
    with open(part, "ab") as f:
        while offset < size:
            want = min(chunk, size - offset)
            try:
                data = sess.get_partial(handle, offset, want, timeout=chunk_timeout)
            except TimeoutError:
                print(f"[下载] 读取超时（{chunk_timeout:.0f}s）于 {offset:,}/{size:,}", flush=True)
                raise SessionBroken(f"0x101B 读取超时 @{offset}（.part 已保留 {offset:,} 字节）")
            except (ConnectionError, OSError) as e:
                print(f"[下载] 连接中断于 {offset:,}/{size:,}", flush=True)
                raise SessionBroken(f"0x101B 连接断开 @{offset}: {e}")
            except ValueError as e:
                raise SessionBroken(f"0x101B 响应错误 @{offset}: {e}")
            if not data:
                raise SessionBroken(f"0x101B 返回空数据 @{offset}")
            f.write(data)
            f.flush()
            offset += len(data)
            pct = offset * 100 // max(1, size)
            if offset == size or (offset // (4 * 1024 * 1024)) != ((offset - len(data)) // (4 * 1024 * 1024)):
                print(f"[下载]   {offset:,}/{size:,} ({pct}%)", flush=True)
    part.replace(final)
    sha = hashlib.sha256(final.read_bytes()).hexdigest()
    dt = time.monotonic() - t0
    print(f"[完成] {final}\n       大小={final.stat().st_size:,} 字节  sha256={sha}  用时={dt:.1f}s", flush=True)
    return True


# ---------- GUID 持久化 ----------
def tools_dir() -> Path:
    return Path(__file__).resolve().parent


def repo_pair_guid():
    p = tools_dir().parent / "desktop" / ".pair-guid"
    if p.exists():
        v = p.read_text(encoding="utf-8", errors="ignore").strip()
        if len(v) == 32:
            return v
    return None


def load_guid(arg_guid: str | None):
    if arg_guid:
        g = arg_guid.strip().lower()
        if len(g) != 32:
            raise SystemExit("--guid 需为 32 位十六进制")
        return g, "命令行"
    f = tools_dir() / ".nikon_guid.json"
    if f.exists():
        try:
            g = json.loads(f.read_text(encoding="utf-8")).get("guid", "")
            if len(g) == 32:
                return g, str(f)
        except Exception:
            pass
    g = repo_pair_guid()
    if g:
        return g, "desktop/.pair-guid"
    return None, None


def save_guid(guid: str, host: str, camera_name: str):
    f = tools_dir() / ".nikon_guid.json"
    f.write_text(json.dumps({"guid": guid, "host": host, "camera_name": camera_name, "saved_at": time.strftime("%Y-%m-%d %H:%M:%S")}, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"[配对] GUID 已保存: {f} ({guid})", flush=True)


def new_guid_hex() -> str:
    return "4e4d5001" + os.urandom(12).hex()


# ---------- 接收循环 ----------
def receive_loop(sess: NikonSession, out_dir: Path, deadline, chunk: int, exit_after_first: bool, chunk_timeout: float = 120.0) -> int:
    """等待自动发送队列并下载。

    采用「0x9010 常驻挂起」模型（与官方 WTU 一致）：
      - 连接就绪后立即发一次 0x9010 NEXT_TRANSFER(0x2001)，相机会阻塞到有文件入队再返回记录；
      - 因此即使 ObjectAdded 事件丢失（文件在配对/重连期间入队、或相机界面显示「正在上传」），也能直接取到并下载；
      - 下完一个后再次挂起 0x9010 取下一个（RAW+JPEG 会一条条给）。
    读取超时/连接被复位时抛 SessionBroken，由调用方断开重连（.part 断点续传）。
    deadline 为 monotonic 时间戳（None=一直等）；到期退出时可能仍有 0x9010 挂着，会话不再发 CloseSession。
    """
    print(f"[接收] 已就绪：0x9010 已挂起等待相机自动发送队列；请用相机快门拍照（确认「自动发送」开启）", flush=True)
    print(f"        输出目录 {out_dir}", flush=True)
    ok = 0
    while True:
        # 事件通道收到的事件只用于日志（下载由 0x9010 驱动）
        for code, params in sess.pop_events():
            if code == EVT_OBJECT_ADDED and params:
                print(f"[事件] ObjectAdded handle=0x{params[0]:08X}（事件通道）", flush=True)
        if deadline is not None:
            remain = deadline - time.monotonic()
            if remain <= 0:
                print("[接收] 到结束时间了，脚本退出（若 0x9010 仍在等待，退出可能让相机挂起，必要时开关一次相机 Wi-Fi）", flush=True)
                sess.ready = False  # 0x9010 挂起时不要发 CloseSession，直接断开
                break
            tmo = max(1.0, remain)
        else:
            tmo = 24 * 3600.0  # 一直等（相机会在有文件入队时立刻返回）
        try:
            rec = sess.next_transfer(timeout=tmo)
        except TimeoutError:
            # 只有 deadline 到期（tmo=remaining）或相机长时间无响应才到这里
            sess.ready = False
            break
        except SessionBroken:
            raise
        except (ConnectionError, OSError) as e:
            raise SessionBroken(f"0x9010 连接断开：{type(e).__name__}: {e}")
        except Exception as e:
            print(f"[队列] 0x9010 出错：{type(e).__name__}: {e}", flush=True)
            sess.ready = False
            break
        if rec is None:
            time.sleep(0.5)  # 相机返回非 OK（如 DeviceBusy）→ 稍后重试
            continue
        print(f"[队列] 0x9010 -> {rec['path']} handle=0x{rec['handle']:08X} {rec['size']:,} 字节", flush=True)
        if download_record(sess, rec, out_dir, chunk, chunk_timeout):
            ok += 1
            if exit_after_first:
                return ok
        # 继续挂起 0x9010 取下一个
    return ok

# ---------- 主流程 ----------
def main():
    ap = argparse.ArgumentParser(description="Nikon PTP/IP 自动扫描 + 连接 + 拉取（保存到下载文件夹）")
    ap.add_argument("--host", help="跳过扫描，直接连接该 IP")
    ap.add_argument("--port", type=int, default=DEFAULT_PORT)
    ap.add_argument("--guid", help="本机 GUID（32 位 hex）；缺省用 tools/.nikon_guid.json 或 desktop/.pair-guid")
    ap.add_argument("--pair", action="store_true", help="连接前先执行 0x952B→0x935A 配对（相机需停在「连接到计算机」配对界面）")
    ap.add_argument("--watch", type=float, default=0.0, help="等待秒数；0=一直等（推荐，Ctrl+C 退出）。>0 到期自动退出：若此时 0x9010 仍挂起，退出可能让相机挂起（需开关一次相机 Wi‑Fi）")
    ap.add_argument("--out", help="输出目录（默认 <下载>/NikonMultiPull）")
    ap.add_argument("--chunk", type=int, default=1024 * 1024, help="0x101B 分块大小（默认 1MiB）")
    ap.add_argument("--chunk-timeout", type=float, default=120.0, help="0x101B 单块读取超时秒数（默认 120；相机忙于连拍/写卡时可能几十秒无响应）")
    ap.add_argument("--first", action="store_true", help="收到 1 个文件后退出")
    ap.add_argument("--quiet", action="store_true")
    args = ap.parse_args()

    # 单实例锁：相机同一时间只接受一个客户端，避免两个脚本（或脚本 + 桌面 App）同时连导致相机「连接失败」退出界面
    _lock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    try:
        _lock.bind(("127.0.0.1", 47654))
        _lock.listen(1)
    except OSError:
        print("[锁] 已有另一个 nikon_pull.py 在运行（同一时间只允许一个客户端连接相机）。请先结束它再运行。", flush=True)
        return 5

    out_dir = Path(args.out) if args.out else (download_folder() / "NikonMultiPull")
    out_dir.mkdir(parents=True, exist_ok=True)
    guid_hex, guid_src = load_guid(args.guid)
    if not guid_hex:
        guid_hex = new_guid_hex()
        print(f"[GUID] 未找到已保存 GUID，生成新的: {guid_hex}", flush=True)
    else:
        print(f"[GUID] 使用已保存 GUID: {guid_hex}（来源：{guid_src}）", flush=True)

    # 1) 发现相机：只做 TCP 端口扫描（扫描阶段不发 PTP/IP 握手，避免半开握手让相机判「连接失败」退出界面）
    if args.host:
        print(f"[扫描] 直接探测 {args.host}:{args.port} ...", flush=True)
        hosts = scan_port_open([args.host], args.port, timeout=3.0, workers=1)
        if not hosts:
            print(f"[扫描] {args.host}:{args.port} 端口未开放（相机不在「连接到计算机」界面，或已休眠/退出）", flush=True)
            return 2
    else:
        hosts = scan_network(args.port)
        if not hosts:
            print("\n[结果] 未发现相机。请确认：\n"
                  "  1) 相机与电脑在同一 Wi-Fi 网段；\n"
                  "  2) 相机已进入：网络菜单 → 连接到计算机（相机屏幕显示相机名/正在连接/配对界面），保持停留不要退出/休眠；\n"
                  "  3) 该界面下 15740 端口才会开放（可先用 ping / Test-NetConnection <相机IP> -Port 15740 验证）。", flush=True)
            return 2

    # 2) 连接：同一时间只建立一条会话；失败（相机还在释放上一个连接等）等 1.5s 重试一次
    sess = None
    connected_host = None
    last_err = None
    need_pair = False
    for h in hosts:
        if args.pair:
            print(f"[配对] {h}:{args.port} 0x952B -> 0x935A(0x2001) ...（相机屏幕此时显示 PIN / 「配对完成」）", flush=True)
            try:
                ps = NikonSession(h, args.port, verbose=not args.quiet)
                ps.pair(guid_hex)
                save_guid(guid_hex, h, ps.camera_name)
                print("[配对] 若相机屏幕显示「配对完成」并等待确认，请按一下 OK；2 秒后继续连接…", flush=True)
                time.sleep(2.0)
            except InitRejected as e:
                print(f"[配对] 失败：{e}", flush=True)
                last_err, need_pair = e, True
                continue
            except Exception as e:
                print(f"[配对] 失败：{type(e).__name__}: {e}", flush=True)
                last_err = e
                continue
        for attempt in (1, 2):
            s = NikonSession(h, args.port, verbose=not args.quiet)
            try:
                s.connect(guid_hex)
                sess, connected_host = s, h
                break
            except InitRejected as e:
                last_err, need_pair = e, True
                s._teardown()
                break
            except Exception as e:
                last_err = e
                s._teardown()
                print(f"[连接] {h}:{args.port} 第 {attempt} 次失败：{type(e).__name__}: {e}", flush=True)
                if attempt == 1:
                    time.sleep(1.5)  # 等相机释放上一个连接后再试
        if sess:
            break

    if sess is None:
        if need_pair:
            print(f"\n[连接] 失败：{last_err}", flush=True)
            print("       相机未记住本机 GUID 或正停在「配对向导」页面：请在相机「网络菜单 → 连接到计算机」"
                  "显示相机名/PIN 的界面下，加 --pair 重新运行（会走 0x952B → 0x935A 完成配对）。", flush=True)
        else:
            print(f"\n[连接] 失败：{type(last_err).__name__ if last_err else ''}: {last_err}", flush=True)
            print("       请检查：\n"
                  "       1) 相机是否仍停留在「连接到计算机」界面（退出/休眠后 15740 立即关闭）；\n"
                  "       2) 是否有别的客户端（桌面 App / 另一个 python 脚本）正连着相机 —— 相机同一时间只接受一个客户端；\n"
                  "       3) 若相机界面显示「连接失败」并退出：重新进入 网络菜单 → 连接到计算机，等界面停稳后再运行本脚本。", flush=True)
        return 3

    print(f"[连接] 成功 camera={sess.camera_name} conn={sess.conn_id} host={connected_host}:{args.port}", flush=True)
    # 首次连接保存 GUID 与相机 IP（供下次直接用）
    if not load_guid(None)[0]:
        save_guid(guid_hex, connected_host, sess.camera_name)

    deadline = time.monotonic() + args.watch if (args.watch and args.watch > 0) else None
    ok_total = 0
    try:
        while True:
            try:
                ok_total += receive_loop(sess, out_dir, deadline, args.chunk, args.first, args.chunk_timeout)
                break  # 正常结束（deadline 到期）
            except SessionBroken as e:
                print(f"[会话] 连接/读取异常：{e}", flush=True)
                try:
                    sess._teardown()  # 原命令已超时/连接被复位：直接断开，不再发其它命令
                except Exception:
                    pass
                if args.first and ok_total > 0:
                    break
                print("[重连] 相机可能休眠/关机或退出了界面：持续用已保存 GUID 重连（相机重新进入「连接到计算机」后会自动接上并续传；Ctrl+C 退出）…", flush=True)
                sess2 = None
                attempt = 0
                last_beat = time.monotonic()
                while True:
                    if deadline is not None and time.monotonic() >= deadline:
                        break
                    time.sleep(2.0)
                    attempt += 1
                    s2 = NikonSession(connected_host, args.port, verbose=not args.quiet)
                    try:
                        s2.connect(guid_hex)
                        sess2 = s2
                        break
                    except InitRejected as e2:
                        s2._teardown()
                        if attempt == 1 or time.monotonic() - last_beat > 15:
                            print(f"[重连] 相机拒绝 InitCommand（InitFail：可能未停在「连接到计算机」界面）；继续等待…", flush=True)
                            last_beat = time.monotonic()
                    except Exception as e2:
                        s2._teardown()
                        if time.monotonic() - last_beat > 15:
                            print(f"[重连] 等待相机上线…（第 {attempt} 次尝试：{type(e2).__name__}: {e2}）", flush=True)
                            last_beat = time.monotonic()
                if sess2 is None:
                    print("\n[结果] 到达结束时间，重连停止。", flush=True)
                    print(f"\n[结果] 本次已接收 {ok_total} 个文件；输出目录：{out_dir}", flush=True)
                    return 0 if ok_total > 0 else 3
                sess = sess2
                print(f"[重连] 成功 camera={sess.camera_name}；继续挂起 0x9010 队列…", flush=True)
    except KeyboardInterrupt:
        print("\n[接收] 用户中断", flush=True)
        try:
            sess.ready = False  # 可能正有 0x9010 挂起，别发 CloseSession
        except Exception:
            pass
    finally:
        try:
            sess.close()
        except Exception:
            pass
    print(f"\n[结果] 本次成功接收 {ok_total} 个文件；输出目录：{out_dir}", flush=True)
    return 0 if ok_total > 0 else 2


if __name__ == "__main__":
    sys.exit(main())
