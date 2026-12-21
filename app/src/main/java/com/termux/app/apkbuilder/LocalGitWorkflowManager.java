package com.termux.app.apkbuilder;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.termux.TermuxConstants;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Full Two-Way Native Git Workflow Manager for GitForge Studio.
 *
 * Complements GitHubIntegrationManager with local two-way Git operations:
 *  - Working tree status (`git status --porcelain=v1 -uall`) + ahead/behind tracking
 *  - Per-file unified visual diffs (including synthesized diffs for untracked files)
 *  - `git fetch --all --prune` and `git pull --rebase` (or merge) with PAT GIT_ASKPASS auth
 *  - Local & remote branch checkout + new branch creation
 *  - `git stash push [-u]`, `git stash pop`, `git stash apply`, and `git stash drop`
 */
public final class LocalGitWorkflowManager {

    private static final int MAX_DIFF_BYTES = 120 * 1024;
    private static final int DEFAULT_TIMEOUT_SEC = 90;
    private static final Pattern PAT_BRANCH_VALID = Pattern.compile("^[A-Za-z0-9._/+-]{1,120}$");
    private static final Pattern PAT_AHEAD_BEHIND = Pattern.compile("\\[(?:ahead\\s+(\\d+))?(?:,?\\s*behind\\s+(\\d+))?\\]");

    public static final class GitResult {
        public final int exitCode;
        public final String output;

        public GitResult(int exitCode, @NonNull String output) {
            this.exitCode = exitCode;
            this.output = output;
        }
    }

    public interface GitCommandExecutor {
        @NonNull
        GitResult run(@NonNull File workDir, @Nullable String token, @NonNull List<String> gitArgs, int timeoutSec) throws Exception;
    }

    private final Context mContext;
    private final ProjectManagerAndScaffolder mProjects;
    private final GitCommandExecutor mExecutor;

    public LocalGitWorkflowManager(@NonNull Context context, @NonNull ProjectManagerAndScaffolder projects) {
        this(context, projects, new DefaultTermuxGitExecutor(context));
    }

    public LocalGitWorkflowManager(@NonNull Context context, @NonNull ProjectManagerAndScaffolder projects,
                                   @NonNull GitCommandExecutor executor) {
        this.mContext = context.getApplicationContext();
        this.mProjects = projects;
        this.mExecutor = executor;
    }

    public static boolean isValidBranchName(@Nullable String raw) {
        if (raw == null) return false;
        String b = raw.trim();
        if (b.isEmpty() || b.startsWith("-") || b.startsWith("/") || b.endsWith("/")
                || b.endsWith(".") || b.contains("..") || b.contains("@{") || b.contains("//")) {
            return false;
        }
        return PAT_BRANCH_VALID.matcher(b).matches();
    }

    @NonNull
    public JSONObject getWorkspaceStatus(@NonNull File projectDir, @Nullable String configuredRemoteUrl) {
        JSONObject out = new JSONObject();
        try {
            if (!projectDir.isDirectory()) {
                return out.put("ok", false).put("error", "Project directory not found");
            }
            boolean isGitRepo = new File(projectDir, ".git").exists();
            out.put("ok", true);
            out.put("is_git_repo", isGitRepo);
            if (!isGitRepo) {
                out.put("current_branch", "");
                out.put("ahead", 0);
                out.put("behind", 0);
                out.put("remote_url", configuredRemoteUrl != null ? configuredRemoteUrl : "");
                out.put("local_branches", new JSONArray());
                out.put("remote_branches", new JSONArray());
                out.put("stashes", new JSONArray());
                out.put("changed_files", new JSONArray());
                out.put("dirty_count", 0);
                return out;
            }

            // 1. Branch + ahead/behind + changed files via porcelain status
            GitResult statusRes = mExecutor.run(projectDir, null,
                java.util.Arrays.asList("status", "--porcelain=v1", "-b", "-uall"), 20);
            String currentBranch = "";
            int ahead = 0;
            int behind = 0;
            JSONArray changedFiles = new JSONArray();

            if (statusRes.exitCode == 0) {
                String[] lines = statusRes.output.split("\\r?\\n");
                for (String rawLine : lines) {
                    if (rawLine.startsWith("## ")) {
                        String hdr = rawLine.substring(3).trim();
                        int dots = hdr.indexOf("...");
                        String brPart = dots >= 0 ? hdr.substring(0, dots) : hdr;
                        if (brPart.startsWith("No commits yet on ")) {
                            brPart = brPart.substring("No commits yet on ".length());
                        } else if (brPart.startsWith("Initial commit on ")) {
                            brPart = brPart.substring("Initial commit on ".length());
                        }
                        int sp = brPart.indexOf(' ');
                        currentBranch = (sp >= 0 ? brPart.substring(0, sp) : brPart).trim();
                        Matcher ab = PAT_AHEAD_BEHIND.matcher(hdr);
                        if (ab.find()) {
                            if (ab.group(1) != null) ahead = parseSafeInt(ab.group(1), 0);
                            if (ab.group(2) != null) behind = parseSafeInt(ab.group(2), 0);
                        }
                        continue;
                    }
                    if (rawLine.length() < 4) continue;
                    String xy = rawLine.substring(0, 2);
                    String pathPart = rawLine.substring(3).trim();
                    int arrow = pathPart.indexOf(" -> ");
                    if (arrow >= 0) pathPart = pathPart.substring(arrow + 4).trim();
                    if (pathPart.startsWith("\"") && pathPart.endsWith("\"") && pathPart.length() > 2) {
                        pathPart = pathPart.substring(1, pathPart.length() - 1);
                    }
                    if (pathPart.isEmpty() || ProjectManagerAndScaffolder.isBlockedSecret(pathPart)) continue;

                    char x = xy.charAt(0);
                    char y = xy.charAt(1);
                    String badge;
                    String label;
                    if ("??".equals(xy)) {
                        badge = "U";
                        label = "Untracked";
                    } else if (x == 'D' || y == 'D') {
                        badge = "D";
                        label = "Deleted";
                    } else if (x == 'A' || y == 'A') {
                        badge = "A";
                        label = "Added";
                    } else if (x == 'R' || y == 'R') {
                        badge = "R";
                        label = "Renamed";
                    } else if (x == 'U' || y == 'U' || "AA".equals(xy) || "DD".equals(xy)) {
                        badge = "C";
                        label = "Conflict";
                    } else {
                        badge = "M";
                        label = "Modified";
                    }
                    changedFiles.put(new JSONObject()
                        .put("path", pathPart)
                        .put("xy", xy)
                        .put("badge", badge)
                        .put("label", label)
                        .put("staged_in_git", x != ' ' && x != '?')
                        .put("unstaged_in_git", y != ' '));
                }
            }

            // 2. Remote origin URL
            String remoteUrl = "";
            GitResult remRes = mExecutor.run(projectDir, null,
                java.util.Arrays.asList("remote", "get-url", "origin"), 10);
            if (remRes.exitCode == 0) {
                remoteUrl = remRes.output.trim();
            }

            // 3. Local & remote branches
            JSONArray localBranches = new JSONArray();
            GitResult brRes = mExecutor.run(projectDir, null,
                java.util.Arrays.asList("branch", "--format=%(refname:short)"), 10);
            if (brRes.exitCode == 0) {
                for (String l : brRes.output.split("\\r?\\n")) {
                    String b = l.trim();
                    if (!b.isEmpty()) localBranches.put(b);
                }
            }

            JSONArray remoteBranches = new JSONArray();
            GitResult rbrRes = mExecutor.run(projectDir, null,
                java.util.Arrays.asList("branch", "-r", "--format=%(refname:short)"), 10);
            if (rbrRes.exitCode == 0) {
                for (String l : rbrRes.output.split("\\r?\\n")) {
                    String b = l.trim();
                    if (!b.isEmpty() && !b.endsWith("/HEAD")) remoteBranches.put(b);
                }
            }

            // 4. Stash list
            JSONArray stashes = new JSONArray();
            GitResult stRes = mExecutor.run(projectDir, null,
                java.util.Arrays.asList("stash", "list", "--format=%gd|%s"), 10);
            if (stRes.exitCode == 0) {
                for (String l : stRes.output.split("\\r?\\n")) {
                    String t = l.trim();
                    if (t.isEmpty()) continue;
                    int bar = t.indexOf('|');
                    String ref = bar > 0 ? t.substring(0, bar).trim() : "stash@{0}";
                    String msg = bar > 0 ? t.substring(bar + 1).trim() : t;
                    stashes.put(new JSONObject().put("ref", ref).put("message", msg));
                }
            }

            out.put("current_branch", currentBranch);
            out.put("ahead", ahead);
            out.put("behind", behind);
            out.put("remote_url", remoteUrl);
            out.put("local_branches", localBranches);
            out.put("remote_branches", remoteBranches);
            out.put("stashes", stashes);
            out.put("changed_files", changedFiles);
            out.put("dirty_count", changedFiles.length());
        } catch (Exception e) {
            try {
                out.put("ok", false).put("error", e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    @NonNull
    public JSONObject getFileDiff(@NonNull File projectDir, @NonNull String relPath) {
        JSONObject out = new JSONObject();
        try {
            String clean = relPath.trim().replace('\\', '/').replaceAll("^/+", "");
            if (clean.isEmpty() || clean.contains("..")) {
                return out.put("ok", false).put("error", "Invalid relative file path");
            }
            if (ProjectManagerAndScaffolder.isBlockedSecret(clean)) {
                return out.put("ok", false).put("error", "Blocked secret file cannot be previewed in diff");
            }

            File target = mProjects.resolveSafeProjectFile(projectDir, clean);
            String diffText = "";
            boolean isUntracked = false;

            if (new File(projectDir, ".git").exists()) {
                GitResult r = mExecutor.run(projectDir, null,
                    java.util.Arrays.asList("diff", "--no-color", "HEAD", "--", clean), 20);
                if (r.exitCode == 0 && !r.output.trim().isEmpty()) {
                    diffText = r.output;
                } else {
                    GitResult r2 = mExecutor.run(projectDir, null,
                        java.util.Arrays.asList("diff", "--no-color", "--", clean), 20);
                    if (r2.exitCode == 0 && !r2.output.trim().isEmpty()) {
                        diffText = r2.output;
                    }
                }
            }

            // Synthesize unified diff for untracked / brand-new files so users can still review every added line
            if (diffText.trim().isEmpty() && target.isFile()) {
                isUntracked = true;
                String content = BuildRequirementDetector.readFileQuietly(target);
                String[] lines = content.split("\\r?\\n", -1);
                StringBuilder sb = new StringBuilder();
                sb.append("--- /dev/null\n+++ b/").append(clean).append("\n");
                sb.append("@@ -0,0 +1,").append(lines.length).append(" @@\n");
                for (String ln : lines) {
                    if (sb.length() > MAX_DIFF_BYTES) {
                        sb.append("\n... (diff truncated at 120 KB)\n");
                        break;
                    }
                    sb.append('+').append(ln).append('\n');
                }
                diffText = sb.toString();
            }

            if (diffText.length() > MAX_DIFF_BYTES) {
                diffText = diffText.substring(0, MAX_DIFF_BYTES) + "\n... (diff truncated at 120 KB)\n";
            }

            int additions = 0;
            int deletions = 0;
            for (String ln : diffText.split("\\r?\\n")) {
                if (ln.startsWith("+") && !ln.startsWith("+++")) additions++;
                else if (ln.startsWith("-") && !ln.startsWith("---")) deletions++;
            }

            out.put("ok", true)
                .put("path", clean)
                .put("untracked", isUntracked)
                .put("additions", additions)
                .put("deletions", deletions)
                .put("diff", diffText);
        } catch (Exception e) {
            try {
                out.put("ok", false).put("error", e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    @NonNull
    public JSONObject fetchRemote(@NonNull File projectDir, @Nullable String token,
                                  @Nullable String configuredRemoteUrl) {
        JSONObject out = new JSONObject();
        try {
            ensureGitRepoAndOrigin(projectDir, configuredRemoteUrl, "main");
            GitResult r = mExecutor.run(projectDir, token,
                java.util.Arrays.asList("fetch", "--all", "--prune"), DEFAULT_TIMEOUT_SEC);
            String cleanOut = GitHubIntegrationManager.redactToken(r.output, token);
            if (r.exitCode != 0) {
                return out.put("ok", false).put("error", "git fetch failed: " + cleanOut.trim());
            }
            out.put("ok", true)
                .put("message", "Fetched latest remote refs from origin.")
                .put("output", cleanOut.trim())
                .put("status", getWorkspaceStatus(projectDir, configuredRemoteUrl));
        } catch (Exception e) {
            try {
                out.put("ok", false).put("error", GitHubIntegrationManager.redactToken(
                    e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName(), token));
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    @NonNull
    public JSONObject pullFromRemote(@NonNull File projectDir, @Nullable String token,
                                     @Nullable String configuredRemoteUrl, @Nullable String branch,
                                     boolean rebase) {
        JSONObject out = new JSONObject();
        try {
            String targetBranch = (branch != null && isValidBranchName(branch)) ? branch.trim() : "";
            ensureGitRepoAndOrigin(projectDir, configuredRemoteUrl, targetBranch.isEmpty() ? "main" : targetBranch);

            List<String> args = new ArrayList<>();
            args.add("pull");
            if (rebase) {
                args.add("--rebase");
                args.add("--autostash");
            }
            args.add("origin");
            if (!targetBranch.isEmpty()) {
                args.add(targetBranch);
            }

            GitResult r = mExecutor.run(projectDir, token, args, DEFAULT_TIMEOUT_SEC);
            String cleanOut = GitHubIntegrationManager.redactToken(r.output, token);
            if (r.exitCode != 0) {
                boolean hasConflict = cleanOut.toLowerCase(Locale.US).contains("conflict");
                return out.put("ok", false)
                    .put("has_conflict", hasConflict)
                    .put("error", "git pull" + (rebase ? " --rebase" : "") + " failed: " + cleanOut.trim());
            }
            out.put("ok", true)
                .put("rebased", rebase)
                .put("message", "Pulled latest changes" + (targetBranch.isEmpty() ? "" : (" from origin/" + targetBranch)) + ".")
                .put("output", cleanOut.trim())
                .put("status", getWorkspaceStatus(projectDir, configuredRemoteUrl));
        } catch (Exception e) {
            try {
                out.put("ok", false).put("error", GitHubIntegrationManager.redactToken(
                    e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName(), token));
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    @NonNull
    public JSONObject checkoutOrCreateBranch(@NonNull File projectDir, @Nullable String configuredRemoteUrl,
                                             @NonNull String branchName, boolean createNew) {
        JSONObject out = new JSONObject();
        try {
            if (!isValidBranchName(branchName)) {
                return out.put("ok", false).put("error", "Invalid branch name: " + branchName);
            }
            String cleanBranch = branchName.trim();
            ensureGitRepoAndOrigin(projectDir, configuredRemoteUrl, cleanBranch);

            List<String> args = new ArrayList<>();
            args.add("checkout");
            if (createNew) {
                args.add("-b");
            }
            args.add(cleanBranch);

            GitResult r = mExecutor.run(projectDir, null, args, 30);
            if (r.exitCode != 0 && !createNew) {
                GitResult track = mExecutor.run(projectDir, null,
                    java.util.Arrays.asList("checkout", "-b", cleanBranch, "--track", "origin/" + cleanBranch), 30);
                if (track.exitCode == 0) {
                    r = track;
                }
            }
            if (r.exitCode != 0) {
                return out.put("ok", false).put("error", "git checkout failed: " + r.output.trim());
            }
            out.put("ok", true)
                .put("branch", cleanBranch)
                .put("created", createNew)
                .put("message", (createNew ? "Created & switched to branch " : "Switched to branch ") + cleanBranch)
                .put("output", r.output.trim())
                .put("status", getWorkspaceStatus(projectDir, configuredRemoteUrl));
        } catch (Exception e) {
            try {
                out.put("ok", false).put("error", e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    @NonNull
    public JSONObject runStashAction(@NonNull File projectDir, @Nullable String configuredRemoteUrl,
                                     @NonNull String action, @Nullable String message,
                                     boolean includeUntracked, @Nullable String stashRef) {
        JSONObject out = new JSONObject();
        try {
            if (!new File(projectDir, ".git").exists()) {
                return out.put("ok", false).put("error", "Project is not a Git repository yet. Pull or Sync first.");
            }
            String act = action.trim().toLowerCase(Locale.US);
            List<String> args = new ArrayList<>();
            args.add("stash");
            if ("push".equals(act) || "save".equals(act)) {
                args.add("push");
                if (includeUntracked) args.add("-u");
                String msg = (message != null && !message.trim().isEmpty())
                    ? message.trim() : "GitForge Studio quick stash";
                args.add("-m");
                args.add(msg);
            } else if ("pop".equals(act) || "apply".equals(act) || "drop".equals(act)) {
                args.add(act);
                if (stashRef != null && stashRef.trim().matches("^stash@\\{\\d+\\}$")) {
                    args.add(stashRef.trim());
                }
            } else {
                return out.put("ok", false).put("error", "Unsupported stash action: " + action);
            }

            GitResult r = mExecutor.run(projectDir, null, args, 30);
            if (r.exitCode != 0) {
                return out.put("ok", false).put("error", "git stash " + act + " failed: " + r.output.trim());
            }
            out.put("ok", true)
                .put("action", act)
                .put("message", r.output.trim().isEmpty() ? ("git stash " + act + " completed.") : r.output.trim())
                .put("output", r.output.trim())
                .put("status", getWorkspaceStatus(projectDir, configuredRemoteUrl));
        } catch (Exception e) {
            try {
                out.put("ok", false).put("error", e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    private void ensureGitRepoAndOrigin(@NonNull File projectDir, @Nullable String remoteUrl,
                                        @NonNull String defaultBranch) throws Exception {
        if (!new File(projectDir, ".git").exists()) {
            GitResult initRes = mExecutor.run(projectDir, null,
                java.util.Arrays.asList("init", "-b", defaultBranch), 20);
            if (initRes.exitCode != 0) {
                mExecutor.run(projectDir, null, Collections.singletonList("init"), 20);
            }
        }
        if (remoteUrl != null && !remoteUrl.trim().isEmpty()) {
            String cleanUrl = remoteUrl.trim();
            GitResult existing = mExecutor.run(projectDir, null,
                java.util.Arrays.asList("remote", "get-url", "origin"), 10);
            if (existing.exitCode != 0) {
                mExecutor.run(projectDir, null,
                    java.util.Arrays.asList("remote", "add", "origin", cleanUrl), 10);
            } else if (!cleanUrl.equals(existing.output.trim())) {
                mExecutor.run(projectDir, null,
                    java.util.Arrays.asList("remote", "set-url", "origin", cleanUrl), 10);
            }
        }
    }

    private static int parseSafeInt(@NonNull String s, int fallback) {
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    public static final class DefaultTermuxGitExecutor implements GitCommandExecutor {
        private final Context mCtx;

        public DefaultTermuxGitExecutor(@NonNull Context ctx) {
            this.mCtx = ctx.getApplicationContext();
        }

        @NonNull
        @Override
        public GitResult run(@NonNull File workDir, @Nullable String token,
                             @NonNull List<String> gitArgs, int timeoutSec) throws Exception {
            File gitBin = resolveGitBinary();
            if (gitBin == null) {
                throw new IOException("git binary not found. Install git in Termux (`pkg install git`).");
            }
            File askPass = null;
            try {
                List<String> cmd = new ArrayList<>(gitArgs.size() + 3);
                cmd.add(gitBin.getAbsolutePath());
                cmd.add("-c");
                cmd.add("safe.directory=*");
                cmd.addAll(gitArgs);

                ProcessBuilder pb = new ProcessBuilder(cmd);
                pb.directory(workDir);
                pb.redirectErrorStream(true);
                Map<String, String> env = pb.environment();
                String prefix = TermuxConstants.TERMUX_PREFIX_DIR_PATH;
                env.put("PREFIX", prefix);
                env.put("HOME", TermuxConstants.TERMUX_HOME_DIR_PATH);
                env.put("TMPDIR", prefix + "/tmp");
                env.put("PATH", prefix + "/bin:" + System.getenv("PATH"));
                env.put("LD_LIBRARY_PATH", prefix + "/lib");
                env.put("GIT_TERMINAL_PROMPT", "0");

                if (token != null && !token.isEmpty()) {
                    askPass = new File(mCtx.getCacheDir(), "gf_git_askpass_" + UUID.randomUUID().toString().substring(0, 8) + ".sh");
                    File shBin = new File(prefix, "bin/sh");
                    String shebang = shBin.isFile() ? ("#!" + shBin.getAbsolutePath()) : "#!/bin/sh";
                    ProjectManagerAndScaffolder.writeText(askPass,
                        shebang + "\n"
                        + "case \"$1\" in\n"
                        + "  *Username*|*username*) echo 'x-access-token' ;;\n"
                        + "  *) echo \"$GH_ASKPASS_TOKEN\" ;;\n"
                        + "esac\n");
                    //noinspection ResultOfMethodCallIgnored
                    askPass.setExecutable(true, true);
                    env.put("GIT_ASKPASS", askPass.getAbsolutePath());
                    env.put("GH_ASKPASS_TOKEN", token);
                }

                Process p = pb.start();
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                Thread reader = new Thread(() -> {
                    try (InputStream is = p.getInputStream()) {
                        byte[] buf = new byte[8192];
                        int n;
                        while ((n = is.read(buf)) > 0) {
                            if (baos.size() < MAX_DIFF_BYTES + 16384) baos.write(buf, 0, n);
                        }
                    } catch (Exception ignored) {
                    }
                });
                reader.start();
                boolean finished = p.waitFor(Math.max(5, timeoutSec), TimeUnit.SECONDS);
                if (!finished) {
                    p.destroyForcibly();
                    reader.join(1000L);
                    return new GitResult(-1, "git timed out after " + timeoutSec + "s");
                }
                reader.join(1500L);
                return new GitResult(p.exitValue(), new String(baos.toByteArray(), StandardCharsets.UTF_8));
            } finally {
                if (askPass != null && askPass.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    askPass.delete();
                }
            }
        }

        @Nullable
        private static File resolveGitBinary() {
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
    }
}
