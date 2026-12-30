package com.anonchat.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.util.Base64;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Keeps a connection to the PN ROOM chat server while the app is in the background and shows a
 * notification for each new chat message or photo from someone else. Small hand-written
 * WebSocket client over TLS. It only listens; the chat page does all sending.
 */
public class ChatService extends Service {

    static final String PREFS = "pnroom";
    private static final String CHANNEL_RUN = "pnroom_running";
    private static final String CHANNEL_MSG = "chat_messages";
    private static final int NOTE_RUN = 1;
    private static final int CONNECT_TIMEOUT_MS = 10000;
    private static final long PING_MS = 25000L;
    // the server answers every ping, so silence for this long means the link is dead
    private static final long DEAD_MS = 70000L;
    private static final long MAX_BACKOFF_MS = 60000L;
    private static final int MAX_FRAME = 4 * 1024 * 1024;
    private static final String WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    private static final String SERVER_RE = "https://[A-Za-z0-9.-]+(:\\d+)?";

    private volatile boolean running = false;
    private volatile String cid = "";
    private volatile String myName = "";
    private volatile String server = "";
    private volatile long lastRx = 0L;
    private volatile Socket sock = null;
    private final Set<String> seen = new HashSet<>();
    private final SecureRandom rnd = new SecureRandom();
    private Thread worker = null;

    /** The server address: the one in assets/config.json (single place to change), else the one the page saved. */
    static String serverOf(Context c) {
        String fromAssets = serverFromAssets(c);
        if (!fromAssets.isEmpty()) return fromAssets;
        String saved = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("server", "");
        return saved.matches(SERVER_RE) ? saved : "";
    }

    static String serverFromAssets(Context c) {
        try (InputStream in = c.getAssets().open("config.json")) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[1024];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
            String v = new JSONObject(new String(out.toByteArray(), StandardCharsets.UTF_8)).optString("server", "");
            return v.matches(SERVER_RE) ? v : "";
        } catch (Exception e) {
            return "";
        }
    }

    /** Starts the service when notifications are on and the chat has been joined. */
    static void apply(Context c) {
        SharedPreferences p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        boolean on = p.getBoolean("notify", true);
        boolean configured = p.getString("cid", "").length() > 0 && serverOf(c).length() > 0;
        Intent i = new Intent(c, ChatService.class);
        if (on && configured) {
            try {
                if (Build.VERSION.SDK_INT >= 26) {
                    c.startForegroundService(i);
                } else {
                    c.startService(i);
                }
            } catch (RuntimeException e) {
                // the system may refuse a start from the background; the next app start tries again
            }
        } else {
            c.stopService(i);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
        cid = p.getString("cid", "");
        myName = p.getString("name", "");
        server = serverOf(this);
        boolean on = p.getBoolean("notify", true);
        makeChannels();
        startForegroundCompat(runningNotification());
        if (!on || cid.isEmpty() || server.isEmpty()) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (worker != null && worker.isAlive()) {
            // settings may have changed: the loop reads them again on the next connection
            closeQuietly(sock);
            return START_STICKY;
        }
        running = true;
        worker = new Thread(new Runnable() {
            @Override
            public void run() {
                loop();
            }
        });
        worker.setDaemon(true);
        worker.start();
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        closeQuietly(sock);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void loop() {
        long backoff = 2000L;
        while (running) {
            boolean up;
            try {
                up = session();
            } catch (IOException | RuntimeException e) {
                up = false;
            }
            if (!running) {
                break;
            }
            if (up) {
                backoff = 2000L;
            }
            try {
                Thread.sleep(backoff);
            } catch (InterruptedException e) {
                break;
            }
            backoff = Math.min(backoff * 2, MAX_BACKOFF_MS);
        }
    }

    // One connection. Returns true when the handshake worked (so the next retry starts fast).
    private boolean session() throws IOException {
        String host = server.substring("https://".length());
        int port = 443;
        int colon = host.indexOf(':');
        if (colon >= 0) {
            port = Integer.parseInt(host.substring(colon + 1));
            host = host.substring(0, colon);
        }
        final Socket plain = new Socket();
        try {
            plain.connect(new InetSocketAddress(host, port), CONNECT_TIMEOUT_MS);
        } catch (IOException | RuntimeException e) {
            closeQuietly(plain);
            throw e;
        }
        final SSLSocket s = tlsSocket(plain, host, port);
        sock = s;
        boolean up = false;
        try {
            s.setSoTimeout(CONNECT_TIMEOUT_MS);
            s.startHandshake();
            final InputStream in = s.getInputStream();
            final OutputStream out = s.getOutputStream();

            // WebSocket handshake
            String key = newKey();
            String req = "GET /ws HTTP/1.1\r\n"
                    + "Host: " + host + (port == 443 ? "" : ":" + port) + "\r\n"
                    + "Upgrade: websocket\r\n"
                    + "Connection: Upgrade\r\n"
                    + "Sec-WebSocket-Key: " + key + "\r\n"
                    + "Sec-WebSocket-Version: 13\r\n\r\n";
            out.write(req.getBytes(StandardCharsets.US_ASCII));
            out.flush();
            String head = readHead(in);
            if (!head.startsWith("HTTP/1.1 101") || !head.toLowerCase(Locale.US).contains("sec-websocket-accept:")
                    || !head.contains(acceptOf(key))) {
                return false;
            }
            up = true;
            s.setSoTimeout(0);
            lastRx = System.currentTimeMillis();

            // say who we are; the server only uses the id to tell our own messages apart
            sendText(out, "{\"t\":\"hello\",\"id\":" + JSONObject.quote(cid)
                    + ",\"name\":" + JSONObject.quote(myName) + "}");

            Thread pinger = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        while (running && !s.isClosed()) {
                            Thread.sleep(PING_MS);
                            if (System.currentTimeMillis() - lastRx > DEAD_MS) {
                                closeQuietly(s);
                                return;
                            }
                            sendText(out, "{\"t\":\"ping\"}");
                        }
                    } catch (IOException e) {
                        closeQuietly(s);
                    } catch (InterruptedException e) {
                        // stopping
                    }
                }
            });
            pinger.setDaemon(true);
            pinger.start();

            ByteArrayOutputStream partial = new ByteArrayOutputStream();
            int partialOp = -1;
            while (running) {
                Frame f = readFrame(in);
                lastRx = System.currentTimeMillis();
                if (f.op == 0x8) {
                    break;                       // server closed the connection
                }
                if (f.op == 0x9) {
                    sendFrame(out, 0xA, f.data); // ping from the server: answer with pong
                    continue;
                }
                if (f.op == 0xA) {
                    continue;                    // pong
                }
                if (f.op == 0x0) {               // continuation of a split message
                    if (partialOp < 0) {
                        continue;
                    }
                    partial.write(f.data, 0, f.data.length);
                    if (f.fin) {
                        byte[] all = partial.toByteArray();
                        int op0 = partialOp;
                        partial.reset();
                        partialOp = -1;
                        if (op0 == 0x1) {
                            onFrame(new String(all, StandardCharsets.UTF_8));
                        }
                    }
                    continue;
                }
                if (f.op == 0x1 || f.op == 0x2) {
                    if (f.fin) {
                        if (f.op == 0x1) {
                            onFrame(new String(f.data, StandardCharsets.UTF_8));
                        }
                    } else {
                        partialOp = f.op;
                        partial.reset();
                        partial.write(f.data, 0, f.data.length);
                    }
                }
            }
            return up;
        } catch (IOException e) {
            // the connection ended; up says whether the handshake had worked
            return up;
        } finally {
            closeQuietly(s);
            sock = null;
        }
    }

    // TLS on top of the plain socket. The host name is sent (SNI) and the certificate must match it.
    private static SSLSocket tlsSocket(Socket plain, String host, int port) throws IOException {
        try {
            // getDefault() is typed as the generic factory, so the SSL factory is cast first
            SSLSocketFactory f = (SSLSocketFactory) SSLSocketFactory.getDefault();
            SSLSocket s = (SSLSocket) f.createSocket(plain, host, port, true);
            SSLParameters sp = s.getSSLParameters();
            sp.setEndpointIdentificationAlgorithm("HTTPS");
            s.setSSLParameters(sp);
            return s;
        } catch (IOException | RuntimeException e) {
            closeQuietly(plain);
            throw e;
        }
    }

    // A chat frame from the server: {"t":"chat","m":{id,name,ts,text|img,own}}. Everything else is ignored.
    private void onFrame(String text) {
        JSONObject j;
        try {
            j = new JSONObject(text);
        } catch (JSONException e) {
            return;
        }
        if (!"chat".equals(j.optString("t", ""))) {
            return;
        }
        JSONObject m = j.optJSONObject("m");
        if (m == null || m.optBoolean("own", false)) {
            return;
        }
        String id = m.optString("id", "");
        if (id.isEmpty() || !notifyOn()) {
            return;
        }
        // the app is open: the page shows the message itself
        if (MainActivity.visible) {
            return;
        }
        synchronized (seen) {
            if (!seen.add(id)) {
                return;
            }
            if (seen.size() > 500) {
                seen.clear();
            }
        }
        String who = m.optString("name", "").trim();
        if (who.isEmpty()) {
            who = "Someone";
        }
        String body = m.optString("text", "");
        String line;
        if (m.has("img") || body.isEmpty()) {
            line = who + " sent a photo";
        } else {
            line = who + ": " + body;
        }
        if (line.length() > 300) {
            line = line.substring(0, 300) + "...";
        }
        showMessage(line);
    }

    private boolean notifyOn() {
        return getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean("notify", true);
    }

    private void showMessage(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) {
            return;
        }
        Notification.Builder b = new Notification.Builder(this, CHANNEL_MSG)
                .setSmallIcon(android.R.drawable.stat_notify_chat)
                .setContentTitle("PN ROOM")
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setContentIntent(openIntent())
                .setAutoCancel(true)
                .setCategory(Notification.CATEGORY_MESSAGE);
        nm.notify((int) (System.currentTimeMillis() % 100000L), b.build());
    }

    private Notification runningNotification() {
        return new Notification.Builder(this, CHANNEL_RUN)
                .setSmallIcon(android.R.drawable.stat_notify_chat)
                .setContentTitle("PN ROOM is running")
                .setContentText("New chat messages show as notifications")
                .setContentIntent(openIntent())
                .setOngoing(true)
                .build();
    }

    private PendingIntent openIntent() {
        Intent i = new Intent(this, MainActivity.class);
        i.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        return PendingIntent.getActivity(this, 0, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private void startForegroundCompat(Notification n) {
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTE_RUN, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(NOTE_RUN, n);
        }
    }

    private void makeChannels() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) {
            return;
        }
        NotificationChannel run = new NotificationChannel(CHANNEL_RUN, "PN ROOM running",
                NotificationManager.IMPORTANCE_LOW);
        NotificationChannel msg = new NotificationChannel(CHANNEL_MSG, "Chat messages",
                NotificationManager.IMPORTANCE_DEFAULT);
        nm.createNotificationChannel(run);
        nm.createNotificationChannel(msg);
    }

    private static void closeQuietly(Socket s) {
        if (s == null) {
            return;
        }
        try {
            s.close();
        } catch (IOException e) {
            // already closed
        }
    }

    // ---- WebSocket framing (RFC 6455) ----

    private static final class Frame {
        int op;
        boolean fin;
        byte[] data;
    }

    private String newKey() {
        byte[] r = new byte[16];
        rnd.nextBytes(r);
        return Base64.encodeToString(r, Base64.NO_WRAP);
    }

    private static String acceptOf(String key) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] d = md.digest((key + WS_GUID).getBytes(StandardCharsets.US_ASCII));
            return Base64.encodeToString(d, Base64.NO_WRAP);
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("sha1 missing");
        }
    }

    // Reads the HTTP response head up to the blank line.
    private static String readHead(InputStream in) throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        int win = 0;
        while (o.size() < 16384) {
            int b = readByte(in);
            o.write(b);
            win = (win << 8) | b;
            if (win == 0x0D0A0D0A) {
                return new String(o.toByteArray(), StandardCharsets.US_ASCII);
            }
        }
        throw new IOException("head too large");
    }

    private static int readByte(InputStream in) throws IOException {
        int b = in.read();
        if (b < 0) {
            throw new IOException("closed");
        }
        return b;
    }

    private static void readFully(InputStream in, byte[] buf) throws IOException {
        int got = 0;
        while (got < buf.length) {
            int n = in.read(buf, got, buf.length - got);
            if (n < 0) {
                throw new IOException("closed");
            }
            got += n;
        }
    }

    private static Frame readFrame(InputStream in) throws IOException {
        int b0 = readByte(in);
        int b1 = readByte(in);
        Frame f = new Frame();
        f.fin = (b0 & 0x80) != 0;
        f.op = b0 & 0x0F;
        boolean masked = (b1 & 0x80) != 0;
        long len = b1 & 0x7F;
        if (len == 126) {
            len = ((long) readByte(in) << 8) | readByte(in);
        } else if (len == 127) {
            len = 0;
            for (int i = 0; i < 8; i++) {
                len = (len << 8) | readByte(in);
            }
        }
        if (len < 0 || len > MAX_FRAME) {
            throw new IOException("frame too large");
        }
        byte[] key = null;
        if (masked) {
            key = new byte[4];
            readFully(in, key);
        }
        byte[] data = new byte[(int) len];
        readFully(in, data);
        if (key != null) {
            for (int i = 0; i < data.length; i++) {
                data[i] ^= key[i & 3];
            }
        }
        f.data = data;
        return f;
    }

    private void sendText(OutputStream out, String text) throws IOException {
        sendFrame(out, 0x1, text.getBytes(StandardCharsets.UTF_8));
    }

    // Client frames must be masked. One writer at a time: the ping thread and the reader both send.
    private synchronized void sendFrame(OutputStream out, int op, byte[] payload) throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(0x80 | op);
        int len = payload.length;
        if (len < 126) {
            o.write(0x80 | len);
        } else if (len <= 0xFFFF) {
            o.write(0x80 | 126);
            o.write(len >> 8);
            o.write(len & 0xFF);
        } else {
            o.write(0x80 | 127);
            long l = len;
            for (int i = 7; i >= 0; i--) {
                o.write((int) ((l >>> (8 * i)) & 0xFF));
            }
        }
        byte[] key = new byte[4];
        rnd.nextBytes(key);
        o.write(key, 0, 4);
        for (int i = 0; i < len; i++) {
            o.write(payload[i] ^ key[i & 3]);
        }
        out.write(o.toByteArray());
        out.flush();
    }
}
