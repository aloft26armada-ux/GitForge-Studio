package com.termux.app.apkbuilder;

import android.os.Build;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.termux.TermuxConstants;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Map;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Shared low-level utilities for GitForge Studio's APK Builder subsystem.
 * Consolidates hashing, file I/O, relative pathing, safe JSON parsing, truncation,
 * secret redaction, AES-256-GCM Secret Vault, ZIP Central Directory locator,
 * Android build-tool lookup, structured logging, and Termux native Git helpers.
 */
public final class ApkBuilderUtils {

    private static final String ANDROID_KEYSTORE_PROVIDER = "AndroidKeyStore";
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    public static final class ZipCentralDirInfo {
        public final int totalEntries;
        public final long cdSize;
        public final long cdOffset;

        public ZipCentralDirInfo(int totalEntries, long cdSize, long cdOffset) {
            this.totalEntries = totalEntries;
            this.cdSize = cdSize;
            this.cdOffset = cdOffset;
        }
    }

    private ApkBuilderUtils() {
    }

    /**
     * Safe structured warning logger that never throws on pure-JVM unit tests where android.util.Log is stubbed.
     */
    public static void logWarn(@NonNull String tag, @NonNull String message, @Nullable Throwable t) {
        try {
            if (t != null) {
                Log.w(tag, message, t);
            } else {
                Log.w(tag, message);
            }
        } catch (Throwable ignored) {
            // Pure-JVM stub fallback
        }
    }

    /**
     * Safe structured debug logger that never throws on pure-JVM unit tests where android.util.Log is stubbed.
     */
    public static void logDebug(@NonNull String tag, @NonNull String message, @Nullable Throwable t) {
        try {
            if (t != null) {
                Log.d(tag, message, t);
            } else {
                Log.d(tag, message);
            }
        } catch (Throwable ignored) {
            // Pure-JVM stub fallback
        }
    }

    @NonNull
    public static String toHex(@NonNull byte[] bytes) {
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xff;
            out[i * 2] = HEX[v >>> 4];
            out[i * 2 + 1] = HEX[v & 0x0f];
        }
        return new String(out);
    }

    @NonNull
    public static String computeFileSha256(@NonNull File file) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            try (InputStream is = new BufferedInputStream(new FileInputStream(file))) {
                byte[] buf = new byte[16384];
                int n;
                while ((n = is.read(buf)) > 0) {
                    md.update(buf, 0, n);
                }
            }
            return toHex(md.digest());
        } catch (IOException ioe) {
            throw ioe;
        } catch (Exception e) {
            throw new IOException("SHA-256 calculation failed: " + e.getMessage(), e);
        }
    }

    public static void copyFile(@NonNull File src, @NonNull File dst) throws IOException {
        File parent = dst.getParentFile();
        if (parent != null && !parent.exists()) {
            //noinspection ResultOfMethodCallIgnored
            parent.mkdirs();
        }
        try (FileInputStream fis = new FileInputStream(src);
             FileOutputStream fos = new FileOutputStream(dst)) {
            byte[] buf = new byte[32768];
            int n;
            while ((n = fis.read(buf)) > 0) {
                fos.write(buf, 0, n);
            }
            fos.flush();
        }
    }

    public static boolean deleteRecursively(@Nullable File f) {
        if (f == null || !f.exists()) return true;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) {
                for (File c : kids) {
                    deleteRecursively(c);
                }
            }
        }
        //noinspection ResultOfMethodCallIgnored
        f.setWritable(true, false);
        return f.delete();
    }

    @NonNull
    public static byte[] readFileBytes(@NonNull File file) throws IOException {
        try (FileInputStream fis = new FileInputStream(file);
             ByteArrayOutputStream baos = new ByteArrayOutputStream((int) Math.min(file.length(), 1024 * 1024))) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = fis.read(buf)) > 0) {
                baos.write(buf, 0, n);
            }
            return baos.toByteArray();
        }
    }

    @NonNull
    public static String getRelativePath(@NonNull File root, @NonNull File child) {
        try {
            String r = root.getCanonicalPath();
            String c = child.getCanonicalPath();
            if (c.startsWith(r)) {
                String rel = c.substring(r.length()).replace('\\', '/');
                while (rel.startsWith("/")) rel = rel.substring(1);
                return rel;
            }
        } catch (IOException ignored) {
        }
        String r = root.getAbsolutePath();
        String c = child.getAbsolutePath();
        if (c.startsWith(r)) {
            String rel = c.substring(r.length()).replace('\\', '/');
            while (rel.startsWith("/")) rel = rel.substring(1);
            return rel;
        }
        return child.getName();
    }

    @NonNull
    public static String readProcessOutput(@NonNull Process p) throws IOException {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) sb.append(line).append('\n');
        }
        return sb.toString();
    }

    @NonNull
    public static JSONObject parseJsonObjectSafe(@Nullable String raw) {
        if (raw == null || raw.trim().isEmpty()) return new JSONObject();
        try {
            return new JSONObject(raw);
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    @NonNull
    public static JSONArray parseJsonArraySafe(@Nullable String raw) {
        if (raw == null || raw.trim().isEmpty()) return new JSONArray();
        try {
            return new JSONArray(raw);
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    @NonNull
    public static String truncate(@Nullable String s, int maxLen) {
        if (s == null) return "";
        if (maxLen <= 0 || s.length() <= maxLen) return s;
        return s.substring(0, maxLen) + "…";
    }

    @NonNull
    public static String redactSecrets(@Nullable String text, @Nullable String... secrets) {
        if (text == null || text.isEmpty() || secrets == null) return text != null ? text : "";
        String out = text;
        for (String s : secrets) {
            if (s != null && !s.isEmpty()) {
                out = out.replace(s, "***REDACTED***");
            }
        }
        return out;
    }

    // =========================================================================
    // AES-256-GCM SECRET VAULT (ANDROID KEYSTORE + 0600 FALLBACK MASTER KEY)
    // =========================================================================

    @NonNull
    public static SecretKey getOrCreateAesMasterKey(@NonNull String keystoreAlias,
                                                    @NonNull File fallbackKeyDir,
                                                    @NonNull String fallbackKeyFileName) throws Exception {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                KeyStore ks = KeyStore.getInstance(ANDROID_KEYSTORE_PROVIDER);
                ks.load(null);
                if (ks.containsAlias(keystoreAlias)) {
                    KeyStore.Entry entry = ks.getEntry(keystoreAlias, null);
                    if (entry instanceof KeyStore.SecretKeyEntry) {
                        return ((KeyStore.SecretKeyEntry) entry).getSecretKey();
                    }
                }
                KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE_PROVIDER);
                kg.init(new KeyGenParameterSpec.Builder(
                    keystoreAlias,
                    KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build());
                return kg.generateKey();
            } catch (Throwable ignored) {
            }
        }

        if (!fallbackKeyDir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            fallbackKeyDir.mkdirs();
        }
        File keyFile = new File(fallbackKeyDir, fallbackKeyFileName);
        if (keyFile.isFile() && keyFile.length() == 32) {
            return new SecretKeySpec(readFileBytes(keyFile), "AES");
        }
        byte[] rawKey = new byte[32];
        new SecureRandom().nextBytes(rawKey);
        try (FileOutputStream fos = new FileOutputStream(keyFile)) {
            fos.write(rawKey);
            fos.flush();
        }
        //noinspection ResultOfMethodCallIgnored
        keyFile.setReadable(false, false);
        //noinspection ResultOfMethodCallIgnored
        keyFile.setReadable(true, true);
        //noinspection ResultOfMethodCallIgnored
        keyFile.setWritable(false, false);
        //noinspection ResultOfMethodCallIgnored
        keyFile.setWritable(true, true);
        return new SecretKeySpec(rawKey, "AES");
    }

    @NonNull
    public static String[] encryptAesGcm(@NonNull SecretKey key, @NonNull String plaintext) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key);
        byte[] iv = cipher.getIV();
        byte[] encrypted = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
        return new String[]{
            Base64.encodeToString(encrypted, Base64.NO_WRAP),
            Base64.encodeToString(iv, Base64.NO_WRAP)
        };
    }

    @NonNull
    public static String decryptAesGcm(@NonNull SecretKey key, @NonNull String cipherB64,
                                       @NonNull String ivB64) throws Exception {
        byte[] iv = Base64.decode(ivB64, Base64.DEFAULT);
        byte[] encrypted = Base64.decode(cipherB64, Base64.DEFAULT);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, iv));
        return new String(cipher.doFinal(encrypted), StandardCharsets.UTF_8);
    }

    // =========================================================================
    // ZIP END-OF-CENTRAL-DIRECTORY (EOCD) LOCATOR
    // =========================================================================

    @Nullable
    public static ZipCentralDirInfo findZipCentralDirectory(@NonNull RandomAccessFile raf) throws IOException {
        long fileLen = raf.length();
        if (fileLen < 22L) return null;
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
        if (eocdPos < 0) return null;
        ByteBuffer eocd = ByteBuffer.wrap(tail, eocdPos, 22).slice().order(ByteOrder.LITTLE_ENDIAN);
        int totalEntries = eocd.getShort(10) & 0xffff;
        long cdSize = eocd.getInt(12) & 0xffffffffL;
        long cdOffset = eocd.getInt(16) & 0xffffffffL;
        if (cdOffset < 0 || cdOffset + cdSize > fileLen) return null;
        return new ZipCentralDirInfo(totalEntries, cdSize, cdOffset);
    }

    // =========================================================================
    // TERMUX NATIVE BUILD TOOL & GIT HELPERS
    // =========================================================================

    /**
     * Locates an executable Android/Java build tool (apksigner, zipalign, keytool, jarsigner)
     * across Termux $PREFIX/bin, bundled OpenJDKs, java.home, and cached Android SDK build-tools.
     */
    @Nullable
    public static String resolveBuildToolBinary(@NonNull String toolName) {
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

    @Nullable
    public static File resolveGitBinary() {
        File[] candidates = new File[]{
            new File(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH, "git"),
            new File("/usr/bin/git"),
            new File("/bin/git")
        };
        for (File f : candidates) {
            if (f.isFile() && f.canExecute()) return f;
        }
        return null;
    }

    /**
     * Writes an ephemeral owner-only (0700) GIT_ASKPASS shell script that reads the PAT
     * strictly from the GH_ASKPASS_TOKEN environment variable (never persisted on disk).
     */
    public static void writeGitAskPassScript(@NonNull File askPassFile) throws IOException {
        File parent = askPassFile.getParentFile();
        if (parent != null && !parent.exists()) {
            //noinspection ResultOfMethodCallIgnored
            parent.mkdirs();
        }
        File termuxSh = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "bin/sh");
        String shPath = termuxSh.isFile() ? termuxSh.getAbsolutePath() : "/system/bin/sh";
        String script = "#!" + shPath + "\n"
            + "case \"$1\" in\n"
            + "  *Username*|*username*) printf '%s\\n' 'x-access-token' ;;\n"
            + "  *) printf '%s\\n' \"$GH_ASKPASS_TOKEN\" ;;\n"
            + "esac\n";
        try (FileOutputStream fos = new FileOutputStream(askPassFile)) {
            fos.write(script.getBytes(StandardCharsets.UTF_8));
            fos.flush();
        }
        //noinspection ResultOfMethodCallIgnored
        askPassFile.setReadable(false, false);
        //noinspection ResultOfMethodCallIgnored
        askPassFile.setReadable(true, true);
        //noinspection ResultOfMethodCallIgnored
        askPassFile.setWritable(false, false);
        //noinspection ResultOfMethodCallIgnored
        askPassFile.setWritable(true, true);
        //noinspection ResultOfMethodCallIgnored
        askPassFile.setExecutable(false, false);
        //noinspection ResultOfMethodCallIgnored
        askPassFile.setExecutable(true, true);
    }

    public static void populateTermuxGitEnv(@NonNull Map<String, String> env,
                                            @Nullable File askPassFile,
                                            @Nullable String token) {
        String prefix = TermuxConstants.TERMUX_PREFIX_DIR_PATH;
        env.put("PREFIX", prefix);
        env.put("HOME", TermuxConstants.TERMUX_HOME_DIR_PATH);
        env.put("TMPDIR", prefix + "/tmp");
        env.put("PATH", prefix + "/bin:" + System.getenv("PATH"));
        env.put("LD_LIBRARY_PATH", prefix + "/lib");
        env.put("GIT_TERMINAL_PROMPT", "0");
        if (askPassFile != null && token != null && !token.isEmpty()) {
            env.put("GIT_ASKPASS", askPassFile.getAbsolutePath());
            env.put("GH_ASKPASS_TOKEN", token);
        }
    }
}
