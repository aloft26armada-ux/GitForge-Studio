package com.termux.app.apkbuilder;

import android.content.Context;
import android.util.Base64;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.termux.TermuxConstants;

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
import java.net.InetAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Set;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Claude Code-style Interactive Agentic Coding & Debugging Orchestrator.
 *
 * Unlike a static one-shot prompt form, this orchestrator runs a true multi-turn,
 * autonomous tool-calling loop directly inside the active Android project:
 *   1. Inspects the project tree, reads files, and searches code on demand.
 *   2. Actually CREATES missing files (`write_file`), applies surgical edits (`edit_file`),
 *      deletes obsolete files (`delete_file`), DOWNLOADS missing files/assets/JARs from URLs
 *      and attaches them into the project (`download_file`), executes real Termux shell commands
 *      (`run_termux_command`: curl, wget, keytool, git, unzip, python, pkg, etc.), and verifies
 *      compilation via real Gradle tasks (`run_gradle_verify`).
 *   3. Streams every thought, tool call, colored diff, and terminal output live over SSE.
 *   4. Supports both Ask-Approval mode (safe default — pauses before mutating/shell/network
 *      tools for user Approve/Reject) and opt-in Auto-Execute mode, plus per-turn atomic
 *      snapshot rollback and instant cancellation.
 */
public final class AiAgentOrchestrator {

    public static final boolean DEFAULT_AUTO_APPROVE = false;
    public static final int DEFAULT_MAX_STEPS_PER_TURN = 12;
    public static final int DEFAULT_MAX_TOKENS_PER_TURN = 60_000;
    private static final int MAX_LLM_HISTORY_TURNS = 28;
    private static final int MAX_PERSISTED_TIMELINE_ITEMS = 160;
    private static final long MAX_DOWNLOAD_BYTES = 100L * 1024L * 1024L;
    private static final int MAX_TOOL_OUTPUT_CHARS = 14_000;

    public static final class ShellResult {
        public final int exitCode;
        public final String output;
        public final boolean timedOut;

        public ShellResult(int exitCode, @NonNull String output, boolean timedOut) {
            this.exitCode = exitCode;
            this.output = output;
            this.timedOut = timedOut;
        }
    }

    public interface ShellRunner {
        @NonNull
        ShellResult run(@NonNull File workDir, @NonNull String command, int timeoutSec,
                        @NonNull AtomicBoolean cancelFlag,
                        @NonNull AtomicReference<Process> activeProcRef) throws Exception;
    }

    public interface FileDownloader {
        @NonNull
        JSONObject downloadTo(@NonNull String url, @NonNull File destFile) throws Exception;
    }

    private static final class PendingApproval {
        final String approvalId;
        final String toolName;
        final JSONObject args;
        final CountDownLatch latch = new CountDownLatch(1);
        volatile boolean approved = false;

        PendingApproval(String approvalId, String toolName, JSONObject args) {
            this.approvalId = approvalId;
            this.toolName = toolName;
            this.args = args;
        }
    }

    private static final class TurnCheckpoint {
        final String batchId;
        final String projectId;
        // relPath -> original bytes (null if file did not exist before turn)
        final LinkedHashMap<String, byte[]> originals = new LinkedHashMap<>();

        TurnCheckpoint(String batchId, String projectId) {
            this.batchId = batchId;
            this.projectId = projectId;
        }
    }

    private static final class AgentSession {
        final String sessionId;
        final String ownerId;
        volatile String projectId;
        volatile String title = "New AI Session";
        volatile String status = "IDLE"; // IDLE | RUNNING | AWAITING_APPROVAL
        volatile String statusMessage = "Ready";
        volatile boolean autoApprove = DEFAULT_AUTO_APPROVE;
        volatile int totalSteps = 0;
        volatile int totalToolCalls = 0;
        volatile long totalInputTokens = 0L;
        volatile long totalOutputTokens = 0L;
        volatile int maxStepsPerTurn = DEFAULT_MAX_STEPS_PER_TURN;
        volatile int maxTokensPerTurn = DEFAULT_MAX_TOKENS_PER_TURN;
        volatile List<String> activeSkills = Collections.emptyList();
        final long createdAt;
        volatile long updatedAt;
        final AtomicBoolean cancelFlag = new AtomicBoolean(false);
        final AtomicReference<Process> activeProcess = new AtomicReference<>(null);
        volatile PendingApproval pendingApproval = null;

        final List<JSONObject> timeline = Collections.synchronizedList(new ArrayList<>());
        final List<JSONObject> llmHistory = Collections.synchronizedList(new ArrayList<>());
        final ConcurrentHashMap<String, TurnCheckpoint> checkpoints = new ConcurrentHashMap<>();

        AgentSession(String sessionId, String ownerId, String projectId, long createdAt) {
            this.sessionId = sessionId;
            this.ownerId = ownerId;
            this.projectId = projectId;
            this.createdAt = createdAt;
            this.updatedAt = createdAt;
        }
    }

    @Nullable
    private final Context mContext;
    private final ApkBuilderDatabaseHelper mDb;
    private final ProjectManagerAndScaffolder mProjects;
    private final AiAppAssistantEngine mAiEngine;
    private final ShellRunner mShellRunner;
    private final FileDownloader mDownloader;
    @Nullable
    private volatile ProotDistroManager mProotManager;

    private final ExecutorService mExecutor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "ApkBuilder-AiAgent");
        t.setDaemon(false);
        return t;
    });
    private final ConcurrentHashMap<String, AgentSession> mSessions = new ConcurrentHashMap<>();
    private volatile int mDefaultMaxStepsPerTurn = DEFAULT_MAX_STEPS_PER_TURN;
    private volatile int mDefaultMaxTokensPerTurn = DEFAULT_MAX_TOKENS_PER_TURN;

    public void setDefaultMaxStepsPerTurn(int maxSteps) {
        this.mDefaultMaxStepsPerTurn = Math.max(1, Math.min(30, maxSteps));
    }

    public void setDefaultMaxTokensPerTurn(int maxTokens) {
        this.mDefaultMaxTokensPerTurn = maxTokens <= 0 ? 0 : Math.max(2000, Math.min(500_000, maxTokens));
    }

    public AiAgentOrchestrator(@Nullable Context context,
                               @NonNull ApkBuilderDatabaseHelper db,
                               @NonNull ProjectManagerAndScaffolder projects,
                               @NonNull AiAppAssistantEngine aiEngine) {
        this(context, db, projects, aiEngine, new DefaultTermuxShellRunner(), new DefaultHttpFileDownloader(), null);
    }

    public AiAgentOrchestrator(@Nullable Context context,
                               @NonNull ApkBuilderDatabaseHelper db,
                               @NonNull ProjectManagerAndScaffolder projects,
                               @NonNull AiAppAssistantEngine aiEngine,
                               @NonNull ShellRunner shellRunner,
                               @NonNull FileDownloader downloader) {
        this(context, db, projects, aiEngine, shellRunner, downloader, null);
    }

    public AiAgentOrchestrator(@Nullable Context context,
                               @NonNull ApkBuilderDatabaseHelper db,
                               @NonNull ProjectManagerAndScaffolder projects,
                               @NonNull AiAppAssistantEngine aiEngine,
                               @NonNull ShellRunner shellRunner,
                               @NonNull FileDownloader downloader,
                               @Nullable ProotDistroManager prootManager) {
        this.mContext = context != null ? context.getApplicationContext() : null;
        this.mDb = db;
        this.mProjects = projects;
        this.mAiEngine = aiEngine;
        this.mShellRunner = shellRunner;
        this.mDownloader = downloader;
        this.mProotManager = prootManager;
    }

    @Nullable
    private ProotDistroManager resolveProotManager() {
        ProotDistroManager mgr = mProotManager;
        if (mgr == null && mContext != null) {
            synchronized (this) {
                if (mProotManager == null) {
                    mProotManager = new ProotDistroManager(mContext);
                }
                mgr = mProotManager;
            }
        }
        return mgr;
    }

    // =========================================================================
    // SESSION MANAGEMENT & PUBLIC REST OPERATIONS
    // =========================================================================

    @NonNull
    public JSONObject getOrCreateSessionState(@NonNull String ownerId,
                                              @Nullable String sessionId,
                                              @Nullable String projectId) {
        String cleanOwner = GitHubIntegrationManager.normalizeOwnerId(ownerId);
        AgentSession s = resolveOrCreateSession(cleanOwner, sessionId, projectId);
        return serializeSession(s);
    }

    @NonNull
    public JSONObject listSessions(@NonNull String ownerId, @Nullable String projectId, int limit) {
        String cleanOwner = GitHubIntegrationManager.normalizeOwnerId(ownerId);
        JSONObject out = new JSONObject();
        try {
            List<JSONObject> rows = mDb.listAgentSessions(cleanOwner, projectId, limit);
            out.put("ok", true).put("sessions", new JSONArray(rows));
        } catch (Exception e) {
            try { out.put("ok", false).put("error", String.valueOf(e.getMessage())); } catch (Exception ignored) {}
        }
        return out;
    }

    @NonNull
    public JSONObject deleteSession(@NonNull String ownerId, @NonNull String sessionId) {
        String cleanOwner = GitHubIntegrationManager.normalizeOwnerId(ownerId);
        String cleanId = sessionId.trim();
        AgentSession live = mSessions.remove(cleanId);
        if (live != null && cleanOwner.equals(live.ownerId)) {
            cancelSessionInternal(live);
        }
        boolean removed = mDb.deleteAgentSession(cleanId, cleanOwner);
        JSONObject out = new JSONObject();
        try { out.put("ok", true).put("deleted", removed || live != null).put("session_id", cleanId); } catch (Exception ignored) {}
        return out;
    }

    @NonNull
    public JSONObject listAuditLogs(@NonNull String ownerId, @Nullable String sessionId, int limit) {
        String cleanOwner = GitHubIntegrationManager.normalizeOwnerId(ownerId);
        JSONObject out = new JSONObject();
        try {
            List<JSONObject> logs = mDb.listAgentAuditLogs(cleanOwner, sessionId, limit);
            out.put("ok", true).put("entries", new JSONArray(logs));
        } catch (Exception e) {
            try { out.put("ok", false).put("error", String.valueOf(e.getMessage())); } catch (Exception ignored) {}
        }
        return out;
    }

    @NonNull
    public JSONObject resetSession(@NonNull String ownerId, @Nullable String oldSessionId,
                                   @Nullable String projectId) {
        String cleanOwner = GitHubIntegrationManager.normalizeOwnerId(ownerId);
        if (oldSessionId != null && !oldSessionId.trim().isEmpty()) {
            AgentSession old = mSessions.get(oldSessionId.trim());
            if (old != null && cleanOwner.equals(old.ownerId)) {
                cancelSessionInternal(old);
                persistSession(old);
            }
        }
        String newId = "aisess_" + UUID.randomUUID().toString().substring(0, 12);
        AgentSession fresh = new AgentSession(newId, cleanOwner, projectId != null ? projectId.trim() : "", System.currentTimeMillis());
        fresh.maxStepsPerTurn = mDefaultMaxStepsPerTurn;
        fresh.maxTokensPerTurn = mDefaultMaxTokensPerTurn;
        mSessions.put(newId, fresh);
        pruneIdleCachedSessions(newId);
        persistSession(fresh);
        return serializeSession(fresh);
    }

    @NonNull
    public JSONObject startUserTurnAsync(@NonNull String ownerId, @NonNull JSONObject body) throws Exception {
        String cleanOwner = GitHubIntegrationManager.normalizeOwnerId(ownerId);
        String projectId = body.optString("project_id", "").trim();
        String sessionId = body.optString("session_id", "").trim();
        String message = body.optString("message", "").trim();
        String buildLog = body.optString("build_log", "").trim();
        String modelOverride = body.optString("model_id", "").trim();
        boolean autoApprove = body.optBoolean("auto_approve", DEFAULT_AUTO_APPROVE);
        int reqMaxSteps = body.has("max_steps") ? Math.max(1, Math.min(30, body.optInt("max_steps", mDefaultMaxStepsPerTurn))) : mDefaultMaxStepsPerTurn;
        int reqMaxTokens = body.has("max_tokens")
            ? (body.optInt("max_tokens", mDefaultMaxTokensPerTurn) <= 0 ? 0 : Math.max(2000, Math.min(500_000, body.optInt("max_tokens", mDefaultMaxTokensPerTurn))))
            : mDefaultMaxTokensPerTurn;
        JSONArray attachedFiles = body.optJSONArray("attached_files");
        List<String> requestedSkills = jsonArrayToStringList(body.optJSONArray("skills"));

        if (message.isEmpty() && buildLog.isEmpty()) {
            throw new IllegalArgumentException("Enter a message or attach a build error for the AI agent.");
        }

        String displayPrompt = message.isEmpty() ? "Diagnose and fix this build error automatically." : message;
        AgentSession session = resolveOrCreateSession(cleanOwner, sessionId, projectId);
        synchronized (session) {
            if ("RUNNING".equals(session.status) || "AWAITING_APPROVAL".equals(session.status)) {
                throw new IllegalStateException("AI agent is already executing a turn. Wait or tap Stop first.");
            }
            if (!projectId.isEmpty()) session.projectId = projectId;
            if ("New AI Session".equals(session.title) && !displayPrompt.isEmpty()) {
                session.title = ApkBuilderUtils.truncate(displayPrompt.replace('\n', ' ').trim(), 48);
            }
            session.autoApprove = autoApprove;
            session.maxStepsPerTurn = reqMaxSteps;
            session.maxTokensPerTurn = reqMaxTokens;
            session.cancelFlag.set(false);
            session.pendingApproval = null;
            session.status = "RUNNING";
            session.statusMessage = "Thinking...";
        }

        JSONObject userItem = new JSONObject()
            .put("id", "msg_" + UUID.randomUUID().toString().substring(0, 8))
            .put("type", "user")
            .put("text", displayPrompt)
            .put("has_build_log", !buildLog.isEmpty())
            .put("attached_files", attachedFiles != null ? attachedFiles : new JSONArray())
            .put("timestamp", System.currentTimeMillis());
        session.timeline.add(userItem);
        persistSession(session);
        emitEvent(session, "user_message", userItem);

        final String finalProjectId = session.projectId;
        final String finalPrompt = displayPrompt;
        mExecutor.submit(() -> executeAgentTurn(session, finalProjectId, finalPrompt, buildLog, attachedFiles, modelOverride, requestedSkills));

        return serializeSession(session);
    }

    /**
     * Synchronous turn helper for unit/acceptance tests (runs the full autonomous tool loop inline).
     */
    @NonNull
    public JSONObject runUserTurnSynchronously(@NonNull String ownerId, @NonNull JSONObject body) throws Exception {
        String cleanOwner = GitHubIntegrationManager.normalizeOwnerId(ownerId);
        String projectId = body.optString("project_id", "").trim();
        String sessionId = body.optString("session_id", "").trim();
        String message = body.optString("message", "").trim();
        String buildLog = body.optString("build_log", "").trim();
        String modelOverride = body.optString("model_id", "").trim();
        boolean autoApprove = body.optBoolean("auto_approve", DEFAULT_AUTO_APPROVE);
        int reqMaxSteps = body.has("max_steps") ? Math.max(1, Math.min(30, body.optInt("max_steps", mDefaultMaxStepsPerTurn))) : mDefaultMaxStepsPerTurn;
        int reqMaxTokens = body.has("max_tokens")
            ? (body.optInt("max_tokens", mDefaultMaxTokensPerTurn) <= 0 ? 0 : Math.max(10, Math.min(500_000, body.optInt("max_tokens", mDefaultMaxTokensPerTurn))))
            : mDefaultMaxTokensPerTurn;
        JSONArray attachedFiles = body.optJSONArray("attached_files");
        List<String> requestedSkills = jsonArrayToStringList(body.optJSONArray("skills"));

        String displayPrompt = message.isEmpty() ? "Diagnose and fix this build error automatically." : message;
        AgentSession session = resolveOrCreateSession(cleanOwner, sessionId, projectId);
        if (!projectId.isEmpty()) session.projectId = projectId;
        if ("New AI Session".equals(session.title) && !displayPrompt.isEmpty()) {
            session.title = ApkBuilderUtils.truncate(displayPrompt.replace('\n', ' ').trim(), 48);
        }
        session.autoApprove = autoApprove;
        session.maxStepsPerTurn = reqMaxSteps;
        session.maxTokensPerTurn = reqMaxTokens;
        session.cancelFlag.set(false);
        session.status = "RUNNING";

        JSONObject userItem = new JSONObject()
            .put("id", "msg_" + UUID.randomUUID().toString().substring(0, 8))
            .put("type", "user")
            .put("text", displayPrompt)
            .put("timestamp", System.currentTimeMillis());
        session.timeline.add(userItem);
        persistSession(session);

        executeAgentTurn(session, session.projectId, displayPrompt, buildLog, attachedFiles, modelOverride, requestedSkills);
        return serializeSession(session);
    }

    @NonNull
    public JSONObject resolveApproval(@NonNull String ownerId, @NonNull String sessionId,
                                      @NonNull String approvalId, boolean approve) throws Exception {
        String cleanOwner = GitHubIntegrationManager.normalizeOwnerId(ownerId);
        AgentSession s = mSessions.get(sessionId);
        if (s == null || !cleanOwner.equals(s.ownerId)) {
            throw new IllegalArgumentException("AI session not found: " + sessionId);
        }
        PendingApproval pa = s.pendingApproval;
        if (pa != null && approvalId.equals(pa.approvalId)) {
            pa.approved = approve;
            s.pendingApproval = null;
            s.status = "RUNNING";
            s.statusMessage = approve ? ("Approved " + pa.toolName + " — executing...") : ("Rejected " + pa.toolName);
            pa.latch.countDown();
        }
        return serializeSession(s);
    }

    @NonNull
    public JSONObject cancelSession(@NonNull String ownerId, @NonNull String sessionId) {
        String cleanOwner = GitHubIntegrationManager.normalizeOwnerId(ownerId);
        AgentSession s = mSessions.get(sessionId);
        if (s != null && cleanOwner.equals(s.ownerId)) {
            cancelSessionInternal(s);
            return serializeSession(s);
        }
        JSONObject out = new JSONObject();
        try { out.put("ok", true).put("cancelled", false); } catch (Exception ignored) {}
        return out;
    }

    @NonNull
    public JSONObject rollbackTurnCheckpoint(@NonNull String ownerId, @NonNull String sessionId,
                                             @NonNull String batchId) throws Exception {
        String cleanOwner = GitHubIntegrationManager.normalizeOwnerId(ownerId);
        AgentSession s = mSessions.get(sessionId);
        if (s == null) {
            s = hydrateSessionFromDb(sessionId, cleanOwner);
        }
        if (s == null || !cleanOwner.equals(s.ownerId)) {
            throw new IllegalArgumentException("AI session not found: " + sessionId);
        }
        TurnCheckpoint cp = s.checkpoints.get(batchId);
        if (cp == null) {
            cp = loadPersistedCheckpoint(batchId, sessionId, cleanOwner);
        }
        if (cp == null) {
            throw new IllegalArgumentException("Rollback checkpoint not found: " + batchId);
        }
        JSONObject proj = mDb.getProject(cp.projectId, cleanOwner);
        if (proj == null) throw new IllegalArgumentException("Project not found: " + cp.projectId);
        File projDir = new File(proj.optString("source_location", ""));

        JSONArray restored = new JSONArray();
        for (Map.Entry<String, byte[]> e : cp.originals.entrySet()) {
            File target = mProjects.resolveSafeProjectFile(projDir, e.getKey());
            byte[] orig = e.getValue();
            if (orig == null) {
                if (target.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    target.delete();
                }
            } else {
                File parent = target.getParentFile();
                if (parent != null && !parent.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    parent.mkdirs();
                }
                try (FileOutputStream fos = new FileOutputStream(target)) {
                    fos.write(orig);
                    fos.flush();
                }
            }
            restored.put(e.getKey());
        }
        s.checkpoints.remove(batchId);
        mDb.deleteAgentCheckpoint(batchId, cleanOwner);

        JSONObject note = new JSONObject()
            .put("id", "sys_" + UUID.randomUUID().toString().substring(0, 8))
            .put("type", "system")
            .put("text", "↩ Rolled back " + restored.length() + " file(s) from checkpoint " + batchId + ".")
            .put("timestamp", System.currentTimeMillis());
        s.timeline.add(note);
        persistSession(s);
        emitEvent(s, "system_note", note);

        return new JSONObject()
            .put("ok", true)
            .put("rolled_back_count", restored.length())
            .put("restored_files", restored);
    }

    // =========================================================================
    // CORE CLAUDE CODE-STYLE AUTONOMOUS AGENT LOOP
    // =========================================================================

    private void executeAgentTurn(@NonNull AgentSession session,
                                  @NonNull String projectId,
                                  @NonNull String userPrompt,
                                  @NonNull String buildLog,
                                  @Nullable JSONArray attachedFiles,
                                  @NonNull String modelOverride,
                                  @Nullable List<String> requestedSkills) {
        String batchId = "turn_" + UUID.randomUUID().toString().substring(0, 10);
        TurnCheckpoint checkpoint = new TurnCheckpoint(batchId, projectId);
        int filesMutatedCount = 0;

        try {
            if (!mAiEngine.hasConfiguredApiKey(session.ownerId)) {
                appendAssistantReply(session,
                    "No AI API key is configured yet.\n\n"
                        + "Open the **🔑 API Key & Models** tab above, paste any API key (Gemini, Anthropic Claude, OpenAI, OpenRouter, Groq, DeepSeek, etc.), "
                        + "and tap **Save & Fetch Models**. Once connected, I can interactively read files, create missing files, download assets, run Termux commands, and fix Gradle errors.",
                    "", 0, "", "");
                return;
            }

            JSONObject project = !projectId.isEmpty() ? mDb.getProject(projectId, session.ownerId) : null;
            File projectDir = project != null ? new File(project.optString("source_location", "")) : null;
            if (projectDir != null && !projectDir.isDirectory()) projectDir = null;

            List<AiAndroidSkillRegistry.SkillPack> activeSkillPacks = AiAndroidSkillRegistry.selectRelevantSkills(
                project, projectDir, userPrompt, buildLog, requestedSkills);
            List<String> activeSkillIds = new ArrayList<>();
            for (AiAndroidSkillRegistry.SkillPack sp : activeSkillPacks) activeSkillIds.add(sp.id);
            session.activeSkills = activeSkillIds;

            String systemPrompt = buildClaudeCodeSystemPrompt(project, projectDir, activeSkillPacks);
            String initialTurnMsg = buildInitialTurnPayload(userPrompt, buildLog, projectDir, attachedFiles);
            appendLlmHistory(session, "user", initialTurnMsg);

            String lastProvider = "";
            String lastModel = "";
            String finalAnswer = "";
            int maxSteps = Math.max(1, session.maxStepsPerTurn);
            int maxTokens = session.maxTokensPerTurn;
            long turnTokensUsed = 0L;

            for (int step = 1; step <= maxSteps; step++) {
                if (session.cancelFlag.get()) {
                    finalAnswer = "Stopped by user after step " + (step - 1) + ".";
                    break;
                }

                session.status = "RUNNING";
                session.statusMessage = "Step " + step + "/" + maxSteps + " — reasoning...";
                emitEvent(session, "thinking", new JSONObject()
                    .put("step", step)
                    .put("max_steps", maxSteps)
                    .put("active_skills", AiAndroidSkillRegistry.toSkillIdsJson(activeSkillPacks))
                    .put("message", session.statusMessage));

                List<JSONObject> historyCopy;
                synchronized (session.llmHistory) {
                    historyCopy = new ArrayList<>(session.llmHistory);
                }

                JSONObject llmResp = mAiEngine.callConfiguredLlmConversation(
                    session.ownerId, modelOverride, systemPrompt, historyCopy);
                String rawText = llmResp.optString("text", "").trim();
                lastProvider = llmResp.optString("provider_name", llmResp.optString("provider", ""));
                lastModel = llmResp.optString("model_id", "");

                long stepInTok = Math.max(0L, llmResp.optLong("input_tokens", 0L));
                long stepOutTok = Math.max(0L, llmResp.optLong("output_tokens", 0L));
                session.totalSteps++;
                session.totalInputTokens += stepInTok;
                session.totalOutputTokens += stepOutTok;
                turnTokensUsed += (stepInTok + stepOutTok);

                appendLlmHistory(session, "assistant", rawText);

                JSONObject parsed = parseAgentActionPayload(rawText);
                String thought = parsed.optString("thought", "").trim();
                JSONArray toolCalls = parsed.optJSONArray("tool_calls");
                String finalResponse = parsed.optString("final_response", "").trim();

                if (!thought.isEmpty() && toolCalls != null && toolCalls.length() > 0) {
                    JSONObject thoughtItem = new JSONObject()
                        .put("id", "th_" + UUID.randomUUID().toString().substring(0, 8))
                        .put("type", "thought")
                        .put("step", step)
                        .put("text", thought)
                        .put("timestamp", System.currentTimeMillis());
                    session.timeline.add(thoughtItem);
                    emitEvent(session, "thought", thoughtItem);
                }

                // No tool calls -> agent is done and responding directly to the user!
                if (toolCalls == null || toolCalls.length() == 0) {
                    finalAnswer = !finalResponse.isEmpty() ? finalResponse : (!thought.isEmpty() ? thought : rawText);
                    break;
                }

                // Execute each requested tool and feed structured results back into the next turn
                StringBuilder toolFeedback = new StringBuilder();
                toolFeedback.append("TOOL_RESULTS (Step ").append(step).append("):\n");

                for (int i = 0; i < toolCalls.length(); i++) {
                    if (session.cancelFlag.get()) break;
                    JSONObject tc = toolCalls.optJSONObject(i);
                    if (tc == null) continue;
                    String toolName = extractCanonicalToolName(tc);
                    JSONObject args = extractNormalizedToolArgs(tc, toolName);

                    String callId = "tool_" + UUID.randomUUID().toString().substring(0, 8);
                    String summaryLabel = summarizeToolCall(toolName, args);

                    JSONObject toolCard = new JSONObject()
                        .put("id", callId)
                        .put("type", "tool")
                        .put("tool", toolName)
                        .put("summary", summaryLabel)
                        .put("args", args)
                        .put("status", "RUNNING")
                        .put("output", "")
                        .put("diff", "")
                        .put("timestamp", System.currentTimeMillis());
                    session.timeline.add(toolCard);
                    session.statusMessage = summaryLabel;
                    emitEvent(session, "tool_start", toolCard);

                    // Approval gate for mutating / network / shell / PRoot tools when autoApprove is OFF
                    if (!session.autoApprove && isPrivilegedTool(toolName, args)) {
                        String approvalId = "apr_" + UUID.randomUUID().toString().substring(0, 8);
                        PendingApproval pa = new PendingApproval(approvalId, toolName, args);
                        session.pendingApproval = pa;
                        session.status = "AWAITING_APPROVAL";
                        session.statusMessage = "Waiting for approval: " + summaryLabel;
                        toolCard.put("status", "AWAITING_APPROVAL");
                        toolCard.put("approval_id", approvalId);
                        emitEvent(session, "approval_required", toolCard);

                        boolean waited = pa.latch.await(10, TimeUnit.MINUTES);
                        session.pendingApproval = null;
                        if (session.cancelFlag.get() || !waited || !pa.approved) {
                            toolCard.put("status", "REJECTED");
                            toolCard.put("output", session.cancelFlag.get() ? "Cancelled by user." : "User rejected tool execution.");
                            recordToolAudit(session, step, toolName, summaryLabel, "REJECTED", false, null, 0L, toolCard.optString("output", ""));
                            emitEvent(session, "tool_result", toolCard);
                            toolFeedback.append("\n[").append(toolName).append("] REJECTED BY USER. Ask the user or choose another approach.\n");
                            continue;
                        }
                        toolCard.put("status", "RUNNING");
                        toolCard.remove("approval_id");
                        session.status = "RUNNING";
                    }

                    long toolStartMs = System.currentTimeMillis();
                    JSONObject execResult = executeSingleTool(session, projectDir, checkpoint, toolName, args);
                    long toolDurationMs = Math.max(0L, System.currentTimeMillis() - toolStartMs);
                    boolean ok = execResult.optBoolean("ok", false);
                    boolean mutated = ok && execResult.optBoolean("mutated", false);
                    if (mutated) {
                        filesMutatedCount++;
                    }
                    session.totalToolCalls++;
                    toolCard.put("status", ok ? "DONE" : "ERROR");
                    toolCard.put("output", execResult.optString("output", ""));
                    toolCard.put("diff", execResult.optString("diff", ""));
                    toolCard.put("duration_ms", toolDurationMs);
                    Integer exitCodeObj = execResult.has("exit_code") ? execResult.optInt("exit_code") : null;
                    if (exitCodeObj != null) toolCard.put("exit_code", exitCodeObj.intValue());
                    recordToolAudit(session, step, toolName, summaryLabel, ok ? "DONE" : "ERROR",
                        mutated, exitCodeObj, toolDurationMs, execResult.optString("output", ""));
                    emitEvent(session, "tool_result", toolCard);

                    toolFeedback.append("\n--- TOOL RESULT: ").append(toolName)
                        .append(" (").append(ok ? "OK" : "ERROR").append(") ---\n")
                        .append(ApkBuilderUtils.truncate(execResult.optString("output", ""), MAX_TOOL_OUTPUT_CHARS))
                        .append("\n");
                }

                // Enforce configurable Turn Token Budget cleanly
                if (maxTokens > 0 && turnTokensUsed >= maxTokens) {
                    finalAnswer = !finalResponse.isEmpty()
                        ? finalResponse
                        : ("Paused: turn token budget reached (" + turnTokensUsed + " / " + maxTokens + " tokens after step " + step + ")"
                            + (filesMutatedCount > 0 ? ("; updated " + filesMutatedCount + " file(s)") : "")
                            + ". Send a follow-up message or raise the budget in Settings to continue.");
                    break;
                }

                // Enforce configurable Turn Step Budget cleanly
                if (step >= maxSteps) {
                    finalAnswer = !finalResponse.isEmpty()
                        ? finalResponse
                        : ("Paused: turn step budget reached (" + maxSteps + " / " + maxSteps + " steps)"
                            + (filesMutatedCount > 0 ? ("; updated " + filesMutatedCount + " file(s)") : "")
                            + ". Send a follow-up message if you want me to continue.");
                    break;
                }

                persistSession(session);
                appendLlmHistory(session, "user", toolFeedback.toString()
                    + "\nContinue toward completing the user's request. If everything is done and verified, respond with JSON containing \"final_response\" and an empty \"tool_calls\": [].");
            }

            String savedBatchId = "";
            if (!checkpoint.originals.isEmpty()) {
                session.checkpoints.put(batchId, checkpoint);
                persistCheckpoint(session, checkpoint);
                savedBatchId = batchId;
            }

            appendAssistantReply(session,
                finalAnswer.isEmpty() ? "Done." : finalAnswer,
                savedBatchId, checkpoint.originals.size(), lastProvider, lastModel);
        } catch (Exception e) {
            String errMsg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            try {
                JSONObject errItem = new JSONObject()
                    .put("id", "err_" + UUID.randomUUID().toString().substring(0, 8))
                    .put("type", "error")
                    .put("text", errMsg)
                    .put("timestamp", System.currentTimeMillis());
                session.timeline.add(errItem);
                emitEvent(session, "run_error", errItem);
            } catch (Exception ignored) {
            }
        } finally {
            session.pendingApproval = null;
            session.status = "IDLE";
            session.statusMessage = "Ready";
            persistSession(session);
            try {
                emitEvent(session, "run_done", new JSONObject().put("status", "IDLE"));
            } catch (Exception ignored) {
            }
        }
    }

    // =========================================================================
    // TOOL IMPLEMENTATIONS
    // =========================================================================

    @NonNull
    private JSONObject executeSingleTool(@NonNull AgentSession session,
                                         @Nullable File projectDir,
                                         @NonNull TurnCheckpoint checkpoint,
                                         @NonNull String toolName,
                                         @NonNull JSONObject args) {
        JSONObject res = new JSONObject();
        try {
            if (projectDir == null && !"run_termux_command".equals(toolName) && !toolName.startsWith("proot_")) {
                return res.put("ok", false).put("output", "No active project selected. Select a project first.");
            }

            switch (toolName) {
                case "list_files": {
                    String subDir = firstNonEmpty(args, "dir", "directory", "path", "folder")
                        .replace('\\', '/').replaceAll("^/+|/+$", "");
                    if (".".equals(subDir)) subDir = "";
                    File base = subDir.isEmpty() ? projectDir : mProjects.resolveSafeProjectFile(projectDir, subDir);
                    if (!base.isDirectory()) {
                        return res.put("ok", false).put("output", "Directory not found: " + (subDir.isEmpty() ? "." : subDir));
                    }
                    List<JSONObject> entries = mProjects.listProjectFiles(base);
                    StringBuilder sb = new StringBuilder();
                    int shown = 0;
                    for (JSONObject e : entries) {
                        if (shown >= 250) {
                            sb.append("... (").append(entries.size() - shown).append(" more entries)\n");
                            break;
                        }
                        String p = e.optString("path");
                        String fullRel = subDir.isEmpty() ? p : (subDir + "/" + p);
                        if ("dir".equals(e.optString("type"))) {
                            sb.append("[DIR]  ").append(fullRel).append("/\n");
                        } else {
                            sb.append("[FILE] ").append(fullRel).append(" (").append(e.optLong("size", 0L)).append(" B)\n");
                        }
                        shown++;
                    }
                    if (shown == 0) sb.append("(empty directory)\n");
                    return res.put("ok", true).put("output", sb.toString());
                }

                case "search_code": {
                    String query = firstNonEmpty(args, "query", "pattern", "text", "search", "keyword");
                    if (query.isEmpty()) {
                        return res.put("ok", false).put("output",
                            "search_code requires 'query'. Format: {\"tool\":\"search_code\",\"args\":{\"query\":\"MyClass\"}}. Received keys: " + listJsonKeys(args));
                    }
                    JSONArray hits = mProjects.searchInProject(projectDir, query, null);
                    if (hits.length() == 0) {
                        return res.put("ok", true).put("output", "No matches found for: " + query);
                    }
                    StringBuilder sb = new StringBuilder();
                    for (int i = 0; i < Math.min(60, hits.length()); i++) {
                        JSONObject h = hits.optJSONObject(i);
                        if (h != null) {
                            sb.append(h.optString("path")).append(":").append(h.optInt("line"))
                              .append(": ").append(h.optString("preview")).append('\n');
                        }
                    }
                    return res.put("ok", true).put("output", sb.toString());
                }

                case "read_file": {
                    String relPath = firstNonEmpty(args, "path", "file_path", "filepath", "file", "filename", "file_name", "target_path", "target");
                    if (relPath.isEmpty()) {
                        return res.put("ok", false).put("output",
                            "read_file requires 'path'. Format: {\"tool\":\"read_file\",\"args\":{\"path\":\"app/build.gradle\"}}. Received keys: " + listJsonKeys(args));
                    }
                    File target = mProjects.resolveSafeProjectFile(projectDir, relPath);
                    if (!target.isFile()) {
                        return res.put("ok", false).put("output", "File does not exist: " + relPath);
                    }
                    if (target.length() > 512 * 1024) {
                        return res.put("ok", false).put("output", "File too large to read directly (" + target.length() + " bytes). Use run_termux_command to inspect.");
                    }
                    String content = BuildRequirementDetector.readFileQuietly(target);
                    String[] lines = content.split("\\r?\\n", -1);
                    int start = Math.max(1, args.optInt("start_line", args.optInt("start", 1)));
                    int end = args.optInt("end_line", args.optInt("end", Math.min(lines.length, start + 220)));
                    end = Math.min(lines.length, Math.max(start, end));
                    StringBuilder sb = new StringBuilder();
                    sb.append("File: ").append(relPath).append(" (lines ").append(start).append("-").append(end)
                      .append(" of ").append(lines.length).append(")\n");
                    for (int ln = start; ln <= end; ln++) {
                        sb.append(ln).append(": ").append(lines[ln - 1]).append('\n');
                    }
                    return res.put("ok", true).put("output", sb.toString());
                }

                case "write_file": {
                    String relPath = firstNonEmpty(args, "path", "file_path", "filepath", "file", "filename", "file_name", "target_path", "target", "dest_path", "destination")
                        .replace('\\', '/').replaceAll("^/+", "");
                    String content = firstStringPreserveWhitespace(args, "content", "text", "code", "body", "data", "file_content", "new_content", "value");
                    if (relPath.isEmpty()) {
                        return res.put("ok", false).put("output",
                            "write_file requires 'path'. Format: {\"tool\":\"write_file\",\"args\":{\"path\":\"app/src/...\",\"content\":\"...\"}}. Received keys: " + listJsonKeys(args));
                    }
                    File target = mProjects.resolveSafeProjectFile(projectDir, relPath);
                    boolean existed = target.isFile();
                    String prevText = existed ? BuildRequirementDetector.readFileQuietly(target) : "";
                    snapshotForRollback(checkpoint, relPath, target);
                    ProjectManagerAndScaffolder.writeText(target, content);
                    String diff = AiAppAssistantEngine.buildUnifiedDiffPreview(
                        relPath,
                        existed ? ApkBuilderUtils.truncate(prevText, 1200) : "",
                        ApkBuilderUtils.truncate(content, 2400)
                    );
                    return res.put("ok", true)
                        .put("mutated", true)
                        .put("diff", diff)
                        .put("output", (existed ? "Updated " : "Created ") + relPath + " (" + target.length() + " bytes).");
                }

                case "edit_file": {
                    String relPath = firstNonEmpty(args, "path", "file_path", "filepath", "file", "filename", "file_name", "target_path", "target")
                        .replace('\\', '/').replaceAll("^/+", "");
                    String search = firstStringPreserveWhitespace(args, "search", "old_text", "old_string", "old_str", "find", "original", "before");
                    String replace = firstStringPreserveWhitespace(args, "replace", "new_text", "new_string", "new_str", "replacement", "after");
                    if (relPath.isEmpty() || search.isEmpty()) {
                        return res.put("ok", false).put("output",
                            "edit_file requires 'path' and non-empty 'search'. Format: {\"tool\":\"edit_file\",\"args\":{\"path\":\"...\",\"search\":\"...\",\"replace\":\"...\"}}. Received keys: " + listJsonKeys(args));
                    }
                    File target = mProjects.resolveSafeProjectFile(projectDir, relPath);
                    if (!target.isFile()) {
                        return res.put("ok", false).put("output", "File does not exist: " + relPath + " (use write_file to create it).");
                    }
                    String orig = BuildRequirementDetector.readFileQuietly(target);
                    int count = countLiteralOccurrences(orig, search);
                    if (count == 0) {
                        return res.put("ok", false).put("output", "Search block not found verbatim in " + relPath + ". Read the file first and copy exact indentation.");
                    }
                    if (count > 1) {
                        return res.put("ok", false).put("output", "Search block matched " + count + " locations in " + relPath + ". Include 2-3 surrounding lines to make it unique.");
                    }
                    snapshotForRollback(checkpoint, relPath, target);
                    int idx = orig.indexOf(search);
                    String updated = orig.substring(0, idx) + replace + orig.substring(idx + search.length());
                    ProjectManagerAndScaffolder.writeText(target, updated);
                    String diff = AiAppAssistantEngine.buildUnifiedDiffPreview(relPath, search, replace);
                    return res.put("ok", true)
                        .put("mutated", true)
                        .put("diff", diff)
                        .put("output", "Applied surgical edit to " + relPath + ".");
                }

                case "delete_file": {
                    String relPath = firstNonEmpty(args, "path", "file_path", "filepath", "file", "filename", "file_name", "target_path", "target")
                        .replace('\\', '/').replaceAll("^/+", "");
                    if (relPath.isEmpty()) {
                        return res.put("ok", false).put("output",
                            "delete_file requires 'path'. Received keys: " + listJsonKeys(args));
                    }
                    File target = mProjects.resolveSafeProjectFile(projectDir, relPath);
                    if (!target.isFile()) {
                        return res.put("ok", false).put("output", "File not found: " + relPath);
                    }
                    snapshotForRollback(checkpoint, relPath, target);
                    boolean deleted = target.delete();
                    return res.put("ok", deleted)
                        .put("mutated", deleted)
                        .put("output", deleted ? ("Deleted " + relPath) : ("Failed to delete " + relPath));
                }

                case "download_file": {
                    String url = firstNonEmpty(args, "url", "source_url", "uri", "link", "href");
                    String destPath = firstNonEmpty(args, "dest_path", "path", "file_path", "filepath", "destination", "output_path", "target_path", "filename")
                        .replace('\\', '/').replaceAll("^/+", "");
                    if (!url.startsWith("https://") && !url.startsWith("http://")) {
                        return res.put("ok", false).put("output", "download_file requires an http:// or https:// 'url'. Received keys: " + listJsonKeys(args));
                    }
                    try {
                        validateDownloadUrl(url, false);
                    } catch (IOException ssrfErr) {
                        return res.put("ok", false).put("output", ssrfErr.getMessage());
                    }
                    if (destPath.isEmpty()) {
                        return res.put("ok", false).put("output", "download_file requires 'dest_path' inside the project. Received keys: " + listJsonKeys(args));
                    }
                    File target = mProjects.resolveSafeProjectFile(projectDir, destPath);
                    snapshotForRollback(checkpoint, destPath, target);
                    JSONObject dl = mDownloader.downloadTo(url, target);
                    return res.put("ok", true)
                        .put("mutated", true)
                        .put("output", "Downloaded " + url + " -> " + destPath
                            + " (" + dl.optLong("size_bytes", target.length()) + " bytes, SHA-256: " + dl.optString("sha256", "") + ").");
                }

                case "run_termux_command": {
                    String command = firstNonEmpty(args, "command", "cmd", "shell_command", "bash_command", "script", "shell");
                    int timeoutSec = Math.max(5, Math.min(300, args.optInt("timeout_sec", args.optInt("timeout", 90))));
                    if (command.isEmpty()) {
                        return res.put("ok", false).put("output",
                            "run_termux_command requires a non-empty 'command'. Format: {\"tool\":\"run_termux_command\",\"args\":{\"command\":\"ls -la\"}}. Received keys: " + listJsonKeys(args));
                    }
                    String safetyViolation = checkDangerousCommand(command);
                    if (safetyViolation != null) {
                        return res.put("ok", false).put("output", "Blocked dangerous command: " + safetyViolation);
                    }
                    File cwd = projectDir != null ? projectDir : new File(TermuxConstants.TERMUX_HOME_DIR_PATH);
                    ShellResult sr = mShellRunner.run(cwd, command, timeoutSec, session.cancelFlag, session.activeProcess);
                    return res.put("ok", sr.exitCode == 0 && !sr.timedOut)
                        .put("exit_code", sr.exitCode)
                        .put("output", "$ " + command + "\n[exit " + sr.exitCode + (sr.timedOut ? " TIMEOUT" : "") + "]\n" + sr.output);
                }

                case "run_gradle_verify": {
                    String task = firstNonEmpty(args, "task", "gradle_task", "command");
                    if (task.isEmpty()) task = ":app:compileDebugJavaWithJavac";
                    if (!task.matches("^[A-Za-z0-9:_-]{2,80}$")) {
                        return res.put("ok", false).put("output", "Invalid Gradle task name: " + task);
                    }
                    String gradleLauncher;
                    try {
                        List<String> gPrefix = ApkBuildOrchestrator.RealTermuxGradleCompiler.resolveGradleExecutablePrefix(
                            projectDir, null, null, null);
                        StringBuilder gsb = new StringBuilder();
                        for (int gi = 0; gi < gPrefix.size(); gi++) {
                            if (gi > 0) gsb.append(' ');
                            gsb.append(ProotDesktopPreset.shQuote(gPrefix.get(gi)));
                        }
                        gradleLauncher = gsb.toString();
                    } catch (Exception ignored) {
                        gradleLauncher = "sh ./gradlew";
                    }
                    String cmd = gradleLauncher + " " + task + " --no-daemon --build-cache -Pandroid.aapt2FromMavenOverride=\"$PREFIX/bin/aapt2\"";
                    ShellResult sr = mShellRunner.run(projectDir, cmd, 240, session.cancelFlag, session.activeProcess);
                    String www = sr.exitCode == 0 ? "" : ApkBuildOrchestrator.extractWhatWentWrong(sr.output, "");
                    String summaryOut = sr.exitCode == 0
                        ? ("Gradle task " + task + " SUCCEEDED (exit 0).\n" + tailString(sr.output, 2500))
                        : ("Gradle task " + task + " FAILED (exit " + sr.exitCode + ").\n"
                            + (!www.isEmpty() ? ("=== WHAT WENT WRONG ===\n" + www) : tailString(sr.output, 6000)));
                    return res.put("ok", sr.exitCode == 0 && !sr.timedOut)
                        .put("exit_code", sr.exitCode)
                        .put("output", summaryOut);
                }

                case "proot_list_distros": {
                    ProotDistroManager pm = resolveProotManager();
                    if (pm == null) {
                        return res.put("ok", false).put("output", "PRootDistroManager is unavailable in this environment.");
                    }
                    String targetDistro = firstNonEmpty(args, "alias", "distro", "target_distro", "container");
                    JSONObject data = pm.buildDistrosAndAppsPayload(targetDistro);
                    JSONObject st = data.optJSONObject("status");
                    StringBuilder sb = new StringBuilder();
                    sb.append("=== PROOT RUNTIME STATUS ===\n");
                    if (st != null) {
                        sb.append("proot_distro_installed: ").append(st.optBoolean("proot_distro_installed"))
                          .append(" (").append(st.optString("proot_distro_version", "unknown")).append(")\n");
                        sb.append("embedded_x11_running: ").append(st.optBoolean("x11_running"))
                          .append(" | pulseaudio_running: ").append(st.optBoolean("pulseaudio_running"))
                          .append(" | virgl_running: ").append(st.optBoolean("virgl_running")).append("\n");
                        sb.append("preferred_desktop: ").append(st.optString("preferred_desktop", "xfce"))
                          .append(" | preferred_gpu: ").append(st.optString("preferred_gpu", "software")).append("\n");
                    }
                    sb.append("\n=== DISTROS (installed=").append(data.optInt("installed_count", 0)).append(") ===\n");
                    JSONArray distros = data.optJSONArray("distros");
                    if (distros != null) {
                        for (int idx = 0; idx < distros.length(); idx++) {
                            JSONObject d = distros.optJSONObject(idx);
                            if (d == null) continue;
                            sb.append("- ").append(d.optString("alias"))
                              .append(" (").append(d.optString("display_name")).append(", ")
                              .append(d.optBoolean("installed") ? "INSTALLED" : "available")
                              .append(", image=").append(d.optString("oci_image"))
                              .append(", desktop=").append(d.optBoolean("desktop_installed") ? d.optString("detected_desktop") : "none")
                              .append(")\n");
                        }
                    }
                    String chosenTarget = data.optString("target_app_distro", "");
                    if (!chosenTarget.isEmpty()) {
                        sb.append("\n=== 1-TAP DESKTOP APPS (target=").append(chosenTarget).append(") ===\n");
                        JSONArray apps = data.optJSONArray("desktop_apps");
                        if (apps != null) {
                            for (int idx = 0; idx < apps.length(); idx++) {
                                JSONObject a = apps.optJSONObject(idx);
                                if (a == null) continue;
                                sb.append("- ").append(a.optString("id")).append(": ")
                                  .append(a.optString("name"))
                                  .append(a.optBoolean("installed") ? " [INSTALLED]" : " [available]").append("\n");
                            }
                        }
                    }
                    return res.put("ok", true).put("output", sb.toString());
                }

                case "proot_install_distro": {
                    String aliasOrImage = firstNonEmpty(args, "alias", "distro", "image", "oci_image", "name", "value");
                    if (aliasOrImage.isEmpty()) {
                        return res.put("ok", false).put("output",
                            "proot_install_distro requires 'alias' or 'image' (e.g. ubuntu, debian, kali, alpine, archlinux, fedora, or ubuntu:26.04).");
                    }
                    String customName = firstNonEmpty(args, "custom_name", "container_name");
                    boolean setupDesktop = args.optBoolean("setup_desktop", args.optBoolean("with_desktop", false));
                    String desktop = firstNonEmpty(args, "desktop", "de", "desktop_env");
                    String script = ProotDistroManager.buildInstallDistroScript(aliasOrImage, customName, setupDesktop, desktop);
                    File cwd = projectDir != null ? projectDir : new File(TermuxConstants.TERMUX_HOME_DIR_PATH);
                    ShellResult sr = mShellRunner.run(cwd, script, 300, session.cancelFlag, session.activeProcess);
                    ProotDistroManager pm = resolveProotManager();
                    if (sr.exitCode == 0 && !sr.timedOut && pm != null) {
                        ProotDistroManager.ModifiedDistroPreset p = ProotDistroManager.findPreset(aliasOrImage);
                        String targetAlias = !customName.isEmpty() ? ProotDesktopPreset.sanitizeAlias(customName)
                            : (p != null ? p.alias : ProotDesktopPreset.sanitizeAlias(aliasOrImage.replace(':', '-').replace('/', '-')));
                        pm.recordDistroUsed(targetAlias);
                    }
                    return res.put("ok", sr.exitCode == 0 && !sr.timedOut)
                        .put("exit_code", sr.exitCode)
                        .put("output", "[proot_install_distro: " + aliasOrImage + " | exit " + sr.exitCode
                            + (sr.timedOut ? " TIMEOUT" : "") + "]\n" + sr.output);
                }

                case "proot_exec": {
                    String alias = firstNonEmpty(args, "alias", "distro", "container", "target_distro");
                    String command = firstNonEmpty(args, "command", "cmd", "shell_command", "script", "value");
                    int timeoutSec = Math.max(5, Math.min(300, args.optInt("timeout_sec", args.optInt("timeout", 120))));
                    if (alias.isEmpty() || command.isEmpty()) {
                        return res.put("ok", false).put("output",
                            "proot_exec requires 'alias' (e.g. 'ubuntu') and 'command' (e.g. 'uname -a'). Received keys: " + listJsonKeys(args));
                    }
                    String safetyViolation = checkDangerousCommand(command);
                    if (safetyViolation != null) {
                        return res.put("ok", false).put("output", "Blocked dangerous command inside PRoot: " + safetyViolation);
                    }
                    String safeAlias = ProotDesktopPreset.sanitizeAlias(alias);
                    String script = ProotDistroManager.buildExecCommandScript(safeAlias, command);
                    File cwd = projectDir != null ? projectDir : new File(TermuxConstants.TERMUX_HOME_DIR_PATH);
                    ShellResult sr = mShellRunner.run(cwd, script, timeoutSec, session.cancelFlag, session.activeProcess);
                    ProotDistroManager pm = resolveProotManager();
                    if (pm != null) pm.recordDistroUsed(safeAlias);
                    return res.put("ok", sr.exitCode == 0 && !sr.timedOut)
                        .put("exit_code", sr.exitCode)
                        .put("output", "[proot:" + safeAlias + "]$ " + command + "\n[exit " + sr.exitCode
                            + (sr.timedOut ? " TIMEOUT" : "") + "]\n" + sr.output);
                }

                case "proot_setup_desktop": {
                    String alias = firstNonEmpty(args, "alias", "distro", "container", "target_distro", "value");
                    String desktop = ProotDesktopPreset.normalizeDesktop(firstNonEmpty(args, "desktop", "de", "desktop_env", "preset"));
                    if (alias.isEmpty()) {
                        return res.put("ok", false).put("output",
                            "proot_setup_desktop requires 'alias' (e.g. 'ubuntu') and optional 'desktop' (xfce, lxqt, openbox).");
                    }
                    String safeAlias = ProotDesktopPreset.sanitizeAlias(alias);
                    String script = ProotDesktopPreset.buildDesktopSetupScript(safeAlias, desktop);
                    File cwd = projectDir != null ? projectDir : new File(TermuxConstants.TERMUX_HOME_DIR_PATH);
                    ShellResult sr = mShellRunner.run(cwd, script, 300, session.cancelFlag, session.activeProcess);
                    ProotDistroManager pm = resolveProotManager();
                    if (sr.exitCode == 0 && !sr.timedOut && pm != null) {
                        pm.savePreferences(desktop, null);
                        pm.recordDistroUsed(safeAlias);
                    }
                    return res.put("ok", sr.exitCode == 0 && !sr.timedOut)
                        .put("exit_code", sr.exitCode)
                        .put("output", "[proot_setup_desktop: " + safeAlias + " -> " + desktop.toUpperCase(Locale.US)
                            + " | exit " + sr.exitCode + (sr.timedOut ? " TIMEOUT" : "") + "]\n" + sr.output);
                }

                case "proot_install_app": {
                    String alias = firstNonEmpty(args, "alias", "distro", "container", "target_distro");
                    String appId = firstNonEmpty(args, "app_id", "app", "package", "name", "value");
                    if (alias.isEmpty() || appId.isEmpty()) {
                        return res.put("ok", false).put("output",
                            "proot_install_app requires 'alias' (e.g. 'ubuntu') and 'app_id' (e.g. vscode, chromium, firefox, dev_suite, gimp, libreoffice, vlc, sec_tools).");
                    }
                    ProotDesktopAppCatalog.DesktopAppSpec spec = ProotDesktopAppCatalog.findById(appId);
                    if (spec == null) {
                        return res.put("ok", false).put("output",
                            "Unknown desktop app_id '" + appId + "'. Call proot_list_distros to see valid app IDs or use proot_exec for custom apt/pacman/apk/dnf packages.");
                    }
                    String safeAlias = ProotDesktopPreset.sanitizeAlias(alias);
                    String script = ProotDesktopAppCatalog.buildInstallAppScript(safeAlias, spec.id);
                    File cwd = projectDir != null ? projectDir : new File(TermuxConstants.TERMUX_HOME_DIR_PATH);
                    ShellResult sr = mShellRunner.run(cwd, script, 300, session.cancelFlag, session.activeProcess);
                    ProotDistroManager pm = resolveProotManager();
                    if (sr.exitCode == 0 && !sr.timedOut && pm != null) {
                        pm.recordDistroUsed(safeAlias);
                        pm.recordAppUsed(spec.id);
                    }
                    return res.put("ok", sr.exitCode == 0 && !sr.timedOut)
                        .put("exit_code", sr.exitCode)
                        .put("output", "[proot_install_app: " + spec.name + " -> " + safeAlias
                            + " | exit " + sr.exitCode + (sr.timedOut ? " TIMEOUT" : "") + "]\n" + sr.output);
                }

                case "proot_desktop_control": {
                    String action = firstNonEmpty(args, "action", "op", "mode", "command", "value").toLowerCase(Locale.US);
                    if (action.isEmpty()) action = "status";
                    ProotDistroManager pm = resolveProotManager();
                    if ("status".equals(action)) {
                        if (pm == null) {
                            return res.put("ok", false).put("output", "PRootDistroManager is unavailable.");
                        }
                        JSONObject st = pm.getRuntimeStatus();
                        return res.put("ok", true).put("output", st.toString(2));
                    }
                    File cwd = projectDir != null ? projectDir : new File(TermuxConstants.TERMUX_HOME_DIR_PATH);
                    if ("stop".equals(action) || "kill".equals(action)) {
                        String script = ProotDesktopPreset.buildStopDaemonsScript();
                        ShellResult sr = mShellRunner.run(cwd, script, 30, session.cancelFlag, session.activeProcess);
                        return res.put("ok", sr.exitCode == 0 && !sr.timedOut)
                            .put("exit_code", sr.exitCode)
                            .put("output", "[proot_desktop_control: stop | exit " + sr.exitCode + "]\n" + sr.output);
                    }
                    if ("launch".equals(action) || "start".equals(action)) {
                        String alias = firstNonEmpty(args, "alias", "distro", "container", "target_distro");
                        if (alias.isEmpty()) {
                            return res.put("ok", false).put("output",
                                "proot_desktop_control launch requires 'alias' (e.g. 'ubuntu').");
                        }
                        String safeAlias = ProotDesktopPreset.sanitizeAlias(alias);
                        String desktop = ProotDesktopPreset.normalizeDesktop(firstNonEmpty(args, "desktop", "de", "desktop_env"));
                        String gpu = ProotDesktopPreset.normalizeGpu(firstNonEmpty(args, "gpu", "gpu_profile"));
                        boolean audio = args.optBoolean("audio", true);
                        String apkPath = (mContext != null && mContext.getApplicationInfo() != null)
                            ? mContext.getApplicationInfo().sourceDir : "";
                        String nativeLibDir = (mContext != null && mContext.getApplicationInfo() != null)
                            ? mContext.getApplicationInfo().nativeLibraryDir : "";
                        String script = ProotDesktopPreset.buildEmbeddedX11LaunchScript(apkPath, nativeLibDir, safeAlias, desktop, gpu, audio);
                        ShellResult sr = mShellRunner.run(cwd, script, 60, session.cancelFlag, session.activeProcess);
                        if (sr.exitCode == 0 && !sr.timedOut && pm != null) {
                            pm.savePreferences(desktop, gpu);
                            pm.recordDistroUsed(safeAlias);
                        }
                        return res.put("ok", sr.exitCode == 0 && !sr.timedOut)
                            .put("exit_code", sr.exitCode)
                            .put("output", "[proot_desktop_control: launch " + safeAlias + " (" + desktop + ", gpu=" + gpu
                                + ") | exit " + sr.exitCode + "]\n" + sr.output);
                    }
                    return res.put("ok", false).put("output",
                        "Unsupported proot_desktop_control action '" + action + "'. Use 'status', 'launch', or 'stop'.");
                }

                default:
                    return res.put("ok", false).put("output", "Unknown tool: " + toolName
                        + ". Available tools: list_files, search_code, read_file, write_file, edit_file, delete_file, download_file, run_termux_command, run_gradle_verify, proot_list_distros, proot_install_distro, proot_exec, proot_setup_desktop, proot_install_app, proot_desktop_control.");
            }
        } catch (Exception e) {
            try {
                res.put("ok", false).put("output", e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
            } catch (Exception ignored) {
            }
            return res;
        }
    }

    private static void snapshotForRollback(@NonNull TurnCheckpoint cp, @NonNull String relPath, @NonNull File target) throws IOException {
        if (cp.originals.containsKey(relPath)) return;
        if (target.isFile()) {
            try (FileInputStream fis = new FileInputStream(target);
                 ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
                byte[] buf = new byte[16384];
                int n;
                while ((n = fis.read(buf)) > 0) baos.write(buf, 0, n);
                cp.originals.put(relPath, baos.toByteArray());
            }
        } else {
            cp.originals.put(relPath, null);
        }
    }

    private static boolean isPrivilegedTool(@NonNull String toolName, @NonNull JSONObject args) {
        if ("proot_desktop_control".equals(toolName)) {
            String act = firstNonEmpty(args, "action", "op", "mode", "command", "value").toLowerCase(Locale.US);
            return !act.isEmpty() && !"status".equals(act);
        }
        return "write_file".equals(toolName)
            || "edit_file".equals(toolName)
            || "delete_file".equals(toolName)
            || "download_file".equals(toolName)
            || "run_termux_command".equals(toolName)
            || "run_gradle_verify".equals(toolName)
            || "proot_install_distro".equals(toolName)
            || "proot_exec".equals(toolName)
            || "proot_setup_desktop".equals(toolName)
            || "proot_install_app".equals(toolName);
    }

    @Nullable
    public static String checkDangerousCommand(@NonNull String command) {
        String norm = command.replaceAll("\\s+", " ").trim().toLowerCase(Locale.US);
        if (norm.contains("rm -rf / ") || norm.endsWith("rm -rf /") || norm.contains("rm -rf /*")
                || norm.contains("rm -rf $home") || norm.contains("rm -rf ~")
                || norm.contains("rm -rf /data") || norm.contains("rm -rf /sdcard")) {
            return "Recursive root/home deletion is not permitted.";
        }
        if (norm.contains("mkfs.") || norm.contains("dd if=") || norm.contains(":(){ :|:& };:")) {
            return "Destructive disk/system command blocked.";
        }
        return null;
    }

    // =========================================================================
    // PROMPTS & ACTION PARSER
    // =========================================================================

    @NonNull
    private static String buildClaudeCodeSystemPrompt(@Nullable JSONObject project,
                                                      @Nullable File projectDir,
                                                      @Nullable List<AiAndroidSkillRegistry.SkillPack> activeSkills) {
        String projInfo = project != null
            ? ("Active Project: " + project.optString("name")
                + " | Package: " + project.optString("package_name")
                + " | Language: " + project.optString("language")
                + " | Path: " + (projectDir != null ? projectDir.getAbsolutePath() : ""))
            : "Active Project: None selected.";

        return "You are an autonomous Claude Code-style Android Engineer running directly inside GitForge Studio on Android + Termux.\n"
            + projInfo + "\n\n"
            + "CORE PRINCIPLES (ACT LIKE CLAUDE CODE):\n"
            + "1. TAKE REAL ACTION — NEVER just tell the user that a file is missing or that they should create/download it themselves! Use your tools to ACTUALLY create missing files (write_file), download missing files/assets/libraries into the project (download_file or run_termux_command with curl/wget/git), generate debug keystores (run_termux_command with keytool), edit code (edit_file), and verify with Gradle (run_gradle_verify).\n"
            + "2. INSPECT BEFORE EDITING — use list_files, search_code, and read_file to inspect exact file paths and lines before modifying code.\n"
            + "3. SURGICAL EDITS — prefer edit_file with verbatim search/replace blocks over full rewrites for existing files.\n"
            + "4. VERIFY FIXES — after fixing a build or code bug, run run_gradle_verify (e.g. :app:processDebugResources or :app:compileDebugJavaWithJavac) when appropriate so you confirm the fix actually compiles.\n"
            + "5. NEVER touch private release keystores or print secret tokens.\n\n"
            + AiAndroidSkillRegistry.renderSkillPromptSection(activeSkills)
            + "AVAILABLE TOOLS (call one or more per step):\n"
            + "- list_files: {\"dir\": \"relative/dir/or/empty\"}\n"
            + "- search_code: {\"query\": \"symbolOrText\"}\n"
            + "- read_file: {\"path\": \"relative/path\", \"start_line\": 1, \"end_line\": 200}\n"
            + "- write_file: {\"path\": \"relative/path\", \"content\": \"full file text\"}\n"
            + "- edit_file: {\"path\": \"relative/path\", \"search\": \"exact verbatim text\", \"replace\": \"replacement text\"}\n"
            + "- delete_file: {\"path\": \"relative/path\"}\n"
            + "- download_file: {\"url\": \"https://...\", \"dest_path\": \"relative/path/in/project\"}\n"
            + "- run_termux_command: {\"command\": \"shell command run in project root with Termux PATH/JAVA_HOME/ANDROID_HOME\", \"timeout_sec\": 90}\n"
            + "- run_gradle_verify: {\"task\": \":app:compileDebugJavaWithJavac\"}\n"
            + "- proot_list_distros: {\"target_distro\": \"optional installed alias\"} (inspect installed PRoot Linux containers, modified presets, embedded X11/PulseAudio/VirGL status, and 1-tap desktop apps)\n"
            + "- proot_install_distro: {\"alias\": \"ubuntu|debian|kali|alpine|archlinux|fedora or OCI image\", \"custom_name\": \"optional\", \"setup_desktop\": true, \"desktop\": \"xfce|lxqt|openbox\"}\n"
            + "- proot_exec: {\"alias\": \"ubuntu\", \"command\": \"shell command inside PRoot Linux container\", \"timeout_sec\": 120}\n"
            + "- proot_setup_desktop: {\"alias\": \"ubuntu\", \"desktop\": \"xfce|lxqt|openbox\"}\n"
            + "- proot_install_app: {\"alias\": \"ubuntu\", \"app_id\": \"vscode|chromium|firefox|dev_suite|libreoffice|gimp|vlc|inkscape|krita|audacity|geany|blender|filezilla|thunderbird|evince|sqlitebrowser|qbittorrent|sec_tools\"}\n"
            + "- proot_desktop_control: {\"action\": \"status|launch|stop\", \"alias\": \"ubuntu\", \"desktop\": \"xfce|lxqt|openbox\", \"gpu\": \"software|virgl|turnip\", \"audio\": true}\n\n"
            + "STRICT RESPONSE FORMAT:\n"
            + "Respond ONLY with a single valid JSON object (no prose outside JSON). Always nest parameters inside \"args\": {...}:\n"
            + "{\n"
            + "  \"thought\": \"Brief 1-2 sentence plan of what you are doing next\",\n"
            + "  \"tool_calls\": [\n"
            + "    {\"tool\": \"write_file\", \"args\": {\"path\": \"app/src/main/res/values/colors.xml\", \"content\": \"<resources>...</resources>\"}},\n"
            + "    {\"tool\": \"run_termux_command\", \"args\": {\"command\": \"ls -la app/\"}}\n"
            + "  ],\n"
            + "  \"final_response\": \"\"\n"
            + "}\n"
            + "When you have finished all tool actions and verified the result, set \"tool_calls\": [] and put your concise, clear final answer in \"final_response\".";
    }

    @NonNull
    private String buildInitialTurnPayload(@NonNull String userPrompt, @NonNull String buildLog,
                                           @Nullable File projectDir, @Nullable JSONArray attachedFiles) {
        StringBuilder sb = new StringBuilder();
        sb.append("USER MESSAGE:\n").append(userPrompt).append("\n");
        if (!buildLog.isEmpty()) {
            String trimmed = buildLog.length() > 10_000 ? buildLog.substring(buildLog.length() - 10_000) : buildLog;
            sb.append("\nATTACHED BUILD / COMPILER ERROR LOG:\n").append(trimmed).append("\n");
        }
        if (projectDir != null && attachedFiles != null && attachedFiles.length() > 0) {
            sb.append("\nATTACHED CONTEXT FILES:\n");
            for (int i = 0; i < Math.min(5, attachedFiles.length()); i++) {
                String p = attachedFiles.optString(i, "").trim();
                if (p.isEmpty()) continue;
                try {
                    File f = mProjects.resolveSafeProjectFile(projectDir, p);
                    if (f.isFile() && f.length() <= 128 * 1024) {
                        sb.append("--- ").append(p).append(" ---\n")
                          .append(ApkBuilderUtils.truncate(BuildRequirementDetector.readFileQuietly(f), 6000)).append("\n");
                    } else {
                        sb.append("- ").append(p).append(" (does not exist yet)\n");
                    }
                } catch (Exception ignored) {
                }
            }
        }
        return sb.toString();
    }

    private static final Set<String> TOOL_ENVELOPE_KEYS = new HashSet<>(Arrays.asList(
        "tool", "name", "action", "type", "id", "call_id", "function",
        "args", "arguments", "parameters", "params", "input", "payload"
    ));

    @NonNull
    public static JSONObject parseAgentActionPayload(@NonNull String rawText) {
        JSONObject parsed = AiAppAssistantEngine.extractStructuredAgentJson(rawText);
        try {
            // Normalize alternate array keys ("actions", "calls", "tools") -> "tool_calls"
            if (!parsed.has("tool_calls")) {
                for (String alt : new String[]{"actions", "calls", "tools"}) {
                    JSONArray arr = parsed.optJSONArray(alt);
                    if (arr != null) {
                        parsed.put("tool_calls", arr);
                        break;
                    }
                }
            }
            // Normalize singular tool_call object -> tool_calls array
            if (!parsed.has("tool_calls") && parsed.has("tool_call")) {
                JSONObject single = parsed.optJSONObject("tool_call");
                if (single != null) {
                    parsed.put("tool_calls", new JSONArray().put(single));
                }
            }
            // Normalize root-level single tool object: {"tool": "write_file", "path": "...", "content": "..."}
            if (!parsed.has("tool_calls") && (parsed.has("tool") || parsed.has("function")
                    || (parsed.has("name") && (parsed.has("args") || parsed.has("arguments") || parsed.has("parameters") || parsed.has("input") || parsed.has("path") || parsed.has("command"))))) {
                JSONObject singleCopy = new JSONObject(parsed.toString());
                parsed.put("tool_calls", new JSONArray().put(singleCopy));
            }
            if (!parsed.has("final_response") && parsed.has("analysis") && parsed.optJSONArray("tool_calls") == null) {
                parsed.put("final_response", parsed.optString("analysis", ""));
            }
            if (!parsed.has("final_response") && parsed.has("response") && parsed.optJSONArray("tool_calls") == null) {
                parsed.put("final_response", parsed.optString("response", ""));
            }
        } catch (Exception ignored) {
        }
        return parsed;
    }

    @NonNull
    public static String extractCanonicalToolName(@NonNull JSONObject tc) {
        String raw = firstNonEmpty(tc, "tool", "name", "action");
        if (raw.isEmpty()) {
            JSONObject fn = tc.optJSONObject("function");
            if (fn != null) raw = firstNonEmpty(fn, "name", "tool");
        }
        String norm = raw.trim().toLowerCase(Locale.US).replace('-', '_');
        switch (norm) {
            case "write_file":
            case "create_file":
            case "save_file":
            case "write":
                return "write_file";
            case "edit_file":
            case "patch_file":
            case "replace_in_file":
            case "modify_file":
            case "update_file":
            case "edit":
                return "edit_file";
            case "read_file":
            case "view_file":
            case "cat_file":
            case "open_file":
            case "read":
                return "read_file";
            case "list_files":
            case "list_dir":
            case "list_directory":
            case "ls":
                return "list_files";
            case "search_code":
            case "search_files":
            case "find_in_files":
            case "grep":
            case "search":
                return "search_code";
            case "delete_file":
            case "remove_file":
            case "rm":
                return "delete_file";
            case "download_file":
            case "fetch_file":
            case "download":
                return "download_file";
            case "run_termux_command":
            case "run_command":
            case "run_shell":
            case "execute_command":
            case "bash":
            case "shell":
            case "exec":
            case "termux":
                return "run_termux_command";
            case "run_gradle_verify":
            case "run_gradle":
            case "gradle_verify":
            case "gradle_build":
            case "verify_build":
            case "gradle":
                return "run_gradle_verify";
            case "proot_list_distros":
            case "list_proot_distros":
            case "proot_list":
            case "proot_status":
            case "list_distros":
                return "proot_list_distros";
            case "proot_install_distro":
            case "install_proot_distro":
            case "proot_install":
                return "proot_install_distro";
            case "proot_exec":
            case "proot_run":
            case "run_proot_command":
            case "linux_exec":
                return "proot_exec";
            case "proot_setup_desktop":
            case "setup_proot_desktop":
            case "proot_desktop_setup":
                return "proot_setup_desktop";
            case "proot_install_app":
            case "install_proot_app":
            case "proot_app_install":
                return "proot_install_app";
            case "proot_desktop_control":
            case "proot_launch_desktop":
            case "proot_stop_desktop":
            case "proot_x11":
                return "proot_desktop_control";
            default:
                return norm;
        }
    }

    @NonNull
    public static JSONObject extractNormalizedToolArgs(@NonNull JSONObject tc, @NonNull String canonicalTool) {
        JSONObject out = new JSONObject();

        // 1. Check standard nested containers: args, arguments, parameters, params, input, payload
        Object container = null;
        for (String key : new String[]{"args", "arguments", "parameters", "params", "input", "payload"}) {
            if (tc.has(key) && !tc.isNull(key)) {
                container = tc.opt(key);
                break;
            }
        }
        // 2. Also check OpenAI-style function.arguments / function.parameters
        if (container == null) {
            JSONObject fn = tc.optJSONObject("function");
            if (fn != null) {
                for (String key : new String[]{"arguments", "args", "parameters", "params", "input"}) {
                    if (fn.has(key) && !fn.isNull(key)) {
                        container = fn.opt(key);
                        break;
                    }
                }
            }
        }

        if (container instanceof JSONObject) {
            copyJsonFields((JSONObject) container, out);
        } else if (container instanceof String) {
            String str = ((String) container).trim();
            if (str.startsWith("{")) {
                try {
                    copyJsonFields(new JSONObject(str), out);
                } catch (Exception ignored) {
                    mapScalarStringArg(canonicalTool, str, out);
                }
            } else if (!str.isEmpty()) {
                mapScalarStringArg(canonicalTool, str, out);
            }
        }

        // 3. Merge any flat top-level parameters on tc itself (e.g. {"tool":"write_file","path":"...","content":"..."})
        Iterator<String> it = tc.keys();
        while (it.hasNext()) {
            String k = it.next();
            if (TOOL_ENVELOPE_KEYS.contains(k.toLowerCase(Locale.US))) continue;
            if (!out.has(k) && !tc.isNull(k)) {
                try {
                    out.put(k, tc.opt(k));
                } catch (Exception ignored) {
                }
            }
        }
        return out;
    }

    private static void copyJsonFields(@NonNull JSONObject src, @NonNull JSONObject dst) {
        Iterator<String> it = src.keys();
        while (it.hasNext()) {
            String k = it.next();
            if (!src.isNull(k)) {
                try {
                    dst.put(k, src.opt(k));
                } catch (Exception ignored) {
                }
            }
        }
    }

    private static void mapScalarStringArg(@NonNull String canonicalTool, @NonNull String value, @NonNull JSONObject out) {
        try {
            switch (canonicalTool) {
                case "run_termux_command": out.put("command", value); break;
                case "read_file":
                case "delete_file": out.put("path", value); break;
                case "list_files": out.put("dir", value); break;
                case "search_code": out.put("query", value); break;
                case "run_gradle_verify": out.put("task", value); break;
                case "proot_list_distros": out.put("target_distro", value); break;
                case "proot_install_distro":
                case "proot_setup_desktop": out.put("alias", value); break;
                case "proot_desktop_control": out.put("action", value); break;
                default: out.put("value", value); break;
            }
        } catch (Exception ignored) {
        }
    }

    @NonNull
    private static String firstNonEmpty(@NonNull JSONObject obj, @NonNull String... keys) {
        for (String k : keys) {
            if (obj.has(k) && !obj.isNull(k)) {
                String v = obj.optString(k, "").trim();
                if (!v.isEmpty()) return v;
            }
        }
        return "";
    }

    @NonNull
    private static String firstStringPreserveWhitespace(@NonNull JSONObject obj, @NonNull String... keys) {
        for (String k : keys) {
            if (obj.has(k) && !obj.isNull(k)) {
                String v = obj.optString(k, "");
                if (!v.isEmpty()) return v;
            }
        }
        return "";
    }

    @NonNull
    private static List<String> jsonArrayToStringList(@Nullable JSONArray arr) {
        if (arr == null || arr.length() == 0) return Collections.emptyList();
        List<String> out = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            String v = arr.optString(i, "").trim();
            if (!v.isEmpty()) out.add(v);
        }
        return out;
    }

    @NonNull
    private static String listJsonKeys(@NonNull JSONObject obj) {
        List<String> keys = new ArrayList<>();
        Iterator<String> it = obj.keys();
        while (it.hasNext()) keys.add(it.next());
        return keys.toString();
    }

    // =========================================================================
    // HELPERS
    // =========================================================================

    @NonNull
    private AgentSession resolveOrCreateSession(@NonNull String ownerId, @Nullable String sessionId,
                                                @Nullable String projectId) {
        String cleanProj = projectId != null ? projectId.trim() : "";
        if (sessionId != null && !sessionId.trim().isEmpty()) {
            String sid = sessionId.trim();
            AgentSession existing = mSessions.get(sid);
            if (existing != null && ownerId.equals(existing.ownerId)) {
                if (!cleanProj.isEmpty()) existing.projectId = cleanProj;
                return existing;
            }
            AgentSession hydrated = hydrateSessionFromDb(sid, ownerId);
            if (hydrated != null) {
                if (!cleanProj.isEmpty()) hydrated.projectId = cleanProj;
                return hydrated;
            }
        }
        // Reuse latest in-memory session for this owner + project
        AgentSession latestMem = null;
        for (AgentSession s : mSessions.values()) {
            if (ownerId.equals(s.ownerId) && (cleanProj.isEmpty() || cleanProj.equals(s.projectId))) {
                if (latestMem == null || s.updatedAt > latestMem.updatedAt) latestMem = s;
            }
        }
        if (latestMem != null) return latestMem;

        // Hydrate latest persisted session from SQLite (survives app restarts!)
        JSONObject persisted = mDb.getLatestAgentSessionForProject(ownerId, cleanProj);
        if (persisted != null) {
            AgentSession hydrated = hydrateSessionFromRecord(persisted);
            if (hydrated != null) return hydrated;
        }

        String newId = "aisess_" + UUID.randomUUID().toString().substring(0, 12);
        AgentSession created = new AgentSession(newId, ownerId, cleanProj, System.currentTimeMillis());
        created.maxStepsPerTurn = mDefaultMaxStepsPerTurn;
        created.maxTokensPerTurn = mDefaultMaxTokensPerTurn;
        mSessions.put(newId, created);
        pruneIdleCachedSessions(newId);
        persistSession(created);
        return created;
    }

    public static final int MAX_CACHED_SESSIONS = 32;

    public int getInMemorySessionCount() {
        return mSessions.size();
    }

    /**
     * Evicts oldest idle (non-running, no pending approval) sessions from the in-memory cache
     * when it exceeds MAX_CACHED_SESSIONS. Sessions remain persisted in SQLite and rehydrate on demand.
     */
    private void pruneIdleCachedSessions(@Nullable String keepSessionId) {
        if (mSessions.size() <= MAX_CACHED_SESSIONS) return;
        List<AgentSession> candidates = new ArrayList<>();
        for (AgentSession s : mSessions.values()) {
            if (s == null) continue;
            if (keepSessionId != null && keepSessionId.equals(s.sessionId)) continue;
            if ("IDLE".equalsIgnoreCase(s.status) && s.pendingApproval == null && s.activeProcess.get() == null) {
                candidates.add(s);
            }
        }
        candidates.sort(Comparator.comparingLong(s -> s.updatedAt));
        int toRemove = mSessions.size() - MAX_CACHED_SESSIONS;
        for (int i = 0; i < candidates.size() && toRemove > 0; i++) {
            if (mSessions.remove(candidates.get(i).sessionId) != null) {
                toRemove--;
            }
        }
    }

    @Nullable
    private AgentSession hydrateSessionFromDb(@NonNull String sessionId, @NonNull String ownerId) {
        JSONObject row = mDb.getAgentSession(sessionId, ownerId);
        return row != null ? hydrateSessionFromRecord(row) : null;
    }

    @Nullable
    private AgentSession hydrateSessionFromRecord(@NonNull JSONObject row) {
        String sid = row.optString("session_id", "").trim();
        String owner = row.optString("owner_id", "").trim();
        if (sid.isEmpty() || owner.isEmpty()) return null;
        AgentSession existing = mSessions.get(sid);
        if (existing != null) return existing;

        long createdAt = row.optLong("created_at", System.currentTimeMillis());
        AgentSession s = new AgentSession(sid, owner, row.optString("project_id", ""), createdAt);
        s.title = row.optString("title", "New AI Session");
        s.autoApprove = row.optBoolean("auto_approve", DEFAULT_AUTO_APPROVE);
        s.totalSteps = row.optInt("total_steps", 0);
        s.totalToolCalls = row.optInt("total_tool_calls", 0);
        s.totalInputTokens = row.optLong("total_input_tokens", 0L);
        s.totalOutputTokens = row.optLong("total_output_tokens", 0L);
        s.maxStepsPerTurn = row.optInt("max_steps_per_turn", mDefaultMaxStepsPerTurn);
        s.maxTokensPerTurn = row.optInt("max_tokens_per_turn", mDefaultMaxTokensPerTurn);
        s.updatedAt = row.optLong("updated_at", createdAt);
        // Any in-flight turn interrupted by process death cleanly recovers to IDLE on restart
        s.status = "IDLE";
        s.statusMessage = "Ready";

        try {
            JSONArray tl = new JSONArray(row.optString("timeline_json", "[]"));
            for (int i = 0; i < tl.length(); i++) {
                JSONObject item = tl.optJSONObject(i);
                if (item != null) s.timeline.add(item);
            }
        } catch (Exception e) {
            ApkBuilderUtils.logWarn("AiAgent", "Failed to parse persisted timeline for session " + sid, e);
        }
        try {
            JSONArray hist = new JSONArray(row.optString("llm_history_json", "[]"));
            for (int i = 0; i < hist.length(); i++) {
                JSONObject item = hist.optJSONObject(i);
                if (item != null) s.llmHistory.add(item);
            }
        } catch (Exception e) {
            ApkBuilderUtils.logWarn("AiAgent", "Failed to parse persisted llm_history for session " + sid, e);
        }
        mSessions.put(sid, s);
        pruneIdleCachedSessions(sid);
        return s;
    }

    private void persistSession(@NonNull AgentSession s) {
        try {
            s.updatedAt = System.currentTimeMillis();
            JSONArray tl = new JSONArray();
            synchronized (s.timeline) {
                int start = Math.max(0, s.timeline.size() - MAX_PERSISTED_TIMELINE_ITEMS);
                for (int i = start; i < s.timeline.size(); i++) {
                    tl.put(s.timeline.get(i));
                }
            }
            JSONArray hist = new JSONArray();
            synchronized (s.llmHistory) {
                int start = Math.max(0, s.llmHistory.size() - MAX_LLM_HISTORY_TURNS);
                for (int i = start; i < s.llmHistory.size(); i++) {
                    hist.put(s.llmHistory.get(i));
                }
            }
            JSONObject rec = new JSONObject()
                .put("session_id", s.sessionId)
                .put("owner_id", s.ownerId)
                .put("project_id", s.projectId != null ? s.projectId : "")
                .put("title", s.title != null ? s.title : "New AI Session")
                .put("status", s.status)
                .put("auto_approve", s.autoApprove)
                .put("timeline_json", tl.toString())
                .put("llm_history_json", hist.toString())
                .put("total_steps", s.totalSteps)
                .put("total_tool_calls", s.totalToolCalls)
                .put("total_input_tokens", s.totalInputTokens)
                .put("total_output_tokens", s.totalOutputTokens)
                .put("max_steps_per_turn", s.maxStepsPerTurn)
                .put("max_tokens_per_turn", s.maxTokensPerTurn)
                .put("created_at", s.createdAt)
                .put("updated_at", s.updatedAt);
            mDb.upsertAgentSession(rec);
        } catch (Exception ignored) {
        }
    }

    private void recordToolAudit(@NonNull AgentSession s, int step, @NonNull String toolName,
                                 @NonNull String summary, @NonNull String status, boolean mutated,
                                 @Nullable Integer exitCode, long durationMs, @NonNull String output) {
        try {
            JSONObject entry = new JSONObject()
                .put("id", "aud_" + UUID.randomUUID().toString().substring(0, 10))
                .put("session_id", s.sessionId)
                .put("owner_id", s.ownerId)
                .put("project_id", s.projectId != null ? s.projectId : "")
                .put("step", step)
                .put("tool_name", toolName)
                .put("args_summary", ApkBuilderUtils.truncate(summary, 220))
                .put("status", status)
                .put("mutated", mutated)
                .put("duration_ms", durationMs)
                .put("output_snippet", ApkBuilderUtils.truncate(output, 600))
                .put("created_at", System.currentTimeMillis());
            if (exitCode != null) entry.put("exit_code", exitCode.intValue());
            mDb.insertAgentAuditEntry(entry);
        } catch (Exception ignored) {
        }
    }

    private void persistCheckpoint(@NonNull AgentSession s, @NonNull TurnCheckpoint cp) {
        try {
            JSONObject map = new JSONObject();
            for (Map.Entry<String, byte[]> e : cp.originals.entrySet()) {
                byte[] bytes = e.getValue();
                if (bytes == null) {
                    map.put(e.getKey(), JSONObject.NULL);
                } else {
                    map.put(e.getKey(), Base64.encodeToString(bytes, Base64.NO_WRAP));
                }
            }
            mDb.upsertAgentCheckpoint(cp.batchId, s.sessionId, s.ownerId, cp.projectId, map.toString());
        } catch (Exception ignored) {
        }
    }

    @Nullable
    private TurnCheckpoint loadPersistedCheckpoint(@NonNull String batchId, @NonNull String sessionId,
                                                   @NonNull String ownerId) {
        try {
            JSONObject rec = mDb.getAgentCheckpoint(batchId, sessionId, ownerId);
            if (rec == null) return null;
            TurnCheckpoint cp = new TurnCheckpoint(batchId, rec.optString("project_id", ""));
            JSONObject map = new JSONObject(rec.optString("originals_json", "{}"));
            Iterator<String> keys = map.keys();
            while (keys.hasNext()) {
                String relPath = keys.next();
                if (map.isNull(relPath)) {
                    cp.originals.put(relPath, null);
                } else {
                    cp.originals.put(relPath, Base64.decode(map.optString(relPath, ""), Base64.DEFAULT));
                }
            }
            return cp;
        } catch (Exception ignored) {
            return null;
        }
    }

    private void cancelSessionInternal(@NonNull AgentSession s) {
        s.cancelFlag.set(true);
        Process p = s.activeProcess.getAndSet(null);
        if (p != null) {
            try { p.destroyForcibly(); } catch (Exception ignored) {}
        }
        PendingApproval pa = s.pendingApproval;
        if (pa != null) {
            pa.approved = false;
            pa.latch.countDown();
        }
        s.status = "IDLE";
        s.statusMessage = "Stopped";
    }

    private void appendLlmHistory(@NonNull AgentSession s, @NonNull String role, @NonNull String content) {
        try {
            synchronized (s.llmHistory) {
                s.llmHistory.add(new JSONObject().put("role", role).put("content", content));
                while (s.llmHistory.size() > MAX_LLM_HISTORY_TURNS) {
                    s.llmHistory.remove(0);
                }
            }
        } catch (Exception ignored) {
        }
    }

    private void appendAssistantReply(@NonNull AgentSession s, @NonNull String text,
                                      @NonNull String batchId, int mutatedFiles,
                                      @NonNull String providerName, @NonNull String modelId) {
        try {
            JSONObject item = new JSONObject()
                .put("id", "asst_" + UUID.randomUUID().toString().substring(0, 8))
                .put("type", "assistant")
                .put("text", text)
                .put("patch_batch_id", batchId)
                .put("mutated_files", mutatedFiles)
                .put("provider_name", providerName)
                .put("model_id", modelId)
                .put("active_skills", new JSONArray(s.activeSkills))
                .put("timestamp", System.currentTimeMillis());
            s.timeline.add(item);
            emitEvent(s, "assistant_message", item);
        } catch (Exception ignored) {
        }
    }

    private void emitEvent(@NonNull AgentSession s, @NonNull String kind, @NonNull JSONObject data) {
        BuildEventBus.publishAiAgentEvent(s.sessionId, s.ownerId, kind, data);
    }

    @NonNull
    private JSONObject serializeSession(@NonNull AgentSession s) {
        JSONObject out = new JSONObject();
        try {
            JSONArray tl = new JSONArray();
            synchronized (s.timeline) {
                for (JSONObject item : s.timeline) tl.put(item);
            }
            out.put("ok", true);
            out.put("session_id", s.sessionId);
            out.put("owner_id", s.ownerId);
            out.put("project_id", s.projectId);
            out.put("title", s.title);
            out.put("status", s.status);
            out.put("status_message", s.statusMessage);
            out.put("auto_approve", s.autoApprove);
            out.put("total_steps", s.totalSteps);
            out.put("total_tool_calls", s.totalToolCalls);
            out.put("total_input_tokens", s.totalInputTokens);
            out.put("total_output_tokens", s.totalOutputTokens);
            out.put("max_steps_per_turn", s.maxStepsPerTurn);
            out.put("max_tokens_per_turn", s.maxTokensPerTurn);
            out.put("active_skills", new JSONArray(s.activeSkills));
            out.put("updated_at", s.updatedAt);
            out.put("timeline", tl);
            PendingApproval pa = s.pendingApproval;
            if (pa != null) {
                out.put("pending_approval", new JSONObject()
                    .put("approval_id", pa.approvalId)
                    .put("tool", pa.toolName)
                    .put("args", pa.args));
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    @NonNull
    private static String summarizeToolCall(@NonNull String tool, @NonNull JSONObject args) {
        switch (tool) {
            case "list_files": {
                String d = firstNonEmpty(args, "dir", "directory", "path", "folder");
                return "📁 List files: " + (d.isEmpty() ? "." : d);
            }
            case "search_code": return "🔎 Search: " + firstNonEmpty(args, "query", "pattern", "text", "search", "keyword");
            case "read_file": return "📄 Read: " + firstNonEmpty(args, "path", "file_path", "filepath", "file", "filename");
            case "write_file": return "✨ Write file: " + firstNonEmpty(args, "path", "file_path", "filepath", "file", "filename", "target_path", "dest_path");
            case "edit_file": return "✏️ Edit file: " + firstNonEmpty(args, "path", "file_path", "filepath", "file", "filename");
            case "delete_file": return "🗑 Delete file: " + firstNonEmpty(args, "path", "file_path", "filepath", "file", "filename");
            case "download_file": return "⬇ Download -> " + firstNonEmpty(args, "dest_path", "path", "file_path", "destination", "output_path");
            case "run_termux_command": return "⌘ Termux: " + ApkBuilderUtils.truncate(firstNonEmpty(args, "command", "cmd", "shell_command", "bash_command", "script"), 72);
            case "run_gradle_verify": return "⚙ Gradle: " + firstNonEmpty(args, "task", "gradle_task", "command");
            case "proot_list_distros": return "🐧 PRoot: List distros & X11 status";
            case "proot_install_distro": return "🐧 PRoot Install: " + firstNonEmpty(args, "alias", "distro", "image", "oci_image", "name");
            case "proot_exec": return "🐧 PRoot [" + firstNonEmpty(args, "alias", "distro", "container") + "]: " + ApkBuilderUtils.truncate(firstNonEmpty(args, "command", "cmd", "script"), 60);
            case "proot_setup_desktop": return "🖥 PRoot Setup Desktop: " + firstNonEmpty(args, "alias", "distro") + " (" + ProotDesktopPreset.normalizeDesktop(firstNonEmpty(args, "desktop", "de")) + ")";
            case "proot_install_app": return "📦 PRoot App: " + firstNonEmpty(args, "app_id", "app", "name") + " -> " + firstNonEmpty(args, "alias", "distro");
            case "proot_desktop_control": return "🖥 PRoot X11: " + firstNonEmpty(args, "action", "op", "mode") + (firstNonEmpty(args, "alias", "distro").isEmpty() ? "" : (" (" + firstNonEmpty(args, "alias", "distro") + ")"));
            default: return "🔧 " + tool;
        }
    }

    private static int countLiteralOccurrences(@NonNull String haystack, @NonNull String needle) {
        int cnt = 0, idx = 0;
        while ((idx = haystack.indexOf(needle, idx)) != -1) {
            cnt++;
            idx += needle.length();
        }
        return cnt;
    }



    @NonNull
    private static String tailString(@NonNull String s, int maxChars) {
        if (s.length() <= maxChars) return s;
        return "... (truncated)\n" + s.substring(s.length() - maxChars);
    }

    // =========================================================================
    // REAL TERMUX SHELL RUNNER & DIRECT FILE DOWNLOADER
    // =========================================================================

    public static final class DefaultTermuxShellRunner implements ShellRunner {
        @NonNull
        @Override
        public ShellResult run(@NonNull File workDir, @NonNull String command, int timeoutSec,
                               @NonNull AtomicBoolean cancelFlag,
                               @NonNull AtomicReference<Process> activeProcRef) throws Exception {
            File termuxSh = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "bin/sh");
            String shBin = (termuxSh.isFile() && termuxSh.canExecute()) ? termuxSh.getAbsolutePath() : "/system/bin/sh";
            if (!new File(shBin).isFile()) shBin = "/bin/sh";

            ProcessBuilder pb = new ProcessBuilder(shBin, "-c", command);
            pb.directory(workDir);
            pb.redirectErrorStream(true);
            Map<String, String> env = pb.environment();
            String prefix = TermuxConstants.TERMUX_PREFIX_DIR_PATH;
            String home = TermuxConstants.TERMUX_HOME_DIR_PATH;
            env.put("PREFIX", prefix);
            env.put("HOME", home);
            env.put("TMPDIR", prefix + "/tmp");
            env.put("LD_LIBRARY_PATH", prefix + "/lib");

            String androidHome = new File(home, "build-cache/android-sdk").getAbsolutePath();
            String gradleHome = new File(home, "build-cache/gradle").getAbsolutePath();
            env.put("ANDROID_HOME", androidHome);
            env.put("ANDROID_SDK_ROOT", androidHome);
            env.put("GRADLE_USER_HOME", gradleHome);

            // Auto-detect installed Termux OpenJDK if present
            File jvmDir = new File(prefix, "lib/jvm");
            String javaHome = null;
            if (jvmDir.isDirectory()) {
                File[] jdks = jvmDir.listFiles();
                if (jdks != null) {
                    Arrays.sort(jdks, Comparator.comparing(File::getName));
                    for (File j : jdks) {
                        if (j.isDirectory() && new File(j, "bin/java").isFile()) {
                            javaHome = j.getAbsolutePath();
                        }
                    }
                }
            }
            if (javaHome != null) env.put("JAVA_HOME", javaHome);
            String pathVal = (javaHome != null ? (javaHome + "/bin:") : "")
                + androidHome + "/platform-tools:" + prefix + "/bin:" + System.getenv("PATH");
            env.put("PATH", pathVal);

            Process proc = pb.start();
            activeProcRef.set(proc);
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            Thread reader = new Thread(() -> {
                try (InputStream is = proc.getInputStream()) {
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = is.read(buf)) > 0) {
                        if (baos.size() < 256 * 1024) baos.write(buf, 0, n);
                    }
                } catch (Exception ignored) {
                }
            }, "ApkBuilder-AiShellRead");
            reader.start();

            boolean finished = proc.waitFor(timeoutSec, TimeUnit.SECONDS);
            boolean timedOut = !finished;
            if (timedOut || cancelFlag.get()) {
                try { proc.destroyForcibly(); } catch (Exception ignored) {}
            }
            reader.join(2000L);
            activeProcRef.compareAndSet(proc, null);
            int exit = finished ? proc.exitValue() : -1;
            return new ShellResult(exit, new String(baos.toByteArray(), StandardCharsets.UTF_8), timedOut);
        }
    }

    public static boolean isBlockedDownloadHost(@Nullable String rawHost) {
        if (rawHost == null) return true;
        String host = rawHost.trim().toLowerCase(Locale.US);
        if (host.startsWith("[") && host.endsWith("]") && host.length() > 2) {
            host = host.substring(1, host.length() - 1);
        }
        if (host.isEmpty()) return true;
        if ("localhost".equals(host)
                || host.endsWith(".localhost")
                || host.endsWith(".local")
                || "ip6-localhost".equals(host)
                || "ip6-loopback".equals(host)
                || "metadata.google.internal".equals(host)
                || "0.0.0.0".equals(host)
                || "::1".equals(host)
                || "::".equals(host)) {
            return true;
        }
        // IPv4-mapped IPv6 literals (e.g., ::ffff:127.0.0.1)
        if (host.startsWith("::ffff:")) {
            return isBlockedDownloadHost(host.substring("::ffff:".length()));
        }
        // Unique local / link-local IPv6 literals
        if (host.contains(":") && (host.startsWith("fc") || host.startsWith("fd") || host.startsWith("fe80"))) {
            return true;
        }
        // IPv4 literal checks (loopback, RFC1918, link-local, 0.0.0.0/8, CGNAT 100.64.0.0/10)
        if (host.matches("^\\d{1,3}(\\.\\d{1,3}){3}$")) {
            String[] oct = host.split("\\.");
            try {
                int a = Integer.parseInt(oct[0]);
                int b = Integer.parseInt(oct[1]);
                if (a == 0 || a == 10 || a == 127) return true;
                if (a == 169 && b == 254) return true;
                if (a == 192 && b == 168) return true;
                if (a == 172 && b >= 16 && b <= 31) return true;
                if (a == 100 && b >= 64 && b <= 127) return true;
            } catch (NumberFormatException ignored) {
                return true;
            }
        }
        return false;
    }

    /**
     * Validates that a download URL targets a public HTTP(S) host (blocks loopback, link-local,
     * metadata, and private-network SSRF targets). When resolveDns is true, resolves the hostname
     * and verifies every returned IP address is public.
     */
    @NonNull
    public static URL validateDownloadUrl(@NonNull String urlStr, boolean resolveDns) throws IOException {
        URL url = new URL(urlStr);
        String proto = url.getProtocol() != null ? url.getProtocol().toLowerCase(Locale.US) : "";
        if (!"http".equals(proto) && !"https".equals(proto)) {
            throw new IOException("Blocked download URL scheme (only http/https allowed): " + proto);
        }
        String host = url.getHost();
        if (isBlockedDownloadHost(host)) {
            throw new IOException("Blocked download target host (loopback/private/internal address not allowed): " + host);
        }
        if (resolveDns) {
            InetAddress[] addrs = InetAddress.getAllByName(host);
            if (addrs == null || addrs.length == 0) {
                throw new IOException("Could not resolve host: " + host);
            }
            for (InetAddress addr : addrs) {
                if (addr.isLoopbackAddress()
                        || addr.isAnyLocalAddress()
                        || addr.isLinkLocalAddress()
                        || addr.isSiteLocalAddress()
                        || addr.isMulticastAddress()
                        || isBlockedDownloadHost(addr.getHostAddress())) {
                    throw new IOException("Blocked download target IP (loopback/private/internal): " + host);
                }
            }
        }
        return url;
    }

    public static final class DefaultHttpFileDownloader implements FileDownloader {
        private static final int MAX_REDIRECTS = 5;

        @NonNull
        @Override
        public JSONObject downloadTo(@NonNull String urlStr, @NonNull File destFile) throws Exception {
            File parent = destFile.getParentFile();
            if (parent != null && !parent.exists()) {
                //noinspection ResultOfMethodCallIgnored
                parent.mkdirs();
            }
            String currentUrl = urlStr;
            HttpURLConnection conn = null;
            for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
                URL validated = validateDownloadUrl(currentUrl, true);
                conn = (HttpURLConnection) validated.openConnection();
                conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(20_000);
                conn.setReadTimeout(90_000);
                conn.setRequestProperty("User-Agent", "GitForge-Studio-Android");
                int code = conn.getResponseCode();
                if (code == HttpURLConnection.HTTP_MOVED_PERM
                        || code == HttpURLConnection.HTTP_MOVED_TEMP
                        || code == HttpURLConnection.HTTP_SEE_OTHER
                        || code == 307 || code == 308) {
                    String location = conn.getHeaderField("Location");
                    conn.disconnect();
                    conn = null;
                    if (location == null || location.trim().isEmpty()) {
                        throw new IOException("Redirect without Location header from " + currentUrl);
                    }
                    if (hop == MAX_REDIRECTS) {
                        throw new IOException("Too many redirects downloading " + urlStr);
                    }
                    currentUrl = new URL(validated, location.trim()).toString();
                    continue;
                }
                if (code < 200 || code >= 300) {
                    conn.disconnect();
                    throw new IOException("HTTP " + code + " downloading " + currentUrl);
                }
                break;
            }
            if (conn == null) {
                throw new IOException("Failed to open connection for " + urlStr);
            }
            boolean completed = false;
            try {
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                long total = 0L;
                try (InputStream is = new BufferedInputStream(conn.getInputStream(), 32768);
                     OutputStream os = new BufferedOutputStream(new FileOutputStream(destFile), 32768)) {
                    byte[] buf = new byte[32768];
                    int n;
                    while ((n = is.read(buf)) > 0) {
                        total += n;
                        if (total > MAX_DOWNLOAD_BYTES) {
                            throw new IOException("Download exceeds 100 MiB safety limit.");
                        }
                        md.update(buf, 0, n);
                        os.write(buf, 0, n);
                    }
                    os.flush();
                }
                completed = true;
                byte[] digest = md.digest();
                StringBuilder hex = new StringBuilder();
                for (byte b : digest) hex.append(String.format(Locale.US, "%02x", b & 0xff));
                return new JSONObject()
                    .put("size_bytes", total)
                    .put("sha256", hex.toString());
            } finally {
                conn.disconnect();
                if (!completed && destFile.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    destFile.delete();
                }
            }
        }
    }
}
