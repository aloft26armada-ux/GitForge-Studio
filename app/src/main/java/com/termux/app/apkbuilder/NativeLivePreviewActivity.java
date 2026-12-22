package com.termux.app.apkbuilder;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.Instrumentation;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Looper;
import android.os.MessageQueue;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.RadioButton;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.card.MaterialCardView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Zero-Install Live Real App Preview Host Activity.
 *
 * Runs your compiled Android APK directly inside an isolated virtual container on the physical
 * device WITHOUT installing it:
 *  - Tier 1 (Full Zero-Install Sandbox Runtime): executes the APK's real DEX bytecode, real
 *    Application & Activities (Activity / AppCompatActivity / Jetpack Compose ComponentActivity),
 *    real Resources/Themes/Assets, real native .so libs, real click handlers, and real multi-screen
 *    Activity back stack navigation via SandboxInstrumentation.
 *  - Tier 2 (Compiled APK ClassLoader Layout Fallback): if a guest Activity crashes in onCreate(),
 *    displays the live crash trace in the console drawer and inflates its compiled layout with the
 *    guest's real ClassLoader & Theme.
 *  - Tier 3 (Instant Pre-Build Source Preview): renders live res/layout/*.xml or assets/index.html
 *    as real native Android widgets before your first APK build.
 */
public final class NativeLivePreviewActivity extends AppCompatActivity implements ApkSandboxRuntime.GuestActivityRouter {

    public static final String EXTRA_PROJECT_ID = "preview_project_id";
    public static final String EXTRA_ARTIFACT_ID = "preview_artifact_id";
    public static final String EXTRA_LAYOUT_NAME = "preview_layout_name";
    public static final String EXTRA_APK_PATH = "preview_apk_path";
    public static final String EXTRA_PROJECT_DIR = "preview_project_dir";
    public static final String EXTRA_APP_LABEL = "preview_app_label";
    public static final String EXTRA_PACKAGE_NAME = "preview_package_name";
    public static final String EXTRA_LAUNCHER_HINT = "preview_launcher_hint";

    private String mProjectId = "";
    private String mArtifactId = "";
    private String mRequestedTarget = "";
    private String mExtraApkPath = "";
    private String mExtraProjectDir = "";
    private String mExtraAppLabel = "";
    private String mExtraPackageName = "";
    private String mExtraLauncherHint = "";
    private String mTargetPackage = "";
    private String mManifestLauncherHint = "";
    private File mProjectDir;
    private File mApkFile;
    private final ExecutorService mLoadExecutor = Executors.newSingleThreadExecutor();

    private ApkSandboxRuntime.SandboxSession mSandboxSession;
    private final Deque<ApkSandboxRuntime.GuestActivityRecord> mGuestBackStack = new ArrayDeque<>();

    private FrameLayout mAppSurfaceContainer;
    private LinearLayout mConsoleDrawer;
    private TextView mConsoleTextView;
    private TextView mModeBadge;
    private TextView mAppTitleView;
    private Spinner mScreenSpinner;
    private Button mBackBtn;
    private final List<String> mScreenEntries = new ArrayList<>();
    private final List<String> mScreenLabels = new ArrayList<>();
    private String mCurrentMountedEntry = "";
    private boolean mSpinnerInitializing = false;
    private boolean mConsoleVisible = false;

    private final MessageQueue.IdleHandler mGuestFinishWatcher = () -> {
        checkAndPopFinishedGuest();
        return true;
    };

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                WebView.setDataDirectorySuffix("preview_sandbox");
            } catch (Throwable ignored) {
            }
        }
        super.onCreate(savedInstanceState);
        enforceBlackStatusBar();

        mProjectId = getIntent().getStringExtra(EXTRA_PROJECT_ID);
        if (mProjectId == null) mProjectId = "";
        mArtifactId = getIntent().getStringExtra(EXTRA_ARTIFACT_ID);
        if (mArtifactId == null) mArtifactId = "";
        String reqTarget = getIntent().getStringExtra(EXTRA_LAYOUT_NAME);
        if (reqTarget != null) mRequestedTarget = reqTarget.trim();
        String apkP = getIntent().getStringExtra(EXTRA_APK_PATH);
        if (apkP != null) mExtraApkPath = apkP.trim();
        String projD = getIntent().getStringExtra(EXTRA_PROJECT_DIR);
        if (projD != null) mExtraProjectDir = projD.trim();
        String appL = getIntent().getStringExtra(EXTRA_APP_LABEL);
        if (appL != null) mExtraAppLabel = appL.trim();
        String pkgN = getIntent().getStringExtra(EXTRA_PACKAGE_NAME);
        if (pkgN != null) mExtraPackageName = pkgN.trim();
        String lHint = getIntent().getStringExtra(EXTRA_LAUNCHER_HINT);
        if (lHint != null) mExtraLauncherHint = lHint.trim();

        buildRootChrome();
        Looper.myQueue().addIdleHandler(mGuestFinishWatcher);
        reloadSandboxAndLaunch();
    }

    @Override
    protected void onResume() {
        super.onResume();
        ApkSandboxRuntime.GuestActivityRecord top = mGuestBackStack.peek();
        if (top != null) {
            ApkSandboxRuntime.dispatchResume(top.activity, new Instrumentation());
        }
    }

    @Override
    protected void onPause() {
        ApkSandboxRuntime.GuestActivityRecord top = mGuestBackStack.peek();
        if (top != null) {
            ApkSandboxRuntime.dispatchPause(top.activity);
        }
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        try {
            Looper.myQueue().removeIdleHandler(mGuestFinishWatcher);
        } catch (Throwable ignored) {
        }
        destroyAllGuestActivities();
        ApkSandboxRuntime.stopAllGuestServices(mSandboxSession);
        mLoadExecutor.shutdownNow();
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        if (mConsoleVisible) {
            toggleConsoleDrawer(false);
            return;
        }
        ApkSandboxRuntime.GuestActivityRecord top = mGuestBackStack.peek();
        if (top != null) {
            try {
                top.activity.onBackPressed();
            } catch (Throwable t) {
                ApkSandboxRuntime.appendLog(mProjectId, "ERR", "onBackPressed: " + ApkSandboxRuntime.rootCauseMessage(t));
            }
            if (top.activity.isFinishing() || mGuestBackStack.size() > 1) {
                if (popTopGuestActivity()) return;
            } else {
                // Root guest activity received back; close preview only if it called finish()
                if (top.activity.isFinishing()) {
                    finish();
                }
                return;
            }
        }
        super.onBackPressed();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, @Nullable Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        ApkSandboxRuntime.GuestActivityRecord top = mGuestBackStack.peek();
        if (top != null) {
            ApkSandboxRuntime.dispatchActivityResult(top.activity, requestCode, resultCode, data);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        ApkSandboxRuntime.GuestActivityRecord top = mGuestBackStack.peek();
        if (top != null) {
            ApkSandboxRuntime.dispatchRequestPermissionsResult(top.activity, requestCode, permissions, grantResults);
        }
    }

    @Override
    public void onConfigurationChanged(@NonNull Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        ApkSandboxRuntime.GuestActivityRecord top = mGuestBackStack.peek();
        if (top != null) {
            try {
                top.activity.onConfigurationChanged(newConfig);
            } catch (Throwable ignored) {
            }
        }
    }

    @Override
    public void onGuestStartActivity(@NonNull Intent intent, int requestCode) {
        runOnUiThread(() -> {
            if (mSandboxSession == null) return;
            String targetCls = ApkSandboxRuntime.resolveIntentTargetClass(mSandboxSession, intent);
            if (targetCls == null) return;
            launchGuestActivityOnStack(targetCls, intent, requestCode);
        });
    }

    private void enforceBlackStatusBar() {
        try {
            Window w = getWindow();
            if (w == null) return;
            w.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
            w.clearFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS);
            w.setStatusBarColor(Color.BLACK);
            w.setNavigationBarColor(Color.BLACK);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                WindowInsetsController c = w.getInsetsController();
                if (c != null) {
                    c.setSystemBarsAppearance(0, WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS);
                }
            }
        } catch (Exception ignored) {
        }
    }

    private void buildRootChrome() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#0B1120"));
        root.setFitsSystemWindows(true);
        root.setLayoutParams(new ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Compact floating developer control bar at top
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(Color.parseColor("#1D222B"));
        bar.setPadding(dp(6), dp(5), dp(6), dp(5));

        Button closeBtn = makeMiniBarButton("✕", "#374151", Color.WHITE);
        closeBtn.setOnClickListener(v -> finish());
        bar.addView(closeBtn);

        mBackBtn = makeMiniBarButton("◁", "#263042", Color.WHITE);
        LinearLayout.LayoutParams backLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30));
        backLp.setMargins(dp(4), 0, 0, 0);
        mBackBtn.setLayoutParams(backLp);
        mBackBtn.setOnClickListener(v -> onBackPressed());
        bar.addView(mBackBtn);

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        titleLp.setMargins(dp(7), 0, dp(5), 0);
        titleCol.setLayoutParams(titleLp);

        mAppTitleView = new TextView(this);
        mAppTitleView.setText("Live Sandbox");
        mAppTitleView.setTextColor(Color.WHITE);
        mAppTitleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        mAppTitleView.setTypeface(null, Typeface.BOLD);
        mAppTitleView.setSingleLine(true);
        titleCol.addView(mAppTitleView);

        mModeBadge = new TextView(this);
        mModeBadge.setText("STARTING SANDBOX...");
        mModeBadge.setTextColor(Color.parseColor("#34F5A8"));
        mModeBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
        mModeBadge.setSingleLine(true);
        titleCol.addView(mModeBadge);
        bar.addView(titleCol);

        mScreenSpinner = new Spinner(this);
        LinearLayout.LayoutParams spinLp = new LinearLayout.LayoutParams(dp(112), dp(30));
        spinLp.setMargins(0, 0, dp(4), 0);
        mScreenSpinner.setLayoutParams(spinLp);
        mScreenSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (mSpinnerInitializing) return;
                if (position >= 0 && position < mScreenEntries.size()) {
                    String chosen = mScreenEntries.get(position);
                    if (chosen.equals(mCurrentMountedEntry)) return;
                    openSelectedEntry(chosen);
                }
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });
        bar.addView(mScreenSpinner);

        Button logBtn = makeMiniBarButton("📋", "#263042", Color.parseColor("#FBBF24"));
        logBtn.setOnClickListener(v -> toggleConsoleDrawer(!mConsoleVisible));
        bar.addView(logBtn);

        Button reloadBtn = makeMiniBarButton("↻", "#263042", Color.parseColor("#00F0FF"));
        LinearLayout.LayoutParams relLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30));
        relLp.setMargins(dp(4), 0, 0, 0);
        reloadBtn.setLayoutParams(relLp);
        reloadBtn.setOnClickListener(v -> {
            ApkSandboxRuntime.invalidateProjectSession(mProjectId);
            reloadSandboxAndLaunch();
            Toast.makeText(this, "Live Sandbox restarted", Toast.LENGTH_SHORT).show();
        });
        bar.addView(reloadBtn);

        root.addView(bar);

        // Glowing 1dp neon divider
        View divider = new View(this);
        divider.setBackgroundColor(Color.parseColor("#00F0FF"));
        divider.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));
        root.addView(divider);

        // Layered body: real app surface + toggleable live console drawer
        FrameLayout bodyLayer = new FrameLayout(this);
        bodyLayer.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        mAppSurfaceContainer = new FrameLayout(this);
        mAppSurfaceContainer.setLayoutParams(new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        mAppSurfaceContainer.setBackgroundColor(Color.parseColor("#0F172A"));
        bodyLayer.addView(mAppSurfaceContainer);

        // Toggleable Sandbox Console / Crash Inspector Overlay
        mConsoleDrawer = new LinearLayout(this);
        mConsoleDrawer.setOrientation(LinearLayout.VERTICAL);
        mConsoleDrawer.setBackgroundColor(Color.parseColor("#EE0B1120"));
        mConsoleDrawer.setPadding(dp(10), dp(8), dp(10), dp(10));
        mConsoleDrawer.setVisibility(View.GONE);
        FrameLayout.LayoutParams consoleLp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(260), Gravity.BOTTOM);
        mConsoleDrawer.setLayoutParams(consoleLp);

        LinearLayout cHead = new LinearLayout(this);
        cHead.setOrientation(LinearLayout.HORIZONTAL);
        cHead.setGravity(Gravity.CENTER_VERTICAL);
        TextView cTitle = new TextView(this);
        cTitle.setText("📋 Live Sandbox Console");
        cTitle.setTextColor(Color.parseColor("#00F0FF"));
        cTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        cTitle.setTypeface(null, Typeface.BOLD);
        cTitle.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        cHead.addView(cTitle);

        Button copyLogBtn = makeMiniBarButton("Copy", "#263042", Color.WHITE);
        copyLogBtn.setOnClickListener(v -> {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("Sandbox Logs", ApkSandboxRuntime.getLogs(mProjectId)));
                Toast.makeText(this, "Copied sandbox logs", Toast.LENGTH_SHORT).show();
            }
        });
        cHead.addView(copyLogBtn);

        Button resetDataBtn = makeMiniBarButton("🧹 Reset Data", "#7F1D1D", Color.WHITE);
        LinearLayout.LayoutParams rdLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30));
        rdLp.setMargins(dp(4), 0, 0, 0);
        resetDataBtn.setLayoutParams(rdLp);
        resetDataBtn.setOnClickListener(v -> {
            if (!mTargetPackage.isEmpty()) {
                ApkSandboxRuntime.clearSandboxData(this, mTargetPackage);
                ApkSandboxRuntime.invalidateProjectSession(mProjectId);
                reloadSandboxAndLaunch();
                Toast.makeText(this, "Cleared sandbox app data & restarted", Toast.LENGTH_SHORT).show();
            }
        });
        cHead.addView(resetDataBtn);

        Button hideLogBtn = makeMiniBarButton("✕", "#374151", Color.WHITE);
        LinearLayout.LayoutParams hlLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30));
        hlLp.setMargins(dp(4), 0, 0, 0);
        hideLogBtn.setLayoutParams(hlLp);
        hideLogBtn.setOnClickListener(v -> toggleConsoleDrawer(false));
        cHead.addView(hideLogBtn);
        mConsoleDrawer.addView(cHead);

        ScrollView cScroll = new ScrollView(this);
        cScroll.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        mConsoleTextView = new TextView(this);
        mConsoleTextView.setTextColor(Color.parseColor("#E2E8F0"));
        mConsoleTextView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        mConsoleTextView.setTypeface(Typeface.MONOSPACE);
        mConsoleTextView.setPadding(0, dp(6), 0, dp(6));
        cScroll.addView(mConsoleTextView);
        mConsoleDrawer.addView(cScroll);

        bodyLayer.addView(mConsoleDrawer);
        root.addView(bodyLayer);

        setContentView(root);
    }

    private void toggleConsoleDrawer(boolean show) {
        mConsoleVisible = show;
        mConsoleDrawer.setVisibility(show ? View.VISIBLE : View.GONE);
        if (show) refreshConsoleView();
    }

    private void refreshConsoleView() {
        String logs = ApkSandboxRuntime.getLogs(mProjectId);
        mConsoleTextView.setText(logs.isEmpty() ? "No sandbox runtime events yet." : logs);
    }

    private void reloadSandboxAndLaunch() {
        destroyAllGuestActivities();
        mSandboxSession = null;
        mModeBadge.setText("⏳ STAGING ISOLATED SANDBOX...");
        showMessageSurface("Loading app in isolated sandbox process...");

        mLoadExecutor.execute(() -> {
            File projDir = !mExtraProjectDir.isEmpty() ? new File(mExtraProjectDir) : null;
            File apkFile = !mExtraApkPath.isEmpty() ? new File(mExtraApkPath) : null;
            String pkgName = mExtraPackageName;
            String appLabel = mExtraAppLabel.isEmpty() ? "Android App" : mExtraAppLabel;
            String launcherHint = mExtraLauncherHint;

            // Fall back to DB only if Intent extras were not supplied
            if ((projDir == null || !projDir.isDirectory()) || (apkFile == null || !apkFile.isFile())) {
                try {
                    ApkBuilderDatabaseHelper db = ApkBuilderDatabaseHelper.getInstance(NativeLivePreviewActivity.this);
                    JSONObject proj = !mProjectId.isEmpty() ? db.getProject(mProjectId, ApkBuilderDatabaseHelper.DEFAULT_OWNER_ID) : null;
                    if (proj == null) {
                        List<JSONObject> all = db.listProjects(ApkBuilderDatabaseHelper.DEFAULT_OWNER_ID);
                        if (!all.isEmpty()) {
                            proj = all.get(0);
                            mProjectId = proj.optString("id", "");
                        }
                    }
                    if (proj != null) {
                        if (projDir == null || !projDir.isDirectory()) {
                            projDir = new File(proj.optString("source_location", ""));
                        }
                        if (pkgName.isEmpty()) pkgName = proj.optString("package_name", "");
                        if (mExtraAppLabel.isEmpty()) appLabel = proj.optString("name", "Android App");
                        if (apkFile == null || !apkFile.isFile()) {
                            if (!mArtifactId.isEmpty()) {
                                JSONObject art = db.getArtifact(mArtifactId, ApkBuilderDatabaseHelper.DEFAULT_OWNER_ID);
                                if (art != null) {
                                    File f = new File(art.optString("storage_location", ""));
                                    if (f.isFile()) apkFile = f;
                                }
                            }
                            if (apkFile == null && projDir != null) {
                                apkFile = LiveAppPreviewManager.findLatestApkOnDisk(db, ApkBuilderDatabaseHelper.DEFAULT_OWNER_ID, mProjectId, projDir);
                            }
                        }
                    }
                } catch (Throwable ignored) {
                }
            }

            if (projDir == null && (apkFile == null || !apkFile.isFile())) {
                runOnUiThread(() -> showMessageSurface("No Android project or APK found. Create or build a project in GitForge Studio first."));
                return;
            }

            File resDir = projDir != null ? LiveAppPreviewManager.resolveResDir(projDir) : null;
            if (projDir != null && projDir.isDirectory()) {
                Map<String, String> strings = new LinkedHashMap<>();
                if (resDir != null) {
                    LiveAppPreviewManager.parseValuesResources(new File(resDir, "values"), strings, new LinkedHashMap<>(), new LinkedHashMap<>());
                }
                JSONObject mf = LiveAppPreviewManager.parseManifestAndPackage(projDir, pkgName, appLabel, strings);
                pkgName = mf.optString("package_name", pkgName);
                if (launcherHint.isEmpty()) launcherHint = mf.optString("launcher_activity", "");
                appLabel = mf.optString("app_label", appLabel);
            }

            ApkSandboxRuntime.SandboxSession prepared = null;
            if (apkFile != null && apkFile.isFile()) {
                try {
                    prepared = ApkSandboxRuntime.prepareSessionOffUiThread(NativeLivePreviewActivity.this, mProjectId, apkFile, launcherHint);
                    pkgName = prepared.guestPackageName;
                    appLabel = prepared.appLabel;
                } catch (Throwable t) {
                    ApkSandboxRuntime.appendLog(mProjectId, "ERR", "Sandbox load failed: " + ApkSandboxRuntime.rootCauseMessage(t)
                        + "\n" + ApkSandboxRuntime.stackTraceToString(t));
                }
            }

            final File finalProjDir = projDir;
            final File finalApkFile = apkFile;
            final File finalResDir = resDir;
            final String finalPkg = pkgName;
            final String finalLabel = appLabel;
            final String finalLauncherHint = launcherHint;
            final ApkSandboxRuntime.SandboxSession finalSession = prepared;

            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                mProjectDir = finalProjDir;
                mApkFile = finalApkFile;
                mTargetPackage = finalPkg;
                mManifestLauncherHint = finalLauncherHint;
                mAppTitleView.setText(finalLabel);
                mSandboxSession = finalSession;
                if (mSandboxSession != null) {
                    ApkSandboxRuntime.ensureGuestApplicationInitialized(NativeLivePreviewActivity.this, mSandboxSession);
                }

                // Populate top Screen/Activity selector
                mScreenEntries.clear();
                mScreenLabels.clear();
                if (mSandboxSession != null) {
                    for (String actCls : mSandboxSession.declaredActivities) {
                        mScreenEntries.add("activity:" + actCls);
                        boolean isMain = actCls.equals(mSandboxSession.launcherActivityClass);
                        mScreenLabels.add((isMain ? "⚡ " : "▶ ") + ApkSandboxRuntime.shortClassName(actCls));
                    }
                    if (mScreenEntries.isEmpty() && !mSandboxSession.launcherActivityClass.isEmpty()) {
                        mScreenEntries.add("activity:" + mSandboxSession.launcherActivityClass);
                        mScreenLabels.add("⚡ " + ApkSandboxRuntime.shortClassName(mSandboxSession.launcherActivityClass));
                    }
                }

                File assetsDir = mProjectDir != null ? LiveAppPreviewManager.resolveAssetsDir(mProjectDir) : null;
                if (assetsDir != null && new File(assetsDir, "index.html").isFile()) {
                    mScreenEntries.add("asset:index.html");
                    mScreenLabels.add("🌐 index.html");
                }
                if (finalResDir != null) {
                    File layoutDir = new File(finalResDir, "layout");
                    if (layoutDir.isDirectory()) {
                        File[] xmls = layoutDir.listFiles((d, n) -> n.toLowerCase(Locale.US).endsWith(".xml"));
                        if (xmls != null) {
                            List<String> names = new ArrayList<>();
                            for (File f : xmls) names.add(f.getName());
                            Collections.sort(names, (a, b) -> {
                                if ("activity_main.xml".equalsIgnoreCase(a)) return -1;
                                if ("activity_main.xml".equalsIgnoreCase(b)) return 1;
                                return a.compareToIgnoreCase(b);
                            });
                            for (String n : names) {
                                mScreenEntries.add("layout:" + n);
                                mScreenLabels.add("📄 " + n);
                            }
                        }
                    }
                }

                String initialEntry = resolveInitialEntry();
                mCurrentMountedEntry = initialEntry;
                mSpinnerInitializing = true;
                ArrayAdapter<String> adapter = new ArrayAdapter<>(NativeLivePreviewActivity.this, android.R.layout.simple_spinner_item, mScreenLabels);
                adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
                mScreenSpinner.setAdapter(adapter);
                int idx = mScreenEntries.indexOf(initialEntry);
                if (idx >= 0) mScreenSpinner.setSelection(idx, false);
                mSpinnerInitializing = false;

                if (!initialEntry.isEmpty()) {
                    openSelectedEntry(initialEntry);
                } else {
                    showMessageSurface("No compiled APK or layout found yet.\n\nBuild the project in Build Center first.");
                }
            });
        });
    }

    @NonNull
    private String resolveInitialEntry() {
        // Always prioritize running the REAL compiled Launcher Activity in Zero-Install Sandbox!
        if (mSandboxSession != null) {
            if (mRequestedTarget.startsWith("activity:")) {
                String cls = ApkSandboxRuntime.normalizeClassName(mSandboxSession.guestPackageName, mRequestedTarget.substring("activity:".length()));
                String key = "activity:" + cls;
                if (mScreenEntries.contains(key)) return key;
            }
            String launcherKey = "activity:" + mSandboxSession.launcherActivityClass;
            if (mScreenEntries.contains(launcherKey)) return launcherKey;
            for (String e : mScreenEntries) {
                if (e.startsWith("activity:")) return e;
            }
        }
        if (mRequestedTarget.startsWith("assets/")) {
            String key = "asset:" + mRequestedTarget.substring("assets/".length());
            if (mScreenEntries.contains(key)) return key;
        }
        if (!mRequestedTarget.isEmpty() && mScreenEntries.contains("layout:" + mRequestedTarget)) {
            return "layout:" + mRequestedTarget;
        }
        return mScreenEntries.isEmpty() ? "" : mScreenEntries.get(0);
    }

    private void openSelectedEntry(@NonNull String entry) {
        mCurrentMountedEntry = entry;
        if (entry.startsWith("activity:") && mSandboxSession != null) {
            destroyAllGuestActivities();
            String cls = entry.substring("activity:".length());
            launchGuestActivityOnStack(cls, null, -1);
            return;
        }
        destroyAllGuestActivities();
        if (entry.startsWith("asset:")) {
            renderHtmlAsset(entry.substring("asset:".length()));
            return;
        }
        if (entry.startsWith("layout:")) {
            renderLayoutFallback(entry.substring("layout:".length()), null);
        }
    }

    private void launchGuestActivityOnStack(@NonNull String activityClassName, @Nullable Intent intent, int requestCode) {
        if (mSandboxSession == null) return;
        ApkSandboxRuntime.GuestActivityRecord prev = mGuestBackStack.peek();
        if (prev != null) {
            ApkSandboxRuntime.dispatchPause(prev.activity);
        }
        try {
            ApkSandboxRuntime.GuestActivityRecord rec = ApkSandboxRuntime.createAndStartGuestActivity(
                this, mSandboxSession, activityClassName, intent, requestCode,
                prev != null ? prev.activity : null, this, mAppSurfaceContainer
            );
            mGuestBackStack.push(rec);
            updateSandboxBadge(rec);
            refreshConsoleView();
        } catch (Throwable t) {
            String errSummary = ApkSandboxRuntime.rootCauseMessage(t);
            ApkSandboxRuntime.appendLog(mProjectId, "CRASH",
                "Failed to run " + ApkSandboxRuntime.shortClassName(activityClassName) + ": " + errSummary
                + "\n" + ApkSandboxRuntime.stackTraceToString(t));
            if (prev != null) {
                // Restore previous screen if secondary Activity failed
                remountGuestRecord(prev);
                Toast.makeText(this, "Activity error: " + errSummary, Toast.LENGTH_LONG).show();
                toggleConsoleDrawer(true);
            } else {
                // Tier 2 fallback: inflate compiled APK layout using guest ClassLoader + show live crash trace
                renderLayoutFallback("activity_main.xml", "Sandbox runtime error in "
                    + ApkSandboxRuntime.shortClassName(activityClassName) + ": " + errSummary);
                toggleConsoleDrawer(true);
            }
        }
    }

    private boolean popTopGuestActivity() {
        if (mGuestBackStack.isEmpty()) return false;
        ApkSandboxRuntime.GuestActivityRecord popped = mGuestBackStack.pop();
        int reqCode = popped.requestCode;
        Activity caller = popped.callerActivity;
        int resCode = ApkSandboxRuntime.extractActivityResultCode(popped.activity);
        Intent resData = ApkSandboxRuntime.extractActivityResultData(popped.activity);

        ApkSandboxRuntime.dispatchPause(popped.activity);
        ApkSandboxRuntime.dispatchStop(popped.activity);
        ApkSandboxRuntime.dispatchDestroy(popped.activity);

        ApkSandboxRuntime.GuestActivityRecord nextTop = mGuestBackStack.peek();
        if (nextTop != null) {
            remountGuestRecord(nextTop);
            if (caller == nextTop.activity && reqCode >= 0) {
                ApkSandboxRuntime.dispatchActivityResult(nextTop.activity, reqCode, resCode, resData);
            }
            updateSandboxBadge(nextTop);
            return true;
        }
        finish();
        return true;
    }

    private void checkAndPopFinishedGuest() {
        ApkSandboxRuntime.GuestActivityRecord top = mGuestBackStack.peek();
        if (top != null && top.activity.isFinishing()) {
            popTopGuestActivity();
        }
    }

    private void remountGuestRecord(@NonNull ApkSandboxRuntime.GuestActivityRecord rec) {
        View content = rec.mountedContentView;
        if (content.getParent() instanceof ViewGroup) {
            ((ViewGroup) content.getParent()).removeView(content);
        }
        mAppSurfaceContainer.removeAllViews();
        mAppSurfaceContainer.addView(content, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        ApkSandboxRuntime.dispatchResume(rec.activity, new Instrumentation());
        content.requestLayout();
    }

    private void destroyAllGuestActivities() {
        while (!mGuestBackStack.isEmpty()) {
            ApkSandboxRuntime.GuestActivityRecord rec = mGuestBackStack.pop();
            ApkSandboxRuntime.dispatchPause(rec.activity);
            ApkSandboxRuntime.dispatchStop(rec.activity);
            ApkSandboxRuntime.dispatchDestroy(rec.activity);
        }
    }

    private void updateSandboxBadge(@NonNull ApkSandboxRuntime.GuestActivityRecord rec) {
        int depth = mGuestBackStack.size();
        mModeBadge.setTextColor(Color.parseColor("#34F5A8"));
        mModeBadge.setText("⚡ LIVE SANDBOX (NO INSTALL) · " + ApkSandboxRuntime.shortClassName(rec.className)
            + (depth > 1 ? (" [" + depth + "]") : ""));
        mBackBtn.setAlpha(depth > 1 ? 1.0f : 0.7f);
    }

    // =========================================================================
    // TIER 2 (COMPILED APK CLASSLOADER INFLATION) & TIER 3 (PRE-BUILD XML/HTML)
    // =========================================================================

    private void renderHtmlAsset(@NonNull String relAsset) {
        mAppSurfaceContainer.removeAllViews();
        File assetsDir = LiveAppPreviewManager.resolveAssetsDir(mProjectDir);
        File htmlFile = assetsDir != null ? new File(assetsDir, relAsset) : null;
        if (htmlFile != null && htmlFile.isFile()) {
            mModeBadge.setTextColor(Color.parseColor("#00F0FF"));
            mModeBadge.setText("🌐 LIVE NATIVE WEBVIEW · " + relAsset);
            WebView wv = createInteractiveWebView();
            wv.loadUrl("file://" + htmlFile.getAbsolutePath());
            mAppSurfaceContainer.addView(wv, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        } else {
            showMessageSurface("HTML asset not found: " + relAsset);
        }
    }

    private void renderLayoutFallback(@NonNull String layoutFileName, @Nullable String crashNote) {
        mAppSurfaceContainer.removeAllViews();

        // Tier 2: Inflate compiled binary layout using guest ClassLoader + guest Resources + guest Theme!
        if (mSandboxSession != null) {
            try {
                String resName = layoutFileName.replaceFirst("\\.xml$", "");
                int layoutId = mSandboxSession.guestResources.getIdentifier(resName, "layout", mSandboxSession.guestPackageName);
                if (layoutId == 0) {
                    for (String alt : new String[]{"activity_apk_builder", "activity_termux", "main_activity"}) {
                        layoutId = mSandboxSession.guestResources.getIdentifier(alt, "layout", mSandboxSession.guestPackageName);
                        if (layoutId != 0) break;
                    }
                }
                if (layoutId != 0) {
                    int themeId = ApkSandboxRuntime.resolveBestThemeId(mSandboxSession, null);
                    ApkSandboxRuntime.GuestPluginContext ctx = new ApkSandboxRuntime.GuestPluginContext(this, mSandboxSession, themeId, this);
                    LayoutInflater inflater = LayoutInflater.from(ctx);
                    View inflated = inflater.inflate(layoutId, mAppSurfaceContainer, false);
                    mModeBadge.setTextColor(Color.parseColor("#FBBF24"));
                    mModeBadge.setText("📦 COMPILED APK UI · " + layoutFileName + (crashNote != null ? " (fallback)" : ""));
                    mAppSurfaceContainer.addView(inflated, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                    return;
                }
            } catch (Throwable t) {
                ApkSandboxRuntime.appendLog(mProjectId, "WARN", "Compiled layout inflate failed: " + ApkSandboxRuntime.rootCauseMessage(t));
            }
        }

        // Tier 3: Instant pre-build XML native view preview
        File resDir = LiveAppPreviewManager.resolveResDir(mProjectDir);
        File layoutFile = resDir != null ? new File(resDir, "layout/" + layoutFileName) : null;
        if (layoutFile != null && layoutFile.isFile()) {
            Map<String, String> strings = new LinkedHashMap<>();
            Map<String, String> colors = new LinkedHashMap<>();
            Map<String, String> dimens = new LinkedHashMap<>();
            LiveAppPreviewManager.parseValuesResources(new File(resDir, "values"), strings, colors, dimens);
            JSONObject tree = LiveAppPreviewManager.parseLayoutXmlToJson(layoutFile, strings, colors, dimens);
            mModeBadge.setTextColor(Color.parseColor("#00F0FF"));
            mModeBadge.setText("📄 PRE-BUILD XML PREVIEW · " + layoutFileName);
            View nativeRoot = buildNativeViewFromTree(tree);
            ScrollView scroller = new ScrollView(this);
            scroller.setFillViewport(true);
            scroller.addView(nativeRoot, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            mAppSurfaceContainer.addView(scroller, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            return;
        }

        showMessageSurface(crashNote != null
            ? (crashNote + "\n\nOpen the 📋 console below to inspect the full stack trace.")
            : ("No compiled APK or layout found for '" + layoutFileName + "'. Build a Debug APK first to run the full Zero-Install Live Sandbox."));
    }

    @NonNull
    private View buildNativeViewFromTree(@NonNull JSONObject node) {
        String tag = node.optString("tag", "View");
        JSONObject attrs = node.optJSONObject("attrs");
        if (attrs == null) attrs = new JSONObject();
        String text = node.optString("resolved_text", "");
        String hint = node.optString("resolved_hint", "");
        String bg = node.optString("resolved_bg", "");
        String textColor = node.optString("resolved_text_color", "");

        View view;
        if (tag.contains("LinearLayout")) {
            LinearLayout ll = new LinearLayout(this);
            String orient = attrs.optString("orientation", "vertical");
            ll.setOrientation("horizontal".equalsIgnoreCase(orient) ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
            view = ll;
        } else if (tag.contains("ScrollView")) {
            view = new ScrollView(this);
        } else if (tag.contains("CardView")) {
            MaterialCardView card = new MaterialCardView(this);
            card.setRadius(dp(12));
            card.setCardElevation(dp(3));
            card.setCardBackgroundColor(parseColorOrDefault(bg, Color.parseColor("#1E293B")));
            card.setContentPadding(dp(12), dp(12), dp(12), dp(12));
            view = card;
        } else if (tag.contains("FrameLayout") || tag.contains("RelativeLayout") || tag.contains("ConstraintLayout") || tag.contains("CoordinatorLayout")) {
            LinearLayout fallbackBox = new LinearLayout(this);
            fallbackBox.setOrientation(LinearLayout.VERTICAL);
            view = fallbackBox;
        } else if (tag.contains("Toolbar")) {
            TextView tb = new TextView(this);
            tb.setText(text.isEmpty() ? mAppTitleView.getText() : text);
            tb.setTextColor(Color.WHITE);
            tb.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f);
            tb.setTypeface(null, Typeface.BOLD);
            tb.setBackgroundColor(parseColorOrDefault(bg, Color.parseColor("#1D4ED8")));
            tb.setPadding(dp(16), dp(14), dp(16), dp(14));
            view = tb;
        } else if (tag.contains("WebView")) {
            WebView wv = createInteractiveWebView();
            String url = attrs.optString("tag", "");
            if (!url.startsWith("http")) url = "https://developer.android.com";
            wv.loadUrl(url);
            view = wv;
        } else if (tag.contains("Switch")) {
            Switch sw = new Switch(this);
            sw.setText(text.isEmpty() ? "Toggle Option" : text);
            sw.setTextColor(parseColorOrDefault(textColor, Color.parseColor("#F1F5F9")));
            view = sw;
        } else if (tag.contains("CheckBox")) {
            CheckBox cb = new CheckBox(this);
            cb.setText(text.isEmpty() ? "Checkbox" : text);
            cb.setTextColor(parseColorOrDefault(textColor, Color.parseColor("#F1F5F9")));
            view = cb;
        } else if (tag.contains("RadioButton")) {
            RadioButton rb = new RadioButton(this);
            rb.setText(text.isEmpty() ? "Option" : text);
            rb.setTextColor(parseColorOrDefault(textColor, Color.parseColor("#F1F5F9")));
            view = rb;
        } else if (tag.contains("ProgressBar")) {
            ProgressBar pb = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
            pb.setMax(100);
            pb.setProgress(attrs.optInt("progress", 65));
            view = pb;
        } else if (tag.contains("EditText") || tag.contains("TextInput")) {
            EditText et = new EditText(this);
            et.setHint(hint.isEmpty() ? (text.isEmpty() ? "Enter text..." : text) : hint);
            et.setHintTextColor(Color.parseColor("#94A3B8"));
            et.setTextColor(parseColorOrDefault(textColor, Color.WHITE));
            if (attrs.optString("inputType", "").contains("Password")) {
                et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
            }
            GradientDrawable gd = new GradientDrawable();
            gd.setColor(Color.parseColor("#1E293B"));
            gd.setStroke(dp(1), Color.parseColor("#475569"));
            gd.setCornerRadius(dp(8));
            et.setBackground(gd);
            et.setPadding(dp(12), dp(10), dp(12), dp(10));
            view = et;
        } else if (tag.contains("Button")) {
            Button btn = new Button(this);
            btn.setText(text.isEmpty() ? "Action" : text);
            btn.setTextColor(Color.WHITE);
            btn.setAllCaps(false);
            GradientDrawable gd = new GradientDrawable();
            gd.setColor(parseColorOrDefault(bg, Color.parseColor("#2563EB")));
            gd.setCornerRadius(dp(8));
            btn.setBackground(gd);
            btn.setPadding(dp(14), dp(10), dp(14), dp(10));
            final String label = btn.getText().toString();
            btn.setOnClickListener(v -> Toast.makeText(this, "Pre-build preview: build APK to execute '" + label + "' logic", Toast.LENGTH_SHORT).show());
            view = btn;
        } else if (tag.contains("ImageView")) {
            ImageView iv = new ImageView(this);
            iv.setImageResource(android.R.drawable.ic_menu_gallery);
            iv.setAdjustViewBounds(true);
            view = iv;
        } else {
            TextView tv = new TextView(this);
            tv.setText(!text.isEmpty() ? text : (!hint.isEmpty() ? hint : tag));
            tv.setTextColor(parseColorOrDefault(textColor, Color.parseColor("#E2E8F0")));
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, parseSpOrDefault(attrs.optString("textSize", ""), 14.5f));
            view = tv;
        }

        int pad = parseDpOrDefault(attrs.optString("padding", ""), -1);
        if (pad >= 0 && !(view instanceof MaterialCardView)) {
            view.setPadding(pad, pad, pad, pad);
        } else if (view instanceof LinearLayout && pad < 0) {
            view.setPadding(dp(12), dp(12), dp(12), dp(12));
        }
        if (!bg.isEmpty() && !(view instanceof Button) && !(view instanceof MaterialCardView) && !(view instanceof EditText)) {
            int parsedBg = parseColorOrDefault(bg, Integer.MIN_VALUE);
            if (parsedBg != Integer.MIN_VALUE) view.setBackgroundColor(parsedBg);
        }

        int w = parseLayoutSize(attrs.optString("layout_width", "match_parent"), ViewGroup.LayoutParams.MATCH_PARENT);
        int h = parseLayoutSize(attrs.optString("layout_height", tag.contains("WebView") ? "420dp" : "wrap_content"),
            tag.contains("WebView") ? dp(420) : ViewGroup.LayoutParams.WRAP_CONTENT);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(w, h);
        int mb = parseDpOrDefault(attrs.optString("layout_marginBottom", ""), dp(8));
        lp.setMargins(0, 0, 0, mb);
        view.setLayoutParams(lp);

        if (view instanceof ViewGroup && !(view instanceof WebView)) {
            ViewGroup vg = (ViewGroup) view;
            JSONArray kids = node.optJSONArray("children");
            if (kids != null) {
                for (int i = 0; i < kids.length(); i++) {
                    JSONObject child = kids.optJSONObject(i);
                    if (child != null) vg.addView(buildNativeViewFromTree(child));
                }
            }
        }
        return view;
    }

    @SuppressLint("SetJavaScriptEnabled")
    @NonNull
    private WebView createInteractiveWebView() {
        WebView wv = new WebView(this);
        WebSettings ws = wv.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setAllowFileAccess(true);
        ws.setUseWideViewPort(true);
        ws.setLoadWithOverviewMode(true);
        wv.setWebViewClient(new WebViewClient());
        return wv;
    }

    private void showMessageSurface(@NonNull String msg) {
        mAppSurfaceContainer.removeAllViews();
        TextView tv = new TextView(this);
        tv.setText(msg);
        tv.setTextColor(Color.parseColor("#CBD5E1"));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(24), dp(24), dp(24), dp(24));
        mAppSurfaceContainer.addView(tv, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    @NonNull
    private Button makeMiniBarButton(@NonNull String label, @NonNull String bgHex, int textColor) {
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

    private int parseLayoutSize(@NonNull String raw, int fallback) {
        if ("match_parent".equals(raw) || "fill_parent".equals(raw)) return ViewGroup.LayoutParams.MATCH_PARENT;
        if ("wrap_content".equals(raw)) return ViewGroup.LayoutParams.WRAP_CONTENT;
        int d = parseDpOrDefault(raw, -1);
        return d > 0 ? d : fallback;
    }

    private int parseDpOrDefault(@NonNull String raw, int fallback) {
        if (raw.isEmpty()) return fallback;
        String cleaned = raw.replaceAll("[^0-9.]", "");
        if (cleaned.isEmpty()) return fallback;
        try {
            return dp(Math.round(Float.parseFloat(cleaned)));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private float parseSpOrDefault(@NonNull String raw, float fallback) {
        if (raw.isEmpty()) return fallback;
        String cleaned = raw.replaceAll("[^0-9.]", "");
        if (cleaned.isEmpty()) return fallback;
        try {
            return Float.parseFloat(cleaned);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static int parseColorOrDefault(@NonNull String raw, int fallback) {
        if (raw.isEmpty()) return fallback;
        if ("transparent".equalsIgnoreCase(raw)) return Color.TRANSPARENT;
        if (raw.startsWith("#")) {
            try { return Color.parseColor(raw); } catch (Exception ignored) {}
        }
        return fallback;
    }
}
