package com.termux.app.apkbuilder;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Atomic Crash-to-Fix Recovery Analyzer for GitForge Studio.
 *
 * Parses Live Preview / Logcat stack traces and Gradle / Kotlin / Java / XML / NDK
 * build errors, maps top frames back to real source files inside the active project,
 * extracts numbered surrounding source snippets, and builds a targeted AI fix payload.
 */
public final class CrashRecoveryAnalyzer {

    private static final int MAX_FRAMES = 8;
    private static final int SNIPPET_RADIUS = 6;
    private static final int MAX_SCAN_FILES = 3000;

    private static final Set<String> SKIP_DIRS = new HashSet<>(Arrays.asList(
        ".git", ".gradle", ".idea", "build", "node_modules", ".cxx", ".externalNativeBuild"
    ));

    private static final String[] FRAMEWORK_PREFIXES = new String[]{
        "android.", "androidx.", "com.android.", "java.", "javax.", "dalvik.",
        "sun.", "kotlin.", "kotlinx.", "org.gradle.", "org.apache.", "com.google.android."
    };

    // JVM / Android stack frame: "at com.demo.MainActivity.onCreate(MainActivity.kt:42)"
    private static final Pattern PAT_STACK_FRAME = Pattern.compile(
        "\\bat\\s+([A-Za-z0-9_.$<>]+)\\(([A-Za-z0-9_.$ -]+\\.(?:kt|kts|java|groovy|xml)):(\\d+)\\)");

    // Kotlin compiler: "e: file:///path/Main.kt:42:17 msg" or "e: /path/Main.kt: (42, 17): msg"
    private static final Pattern PAT_KOTLIN_ERR = Pattern.compile(
        "(?:^|\\s)[ew]:\\s*(?:file://)?(/[^\\s:()]+\\.(?:kt|kts|java)):(?:\\s*\\((\\d+),\\s*(\\d+)\\)|(\\d+)(?::(\\d+))?)");

    // Gradle script error: "Build file '/path/app/build.gradle' line: 54"
    private static final Pattern PAT_GRADLE_FILE = Pattern.compile(
        "(?:Build|Settings|Script) file '([^']+)' line:\\s*(\\d+)");

    // Generic path:line[:col]: error/warning (javac, aapt2, xml, clang/ndk, relative paths)
    private static final Pattern PAT_PATH_LINE = Pattern.compile(
        "(?:file://)?([A-Za-z0-9_./\\\\-]+\\.(?:kt|kts|java|xml|gradle|c|cpp|cc|h|hpp|js|ts|css|html|json)):(\\d+)(?::(\\d+))?");

    // Exception / error summary patterns
    private static final Pattern PAT_EXCEPTION_LINE = Pattern.compile(
        "(?:Caused by:\\s*)?([A-Za-z0-9_.$]+(?:Exception|Error|Throwable))(?::\\s*(.*))?");

    private CrashRecoveryAnalyzer() {
    }

    @NonNull
    public static JSONObject analyze(@NonNull File projectDir,
                                     @Nullable String rawLogText,
                                     @Nullable String sourceType) {
        JSONObject out = new JSONObject();
        try {
            String log = rawLogText != null ? rawLogText : "";
            String cleanSource = (sourceType != null && !sourceType.trim().isEmpty()) ? sourceType.trim() : "runtime";
            if (log.trim().isEmpty() || !projectDir.isDirectory()) {
                return out.put("ok", true)
                    .put("has_crash", false)
                    .put("source", cleanSource)
                    .put("exception_summary", "")
                    .put("frames", new JSONArray());
            }

            ProjectFileIndex index = buildProjectFileIndex(projectDir);
            String exceptionSummary = extractExceptionSummary(log);

            LinkedHashMap<String, JSONObject> dedupFrames = new LinkedHashMap<>();
            String[] lines = log.split("\\r?\\n");

            for (String rawLine : lines) {
                if (dedupFrames.size() >= MAX_FRAMES) break;
                String line = rawLine.trim();
                if (line.isEmpty()) continue;

                // 1. Gradle Build file '...' line: N
                Matcher mg = PAT_GRADLE_FILE.matcher(line);
                if (mg.find()) {
                    String rel = index.resolvePathOrName(mg.group(1), null);
                    int ln = parsePositiveInt(mg.group(2), 1);
                    addFrameIfValid(dedupFrames, projectDir, rel, ln, 0, "gradle", "build_script", line);
                }

                // 2. Kotlin compiler error (file:///... or /...: (line, col))
                Matcher mk = PAT_KOTLIN_ERR.matcher(line);
                if (mk.find()) {
                    String rel = index.resolvePathOrName(mk.group(1), null);
                    int ln = parsePositiveInt(mk.group(2) != null ? mk.group(2) : mk.group(4), 1);
                    int col = parsePositiveInt(mk.group(3) != null ? mk.group(3) : mk.group(5), 0);
                    addFrameIfValid(dedupFrames, projectDir, rel, ln, col, "kotlinc", "compiler", line);
                }

                // 3. JVM / Android runtime stack trace frame
                Matcher ms = PAT_STACK_FRAME.matcher(line);
                if (ms.find()) {
                    String fqSymbol = ms.group(1);
                    String fileName = ms.group(2);
                    int ln = parsePositiveInt(ms.group(3), 1);
                    String rel = index.resolveStackFrame(fqSymbol, fileName);
                    if (rel != null) {
                        addFrameIfValid(dedupFrames, projectDir, rel, ln, 0, fqSymbol, "stack_frame", line);
                    }
                }

                // 4. Generic path:line[:col] (javac, aapt2, XML, C/C++, JS)
                Matcher mp = PAT_PATH_LINE.matcher(line);
                while (mp.find() && dedupFrames.size() < MAX_FRAMES) {
                    String candPath = mp.group(1);
                    int ln = parsePositiveInt(mp.group(2), 1);
                    int col = parsePositiveInt(mp.group(3), 0);
                    String rel = index.resolvePathOrName(candPath, null);
                    if (rel != null) {
                        addFrameIfValid(dedupFrames, projectDir, rel, ln, col, "", "file_ref", line);
                    }
                }
            }

            JSONArray framesArr = new JSONArray();
            JSONObject primaryFrame = null;
            for (JSONObject f : dedupFrames.values()) {
                if (primaryFrame == null) primaryFrame = f;
                framesArr.put(f);
            }

            boolean hasCrash = !exceptionSummary.isEmpty() || framesArr.length() > 0;
            String aiBundle = buildAiPromptBundle(cleanSource, exceptionSummary, primaryFrame, framesArr, log);

            out.put("ok", true)
                .put("has_crash", hasCrash)
                .put("source", cleanSource)
                .put("exception_summary", exceptionSummary)
                .put("frames", framesArr)
                .put("ai_prompt_bundle", aiBundle);
            if (primaryFrame != null) {
                out.put("primary_frame", primaryFrame);
            }
        } catch (Exception e) {
            try {
                out.put("ok", false).put("error", e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    private static void addFrameIfValid(@NonNull Map<String, JSONObject> out,
                                        @NonNull File projectDir,
                                        @Nullable String relPath,
                                        int lineNum,
                                        int colNum,
                                        @NonNull String symbol,
                                        @NonNull String kind,
                                        @NonNull String rawLine) {
        if (relPath == null || relPath.isEmpty() || lineNum <= 0) return;
        String key = relPath + ":" + lineNum;
        if (out.containsKey(key)) return;
        File f = new File(projectDir, relPath);
        if (!f.isFile()) return;
        try {
            String snippet = extractNumberedSnippet(f, lineNum, SNIPPET_RADIUS);
            JSONObject frame = new JSONObject()
                .put("path", relPath)
                .put("file_name", f.getName())
                .put("line", lineNum)
                .put("column", Math.max(0, colNum))
                .put("symbol", symbol)
                .put("kind", kind)
                .put("raw", truncate(rawLine, 260))
                .put("snippet", snippet);
            out.put(key, frame);
        } catch (Exception ignored) {
        }
    }

    @NonNull
    public static String extractExceptionSummary(@NonNull String log) {
        String lastCausedBy = "";
        String firstException = "";
        String firstCompilerError = "";

        for (String raw : log.split("\\r?\\n")) {
            String line = raw.trim();
            if (line.isEmpty()) continue;

            if (line.startsWith("Caused by:")) {
                lastCausedBy = line;
                continue;
            }
            Matcher em = PAT_EXCEPTION_LINE.matcher(line);
            if (em.find() && firstException.isEmpty()) {
                firstException = line;
            }
            String low = line.toLowerCase(Locale.US);
            if (firstCompilerError.isEmpty() && (line.startsWith("e: ") || low.contains(": error:")
                    || low.startsWith("execution failed for task") || low.startsWith("> "))) {
                firstCompilerError = line;
            }
        }

        if (!lastCausedBy.isEmpty()) return truncate(lastCausedBy, 280);
        if (!firstException.isEmpty()) return truncate(firstException, 280);
        if (!firstCompilerError.isEmpty()) return truncate(firstCompilerError, 280);
        return "";
    }

    @NonNull
    public static String extractNumberedSnippet(@NonNull File file, int targetLine, int radius) {
        String content = BuildRequirementDetector.readFileQuietly(file);
        if (content.isEmpty()) return "";
        String[] lines = content.split("\\r?\\n", -1);
        int clamped = Math.max(1, Math.min(lines.length, targetLine));
        int start = Math.max(1, clamped - radius);
        int end = Math.min(lines.length, clamped + radius);
        StringBuilder sb = new StringBuilder();
        for (int i = start; i <= end; i++) {
            sb.append(i == clamped ? ">> " : "   ");
            sb.append(String.format(Locale.US, "%4d | %s\n", i, lines[i - 1]));
        }
        return sb.toString();
    }

    @NonNull
    private static String buildAiPromptBundle(@NonNull String source,
                                              @NonNull String summary,
                                              @Nullable JSONObject primaryFrame,
                                              @NonNull JSONArray frames,
                                              @NonNull String rawLog) {
        StringBuilder sb = new StringBuilder();
        sb.append("Fix this ").append("build".equalsIgnoreCase(source) ? "Android build error" : "Live Preview / runtime crash")
          .append(" directly in the project files");
        if (primaryFrame != null) {
            sb.append(" (starting at `").append(primaryFrame.optString("path"))
              .append(":").append(primaryFrame.optInt("line", 1)).append("`)");
        }
        sb.append(", then verify compilation with Gradle.\n");
        if (!summary.isEmpty()) {
            sb.append("\nSUMMARY:\n").append(summary).append("\n");
        }
        if (frames.length() > 0) {
            sb.append("\nDETECTED PROJECT FRAMES:\n");
            int limit = Math.min(3, frames.length());
            for (int i = 0; i < limit; i++) {
                JSONObject f = frames.optJSONObject(i);
                if (f == null) continue;
                sb.append("- ").append(f.optString("path")).append(":").append(f.optInt("line", 1)).append("\n");
                String snip = f.optString("snippet", "");
                if (!snip.isEmpty()) {
                    sb.append(snip).append("\n");
                }
            }
        }
        if (rawLog.length() > 4500) {
            sb.append("\nLOG TAIL:\n").append(rawLog.substring(rawLog.length() - 4500));
        } else {
            sb.append("\nLOG:\n").append(rawLog);
        }
        return sb.toString();
    }

    private static final class ProjectFileIndex {
        final String rootCanon;
        final Set<String> allRelPaths = new HashSet<>();
        final Map<String, List<String>> byFileName = new HashMap<>();

        ProjectFileIndex(@NonNull String rootCanon) {
            this.rootCanon = rootCanon;
        }

        @Nullable
        String resolvePathOrName(@Nullable String rawPath, @Nullable String preferredPkgPath) {
            if (rawPath == null || rawPath.trim().isEmpty()) return null;
            String norm = rawPath.trim().replace('\\', '/');
            if (norm.startsWith("file://")) norm = norm.substring("file://".length());

            if (norm.startsWith(rootCanon + "/")) {
                String rel = norm.substring(rootCanon.length() + 1);
                if (allRelPaths.contains(rel)) return rel;
            }
            String stripped = norm;
            while (stripped.startsWith("./")) stripped = stripped.substring(2);
            while (stripped.startsWith("/")) stripped = stripped.substring(1);
            if (allRelPaths.contains(stripped)) return stripped;

            // Suffix match for moved/sandbox paths containing app/src/...
            for (String rel : allRelPaths) {
                if (norm.endsWith("/" + rel)) return rel;
            }

            int slash = norm.lastIndexOf('/');
            String baseName = slash >= 0 ? norm.substring(slash + 1) : norm;
            List<String> cands = byFileName.get(baseName);
            if (cands == null || cands.isEmpty()) return null;
            if (cands.size() == 1) return cands.get(0);

            if (preferredPkgPath != null && !preferredPkgPath.isEmpty()) {
                for (String c : cands) {
                    if (c.contains(preferredPkgPath)) return c;
                }
            }
            // Prefer app/src/main/ files over test/other copies
            for (String c : cands) {
                if (c.startsWith("app/src/main/")) return c;
            }
            return cands.get(0);
        }

        @Nullable
        String resolveStackFrame(@NonNull String fqSymbol, @NonNull String fileName) {
            for (String fw : FRAMEWORK_PREFIXES) {
                if (fqSymbol.startsWith(fw)) return null;
            }
            // Convert com.demo.ui.MainActivity$1.onClick -> com/demo/ui/
            String clsPart = fqSymbol;
            int lastDot = clsPart.lastIndexOf('.');
            if (lastDot > 0) clsPart = clsPart.substring(0, lastDot);
            int dollar = clsPart.indexOf('$');
            if (dollar > 0) clsPart = clsPart.substring(0, dollar);
            int pkgDot = clsPart.lastIndexOf('.');
            String pkgPath = pkgDot > 0 ? clsPart.substring(0, pkgDot).replace('.', '/') + "/" : "";

            List<String> cands = byFileName.get(fileName);
            if (cands == null || cands.isEmpty()) return null;
            if (!pkgPath.isEmpty()) {
                for (String c : cands) {
                    if (c.endsWith("/" + pkgPath + fileName) || c.equals(pkgPath + fileName)) {
                        return c;
                    }
                }
            }
            if (cands.size() == 1) return cands.get(0);
            for (String c : cands) {
                if (c.startsWith("app/src/main/")) return c;
            }
            return cands.get(0);
        }
    }

    @NonNull
    private static ProjectFileIndex buildProjectFileIndex(@NonNull File projectDir) {
        String canon;
        try {
            canon = projectDir.getCanonicalPath().replace('\\', '/');
        } catch (Exception e) {
            canon = projectDir.getAbsolutePath().replace('\\', '/');
        }
        ProjectFileIndex idx = new ProjectFileIndex(canon);
        int[] visited = new int[]{0};
        scanIndex(projectDir, canon, idx, 0, visited);
        return idx;
    }

    private static void scanIndex(@NonNull File dir, @NonNull String rootCanon,
                                  @NonNull ProjectFileIndex idx, int depth, @NonNull int[] visited) {
        if (depth > 14 || visited[0] >= MAX_SCAN_FILES) return;
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File k : kids) {
            if (visited[0]++ >= MAX_SCAN_FILES) break;
            String n = k.getName();
            if (k.isDirectory()) {
                if (SKIP_DIRS.contains(n)) continue;
                scanIndex(k, rootCanon, idx, depth + 1, visited);
            } else if (k.isFile()) {
                try {
                    String p = k.getCanonicalPath().replace('\\', '/');
                    if (p.startsWith(rootCanon + "/")) {
                        String rel = p.substring(rootCanon.length() + 1);
                        idx.allRelPaths.add(rel);
                        idx.byFileName.computeIfAbsent(n, key -> new ArrayList<>()).add(rel);
                    }
                } catch (Exception ignored) {
                }
            }
        }
    }

    private static int parsePositiveInt(@Nullable String s, int fallback) {
        if (s == null || s.trim().isEmpty()) return fallback;
        try {
            int v = Integer.parseInt(s.trim());
            return v > 0 ? v : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    @NonNull
    private static String truncate(@NonNull String s, int max) {
        return s.length() <= max ? s : (s.substring(0, max) + "…");
    }
}
