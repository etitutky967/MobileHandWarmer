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


def find_esp():
    for p in list_ports.comports():
        if p.vid == ESP_VID:
            return p.device
    return None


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
            print(f"{dev} açılamadı: {e} (başka bir program kullanıyor olabilir)")
            time.sleep(2)
            continue
        with ser_lock:
            ser = s
        port_state.update(connected=True, port=dev)
        broadcast("port", json.dumps(port_state))
        print(f"ESP bağlandı: {dev}")
        buf = b""
        try:
            s.write(b"hello\n")
            while True:
                chunk = s.read(512)
                if not chunk:
                    continue
                buf += chunk
                while b"\n" in buf:
                    line, buf = buf.split(b"\n", 1)
                    text = line.decode("utf-8", "replace").strip()
                    if text:
                        broadcast("line", text)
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
        print("ESP çıkarıldı, yeniden bekleniyor...")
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
        if self.path != "/cmd":
            self.send_error(404)
            return
        n = int(self.headers.get("Content-Length") or 0)
        cmd = self.rfile.read(n).decode("utf-8", "replace").strip()
        ok = False
        if cmd in ("hello", "recal", "rescan"):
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
    threading.Thread(target=serial_worker, daemon=True).start()
    url = f"http://{HOST}:{PORT}/"
    print(f"WifiRadar arayüzü: {url}")
    print("ESP'yi USB'ye takınca kendiliğinden bağlanır. Kapatmak için bu pencereyi kapat.")
    webbrowser.open(url)
    httpd.serve_forever()


if __name__ == "__main__":
    main()
