package campus.cats;

import android.Manifest;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.res.Configuration;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.provider.MediaStore;
import android.provider.Settings;
import android.util.Base64;
import android.view.View;
import android.view.WindowInsets;
import android.webkit.*;
import android.widget.FrameLayout;
import android.widget.Toast;
import java.io.*;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import org.json.JSONException;
import org.json.JSONObject;

public final class MainActivity extends Activity {
    private static final String ENTRY = "/_app/index.html";
    private static final int CAMERA = 11, PICK = 12, EXPORT = 13, TAKE = 14, LOCATION = 15, UPDATE_PERMISSION = 16;
    private static final long MAX_APK_BYTES = 64L * 1024 * 1024;
    private WebView web;
    private volatile Uri origin;
    private Uri captureUri;
    private PermissionRequest cameraRequest;
    private GeolocationPermissions.Callback geoCallback;
    private String geoOrigin;
    private ValueCallback<Uri[]> chooser;
    private File exportFile;
    private boolean systemCamera;
    private volatile long hotOfflineUntil = 0L;
    private volatile HotShell hotShell;
    private volatile boolean updatingApk = false;
    private File pendingUpdate;
    private long bundledVersion;

    private static final class HotShell {
        final Uri origin;
        final long version;

        HotShell(Uri origin, long version) {
            this.origin = origin;
            this.version = version;
        }
    }

    private Uri defaultOrigin() {
        return Uri.parse(getString(getResources().getIdentifier("campus_origin", "string", getPackageName())));
    }
    private static Uri parseHttpsOrigin(String text) {
        if (text == null) return null;
        String trimmed = text.trim();
        if (trimmed.isEmpty()) return null;
        Uri u = Uri.parse(trimmed);
        if (!"https".equalsIgnoreCase(u.getScheme()) || u.getHost() == null || u.getHost().isEmpty()
            || u.getUserInfo() != null || u.getQuery() != null || u.getFragment() != null) return null;
        String p = u.getPath();
        if (p != null && !p.isEmpty() && !"/".equals(p)) return null;
        return Uri.parse("https://" + u.getEncodedAuthority());
    }
    private Uri resolveOrigin() {
        String custom = getSharedPreferences("campuscats", MODE_PRIVATE).getString("origin", null);
        Uri parsed = parseHttpsOrigin(custom);
        return parsed != null ? parsed : defaultOrigin();
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        origin = resolveOrigin();
        bundledVersion = getPackageVersion();
        web = new WebView(this);
        boolean night = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        int surfaceColor = night ? Color.rgb(15, 31, 27) : Color.rgb(247, 246, 238);
        web.setBackgroundColor(surfaceColor);
        getWindow().setStatusBarColor(surfaceColor);
        getWindow().setNavigationBarColor(surfaceColor);
        if (!night) {
            web.setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        }
        FrameLayout screen = new FrameLayout(this);
        screen.setBackgroundColor(surfaceColor);
        screen.addView(web);
        if (android.os.Build.VERSION.SDK_INT >= 35) {
            screen.setOnApplyWindowInsetsListener((v, insets) -> {
                android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                v.setPadding(bars.left,bars.top,bars.right,bars.bottom);
                return WindowInsets.CONSUMED;
            });
        }
        setContentView(screen);
        WebSettings settings = web.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setGeolocationEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        CookieManager.getInstance().setAcceptCookie(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(web,false);
        web.setWebViewClient(new LocalClient());
        web.setWebChromeClient(new Chrome());
        String page = state == null ? null : state.getString("page");
        if (state != null && state.getString("export") != null)
            exportFile = new File(getCacheDir(), new File(state.getString("export")).getName());
        if (state != null && state.getString("pendingUpdate") != null)
            pendingUpdate = new File(CaptureFile.updatesFolder(this), new File(state.getString("pendingUpdate")).getName());
        web.loadUrl(page != null && isEntry(Uri.parse(page)) ? page : origin + ENTRY);
    }

    private boolean trusted(Uri url) {
        return trusted(url, origin);
    }
    private static boolean trusted(Uri url, Uri expectedOrigin) {
        return url != null && "https".equals(url.getScheme()) && expectedOrigin.getEncodedAuthority().equals(url.getEncodedAuthority());
    }
    private static boolean isAmapHost(Uri url) {
        if (url == null || !"https".equalsIgnoreCase(url.getScheme())) return false;
        String host = url.getHost();
        if (host == null) return false;
        String lower = host.toLowerCase(java.util.Locale.ROOT);
        return lower.equals("amap.com") || lower.endsWith(".amap.com")
            || lower.equals("autonavi.com") || lower.endsWith(".autonavi.com");
    }
    private boolean isEntry(Uri url) { return trusted(url) && ENTRY.equals(url.getPath()); }

    private static WebResourceResponse missing() {
        return new WebResourceResponse("text/plain","UTF-8",404,"Not Found",null,new ByteArrayInputStream(new byte[0]));
    }
    private class LocalClient extends WebViewClient {
        @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            return !isEntry(request.getUrl());
        }
        @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
            Uri uri = request.getUrl();
            Uri webOrigin = origin;
            if (!request.isForMainFrame() && isAmapHost(uri)) return null;
            String path = uri.getEncodedPath();
            if (!trusted(uri, webOrigin) || path == null) return missing();
            if (!request.isForMainFrame() && (path.startsWith("/api/") || path.startsWith("/media/")
                    || path.startsWith("/_AMapService/"))) return null;
            String name = ENTRY.equals(path) ? "index.html" : path.substring(1);
            if (!"GET".equals(request.getMethod()) || !name.matches("(?:assets/)?[A-Za-z0-9_-]+\\.[A-Za-z0-9]+")) return missing();
            String mime;
            if (name.endsWith(".js")) mime = "text/javascript";
            else if (name.endsWith(".html")) mime = "text/html";
            else if (name.endsWith(".css")) mime = "text/css";
            else if (name.endsWith(".jpg")) mime = "image/jpeg";
            else if (name.endsWith(".png")) mime = "image/png";
            else if (name.endsWith(".webmanifest")) mime = "application/manifest+json";
            else return missing();
            try {
                InputStream stream = openWebResource(webOrigin, name);
                WebResourceResponse res = new WebResourceResponse(mime, mime.startsWith("image/") ? null : "UTF-8", stream);
                if (name.equals("index.html")) {
                    java.util.Map<String, String> hdrs = new java.util.HashMap<>();
                    hdrs.put("Referrer-Policy", "strict-origin-when-cross-origin");
                    hdrs.put("Content-Security-Policy",
                        "default-src 'self'; script-src 'self' 'unsafe-inline' 'unsafe-eval' https://*.amap.com https://*.autonavi.com https://*.is.autonavi.com; worker-src 'self' blob:; child-src blob:; font-src 'self' data: https://*.amap.com https://*.autonavi.com; style-src 'self' 'unsafe-inline' https://*.amap.com https://*.autonavi.com; img-src 'self' data: blob: https://*.amap.com https://*.autonavi.com https://*.is.autonavi.com; media-src 'self' blob:; connect-src 'self' blob: data: https://*.amap.com https://*.autonavi.com https://*.is.autonavi.com; frame-src 'none'; object-src 'none'; base-uri 'none'");
                    res.setResponseHeaders(hdrs);
                }
                return res;
            } catch (IOException ex) { return missing(); }
        }
    }

    private byte[] fetchWebResource(Uri webOrigin, String name) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(webOrigin + "/" + name).openConnection();
        try {
            conn.setConnectTimeout(2500);
            conn.setReadTimeout(4000);
            conn.setUseCaches(false);
            conn.setInstanceFollowRedirects(false);
            conn.setRequestProperty("Cache-Control", "no-cache");
            if (conn.getResponseCode() != 200) return new byte[0];
            try (InputStream in = conn.getInputStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
                return out.toByteArray();
            }
        } finally {
            conn.disconnect();
        }
    }

    private InputStream openWebResource(Uri webOrigin, String name) throws IOException {
        if ("android-files.js".equals(name)) {
            return getAssets().open(name);
        }
        if ("index.html".equals(name)) {
            hotShell = null;
            hotOfflineUntil = 0L;
            try {
                // A previous server deployment must never replace the newer bundled shell.
                byte[] versionData = fetchWebResource(webOrigin, "api/app/version");
                long version = new JSONObject(new String(versionData, StandardCharsets.UTF_8)).optLong("version_code");
                if (version >= bundledVersion && version > 0) {
                    String html = new String(fetchWebResource(webOrigin, name), StandardCharsets.UTF_8);
                    if (!html.isEmpty() && origin.equals(webOrigin)) {
                        if (!html.contains("android-files.js")) {
                            html = html.replace("</head>", "<script type=\"module\" src=\"/android-files.js\"></script></head>");
                        }
                        hotShell = new HotShell(webOrigin, version);
                        return new ByteArrayInputStream(html.getBytes(StandardCharsets.UTF_8));
                    }
                }
            } catch (IOException | JSONException ignored) {
                // The complete shell shipped in the APK is available offline.
            }
            return getAssets().open(name);
        }
        HotShell shell = hotShell;
        if (shell == null || !shell.origin.equals(webOrigin)) return getAssets().open(name);

        File hotDir = new File(getCacheDir(), "web_hot/" + Uri.encode(webOrigin.toString()) + "/" + shell.version);
        File cached = new File(hotDir, name);
        if (System.currentTimeMillis() >= hotOfflineUntil) {
            try {
                byte[] data = fetchWebResource(webOrigin, name);
                if (data.length > 0) {
                    File parent = cached.getParentFile();
                    if (parent.isDirectory() || parent.mkdirs()) {
                        File tmp = File.createTempFile("asset-", ".tmp", parent);
                        try {
                            try (FileOutputStream out = new FileOutputStream(tmp)) { out.write(data); }
                            tmp.renameTo(cached);
                        } finally {
                            tmp.delete();
                        }
                    }
                    return new ByteArrayInputStream(data);
                }
            } catch (IOException ignored) {
                hotOfflineUntil = System.currentTimeMillis() + 30000L;
            }
        }
        if (cached.isFile() && cached.length() > 0) {
            return new FileInputStream(cached);
        }
        return getAssets().open(name);
    }

    private long getPackageVersion() {
        try {
            return versionCode(getPackageManager().getPackageInfo(getPackageName(), 0));
        } catch (PackageManager.NameNotFoundException ex) {
            return Long.MAX_VALUE;
        }
    }

    private static long versionCode(PackageInfo info) {
        return android.os.Build.VERSION.SDK_INT >= 28 ? info.getLongVersionCode() : info.versionCode;
    }

    private static int signingFlags() {
        return android.os.Build.VERSION.SDK_INT >= 28
                ? PackageManager.GET_SIGNING_CERTIFICATES : PackageManager.GET_SIGNATURES;
    }

    private static String signerSha256(PackageInfo info) throws NoSuchAlgorithmException {
        Signature[] signers;
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            signers = info.signingInfo == null ? null : info.signingInfo.getApkContentsSigners();
        } else {
            signers = info.signatures;
        }
        if (signers == null || signers.length != 1) return null;
        return hexDigest(MessageDigest.getInstance("SHA-256").digest(signers[0].toByteArray()));
    }

    private static String hexDigest(byte[] digest) {
        StringBuilder fingerprint = new StringBuilder(digest.length * 2);
        for (byte value : digest) {
            fingerprint.append(Character.forDigit((value & 0xf0) >>> 4, 16));
            fingerprint.append(Character.forDigit(value & 0x0f, 16));
        }
        return fingerprint.toString();
    }

    private String appInfoJson() {
        try {
            PackageInfo info = getPackageManager().getPackageInfo(getPackageName(), signingFlags());
            return new JSONObject()
                    .put("versionCode", versionCode(info))
                    .put("versionName", info.versionName == null ? "0.0.0" : info.versionName)
                    .put("signerSha256", signerSha256(info))
                    .toString();
        } catch (Exception ex) {
            return "{\"versionCode\":0,\"versionName\":\"0.0.0\"}";
        }
    }

    private String apkUpdateProblem(File apk)
            throws PackageManager.NameNotFoundException, NoSuchAlgorithmException {
        PackageManager packages = getPackageManager();
        PackageInfo update = packages.getPackageArchiveInfo(apk.getAbsolutePath(), signingFlags());
        if (update == null || !getPackageName().equals(update.packageName)) {
            return "更新包无效或不属于当前应用。";
        }
        PackageInfo installed = packages.getPackageInfo(getPackageName(), signingFlags());
        if (versionCode(update) <= versionCode(installed)) {
            return "安装包版本没有高于当前版本。";
        }
        String installedSigner = signerSha256(installed);
        String updateSigner = signerSha256(update);
        if (installedSigner == null || updateSigner == null) {
            return "无法核对安装包签名，请稍后重试。";
        }
        if (!installedSigner.equals(updateSigner)) {
            return "新旧安装包的签名不同，安卓无法覆盖安装。请先在「我的 → 本机草稿」保留照片和记录，再按官网的安装说明操作。";
        }
        return null;
    }

    private void startApkUpdate(String rawUrl) {
        if (updatingApk || pendingUpdate != null) {
            Toast.makeText(this, "正在处理更新，请稍候。", Toast.LENGTH_SHORT).show();
            return;
        }
        Uri target;
        if (rawUrl != null && rawUrl.startsWith("/")) {
            target = Uri.parse(origin.toString() + rawUrl);
        } else {
            target = rawUrl == null ? null : Uri.parse(rawUrl);
        }
        if (target == null || !trusted(target) || target.getEncodedPath() == null || !target.getEncodedPath().endsWith(".apk")) {
            Toast.makeText(this, "更新地址无效。", Toast.LENGTH_SHORT).show();
            return;
        }
        updatingApk = true;
        Toast.makeText(this, "正在下载新版本安装包…", Toast.LENGTH_SHORT).show();
        final String downloadUrl = target.toString();
        final String digest = target.getQueryParameter("sha256");
        new Thread(() -> {
            java.net.HttpURLConnection conn = null;
            File apk = null;
            boolean installRequested = false;
            try {
                apk = CaptureFile.createUpdateApk(MainActivity.this);
                conn = (java.net.HttpURLConnection) new java.net.URL(downloadUrl).openConnection();
                conn.setConnectTimeout(10000);
                conn.setReadTimeout(30000);
                conn.setUseCaches(false);
                conn.setInstanceFollowRedirects(false);
                if (conn.getResponseCode() != 200) throw new IOException("HTTP " + conn.getResponseCode());
                MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
                try (InputStream in = conn.getInputStream(); FileOutputStream out = new FileOutputStream(apk)) {
                    byte[] buf = new byte[16384];
                    int n;
                    long total = 0;
                    while ((n = in.read(buf)) != -1) {
                        total += n;
                        if (total > MAX_APK_BYTES) throw new IOException("APK exceeds size limit");
                        sha256.update(buf, 0, n);
                        out.write(buf, 0, n);
                    }
                }
                if (digest != null && !digest.equals(hexDigest(sha256.digest())))
                    throw new IOException("APK integrity check failed");
                String problem = apkUpdateProblem(apk);
                if (problem != null) {
                    runOnUiThread(() -> {
                        updatingApk = false;
                        new android.app.AlertDialog.Builder(MainActivity.this)
                                .setTitle("无法覆盖安装")
                                .setMessage(problem)
                                .setPositiveButton("知道了", null)
                                .show();
                    });
                    return;
                }
                File updateApk = apk;
                runOnUiThread(() -> {
                    updatingApk = false;
                    if (isFinishing() || isDestroyed()) {
                        updateApk.delete();
                        return;
                    }
                    confirmInstallPermission(updateApk);
                });
                installRequested = true;
            } catch (Exception ex) {
                runOnUiThread(() -> {
                    updatingApk = false;
                    Toast.makeText(MainActivity.this, "下载更新失败，请稍后重试。", Toast.LENGTH_LONG).show();
                });
            } finally {
                if (conn != null) conn.disconnect();
                if (!installRequested && apk != null) apk.delete();
            }
        }).start();
    }

    private void confirmInstallPermission(File apk) {
        if (getPackageManager().canRequestPackageInstalls()) {
            openInstaller(apk);
            return;
        }
        pendingUpdate = apk;
        new android.app.AlertDialog.Builder(this)
                .setTitle("允许安装更新")
                .setMessage("请在安卓设置中打开「允许来自此来源的应用」，再返回确认安装。更新包已下载。")
                .setNegativeButton("稍后", (dialog, selected) -> discardPendingUpdate())
                .setPositiveButton("去设置", (dialog, selected) -> {
                    try {
                        Intent settings = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.fromParts("package", getPackageName(), null));
                        startActivityForResult(settings, UPDATE_PERMISSION);
                    } catch (ActivityNotFoundException | SecurityException ex) {
                        discardPendingUpdate();
                        Toast.makeText(this, "无法打开安卓安装权限设置。", Toast.LENGTH_LONG).show();
                    }
                })
                .setOnCancelListener(dialog -> discardPendingUpdate())
                .show();
    }

    private void discardPendingUpdate() {
        if (pendingUpdate != null) pendingUpdate.delete();
        pendingUpdate = null;
    }

    private void openInstaller(File apk) {
        if (!apk.isFile()) {
            Toast.makeText(this, "更新包已失效，请重新下载。", Toast.LENGTH_LONG).show();
            return;
        }
        Uri contentUri = CaptureFile.uriForUpdate(apk);
        Intent install = new Intent(Intent.ACTION_VIEW);
        install.setDataAndType(contentUri, "application/vnd.android.package-archive");
        install.setClipData(ClipData.newRawUri("APK", contentUri));
        install.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivity(install);
        } catch (ActivityNotFoundException | SecurityException ex) {
            apk.delete();
            Toast.makeText(this, "无法打开安卓安装器。", Toast.LENGTH_LONG).show();
        }
    }
    private class Chrome extends WebChromeClient {
        @Override public void onPermissionRequest(PermissionRequest req) {
            if (!trusted(req.getOrigin()) || !Arrays.asList(req.getResources()).contains(PermissionRequest.RESOURCE_VIDEO_CAPTURE)) { req.deny(); return; }
            if (cameraRequest != null) cameraRequest.deny();
            cameraRequest = req;
            requestCamera();
        }
        @Override public void onPermissionRequestCanceled(PermissionRequest req) {
            if (cameraRequest == req) cameraRequest = null;
        }
        @Override public void onGeolocationPermissionsShowPrompt(String reqOrigin, GeolocationPermissions.Callback callback) {
            if (!trusted(Uri.parse(reqOrigin))) { callback.invoke(reqOrigin, false, false); return; }
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
                callback.invoke(reqOrigin, true, false);
            } else {
                geoOrigin = reqOrigin;
                geoCallback = callback;
                requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION}, LOCATION);
            }
        }
        @Override public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
            completeChooser(null);
            chooser = callback;
            if (params.isCaptureEnabled()) { systemCamera = true; requestCamera(); }
            else {
                Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/*");
                try { startActivityForResult(pick, PICK); } catch (ActivityNotFoundException ex) { completeChooser(null); }
            }
            return true;
        }
        @Override public boolean onJsPrompt(WebView view, String url, String message, String payload, JsPromptResult result) {
            if (!isEntry(Uri.parse(url))) return super.onJsPrompt(view,url,message,payload,result);
            if ("campuscats-origin:set".equals(message)) {
                Uri next = parseHttpsOrigin(payload);
                if (next == null) { result.cancel(); return true; }
                getSharedPreferences("campuscats", MODE_PRIVATE).edit().putString("origin", next.toString()).apply();
                origin = next;
                result.confirm(origin.toString());
                web.loadUrl(origin + ENTRY);
                return true;
            }
            if ("campuscats-origin:reset".equals(message)) {
                getSharedPreferences("campuscats", MODE_PRIVATE).edit().remove("origin").apply();
                origin = defaultOrigin();
                result.confirm(origin.toString());
                web.loadUrl(origin + ENTRY);
                return true;
            }
            if ("campuscats-app:info".equals(message)) {
                result.confirm(appInfoJson());
                return true;
            }
            if ("campuscats-app:update".equals(message)) {
                result.confirm("ok");
                startApkUpdate(payload);
                return true;
            }
            if (!message.startsWith("campuscats-save:")) return super.onJsPrompt(view,url,message,payload,result);
            String filename = message.substring("campuscats-save:".length());
            boolean png = filename.endsWith(".png");
            if (exportFile != null || (!png && !filename.endsWith(".csv")) || payload == null || payload.length() > 12000000) {
                result.cancel(); return true;
            }
            try {
                exportFile = File.createTempFile("export-", ".tmp", getCacheDir());
                try (OutputStream out = new FileOutputStream(exportFile)) { out.write(Base64.decode(payload,Base64.DEFAULT)); }
                Intent save = new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType(png ? "image/png" : "text/csv").putExtra(Intent.EXTRA_TITLE,new File(filename).getName());
                startActivityForResult(save, EXPORT);
                result.confirm("ok");
            } catch (IOException | RuntimeException ex) { clearExport(); result.cancel(); }
            return true;
        }
    }
    private void requestCamera() {
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) cameraDecision(true);
        else requestPermissions(new String[]{Manifest.permission.CAMERA}, CAMERA);
    }
    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] grants) {
        super.onRequestPermissionsResult(request,permissions,grants);
        if (request == CAMERA) cameraDecision(grants.length > 0 && grants[0] == PackageManager.PERMISSION_GRANTED);
        if (request == LOCATION && geoCallback != null) {
            boolean ok = grants.length > 0 && grants[0] == PackageManager.PERMISSION_GRANTED;
            geoCallback.invoke(geoOrigin, ok, false);
            geoCallback = null;
            geoOrigin = null;
        }
    }
    private void cameraDecision(boolean allowed) {
        if (cameraRequest != null) {
            if (allowed) cameraRequest.grant(new String[]{PermissionRequest.RESOURCE_VIDEO_CAPTURE}); else cameraRequest.deny();
            cameraRequest = null;
        }
        if (!systemCamera) return;
        systemCamera = false;
        if (!allowed) { completeChooser(null); return; }
        try {
            captureUri = CaptureFile.create(this);
            Intent intent = new Intent(MediaStore.ACTION_IMAGE_CAPTURE).putExtra(MediaStore.EXTRA_OUTPUT,captureUri);
            intent.setClipData(ClipData.newRawUri("photo",captureUri));
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            startActivityForResult(intent,TAKE);
        } catch (IOException | RuntimeException ex) { completeChooser(null); }
    }
    private void completeChooser(Uri uri) {
        ValueCallback<Uri[]> previous = chooser;
        chooser = null;
        if (previous != null) previous.onReceiveValue(uri == null ? null : new Uri[]{uri});
    }
    private void clearExport() {
        if (exportFile != null) exportFile.delete();
        exportFile = null;
    }
    @Override protected void onActivityResult(int code,int result,Intent data) {
        super.onActivityResult(code,result,data);
        if (code == UPDATE_PERMISSION && pendingUpdate != null) {
            if (getPackageManager().canRequestPackageInstalls()) {
                File apk = pendingUpdate;
                pendingUpdate = null;
                openInstaller(apk);
            } else {
                discardPendingUpdate();
                Toast.makeText(this, "需要允许安装后才能完成更新，可在 App 内重试。", Toast.LENGTH_LONG).show();
            }
            return;
        }
        Uri selected = result == RESULT_OK && data != null ? data.getData() : null;
        if (code == PICK) completeChooser(selected != null && "content".equals(selected.getScheme()) && !CaptureFile.AUTH.equals(selected.getAuthority()) ? selected : null);
        if (code == TAKE) {
            if (captureUri != null) revokeUriPermission(captureUri,Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            completeChooser(result == RESULT_OK ? captureUri : null);
            captureUri = null;
        }
        if (code == EXPORT && exportFile != null) {
            if (selected != null && "content".equals(selected.getScheme())) {
                try (InputStream in = new FileInputStream(exportFile); OutputStream out = getContentResolver().openOutputStream(selected,"w")) {
                    if (out == null) throw new IOException();
                    byte[] buffer = new byte[16384]; int read;
                    while ((read=in.read(buffer)) != -1) out.write(buffer,0,read);
                    Toast.makeText(this,"文件已保存",Toast.LENGTH_SHORT).show();
                } catch (IOException | RuntimeException ex) { Toast.makeText(this,"保存失败，请重试",Toast.LENGTH_SHORT).show(); }
            }
            clearExport();
        }
    }
    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putString("page",web.getUrl());
        if (exportFile != null) state.putString("export",exportFile.getName());
        if (pendingUpdate != null) state.putString("pendingUpdate",pendingUpdate.getName());
    }
    @Override protected void onPause() { super.onPause(); web.onPause(); CookieManager.getInstance().flush(); }
    @Override protected void onResume() { super.onResume(); if (web != null) web.onResume(); }
    @Override public void onBackPressed() {
        web.evaluateJavascript("(function(){var d=document.querySelector('dialog[open]'); if(d){d.close();return true;} return false;})()", closed -> {
            if ("true".equals(closed)) return;
            if (web.canGoBack()) web.goBack(); else super.onBackPressed();
        });
    }
    @Override protected void onDestroy() { completeChooser(null); web.destroy(); super.onDestroy(); }
}
