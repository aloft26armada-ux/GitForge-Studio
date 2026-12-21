package com.termux.app.apkbuilder;

import android.os.Build;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.termux.TermuxConstants;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * Universal Turbo Incremental Gradle Engine & Asset-Only Hot-Repackage Accelerator.
 *
 * Accelerates ALL Android build types (Java, Kotlin, Jetpack Compose, XML, WebView, NDK,
 * multi-module) via:
 *  1. Managed Warm Gradle Daemon (--daemon + 5-min idle timeout) with 1-tap Stop Daemon control.
 *  2. Parallel task execution (--parallel, capped --max-workers), Build Cache (--build-cache),
 *     File System Watching (-Dorg.gradle.vfs.watch=true), and Configuration Cache with automatic
 *     safe retry fallback for incompatible third-party plugins.
 *  3. Target-device ABI & API injection on Debug builds only (never Release builds).
 *  4. 1-2 second Asset-Only Hot-Repackage fast-path: skips Gradle completely on Debug APK builds
 *     when only `assets/**` changed, preserving STORED entry alignment, running zipalign + apksigner,
 *     and seamlessly falling back to Turbo Gradle if any non-asset file changed or signing fails.
 */
public final class TurboBuildAccelerator {

    public static final long DEFAULT_DAEMON_IDLE_TIMEOUT_MS = 300_000L; // 5 minutes
    private static final long MAX_HASH_CONTENT_BYTES = 2L * 1024L * 1024L;

    private static final Set<String> SKIP_SCAN_DIRS = new HashSet<>(Arrays.asList(
        ".git", ".gradle", ".idea", "build", "node_modules", ".cxx", ".externalNativeBuild"
    ));

    public static final class TurboConfig {
        public final boolean warmDaemon;
        public final boolean parallelExecution;
        public final boolean configurationCache;
        public final boolean debugDeviceFilter;
        public final boolean assetHotRepackage;
        public final int maxWorkers;

        public TurboConfig(boolean warmDaemon, boolean parallelExecution, boolean configurationCache,
                           boolean debugDeviceFilter, boolean assetHotRepackage, int maxWorkers) {
            this.warmDaemon = warmDaemon;
            this.parallelExecution = parallelExecution;
            this.configurationCache = configurationCache;
            this.debugDeviceFilter = debugDeviceFilter;
            this.assetHotRepackage = assetHotRepackage;
            this.maxWorkers = Math.max(1, Math.min(8, maxWorkers));
        }

        @NonNull
        public static TurboConfig defaults() {
            return new TurboConfig(true, true, true, true, true, resolveOptimalWorkers());
        }

        @NonNull
        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("warm_daemon", warmDaemon);
                o.put("parallel", parallelExecution);
                o.put("configuration_cache", configurationCache);
                o.put("debug_device_filter", debugDeviceFilter);
                o.put("asset_hot_repackage", assetHotRepackage);
                o.put("max_workers", maxWorkers);
            } catch (Exception ignored) {
            }
            return o;
        }

        @NonNull
        public static TurboConfig fromJson(@Nullable JSONObject obj) {
            if (obj == null) return defaults();
            return new TurboConfig(
                obj.optBoolean("warm_daemon", true),
                obj.optBoolean("parallel", true),
                obj.optBoolean("configuration_cache", true),
                obj.optBoolean("debug_device_filter", true),
                obj.optBoolean("asset_hot_repackage", true),
                obj.optInt("max_workers", resolveOptimalWorkers())
            );
        }
    }

    public interface ApkSignerHook {
        boolean alignAndSign(@NonNull File unsignedApk, @NonNull File signedOutApk,
                             @NonNull File projectDir, @NonNull ApkBuildOrchestrator.LogSink logSink) throws Exception;
    }

    public static final class HotRepackageResult {
        public final boolean hit;
        @Nullable public final File artifact;
        @NonNull public final String reason;
        public final long elapsedMs;

        public HotRepackageResult(boolean hit, @Nullable File artifact, @NonNull String reason, long elapsedMs) {
            this.hit = hit;
            this.artifact = artifact;
            this.reason = reason;
            this.elapsedMs = elapsedMs;
        }
    }

    private TurboBuildAccelerator() {
    }

    public static int resolveOptimalWorkers() {
        int cpus = Math.max(2, Runtime.getRuntime().availableProcessors());
        // Cap workers on mobile devices to avoid LMK/OOM thrashing while keeping tasks saturated
        return Math.max(2, Math.min(4, cpus));
    }

    @NonNull
    public static String detectPrimaryDeviceAbi() {
        try {
            if (Build.SUPPORTED_ABIS != null && Build.SUPPORTED_ABIS.length > 0 && Build.SUPPORTED_ABIS[0] != null) {
                String abi = Build.SUPPORTED_ABIS[0].trim();
                if (!abi.isEmpty()) return abi;
            }
        } catch (Throwable ignored) {
        }
        String arch = System.getProperty("os.arch", "aarch64");
        if (arch != null && (arch.contains("aarch64") || arch.contains("arm64"))) return "arm64-v8a";
        if (arch != null && arch.contains("x86_64")) return "x86_64";
        return "arm64-v8a";
    }

    public static int detectTargetDebugDeviceApi() {
        try {
            int sdk = Build.VERSION.SDK_INT;
            if (sdk >= 24) return Math.min(35, sdk);
        } catch (Throwable ignored) {
        }
        return 28;
    }

    /**
     * Assembles Turbo Incremental Gradle arguments suitable for all Android build types.
     * Target-device ABI/API injection is strictly restricted to Debug builds.
     */
    @NonNull
    public static List<String> buildTurboGradleArgs(@NonNull List<String> executablePrefix,
                                                    @NonNull String task,
                                                    @NonNull String buildType,
                                                    @NonNull String outputFormat,
                                                    boolean useOffline,
                                                    @Nullable String termuxAapt2Path,
                                                    @NonNull TurboConfig cfg,
                                                    @Nullable String deviceAbi,
                                                    int deviceApi) {
        List<String> args = new ArrayList<>(executablePrefix);
        args.add(task);

        if (cfg.warmDaemon) {
            args.add("--daemon");
            args.add("-Dorg.gradle.daemon.idletimeout=" + DEFAULT_DAEMON_IDLE_TIMEOUT_MS);
        } else {
            args.add("--no-daemon");
        }

        args.add("--build-cache");
        args.add("--console=plain");

        if (cfg.parallelExecution) {
            args.add("--parallel");
            args.add("--max-workers=" + cfg.maxWorkers);
            args.add("-Dorg.gradle.vfs.watch=true");
        }

        if (cfg.configurationCache) {
            args.add("--configuration-cache");
            args.add("-Dorg.gradle.configuration-cache.parallel=true");
            args.add("-Dorg.gradle.configuration-cache.problems=warn");
        }

        if (useOffline) {
            args.add("--offline");
        }

        // Debug-only ABI filter & explicit non-testOnly guarantee:
        // NEVER pass -Pandroid.injected.build.api because AGP marks IDE API-injected builds
        // as android:testOnly="true", which Android's Package Installer rejects with
        // "App not installed as package appears to be invalid".
        if ("debug".equalsIgnoreCase(buildType) && "apk".equalsIgnoreCase(outputFormat)) {
            args.add("-Pandroid.injected.testOnly=false");
            if (cfg.debugDeviceFilter && deviceAbi != null && !deviceAbi.trim().isEmpty()) {
                args.add("-Pandroid.injected.build.abi=" + deviceAbi.trim());
            }
        }

        if (termuxAapt2Path != null && !termuxAapt2Path.trim().isEmpty()) {
            args.add("-Pandroid.aapt2FromMavenOverride=" + termuxAapt2Path.trim());
        }
        return args;
    }

    /**
     * Removes configuration-cache flags for an automatic safe retry when a project plugin
     * is incompatible with Gradle's configuration cache.
     */
    @NonNull
    public static List<String> stripConfigurationCacheArgs(@NonNull List<String> args) {
        List<String> out = new ArrayList<>();
        for (String a : args) {
            if ("--configuration-cache".equals(a)
                    || a.startsWith("-Dorg.gradle.configuration-cache")) {
                continue;
            }
            out.add(a);
        }
        out.add("--no-configuration-cache");
        return out;
    }

    /**
     * Detects whether a Gradle failure was caused by configuration-cache incompatibility
     * (so the orchestrator can automatically retry cleanly without failing the user's build).
     */
    public static boolean isConfigurationCacheFailure(@Nullable String outputTail) {
        if (outputTail == null || outputTail.isEmpty()) return false;
        String low = outputTail.toLowerCase(Locale.US);
        return low.contains("configuration cache problems found")
            || low.contains("configuration cache entry stored with")
            || low.contains("configuration cache state could not be cached")
            || low.contains("unsupported with configuration cache")
            || low.contains("cannot serialize object of type")
            || low.contains("invocation of 'task.project' at execution time is unsupported")
            || low.contains("could not load the value of field")
            || low.contains("problems were found storing the configuration cache")
            || low.contains("unknown command-line option '--configuration-cache'");
    }

    /**
     * Resolves the exact APK built by AGP 7/8+ via `apk_ide_redirect_file/.../redirect.txt`
     * and `output-metadata.json`. Required when `-Pandroid.injected.build.abi` /
     * `-Pandroid.injected.build.api` are passed, because AGP redirects device-filtered Debug
     * APKs into `app/build/intermediates/apk/debug/` instead of `app/build/outputs/apk/debug/`.
     */
    @Nullable
    public static File resolveAgpRedirectedApk(@NonNull File projectDir, @NonNull String buildType) {
        String variant = "release".equalsIgnoreCase(buildType) ? "release" : "debug";
        String cap = variant.substring(0, 1).toUpperCase(Locale.US) + variant.substring(1);

        String[] redirectCandidates = new String[]{
            "app/build/intermediates/apk_ide_redirect_file/" + variant + "/create" + cap + "ApkListingFileRedirect/redirect.txt",
            "app/build/intermediates/apk_ide_redirect_file/" + variant + "/redirect.txt",
            "build/intermediates/apk_ide_redirect_file/" + variant + "/create" + cap + "ApkListingFileRedirect/redirect.txt",
            "build/intermediates/apk_ide_redirect_file/" + variant + "/redirect.txt"
        };

        for (String rel : redirectCandidates) {
            File rf = new File(projectDir, rel);
            if (!rf.isFile()) continue;
            File resolved = parseRedirectFileToApk(rf);
            if (resolved != null && resolved.isFile() && resolved.length() > 0) {
                return resolved;
            }
        }

        // Direct output-metadata.json probe in both intermediates/apk and outputs/apk
        String[] metaCandidates = new String[]{
            "app/build/intermediates/apk/" + variant + "/output-metadata.json",
            "app/build/outputs/apk/" + variant + "/output-metadata.json",
            "build/intermediates/apk/" + variant + "/output-metadata.json",
            "build/outputs/apk/" + variant + "/output-metadata.json"
        };
        File newestMetaApk = null;
        for (String rel : metaCandidates) {
            File mf = new File(projectDir, rel);
            if (!mf.isFile()) continue;
            File apk = parseOutputMetadataJsonToApk(mf);
            if (apk != null && apk.isFile() && apk.length() > 0) {
                if (newestMetaApk == null || apk.lastModified() > newestMetaApk.lastModified()) {
                    newestMetaApk = apk;
                }
            }
        }
        return newestMetaApk;
    }

    @Nullable
    private static File parseRedirectFileToApk(@NonNull File redirectFile) {
        try {
            String raw = BuildRequirementDetector.readFileQuietly(redirectFile);
            for (String line : raw.split("\\r?\\n")) {
                String t = line.trim();
                if (t.startsWith("listingFile=")) {
                    String targetRel = t.substring("listingFile=".length()).trim();
                    if (targetRel.isEmpty()) continue;
                    File listingFile = new File(targetRel);
                    if (!listingFile.isAbsolute()) {
                        listingFile = new File(redirectFile.getParentFile(), targetRel).getCanonicalFile();
                    }
                    if (listingFile.isFile()) {
                        return parseOutputMetadataJsonToApk(listingFile);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    @Nullable
    private static File parseOutputMetadataJsonToApk(@NonNull File metadataFile) {
        try {
            String raw = BuildRequirementDetector.readFileQuietly(metadataFile);
            if (raw.trim().isEmpty()) return null;
            JSONObject obj = new JSONObject(raw);
            JSONArray elements = obj.optJSONArray("elements");
            if (elements == null || elements.length() == 0) return null;
            File best = null;
            for (int i = 0; i < elements.length(); i++) {
                JSONObject el = elements.optJSONObject(i);
                if (el == null) continue;
                String outName = el.optString("outputFile", "").trim();
                if (outName.isEmpty()) continue;
                File cand = new File(metadataFile.getParentFile(), outName);
                if (cand.isFile() && cand.length() > 0) {
                    if (best == null || cand.lastModified() > best.lastModified()) {
                        best = cand;
                    }
                }
            }
            return best;
        } catch (Throwable ignored) {
            return null;
        }
    }

    @NonNull
    public static String computeGradleScriptsStamp(@NonNull File projectDir) {
        StringBuilder sb = new StringBuilder();
        String[] files = new String[]{
            "build.gradle", "build.gradle.kts", "settings.gradle", "settings.gradle.kts",
            "gradle.properties", "app/build.gradle", "app/build.gradle.kts"
        };
        for (String rel : files) {
            File f = new File(projectDir, rel);
            if (f.isFile()) {
                sb.append(rel).append(':').append(f.length()).append(':').append(f.lastModified()).append('|');
            }
        }
        return sb.toString();
    }

    public static boolean isProjectKnownConfigCacheIncompatible(@NonNull File metaDir,
                                                                @NonNull String projectId,
                                                                @NonNull File projectDir) {
        File f = getCcIncompatFile(metaDir, projectId);
        if (!f.isFile()) return false;
        try {
            JSONObject obj = new JSONObject(BuildRequirementDetector.readFileQuietly(f));
            String savedStamp = obj.optString("gradle_stamp", "");
            return !savedStamp.isEmpty() && savedStamp.equals(computeGradleScriptsStamp(projectDir));
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static void markProjectConfigCacheIncompatible(@NonNull File metaDir,
                                                          @NonNull String projectId,
                                                          @NonNull File projectDir) {
        try {
            if (!metaDir.exists()) {
                //noinspection ResultOfMethodCallIgnored
                metaDir.mkdirs();
            }
            JSONObject obj = new JSONObject()
                .put("project_id", projectId)
                .put("gradle_stamp", computeGradleScriptsStamp(projectDir))
                .put("updated_at", System.currentTimeMillis());
            GlobalResourceCacheManager.writeAtomicText(getCcIncompatFile(metaDir, projectId), obj.toString(2));
        } catch (Throwable ignored) {
        }
    }

    @NonNull
    private static File getCcIncompatFile(@NonNull File metaDir, @NonNull String projectId) {
        String safe = projectId.replaceAll("[^A-Za-z0-9._-]", "_");
        return new File(metaDir, safe + ".no_cc.json");
    }

    public static boolean isGradleDaemonRunning() {
        try {
            File shBin = new File(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH, "sh");
            String shell = shBin.isFile() ? shBin.getAbsolutePath() : "/system/bin/sh";
            ProcessBuilder pb = new ProcessBuilder(shell, "-c", "pgrep -f '[G]radleDaemon' >/dev/null 2>&1 && echo 1 || echo 0");
            pb.redirectErrorStream(true);
            Process p = pb.start();
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String l;
                while ((l = br.readLine()) != null) sb.append(l);
            }
            p.waitFor(4, TimeUnit.SECONDS);
            return sb.toString().trim().contains("1");
        } catch (Throwable ignored) {
            return false;
        }
    }

    @NonNull
    public static JSONObject stopGradleDaemons(@Nullable File projectDir, @NonNull Map<String, String> buildEnv) {
        JSONObject out = new JSONObject();
        try {
            boolean wasRunning = isGradleDaemonRunning();
            File shBin = new File(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH, "sh");
            String shell = shBin.isFile() ? shBin.getAbsolutePath() : "/system/bin/sh";
            String cmd;
            if (projectDir != null && new File(projectDir, "gradlew").isFile()) {
                cmd = "sh ./gradlew --stop >/dev/null 2>&1 || true; pkill -f '[G]radleDaemon' >/dev/null 2>&1 || true";
            } else {
                cmd = "command -v gradle >/dev/null 2>&1 && gradle --stop >/dev/null 2>&1 || true; pkill -f '[G]radleDaemon' >/dev/null 2>&1 || true";
            }
            ProcessBuilder pb = new ProcessBuilder(shell, "-c", cmd);
            if (projectDir != null && projectDir.isDirectory()) pb.directory(projectDir);
            pb.environment().putAll(buildEnv);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            p.waitFor(12, TimeUnit.SECONDS);
            boolean stillRunning = isGradleDaemonRunning();
            out.put("ok", true)
                .put("was_running", wasRunning)
                .put("still_running", stillRunning)
                .put("message", wasRunning ? "Stopped warm Gradle daemon(s) and freed RAM." : "No warm Gradle daemon was running.");
        } catch (Exception e) {
            try { out.put("ok", false).put("error", String.valueOf(e.getMessage())); } catch (Exception ignored) {}
        }
        return out;
    }

    // =========================================================================
    // ASSET-ONLY HOT-REPACKAGE FAST-PATH (1-2 SECOND DEBUG APK UPDATES)
    // =========================================================================

    @Nullable
    public static File resolvePrimaryAssetsDir(@NonNull File projectDir) {
        File appAssets = new File(projectDir, "app/src/main/assets");
        if (appAssets.isDirectory()) return appAssets;
        File rootAssets = new File(projectDir, "src/main/assets");
        if (rootAssets.isDirectory()) return rootAssets;
        return null;
    }

    /**
     * Computes a deterministic SHA-256 fingerprint of all NON-ASSET project files
     * (Java, Kotlin, XML, Gradle scripts, resources, C/C++, manifests, libs).
     * When this fingerprint matches the previous Debug APK snapshot, Gradle can be
     * safely skipped and only `assets/**` needs to be hot-repackaged!
     */
    @NonNull
    public static String computeNonAssetFingerprint(@NonNull File projectDir) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        List<File> files = new ArrayList<>();
        collectProjectFiles(projectDir, projectDir, files, false, 0);
        Collections.sort(files, Comparator.comparing(File::getAbsolutePath));
        String rootPath = projectDir.getCanonicalPath();
        byte[] buf = new byte[16384];
        for (File f : files) {
            String rel = relativeUnixPath(rootPath, f);
            md.update(rel.getBytes(StandardCharsets.UTF_8));
            md.update((byte) 0);
            long len = f.length();
            if (len <= MAX_HASH_CONTENT_BYTES) {
                try (InputStream is = new BufferedInputStream(new FileInputStream(f))) {
                    int n;
                    while ((n = is.read(buf)) > 0) md.update(buf, 0, n);
                }
            } else {
                md.update((len + ":" + f.lastModified()).getBytes(StandardCharsets.UTF_8));
            }
            md.update((byte) '\n');
        }
        return toHex(md.digest());
    }

    /**
     * Computes a deterministic SHA-256 fingerprint of all files under `assets/`.
     */
    @NonNull
    public static String computeAssetsFingerprint(@Nullable File assetsDir) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        if (assetsDir == null || !assetsDir.isDirectory()) {
            return toHex(md.digest());
        }
        List<File> files = new ArrayList<>();
        collectProjectFiles(assetsDir, assetsDir, files, true, 0);
        Collections.sort(files, Comparator.comparing(File::getAbsolutePath));
        String rootPath = assetsDir.getCanonicalPath();
        byte[] buf = new byte[16384];
        for (File f : files) {
            String rel = relativeUnixPath(rootPath, f);
            md.update(rel.getBytes(StandardCharsets.UTF_8));
            md.update((byte) 0);
            long len = f.length();
            if (len <= MAX_HASH_CONTENT_BYTES) {
                try (InputStream is = new BufferedInputStream(new FileInputStream(f))) {
                    int n;
                    while ((n = is.read(buf)) > 0) md.update(buf, 0, n);
                }
            } else {
                md.update((len + ":" + f.lastModified()).getBytes(StandardCharsets.UTF_8));
            }
            md.update((byte) '\n');
        }
        return toHex(md.digest());
    }

    private static void collectProjectFiles(@NonNull File root, @NonNull File dir,
                                            @NonNull List<File> out, boolean includeAssetsOnly, int depth) {
        if (depth > 18) return;
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File k : kids) {
            String name = k.getName();
            if (k.isDirectory()) {
                if (!includeAssetsOnly && SKIP_SCAN_DIRS.contains(name)) continue;
                if (!includeAssetsOnly && isAssetsSubdir(root, k)) continue;
                collectProjectFiles(root, k, out, includeAssetsOnly, depth + 1);
            } else if (k.isFile()) {
                if (!includeAssetsOnly && "local.properties".equals(name)) continue;
                out.add(k);
            }
        }
    }

    private static boolean isAssetsSubdir(@NonNull File root, @NonNull File dir) {
        String rel = dir.getAbsolutePath().substring(root.getAbsolutePath().length()).replace('\\', '/');
        return rel.endsWith("/src/main/assets") || rel.endsWith("/src/debug/assets") || "/src/main/assets".equals(rel);
    }

    @NonNull
    private static String relativeUnixPath(@NonNull String rootCanon, @NonNull File f) throws IOException {
        String p = f.getCanonicalPath();
        if (p.startsWith(rootCanon)) {
            p = p.substring(rootCanon.length());
        }
        p = p.replace('\\', '/');
        while (p.startsWith("/")) p = p.substring(1);
        return p;
    }

    public static void saveHotRepackageSnapshot(@NonNull File metaDir, @NonNull String projectId,
                                                @NonNull File debugApk, @NonNull String nonAssetFp,
                                                @NonNull String assetsFp) {
        try {
            if (!metaDir.exists()) {
                //noinspection ResultOfMethodCallIgnored
                metaDir.mkdirs();
            }
            JSONObject obj = new JSONObject()
                .put("project_id", projectId)
                .put("apk_path", debugApk.getAbsolutePath())
                .put("non_asset_fingerprint", nonAssetFp)
                .put("assets_fingerprint", assetsFp)
                .put("updated_at", System.currentTimeMillis());
            GlobalResourceCacheManager.writeAtomicText(getSnapshotFile(metaDir, projectId), obj.toString(2));
        } catch (Exception ignored) {
        }
    }

    @Nullable
    public static JSONObject loadHotRepackageSnapshot(@NonNull File metaDir, @NonNull String projectId) {
        File f = getSnapshotFile(metaDir, projectId);
        if (!f.isFile()) return null;
        try {
            String raw = BuildRequirementDetector.readFileQuietly(f);
            if (raw.trim().isEmpty()) return null;
            return new JSONObject(raw);
        } catch (Exception ignored) {
            return null;
        }
    }

    @NonNull
    private static File getSnapshotFile(@NonNull File metaDir, @NonNull String projectId) {
        String safe = projectId.replaceAll("[^A-Za-z0-9._-]", "_");
        return new File(metaDir, safe + ".hot.json");
    }

    /**
     * Attempts the 1-2 second Asset-Only Hot-Repackage fast-path for Debug APK builds.
     * Falls back cleanly (`hit = false`) whenever non-asset files changed, no prior Debug APK
     * exists, or signing tools are unavailable.
     */
    @NonNull
    public static HotRepackageResult tryAssetOnlyHotRepackage(@NonNull File metaDir,
                                                              @NonNull String projectId,
                                                              @NonNull File projectDir,
                                                              @NonNull String currentNonAssetFp,
                                                              @NonNull String currentAssetsFp,
                                                              @NonNull File workDir,
                                                              @Nullable ApkSignerHook signerHook,
                                                              @NonNull ApkBuildOrchestrator.LogSink logSink) {
        long t0 = System.currentTimeMillis();
        try {
            JSONObject snap = loadHotRepackageSnapshot(metaDir, projectId);
            if (snap == null) {
                return new HotRepackageResult(false, null, "No prior Debug APK snapshot yet", elapsed(t0));
            }
            String prevNonAssetFp = snap.optString("non_asset_fingerprint", "");
            if (prevNonAssetFp.isEmpty() || !prevNonAssetFp.equals(currentNonAssetFp)) {
                return new HotRepackageResult(false, null, "Code/XML/Gradle files changed — running Turbo Incremental Gradle", elapsed(t0));
            }
            File baseApk = new File(snap.optString("apk_path", ""));
            if (!baseApk.isFile() || baseApk.length() == 0) {
                return new HotRepackageResult(false, null, "Previous Debug APK missing on disk", elapsed(t0));
            }

            File assetsDir = resolvePrimaryAssetsDir(projectDir);
            String prevAssetsFp = snap.optString("assets_fingerprint", "");
            if (prevAssetsFp.equals(currentAssetsFp)) {
                logSink.log("TURBO-HOT", "Zero project file changes detected — reusing verified Debug APK in " + elapsed(t0) + "ms!");
                return new HotRepackageResult(true, baseApk, "Unchanged Debug APK reused instantly", elapsed(t0));
            }
            if (assetsDir == null) {
                return new HotRepackageResult(false, null, "No assets/ directory found for hot-repackage", elapsed(t0));
            }

            if (!workDir.exists()) {
                //noinspection ResultOfMethodCallIgnored
                workDir.mkdirs();
            }
            File unsignedApk = new File(workDir, "hot_unsigned_" + System.currentTimeMillis() + ".apk");
            File signedApk = new File(workDir, "app-debug-hot.apk");
            try {
                logSink.log("TURBO-HOT", "Only assets/** changed! Bypassing Gradle and hot-repackaging Debug APK...");
                int replacedCount = repackageApkAssets(baseApk, assetsDir, unsignedApk);
                logSink.log("TURBO-HOT", "Updated " + replacedCount + " asset file(s) inside APK; running zipalign + debug apksigner...");

                boolean signedOk;
                if (signerHook != null) {
                    signedOk = signerHook.alignAndSign(unsignedApk, signedApk, projectDir, logSink);
                } else {
                    signedOk = alignAndSignDebugApk(unsignedApk, signedApk, projectDir, logSink);
                }
                if (!signedOk || !signedApk.isFile() || signedApk.length() == 0) {
                    return new HotRepackageResult(false, null, "Debug hot-signing unavailable — falling back to Turbo Gradle", elapsed(t0));
                }
                long dt = elapsed(t0);
                logSink.log("TURBO-HOT", "Asset-Only Hot-Repackage finished in " + dt + "ms (Gradle skipped)!");
                return new HotRepackageResult(true, signedApk, "Hot-repackaged " + replacedCount + " assets in " + dt + "ms", dt);
            } finally {
                if (unsignedApk.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    unsignedApk.delete();
                }
            }
        } catch (Throwable t) {
            logSink.log("TURBO-HOT", "Hot-repackage fallback (" + t.getMessage() + ") — running Turbo Incremental Gradle.");
            return new HotRepackageResult(false, null, String.valueOf(t.getMessage()), elapsed(t0));
        }
    }

    /**
     * Rebuilds an APK ZIP replacing all `assets/**` entries with current files from `assetsDir`
     * while preserving `STORED` entries (such as `resources.arsc` and uncompressed `.so` libs)
     * and stripping stale v1 `META-INF/` signature files prior to re-signing.
     */
    public static int repackageApkAssets(@NonNull File baseApk, @NonNull File assetsDir, @NonNull File outUnsignedApk) throws IOException {
        int assetCount = 0;
        byte[] buf = new byte[16384];
        try (ZipFile zf = new ZipFile(baseApk);
             ZipOutputStream zos = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(outUnsignedApk)))) {
            Enumeration<? extends ZipEntry> entries = zf.entries();
            while (entries.hasMoreElements()) {
                ZipEntry e = entries.nextElement();
                String name = e.getName();
                if (name.startsWith("assets/")) continue;
                if (isOldApkSignatureEntry(name)) continue;

                ZipEntry copy = new ZipEntry(name);
                copy.setTime(e.getTime());
                if (e.getMethod() == ZipEntry.STORED) {
                    copy.setMethod(ZipEntry.STORED);
                    copy.setSize(e.getSize());
                    copy.setCompressedSize(e.getSize());
                    copy.setCrc(e.getCrc());
                } else {
                    copy.setMethod(ZipEntry.DEFLATED);
                }
                zos.putNextEntry(copy);
                if (!e.isDirectory()) {
                    try (InputStream is = zf.getInputStream(e)) {
                        int n;
                        while ((n = is.read(buf)) > 0) zos.write(buf, 0, n);
                    }
                }
                zos.closeEntry();
            }

            List<File> assetFiles = new ArrayList<>();
            collectProjectFiles(assetsDir, assetsDir, assetFiles, true, 0);
            Collections.sort(assetFiles, Comparator.comparing(File::getAbsolutePath));
            String assetsRootCanon = assetsDir.getCanonicalPath();
            for (File af : assetFiles) {
                String rel = relativeUnixPath(assetsRootCanon, af);
                if (rel.isEmpty()) continue;
                ZipEntry ae = new ZipEntry("assets/" + rel);
                ae.setTime(af.lastModified());
                // Store already-compressed binary media uncompressed; deflate text/JS/HTML/CSS
                String low = rel.toLowerCase(Locale.US);
                if (low.endsWith(".png") || low.endsWith(".jpg") || low.endsWith(".jpeg")
                        || low.endsWith(".webp") || low.endsWith(".mp3") || low.endsWith(".ogg")
                        || low.endsWith(".mp4") || low.endsWith(".zip") || low.endsWith(".gz")) {
                    ae.setMethod(ZipEntry.STORED);
                    ae.setSize(af.length());
                    ae.setCompressedSize(af.length());
                    ae.setCrc(computeCrc32(af));
                } else {
                    ae.setMethod(ZipEntry.DEFLATED);
                }
                zos.putNextEntry(ae);
                try (InputStream is = new BufferedInputStream(new FileInputStream(af))) {
                    int n;
                    while ((n = is.read(buf)) > 0) zos.write(buf, 0, n);
                }
                zos.closeEntry();
                assetCount++;
            }
        }
        return assetCount;
    }

    private static boolean isOldApkSignatureEntry(@NonNull String name) {
        if (!name.startsWith("META-INF/")) return false;
        String upper = name.toUpperCase(Locale.US);
        return upper.equals("META-INF/MANIFEST.MF")
            || upper.endsWith(".SF")
            || upper.endsWith(".RSA")
            || upper.endsWith(".DSA")
            || upper.endsWith(".EC");
    }

    private static long computeCrc32(@NonNull File f) throws IOException {
        CRC32 crc = new CRC32();
        byte[] buf = new byte[16384];
        try (InputStream is = new BufferedInputStream(new FileInputStream(f))) {
            int n;
            while ((n = is.read(buf)) > 0) crc.update(buf, 0, n);
        }
        return crc.getValue();
    }

    public static boolean alignAndSignDebugApk(@NonNull File unsignedApk, @NonNull File signedOutApk,
                                               @NonNull File projectDir,
                                               @NonNull ApkBuildOrchestrator.LogSink logSink) throws Exception {
        String apksigner = resolveTool("apksigner");
        if (apksigner == null) {
            logSink.log("SIGN", "apksigner not found in Termux or SDK build-tools.");
            return false;
        }
        String zipalign = resolveTool("zipalign");
        if (zipalign == null) {
            logSink.log("SIGN", "zipalign not found — skipping unaligned hot-sign (Android 11+ requires 4-byte aligned resources.arsc).");
            return false;
        }

        // Resolve matching debug keystore:
        // 1. Project's own app/testkey_untrusted.jks (preserves Termux/GitForge in-place upgrade signature!)
        // 2. Standard Android debug keystore ($HOME/.android/debug.keystore, auto-created if absent)
        File ksFile;
        String ksAlias;
        String ksPass;
        File projectTestKey = new File(projectDir, "app/testkey_untrusted.jks");
        if (projectTestKey.isFile()) {
            ksFile = projectTestKey;
            ksAlias = "alias";
            ksPass = "xrj45yWGLbsO7W0v";
        } else {
            ksFile = new File(TermuxConstants.TERMUX_HOME_DIR_PATH, ".android/debug.keystore");
            ksAlias = "androiddebugkey";
            ksPass = "android";
            if (!ksFile.isFile()) {
                File parent = ksFile.getParentFile();
                if (parent != null && !parent.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    parent.mkdirs();
                }
                String keytool = resolveTool("keytool");
                if (keytool == null) return false;
                ProcessBuilder kpb = new ProcessBuilder(
                    keytool, "-genkeypair", "-v", "-storetype", "PKCS12",
                    "-keystore", ksFile.getAbsolutePath(), "-alias", ksAlias,
                    "-keyalg", "RSA", "-keysize", "2048", "-validity", "10000",
                    "-dname", "CN=Android Debug,O=Android,C=US",
                    "-storepass", ksPass, "-keypass", ksPass
                );
                kpb.redirectErrorStream(true);
                Process kp = kpb.start();
                kp.waitFor(30, TimeUnit.SECONDS);
                if (!ksFile.isFile()) return false;
            }
        }

        File alignedTmp = new File(unsignedApk.getParentFile(), "aligned_" + unsignedApk.getName());
        File toSign;
        try {
            // Try 16 KB page alignment (-P 16) first for Android 15+, falling back cleanly to standard -p 4
            ProcessBuilder zpb = new ProcessBuilder(zipalign, "-f", "-p", "-P", "16", "4",
                unsignedApk.getAbsolutePath(), alignedTmp.getAbsolutePath());
            zpb.redirectErrorStream(true);
            Process zp = zpb.start();
            int zrc = zp.waitFor();
            if (zrc != 0 || !alignedTmp.isFile() || alignedTmp.length() == 0) {
                ProcessBuilder zpb2 = new ProcessBuilder(zipalign, "-f", "-p", "4",
                    unsignedApk.getAbsolutePath(), alignedTmp.getAbsolutePath());
                zpb2.redirectErrorStream(true);
                Process zp2 = zpb2.start();
                zrc = zp2.waitFor();
            }
            if (zrc != 0 || !alignedTmp.isFile() || alignedTmp.length() == 0) {
                logSink.log("SIGN", "zipalign failed (exit " + zrc + "); refusing to emit unaligned APK.");
                return false;
            }
            toSign = alignedTmp;

            ProcessBuilder spb = new ProcessBuilder(
                apksigner, "sign",
                "--v1-signing-enabled", "true",
                "--v2-signing-enabled", "true",
                "--v3-signing-enabled", "true",
                "--ks", ksFile.getAbsolutePath(),
                "--ks-key-alias", ksAlias,
                "--ks-pass", "env:GF_DBG_KS_PASS",
                "--key-pass", "env:GF_DBG_KS_PASS",
                "--out", signedOutApk.getAbsolutePath(),
                toSign.getAbsolutePath()
            );
            spb.redirectErrorStream(true);
            spb.environment().put("GF_DBG_KS_PASS", ksPass);
            Process sp = spb.start();
            StringBuilder out = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(sp.getInputStream(), StandardCharsets.UTF_8))) {
                String l;
                while ((l = br.readLine()) != null) out.append(l).append('\n');
            }
            int rc = sp.waitFor();
            if (rc != 0 || !signedOutApk.isFile() || signedOutApk.length() == 0) {
                logSink.log("SIGN", "apksigner sign returned " + rc + ": " + out.toString().trim());
                return false;
            }

            // Verify cryptographic signature immediately so corrupt/invalid APKs never reach Android installer
            ProcessBuilder vpb = new ProcessBuilder(apksigner, "verify", signedOutApk.getAbsolutePath());
            vpb.redirectErrorStream(true);
            Process vp = vpb.start();
            StringBuilder vout = new StringBuilder();
            try (BufferedReader vbr = new BufferedReader(new InputStreamReader(vp.getInputStream(), StandardCharsets.UTF_8))) {
                String l;
                while ((l = vbr.readLine()) != null) vout.append(l).append('\n');
            }
            int vrc = vp.waitFor();
            if (vrc != 0) {
                logSink.log("SIGN", "apksigner verify failed (" + vrc + "): " + vout.toString().trim());
                return false;
            }
            return true;
        } finally {
            if (alignedTmp != null && alignedTmp.exists()) {
                //noinspection ResultOfMethodCallIgnored
                alignedTmp.delete();
            }
        }
    }

    @Nullable
    private static String resolveTool(@NonNull String toolName) {
        String prefix = TermuxConstants.TERMUX_PREFIX_DIR_PATH;
        String javaHome = System.getProperty("java.home", "");
        File[] candidates = new File[]{
            new File(prefix, "bin/" + toolName),
            new File(prefix, "lib/jvm/java-21-openjdk/bin/" + toolName),
            new File(prefix, "lib/jvm/java-17-openjdk/bin/" + toolName),
            new File(javaHome, "bin/" + toolName)
        };
        for (File f : candidates) {
            if (f.isFile() && f.canExecute()) return f.getAbsolutePath();
        }
        // Check cached Android SDK build-tools
        File btRoot = new File(TermuxConstants.TERMUX_HOME_DIR_PATH, "build-cache/android-sdk/build-tools");
        File[] btVers = btRoot.isDirectory() ? btRoot.listFiles() : null;
        if (btVers != null) {
            Arrays.sort(btVers, (a, b) -> b.getName().compareTo(a.getName()));
            for (File v : btVers) {
                File cand = new File(v, toolName);
                if (cand.isFile() && cand.canExecute()) return cand.getAbsolutePath();
            }
        }
        return null;
    }

    private static long elapsed(long startMs) {
        return Math.max(1L, System.currentTimeMillis() - startMs);
    }

    @NonNull
    private static String toHex(@NonNull byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) sb.append(String.format(Locale.US, "%02x", b & 0xff));
        return sb.toString();
    }
}
