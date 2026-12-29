package com.anonchat.app;

import android.app.Activity;
import android.os.Bundle;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {

    // The only address the native bridge will talk to.
    private static final String RELAY_PREFIX = "https://ntfy.sh/";
    private static final int MAX_BODY_CHARS = 2000;
    private static final int CONNECT_TIMEOUT_MS = 15000;
    private static final int READ_TIMEOUT_MS = 20000;
    private static final int MAX_REPLY_BYTES = 1024 * 1024;

    private WebView web;
    private ExecutorService net;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        net = Executors.newFixedThreadPool(2);

        web = new WebView(this);
        setContentView(web);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);

        // window.NativeRelay in the page: sends the chat requests from the app's own network code.
        web.addJavascriptInterface(new NativeRelay(), "NativeRelay");

        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                // Keep the user inside the chat page; no outside links are opened.
                return true;
            }
        });

        String html = readAsset("index.html");
        // Base URL is only the page origin; the chat calls go to the relay over https.
        web.loadDataWithBaseURL("https://appassets.androidplatform.net/", html, "text/html", "UTF-8", null);
    }

    private String readAsset(String name) {
        try (InputStream in = getAssets().open(name)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "<html><body style='background:#000;color:#fff;font-family:sans-serif'>"
                    + "<p>The chat page could not be loaded. Close the app and open it again.</p></body></html>";
        }
    }

    /** Methods the page calls. Each one returns at once; the result comes back through __nativeRelayDone. */
    public class NativeRelay {
        @JavascriptInterface
        public void publish(String url, String body, String callbackId) {
            startRequest("POST", url, body, callbackId);
        }

        @JavascriptInterface
        public void poll(String url, String callbackId) {
            startRequest("GET", url, null, callbackId);
        }
    }

    private void startRequest(final String method, final String url, final String body, final String callbackId) {
        ExecutorService pool = net;
        if (pool == null || pool.isShutdown()) {
            deliver(callbackId, 0, "", "app is closing");
            return;
        }
        pool.execute(new Runnable() {
            @Override
            public void run() {
                request(method, url, body, callbackId);
            }
        });
    }

    // Runs on a background thread.
    private void request(String method, String url, String body, String callbackId) {
        int status = 0;
        String text = "";
        String error = "";
        HttpURLConnection conn = null;
        try {
            if (url == null || !url.startsWith(RELAY_PREFIX)) {
                throw new IOException("address not allowed");
            }
            if (body != null && body.length() > MAX_BODY_CHARS) {
                throw new IOException("message too long");
            }
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setRequestMethod(method);
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setUseCaches(false);
            if (body != null) {
                byte[] data = body.getBytes(StandardCharsets.UTF_8);
                conn.setDoOutput(true);
                conn.setFixedLengthStreamingMode(data.length);
                conn.setRequestProperty("Content-Type", "text/plain; charset=utf-8");
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(data);
                }
            }
            status = conn.getResponseCode();
            InputStream in = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
            text = readAll(in);
        } catch (Exception e) {
            error = e.getClass().getSimpleName() + ": " + e.getMessage();
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
        deliver(callbackId, status, text, error);
    }

    private static String readAll(InputStream in) throws IOException {
        if (in == null) {
            return "";
        }
        try (InputStream src = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = src.read(buf)) != -1) {
                out.write(buf, 0, n);
                if (out.size() >= MAX_REPLY_BYTES) {
                    break;
                }
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private void deliver(String callbackId, int status, String text, String error) {
        String json;
        try {
            JSONObject out = new JSONObject();
            out.put("id", callbackId);
            out.put("status", status);
            out.put("body", text);
            out.put("error", error);
            json = out.toString();
        } catch (JSONException e) {
            return;
        }
        final String js = "window.__nativeRelayDone && window.__nativeRelayDone(" + JSONObject.quote(json) + ");";
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (web != null && !isFinishing()) {
                    web.evaluateJavascript(js, null);
                }
            }
        });
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (web != null) {
            web.onPause();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (web != null) {
            web.onResume();
        }
    }

    @Override
    protected void onDestroy() {
        if (net != null) {
            net.shutdownNow();
            net = null;
        }
        if (web != null) {
            WebView w = web;
            web = null;
            w.destroy();
        }
        super.onDestroy();
    }
}
