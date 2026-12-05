#!/usr/bin/env python3
"""Виртуальный монитор для Windows.

При запуске выбирается роль устройства:
  * «Это монитор» — принимает изображение с другого устройства и показывает его в окне
    (можно на весь экран); мышь на этом мониторе управляет источником.
  * «Это экран» — отправляет свой экран на выбранный монитор: «Расширить» (второй экран
    Windows через виртуальный дисплей) или «Дублировать» (копия основного экрана).
"""
import ctypes
import hmac
import io
import json
import os
import queue
import re
import secrets
import shutil
import socket
import struct
import subprocess
import sys
import threading
import time
import tkinter as tk
import uuid
import webbrowser
import zlib
from tkinter import messagebox, simpledialog, ttk

import mss
from PIL import Image, ImageDraw

APP_NAME = "Виртуальный монитор"
DEFAULT_PORT = 5555
DISCOVERY_PORT = 5556
ANDROID_ACTIVITY = "com.example.virtualmonitor/.MainActivity"
RUN_KEY = r"Software\Microsoft\Windows\CurrentVersion\Run"
DRIVER_URL = "https://github.com/VirtualDrivers/Virtual-Display-Driver/releases"
IS_WIN = sys.platform == "win32"
NO_WINDOW = 0x08000000 if IS_WIN else 0

BG, SURFACE, SURFACE2, BORDER = "#0B1020", "#131A2E", "#1A2340", "#263154"
BLUE, BLUE_HOVER, GREEN, AMBER, RED = "#2D7BFF", "#2468D8", "#1ED6A0", "#FFB84D", "#FF6B6B"
TEXT, MUTED = "#EAF0FF", "#8E9BBF"

STATE_TEXT = {
    "connecting": "подключение…",
    "waiting": "ждём подтверждения на мониторе",
    "streaming": "передаём экран",
}


# ───────────────────────── Windows: DPI, мышь, курсор ─────────────────────────

def enable_dpi_awareness():
    if not IS_WIN:
        return
    try:
        ctypes.windll.shcore.SetProcessDpiAwareness(2)
    except Exception:
        try:
            ctypes.windll.user32.SetProcessDPIAware()
        except Exception:
            pass


class POINT(ctypes.Structure):
    _fields_ = [("x", ctypes.c_long), ("y", ctypes.c_long)]


def cursor_pos():
    if not IS_WIN:
        return None
    p = POINT()
    if ctypes.windll.user32.GetCursorPos(ctypes.byref(p)):
        return p.x, p.y
    return None


class Mouse:
    LDOWN, LUP, RDOWN, RUP = 0x0002, 0x0004, 0x0008, 0x0010

    @staticmethod
    def move(x, y):
        if IS_WIN:
            ctypes.windll.user32.SetCursorPos(int(x), int(y))

    @staticmethod
    def button(flag):
        if IS_WIN:
            ctypes.windll.user32.mouse_event(flag, 0, 0, 0, 0)


def base_dir():
    if getattr(sys, "frozen", False):
        return os.path.dirname(sys.executable)
    return os.path.dirname(os.path.abspath(__file__))


def list_monitors():
    """Физические и виртуальные мониторы Windows (без общего «всех экранов»)."""
    with mss.mss() as sct:
        return [dict(m) for m in sct.monitors[1:]]


def close_socket(sock):
    """shutdown() нужен, чтобы разбудить потоки, которые блокируются на чтении этого сокета."""
    if sock is None:
        return
    try:
        sock.shutdown(socket.SHUT_RDWR)
    except OSError:
        pass
    try:
        sock.close()
    except OSError:
        pass


def broadcast_targets():
    targets = {"255.255.255.255"}
    try:
        for ip in socket.gethostbyname_ex(socket.gethostname())[2]:
            if not ip.startswith("127."):
                targets.add(ip.rsplit(".", 1)[0] + ".255")
    except OSError:
        pass
    return targets


def parse_hostport(text, default_port):
    text = text.strip()
    if ":" in text:
        host, _, p = text.rpartition(":")
        try:
            return host.strip(), int(p)
        except ValueError:
            return text, default_port
    return text, default_port


def local_ips():
    ips = []
    try:
        for ip in socket.gethostbyname_ex(socket.gethostname())[2]:
            if not ip.startswith("127.") and ip not in ips:
                ips.append(ip)
    except OSError:
        pass
    return ips


def find_adb():
    """adb.exe рядом с программой (папка adb/) или из PATH."""
    local = os.path.join(base_dir(), "adb", "adb.exe" if IS_WIN else "adb")
    if os.path.isfile(local):
        return local
    return shutil.which("adb")


def run_adb(args, timeout=15):
    adb = find_adb()
    if not adb:
        raise FileNotFoundError("adb не найден")
    return subprocess.run(
        [adb] + args, capture_output=True, text=True, timeout=timeout, creationflags=NO_WINDOW,
    )


def adb_devices():
    """Телефоны, подключённые к ПК по USB: ([{serial, model, state}], подсказка)."""
    if not find_adb():
        return [], "adb не найден: положите папку adb рядом с программой или добавьте adb в PATH."
    try:
        r = run_adb(["devices", "-l"], timeout=10)
    except (OSError, subprocess.SubprocessError) as e:
        return [], f"adb не запустился: {e}"
    out = []
    note = ""
    for line in (r.stdout or "").splitlines()[1:]:
        parts = line.split()
        if len(parts) < 2:
            continue
        serial, state = parts[0], parts[1]
        model = ""
        m = re.search(r"model:(\S+)", line)
        if m:
            model = m.group(1).replace("_", " ")
        if state == "device":
            out.append({"serial": serial, "model": model or serial, "state": state})
        elif state == "unauthorized":
            note = "Телефон просит разрешить отладку по USB: подтвердите окно на экране телефона."
        elif state == "offline":
            note = "Телефон в состоянии offline: переподключите кабель."
    return out, note


def autostart_enabled():
    if not IS_WIN:
        return False
    try:
        import winreg

        with winreg.OpenKey(winreg.HKEY_CURRENT_USER, RUN_KEY) as k:
            winreg.QueryValueEx(k, "VirtualMonitor")
            return True
    except OSError:
        return False


def set_autostart(on):
    if not IS_WIN:
        return
    import winreg

    with winreg.OpenKey(winreg.HKEY_CURRENT_USER, RUN_KEY, 0, winreg.KEY_SET_VALUE) as k:
        if on:
            if getattr(sys, "frozen", False):
                cmd = f'"{sys.executable}" --background'
            else:
                cmd = f'"{sys.executable}" "{os.path.abspath(__file__)}" --background'
            winreg.SetValueEx(k, "VirtualMonitor", 0, winreg.REG_SZ, cmd)
        else:
            try:
                winreg.DeleteValue(k, "VirtualMonitor")
            except FileNotFoundError:
                pass


# ───────────────────────── Хранилище: сопряжение и доверие ─────────────────────────

class Store:
    """Постоянные данные: id этого ПК, сопряжённые мониторы и источники, которым мы доверяем."""

    def __init__(self, path=None):
        root = os.environ.get("APPDATA") or os.path.expanduser("~")
        self.path = path or os.path.join(root, "VirtualMonitor", "config.json")
        self.lock = threading.RLock()
        self.data = {}
        try:
            with open(self.path, encoding="utf-8") as f:
                d = json.load(f)
            if isinstance(d, dict):
                self.data = d
        except (OSError, ValueError):
            pass
        self.data.setdefault("trusted", {})  # id источника -> {name, token}
        self.data.setdefault("paired", {})  # id монитора -> {name, type, token, last_ip, port, remote}
        if not self.data.get("id"):
            self.data["id"] = uuid.uuid4().hex
            self._save()

    @property
    def id(self):
        return self.data["id"]

    def _save(self):
        try:
            os.makedirs(os.path.dirname(self.path), exist_ok=True)
            with open(self.path, "w", encoding="utf-8") as f:
                json.dump(self.data, f, ensure_ascii=False, indent=1)
        except OSError:
            pass

    # доверенные источники (мы — монитор)
    def is_trusted(self, sid, token):
        if not sid or not token:
            return False
        with self.lock:
            t = self.data["trusted"].get(sid)
        return bool(t) and hmac.compare_digest(str(t.get("token", "")), token)

    def add_trusted(self, sid, name, token):
        with self.lock:
            self.data["trusted"][sid] = {"name": name, "token": token}
            self._save()

    def clear_trusted(self):
        with self.lock:
            self.data["trusted"] = {}
            self._save()

    # сопряжённые мониторы (мы — источник)
    def paired_list(self):
        with self.lock:
            return sorted(((k, dict(v)) for k, v in self.data["paired"].items()), key=lambda t: t[1].get("name", ""))

    def get_paired(self, pid):
        with self.lock:
            p = self.data["paired"].get(pid)
            return dict(p) if p else None

    def upsert_paired(self, pid, name, kind, token, ip, port):
        with self.lock:
            old = self.data["paired"].get(pid, {})
            remote = old.get("remote", "")
            last_ip = old.get("last_ip", "")
            if ip and not ip.startswith("127.") and not (remote and parse_hostport(remote, port)[0] == ip):
                last_ip = ip
            self.data["paired"][pid] = {
                "name": name or old.get("name", "Устройство"),
                "type": kind or old.get("type", "phone"),
                "token": token or old.get("token", ""),
                "last_ip": last_ip,
                "port": port if last_ip == ip else old.get("port", port),
                "remote": remote,
            }
            self._save()

    def forget_paired(self, pid):
        with self.lock:
            self.data["paired"].pop(pid, None)
            self._save()

    def set_remote(self, pid, remote):
        with self.lock:
            if pid in self.data["paired"]:
                self.data["paired"][pid]["remote"] = remote.strip()
                self._save()

    def targets_for(self, pid, live=None):
        """Адреса по порядку: найденный в сети, последний известный, удалённый."""
        p = self.get_paired(pid)
        out = []
        if live:
            out.append((live[0], int(live[1])))
        if p:
            port = int(p.get("port") or DEFAULT_PORT)
            if p.get("last_ip"):
                out.append((p["last_ip"], port))
            if p.get("remote"):
                out.append(parse_hostport(p["remote"], port))
        seen, res = set(), []
        for t in out:
            if t not in seen:
                seen.add(t)
                res.append(t)
        return res


# ───────────────────────── Обнаружение устройств ─────────────────────────

class Discovery(threading.Thread):
    """Слушает UDP-объявления мониторов (телефонов и компьютеров)."""

    def __init__(self):
        super().__init__(daemon=True)
        self.devices = {}
        self.lock = threading.Lock()
        self.stop_flag = threading.Event()

    def run(self):
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        try:
            s.bind(("", DISCOVERY_PORT))
        except OSError:
            return
        s.settimeout(1.0)
        while not self.stop_flag.is_set():
            try:
                data, addr = s.recvfrom(2048)
            except socket.timeout:
                continue
            except OSError:
                break
            try:
                msg = json.loads(data.decode("utf-8", "replace"))
            except ValueError:
                continue
            if not isinstance(msg, dict) or msg.get("app") != "pm":
                continue
            with self.lock:
                self.devices[addr[0]] = {
                    "name": str(msg.get("name", "Устройство")),
                    "port": int(msg.get("port", DEFAULT_PORT)),
                    "type": str(msg.get("type", "phone")),
                    "id": str(msg.get("id", "")),
                    "seen": time.time(),
                }
        s.close()

    def snapshot(self):
        now = time.time()
        with self.lock:
            return [(ip, dict(d)) for ip, d in self.devices.items() if now - d["seen"] < 7]


class Announcer(threading.Thread):
    """Объявляет этот компьютер как монитор (UDP broadcast раз в 2 секунды)."""

    def __init__(self, name, port, dev_id=""):
        super().__init__(daemon=True)
        self.name, self.port, self.dev_id = name, port, dev_id
        self.stop_flag = threading.Event()

    def run(self):
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
        payload = json.dumps(
            {"app": "pm", "v": 3, "id": self.dev_id, "name": self.name, "port": self.port, "type": "pc"},
            ensure_ascii=False,
        ).encode("utf-8")
        while True:
            for t in broadcast_targets():
                try:
                    s.sendto(payload, (t, DISCOVERY_PORT))
                except OSError:
                    pass
            if self.stop_flag.wait(2.0):
                break
        s.close()


# ───────────────────────── Роль «экран»: передача на монитор ─────────────────────────

class Session(threading.Thread):
    """Отправляет выбранный монитор Windows на устройство-монитор."""

    def __init__(self, targets, mon, pc_name, store, monitor_id, token, notify, retries=0):
        super().__init__(daemon=True)
        self.targets = list(targets)
        self.host, self.port = self.targets[0]
        self.mon, self.pc_name, self.store = mon, pc_name, store
        self.monitor_id, self.token, self.notify, self.retries = monitor_id, token, notify, retries
        self.sock = None
        self.stop_flag = threading.Event()
        self.left_down = False

    def stop(self):
        self.stop_flag.set()
        close_socket(self.sock)

    def run(self):
        try:
            self._run()
        except Exception as e:  # noqa: BLE001
            if not self.stop_flag.is_set():
                self.notify("error", str(e))
        finally:
            if self.left_down:
                Mouse.button(Mouse.LUP)
                self.left_down = False
            close_socket(self.sock)
            self.notify("closed", "")

    def _connect(self):
        last = None
        for i, (h, p) in enumerate(self.targets):
            if self.stop_flag.is_set():
                raise ConnectionError("остановлено")
            self.notify("info", f"Подключаюсь к {h}:{p}…")
            try:
                s = socket.create_connection((h, p), timeout=8 if i == len(self.targets) - 1 else 3.5)
                self.host, self.port = h, p
                return s
            except OSError as e:
                last = e
        raise ConnectionError(
            f"не удалось подключиться ({last}). Проверьте, что на втором устройстве включён монитор."
        )

    def _run(self):
        name = self.pc_name.replace("\n", " ").replace("\t", " ").strip() or "PC"
        attempt = 0
        while True:
            sock = self._connect()
            self.sock = sock
            sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            f = sock.makefile("rb")
            sock.sendall(f"PM2 {name}\t{self.store.id}\t{self.token}\n".encode("utf-8"))
            self.notify("waiting", "Подтвердите подключение на мониторе…")
            sock.settimeout(40)
            line = f.readline()
            if line:
                break
            close_socket(sock)
            if attempt < self.retries and not self.stop_flag.is_set():
                attempt += 1
                self.notify("info", "Жду, пока запустится приложение на телефоне…")
                time.sleep(1.0)
                continue
            raise ConnectionError("монитор закрыл соединение")
        reply = line.decode("utf-8", "replace").strip()
        if reply == "DENIED":
            self.notify("denied", "Монитор отклонил подключение")
            return
        if not reply.startswith("{"):
            raise ConnectionError("неожиданный ответ монитора: " + reply[:40])
        cfg = json.loads(reply)
        sock.settimeout(None)

        # Сопряжение: монитор прислал токен («Запомнить») или мы уже сопряжены с ним
        mid = str(cfg.get("id") or self.monitor_id or "")
        new_token = str(cfg.get("token") or "")
        if mid and (new_token or self.store.get_paired(mid)):
            self.store.upsert_paired(
                mid, str(cfg.get("name") or self.host), str(cfg.get("type") or "phone"),
                new_token, self.host, self.port,
            )
            if new_token:
                self.notify("paired", str(cfg.get("name") or self.host))

        self.notify("streaming", "")
        threading.Thread(target=self._read_events, args=(f,), daemon=True).start()
        self._stream(
            sock,
            int(cfg["width"]),
            int(cfg["height"]),
            max(1, int(cfg["fps"])),
            int(cfg["quality"]),
        )

    def _stream(self, sock, max_w, max_h, fps, quality):
        mon = self.mon
        interval = 1.0 / fps
        last_key, last_sent = None, 0.0
        sent, t_stat = 0, time.time()
        with mss.mss() as sct:
            while not self.stop_flag.is_set():
                t0 = time.time()
                shot = sct.grab(mon)
                cur = cursor_pos()
                key = (zlib.adler32(shot.raw), cur)
                if key == last_key:
                    if t0 - last_sent > 5:
                        sock.sendall(struct.pack(">I", 0))  # keep-alive
                        last_sent = t0
                else:
                    img = Image.frombytes("RGB", shot.size, shot.bgra, "raw", "BGRX")
                    if img.width > max_w or img.height > max_h:
                        img.thumbnail((max_w, max_h), Image.BILINEAR)
                    self._draw_cursor(img, cur)
                    buf = io.BytesIO()
                    img.save(buf, "JPEG", quality=quality)
                    data = buf.getvalue()
                    sock.sendall(struct.pack(">I", len(data)) + data)
                    last_key, last_sent = key, t0
                    sent += 1
                now = time.time()
                if now - t_stat >= 1.0:
                    self.notify("stats", f"{sent} к/с")
                    sent, t_stat = 0, now
                spent = time.time() - t0
                if spent < interval:
                    time.sleep(interval - spent)

    def _draw_cursor(self, img, cur):
        """mss не захватывает курсор, поэтому рисуем стрелку сами."""
        if not cur:
            return
        m = self.mon
        cx, cy = cur[0] - m["left"], cur[1] - m["top"]
        if not (0 <= cx < m["width"] and 0 <= cy < m["height"]):
            return
        k = img.width / m["width"]
        s = max(0.9, min(2.2, img.width / 1280.0))
        x, y = cx * k, cy * k
        pts = [(0, 0), (0, 17), (4, 13), (7, 20), (10, 19), (7, 12), (12, 12)]
        ImageDraw.Draw(img).polygon(
            [(x + px * s, y + py * s) for px, py in pts], fill=(255, 255, 255), outline=(0, 0, 0)
        )

    def _read_events(self, f):
        try:
            for raw in f:
                if self.stop_flag.is_set():
                    break
                try:
                    ev = json.loads(raw)
                except ValueError:
                    continue
                if isinstance(ev, dict):
                    self._handle(ev)
        except (OSError, ValueError):
            pass

    def _handle(self, ev):
        try:
            x = self.mon["left"] + float(ev["x"]) * self.mon["width"]
            y = self.mon["top"] + float(ev["y"]) * self.mon["height"]
        except (KeyError, TypeError, ValueError):
            return
        t = ev.get("t")
        if t == "click":
            Mouse.move(x, y)
            if ev.get("b") == "right":
                Mouse.button(Mouse.RDOWN)
                Mouse.button(Mouse.RUP)
            else:
                Mouse.button(Mouse.LDOWN)
                Mouse.button(Mouse.LUP)
        elif t == "down":
            Mouse.move(x, y)
            Mouse.button(Mouse.LDOWN)
            self.left_down = True
        elif t == "move":
            Mouse.move(x, y)
        elif t == "up":
            Mouse.move(x, y)
            if self.left_down:
                Mouse.button(Mouse.LUP)
                self.left_down = False


# ───────────────────────── Роль «монитор»: приём изображения ─────────────────────────

class MonitorReceiver:
    """Принимает кадры от устройства-источника. Не зависит от tkinter."""

    MAX_W, MAX_H, FPS, QUALITY = 1920, 1080, 30, 70

    def __init__(self, name, notify, view_size, store, port=DEFAULT_PORT, announce=True):
        self.name, self.notify, self.view_size, self.store = name, notify, view_size, store
        self.port, self.announce = port, announce
        self.stop_flag = threading.Event()
        self.decisions = queue.Queue()
        self.srv = None
        self.announcer = None
        self.client = None
        self.send_lock = threading.Lock()
        self.cond = threading.Condition()
        self.pending = None
        self.latest = None
        self.latest_lock = threading.Lock()

    def start(self):
        srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        srv.bind(("", self.port))
        srv.listen(1)
        srv.settimeout(1.0)
        self.srv = srv
        if self.announce:
            self.announcer = Announcer(self.name, self.port, self.store.id)
            self.announcer.start()
        threading.Thread(target=self._accept_loop, daemon=True).start()

    def stop(self):
        self.stop_flag.set()
        self.decisions.put(0)
        if self.announcer:
            self.announcer.stop_flag.set()
        close_socket(self.client)
        close_socket(self.srv)

    def decide(self, value):
        """0 — отклонить, 1 — разрешить, 2 — разрешать всегда."""
        self.decisions.put(value)

    def take_latest(self):
        with self.latest_lock:
            img, self.latest = self.latest, None
        return img

    def send_event(self, ev):
        c = self.client
        if not c:
            return
        try:
            with self.send_lock:
                c.sendall((json.dumps(ev) + "\n").encode("utf-8"))
        except OSError:
            pass

    def _accept_loop(self):
        while not self.stop_flag.is_set():
            try:
                c, addr = self.srv.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            self._serve(c, addr[0])

    def _serve(self, c, ip):
        alive = threading.Event()
        try:
            c.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            c.settimeout(10)
            f = c.makefile("rb")
            hello = f.readline(600).decode("utf-8", "replace").strip()
            if not hello.startswith("PM2 "):
                c.sendall(b"ERR\n")
                return
            parts = hello[4:].split("\t")
            src = parts[0].strip()[:64] or "Устройство"
            sid = parts[1].strip()[:64] if len(parts) > 1 else ""
            tok = parts[2].strip()[:128] if len(parts) > 2 else ""
            # сопряжённое устройство (верные id и токен) подключается без запроса
            allowed = self.store.is_trusted(sid, tok)
            new_token = ""
            if allowed:
                self.notify("wake", src)
            else:
                while not self.decisions.empty():
                    self.decisions.get_nowait()
                self.notify("request", (src, ip))
                try:
                    d = self.decisions.get(timeout=30)
                except queue.Empty:
                    d = 0
                if d == 2 and sid:
                    new_token = secrets.token_hex(24)
                    self.store.add_trusted(sid, src, new_token)
                allowed = d >= 1
            if not allowed or self.stop_flag.is_set():
                c.sendall(b"DENIED\n")
                return
            cfg = {
                "width": self.MAX_W, "height": self.MAX_H, "fps": self.FPS, "quality": self.QUALITY,
                "id": self.store.id, "name": self.name, "type": "pc",
            }
            if new_token:
                cfg["token"] = new_token
            c.sendall((json.dumps(cfg, ensure_ascii=False) + "\n").encode("utf-8"))
            self.client = c
            alive.set()
            threading.Thread(target=self._decode_loop, args=(alive,), daemon=True).start()
            self.notify("connected", src)
            c.settimeout(15)
            while not self.stop_flag.is_set():
                hdr = f.read(4)
                if len(hdr) < 4:
                    break
                (n,) = struct.unpack(">I", hdr)
                if n == 0:
                    continue  # keep-alive
                if n > 20_000_000:
                    break
                data = f.read(n)
                if len(data) < n:
                    break
                with self.cond:
                    self.pending = data
                    self.cond.notify()
        except (OSError, ValueError):
            pass
        finally:
            alive.clear()
            self.client = None
            close_socket(c)
            self.notify("disconnected", "")

    def _decode_loop(self, alive):
        while alive.is_set() and not self.stop_flag.is_set():
            with self.cond:
                if self.pending is None:
                    self.cond.wait(0.5)
                data, self.pending = self.pending, None
            if data is None:
                continue
            try:
                img = Image.open(io.BytesIO(data))
                img.load()
                img = img.convert("RGB")
            except Exception:  # noqa: BLE001
                continue
            vw, vh = self.view_size()
            sc = min(vw / img.width, vh / img.height)
            nw, nh = max(1, int(img.width * sc)), max(1, int(img.height * sc))
            if (nw, nh) != img.size:
                img = img.resize((nw, nh), Image.BILINEAR)
            with self.latest_lock:
                self.latest = img


# ───────────────────────── Интерфейс ─────────────────────────

def make_button(parent, text, command, kind="primary"):
    palette = {
        "primary": (BLUE, "#FFFFFF", BLUE_HOVER),
        "outline": (SURFACE2, TEXT, BORDER),
        "danger": ("#3A1F2B", "#FF9A9A", "#4A2634"),
    }
    bg, fg, hover = palette[kind]
    b = tk.Button(
        parent, text=text, command=command, bg=bg, fg=fg,
        activebackground=hover, activeforeground=fg, relief="flat", bd=0,
        padx=18, pady=9, font=("Segoe UI", 10, "bold"), cursor="hand2",
    )
    b.bind("<Enter>", lambda e: b.configure(bg=hover))
    b.bind("<Leave>", lambda e: b.configure(bg=bg))
    return b


def make_card(parent):
    return tk.Frame(parent, bg=SURFACE, highlightthickness=1, highlightbackground=BORDER, bd=0)


def role_card(parent, icon, title, text, command):
    card = tk.Frame(parent, bg=SURFACE, highlightthickness=2, highlightbackground=BORDER, cursor="hand2")
    inner = tk.Frame(card, bg=SURFACE)
    inner.pack(fill="x", padx=22, pady=20)
    ic = tk.Label(inner, text=icon, bg=SURFACE, fg=BLUE, font=("Segoe UI Emoji", 30))
    ic.pack(side="left", padx=(0, 18))
    col = tk.Frame(inner, bg=SURFACE)
    col.pack(side="left", fill="x", expand=True)
    t1 = tk.Label(col, text=title, bg=SURFACE, fg=TEXT, font=("Segoe UI", 16, "bold"), anchor="w")
    t1.pack(fill="x")
    t2 = tk.Label(col, text=text, bg=SURFACE, fg=MUTED, font=("Segoe UI", 10), anchor="w",
                  justify="left", wraplength=520)
    t2.pack(fill="x", pady=(4, 0))
    widgets = [card, inner, ic, col, t1, t2]
    for w in widgets:
        w.bind("<Button-1>", lambda e: command())
        w.bind("<Enter>", lambda e: card.configure(highlightbackground=BLUE))
        w.bind("<Leave>", lambda e: card.configure(highlightbackground=BORDER))
    return card


class ScrollFrame(tk.Frame):
    """Прокручиваемая область: список устройств может не поместиться в окно."""

    def __init__(self, parent):
        super().__init__(parent, bg=BG)
        self.canvas = tk.Canvas(self, bg=BG, highlightthickness=0)
        self.bar = ttk.Scrollbar(self, orient="vertical", command=self.canvas.yview)
        self.inner = tk.Frame(self.canvas, bg=BG)
        self.inner.bind("<Configure>", lambda e: self.canvas.configure(scrollregion=self.canvas.bbox("all")))
        self._win = self.canvas.create_window((0, 0), window=self.inner, anchor="nw")
        self.canvas.bind("<Configure>", lambda e: self.canvas.itemconfigure(self._win, width=e.width))
        self.canvas.configure(yscrollcommand=self.bar.set)
        self.canvas.pack(side="left", fill="both", expand=True)
        self.bar.pack(side="right", fill="y")

    def wheel(self, e):
        self.canvas.yview_scroll(int(-e.delta / 120), "units")


class App(tk.Tk):
    def __init__(self, background=False):
        super().__init__()
        self.title(APP_NAME)
        self.configure(bg=BG)
        self.geometry("920x780")
        self.minsize(820, 640)

        self.background = background
        self.woken = False
        self.pc_name = socket.gethostname()
        self.store = Store()
        self.events = queue.Queue()
        self.mode = None
        self.status = tk.StringVar(value="Выберите роль этого компьютера.")

        # роль «экран»
        self.disc = None
        self.session = None
        self.state = None
        self.monitors = []
        self.manual_monitor = False
        self.sticky_status = False
        self._starting = False
        self._sig = None
        self.mon_var = tk.StringVar()
        self.ip_var = tk.StringVar()
        self.scroll = None
        self.usb_devices = []
        self.adb_note = ""
        self.adb_stop = threading.Event()

        # роль «монитор»
        self.receiver = None
        self.view_w, self.view_h = 1280, 720
        self.rect = (0, 0, 1, 1)
        self._photo = None
        self._img_item = None
        self._dlg = None
        self._frames = 0
        self._t_fps = time.time()
        self.mon_connected = False

        self._style()
        foot = tk.Frame(self, bg=SURFACE, highlightthickness=1, highlightbackground=BORDER)
        foot.pack(side="bottom", fill="x")
        tk.Label(
            foot, textvariable=self.status, bg=SURFACE, fg=MUTED, font=("Segoe UI", 10),
            anchor="w", padx=18, pady=10,
        ).pack(side="left", fill="x", expand=True)
        self.btn_driver = make_button(foot, "Драйвер дисплея", self.ensure_driver, "outline")
        self.foot = foot
        self.body = tk.Frame(self, bg=BG)
        self.body.pack(fill="both", expand=True)

        self.after(150, self._tick)
        self.protocol("WM_DELETE_WINDOW", self._close)
        if background:
            # запуск вместе с Windows: сразу монитор, окно свёрнуто, ждём подключения
            self.show_monitor()
            if self.mode == "monitor":
                self.iconify()
        else:
            self.show_role()

    def _style(self):
        st = ttk.Style(self)
        st.theme_use("clam")
        st.configure(
            "TCombobox", fieldbackground=SURFACE2, background=SURFACE2, foreground=TEXT,
            bordercolor=BORDER, lightcolor=SURFACE2, darkcolor=SURFACE2, arrowcolor=TEXT,
            selectbackground=SURFACE2, selectforeground=TEXT,
        )
        st.map("TCombobox", fieldbackground=[("readonly", SURFACE2)], foreground=[("readonly", TEXT)])
        self.option_add("*TCombobox*Listbox.background", SURFACE2)
        self.option_add("*TCombobox*Listbox.foreground", TEXT)
        self.option_add("*TCombobox*Listbox.selectBackground", BLUE)

    def _section(self, parent, text):
        tk.Label(parent, text=text, bg=BG, fg=TEXT, font=("Segoe UI", 12, "bold")).pack(
            anchor="w", pady=(16, 8)
        )

    # ───── переключение ролей ─────

    def _leave_mode(self):
        if self.session is not None:
            self.session.stop()
            self.session = None
        if self.disc is not None:
            self.disc.stop_flag.set()
            self.disc = None
        self.adb_stop.set()
        self.unbind_all("<MouseWheel>")
        self.scroll = None
        self.woken = False
        if self.receiver is not None:
            self.receiver.stop()
            self.receiver = None
        try:
            if self.attributes("-fullscreen"):
                self.attributes("-fullscreen", False)
        except tk.TclError:
            pass
        self.unbind("<Escape>")
        self.unbind("<F11>")
        if self._dlg is not None:
            try:
                self._dlg.destroy()
            except tk.TclError:
                pass
            self._dlg = None
        self.btn_driver.pack_forget()
        self.mode = None
        self.state = None
        self._sig = None
        self._starting = False
        self.sticky_status = False
        self.mon_connected = False
        self._img_item = None
        for w in self.body.winfo_children():
            w.destroy()

    def show_role(self):
        self._leave_mode()
        self.mode = "role"
        self.status.set("Выберите роль этого компьютера.")
        wrap = tk.Frame(self.body, bg=BG)
        wrap.pack(fill="both", expand=True, padx=40, pady=30)
        tk.Label(wrap, text="Виртуальный монитор", bg=BG, fg=TEXT, font=("Segoe UI", 26, "bold")).pack(anchor="w")
        tk.Label(
            wrap, text="Что будет делать этот компьютер?", bg=BG, fg=MUTED, font=("Segoe UI", 12)
        ).pack(anchor="w", pady=(4, 24))
        role_card(
            wrap, "🖥", "Это монитор",
            "Принимать изображение с другого устройства (компьютера или телефона) и показывать его "
            "в окне или на весь экран. Мышь на этом мониторе управляет источником.",
            self.show_monitor,
        ).pack(fill="x", pady=8)
        role_card(
            wrap, "📤", "Это экран",
            "Показывать экран этого компьютера на другом мониторе: «Расширить» (второй экран Windows) "
            "или «Дублировать» (копия основного экрана).",
            self.show_source,
        ).pack(fill="x", pady=8)

    def _header(self, parent, title, subtitle):
        row = tk.Frame(parent, bg=BG)
        row.pack(fill="x")
        col = tk.Frame(row, bg=BG)
        col.pack(side="left")
        tk.Label(col, text=title, bg=BG, fg=TEXT, font=("Segoe UI", 22, "bold")).pack(anchor="w")
        tk.Label(col, text=subtitle, bg=BG, fg=MUTED, font=("Segoe UI", 10)).pack(anchor="w")
        make_button(row, "Сменить роль", self.show_role, "outline").pack(side="right")

    # ───── роль «экран» ─────

    def show_source(self):
        self._leave_mode()
        self.mode = "source"
        self.status.set("Выберите монитор. Сопряжённые устройства подключаются одним нажатием.")
        self.disc = Discovery()
        self.disc.start()
        self.btn_driver.pack(side="right", padx=10, pady=6)

        self.scroll = ScrollFrame(self.body)
        self.scroll.pack(fill="both", expand=True, padx=(28, 12), pady=(22, 10))
        self.bind_all("<MouseWheel>", lambda e: self.scroll.wheel(e) if self.scroll else None)
        wrap = self.scroll.inner
        self._header(wrap, "Это экран", "Выберите монитор, на который показать этот компьютер")

        self._section(wrap, "Сопряжённые устройства")
        self.pair_frame = tk.Frame(wrap, bg=BG)
        self.pair_frame.pack(fill="x")

        self._section(wrap, "Мониторы рядом")
        self.dev_frame = tk.Frame(wrap, bg=BG)
        self.dev_frame.pack(fill="x")

        self._section(wrap, "USB (телефон подключён кабелем к этому ПК)")
        self.usb_frame = tk.Frame(wrap, bg=BG)
        self.usb_frame.pack(fill="x")

        self._section(wrap, "Какой монитор Windows отправлять при «Расширить»")
        row = tk.Frame(wrap, bg=BG)
        row.pack(fill="x")
        self.combo = ttk.Combobox(row, textvariable=self.mon_var, state="readonly", font=("Segoe UI", 10), width=52)
        self.combo.pack(side="left", ipady=4)
        self.combo.bind("<<ComboboxSelected>>", lambda e: setattr(self, "manual_monitor", True))
        make_button(row, "Обновить", self.refresh_monitors, "outline").pack(side="left", padx=10)
        tk.Label(
            wrap,
            text="После «Расширить» выбирается новый (последний) монитор. «Дублировать» отправляет основной монитор.",
            bg=BG, fg=MUTED, font=("Segoe UI", 9),
        ).pack(anchor="w", pady=(6, 0))

        self._section(wrap, "Подключение вручную")
        row2 = tk.Frame(wrap, bg=BG)
        row2.pack(fill="x", pady=(0, 20))
        tk.Entry(
            row2, textvariable=self.ip_var, bg=SURFACE2, fg=TEXT, insertbackground=TEXT, relief="flat",
            font=("Segoe UI", 11), highlightthickness=1, highlightbackground=BORDER,
            highlightcolor=BLUE, width=22,
        ).pack(side="left", ipady=7)
        make_button(row2, "Расширить по IP", lambda: self.on_manual(True), "outline").pack(side="left", padx=(10, 6))
        make_button(row2, "Дублировать по IP", lambda: self.on_manual(False), "outline").pack(side="left", padx=6)

        self.manual_monitor = False
        self.refresh_monitors()
        self.usb_devices, self.adb_note = [], ""
        self.adb_stop = threading.Event()
        threading.Thread(target=self._adb_poll, args=(self.adb_stop,), daemon=True).start()

    def _adb_poll(self, stop):
        while not stop.is_set():
            try:
                devs, note = adb_devices()
            except Exception as e:  # noqa: BLE001
                devs, note = [], str(e)
            if stop.is_set():
                break
            self.usb_devices, self.adb_note = devs, note
            stop.wait(3.0)

    def refresh_monitors(self):
        try:
            self.monitors = list_monitors()
        except Exception as e:  # noqa: BLE001
            self.monitors = []
            self.status.set(f"Не удалось получить список мониторов: {e}")
        labels = [
            f"Монитор {i + 1}: {m['width']}×{m['height']}   (x={m['left']}, y={m['top']})"
            for i, m in enumerate(self.monitors)
        ]
        if self.mode != "source":
            return
        self.combo["values"] = labels
        if labels and (not self.manual_monitor or not (0 <= self.combo.current() < len(labels))):
            self.combo.current(len(labels) - 1)

    def selected_monitor(self):
        if not self.monitors:
            return None
        i = self.combo.current()
        if not (0 <= i < len(self.monitors)):
            i = len(self.monitors) - 1
        return self.monitors[i]

    def session_host(self):
        if self.session is not None and self.session.is_alive():
            return self.session.host
        return None

    def _device_card(self, parent, name, subtitle, sub_color, buttons):
        card = make_card(parent)
        card.pack(fill="x", pady=5)
        inner = tk.Frame(card, bg=SURFACE)
        inner.pack(fill="x", padx=16, pady=12)
        left = tk.Frame(inner, bg=SURFACE)
        left.pack(side="left", fill="x", expand=True)
        tk.Label(left, text=name, bg=SURFACE, fg=TEXT, font=("Segoe UI", 13, "bold")).pack(anchor="w")
        tk.Label(left, text=subtitle, bg=SURFACE, fg=sub_color, font=("Segoe UI", 10)).pack(anchor="w")
        for text, cmd, kind in buttons:
            make_button(inner, text, cmd, kind).pack(side="right", padx=(8, 0))
        return card

    def _hint_card(self, parent, text):
        card = make_card(parent)
        card.pack(fill="x")
        tk.Label(
            card, text=text, bg=SURFACE, fg=MUTED, justify="left", font=("Segoe UI", 10),
            padx=16, pady=14, wraplength=700,
        ).pack(anchor="w")

    def _render_devices(self):
        devices = sorted(self.disc.snapshot(), key=lambda t: t[0]) if self.disc else []
        paired = self.store.paired_list()
        active = self.session_host()
        usb = list(self.usb_devices)
        sig = (
            tuple((ip, d["name"], d["port"], d["type"], d.get("id", "")) for ip, d in devices),
            tuple((pid, p.get("name"), p.get("last_ip"), p.get("remote"), p.get("port")) for pid, p in paired),
            active, self.state, tuple((u["serial"], u["model"]) for u in usb), self.adb_note,
        )
        if sig == self._sig:
            return
        self._sig = sig
        for fr in (self.pair_frame, self.dev_frame, self.usb_frame):
            for w in fr.winfo_children():
                w.destroy()

        live_by_id = {d["id"]: (ip, d) for ip, d in devices if d.get("id")}
        paired_ids = {pid for pid, _ in paired}

        # ── сопряжённые ──
        if not paired:
            self._hint_card(
                self.pair_frame,
                "Пока пусто. Подключитесь к монитору ниже и на мониторе выберите «Всегда» (на телефоне — «Запомнить»): "
                "устройство появится здесь и дальше будет подключаться одним нажатием.",
            )
        for pid, p in paired:
            live = live_by_id.get(pid)
            targets = self.store.targets_for(pid, (live[0], live[1]["port"]) if live else None)
            kind = "Компьютер" if p.get("type") == "pc" else "Телефон"
            hosts = {h for h, _ in targets}
            if active and active in hosts:
                sub = f"{kind}  ·  {active}  ·  " + STATE_TEXT.get(self.state, "")
                color = GREEN if self.state == "streaming" else AMBER
                buttons = [("Отключить", self.on_disconnect, "danger")]
            else:
                if live:
                    sub, color = f"{kind}  ·  в сети  ·  {live[0]}", GREEN
                elif p.get("remote"):
                    sub, color = f"{kind}  ·  не видно в сети  ·  есть удалённый адрес {p['remote']}", MUTED
                else:
                    sub, color = f"{kind}  ·  не видно в сети  ·  {p.get('last_ip', '')}", MUTED
                buttons = [
                    ("Забыть", lambda pid=pid: self.on_forget(pid), "outline"),
                    ("Адрес…", lambda pid=pid: self.on_remote(pid), "outline"),
                    ("Дублировать", lambda pid=pid, t=targets: self.on_start(t, False, pid, self._token(pid)), "outline"),
                    ("Расширить", lambda pid=pid, t=targets: self.on_start(t, True, pid, self._token(pid)), "primary"),
                ]
            self._device_card(self.pair_frame, p.get("name", "Устройство"), sub, color, buttons)

        # ── рядом (ещё не сопряжённые) ──
        nearby = [(ip, d) for ip, d in devices if not d.get("id") or d["id"] not in paired_ids]
        if not nearby:
            self._hint_card(
                self.dev_frame,
                "Новых устройств нет. На другом устройстве откройте приложение и выберите роль «Это монитор». "
                "Оба устройства должны быть в одной Wi-Fi/локальной сети.",
            )
        for ip, d in nearby:
            kind = "Компьютер" if d["type"] == "pc" else "Телефон"
            if active == ip:
                sub = f"{kind}  ·  {ip}  ·  " + STATE_TEXT.get(self.state, "")
                color = GREEN if self.state == "streaming" else AMBER
                buttons = [("Отключить", self.on_disconnect, "danger")]
            else:
                sub, color = f"{kind}  ·  {ip}", MUTED
                buttons = [
                    ("Дублировать", lambda ip=ip, d=d: self.on_start([(ip, d["port"])], False, d.get("id", ""), ""), "outline"),
                    ("Расширить монитор", lambda ip=ip, d=d: self.on_start([(ip, d["port"])], True, d.get("id", ""), ""), "primary"),
                ]
            self._device_card(self.dev_frame, d["name"], sub, color, buttons)
        if active and active not in {ip for ip, _ in devices} and not self._active_is_paired(active, paired):
            if active.startswith("127."):
                pass  # USB показывается в своём разделе
            else:
                self._device_card(
                    self.dev_frame, "Устройство (вручную)", f"{active}  ·  " + STATE_TEXT.get(self.state, ""),
                    AMBER, [("Отключить", self.on_disconnect, "danger")],
                )

        # ── USB ──
        if active and active.startswith("127."):
            self._device_card(
                self.usb_frame, "USB-подключение", STATE_TEXT.get(self.state, ""),
                GREEN if self.state == "streaming" else AMBER, [("Отключить", self.on_disconnect, "danger")],
            )
        elif usb:
            for u in usb:
                self._device_card(
                    self.usb_frame, u["model"], f"Телефон  ·  USB  ·  {u['serial']}", MUTED,
                    [
                        ("Дублировать", lambda sn=u["serial"]: self.on_usb(sn, False), "outline"),
                        ("Расширить монитор", lambda sn=u["serial"]: self.on_usb(sn, True), "primary"),
                    ],
                )
            self._hint_card_small(self.usb_frame, "Приложение на телефоне откроется само, вводить IP не нужно.")
        else:
            self._hint_card(
                self.usb_frame,
                self.adb_note or "Телефонов по USB не видно. Подключите кабель и включите на телефоне «Отладку по USB» "
                                 "(Настройки → Для разработчиков).",
            )

    def _hint_card_small(self, parent, text):
        tk.Label(parent, text=text, bg=BG, fg=MUTED, font=("Segoe UI", 9)).pack(anchor="w", pady=(2, 0))

    def _active_is_paired(self, active, paired):
        for pid, _ in paired:
            if active in {h for h, _ in self.store.targets_for(pid)}:
                return True
        return False

    def _token(self, pid):
        p = self.store.get_paired(pid)
        return (p or {}).get("token", "")

    def on_forget(self, pid):
        p = self.store.get_paired(pid) or {}
        if messagebox.askyesno(APP_NAME, f"Забыть устройство «{p.get('name', '')}»? Потребуется сопрячься заново."):
            self.store.forget_paired(pid)
            self._sig = None

    def on_remote(self, pid):
        p = self.store.get_paired(pid) or {}
        text = simpledialog.askstring(
            APP_NAME,
            "Удалённый адрес устройства (не из домашней сети): IP из Tailscale/ZeroTier, DDNS-имя или "
            "внешний IP с пробросом порта.\nПример: 100.64.0.5   или   home.example.com:5555\n"
            "Пусто — не использовать.",
            initialvalue=p.get("remote", ""), parent=self,
        )
        if text is not None:
            self.store.set_remote(pid, text)
            self._sig = None

    def on_start(self, targets, extend, monitor_id="", token="", retries=0):
        if not targets:
            messagebox.showinfo(APP_NAME, "Нет адреса для подключения.")
            return
        if self.session_host() or self._starting:
            messagebox.showinfo(APP_NAME, "Сначала отключите текущее устройство.")
            return
        self._starting = True
        self.sticky_status = False
        if extend:
            self.status.set("Расширяю рабочий стол на второй монитор…")
            self._run_extend_cmd()
            self.after(2500, lambda: self._start_session(targets, True, monitor_id, token, retries))
        else:
            self._start_session(targets, False, monitor_id, token, retries)

    def _run_extend_cmd(self):
        if not IS_WIN:
            return
        try:
            subprocess.Popen(["DisplaySwitch.exe", "/extend"], creationflags=NO_WINDOW)
        except OSError:
            pass

    def _start_session(self, targets, extend, monitor_id, token, retries):
        self._starting = False
        if self.mode != "source":
            return
        self.refresh_monitors()
        if extend:
            if len(self.monitors) < 2:
                self.status.set("Второй монитор не появился: нужен драйвер виртуального дисплея.")
                self.ensure_driver()
                return
            mon = self.selected_monitor()
        else:
            if not self.monitors:
                self.status.set("Не найден ни один монитор.")
                return
            mon = self.monitors[0]
        self.state = "connecting"
        self.session = Session(
            targets, mon, self.pc_name, self.store, monitor_id, token,
            lambda k, t: self.events.put((k, t)), retries=retries,
        )
        self.session.start()
        self._sig = None

    def on_disconnect(self):
        if self.session is not None:
            self.session.stop()

    def on_manual(self, extend):
        text = self.ip_var.get().strip()
        if not text:
            messagebox.showinfo(APP_NAME, "Введите IP монитора, например 192.168.1.50")
            return
        host, port = parse_hostport(text, DEFAULT_PORT)
        self.on_start([(host, port)], extend)

    def on_usb(self, serial, extend):
        """USB: пробрасываем порт, при необходимости будим приложение на телефоне и подключаемся."""
        self.status.set("USB: готовлю подключение…")
        threading.Thread(target=self._usb_worker, args=(serial, extend), daemon=True).start()

    def _usb_worker(self, serial, extend):
        try:
            r = run_adb(["-s", serial, "forward", f"tcp:{DEFAULT_PORT}", f"tcp:{DEFAULT_PORT}"])
            if r.returncode != 0:
                self.events.put(("usb_err", "adb forward не удался:\n" + (r.stderr or r.stdout)))
                return
            # открыть приложение на телефоне и включить монитор, даже если оно было закрыто
            run_adb(
                ["-s", serial, "shell", "am", "start", "-n", ANDROID_ACTIVITY,
                 "--ez", "start_monitor", "true", "--ez", "wake", "true"],
            )
        except (OSError, subprocess.SubprocessError) as e:
            self.events.put(("usb_err", f"adb не запустился: {e}"))
            return
        self.events.put(("usb_go", extend))

    def ensure_driver(self):
        drv_dir = os.path.join(base_dir(), "driver")
        installer = None
        if os.path.isdir(drv_dir):
            for n in sorted(os.listdir(drv_dir)):
                if n.lower().endswith((".exe", ".msi")):
                    installer = os.path.join(drv_dir, n)
                    break
        if installer:
            if messagebox.askyesno(
                APP_NAME,
                "Для расширенного монитора Windows нужен драйвер виртуального дисплея.\n\n"
                "Запустить установку сейчас? (потребуется подтверждение администратора)",
            ):
                if IS_WIN:
                    ctypes.windll.shell32.ShellExecuteW(None, "runas", installer, None, None, 1)
                messagebox.showinfo(
                    APP_NAME, "Когда установка завершится, нажмите «Расширить монитор» ещё раз."
                )
        else:
            if messagebox.askyesno(
                APP_NAME,
                "Не найден драйвер виртуального дисплея (папка driver рядом с программой пуста).\n\n"
                "Открыть страницу загрузки драйвера?\nПосле установки нажмите «Расширить монитор» снова.",
            ):
                webbrowser.open(DRIVER_URL)

    # ───── роль «монитор» ─────

    def show_monitor(self):
        self._leave_mode()
        self.mode = "monitor"
        self.status.set("Ожидание источника…")

        self.topbar = tk.Frame(self.body, bg=BG)
        self.topbar.pack(side="top", fill="x", padx=20, pady=(14, 8))
        tk.Label(
            self.topbar, text="Это монитор", bg=BG, fg=TEXT, font=("Segoe UI", 20, "bold")
        ).pack(side="left")
        make_button(self.topbar, "Сменить роль", self.show_role, "outline").pack(side="right")
        make_button(self.topbar, "На весь экран (F11)", self.toggle_fullscreen, "outline").pack(side="right", padx=8)
        make_button(self.topbar, "Забыть сопряжённые", self.forget_trusted, "outline").pack(side="right")
        self.btn_auto = make_button(self.topbar, self._auto_text(), self.toggle_autostart, "outline")
        self.btn_auto.pack(side="right", padx=8)

        self.canvas = tk.Canvas(self.body, bg="black", highlightthickness=0)
        self.canvas.pack(fill="both", expand=True, padx=20, pady=(0, 14))
        self.canvas.bind("<Configure>", self._on_resize)
        self.canvas.bind("<ButtonPress-1>", lambda e: self._mouse("down", e))
        self.canvas.bind("<B1-Motion>", lambda e: self._mouse("move", e))
        self.canvas.bind("<ButtonRelease-1>", lambda e: self._mouse("up", e))
        self.canvas.bind("<Button-3>", lambda e: self._mouse("rclick", e))
        self.bind("<F11>", self.toggle_fullscreen)
        self.bind("<Escape>", self.exit_fullscreen)
        self._img_item = None
        self._show_hint()

        self.receiver = MonitorReceiver(
            self.pc_name,
            lambda k, t: self.events.put((k, t)),
            lambda: (max(self.view_w, 2), max(self.view_h, 2)),
            self.store,
        )
        try:
            self.receiver.start()
        except OSError as e:
            if self.background:
                sys.exit(0)  # монитор уже запущен в другом окне
            messagebox.showerror(
                APP_NAME,
                f"Не удалось открыть порт {DEFAULT_PORT}: {e}\nВозможно, монитор уже запущен в другом окне.",
            )
            self.show_role()
            return
        self.after(15, self._draw_loop)

    def _show_hint(self):
        self.canvas.delete("hint")
        self.canvas.create_text(
            self.view_w // 2, self.view_h // 2, tag="hint", fill="#8E9BBF", justify="center",
            font=("Segoe UI", 16),
            text=f"Ожидание источника…\n\nЭтот монитор виден в сети как «{self.pc_name}».\n"
                 "На другом устройстве выберите роль «Это экран» и нажмите «Расширить» или «Дублировать».\n\n"
                 "Адреса для подключения вручную / из другой сети: "
                 + (", ".join(f"{ip}:{DEFAULT_PORT}" for ip in local_ips()) or "нет сети"),
        )

    def _on_resize(self, e):
        self.view_w, self.view_h = e.width, e.height
        if self._img_item is None:
            self._show_hint()

    def toggle_fullscreen(self, event=None):
        if self.mode != "monitor":
            return
        fs = not bool(self.attributes("-fullscreen"))
        self.attributes("-fullscreen", fs)
        if fs:
            self.topbar.pack_forget()
            self.foot.pack_forget()
            self.canvas.pack_configure(padx=0, pady=0)
        else:
            self.exit_fullscreen()

    def exit_fullscreen(self, event=None):
        if self.mode != "monitor":
            return
        if self.attributes("-fullscreen"):
            self.attributes("-fullscreen", False)
        self.canvas.pack_forget()
        self.foot.pack_forget()
        self.foot.pack(side="bottom", fill="x")
        self.topbar.pack_forget()
        self.topbar.pack(side="top", fill="x", padx=20, pady=(14, 8))
        self.canvas.pack(fill="both", expand=True, padx=20, pady=(0, 14))

    def forget_trusted(self):
        self.store.clear_trusted()
        self.status.set("Сопряжённые источники забыты: каждое подключение нужно подтверждать.")

    def _auto_text(self):
        return "Запуск с Windows: " + ("вкл" if autostart_enabled() else "выкл")

    def toggle_autostart(self):
        if not IS_WIN:
            messagebox.showinfo(APP_NAME, "Автозапуск доступен только в Windows.")
            return
        try:
            set_autostart(not autostart_enabled())
        except OSError as e:
            messagebox.showerror(APP_NAME, f"Не удалось изменить автозапуск: {e}")
            return
        self.btn_auto.configure(text=self._auto_text())
        if autostart_enabled():
            self.status.set("Программа будет запускаться свёрнутой и ждать подключения; окно откроется само.")

    def wake_window(self, fullscreen=False):
        """Показать окно поверх остальных (когда подключение пришло, а окно было свёрнуто)."""
        try:
            self.deiconify()
            self.lift()
            self.attributes("-topmost", True)
            self.after(600, lambda: self.attributes("-topmost", False))
            self.focus_force()
            if fullscreen and self.mode == "monitor" and not self.attributes("-fullscreen"):
                self.toggle_fullscreen()
        except tk.TclError:
            pass

    def _mouse(self, kind, e):
        if self.receiver is None or not self.mon_connected:
            return
        x0, y0, w, h = self.rect
        if w <= 1 or h <= 1:
            return
        x = min(max((e.x - x0) / w, 0.0), 1.0)
        y = min(max((e.y - y0) / h, 0.0), 1.0)
        if kind == "rclick":
            self.receiver.send_event({"t": "click", "x": x, "y": y, "b": "right"})
        else:
            self.receiver.send_event({"t": kind, "x": x, "y": y})

    def _draw_loop(self):
        if self.mode != "monitor" or self.receiver is None:
            return
        img = self.receiver.take_latest()
        if img is not None:
            from PIL import ImageTk  # импорт здесь, чтобы не требовать Tk при тестах

            x0 = (self.view_w - img.width) // 2
            y0 = (self.view_h - img.height) // 2
            self._photo = ImageTk.PhotoImage(img)
            if self._img_item is None:
                self.canvas.delete("hint")
                self._img_item = self.canvas.create_image(x0, y0, anchor="nw", image=self._photo)
            else:
                self.canvas.coords(self._img_item, x0, y0)
                self.canvas.itemconfig(self._img_item, image=self._photo)
            self.rect = (x0, y0, img.width, img.height)
            self._frames += 1
        now = time.time()
        if now - self._t_fps >= 1.0:
            if self.mon_connected:
                self.status.set(f"Получение: {self._frames} к/с")
            self._frames, self._t_fps = 0, now
        self.after(10, self._draw_loop)

    def _ask_request(self, src, ip):
        if self._dlg is not None:
            return
        dlg = tk.Toplevel(self)
        self._dlg = dlg
        dlg.title("Запрос на подключение")
        dlg.configure(bg=SURFACE)
        dlg.transient(self)
        dlg.resizable(False, False)
        tk.Label(
            dlg, text=f"«{src}» ({ip}) хочет показать свой экран на этом мониторе.",
            bg=SURFACE, fg=TEXT, wraplength=400, justify="left", font=("Segoe UI", 11), padx=22, pady=20,
        ).pack()
        row = tk.Frame(dlg, bg=SURFACE)
        row.pack(pady=(0, 18), padx=18)

        def answer(d):
            if self.receiver is not None:
                self.receiver.decide(d)
            if self._dlg is not None:
                self._dlg.destroy()
                self._dlg = None

        make_button(row, "Разрешить", lambda: answer(1)).pack(side="left", padx=6)
        make_button(row, "Всегда", lambda: answer(2), "outline").pack(side="left", padx=6)
        make_button(row, "Отклонить", lambda: answer(0), "danger").pack(side="left", padx=6)
        dlg.protocol("WM_DELETE_WINDOW", lambda: answer(0))
        try:
            dlg.grab_set()
        except tk.TclError:
            pass

    # ───── события из потоков ─────

    def _on_event(self, kind, text):
        if self.mode == "monitor":
            if kind == "request":
                self.wake_window()
                self._ask_request(*text)
            elif kind == "wake":
                self.wake_window()
            elif kind == "connected":
                self.mon_connected = True
                self.status.set(f"Подключено: {text}")
                if self.background or self.state_minimized:
                    self.woken = True
                self.wake_window(fullscreen=self.woken)
            elif kind == "disconnected":
                self.mon_connected = False
                if self.woken:
                    # окно открылось само — после отключения прячем обратно
                    self.woken = False
                    self.exit_fullscreen()
                    if self.background:
                        self.iconify()
                if self._dlg is not None:
                    self._dlg.destroy()
                    self._dlg = None
                if self._img_item is not None:
                    self.canvas.delete(self._img_item)
                    self._img_item = None
                self.status.set("Источник отключился. Ожидание…")
                self._show_hint()
            return
        if self.mode != "source":
            return
        if kind == "usb_go":
            self.on_start([("127.0.0.1", DEFAULT_PORT)], text, retries=10)
            return
        if kind == "usb_err":
            self.status.set("USB: ошибка")
            messagebox.showerror(APP_NAME, text)
            return
        if kind == "paired":
            self.sticky_status = False
            self.status.set(f"Устройство «{text}» сопряжено: оно в списке «Сопряжённые устройства».")
            self._sig = None
            return
        if kind == "waiting":
            self.state = "waiting"
            self.status.set(text)
        elif kind == "streaming":
            self.state = "streaming"
            self.status.set("Подключено. Перетащите окна на новый экран (он справа от основного).")
        elif kind == "stats":
            if self.state == "streaming":
                self.status.set(f"Передача: {text}")
        elif kind == "denied":
            self.sticky_status = True
            self.status.set(text)
        elif kind == "error":
            self.sticky_status = True
            self.status.set("Ошибка: " + text)
        elif kind == "info":
            self.status.set(text)
        elif kind == "closed":
            self.state = None
            self.session = None
            if not self.sticky_status:
                self.status.set("Отключено.")
            self.sticky_status = False
        self._sig = None

    def _tick(self):
        try:
            while True:
                kind, text = self.events.get_nowait()
                self._on_event(kind, text)
        except queue.Empty:
            pass
        if self.mode == "source":
            self._render_devices()
        self.after(150, self._tick)

    @property
    def state_minimized(self):
        try:
            return self.wm_state() == "iconic"
        except tk.TclError:
            return False

    def _close(self):
        self._leave_mode()
        self.destroy()


def main():
    enable_dpi_awareness()
    App(background="--background" in sys.argv[1:]).mainloop()


if __name__ == "__main__":
    main()
