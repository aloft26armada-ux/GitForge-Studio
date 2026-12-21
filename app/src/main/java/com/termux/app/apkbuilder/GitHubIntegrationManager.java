package com.termux.app.apkbuilder;

import android.content.Context;
import android.os.Build;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import com.termux.shared.termux.TermuxConstants;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Complete server-side GitHub Integration Manager for Hybrid Android APK Builder.
 *
 * Security & Compliance:
 *  - Encrypts GitHub Personal Access Tokens at rest with AES-256-GCM (AndroidKeyStore
 *    with private 0600 fallback key for non-KeyStore JVM test environments).
 *  - Never exposes raw tokens in API responses, logs, or error messages.
 *  - Enforces strict per-owner (owner_id) multi-user isolation for all configs and jobs.
 *  - Performs all GitHub REST & Git Database API calls strictly server-side.
 *  - Enforces GitHub's official size limits (100 MiB per file, 50 MiB warning, 2 GiB per push)
 *    with ZERO artificial file-count cap, streaming Base64 blobs and chaining 400-entry Git trees.
 */
public final class GitHubIntegrationManager {

    public static final String GITHUB_API_BASE = "https://api.github.com";
    public static final String GITHUB_API_VERSION = "2022-11-28";
    public static final String DEFAULT_COMMIT_MESSAGE = "Update project files from GitForge Studio";

    /** Official GitHub limits: 50 MiB advisory warning, 100 MiB single-file limit, 2 GiB push limit. */
    public static final long GITHUB_FILE_WARN_BYTES = 50L * 1024L * 1024L;
    public static final long GITHUB_MAX_FILE_BYTES = 100L * 1024L * 1024L;
    public static final long GITHUB_MAX_PUSH_BYTES = 2L * 1024L * 1024L * 1024L;
    private static final int TREE_BATCH_SIZE = 400;
    private static final long TREE_BATCH_MAX_INLINE_BYTES = 5L * 1024L * 1024L;
    private static final long INLINE_UTF8_MAX_BYTES = 256L * 1024L;
    private static final int PARALLEL_BLOB_WORKERS = 6;

    private static final String ANDROID_KEYSTORE_PROVIDER = "AndroidKeyStore";
    private static final String KEYSTORE_ALIAS = "hybrid_apk_builder_github_pat_v1";
    private static final Pattern GH_URL_PATTERN = Pattern.compile(
        "^(?:(?:https?|ssh|git)://(?:[^@/\\s]+@)?|(?:git@))?(?:www\\.)?github\\.com[:/]([A-Za-z0-9_.-]+)/([A-Za-z0-9_.-]+?)(?:\\.git)?(?:/.*)?$",
        Pattern.CASE_INSENSITIVE
    );
    private static final Pattern GH_SHORTHAND_PATTERN = Pattern.compile(
        "^([A-Za-z0-9_.-]{1,100})/([A-Za-z0-9_.-]{1,100})$"
    );

    public static final class HttpResponse {
        public final int statusCode;
        public final String body;
        public final Map<String, String> headers;

        public HttpResponse(int statusCode, @NonNull String body, @NonNull Map<String, String> headers) {
            this.statusCode = statusCode;
            this.body = body;
            this.headers = headers;
        }

        @Nullable
        public String header(@NonNull String name) {
            return headers.get(name.toLowerCase(Locale.US));
        }
    }

    public interface GitHubHttpClient {
        @NonNull
        HttpResponse request(@NonNull String method, @NonNull String apiPath,
                             @NonNull String token, @Nullable String jsonBody) throws IOException;

        @NonNull
        HttpResponse uploadFileBlob(@NonNull String owner, @NonNull String repo,
                                    @NonNull String token, @NonNull File file) throws IOException;
    }

    public static final class GitHubApiException extends Exception {
        public final int httpStatus;
        public final String errorCode;

        public GitHubApiException(int httpStatus, @NonNull String errorCode, @NonNull String message) {
            super(message);
            this.httpStatus = httpStatus;
            this.errorCode = errorCode;
        }
    }

    public static final class NativeGitPushRequest {
        public final String jobId;
        public final String ownerId;
        public final String repoOwner;
        public final String repoName;
        public final String branch;
        public final boolean createBranchIfMissing;
        public final String commitMessage;
        public final String authorName;
        public final String authorEmail;
        public final String token;
        public final LinkedHashMap<String, File> stagedFiles;
        public final long totalBytes;
        public final JSONArray warnings;

        public NativeGitPushRequest(@NonNull String jobId, @NonNull String ownerId,
                                    @NonNull String repoOwner, @NonNull String repoName,
                                    @NonNull String branch, boolean createBranchIfMissing,
                                    @NonNull String commitMessage, @NonNull String authorName,
                                    @NonNull String authorEmail, @NonNull String token,
                                    @NonNull LinkedHashMap<String, File> stagedFiles,
                                    long totalBytes, @NonNull JSONArray warnings) {
            this.jobId = jobId;
            this.ownerId = ownerId;
            this.repoOwner = repoOwner;
            this.repoName = repoName;
            this.branch = branch;
            this.createBranchIfMissing = createBranchIfMissing;
            this.commitMessage = commitMessage;
            this.authorName = authorName;
            this.authorEmail = authorEmail;
            this.token = token;
            this.stagedFiles = stagedFiles;
            this.totalBytes = totalBytes;
            this.warnings = warnings;
        }
    }

    public interface PushProgressCallback {
        void onProgress(@NonNull String phase, int filesDone, int filesTotal,
                        long bytesDone, long bytesTotal, int progress, @NonNull String message);
    }

    public interface NativeGitPushRunner {
        boolean isAvailable();

        @Nullable
        JSONObject pushPackfile(@NonNull NativeGitPushRequest req,
                                @NonNull PushProgressCallback progress) throws Exception;
    }

    private final Context mContext;
    private final ApkBuilderDatabaseHelper mDb;
    private final ProjectManagerAndScaffolder mProjects;
    private final File mPrivateKeyDir;
    private final GitHubHttpClient mHttp;
    @Nullable
    private final NativeGitPushRunner mNativeGitRunner;
    private final ExecutorService mPushExecutor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "ApkBuilder-GitHubPush");
        t.setDaemon(false);
        return t;
    });
    private final ConcurrentHashMap<String, JSONObject> mPushJobs = new ConcurrentHashMap<>();

    public GitHubIntegrationManager(@NonNull Context context) {
        this(context,
            ApkBuilderDatabaseHelper.getInstance(context),
            new ProjectManagerAndScaffolder(context),
            new File(context.getFilesDir(), "apkbuilder_private_keys"),
            new DefaultGitHubHttpClient(),
            new DefaultNativeTermuxGitRunner(context));
    }

    public GitHubIntegrationManager(@NonNull Context context,
                                    @NonNull ApkBuilderDatabaseHelper db,
                                    @NonNull ProjectManagerAndScaffolder projects,
                                    @NonNull File privateKeyDir,
                                    @NonNull GitHubHttpClient httpClient) {
        this(context, db, projects, privateKeyDir, httpClient, null);
    }

    public GitHubIntegrationManager(@NonNull Context context,
                                    @NonNull ApkBuilderDatabaseHelper db,
                                    @NonNull ProjectManagerAndScaffolder projects,
                                    @NonNull File privateKeyDir,
                                    @NonNull GitHubHttpClient httpClient,
                                    @Nullable NativeGitPushRunner nativeGitRunner) {
        this.mContext = context.getApplicationContext();
        this.mDb = db;
        this.mProjects = projects;
        this.mPrivateKeyDir = privateKeyDir;
        this.mHttp = httpClient;
        this.mNativeGitRunner = nativeGitRunner;
        if (!mPrivateKeyDir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            mPrivateKeyDir.mkdirs();
        }
    }

    @NonNull
    public JSONObject getPublicConfig(@NonNull String ownerId) {
        String cleanOwner = normalizeOwnerId(ownerId);
        JSONObject raw = mDb.getGithubConfigRaw(cleanOwner);
        JSONObject out = new JSONObject();
        try {
            out.put("ok", true);
            boolean hasToken = raw != null && !raw.optString("token_encrypted", "").isEmpty();
            boolean connected = raw != null && raw.optBoolean("connected", false) && hasToken;
            String repoOwner = raw != null ? raw.optString("repo_owner", "") : "";
            String repoName = raw != null ? raw.optString("repo_name", "") : "";
            String repoUrl = raw != null ? raw.optString("repo_url", "") : "";
            if (repoUrl.isEmpty() && !repoOwner.isEmpty() && !repoName.isEmpty()) {
                repoUrl = "https://github.com/" + repoOwner + "/" + repoName;
            }

            JSONObject cfg = new JSONObject();
            cfg.put("owner_id", cleanOwner);
            cfg.put("connected", connected);
            cfg.put("has_token", hasToken);
            cfg.put("token_masked", hasToken ? raw.optString("token_masked", "••••••••") : "");
            cfg.put("github_username", raw != null ? raw.optString("github_username", "") : "");
            cfg.put("repo_owner", repoOwner);
            cfg.put("repo_name", repoName);
            cfg.put("repo_url", repoUrl);
            cfg.put("branch", raw != null && !raw.optString("branch", "").isEmpty() ? raw.optString("branch") : "main");
            cfg.put("default_commit_message", raw != null && !raw.optString("default_commit_message", "").isEmpty()
                ? raw.optString("default_commit_message") : DEFAULT_COMMIT_MESSAGE);
            cfg.put("author_name", raw != null ? raw.optString("author_name", "") : "");
            cfg.put("author_email", raw != null ? raw.optString("author_email", "") : "");
            cfg.put("last_tested_at", raw != null ? raw.optLong("last_tested_at", 0L) : 0L);
            cfg.put("last_test_status", raw != null ? raw.optString("last_test_status", "") : "");
            cfg.put("updated_at", raw != null ? raw.optLong("updated_at", 0L) : 0L);

            JSONObject limits = new JSONObject();
            limits.put("file_warn_bytes", GITHUB_FILE_WARN_BYTES);
            limits.put("max_file_bytes", GITHUB_MAX_FILE_BYTES);
            limits.put("max_push_bytes", GITHUB_MAX_PUSH_BYTES);
            limits.put("max_files", JSONObject.NULL);

            out.put("config", cfg);
            out.put("limits", limits);
        } catch (Exception ignored) {
        }
        return out;
    }

    @NonNull
    public JSONObject saveConfig(@NonNull String ownerId, @NonNull JSONObject body) throws Exception {
        String cleanOwner = normalizeOwnerId(ownerId);
        JSONObject existing = mDb.getGithubConfigRaw(cleanOwner);

        String repoOwner = body.optString("repo_owner", existing != null ? existing.optString("repo_owner", "") : "").trim();
        String repoName = body.optString("repo_name", existing != null ? existing.optString("repo_name", "") : "").trim();
        String repoUrl = body.optString("repo_url", existing != null ? existing.optString("repo_url", "") : "").trim();

        if (!repoUrl.isEmpty()) {
            String[] parsed = parseRepoFromUrl(repoUrl);
            if (parsed != null) {
                if (repoOwner.isEmpty()) repoOwner = parsed[0];
                if (repoName.isEmpty()) repoName = parsed[1];
            }
        }
        if (!repoOwner.isEmpty() && !repoOwner.matches("^[A-Za-z0-9_.-]{1,100}$")) {
            throw new IllegalArgumentException("Invalid repository owner / organization name.");
        }
        if (!repoName.isEmpty() && !repoName.matches("^[A-Za-z0-9_.-]{1,100}$")) {
            throw new IllegalArgumentException("Invalid repository name.");
        }
        if (!repoOwner.isEmpty() && !repoName.isEmpty()) {
            repoUrl = "https://github.com/" + repoOwner + "/" + repoName;
        }

        String branch = body.optString("branch", existing != null ? existing.optString("branch", "main") : "main").trim();
        if (branch.isEmpty()) branch = "main";
        if (branch.contains("..") || branch.contains(" ") || branch.startsWith("/") || branch.endsWith("/")) {
            throw new IllegalArgumentException("Invalid branch name: " + branch);
        }

        String username = body.optString("github_username", existing != null ? existing.optString("github_username", "") : "").trim();
        String defaultMsg = body.optString("default_commit_message",
            existing != null ? existing.optString("default_commit_message", DEFAULT_COMMIT_MESSAGE) : DEFAULT_COMMIT_MESSAGE).trim();
        if (defaultMsg.isEmpty()) defaultMsg = DEFAULT_COMMIT_MESSAGE;
        String authorName = body.optString("author_name", existing != null ? existing.optString("author_name", "") : "").trim();
        String authorEmail = body.optString("author_email", existing != null ? existing.optString("author_email", "") : "").trim();
        if (!authorEmail.isEmpty() && (!authorEmail.contains("@") || authorEmail.contains(" "))) {
            throw new IllegalArgumentException("Invalid commit author email address.");
        }

        String tokenEncrypted = existing != null ? existing.optString("token_encrypted", "") : "";
        String tokenIv = existing != null ? existing.optString("token_iv", "") : "";
        String tokenMasked = existing != null ? existing.optString("token_masked", "") : "";
        boolean connected = existing != null && existing.optBoolean("connected", false);

        String newToken = body.optString("access_token", "").trim();
        if (!newToken.isEmpty()) {
            if (newToken.length() < 10) {
                throw new IllegalArgumentException("GitHub Personal Access Token appears too short.");
            }
            String[] enc = encryptToken(newToken);
            tokenEncrypted = enc[0];
            tokenIv = enc[1];
            tokenMasked = maskToken(newToken);
            connected = true;
        } else if (tokenEncrypted.isEmpty()) {
            connected = false;
        }

        JSONObject rec = new JSONObject();
        rec.put("owner_id", cleanOwner);
        rec.put("connected", connected);
        rec.put("github_username", username);
        rec.put("token_encrypted", tokenEncrypted);
        rec.put("token_iv", tokenIv);
        rec.put("token_masked", tokenMasked);
        rec.put("repo_owner", repoOwner);
        rec.put("repo_name", repoName);
        rec.put("repo_url", repoUrl);
        rec.put("branch", branch);
        rec.put("default_commit_message", defaultMsg);
        rec.put("author_name", authorName);
        rec.put("author_email", authorEmail);
        rec.put("last_tested_at", existing != null ? existing.optLong("last_tested_at", 0L) : 0L);
        rec.put("last_test_status", existing != null ? existing.optString("last_test_status", "") : "");
        rec.put("updated_at", System.currentTimeMillis());

        mDb.upsertGithubConfig(rec);

        // If a token exists and either username or repo_owner/repo_name is blank (or auto_detect requested),
        // immediately run server-side auto-detection so config, repos, and push stay synchronized.
        boolean shouldAutoDetect = body.optBoolean("auto_detect", true)
            && !tokenEncrypted.isEmpty()
            && (username.isEmpty() || repoOwner.isEmpty() || repoName.isEmpty());
        if (shouldAutoDetect) {
            try {
                String pid = body.optString("project_id", "").trim();
                JSONObject sync = syncWorkspace(cleanOwner, new JSONObject()
                    .put("project_id", pid)
                    .put("auto_detect", true)
                    .put("force_detect_repo", repoOwner.isEmpty() || repoName.isEmpty()));
                return sync;
            } catch (Exception ignored) {
            }
        }
        return getPublicConfig(cleanOwner);
    }

    /**
     * Unified, synchronized GitHub workspace operation:
     *  1. Optionally persists any updated config fields (token, repo, branch, commit defaults).
     *  2. Auto-detects GitHub username, author info, repository owner, repository name, and branch from:
     *       (a) Local project .git/config & .git/HEAD
     *       (b) Project configuration.git_url metadata
     *       (c) Authenticated GitHub /user & /user/repos (exact/normalized project match, single-repo PAT, or latest repo)
     *  3. Persists synchronized values into GITHUB_CONFIG so Integration, Repository Management, and Commit & Push
     *     always share ONE live source of truth.
     *  4. Returns config, detection metadata, accessible repositories, active repo details, branches, latest commit,
     *     and recent commit history in a single response.
     */
    @NonNull
    public JSONObject syncWorkspace(@NonNull String ownerId, @Nullable JSONObject body) throws Exception {
        String cleanOwner = normalizeOwnerId(ownerId);
        JSONObject req = body != null ? body : new JSONObject();

        // Optional explicit config save first (without recursive sync)
        if (req.optBoolean("save", false)) {
            JSONObject saveCopy = new JSONObject(req.toString());
            saveCopy.put("auto_detect", false);
            saveConfig(cleanOwner, saveCopy);
        }

        JSONObject existing = mDb.getGithubConfigRaw(cleanOwner);
        String projectId = req.optString("project_id", "").trim();
        boolean forceDetectRepo = req.optBoolean("force_detect_repo", false);
        boolean autoDetect = req.optBoolean("auto_detect", true);

        String rawToken = req.optString("access_token", "").trim();
        boolean usingOverrideToken = !rawToken.isEmpty();
        if (rawToken.isEmpty()) {
            rawToken = loadDecryptedToken(cleanOwner);
        }

        String curUsername = existing != null ? existing.optString("github_username", "").trim() : "";
        String curOwner = existing != null ? existing.optString("repo_owner", "").trim() : "";
        String curName = existing != null ? existing.optString("repo_name", "").trim() : "";
        String curUrl = existing != null ? existing.optString("repo_url", "").trim() : "";
        String curBranch = existing != null && !existing.optString("branch", "").trim().isEmpty()
            ? existing.optString("branch", "main").trim() : "main";
        String curAuthorName = existing != null ? existing.optString("author_name", "").trim() : "";
        String curAuthorEmail = existing != null ? existing.optString("author_email", "").trim() : "";

        // Apply explicit non-empty overrides from request (e.g. repo selection or branch switch)
        if (!req.optString("repo_owner", "").trim().isEmpty()) curOwner = req.optString("repo_owner").trim();
        if (!req.optString("repo_name", "").trim().isEmpty()) curName = req.optString("repo_name").trim();
        if (!req.optString("repo_url", "").trim().isEmpty()) {
            String[] pUrl = parseRepoFromUrl(req.optString("repo_url").trim());
            if (pUrl != null) {
                curOwner = pUrl[0];
                curName = pUrl[1];
                curUrl = "https://github.com/" + curOwner + "/" + curName;
            }
        }
        if (!req.optString("branch", "").trim().isEmpty()) curBranch = req.optString("branch").trim();

        JSONObject detected = new JSONObject();
        detected.put("auto_filled", false);
        detected.put("source", "");
        detected.put("project_id", projectId);

        boolean configMutated = false;

        // Step A: Local project auto-detection (.git/config + .git/HEAD + project configuration.git_url)
        JSONObject activeProject = !projectId.isEmpty() ? mDb.getProject(projectId, cleanOwner) : null;
        if (activeProject == null) {
            List<JSONObject> projs = mDb.listProjects(cleanOwner);
            if (!projs.isEmpty()) {
                activeProject = projs.get(0);
                projectId = activeProject.optString("id", "");
                detected.put("project_id", projectId);
            }
        }

        if (autoDetect && activeProject != null && (forceDetectRepo || curOwner.isEmpty() || curName.isEmpty())) {
            JSONObject localDet = detectGitHubRepoFromProject(activeProject);
            if (localDet != null) {
                String dOwner = localDet.optString("repo_owner", "");
                String dName = localDet.optString("repo_name", "");
                String dBranch = localDet.optString("branch", "");
                if (!dOwner.isEmpty() && !dName.isEmpty()) {
                    curOwner = dOwner;
                    curName = dName;
                    curUrl = "https://github.com/" + curOwner + "/" + curName;
                    if (!dBranch.isEmpty()) curBranch = dBranch;
                    detected.put("auto_filled", true);
                    detected.put("source", localDet.optString("source", "git_config"));
                    detected.put("repo_owner", curOwner);
                    detected.put("repo_name", curName);
                    detected.put("branch", curBranch);
                    configMutated = true;
                }
            }
        }

        JSONArray repos = new JSONArray();
        JSONObject repoDetailsObj = null;
        JSONArray branches = new JSONArray();
        JSONObject latestCommit = null;
        JSONArray commits = new JSONArray();
        String syncWarning = "";

        // Step B: Live GitHub API auto-detection & synchronization when a token is available
        if (!rawToken.isEmpty()) {
            try {
                // B1: Authenticate user & auto-fill username / author info
                HttpResponse userResp = mHttp.request("GET", "/user", rawToken, null);
                if (userResp.statusCode >= 200 && userResp.statusCode < 300) {
                    JSONObject uJson = parseJsonObjectSafe(userResp.body);
                    String login = uJson.optString("login", "").trim();
                    String uName = uJson.optString("name", "").trim();
                    String uEmail = uJson.optString("email", "").trim();
                    if (!login.isEmpty() && !login.equals(curUsername)) {
                        curUsername = login;
                        configMutated = true;
                    }
                    if (curAuthorName.isEmpty() && !uName.isEmpty()) {
                        curAuthorName = uName;
                        configMutated = true;
                    } else if (curAuthorName.isEmpty() && !login.isEmpty()) {
                        curAuthorName = login;
                        configMutated = true;
                    }
                    if (curAuthorEmail.isEmpty() && !uEmail.isEmpty()) {
                        curAuthorEmail = uEmail;
                        configMutated = true;
                    }
                } else {
                    GitHubApiException ex = mapApiError(userResp, "authentication", rawToken);
                    syncWarning = ex.getMessage();
                }

                // B2: Fetch accessible repositories
                if (syncWarning.isEmpty()) {
                    JSONObject reposRes = listRepositoriesWithToken(rawToken, "");
                    repos = reposRes.optJSONArray("repositories");
                    if (repos == null) repos = new JSONArray();

                    // B3: Auto-detect repository owner & name from GitHub repos if still blank or forced
                    if (autoDetect && (forceDetectRepo || curOwner.isEmpty() || curName.isEmpty())
                            && !detected.optBoolean("auto_filled", false)) {
                        JSONObject matched = matchProjectToGithubRepos(activeProject, repos, curUsername);
                        if (matched != null) {
                            curOwner = matched.optString("owner", curOwner);
                            curName = matched.optString("name", curName);
                            curUrl = matched.optString("html_url", "https://github.com/" + curOwner + "/" + curName);
                            String defBr = matched.optString("default_branch", "");
                            if (!defBr.isEmpty()) curBranch = defBr;
                            detected.put("auto_filled", true);
                            detected.put("source", matched.optString("_match_source", "github_repo"));
                            detected.put("repo_owner", curOwner);
                            detected.put("repo_name", curName);
                            detected.put("branch", curBranch);
                            configMutated = true;
                        } else if (curOwner.isEmpty() && !curUsername.isEmpty()) {
                            curOwner = curUsername;
                            detected.put("auto_filled", true);
                            detected.put("source", "github_user");
                            detected.put("repo_owner", curOwner);
                            configMutated = true;
                        }
                    }

                    // Persist synchronized values if anything was auto-detected or updated
                    if (!usingOverrideToken && existing != null && (configMutated || req.optBoolean("save", false))) {
                        existing.put("owner_id", cleanOwner);
                        existing.put("connected", true);
                        existing.put("github_username", curUsername);
                        existing.put("repo_owner", curOwner);
                        existing.put("repo_name", curName);
                        existing.put("repo_url", (!curOwner.isEmpty() && !curName.isEmpty())
                            ? ("https://github.com/" + curOwner + "/" + curName) : curUrl);
                        existing.put("branch", curBranch);
                        existing.put("author_name", curAuthorName);
                        existing.put("author_email", curAuthorEmail);
                        existing.put("updated_at", System.currentTimeMillis());
                        mDb.upsertGithubConfig(existing);
                    }

                    // B4: Fetch active repository details, branches, latest commit & recent commit history
                    if (!curOwner.isEmpty() && !curName.isEmpty()) {
                        try {
                            String repoPath = "/repos/" + encodePathSeg(curOwner) + "/" + encodePathSeg(curName);
                            HttpResponse rResp = mHttp.request("GET", repoPath, rawToken, null);
                            if (rResp.statusCode >= 200 && rResp.statusCode < 300) {
                                JSONObject r = parseJsonObjectSafe(rResp.body);
                                String defBranch = r.optString("default_branch", "main");
                                JSONObject brRes = listBranchesWithToken(rawToken, curOwner, curName);
                                branches = brRes.optJSONArray("branches");
                                if (branches == null) branches = new JSONArray();

                                // If configured branch doesn't exist on repo and repo has default_branch, align on auto-detect
                                boolean branchFound = false;
                                for (int i = 0; i < branches.length(); i++) {
                                    JSONObject b = branches.optJSONObject(i);
                                    if (b != null && curBranch.equals(b.optString("name"))) {
                                        branchFound = true;
                                        break;
                                    }
                                }
                                if (!branchFound && branches.length() > 0 && detected.optBoolean("auto_filled", false)) {
                                    curBranch = defBranch;
                                    if (!usingOverrideToken && existing != null) {
                                        existing.put("branch", curBranch);
                                        existing.put("updated_at", System.currentTimeMillis());
                                        mDb.upsertGithubConfig(existing);
                                    }
                                }

                                JSONObject perms = r.optJSONObject("permissions");
                                repoDetailsObj = new JSONObject();
                                repoDetailsObj.put("full_name", r.optString("full_name", curOwner + "/" + curName));
                                repoDetailsObj.put("owner", curOwner);
                                repoDetailsObj.put("name", curName);
                                repoDetailsObj.put("html_url", r.optString("html_url", "https://github.com/" + curOwner + "/" + curName));
                                repoDetailsObj.put("description", r.optString("description", ""));
                                repoDetailsObj.put("private", r.optBoolean("private", false));
                                repoDetailsObj.put("default_branch", defBranch);
                                repoDetailsObj.put("active_branch", curBranch);
                                repoDetailsObj.put("updated_at", r.optString("updated_at", ""));
                                repoDetailsObj.put("push_access", perms == null || perms.optBoolean("push", true));

                                try {
                                    JSONObject cRes = listCommitsWithToken(rawToken, curOwner, curName, curBranch, 25);
                                    commits = cRes.optJSONArray("commits");
                                    if (commits == null) commits = new JSONArray();
                                    if (commits.length() > 0) latestCommit = commits.optJSONObject(0);
                                } catch (GitHubApiException ignored) {
                                }
                            } else {
                                syncWarning = mapApiError(rResp, "repository", rawToken).getMessage();
                            }
                        } catch (Exception e) {
                            syncWarning = redactToken(e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName(), rawToken);
                        }
                    }
                }
            } catch (IOException ioe) {
                syncWarning = "Network error syncing with GitHub: " + redactToken(String.valueOf(ioe.getMessage()), rawToken);
            }
        } else if (configMutated && existing != null) {
            existing.put("repo_owner", curOwner);
            existing.put("repo_name", curName);
            existing.put("repo_url", (!curOwner.isEmpty() && !curName.isEmpty())
                ? ("https://github.com/" + curOwner + "/" + curName) : curUrl);
            existing.put("branch", curBranch);
            existing.put("updated_at", System.currentTimeMillis());
            mDb.upsertGithubConfig(existing);
        }

        JSONObject out = getPublicConfig(cleanOwner);
        // Reflect locally auto-detected owner/name/branch even before first token save
        JSONObject cfgOut = out.optJSONObject("config");
        if (cfgOut != null) {
            if (cfgOut.optString("repo_owner", "").isEmpty() && !curOwner.isEmpty()) cfgOut.put("repo_owner", curOwner);
            if (cfgOut.optString("repo_name", "").isEmpty() && !curName.isEmpty()) cfgOut.put("repo_name", curName);
            if (cfgOut.optString("repo_url", "").isEmpty() && !curOwner.isEmpty() && !curName.isEmpty()) {
                cfgOut.put("repo_url", "https://github.com/" + curOwner + "/" + curName);
            }
            if (!curBranch.isEmpty()) cfgOut.put("branch", curBranch);
        }
        out.put("detected", detected);
        out.put("repositories", repos);
        out.put("repository", repoDetailsObj != null ? repoDetailsObj : JSONObject.NULL);
        out.put("branches", branches);
        out.put("latest_commit", latestCommit != null ? latestCommit : JSONObject.NULL);
        out.put("commits", commits);
        if (!syncWarning.isEmpty()) out.put("warning", syncWarning);
        return out;
    }

    @Nullable
    public static JSONObject detectGitHubRepoFromProject(@NonNull JSONObject project) {
        try {
            File projDir = new File(project.optString("source_location", ""));
            File[] candidates = new File[] {
                new File(projDir, ".git/config"),
                projDir.getParentFile() != null ? new File(projDir.getParentFile(), ".git/config") : null
            };
            for (File gitCfg : candidates) {
                if (gitCfg != null && gitCfg.isFile()) {
                    String content = new String(readFileBytes(gitCfg), StandardCharsets.UTF_8);
                    String[] parsed = parseGitConfigGithubRemote(content);
                    if (parsed != null) {
                        String branch = readGitHeadBranch(new File(gitCfg.getParentFile(), "HEAD"));
                        return new JSONObject()
                            .put("source", "git_config")
                            .put("repo_owner", parsed[0])
                            .put("repo_name", parsed[1])
                            .put("repo_url", "https://github.com/" + parsed[0] + "/" + parsed[1])
                            .put("branch", branch != null ? branch : "");
                    }
                }
            }
            JSONObject cfg = project.optJSONObject("configuration");
            if (cfg != null) {
                String gitUrl = cfg.optString("git_url", "").trim();
                if (!gitUrl.isEmpty()) {
                    String[] parsed = parseRepoFromUrl(gitUrl);
                    if (parsed != null) {
                        return new JSONObject()
                            .put("source", "project_meta")
                            .put("repo_owner", parsed[0])
                            .put("repo_name", parsed[1])
                            .put("repo_url", "https://github.com/" + parsed[0] + "/" + parsed[1])
                            .put("branch", "");
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    @Nullable
    public static String[] parseGitConfigGithubRemote(@NonNull String gitConfigText) {
        String currentRemote = "";
        String[] fallback = null;
        for (String rawLine : gitConfigText.split("\\r?\\n")) {
            String line = rawLine.trim();
            if (line.startsWith("[")) {
                Matcher sec = Pattern.compile("^\\[remote\\s+\"([^\"]+)\"\\]$", Pattern.CASE_INSENSITIVE).matcher(line);
                currentRemote = sec.matches() ? sec.group(1) : "";
            } else if (!currentRemote.isEmpty() && line.toLowerCase(Locale.US).startsWith("url")) {
                int eq = line.indexOf('=');
                if (eq > 0) {
                    String urlVal = line.substring(eq + 1).trim();
                    String[] parsed = parseRepoFromUrl(urlVal);
                    if (parsed != null) {
                        if ("origin".equalsIgnoreCase(currentRemote)) return parsed;
                        if (fallback == null) fallback = parsed;
                    }
                }
            }
        }
        return fallback;
    }

    @Nullable
    private static String readGitHeadBranch(@NonNull File headFile) {
        if (!headFile.isFile()) return null;
        try {
            String raw = new String(readFileBytes(headFile), StandardCharsets.UTF_8).trim();
            String prefix = "ref: refs/heads/";
            if (raw.startsWith(prefix)) {
                return raw.substring(prefix.length()).trim();
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    @Nullable
    private static JSONObject matchProjectToGithubRepos(@Nullable JSONObject project,
                                                        @NonNull JSONArray repos,
                                                        @NonNull String authUsername) {
        if (repos.length() == 0) return null;

        // 1. Exact or normalized match against active project name / folder name
        if (project != null) {
            String projName = project.optString("name", "").trim();
            String dirName = new File(project.optString("source_location", "")).getName();
            String normProj = normalizeSlug(projName);
            String normDir = normalizeSlug(dirName);

            JSONObject fuzzyMatch = null;
            for (int i = 0; i < repos.length(); i++) {
                JSONObject r = repos.optJSONObject(i);
                if (r == null) continue;
                String rName = r.optString("name", "");
                String normRepo = normalizeSlug(rName);
                if (!normRepo.isEmpty() && (normRepo.equals(normProj) || normRepo.equals(normDir))) {
                    try {
                        JSONObject copy = new JSONObject(r.toString());
                        copy.put("_match_source", "github_repo_match");
                        return copy;
                    } catch (Exception ignored) {}
                }
                if (fuzzyMatch == null && !normRepo.isEmpty() && !normProj.isEmpty()
                        && (normProj.contains(normRepo) || normRepo.contains(normProj)) && normRepo.length() >= 4) {
                    fuzzyMatch = r;
                }
            }
            if (fuzzyMatch != null) {
                try {
                    JSONObject copy = new JSONObject(fuzzyMatch.toString());
                    copy.put("_match_source", "github_repo_match");
                    return copy;
                } catch (Exception ignored) {}
            }
        }

        // 2. Single-repository scoped fine-grained PAT or single-repo account
        if (repos.length() == 1) {
            JSONObject single = repos.optJSONObject(0);
            if (single != null) {
                try {
                    JSONObject copy = new JSONObject(single.toString());
                    copy.put("_match_source", "single_scoped_repo");
                    return copy;
                } catch (Exception ignored) {}
            }
        }

        // 3. Fallback: prefer the most recently updated pushable repository owned by the authenticated user
        JSONObject ownedLatest = null;
        for (int i = 0; i < repos.length(); i++) {
            JSONObject r = repos.optJSONObject(i);
            if (r == null || !r.optBoolean("push_access", true)) continue;
            if (!authUsername.isEmpty() && authUsername.equalsIgnoreCase(r.optString("owner", ""))) {
                ownedLatest = r;
                break;
            }
            if (ownedLatest == null) ownedLatest = r;
        }
        if (ownedLatest != null) {
            try {
                JSONObject copy = new JSONObject(ownedLatest.toString());
                copy.put("_match_source", "github_recent_repo");
                return copy;
            } catch (Exception ignored) {}
        }
        return null;
    }

    @NonNull
    private static String normalizeSlug(@Nullable String s) {
        if (s == null) return "";
        String cleaned = s.toLowerCase(Locale.US)
            .replaceAll("^proj_[a-z0-9]+_", "")
            .replaceAll("[^a-z0-9]+", "");
        return cleaned;
    }

    @NonNull
    public JSONObject disconnect(@NonNull String ownerId) {
        String cleanOwner = normalizeOwnerId(ownerId);
        JSONObject existing = mDb.getGithubConfigRaw(cleanOwner);
        if (existing != null) {
            try {
                existing.put("connected", false);
                existing.put("token_encrypted", "");
                existing.put("token_iv", "");
                existing.put("token_masked", "");
                existing.put("last_test_status", "DISCONNECTED");
                existing.put("updated_at", System.currentTimeMillis());
                mDb.upsertGithubConfig(existing);
            } catch (Exception ignored) {
            }
        }
        boolean removed = mDb.deleteGithubConfig(cleanOwner);
        for (Map.Entry<String, JSONObject> e : mPushJobs.entrySet()) {
            if (cleanOwner.equals(e.getValue().optString("owner_id"))) {
                mPushJobs.remove(e.getKey());
            }
        }
        JSONObject out = getPublicConfig(cleanOwner);
        try {
            out.put("disconnected", true);
            out.put("removed", removed);
        } catch (Exception ignored) {
        }
        return out;
    }

    @NonNull
    public JSONObject testConnection(@NonNull String ownerId, @Nullable JSONObject overrideBody) {
        String cleanOwner = normalizeOwnerId(ownerId);
        JSONObject existing = mDb.getGithubConfigRaw(cleanOwner);
        JSONObject result = new JSONObject();
        JSONArray checks = new JSONArray();

        String rawToken = "";
        boolean usingOverrideToken = false;
        try {
            if (overrideBody != null && !overrideBody.optString("access_token", "").trim().isEmpty()) {
                rawToken = overrideBody.optString("access_token", "").trim();
                usingOverrideToken = true;
            } else {
                rawToken = loadDecryptedToken(cleanOwner);
            }

            if (rawToken.isEmpty()) {
                checks.put(makeCheck("token", "GitHub Access Token", false, "No Personal Access Token configured."));
                result.put("ok", false);
                result.put("connected", false);
                result.put("token_valid", false);
                result.put("error_code", "MISSING_TOKEN");
                result.put("error", "Please enter and save a GitHub Personal Access Token before testing.");
                result.put("checks", checks);
                return result;
            }

            String repoOwner = overrideBody != null && !overrideBody.optString("repo_owner", "").trim().isEmpty()
                ? overrideBody.optString("repo_owner").trim()
                : (existing != null ? existing.optString("repo_owner", "").trim() : "");
            String repoName = overrideBody != null && !overrideBody.optString("repo_name", "").trim().isEmpty()
                ? overrideBody.optString("repo_name").trim()
                : (existing != null ? existing.optString("repo_name", "").trim() : "");
            String repoUrl = overrideBody != null && !overrideBody.optString("repo_url", "").trim().isEmpty()
                ? overrideBody.optString("repo_url").trim()
                : (existing != null ? existing.optString("repo_url", "").trim() : "");
            if ((repoOwner.isEmpty() || repoName.isEmpty()) && !repoUrl.isEmpty()) {
                String[] parsed = parseRepoFromUrl(repoUrl);
                if (parsed != null) {
                    if (repoOwner.isEmpty()) repoOwner = parsed[0];
                    if (repoName.isEmpty()) repoName = parsed[1];
                }
            }
            String branch = overrideBody != null && !overrideBody.optString("branch", "").trim().isEmpty()
                ? overrideBody.optString("branch").trim()
                : (existing != null && !existing.optString("branch", "").isEmpty() ? existing.optString("branch").trim() : "main");
            String projectId = overrideBody != null ? overrideBody.optString("project_id", "").trim() : "";

            // Auto-detect repo owner/name from active project .git/config if blank
            if ((repoOwner.isEmpty() || repoName.isEmpty()) && !projectId.isEmpty()) {
                JSONObject proj = mDb.getProject(projectId, cleanOwner);
                if (proj != null) {
                    JSONObject localDet = detectGitHubRepoFromProject(proj);
                    if (localDet != null) {
                        if (repoOwner.isEmpty()) repoOwner = localDet.optString("repo_owner", "");
                        if (repoName.isEmpty()) repoName = localDet.optString("repo_name", "");
                        if (!localDet.optString("branch", "").isEmpty()) branch = localDet.optString("branch");
                    }
                }
            }

            HttpResponse userResp = mHttp.request("GET", "/user", rawToken, null);
            if (userResp.statusCode < 200 || userResp.statusCode >= 300) {
                GitHubApiException ex = mapApiError(userResp, "authentication", rawToken);
                checks.put(makeCheck("token", "GitHub Access Token", false, ex.getMessage()));
                if (!usingOverrideToken) {
                    persistTestStatus(cleanOwner, existing, false, "", "FAILED: " + ex.errorCode);
                }
                result.put("ok", false);
                result.put("connected", false);
                result.put("token_valid", false);
                result.put("error_code", ex.errorCode);
                result.put("error", ex.getMessage());
                result.put("checks", checks);
                return result;
            }

            JSONObject userJson = parseJsonObjectSafe(userResp.body);
            String authUsername = userJson.optString("login", "");
            String authName = userJson.optString("name", "");
            String authEmail = userJson.optString("email", "");
            String scopes = userResp.header("x-oauth-scopes");
            if (scopes == null) scopes = "";

            checks.put(makeCheck("token", "GitHub Access Token", true,
                "Authenticated as @" + authUsername + (scopes.isEmpty() ? "" : " (scopes: " + scopes + ")")));

            result.put("token_valid", true);
            result.put("authenticated_username", authUsername);
            result.put("authenticated_name", authName);
            result.put("authenticated_email", authEmail);
            result.put("scopes", scopes);

            boolean repoAccessible = false;
            boolean pushAccess = false;
            boolean branchExists = false;
            boolean repoEmpty = false;
            String defaultBranch = "";
            String htmlUrl = "";
            String branchSha = "";
            String failureMsg = "";
            String failureCode = "";

            // If repo owner/name are still blank, auto-detect from user's GitHub repositories
            if (repoOwner.isEmpty() || repoName.isEmpty()) {
                try {
                    JSONObject reposRes = listRepositoriesWithToken(rawToken, "");
                    JSONArray allRepos = reposRes.optJSONArray("repositories");
                    JSONObject activeProj = !projectId.isEmpty() ? mDb.getProject(projectId, cleanOwner) : null;
                    if (allRepos != null && allRepos.length() > 0) {
                        JSONObject matched = matchProjectToGithubRepos(activeProj, allRepos, authUsername);
                        if (matched != null) {
                            repoOwner = matched.optString("owner", repoOwner);
                            repoName = matched.optString("name", repoName);
                            String dBr = matched.optString("default_branch", "");
                            if (!dBr.isEmpty()) branch = dBr;
                        }
                    }
                } catch (Exception ignored) {
                }
            }

            if (repoOwner.isEmpty() || repoName.isEmpty()) {
                checks.put(makeCheck("repo", "Repository Access", true,
                    "Token valid. Select or enter a repository below to verify repository & branch access."));
            } else {
                String repoPath = "/repos/" + encodePathSeg(repoOwner) + "/" + encodePathSeg(repoName);
                HttpResponse repoResp = mHttp.request("GET", repoPath, rawToken, null);
                if (repoResp.statusCode >= 200 && repoResp.statusCode < 300) {
                    JSONObject repoJson = parseJsonObjectSafe(repoResp.body);
                    repoAccessible = true;
                    defaultBranch = repoJson.optString("default_branch", "main");
                    htmlUrl = repoJson.optString("html_url", "https://github.com/" + repoOwner + "/" + repoName);
                    JSONObject perms = repoJson.optJSONObject("permissions");
                    pushAccess = perms == null || perms.optBoolean("push", true);

                    checks.put(makeCheck("repo", "Repository Access", pushAccess,
                        pushAccess
                            ? ("Accessible: " + repoOwner + "/" + repoName + " (default: " + defaultBranch + ", push enabled)")
                            : ("Read-only access to " + repoOwner + "/" + repoName + " — push permission missing.")));
                    if (!pushAccess) {
                        failureCode = "INSUFFICIENT_PERMISSIONS";
                        failureMsg = "Token can read " + repoOwner + "/" + repoName + " but lacks push/write permissions.";
                    }

                    String branchPath = repoPath + "/branches/" + encodeBranchPath(branch);
                    HttpResponse brResp = mHttp.request("GET", branchPath, rawToken, null);
                    if (brResp.statusCode >= 200 && brResp.statusCode < 300) {
                        JSONObject brJson = parseJsonObjectSafe(brResp.body);
                        branchExists = true;
                        JSONObject cObj = brJson.optJSONObject("commit");
                        branchSha = cObj != null ? cObj.optString("sha", "") : "";
                        checks.put(makeCheck("branch", "Branch Availability", true,
                            "Branch '" + branch + "' exists" + (branchSha.isEmpty() ? "" : " (HEAD " + shortSha(branchSha) + ")")));
                    } else if (brResp.statusCode == 404) {
                        HttpResponse listBr = mHttp.request("GET", repoPath + "/branches?per_page=1", rawToken, null);
                        JSONArray brArr = parseJsonArraySafe(listBr.body);
                        if (listBr.statusCode >= 200 && listBr.statusCode < 300 && brArr.length() == 0) {
                            repoEmpty = true;
                            checks.put(makeCheck("branch", "Branch Availability", true,
                                "Repository is empty — first commit will initialize branch '" + branch + "'."));
                        } else {
                            checks.put(makeCheck("branch", "Branch Availability", false,
                                "Branch '" + branch + "' does not exist (default branch is '" + defaultBranch + "')."));
                            if (failureMsg.isEmpty()) {
                                failureCode = "BRANCH_NOT_FOUND";
                                failureMsg = "Branch '" + branch + "' was not found in " + repoOwner + "/" + repoName + ".";
                            }
                        }
                    } else {
                        GitHubApiException ex = mapApiError(brResp, "branch", rawToken);
                        checks.put(makeCheck("branch", "Branch Availability", false, ex.getMessage()));
                        if (failureMsg.isEmpty()) {
                            failureCode = ex.errorCode;
                            failureMsg = ex.getMessage();
                        }
                    }
                } else {
                    GitHubApiException ex = mapApiError(repoResp, "repository", rawToken);
                    checks.put(makeCheck("repo", "Repository Access", false, ex.getMessage()));
                    checks.put(makeCheck("branch", "Branch Availability", false, "Skipped because repository is inaccessible."));
                    failureCode = ex.errorCode;
                    failureMsg = ex.getMessage();
                }
            }

            boolean fullyOk = failureMsg.isEmpty();
            if (!usingOverrideToken && existing != null) {
                if (!repoOwner.isEmpty()) existing.put("repo_owner", repoOwner);
                if (!repoName.isEmpty()) existing.put("repo_name", repoName);
                if (!repoOwner.isEmpty() && !repoName.isEmpty()) {
                    existing.put("repo_url", "https://github.com/" + repoOwner + "/" + repoName);
                }
                if (!branch.isEmpty()) existing.put("branch", branch);
                persistTestStatus(cleanOwner, existing, true, authUsername, fullyOk ? "CONNECTED" : ("WARNING: " + failureCode));
            }

            result.put("ok", fullyOk);
            result.put("connected", true);
            result.put("repo_owner", repoOwner);
            result.put("repo_name", repoName);
            result.put("repository_configured", !repoOwner.isEmpty() && !repoName.isEmpty());
            result.put("repository_accessible", repoAccessible);
            result.put("repository_push_access", pushAccess);
            result.put("repository_default_branch", defaultBranch);
            result.put("repository_url", htmlUrl);
            result.put("branch_name", branch);
            result.put("branch_exists", branchExists);
            result.put("branch_sha", branchSha);
            result.put("repository_empty", repoEmpty);
            result.put("checks", checks);
            if (!failureMsg.isEmpty()) {
                result.put("error_code", failureCode);
                result.put("error", failureMsg);
            }
            return result;
        } catch (IOException ioe) {
            String safeErr = "Network failure communicating with GitHub API: " + redactToken(String.valueOf(ioe.getMessage()), rawToken);
            try {
                checks.put(makeCheck("network", "GitHub Connectivity", false, safeErr));
                result.put("ok", false);
                result.put("connected", false);
                result.put("token_valid", false);
                result.put("error_code", "NETWORK_ERROR");
                result.put("error", safeErr);
                result.put("checks", checks);
            } catch (Exception ignored) {
            }
            return result;
        } catch (Exception e) {
            String safeErr = redactToken(e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName(), rawToken);
            try {
                checks.put(makeCheck("error", "Connection Check", false, safeErr));
                result.put("ok", false);
                result.put("connected", false);
                result.put("error_code", "TEST_FAILED");
                result.put("error", safeErr);
                result.put("checks", checks);
            } catch (Exception ignored) {
            }
            return result;
        }
    }

    @NonNull
    public JSONObject listRepositories(@NonNull String ownerId, @Nullable String searchQuery) throws Exception {
        String cleanOwner = normalizeOwnerId(ownerId);
        String token = requireDecryptedToken(cleanOwner);
        return listRepositoriesWithToken(token, searchQuery);
    }

    @NonNull
    private JSONObject listRepositoriesWithToken(@NonNull String token, @Nullable String searchQuery) throws Exception {
        String q = searchQuery != null ? searchQuery.trim().toLowerCase(Locale.US) : "";

        JSONArray repos = new JSONArray();
        for (int page = 1; page <= 10; page++) {
            HttpResponse resp = mHttp.request("GET",
                "/user/repos?affiliation=owner,collaborator,organization_member&sort=updated&per_page=100&page=" + page,
                token, null);
            if (resp.statusCode < 200 || resp.statusCode >= 300) {
                throw mapApiError(resp, "repository", token);
            }
            JSONArray arr = parseJsonArraySafe(resp.body);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject r = arr.optJSONObject(i);
                if (r == null) continue;
                String fullName = r.optString("full_name", "");
                String desc = r.optString("description", "");
                if (!q.isEmpty()
                        && !fullName.toLowerCase(Locale.US).contains(q)
                        && !desc.toLowerCase(Locale.US).contains(q)) {
                    continue;
                }
                JSONObject ownerObj = r.optJSONObject("owner");
                JSONObject permsObj = r.optJSONObject("permissions");
                JSONObject item = new JSONObject();
                item.put("id", r.optLong("id", 0L));
                item.put("full_name", fullName);
                item.put("owner", ownerObj != null ? ownerObj.optString("login", "") : "");
                item.put("name", r.optString("name", ""));
                item.put("html_url", r.optString("html_url", ""));
                item.put("default_branch", r.optString("default_branch", "main"));
                item.put("private", r.optBoolean("private", false));
                item.put("description", desc);
                item.put("updated_at", r.optString("updated_at", ""));
                item.put("push_access", permsObj == null || permsObj.optBoolean("push", true));
                repos.put(item);
            }
            if (arr.length() < 100) break;
        }

        return new JSONObject()
            .put("ok", true)
            .put("repositories", repos)
            .put("count", repos.length());
    }

    @NonNull
    public JSONObject listBranches(@NonNull String ownerId, @Nullable String repoOwnerOverride,
                                   @Nullable String repoNameOverride) throws Exception {
        String cleanOwner = normalizeOwnerId(ownerId);
        String token = requireDecryptedToken(cleanOwner);
        String[] repo = resolveTargetRepo(cleanOwner, repoOwnerOverride, repoNameOverride);
        return listBranchesWithToken(token, repo[0], repo[1]);
    }

    @NonNull
    private JSONObject listBranchesWithToken(@NonNull String token, @NonNull String repoOwner,
                                             @NonNull String repoName) throws Exception {
        String[] repo = new String[]{repoOwner, repoName};

        JSONArray branches = new JSONArray();
        for (int page = 1; page <= 10; page++) {
            HttpResponse resp = mHttp.request("GET",
                "/repos/" + encodePathSeg(repo[0]) + "/" + encodePathSeg(repo[1]) + "/branches?per_page=100&page=" + page,
                token, null);
            if (resp.statusCode < 200 || resp.statusCode >= 300) {
                throw mapApiError(resp, "repository", token);
            }
            JSONArray arr = parseJsonArraySafe(resp.body);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject b = arr.optJSONObject(i);
                if (b == null) continue;
                JSONObject c = b.optJSONObject("commit");
                JSONObject item = new JSONObject();
                item.put("name", b.optString("name", ""));
                item.put("sha", c != null ? c.optString("sha", "") : "");
                item.put("protected", b.optBoolean("protected", false));
                branches.put(item);
            }
            if (arr.length() < 100) break;
        }

        return new JSONObject()
            .put("ok", true)
            .put("repo_owner", repo[0])
            .put("repo_name", repo[1])
            .put("branches", branches);
    }

    @NonNull
    public JSONObject getRepositoryDetails(@NonNull String ownerId,
                                           @Nullable String repoOwnerOverride,
                                           @Nullable String repoNameOverride,
                                           @Nullable String branchOverride) throws Exception {
        String cleanOwner = normalizeOwnerId(ownerId);
        String token = requireDecryptedToken(cleanOwner);
        String[] repo = resolveTargetRepo(cleanOwner, repoOwnerOverride, repoNameOverride);
        String repoPath = "/repos/" + encodePathSeg(repo[0]) + "/" + encodePathSeg(repo[1]);

        HttpResponse repoResp = mHttp.request("GET", repoPath, token, null);
        if (repoResp.statusCode < 200 || repoResp.statusCode >= 300) {
            throw mapApiError(repoResp, "repository", token);
        }
        JSONObject r = parseJsonObjectSafe(repoResp.body);
        String defaultBranch = r.optString("default_branch", "main");
        JSONObject existing = mDb.getGithubConfigRaw(cleanOwner);
        String targetBranch = branchOverride != null && !branchOverride.trim().isEmpty()
            ? branchOverride.trim()
            : (existing != null && !existing.optString("branch", "").isEmpty() ? existing.optString("branch") : defaultBranch);

        JSONObject brRes = listBranches(cleanOwner, repo[0], repo[1]);
        JSONArray branches = brRes.optJSONArray("branches");

        JSONObject latestCommit = null;
        try {
            JSONObject cRes = listCommits(cleanOwner, repo[0], repo[1], targetBranch, 1);
            JSONArray commits = cRes.optJSONArray("commits");
            if (commits != null && commits.length() > 0) {
                latestCommit = commits.optJSONObject(0);
            }
        } catch (GitHubApiException ignored) {
        }

        JSONObject repoObj = new JSONObject();
        repoObj.put("full_name", r.optString("full_name", repo[0] + "/" + repo[1]));
        repoObj.put("owner", repo[0]);
        repoObj.put("name", repo[1]);
        repoObj.put("html_url", r.optString("html_url", "https://github.com/" + repo[0] + "/" + repo[1]));
        repoObj.put("description", r.optString("description", ""));
        repoObj.put("private", r.optBoolean("private", false));
        repoObj.put("default_branch", defaultBranch);
        repoObj.put("active_branch", targetBranch);
        repoObj.put("updated_at", r.optString("updated_at", ""));
        JSONObject perms = r.optJSONObject("permissions");
        repoObj.put("push_access", perms == null || perms.optBoolean("push", true));

        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("repository", repoObj);
        out.put("branches", branches != null ? branches : new JSONArray());
        out.put("latest_commit", latestCommit != null ? latestCommit : JSONObject.NULL);
        return out;
    }

    @NonNull
    public JSONObject listCommits(@NonNull String ownerId,
                                  @Nullable String repoOwnerOverride,
                                  @Nullable String repoNameOverride,
                                  @Nullable String branchOverride,
                                  int perPage) throws Exception {
        String cleanOwner = normalizeOwnerId(ownerId);
        String token = requireDecryptedToken(cleanOwner);
        String[] repo = resolveTargetRepo(cleanOwner, repoOwnerOverride, repoNameOverride);
        JSONObject existing = mDb.getGithubConfigRaw(cleanOwner);
        String branch = branchOverride != null && !branchOverride.trim().isEmpty()
            ? branchOverride.trim()
            : (existing != null && !existing.optString("branch", "").isEmpty() ? existing.optString("branch") : "main");
        return listCommitsWithToken(token, repo[0], repo[1], branch, perPage);
    }

    @NonNull
    private JSONObject listCommitsWithToken(@NonNull String token, @NonNull String repoOwner,
                                            @NonNull String repoName, @NonNull String branch,
                                            int perPage) throws Exception {
        String[] repo = new String[]{repoOwner, repoName};
        int count = Math.max(1, Math.min(100, perPage));

        String apiPath = "/repos/" + encodePathSeg(repo[0]) + "/" + encodePathSeg(repo[1])
            + "/commits?sha=" + URLEncoder.encode(branch, "UTF-8") + "&per_page=" + count;
        HttpResponse resp = mHttp.request("GET", apiPath, token, null);
        if (resp.statusCode == 409) {
            return new JSONObject()
                .put("ok", true)
                .put("repo_owner", repo[0])
                .put("repo_name", repo[1])
                .put("branch", branch)
                .put("empty_repository", true)
                .put("commits", new JSONArray());
        }
        if (resp.statusCode < 200 || resp.statusCode >= 300) {
            throw mapApiError(resp, "branch", token);
        }

        JSONArray rawArr = parseJsonArraySafe(resp.body);
        JSONArray outCommits = new JSONArray();
        for (int i = 0; i < rawArr.length(); i++) {
            JSONObject c = rawArr.optJSONObject(i);
            if (c == null) continue;
            JSONObject commitObj = c.optJSONObject("commit");
            JSONObject authorObj = commitObj != null ? commitObj.optJSONObject("author") : null;
            JSONObject ghAuthor = c.optJSONObject("author");
            String sha = c.optString("sha", "");
            String msg = commitObj != null ? commitObj.optString("message", "") : "";
            String subject = msg.contains("\n") ? msg.substring(0, msg.indexOf('\n')).trim() : msg.trim();
            String htmlUrl = c.optString("html_url", "");
            if (htmlUrl.isEmpty() && !sha.isEmpty()) {
                htmlUrl = "https://github.com/" + repo[0] + "/" + repo[1] + "/commit/" + sha;
            }

            JSONObject item = new JSONObject();
            item.put("sha", sha);
            item.put("short_sha", shortSha(sha));
            item.put("message", msg);
            item.put("subject", subject);
            item.put("author_name", authorObj != null ? authorObj.optString("name", "") : "");
            item.put("author_email", authorObj != null ? authorObj.optString("email", "") : "");
            item.put("author_login", ghAuthor != null ? ghAuthor.optString("login", "") : "");
            item.put("date", authorObj != null ? authorObj.optString("date", "") : "");
            item.put("branch", branch);
            item.put("html_url", htmlUrl);
            outCommits.put(item);
        }

        return new JSONObject()
            .put("ok", true)
            .put("repo_owner", repo[0])
            .put("repo_name", repo[1])
            .put("branch", branch)
            .put("commits", outCommits);
    }

    @NonNull
    public JSONObject startCommitAndPushAsync(@NonNull String ownerId, @NonNull JSONObject body) throws Exception {
        String cleanOwner = normalizeOwnerId(ownerId);
        requireDecryptedToken(cleanOwner);
        String projectId = body.optString("project_id", "").trim();
        if (projectId.isEmpty()) {
            throw new IllegalArgumentException("project_id is required to commit project files.");
        }
        JSONObject proj = mDb.getProject(projectId, cleanOwner);
        if (proj == null) {
            throw new IllegalArgumentException("Project not found: " + projectId);
        }

        String jobId = "ghpush_" + UUID.randomUUID().toString().substring(0, 12);
        JSONObject job = new JSONObject();
        job.put("ok", true);
        job.put("push_job_id", jobId);
        job.put("owner_id", cleanOwner);
        job.put("project_id", projectId);
        job.put("status", "RUNNING");
        job.put("phase", "PREPARING");
        job.put("progress", 2);
        job.put("files_done", 0);
        job.put("files_total", 0);
        job.put("bytes_done", 0L);
        job.put("bytes_total", 0L);
        job.put("message", "Preparing files for GitHub commit...");
        job.put("started_at", System.currentTimeMillis());
        mPushJobs.put(jobId, job);

        mPushExecutor.submit(() -> {
            try {
                JSONObject res = commitAndPushInternal(cleanOwner, body, jobId);
                res.put("push_job_id", jobId);
                res.put("owner_id", cleanOwner);
                res.put("status", "SUCCESS");
                res.put("phase", "COMPLETED");
                res.put("progress", 100);
                res.put("completed_at", System.currentTimeMillis());
                mPushJobs.put(jobId, res);
                BuildEventBus.publishGithubPushProgress(
                    jobId, cleanOwner, "COMPLETED",
                    res.optInt("files_committed", 0), res.optInt("files_committed", 0),
                    res.optLong("total_bytes", 0L), res.optLong("total_bytes", 0L),
                    100, "Pushed commit " + res.optString("short_sha", "") + " to " + res.optString("branch", ""));
            } catch (GitHubApiException ghe) {
                recordPushFailure(jobId, cleanOwner, ghe.errorCode, ghe.getMessage());
            } catch (Exception ex) {
                String msg = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
                recordPushFailure(jobId, cleanOwner, "PUSH_FAILED", msg);
            }
        });

        return new JSONObject()
            .put("ok", true)
            .put("push_job_id", jobId)
            .put("status", "RUNNING")
            .put("progress", 2);
    }

    @Nullable
    public JSONObject getPushJob(@NonNull String ownerId, @NonNull String jobId) {
        String cleanOwner = normalizeOwnerId(ownerId);
        JSONObject job = mPushJobs.get(jobId);
        if (job == null) return null;
        if (!cleanOwner.equals(job.optString("owner_id"))) {
            return null;
        }
        return job;
    }

    @NonNull
    public JSONObject commitAndPushSynchronously(@NonNull String ownerId, @NonNull JSONObject body) throws Exception {
        return commitAndPushInternal(normalizeOwnerId(ownerId), body, "ghsync_" + UUID.randomUUID().toString().substring(0, 8));
    }

    @NonNull
    private JSONObject commitAndPushInternal(@NonNull String ownerId, @NonNull JSONObject body,
                                             @NonNull String jobId) throws Exception {
        String token = requireDecryptedToken(ownerId);
        JSONObject cfg = mDb.getGithubConfigRaw(ownerId);
        if (cfg == null) {
            throw new GitHubApiException(400, "NOT_CONFIGURED", "GitHub integration is not configured.");
        }

        String projectId = body.optString("project_id", "").trim();
        if (projectId.isEmpty()) {
            throw new IllegalArgumentException("project_id is required.");
        }
        JSONObject project = mDb.getProject(projectId, ownerId);
        if (project == null) {
            throw new IllegalArgumentException("Project not found: " + projectId);
        }
        File projectDir = new File(project.optString("source_location", ""));
        if (!projectDir.isDirectory()) {
            throw new IOException("Project directory does not exist: " + projectDir.getAbsolutePath());
        }

        String[] repo = resolveTargetRepo(ownerId,
            body.optString("repo_owner", ""),
            body.optString("repo_name", ""));
        String repoOwner = repo[0];
        String repoName = repo[1];
        String branch = body.optString("branch", cfg.optString("branch", "main")).trim();
        if (branch.isEmpty()) branch = "main";
        boolean createBranchIfMissing = body.optBoolean("create_branch_if_missing", false);

        String commitMessage = body.optString("commit_message", cfg.optString("default_commit_message", DEFAULT_COMMIT_MESSAGE)).trim();
        if (commitMessage.isEmpty()) commitMessage = DEFAULT_COMMIT_MESSAGE;
        String authorName = body.optString("author_name", cfg.optString("author_name", "")).trim();
        String authorEmail = body.optString("author_email", cfg.optString("author_email", "")).trim();

        boolean stageAll = body.optBoolean("stage_all", false);
        LinkedHashMap<String, File> stagedFiles = new LinkedHashMap<>();
        List<JSONObject> allProjectEntries;

        if (stageAll) {
            allProjectEntries = mProjects.listAllProjectFilesForGit(projectDir);
            for (JSONObject entry : allProjectEntries) {
                if ("file".equals(entry.optString("type"))) {
                    String rel = entry.optString("path", "");
                    if (!rel.isEmpty()) {
                        stagedFiles.put(rel, mProjects.resolveSafeProjectFile(projectDir, rel));
                    }
                }
            }
        } else {
            JSONArray folderArr = body.optJSONArray("folders");
            if (folderArr != null && folderArr.length() > 0) {
                allProjectEntries = mProjects.listAllProjectFilesForGit(projectDir);
                List<String> prefixes = new ArrayList<>();
                for (int i = 0; i < folderArr.length(); i++) {
                    String fp = folderArr.optString(i, "").replace('\\', '/').replaceAll("^/+|/+$", "");
                    if (!fp.isEmpty()) prefixes.add(fp + "/");
                }
                for (JSONObject entry : allProjectEntries) {
                    if (!"file".equals(entry.optString("type"))) continue;
                    String rel = entry.optString("path", "");
                    for (String pfx : prefixes) {
                        if (rel.startsWith(pfx)) {
                            stagedFiles.put(rel, mProjects.resolveSafeProjectFile(projectDir, rel));
                            break;
                        }
                    }
                }
            }
            JSONArray filesArr = body.optJSONArray("files");
            if (filesArr != null) {
                for (int i = 0; i < filesArr.length(); i++) {
                    String rel = filesArr.optString(i, "").replace('\\', '/').replaceAll("^/+", "");
                    if (rel.isEmpty()) continue;
                    File f = mProjects.resolveSafeProjectFile(projectDir, rel);
                    if (f.isFile()) {
                        stagedFiles.put(rel, f);
                    }
                }
            }
        }

        if (stagedFiles.isEmpty()) {
            throw new IllegalArgumentException("No files selected for commit. Select files/folders or use Stage All.");
        }

        long totalBytes = 0L;
        JSONArray warnings = new JSONArray();
        for (Map.Entry<String, File> e : stagedFiles.entrySet()) {
            File f = e.getValue();
            if (!f.isFile()) {
                throw new IOException("Selected file no longer exists: " + e.getKey());
            }
            long sz = f.length();
            if (sz > GITHUB_MAX_FILE_BYTES) {
                throw new GitHubApiException(413, "FILE_TOO_LARGE",
                    "File '" + e.getKey() + "' is " + formatBytes(sz)
                        + ", which exceeds GitHub's 100 MiB single-file limit.");
            }
            if (sz > GITHUB_FILE_WARN_BYTES) {
                warnings.put("Large file (>50 MiB): " + e.getKey() + " (" + formatBytes(sz) + ")");
            }
            totalBytes += sz;
            if (totalBytes > GITHUB_MAX_PUSH_BYTES) {
                throw new GitHubApiException(413, "PUSH_TOO_LARGE",
                    "Total staged push size exceeds GitHub's 2 GiB per-push limit.");
            }
        }

        final long pushStartedAt = System.currentTimeMillis();
        int totalFiles = stagedFiles.size();

        // =====================================================================
        // FAST PATH 1: Native Termux `git` Packfile Push (20x-100x faster!)
        // Compresses all changes into a single zlib delta packfile over HTTPS.
        // Automatically falls back to Smart Parallel REST if git isn't available.
        // =====================================================================
        boolean preferRestOnly = body.optBoolean("force_rest", false);
        if (!preferRestOnly && mNativeGitRunner != null && mNativeGitRunner.isAvailable()) {
            String effectiveAuthorName = !authorName.isEmpty()
                ? authorName
                : (!cfg.optString("github_username", "").isEmpty() ? cfg.optString("github_username") : "GitForge Studio");
            String effectiveAuthorEmail = !authorEmail.isEmpty()
                ? authorEmail
                : ((!cfg.optString("github_username", "").isEmpty() ? cfg.optString("github_username") : "studio") + "@users.noreply.github.com");

            NativeGitPushRequest gitReq = new NativeGitPushRequest(
                jobId, ownerId, repoOwner, repoName, branch, createBranchIfMissing,
                commitMessage, effectiveAuthorName, effectiveAuthorEmail, token,
                stagedFiles, totalBytes, warnings
            );
            try {
                JSONObject fastRes = mNativeGitRunner.pushPackfile(gitReq,
                    (phase, done, tot, bDone, bTot, pct, msg) ->
                        emitPushProgress(jobId, ownerId, phase, done, tot, bDone, bTot, pct, msg));
                if (fastRes != null && fastRes.optBoolean("ok", false)) {
                    fastRes.put("transport", "native_git_packfile");
                    fastRes.put("elapsed_ms", Math.max(1L, System.currentTimeMillis() - pushStartedAt));
                    return fastRes;
                }
            } catch (GitHubApiException ghe) {
                // Definitive remote errors (auth, permissions, branch missing, conflict) propagate immediately
                throw ghe;
            } catch (Exception fallbackEx) {
                // Local git binary/env issue: seamlessly fall back to Smart Parallel REST Engine
                emitPushProgress(jobId, ownerId, "FALLBACK_REST", 0, totalFiles, 0L, totalBytes, 6,
                    "Native git unavailable (" + redactToken(String.valueOf(fallbackEx.getMessage()), token)
                        + "); switching to Fast Parallel REST push...");
            }
        }

        // =====================================================================
        // FAST PATH 2: Smart Parallel REST Engine
        //   (a) Git Blob SHA-1 unchanged-file skipping via remote recursive tree
        //   (b) Inline UTF-8 text files directly inside batched POST /git/trees
        //   (c) 6-worker parallel blob upload pool with retry/backoff for binaries
        // =====================================================================
        emitPushProgress(jobId, ownerId, "RESOLVING_BRANCH", 0, totalFiles, 0L, totalBytes, 5,
            "Resolving branch '" + branch + "' on " + repoOwner + "/" + repoName + "...");

        String repoApiBase = "/repos/" + encodePathSeg(repoOwner) + "/" + encodePathSeg(repoName);
        List<Map.Entry<String, File>> fileList = new ArrayList<>(stagedFiles.entrySet());

        String headCommitSha = null;
        boolean initializedViaContentsApi = false;
        int startIndexForDiff = 0;

        HttpResponse refResp = mHttp.request("GET", repoApiBase + "/git/ref/heads/" + encodeBranchPath(branch), token, null);
        if (refResp.statusCode >= 200 && refResp.statusCode < 300) {
            JSONObject refJson = parseJsonObjectSafe(refResp.body);
            JSONObject obj = refJson.optJSONObject("object");
            headCommitSha = obj != null ? obj.optString("sha", "") : "";
        } else if (refResp.statusCode == 409) {
            Map.Entry<String, File> first = fileList.get(0);
            emitPushProgress(jobId, ownerId, "INITIALIZING_REPO", 0, totalFiles, 0L, totalBytes, 8,
                "Initializing empty repository with " + first.getKey() + "...");
            headCommitSha = initializeEmptyRepoWithFile(repoApiBase, branch, first.getKey(), first.getValue(),
                commitMessage, authorName, authorEmail, token);
            initializedViaContentsApi = true;
            startIndexForDiff = 1;
            if (totalFiles == 1) {
                return buildFastCommitResult(repoOwner, repoName, branch, headCommitSha,
                    1, 0, 0, 1, totalBytes, false, "rest_fast_parallel",
                    System.currentTimeMillis() - pushStartedAt, warnings);
            }
        } else if (refResp.statusCode == 404) {
            if (!createBranchIfMissing) {
                throw new GitHubApiException(404, "BRANCH_NOT_FOUND",
                    "Branch '" + branch + "' does not exist in " + repoOwner + "/" + repoName
                        + ". Select an existing branch or enable 'Create branch if missing'.");
            }
            HttpResponse repoInfoResp = mHttp.request("GET", repoApiBase, token, null);
            if (repoInfoResp.statusCode < 200 || repoInfoResp.statusCode >= 300) {
                throw mapApiError(repoInfoResp, "repository", token);
            }
            String defBranch = parseJsonObjectSafe(repoInfoResp.body).optString("default_branch", "main");
            HttpResponse defRefResp = mHttp.request("GET", repoApiBase + "/git/ref/heads/" + encodeBranchPath(defBranch), token, null);
            if (defRefResp.statusCode == 409) {
                Map.Entry<String, File> first = fileList.get(0);
                headCommitSha = initializeEmptyRepoWithFile(repoApiBase, branch, first.getKey(), first.getValue(),
                    commitMessage, authorName, authorEmail, token);
                initializedViaContentsApi = true;
                startIndexForDiff = 1;
                if (totalFiles == 1) {
                    return buildFastCommitResult(repoOwner, repoName, branch, headCommitSha,
                        1, 0, 0, 1, totalBytes, false, "rest_fast_parallel",
                        System.currentTimeMillis() - pushStartedAt, warnings);
                }
            } else if (defRefResp.statusCode >= 200 && defRefResp.statusCode < 300) {
                JSONObject defObj = parseJsonObjectSafe(defRefResp.body).optJSONObject("object");
                headCommitSha = defObj != null ? defObj.optString("sha", "") : "";
                JSONObject createRefBody = new JSONObject()
                    .put("ref", "refs/heads/" + branch)
                    .put("sha", headCommitSha);
                HttpResponse createdRef = mHttp.request("POST", repoApiBase + "/git/refs", token, createRefBody.toString());
                if (createdRef.statusCode < 200 || createdRef.statusCode >= 300) {
                    throw mapApiError(createdRef, "branch", token);
                }
            } else {
                throw mapApiError(defRefResp, "branch", token);
            }
        } else {
            throw mapApiError(refResp, "branch", token);
        }

        if (headCommitSha == null || headCommitSha.isEmpty()) {
            throw new GitHubApiException(500, "HEAD_RESOLVE_FAILED", "Could not resolve HEAD commit SHA for branch '" + branch + "'.");
        }

        HttpResponse baseCommitResp = mHttp.request("GET", repoApiBase + "/git/commits/" + headCommitSha, token, null);
        if (baseCommitResp.statusCode < 200 || baseCommitResp.statusCode >= 300) {
            throw mapApiError(baseCommitResp, "commit", token);
        }
        JSONObject baseTreeObj = parseJsonObjectSafe(baseCommitResp.body).optJSONObject("tree");
        String currentTreeSha = baseTreeObj != null ? baseTreeObj.optString("sha", "") : "";

        // Step A: Fetch remote recursive tree & skip unchanged files via Git Blob SHA-1 diff
        Map<String, String> remoteShaModeByPath = new HashMap<>();
        if (!initializedViaContentsApi && currentTreeSha != null && !currentTreeSha.isEmpty()) {
            emitPushProgress(jobId, ownerId, "DIFFING_FILES", 0, totalFiles, 0L, totalBytes, 9,
                "Comparing local Git blob SHA-1 against remote tree...");
            try {
                HttpResponse remoteTreeResp = mHttp.request("GET",
                    repoApiBase + "/git/trees/" + currentTreeSha + "?recursive=1", token, null);
                if (remoteTreeResp.statusCode >= 200 && remoteTreeResp.statusCode < 300) {
                    JSONObject rtJson = parseJsonObjectSafe(remoteTreeResp.body);
                    JSONArray rtArr = rtJson.optJSONArray("tree");
                    if (rtArr != null) {
                        for (int i = 0; i < rtArr.length(); i++) {
                            JSONObject item = rtArr.optJSONObject(i);
                            if (item != null && "blob".equals(item.optString("type"))) {
                                String p = item.optString("path", "");
                                String sha = item.optString("sha", "");
                                String mode = item.optString("mode", "100644");
                                if (!p.isEmpty() && !sha.isEmpty()) {
                                    remoteShaModeByPath.put(p, sha + "|" + mode);
                                }
                            }
                        }
                    }
                }
            } catch (Exception ignored) {
                // Proceed without skipping if remote recursive tree query fails
            }
        }

        List<JSONObject> treeEntries = new ArrayList<>();
        List<Map.Entry<String, File>> blobUploadQueue = new ArrayList<>();
        int filesSkippedUnchanged = 0;
        int filesInlined = 0;
        long bytesChangedTotal = initializedViaContentsApi ? fileList.get(0).getValue().length() : 0L;

        for (int idx = startIndexForDiff; idx < fileList.size(); idx++) {
            Map.Entry<String, File> entry = fileList.get(idx);
            String relPath = entry.getKey();
            File file = entry.getValue();
            String mode = isExecutablePath(relPath) ? "100755" : "100644";

            if (!remoteShaModeByPath.isEmpty()) {
                String remoteSig = remoteShaModeByPath.get(relPath);
                if (remoteSig != null) {
                    String localSha = computeGitBlobSha1(file);
                    if (remoteSig.equals(localSha + "|" + mode)) {
                        filesSkippedUnchanged++;
                        continue;
                    }
                }
            }

            bytesChangedTotal += file.length();

            // Step B: Inline small UTF-8 text files directly into POST /git/trees (zero /git/blobs round-trip!)
            String inlineUtf8 = null;
            if (file.length() <= INLINE_UTF8_MAX_BYTES) {
                inlineUtf8 = readStrictUtf8IfText(file);
            }
            if (inlineUtf8 != null) {
                JSONObject tItem = new JSONObject();
                tItem.put("path", relPath);
                tItem.put("mode", mode);
                tItem.put("type", "blob");
                tItem.put("content", inlineUtf8);
                treeEntries.add(tItem);
                filesInlined++;
            } else {
                blobUploadQueue.add(entry);
            }
        }

        // If 100% of staged files already match remote HEAD, return instantly!
        if (!initializedViaContentsApi && treeEntries.isEmpty() && blobUploadQueue.isEmpty()) {
            emitPushProgress(jobId, ownerId, "UP_TO_DATE", totalFiles, totalFiles, totalBytes, totalBytes, 100,
                "All " + totalFiles + " file(s) already match GitHub (" + shortSha(headCommitSha) + ").");
            return buildFastCommitResult(repoOwner, repoName, branch, headCommitSha,
                0, filesSkippedUnchanged, 0, 0, 0L, true, "rest_fast_parallel",
                System.currentTimeMillis() - pushStartedAt, warnings);
        }

        // Step C: Upload remaining binary / >256 KiB files in parallel (up to 6 concurrent workers)
        final int blobsTotal = blobUploadQueue.size();
        if (blobsTotal > 0) {
            emitPushProgress(jobId, ownerId, "UPLOADING_BLOBS", filesInlined, filesInlined + blobsTotal,
                0L, bytesChangedTotal, 18,
                "Uploading " + blobsTotal + " binary/large blob(s) across "
                    + Math.min(PARALLEL_BLOB_WORKERS, blobsTotal) + " parallel workers"
                    + (filesSkippedUnchanged > 0 ? (" (" + filesSkippedUnchanged + " unchanged skipped)") : "") + "...");

            int workerCount = Math.min(PARALLEL_BLOB_WORKERS, blobsTotal);
            ExecutorService blobPool = Executors.newFixedThreadPool(workerCount, r -> {
                Thread t = new Thread(r, "ApkBuilder-GhBlobWorker");
                t.setDaemon(true);
                return t;
            });
            final AtomicInteger doneBlobs = new AtomicInteger(0);
            final AtomicLong doneBytes = new AtomicLong(0L);
            final AtomicLong lastEmitMs = new AtomicLong(0L);
            List<Future<JSONObject>> futures = new ArrayList<>(blobsTotal);
            final long finalBytesChanged = Math.max(1L, bytesChangedTotal);
            final int finalFilesInlined = filesInlined;
            final int finalFilesSkipped = filesSkippedUnchanged;

            try {
                for (final Map.Entry<String, File> entry : blobUploadQueue) {
                    futures.add(blobPool.submit(() -> {
                        String relPath = entry.getKey();
                        File file = entry.getValue();
                        HttpResponse blobResp = uploadBlobWithRetry(repoOwner, repoName, token, file);
                        if (blobResp.statusCode < 200 || blobResp.statusCode >= 300) {
                            throw mapApiError(blobResp, "blob upload (" + relPath + ")", token);
                        }
                        String blobSha = parseJsonObjectSafe(blobResp.body).optString("sha", "");
                        if (blobSha.isEmpty()) {
                            throw new GitHubApiException(502, "BLOB_FAILED", "GitHub did not return a blob SHA for " + relPath);
                        }
                        JSONObject tItem = new JSONObject();
                        tItem.put("path", relPath);
                        tItem.put("mode", isExecutablePath(relPath) ? "100755" : "100644");
                        tItem.put("type", "blob");
                        tItem.put("sha", blobSha);

                        int curDone = doneBlobs.incrementAndGet();
                        long curBytes = doneBytes.addAndGet(file.length());
                        long now = System.currentTimeMillis();
                        long prev = lastEmitMs.get();
                        if (curDone == blobsTotal || (now - prev >= 180L && lastEmitMs.compareAndSet(prev, now))) {
                            int pct = 20 + (int) Math.round(((double) curDone / blobsTotal) * 58.0);
                            emitPushProgress(jobId, ownerId, "UPLOADING_BLOBS",
                                finalFilesInlined + curDone, finalFilesInlined + blobsTotal,
                                curBytes, finalBytesChanged, pct,
                                "Parallel upload (" + curDone + "/" + blobsTotal + " blobs"
                                    + (finalFilesSkipped > 0 ? (", " + finalFilesSkipped + " skipped") : "")
                                    + "): " + relPath);
                        }
                        return tItem;
                    }));
                }

                for (Future<JSONObject> fut : futures) {
                    try {
                        treeEntries.add(fut.get());
                    } catch (java.util.concurrent.ExecutionException ee) {
                        Throwable cause = ee.getCause();
                        if (cause instanceof GitHubApiException) throw (GitHubApiException) cause;
                        if (cause instanceof Exception) throw (Exception) cause;
                        throw new IOException(String.valueOf(cause));
                    }
                }
            } finally {
                blobPool.shutdownNow();
            }
        }

        // Step D: Build Git Tree(s) in smart batches (<= 400 entries AND <= 5 MiB inline text per batch)
        int filesCommitted = (initializedViaContentsApi ? 1 : 0) + treeEntries.size();
        emitPushProgress(jobId, ownerId, "CREATING_TREE", filesCommitted, filesCommitted,
            bytesChangedTotal, bytesChangedTotal, 84,
            "Building Git tree (" + treeEntries.size() + " changed entries, "
                + filesInlined + " inlined, " + filesSkippedUnchanged + " unchanged skipped)...");

        int cursor = 0;
        while (cursor < treeEntries.size()) {
            JSONArray batchArr = new JSONArray();
            long batchInlineBytes = 0L;
            while (cursor < treeEntries.size() && batchArr.length() < TREE_BATCH_SIZE) {
                JSONObject item = treeEntries.get(cursor);
                long itemBytes = item.has("content") ? item.optString("content", "").length() : 128L;
                if (batchArr.length() > 0 && (batchInlineBytes + itemBytes) > TREE_BATCH_MAX_INLINE_BYTES) {
                    break;
                }
                batchArr.put(item);
                batchInlineBytes += itemBytes;
                cursor++;
            }

            JSONObject treeReq = new JSONObject();
            if (currentTreeSha != null && !currentTreeSha.isEmpty()) {
                treeReq.put("base_tree", currentTreeSha);
            }
            treeReq.put("tree", batchArr);

            HttpResponse treeResp = mHttp.request("POST", repoApiBase + "/git/trees", token, treeReq.toString());
            if (treeResp.statusCode < 200 || treeResp.statusCode >= 300) {
                throw mapApiError(treeResp, "tree creation", token);
            }
            currentTreeSha = parseJsonObjectSafe(treeResp.body).optString("sha", "");
            if (currentTreeSha.isEmpty()) {
                throw new GitHubApiException(502, "TREE_FAILED", "GitHub did not return a tree SHA.");
            }
        }

        emitPushProgress(jobId, ownerId, "CREATING_COMMIT", filesCommitted, filesCommitted,
            bytesChangedTotal, bytesChangedTotal, 93, "Creating Git commit...");

        JSONObject commitReq = new JSONObject();
        commitReq.put("message", commitMessage);
        commitReq.put("tree", currentTreeSha);
        commitReq.put("parents", new JSONArray(Collections.singletonList(headCommitSha)));
        if (!authorName.isEmpty() && !authorEmail.isEmpty()) {
            JSONObject authorJson = new JSONObject();
            authorJson.put("name", authorName);
            authorJson.put("email", authorEmail);
            authorJson.put("date", isoUtcNow());
            commitReq.put("author", authorJson);
        }

        HttpResponse commitResp = mHttp.request("POST", repoApiBase + "/git/commits", token, commitReq.toString());
        if (commitResp.statusCode < 200 || commitResp.statusCode >= 300) {
            throw mapApiError(commitResp, "commit creation", token);
        }
        String newCommitSha = parseJsonObjectSafe(commitResp.body).optString("sha", "");
        if (newCommitSha.isEmpty()) {
            throw new GitHubApiException(502, "COMMIT_FAILED", "GitHub did not return a commit SHA.");
        }

        emitPushProgress(jobId, ownerId, "PUSHING_REF", filesCommitted, filesCommitted,
            bytesChangedTotal, bytesChangedTotal, 97, "Pushing commit to refs/heads/" + branch + "...");

        JSONObject refPatch = new JSONObject();
        refPatch.put("sha", newCommitSha);
        refPatch.put("force", false);

        HttpResponse patchResp = mHttp.request("PATCH", repoApiBase + "/git/refs/heads/" + encodeBranchPath(branch),
            token, refPatch.toString());
        if (patchResp.statusCode < 200 || patchResp.statusCode >= 300) {
            throw mapApiError(patchResp, "branch push", token);
        }

        return buildFastCommitResult(repoOwner, repoName, branch, newCommitSha,
            filesCommitted, filesSkippedUnchanged, filesInlined, blobsTotal,
            bytesChangedTotal, false, "rest_fast_parallel",
            System.currentTimeMillis() - pushStartedAt, warnings);
    }

    @NonNull
    private HttpResponse uploadBlobWithRetry(@NonNull String repoOwner, @NonNull String repoName,
                                             @NonNull String token, @NonNull File file) throws IOException {
        IOException lastIo = null;
        HttpResponse lastResp = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                lastResp = mHttp.uploadFileBlob(repoOwner, repoName, token, file);
                if (lastResp.statusCode >= 200 && lastResp.statusCode < 300) {
                    return lastResp;
                }
                boolean retryable = lastResp.statusCode == 429
                    || lastResp.statusCode >= 500
                    || (lastResp.statusCode == 403 && lastResp.body.toLowerCase(Locale.US).contains("secondary rate"));
                if (!retryable || attempt == 3) {
                    return lastResp;
                }
            } catch (IOException ioe) {
                lastIo = ioe;
                if (attempt == 3) throw ioe;
            }
            try {
                Thread.sleep(600L * attempt);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                if (lastIo != null) throw lastIo;
                if (lastResp != null) return lastResp;
                throw new IOException("Blob upload interrupted");
            }
        }
        if (lastResp != null) return lastResp;
        throw lastIo != null ? lastIo : new IOException("Blob upload failed");
    }

    private static boolean isExecutablePath(@NonNull String relPath) {
        return relPath.endsWith(".sh") || relPath.endsWith("/gradlew") || "gradlew".equals(relPath);
    }

    /**
     * Computes standard Git blob SHA-1: sha1("blob <byteLength>\0<rawBytes>").
     * Used to compare local files against GitHub's recursive tree and skip unchanged uploads.
     */
    @NonNull
    public static String computeGitBlobSha1(@NonNull File file) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-1");
        String header = "blob " + file.length() + "\0";
        md.update(header.getBytes(StandardCharsets.US_ASCII));
        try (InputStream is = new BufferedInputStream(new FileInputStream(file), 65536)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = is.read(buf)) > 0) {
                md.update(buf, 0, n);
            }
        }
        byte[] digest = md.digest();
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) {
            sb.append(String.format(Locale.US, "%02x", b & 0xff));
        }
        return sb.toString();
    }

    /**
     * Returns the UTF-8 string content if the file is strictly valid text (no NUL bytes,
     * valid UTF-8 encoding), or null if the file is binary and must be uploaded via /git/blobs.
     */
    @Nullable
    public static String readStrictUtf8IfText(@NonNull File file) throws IOException {
        byte[] raw = readFileBytes(file);
        for (byte b : raw) {
            if (b == 0) return null;
        }
        CharsetDecoder dec = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            return dec.decode(ByteBuffer.wrap(raw)).toString();
        } catch (CharacterCodingException e) {
            return null;
        }
    }

    @NonNull
    private String initializeEmptyRepoWithFile(@NonNull String repoApiBase, @NonNull String branch,
                                               @NonNull String relPath, @NonNull File file,
                                               @NonNull String message, @NonNull String authorName,
                                               @NonNull String authorEmail, @NonNull String token) throws Exception {
        byte[] raw = readFileBytes(file);
        JSONObject req = new JSONObject();
        req.put("message", message);
        req.put("content", Base64.encodeToString(raw, Base64.NO_WRAP));
        req.put("branch", branch);
        if (!authorName.isEmpty() && !authorEmail.isEmpty()) {
            req.put("committer", new JSONObject().put("name", authorName).put("email", authorEmail));
        }
        HttpResponse resp = mHttp.request("PUT", repoApiBase + "/contents/" + encodeBranchPath(relPath), token, req.toString());
        if (resp.statusCode < 200 || resp.statusCode >= 300) {
            throw mapApiError(resp, "repository initialization", token);
        }
        JSONObject commitObj = parseJsonObjectSafe(resp.body).optJSONObject("commit");
        return commitObj != null ? commitObj.optString("sha", "") : "";
    }

    @NonNull
    private static JSONObject buildFastCommitResult(@NonNull String repoOwner, @NonNull String repoName,
                                                    @NonNull String branch, @NonNull String sha,
                                                    int filesCommitted, int filesSkippedUnchanged,
                                                    int filesInlined, int filesBlobUploaded,
                                                    long totalBytes, boolean alreadyUpToDate,
                                                    @NonNull String transport, long elapsedMs,
                                                    @NonNull JSONArray warnings) throws Exception {
        String url = "https://github.com/" + repoOwner + "/" + repoName + "/commit/" + sha;
        JSONObject res = new JSONObject();
        res.put("ok", true);
        res.put("commit_sha", sha);
        res.put("short_sha", shortSha(sha));
        res.put("commit_url", url);
        res.put("branch", branch);
        res.put("repo_owner", repoOwner);
        res.put("repo_name", repoName);
        res.put("repo_full_name", repoOwner + "/" + repoName);
        res.put("files_committed", filesCommitted);
        res.put("files_skipped_unchanged", filesSkippedUnchanged);
        res.put("files_inlined", filesInlined);
        res.put("files_blob_uploaded", filesBlobUploaded);
        res.put("total_bytes", totalBytes);
        res.put("already_up_to_date", alreadyUpToDate);
        res.put("transport", transport);
        res.put("elapsed_ms", Math.max(1L, elapsedMs));
        res.put("warnings", warnings);
        return res;
    }

    private void emitPushProgress(@NonNull String jobId, @NonNull String ownerId, @NonNull String phase,
                                  int filesDone, int filesTotal, long bytesDone, long bytesTotal,
                                  int progress, @NonNull String message) {
        JSONObject job = mPushJobs.get(jobId);
        if (job != null) {
            try {
                job.put("phase", phase);
                job.put("files_done", filesDone);
                job.put("files_total", filesTotal);
                job.put("bytes_done", bytesDone);
                job.put("bytes_total", bytesTotal);
                job.put("progress", progress);
                job.put("message", message);
            } catch (Exception ignored) {
            }
        }
        BuildEventBus.publishGithubPushProgress(jobId, ownerId, phase, filesDone, filesTotal, bytesDone, bytesTotal, progress, message);
    }

    private void recordPushFailure(@NonNull String jobId, @NonNull String ownerId,
                                   @NonNull String errorCode, @NonNull String message) {
        JSONObject failed = new JSONObject();
        try {
            failed.put("ok", false);
            failed.put("push_job_id", jobId);
            failed.put("owner_id", ownerId);
            failed.put("status", "FAILED");
            failed.put("phase", "FAILED");
            failed.put("progress", 0);
            failed.put("error_code", errorCode);
            failed.put("error", message);
            failed.put("completed_at", System.currentTimeMillis());
        } catch (Exception ignored) {
        }
        mPushJobs.put(jobId, failed);
        BuildEventBus.publishGithubPushProgress(jobId, ownerId, "FAILED", 0, 0, 0L, 0L, 0, message);
    }

    @NonNull
    private SecretKey getOrCreateMasterKey() throws Exception {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                KeyStore ks = KeyStore.getInstance(ANDROID_KEYSTORE_PROVIDER);
                ks.load(null);
                if (ks.containsAlias(KEYSTORE_ALIAS)) {
                    KeyStore.Entry entry = ks.getEntry(KEYSTORE_ALIAS, null);
                    if (entry instanceof KeyStore.SecretKeyEntry) {
                        return ((KeyStore.SecretKeyEntry) entry).getSecretKey();
                    }
                }
                KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE_PROVIDER);
                kg.init(new KeyGenParameterSpec.Builder(
                    KEYSTORE_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build());
                return kg.generateKey();
            } catch (Throwable ignored) {
            }
        }

        File keyFile = new File(mPrivateKeyDir, ".github_master.key");
        if (keyFile.isFile() && keyFile.length() == 32) {
            return new SecretKeySpec(readFileBytes(keyFile), "AES");
        }
        byte[] rawKey = new byte[32];
        new SecureRandom().nextBytes(rawKey);
        if (!mPrivateKeyDir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            mPrivateKeyDir.mkdirs();
        }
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
    private String[] encryptToken(@NonNull String rawToken) throws Exception {
        SecretKey key = getOrCreateMasterKey();
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key);
        byte[] iv = cipher.getIV();
        byte[] encrypted = cipher.doFinal(rawToken.getBytes(StandardCharsets.UTF_8));
        return new String[] {
            Base64.encodeToString(encrypted, Base64.NO_WRAP),
            Base64.encodeToString(iv, Base64.NO_WRAP)
        };
    }

    @NonNull
    private String decryptToken(@NonNull String cipherB64, @NonNull String ivB64) throws Exception {
        SecretKey key = getOrCreateMasterKey();
        byte[] iv = Base64.decode(ivB64, Base64.DEFAULT);
        byte[] encrypted = Base64.decode(cipherB64, Base64.DEFAULT);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, iv));
        return new String(cipher.doFinal(encrypted), StandardCharsets.UTF_8);
    }

    @NonNull
    String getDecryptedTokenForLocalGit(@NonNull String ownerId) {
        try {
            return loadDecryptedToken(normalizeOwnerId(ownerId));
        } catch (Exception ignored) {
            return "";
        }
    }

    @NonNull
    String resolveConfiguredRemoteHttpsUrl(@NonNull String ownerId) {
        try {
            JSONObject cfg = mDb.getGithubConfigRaw(normalizeOwnerId(ownerId));
            if (cfg == null) return "";
            String ro = cfg.optString("repo_owner", "").trim();
            String rn = cfg.optString("repo_name", "").trim();
            if (!ro.isEmpty() && !rn.isEmpty()) {
                return "https://github.com/" + ro + "/" + rn + ".git";
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    @NonNull
    private String loadDecryptedToken(@NonNull String ownerId) throws Exception {
        JSONObject raw = mDb.getGithubConfigRaw(ownerId);
        if (raw == null) return "";
        String enc = raw.optString("token_encrypted", "");
        String iv = raw.optString("token_iv", "");
        if (enc.isEmpty() || iv.isEmpty()) return "";
        return decryptToken(enc, iv);
    }

    @NonNull
    private String requireDecryptedToken(@NonNull String ownerId) throws Exception {
        String tok = loadDecryptedToken(ownerId);
        if (tok.isEmpty()) {
            throw new GitHubApiException(401, "MISSING_TOKEN",
                "GitHub is not connected. Configure a Personal Access Token in Projects -> GitHub Integration.");
        }
        return tok;
    }

    @NonNull
    private String[] resolveTargetRepo(@NonNull String ownerId,
                                       @Nullable String ownerOverride,
                                       @Nullable String nameOverride) throws GitHubApiException {
        JSONObject cfg = mDb.getGithubConfigRaw(ownerId);
        String rOwner = ownerOverride != null && !ownerOverride.trim().isEmpty()
            ? ownerOverride.trim()
            : (cfg != null ? cfg.optString("repo_owner", "").trim() : "");
        String rName = nameOverride != null && !nameOverride.trim().isEmpty()
            ? nameOverride.trim()
            : (cfg != null ? cfg.optString("repo_name", "").trim() : "");
        if (rOwner.isEmpty() || rName.isEmpty()) {
            throw new GitHubApiException(400, "REPO_NOT_CONFIGURED",
                "Select or enter a GitHub repository owner and name first.");
        }
        return new String[]{rOwner, rName};
    }

    private void persistTestStatus(@NonNull String ownerId, @Nullable JSONObject existing,
                                   boolean connected, @NonNull String authUsername, @NonNull String status) {
        if (existing == null) return;
        try {
            existing.put("owner_id", ownerId);
            existing.put("connected", connected);
            if (!authUsername.isEmpty()) existing.put("github_username", authUsername);
            existing.put("last_tested_at", System.currentTimeMillis());
            existing.put("last_test_status", status);
            existing.put("updated_at", System.currentTimeMillis());
            mDb.upsertGithubConfig(existing);
        } catch (Exception ignored) {
        }
    }

    @NonNull
    public static String maskToken(@NonNull String token) {
        String t = token.trim();
        if (t.length() <= 8) return "••••••••";
        String prefix = t.startsWith("github_pat_") ? "github_pat_"
            : (t.length() > 4 && t.charAt(3) == '_' ? t.substring(0, 4) : t.substring(0, 3));
        String suffix = t.substring(t.length() - 4);
        return prefix + "••••••••" + suffix;
    }

    @NonNull
    public static String redactToken(@NonNull String text, @Nullable String token) {
        if (token == null || token.length() < 6) return text;
        return text.replace(token, "[REDACTED_GITHUB_TOKEN]");
    }

    @Nullable
    public static String[] parseRepoFromUrl(@NonNull String url) {
        String trimmed = url.trim();
        Matcher m = GH_URL_PATTERN.matcher(trimmed);
        if (m.matches()) {
            return new String[]{m.group(1), m.group(2)};
        }
        Matcher s = GH_SHORTHAND_PATTERN.matcher(trimmed);
        if (s.matches()) {
            String repo = s.group(2);
            if (repo.endsWith(".git")) repo = repo.substring(0, repo.length() - 4);
            return new String[]{s.group(1), repo};
        }
        return null;
    }

    @NonNull
    public static String normalizeOwnerId(@Nullable String ownerId) {
        if (ownerId == null) return ApkBuilderDatabaseHelper.DEFAULT_OWNER_ID;
        String t = ownerId.trim();
        if (t.isEmpty() || !t.matches("^[A-Za-z0-9._-]{1,64}$")) {
            return ApkBuilderDatabaseHelper.DEFAULT_OWNER_ID;
        }
        return t;
    }

    @NonNull
    private static GitHubApiException mapApiError(@NonNull HttpResponse resp,
                                                  @NonNull String context,
                                                  @Nullable String rawToken) {
        JSONObject errJson = parseJsonObjectSafe(resp.body);
        String apiMsg = redactToken(errJson.optString("message", "").trim(), rawToken);
        int code = resp.statusCode;
        if (code == 401) {
            return new GitHubApiException(401, "INVALID_TOKEN",
                "Invalid or expired GitHub token" + (apiMsg.isEmpty() ? "." : " (" + apiMsg + ")."));
        }
        if (code == 403) {
            String rem = resp.header("x-ratelimit-remaining");
            String resetHdr = resp.header("x-ratelimit-reset");
            if ("0".equals(rem) || apiMsg.toLowerCase(Locale.US).contains("rate limit")) {
                String resetNote = "";
                if (resetHdr != null) {
                    try {
                        long ms = Long.parseLong(resetHdr) * 1000L;
                        resetNote = " Resets at " + new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date(ms)) + ".";
                    } catch (NumberFormatException ignored) {
                    }
                }
                return new GitHubApiException(403, "RATE_LIMITED",
                    "GitHub API rate limit exceeded." + resetNote);
            }
            return new GitHubApiException(403, "INSUFFICIENT_PERMISSIONS",
                "Insufficient GitHub permissions for " + context
                    + ". Ensure your PAT grants repository Contents (Read & Write)."
                    + (apiMsg.isEmpty() ? "" : " Details: " + apiMsg));
        }
        if (code == 404) {
            if ("branch".equals(context)) {
                return new GitHubApiException(404, "BRANCH_NOT_FOUND",
                    "Target branch was not found on GitHub" + (apiMsg.isEmpty() ? "." : " (" + apiMsg + ")."));
            }
            return new GitHubApiException(404, "REPO_NOT_FOUND",
                "GitHub repository not found or inaccessible with this token" + (apiMsg.isEmpty() ? "." : " (" + apiMsg + ")."));
        }
        if (code == 409 || code == 422) {
            return new GitHubApiException(code, "CONFLICT",
                "GitHub conflict during " + context + " (remote branch updated or file conflict)"
                    + (apiMsg.isEmpty() ? "." : ": " + apiMsg));
        }
        return new GitHubApiException(code >= 400 ? code : 502, "GITHUB_API_ERROR",
            "GitHub API error (HTTP " + code + ") during " + context
                + (apiMsg.isEmpty() ? "." : ": " + apiMsg));
    }

    @NonNull
    private static JSONObject makeCheck(@NonNull String id, @NonNull String label,
                                        boolean ok, @NonNull String detail) throws Exception {
        return new JSONObject()
            .put("id", id)
            .put("label", label)
            .put("ok", ok)
            .put("detail", detail);
    }

    @NonNull
    private static JSONObject parseJsonObjectSafe(@Nullable String raw) {
        if (raw == null || raw.trim().isEmpty()) return new JSONObject();
        try {
            return new JSONObject(raw);
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    @NonNull
    private static JSONArray parseJsonArraySafe(@Nullable String raw) {
        if (raw == null || raw.trim().isEmpty()) return new JSONArray();
        try {
            return new JSONArray(raw);
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    @NonNull
    private static String encodePathSeg(@NonNull String s) {
        try {
            return URLEncoder.encode(s, "UTF-8").replace("+", "%20");
        } catch (Exception e) {
            return s;
        }
    }

    @NonNull
    private static String encodeBranchPath(@NonNull String path) {
        String[] segs = path.split("/");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < segs.length; i++) {
            if (i > 0) sb.append('/');
            sb.append(encodePathSeg(segs[i]));
        }
        return sb.toString();
    }

    @NonNull
    private static String shortSha(@Nullable String sha) {
        if (sha == null || sha.isEmpty()) return "";
        return sha.length() > 7 ? sha.substring(0, 7) : sha;
    }

    @NonNull
    private static String isoUtcNow() {
        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
        sdf.setTimeZone(TimeZone.getTimeZone("UTC"));
        return sdf.format(new Date());
    }

    @NonNull
    private static String formatBytes(long bytes) {
        if (bytes < 1024L) return bytes + " B";
        if (bytes < 1024L * 1024L) return String.format(Locale.US, "%.1f KB", bytes / 1024.0);
        if (bytes < 1024L * 1024L * 1024L) return String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0));
        return String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0));
    }

    @NonNull
    private static byte[] readFileBytes(@NonNull File file) throws IOException {
        try (FileInputStream fis = new FileInputStream(file);
             ByteArrayOutputStream baos = new ByteArrayOutputStream((int) Math.min(file.length(), 1024 * 1024))) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = fis.read(buf)) > 0) baos.write(buf, 0, n);
            return baos.toByteArray();
        }
    }

    public static final class DefaultGitHubHttpClient implements GitHubHttpClient {

        @NonNull
        @Override
        public HttpResponse request(@NonNull String method, @NonNull String apiPath,
                                    @NonNull String token, @Nullable String jsonBody) throws IOException {
            URL url = new URL(GITHUB_API_BASE + apiPath);
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            try {
                try {
                    conn.setRequestMethod(method);
                } catch (java.net.ProtocolException pe) {
                    conn.setRequestMethod("POST");
                    conn.setRequestProperty("X-HTTP-Method-Override", method);
                }
                applyCommonHeaders(conn, token);
                conn.setConnectTimeout(20_000);
                conn.setReadTimeout(60_000);
                if (jsonBody != null) {
                    conn.setDoOutput(true);
                    conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                    byte[] payload = jsonBody.getBytes(StandardCharsets.UTF_8);
                    conn.setFixedLengthStreamingMode(payload.length);
                    try (OutputStream os = new BufferedOutputStream(conn.getOutputStream())) {
                        os.write(payload);
                        os.flush();
                    }
                }
                return readHttpResponse(conn);
            } finally {
                conn.disconnect();
            }
        }

        @NonNull
        @Override
        public HttpResponse uploadFileBlob(@NonNull String owner, @NonNull String repo,
                                           @NonNull String token, @NonNull File file) throws IOException {
            String apiPath = "/repos/" + encodePathSeg(owner) + "/" + encodePathSeg(repo) + "/git/blobs";
            URL url = new URL(GITHUB_API_BASE + apiPath);
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            try {
                conn.setRequestMethod("POST");
                applyCommonHeaders(conn, token);
                conn.setConnectTimeout(25_000);
                conn.setReadTimeout(180_000);
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                conn.setChunkedStreamingMode(65536);

                try (OutputStream os = new BufferedOutputStream(conn.getOutputStream(), 65536);
                     InputStream fis = new BufferedInputStream(new FileInputStream(file), 65536)) {
                    os.write("{\"encoding\":\"base64\",\"content\":\"".getBytes(StandardCharsets.UTF_8));
                    byte[] buf = new byte[65535];
                    int filled = 0;
                    int read;
                    while ((read = fis.read(buf, filled, buf.length - filled)) != -1) {
                        filled += read;
                        if (filled == buf.length) {
                            byte[] b64 = Base64.encode(buf, 0, filled, Base64.NO_WRAP);
                            os.write(b64);
                            filled = 0;
                        }
                    }
                    if (filled > 0) {
                        byte[] b64 = Base64.encode(buf, 0, filled, Base64.NO_WRAP);
                        os.write(b64);
                    }
                    os.write("\"}".getBytes(StandardCharsets.UTF_8));
                    os.flush();
                }
                return readHttpResponse(conn);
            } finally {
                conn.disconnect();
            }
        }

        private static void applyCommonHeaders(@NonNull HttpURLConnection conn, @NonNull String token) {
            conn.setRequestProperty("Accept", "application/vnd.github+json");
            conn.setRequestProperty("X-GitHub-Api-Version", GITHUB_API_VERSION);
            conn.setRequestProperty("Authorization", "Bearer " + token);
            conn.setRequestProperty("User-Agent", "Hybrid-APK-Studio-Android");
        }

        @NonNull
        private static HttpResponse readHttpResponse(@NonNull HttpURLConnection conn) throws IOException {
            int code = conn.getResponseCode();
            InputStream is = (code >= 200 && code < 400) ? conn.getInputStream() : conn.getErrorStream();
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            if (is != null) {
                try (InputStream stream = new BufferedInputStream(is)) {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = stream.read(buf)) > 0) baos.write(buf, 0, n);
                }
            }
            Map<String, String> hdrs = new HashMap<>();
            Map<String, List<String>> rawHdrs = conn.getHeaderFields();
            if (rawHdrs != null) {
                for (Map.Entry<String, List<String>> e : rawHdrs.entrySet()) {
                    if (e.getKey() != null && e.getValue() != null && !e.getValue().isEmpty()) {
                        hdrs.put(e.getKey().toLowerCase(Locale.US), e.getValue().get(0));
                    }
                }
            }
            return new HttpResponse(code, new String(baos.toByteArray(), StandardCharsets.UTF_8), hdrs);
        }
    }

    /**
     * Native Termux `git` Packfile Push Runner:
     * Uses `$PREFIX/bin/git` inside an isolated temporary staging worktree with an ephemeral
     * 0700 GIT_ASKPASS script (PAT passed strictly via environment variable, never written to
     * .git/config or process argv). Uploads all staged changes in a single compressed delta packfile.
     */
    public static final class DefaultNativeTermuxGitRunner implements NativeGitPushRunner {

        private final Context mContext;

        public DefaultNativeTermuxGitRunner(@NonNull Context context) {
            this.mContext = context.getApplicationContext();
        }

        @Nullable
        private File findGitBinary() {
            File termuxGit = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "bin/git");
            if (termuxGit.isFile() && termuxGit.canExecute()) return termuxGit;
            return null;
        }

        @Override
        public boolean isAvailable() {
            return findGitBinary() != null;
        }

        @Nullable
        @Override
        public JSONObject pushPackfile(@NonNull NativeGitPushRequest req,
                                       @NonNull PushProgressCallback progress) throws Exception {
            File gitBin = findGitBinary();
            if (gitBin == null) return null;

            File cacheBase = new File(mContext.getCacheDir(), "gh_fast_push");
            if (!cacheBase.exists()) {
                //noinspection ResultOfMethodCallIgnored
                cacheBase.mkdirs();
            }
            String runId = UUID.randomUUID().toString().substring(0, 10);
            File workDir = new File(cacheBase, "work_" + runId);
            File askPassFile = new File(cacheBase, "askpass_" + runId + ".sh");
            String remoteUrl = "https://github.com/" + req.repoOwner + "/" + req.repoName + ".git";
            int totalStaged = req.stagedFiles.size();

            try {
                if (!workDir.mkdirs() && !workDir.isDirectory()) {
                    throw new IOException("Could not create temporary git staging directory");
                }

                // Write ephemeral 0700 GIT_ASKPASS helper — token is read strictly from env var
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

                progress.onProgress("GIT_INIT", 0, totalStaged, 0L, req.totalBytes, 8,
                    "Initializing fast native git packfile engine...");

                runGitOrThrow(gitBin, workDir, askPassFile, req.token, req.authorName, req.authorEmail,
                    "init", "-q");
                runGitOrThrow(gitBin, workDir, askPassFile, req.token, req.authorName, req.authorEmail,
                    "config", "user.name", req.authorName);
                runGitOrThrow(gitBin, workDir, askPassFile, req.token, req.authorName, req.authorEmail,
                    "config", "user.email", req.authorEmail);
                runGitOrThrow(gitBin, workDir, askPassFile, req.token, req.authorName, req.authorEmail,
                    "config", "core.autocrlf", "false");
                runGitOrThrow(gitBin, workDir, askPassFile, req.token, req.authorName, req.authorEmail,
                    "config", "core.quotepath", "false");
                runGitOrThrow(gitBin, workDir, askPassFile, req.token, req.authorName, req.authorEmail,
                    "config", "http.postBuffer", "524288000");

                progress.onProgress("GIT_FETCH", 0, totalStaged, 0L, req.totalBytes, 18,
                    "Shallow-fetching '" + req.branch + "' from GitHub...");

                GitCmdResult fetchRes = runGit(gitBin, workDir, askPassFile, req.token, req.authorName, req.authorEmail,
                    "fetch", "--no-tags", "--depth=1", remoteUrl, "refs/heads/" + req.branch);

                boolean isOrphanRepo = false;
                if (fetchRes.exitCode == 0) {
                    runGitOrThrow(gitBin, workDir, askPassFile, req.token, req.authorName, req.authorEmail,
                        "checkout", "-q", "-B", req.branch, "FETCH_HEAD");
                } else {
                    checkGitRemoteAuthOrRepoError(fetchRes.output, req.token);
                    GitCmdResult lsRes = runGit(gitBin, workDir, askPassFile, req.token, req.authorName, req.authorEmail,
                        "ls-remote", "--heads", remoteUrl);
                    if (lsRes.exitCode != 0) {
                        checkGitRemoteAuthOrRepoError(lsRes.output, req.token);
                        throw new IOException("git ls-remote failed: " + redactToken(lsRes.output, req.token));
                    }
                    if (lsRes.output.trim().isEmpty()) {
                        isOrphanRepo = true;
                        runGitOrThrow(gitBin, workDir, askPassFile, req.token, req.authorName, req.authorEmail,
                            "checkout", "-q", "--orphan", req.branch);
                    } else if (req.createBranchIfMissing) {
                        GitCmdResult symRes = runGit(gitBin, workDir, askPassFile, req.token, req.authorName, req.authorEmail,
                            "ls-remote", "--symref", remoteUrl, "HEAD");
                        String defBranch = parseDefaultBranchFromSymref(symRes.output);
                        runGitOrThrow(gitBin, workDir, askPassFile, req.token, req.authorName, req.authorEmail,
                            "fetch", "--no-tags", "--depth=1", remoteUrl, "refs/heads/" + defBranch);
                        runGitOrThrow(gitBin, workDir, askPassFile, req.token, req.authorName, req.authorEmail,
                            "checkout", "-q", "-B", req.branch, "FETCH_HEAD");
                    } else {
                        throw new GitHubApiException(404, "BRANCH_NOT_FOUND",
                            "Branch '" + req.branch + "' does not exist in " + req.repoOwner + "/" + req.repoName
                                + ". Select an existing branch or enable 'Create branch if missing'.");
                    }
                }

                // Copy staged files into temp worktree
                progress.onProgress("GIT_STAGING", 0, totalStaged, 0L, req.totalBytes, 34,
                    "Staging " + totalStaged + " file(s) for delta compression...");

                int copied = 0;
                long copiedBytes = 0L;
                long lastEmit = 0L;
                byte[] copyBuf = new byte[65536];
                for (Map.Entry<String, File> e : req.stagedFiles.entrySet()) {
                    String relPath = e.getKey();
                    File src = e.getValue();
                    File dst = new File(workDir, relPath);
                    File parent = dst.getParentFile();
                    if (parent != null && !parent.exists()) {
                        //noinspection ResultOfMethodCallIgnored
                        parent.mkdirs();
                    }
                    try (InputStream is = new BufferedInputStream(new FileInputStream(src), 65536);
                         OutputStream os = new BufferedOutputStream(new FileOutputStream(dst), 65536)) {
                        int n;
                        while ((n = is.read(copyBuf)) > 0) os.write(copyBuf, 0, n);
                    }
                    if (isExecutablePath(relPath)) {
                        //noinspection ResultOfMethodCallIgnored
                        dst.setExecutable(true, false);
                    }
                    copied++;
                    copiedBytes += src.length();
                    long now = System.currentTimeMillis();
                    if (copied == totalStaged || now - lastEmit >= 200L) {
                        lastEmit = now;
                        int pct = 34 + (int) Math.round(((double) copied / Math.max(1, totalStaged)) * 26.0);
                        progress.onProgress("GIT_STAGING", copied, totalStaged, copiedBytes, req.totalBytes, pct,
                            "Staging (" + copied + "/" + totalStaged + "): " + relPath);
                    }
                }

                runGitOrThrow(gitBin, workDir, askPassFile, req.token, req.authorName, req.authorEmail,
                    "add", "-A");

                GitCmdResult statusRes = runGitOrThrow(gitBin, workDir, askPassFile, req.token, req.authorName, req.authorEmail,
                    "status", "--porcelain");
                String statusTrim = statusRes.output.trim();
                if (statusTrim.isEmpty() && !isOrphanRepo) {
                    String headSha = runGitOrThrow(gitBin, workDir, askPassFile, req.token, req.authorName, req.authorEmail,
                        "rev-parse", "HEAD").output.trim();
                    progress.onProgress("UP_TO_DATE", totalStaged, totalStaged, req.totalBytes, req.totalBytes, 100,
                        "All " + totalStaged + " file(s) already match GitHub (" + shortSha(headSha) + ").");
                    return buildFastCommitResult(req.repoOwner, req.repoName, req.branch, headSha,
                        0, totalStaged, 0, 0, 0L, true, "native_git_packfile", 1L, req.warnings);
                }

                int changedCount = statusTrim.isEmpty() ? totalStaged : statusTrim.split("\\r?\\n").length;
                int skippedUnchanged = Math.max(0, totalStaged - changedCount);

                progress.onProgress("GIT_COMMIT", changedCount, totalStaged, copiedBytes, req.totalBytes, 70,
                    "Creating commit (" + changedCount + " changed, " + skippedUnchanged + " unchanged skipped)...");

                runGitOrThrow(gitBin, workDir, askPassFile, req.token, req.authorName, req.authorEmail,
                    "commit", "-q", "-m", req.commitMessage);

                String newSha = runGitOrThrow(gitBin, workDir, askPassFile, req.token, req.authorName, req.authorEmail,
                    "rev-parse", "HEAD").output.trim();

                progress.onProgress("GIT_PUSH_PACKFILE", changedCount, totalStaged, copiedBytes, req.totalBytes, 82,
                    "Pushing compressed Git packfile to " + req.repoOwner + "/" + req.repoName + " (" + req.branch + ")...");

                GitCmdResult pushRes = runGit(gitBin, workDir, askPassFile, req.token, req.authorName, req.authorEmail,
                    "push", "--porcelain", remoteUrl, "HEAD:refs/heads/" + req.branch);
                if (pushRes.exitCode != 0) {
                    String safeOut = redactToken(pushRes.output, req.token);
                    String lower = safeOut.toLowerCase(Locale.US);
                    if (lower.contains("non-fast-forward") || lower.contains("rejected") || lower.contains("fetch first")) {
                        throw new GitHubApiException(409, "CONFLICT",
                            "Push rejected: remote branch '" + req.branch + "' was updated concurrently. Refresh and retry.");
                    }
                    checkGitRemoteAuthOrRepoError(safeOut, req.token);
                    throw new IOException("git push failed: " + safeOut);
                }

                return buildFastCommitResult(req.repoOwner, req.repoName, req.branch, newSha,
                    changedCount, skippedUnchanged, 0, 0, req.totalBytes, false,
                    "native_git_packfile", 1L, req.warnings);
            } finally {
                // Always scrub ephemeral askpass script and temp git worktree immediately
                try {
                    if (askPassFile.exists()) {
                        //noinspection ResultOfMethodCallIgnored
                        askPassFile.delete();
                    }
                } catch (Exception ignored) {
                }
                try {
                    GlobalResourceCacheManager.deleteRecursively(workDir);
                } catch (Exception ignored) {
                }
            }
        }

        private static final class GitCmdResult {
            final int exitCode;
            final String output;

            GitCmdResult(int exitCode, @NonNull String output) {
                this.exitCode = exitCode;
                this.output = output;
            }
        }

        @NonNull
        private static GitCmdResult runGit(@NonNull File gitBin, @NonNull File workDir,
                                           @NonNull File askPassFile, @NonNull String token,
                                           @NonNull String authorName, @NonNull String authorEmail,
                                           @NonNull String... args) throws Exception {
            List<String> cmd = new ArrayList<>(args.length + 1);
            cmd.add(gitBin.getAbsolutePath());
            Collections.addAll(cmd, args);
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
            env.put("GIT_ASKPASS", askPassFile.getAbsolutePath());
            env.put("GH_ASKPASS_TOKEN", token);
            env.put("GIT_AUTHOR_NAME", authorName);
            env.put("GIT_AUTHOR_EMAIL", authorEmail);
            env.put("GIT_COMMITTER_NAME", authorName);
            env.put("GIT_COMMITTER_EMAIL", authorEmail);

            Process proc = pb.start();
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            try (InputStream is = proc.getInputStream()) {
                byte[] buf = new byte[4096];
                int n;
                while ((n = is.read(buf)) > 0) {
                    if (baos.size() < 65536) baos.write(buf, 0, n);
                }
            }
            int code = proc.waitFor();
            return new GitCmdResult(code, new String(baos.toByteArray(), StandardCharsets.UTF_8));
        }

        @NonNull
        private static GitCmdResult runGitOrThrow(@NonNull File gitBin, @NonNull File workDir,
                                                  @NonNull File askPassFile, @NonNull String token,
                                                  @NonNull String authorName, @NonNull String authorEmail,
                                                  @NonNull String... args) throws Exception {
            GitCmdResult r = runGit(gitBin, workDir, askPassFile, token, authorName, authorEmail, args);
            if (r.exitCode != 0) {
                throw new IOException("git " + (args.length > 0 ? args[0] : "") + " failed (exit " + r.exitCode + "): "
                    + redactToken(r.output, token));
            }
            return r;
        }

        private static void checkGitRemoteAuthOrRepoError(@NonNull String rawOut, @NonNull String token) throws GitHubApiException {
            String safe = redactToken(rawOut, token);
            String lower = safe.toLowerCase(Locale.US);
            if (lower.contains("authentication failed") || lower.contains("invalid username or password")
                    || lower.contains("invalid username or token") || lower.contains("401")) {
                throw new GitHubApiException(401, "INVALID_TOKEN",
                    "Invalid or expired GitHub token during git push.");
            }
            if (lower.contains("permission to ") || lower.contains("write access") || lower.contains("403")) {
                throw new GitHubApiException(403, "INSUFFICIENT_PERMISSIONS",
                    "Insufficient GitHub write permissions for this repository. Ensure PAT has Contents (Read & Write).");
            }
            if (lower.contains("repository not found")) {
                throw new GitHubApiException(404, "REPO_NOT_FOUND",
                    "GitHub repository not found or inaccessible with this token.");
            }
        }

        @NonNull
        private static String parseDefaultBranchFromSymref(@NonNull String symrefOut) {
            for (String line : symrefOut.split("\\r?\\n")) {
                String t = line.trim();
                if (t.startsWith("ref: refs/heads/")) {
                    int tab = t.indexOf('\t');
                    int sp = t.indexOf(' ', "ref: refs/heads/".length());
                    int end = tab > 0 ? tab : (sp > 0 ? sp : t.length());
                    String br = t.substring("ref: refs/heads/".length(), end).trim();
                    if (!br.isEmpty()) return br;
                }
            }
            return "main";
        }
    }
}
