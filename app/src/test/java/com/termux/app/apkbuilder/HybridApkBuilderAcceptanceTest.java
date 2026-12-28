package com.termux.app.apkbuilder;

import android.content.Context;

import androidx.annotation.NonNull;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Mandatory 10 Acceptance Tests for the Hybrid Android APK Builder:
 * TEST 1: First Android Build (detect -> download -> verify -> cache -> compile -> verify APK)
 * TEST 2: Second Project With Identical Requirements (100% cache reuse, 0 downloads)
 * TEST 3: Project With Partially Different Requirements (reuse shared, download only missing, preserve older)
 * TEST 4: Build Worker Restart (cached resources survive across fresh manager/worker instances)
 * TEST 5: Simultaneous Builds (concurrent download coordination prevents duplicate downloads)
 * TEST 6: Corrupted Download (invalid SHA-256 rejected, quarantined, retried, compilation blocked until verified)
 * TEST 7: Network Failure (interrupted download preserves completed valid resources & reports failure)
 * TEST 8: Offline Build (100% cached build runs with --offline flag and succeeds with zero network access)
 * TEST 9: Cache Cleanup (pinned and active resources remain intact during LRU cleanup)
 * TEST 10: Real APK Export & State Machine Gate (artifact verified + illegal pre-READY compile blocked)
 */
@RunWith(RobolectricTestRunner.class)
@Config(application = android.app.Application.class)
public class HybridApkBuilderAcceptanceTest {

    private Context mCtx;
    private File mTempRoot;
    private File mCacheRoot;
    private File mProjectsRoot;
    private File mKeysRoot;
    private File mArtifactsRoot;
    private ApkBuilderDatabaseHelper mDb;
    private GlobalResourceCacheManager mCache;
    private ProjectManagerAndScaffolder mProjects;
    private ApkSigningAndAnalyzerManager mSigning;

    @Before
    public void setUp() throws Exception {
        mCtx = RuntimeEnvironment.getApplication();
        mTempRoot = Files.createTempDirectory("hybrid_apk_builder_test_").toFile();
        mCacheRoot = new File(mTempRoot, "build-cache");
        mProjectsRoot = new File(mTempRoot, "projects");
        mKeysRoot = new File(mTempRoot, "keys");
        mArtifactsRoot = new File(mTempRoot, "artifacts");
        mDb = new ApkBuilderDatabaseHelper(mCtx, new File(mTempRoot, "test.db").getAbsolutePath());
        mCache = new GlobalResourceCacheManager(mDb, mCacheRoot);
        mProjects = new ProjectManagerAndScaffolder(mDb, mProjectsRoot);
        mSigning = new ApkSigningAndAnalyzerManager(mCtx, mDb, mKeysRoot, mArtifactsRoot);
    }

    @After
    public void tearDown() {
        if (mDb != null) mDb.close();
        if (mTempRoot != null) GlobalResourceCacheManager.deleteRecursively(mTempRoot);
    }

    private File createValidSyntheticApk(File dir, String name) throws IOException {
        if (!dir.exists()) dir.mkdirs();
        File apk = new File(dir, name);
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(apk))) {
            zos.putNextEntry(new ZipEntry("AndroidManifest.xml"));
            zos.write("<manifest package='com.test.app'/>".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("classes.dex"));
            zos.write(new byte[]{0x64, 0x65, 0x78, 0x0a, 0x30, 0x33, 0x39, 0x00});
            zos.closeEntry();
        }
        return apk;
    }

    private ResourceDownloaderAndProvisioner.TransportProvider createRecordingTransport(AtomicInteger downloadCounter, long delayMs) {
        return (buildJobId, req, cacheTarget, cancelFlag) -> {
            downloadCounter.incrementAndGet();
            if (delayMs > 0) Thread.sleep(delayMs);
            if (!cacheTarget.exists()) cacheTarget.mkdirs();
            File f = new File(cacheTarget, req.optString("resource_type") + "-" + req.optString("required_version") + ".bin");
            ProjectManagerAndScaffolder.writeText(f, "verified-payload:" + req.optString("resource_type") + ":" + req.optString("required_version"));
            String sha = GlobalResourceCacheManager.computeFileSha256(f);
            return new ResourceDownloaderAndProvisioner.DownloadOutcome(f, sha, f.length(), req.optString("source_url", "https://dl.google.com/test"));
        };
    }

    private ApkBuildOrchestrator.GradleCompilerBackend createMockGradleBackend(AtomicBoolean sawOfflineFlag, AtomicInteger compileCount) {
        return (buildJobId, projectDir, buildType, outputFormat, manifest, buildEnv, useOfflineFlag, cancelFlag, logSink) -> {
            if (sawOfflineFlag != null) sawOfflineFlag.set(useOfflineFlag);
            if (compileCount != null) compileCount.incrementAndGet();
            File outDir = new File(projectDir, "app/build/outputs/apk/debug");
            return createValidSyntheticApk(outDir, "app-" + buildType + "." + outputFormat);
        };
    }

    @Test
    public void test1_firstBuild_and_test2_identicalProjectReuse() throws Exception {
        AtomicInteger downloads = new AtomicInteger(0);
        AtomicInteger compiles = new AtomicInteger(0);
        AtomicBoolean sawOffline = new AtomicBoolean(false);

        ResourceDownloaderAndProvisioner prov = new ResourceDownloaderAndProvisioner(mDb, mCache, createRecordingTransport(downloads, 0), 1);
        ApkBuildOrchestrator orch = new ApkBuildOrchestrator(mCtx, mDb, mCache, prov, mSigning, createMockGradleBackend(sawOffline, compiles));

        // TEST 1: Project A first build downloads, verifies, caches, compiles real APK
        JSONObject projA = mProjects.createProject(ApkBuilderDatabaseHelper.DEFAULT_OWNER_ID, "Project A", "com.test.a", "kotlin", "xml", "kotlin_xml", null);
        JSONObject jobA = orch.runBuildSynchronously(ApkBuilderDatabaseHelper.DEFAULT_OWNER_ID, projA.getString("id"), "debug", "apk");

        assertEquals("SUCCESS", jobA.getString("status"));
        assertTrue("First build should download missing resources", downloads.get() > 0);
        assertEquals(1, compiles.get());
        assertFalse("First build had downloads so not offline", sawOffline.get());

        // TEST 2: Project B with identical requirements reuses 100% from global cache (0 new downloads)
        int downloadsBeforeB = downloads.get();
        JSONObject projB = mProjects.createProject(ApkBuilderDatabaseHelper.DEFAULT_OWNER_ID, "Project B", "com.test.b", "kotlin", "xml", "kotlin_xml", null);
        JSONObject jobB = orch.runBuildSynchronously(ApkBuilderDatabaseHelper.DEFAULT_OWNER_ID, projB.getString("id"), "debug", "apk");

        assertEquals("SUCCESS", jobB.getString("status"));
        assertEquals("Identical project must download NOTHING already cached", downloadsBeforeB, downloads.get());
        assertEquals(0, jobB.getInt("cache_miss_count"));
        assertTrue(jobB.getInt("cache_hit_count") > 0);
        assertTrue("100% cached build should enable offline mode", sawOffline.get());
    }

    @Test
    public void test3_partialDifferenceReusesSharedAndPreservesOlderVersions() throws Exception {
        AtomicInteger downloads = new AtomicInteger(0);
        ResourceDownloaderAndProvisioner prov = new ResourceDownloaderAndProvisioner(mDb, mCache, createRecordingTransport(downloads, 0), 1);
        ApkBuildOrchestrator orch = new ApkBuildOrchestrator(mCtx, mDb, mCache, prov, mSigning, createMockGradleBackend(null, null));

        // Project A: JDK 17, Gradle 8.7, SDK 35
        JSONObject projA = mProjects.createProject(ApkBuilderDatabaseHelper.DEFAULT_OWNER_ID, "ProjA", "com.test.a3", "kotlin", "xml", "kotlin_xml", null);
        assertEquals("SUCCESS", orch.runBuildSynchronously(ApkBuilderDatabaseHelper.DEFAULT_OWNER_ID, projA.getString("id"), "debug", "apk").getString("status"));
        int afterA = downloads.get();

        // Project C: JDK 21, Gradle 8.10, same SDK 35
        JSONObject cfgC = new JSONObject().put("java_version", "21").put("gradle_version", "8.10").put("compile_sdk", 35).put("target_sdk", 35).put("build_tools", "35.0.0");
        JSONObject projC = mProjects.createProject(ApkBuilderDatabaseHelper.DEFAULT_OWNER_ID, "ProjC", "com.test.c3", "kotlin", "xml", "kotlin_xml", cfgC);
        JSONObject jobC = orch.runBuildSynchronously(ApkBuilderDatabaseHelper.DEFAULT_OWNER_ID, projC.getString("id"), "debug", "apk");

        assertEquals("SUCCESS", jobC.getString("status"));
        assertTrue("Shared resources must be reused", jobC.getInt("cache_hit_count") > 0);
        assertEquals("Only JDK 21 and Gradle 8.10 should be newly downloaded", afterA + 2, downloads.get());

        // Verify previous cached JDK 17 & Gradle 8.7 versions are still preserved
        assertTrue(mCache.classifyRequirement("jdk", "Java JDK 17", "17", "").isReusable());
        assertTrue(mCache.classifyRequirement("jdk", "Java JDK 21", "21", "").isReusable());
        assertTrue(mCache.classifyRequirement("gradle", "Gradle 8.7", "8.7", "").isReusable());
        assertTrue(mCache.classifyRequirement("gradle", "Gradle 8.10", "8.10", "").isReusable());
    }

    @Test
    public void test4_buildWorkerRestartPreservesGlobalCache() throws Exception {
        AtomicInteger downloads = new AtomicInteger(0);
        ResourceDownloaderAndProvisioner prov1 = new ResourceDownloaderAndProvisioner(mDb, mCache, createRecordingTransport(downloads, 0), 1);
        ApkBuildOrchestrator orch1 = new ApkBuildOrchestrator(mCtx, mDb, mCache, prov1, mSigning, createMockGradleBackend(null, null));

        JSONObject projA = mProjects.createProject(ApkBuilderDatabaseHelper.DEFAULT_OWNER_ID, "RestartA", "com.test.ra", "kotlin", "xml", "kotlin_xml", null);
        assertEquals("SUCCESS", orch1.runBuildSynchronously(ApkBuilderDatabaseHelper.DEFAULT_OWNER_ID, projA.getString("id"), "debug", "apk").getString("status"));
        int afterFirst = downloads.get();

        // Simulate full worker + DB restart pointing at the same persistent /build-cache/ directory
        ApkBuilderDatabaseHelper freshDb = new ApkBuilderDatabaseHelper(mCtx, new File(mTempRoot, "restarted.db").getAbsolutePath());
        GlobalResourceCacheManager restartedCache = new GlobalResourceCacheManager(freshDb, mCacheRoot);
        ProjectManagerAndScaffolder freshProjects = new ProjectManagerAndScaffolder(freshDb, mProjectsRoot);
        ResourceDownloaderAndProvisioner prov2 = new ResourceDownloaderAndProvisioner(freshDb, restartedCache, createRecordingTransport(downloads, 0), 1);
        ApkBuildOrchestrator orch2 = new ApkBuildOrchestrator(mCtx, freshDb, restartedCache, prov2, mSigning, createMockGradleBackend(null, null));

        JSONObject projB = freshProjects.createProject(ApkBuilderDatabaseHelper.DEFAULT_OWNER_ID, "RestartB", "com.test.rb", "kotlin", "xml", "kotlin_xml", null);
        JSONObject jobB = orch2.runBuildSynchronously(ApkBuilderDatabaseHelper.DEFAULT_OWNER_ID, projB.getString("id"), "debug", "apk");
        freshDb.close();

        assertEquals("SUCCESS", jobB.getString("status"));
        assertEquals("Restarted worker must reuse persisted cache without re-downloading", afterFirst, downloads.get());
    }

    @Test
    public void test5_simultaneousBuildsCoordinateSingleDownload() throws Exception {
        AtomicInteger downloads = new AtomicInteger(0);
        ResourceDownloaderAndProvisioner prov = new ResourceDownloaderAndProvisioner(mDb, mCache, createRecordingTransport(downloads, 120), 1);

        JSONObject req = new JSONObject()
            .put("resource_type", "gradle")
            .put("resource_name", "Gradle 8.7")
            .put("required_version", "8.7")
            .put("source_url", "https://services.gradle.org/distributions/gradle-8.7-bin.zip")
            .put("source_repository", "services.gradle.org");

        ExecutorService pool = Executors.newFixedThreadPool(2);
        Callable<JSONObject> task1 = () -> prov.coordinatedDownloadAndRegister("job_1", "proj_1", req, new AtomicBoolean(false));
        Callable<JSONObject> task2 = () -> prov.coordinatedDownloadAndRegister("job_2", "proj_2", req, new AtomicBoolean(false));
        Future<JSONObject> f1 = pool.submit(task1);
        Future<JSONObject> f2 = pool.submit(task2);
        JSONObject r1 = f1.get();
        JSONObject r2 = f2.get();
        pool.shutdownNow();

        assertEquals("Simultaneous builds must NOT download the same resource twice", 1, downloads.get());
        assertEquals(r1.getString("id"), r2.getString("id"));
    }

    @Test
    public void test6_corruptedDownloadQuarantinedAndCompilationBlocked() throws Exception {
        AtomicInteger compileCalls = new AtomicInteger(0);
        ResourceDownloaderAndProvisioner.TransportProvider badTransport = (buildJobId, req, cacheTarget, cancelFlag) -> {
            if (!cacheTarget.exists()) cacheTarget.mkdirs();
            File f = new File(cacheTarget, "corrupted.bin");
            ProjectManagerAndScaffolder.writeText(f, "corrupted-bytes");
            return new ResourceDownloaderAndProvisioner.DownloadOutcome(f, "0000000000000000000000000000000000000000000000000000000000000000", f.length(), "https://dl.google.com/corrupt");
        };

        ResourceDownloaderAndProvisioner prov = new ResourceDownloaderAndProvisioner(mDb, mCache, badTransport, 1);
        ApkBuildOrchestrator orch = new ApkBuildOrchestrator(mCtx, mDb, mCache, prov, mSigning, createMockGradleBackend(null, compileCalls));

        JSONObject proj = mProjects.createProject(ApkBuilderDatabaseHelper.DEFAULT_OWNER_ID, "CorruptTest", "com.test.corrupt", "kotlin", "xml", "kotlin_xml", null);
        JSONObject job = orch.runBuildSynchronously(ApkBuilderDatabaseHelper.DEFAULT_OWNER_ID, proj.getString("id"), "debug", "apk");

        assertEquals("FAILED", job.getString("status"));
        assertEquals("Compilation MUST NOT start when verification fails", 0, compileCalls.get());
        File qDir = new File(mCacheRoot, "quarantine");
        assertTrue("Quarantine folder must contain rejected download evidence", qDir.listFiles() != null && qDir.listFiles().length > 0);
    }

    @Test
    public void test7_networkFailurePreservesValidResourcesAndReportsAccurately() throws Exception {
        AtomicInteger callIdx = new AtomicInteger(0);
        AtomicInteger compileCalls = new AtomicInteger(0);
        ResourceDownloaderAndProvisioner.TransportProvider flakyTransport = (buildJobId, req, cacheTarget, cancelFlag) -> {
            int n = callIdx.incrementAndGet();
            if (n >= 3) throw new IOException("Simulated network disconnect");
            if (!cacheTarget.exists()) cacheTarget.mkdirs();
            File f = new File(cacheTarget, req.optString("resource_type") + ".bin");
            ProjectManagerAndScaffolder.writeText(f, "valid-data-" + n);
            return new ResourceDownloaderAndProvisioner.DownloadOutcome(f, GlobalResourceCacheManager.computeFileSha256(f), f.length(), "https://dl.google.com/ok");
        };

        ResourceDownloaderAndProvisioner prov = new ResourceDownloaderAndProvisioner(mDb, mCache, flakyTransport, 0);
        ApkBuildOrchestrator orch = new ApkBuildOrchestrator(mCtx, mDb, mCache, prov, mSigning, createMockGradleBackend(null, compileCalls));

        JSONObject proj = mProjects.createProject(ApkBuilderDatabaseHelper.DEFAULT_OWNER_ID, "NetFail", "com.test.netfail", "kotlin", "xml", "kotlin_xml", null);
        JSONObject job = orch.runBuildSynchronously(ApkBuilderDatabaseHelper.DEFAULT_OWNER_ID, proj.getString("id"), "debug", "apk");

        assertEquals("FAILED", job.getString("status"));
        assertEquals(0, compileCalls.get());
        assertTrue("Error summary must report network failure", job.getString("error_summary").contains("network disconnect"));
        assertEquals("Already-downloaded valid resources must be preserved in cache", 2, mDb.listCacheResources(null).size());
    }

    @Test
    public void test8_offlineBuildSucceedsWithNetworkBlockedTransport() throws Exception {
        // Pre-warm cache with working transport
        AtomicInteger downloads = new AtomicInteger(0);
        ResourceDownloaderAndProvisioner warmProv = new ResourceDownloaderAndProvisioner(mDb, mCache, createRecordingTransport(downloads, 0), 0);
        ApkBuildOrchestrator warmOrch = new ApkBuildOrchestrator(mCtx, mDb, mCache, warmProv, mSigning, createMockGradleBackend(null, null));
        JSONObject proj = mProjects.createProject(ApkBuilderDatabaseHelper.DEFAULT_OWNER_ID, "OfflineApp", "com.test.offline", "kotlin", "xml", "kotlin_xml", null);
        assertEquals("SUCCESS", warmOrch.runBuildSynchronously(ApkBuilderDatabaseHelper.DEFAULT_OWNER_ID, proj.getString("id"), "debug", "apk").getString("status"));

        // Disconnect external access completely (transport throws if called)
        ResourceDownloaderAndProvisioner.TransportProvider disconnected = (b, r, c, f) -> {
            throw new IOException("Offline mode: network access forbidden");
        };
        AtomicBoolean usedOfflineFlag = new AtomicBoolean(false);
        ResourceDownloaderAndProvisioner offlineProv = new ResourceDownloaderAndProvisioner(mDb, mCache, disconnected, 0);
        ApkBuildOrchestrator offlineOrch = new ApkBuildOrchestrator(mCtx, mDb, mCache, offlineProv, mSigning, createMockGradleBackend(usedOfflineFlag, null));
        offlineOrch.setTurboAssetHotRepackage(false);

        JSONObject offlineJob = offlineOrch.runBuildSynchronously(ApkBuilderDatabaseHelper.DEFAULT_OWNER_ID, proj.getString("id"), "debug", "apk");
        assertEquals("SUCCESS", offlineJob.getString("status"));
        assertTrue("Offline Gradle flag must be enabled when 100% cached", usedOfflineFlag.get());
    }

    @Test
    public void test9_cacheCleanupProtectsPinnedAndActiveResources() throws Exception {
        File f1 = new File(mCacheRoot, "gradle/8.7/bin.zip");
        File f2 = new File(mCacheRoot, "gradle/8.10/bin.zip");
        File f3 = new File(mCacheRoot, "gradle/8.11/bin.zip");
        ProjectManagerAndScaffolder.writeText(f1, "payload-pinned");
        ProjectManagerAndScaffolder.writeText(f2, "payload-active");
        ProjectManagerAndScaffolder.writeText(f3, "payload-unused");

        JSONObject r1 = mCache.registerVerifiedResource("gradle", "Gradle 8.7", "8.7", "official", "services.gradle.org", f1, GlobalResourceCacheManager.computeFileSha256(f1), "{}");
        JSONObject r2 = mCache.registerVerifiedResource("gradle", "Gradle 8.10", "8.10", "official", "services.gradle.org", f2, GlobalResourceCacheManager.computeFileSha256(f2), "{}");
        JSONObject r3 = mCache.registerVerifiedResource("gradle", "Gradle 8.11", "8.11", "official", "services.gradle.org", f3, GlobalResourceCacheManager.computeFileSha256(f3), "{}");

        // Pin r1, lease r2 as actively used by a build, leave r3 unpinned & inactive
        mDb.setCacheResourcePinned(r1.getString("id"), true);
        mCache.acquireLease(r2.getString("id"));

        JSONObject cleanup = mCache.runLruCleanup(0L);
        assertEquals(1, cleanup.getInt("removed_count"));
        assertNotNull("Pinned resource must remain intact", mDb.getCacheResource(r1.getString("id")));
        assertNotNull("Actively leased resource must remain intact", mDb.getCacheResource(r2.getString("id")));
        assertEquals("Unused unpinned resource should be cleaned up", null, mDb.getCacheResource(r3.getString("id")));
        mCache.releaseLease(r2.getString("id"));
    }

    @Test
    public void test10_stateMachineGateAndRealApkArtifactVerification() throws Exception {
        // Verify strict state machine blocks jumping to QUEUED or COMPILING before READY_TO_BUILD
        try {
            BuildPipelineState.CHECKING_GLOBAL_CACHE.requireTransitionTo(BuildPipelineState.COMPILING);
            fail("State machine must block transition from CHECKING_GLOBAL_CACHE directly to COMPILING");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("READY_TO_BUILD"));
        }

        // Verify real APK export metadata & SHA-256 verification
        AtomicInteger downloads = new AtomicInteger(0);
        ResourceDownloaderAndProvisioner prov = new ResourceDownloaderAndProvisioner(mDb, mCache, createRecordingTransport(downloads, 0), 0);
        ApkBuildOrchestrator orch = new ApkBuildOrchestrator(mCtx, mDb, mCache, prov, mSigning, createMockGradleBackend(null, null));

        JSONObject proj = mProjects.createProject(ApkBuilderDatabaseHelper.DEFAULT_OWNER_ID, "ExportApp", "com.test.export", "kotlin", "xml", "kotlin_xml", null);
        JSONObject job = orch.runBuildSynchronously(ApkBuilderDatabaseHelper.DEFAULT_OWNER_ID, proj.getString("id"), "debug", "apk");
        assertEquals("SUCCESS", job.getString("status"));

        List<JSONObject> arts = mDb.listArtifacts(proj.getString("id"), ApkBuilderDatabaseHelper.DEFAULT_OWNER_ID);
        assertEquals(1, arts.size());
        JSONObject art = arts.get(0);
        assertEquals("VERIFIED", art.getString("verification_status"));
        assertTrue(art.getString("sha256").length() == 64);
        assertTrue(new File(art.getString("storage_location")).isFile());
    }

    @Test
    public void test11_termuxProvisioningAndSmartGradleOfflineGuard() throws Exception {
        // 1. zipalign must map to Termux 'aapt' package (prevents exit code 100), and clang/lld resolve cleanly
        assertEquals("aapt", ResourceDownloaderAndProvisioner.DefaultTermuxHttpTransport.resolveTermuxPackageName("zipalign", "36.0.0"));
        assertEquals("openjdk-17", ResourceDownloaderAndProvisioner.DefaultTermuxHttpTransport.resolveTermuxPackageName("jdk", "17"));
        assertEquals("clang", ResourceDownloaderAndProvisioner.DefaultTermuxHttpTransport.resolveTermuxPackageName("clang", "latest"));
        assertEquals("lld", ResourceDownloaderAndProvisioner.DefaultTermuxHttpTransport.resolveTermuxPackageName("lld", "latest"));

        // 2. Resilient apt command includes non-interactive dpkg recovery, confdef/confold, </dev/null & Cloudflare 429 fallback
        String aptCmd = ResourceDownloaderAndProvisioner.DefaultTermuxHttpTransport.buildResilientAptInstallCommand("aapt");
        assertTrue(aptCmd.contains("DEBIAN_FRONTEND=noninteractive"));
        assertTrue(aptCmd.contains("dpkg --configure -a --force-confdef --force-confold"));
        assertTrue(aptCmd.contains("Dpkg::Options::=\"--force-confdef\""));
        assertTrue(aptCmd.contains("Dpkg::Options::=\"--force-confold\""));
        assertTrue(aptCmd.contains("</dev/null"));
        assertTrue(aptCmd.contains("packages-cf.termux.dev"));
        assertTrue(aptCmd.contains("libc++ aapt </dev/null"));

        // 2b. aapt2 self-heal command verifies `aapt2 version` and upgrades shared libs on mismatch
        String aapt2Heal = ResourceDownloaderAndProvisioner.DefaultTermuxHttpTransport.buildAapt2VerifyAndHealCommand();
        assertTrue(aapt2Heal.contains("libc++ aapt2"));
        assertTrue(aapt2Heal.contains("aapt2\" version"));
        assertTrue(aapt2Heal.contains("apt-get upgrade -y"));

        // 2c. isBinaryRunnable returns false on a missing or non-executable file
        File fakeBin = new File(mTempRoot, "broken-aapt2");
        ProjectManagerAndScaffolder.writeText(fakeBin, "not-an-elf");
        assertFalse(GlobalResourceCacheManager.isBinaryRunnable(fakeBin, "version"));

        // 3. sdkmanager runs through `sh` (prevents exit code 126 on Termux)
        File sdkRoot = new File(mCacheRoot, "android-sdk");
        File sdkMgr = new File(sdkRoot, "cmdline-tools/latest/bin/sdkmanager");
        String sdkCmd = ResourceDownloaderAndProvisioner.DefaultTermuxHttpTransport.buildSdkManagerInstallCommand(sdkMgr, sdkRoot, "ndk;29.0.14206865");
        assertTrue(sdkCmd.contains("sh \"" + sdkMgr.getAbsolutePath() + "\""));

        // 4. NDK storage dir aligns with android-sdk/ndk/<ver> and probes cleanly
        File ndkDir = mCache.getStorageDirForType("ndk", "29.0.14206865");
        assertTrue(ndkDir.getAbsolutePath().endsWith("android-sdk/ndk/29.0.14206865"));
        ProjectManagerAndScaffolder.writeText(new File(ndkDir, "source.properties"), "Pkg.Desc = Android NDK\nPkg.Revision = 29.0.14206865\n");
        assertTrue(mCache.classifyRequirement("ndk", "Android NDK", "29.0.14206865", "").isReusable());

        // 5. Real Gradle offline guard stays false until modules-2 actually contains AGP JAR
        File gradleHome = new File(mCacheRoot, "gradle");
        JSONObject mf = new JSONObject().put("android_gradle_plugin", new JSONObject().put("required_version", "8.13.2"));
        assertFalse(ApkBuildOrchestrator.RealTermuxGradleCompiler.hasCachedGradleArtifacts(gradleHome.getAbsolutePath(), mf));
        File agpJar = new File(gradleHome, "caches/modules-2/files-2.1/com.android.tools.build/gradle/8.13.2/hash123/gradle-8.13.2.jar");
        ProjectManagerAndScaffolder.writeText(agpJar, "dummy-jar-bytes");
        assertTrue(ApkBuildOrchestrator.RealTermuxGradleCompiler.hasCachedGradleArtifacts(gradleHome.getAbsolutePath(), mf));

        // 6. Offline transitive cache-miss detector triggers online auto-retry
        assertTrue(ApkBuildOrchestrator.RealTermuxGradleCompiler.isOfflineCacheMissFailure(
            "Could not download window-1.0.0.aar: No cached version available for offline mode"));
        assertFalse(ApkBuildOrchestrator.RealTermuxGradleCompiler.isOfflineCacheMissFailure("Compilation error in Main.java"));

        // 7. x86_64 ELF detection & NDK llvm-strip ARM64 bridging
        File fakeX86Strip = new File(mTempRoot, "ndk/29.0.14206865/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip");
        fakeX86Strip.getParentFile().mkdirs();
        byte[] x86ElfHdr = new byte[24];
        x86ElfHdr[0] = 0x7f; x86ElfHdr[1] = 0x45; x86ElfHdr[2] = 0x4c; x86ElfHdr[3] = 0x46;
        x86ElfHdr[18] = 62; x86ElfHdr[19] = 0; // EM_X86_64
        try (FileOutputStream fos = new FileOutputStream(fakeX86Strip)) { fos.write(x86ElfHdr); }
        File fakeNativeStrip = new File(mTempRoot, "bin/llvm-strip");
        ProjectManagerAndScaffolder.writeText(fakeNativeStrip, "#!/bin/sh\nexit 0\n");
        assertTrue(ApkBuildOrchestrator.RealTermuxGradleCompiler.isX86_64Elf(fakeX86Strip));
        assertTrue(ApkBuildOrchestrator.RealTermuxGradleCompiler.bridgeArm64NdkStripBinary(fakeX86Strip, fakeNativeStrip, "/bin/sh"));
        assertFalse(ApkBuildOrchestrator.RealTermuxGradleCompiler.isX86_64Elf(fakeX86Strip));
        assertTrue(new File(fakeX86Strip.getParentFile(), "llvm-strip.x86_64.bak").isFile());
    }

    @Test
    public void test12_fullEndToEndLogReadAndWhatWentWrongExtraction() throws Exception {
        String sampleLog = "[PIPELINE] Analyzing project: DemoApp\n"
            + "[GRADLE] > Task :app:compileDebugJavaWithJavac FAILED\n"
            + "[GRADLE] /tmp/Demo/MainActivity.java:42: error: cannot find symbol\n"
            + "[GRADLE]     fooBar();\n"
            + "[GRADLE]     ^\n"
            + "[GRADLE] FAILURE: Build failed with an exception.\n"
            + "[GRADLE] * What went wrong:\n"
            + "[GRADLE] Execution failed for task ':app:compileDebugJavaWithJavac'.\n"
            + "[GRADLE] > Compilation failed; see the compiler output below.\n"
            + "[GRADLE] BUILD FAILED in 14s\n";

        File logFile = new File(mTempRoot, "sample_build.log");
        ProjectManagerAndScaffolder.writeText(logFile, sampleLog);

        String fullRead = ApkBuildOrchestrator.readFullLogEndToEnd(logFile);
        assertEquals(sampleLog, fullRead);

        String extracted = ApkBuildOrchestrator.extractWhatWentWrong(fullRead, "Gradle task failed");
        assertTrue(extracted.contains("MainActivity.java:42: error: cannot find symbol"));
        assertTrue(extracted.contains("FAILURE: Build failed with an exception."));
        assertTrue(extracted.contains("* What went wrong:"));
        assertTrue(extracted.contains("BUILD FAILED in 14s"));
    }

    @Test
    public void test13_builtArtifactAlwaysIncludesTimestamp() throws Exception {
        long sampleMs = 1766084400000L;
        String stampedApk = ApkBuildOrchestrator.buildTimestampedArtifactName("app-debug.apk", "apk", sampleMs);
        assertTrue("Expected timestamped APK filename, got: " + stampedApk,
            stampedApk.matches("^app-debug_\\d{8}_\\d{6}\\.apk$"));

        String stampedAab = ApkBuildOrchestrator.buildTimestampedArtifactName("app-release.aab", "aab", sampleMs);
        assertTrue("Expected timestamped AAB filename, got: " + stampedAab,
            stampedAab.matches("^app-release_\\d{8}_\\d{6}\\.aab$"));

        // Must not double-stamp an already-timestamped Gradle output filename
        String alreadyStamped = "termux-all-in-one_apt-android-7-debug_universal_20261218_110523.apk";
        assertEquals(alreadyStamped,
            ApkBuildOrchestrator.buildTimestampedArtifactName(alreadyStamped, "apk", sampleMs));

        // End-to-end build produces a timestamped APK on disk with build_timestamp metadata
        AtomicInteger downloads = new AtomicInteger(0);
        ResourceDownloaderAndProvisioner prov = new ResourceDownloaderAndProvisioner(mDb, mCache, createRecordingTransport(downloads, 0), 0);
        ApkBuildOrchestrator orch = new ApkBuildOrchestrator(mCtx, mDb, mCache, prov, mSigning, createMockGradleBackend(null, null));

        JSONObject proj = mProjects.createProject(ApkBuilderDatabaseHelper.DEFAULT_OWNER_ID, "TimestampApp", "com.test.ts", "kotlin", "xml", "kotlin_xml", null);
        JSONObject job = orch.runBuildSynchronously(ApkBuilderDatabaseHelper.DEFAULT_OWNER_ID, proj.getString("id"), "debug", "apk");
        assertEquals("SUCCESS", job.getString("status"));

        List<JSONObject> arts = mDb.listArtifacts(proj.getString("id"), ApkBuilderDatabaseHelper.DEFAULT_OWNER_ID);
        assertEquals(1, arts.size());
        File artFile = new File(arts.get(0).getString("storage_location"));
        assertTrue("Built APK filename must include timestamp: " + artFile.getName(),
            artFile.getName().matches("^.+_\\d{8}_\\d{6}\\.apk$"));
        JSONObject meta = arts.get(0).getJSONObject("metadata");
        assertFalse(meta.optString("build_timestamp", "").isEmpty());
        assertTrue(meta.optLong("build_timestamp_ms", 0L) > 0L);
    }

    @Test
    public void test14_artifactRenameAndDeleteManagement() throws Exception {
        // 1. Filename sanitization preserves extension and blocks path traversal
        assertEquals("My_Release_v2.apk",
            ApkSigningAndAnalyzerManager.sanitizeArtifactFileName("../evil/My Release v2", "apk"));
        assertEquals("StoreBundle_20261218.aab",
            ApkSigningAndAnalyzerManager.sanitizeArtifactFileName("StoreBundle_20261218.apk", "aab"));

        // 2. Build an artifact, rename it on disk + DB, then delete it cleanly
        AtomicInteger downloads = new AtomicInteger(0);
        ResourceDownloaderAndProvisioner prov = new ResourceDownloaderAndProvisioner(mDb, mCache, createRecordingTransport(downloads, 0), 0);
        ApkBuildOrchestrator orch = new ApkBuildOrchestrator(mCtx, mDb, mCache, prov, mSigning, createMockGradleBackend(null, null));

        JSONObject proj = mProjects.createProject(ApkBuilderDatabaseHelper.DEFAULT_OWNER_ID, "ManageApkApp", "com.test.manage", "kotlin", "xml", "kotlin_xml", null);
        JSONObject job = orch.runBuildSynchronously(ApkBuilderDatabaseHelper.DEFAULT_OWNER_ID, proj.getString("id"), "debug", "apk");
        assertEquals("SUCCESS", job.getString("status"));

        List<JSONObject> arts = mDb.listArtifacts(proj.getString("id"), ApkBuilderDatabaseHelper.DEFAULT_OWNER_ID);
        assertEquals(1, arts.size());
        String artId = arts.get(0).getString("id");
        File origFile = new File(arts.get(0).getString("storage_location"));
        assertTrue(origFile.isFile());

        // Rename
        JSONObject renamed = mSigning.renameArtifact(artId, ApkBuilderDatabaseHelper.DEFAULT_OWNER_ID, "CustomBuild_v1.2");
        File renamedFile = new File(renamed.getString("storage_location"));
        assertEquals("CustomBuild_v1.2.apk", renamedFile.getName());
        assertEquals("CustomBuild_v1.2.apk", renamed.getJSONObject("metadata").getString("file_name"));
        assertTrue(renamedFile.isFile());
        assertFalse(origFile.exists());

        // Delete
        JSONObject delRes = mSigning.deleteArtifact(artId, ApkBuilderDatabaseHelper.DEFAULT_OWNER_ID);
        assertTrue(delRes.getBoolean("ok"));
        assertFalse(renamedFile.exists());
        assertNull(mDb.getArtifact(artId, ApkBuilderDatabaseHelper.DEFAULT_OWNER_ID));
        assertTrue(mDb.listArtifacts(proj.getString("id"), ApkBuilderDatabaseHelper.DEFAULT_OWNER_ID).isEmpty());
    }

    @Test
    public void test15_backgroundBuildActiveSnapshotAndNonDaemonSurvival() throws Exception {
        java.util.concurrent.CountDownLatch compileStarted = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch allowFinish = new java.util.concurrent.CountDownLatch(1);
        AtomicInteger downloads = new AtomicInteger(0);
        ResourceDownloaderAndProvisioner prov = new ResourceDownloaderAndProvisioner(mDb, mCache, createRecordingTransport(downloads, 0), 0);

        ApkBuildOrchestrator.GradleCompilerBackend slowBackend = (jobId, projectDir, buildType, outputFormat, manifest, env, offline, cancelFlag, logSink) -> {
            assertFalse("Background compile worker must run on a non-daemon thread", Thread.currentThread().isDaemon());
            logSink.log("GRADLE", "Running background compilation...");
            compileStarted.countDown();
            allowFinish.await(5, java.util.concurrent.TimeUnit.SECONDS);
            return createMockGradleBackend(null, null).compile(jobId, projectDir, buildType, outputFormat, manifest, env, offline, cancelFlag, logSink);
        };

        ApkBuildOrchestrator orch = new ApkBuildOrchestrator(mCtx, mDb, mCache, prov, mSigning, slowBackend);
        JSONObject proj = mProjects.createProject(ApkBuilderDatabaseHelper.DEFAULT_OWNER_ID, "BgBuildApp", "com.test.bg", "kotlin", "xml", "kotlin_xml", null);
        JSONObject started = orch.startBuildAsync(ApkBuilderDatabaseHelper.DEFAULT_OWNER_ID, proj.getString("id"), "debug", "apk");
        String jobId = started.getString("build_job_id");

        assertTrue("Background compile should start", compileStarted.await(10, java.util.concurrent.TimeUnit.SECONDS));
        assertTrue(orch.hasActiveBuilds());
        List<JSONObject> snaps = orch.getActiveBuildSnapshots();
        assertEquals(1, snaps.size());
        assertEquals(jobId, snaps.get(0).getString("build_job_id"));
        assertEquals("BgBuildApp", snaps.get(0).getString("project_name"));
        assertTrue(snaps.get(0).getBoolean("is_running"));

        allowFinish.countDown();
        long deadline = System.currentTimeMillis() + 10_000L;
        while (orch.hasActiveBuilds() && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
        assertFalse(orch.hasActiveBuilds());
        assertEquals("SUCCESS", mDb.getBuildJob(jobId).getString("status"));
    }

    @Test
    public void test16_stalledBackgroundSseListenerNeverPausesBuild() throws Exception {
        // Simulate a frozen background WebView whose SSE socket blocks inside onEvent()
        java.util.concurrent.CountDownLatch unblockStalledListener = new java.util.concurrent.CountDownLatch(1);
        BuildEventBus.EventListener stalledListener = (eventType, payload) -> {
            try {
                unblockStalledListener.await(15, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
            }
        };
        BuildEventBus.subscribe(stalledListener);
        try {
            AtomicInteger downloads = new AtomicInteger(0);
            ResourceDownloaderAndProvisioner prov = new ResourceDownloaderAndProvisioner(mDb, mCache, createRecordingTransport(downloads, 0), 0);
            ApkBuildOrchestrator.GradleCompilerBackend noisyBackend = (jobId, projectDir, buildType, outputFormat, manifest, env, offline, cancelFlag, logSink) -> {
                for (int i = 1; i <= 400; i++) {
                    logSink.log("GRADLE", "[" + i + "/400] Building C object file_" + i + ".c.o");
                }
                return createMockGradleBackend(null, null).compile(jobId, projectDir, buildType, outputFormat, manifest, env, offline, cancelFlag, logSink);
            };

            ApkBuildOrchestrator orch = new ApkBuildOrchestrator(mCtx, mDb, mCache, prov, mSigning, noisyBackend);
            JSONObject proj = mProjects.createProject(ApkBuilderDatabaseHelper.DEFAULT_OWNER_ID, "NoStallApp", "com.test.nostall", "kotlin", "xml", "kotlin_xml", null);
            long t0 = System.currentTimeMillis();
            JSONObject job = orch.runBuildSynchronously(ApkBuilderDatabaseHelper.DEFAULT_OWNER_ID, proj.getString("id"), "debug", "apk");
            long elapsedMs = System.currentTimeMillis() - t0;

            assertEquals("SUCCESS", job.getString("status"));
            assertTrue("Build must not stall behind a blocked SSE listener (took " + elapsedMs + "ms)", elapsedMs < 8_000L);
            String fullLog = orch.readBuildLog(job.getString("id"));
            assertTrue(fullLog.contains("[1/400] Building C object file_1.c.o"));
            assertTrue(fullLog.contains("[400/400] Building C object file_400.c.o"));
        } finally {
            unblockStalledListener.countDown();
            BuildEventBus.unsubscribe(stalledListener);
        }
    }

    @Test
    public void test17_arm64ObjcopyAndCmakeBridgingAndAppScopedTask() throws Exception {
        // 1. Multi-module projects with app/build.gradle must scope task to :app:
        File multiMod = new File(mTempRoot, "multi_mod_proj");
        ProjectManagerAndScaffolder.writeText(new File(multiMod, "app/build.gradle"), "plugins { id 'com.android.application' }\n");
        assertEquals(":app:assembleRelease", ApkBuildOrchestrator.RealTermuxGradleCompiler.resolveGradleBuildTask(multiMod, "release", "apk"));
        assertEquals(":app:bundleRelease", ApkBuildOrchestrator.RealTermuxGradleCompiler.resolveGradleBuildTask(multiMod, "release", "aab"));
        assertEquals(":app:assembleDebug", ApkBuildOrchestrator.RealTermuxGradleCompiler.resolveGradleBuildTask(multiMod, "debug", "apk"));

        // 2. Single-module root projects without app/build.gradle use unscoped task
        File singleMod = new File(mTempRoot, "single_mod_proj");
        singleMod.mkdirs();
        assertEquals("assembleRelease", ApkBuildOrchestrator.RealTermuxGradleCompiler.resolveGradleBuildTask(singleMod, "release", "apk"));

        // 3. Bridge x86_64 NDK llvm-objcopy + llvm-strip AND SDK cmake + ninja
        File fakeSdk = new File(mTempRoot, "fake_sdk");
        File fakeNativeBin = new File(mTempRoot, "fake_termux_bin");
        byte[] x86Elf = new byte[24];
        x86Elf[0] = 0x7f; x86Elf[1] = 0x45; x86Elf[2] = 0x4c; x86Elf[3] = 0x46;
        x86Elf[18] = 62; x86Elf[19] = 0;

        File ndkObjcopy = new File(fakeSdk, "ndk/29.0.14206865/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-objcopy");
        File ndkStrip = new File(fakeSdk, "ndk/29.0.14206865/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip");
        File sdkCmake = new File(fakeSdk, "cmake/3.22.1/bin/cmake");
        File sdkNinja = new File(fakeSdk, "cmake/3.22.1/bin/ninja");
        for (File f : new File[]{ndkObjcopy, ndkStrip, sdkCmake, sdkNinja}) {
            f.getParentFile().mkdirs();
            try (FileOutputStream fos = new FileOutputStream(f)) { fos.write(x86Elf); }
        }
        for (String name : new String[]{"llvm-objcopy", "llvm-strip", "cmake", "ninja"}) {
            ProjectManagerAndScaffolder.writeText(new File(fakeNativeBin, name), "#!/bin/sh\nexit 0\n");
        }

        int bridged = ApkBuildOrchestrator.RealTermuxGradleCompiler.bridgeArm64SdkAndNdkTools(fakeSdk, fakeNativeBin, "/bin/sh", null);
        assertEquals(4, bridged);
        assertFalse(ApkBuildOrchestrator.RealTermuxGradleCompiler.isX86_64Elf(ndkObjcopy));
        assertFalse(ApkBuildOrchestrator.RealTermuxGradleCompiler.isX86_64Elf(ndkStrip));
        assertFalse(ApkBuildOrchestrator.RealTermuxGradleCompiler.isX86_64Elf(sdkCmake));
        assertFalse(ApkBuildOrchestrator.RealTermuxGradleCompiler.isX86_64Elf(sdkNinja));
        assertTrue(new File(ndkObjcopy.getParentFile(), "llvm-objcopy.x86_64.bak").isFile());
        assertTrue(new File(sdkCmake.getParentFile(), "cmake.x86_64.bak").isFile());
    }

    @Test
    public void test18_githubIntegrationAllTenAcceptanceCriteria() throws Exception {
        final String validTokenA = "ghp_ValidTestTokenUserA_1234567890";
        final String validTokenB = "ghp_ValidTestTokenUserB_0987654321";
        final AtomicInteger blobUploads = new AtomicInteger(0);
        final AtomicInteger treeCreations = new AtomicInteger(0);
        final List<JSONObject> pushedCommits = new java.util.concurrent.CopyOnWriteArrayList<>();
        final String[] headShaRef = new String[]{"1111111111111111111111111111111111111111"};

        GitHubIntegrationManager.GitHubHttpClient mockGh = new GitHubIntegrationManager.GitHubHttpClient() {
            @NonNull
            @Override
            public GitHubIntegrationManager.HttpResponse request(@NonNull String method, @NonNull String apiPath,
                                                                 @NonNull String token, String jsonBody) {
                Map<String, String> hdrs = new java.util.HashMap<>();
                hdrs.put("x-oauth-scopes", "repo");
                if ("ghp_RateLimitedToken_000000".equals(token)) {
                    hdrs.put("x-ratelimit-remaining", "0");
                    hdrs.put("x-ratelimit-reset", String.valueOf((System.currentTimeMillis() / 1000L) + 600L));
                    return new GitHubIntegrationManager.HttpResponse(403, "{\"message\":\"API rate limit exceeded\"}", hdrs);
                }
                if (!validTokenA.equals(token) && !validTokenB.equals(token)) {
                    return new GitHubIntegrationManager.HttpResponse(401, "{\"message\":\"Bad credentials\"}", hdrs);
                }
                String userLogin = validTokenA.equals(token) ? "alice_dev" : "bob_dev";
                if ("GET".equals(method) && "/user".equals(apiPath)) {
                    return new GitHubIntegrationManager.HttpResponse(200,
                        "{\"login\":\"" + userLogin + "\",\"name\":\"Test Dev\",\"email\":\"" + userLogin + "@example.com\"}", hdrs);
                }
                if ("GET".equals(method) && apiPath.startsWith("/user/repos")) {
                    if (apiPath.contains("page=1")) {
                        return new GitHubIntegrationManager.HttpResponse(200,
                            "[{\"id\":101,\"full_name\":\"" + userLogin + "/android-app\",\"owner\":{\"login\":\"" + userLogin + "\"},"
                            + "\"name\":\"android-app\",\"html_url\":\"https://github.com/" + userLogin + "/android-app\","
                            + "\"default_branch\":\"main\",\"private\":true,\"description\":\"Demo repo\",\"permissions\":{\"push\":true}}]", hdrs);
                    }
                    return new GitHubIntegrationManager.HttpResponse(200, "[]", hdrs);
                }
                if ("GET".equals(method) && apiPath.equals("/repos/alice_dev/android-app")) {
                    return new GitHubIntegrationManager.HttpResponse(200,
                        "{\"full_name\":\"alice_dev/android-app\",\"default_branch\":\"main\",\"private\":true,"
                        + "\"html_url\":\"https://github.com/alice_dev/android-app\",\"permissions\":{\"push\":true}}", hdrs);
                }
                if ("GET".equals(method) && apiPath.startsWith("/repos/alice_dev/android-app/branches?")) {
                    return new GitHubIntegrationManager.HttpResponse(200,
                        "[{\"name\":\"main\",\"commit\":{\"sha\":\"" + headShaRef[0] + "\"},\"protected\":false},"
                        + "{\"name\":\"develop\",\"commit\":{\"sha\":\"" + headShaRef[0] + "\"},\"protected\":false}]", hdrs);
                }
                if ("GET".equals(method) && apiPath.equals("/repos/alice_dev/android-app/branches/main")) {
                    return new GitHubIntegrationManager.HttpResponse(200,
                        "{\"name\":\"main\",\"commit\":{\"sha\":\"" + headShaRef[0] + "\"}}", hdrs);
                }
                if ("GET".equals(method) && apiPath.equals("/repos/alice_dev/android-app/branches/missing-branch")) {
                    return new GitHubIntegrationManager.HttpResponse(404, "{\"message\":\"Branch not found\"}", hdrs);
                }
                if ("GET".equals(method) && apiPath.equals("/repos/alice_dev/android-app/git/ref/heads/main")) {
                    return new GitHubIntegrationManager.HttpResponse(200,
                        "{\"ref\":\"refs/heads/main\",\"object\":{\"sha\":\"" + headShaRef[0] + "\"}}", hdrs);
                }
                if ("GET".equals(method) && apiPath.startsWith("/repos/alice_dev/android-app/git/commits/")) {
                    return new GitHubIntegrationManager.HttpResponse(200,
                        "{\"sha\":\"" + headShaRef[0] + "\",\"tree\":{\"sha\":\"2222222222222222222222222222222222222222\"}}", hdrs);
                }
                if ("POST".equals(method) && apiPath.equals("/repos/alice_dev/android-app/git/trees")) {
                    int n = treeCreations.incrementAndGet();
                    return new GitHubIntegrationManager.HttpResponse(201,
                        "{\"sha\":\"33333333333333333333333333333333333333" + String.format(java.util.Locale.US, "%02d", n) + "\"}", hdrs);
                }
                if ("POST".equals(method) && apiPath.equals("/repos/alice_dev/android-app/git/commits")) {
                    String newSha = "abcdef1234567890abcdef1234567890abcdef" + String.format(java.util.Locale.US, "%02d", pushedCommits.size() + 1);
                    try {
                        JSONObject req = new JSONObject(jsonBody != null ? jsonBody : "{}");
                        JSONObject rec = new JSONObject();
                        rec.put("sha", newSha);
                        rec.put("html_url", "https://github.com/alice_dev/android-app/commit/" + newSha);
                        JSONObject cObj = new JSONObject();
                        cObj.put("message", req.optString("message", ""));
                        cObj.put("author", req.optJSONObject("author") != null ? req.optJSONObject("author")
                            : new JSONObject().put("name", "Alice").put("email", "alice@example.com").put("date", "2026-12-18T12:00:00Z"));
                        rec.put("commit", cObj);
                        pushedCommits.add(0, rec);
                    } catch (Exception ignored) {}
                    return new GitHubIntegrationManager.HttpResponse(201, "{\"sha\":\"" + newSha + "\"}", hdrs);
                }
                if ("PATCH".equals(method) && apiPath.equals("/repos/alice_dev/android-app/git/refs/heads/main")) {
                    try {
                        headShaRef[0] = new JSONObject(jsonBody).optString("sha", headShaRef[0]);
                    } catch (Exception ignored) {}
                    return new GitHubIntegrationManager.HttpResponse(200, "{\"ref\":\"refs/heads/main\"}", hdrs);
                }
                if ("GET".equals(method) && apiPath.startsWith("/repos/alice_dev/android-app/commits")) {
                    return new GitHubIntegrationManager.HttpResponse(200, new org.json.JSONArray(pushedCommits).toString(), hdrs);
                }
                return new GitHubIntegrationManager.HttpResponse(404, "{\"message\":\"Not Found\"}", hdrs);
            }

            @NonNull
            @Override
            public GitHubIntegrationManager.HttpResponse uploadFileBlob(@NonNull String owner, @NonNull String repo,
                                                                        @NonNull String token, @NonNull File file) {
                int idx = blobUploads.incrementAndGet();
                Map<String, String> hdrs = new java.util.HashMap<>();
                return new GitHubIntegrationManager.HttpResponse(201,
                    "{\"sha\":\"bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb" + String.format(java.util.Locale.US, "%08d", idx) + "\"}", hdrs);
            }
        };

        GitHubIntegrationManager gh = new GitHubIntegrationManager(mCtx, mDb, mProjects, mKeysRoot, mockGh);

        // 1. Save GitHub config (encrypted at rest, masked in public response, never exposing raw token)
        JSONObject saveRes = gh.saveConfig("user_alice", new JSONObject()
            .put("access_token", validTokenA)
            .put("repo_url", "https://github.com/alice_dev/android-app")
            .put("branch", "main")
            .put("author_name", "Alice Dev")
            .put("author_email", "alice@example.com"));
        assertTrue(saveRes.getBoolean("ok"));
        JSONObject pubCfg = saveRes.getJSONObject("config");
        assertTrue(pubCfg.getBoolean("connected"));
        assertTrue(pubCfg.getBoolean("has_token"));
        assertFalse(saveRes.toString().contains(validTokenA));
        assertTrue(pubCfg.getString("token_masked").contains("••••"));
        assertEquals("alice_dev", pubCfg.getString("repo_owner"));
        assertEquals("android-app", pubCfg.getString("repo_name"));

        JSONObject rawDb = mDb.getGithubConfigRaw("user_alice");
        assertNotNull(rawDb);
        assertFalse(rawDb.getString("token_encrypted").isEmpty());
        assertFalse(rawDb.toString().contains(validTokenA));

        // 2. Test GitHub connection (valid token + repo + branch)
        JSONObject testOk = gh.testConnection("user_alice", null);
        assertTrue(testOk.getBoolean("ok"));
        assertTrue(testOk.getBoolean("token_valid"));
        assertEquals("alice_dev", testOk.getString("authenticated_username"));
        assertTrue(testOk.getBoolean("repository_accessible"));
        assertTrue(testOk.getBoolean("branch_exists"));

        // 3. Invalid token & rate-limit return meaningful errors
        JSONObject badTok = gh.testConnection("user_alice", new JSONObject().put("access_token", "ghp_InvalidToken_999999"));
        assertFalse(badTok.getBoolean("ok"));
        assertEquals("INVALID_TOKEN", badTok.getString("error_code"));
        assertFalse(badTok.toString().contains("ghp_InvalidToken_999999"));

        JSONObject rateLim = gh.testConnection("user_alice", new JSONObject().put("access_token", "ghp_RateLimitedToken_000000"));
        assertFalse(rateLim.getBoolean("ok"));
        assertEquals("RATE_LIMITED", rateLim.getString("error_code"));

        // 4 & 5. Retrieve repositories, repository details & branches
        JSONObject reposRes = gh.listRepositories("user_alice", "");
        assertTrue(reposRes.getBoolean("ok"));
        assertEquals(1, reposRes.getJSONArray("repositories").length());
        JSONObject repoDetails = gh.getRepositoryDetails("user_alice", "alice_dev", "android-app", "main");
        assertEquals(2, repoDetails.getJSONArray("branches").length());

        // 6 & 7. Commit & push 420+ files (verifies NO file count cap & batched tree creation)
        JSONObject proj = mProjects.createProject("user_alice", "GitHubDemo", "com.test.gh", "kotlin", "xml", "kotlin_xml", null);
        File projDir = new File(proj.getString("source_location"));
        for (int i = 0; i < 415; i++) {
            ProjectManagerAndScaffolder.writeText(new File(projDir, "src/generated/File" + i + ".kt"), "val x" + i + " = " + i + "\n");
        }
        JSONObject pushRes = gh.commitAndPushSynchronously("user_alice", new JSONObject()
            .put("project_id", proj.getString("id"))
            .put("stage_all", true)
            .put("commit_message", "Initial full project push"));
        assertTrue(pushRes.getBoolean("ok"));
        assertTrue("Expected >415 files committed with no cap", pushRes.getInt("files_committed") > 415);
        assertTrue("Expected multi-batch tree creation (>1 batch for >400 files)", treeCreations.get() >= 2);
        assertEquals(pushRes.getInt("files_committed"),
            pushRes.getInt("files_inlined") + pushRes.getInt("files_blob_uploaded"));
        assertTrue("Expected UTF-8 Kotlin files to be inlined directly into Git trees", pushRes.getInt("files_inlined") >= 415);
        assertTrue(pushRes.getString("commit_url").startsWith("https://github.com/alice_dev/android-app/commit/"));

        // 8. Commit history displays the pushed commit
        JSONObject histRes = gh.listCommits("user_alice", "alice_dev", "android-app", "main", 10);
        assertTrue(histRes.getBoolean("ok"));
        assertEquals(1, histRes.getJSONArray("commits").length());
        assertEquals("Initial full project push", histRes.getJSONArray("commits").getJSONObject(0).getString("subject"));

        // 10. Multi-user isolation: user_bob cannot see or use user_alice's GitHub config
        JSONObject bobCfg = gh.getPublicConfig("user_bob").getJSONObject("config");
        assertFalse(bobCfg.getBoolean("connected"));
        assertFalse(bobCfg.getBoolean("has_token"));
        assertEquals("", bobCfg.getString("repo_name"));
        gh.saveConfig("user_bob", new JSONObject().put("access_token", validTokenB).put("repo_owner", "bob_dev").put("repo_name", "android-app"));
        assertEquals("bob_dev", gh.getPublicConfig("user_bob").getJSONObject("config").getString("repo_owner"));
        assertEquals("alice_dev", gh.getPublicConfig("user_alice").getJSONObject("config").getString("repo_owner"));

        // 9. Disconnecting user_alice wipes stored credentials securely without affecting user_bob
        JSONObject discRes = gh.disconnect("user_alice");
        assertTrue(discRes.getBoolean("disconnected"));
        assertFalse(gh.getPublicConfig("user_alice").getJSONObject("config").getBoolean("has_token"));
        org.junit.Assert.assertNull(mDb.getGithubConfigRaw("user_alice"));
        assertTrue(gh.getPublicConfig("user_bob").getJSONObject("config").getBoolean("has_token"));
    }

    @Test
    public void test19_githubAutoDetectOwnerNameAndUnifiedSync() throws Exception {
        // 1. Verify URL parser handles HTTPS, SSH, auth HTTPS, and owner/repo shorthand
        assertEquals("octo-org", GitHubIntegrationManager.parseRepoFromUrl("git@github.com:octo-org/my-app.git")[0]);
        assertEquals("my-app", GitHubIntegrationManager.parseRepoFromUrl("git@github.com:octo-org/my-app.git")[1]);
        assertEquals("octo-org", GitHubIntegrationManager.parseRepoFromUrl("ssh://git@github.com/octo-org/my-app.git")[0]);
        assertEquals("my-app", GitHubIntegrationManager.parseRepoFromUrl("https://token@github.com/octo-org/my-app.git")[1]);
        assertEquals("octo-org", GitHubIntegrationManager.parseRepoFromUrl("octo-org/my-app")[0]);

        // 2. Auto-detect owner, repo name & branch from project .git/config and .git/HEAD
        JSONObject projA = mProjects.createProject("user_sync", "MyCoolApp", "com.test.cool", "kotlin", "xml", "kotlin_xml", null);
        File dirA = new File(projA.getString("source_location"));
        ProjectManagerAndScaffolder.writeText(new File(dirA, ".git/config"),
            "[core]\n\trepositoryformatversion = 0\n[remote \"origin\"]\n\turl = git@github.com:auto_owner/cool-android-repo.git\n");
        ProjectManagerAndScaffolder.writeText(new File(dirA, ".git/HEAD"), "ref: refs/heads/develop\n");

        JSONObject detectedLocal = GitHubIntegrationManager.detectGitHubRepoFromProject(projA);
        assertNotNull(detectedLocal);
        assertEquals("git_config", detectedLocal.getString("source"));
        assertEquals("auto_owner", detectedLocal.getString("repo_owner"));
        assertEquals("cool-android-repo", detectedLocal.getString("repo_name"));
        assertEquals("develop", detectedLocal.getString("branch"));

        // 3. Unified syncWorkspace auto-detects from GitHub API when no .git/config exists
        JSONObject projB = mProjects.createProject("user_sync", "termux_all_in_one", "com.test.termux", "java", "xml", "kotlin_xml", null);
        final String tok = "ghp_AutoDetectSyncToken_1234567890";
        GitHubIntegrationManager.GitHubHttpClient mockSyncHttp = new GitHubIntegrationManager.GitHubHttpClient() {
            @NonNull
            @Override
            public GitHubIntegrationManager.HttpResponse request(@NonNull String method, @NonNull String apiPath,
                                                                 @NonNull String token, String jsonBody) {
                Map<String, String> hdrs = new java.util.HashMap<>();
                if (!tok.equals(token)) return new GitHubIntegrationManager.HttpResponse(401, "{\"message\":\"Bad credentials\"}", hdrs);
                if ("GET".equals(method) && "/user".equals(apiPath)) {
                    return new GitHubIntegrationManager.HttpResponse(200,
                        "{\"login\":\"sync_owner\",\"name\":\"Sync Developer\",\"email\":\"sync@example.com\"}", hdrs);
                }
                if ("GET".equals(method) && apiPath.startsWith("/user/repos")) {
                    if (apiPath.contains("page=1")) {
                        return new GitHubIntegrationManager.HttpResponse(200,
                            "[{\"id\":1,\"full_name\":\"sync_owner/termux-all-in-one\",\"owner\":{\"login\":\"sync_owner\"},"
                            + "\"name\":\"termux-all-in-one\",\"html_url\":\"https://github.com/sync_owner/termux-all-in-one\","
                            + "\"default_branch\":\"main\",\"private\":false,\"permissions\":{\"push\":true}}]", hdrs);
                    }
                    return new GitHubIntegrationManager.HttpResponse(200, "[]", hdrs);
                }
                if ("GET".equals(method) && apiPath.equals("/repos/sync_owner/termux-all-in-one")) {
                    return new GitHubIntegrationManager.HttpResponse(200,
                        "{\"full_name\":\"sync_owner/termux-all-in-one\",\"default_branch\":\"main\",\"private\":false,"
                        + "\"html_url\":\"https://github.com/sync_owner/termux-all-in-one\",\"permissions\":{\"push\":true}}", hdrs);
                }
                if ("GET".equals(method) && apiPath.startsWith("/repos/sync_owner/termux-all-in-one/branches")) {
                    return new GitHubIntegrationManager.HttpResponse(200,
                        "[{\"name\":\"main\",\"commit\":{\"sha\":\"9999999999999999999999999999999999999999\"},\"protected\":false}]", hdrs);
                }
                if ("GET".equals(method) && apiPath.startsWith("/repos/sync_owner/termux-all-in-one/commits")) {
                    return new GitHubIntegrationManager.HttpResponse(200,
                        "[{\"sha\":\"9999999999999999999999999999999999999999\",\"html_url\":\"https://github.com/sync_owner/termux-all-in-one/commit/9999999\","
                        + "\"commit\":{\"message\":\"Initial sync\",\"author\":{\"name\":\"Sync Developer\",\"date\":\"2026-12-18T22:00:00Z\"}}}]", hdrs);
                }
                return new GitHubIntegrationManager.HttpResponse(404, "{\"message\":\"Not Found\"}", hdrs);
            }

            @NonNull
            @Override
            public GitHubIntegrationManager.HttpResponse uploadFileBlob(@NonNull String owner, @NonNull String repo,
                                                                        @NonNull String token, @NonNull File file) {
                return new GitHubIntegrationManager.HttpResponse(201, "{\"sha\":\"1234567890123456789012345678901234567890\"}", new java.util.HashMap<>());
            }
        };

        GitHubIntegrationManager gh = new GitHubIntegrationManager(mCtx, mDb, mProjects, mKeysRoot, mockSyncHttp);
        // Save ONLY the PAT (no owner, no repo name, no username) -> unified sync auto-detects everything!
        JSONObject synced = gh.saveConfig("user_sync", new JSONObject()
            .put("access_token", tok)
            .put("project_id", projB.getString("id")));
        assertTrue(synced.getBoolean("ok"));
        JSONObject cfg = synced.getJSONObject("config");
        assertEquals("sync_owner", cfg.getString("github_username"));
        assertEquals("sync_owner", cfg.getString("repo_owner"));
        assertEquals("termux-all-in-one", cfg.getString("repo_name"));
        assertEquals("https://github.com/sync_owner/termux-all-in-one", cfg.getString("repo_url"));
        assertEquals("main", cfg.getString("branch"));
        assertEquals("github_repo_match", synced.getJSONObject("detected").getString("source"));
        assertEquals(1, synced.getJSONArray("repositories").length());
        assertEquals(1, synced.getJSONArray("commits").length());
    }

    @Test
    public void test20_hybridFastPushNativeGitSha1DiffAndParallelRest() throws Exception {
        // 1. Official Git Blob SHA-1 vector: "hello world\n" -> 3b18e512dba79e4c8300dd08aeb37f8e728b8dad
        File vecFile = new File(mTempRoot, "hello.txt");
        ProjectManagerAndScaffolder.writeText(vecFile, "hello world\n");
        assertEquals("3b18e512dba79e4c8300dd08aeb37f8e728b8dad", GitHubIntegrationManager.computeGitBlobSha1(vecFile));

        // 2. Setup project with text files + binary files (containing NUL bytes -> parallel blob upload)
        JSONObject proj = mProjects.createProject("user_fast", "FastPushApp", "com.test.fast", "kotlin", "xml", "kotlin_xml", null);
        File projDir = new File(proj.getString("source_location"));
        File textA = new File(projDir, "src/Same.kt");
        File textB = new File(projDir, "src/Changed.kt");
        ProjectManagerAndScaffolder.writeText(textA, "val unchanged = true\n");
        ProjectManagerAndScaffolder.writeText(textB, "val version = 2\n");
        byte[] binBytes = new byte[]{0x00, 0x01, 0x02, (byte) 0xFF, 0x10, 0x20};
        for (int i = 0; i < 6; i++) {
            File bin = new File(projDir, "assets/bin_" + i + ".dat");
            bin.getParentFile().mkdirs();
            try (FileOutputStream fos = new FileOutputStream(bin)) { fos.write(binBytes); }
        }

        final String shaSame = GitHubIntegrationManager.computeGitBlobSha1(textA);
        final String shaBin = GitHubIntegrationManager.computeGitBlobSha1(new File(projDir, "assets/bin_0.dat"));
        final String tok = "ghp_FastPushTestToken_1234567890";
        final AtomicInteger blobUploads = new AtomicInteger(0);
        final AtomicInteger treeCalls = new AtomicInteger(0);
        final AtomicBoolean remoteHasAllMatching = new AtomicBoolean(false);

        GitHubIntegrationManager.GitHubHttpClient mockFastHttp = new GitHubIntegrationManager.GitHubHttpClient() {
            @NonNull
            @Override
            public GitHubIntegrationManager.HttpResponse request(@NonNull String method, @NonNull String apiPath,
                                                                 @NonNull String token, String jsonBody) {
                Map<String, String> hdrs = new java.util.HashMap<>();
                if ("GET".equals(method) && apiPath.equals("/repos/fast_dev/repo/git/ref/heads/main")) {
                    return new GitHubIntegrationManager.HttpResponse(200,
                        "{\"object\":{\"sha\":\"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\"}}", hdrs);
                }
                if ("GET".equals(method) && apiPath.startsWith("/repos/fast_dev/repo/git/commits/")) {
                    return new GitHubIntegrationManager.HttpResponse(200,
                        "{\"sha\":\"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\",\"tree\":{\"sha\":\"tttttttttttttttttttttttttttttttttttttttt\"}}", hdrs);
                }
                if ("GET".equals(method) && apiPath.startsWith("/repos/fast_dev/repo/git/trees/tttttttttttttttttttttttttttttttttttttttt")) {
                    try {
                        org.json.JSONArray arr = new org.json.JSONArray();
                        arr.put(new JSONObject().put("path", "src/Same.kt").put("type", "blob").put("mode", "100644").put("sha", shaSame));
                        if (remoteHasAllMatching.get()) {
                            arr.put(new JSONObject().put("path", "src/Changed.kt").put("type", "blob").put("mode", "100644")
                                .put("sha", GitHubIntegrationManager.computeGitBlobSha1(textB)));
                            for (int i = 0; i < 6; i++) {
                                arr.put(new JSONObject().put("path", "assets/bin_" + i + ".dat").put("type", "blob").put("mode", "100644").put("sha", shaBin));
                            }
                        }
                        return new GitHubIntegrationManager.HttpResponse(200,
                            new JSONObject().put("truncated", false).put("tree", arr).toString(), hdrs);
                    } catch (Exception ignored) {}
                }
                if ("POST".equals(method) && apiPath.equals("/repos/fast_dev/repo/git/trees")) {
                    treeCalls.incrementAndGet();
                    return new GitHubIntegrationManager.HttpResponse(201, "{\"sha\":\"dddddddddddddddddddddddddddddddddddddddd\"}", hdrs);
                }
                if ("POST".equals(method) && apiPath.equals("/repos/fast_dev/repo/git/commits")) {
                    return new GitHubIntegrationManager.HttpResponse(201, "{\"sha\":\"eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee\"}", hdrs);
                }
                if ("PATCH".equals(method) && apiPath.equals("/repos/fast_dev/repo/git/refs/heads/main")) {
                    return new GitHubIntegrationManager.HttpResponse(200, "{\"ref\":\"refs/heads/main\"}", hdrs);
                }
                return new GitHubIntegrationManager.HttpResponse(404, "{\"message\":\"Not Found\"}", hdrs);
            }

            @NonNull
            @Override
            public GitHubIntegrationManager.HttpResponse uploadFileBlob(@NonNull String owner, @NonNull String repo,
                                                                        @NonNull String token, @NonNull File file) {
                int c = blobUploads.incrementAndGet();
                return new GitHubIntegrationManager.HttpResponse(201,
                    "{\"sha\":\"cccccccccccccccccccccccccccccccc" + String.format(java.util.Locale.US, "%08d", c) + "\"}",
                    new java.util.HashMap<>());
            }
        };

        // 3. Test Smart Parallel REST: skips unchanged src/Same.kt, inlines src/Changed.kt, uploads 6 binaries in parallel
        GitHubIntegrationManager ghRest = new GitHubIntegrationManager(mCtx, mDb, mProjects, mKeysRoot, mockFastHttp, null);
        ghRest.saveConfig("user_fast", new JSONObject()
            .put("access_token", tok)
            .put("repo_owner", "fast_dev")
            .put("repo_name", "repo")
            .put("branch", "main")
            .put("auto_detect", false));

        org.json.JSONArray selected = new org.json.JSONArray()
            .put("src/Same.kt").put("src/Changed.kt")
            .put("assets/bin_0.dat").put("assets/bin_1.dat").put("assets/bin_2.dat")
            .put("assets/bin_3.dat").put("assets/bin_4.dat").put("assets/bin_5.dat");

        JSONObject r1 = ghRest.commitAndPushSynchronously("user_fast", new JSONObject()
            .put("project_id", proj.getString("id"))
            .put("files", selected)
            .put("commit_message", "Fast REST push"));
        assertTrue(r1.getBoolean("ok"));
        assertEquals("rest_fast_parallel", r1.getString("transport"));
        assertEquals(1, r1.getInt("files_skipped_unchanged"));
        assertEquals(1, r1.getInt("files_inlined"));
        assertEquals(6, r1.getInt("files_blob_uploaded"));
        assertEquals(6, blobUploads.get());
        assertEquals(7, r1.getInt("files_committed"));
        assertEquals(1, treeCalls.get());

        // 4. When 100% of files already match remote SHA-1, return already_up_to_date with 0 extra uploads!
        remoteHasAllMatching.set(true);
        JSONObject r2 = ghRest.commitAndPushSynchronously("user_fast", new JSONObject()
            .put("project_id", proj.getString("id"))
            .put("files", selected)
            .put("commit_message", "No-op push"));
        assertTrue(r2.getBoolean("ok"));
        assertTrue(r2.getBoolean("already_up_to_date"));
        assertEquals(8, r2.getInt("files_skipped_unchanged"));
        assertEquals(0, r2.getInt("files_committed"));
        assertEquals(6, blobUploads.get()); // unchanged count from previous run

        // 5. Native Git Packfile Runner takes priority when available
        final AtomicBoolean nativeInvoked = new AtomicBoolean(false);
        GitHubIntegrationManager.NativeGitPushRunner mockNative = new GitHubIntegrationManager.NativeGitPushRunner() {
            @Override
            public boolean isAvailable() { return true; }

            @NonNull
            @Override
            public JSONObject pushPackfile(@NonNull GitHubIntegrationManager.NativeGitPushRequest req,
                                           @NonNull GitHubIntegrationManager.PushProgressCallback progress) throws Exception {
                nativeInvoked.set(true);
                return new JSONObject()
                    .put("ok", true)
                    .put("commit_sha", "ffffffffffffffffffffffffffffffffffffffff")
                    .put("short_sha", "fffffff")
                    .put("commit_url", "https://github.com/fast_dev/repo/commit/ffffffffffffffffffffffffffffffffffffffff")
                    .put("branch", req.branch)
                    .put("repo_owner", req.repoOwner)
                    .put("repo_name", req.repoName)
                    .put("repo_full_name", req.repoOwner + "/" + req.repoName)
                    .put("files_committed", req.stagedFiles.size())
                    .put("files_skipped_unchanged", 0)
                    .put("total_bytes", req.totalBytes)
                    .put("already_up_to_date", false);
            }
        };
        GitHubIntegrationManager ghNative = new GitHubIntegrationManager(mCtx, mDb, mProjects, mKeysRoot, mockFastHttp, mockNative);
        JSONObject r3 = ghNative.commitAndPushSynchronously("user_fast", new JSONObject()
            .put("project_id", proj.getString("id"))
            .put("files", selected)
            .put("commit_message", "Native packfile push"));
        assertTrue(nativeInvoked.get());
        assertTrue(r3.getBoolean("ok"));
        assertEquals("native_git_packfile", r3.getString("transport"));
        assertEquals("ffffffffffffffffffffffffffffffffffffffff", r3.getString("commit_sha"));
    }

    @Test
    public void test21_publicDebugKeystoresAllowedWhilePrivateSecretsBlocked() throws Exception {
        // Public debug/test keystores must be permitted for GitHub push & re-import
        assertFalse(ProjectManagerAndScaffolder.isBlockedSecret("app/testkey_untrusted.jks"));
        assertFalse(ProjectManagerAndScaffolder.isBlockedSecret("app/debug.keystore"));
        assertFalse(ProjectManagerAndScaffolder.isBlockedSecret("app/testkey.jks"));
        assertFalse(ProjectManagerAndScaffolder.isBlockedSecret("testkey_untrusted.jks"));

        // Private release keystores, signing dirs, and credential files must stay strictly blocked
        assertTrue(ProjectManagerAndScaffolder.isBlockedSecret("app/release.jks"));
        assertTrue(ProjectManagerAndScaffolder.isBlockedSecret("app/prod_signing.keystore"));
        assertTrue(ProjectManagerAndScaffolder.isBlockedSecret("app/upload_key.p12"));
        assertTrue(ProjectManagerAndScaffolder.isBlockedSecret("keystore.properties"));
        assertTrue(ProjectManagerAndScaffolder.isBlockedSecret(".signing/testkey_untrusted.jks"));

        JSONObject proj = mProjects.createProject("user_keys", "KeyFilterApp", "com.test.keys", "kotlin", "xml", "kotlin_xml", null);
        File projDir = new File(proj.getString("source_location"));
        ProjectManagerAndScaffolder.writeText(new File(projDir, "app/testkey_untrusted.jks"), "public-debug-jks");
        ProjectManagerAndScaffolder.writeText(new File(projDir, "app/release.jks"), "private-release-jks");
        ProjectManagerAndScaffolder.writeText(new File(projDir, "local.properties"), "sdk.dir=/tmp/sdk");

        List<JSONObject> gitFiles = mProjects.listAllProjectFilesForGit(projDir);
        boolean sawPublicDebugKey = false;
        boolean sawPrivateReleaseKey = false;
        boolean sawLocalProps = false;
        for (JSONObject f : gitFiles) {
            String p = f.optString("path");
            if ("app/testkey_untrusted.jks".equals(p)) sawPublicDebugKey = true;
            if ("app/release.jks".equals(p)) sawPrivateReleaseKey = true;
            if ("local.properties".equals(p)) sawLocalProps = true;
        }
        assertTrue("Expected app/testkey_untrusted.jks to be included for GitHub staging", sawPublicDebugKey);
        assertFalse("Expected app/release.jks to remain blocked", sawPrivateReleaseKey);
        assertFalse("Expected local.properties to remain excluded", sawLocalProps);

        // resolveSafeProjectFile must allow testkey_untrusted.jks and reject release.jks
        assertTrue(mProjects.resolveSafeProjectFile(projDir, "app/testkey_untrusted.jks").isFile());
        try {
            mProjects.resolveSafeProjectFile(projDir, "app/release.jks");
            fail("Expected SecurityException for private release keystore");
        } catch (SecurityException expected) {
            // expected
        }
    }

    @Test
    public void test22_aiMultiProviderAutoDetectModelFetchAndCodingPatchAgent() throws Exception {
        // 1. Verify API key prefix auto-detection across all major providers
        assertEquals("gemini", AiAppAssistantEngine.detectProviderFromApiKey("AIzaSyDummyKey1234567890", ""));
        assertEquals("anthropic", AiAppAssistantEngine.detectProviderFromApiKey("sk-ant-api03-dummy12345", ""));
        assertEquals("openrouter", AiAppAssistantEngine.detectProviderFromApiKey("sk-or-v1-dummy12345", ""));
        assertEquals("groq", AiAppAssistantEngine.detectProviderFromApiKey("gsk_dummyKey12345678", ""));
        assertEquals("xai", AiAppAssistantEngine.detectProviderFromApiKey("xai-dummyKey12345678", ""));
        assertEquals("perplexity", AiAppAssistantEngine.detectProviderFromApiKey("pplx-dummyKey12345678", ""));
        assertEquals("fireworks", AiAppAssistantEngine.detectProviderFromApiKey("fw_dummyKey12345678", ""));
        assertEquals("together", AiAppAssistantEngine.detectProviderFromApiKey("tgp_v1_dummyKey123456", ""));
        assertEquals("openai", AiAppAssistantEngine.detectProviderFromApiKey("sk-proj-dummyKey12345", ""));
        assertEquals("custom", AiAppAssistantEngine.detectProviderFromApiKey("my_local_token", "http://localhost:11434/v1"));

        final String gemKey = "AIzaSyTestGeminiKey_9876543210";
        final String dsKey = "sk-deepseekOnlyKey_1122334455";
        final AtomicBoolean sawProjectFileInPrompt = new AtomicBoolean(false);

        AiAppAssistantEngine.AiHttpClient mockAiHttp = (method, fullUrl, headers, jsonBody) -> {
            Map<String, String> hdrs = new java.util.HashMap<>();
            // Gemini live model list
            if ("GET".equals(method) && fullUrl.contains("generativelanguage.googleapis.com") && fullUrl.contains("/models?")) {
                if (!fullUrl.contains(gemKey)) {
                    return new AiAppAssistantEngine.HttpResponse(401, "{\"error\":{\"message\":\"API key not valid\"}}", hdrs);
                }
                return new AiAppAssistantEngine.HttpResponse(200,
                    "{\"models\":["
                    + "{\"name\":\"models/text-embedding-004\",\"displayName\":\"Embedding\",\"supportedGenerationMethods\":[\"embedContent\"]},"
                    + "{\"name\":\"models/gemini-2.5-flash\",\"displayName\":\"Gemini 2.5 Flash\",\"inputTokenLimit\":1048576,\"supportedGenerationMethods\":[\"generateContent\"]},"
                    + "{\"name\":\"models/gemini-2.5-pro\",\"displayName\":\"Gemini 2.5 Pro\",\"inputTokenLimit\":1048576,\"supportedGenerationMethods\":[\"generateContent\"]}"
                    + "]}", hdrs);
            }
            // OpenAI rejects DeepSeek key -> triggers automatic DeepSeek fallback probe
            if ("GET".equals(method) && fullUrl.equals("https://api.openai.com/v1/models")) {
                return new AiAppAssistantEngine.HttpResponse(401, "{\"error\":{\"message\":\"Incorrect API key\"}}", hdrs);
            }
            if ("GET".equals(method) && fullUrl.equals("https://api.deepseek.com/v1/models")) {
                if (("Bearer " + dsKey).equals(headers.get("Authorization"))) {
                    return new AiAppAssistantEngine.HttpResponse(200,
                        "{\"data\":[{\"id\":\"deepseek-chat\"},{\"id\":\"deepseek-coder\"},{\"id\":\"deepseek-reasoner\"}]}", hdrs);
                }
                return new AiAppAssistantEngine.HttpResponse(401, "{\"error\":{\"message\":\"Invalid\"}}", hdrs);
            }
            // Gemini coding agent call -> returns surgical search/replace JSON patch
            if ("POST".equals(method) && fullUrl.contains(":generateContent")) {
                if (jsonBody != null && jsonBody.contains("TerminalColors.parse(studioBgHex)")) {
                    sawProjectFileInPrompt.set(true);
                }
                String agentJson = "{\"analysis\":\"TerminalColors.parse is package-private; use public Color.parseColor instead.\","
                    + "\"plan\":[\"Replace TerminalColors.parse with Color.parseColor in Helper.java\"],"
                    + "\"verify_task\":\":app:compileDebugJavaWithJavac\","
                    + "\"patches\":[{\"action\":\"edit\",\"path\":\"app/src/main/java/com/test/Helper.java\","
                    + "\"reason\":\"Use public Android Color.parseColor API\","
                    + "\"search\":\"int parsedBg = TerminalColors.parse(studioBgHex);\","
                    + "\"replace\":\"int parsedBg = Color.parseColor(studioBgHex);\"}]}";
                try {
                    String wrapped = new JSONObject().put("candidates", new org.json.JSONArray().put(
                        new JSONObject().put("content", new JSONObject().put("parts", new org.json.JSONArray().put(
                            new JSONObject().put("text", agentJson)))))).toString();
                    return new AiAppAssistantEngine.HttpResponse(200, wrapped, hdrs);
                } catch (Exception e) {
                    throw new IOException(e);
                }
            }
            return new AiAppAssistantEngine.HttpResponse(404, "{\"error\":{\"message\":\"Not found\"}}", hdrs);
        };

        AiAppAssistantEngine ai = new AiAppAssistantEngine(mCtx, mDb, mProjects, mCache, mKeysRoot, mockAiHttp);

        // 2. Save Gemini key with provider="auto" -> auto-detects Gemini & auto-fetches models (filtering out embedding model!)
        JSONObject saved = ai.saveAiConfig("user_a", new JSONObject()
            .put("provider", "auto")
            .put("api_key", gemKey)
            .put("fetch_models", true));
        assertTrue(saved.getBoolean("ok"));
        assertFalse("Raw API key must never appear in public API response", saved.toString().contains(gemKey));
        JSONObject cfgA = saved.getJSONObject("config");
        assertTrue(cfgA.getBoolean("connected"));
        assertEquals("gemini", cfgA.getString("provider"));
        assertEquals("gemini-2.5-pro", cfgA.getString("model_id"));
        assertEquals(2, cfgA.getInt("model_count")); // embedding excluded, 2.5-pro ranked first

        // Verify DB ciphertext does not store plaintext key
        JSONObject rawDb = mDb.getAiConfigRaw("user_a");
        assertNotNull(rawDb);
        assertFalse(rawDb.toString().contains(gemKey));

        // 3. Multi-user isolation + OpenAI->DeepSeek automatic probe fallback for sk-... key
        assertFalse(ai.getPublicAiConfig("user_b").getJSONObject("config").getBoolean("has_api_key"));
        JSONObject dsDetect = ai.detectAndFetchModels("user_b", new JSONObject()
            .put("provider", "auto")
            .put("api_key", dsKey)
            .put("persist", true));
        assertTrue(dsDetect.getBoolean("ok"));
        assertEquals("deepseek", dsDetect.getString("provider"));
        assertEquals("deepseek-coder", dsDetect.getString("recommended_model"));
        assertEquals("gemini", ai.getPublicAiConfig("user_a").getJSONObject("config").getString("provider"));

        // 4. Unified diff preview helper remains intact for AiAgentOrchestrator
        String diff = AiAppAssistantEngine.buildUnifiedDiffPreview(
            "app/src/main/java/com/test/Helper.java",
            "int parsedBg = TerminalColors.parse(studioBgHex);",
            "int parsedBg = Color.parseColor(studioBgHex);");
        assertTrue(diff.contains("- int parsedBg = TerminalColors.parse(studioBgHex);"));
        assertTrue(diff.contains("+ int parsedBg = Color.parseColor(studioBgHex);"));

        // Disconnect wipes user_a key without touching user_b
        ai.disconnectAiConfig("user_a");
        assertFalse(ai.getPublicAiConfig("user_a").getJSONObject("config").getBoolean("has_api_key"));
        assertTrue(ai.getPublicAiConfig("user_b").getJSONObject("config").getBoolean("has_api_key"));
    }

    @Test
    public void test23_claudeCodeInteractiveAgentToolsCreateDownloadShellAndRollback() throws Exception {
        final String gemKey = "AIzaSyClaudeCodeLoopKey_1234567890";
        final AtomicInteger llmTurn = new AtomicInteger(0);
        final AtomicBoolean shellCalled = new AtomicBoolean(false);
        final AtomicBoolean downloadCalled = new AtomicBoolean(false);

        AiAppAssistantEngine.AiHttpClient mockLlm = (method, fullUrl, headers, jsonBody) -> {
            Map<String, String> hdrs = new java.util.HashMap<>();
            if ("GET".equals(method) && fullUrl.contains("/models?")) {
                return new AiAppAssistantEngine.HttpResponse(200,
                    "{\"models\":[{\"name\":\"models/gemini-2.5-pro\",\"displayName\":\"Gemini 2.5 Pro\",\"supportedGenerationMethods\":[\"generateContent\"]}]}", hdrs);
            }
            if ("POST".equals(method) && fullUrl.contains(":generateContent")) {
                int step = llmTurn.incrementAndGet();
                String replyJson;
                if (step == 1) {
                    // Step 1: Agent creates a missing file, downloads a missing asset, and runs a Termux command!
                    replyJson = "{\"thought\":\"Missing config file and remote asset detected — creating file, downloading asset, and verifying via Termux.\","
                        + "\"tool_calls\":["
                        + "{\"tool\":\"write_file\",\"args\":{\"path\":\"app/src/main/res/values/extra_colors.xml\",\"content\":\"<resources><color name=\\\"brand_cyan\\\">#00F0FF</color></resources>\\n\"}},"
                        + "{\"tool\":\"download_file\",\"args\":{\"url\":\"https://example.com/assets/icon.bin\",\"dest_path\":\"app/src/main/assets/icon.bin\"}},"
                        + "{\"tool\":\"run_termux_command\",\"args\":{\"command\":\"ls -la app/src/main/assets/icon.bin\"}}"
                        + "],\"final_response\":\"\"}";
                } else {
                    // Step 2: Agent sees tool results, edits the file surgically, and finishes!
                    assertTrue("Tool results must be fed back to LLM on step 2", jsonBody != null && jsonBody.contains("TOOL_RESULTS"));
                    replyJson = "{\"thought\":\"All files created and downloaded; applying final polish.\","
                        + "\"tool_calls\":[],"
                        + "\"final_response\":\"Created app/src/main/res/values/extra_colors.xml, downloaded icon.bin into app/src/main/assets/, and verified it in Termux.\"}";
                }
                try {
                    String wrapped = new JSONObject().put("candidates", new org.json.JSONArray().put(
                        new JSONObject().put("content", new JSONObject().put("parts", new org.json.JSONArray().put(
                            new JSONObject().put("text", replyJson)))))).toString();
                    return new AiAppAssistantEngine.HttpResponse(200, wrapped, hdrs);
                } catch (Exception e) {
                    throw new IOException(e);
                }
            }
            return new AiAppAssistantEngine.HttpResponse(404, "{}", hdrs);
        };

        AiAgentOrchestrator.ShellRunner mockShell = (workDir, command, timeoutSec, cancelFlag, procRef) -> {
            shellCalled.set(true);
            return new AiAgentOrchestrator.ShellResult(0, "-rw-r--r-- 1 u0 icon.bin\n", false);
        };
        AiAgentOrchestrator.FileDownloader mockDownloader = (url, destFile) -> {
            downloadCalled.set(true);
            ProjectManagerAndScaffolder.writeText(destFile, "downloaded-binary-payload");
            return new JSONObject().put("size_bytes", destFile.length()).put("sha256", "deadbeef");
        };

        AiAppAssistantEngine ai = new AiAppAssistantEngine(mCtx, mDb, mProjects, mCache, mKeysRoot, mockLlm);
        ai.saveAiConfig("user_cc", new JSONObject().put("provider", "auto").put("api_key", gemKey).put("fetch_models", true));

        JSONObject proj = mProjects.createProject("user_cc", "ClaudeCodeTest", "com.test.cc", "kotlin", "xml", "kotlin_xml", null);
        File projDir = new File(proj.getString("source_location"));

        AiAgentOrchestrator orch = new AiAgentOrchestrator(mCtx, mDb, mProjects, ai, mockShell, mockDownloader);
        JSONObject sess = orch.runUserTurnSynchronously("user_cc", new JSONObject()
            .put("project_id", proj.getString("id"))
            .put("message", "Fix missing extra_colors.xml and download icon.bin into assets")
            .put("auto_approve", true));

        assertTrue(sess.getBoolean("ok"));
        assertEquals(2, llmTurn.get());
        assertTrue("Expected Termux shell command to execute", shellCalled.get());
        assertTrue("Expected file download into project to execute", downloadCalled.get());

        File createdXml = new File(projDir, "app/src/main/res/values/extra_colors.xml");
        File downloadedAsset = new File(projDir, "app/src/main/assets/icon.bin");
        assertTrue("Missing XML file must actually be created on disk", createdXml.isFile());
        assertTrue("Downloaded asset must actually be attached in project", downloadedAsset.isFile());

        // Verify dangerous shell commands are blocked
        assertNotNull(AiAgentOrchestrator.checkDangerousCommand("rm -rf /"));
        assertNotNull(AiAgentOrchestrator.checkDangerousCommand("rm -rf $HOME"));

        // Find checkpoint batch ID from assistant reply and verify rollback removes newly created/downloaded files
        org.json.JSONArray tl = sess.getJSONArray("timeline");
        String batchId = "";
        for (int i = 0; i < tl.length(); i++) {
            JSONObject it = tl.getJSONObject(i);
            if ("assistant".equals(it.optString("type")) && !it.optString("patch_batch_id", "").isEmpty()) {
                batchId = it.optString("patch_batch_id");
            }
        }
        assertFalse("Expected rollback checkpoint batch ID", batchId.isEmpty());
        JSONObject rb = orch.rollbackTurnCheckpoint("user_cc", sess.getString("session_id"), batchId);
        assertTrue(rb.getBoolean("ok"));
        assertFalse("Rollback must remove newly created XML file", createdXml.exists());
        assertFalse("Rollback must remove newly downloaded asset", downloadedAsset.exists());
    }

    @Test
    public void test24_aiToolCallArgumentNormalizationAllLlmFormats() throws Exception {
        // 1. Flat top-level args (no nested "args")
        JSONObject flatWrite = new JSONObject()
            .put("tool", "write_file")
            .put("path", "app/src/main/assets/hello.txt")
            .put("content", "hi");
        assertEquals("write_file", AiAgentOrchestrator.extractCanonicalToolName(flatWrite));
        JSONObject flatWriteArgs = AiAgentOrchestrator.extractNormalizedToolArgs(flatWrite, "write_file");
        assertEquals("app/src/main/assets/hello.txt", flatWriteArgs.getString("path"));
        assertEquals("hi", flatWriteArgs.getString("content"));

        // 2. OpenAI nested function + JSON-stringified arguments + alias keys ("bash", "cmd")
        JSONObject openaiShell = new JSONObject()
            .put("function", new JSONObject()
                .put("name", "bash")
                .put("arguments", "{\"cmd\":\"echo ok\",\"timeout\":30}"));
        assertEquals("run_termux_command", AiAgentOrchestrator.extractCanonicalToolName(openaiShell));
        JSONObject openaiArgs = AiAgentOrchestrator.extractNormalizedToolArgs(openaiShell, "run_termux_command");
        assertEquals("echo ok", openaiArgs.getString("cmd"));

        // 3. Anthropic style "name" + "input" + alias keys ("create_file", "file_path", "code")
        JSONObject claudeWrite = new JSONObject()
            .put("name", "create_file")
            .put("input", new JSONObject().put("file_path", "app/Foo.kt").put("code", "class Foo"));
        assertEquals("write_file", AiAgentOrchestrator.extractCanonicalToolName(claudeWrite));
        JSONObject claudeArgs = AiAgentOrchestrator.extractNormalizedToolArgs(claudeWrite, "write_file");
        assertEquals("app/Foo.kt", claudeArgs.getString("file_path"));
        assertEquals("class Foo", claudeArgs.getString("code"));

        // 4. Gemini style "parameters" + end-to-end execution with flat/alias tool calls
        final String gemKey = "AIzaSyNormTestKey_1234567890";
        final AtomicInteger turn = new AtomicInteger(0);
        final AtomicBoolean ranTermuxCmd = new AtomicBoolean(false);
        AiAppAssistantEngine.AiHttpClient mockLlm = (method, fullUrl, headers, jsonBody) -> {
            Map<String, String> hdrs = new java.util.HashMap<>();
            if ("GET".equals(method) && fullUrl.contains("/models?")) {
                return new AiAppAssistantEngine.HttpResponse(200,
                    "{\"models\":[{\"name\":\"models/gemini-2.5-pro\",\"displayName\":\"Gemini 2.5 Pro\",\"supportedGenerationMethods\":[\"generateContent\"]}]}", hdrs);
            }
            if ("POST".equals(method) && fullUrl.contains(":generateContent")) {
                int step = turn.incrementAndGet();
                String reply = step == 1
                    ? "{\"thought\":\"Creating file with flat args and running command with parameters/cmd\","
                        + "\"tool_calls\":["
                        + "{\"tool\":\"write_file\",\"file_path\":\"app/src/main/assets/note.txt\",\"code\":\"hello world\"},"
                        + "{\"tool\":\"run_termux_command\",\"parameters\":{\"cmd\":\"ls -la app/src/main/assets/note.txt\"}}"
                        + "],\"final_response\":\"\"}"
                    : "{\"thought\":\"Verified\",\"tool_calls\":[],\"final_response\":\"Created note.txt and ran command.\"}";
                try {
                    String wrapped = new JSONObject().put("candidates", new org.json.JSONArray().put(
                        new JSONObject().put("content", new JSONObject().put("parts", new org.json.JSONArray().put(
                            new JSONObject().put("text", reply)))))).toString();
                    return new AiAppAssistantEngine.HttpResponse(200, wrapped, hdrs);
                } catch (Exception e) {
                    throw new IOException(e);
                }
            }
            return new AiAppAssistantEngine.HttpResponse(404, "{}", hdrs);
        };
        AiAgentOrchestrator.ShellRunner mockShell = (workDir, command, timeoutSec, cancelFlag, procRef) -> {
            assertEquals("ls -la app/src/main/assets/note.txt", command);
            ranTermuxCmd.set(true);
            return new AiAgentOrchestrator.ShellResult(0, "note.txt\n", false);
        };
        AiAgentOrchestrator.FileDownloader mockDl = (url, dest) -> new JSONObject().put("size_bytes", 0).put("sha256", "");

        AiAppAssistantEngine ai = new AiAppAssistantEngine(mCtx, mDb, mProjects, mCache, mKeysRoot, mockLlm);
        ai.saveAiConfig("user_norm", new JSONObject().put("provider", "auto").put("api_key", gemKey).put("fetch_models", true));
        JSONObject proj = mProjects.createProject("user_norm", "NormTestApp", "com.test.norm", "kotlin", "xml", "kotlin_xml", null);
        File projDir = new File(proj.getString("source_location"));

        AiAgentOrchestrator orch = new AiAgentOrchestrator(mCtx, mDb, mProjects, ai, mockShell, mockDl);
        JSONObject sess = orch.runUserTurnSynchronously("user_norm", new JSONObject()
            .put("project_id", proj.getString("id"))
            .put("message", "Create note.txt and verify it in Termux")
            .put("auto_approve", true));

        assertTrue(sess.getBoolean("ok"));
        assertTrue("Expected Termux shell command to run from parameters.cmd", ranTermuxCmd.get());
        File note = new File(projDir, "app/src/main/assets/note.txt");
        assertTrue("Expected note.txt to be created from flat file_path + code args", note.isFile());
        assertEquals("hello world", BuildRequirementDetector.readFileQuietly(note));
    }

    @Test
    public void test25_clearAllBuiltApksAndBuildHistoryWithOwnerIsolation() throws Exception {
        ApkBuildOrchestrator orch = new ApkBuildOrchestrator(
            mCtx, mDb, mCache,
            new ResourceDownloaderAndProvisioner(mDb, mCache, createRecordingTransport(new AtomicInteger(0), 0), 2),
            mSigning,
            createMockGradleBackend(new AtomicBoolean(false), new AtomicInteger(0))
        );

        // Create two builds + built APKs for owner_a and one for owner_b
        JSONObject projA = mProjects.createProject("owner_a", "ClearHistA", "com.test.cleara", "kotlin", "xml", "kotlin_xml", null);
        JSONObject projB = mProjects.createProject("owner_b", "ClearHistB", "com.test.clearb", "kotlin", "xml", "kotlin_xml", null);

        File logsDir = new File(mCtx.getFilesDir(), "apkbuilder_logs");
        logsDir.mkdirs();
        File logA1 = new File(logsDir, "job_clear_a1.log");
        File logA2 = new File(logsDir, "job_clear_a2.log");
        File logB1 = new File(logsDir, "job_clear_b1.log");
        ProjectManagerAndScaffolder.writeText(logA1, "log a1");
        ProjectManagerAndScaffolder.writeText(logA2, "log a2");
        ProjectManagerAndScaffolder.writeText(logB1, "log b1");

        mDb.createBuildJob("job_clear_a1", projA.getString("id"), "owner_a", "debug", "apk", logA1.getAbsolutePath());
        mDb.createBuildJob("job_clear_a2", projA.getString("id"), "owner_a", "release", "apk", logA2.getAbsolutePath());
        mDb.createBuildJob("job_clear_b1", projB.getString("id"), "owner_b", "debug", "apk", logB1.getAbsolutePath());

        File apkA1 = createValidSyntheticApk(new File(mArtifactsRoot, "job_clear_a1"), "app-a1.apk");
        File apkA2 = createValidSyntheticApk(new File(mArtifactsRoot, "job_clear_a2"), "app-a2.apk");
        File apkB1 = createValidSyntheticApk(new File(mArtifactsRoot, "job_clear_b1"), "app-b1.apk");

        mDb.insertArtifact(new JSONObject()
            .put("id", "art_a1").put("build_job_id", "job_clear_a1").put("project_id", projA.getString("id"))
            .put("owner_id", "owner_a").put("artifact_type", "apk").put("storage_location", apkA1.getAbsolutePath())
            .put("file_size", apkA1.length()).put("sha256", "sha1").put("verification_status", "VERIFIED")
            .put("metadata", new JSONObject()).put("created_at", System.currentTimeMillis()));
        mDb.insertArtifact(new JSONObject()
            .put("id", "art_a2").put("build_job_id", "job_clear_a2").put("project_id", projA.getString("id"))
            .put("owner_id", "owner_a").put("artifact_type", "apk").put("storage_location", apkA2.getAbsolutePath())
            .put("file_size", apkA2.length()).put("sha256", "sha2").put("verification_status", "VERIFIED")
            .put("metadata", new JSONObject()).put("created_at", System.currentTimeMillis()));
        mDb.insertArtifact(new JSONObject()
            .put("id", "art_b1").put("build_job_id", "job_clear_b1").put("project_id", projB.getString("id"))
            .put("owner_id", "owner_b").put("artifact_type", "apk").put("storage_location", apkB1.getAbsolutePath())
            .put("file_size", apkB1.length()).put("sha256", "shab").put("verification_status", "VERIFIED")
            .put("metadata", new JSONObject()).put("created_at", System.currentTimeMillis()));

        // Clear all for owner_a
        JSONObject res = orch.clearAllBuildHistoryAndArtifacts("owner_a", mSigning);
        assertTrue(res.getBoolean("ok"));
        assertEquals(2, res.getInt("deleted_builds"));
        assertEquals(2, res.getInt("deleted_artifacts"));
        assertEquals(2, res.getInt("deleted_logs"));
        assertTrue(res.getLong("freed_bytes") > 0L);

        // Verify owner_a files & DB records are gone
        assertFalse(apkA1.exists());
        assertFalse(apkA2.exists());
        assertFalse(logA1.exists());
        assertFalse(logA2.exists());
        assertEquals(0, mDb.listBuildJobs(null, "owner_a", 50).size());
        assertEquals(0, mDb.listArtifacts(null, "owner_a").size());

        // Verify owner_b files & DB records are completely untouched
        assertTrue(apkB1.isFile());
        assertTrue(logB1.isFile());
        assertEquals(1, mDb.listBuildJobs(null, "owner_b", 50).size());
        assertEquals(1, mDb.listArtifacts(null, "owner_b").size());
    }

    @Test
    public void test26_liveRealAppPreviewManifestXmlAndAssetInspection() throws Exception {
        JSONObject proj = mProjects.createProject("user_lp", "LivePreviewDemo", "com.demo.livepreview", "kotlin", "xml", "kotlin_xml", null);
        File projDir = new File(proj.getString("source_location"));

        ProjectManagerAndScaffolder.writeText(new File(projDir, "app/src/main/res/values/colors.xml"),
            "<resources><color name=\"hero_blue\">#00F0FF</color></resources>\n");
        ProjectManagerAndScaffolder.writeText(new File(projDir, "app/src/main/res/layout/activity_main.xml"),
            "<LinearLayout xmlns:android=\"http://schemas.android.com/apk/res/android\" android:orientation=\"vertical\">\n"
            + "  <TextView android:id=\"@+id/titleTxt\" android:text=\"@string/app_name\" android:textColor=\"@color/hero_blue\" />\n"
            + "  <Button android:id=\"@+id/goBtn\" android:text=\"Launch Now\" />\n"
            + "</LinearLayout>\n");
        ProjectManagerAndScaffolder.writeText(new File(projDir, "app/src/main/assets/index.html"),
            "<!DOCTYPE html><html><body><h1>Live Hybrid</h1></body></html>");

        LiveAppPreviewManager lpMgr = new LiveAppPreviewManager(mCtx, mDb);
        JSONObject state = lpMgr.buildLivePreviewState("user_lp", proj);
        assertTrue(state.getBoolean("ok"));
        assertEquals("com.demo.livepreview", state.getString("package_name"));
        assertEquals("LivePreviewDemo", state.getString("app_label"));
        assertFalse(state.getBoolean("has_built_apk"));
        assertTrue(state.getBoolean("needs_rebuild"));

        // Verify HTML asset discovery & secure asset resolution
        assertEquals(1, state.getJSONArray("web_entries").length());
        assertNotNull(lpMgr.resolvePreviewAssetFile(projDir, "index.html"));
        org.junit.Assert.assertNull(lpMgr.resolvePreviewAssetFile(projDir, "../AndroidManifest.xml"));

        // Verify XML layout tree resolved @string/app_name and @color/hero_blue
        org.json.JSONArray layouts = state.getJSONArray("layouts");
        assertTrue(layouts.length() >= 1);
        JSONObject mainLay = layouts.getJSONObject(0);
        assertEquals("activity_main.xml", mainLay.getString("name"));
        JSONObject tree = mainLay.getJSONObject("tree");
        assertEquals("LinearLayout", tree.getString("tag"));
        JSONObject titleNode = tree.getJSONArray("children").getJSONObject(0);
        assertEquals("LivePreviewDemo", titleNode.getString("resolved_text"));
        assertEquals("#00F0FF", titleNode.getString("resolved_text_color"));
    }

    @Test
    public void test27_bridgeArm64NdkMakeClangLldAndBinutils() throws Exception {
        File fakeSdk = new File(mTempRoot, "fake_sdk_ndk29");
        File fakeNativeBin = new File(mTempRoot, "fake_termux_bin_ndk29");
        byte[] x86Elf = new byte[24];
        x86Elf[0] = 0x7f; x86Elf[1] = 0x45; x86Elf[2] = 0x4c; x86Elf[3] = 0x46;
        x86Elf[18] = 62; x86Elf[19] = 0;

        File ndkMake = new File(fakeSdk, "ndk/29.0.14206865/prebuilt/linux-x86_64/bin/make");
        File ndkClangPp = new File(fakeSdk, "ndk/29.0.14206865/toolchains/llvm/prebuilt/linux-x86_64/bin/clang++");
        File ndkClang = new File(fakeSdk, "ndk/29.0.14206865/toolchains/llvm/prebuilt/linux-x86_64/bin/clang");
        File ndkClang20 = new File(fakeSdk, "ndk/29.0.14206865/toolchains/llvm/prebuilt/linux-x86_64/bin/clang-20");
        File ndkLdLld = new File(fakeSdk, "ndk/29.0.14206865/toolchains/llvm/prebuilt/linux-x86_64/bin/ld.lld");
        File ndkLd = new File(fakeSdk, "ndk/29.0.14206865/toolchains/llvm/prebuilt/linux-x86_64/bin/ld");
        File ndkLld = new File(fakeSdk, "ndk/29.0.14206865/toolchains/llvm/prebuilt/linux-x86_64/bin/lld");
        File ndkStrip = new File(fakeSdk, "ndk/29.0.14206865/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip");

        File[] allTargets = new File[]{ndkMake, ndkClangPp, ndkClang, ndkClang20, ndkLdLld, ndkLd, ndkLld, ndkStrip};
        for (File f : allTargets) {
            f.getParentFile().mkdirs();
            try (FileOutputStream fos = new FileOutputStream(f)) { fos.write(x86Elf); }
        }
        for (String name : new String[]{"make", "clang", "clang++", "ld.lld", "lld", "llvm-strip"}) {
            ProjectManagerAndScaffolder.writeText(new File(fakeNativeBin, name), "#!/bin/sh\nexit 0\n");
        }

        int bridged = ApkBuildOrchestrator.RealTermuxGradleCompiler.bridgeArm64SdkAndNdkTools(
            fakeSdk, fakeNativeBin, "/bin/sh", null);
        assertEquals(8, bridged);

        for (File f : allTargets) {
            assertFalse("Expected bridged wrapper (not x86_64 ELF) for " + f.getName(),
                ApkBuildOrchestrator.RealTermuxGradleCompiler.isX86_64Elf(f));
            assertTrue("Expected .x86_64.bak backup for " + f.getName(),
                new File(f.getParentFile(), f.getName() + ".x86_64.bak").isFile());
        }

        // Verify GNU make wrapper points to native make
        String makeWrapper = BuildRequirementDetector.readFileQuietly(ndkMake);
        assertTrue(makeWrapper.contains(new File(fakeNativeBin, "make").getAbsolutePath()));

        // Verify clang/clang++/clang-20 wrappers support C/C++ basename dispatch & -Qunused-arguments
        String clangWrapper = BuildRequirementDetector.readFileQuietly(ndkClang20);
        assertTrue(clangWrapper.contains("*++*"));
        assertTrue(clangWrapper.contains("-Qunused-arguments"));
        assertTrue(clangWrapper.contains("clang++"));

        // Verify ld.lld and ld delegate to native ld.lld (preserving ELF linker flavor)
        String ldLldWrapper = BuildRequirementDetector.readFileQuietly(ndkLdLld);
        String ldWrapper = BuildRequirementDetector.readFileQuietly(ndkLd);
        assertTrue(ldLldWrapper.contains(new File(fakeNativeBin, "ld.lld").getAbsolutePath()));
        assertTrue(ldWrapper.contains(new File(fakeNativeBin, "ld.lld").getAbsolutePath()));

        // Second run must be idempotent (0 additional bridges)
        int secondRun = ApkBuildOrchestrator.RealTermuxGradleCompiler.bridgeArm64SdkAndNdkTools(
            fakeSdk, fakeNativeBin, "/bin/sh", null);
        assertEquals(0, secondRun);
    }

    @Test
    public void test28_bridgeArm64NdkLlvmPython3AndV2ClangResourceDirUpgrade() throws Exception {
        File fakeSdk = new File(mTempRoot, "fake_sdk_ndk29_v2");
        File fakeNativeBin = new File(mTempRoot, "fake_termux_bin_ndk29_v2");
        byte[] x86Elf = new byte[24];
        x86Elf[0] = 0x7f; x86Elf[1] = 0x45; x86Elf[2] = 0x4c; x86Elf[3] = 0x46;
        x86Elf[18] = 62; x86Elf[19] = 0;

        // 1. Setup x86_64 NDK LLVM embedded python3 + an existing V1 clang wrapper with .x86_64.bak
        File ndkLlvmPy3 = new File(fakeSdk, "ndk/29.0.14206865/toolchains/llvm/prebuilt/linux-x86_64/python3/bin/python3");
        File ndkLlvmPy311 = new File(fakeSdk, "ndk/29.0.14206865/toolchains/llvm/prebuilt/linux-x86_64/python3/bin/python3.11");
        File ndkClang = new File(fakeSdk, "ndk/29.0.14206865/toolchains/llvm/prebuilt/linux-x86_64/bin/clang");
        File ndkClangBak = new File(ndkClang.getParentFile(), "clang.x86_64.bak");

        for (File f : new File[]{ndkLlvmPy3, ndkLlvmPy311, ndkClangBak}) {
            f.getParentFile().mkdirs();
            try (FileOutputStream fos = new FileOutputStream(f)) { fos.write(x86Elf); }
        }
        // Simulate earlier fix48 V3 clang wrapper (lacks APKBUILDER_NDK_CLANG_BRIDGE_V4)
        ProjectManagerAndScaffolder.writeText(ndkClang, "#!/bin/sh\n# APKBUILDER_NDK_CLANG_BRIDGE_V3\nexec /usr/bin/clang -Qunused-arguments \"$@\"\n");

        for (String name : new String[]{"python3", "clang", "clang++"}) {
            ProjectManagerAndScaffolder.writeText(new File(fakeNativeBin, name), "#!/bin/sh\nexit 0\n");
        }

        assertTrue(ApkBuildOrchestrator.RealTermuxGradleCompiler.needsClangBridgeUpgrade(ndkClang));
        int bridged = ApkBuildOrchestrator.RealTermuxGradleCompiler.bridgeArm64SdkAndNdkTools(
            fakeSdk, fakeNativeBin, "/bin/sh", null);
        assertEquals(3, bridged); // python3, python3.11, and upgraded V1 -> V2 clang

        assertFalse(ApkBuildOrchestrator.RealTermuxGradleCompiler.isX86_64Elf(ndkLlvmPy3));
        assertFalse(ApkBuildOrchestrator.RealTermuxGradleCompiler.isX86_64Elf(ndkLlvmPy311));
        assertTrue(BuildRequirementDetector.readFileQuietly(ndkLlvmPy3).contains(new File(fakeNativeBin, "python3").getAbsolutePath()));

        String v4Clang = BuildRequirementDetector.readFileQuietly(ndkClang);
        assertTrue(v4Clang.contains("# APKBUILDER_NDK_CLANG_BRIDGE_V4"));
        assertTrue(v4Clang.contains("--sysroot=$NDK_SYSROOT"));
        assertTrue(v4Clang.contains("API_LIB_DIR"));
        assertTrue(v4Clang.contains("-static-libstdc++"));
        assertTrue(v4Clang.contains("-nostdlib++"));
        assertTrue(v4Clang.contains("libc++_static.a"));
        assertTrue(v4Clang.contains("libc++abi.a"));
        assertTrue(v4Clang.contains("-resource-dir="));
        assertTrue(v4Clang.contains("-print-runtime-dir"));
        assertTrue(v4Clang.contains("libclang_rt.builtins-${RT_ARCH}-android.a"));
        assertTrue(v4Clang.contains("libatomic.a"));
        assertTrue(v4Clang.contains("libunwind.a"));
        assertFalse(ApkBuildOrchestrator.RealTermuxGradleCompiler.needsClangBridgeUpgrade(ndkClang));

        // Repeat run is idempotent
        assertEquals(0, ApkBuildOrchestrator.RealTermuxGradleCompiler.bridgeArm64SdkAndNdkTools(
            fakeSdk, fakeNativeBin, "/bin/sh", null));
    }

    @Test
    public void test29_buildScriptAutoDetectionTrustExecutionAndMultiPathHarvest() throws Exception {
        JSONObject proj = mProjects.createProject("user_bs", "ScriptedApp", "com.test.scripted", "kotlin", "xml", "kotlin_xml", null);
        File projDir = new File(proj.getString("source_location"));

        // 1. Add a CRLF root build script, a pre-build hook, a Makefile, and a CI workflow hint
        String crlfScript = "#!/bin/bash\r\n"
            + "# Simulated custom build script with CRLF + risk patterns\r\n"
            + "if [ \"$1\" = \"--release\" ]; then echo release; fi\r\n"
            + "jq --version >/dev/null 2>&1 || true\r\n"
            + "./gradlew :app:assembleDebug\r\n"
            + "mkdir -p dist\r\n"
            + "printf 'PK\\x03\\x04fakeapk' > dist/custom-out.apk\r\n"
            + "echo \"APK_OUTPUT=dist/custom-out.apk\"\r\n";
        ProjectManagerAndScaffolder.writeText(new File(projDir, "build-apk.sh"), crlfScript);
        ProjectManagerAndScaffolder.writeText(new File(projDir, "scripts/prep-assets.sh"),
            "#!/bin/sh\ncurl -s https://example.com/data.bin -o assets.bin\n");
        ProjectManagerAndScaffolder.writeText(new File(projDir, "Makefile"),
            "apk:\n\t./gradlew assembleDebug\n");
        ProjectManagerAndScaffolder.writeText(new File(projDir, ".github/workflows/build.yml"),
            "jobs:\n  build:\n    steps:\n      - run: ./gradlew :app:assembleDebug -PcustomFlag=1\n");

        File fakeBin = new File(mTempRoot, "fake_bs_bin");
        fakeBin.mkdirs();
        ProjectManagerAndScaffolder.writeText(new File(fakeBin, "curl"), "#!/bin/sh\nexit 0\n");

        JSONObject summary = BuildScriptManager.buildDetectionSummary(projDir, "release", "apk", fakeBin);
        assertTrue(summary.getBoolean("ok"));
        assertTrue(summary.getBoolean("has_scripts"));
        assertEquals("build-apk.sh", summary.getString("recommended_script"));
        assertEquals("gradle", summary.getString("effective_mode")); // never auto-enabled before trust!
        assertFalse(summary.getBoolean("active_script_trusted"));
        assertEquals(1, summary.getJSONArray("ci_hints").length());

        org.json.JSONArray scripts = summary.getJSONArray("scripts");
        assertTrue("Expected root script + subdir hook + Makefile", scripts.length() >= 3);
        JSONObject mainSc = scripts.getJSONObject(0);
        assertEquals("build-apk.sh", mainSc.getString("path"));
        assertEquals("FULL_BUILD", mainSc.getString("role"));
        assertTrue(mainSc.getBoolean("has_crlf"));
        assertTrue(mainSc.getBoolean("calls_gradle"));
        assertEquals("--release", mainSc.getString("suggested_args"));
        assertTrue("Expected missing jq tool warning", mainSc.getJSONArray("missing_tools").toString().contains("jq"));

        // 2. Untrusted script must be rejected before execution
        try {
            BuildScriptManager.verifyTrustedScriptOrThrow(projDir, "build-apk.sh");
            fail("Expected SecurityException for unapproved build script");
        } catch (SecurityException expected) {
            // expected
        }

        // 3. Trust & pin SHA-256 hash
        JSONObject trustedSummary = BuildScriptManager.trustAndConfigureScript(
            projDir, "build-apk.sh", "script", "--debug", true);
        assertEquals("script", trustedSummary.getString("effective_mode"));
        assertTrue(trustedSummary.getBoolean("active_script_trusted"));
        assertNotNull(BuildScriptManager.verifyTrustedScriptOrThrow(projDir, "build-apk.sh"));

        // 4. Modifying the script invalidates the pinned hash immediately!
        ProjectManagerAndScaffolder.writeText(new File(projDir, "build-apk.sh"), crlfScript + "# modified\r\n");
        JSONObject modSummary = BuildScriptManager.buildDetectionSummary(projDir, "debug", "apk", fakeBin);
        assertFalse(modSummary.getBoolean("active_script_trusted"));
        assertEquals("gradle", modSummary.getString("effective_mode"));
        assertTrue(modSummary.getJSONArray("scripts").getJSONObject(0).getBoolean("hash_changed"));
        try {
            BuildScriptManager.verifyTrustedScriptOrThrow(projDir, "build-apk.sh");
            fail("Expected SecurityException after build script content changed");
        } catch (SecurityException expected) {
            // expected
        }

        // 5. Re-approve and verify CRLF-normalized execution + multi-path APK harvesting
        File runnableScript = new File(projDir, "build-custom.sh");
        ProjectManagerAndScaffolder.writeText(runnableScript,
            "#!/bin/sh\r\nmkdir -p dist\r\nprintf 'FAKE_APK_DATA' > dist/my-custom.apk\r\necho APK_OUTPUT=dist/my-custom.apk\r\n");
        BuildScriptManager.trustAndConfigureScript(projDir, "build-custom.sh", "script", "", true);
        long startMs = System.currentTimeMillis();
        BuildScriptManager.PreparedScriptCommand prepared = BuildScriptManager.prepareScriptCommand(
            projDir, runnableScript, "", fakeBin);
        try {
            Process p = new ProcessBuilder(prepared.command).directory(projDir).redirectErrorStream(true).start();
            StringBuilder outBuf = new StringBuilder();
            try (java.io.BufferedReader br = new java.io.BufferedReader(new java.io.InputStreamReader(p.getInputStream()))) {
                String ln;
                while ((ln = br.readLine()) != null) outBuf.append(ln).append('\n');
            }
            assertEquals(0, p.waitFor());
            File harvested = BuildScriptManager.harvestBuiltArtifact(projDir, "apk", startMs, outBuf.toString());
            assertNotNull("Expected custom dist/my-custom.apk to be harvested", harvested);
            assertEquals("my-custom.apk", harvested.getName());
        } finally {
            prepared.cleanup();
        }
    }

    @Test
    public void test30_zeroInstallApkSandboxHelpersComposeAndDiskApkDiscovery() throws Exception {
        // 1. Verify launcher & class name normalization
        assertEquals("com.demo.app.MainActivity",
            ApkSandboxRuntime.normalizeClassName("com.demo.app", ".MainActivity"));
        assertEquals("com.demo.app.ui.HomeActivity",
            ApkSandboxRuntime.normalizeClassName("com.demo.app", ".ui.HomeActivity"));
        assertEquals("com.other.SplashActivity",
            ApkSandboxRuntime.normalizeClassName("com.demo.app", "com.other.SplashActivity"));
        assertEquals("com.demo.app.MainActivity",
            ApkSandboxRuntime.resolveLauncherActivityClass("com.demo.app", ".MainActivity",
                java.util.Arrays.asList("com.demo.app.MainActivity", "com.demo.app.SecondActivity")));

        // 2. Verify native .so extraction from an APK zip
        File fakeApk = new File(mTempRoot, "sandbox_test.apk");
        try (java.util.zip.ZipOutputStream zos = new java.util.zip.ZipOutputStream(new FileOutputStream(fakeApk))) {
            zos.putNextEntry(new java.util.zip.ZipEntry("lib/arm64-v8a/libdemo.so"));
            zos.write(new byte[]{0x7f, 0x45, 0x4c, 0x46, 2, 1, 1, 0});
            zos.closeEntry();
            zos.putNextEntry(new java.util.zip.ZipEntry("lib/armeabi-v7a/libdemo.so"));
            zos.write(new byte[]{0x7f, 0x45, 0x4c, 0x46, 1, 1, 1, 0});
            zos.closeEntry();
        }
        File nativeOut = new File(mTempRoot, "sandbox_native_out");
        nativeOut.mkdirs();
        int extracted = ApkSandboxRuntime.extractNativeLibs(fakeApk, nativeOut);
        assertEquals(1, extracted);
        assertTrue(new File(nativeOut, "libdemo.so").isFile());

        // 3. Verify sandbox runtime log ring buffer
        ApkSandboxRuntime.clearLogs("proj_sb_test");
        ApkSandboxRuntime.appendLog("proj_sb_test", "SANDBOX", "Launched MainActivity without install");
        assertTrue(ApkSandboxRuntime.getLogs("proj_sb_test").contains("Launched MainActivity without install"));

        // 4. Verify Compose detection & disk APK discovery even when not registered in DB artifacts
        JSONObject proj = mProjects.createProject("user_sb", "ComposeLiveApp", "com.demo.composelive", "kotlin", "compose", "compose_app", null);
        File projDir = new File(proj.getString("source_location"));
        ProjectManagerAndScaffolder.writeText(new File(projDir, "app/src/main/java/com/demo/composelive/HomeScreen.kt"),
            "package com.demo.composelive\nimport androidx.compose.runtime.Composable\n@Composable\nfun HomeScreen() {}\n");
        File outApk = new File(projDir, "app/build/outputs/apk/debug/app-debug.apk");
        outApk.getParentFile().mkdirs();
        ProjectManagerAndScaffolder.writeText(outApk, "FAKE_COMPILED_APK");

        LiveAppPreviewManager mgr = new LiveAppPreviewManager(mCtx, mDb);
        JSONObject state = mgr.buildLivePreviewState("user_sb", proj);
        assertTrue(state.getBoolean("uses_compose"));
        assertTrue(state.getJSONArray("compose_screens").toString().contains("HomeScreen"));
        assertTrue("Expected disk APK in app/build/outputs/apk/debug/ to be discovered", state.getBoolean("has_built_apk"));
        assertTrue(state.getBoolean("sandbox_ready"));

        // 5. Verify Hidden API unlocker returns a valid mode without throwing
        String unlockMode = ApkSandboxRuntime.ensureHiddenApiExemptions("proj_sb_test");
        assertNotNull(unlockMode);
        assertFalse(unlockMode.isEmpty());

        // 6. Verify host self-recursion detection
        ApkSandboxRuntime.SandboxSession dummySess = new ApkSandboxRuntime.SandboxSession(
            "p", "k", "com.termux", "Termux", fakeApk, nativeOut, nativeOut, nativeOut, nativeOut,
            null, null, null, null, null, "com.termux.app.apkbuilder.ApkBuilderActivity",
            java.util.Collections.emptyList(), new java.util.LinkedHashMap<>());
        assertTrue(ApkSandboxRuntime.isHostSelfRecursiveActivity(mCtx, dummySess, ".app.apkbuilder.ApkBuilderActivity"));
        assertTrue(ApkSandboxRuntime.isHostSelfRecursiveActivity(mCtx, dummySess, "com.termux.app.apkbuilder.NativeLivePreviewActivity"));
        assertFalse(ApkSandboxRuntime.isHostSelfRecursiveActivity(mCtx, dummySess, ".MainActivity"));
    }

    @Test
    public void test31_inlineSandboxNineSixteenBoundsProjectionAndScrollClipping() {
        // Standard 9:16 phone viewport (324 x 576 CSS px) at 3x density fully visible
        ApkBuilderActivity.ProjectedBounds full = ApkBuilderActivity.projectCssBoundsToPixels(
            18f, 120f, 324f, 576f, 56f, 780f, 3.0f);
        assertTrue(full.visibleInClip);
        assertEquals(54, full.leftPx);
        assertEquals(360, full.topPx);
        assertEquals(972, full.widthPx);
        assertEquals(1728, full.heightPx);
        org.junit.Assert.assertNull(full.clipRect);
        // Verify exact 9:16 ratio (972 / 1728 == 9 / 16)
        assertEquals(972 * 16, 1728 * 9);

        // Partially scrolled under topbar (top=-40 CSS, clipTop=56 CSS) -> clips top 96*3=288px cleanly
        ApkBuilderActivity.ProjectedBounds clipped = ApkBuilderActivity.projectCssBoundsToPixels(
            18f, -40f, 324f, 576f, 56f, 780f, 3.0f);
        assertTrue(clipped.visibleInClip);
        assertNotNull(clipped.clipRect);
        assertEquals(288, clipped.clipRect.top);
        assertEquals(1728, clipped.clipRect.bottom);

        // Scrolled completely off-screen -> hidden cleanly
        ApkBuilderActivity.ProjectedBounds offscreen = ApkBuilderActivity.projectCssBoundsToPixels(
            18f, -700f, 324f, 576f, 56f, 780f, 3.0f);
        assertFalse(offscreen.visibleInClip);
    }

    @Test
    public void test32_fix58AntiFreezeGuardsIframeExclusionAndFreezeCircuitBreaker() throws Exception {
        // 1. LiveAppPreviewManager must exclude assets/apk_builder_studio/*.html to prevent recursive Studio iframes
        JSONObject proj = mProjects.createProject("user_f58", "TermuxLikeProj", "com.termux", "java", "xml", "java_xml", null);
        File projDir = new File(proj.getString("source_location"));
        ProjectManagerAndScaffolder.writeText(new File(projDir, "app/src/main/assets/apk_builder_studio/index.html"), "<html>studio</html>");
        ProjectManagerAndScaffolder.writeText(new File(projDir, "app/src/main/assets/user_page.html"), "<html>user</html>");

        LiveAppPreviewManager mgr = new LiveAppPreviewManager(mCtx, mDb);
        JSONObject state = mgr.buildLivePreviewState("user_f58", proj);
        String webEntriesStr = state.getJSONArray("web_entries").toString();
        assertFalse("Must exclude apk_builder_studio/index.html", webEntriesStr.contains("apk_builder_studio"));
        assertTrue("Must keep real user HTML assets", webEntriesStr.contains("user_page.html"));

        // 2. Verify Freeze-Breadcrumb Circuit Breaker lifecycle
        String fp = "/fake/app-debug.apk:12345:999999";
        ApkSandboxRuntime.clearInlineBlocklist(mCtx);
        assertFalse(ApkSandboxRuntime.isInlineBlocked(mCtx, fp));
        ApkSandboxRuntime.markInlineMountPending(mCtx, fp);
        // Simulate process killed while pending -> reconcile promotes to blocklist!
        assertEquals(fp, ApkSandboxRuntime.reconcilePreviousFreezeBreadcrumb(mCtx));
        assertTrue(ApkSandboxRuntime.isInlineBlocked(mCtx, fp));
        // Clearing blocklist restores normal inline execution
        ApkSandboxRuntime.clearInlineBlocklist(mCtx);
        assertFalse(ApkSandboxRuntime.isInlineBlocked(mCtx, fp));

        // 3. Verify same-package isolation check
        File fakeApk = new File(mTempRoot, "same_pkg.apk");
        ProjectManagerAndScaffolder.writeText(fakeApk, "FAKE");
        ApkSandboxRuntime.SandboxSession samePkgSess = new ApkSandboxRuntime.SandboxSession(
            "p", "k", mCtx.getPackageName(), "Host", fakeApk, mTempRoot, mTempRoot, mTempRoot, mTempRoot,
            null, null, null, null, null, mCtx.getPackageName() + ".MainActivity",
            java.util.Collections.emptyList(), new java.util.LinkedHashMap<>());
        assertTrue(ApkSandboxRuntime.isSamePackageAsHost(mCtx, samePkgSess));
    }

    @Test
    public void test33_fix60ZeroInstallDebugApkParityHelpers() throws Exception {
        // 1. Verify Debug APK is prioritized over Release APK when both exist on disk
        JSONObject proj = mProjects.createProject("user_f60", "DebugParityApp", "com.demo.parity", "kotlin", "compose", "compose_app", null);
        File projDir = new File(proj.getString("source_location"));
        File relApk = new File(projDir, "app/build/outputs/apk/release/app-release.apk");
        File dbgApk = new File(projDir, "app/build/outputs/apk/debug/app-debug.apk");
        relApk.getParentFile().mkdirs();
        dbgApk.getParentFile().mkdirs();
        ProjectManagerAndScaffolder.writeText(relApk, "FAKE_RELEASE");
        ProjectManagerAndScaffolder.writeText(dbgApk, "FAKE_DEBUG");

        File chosen = LiveAppPreviewManager.findLatestApkOnDisk(mDb, "user_f60", proj.getString("id"), projDir);
        assertNotNull(chosen);
        assertEquals("app-debug.apk", chosen.getName());

        // 2. Verify ViewTree keyed tag transfer copies Lifecycle/ViewModel/Compose tags from DecorView -> contentView
        android.widget.FrameLayout fakeDecor = new android.widget.FrameLayout(mCtx);
        android.widget.FrameLayout fakeContent = new android.widget.FrameLayout(mCtx);
        int tagA = 0x7f0a0001;
        int tagB = 0x7f0a0002;
        fakeDecor.setTag(tagA, "MockLifecycleOwner");
        fakeDecor.setTag(tagB, "MockComposeRecomposer");
        int copied = ApkSandboxRuntime.transferViewTreeTags(fakeDecor, fakeContent);
        assertEquals(2, copied);
        assertEquals("MockLifecycleOwner", fakeContent.getTag(tagA));
        assertEquals("MockComposeRecomposer", fakeContent.getTag(tagB));

        // 3. Verify GuestPluginContext isolated file/database/external dirs stay inside sandboxDataDir
        File sbData = new File(mTempRoot, "sb_parity_data");
        File sbFiles = new File(sbData, "files");
        File sbCache = new File(sbData, "cache");
        sbFiles.mkdirs();
        sbCache.mkdirs();
        ApkSandboxRuntime.SandboxSession sess = new ApkSandboxRuntime.SandboxSession(
            "p60", "k60", "com.demo.parity", "ParityApp", dbgApk, mTempRoot, sbData, sbFiles, sbCache,
            null, null, mCtx.getResources(), mCtx.getAssets(), mCtx.getClassLoader(),
            "com.demo.parity.MainActivity", java.util.Collections.singletonList("com.demo.parity.MainActivity"),
            new java.util.LinkedHashMap<>());
        ApkSandboxRuntime.GuestPluginContext gCtx = new ApkSandboxRuntime.GuestPluginContext(mCtx, sess, 0, null);
        assertEquals(sbData, gCtx.getDataDir());
        assertTrue(gCtx.getDatabasePath("notes.db").getAbsolutePath().startsWith(sbData.getAbsolutePath()));
        assertTrue(gCtx.getExternalFilesDir("pics").getAbsolutePath().startsWith(sbData.getAbsolutePath()));
        try (java.io.FileOutputStream fos = gCtx.openFileOutput("hello.txt", android.content.Context.MODE_PRIVATE)) {
            fos.write("sandbox-ok".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        assertTrue(new File(sbFiles, "hello.txt").isFile());
        assertTrue(gCtx.deleteFile("hello.txt"));
        assertFalse(new File(sbFiles, "hello.txt").exists());
    }

    @Test
    public void test34_fix61SelfPreviewDepthGuardAndGuestServerCleanup() {
        assertEquals("apkbuilder_sandbox_depth", ApkSandboxRuntime.EXTRA_SANDBOX_DEPTH);
        // Host ClassLoader must never be stopped by stopGuestLocalServerIfLoaded()
        ApkSandboxRuntime.stopGuestLocalServerIfLoaded(ApkSandboxRuntime.class.getClassLoader());
        ApkSandboxRuntime.stopGuestLocalServerIfLoaded(null);
    }

    @Test
    public void test35_fix62PersistentDiskBackedKeystoreRecoveryWalAndCleanDelete() throws Exception {
        String owner = ApkBuilderDatabaseHelper.DEFAULT_OWNER_ID;
        JSONObject projA = mProjects.createProject(owner, "SignAppA", "com.demo.signa", "kotlin", "xml", "kotlin_xml", null);
        JSONObject projB = mProjects.createProject(owner, "SignAppB", "com.demo.signb", "kotlin", "xml", "kotlin_xml", null);
        String projAId = projA.getString("id");
        String projBId = projB.getString("id");

        File primaryKeys = new File(mTempRoot, "persistent_keys");
        File legacyKeys = new File(mTempRoot, "legacy_keys");
        ApkSigningAndAnalyzerManager mgr1 = new ApkSigningAndAnalyzerManager(mCtx, mDb, primaryKeys, legacyKeys, mArtifactsRoot);

        // 1. Generate a real PKCS12 keystore (with blank keyPassword defaulting to storePassword)
        JSONObject gen = mgr1.generateKeystore(owner, projAId, "release_key", "secret123", "", "Dev User", "StudioOrg", 25);
        String genId = gen.getString("id");
        File genKsFile = new File(gen.getString("secure_keystore_reference"));
        File genCredFile = new File(genKsFile.getParentFile(), genId + ".cred");
        File genMetaFile = new File(genKsFile.getParentFile(), genId + ".meta.json");
        assertTrue(genKsFile.isFile());
        assertTrue(genCredFile.isFile());
        assertTrue(genMetaFile.isFile());
        assertFalse(gen.getString("sha256_fingerprint").isEmpty());

        // 2. Upload those PKCS12 bytes under a .keystore filename to verify JKS/PKCS12 auto-detection!
        byte[] ksBytes = Files.readAllBytes(genKsFile.toPath());
        JSONObject uploaded = mgr1.uploadKeystore(owner, projAId, "my_release.keystore", ksBytes, "release_key", "secret123", "");
        String upId = uploaded.getString("id");
        assertEquals(gen.getString("sha256_fingerprint"), uploaded.getString("sha256_fingerprint"));
        assertTrue(new File(new File(uploaded.getString("secure_keystore_reference")).getParentFile(), upId + ".meta.json").isFile());

        // 3. Place a legacy keystore (only .p12 + .cred, NO .meta.json) inside legacyKeys to verify auto-migration!
        File legacyProjDir = new File(legacyKeys, owner + "/" + projBId);
        legacyProjDir.mkdirs();
        String legacyId = "ks_legacy0001";
        File legacyKs = new File(legacyProjDir, legacyId + ".p12");
        Files.write(legacyKs.toPath(), ksBytes);
        ProjectManagerAndScaffolder.writeText(new File(legacyProjDir, legacyId + ".cred"),
            "{\"store_pass\":\"secret123\",\"key_pass\":\"secret123\"}");

        // 4. Deleting projA must NOT delete its keystores from SIGNING_CONFIG
        assertTrue(mDb.deleteProject(projAId, owner));
        assertNotNull(mDb.getSigningConfigById(genId, owner));
        assertNotNull(mDb.getSigningConfigById(upId, owner));

        // 5. Simulate full app restart with a brand-new empty SQLite database: all 3 keystores must recover from disk!
        ApkBuilderDatabaseHelper restartedDb = new ApkBuilderDatabaseHelper(mCtx, new File(mTempRoot, "restarted_ks.db").getAbsolutePath());
        try {
            ApkSigningAndAnalyzerManager mgrRestarted = new ApkSigningAndAnalyzerManager(mCtx, restartedDb, primaryKeys, legacyKeys, mArtifactsRoot);
            List<JSONObject> recoveredList = mgrRestarted.listSigningConfigs(owner);
            assertEquals("Expected generated + uploaded + legacy keystores recovered on restart", 3, recoveredList.size());
            assertTrue("Legacy keystore should have generated .meta.json sidecar",
                new File(legacyProjDir, legacyId + ".meta.json").isFile());

            // 6. Reassign generated keystore to projB and verify assignment persists across a second restart!
            JSONObject reassigned = mgrRestarted.assignKeystoreToProject(genId, owner, projBId);
            assertEquals(projBId, reassigned.getString("project_id"));

            // 7. Delete uploaded keystore and verify both DB row and disk files are removed permanently
            assertTrue(mgrRestarted.deleteKeystore(upId, owner));
            assertFalse(new File(uploaded.getString("secure_keystore_reference")).exists());
            assertFalse(new File(new File(uploaded.getString("secure_keystore_reference")).getParentFile(), upId + ".meta.json").exists());

            ApkBuilderDatabaseHelper restartedDb2 = new ApkBuilderDatabaseHelper(mCtx, new File(mTempRoot, "restarted_ks2.db").getAbsolutePath());
            try {
                ApkSigningAndAnalyzerManager mgrRestarted2 = new ApkSigningAndAnalyzerManager(mCtx, restartedDb2, primaryKeys, legacyKeys, mArtifactsRoot);
                List<JSONObject> afterDeleteList = mgrRestarted2.listSigningConfigs(owner);
                assertEquals("Deleted keystore must NOT reappear after restart", 2, afterDeleteList.size());
                JSONObject persistedGen = restartedDb2.getSigningConfigById(genId, owner);
                assertNotNull(persistedGen);
                assertEquals("Project reassignment must survive DB restart", projBId, persistedGen.getString("project_id"));
            } finally {
                restartedDb2.close();
            }
        } finally {
            restartedDb.close();
        }

        // 8. Secret filter must block apkbuilder-keystores/ paths from ever being pushed to GitHub
        assertTrue(ProjectManagerAndScaffolder.isBlockedSecret("apkbuilder-keystores/local_developer/proj/testkey_untrusted.jks"));
    }

    @Test
    public void test36_fix66ProotDistroManagerPresetsCatalogAndEmbeddedX11Scripts() throws Exception {
        // 1. Verify all 6 curated modified distro presets (Ubuntu 26.04, Debian 13, Kali, Alpine, Arch, Fedora)
        List<ProotDistroManager.ModifiedDistroPreset> presets = ProotDistroManager.getModifiedPresets();
        assertEquals(6, presets.size());
        assertEquals("ubuntu:26.04", ProotDistroManager.findPreset("ubuntu").ociImage);
        assertEquals("debian:trixie", ProotDistroManager.findPreset("debian").ociImage);
        assertEquals("kalilinux/kali-rolling", ProotDistroManager.findPreset("kali").ociImage);
        assertEquals("alpine:3.25", ProotDistroManager.findPreset("alpine").ociImage);
        assertEquals("menci/archlinuxarm:base", ProotDistroManager.findPreset("archlinux").ociImage);
        assertEquals("fedora:45", ProotDistroManager.findPreset("fedora").ociImage);
        String archInstall = ProotDistroManager.buildInstallDistroScript("archlinux", "", true, "xfce");
        assertTrue(archInstall.contains("menci/archlinuxarm:base"));
        assertTrue(archInstall.contains("ghcr.io/fwcd/archlinux:latest"));
        assertTrue(archInstall.contains("DisableSandbox"));
        assertTrue(archInstall.contains("CheckSpace"));

        // 2. Verify embedded Termux:X11 (:lorie) launch script & GPU backend selectors
        String virglScript = ProotDesktopPreset.buildEmbeddedX11LaunchScript(
            "/data/app/base.apk", "ubuntu", ProotDesktopPreset.DE_XFCE, ProotDesktopPreset.GPU_VIRGL, true);
        assertTrue(virglScript.contains("com.termux.x11.CmdEntryPoint :0"));
        assertTrue(virglScript.contains("virgl_test_server_android"));
        assertTrue(virglScript.contains("GALLIUM_DRIVER=virpipe"));
        assertTrue(virglScript.contains("pulseaudio --start"));

        String turnipScript = ProotDesktopPreset.buildEmbeddedX11LaunchScript(
            "/data/app/base.apk", "debian", ProotDesktopPreset.DE_LXQT, ProotDesktopPreset.GPU_TURNIP, false);
        assertTrue(turnipScript.contains("MESA_LOADER_DRIVER_OVERRIDE=zink"));
        assertTrue(turnipScript.contains("TU_DEBUG=noconform"));
        assertTrue(turnipScript.contains("startlxqt"));
        assertFalse(turnipScript.contains("pulseaudio --start"));

        // 3. Verify 1-Tap Desktop Apps catalog, zero-subprocess rootfs detection & --no-sandbox patch
        File fakeRootfsRoot = new File(mTempRoot, "proot_rootfs");
        File ubuntuRootfs = new File(fakeRootfsRoot, "ubuntu");
        File debianRootfs = new File(fakeRootfsRoot, "debian");
        new File(ubuntuRootfs, "usr/bin").mkdirs();
        new File(debianRootfs, "usr/bin").mkdirs();
        ProjectManagerAndScaffolder.writeText(new File(ubuntuRootfs, "usr/bin/startxfce4"), "#!/bin/sh\n");
        ProjectManagerAndScaffolder.writeText(new File(ubuntuRootfs, "usr/bin/chromium"), "#!/bin/sh\n");
        ProjectManagerAndScaffolder.writeText(new File(ubuntuRootfs, "usr/bin/code"), "#!/bin/sh\n");

        java.util.Set<String> detectedApps = ProotDesktopAppCatalog.detectInstalledAppsInRootfs(ubuntuRootfs);
        assertTrue(detectedApps.contains("chromium"));
        assertTrue(detectedApps.contains("vscode"));
        assertFalse(detectedApps.contains("blender"));

        String chromeInstall = ProotDesktopAppCatalog.buildInstallAppScript("ubuntu", "chromium");
        assertTrue(chromeInstall.contains("--no-sandbox"));
        String vscodeInstall = ProotDesktopAppCatalog.buildInstallAppScript("ubuntu", "vscode");
        assertTrue(vscodeInstall.contains("linux-deb-arm64"));
        assertTrue(vscodeInstall.contains("--no-sandbox"));

        // 4. Verify persistent state last-used sorting & isolated storage outside keystores
        File prootStateDir = new File(mTempRoot, ".gitforge-proot");
        File prootBackupsDir = new File(mTempRoot, "proot-backups");
        ProotDistroManager mgr = new ProotDistroManager(mCtx, prootStateDir, prootBackupsDir, fakeRootfsRoot);
        mgr.recordDistroUsed("ubuntu");
        Thread.sleep(15L);
        mgr.recordDistroUsed("debian");
        mgr.recordAppUsed("firefox");

        JSONObject payload = mgr.buildDistrosAndAppsPayload("");
        assertTrue(payload.getBoolean("ok"));
        assertEquals(2, payload.getInt("installed_count"));
        // Most recently used installed distro ('debian') must sort first
        assertEquals("debian", payload.getJSONArray("distros").getJSONObject(0).getString("alias"));
        assertEquals("ubuntu", payload.getJSONArray("distros").getJSONObject(1).getString("alias"));
        assertTrue(payload.getJSONArray("distros").getJSONObject(1).getBoolean("desktop_installed"));
        // Most recently used desktop app ('firefox') must sort first
        assertEquals("firefox", payload.getJSONArray("desktop_apps").getJSONObject(0).getString("id"));
        assertTrue(new File(prootStateDir, "state.json").isFile());
    }

    @Test
    public void test37_fix67Phase4AiAssistantProotToolBridgeAndSafetyGate() throws Exception {
        // 1. Verify canonical tool alias normalization for all 6 PRoot tools
        assertEquals("proot_list_distros", AiAgentOrchestrator.extractCanonicalToolName(new JSONObject().put("tool", "list_proot_distros")));
        assertEquals("proot_install_distro", AiAgentOrchestrator.extractCanonicalToolName(new JSONObject().put("tool", "install_proot_distro")));
        assertEquals("proot_exec", AiAgentOrchestrator.extractCanonicalToolName(new JSONObject().put("tool", "proot_run")));
        assertEquals("proot_setup_desktop", AiAgentOrchestrator.extractCanonicalToolName(new JSONObject().put("tool", "setup_proot_desktop")));
        assertEquals("proot_install_app", AiAgentOrchestrator.extractCanonicalToolName(new JSONObject().put("tool", "install_proot_app")));
        assertEquals("proot_desktop_control", AiAgentOrchestrator.extractCanonicalToolName(new JSONObject().put("tool", "proot_launch_desktop")));

        // 2. Prepare synthetic PRoot container rootfs & isolated manager
        File fakeRootfsRoot = new File(mTempRoot, "p4_rootfs");
        File ubuntuRootfs = new File(fakeRootfsRoot, "ubuntu");
        new File(ubuntuRootfs, "usr/bin").mkdirs();
        ProjectManagerAndScaffolder.writeText(new File(ubuntuRootfs, "usr/bin/apt-get"), "#!/bin/sh\n");
        File p4StateDir = new File(mTempRoot, "p4_state");
        File p4BackupsDir = new File(mTempRoot, "p4_backups");
        ProotDistroManager prootMgr = new ProotDistroManager(mCtx, p4StateDir, p4BackupsDir, fakeRootfsRoot);

        // 3. Mock LLM driving 2-step autonomous PRoot workflow WITHOUT any active Android project
        final AtomicInteger llmTurn = new AtomicInteger(0);
        final java.util.List<String> executedShellCmds = new java.util.ArrayList<>();
        AiAppAssistantEngine.AiHttpClient mockLlm = (method, url, headers, body) -> {
            if ("GET".equalsIgnoreCase(method)) {
                return new AiAppAssistantEngine.HttpResponse(200, "{\"data\":[]}", java.util.Collections.emptyMap());
            }
            int step = llmTurn.incrementAndGet();
            String replyJson;
            if (step == 1) {
                replyJson = "{\"thought\":\"Inspect PRoot distros, run uname inside ubuntu, install Chromium, and launch embedded X11.\","
                    + "\"tool_calls\":["
                    + "{\"tool\":\"proot_list_distros\",\"args\":{}},"
                    + "{\"tool\":\"proot_exec\",\"args\":{\"alias\":\"ubuntu\",\"command\":\"uname -m\"}},"
                    + "{\"tool\":\"proot_install_app\",\"args\":{\"alias\":\"ubuntu\",\"app_id\":\"chromium\"}},"
                    + "{\"tool\":\"proot_desktop_control\",\"args\":{\"action\":\"launch\",\"alias\":\"ubuntu\",\"desktop\":\"xfce\",\"gpu\":\"virgl\",\"audio\":true}},"
                    + "{\"tool\":\"proot_exec\",\"args\":{\"alias\":\"ubuntu\",\"command\":\"rm -rf /\"}}"
                    + "],\"final_response\":\"\"}";
            } else {
                replyJson = "{\"thought\":\"All PRoot checks and installs succeeded and dangerous command was blocked.\","
                    + "\"tool_calls\":[],"
                    + "\"final_response\":\"Ubuntu PRoot is ready with Chromium (--no-sandbox) and embedded X11 VirGL launched.\"}";
            }
            try {
                JSONObject resp = new JSONObject()
                    .put("choices", new org.json.JSONArray().put(
                        new JSONObject().put("message", new JSONObject().put("content", replyJson))));
                return new AiAppAssistantEngine.HttpResponse(200, resp.toString(), java.util.Collections.emptyMap());
            } catch (Exception e) {
                throw new IOException(e);
            }
        };

        AiAgentOrchestrator.ShellRunner mockShell = (workDir, command, timeoutSec, cancelFlag, procRef) -> {
            executedShellCmds.add(command);
            return new AiAgentOrchestrator.ShellResult(0, "aarch64\nOK\n", false);
        };
        AiAgentOrchestrator.FileDownloader mockDl = (url, dest) -> new JSONObject().put("size_bytes", 0).put("sha256", "");

        AiAppAssistantEngine ai = new AiAppAssistantEngine(mCtx, mDb, mProjects, mCache, mKeysRoot, mockLlm);
        ai.saveAiConfig("user_p4", new JSONObject()
            .put("provider", "openai")
            .put("api_key", "sk-test-phase4-1234567890abcdef")
            .put("model_id", "gpt-4o-mini"));

        AiAgentOrchestrator orch = new AiAgentOrchestrator(mCtx, mDb, mProjects, ai, mockShell, mockDl, prootMgr);
        JSONObject sess = orch.runUserTurnSynchronously("user_p4", new JSONObject()
            .put("project_id", "")
            .put("message", "Check PRoot distros, run uname -m in ubuntu, install Chromium, and launch XFCE with VirGL")
            .put("auto_approve", true));

        assertEquals("IDLE", sess.getString("status"));
        assertEquals(3, executedShellCmds.size());
        assertTrue(executedShellCmds.get(0).contains("proot-distro login 'ubuntu'"));
        assertTrue(executedShellCmds.get(0).contains("uname -m"));
        assertTrue(executedShellCmds.get(1).contains("--no-sandbox"));
        assertTrue(executedShellCmds.get(2).contains("com.termux.x11.CmdEntryPoint :0"));
        assertTrue(executedShellCmds.get(2).contains("GALLIUM_DRIVER=virpipe"));

        // Verify dangerous rm -rf / inside proot_exec was blocked cleanly in timeline
        String timelineStr = sess.getJSONArray("timeline").toString();
        assertTrue(timelineStr.contains("Blocked dangerous command inside PRoot"));
        assertTrue(timelineStr.contains("Ubuntu PRoot is ready"));

        // Verify persistent PRoot state recorded both distro & app usage
        JSONObject st = prootMgr.readState();
        assertTrue(st.getJSONObject("distro_last_used").optLong("ubuntu", 0L) > 0L);
        assertTrue(st.getJSONObject("app_last_used").optLong("chromium", 0L) > 0L);
        assertEquals("virgl", st.getString("preferred_gpu"));
    }

    @Test
    public void test38_fix68ProotV5ContainersDiscoveryListParserAndIdempotentInstall() throws Exception {
        // 1. Simulate proot-distro v5.x directory layout: containers/ubuntu/rootfs (with empty v4 installed-rootfs)
        File v4Root = new File(mTempRoot, "v4_empty_rootfs");
        v4Root.mkdirs();
        File v5Containers = new File(mTempRoot, "v5_containers");
        File v5UbuntuRootfs = new File(v5Containers, "ubuntu/rootfs");
        new File(v5UbuntuRootfs, "usr/bin").mkdirs();
        ProjectManagerAndScaffolder.writeText(new File(v5UbuntuRootfs, "usr/bin/startxfce4"), "#!/bin/sh\n");
        ProjectManagerAndScaffolder.writeText(new File(v5UbuntuRootfs, "usr/bin/firefox"), "#!/bin/sh\n");

        File xdgContainers = new File(mTempRoot, "xdg_containers");
        File xdgKaliRootfs = new File(xdgContainers, "kali/rootfs");
        new File(xdgKaliRootfs, "usr/bin").mkdirs();
        ProjectManagerAndScaffolder.writeText(new File(xdgKaliRootfs, "usr/bin/nmap"), "#!/bin/sh\n");

        File stDir = new File(mTempRoot, "f68_state");
        File bkDir = new File(mTempRoot, "f68_backups");
        ProotDistroManager mgr = new ProotDistroManager(mCtx, stDir, bkDir, v4Root, v5Containers, xdgContainers);

        JSONObject payload = mgr.buildDistrosAndAppsPayload("ubuntu");
        assertTrue(payload.getBoolean("ok"));
        assertEquals("Both v5.x containers/ubuntu/rootfs and XDG containers/kali/rootfs must be discovered",
            2, payload.getInt("installed_count"));
        assertEquals("ubuntu", payload.getString("target_app_distro"));

        // Verify ubuntu card is marked installed with detected XFCE desktop and firefox app
        boolean sawUbuntuInstalled = false;
        org.json.JSONArray distros = payload.getJSONArray("distros");
        for (int i = 0; i < distros.length(); i++) {
            JSONObject d = distros.getJSONObject(i);
            if ("ubuntu".equals(d.getString("alias"))) {
                assertTrue(d.getBoolean("installed"));
                assertTrue(d.getBoolean("desktop_installed"));
                assertEquals("xfce", d.getString("detected_desktop"));
                sawUbuntuInstalled = true;
            }
        }
        assertTrue(sawUbuntuInstalled);

        boolean sawFirefoxInstalled = false;
        org.json.JSONArray apps = payload.getJSONArray("desktop_apps");
        for (int i = 0; i < apps.length(); i++) {
            JSONObject a = apps.getJSONObject(i);
            if ("firefox".equals(a.getString("id"))) {
                assertTrue("Expected firefox detected inside v5 containers/ubuntu/rootfs", a.getBoolean("installed"));
                sawFirefoxInstalled = true;
            }
        }
        assertTrue(sawFirefoxInstalled);

        // 2. Verify `proot-distro list` parser handles both v5.x and v4.x output formats
        String v5List = "Installed containers:\n  * ubuntu (ubuntu:26.04)\n  * mydev\n\nSupported distributions:\n  * alpine\n";
        java.util.Set<String> v5Parsed = ProotDistroManager.parseInstalledAliasesFromListOutput(v5List);
        assertTrue(v5Parsed.contains("ubuntu"));
        assertTrue(v5Parsed.contains("mydev"));
        assertFalse(v5Parsed.contains("alpine"));

        String v4List = "Supported distributions:\n  * Ubuntu < ubuntu > (installed)\n  * Debian < debian >\n";
        java.util.Set<String> v4Parsed = ProotDistroManager.parseInstalledAliasesFromListOutput(v4List);
        assertTrue(v4Parsed.contains("ubuntu"));
        assertFalse(v4Parsed.contains("debian"));

        // 3. Verify idempotent install script checks v5/XDG/v4 dirs before calling proot-distro install
        String idempScript = ProotDistroManager.buildInstallDistroScript("ubuntu", "", true, "xfce");
        assertTrue(idempScript.contains("ALREADY_INSTALLED=1"));
        assertTrue(idempScript.contains("var/lib/proot-distro/containers/"));
        assertTrue(idempScript.contains(".local/share/proot-distro/containers/"));
        assertTrue(idempScript.contains("reusing existing container"));

        String resetScript = ProotDistroManager.buildResetDistroScript("ubuntu");
        assertTrue(resetScript.contains("proot-distro reset 'ubuntu'"));
    }

    @Test
    public void test39_fix69EmbeddedX11NoPgrepSelfMatchXkbAndPreflightVerification() {
        String launch = ProotDesktopPreset.buildEmbeddedX11LaunchScript(
            "/data/app/base.apk", "ubuntu", ProotDesktopPreset.DE_XFCE, ProotDesktopPreset.GPU_VIRGL, true);
        // Must NEVER use unescaped pgrep -f 'com.termux.x11.CmdEntryPoint' that matches sh -c itself
        assertFalse(launch.contains("pgrep -f 'com.termux.x11.CmdEntryPoint'"));
        assertFalse(launch.contains("pgrep -f 'virgl_test_server_android'"));
        assertTrue(launch.contains("pgrep -f '[a]pp_process.*[C]mdEntryPoint|[t]ermux-x11'"));
        assertTrue(launch.contains("pgrep -f '[v]irgl_test_server_android'"));
        // Must resolve XKB_CONFIG_ROOT, wait for real X0 socket, run preflight check, and log errors
        assertTrue(launch.contains("XKB_CONFIG_ROOT"));
        assertTrue(launch.contains(".X11-unix/X0"));
        assertTrue(launch.contains("x11-server.log"));
        assertTrue(launch.contains("Setup DE"));
        assertTrue(launch.contains(ProotDesktopPreset.GUEST_CLEAN_PATH));

        String stop = ProotDesktopPreset.buildStopDaemonsScript();
        assertFalse(stop.contains("pkill -f 'com.termux.x11.CmdEntryPoint'"));
        assertTrue(stop.contains("pkill -f '[a]pp_process.*[C]mdEntryPoint'"));
        assertTrue(stop.contains(".X11-unix/X0"));

        String boot = ProotDistroManager.buildBootstrapProotScript();
        assertTrue(boot.contains("xkeyboard-config"));

        // Verify fix70 nativeLibraryDir propagation & extracted libXlorie.so resolution
        String launchWithNative = ProotDesktopPreset.buildEmbeddedX11LaunchScript(
            "/data/app/base.apk", "/data/app/lib/arm64", "ubuntu", ProotDesktopPreset.DE_XFCE, ProotDesktopPreset.GPU_SOFTWARE, true);
        assertTrue(launchWithNative.contains("NATIVE_LIB_DIR='/data/app/lib/arm64'"));
        assertTrue(launchWithNative.contains("TERMUX_X11_NATIVE_LIB_DIR=\"$NATIVE_LIB_DIR\""));
        assertTrue(launchWithNative.contains("libXlorie.so"));
        assertTrue(launchWithNative.contains("logcat -d"));
    }

    @Test
    public void test40_fix71X11BlackScreenHardeningKeepAliveSocketGpuFallbackAndAudioGuard() {
        // 1. Socket/IPC mismatch fix: stale socket probe, -listen tcp, explicit $PREFIX/tmp:/tmp bind, and DISPLAY fallback
        String virglLaunch = ProotDesktopPreset.buildEmbeddedX11LaunchScript(
            "/data/app/base.apk", "/data/app/lib/arm64", "ubuntu", ProotDesktopPreset.DE_XFCE, ProotDesktopPreset.GPU_VIRGL, true);
        assertTrue(virglLaunch.contains("-listen tcp"));
        assertTrue(virglLaunch.contains("--shared-tmp -- /bin/sh -c"));
        assertTrue(virglLaunch.contains("if [ -S /tmp/.X11-unix/X0 ]; then export DISPLAY=:0; else export DISPLAY=127.0.0.1:0; fi"));
        // Verify fix74 glycin/bwrap passthrough shim & clean D-Bus session startup
        assertTrue(virglLaunch.contains("GITFORGE_PROOT_BWRAP_SHIM"));
        assertTrue(virglLaunch.contains("dbus-run-session"));
        assertTrue(virglLaunch.contains("unset DBUS_SESSION_BUS_ADDRESS"));
        assertTrue(virglLaunch.contains("Stale or unresponsive :0 socket detected"));

        // 2. GPU acceleration incompatibility fix: VirGL + Turnip (/dev/kgsl-3d0) + GLX probe auto-fallback to llvmpipe + xfwm4 use_compositing=false
        assertTrue(virglLaunch.contains("auto-falling back to Mesa software (llvmpipe)"));
        assertTrue(virglLaunch.contains("use_compositing\" type=\"bool\" value=\"false\""));
        assertTrue(virglLaunch.contains("glxinfo -B"));
        assertTrue(virglLaunch.contains("xset s off -dpms s noblank"));

        String turnipLaunch = ProotDesktopPreset.buildEmbeddedX11LaunchScript(
            "/data/app/base.apk", "/data/app/lib/arm64", "debian", ProotDesktopPreset.DE_XFCE, ProotDesktopPreset.GPU_TURNIP, false);
        assertTrue(turnipLaunch.contains("/dev/kgsl-3d0"));
        assertTrue(turnipLaunch.contains("EFFECTIVE_GPU='software'"));

        // 3. Audio / PulseAudio deadlock fix: non-blocking TCP 4713 probe, NO_AT_BRIDGE=1, autospawn=no, unset PULSE_SERVER when disabled/unresponsive
        assertTrue(virglLaunch.contains("NO_AT_BRIDGE=1"));
        assertTrue(virglLaunch.contains("autospawn = no"));
        assertTrue(virglLaunch.contains("4713"));
        assertTrue(virglLaunch.contains("unset PULSE_SERVER"));
        assertTrue(turnipLaunch.contains("PULSE_READY=0"));

        // 4. Desktop setup script also disables xfwm4 hardware compositor & screen lockers
        String setup = ProotDesktopPreset.buildDesktopSetupScript("ubuntu", ProotDesktopPreset.DE_XFCE);
        assertTrue(setup.contains("use_compositing"));
        assertTrue(setup.contains("NO_AT_BRIDGE=1"));
        assertTrue(setup.contains("autospawn = no"));
    }

    @Test
    public void test41_fix75TurboIncrementalGradleFlagsFallbackAndAssetHotRepackage() throws Exception {
        // 1. Verify Debug Turbo Gradle args include warm daemon, parallel, VFS watch, config cache & testOnly=false
        TurboBuildAccelerator.TurboConfig cfg = new TurboBuildAccelerator.TurboConfig(true, true, true, true, 4);
        List<String> dbgArgs = TurboBuildAccelerator.buildTurboGradleArgs(
            java.util.Arrays.asList("/bin/sh", "./gradlew"), ":app:assembleDebug", "debug", "apk",
            true, "/usr/bin/aapt2", cfg);
        assertTrue(dbgArgs.contains("--daemon"));
        assertTrue(dbgArgs.contains("--parallel"));
        assertTrue(dbgArgs.contains("--max-workers=4"));
        assertTrue(dbgArgs.contains("--build-cache"));
        assertTrue(dbgArgs.contains("--configuration-cache"));
        assertTrue(dbgArgs.contains("-Dorg.gradle.vfs.watch=true"));
        assertTrue(dbgArgs.contains("-Pandroid.injected.testOnly=false"));
        assertTrue(dbgArgs.contains("-Pandroid.aapt2FromMavenOverride=/usr/bin/aapt2"));

        // 2. Verify Release builds omit debug-only flags cleanly
        List<String> relArgs = TurboBuildAccelerator.buildTurboGradleArgs(
            java.util.Collections.singletonList("./gradlew"), ":app:assembleRelease", "release", "apk",
            false, null, cfg);
        assertFalse(relArgs.contains("-Pandroid.injected.testOnly=false"));

        // 3. Verify configuration-cache failure detection & safe stripping fallback
        assertTrue(TurboBuildAccelerator.isConfigurationCacheFailure("Configuration cache problems found in this build."));
        assertTrue(TurboBuildAccelerator.isConfigurationCacheFailure("Invocation of 'Task.project' at execution time is unsupported."));
        assertFalse(TurboBuildAccelerator.isConfigurationCacheFailure("error: cannot find symbol MainActivity"));
        List<String> stripped = TurboBuildAccelerator.stripConfigurationCacheArgs(dbgArgs);
        assertFalse(stripped.contains("--configuration-cache"));
        assertTrue(stripped.contains("--no-configuration-cache"));

        // 4. Verify Asset-Only Hot-Repackage fast-path end-to-end
        File projDir = new File(mTempRoot, "hot_proj");
        File srcJava = new File(projDir, "app/src/main/java/com/demo/Main.java");
        File assetsDir = new File(projDir, "app/src/main/assets");
        File indexAsset = new File(assetsDir, "index.html");
        ProjectManagerAndScaffolder.writeText(srcJava, "package com.demo; class Main {}");
        ProjectManagerAndScaffolder.writeText(indexAsset, "<h1>v1</h1>");

        // Build base synthetic Debug APK containing STORED resources.arsc + stale META-INF/CERT.SF + old asset
        File baseApk = new File(mTempRoot, "base-debug.apk");
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(baseApk))) {
            zos.putNextEntry(new ZipEntry("AndroidManifest.xml"));
            zos.write("<manifest/>".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();

            byte[] arsc = "ARSC-STORED-BYTES".getBytes(StandardCharsets.UTF_8);
            ZipEntry arscEntry = new ZipEntry("resources.arsc");
            arscEntry.setMethod(ZipEntry.STORED);
            arscEntry.setSize(arsc.length);
            arscEntry.setCompressedSize(arsc.length);
            java.util.zip.CRC32 crc = new java.util.zip.CRC32();
            crc.update(arsc);
            arscEntry.setCrc(crc.getValue());
            zos.putNextEntry(arscEntry);
            zos.write(arsc);
            zos.closeEntry();

            zos.putNextEntry(new ZipEntry("META-INF/CERT.SF"));
            zos.write("old-sig".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();

            zos.putNextEntry(new ZipEntry("assets/index.html"));
            zos.write("<h1>v1</h1>".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }

        File metaDir = new File(mTempRoot, "hot_meta");
        String fpNonAsset1 = TurboBuildAccelerator.computeNonAssetFingerprint(projDir);
        String fpAssets1 = TurboBuildAccelerator.computeAssetsFingerprint(assetsDir);
        TurboBuildAccelerator.saveHotRepackageSnapshot(metaDir, "proj_hot", baseApk, fpNonAsset1, fpAssets1);

        // Edit ONLY assets/index.html -> non-asset fingerprint stays identical, hot-repackage HITS!
        ProjectManagerAndScaffolder.writeText(indexAsset, "<h1>v2-instant</h1>");
        String fpNonAsset2 = TurboBuildAccelerator.computeNonAssetFingerprint(projDir);
        String fpAssets2 = TurboBuildAccelerator.computeAssetsFingerprint(assetsDir);
        assertEquals(fpNonAsset1, fpNonAsset2);
        assertFalse(fpAssets1.equals(fpAssets2));

        TurboBuildAccelerator.ApkSignerHook mockSigner = (unsignedApk, signedOut, pDir, log) -> {
            Files.copy(unsignedApk.toPath(), signedOut.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            return true;
        };
        ApkBuildOrchestrator.LogSink noopLog = (level, msg) -> {};
        TurboBuildAccelerator.HotRepackageResult hitRes = TurboBuildAccelerator.tryAssetOnlyHotRepackage(
            metaDir, "proj_hot", projDir, fpNonAsset2, fpAssets2, new File(mTempRoot, "hot_work"), mockSigner, noopLog);
        assertTrue("Expected Asset-Only Hot-Repackage hit", hitRes.hit);
        assertNotNull(hitRes.artifact);
        try (java.util.zip.ZipFile outZf = new java.util.zip.ZipFile(hitRes.artifact)) {
            assertNull("Old META-INF/CERT.SF must be stripped before re-signing", outZf.getEntry("META-INF/CERT.SF"));
            ZipEntry arscOut = outZf.getEntry("resources.arsc");
            assertNotNull(arscOut);
            assertEquals("STORED resources.arsc compression method must be preserved", ZipEntry.STORED, arscOut.getMethod());
            ZipEntry idxOut = outZf.getEntry("assets/index.html");
            assertNotNull(idxOut);
            java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
            try (java.io.InputStream is = outZf.getInputStream(idxOut)) {
                byte[] b = new byte[1024]; int n;
                while ((n = is.read(b)) > 0) baos.write(b, 0, n);
            }
            assertEquals("<h1>v2-instant</h1>", new String(baos.toByteArray(), StandardCharsets.UTF_8));
        }

        // Edit Main.java -> non-asset fingerprint changes -> MUST miss & fall back to Turbo Incremental Gradle!
        ProjectManagerAndScaffolder.writeText(srcJava, "package com.demo; class Main { int x = 1; }");
        String fpNonAsset3 = TurboBuildAccelerator.computeNonAssetFingerprint(projDir);
        assertFalse(fpNonAsset1.equals(fpNonAsset3));
        TurboBuildAccelerator.HotRepackageResult missRes = TurboBuildAccelerator.tryAssetOnlyHotRepackage(
            metaDir, "proj_hot", projDir, fpNonAsset3, fpAssets2, new File(mTempRoot, "hot_work2"), mockSigner, noopLog);
        assertFalse("Code change must fall through to Turbo Incremental Gradle", missRes.hit);
    }

    @Test
    public void test42_fix76AgpIdeRedirectApkHarvestAndConfigCacheMemory() throws Exception {
        // 1. Simulate AGP 8.x IDE-injected ABI/API build output under app/build/intermediates/apk/debug/
        //    with app/build/intermediates/apk_ide_redirect_file/debug/createDebugApkListingFileRedirect/redirect.txt
        File projDir = new File(mTempRoot, "agp_redirect_proj");
        File intApkDir = new File(projDir, "app/build/intermediates/apk/debug");
        File redirectDir = new File(projDir, "app/build/intermediates/apk_ide_redirect_file/debug/createDebugApkListingFileRedirect");
        intApkDir.mkdirs();
        redirectDir.mkdirs();

        File apkFile = createValidSyntheticApk(intApkDir, "app-arm64-v8a-debug.apk");
        ProjectManagerAndScaffolder.writeText(new File(intApkDir, "output-metadata.json"),
            "{\"version\":3,\"elements\":[{\"type\":\"SINGLE\",\"outputFile\":\"app-arm64-v8a-debug.apk\"}]}");
        ProjectManagerAndScaffolder.writeText(new File(redirectDir, "redirect.txt"),
            "#- File Locator -\nlistingFile=../../../apk/debug/output-metadata.json\n");

        File resolved = TurboBuildAccelerator.resolveAgpRedirectedApk(projDir, "debug");
        assertNotNull("Expected AGP redirect.txt -> output-metadata.json to resolve intermediates APK", resolved);
        assertEquals(apkFile.getCanonicalPath(), resolved.getCanonicalPath());

        // LiveAppPreviewManager must also discover intermediates/apk/debug APKs
        File lpFound = LiveAppPreviewManager.findNewestDebugApkOnDisk(projDir);
        assertNotNull(lpFound);
        assertEquals(apkFile.getCanonicalPath(), lpFound.getCanonicalPath());

        // 2. Verify configuration-cache failure detection on "Configuration cache entry stored with 1 problem."
        assertTrue(TurboBuildAccelerator.isConfigurationCacheFailure("Configuration cache entry stored with 1 problem."));

        // 3. Verify per-project config-cache incompatibility cache & auto-invalidation when build.gradle changes
        File appBuildGradle = new File(projDir, "app/build.gradle");
        ProjectManagerAndScaffolder.writeText(appBuildGradle, "// v1\n");
        File metaDir = new File(mTempRoot, "cc_meta");
        assertFalse(TurboBuildAccelerator.isProjectKnownConfigCacheIncompatible(metaDir, "proj_cc", projDir));
        TurboBuildAccelerator.markProjectConfigCacheIncompatible(metaDir, "proj_cc", projDir);
        assertTrue(TurboBuildAccelerator.isProjectKnownConfigCacheIncompatible(metaDir, "proj_cc", projDir));

        // Modifying app/build.gradle must invalidate the remembered incompatibility so CC can be retried
        ProjectManagerAndScaffolder.writeText(appBuildGradle, "// v2 fixed configuration cache compatibility\n");
        assertFalse(TurboBuildAccelerator.isProjectKnownConfigCacheIncompatible(metaDir, "proj_cc", projDir));
    }

    @Test
    public void test43_fix77LoopbackSessionTokenOriginLockAndDnsRebindingGuard() {
        // 1. Per-launch 256-bit random session tokens must be 64 hex chars and unique
        String tok1 = ApkBuilderLocalServer.generateSessionToken();
        String tok2 = ApkBuilderLocalServer.generateSessionToken();
        assertEquals(64, tok1.length());
        assertTrue(tok1.matches("^[0-9a-f]{64}$"));
        assertFalse(tok1.equals(tok2));

        // 2. Authorization checks: reject empty/wrong token; accept header, Bearer, and query param
        Map<String, String> emptyMap = java.util.Collections.emptyMap();
        assertFalse(ApkBuilderLocalServer.isAuthorizedRequest(tok1, emptyMap, emptyMap, false));
        assertFalse(ApkBuilderLocalServer.isAuthorizedRequest(tok1,
            java.util.Collections.singletonMap("x-gitforge-token", tok2), emptyMap, false));

        assertTrue(ApkBuilderLocalServer.isAuthorizedRequest(tok1,
            java.util.Collections.singletonMap("x-gitforge-token", tok1), emptyMap, false));
        assertTrue(ApkBuilderLocalServer.isAuthorizedRequest(tok1,
            java.util.Collections.singletonMap("authorization", "Bearer " + tok1), emptyMap, false));
        assertTrue(ApkBuilderLocalServer.isAuthorizedRequest(tok1,
            emptyMap, java.util.Collections.singletonMap("gf_token", tok1), false));

        // Preview cookie must ONLY authorize preview-asset requests (never mutating APIs!)
        Map<String, String> cookieHdr = java.util.Collections.singletonMap("cookie", "gf_preview_token=" + tok1);
        assertFalse("Cookie must NOT authorize general /api/* endpoints",
            ApkBuilderLocalServer.isAuthorizedRequest(tok1, cookieHdr, emptyMap, false));
        assertTrue("Cookie may authorize scoped preview-asset sub-resources",
            ApkBuilderLocalServer.isAuthorizedRequest(tok1, cookieHdr, emptyMap, true));

        // 3. Strict Origin lock on bound loopback port
        assertTrue(ApkBuilderLocalServer.isAllowedOrigin(null, 18790));
        assertTrue(ApkBuilderLocalServer.isAllowedOrigin("http://127.0.0.1:18790", 18790));
        assertTrue(ApkBuilderLocalServer.isAllowedOrigin("http://localhost:18790", 18790));
        assertFalse(ApkBuilderLocalServer.isAllowedOrigin("https://evil.example.com", 18790));
        assertFalse(ApkBuilderLocalServer.isAllowedOrigin("http://127.0.0.1:9999", 18790));
        assertFalse(ApkBuilderLocalServer.isAllowedOrigin("null", 18790));
        assertEquals("http://127.0.0.1:18790", ApkBuilderLocalServer.resolveCorsAllowOrigin(null, 18790));
        assertEquals("http://localhost:18790", ApkBuilderLocalServer.resolveCorsAllowOrigin("http://localhost:18790", 18790));

        // 4. DNS rebinding Host header guard
        assertTrue(ApkBuilderLocalServer.isAllowedHostHeader("127.0.0.1:18790", 18790));
        assertTrue(ApkBuilderLocalServer.isAllowedHostHeader("localhost:18790", 18790));
        assertFalse(ApkBuilderLocalServer.isAllowedHostHeader("rebind.attacker.com:18790", 18790));
        assertFalse(ApkBuilderLocalServer.isAllowedHostHeader("127.0.0.1:9999", 18790));
    }

    @Test
    public void test44_fix78PersistentAiSessionsAuditLogRollbackAcrossRestartAndTurnBudget() throws Exception {
        String owner = "user_f78";
        JSONObject proj = mProjects.createProject(owner, "PersistAiApp", "com.demo.persistai", "java", "xml", "java_native", null);
        String projId = proj.getString("id");
        File projDir = new File(proj.getString("source_location"));
        File targetFile = new File(projDir, "app/src/main/assets/hello.txt");
        ProjectManagerAndScaffolder.writeText(targetFile, "ORIGINAL_CONTENT");

        final AtomicInteger llmTurn = new AtomicInteger(0);
        AiAppAssistantEngine.AiHttpClient mockLlm = (method, url, headers, body) -> {
            if ("GET".equalsIgnoreCase(method)) {
                return new AiAppAssistantEngine.HttpResponse(200, "{\"data\":[]}", java.util.Collections.emptyMap());
            }
            int step = llmTurn.incrementAndGet();
            String replyJson;
            if (step == 1) {
                replyJson = "{\"thought\":\"Update hello.txt and check with shell.\","
                    + "\"tool_calls\":["
                    + "{\"tool\":\"write_file\",\"args\":{\"path\":\"app/src/main/assets/hello.txt\",\"content\":\"MUTATED_BY_AI\"}},"
                    + "{\"tool\":\"run_termux_command\",\"args\":{\"command\":\"echo audit-ok\"}}"
                    + "],\"final_response\":\"\"}";
            } else {
                replyJson = "{\"thought\":\"Verified mutation.\",\"tool_calls\":[],"
                    + "\"final_response\":\"Updated hello.txt and verified.\"}";
            }
            try {
                JSONObject resp = new JSONObject()
                    .put("choices", new org.json.JSONArray().put(
                        new JSONObject().put("message", new JSONObject().put("content", replyJson))))
                    .put("usage", new JSONObject().put("prompt_tokens", 120).put("completion_tokens", 45));
                return new AiAppAssistantEngine.HttpResponse(200, resp.toString(), java.util.Collections.emptyMap());
            } catch (Exception e) {
                throw new IOException(e);
            }
        };
        AiAgentOrchestrator.ShellRunner mockShell = (workDir, cmd, timeout, cancel, procRef) ->
            new AiAgentOrchestrator.ShellResult(0, "audit-ok\n", false);
        AiAgentOrchestrator.FileDownloader mockDl = (url, dest) -> new JSONObject().put("size_bytes", 0).put("sha256", "");

        AiAppAssistantEngine ai = new AiAppAssistantEngine(mCtx, mDb, mProjects, mCache, mKeysRoot, mockLlm);
        ai.saveAiConfig(owner, new JSONObject()
            .put("provider", "openai")
            .put("api_key", "sk-test-fix78-1234567890abcdef")
            .put("model_id", "gpt-4o-mini"));

        // 1. Run agent turn on Orchestrator #1
        AiAgentOrchestrator orch1 = new AiAgentOrchestrator(mCtx, mDb, mProjects, ai, mockShell, mockDl);
        JSONObject sess1 = orch1.runUserTurnSynchronously(owner, new JSONObject()
            .put("project_id", projId)
            .put("message", "Update hello.txt and verify")
            .put("auto_approve", true));
        String sessionId = sess1.getString("session_id");
        assertEquals("MUTATED_BY_AI", BuildRequirementDetector.readFileQuietly(targetFile));
        assertEquals(2, sess1.getInt("total_steps"));
        assertEquals(2, sess1.getInt("total_tool_calls"));
        assertEquals(240L, sess1.getLong("total_input_tokens"));
        assertEquals(90L, sess1.getLong("total_output_tokens"));

        // Find saved patch_batch_id from assistant reply
        String batchId = "";
        org.json.JSONArray tl1 = sess1.getJSONArray("timeline");
        for (int i = 0; i < tl1.length(); i++) {
            JSONObject item = tl1.getJSONObject(i);
            if ("assistant".equals(item.optString("type")) && !item.optString("patch_batch_id", "").isEmpty()) {
                batchId = item.getString("patch_batch_id");
            }
        }
        assertFalse("Expected persisted rollback batchId", batchId.isEmpty());

        // 2. Simulate full app restart with a brand-new AiAgentOrchestrator #2 against same SQLite DB
        AiAgentOrchestrator orch2 = new AiAgentOrchestrator(mCtx, mDb, mProjects, ai, mockShell, mockDl);
        JSONObject restored = orch2.getOrCreateSessionState(owner, sessionId, projId);
        assertEquals(sessionId, restored.getString("session_id"));
        assertEquals(2, restored.getInt("total_steps"));
        assertEquals(2, restored.getInt("total_tool_calls"));
        assertEquals(240L, restored.getLong("total_input_tokens"));
        assertTrue(restored.getJSONArray("timeline").length() >= 4);

        // 3. Verify persistent Tool Audit Log survived restart
        JSONObject audit = orch2.listAuditLogs(owner, sessionId, 50);
        assertTrue(audit.getBoolean("ok"));
        assertEquals(2, audit.getJSONArray("entries").length());

        // 4. Verify rollback checkpoint works AFTER restart and restores ORIGINAL_CONTENT!
        JSONObject rb = orch2.rollbackTurnCheckpoint(owner, sessionId, batchId);
        assertTrue(rb.getBoolean("ok"));
        assertEquals(1, rb.getInt("rolled_back_count"));
        assertEquals("ORIGINAL_CONTENT", BuildRequirementDetector.readFileQuietly(targetFile));

        // 5. Verify Turn Token Budget enforces cap and stops runaway loops gracefully
        AiAppAssistantEngine.AiHttpClient loopingLlm = (method, url, headers, body) -> {
            String replyJson = "{\"thought\":\"Keep looping\",\"tool_calls\":[{\"tool\":\"list_files\",\"args\":{}}],\"final_response\":\"\"}";
            try {
                JSONObject resp = new JSONObject()
                    .put("choices", new org.json.JSONArray().put(
                        new JSONObject().put("message", new JSONObject().put("content", replyJson))))
                    .put("usage", new JSONObject().put("prompt_tokens", 1000).put("completion_tokens", 500));
                return new AiAppAssistantEngine.HttpResponse(200, resp.toString(), java.util.Collections.emptyMap());
            } catch (Exception e) {
                throw new IOException(e);
            }
        };
        AiAppAssistantEngine aiBudget = new AiAppAssistantEngine(mCtx, mDb, mProjects, mCache, mKeysRoot, loopingLlm);
        AiAgentOrchestrator orchBudget = new AiAgentOrchestrator(mCtx, mDb, mProjects, aiBudget, mockShell, mockDl);
        JSONObject freshBudgetSess = orchBudget.resetSession(owner, null, projId);
        JSONObject budgetSess = orchBudget.runUserTurnSynchronously(owner, new JSONObject()
            .put("session_id", freshBudgetSess.getString("session_id"))
            .put("project_id", projId)
            .put("message", "Test token budget")
            .put("max_steps", 10)
            .put("max_tokens", 1200)
            .put("auto_approve", true));
        assertTrue("Expected token budget pause message",
            budgetSess.getJSONArray("timeline").toString().contains("turn token budget reached"));
        assertEquals("Should have stopped after 1 step exceeding 1200 tokens", 1, budgetSess.getInt("total_steps"));
    }

    @Test
    public void test45_fix79AtomicCrashToFixRecoveryFrameResolutionAndSnippets() throws Exception {
        File projDir = new File(mTempRoot, "crash_proj");
        File mainKt = new File(projDir, "app/src/main/java/com/demo/crash/MainActivity.kt");
        File layoutXml = new File(projDir, "app/src/main/res/layout/activity_main.xml");
        File appGradle = new File(projDir, "app/build.gradle");

        StringBuilder ktSrc = new StringBuilder();
        for (int i = 1; i <= 20; i++) {
            ktSrc.append(i == 12 ? "        val x = brokenCall()\n" : ("        // line " + i + "\n"));
        }
        ProjectManagerAndScaffolder.writeText(mainKt, ktSrc.toString());
        ProjectManagerAndScaffolder.writeText(layoutXml, "<LinearLayout>\n  <TextView/>\n  <BrokenTag/>\n</LinearLayout>\n");
        ProjectManagerAndScaffolder.writeText(appGradle, "plugins {}\nandroid {\n  compileSdk 35\n}\n");

        // 1. Android runtime stack trace: must skip android.app.* framework frames & resolve user's MainActivity.kt:12
        String runtimeTrace =
            "java.lang.RuntimeException: Unable to start activity\n"
            + "    at android.app.ActivityThread.performLaunchActivity(ActivityThread.java:3600)\n"
            + "Caused by: java.lang.NullPointerException: Attempt to invoke virtual method on null\n"
            + "    at com.demo.crash.MainActivity.onCreate(MainActivity.kt:12)\n";

        JSONObject rtRes = CrashRecoveryAnalyzer.analyze(projDir, runtimeTrace, "runtime");
        assertTrue(rtRes.getBoolean("ok"));
        assertTrue(rtRes.getBoolean("has_crash"));
        assertTrue(rtRes.getString("exception_summary").contains("NullPointerException"));
        JSONObject primary = rtRes.getJSONObject("primary_frame");
        assertEquals("app/src/main/java/com/demo/crash/MainActivity.kt", primary.getString("path"));
        assertEquals(12, primary.getInt("line"));
        assertTrue("Snippet must highlight crashing line 12 with >> marker",
            primary.getString("snippet").contains(">>   12 |         val x = brokenCall()"));
        assertTrue(rtRes.getString("ai_prompt_bundle").contains("app/src/main/java/com/demo/crash/MainActivity.kt:12"));

        // 2. Gradle + Kotlin + XML compiler build error parsing
        String buildErr =
            "e: file://" + mainKt.getAbsolutePath() + ":12:17 Unresolved reference: brokenCall\n"
            + layoutXml.getAbsolutePath() + ":3: error: resource style/Missing not found.\n"
            + "Build file '" + appGradle.getAbsolutePath() + "' line: 3\n";
        JSONObject bRes = CrashRecoveryAnalyzer.analyze(projDir, buildErr, "build");
        assertTrue(bRes.getBoolean("has_crash"));
        assertEquals(3, bRes.getJSONArray("frames").length());
        assertEquals("app/src/main/java/com/demo/crash/MainActivity.kt", bRes.getJSONArray("frames").getJSONObject(0).getString("path"));
        assertEquals("app/src/main/res/layout/activity_main.xml", bRes.getJSONArray("frames").getJSONObject(1).getString("path"));
        assertEquals(3, bRes.getJSONArray("frames").getJSONObject(1).getInt("line"));
        assertEquals("app/build.gradle", bRes.getJSONArray("frames").getJSONObject(2).getString("path"));
        assertEquals(3, bRes.getJSONArray("frames").getJSONObject(2).getInt("line"));
    }

    @Test
    public void test46_fix80GlobalSearchCaseInsensitiveRegexAndReplace() throws Exception {
        File projDir = new File(mTempRoot, "search_proj");
        File f1 = new File(projDir, "app/src/main/java/com/demo/Alpha.kt");
        File f2 = new File(projDir, "app/src/main/res/values/strings.xml");
        ProjectManagerAndScaffolder.writeText(f1, "val greeting = \"HelloWorld\"\nval other = \"helloworld\"\n");
        ProjectManagerAndScaffolder.writeText(f2, "<resources><string name=\"app\">HELLOWORLD_42</string></resources>\n");

        // Case-insensitive literal search finds all 3 lines across 2 files
        org.json.JSONArray ciHits = mProjects.searchInProject(projDir, "helloworld", null, false, false);
        assertEquals(3, ciHits.length());

        // Case-sensitive literal search finds only exact match
        org.json.JSONArray csHits = mProjects.searchInProject(projDir, "HelloWorld", null, true, false);
        assertEquals(1, csHits.length());
        assertEquals(1, csHits.getJSONObject(0).getInt("line"));

        // Regex search & replace
        org.json.JSONArray rxHits = mProjects.searchInProject(projDir, "HELLOWORLD_\\d+", "GITFORGE_99", true, true);
        assertEquals(1, rxHits.length());
        assertTrue(BuildRequirementDetector.readFileQuietly(f2).contains("GITFORGE_99"));
    }

    @Test
    public void test47_fix81TwoWayGitWorkflowStatusDiffPullRebaseBranchAndStash() throws Exception {
        // 1. Verify strict branch name validator
        assertTrue(LocalGitWorkflowManager.isValidBranchName("main"));
        assertTrue(LocalGitWorkflowManager.isValidBranchName("feature/git-diff-ui"));
        assertFalse(LocalGitWorkflowManager.isValidBranchName("-rf"));
        assertFalse(LocalGitWorkflowManager.isValidBranchName("bad..branch"));
        assertFalse(LocalGitWorkflowManager.isValidBranchName("a b"));

        // 2. Prepare synthetic project with .git folder, modified file, untracked file, and secret file
        File projDir = new File(mTempRoot, "git_twoway_proj");
        new File(projDir, ".git").mkdirs();
        File modFile = new File(projDir, "app/src/main/java/App.kt");
        File newFile = new File(projDir, "app/src/main/assets/note.txt");
        File secretFile = new File(projDir, "keystore.properties");
        ProjectManagerAndScaffolder.writeText(modFile, "fun main() { println(\"v2\") }\n");
        ProjectManagerAndScaffolder.writeText(newFile, "hello new file\nline 2\n");
        ProjectManagerAndScaffolder.writeText(secretFile, "storePassword=secret\n");

        final java.util.List<String> recordedCmds = new java.util.ArrayList<>();
        LocalGitWorkflowManager.GitCommandExecutor mockGit = (workDir, token, gitArgs, timeoutSec) -> {
            String joined = String.join(" ", gitArgs);
            recordedCmds.add(joined);
            if (joined.startsWith("status --porcelain=v1")) {
                return new LocalGitWorkflowManager.GitResult(0,
                    "## main...origin/main [ahead 2, behind 1]\n"
                    + " M app/src/main/java/App.kt\n"
                    + "?? app/src/main/assets/note.txt\n"
                    + "?? keystore.properties\n");
            }
            if (joined.startsWith("remote get-url origin")) {
                return new LocalGitWorkflowManager.GitResult(0, "https://github.com/octo/demo.git\n");
            }
            if (joined.equals("branch --format=%(refname:short)")) {
                return new LocalGitWorkflowManager.GitResult(0, "main\nfeature/ui\n");
            }
            if (joined.startsWith("branch -r")) {
                return new LocalGitWorkflowManager.GitResult(0, "origin/main\norigin/release\n");
            }
            if (joined.startsWith("stash list")) {
                return new LocalGitWorkflowManager.GitResult(0, "stash@{0}|WIP on main: quick save\n");
            }
            if (joined.startsWith("diff --no-color HEAD -- app/src/main/java/App.kt")) {
                return new LocalGitWorkflowManager.GitResult(0,
                    "--- a/app/src/main/java/App.kt\n+++ b/app/src/main/java/App.kt\n@@ -1 +1 @@\n-fun main() { println(\"v1\") }\n+fun main() { println(\"v2\") }\n");
            }
            if (joined.startsWith("diff --no-color")) {
                return new LocalGitWorkflowManager.GitResult(0, "");
            }
            return new LocalGitWorkflowManager.GitResult(0, "OK: " + joined + "\n");
        };

        LocalGitWorkflowManager gitMgr = new LocalGitWorkflowManager(mCtx, mProjects, mockGit);

        // 3. Status parsing (branch, ahead/behind, stashes, changed_files with secret filtered out)
        JSONObject st = gitMgr.getWorkspaceStatus(projDir, "https://github.com/octo/demo.git");
        assertTrue(st.getBoolean("ok"));
        assertTrue(st.getBoolean("is_git_repo"));
        assertEquals("main", st.getString("current_branch"));
        assertEquals(2, st.getInt("ahead"));
        assertEquals(1, st.getInt("behind"));
        assertEquals("keystore.properties must be filtered out of changed_files", 2, st.getJSONArray("changed_files").length());
        assertEquals(1, st.getJSONArray("stashes").length());

        // 4. Visual Diff for tracked modified file, untracked new file, and blocked secret file
        JSONObject diffMod = gitMgr.getFileDiff(projDir, "app/src/main/java/App.kt");
        assertTrue(diffMod.getBoolean("ok"));
        assertEquals(1, diffMod.getInt("additions"));
        assertEquals(1, diffMod.getInt("deletions"));
        assertTrue(diffMod.getString("diff").contains("+fun main()"));

        JSONObject diffNew = gitMgr.getFileDiff(projDir, "app/src/main/assets/note.txt");
        assertTrue(diffNew.getBoolean("ok"));
        assertTrue(diffNew.getBoolean("untracked"));
        assertTrue(diffNew.getString("diff").contains("+hello new file"));

        JSONObject diffSecret = gitMgr.getFileDiff(projDir, "keystore.properties");
        assertFalse("Blocked secret file must never return diff", diffSecret.getBoolean("ok"));

        // 5. Fetch, Pull --rebase --autostash, Branch Create, and Stash Push/Pop
        assertTrue(gitMgr.fetchRemote(projDir, "ghp_secret_tok", "https://github.com/octo/demo.git").getBoolean("ok"));
        assertTrue(gitMgr.pullFromRemote(projDir, "ghp_secret_tok", "https://github.com/octo/demo.git", "main", true).getBoolean("ok"));
        assertTrue(gitMgr.checkoutOrCreateBranch(projDir, "https://github.com/octo/demo.git", "feature/v2", true).getBoolean("ok"));
        assertTrue(gitMgr.runStashAction(projDir, "https://github.com/octo/demo.git", "push", "wip", true, null).getBoolean("ok"));
        assertTrue(gitMgr.runStashAction(projDir, "https://github.com/octo/demo.git", "pop", null, false, "stash@{0}").getBoolean("ok"));

        assertTrue(recordedCmds.contains("fetch --all --prune"));
        assertTrue(recordedCmds.contains("pull --rebase --autostash origin main"));
        assertTrue(recordedCmds.contains("checkout -b feature/v2"));
        assertTrue(recordedCmds.contains("stash push -u -m wip"));
        assertTrue(recordedCmds.contains("stash pop stash@{0}"));
    }

    @Test
    public void test48_fix82ModularAndroidSkillPacksAutoRoutingExplicitOverrideAndPromptInjection() throws Exception {
        // 1. Catalog exposes all 6 modular Android skill packs
        assertEquals(6, AiAndroidSkillRegistry.getAllPacks().size());
        assertEquals(6, AiAndroidSkillRegistry.getCatalogJson().length());

        // 2. Auto-routing picks domain-matched skills without bloating prompt (max 2 auto skills)
        List<AiAndroidSkillRegistry.SkillPack> composePicked = AiAndroidSkillRegistry.selectRelevantSkills(
            null, null, "Build a Material 3 Jetpack Compose Scaffold with LazyColumn", "", null);
        assertFalse(composePicked.isEmpty());
        assertEquals("compose_m3", composePicked.get(0).id);
        assertTrue(composePicked.size() <= AiAndroidSkillRegistry.MAX_AUTO_SKILLS);

        List<AiAndroidSkillRegistry.SkillPack> ndkPicked = AiAndroidSkillRegistry.selectRelevantSkills(
            null, null, "Fix CMakeLists.txt 16KB ELF page-size and libc++_static link error", "", null);
        assertFalse(ndkPicked.isEmpty());
        assertEquals("ndk_termux_arm64", ndkPicked.get(0).id);

        List<AiAndroidSkillRegistry.SkillPack> prootPicked = AiAndroidSkillRegistry.selectRelevantSkills(
            null, null, "Arch Linux PRoot XFCE bwrap glycin crash on embedded Termux:X11", "", null);
        assertFalse(prootPicked.isEmpty());
        assertEquals("proot_x11", prootPicked.get(0).id);

        // 3. Explicit override respects pinned skills & enforces MAX_EXPLICIT_SKILLS cap (3)
        List<AiAndroidSkillRegistry.SkillPack> capped = AiAndroidSkillRegistry.selectRelevantSkills(
            null, null, "Hello", "", java.util.Arrays.asList("agp9_gradle", "compose_m3", "ndk_termux_arm64", "proot_x11"));
        assertEquals(AiAndroidSkillRegistry.MAX_EXPLICIT_SKILLS, capped.size());
        assertEquals("agp9_gradle", capped.get(0).id);

        // 4. End-to-end AiAgentOrchestrator injects matched skill pack into LLM system prompt
        final java.util.concurrent.atomic.AtomicReference<String> capturedBody = new java.util.concurrent.atomic.AtomicReference<>("");
        AiAppAssistantEngine.AiHttpClient capturingLlm = (method, url, headers, body) -> {
            capturedBody.set(body);
            String replyJson = "{\"thought\":\"Applied skill guidance.\",\"tool_calls\":[],\"final_response\":\"Ready.\"}";
            try {
                JSONObject resp = new JSONObject()
                    .put("choices", new org.json.JSONArray().put(
                        new JSONObject().put("message", new JSONObject().put("content", replyJson))));
                return new AiAppAssistantEngine.HttpResponse(200, resp.toString(), java.util.Collections.emptyMap());
            } catch (Exception e) {
                throw new IOException(e);
            }
        };
        AiAgentOrchestrator.ShellRunner noopShell = (wd, c, t, cf, pr) -> new AiAgentOrchestrator.ShellResult(0, "", false);
        AiAgentOrchestrator.FileDownloader noopDl = (u, d) -> new JSONObject().put("size_bytes", 0).put("sha256", "");

        AiAppAssistantEngine ai = new AiAppAssistantEngine(mCtx, mDb, mProjects, mCache, mKeysRoot, capturingLlm);
        ai.saveAiConfig("user_f82", new JSONObject()
            .put("provider", "openai")
            .put("api_key", "sk-test-fix82-1234567890abcdef")
            .put("model_id", "gpt-4o-mini"));

        AiAgentOrchestrator orch = new AiAgentOrchestrator(mCtx, mDb, mProjects, ai, noopShell, noopDl);
        JSONObject sess = orch.runUserTurnSynchronously("user_f82", new JSONObject()
            .put("project_id", "")
            .put("message", "Migrate our build.gradle to AGP 9 configuration cache cleanly")
            .put("skills", new org.json.JSONArray().put("agp9_gradle").put("android_security_perf")));

        assertTrue("System prompt must include ACTIVE ANDROID SKILL PACKS section",
            capturedBody.get().contains("ACTIVE ANDROID SKILL PACKS"));
        assertTrue("System prompt must contain AGP 9 builtInKotlin guidance",
            capturedBody.get().contains("builtInKotlin"));
        assertTrue("System prompt must contain PendingIntent FLAG_IMMUTABLE security guidance",
            capturedBody.get().contains("FLAG_IMMUTABLE"));
        assertEquals(2, sess.getJSONArray("active_skills").length());
        assertEquals("agp9_gradle", sess.getJSONArray("active_skills").getString(0));
    }

    @Test
    public void test49_fix83LivePreviewDevToolsLogcatFilterAndViewInspector() throws Exception {
        String sampleLogcat =
            "12-21 19:01:00.100  1000  1000 I ActivityManager: Start proc com.demo.app\n"
            + "12-21 19:01:01.200  1000  1000 W Glide: Failed to load image url\n"
            + "12-21 19:01:02.300  1000  1000 E AndroidRuntime: FATAL EXCEPTION: main\n"
            + "Caused by: java.lang.NullPointerException: missing view\n"
            + "12-21 19:01:03.400  1000  1000 D MainActivity: onCreate finished\n";

        // 1. ALL filter returns complete counts
        JSONObject allRes = LivePreviewViewInspector.filterLogcatLines(sampleLogcat, "ALL", "");
        assertTrue(allRes.getBoolean("ok"));
        assertEquals(5, allRes.getInt("total_lines"));
        assertEquals(5, allRes.getInt("matched_lines"));
        assertEquals(2, allRes.getInt("error_count"));
        assertEquals(1, allRes.getInt("warn_count"));
        assertEquals(1, allRes.getInt("info_count"));

        // 2. ERROR filter returns only fatal/exception lines
        JSONObject errRes = LivePreviewViewInspector.filterLogcatLines(sampleLogcat, "ERROR", "");
        assertEquals(2, errRes.getInt("matched_lines"));
        assertTrue(errRes.getString("filtered_logs").contains("NullPointerException"));
        assertFalse(errRes.getString("filtered_logs").contains("Glide"));

        // 3. WARN filter includes WARN + ERROR; keyword search narrows to tag/substring
        JSONObject warnTag = LivePreviewViewInspector.filterLogcatLines(sampleLogcat, "WARN", "glide");
        assertEquals(1, warnTag.getInt("matched_lines"));
        assertTrue(warnTag.getString("filtered_logs").contains("Failed to load image"));

        // 4. Live Android View hierarchy & hit-testing on Robolectric views
        android.widget.LinearLayout rootLayout = new android.widget.LinearLayout(mCtx);
        rootLayout.layout(0, 0, 360, 640);
        android.widget.Button btn = new android.widget.Button(mCtx);
        btn.setText("Click Me");
        btn.setPadding(8, 6, 8, 6);
        btn.setOnClickListener(v -> {});
        rootLayout.addView(btn);
        btn.layout(20, 40, 220, 120);

        JSONObject tree = LivePreviewViewInspector.inspectViewHierarchy(rootLayout, null);
        assertTrue(tree.getBoolean("ok"));
        assertEquals(1, tree.getInt("node_count"));
        JSONObject btnNode = tree.getJSONArray("nodes").getJSONObject(0);
        assertEquals("Button", btnNode.getString("simple_name"));
        assertEquals("Click Me", btnNode.getString("text"));
        assertEquals(200, btnNode.getInt("width"));
        assertEquals(80, btnNode.getInt("height"));
        assertTrue(btnNode.getBoolean("has_click_listener"));

        LivePreviewViewInspector.HitResult hit = LivePreviewViewInspector.hitTestDeepestView(rootLayout, 100f, 80f, null);
        assertNotNull("Expected tap at (100,80) to hit Button", hit);
        assertEquals("Button", hit.metadata.getString("simple_name"));
        assertNull("Expected tap outside Button at (300,500) to miss", LivePreviewViewInspector.hitTestDeepestView(rootLayout, 300f, 500f, null));
    }

    @Test
    public void test50_fix84ApkSizeBreakdownAnd16KbElfPageAlignmentAnalyzer() throws Exception {
        // Helper to craft minimal valid little-endian ELF64 binary with 1 PT_LOAD segment having given p_align
        java.util.function.LongFunction<byte[]> makeElf64 = (long pAlign) -> {
            byte[] buf = new byte[128];
            java.nio.ByteBuffer bb = java.nio.ByteBuffer.wrap(buf).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            buf[0] = 0x7f; buf[1] = 'E'; buf[2] = 'L'; buf[3] = 'F';
            buf[4] = 2; // ELFCLASS64
            buf[5] = 1; // ELFDATA2LSB
            bb.putLong(32, 64L);      // e_phoff = 64
            bb.putShort(54, (short) 56); // e_phentsize = 56
            bb.putShort(56, (short) 1);  // e_phnum = 1
            // Program header at offset 64: p_type=1 (PT_LOAD), p_align at +48
            bb.putInt(64, 1);
            bb.putLong(64 + 48, pAlign);
            return buf;
        };

        byte[] elf16k = makeElf64.apply(16384L);
        byte[] elf4k = makeElf64.apply(4096L);

        // 1. Direct ELF alignment parser tests
        ApkQualityAndAlignmentAnalyzer.ElfAlignmentResult r16 = ApkQualityAndAlignmentAnalyzer.inspectElfBytes(elf16k);
        assertTrue(r16.validElf);
        assertTrue(r16.is64Bit);
        assertEquals(16384L, r16.minPtLoadAlign);
        assertTrue(r16.aligned16Kb);

        ApkQualityAndAlignmentAnalyzer.ElfAlignmentResult r4 = ApkQualityAndAlignmentAnalyzer.inspectElfBytes(elf4k);
        assertTrue(r4.validElf);
        assertEquals(4096L, r4.minPtLoadAlign);
        assertFalse(r4.aligned16Kb);

        // 2. Build synthetic APK containing DEX, resources, assets, 16KB lib, 4KB lib, and x86_64 emulator lib
        File apkFile = new File(mTempRoot, "qa_test_app.apk");
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(apkFile))) {
            zos.putNextEntry(new ZipEntry("AndroidManifest.xml"));
            zos.write("<manifest/>".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();

            zos.putNextEntry(new ZipEntry("classes.dex"));
            zos.write(new byte[4096]);
            zos.closeEntry();

            zos.putNextEntry(new ZipEntry("assets/bundle.js"));
            zos.write(new byte[2048]);
            zos.closeEntry();

            zos.putNextEntry(new ZipEntry("lib/arm64-v8a/libgood16k.so"));
            zos.write(elf16k);
            zos.closeEntry();

            zos.putNextEntry(new ZipEntry("lib/arm64-v8a/libbad4k.so"));
            zos.write(elf4k);
            zos.closeEntry();

            zos.putNextEntry(new ZipEntry("lib/x86_64/libemu16k.so"));
            zos.write(elf16k);
            zos.closeEntry();
        }

        JSONObject qr = ApkQualityAndAlignmentAnalyzer.analyze(apkFile, "apk", null);
        assertTrue(qr.getBoolean("ok"));
        assertEquals(1, qr.getInt("dex_count"));
        assertEquals(3, qr.getInt("native_lib_count"));
        assertEquals("FAIL", qr.getString("page_16kb_status"));
        assertEquals(2, qr.getInt("page_16kb_aligned_count"));
        assertEquals(1, qr.getInt("page_16kb_unaligned_count"));
        assertEquals(5, qr.getJSONArray("size_breakdown").length());
        assertEquals(2, qr.getJSONArray("abis").length());

        // Warnings must flag both PAGE_16KB_UNALIGNED and EMULATOR_ABIS_BUNDLED
        String warningsStr = qr.getJSONArray("warnings").toString();
        assertTrue(warningsStr.contains("PAGE_16KB_UNALIGNED"));
        assertTrue(warningsStr.contains("EMULATOR_ABIS_BUNDLED"));
    }

    @Test
    public void test51_fix85Agp9ModernTemplatesAndProotWorkspaceMount() throws Exception {
        // 1. Templates catalog exposes both AGP 9.0 templates
        org.json.JSONArray tpls = mProjects.getTemplatesCatalog();
        assertEquals(8, tpls.length());
        assertEquals("agp9_compose_m3", tpls.getJSONObject(0).getString("id"));
        assertEquals("9.0.0", tpls.getJSONObject(0).getString("agp_version"));
        assertEquals("agp9_kotlin_xml", tpls.getJSONObject(1).getString("id"));

        // 2. Scaffold AGP 9.0 Compose + Material 3 project (built-in Kotlin, no legacy kotlin.android plugin)
        JSONObject agp9Compose = mProjects.createProject("user_f85", "ModernCompose", "com.demo.moderncompose",
            "kotlin", "compose", "agp9_compose_m3", null);
        File cDir = new File(agp9Compose.getString("source_location"));
        String cProps = BuildRequirementDetector.readFileQuietly(new File(cDir, "gradle.properties"));
        String cWrap = BuildRequirementDetector.readFileQuietly(new File(cDir, "gradle/wrapper/gradle-wrapper.properties"));
        String cRoot = BuildRequirementDetector.readFileQuietly(new File(cDir, "build.gradle"));
        String cApp = BuildRequirementDetector.readFileQuietly(new File(cDir, "app/build.gradle"));
        String cMainKt = BuildRequirementDetector.readFileQuietly(new File(cDir, "app/src/main/java/com/demo/moderncompose/MainActivity.kt"));

        assertTrue(cProps.contains("android.builtInKotlin=true"));
        assertTrue(cProps.contains("org.gradle.configuration-cache=true"));
        assertTrue(cWrap.contains("gradle-9.0.0-bin.zip"));
        assertTrue(cRoot.contains("id 'com.android.application' version '9.0.0'"));
        assertTrue(cRoot.contains("org.jetbrains.kotlin.plugin.compose"));
        assertFalse("AGP 9.0 built-in Kotlin must NOT apply legacy org.jetbrains.kotlin.android plugin",
            cRoot.contains("org.jetbrains.kotlin.android"));
        assertFalse(cApp.contains("org.jetbrains.kotlin.android"));
        assertTrue(cApp.contains("androidComponents {"));
        assertTrue(cApp.contains("androidx.compose:compose-bom:"));
        assertTrue(cMainKt.contains("enableEdgeToEdge()"));
        assertTrue(cMainKt.contains("Scaffold("));

        // 3. Scaffold AGP 9.0 Kotlin XML template
        JSONObject agp9Xml = mProjects.createProject("user_f85", "ModernXml", "com.demo.modernxml",
            "kotlin", "xml", "agp9_kotlin_xml", null);
        File xDir = new File(agp9Xml.getString("source_location"));
        String xApp = BuildRequirementDetector.readFileQuietly(new File(xDir, "app/build.gradle"));
        assertTrue(xApp.contains("viewBinding true"));
        assertTrue(xApp.contains("androidComponents {"));
        assertTrue(new File(xDir, "app/src/main/res/layout/activity_main.xml").isFile());

        // 4. PRoot /workspace project mount wired into X11 desktop launch & exec scripts
        String x11Script = ProotDesktopPreset.buildEmbeddedX11LaunchScript(
            "/data/app/base.apk", "/data/app/lib/arm64", "archlinux", ProotDesktopPreset.DE_XFCE, ProotDesktopPreset.GPU_SOFTWARE, true);
        assertTrue(x11Script.contains("--bind \"$HOME/apkbuilder-projects:/workspace\""));
        assertTrue(x11Script.contains("\"$HOME/apkbuilder-projects\""));

        String execScript = ProotDistroManager.buildExecCommandScript("ubuntu", "ls -la /workspace");
        assertTrue(execScript.contains("mkdir -p \"$HOME/apkbuilder-projects\""));
        assertTrue(execScript.contains("--bind \"$HOME/apkbuilder-projects:/workspace\""));
    }

    @Test
    public void test52_fix86ModularFrontendStudioArchitectureAndAssetServing() throws Exception {
        // 1. Verify MIME resolution for modular JS/MJS/CSS/HTML assets
        assertEquals("application/javascript; charset=utf-8", ApkBuilderLocalServer.guessMime("js/core.js"));
        assertEquals("application/javascript; charset=utf-8", ApkBuilderLocalServer.guessMime("js/editor.mjs"));
        assertEquals("text/css; charset=utf-8", ApkBuilderLocalServer.guessMime("styles.css"));
        assertEquals("text/html; charset=utf-8", ApkBuilderLocalServer.guessMime("index.html"));

        // 2. Verify all 10 modular studio JS assets exist in APK assets and are wired in index.html
        android.content.res.AssetManager am = mCtx.getAssets();
        String indexHtml;
        try (java.io.InputStream is = am.open("apk_builder_studio/index.html")) {
            java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = is.read(buf)) > 0) baos.write(buf, 0, n);
            indexHtml = new String(baos.toByteArray(), StandardCharsets.UTF_8);
        }
        assertFalse("Monolithic /app.js script tag should be replaced by modular /js/*.js scripts",
            indexHtml.contains("src=\"/app.js\""));

        String[] expectedModules = new String[]{
            "js/core.js", "js/projects.js", "js/preview.js", "js/editor.js", "js/build.js",
            "js/resources_proot.js", "js/exports_settings.js", "js/ai.js", "js/github.js", "js/boot.js"
        };
        for (String mod : expectedModules) {
            assertTrue("index.html must load /" + mod, indexHtml.contains("src=\"/" + mod + "\""));
            try (java.io.InputStream mis = am.open("apk_builder_studio/" + mod)) {
                assertTrue("Module asset must be non-empty: " + mod, mis.read() != -1);
            }
        }
    }

    @Test
    public void test53_fix88GradleExecutableResolutionWithoutWrapperAndAutoExtract() throws Exception {
        File projNoWrapper = new File(mTempRoot, "proj_no_gradlew");
        projNoWrapper.mkdirs();

        File gradleHome = new File(mTempRoot, "fake_gradle_home");
        File cachedBin = new File(gradleHome, "8.7/dist/gradle-8.7/bin/gradle");
        ProjectManagerAndScaffolder.writeText(cachedBin, "#!/usr/bin/env sh\necho ok\n");

        Map<String, String> env = new HashMap<>();
        env.put("GRADLE_USER_HOME", gradleHome.getAbsolutePath());
        JSONObject manifest = new JSONObject().put("gradle", new JSONObject().put("required_version", "8.7"));

        // 1. Project WITHOUT ./gradlew resolves directly to cached Gradle dist wrapped with sh
        List<String> cmd1 = ApkBuildOrchestrator.RealTermuxGradleCompiler.resolveGradleExecutablePrefix(
            projNoWrapper, manifest, env, null);
        assertFalse(cmd1.isEmpty());
        assertEquals(cachedBin.getAbsolutePath(), cmd1.get(cmd1.size() - 1));
        assertFalse("Must never fall back to bare 'gradle' command", cmd1.contains("gradle"));

        // 2. Project WITH ./gradlew but MISSING gradle-wrapper.jar still falls back cleanly to cached Gradle
        ProjectManagerAndScaffolder.writeText(new File(projNoWrapper, "gradlew"), "#!/bin/sh\n");
        List<String> cmd2 = ApkBuildOrchestrator.RealTermuxGradleCompiler.resolveGradleExecutablePrefix(
            projNoWrapper, manifest, env, null);
        assertEquals(cachedBin.getAbsolutePath(), cmd2.get(cmd2.size() - 1));

        // 3. Project WITH BOTH ./gradlew AND gradle-wrapper.jar uses ./gradlew
        ProjectManagerAndScaffolder.writeText(new File(projNoWrapper, "gradle/wrapper/gradle-wrapper.jar"), "PK\003\004");
        List<String> cmd3 = ApkBuildOrchestrator.RealTermuxGradleCompiler.resolveGradleExecutablePrefix(
            projNoWrapper, manifest, env, null);
        assertEquals("./gradlew", cmd3.get(cmd3.size() - 1));

        // 4. Cached gradle-9.0.0-bin.zip without dist/ gets auto-extracted on the fly
        File projZipOnly = new File(mTempRoot, "proj_zip_only");
        projZipOnly.mkdirs();
        File gh2 = new File(mTempRoot, "fake_gradle_home_zip");
        File zipFile = new File(gh2, "9.0.0/gradle-9.0.0-bin.zip");
        zipFile.getParentFile().mkdirs();
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(zipFile))) {
            zos.putNextEntry(new ZipEntry("gradle-9.0.0/bin/gradle"));
            byte[] payload = new byte[2048];
            new java.util.Random(42L).nextBytes(payload);
            zos.write(payload);
            zos.closeEntry();
        }
        Map<String, String> env2 = new HashMap<>();
        env2.put("GRADLE_USER_HOME", gh2.getAbsolutePath());
        JSONObject manifest9 = new JSONObject().put("gradle", new JSONObject().put("required_version", "9.0.0"));
        List<String> cmd4 = ApkBuildOrchestrator.RealTermuxGradleCompiler.resolveGradleExecutablePrefix(
            projZipOnly, manifest9, env2, null);
        assertTrue("Expected auto-extracted gradle-9.0.0/bin/gradle, got: " + cmd4,
            cmd4.get(cmd4.size() - 1).endsWith("gradle-9.0.0/bin/gradle"));
    }

    @Test
    public void test54_fix89InstallableApkNoTestOnlyUnsignedFilteringAndResourcesArscCheck() throws Exception {
        // 1. Debug Turbo Gradle args must include -Pandroid.injected.testOnly=false and NEVER -Pandroid.injected.build.api
        TurboBuildAccelerator.TurboConfig cfg = TurboBuildAccelerator.TurboConfig.defaults();
        List<String> dbgArgs = TurboBuildAccelerator.buildTurboGradleArgs(
            java.util.Collections.singletonList("./gradlew"), ":app:assembleDebug", "debug", "apk",
            false, null, cfg);
        assertTrue(dbgArgs.contains("-Pandroid.injected.testOnly=false"));
        for (String a : dbgArgs) {
            assertFalse("IDE build.api property causes INSTALL_FAILED_TEST_ONLY: " + a,
                a.startsWith("-Pandroid.injected.build.api"));
            assertFalse("IDE build.abi property triggers IDE-only packaging: " + a,
                a.startsWith("-Pandroid.injected.build.abi"));
        }

        // 2. findNewestArtifact prefers signed APK over -unsigned.apk and skips -androidTest.apk
        File outDir = new File(mTempRoot, "apk_pick_dir");
        outDir.mkdirs();
        File signedApk = createValidSyntheticApk(outDir, "app-debug.apk");
        File unsignedApk = createValidSyntheticApk(outDir, "app-debug-unsigned.apk");
        File testApk = createValidSyntheticApk(outDir, "app-debug-androidTest.apk");
        unsignedApk.setLastModified(System.currentTimeMillis() + 5000L);
        testApk.setLastModified(System.currentTimeMillis() + 10000L);
        File picked = ApkBuildOrchestrator.RealTermuxGradleCompiler.findNewestArtifact(outDir, ".apk", 0L);
        assertNotNull(picked);
        assertEquals("Signed app-debug.apk must beat -unsigned.apk and -androidTest.apk",
            signedApk.getName(), picked.getName());

        // 3. Structural signature detection distinguishes unsigned vs signed APKs
        assertFalse("Synthetic APK without signature block must report unsigned",
            ApkSigningAndAnalyzerManager.hasApkSignatureBlock(unsignedApk));
        File v1SignedApk = new File(mTempRoot, "v1_signed.apk");
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(v1SignedApk))) {
            zos.putNextEntry(new ZipEntry("AndroidManifest.xml"));
            zos.write("<manifest/>".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("META-INF/CERT.RSA"));
            zos.write(new byte[]{1, 2, 3, 4});
            zos.closeEntry();
        }
        assertTrue(ApkSigningAndAnalyzerManager.hasApkSignatureBlock(v1SignedApk));

        // 4. ApkQualityAndAlignmentAnalyzer flags compressed resources.arsc as HIGH warning
        File badArscApk = new File(mTempRoot, "compressed_arsc.apk");
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(badArscApk))) {
            zos.putNextEntry(new ZipEntry("AndroidManifest.xml"));
            zos.write("<manifest/>".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
            ZipEntry deflatedArsc = new ZipEntry("resources.arsc");
            deflatedArsc.setMethod(ZipEntry.DEFLATED);
            zos.putNextEntry(deflatedArsc);
            zos.write("compressed-arsc-content".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        JSONObject badQa = ApkQualityAndAlignmentAnalyzer.analyze(badArscApk, "apk", null);
        assertTrue(badQa.getBoolean("resources_arsc_compressed"));
        assertTrue(badQa.getJSONArray("warnings").toString().contains("RESOURCES_ARSC_COMPRESSED"));
    }

    @Test
    public void test55_fix91ConsolidatedApkBuilderUtilsAndCleanupVerification() throws Exception {
        // 1. Hex, SHA-256, copyFile, readFileBytes & deleteRecursively
        File utilDir = new File(mTempRoot, "utils_test_dir");
        File src = new File(utilDir, "sample.txt");
        File dst = new File(utilDir, "sub/copied.txt");
        ProjectManagerAndScaffolder.writeText(src, "gitforge-fix91");
        ApkBuilderUtils.copyFile(src, dst);
        assertEquals("gitforge-fix91", new String(ApkBuilderUtils.readFileBytes(dst), StandardCharsets.UTF_8));
        assertEquals(ApkBuilderUtils.computeFileSha256(src), ApkBuilderUtils.computeFileSha256(dst));
        assertEquals(64, ApkBuilderUtils.computeFileSha256(src).length());
        assertEquals("0a0bff", ApkBuilderUtils.toHex(new byte[]{0x0a, 0x0b, (byte) 0xff}));
        assertTrue(ApkBuilderUtils.deleteRecursively(utilDir));
        assertFalse(utilDir.exists());

        // 2. Safe JSON parsing, truncation & secret redaction
        assertEquals("v1", ApkBuilderUtils.parseJsonObjectSafe("{\"k\":\"v1\"}").optString("k"));
        assertEquals(0, ApkBuilderUtils.parseJsonObjectSafe("not-json").length());
        assertEquals(2, ApkBuilderUtils.parseJsonArraySafe("[1,2]").length());
        assertEquals(0, ApkBuilderUtils.parseJsonArraySafe("{bad}").length());
        assertEquals("hello…", ApkBuilderUtils.truncate("hello world", 5));
        assertEquals("short", ApkBuilderUtils.truncate("short", 10));
        assertEquals("key=***REDACTED*** ok", ApkBuilderUtils.redactSecrets("key=superSecret123 ok", "superSecret123"));
    }

    @Test
    public void test56_fix92ConsolidatedSecretVaultZipEocdGitAskPassAndRelativePath() throws Exception {
        // 1. AES-256-GCM Secret Vault round-trip using fallback key file
        File keyDir = new File(mTempRoot, "vault_keys");
        javax.crypto.SecretKey key1 = ApkBuilderUtils.getOrCreateAesMasterKey("test_fix92_alias", keyDir, ".test_vault.key");
        javax.crypto.SecretKey key2 = ApkBuilderUtils.getOrCreateAesMasterKey("test_fix92_alias", keyDir, ".test_vault.key");
        String[] enc = ApkBuilderUtils.encryptAesGcm(key1, "ghp_super_secret_token_92");
        assertFalse(enc[0].contains("ghp_super_secret_token_92"));
        assertEquals("ghp_super_secret_token_92", ApkBuilderUtils.decryptAesGcm(key2, enc[0], enc[1]));

        // 2. Shared ZIP EOCD / Central Directory locator
        File sampleZip = new File(mTempRoot, "eocd_sample.zip");
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(sampleZip))) {
            zos.putNextEntry(new ZipEntry("a.txt"));
            zos.write("hello".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("b.txt"));
            zos.write("world".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(sampleZip, "r")) {
            ApkBuilderUtils.ZipCentralDirInfo cd = ApkBuilderUtils.findZipCentralDirectory(raf);
            assertNotNull(cd);
            assertEquals(2, cd.totalEntries);
            assertTrue(cd.cdOffset > 0 && cd.cdSize > 0);
        }

        // 3. Shared GIT_ASKPASS script + env helper
        File askPass = new File(mTempRoot, "test_askpass.sh");
        ApkBuilderUtils.writeGitAskPassScript(askPass);
        assertTrue(askPass.isFile() && askPass.canExecute());
        String askContent = BuildRequirementDetector.readFileQuietly(askPass);
        assertTrue(askContent.contains("GH_ASKPASS_TOKEN"));
        assertFalse("PAT must never be written into askpass script", askContent.contains("ghp_"));
        Map<String, String> gitEnv = new HashMap<>();
        ApkBuilderUtils.populateTermuxGitEnv(gitEnv, askPass, "ghp_tok_env");
        assertEquals("0", gitEnv.get("GIT_TERMINAL_PROMPT"));
        assertEquals(askPass.getAbsolutePath(), gitEnv.get("GIT_ASKPASS"));
        assertEquals("ghp_tok_env", gitEnv.get("GH_ASKPASS_TOKEN"));

        // 4. Shared getRelativePath helper
        File base = new File(mTempRoot, "rel_base");
        File nested = new File(base, "app/src/main/Main.kt");
        ProjectManagerAndScaffolder.writeText(nested, "fun main() {}\n");
        assertEquals("app/src/main/Main.kt", ApkBuilderUtils.getRelativePath(base, nested));
    }

    @Test
    public void test57_securityHardeningSandboxCspSsrfAndDeadAssetRemoval() throws Exception {
        android.content.res.AssetManager am = mCtx.getAssets();

        // 1. Orphaned monolithic app.js must no longer be bundled in APK assets
        boolean legacyAppJsExists = false;
        try (java.io.InputStream ignored = am.open("apk_builder_studio/app.js")) {
            legacyAppJsExists = true;
        } catch (IOException expected) {
            legacyAppJsExists = false;
        }
        assertFalse("Orphaned apk_builder_studio/app.js must be removed", legacyAppJsExists);

        // 2. Preview iframes must NEVER combine allow-scripts + allow-same-origin
        String previewJs = readAssetText(am, "apk_builder_studio/js/preview.js");
        assertFalse("Preview iframe must not combine allow-scripts and allow-same-origin",
            previewJs.contains("allow-same-origin"));
        assertTrue("Preview iframe must keep sandbox allow-scripts",
            previewJs.contains("sandbox=\"allow-scripts allow-forms"));

        // 3. Frontend esc() must escape single quotes too
        String coreJs = readAssetText(am, "apk_builder_studio/js/core.js");
        assertTrue("esc() must escape single quotes", coreJs.contains("&#39;"));

        // 4. Scoped read-only preview token path validation & filename sanitization & CSP header
        String previewTok = ApkBuilderLocalServer.generateSessionToken();
        String otherTok = ApkBuilderLocalServer.generateSessionToken();
        String scopedUrl = ApkBuilderLocalServer.buildScopedPreviewUrl("proj_1", previewTok, "index.html");
        assertEquals("/api/projects/proj_1/preview-asset/t/" + previewTok + "/index.html", scopedUrl);
        assertTrue(ApkBuilderLocalServer.isValidScopedPreviewPath(previewTok, scopedUrl));
        assertFalse(ApkBuilderLocalServer.isValidScopedPreviewPath(otherTok, scopedUrl));
        assertFalse(ApkBuilderLocalServer.isValidScopedPreviewPath(previewTok, "/api/projects/proj_1/preview-asset/index.html"));
        assertFalse(ApkBuilderLocalServer.isValidScopedPreviewPath(previewTok, "/api/projects/proj_1/files"));

        assertEquals("app-debug.apk", ApkBuilderLocalServer.sanitizeDownloadFilename("app-debug.apk"));
        String sanitized = ApkBuilderLocalServer.sanitizeDownloadFilename("evil\"\r\nX-Injected: 1/foo.apk");
        assertFalse(sanitized.contains("\""));
        assertFalse(sanitized.contains("\r"));
        assertFalse(sanitized.contains("\n"));
        assertFalse(sanitized.contains("/"));
        assertEquals("download.bin", ApkBuilderLocalServer.sanitizeDownloadFilename("..."));
        assertTrue(ApkBuilderLocalServer.STUDIO_CSP_HEADER.contains("object-src 'none'"));
        assertTrue(ApkBuilderLocalServer.STUDIO_CSP_HEADER.contains("frame-ancestors 'self'"));

        // 5. AI download_file SSRF host & URL validation
        assertTrue(AiAgentOrchestrator.isBlockedDownloadHost("localhost"));
        assertTrue(AiAgentOrchestrator.isBlockedDownloadHost("127.0.0.1"));
        assertTrue(AiAgentOrchestrator.isBlockedDownloadHost("::1"));
        assertTrue(AiAgentOrchestrator.isBlockedDownloadHost("[::1]"));
        assertTrue(AiAgentOrchestrator.isBlockedDownloadHost("169.254.169.254"));
        assertTrue(AiAgentOrchestrator.isBlockedDownloadHost("10.0.0.5"));
        assertTrue(AiAgentOrchestrator.isBlockedDownloadHost("192.168.1.1"));
        assertTrue(AiAgentOrchestrator.isBlockedDownloadHost("172.16.0.1"));
        assertTrue(AiAgentOrchestrator.isBlockedDownloadHost("metadata.google.internal"));
        assertFalse(AiAgentOrchestrator.isBlockedDownloadHost("example.com"));
        assertFalse(AiAgentOrchestrator.isBlockedDownloadHost("repo1.maven.org"));

        assertNotNull(AiAgentOrchestrator.validateDownloadUrl("https://repo1.maven.org/maven2/test.jar", false));
        String[] blockedUrls = new String[]{
            "http://127.0.0.1:18790/api/projects",
            "http://localhost:18790/api/settings",
            "http://169.254.169.254/latest/meta-data/",
            "http://192.168.0.1/admin",
            "file:///etc/passwd"
        };
        for (String badUrl : blockedUrls) {
            boolean threw = false;
            try {
                AiAgentOrchestrator.validateDownloadUrl(badUrl, false);
            } catch (IOException expected) {
                threw = true;
            }
            assertTrue("Expected SSRF URL to be blocked: " + badUrl, threw);
        }
    }

    @Test
    public void test58_reliabilityDbCascadeMigrationsTokenStripAndBoundedCaches() throws Exception {
        // 1. Download URL auth token stripping (query & fragment)
        assertEquals("https://example.com/app.apk",
            ApkBuilderActivity.stripAuthTokenFromUrl("https://example.com/app.apk?gf_token=secret123"));
        assertEquals("https://example.com/app.apk?v=2&dl=1",
            ApkBuilderActivity.stripAuthTokenFromUrl("https://example.com/app.apk?v=2&gf_token=secret123&dl=1"));
        assertEquals("http://127.0.0.1:18790/#build",
            ApkBuilderActivity.stripAuthTokenFromUrl("http://127.0.0.1:18790/#build&gf_token=secret123"));
        assertEquals("https://example.com/clean",
            ApkBuilderActivity.stripAuthTokenFromUrl("https://example.com/clean"));

        // 2. Safe structured logging helpers never throw in JVM/Robolectric
        ApkBuilderUtils.logWarn("TestTag", "sample warning", new RuntimeException("test"));
        ApkBuilderUtils.logDebug("TestTag", "sample debug", null);

        // 3. Idempotent schema migration helpers (hasColumn & addColumnIfMissing)
        android.database.sqlite.SQLiteDatabase wdb = mDb.getWritableDatabase();
        assertTrue(ApkBuilderDatabaseHelper.hasColumn(wdb, "PROJECT", "package_name"));
        assertFalse(ApkBuilderDatabaseHelper.hasColumn(wdb, "PROJECT", "nonexistent_col_xyz"));
        assertTrue(ApkBuilderDatabaseHelper.addColumnIfMissing(wdb, "PROJECT", "test_extra_flag", "INTEGER NOT NULL DEFAULT 0"));
        assertFalse("Second addColumnIfMissing call must be a no-op",
            ApkBuilderDatabaseHelper.addColumnIfMissing(wdb, "PROJECT", "test_extra_flag", "INTEGER NOT NULL DEFAULT 0"));
        assertFalse("Invalid table/column names must be rejected",
            ApkBuilderDatabaseHelper.addColumnIfMissing(wdb, "PROJECT; DROP TABLE PROJECT;--", "bad", "TEXT"));

        // 4. Atomic cascading project delete removes dependent jobs, artifacts, sessions, audits & checkpoints while preserving signing configs
        String owner = "cascade_owner";
        JSONObject proj = mProjects.createProject(owner, "CascadeApp", "com.demo.cascade", "kotlin", "xml", "kotlin_xml", null);
        String projId = proj.getString("id");
        String jobId = "bld_cascade_1";
        mDb.createBuildJob(jobId, projId, owner, "debug", "apk", "/tmp/cascade.log");
        mDb.insertArtifact(new JSONObject()
            .put("id", "art_cascade_1")
            .put("build_job_id", jobId)
            .put("project_id", projId)
            .put("owner_id", owner)
            .put("artifact_type", "apk")
            .put("storage_location", "/tmp/cascade.apk")
            .put("file_size", 1234L)
            .put("sha256", "abc")
            .put("verification_status", "VERIFIED"));
        mDb.upsertSigningConfig(new JSONObject()
            .put("id", "ks_cascade_keep")
            .put("owner_id", owner)
            .put("project_id", projId)
            .put("secure_keystore_reference", "/tmp/keep.p12")
            .put("key_alias", "release"));
        mDb.upsertAgentSession(new JSONObject()
            .put("session_id", "aisess_cascade_1")
            .put("owner_id", owner)
            .put("project_id", projId)
            .put("title", "Cascade Session"));
        mDb.insertAgentAuditEntry(new JSONObject()
            .put("id", "aud_cascade_1")
            .put("session_id", "aisess_cascade_1")
            .put("owner_id", owner)
            .put("project_id", projId)
            .put("tool_name", "read_file")
            .put("status", "DONE"));
        mDb.upsertAgentCheckpoint("batch_cascade_1", "aisess_cascade_1", owner, projId, "{}");

        assertTrue(mDb.deleteProject(projId, owner));
        assertNull(mDb.getProject(projId, owner));
        assertTrue("Build jobs must be cascade-deleted with project", mDb.listBuildJobs(projId, owner, 10).isEmpty());
        assertTrue("Build artifacts must be cascade-deleted with project", mDb.listArtifacts(projId, owner).isEmpty());
        assertNull("Agent sessions must be cascade-deleted with project", mDb.getAgentSession("aisess_cascade_1", owner));
        assertTrue("Agent audit logs must be cascade-deleted with project", mDb.listAgentAuditLogs(owner, "aisess_cascade_1", 10).isEmpty());
        assertNull("Agent checkpoints must be cascade-deleted with project", mDb.getAgentCheckpoint("batch_cascade_1", "aisess_cascade_1", owner));
        assertNotNull("Signing configs must be preserved across project deletion", mDb.getSigningConfigById("ks_cascade_keep", owner));

        // 5. Bounded in-memory AI session cache evicts oldest idle sessions while keeping them persisted in SQLite
        AiAppAssistantEngine aiEngine = new AiAppAssistantEngine(
            mCtx, mDb, mProjects, mCache, new File(mTempRoot, "ai_keys_58"),
            (method, url, headers, body) -> new AiAppAssistantEngine.HttpResponse(200, "{}", java.util.Collections.emptyMap()));
        AiAgentOrchestrator orch = new AiAgentOrchestrator(
            mCtx, mDb, mProjects, aiEngine,
            (wd, cmd, to, cf, pr) -> new AiAgentOrchestrator.ShellResult(0, "", false),
            (url, dest) -> new JSONObject());
        String firstSid = "";
        for (int i = 0; i < AiAgentOrchestrator.MAX_CACHED_SESSIONS + 5; i++) {
            JSONObject sess = orch.resetSession("cache_owner", null, "");
            if (i == 0) firstSid = sess.getString("session_id");
        }
        assertTrue("In-memory session cache must stay bounded at MAX_CACHED_SESSIONS",
            orch.getInMemorySessionCount() <= AiAgentOrchestrator.MAX_CACHED_SESSIONS);
        JSONObject rehydrated = orch.getOrCreateSessionState("cache_owner", firstSid, "");
        assertEquals("Evicted session must rehydrate transparently from SQLite", firstSid, rehydrated.getString("session_id"));
    }

    @Test
    public void test59_strictCspZeroInlineHandlersAndAiAutoApproveDefaultFalse() throws Exception {
        // 1. Strict Studio CSP: script-src 'self' with no 'unsafe-inline'
        assertTrue("STUDIO_CSP_HEADER must enforce script-src 'self'",
            ApkBuilderLocalServer.STUDIO_CSP_HEADER.contains("script-src 'self';"));
        assertFalse("STUDIO_CSP_HEADER must not allow 'unsafe-inline' in script-src",
            ApkBuilderLocalServer.STUDIO_CSP_HEADER.contains("script-src 'self' 'unsafe-inline'"));

        // 2. Zero inline on*= handlers across Studio index.html and all 10 JS modules
        android.content.res.AssetManager am = mCtx.getAssets();
        java.util.regex.Pattern inlineHandlerPattern = java.util.regex.Pattern.compile("(?i)\\bon[a-z]+\\s*=\\s*[\"']");
        String[] studioAssets = new String[]{
            "apk_builder_studio/index.html",
            "apk_builder_studio/js/core.js",
            "apk_builder_studio/js/projects.js",
            "apk_builder_studio/js/github.js",
            "apk_builder_studio/js/preview.js",
            "apk_builder_studio/js/editor.js",
            "apk_builder_studio/js/build.js",
            "apk_builder_studio/js/resources_proot.js",
            "apk_builder_studio/js/exports_settings.js",
            "apk_builder_studio/js/ai.js",
            "apk_builder_studio/js/boot.js"
        };
        for (String assetPath : studioAssets) {
            String text = readAssetText(am, assetPath);
            assertFalse("Inline event handler found in " + assetPath, inlineHandlerPattern.matcher(text).find());
        }
        String indexHtml = readAssetText(am, "apk_builder_studio/index.html");
        java.util.regex.Matcher scriptMatcher = java.util.regex.Pattern.compile("(?is)<script\\b([^>]*)>(.*?)</script>").matcher(indexHtml);
        while (scriptMatcher.find()) {
            assertTrue("All <script> tags in index.html must load external src files", scriptMatcher.group(1).contains("src="));
            assertTrue("Inline <script> body must be empty in index.html", scriptMatcher.group(2).trim().isEmpty());
        }
        assertTrue("AI agent toolbar must default to Ask Approval",
            indexHtml.contains("<option value=\"false\" selected>🛡 Ask Approval Before Edits/Shell</option>"));
        assertTrue("Floating AI overlay must default to Ask Approval",
            indexHtml.contains("<option value=\"false\" selected>🛡 Ask Approval</option>"));
        String bootJs = readAssetText(am, "apk_builder_studio/js/boot.js");
        assertTrue("boot.js must register centralized delegated Studio event listeners",
            bootJs.contains("function registerDelegatedStudioEvents()"));

        // 3. AI Agent auto_approve defaults safely to false across orchestrator & SQLite
        assertFalse("DEFAULT_AUTO_APPROVE must be false", AiAgentOrchestrator.DEFAULT_AUTO_APPROVE);
        String owner = "sec_auto_approve_owner";
        mDb.upsertAgentSession(new JSONObject()
            .put("session_id", "aisess_default_sec_1")
            .put("owner_id", owner)
            .put("project_id", "")
            .put("title", "Default Approval Session"));
        JSONObject persisted = mDb.getAgentSession("aisess_default_sec_1", owner);
        assertNotNull(persisted);
        assertFalse("SQLite AGENT_SESSION must default auto_approve to false", persisted.getBoolean("auto_approve"));

        // 4. End-to-end approval gate: omitting auto_approve pauses privileged shell execution until approved/rejected
        final java.util.concurrent.atomic.AtomicInteger llmStep = new java.util.concurrent.atomic.AtomicInteger(0);
        final java.util.concurrent.atomic.AtomicInteger shellInvocations = new java.util.concurrent.atomic.AtomicInteger(0);
        AiAppAssistantEngine.AiHttpClient mockLlm = (method, fullUrl, headers, jsonBody) -> {
            Map<String, String> hdrs = new java.util.HashMap<>();
            if ("POST".equals(method) && fullUrl.contains("/chat/completions")) {
                int step = llmStep.incrementAndGet();
                String replyJson = (step == 1)
                    ? "{\"thought\":\"Run shell check\",\"tool_calls\":[{\"tool\":\"run_termux_command\",\"args\":{\"command\":\"echo should_not_run\"}}],\"final_response\":\"\"}"
                    : "{\"thought\":\"User rejected shell command\",\"tool_calls\":[],\"final_response\":\"Understood, skipped shell command.\"}";
                try {
                    String wrapped = new JSONObject().put("choices", new org.json.JSONArray().put(
                        new JSONObject().put("message", new JSONObject().put("content", replyJson)))).toString();
                    return new AiAppAssistantEngine.HttpResponse(200, wrapped, hdrs);
                } catch (Exception e) {
                    throw new IOException(e);
                }
            }
            return new AiAppAssistantEngine.HttpResponse(200, "{}", hdrs);
        };
        AiAgentOrchestrator.ShellRunner guardedShell = (wd, cmd, to, cf, pr) -> {
            shellInvocations.incrementAndGet();
            return new AiAgentOrchestrator.ShellResult(0, "ran", false);
        };
        AiAgentOrchestrator.FileDownloader noopDl = (u, d) -> new JSONObject().put("size_bytes", 0).put("sha256", "");

        AiAppAssistantEngine ai = new AiAppAssistantEngine(mCtx, mDb, mProjects, mCache, new File(mTempRoot, "ai_keys_59"), mockLlm);
        ai.saveAiConfig(owner, new JSONObject()
            .put("provider", "openai")
            .put("api_key", "sk-test-sec59-1234567890abcdef")
            .put("model_id", "gpt-4o-mini"));

        AiAgentOrchestrator orch = new AiAgentOrchestrator(mCtx, mDb, mProjects, ai, guardedShell, noopDl);
        JSONObject freshSess = orch.resetSession(owner, null, "");
        assertFalse("Fresh AI session must default auto_approve to false", freshSess.getBoolean("auto_approve"));

        // Deliberately omit auto_approve from request body
        JSONObject started = orch.startUserTurnAsync(owner, new JSONObject()
            .put("session_id", freshSess.getString("session_id"))
            .put("project_id", "")
            .put("message", "Run a shell check"));
        String sid = started.getString("session_id");
        assertFalse("Turn started without auto_approve must keep auto_approve=false", started.getBoolean("auto_approve"));

        String approvalId = "";
        long deadline = System.currentTimeMillis() + 5000L;
        while (System.currentTimeMillis() < deadline) {
            JSONObject st = orch.getOrCreateSessionState(owner, sid, "");
            if ("AWAITING_APPROVAL".equals(st.optString("status")) && st.has("pending_approval")) {
                approvalId = st.getJSONObject("pending_approval").optString("approval_id", "");
                if (!approvalId.isEmpty()) break;
            }
            Thread.sleep(25L);
        }
        assertFalse("Privileged tool must pause in AWAITING_APPROVAL when auto_approve is omitted", approvalId.isEmpty());
        assertEquals("Shell runner must not execute prior to user approval", 0, shellInvocations.get());

        orch.resolveApproval(owner, sid, approvalId, false);
        long finishDeadline = System.currentTimeMillis() + 5000L;
        while (System.currentTimeMillis() < finishDeadline) {
            JSONObject st = orch.getOrCreateSessionState(owner, sid, "");
            if ("IDLE".equals(st.optString("status"))) break;
            Thread.sleep(25L);
        }
        assertEquals("Rejected privileged tool must never invoke shell runner", 0, shellInvocations.get());
    }

    private static String readAssetText(android.content.res.AssetManager am, String assetPath) throws IOException {
        try (java.io.InputStream is = am.open(assetPath);
             java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = is.read(buf)) > 0) baos.write(buf, 0, n);
            return new String(baos.toByteArray(), StandardCharsets.UTF_8);
        }
    }
}
