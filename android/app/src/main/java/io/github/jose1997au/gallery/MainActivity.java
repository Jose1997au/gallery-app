package io.github.jose1997au.gallery;

import android.app.Activity;
import android.app.KeyguardManager;
import android.content.ClipData;
import android.content.ContentValues;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.UriPermission;
import android.content.pm.PackageInfo;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.ImageDecoder;
import android.graphics.Matrix;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.media.MediaMetadataRetriever;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.Environment;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.provider.MediaStore;
import android.util.Base64;
import android.util.Log;
import android.view.DisplayCutout;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.webkit.ConsoleMessage;
import android.webkit.JavascriptInterface;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Night Gallery: the gallery page (assets/index.html) in a WebView, plus the phone-side pieces a web page can't do on
 * its own. The page is served from https://appassets.androidplatform.net/ (a reserved name that never reaches the
 * internet), so every request it makes passes through shouldInterceptRequest:
 *   /             the page
 *   /media/<id>   a file from the chosen folder, streamed with Range support so videos can seek
 *   /thumb/<id>   a small JPEG made on the phone (X-Duration says how long a video is)
 *   /api/r34      Rule34's API, which doesn't allow web pages to read its answers directly
 * Everything else goes through window.Android (Bridge below); slow calls answer later via window.__nativeDone.
 */
public class MainActivity extends Activity {
    static final String HOST = "appassets.androidplatform.net";
    static final String ORIGIN = "https://" + HOST;
    static final int REQ_TREE = 1, REQ_FILE = 2, REQ_IMPORT = 3;
    static final String UA = "NightGallery/2.0 (personal gallery app)";
    static final Set<String> R34_PARAMS = new HashSet<>(Arrays.asList("page", "s", "q", "json", "tags", "id", "fields", "api_key", "user_id"));
    static final String[] NET_HOSTS = {"saucenao.com", "danbooru.donmai.us", "e621.net", "yande.re", "konachan.com", "gelbooru.com"};
    static final Map<String, String> MIME = new HashMap<>();
    static {
        String[][] m = {{"jpg", "image/jpeg"}, {"jpeg", "image/jpeg"}, {"jpe", "image/jpeg"}, {"jfif", "image/jpeg"}, {"png", "image/png"},
                {"webp", "image/webp"}, {"avif", "image/avif"}, {"bmp", "image/bmp"}, {"gif", "image/gif"}, {"mp4", "video/mp4"},
                {"m4v", "video/mp4"}, {"webm", "video/webm"}, {"mov", "video/quicktime"}, {"mkv", "video/x-matroska"}, {"ogv", "video/ogg"}};
        for (String[] e : m) MIME.put(e[0], e[1]);
    }

    WebView web;
    View cover;
    SharedPreferences prefs;
    final ExecutorService work = Executors.newFixedThreadPool(3);
    final ExecutorService net = Executors.newFixedThreadPool(2);
    int pickId = -1, importId = -1;
    boolean importMove;
    long graceUntil;
    final List<Uri> pendingShared = Collections.synchronizedList(new ArrayList<>());
    ValueCallback<Uri[]> fileCb;
    boolean launching, locked, prompting, autoPrompt;
    long stoppedAt;
    volatile String insetsJson = "{\"top\":0,\"bottom\":0,\"left\":0,\"right\":0}";

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        prefs = getSharedPreferences("app", MODE_PRIVATE);
        Window w = getWindow();
        if (prefs.getBoolean("secure", false)) w.addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        // Draw behind the status and navigation bars; the page pads itself using the sizes passed in insets().
        w.setStatusBarColor(Color.TRANSPARENT);
        w.setNavigationBarColor(Color.TRANSPARENT);
        WindowManager.LayoutParams lp = w.getAttributes();
        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        w.setAttributes(lp);
        if (Build.VERSION.SDK_INT >= 30) {
            w.setDecorFitsSystemWindows(false);
        } else {
            w.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        }

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0xff0d1226);
        web = new WebView(this);
        web.setBackgroundColor(0xff0d1226);
        web.setOverScrollMode(View.OVER_SCROLL_NEVER);
        root.addView(web, new FrameLayout.LayoutParams(-1, -1));
        cover = makeCover();
        root.addView(cover, new FrameLayout.LayoutParams(-1, -1));
        setContentView(root);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            readInsets(v, insets);
            return insets;
        });
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController c = w.getInsetsController();
            if (c != null) c.setSystemBarsAppearance(0, WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
        }

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setAllowFileAccess(false);
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setDisplayZoomControls(false);
        s.setTextZoom(100);
        s.setSupportMultipleWindows(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        web.addJavascriptInterface(new Bridge(), "Android");
        web.setWebViewClient(new Client());
        web.setWebChromeClient(new Chrome());

        takeShared(getIntent());
        locked = prefs.getBoolean("lock", false) && canLock();
        autoPrompt = locked;
        cover.setVisibility(locked ? View.VISIBLE : View.GONE);
        web.loadUrl(ORIGIN + "/");
    }

    // ---------- lifecycle, back, lock ----------

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        takeShared(intent);
    }

    void takeShared(Intent i) {
        List<Uri> u = Importer.shared(i);
        if (u.isEmpty()) return;
        pendingShared.addAll(u);
        event("shared", "{\"count\":" + pendingShared.size() + "}");
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (launching) {   // back from our own folder or file picker: not a reason to lock
            launching = false;
            return;
        }
        if (prompting) return;   // back from the phone's own PIN screen
        if (!locked && stoppedAt > 0 && SystemClock.elapsedRealtime() > graceUntil && prefs.getBoolean("lock", false) && canLock()
                && SystemClock.elapsedRealtime() - stoppedAt >= prefs.getInt("lockAfter", 0) * 1000L) {
            locked = true;
            autoPrompt = true;
            cover.setVisibility(View.VISIBLE);
        }
        stoppedAt = 0;
    }

    @Override
    protected void onResume() {
        super.onResume();
        web.onResume();
        if (locked && autoPrompt) {   // ask once by itself; after that, tapping the screen asks again
            autoPrompt = false;
            cover.post(this::promptUnlock);
        }
        event("resume", "{}");
    }

    @Override
    protected void onPause() {
        super.onPause();
        event("pause", "{}");   // the page notes when you left (the week challenge's 10 minutes away)
        web.onPause();
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (!launching && !prompting && !locked) stoppedAt = SystemClock.elapsedRealtime();
    }

    @Override
    protected void onDestroy() {
        work.shutdownNow();
        net.shutdownNow();
        if (web != null) web.destroy();
        super.onDestroy();
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (locked) moveTaskToBack(true);
        else if (web.canGoBack()) web.goBack();
        else moveTaskToBack(true);
    }

    View makeCover() {
        FrameLayout f = new FrameLayout(this);
        f.setBackgroundColor(0xff0d1226);
        f.setClickable(true);
        TextView t = new TextView(this);
        t.setText("Night Gallery is locked\n\nTap to unlock");
        t.setTextColor(0xffe9ecf8);
        t.setTextSize(17);
        t.setGravity(Gravity.CENTER);
        f.addView(t, new FrameLayout.LayoutParams(-1, -1));
        f.setOnClickListener(v -> promptUnlock());
        return f;
    }

    boolean canLock() {
        KeyguardManager km = getSystemService(KeyguardManager.class);
        return km != null && km.isDeviceSecure();
    }

    interface Result {
        void done(boolean ok);
    }

    void promptUnlock() {
        if (!locked || prompting) return;
        if (!canLock()) {   // the phone's screen lock was removed: nothing left to check against
            prefs.edit().putBoolean("lock", false).apply();
            unlock();
            return;
        }
        authenticate(ok -> {
            if (ok) unlock();
        });
    }

    void unlock() {
        locked = false;
        stoppedAt = 0;
        cover.setVisibility(View.GONE);
    }

    @SuppressWarnings("deprecation")
    void authenticate(Result r) {
        if (prompting || !canLock()) {
            r.done(false);
            return;
        }
        prompting = true;
        BiometricPrompt.Builder b = new BiometricPrompt.Builder(this).setTitle("Unlock Night Gallery");
        if (Build.VERSION.SDK_INT >= 30) {
            b.setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_WEAK | BiometricManager.Authenticators.DEVICE_CREDENTIAL);
        } else {
            b.setDeviceCredentialAllowed(true);
        }
        try {
            b.build().authenticate(new CancellationSignal(), getMainExecutor(), new BiometricPrompt.AuthenticationCallback() {
                @Override
                public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult result) {
                    prompting = false;
                    r.done(true);
                }

                @Override
                public void onAuthenticationError(int code, CharSequence msg) {
                    prompting = false;
                    r.done(false);
                }
            });
        } catch (Exception e) {
            prompting = false;
            r.done(false);
        }
    }

    // ---------- insets, immersive, haptics ----------

    @SuppressWarnings("deprecation")
    void readInsets(View root, WindowInsets in) {
        float d = getResources().getDisplayMetrics().density;
        int t, b, l, r, ime;
        if (Build.VERSION.SDK_INT >= 30) {
            android.graphics.Insets i = in.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            t = i.top;
            b = i.bottom;
            l = i.left;
            r = i.right;
            ime = in.getInsets(WindowInsets.Type.ime()).bottom;
        } else {
            t = in.getSystemWindowInsetTop();
            b = in.getSystemWindowInsetBottom();
            l = in.getSystemWindowInsetLeft();
            r = in.getSystemWindowInsetRight();
            DisplayCutout c = in.getDisplayCutout();
            if (c != null) {
                t = Math.max(t, c.getSafeInsetTop());
                l = Math.max(l, c.getSafeInsetLeft());
                r = Math.max(r, c.getSafeInsetRight());
            }
            ime = b > root.getHeight() / 5 ? b : 0;   // on Android 10 the keyboard shows up as a very tall bottom inset
        }
        // While the keyboard is open, shrink the page above it so the field being typed in stays visible.
        root.setPadding(0, 0, 0, ime);
        String json = String.format(Locale.US, "{\"top\":%.1f,\"bottom\":%.1f,\"left\":%.1f,\"right\":%.1f}", t / d, ime > 0 ? 0f : b / d, l / d, r / d);
        if (!json.equals(insetsJson)) {
            insetsJson = json;
            event("insets", json);
        }
    }

    @SuppressWarnings("deprecation")
    void immersive(boolean on) {
        Window w = getWindow();
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController c = w.getInsetsController();
            if (c == null) return;
            if (on) {
                c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                c.hide(WindowInsets.Type.systemBars());
            } else {
                c.show(WindowInsets.Type.systemBars());
            }
        } else {
            int base = View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION;
            w.getDecorView().setSystemUiVisibility(on ? base | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_FULLSCREEN : base);
        }
    }

    @SuppressWarnings("deprecation")
    void haptic(String kind) {
        Vibrator v = null;
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                VibratorManager vm = getSystemService(VibratorManager.class);
                if (vm != null) v = vm.getDefaultVibrator();
            } else {
                v = (Vibrator) getSystemService(VIBRATOR_SERVICE);
            }
            if (v == null || !v.hasVibrator()) return;
            int effect;
            switch (kind == null ? "" : kind) {
                case "fav": effect = VibrationEffect.EFFECT_DOUBLE_CLICK; break;
                case "fin":
                case "hold": effect = VibrationEffect.EFFECT_HEAVY_CLICK; break;
                case "ast":
                case "tick": effect = VibrationEffect.EFFECT_TICK; break;
                default: effect = VibrationEffect.EFFECT_CLICK;
            }
            v.vibrate(VibrationEffect.createPredefined(effect));
        } catch (Exception ignored) {
        }
    }

    // ---------- talking back to the page ----------

    static String js(String s) {
        return JSONObject.quote(s == null ? "" : s).replace("\u2028", "\\u2028").replace("\u2029", "\\u2029");
    }

    static String err(Throwable e) {
        return "{\"error\":" + JSONObject.quote(e.getClass().getSimpleName() + (e.getMessage() != null ? ": " + e.getMessage() : "")) + "}";
    }

    void done(int id, String json) {
        String code = "window.__nativeDone&&window.__nativeDone(" + id + "," + js(json) + ")";
        runOnUiThread(() -> {
            if (web != null) web.evaluateJavascript(code, null);
        });
    }

    void event(String name, String json) {
        String code = "window.__nativeEvent&&window.__nativeEvent(" + js(name) + "," + js(json) + ")";
        runOnUiThread(() -> {
            if (web != null) web.evaluateJavascript(code, null);
        });
    }

    // ---------- the folder ----------

    Uri tree() {
        String t = prefs.getString("tree", null);
        return t == null ? null : Uri.parse(t);
    }

    boolean canWrite() {
        Uri t = tree();
        if (t == null) return false;
        for (UriPermission p : getContentResolver().getPersistedUriPermissions()) {
            if (p.getUri().equals(t) && p.isWritePermission()) return true;
        }
        return false;
    }

    boolean hasPermission(Uri tree) {
        for (UriPermission p : getContentResolver().getPersistedUriPermissions()) {
            if (p.getUri().equals(tree) && p.isReadPermission()) return true;
        }
        return false;
    }

    String folderJson(Uri tree) {
        String name = null;
        try {
            Uri doc = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree));
            try (Cursor c = getContentResolver().query(doc, new String[]{Document.COLUMN_DISPLAY_NAME}, null, null, null)) {
                if (c != null && c.moveToFirst()) name = c.getString(0);
            }
        } catch (Exception ignored) {
        }
        if (name == null || name.isEmpty()) {
            String id = DocumentsContract.getTreeDocumentId(tree);
            name = id.substring(Math.max(id.lastIndexOf('/'), id.lastIndexOf(':')) + 1);
            if (name.isEmpty()) name = "Folder";
        }
        try {
            return new JSONObject().put("uri", tree.toString()).put("name", name).toString();
        } catch (Exception e) {
            return "null";
        }
    }

    Uri docUri(String doc) {
        Uri t = tree();
        if (t == null) throw new IllegalStateException("no folder");
        return DocumentsContract.buildDocumentUriUsingTree(t, doc);
    }

    static String ext(String name) {
        int i = name.lastIndexOf('.');
        return i > 0 ? name.substring(i + 1).toLowerCase(Locale.ROOT) : "";
    }

    JSONArray listFolder(Uri tree) throws Exception {
        JSONArray out = new JSONArray();
        walk(tree, DocumentsContract.getTreeDocumentId(tree), "", out, 0);
        return out;
    }

    void walk(Uri tree, String docId, String path, JSONArray out, int depth) throws Exception {
        if (depth > 16) return;
        Uri kids = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId);
        String[] cols = {Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED};
        List<String[]> dirs = new ArrayList<>();
        try (Cursor c = getContentResolver().query(kids, cols, null, null, null)) {
            if (c == null) return;
            while (c.moveToNext()) {
                String id = c.getString(0), name = c.getString(1), mime = c.getString(2);
                if (id == null || name == null || name.startsWith(".")) continue;
                if (Document.MIME_TYPE_DIR.equals(mime)) {
                    dirs.add(new String[]{id, path.isEmpty() ? name : path + "/" + name});
                } else if (MIME.containsKey(ext(name))) {
                    out.put(new JSONArray().put(id).put(path).put(name).put(c.isNull(3) ? 0 : c.getLong(3)).put(c.isNull(4) ? 0 : c.getLong(4)).put(docId));
                }
            }
        }
        for (String[] d : dirs) walk(tree, d[0], d[1], out, depth + 1);
    }

    // ---------- trash and hiding from other gallery apps ----------

    String rootId() {
        return DocumentsContract.getTreeDocumentId(tree());
    }

    /** Child document ids of a folder, by display name. */
    Map<String, String> children(String parentId) throws Exception {
        Map<String, String> out = new HashMap<>();
        Uri kids = DocumentsContract.buildChildDocumentsUriUsingTree(tree(), parentId);
        try (Cursor c = getContentResolver().query(kids, new String[]{Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME}, null, null, null)) {
            if (c != null) while (c.moveToNext()) if (c.getString(1) != null) out.put(c.getString(1), c.getString(0));
        }
        return out;
    }

    String[] describe(String doc) throws Exception {   // display name and MIME type, or null if it's gone
        try (Cursor c = getContentResolver().query(docUri(doc), new String[]{Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE}, null, null, null)) {
            if (c != null && c.moveToFirst()) return new String[]{c.getString(0), c.getString(1)};
        } catch (Exception e) {
            return null;
        }
        return null;
    }

    String trashDir(boolean create) throws Exception {
        String root = rootId(), id = children(root).get(".trash");
        if (id == null && create) {
            Uri made = DocumentsContract.createDocument(getContentResolver(), docUri(root), Document.MIME_TYPE_DIR, ".trash");
            if (made == null) throw new IOException("can't make the trash folder");
            id = DocumentsContract.getDocumentId(made);
            try {   // keeps other gallery apps out of the trash too
                DocumentsContract.createDocument(getContentResolver(), made, "application/octet-stream", ".nomedia");
            } catch (Exception ignored) {
            }
        }
        return id;
    }

    static String unique(String name, Set<String> taken) {
        if (!taken.contains(name)) return name;
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name, ext = dot > 0 ? name.substring(dot) : "";
        for (int i = 2; ; i++) {
            String n = base + " (" + i + ")" + ext;
            if (!taken.contains(n)) return n;
        }
    }

    Uri rename(Uri u, String name) throws Exception {
        Uri r = DocumentsContract.renameDocument(getContentResolver(), u, name);
        return r != null ? r : u;
    }

    /** Moves a file into another folder of the tree under a name that's free there; answers {doc, name}. */
    String moveInto(String doc, String parent, String target, String wanted) throws Exception {
        String[] d = describe(doc);
        if (d == null) throw new IOException("the file is gone");
        String finalName = unique(wanted == null || wanted.isEmpty() ? d[0] : wanted, children(target).keySet());
        Uri src = docUri(doc);
        boolean renameAfter = false;
        if (!d[0].equals(finalName)) {
            Set<String> here = parent == null || parent.isEmpty() ? Collections.emptySet() : children(parent).keySet();
            if (!here.contains(finalName)) src = rename(src, finalName);
            else {   // the wanted name is taken where the file is now: move it under a temporary name first
                src = rename(src, "moving-" + Long.toHexString(System.nanoTime()) + "-" + finalName);
                renameAfter = true;
            }
        }
        Uri moved = null;
        if (parent != null && !parent.isEmpty()) {
            try {
                moved = DocumentsContract.moveDocument(getContentResolver(), src, docUri(parent), docUri(target));
            } catch (Exception e) {
                moved = null;
            }
        }
        if (moved == null) {   // a storage provider that can't move: copy, then delete the original
            String[] now = describe(DocumentsContract.getDocumentId(src));
            Uri made = DocumentsContract.createDocument(getContentResolver(), docUri(target), d[1] != null ? d[1] : "application/octet-stream", now != null ? now[0] : finalName);
            if (made == null) throw new IOException("can't copy the file");
            try (InputStream in = getContentResolver().openInputStream(src); OutputStream out = getContentResolver().openOutputStream(made)) {
                if (in == null || out == null) throw new IOException("can't copy the file");
                byte[] buf = new byte[1 << 16];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
            DocumentsContract.deleteDocument(getContentResolver(), src);
            moved = made;
        }
        if (renameAfter) moved = rename(moved, finalName);
        String id = DocumentsContract.getDocumentId(moved);
        String[] after = describe(id);
        return new JSONObject().put("doc", id).put("name", after != null ? after[0] : finalName).toString();
    }

    String restore(String doc, String parent, String name) throws Exception {
        String target = parent;
        if (target == null || target.isEmpty() || describe(target) == null) target = rootId();   // its folder is gone: back to the top
        return moveInto(doc, trashDir(false), target, name);
    }

    String listTrash() throws Exception {
        JSONArray out = new JSONArray();
        String t = trashDir(false);
        if (t == null) return out.toString();
        Uri kids = DocumentsContract.buildChildDocumentsUriUsingTree(tree(), t);
        String[] cols = {Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED};
        try (Cursor c = getContentResolver().query(kids, cols, null, null, null)) {
            if (c != null) while (c.moveToNext()) {
                String name = c.getString(1);
                if (name == null || name.startsWith(".")) continue;
                out.put(new JSONArray().put(c.getString(0)).put(name).put(c.isNull(2) ? 0 : c.getLong(2)).put(c.isNull(3) ? 0 : c.getLong(3)));
            }
        }
        return out.toString();
    }

    String deleteDocs(String json) throws Exception {
        JSONArray ids = new JSONArray(json), gone = new JSONArray();
        for (int i = 0; i < ids.length(); i++) {
            String doc = ids.getString(i);
            try {
                if (describe(doc) == null || DocumentsContract.deleteDocument(getContentResolver(), docUri(doc))) gone.put(doc);
            } catch (Exception e) {
                if (describe(doc) == null) gone.put(doc);
            }
        }
        return gone.toString();
    }

    boolean noMedia() {
        try {
            return children(rootId()).containsKey(".nomedia");
        } catch (Exception e) {
            return false;
        }
    }

    void setNoMedia(boolean on) throws Exception {
        String root = rootId(), marker = children(root).get(".nomedia");
        if (on && marker == null) {
            if (DocumentsContract.createDocument(getContentResolver(), docUri(root), "application/octet-stream", ".nomedia") == null) throw new IOException("can't add the marker file");
        } else if (!on && marker != null) {
            DocumentsContract.deleteDocument(getContentResolver(), docUri(marker));
        }
        rescanMedia();
    }

    /** Asks Android to look at the folder again, so gallery apps notice it's hidden or back. Phone storage only. */
    void rescanMedia() {
        try {
            Uri t = tree();
            if (t == null || !"com.android.externalstorage.documents".equals(t.getAuthority())) return;
            String id = rootId();
            int c = id.indexOf(':');
            if (c < 0) return;
            String vol = id.substring(0, c), rel = id.substring(c + 1);
            @SuppressWarnings("deprecation")
            String base = "primary".equalsIgnoreCase(vol) ? Environment.getExternalStorageDirectory().getAbsolutePath() : "/storage/" + vol;
            String dir = rel.isEmpty() ? base : base + "/" + rel;
            List<String> paths = new ArrayList<>();
            paths.add(dir);
            JSONArray rows = listFolder(t);
            for (int i = 0; i < rows.length(); i++) {
                JSONArray r = rows.getJSONArray(i);
                String p = r.getString(1);
                paths.add(dir + (p.isEmpty() ? "" : "/" + p) + "/" + r.getString(2));
            }
            MediaScannerConnection.scanFile(this, paths.toArray(new String[0]), null, null);
        } catch (Exception ignored) {
        }
    }

    String md5(String doc) throws Exception {
        MessageDigest md = MessageDigest.getInstance("MD5");
        byte[] buf = new byte[1 << 16];
        try (InputStream in = getContentResolver().openInputStream(docUri(doc))) {
            if (in == null) throw new IOException("can't open");
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        }
        StringBuilder sb = new StringBuilder();
        for (byte x : md.digest()) sb.append(String.format(Locale.US, "%02x", x & 0xff));
        return sb.toString();
    }

    String saveDownload(String name, String mime, String b64) throws Exception {
        ContentValues v = new ContentValues();
        v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        v.put(MediaStore.MediaColumns.MIME_TYPE, mime);
        v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
        v.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
        if (uri == null) throw new IOException("can't create the file");
        try (OutputStream out = getContentResolver().openOutputStream(uri)) {
            if (out == null) throw new IOException("can't write the file");
            out.write(Base64.decode(b64, Base64.DEFAULT));
        }
        v.clear();
        v.put(MediaStore.MediaColumns.IS_PENDING, 0);
        getContentResolver().update(uri, v, null, null);
        String saved = name;
        try (Cursor c = getContentResolver().query(uri, new String[]{MediaStore.MediaColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst() && c.getString(0) != null) saved = c.getString(0);
        }
        return new JSONObject().put("name", saved).toString();
    }

    // ---------- other websites ----------

    static boolean netHostOk(String host) {
        if (host == null) return false;
        host = host.toLowerCase(Locale.ROOT);
        for (String h : NET_HOSTS) if (host.equals(h) || host.endsWith("." + h)) return true;
        return false;
    }

    static byte[] readAll(InputStream in, int max) throws IOException {
        if (in == null) return new byte[0];
        try (InputStream s = in) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = s.read(buf)) > 0) {
                bo.write(buf, 0, n);
                if (bo.size() > max) break;
            }
            return bo.toByteArray();
        }
    }

    String netRequest(String json) {
        try {
            JSONObject o = new JSONObject(json);
            String url = o.getString("url");
            Uri u = Uri.parse(url);
            if (!"https".equals(u.getScheme()) || !netHostOk(u.getHost())) return "{\"status\":0,\"error\":\"That site isn't allowed\"}";
            boolean post = "POST".equalsIgnoreCase(o.optString("method", "GET"));
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(15000);
            c.setReadTimeout(40000);
            c.setRequestProperty("User-Agent", UA);
            c.setRequestProperty("Accept", "application/json, */*");
            JSONObject h = o.optJSONObject("headers");
            if (h != null) {
                for (java.util.Iterator<String> it = h.keys(); it.hasNext(); ) {
                    String k = it.next();
                    if (k.equalsIgnoreCase("user-agent") || k.equalsIgnoreCase("accept")) c.setRequestProperty(k, h.optString(k));
                }
            }
            JSONObject f = o.optJSONObject("file");
            if (f != null) {
                byte[] raw = Base64.decode(f.optString("b64", ""), Base64.DEFAULT);
                byte[] rnd = new byte[12];
                new SecureRandom().nextBytes(rnd);
                StringBuilder bd = new StringBuilder("----gallery");
                for (byte x : rnd) bd.append(String.format(Locale.US, "%02x", x & 0xff));
                String boundary = bd.toString();
                String head = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + clean(f.optString("field"), "file") + "\"; filename=\""
                        + clean(f.optString("name"), "image.jpg") + "\"\r\nContent-Type: " + clean(f.optString("type"), "application/octet-stream") + "\r\n\r\n";
                c.setDoOutput(true);
                c.setRequestMethod("POST");
                c.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
                try (OutputStream out = c.getOutputStream()) {
                    out.write(head.getBytes(StandardCharsets.UTF_8));
                    out.write(raw);
                    out.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
                }
            } else if (post) {
                c.setDoOutput(true);
                c.setRequestMethod("POST");
                c.getOutputStream().close();
            }
            int code = c.getResponseCode();
            byte[] body = readAll(code >= 400 ? c.getErrorStream() : c.getInputStream(), 4 << 20);
            JSONObject headers = new JSONObject();
            if (c.getContentType() != null) headers.put("content-type", c.getContentType());
            if (c.getHeaderField("Retry-After") != null) headers.put("retry-after", c.getHeaderField("Retry-After"));
            c.disconnect();
            return new JSONObject().put("status", code).put("headers", headers).put("body", new String(body, StandardCharsets.UTF_8)).toString();
        } catch (Exception e) {
            return "{\"status\":0,\"error\":" + JSONObject.quote(e.getClass().getSimpleName()) + "}";
        }
    }

    static String clean(String v, String d) {
        String s = v == null ? "" : v.replaceAll("[^A-Za-z0-9_./+-]", "");
        if (s.length() > 80) s = s.substring(0, 80);
        return s.isEmpty() ? d : s;
    }

    // ---------- requests from the page ----------

    static String reason(int code) {
        switch (code) {
            case 200: return "OK";
            case 206: return "Partial Content";
            case 404: return "Not Found";
            case 416: return "Range Not Satisfiable";
            case 429: return "Too Many Requests";
            case 500: return "Internal Server Error";
            case 502: return "Bad Gateway";
            default: return "Status " + code;
        }
    }

    static Map<String, String> noStore() {
        Map<String, String> h = new HashMap<>();
        h.put("Cache-Control", "no-store");
        return h;
    }

    static WebResourceResponse text(int code, String mime, String body) {
        return new WebResourceResponse(mime, "utf-8", code, reason(code), noStore(), new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
    }

    static String header(Map<String, String> h, String name) {
        if (h == null) return null;
        for (Map.Entry<String, String> e : h.entrySet()) if (e.getKey() != null && e.getKey().equalsIgnoreCase(name)) return e.getValue();
        return null;
    }

    WebResourceResponse page() throws IOException {
        return new WebResourceResponse("text/html", "utf-8", 200, "OK", noStore(), getAssets().open("index.html"));
    }

    WebResourceResponse media(String doc, Map<String, String> reqHeaders) throws Exception {
        AssetFileDescriptor afd = getContentResolver().openAssetFileDescriptor(docUri(doc), "r");
        if (afd == null) return text(404, "text/plain", "missing");
        long size = afd.getLength();
        if (size < 0) size = afd.getParcelFileDescriptor().getStatSize();
        FileInputStream in = afd.createInputStream();
        String mime = MIME.getOrDefault(ext(doc), "application/octet-stream");
        Map<String, String> h = noStore();
        h.put("Accept-Ranges", "bytes");
        String range = header(reqHeaders, "Range");
        if (range != null && range.startsWith("bytes=") && size > 0) {
            String spec = range.substring(6).split(",")[0].trim();
            long start, end;
            try {
                int dash = spec.indexOf('-');
                String a = spec.substring(0, dash).trim(), b = spec.substring(dash + 1).trim();
                if (a.isEmpty()) {   // the last N bytes
                    start = Math.max(0, size - Long.parseLong(b));
                    end = size - 1;
                } else {
                    start = Long.parseLong(a);
                    end = b.isEmpty() ? size - 1 : Math.min(Long.parseLong(b), size - 1);
                }
            } catch (Exception e) {
                start = 0;
                end = size - 1;
            }
            if (start >= size || start > end) {
                in.close();
                h.put("Content-Range", "bytes */" + size);
                return new WebResourceResponse(mime, null, 416, reason(416), h, new ByteArrayInputStream(new byte[0]));
            }
            long skipped = 0;
            while (skipped < start) {
                long n = in.skip(start - skipped);
                if (n <= 0) break;
                skipped += n;
            }
            long len = end - start + 1;
            h.put("Content-Range", "bytes " + start + "-" + end + "/" + size);
            h.put("Content-Length", String.valueOf(len));
            return new WebResourceResponse(mime, null, 206, reason(206), h, new Limited(in, len));
        }
        if (size >= 0) h.put("Content-Length", String.valueOf(size));
        return new WebResourceResponse(mime, null, 200, "OK", h, in);
    }

    /** Reads at most len bytes of the stream (the part of the file a Range request asked for). */
    static class Limited extends InputStream {
        final InputStream in;
        long left;

        Limited(InputStream in, long len) {
            this.in = in;
            this.left = len;
        }

        @Override
        public int read() throws IOException {
            if (left <= 0) return -1;
            int b = in.read();
            if (b >= 0) left--;
            return b;
        }

        @Override
        public int read(byte[] buf, int off, int len) throws IOException {
            if (left <= 0) return -1;
            int n = in.read(buf, off, (int) Math.min(len, left));
            if (n > 0) left -= n;
            return n;
        }

        @Override
        public int available() throws IOException {
            return (int) Math.min(in.available(), left);
        }

        @Override
        public void close() throws IOException {
            in.close();
        }
    }

    WebResourceResponse thumb(String doc, boolean full) {
        Bitmap bmp = null;
        long durMs = 0;
        String mime = MIME.getOrDefault(ext(doc), "");
        try {
            Uri uri = docUri(doc);
            if (mime.startsWith("video/")) {
                MediaMetadataRetriever m = new MediaMetadataRetriever();
                try {
                    m.setDataSource(this, uri);
                    String d = m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                    durMs = d != null ? Long.parseLong(d) : 0;
                    long at = durMs > 0 ? Math.min(500_000L, durMs * 100L) : 100_000L;
                    int vw = num(m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH));
                    int vh = num(m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
                    int rot = num(m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION));
                    int target = full ? 640 : 480;
                    if (vw > 0 && vh > 0) {
                        float k = Math.min(1f, (float) target / Math.max(vw, vh));
                        bmp = m.getScaledFrameAtTime(at, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, Math.max(1, Math.round(vw * k)), Math.max(1, Math.round(vh * k)));
                    }
                    if (bmp == null) bmp = m.getFrameAtTime(at, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
                    // Some phones hand back the frame unrotated; turn it if its shape doesn't match the video's.
                    if (bmp != null && (rot == 90 || rot == 270) && vw > vh && bmp.getWidth() > bmp.getHeight()) {
                        Matrix mx = new Matrix();
                        mx.postRotate(rot);
                        bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.getWidth(), bmp.getHeight(), mx, true);
                    }
                } finally {
                    try {
                        m.release();
                    } catch (Exception ignored) {
                    }
                }
            } else {
                final int target = full ? 640 : 320;
                ImageDecoder.Source src = ImageDecoder.createSource(getContentResolver(), uri);
                bmp = ImageDecoder.decodeBitmap(src, (dec, info, s) -> {
                    int w = info.getSize().getWidth(), h = info.getSize().getHeight();
                    int edge = full ? Math.max(w, h) : w, sample = 1;
                    while (edge / (sample * 2) >= target) sample *= 2;
                    dec.setTargetSampleSize(sample);
                    dec.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                });
            }
        } catch (Throwable e) {
            bmp = null;
        }
        if (bmp == null) return text(404, "text/plain", "no thumbnail");
        Bitmap out;
        if (full) {
            float k = Math.min(1f, 640f / Math.max(bmp.getWidth(), bmp.getHeight()));
            out = k < 1 ? Bitmap.createScaledBitmap(bmp, Math.max(1, Math.round(bmp.getWidth() * k)), Math.max(1, Math.round(bmp.getHeight() * k)), true) : bmp;
        } else {   // 320 wide, at most 480 tall (the middle of very tall pictures), like the page makes them
            int w = 320, h = Math.max(1, Math.round(320f * bmp.getHeight() / bmp.getWidth()));
            Bitmap scaled = Bitmap.createScaledBitmap(bmp, w, h, true);
            out = h > 480 ? Bitmap.createBitmap(scaled, 0, (h - 480) / 2, w, 480) : scaled;
        }
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        out.compress(Bitmap.CompressFormat.JPEG, full ? 86 : 80, bo);
        Map<String, String> h = noStore();
        if (durMs > 0) h.put("X-Duration", String.format(Locale.US, "%.2f", durMs / 1000.0));
        h.put("Access-Control-Expose-Headers", "X-Duration");
        return new WebResourceResponse("image/jpeg", null, 200, "OK", h, new ByteArrayInputStream(bo.toByteArray()));
    }

    static int num(String s) {
        try {
            return s == null ? 0 : Integer.parseInt(s.trim());
        } catch (Exception e) {
            return 0;
        }
    }

    WebResourceResponse r34(Uri u, Map<String, String> reqHeaders) {
        Uri.Builder b = Uri.parse("https://api.rule34.xxx/index.php").buildUpon();
        for (String k : u.getQueryParameterNames()) {
            if (!R34_PARAMS.contains(k)) continue;
            String v = u.getQueryParameter(k);
            if (v != null) b.appendQueryParameter(k, v);
        }
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(b.build().toString()).openConnection();
            c.setConnectTimeout(15000);
            c.setReadTimeout(25000);
            String ua = header(reqHeaders, "User-Agent");
            c.setRequestProperty("User-Agent", ua != null ? ua : UA);
            c.setRequestProperty("Accept", "application/json, text/plain, */*");
            int code = c.getResponseCode();
            byte[] body = readAll(code >= 400 ? c.getErrorStream() : c.getInputStream(), 8 << 20);
            if (code < 200 || (code >= 300 && code < 400) || code > 599) code = 502;
            Map<String, String> h = noStore();
            String retry = c.getHeaderField("Retry-After");
            if (retry != null) h.put("Retry-After", retry);
            String ct = c.getContentType();
            String mime = ct != null ? ct.split(";")[0].trim() : "text/plain";
            return new WebResourceResponse(mime, "utf-8", code, reason(code), h, new ByteArrayInputStream(body));
        } catch (Exception e) {
            return text(502, "application/json", "{\"helper_error\":\"" + e.getClass().getSimpleName() + "\"}");
        } finally {
            if (c != null) c.disconnect();
        }
    }

    class Client extends WebViewClient {
        @Override
        public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest req) {
            Uri u = req.getUrl();
            if (!HOST.equals(u.getHost())) return null;
            String path = u.getEncodedPath() == null ? "/" : u.getEncodedPath();
            try {
                if (path.equals("/") || path.equals("/index.html")) return page();
                if (path.startsWith("/media/")) return media(Uri.decode(path.substring(7)), req.getRequestHeaders());
                if (path.startsWith("/thumb/")) return thumb(Uri.decode(path.substring(7)), "1".equals(u.getQueryParameter("full")));
                if (path.equals("/api/r34")) return r34(u, req.getRequestHeaders());
                return text(404, "text/plain", "Not found");
            } catch (Throwable e) {
                return text(500, "text/plain", String.valueOf(e));
            }
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
            Uri u = req.getUrl();
            if (HOST.equals(u.getHost())) return false;
            String scheme = u.getScheme();
            if ("http".equals(scheme) || "https".equals(scheme)) {   // post and source links open in the browser
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, u));
                } catch (Exception ignored) {
                }
            }
            return true;
        }

        @Override
        public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
            recreate();   // the page's process ran out of memory or crashed: start it again instead of closing
            return true;
        }
    }

    class Chrome extends WebChromeClient {
        @Override
        public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> cb, FileChooserParams params) {
            if (fileCb != null) fileCb.onReceiveValue(null);
            fileCb = cb;
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            launching = true;
            try {
                startActivityForResult(i, REQ_FILE);
                return true;
            } catch (Exception e) {
                launching = false;
                fileCb = null;
                return false;
            }
        }

        @Override
        public Bitmap getDefaultVideoPoster() {   // otherwise videos show a grey play button before their first frame
            return Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888);
        }

        @Override
        public boolean onConsoleMessage(ConsoleMessage m) {
            Log.d("NightGallery", m.message() + " (" + m.lineNumber() + ")");
            return true;
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_TREE) {
            int id = pickId;
            pickId = -1;
            Uri tree = res == RESULT_OK && data != null ? data.getData() : null;
            if (tree == null) {
                done(id, "null");
                return;
            }
            try {   // read and write, so deleting and hiding work; read only if that's all that was given
                getContentResolver().takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            } catch (Exception e) {
                try {
                    getContentResolver().takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                } catch (Exception ignored) {
                }
            }
            for (UriPermission p : getContentResolver().getPersistedUriPermissions()) {   // let go of folders chosen before
                if (!p.getUri().equals(tree)) {
                    try {
                        getContentResolver().releasePersistableUriPermission(p.getUri(), Intent.FLAG_GRANT_READ_URI_PERMISSION | (p.isWritePermission() ? Intent.FLAG_GRANT_WRITE_URI_PERMISSION : 0));
                    } catch (Exception ignored) {
                    }
                }
            }
            prefs.edit().putString("tree", tree.toString()).apply();
            done(id, folderJson(tree));
        } else if (req == REQ_IMPORT) {
            int id = importId;
            importId = -1;
            List<Uri> uris = new ArrayList<>();
            if (res == RESULT_OK && data != null) {
                if (data.getClipData() != null) {
                    for (int k = 0; k < data.getClipData().getItemCount(); k++) uris.add(data.getClipData().getItemAt(k).getUri());
                } else if (data.getData() != null) uris.add(data.getData());
            }
            if (uris.isEmpty()) {
                done(id, "null");
                return;
            }
            event("importing", "{\"count\":" + uris.size() + "}");
            final boolean move = importMove;
            work.execute(() -> done(id, Importer.copyIn(this, tree(), uris, move).toString()));
        } else if (req == REQ_FILE) {
            Uri u = res == RESULT_OK && data != null ? data.getData() : null;
            if (fileCb != null) fileCb.onReceiveValue(u == null ? null : new Uri[]{u});
            fileCb = null;
        }
    }

    // ---------- window.Android ----------

    class Bridge {
        @JavascriptInterface
        public String insets() {
            return insetsJson;
        }

        @JavascriptInterface
        public String info() {
            try {
                PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
                return new JSONObject().put("version", pi.versionName).put("sdk", Build.VERSION.SDK_INT).put("canLock", canLock()).put("canWrite", canWrite()).toString();
            } catch (Exception e) {
                return "{}";
            }
        }

        @JavascriptInterface
        public String savedFolder() {
            Uri t = tree();
            return t != null && hasPermission(t) ? folderJson(t) : "";
        }

        @JavascriptInterface
        public void pickFolder(int id) {
            runOnUiThread(() -> {
                pickId = id;
                launching = true;
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                Uri t = tree();
                if (t != null) {   // open the picker at the current folder, so choosing it again is one tap
                    try {
                        i.putExtra(DocumentsContract.EXTRA_INITIAL_URI, DocumentsContract.buildDocumentUriUsingTree(t, DocumentsContract.getTreeDocumentId(t)));
                    } catch (Exception ignored) {
                    }
                }
                try {
                    startActivityForResult(i, REQ_TREE);
                } catch (Exception e) {
                    launching = false;
                    pickId = -1;
                    done(id, err(e));
                }
            });
        }

        @JavascriptInterface
        public void listFolder(int id, String uri) {
            work.execute(() -> {
                try {
                    done(id, MainActivity.this.listFolder(Uri.parse(uri)).toString());
                } catch (Throwable e) {
                    done(id, err(e));
                }
            });
        }

        @JavascriptInterface
        public void md5(int id, String doc) {
            work.execute(() -> {
                try {
                    done(id, JSONObject.quote(MainActivity.this.md5(doc)));
                } catch (Throwable e) {
                    done(id, err(e));
                }
            });
        }

        @JavascriptInterface
        public void net(int id, String json) {
            net.execute(() -> done(id, netRequest(json)));
        }

        @JavascriptInterface
        public void saveFile(int id, String name, String mime, String b64) {
            work.execute(() -> {
                try {
                    done(id, saveDownload(name, mime, b64));
                } catch (Throwable e) {
                    done(id, err(e));
                }
            });
        }

        @JavascriptInterface
        public void trash(int id, String doc, String parent) {
            work.execute(() -> {
                try {
                    String r = moveInto(doc, parent, trashDir(true), null);
                    done(id, r);
                } catch (Throwable e) {
                    done(id, err(e));
                }
            });
        }

        @JavascriptInterface
        public void restore(int id, String doc, String parent, String name) {
            work.execute(() -> {
                try {
                    done(id, MainActivity.this.restore(doc, parent, name));
                } catch (Throwable e) {
                    done(id, err(e));
                }
            });
        }

        @JavascriptInterface
        public void listTrash(int id) {
            work.execute(() -> {
                try {
                    done(id, MainActivity.this.listTrash());
                } catch (Throwable e) {
                    done(id, err(e));
                }
            });
        }

        @JavascriptInterface
        public void deleteDocs(int id, String json) {
            work.execute(() -> {
                try {
                    done(id, MainActivity.this.deleteDocs(json));
                } catch (Throwable e) {
                    done(id, err(e));
                }
            });
        }

        @JavascriptInterface
        public String noMedia() {
            return tree() != null && MainActivity.this.noMedia() ? "true" : "false";
        }

        @JavascriptInterface
        public void setNoMedia(int id, boolean on) {
            work.execute(() -> {
                try {
                    MainActivity.this.setNoMedia(on);
                    done(id, "{\"ok\":true}");
                } catch (Throwable e) {
                    done(id, err(e));
                }
            });
        }

        @JavascriptInterface
        public void importFiles(int id, boolean move) {
            runOnUiThread(() -> {
                importId = id;
                importMove = move;
                launching = true;
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("*/*");
                i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"image/*", "video/*"});
                i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                try {
                    startActivityForResult(i, REQ_IMPORT);
                } catch (Exception e) {
                    launching = false;
                    importId = -1;
                    done(id, err(e));
                }
            });
        }

        @JavascriptInterface
        public String pendingShared() {
            return String.valueOf(pendingShared.size());
        }

        @JavascriptInterface
        public void importShared(int id) {
            work.execute(() -> {
                List<Uri> list;
                synchronized (pendingShared) {
                    list = new ArrayList<>(pendingShared);
                    pendingShared.clear();
                }
                done(id, Importer.copyIn(MainActivity.this, tree(), list, false).toString());
            });
        }

        @JavascriptInterface
        public void share(String doc) {
            runOnUiThread(() -> {
                try {
                    Uri u = docUri(doc);
                    String mime = getContentResolver().getType(u);
                    if (mime == null) mime = MIME.getOrDefault(ext(doc), "*/*");
                    Intent s = new Intent(Intent.ACTION_SEND);
                    s.setType(mime);
                    s.putExtra(Intent.EXTRA_STREAM, u);
                    s.setClipData(ClipData.newRawUri("", u));
                    s.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    graceUntil = SystemClock.elapsedRealtime() + 30000;   // a quick share isn't a reason to lock the app
                    startActivity(Intent.createChooser(s, null));
                } catch (Exception ignored) {
                }
            });
        }

        @JavascriptInterface
        public void haptic(String kind) {
            MainActivity.this.haptic(kind);
        }

        @JavascriptInterface
        public void keepAwake(boolean on) {
            runOnUiThread(() -> {
                if (on) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            });
        }

        @JavascriptInterface
        public void setImmersive(boolean on) {
            runOnUiThread(() -> immersive(on));
        }

        // "Rest now" on the rest screen: send the app to the background.
        @JavascriptInterface
        public void leave() {
            runOnUiThread(() -> moveTaskToBack(true));
        }

        // The video player's rotate button: "land" turns the screen sideways, anything else lets the phone decide again.
        @JavascriptInterface
        public void orient(String mode) {
            runOnUiThread(() -> setRequestedOrientation("land".equals(mode)
                ? android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                : android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED));
        }

        // Android 12 and up: the colors One UI picks from the wallpaper, so the app can match.
        @JavascriptInterface
        public String palette() {
            if (Build.VERSION.SDK_INT < 31) return null;
            try {
                int[] ids = {
                    android.R.color.system_accent1_100, android.R.color.system_accent1_200, android.R.color.system_accent1_300,
                    android.R.color.system_accent1_500, android.R.color.system_accent2_200, android.R.color.system_accent3_200,
                    android.R.color.system_neutral1_900, android.R.color.system_neutral2_800 };
                String[] names = { "a1_100", "a1_200", "a1_300", "a1_500", "a2_200", "a3_200", "n1_900", "n2_800" };
                JSONObject o = new JSONObject();
                for (int i = 0; i < ids.length; i++)
                    o.put(names[i], String.format("#%06X", 0xFFFFFF & MainActivity.this.getResources().getColor(ids[i], MainActivity.this.getTheme())));
                return o.toString();
            } catch (Exception e) {
                return null;
            }
        }

        @JavascriptInterface
        public void setSecure(boolean on) {
            prefs.edit().putBoolean("secure", on).apply();
            runOnUiThread(() -> {
                if (on) getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
                else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
            });
        }

        @JavascriptInterface
        public void setLock(boolean on, int after) {
            prefs.edit().putBoolean("lock", on).putInt("lockAfter", Math.max(0, after)).apply();
        }

        @JavascriptInterface
        public void authenticate(int id) {
            runOnUiThread(() -> MainActivity.this.authenticate(ok -> done(id, "{\"ok\":" + ok + "}")));
        }
    }
}
