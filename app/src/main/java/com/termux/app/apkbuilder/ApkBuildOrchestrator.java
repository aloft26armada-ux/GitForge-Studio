package com.termux.app.apkbuilder;

import android.content.Context;
import android.os.PowerManager;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.termux.TermuxConstants;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * End-to-End Android Build Orchestrator enforcing the complete 18-state Build Pipeline.
 */
public final class ApkBuildOrchestrator {

    public interface GradleCompilerBackend {
        @NonNull
        File compile(@NonNull String buildJobId, @NonNull File projectDir, @NonNull String buildType,
                     @NonNull String outputFormat, @NonNull JSONObject manifest, @NonNull Map<String, String> buildEnv,
                     boolean useOfflineFlag, @NonNull AtomicBoolean cancelFlag, @NonNull LogSink logSink) throws Exception;
    }

    public interface LogSink {
        void log(@NonNull String level, @NonNull String line);
    }

    public static final class ActiveJobControl {
        public final String buildJobId;
        public final String projectId;
        public final String projectName;
        public final String buildType;
        public final String outputFormat;
        public final long startedAtMs;
        public final AtomicBoolean cancelFlag = new AtomicBoolean(false);
        public volatile BuildPipelineState currentState = BuildPipelineState.CREATED;
        public volatile String lastDetail = "Starting background build...";
        public volatile int lastProgress = 5;
        public volatile Process activeProcess;
        public volatile Future<?> future;

        ActiveJobControl(@NonNull String buildJobId, @NonNull String projectId,
                         @NonNull String projectName, @NonNull String buildType, @NonNull String outputFormat) {
            this.buildJobId = buildJobId;
            this.projectId = projectId;
            this.projectName = projectName;
            this.buildType = buildType;
            this.outputFormat = outputFormat;
            this.startedAtMs = System.currentTimeMillis();
        }

        @NonNull
        public JSONObject toSnapshotJson() {
            JSONObject obj = new JSONObject();
            try {
                BuildPipelineState st = currentState;
                obj.put("build_job_id", buildJobId);
                obj.put("project_id", projectId);
                obj.put("project_name", projectName);
                obj.put("build_type", buildType);
                obj.put("output_format", outputFormat);
                obj.put("state", st.name());
                obj.put("label", st.getDisplayLabel());
                obj.put("detail", lastDetail != null ? lastDetail : st.getDisplayLabel());
                obj.put("progress", lastProgress);
                obj.put("started_at", startedAtMs);
                obj.put("elapsed_ms", Math.max(0L, System.currentTimeMillis() - startedAtMs));
                obj.put("is_running", !st.isTerminal());
            } catch (Exception ignored) {
            }
            return obj;
        }
    }

    private static volatile ApkBuildOrchestrator sInstance;
    private static final ConcurrentHashMap<String, Process> ACTIVE_GRADLE_PROCESSES = new ConcurrentHashMap<>();

    private final Context mContext;
    private final ApkBuilderDatabaseHelper mDb;
    private final GlobalResourceCacheManager mCache;
    private final ResourceDownloaderAndProvisioner mProvisioner;
    private final ApkSigningAndAnalyzerManager mSigningAndAnalyzer;
    private final GradleCompilerBackend mCompilerBackend;
    private final File mLogsDir;

    private static ThreadFactory createNonDaemonFactory(@NonNull String prefix) {
        AtomicInteger seq = new AtomicInteger(1);
        return r -> {
            Thread t = new Thread(r, prefix + "-" + seq.getAndIncrement());
            t.setDaemon(false);
            return t;
        };
    }

    private final ExecutorService mPrepExecutor = Executors.newCachedThreadPool(createNonDaemonFactory("ApkBuilder-Prep"));
    private final ExecutorService mCompileQueue = Executors.newSingleThreadExecutor(createNonDaemonFactory("ApkBuilder-Compile"));
    private final ConcurrentHashMap<String, ActiveJobControl> mActiveJobs = new ConcurrentHashMap<>();

    private volatile long mBuildTimeoutSeconds = 1800L;
    private volatile boolean mPreferOfflineWhenCached = true;
    private volatile boolean mTurboWarmDaemon = true;
    private volatile boolean mTurboParallel = true;
    private volatile boolean mTurboConfigCache = true;
    private volatile boolean mTurboDebugDeviceFilter = true;
    private volatile boolean mTurboAssetHotRepackage = true;

    public static ApkBuildOrchestrator getInstance(@NonNull Context context) {
        if (sInstance == null) {
            synchronized (ApkBuildOrchestrator.class) {
                if (sInstance == null) {
                    Context appCtx = context.getApplicationContext();
                    ApkBuilderDatabaseHelper db = ApkBuilderDatabaseHelper.getInstance(appCtx);
                    GlobalResourceCacheManager cache = GlobalResourceCacheManager.getInstance(appCtx);
                    ResourceDownloaderAndProvisioner prov = new ResourceDownloaderAndProvisioner(db, cache);
                    ApkSigningAndAnalyzerManager sign = new ApkSigningAndAnalyzerManager(appCtx);
                    sInstance = new ApkBuildOrchestrator(appCtx, db, cache, prov, sign, new RealTermuxGradleCompiler());
                }
            }
        }
        return sInstance;
    }

    public ApkBuildOrchestrator(@NonNull Context context, @NonNull ApkBuilderDatabaseHelper db,
                                @NonNull GlobalResourceCacheManager cache, @NonNull ResourceDownloaderAndProvisioner provisioner,
                                @NonNull ApkSigningAndAnalyzerManager signingAndAnalyzer, @NonNull GradleCompilerBackend compilerBackend) {
        this.mContext = context.getApplicationContext();
        this.mDb = db;
        this.mCache = cache;
        this.mProvisioner = provisioner;
        this.mSigningAndAnalyzer = signingAndAnalyzer;
        this.mCompilerBackend = compilerBackend;
        this.mLogsDir = new File(context.getFilesDir(), "apkbuilder_logs");
        if (!mLogsDir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            mLogsDir.mkdirs();
        }
    }

    public long getBuildTimeoutSeconds() { return mBuildTimeoutSeconds; }
    public void setBuildTimeoutSeconds(long seconds) { this.mBuildTimeoutSeconds = Math.max(60L, seconds); }
    public void setPreferOfflineWhenCached(boolean prefer) { this.mPreferOfflineWhenCached = prefer; }
    public boolean isPreferOfflineWhenCached() { return mPreferOfflineWhenCached; }
    public void setTurboWarmDaemon(boolean enabled) { this.mTurboWarmDaemon = enabled; }
    public boolean isTurboWarmDaemon() { return mTurboWarmDaemon; }
    public void setTurboParallel(boolean enabled) { this.mTurboParallel = enabled; }
    public boolean isTurboParallel() { return mTurboParallel; }
    public void setTurboConfigCache(boolean enabled) { this.mTurboConfigCache = enabled; }
    public boolean isTurboConfigCache() { return mTurboConfigCache; }
    public void setTurboDebugDeviceFilter(boolean enabled) { this.mTurboDebugDeviceFilter = enabled; }
    public boolean isTurboDebugDeviceFilter() { return mTurboDebugDeviceFilter; }
    public void setTurboAssetHotRepackage(boolean enabled) { this.mTurboAssetHotRepackage = enabled; }
    public boolean isTurboAssetHotRepackage() { return mTurboAssetHotRepackage; }

    @NonNull
    public TurboBuildAccelerator.TurboConfig getTurboConfig() {
        return new TurboBuildAccelerator.TurboConfig(
            mTurboWarmDaemon, mTurboParallel, mTurboConfigCache,
            mTurboDebugDeviceFilter, mTurboAssetHotRepackage,
            TurboBuildAccelerator.resolveOptimalWorkers());
    }

    @NonNull
    public JSONObject stopGradleDaemons(@Nullable File projectDir) {
        return TurboBuildAccelerator.stopGradleDaemons(projectDir, buildSharedCacheEnvironment(new JSONObject()));
    }

    @NonNull
    public JSONObject startBuildAsync(@NonNull String ownerId, @NonNull String projectId,
                                      @NonNull String buildType, @NonNull String outputFormat) throws Exception {
        return startBuildAsync(ownerId, projectId, buildType, outputFormat, null);
    }

    @NonNull
    public JSONObject startBuildAsync(@NonNull String ownerId, @NonNull String projectId,
                                      @NonNull String buildType, @NonNull String outputFormat,
                                      @Nullable JSONObject buildOptions) throws Exception {
        JSONObject project = mDb.getProject(projectId, ownerId);
        if (project == null) throw new IllegalArgumentException("Project not found: " + projectId);

        String cleanBuildType = "release".equalsIgnoreCase(buildType) ? "release" : "debug";
        String cleanFormat = "aab".equalsIgnoreCase(outputFormat) ? "aab" : "apk";
        String jobId = "bld_" + UUID.randomUUID().toString().substring(0, 12);
        File logFile = new File(mLogsDir, jobId + ".log");

        mDb.createBuildJob(jobId, projectId, ownerId, cleanBuildType, cleanFormat, logFile.getAbsolutePath());
        String projName = project.optString("name", projectId);
        ActiveJobControl ctrl = new ActiveJobControl(jobId, projectId, projName, cleanBuildType, cleanFormat);
        mActiveJobs.put(jobId, ctrl);

        ApkBuildForegroundService.notifyBuildStarted(mContext, jobId, projName);
        ctrl.future = mPrepExecutor.submit(() -> runFullBuildPipeline(ownerId, project, ctrl, cleanBuildType, cleanFormat, logFile, buildOptions));

        JSONObject resp = new JSONObject();
        resp.put("ok", true);
        resp.put("build_job_id", jobId);
        resp.put("project_id", projectId);
        resp.put("status", BuildPipelineState.CREATED.name());
        return resp;
    }

    @NonNull
    public JSONObject runBuildSynchronously(@NonNull String ownerId, @NonNull String projectId,
                                            @NonNull String buildType, @NonNull String outputFormat) throws Exception {
        return runBuildSynchronously(ownerId, projectId, buildType, outputFormat, null);
    }

    @NonNull
    public JSONObject runBuildSynchronously(@NonNull String ownerId, @NonNull String projectId,
                                            @NonNull String buildType, @NonNull String outputFormat,
                                            @Nullable JSONObject buildOptions) throws Exception {
        JSONObject project = mDb.getProject(projectId, ownerId);
        if (project == null) throw new IllegalArgumentException("Project not found: " + projectId);

        String cleanBuildType = "release".equalsIgnoreCase(buildType) ? "release" : "debug";
        String cleanFormat = "aab".equalsIgnoreCase(outputFormat) ? "aab" : "apk";
        String jobId = "bld_" + UUID.randomUUID().toString().substring(0, 12);
        File logFile = new File(mLogsDir, jobId + ".log");

        mDb.createBuildJob(jobId, projectId, ownerId, cleanBuildType, cleanFormat, logFile.getAbsolutePath());
        ActiveJobControl ctrl = new ActiveJobControl(jobId, projectId, project.optString("name", projectId), cleanBuildType, cleanFormat);
        mActiveJobs.put(jobId, ctrl);
        runFullBuildPipeline(ownerId, project, ctrl, cleanBuildType, cleanFormat, logFile, buildOptions);
        JSONObject job = mDb.getBuildJob(jobId);
        return job != null ? job : new JSONObject().put("id", jobId).put("status", ctrl.currentState.name());
    }

    public boolean hasActiveBuilds() {
        for (ActiveJobControl ctrl : mActiveJobs.values()) {
            if (!ctrl.currentState.isTerminal()) return true;
        }
        return false;
    }

    @NonNull
    public List<JSONObject> getActiveBuildSnapshots() {
        List<JSONObject> out = new ArrayList<>();
        for (ActiveJobControl ctrl : mActiveJobs.values()) {
            if (!ctrl.currentState.isTerminal()) {
                out.add(ctrl.toSnapshotJson());
            }
        }
        Collections.sort(out, (a, b) -> Long.compare(b.optLong("started_at", 0L), a.optLong("started_at", 0L)));
        return out;
    }

    @NonNull
    public Set<String> getActiveBuildJobIds() {
        Set<String> ids = new HashSet<>();
        for (Map.Entry<String, ActiveJobControl> e : mActiveJobs.entrySet()) {
            ActiveJobControl ctrl = e.getValue();
            if (ctrl != null && !ctrl.currentState.isTerminal()) {
                ids.add(e.getKey());
            }
        }
        return ids;
    }

    public boolean deleteBuildLogFile(@Nullable String logPath) {
        if (logPath == null || logPath.trim().isEmpty()) return false;
        try {
            File f = new File(logPath);
            if (!f.exists()) return false;
            String logsCanon = mLogsDir.getCanonicalPath();
            String fileCanon = f.getCanonicalPath();
            if (fileCanon.startsWith(logsCanon + File.separator)) {
                return f.delete();
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    @NonNull
    public JSONObject clearAllBuildHistoryAndArtifacts(@NonNull String ownerId,
                                                       @NonNull ApkSigningAndAnalyzerManager signingManager) throws Exception {
        Set<String> activeIds = getActiveBuildJobIds();
        JSONObject artRes = signingManager.purgeAllArtifactsForOwner(ownerId, activeIds);
        int deletedArtifacts = artRes.optInt("deleted_artifacts", 0);
        long freedBytes = artRes.optLong("freed_bytes", 0L);

        List<JSONObject> jobs = mDb.listBuildJobs(null, ownerId, 10000);
        int deletedBuilds = 0;
        int deletedLogs = 0;
        int skippedActive = 0;

        for (JSONObject job : jobs) {
            String jobId = job.optString("id", "");
            if (jobId.isEmpty()) continue;
            if (activeIds.contains(jobId)) {
                skippedActive++;
                continue;
            }
            String logPath = job.optString("log_path", "");
            if (!logPath.isEmpty()) {
                File lf = new File(logPath);
                long logSize = lf.isFile() ? lf.length() : 0L;
                if (deleteBuildLogFile(logPath)) {
                    deletedLogs++;
                    freedBytes += logSize;
                }
            }
            if (mDb.deleteBuildJob(jobId, ownerId)) {
                deletedBuilds++;
                mActiveJobs.remove(jobId);
            }
        }

        return new JSONObject()
            .put("ok", true)
            .put("deleted_builds", deletedBuilds)
            .put("deleted_artifacts", deletedArtifacts)
            .put("deleted_logs", deletedLogs)
            .put("skipped_active_builds", skippedActive)
            .put("freed_bytes", freedBytes);
    }

    public boolean cancelBuild(@NonNull String buildJobId) {
        ActiveJobControl ctrl = mActiveJobs.get(buildJobId);
        if (ctrl == null) return false;
        ctrl.cancelFlag.set(true);
        Process liveProc = ACTIVE_GRADLE_PROCESSES.remove(buildJobId);
        if (liveProc != null) {
            try { liveProc.destroyForcibly(); } catch (Exception ignored) {}
        }
        if (ctrl.activeProcess != null) {
            try { ctrl.activeProcess.destroyForcibly(); } catch (Exception ignored) {}
        }
        if (ctrl.future != null) ctrl.future.cancel(true);
        if (!ctrl.currentState.isTerminal()) {
            transitionState(ctrl, BuildPipelineState.CANCELLED, "CANCELLED", "Cancelled by user");
        }
        return true;
    }

    @NonNull
    public String readBuildLog(@NonNull String buildJobId) {
        JSONObject job = mDb.getBuildJob(buildJobId);
        if (job == null) return "";
        String path = job.optString("log_path", "");
        if (path.isEmpty()) return "";
        return readFullLogEndToEnd(new File(path));
    }

    /**
     * Reads the complete build log end-to-end (up to 4 MB). If a log ever exceeds 4 MB,
     * preserves the start AND the complete tail so the final failure / What went wrong block
     * is never truncated.
     */
    @NonNull
    public static String readFullLogEndToEnd(@NonNull File logFile) {
        if (!logFile.isFile()) return "";
        final long maxTotalBytes = 4L * 1024L * 1024L;
        final int headKeep = 512 * 1024;
        final int tailKeep = 3 * 1024 * 1024;
        long len = logFile.length();
        try (FileInputStream fis = new FileInputStream(logFile)) {
            if (len <= maxTotalBytes) {
                byte[] buf = new byte[(int) len];
                int off = 0;
                while (off < buf.length) {
                    int r = fis.read(buf, off, buf.length - off);
                    if (r <= 0) break;
                    off += r;
                }
                return new String(buf, 0, off, StandardCharsets.UTF_8);
            }
            byte[] head = new byte[headKeep];
            int hOff = 0;
            while (hOff < headKeep) {
                int r = fis.read(head, hOff, headKeep - hOff);
                if (r <= 0) break;
                hOff += r;
            }
            long skipBytes = len - headKeep - tailKeep;
            if (skipBytes > 0) {
                long skipped = 0;
                while (skipped < skipBytes) {
                    long s = fis.skip(skipBytes - skipped);
                    if (s <= 0) break;
                    skipped += s;
                }
            }
            byte[] tail = new byte[tailKeep];
            int tOff = 0;
            while (tOff < tailKeep) {
                int r = fis.read(tail, tOff, tailKeep - tOff);
                if (r <= 0) break;
                tOff += r;
            }
            return new String(head, 0, hOff, StandardCharsets.UTF_8)
                + "\n... [middle " + (skipBytes / 1024) + " KB omitted; showing full start & end] ...\n"
                + new String(tail, 0, tOff, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * Extracts the complete "What went wrong" diagnostic block from a build log:
     * failed tasks, compiler/AAPT/linker errors, FAILURE header, * Where:, full * What went wrong:,
     * * Exception is:, [ERROR] lines, and BUILD FAILED summary.
     */
    @NonNull
    public static String extractWhatWentWrong(@Nullable String fullLog, @Nullable String errorSummary) {
        StringBuilder out = new StringBuilder();
        String raw = fullLog != null ? fullLog : "";
        String[] lines = raw.split("\\r?\\n");

        List<String> compilerAndTaskErrors = new ArrayList<>();
        int failureStartIdx = -1;
        for (int i = 0; i < lines.length; i++) {
            String ln = lines[i];
            String stripped = ln.replaceFirst("^\\[[A-Z0-9:_-]+\\]\\s*", "");
            if (stripped.startsWith("FAILURE: Build failed with an exception")
                    || stripped.startsWith("* What went wrong:")
                    || stripped.startsWith("* Where:")) {
                if (failureStartIdx < 0) failureStartIdx = i;
            }
        }

        int scanEnd = failureStartIdx >= 0 ? failureStartIdx : lines.length;
        for (int i = 0; i < scanEnd; i++) {
            String ln = lines[i];
            String stripped = ln.replaceFirst("^\\[[A-Z0-9:_-]+\\]\\s*", "");
            String low = stripped.toLowerCase(Locale.US);
            boolean isFailedTask = stripped.startsWith("> Task ") && stripped.endsWith("FAILED");
            boolean isCompilerErr = stripped.startsWith("e: ")
                || stripped.matches("^/.+\\.(?:java|kt|c|cpp|h|hpp|xml):\\d+.*(?:error:|ERROR:|fatal error:).*")
                || low.contains("cannot link executable")
                || low.contains("syntax error:")
                || stripped.startsWith("ERROR:")
                || ln.startsWith("[ERROR]")
                || ln.startsWith("[COMPAT:ERROR]");
            if (isFailedTask || isCompilerErr) {
                compilerAndTaskErrors.add(ln);
                if (isCompilerErr && !isFailedTask) {
                    for (int k = 1; k <= 3 && (i + k) < scanEnd; k++) {
                        String nextLn = lines[i + k];
                        String nextStripped = nextLn.replaceFirst("^\\[[A-Z0-9:_-]+\\]\\s*", "");
                        if (nextStripped.trim().isEmpty() || nextStripped.startsWith("> Task ") || nextStripped.startsWith("FAILURE:")) {
                            break;
                        }
                        if (nextStripped.contains("^") || nextStripped.startsWith("  ") || nextStripped.startsWith("\t")
                                || nextStripped.startsWith("symbol:") || nextStripped.startsWith("location:")) {
                            compilerAndTaskErrors.add(nextLn);
                            i++;
                        } else {
                            break;
                        }
                    }
                }
            }
        }

        if (!compilerAndTaskErrors.isEmpty()) {
            for (String el : compilerAndTaskErrors) {
                out.append(el).append('\n');
            }
        }

        if (failureStartIdx >= 0) {
            if (out.length() > 0) out.append('\n');
            for (int i = failureStartIdx; i < lines.length; i++) {
                out.append(lines[i]).append('\n');
            }
        } else {
            for (String ln : lines) {
                if (ln.startsWith("[ERROR]") || ln.contains("FAILED") || ln.contains("Exception:")) {
                    if (out.indexOf(ln) < 0) out.append(ln).append('\n');
                }
            }
        }

        String summary = errorSummary != null ? errorSummary.trim() : "";
        if (!summary.isEmpty() && out.indexOf(summary) < 0) {
            if (out.length() > 0) out.append('\n');
            out.append("[ERROR] ").append(summary).append('\n');
        }
        return out.toString().trim();
    }

    private void runFullBuildPipeline(@NonNull String ownerId, @NonNull JSONObject project,
                                      @NonNull ActiveJobControl ctrl, @NonNull String buildType,
                                      @NonNull String outputFormat, @NonNull File logFile,
                                      @Nullable JSONObject buildOptions) {
        List<String> leasedIds = Collections.emptyList();
        PowerManager.WakeLock pipelineWakeLock = acquirePipelineWakeLock();
        final long[] lastNotifUpdateMs = new long[]{0L};
        final int[] gradleTasksSeen = new int[]{0};
        try (PrintWriter logWriter = new PrintWriter(new FileWriter(logFile, true))) {
            LogSink sink = (level, line) -> {
                synchronized (logWriter) {
                    logWriter.println("[" + level + "] " + line);
                    logWriter.flush();
                }
                BuildEventBus.publishBuildLog(ctrl.buildJobId, level, line);
                maybeReportLiveCompileProgress(ctrl, level, line, lastNotifUpdateMs, gradleTasksSeen);
            };

            File projectDir = new File(project.optString("source_location"));
            if (!projectDir.isDirectory()) {
                throw new IOException("Project source directory does not exist: " + projectDir.getAbsolutePath());
            }

            checkCancelled(ctrl);
            transitionState(ctrl, BuildPipelineState.ANALYZING_REQUIREMENTS, "ANALYZING",
                "Inspecting Gradle, AGP, JDK, Android SDK, native tools, and project dependencies");
            sink.log("PIPELINE", "Analyzing project: " + project.optString("name") + " (GitForge Engine: fix90)");

            checkCancelled(ctrl);
            transitionState(ctrl, BuildPipelineState.GENERATING_MANIFEST, "GENERATING_MANIFEST",
                "Building reproducible Build Requirements Manifest");
            JSONObject manifest = BuildRequirementDetector.analyzeProject(
                ctrl.projectId, projectDir, buildType, outputFormat, mCache);

            String manifestId = manifest.optString("manifest_id", "mf_" + ctrl.buildJobId);
            GlobalResourceCacheManager.writeAtomicText(
                new File(mCache.getCacheRoot(), "manifests/" + manifestId + ".json"), manifest.toString(2));
            sink.log("MANIFEST", "Generated " + manifestId
                + " | JDK=" + manifest.optJSONObject("java").optString("required_version")
                + " | Gradle=" + manifest.optJSONObject("gradle").optString("required_version")
                + " | AGP=" + manifest.optJSONObject("android_gradle_plugin").optString("required_version")
                + " | SDK=" + manifest.optJSONObject("android_sdk").optInt("compile_sdk"));

            JSONArray compat = manifest.optJSONArray("compatibility_issues");
            if (compat != null) {
                for (int i = 0; i < compat.length(); i++) {
                    JSONObject issue = compat.optJSONObject(i);
                    if (issue == null) continue;
                    sink.log("COMPAT:" + issue.optString("severity"), issue.optString("message"));
                    if ("ERROR".equals(issue.optString("severity"))) {
                        throw new IllegalStateException("Compatibility check failed: " + issue.optString("message"));
                    }
                }
            }

            checkCancelled(ctrl);
            transitionState(ctrl, BuildPipelineState.CHECKING_GLOBAL_CACHE, "CHECKING_CACHE",
                "Matching project requirements against global persistent build cache");

            ResourceDownloaderAndProvisioner.PreparationResult prep = mProvisioner.prepareForBuild(
                ctrl.buildJobId, ctrl.projectId, manifest, ctrl.cancelFlag,
                (nextState, detail) -> {
                    sink.log("PREP", nextState.name() + ": " + detail);
                    transitionState(ctrl, nextState, nextState.name(), detail);
                }
            );
            leasedIds = prep.leasedCacheIds;

            boolean useOffline = prep.offlineCompatible && mPreferOfflineWhenCached;
            manifest.put("ready_to_build", prep.readyToBuild);
            manifest.put("download_required", prep.cacheMisses > 0);
            manifest.put("offline_mode_used", useOffline);

            // Attach resolved build script execution config (explicit request overrides saved trusted config)
            JSONObject savedScriptCfg = BuildScriptManager.loadConfig(projectDir);
            String reqMode = buildOptions != null && buildOptions.has("build_mode")
                ? BuildScriptManager.normalizeMode(buildOptions.optString("build_mode", "gradle"))
                : BuildScriptManager.normalizeMode(savedScriptCfg.optString("mode", "gradle"));
            String reqScript = buildOptions != null && !buildOptions.optString("script_path", "").trim().isEmpty()
                ? buildOptions.optString("script_path", "").trim()
                : savedScriptCfg.optString("selected_script", "").trim();
            String reqArgs = buildOptions != null && buildOptions.has("script_args")
                ? buildOptions.optString("script_args", "").trim()
                : savedScriptCfg.optString("script_args", "").trim();
            manifest.put("build_execution", new JSONObject()
                .put("mode", reqMode)
                .put("script_path", reqScript)
                .put("script_args", reqArgs));
            final File turboMetaDir = new File(mLogsDir, "hot_repackage_meta");
            TurboBuildAccelerator.TurboConfig baseTurbo = getTurboConfig();
            boolean skipCcForProject = baseTurbo.configurationCache
                && TurboBuildAccelerator.isProjectKnownConfigCacheIncompatible(turboMetaDir, ctrl.projectId, projectDir);
            TurboBuildAccelerator.TurboConfig turboCfg = skipCcForProject
                ? new TurboBuildAccelerator.TurboConfig(baseTurbo.warmDaemon, baseTurbo.parallelExecution, false,
                    baseTurbo.debugDeviceFilter, baseTurbo.assetHotRepackage, baseTurbo.maxWorkers)
                : baseTurbo;
            if (skipCcForProject) {
                sink.log("TURBO", "Remembered configuration-cache incompatibility for this project — launching directly with --no-configuration-cache.");
            }
            manifest.put("turbo_config", turboCfg.toJson());
            manifest.put("turbo_meta_dir", turboMetaDir.getAbsolutePath());
            manifest.put("turbo_project_id", ctrl.projectId);
            mDb.updateBuildJobManifest(ctrl.buildJobId, manifestId, manifest.toString(),
                prep.cacheHits, prep.cacheMisses, useOffline);

            if (!prep.readyToBuild || ctrl.currentState != BuildPipelineState.READY_TO_BUILD) {
                throw new IllegalStateException("Pre-build resource preparation failed — compilation aborted before starting: " + prep.errorSummary);
            }

            sink.log("READY", "BUILD ENVIRONMENT READY | Reused=" + prep.cacheHits + ", Newly cached=" + prep.cacheMisses + ", Offline=" + useOffline);

            checkCancelled(ctrl);
            transitionState(ctrl, BuildPipelineState.QUEUED, "READY", "Queued on dedicated build worker");

            final boolean eligibleForHotRepackage = turboCfg.assetHotRepackage
                && "debug".equals(buildType)
                && "apk".equals(outputFormat)
                && "gradle".equals(reqMode);
            final File hotMetaDir = new File(mLogsDir, "hot_repackage_meta");
            final String[] computedFps = new String[]{"", ""};

            Future<File> compileFuture = mCompileQueue.submit(() -> {
                checkCancelled(ctrl);
                JSONObject execObj = manifest.optJSONObject("build_execution");
                String execMode = execObj != null ? execObj.optString("mode", "gradle") : "gradle";
                String execScript = execObj != null ? execObj.optString("script_path", "") : "";

                // Tier 1 Fast-Path: 1-2 second Asset-Only Hot-Repackage for Debug APKs
                if (eligibleForHotRepackage) {
                    try {
                        computedFps[0] = TurboBuildAccelerator.computeNonAssetFingerprint(projectDir);
                        computedFps[1] = TurboBuildAccelerator.computeAssetsFingerprint(
                            TurboBuildAccelerator.resolvePrimaryAssetsDir(projectDir));
                        File hotWorkDir = new File(mLogsDir, "hot_work_" + ctrl.buildJobId);
                        TurboBuildAccelerator.HotRepackageResult hotRes =
                            TurboBuildAccelerator.tryAssetOnlyHotRepackage(
                                hotMetaDir, ctrl.projectId, projectDir,
                                computedFps[0], computedFps[1], hotWorkDir, null, sink);
                        if (hotRes.hit && hotRes.artifact != null && hotRes.artifact.isFile()) {
                            transitionState(ctrl, BuildPipelineState.COMPILING, "READY",
                                "⚡ Turbo Asset Hot-Repackage (" + hotRes.elapsedMs + "ms, Gradle skipped)");
                            return hotRes.artifact;
                        }
                    } catch (Throwable hotErr) {
                        sink.log("TURBO-HOT", "Skipping hot-repackage check: " + hotErr.getMessage());
                    }
                }

                String compileMsg = "script".equals(execMode) && !execScript.isEmpty()
                    ? ("Executing project build script: " + execScript)
                    : ("prebuild_gradle".equals(execMode) && !execScript.isEmpty()
                        ? ("Running pre-build script " + execScript + " + Turbo Gradle " + buildType)
                        : ("⚡ Turbo Incremental Gradle " + buildType + " " + outputFormat.toUpperCase(Locale.US)
                            + (turboCfg.warmDaemon ? " (Warm Daemon)" : "")));
                transitionState(ctrl, BuildPipelineState.COMPILING, "READY", compileMsg);
                return mCompilerBackend.compile(
                    ctrl.buildJobId, projectDir, buildType, outputFormat, manifest,
                    buildSharedCacheEnvironment(manifest), useOffline, ctrl.cancelFlag, sink);
            });

            File compiledArtifact = compileFuture.get(mBuildTimeoutSeconds, TimeUnit.SECONDS);

            checkCancelled(ctrl);
            transitionState(ctrl, BuildPipelineState.PACKAGING, "READY", "Packaging build output");
            if (!compiledArtifact.isFile() || compiledArtifact.length() == 0) {
                throw new IOException("Compilation completed but no valid artifact was produced");
            }

            File outDir = new File(mSigningAndAnalyzer.getArtifactsRoot(), ownerId + "/" + ctrl.projectId + "/" + ctrl.buildJobId);
            if (!outDir.exists()) {
                //noinspection ResultOfMethodCallIgnored
                outDir.mkdirs();
            }
            long buildCompletedMs = System.currentTimeMillis();
            String timestampedName = buildTimestampedArtifactName(compiledArtifact.getName(), outputFormat, buildCompletedMs);
            File finalArtifact = new File(outDir, timestampedName);
            copyFile(compiledArtifact, finalArtifact);

            if ("release".equals(buildType)) {
                checkCancelled(ctrl);
                transitionState(ctrl, BuildPipelineState.SIGNING, "READY",
                    "Signing release " + outputFormat.toUpperCase(Locale.US) + " using isolated project keystore");
                finalArtifact = mSigningAndAnalyzer.signReleaseArtifact(ownerId, ctrl.projectId, finalArtifact, outputFormat);
                sink.log("SIGN", "Signed release artifact: " + finalArtifact.getName());
            }

            checkCancelled(ctrl);
            transitionState(ctrl, BuildPipelineState.VERIFYING_ARTIFACT, "READY",
                "Inspecting APK/AAB structure, manifest, permissions, certificate, and SHA-256");
            JSONObject artifactMeta = mSigningAndAnalyzer.analyzeArtifact(finalArtifact, outputFormat);
            if (!artifactMeta.optBoolean("verified_structure", false)) {
                throw new IOException("Artifact verification failed: missing AndroidManifest.xml inside " + finalArtifact.getName());
            }

            // Guarantee Debug APKs are always aligned & v1/v2/v3 signed (prevents "package appears to be invalid")
            if ("debug".equals(buildType) && "apk".equals(outputFormat) && !artifactMeta.optBoolean("is_signed", false)) {
                sink.log("SIGN", "Debug APK appears unsigned — auto-aligning & signing with v1/v2/v3 debug certificate...");
                File autoSigned = new File(outDir, finalArtifact.getName().replace(".apk", "-signed.apk"));
                try {
                    if (TurboBuildAccelerator.alignAndSignDebugApk(finalArtifact, autoSigned, projectDir, sink)) {
                        //noinspection ResultOfMethodCallIgnored
                        finalArtifact.delete();
                        if (autoSigned.renameTo(finalArtifact)) {
                            artifactMeta = mSigningAndAnalyzer.analyzeArtifact(finalArtifact, outputFormat);
                            sink.log("SIGN", "Auto-signed & verified Debug APK cleanly.");
                        } else {
                            finalArtifact = autoSigned;
                            artifactMeta = mSigningAndAnalyzer.analyzeArtifact(finalArtifact, outputFormat);
                        }
                    }
                } catch (Exception signEx) {
                    sink.log("SIGN", "Auto debug-sign warning: " + signEx.getMessage());
                }
            }
            if (artifactMeta.optBoolean("is_test_only", false)) {
                sink.log("WARN", "WARNING: Built APK contains android:testOnly=\"true\" (likely hardcoded in project AndroidManifest.xml). Android Package Installer will reject testOnly APKs.");
            }
            String formattedTs = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date(buildCompletedMs));
            artifactMeta.put("build_timestamp", formattedTs);
            artifactMeta.put("build_timestamp_ms", buildCompletedMs);

            JSONObject artifactRec = new JSONObject();
            artifactRec.put("id", "art_" + UUID.randomUUID().toString().substring(0, 10));
            artifactRec.put("build_job_id", ctrl.buildJobId);
            artifactRec.put("project_id", ctrl.projectId);
            artifactRec.put("owner_id", ownerId);
            artifactRec.put("artifact_type", outputFormat);
            artifactRec.put("storage_location", finalArtifact.getAbsolutePath());
            artifactRec.put("file_size", finalArtifact.length());
            artifactRec.put("sha256", artifactMeta.optString("sha256"));
            artifactRec.put("verification_status", "VERIFIED");
            artifactRec.put("metadata", artifactMeta);
            artifactRec.put("created_at", buildCompletedMs);
            mDb.insertArtifact(artifactRec);

            // Persist Asset-Only Hot-Repackage snapshot for subsequent 1-2s Debug APK asset edits
            if (eligibleForHotRepackage && finalArtifact.isFile()) {
                try {
                    String nonAssetFp = !computedFps[0].isEmpty()
                        ? computedFps[0] : TurboBuildAccelerator.computeNonAssetFingerprint(projectDir);
                    String assetsFp = !computedFps[1].isEmpty()
                        ? computedFps[1] : TurboBuildAccelerator.computeAssetsFingerprint(
                            TurboBuildAccelerator.resolvePrimaryAssetsDir(projectDir));
                    TurboBuildAccelerator.saveHotRepackageSnapshot(hotMetaDir, ctrl.projectId, finalArtifact, nonAssetFp, assetsFp);
                } catch (Throwable ignored) {
                }
            }

            transitionState(ctrl, BuildPipelineState.SUCCESS, "READY",
                "Verified " + outputFormat.toUpperCase(Locale.US) + " ready (" + finalArtifact.getName() + ")");
            sink.log("SUCCESS", "Build succeeded! Artifact=" + finalArtifact.getAbsolutePath());
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            if (!ctrl.currentState.isTerminal()) transitionState(ctrl, BuildPipelineState.CANCELLED, "CANCELLED", "Build cancelled");
        } catch (Exception e) {
            String err = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            if (ctrl.cancelFlag.get()) {
                if (!ctrl.currentState.isTerminal()) transitionState(ctrl, BuildPipelineState.CANCELLED, "CANCELLED", "Build cancelled by user");
            } else if (!ctrl.currentState.isTerminal()) {
                transitionState(ctrl, BuildPipelineState.FAILED, "FAILED", err);
            }
            BuildEventBus.publishBuildLog(ctrl.buildJobId, "ERROR", err);
        } finally {
            ACTIVE_GRADLE_PROCESSES.remove(ctrl.buildJobId);
            for (String cid : leasedIds) mCache.releaseLease(cid);
            mActiveJobs.remove(ctrl.buildJobId);
            ApkBuildForegroundService.notifyBuildFinished(
                mContext, ctrl.buildJobId, ctrl.projectName, ctrl.currentState.name(), ctrl.lastDetail);
            releasePipelineWakeLock(pipelineWakeLock);
        }
    }

    @Nullable
    private PowerManager.WakeLock acquirePipelineWakeLock() {
        try {
            PowerManager pm = (PowerManager) mContext.getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                PowerManager.WakeLock wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "termux:apkbuilder-pipeline-wl");
                wl.setReferenceCounted(false);
                wl.acquire(Math.max(300_000L, (mBuildTimeoutSeconds + 120L) * 1000L));
                return wl;
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static void releasePipelineWakeLock(@Nullable PowerManager.WakeLock wl) {
        if (wl == null) return;
        try {
            if (wl.isHeld()) wl.release();
        } catch (Exception ignored) {
        }
    }

    private void maybeReportLiveCompileProgress(@NonNull ActiveJobControl ctrl,
                                                @NonNull String level,
                                                @NonNull String line,
                                                @NonNull long[] lastNotifMs,
                                                @NonNull int[] gradleTasksSeen) {
        if (!"GRADLE".equals(level) || ctrl.currentState != BuildPipelineState.COMPILING) return;
        String trimmed = line.trim();
        String liveDetail = null;
        int pct = ctrl.lastProgress;

        if (trimmed.startsWith("> Task ")) {
            gradleTasksSeen[0]++;
            liveDetail = trimmed.substring("> Task ".length()).trim();
            pct = Math.min(93, 70 + (gradleTasksSeen[0] / 6));
        } else if (trimmed.startsWith("[") && trimmed.contains("/")) {
            int close = trimmed.indexOf(']');
            int slash = trimmed.indexOf('/');
            if (close > slash && slash > 1 && close < 14) {
                try {
                    int cur = Integer.parseInt(trimmed.substring(1, slash).trim());
                    int tot = Integer.parseInt(trimmed.substring(slash + 1, close).trim());
                    if (tot > 0 && cur >= 0 && cur <= tot) {
                        pct = Math.min(93, 74 + Math.round((cur * 16.0f) / tot));
                        liveDetail = "Native C/C++ " + trimmed.substring(0, close + 1);
                    }
                } catch (NumberFormatException ignored) {
                }
            }
        }
        if (liveDetail == null) return;

        long now = System.currentTimeMillis();
        if (now - lastNotifMs[0] < 1200L) return;
        lastNotifMs[0] = now;
        synchronized (ctrl) {
            ctrl.lastDetail = liveDetail;
            ctrl.lastProgress = Math.max(ctrl.lastProgress, pct);
        }
        ApkBuildForegroundService.notifyBuildProgress(mContext, ctrl.buildJobId, liveDetail, ctrl.lastProgress);
    }

    private void checkCancelled(@NonNull ActiveJobControl ctrl) throws InterruptedException {
        if (ctrl.cancelFlag.get() || Thread.currentThread().isInterrupted()) throw new InterruptedException("Build cancelled");
    }

    private void transitionState(@NonNull ActiveJobControl ctrl, @NonNull BuildPipelineState next,
                                 @NonNull String prepStatus, @NonNull String detail) {
        synchronized (ctrl) {
            ctrl.currentState = ctrl.currentState.requireTransitionTo(next);
            ctrl.lastDetail = detail;
            ctrl.lastProgress = next.getNominalProgress();
        }
        String errSummary = (next == BuildPipelineState.FAILED || next == BuildPipelineState.CANCELLED) ? detail : "";
        mDb.updateBuildJobState(ctrl.buildJobId, next, prepStatus, errSummary);
        BuildEventBus.publishBuildState(ctrl.buildJobId, ctrl.projectId, next, detail);
        ApkBuildForegroundService.notifyBuildProgress(mContext, ctrl.buildJobId, next.getDisplayLabel(), next.getNominalProgress());
    }

    @NonNull
    public Map<String, String> buildSharedCacheEnvironment(@NonNull JSONObject manifest) {
        Map<String, String> env = new LinkedHashMap<>();
        File cacheRoot = mCache.getCacheRoot();
        File sdkRoot = new File(cacheRoot, "android-sdk");
        File gradleHome = new File(cacheRoot, "gradle");
        int javaVer = 17;
        JSONObject jObj = manifest.optJSONObject("java");
        if (jObj != null) {
            try { javaVer = Integer.parseInt(jObj.optString("required_version", "17")); } catch (NumberFormatException ignored) {}
        }
        String javaHome = BuildRequirementDetector.resolveJavaHome(javaVer);
        String prefix = TermuxConstants.TERMUX_PREFIX_DIR_PATH;

        File androidUserHome = new File(TermuxConstants.TERMUX_HOME_DIR_PATH, ".android");
        if (!androidUserHome.exists()) {
            //noinspection ResultOfMethodCallIgnored
            androidUserHome.mkdirs();
        }
        env.put("PREFIX", prefix);
        env.put("HOME", TermuxConstants.TERMUX_HOME_DIR_PATH);
        env.put("ANDROID_USER_HOME", androidUserHome.getAbsolutePath());
        env.put("TMPDIR", TermuxConstants.TERMUX_TMP_PREFIX_DIR_PATH);
        env.put("APKBUILDER_CACHE_DIR", cacheRoot.getAbsolutePath());
        env.put("ANDROID_HOME", sdkRoot.getAbsolutePath());
        env.put("ANDROID_SDK_ROOT", sdkRoot.getAbsolutePath());
        env.put("GRADLE_USER_HOME", gradleHome.getAbsolutePath());
        env.put("JAVA_HOME", javaHome);
        env.put("PATH", javaHome + "/bin:" + sdkRoot.getAbsolutePath() + "/platform-tools:"
            + prefix + "/bin:" + (System.getenv("PATH") != null ? System.getenv("PATH") : "/usr/bin:/bin"));
        return env;
    }

    /**
     * Ensures every exported APK/AAB filename carries a sortable yyyyMMdd_HHmmss build timestamp
     * before its extension (without double-stamping filenames that already end with a timestamp).
     */
    @NonNull
    public static String buildTimestampedArtifactName(@NonNull String originalName,
                                                      @NonNull String outputFormat,
                                                      long epochMs) {
        String clean = originalName.trim();
        String expectedExt = "aab".equalsIgnoreCase(outputFormat) ? ".aab" : ".apk";
        if (clean.isEmpty()) {
            clean = "app" + expectedExt;
        }
        String base = clean;
        String ext = expectedExt;
        int dot = clean.lastIndexOf('.');
        if (dot > 0) {
            base = clean.substring(0, dot);
            ext = clean.substring(dot);
        }
        // Avoid double-stamping if Gradle already appended _yyyyMMdd_HHmmss or -yyyyMMdd-HHmmss
        if (base.matches(".*[_-]\\d{8}[_-]\\d{6}(?:[_-]signed)?$")) {
            return base + ext;
        }
        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date(epochMs));
        return base + "_" + stamp + ext;
    }

    private static void copyFile(@NonNull File src, @NonNull File dst) throws IOException {
        try (FileInputStream fis = new FileInputStream(src); FileOutputStream fos = new FileOutputStream(dst)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = fis.read(buf)) > 0) fos.write(buf, 0, n);
            fos.flush();
        }
    }

    public static final class RealTermuxGradleCompiler implements GradleCompilerBackend {
        @NonNull
        @Override
        public File compile(@NonNull String buildJobId, @NonNull File projectDir, @NonNull String buildType,
                            @NonNull String outputFormat, @NonNull JSONObject manifest, @NonNull Map<String, String> buildEnv,
                            boolean useOfflineFlag, @NonNull AtomicBoolean cancelFlag, @NonNull LogSink logSink) throws Exception {
            long compileStartMs = System.currentTimeMillis() - 1000L;
            String task = resolveGradleBuildTask(projectDir, buildType, outputFormat);

            List<String> execPrefix = resolveGradleExecutablePrefix(projectDir, manifest, buildEnv, logSink);

            boolean canUseGradleOffline = useOfflineFlag && hasCachedGradleArtifacts(buildEnv.get("GRADLE_USER_HOME"), manifest);
            if (!canUseGradleOffline && useOfflineFlag) {
                String agpVer = manifest.optJSONObject("android_gradle_plugin") != null
                    ? manifest.optJSONObject("android_gradle_plugin").optString("required_version", "") : "";
                logSink.log("GRADLE", "AGP/Maven artifacts for " + agpVer
                    + " are not yet populated in GRADLE_USER_HOME/caches/modules-2; running online to populate persistent global cache.");
            }

            File termuxAapt2 = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "bin/aapt2");
            String resolvedAapt2Path = null;
            if (termuxAapt2.isFile()) {
                if (!GlobalResourceCacheManager.isBinaryRunnable(termuxAapt2, "version")) {
                    logSink.log("GRADLE", "Detected non-runnable Termux aapt2 (likely outdated libc++); auto-upgrading libc++ & aapt2...");
                    try {
                        ProcessBuilder healPb = new ProcessBuilder(
                            TermuxConstants.TERMUX_PREFIX_DIR_PATH + "/bin/bash", "-c",
                            ResourceDownloaderAndProvisioner.DefaultTermuxHttpTransport.buildAapt2VerifyAndHealCommand()
                        );
                        healPb.redirectErrorStream(true);
                        healPb.environment().putAll(buildEnv);
                        healPb.environment().put("DEBIAN_FRONTEND", "noninteractive");
                        Process hp = healPb.start();
                        try { hp.getOutputStream().close(); } catch (IOException ignored) {}
                        try (BufferedReader hbr = new BufferedReader(new InputStreamReader(hp.getInputStream(), StandardCharsets.UTF_8))) {
                            String hl;
                            while ((hl = hbr.readLine()) != null) logSink.log("AAPT2-HEAL", hl);
                        }
                        hp.waitFor();
                    } catch (Exception healEx) {
                        logSink.log("GRADLE", "aapt2 auto-heal warning: " + healEx.getMessage());
                    }
                }
                if (GlobalResourceCacheManager.isBinaryRunnable(termuxAapt2, "version")) {
                    resolvedAapt2Path = termuxAapt2.getAbsolutePath();
                } else {
                    logSink.log("GRADLE", "Skipping broken Termux aapt2 override; letting Gradle resolve aapt2.");
                }
            }

            TurboBuildAccelerator.TurboConfig turboCfg = TurboBuildAccelerator.TurboConfig.fromJson(manifest.optJSONObject("turbo_config"));
            List<String> args = TurboBuildAccelerator.buildTurboGradleArgs(
                execPrefix, task, buildType, outputFormat, canUseGradleOffline, resolvedAapt2Path,
                turboCfg, TurboBuildAccelerator.detectPrimaryDeviceAbi(), TurboBuildAccelerator.detectTargetDebugDeviceApi());
            logSink.log("TURBO", "Turbo Gradle flags active: daemon=" + turboCfg.warmDaemon
                + ", parallel=" + turboCfg.parallelExecution + " (workers=" + turboCfg.maxWorkers + ")"
                + ", configCache=" + turboCfg.configurationCache
                + ", debugAbiFilter=" + (turboCfg.debugDeviceFilter && "debug".equalsIgnoreCase(buildType)));

            String sdkDir = buildEnv.get("ANDROID_HOME");
            if (sdkDir != null && !sdkDir.isEmpty()) {
                ProjectManagerAndScaffolder.writeText(new File(projectDir, "local.properties"),
                    "sdk.dir=" + sdkDir.replace("\\", "\\\\") + "\n");
                bridgeArm64NdkToolsIfNeeded(new File(sdkDir), buildEnv, logSink);
            }

            // Enrich environment for custom build scripts with standardized studio variables
            Map<String, String> effectiveEnv = new LinkedHashMap<>(buildEnv);
            effectiveEnv.put("APKBUILDER_BUILD_TYPE", buildType);
            effectiveEnv.put("APKBUILDER_OUTPUT_FORMAT", outputFormat);
            effectiveEnv.put("APKBUILDER_PROJECT_DIR", projectDir.getAbsolutePath());
            effectiveEnv.put("APKBUILDER_OFFLINE", String.valueOf(canUseGradleOffline));
            if (termuxAapt2.isFile()) {
                effectiveEnv.put("TERMUX_AAPT2", termuxAapt2.getAbsolutePath());
            }

            JSONObject execCfg = manifest.optJSONObject("build_execution");
            String execMode = execCfg != null ? BuildScriptManager.normalizeMode(execCfg.optString("mode", "gradle")) : "gradle";
            String execScriptPath = execCfg != null ? execCfg.optString("script_path", "").trim() : "";
            String execScriptArgs = execCfg != null ? execCfg.optString("script_args", "").trim() : "";
            File nativeBinDir = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "bin");

            // Custom Build Script Mode (Full Build Script OR Pre-Build Hook + Gradle)
            if (("script".equals(execMode) || "prebuild_gradle".equals(execMode)) && !execScriptPath.isEmpty()) {
                File trustedScript = BuildScriptManager.verifyTrustedScriptOrThrow(projectDir, execScriptPath);
                BuildScriptManager.PreparedScriptCommand prepared = BuildScriptManager.prepareScriptCommand(
                    projectDir, trustedScript, execScriptArgs, nativeBinDir);
                try {
                    logSink.log("SCRIPT", "Executing approved " + ("script".equals(execMode) ? "build script" : "pre-build hook")
                        + ": " + execScriptPath + (execScriptArgs.isEmpty() ? "" : (" " + execScriptArgs)));
                    GradleRunResult scriptRes = runGradleProcess(buildJobId, prepared.command, projectDir, effectiveEnv, cancelFlag, logSink);
                    if (scriptRes.exitCode != 0) {
                        throw new IOException("Build script '" + execScriptPath + "' failed with exit code " + scriptRes.exitCode
                            + ". You can retry using Standard Gradle mode in Build Center.");
                    }
                    if ("script".equals(execMode)) {
                        File harvested = BuildScriptManager.harvestBuiltArtifact(
                            projectDir, outputFormat, compileStartMs, scriptRes.outputTail);
                        if (harvested == null) {
                            throw new IOException("Build script '" + execScriptPath + "' succeeded (exit 0) but no newly built ."
                                + outputFormat + " artifact was found in the project. Print 'APK_OUTPUT=/path/to/app.apk' or use Pre-Build + Gradle mode.");
                        }
                        logSink.log("SCRIPT", "Harvested compiled artifact: " + harvested.getAbsolutePath());
                        return harvested;
                    }
                    logSink.log("SCRIPT", "Pre-build hook completed (exit 0); proceeding to Gradle compilation...");
                } finally {
                    prepared.cleanup();
                }
            }

            List<String> activeArgs = new ArrayList<>(args);
            GradleRunResult runRes = runGradleProcess(buildJobId, activeArgs, projectDir, effectiveEnv, cancelFlag, logSink);

            // Safe automatic fallback if a third-party plugin is incompatible with Gradle Configuration Cache
            if (runRes.exitCode != 0 && turboCfg.configurationCache
                    && TurboBuildAccelerator.isConfigurationCacheFailure(runRes.outputTail)) {
                logSink.log("TURBO", "Project plugin is not configuration-cache compatible; remembering for future builds and retrying with --no-configuration-cache...");
                String metaDirPath = manifest.optString("turbo_meta_dir", "");
                String projIdMeta = manifest.optString("turbo_project_id", "");
                if (!metaDirPath.isEmpty() && !projIdMeta.isEmpty()) {
                    TurboBuildAccelerator.markProjectConfigCacheIncompatible(new File(metaDirPath), projIdMeta, projectDir);
                }
                activeArgs = TurboBuildAccelerator.stripConfigurationCacheArgs(activeArgs);
                runRes = runGradleProcess(buildJobId, activeArgs, projectDir, effectiveEnv, cancelFlag, logSink);
            }
            if (runRes.exitCode != 0 && canUseGradleOffline && isOfflineCacheMissFailure(runRes.outputTail)) {
                logSink.log("GRADLE", "Offline build missed uncached transitive Maven/AAR dependencies; retrying online once to populate global cache...");
                List<String> onlineArgs = new ArrayList<>(activeArgs);
                onlineArgs.remove("--offline");
                runRes = runGradleProcess(buildJobId, onlineArgs, projectDir, effectiveEnv, cancelFlag, logSink);
            }
            if (runRes.exitCode != 0) {
                throw new IOException("Gradle task '" + task + "' failed with exit code " + runRes.exitCode);
            }

            String ext = "aab".equalsIgnoreCase(outputFormat) ? ".aab" : ".apk";
            File newest = null;

            File primaryOutputDir = new File(projectDir, "aab".equalsIgnoreCase(outputFormat)
                ? "app/build/outputs/bundle" : "app/build/outputs/apk");

            // 1. Scan standard outputs/ FIRST for freshly built installable APK/AAB (never pick stale intermediates!)
            String[] primaryScanDirs = "aab".equalsIgnoreCase(outputFormat)
                ? new String[]{"app/build/outputs/bundle", "build/outputs/bundle"}
                : new String[]{"app/build/outputs/apk", "build/outputs/apk"};
            for (String rel : primaryScanDirs) {
                File cand = findNewestArtifact(new File(projectDir, rel), ext, compileStartMs);
                if (cand != null && (newest == null || cand.lastModified() > newest.lastModified())) {
                    newest = cand;
                }
            }

            // 2. Check AGP output-metadata / redirect ONLY if freshly written in this build
            if (newest == null && "apk".equalsIgnoreCase(outputFormat)) {
                File redirected = TurboBuildAccelerator.resolveAgpRedirectedApk(projectDir, buildType);
                if (redirected != null && redirected.isFile() && redirected.length() > 0
                        && redirected.lastModified() >= compileStartMs) {
                    newest = redirected;
                    logSink.log("TURBO", "Located freshly built APK via AGP output metadata: " + redirected.getAbsolutePath());
                }
            }

            // 3. Fallback scan of intermediates/apk only for freshly written files
            if (newest == null && "apk".equalsIgnoreCase(outputFormat)) {
                for (String rel : new String[]{"app/build/intermediates/apk", "build/intermediates/apk"}) {
                    File cand = findNewestArtifact(new File(projectDir, rel), ext, compileStartMs);
                    if (cand != null && (newest == null || cand.lastModified() > newest.lastModified())) {
                        newest = cand;
                    }
                }
            }

            // 3. Broad project harvester
            if (newest == null) {
                newest = BuildScriptManager.harvestBuiltArtifact(projectDir, outputFormat, compileStartMs, runRes.outputTail);
            }

            // 4. Incremental UP-TO-DATE / FROM-CACHE fallback: if packageDebug/packageRelease was UP-TO-DATE,
            //    the APK timestamp precedes compileStartMs — accept the newest existing matching artifact!
            if (newest == null) {
                String[] fallbackDirs = "aab".equalsIgnoreCase(outputFormat)
                    ? new String[]{"app/build/outputs/bundle", "build/outputs/bundle"}
                    : new String[]{"app/build/outputs/apk", "app/build/intermediates/apk", "build/outputs/apk", "build/intermediates/apk"};
                for (String rel : fallbackDirs) {
                    File cand = findNewestArtifact(new File(projectDir, rel), ext, 0L);
                    if (cand != null && (newest == null || cand.lastModified() > newest.lastModified())) {
                        newest = cand;
                    }
                }
            }

            if (newest == null) {
                throw new IOException("Gradle succeeded but no compiled " + ext + " was found under "
                    + primaryOutputDir.getAbsolutePath() + " or app/build/intermediates/apk");
            }
            return newest;
        }

        private static final class GradleRunResult {
            final int exitCode;
            final String outputTail;

            GradleRunResult(int exitCode, @NonNull String outputTail) {
                this.exitCode = exitCode;
                this.outputTail = outputTail;
            }
        }

        @NonNull
        private static GradleRunResult runGradleProcess(@NonNull String buildJobId,
                                                        @NonNull List<String> args,
                                                        @NonNull File projectDir,
                                                        @NonNull Map<String, String> buildEnv,
                                                        @NonNull AtomicBoolean cancelFlag,
                                                        @NonNull LogSink logSink) throws Exception {
            logSink.log("GRADLE", "Running: " + String.join(" ", args));
            ProcessBuilder pb = new ProcessBuilder(args);
            pb.directory(projectDir);
            pb.redirectErrorStream(true);
            pb.environment().putAll(buildEnv);
            Process process = pb.start();
            ACTIVE_GRADLE_PROCESSES.put(buildJobId, process);
            try { process.getOutputStream().close(); } catch (IOException ignored) {}

            StringBuilder tail = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (cancelFlag.get()) {
                        process.destroyForcibly();
                        throw new InterruptedException("Gradle build cancelled by user");
                    }
                    logSink.log("GRADLE", line);
                    if (tail.length() > 16384) tail.delete(0, 8192);
                    tail.append(line).append('\n');
                }
                return new GradleRunResult(process.waitFor(), tail.toString());
            } finally {
                ACTIVE_GRADLE_PROCESSES.remove(buildJobId, process);
            }
        }

        public static boolean isOfflineCacheMissFailure(@Nullable String logOutput) {
            if (logOutput == null || logOutput.isEmpty()) return false;
            String lower = logOutput.toLowerCase(Locale.US);
            return lower.contains("available for offline mode")
                || lower.contains("no cached version")
                || lower.contains("offline mode");
        }

        public static boolean isX86_64Elf(@NonNull File file) {
            if (!file.isFile() || file.length() < 20) return false;
            byte[] hdr = new byte[20];
            try (FileInputStream fis = new FileInputStream(file)) {
                if (fis.read(hdr) < 20) return false;
            } catch (IOException e) {
                return false;
            }
            boolean isElf = hdr[0] == 0x7f && hdr[1] == 0x45 && hdr[2] == 0x4c && hdr[3] == 0x46;
            int machine = (hdr[18] & 0xff) | ((hdr[19] & 0xff) << 8);
            return isElf && machine == 62;
        }

        /**
         * Replaces an x86_64 ELF NDK/SDK binary with a lightweight wrapper delegating to
         * Termux's native ARM64 binary so ndk-build, CMake, Clang, LLD, and llvm-strip
         * execute natively on ARM64 Android hosts without `Exec format error`.
         */
        public static boolean bridgeArm64NdkStripBinary(@NonNull File ndkStripBin,
                                                        @NonNull File nativeStripBin,
                                                        @NonNull String shPath) throws IOException {
            return bridgeArm64NdkBinaryWithArgs(ndkStripBin, nativeStripBin, shPath, null);
        }

        public static boolean bridgeArm64NdkBinaryWithArgs(@NonNull File targetBin,
                                                           @NonNull File nativeBin,
                                                           @NonNull String shPath,
                                                           @Nullable String extraArgs) throws IOException {
            if (!targetBin.isFile() || !isX86_64Elf(targetBin) || !nativeBin.isFile()) {
                return false;
            }
            backupAndRemoveX86Binary(targetBin);
            String extra = (extraArgs != null && !extraArgs.trim().isEmpty()) ? (" " + extraArgs.trim()) : "";
            String wrapper = "#!" + shPath + "\nexec \"" + nativeBin.getAbsolutePath() + "\"" + extra + " \"$@\"\n";
            ProjectManagerAndScaffolder.writeText(targetBin, wrapper);
            //noinspection ResultOfMethodCallIgnored
            targetBin.setExecutable(true, false);
            return true;
        }

        private static final String CLANG_BRIDGE_MARKER_V4 = "# APKBUILDER_NDK_CLANG_BRIDGE_V4";

        /**
         * Returns true if targetBin is an earlier V1/V2/V3 wrapper (backed up with .x86_64.bak)
         * that should be upgraded in-place to the V4 sysroot + per-API CRT + static libc++ bridge.
         */
        public static boolean needsClangBridgeUpgrade(@NonNull File targetBin) {
            if (!targetBin.isFile() || targetBin.length() > 16384L) return false;
            File bak = new File(targetBin.getParentFile(), targetBin.getName() + ".x86_64.bak");
            if (!bak.isFile()) return false;
            String txt = BuildRequirementDetector.readFileQuietly(targetBin);
            return txt.startsWith("#!") && !txt.contains(CLANG_BRIDGE_MARKER_V4);
        }

        /**
         * Replaces an x86_64 NDK clang / clang++ / clang-XX binary (or upgrades a V1/V2/V3 wrapper)
         * with a V4 smart ARM64 wrapper that:
         *  1. Dispatches C vs C++ via `basename "$0"` and passes `-Qunused-arguments`.
         *  2. Injects `--sysroot="$NDK_LLVM/sysroot"` (if not explicitly set) and `-resource-dir="$RES_DIR"`
         *     so Termux Clang compiles and links against Android NDK headers & sysroot instead of Termux host libs.
         *  3. On link invocations for any Android ABI (armeabi-v7a, arm64-v8a, x86, x86_64, riscv64),
         *     resolves the exact per-API sysroot lib dir (`$NDK_LLVM/sysroot/usr/lib/$SYS_TRIPLE/$API_LEVEL`)
         *     for `crtbegin_so.o` / `crtend_so.o` / `crtbegin_dynamic.o` / `libc.so` AND symlinks NDK's
         *     `libclang_rt.builtins-<arch>-android.a`, `libunwind.a`, and `libatomic.a` into Termux Clang's
         *     per-target `-print-runtime-dir`.
         *  4. Translates `-static-libstdc++` (from `APP_STL := c++_static`) into `-nostdlib++` plus NDK's
         *     real `libc++_static.a` & `libc++abi.a`, working around Termux's patched `clang++` driver
         *     injecting a nonexistent static `-lc++_shared`.
         */
        public static boolean bridgeArm64NdkClangBinary(@NonNull File targetBin,
                                                        @NonNull File nativeClang,
                                                        @Nullable File nativeClangPp,
                                                        @NonNull String shPath) throws IOException {
            boolean isX86 = isX86_64Elf(targetBin);
            boolean upgrade = !isX86 && needsClangBridgeUpgrade(targetBin);
            if (!targetBin.isFile() || (!isX86 && !upgrade) || !nativeClang.isFile()) {
                return false;
            }
            if (isX86) {
                backupAndRemoveX86Binary(targetBin);
            }
            String ccPath = nativeClang.getAbsolutePath();
            String cxxPath = (nativeClangPp != null && nativeClangPp.isFile()) ? nativeClangPp.getAbsolutePath() : ccPath;
            String wrapper = "#!" + shPath + "\n"
                + CLANG_BRIDGE_MARKER_V4 + "\n"
                + "BIN_DIR=\"$(cd \"$(dirname \"$0\")\" && pwd)\"\n"
                + "NDK_LLVM=\"$(cd \"$BIN_DIR/..\" && pwd)\"\n"
                + "NDK_SYSROOT=\"$NDK_LLVM/sysroot\"\n"
                + "BASE_NAME=\"$(basename \"$0\")\"\n"
                + "IS_CXX=0\n"
                + "case \"$BASE_NAME\" in\n"
                + "  *++*) NATIVE_CC=\"" + cxxPath + "\"; IS_CXX=1 ;;\n"
                + "  *)    NATIVE_CC=\"" + ccPath + "\" ;;\n"
                + "esac\n"
                + "RES_DIR=\"\"\n"
                + "for _d in \"$NDK_LLVM\"/lib/clang/* \"$NDK_LLVM\"/lib64/clang/*; do\n"
                + "  if [ -d \"$_d/lib/linux\" ]; then RES_DIR=\"$_d\"; break; fi\n"
                + "done\n"
                + "if [ -z \"$RES_DIR\" ]; then\n"
                + "  exec \"$NATIVE_CC\" -Qunused-arguments \"$@\"\n"
                + "fi\n"
                + "IS_COMPILE_ONLY=0\n"
                + "HAS_SYSROOT=0\n"
                + "HAS_STATIC_STL=0\n"
                + "HAS_NOSTDLIBPP=0\n"
                + "TARGET_TRIPLE=\"\"\n"
                + "EXPECT_TARGET=0\n"
                + "for _a in \"$@\"; do\n"
                + "  if [ \"$EXPECT_TARGET\" = \"1\" ]; then\n"
                + "    TARGET_TRIPLE=\"$_a\"\n"
                + "    EXPECT_TARGET=0\n"
                + "    continue\n"
                + "  fi\n"
                + "  case \"$_a\" in\n"
                + "    -c|-S|-E|-M|-MM|--version|-v|-dumpmachine|-dumpversion|-print-*) IS_COMPILE_ONLY=1 ;;\n"
                + "    --sysroot=*|--sysroot|-isysroot) HAS_SYSROOT=1 ;;\n"
                + "    -static-libstdc++) HAS_STATIC_STL=1 ;;\n"
                + "    -nostdlib++|-nostdlib|-nodefaultlibs) HAS_NOSTDLIBPP=1 ;;\n"
                + "    --target=*) TARGET_TRIPLE=\"${_a#--target=}\" ;;\n"
                + "    -target=*)  TARGET_TRIPLE=\"${_a#-target=}\" ;;\n"
                + "    -target|--target) EXPECT_TARGET=1 ;;\n"
                + "  esac\n"
                + "done\n"
                + "if [ -z \"$TARGET_TRIPLE\" ]; then\n"
                + "  case \"$BASE_NAME\" in\n"
                + "    *-clang++) TARGET_TRIPLE=\"${BASE_NAME%-clang++}\" ;;\n"
                + "    *-clang)   TARGET_TRIPLE=\"${BASE_NAME%-clang}\" ;;\n"
                + "  esac\n"
                + "fi\n"
                + "SYSROOT_ARG=\"\"\n"
                + "if [ \"$HAS_SYSROOT\" = \"0\" ] && [ -d \"$NDK_SYSROOT\" ]; then\n"
                + "  SYSROOT_ARG=\"--sysroot=$NDK_SYSROOT\"\n"
                + "fi\n"
                + "if [ \"$IS_COMPILE_ONLY\" = \"1\" ]; then\n"
                + "  exec \"$NATIVE_CC\" ${SYSROOT_ARG:+\"$SYSROOT_ARG\"} -resource-dir=\"$RES_DIR\" -Qunused-arguments \"$@\"\n"
                + "fi\n"
                + "RT_ARCH=\"\"; LIB_ARCH=\"\"; SYS_TRIPLE=\"\"\n"
                + "case \"$TARGET_TRIPLE\" in\n"
                + "  aarch64*|arm64*) RT_ARCH=\"aarch64\"; LIB_ARCH=\"aarch64\"; SYS_TRIPLE=\"aarch64-linux-android\" ;;\n"
                + "  arm*|thumb*)     RT_ARCH=\"arm\";     LIB_ARCH=\"arm\";     SYS_TRIPLE=\"arm-linux-androideabi\" ;;\n"
                + "  i[3-6]86*)       RT_ARCH=\"i686\";    LIB_ARCH=\"i386\";    SYS_TRIPLE=\"i686-linux-android\" ;;\n"
                + "  x86_64*)         RT_ARCH=\"x86_64\";  LIB_ARCH=\"x86_64\";  SYS_TRIPLE=\"x86_64-linux-android\" ;;\n"
                + "  riscv64*)        RT_ARCH=\"riscv64\"; LIB_ARCH=\"riscv64\"; SYS_TRIPLE=\"riscv64-linux-android\" ;;\n"
                + "esac\n"
                + "API_LEVEL=\"\"\n"
                + "_tmp=\"$TARGET_TRIPLE\"\n"
                + "while [ -n \"$_tmp\" ]; do\n"
                + "  case \"$_tmp\" in\n"
                + "    *[0-9])\n"
                + "      _rest=\"${_tmp%?}\"\n"
                + "      _digit=\"${_tmp#\"$_rest\"}\"\n"
                + "      API_LEVEL=\"${_digit}${API_LEVEL}\"\n"
                + "      _tmp=\"$_rest\"\n"
                + "      ;;\n"
                + "    *) break ;;\n"
                + "  esac\n"
                + "done\n"
                + "API_LIB_DIR=\"\"\n"
                + "if [ -n \"$SYS_TRIPLE\" ] && [ -d \"$NDK_SYSROOT/usr/lib/$SYS_TRIPLE\" ]; then\n"
                + "  if [ -n \"$API_LEVEL\" ] && [ -d \"$NDK_SYSROOT/usr/lib/$SYS_TRIPLE/$API_LEVEL\" ]; then\n"
                + "    API_LIB_DIR=\"$NDK_SYSROOT/usr/lib/$SYS_TRIPLE/$API_LEVEL\"\n"
                + "  else\n"
                + "    _best=\"\"\n"
                + "    for _ad in \"$NDK_SYSROOT/usr/lib/$SYS_TRIPLE\"/[0-9]*; do\n"
                + "      [ -d \"$_ad\" ] || continue\n"
                + "      _num=\"$(basename \"$_ad\")\"\n"
                + "      case \"$_num\" in *[!0-9]*) continue ;; esac\n"
                + "      if [ -z \"$API_LEVEL\" ]; then\n"
                + "        _best=\"$_ad\"\n"
                + "      elif [ \"$_num\" -le \"$API_LEVEL\" ] 2>/dev/null; then\n"
                + "        _best=\"$_ad\"\n"
                + "      elif [ -z \"$_best\" ]; then\n"
                + "        _best=\"$_ad\"\n"
                + "      fi\n"
                + "    done\n"
                + "    API_LIB_DIR=\"$_best\"\n"
                + "  fi\n"
                + "fi\n"
                + "if [ -n \"$RT_ARCH\" ] && [ -n \"$TARGET_TRIPLE\" ]; then\n"
                + "  RUNTIME_DIR=\"$(\"$NATIVE_CC\" ${SYSROOT_ARG:+\"$SYSROOT_ARG\"} -resource-dir=\"$RES_DIR\" --target=\"$TARGET_TRIPLE\" -print-runtime-dir 2>/dev/null)\"\n"
                + "  if [ -n \"$RUNTIME_DIR\" ]; then\n"
                + "    case \"$RUNTIME_DIR\" in\n"
                + "      \"$RES_DIR\"/*)\n"
                + "        if [ ! -e \"$RUNTIME_DIR/libclang_rt.builtins.a\" ]; then\n"
                + "          mkdir -p \"$RUNTIME_DIR\" 2>/dev/null || true\n"
                + "          if [ -f \"$RES_DIR/lib/linux/libclang_rt.builtins-${RT_ARCH}-android.a\" ]; then\n"
                + "            ln -sf \"$RES_DIR/lib/linux/libclang_rt.builtins-${RT_ARCH}-android.a\" \"$RUNTIME_DIR/libclang_rt.builtins.a\" 2>/dev/null || true\n"
                + "          fi\n"
                + "        fi\n"
                + "        if [ -d \"$RES_DIR/lib/linux/$LIB_ARCH\" ]; then\n"
                + "          for _lib in \"$RES_DIR/lib/linux/$LIB_ARCH\"/*.a \"$RES_DIR/lib/linux/$LIB_ARCH\"/*.so; do\n"
                + "            [ -e \"$_lib\" ] || continue\n"
                + "            _bn=\"$(basename \"$_lib\")\"\n"
                + "            [ -e \"$RUNTIME_DIR/$_bn\" ] || ln -sf \"$_lib\" \"$RUNTIME_DIR/$_bn\" 2>/dev/null || true\n"
                + "          done\n"
                + "        fi\n"
                + "        if [ ! -e \"$RUNTIME_DIR/libatomic.a\" ] && [ -f \"$NDK_SYSROOT/usr/lib/$SYS_TRIPLE/libatomic.a\" ]; then\n"
                + "          ln -sf \"$NDK_SYSROOT/usr/lib/$SYS_TRIPLE/libatomic.a\" \"$RUNTIME_DIR/libatomic.a\" 2>/dev/null || true\n"
                + "        fi\n"
                + "        if [ ! -e \"$RUNTIME_DIR/libunwind.a\" ] && [ -f \"$NDK_SYSROOT/usr/lib/$SYS_TRIPLE/libunwind.a\" ]; then\n"
                + "          ln -sf \"$NDK_SYSROOT/usr/lib/$SYS_TRIPLE/libunwind.a\" \"$RUNTIME_DIR/libunwind.a\" 2>/dev/null || true\n"
                + "        fi\n"
                + "        ;;\n"
                + "    esac\n"
                + "  fi\n"
                + "  if [ \"$HAS_STATIC_STL\" = \"1\" ] && [ \"$HAS_NOSTDLIBPP\" = \"0\" ]; then\n"
                + "    set -- \"$@\" -nostdlib++\n"
                + "    if [ -f \"$NDK_SYSROOT/usr/lib/$SYS_TRIPLE/libc++_static.a\" ]; then\n"
                + "      set -- \"$@\" \"$NDK_SYSROOT/usr/lib/$SYS_TRIPLE/libc++_static.a\"\n"
                + "    fi\n"
                + "    if [ -f \"$NDK_SYSROOT/usr/lib/$SYS_TRIPLE/libc++abi.a\" ]; then\n"
                + "      set -- \"$@\" \"$NDK_SYSROOT/usr/lib/$SYS_TRIPLE/libc++abi.a\"\n"
                + "    fi\n"
                + "  fi\n"
                + "  exec \"$NATIVE_CC\" ${SYSROOT_ARG:+\"$SYSROOT_ARG\"} -resource-dir=\"$RES_DIR\" -B\"$BIN_DIR\" "
                + "${API_LIB_DIR:+-B\"$API_LIB_DIR\"} -B\"$NDK_SYSROOT/usr/lib/$SYS_TRIPLE\" -Qunused-arguments \"$@\" "
                + "${RUNTIME_DIR:+-L\"$RUNTIME_DIR\"} ${API_LIB_DIR:+-L\"$API_LIB_DIR\"} "
                + "-L\"$RES_DIR/lib/linux/$LIB_ARCH\" -L\"$RES_DIR/lib/linux\" -L\"$NDK_SYSROOT/usr/lib/$SYS_TRIPLE\"\n"
                + "fi\n"
                + "exec \"$NATIVE_CC\" ${SYSROOT_ARG:+\"$SYSROOT_ARG\"} -resource-dir=\"$RES_DIR\" -B\"$BIN_DIR\" -Qunused-arguments \"$@\"\n";
            ProjectManagerAndScaffolder.writeText(targetBin, wrapper);
            //noinspection ResultOfMethodCallIgnored
            targetBin.setExecutable(true, false);
            return true;
        }

        private static void backupAndRemoveX86Binary(@NonNull File targetBin) {
            File backup = new File(targetBin.getParentFile(), targetBin.getName() + ".x86_64.bak");
            if (!backup.exists()) {
                //noinspection ResultOfMethodCallIgnored
                targetBin.renameTo(backup);
            } else {
                //noinspection ResultOfMethodCallIgnored
                targetBin.delete();
            }
        }

        /**
         * Resolves the targeted Gradle task. When a multi-module project contains an `app/`
         * Gradle module, prefixes with `:app:` so unrelated companion library modules (e.g.
         * `:shell-loader`) are not unnecessarily built during APK/AAB compilation.
         */
        @NonNull
        public static List<String> resolveGradleExecutablePrefix(@NonNull File projectDir,
                                                                 @Nullable JSONObject manifest,
                                                                 @Nullable Map<String, String> buildEnv,
                                                                 @Nullable LogSink logSink) throws IOException {
            String shellPath = resolvePosixShellPath();
            File gradlew = new File(projectDir, "gradlew");
            File wrapperJar = new File(projectDir, "gradle/wrapper/gradle-wrapper.jar");

            // 1. Prefer project's own ./gradlew when both script and wrapper JAR are present
            if (gradlew.isFile() && wrapperJar.isFile() && wrapperJar.length() > 0L) {
                //noinspection ResultOfMethodCallIgnored
                gradlew.setExecutable(true, false);
                List<String> cmd = new ArrayList<>();
                if (shellPath != null) {
                    cmd.add(shellPath);
                    cmd.add("./gradlew");
                } else {
                    cmd.add(gradlew.getAbsolutePath());
                }
                if (logSink != null) logSink.log("GRADLE", "Using project wrapper: ./gradlew");
                return cmd;
            } else if (gradlew.isFile() && !wrapperJar.isFile() && logSink != null) {
                logSink.log("GRADLE", "Project has gradlew without gradle/wrapper/gradle-wrapper.jar; falling back to cached/Termux Gradle distribution.");
            }

            // 2. Search cached Gradle distributions populated by ResourceDownloaderAndProvisioner
            String requiredVer = "";
            if (manifest != null) {
                JSONObject gObj = manifest.optJSONObject("gradle");
                if (gObj != null) requiredVer = gObj.optString("required_version", "").trim();
            }
            List<File> gradleHomeCandidates = new ArrayList<>();
            if (buildEnv != null) {
                String envGh = buildEnv.get("GRADLE_USER_HOME");
                if (envGh != null && !envGh.trim().isEmpty()) gradleHomeCandidates.add(new File(envGh.trim()));
                String envCache = buildEnv.get("APKBUILDER_CACHE_DIR");
                if (envCache != null && !envCache.trim().isEmpty()) gradleHomeCandidates.add(new File(envCache.trim(), "gradle"));
            }
            gradleHomeCandidates.add(new File(TermuxConstants.TERMUX_HOME_DIR_PATH, "build-cache/gradle"));
            gradleHomeCandidates.add(new File(TermuxConstants.TERMUX_HOME_DIR_PATH, ".gradle"));

            File cachedGradle = findCachedGradleBinary(gradleHomeCandidates, requiredVer, logSink);
            if (cachedGradle != null) {
                //noinspection ResultOfMethodCallIgnored
                cachedGradle.setExecutable(true, false);
                List<String> cmd = new ArrayList<>();
                if (shellPath != null) {
                    cmd.add(shellPath);
                    cmd.add(cachedGradle.getAbsolutePath());
                } else {
                    cmd.add(cachedGradle.getAbsolutePath());
                }
                if (logSink != null) logSink.log("GRADLE", "Using cached Gradle distribution: " + cachedGradle.getAbsolutePath());
                return cmd;
            }

            // 3. Fallback to Termux / system-installed Gradle binary
            File[] sysCandidates = new File[]{
                new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "bin/gradle"),
                new File("/usr/bin/gradle"),
                new File("/usr/local/bin/gradle"),
                new File("/bin/gradle")
            };
            for (File cand : sysCandidates) {
                if (cand.isFile()) {
                    //noinspection ResultOfMethodCallIgnored
                    cand.setExecutable(true, false);
                    List<String> cmd = new ArrayList<>();
                    if (shellPath != null) {
                        cmd.add(shellPath);
                        cmd.add(cand.getAbsolutePath());
                    } else {
                        cmd.add(cand.getAbsolutePath());
                    }
                    if (logSink != null) logSink.log("GRADLE", "Using system/Termux Gradle: " + cand.getAbsolutePath());
                    return cmd;
                }
            }

            throw new IOException("No Gradle executable found (project has no ./gradlew + gradle-wrapper.jar, "
                + "no cached Gradle distribution under GRADLE_USER_HOME, and Termux $PREFIX/bin/gradle is not installed). "
                + "Run an online build / Prepare Resources to download Gradle automatically, or run `pkg install gradle` in Termux.");
        }

        @Nullable
        private static String resolvePosixShellPath() {
            File[] shells = new File[]{
                new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "bin/sh"),
                new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "bin/bash"),
                new File("/system/bin/sh"),
                new File("/bin/sh")
            };
            for (File sh : shells) {
                if (sh.isFile() && sh.canExecute()) return sh.getAbsolutePath();
            }
            return null;
        }

        @Nullable
        private static File findCachedGradleBinary(@NonNull List<File> gradleHomes,
                                                   @NonNull String requiredVersion,
                                                   @Nullable LogSink logSink) {
            String safeReq = requiredVersion.replaceAll("[^A-Za-z0-9._-]", "_");
            // Pass 1: exact required version
            if (!safeReq.isEmpty()) {
                for (File gh : gradleHomes) {
                    if (gh == null || !gh.isDirectory()) continue;
                    File verDir = new File(gh, safeReq);
                    File bin = locateGradleBinInsideVersionDir(verDir, requiredVersion, logSink);
                    if (bin != null) return bin;
                }
            }
            // Pass 2: any cached version under <gradleHome>/<ver>/dist/.../bin/gradle (newest lexical match first)
            List<File> found = new ArrayList<>();
            for (File gh : gradleHomes) {
                if (gh == null || !gh.isDirectory()) continue;
                File[] kids = gh.listFiles();
                if (kids != null) {
                    for (File k : kids) {
                        if (!k.isDirectory()) continue;
                        String n = k.getName();
                        if ("caches".equals(n) || "daemon".equals(n) || "native".equals(n) || "jdks".equals(n)) continue;
                        if ("wrapper".equals(n)) {
                            collectWrapperDistGradleBins(new File(k, "dists"), found);
                        } else {
                            File bin = locateGradleBinInsideVersionDir(k, n, logSink);
                            if (bin != null) found.add(bin);
                        }
                    }
                }
            }
            if (!found.isEmpty()) {
                found.sort((a, b) -> b.getAbsolutePath().compareTo(a.getAbsolutePath()));
                return found.get(0);
            }
            return null;
        }

        @Nullable
        private static File locateGradleBinInsideVersionDir(@NonNull File verDir,
                                                            @NonNull String versionHint,
                                                            @Nullable LogSink logSink) {
            if (!verDir.isDirectory()) return null;
            File distDir = new File(verDir, "dist");
            File bin = scanDistDirForGradleBin(distDir);
            if (bin != null) return bin;
            // Direct unpacked layout: <verDir>/gradle-<ver>/bin/gradle or <verDir>/bin/gradle
            bin = scanDistDirForGradleBin(verDir);
            if (bin != null) return bin;

            // If gradle-<ver>-bin.zip exists in cache but dist/ wasn't extracted yet, auto-extract once
            File zip = new File(verDir, "gradle-" + versionHint + "-bin.zip");
            if (!zip.isFile()) {
                File[] zips = verDir.listFiles((d, name) -> name.startsWith("gradle-") && name.endsWith(".zip"));
                if (zips != null && zips.length > 0) zip = zips[0];
            }
            if (zip.isFile() && zip.length() > 1024L) {
                try {
                    if (logSink != null) logSink.log("GRADLE", "Extracting cached Gradle archive " + zip.getName() + "...");
                    GlobalResourceCacheManager.safeExtractZip(zip, distDir);
                    bin = scanDistDirForGradleBin(distDir);
                    if (bin != null) return bin;
                } catch (Exception ignored) {
                }
            }
            return null;
        }

        @Nullable
        private static File scanDistDirForGradleBin(@NonNull File dir) {
            if (!dir.isDirectory()) return null;
            File direct = new File(dir, "bin/gradle");
            if (direct.isFile()) return direct;
            File[] kids = dir.listFiles();
            if (kids != null) {
                for (File k : kids) {
                    if (k.isDirectory()) {
                        File cand = new File(k, "bin/gradle");
                        if (cand.isFile()) return cand;
                    }
                }
            }
            return null;
        }

        private static void collectWrapperDistGradleBins(@NonNull File distsDir, @NonNull List<File> out) {
            if (!distsDir.isDirectory()) return;
            File[] verDirs = distsDir.listFiles();
            if (verDirs == null) return;
            for (File vd : verDirs) {
                if (!vd.isDirectory()) continue;
                File[] hashDirs = vd.listFiles();
                if (hashDirs == null) continue;
                for (File hd : hashDirs) {
                    File bin = scanDistDirForGradleBin(hd);
                    if (bin != null) out.add(bin);
                }
            }
        }

        @NonNull
        public static String resolveGradleBuildTask(@NonNull File projectDir,
                                                    @NonNull String buildType,
                                                    @NonNull String outputFormat) {
            String baseTask = "aab".equalsIgnoreCase(outputFormat)
                ? ("release".equalsIgnoreCase(buildType) ? "bundleRelease" : "bundleDebug")
                : ("release".equalsIgnoreCase(buildType) ? "assembleRelease" : "assembleDebug");
            File appDir = new File(projectDir, "app");
            if (new File(appDir, "build.gradle").isFile() || new File(appDir, "build.gradle.kts").isFile()) {
                return ":app:" + baseTask;
            }
            return baseTask;
        }

        private static void bridgeArm64NdkToolsIfNeeded(@NonNull File sdkRoot,
                                                        @NonNull Map<String, String> buildEnv,
                                                        @NonNull LogSink logSink) {
            String arch = System.getProperty("os.arch", "").toLowerCase(Locale.US);
            if (!arch.contains("aarch64") && !arch.contains("arm64")) return;
            String prefix = TermuxConstants.TERMUX_PREFIX_DIR_PATH;
            File nativeBinDir = new File(prefix, "bin");
            String shPath = new File(nativeBinDir, "sh").isFile() ? (prefix + "/bin/sh") : "/system/bin/sh";

            // Auto-install missing ARM64 Termux native NDK build packages (make, clang, lld, llvm)
            // whenever an NDK with unbridged x86_64 binaries is present in ANDROID_HOME/ndk.
            ensureTermuxNativeNdkHostPackagesIfNeeded(sdkRoot, nativeBinDir, buildEnv, logSink);

            bridgeArm64SdkAndNdkTools(sdkRoot, nativeBinDir, shPath, logSink);
        }

        private static void ensureTermuxNativeNdkHostPackagesIfNeeded(@NonNull File sdkRoot,
                                                                      @NonNull File nativeBinDir,
                                                                      @NonNull Map<String, String> buildEnv,
                                                                      @NonNull LogSink logSink) {
            File ndkParent = new File(sdkRoot, "ndk");
            if (!ndkParent.isDirectory()) return;
            boolean hasUnbridgedNdk = false;
            File[] ndkDirs = ndkParent.listFiles();
            if (ndkDirs != null) {
                for (File nd : ndkDirs) {
                    if (!nd.isDirectory()) continue;
                    File prebuiltMake = new File(nd, "prebuilt/linux-x86_64/bin/make");
                    File llvmClang = new File(nd, "toolchains/llvm/prebuilt/linux-x86_64/bin/clang");
                    File llvmStrip = new File(nd, "toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip");
                    File llvmPy = new File(nd, "toolchains/llvm/prebuilt/linux-x86_64/python3/bin/python3");
                    if (isX86_64Elf(prebuiltMake) || isX86_64Elf(llvmClang) || isX86_64Elf(llvmStrip) || isX86_64Elf(llvmPy)) {
                        hasUnbridgedNdk = true;
                        break;
                    }
                }
            }
            if (!hasUnbridgedNdk) return;

            List<String> missingPkgs = new ArrayList<>();
            if (!new File(nativeBinDir, "make").isFile()) missingPkgs.add("make");
            if (!new File(nativeBinDir, "clang").isFile()) missingPkgs.add("clang");
            if (!new File(nativeBinDir, "ld.lld").isFile() && !new File(nativeBinDir, "lld").isFile()) missingPkgs.add("lld");
            if (!new File(nativeBinDir, "llvm-strip").isFile()) missingPkgs.add("llvm");
            if (!new File(nativeBinDir, "python3").isFile() && !new File(nativeBinDir, "python").isFile()) missingPkgs.add("python");
            if (missingPkgs.isEmpty()) return;

            File aptGet = new File(nativeBinDir, "apt-get");
            File bash = new File(nativeBinDir, "bash");
            if (!aptGet.isFile() || !bash.isFile()) return;

            String pkgArgs = String.join(" ", missingPkgs);
            logSink.log("NDK-BRIDGE", "Installing missing ARM64 Termux native build tools (" + pkgArgs + ") to bridge x86_64 NDK...");
            try {
                String installCmd = "export DEBIAN_FRONTEND=noninteractive; "
                    + "apt-get update -y >/dev/null 2>&1 || true; "
                    + "apt-get install -y -o Dpkg::Options::='--force-confdef' -o Dpkg::Options::='--force-confold' " + pkgArgs;
                ProcessBuilder pb = new ProcessBuilder(bash.getAbsolutePath(), "-c", installCmd);
                pb.redirectErrorStream(true);
                pb.environment().putAll(buildEnv);
                pb.environment().put("DEBIAN_FRONTEND", "noninteractive");
                Process proc = pb.start();
                try { proc.getOutputStream().close(); } catch (IOException ignored) {}
                try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        logSink.log("NDK-BRIDGE", line);
                    }
                }
                proc.waitFor();
            } catch (Exception e) {
                logSink.log("NDK-BRIDGE", "Native NDK tool install warning: " + e.getMessage());
            }
        }

        /**
         * Bridges all x86_64 ELF NDK host binaries (prebuilt GNU make/yasm/python3, LLVM
         * clang/clang++/clang-XX/ld.lld/lld/llvm-strip/llvm-objcopy/llvm-ar/etc.) and
         * Android SDK CMake/Ninja binaries to their native ARM64 Termux equivalents.
         */
        public static int bridgeArm64SdkAndNdkTools(@NonNull File sdkRoot,
                                                    @NonNull File nativeBinDir,
                                                    @NonNull String shPath,
                                                    @Nullable LogSink logSink) {
            int bridgedCount = 0;

            File ndkParent = new File(sdkRoot, "ndk");
            if (ndkParent.isDirectory()) {
                // 1a. Bridge NDK prebuilt/linux-x86_64/bin/* (GNU make for ndk-build, yasm, python3)
                String[][] prebuiltTools = new String[][] {
                    {"make", "make", "gmake"},
                    {"yasm", "yasm", "yasm"},
                    {"python3", "python3", "python"},
                    {"python", "python3", "python"}
                };

                // 1b. Bridge NDK LLVM linkers & binutils (order matters: bridge ld.lld & ld BEFORE lld)
                String[][] ndkTools = new String[][] {
                    {"ld.lld", "ld.lld", "lld"},
                    {"ld", "ld.lld", "lld"},
                    {"lld", "lld", "ld.lld"},
                    {"llvm-strip", "llvm-strip", "strip"},
                    {"llvm-objcopy", "llvm-objcopy", "objcopy"},
                    {"llvm-ar", "llvm-ar", "ar"},
                    {"llvm-ranlib", "llvm-ranlib", "ranlib"},
                    {"llvm-nm", "llvm-nm", "nm"},
                    {"llvm-readelf", "llvm-readelf", "readelf"},
                    {"llvm-objdump", "llvm-objdump", "objdump"},
                    {"llvm-as", "llvm-as", "as"},
                    {"llvm-link", "llvm-link", "llvm-link"},
                    {"llvm-dwp", "llvm-dwp", "llvm-dwp"},
                    {"llvm-symbolizer", "llvm-symbolizer", "llvm-symbolizer"},
                    {"llvm-profdata", "llvm-profdata", "llvm-profdata"},
                    {"llvm-cov", "llvm-cov", "llvm-cov"},
                    {"llvm-size", "llvm-size", "size"},
                    {"llvm-strings", "llvm-strings", "strings"},
                    {"llvm-rc", "llvm-rc", "llvm-rc"}
                };

                File nativeClang = new File(nativeBinDir, "clang");
                File nativeClangPp = new File(nativeBinDir, "clang++");

                File[] ndkDirs = ndkParent.listFiles();
                if (ndkDirs != null) {
                    for (File nd : ndkDirs) {
                        if (!nd.isDirectory()) continue;

                        // Bridge prebuilt/linux-x86_64/bin/{make,yasm,python3}
                        File prebuiltBinDir = new File(nd, "prebuilt/linux-x86_64/bin");
                        if (prebuiltBinDir.isDirectory()) {
                            for (String[] spec : prebuiltTools) {
                                File targetBin = new File(prebuiltBinDir, spec[0]);
                                if (!targetBin.isFile() || !isX86_64Elf(targetBin)) continue;
                                File nativeBin = findFirstExistingFile(nativeBinDir, spec[1], spec[2]);
                                if (nativeBin == null) continue;
                                try {
                                    if (bridgeArm64NdkBinaryWithArgs(targetBin, nativeBin, shPath, null)) {
                                        bridgedCount++;
                                        if (logSink != null) {
                                            logSink.log("GRADLE", "Bridged x86_64 NDK prebuilt " + spec[0] + " (" + nd.getName() + ") -> " + nativeBin.getAbsolutePath());
                                        }
                                    }
                                } catch (Exception e) {
                                    if (logSink != null) {
                                        logSink.log("GRADLE", "NDK prebuilt " + spec[0] + " bridge warning: " + e.getMessage());
                                    }
                                }
                            }
                        }

                        // Bridge toolchains/llvm/prebuilt/linux-x86_64/python3/bin/* (NDK embedded python3)
                        File llvmPyDir = new File(nd, "toolchains/llvm/prebuilt/linux-x86_64/python3/bin");
                        if (llvmPyDir.isDirectory()) {
                            File nativePy = findFirstExistingFile(nativeBinDir, "python3", "python");
                            if (nativePy != null) {
                                File[] pyBins = llvmPyDir.listFiles();
                                if (pyBins != null) {
                                    Arrays.sort(pyBins, Comparator.comparing(File::getName));
                                    for (File pyBin : pyBins) {
                                        if (!pyBin.isFile() || !pyBin.getName().startsWith("python") || !isX86_64Elf(pyBin)) continue;
                                        try {
                                            if (bridgeArm64NdkBinaryWithArgs(pyBin, nativePy, shPath, null)) {
                                                bridgedCount++;
                                                if (logSink != null) {
                                                    logSink.log("GRADLE", "Bridged x86_64 NDK llvm " + pyBin.getName() + " (" + nd.getName() + ") -> " + nativePy.getAbsolutePath());
                                                }
                                            }
                                        } catch (Exception e) {
                                            if (logSink != null) {
                                                logSink.log("GRADLE", "NDK llvm " + pyBin.getName() + " bridge warning: " + e.getMessage());
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        // Bridge toolchains/llvm/prebuilt/linux-x86_64/bin/*
                        File binDir = new File(nd, "toolchains/llvm/prebuilt/linux-x86_64/bin");
                        if (!binDir.isDirectory()) continue;

                        // Bridge clang++, clang, versioned clang-XX, and any x86_64 ELF target clang binaries
                        // Order: clang++ BEFORE clang BEFORE clang-XX so symlinks are cleanly unlinked
                        if (nativeClang.isFile()) {
                            List<File> clangTargets = new ArrayList<>();
                            clangTargets.add(new File(binDir, "clang++"));
                            clangTargets.add(new File(binDir, "clang"));
                            File[] allBins = binDir.listFiles();
                            if (allBins != null) {
                                Arrays.sort(allBins, Comparator.comparing(File::getName));
                                for (File f : allBins) {
                                    String n = f.getName();
                                    if ("clang".equals(n) || "clang++".equals(n)) continue;
                                    if (n.matches("^clang-[0-9]+(\\.[0-9]+)*$")
                                            || n.endsWith("-clang") || n.endsWith("-clang++")) {
                                        clangTargets.add(f);
                                    }
                                }
                            }
                            for (File targetClang : clangTargets) {
                                if (!targetClang.isFile() || (!isX86_64Elf(targetClang) && !needsClangBridgeUpgrade(targetClang))) continue;
                                try {
                                    if (bridgeArm64NdkClangBinary(targetClang, nativeClang, nativeClangPp, shPath)) {
                                        bridgedCount++;
                                        if (logSink != null) {
                                            logSink.log("GRADLE", "Bridged x86_64 NDK " + targetClang.getName() + " (" + nd.getName() + ") -> " + nativeClang.getAbsolutePath() + " (V4 sysroot + CRT + static libc++)");
                                        }
                                    }
                                } catch (Exception e) {
                                    if (logSink != null) {
                                        logSink.log("GRADLE", "NDK " + targetClang.getName() + " bridge warning: " + e.getMessage());
                                    }
                                }
                            }
                        }

                        // Bridge LLD linkers & LLVM binutils
                        for (String[] spec : ndkTools) {
                            File targetBin = new File(binDir, spec[0]);
                            if (!targetBin.isFile() || !isX86_64Elf(targetBin)) continue;
                            File nativeBin = findFirstExistingFile(nativeBinDir, spec[1], spec[2]);
                            if (nativeBin == null) continue;
                            try {
                                if (bridgeArm64NdkStripBinary(targetBin, nativeBin, shPath)) {
                                    bridgedCount++;
                                    if (logSink != null) {
                                        logSink.log("GRADLE", "Bridged x86_64 NDK " + spec[0] + " (" + nd.getName() + ") -> " + nativeBin.getAbsolutePath());
                                    }
                                }
                            } catch (Exception e) {
                                if (logSink != null) {
                                    logSink.log("GRADLE", "NDK " + spec[0] + " bridge warning: " + e.getMessage());
                                }
                            }
                        }
                    }
                }
            }

            // 2. Bridge Android SDK CMake/Ninja x86_64 binaries (cmake/<ver>/bin/{cmake,ninja,ctest,cpack})
            File cmakeParent = new File(sdkRoot, "cmake");
            if (cmakeParent.isDirectory()) {
                String[] cmakeTools = new String[] {"cmake", "ninja", "ctest", "cpack"};
                File[] verDirs = cmakeParent.listFiles();
                if (verDirs != null) {
                    for (File vd : verDirs) {
                        if (!vd.isDirectory()) continue;
                        File binDir = new File(vd, "bin");
                        if (!binDir.isDirectory()) continue;
                        for (String tool : cmakeTools) {
                            File targetBin = new File(binDir, tool);
                            if (!targetBin.isFile() || !isX86_64Elf(targetBin)) continue;
                            File nativeBin = new File(nativeBinDir, tool);
                            if (!nativeBin.isFile()) continue;
                            try {
                                if (bridgeArm64NdkStripBinary(targetBin, nativeBin, shPath)) {
                                    bridgedCount++;
                                    if (logSink != null) {
                                        logSink.log("GRADLE", "Bridged x86_64 SDK " + tool + " (" + vd.getName() + ") -> " + nativeBin.getAbsolutePath());
                                    }
                                }
                            } catch (Exception e) {
                                if (logSink != null) {
                                    logSink.log("GRADLE", "SDK " + tool + " bridge warning: " + e.getMessage());
                                }
                            }
                        }
                    }
                }
            }
            return bridgedCount;
        }

        @Nullable
        private static File findFirstExistingFile(@NonNull File dir, @NonNull String primary, @NonNull String fallback) {
            File f1 = new File(dir, primary);
            if (f1.isFile()) return f1;
            File f2 = new File(dir, fallback);
            if (f2.isFile()) return f2;
            return null;
        }

        /**
         * Verifies that Gradle's persistent modules-2 cache actually contains the required
         * Android Gradle Plugin artifacts before enabling --offline mode.
         */
        public static boolean hasCachedGradleArtifacts(@Nullable String gradleUserHome, @NonNull JSONObject manifest) {
            if (gradleUserHome == null || gradleUserHome.trim().isEmpty()) return false;
            JSONObject agpObj = manifest.optJSONObject("android_gradle_plugin");
            String agpVer = agpObj != null ? agpObj.optString("required_version", "").trim() : "";
            if (agpVer.isEmpty()) return false;
            File agpDir = new File(gradleUserHome, "caches/modules-2/files-2.1/com.android.tools.build/gradle/" + agpVer);
            if (!agpDir.isDirectory()) return false;
            return containsJarOrPom(agpDir, 0);
        }

        private static boolean containsJarOrPom(@NonNull File dir, int depth) {
            if (depth > 4) return false;
            File[] kids = dir.listFiles();
            if (kids == null) return false;
            for (File k : kids) {
                if (k.isDirectory()) {
                    if (containsJarOrPom(k, depth + 1)) return true;
                } else if (k.length() > 0 && (k.getName().endsWith(".jar") || k.getName().endsWith(".pom"))) {
                    return true;
                }
            }
            return false;
        }

        @Nullable
        public static File findNewestArtifact(@NonNull File dir, @NonNull String ext, long minLastModifiedMs) {
            if (!dir.isDirectory()) return null;
            List<File> matches = new ArrayList<>();
            collectMatching(dir, ext, minLastModifiedMs, matches);
            if (matches.isEmpty()) return null;
            // Always prefer signed non-test APKs over -unsigned.apk even if timestamps match
            matches.sort((a, b) -> {
                boolean aUnsigned = a.getName().toLowerCase(Locale.US).contains("-unsigned");
                boolean bUnsigned = b.getName().toLowerCase(Locale.US).contains("-unsigned");
                if (aUnsigned != bUnsigned) return aUnsigned ? 1 : -1;
                return Long.compare(b.lastModified(), a.lastModified());
            });
            return matches.get(0);
        }

        private static void collectMatching(@NonNull File dir, @NonNull String ext, long minMs, @NonNull List<File> out) {
            File[] kids = dir.listFiles();
            if (kids == null) return;
            for (File k : kids) {
                if (k.isDirectory()) {
                    collectMatching(k, ext, minMs, out);
                } else {
                    String low = k.getName().toLowerCase(Locale.US);
                    if (low.endsWith(ext) && !low.contains("androidtest") && k.lastModified() >= minMs && k.length() > 0) {
                        out.add(k);
                    }
                }
            }
        }
    }
}
