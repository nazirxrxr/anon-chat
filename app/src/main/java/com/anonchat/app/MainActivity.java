package com.anonchat.app;

import android.Manifest;
import android.annotation.TargetApi;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;


import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.nio.charset.StandardCharsets;

public class MainActivity extends Activity {

    private static final int PERMISSION_REQUEST = 41;
    private static final int FILE_REQUEST = 42;
    private static final int NOTIFY_REQUEST = 43;
    private static final String PERM_BT_CONNECT = "android.permission.BLUETOOTH_CONNECT";
    private static final String PERM_POST_NOTIFICATIONS = "android.permission.POST_NOTIFICATIONS";

    // true while the chat screen is on the phone (the notification service stays quiet then)
    public static volatile boolean visible = false;

    private WebView web;

    // Permission requests from the page. Only one phone prompt runs at a time; later requests
    // wait in the queue and are answered after the prompt, never denied.
    private boolean prompting = false;
    private ArrayList<PermissionRequest> batch = new ArrayList<>();
    private ArrayList<PermissionRequest> queued = new ArrayList<>();

    // Photo picker: the callback the page is waiting on.
    private ValueCallback<Uri[]> fileCallback;

    // Call audio. callMode: a call is running. speakerOn: loudspeaker (false = earbuds or earpiece).
    // Read from the page's bridge thread too, so volatile.
    private volatile boolean callMode = false;
    private volatile boolean speakerOn = true;
    private AudioDeviceCallback deviceCallback = null;
    private boolean scoStarted = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        web = new WebView(this);
        setContentView(web);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        s.setMediaPlaybackRequiresUserGesture(false);

        // window.NativeConfig in the page: the server address from assets/config.json.
        web.addJavascriptInterface(new NativeConfig(), "NativeConfig");
        // window.NativeAudio: speaker, earbuds and audio mode for calls.
        web.addJavascriptInterface(new NativeAudio(), "NativeAudio");
        // window.NativeNotify: the notification switch and the chat service settings.
        web.addJavascriptInterface(new NativeNotify(), "NativeNotify");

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
        // Base URL is only the page origin; the page talks to the chat server itself over wss.
        web.loadDataWithBaseURL("https://appassets.androidplatform.net/", html, "text/html", "UTF-8", null);

        // If the name was already entered before, the chat service keeps listening in the background.
        startOrStopService();
    }

    @Override
    protected void onStart() {
        super.onStart();
        visible = true;
    }

    @Override
    protected void onStop() {
        visible = false;
        super.onStop();
    }

    private boolean hasPermission(String permission) {
        return checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    private AudioManager audio() {
        return (AudioManager) getSystemService(AUDIO_SERVICE);
    }

    private void startOrStopService() {
        ChatService.apply(this);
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
        // Bluetooth earbuds need this on Android 12+. Optional: a denial only means the earbuds are not used.
        if ((wantVideo || wantAudio) && Build.VERSION.SDK_INT >= 31 && !hasPermission(PERM_BT_CONNECT)) {
            missing.add(PERM_BT_CONNECT);
        }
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
        if (requestCode == NOTIFY_REQUEST) {
            startOrStopService();
            return;
        }
        if (requestCode != PERMISSION_REQUEST) return;
        prompting = false;
        ArrayList<PermissionRequest> done = batch;
        batch = new ArrayList<>();
        for (PermissionRequest r : done) {
            grantCapture(r);
        }
        // earbuds may be usable now that the Bluetooth permission was answered
        if (callMode) {
            AudioManager am = audio();
            if (am != null) {
                routeAudio(am);
                notifyRoute();
            }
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

    /** The server address from assets/config.json. The page falls back to its own constant when this is missing. */
    public class NativeConfig {
        @JavascriptInterface
        public String server() {
            return ChatService.serverFromAssets(MainActivity.this);
        }
    }

    /** Notification switch and chat service settings. The page degrades when this object is missing. */
    public class NativeNotify {
        // Saved at once; the service starts or stops right away.
        @JavascriptInterface
        public void setEnabled(final boolean on) {
            getSharedPreferences(ChatService.PREFS, MODE_PRIVATE).edit().putBoolean("notify", on).apply();
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    startOrStopService();
                }
            });
        }

        @JavascriptInterface
        public boolean isEnabled() {
            return getSharedPreferences(ChatService.PREFS, MODE_PRIVATE).getBoolean("notify", true);
        }

        // Server address, client id and display name from the chat page. Checked before they are saved.
        @JavascriptInterface
        public void configure(String server, String cid, String name) {
            String sv = server == null ? "" : server.trim();
            String c = cid == null ? "" : cid.trim();
            if (!sv.matches("https://[A-Za-z0-9.-]+(:\\d+)?") || !c.matches("[a-f0-9]{8,64}")) {
                return;
            }
            String n = name == null ? "" : name.trim();
            if (n.length() > 40) {
                n = n.substring(0, 40);
            }
            getSharedPreferences(ChatService.PREFS, MODE_PRIVATE).edit()
                    .putString("server", sv)
                    .putString("cid", c)
                    .putString("name", n)
                    .apply();
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    startOrStopService();
                }
            });
        }

        // Asks for the phone's notification permission (Android 13 and later).
        @JavascriptInterface
        public void askPermission() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    askNotificationPermission();
                }
            });
        }
    }

    private void askNotificationPermission() {
        if (Build.VERSION.SDK_INT < 33) return;
        if (hasPermission(PERM_POST_NOTIFICATIONS)) return;
        requestPermissions(new String[]{PERM_POST_NOTIFICATIONS}, NOTIFY_REQUEST);
    }

    /** Speaker, earbuds and audio mode for calls. The page degrades when this object is missing. */
    public class NativeAudio {
        // on: call audio mode on (earbuds if connected, else loudspeaker); off: back to normal audio
        @JavascriptInterface
        public void setCallMode(final boolean on) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    applyCallMode(on);
                }
            });
        }

        // on: loudspeaker; off: earbuds if connected, else earpiece
        @JavascriptInterface
        public void setSpeaker(final boolean on) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    speakerOn = on;
                    AudioManager am = audio();
                    if (am != null && callMode) {
                        routeAudio(am);
                    }
                    notifyRoute();
                }
            });
        }

        // "speaker", "earpiece" or "headset"; empty when no call is running
        @JavascriptInterface
        public String getRoute() {
            return currentRoute();
        }

        @JavascriptInterface
        public boolean headset() {
            AudioManager am = audio();
            return am != null && headsetConnected(am);
        }
    }

    private String currentRoute() {
        if (!callMode) return "";
        if (speakerOn) return "speaker";
        AudioManager am = audio();
        return (am != null && headsetConnected(am)) ? "headset" : "earpiece";
    }

    private void applyCallMode(boolean on) {
        AudioManager am = audio();
        if (am == null) return;
        if (on) {
            if (!callMode) {
                callMode = true;
                am.setMode(AudioManager.MODE_IN_COMMUNICATION);
                // earbuds connected: the call starts on them; otherwise loudspeaker
                speakerOn = !headsetConnected(am);
                registerDeviceCallback(am);
            }
            routeAudio(am);
        } else {
            callMode = false;
            speakerOn = true;
            unregisterDeviceCallback(am);
            stopSco(am);
            clearCommunicationDevice(am);
            am.setSpeakerphoneOn(false);
            am.setMode(AudioManager.MODE_NORMAL);
        }
        notifyRoute();
    }

    // Sends call sound to the loudspeaker, or to earbuds / earpiece when the speaker is off.
    private void routeAudio(AudioManager am) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            routeAudioS(am);
        } else {
            routeAudioOld(am);
        }
    }

    @TargetApi(Build.VERSION_CODES.S)
    private void routeAudioS(AudioManager am) {
        List<AudioDeviceInfo> list = am.getAvailableCommunicationDevices();
        AudioDeviceInfo pick = null;
        if (speakerOn) {
            pick = findType(list, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER);
        } else {
            int[] headsetTypes = {
                    AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                    AudioDeviceInfo.TYPE_BLE_HEADSET,
                    AudioDeviceInfo.TYPE_WIRED_HEADSET,
                    AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                    AudioDeviceInfo.TYPE_USB_HEADSET
            };
            for (int t : headsetTypes) {
                pick = findType(list, t);
                if (pick != null) break;
            }
            if (pick == null) {
                pick = findType(list, AudioDeviceInfo.TYPE_BUILTIN_EARPIECE);
            }
        }
        if (pick != null) {
            am.setCommunicationDevice(pick);
        } else {
            am.clearCommunicationDevice();
        }
    }

    @TargetApi(Build.VERSION_CODES.S)
    private static AudioDeviceInfo findType(List<AudioDeviceInfo> list, int type) {
        for (AudioDeviceInfo d : list) {
            if (d.getType() == type) return d;
        }
        return null;
    }

    // Android 8 to 11: speakerphone flag and Bluetooth SCO link.
    @SuppressWarnings("deprecation")
    private void routeAudioOld(AudioManager am) {
        if (speakerOn) {
            stopSco(am);
            am.setSpeakerphoneOn(true);
            return;
        }
        am.setSpeakerphoneOn(false);
        if (hasBluetoothOutput(am)) {
            if (!scoStarted) {
                scoStarted = true;
                am.setBluetoothScoOn(true);
                am.startBluetoothSco();
            }
        } else {
            stopSco(am);
        }
    }

    @SuppressWarnings("deprecation")
    private void stopSco(AudioManager am) {
        if (!scoStarted) return;
        scoStarted = false;
        am.setBluetoothScoOn(false);
        am.stopBluetoothSco();
    }

    private void clearCommunicationDevice(AudioManager am) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            am.clearCommunicationDevice();
        }
    }

    private void registerDeviceCallback(AudioManager am) {
        if (deviceCallback != null) return;
        deviceCallback = new AudioDeviceCallback() {
            @Override
            public void onAudioDevicesAdded(AudioDeviceInfo[] addedDevices) {
                deviceChanged(true, addedDevices);
            }

            @Override
            public void onAudioDevicesRemoved(AudioDeviceInfo[] removedDevices) {
                deviceChanged(false, removedDevices);
            }
        };
        // no handler: the callbacks run on this (UI) thread
        am.registerAudioDeviceCallback(deviceCallback, null);
    }

    private void unregisterDeviceCallback(AudioManager am) {
        if (deviceCallback == null) return;
        am.unregisterAudioDeviceCallback(deviceCallback);
        deviceCallback = null;
    }

    // Earbuds plugged in during a call: the call moves to them. Unplugged: back to the loudspeaker.
    private void deviceChanged(boolean added, AudioDeviceInfo[] devices) {
        if (!callMode || devices == null) return;
        boolean relevant = false;
        for (AudioDeviceInfo d : devices) {
            if (isHeadsetType(d.getType())) {
                relevant = true;
                break;
            }
        }
        if (!relevant) return;
        AudioManager am = audio();
        if (am == null) return;
        if (added) {
            speakerOn = false;
        } else if (!headsetConnected(am)) {
            speakerOn = true;
        }
        routeAudio(am);
        notifyRoute();
    }

    // Tells the page that the route changed so the Speaker button label is redrawn.
    private void notifyRoute() {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                WebView w = web;
                if (w != null && !isFinishing()) {
                    w.evaluateJavascript("window.__pnRouteChanged && window.__pnRouteChanged();", null);
                }
            }
        });
    }

    private static boolean isHeadsetType(int t) {
        return t == AudioDeviceInfo.TYPE_WIRED_HEADSET
                || t == AudioDeviceInfo.TYPE_WIRED_HEADPHONES
                || t == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                || t == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                || t == AudioDeviceInfo.TYPE_BLE_HEADSET
                || t == AudioDeviceInfo.TYPE_USB_HEADSET;
    }

    private static boolean headsetConnected(AudioManager am) {
        AudioDeviceInfo[] devices = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
        for (AudioDeviceInfo d : devices) {
            if (isHeadsetType(d.getType())) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasBluetoothOutput(AudioManager am) {
        AudioDeviceInfo[] devices = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
        for (AudioDeviceInfo d : devices) {
            int t = d.getType();
            if (t == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || t == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) {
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
        AudioManager am = audio();
        if (am != null) {
            unregisterDeviceCallback(am);
        }
        if (web != null) {
            WebView w = web;
            web = null;
            w.destroy();
        }
        super.onDestroy();
    }
}
