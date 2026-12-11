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


class Api:
    """Méthodes appelées depuis JavaScript : window.pywebview.api.<nom>(...)"""

    def __init__(self):
        self.window = None
        self.ws = None
        self.ws_lock = threading.Lock()

    # ---------- utilitaires ----------
    def _js(self, code):
        if self.window:
            try:
                self.window.evaluate_js(code)
            except Exception:
                pass

    # ---------- WebSocket ----------
    def connect(self, ip, app_name):
        name = base64.b64encode(app_name.encode("utf-8")).decode("ascii")
        self.wsConnect(ip, 8001, "/api/v2/channels/samsung.remote.control?name=" + name)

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
        with self.ws_lock:
            self.ws = app
        threading.Thread(target=lambda: app.run_forever(origin="http://" + ip, ping_interval=0),
                         daemon=True).start()

    def disconnect(self):
        with self.ws_lock:
            ws, self.ws = self.ws, None
        if ws:
            ws._samremote_state["closed_by_us"] = True
            try:
                ws.close()
            except Exception:
                pass
        self._js("window.__wsOpen=false")

    def send(self, text):
        with self.ws_lock:
            ws = self.ws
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
                req = urllib.request.Request(url, data=data, method=method)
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

    def localIp(self):
        try:
            s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            s.connect(("10.255.255.255", 1))
            ip = s.getsockname()[0]
            s.close()
            return ip
        except Exception:
            return ""

    def probe(self, ip):
        def run():
            ports = [55000, 7676, 8000, 8001, 8002, 8080, 9197]
            with ThreadPoolExecutor(len(ports)) as ex:
                res = dict(zip([str(p) for p in ports], ex.map(lambda p: self._port_open(ip, p, 0.8), ports)))
            self._js("window.onProbe&&onProbe(%s)" % json.dumps(json.dumps(res)))
        threading.Thread(target=run, daemon=True).start()

    def scan(self):
        def run():
            me = self.localIp()
            if not me:
                self._js("window.onScanDone&&onScanDone(0)")
                return
            base = me.rsplit(".", 1)[0] + "."
            found = []

            def check(i):
                ip = base + str(i)
                if ip == me or not self._port_open(ip, 8001, 0.45):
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

            with ThreadPoolExecutor(64) as ex:
                list(ex.map(check, range(1, 255)))
            self._js("window.onScanDone&&onScanDone(%d)" % len(found))
        threading.Thread(target=run, daemon=True).start()

    # ---------- divers ----------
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
    api.window = window
    webview.start(private_mode=False, storage_path=storage_dir(), http_server=True, http_port=HTTP_PORT)


if __name__ == "__main__":
    main()
