package com.termux.app.apkbuilder;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.termux.TermuxConstants;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.Arrays;

/**
 * Shared low-level utilities for GitForge Studio's APK Builder subsystem.
 * Consolidates hashing, file I/O, safe JSON parsing, truncation, secret redaction,
 * and Android build-tool binary lookup into a single authoritative location.
 */
public final class ApkBuilderUtils {

    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private ApkBuilderUtils() {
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
}
