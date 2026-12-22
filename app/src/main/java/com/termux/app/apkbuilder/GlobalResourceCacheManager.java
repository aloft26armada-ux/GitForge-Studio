package com.termux.app.apkbuilder;

import android.content.Context;
import android.os.StatFs;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.termux.TermuxConstants;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Persistent Global Build Resource Cache & Automatic Reuse Engine.
 */
public final class GlobalResourceCacheManager {

    public enum MatchClassification {
        EXACT_MATCH,
        COMPATIBLE_REUSE,
        MISSING,
        INCOMPATIBLE,
        CORRUPTED,
        UPDATE_REQUIRED
    }

    public static final class CacheLookupResult {
        public final MatchClassification classification;
        public final String cacheResourceId;
        public final String storageLocation;
        public final String checksum;
        public final String detail;

        public CacheLookupResult(@NonNull MatchClassification classification,
                                 @NonNull String cacheResourceId,
                                 @NonNull String storageLocation,
                                 @NonNull String checksum,
                                 @NonNull String detail) {
            this.classification = classification;
            this.cacheResourceId = cacheResourceId;
            this.storageLocation = storageLocation;
            this.checksum = checksum;
            this.detail = detail;
        }

        public boolean isReusable() {
            return classification == MatchClassification.EXACT_MATCH
                || classification == MatchClassification.COMPATIBLE_REUSE;
        }
    }

    private static final Set<String> TRUSTED_HOSTS = new HashSet<>(Arrays.asList(
        "services.gradle.org", "dl.google.com", "maven.google.com",
        "repo1.maven.org", "repo.maven.apache.org", "plugins.gradle.org",
        "github.com", "objects.githubusercontent.com", "release-assets.githubusercontent.com",
        "packages.termux.dev", "packages-cf.termux.dev", "storage.googleapis.com",
        "api.adoptium.net", "jitpack.io"
    ));

    private static final String[] CACHE_SUBDIRS = new String[] {
        "jdk", "gradle", "android-sdk/platforms", "android-sdk/build-tools",
        "android-sdk/platform-tools", "android-sdk/cmdline-tools", "ndk", "cmake",
        "ninja", "maven", "google-maven", "kotlin", "flutter", "react-native",
        "framework-dependencies", "manifests", "checksums", "metadata", "quarantine"
    };

    private static volatile GlobalResourceCacheManager sInstance;

    private final ApkBuilderDatabaseHelper mDb;
    private final File mCacheRoot;
    private final String mPlatform;
    private final String mArchitecture;
    private volatile long mMaxCacheBytes = 8L * 1024L * 1024L * 1024L;

    private final ConcurrentHashMap<String, ReentrantLock> mResourceLocks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CompletableFuture<JSONObject>> mInFlightDownloads = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AtomicInteger> mActiveLeases = new ConcurrentHashMap<>();

    public static GlobalResourceCacheManager getInstance(@NonNull Context context) {
        if (sInstance == null) {
            synchronized (GlobalResourceCacheManager.class) {
                if (sInstance == null) {
                    File root = new File(TermuxConstants.TERMUX_HOME_DIR_PATH, "build-cache");
                    sInstance = new GlobalResourceCacheManager(ApkBuilderDatabaseHelper.getInstance(context), root);
                }
            }
        }
        return sInstance;
    }

    public GlobalResourceCacheManager(@NonNull ApkBuilderDatabaseHelper db, @NonNull File cacheRoot) {
        this.mDb = db;
        this.mCacheRoot = cacheRoot;
        this.mPlatform = "linux";
        String arch = System.getProperty("os.arch", "aarch64");
        this.mArchitecture = arch != null ? arch.toLowerCase(Locale.US) : "aarch64";
        ensureDirectoryStructure();
        syncDiskMetadataToDatabase();
    }

    @NonNull public File getCacheRoot() { return mCacheRoot; }
    @NonNull public String getPlatform() { return mPlatform; }
    @NonNull public String getArchitecture() { return mArchitecture; }
    public void setMaxCacheBytes(long maxBytes) { this.mMaxCacheBytes = Math.max(256L * 1024L * 1024L, maxBytes); }

    public void ensureDirectoryStructure() {
        if (!mCacheRoot.exists()) {
            //noinspection ResultOfMethodCallIgnored
            mCacheRoot.mkdirs();
        }
        for (String sub : CACHE_SUBDIRS) {
            File d = new File(mCacheRoot, sub);
            if (!d.exists()) {
                //noinspection ResultOfMethodCallIgnored
                d.mkdirs();
            }
        }
    }

    public void syncDiskMetadataToDatabase() {
        File metaDir = new File(mCacheRoot, "metadata");
        File[] files = metaDir.listFiles((dir, name) -> name.endsWith(".json"));
        if (files == null) return;
        for (File mf : files) {
            try {
                String raw = BuildRequirementDetector.readFileQuietly(mf);
                if (raw.isEmpty()) continue;
                JSONObject obj = new JSONObject(raw);
                String id = obj.optString("id");
                if (!id.isEmpty() && mDb.getCacheResource(id) == null) {
                    mDb.upsertCacheResource(obj);
                }
            } catch (Exception ignored) {
            }
        }
    }

    @NonNull
    public String buildResourceKey(@NonNull String resourceType, @NonNull String version) {
        return (resourceType + "|" + version + "|" + mPlatform + "|" + mArchitecture).toLowerCase(Locale.US);
    }

    @NonNull
    public ReentrantLock getResourceLock(@NonNull String resourceKey) {
        return mResourceLocks.computeIfAbsent(resourceKey, k -> new ReentrantLock());
    }

    @NonNull
    public ConcurrentHashMap<String, CompletableFuture<JSONObject>> getInFlightDownloads() {
        return mInFlightDownloads;
    }

    public void acquireLease(@NonNull String cacheResourceId) {
        if (cacheResourceId.isEmpty()) return;
        mActiveLeases.computeIfAbsent(cacheResourceId, k -> new AtomicInteger(0)).incrementAndGet();
    }

    public void releaseLease(@NonNull String cacheResourceId) {
        if (cacheResourceId.isEmpty()) return;
        AtomicInteger cnt = mActiveLeases.get(cacheResourceId);
        if (cnt != null && cnt.decrementAndGet() <= 0) mActiveLeases.remove(cacheResourceId);
    }

    public boolean isActivelyUsed(@NonNull String cacheResourceId) {
        AtomicInteger cnt = mActiveLeases.get(cacheResourceId);
        return cnt != null && cnt.get() > 0;
    }

    @NonNull
    public CacheLookupResult classifyRequirement(@NonNull String resourceType,
                                                 @NonNull String resourceName,
                                                 @NonNull String requiredVersion,
                                                 @Nullable String sourceUrl) {
        List<JSONObject> candidates = mDb.listCacheResources(resourceType);
        CacheLookupResult bestCompat = null;

        for (JSONObject c : candidates) {
            String cVer = c.optString("version");
            String cPlat = c.optString("platform");
            String cArch = c.optString("architecture");
            String cLoc = c.optString("storage_location");
            String cChecksum = c.optString("checksum");
            String cId = c.optString("id");
            String cVerStatus = c.optString("verification_status");

            if (!mPlatform.equalsIgnoreCase(cPlat) || !isArchCompatible(cArch, mArchitecture)) continue;
            File locFile = new File(cLoc);
            if (!locFile.exists()) continue;

            boolean exact = cVer.equalsIgnoreCase(requiredVersion);
            boolean compatible = !exact && isVersionCompatible(resourceType, cVer, requiredVersion);
            if (!exact && !compatible) continue;

            if (!"VERIFIED".equalsIgnoreCase(cVerStatus) || !verifyPathIntegrity(locFile, cChecksum)) {
                mDb.updateCacheVerificationStatus(cId, "CORRUPTED");
                quarantineFile(locFile, cId, "Checksum mismatch during cache lookup");
                return new CacheLookupResult(MatchClassification.CORRUPTED, cId, cLoc, cChecksum,
                    "Cached artifact failed SHA-256 verification and was quarantined");
            }

            if (exact) {
                return new CacheLookupResult(MatchClassification.EXACT_MATCH, cId, cLoc, cChecksum,
                    "Exact match reused from global persistent cache");
            } else if (bestCompat == null) {
                bestCompat = new CacheLookupResult(MatchClassification.COMPATIBLE_REUSE, cId, cLoc, cChecksum,
                    "Compatible cached version " + cVer + " reused for requirement " + requiredVersion);
            }
        }

        if (bestCompat != null) return bestCompat;

        CacheLookupResult systemHit = probeHostToolchain(resourceType, resourceName, requiredVersion);
        if (systemHit != null) return systemHit;

        return new CacheLookupResult(MatchClassification.MISSING, "", "", "",
            "Not present in global persistent cache — download required");
    }

    @Nullable
    private CacheLookupResult probeHostToolchain(@NonNull String resourceType,
                                                 @NonNull String resourceName,
                                                 @NonNull String requiredVersion) {
        String prefix = TermuxConstants.TERMUX_PREFIX_DIR_PATH;
        File homeSdk = new File(TermuxConstants.TERMUX_HOME_DIR_PATH, "android-sdk");
        File found = null;
        if ("jdk".equals(resourceType)) {
            File f = new File(prefix, "lib/jvm/java-" + requiredVersion + "-openjdk/bin/java");
            if (f.isFile()) {
                found = f.getParentFile().getParentFile();
            } else {
                File cachedJdk = new File(mCacheRoot, "jdk/" + requiredVersion + "/bin/java");
                if (cachedJdk.isFile()) found = cachedJdk.getParentFile().getParentFile();
            }
        } else if ("aapt2".equals(resourceType)) {
            File f = new File(prefix, "bin/aapt2");
            if (f.isFile() && isBinaryRunnable(f, "version")) found = f;
        } else if ("clang".equals(resourceType)) {
            File f = new File(prefix, "bin/clang");
            if (f.isFile() && isBinaryRunnable(f, "--version")) found = f;
        } else if ("lld".equals(resourceType)) {
            File f = new File(prefix, "bin/ld.lld");
            if (f.isFile() && isBinaryRunnable(f, "--version")) found = f;
        } else if ("apksigner".equals(resourceType)
                || "zipalign".equals(resourceType) || "cmake".equals(resourceType) || "ninja".equals(resourceType)) {
            File f = new File(prefix, "bin/" + resourceType);
            if (f.isFile()) found = f;
        } else if ("android_sdk_cmdline".equals(resourceType)) {
            File f = new File(mCacheRoot, "android-sdk/cmdline-tools/latest/bin/sdkmanager");
            if (f.isFile()) {
                found = f.getParentFile().getParentFile();
            } else {
                File alt = new File(homeSdk, "cmdline-tools/latest/bin/sdkmanager");
                if (alt.isFile()) found = alt.getParentFile().getParentFile();
            }
        } else if ("android_sdk_platform".equals(resourceType)) {
            File f = new File(mCacheRoot, "android-sdk/platforms/android-" + requiredVersion + "/android.jar");
            if (f.isFile()) {
                found = f.getParentFile();
            } else {
                File alt = new File(homeSdk, "platforms/android-" + requiredVersion + "/android.jar");
                if (alt.isFile()) found = alt.getParentFile();
            }
        } else if ("android_build_tools".equals(resourceType)) {
            File f = new File(mCacheRoot, "android-sdk/build-tools/" + requiredVersion);
            if (f.isDirectory() && f.list() != null && f.list().length > 0) {
                found = f;
            } else {
                File alt = new File(homeSdk, "build-tools/" + requiredVersion);
                if (alt.isDirectory() && alt.list() != null && alt.list().length > 0) found = alt;
            }
        } else if ("android_platform_tools".equals(resourceType)) {
            File f = new File(mCacheRoot, "android-sdk/platform-tools");
            if (f.isDirectory() && f.list() != null && f.list().length > 0) {
                found = f;
            } else {
                File alt = new File(homeSdk, "platform-tools");
                if (alt.isDirectory() && alt.list() != null && alt.list().length > 0) found = alt;
            }
        } else if ("ndk".equals(resourceType)) {
            File[] ndkCandidates = new File[] {
                new File(mCacheRoot, "android-sdk/ndk/" + requiredVersion),
                new File(mCacheRoot, "ndk/" + requiredVersion),
                new File(homeSdk, "ndk/" + requiredVersion)
            };
            for (File cand : ndkCandidates) {
                if (cand.isDirectory() && (new File(cand, "source.properties").isFile()
                        || (cand.list() != null && cand.list().length > 0))) {
                    found = cand;
                    break;
                }
            }
        }

        if (found != null && found.exists()) {
            try {
                String sha = computePathSha256(found);
                JSONObject registered = registerVerifiedResource(
                    resourceType, resourceName, requiredVersion,
                    "host-termux", "local-verified", found, sha, "{}"
                );
                return new CacheLookupResult(MatchClassification.EXACT_MATCH,
                    registered.optString("id"), found.getAbsolutePath(), sha,
                    "Verified system/cache installation registered in global cache");
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    @NonNull
    public JSONObject registerVerifiedResource(@NonNull String resourceType, @NonNull String resourceName,
                                               @NonNull String version, @NonNull String distributionId,
                                               @NonNull String sourceRepository, @NonNull File storagePath,
                                               @NonNull String sha256Checksum, @NonNull String compatMetadata) throws Exception {
        if (!storagePath.exists()) throw new IOException("Cannot register missing storage path: " + storagePath.getAbsolutePath());
        if (sha256Checksum.trim().isEmpty()) throw new IllegalArgumentException("Checksum is mandatory for global cache registration");

        String id = makeDeterministicId(resourceType, version, mPlatform, mArchitecture, distributionId);
        long size = computeDirectoryOrFileSize(storagePath);
        long now = System.currentTimeMillis();

        JSONObject rec = new JSONObject();
        rec.put("id", id);
        rec.put("resource_type", resourceType);
        rec.put("resource_name", resourceName);
        rec.put("version", version);
        rec.put("platform", mPlatform);
        rec.put("architecture", mArchitecture);
        rec.put("distribution_id", distributionId);
        rec.put("checksum", sha256Checksum);
        rec.put("source_repository", sourceRepository);
        rec.put("storage_location", storagePath.getAbsolutePath());
        rec.put("size_bytes", size);
        rec.put("verification_status", "VERIFIED");
        rec.put("installation_status", "INSTALLED");
        rec.put("compatibility_metadata", compatMetadata);
        rec.put("pinned", false);
        rec.put("usage_count", 0);
        rec.put("last_used_at", now);
        rec.put("created_at", now);

        writeAtomicText(new File(mCacheRoot, "metadata/" + id + ".json"), rec.toString(2));
        writeAtomicText(new File(mCacheRoot, "checksums/" + id + ".sha256"),
            sha256Checksum + "  " + storagePath.getAbsolutePath() + "\n");
        mDb.upsertCacheResource(rec);
        return rec;
    }

    public void recordUsage(@NonNull String cacheResourceId, @NonNull String buildJobId, @NonNull String projectId) {
        mDb.recordCacheUsage("cu_" + UUID.randomUUID().toString().substring(0, 12), cacheResourceId, buildJobId, projectId);
    }

    @NonNull
    public JSONObject verifyCachedResource(@NonNull String cacheResourceId) throws Exception {
        JSONObject res = mDb.getCacheResource(cacheResourceId);
        JSONObject out = new JSONObject();
        if (res == null) {
            out.put("ok", false);
            out.put("error", "Cache resource not found: " + cacheResourceId);
            return out;
        }
        File target = new File(res.optString("storage_location"));
        String expected = res.optString("checksum");
        boolean valid = target.exists() && verifyPathIntegrity(target, expected);
        if (valid) {
            mDb.updateCacheVerificationStatus(cacheResourceId, "VERIFIED");
            out.put("ok", true);
            out.put("verification_status", "VERIFIED");
            out.put("checksum", expected);
        } else {
            mDb.updateCacheVerificationStatus(cacheResourceId, "CORRUPTED");
            if (target.exists()) quarantineFile(target, cacheResourceId, "Manual verification SHA-256 mismatch");
            out.put("ok", false);
            out.put("verification_status", "CORRUPTED");
            out.put("error", "Integrity check failed; resource moved to quarantine");
        }
        return out;
    }

    public void quarantineFile(@NonNull File badFile, @NonNull String label, @NonNull String reason) {
        try {
            File qDir = new File(mCacheRoot, "quarantine");
            //noinspection ResultOfMethodCallIgnored
            qDir.mkdirs();
            String stamp = System.currentTimeMillis() + "_" + label.replaceAll("[^A-Za-z0-9._-]", "_");
            File dest = new File(qDir, stamp + "_" + badFile.getName());
            if (badFile.getAbsolutePath().startsWith(mCacheRoot.getAbsolutePath())) {
                //noinspection ResultOfMethodCallIgnored
                badFile.renameTo(dest);
            }
            writeAtomicText(new File(qDir, stamp + ".reason.txt"),
                "Resource: " + label + "\nPath: " + badFile.getAbsolutePath() + "\nReason: " + reason + "\n");
        } catch (Exception ignored) {
        }
    }

    @NonNull
    public JSONObject analyzeCleanupRecommendation(long targetFreeBytes) throws Exception {
        List<JSONObject> all = mDb.listCacheResources(null);
        List<JSONObject> eligible = new ArrayList<>();
        long totalSize = 0L;
        long recoverable = 0L;
        int protectedCount = 0;

        for (JSONObject r : all) {
            long sz = r.optLong("size_bytes", 0L);
            totalSize += sz;
            String id = r.optString("id");
            if (r.optBoolean("pinned", false) || isActivelyUsed(id)) {
                protectedCount++;
            } else {
                eligible.add(r);
                recoverable += sz;
            }
        }
        Collections.sort(eligible, Comparator.comparingLong(o -> o.optLong("last_used_at", 0L)));

        JSONArray candidates = new JSONArray();
        long planned = 0L;
        for (JSONObject r : eligible) {
            if (targetFreeBytes > 0 && planned >= targetFreeBytes) break;
            candidates.put(r);
            planned += r.optLong("size_bytes", 0L);
        }

        JSONObject report = new JSONObject();
        report.put("total_cache_bytes", totalSize);
        report.put("max_cache_bytes", mMaxCacheBytes);
        report.put("over_limit", totalSize > mMaxCacheBytes);
        report.put("recoverable_bytes", recoverable);
        report.put("protected_count", protectedCount);
        report.put("recommended_removals", candidates);
        return report;
    }

    @NonNull
    public JSONObject runLruCleanup(long targetReclaimBytes) throws Exception {
        JSONObject plan = analyzeCleanupRecommendation(targetReclaimBytes);
        JSONArray recs = plan.optJSONArray("recommended_removals");
        int removedCount = 0;
        long reclaimedBytes = 0L;
        JSONArray removedIds = new JSONArray();

        if (recs != null) {
            for (int i = 0; i < recs.length(); i++) {
                JSONObject r = recs.optJSONObject(i);
                if (r == null) continue;
                String id = r.optString("id");
                if (r.optBoolean("pinned", false) || isActivelyUsed(id)) continue;
                JSONObject rm = removeCacheResource(id, false);
                if (rm.optBoolean("ok", false)) {
                    removedCount++;
                    reclaimedBytes += r.optLong("size_bytes", 0L);
                    removedIds.put(id);
                }
            }
        }
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("removed_count", removedCount);
        out.put("reclaimed_bytes", reclaimedBytes);
        out.put("removed_ids", removedIds);
        return out;
    }

    @NonNull
    public JSONObject removeCacheResource(@NonNull String cacheResourceId, boolean allowPinnedOverride) throws Exception {
        JSONObject out = new JSONObject();
        JSONObject res = mDb.getCacheResource(cacheResourceId);
        if (res == null) {
            out.put("ok", false);
            out.put("error", "Resource not found");
            return out;
        }
        if (isActivelyUsed(cacheResourceId)) {
            out.put("ok", false);
            out.put("error", "Cannot delete resource while actively used by a running build");
            return out;
        }
        if (res.optBoolean("pinned", false) && !allowPinnedOverride) {
            out.put("ok", false);
            out.put("error", "Resource is pinned; unpin it before removing");
            return out;
        }
        File target = new File(res.optString("storage_location"));
        if (target.exists() && target.getAbsolutePath().startsWith(mCacheRoot.getAbsolutePath())) {
            deleteRecursively(target);
        }
        //noinspection ResultOfMethodCallIgnored
        new File(mCacheRoot, "metadata/" + cacheResourceId + ".json").delete();
        //noinspection ResultOfMethodCallIgnored
        new File(mCacheRoot, "checksums/" + cacheResourceId + ".sha256").delete();
        mDb.deleteCacheResource(cacheResourceId);
        out.put("ok", true);
        out.put("deleted_id", cacheResourceId);
        return out;
    }

    @NonNull
    public JSONObject getCacheStatistics() {
        JSONObject out = new JSONObject();
        try {
            List<JSONObject> resources = mDb.listCacheResources(null);
            List<JSONObject> downloads = mDb.listDownloadJobs(100);
            JSONObject hitMiss = mDb.getCacheHitMissTotals();

            long totalCacheBytes = 0L;
            int verifiedCount = 0;
            int pinnedCount = 0;
            Set<String> distinctTypes = new HashSet<>();
            for (JSONObject r : resources) {
                totalCacheBytes += r.optLong("size_bytes", 0L);
                if ("VERIFIED".equalsIgnoreCase(r.optString("verification_status"))) verifiedCount++;
                if (r.optBoolean("pinned", false)) pinnedCount++;
                distinctTypes.add(r.optString("resource_type"));
            }

            int activeDownloads = 0;
            int failedDownloads = 0;
            long lastDownloadAt = 0L;
            for (JSONObject d : downloads) {
                String st = d.optString("status");
                if ("DOWNLOADING".equals(st) || "VERIFYING".equals(st)) activeDownloads++;
                if ("FAILED".equals(st) || "CORRUPTED".equals(st)) failedDownloads++;
                lastDownloadAt = Math.max(lastDownloadAt, d.optLong("started_at", 0L));
            }

            long freeDisk = 0L;
            long totalDisk = 0L;
            try {
                StatFs sf = new StatFs(mCacheRoot.getAbsolutePath());
                freeDisk = sf.getAvailableBytes();
                totalDisk = sf.getTotalBytes();
            } catch (Exception ignored) {
                freeDisk = mCacheRoot.getUsableSpace();
                totalDisk = mCacheRoot.getTotalSpace();
            }

            String systemStatus = activeDownloads > 0 ? "DOWNLOADING"
                : (failedDownloads > 0 && resources.isEmpty() ? "DEGRADED" : "READY");

            out.put("system_status", systemStatus);
            out.put("cache_root", mCacheRoot.getAbsolutePath());
            out.put("total_cached_resources", resources.size());
            out.put("verified_resources", verifiedCount);
            out.put("pinned_resources", pinnedCount);
            out.put("reusable_package_types", distinctTypes.size());
            out.put("total_cache_bytes", totalCacheBytes);
            out.put("max_cache_bytes", mMaxCacheBytes);
            out.put("available_disk_bytes", freeDisk);
            out.put("total_disk_bytes", totalDisk);
            out.put("downloads_in_progress", activeDownloads);
            out.put("failed_downloads", failedDownloads);
            out.put("last_download_at", lastDownloadAt);
            out.put("total_hits", hitMiss.optLong("total_hits", 0L));
            out.put("total_misses", hitMiss.optLong("total_misses", 0L));
            out.put("hit_rate_percent", hitMiss.optDouble("hit_rate_percent", 0.0));
            out.put("miss_rate_percent", hitMiss.optDouble("miss_rate_percent", 0.0));
        } catch (Exception ignored) {
        }
        return out;
    }

    @NonNull
    public File getStorageDirForType(@NonNull String resourceType, @NonNull String version) {
        String safeVer = version.replaceAll("[^A-Za-z0-9._-]", "_");
        switch (resourceType) {
            case "jdk": return new File(mCacheRoot, "jdk/" + safeVer);
            case "gradle": return new File(mCacheRoot, "gradle/" + safeVer);
            case "android_sdk_platform": return new File(mCacheRoot, "android-sdk/platforms/android-" + safeVer);
            case "android_build_tools": return new File(mCacheRoot, "android-sdk/build-tools/" + safeVer);
            case "android_platform_tools": return new File(mCacheRoot, "android-sdk/platform-tools");
            case "android_sdk_cmdline": return new File(mCacheRoot, "android-sdk/cmdline-tools/latest");
            case "ndk": return new File(mCacheRoot, "android-sdk/ndk/" + safeVer);
            case "cmake": return new File(mCacheRoot, "cmake/" + safeVer);
            case "ninja": return new File(mCacheRoot, "ninja/" + safeVer);
            case "agp": return new File(mCacheRoot, "google-maven/agp-" + safeVer);
            case "kotlin": return new File(mCacheRoot, "kotlin/" + safeVer);
            case "maven_deps": return new File(mCacheRoot, "maven");
            case "flutter": return new File(mCacheRoot, "flutter/" + safeVer);
            case "react_native": return new File(mCacheRoot, "react-native/" + safeVer);
            default: return new File(mCacheRoot, "framework-dependencies/" + resourceType + "-" + safeVer);
        }
    }

    public static boolean isTrustedDownloadUrl(@NonNull String rawUrl) {
        try {
            URI uri = URI.create(rawUrl.trim());
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (!"https".equalsIgnoreCase(scheme) || host == null) return false;
            String lowerHost = host.toLowerCase(Locale.US);
            if (TRUSTED_HOSTS.contains(lowerHost)) return true;
            for (String allowed : TRUSTED_HOSTS) {
                if (lowerHost.endsWith("." + allowed)) return true;
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    public static boolean isArchCompatible(@NonNull String cachedArch, @NonNull String hostArch) {
        if ("noarch".equalsIgnoreCase(cachedArch) || "any".equalsIgnoreCase(cachedArch)) return true;
        return normalizeArch(cachedArch).equals(normalizeArch(hostArch));
    }

    @NonNull
    private static String normalizeArch(@NonNull String a) {
        String l = a.toLowerCase(Locale.US);
        if (l.contains("aarch64") || l.contains("arm64")) return "arm64";
        if (l.contains("x86_64") || l.contains("amd64")) return "x86_64";
        if (l.contains("arm")) return "arm";
        return l;
    }

    public static boolean isVersionCompatible(@NonNull String resourceType,
                                              @NonNull String cachedVersion,
                                              @NonNull String requiredVersion) {
        if (cachedVersion.equalsIgnoreCase(requiredVersion)) return true;
        if ("jdk".equals(resourceType)) {
            return cachedVersion.equals(requiredVersion) || cachedVersion.startsWith(requiredVersion + ".");
        }
        if ("android_build_tools".equals(resourceType) || "cmake".equals(resourceType)) {
            String[] c = cachedVersion.split("\\.");
            String[] r = requiredVersion.split("\\.");
            return c.length >= 2 && r.length >= 2 && c[0].equals(r[0]) && c[1].equals(r[1])
                && BuildRequirementDetector.compareSemver(cachedVersion, requiredVersion) >= 0;
        }
        return false;
    }

    /**
     * Checks that a native binary can actually execute (catching dynamic linker errors like
     * CANNOT LINK EXECUTABLE / missing libc++_shared.so symbols before Gradle starts).
     */
    public static boolean isBinaryRunnable(@NonNull File binary, @NonNull String... args) {
        if (!binary.isFile() || !binary.canExecute()) return false;
        try {
            List<String> cmd = new ArrayList<>();
            cmd.add(binary.getAbsolutePath());
            cmd.addAll(Arrays.asList(args));
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            String prefix = TermuxConstants.TERMUX_PREFIX_DIR_PATH;
            pb.environment().put("PREFIX", prefix);
            pb.environment().put("PATH", prefix + "/bin:" + System.getenv("PATH"));
            Process p = pb.start();
            try { p.getOutputStream().close(); } catch (IOException ignored) {}
            try (InputStream is = p.getInputStream()) {
                byte[] buf = new byte[1024];
                while (is.read(buf) > 0) { /* drain */ }
            }
            return p.waitFor() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    public static boolean verifyPathIntegrity(@NonNull File path, @NonNull String expectedSha256) {
        if (!path.exists() || expectedSha256.trim().isEmpty()) return false;
        try {
            return computePathSha256(path).equalsIgnoreCase(expectedSha256.trim());
        } catch (Exception e) {
            return false;
        }
    }

    @NonNull
    public static String computePathSha256(@NonNull File path) throws Exception {
        if (path.isFile()) return computeFileSha256(path);
        // Fast deterministic integrity hash for large NDK trees containing source.properties
        File sourceProps = new File(path, "source.properties");
        if (sourceProps.isFile() && path.getAbsolutePath().contains("/ndk/")) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(computeFileSha256(sourceProps).getBytes(StandardCharsets.UTF_8));
            String[] top = path.list();
            if (top != null) {
                Arrays.sort(top);
                for (String name : top) {
                    md.update(("|" + name).getBytes(StandardCharsets.UTF_8));
                }
            }
            return toHex(md.digest());
        }
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        List<File> files = new ArrayList<>();
        collectFiles(path, files, 0);
        Collections.sort(files, Comparator.comparing(File::getAbsolutePath));
        String base = path.getAbsolutePath();
        for (File f : files) {
            String rel = f.getAbsolutePath().substring(base.length());
            md.update((rel + ":" + f.length() + "\n").getBytes(StandardCharsets.UTF_8));
        }
        return toHex(md.digest());
    }

    @NonNull
    public static String computeFileSha256(@NonNull File file) throws Exception {
        return ApkBuilderUtils.computeFileSha256(file);
    }

    public static int safeExtractZip(@NonNull File zipFile, @NonNull File destDir) throws IOException {
        if (!destDir.exists() && !destDir.mkdirs()) {
            throw new IOException("Cannot create extraction directory: " + destDir.getAbsolutePath());
        }
        String canonicalDest = destDir.getCanonicalPath() + File.separator;
        int count = 0;
        try (ZipInputStream zis = new ZipInputStream(new BufferedInputStream(new FileInputStream(zipFile)))) {
            ZipEntry entry;
            byte[] buf = new byte[16384];
            while ((entry = zis.getNextEntry()) != null) {
                File outFile = new File(destDir, entry.getName());
                String canonicalOut = outFile.getCanonicalPath();
                if (!canonicalOut.startsWith(canonicalDest) && !canonicalOut.equals(destDir.getCanonicalPath())) {
                    throw new SecurityException("Blocked Zip-Slip path traversal entry: " + entry.getName());
                }
                if (entry.isDirectory()) {
                    //noinspection ResultOfMethodCallIgnored
                    outFile.mkdirs();
                } else {
                    File parent = outFile.getParentFile();
                    if (parent != null && !parent.exists()) {
                        //noinspection ResultOfMethodCallIgnored
                        parent.mkdirs();
                    }
                    try (FileOutputStream fos = new FileOutputStream(outFile)) {
                        int n;
                        while ((n = zis.read(buf)) > 0) fos.write(buf, 0, n);
                    }
                    count++;
                }
                zis.closeEntry();
            }
        }
        return count;
    }

    public static void writeAtomicText(@NonNull File target, @NonNull String text) throws IOException {
        File parent = target.getParentFile();
        if (parent != null && !parent.exists()) {
            //noinspection ResultOfMethodCallIgnored
            parent.mkdirs();
        }
        File tmp = new File(parent, target.getName() + ".part." + System.nanoTime());
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(text.getBytes(StandardCharsets.UTF_8));
            fos.flush();
        }
        if (target.exists()) {
            //noinspection ResultOfMethodCallIgnored
            target.delete();
        }
        if (!tmp.renameTo(target)) throw new IOException("Atomic rename failed for " + target.getAbsolutePath());
    }

    public static long computeDirectoryOrFileSize(@NonNull File f) {
        if (!f.exists()) return 0L;
        if (f.isFile()) return f.length();
        long sum = 0L;
        File[] list = f.listFiles();
        if (list != null) {
            for (File c : list) sum += computeDirectoryOrFileSize(c);
        }
        return sum;
    }

    public static void deleteRecursively(@NonNull File f) {
        ApkBuilderUtils.deleteRecursively(f);
    }

    private static void collectFiles(@NonNull File dir, @NonNull List<File> out, int depth) {
        if (depth > 8) return;
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File k : kids) {
            if (k.isDirectory()) collectFiles(k, out, depth + 1);
            else out.add(k);
        }
    }

    @NonNull
    public static String makeDeterministicId(@NonNull String type, @NonNull String version,
                                             @NonNull String platform, @NonNull String arch, @NonNull String dist) {
        String raw = (type + "_" + version + "_" + platform + "_" + arch + "_" + dist)
            .toLowerCase(Locale.US).replaceAll("[^a-z0-9._-]", "_");
        return "res_" + raw;
    }

    @NonNull
    private static String toHex(@NonNull byte[] bytes) {
        return ApkBuilderUtils.toHex(bytes);
    }
}
