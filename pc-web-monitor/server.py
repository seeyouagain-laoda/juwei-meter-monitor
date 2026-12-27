"""炬为 / ATorch 通用 PC 端实时监控工作台（纯 Python 标准库，零 pip 依赖）。

特性：
  1. 通过 Win32 API (ctypes) 直接读写 \\\\.\\COMx（9600 8N1），带超时与断线自动重连，拔插不卡死。
  2. 自动枚举本机传出端 Bluetooth SPP 端口（排除空传入占位口），无硬编码设备地址。
  3. 实测精确校验口径：((sum(pkt[3:35]) & 0xFF) ^ 0x44)，兼容旧版 sum(pkt[2:35]) ^ 0x44。
  4. 换设备自动分段统计：无电(<2V)或电流低于 0.03A 持续 2 秒后再回升，自动结算上一台设备并开启新段。
  5. 默认关闭自动 CSV 落盘（auto_log=False），仅在用户手动开启开关后写入 UTF-8 BOM CSV。
"""

from __future__ import annotations

import collections
import ctypes
import ctypes.wintypes as wt
import csv
import datetime as dt
import io
import json
import math
import mimetypes
import os
import pathlib
import queue
import re
import subprocess
import sys
import threading
import time
import urllib.parse
import webbrowser
import winreg
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any, Deque, Dict, List, Optional

if getattr(sys, "frozen", False):
    RESOURCE_DIR = pathlib.Path(getattr(sys, "_MEIPASS", pathlib.Path(sys.executable).resolve().parent))
    BASE_DIR = pathlib.Path(sys.executable).resolve().parent
else:
    RESOURCE_DIR = pathlib.Path(__file__).resolve().parent
    BASE_DIR = RESOURCE_DIR

LOG_DIR = BASE_DIR / "logs"
LOG_DIR.mkdir(parents=True, exist_ok=True)
INDEX_HTML = RESOURCE_DIR / "index.html"

HOST = "127.0.0.1"
PORT = int(os.environ.get("JUWEI_PORT", "18960"))
FRAME_LEN = 36
MAX_HISTORY = 10800  # 1Hz 下可保存 3 小时实时曲线


# ==================== Win32 串口封装（零 pyserial 依赖） ====================

GENERIC_READ = 0x80000000
GENERIC_WRITE = 0x40000000
OPEN_EXISTING = 3
INVALID_HANDLE_VALUE = ctypes.c_void_p(-1).value
PURGE_RXCLEAR = 0x0008
PURGE_TXCLEAR = 0x0004


class DCB(ctypes.Structure):
    _fields_ = [
        ("DCBlength", wt.DWORD),
        ("BaudRate", wt.DWORD),
        ("fFlags", wt.DWORD),
        ("wReserved", wt.WORD),
        ("XonLim", wt.WORD),
        ("XoffLim", wt.WORD),
        ("ByteSize", wt.BYTE),
        ("Parity", wt.BYTE),
        ("StopBits", wt.BYTE),
        ("XonChar", ctypes.c_char),
        ("XoffChar", ctypes.c_char),
        ("ErrorChar", ctypes.c_char),
        ("EofChar", ctypes.c_char),
        ("EvtChar", ctypes.c_char),
        ("wReserved1", wt.WORD),
    ]


class COMMTIMEOUTS(ctypes.Structure):
    _fields_ = [
        ("ReadIntervalTimeout", wt.DWORD),
        ("ReadTotalTimeoutMultiplier", wt.DWORD),
        ("ReadTotalTimeoutConstant", wt.DWORD),
        ("WriteTotalTimeoutMultiplier", wt.DWORD),
        ("WriteTotalTimeoutConstant", wt.DWORD),
    ]


kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
kernel32.CreateFileW.restype = wt.HANDLE
kernel32.CreateFileW.argtypes = [
    wt.LPCWSTR, wt.DWORD, wt.DWORD, ctypes.c_void_p, wt.DWORD, wt.DWORD, wt.HANDLE
]
kernel32.ReadFile.restype = wt.BOOL
kernel32.ReadFile.argtypes = [
    wt.HANDLE, ctypes.c_void_p, wt.DWORD, ctypes.POINTER(wt.DWORD), ctypes.c_void_p
]
kernel32.WriteFile.restype = wt.BOOL
kernel32.WriteFile.argtypes = [
    wt.HANDLE, ctypes.c_void_p, wt.DWORD, ctypes.POINTER(wt.DWORD), ctypes.c_void_p
]
kernel32.GetCommState.restype = wt.BOOL
kernel32.SetCommState.restype = wt.BOOL
kernel32.SetCommTimeouts.restype = wt.BOOL
kernel32.PurgeComm.restype = wt.BOOL
kernel32.CloseHandle.restype = wt.BOOL


class Win32Serial:
    """轻量可靠 Win32 串口读写器，支持超时返回与安全关闭。"""

    def __init__(self, port: str, baudrate: int = 9600, timeout_ms: int = 800) -> None:
        self.port = port
        path = port if port.startswith("\\\\.\\") else f"\\\\.\\{port}"
        handle = kernel32.CreateFileW(
            path, GENERIC_READ | GENERIC_WRITE, 0, None, OPEN_EXISTING, 0, None
        )
        if not handle or handle == INVALID_HANDLE_VALUE:
            err = ctypes.get_last_error()
            raise OSError(err, ctypes.FormatError(err).strip() or f"打开 {port} 失败 (err={err})")
        self.handle = handle

        dcb = DCB()
        dcb.DCBlength = ctypes.sizeof(DCB)
        if not kernel32.GetCommState(self.handle, ctypes.byref(dcb)):
            self.close()
            raise OSError("GetCommState 失败")
        dcb.BaudRate = baudrate
        dcb.ByteSize = 8
        dcb.Parity = 0      # NOPARITY
        dcb.StopBits = 0    # ONESTOPBIT
        dcb.fFlags = 0x0001  # fBinary = 1
        if not kernel32.SetCommState(self.handle, ctypes.byref(dcb)):
            self.close()
            raise OSError("SetCommState 失败")

        timeouts = COMMTIMEOUTS(
            ReadIntervalTimeout=50,
            ReadTotalTimeoutMultiplier=0,
            ReadTotalTimeoutConstant=timeout_ms,
            WriteTotalTimeoutMultiplier=0,
            WriteTotalTimeoutConstant=500,
        )
        kernel32.SetCommTimeouts(self.handle, ctypes.byref(timeouts))
        kernel32.PurgeComm(self.handle, PURGE_RXCLEAR | PURGE_TXCLEAR)

    def read(self, size: int = 128) -> bytes:
        if not self.handle:
            return b""
        buf = ctypes.create_string_buffer(size)
        got = wt.DWORD(0)
        ok = kernel32.ReadFile(self.handle, buf, size, ctypes.byref(got), None)
        if not ok:
            err = ctypes.get_last_error()
            raise OSError(err, ctypes.FormatError(err).strip() or f"ReadFile 失败 (err={err})")
        return buf.raw[: got.value]

    def write(self, data: bytes) -> int:
        if not self.handle:
            raise OSError("串口未打开")
        written = wt.DWORD(0)
        ok = kernel32.WriteFile(self.handle, data, len(data), ctypes.byref(written), None)
        if not ok:
            err = ctypes.get_last_error()
            raise OSError(err, ctypes.FormatError(err).strip() or f"WriteFile 失败 (err={err})")
        return written.value

    def close(self) -> None:
        if self.handle:
            try:
                kernel32.CloseHandle(self.handle)
            except Exception:
                pass
            self.handle = None


# ==================== 端口自动发现（优先传出蓝牙 SPP） ====================

def list_serial_ports() -> List[Dict[str, Any]]:
    """列出当前系统可用 COM 口并标注传出蓝牙 SPP 优先级。"""
    ports: Dict[str, Dict[str, Any]] = {}
    try:
        with winreg.OpenKey(winreg.HKEY_LOCAL_MACHINE, r"HARDWARE\DEVICEMAP\SERIALCOMM") as key:
            i = 0
            while True:
                try:
                    dev_name, com_name, _ = winreg.EnumValue(key, i)
                    ports[com_name] = {
                        "port": com_name,
                        "label": f"{com_name} ({dev_name.split(chr(92))[-1]})",
                        "is_outgoing_bt": False,
                        "priority": 10,
                    }
                    i += 1
                except OSError:
                    break
    except OSError:
        pass

    # 通过 PowerShell 读取 PnP 实例 ID 区分传出蓝牙口 (非 000000000000) 与传入空口
    try:
        ps = (
            "Get-PnpDevice -PresentOnly -Class Ports -ErrorAction SilentlyContinue | "
            "Select-Object FriendlyName, InstanceId | ConvertTo-Json -Compress"
        )
        raw = subprocess.check_output(
            ["powershell", "-NoProfile", "-Command", ps],
            timeout=5,
            creationflags=0x08000000,  # CREATE_NO_WINDOW
        ).decode("utf-8", "replace").strip()
        if raw:
            items = json.loads(raw)
            if isinstance(items, dict):
                items = [items]
            for it in items:
                fn = str(it.get("FriendlyName") or "")
                iid = str(it.get("InstanceId") or "")
                m = re.search(r"\((COM\d+)\)", fn)
                if not m:
                    continue
                com = m.group(1)
                entry = ports.setdefault(
                    com,
                    {"port": com, "label": fn, "is_outgoing_bt": False, "priority": 10},
                )
                if "BTHENUM" in iid:
                    if "000000000000" in iid:
                        entry["label"] = f"{com} · 蓝牙传入占位口（跳过）"
                        entry["priority"] = 99
                    else:
                        mac_m = re.search(r"([0-9A-Fa-f]{12})_", iid)
                        mac_str = mac_m.group(1).upper() if mac_m else ""
                        entry["is_outgoing_bt"] = True
                        entry["label"] = f"{com} · 蓝牙 SPP 传出" + (f" ({mac_str[-4:]})" if mac_str else "")
                        entry["priority"] = 1
    except Exception:
        pass

    result = sorted(ports.values(), key=lambda x: (x["priority"], x["port"]))
    return result


# ==================== ATorch FF 55 协议解析与命令构造 ====================

def atorch_checksum(data: bytes, start: int = 3, end: Optional[int] = None) -> int:
    stop = len(data) - 1 if end is None else end
    return (sum(data[start:stop]) & 0xFF) ^ 0x44


def build_command(cmd: int, dev_type: int = 0x03, d0: int = 0, d1: int = 0, d2: int = 0, d3: int = 0) -> bytes:
    """构造 10 字节远控指令（与官方 APK MainActivity->send 字节一致）。"""
    pkt = bytearray([0xFF, 0x55, 0x11, dev_type, cmd, d0, d1, d2, d3, 0x00])
    pkt[9] = (sum(pkt[2:9]) & 0xFF) ^ 0x44
    return bytes(pkt)


def decode_frame(frame: bytes) -> Optional[Dict[str, Any]]:
    if len(frame) != FRAME_LEN or frame[0] != 0xFF or frame[1] != 0x55:
        return None
    msg_type = frame[2]
    dev_type = frame[3]
    if msg_type != 0x01 or dev_type not in (0x03, 0x02):
        return None

    actual_cs = frame[35]
    ok = actual_cs in (atorch_checksum(frame, 3, 35), atorch_checksum(frame, 2, 35))

    u16 = lambda o: (frame[o] << 8) | frame[o + 1]
    u24 = lambda o: (frame[o] << 16) | (frame[o + 1] << 8) | frame[o + 2]
    u32 = lambda o: (frame[o] << 24) | (frame[o + 1] << 16) | (frame[o + 2] << 8) | frame[o + 3]

    if dev_type == 0x03:
        vbus = u24(4) / 100.0
        ibus = u24(7) / 100.0
        cap_mah = float(u24(10))
        ele_wh = u32(13) / 100.0
        dm = u16(17) / 100.0
        dp = u16(19) / 100.0
        temp = float(u16(21))
        hours = u16(23)
        mins = frame[25]
        secs = frame[26]
        backlight = frame[27]
        ovp_v = u16(28) / 100.0
        ocp_a = u16(32) / 100.0
    else:
        vbus = u24(4) / 10.0
        ibus = u24(7) / 1000.0
        cap_mah = u24(10) * 10.0
        ele_wh = u32(13) / 100.0
        dm = 0.0
        dp = 0.0
        temp = float(u16(24))
        hours = u16(26)
        mins = frame[28]
        secs = frame[29]
        backlight = frame[30]
        ovp_v = 0.0
        ocp_a = 0.0

    power = vbus * ibus
    now_ms = int(time.time() * 1000)

    # 客观供电档位与直白健康提示（不做无根据厂商私有协议猜测）
    if vbus < 2.0:
        tier = "未供电"
        health = ("idle", "无输入电压")
    elif vbus >= 23.0:
        tier = "28V+ 高压"
        health = ("ok", "高压扩展供电")
    elif vbus >= 18.0:
        tier = "20V 高压"
        health = ("ok", "20V 供电正常")
    elif vbus >= 13.8:
        tier = "15V 快充"
        health = ("ok", "15V 供电正常")
    elif vbus >= 10.8:
        tier = "12V 快充"
        health = ("ok", "12V 供电正常")
    elif vbus >= 7.8:
        tier = "9V 快充"
        health = ("ok", "9V 供电正常")
    elif vbus > 5.7:
        tier = f"{vbus:.1f}V 调压"
        health = ("ok", "连续调压供电")
    else:
        tier = "5V 供电"
        if vbus < 4.70:
            health = ("danger", f"5V 严重偏低（{vbus:.2f}V），检查线缆或供电口")
        elif vbus < 4.90:
            health = ("warn", f"5V 略低（压降 -{5.0 - vbus:.2f}V）")
        elif ibus < 0.05:
            health = ("idle", "轻载待机 / 设备可能已充满")
        else:
            health = ("ok", "5V 供电稳定")

    if temp >= 45.0:
        health = ("danger", f"温度偏高（{temp:.0f}°C）")

    return {
        "ts": now_ms,
        "time_str": dt.datetime.now().strftime("%H:%M:%S"),
        "vbus": round(vbus, 3),
        "ibus": round(ibus, 3),
        "power": round(power, 3),
        "dp": round(dp, 2),
        "dm": round(dm, 2),
        "temp": round(temp, 1),
        "meter_mah": round(cap_mah, 1),
        "meter_wh": round(ele_wh, 2),
        "meter_elapsed": f"{hours}:{mins:02d}:{secs:02d}",
        "backlight_s": backlight,
        "ovp_v": round(ovp_v, 2),
        "ocp_a": round(ocp_a, 2),
        "dev_type": dev_type,
        "checksum_ok": ok,
        "tier": tier,
        "health_level": health[0],
        "health_text": health[1],
        "raw_hex": " ".join(f"{x:02X}" for x in frame),
    }


# ==================== 采集核心与状态管理 ====================

class MonitorHub:
    def __init__(self) -> None:
        self.lock = threading.Lock()
        self.subscribers: List[queue.Queue[str]] = []
        self.history: Deque[Dict[str, Any]] = collections.deque(maxlen=MAX_HISTORY)
        self.segments: List[Dict[str, Any]] = []
        self.latest: Optional[Dict[str, Any]] = None
        self.events: Deque[Dict[str, str]] = collections.deque(maxlen=60)

        self.status: str = "initializing"
        self.status_msg: str = "正在搜索真实蓝牙串口..."
        self.target_port: str = ""
        self.dev_type: int = 0x03
        self.price_per_kwh: float = 0.60

        self.serial_conn: Optional[Win32Serial] = None
        self.stop_event = threading.Event()
        self.reconnect_event = threading.Event()
        self.last_rx_ts: float = 0.0
        self.rx_count: int = 0
        self.retry_delay: float = 3.0

        # 当前设备分段统计（换设备自动新开一段）
        self.cur_seg: Dict[str, Any] = self._new_seg("当前设备")
        self.low_current_since: Optional[float] = None
        self.was_low_current: bool = False

        # CSV 日志自动保存（默认关闭！只有手动点击开启后才创建文件并写入）
        self.csv_path: Optional[pathlib.Path] = None
        self.csv_file = None
        self.csv_writer = None
        self.auto_log: bool = False
        self.log_interval_s: float = 1.0
        self.last_log_t: float = 0.0
        self.auto_stop_low_a: bool = False
        self.auto_stop_since: Optional[float] = None
        self.auto_log_rows: int = 0
        self.cur_note: str = ""

        self.worker = threading.Thread(target=self._run_loop, daemon=True)
        self.worker.start()

    def _open_csv(self) -> None:
        if self.csv_file:
            try:
                self.csv_file.flush()
                self.csv_file.close()
            except Exception:
                pass
        ts = dt.datetime.now().strftime("%Y%m%d_%H%M%S")
        self.csv_path = LOG_DIR / f"Juwei_{ts}.csv"
        self.csv_file = open(self.csv_path, "w", newline="", encoding="utf-8-sig")
        self.csv_writer = csv.writer(self.csv_file)
        self.csv_writer.writerow([
            "时间", "备注", "电压(V)", "电流(A)", "功率(W)", "表体温度(C)",
            "D+(V)", "D-(V)", "分段序号", "表体累计(mAh)", "表体累计(Wh)", "校验"
        ])
        self.csv_file.flush()
        self.auto_log_rows = 0

    def set_auto_log(self, enabled: bool) -> Dict[str, Any]:
        with self.lock:
            if enabled == self.auto_log:
                return {"ok": True, "auto_log": self.auto_log, "csv_name": self.csv_path.name if self.csv_path else ""}
            self.auto_log = enabled
            if enabled:
                self._open_csv()
                msg = f"已开启日志自动保存：{self.csv_path.name}"
            else:
                if self.csv_file:
                    try:
                        self.csv_file.flush()
                        self.csv_file.close()
                    except Exception:
                        pass
                    self.csv_file = None
                    self.csv_writer = None
                msg = "已关闭日志自动保存（当前文件已安全落盘）"
        self._log_event("ok" if enabled else "warn", msg)
        self._push_event({"type": "autolog", "auto_log": self.auto_log, "csv_name": self.csv_path.name if self.csv_path else ""})
        return {"ok": True, "auto_log": self.auto_log, "csv_name": self.csv_path.name if self.csv_path else "", "msg": msg}

    def _new_seg(self, label: str = "") -> Dict[str, Any]:
        now = time.time()
        idx = len(self.segments) + 1
        return {
            "id": idx,
            "label": label or f"设备段 #{idx}",
            "start_ts": int(now * 1000),
            "start_str": dt.datetime.now().strftime("%H:%M:%S"),
            "end_str": "",
            "duration_s": 0.0,
            "samples": 0,
            "mah": 0.0,
            "wh": 0.0,
            "sum_v": 0.0,
            "sum_i": 0.0,
            "sum_p": 0.0,
            "i_max": 0.0,
            "p_max": 0.0,
            "v_min": 999.0,
            "v_max": 0.0,
            "_last_t": now,
        }

    def _finalize_seg(self, seg: Dict[str, Any]) -> Dict[str, Any]:
        n = max(1, seg["samples"])
        return {
            "id": seg["id"],
            "label": seg["label"],
            "start_str": seg["start_str"],
            "end_str": seg["end_str"] or dt.datetime.now().strftime("%H:%M:%S"),
            "duration_s": round(seg["duration_s"], 1),
            "samples": seg["samples"],
            "mah": round(seg["mah"], 2),
            "wh": round(seg["wh"], 4),
            "v_avg": round(seg["sum_v"] / n, 3),
            "v_min": round(0.0 if seg["v_min"] == 999.0 else seg["v_min"], 3),
            "v_max": round(seg["v_max"], 3),
            "i_avg": round(seg["sum_i"] / n, 3),
            "i_max": round(seg["i_max"], 3),
            "p_avg": round(seg["sum_p"] / n, 3),
            "p_max": round(seg["p_max"], 3),
        }

    def _push_event(self, payload: Dict[str, Any]) -> None:
        raw = f"data: {json.dumps(payload, ensure_ascii=False)}\n\n"
        dead: List[queue.Queue[str]] = []
        with self.lock:
            for q in self.subscribers:
                try:
                    q.put_nowait(raw)
                except queue.Full:
                    dead.append(q)
            for q in dead:
                self.subscribers.remove(q)

    def _ingest(self, sample: Dict[str, Any]) -> None:
        now = time.time()
        with self.lock:
            self.last_rx_ts = now
            self.rx_count += 1
            self.dev_type = sample["dev_type"]

            # 换设备自动分段逻辑：无供电(v<2V)或电流<0.03A 持续 >= 2.0s 后再回升 >= 0.05A
            # （避开快充协议自身 <1s 的短暂重握手抖动）
            is_idle = (sample["vbus"] < 2.0) or (sample["ibus"] < 0.03)
            if is_idle:
                if self.low_current_since is None:
                    self.low_current_since = now
                elif now - self.low_current_since >= 2.0:
                    self.was_low_current = True
            else:
                if self.was_low_current and sample["vbus"] >= 2.0 and sample["ibus"] >= 0.05 and self.cur_seg["samples"] >= 2:
                    self.cur_seg["end_str"] = dt.datetime.now().strftime("%H:%M:%S")
                    self.segments.insert(0, self._finalize_seg(self.cur_seg))
                    if len(self.segments) > 30:
                        self.segments.pop()
                    self.cur_seg = self._new_seg()
                    self.cur_note = ""
                    self._log_event("ok", f"检测到换设备（断流≥2s），已归档并开启段 #{self.cur_seg['id']}")
                self.low_current_since = None
                self.was_low_current = False

            seg = self.cur_seg
            dt_s = min(max(now - seg["_last_t"], 0.0), 5.0)
            seg["_last_t"] = now
            seg["duration_s"] += dt_s
            seg["samples"] += 1
            seg["mah"] += sample["ibus"] * 1000.0 * (dt_s / 3600.0)
            seg["wh"] += sample["power"] * (dt_s / 3600.0)
            seg["sum_v"] += sample["vbus"]
            seg["sum_i"] += sample["ibus"]
            seg["sum_p"] += sample["power"]
            seg["i_max"] = max(seg["i_max"], sample["ibus"])
            seg["p_max"] = max(seg["p_max"], sample["power"])
            seg["v_min"] = min(seg["v_min"], sample["vbus"])
            seg["v_max"] = max(seg["v_max"], sample["vbus"])

            sample["seg_id"] = seg["id"]
            sample["seg_label"] = seg["label"]
            self.latest = sample
            self.history.append(sample)

            if self.auto_log and self.csv_writer and self.csv_file:
                if now - self.last_log_t >= max(0.5, self.log_interval_s - 0.1):
                    self.last_log_t = now
                    self.csv_writer.writerow([
                        dt.datetime.now().strftime("%Y-%m-%d %H:%M:%S"),
                        seg["label"],
                        sample["vbus"], sample["ibus"], sample["power"], sample["temp"],
                        sample["dp"], sample["dm"],
                        seg["id"], sample["meter_mah"], sample["meter_wh"],
                        "OK" if sample["checksum_ok"] else "ERR"
                    ])
                    self.auto_log_rows += 1
                    if self.auto_log_rows % 5 == 0:
                        self.csv_file.flush()

                # 可选低流自动停止封存（参考 POWER-Z 触发停止机制：电流 < 0.05A 持续 60s）
                if self.auto_stop_low_a:
                    if sample["ibus"] < 0.05:
                        if self.auto_stop_since is None:
                            self.auto_stop_since = now
                        elif now - self.auto_stop_since >= 60.0:
                            self.auto_log = False
                            self.auto_stop_since = None
                            try:
                                self.csv_file.flush()
                                self.csv_file.close()
                            except Exception:
                                pass
                            self.csv_file = None
                            self.csv_writer = None
                    else:
                        self.auto_stop_since = None

            seg_snap = self._finalize_seg(seg)
            hist_segs = list(self.segments[:10])

        self._push_event({
            "type": "sample",
            "sample": sample,
            "cur_seg": seg_snap,
            "segments": hist_segs,
            "status": self.status,
            "status_msg": self.status_msg,
            "port": self.target_port,
            "rx_count": self.rx_count,
            "auto_log": self.auto_log,
            "auto_log_rows": self.auto_log_rows,
        })

    def _log_event(self, level: str, msg: str) -> None:
        item = {
            "time": dt.datetime.now().strftime("%H:%M:%S"),
            "level": level,
            "msg": msg,
        }
        with self.lock:
            self.events.appendleft(item)
        self._push_event({"type": "event", "event": item})

    def _set_status(self, status: str, msg: str) -> None:
        changed = (status != self.status) or (msg != self.status_msg)
        with self.lock:
            self.status = status
            self.status_msg = msg
        if changed:
            lvl = "ok" if status == "connected" else ("warn" if status in ("connecting", "stale") else "danger")
            self._log_event(lvl, msg)
        self._push_event({
            "type": "status",
            "status": status,
            "status_msg": msg,
            "port": self.target_port,
        })

    def list_csv_files(self) -> List[Dict[str, Any]]:
        items: List[Dict[str, Any]] = []
        for f in sorted(LOG_DIR.glob("*.csv"), key=lambda x: x.stat().st_mtime, reverse=True):
            try:
                st = f.stat()
                with open(f, "r", encoding="utf-8-sig", errors="replace") as fp:
                    rows = max(0, sum(1 for _ in fp) - 1)
                items.append({
                    "name": f.name,
                    "size": st.st_size,
                    "rows": rows,
                    "mtime": dt.datetime.fromtimestamp(st.st_mtime).strftime("%Y-%m-%d %H:%M:%S"),
                })
            except Exception:
                pass
        return items[:30]

    def new_segment(self, label: str = "") -> None:
        with self.lock:
            if self.cur_seg["samples"] > 0:
                self.cur_seg["end_str"] = dt.datetime.now().strftime("%H:%M:%S")
                self.segments.insert(0, self._finalize_seg(self.cur_seg))
                if len(self.segments) > 30:
                    self.segments.pop()
            self.cur_seg = self._new_seg(label)
            self.cur_note = label
        self._push_event({"type": "segments", "segments": self.segments[:20]})

    def set_seg_note(self, label: str) -> None:
        with self.lock:
            clean = label.strip()[:32]
            if clean:
                self.cur_seg["label"] = clean
                self.cur_note = clean
        self._push_event({"type": "note", "label": self.cur_seg["label"]})

    def clear_history(self) -> None:
        with self.lock:
            self.history.clear()
            self.cur_seg = self._new_seg("当前设备")
        self._push_event({"type": "clear"})

    def switch_port(self, port: str = "") -> None:
        with self.lock:
            if port:
                self.target_port = port
            self.retry_delay = 3.0
        self.reconnect_event.set()

    def send_cmd(self, action: str) -> Dict[str, Any]:
        mapping = {
            "reset_wh": build_command(0x01, self.dev_type),
            "reset_ah": build_command(0x02, self.dev_type),
            "reset_time": build_command(0x03, self.dev_type),
            "reset_all": build_command(0x05, self.dev_type),
            "next_page": build_command(0x31, self.dev_type),
            "backlight_60": build_command(0x21, self.dev_type, 0, 0, 0, 60),
        }
        pkt = mapping.get(action)
        if not pkt:
            return {"ok": False, "msg": "未知指令"}
        conn = self.serial_conn
        if not conn:
            return {"ok": False, "msg": "串口尚未连接"}
        try:
            conn.write(pkt)
            return {"ok": True, "msg": f"已下发：{action}"}
        except Exception as exc:
            return {"ok": False, "msg": f"下发失败：{exc}"}

    def snapshot(self) -> Dict[str, Any]:
        with self.lock:
            return {
                "status": self.status,
                "status_msg": self.status_msg,
                "port": self.target_port,
                "price_per_kwh": self.price_per_kwh,
                "latest": self.latest,
                "cur_seg": self._finalize_seg(self.cur_seg),
                "segments": list(self.segments[:10]),
                "history": list(self.history)[-600:],
                "csv_name": self.csv_path.name if self.csv_path else "",
                "auto_log": self.auto_log,
                "auto_log_rows": self.auto_log_rows,
                "log_interval_s": self.log_interval_s,
                "auto_stop_low_a": self.auto_stop_low_a,
                "csv_files": self.list_csv_files(),
                "events": list(self.events),
                "rx_count": self.rx_count,
                "last_rx_ts": int(self.last_rx_ts * 1000) if self.last_rx_ts else 0,
                "server_ts": int(time.time() * 1000),
            }

    def _run_loop(self) -> None:
        buf = bytearray()
        while not self.stop_event.is_set():
            self.reconnect_event.clear()

            port = self.target_port
            if not port:
                ports = [p for p in list_serial_ports() if p.get("priority", 10) < 99]
                if ports:
                    port = ports[0]["port"]
                    with self.lock:
                        self.target_port = port
                else:
                    self._set_status("disconnected", "未检测到真实蓝牙传出串口，3秒后重试...")
                    self.reconnect_event.wait(3.0)
                    continue

            self._set_status("connecting", f"正在连接 {port} (9600 8N1)...")
            try:
                conn = Win32Serial(port, 9600, timeout_ms=900)
                self.serial_conn = conn
                self.retry_delay = 3.0
            except Exception as exc:
                self._set_status("disconnected", f"{port} 未就绪：{exc}（{int(self.retry_delay)}s 后重试）")
                self.reconnect_event.wait(self.retry_delay)
                self.retry_delay = min(15.0, self.retry_delay + 3.0)
                continue

            self._set_status("connected", f"已连接 {port} · 实时接收中")
            buf.clear()
            last_pkt_t = time.time()

            try:
                while not self.stop_event.is_set() and not self.reconnect_event.is_set():
                    chunk = conn.read(128)
                    if chunk:
                        buf.extend(chunk)
                        # 流式寻找 FF 55 帧头
                        while len(buf) >= FRAME_LEN:
                            idx = buf.find(b"\xff\x55")
                            if idx < 0:
                                keep = buf[-1:] if buf[-1:] == b"\xff" else b""
                                buf = bytearray(keep)
                                break
                            if idx > 0:
                                del buf[:idx]
                            if len(buf) < FRAME_LEN:
                                break
                            frame = bytes(buf[:FRAME_LEN])
                            del buf[:FRAME_LEN]
                            sample = decode_frame(frame)
                            if sample:
                                last_pkt_t = time.time()
                                if self.status != "connected":
                                    self._set_status("connected", f"已连接 {port} · 实时接收中")
                                self._ingest(sample)
                    else:
                        if time.time() - last_pkt_t > 3.5:
                            self._set_status("stale", f"{port} 超过 3.5s 无新数据（可能换设备断流/重启），等待恢复...")
                        if time.time() - last_pkt_t > 12.0:
                            break  # 触发主动重连
            except Exception as exc:
                self._set_status("disconnected", f"{port} 连接中断：{exc}（自动重连中）")
            finally:
                try:
                    conn.close()
                except Exception:
                    pass
                self.serial_conn = None

            if not self.reconnect_event.is_set() and not self.stop_event.is_set():
                self.reconnect_event.wait(2.0)


HUB = MonitorHub()


# ==================== HTTP + SSE 服务 ====================

class Handler(BaseHTTPRequestHandler):
    def log_message(self, format: str, *args: Any) -> None:
        return  # 静音常规日志

    def _send_json(self, obj: Any, status: int = 200) -> None:
        raw = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def do_GET(self) -> None:
        parsed = urllib.parse.urlparse(self.path)
        path = parsed.path

        if path == "/" or path == "/index.html":
            data = INDEX_HTML.read_bytes()
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Cache-Control", "no-store")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)
            return

        if path == "/api/snapshot":
            self._send_json(HUB.snapshot())
            return

        if path == "/api/ports":
            self._send_json({"ports": list_serial_ports()})
            return

        if path == "/api/logs":
            self._send_json({"files": HUB.list_csv_files()})
            return

        if path.startswith("/api/logs/"):
            fname = pathlib.Path(urllib.parse.unquote(path[len("/api/logs/"):])).name
            fpath = LOG_DIR / fname
            if fpath.is_file() and fpath.suffix.lower() == ".csv":
                raw = fpath.read_bytes()
                self.send_response(200)
                self.send_header("Content-Type", "text/csv; charset=utf-8")
                self.send_header("Content-Disposition", f'attachment; filename="{fname}"')
                self.send_header("Content-Length", str(len(raw)))
                self.end_headers()
                self.wfile.write(raw)
                return
            self.send_error(404)
            return

        if path == "/api/csv":
            with HUB.lock:
                rows = list(HUB.history)
            out = io.StringIO()
            out.write("\ufeff")
            w = csv.writer(out)
            w.writerow(["时间", "备注", "电压(V)", "电流(A)", "功率(W)", "表体温度(C)", "D+(V)", "D-(V)", "分段", "表体(mAh)", "表体(Wh)"])
            for r in rows:
                w.writerow([
                    r["time_str"], r.get("seg_label", ""), r["vbus"], r["ibus"], r["power"],
                    r["temp"], r["dp"], r["dm"], r.get("seg_id", 1),
                    r["meter_mah"], r["meter_wh"]
                ])
            raw = out.getvalue().encode("utf-8")
            fn = f"Juwei_{dt.datetime.now().strftime('%Y%m%d_%H%M%S')}.csv"
            self.send_response(200)
            self.send_header("Content-Type", "text/csv; charset=utf-8")
            self.send_header("Content-Disposition", f'attachment; filename="{fn}"')
            self.send_header("Content-Length", str(len(raw)))
            self.end_headers()
            self.wfile.write(raw)
            return

        if path == "/events":
            self.send_response(200)
            self.send_header("Content-Type", "text/event-stream; charset=utf-8")
            self.send_header("Cache-Control", "no-cache")
            self.send_header("Connection", "keep-alive")
            self.end_headers()
            q: queue.Queue[str] = queue.Queue(maxsize=64)
            with HUB.lock:
                HUB.subscribers.append(q)
            try:
                # 连接建立先发一次心跳状态
                init_msg = f"data: {json.dumps({'type': 'status', 'status': HUB.status, 'status_msg': HUB.status_msg, 'port': HUB.target_port}, ensure_ascii=False)}\n\n"
                self.wfile.write(init_msg.encode("utf-8"))
                self.wfile.flush()
                while True:
                    try:
                        msg = q.get(timeout=15.0)
                        self.wfile.write(msg.encode("utf-8"))
                        self.wfile.flush()
                    except queue.Empty:
                        self.wfile.write(b": keepalive\n\n")
                        self.wfile.flush()
            except (BrokenPipeError, ConnectionResetError, OSError):
                pass
            finally:
                with HUB.lock:
                    if q in HUB.subscribers:
                        HUB.subscribers.remove(q)
            return

        self.send_error(404)

    def do_POST(self) -> None:
        parsed = urllib.parse.urlparse(self.path)
        length = int(self.headers.get("Content-Length") or "0")
        body = json.loads(self.rfile.read(length).decode("utf-8") or "{}") if length > 0 else {}

        if parsed.path == "/api/connect":
            port = str(body.get("port", "")).strip()
            HUB.switch_port(port)
            self._send_json({"ok": True})
            return

        if parsed.path == "/api/cmd":
            self._send_json(HUB.send_cmd(str(body.get("action", ""))))
            return

        if parsed.path == "/api/segment":
            HUB.new_segment(str(body.get("label", "")))
            self._send_json({"ok": True})
            return

        if parsed.path == "/api/note":
            HUB.set_seg_note(str(body.get("label", "")))
            self._send_json({"ok": True, "label": HUB.cur_seg["label"]})
            return

        if parsed.path == "/api/autolog":
            enabled = bool(body.get("enabled", False))
            if "interval_s" in body:
                try:
                    HUB.log_interval_s = max(1.0, min(60.0, float(body["interval_s"])))
                except Exception:
                    pass
            if "auto_stop_low_a" in body:
                HUB.auto_stop_low_a = bool(body["auto_stop_low_a"])
            self._send_json(HUB.set_auto_log(enabled))
            return

        if parsed.path == "/api/logcfg":
            if "interval_s" in body:
                try:
                    HUB.log_interval_s = max(1.0, min(60.0, float(body["interval_s"])))
                except Exception:
                    pass
            if "auto_stop_low_a" in body:
                HUB.auto_stop_low_a = bool(body["auto_stop_low_a"])
            self._send_json({"ok": True, "log_interval_s": HUB.log_interval_s, "auto_stop_low_a": HUB.auto_stop_low_a})
            return

        if parsed.path == "/api/clear":
            HUB.clear_history()
            self._send_json({"ok": True})
            return

        if parsed.path == "/api/price":
            try:
                p = float(body.get("price", 0.6))
                with HUB.lock:
                    HUB.price_per_kwh = max(0.0, min(10.0, p))
                self._send_json({"ok": True, "price": HUB.price_per_kwh})
            except Exception:
                self._send_json({"ok": False}, 400)
            return

        self.send_error(404)


def _find_chromium_app_exe() -> Optional[str]:
    candidates = [
        r"C:\Program Files (x86)\Microsoft\Edge\Application\msedge.exe",
        r"C:\Program Files\Microsoft\Edge\Application\msedge.exe",
        r"C:\Program Files\Google\Chrome\Application\chrome.exe",
        r"C:\Program Files (x86)\Google\Chrome\Application\chrome.exe",
    ]
    for path in candidates:
        if os.path.isfile(path):
            return path
    return None


def _launch_desktop_window(url: str, force_browser: bool = False) -> Optional[subprocess.Popen]:
    if not force_browser:
        exe = _find_chromium_app_exe()
        if exe:
            profile_dir = BASE_DIR / ".juwei_app_profile"
            try:
                return subprocess.Popen(
                    [
                        exe,
                        f"--app={url}",
                        "--window-size=1360,860",
                        "--disable-features=msEdgeStartupBoost",
                        f"--user-data-dir={profile_dir}",
                    ],
                    stdout=subprocess.DEVNULL,
                    stderr=subprocess.DEVNULL,
                )
            except Exception:
                pass
    webbrowser.open(url)
    return None


def main() -> None:
    is_frozen = bool(getattr(sys, "frozen", False))
    want_app = is_frozen or ("--app" in sys.argv)
    force_browser = "--browser" in sys.argv

    bind_port = PORT
    server: Optional[ThreadingHTTPServer] = None
    for candidate in (PORT, 0):
        try:
            server = ThreadingHTTPServer((HOST, candidate), Handler)
            bind_port = int(server.server_address[1])
            break
        except OSError:
            continue
    if server is None:
        raise RuntimeError("无法绑定本地 HTTP 端口")

    url = f"http://{HOST}:{bind_port}"
    print(f"炬为监控 PC 版已启动: {url}", flush=True)
    print(f"CSV 日志目录（默认关闭，手动开启后写入）: {LOG_DIR}", flush=True)

    srv_thread = threading.Thread(target=server.serve_forever, daemon=True)
    srv_thread.start()

    app_proc: Optional[subprocess.Popen] = None
    if want_app or force_browser:
        time.sleep(0.35)
        app_proc = _launch_desktop_window(url, force_browser=force_browser)

    try:
        if app_proc is not None:
            app_proc.wait()
        else:
            while srv_thread.is_alive():
                srv_thread.join(timeout=0.5)
    except KeyboardInterrupt:
        pass
    finally:
        HUB.stop_event.set()
        if HUB.csv_file:
            try:
                HUB.csv_file.close()
            except Exception:
                pass
        server.shutdown()
        server.server_close()


if __name__ == "__main__":
    main()
