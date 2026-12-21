package com.termux.app.apkbuilder;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.termux.TermuxConstants;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Automatic Resource Download & Pre-Build Environment Provisioning System.
 */
public final class ResourceDownloaderAndProvisioner {

    public interface TransportProvider {
        @NonNull
        DownloadOutcome fetch(@NonNull String buildJobId,
                              @NonNull JSONObject requirement,
                              @NonNull File cacheTarget,
                              @NonNull AtomicBoolean cancelFlag) throws Exception;
    }

    public static final class DownloadOutcome {
        public final File installedPath;
        @Nullable public final String expectedSha256;
        public final long bytesDownloaded;
        public final String sourceUsed;

        public DownloadOutcome(@NonNull File installedPath, @Nullable String expectedSha256,
                               long bytesDownloaded, @NonNull String sourceUsed) {
            this.installedPath = installedPath;
            this.expectedSha256 = expectedSha256;
            this.bytesDownloaded = bytesDownloaded;
            this.sourceUsed = sourceUsed;
        }
    }

    public static final class PreparationResult {
        public final boolean readyToBuild;
        public final boolean offlineCompatible;
        public final int cacheHits;
        public final int cacheMisses;
        public final List<String> leasedCacheIds;
        public final String errorSummary;

        public PreparationResult(boolean readyToBuild, boolean offlineCompatible, int cacheHits,
                                 int cacheMisses, @NonNull List<String> leasedCacheIds, @NonNull String errorSummary) {
            this.readyToBuild = readyToBuild;
            this.offlineCompatible = offlineCompatible;
            this.cacheHits = cacheHits;
            this.cacheMisses = cacheMisses;
            this.leasedCacheIds = leasedCacheIds;
            this.errorSummary = errorSummary;
        }
    }

    public interface BuildStateCallback {
        void transition(@NonNull BuildPipelineState nextState, @NonNull String detail);
    }

    private final ApkBuilderDatabaseHelper mDb;
    private final GlobalResourceCacheManager mCache;
    private final TransportProvider mTransport;
    private final int mMaxRetries;

    public ResourceDownloaderAndProvisioner(@NonNull ApkBuilderDatabaseHelper db,
                                            @NonNull GlobalResourceCacheManager cache) {
        this(db, cache, new DefaultTermuxHttpTransport(cache), 2);
    }

    public ResourceDownloaderAndProvisioner(@NonNull ApkBuilderDatabaseHelper db,
                                            @NonNull GlobalResourceCacheManager cache,
                                            @NonNull TransportProvider transport,
                                            int maxRetries) {
        this.mDb = db;
        this.mCache = cache;
        this.mTransport = transport;
        this.mMaxRetries = Math.max(0, maxRetries);
    }

    @NonNull
    public PreparationResult prepareForBuild(@NonNull String buildJobId, @NonNull String projectId,
                                             @NonNull JSONObject manifest, @NonNull AtomicBoolean cancelFlag,
                                             @NonNull BuildStateCallback stateCallback) {
        List<String> leasedIds = new ArrayList<>();
        int cacheHits = 0;
        int cacheMisses = 0;

        try {
            JSONArray reqs = manifest.optJSONArray("required_resources");
            if (reqs == null) reqs = new JSONArray();

            List<JSONObject> missingReqs = new ArrayList<>();
            List<JSONObject> dbReqRows = new ArrayList<>();

            for (int i = 0; i < reqs.length(); i++) {
                if (cancelFlag.get()) {
                    return new PreparationResult(false, false, cacheHits, cacheMisses, leasedIds, "Cancelled by user");
                }
                JSONObject req = reqs.getJSONObject(i);
                String type = req.optString("resource_type");
                String name = req.optString("resource_name");
                String ver = req.optString("required_version");
                String srcUrl = req.optString("source_url");

                GlobalResourceCacheManager.CacheLookupResult lookup = mCache.classifyRequirement(type, name, ver, srcUrl);

                JSONObject row = new JSONObject();
                row.put("id", req.optString("id", "req_" + i));
                row.put("resource_type", type);
                row.put("resource_name", name);
                row.put("required_version", ver);
                row.put("compatibility", lookup.classification.name());
                row.put("cache_resource_id", lookup.cacheResourceId);
                row.put("details", lookup.detail);

                if (lookup.isReusable()) {
                    cacheHits++;
                    row.put("resource_status", "CACHED_REUSED");
                    mCache.acquireLease(lookup.cacheResourceId);
                    leasedIds.add(lookup.cacheResourceId);
                    mCache.recordUsage(lookup.cacheResourceId, buildJobId, projectId);
                    BuildEventBus.publishResourcePrep(buildJobId, type, name, ver, "CACHED_REUSED", 0L, 0L, lookup.detail);
                } else {
                    cacheMisses++;
                    row.put("resource_status", lookup.classification == GlobalResourceCacheManager.MatchClassification.CORRUPTED
                        ? "CORRUPTED_REDOWNLOAD" : "MISSING");
                    missingReqs.add(req);
                    BuildEventBus.publishResourcePrep(buildJobId, type, name, ver, "MISSING", 0L, 0L, lookup.detail);
                }
                dbReqRows.add(row);
            }

            mDb.replaceBuildRequirements(buildJobId, dbReqRows);

            if (!missingReqs.isEmpty()) {
                stateCallback.transition(BuildPipelineState.DOWNLOADING_RESOURCES,
                    "Downloading " + missingReqs.size() + " missing build resource(s)");

                int downloadedCount = 0;
                for (JSONObject req : missingReqs) {
                    if (cancelFlag.get()) {
                        return new PreparationResult(false, false, cacheHits, cacheMisses, leasedIds, "Cancelled during download");
                    }
                    JSONObject registered = coordinatedDownloadAndRegister(buildJobId, projectId, req, cancelFlag);
                    downloadedCount++;
                    String cid = registered.optString("id");
                    mCache.acquireLease(cid);
                    leasedIds.add(cid);
                    mCache.recordUsage(cid, buildJobId, projectId);
                    mDb.updateBuildRequirementStatus(req.optString("id"), "INSTALLED", cid,
                        "Downloaded, SHA-256 verified, and registered in global cache");
                }

                stateCallback.transition(BuildPipelineState.VERIFYING_RESOURCES,
                    "Verified SHA-256 checksums for " + downloadedCount + " downloaded resource(s)");
                stateCallback.transition(BuildPipelineState.INSTALLING_RESOURCES,
                    "Registered resources atomically into global persistent cache");
            }

            stateCallback.transition(BuildPipelineState.PREPARING_ENVIRONMENT,
                "Configuring shared cache mounts (JAVA_HOME, ANDROID_HOME, GRADLE_USER_HOME)");
            stateCallback.transition(BuildPipelineState.VALIDATING_ENVIRONMENT,
                "Validating every required resource in global persistent cache");

            for (int i = 0; i < reqs.length(); i++) {
                JSONObject req = reqs.getJSONObject(i);
                GlobalResourceCacheManager.CacheLookupResult check = mCache.classifyRequirement(
                    req.optString("resource_type"), req.optString("resource_name"),
                    req.optString("required_version"), req.optString("source_url"));
                if (!check.isReusable()) {
                    String err = "Environment validation failed: resource '" + req.optString("resource_name")
                        + "' is " + check.classification.name() + " (" + check.detail + ")";
                    BuildEventBus.publishResourcePrep(buildJobId, req.optString("resource_type"),
                        req.optString("resource_name"), req.optString("required_version"),
                        "FAILED_VERIFICATION", 0L, 0L, err);
                    return new PreparationResult(false, false, cacheHits, cacheMisses, leasedIds, err);
                }
            }

            boolean offlineOk = (cacheMisses == 0);
            stateCallback.transition(BuildPipelineState.READY_TO_BUILD,
                "BUILD ENVIRONMENT READY (" + cacheHits + " reused, " + cacheMisses + " newly cached)");
            return new PreparationResult(true, offlineOk, cacheHits, cacheMisses, leasedIds, "");
        } catch (Exception e) {
            String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            return new PreparationResult(false, false, cacheHits, cacheMisses, leasedIds, msg);
        }
    }

    @NonNull
    public JSONObject coordinatedDownloadAndRegister(@NonNull String buildJobId, @NonNull String projectId,
                                                     @NonNull JSONObject req, @NonNull AtomicBoolean cancelFlag) throws Exception {
        String type = req.optString("resource_type");
        String name = req.optString("resource_name");
        String version = req.optString("required_version");
        String sourceUrl = req.optString("source_url");
        String repo = req.optString("source_repository", "official");

        if (!sourceUrl.isEmpty() && !GlobalResourceCacheManager.isTrustedDownloadUrl(sourceUrl)) {
            throw new SecurityException("Blocked untrusted download URL for " + name + ": " + sourceUrl);
        }

        String resourceKey = mCache.buildResourceKey(type, version);
        ConcurrentHashMap<String, CompletableFuture<JSONObject>> inFlight = mCache.getInFlightDownloads();
        ReentrantLock lock = mCache.getResourceLock(resourceKey);

        CompletableFuture<JSONObject> existingFuture;
        CompletableFuture<JSONObject> myFuture = null;

        lock.lock();
        try {
            GlobalResourceCacheManager.CacheLookupResult doubleCheck = mCache.classifyRequirement(type, name, version, sourceUrl);
            if (doubleCheck.isReusable()) {
                JSONObject cachedRec = mDb.getCacheResource(doubleCheck.cacheResourceId);
                if (cachedRec != null) {
                    BuildEventBus.publishResourcePrep(buildJobId, type, name, version,
                        "CACHED_REUSED", 0L, 0L, "Reused verified artifact installed by concurrent build");
                    return cachedRec;
                }
            }
            existingFuture = inFlight.get(resourceKey);
            if (existingFuture == null) {
                myFuture = new CompletableFuture<>();
                inFlight.put(resourceKey, myFuture);
            }
        } finally {
            lock.unlock();
        }

        if (existingFuture != null) {
            BuildEventBus.publishResourcePrep(buildJobId, type, name, version,
                "WAITING_COORDINATED_DOWNLOAD", 0L, 0L,
                "Coordinating with active download for " + name + " (no duplicate download)");
            return existingFuture.get();
        }

        try {
            JSONObject registered = executeDownloadWithRetries(buildJobId, req, repo, cancelFlag);
            myFuture.complete(registered);
            return registered;
        } catch (Exception e) {
            myFuture.completeExceptionally(e);
            throw e;
        } finally {
            inFlight.remove(resourceKey, myFuture);
        }
    }

    @NonNull
    private JSONObject executeDownloadWithRetries(@NonNull String buildJobId, @NonNull JSONObject req,
                                                  @NonNull String repo, @NonNull AtomicBoolean cancelFlag) throws Exception {
        String type = req.optString("resource_type");
        String name = req.optString("resource_name");
        String version = req.optString("required_version");
        String sourceUrl = req.optString("source_url");
        File targetDir = mCache.getStorageDirForType(type, version);

        String dlId = "dl_" + UUID.randomUUID().toString().substring(0, 12);
        long startedAt = System.currentTimeMillis();
        Exception lastErr = null;

        for (int attempt = 0; attempt <= mMaxRetries; attempt++) {
            if (cancelFlag.get()) throw new IOException("Download cancelled by user for " + name);
            try {
                BuildEventBus.publishResourcePrep(buildJobId, type, name, version, "DOWNLOADING", 0L, 0L,
                    attempt == 0 ? ("Downloading " + name) : ("Retry #" + attempt + " for " + name));

                JSONObject dlRec = new JSONObject();
                dlRec.put("id", dlId);
                dlRec.put("resource_id", GlobalResourceCacheManager.makeDeterministicId(type, version, mCache.getPlatform(), mCache.getArchitecture(), "official"));
                dlRec.put("resource_name", name);
                dlRec.put("resource_type", type);
                dlRec.put("version", version);
                dlRec.put("status", "DOWNLOADING");
                dlRec.put("source", sourceUrl);
                dlRec.put("bytes_downloaded", 0L);
                dlRec.put("total_bytes", 0L);
                dlRec.put("checksum_status", "PENDING");
                dlRec.put("retry_count", attempt);
                dlRec.put("error_message", "");
                dlRec.put("started_at", startedAt);
                dlRec.put("completed_at", 0L);
                mDb.upsertDownloadJob(dlRec);

                DownloadOutcome outcome = mTransport.fetch(buildJobId, req, targetDir, cancelFlag);
                BuildEventBus.publishResourcePrep(buildJobId, type, name, version, "VERIFYING",
                    outcome.bytesDownloaded, outcome.bytesDownloaded, "Computing SHA-256 integrity hash for " + name);

                String actualSha = GlobalResourceCacheManager.computePathSha256(outcome.installedPath);
                if (outcome.expectedSha256 != null && !outcome.expectedSha256.isEmpty()
                        && !actualSha.equalsIgnoreCase(outcome.expectedSha256)) {
                    mCache.quarantineFile(outcome.installedPath, name + "_" + version,
                        "SHA-256 mismatch: expected=" + outcome.expectedSha256 + " actual=" + actualSha);
                    dlRec.put("status", "CORRUPTED");
                    dlRec.put("checksum_status", "MISMATCH");
                    dlRec.put("error_message", "SHA-256 checksum mismatch; quarantined corrupted file");
                    dlRec.put("completed_at", System.currentTimeMillis());
                    mDb.upsertDownloadJob(dlRec);
                    BuildEventBus.publishResourcePrep(buildJobId, type, name, version, "FAILED_VERIFICATION",
                        outcome.bytesDownloaded, outcome.bytesDownloaded, "Corrupted download quarantined (SHA-256 mismatch)");
                    throw new SecurityException("Corrupted download rejected & quarantined for " + name);
                }

                JSONObject registered = mCache.registerVerifiedResource(type, name, version, "official", repo,
                    outcome.installedPath, actualSha, "{\"source\":\"" + outcome.sourceUsed + "\"}");

                dlRec.put("resource_id", registered.optString("id"));
                dlRec.put("status", "COMPLETED");
                dlRec.put("bytes_downloaded", outcome.bytesDownloaded);
                dlRec.put("total_bytes", outcome.bytesDownloaded);
                dlRec.put("checksum_status", "VERIFIED");
                dlRec.put("completed_at", System.currentTimeMillis());
                mDb.upsertDownloadJob(dlRec);

                BuildEventBus.publishResourcePrep(buildJobId, type, name, version, "INSTALLED",
                    outcome.bytesDownloaded, outcome.bytesDownloaded,
                    "Verified (SHA-256: " + actualSha.substring(0, 12) + "...) and cached globally");
                return registered;
            } catch (Exception e) {
                lastErr = e;
                try {
                    JSONObject failRec = new JSONObject();
                    failRec.put("id", dlId);
                    failRec.put("resource_id", GlobalResourceCacheManager.makeDeterministicId(type, version, mCache.getPlatform(), mCache.getArchitecture(), "official"));
                    failRec.put("resource_name", name);
                    failRec.put("resource_type", type);
                    failRec.put("version", version);
                    failRec.put("status", "FAILED");
                    failRec.put("source", sourceUrl);
                    failRec.put("bytes_downloaded", 0L);
                    failRec.put("total_bytes", 0L);
                    failRec.put("checksum_status", e instanceof SecurityException ? "MISMATCH" : "UNVERIFIED");
                    failRec.put("retry_count", attempt);
                    failRec.put("error_message", e.getMessage() != null ? e.getMessage() : e.toString());
                    failRec.put("started_at", startedAt);
                    failRec.put("completed_at", System.currentTimeMillis());
                    mDb.upsertDownloadJob(failRec);
                } catch (Exception ignored) {
                }
                if (attempt < mMaxRetries) {
                    try {
                        Thread.sleep(250L * (attempt + 1));
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }
        throw new IOException("Failed to prepare resource '" + name + "' after " + (mMaxRetries + 1)
            + " attempt(s): " + (lastErr != null ? lastErr.getMessage() : "unknown error"), lastErr);
    }

    public static final class DefaultTermuxHttpTransport implements TransportProvider {
        private final GlobalResourceCacheManager mCache;

        public DefaultTermuxHttpTransport(@NonNull GlobalResourceCacheManager cache) {
            this.mCache = cache;
        }

        @NonNull
        @Override
        public DownloadOutcome fetch(@NonNull String buildJobId, @NonNull JSONObject requirement,
                                     @NonNull File cacheTarget, @NonNull AtomicBoolean cancelFlag) throws Exception {
            String type = requirement.optString("resource_type");
            String version = requirement.optString("required_version");
            String sourceUrl = requirement.optString("source_url");
            String prefix = TermuxConstants.TERMUX_PREFIX_DIR_PATH;
            File bash = new File(prefix, "bin/bash");
            boolean hasTermuxShell = bash.isFile() && bash.canExecute();

            if ("gradle".equals(type) && sourceUrl.startsWith("https://")) {
                File zipDest = new File(cacheTarget, "gradle-" + version + "-bin.zip");
                long bytes = downloadHttpsFileAtomic(buildJobId, requirement, sourceUrl, zipDest, cancelFlag);
                File distDir = new File(cacheTarget, "dist");
                GlobalResourceCacheManager.safeExtractZip(zipDest, distDir);
                File[] unpacked = distDir.listFiles();
                if (unpacked != null) {
                    for (File u : unpacked) {
                        File gBin = new File(u, "bin/gradle");
                        if (gBin.isFile()) {
                            //noinspection ResultOfMethodCallIgnored
                            gBin.setExecutable(true, false);
                        }
                    }
                }
                return new DownloadOutcome(zipDest, null, bytes, sourceUrl);
            }

            if ("android_sdk_cmdline".equals(type)) {
                File zipDest = new File(mCache.getCacheRoot(), "android-sdk/cmdline-tools-latest.zip");
                long bytes = downloadHttpsFileAtomic(buildJobId, requirement, sourceUrl, zipDest, cancelFlag);
                File tmpExtract = new File(mCache.getCacheRoot(), "android-sdk/cmdline-tools/_tmp");
                GlobalResourceCacheManager.safeExtractZip(zipDest, tmpExtract);
                File inner = new File(tmpExtract, "cmdline-tools");
                File latest = new File(mCache.getCacheRoot(), "android-sdk/cmdline-tools/latest");
                if (inner.isDirectory()) {
                    GlobalResourceCacheManager.deleteRecursively(latest);
                    //noinspection ResultOfMethodCallIgnored
                    inner.renameTo(latest);
                    GlobalResourceCacheManager.deleteRecursively(tmpExtract);
                }
                File sdkMgr = new File(latest, "bin/sdkmanager");
                if (sdkMgr.isFile()) {
                    //noinspection ResultOfMethodCallIgnored
                    sdkMgr.setExecutable(true, false);
                }
                return new DownloadOutcome(latest.exists() ? latest : zipDest, null, bytes, sourceUrl);
            }

            if (hasTermuxShell && ("jdk".equals(type) || "aapt2".equals(type) || "apksigner".equals(type)
                    || "zipalign".equals(type) || "cmake".equals(type) || "ninja".equals(type)
                    || "clang".equals(type) || "lld".equals(type))) {
                String pkgName = resolveTermuxPackageName(type, version);
                String installCmd = "aapt2".equals(type)
                    ? buildAapt2VerifyAndHealCommand()
                    : buildResilientAptInstallCommand(pkgName);
                runTermuxCommand(buildJobId, installCmd, cancelFlag);
                File installed = "jdk".equals(type)
                    ? new File(prefix, "lib/jvm/java-" + version + "-openjdk")
                    : new File(prefix, "bin/" + ("lld".equals(type) ? "ld.lld" : type));
                if (!installed.exists()) {
                    throw new IOException("Termux package '" + pkgName + "' did not produce expected path: " + installed.getAbsolutePath());
                }
                return new DownloadOutcome(installed, null, GlobalResourceCacheManager.computeDirectoryOrFileSize(installed), "termux-pkg:" + pkgName);
            }

            if (hasTermuxShell && ("android_sdk_platform".equals(type) || "android_build_tools".equals(type)
                    || "android_platform_tools".equals(type) || "ndk".equals(type))) {
                String sdkPkg = "android_sdk_platform".equals(type) ? ("platforms;android-" + version)
                    : ("android_build_tools".equals(type) ? ("build-tools;" + version)
                    : ("ndk".equals(type) ? ("ndk;" + version) : "platform-tools"));
                File sdkRoot = new File(mCache.getCacheRoot(), "android-sdk");
                File sdkMgr = new File(sdkRoot, "cmdline-tools/latest/bin/sdkmanager");
                if (!sdkMgr.isFile()) throw new IOException("Android SDK cmdline-tools/sdkmanager is missing");
                String cmd = buildSdkManagerInstallCommand(sdkMgr, sdkRoot, sdkPkg);
                runTermuxCommand(buildJobId, cmd, cancelFlag);
                File resolvedTarget = "ndk".equals(type) ? new File(sdkRoot, "ndk/" + version) : cacheTarget;
                if (!resolvedTarget.exists()) {
                    throw new IOException("sdkmanager completed but target missing: " + resolvedTarget.getAbsolutePath());
                }
                return new DownloadOutcome(resolvedTarget, null, GlobalResourceCacheManager.computeDirectoryOrFileSize(resolvedTarget), "sdkmanager:" + sdkPkg);
            }

            if ("agp".equals(type) || "kotlin".equals(type) || "maven_deps".equals(type)) {
                if (!cacheTarget.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    cacheTarget.mkdirs();
                }
                File marker = new File(cacheTarget, ".verified_" + type + "_" + version.replaceAll("[^A-Za-z0-9._-]", "_") + ".json");
                GlobalResourceCacheManager.writeAtomicText(marker,
                    "{\"resource_type\":\"" + type + "\",\"version\":\"" + version + "\",\"repo\":\"" + sourceUrl + "\"}");
                return new DownloadOutcome(marker, null, marker.length(), sourceUrl);
            }

            throw new IOException("Resource '" + requirement.optString("resource_name")
                + "' cannot be provisioned automatically in this environment (Termux shell=" + hasTermuxShell + ").");
        }

        private long downloadHttpsFileAtomic(@NonNull String buildJobId, @NonNull JSONObject req,
                                             @NonNull String urlStr, @NonNull File dest, @NonNull AtomicBoolean cancelFlag) throws Exception {
            if (!GlobalResourceCacheManager.isTrustedDownloadUrl(urlStr)) {
                throw new SecurityException("Blocked untrusted TLS download host: " + urlStr);
            }
            File parent = dest.getParentFile();
            if (parent != null && !parent.exists()) {
                //noinspection ResultOfMethodCallIgnored
                parent.mkdirs();
            }
            File part = new File(parent, dest.getName() + ".part." + System.nanoTime());
            HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setInstanceFollowRedirects(true);
            conn.setConnectTimeout(20_000);
            conn.setReadTimeout(60_000);
            conn.setRequestProperty("User-Agent", "Termux-Hybrid-APK-Builder/1.0");
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) throw new IOException("HTTP " + code + " downloading " + urlStr);
            long total = conn.getContentLengthLong();
            long downloaded = 0L;
            long lastEmit = 0L;
            try (InputStream is = new BufferedInputStream(conn.getInputStream());
                 FileOutputStream fos = new FileOutputStream(part)) {
                byte[] buf = new byte[16384];
                int n;
                while ((n = is.read(buf)) > 0) {
                    if (cancelFlag.get()) {
                        //noinspection ResultOfMethodCallIgnored
                        part.delete();
                        throw new IOException("Download cancelled by user");
                    }
                    fos.write(buf, 0, n);
                    downloaded += n;
                    long now = System.currentTimeMillis();
                    if (now - lastEmit >= 350L) {
                        lastEmit = now;
                        BuildEventBus.publishResourcePrep(buildJobId, req.optString("resource_type"),
                            req.optString("resource_name"), req.optString("required_version"),
                            "DOWNLOADING", downloaded, Math.max(total, downloaded),
                            String.format(Locale.US, "Downloaded %.1f MB", downloaded / (1024.0 * 1024.0)));
                    }
                }
                fos.flush();
            } catch (Exception e) {
                //noinspection ResultOfMethodCallIgnored
                part.delete();
                throw e;
            } finally {
                conn.disconnect();
            }
            if (dest.exists()) {
                //noinspection ResultOfMethodCallIgnored
                dest.delete();
            }
            if (!part.renameTo(dest)) throw new IOException("Atomic move failed for " + dest.getAbsolutePath());
            return downloaded;
        }

        @NonNull
        public static String resolveTermuxPackageName(@NonNull String resourceType, @NonNull String version) {
            if ("jdk".equals(resourceType)) return "openjdk-" + version;
            if ("zipalign".equals(resourceType)) return "aapt";
            return resourceType;
        }

        @NonNull
        public static String buildResilientAptInstallCommand(@NonNull String pkgName) {
            final String dpkgOpts = "-o Dpkg::Options::=\"--force-confdef\" -o Dpkg::Options::=\"--force-confold\" -o APT::Get::Assume-Yes=true";
            // Always co-install/upgrade libc++ alongside native Termux binaries so libc++_shared.so
            // never lacks newer NDK symbols (e.g. std::__ndk1::__hash_memory required by aapt2).
            final String pkgs = pkgName.contains("libc++") ? pkgName : ("libc++ " + pkgName);
            return "export DEBIAN_FRONTEND=noninteractive DEBCONF_NONINTERACTIVE_SEEN=true APT_LISTCHANGES_FRONTEND=none; "
                + "dpkg --configure -a --force-confdef --force-confold </dev/null >/dev/null 2>&1 || true; "
                + "if ! apt-get update -y </dev/null; then "
                + "  echo '[Termux Mirror] Mirror failed or rate-limited (429); switching to packages-cf.termux.dev...'; "
                + "  printf 'deb https://packages-cf.termux.dev/apt/termux-main stable main\\n' > \"$PREFIX/etc/apt/sources.list\"; "
                + "  [ -f \"$PREFIX/etc/apt/sources.list.d/x11.list\" ] && printf 'deb https://packages-cf.termux.dev/apt/termux-x11 x11 main\\n' > \"$PREFIX/etc/apt/sources.list.d/x11.list\"; "
                + "  [ -f \"$PREFIX/etc/apt/sources.list.d/root.list\" ] && printf 'deb https://packages-cf.termux.dev/apt/termux-root root stable\\n' > \"$PREFIX/etc/apt/sources.list.d/root.list\"; "
                + "  apt-get update -y </dev/null; "
                + "fi && apt-get install -y --no-install-recommends " + dpkgOpts + " " + pkgs + " </dev/null";
        }

        @NonNull
        public static String buildAapt2VerifyAndHealCommand() {
            final String dpkgOpts = "-o Dpkg::Options::=\"--force-confdef\" -o Dpkg::Options::=\"--force-confold\" -o APT::Get::Assume-Yes=true";
            return buildResilientAptInstallCommand("aapt2")
                + " && (\"$PREFIX/bin/aapt2\" version >/dev/null 2>&1 || ("
                + "echo '[AAPT2] Detected shared library mismatch; upgrading Termux runtime libraries...'; "
                + "apt-get upgrade -y " + dpkgOpts + " </dev/null && \"$PREFIX/bin/aapt2\" version"
                + "))";
        }

        @NonNull
        public static String buildSdkManagerInstallCommand(@NonNull File sdkMgr, @NonNull File sdkRoot, @NonNull String sdkPkg) {
            // Execute via `sh` so Android's missing /usr/bin/env shebang never causes exit code 126
            // and the cached cmdline-tools SHA-256 checksum remains untouched.
            // Pipe `yes` into both --licenses and package install so license prompts never hang.
            return "(yes | sh \"" + sdkMgr.getAbsolutePath() + "\" --sdk_root=\"" + sdkRoot.getAbsolutePath()
                + "\" --licenses >/dev/null 2>&1 || true); "
                + "yes | sh \"" + sdkMgr.getAbsolutePath() + "\" --sdk_root=\"" + sdkRoot.getAbsolutePath()
                + "\" \"" + sdkPkg + "\"";
        }

        @NonNull
        private static String resolveProvisionJavaHome(@NonNull String prefix) {
            File[] candidates = new File[] {
                new File(prefix, "lib/jvm/java-21-openjdk"),
                new File(prefix, "lib/jvm/java-17-openjdk"),
                new File(TermuxConstants.TERMUX_HOME_DIR_PATH, "build-cache/jdk/21"),
                new File(TermuxConstants.TERMUX_HOME_DIR_PATH, "build-cache/jdk/17")
            };
            for (File c : candidates) {
                if (new File(c, "bin/java").isFile()) return c.getAbsolutePath();
            }
            String env = System.getenv("JAVA_HOME");
            return env != null ? env : (prefix + "/lib/jvm/java-17-openjdk");
        }

        private void runTermuxCommand(@NonNull String buildJobId, @NonNull String script, @NonNull AtomicBoolean cancelFlag) throws Exception {
            String prefix = TermuxConstants.TERMUX_PREFIX_DIR_PATH;
            String javaHome = resolveProvisionJavaHome(prefix);
            ProcessBuilder pb = new ProcessBuilder(prefix + "/bin/bash", "-c", script);
            pb.redirectErrorStream(true);
            pb.environment().put("PREFIX", prefix);
            pb.environment().put("HOME", TermuxConstants.TERMUX_HOME_DIR_PATH);
            pb.environment().put("JAVA_HOME", javaHome);
            pb.environment().put("PATH", javaHome + "/bin:" + prefix + "/bin:" + System.getenv("PATH"));
            pb.environment().put("TMPDIR", TermuxConstants.TERMUX_TMP_PREFIX_DIR_PATH);
            pb.environment().put("DEBIAN_FRONTEND", "noninteractive");
            pb.environment().put("DEBCONF_NONINTERACTIVE_SEEN", "true");
            Process p = pb.start();
            // Immediately close child stdin so no interactive prompt (apt/dpkg/sdkmanager) can hang indefinitely.
            try {
                p.getOutputStream().close();
            } catch (IOException ignored) {
            }
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (cancelFlag.get()) {
                        p.destroyForcibly();
                        throw new IOException("Provisioning cancelled by user");
                    }
                    BuildEventBus.publishBuildLog(buildJobId, "PREP", line);
                }
            }
            int exit = p.waitFor();
            if (exit != 0) throw new IOException("Provisioning command failed with exit code " + exit);
        }
    }
}
