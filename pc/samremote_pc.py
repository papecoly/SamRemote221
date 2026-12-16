"""
SamRemote 221 — version PC (Windows)
Conçu par Pape COLY

Même interface que l'appli Android (dossier web/, généré par build_web.py)
affichée dans une fenêtre WebView2 via pywebview. Ce fichier remplace le
« pont » Java d'Android : WebSocket, HTTP sans CORS, test de ports, recherche.
"""
import base64
import json
import os
import socket
import ssl
import struct
import time
import subprocess
import sys
import threading
import urllib.request
import urllib.error
from concurrent.futures import ThreadPoolExecutor

import webview
import websocket

APP_TITLE = "SamRemote 221"
HTTP_PORT = 52121          # port fixe : la mémoire locale (IP, appairage) reste stable d'un lancement à l'autre


def resource(*parts):
    base = getattr(sys, "_MEIPASS", os.path.dirname(os.path.abspath(__file__)))
    return os.path.join(base, *parts)


def storage_dir():
    root = os.environ.get("APPDATA") or os.path.expanduser("~")
    d = os.path.join(root, "SamRemote221")
    os.makedirs(d, exist_ok=True)
    return d


# ---------------- Chromecast : allumage de la TV via HDMI-CEC ----------------
NS_CONN = "urn:x-cast:com.google.cast.tp.connection"
NS_HEART = "urn:x-cast:com.google.cast.tp.heartbeat"
NS_RECV = "urn:x-cast:com.google.cast.receiver"
DEFAULT_RECEIVER = "CC1AD845"


def _varint(v):
    out = bytearray()
    while v & ~0x7F:
        out.append((v & 0x7F) | 0x80)
        v >>= 7
    out.append(v)
    return bytes(out)


def _cast_msg(dest, ns, payload):
    def sfield(f, txt):
        b = txt.encode("utf-8")
        return _varint((f << 3) | 2) + _varint(len(b)) + b
    body = (_varint(1 << 3) + _varint(0) + sfield(2, "sender-0") + sfield(3, dest) +
            sfield(4, ns) + _varint(5 << 3) + _varint(0) + sfield(6, payload))
    return struct.pack(">I", len(body)) + body


def _cast_parse(b):
    i, ns, payload = 0, "", ""
    def rv():
        nonlocal i
        v, sh = 0, 0
        while True:
            c = b[i]; i += 1
            v |= (c & 0x7F) << sh
            if c < 0x80:
                return v
            sh += 7
    while i < len(b):
        key = rv(); f, wt = key >> 3, key & 7
        if wt == 0:
            rv()
        elif wt == 2:
            ln = rv(); v = b[i:i + ln].decode("utf-8", "replace"); i += ln
            if f == 4: ns = v
            elif f == 6: payload = v
        else:
            break
    return ns, payload


def cast_wake(ip, log=lambda s: None, stop_after=True):
    """Lance brièvement le récepteur par défaut du Chromecast -> CEC One Touch Play. Renvoie '' ou un message d'erreur."""
    try:
        ctx = ssl.create_default_context()
        ctx.check_hostname = False
        ctx.verify_mode = ssl.CERT_NONE          # certificat auto-signé du Chromecast
        raw = socket.create_connection((ip, 8009), timeout=4)
        s = ctx.wrap_socket(raw, server_hostname=ip)
        s.settimeout(1.5)
        s.sendall(_cast_msg("receiver-0", NS_CONN, '{"type":"CONNECT"}'))
        s.sendall(_cast_msg("receiver-0", NS_RECV, '{"type":"LAUNCH","appId":"%s","requestId":1}' % DEFAULT_RECEIVER))
        log("Chromecast %s : demande de lancement envoyée" % ip)
        buf, session, end = b"", None, time.time() + 8
        while time.time() < end and session is None:
            try:
                chunk = s.recv(65536)
                if not chunk:
                    break
                buf += chunk
            except socket.timeout:
                continue
            while len(buf) >= 4:
                n = struct.unpack(">I", buf[:4])[0]
                if len(buf) < 4 + n:
                    break
                ns, payload = _cast_parse(buf[4:4 + n]); buf = buf[4 + n:]
                if ns == NS_HEART and "PING" in payload:
                    s.sendall(_cast_msg("receiver-0", NS_HEART, '{"type":"PONG"}'))
                elif ns == NS_RECV and "LAUNCH_ERROR" in payload:
                    s.close(); return "Chromecast : lancement refusé"
                elif ns == NS_RECV and "RECEIVER_STATUS" in payload:
                    for a in (json.loads(payload).get("status") or {}).get("applications") or []:
                        if a.get("appId") == DEFAULT_RECEIVER:
                            session = a.get("sessionId")
        if not session:
            s.close(); return "Chromecast : pas de confirmation (vérifiez qu'il est allumé)"
        log("Chromecast : récepteur lancé, ordre CEC envoyé à la TV")
        if stop_after:
            time.sleep(4)
            s.sendall(_cast_msg("receiver-0", NS_RECV, '{"type":"STOP","sessionId":"%s","requestId":2}' % session))
        s.close()
        return ""
    except Exception as e:
        return "Chromecast injoignable : %s" % e


class Api:
    """Méthodes appelées depuis JavaScript : window.pywebview.api.<nom>(...)"""

    def __init__(self):
        self._window = None
        self._ws = None
        self._ws_lock = threading.Lock()

    # ---------- utilitaires ----------
    def _js(self, code):
        if self._window:
            try:
                self._window.evaluate_js(code)
            except Exception:
                pass

    # ---------- WebSocket ----------
    def connect(self, ip, app_name):
        name = base64.b64encode(app_name.encode("utf-8")).decode("ascii")
        self._wsConnect(ip, 8001, "/api/v2/channels/samsung.remote.control?name=" + name)

    def wsConnect(self, ip, port, path):
        self.disconnect()
        url = "ws://%s:%d%s" % (ip, int(port), path)
        state = {"closed_by_us": False}

        def on_open(ws):
            self._js("window.__wsOpen=true;window.onWsOpen&&onWsOpen()")

        def on_message(ws, msg):
            if isinstance(msg, bytes):
                msg = msg.decode("utf-8", "replace")
            self._js("window.onWsMessage&&onWsMessage(%s)" % json.dumps(msg))

        def on_close(ws, code, reason):
            self._js("window.__wsOpen=false")
            if not state["closed_by_us"]:
                self._js("window.onWsClose&&onWsClose(%s)" % json.dumps("Connexion fermée"))

        def on_error(ws, err):
            if not state["closed_by_us"]:
                self._js("window.__wsOpen=false;window.onWsClose&&onWsClose(%s)" % json.dumps(str(err) or "Erreur"))
                state["closed_by_us"] = True   # évite un 2e onWsClose

        app = websocket.WebSocketApp(url, on_open=on_open, on_message=on_message,
                                     on_close=on_close, on_error=on_error)
        app._samremote_state = state
        with self._ws_lock:
            self._ws = app
        threading.Thread(target=lambda: app.run_forever(origin="http://" + ip, ping_interval=0),
                         daemon=True).start()

    def disconnect(self):
        with self._ws_lock:
            ws, self._ws = self._ws, None
        if ws:
            ws._samremote_state["closed_by_us"] = True
            try:
                ws.close()
            except Exception:
                pass
        self._js("window.__wsOpen=false")

    def send(self, text):
        with self._ws_lock:
            ws = self._ws
        if ws and ws.sock and ws.sock.connected:
            try:
                ws.send(text)
            except Exception:
                pass

    # ---------- HTTP (pas de CORS côté Python) ----------
    def http(self, req_id, method, url, body):
        def run():
            code, text = -1, ""
            try:
                data = body.encode("utf-8") if body else None
                req = urllib.request.Request(url, data=data, method=method,
                                             headers={"User-Agent": "SamRemote221"})
                if data:
                    req.add_header("Content-Type", "application/json" if body.startswith("{") else "text/plain")
                with urllib.request.urlopen(req, timeout=8) as r:
                    code, text = r.status, r.read(262144).decode("utf-8", "replace")
            except urllib.error.HTTPError as e:
                code = e.code
                try:
                    text = e.read(262144).decode("utf-8", "replace")
                except Exception:
                    text = ""
            except Exception as e:
                text = str(e)
            self._js("window.onHttp&&onHttp(%d,%d,%s)" % (int(req_id), code, json.dumps(text)))
        threading.Thread(target=run, daemon=True).start()

    # ---------- réseau local ----------
    @staticmethod
    def _port_open(ip, port, timeout):
        try:
            with socket.create_connection((ip, port), timeout=timeout):
                return True
        except Exception:
            return False

    @staticmethod
    def _local_ips():
        """Toutes les adresses IPv4 privées du PC (Wi-Fi, Ethernet, VPN…), 192.168.x en premier."""
        ips = set()
        try:
            for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
                ips.add(info[4][0])
        except Exception:
            pass
        for target in ("192.168.1.1", "10.255.255.255"):
            try:
                s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
                s.connect((target, 1))
                ips.add(s.getsockname()[0])
                s.close()
            except Exception:
                pass
        def private(ip):
            a, b = [int(x) for x in ip.split(".")[:2]]
            return a == 10 or (a == 172 and 16 <= b <= 31) or (a == 192 and b == 168)
        good = [ip for ip in ips if private(ip)]
        return sorted(good, key=lambda ip: (not ip.startswith("192.168."), ip))

    def localIp(self):
        ips = self._local_ips()
        return ips[0] if ips else ""

    def probe(self, ip):
        def run():
            ports = [55000, 7676, 8000, 8001, 8002, 8080, 9197]
            with ThreadPoolExecutor(len(ports)) as ex:
                res = dict(zip([str(p) for p in ports], ex.map(lambda p: self._port_open(ip, p, 0.8), ports)))
            self._js("window.onProbe&&onProbe(%s)" % json.dumps(json.dumps(res)))
        threading.Thread(target=run, daemon=True).start()

    def scan(self):
        def run():
            mine = self._local_ips()
            if not mine:
                self._js("window.onScanDone&&onScanDone(0)")
                return
            self._js("window.setStatus&&setStatus(%s,'wait')" % json.dumps(
                "Recherche sur " + ", ".join(ip.rsplit(".", 1)[0] + ".x" for ip in mine) + "…"))
            targets = []
            for me in mine:
                base = me.rsplit(".", 1)[0] + "."
                targets += [base + str(i) for i in range(1, 255) if base + str(i) not in mine]
            targets = list(dict.fromkeys(targets))
            found = []

            def check(ip):
                if not (self._port_open(ip, 8001, 0.5) or self._port_open(ip, 8080, 0.5)):
                    return
                info = ""
                for path in ("/api/v2/", "/ms/1.0/"):
                    try:
                        with urllib.request.urlopen("http://%s:8001%s" % (ip, path), timeout=2) as r:
                            info = r.read(65536).decode("utf-8", "replace")
                            break
                    except Exception:
                        pass
                found.append(ip)
                self._js("window.onScanResult&&onScanResult(%s,%s)" % (json.dumps(ip), json.dumps(info)))

            with ThreadPoolExecutor(96) as ex:
                list(ex.map(check, targets))
            self._js("window.onScanDone&&onScanDone(%d)" % len(found))
        threading.Thread(target=run, daemon=True).start()

    # ---------- divers ----------
    def castWake(self, ip):
        def run():
            err = cast_wake(ip, log=lambda line: self._js("window.log&&log(%s)" % json.dumps(line)))
            self._js("window.onCastWake&&onCastWake(%s)" % json.dumps(err))
        threading.Thread(target=run, daemon=True).start()

    def castScan(self):
        def run():
            found = []
            mine = self._local_ips()
            targets = []
            for me in mine:
                base = me.rsplit(".", 1)[0] + "."
                targets += [base + str(i) for i in range(1, 255) if base + str(i) not in mine]

            def check(ip):
                if not self._port_open(ip, 8009, 0.5):
                    return
                name = "Chromecast"
                try:
                    with urllib.request.urlopen("http://%s:8008/setup/eureka_info?params=name" % ip, timeout=2) as r:
                        name = json.loads(r.read().decode("utf-8", "replace")).get("name", name)
                except Exception:
                    pass
                found.append(ip)
                self._js("window.onCastFound&&onCastFound(%s,%s)" % (json.dumps(ip), json.dumps(name)))

            with ThreadPoolExecutor(96) as ex:
                list(ex.map(check, list(dict.fromkeys(targets))))
            self._js("window.onCastScanDone&&onCastScanDone(%d)" % len(found))
        threading.Thread(target=run, daemon=True).start()

    # ---------- mise à jour depuis l'application ----------
    def installUpdate(self, url):
        def run():
            try:
                if not getattr(sys, "frozen", False):
                    raise RuntimeError("mise à jour automatique disponible uniquement dans SamRemote221.exe")
                import tempfile
                cur = sys.executable
                new = os.path.join(tempfile.gettempdir(), "SamRemote221-new.exe")
                req = urllib.request.Request(url, headers={"User-Agent": "SamRemote221"})
                with urllib.request.urlopen(req, timeout=30) as r, open(new, "wb") as f:
                    total = int(r.headers.get("Content-Length") or 0)
                    done, last = 0, -1
                    while True:
                        chunk = r.read(262144)
                        if not chunk:
                            break
                        f.write(chunk)
                        done += len(chunk)
                        if total:
                            pct = done * 100 // total
                            if pct != last:
                                last = pct
                                self._js("window.onUpdateProgress&&onUpdateProgress(%d)" % pct)
                if os.path.getsize(new) < 1000000:
                    raise RuntimeError("fichier téléchargé incomplet")
                bat = os.path.join(tempfile.gettempdir(), "SamRemote221-update.bat")
                with open(bat, "w", encoding="ascii", errors="replace") as b:
                    b.write('@echo off\r\n'
                            ':wait\r\n'
                            'tasklist /FI "PID eq %d" | find "%d" >nul && (timeout /t 1 /nobreak >nul & goto wait)\r\n'
                            'move /Y "%s" "%s" >nul\r\n'
                            'start "" "%s"\r\n'
                            'del "%%~f0"\r\n' % (os.getpid(), os.getpid(), new, cur, cur))
                subprocess.Popen(["cmd", "/c", bat], creationflags=0x08000000 | 0x00000008)  # sans fenêtre, détaché
                self._js("window.onUpdateDone&&onUpdateDone('')")
                time.sleep(1.5)
                os._exit(0)
            except Exception as e:
                self._js("window.onUpdateDone&&onUpdateDone(%s)" % json.dumps("Erreur : %s" % e))
        threading.Thread(target=run, daemon=True).start()

    def ping(self):
        return "ok"

    def copy(self, text):
        try:
            subprocess.run("clip", input=text.encode("utf-16le"), check=False, shell=True)
        except Exception:
            pass


def main():
    api = Api()
    window = webview.create_window(
        APP_TITLE, resource("web", "index.html"), js_api=api,
        width=460, height=940, min_size=(380, 600), background_color="#E4E8EF")
    api._window = window
    webview.start(private_mode=False, storage_path=storage_dir(), http_server=True, http_port=HTTP_PORT)


if __name__ == "__main__":
    main()
