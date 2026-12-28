package com.termux.app.apkbuilder;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.AssetManager;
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
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Embedded Loopback HTTP/1.1 + Server-Sent Events (SSE) Backend Server (127.0.0.1).
 *
 * Serves the Mobile-First Developer Studio UI from assets/apk_builder_studio/ and exposes
 * complete REST + real-time SSE APIs backed by SQLite, GlobalResourceCacheManager,
 * BuildRequirementDetector, ResourceDownloaderAndProvisioner, ApkBuildOrchestrator,
 * ProjectManagerAndScaffolder, ApkSigningAndAnalyzerManager, and AiAppAssistantEngine.
 */
public final class ApkBuilderLocalServer {

    public static final String PREFS_SETTINGS = "hybrid_apk_builder_settings_v1";
    public static final String HEADER_AUTH_TOKEN = "X-GitForge-Token";
    public static final String QUERY_AUTH_TOKEN = "gf_token";
    private static final String COOKIE_PREVIEW_TOKEN = "gf_preview_token";
    public static final int MAX_REQUEST_BODY_BYTES = 50 * 1024 * 1024;
    public static final int MAX_HEADER_LINE_BYTES = 16 * 1024;
    public static final int MAX_HEADER_COUNT = 128;
    public static final String STUDIO_CSP_HEADER =
        "default-src 'self'; object-src 'none'; base-uri 'self'; frame-ancestors 'self'; " +
        "script-src 'self' 'unsafe-inline'; style-src 'self' 'unsafe-inline'; " +
        "img-src 'self' data: blob:; font-src 'self' data:; connect-src 'self'; frame-src 'self' about:";
    public static final String DEFAULT_DARK_BG_HEX = "#323740";
    public static final String DEFAULT_LIGHT_BG_HEX = "#C7CED8";
    public static final String DEFAULT_DARK_NEON_HEX = "#00F0FF";
    public static final String DEFAULT_LIGHT_NEON_HEX = "#00B8D9";

    @NonNull
    public static String sanitizeHexColor(@Nullable String raw, @NonNull String fallback) {
        if (raw == null) return fallback;
        String trimmed = raw.trim();
        if (trimmed.matches("^#[0-9a-fA-F]{6}$")) {
            return trimmed.toUpperCase(Locale.US);
        }
        return fallback;
    }

    @NonNull
    public static String getEffectiveBackgroundColorHex(@NonNull Context ctx) {
        SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE);
        String theme = sp.getString("theme", "dark");
        String defBg = "light".equalsIgnoreCase(theme) ? DEFAULT_LIGHT_BG_HEX : DEFAULT_DARK_BG_HEX;
        return sanitizeHexColor(sp.getString("bg_color", ""), defBg);
    }

    @NonNull
    public static String getEffectiveLineColorHex(@NonNull Context ctx) {
        SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE);
        String theme = sp.getString("theme", "dark");
        String defLine = "light".equalsIgnoreCase(theme) ? DEFAULT_LIGHT_NEON_HEX : DEFAULT_DARK_NEON_HEX;
        return sanitizeHexColor(sp.getString("line_color", ""), defLine);
    }

    @NonNull
    public static String getEffectiveBorderColorHex(@NonNull Context ctx) {
        SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE);
        String theme = sp.getString("theme", "dark");
        String defBorder = "light".equalsIgnoreCase(theme) ? DEFAULT_LIGHT_NEON_HEX : DEFAULT_DARK_NEON_HEX;
        return sanitizeHexColor(sp.getString("border_color", ""), defBorder);
    }

    public static int getEffectiveGlowIntensity(@NonNull Context ctx) {
        SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE);
        return Math.max(0, Math.min(100, sp.getInt("glow_intensity", 65)));
    }
    private static final String ASSET_ROOT = "apk_builder_studio";

    private static volatile ApkBuilderLocalServer sInstance;

    private final Context mContext;
    private final ApkBuilderDatabaseHelper mDb;
    private final GlobalResourceCacheManager mCache;
    private final ProjectManagerAndScaffolder mProjects;
    private final ApkSigningAndAnalyzerManager mSigning;
    private final ApkBuildOrchestrator mOrchestrator;
    private final AiAppAssistantEngine mAiEngine;
    private final AiAgentOrchestrator mAiAgent;
    private final GitHubIntegrationManager mGitHub;
    private final LocalGitWorkflowManager mLocalGit;
    private final LiveAppPreviewManager mLivePreview;
    private final ProotDistroManager mProot;

    private ExecutorService mClientPool = Executors.newCachedThreadPool();
    private final AtomicBoolean mRunning = new AtomicBoolean(false);
    private final String mSessionToken;
    private final String mPreviewToken;
    private ServerSocket mServerSocket;
    private Thread mAcceptThread;
    private volatile int mPort = 0;

    public static ApkBuilderLocalServer getInstance(@NonNull Context context) {
        if (sInstance == null) {
            synchronized (ApkBuilderLocalServer.class) {
                if (sInstance == null) {
                    sInstance = new ApkBuilderLocalServer(context.getApplicationContext());
                }
            }
        }
        return sInstance;
    }

    private ApkBuilderLocalServer(@NonNull Context context) {
        this.mSessionToken = generateSessionToken();
        this.mPreviewToken = generateSessionToken();
        this.mContext = context;
        this.mDb = ApkBuilderDatabaseHelper.getInstance(context);
        this.mCache = GlobalResourceCacheManager.getInstance(context);
        this.mProjects = new ProjectManagerAndScaffolder(context);
        this.mSigning = new ApkSigningAndAnalyzerManager(context);
        this.mOrchestrator = ApkBuildOrchestrator.getInstance(context);
        File privateKeyDir = new File(context.getFilesDir(), "apkbuilder_private_keys");
        this.mProot = new ProotDistroManager(context);
        this.mAiEngine = new AiAppAssistantEngine(context, mDb, mProjects, mCache,
            privateKeyDir, new AiAppAssistantEngine.DefaultAiHttpClient());
        this.mAiAgent = new AiAgentOrchestrator(
            context, mDb, mProjects, mAiEngine,
            new AiAgentOrchestrator.DefaultTermuxShellRunner(),
            new AiAgentOrchestrator.DefaultHttpFileDownloader(),
            mProot);
        this.mGitHub = new GitHubIntegrationManager(context, mDb, mProjects,
            privateKeyDir,
            new GitHubIntegrationManager.DefaultGitHubHttpClient(),
            new GitHubIntegrationManager.DefaultNativeTermuxGitRunner(context));
        this.mLocalGit = new LocalGitWorkflowManager(context, mProjects);
        this.mLivePreview = new LiveAppPreviewManager(context, mDb);
        applySavedSettings();
    }

    public synchronized int ensureStarted() throws IOException {
        if (mRunning.get() && mServerSocket != null && !mServerSocket.isClosed() && mPort > 0) {
            return mPort;
        }
        if (mClientPool == null || mClientPool.isShutdown()) {
            mClientPool = Executors.newCachedThreadPool();
        }
        InetAddress loopback = InetAddress.getByName("127.0.0.1");
        try {
            mServerSocket = new ServerSocket(18790, 50, loopback);
        } catch (IOException e) {
            mServerSocket = new ServerSocket(0, 50, loopback);
        }
        mPort = mServerSocket.getLocalPort();
        mRunning.set(true);
        final ExecutorService pool = mClientPool;
        mAcceptThread = new Thread(() -> {
            while (mRunning.get() && !mServerSocket.isClosed()) {
                try {
                    Socket sock = mServerSocket.accept();
                    pool.execute(() -> handleClient(sock));
                } catch (IOException ignored) {
                    if (!mRunning.get()) break;
                }
            }
        }, "ApkBuilderHttpAccept");
        mAcceptThread.setDaemon(false);
        mAcceptThread.start();
        return mPort;
    }

    @NonNull
    public String getBaseUrl() throws IOException {
        return "http://127.0.0.1:" + ensureStarted();
    }

    @NonNull
    public String getSessionToken() {
        return mSessionToken;
    }

    @NonNull
    public String getPreviewToken() {
        return mPreviewToken;
    }

    @NonNull
    public static String buildScopedPreviewUrl(@NonNull String projectId, @NonNull String previewToken,
                                               @NonNull String relAsset) {
        String cleanRel = relAsset.replace('\\', '/').replaceAll("^/+", "");
        return "/api/projects/" + projectId + "/preview-asset/t/" + previewToken + "/" + cleanRel;
    }

    /**
     * Validates a read-only scoped preview URL of the form:
     *   /api/projects/<projectId>/preview-asset/t/<previewToken>/<relAsset>
     * This token is strictly distinct from the Studio session token and NEVER authorizes
     * any general /api/* endpoint.
     */
    public static boolean isValidScopedPreviewPath(@NonNull String expectedPreviewToken, @Nullable String path) {
        if (path == null || !path.startsWith("/api/projects/")) return false;
        String rest = path.substring("/api/projects/".length());
        int marker = rest.indexOf("/preview-asset/t/");
        if (marker <= 0) return false;
        String afterTokenPrefix = rest.substring(marker + "/preview-asset/t/".length());
        int slash = afterTokenPrefix.indexOf('/');
        if (slash <= 0 || slash >= afterTokenPrefix.length() - 1) return false;
        String providedToken = afterTokenPrefix.substring(0, slash);
        return constantTimeTokenEquals(expectedPreviewToken, providedToken);
    }

    @NonNull
    public static String generateSessionToken() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        StringBuilder sb = new StringBuilder(64);
        for (byte b : bytes) {
            sb.append(String.format(Locale.US, "%02x", b & 0xff));
        }
        return sb.toString();
    }

    public static boolean constantTimeTokenEquals(@Nullable String expected, @Nullable String provided) {
        if (expected == null || expected.isEmpty() || provided == null || provided.isEmpty()) {
            return false;
        }
        return MessageDigest.isEqual(
            expected.getBytes(StandardCharsets.UTF_8),
            provided.getBytes(StandardCharsets.UTF_8)
        );
    }

    /**
     * Validates Host header against DNS rebinding attacks (only loopback IP/localhost allowed).
     */
    public static boolean isAllowedHostHeader(@Nullable String hostHeader, int boundPort) {
        if (hostHeader == null || hostHeader.trim().isEmpty()) return true;
        String h = hostHeader.trim().toLowerCase(Locale.US);
        if ("127.0.0.1".equals(h) || "localhost".equals(h)) return true;
        if (boundPort > 0) {
            return ("127.0.0.1:" + boundPort).equals(h) || ("localhost:" + boundPort).equals(h);
        }
        return h.matches("^(127\\.0\\.0\\.1|localhost):\\d{1,5}$");
    }

    /**
     * Strict Origin lock: only permits exact loopback origin on the active server port.
     */
    public static boolean isAllowedOrigin(@Nullable String originHeader, int boundPort) {
        if (originHeader == null || originHeader.trim().isEmpty()) return true;
        String o = originHeader.trim().toLowerCase(Locale.US);
        if (boundPort > 0) {
            return ("http://127.0.0.1:" + boundPort).equals(o)
                || ("http://localhost:" + boundPort).equals(o);
        }
        return o.matches("^http://(127\\.0\\.0\\.1|localhost):\\d{1,5}$");
    }

    @NonNull
    public static String resolveCorsAllowOrigin(@Nullable String requestOrigin, int boundPort) {
        if (requestOrigin != null && !requestOrigin.trim().isEmpty() && isAllowedOrigin(requestOrigin, boundPort)) {
            return requestOrigin.trim();
        }
        int p = boundPort > 0 ? boundPort : 18790;
        return "http://127.0.0.1:" + p;
    }

    /**
     * Checks per-launch session token from X-GitForge-Token header, Authorization: Bearer header,
     * gf_token query parameter, or (ONLY when allowPreviewCookie is true) the scoped preview cookie.
     */
    public static boolean isAuthorizedRequest(@NonNull String expectedToken,
                                              @NonNull Map<String, String> headers,
                                              @NonNull Map<String, String> query,
                                              boolean allowPreviewCookie) {
        String hdrToken = headers.get("x-gitforge-token");
        if (constantTimeTokenEquals(expectedToken, hdrToken != null ? hdrToken.trim() : null)) {
            return true;
        }
        String authHdr = headers.get("authorization");
        if (authHdr != null) {
            String trimmed = authHdr.trim();
            if (trimmed.length() > 7 && trimmed.substring(0, 7).equalsIgnoreCase("Bearer ")) {
                if (constantTimeTokenEquals(expectedToken, trimmed.substring(7).trim())) {
                    return true;
                }
            }
        }
        String queryToken = query.get(QUERY_AUTH_TOKEN);
        if (constantTimeTokenEquals(expectedToken, queryToken != null ? queryToken.trim() : null)) {
            return true;
        }
        if (allowPreviewCookie) {
            String cookieHdr = headers.get("cookie");
            if (cookieHdr != null && !cookieHdr.isEmpty()) {
                for (String part : cookieHdr.split(";")) {
                    int eq = part.indexOf('=');
                    if (eq > 0 && COOKIE_PREVIEW_TOKEN.equals(part.substring(0, eq).trim())) {
                        String val = part.substring(eq + 1).trim();
                        if (constantTimeTokenEquals(expectedToken, val)) {
                            return true;
                        }
                    }
                }
            }
        }
        return false;
    }

    public synchronized void stopServer() {
        mRunning.set(false);
        try {
            if (mServerSocket != null) mServerSocket.close();
        } catch (IOException ignored) {
        }
        if (mClientPool != null && !mClientPool.isShutdown()) {
            mClientPool.shutdownNow();
        }
    }

    private void applySavedSettings() {
        SharedPreferences sp = mContext.getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE);
        long maxMb = sp.getLong("max_cache_mb", 8192L);
        mCache.setMaxCacheBytes(maxMb * 1024L * 1024L);
        mOrchestrator.setPreferOfflineWhenCached(sp.getBoolean("prefer_offline", true));
        mOrchestrator.setBuildTimeoutSeconds(sp.getLong("build_timeout_sec", 1800L));
        mOrchestrator.setTurboWarmDaemon(sp.getBoolean("turbo_warm_daemon", true));
        mOrchestrator.setTurboParallel(sp.getBoolean("turbo_parallel", true));
        mOrchestrator.setTurboConfigCache(sp.getBoolean("turbo_config_cache", true));
        mOrchestrator.setTurboAssetHotRepackage(sp.getBoolean("turbo_asset_hot_repackage", true));
        mAiAgent.setDefaultMaxStepsPerTurn(sp.getInt("ai_max_steps_per_turn", AiAgentOrchestrator.DEFAULT_MAX_STEPS_PER_TURN));
        mAiAgent.setDefaultMaxTokensPerTurn(sp.getInt("ai_max_tokens_per_turn", AiAgentOrchestrator.DEFAULT_MAX_TOKENS_PER_TURN));
    }

    private void handleClient(@NonNull Socket sock) {
        try {
            sock.setSoTimeout(30_000);
            InputStream rawIn = new BufferedInputStream(sock.getInputStream());
            OutputStream rawOut = new BufferedOutputStream(sock.getOutputStream());

            String requestLine;
            try {
                requestLine = readLine(rawIn);
            } catch (HeaderTooLargeException htle) {
                writeJson(rawOut, 431, err(431, "Request Header Fields Too Large"), null);
                sock.close();
                return;
            }
            if (requestLine == null || requestLine.isEmpty()) {
                sock.close();
                return;
            }
            String[] parts = requestLine.split(" ");
            if (parts.length < 2) {
                sock.close();
                return;
            }
            String method = parts[0].toUpperCase(Locale.US);
            String rawTarget = parts[1];

            Map<String, String> headers = new HashMap<>();
            String hdr;
            int headerCount = 0;
            try {
                while ((hdr = readLine(rawIn)) != null && !hdr.isEmpty()) {
                    if (++headerCount > MAX_HEADER_COUNT) {
                        writeJson(rawOut, 431, err(431, "Too many HTTP headers"), null);
                        sock.close();
                        return;
                    }
                    int idx = hdr.indexOf(':');
                    if (idx > 0) {
                        headers.put(hdr.substring(0, idx).trim().toLowerCase(Locale.US), hdr.substring(idx + 1).trim());
                    }
                }
            } catch (HeaderTooLargeException htle) {
                writeJson(rawOut, 431, err(431, "Request Header Fields Too Large"), null);
                sock.close();
                return;
            }

            String path = rawTarget;
            Map<String, String> query = new HashMap<>();
            int qIdx = rawTarget.indexOf('?');
            if (qIdx >= 0) {
                path = rawTarget.substring(0, qIdx);
                parseQuery(rawTarget.substring(qIdx + 1), query);
            }

            boolean isPreviewAsset = "GET".equals(method)
                && path.startsWith("/api/projects/") && path.contains("/preview-asset/");
            boolean isScopedPreview = isPreviewAsset && isValidScopedPreviewPath(mPreviewToken, path);

            String reqHost = headers.get("host");
            String reqOrigin = headers.get("origin");
            if (!isAllowedHostHeader(reqHost, mPort)) {
                writeJson(rawOut, 403, err(403, "Forbidden: invalid Host header"), null);
                sock.close();
                return;
            }
            boolean opaqueOriginForScopedPreview = isScopedPreview && reqOrigin != null && "null".equalsIgnoreCase(reqOrigin.trim());
            if (reqOrigin != null && !reqOrigin.isEmpty() && !opaqueOriginForScopedPreview && !isAllowedOrigin(reqOrigin, mPort)) {
                writeJson(rawOut, 403, err(403, "Forbidden: cross-origin request blocked"), null);
                sock.close();
                return;
            }
            String allowOrigin = opaqueOriginForScopedPreview ? "null" : resolveCorsAllowOrigin(reqOrigin, mPort);

            if ("OPTIONS".equals(method)) {
                writeResponse(rawOut, 204, "No Content", "text/plain", new byte[0], allowOrigin, null);
                sock.close();
                return;
            }

            // Enforce per-launch session token on ALL /api/* endpoints (prevents cross-app/browser CSRF)
            if (path.startsWith("/api/")) {
                if (!isScopedPreview && !isAuthorizedRequest(mSessionToken, headers, query, isPreviewAsset)) {
                    writeJson(rawOut, 401, err(401, "Unauthorized: missing or invalid GitForge session token"), allowOrigin);
                    sock.close();
                    return;
                }
            }

            // Real-time Server-Sent Events stream
            if ("GET".equals(method) && "/api/events".equals(path)) {
                handleSseStream(sock, rawOut, allowOrigin);
                return;
            }

            // Artifact & project source ZIP downloads
            if ("GET".equals(method) && path.startsWith("/api/artifacts/") && path.endsWith("/download")) {
                String artId = path.substring("/api/artifacts/".length(), path.length() - "/download".length());
                serveArtifactDownload(rawOut, artId, allowOrigin);
                sock.close();
                return;
            }
            if ("GET".equals(method) && path.startsWith("/api/projects/") && path.endsWith("/export-zip")) {
                String projId = path.substring("/api/projects/".length(), path.length() - "/export-zip".length());
                serveProjectZipDownload(rawOut, projId, allowOrigin);
                sock.close();
                return;
            }
            if (isPreviewAsset) {
                String rest = path.substring("/api/projects/".length());
                int marker = rest.indexOf("/preview-asset/");
                if (marker > 0) {
                    String projId = rest.substring(0, marker);
                    String rawAssetPart = rest.substring(marker + "/preview-asset/".length());
                    boolean setPreviewCookie = !isScopedPreview && query.containsKey(QUERY_AUTH_TOKEN);
                    if (isScopedPreview && rawAssetPart.startsWith("t/")) {
                        int slash = rawAssetPart.indexOf('/', 2);
                        rawAssetPart = slash > 0 ? rawAssetPart.substring(slash + 1) : "";
                    }
                    String relAsset = URLDecoder.decode(rawAssetPart, "UTF-8");
                    serveProjectPreviewAsset(rawOut, projId, relAsset, allowOrigin, setPreviewCookie);
                    sock.close();
                    return;
                }
            }

            // Read request body with strict Content-Length validation
            long contentLength = 0L;
            String contentLengthHdr = headers.get("content-length");
            if (contentLengthHdr != null && !contentLengthHdr.isEmpty()) {
                try {
                    contentLength = Long.parseLong(contentLengthHdr.trim());
                } catch (NumberFormatException nfe) {
                    writeJson(rawOut, 400, err(400, "Invalid Content-Length header"), allowOrigin);
                    sock.close();
                    return;
                }
                if (contentLength < 0L) {
                    writeJson(rawOut, 400, err(400, "Invalid negative Content-Length"), allowOrigin);
                    sock.close();
                    return;
                }
                if (contentLength > MAX_REQUEST_BODY_BYTES) {
                    writeJson(rawOut, 413, err(413, "Payload Too Large (max " + MAX_REQUEST_BODY_BYTES + " bytes)"), allowOrigin);
                    sock.close();
                    return;
                }
            }
            byte[] bodyBytes = new byte[0];
            if (contentLength > 0L) {
                bodyBytes = readExactly(rawIn, (int) contentLength);
            }

            if (path.startsWith("/api/")) {
                JSONObject reqBody = new JSONObject();
                if (bodyBytes.length > 0) {
                    try {
                        reqBody = new JSONObject(new String(bodyBytes, StandardCharsets.UTF_8));
                    } catch (Exception e) {
                        ApkBuilderUtils.logDebug("ApkBuilderServer", "Ignoring malformed JSON body on " + path, e);
                    }
                }
                JSONObject resp = dispatchApi(method, path, query, headers, reqBody);
                int status = resp.optInt("_http_status", resp.optBoolean("ok", true) ? 200 : 400);
                resp.remove("_http_status");
                writeJson(rawOut, status, resp, allowOrigin);
                sock.close();
                return;
            }

            // Static studio web UI assets
            serveStaticAsset(rawOut, path, allowOrigin);
            sock.close();
        } catch (Exception e) {
            ApkBuilderUtils.logDebug("ApkBuilderServer", "Client connection closed with error", e);
            try {
                sock.close();
            } catch (Exception ignored2) {
            }
        }
    }

    private void handleSseStream(@NonNull Socket sock, @NonNull OutputStream out, @NonNull String allowOrigin) {
        try {
            sock.setSoTimeout(0);
            String hdr = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: text/event-stream; charset=utf-8\r\n" +
                "Cache-Control: no-cache\r\n" +
                "Connection: keep-alive\r\n" +
                "X-Content-Type-Options: nosniff\r\n" +
                "Vary: Origin\r\n" +
                "Access-Control-Allow-Origin: " + allowOrigin + "\r\n\r\n";
            out.write(hdr.getBytes(StandardCharsets.UTF_8));
            JSONObject connectedPayload = new JSONObject();
            try {
                connectedPayload.put("ok", true);
                connectedPayload.put("cache", mCache.getCacheStatistics());
                connectedPayload.put("active_builds", new JSONArray(mOrchestrator.getActiveBuildSnapshots()));
                connectedPayload.put("service_running", ApkBuildForegroundService.isRunning());
                connectedPayload.put("wake_lock_held", ApkBuildForegroundService.isWakeLockHeld());
            } catch (Exception ignored) {
            }
            out.write(("event: connected\ndata: " + connectedPayload.toString() + "\n\n")
                .getBytes(StandardCharsets.UTF_8));
            out.flush();

            AtomicBoolean alive = new AtomicBoolean(true);
            // Dedicated bounded queue per SSE client: listener NEVER blocks on socket writes.
            // If Android pauses a backgrounded WebView, oldest log frames are safely evicted
            // while Gradle keeps compiling at full speed and writing complete logs to disk.
            LinkedBlockingDeque<String> clientQueue = new LinkedBlockingDeque<>(256);
            BuildEventBus.EventListener listener = (eventType, payload) -> {
                if (!alive.get()) return;
                String frame = "event: " + eventType + "\ndata: " + payload.toString() + "\n\n";
                if (!clientQueue.offerLast(frame)) {
                    if ("build_log".equals(eventType)) {
                        // Drop log frame when background client isn't draining
                        return;
                    }
                    clientQueue.pollFirst();
                    clientQueue.offerLast(frame);
                }
            };
            BuildEventBus.subscribe(listener);
            try {
                while (alive.get() && mRunning.get() && !sock.isClosed()) {
                    String frame = clientQueue.pollFirst(10_000L, TimeUnit.MILLISECONDS);
                    if (frame != null) {
                        out.write(frame.getBytes(StandardCharsets.UTF_8));
                        // Drain any immediately queued frames before flushing
                        String extra;
                        int batch = 0;
                        while (batch < 32 && (extra = clientQueue.pollFirst()) != null) {
                            out.write(extra.getBytes(StandardCharsets.UTF_8));
                            batch++;
                        }
                        out.flush();
                    } else {
                        out.write((": keepalive " + System.currentTimeMillis() + "\n\n").getBytes(StandardCharsets.UTF_8));
                        out.flush();
                    }
                }
            } catch (Exception ignored) {
            } finally {
                alive.set(false);
                BuildEventBus.unsubscribe(listener);
                clientQueue.clear();
                try { sock.close(); } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {
            try { sock.close(); } catch (Exception ignored2) {}
        }
    }

    @NonNull
    private JSONObject dispatchApi(@NonNull String method, @NonNull String path,
                                   @NonNull Map<String, String> query,
                                   @NonNull Map<String, String> headers,
                                   @NonNull JSONObject body) {
        String ownerId = GitHubIntegrationManager.normalizeOwnerId(headers.get("x-owner-id"));
        try {
            // System & Dashboard summary
            if ("GET".equals(method) && "/api/health".equals(path)) {
                return new JSONObject()
                    .put("ok", true)
                    .put("cache", mCache.getCacheStatistics())
                    .put("projects_count", mDb.listProjects(ownerId).size())
                    .put("builds_count", mDb.listBuildJobs(null, ownerId, 50).size())
                    .put("artifacts_count", mDb.listArtifacts(null, ownerId).size())
                    .put("active_builds", new JSONArray(mOrchestrator.getActiveBuildSnapshots()))
                    .put("service_running", ApkBuildForegroundService.isRunning())
                    .put("wake_lock_held", ApkBuildForegroundService.isWakeLockHeld());
            }

            // Templates
            if ("GET".equals(method) && "/api/templates".equals(path)) {
                return new JSONObject().put("ok", true).put("templates", mProjects.getTemplatesCatalog());
            }

            // Projects CRUD & Actions
            if ("GET".equals(method) && "/api/projects".equals(path)) {
                return new JSONObject().put("ok", true).put("projects", new JSONArray(mDb.listProjects(ownerId)));
            }
            if ("POST".equals(method) && "/api/projects".equals(path)) {
                JSONObject p = mProjects.createProject(
                    ownerId, body.optString("name", "MyAndroidApp"),
                    body.optString("package_name", ""), body.optString("language", "kotlin"),
                    body.optString("ui_framework", "xml"), body.optString("template_id", "kotlin_xml"),
                    body.optJSONObject("configuration")
                );
                return new JSONObject().put("ok", true).put("project", p);
            }
            if ("POST".equals(method) && "/api/projects/import-zip".equals(path)) {
                String zipPath = body.optString("zip_path", "").trim();
                String b64 = body.optString("zip_base64", "").trim();
                String name = body.optString("name", "ImportedApp");
                File zipFile;
                boolean temp = false;
                if (!b64.isEmpty()) {
                    zipFile = File.createTempFile("import_", ".zip", mContext.getCacheDir());
                    temp = true;
                    try (OutputStream fos = new BufferedOutputStream(new java.io.FileOutputStream(zipFile))) {
                        fos.write(Base64.decode(b64, Base64.DEFAULT));
                    }
                } else {
                    zipFile = new File(zipPath);
                }
                try {
                    JSONObject p = mProjects.importZipProject(ownerId, name, zipFile);
                    return new JSONObject().put("ok", true).put("project", p);
                } finally {
                    if (temp) {
                        //noinspection ResultOfMethodCallIgnored
                        zipFile.delete();
                    }
                }
            }
            if ("POST".equals(method) && "/api/projects/import-git".equals(path)) {
                JSONObject p = mProjects.importGitRepository(ownerId,
                    body.optString("name", "GitApp"), body.optString("git_url", ""));
                return new JSONObject().put("ok", true).put("project", p);
            }

            // Per-project routes: /api/projects/{id}/...
            if (path.startsWith("/api/projects/")) {
                String rest = path.substring("/api/projects/".length());
                int slash = rest.indexOf('/');
                String projId = slash >= 0 ? rest.substring(0, slash) : rest;
                String sub = slash >= 0 ? rest.substring(slash) : "";
                JSONObject proj = mDb.getProject(projId, ownerId);
                if (proj == null) return err(404, "Project not found: " + projId);
                File projDir = new File(proj.optString("source_location"));

                if ("GET".equals(method) && sub.isEmpty()) {
                    return new JSONObject().put("ok", true).put("project", proj);
                }
                if ("PUT".equals(method) && sub.isEmpty()) {
                    mProjects.updateProjectConfiguration(ownerId, projId,
                        body.optString("name", ""), body.optString("package_name", ""),
                        body.optJSONObject("configuration"));
                    return new JSONObject().put("ok", true).put("project", mDb.getProject(projId, ownerId));
                }
                if ("DELETE".equals(method) && sub.isEmpty()) {
                    mDb.deleteProject(projId, ownerId);
                    if (projDir.exists() && projDir.getAbsolutePath().startsWith(mProjects.getProjectsRoot().getAbsolutePath())) {
                        GlobalResourceCacheManager.deleteRecursively(projDir);
                    }
                    return new JSONObject().put("ok", true).put("deleted_id", projId);
                }
                if ("POST".equals(method) && "/duplicate".equals(sub)) {
                    String newName = body.optString("name", proj.optString("name") + " Copy");
                    return new JSONObject().put("ok", true).put("project", mProjects.duplicateProject(ownerId, projId, newName));
                }
                if ("GET".equals(method) && "/files".equals(sub)) {
                    return new JSONObject().put("ok", true).put("files", new JSONArray(mProjects.listProjectFiles(projDir)));
                }
                if ("GET".equals(method) && "/git-files".equals(sub)) {
                    return new JSONObject().put("ok", true).put("files", new JSONArray(mProjects.listAllProjectFilesForGit(projDir)));
                }
                if ("GET".equals(method) && "/file".equals(sub)) {
                    String rel = query.getOrDefault("path", "");
                    File f = mProjects.resolveSafeProjectFile(projDir, rel);
                    if (!f.isFile()) return err(404, "File not found: " + rel);
                    return new JSONObject().put("ok", true).put("path", rel)
                        .put("content", BuildRequirementDetector.readFileQuietly(f));
                }
                if ("POST".equals(method) && "/file".equals(sub)) {
                    String rel = body.optString("path", "");
                    File f = mProjects.resolveSafeProjectFile(projDir, rel);
                    ProjectManagerAndScaffolder.writeText(f, body.optString("content", ""));
                    return new JSONObject().put("ok", true).put("path", rel).put("bytes", f.length());
                }
                if ("DELETE".equals(method) && "/file".equals(sub)) {
                    String rel = query.getOrDefault("path", body.optString("path", ""));
                    File f = mProjects.resolveSafeProjectFile(projDir, rel);
                    GlobalResourceCacheManager.deleteRecursively(f);
                    return new JSONObject().put("ok", true).put("deleted", rel);
                }
                if ("POST".equals(method) && "/search".equals(sub)) {
                    String q = body.optString("query", "");
                    String rep = body.has("replace") && !body.isNull("replace") ? body.optString("replace") : null;
                    boolean caseSens = body.optBoolean("case_sensitive", false);
                    boolean useRegex = body.optBoolean("regex", false);
                    return new JSONObject().put("ok", true)
                        .put("hits", mProjects.searchInProject(projDir, q, rep, caseSens, useRegex));
                }

                if ("POST".equals(method) && "/analyze".equals(sub)) {
                    String bType = body.optString("build_type", "debug");
                    String fmt = body.optString("output_format", "apk");
                    JSONObject mf = BuildRequirementDetector.analyzeProject(projId, projDir, bType, fmt, mCache);
                    return new JSONObject().put("ok", true).put("manifest", mf);
                }
                if ("POST".equals(method) && "/analyze-crash".equals(sub)) {
                    String logText = body.optString("log_text", "");
                    String sourceType = body.optString("source", "runtime");
                    return CrashRecoveryAnalyzer.analyze(projDir, logText, sourceType);
                }
                if ("GET".equals(method) && "/build-scripts".equals(sub)) {
                    String bType = query.getOrDefault("build_type", "debug");
                    String fmt = query.getOrDefault("output_format", "apk");
                    return BuildScriptManager.buildDetectionSummary(projDir, bType, fmt);
                }
                if ("POST".equals(method) && "/build-scripts/trust".equals(sub)) {
                    return BuildScriptManager.trustAndConfigureScript(
                        projDir,
                        body.optString("script_path", ""),
                        body.optString("mode", "script"),
                        body.optString("script_args", ""),
                        body.optBoolean("approve", true)
                    );
                }
                if ("POST".equals(method) && "/build-scripts/revoke".equals(sub)) {
                    return BuildScriptManager.revokeScriptTrust(projDir, body.optString("script_path", ""));
                }
                if ("GET".equals(method) && "/preview".equals(sub)) {
                    JSONObject state = mLivePreview.buildLivePreviewState(ownerId, proj);
                    try {
                        state.put("preview_token", mPreviewToken);
                        JSONArray webEntries = state.optJSONArray("web_entries");
                        if (webEntries != null) {
                            for (int i = 0; i < webEntries.length(); i++) {
                                JSONObject entry = webEntries.optJSONObject(i);
                                if (entry != null) {
                                    String relName = entry.optString("name", "");
                                    if (!relName.isEmpty()) {
                                        entry.put("sandbox_url", buildScopedPreviewUrl(projId, mPreviewToken, relName));
                                    }
                                }
                            }
                        }
                    } catch (Exception ignored) {
                    }
                    return state;
                }
                if ("GET".equals(method) && "/preview/logcat".equals(sub)) {
                    String pkg = query.getOrDefault("package", proj.optString("package_name", ""));
                    JSONObject logRes = mLivePreview.readDeviceLogcat(pkg, 120);
                    String sbLogs = ApkSandboxRuntime.getLogs(projId);
                    if (!sbLogs.isEmpty()) {
                        logRes.put("sandbox_logs", sbLogs);
                        logRes.put("logs", "=== ZERO-INSTALL SANDBOX LOGS ===\n" + sbLogs + "\n=== DEVICE LOGCAT ===\n" + logRes.optString("logs", ""));
                    }
                    return logRes;
                }
                if ("POST".equals(method) && "/preview/clear-sandbox".equals(sub)) {
                    String pkg = body.optString("package_name", proj.optString("package_name", ""));
                    ApkSandboxRuntime.invalidateProjectSession(projId);
                    ApkSandboxRuntime.clearLogs(projId);
                    ApkSandboxRuntime.clearInlineBlocklist(mContext);
                    boolean cleared = ApkSandboxRuntime.clearSandboxData(mContext, pkg);
                    return new JSONObject().put("ok", true).put("cleared", cleared);
                }
                if ("POST".equals(method) && "/preview/adb-install".equals(sub)) {
                    return mLivePreview.tryAdbSilentInstallAndLaunch(ownerId, proj);
                }
            }

            // Build Pipeline APIs
            if ("POST".equals(method) && "/api/builds".equals(path)) {
                JSONObject buildOpts = null;
                if (body.has("build_mode") || body.has("script_path") || body.has("script_args")) {
                    buildOpts = new JSONObject();
                    if (body.has("build_mode")) buildOpts.put("build_mode", body.optString("build_mode", "gradle"));
                    if (body.has("script_path")) buildOpts.put("script_path", body.optString("script_path", ""));
                    if (body.has("script_args")) buildOpts.put("script_args", body.optString("script_args", ""));
                }
                return mOrchestrator.startBuildAsync(
                    ownerId,
                    body.optString("project_id", ""),
                    body.optString("build_type", "debug"),
                    body.optString("output_format", "apk"),
                    buildOpts
                );
            }
            if ("GET".equals(method) && "/api/builds".equals(path)) {
                String pid = query.getOrDefault("project_id", "");
                return new JSONObject().put("ok", true)
                    .put("builds", new JSONArray(mDb.listBuildJobs(pid.isEmpty() ? null : pid, ownerId, 50)));
            }
            if ("GET".equals(method) && "/api/builds/active".equals(path)) {
                return new JSONObject()
                    .put("ok", true)
                    .put("active_builds", new JSONArray(mOrchestrator.getActiveBuildSnapshots()))
                    .put("service_running", ApkBuildForegroundService.isRunning())
                    .put("wake_lock_held", ApkBuildForegroundService.isWakeLockHeld())
                    .put("gradle_daemon_running", TurboBuildAccelerator.isGradleDaemonRunning())
                    .put("turbo_config", mOrchestrator.getTurboConfig().toJson());
            }
            if ("POST".equals(method) && "/api/builds/stop-daemon".equals(path)) {
                File projDir = null;
                String pid = body.optString("project_id", "").trim();
                if (!pid.isEmpty()) {
                    JSONObject pObj = mDb.getProject(pid, ownerId);
                    if (pObj != null) {
                        File cand = new File(pObj.optString("source_location", ""));
                        if (cand.isDirectory()) projDir = cand;
                    }
                }
                return mOrchestrator.stopGradleDaemons(projDir);
            }
            if ("POST".equals(method) && "/api/builds/clear-history".equals(path)) {
                return mOrchestrator.clearAllBuildHistoryAndArtifacts(ownerId, mSigning);
            }
            if (path.startsWith("/api/builds/")) {
                String rest = path.substring("/api/builds/".length());
                int slash = rest.indexOf('/');
                String bId = slash >= 0 ? rest.substring(0, slash) : rest;
                String sub = slash >= 0 ? rest.substring(slash) : "";
                if ("GET".equals(method) && sub.isEmpty()) {
                    JSONObject job = mDb.getBuildJob(bId);
                    if (job == null) return err(404, "Build job not found");
                    return new JSONObject().put("ok", true).put("build", job);
                }
                if ("GET".equals(method) && "/logs".equals(sub)) {
                    JSONObject job = mDb.getBuildJob(bId);
                    String fullLog = mOrchestrator.readBuildLog(bId);
                    String errSummary = job != null ? job.optString("error_summary", "") : "";
                    String status = job != null ? job.optString("status", "") : "";
                    String whatWentWrong = ApkBuildOrchestrator.extractWhatWentWrong(fullLog, errSummary);
                    return new JSONObject()
                        .put("ok", true)
                        .put("build_job_id", bId)
                        .put("status", status)
                        .put("error_summary", errSummary)
                        .put("what_went_wrong", whatWentWrong)
                        .put("logs", fullLog);
                }
                if ("POST".equals(method) && "/cancel".equals(sub)) {
                    return new JSONObject().put("ok", mOrchestrator.cancelBuild(bId));
                }
            }

            // Global Resource Cache & Resource Manager APIs
            if ("GET".equals(method) && "/api/resources/status".equals(path)) {
                return new JSONObject().put("ok", true).put("stats", mCache.getCacheStatistics());
            }
            if ("GET".equals(method) && "/api/resources".equals(path)) {
                String type = query.getOrDefault("type", "");
                return new JSONObject().put("ok", true)
                    .put("stats", mCache.getCacheStatistics())
                    .put("resources", new JSONArray(mDb.listCacheResources(type.isEmpty() ? null : type)))
                    .put("downloads", new JSONArray(mDb.listDownloadJobs(40)));
            }
            if ("POST".equals(method) && "/api/resources/cleanup-plan".equals(path)) {
                long targetMb = body.optLong("target_mb", 0L);
                return new JSONObject().put("ok", true)
                    .put("plan", mCache.analyzeCleanupRecommendation(targetMb * 1024L * 1024L));
            }
            if ("POST".equals(method) && "/api/resources/cleanup".equals(path)) {
                long targetMb = body.optLong("target_mb", 0L);
                return mCache.runLruCleanup(targetMb * 1024L * 1024L);
            }
            if (path.startsWith("/api/resources/")) {
                String rest = path.substring("/api/resources/".length());
                int slash = rest.indexOf('/');
                String rId = slash >= 0 ? rest.substring(0, slash) : rest;
                String sub = slash >= 0 ? rest.substring(slash) : "";
                if ("POST".equals(method) && "/verify".equals(sub)) {
                    return mCache.verifyCachedResource(rId);
                }
                if ("POST".equals(method) && "/pin".equals(sub)) {
                    boolean pin = body.optBoolean("pinned", true);
                    mDb.setCacheResourcePinned(rId, pin);
                    return new JSONObject().put("ok", true).put("id", rId).put("pinned", pin);
                }
                if ("DELETE".equals(method) && sub.isEmpty()) {
                    return mCache.removeCacheResource(rId, body.optBoolean("force", false));
                }
            }

            // Artifacts & APK Exports (List, Rename, Delete)
            if ("GET".equals(method) && "/api/artifacts".equals(path)) {
                String pid = query.getOrDefault("project_id", "");
                return new JSONObject().put("ok", true)
                    .put("artifacts", new JSONArray(mDb.listArtifacts(pid.isEmpty() ? null : pid, ownerId)));
            }
            if (path.startsWith("/api/artifacts/")) {
                String rest = path.substring("/api/artifacts/".length());
                int slash = rest.indexOf('/');
                String artId = slash >= 0 ? rest.substring(0, slash) : rest;
                String sub = slash >= 0 ? rest.substring(slash) : "";
                if ("GET".equals(method) && sub.isEmpty()) {
                    JSONObject art = mDb.getArtifact(artId, ownerId);
                    if (art == null) return err(404, "Artifact not found");
                    return new JSONObject().put("ok", true).put("artifact", art);
                }
                if ("GET".equals(method) && "/analyze".equals(sub)) {
                    JSONObject art = mDb.getArtifact(artId, ownerId);
                    if (art == null) return err(404, "Artifact not found");
                    File f = new File(art.optString("storage_location", ""));
                    if (!f.isFile()) return err(404, "Artifact file missing on disk");
                    JSONObject freshMeta = mSigning.analyzeArtifact(f, art.optString("artifact_type", "apk"));
                    return new JSONObject()
                        .put("ok", true)
                        .put("artifact_id", artId)
                        .put("metadata", freshMeta)
                        .put("quality_report", freshMeta.optJSONObject("quality_report"));
                }
                if (("POST".equals(method) && "/rename".equals(sub)) || ("PUT".equals(method) && sub.isEmpty())) {
                    String newName = body.optString("name", body.optString("file_name", ""));
                    JSONObject renamed = mSigning.renameArtifact(artId, ownerId, newName);
                    return new JSONObject().put("ok", true).put("artifact", renamed);
                }
                if ("DELETE".equals(method) && sub.isEmpty()) {
                    return mSigning.deleteArtifact(artId, ownerId);
                }
            }

            // Signing Manager (disk-backed & isolated per owner & project)
            if ("GET".equals(method) && "/api/signing".equals(path)) {
                return new JSONObject().put("ok", true)
                    .put("configs", new JSONArray(mSigning.listSigningConfigs(ownerId)));
            }
            if ("POST".equals(method) && "/api/signing/generate".equals(path)) {
                JSONObject sc = mSigning.generateKeystore(
                    ownerId,
                    body.optString("project_id", ""),
                    body.optString("key_alias", "release"),
                    body.optString("store_password", ""),
                    body.optString("key_password", ""),
                    body.optString("common_name", "Android Developer"),
                    body.optString("organization", "GitForge Studio"),
                    body.optInt("validity_years", 25)
                );
                return new JSONObject().put("ok", true).put("config", sc);
            }
            if ("POST".equals(method) && "/api/signing/upload".equals(path)) {
                byte[] bytes = Base64.decode(body.optString("keystore_base64", ""), Base64.DEFAULT);
                JSONObject sc = mSigning.uploadKeystore(
                    ownerId,
                    body.optString("project_id", ""),
                    body.optString("file_name", "release.p12"),
                    bytes,
                    body.optString("key_alias", "release"),
                    body.optString("store_password", ""),
                    body.optString("key_password", "")
                );
                return new JSONObject().put("ok", true).put("config", sc);
            }
            if ("POST".equals(method) && path.startsWith("/api/signing/") && path.endsWith("/assign")) {
                String ksId = path.substring("/api/signing/".length(), path.length() - "/assign".length());
                JSONObject sc = mSigning.assignKeystoreToProject(ksId, ownerId, body.optString("project_id", ""));
                return new JSONObject().put("ok", true).put("config", sc);
            }
            if ("DELETE".equals(method) && path.startsWith("/api/signing/")) {
                String ksId = path.substring("/api/signing/".length());
                return new JSONObject().put("ok", mSigning.deleteKeystore(ksId, ownerId));
            }

            // AI Assistant — Multi-Provider Config, Auto-Detect, Model Fetch & Coding/Fix Agent
            if ("GET".equals(method) && "/api/ai/config".equals(path)) {
                return mAiEngine.getPublicAiConfig(ownerId);
            }
            if ("POST".equals(method) && "/api/ai/config".equals(path)) {
                return mAiEngine.saveAiConfig(ownerId, body);
            }
            if ("POST".equals(method) && "/api/ai/disconnect".equals(path)) {
                return mAiEngine.disconnectAiConfig(ownerId);
            }
            if ("POST".equals(method) && "/api/ai/detect-models".equals(path)) {
                return mAiEngine.detectAndFetchModels(ownerId, body);
            }
            // Modular Android Skill Packs Catalog for AI Agent
            if ("GET".equals(method) && "/api/ai/skills".equals(path)) {
                return new JSONObject()
                    .put("ok", true)
                    .put("skills", AiAndroidSkillRegistry.getCatalogJson())
                    .put("max_auto_skills", AiAndroidSkillRegistry.MAX_AUTO_SKILLS)
                    .put("max_explicit_skills", AiAndroidSkillRegistry.MAX_EXPLICIT_SKILLS);
            }

            // Claude Code-style Interactive Agentic Loop APIs (SQLite-persisted sessions, audit log & turn budgets)
            if ("GET".equals(method) && "/api/ai/agent/session".equals(path)) {
                return mAiAgent.getOrCreateSessionState(
                    ownerId,
                    query.getOrDefault("session_id", ""),
                    query.getOrDefault("project_id", "")
                );
            }
            if ("GET".equals(method) && "/api/ai/agent/sessions".equals(path)) {
                int lim = 30;
                try { lim = Integer.parseInt(query.getOrDefault("limit", "30")); } catch (NumberFormatException ignored) {}
                return mAiAgent.listSessions(ownerId, query.getOrDefault("project_id", ""), lim);
            }
            if ("DELETE".equals(method) && path.startsWith("/api/ai/agent/sessions/")) {
                String delSid = path.substring("/api/ai/agent/sessions/".length());
                return mAiAgent.deleteSession(ownerId, delSid);
            }
            if ("GET".equals(method) && "/api/ai/agent/audit".equals(path)) {
                int lim = 80;
                try { lim = Integer.parseInt(query.getOrDefault("limit", "80")); } catch (NumberFormatException ignored) {}
                return mAiAgent.listAuditLogs(ownerId, query.getOrDefault("session_id", ""), lim);
            }
            if ("POST".equals(method) && "/api/ai/agent/send".equals(path)) {
                String bId = body.optString("build_job_id", "");
                if (body.optString("build_log", "").isEmpty() && !bId.isEmpty()) {
                    body.put("build_log", mOrchestrator.readBuildLog(bId));
                }
                return mAiAgent.startUserTurnAsync(ownerId, body);
            }
            if ("POST".equals(method) && "/api/ai/agent/approve".equals(path)) {
                return mAiAgent.resolveApproval(
                    ownerId,
                    body.optString("session_id", ""),
                    body.optString("approval_id", ""),
                    body.optBoolean("approve", false)
                );
            }
            if ("POST".equals(method) && "/api/ai/agent/cancel".equals(path)) {
                return mAiAgent.cancelSession(ownerId, body.optString("session_id", ""));
            }
            if ("POST".equals(method) && "/api/ai/agent/rollback".equals(path)) {
                return mAiAgent.rollbackTurnCheckpoint(
                    ownerId,
                    body.optString("session_id", ""),
                    body.optString("patch_batch_id", "")
                );
            }
            if ("POST".equals(method) && "/api/ai/agent/reset".equals(path)) {
                return mAiAgent.resetSession(
                    ownerId,
                    body.optString("session_id", ""),
                    body.optString("project_id", "")
                );
            }
            if ("POST".equals(method) && "/api/ai/generate".equals(path)) {
                return mAiEngine.generateAppFromPrompt(
                    ownerId,
                    body.optString("prompt", ""),
                    body.optString("language", ""),
                    null,
                    body.optString("model_id", "")
                );
            }
            if ("POST".equals(method) && "/api/ai/diagnose".equals(path)) {
                String log = body.optString("build_log", "");
                String bId = body.optString("build_job_id", "");
                if (log.isEmpty() && !bId.isEmpty()) log = mOrchestrator.readBuildLog(bId);
                return mAiEngine.diagnoseBuildLog(log);
            }

            // Settings
            if ("GET".equals(method) && "/api/settings".equals(path)) {
                SharedPreferences sp = mContext.getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE);
                return new JSONObject()
                    .put("ok", true)
                    .put("theme", sp.getString("theme", "dark"))
                    .put("bg_color", getEffectiveBackgroundColorHex(mContext))
                    .put("line_color", getEffectiveLineColorHex(mContext))
                    .put("border_color", getEffectiveBorderColorHex(mContext))
                    .put("glow_intensity", getEffectiveGlowIntensity(mContext))
                    .put("max_cache_mb", sp.getLong("max_cache_mb", 8192L))
                    .put("prefer_offline", sp.getBoolean("prefer_offline", true))
                    .put("build_timeout_sec", sp.getLong("build_timeout_sec", 1800L))
                    .put("turbo_warm_daemon", sp.getBoolean("turbo_warm_daemon", true))
                    .put("turbo_parallel", sp.getBoolean("turbo_parallel", true))
                    .put("turbo_config_cache", sp.getBoolean("turbo_config_cache", true))
                    .put("turbo_asset_hot_repackage", sp.getBoolean("turbo_asset_hot_repackage", true))
                    .put("ai_max_steps_per_turn", sp.getInt("ai_max_steps_per_turn", AiAgentOrchestrator.DEFAULT_MAX_STEPS_PER_TURN))
                    .put("ai_max_tokens_per_turn", sp.getInt("ai_max_tokens_per_turn", AiAgentOrchestrator.DEFAULT_MAX_TOKENS_PER_TURN))
                    .put("gradle_daemon_running", TurboBuildAccelerator.isGradleDaemonRunning())
                    .put("ai_connected", mAiEngine.hasConfiguredApiKey(ownerId))
                    .put("cache_root", mCache.getCacheRoot().getAbsolutePath())
                    .put("projects_root", mProjects.getProjectsRoot().getAbsolutePath());
            }
            if ("POST".equals(method) && "/api/settings".equals(path)) {
                SharedPreferences.Editor ed = mContext.getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE).edit();
                if (body.has("theme")) ed.putString("theme", body.optString("theme", "dark"));
                if (body.has("bg_color")) {
                    String c = body.optString("bg_color", "").trim();
                    if (c.isEmpty()) ed.remove("bg_color");
                    else if (c.matches("^#[0-9a-fA-F]{6}$")) ed.putString("bg_color", c.toUpperCase(Locale.US));
                }
                if (body.has("line_color")) {
                    String c = body.optString("line_color", "").trim();
                    if (c.isEmpty()) ed.remove("line_color");
                    else if (c.matches("^#[0-9a-fA-F]{6}$")) ed.putString("line_color", c.toUpperCase(Locale.US));
                }
                if (body.has("border_color")) {
                    String c = body.optString("border_color", "").trim();
                    if (c.isEmpty()) ed.remove("border_color");
                    else if (c.matches("^#[0-9a-fA-F]{6}$")) ed.putString("border_color", c.toUpperCase(Locale.US));
                }
                if (body.has("glow_intensity")) {
                    ed.putInt("glow_intensity", Math.max(0, Math.min(100, body.optInt("glow_intensity", 65))));
                }
                if (body.has("max_cache_mb")) ed.putLong("max_cache_mb", Math.max(256L, body.optLong("max_cache_mb", 8192L)));
                if (body.has("prefer_offline")) ed.putBoolean("prefer_offline", body.optBoolean("prefer_offline", true));
                if (body.has("build_timeout_sec")) ed.putLong("build_timeout_sec", Math.max(60L, body.optLong("build_timeout_sec", 1800L)));
                if (body.has("turbo_warm_daemon")) ed.putBoolean("turbo_warm_daemon", body.optBoolean("turbo_warm_daemon", true));
                if (body.has("turbo_parallel")) ed.putBoolean("turbo_parallel", body.optBoolean("turbo_parallel", true));
                if (body.has("turbo_config_cache")) ed.putBoolean("turbo_config_cache", body.optBoolean("turbo_config_cache", true));
                if (body.has("turbo_asset_hot_repackage")) ed.putBoolean("turbo_asset_hot_repackage", body.optBoolean("turbo_asset_hot_repackage", true));
                if (body.has("ai_max_steps_per_turn")) ed.putInt("ai_max_steps_per_turn", Math.max(1, Math.min(30, body.optInt("ai_max_steps_per_turn", AiAgentOrchestrator.DEFAULT_MAX_STEPS_PER_TURN))));
                if (body.has("ai_max_tokens_per_turn")) {
                    int mt = body.optInt("ai_max_tokens_per_turn", AiAgentOrchestrator.DEFAULT_MAX_TOKENS_PER_TURN);
                    ed.putInt("ai_max_tokens_per_turn", mt <= 0 ? 0 : Math.max(2000, Math.min(500_000, mt)));
                }
                ed.apply();
                applySavedSettings();
                return new JSONObject().put("ok", true);
            }

            // GitHub Integration APIs (all server-side, isolated per owner_id)
            if ("GET".equals(method) && "/api/github/sync".equals(path)) {
                JSONObject qBody = new JSONObject();
                qBody.put("project_id", query.getOrDefault("project_id", ""));
                qBody.put("auto_detect", !"false".equalsIgnoreCase(query.getOrDefault("auto_detect", "true")));
                qBody.put("force_detect_repo", "true".equalsIgnoreCase(query.getOrDefault("force_detect_repo", "false")));
                return mGitHub.syncWorkspace(ownerId, qBody);
            }
            if ("POST".equals(method) && "/api/github/sync".equals(path)) {
                return mGitHub.syncWorkspace(ownerId, body);
            }
            if ("GET".equals(method) && "/api/github/config".equals(path)) {
                return mGitHub.getPublicConfig(ownerId);
            }
            if ("POST".equals(method) && "/api/github/config".equals(path)) {
                return mGitHub.saveConfig(ownerId, body);
            }
            if ("POST".equals(method) && "/api/github/disconnect".equals(path)) {
                return mGitHub.disconnect(ownerId);
            }
            if ("POST".equals(method) && "/api/github/test".equals(path)) {
                return mGitHub.testConnection(ownerId, body);
            }
            if ("GET".equals(method) && "/api/github/repos".equals(path)) {
                return mGitHub.listRepositories(ownerId, query.getOrDefault("q", ""));
            }
            if ("GET".equals(method) && "/api/github/repo".equals(path)) {
                return mGitHub.getRepositoryDetails(
                    ownerId,
                    query.getOrDefault("owner", ""),
                    query.getOrDefault("repo", ""),
                    query.getOrDefault("branch", "")
                );
            }

            if ("GET".equals(method) && "/api/github/commits".equals(path)) {
                int perPage = 25;
                try {
                    perPage = Integer.parseInt(query.getOrDefault("per_page", "25"));
                } catch (NumberFormatException ignored) {
                }
                return mGitHub.listCommits(
                    ownerId,
                    query.getOrDefault("owner", ""),
                    query.getOrDefault("repo", ""),
                    query.getOrDefault("branch", ""),
                    perPage
                );
            }
            if ("POST".equals(method) && "/api/github/commit".equals(path)) {
                if (body.optBoolean("sync", false)) {
                    return mGitHub.commitAndPushSynchronously(ownerId, body);
                }
                return mGitHub.startCommitAndPushAsync(ownerId, body);
            }
            if ("GET".equals(method) && path.startsWith("/api/github/push-jobs/")) {
                String jobId = path.substring("/api/github/push-jobs/".length());
                JSONObject job = mGitHub.getPushJob(ownerId, jobId);
                if (job == null) return err(404, "GitHub push job not found");
                return job;
            }

            // Full Two-Way Local Git Workflow APIs (status, visual diff, fetch, pull --rebase, branch, stash)
            if (path.startsWith("/api/git/")) {
                String pid = "GET".equals(method)
                    ? query.getOrDefault("project_id", "").trim()
                    : body.optString("project_id", "").trim();
                JSONObject projObj = !pid.isEmpty() ? mDb.getProject(pid, ownerId) : null;
                if (projObj == null) return err(404, "Project not found for Git operation: " + pid);
                File projDir = new File(projObj.optString("source_location", ""));
                String remoteUrl = mGitHub.resolveConfiguredRemoteHttpsUrl(ownerId);
                String patToken = mGitHub.getDecryptedTokenForLocalGit(ownerId);

                if ("GET".equals(method) && "/api/git/status".equals(path)) {
                    return mLocalGit.getWorkspaceStatus(projDir, remoteUrl);
                }
                if ("GET".equals(method) && "/api/git/diff".equals(path)) {
                    return mLocalGit.getFileDiff(projDir, query.getOrDefault("path", ""));
                }
                if ("POST".equals(method) && "/api/git/fetch".equals(path)) {
                    return mLocalGit.fetchRemote(projDir, patToken, remoteUrl);
                }
                if ("POST".equals(method) && "/api/git/pull".equals(path)) {
                    return mLocalGit.pullFromRemote(
                        projDir, patToken, remoteUrl,
                        body.optString("branch", ""),
                        body.optBoolean("rebase", true)
                    );
                }
                if ("POST".equals(method) && "/api/git/branch".equals(path)) {
                    return mLocalGit.checkoutOrCreateBranch(
                        projDir, remoteUrl,
                        body.optString("branch", ""),
                        body.optBoolean("create", false)
                    );
                }
                if ("POST".equals(method) && "/api/git/stash".equals(path)) {
                    return mLocalGit.runStashAction(
                        projDir, remoteUrl,
                        body.optString("action", "push"),
                        body.optString("message", ""),
                        body.optBoolean("include_untracked", true),
                        body.optString("stash_ref", "")
                    );
                }
            }

            // PRoot Linux Distro Manager & Embedded Termux:X11 Desktop APIs
            if ("GET".equals(method) && "/api/proot/distros".equals(path)) {
                return mProot.buildDistrosAndAppsPayload(query.getOrDefault("target_distro", ""));
            }
            if ("GET".equals(method) && "/api/proot/logs".equals(path)) {
                return mProot.getLogsJson();
            }
            if ("POST".equals(method) && "/api/proot/logs/clear".equals(path)) {
                mProot.clearLogs();
                return new JSONObject().put("ok", true);
            }
            if ("POST".equals(method) && "/api/proot/bootstrap".equals(path)) {
                return mProot.startBootstrapAsync();
            }
            if ("POST".equals(method) && "/api/proot/install".equals(path)) {
                return mProot.startInstallDistroAsync(
                    body.optString("alias", body.optString("image", "")),
                    body.optString("custom_name", ""),
                    body.optBoolean("setup_desktop", false),
                    body.optString("desktop", ProotDesktopPreset.DE_XFCE)
                );
            }
            if ("POST".equals(method) && "/api/proot/desktop/setup".equals(path)) {
                return mProot.startSetupDesktopAsync(
                    body.optString("alias", ""),
                    body.optString("desktop", ProotDesktopPreset.DE_XFCE)
                );
            }
            if ("POST".equals(method) && "/api/proot/desktop/launch".equals(path)) {
                return mProot.startLaunchDesktopAsync(
                    body.optString("alias", ""),
                    body.optString("desktop", ProotDesktopPreset.DE_XFCE),
                    body.optString("gpu", ProotDesktopPreset.GPU_SOFTWARE),
                    body.optBoolean("audio", true)
                );
            }
            if ("POST".equals(method) && "/api/proot/desktop/stop".equals(path)) {
                return mProot.startStopDaemonsAsync();
            }
            if ("POST".equals(method) && "/api/proot/apps/install".equals(path)) {
                return mProot.startInstallAppAsync(
                    body.optString("alias", ""),
                    body.optString("app_id", "")
                );
            }
            if ("POST".equals(method) && "/api/proot/backup".equals(path)) {
                return mProot.startBackupDistroAsync(body.optString("alias", ""));
            }
            if ("POST".equals(method) && "/api/proot/restore".equals(path)) {
                return mProot.startRestoreDistroAsync(body.optString("backup", ""));
            }

            if ("POST".equals(method) && "/api/proot/reset".equals(path)) {
                return mProot.startResetDistroAsync(body.optString("alias", ""));
            }
            if ("POST".equals(method) && "/api/proot/cancel".equals(path)) {
                return mProot.cancelActiveTask();
            }
            if ("DELETE".equals(method) && path.startsWith("/api/proot/")) {
                String alias = path.substring("/api/proot/".length());
                return mProot.startRemoveDistroAsync(alias);
            }

            return err(404, "Unknown API route: " + method + " " + path);
        } catch (GitHubIntegrationManager.GitHubApiException ghe) {
            try {
                return new JSONObject()
                    .put("ok", false)
                    .put("_http_status", ghe.httpStatus)
                    .put("error_code", ghe.errorCode)
                    .put("error", ghe.getMessage());
            } catch (Exception ignored) {
                return err(ghe.httpStatus, ghe.getMessage());
            }
        } catch (IllegalArgumentException iae) {
            return err(400, iae.getMessage() != null ? iae.getMessage() : "Invalid request");
        } catch (Exception e) {
            return err(500, e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
        }
    }

    private void serveArtifactDownload(@NonNull OutputStream out, @NonNull String artifactId, @NonNull String allowOrigin) throws IOException {
        JSONObject art = mDb.getArtifact(artifactId, ApkBuilderDatabaseHelper.DEFAULT_OWNER_ID);
        if (art == null) {
            writeJson(out, 404, err(404, "Artifact not found"), allowOrigin);
            return;
        }
        File f = new File(art.optString("storage_location"));
        if (!f.isFile()) {
            writeJson(out, 404, err(404, "Artifact file missing on disk"), allowOrigin);
            return;
        }
        streamFileDownload(out, f, "application/vnd.android.package-archive", allowOrigin);
    }

    private void serveProjectPreviewAsset(@NonNull OutputStream out, @NonNull String projectId, @NonNull String relAsset,
                                          @NonNull String allowOrigin, boolean setPreviewCookie) throws IOException {
        JSONObject proj = mDb.getProject(projectId, ApkBuilderDatabaseHelper.DEFAULT_OWNER_ID);
        if (proj == null) {
            writeResponse(out, 404, "Not Found", "text/plain", "Project not found".getBytes(StandardCharsets.UTF_8), allowOrigin, null);
            return;
        }
        File projDir = new File(proj.optString("source_location", ""));
        File assetFile = mLivePreview.resolvePreviewAssetFile(projDir, relAsset);
        if (assetFile == null || !assetFile.isFile()) {
            writeResponse(out, 404, "Not Found", "text/plain", "Preview asset not found".getBytes(StandardCharsets.UTF_8), allowOrigin, null);
            return;
        }
        String lower = assetFile.getName().toLowerCase(Locale.US);
        String mime = lower.endsWith(".html") ? "text/html; charset=utf-8"
            : (lower.endsWith(".css") ? "text/css; charset=utf-8"
            : (lower.endsWith(".js") ? "application/javascript; charset=utf-8"
            : (lower.endsWith(".json") ? "application/json; charset=utf-8"
            : (lower.endsWith(".svg") ? "image/svg+xml"
            : (lower.endsWith(".png") ? "image/png"
            : (lower.endsWith(".jpg") || lower.endsWith(".jpeg") ? "image/jpeg"
            : (lower.endsWith(".webp") ? "image/webp" : "application/octet-stream")))))));
        StringBuilder hdr = new StringBuilder();
        hdr.append("HTTP/1.1 200 OK\r\n");
        hdr.append("Content-Type: ").append(mime).append("\r\n");
        hdr.append("Content-Length: ").append(assetFile.length()).append("\r\n");
        hdr.append("Cache-Control: no-store\r\n");
        hdr.append("X-Content-Type-Options: nosniff\r\n");
        hdr.append("X-Frame-Options: SAMEORIGIN\r\n");
        hdr.append("Vary: Origin\r\n");
        if (allowOrigin != null && !allowOrigin.isEmpty()) {
            hdr.append("Access-Control-Allow-Origin: ").append(allowOrigin).append("\r\n");
        }
        if (setPreviewCookie) {
            hdr.append("Set-Cookie: ").append(COOKIE_PREVIEW_TOKEN).append("=").append(mSessionToken)
                .append("; HttpOnly; SameSite=Strict; Path=/api/projects/\r\n");
        }
        hdr.append("Connection: close\r\n\r\n");
        out.write(hdr.toString().getBytes(StandardCharsets.UTF_8));
        byte[] buf = new byte[16384];
        try (InputStream is = new BufferedInputStream(new FileInputStream(assetFile))) {
            int n;
            while ((n = is.read(buf)) > 0) out.write(buf, 0, n);
        }
        out.flush();
    }

    private void serveProjectZipDownload(@NonNull OutputStream out, @NonNull String projectId, @NonNull String allowOrigin) throws IOException {
        JSONObject proj = mDb.getProject(projectId, ApkBuilderDatabaseHelper.DEFAULT_OWNER_ID);
        if (proj == null) {
            writeJson(out, 404, err(404, "Project not found"), allowOrigin);
            return;
        }
        File dir = new File(proj.optString("source_location"));
        String safeName = proj.optString("name", "project").replaceAll("[^A-Za-z0-9._-]", "_");
        File tmpZip = new File(mContext.getCacheDir(), safeName + "-source.zip");
        mProjects.exportProjectSourceZip(dir, tmpZip);
        try {
            streamFileDownload(out, tmpZip, "application/zip", allowOrigin);
        } finally {
            //noinspection ResultOfMethodCallIgnored
            tmpZip.delete();
        }
    }

    @NonNull
    public static String sanitizeDownloadFilename(@Nullable String rawName) {
        if (rawName == null) return "download.bin";
        String cleaned = rawName.replaceAll("[\\r\\n\\t\"\\\\/\\x00-\\x1F\\x7F]", "_").trim();
        while (cleaned.startsWith(".")) cleaned = cleaned.substring(1);
        return cleaned.isEmpty() ? "download.bin" : cleaned;
    }

    private void streamFileDownload(@NonNull OutputStream out, @NonNull File file, @NonNull String mime,
                                    @NonNull String allowOrigin) throws IOException {
        String safeFilename = sanitizeDownloadFilename(file.getName());
        String hdr = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: " + mime + "\r\n" +
            "Content-Disposition: attachment; filename=\"" + safeFilename + "\"\r\n" +
            "Content-Length: " + file.length() + "\r\n" +
            "X-Content-Type-Options: nosniff\r\n" +
            "Vary: Origin\r\n" +
            "Access-Control-Allow-Origin: " + allowOrigin + "\r\n\r\n";
        out.write(hdr.getBytes(StandardCharsets.UTF_8));
        byte[] buf = new byte[16384];
        try (InputStream is = new BufferedInputStream(new FileInputStream(file))) {
            int n;
            while ((n = is.read(buf)) > 0) out.write(buf, 0, n);
        }
        out.flush();
    }

    private void serveStaticAsset(@NonNull OutputStream out, @NonNull String path, @NonNull String allowOrigin) throws IOException {
        String rel = "/".equals(path) || path.isEmpty() ? "index.html" : path.replaceAll("^/+", "");
        if (rel.contains("..") || rel.contains("\\") || rel.indexOf('\0') >= 0) {
            writeResponse(out, 403, "Forbidden", "text/plain", "Forbidden".getBytes(StandardCharsets.UTF_8), allowOrigin, null);
            return;
        }
        AssetManager am = mContext.getAssets();
        try (InputStream is = am.open(ASSET_ROOT + "/" + rel)) {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) baos.write(buf, 0, n);
            writeResponse(out, 200, "OK", guessMime(rel), baos.toByteArray(), allowOrigin, null);
        } catch (IOException e) {
            writeResponse(out, 404, "Not Found", "text/plain", ("Not Found: " + rel).getBytes(StandardCharsets.UTF_8), allowOrigin, null);
        }
    }

    private static void writeJson(@NonNull OutputStream out, int code, @NonNull JSONObject obj,
                                  @Nullable String allowOrigin) throws IOException {
        byte[] data = obj.toString().getBytes(StandardCharsets.UTF_8);
        writeResponse(out, code, code >= 400 ? "Error" : "OK", "application/json; charset=utf-8", data, allowOrigin, null);
    }

    private static void writeResponse(@NonNull OutputStream out, int code, @NonNull String reason,
                                      @NonNull String contentType, @NonNull byte[] body,
                                      @Nullable String allowOrigin, @Nullable String extraHeaders) throws IOException {
        StringBuilder hdr = new StringBuilder();
        hdr.append("HTTP/1.1 ").append(code).append(" ").append(reason).append("\r\n");
        hdr.append("Content-Type: ").append(contentType).append("\r\n");
        hdr.append("Content-Length: ").append(body.length).append("\r\n");
        hdr.append("Cache-Control: no-store\r\n");
        hdr.append("X-Content-Type-Options: nosniff\r\n");
        hdr.append("X-Frame-Options: SAMEORIGIN\r\n");
        hdr.append("Content-Security-Policy: ").append(STUDIO_CSP_HEADER).append("\r\n");
        hdr.append("Vary: Origin\r\n");
        if (allowOrigin != null && !allowOrigin.isEmpty()) {
            hdr.append("Access-Control-Allow-Origin: ").append(allowOrigin).append("\r\n");
            hdr.append("Access-Control-Allow-Methods: GET, POST, PUT, DELETE, OPTIONS\r\n");
            hdr.append("Access-Control-Allow-Headers: Content-Type, ").append(HEADER_AUTH_TOKEN).append(", Authorization, X-Owner-Id\r\n");
        }
        if (extraHeaders != null && !extraHeaders.isEmpty()) {
            hdr.append(extraHeaders);
        }
        hdr.append("Connection: close\r\n\r\n");
        out.write(hdr.toString().getBytes(StandardCharsets.UTF_8));
        out.write(body);
        out.flush();
    }

    @NonNull
    private static JSONObject err(int status, @NonNull String message) {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", false);
            o.put("_http_status", status);
            o.put("error", message);
        } catch (Exception ignored) {
        }
        return o;
    }

    private static final class HeaderTooLargeException extends IOException {
        HeaderTooLargeException(String msg) {
            super(msg);
        }
    }

    @Nullable
    private static String readLine(@NonNull InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') break;
            if (b != '\r') {
                if (baos.size() >= MAX_HEADER_LINE_BYTES) {
                    throw new HeaderTooLargeException("HTTP header line exceeds " + MAX_HEADER_LINE_BYTES + " bytes");
                }
                baos.write(b);
            }
        }
        if (b == -1 && baos.size() == 0) return null;
        return new String(baos.toByteArray(), StandardCharsets.UTF_8);
    }

    @NonNull
    private static byte[] readExactly(@NonNull InputStream in, int length) throws IOException {
        byte[] buf = new byte[length];
        int off = 0;
        while (off < length) {
            int n = in.read(buf, off, length - off);
            if (n < 0) break;
            off += n;
        }
        return buf;
    }

    private static void parseQuery(@NonNull String qs, @NonNull Map<String, String> map) {
        for (String pair : qs.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                try {
                    String k = URLDecoder.decode(pair.substring(0, eq), "UTF-8");
                    String v = URLDecoder.decode(pair.substring(eq + 1), "UTF-8");
                    map.put(k, v);
                } catch (Exception ignored) {
                }
            }
        }
    }

    @NonNull
    public static String guessMime(@NonNull String path) {
        String low = path.toLowerCase(Locale.US);
        if (low.endsWith(".html")) return "text/html; charset=utf-8";
        if (low.endsWith(".css")) return "text/css; charset=utf-8";
        if (low.endsWith(".js") || low.endsWith(".mjs")) return "application/javascript; charset=utf-8";
        if (low.endsWith(".json")) return "application/json; charset=utf-8";
        if (low.endsWith(".svg")) return "image/svg+xml";
        if (low.endsWith(".png")) return "image/png";
        if (low.endsWith(".webp")) return "image/webp";
        if (low.endsWith(".ico")) return "image/x-icon";
        return "application/octet-stream";
    }
}
