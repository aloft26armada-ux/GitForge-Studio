package com.termux.app.apkbuilder;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.Instrumentation;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Looper;
import android.os.MessageQueue;
import android.os.PowerManager;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import androidx.core.app.ActivityCompat;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.content.ContextCompat;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.FileProvider;

import com.termux.R;
import com.termux.app.TermuxActivity;
import com.termux.app.TermuxInstaller;
import com.termux.app.TermuxService;
import com.termux.shared.termux.TermuxConstants;

import org.json.JSONObject;

import java.io.File;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Native Android Host Activity for the Hybrid Android APK Builder Studio.
 *
 * Launches the loopback ApkBuilderLocalServer (127.0.0.1), renders the responsive
 * Mobile-First 10-screen Developer Studio UI, and bridges native Android intents
 * (APK installation via FileProvider, file picker for ZIP/Keystore uploads, and Termux shell).
 */
public final class ApkBuilderActivity extends AppCompatActivity implements ApkSandboxRuntime.GuestActivityRouter {

    public static final String EXTRA_OPEN_VIEW = "open_view";
    private static final int REQ_FILE_CHOOSER = 49201;
    private static final int REQ_POST_NOTIFICATIONS = 49202;

    private WebView mWebView;
    private ValueCallback<Uri[]> mFilePathCallback;
    private int mSandboxDepth = 0;

    // Embedded 9:16 Zero-Install Live App Sandbox Host (expands seamlessly to Full Screen)
    private LinearLayout mInlineSandboxHost;
    private LinearLayout mInlineFullscreenBar;
    private TextView mInlineFullscreenTitle;
    private TextView mInlineFullscreenSub;
    private FrameLayout mInlineSandboxSurface;
    private LinearLayout mInlineConsoleDrawer;
    private TextView mInlineConsoleText;
    private boolean mInlineConsoleVisible = false;
    private InlineInspectorOverlayView mInlineInspectorOverlay;
    private boolean mInlineInspectorEnabled = false;
    private boolean mInlineFullscreen = false;
    private boolean mInlineVisible = false;
    private String mInlineProjectId = "";
    private String mInlineMountedKey = "";
    private String mInlineTargetEntry = "";
    private ApkSandboxRuntime.SandboxSession mInlineSession;
    private final Deque<ApkSandboxRuntime.GuestActivityRecord> mInlineBackStack = new ArrayDeque<>();
    private final ExecutorService mInlineMountExecutor = Executors.newSingleThreadExecutor();
    private final AtomicLong mInlineMountSeq = new AtomicLong(0L);
    private volatile boolean mInlineMountInFlight = false;
    private boolean mInlineUseIsolatedProcessOnFullscreen = false;
    private File mInlineCurrentApkFile;
    private File mInlineCurrentProjectDir;
    private String mInlineCurrentAppLabel = "";
    private String mInlineCurrentPackage = "";
    private String mInlineCurrentLauncherHint = "";
    private float mLastLeftCss = 0f, mLastTopCss = 0f, mLastWidthCss = 0f, mLastHeightCss = 0f;
    private float mLastClipTopCss = 0f, mLastClipBottomCss = 0f;
    private float mLastDpr = 0f;
    private int mAppliedLeftPx = Integer.MIN_VALUE, mAppliedTopPx = Integer.MIN_VALUE;
    private int mAppliedWidthPx = -1, mAppliedHeightPx = -1;
    private Rect mAppliedClipRect = null;
    private boolean mAppliedVisible = false;
    private boolean mAppliedFullscreen = false;

    private final MessageQueue.IdleHandler mInlineFinishWatcher = () -> {
        checkAndPopFinishedInlineGuest();
        return true;
    };

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        mSandboxDepth = getIntent() != null
            ? getIntent().getIntExtra(ApkSandboxRuntime.EXTRA_SANDBOX_DEPTH, 0) : 0;
        setContentView(R.layout.activity_apk_builder);
        if (mSandboxDepth == 0) {
            enforceBlackStatusBar();
            ApkSandboxRuntime.reconcilePreviousFreezeBreadcrumb(this);
        }

        mWebView = findViewById(R.id.apk_builder_webview);
        initInlineSandboxHostViews();
        Looper.myQueue().addIdleHandler(mInlineFinishWatcher);
        WebSettings ws = mWebView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setAllowFileAccess(false);
        ws.setDatabaseEnabled(true);
        ws.setBuiltInZoomControls(false);
        ws.setDisplayZoomControls(false);
        ws.setUseWideViewPort(true);
        ws.setLoadWithOverviewMode(true);

        mWebView.addJavascriptInterface(new NativeAndroidBridge(), "AndroidApkBuilder");

        mWebView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                if (uri != null && ("127.0.0.1".equals(uri.getHost()) || "localhost".equals(uri.getHost()))) {
                    return false;
                }
                if (uri != null) {
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW, uri));
                    } catch (Exception ignored) {
                    }
                }
                return true;
            }
        });

        mWebView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView webView,
                                             ValueCallback<Uri[]> filePathCallback,
                                             FileChooserParams fileChooserParams) {
                if (mFilePathCallback != null) {
                    mFilePathCallback.onReceiveValue(null);
                }
                mFilePathCallback = filePathCallback;
                try {
                    Intent intent = fileChooserParams.createIntent();
                    startActivityForResult(intent, REQ_FILE_CHOOSER);
                    return true;
                } catch (Exception e) {
                    mFilePathCallback = null;
                    Toast.makeText(ApkBuilderActivity.this, "File picker unavailable", Toast.LENGTH_SHORT).show();
                    return false;
                }
            }
        });

        mWebView.setDownloadListener((url, userAgent, contentDisposition, mimetype, contentLength) ->
            handleStudioDownload(url, mimetype)
        );

        if (mSandboxDepth == 0) {
            requestNotificationPermissionIfNeeded();
        }

        // Since Hybrid APK Builder is the main launcher activity, ensure the embedded Termux
        // bootstrap ($PREFIX) is extracted on first install before starting the build studio.
        TermuxInstaller.setupBootstrapIfNeeded(this, this::startStudioServerAndLoad);
    }

    /**
     * Removes any GitForge loopback session token (`gf_token`) from a URL's query string or fragment
     * so session credentials are never leaked to external browsers, intents, or toasts.
     */
    @NonNull
    public static String stripAuthTokenFromUrl(@Nullable String rawUrl) {
        if (rawUrl == null || rawUrl.isEmpty()) return "";
        String base = rawUrl;
        String fragment = "";
        int hashIdx = base.indexOf('#');
        if (hashIdx >= 0) {
            fragment = base.substring(hashIdx + 1);
            base = base.substring(0, hashIdx);
        }
        String query = "";
        int qIdx = base.indexOf('?');
        if (qIdx >= 0) {
            query = base.substring(qIdx + 1);
            base = base.substring(0, qIdx);
        }
        String cleanQuery = stripTokenParamPairs(query);
        String cleanFrag = stripTokenParamPairs(fragment);
        StringBuilder out = new StringBuilder(base);
        if (!cleanQuery.isEmpty()) out.append('?').append(cleanQuery);
        if (!cleanFrag.isEmpty()) out.append('#').append(cleanFrag);
        return out.toString();
    }

    @NonNull
    private static String stripTokenParamPairs(@NonNull String raw) {
        if (raw.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (String part : raw.split("&")) {
            if (part.isEmpty()) continue;
            int eq = part.indexOf('=');
            String key = eq >= 0 ? part.substring(0, eq) : part;
            if (ApkBuilderLocalServer.QUERY_AUTH_TOKEN.equalsIgnoreCase(key.trim())) {
                continue;
            }
            if (sb.length() > 0) sb.append('&');
            sb.append(part);
        }
        return sb.toString();
    }

    private void handleStudioDownload(@Nullable String rawUrl, @Nullable String mimeType) {
        if (rawUrl == null || rawUrl.trim().isEmpty()) return;
        try {
            Uri uri = Uri.parse(rawUrl);
            String host = uri.getHost();
            String path = uri.getPath() != null ? uri.getPath() : "";
            if ("127.0.0.1".equals(host) || "localhost".equals(host)) {
                // Handle local Studio downloads in-process via FileProvider so gf_token is never
                // sent to an external browser or downloader app.
                if (path.startsWith("/api/artifacts/") && path.endsWith("/download")) {
                    final String artId = path.substring("/api/artifacts/".length(), path.length() - "/download".length());
                    mInlineMountExecutor.execute(() -> exportLocalArtifactViaFileProvider(artId, mimeType));
                    return;
                }
                if (path.startsWith("/api/projects/") && path.endsWith("/export-zip")) {
                    final String projId = path.substring("/api/projects/".length(), path.length() - "/export-zip".length());
                    mInlineMountExecutor.execute(() -> exportLocalProjectZipViaFileProvider(projId));
                    return;
                }
                Toast.makeText(this, "Blocked external launch of local Studio URL", Toast.LENGTH_SHORT).show();
                return;
            }
            String safeUrl = stripAuthTokenFromUrl(rawUrl);
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(safeUrl)));
        } catch (Exception e) {
            ApkBuilderUtils.logWarn("ApkBuilderActivity", "Download dispatch failed", e);
            Toast.makeText(this, "Download failed: " + e.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    private void exportLocalArtifactViaFileProvider(@NonNull String artifactId, @Nullable String mimeType) {
        try {
            JSONObject art = ApkBuilderDatabaseHelper.getInstance(this)
                .getArtifact(artifactId, ApkBuilderDatabaseHelper.DEFAULT_OWNER_ID);
            if (art == null) {
                runOnUiThread(() -> Toast.makeText(this, "Artifact not found", Toast.LENGTH_SHORT).show());
                return;
            }
            File file = new File(art.optString("storage_location", ""));
            if (!file.isFile()) {
                runOnUiThread(() -> Toast.makeText(this, "Artifact file missing on disk", Toast.LENGTH_SHORT).show());
                return;
            }
            String effectiveMime = (mimeType != null && !mimeType.isEmpty())
                ? mimeType : "application/vnd.android.package-archive";
            shareLocalFileViaFileProvider(file, effectiveMime, "Save / Share Build Artifact");
        } catch (Exception e) {
            ApkBuilderUtils.logWarn("ApkBuilderActivity", "Artifact export failed", e);
            runOnUiThread(() -> Toast.makeText(this, "Export failed: " + e.getMessage(), Toast.LENGTH_LONG).show());
        }
    }

    private void exportLocalProjectZipViaFileProvider(@NonNull String projectId) {
        try {
            JSONObject proj = ApkBuilderDatabaseHelper.getInstance(this)
                .getProject(projectId, ApkBuilderDatabaseHelper.DEFAULT_OWNER_ID);
            if (proj == null) {
                runOnUiThread(() -> Toast.makeText(this, "Project not found", Toast.LENGTH_SHORT).show());
                return;
            }
            File dir = new File(proj.optString("source_location", ""));
            String safeName = proj.optString("name", "project").replaceAll("[^A-Za-z0-9._-]", "_");
            File outZip = new File(getCacheDir(), safeName + "-source.zip");
            new ProjectManagerAndScaffolder(this).exportProjectSourceZip(dir, outZip);
            shareLocalFileViaFileProvider(outZip, "application/zip", "Save / Share Project ZIP");
        } catch (Exception e) {
            ApkBuilderUtils.logWarn("ApkBuilderActivity", "Project ZIP export failed", e);
            runOnUiThread(() -> Toast.makeText(this, "ZIP export failed: " + e.getMessage(), Toast.LENGTH_LONG).show());
        }
    }

    private void shareLocalFileViaFileProvider(@NonNull File file, @NonNull String mimeType, @NonNull String title) {
        final String authority = getPackageName() + ".apkbuilder.fileprovider";
        final Uri contentUri = FileProvider.getUriForFile(this, authority, file);
        runOnUiThread(() -> {
            if (isFinishing() || isDestroyed()) return;
            try {
                Intent share = new Intent(Intent.ACTION_SEND);
                share.setType(mimeType);
                share.putExtra(Intent.EXTRA_STREAM, contentUri);
                share.putExtra(Intent.EXTRA_TITLE, file.getName());
                share.setClipData(ClipData.newRawUri(file.getName(), contentUri));
                share.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                startActivity(Intent.createChooser(share, title));
            } catch (Exception e) {
                ApkBuilderUtils.logWarn("ApkBuilderActivity", "FileProvider share failed", e);
                Toast.makeText(this, "Could not open share sheet: " + e.getMessage(), Toast.LENGTH_LONG).show();
            }
        });
    }

    private void startStudioServerAndLoad() {
        if (isFinishing() || isDestroyed() || mWebView == null) return;
        final String openView = getIntent() != null ? getIntent().getStringExtra(EXTRA_OPEN_VIEW) : null;
        // Start local HTTP server & sync cache metadata off the UI thread so self-preview stays instant
        mInlineMountExecutor.execute(() -> {
            try {
                ApkBuilderLocalServer server = ApkBuilderLocalServer.getInstance(ApkBuilderActivity.this);
                String baseUrl = server.getBaseUrl() + "/";
                String tokenParam = ApkBuilderLocalServer.QUERY_AUTH_TOKEN + "=" + server.getSessionToken();
                if (openView != null && openView.matches("^[a-z]+$")) {
                    baseUrl += "#" + openView + "&" + tokenParam;
                } else {
                    baseUrl += "#" + tokenParam;
                }
                final String finalUrl = baseUrl;
                runOnUiThread(() -> {
                    if (!isFinishing() && !isDestroyed() && mWebView != null) {
                        mWebView.loadUrl(finalUrl);
                    }
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    if (!isFinishing() && !isDestroyed()) {
                        Toast.makeText(ApkBuilderActivity.this,
                            "Failed to start GitForge Studio server: " + e.getMessage(), Toast.LENGTH_LONG).show();
                        if (mSandboxDepth == 0) finish();
                    }
                });
            }
        });
    }

    private void requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED) {
                    ActivityCompat.requestPermissions(
                        this, new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_POST_NOTIFICATIONS);
                }
            } catch (Exception ignored) {
            }
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        String openView = intent != null ? intent.getStringExtra(EXTRA_OPEN_VIEW) : null;
        if (mWebView != null && openView != null && openView.matches("^[a-z]+$")) {
            mWebView.evaluateJavascript(
                "if(window.UI&&window.UI.switchView){window.UI.switchView('" + openView + "');}"
                + "if(window.syncActiveBackgroundBuild){window.syncActiveBackgroundBuild(false);}",
                null);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (mSandboxDepth == 0) enforceBlackStatusBar();
        if (mWebView != null) {
            mWebView.evaluateJavascript(
                "if(window.syncActiveBackgroundBuild){window.syncActiveBackgroundBuild(false);}"
                + "if(window.refreshBackgroundProtectionUi){window.refreshBackgroundProtectionUi();}",
                null);
        }
        if (mInlineVisible) {
            ApkSandboxRuntime.GuestActivityRecord top = mInlineBackStack.peek();
            if (top != null) {
                ApkSandboxRuntime.dispatchResume(top.activity, new Instrumentation());
            }
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && mSandboxDepth == 0) {
            enforceBlackStatusBar();
        }
    }

    @Override
    public void onConfigurationChanged(@NonNull Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (mSandboxDepth == 0) enforceBlackStatusBar();
        ApkSandboxRuntime.GuestActivityRecord top = mInlineBackStack.peek();
        if (top != null) {
            try {
                top.activity.onConfigurationChanged(newConfig);
            } catch (Throwable ignored) {
            }
        }
    }

    @SuppressWarnings("deprecation")
    private void enforceBlackStatusBar() {
        try {
            Window window = getWindow();
            if (window == null) return;
            window.clearFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS);
            window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
            window.setStatusBarColor(Color.BLACK);
            window.setNavigationBarColor(Color.BLACK);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                window.setStatusBarContrastEnforced(false);
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                WindowInsetsController controller = window.getInsetsController();
                if (controller != null) {
                    controller.setSystemBarsAppearance(
                        0,
                        WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                            | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                    );
                }
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                View decor = window.getDecorView();
                if (decor != null) {
                    int flags = decor.getSystemUiVisibility();
                    flags &= ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        flags &= ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                    }
                    decor.setSystemUiVisibility(flags);
                }
            }
        } catch (Exception ignored) {
        }
    }

    @Override
    protected void onPause() {
        ApkSandboxRuntime.GuestActivityRecord top = mInlineBackStack.peek();
        if (top != null) {
            ApkSandboxRuntime.dispatchPause(top.activity);
        }
        super.onPause();
        ApkBuildForegroundService.ensureRunningIfActiveBuilds(this);
    }

    @Override
    protected void onStop() {
        super.onStop();
        ApkBuildForegroundService.ensureRunningIfActiveBuilds(this);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, @Nullable Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_FILE_CHOOSER && mFilePathCallback != null) {
            Uri[] results = WebChromeClient.FileChooserParams.parseResult(resultCode, data);
            mFilePathCallback.onReceiveValue(results);
            mFilePathCallback = null;
            return;
        }
        ApkSandboxRuntime.GuestActivityRecord top = mInlineBackStack.peek();
        if (top != null) {
            ApkSandboxRuntime.dispatchActivityResult(top.activity, requestCode, resultCode, data);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        ApkSandboxRuntime.GuestActivityRecord top = mInlineBackStack.peek();
        if (top != null) {
            ApkSandboxRuntime.dispatchRequestPermissionsResult(top.activity, requestCode, permissions, grantResults);
        }
    }

    @Override
    public void onBackPressed() {
        if (mInlineConsoleVisible) {
            toggleInlineConsole(false);
            return;
        }
        if (mInlineVisible && !mInlineBackStack.isEmpty()) {
            ApkSandboxRuntime.GuestActivityRecord top = mInlineBackStack.peek();
            if (top != null && mInlineBackStack.size() > 1) {
                try { top.activity.onBackPressed(); } catch (Throwable ignored) {}
                popInlineGuestActivity();
                return;
            }
            if (mInlineFullscreen) {
                if (top != null) {
                    try { top.activity.onBackPressed(); } catch (Throwable ignored) {}
                }
                setInlineFullscreenInternal(false);
                return;
            }
        }
        if (mWebView != null && mWebView.canGoBack()) {
            mWebView.goBack();
        } else if (ApkBuildOrchestrator.getInstance(this).hasActiveBuilds()) {
            ApkBuildForegroundService.ensureRunningIfActiveBuilds(this);
            moveTaskToBack(true);
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onDestroy() {
        try {
            Looper.myQueue().removeIdleHandler(mInlineFinishWatcher);
        } catch (Throwable ignored) {
        }
        mInlineMountSeq.incrementAndGet();
        destroyInlineSandboxGuests();
        mInlineMountExecutor.shutdownNow();
        if (mSandboxDepth > 0) {
            try {
                ApkBuilderLocalServer.getInstance(this).stopServer();
            } catch (Throwable ignored) {
            }
        }
        if (mWebView != null) {
            mWebView.removeJavascriptInterface("AndroidApkBuilder");
            mWebView.destroy();
            mWebView = null;
        }
        super.onDestroy();
    }

    @Override
    public void onGuestStartActivity(@NonNull Intent intent, int requestCode) {
        runOnUiThread(() -> {
            if (mInlineSession == null) return;
            String targetCls = ApkSandboxRuntime.resolveIntentTargetClass(mInlineSession, intent);
            if (targetCls == null) return;
            launchInlineGuestOnStack(targetCls, intent, requestCode);
        });
    }

    // =========================================================================
    // EMBEDDED 9:16 ZERO-INSTALL LIVE SANDBOX CONTROLLER + FULLSCREEN TOGGLE
    // =========================================================================

    public static final class ProjectedBounds {
        public final int leftPx;
        public final int topPx;
        public final int widthPx;
        public final int heightPx;
        @Nullable
        public final Rect clipRect;
        public final boolean visibleInClip;

        public ProjectedBounds(int leftPx, int topPx, int widthPx, int heightPx,
                               @Nullable Rect clipRect, boolean visibleInClip) {
            this.leftPx = leftPx;
            this.topPx = topPx;
            this.widthPx = widthPx;
            this.heightPx = heightPx;
            this.clipRect = clipRect;
            this.visibleInClip = visibleInClip;
        }
    }

    /**
     * Converts CSS viewport coordinates of #lpAppViewport into physical host pixels and computes
     * an optional local clip Rect so the native sandbox clips cleanly under topbar/bottom-nav on scroll.
     */
    @NonNull
    public static ProjectedBounds projectCssBoundsToPixels(float leftCss, float topCss,
                                                           float widthCss, float heightCss,
                                                           float clipTopCss, float clipBottomCss,
                                                           float scale) {
        float s = scale > 0.1f ? scale : 1.0f;
        int l = Math.round(leftCss * s);
        int t = Math.round(topCss * s);
        int w = Math.max(0, Math.round(widthCss * s));
        int h = Math.max(0, Math.round(heightCss * s));
        if (w < 8 || h < 8) {
            return new ProjectedBounds(l, t, w, h, null, false);
        }
        int ct = Math.round(clipTopCss * s);
        int cb = clipBottomCss > 0f ? Math.round(clipBottomCss * s) : (t + h);
        int localTop = Math.max(0, ct - t);
        int localBottom = Math.min(h, cb - t);
        if (localBottom <= localTop + 4) {
            return new ProjectedBounds(l, t, w, h, new Rect(0, 0, 0, 0), false);
        }
        Rect clip = (localTop > 0 || localBottom < h) ? new Rect(0, localTop, w, localBottom) : null;
        return new ProjectedBounds(l, t, w, h, clip, true);
    }

    private void initInlineSandboxHostViews() {
        mInlineSandboxHost = findViewById(R.id.apk_builder_inline_sandbox_host);
        if (mInlineSandboxHost == null) return;
        mInlineSandboxHost.removeAllViews();

        // Compact Full Screen top control bar (hidden in embedded 9:16 mode, visible in Full Screen mode)
        mInlineFullscreenBar = new LinearLayout(this);
        mInlineFullscreenBar.setOrientation(LinearLayout.HORIZONTAL);
        mInlineFullscreenBar.setGravity(Gravity.CENTER_VERTICAL);
        mInlineFullscreenBar.setBackgroundColor(Color.parseColor("#1D222B"));
        mInlineFullscreenBar.setPadding(dp(8), dp(6), dp(8), dp(6));
        mInlineFullscreenBar.setVisibility(View.GONE);

        Button exitFsBtn = makeInlineBarBtn("🗕 Exit", "#0284C7", Color.WHITE);
        exitFsBtn.setOnClickListener(v -> setInlineFullscreenInternal(false));
        mInlineFullscreenBar.addView(exitFsBtn);

        Button backBtn = makeInlineBarBtn("◁", "#263042", Color.WHITE);
        LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30));
        bLp.setMargins(dp(5), 0, 0, 0);
        backBtn.setLayoutParams(bLp);
        backBtn.setOnClickListener(v -> triggerInlineGuestBack());
        mInlineFullscreenBar.addView(backBtn);

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tLp.setMargins(dp(8), 0, dp(6), 0);
        titleCol.setLayoutParams(tLp);

        mInlineFullscreenTitle = new TextView(this);
        mInlineFullscreenTitle.setText("Live Preview");
        mInlineFullscreenTitle.setTextColor(Color.WHITE);
        mInlineFullscreenTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        mInlineFullscreenTitle.setTypeface(null, Typeface.BOLD);
        mInlineFullscreenTitle.setSingleLine(true);
        titleCol.addView(mInlineFullscreenTitle);

        mInlineFullscreenSub = new TextView(this);
        mInlineFullscreenSub.setText("⚡ LIVE SANDBOX (NO INSTALL)");
        mInlineFullscreenSub.setTextColor(Color.parseColor("#34F5A8"));
        mInlineFullscreenSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
        mInlineFullscreenSub.setSingleLine(true);
        titleCol.addView(mInlineFullscreenSub);
        mInlineFullscreenBar.addView(titleCol);

        Button inspectFsBtn = makeInlineBarBtn("🔍", "#263042", Color.parseColor("#38BDF8"));
        inspectFsBtn.setOnClickListener(v -> setInlineInspectorEnabledInternal(!mInlineInspectorEnabled));
        mInlineFullscreenBar.addView(inspectFsBtn);

        Button logBtn = makeInlineBarBtn("📋", "#263042", Color.parseColor("#FBBF24"));
        LinearLayout.LayoutParams lLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30));
        lLp.setMargins(dp(4), 0, 0, 0);
        logBtn.setLayoutParams(lLp);
        logBtn.setOnClickListener(v -> toggleInlineConsole(!mInlineConsoleVisible));
        mInlineFullscreenBar.addView(logBtn);

        Button reloadBtn = makeInlineBarBtn("↻", "#263042", Color.parseColor("#00F0FF"));
        LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30));
        rLp.setMargins(dp(4), 0, 0, 0);
        reloadBtn.setLayoutParams(rLp);
        reloadBtn.setOnClickListener(v -> restartInlineSandbox());
        mInlineFullscreenBar.addView(reloadBtn);

        mInlineSandboxHost.addView(mInlineFullscreenBar);

        // Layered surface: guest Activity DecorView + toggleable console drawer
        FrameLayout bodyLayer = new FrameLayout(this);
        bodyLayer.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        mInlineSandboxSurface = new FrameLayout(this);
        mInlineSandboxSurface.setLayoutParams(new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        mInlineSandboxSurface.setBackgroundColor(Color.parseColor("#0F172A"));
        bodyLayer.addView(mInlineSandboxSurface);

        mInlineInspectorOverlay = new InlineInspectorOverlayView(this);
        mInlineInspectorOverlay.setLayoutParams(new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        mInlineInspectorOverlay.setVisibility(View.GONE);
        bodyLayer.addView(mInlineInspectorOverlay);

        mInlineConsoleDrawer = new LinearLayout(this);
        mInlineConsoleDrawer.setOrientation(LinearLayout.VERTICAL);
        mInlineConsoleDrawer.setBackgroundColor(Color.parseColor("#F00B1120"));
        mInlineConsoleDrawer.setPadding(dp(8), dp(6), dp(8), dp(8));
        mInlineConsoleDrawer.setVisibility(View.GONE);
        mInlineConsoleDrawer.setLayoutParams(new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(220), Gravity.BOTTOM));

        LinearLayout cHead = new LinearLayout(this);
        cHead.setOrientation(LinearLayout.HORIZONTAL);
        cHead.setGravity(Gravity.CENTER_VERTICAL);
        TextView cTitle = new TextView(this);
        cTitle.setText("📋 Live Sandbox Console");
        cTitle.setTextColor(Color.parseColor("#00F0FF"));
        cTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        cTitle.setTypeface(null, Typeface.BOLD);
        cTitle.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        cHead.addView(cTitle);

        Button copyBtn = makeInlineBarBtn("Copy", "#263042", Color.WHITE);
        copyBtn.setOnClickListener(v -> {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("Sandbox Logs", ApkSandboxRuntime.getLogs(mInlineProjectId)));
                Toast.makeText(this, "Copied sandbox logs", Toast.LENGTH_SHORT).show();
            }
        });
        cHead.addView(copyBtn);

        Button closeConsoleBtn = makeInlineBarBtn("✕", "#374151", Color.WHITE);
        LinearLayout.LayoutParams ccLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30));
        ccLp.setMargins(dp(4), 0, 0, 0);
        closeConsoleBtn.setLayoutParams(ccLp);
        closeConsoleBtn.setOnClickListener(v -> toggleInlineConsole(false));
        cHead.addView(closeConsoleBtn);
        mInlineConsoleDrawer.addView(cHead);

        ScrollView cScroll = new ScrollView(this);
        cScroll.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        mInlineConsoleText = new TextView(this);
        mInlineConsoleText.setTextColor(Color.parseColor("#E2E8F0"));
        mInlineConsoleText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
        mInlineConsoleText.setTypeface(Typeface.MONOSPACE);
        cScroll.addView(mInlineConsoleText);
        mInlineConsoleDrawer.addView(cScroll);

        bodyLayer.addView(mInlineConsoleDrawer);
        mInlineSandboxHost.addView(bodyLayer);
    }

    private void setInlineInspectorEnabledInternal(boolean enabled) {
        mInlineInspectorEnabled = enabled;
        if (mInlineInspectorOverlay != null) {
            mInlineInspectorOverlay.setVisibility(enabled ? View.VISIBLE : View.GONE);
            if (!enabled) mInlineInspectorOverlay.clearHighlight();
        }
    }

    private void highlightInlineViewBoundsInternal(int left, int top, int width, int height, @Nullable String label) {
        if (mInlineInspectorOverlay == null) return;
        if (!mInlineInspectorEnabled) {
            mInlineInspectorEnabled = true;
            mInlineInspectorOverlay.setVisibility(View.VISIBLE);
        }
        mInlineInspectorOverlay.setHighlight(new Rect(left, top, left + Math.max(1, width), top + Math.max(1, height)),
            label != null ? label : "");
    }

    private void notifyJsInlineViewInspected(@NonNull JSONObject nodeJson) {
        if (mWebView == null || isDestroyed()) return;
        String jsCall = "window.__onInlineViewInspected && window.__onInlineViewInspected(" + nodeJson.toString() + ");";
        runOnUiThread(() -> {
            if (mWebView != null && !isDestroyed()) {
                mWebView.evaluateJavascript(jsCall, null);
            }
        });
    }

    private final class InlineInspectorOverlayView extends View {
        private final Paint mStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mBadgeBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mBadgeTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        @Nullable private Rect mHighlightRect;
        @NonNull private String mHighlightLabel = "";

        InlineInspectorOverlayView(@NonNull Context ctx) {
            super(ctx);
            mStrokePaint.setStyle(Paint.Style.STROKE);
            mStrokePaint.setColor(Color.parseColor("#00F0FF"));
            mStrokePaint.setStrokeWidth(dp(2));
            mFillPaint.setStyle(Paint.Style.FILL);
            mFillPaint.setColor(Color.argb(44, 0, 240, 255));
            mBadgeBgPaint.setStyle(Paint.Style.FILL);
            mBadgeBgPaint.setColor(Color.argb(232, 11, 17, 32));
            mBadgeTextPaint.setColor(Color.parseColor("#00F0FF"));
            mBadgeTextPaint.setTextSize(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 10.5f, getResources().getDisplayMetrics()));
            mBadgeTextPaint.setTypeface(Typeface.MONOSPACE);
        }

        void setHighlight(@Nullable Rect r, @NonNull String label) {
            mHighlightRect = r;
            mHighlightLabel = label;
            invalidate();
        }

        void clearHighlight() {
            mHighlightRect = null;
            mHighlightLabel = "";
            invalidate();
        }

        @Override
        @SuppressLint("ClickableViewAccessibility")
        public boolean onTouchEvent(MotionEvent event) {
            if (!mInlineInspectorEnabled) return false;
            if (event.getAction() == MotionEvent.ACTION_DOWN || event.getAction() == MotionEvent.ACTION_MOVE) {
                LivePreviewViewInspector.HitResult hit = LivePreviewViewInspector.hitTestDeepestView(
                    mInlineSandboxSurface, event.getX(), event.getY(),
                    mInlineSession != null ? mInlineSession.guestResources : null);
                if (hit != null) {
                    String idStr = hit.metadata.optString("id", "");
                    String lbl = hit.metadata.optString("simple_name", "View")
                        + (idStr.isEmpty() ? "" : (" " + idStr))
                        + " (" + hit.boundsInRoot.width() + "x" + hit.boundsInRoot.height() + ")";
                    setHighlight(hit.boundsInRoot, lbl);
                    if (event.getAction() == MotionEvent.ACTION_DOWN) {
                        notifyJsInlineViewInspected(hit.metadata);
                    }
                }
            }
            return true;
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (mHighlightRect == null) return;
            canvas.drawRect(mHighlightRect, mFillPaint);
            canvas.drawRect(mHighlightRect, mStrokePaint);
            if (!mHighlightLabel.isEmpty()) {
                float pad = dp(4);
                float tw = mBadgeTextPaint.measureText(mHighlightLabel);
                float th = mBadgeTextPaint.getTextSize() + pad * 2;
                float bx = Math.max(0f, Math.min(getWidth() - tw - pad * 2, mHighlightRect.left));
                float by = mHighlightRect.top >= th + dp(2) ? (mHighlightRect.top - th - dp(2)) : (mHighlightRect.top + dp(2));
                canvas.drawRect(bx, by, bx + tw + pad * 2, by + th, mBadgeBgPaint);
                canvas.drawText(mHighlightLabel, bx + pad, by + th - pad * 1.3f, mBadgeTextPaint);
            }
        }
    }

    private void toggleInlineConsole(boolean show) {
        mInlineConsoleVisible = show;
        if (mInlineConsoleDrawer != null) {
            mInlineConsoleDrawer.setVisibility(show ? View.VISIBLE : View.GONE);
            if (show && mInlineConsoleText != null) {
                String logs = ApkSandboxRuntime.getLogs(mInlineProjectId);
                mInlineConsoleText.setText(logs.isEmpty() ? "No sandbox logs yet." : logs);
            }
        }
    }

    private void mountInlineSandboxInternal(@NonNull String projectId, @Nullable String artifactId,
                                            @Nullable String targetEntry,
                                            float leftCss, float topCss, float widthCss, float heightCss,
                                            float clipTopCss, float clipBottomCss, boolean forceReload) {
        if (mInlineSandboxHost == null) return;
        // Prevent infinite depth-2 recursion (preview inside preview inside preview) while allowing
        // full live depth-1 self-preview of Hybrid APK Studio in both 9:16 and Full Screen!
        if (mSandboxDepth >= 1) {
            hideInlineSandboxInternal(false);
            notifyJsInlineSandboxState(false, "DEPTH_LIMIT", "Live Preview",
                "Already running inside Live Preview sandbox (depth 1).");
            return;
        }
        mLastLeftCss = leftCss;
        mLastTopCss = topCss;
        mLastWidthCss = widthCss;
        mLastHeightCss = heightCss;
        mLastClipTopCss = clipTopCss;
        mLastClipBottomCss = clipBottomCss;

        final String cleanTarget = targetEntry != null ? targetEntry.trim() : "";
        final String cleanArtId = artifactId != null ? artifactId.trim() : "";

        // Fast UI-thread path: already mounted for the same project & target -> just reposition & reveal
        if (!forceReload && projectId.equals(mInlineProjectId) && cleanTarget.equals(mInlineTargetEntry)
                && mInlineSession != null && !mInlineMountInFlight
                && (!mInlineBackStack.isEmpty() || (mInlineSandboxSurface != null && mInlineSandboxSurface.getChildCount() > 0))) {
            mInlineVisible = true;
            applyInlineBoundsInternal();
            ApkSandboxRuntime.GuestActivityRecord top = mInlineBackStack.peek();
            if (top != null) {
                ApkSandboxRuntime.dispatchResume(top.activity, new Instrumentation());
                notifyJsInlineSandboxState(true, "SANDBOX", ApkSandboxRuntime.shortClassName(top.className), "");
            } else {
                notifyJsInlineSandboxState(true, "COMPILED_LAYOUT", ApkSandboxRuntime.shortClassName(mInlineSession.launcherActivityClass), "");
            }
            return;
        }

        // Cancel any previous in-flight background mount and clear old guest immediately (zero UI stall!)
        final long seq = mInlineMountSeq.incrementAndGet();
        mInlineMountInFlight = true;
        destroyInlineSandboxGuests();
        mInlineMountedKey = "";
        mInlineProjectId = projectId;
        mInlineTargetEntry = cleanTarget;
        mInlineVisible = true;
        if (mInlineSandboxHost != null) {
            // Keep WebView's "Loading live app..." placeholder visible while worker prepares APK off-thread
            mInlineSandboxHost.setVisibility(View.GONE);
        }
        notifyJsInlineSandboxState(false, "LOADING", "", "");

        // Offload ALL disk I/O, DB lookup, APK copy, native .so extraction & DexClassLoader to worker thread!
        mInlineMountExecutor.execute(() -> {
            try {
                if (seq != mInlineMountSeq.get()) return;
                if (forceReload) {
                    ApkSandboxRuntime.invalidateProjectSession(projectId);
                }

                ApkBuilderDatabaseHelper db = ApkBuilderDatabaseHelper.getInstance(ApkBuilderActivity.this);
                JSONObject proj = db.getProject(projectId, ApkBuilderDatabaseHelper.DEFAULT_OWNER_ID);
                if (proj == null) {
                    runOnUiThread(() -> {
                        if (seq != mInlineMountSeq.get()) return;
                        mInlineMountInFlight = false;
                        hideInlineSandboxInternal(true);
                        notifyJsInlineSandboxState(false, "NO_PROJECT", "", "Project not found");
                    });
                    return;
                }

                File projectDir = new File(proj.optString("source_location", ""));
                File apkFile = null;
                if (!cleanArtId.isEmpty()) {
                    JSONObject art = db.getArtifact(cleanArtId, ApkBuilderDatabaseHelper.DEFAULT_OWNER_ID);
                    if (art != null) {
                        File f = new File(art.optString("storage_location", ""));
                        if (f.isFile()) apkFile = f;
                    }
                }
                if (apkFile == null) {
                    apkFile = LiveAppPreviewManager.findLatestApkOnDisk(db, ApkBuilderDatabaseHelper.DEFAULT_OWNER_ID, projectId, projectDir);
                }
                if (seq != mInlineMountSeq.get()) return;

                if (apkFile == null || !apkFile.isFile()) {
                    runOnUiThread(() -> {
                        if (seq != mInlineMountSeq.get()) return;
                        mInlineMountInFlight = false;
                        hideInlineSandboxInternal(true);
                        notifyJsInlineSandboxState(false, "NO_APK", "", "");
                    });
                    return;
                }

                Map<String, String> strings = new LinkedHashMap<>();
                File resDir = LiveAppPreviewManager.resolveResDir(projectDir);
                if (resDir != null) {
                    LiveAppPreviewManager.parseValuesResources(new File(resDir, "values"), strings, new LinkedHashMap<>(), new LinkedHashMap<>());
                }
                JSONObject mf = LiveAppPreviewManager.parseManifestAndPackage(
                    projectDir, proj.optString("package_name", ""), proj.optString("name", "Android App"), strings);
                String launcherHint = mf.optString("launcher_activity", "");
                if (seq != mInlineMountSeq.get()) return;

                final File resolvedApk = apkFile;
                final File resolvedProjDir = projectDir;
                final String resolvedLauncherHint = launcherHint;
                final String resolvedPkg = mf.optString("package_name", proj.optString("package_name", ""));
                final String resolvedLabel = mf.optString("app_label", proj.optString("name", "Android App"));
                final String apkFingerprint = resolvedApk.getAbsolutePath() + ":" + resolvedApk.length() + ":" + resolvedApk.lastModified();
                final String mountKey = projectId + "|" + apkFingerprint + "|" + cleanTarget;
                final ApkSandboxRuntime.SandboxSession preparedSession =
                    ApkSandboxRuntime.prepareSessionOffUiThread(ApkBuilderActivity.this, projectId, resolvedApk, resolvedLauncherHint);
                if (seq != mInlineMountSeq.get()) return;

                // Phase 2: Fast UI-thread Activity mount with anti-freeze & process-isolation guards
                runOnUiThread(() -> {
                    if (seq != mInlineMountSeq.get() || isFinishing() || isDestroyed() || !mInlineVisible) {
                        mInlineMountInFlight = false;
                        return;
                    }
                    mInlineMountInFlight = false;
                    try {
                        mInlineSession = preparedSession;
                        mInlineMountedKey = mountKey;
                        mInlineCurrentApkFile = resolvedApk;
                        mInlineCurrentProjectDir = resolvedProjDir;
                        mInlineCurrentAppLabel = preparedSession.appLabel != null && !preparedSession.appLabel.isEmpty()
                            ? preparedSession.appLabel : resolvedLabel;
                        mInlineCurrentPackage = preparedSession.guestPackageName != null && !preparedSession.guestPackageName.isEmpty()
                            ? preparedSession.guestPackageName : resolvedPkg;
                        mInlineCurrentLauncherHint = resolvedLauncherHint;
                        if (mInlineFullscreenTitle != null) {
                            mInlineFullscreenTitle.setText(mInlineCurrentAppLabel);
                        }

                        String targetClass = mInlineSession.launcherActivityClass;
                        if (cleanTarget.startsWith("activity:")) {
                            targetClass = ApkSandboxRuntime.normalizeClassName(
                                mInlineSession.guestPackageName, cleanTarget.substring("activity:".length()));
                        }

                        // Allow full live 9:16 inline + seamless Full Screen execution for ALL APKs,
                        // including self-built com.termux (depth 0 -> depth 1), because:
                        //  - Same process avoids Android's cross-process Chromium WebView AwDataDirLock
                        //  - ChildFirstApkClassLoader isolates all guest classes & singletons
                        //  - Guest ApkBuilderLocalServer binds an ephemeral loopback port + isolated DB
                        //  - Depth >= 1 guard prevents infinite nesting
                        // Only divert if a specific APK previously tripped the freeze-breadcrumb guard.
                        boolean previouslyFroze = !forceReload
                            && ApkSandboxRuntime.isInlineBlocked(ApkBuilderActivity.this, apkFingerprint);
                        if (previouslyFroze) {
                            mInlineUseIsolatedProcessOnFullscreen = true;
                            ApkSandboxRuntime.appendLog(projectId, "SANDBOX",
                                "Freeze-guard active for previous crash: showing compiled 9:16 UI (tap ↻ to retry live or ⛶ for isolated process)");
                            boolean inflated = tryMountCompiledLayoutFallback();
                            if (inflated) {
                                applyInlineBoundsInternal();
                                notifyJsInlineSandboxState(true, "COMPILED_LAYOUT", ApkSandboxRuntime.shortClassName(targetClass), "");
                            } else {
                                hideInlineSandboxInternal(false);
                                notifyJsInlineSandboxState(false, "ISOLATED_READY", ApkSandboxRuntime.shortClassName(targetClass), "");
                            }
                            return;
                        }

                        if (forceReload) {
                            ApkSandboxRuntime.clearInlineBlocklist(ApkBuilderActivity.this);
                        }
                        mInlineUseIsolatedProcessOnFullscreen = false;
                        ApkSandboxRuntime.markInlineMountPending(ApkBuilderActivity.this, apkFingerprint);
                        try {
                            ApkSandboxRuntime.ensureGuestApplicationInitialized(ApkBuilderActivity.this, preparedSession);
                            launchInlineGuestOnStack(targetClass, null, -1);
                            applyInlineBoundsInternal();
                        } finally {
                            // Clear freeze breadcrumb once main thread finishes painting the first live frame
                            if (mInlineSandboxHost != null) {
                                mInlineSandboxHost.post(() -> ApkSandboxRuntime.clearInlineMountPending(ApkBuilderActivity.this));
                            } else {
                                ApkSandboxRuntime.clearInlineMountPending(ApkBuilderActivity.this);
                            }
                        }
                    } catch (Throwable uiErr) {
                        ApkSandboxRuntime.clearInlineMountPending(ApkBuilderActivity.this);
                        String err = ApkSandboxRuntime.rootCauseMessage(uiErr);
                        ApkSandboxRuntime.appendLog(projectId, "CRASH", "Inline sandbox UI mount failed: " + err + "\n" + ApkSandboxRuntime.stackTraceToString(uiErr));
                        mInlineMountedKey = "";
                        hideInlineSandboxInternal(true);
                        notifyJsInlineSandboxState(false, "ERROR", "", err);
                    }
                });
            } catch (Throwable bgErr) {
                final String err = ApkSandboxRuntime.rootCauseMessage(bgErr);
                ApkSandboxRuntime.appendLog(projectId, "CRASH", "Inline sandbox background load failed: " + err + "\n" + ApkSandboxRuntime.stackTraceToString(bgErr));
                runOnUiThread(() -> {
                    if (seq != mInlineMountSeq.get()) return;
                    mInlineMountInFlight = false;
                    mInlineMountedKey = "";
                    hideInlineSandboxInternal(true);
                    notifyJsInlineSandboxState(false, "ERROR", "", err);
                });
            }
        });
    }

    private void launchInlineGuestOnStack(@NonNull String activityClassName, @Nullable Intent intent, int requestCode) {
        if (mInlineSession == null || mInlineSandboxSurface == null) return;
        ApkSandboxRuntime.GuestActivityRecord prev = mInlineBackStack.peek();
        if (prev != null) {
            ApkSandboxRuntime.dispatchPause(prev.activity);
        }
        try {
            ApkSandboxRuntime.GuestActivityRecord rec = ApkSandboxRuntime.createAndStartGuestActivity(
                this, mInlineSession, activityClassName, intent, requestCode,
                prev != null ? prev.activity : null, this, mInlineSandboxSurface
            );
            mInlineBackStack.push(rec);
            String shortAct = ApkSandboxRuntime.shortClassName(rec.className);
            if (mInlineFullscreenSub != null) {
                mInlineFullscreenSub.setText("⚡ LIVE SANDBOX (NO INSTALL) · " + shortAct
                    + (mInlineBackStack.size() > 1 ? (" [" + mInlineBackStack.size() + "]") : ""));
            }
            notifyJsInlineSandboxState(true, "SANDBOX", shortAct, "");
        } catch (Throwable t) {
            String err = ApkSandboxRuntime.rootCauseMessage(t);
            ApkSandboxRuntime.appendLog(mInlineProjectId, "CRASH",
                "Inline Activity error (" + ApkSandboxRuntime.shortClassName(activityClassName) + "): " + err
                + "\n" + ApkSandboxRuntime.stackTraceToString(t));
            if (prev != null) {
                remountInlineGuestRecord(prev);
                Toast.makeText(this, "Activity error: " + err, Toast.LENGTH_LONG).show();
            } else {
                // Fallback: inflate real compiled APK binary layout inside the 9:16 surface!
                mInlineUseIsolatedProcessOnFullscreen = true;
                boolean inflatedOk = tryMountCompiledLayoutFallback();
                if (inflatedOk) {
                    applyInlineBoundsInternal();
                    notifyJsInlineSandboxState(true, "COMPILED_LAYOUT", ApkSandboxRuntime.shortClassName(activityClassName), err);
                } else {
                    mInlineMountedKey = "";
                    hideInlineSandboxInternal(false);
                    notifyJsInlineSandboxState(false, "ERROR", ApkSandboxRuntime.shortClassName(activityClassName), err);
                }
            }
        }
    }

    private boolean tryMountCompiledLayoutFallback() {
        if (mInlineSession == null || mInlineSandboxSurface == null) return false;
        String[] candidates = new String[]{"activity_main", "activity_apk_builder", "activity_termux", "main_activity"};
        int layoutId = 0;
        for (String cand : candidates) {
            layoutId = mInlineSession.guestResources.getIdentifier(cand, "layout", mInlineSession.guestPackageName);
            if (layoutId != 0) break;
        }
        if (layoutId == 0) return false;
        try {
            int themeId = ApkSandboxRuntime.resolveBestThemeId(mInlineSession, null);
            ApkSandboxRuntime.GuestPluginContext ctx = new ApkSandboxRuntime.GuestPluginContext(this, mInlineSession, themeId, this);
            View v = LayoutInflater.from(ctx).inflate(layoutId, mInlineSandboxSurface, false);
            mInlineSandboxSurface.removeAllViews();
            mInlineSandboxSurface.addView(v, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void popInlineGuestActivity() {
        if (mInlineBackStack.isEmpty()) return;
        ApkSandboxRuntime.GuestActivityRecord popped = mInlineBackStack.pop();
        int reqCode = popped.requestCode;
        Activity caller = popped.callerActivity;
        int resCode = ApkSandboxRuntime.extractActivityResultCode(popped.activity);
        Intent resData = ApkSandboxRuntime.extractActivityResultData(popped.activity);
        ApkSandboxRuntime.dispatchPause(popped.activity);
        ApkSandboxRuntime.dispatchStop(popped.activity);
        ApkSandboxRuntime.dispatchDestroy(popped.activity);

        ApkSandboxRuntime.GuestActivityRecord nextTop = mInlineBackStack.peek();
        if (nextTop != null) {
            remountInlineGuestRecord(nextTop);
            if (caller == nextTop.activity && reqCode >= 0) {
                ApkSandboxRuntime.dispatchActivityResult(nextTop.activity, reqCode, resCode, resData);
            }
            String shortAct = ApkSandboxRuntime.shortClassName(nextTop.className);
            if (mInlineFullscreenSub != null) {
                mInlineFullscreenSub.setText("⚡ LIVE SANDBOX (NO INSTALL) · " + shortAct
                    + (mInlineBackStack.size() > 1 ? (" [" + mInlineBackStack.size() + "]") : ""));
            }
            notifyJsInlineSandboxState(true, "SANDBOX", shortAct, "");
        } else {
            if (mInlineFullscreen) setInlineFullscreenInternal(false);
        }
    }

    private void checkAndPopFinishedInlineGuest() {
        ApkSandboxRuntime.GuestActivityRecord top = mInlineBackStack.peek();
        if (top != null && top.activity.isFinishing()) {
            popInlineGuestActivity();
        }
    }

    private void remountInlineGuestRecord(@NonNull ApkSandboxRuntime.GuestActivityRecord rec) {
        if (mInlineSandboxSurface == null) return;
        View content = rec.mountedContentView;
        if (content.getParent() instanceof ViewGroup) {
            ((ViewGroup) content.getParent()).removeView(content);
        }
        mInlineSandboxSurface.removeAllViews();
        mInlineSandboxSurface.addView(content, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        ApkSandboxRuntime.dispatchResume(rec.activity, new Instrumentation());
        content.requestLayout();
    }

    private void triggerInlineGuestBack() {
        ApkSandboxRuntime.GuestActivityRecord top = mInlineBackStack.peek();
        if (top == null) {
            if (mInlineFullscreen) setInlineFullscreenInternal(false);
            return;
        }
        try { top.activity.onBackPressed(); } catch (Throwable ignored) {}
        if (mInlineBackStack.size() > 1 || top.activity.isFinishing()) {
            popInlineGuestActivity();
        } else if (mInlineFullscreen) {
            setInlineFullscreenInternal(false);
        }
    }

    private void restartInlineSandbox() {
        if (mInlineProjectId.isEmpty()) return;
        mountInlineSandboxInternal(
            mInlineProjectId, "", mInlineTargetEntry,
            mLastLeftCss, mLastTopCss, mLastWidthCss, mLastHeightCss,
            mLastClipTopCss, mLastClipBottomCss, true
        );
    }

    private void applyInlineBoundsInternal() {
        if (mInlineSandboxHost == null) return;
        boolean hasMountedView = mInlineSandboxSurface != null && mInlineSandboxSurface.getChildCount() > 0;
        if (!mInlineVisible || (!mInlineFullscreen && !hasMountedView)) {
            if (mAppliedVisible || mInlineSandboxHost.getVisibility() != View.GONE) {
                mInlineSandboxHost.setVisibility(View.GONE);
                mAppliedVisible = false;
                mAppliedFullscreen = false;
            }
            return;
        }
        if (mInlineFullscreen) {
            if (mInlineFullscreenBar != null) mInlineFullscreenBar.setVisibility(View.VISIBLE);
            if (!mAppliedFullscreen || !mAppliedVisible) {
                FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
                lp.leftMargin = 0;
                lp.topMargin = 0;
                mInlineSandboxHost.setLayoutParams(lp);
                mInlineSandboxHost.setClipBounds(null);
                mInlineSandboxHost.setVisibility(View.VISIBLE);
                mInlineSandboxHost.bringToFront();
                mAppliedVisible = true;
                mAppliedFullscreen = true;
                mAppliedWidthPx = -1;
                mAppliedHeightPx = -1;
                mAppliedClipRect = null;
            }
            return;
        }

        if (mInlineFullscreenBar != null) mInlineFullscreenBar.setVisibility(View.GONE);
        if (mInlineConsoleVisible) toggleInlineConsole(false);

        float scale = mLastDpr > 0.1f ? mLastDpr : getResources().getDisplayMetrics().density;
        ProjectedBounds pb = projectCssBoundsToPixels(
            mLastLeftCss, mLastTopCss, mLastWidthCss, mLastHeightCss,
            mLastClipTopCss, mLastClipBottomCss, scale
        );
        if (!pb.visibleInClip) {
            if (mAppliedVisible || mInlineSandboxHost.getVisibility() != View.GONE) {
                mInlineSandboxHost.setVisibility(View.GONE);
                mAppliedVisible = false;
            }
            return;
        }

        boolean clipSame = (mAppliedClipRect == null && pb.clipRect == null)
            || (mAppliedClipRect != null && mAppliedClipRect.equals(pb.clipRect));
        if (mAppliedVisible && !mAppliedFullscreen
                && mAppliedLeftPx == pb.leftPx && mAppliedTopPx == pb.topPx
                && mAppliedWidthPx == pb.widthPx && mAppliedHeightPx == pb.heightPx
                && clipSame) {
            return;
        }

        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(pb.widthPx, pb.heightPx);
        lp.leftMargin = pb.leftPx;
        lp.topMargin = pb.topPx;
        mInlineSandboxHost.setLayoutParams(lp);
        mInlineSandboxHost.setClipBounds(pb.clipRect);
        if (!mAppliedVisible || mInlineSandboxHost.getVisibility() != View.VISIBLE) {
            mInlineSandboxHost.setVisibility(View.VISIBLE);
            mInlineSandboxHost.bringToFront();
        }
        mAppliedLeftPx = pb.leftPx;
        mAppliedTopPx = pb.topPx;
        mAppliedWidthPx = pb.widthPx;
        mAppliedHeightPx = pb.heightPx;
        mAppliedClipRect = pb.clipRect != null ? new Rect(pb.clipRect) : null;
        mAppliedVisible = true;
        mAppliedFullscreen = false;
    }

    private void launchIsolatedFullscreenSandboxProcess(@Nullable String projectId, @Nullable String targetEntry) {
        try {
            Intent i = new Intent(ApkBuilderActivity.this, NativeLivePreviewActivity.class);
            if (projectId != null && !projectId.isEmpty()) {
                i.putExtra(NativeLivePreviewActivity.EXTRA_PROJECT_ID, projectId);
            }
            if (targetEntry != null && !targetEntry.isEmpty()) {
                i.putExtra(NativeLivePreviewActivity.EXTRA_LAYOUT_NAME, targetEntry);
            }
            if (mInlineCurrentApkFile != null && mInlineCurrentApkFile.isFile()) {
                i.putExtra(NativeLivePreviewActivity.EXTRA_APK_PATH, mInlineCurrentApkFile.getAbsolutePath());
            }
            if (mInlineCurrentProjectDir != null && mInlineCurrentProjectDir.isDirectory()) {
                i.putExtra(NativeLivePreviewActivity.EXTRA_PROJECT_DIR, mInlineCurrentProjectDir.getAbsolutePath());
            }
            if (!mInlineCurrentAppLabel.isEmpty()) {
                i.putExtra(NativeLivePreviewActivity.EXTRA_APP_LABEL, mInlineCurrentAppLabel);
            }
            if (!mInlineCurrentPackage.isEmpty()) {
                i.putExtra(NativeLivePreviewActivity.EXTRA_PACKAGE_NAME, mInlineCurrentPackage);
            }
            if (!mInlineCurrentLauncherHint.isEmpty()) {
                i.putExtra(NativeLivePreviewActivity.EXTRA_LAUNCHER_HINT, mInlineCurrentLauncherHint);
            }
            startActivity(i);
        } catch (Exception e) {
            Toast.makeText(ApkBuilderActivity.this, "Could not open isolated full-screen sandbox: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void setInlineFullscreenInternal(boolean fullscreen) {
        if (fullscreen && mInlineUseIsolatedProcessOnFullscreen) {
            launchIsolatedFullscreenSandboxProcess(mInlineProjectId, mInlineTargetEntry);
            return;
        }
        if (fullscreen && mInlineBackStack.isEmpty() && !mInlineMountInFlight) {
            launchIsolatedFullscreenSandboxProcess(mInlineProjectId, mInlineTargetEntry);
            return;
        }
        mInlineFullscreen = fullscreen;
        if (mInlineFullscreen) {
            mInlineVisible = true;
        }
        applyInlineBoundsInternal();
        ApkSandboxRuntime.GuestActivityRecord top = mInlineBackStack.peek();
        notifyJsInlineSandboxState(
            mInlineVisible && top != null,
            top != null ? "SANDBOX" : "IDLE",
            top != null ? ApkSandboxRuntime.shortClassName(top.className) : "",
            ""
        );
        if (!mInlineFullscreen && mWebView != null) {
            mWebView.post(() -> {
                if (mWebView != null) {
                    mWebView.evaluateJavascript("window.__syncInlineSandboxRect && window.__syncInlineSandboxRect();", null);
                }
            });
        }
    }

    private void hideInlineSandboxInternal(boolean destroy) {
        mInlineVisible = false;
        mInlineFullscreen = false;
        if (destroy) {
            mInlineMountSeq.incrementAndGet();
            mInlineMountInFlight = false;
        }
        toggleInlineConsole(false);
        mAppliedVisible = false;
        mAppliedFullscreen = false;
        if (mInlineSandboxHost != null) {
            mInlineSandboxHost.setVisibility(View.GONE);
        }
        if (destroy) {
            destroyInlineSandboxGuests();
            ApkSandboxRuntime.stopAllGuestServices(mInlineSession);
            mInlineMountedKey = "";
            mInlineProjectId = "";
            mInlineTargetEntry = "";
            mInlineSession = null;
        } else {
            ApkSandboxRuntime.GuestActivityRecord top = mInlineBackStack.peek();
            if (top != null) {
                try { ApkSandboxRuntime.dispatchPause(top.activity); } catch (Throwable ignored) {}
            }
        }
    }

    private void destroyInlineSandboxGuests() {
        while (!mInlineBackStack.isEmpty()) {
            ApkSandboxRuntime.GuestActivityRecord rec = mInlineBackStack.pop();
            try { ApkSandboxRuntime.dispatchPause(rec.activity); } catch (Throwable ignored) {}
            try { ApkSandboxRuntime.dispatchStop(rec.activity); } catch (Throwable ignored) {}
            try { ApkSandboxRuntime.dispatchDestroy(rec.activity); } catch (Throwable ignored) {}
        }
        if (mInlineSandboxSurface != null) {
            mInlineSandboxSurface.removeAllViews();
        }
    }

    private void notifyJsInlineSandboxState(boolean mounted, @NonNull String mode,
                                            @NonNull String activityName, @NonNull String error) {
        if (mWebView == null) return;
        try {
            JSONObject payload = new JSONObject()
                .put("mounted", mounted)
                .put("mode", mode)
                .put("activity", activityName)
                .put("fullscreen", mInlineFullscreen)
                .put("stack_depth", mInlineBackStack.size())
                .put("error", error);
            String js = "window.__onInlineSandboxState && window.__onInlineSandboxState(" + payload.toString() + ");";
            mWebView.post(() -> {
                if (mWebView != null) mWebView.evaluateJavascript(js, null);
            });
        } catch (Exception ignored) {
        }
    }

    @NonNull
    private Button makeInlineBarBtn(@NonNull String label, @NonNull String bgHex, int textColor) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextColor(textColor);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        b.setAllCaps(false);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setPadding(dp(8), dp(4), dp(8), dp(4));
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(Color.parseColor(bgHex));
        gd.setCornerRadius(dp(6));
        b.setBackground(gd);
        b.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30)));
        return b;
    }

    private int dp(int val) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, val, getResources().getDisplayMetrics()));
    }

    public final class NativeAndroidBridge {

        @JavascriptInterface
        public void installArtifact(@NonNull String artifactId) {
            runOnUiThread(() -> {
                try {
                    JSONObject art = ApkBuilderDatabaseHelper.getInstance(ApkBuilderActivity.this)
                        .getArtifact(artifactId, ApkBuilderDatabaseHelper.DEFAULT_OWNER_ID);
                    if (art == null) {
                        Toast.makeText(ApkBuilderActivity.this, "Artifact not found", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    File apkFile = new File(art.optString("storage_location"));
                    if (!apkFile.isFile()) {
                        Toast.makeText(ApkBuilderActivity.this, "APK file missing on disk", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    try {
                        android.content.pm.PackageInfo pi = getPackageManager().getPackageArchiveInfo(apkFile.getAbsolutePath(), 0);
                        if (pi != null && pi.applicationInfo != null
                                && (pi.applicationInfo.flags & android.content.pm.ApplicationInfo.FLAG_TEST_ONLY) != 0) {
                            Toast.makeText(ApkBuilderActivity.this,
                                "Warning: APK has android:testOnly=\"true\" — rebuild cleanly to install via Package Installer.",
                                Toast.LENGTH_LONG).show();
                        }
                    } catch (Throwable ignored) {
                    }
                    String authority = getPackageName() + ".apkbuilder.fileprovider";
                    Uri contentUri = FileProvider.getUriForFile(ApkBuilderActivity.this, authority, apkFile);
                    Intent installIntent = new Intent(Intent.ACTION_VIEW);
                    installIntent.setDataAndType(contentUri, "application/vnd.android.package-archive");
                    installIntent.setClipData(ClipData.newRawUri("apk", contentUri));
                    installIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(installIntent);
                } catch (Exception e) {
                    Toast.makeText(ApkBuilderActivity.this, "Install failed: " + e.getMessage(), Toast.LENGTH_LONG).show();
                }
            });
        }

        @JavascriptInterface
        @NonNull
        public String getSessionToken() {
            try {
                return ApkBuilderLocalServer.getInstance(ApkBuilderActivity.this).getSessionToken();
            } catch (Throwable ignored) {
                return "";
            }
        }

        @JavascriptInterface
        public void openTermuxTerminal() {
            runOnUiThread(() -> {
                Intent i = new Intent(ApkBuilderActivity.this, TermuxActivity.class);
                i.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
                startActivity(i);
            });
        }

        @JavascriptInterface
        public void openEmbeddedX11() {
            runOnUiThread(() -> {
                try {
                    Intent i = new Intent(ApkBuilderActivity.this, com.termux.x11.MainActivity.class);
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
                    startActivity(i);
                } catch (Exception e) {
                    Toast.makeText(ApkBuilderActivity.this,
                        "Could not open embedded X11 display: " + e.getMessage(), Toast.LENGTH_LONG).show();
                }
            });
        }

        @JavascriptInterface
        public void openProotShell(@NonNull String alias) {
            final String safeAlias = ProotDesktopPreset.sanitizeAlias(alias);
            runOnUiThread(() -> {
                try {
                    File shBin = new File(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH, "sh");
                    if (shBin.isFile()) {
                        Intent svc = new Intent(ApkBuilderActivity.this, TermuxService.class);
                        svc.setAction(TermuxConstants.TERMUX_APP.TERMUX_SERVICE.ACTION_SERVICE_EXECUTE);
                        svc.setData(Uri.fromFile(shBin));
                        svc.putExtra(TermuxConstants.TERMUX_APP.TERMUX_SERVICE.EXTRA_ARGUMENTS,
                            new String[]{"-c", "mkdir -p \"$HOME/" + ProotDesktopPreset.HOST_PROJECTS_REL_HOME + "\" 2>/dev/null || true; "
                                + "echo '[PRoot] GitForge Studio projects mounted at " + ProotDesktopPreset.GUEST_WORKSPACE_MOUNT + "'; "
                                + "proot-distro login " + ProotDesktopPreset.shQuote(safeAlias)
                                + " --shared-tmp --bind \"$HOME/" + ProotDesktopPreset.HOST_PROJECTS_REL_HOME + ":" + ProotDesktopPreset.GUEST_WORKSPACE_MOUNT
                                + "\"; echo ''; echo '[PRoot shell exited]'; exec bash"});
                        svc.putExtra(TermuxConstants.TERMUX_APP.TERMUX_SERVICE.EXTRA_WORKDIR, TermuxConstants.TERMUX_HOME_DIR_PATH);
                        svc.putExtra(TermuxConstants.TERMUX_APP.TERMUX_SERVICE.EXTRA_BACKGROUND, false);
                        svc.putExtra(TermuxConstants.TERMUX_APP.TERMUX_SERVICE.EXTRA_SESSION_ACTION,
                            String.valueOf(TermuxConstants.TERMUX_APP.TERMUX_SERVICE.VALUE_EXTRA_SESSION_ACTION_SWITCH_TO_NEW_SESSION_AND_OPEN_ACTIVITY));
                        svc.putExtra(TermuxConstants.TERMUX_APP.TERMUX_SERVICE.EXTRA_SHELL_NAME, "PRoot: " + safeAlias);
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            startForegroundService(svc);
                        } else {
                            startService(svc);
                        }
                        return;
                    }
                } catch (Exception ignored) {
                }
                Intent fallback = new Intent(ApkBuilderActivity.this, TermuxActivity.class);
                fallback.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
                startActivity(fallback);
            });
        }

        @JavascriptInterface
        public boolean copyToClipboard(@NonNull String text) {
            try {
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm == null) return false;
                cm.setPrimaryClip(ClipData.newPlainText("GitForge Studio", text));
                return true;
            } catch (Exception e) {
                return false;
            }
        }

        @JavascriptInterface
        public void enforceBlackStatusBarFromUi() {
            runOnUiThread(ApkBuilderActivity.this::enforceBlackStatusBar);
        }

        private boolean isBatteryOptimizationIgnored() {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true;
            try {
                PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                return pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
            } catch (Exception e) {
                return false;
            }
        }

        @JavascriptInterface
        @SuppressLint("BatteryLife")
        public void requestIgnoreBatteryOptimizations() {
            runOnUiThread(() -> {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
                    Toast.makeText(ApkBuilderActivity.this, "Background builds are already unrestricted on this Android version", Toast.LENGTH_SHORT).show();
                    return;
                }
                try {
                    Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                    i.setData(Uri.parse("package:" + getPackageName()));
                    startActivity(i);
                } catch (Exception e) {
                    try {
                        startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
                    } catch (Exception ignored) {
                        Toast.makeText(ApkBuilderActivity.this, "Open Android Settings > Battery > Unrestricted for Termux", Toast.LENGTH_LONG).show();
                    }
                }
            });
        }

        @JavascriptInterface
        @NonNull
        public String getBackgroundBuildStatus() {
            JSONObject obj = new JSONObject();
            try {
                obj.put("battery_unrestricted", isBatteryOptimizationIgnored());
                obj.put("notifications_enabled", NotificationManagerCompat.from(ApkBuilderActivity.this).areNotificationsEnabled());
                obj.put("service_running", ApkBuildForegroundService.isRunning());
                obj.put("wake_lock_held", ApkBuildForegroundService.isWakeLockHeld());
                obj.put("active_builds_count", ApkBuildOrchestrator.getInstance(ApkBuilderActivity.this).getActiveBuildSnapshots().size());
            } catch (Exception ignored) {
            }
            return obj.toString();
        }

        @JavascriptInterface
        public void launchNativeLivePreview(@NonNull String projectId, @Nullable String artifactId, @Nullable String layoutName) {
            mInlineMountExecutor.execute(() -> {
                Intent i = new Intent(ApkBuilderActivity.this, NativeLivePreviewActivity.class);
                i.putExtra(NativeLivePreviewActivity.EXTRA_PROJECT_ID, projectId);
                if (artifactId != null && !artifactId.isEmpty()) {
                    i.putExtra(NativeLivePreviewActivity.EXTRA_ARTIFACT_ID, artifactId);
                }
                if (layoutName != null && !layoutName.isEmpty()) {
                    i.putExtra(NativeLivePreviewActivity.EXTRA_LAYOUT_NAME, layoutName);
                }
                try {
                    ApkBuilderDatabaseHelper db = ApkBuilderDatabaseHelper.getInstance(ApkBuilderActivity.this);
                    JSONObject proj = db.getProject(projectId, ApkBuilderDatabaseHelper.DEFAULT_OWNER_ID);
                    if (proj != null) {
                        File projDir = new File(proj.optString("source_location", ""));
                        if (projDir.isDirectory()) {
                            i.putExtra(NativeLivePreviewActivity.EXTRA_PROJECT_DIR, projDir.getAbsolutePath());
                        }
                        File apkFile = null;
                        if (artifactId != null && !artifactId.isEmpty()) {
                            JSONObject art = db.getArtifact(artifactId, ApkBuilderDatabaseHelper.DEFAULT_OWNER_ID);
                            if (art != null) {
                                File f = new File(art.optString("storage_location", ""));
                                if (f.isFile()) apkFile = f;
                            }
                        }
                        if (apkFile == null) {
                            apkFile = LiveAppPreviewManager.findLatestApkOnDisk(db, ApkBuilderDatabaseHelper.DEFAULT_OWNER_ID, projectId, projDir);
                        }
                        if (apkFile != null && apkFile.isFile()) {
                            i.putExtra(NativeLivePreviewActivity.EXTRA_APK_PATH, apkFile.getAbsolutePath());
                        }
                        i.putExtra(NativeLivePreviewActivity.EXTRA_APP_LABEL, proj.optString("name", "Android App"));
                        i.putExtra(NativeLivePreviewActivity.EXTRA_PACKAGE_NAME, proj.optString("package_name", ""));
                    }
                } catch (Throwable ignored) {
                }
                runOnUiThread(() -> {
                    try {
                        startActivity(i);
                    } catch (Exception e) {
                        Toast.makeText(ApkBuilderActivity.this, "Could not launch native preview: " + e.getMessage(), Toast.LENGTH_LONG).show();
                    }
                });
            });
        }

        @JavascriptInterface
        public boolean launchInstalledApp(@NonNull String packageName, boolean splitScreen) {
            try {
                Intent launch = getPackageManager().getLaunchIntentForPackage(packageName);
                if (launch == null) {
                    runOnUiThread(() -> Toast.makeText(ApkBuilderActivity.this,
                        "App not installed yet (" + packageName + "). Install the built APK first.", Toast.LENGTH_SHORT).show());
                    return false;
                }
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                if (splitScreen && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    launch.addFlags(Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT);
                }
                runOnUiThread(() -> startActivity(launch));
                return true;
            } catch (Exception e) {
                runOnUiThread(() -> Toast.makeText(ApkBuilderActivity.this, "Launch failed: " + e.getMessage(), Toast.LENGTH_LONG).show());
                return false;
            }
        }

        @JavascriptInterface
        public void openAppSystemSettings(@NonNull String packageName) {
            runOnUiThread(() -> {
                try {
                    Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
                    i.setData(Uri.parse("package:" + packageName));
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(i);
                } catch (Exception e) {
                    Toast.makeText(ApkBuilderActivity.this, "Could not open App Info: " + e.getMessage(), Toast.LENGTH_SHORT).show();
                }
            });
        }

        @JavascriptInterface
        public void uninstallApp(@NonNull String packageName) {
            runOnUiThread(() -> {
                try {
                    Intent i = new Intent(Intent.ACTION_DELETE);
                    i.setData(Uri.parse("package:" + packageName));
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(i);
                } catch (Exception e) {
                    Toast.makeText(ApkBuilderActivity.this, "Uninstall failed: " + e.getMessage(), Toast.LENGTH_SHORT).show();
                }
            });
        }

        @JavascriptInterface
        public void mountInlineSandbox(@NonNull String projectId, @Nullable String artifactId,
                                       @Nullable String targetEntry,
                                       float leftCss, float topCss, float widthCss, float heightCss,
                                       float clipTopCss, float clipBottomCss, boolean forceReload) {
            runOnUiThread(() -> mountInlineSandboxInternal(
                projectId, artifactId, targetEntry,
                leftCss, topCss, widthCss, heightCss,
                clipTopCss, clipBottomCss, forceReload));
        }

        @JavascriptInterface
        public void updateInlineSandboxBounds(float leftCss, float topCss, float widthCss, float heightCss,
                                              float clipTopCss, float clipBottomCss, boolean visible) {
            runOnUiThread(() -> {
                mLastLeftCss = leftCss;
                mLastTopCss = topCss;
                mLastWidthCss = widthCss;
                mLastHeightCss = heightCss;
                mLastClipTopCss = clipTopCss;
                mLastClipBottomCss = clipBottomCss;
                if (mInlineMountInFlight) return;
                if (!mInlineFullscreen) {
                    mInlineVisible = visible && (!mInlineBackStack.isEmpty() || (mInlineSandboxSurface != null && mInlineSandboxSurface.getChildCount() > 0));
                }
                applyInlineBoundsInternal();
            });
        }

        @JavascriptInterface
        public void hideInlineSandbox(boolean destroy) {
            runOnUiThread(() -> hideInlineSandboxInternal(destroy));
        }

        @JavascriptInterface
        public void setInlineSandboxFullscreen(boolean fullscreen) {
            runOnUiThread(() -> setInlineFullscreenInternal(fullscreen));
        }

        @JavascriptInterface
        public void inlineSandboxGoBack() {
            runOnUiThread(ApkBuilderActivity.this::triggerInlineGuestBack);
        }

        @JavascriptInterface
        public void inlineSandboxRestart() {
            runOnUiThread(ApkBuilderActivity.this::restartInlineSandbox);
        }

        @JavascriptInterface
        public void setInlineViewInspectorEnabled(boolean enabled) {
            runOnUiThread(() -> setInlineInspectorEnabledInternal(enabled));
        }

        @JavascriptInterface
        public void highlightInlineViewBounds(int left, int top, int width, int height, @Nullable String label) {
            runOnUiThread(() -> highlightInlineViewBoundsInternal(left, top, width, height, label));
        }

        @JavascriptInterface
        @NonNull
        public String captureInlineViewHierarchy() {
            final java.util.concurrent.atomic.AtomicReference<String> ref = new java.util.concurrent.atomic.AtomicReference<>("{\"ok\":true,\"nodes\":[]}");
            final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
            runOnUiThread(() -> {
                try {
                    JSONObject tree = LivePreviewViewInspector.inspectViewHierarchy(
                        mInlineSandboxSurface,
                        mInlineSession != null ? mInlineSession.guestResources : null);
                    ref.set(tree.toString());
                } catch (Throwable ignored) {
                } finally {
                    latch.countDown();
                }
            });
            try {
                latch.await(2, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            return ref.get();
        }

        @JavascriptInterface
        public void invalidateInlineSandbox(@NonNull String projectId) {
            ApkSandboxRuntime.invalidateProjectSession(projectId);
            runOnUiThread(() -> {
                if (projectId.equals(mInlineProjectId)) {
                    mInlineMountedKey = "";
                }
            });
        }

    }
}
