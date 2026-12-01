package sn.mediaexpert.tvremote;

import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * Client WebSocket minimal (RFC 6455, trames texte) sans dépendance externe.
 * Suffisant pour le canal samsung.remote.control des TV Tizen 2015.
 */
class TvSocket {

    interface Listener {
        void onOpen();
        void onMessage(String text);
        void onClosed(String reason);
    }

    private final String host;
    private final int port;
    private final String appName;
    private final Listener listener;
    private final SecureRandom rnd = new SecureRandom();
    private final LinkedBlockingQueue<byte[]> outQueue = new LinkedBlockingQueue<>();

    private volatile Socket sock;
    private volatile boolean open;
    private volatile boolean closed;

    TvSocket(String host, int port, String appName, Listener listener) {
        this.host = host;
        this.port = port;
        this.appName = appName;
        this.listener = listener;
    }

    boolean isOpen() { return open; }

    void start() {
        new Thread(this::run, "tv-ws-read").start();
    }

    void close() {
        closed = true;
        open = false;
        try { if (sock != null) sock.close(); } catch (IOException ignored) { }
        outQueue.offer(new byte[0]); // débloque le thread d'écriture
    }

    void sendText(String text) {
        if (!open) return;
        outQueue.offer(frame(0x1, text.getBytes(StandardCharsets.UTF_8)));
    }

    private void run() {
        String reason = "Connexion fermée";
        try {
            sock = new Socket();
            sock.connect(new InetSocketAddress(host, port), 4000);
            sock.setTcpNoDelay(true);
            InputStream rawIn = sock.getInputStream();
            OutputStream out = sock.getOutputStream();

            String name = Base64.encodeToString(appName.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
            byte[] keyBytes = new byte[16];
            rnd.nextBytes(keyBytes);
            String key = Base64.encodeToString(keyBytes, Base64.NO_WRAP);
            String path = "/api/v2/channels/samsung.remote.control?name=" + name;
            String req = "GET " + path + " HTTP/1.1\r\n"
                    + "Host: " + host + ":" + port + "\r\n"
                    + "Upgrade: websocket\r\n"
                    + "Connection: Upgrade\r\n"
                    + "Sec-WebSocket-Key: " + key + "\r\n"
                    + "Sec-WebSocket-Version: 13\r\n"
                    + "Origin: http://" + host + "\r\n\r\n";
            out.write(req.getBytes(StandardCharsets.US_ASCII));
            out.flush();

            String status = readHeaders(rawIn);
            if (status == null || !status.contains(" 101")) {
                throw new IOException("Handshake refusé : " + (status == null ? "pas de réponse" : status));
            }
            // Le TV met souvent l'utilisateur en attente (popup Autoriser) : pas de timeout de lecture.
            sock.setSoTimeout(0);
            open = true;
            startWriter(out);
            listener.onOpen();

            DataInputStream in = new DataInputStream(rawIn);
            ByteArrayOutputStream msg = new ByteArrayOutputStream();
            while (!closed) {
                int b0 = in.readUnsignedByte();
                int b1 = in.readUnsignedByte();
                boolean fin = (b0 & 0x80) != 0;
                int opcode = b0 & 0x0F;
                long len = b1 & 0x7F;
                if (len == 126) len = in.readUnsignedShort();
                else if (len == 127) len = in.readLong();
                byte[] mask = null;
                if ((b1 & 0x80) != 0) { mask = new byte[4]; in.readFully(mask); }
                if (len > 4 * 1024 * 1024) throw new IOException("Trame trop grande");
                byte[] data = new byte[(int) len];
                in.readFully(data);
                if (mask != null) for (int i = 0; i < data.length; i++) data[i] ^= mask[i % 4];

                if (opcode == 0x8) { reason = "Fermé par la TV"; break; }
                if (opcode == 0x9) { outQueue.offer(frame(0xA, data)); continue; } // ping -> pong
                if (opcode == 0xA) continue;
                if (opcode == 0x1 || opcode == 0x0) {
                    msg.write(data);
                    if (fin) {
                        listener.onMessage(new String(msg.toByteArray(), StandardCharsets.UTF_8));
                        msg.reset();
                    }
                }
            }
        } catch (Exception e) {
            if (!closed) reason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        } finally {
            boolean wasClosedByUs = closed;
            close();
            if (!wasClosedByUs) listener.onClosed(reason);
        }
    }

    private void startWriter(final OutputStream out) {
        new Thread(() -> {
            try {
                while (!closed) {
                    byte[] f = outQueue.take();
                    if (f.length == 0) break;
                    out.write(f);
                    out.flush();
                }
            } catch (Exception ignored) { }
        }, "tv-ws-write").start();
    }

    private static String readHeaders(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int state = 0;
        while (state < 4) {
            int c = in.read();
            if (c < 0) return null;
            buf.write(c);
            if ((state % 2 == 0 && c == '\r') || (state % 2 == 1 && c == '\n')) state++;
            else state = (c == '\r') ? 1 : 0;
            if (buf.size() > 16384) return null;
        }
        String all = buf.toString("ISO-8859-1");
        int eol = all.indexOf("\r\n");
        return eol > 0 ? all.substring(0, eol) : all;
    }

    /** Trame client (masquée, obligatoire côté client). */
    private byte[] frame(int opcode, byte[] payload) {
        ByteArrayOutputStream f = new ByteArrayOutputStream(payload.length + 14);
        f.write(0x80 | opcode);
        int n = payload.length;
        if (n < 126) {
            f.write(0x80 | n);
        } else if (n < 65536) {
            f.write(0x80 | 126);
            f.write((n >> 8) & 0xFF);
            f.write(n & 0xFF);
        } else {
            f.write(0x80 | 127);
            for (int i = 7; i >= 0; i--) f.write((int) (((long) n >> (8 * i)) & 0xFF));
        }
        byte[] mask = new byte[4];
        rnd.nextBytes(mask);
        f.write(mask, 0, 4);
        for (int i = 0; i < n; i++) f.write(payload[i] ^ mask[i % 4]);
        return f.toByteArray();
    }
}
