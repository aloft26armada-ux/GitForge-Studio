package com.termux.app.apkbuilder;

import android.content.Context;
import android.content.SharedPreferences;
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
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Build-Aware AI Coding, Debugging & Surgical Patch Engine + Multi-Provider API Key
 * Auto-Detection & Live Model Fetching for Hybrid Android APK Builder.
 *
 * Capabilities:
 *  - Auto-detects API provider from API key format (Google Gemini, OpenAI, Anthropic Claude,
 *    OpenRouter, Groq, xAI Grok, DeepSeek, Mistral, Together, Fireworks, Perplexity, Custom).
 *  - Auto-fetches available models directly from the provider API using the configured key.
 *  - Encrypts API keys at rest with AES-256-GCM (AndroidKeyStore with 0600 fallback) and
 *    enforces strict per-owner isolation without ever returning raw keys to the frontend.
 *  - Inspects actual project files, build configs, and stack-trace line ranges before coding.
 *  - Produces validated surgical search/replace patches with unified diff previews, atomic
 *    application, and one-tap snapshot rollback.
 */
public final class AiAppAssistantEngine {

    private static final Pattern PAT_KT_ERR = Pattern.compile("^e:\\s+(?:file://)?(.+?):(\\d+):(\\d+)\\s+(.+)$");
    private static final Pattern PAT_JAVA_ERR = Pattern.compile("^(?:\\[GRADLE\\]\\s*)?(/[^:]+\\.java):(\\d+):\\s+error:\\s+(.+)$");
    private static final Pattern PAT_XML_ERR = Pattern.compile("^(?:\\[GRADLE\\]\\s*)?(?:ERROR:)?\\s*(/[^:]+\\.xml):(\\d+)(?::\\d+)?:\\s*(.+)$");
    private static final Pattern PAT_REL_FILE_REF = Pattern.compile("([A-Za-z0-9_./-]+\\.(?:java|kt|kts|xml|gradle|json|js|css|html|properties)):(\\d+)");

    private static final String ANDROID_KEYSTORE_PROVIDER = "AndroidKeyStore";
    private static final String KEYSTORE_ALIAS = "hybrid_apk_builder_ai_apikey_v1";

    public static final class HttpResponse {
        public final int statusCode;
        public final String body;
        public final Map<String, String> headers;

        public HttpResponse(int statusCode, @NonNull String body, @NonNull Map<String, String> headers) {
            this.statusCode = statusCode;
            this.body = body;
            this.headers = headers;
        }
    }

    public interface AiHttpClient {
        @NonNull
        HttpResponse request(@NonNull String method, @NonNull String fullUrl,
                             @NonNull Map<String, String> headers,
                             @Nullable String jsonBody) throws IOException;
    }

    public static final class ProviderSpec {
        public final String id;
        public final String displayName;
        public final String defaultBaseUrl;
        public final String protocol; // "gemini", "anthropic", "openai"
        public final String recommendedModel;

        public ProviderSpec(String id, String displayName, String defaultBaseUrl, String protocol, String recommendedModel) {
            this.id = id;
            this.displayName = displayName;
            this.defaultBaseUrl = defaultBaseUrl;
            this.protocol = protocol;
            this.recommendedModel = recommendedModel;
        }
    }

    private static final Map<String, ProviderSpec> PROVIDERS = new LinkedHashMap<>();
    static {
        addProvider("gemini", "Google Gemini", "https://generativelanguage.googleapis.com/v1beta", "gemini", "gemini-2.5-pro");
        addProvider("openai", "OpenAI", "https://api.openai.com/v1", "openai", "gpt-4.1");
        addProvider("anthropic", "Anthropic Claude", "https://api.anthropic.com/v1", "anthropic", "claude-sonnet-4-20250514");
        addProvider("openrouter", "OpenRouter", "https://openrouter.ai/api/v1", "openai", "google/gemini-2.5-pro");
        addProvider("groq", "Groq", "https://api.groq.com/openai/v1", "openai", "llama-3.3-70b-versatile");
        addProvider("xai", "xAI (Grok)", "https://api.x.ai/v1", "openai", "grok-3");
        addProvider("deepseek", "DeepSeek", "https://api.deepseek.com/v1", "openai", "deepseek-coder");
        addProvider("mistral", "Mistral AI", "https://api.mistral.ai/v1", "openai", "codestral-latest");
        addProvider("together", "Together AI", "https://api.together.xyz/v1", "openai", "Qwen/Qwen2.5-Coder-32B-Instruct");
        addProvider("fireworks", "Fireworks AI", "https://api.fireworks.ai/inference/v1", "openai", "accounts/fireworks/models/deepseek-v3");
        addProvider("perplexity", "Perplexity", "https://api.perplexity.ai", "openai", "sonar-pro");
        addProvider("custom", "Custom (OpenAI-Compatible)", "", "openai", "");
    }

    private static void addProvider(String id, String name, String baseUrl, String protocol, String rec) {
        PROVIDERS.put(id, new ProviderSpec(id, name, baseUrl, protocol, rec));
    }

    @Nullable
    private final Context mContext;
    @Nullable
    private final ApkBuilderDatabaseHelper mDb;
    private final ProjectManagerAndScaffolder mProjectManager;
    private final GlobalResourceCacheManager mCacheManager;
    @Nullable
    private final File mPrivateKeyDir;
    private final AiHttpClient mHttp;

    public AiAppAssistantEngine(@NonNull ProjectManagerAndScaffolder projectManager,
                                @NonNull GlobalResourceCacheManager cacheManager) {
        this(null, null, projectManager, cacheManager, null, new DefaultAiHttpClient());
    }

    public AiAppAssistantEngine(@Nullable Context context,
                                @Nullable ApkBuilderDatabaseHelper db,
                                @NonNull ProjectManagerAndScaffolder projectManager,
                                @NonNull GlobalResourceCacheManager cacheManager,
                                @Nullable File privateKeyDir,
                                @NonNull AiHttpClient httpClient) {
        this.mContext = context != null ? context.getApplicationContext() : null;
        this.mDb = db;
        this.mProjectManager = projectManager;
        this.mCacheManager = cacheManager;
        this.mPrivateKeyDir = privateKeyDir;
        this.mHttp = httpClient;
        if (mPrivateKeyDir != null && !mPrivateKeyDir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            mPrivateKeyDir.mkdirs();
        }
    }

    // =========================================================================
    // 1. API KEY PROVIDER AUTO-DETECTION & LIVE MODEL FETCHING
    // =========================================================================

    @NonNull
    public static String detectProviderFromApiKey(@Nullable String rawKey, @Nullable String customBaseUrl) {
        String k = rawKey != null ? rawKey.trim() : "";
        String url = customBaseUrl != null ? customBaseUrl.trim().toLowerCase(Locale.US) : "";

        // Explicit well-known key prefixes
        if (k.startsWith("AIza")) return "gemini";
        if (k.startsWith("sk-ant-")) return "anthropic";
        if (k.startsWith("sk-or-")) return "openrouter";
        if (k.startsWith("gsk_")) return "groq";
        if (k.startsWith("xai-")) return "xai";
        if (k.startsWith("pplx-")) return "perplexity";
        if (k.startsWith("fw_")) return "fireworks";
        if (k.startsWith("tgp_v1_") || k.startsWith("together_")) return "together";

        // Infer from custom Base URL if provided
        if (!url.isEmpty()) {
            if (url.contains("generativelanguage.googleapis.com")) return "gemini";
            if (url.contains("api.anthropic.com")) return "anthropic";
            if (url.contains("openrouter.ai")) return "openrouter";
            if (url.contains("api.groq.com")) return "groq";
            if (url.contains("api.x.ai")) return "xai";
            if (url.contains("api.deepseek.com")) return "deepseek";
            if (url.contains("api.mistral.ai")) return "mistral";
            if (url.contains("api.together.xyz")) return "together";
            if (url.contains("api.fireworks.ai")) return "fireworks";
            if (url.contains("api.perplexity.ai")) return "perplexity";
            if (url.contains("api.openai.com")) return "openai";
            return "custom";
        }

        if (k.startsWith("sk-proj-") || k.startsWith("sk-svcacct-") || k.startsWith("sk-")) {
            return "openai";
        }
        return k.isEmpty() ? "gemini" : "openai";
    }

    @NonNull
    public static ProviderSpec getProviderSpec(@Nullable String providerId) {
        String id = providerId != null ? providerId.trim().toLowerCase(Locale.US) : "";
        ProviderSpec spec = PROVIDERS.get(id);
        return spec != null ? spec : PROVIDERS.get("gemini");
    }

    @NonNull
    public static JSONArray getSupportedProvidersJson() {
        JSONArray arr = new JSONArray();
        for (ProviderSpec spec : PROVIDERS.values()) {
            try {
                arr.put(new JSONObject()
                    .put("id", spec.id)
                    .put("name", spec.displayName)
                    .put("default_base_url", spec.defaultBaseUrl)
                    .put("protocol", spec.protocol)
                    .put("recommended_model", spec.recommendedModel));
            } catch (Exception ignored) {
            }
        }
        return arr;
    }

    @NonNull
    public JSONObject getPublicAiConfig(@NonNull String ownerId) {
        String cleanOwner = GitHubIntegrationManager.normalizeOwnerId(ownerId);
        JSONObject raw = loadRawAiConfigWithLegacyFallback(cleanOwner);
        JSONObject out = new JSONObject();
        try {
            out.put("ok", true);
            boolean hasKey = raw != null && !raw.optString("api_key_encrypted", "").isEmpty();
            boolean connected = raw != null && raw.optBoolean("connected", false) && hasKey;
            String provider = raw != null && !raw.optString("provider", "").isEmpty()
                ? raw.optString("provider") : "gemini";
            ProviderSpec spec = getProviderSpec(provider);
            String baseUrl = raw != null && !raw.optString("base_url", "").isEmpty()
                ? raw.optString("base_url") : spec.defaultBaseUrl;
            String modelId = raw != null && !raw.optString("model_id", "").isEmpty()
                ? raw.optString("model_id") : spec.recommendedModel;

            JSONArray cachedModels = new JSONArray();
            if (raw != null) {
                try {
                    cachedModels = new JSONArray(raw.optString("cached_models_json", "[]"));
                } catch (Exception ignored) {
                }
            }

            JSONObject cfg = new JSONObject();
            cfg.put("owner_id", cleanOwner);
            cfg.put("connected", connected);
            cfg.put("has_api_key", hasKey);
            cfg.put("api_key_masked", hasKey ? raw.optString("api_key_masked", "••••••••") : "");
            cfg.put("provider", spec.id);
            cfg.put("provider_name", spec.displayName);
            cfg.put("protocol", spec.protocol);
            cfg.put("base_url", baseUrl);
            cfg.put("model_id", modelId);
            cfg.put("models", cachedModels);
            cfg.put("model_count", cachedModels.length());
            cfg.put("last_tested_at", raw != null ? raw.optLong("last_tested_at", 0L) : 0L);
            cfg.put("last_test_status", raw != null ? raw.optString("last_test_status", "") : "");
            cfg.put("updated_at", raw != null ? raw.optLong("updated_at", 0L) : 0L);

            out.put("config", cfg);
            out.put("supported_providers", getSupportedProvidersJson());
        } catch (Exception ignored) {
        }
        return out;
    }

    @NonNull
    public JSONObject saveAiConfig(@NonNull String ownerId, @NonNull JSONObject body) throws Exception {
        String cleanOwner = GitHubIntegrationManager.normalizeOwnerId(ownerId);
        JSONObject existing = loadRawAiConfigWithLegacyFallback(cleanOwner);

        String requestedProvider = body.optString("provider", existing != null ? existing.optString("provider", "auto") : "auto")
            .trim().toLowerCase(Locale.US);
        String customBaseUrl = body.optString("base_url", existing != null ? existing.optString("base_url", "") : "").trim();
        String newKey = body.optString("api_key", "").trim();
        String requestedModel = body.optString("model_id", existing != null ? existing.optString("model_id", "") : "").trim();
        boolean fetchModels = body.optBoolean("fetch_models", true);

        String encKey = existing != null ? existing.optString("api_key_encrypted", "") : "";
        String keyIv = existing != null ? existing.optString("api_key_iv", "") : "";
        String keyMasked = existing != null ? existing.optString("api_key_masked", "") : "";
        boolean connected = existing != null && existing.optBoolean("connected", false);
        String cachedModelsJson = existing != null ? existing.optString("cached_models_json", "[]") : "[]";

        String activeRawKey = newKey;
        if (!newKey.isEmpty()) {
            if (newKey.length() < 8) {
                throw new IllegalArgumentException("API key is too short.");
            }
            String[] enc = encryptSecret(newKey);
            encKey = enc[0];
            keyIv = enc[1];
            keyMasked = maskSecret(newKey);
            connected = true;
        } else {
            activeRawKey = loadDecryptedApiKey(cleanOwner);
            if (activeRawKey.isEmpty()) connected = false;
        }

        // Auto-detect provider if requestedProvider is "auto" or blank, or when pasting a recognizable key prefix
        String resolvedProvider;
        if (requestedProvider.isEmpty() || "auto".equals(requestedProvider)) {
            resolvedProvider = detectProviderFromApiKey(activeRawKey, customBaseUrl);
        } else {
            resolvedProvider = PROVIDERS.containsKey(requestedProvider) ? requestedProvider : detectProviderFromApiKey(activeRawKey, customBaseUrl);
        }

        ProviderSpec spec = getProviderSpec(resolvedProvider);
        String resolvedBaseUrl = (!customBaseUrl.isEmpty() && ("custom".equals(resolvedProvider) || body.has("base_url")))
            ? stripTrailingSlash(customBaseUrl) : spec.defaultBaseUrl;
        if (resolvedBaseUrl.isEmpty()) resolvedBaseUrl = spec.defaultBaseUrl;

        // If user switched providers (e.g. Gemini -> OpenAI), clear stale baseUrl/models from previous provider
        String prevProvider = existing != null ? existing.optString("provider", "") : "";
        if (!prevProvider.isEmpty() && !prevProvider.equals(resolvedProvider)) {
            if (!"custom".equals(resolvedProvider) && !body.optBoolean("keep_custom_base_url", false)) {
                resolvedBaseUrl = spec.defaultBaseUrl;
            }
            cachedModelsJson = "[]";
            if (!body.has("model_id") || requestedModel.isEmpty()) {
                requestedModel = spec.recommendedModel;
            }
        }

        JSONObject rec = new JSONObject();
        rec.put("owner_id", cleanOwner);
        rec.put("connected", connected);
        rec.put("provider", resolvedProvider);
        rec.put("base_url", resolvedBaseUrl);
        rec.put("api_key_encrypted", encKey);
        rec.put("api_key_iv", keyIv);
        rec.put("api_key_masked", keyMasked);
        rec.put("model_id", requestedModel.isEmpty() ? spec.recommendedModel : requestedModel);
        rec.put("cached_models_json", cachedModelsJson);
        rec.put("last_tested_at", existing != null ? existing.optLong("last_tested_at", 0L) : 0L);
        rec.put("last_test_status", existing != null ? existing.optString("last_test_status", "") : "");
        rec.put("updated_at", System.currentTimeMillis());

        if (mDb != null) mDb.upsertAiConfig(rec);

        // Immediately auto-fetch models from provider API when key is available
        if (fetchModels && !activeRawKey.isEmpty()) {
            JSONObject fetched = detectAndFetchModels(cleanOwner, new JSONObject()
                .put("provider", "auto".equals(requestedProvider) ? "auto" : resolvedProvider)
                .put("base_url", resolvedBaseUrl)
                .put("persist", true));
            JSONObject pub = getPublicAiConfig(cleanOwner);
            pub.put("fetch_result", fetched);
            if (!fetched.optBoolean("ok", false)) {
                pub.put("warning", fetched.optString("error", "Saved key, but could not fetch models."));
            }
            return pub;
        }

        return getPublicAiConfig(cleanOwner);
    }

    @NonNull
    public JSONObject disconnectAiConfig(@NonNull String ownerId) {
        String cleanOwner = GitHubIntegrationManager.normalizeOwnerId(ownerId);
        if (mDb != null) {
            JSONObject existing = mDb.getAiConfigRaw(cleanOwner);
            if (existing != null) {
                try {
                    existing.put("connected", false);
                    existing.put("api_key_encrypted", "");
                    existing.put("api_key_iv", "");
                    existing.put("api_key_masked", "");
                    existing.put("cached_models_json", "[]");
                    existing.put("last_test_status", "DISCONNECTED");
                    mDb.upsertAiConfig(existing);
                } catch (Exception ignored) {
                }
            }
            mDb.deleteAiConfig(cleanOwner);
        }
        // Clear legacy SharedPreferences key for default owner too
        if (mContext != null && ApkBuilderDatabaseHelper.DEFAULT_OWNER_ID.equals(cleanOwner)) {
            mContext.getSharedPreferences(ApkBuilderLocalServer.PREFS_SETTINGS, Context.MODE_PRIVATE)
                .edit().remove("gemini_api_key").apply();
        }
        JSONObject out = getPublicAiConfig(cleanOwner);
        try {
            out.put("disconnected", true);
        } catch (Exception ignored) {
        }
        return out;
    }

    /**
     * Auto-detects the provider from an API key (unsaved override or saved key),
     * validates credentials live against the provider's /models endpoint, fetches all
     * available models, picks the best coding model if none is set, and optionally persists.
     */
    @NonNull
    public JSONObject detectAndFetchModels(@NonNull String ownerId, @Nullable JSONObject body) {
        String cleanOwner = GitHubIntegrationManager.normalizeOwnerId(ownerId);
        JSONObject req = body != null ? body : new JSONObject();
        JSONObject out = new JSONObject();
        String rawKey = "";
        try {
            String overrideKey = req.optString("api_key", "").trim();
            boolean usingOverrideKey = !overrideKey.isEmpty();
            rawKey = usingOverrideKey ? overrideKey : loadDecryptedApiKey(cleanOwner);

            if (rawKey.isEmpty()) {
                return out.put("ok", false)
                    .put("error_code", "MISSING_API_KEY")
                    .put("error", "Enter an API key first to auto-detect provider and fetch models.");
            }

            JSONObject existing = loadRawAiConfigWithLegacyFallback(cleanOwner);
            String reqProvider = req.optString("provider", "auto").trim().toLowerCase(Locale.US);
            String reqBaseUrl = req.optString("base_url", "").trim();
            boolean persist = req.optBoolean("persist", !usingOverrideKey);

            boolean autoMode = reqProvider.isEmpty() || "auto".equals(reqProvider);
            String detectedProvider = autoMode
                ? detectProviderFromApiKey(rawKey, reqBaseUrl)
                : (PROVIDERS.containsKey(reqProvider) ? reqProvider : detectProviderFromApiKey(rawKey, reqBaseUrl));

            ProviderSpec spec = getProviderSpec(detectedProvider);
            String effectiveBaseUrl = !reqBaseUrl.isEmpty() ? stripTrailingSlash(reqBaseUrl) : spec.defaultBaseUrl;

            JSONArray models = null;
            String lastError = "";
            int lastHttp = 200;

            try {
                models = fetchModelsFromProvider(spec, effectiveBaseUrl, rawKey);
            } catch (ProviderHttpException phe) {
                lastHttp = phe.statusCode;
                lastError = phe.getMessage();
                // Smart probe: generic `sk-...` keys are shared by OpenAI, DeepSeek, and Mistral/etc.
                // If autoMode tried OpenAI and got 401, automatically probe DeepSeek before failing!
                if (autoMode && "openai".equals(detectedProvider) && phe.statusCode == 401
                        && !rawKey.startsWith("sk-proj-") && !rawKey.startsWith("sk-svcacct-")) {
                    ProviderSpec dsSpec = getProviderSpec("deepseek");
                    try {
                        models = fetchModelsFromProvider(dsSpec, dsSpec.defaultBaseUrl, rawKey);
                        detectedProvider = "deepseek";
                        spec = dsSpec;
                        effectiveBaseUrl = dsSpec.defaultBaseUrl;
                        lastError = "";
                        lastHttp = 200;
                    } catch (Exception ignored) {
                        // Keep original OpenAI error
                    }
                }
            }

            if (models == null) {
                if (persist && existing != null && mDb != null) {
                    existing.put("connected", false);
                    existing.put("last_tested_at", System.currentTimeMillis());
                    existing.put("last_test_status", "FAILED_HTTP_" + lastHttp);
                    mDb.upsertAiConfig(existing);
                }
                return out.put("ok", false)
                    .put("provider", detectedProvider)
                    .put("provider_name", spec.displayName)
                    .put("error_code", lastHttp == 401 ? "INVALID_API_KEY" : (lastHttp == 429 ? "RATE_LIMITED" : "FETCH_MODELS_FAILED"))
                    .put("error", redactSecret(lastError.isEmpty() ? "Failed to fetch models from " + spec.displayName : lastError, rawKey));
            }

            // Pick best model (preserve user's current model if it exists in the fetched list)
            String currentModel = existing != null ? existing.optString("model_id", "").trim() : "";
            String selectedModel = pickBestModel(models, currentModel, spec.recommendedModel);

            if (persist && mDb != null) {
                JSONObject rec = existing != null ? existing : new JSONObject();
                rec.put("owner_id", cleanOwner);
                rec.put("connected", true);
                rec.put("provider", detectedProvider);
                rec.put("base_url", effectiveBaseUrl);
                if (usingOverrideKey) {
                    String[] enc = encryptSecret(rawKey);
                    rec.put("api_key_encrypted", enc[0]);
                    rec.put("api_key_iv", enc[1]);
                    rec.put("api_key_masked", maskSecret(rawKey));
                }
                rec.put("model_id", selectedModel);
                rec.put("cached_models_json", models.toString());
                rec.put("last_tested_at", System.currentTimeMillis());
                rec.put("last_test_status", "CONNECTED (" + models.length() + " models)");
                rec.put("updated_at", System.currentTimeMillis());
                mDb.upsertAiConfig(rec);
            }

            out.put("ok", true);
            out.put("connected", true);
            out.put("provider", detectedProvider);
            out.put("provider_name", spec.displayName);
            out.put("protocol", spec.protocol);
            out.put("base_url", effectiveBaseUrl);
            out.put("recommended_model", selectedModel);
            out.put("models", models);
            out.put("model_count", models.length());
            return out;
        } catch (IOException ioe) {
            try {
                out.put("ok", false)
                    .put("error_code", "NETWORK_ERROR")
                    .put("error", "Network error connecting to AI provider: " + redactSecret(String.valueOf(ioe.getMessage()), rawKey));
            } catch (Exception ignored) {
            }
            return out;
        } catch (Exception e) {
            try {
                out.put("ok", false)
                    .put("error_code", "AI_CONFIG_ERROR")
                    .put("error", redactSecret(e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName(), rawKey));
            } catch (Exception ignored) {
            }
            return out;
        }
    }

    private static final class ProviderHttpException extends Exception {
        final int statusCode;
        ProviderHttpException(int statusCode, String msg) {
            super(msg);
            this.statusCode = statusCode;
        }
    }

    @NonNull
    private JSONArray fetchModelsFromProvider(@NonNull ProviderSpec spec, @NonNull String baseUrl,
                                              @NonNull String apiKey) throws Exception {
        String cleanBase = stripTrailingSlash(baseUrl.isEmpty() ? spec.defaultBaseUrl : baseUrl);
        if (cleanBase.isEmpty()) {
            throw new IllegalArgumentException("Custom provider requires a valid Base URL (e.g. https://api.example.com/v1).");
        }

        if ("gemini".equals(spec.protocol)) {
            String url = cleanBase + "/models?key=" + URLEncoder.encode(apiKey, "UTF-8") + "&pageSize=100";
            HttpResponse resp = mHttp.request("GET", url, Collections.emptyMap(), null);
            if (resp.statusCode < 200 || resp.statusCode >= 300) {
                throw new ProviderHttpException(resp.statusCode, extractProviderError(resp, spec.displayName, apiKey));
            }
            JSONObject root = parseJsonObjectSafe(resp.body);
            JSONArray rawModels = root.optJSONArray("models");
            List<JSONObject> parsed = new ArrayList<>();
            if (rawModels != null) {
                for (int i = 0; i < rawModels.length(); i++) {
                    JSONObject m = rawModels.optJSONObject(i);
                    if (m == null) continue;
                    JSONArray methods = m.optJSONArray("supportedGenerationMethods");
                    boolean supportsGen = methods == null || methods.length() == 0;
                    if (methods != null) {
                        for (int j = 0; j < methods.length(); j++) {
                            if ("generateContent".equals(methods.optString(j))) {
                                supportsGen = true;
                                break;
                            }
                        }
                    }
                    if (!supportsGen) continue;
                    String id = m.optString("name", "").replaceFirst("^models/", "");
                    if (id.isEmpty() || id.contains("embedding") || id.contains("aqa") || id.contains("imagen")) continue;
                    JSONObject item = new JSONObject();
                    item.put("id", id);
                    item.put("name", m.optString("displayName", id));
                    item.put("context_length", m.optInt("inputTokenLimit", 0));
                    parsed.add(item);
                }
            }
            return sortModelsForCoding(parsed);
        }

        if ("anthropic".equals(spec.protocol)) {
            Map<String, String> hdrs = new HashMap<>();
            hdrs.put("x-api-key", apiKey);
            hdrs.put("anthropic-version", "2023-06-01");
            HttpResponse resp = mHttp.request("GET", cleanBase + "/models?limit=100", hdrs, null);
            if (resp.statusCode < 200 || resp.statusCode >= 300) {
                throw new ProviderHttpException(resp.statusCode, extractProviderError(resp, spec.displayName, apiKey));
            }
            JSONObject root = parseJsonObjectSafe(resp.body);
            JSONArray data = root.optJSONArray("data");
            List<JSONObject> parsed = new ArrayList<>();
            if (data != null) {
                for (int i = 0; i < data.length(); i++) {
                    JSONObject m = data.optJSONObject(i);
                    if (m == null) continue;
                    String id = m.optString("id", "").trim();
                    if (id.isEmpty()) continue;
                    parsed.add(new JSONObject()
                        .put("id", id)
                        .put("name", m.optString("display_name", id))
                        .put("context_length", m.optInt("context_length", 200000)));
                }
            }
            return sortModelsForCoding(parsed);
        }

        // Perplexity does not expose GET /models publicly; return verified catalog
        if ("perplexity".equals(spec.id)) {
            JSONArray sonar = new JSONArray();
            for (String mId : new String[]{"sonar-pro", "sonar-reasoning-pro", "sonar-reasoning", "sonar"}) {
                sonar.put(new JSONObject().put("id", mId).put("name", mId).put("context_length", 128000));
            }
            return sonar;
        }

        // Standard OpenAI-compatible GET {baseUrl}/models
        Map<String, String> hdrs = new HashMap<>();
        hdrs.put("Authorization", "Bearer " + apiKey);
        HttpResponse resp = mHttp.request("GET", cleanBase + "/models", hdrs, null);
        if (resp.statusCode < 200 || resp.statusCode >= 300) {
            throw new ProviderHttpException(resp.statusCode, extractProviderError(resp, spec.displayName, apiKey));
        }

        JSONArray rawArr = null;
        String trimmed = resp.body.trim();
        if (trimmed.startsWith("[")) {
            rawArr = parseJsonArraySafe(trimmed);
        } else {
            JSONObject root = parseJsonObjectSafe(trimmed);
            rawArr = root.optJSONArray("data");
            if (rawArr == null) rawArr = root.optJSONArray("models");
        }

        List<JSONObject> parsed = new ArrayList<>();
        List<JSONObject> allNonEmpty = new ArrayList<>();
        if (rawArr != null) {
            for (int i = 0; i < rawArr.length(); i++) {
                JSONObject m = rawArr.optJSONObject(i);
                if (m == null) continue;
                String id = m.optString("id", "").trim();
                if (id.isEmpty()) continue;
                JSONObject item = new JSONObject()
                    .put("id", id)
                    .put("name", m.optString("name", id))
                    .put("context_length", m.optInt("context_length", 0));
                allNonEmpty.add(item);

                String low = id.toLowerCase(Locale.US);
                if (low.contains("embedding") || low.contains("whisper") || low.contains("tts-")
                        || low.contains("dall-e") || low.contains("moderation") || low.contains("realtime")
                        || low.contains("transcribe") || low.contains("audio-preview")) {
                    continue;
                }
                parsed.add(item);
            }
        }
        return sortModelsForCoding(parsed.isEmpty() ? allNonEmpty : parsed);
    }

    @NonNull
    private static JSONArray sortModelsForCoding(@NonNull List<JSONObject> list) {
        Collections.sort(list, Comparator
            .comparingInt((JSONObject o) -> -scoreCodingModel(o.optString("id", "")))
            .thenComparing(o -> o.optString("id", "")));
        JSONArray out = new JSONArray();
        Set<String> seen = new LinkedHashSet<>();
        for (JSONObject o : list) {
            String id = o.optString("id", "");
            if (seen.add(id)) out.put(o);
        }
        return out;
    }

    private static int scoreCodingModel(@NonNull String id) {
        String l = id.toLowerCase(Locale.US);
        int score = 0;
        if (l.contains("2.5-pro") || l.contains("3-pro") || l.contains("sonnet-4") || l.contains("opus-4") || l.contains("gpt-5") || l.contains("gpt-4.1")) score += 100;
        if (l.contains("coder") || l.contains("codestral") || l.contains("o3") || l.contains("o4-mini")) score += 85;
        if (l.contains("2.5-flash") || l.contains("claude-3-7") || l.contains("claude-3-5-sonnet") || l.contains("gpt-4o") || l.contains("grok-3") || l.contains("deepseek-reasoner")) score += 75;
        if (l.contains("flash") || l.contains("sonnet") || l.contains("70b") || l.contains("deepseek-chat")) score += 50;
        if (l.contains("mini") || l.contains("haiku") || l.contains("lite")) score += 25;
        if (l.contains("preview") || l.contains("exp")) score -= 5;
        return score;
    }

    @NonNull
    private static String pickBestModel(@NonNull JSONArray models, @Nullable String currentModel, @Nullable String rec) {
        if (currentModel != null && !currentModel.isEmpty()) {
            for (int i = 0; i < models.length(); i++) {
                JSONObject m = models.optJSONObject(i);
                if (m != null && currentModel.equals(m.optString("id"))) {
                    return currentModel;
                }
            }
        }
        if (rec != null && !rec.isEmpty()) {
            for (int i = 0; i < models.length(); i++) {
                JSONObject m = models.optJSONObject(i);
                if (m != null && rec.equals(m.optString("id"))) {
                    return rec;
                }
            }
        }
        if (models.length() > 0) {
            JSONObject first = models.optJSONObject(0);
            if (first != null && !first.optString("id", "").isEmpty()) {
                return first.optString("id");
            }
        }
        return rec != null ? rec : "";
    }

    // Unified diff preview helper shared with AiAgentOrchestrator
    @NonNull
    public static String buildUnifiedDiffPreview(@NonNull String relPath, @NonNull String search, @NonNull String replace) {
        StringBuilder sb = new StringBuilder();
        sb.append("--- a/").append(relPath).append('\n');
        sb.append("+++ b/").append(relPath).append('\n');
        if (!search.isEmpty()) {
            for (String l : search.split("\\r?\\n", -1)) {
                sb.append("- ").append(l).append('\n');
            }
        }
        if (!replace.isEmpty()) {
            for (String l : replace.split("\\r?\\n", -1)) {
                sb.append("+ ").append(l).append('\n');
            }
        }
        return sb.toString().trim();
    }

    @NonNull
    private String callProviderLlm(@NonNull ProviderSpec spec, @NonNull String baseUrl,
                                   @NonNull String apiKey, @NonNull String modelId,
                                   @NonNull String systemPrompt, @NonNull String userMessage) throws Exception {
        String cleanBase = stripTrailingSlash(baseUrl.isEmpty() ? spec.defaultBaseUrl : baseUrl);
        if (cleanBase.isEmpty()) throw new IllegalArgumentException("AI provider Base URL is empty.");
        String effectiveModel = modelId.isEmpty() ? spec.recommendedModel : modelId;

        if ("gemini".equals(spec.protocol)) {
            String url = cleanBase + "/models/" + URLEncoder.encode(effectiveModel, "UTF-8")
                + ":generateContent?key=" + URLEncoder.encode(apiKey, "UTF-8");
            JSONObject body = new JSONObject();
            body.put("systemInstruction", new JSONObject().put("parts",
                new JSONArray().put(new JSONObject().put("text", systemPrompt))));
            body.put("contents", new JSONArray().put(
                new JSONObject().put("role", "user").put("parts",
                    new JSONArray().put(new JSONObject().put("text", userMessage)))));
            body.put("generationConfig", new JSONObject().put("temperature", 0.15));

            Map<String, String> hdrs = new HashMap<>();
            hdrs.put("Content-Type", "application/json; charset=utf-8");
            HttpResponse resp = mHttp.request("POST", url, hdrs, body.toString());
            if (resp.statusCode < 200 || resp.statusCode >= 300) {
                throw new IOException(extractProviderError(resp, spec.displayName, apiKey));
            }
            JSONObject json = parseJsonObjectSafe(resp.body);
            JSONArray cands = json.optJSONArray("candidates");
            if (cands != null && cands.length() > 0) {
                JSONObject content = cands.getJSONObject(0).optJSONObject("content");
                JSONArray parts = content != null ? content.optJSONArray("parts") : null;
                if (parts != null && parts.length() > 0) {
                    StringBuilder sb = new StringBuilder();
                    for (int i = 0; i < parts.length(); i++) {
                        sb.append(parts.getJSONObject(i).optString("text", ""));
                    }
                    return sb.toString();
                }
            }
            throw new IOException("Gemini returned an empty response.");
        }

        if ("anthropic".equals(spec.protocol)) {
            String url = cleanBase + "/messages";
            JSONObject body = new JSONObject();
            body.put("model", effectiveModel);
            body.put("max_tokens", 4096);
            body.put("temperature", 0.15);
            body.put("system", systemPrompt);
            body.put("messages", new JSONArray().put(
                new JSONObject().put("role", "user").put("content", userMessage)));

            Map<String, String> hdrs = new HashMap<>();
            hdrs.put("Content-Type", "application/json; charset=utf-8");
            hdrs.put("x-api-key", apiKey);
            hdrs.put("anthropic-version", "2023-06-01");
            HttpResponse resp = mHttp.request("POST", url, hdrs, body.toString());
            if (resp.statusCode < 200 || resp.statusCode >= 300) {
                throw new IOException(extractProviderError(resp, spec.displayName, apiKey));
            }
            JSONObject json = parseJsonObjectSafe(resp.body);
            JSONArray content = json.optJSONArray("content");
            if (content != null && content.length() > 0) {
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < content.length(); i++) {
                    JSONObject blk = content.optJSONObject(i);
                    if (blk != null && "text".equals(blk.optString("type", "text"))) {
                        sb.append(blk.optString("text", ""));
                    }
                }
                return sb.toString();
            }
            throw new IOException("Anthropic returned an empty response.");
        }

        // OpenAI-compatible POST {baseUrl}/chat/completions
        String url = cleanBase + "/chat/completions";
        JSONObject body = new JSONObject();
        body.put("model", effectiveModel);
        body.put("temperature", 0.15);
        body.put("messages", new JSONArray()
            .put(new JSONObject().put("role", "system").put("content", systemPrompt))
            .put(new JSONObject().put("role", "user").put("content", userMessage)));

        Map<String, String> hdrs = new HashMap<>();
        hdrs.put("Content-Type", "application/json; charset=utf-8");
        hdrs.put("Authorization", "Bearer " + apiKey);
        if ("openrouter".equals(spec.id)) {
            hdrs.put("X-Title", "GitForge Studio");
        }
        HttpResponse resp = mHttp.request("POST", url, hdrs, body.toString());
        if (resp.statusCode < 200 || resp.statusCode >= 300) {
            throw new IOException(extractProviderError(resp, spec.displayName, apiKey));
        }
        JSONObject json = parseJsonObjectSafe(resp.body);
        JSONArray choices = json.optJSONArray("choices");
        if (choices != null && choices.length() > 0) {
            JSONObject msg = choices.getJSONObject(0).optJSONObject("message");
            if (msg != null) return msg.optString("content", "");
        }
        throw new IOException(spec.displayName + " returned an empty response.");
    }

    /**
     * Multi-turn conversation completion for the interactive Claude Code-style agent loop.
     * Reuses the owner's encrypted API key, auto-detected provider, base URL, and selected model.
     */
    @NonNull
    public JSONObject callConfiguredLlmConversation(@NonNull String ownerId,
                                                    @Nullable String modelOverride,
                                                    @NonNull String systemPrompt,
                                                    @NonNull List<JSONObject> turns) throws Exception {
        String cleanOwner = GitHubIntegrationManager.normalizeOwnerId(ownerId);
        JSONObject rawCfg = loadRawAiConfigWithLegacyFallback(cleanOwner);
        String apiKey = loadDecryptedApiKey(cleanOwner);
        if (apiKey.isEmpty()) {
            throw new IllegalStateException("MISSING_API_KEY: Configure an AI API key in AI Assistant -> API Key & Models first.");
        }
        String providerId = rawCfg != null && !rawCfg.optString("provider", "").isEmpty()
            ? rawCfg.optString("provider") : detectProviderFromApiKey(apiKey, "");
        ProviderSpec spec = getProviderSpec(providerId);
        String baseUrl = rawCfg != null && !rawCfg.optString("base_url", "").isEmpty()
            ? rawCfg.optString("base_url") : spec.defaultBaseUrl;
        String cleanBase = stripTrailingSlash(baseUrl.isEmpty() ? spec.defaultBaseUrl : baseUrl);
        if (cleanBase.isEmpty()) throw new IllegalArgumentException("AI provider Base URL is empty.");

        String effectiveModel = (modelOverride != null && !modelOverride.trim().isEmpty())
            ? modelOverride.trim()
            : (rawCfg != null && !rawCfg.optString("model_id", "").isEmpty() ? rawCfg.optString("model_id") : spec.recommendedModel);
        if (effectiveModel.isEmpty()) effectiveModel = spec.recommendedModel;

        String text;
        long inputTokens = 0L;
        long outputTokens = 0L;
        boolean usageEstimated = false;
        if ("gemini".equals(spec.protocol)) {
            String url = cleanBase + "/models/" + URLEncoder.encode(effectiveModel, "UTF-8")
                + ":generateContent?key=" + URLEncoder.encode(apiKey, "UTF-8");
            JSONArray contents = new JSONArray();
            for (JSONObject t : turns) {
                String role = "assistant".equals(t.optString("role")) ? "model" : "user";
                String content = t.optString("content", "");
                contents.put(new JSONObject()
                    .put("role", role)
                    .put("parts", new JSONArray().put(new JSONObject().put("text", content))));
            }
            JSONObject body = new JSONObject();
            body.put("systemInstruction", new JSONObject().put("parts",
                new JSONArray().put(new JSONObject().put("text", systemPrompt))));
            body.put("contents", contents);
            body.put("generationConfig", new JSONObject().put("temperature", 0.15));

            Map<String, String> hdrs = new HashMap<>();
            hdrs.put("Content-Type", "application/json; charset=utf-8");
            HttpResponse resp = mHttp.request("POST", url, hdrs, body.toString());
            if (resp.statusCode < 200 || resp.statusCode >= 300) {
                throw new IOException(extractProviderError(resp, spec.displayName, apiKey));
            }
            JSONObject json = parseJsonObjectSafe(resp.body);
            JSONArray cands = json.optJSONArray("candidates");
            if (cands == null || cands.length() == 0) throw new IOException("Gemini returned an empty response.");
            JSONObject contentObj = cands.getJSONObject(0).optJSONObject("content");
            JSONArray parts = contentObj != null ? contentObj.optJSONArray("parts") : null;
            if (parts == null || parts.length() == 0) throw new IOException("Gemini returned no content parts.");
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < parts.length(); i++) sb.append(parts.getJSONObject(i).optString("text", ""));
            text = sb.toString();
            JSONObject um = json.optJSONObject("usageMetadata");
            if (um != null) {
                inputTokens = Math.max(0L, um.optLong("promptTokenCount", 0L));
                outputTokens = Math.max(0L, um.optLong("candidatesTokenCount", 0L));
            }
        } else if ("anthropic".equals(spec.protocol)) {
            String url = cleanBase + "/messages";
            JSONArray messages = new JSONArray();
            for (JSONObject t : turns) {
                String role = "assistant".equals(t.optString("role")) ? "assistant" : "user";
                messages.put(new JSONObject().put("role", role).put("content", t.optString("content", "")));
            }
            JSONObject body = new JSONObject();
            body.put("model", effectiveModel);
            body.put("max_tokens", 6144);
            body.put("temperature", 0.15);
            body.put("system", systemPrompt);
            body.put("messages", messages);

            Map<String, String> hdrs = new HashMap<>();
            hdrs.put("Content-Type", "application/json; charset=utf-8");
            hdrs.put("x-api-key", apiKey);
            hdrs.put("anthropic-version", "2023-06-01");
            HttpResponse resp = mHttp.request("POST", url, hdrs, body.toString());
            if (resp.statusCode < 200 || resp.statusCode >= 300) {
                throw new IOException(extractProviderError(resp, spec.displayName, apiKey));
            }
            JSONObject json = parseJsonObjectSafe(resp.body);
            JSONArray content = json.optJSONArray("content");
            if (content == null || content.length() == 0) throw new IOException("Anthropic returned an empty response.");
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < content.length(); i++) {
                JSONObject blk = content.optJSONObject(i);
                if (blk != null && "text".equals(blk.optString("type", "text"))) {
                    sb.append(blk.optString("text", ""));
                }
            }
            text = sb.toString();
            JSONObject usage = json.optJSONObject("usage");
            if (usage != null) {
                inputTokens = Math.max(0L, usage.optLong("input_tokens", 0L));
                outputTokens = Math.max(0L, usage.optLong("output_tokens", 0L));
            }
        } else {
            String url = cleanBase + "/chat/completions";
            JSONArray messages = new JSONArray();
            messages.put(new JSONObject().put("role", "system").put("content", systemPrompt));
            for (JSONObject t : turns) {
                String role = "assistant".equals(t.optString("role")) ? "assistant" : "user";
                messages.put(new JSONObject().put("role", role).put("content", t.optString("content", "")));
            }
            JSONObject body = new JSONObject();
            body.put("model", effectiveModel);
            body.put("temperature", 0.15);
            body.put("messages", messages);

            Map<String, String> hdrs = new HashMap<>();
            hdrs.put("Content-Type", "application/json; charset=utf-8");
            hdrs.put("Authorization", "Bearer " + apiKey);
            if ("openrouter".equals(spec.id)) hdrs.put("X-Title", "GitForge Studio");
            HttpResponse resp = mHttp.request("POST", url, hdrs, body.toString());
            if (resp.statusCode < 200 || resp.statusCode >= 300) {
                throw new IOException(extractProviderError(resp, spec.displayName, apiKey));
            }
            JSONObject json = parseJsonObjectSafe(resp.body);
            JSONArray choices = json.optJSONArray("choices");
            if (choices == null || choices.length() == 0) throw new IOException(spec.displayName + " returned no choices.");
            JSONObject msg = choices.getJSONObject(0).optJSONObject("message");
            text = msg != null ? msg.optString("content", "") : "";
            JSONObject usage = json.optJSONObject("usage");
            if (usage != null) {
                inputTokens = Math.max(0L, usage.optLong("prompt_tokens", usage.optLong("input_tokens", 0L)));
                outputTokens = Math.max(0L, usage.optLong("completion_tokens", usage.optLong("output_tokens", 0L)));
            }
        }

        if (inputTokens == 0L && outputTokens == 0L) {
            long promptChars = systemPrompt.length();
            for (JSONObject t : turns) promptChars += t.optString("content", "").length();
            inputTokens = Math.max(1L, promptChars / 4L);
            outputTokens = Math.max(1L, text.length() / 4L);
            usageEstimated = true;
        }

        return new JSONObject()
            .put("text", text)
            .put("provider", spec.id)
            .put("provider_name", spec.displayName)
            .put("model_id", effectiveModel)
            .put("input_tokens", inputTokens)
            .put("output_tokens", outputTokens)
            .put("usage_estimated", usageEstimated);
    }

    public boolean hasConfiguredApiKey(@NonNull String ownerId) {
        return !loadDecryptedApiKey(GitHubIntegrationManager.normalizeOwnerId(ownerId)).isEmpty();
    }

    @NonNull
    public static JSONObject extractStructuredAgentJson(@NonNull String rawText) {
        String trimmed = rawText.trim();
        // Strip ```json ... ``` markdown fences if model included them
        if (trimmed.startsWith("```")) {
            int firstNl = trimmed.indexOf('\n');
            if (firstNl > 0) trimmed = trimmed.substring(firstNl + 1);
            int lastFence = trimmed.lastIndexOf("```");
            if (lastFence > 0) trimmed = trimmed.substring(0, lastFence).trim();
        }
        try {
            return new JSONObject(trimmed);
        } catch (Exception ignored) {
        }
        int start = trimmed.indexOf('{');
        int end = trimmed.lastIndexOf('}');
        if (start >= 0 && end > start) {
            try {
                return new JSONObject(trimmed.substring(start, end + 1));
            } catch (Exception ignored) {
            }
        }
        JSONObject fallback = new JSONObject();
        try {
            fallback.put("analysis", rawText.trim());
            fallback.put("plan", new JSONArray());
            fallback.put("patches", new JSONArray());
        } catch (Exception ignored) {
        }
        return fallback;
    }

    // =========================================================================
    // 3. APP GENERATOR & DETERMINISTIC BUILD LOG DIAGNOSTICS (BACKWARD COMPAT)
    // =========================================================================

    @NonNull
    public JSONObject generateAppFromPrompt(@NonNull String ownerId, @NonNull String prompt,
                                            @Nullable String preferredLanguage,
                                            @Nullable String apiKey, @Nullable String apiModel) throws Exception {
        String cleanOwner = GitHubIntegrationManager.normalizeOwnerId(ownerId);
        String lower = prompt.toLowerCase(Locale.US);
        String appName = deriveAppName(prompt);
        String lang = (preferredLanguage != null && !preferredLanguage.isEmpty())
            ? preferredLanguage : (lower.contains("java") ? "java" : "kotlin");
        String ui = lower.contains("compose") ? "compose" : "xml";
        String templateId = lower.contains("webview") ? "webview_hybrid"
            : (lower.contains("dashboard") || lower.contains("analytics") || lower.contains("shop") ? "material_dashboard"
            : (ui.equals("compose") ? "kotlin_compose" : "kotlin_xml"));

        JSONObject project = mProjectManager.createProject(cleanOwner, appName, null, lang, ui, templateId, null);
        File projectDir = new File(project.optString("source_location"));
        String pkg = project.optString("package_name");

        JSONObject schema = synthesizeVisualSchemaFromPrompt(appName, prompt);
        String aiNotes = "Generated real Android project structure, XML layouts, and " + lang.toUpperCase(Locale.US)
            + " Activities. No APK has been compiled yet — inspect the detected build requirements below and click Build APK.";

        // Use active configured multi-provider AI config if available, else explicit legacy key
        String effectiveKey = (apiKey != null && !apiKey.trim().isEmpty()) ? apiKey.trim() : loadDecryptedApiKey(cleanOwner);
        if (!effectiveKey.isEmpty()) {
            try {
                JSONObject rawCfg = loadRawAiConfigWithLegacyFallback(cleanOwner);
                String providerId = rawCfg != null && !rawCfg.optString("provider", "").isEmpty()
                    ? rawCfg.optString("provider") : detectProviderFromApiKey(effectiveKey, "");
                ProviderSpec spec = getProviderSpec(providerId);
                String baseUrl = rawCfg != null && !rawCfg.optString("base_url", "").isEmpty()
                    ? rawCfg.optString("base_url") : spec.defaultBaseUrl;
                String model = (apiModel != null && !apiModel.trim().isEmpty())
                    ? apiModel.trim()
                    : (rawCfg != null && !rawCfg.optString("model_id", "").isEmpty() ? rawCfg.optString("model_id") : spec.recommendedModel);
                String remoteNote = callProviderLlm(spec, baseUrl, effectiveKey, model,
                    "You are an Android architect. Reply in 2 concise plain-text sentences.",
                    "Give a concise 2-sentence architecture summary for an Android app based on: " + prompt);
                if (!remoteNote.trim().isEmpty()) aiNotes = remoteNote.trim();
            } catch (Exception ignored) {
            }
        }

        JSONObject genResult = mProjectManager.saveVisualSchemaAndGenerate(projectDir, pkg, lang, schema, true);
        JSONObject manifest = BuildRequirementDetector.analyzeProject(
            project.optString("id"), projectDir, "debug", "apk", mCacheManager
        );

        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("project", project);
        out.put("generated_files", genResult.optJSONArray("generated_files"));
        out.put("requirements_manifest", manifest);
        out.put("build_completed", false);
        out.put("notes", aiNotes);
        return out;
    }

    @NonNull
    public JSONObject diagnoseBuildLog(@Nullable String buildLog) throws Exception {
        JSONArray diagnostics = new JSONArray();
        if (buildLog != null && !buildLog.trim().isEmpty()) {
            for (String raw : buildLog.split("\n")) {
                if (diagnostics.length() >= 25) break;
                String line = raw.trim();
                if (line.isEmpty()) continue;

                Matcher km = PAT_KT_ERR.matcher(line);
                if (km.matches()) {
                    diagnostics.put(makeDiag("kotlin", km.group(1), km.group(2), km.group(4), suggestFixForMessage(km.group(4))));
                    continue;
                }
                Matcher jm = PAT_JAVA_ERR.matcher(line);
                if (jm.matches()) {
                    diagnostics.put(makeDiag("java", jm.group(1), jm.group(2), jm.group(3), suggestFixForMessage(jm.group(3))));
                    continue;
                }
                Matcher xm = PAT_XML_ERR.matcher(line);
                if (xm.matches() && line.toLowerCase(Locale.US).contains("error")) {
                    diagnostics.put(makeDiag("xml", xm.group(1), xm.group(2), xm.group(3), suggestFixForMessage(xm.group(3))));
                    continue;
                }
                if (line.contains("Could not resolve") || line.contains("Execution failed for task")
                        || line.contains("Unsupported class file major version") || line.contains("AAPT")
                        || line.contains("expected reference but got") || line.contains("not found for signing config")) {
                    diagnostics.put(makeDiag("gradle", "", "0", line, suggestFixForMessage(line)));
                }
            }
        }
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("error_count", diagnostics.length());
        out.put("diagnostics", diagnostics);
        out.put("summary", diagnostics.length() == 0
            ? "No compiler error signatures detected in the supplied log."
            : "Detected " + diagnostics.length() + " actionable compiler/Gradle issue(s).");
        return out;
    }

    @NonNull
    private static String suggestFixForMessage(@NonNull String msg) {
        String l = msg.toLowerCase(Locale.US);
        if (l.contains("unable to find library -lc++_shared")) {
            return "Termux clang++ emitted -lc++_shared under -static-libstdc++ (APP_STL := c++_static). GitForge Studio's V4 NDK bridge translates -static-libstdc++ to -nostdlib++ + NDK libc++_static.a & libc++abi.a automatically.";
        }
        if (l.contains("exec format error") && (l.contains("linux-x86_64") || l.contains("ndk"))) {
            return "The Android NDK contains x86_64 host binaries (make/clang/lld). GitForge Studio automatically bridges these to ARM64 Termux tools (make, clang, lld, llvm) — ensure those packages are installed and retry.";
        }
        if (l.contains("expected reference but got")) {
            return "Define a named <color name=\"...\"> in res/values/colors.xml and reference it with @color/... instead of a raw hex literal.";
        }
        if (l.contains("is not public in") || l.contains("cannot be accessed from outside package")) {
            return "Replace the package-private call with a public API (e.g. android.graphics.Color.parseColor) or adjust visibility.";
        }
        if (l.contains("unresolved reference") || l.contains("cannot find symbol")) {
            return "Add the missing import or check the Gradle dependency in app/build.gradle and sync requirements.";
        }
        if (l.contains("unsupported class file major version") || l.contains("requires java")) {
            return "Update the project's required JDK version (JDK 17 or 21) in Project Configuration and re-run Build Preparation.";
        }
        if (l.contains("could not resolve")) {
            return "Disable offline mode so the Resource Manager can download and cache missing Maven/Google Maven artifacts.";
        }
        if (l.contains("aapt") || l.contains("resource") || l.contains("xml")) {
            return "Inspect the XML layout attribute/ID syntax and ensure referenced @string, @color, or @drawable resources exist.";
        }
        if (l.contains("keystore") || l.contains("sign")) {
            return "Configure a valid keystore in Keystores and Signing, or guard debug signingConfigs with a file.isFile() check.";
        }
        return "Inspect the referenced file and line in the Code Editor, or use the AI Coding & Fix Agent to generate a surgical diff.";
    }

    @NonNull
    private static JSONObject makeDiag(String kind, String file, String line, String msg, String fix) throws Exception {
        JSONObject o = new JSONObject();
        o.put("kind", kind);
        o.put("file", file != null ? file : "");
        o.put("line", line != null ? line : "0");
        o.put("message", msg != null ? msg : "");
        o.put("suggested_fix", fix);
        return o;
    }

    @NonNull
    private static JSONObject synthesizeVisualSchemaFromPrompt(@NonNull String appName, @NonNull String prompt) throws Exception {
        String lower = prompt.toLowerCase(Locale.US);
        JSONArray comps = new JSONArray();
        comps.put(comp("toolbar_top", "Toolbar", appName));

        if (lower.contains("login") || lower.contains("auth") || lower.contains("account")) {
            comps.put(comp("card_header", "Card", "Sign in to " + appName));
            comps.put(comp("input_email", "TextInput", "Email address"));
            comps.put(comp("input_password", "PasswordField", "Password"));
            comps.put(comp("chk_remember", "Checkbox", "Keep me signed in"));
            comps.put(comp("btn_login", "Button", "Sign In"));
        } else if (lower.contains("shop") || lower.contains("store") || lower.contains("commerce") || lower.contains("cart")) {
            comps.put(comp("input_search", "TextInput", "Search products..."));
            comps.put(comp("tabs_cat", "Tabs", "Featured | Popular | Deals"));
            comps.put(comp("card_featured", "Card", "Featured Deal — 25% Off Today"));
            comps.put(comp("list_products", "List", "Product Catalog"));
            comps.put(comp("btn_checkout", "Button", "View Cart & Checkout"));
            comps.put(comp("nav_bottom", "NavigationBar", "Home | Catalog | Cart | Profile"));
        } else if (lower.contains("task") || lower.contains("todo") || lower.contains("note")) {
            comps.put(comp("input_task", "TextInput", "Add a new task or note..."));
            comps.put(comp("btn_add_task", "Button", "Add Item"));
            comps.put(comp("chk_item1", "Checkbox", "Review build requirements"));
            comps.put(comp("list_tasks", "List", "Active Tasks"));
        } else if (lower.contains("web") || lower.contains("browser") || lower.contains("portal")) {
            comps.put(comp("input_url", "TextInput", "https://example.com"));
            comps.put(comp("progress_load", "ProgressIndicator", "100"));
            comps.put(comp("webview_content", "WebView", "https://developer.android.com"));
        } else {
            comps.put(comp("card_welcome", "Card", appName + " — Smart Mobile Workspace"));
            comps.put(comp("txt_desc", "Text", prompt.length() > 140 ? prompt.substring(0, 140) + "..." : prompt));
            comps.put(comp("switch_mode", "Switch", "Enable Smart Sync"));
            comps.put(comp("progress_status", "ProgressIndicator", "80"));
            comps.put(comp("btn_action", "Button", "Run Primary Action"));
            comps.put(comp("nav_main", "NavigationBar", "Home | Explore | Settings"));
        }

        JSONObject mainScreen = new JSONObject();
        mainScreen.put("id", "screen_main");
        mainScreen.put("name", "MainActivity");
        mainScreen.put("layout_file", "activity_main.xml");
        mainScreen.put("components", comps);

        JSONObject schema = new JSONObject();
        schema.put("version", 1);
        schema.put("screens", new JSONArray().put(mainScreen));
        return schema;
    }

    @NonNull
    private static JSONObject comp(String id, String type, String text) throws Exception {
        JSONObject c = new JSONObject();
        c.put("id", id);
        c.put("type", type);
        c.put("text", text);
        c.put("width", "match_parent");
        c.put("height", "wrap_content");
        c.put("padding", 12);
        c.put("marginBottom", 10);
        return c;
    }

    @NonNull
    private static String deriveAppName(@NonNull String prompt) {
        String cleaned = prompt.replaceAll("(?i)\\b(build|create|make|generate|an?|android|app|application|for|me|with|that)\\b", " ")
            .replaceAll("[^A-Za-z0-9 ]", " ").trim();
        String[] words = cleaned.split("\\s+");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(3, words.length); i++) {
            if (words[i].isEmpty()) continue;
            if (sb.length() > 0) sb.append(' ');
            sb.append(Character.toUpperCase(words[i].charAt(0)))
              .append(words[i].length() > 1 ? words[i].substring(1).toLowerCase(Locale.US) : "");
        }
        return sb.length() > 0 ? sb.toString() : "Smart Android App";
    }

    // =========================================================================
    // 4. ENCRYPTED STORAGE & UTILITY HELPERS
    // =========================================================================

    @Nullable
    private JSONObject loadRawAiConfigWithLegacyFallback(@NonNull String ownerId) {
        if (mDb == null) return null;
        JSONObject raw = mDb.getAiConfigRaw(ownerId);
        if (raw != null) return raw;

        // One-time transparent migration from legacy SharedPreferences gemini_api_key for default owner
        if (mContext != null && ApkBuilderDatabaseHelper.DEFAULT_OWNER_ID.equals(ownerId)) {
            SharedPreferences sp = mContext.getSharedPreferences(ApkBuilderLocalServer.PREFS_SETTINGS, Context.MODE_PRIVATE);
            String legacyKey = sp.getString("gemini_api_key", "").trim();
            if (!legacyKey.isEmpty()) {
                try {
                    String prov = detectProviderFromApiKey(legacyKey, "");
                    ProviderSpec spec = getProviderSpec(prov);
                    String[] enc = encryptSecret(legacyKey);
                    JSONObject migrated = new JSONObject();
                    migrated.put("owner_id", ownerId);
                    migrated.put("connected", true);
                    migrated.put("provider", prov);
                    migrated.put("base_url", spec.defaultBaseUrl);
                    migrated.put("api_key_encrypted", enc[0]);
                    migrated.put("api_key_iv", enc[1]);
                    migrated.put("api_key_masked", maskSecret(legacyKey));
                    migrated.put("model_id", sp.getString("gemini_model", spec.recommendedModel));
                    migrated.put("cached_models_json", "[]");
                    migrated.put("updated_at", System.currentTimeMillis());
                    mDb.upsertAiConfig(migrated);
                    return migrated;
                } catch (Exception ignored) {
                }
            }
        }
        return null;
    }

    @NonNull
    private String loadDecryptedApiKey(@NonNull String ownerId) {
        try {
            JSONObject raw = loadRawAiConfigWithLegacyFallback(ownerId);
            if (raw == null) return "";
            String enc = raw.optString("api_key_encrypted", "");
            String iv = raw.optString("api_key_iv", "");
            if (enc.isEmpty() || iv.isEmpty()) return "";
            return decryptSecret(enc, iv);
        } catch (Exception e) {
            return "";
        }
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

        File keyDir = mPrivateKeyDir != null ? mPrivateKeyDir : new File(System.getProperty("java.io.tmpdir"), "apkbuilder_ai_keys");
        if (!keyDir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            keyDir.mkdirs();
        }
        File keyFile = new File(keyDir, ".ai_master.key");
        if (keyFile.isFile() && keyFile.length() == 32) {
            return new SecretKeySpec(ApkBuilderUtils.readFileBytes(keyFile), "AES");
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
    private String[] encryptSecret(@NonNull String raw) throws Exception {
        SecretKey key = getOrCreateMasterKey();
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key);
        byte[] iv = cipher.getIV();
        byte[] encrypted = cipher.doFinal(raw.getBytes(StandardCharsets.UTF_8));
        return new String[]{
            Base64.encodeToString(encrypted, Base64.NO_WRAP),
            Base64.encodeToString(iv, Base64.NO_WRAP)
        };
    }

    @NonNull
    private String decryptSecret(@NonNull String cipherB64, @NonNull String ivB64) throws Exception {
        SecretKey key = getOrCreateMasterKey();
        byte[] iv = Base64.decode(ivB64, Base64.DEFAULT);
        byte[] encrypted = Base64.decode(cipherB64, Base64.DEFAULT);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, iv));
        return new String(cipher.doFinal(encrypted), StandardCharsets.UTF_8);
    }

    @NonNull
    public static String maskSecret(@NonNull String secret) {
        String s = secret.trim();
        if (s.length() <= 8) return "••••••••";
        String prefix = s.startsWith("sk-ant-") ? "sk-ant-"
            : (s.startsWith("sk-or-") ? "sk-or-"
            : (s.startsWith("sk-proj-") ? "sk-proj-"
            : s.substring(0, Math.min(4, s.length()))));
        return prefix + "••••••••" + s.substring(s.length() - 4);
    }

    @NonNull
    public static String redactSecret(@NonNull String text, @Nullable String secret) {
        if (secret == null || secret.length() < 6) return text;
        return text.replace(secret, "[REDACTED_API_KEY]");
    }

    @NonNull
    private static String extractProviderError(@NonNull HttpResponse resp, @NonNull String providerName, @Nullable String apiKey) {
        JSONObject j = parseJsonObjectSafe(resp.body);
        String msg = "";
        JSONObject errObj = j.optJSONObject("error");
        if (errObj != null) msg = errObj.optString("message", "");
        if (msg.isEmpty()) msg = j.optString("message", "");
        if (msg.isEmpty()) msg = resp.body.length() > 240 ? resp.body.substring(0, 240) : resp.body;
        msg = redactSecret(msg.trim(), apiKey);
        if (resp.statusCode == 401 || resp.statusCode == 403) {
            return providerName + " rejected the API key (HTTP " + resp.statusCode + ")" + (msg.isEmpty() ? "." : ": " + msg);
        }
        return providerName + " API error (HTTP " + resp.statusCode + ")" + (msg.isEmpty() ? "." : ": " + msg);
    }

    @NonNull
    private static String stripTrailingSlash(@NonNull String url) {
        String u = url.trim();
        while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
        return u;
    }

    @NonNull
    private static JSONObject parseJsonObjectSafe(@Nullable String raw) {
        return ApkBuilderUtils.parseJsonObjectSafe(raw);
    }

    @NonNull
    private static JSONArray parseJsonArraySafe(@Nullable String raw) {
        return ApkBuilderUtils.parseJsonArraySafe(raw);
    }

    public static final class DefaultAiHttpClient implements AiHttpClient {
        @NonNull
        @Override
        public HttpResponse request(@NonNull String method, @NonNull String fullUrl,
                                    @NonNull Map<String, String> headers,
                                    @Nullable String jsonBody) throws IOException {
            HttpURLConnection conn = (HttpURLConnection) new URL(fullUrl).openConnection();
            try {
                conn.setRequestMethod(method);
                conn.setConnectTimeout(20_000);
                conn.setReadTimeout(90_000);
                conn.setRequestProperty("Accept", "application/json");
                conn.setRequestProperty("User-Agent", "Hybrid-APK-Studio-Android");
                for (Map.Entry<String, String> e : headers.entrySet()) {
                    conn.setRequestProperty(e.getKey(), e.getValue());
                }
                if (jsonBody != null) {
                    conn.setDoOutput(true);
                    byte[] payload = jsonBody.getBytes(StandardCharsets.UTF_8);
                    conn.setFixedLengthStreamingMode(payload.length);
                    try (OutputStream os = new BufferedOutputStream(conn.getOutputStream())) {
                        os.write(payload);
                        os.flush();
                    }
                }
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
                Map<String, String> respHdrs = new HashMap<>();
                Map<String, List<String>> rawHdrs = conn.getHeaderFields();
                if (rawHdrs != null) {
                    for (Map.Entry<String, List<String>> e : rawHdrs.entrySet()) {
                        if (e.getKey() != null && e.getValue() != null && !e.getValue().isEmpty()) {
                            respHdrs.put(e.getKey().toLowerCase(Locale.US), e.getValue().get(0));
                        }
                    }
                }
                return new HttpResponse(code, new String(baos.toByteArray(), StandardCharsets.UTF_8), respHdrs);
            } finally {
                conn.disconnect();
            }
        }
    }
}
