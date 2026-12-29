package com.anonchat.app;

import android.Manifest;
import android.annotation.TargetApi;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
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
import java.util.ArrayList;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {

    // The only address the native bridge will talk to.
    private static final String RELAY_PREFIX = "https://ntfy.sh/";
    // signalling parts are about 2100 characters of JSON; the relay accepts up to 4096 bytes
    private static final int MAX_BODY_CHARS = 3500;
    // a shrunk photo is about 250 KB; the page refuses to send anything above 600 KB
    private static final int MAX_PHOTO_BYTES = 600 * 1024;
    private static final int PERMISSION_REQUEST = 41;
    private static final int FILE_REQUEST = 42;
    private static final int CONNECT_TIMEOUT_MS = 15000;
    private static final int READ_TIMEOUT_MS = 20000;
    private static final int MAX_REPLY_BYTES = 1024 * 1024;

    private WebView web;
    private ExecutorService net;

    // Permission requests from the page. Only one phone prompt runs at a time; later requests
    // wait in the queue and are answered after the prompt, never denied.
    private boolean prompting = false;
    private ArrayList<PermissionRequest> batch = new ArrayList<>();
    private ArrayList<PermissionRequest> queued = new ArrayList<>();

    // Photo picker: the callback the page is waiting on.
    private ValueCallback<Uri[]> fileCallback;

    // Speaker choice for the current call (on by default).
    private boolean speakerOn = true;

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
        s.setMediaPlaybackRequiresUserGesture(false);

        // window.NativeRelay in the page: sends the chat requests from the app's own network code.
        web.addJavascriptInterface(new NativeRelay(), "NativeRelay");
        // window.NativeAudio: speaker and audio mode for calls.
        web.addJavascriptInterface(new NativeAudio(), "NativeAudio");

        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                // Keep the user inside the chat page; no outside links are opened.
                return true;
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            // Camera and microphone for calls: the page asks, the app asks the phone for permission first.
            @Override
            public void onPermissionRequest(final PermissionRequest request) {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        handleWebPermission(request);
                    }
                });
            }

            // The Photo button: opens the gallery and gives the chosen picture back to the page.
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                                             WebChromeClient.FileChooserParams params) {
                if (fileCallback != null) {
                    fileCallback.onReceiveValue(null);
                }
                fileCallback = callback;
                Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("image/*");
                try {
                    startActivityForResult(Intent.createChooser(intent, "Choose a photo"), FILE_REQUEST);
                } catch (ActivityNotFoundException e) {
                    fileCallback = null;
                    return false;
                }
                return true;
            }
        });

        String html = readAsset("index.html");
        // Base URL is only the page origin; the chat calls go to the relay over https.
        web.loadDataWithBaseURL("https://appassets.androidplatform.net/", html, "text/html", "UTF-8", null);
    }

    private boolean hasPermission(String permission) {
        return checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    // Runs on the UI thread. Asks the phone for any missing permission, then answers the page.
    private void handleWebPermission(PermissionRequest request) {
        boolean wantVideo = false;
        boolean wantAudio = false;
        for (String r : request.getResources()) {
            if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(r)) wantVideo = true;
            if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(r)) wantAudio = true;
        }
        ArrayList<String> missing = new ArrayList<>();
        if (wantVideo && !hasPermission(Manifest.permission.CAMERA)) missing.add(Manifest.permission.CAMERA);
        if (wantAudio && !hasPermission(Manifest.permission.RECORD_AUDIO)) missing.add(Manifest.permission.RECORD_AUDIO);
        if (missing.isEmpty()) {
            grantCapture(request);
            return;
        }
        if (prompting) {
            queued.add(request);
            return;
        }
        prompting = true;
        batch.add(request);
        requestPermissions(missing.toArray(new String[0]), PERMISSION_REQUEST);
    }

    // Grants only the capture the phone has allowed; anything else is refused.
    private void grantCapture(PermissionRequest request) {
        ArrayList<String> ok = new ArrayList<>();
        for (String r : request.getResources()) {
            if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(r) && hasPermission(Manifest.permission.CAMERA)) {
                ok.add(r);
            } else if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(r) && hasPermission(Manifest.permission.RECORD_AUDIO)) {
                ok.add(r);
            }
        }
        if (ok.isEmpty()) {
            request.deny();
        } else {
            request.grant(ok.toArray(new String[0]));
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != PERMISSION_REQUEST) return;
        prompting = false;
        ArrayList<PermissionRequest> done = batch;
        batch = new ArrayList<>();
        for (PermissionRequest r : done) {
            grantCapture(r);
        }
        // requests that came in during the prompt now get their own check
        ArrayList<PermissionRequest> next = queued;
        queued = new ArrayList<>();
        for (PermissionRequest r : next) {
            handleWebPermission(r);
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != FILE_REQUEST) return;
        ValueCallback<Uri[]> cb = fileCallback;
        fileCallback = null;
        if (cb == null) return;
        Uri[] result = null;
        if (resultCode == RESULT_OK && data != null && data.getData() != null) {
            result = new Uri[]{data.getData()};
        }
        cb.onReceiveValue(result);
    }

    // Android Back: the page goes back one screen; on the Home page the app closes.
    @Override
    public void onBackPressed() {
        WebView w = web;
        if (w == null) {
            super.onBackPressed();
            return;
        }
        w.evaluateJavascript("(function(){try{return window.__pnBack ? window.__pnBack() === true : false;}catch(e){return false;}})()",
                new ValueCallback<String>() {
                    @Override
                    public void onReceiveValue(String value) {
                        if (value == null || !value.contains("true")) {
                            finish();
                        }
                    }
                });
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
            if (body != null && body.length() > MAX_BODY_CHARS) {
                deliver(callbackId, 0, "", "message too long");
                return;
            }
            byte[] data = body == null ? null : body.getBytes(StandardCharsets.UTF_8);
            startRequest("POST", url, data, "text/plain; charset=utf-8", null, callbackId);
        }

        @JavascriptInterface
        public void poll(String url, String callbackId) {
            startRequest("GET", url, null, null, null, callbackId);
        }

        // A shrunk photo (base64 JPEG) uploaded as an attachment to the relay topic.
        @JavascriptInterface
        public void publishPhoto(String url, String base64, String callbackId) {
            byte[] data;
            try {
                data = Base64.decode(base64, Base64.DEFAULT);
            } catch (IllegalArgumentException e) {
                deliver(callbackId, 0, "", "bad picture data");
                return;
            }
            if (data.length > MAX_PHOTO_BYTES) {
                deliver(callbackId, 0, "", "picture too large");
                return;
            }
            startRequest("PUT", url, data, "image/jpeg", "photo.jpg", callbackId);
        }
    }

    private void startRequest(final String method, final String url, final byte[] body,
                              final String contentType, final String filename, final String callbackId) {
        ExecutorService pool = net;
        if (pool == null || pool.isShutdown()) {
            deliver(callbackId, 0, "", "app is closing");
            return;
        }
        pool.execute(new Runnable() {
            @Override
            public void run() {
                request(method, url, body, contentType, filename, callbackId);
            }
        });
    }

    // Runs on a background thread.
    private void request(String method, String url, byte[] body, String contentType, String filename, String callbackId) {
        int status = 0;
        String text = "";
        String error = "";
        HttpURLConnection conn = null;
        try {
            if (url == null || !url.startsWith(RELAY_PREFIX)) {
                throw new IOException("address not allowed");
            }
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setRequestMethod(method);
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setUseCaches(false);
            if (body != null) {
                conn.setDoOutput(true);
                conn.setFixedLengthStreamingMode(body.length);
                conn.setRequestProperty("Content-Type", contentType);
                if (filename != null) {
                    conn.setRequestProperty("Filename", filename);
                }
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(body);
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

    /** Speaker and audio mode for calls. The page degrades when this object is missing. */
    public class NativeAudio {
        // on: call audio mode on (speaker follows the last choice); off: back to normal audio
        @JavascriptInterface
        public void setCallMode(final boolean on) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    applyCallMode(on);
                }
            });
        }

        @JavascriptInterface
        public void setSpeaker(final boolean on) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    speakerOn = on;
                    AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
                    if (am == null) return;
                    routeAudio(am);
                }
            });
        }
    }

    private void applyCallMode(boolean on) {
        AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
        if (am == null) return;
        if (on) {
            am.setMode(AudioManager.MODE_IN_COMMUNICATION);
            routeAudio(am);
        } else {
            clearCommunicationDevice(am);
            am.setSpeakerphoneOn(false);
            am.setMode(AudioManager.MODE_NORMAL);
            speakerOn = true;
        }
    }

    // Sends call sound to the speaker or the earpiece. A wired headset or Bluetooth device keeps the sound.
    private void routeAudio(AudioManager am) {
        boolean headset = headsetConnected(am);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            routeAudioS(am, headset);
        } else {
            am.setSpeakerphoneOn(speakerOn && !headset);
        }
    }

    @TargetApi(Build.VERSION_CODES.S)
    private void routeAudioS(AudioManager am, boolean headset) {
        if (headset) {
            am.clearCommunicationDevice();
            return;
        }
        int want = speakerOn ? AudioDeviceInfo.TYPE_BUILTIN_SPEAKER : AudioDeviceInfo.TYPE_BUILTIN_EARPIECE;
        for (AudioDeviceInfo d : am.getAvailableCommunicationDevices()) {
            if (d.getType() == want) {
                am.setCommunicationDevice(d);
                return;
            }
        }
        am.clearCommunicationDevice();
    }

    private void clearCommunicationDevice(AudioManager am) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            am.clearCommunicationDevice();
        }
    }

    private static boolean headsetConnected(AudioManager am) {
        AudioDeviceInfo[] devices = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
        for (AudioDeviceInfo d : devices) {
            int t = d.getType();
            if (t == AudioDeviceInfo.TYPE_WIRED_HEADSET
                    || t == AudioDeviceInfo.TYPE_WIRED_HEADPHONES
                    || t == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                    || t == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                    || t == AudioDeviceInfo.TYPE_USB_HEADSET) {
                return true;
            }
        }
        return false;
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
        if (fileCallback != null) {
            fileCallback.onReceiveValue(null);
            fileCallback = null;
        }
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
