package com.danoy.fufcord;

import android.Manifest;
import android.app.Activity;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Color;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.provider.Settings;
import android.util.Base64;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.ServiceWorkerClient;
import android.webkit.ServiceWorkerController;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Fufcord for Android. A thin shell around the live Fufcord page, so the phone is
 * always on the same version as everyone else. The shell adds what a browser tab
 * can't do: mic permission, loudspeaker routing, staying in the call with the
 * screen off (see CallService), picking files to share, saving downloads, and
 * keeping a lobby in a folder you choose.
 */
public class MainActivity extends Activity {
    static final String APP_URL = "https://cjdanoy.github.io/Fufcord/";
    static final String APP_HOST = "cjdanoy.github.io";
    static final int REQ_MIC = 7, REQ_NOTIFY = 8, REQ_FILE = 9, REQ_TREE = 10, REQ_SCREEN = 11;
    static final String FRAME_PATH = "/Fufcord/__screen/frame", AUDIO_PATH = "/Fufcord/__screen/audio";
    private static volatile MainActivity self;
    static final long MAX_READ = 24L * 1024 * 1024;
    static final Pattern SEG = Pattern.compile("^[A-Za-z0-9._~ -]{1,140}$");

    private WebView web;
    private FrameLayout root;
    private AudioManager audio;
    private PermissionRequest pendingWeb;
    private View fullView;
    private WebChromeClient.CustomViewCallback fullCallback;
    private boolean inCall = false, speaker = true;
    private boolean micAsking = false, micAsked = false;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private ValueCallback<Uri[]> fileCb;                 // the page is waiting for picked files
    private String treePickId;                           // the page is waiting for a picked folder
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final Map<String, Map<String, String>> kids = new HashMap<String, Map<String, String>>();   // folder id -> name -> child id
    private String baseId;
    private final Map<String, File> saves = new HashMap<String, File>();
    private int saveSeq = 0;

    /** Called by the call service when screen sharing starts, stops or is refused. */
    static void screenState(final String state, final int w, final int h, final int audioRate) {
        final MainActivity a = self;
        if (a == null) return;
        a.ui.post(new Runnable() { @Override public void run() {
            try { a.web.evaluateJavascript("window.fufScreenCb&&window.fufScreenCb('" + state + "'," + w + "," + h + "," + audioRate + ")", null); }
            catch (Exception e) { /* page gone */ }
        } });
    }

    /** The page fetches this address to get the next picture of the screen while sharing. */
    private WebResourceResponse frameResponse(WebResourceRequest r) {
        Uri u = r == null ? null : r.getUrl();
        if (u == null || !APP_HOST.equals(u.getHost())) return null;
        final boolean sound = AUDIO_PATH.equals(u.getPath());
        if (!sound && !FRAME_PATH.equals(u.getPath())) return null;
        Map<String, String> head = new HashMap<String, String>();
        head.put("Cache-Control", "no-store");
        return new WebResourceResponse(sound ? "application/octet-stream" : "image/jpeg", null, 200, "OK", head, new InputStream() {
            private ByteArrayInputStream in;
            private ByteArrayInputStream get() {                 // waits here, off the main thread, for the next picture or bit of sound
                if (in == null) { byte[] f = sound ? CallService.nextAudio(250) : CallService.nextFrame(1500); in = new ByteArrayInputStream(f == null ? new byte[0] : f); }
                return in;
            }
            @Override public int read() { return get().read(); }
            @Override public int read(byte[] b, int off, int len) { return get().read(b, off, len); }
            @Override public int available() { return in == null ? 0 : in.available(); }
        });
    }

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        self = this;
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
            public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) { return frameResponse(r); }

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

            @Override
            public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams p) {   // "Add files", "Picture"
                if (fileCb != null) { try { fileCb.onReceiveValue(null); } catch (Exception e) { /* stale */ } }
                fileCb = cb;
                try {
                    Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    String[] types = p.getAcceptTypes();
                    boolean img = types != null && types.length == 1 && types[0] != null && types[0].startsWith("image/");
                    i.setType(img ? "image/*" : "*/*");
                    if (p.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE) i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                    startActivityForResult(Intent.createChooser(i, "Pick files"), REQ_FILE);
                } catch (Exception e) {
                    fileCb = null;
                    try { cb.onReceiveValue(null); } catch (Exception e2) { /* gone */ }
                }
                return true;
            }
        });

        try {                                                   // the page's offline helper must not swallow the screen-picture requests
            ServiceWorkerController.getInstance().setServiceWorkerClient(new ServiceWorkerClient() {
                @Override public WebResourceResponse shouldInterceptRequest(WebResourceRequest r) { return frameResponse(r); }
            });
        } catch (Throwable t) { /* older WebView */ }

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

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_FILE) {
            ValueCallback<Uri[]> cb = fileCb;
            fileCb = null;
            if (cb == null) return;
            Uri[] out = null;
            if (res == RESULT_OK && data != null) {
                if (data.getClipData() != null) {
                    int n = data.getClipData().getItemCount();
                    out = new Uri[n];
                    for (int k = 0; k < n; k++) out[k] = data.getClipData().getItemAt(k).getUri();
                } else if (data.getData() != null) out = new Uri[]{data.getData()};
            }
            try { cb.onReceiveValue(out); } catch (Exception e) { /* page moved on */ }
        } else if (req == REQ_SCREEN) {
            if (res == RESULT_OK && data != null) {
                try {
                    Intent svc = new Intent(this, CallService.class).setAction(CallService.ACTION_SCREEN).putExtra("code", res).putExtra("data", data);
                    startForegroundService(svc);
                } catch (Exception e) { screenState("denied", 0, 0, 0); }
            } else screenState("cancelled", 0, 0, 0);
        } else if (req == REQ_TREE) {
            final String id = treePickId;
            treePickId = null;
            if (res == RESULT_OK && data != null && data.getData() != null) {
                Uri tree = data.getData();
                try {
                    getContentResolver().takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                } catch (Exception e) { /* some pickers only lend it for this run */ }
                setTree(tree.toString());
                if (id != null) io.execute(new Runnable() { @Override public void run() { answer(id, safeOp("info", "", "")); } });
            } else if (id != null) answer(id, "null");
        }
    }

    // ---------------------------------------------------------------------------------------
    // Storage folder: the lobby's files in a folder the user picked with Android's own folder
    // picker. The page can only name paths inside that folder's "Fufcord" subfolder.
    // ---------------------------------------------------------------------------------------
    private SharedPreferences prefs() { return getSharedPreferences("fuf", MODE_PRIVATE); }

    private Uri tree() {
        String s = prefs().getString("tree", "");
        return s == null || s.isEmpty() ? null : Uri.parse(s);
    }

    private void setTree(String s) {
        prefs().edit().putString("tree", s == null ? "" : s).apply();
        synchronized (kids) { kids.clear(); baseId = null; }
    }

    private void answer(final String id, final String json) {
        ui.post(new Runnable() { @Override public void run() {
            try { web.evaluateJavascript("window.fufStoreCb&&window.fufStoreCb(" + JSONObject.quote(id) + "," + json + ")", null); }
            catch (Exception e) { /* page gone */ }
        } });
    }

    private Uri doc(Uri tree, String docId) { return DocumentsContract.buildDocumentUriUsingTree(tree, docId); }

    /** {isFolder, lastModified, size} or null if there's no such document. */
    private long[] meta(Uri tree, String docId) {
        Cursor c = null;
        try {
            c = getContentResolver().query(doc(tree, docId), new String[]{
                    DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_LAST_MODIFIED, DocumentsContract.Document.COLUMN_SIZE}, null, null, null);
            if (c == null || !c.moveToFirst()) return null;
            boolean dir = DocumentsContract.Document.MIME_TYPE_DIR.equals(c.getString(0));
            return new long[]{dir ? 1 : 0, c.isNull(1) ? 0 : c.getLong(1), c.isNull(2) ? 0 : c.getLong(2)};
        } catch (Exception e) {
            return null;
        } finally {
            if (c != null) c.close();
        }
    }

    private String displayName(Uri tree, String docId) {
        Cursor c = null;
        try {
            c = getContentResolver().query(doc(tree, docId), new String[]{DocumentsContract.Document.COLUMN_DISPLAY_NAME}, null, null, null);
            return c != null && c.moveToFirst() ? c.getString(0) : null;
        } catch (Exception e) {
            return null;
        } finally {
            if (c != null) c.close();
        }
    }

    private Map<String, String> children(Uri tree, String dirId, boolean fresh) throws IOException {
        Map<String, String> m = fresh ? null : kids.get(dirId);
        if (m != null) return m;
        m = new HashMap<String, String>();
        Cursor c = null;
        try {
            c = getContentResolver().query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, dirId), new String[]{
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME}, null, null, null);
            if (c == null) throw new IOException("no listing");
            while (c.moveToNext()) { String n = c.getString(1); if (n != null) m.put(n, c.getString(0)); }
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("listing failed");
        } finally {
            if (c != null) c.close();
        }
        kids.put(dirId, m);
        return m;
    }

    /** The id of a named child, looking again if our remembered listing doesn't have it. */
    private String child(Uri tree, String dirId, String name, boolean makeDir) throws IOException {
        String id = children(tree, dirId, false).get(name);
        if (id == null) id = children(tree, dirId, true).get(name);
        if (id == null && makeDir) {
            Uri made;
            try { made = DocumentsContract.createDocument(getContentResolver(), doc(tree, dirId), DocumentsContract.Document.MIME_TYPE_DIR, name); }
            catch (Exception e) { throw new IOException("mkdir failed"); }
            if (made == null) throw new IOException("mkdir failed");
            id = DocumentsContract.getDocumentId(made);
            children(tree, dirId, false).put(name, id);
        }
        return id;
    }

    private String base(Uri tree) throws IOException {
        if (baseId != null) return baseId;
        String rootId = DocumentsContract.getTreeDocumentId(tree);
        if (meta(tree, rootId) == null) throw new IOException("folder unreachable");
        String rootName = displayName(tree, rootId);
        baseId = "fufcord".equalsIgnoreCase(rootName) ? rootId : child(tree, rootId, "Fufcord", true);
        return baseId;
    }

    private String[] segs(String rel, int max) {
        if (rel == null || rel.length() > 400) return null;
        String[] s = rel.split("/", -1);
        if (s.length < 1 || s.length > max) return null;
        for (String x : s) {
            if (!SEG.matcher(x).matches() || x.equals(".") || x.equals("..") || x.endsWith(".") || x.endsWith(" ") || x.startsWith(" ")) return null;
        }
        return s;
    }

    /** {folder id holding the last name, id of the last name or null}. Null when a folder on the way doesn't exist. */
    private String[] walk(Uri tree, String[] s, boolean mk) throws IOException {
        String dir = base(tree);
        for (int i = 0; i < s.length - 1; i++) {
            dir = child(tree, dir, s[i], mk);
            if (dir == null) return null;
        }
        return new String[]{dir, child(tree, dir, s[s.length - 1], false)};
    }

    private String label(Uri tree) {
        String n = displayName(tree, DocumentsContract.getTreeDocumentId(tree));
        if (n == null) n = "folder";
        return "fufcord".equalsIgnoreCase(n) ? n : n + "/Fufcord";
    }

    private String safeOp(String op, String rel, String data) {
        synchronized (kids) {
            try { return storeOp(op, rel, data); }
            catch (Throwable t) {
                kids.clear(); baseId = null;             // whatever we remembered about the folder may be stale
                if ("write".equals(op)) return "0";
                if ("stat".equals(op)) return "-1";
                if ("list".equals(op)) return "null";
                if ("del".equals(op) || "delDir".equals(op)) return "false";
                if ("info".equals(op)) { Uri t2 = tree(); return t2 == null ? "{\"root\":\"\"}" : "{\"root\":\"folder\",\"base\":\"folder\",\"ok\":false}"; }
                return "false";
            }
        }
    }

    private String storeOp(String op, String rel, String data) throws Exception {
        Uri tree = tree();
        if ("clear".equals(op)) {
            if (tree != null) {
                try { getContentResolver().releasePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION); }
                catch (Exception e) { /* wasn't held */ }
            }
            setTree("");
            return "true";
        }
        if ("info".equals(op)) {
            JSONObject o = new JSONObject();
            if (tree == null) { o.put("root", ""); return o.toString(); }
            boolean ok;
            try { base(tree); ok = true; } catch (Exception e) { ok = false; kids.clear(); baseId = null; }
            String l = ok ? label(tree) : "folder";
            o.put("root", l); o.put("base", l); o.put("ok", ok);
            return o.toString();
        }
        if (tree == null) throw new IOException("no folder");
        if ("delDir".equals(op)) {
            String[] s = segs(rel, 1);
            if (s == null) return "false";
            String[] w = walk(tree, s, false);
            if (w == null || w[1] == null) return "false";
            long[] m = meta(tree, w[1]);
            if (m == null || m[0] != 1) return "false";
            boolean gone = DocumentsContract.deleteDocument(getContentResolver(), doc(tree, w[1]));
            kids.clear(); baseId = null;
            return gone ? "true" : "false";
        }
        String[] s = segs(rel, 4);
        if ("write".equals(op)) {
            if (s == null || data == null) return "-2";
            byte[] bytes = Base64.decode(data, Base64.DEFAULT);
            String[] w = walk(tree, s, true);
            String name = s[s.length - 1];
            String id = w[1];
            if (id != null && meta(tree, id) == null) { kids.remove(w[0]); id = child(tree, w[0], name, false); }   // removed behind our back
            if (id == null) {
                Uri made = DocumentsContract.createDocument(getContentResolver(), doc(tree, w[0]), "application/octet-stream", name);
                if (made == null) throw new IOException("create failed");
                id = DocumentsContract.getDocumentId(made);
                String got = displayName(tree, id);
                if (got != null && !got.equals(name)) {                 // some storage apps tack an extension on
                    try { Uri re = DocumentsContract.renameDocument(getContentResolver(), doc(tree, id), name); if (re != null) id = DocumentsContract.getDocumentId(re); }
                    catch (Exception e) { /* keep the name it chose */ }
                }
                children(tree, w[0], false).put(name, id);
            }
            OutputStream os = getContentResolver().openOutputStream(doc(tree, id), "wt");
            if (os == null) throw new IOException("can't open");
            try { os.write(bytes); } finally { os.close(); }
            long[] m = meta(tree, id);
            return String.valueOf(m == null ? 1 : Math.max(1, m[1] > 0 ? m[1] : m[2] + 1));
        }
        if (s == null) return "read".equals(op) ? "null" : "stat".equals(op) ? "0" : "list".equals(op) ? "[]" : "false";
        if ("list".equals(op)) {
            String dir = base(tree);
            for (String x : s) { dir = child(tree, dir, x, false); if (dir == null) return "[]"; }
            JSONArray out = new JSONArray();
            Map<String, String> fresh = new HashMap<String, String>();
            Cursor c = getContentResolver().query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, dir), new String[]{
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE}, null, null, null);
            if (c == null) throw new IOException("no listing");
            try {
                while (c.moveToNext()) {
                    String n = c.getString(1);
                    if (n == null) continue;
                    fresh.put(n, c.getString(0));
                    if (!DocumentsContract.Document.MIME_TYPE_DIR.equals(c.getString(2))) out.put(n);
                }
            } finally { c.close(); }
            kids.put(dir, fresh);
            return out.toString();
        }
        String[] w = walk(tree, s, false);
        String id = w == null ? null : w[1];
        long[] m = id == null ? null : meta(tree, id);
        if (id != null && m == null) {                                  // our remembered id is stale: look once more
            kids.remove(w[0]);
            id = child(tree, w[0], s[s.length - 1], false);
            m = id == null ? null : meta(tree, id);
        }
        if ("stat".equals(op)) return m == null || m[0] == 1 ? "0" : String.valueOf(Math.max(1, m[1] > 0 ? m[1] : m[2] + 1));
        if ("del".equals(op)) {
            if (m == null || m[0] == 1) return "false";
            boolean gone = DocumentsContract.deleteDocument(getContentResolver(), doc(tree, id));
            children(tree, w[0], false).remove(s[s.length - 1]);
            return gone ? "true" : "false";
        }
        if ("read".equals(op)) {
            if (m == null || m[0] == 1) return "null";
            if (m[2] > MAX_READ) return "false";
            InputStream in = getContentResolver().openInputStream(doc(tree, id));
            if (in == null) throw new IOException("can't open");
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            try {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) { bo.write(buf, 0, n); if (bo.size() > MAX_READ) return "false"; }
            } finally { in.close(); }
            JSONObject o = new JSONObject();
            o.put("b64", Base64.encodeToString(bo.toByteArray(), Base64.NO_WRAP));
            o.put("mtime", Math.max(1, m[1] > 0 ? m[1] : m[2] + 1));
            return o.toString();
        }
        return "false";
    }

    // ---------------------------------------------------------------------------------------
    // Downloads: the page hands a file over in pieces and it lands in Download/Fufcord.
    // ---------------------------------------------------------------------------------------
    private String cleanName(String name) {
        String n = name == null ? "" : name.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_").trim();
        if (n.isEmpty() || n.equals(".") || n.equals("..")) n = "file";
        return n.length() > 120 ? n.substring(n.length() - 120) : n;
    }

    private String finishSave(File tmp, String name, String mime) {
        String n = cleanName(name);
        InputStream in = null;
        OutputStream os = null;
        try {
            String shown;
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues v = new ContentValues();
                v.put(MediaStore.MediaColumns.DISPLAY_NAME, n);
                v.put(MediaStore.MediaColumns.MIME_TYPE, mime == null || mime.isEmpty() ? "application/octet-stream" : mime);
                v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Fufcord");
                Uri u = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                if (u == null) return "";
                os = getContentResolver().openOutputStream(u);
                shown = "Download/Fufcord/" + n;
            } else {                                                   // older phones: the app's own downloads folder, no permission needed
                File dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
                if (dir == null) return "";
                File out = new File(dir, n);
                os = new FileOutputStream(out);
                shown = out.getAbsolutePath();
            }
            if (os == null) return "";
            in = new FileInputStream(tmp);
            byte[] buf = new byte[65536];
            int k;
            while ((k = in.read(buf)) > 0) os.write(buf, 0, k);
            return shown;
        } catch (Exception e) {
            return "";
        } finally {
            try { if (in != null) in.close(); } catch (Exception e) { /* fine */ }
            try { if (os != null) os.close(); } catch (Exception e) { /* fine */ }
            tmp.delete();
        }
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

        /** Share this phone's screen. Android shows its own "start recording?" question first. */
        @JavascriptInterface
        public void screenStart() {
            ui.post(new Runnable() { @Override public void run() {
                try {
                    MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
                    startActivityForResult(mpm.createScreenCaptureIntent(), REQ_SCREEN);
                } catch (Exception e) { screenState("denied", 0, 0, 0); }
            } });
        }

        @JavascriptInterface
        public void screenStop() {
            ui.post(new Runnable() { @Override public void run() {
                if (!CallService.projecting) return;
                try { startService(new Intent(MainActivity.this, CallService.class).setAction(CallService.ACTION_SCREEN_STOP)); }
                catch (Exception e) { /* service already gone */ }
            } });
        }

        /** Storage folder requests. The answer comes back to the page as window.fufStoreCb(id, result). */
        @JavascriptInterface
        public void store(final String id, final String op, final String rel, final String data) {
            if (id == null || op == null) return;
            if ("pick".equals(op)) {
                ui.post(new Runnable() { @Override public void run() {
                    if (treePickId != null) answer(treePickId, "null");
                    treePickId = id;
                    try { startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), REQ_TREE); }
                    catch (Exception e) { treePickId = null; answer(id, "null"); }
                } });
                return;
            }
            io.execute(new Runnable() { @Override public void run() { answer(id, safeOp(op, rel, data)); } });
        }

        @JavascriptInterface
        public String saveBegin(String name) {
            try {
                File f = File.createTempFile("save", ".part", getCacheDir());
                String id;
                synchronized (saves) { id = "d" + (++saveSeq); saves.put(id, f); }
                return id;
            } catch (Exception e) { return ""; }
        }

        @JavascriptInterface
        public boolean saveChunk(String id, String b64) {
            File f;
            synchronized (saves) { f = saves.get(id); }
            if (f == null || b64 == null) return false;
            if (f.length() > 64L * 1024 * 1024) return false;
            FileOutputStream os = null;
            try { os = new FileOutputStream(f, true); os.write(Base64.decode(b64, Base64.DEFAULT)); return true; }
            catch (Exception e) { return false; }
            finally { try { if (os != null) os.close(); } catch (Exception e) { /* fine */ } }
        }

        /** Returns where it was saved (for showing to the user), or "" if it couldn't be. */
        @JavascriptInterface
        public String saveEnd(String id, String name, String mime) {
            File f;
            synchronized (saves) { f = saves.remove(id); }
            if (f == null) return "";
            return finishSave(f, name, mime);
        }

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
        if (self == this) self = null;
        io.shutdown();
        if (web != null) { root.removeView(web); web.destroy(); }
        super.onDestroy();
    }
}
