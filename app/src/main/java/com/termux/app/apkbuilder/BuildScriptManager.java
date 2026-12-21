package com.termux.app.apkbuilder;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.termux.TermuxConstants;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Ranked Build Script Auto-Detection, Static Inspection, Hash-Pinned Workspace Trust,
 * Termux-Safe Execution Preparation, and Multi-Path Artifact Harvesting Engine.
 */
public final class BuildScriptManager {

    public static final String CONFIG_REL_PATH = ".apkbuilder/build_script.json";

    private static final List<String> PRIORITY_ROOT_SCRIPTS = Arrays.asList(
        "build.sh",
        "build-apk.sh",
        "build_apk.sh",
        "build-android.sh",
        "build_android.sh",
        "build-termux.sh",
        "build_termux.sh",
        "compile.sh",
        "make-apk.sh",
        "make_apk.sh",
        "assemble.sh"
    );

    private static final List<String> SUB_SCRIPT_DIRS = Arrays.asList(
        "scripts", "tools", "ci", "bin"
    );

    private static final Set<String> HELPER_EXCLUSION_NAMES = new HashSet<>(Arrays.asList(
        "clean.sh", "uninstall.sh", "format.sh", "lint.sh", "test.sh", "release-notes.sh"
    ));

    private static final List<String> CHECKABLE_CLI_TOOLS = Arrays.asList(
        "git", "curl", "wget", "unzip", "zip", "tar", "jq", "python3",
        "cmake", "ninja", "make", "clang", "patchelf", "keytool", "aapt2", "apksigner"
    );

    private static final Pattern PAT_MAKE_TARGET = Pattern.compile("^([A-Za-z0-9_.-]+)\\s*:(?!=)");
    private static final Pattern PAT_EXPLICIT_ARTIFACT = Pattern.compile(
        "(?:APK_OUTPUT|AAB_OUTPUT|OUTPUT_APK|OUTPUT_AAB|BUILT_APK|Built|Output|Artifact)\\s*[:=]\\s*[\"']?([^\\s\"']+\\.(?:apk|aab))[\"']?",
        Pattern.CASE_INSENSITIVE
    );
    private static final Pattern PAT_ANY_ARTIFACT_PATH = Pattern.compile(
        "((?:/|[A-Za-z0-9_.-]+/)[A-Za-z0-9_./+-]+\\.(?:apk|aab))"
    );

    private BuildScriptManager() {
    }

    @NonNull
    public static JSONObject buildDetectionSummary(@NonNull File projectDir,
                                                   @NonNull String buildType,
                                                   @NonNull String outputFormat) {
        return buildDetectionSummary(projectDir, buildType, outputFormat,
            new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "bin"));
    }

    /**
     * Read-only ranked discovery + static inspection + trust status calculation.
     * NEVER executes any script during detection.
     */
    @NonNull
    public static JSONObject buildDetectionSummary(@NonNull File projectDir,
                                                   @NonNull String buildType,
                                                   @NonNull String outputFormat,
                                                   @Nullable File nativeBinDir) {
        JSONObject out = new JSONObject();
        try {
            JSONObject savedCfg = loadConfig(projectDir);
            JSONObject trustedHashes = savedCfg.optJSONObject("trusted_hashes");
            if (trustedHashes == null) trustedHashes = new JSONObject();
            String savedMode = savedCfg.optString("mode", "gradle");
            String savedScript = savedCfg.optString("selected_script", "");
            String savedArgs = savedCfg.optString("script_args", "");

            LinkedHashMap<String, CandidateEntry> discovered = new LinkedHashMap<>();

            // Priority 1: User-pinned script in .apkbuilder/build_script.json
            if (!savedScript.isEmpty()) {
                File pinned = resolveInsideProject(projectDir, savedScript);
                if (pinned != null && pinned.isFile()) {
                    discovered.put(savedScript, new CandidateEntry(savedScript, pinned, 1, "PINNED", ""));
                }
            }

            // Priority 2: Well-known root build scripts
            for (String name : PRIORITY_ROOT_SCRIPTS) {
                File f = new File(projectDir, name);
                if (f.isFile() && !discovered.containsKey(name)) {
                    discovered.put(name, new CandidateEntry(name, f, 2, "ROOT_SCRIPT", ""));
                }
            }
            // Any other root *.sh scripts that look like build scripts
            File[] rootFiles = projectDir.listFiles();
            if (rootFiles != null) {
                Arrays.sort(rootFiles, Comparator.comparing(File::getName));
                for (File f : rootFiles) {
                    if (!f.isFile()) continue;
                    String n = f.getName();
                    String low = n.toLowerCase(Locale.US);
                    if (!low.endsWith(".sh") || discovered.containsKey(n) || HELPER_EXCLUSION_NAMES.contains(low)) {
                        continue;
                    }
                    String content = readScriptBounded(f);
                    if (looksLikeBuildScriptContent(content) || low.contains("build") || low.contains("apk")) {
                        discovered.put(n, new CandidateEntry(n, f, 2, "ROOT_SCRIPT", ""));
                    }
                }
            }

            // Priority 3: Subdirectory scripts (scripts/, tools/, ci/, bin/, depth <= 2)
            for (String sub : SUB_SCRIPT_DIRS) {
                File subDir = new File(projectDir, sub);
                if (!subDir.isDirectory()) continue;
                collectSubdirectoryScripts(projectDir, subDir, discovered, 0);
            }

            // Priority 4: Task runners (Makefile / GNUmakefile / package.json)
            for (String mkName : new String[]{"Makefile", "GNUmakefile"}) {
                File mf = new File(projectDir, mkName);
                if (mf.isFile()) {
                    String target = findBestMakeTarget(readScriptBounded(mf), buildType, outputFormat);
                    if (!target.isEmpty() && !discovered.containsKey(mkName)) {
                        discovered.put(mkName, new CandidateEntry(mkName, mf, 4, "MAKEFILE", target));
                    }
                }
            }
            File pkgJson = new File(projectDir, "package.json");
            if (pkgJson.isFile()) {
                String npmTarget = findBestPackageJsonTarget(readScriptBounded(pkgJson), buildType, outputFormat);
                if (!npmTarget.isEmpty() && !discovered.containsKey("package.json")) {
                    discovered.put("package.json", new CandidateEntry("package.json", pkgJson, 4, "PACKAGE_JSON", npmTarget));
                }
            }

            // Priority 5: Read-only GitHub Actions workflow hints
            JSONArray ciHints = extractCiWorkflowHints(projectDir);

            // Inspect every candidate statically
            JSONArray scriptsArr = new JSONArray();
            JSONObject recommended = null;
            for (CandidateEntry ce : discovered.values()) {
                JSONObject inspected = inspectCandidate(ce, trustedHashes, buildType, outputFormat, nativeBinDir);
                scriptsArr.put(inspected);
                if (recommended == null) {
                    recommended = inspected;
                }
            }

            // Determine active selection (never auto-enable untrusted scripts)
            String activeScript = savedScript;
            if (activeScript.isEmpty() && recommended != null) {
                activeScript = recommended.optString("path", "");
            }
            JSONObject activeObj = null;
            for (int i = 0; i < scriptsArr.length(); i++) {
                JSONObject s = scriptsArr.optJSONObject(i);
                if (s != null && activeScript.equals(s.optString("path"))) {
                    activeObj = s;
                    break;
                }
            }
            boolean activeTrusted = activeObj != null && activeObj.optBoolean("trusted", false);
            String effectiveMode = savedMode;
            if (!"gradle".equals(effectiveMode) && !activeTrusted) {
                // Safety: fall back to gradle until the script (or its updated hash) is approved
                effectiveMode = "gradle";
            }

            out.put("ok", true);
            out.put("has_scripts", scriptsArr.length() > 0);
            out.put("scripts", scriptsArr);
            out.put("ci_hints", ciHints);
            out.put("recommended_script", recommended != null ? recommended.optString("path", "") : "");
            out.put("selected_script", activeScript);
            out.put("saved_mode", savedMode);
            out.put("effective_mode", effectiveMode);
            out.put("script_args", savedArgs);
            out.put("active_script_trusted", activeTrusted);
        } catch (Exception e) {
            try {
                out.put("ok", false).put("has_scripts", false).put("scripts", new JSONArray())
                    .put("ci_hints", new JSONArray()).put("error", String.valueOf(e.getMessage()));
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    private static final class CandidateEntry {
        final String relPath;
        final File file;
        final int priority;
        final String kind;
        final String taskTarget;

        CandidateEntry(String relPath, File file, int priority, String kind, String taskTarget) {
            this.relPath = relPath;
            this.file = file;
            this.priority = priority;
            this.kind = kind;
            this.taskTarget = taskTarget;
        }
    }

    private static void collectSubdirectoryScripts(@NonNull File projectDir, @NonNull File dir,
                                                   @NonNull LinkedHashMap<String, CandidateEntry> out, int depth) {
        if (depth > 2 || !dir.isDirectory()) return;
        File[] kids = dir.listFiles();
        if (kids == null) return;
        Arrays.sort(kids, Comparator.comparing(File::getName));
        for (File k : kids) {
            if (k.isDirectory()) {
                collectSubdirectoryScripts(projectDir, k, out, depth + 1);
            } else if (k.getName().toLowerCase(Locale.US).endsWith(".sh")) {
                String low = k.getName().toLowerCase(Locale.US);
                if (HELPER_EXCLUSION_NAMES.contains(low)) continue;
                String rel = ProjectManagerAndScaffolder.getRelativePath(projectDir, k);
                if (out.containsKey(rel)) continue;
                String content = readScriptBounded(k);
                if (looksLikeBuildScriptContent(content)
                        || low.contains("build") || low.contains("apk")
                        || low.contains("fetch") || low.contains("setup") || low.contains("prep")) {
                    out.put(rel, new CandidateEntry(rel, k, 3, "SUBDIR_SCRIPT", ""));
                }
            }
        }
    }

    @NonNull
    private static JSONObject inspectCandidate(@NonNull CandidateEntry ce,
                                               @NonNull JSONObject trustedHashes,
                                               @NonNull String buildType,
                                               @NonNull String outputFormat,
                                               @Nullable File nativeBinDir) throws Exception {
        String content = readScriptBounded(ce.file);
        String lower = content.toLowerCase(Locale.US);
        String sha256 = computeFileSha256(ce.file);

        boolean callsGradle = lower.contains("gradlew") || Pattern.compile("\\bgradle\\b").matcher(lower).find();
        boolean downloadsNet = Pattern.compile("\\b(curl|wget|git\\s+clone|git\\s+submodule)\\b").matcher(lower).find();
        boolean installsPkgs = Pattern.compile("\\b(pkg\\s+install|apt-get\\s+install|apt\\s+install)\\b").matcher(lower).find();
        boolean usesNative = Pattern.compile("\\b(ndk-build|cmake|ninja|clang|gcc|make)\\b").matcher(lower).find();
        boolean acceptsArgs = content.contains("$1") || content.contains("$@") || content.contains("getopts")
            || lower.contains("--release") || lower.contains("--debug") || lower.contains("--aab");
        boolean hasCrlf = content.contains("\r\n");

        String role;
        if ("MAKEFILE".equals(ce.kind) || "PACKAGE_JSON".equals(ce.kind)) {
            role = "TASK_RUNNER";
        } else if (callsGradle || lower.contains("assembledebug") || lower.contains("assemblerelease")
                || lower.contains("bundledebug") || lower.contains("bundlerelease")
                || (lower.contains("aapt2") && lower.contains("apksigner"))) {
            role = "FULL_BUILD";
        } else {
            role = "PRE_BUILD_HOOK";
        }

        // Static risk & desktop-assumption warnings
        JSONArray warnings = new JSONArray();
        if (Pattern.compile("\\b(sudo|su\\s+-c)\\b").matcher(lower).find()) {
            warnings.put("Uses sudo/su (not available in non-root Termux — may require adaptation)");
        }
        if (Pattern.compile("(curl|wget)[^\\n|]+\\|\\s*(sh|bash)").matcher(lower).find()) {
            warnings.put("Pipes remote download directly into sh/bash (review carefully before trusting)");
        }
        if (Pattern.compile("\\brm\\s+-[a-zA-Z]*r[a-zA-Z]*f\\b").matcher(lower).find()) {
            warnings.put("Runs recursive rm -rf — inspect paths before approving");
        }
        if (content.contains("/sdcard") || content.contains("/storage/emulated")) {
            warnings.put("Accesses /sdcard external storage");
        }
        if (hasCrlf) {
            warnings.put("Windows CRLF line endings detected (will be auto-normalized before execution)");
        }

        // Check CLI tools referenced in the script against $PREFIX/bin
        JSONArray requiredTools = new JSONArray();
        JSONArray missingTools = new JSONArray();
        if (!"PACKAGE_JSON".equals(ce.kind)) {
            for (String tool : CHECKABLE_CLI_TOOLS) {
                if (Pattern.compile("(?m)(?:^|[\\s;|&`(])" + Pattern.quote(tool) + "(?:[\\s;|&`)]|$)").matcher(content).find()) {
                    requiredTools.put(tool);
                    if (nativeBinDir != null && nativeBinDir.isDirectory() && !new File(nativeBinDir, tool).isFile()) {
                        missingTools.put(tool);
                    }
                }
            }
        }

        // Capabilities tags
        JSONArray caps = new JSONArray();
        if (callsGradle) caps.put("Gradle");
        if (downloadsNet) caps.put("Network");
        if (installsPkgs) caps.put("Termux pkg/apt");
        if (usesNative) caps.put("Native NDK/C++");
        if (!ce.taskTarget.isEmpty()) caps.put("Target: " + ce.taskTarget);

        // Suggested args based on build type / format
        String suggestedArgs = "";
        if ("MAKEFILE".equals(ce.kind) || "PACKAGE_JSON".equals(ce.kind)) {
            suggestedArgs = ce.taskTarget;
        } else if (acceptsArgs) {
            if ("release".equalsIgnoreCase(buildType) && lower.contains("--release")) suggestedArgs = "--release";
            else if ("debug".equalsIgnoreCase(buildType) && lower.contains("--debug")) suggestedArgs = "--debug";
            if ("aab".equalsIgnoreCase(outputFormat) && lower.contains("--aab")) {
                suggestedArgs = suggestedArgs.isEmpty() ? "--aab" : (suggestedArgs + " --aab");
            }
        }

        String trustedSha = trustedHashes.optString(ce.relPath, "");
        boolean trusted = !trustedSha.isEmpty() && trustedSha.equals(sha256);
        boolean hashChanged = !trustedSha.isEmpty() && !trustedSha.equals(sha256);

        JSONObject item = new JSONObject();
        item.put("path", ce.relPath);
        item.put("name", ce.file.getName());
        item.put("priority", ce.priority);
        item.put("kind", ce.kind);
        item.put("role", role);
        item.put("task_target", ce.taskTarget);
        item.put("sha256", sha256);
        item.put("short_sha256", sha256.length() >= 12 ? sha256.substring(0, 12) : sha256);
        item.put("size_bytes", ce.file.length());
        item.put("has_crlf", hasCrlf);
        item.put("calls_gradle", callsGradle);
        item.put("accepts_args", acceptsArgs);
        item.put("suggested_args", suggestedArgs);
        item.put("capabilities", caps);
        item.put("warnings", warnings);
        item.put("required_tools", requiredTools);
        item.put("missing_tools", missingTools);
        item.put("trusted", trusted);
        item.put("hash_changed", hashChanged);
        return item;
    }

    @NonNull
    public static JSONObject trustAndConfigureScript(@NonNull File projectDir,
                                                     @Nullable String relPath,
                                                     @NonNull String mode,
                                                     @Nullable String scriptArgs,
                                                     boolean approveHash) throws Exception {
        String cleanMode = normalizeMode(mode);
        String cleanPath = relPath != null ? relPath.replace('\\', '/').replaceAll("^/+", "").trim() : "";
        String cleanArgs = scriptArgs != null ? scriptArgs.trim() : "";

        JSONObject cfg = loadConfig(projectDir);
        JSONObject trustedHashes = cfg.optJSONObject("trusted_hashes");
        if (trustedHashes == null) trustedHashes = new JSONObject();

        if (!cleanPath.isEmpty()) {
            File target = resolveInsideProject(projectDir, cleanPath);
            if (target == null || !target.isFile()) {
                throw new IllegalArgumentException("Build script not found inside project: " + cleanPath);
            }
            if (approveHash) {
                trustedHashes.put(cleanPath, computeFileSha256(target));
            }
        }

        cfg.put("mode", cleanMode);
        cfg.put("selected_script", cleanPath);
        cfg.put("script_args", cleanArgs);
        cfg.put("trusted_hashes", trustedHashes);
        cfg.put("updated_at", System.currentTimeMillis());
        saveConfig(projectDir, cfg);

        return buildDetectionSummary(projectDir, "debug", "apk");
    }

    @NonNull
    public static JSONObject revokeScriptTrust(@NonNull File projectDir, @Nullable String relPath) throws Exception {
        JSONObject cfg = loadConfig(projectDir);
        JSONObject trustedHashes = cfg.optJSONObject("trusted_hashes");
        if (trustedHashes != null && relPath != null && !relPath.trim().isEmpty()) {
            trustedHashes.remove(relPath.replace('\\', '/').replaceAll("^/+", "").trim());
        }
        cfg.put("mode", "gradle");
        cfg.put("updated_at", System.currentTimeMillis());
        saveConfig(projectDir, cfg);
        return buildDetectionSummary(projectDir, "debug", "apk");
    }

    /**
     * Verifies that the requested script exists inside the project AND its current SHA-256
     * exactly matches the user's pinned approval hash. Throws SecurityException otherwise.
     */
    @NonNull
    public static File verifyTrustedScriptOrThrow(@NonNull File projectDir, @NonNull String relPath) throws Exception {
        String cleanPath = relPath.replace('\\', '/').replaceAll("^/+", "").trim();
        File target = resolveInsideProject(projectDir, cleanPath);
        if (target == null || !target.isFile()) {
            throw new IOException("Selected build script does not exist: " + cleanPath);
        }
        JSONObject cfg = loadConfig(projectDir);
        JSONObject trustedHashes = cfg.optJSONObject("trusted_hashes");
        String approvedSha = trustedHashes != null ? trustedHashes.optString(cleanPath, "") : "";
        String currentSha = computeFileSha256(target);
        if (approvedSha.isEmpty()) {
            throw new SecurityException("Build script '" + cleanPath + "' has not been approved yet. Tap 'Trust & Use Script' in Build Center first.");
        }
        if (!approvedSha.equals(currentSha)) {
            throw new SecurityException("Build script '" + cleanPath + "' changed since approval (SHA-256 mismatch). Review and re-approve it in Build Center.");
        }
        return target;
    }

    public static final class PreparedScriptCommand {
        public final List<String> command;
        @Nullable
        public final File tempNormalizedFile;

        public PreparedScriptCommand(@NonNull List<String> command, @Nullable File tempNormalizedFile) {
            this.command = command;
            this.tempNormalizedFile = tempNormalizedFile;
        }

        public void cleanup() {
            if (tempNormalizedFile != null && tempNormalizedFile.exists()) {
                //noinspection ResultOfMethodCallIgnored
                tempNormalizedFile.delete();
            }
        }
    }

    /**
     * Builds the Termux-safe process command for a trusted build script, Makefile, or package.json.
     * Automatically normalizes CRLF line endings and translates desktop `/bin/bash` shebangs
     * to Termux `$PREFIX/bin/bash` in a temporary runner file so original source files remain untouched.
     */
    @NonNull
    public static PreparedScriptCommand prepareScriptCommand(@NonNull File projectDir,
                                                             @NonNull File scriptFile,
                                                             @Nullable String extraArgs,
                                                             @NonNull File nativeBinDir) throws IOException {
        String name = scriptFile.getName();
        List<String> parsedArgs = splitShellArgs(extraArgs);

        if ("Makefile".equals(name) || "GNUmakefile".equals(name)) {
            File makeBin = new File(nativeBinDir, "make");
            List<String> cmd = new ArrayList<>();
            cmd.add(makeBin.isFile() ? makeBin.getAbsolutePath() : "make");
            cmd.add("-f");
            cmd.add(scriptFile.getAbsolutePath());
            cmd.addAll(parsedArgs);
            return new PreparedScriptCommand(cmd, null);
        }

        if ("package.json".equals(name)) {
            File npmBin = new File(nativeBinDir, "npm");
            List<String> cmd = new ArrayList<>();
            cmd.add(npmBin.isFile() ? npmBin.getAbsolutePath() : "npm");
            cmd.add("run");
            if (parsedArgs.isEmpty()) cmd.add("build");
            else cmd.addAll(parsedArgs);
            return new PreparedScriptCommand(cmd, null);
        }

        // Shell script: inspect shebang and CRLF
        String raw = BuildRequirementDetector.readFileQuietly(scriptFile);
        boolean hasCrlf = raw.contains("\r\n");
        String firstLine = raw.contains("\n") ? raw.substring(0, raw.indexOf('\n')).trim() : raw.trim();
        boolean wantsBash = firstLine.contains("bash") || !firstLine.startsWith("#!");

        String interp = resolveShellInterpreter(nativeBinDir, wantsBash);
        File execTarget = scriptFile;
        File tempRunner = null;

        if (hasCrlf) {
            String normalized = raw.replace("\r\n", "\n");
            File tmpDir = new File(projectDir, ".apkbuilder");
            if (!tmpDir.exists()) {
                //noinspection ResultOfMethodCallIgnored
                tmpDir.mkdirs();
            }
            tempRunner = new File(tmpDir, ".run_" + UUID.randomUUID().toString().substring(0, 8) + "_" + name);
            ProjectManagerAndScaffolder.writeText(tempRunner, normalized);
            //noinspection ResultOfMethodCallIgnored
            tempRunner.setExecutable(true, false);
            execTarget = tempRunner;
        } else {
            //noinspection ResultOfMethodCallIgnored
            scriptFile.setExecutable(true, false);
        }

        List<String> cmd = new ArrayList<>();
        cmd.add(interp);
        cmd.add(execTarget.getAbsolutePath());
        cmd.addAll(parsedArgs);
        return new PreparedScriptCommand(cmd, tempRunner);
    }

    /**
     * Multi-path artifact harvester for both custom build scripts and standard Gradle builds.
     *  1. Checks explicit output hints logged by the script (e.g. `APK_OUTPUT=...` or `Built: path.apk`).
     *  2. Scans standard Android and custom script output directories (`app/build/outputs`,
     *     `build/outputs`, `dist`, `out`, `output`, `releases`, `release`, and project root)
     *     for the newest non-empty `.apk` / `.aab` modified after `minLastModifiedMs`.
     */
    @Nullable
    public static File harvestBuiltArtifact(@NonNull File projectDir,
                                            @NonNull String outputFormat,
                                            long minLastModifiedMs,
                                            @Nullable String buildLogOutput) {
        String ext = "aab".equalsIgnoreCase(outputFormat) ? ".aab" : ".apk";
        long thresholdMs = Math.max(0L, minLastModifiedMs - 2000L);

        // 1. Check explicit output path hints in script log output
        if (buildLogOutput != null && !buildLogOutput.isEmpty()) {
            File hinted = findHintedArtifactInLog(projectDir, buildLogOutput, ext, thresholdMs);
            if (hinted != null) return hinted;
        }

        // 2. Scan priority output directories first
        String[] priorityDirs = "aab".equalsIgnoreCase(outputFormat)
            ? new String[]{"app/build/outputs/bundle", "build/outputs/bundle", "dist", "out", "output", "releases", "release"}
            : new String[]{"app/build/outputs/apk", "app/build/intermediates/apk", "build/outputs/apk", "build/intermediates/apk", "dist", "out", "output", "releases", "release"};

        List<File> matches = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        int[] visited = new int[]{0};
        for (String rel : priorityDirs) {
            File d = new File(projectDir, rel);
            if (d.isDirectory()) {
                collectArtifactsRecursive(d, ext, thresholdMs, matches, seen, 0, 5, visited);
            }
        }
        if (!matches.isEmpty()) {
            matches.sort(Comparator.comparingLong(File::lastModified).reversed());
            return matches.get(0);
        }

        // 3. Bounded broad project scan (depth <= 4, capped at MAX_ARTIFACT_SCAN_ENTRIES)
        collectArtifactsRecursive(projectDir, ext, thresholdMs, matches, seen, 0, 4, visited);
        if (matches.isEmpty()) return null;
        matches.sort(Comparator.comparingLong(File::lastModified).reversed());
        return matches.get(0);
    }

    @Nullable
    private static File findHintedArtifactInLog(@NonNull File projectDir, @NonNull String log,
                                                @NonNull String ext, long thresholdMs) {
        File best = null;
        Matcher m = PAT_EXPLICIT_ARTIFACT.matcher(log);
        while (m.find()) {
            File cand = resolveLogArtifactPath(projectDir, m.group(1));
            if (cand != null && cand.isFile() && cand.length() > 0
                    && cand.getName().toLowerCase(Locale.US).endsWith(ext)
                    && cand.lastModified() >= thresholdMs) {
                if (best == null || cand.lastModified() >= best.lastModified()) best = cand;
            }
        }
        if (best != null) return best;

        Matcher any = PAT_ANY_ARTIFACT_PATH.matcher(log);
        while (any.find()) {
            File cand = resolveLogArtifactPath(projectDir, any.group(1));
            if (cand != null && cand.isFile() && cand.length() > 0
                    && cand.getName().toLowerCase(Locale.US).endsWith(ext)
                    && cand.lastModified() >= thresholdMs) {
                if (best == null || cand.lastModified() >= best.lastModified()) best = cand;
            }
        }
        return best;
    }

    @Nullable
    private static File resolveLogArtifactPath(@NonNull File projectDir, @NonNull String rawPath) {
        String clean = rawPath.trim().replaceAll("[,;:)]+$", "");
        if (clean.isEmpty()) return null;
        File f = new File(clean);
        if (f.isAbsolute()) return f.isFile() ? f : null;
        return resolveInsideProject(projectDir, clean);
    }

    private static final int MAX_ARTIFACT_SCAN_ENTRIES = 1200;

    private static void collectArtifactsRecursive(@NonNull File dir, @NonNull String ext, long thresholdMs,
                                                  @NonNull List<File> out, @NonNull Set<String> seen,
                                                  int depth, int maxDepth, @NonNull int[] visited) {
        if (depth > maxDepth || !dir.isDirectory() || visited[0] >= MAX_ARTIFACT_SCAN_ENTRIES) return;
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File k : kids) {
            if (visited[0]++ >= MAX_ARTIFACT_SCAN_ENTRIES) break;
            String n = k.getName();
            if (k.isDirectory()) {
                if (".git".equals(n) || ".gradle".equals(n) || ".apkbuilder".equals(n)
                        || "node_modules".equals(n) || ".cxx".equals(n) || "intermediates".equals(n)) {
                    continue;
                }
                collectArtifactsRecursive(k, ext, thresholdMs, out, seen, depth + 1, maxDepth, visited);
            } else if (n.toLowerCase(Locale.US).endsWith(ext) && k.length() > 0 && k.lastModified() >= thresholdMs) {
                if (seen.add(k.getAbsolutePath())) out.add(k);
            }
        }
    }

    @NonNull
    private static JSONArray extractCiWorkflowHints(@NonNull File projectDir) {
        JSONArray hints = new JSONArray();
        File wfDir = new File(projectDir, ".github/workflows");
        if (!wfDir.isDirectory()) return hints;
        File[] files = wfDir.listFiles((d, n) -> {
            String l = n.toLowerCase(Locale.US);
            return l.endsWith(".yml") || l.endsWith(".yaml");
        });
        if (files == null) return hints;
        Arrays.sort(files, Comparator.comparing(File::getName));
        for (File f : files) {
            String txt = readScriptBounded(f);
            List<String> gradleLines = new ArrayList<>();
            for (String rawLine : txt.split("\\r?\\n")) {
                String t = rawLine.trim();
                if (t.contains("gradlew") || t.contains("assemble") || t.contains("bundle")) {
                    if (t.startsWith("run:")) t = t.substring(4).trim();
                    if (!t.isEmpty() && !t.startsWith("#")) gradleLines.add(t);
                }
            }
            if (!gradleLines.isEmpty()) {
                try {
                    hints.put(new JSONObject()
                        .put("file", ".github/workflows/" + f.getName())
                        .put("commands", new JSONArray(gradleLines.subList(0, Math.min(4, gradleLines.size())))));
                } catch (Exception ignored) {
                }
            }
        }
        return hints;
    }

    private static boolean looksLikeBuildScriptContent(@NonNull String content) {
        String low = content.toLowerCase(Locale.US);
        return low.contains("gradlew") || low.contains("gradle ")
            || low.contains("assembledebug") || low.contains("assemblerelease")
            || low.contains("bundledebug") || low.contains("bundlerelease")
            || low.contains("ndk-build") || low.contains("aapt2")
            || low.contains(".apk") || low.contains(".aab");
    }

    @NonNull
    private static String findBestMakeTarget(@NonNull String makefileText, @NonNull String buildType, @NonNull String outputFormat) {
        Set<String> targets = new LinkedHashSet<>();
        for (String line : makefileText.split("\\r?\\n")) {
            Matcher m = PAT_MAKE_TARGET.matcher(line);
            if (m.find()) {
                String t = m.group(1).trim();
                if (!t.startsWith(".")) targets.add(t);
            }
        }
        String[] preferred = "release".equalsIgnoreCase(buildType)
            ? new String[]{"release", "apk-release", "apk", "build", "android", "all"}
            : new String[]{"debug", "apk-debug", "apk", "build", "android", "all"};
        for (String p : preferred) {
            if (targets.contains(p)) return p;
        }
        return "";
    }

    @NonNull
    private static String findBestPackageJsonTarget(@NonNull String pkgText, @NonNull String buildType, @NonNull String outputFormat) {
        try {
            JSONObject obj = new JSONObject(pkgText);
            JSONObject scripts = obj.optJSONObject("scripts");
            if (scripts == null) return "";
            String[] preferred = "release".equalsIgnoreCase(buildType)
                ? new String[]{"build:android:release", "android:release", "build:apk", "apk", "build:android", "android:build"}
                : new String[]{"build:android:debug", "android:debug", "build:apk", "apk", "build:android", "android:build"};
            for (String p : preferred) {
                if (scripts.has(p)) return p;
            }
            Iterator<String> it = scripts.keys();
            while (it.hasNext()) {
                String k = it.next();
                String low = k.toLowerCase(Locale.US);
                if (low.contains("apk") || (low.contains("android") && low.contains("build"))) return k;
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    @NonNull
    private static String resolveShellInterpreter(@NonNull File nativeBinDir, boolean wantsBash) {
        if (wantsBash) {
            File bash = new File(nativeBinDir, "bash");
            if (bash.isFile() && bash.canExecute()) return bash.getAbsolutePath();
        }
        File sh = new File(nativeBinDir, "sh");
        if (sh.isFile() && sh.canExecute()) return sh.getAbsolutePath();
        if (new File("/bin/bash").isFile() && wantsBash) return "/bin/bash";
        if (new File("/bin/sh").isFile()) return "/bin/sh";
        return "/system/bin/sh";
    }

    @NonNull
    public static List<String> splitShellArgs(@Nullable String raw) {
        List<String> out = new ArrayList<>();
        if (raw == null || raw.trim().isEmpty()) return out;
        StringBuilder cur = new StringBuilder();
        char quote = 0;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (quote != 0) {
                if (c == quote) quote = 0;
                else cur.append(c);
            } else if (c == '\'' || c == '"') {
                quote = c;
            } else if (Character.isWhitespace(c)) {
                if (cur.length() > 0) {
                    out.add(cur.toString());
                    cur.setLength(0);
                }
            } else {
                cur.append(c);
            }
        }
        if (cur.length() > 0) out.add(cur.toString());
        return out;
    }

    @NonNull
    public static String normalizeMode(@Nullable String mode) {
        if (mode == null) return "gradle";
        String m = mode.trim().toLowerCase(Locale.US);
        if ("script".equals(m) || "prebuild_gradle".equals(m) || "gradle".equals(m)) return m;
        return "gradle";
    }

    @NonNull
    public static JSONObject loadConfig(@NonNull File projectDir) {
        File cfgFile = new File(projectDir, CONFIG_REL_PATH);
        if (!cfgFile.isFile()) return new JSONObject();
        try {
            return new JSONObject(BuildRequirementDetector.readFileQuietly(cfgFile));
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private static void saveConfig(@NonNull File projectDir, @NonNull JSONObject cfg) throws IOException {
        File cfgFile = new File(projectDir, CONFIG_REL_PATH);
        String serialized;
        try {
            serialized = cfg.toString(2);
        } catch (Exception e) {
            serialized = cfg.toString();
        }
        ProjectManagerAndScaffolder.writeText(cfgFile, serialized);
    }

    @Nullable
    public static File resolveInsideProject(@NonNull File projectDir, @NonNull String relPath) {
        try {
            String clean = relPath.replace('\\', '/').replaceAll("^/+", "");
            if (clean.isEmpty() || clean.contains("..")) return null;
            File target = new File(projectDir, clean);
            String rootCanon = projectDir.getCanonicalPath() + File.separator;
            String targetCanon = target.getCanonicalPath();
            return targetCanon.startsWith(rootCanon) ? target : null;
        } catch (Exception e) {
            return null;
        }
    }

    @NonNull
    public static String computeFileSha256(@NonNull File file) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (FileInputStream fis = new FileInputStream(file)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = fis.read(buf)) > 0) md.update(buf, 0, n);
        }
        byte[] dig = md.digest();
        StringBuilder sb = new StringBuilder(dig.length * 2);
        for (byte b : dig) sb.append(String.format(Locale.US, "%02x", b & 0xff));
        return sb.toString();
    }

    @NonNull
    private static String readScriptBounded(@NonNull File f) {
        if (!f.isFile()) return "";
        long len = Math.min(f.length(), 128L * 1024L);
        byte[] buf = new byte[(int) Math.max(0L, len)];
        try (FileInputStream fis = new FileInputStream(f)) {
            int off = 0, n;
            while (off < buf.length && (n = fis.read(buf, off, buf.length - off)) > 0) off += n;
            return new String(buf, 0, off, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }
}
