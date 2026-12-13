package sn.mediaexpert.tvremote;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.cert.X509Certificate;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * Réveille la TV via un Chromecast (HDMI-CEC « One Touch Play ») :
 * on lance brièvement le récepteur multimédia par défaut via le protocole Cast v2 (TLS, port 8009),
 * ce qui fait envoyer au Chromecast l'ordre CEC d'allumage, puis on referme l'application.
 */
final class CastWaker {

    interface Log { void line(String s); }

    private static final String NS_CONN = "urn:x-cast:com.google.cast.tp.connection";
    private static final String NS_HEART = "urn:x-cast:com.google.cast.tp.heartbeat";
    private static final String NS_RECV = "urn:x-cast:com.google.cast.receiver";
    private static final String DEFAULT_RECEIVER = "CC1AD845";

    /** @return null si OK, sinon le message d'erreur */
    static String wake(String ip, boolean stopAfter, Log log) {
        SSLSocket s = null;
        try {
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, new TrustManager[]{new X509TrustManager() {   // certificat auto-signé du Chromecast
                public void checkClientTrusted(X509Certificate[] c, String a) { }
                public void checkServerTrusted(X509Certificate[] c, String a) { }
                public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
            }}, null);
            Socket raw = new Socket();
            raw.connect(new InetSocketAddress(ip, 8009), 4000);
            s = (SSLSocket) ctx.getSocketFactory().createSocket(raw, ip, 8009, true);
            s.setSoTimeout(1500);
            s.startHandshake();
            OutputStream out = s.getOutputStream();
            DataInputStream in = new DataInputStream(s.getInputStream());

            send(out, "receiver-0", NS_CONN, "{\"type\":\"CONNECT\"}");
            send(out, "receiver-0", NS_RECV, "{\"type\":\"LAUNCH\",\"appId\":\"" + DEFAULT_RECEIVER + "\",\"requestId\":1}");
            log.line("Chromecast " + ip + " : demande de lancement envoyée");

            String sessionId = null;
            long end = System.currentTimeMillis() + 8000;
            while (System.currentTimeMillis() < end) {
                String[] msg;
                try { msg = read(in); } catch (java.net.SocketTimeoutException t) { continue; }
                if (msg == null) break;
                String ns = msg[0], payload = msg[1];
                if (NS_HEART.equals(ns) && payload.contains("PING")) {
                    send(out, "receiver-0", NS_HEART, "{\"type\":\"PONG\"}");
                } else if (NS_RECV.equals(ns) && payload.contains("RECEIVER_STATUS")) {
                    JSONObject st = new JSONObject(payload).optJSONObject("status");
                    JSONArray apps = st == null ? null : st.optJSONArray("applications");
                    if (apps != null) {
                        for (int i = 0; i < apps.length(); i++) {
                            JSONObject a = apps.getJSONObject(i);
                            if (DEFAULT_RECEIVER.equals(a.optString("appId"))) sessionId = a.optString("sessionId", null);
                        }
                    }
                    if (sessionId != null) { log.line("Chromecast : récepteur lancé, ordre CEC envoyé à la TV"); break; }
                } else if (NS_RECV.equals(ns) && payload.contains("LAUNCH_ERROR")) {
                    return "Chromecast : lancement refusé";
                }
            }
            if (sessionId == null) return "Chromecast : pas de confirmation (vérifiez qu'il est allumé)";
            if (stopAfter) {
                try { Thread.sleep(4000); } catch (InterruptedException ignored) { }
                send(out, "receiver-0", NS_RECV, "{\"type\":\"STOP\",\"sessionId\":\"" + sessionId + "\",\"requestId\":2}");
            }
            return null;
        } catch (Exception e) {
            return "Chromecast injoignable : " + e.getMessage();
        } finally {
            try { if (s != null) s.close(); } catch (Exception ignored) { }
        }
    }

    /* ---------- Protobuf CastMessage minimal ---------- */
    private static void send(OutputStream out, String dest, String ns, String json) throws Exception {
        ByteArrayOutputStream m = new ByteArrayOutputStream();
        varintField(m, 1, 0);                    // protocol_version = CASTV2_1_0
        stringField(m, 2, "sender-0");           // source_id
        stringField(m, 3, dest);                 // destination_id
        stringField(m, 4, ns);                   // namespace
        varintField(m, 5, 0);                    // payload_type = STRING
        stringField(m, 6, json);                 // payload_utf8
        byte[] body = m.toByteArray();
        int n = body.length;
        out.write(new byte[]{(byte) (n >>> 24), (byte) (n >>> 16), (byte) (n >>> 8), (byte) n});
        out.write(body);
        out.flush();
    }

    private static void varint(ByteArrayOutputStream o, long v) {
        while ((v & ~0x7FL) != 0) { o.write((int) ((v & 0x7F) | 0x80)); v >>>= 7; }
        o.write((int) v);
    }

    private static void varintField(ByteArrayOutputStream o, int field, long v) { varint(o, field << 3); varint(o, v); }

    private static void stringField(ByteArrayOutputStream o, int field, String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        varint(o, (field << 3) | 2); varint(o, b.length); o.write(b, 0, b.length);
    }

    /** @return {namespace, payload} ou null si fin de flux */
    private static String[] read(DataInputStream in) throws Exception {
        int n = in.readInt();
        if (n <= 0 || n > 1 << 20) return null;
        byte[] b = new byte[n];
        in.readFully(b);
        String ns = "", payload = "";
        int i = 0;
        while (i < n) {
            long key = 0; int shift = 0;
            while (true) { int c = b[i++] & 0xFF; key |= (long) (c & 0x7F) << shift; if (c < 0x80) break; shift += 7; }
            int field = (int) (key >>> 3), wt = (int) (key & 7);
            if (wt == 0) {
                while ((b[i++] & 0x80) != 0) { }
            } else if (wt == 2) {
                long len = 0; shift = 0;
                while (true) { int c = b[i++] & 0xFF; len |= (long) (c & 0x7F) << shift; if (c < 0x80) break; shift += 7; }
                String v = new String(b, i, (int) len, StandardCharsets.UTF_8);
                i += (int) len;
                if (field == 4) ns = v; else if (field == 6) payload = v;
            } else {
                break;
            }
        }
        return new String[]{ns, payload};
    }
}
