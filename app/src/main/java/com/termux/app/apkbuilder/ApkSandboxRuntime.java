package com.termux.app.apkbuilder;

import android.app.Activity;
import android.app.Application;
import android.app.Dialog;
import android.app.FragmentController;
import android.app.Instrumentation;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.res.AssetManager;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.database.DatabaseErrorHandler;
import android.database.sqlite.SQLiteDatabase;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;
import android.util.SparseArray;
import android.view.ContextThemeWrapper;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.FrameLayout;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import dalvik.system.DexClassLoader;

/**
 * Zero-Install Android APK Virtual Sandbox Runtime.
 *
 * Loads a compiled APK directly from disk without installing it via Android PackageInstaller:
 *  - Stages a read-only copy of the APK (satisfying Android 14+ DexClassLoader security policy).
 *  - Extracts matching ABI native .so libraries so System.loadLibrary() works natively.
 *  - Creates a child-first DexClassLoader delegating Android framework classes to BootClassLoader
 *    and loading all app/Kotlin/AndroidX/Compose/Material classes from the guest APK cleanly.
 *  - Loads real compiled Resources, AssetManager, and Theme from the guest APK.
 *  - Instantiates the guest Application & Activity, attaches a real PhoneWindow + host WindowManager
 *    token + isolated sandbox storage/SharedPreferences + SandboxInstrumentation that intercepts
 *    intra-APK startActivity() navigation into the host back stack.
 */
public final class ApkSandboxRuntime {

    private static final String TAG = "ApkSandboxRuntime";
    public static final String EXTRA_SANDBOX_DEPTH = "apkbuilder_sandbox_depth";
    private static final int MAX_LOG_LINES = 250;

    private static final Map<String, SandboxSession> SESSION_CACHE = new ConcurrentHashMap<>();
    private static final Map<String, List<String>> SANDBOX_LOGS = new ConcurrentHashMap<>();
    private static volatile String sHiddenApiUnlockMode = "";

    public interface GuestActivityRouter {
        void onGuestStartActivity(@NonNull Intent intent, int requestCode);
    }

    public static final class SandboxSession {
        public final String projectId;
        public final String cacheKey;
        public final String guestPackageName;
        public final String appLabel;
        public final File stagedApkFile;
        public final File nativeLibsDir;
        public final File sandboxDataDir;
        public final File sandboxFilesDir;
        public final File sandboxCacheDir;
        public final PackageInfo packageInfo;
        public final ApplicationInfo applicationInfo;
        public final Resources guestResources;
        public final AssetManager guestAssets;
        public final ClassLoader classLoader;
        public final String launcherActivityClass;
        public final List<String> declaredActivities;
        public final Map<String, ActivityInfo> activityInfoMap;
        public final Map<String, Service> activeServices = new ConcurrentHashMap<>();
        public final Map<ServiceConnection, String> boundServiceConnections = new ConcurrentHashMap<>();
        public volatile Application guestApplication;
        public volatile boolean applicationInitialized = false;

        SandboxSession(String projectId, String cacheKey, String guestPackageName, String appLabel,
                       File stagedApkFile, File nativeLibsDir, File sandboxDataDir,
                       File sandboxFilesDir, File sandboxCacheDir,
                       PackageInfo packageInfo, ApplicationInfo applicationInfo,
                       Resources guestResources, AssetManager guestAssets, ClassLoader classLoader,
                       String launcherActivityClass, List<String> declaredActivities,
                       Map<String, ActivityInfo> activityInfoMap) {
            this.projectId = projectId;
            this.cacheKey = cacheKey;
            this.guestPackageName = guestPackageName;
            this.appLabel = appLabel;
            this.stagedApkFile = stagedApkFile;
            this.nativeLibsDir = nativeLibsDir;
            this.sandboxDataDir = sandboxDataDir;
            this.sandboxFilesDir = sandboxFilesDir;
            this.sandboxCacheDir = sandboxCacheDir;
            this.packageInfo = packageInfo;
            this.applicationInfo = applicationInfo;
            this.guestResources = guestResources;
            this.guestAssets = guestAssets;
            this.classLoader = classLoader;
            this.launcherActivityClass = launcherActivityClass;
            this.declaredActivities = declaredActivities;
            this.activityInfoMap = activityInfoMap;
        }

        public boolean isGuestActivityClass(@Nullable String className) {
            if (className == null || className.trim().isEmpty()) return false;
            String norm = normalizeClassName(guestPackageName, className);
            if (activityInfoMap.containsKey(norm)) return true;
            try {
                Class<?> c = classLoader.loadClass(norm);
                return Activity.class.isAssignableFrom(c) && c.getClassLoader() == classLoader;
            } catch (Throwable ignored) {
                return false;
            }
        }
    }

    public static final class GuestActivityRecord {
        public final String className;
        public final Activity activity;
        public final GuestPluginContext context;
        public final Window window;
        public final View mountedContentView;
        public final int requestCode;
        @Nullable
        public final Activity callerActivity;

        public GuestActivityRecord(@NonNull String className, @NonNull Activity activity,
                                   @NonNull GuestPluginContext context, @NonNull Window window,
                                   @NonNull View mountedContentView,
                                   int requestCode, @Nullable Activity callerActivity) {
            this.className = className;
            this.activity = activity;
            this.context = context;
            this.window = window;
            this.mountedContentView = mountedContentView;
            this.requestCode = requestCode;
            this.callerActivity = callerActivity;
        }
    }

    private ApkSandboxRuntime() {
    }

    // =========================================================================
    // LIVE SANDBOX LOG RING BUFFER
    // =========================================================================

    public static void appendLog(@NonNull String projectId, @NonNull String level, @NonNull String message) {
        String key = projectId.isEmpty() ? "_default" : projectId;
        List<String> list = SANDBOX_LOGS.computeIfAbsent(key, k -> new ArrayList<>());
        String ts = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
        String line = "[" + ts + "] [" + level + "] " + message;
        synchronized (list) {
            list.add(line);
            while (list.size() > MAX_LOG_LINES) list.remove(0);
        }
        Log.d(TAG, "[" + key + "] " + line);
    }

    @NonNull
    public static String getLogs(@NonNull String projectId) {
        String key = projectId.isEmpty() ? "_default" : projectId;
        List<String> list = SANDBOX_LOGS.get(key);
        if (list == null) return "";
        synchronized (list) {
            StringBuilder sb = new StringBuilder();
            for (String s : list) sb.append(s).append('\n');
            return sb.toString();
        }
    }

    public static void clearLogs(@NonNull String projectId) {
        String key = projectId.isEmpty() ? "_default" : projectId;
        List<String> list = SANDBOX_LOGS.get(key);
        if (list != null) {
            synchronized (list) { list.clear(); }
        }
    }

    public static void invalidateProjectSession(@NonNull String projectId) {
        SandboxSession removed = SESSION_CACHE.remove(projectId);
        if (removed != null) {
            stopAllGuestServices(removed);
        }
    }

    public static void stopAllGuestServices(@Nullable SandboxSession session) {
        if (session == null) return;
        for (Map.Entry<String, Service> e : new ArrayList<>(session.activeServices.entrySet())) {
            Service svc = e.getValue();
            if (svc != null) {
                try { svc.onDestroy(); } catch (Throwable ignored) {}
            }
        }
        session.activeServices.clear();
        session.boundServiceConnections.clear();
    }

    public static boolean clearSandboxData(@NonNull Context ctx, @NonNull String guestPackageName) {
        String safePkg = sanitizePackageForPath(guestPackageName);
        File dataDir = new File(ctx.getFilesDir(), "apkbuilder_sandbox_data/" + safePkg);
        boolean ok = ApkBuilderUtils.deleteRecursively(dataDir);
        // Also clear guest-prefixed SharedPreferences XML files
        File prefsDir = new File(ctx.getApplicationInfo().dataDir, "shared_prefs");
        String prefix = "guest_" + safePkg + "_";
        if (prefsDir.isDirectory()) {
            File[] kids = prefsDir.listFiles();
            if (kids != null) {
                for (File k : kids) {
                    if (k.getName().startsWith(prefix)) {
                        //noinspection ResultOfMethodCallIgnored
                        k.delete();
                    }
                }
            }
        }
        return ok;
    }

    // =========================================================================
    // APK STAGING, NATIVE LIB EXTRACTION & CHILD-FIRST DEX LOADER
    // =========================================================================

    /**
     * Heavy phase — MUST run on a background worker thread so switching projects / opening Live
     * Preview NEVER blocks the Android Main UI thread:
     *  - Stages read-only APK copy & extracts native .so libs
     *  - Parses PackageInfo & loads compiled guest Resources
     *  - Constructs ChildFirstApkClassLoader (ART DEX load)
     *  - Unlocks Android 9..16 hidden APIs off-thread
     */
    @NonNull
    public static SandboxSession prepareSessionOffUiThread(@NonNull Context hostContext,
                                                           @NonNull String projectId,
                                                           @NonNull File apkFile,
                                                           @Nullable String manifestLauncherHint) throws Exception {
        if (!apkFile.isFile() || apkFile.length() == 0) {
            throw new IOException("APK file not found or empty: " + apkFile.getAbsolutePath());
        }
        String fingerprint = apkFile.length() + "_" + apkFile.lastModified();
        String cacheKey = projectId + ":" + apkFile.getAbsolutePath() + ":" + fingerprint;
        SandboxSession cached = SESSION_CACHE.get(projectId);
        if (cached != null && cacheKey.equals(cached.cacheKey) && cached.stagedApkFile.isFile()) {
            return cached;
        }

        // Pre-unlock hidden APIs on worker thread so UI thread never stalls scanning ART methods
        ensureHiddenApiExemptions(projectId);

        Context appCtx = hostContext.getApplicationContext();
        File sandboxRoot = new File(appCtx.getFilesDir(), "apkbuilder_sandbox/" + sanitizePackageForPath(projectId));
        File versionDir = new File(sandboxRoot, fingerprint);
        File stagedApk = new File(versionDir, "base.apk");
        File dexOptDir = new File(versionDir, "oat");
        File nativeLibsDir = new File(versionDir, "nativeLibs");

        if (!stagedApk.isFile() || stagedApk.length() != apkFile.length()) {
            // Clean older staged versions for this project to keep disk lean
            if (sandboxRoot.isDirectory()) {
                File[] oldDirs = sandboxRoot.listFiles();
                if (oldDirs != null) {
                    for (File od : oldDirs) {
                        if (!od.getName().equals(fingerprint)) ApkBuilderUtils.deleteRecursively(od);
                    }
                }
            }
            if (!versionDir.exists()) versionDir.mkdirs();
            if (!dexOptDir.exists()) dexOptDir.mkdirs();
            if (!nativeLibsDir.exists()) nativeLibsDir.mkdirs();

            // Copy APK to private internal storage and mark read-only (required on Android 14+ API 34+)
            if (stagedApk.exists()) {
                //noinspection ResultOfMethodCallIgnored
                stagedApk.setWritable(true, false);
                //noinspection ResultOfMethodCallIgnored
                stagedApk.delete();
            }
            ApkBuilderUtils.copyFile(apkFile, stagedApk);
            //noinspection ResultOfMethodCallIgnored
            stagedApk.setReadable(true, false);
            //noinspection ResultOfMethodCallIgnored
            stagedApk.setWritable(false, false);
            //noinspection ResultOfMethodCallIgnored
            stagedApk.setReadOnly();

            int extractedLibs = extractNativeLibs(stagedApk, nativeLibsDir);
            appendLog(projectId, "SANDBOX", "Staged read-only APK (" + stagedApk.length() + " B, " + extractedLibs + " native .so lib(s))");
        } else {
            if (!dexOptDir.exists()) dexOptDir.mkdirs();
            if (!nativeLibsDir.exists()) nativeLibsDir.mkdirs();
            // Ensure read-only flag stays enforced on Android 14+
            //noinspection ResultOfMethodCallIgnored
            stagedApk.setWritable(false, false);
        }

        PackageManager pm = appCtx.getPackageManager();
        PackageInfo pkgInfo = pm.getPackageArchiveInfo(
            stagedApk.getAbsolutePath(),
            PackageManager.GET_ACTIVITIES | PackageManager.GET_META_DATA
        );
        if (pkgInfo == null || pkgInfo.applicationInfo == null) {
            throw new IOException("Failed to parse APK archive (corrupt or unsigned): " + apkFile.getName());
        }

        ApplicationInfo ai = pkgInfo.applicationInfo;
        String guestPkg = pkgInfo.packageName != null ? pkgInfo.packageName : "com.sandbox.guest";
        String safePkg = sanitizePackageForPath(guestPkg);

        File sandboxDataDir = new File(appCtx.getFilesDir(), "apkbuilder_sandbox_data/" + safePkg);
        File sandboxFilesDir = new File(sandboxDataDir, "files");
        File sandboxCacheDir = new File(sandboxDataDir, "cache");
        sandboxFilesDir.mkdirs();
        sandboxCacheDir.mkdirs();

        ai.sourceDir = stagedApk.getAbsolutePath();
        ai.publicSourceDir = stagedApk.getAbsolutePath();
        ai.nativeLibraryDir = nativeLibsDir.getAbsolutePath();
        ai.dataDir = sandboxDataDir.getAbsolutePath();
        // CRITICAL: pm.getPackageArchiveInfo() leaves uid == -1/0, which breaks
        // PackageUtils.isCurrentUserThePrimaryUser() & Android UID checks inside guest APKs!
        ai.uid = android.os.Process.myUid();
        if (appCtx.getApplicationInfo() != null && appCtx.getApplicationInfo().processName != null) {
            ai.processName = appCtx.getApplicationInfo().processName;
        }

        // Load real compiled Resources & AssetManager directly from PackageManager (never wrap in
        // deprecated new Resources(...) so Chromium WebViewDelegate.addWebViewAssetPath works natively!)
        Resources guestRes = loadGuestResources(appCtx, pm, ai, stagedApk.getAbsolutePath());
        AssetManager guestAssets = guestRes.getAssets();

        String appLabel = guestPkg;
        try {
            CharSequence lbl = ai.loadLabel(pm);
            if (lbl != null && lbl.length() > 0) appLabel = lbl.toString();
        } catch (Throwable ignored) {
        }

        // Collect all declared activities & resolve launcher Activity
        List<String> activities = new ArrayList<>();
        Map<String, ActivityInfo> actMap = new LinkedHashMap<>();
        if (pkgInfo.activities != null) {
            for (ActivityInfo info : pkgInfo.activities) {
                if (info == null || info.name == null || info.name.isEmpty()) continue;
                String norm = normalizeClassName(guestPkg, info.name);
                info.name = norm;
                info.applicationInfo = ai;
                activities.add(norm);
                actMap.put(norm, info);
            }
        }
        String launcherClass = resolveLauncherActivityClass(guestPkg, manifestLauncherHint, activities);

        // Create child-first ClassLoader so guest Kotlin/AndroidX/Compose/Material3 never clash with Termux
        ClassLoader bootCl = Context.class.getClassLoader();
        ClassLoader hostCl = appCtx.getClassLoader();
        ChildFirstApkClassLoader guestCl = new ChildFirstApkClassLoader(
            stagedApk.getAbsolutePath(),
            dexOptDir.getAbsolutePath(),
            nativeLibsDir.getAbsolutePath(),
            bootCl,
            hostCl
        );

        SandboxSession session = new SandboxSession(
            projectId, cacheKey, guestPkg, appLabel,
            stagedApk, nativeLibsDir, sandboxDataDir, sandboxFilesDir, sandboxCacheDir,
            pkgInfo, ai, guestRes, guestAssets, guestCl,
            launcherClass, activities, actMap
        );

        SESSION_CACHE.put(projectId, session);
        appendLog(projectId, "SANDBOX", "Staged & loaded " + guestPkg + " (" + activities.size() + " activity/activities, launcher=" + launcherClass + ")");
        return session;
    }

    /**
     * Fast UI-thread phase: initializes the guest Application once per session.
     * Guards against host-package collision (e.g., previewing com.termux inside com.termux)
     * so the guest Application cannot hijack the running host's sockets, crash handler, or night mode.
     */
    public static void ensureGuestApplicationInitialized(@NonNull Context hostContext,
                                                         @NonNull SandboxSession session) {
        if (session.applicationInitialized && session.guestApplication != null) return;
        synchronized (session) {
            if (session.applicationInitialized && session.guestApplication != null) return;
            initGuestApplication(hostContext.getApplicationContext(), session);
            session.applicationInitialized = true;
        }
    }

    /**
     * Returns true if launching activityClassName inside the inline sandbox would recursively
     * launch Hybrid APK Studio's own host Activity inside itself.
     */
    public static boolean isHostSelfRecursiveActivity(@NonNull Context hostContext,
                                                      @NonNull SandboxSession session,
                                                      @Nullable String activityClassName) {
        if (activityClassName == null || activityClassName.trim().isEmpty()) return false;
        String norm = normalizeClassName(session.guestPackageName, activityClassName);
        return ApkBuilderActivity.class.getName().equals(norm)
            || NativeLivePreviewActivity.class.getName().equals(norm);
    }

    public static boolean isSamePackageAsHost(@NonNull Context hostContext,
                                              @NonNull SandboxSession session) {
        String hostPkg = hostContext.getPackageName();
        return hostPkg != null && hostPkg.equals(session.guestPackageName);
    }

    // =========================================================================
    // FREEZE-BREADCRUMB CIRCUIT BREAKER
    // =========================================================================

    private static final String PREFS_SANDBOX_GUARD = "apkbuilder_sandbox_guard";
    private static final String KEY_PENDING_MOUNT = "pending_inline_mount_key_v2";
    private static final String KEY_BLOCKED_MOUNTS = "blocked_inline_mount_keys_v2";

    /**
     * Records an in-flight inline mount synchronously before executing untrusted guest DEX.
     * If the guest freezes or kills the process before clearInlineMountPending() runs, the next
     * startup promotes this key to the inline blocklist (falling back to safe compiled UI inline
     * + isolated :preview_sandbox full-screen).
     */
    public static void markInlineMountPending(@NonNull Context ctx, @NonNull String apkFingerprint) {
        try {
            SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(PREFS_SANDBOX_GUARD, Context.MODE_PRIVATE);
            sp.edit().putString(KEY_PENDING_MOUNT, apkFingerprint).commit();
        } catch (Throwable ignored) {
        }
    }

    public static void clearInlineMountPending(@NonNull Context ctx) {
        try {
            SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(PREFS_SANDBOX_GUARD, Context.MODE_PRIVATE);
            if (sp.contains(KEY_PENDING_MOUNT)) {
                sp.edit().remove(KEY_PENDING_MOUNT).apply();
            }
        } catch (Throwable ignored) {
        }
    }

    @Nullable
    public static String reconcilePreviousFreezeBreadcrumb(@NonNull Context ctx) {
        try {
            SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(PREFS_SANDBOX_GUARD, Context.MODE_PRIVATE);
            String pending = sp.getString(KEY_PENDING_MOUNT, "");
            if (pending != null && !pending.isEmpty()) {
                Set<String> blocked = new HashSet<>(sp.getStringSet(KEY_BLOCKED_MOUNTS, new HashSet<>()));
                blocked.add(pending);
                sp.edit()
                    .remove(KEY_PENDING_MOUNT)
                    .putStringSet(KEY_BLOCKED_MOUNTS, blocked)
                    .commit();
                return pending;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    public static boolean isInlineBlocked(@NonNull Context ctx, @NonNull String apkFingerprint) {
        try {
            SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(PREFS_SANDBOX_GUARD, Context.MODE_PRIVATE);
            Set<String> blocked = sp.getStringSet(KEY_BLOCKED_MOUNTS, null);
            return blocked != null && blocked.contains(apkFingerprint);
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static void clearInlineBlocklist(@NonNull Context ctx) {
        try {
            SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(PREFS_SANDBOX_GUARD, Context.MODE_PRIVATE);
            sp.edit().remove(KEY_PENDING_MOUNT).remove(KEY_BLOCKED_MOUNTS).apply();
        } catch (Throwable ignored) {
        }
    }

    /**
     * Child-first DexClassLoader:
     *  - Android framework & Java stdlib classes delegate to BootClassLoader (shared Activity/View/Context types).
     *  - All guest app, Kotlin, AndroidX, Material3, and Jetpack Compose classes load directly from the guest APK DEX.
     *  - Falls back to host ClassLoader only if a class isn't present in the guest DEX.
     */
    public static final class ChildFirstApkClassLoader extends DexClassLoader {
        private final ClassLoader mHostFallback;

        public ChildFirstApkClassLoader(@NonNull String dexPath,
                                        @Nullable String optimizedDirectory,
                                        @Nullable String librarySearchPath,
                                        @Nullable ClassLoader bootParent,
                                        @NonNull ClassLoader hostFallback) {
            super(dexPath, optimizedDirectory, librarySearchPath, bootParent);
            this.mHostFallback = hostFallback;
        }

        private static boolean isFrameworkClass(@NonNull String name) {
            if (name.startsWith("android.support.")) return false;
            return name.startsWith("java.")
                || name.startsWith("javax.")
                || name.startsWith("dalvik.")
                || name.startsWith("sun.")
                || name.startsWith("android.")
                || name.startsWith("com.android.internal.")
                || name.startsWith("org.json.")
                || name.startsWith("org.xml.")
                || name.startsWith("org.w3c.")
                || name.startsWith("org.xmlpull.")
                || name.startsWith("org.apache.http.");
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            Class<?> loaded = findLoadedClass(name);
            if (loaded != null) return loaded;

            if (isFrameworkClass(name)) {
                return super.loadClass(name, resolve);
            }

            // Child-first: load directly from guest APK's classes*.dex
            try {
                Class<?> c = findClass(name);
                if (resolve) resolveClass(c);
                return c;
            } catch (ClassNotFoundException ignored) {
            }

            // Boot fallback
            try {
                return super.loadClass(name, resolve);
            } catch (ClassNotFoundException ignored) {
            }

            // Host fallback
            return mHostFallback.loadClass(name);
        }
    }

    // =========================================================================
    // GUEST CONTEXT & INSTRUMENTATION
    // =========================================================================

    public static final class GuestPluginContext extends ContextThemeWrapper {
        private final SandboxSession mSession;
        @Nullable
        private final GuestActivityRouter mRouter;
        private final int mThemeResId;
        private Resources.Theme mGuestTheme;
        private LayoutInflater mGuestInflater;

        public GuestPluginContext(@NonNull Context base,
                                  @NonNull SandboxSession session,
                                  int themeResId,
                                  @Nullable GuestActivityRouter router) {
            super(base, 0);
            this.mSession = session;
            this.mThemeResId = themeResId;
            this.mRouter = router;
        }

        @Override
        public Resources getResources() {
            return mSession.guestResources;
        }

        @Override
        public AssetManager getAssets() {
            return mSession.guestAssets;
        }

        @Override
        public ClassLoader getClassLoader() {
            return mSession.classLoader;
        }

        @Override
        public Resources.Theme getTheme() {
            if (mGuestTheme == null) {
                mGuestTheme = mSession.guestResources.newTheme();
                int tid = mThemeResId != 0 ? mThemeResId : resolveBestThemeId(mSession, null);
                if (tid != 0) {
                    try {
                        mGuestTheme.applyStyle(tid, true);
                    } catch (Throwable ignored) {
                    }
                }
            }
            return mGuestTheme;
        }

        @Override
        public void setTheme(int resid) {
            if (resid != 0) {
                getTheme().applyStyle(resid, true);
            }
        }

        @Override
        public Context getApplicationContext() {
            return mSession.guestApplication != null ? mSession.guestApplication : this;
        }

        @Override
        public ApplicationInfo getApplicationInfo() {
            return mSession.applicationInfo;
        }

        @Override
        public File getFilesDir() {
            if (!mSession.sandboxFilesDir.exists()) mSession.sandboxFilesDir.mkdirs();
            return mSession.sandboxFilesDir;
        }

        @Override
        public File getCacheDir() {
            if (!mSession.sandboxCacheDir.exists()) mSession.sandboxCacheDir.mkdirs();
            return mSession.sandboxCacheDir;
        }

        @Override
        public File getDir(String name, int mode) {
            File d = new File(mSession.sandboxDataDir, "app_" + sanitizePackageForPath(name));
            if (!d.exists()) d.mkdirs();
            return d;
        }

        @Override
        public File getDataDir() {
            if (!mSession.sandboxDataDir.exists()) mSession.sandboxDataDir.mkdirs();
            return mSession.sandboxDataDir;
        }

        @Override
        public File getNoBackupFilesDir() {
            File d = new File(mSession.sandboxDataDir, "no_backup");
            if (!d.exists()) d.mkdirs();
            return d;
        }

        @Override
        public File getCodeCacheDir() {
            File d = new File(mSession.sandboxDataDir, "code_cache");
            if (!d.exists()) d.mkdirs();
            return d;
        }

        @Nullable
        @Override
        public File getExternalFilesDir(@Nullable String type) {
            File d = (type == null || type.trim().isEmpty())
                ? new File(mSession.sandboxDataDir, "external_files")
                : new File(mSession.sandboxDataDir, "external_files/" + sanitizePackageForPath(type));
            if (!d.exists()) d.mkdirs();
            return d;
        }

        @Nullable
        @Override
        public File getExternalCacheDir() {
            File d = new File(mSession.sandboxDataDir, "external_cache");
            if (!d.exists()) d.mkdirs();
            return d;
        }

        @Override
        public FileInputStream openFileInput(String name) throws FileNotFoundException {
            File f = new File(getFilesDir(), name);
            return new FileInputStream(f);
        }

        @Override
        public FileOutputStream openFileOutput(String name, int mode) throws FileNotFoundException {
            File f = new File(getFilesDir(), name);
            if (f.getParentFile() != null && !f.getParentFile().exists()) f.getParentFile().mkdirs();
            boolean append = (mode & MODE_APPEND) != 0;
            return new FileOutputStream(f, append);
        }

        @Override
        public boolean deleteFile(String name) {
            return new File(getFilesDir(), name).delete();
        }

        @Override
        public String[] fileList() {
            String[] list = getFilesDir().list();
            return list != null ? list : new String[0];
        }

        @Override
        public File getDatabasePath(String name) {
            File dbDir = new File(mSession.sandboxDataDir, "databases");
            if (!dbDir.exists()) dbDir.mkdirs();
            File f = new File(name);
            return f.isAbsolute() ? f : new File(dbDir, name);
        }

        @Override
        public String[] databaseList() {
            File dbDir = new File(mSession.sandboxDataDir, "databases");
            String[] list = dbDir.isDirectory() ? dbDir.list() : null;
            return list != null ? list : new String[0];
        }

        @Override
        public boolean deleteDatabase(String name) {
            return SQLiteDatabase.deleteDatabase(getDatabasePath(name));
        }

        @Override
        public SQLiteDatabase openOrCreateDatabase(String name, int mode, SQLiteDatabase.CursorFactory factory) {
            return openOrCreateDatabase(name, mode, factory, null);
        }

        @Override
        public SQLiteDatabase openOrCreateDatabase(String name, int mode, SQLiteDatabase.CursorFactory factory,
                                                   @Nullable DatabaseErrorHandler errorHandler) {
            File dbFile = getDatabasePath(name);
            if (dbFile.getParentFile() != null && !dbFile.getParentFile().exists()) dbFile.getParentFile().mkdirs();
            int flags = SQLiteDatabase.CREATE_IF_NECESSARY;
            if ((mode & MODE_ENABLE_WRITE_AHEAD_LOGGING) != 0) flags |= SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING;
            return SQLiteDatabase.openDatabase(dbFile.getAbsolutePath(), factory, flags, errorHandler);
        }

        @Override
        public SharedPreferences getSharedPreferences(String name, int mode) {
            String safePrefix = "guest_" + sanitizePackageForPath(mSession.guestPackageName) + "_";
            return getBaseContext().getSharedPreferences(safePrefix + name, mode);
        }

        @Override
        public Object getSystemService(String name) {
            if (LAYOUT_INFLATER_SERVICE.equals(name)) {
                if (mGuestInflater == null) {
                    LayoutInflater baseInflater = (LayoutInflater) getBaseContext().getSystemService(LAYOUT_INFLATER_SERVICE);
                    mGuestInflater = baseInflater.cloneInContext(this);
                }
                return mGuestInflater;
            }
            return super.getSystemService(name);
        }

        @Override
        public void startActivity(Intent intent) {
            startActivity(intent, null);
        }

        @Override
        public void startActivity(Intent intent, @Nullable Bundle options) {
            if (mRouter != null && intent != null) {
                String targetCls = resolveIntentTargetClass(mSession, intent);
                if (targetCls != null && mSession.isGuestActivityClass(targetCls)) {
                    Intent routed = new Intent(intent);
                    routed.setComponent(new ComponentName(mSession.guestPackageName, targetCls));
                    mRouter.onGuestStartActivity(routed, -1);
                    return;
                }
            }
            super.startActivity(intent, options);
        }

        @Nullable
        @Override
        public ComponentName startService(Intent service) {
            ComponentName guestComp = tryStartGuestService(this, mSession, service);
            if (guestComp != null) return guestComp;
            return super.startService(service);
        }

        @Nullable
        @Override
        public ComponentName startForegroundService(Intent service) {
            ComponentName guestComp = tryStartGuestService(this, mSession, service);
            if (guestComp != null) return guestComp;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                return super.startForegroundService(service);
            }
            return super.startService(service);
        }

        @Override
        public boolean stopService(Intent service) {
            if (tryStopGuestService(mSession, service)) return true;
            return super.stopService(service);
        }

        @Override
        public boolean bindService(Intent service, ServiceConnection conn, int flags) {
            if (tryBindGuestService(this, mSession, service, conn)) return true;
            return super.bindService(service, conn, flags);
        }

        @Override
        public void unbindService(ServiceConnection conn) {
            if (tryUnbindGuestService(mSession, conn)) return;
            super.unbindService(conn);
        }

        @Override
        public void sendBroadcast(Intent intent) {
            if (tryDispatchGuestBroadcast(this, mSession, intent)) return;
            super.sendBroadcast(intent);
        }
    }

    /**
     * Wraps guest APK compiled Resources so calls to getIdentifier(name, defType, getPackageName())
     * seamlessly resolve guest resource IDs even though getPackageName() remains the host package
     * for Android OS Binder/AppOps/Toast security compliance.
     */
    @SuppressWarnings("deprecation")
    public static final class GuestResourcesWrapper extends Resources {
        private final String mGuestPackage;
        private final String mHostPackage;

        public GuestResourcesWrapper(@NonNull Resources delegate, @NonNull String guestPackage, @NonNull String hostPackage) {
            super(delegate.getAssets(), delegate.getDisplayMetrics(), delegate.getConfiguration());
            this.mGuestPackage = guestPackage;
            this.mHostPackage = hostPackage;
        }

        @Override
        public int getIdentifier(String name, String defType, String defPackage) {
            int id = super.getIdentifier(name, defType, defPackage);
            if (id != 0) return id;
            if (defPackage == null || defPackage.isEmpty() || mHostPackage.equals(defPackage)) {
                return super.getIdentifier(name, defType, mGuestPackage);
            }
            return 0;
        }
    }

    @Nullable
    private static ComponentName tryStartGuestService(@NonNull Context baseCtx,
                                                      @NonNull SandboxSession session,
                                                      @Nullable Intent intent) {
        if (intent == null) return null;
        String targetCls = resolveIntentTargetClass(session, intent);
        if (targetCls == null) return null;
        try {
            Class<?> cls = session.classLoader.loadClass(targetCls);
            if (!Service.class.isAssignableFrom(cls) || cls.getClassLoader() != session.classLoader) {
                return null;
            }
            Service svc = session.activeServices.get(targetCls);
            if (svc == null) {
                Constructor<?> ctor = cls.getDeclaredConstructor();
                ctor.setAccessible(true);
                svc = (Service) ctor.newInstance();
                GuestPluginContext svcCtx = new GuestPluginContext(baseCtx.getApplicationContext(), session, resolveBestThemeId(session, null), null);
                Method attachBase = findMethodInHierarchy(svc.getClass(), "attachBaseContext", Context.class);
                if (attachBase != null) {
                    attachBase.setAccessible(true);
                    attachBase.invoke(svc, svcCtx);
                }
                setFieldInHierarchy(svc, "mApplication", session.guestApplication);
                svc.onCreate();
                session.activeServices.put(targetCls, svc);
                appendLog(session.projectId, "SERVICE", "Started in-sandbox Service: " + shortClassName(targetCls));
            }
            Intent copy = new Intent(intent);
            copy.setExtrasClassLoader(session.classLoader);
            svc.onStartCommand(copy, 0, session.activeServices.size());
            return new ComponentName(session.guestPackageName, targetCls);
        } catch (Throwable t) {
            appendLog(session.projectId, "WARN", "Guest Service start warning (" + shortClassName(targetCls) + "): " + rootCauseMessage(t));
            return null;
        }
    }

    private static boolean tryStopGuestService(@NonNull SandboxSession session, @Nullable Intent intent) {
        if (intent == null) return false;
        String targetCls = resolveIntentTargetClass(session, intent);
        if (targetCls == null) return false;
        Service svc = session.activeServices.remove(targetCls);
        if (svc == null) return false;
        try { svc.onDestroy(); } catch (Throwable ignored) {}
        appendLog(session.projectId, "SERVICE", "Stopped in-sandbox Service: " + shortClassName(targetCls));
        return true;
    }

    private static boolean tryBindGuestService(@NonNull Context baseCtx,
                                               @NonNull SandboxSession session,
                                               @Nullable Intent intent,
                                               @Nullable ServiceConnection conn) {
        if (intent == null || conn == null) return false;
        String targetCls = resolveIntentTargetClass(session, intent);
        if (targetCls == null) return false;
        try {
            Class<?> cls = session.classLoader.loadClass(targetCls);
            if (!Service.class.isAssignableFrom(cls) || cls.getClassLoader() != session.classLoader) {
                return false;
            }
            Service svc = session.activeServices.get(targetCls);
            if (svc == null) {
                Constructor<?> ctor = cls.getDeclaredConstructor();
                ctor.setAccessible(true);
                svc = (Service) ctor.newInstance();
                GuestPluginContext svcCtx = new GuestPluginContext(baseCtx.getApplicationContext(), session, resolveBestThemeId(session, null), null);
                Method attachBase = findMethodInHierarchy(svc.getClass(), "attachBaseContext", Context.class);
                if (attachBase != null) {
                    attachBase.setAccessible(true);
                    attachBase.invoke(svc, svcCtx);
                }
                setFieldInHierarchy(svc, "mApplication", session.guestApplication);
                svc.onCreate();
                session.activeServices.put(targetCls, svc);
            }
            Intent copy = new Intent(intent);
            copy.setExtrasClassLoader(session.classLoader);
            IBinder binder = svc.onBind(copy);
            ComponentName cn = new ComponentName(session.guestPackageName, targetCls);
            session.boundServiceConnections.put(conn, targetCls);
            new Handler(Looper.getMainLooper()).post(() -> {
                try { conn.onServiceConnected(cn, binder); } catch (Throwable ignored) {}
            });
            appendLog(session.projectId, "SERVICE", "Bound in-sandbox Service: " + shortClassName(targetCls));
            return true;
        } catch (Throwable t) {
            appendLog(session.projectId, "WARN", "Guest Service bind warning (" + shortClassName(targetCls) + "): " + rootCauseMessage(t));
            return false;
        }
    }

    private static boolean tryUnbindGuestService(@NonNull SandboxSession session, @Nullable ServiceConnection conn) {
        if (conn == null) return false;
        String targetCls = session.boundServiceConnections.remove(conn);
        if (targetCls == null) return false;
        Service svc = session.activeServices.get(targetCls);
        if (svc != null) {
            try { svc.onUnbind(new Intent()); } catch (Throwable ignored) {}
        }
        return true;
    }

    private static boolean tryDispatchGuestBroadcast(@NonNull Context baseCtx,
                                                     @NonNull SandboxSession session,
                                                     @Nullable Intent intent) {
        if (intent == null) return false;
        String targetCls = resolveIntentTargetClass(session, intent);
        if (targetCls == null) return false;
        try {
            Class<?> cls = session.classLoader.loadClass(targetCls);
            if (!BroadcastReceiver.class.isAssignableFrom(cls) || cls.getClassLoader() != session.classLoader) {
                return false;
            }
            Constructor<?> ctor = cls.getDeclaredConstructor();
            ctor.setAccessible(true);
            BroadcastReceiver br = (BroadcastReceiver) ctor.newInstance();
            Intent copy = new Intent(intent);
            copy.setExtrasClassLoader(session.classLoader);
            br.onReceive(baseCtx, copy);
            appendLog(session.projectId, "BCAST", "Dispatched explicit BroadcastReceiver: " + shortClassName(targetCls));
            return true;
        } catch (Throwable t) {
            appendLog(session.projectId, "WARN", "Guest BroadcastReceiver warning: " + rootCauseMessage(t));
            return false;
        }
    }

    /**
     * Custom Instrumentation intercepting Activity.startActivity / startActivityForResult
     * so multi-screen guest apps navigate seamlessly inside NativeLivePreviewActivity.
     */
    public static final class SandboxInstrumentation extends Instrumentation {
        private final Activity mHostActivity;
        private final SandboxSession mSession;
        private final GuestActivityRouter mRouter;

        public SandboxInstrumentation(@NonNull Activity hostActivity,
                                      @NonNull SandboxSession session,
                                      @NonNull GuestActivityRouter router) {
            this.mHostActivity = hostActivity;
            this.mSession = session;
            this.mRouter = router;
        }

        @SuppressWarnings("unused")
        public ActivityResult execStartActivity(
                Context who, IBinder contextThread, IBinder token, Activity target,
                Intent intent, int requestCode, Bundle options) {
            if (intent != null) {
                String targetCls = resolveIntentTargetClass(mSession, intent);
                if (targetCls != null && mSession.isGuestActivityClass(targetCls)) {
                    Intent routed = new Intent(intent);
                    routed.setComponent(new ComponentName(mSession.guestPackageName, targetCls));
                    appendLog(mSession.projectId, "NAV", "startActivity -> " + targetCls + " (req=" + requestCode + ")");
                    mRouter.onGuestStartActivity(routed, requestCode);
                    return null;
                }
                // External Android intent (browser, share, settings, picker) -> forward to real host Activity
                try {
                    appendLog(mSession.projectId, "INTENT", "Forwarding external intent: " + intent.getAction());
                    mHostActivity.startActivityForResult(intent, requestCode >= 0 ? requestCode : 49500, options);
                } catch (Throwable t) {
                    appendLog(mSession.projectId, "WARN", "External intent failed: " + t.getMessage());
                }
            }
            return null;
        }
    }

    // =========================================================================
    // GUEST ACTIVITY ATTACHMENT & FULL LIFECYCLE DRIVER
    // =========================================================================

    @NonNull
    public static GuestActivityRecord createAndStartGuestActivity(@NonNull Activity hostActivity,
                                                                  @NonNull SandboxSession session,
                                                                  @NonNull String activityClassName,
                                                                  @Nullable Intent incomingIntent,
                                                                  int requestCode,
                                                                  @Nullable Activity callerActivity,
                                                                  @NonNull GuestActivityRouter router,
                                                                  @NonNull ViewGroup mountContainer) throws Exception {
        // Ensure Android 9..16 hidden API exemptions are unlocked so Activity.mFragments,
        // mWindow, mOnBackInvokedDispatcher, performStart, and performResume are accessible.
        String unlockMode = ensureHiddenApiExemptions(session.projectId);
        if (!"already_ok".equals(unlockMode) && !"not_needed".equals(unlockMode)) {
            appendLog(session.projectId, "SANDBOX", "Hidden API access mode: " + unlockMode);
        }

        String normClass = normalizeClassName(session.guestPackageName, activityClassName);
        ActivityInfo actInfo = session.activityInfoMap.get(normClass);
        int themeResId = resolveBestThemeId(session, actInfo);

        Class<?> clazz = session.classLoader.loadClass(normClass);
        if (!Activity.class.isAssignableFrom(clazz)) {
            throw new IllegalArgumentException("Class is not an android.app.Activity: " + normClass);
        }
        Constructor<?> ctor = clazz.getDeclaredConstructor();
        ctor.setAccessible(true);
        Activity guest = (Activity) ctor.newInstance();

        GuestPluginContext guestCtx = new GuestPluginContext(hostActivity, session, themeResId, router);

        // 1. Attach base context via protected ContextWrapper.attachBaseContext
        Method attachBase = Context.class.getClassLoader() != null
            ? findMethodInHierarchy(guest.getClass(), "attachBaseContext", Context.class) : null;
        if (attachBase != null) {
            attachBase.setAccessible(true);
            attachBase.invoke(guest, guestCtx);
        }

        // 2. Bind guest Resources & Theme on ContextThemeWrapper BEFORE setTheme / onCreate
        setFieldInHierarchy(guest, "mResources", session.guestResources);
        setFieldInHierarchy(guest, "mThemeResource", themeResId);
        setFieldInHierarchy(guest, "mTheme", null);
        if (themeResId != 0) {
            try {
                guest.setTheme(themeResId);
            } catch (Throwable ignored) {
            }
        }

        // 3. Create a PhoneWindow with the host's valid IBinder window token so guest AlertDialog,
        //    BottomSheetDialog, Spinner dropdowns, PopupMenu, and soft keyboard work natively!
        //    (mToken is cleared to null before dispatchDestroy so teardown can never affect host.)
        Window guestWindow = createGuestWindow(guest, themeResId);
        guestWindow.setCallback(guest);
        IBinder hostToken = extractHostToken(hostActivity);
        try {
            guestWindow.setWindowManager(hostActivity.getWindowManager(), hostToken, normClass, true);
        } catch (Throwable ignored) {
            try {
                guestWindow.setWindowManager(hostActivity.getWindowManager(), hostToken, normClass);
            } catch (Throwable ignored2) {
            }
        }
        guestWindow.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);

        // 4. Attach Activity runtime internals while staying decoupled from host's mMainThread,
        //    mAssistToken, and mOnBackInvokedDispatcher so guest teardown never harms Studio!
        SandboxInstrumentation instr = new SandboxInstrumentation(hostActivity, session, router);
        setFieldInHierarchy(guest, "mWindow", guestWindow);
        setFieldInHierarchy(guest, "mWindowManager", guestWindow.getWindowManager());
        setFieldInHierarchy(guest, "mToken", hostToken);
        setFieldInHierarchy(guest, "mApplication", session.guestApplication);
        setFieldInHierarchy(guest, "mInstrumentation", instr);
        setFieldInHierarchy(guest, "mUiThread", Thread.currentThread());
        setFieldInHierarchy(guest, "mHandler", new Handler(Looper.getMainLooper()));
        setFieldInHierarchy(guest, "mParent", null);
        setFieldInHierarchy(guest, "mTitle", session.appLabel);
        setFieldInHierarchy(guest, "mComponent", new ComponentName(session.guestPackageName, normClass));
        setFieldInHierarchy(guest, "mCurrentConfig", new Configuration(session.guestResources.getConfiguration()));
        if (actInfo != null) {
            setFieldInHierarchy(guest, "mActivityInfo", actInfo);
        }
        // Bind PhoneWindow LayoutInflater private factory to guest Activity (just like Activity.attach)
        try {
            LayoutInflater wInf = guestWindow.getLayoutInflater();
            if (wInf != null) {
                Method setPriv = findMethodInHierarchy(wInf.getClass(), "setPrivateFactory", LayoutInflater.Factory2.class);
                if (setPriv != null) {
                    setPriv.setAccessible(true);
                    setPriv.invoke(wInf, guest);
                }
            }
        } catch (Throwable ignored) {
        }

        // Attach android.app.FragmentController host so Activity.onCreate -> mFragments.dispatchCreate()
        // never throws `IllegalStateException: No activity` on Android 9..16!
        boolean fragsAttached = attachGuestFragmentController(guest, session.projectId);
        if (!fragsAttached) {
            appendLog(session.projectId, "WARN", "FragmentController host attachment fallback did not confirm mHost; hidden APIs may still be restricted.");
        }

        Intent launchIntent = incomingIntent != null ? new Intent(incomingIntent) : new Intent(Intent.ACTION_MAIN);
        launchIntent.setComponent(new ComponentName(session.guestPackageName, normClass));
        launchIntent.setExtrasClassLoader(session.classLoader);
        int hostDepth = hostActivity.getIntent() != null
            ? hostActivity.getIntent().getIntExtra(EXTRA_SANDBOX_DEPTH, 0) : 0;
        launchIntent.putExtra(EXTRA_SANDBOX_DEPTH, hostDepth + 1);
        guest.setIntent(launchIntent);

        // 5. Execute guest Activity.onCreate() via real Instrumentation
        appendLog(session.projectId, "LIFE", "onCreate -> " + shortClassName(normClass));
        instr.callActivityOnCreate(guest, null);

        // 6. Mount ONLY the guest's android.R.id.content View (NEVER PhoneWindow.DecorView!),
        //    while transferring ALL ViewTree*Owner tags (LifecycleOwner, ViewModelStoreOwner,
        //    SavedStateRegistryOwner, OnBackPressedDispatcherOwner, Compose Recomposer) from DecorView
        //    onto contentView so Jetpack Compose, ViewModels, LiveData, and Navigation work 100% natively!
        View decorView = null;
        try { decorView = guestWindow.getDecorView(); } catch (Throwable ignored) {}
        View contentView = extractContentViewForMount(guestWindow, guestCtx);
        if (decorView != null && decorView != contentView) {
            transferViewTreeTags(decorView, contentView);
        }
        if (contentView.getParent() instanceof ViewGroup) {
            ((ViewGroup) contentView.getParent()).removeView(contentView);
        }
        mountContainer.removeAllViews();
        mountContainer.addView(contentView, new ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 7. Drive full ON_START + ON_RESUME across Activity, FragmentController, and AndroidX LifecycleRegistry
        dispatchStart(guest, instr);
        dispatchResume(guest, instr);
        contentView.requestLayout();

        return new GuestActivityRecord(normClass, guest, guestCtx, guestWindow, contentView, requestCode, callerActivity);
    }

    @NonNull
    public static View extractContentViewForMount(@NonNull Window guestWindow, @NonNull Context fallbackCtx) {
        try {
            View content = guestWindow.findViewById(android.R.id.content);
            if (content instanceof ViewGroup) {
                return content;
            }
        } catch (Throwable ignored) {
        }
        // Fallback: wrap children of DecorView into a plain FrameLayout — never return DecorView itself!
        FrameLayout wrapper = new FrameLayout(fallbackCtx);
        try {
            View decor = guestWindow.getDecorView();
            if (decor instanceof ViewGroup) {
                ViewGroup dg = (ViewGroup) decor;
                while (dg.getChildCount() > 0) {
                    View child = dg.getChildAt(0);
                    dg.removeViewAt(0);
                    wrapper.addView(child);
                }
            }
        } catch (Throwable ignored) {
        }
        return wrapper;
    }

    /**
     * Copies all keyed tags (ViewTreeLifecycleOwner, ViewTreeViewModelStoreOwner,
     * ViewTreeSavedStateRegistryOwner, ViewTreeOnBackPressedDispatcherOwner, Compose Recomposer)
     * from the guest DecorView onto the mounted contentView so Compose & AndroidX work natively.
     */
    @SuppressWarnings("unchecked")
    public static int transferViewTreeTags(@NonNull View fromView, @NonNull View toView) {
        int copied = 0;
        try {
            Object rawTags = getFieldInHierarchy(fromView, "mKeyedTags");
            if (rawTags instanceof SparseArray) {
                SparseArray<Object> tags = (SparseArray<Object>) rawTags;
                for (int i = 0; i < tags.size(); i++) {
                    int key = tags.keyAt(i);
                    Object val = tags.valueAt(i);
                    if (val != null && toView.getTag(key) == null) {
                        toView.setTag(key, val);
                        copied++;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return copied;
    }

    @SuppressWarnings("deprecation")
    private static void driveFragmentAndLifecycleEvent(@NonNull Activity guest, @NonNull String stage) {
        // 1. Advance Activity.mFragments (FragmentController)
        try {
            Object frags = getFieldInHierarchy(guest, "mFragments");
            if (frags instanceof FragmentController) {
                FragmentController fc = (FragmentController) frags;
                switch (stage) {
                    case "ON_START":   fc.dispatchStart(); break;
                    case "ON_RESUME":  fc.dispatchResume(); break;
                    case "ON_PAUSE":   fc.dispatchPause(); break;
                    case "ON_STOP":    fc.dispatchStop(); break;
                    case "ON_DESTROY": fc.dispatchDestroy(); break;
                }
            }
        } catch (Throwable ignored) {
        }

        // 2. Advance AndroidX ComponentActivity LifecycleRegistry (in guest's own ClassLoader!)
        //    so Jetpack Compose Recomposer, Fragments, ViewModels, LiveData & repeatOnLifecycle run live!
        try {
            Method getLifecycle = findMethodInHierarchy(guest.getClass(), "getLifecycle");
            if (getLifecycle != null) {
                getLifecycle.setAccessible(true);
                Object lifecycle = getLifecycle.invoke(guest);
                if (lifecycle != null) {
                    ClassLoader gCl = lifecycle.getClass().getClassLoader();
                    Class<?> eventCls = gCl != null
                        ? gCl.loadClass("androidx.lifecycle.Lifecycle$Event")
                        : Class.forName("androidx.lifecycle.Lifecycle$Event");
                    @SuppressWarnings({"unchecked", "rawtypes"})
                    Object ev = Enum.valueOf((Class<? extends Enum>) eventCls, stage);
                    Method handleEv = findMethodInHierarchy(lifecycle.getClass(), "handleLifecycleEvent", eventCls);
                    if (handleEv != null) {
                        handleEv.setAccessible(true);
                        handleEv.invoke(lifecycle, ev);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    public static void dispatchStart(@NonNull Activity guest, @NonNull Instrumentation instr) {
        boolean called = false;
        try {
            instr.callActivityOnStart(guest);
            called = true;
        } catch (Throwable ignored) {
        }
        if (!called) {
            try {
                Method m = findMethodInHierarchy(guest.getClass(), "onStart");
                if (m != null) { m.setAccessible(true); m.invoke(guest); }
            } catch (Throwable ignored) {
            }
        }
        driveFragmentAndLifecycleEvent(guest, "ON_START");
    }

    public static void dispatchResume(@NonNull Activity guest, @NonNull Instrumentation instr) {
        boolean called = false;
        try {
            instr.callActivityOnResume(guest);
            called = true;
        } catch (Throwable ignored) {
        }
        if (!called) {
            try {
                Method m = findMethodInHierarchy(guest.getClass(), "onResume");
                if (m != null) { m.setAccessible(true); m.invoke(guest); }
            } catch (Throwable ignored) {
            }
        }
        driveFragmentAndLifecycleEvent(guest, "ON_RESUME");
    }

    public static void dispatchPause(@NonNull Activity guest) {
        driveFragmentAndLifecycleEvent(guest, "ON_PAUSE");
        try {
            new Instrumentation().callActivityOnPause(guest);
        } catch (Throwable ignored) {
        }
    }

    public static void dispatchStop(@NonNull Activity guest) {
        driveFragmentAndLifecycleEvent(guest, "ON_STOP");
        try {
            new Instrumentation().callActivityOnStop(guest);
        } catch (Throwable ignored) {
        }
    }

    /**
     * Safely tears down a guest Activity via Instrumentation.callActivityOnDestroy() after clearing
     * mToken so tearing down a guest Activity can NEVER corrupt the host Studio Activity's window.
     */
    public static void dispatchDestroy(@NonNull Activity guest) {
        setFieldInHierarchy(guest, "mToken", null);
        driveFragmentAndLifecycleEvent(guest, "ON_DESTROY");
        try {
            new Instrumentation().callActivityOnDestroy(guest);
        } catch (Throwable ignored) {
        }
        stopGuestLocalServerIfLoaded(guest.getClass().getClassLoader());
    }

    /**
     * If the guest APK spawned its own ApkBuilderLocalServer singleton inside its isolated
     * ClassLoader (during self-preview), stop its ephemeral ServerSocket cleanly on teardown.
     */
    public static void stopGuestLocalServerIfLoaded(@Nullable ClassLoader guestCl) {
        if (guestCl == null || guestCl == ApkSandboxRuntime.class.getClassLoader()) return;
        try {
            Class<?> srvCls = guestCl.loadClass("com.termux.app.apkbuilder.ApkBuilderLocalServer");
            if (srvCls.getClassLoader() != guestCl) return;
            Field instField = srvCls.getDeclaredField("sInstance");
            instField.setAccessible(true);
            Object inst = instField.get(null);
            if (inst != null) {
                Method stopM = srvCls.getDeclaredMethod("stopServer");
                stopM.setAccessible(true);
                stopM.invoke(inst);
                instField.set(null, null);
            }
        } catch (Throwable ignored) {
        }
    }

    public static int extractActivityResultCode(@NonNull Activity guest) {
        Object val = getFieldInHierarchy(guest, "mResultCode");
        return (val instanceof Integer) ? (Integer) val : Activity.RESULT_CANCELED;
    }

    @Nullable
    public static Intent extractActivityResultData(@NonNull Activity guest) {
        Object val = getFieldInHierarchy(guest, "mResultData");
        return (val instanceof Intent) ? (Intent) val : null;
    }

    public static void dispatchActivityResult(@NonNull Activity guest, int requestCode, int resultCode, @Nullable Intent data) {
        try {
            Method m = findMethodInHierarchy(guest.getClass(), "onActivityResult", int.class, int.class, Intent.class);
            if (m != null) {
                m.setAccessible(true);
                m.invoke(guest, requestCode, resultCode, data);
            }
        } catch (Throwable ignored) {
        }
    }

    public static void dispatchRequestPermissionsResult(@NonNull Activity guest, int requestCode,
                                                        @NonNull String[] permissions, @NonNull int[] grantResults) {
        try {
            Method m = findMethodInHierarchy(guest.getClass(), "onRequestPermissionsResult",
                int.class, String[].class, int[].class);
            if (m != null) {
                m.setAccessible(true);
                m.invoke(guest, requestCode, permissions, grantResults);
            }
        } catch (Throwable ignored) {
        }
    }

    // =========================================================================
    // INTERNAL HELPERS
    // =========================================================================

    private static void initGuestApplication(@NonNull Context appCtx, @NonNull SandboxSession session) {
        int appTheme = resolveBestThemeId(session, null);
        GuestPluginContext appPluginCtx = new GuestPluginContext(appCtx, session, appTheme, null);
        Application guestApp = null;

        String appClass = session.applicationInfo.className;
        boolean sameAsHostPkg = session.guestPackageName.equals(appCtx.getPackageName());
        if (sameAsHostPkg && appClass != null && !appClass.trim().isEmpty()) {
            appendLog(session.projectId, "SANDBOX",
                "Host-package isolation: using lightweight sandbox Application instead of re-running " + shortClassName(appClass));
        } else if (appClass != null && !appClass.trim().isEmpty()) {
            String normAppCls = normalizeClassName(session.guestPackageName, appClass);
            try {
                Class<?> ac = session.classLoader.loadClass(normAppCls);
                if (Application.class.isAssignableFrom(ac)) {
                    Constructor<?> ctor = ac.getDeclaredConstructor();
                    ctor.setAccessible(true);
                    Application customApp = (Application) ctor.newInstance();
                    Method attach = findMethodInHierarchy(customApp.getClass(), "attach", Context.class);
                    if (attach != null) {
                        attach.setAccessible(true);
                        attach.invoke(customApp, appPluginCtx);
                    } else {
                        Method attachBase = findMethodInHierarchy(customApp.getClass(), "attachBaseContext", Context.class);
                        if (attachBase != null) {
                            attachBase.setAccessible(true);
                            attachBase.invoke(customApp, appPluginCtx);
                        }
                    }
                    session.guestApplication = customApp;
                    customApp.onCreate();
                    guestApp = customApp;
                    appendLog(session.projectId, "SANDBOX", "Initialized guest Application: " + shortClassName(normAppCls));
                }
            } catch (Throwable t) {
                appendLog(session.projectId, "WARN", "Guest Application.onCreate warning (" + shortClassName(normAppCls) + "): " + rootCauseMessage(t));
            }
        }

        if (guestApp == null) {
            try {
                Application baseApp = new Application();
                Method attachBase = findMethodInHierarchy(baseApp.getClass(), "attachBaseContext", Context.class);
                if (attachBase != null) {
                    attachBase.setAccessible(true);
                    attachBase.invoke(baseApp, appPluginCtx);
                }
                session.guestApplication = baseApp;
            } catch (Throwable ignored) {
            }
        }

        // Bootstrap guest AndroidX Startup initializers (Emoji2, Lifecycle, WorkManager) if present
        if (!sameAsHostPkg) {
            try {
                Class<?> appInitCls = session.classLoader.loadClass("androidx.startup.AppInitializer");
                Method getInst = appInitCls.getDeclaredMethod("getInstance", Context.class);
                getInst.setAccessible(true);
                Object initObj = getInst.invoke(null, appPluginCtx);
                if (initObj != null) {
                    Method discover = findMethodInHierarchy(appInitCls, "discoverAndInitialize", Bundle.class);
                    if (discover != null && session.applicationInfo.metaData != null) {
                        discover.setAccessible(true);
                        discover.invoke(initObj, session.applicationInfo.metaData);
                    }
                }
            } catch (Throwable ignored) {
            }
        }
    }

    @NonNull
    private static Window createGuestWindow(@NonNull Activity guest, int themeResId) throws Exception {
        try {
            Class<?> pwClass = Class.forName("com.android.internal.policy.PhoneWindow");
            Constructor<?> c = pwClass.getConstructor(Context.class);
            c.setAccessible(true);
            return (Window) c.newInstance(guest);
        } catch (Throwable ignored) {
        }
        // 100% public SDK fallback: Dialog creates a real PhoneWindow attached to guest
        Dialog d = new Dialog(guest, themeResId != 0 ? themeResId : android.R.style.Theme_DeviceDefault_NoActionBar);
        Window w = d.getWindow();
        if (w == null) throw new IllegalStateException("Could not create guest Window");
        w.setBackgroundDrawable(null);
        return w;
    }

    @Nullable
    private static IBinder extractHostToken(@NonNull Activity hostActivity) {
        try {
            Object t = getFieldInHierarchy(hostActivity, "mToken");
            if (t instanceof IBinder) return (IBinder) t;
        } catch (Throwable ignored) {
        }
        try {
            Window hw = hostActivity.getWindow();
            if (hw != null && hw.getAttributes() != null) return hw.getAttributes().token;
        } catch (Throwable ignored) {
        }
        return null;
    }

    @NonNull
    private static Resources loadGuestResources(@NonNull Context appCtx,
                                                @NonNull PackageManager pm,
                                                @NonNull ApplicationInfo ai,
                                                @NonNull String apkPath) throws Exception {
        try {
            Resources r = pm.getResourcesForApplication(ai);
            if (r != null) return r;
        } catch (Throwable ignored) {
        }
        AssetManager am = AssetManager.class.getDeclaredConstructor().newInstance();
        Method addPath = AssetManager.class.getDeclaredMethod("addAssetPath", String.class);
        addPath.setAccessible(true);
        addPath.invoke(am, apkPath);
        Resources hostRes = appCtx.getResources();
        return new Resources(am, hostRes.getDisplayMetrics(), hostRes.getConfiguration());
    }

    public static int resolveBestThemeId(@NonNull SandboxSession session, @Nullable ActivityInfo actInfo) {
        if (actInfo != null && actInfo.theme != 0) return actInfo.theme;
        if (session.applicationInfo.theme != 0) return session.applicationInfo.theme;
        String pkg = session.guestPackageName;
        String[] candidates = new String[]{
            "Theme.Material3.DayNight.NoActionBar",
            "Theme.MaterialComponents.DayNight.NoActionBar",
            "Theme.AppCompat.DayNight.NoActionBar",
            "Theme.AppCompat.NoActionBar",
            "Theme.AppCompat.Light.NoActionBar",
            "AppTheme"
        };
        for (String name : candidates) {
            int id = session.guestResources.getIdentifier(name, "style", pkg);
            if (id != 0) return id;
        }
        return android.R.style.Theme_DeviceDefault_NoActionBar;
    }

    @Nullable
    public static String resolveIntentTargetClass(@NonNull SandboxSession session, @NonNull Intent intent) {
        ComponentName cn = intent.getComponent();
        if (cn != null && cn.getClassName() != null && !cn.getClassName().isEmpty()) {
            return normalizeClassName(session.guestPackageName, cn.getClassName());
        }
        String pkg = intent.getPackage();
        if (pkg != null && pkg.equals(session.guestPackageName)) {
            if (Intent.ACTION_MAIN.equals(intent.getAction()) && !session.launcherActivityClass.isEmpty()) {
                return session.launcherActivityClass;
            }
        }
        return null;
    }

    @NonNull
    public static String resolveLauncherActivityClass(@NonNull String guestPkg,
                                                      @Nullable String manifestHint,
                                                      @NonNull List<String> declaredActivities) {
        if (manifestHint != null && !manifestHint.trim().isEmpty()) {
            String norm = normalizeClassName(guestPkg, manifestHint.trim());
            if (declaredActivities.isEmpty() || declaredActivities.contains(norm)) return norm;
        }
        for (String a : declaredActivities) {
            if (a.endsWith(".MainActivity") || a.endsWith(".LauncherActivity") || a.endsWith(".HomeActivity")) {
                return a;
            }
        }
        if (!declaredActivities.isEmpty()) return declaredActivities.get(0);
        return guestPkg + ".MainActivity";
    }

    @NonNull
    public static String normalizeClassName(@NonNull String pkg, @NonNull String rawName) {
        String s = rawName.trim();
        if (s.startsWith(".")) return pkg + s;
        if (!s.contains(".")) return pkg + "." + s;
        return s;
    }

    @NonNull
    public static String shortClassName(@NonNull String fullName) {
        int dot = fullName.lastIndexOf('.');
        return dot >= 0 ? fullName.substring(dot + 1) : fullName;
    }

    @NonNull
    public static String rootCauseMessage(@Nullable Throwable t) {
        if (t == null) return "Unknown error";
        Throwable cur = t;
        while (cur.getCause() != null && cur.getCause() != cur) cur = cur.getCause();
        return cur.getClass().getSimpleName() + (cur.getMessage() != null ? (": " + cur.getMessage()) : "");
    }

    @NonNull
    public static String stackTraceToString(@NonNull Throwable t) {
        StringWriter sw = new StringWriter();
        t.printStackTrace(new PrintWriter(sw));
        String full = sw.toString();
        return full.length() > 4000 ? full.substring(0, 4000) + "\n..." : full;
    }

    public static int extractNativeLibs(@NonNull File apkFile, @NonNull File outDir) {
        int count = 0;
        String[] abis = Build.SUPPORTED_ABIS != null && Build.SUPPORTED_ABIS.length > 0
            ? Build.SUPPORTED_ABIS : new String[]{"arm64-v8a", "armeabi-v7a"};
        try (ZipFile zf = new ZipFile(apkFile)) {
            String chosenPrefix = null;
            for (String abi : abis) {
                String pfx = "lib/" + abi + "/";
                Enumeration<? extends ZipEntry> en = zf.entries();
                while (en.hasMoreElements()) {
                    ZipEntry e = en.nextElement();
                    if (!e.isDirectory() && e.getName().startsWith(pfx) && e.getName().endsWith(".so")) {
                        chosenPrefix = pfx;
                        break;
                    }
                }
                if (chosenPrefix != null) break;
            }
            if (chosenPrefix == null) return 0;

            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                if (e.isDirectory() || !e.getName().startsWith(chosenPrefix) || !e.getName().endsWith(".so")) continue;
                String libName = e.getName().substring(chosenPrefix.length());
                if (libName.contains("/") || libName.contains("..")) continue;
                File dest = new File(outDir, libName);
                try (InputStream is = zf.getInputStream(e); FileOutputStream fos = new FileOutputStream(dest)) {
                    byte[] buf = new byte[16384];
                    int n;
                    while ((n = is.read(buf)) > 0) fos.write(buf, 0, n);
                }
                //noinspection ResultOfMethodCallIgnored
                dest.setReadable(true, false);
                //noinspection ResultOfMethodCallIgnored
                dest.setExecutable(true, false);
                count++;
            }
        } catch (Exception ignored) {
        }
        return count;
    }

    @NonNull
    public static String sanitizePackageForPath(@Nullable String raw) {
        if (raw == null || raw.trim().isEmpty()) return "guest";
        return raw.replaceAll("[^A-Za-z0-9_.-]", "_");
    }

    // =========================================================================
    // ANDROID 9..16 HIDDEN API UNLOCKER & FRAGMENT CONTROLLER ATTACHER
    // =========================================================================

    @SuppressWarnings("unused")
    private static final class HelperNeverCall {
        private static void a() {}
        private static void b() {}
    }

    @SuppressWarnings("unused")
    private static class HelperMethodHandle {
        private final MethodType type = null;
        private MethodType nominalType;
        private MethodHandle cachedSpreadInvoker;
        protected final int handleKind = 0;
        protected final long artFieldOrMethod = 0;
    }

    @SuppressWarnings("unused")
    private static final class HelperClassMirror {
        private transient ClassLoader classLoader;
        private transient Class<?> componentType;
        private transient Object dexCache;
        private transient Object extData;
        private transient Object[] ifTable;
        private transient String name;
        private transient Class<?> superClass;
        private transient Object vtable;
        private transient long iFields;
        private transient long methods;
        private transient long sFields;
    }

    @NonNull
    public static synchronized String ensureHiddenApiExemptions(@Nullable String projectId) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            sHiddenApiUnlockMode = "not_needed";
            return sHiddenApiUnlockMode;
        }
        if (canAccessActivityFragmentsField()) {
            if (sHiddenApiUnlockMode.isEmpty()) sHiddenApiUnlockMode = "already_ok";
            return "already_ok";
        }

        // Tier 1: Double-reflection (works on Android 9-10 and relaxed OEM ROMs)
        try {
            Method forName = Class.class.getDeclaredMethod("forName", String.class);
            Method getDeclaredMethod = Class.class.getDeclaredMethod("getDeclaredMethod", String.class, Class[].class);
            Class<?> vmRuntimeClass = (Class<?>) forName.invoke(null, "dalvik.system.VMRuntime");
            Method getRuntime = (Method) getDeclaredMethod.invoke(vmRuntimeClass, "getRuntime", null);
            Method setExemptions = (Method) getDeclaredMethod.invoke(vmRuntimeClass, "setHiddenApiExemptions", new Class[]{String[].class});
            Object runtime = getRuntime.invoke(null);
            setExemptions.invoke(runtime, new Object[]{new String[]{"L"}});
            if (canAccessActivityFragmentsField()) {
                sHiddenApiUnlockMode = "meta_reflect";
                return sHiddenApiUnlockMode;
            }
        } catch (Throwable ignored) {
        }

        // Tier 2: Self-verified Unsafe + MethodHandles ART method scanner (Android 9..16 / API 28..36)
        try {
            if (unlockViaUnsafeMethodHandles()) {
                if (canAccessActivityFragmentsField()) {
                    sHiddenApiUnlockMode = "unsafe_mh";
                    return sHiddenApiUnlockMode;
                }
            }
        } catch (Throwable t) {
            if (projectId != null) {
                appendLog(projectId, "WARN", "Hidden API unlock note: " + rootCauseMessage(t));
            }
        }

        sHiddenApiUnlockMode = "restricted";
        return sHiddenApiUnlockMode;
    }

    public static boolean canAccessActivityFragmentsField() {
        try {
            Field f = Activity.class.getDeclaredField("mFragments");
            return f != null;
        } catch (Throwable ignored) {
            return false;
        }
    }

    @RequiresApi(api = Build.VERSION_CODES.P)
    private static boolean unlockViaUnsafeMethodHandles() throws Throwable {
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        Field theUnsafeField = unsafeClass.getDeclaredField("theUnsafe");
        theUnsafeField.setAccessible(true);
        Object unsafe = theUnsafeField.get(null);

        Method objectFieldOffset = unsafeClass.getDeclaredMethod("objectFieldOffset", Field.class);
        Method getLongObj = unsafeClass.getDeclaredMethod("getLong", Object.class, long.class);
        Method putLongObj = unsafeClass.getDeclaredMethod("putLong", Object.class, long.class, long.class);
        Method getIntAddr = unsafeClass.getDeclaredMethod("getInt", long.class);

        long artOffset = (Long) objectFieldOffset.invoke(unsafe, HelperMethodHandle.class.getDeclaredField("artFieldOrMethod"));
        long methodsOffset = (Long) objectFieldOffset.invoke(unsafe, HelperClassMirror.class.getDeclaredField("methods"));

        Method mA = HelperNeverCall.class.getDeclaredMethod("a");
        Method mB = HelperNeverCall.class.getDeclaredMethod("b");
        mA.setAccessible(true);
        mB.setAccessible(true);

        MethodHandles.Lookup lookup = MethodHandles.lookup();
        MethodHandle mhA = lookup.unreflect(mA);
        MethodHandle mhB = lookup.unreflect(mB);

        long aAddr = (Long) getLongObj.invoke(unsafe, mhA, artOffset);
        long bAddr = (Long) getLongObj.invoke(unsafe, mhB, artOffset);
        long neverMethods = (Long) getLongObj.invoke(unsafe, HelperNeverCall.class, methodsOffset);
        if (neverMethods == 0L || aAddr <= neverMethods || bAddr <= neverMethods || aAddr == bAddr) {
            return false;
        }
        // Strict pointer-range & method-count verification before dereferencing ART native memory
        if ((aAddr - neverMethods) >= 4096L || (bAddr - neverMethods) >= 4096L) {
            return false;
        }
        int neverMethodCount = (Integer) getIntAddr.invoke(unsafe, neverMethods);
        if (neverMethodCount < 2 || neverMethodCount > 32) {
            return false;
        }

        long artMethodSize = Math.abs(bAddr - aAddr);
        if (artMethodSize < 16L || artMethodSize > 256L) {
            return false;
        }
        long artMethodBias = (Math.min(aAddr, bAddr) - neverMethods) % artMethodSize;

        // Mathematical self-verification on HelperNeverCall before touching VMRuntime
        MethodHandle probe = lookup.unreflect(mA);
        putLongObj.invoke(unsafe, probe, artOffset, bAddr);
        Executable checkExec = MethodHandles.reflectAs(Executable.class, probe);
        if (checkExec == null || !"b".equals(checkExec.getName())) {
            return false;
        }

        // Scan dalvik.system.VMRuntime methods to retrieve getRuntime() & setHiddenApiExemptions(String[])
        Class<?> vmRuntimeClass = Class.forName("dalvik.system.VMRuntime");
        long vmMethods = (Long) getLongObj.invoke(unsafe, vmRuntimeClass, methodsOffset);
        if (vmMethods == 0L) return false;
        int methodCount = (Integer) getIntAddr.invoke(unsafe, vmMethods);
        if (methodCount <= 0 || methodCount > 512) return false;

        Method getRuntimeMethod = null;
        Method setExemptionsMethod = null;
        for (int i = 0; i < methodCount; i++) {
            long addr = vmMethods + artMethodBias + (long) i * artMethodSize;
            MethodHandle mh = lookup.unreflect(mA);
            putLongObj.invoke(unsafe, mh, artOffset, addr);
            try {
                Executable exec = MethodHandles.reflectAs(Executable.class, mh);
                if (exec instanceof Method) {
                    String mName = exec.getName();
                    if ("getRuntime".equals(mName) && exec.getParameterCount() == 0) {
                        getRuntimeMethod = (Method) exec;
                    } else if ("setHiddenApiExemptions".equals(mName) && exec.getParameterCount() == 1) {
                        setExemptionsMethod = (Method) exec;
                    }
                    if (getRuntimeMethod != null && setExemptionsMethod != null) break;
                }
            } catch (Throwable ignored) {
            }
        }

        if (getRuntimeMethod == null || setExemptionsMethod == null) {
            return false;
        }
        getRuntimeMethod.setAccessible(true);
        setExemptionsMethod.setAccessible(true);
        Object runtime = getRuntimeMethod.invoke(null);
        setExemptionsMethod.invoke(runtime, new Object[]{new String[]{"L"}});
        return true;
    }

    @SuppressWarnings("deprecation")
    private static boolean attachGuestFragmentController(@NonNull Activity guest, @NonNull String projectId) {
        // 1. Standard lookup: Activity.mFragments -> public FragmentController.attachHost(null)
        try {
            Object frags = getFieldInHierarchy(guest, "mFragments");
            if (frags == null) {
                for (Field f : Activity.class.getDeclaredFields()) {
                    if (FragmentController.class.isAssignableFrom(f.getType())) {
                        f.setAccessible(true);
                        frags = f.get(guest);
                        break;
                    }
                }
            }
            if (frags instanceof FragmentController) {
                ((FragmentController) frags).attachHost(null);
                Object fm = guest.getFragmentManager();
                if (fm != null && getFieldInHierarchy(fm, "mHost") != null) {
                    return true;
                }
                return true;
            }
        } catch (Throwable t) {
            appendLog(projectId, "WARN", "FragmentController.attachHost error: " + rootCauseMessage(t));
        }

        // 2. Fallback: attach host directly on public guest.getFragmentManager() (FragmentManagerImpl)
        try {
            Object fm = guest.getFragmentManager();
            if (fm != null) {
                if (getFieldInHierarchy(fm, "mHost") != null) return true;
                Class<?> hostCbCls = Class.forName("android.app.Activity$HostCallbacks");
                Constructor<?> hcCtor = hostCbCls.getDeclaredConstructor(Activity.class);
                hcCtor.setAccessible(true);
                Object hostCallbacks = hcCtor.newInstance(guest);
                for (Method m : fm.getClass().getDeclaredMethods()) {
                    if ("attachController".equals(m.getName()) && m.getParameterTypes().length == 3) {
                        m.setAccessible(true);
                        m.invoke(fm, hostCallbacks, hostCallbacks, null);
                        return true;
                    }
                }
            }
        } catch (Throwable t) {
            appendLog(projectId, "WARN", "FragmentManager.attachController fallback error: " + rootCauseMessage(t));
        }
        return false;
    }

    @Nullable
    private static Field findFieldInHierarchy(@NonNull Class<?> cls, @NonNull String name) {
        Class<?> cur = cls;
        while (cur != null && cur != Object.class) {
            try {
                return cur.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
                cur = cur.getSuperclass();
            }
        }
        return null;
    }

    @Nullable
    private static Object getFieldInHierarchy(@NonNull Object obj, @NonNull String name) {
        try {
            Field f = findFieldInHierarchy(obj.getClass(), name);
            if (f == null) return null;
            f.setAccessible(true);
            return f.get(obj);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void setFieldInHierarchy(@NonNull Object obj, @NonNull String name, @Nullable Object value) {
        try {
            Field f = findFieldInHierarchy(obj.getClass(), name);
            if (f == null) return;
            f.setAccessible(true);
            f.set(obj, value);
        } catch (Throwable ignored) {
        }
    }

    @Nullable
    private static Method findMethodInHierarchy(@NonNull Class<?> cls, @NonNull String name, Class<?>... params) {
        Class<?> cur = cls;
        while (cur != null && cur != Object.class) {
            try {
                return cur.getDeclaredMethod(name, params);
            } catch (NoSuchMethodException ignored) {
                cur = cur.getSuperclass();
            }
        }
        return null;
    }
}
