package sn.mediaexpert.tvremote;

import android.app.Activity;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.os.Bundle;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.URL;
import java.util.Collections;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * SamRemote 221 — télécommande Wi-Fi pour TV Samsung Tizen 2015 (série J / JU).
 * Protocole : WebSocket ws://IP_TV:8001/api/v2/channels/samsung.remote.control
 * L'interface est en HTML (assets/index.html), la partie réseau est native.
 */
public class MainActivity extends Activity implements TvSocket.Listener {

    private WebView web;
    private TvSocket socket;
    private SharedPreferences prefs;
    private volatile boolean volumeKeys = true;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("remote", MODE_PRIVATE);
        volumeKeys = prefs.getBoolean("volumeKeys", true);

        Window w = getWindow();
        w.setStatusBarColor(Color.parseColor("#0b0b0c"));
        w.setNavigationBarColor(Color.parseColor("#0b0b0c"));
        w.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        web = new WebView(this);
        web.setBackgroundColor(Color.parseColor("#0b0b0c"));
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        web.addJavascriptInterface(new Bridge(), "Android");
        web.loadUrl("file:///android_asset/index.html");
        setContentView(web);
    }

    /* ---------- Touches volume du téléphone -> volume TV ---------- */
    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        int k = e.getKeyCode();
        if (volumeKeys && socket != null && socket.isOpen()
                && (k == KeyEvent.KEYCODE_VOLUME_UP || k == KeyEvent.KEYCODE_VOLUME_DOWN)) {
            if (e.getAction() == KeyEvent.ACTION_DOWN) {
                sendKey(k == KeyEvent.KEYCODE_VOLUME_UP ? "KEY_VOLUP" : "KEY_VOLDOWN");
                js("window.onHwKey && onHwKey()");
            }
            return true;
        }
        return super.dispatchKeyEvent(e);
    }

    @Override
    protected void onDestroy() {
        if (socket != null) socket.close();
        super.onDestroy();
    }

    private void sendKey(String key) {
        if (socket == null) return;
        try {
            JSONObject p = new JSONObject();
            p.put("Cmd", "Click");
            p.put("DataOfCmd", key);
            p.put("Option", "false");
            p.put("TypeOfRemote", "SendRemoteKey");
            JSONObject m = new JSONObject();
            m.put("method", "ms.remote.control");
            m.put("params", p);
            socket.sendText(m.toString());
        } catch (Exception ignored) { }
    }

    private void js(final String code) {
        runOnUiThread(() -> web.evaluateJavascript(code, null));
    }

    /* ---------- Événements WebSocket -> JS ---------- */
    @Override public void onOpen() { js("window.onWsOpen && onWsOpen()"); }
    @Override public void onMessage(String text) { js("window.onWsMessage && onWsMessage(" + JSONObject.quote(text) + ")"); }
    @Override public void onClosed(String reason) { js("window.onWsClose && onWsClose(" + JSONObject.quote(reason) + ")"); }

    /* ---------- Pont JS -> natif ---------- */
    private class Bridge {

        @JavascriptInterface
        public void connect(String ip, String appName) {
            if (socket != null) socket.close();
            socket = new TvSocket(ip, 8001, appName, MainActivity.this);
            socket.start();
        }

        @JavascriptInterface
        public void disconnect() {
            if (socket != null) socket.close();
            socket = null;
        }

        @JavascriptInterface
        public void send(String json) {
            if (socket != null) socket.sendText(json);
        }

        @JavascriptInterface
        public void haptic() {
            runOnUiThread(() -> web.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY));
        }

        @JavascriptInterface
        public void setVolumeKeys(boolean on) {
            volumeKeys = on;
            prefs.edit().putBoolean("volumeKeys", on).apply();
        }

        @JavascriptInterface
        public boolean getVolumeKeys() { return volumeKeys; }

        @JavascriptInterface
        public String localIp() {
            String ip = findLocalIp();
            return ip == null ? "" : ip;
        }

        /** Balaye le /24 du Wi-Fi à la recherche du port 8001 (API Samsung). */
        @JavascriptInterface
        public void scan() {
            new Thread(() -> {
                String me = findLocalIp();
                if (me == null) { js("window.onScanDone && onScanDone(0)"); return; }
                String base = me.substring(0, me.lastIndexOf('.') + 1);
                ExecutorService pool = Executors.newFixedThreadPool(48);
                final AtomicInteger found = new AtomicInteger();
                for (int i = 1; i < 255; i++) {
                    final String ip = base + i;
                    if (ip.equals(me)) continue;
                    pool.execute(() -> {
                        if (!portOpen(ip, 8001, 450)) return;
                        String info = httpGet("http://" + ip + ":8001/api/v2/");
                        if (info == null) info = httpGet("http://" + ip + ":8001/ms/1.0/");
                        found.incrementAndGet();
                        js("window.onScanResult && onScanResult(" + JSONObject.quote(ip) + ","
                                + JSONObject.quote(info == null ? "" : info) + ")");
                    });
                }
                pool.shutdown();
                try { pool.awaitTermination(30, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
                js("window.onScanDone && onScanDone(" + found.get() + ")");
            }).start();
        }
    }

    /* ---------- Utilitaires réseau ---------- */
    static String findLocalIp() {
        try {
            String fallback = null;
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a instanceof Inet4Address && a.isSiteLocalAddress()) {
                        String name = ni.getName();
                        if (name.startsWith("wlan") || name.startsWith("eth")) return a.getHostAddress();
                        if (fallback == null) fallback = a.getHostAddress();
                    }
                }
            }
            return fallback;
        } catch (Exception e) {
            return null;
        }
    }

    static boolean portOpen(String ip, int port, int timeoutMs) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(ip, port), timeoutMs);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    static String httpGet(String url) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(1500);
            c.setReadTimeout(2000);
            if (c.getResponseCode() != 200) return null;
            InputStream in = c.getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0 && out.size() < 65536) out.write(buf, 0, n);
            return out.toString("UTF-8");
        } catch (Exception e) {
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }
}
