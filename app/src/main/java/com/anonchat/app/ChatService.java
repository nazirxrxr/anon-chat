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

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.HashSet;
import java.util.Set;

import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Keeps a connection to the chat broker while the app is in the background and shows a
 * notification for each new chat message or photo. Small hand-written MQTT 3.1.1 client over TLS.
 * It only reads; the chat page does all publishing.
 */
public class ChatService extends Service {

    static final String PREFS = "pnroom";
    private static final String CHANNEL_RUN = "pnroom_running";
    private static final String CHANNEL_MSG = "chat_messages";
    private static final int NOTE_RUN = 1;
    // the same public brokers as the page, on their TLS port
    private static final String[] HOSTS = {"broker.hivemq.com", "broker.emqx.io"};
    private static final int TLS_PORT = 8883;
    private static final int CONNECT_TIMEOUT_MS = 10000;
    private static final long PING_MS = 25000L;
    private static final long DEAD_MS = 90000L;
    private static final long MAX_AGE_MS = 120000L;
    private static final long MAX_BACKOFF_MS = 60000L;
    private static final int MAX_PACKET = 4 * 1024 * 1024;

    private volatile boolean running = false;
    private volatile String cid = "";
    private volatile String prefix = "";
    private volatile long lastRx = 0L;
    private volatile long startedAt = 0L;
    private volatile SSLSocket sock = null;
    private final Set<String> seen = new HashSet<>();

    /** Starts the service when notifications are on and the chat has been joined. */
    static void apply(Context c) {
        SharedPreferences p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        boolean on = p.getBoolean("notify", true);
        boolean configured = p.getString("cid", "").length() > 0 && p.getString("prefix", "").length() > 0;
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
        prefix = p.getString("prefix", "");
        boolean on = p.getBoolean("notify", true);
        makeChannels();
        startForegroundCompat(runningNotification());
        if (!on || cid.isEmpty() || prefix.isEmpty()) {
            stopSelf();
            return START_NOT_STICKY;
        }
        // only messages sent after this start are shown
        startedAt = System.currentTimeMillis();
        if (worker != null && worker.isAlive()) {
            // settings may have changed: reconnect with the new values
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

    private Thread worker = null;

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
        int hostIdx = 0;
        while (running) {
            String host = HOSTS[hostIdx % HOSTS.length];
            boolean up;
            try {
                up = session(host);
            } catch (IOException e) {
                up = false;
            } catch (RuntimeException e) {
                up = false;
            }
            if (!running) {
                break;
            }
            if (up) {
                backoff = 2000L;
            } else {
                hostIdx++;
            }
            try {
                Thread.sleep(backoff);
            } catch (InterruptedException e) {
                break;
            }
            backoff = Math.min(backoff * 2, MAX_BACKOFF_MS);
        }
    }

    // One connection. Returns true when it was up (CONNACK accepted) and then ended.
    private boolean session(String host) throws IOException {
        final Socket plain = new Socket();
        plain.connect(new InetSocketAddress(host, TLS_PORT), CONNECT_TIMEOUT_MS);
        final SSLSocket s = tlsSocket(plain, host);
        sock = s;
        boolean up = false;
        try {
            s.setSoTimeout(CONNECT_TIMEOUT_MS);
            s.startHandshake();
            final InputStream in = s.getInputStream();
            final OutputStream out = s.getOutputStream();
            // CONNECT: MQTT 3.1.1, clean session, keep alive 60 s
            write(out, packet(0x10, concat(utf("MQTT"), new byte[]{4, 2, 0, 60}), utf(clientId())));
            Pkt ack = readPacket(in);
            if ((ack.first >> 4) != 2 || ack.body.length < 2 || ack.body[1] != 0) {
                return false;
            }
            up = true;
            s.setSoTimeout(0);
            lastRx = System.currentTimeMillis();
            // SUBSCRIBE to chat and photo messages, QoS 0
            write(out, packet(0x82, new byte[]{0, 1},
                    utf(prefix + "/chat/#"), new byte[]{0},
                    utf(prefix + "/photo/#"), new byte[]{0}));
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
                            write(out, new byte[]{(byte) 0xC0, 0});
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
            while (running) {
                Pkt p = readPacket(in);
                lastRx = System.currentTimeMillis();
                if ((p.first >> 4) == 3) {
                    handlePublish(p, out);
                }
                // SUBACK, PINGRESP and anything else need no answer
            }
            return up;
        } catch (IOException e) {
            // the connection ended; up says whether it had been accepted first
            return up;
        } finally {
            closeQuietly(s);
            sock = null;
        }
    }

    // TLS on top of the plain socket. The host name is sent (SNI) and the certificate must match it.
    private static SSLSocket tlsSocket(Socket plain, String host) throws IOException {
        try {
            // getDefault() is typed as the generic factory, so the SSL factory is cast first
            SSLSocketFactory f = (SSLSocketFactory) SSLSocketFactory.getDefault();
            SSLSocket s = (SSLSocket) f.createSocket(plain, host, TLS_PORT, true);
            SSLParameters sp = s.getSSLParameters();
            sp.setEndpointIdentificationAlgorithm("HTTPS");
            s.setSSLParameters(sp);
            return s;
        } catch (IOException | RuntimeException e) {
            closeQuietly(plain);
            throw e;
        }
    }

    private void handlePublish(Pkt p, OutputStream out) throws IOException {
        byte[] b = p.body;
        if (b.length < 2) {
            throw new IOException("short publish");
        }
        int tl = ((b[0] & 0xFF) << 8) | (b[1] & 0xFF);
        if (b.length < 2 + tl) {
            throw new IOException("bad topic length");
        }
        String topic = new String(b, 2, tl, StandardCharsets.UTF_8);
        int off = 2 + tl;
        int qos = (p.first >> 1) & 3;
        if (qos > 0) {
            if (b.length < off + 2) {
                throw new IOException("bad publish");
            }
            int pid = ((b[off] & 0xFF) << 8) | (b[off + 1] & 0xFF);
            off += 2;
            if (qos == 1) {
                write(out, packet(0x40, new byte[]{(byte) (pid >> 8), (byte) pid}));
            }
        }
        String text = new String(b, off, b.length - off, StandardCharsets.UTF_8);
        try {
            onMessage(topic, text);
        } catch (RuntimeException e) {
            // a bad message must never stop the connection
        }
    }

    private void onMessage(String topic, String text) {
        if (text == null || text.isEmpty() || !notifyOn()) {
            return;
        }
        boolean photo = topic.startsWith(prefix + "/photo/");
        boolean chat = topic.startsWith(prefix + "/chat/");
        if (!photo && !chat) {
            return;
        }
        // the app is open: the page shows the message itself
        if (MainActivity.visible) {
            return;
        }
        // topic ends with "<ts>-<client id>"
        String rest = topic.substring(topic.lastIndexOf('/') + 1);
        int dash = rest.indexOf('-');
        if (dash <= 0 || dash >= rest.length() - 1) {
            return;
        }
        long ts;
        try {
            ts = Long.parseLong(rest.substring(0, dash));
        } catch (NumberFormatException e) {
            return;
        }
        String from = rest.substring(dash + 1);
        long now = System.currentTimeMillis();
        // retained history and messages from before this start are not notified
        if (from.equals(cid) || ts < startedAt - 5000L || now - ts > MAX_AGE_MS || ts > now + 60000L) {
            return;
        }
        synchronized (seen) {
            if (!seen.add(topic)) {
                return;
            }
            if (seen.size() > 500) {
                seen.clear();
            }
        }
        String who = "Someone";
        String body = "";
        try {
            JSONObject j = new JSONObject(text);
            if (cid.equals(j.optString("c", ""))) {
                return;
            }
            String n = j.optString("name", "").trim();
            if (!n.isEmpty()) {
                who = n;
            }
            body = j.optString("text", "");
        } catch (JSONException e) {
            return;
        }
        String line;
        if (photo || body.isEmpty()) {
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

    private String clientId() {
        SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
        String id = p.getString("svc_client", "");
        if (id.isEmpty()) {
            byte[] r = new byte[6];
            new SecureRandom().nextBytes(r);
            StringBuilder sb = new StringBuilder("svc");
            for (byte x : r) {
                sb.append(String.format("%02x", x & 0xFF));
            }
            id = sb.toString();
            p.edit().putString("svc_client", id).apply();
        }
        return id;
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

    private synchronized void write(OutputStream out, byte[] bytes) throws IOException {
        out.write(bytes);
        out.flush();
    }

    // ---- MQTT 3.1.1 framing ----

    private static final class Pkt {
        int first;
        byte[] body;
    }

    private static Pkt readPacket(InputStream in) throws IOException {
        int first = in.read();
        if (first < 0) {
            throw new IOException("closed");
        }
        int len = 0;
        int mult = 1;
        int count = 0;
        int b;
        do {
            b = in.read();
            if (b < 0) {
                throw new IOException("closed");
            }
            len += (b & 0x7F) * mult;
            mult *= 128;
            count++;
            if (count > 4) {
                throw new IOException("bad remaining length");
            }
        } while ((b & 0x80) != 0);
        if (len > MAX_PACKET) {
            throw new IOException("packet too large");
        }
        byte[] body = new byte[len];
        int got = 0;
        while (got < len) {
            int n = in.read(body, got, len - got);
            if (n < 0) {
                throw new IOException("closed");
            }
            got += n;
        }
        Pkt p = new Pkt();
        p.first = first;
        p.body = body;
        return p;
    }

    static byte[] packet(int first, byte[]... parts) {
        int len = 0;
        for (byte[] part : parts) {
            len += part.length;
        }
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(first);
        int x = len;
        do {
            int d = x % 128;
            x = x / 128;
            if (x > 0) {
                d |= 0x80;
            }
            o.write(d);
        } while (x > 0);
        for (byte[] part : parts) {
            o.write(part, 0, part.length);
        }
        return o.toByteArray();
    }

    // MQTT UTF-8 string: two-byte length, then the bytes
    static byte[] utf(String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        byte[] out = new byte[b.length + 2];
        out[0] = (byte) (b.length >> 8);
        out[1] = (byte) b.length;
        System.arraycopy(b, 0, out, 2, b.length);
        return out;
    }

    static byte[] concat(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }
}
