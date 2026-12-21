package com.termux.app.apkbuilder;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.os.Build;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.termux.TermuxConstants;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.zip.ZipFile;

/**
 * Isolated APK Signing Manager & Real APK/AAB Analyzer.
 */
public final class ApkSigningAndAnalyzerManager {

    private static final String[] KEYSTORE_EXTENSIONS = new String[]{
        ".p12", ".jks", ".keystore", ".pfx", ".bks"
    };

    private final Context mContext;
    private final ApkBuilderDatabaseHelper mDb;
    private final File mPrivateKeysRoot;
    @Nullable
    private final File mLegacyKeysRoot;
    private final File mArtifactsRoot;

    public ApkSigningAndAnalyzerManager(@NonNull Context context) {
        this(context, ApkBuilderDatabaseHelper.getInstance(context),
            resolvePersistentKeysRoot(context),
            new File(context.getFilesDir(), "apkbuilder_private_keys"),
            new File(context.getFilesDir(), "apkbuilder_artifacts"));
    }

    public ApkSigningAndAnalyzerManager(@NonNull Context context, @NonNull ApkBuilderDatabaseHelper db,
                                        @NonNull File privateKeysRoot, @NonNull File artifactsRoot) {
        this(context, db, privateKeysRoot, null, artifactsRoot);
    }

    public ApkSigningAndAnalyzerManager(@NonNull Context context, @NonNull ApkBuilderDatabaseHelper db,
                                        @NonNull File privateKeysRoot, @Nullable File legacyKeysRoot,
                                        @NonNull File artifactsRoot) {
        this.mContext = context.getApplicationContext();
        this.mDb = db;
        this.mPrivateKeysRoot = privateKeysRoot;
        this.mLegacyKeysRoot = isDistinctDir(privateKeysRoot, legacyKeysRoot) ? legacyKeysRoot : null;
        this.mArtifactsRoot = artifactsRoot;
        if (!mPrivateKeysRoot.exists()) {
            //noinspection ResultOfMethodCallIgnored
            mPrivateKeysRoot.mkdirs();
        }
        if (!mArtifactsRoot.exists()) {
            //noinspection ResultOfMethodCallIgnored
            mArtifactsRoot.mkdirs();
        }
        try {
            syncDiskKeystoresToDatabase();
        } catch (Throwable ignored) {
        }
    }

    @NonNull
    private static File resolvePersistentKeysRoot(@NonNull Context context) {
        try {
            File termuxHome = new File(TermuxConstants.TERMUX_HOME_DIR_PATH);
            if (termuxHome.isDirectory() && termuxHome.canWrite()) {
                File homeKeys = new File(termuxHome, "apkbuilder-keystores");
                if (homeKeys.isDirectory() || homeKeys.mkdirs()) {
                    return homeKeys;
                }
            }
        } catch (Throwable ignored) {
        }
        return new File(context.getFilesDir(), "apkbuilder_private_keys");
    }

    private static boolean isDistinctDir(@NonNull File primary, @Nullable File secondary) {
        if (secondary == null) return false;
        try {
            return !primary.getCanonicalPath().equals(secondary.getCanonicalPath());
        } catch (Exception e) {
            return !primary.getAbsolutePath().equals(secondary.getAbsolutePath());
        }
    }

    @NonNull
    public File getPrivateKeysRoot() {
        return mPrivateKeysRoot;
    }

    @NonNull
    public File getArtifactsRoot() {
        return mArtifactsRoot;
    }

    /**
     * Sanitizes a user-supplied APK/AAB filename, strips path traversal characters, and
     * ensures the required .apk or .aab extension is preserved.
     */
    @NonNull
    public static String sanitizeArtifactFileName(@NonNull String rawName, @NonNull String artifactType) {
        String ext = "aab".equalsIgnoreCase(artifactType) ? ".aab" : ".apk";
        String trimmed = rawName.trim();
        // Take only the base segment if slashes were entered
        int lastSlash = Math.max(trimmed.lastIndexOf('/'), trimmed.lastIndexOf('\\'));
        if (lastSlash >= 0) trimmed = trimmed.substring(lastSlash + 1);
        trimmed = trimmed.replace("..", "");
        // Strip existing matching extension before sanitizing base name
        if (trimmed.toLowerCase(Locale.US).endsWith(ext)) {
            trimmed = trimmed.substring(0, trimmed.length() - ext.length());
        } else if (trimmed.toLowerCase(Locale.US).endsWith(".apk") || trimmed.toLowerCase(Locale.US).endsWith(".aab")) {
            trimmed = trimmed.substring(0, trimmed.length() - 4);
        }
        String safeBase = trimmed.replaceAll("[^A-Za-z0-9._-]", "_").replaceAll("^[._-]+|[._-]+$", "");
        if (safeBase.isEmpty()) {
            throw new IllegalArgumentException("Please enter a valid filename (letters, numbers, -, _, .)");
        }
        if (safeBase.length() > 140) {
            safeBase = safeBase.substring(0, 140);
        }
        return safeBase + ext;
    }

    @NonNull
    public JSONObject renameArtifact(@NonNull String artifactId, @NonNull String ownerId,
                                     @NonNull String requestedName) throws Exception {
        JSONObject art = mDb.getArtifact(artifactId, ownerId);
        if (art == null) {
            throw new IOException("Artifact not found: " + artifactId);
        }
        String artType = art.optString("artifact_type", "apk");
        String safeFileName = sanitizeArtifactFileName(requestedName, artType);
        File currentFile = new File(art.optString("storage_location", ""));
        if (!currentFile.isFile()) {
            throw new IOException("Artifact file missing on disk: " + currentFile.getName());
        }
        String rootCanon = mArtifactsRoot.getCanonicalPath();
        String curCanon = currentFile.getCanonicalPath();
        if (!curCanon.startsWith(rootCanon + File.separator)) {
            throw new SecurityException("Refusing to rename file outside artifacts directory");
        }
        File targetFile = new File(currentFile.getParentFile(), safeFileName);
        if (!currentFile.getName().equals(safeFileName)) {
            if (targetFile.exists()) {
                throw new IOException("A file named '" + safeFileName + "' already exists");
            }
            if (!currentFile.renameTo(targetFile)) {
                try (FileInputStream fis = new FileInputStream(currentFile);
                     FileOutputStream fos = new FileOutputStream(targetFile)) {
                    byte[] buf = new byte[16384];
                    int n;
                    while ((n = fis.read(buf)) > 0) fos.write(buf, 0, n);
                    fos.flush();
                }
                //noinspection ResultOfMethodCallIgnored
                currentFile.delete();
            }
        }
        JSONObject meta = art.optJSONObject("metadata");
        if (meta == null) meta = new JSONObject();
        meta.put("file_name", safeFileName);
        mDb.updateArtifactLocationAndMetadata(artifactId, ownerId, targetFile.getAbsolutePath(), meta);
        JSONObject updated = mDb.getArtifact(artifactId, ownerId);
        return updated != null ? updated : art;
    }

    @NonNull
    public JSONObject deleteArtifact(@NonNull String artifactId, @NonNull String ownerId) throws Exception {
        JSONObject art = mDb.getArtifact(artifactId, ownerId);
        if (art == null) {
            throw new IOException("Artifact not found: " + artifactId);
        }
        long freedBytes = art.optLong("file_size", 0L);
        File f = new File(art.optString("storage_location", ""));
        String deletedName = f.getName();
        if (f.exists()) {
            String rootCanon = mArtifactsRoot.getCanonicalPath();
            String fileCanon = f.getCanonicalPath();
            if (fileCanon.startsWith(rootCanon + File.separator)) {
                freedBytes = Math.max(freedBytes, f.length());
                //noinspection ResultOfMethodCallIgnored
                f.delete();
                // Clean up now-empty build artifact folder if safe
                File parent = f.getParentFile();
                if (parent != null && parent.isDirectory()
                        && parent.getCanonicalPath().startsWith(rootCanon + File.separator)) {
                    String[] remaining = parent.list();
                    if (remaining != null && remaining.length == 0) {
                        //noinspection ResultOfMethodCallIgnored
                        parent.delete();
                    }
                }
            }
        }
        boolean deleted = mDb.deleteArtifact(artifactId, ownerId);
        return new JSONObject()
            .put("ok", deleted)
            .put("deleted_id", artifactId)
            .put("deleted_file", deletedName)
            .put("freed_bytes", freedBytes);
    }

    @NonNull
    public JSONObject purgeAllArtifactsForOwner(@NonNull String ownerId,
                                                @Nullable Set<String> skipBuildJobIds) throws Exception {
        List<JSONObject> artifacts = mDb.listArtifacts(null, ownerId);
        int deletedCount = 0;
        long totalFreed = 0L;
        String rootCanon = mArtifactsRoot.getCanonicalPath();

        for (JSONObject art : artifacts) {
            String jobId = art.optString("build_job_id", "");
            if (skipBuildJobIds != null && !jobId.isEmpty() && skipBuildJobIds.contains(jobId)) {
                continue;
            }
            String artId = art.optString("id", "");
            long sz = art.optLong("file_size", 0L);
            File f = new File(art.optString("storage_location", ""));
            if (f.exists()) {
                try {
                    String fileCanon = f.getCanonicalPath();
                    if (fileCanon.startsWith(rootCanon + File.separator)) {
                        sz = Math.max(sz, f.length());
                        //noinspection ResultOfMethodCallIgnored
                        f.delete();
                        File parent = f.getParentFile();
                        if (parent != null && parent.isDirectory()
                                && parent.getCanonicalPath().startsWith(rootCanon + File.separator)) {
                            String[] rem = parent.list();
                            if (rem != null && rem.length == 0) {
                                //noinspection ResultOfMethodCallIgnored
                                parent.delete();
                            }
                        }
                    }
                } catch (Exception ignored) {
                }
            }
            if (!artId.isEmpty() && mDb.deleteArtifact(artId, ownerId)) {
                deletedCount++;
                totalFreed += Math.max(0L, sz);
            }
        }

        return new JSONObject()
            .put("ok", true)
            .put("deleted_artifacts", deletedCount)
            .put("freed_bytes", totalFreed);
    }

    @NonNull
    public JSONObject generateKeystore(@NonNull String ownerId, @NonNull String projectId,
                                       @NonNull String keyAlias, @NonNull String storePassword,
                                       @NonNull String keyPassword, @NonNull String commonName,
                                       @NonNull String organization, int validityYears) throws Exception {
        String effectiveKeyPass = keyPassword.isEmpty() ? storePassword : keyPassword;
        String cleanAlias = keyAlias.trim().isEmpty() ? "release" : keyAlias.trim();
        String cleanProjectId = projectId.trim().isEmpty() ? "default" : projectId.trim();
        if (storePassword.length() < 6 || effectiveKeyPass.length() < 6) {
            throw new IllegalArgumentException("Keystore and key passwords must be at least 6 characters");
        }
        File projectKeyDir = new File(mPrivateKeysRoot, sanitize(ownerId) + "/" + sanitize(cleanProjectId));
        if (!projectKeyDir.exists() && !projectKeyDir.mkdirs()) {
            throw new IOException("Cannot create isolated keystore directory: " + projectKeyDir.getAbsolutePath());
        }
        String id = "ks_" + UUID.randomUUID().toString().substring(0, 10);
        File ksFile = new File(projectKeyDir, id + ".p12");
        String dname = "CN=" + sanitizeDn(commonName) + ", O=" + sanitizeDn(organization) + ", C=US";
        int days = Math.max(365, Math.min(validityYears, 50) * 365);

        String keytool = findToolBinary("keytool");
        ProcessBuilder pb = new ProcessBuilder(
            keytool, "-genkeypair", "-storetype", "PKCS12",
            "-keystore", ksFile.getAbsolutePath(), "-alias", cleanAlias,
            "-keyalg", "RSA", "-keysize", "2048", "-validity", String.valueOf(days),
            "-dname", dname, "-storepass:env", "APKBUILDER_KS_PASS", "-keypass:env", "APKBUILDER_KEY_PASS"
        );
        pb.redirectErrorStream(true);
        Map<String, String> env = pb.environment();
        env.put("APKBUILDER_KS_PASS", storePassword);
        env.put("APKBUILDER_KEY_PASS", effectiveKeyPass);
        Process p = pb.start();
        String output = readProcessOutput(p);
        int exit = p.waitFor();
        if (exit != 0 || !ksFile.isFile()) {
            throw new IOException("keytool failed (exit " + exit + "): " + redactSecrets(output, storePassword, effectiveKeyPass));
        }

        File credFile = new File(projectKeyDir, id + ".cred");
        JSONObject creds = new JSONObject();
        creds.put("store_pass", storePassword);
        creds.put("key_pass", effectiveKeyPass);
        writeAtomicTextWithSync(credFile, creds.toString());
        //noinspection ResultOfMethodCallIgnored
        credFile.setReadable(false, false);
        //noinspection ResultOfMethodCallIgnored
        credFile.setReadable(true, true);

        JSONObject certInfo = inspectKeystoreCertificate(ksFile, cleanAlias, storePassword);
        JSONObject sc = new JSONObject();
        sc.put("id", id);
        sc.put("owner_id", ownerId);
        sc.put("project_id", cleanProjectId);
        sc.put("secure_keystore_reference", ksFile.getAbsolutePath());
        sc.put("file_name", ksFile.getName());
        sc.put("key_alias", certInfo.optString("alias", cleanAlias));
        sc.put("subject_dn", certInfo.optString("subject_dn", dname));
        sc.put("sha256_fingerprint", certInfo.optString("sha256_fingerprint", ""));
        sc.put("created_at", System.currentTimeMillis());

        writeKeystoreMetadataSidecar(projectKeyDir, id, sc);
        mDb.upsertSigningConfig(sc);
        sc.put("file_exists", true);
        return sc;
    }

    @NonNull
    public JSONObject uploadKeystore(@NonNull String ownerId, @NonNull String projectId,
                                     @NonNull String fileName, @NonNull byte[] keystoreBytes,
                                     @NonNull String keyAlias, @NonNull String storePassword,
                                     @NonNull String keyPassword) throws Exception {
        if (keystoreBytes.length == 0) {
            throw new IllegalArgumentException("Keystore file is empty");
        }
        String effectiveKeyPass = keyPassword.isEmpty() ? storePassword : keyPassword;
        String cleanProjectId = projectId.trim().isEmpty() ? "default" : projectId.trim();
        File projectKeyDir = new File(mPrivateKeysRoot, sanitize(ownerId) + "/" + sanitize(cleanProjectId));
        if (!projectKeyDir.exists() && !projectKeyDir.mkdirs()) {
            throw new IOException("Cannot create isolated keystore directory: " + projectKeyDir.getAbsolutePath());
        }
        String id = "ks_" + UUID.randomUUID().toString().substring(0, 10);
        String ext = resolveKeystoreExtension(fileName);
        File ksFile = new File(projectKeyDir, id + ext);
        try (FileOutputStream fos = new FileOutputStream(ksFile)) {
            fos.write(keystoreBytes);
            fos.flush();
            try {
                fos.getFD().sync();
            } catch (Throwable ignored) {
            }
        }

        JSONObject certInfo = inspectKeystoreCertificate(ksFile, keyAlias, storePassword);
        if (!certInfo.optBoolean("valid", false)) {
            //noinspection ResultOfMethodCallIgnored
            ksFile.delete();
            throw new IllegalArgumentException("Keystore verification failed: " + certInfo.optString("error", "Invalid keystore or password"));
        }

        File credFile = new File(projectKeyDir, id + ".cred");
        JSONObject creds = new JSONObject();
        creds.put("store_pass", storePassword);
        creds.put("key_pass", effectiveKeyPass);
        writeAtomicTextWithSync(credFile, creds.toString());
        //noinspection ResultOfMethodCallIgnored
        credFile.setReadable(false, false);
        //noinspection ResultOfMethodCallIgnored
        credFile.setReadable(true, true);

        JSONObject sc = new JSONObject();
        sc.put("id", id);
        sc.put("owner_id", ownerId);
        sc.put("project_id", cleanProjectId);
        sc.put("secure_keystore_reference", ksFile.getAbsolutePath());
        sc.put("file_name", fileName.trim().isEmpty() ? ksFile.getName() : fileName.trim());
        sc.put("key_alias", certInfo.optString("alias", keyAlias));
        sc.put("subject_dn", certInfo.optString("subject_dn", ""));
        sc.put("sha256_fingerprint", certInfo.optString("sha256_fingerprint", ""));
        sc.put("created_at", System.currentTimeMillis());

        writeKeystoreMetadataSidecar(projectKeyDir, id, sc);
        mDb.upsertSigningConfig(sc);
        sc.put("file_exists", true);
        return sc;
    }

    /**
     * Synchronizes disk-backed keystore metadata (.meta.json sidecars and legacy .p12/.jks/.keystore + .cred
     * pairs) from both persistent $HOME/apkbuilder-keystores and legacy files/apkbuilder_private_keys into SQLite
     * so generated and uploaded keystores never disappear across app restarts or DB rebuilds.
     */
    public synchronized int syncDiskKeystoresToDatabase() {
        int recovered = 0;
        List<File> roots = new ArrayList<>();
        if (mPrivateKeysRoot.isDirectory()) roots.add(mPrivateKeysRoot);
        if (mLegacyKeysRoot != null && mLegacyKeysRoot.isDirectory()) roots.add(mLegacyKeysRoot);

        for (File rootDir : roots) {
            File[] ownerDirs = rootDir.listFiles();
            if (ownerDirs == null) continue;
            for (File ownerDir : ownerDirs) {
                if (!ownerDir.isDirectory()) continue;
                String inferredOwner = ownerDir.getName();
                File[] projectDirs = ownerDir.listFiles();
                if (projectDirs == null) continue;
                for (File projectDir : projectDirs) {
                    if (!projectDir.isDirectory()) continue;
                    String inferredProject = projectDir.getName();
                    recovered += syncKeystoreDirectory(projectDir, inferredOwner, inferredProject);
                }
            }
        }
        return recovered;
    }

    private int syncKeystoreDirectory(@NonNull File projectDir, @NonNull String inferredOwner, @NonNull String inferredProject) {
        int synced = 0;
        File[] files = projectDir.listFiles();
        if (files == null) return 0;

        Set<String> handledIds = new LinkedHashSet<>();

        // Pass 1: Load authoritative .meta.json sidecar files
        for (File f : files) {
            if (!f.isFile() || !f.getName().endsWith(".meta.json")) continue;
            try {
                String raw = BuildRequirementDetector.readFileQuietly(f);
                if (raw.trim().isEmpty()) continue;
                JSONObject sc = new JSONObject(raw);
                String id = sc.optString("id", "").trim();
                if (id.isEmpty()) {
                    id = f.getName().substring(0, f.getName().length() - ".meta.json".length());
                    sc.put("id", id);
                }
                String ownerId = sc.optString("owner_id", "").trim();
                if (ownerId.isEmpty()) {
                    ownerId = inferredOwner.isEmpty() ? ApkBuilderDatabaseHelper.DEFAULT_OWNER_ID : inferredOwner;
                    sc.put("owner_id", ownerId);
                }
                if (sc.optString("project_id", "").trim().isEmpty()) {
                    sc.put("project_id", inferredProject);
                }
                File ksFile = new File(sc.optString("secure_keystore_reference", ""));
                if (!ksFile.isFile()) {
                    File sibling = findKeystoreFileById(projectDir, id);
                    if (sibling != null) {
                        ksFile = sibling;
                        sc.put("secure_keystore_reference", ksFile.getAbsolutePath());
                    }
                }
                File credFile = new File(projectDir, id + ".cred");
                if (!ksFile.isFile() || !credFile.isFile()) continue;

                handledIds.add(id);
                JSONObject existing = mDb.getSigningConfigById(id, ownerId);
                if (existing == null || !ksFile.getAbsolutePath().equals(existing.optString("secure_keystore_reference"))) {
                    mDb.upsertSigningConfig(sc);
                    synced++;
                }
            } catch (Exception ignored) {
            }
        }

        // Pass 2: Auto-recover legacy keystores (ks_*.p12 / .jks / .keystore + .cred with no .meta.json yet)
        for (File f : files) {
            if (!f.isFile()) continue;
            String id = extractKeystoreIdIfBinary(f.getName());
            if (id == null || handledIds.contains(id)) continue;
            File credFile = new File(projectDir, id + ".cred");
            if (!credFile.isFile()) continue;
            try {
                String ownerId = inferredOwner.isEmpty() ? ApkBuilderDatabaseHelper.DEFAULT_OWNER_ID : inferredOwner;
                JSONObject existing = mDb.getSigningConfigById(id, ownerId);
                JSONObject sc;
                if (existing != null) {
                    sc = new JSONObject(existing.toString());
                    sc.put("secure_keystore_reference", f.getAbsolutePath());
                    sc.put("file_name", f.getName());
                } else {
                    JSONObject creds = new JSONObject(BuildRequirementDetector.readFileQuietly(credFile));
                    String storePass = creds.optString("store_pass", "");
                    JSONObject certInfo = inspectKeystoreCertificate(f, null, storePass);
                    sc = new JSONObject();
                    sc.put("id", id);
                    sc.put("owner_id", ownerId);
                    sc.put("project_id", inferredProject);
                    sc.put("secure_keystore_reference", f.getAbsolutePath());
                    sc.put("file_name", f.getName());
                    sc.put("key_alias", certInfo.optString("alias", "release"));
                    sc.put("subject_dn", certInfo.optString("subject_dn", ""));
                    sc.put("sha256_fingerprint", certInfo.optString("sha256_fingerprint", ""));
                    sc.put("created_at", f.lastModified() > 0L ? f.lastModified() : System.currentTimeMillis());
                    mDb.upsertSigningConfig(sc);
                    synced++;
                }
                writeKeystoreMetadataSidecar(projectDir, id, sc);
                handledIds.add(id);
            } catch (Exception ignored) {
            }
        }
        return synced;
    }

    @NonNull
    public List<JSONObject> listSigningConfigs(@NonNull String ownerId) {
        syncDiskKeystoresToDatabase();
        List<JSONObject> rows = mDb.listSigningConfigs(ownerId);
        List<JSONObject> enriched = new ArrayList<>();
        for (JSONObject sc : rows) {
            try {
                String ksId = sc.optString("id", "");
                File ksFile = new File(sc.optString("secure_keystore_reference", ""));
                File credFile = ksFile.getParentFile() != null ? new File(ksFile.getParentFile(), ksId + ".cred") : null;
                boolean exists = ksFile.isFile() && credFile != null && credFile.isFile();
                if (!sc.has("file_name") || sc.optString("file_name", "").isEmpty()) {
                    String metaName = readMetaFileNameQuietly(ksFile.getParentFile(), ksId);
                    sc.put("file_name", !metaName.isEmpty() ? metaName : ksFile.getName());
                }
                sc.put("file_exists", exists);
                enriched.add(sc);
            } catch (Exception ignored) {
            }
        }
        return enriched;
    }

    @NonNull
    public JSONObject assignKeystoreToProject(@NonNull String ksId, @NonNull String ownerId,
                                              @NonNull String targetProjectId) throws Exception {
        String cleanProjectId = targetProjectId.trim();
        if (cleanProjectId.isEmpty()) {
            throw new IllegalArgumentException("Target project_id is required");
        }
        syncDiskKeystoresToDatabase();
        JSONObject sc = mDb.getSigningConfigById(ksId, ownerId);
        if (sc == null) {
            throw new IOException("Keystore configuration not found: " + ksId);
        }
        sc.put("project_id", cleanProjectId);
        sc.put("created_at", System.currentTimeMillis());
        File ksFile = new File(sc.optString("secure_keystore_reference", ""));
        if (ksFile.getParentFile() != null && ksFile.getParentFile().isDirectory()) {
            String metaName = readMetaFileNameQuietly(ksFile.getParentFile(), ksId);
            if (!metaName.isEmpty()) sc.put("file_name", metaName);
            writeKeystoreMetadataSidecar(ksFile.getParentFile(), ksId, sc);
        }
        mDb.upsertSigningConfig(sc);
        sc.put("file_exists", ksFile.isFile());
        return sc;
    }

    public boolean deleteKeystore(@NonNull String ksId, @NonNull String ownerId) {
        if (ksId.trim().isEmpty() || ksId.contains("..") || ksId.contains("/") || ksId.contains("\\")) {
            return false;
        }
        boolean deletedDisk = false;
        JSONObject sc = mDb.getSigningConfigById(ksId, ownerId);
        if (sc != null) {
            File ksFile = new File(sc.optString("secure_keystore_reference", ""));
            if (ksFile.getParentFile() != null) {
                deletedDisk |= deleteKeystoreFilesInDir(ksFile.getParentFile(), ksId);
            }
        }
        // Also scan owner directories in primary & legacy roots to prevent any orphan file from resurrecting on restart
        List<File> roots = new ArrayList<>();
        if (mPrivateKeysRoot.isDirectory()) roots.add(mPrivateKeysRoot);
        if (mLegacyKeysRoot != null && mLegacyKeysRoot.isDirectory()) roots.add(mLegacyKeysRoot);
        String safeOwner = sanitize(ownerId);
        for (File r : roots) {
            File ownerDir = new File(r, safeOwner);
            File[] projDirs = ownerDir.isDirectory() ? ownerDir.listFiles() : null;
            if (projDirs == null) continue;
            for (File pd : projDirs) {
                if (pd.isDirectory()) {
                    deletedDisk |= deleteKeystoreFilesInDir(pd, ksId);
                }
            }
        }
        boolean deletedDb = mDb.deleteSigningConfig(ksId, ownerId);
        return deletedDb || deletedDisk;
    }

    private boolean deleteKeystoreFilesInDir(@NonNull File dir, @NonNull String ksId) {
        if (!isInsideKeystoreRoots(dir)) return false;
        boolean any = false;
        List<String> suffixes = new ArrayList<>(Arrays.asList(KEYSTORE_EXTENSIONS));
        suffixes.add(".cred");
        suffixes.add(".meta.json");
        for (String suf : suffixes) {
            File target = new File(dir, ksId + suf);
            if (target.isFile() && isInsideKeystoreRoots(target)) {
                //noinspection ResultOfMethodCallIgnored
                target.setWritable(true, false);
                if (target.delete()) any = true;
            }
        }
        return any;
    }

    private boolean isInsideKeystoreRoots(@NonNull File candidate) {
        try {
            String candCanon = candidate.getCanonicalPath();
            String primaryCanon = mPrivateKeysRoot.getCanonicalPath();
            if (candCanon.equals(primaryCanon) || candCanon.startsWith(primaryCanon + File.separator)) {
                return true;
            }
            if (mLegacyKeysRoot != null) {
                String legacyCanon = mLegacyKeysRoot.getCanonicalPath();
                if (candCanon.equals(legacyCanon) || candCanon.startsWith(legacyCanon + File.separator)) {
                    return true;
                }
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private static void writeKeystoreMetadataSidecar(@NonNull File projectKeyDir, @NonNull String id,
                                                     @NonNull JSONObject sc) throws IOException {
        File metaFile = new File(projectKeyDir, id + ".meta.json");
        String serialized;
        try {
            serialized = sc.toString(2);
        } catch (Exception e) {
            serialized = sc.toString();
        }
        writeAtomicTextWithSync(metaFile, serialized);
    }

    @NonNull
    private static String readMetaFileNameQuietly(@Nullable File dir, @NonNull String ksId) {
        if (dir == null || ksId.isEmpty()) return "";
        File meta = new File(dir, ksId + ".meta.json");
        if (!meta.isFile()) return "";
        try {
            return new JSONObject(BuildRequirementDetector.readFileQuietly(meta)).optString("file_name", "");
        } catch (Exception ignored) {
            return "";
        }
    }

    private static void writeAtomicTextWithSync(@NonNull File target, @NonNull String text) throws IOException {
        File parent = target.getParentFile();
        if (parent != null && !parent.exists()) {
            //noinspection ResultOfMethodCallIgnored
            parent.mkdirs();
        }
        File tmp = new File(parent, target.getName() + ".part." + System.nanoTime());
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(text.getBytes(StandardCharsets.UTF_8));
            fos.flush();
            try {
                fos.getFD().sync();
            } catch (Throwable ignored) {
            }
        }
        if (target.exists()) {
            //noinspection ResultOfMethodCallIgnored
            target.delete();
        }
        if (!tmp.renameTo(target)) {
            throw new IOException("Atomic rename failed for " + target.getAbsolutePath());
        }
    }

    @NonNull
    private static String resolveKeystoreExtension(@NonNull String fileName) {
        String low = fileName.trim().toLowerCase(Locale.US);
        for (String ext : KEYSTORE_EXTENSIONS) {
            if (low.endsWith(ext)) return ext;
        }
        return ".p12";
    }

    @Nullable
    private static String extractKeystoreIdIfBinary(@NonNull String fileName) {
        String low = fileName.toLowerCase(Locale.US);
        for (String ext : KEYSTORE_EXTENSIONS) {
            if (low.endsWith(ext) && fileName.length() > ext.length()) {
                return fileName.substring(0, fileName.length() - ext.length());
            }
        }
        return null;
    }

    @Nullable
    private static File findKeystoreFileById(@NonNull File dir, @NonNull String id) {
        for (String ext : KEYSTORE_EXTENSIONS) {
            File cand = new File(dir, id + ext);
            if (cand.isFile() && cand.length() > 0) return cand;
        }
        return null;
    }

    @NonNull
    public JSONObject inspectKeystoreCertificate(@NonNull File ksFile, @Nullable String alias, @NonNull String storePassword) {
        JSONObject out = new JSONObject();
        try {
            String lowName = ksFile.getName().toLowerCase(Locale.US);
            List<String> candidateTypes = (lowName.endsWith(".jks") || lowName.endsWith(".keystore"))
                ? Arrays.asList("JKS", "PKCS12", "BKS")
                : (lowName.endsWith(".bks")
                    ? Arrays.asList("BKS", "PKCS12", "JKS")
                    : Arrays.asList("PKCS12", "JKS", "BKS"));

            KeyStore ks = null;
            Exception lastErr = null;
            char[] passChars = storePassword.toCharArray();
            for (String ksType : candidateTypes) {
                try {
                    KeyStore probe = KeyStore.getInstance(ksType);
                    try (FileInputStream fis = new FileInputStream(ksFile)) {
                        probe.load(fis, passChars);
                    }
                    ks = probe;
                    break;
                } catch (Exception e) {
                    lastErr = e;
                }
            }
            if (ks == null) {
                out.put("valid", false);
                out.put("error", lastErr != null && lastErr.getMessage() != null
                    ? lastErr.getMessage() : "Unsupported keystore format or wrong password");
                return out;
            }

            String chosenAlias = alias != null ? alias.trim() : "";
            if (chosenAlias.isEmpty() || !ks.containsAlias(chosenAlias)) {
                Enumeration<String> en = ks.aliases();
                if (en.hasMoreElements()) chosenAlias = en.nextElement();
            }
            Certificate cert = !chosenAlias.isEmpty() ? ks.getCertificate(chosenAlias) : null;
            if (cert == null) {
                out.put("valid", false);
                out.put("error", "No certificate found for alias");
                return out;
            }
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] dig = md.digest(cert.getEncoded());
            StringBuilder fp = new StringBuilder();
            for (int i = 0; i < dig.length; i++) {
                if (i > 0) fp.append(':');
                fp.append(String.format(Locale.US, "%02X", dig[i] & 0xff));
            }
            out.put("valid", true);
            out.put("alias", chosenAlias);
            out.put("store_type", ks.getType());
            out.put("sha256_fingerprint", fp.toString());
            if (cert instanceof X509Certificate) {
                X509Certificate x = (X509Certificate) cert;
                out.put("subject_dn", x.getSubjectX500Principal().getName());
                out.put("issuer_dn", x.getIssuerX500Principal().getName());
                out.put("not_after", x.getNotAfter().getTime());
            }
        } catch (Exception e) {
            try {
                out.put("valid", false);
                out.put("error", e.getMessage());
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    @NonNull
    public File signReleaseArtifact(@NonNull String ownerId, @NonNull String projectId,
                                    @NonNull File unsignedArtifact, @NonNull String outputFormat) throws Exception {
        JSONObject sc = mDb.getSigningConfigForProject(projectId, ownerId);
        if (sc == null) {
            syncDiskKeystoresToDatabase();
            sc = mDb.getSigningConfigForProject(projectId, ownerId);
        }
        if (sc == null) {
            throw new IllegalStateException("No release signing keystore configured for this project. Configure one in Keystores and Signing.");
        }
        String ksId = sc.optString("id");
        File ksFile = new File(sc.optString("secure_keystore_reference"));
        File credFile = new File(ksFile.getParentFile(), ksId + ".cred");
        if (!ksFile.isFile() || !credFile.isFile()) {
            throw new IOException("Configured keystore or isolated credential file is missing");
        }
        JSONObject creds = new JSONObject(BuildRequirementDetector.readFileQuietly(credFile));
        String storePass = creds.optString("store_pass");
        String keyPass = creds.optString("key_pass");
        String alias = sc.optString("key_alias");

        if ("aab".equalsIgnoreCase(outputFormat)) {
            String jarsigner = findToolBinary("jarsigner");
            ProcessBuilder pb = new ProcessBuilder(
                jarsigner, "-sigalg", "SHA256withRSA", "-digestalg", "SHA-256",
                "-keystore", ksFile.getAbsolutePath(),
                "-storepass:env", "APKBUILDER_KS_PASS", "-keypass:env", "APKBUILDER_KEY_PASS",
                unsignedArtifact.getAbsolutePath(), alias
            );
            pb.redirectErrorStream(true);
            pb.environment().put("APKBUILDER_KS_PASS", storePass);
            pb.environment().put("APKBUILDER_KEY_PASS", keyPass);
            Process p = pb.start();
            String out = readProcessOutput(p);
            if (p.waitFor() != 0) throw new IOException("AAB signing failed: " + redactSecrets(out, storePass, keyPass));
            return unsignedArtifact;
        }

        File aligned = new File(unsignedArtifact.getParentFile(), unsignedArtifact.getName().replace(".apk", "-aligned.apk"));
        File signed = new File(unsignedArtifact.getParentFile(), unsignedArtifact.getName().replace(".apk", "-signed.apk"));
        String zipalignBin = findToolBinary("zipalign");
        String apksignerBin = findToolBinary("apksigner");
        try {
            // Try 16 KB alignment first for Android 15+, falling back cleanly to -f -p 4
            ProcessBuilder zpb16 = new ProcessBuilder(zipalignBin, "-f", "-p", "-P", "16", "4",
                unsignedArtifact.getAbsolutePath(), aligned.getAbsolutePath());
            zpb16.redirectErrorStream(true);
            Process zp16 = zpb16.start();
            String zout = readProcessOutput(zp16);
            int zrc = zp16.waitFor();
            if (zrc != 0 || !aligned.isFile() || aligned.length() == 0) {
                ProcessBuilder zpb = new ProcessBuilder(zipalignBin, "-f", "-p", "4",
                    unsignedArtifact.getAbsolutePath(), aligned.getAbsolutePath());
                zpb.redirectErrorStream(true);
                Process zp = zpb.start();
                zout = readProcessOutput(zp);
                zrc = zp.waitFor();
            }
            if (zrc != 0 || !aligned.isFile()) throw new IOException("zipalign failed: " + zout);

            ProcessBuilder spb = new ProcessBuilder(
                apksignerBin, "sign",
                "--v1-signing-enabled", "true",
                "--v2-signing-enabled", "true",
                "--v3-signing-enabled", "true",
                "--ks", ksFile.getAbsolutePath(),
                "--ks-key-alias", alias,
                "--ks-pass", "env:APKBUILDER_KS_PASS",
                "--key-pass", "env:APKBUILDER_KEY_PASS",
                "--out", signed.getAbsolutePath(),
                aligned.getAbsolutePath()
            );
            spb.redirectErrorStream(true);
            spb.environment().put("APKBUILDER_KS_PASS", storePass);
            spb.environment().put("APKBUILDER_KEY_PASS", keyPass);
            Process sp = spb.start();
            String sout = readProcessOutput(sp);
            if (sp.waitFor() != 0 || !signed.isFile()) {
                throw new IOException("apksigner sign failed: " + redactSecrets(sout, storePass, keyPass));
            }

            ProcessBuilder vpb = new ProcessBuilder(apksignerBin, "verify", signed.getAbsolutePath());
            vpb.redirectErrorStream(true);
            Process vp = vpb.start();
            String vout = readProcessOutput(vp);
            if (vp.waitFor() != 0) {
                throw new IOException("apksigner verify failed on signed release APK: " + vout.trim());
            }
            return signed;
        } finally {
            if (aligned.exists()) {
                //noinspection ResultOfMethodCallIgnored
                aligned.delete();
            }
        }
    }

    @NonNull
    public JSONObject analyzeArtifact(@NonNull File artifactFile, @NonNull String artifactType) throws Exception {
        if (!artifactFile.isFile() || artifactFile.length() == 0) {
            throw new IOException("Artifact file missing or empty: " + artifactFile.getAbsolutePath());
        }
        int entryCount;
        boolean hasManifest;
        boolean hasDexOrBundle;
        try (ZipFile zf = new ZipFile(artifactFile)) {
            entryCount = zf.size();
            hasManifest = zf.getEntry("AndroidManifest.xml") != null || zf.getEntry("base/manifest/AndroidManifest.xml") != null;
            hasDexOrBundle = zf.getEntry("classes.dex") != null || zf.getEntry("BundleConfig.pb") != null;
        }

        String sha256 = GlobalResourceCacheManager.computeFileSha256(artifactFile);
        JSONObject meta = new JSONObject();
        meta.put("file_name", artifactFile.getName());
        meta.put("artifact_type", artifactType);
        meta.put("file_size", artifactFile.length());
        meta.put("sha256", sha256);
        meta.put("zip_entries", entryCount);
        meta.put("has_manifest", hasManifest);
        meta.put("has_dex_or_bundle", hasDexOrBundle);
        meta.put("verified_structure", hasManifest);

        JSONArray permsArr = new JSONArray();
        String pkgName = "";
        String appName = "";
        String versionName = "";
        long versionCode = 0L;
        int minSdk = 0;
        int targetSdk = 0;
        String certSha256 = "";
        boolean isTestOnly = false;
        PackageInfo parsedPkgInfo = null;

        if ("apk".equalsIgnoreCase(artifactType)) {
            try {
                PackageManager pm = mContext.getPackageManager();
                int flags = PackageManager.GET_PERMISSIONS
                    | (Build.VERSION.SDK_INT >= 28 ? PackageManager.GET_SIGNING_CERTIFICATES : PackageManager.GET_SIGNATURES);
                PackageInfo pi = pm.getPackageArchiveInfo(artifactFile.getAbsolutePath(), flags);
                parsedPkgInfo = pi;
                if (pi != null) {
                    pkgName = pi.packageName != null ? pi.packageName : "";
                    versionName = pi.versionName != null ? pi.versionName : "";
                    versionCode = Build.VERSION.SDK_INT >= 28 ? pi.getLongVersionCode() : pi.versionCode;
                    if (pi.applicationInfo != null) {
                        pi.applicationInfo.sourceDir = artifactFile.getAbsolutePath();
                        pi.applicationInfo.publicSourceDir = artifactFile.getAbsolutePath();
                        CharSequence lbl = pi.applicationInfo.loadLabel(pm);
                        appName = lbl != null ? lbl.toString() : pkgName;
                        minSdk = pi.applicationInfo.minSdkVersion;
                        targetSdk = pi.applicationInfo.targetSdkVersion;
                        isTestOnly = (pi.applicationInfo.flags & ApplicationInfo.FLAG_TEST_ONLY) != 0;
                    }
                    if (pi.requestedPermissions != null) {
                        for (String perm : pi.requestedPermissions) permsArr.put(perm);
                    }
                    Signature[] sigs = (Build.VERSION.SDK_INT >= 28 && pi.signingInfo != null)
                        ? pi.signingInfo.getApkContentsSigners() : pi.signatures;
                    if (sigs != null && sigs.length > 0) {
                        MessageDigest md = MessageDigest.getInstance("SHA-256");
                        byte[] dig = md.digest(sigs[0].toByteArray());
                        StringBuilder fp = new StringBuilder();
                        for (int i = 0; i < dig.length; i++) {
                            if (i > 0) fp.append(':');
                            fp.append(String.format(Locale.US, "%02X", dig[i] & 0xff));
                        }
                        certSha256 = fp.toString();
                    }
                }
            } catch (Exception ignored) {
            }
        }

        meta.put("package_name", pkgName);
        meta.put("app_name", appName);
        meta.put("version_name", versionName);
        meta.put("version_code", versionCode);
        meta.put("min_sdk", minSdk);
        meta.put("target_sdk", targetSdk);
        meta.put("requested_permissions", permsArr);
        boolean hasSigBlock = "apk".equalsIgnoreCase(artifactType) && hasApkSignatureBlock(artifactFile);
        meta.put("signing_certificate_sha256", certSha256);
        meta.put("is_signed", !certSha256.isEmpty() || hasSigBlock);
        meta.put("has_signature_block", hasSigBlock);
        meta.put("is_test_only", isTestOnly);
        meta.put("package_parse_valid", parsedPkgInfo != null);
        meta.put("quality_report", ApkQualityAndAlignmentAnalyzer.analyze(artifactFile, artifactType, parsedPkgInfo));
        return meta;
    }

    /**
     * Checks for either an APK Signing Block (v2/v3 magic "APK Sig Block 42") or a v1 JAR
     * signature entry (`META-INF/*.RSA|DSA|EC`) inside the APK file.
     */
    public static boolean hasApkSignatureBlock(@NonNull File apkFile) {
        if (!apkFile.isFile() || apkFile.length() < 32L) return false;
        // 1. Check APK Signature Scheme v2/v3 magic directly before Central Directory
        try (RandomAccessFile raf = new RandomAccessFile(apkFile, "r")) {
            long fileLen = raf.length();
            int searchLen = (int) Math.min(fileLen, 65557L);
            byte[] tail = new byte[searchLen];
            raf.seek(fileLen - searchLen);
            raf.readFully(tail);
            int eocdPos = -1;
            for (int i = searchLen - 22; i >= 0; i--) {
                if (tail[i] == 0x50 && tail[i + 1] == 0x4b && tail[i + 2] == 0x05 && tail[i + 3] == 0x06) {
                    eocdPos = i;
                    break;
                }
            }
            if (eocdPos >= 0) {
                long cdOffset = ((tail[eocdPos + 16] & 0xffL))
                    | ((tail[eocdPos + 17] & 0xffL) << 8)
                    | ((tail[eocdPos + 18] & 0xffL) << 16)
                    | ((tail[eocdPos + 19] & 0xffL) << 24);
                if (cdOffset >= 24L && cdOffset <= fileLen) {
                    byte[] magic = new byte[16];
                    raf.seek(cdOffset - 16L);
                    raf.readFully(magic);
                    if ("APK Sig Block 42".equals(new String(magic, StandardCharsets.US_ASCII))) {
                        return true;
                    }
                }
            }
        } catch (Exception ignored) {
        }
        // 2. Fallback: check v1 JAR signature block file
        try (ZipFile zf = new ZipFile(apkFile)) {
            Enumeration<? extends java.util.zip.ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                String n = en.nextElement().getName().toUpperCase(Locale.US);
                if (n.startsWith("META-INF/") && (n.endsWith(".RSA") || n.endsWith(".DSA") || n.endsWith(".EC"))) {
                    return true;
                }
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    @NonNull
    private static String findToolBinary(@NonNull String toolName) {
        String javaHome = System.getProperty("java.home", "");
        File[] candidates = new File[] {
            new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "bin/" + toolName),
            new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "lib/jvm/java-21-openjdk/bin/" + toolName),
            new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "lib/jvm/java-17-openjdk/bin/" + toolName),
            new File(javaHome, "bin/" + toolName)
        };
        for (File f : candidates) {
            if (f.isFile() && f.canExecute()) return f.getAbsolutePath();
        }
        // Also search cached Android SDK build-tools (newest version first)
        File btRoot = new File(TermuxConstants.TERMUX_HOME_DIR_PATH, "build-cache/android-sdk/build-tools");
        File[] btVers = btRoot.isDirectory() ? btRoot.listFiles() : null;
        if (btVers != null) {
            Arrays.sort(btVers, (a, b) -> b.getName().compareTo(a.getName()));
            for (File v : btVers) {
                File cand = new File(v, toolName);
                if (cand.isFile() && cand.canExecute()) return cand.getAbsolutePath();
            }
        }
        return toolName;
    }

    @NonNull
    private static String readProcessOutput(@NonNull Process p) throws IOException {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) sb.append(line).append('\n');
        }
        return sb.toString();
    }

    @NonNull
    private static String redactSecrets(@NonNull String text, String... secrets) {
        String out = text;
        for (String s : secrets) {
            if (s != null && !s.isEmpty()) out = out.replace(s, "***REDACTED***");
        }
        return out;
    }

    @NonNull private static String sanitize(@NonNull String s) { return s.replaceAll("[^A-Za-z0-9._-]", "_"); }
    @NonNull private static String sanitizeDn(@NonNull String s) {
        String clean = s.replaceAll("[,=+<>#;\"\\\\]", " ").trim();
        return clean.isEmpty() ? "AndroidDeveloper" : clean;
    }
}
