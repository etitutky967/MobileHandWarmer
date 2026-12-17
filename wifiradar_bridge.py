"""WifiRadar köprüsü: ESP32-S3'ü USB'den otomatik bulur, arayüzü tarayıcıda açar.

Her tarayıcıda çalışır (Firefox dahil): sayfa http://127.0.0.1:8765 adresinden
sunulur, cihaz satırları Server-Sent Events ile gelir, komutlar POST /cmd ile gider.
Gereken tek paket pyserial (esptool ile birlikte zaten kurulu).
"""
import json
import os
import queue
import sys
import threading
import time
import webbrowser
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

try:
    import serial
    from serial.tools import list_ports
except ImportError:
    print("pyserial yok, kuruluyor...")
    os.system(f'"{sys.executable}" -m pip install --user pyserial')
    import serial
    from serial.tools import list_ports

HOST, PORT = "127.0.0.1", 8765
ESP_VID = 0x303A
HERE = os.path.dirname(os.path.abspath(__file__))
HTML = os.path.join(HERE, "WifiRadar.html")
LOG = os.path.join(HERE, "bridge.log")
_log_lock = threading.Lock()


def log(msg):
    line = time.strftime("%H:%M:%S ") + str(msg)
    print(line)
    with _log_lock:
        try:
            with open(LOG, "a", encoding="utf-8") as f:
                f.write(line + "\n")
        except Exception:
            pass

clients = []            # one queue per open browser tab
clients_lock = threading.Lock()
port_state = {"connected": False, "port": None}
ser = None
ser_lock = threading.Lock()


def broadcast(event, data):
    msg = f"event: {event}\ndata: {data}\n\n".encode("utf-8")
    with clients_lock:
        for q in clients:
            try:
                q.put_nowait(msg)
            except queue.Full:
                pass


forced_port = None     # set by a probe that found a WifiRadar on a non-Espressif VID


def describe_ports():
    out = []
    for p in list_ports.comports():
        vid = f"{p.vid:04X}" if p.vid is not None else "----"
        pid = f"{p.pid:04X}" if p.pid is not None else "----"
        out.append(f"{p.device} [{vid}:{pid}] {p.description}")
    return out


def find_esp():
    for p in list_ports.comports():
        if p.vid == ESP_VID:
            return p.device
    if forced_port and any(p.device == forced_port for p in list_ports.comports()):
        return forced_port
    return None


def probe_ports():
    """Open every COM port, send hello, and look for a WifiRadar answer."""
    global forced_port
    for p in list_ports.comports():
        if port_state["connected"] and p.device == port_state["port"]:
            return p.device
        try:
            with serial.Serial(p.device, 115200, timeout=0.3) as s:
                try:
                    s.dtr = True
                except Exception:
                    pass
                s.reset_input_buffer()
                s.write(b"hello\n")
                t0, data = time.time(), b""
                while time.time() - t0 < 1.5:
                    data += s.read(256)
                    if b'"type":"state"' in data or b'"dev":"WifiRadar"' in data:
                        forced_port = p.device
                        return p.device
        except Exception as e:
            log(f"yoklama {p.device}: {e}")
    return None


_last_state_log = [0.0, None]


def log_device_line(text):
    """Cihazin hello/olay satirlarini ve 5 sn'de bir durum ozetini bridge.log'a yaz."""
    try:
        m = json.loads(text)
    except Exception:
        return
    t = m.get("type")
    if t in ("hello", "event"):
        log("ESP: " + text)
    elif t == "state":
        th = m.get("thermal")
        now = time.time()
        if now - _last_state_log[0] >= 5 or th != _last_state_log[1]:
            _last_state_log[0] = now
            _last_state_log[1] = th
            log("durum: faz=%s sicaklik=%s termal=%s neden=%s pps=%s tx=%s kaynak=%s rssi=%s" % (
                m.get("phase"), m.get("temp"), th, m.get("treason"), m.get("pps"),
                m.get("tx"), m.get("ssid"), m.get("rssi")))


def serial_worker():
    global ser
    while True:
        dev = find_esp()
        if not dev:
            time.sleep(1)
            continue
        try:
            s = serial.Serial(dev, 115200, timeout=0.2)
            try:
                s.dtr = True
            except Exception:
                pass
        except Exception as e:
            log(f"{dev} açılamadı: {e} (başka bir program kullanıyor olabilir)")
            time.sleep(2)
            continue
        with ser_lock:
            ser = s
        port_state.update(connected=True, port=dev)
        broadcast("port", json.dumps(port_state))
        log(f"ESP bağlandı: {dev}")
        buf = b""
        try:
            s.write(b"hello\n")
            last_rx = time.time()
            while True:
                chunk = s.read(512)
                if not chunk:
                    # Not: portu kapatip acmak ESP32-S3'u (USB-Serial/JTAG) resetler, bu yuzden
                    # sessizlikte port YENIDEN ACILMAZ; sadece port gercekten kaybolursa kapanir.
                    continue
                last_rx = time.time()
                buf += chunk
                while b"\n" in buf:
                    line, buf = buf.split(b"\n", 1)
                    text = line.decode("utf-8", "replace").strip()
                    if text:
                        broadcast("line", text)
                        log_device_line(text)
                if len(buf) > 8192:
                    buf = b""
        except Exception:
            pass
        with ser_lock:
            ser = None
        try:
            s.close()
        except Exception:
            pass
        port_state.update(connected=False, port=None)
        broadcast("port", json.dumps(port_state))
        log("ESP çıkarıldı, yeniden bekleniyor...")
        time.sleep(1)


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *a):
        pass

    def do_GET(self):
        if self.path in ("/", "/index.html"):
            with open(HTML, "rb") as f:
                body = f.read()
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
        elif self.path == "/events":
            self.send_response(200)
            self.send_header("Content-Type", "text/event-stream")
            self.send_header("Cache-Control", "no-cache")
            self.end_headers()
            q = queue.Queue(maxsize=500)
            with clients_lock:
                clients.append(q)
            try:
                self.wfile.write(f"event: port\ndata: {json.dumps(port_state)}\n\n".encode())
                self.wfile.flush()
                while True:
                    try:
                        msg = q.get(timeout=15)
                    except queue.Empty:
                        msg = b": ping\n\n"
                    self.wfile.write(msg)
                    self.wfile.flush()
            except Exception:
                pass
            finally:
                with clients_lock:
                    if q in clients:
                        clients.remove(q)
        else:
            self.send_error(404)

    def do_POST(self):
        if self.path == "/scan":
            ports = describe_ports()
            log("Portlar: " + (" | ".join(ports) or "hiç yok"))
            found = port_state["port"] if port_state["connected"] else (find_esp() or probe_ports())
            body = json.dumps({"ports": ports, "found": found, "connected": port_state["connected"]}).encode()
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            return
        if self.path != "/cmd":
            self.send_error(404)
            return
        n = int(self.headers.get("Content-Length") or 0)
        cmd = self.rfile.read(n).decode("utf-8", "replace").strip()
        ok = False
        if cmd in ("hello", "recal", "rescan", "ttest"):
            with ser_lock:
                if ser:
                    try:
                        ser.write((cmd + "\n").encode())
                        ok = True
                    except Exception:
                        pass
        self.send_response(200 if ok else 409)
        self.end_headers()


def main():
    try:
        httpd = ThreadingHTTPServer((HOST, PORT), Handler)
    except OSError:
        print("Köprü zaten çalışıyor, sadece tarayıcı açılıyor.")
        webbrowser.open(f"http://{HOST}:{PORT}/")
        return
    log("Köprü başladı. Portlar: " + (" | ".join(describe_ports()) or "hiç yok"))
    threading.Thread(target=serial_worker, daemon=True).start()
    url = f"http://{HOST}:{PORT}/"
    log(f"WifiRadar arayüzü: {url}")
    print("ESP'yi USB'ye takınca kendiliğinden bağlanır. Kapatmak için bu pencereyi kapat.")
    webbrowser.open(url)
    httpd.serve_forever()


if __name__ == "__main__":
    main()
