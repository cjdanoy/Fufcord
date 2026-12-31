package com.danoy.fufcord;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

/**
 * Fufcord for Android. A thin shell around the live Fufcord page, so the phone is
 * always on the same version as everyone else. The shell adds what a browser tab
 * can't do: mic permission, loudspeaker routing, and staying in the call with the
 * screen off (see CallService).
 */
public class MainActivity extends Activity {
    static final String APP_URL = "https://cjdanoy.github.io/Fufcord/";
    static final String APP_HOST = "cjdanoy.github.io";
    static final int REQ_MIC = 7, REQ_NOTIFY = 8;

    private WebView web;
    private FrameLayout root;
    private AudioManager audio;
    private PermissionRequest pendingWeb;
    private View fullView;
    private WebChromeClient.CustomViewCallback fullCallback;
    private boolean inCall = false, speaker = true;
    private boolean micAsking = false, micAsked = false;
    private final Handler ui = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        audio = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        getWindow().setStatusBarColor(Color.parseColor("#a9cbe6"));
        getWindow().setNavigationBarColor(Color.parseColor("#ead9b0"));
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);

        root = new FrameLayout(this);
        web = new WebView(this);
        root.addView(web, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setSupportZoom(false);
        web.setBackgroundColor(Color.parseColor("#f2e8cf"));
        web.addJavascriptInterface(new Bridge(), "FufAndroid");

        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                Uri u = r.getUrl();
                if (u != null && u.toString().startsWith(APP_URL)) return false;   // stay inside Fufcord
                try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (Exception e) { /* nothing can open it */ }
                return true;                                                       // everything else goes to the browser
            }

            @Override
            public void onReceivedError(WebView v, WebResourceRequest r, WebResourceError e) {
                if (r != null && r.isForMainFrame()) v.loadDataWithBaseURL(null, offlinePage(), "text/html", "utf-8", null);
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(final PermissionRequest req) {
                ui.post(new Runnable() { @Override public void run() { handleWebPermission(req); } });
            }

            @Override
            public void onShowCustomView(View view, CustomViewCallback cb) {      // the page asked for fullscreen
                if (fullView != null) { cb.onCustomViewHidden(); return; }
                fullView = view; fullCallback = cb;
                root.addView(view, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                web.setVisibility(View.GONE);
            }

            @Override
            public void onHideCustomView() { leaveFullscreen(); }
        });

        if (saved == null) web.loadUrl(APP_URL); else web.restoreState(saved);

        // Ask for the mic up front, so it's already settled by the time you hit Join.
        if (!hasMic()) askForMic();
    }

    private boolean hasMic() {
        return checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    private void askForMic() {
        if (micAsking) return;
        micAsking = true; micAsked = true;
        requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC);
    }

    /** "blocked" = Android won't even show the question any more; only its settings page can turn the mic back on. */
    private String micState() {
        if (hasMic()) return "granted";
        if (micAsked && !micAsking && !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) return "blocked";
        return "ask";
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Back from Android's settings with the mic now allowed: tell the page to switch it on.
        if (web != null && hasMic()) web.evaluateJavascript("window.fufRetryMic&&window.fufRetryMic()", null);
    }

    private void leaveFullscreen() {
        if (fullView == null) return;
        root.removeView(fullView);
        fullView = null;
        web.setVisibility(View.VISIBLE);
        if (fullCallback != null) { try { fullCallback.onCustomViewHidden(); } catch (Exception e) { /* already gone */ } }
        fullCallback = null;
    }

    private String offlinePage() {
        return "<html><body style='margin:0;height:100vh;display:flex;align-items:center;justify-content:center;"
                + "background:#f2e8cf;color:#1b1730;font-family:sans-serif;text-align:center'><div>"
                + "<h3 style='letter-spacing:.14em'>CAN'T REACH FUFCORD</h3><p>Looks like you're offline.</p>"
                + "<a href='" + APP_URL + "' style='display:inline-block;margin-top:12px;padding:10px 20px;background:#f0b64a;"
                + "color:#1b1730;border:2px solid #1b1730;border-radius:6px;text-decoration:none;font-weight:bold'>Try again</a>"
                + "</div></body></html>";
    }

    /** The page wants the mic. Only Fufcord's own page may have it, and only once Android has said yes. */
    private void handleWebPermission(PermissionRequest req) {
        Uri origin = req.getOrigin();
        boolean wantsMic = false;
        for (String r : req.getResources()) if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(r)) wantsMic = true;
        if (origin == null || !APP_HOST.equals(origin.getHost()) || !wantsMic) { req.deny(); return; }
        if (hasMic()) {
            req.grant(new String[]{PermissionRequest.RESOURCE_AUDIO_CAPTURE});
            return;
        }
        if (pendingWeb != null && pendingWeb != req) { try { pendingWeb.deny(); } catch (Exception e) { /* stale */ } }
        pendingWeb = req;          // answered in onRequestPermissionsResult
        askForMic();               // (does nothing if the question is already on screen)
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        super.onRequestPermissionsResult(code, perms, results);
        if (code != REQ_MIC) return;
        micAsking = false;
        if (pendingWeb == null) return;
        PermissionRequest req = pendingWeb;
        pendingWeb = null;
        try {
            if (hasMic()) req.grant(new String[]{PermissionRequest.RESOURCE_AUDIO_CAPTURE});   // trust the real state, not the dialog's report
            else req.deny();
        } catch (Exception e) { /* page moved on */ }
    }

    /** Called by the page when you join or leave a lobby. */
    private void applyInCall(boolean on) {
        if (inCall == on) return;
        inCall = on;
        Intent svc = new Intent(this, CallService.class);
        if (on) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            // Never put this question up while the mic question is still open: Android would cancel that one.
            if (!micAsking && Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIFY);
            }
            try { startForegroundService(svc); } catch (Exception e) { /* not allowed right now; the call still works while the app is open */ }
            // The call audio starts up a moment after joining, and resets the route when it does. Set it a few times.
            routeAudio();
            ui.postDelayed(new Runnable() { @Override public void run() { routeAudio(); } }, 1500);
            ui.postDelayed(new Runnable() { @Override public void run() { routeAudio(); } }, 5000);
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            try { stopService(svc); } catch (Exception e) { /* wasn't running */ }
            try {
                if (Build.VERSION.SDK_INT >= 31) audio.clearCommunicationDevice(); else audio.setSpeakerphoneOn(false);
            } catch (Exception e) { /* fine */ }
        }
    }

    /** Loudspeaker by default (a call would otherwise come out of the earpiece). Headphones always win. */
    private void routeAudio() {
        if (!inCall) return;
        try {
            boolean headset = false;
            for (AudioDeviceInfo d : audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
                int t = d.getType();
                if (t == AudioDeviceInfo.TYPE_WIRED_HEADSET || t == AudioDeviceInfo.TYPE_WIRED_HEADPHONES
                        || t == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || t == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                        || t == AudioDeviceInfo.TYPE_USB_HEADSET
                        || (Build.VERSION.SDK_INT >= 31 && t == AudioDeviceInfo.TYPE_BLE_HEADSET)) headset = true;
            }
            if (Build.VERSION.SDK_INT >= 31) {
                if (headset) { audio.clearCommunicationDevice(); return; }
                int want = speaker ? AudioDeviceInfo.TYPE_BUILTIN_SPEAKER : AudioDeviceInfo.TYPE_BUILTIN_EARPIECE;
                for (AudioDeviceInfo d : audio.getAvailableCommunicationDevices()) {
                    if (d.getType() == want) { audio.setCommunicationDevice(d); return; }
                }
            } else {
                audio.setSpeakerphoneOn(speaker && !headset);
            }
        } catch (Exception e) { /* routing is best effort */ }
    }

    private String versionName() {
        try { return getPackageManager().getPackageInfo(getPackageName(), 0).versionName; }
        catch (Exception e) { return ""; }
    }

    /** The only things the page can ask the phone to do. */
    private class Bridge {
        @JavascriptInterface
        public void setInCall(final boolean on) {
            ui.post(new Runnable() { @Override public void run() { applyInCall(on); } });
        }

        @JavascriptInterface
        public void setSpeaker(final boolean on) {
            ui.post(new Runnable() { @Override public void run() { speaker = on; routeAudio(); } });
        }

        @JavascriptInterface
        public String version() { return versionName(); }

        @JavascriptInterface
        public String micPermission() { return micState(); }

        @JavascriptInterface
        public void openSettings() {
            ui.post(new Runnable() { @Override public void run() {
                try {
                    startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", getPackageName(), null)));
                } catch (Exception e) { /* no settings screen */ }
            } });
        }
    }

    @Override
    public void onBackPressed() {
        if (fullView != null) { leaveFullscreen(); return; }
        moveTaskToBack(true);          // Back hides the app without hanging up
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        web.saveState(out);
    }

    @Override
    protected void onDestroy() {
        applyInCall(false);
        if (web != null) { root.removeView(web); web.destroy(); }
        super.onDestroy();
    }
}
