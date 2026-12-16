package sn.mediaexpert.tvremote;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.speech.RecognizerIntent;
import java.util.ArrayList;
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
public class MainActivity extends Activity implements TvSocket.Listener, android.hardware.SensorEventListener {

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
        applyBars(prefs.getBoolean("dark", false));
        w.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        web = new WebView(this);
        web.setBackgroundColor(Color.parseColor(prefs.getBoolean("dark", false) ? "#24272e" : "#e4e8ef"));
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        web.addJavascriptInterface(new Bridge(), "Android");
        web.loadUrl("file:///android_asset/index.html");
        setContentView(web);
    }

    /* ---------- Thème clair / nuit : barres système assorties ---------- */
    private void applyBars(boolean dark) {
        Window w = getWindow();
        int c = Color.parseColor(dark ? "#24272e" : "#e4e8ef");
        w.setStatusBarColor(c);
        w.setNavigationBarColor(c);
        int flags = w.getDecorView().getSystemUiVisibility();
        int light = android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
        if (android.os.Build.VERSION.SDK_INT >= 26) light |= 0x00000010; // SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        w.getDecorView().setSystemUiVisibility(dark ? (flags & ~light) : (flags | light));
        if (web != null) web.setBackgroundColor(c);
    }

    /* ---------- Touches volume du téléphone -> volume TV ---------- */
    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        int k = e.getKeyCode();
        if (volumeKeys && socket != null && socket.isOpen()
                && (k == KeyEvent.KEYCODE_VOLUME_UP || k == KeyEvent.KEYCODE_VOLUME_DOWN)) {
            if (e.getAction() == KeyEvent.ACTION_DOWN) {
                js("window.sendKey && sendKey('" + (k == KeyEvent.KEYCODE_VOLUME_UP ? "KEY_VOLUP" : "KEY_VOLDOWN") + "');"
                        + "window.onHwKey && onHwKey()");
            }
            return true;
        }
        return super.dispatchKeyEvent(e);
    }

    /* ---------- Retour au premier plan (après verrouillage) : reconnexion ---------- */
    @Override
    protected void onResume() {
        super.onResume();
        if (web != null) js("window.onAppResume && onAppResume()");
    }

    @Override
    protected void onPause() {
        super.onPause();
        stopGyro();
        if (web != null) js("window.onAppPause && onAppPause()");
    }

    /* ---------- Air souris : gyroscope ---------- */
    private android.hardware.SensorManager sensors;
    private float accX, accY;
    private long lastTs, lastPush;

    private void startGyro() {
        if (sensors == null) sensors = (android.hardware.SensorManager) getSystemService(SENSOR_SERVICE);
        android.hardware.Sensor g = sensors == null ? null : sensors.getDefaultSensor(android.hardware.Sensor.TYPE_GYROSCOPE);
        if (g == null) { js("window.onGyroError && onGyroError()"); return; }
        accX = accY = 0; lastTs = 0;
        sensors.registerListener(this, g, android.hardware.SensorManager.SENSOR_DELAY_GAME);
    }

    private void stopGyro() {
        if (sensors != null) sensors.unregisterListener(this);
    }

    @Override
    public void onSensorChanged(android.hardware.SensorEvent e) {
        if (lastTs != 0) {
            float dt = (e.timestamp - lastTs) / 1e9f;
            // portrait : rotation gauche/droite = axe Z, inclinaison haut/bas = axe X (rad/s -> degrés)
            accX += (float) Math.toDegrees(-e.values[2] * dt);
            accY += (float) Math.toDegrees(-e.values[0] * dt);
        }
        lastTs = e.timestamp;
        long now = android.os.SystemClock.uptimeMillis();
        if (now - lastPush >= 33) {
            lastPush = now;
            final float dx = accX, dy = accY;
            accX = accY = 0;
            js("window.onGyro && onGyro(" + dx + "," + dy + ")");
        }
    }

    @Override
    public void onAccuracyChanged(android.hardware.Sensor s, int a) { }

    /* ---------- Commande vocale ---------- */
    private static final int REQ_VOICE = 42;

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_VOICE) return;
        String text = "";
        if (resultCode == RESULT_OK && data != null) {
            ArrayList<String> r = data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS);
            if (r != null && !r.isEmpty()) text = r.get(0);
        }
        js("window.onVoice && onVoice(" + JSONObject.quote(text) + ")");
    }

    @Override
    protected void onDestroy() {
        if (socket != null) socket.close();
        super.onDestroy();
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

        /** Canal standard (TV 2016+) : ws://ip:8001/api/v2/channels/samsung.remote.control */
        @JavascriptInterface
        public void connect(String ip, String appName) {
            String name = android.util.Base64.encodeToString(appName.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                    android.util.Base64.NO_WRAP);
            wsConnect(ip, 8001, "/api/v2/channels/samsung.remote.control?name=" + name);
        }

        /** WebSocket générique (utilisé par le protocole chiffré 2014-2015 sur le port 8000). */
        @JavascriptInterface
        public void wsConnect(String ip, int port, String path) {
            if (socket != null) socket.close();
            socket = new TvSocket(ip, port, path, MainActivity.this);
            socket.start();
        }

        /** Requête HTTP asynchrone sans contrainte CORS ; réponse via window.onHttp(id, status, body). */
        @JavascriptInterface
        public void http(final int id, final String method, final String url, final String body) {
            new Thread(() -> {
                int code = -1;
                String text = "";
                HttpURLConnection c = null;
                try {
                    c = (HttpURLConnection) new URL(url).openConnection();
                    c.setConnectTimeout(4000);
                    c.setReadTimeout(8000);
                    c.setRequestMethod(method);
                    if (body != null && body.length() > 0) {
                        c.setDoOutput(true);
                        c.setRequestProperty("Content-Type", body.startsWith("{") ? "application/json" : "text/plain");
                        c.getOutputStream().write(body.getBytes("UTF-8"));
                    }
                    code = c.getResponseCode();
                    InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
                    if (in != null) {
                        ByteArrayOutputStream out = new ByteArrayOutputStream();
                        byte[] buf = new byte[4096];
                        int n;
                        while ((n = in.read(buf)) > 0 && out.size() < 262144) out.write(buf, 0, n);
                        text = out.toString("UTF-8");
                    }
                } catch (Exception e) {
                    text = String.valueOf(e.getMessage());
                } finally {
                    if (c != null) c.disconnect();
                }
                js("window.onHttp && onHttp(" + id + "," + code + "," + JSONObject.quote(text) + ")");
            }).start();
        }

        /** Teste les ports de contrôle Samsung connus ; résultat via window.onProbe(json). */
        @JavascriptInterface
        public void probe(final String ip) {
            new Thread(() -> {
                int[] ports = {55000, 7676, 8000, 8001, 8002, 8080, 9197};
                JSONObject r = new JSONObject();
                for (int p : ports) {
                    try { r.put(String.valueOf(p), portOpen(ip, p, 800)); } catch (Exception ignored) { }
                }
                js("window.onProbe && onProbe(" + JSONObject.quote(r.toString()) + ")");
            }).start();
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
        public void voice() {
            runOnUiThread(() -> {
                Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
                i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
                i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "fr-FR");
                i.putExtra(RecognizerIntent.EXTRA_PROMPT, "Commande TV : « monte le son », « Netflix », « chaîne 5 »…");
                try {
                    startActivityForResult(i, REQ_VOICE);
                } catch (ActivityNotFoundException e) {
                    js("window.onVoiceError && onVoiceError('Reconnaissance vocale indisponible sur ce téléphone')");
                }
            });
        }

        @JavascriptInterface
        public void copy(final String text) {
            runOnUiThread(() -> {
                android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                if (cm != null) cm.setPrimaryClip(android.content.ClipData.newPlainText("SamRemote 221", text));
            });
        }

        @JavascriptInterface
        public void gyro(boolean on) {
            runOnUiThread(() -> { if (on) startGyro(); else stopGyro(); });
        }

        @JavascriptInterface
        public void setTheme(final boolean dark) {
            prefs.edit().putBoolean("dark", dark).apply();
            runOnUiThread(() -> applyBars(dark));
        }

        /** Allume la TV via le Chromecast (HDMI-CEC). Résultat : window.onCastWake(erreur ou ''). */
        @JavascriptInterface
        public void castWake(final String ip) {
            new Thread(() -> {
                String err = CastWaker.wake(ip, true, line -> js("window.log && log(" + JSONObject.quote(line) + ")"));
                js("window.onCastWake && onCastWake(" + JSONObject.quote(err == null ? "" : err) + ")");
            }).start();
        }

        /** Cherche les Chromecast (port 8009) ; résultats via onCastFound(ip, nom) puis onCastScanDone(n). */
        @JavascriptInterface
        public void castScan() {
            new Thread(() -> {
                String me = findLocalIp();
                if (me == null) { js("window.onCastScanDone && onCastScanDone(0)"); return; }
                String base = me.substring(0, me.lastIndexOf('.') + 1);
                ExecutorService pool = Executors.newFixedThreadPool(48);
                final AtomicInteger found = new AtomicInteger();
                for (int i = 1; i < 255; i++) {
                    final String ip = base + i;
                    if (ip.equals(me)) continue;
                    pool.execute(() -> {
                        if (!portOpen(ip, 8009, 450)) return;
                        String name = "Chromecast";
                        String info = httpGet("http://" + ip + ":8008/setup/eureka_info?params=name");
                        try { if (info != null) name = new JSONObject(info).optString("name", name); } catch (Exception ignored) { }
                        found.incrementAndGet();
                        js("window.onCastFound && onCastFound(" + JSONObject.quote(ip) + "," + JSONObject.quote(name) + ")");
                    });
                }
                pool.shutdown();
                try { pool.awaitTermination(30, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
                js("window.onCastScanDone && onCastScanDone(" + found.get() + ")");
            }).start();
        }

        /* ---------- Mise à jour depuis l'application ---------- */
        @JavascriptInterface
        public String appVersion() {
            try { return getPackageManager().getPackageInfo(getPackageName(), 0).versionName; }
            catch (Exception e) { return ""; }
        }

        /** Télécharge l'APK (DownloadManager) puis lance l'installeur Android. Progression : onUpdateProgress(%), fin : onUpdateDone(erreur|''). */
        @JavascriptInterface
        public void installUpdate(final String url) {
            new Thread(() -> {
                try {
                    if (android.os.Build.VERSION.SDK_INT >= 26 && !getPackageManager().canRequestPackageInstalls()) {
                        runOnUiThread(() -> startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                android.net.Uri.parse("package:" + getPackageName()))));
                        js("window.onUpdateDone && onUpdateDone('Autorisez « Installer des applis inconnues » pour SamRemote 221, puis relancez la mise à jour')");
                        return;
                    }
                    android.app.DownloadManager dm = (android.app.DownloadManager) getSystemService(DOWNLOAD_SERVICE);
                    java.io.File old = new java.io.File(getExternalFilesDir(android.os.Environment.DIRECTORY_DOWNLOADS), "SamRemote221-update.apk");
                    if (old.exists()) old.delete();
                    android.app.DownloadManager.Request rq = new android.app.DownloadManager.Request(android.net.Uri.parse(url));
                    rq.setTitle("SamRemote 221 — mise à jour");
                    rq.setMimeType("application/vnd.android.package-archive");
                    rq.setDestinationInExternalFilesDir(MainActivity.this, android.os.Environment.DIRECTORY_DOWNLOADS, "SamRemote221-update.apk");
                    long id = dm.enqueue(rq);
                    while (true) {
                        Thread.sleep(500);
                        android.database.Cursor c = dm.query(new android.app.DownloadManager.Query().setFilterById(id));
                        if (c == null || !c.moveToFirst()) { if (c != null) c.close(); js("window.onUpdateDone && onUpdateDone('Téléchargement annulé')"); return; }
                        int st = c.getInt(c.getColumnIndex(android.app.DownloadManager.COLUMN_STATUS));
                        long done = c.getLong(c.getColumnIndex(android.app.DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR));
                        long total = c.getLong(c.getColumnIndex(android.app.DownloadManager.COLUMN_TOTAL_SIZE_BYTES));
                        c.close();
                        if (total > 0) js("window.onUpdateProgress && onUpdateProgress(" + (int) (done * 100 / total) + ")");
                        if (st == android.app.DownloadManager.STATUS_FAILED) { js("window.onUpdateDone && onUpdateDone('Échec du téléchargement')"); return; }
                        if (st == android.app.DownloadManager.STATUS_SUCCESSFUL) break;
                    }
                    final android.net.Uri apk = dm.getUriForDownloadedFile(id);
                    if (apk == null) { js("window.onUpdateDone && onUpdateDone('Fichier introuvable')"); return; }
                    runOnUiThread(() -> {
                        Intent i = new Intent(Intent.ACTION_VIEW);
                        i.setDataAndType(apk, "application/vnd.android.package-archive");
                        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                        startActivity(i);
                    });
                    js("window.onUpdateDone && onUpdateDone('')");
                } catch (Exception e) {
                    js("window.onUpdateDone && onUpdateDone(" + JSONObject.quote("Erreur : " + e.getMessage()) + ")");
                }
            }).start();
        }

        @JavascriptInterface
        public boolean isOpen() { return socket != null && socket.isOpen(); }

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
