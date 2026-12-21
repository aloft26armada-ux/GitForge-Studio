/* GitForge Studio Module: js/ai.js — Multi-Provider AI Agent, SQLite Sessions, Skills & Overlay */
window.GitForgeModules.push({ name: "ai.js", lines: 944 });

// ============================================================================
// 10B. BUILD-AWARE AI CODING AGENT + MULTI-PROVIDER API KEY & MODEL CONFIG
// ============================================================================
const AI_PROVIDER_DEFAULTS = {
  gemini: { name: "Google Gemini", baseUrl: "https://generativelanguage.googleapis.com/v1beta" },
  openai: { name: "OpenAI", baseUrl: "https://api.openai.com/v1" },
  anthropic: { name: "Anthropic Claude", baseUrl: "https://api.anthropic.com/v1" },
  openrouter: { name: "OpenRouter", baseUrl: "https://openrouter.ai/api/v1" },
  groq: { name: "Groq", baseUrl: "https://api.groq.com/openai/v1" },
  xai: { name: "xAI (Grok)", baseUrl: "https://api.x.ai/v1" },
  deepseek: { name: "DeepSeek", baseUrl: "https://api.deepseek.com/v1" },
  mistral: { name: "Mistral AI", baseUrl: "https://api.mistral.ai/v1" },
  together: { name: "Together AI", baseUrl: "https://api.together.xyz/v1" },
  fireworks: { name: "Fireworks AI", baseUrl: "https://api.fireworks.ai/inference/v1" },
  perplexity: { name: "Perplexity", baseUrl: "https://api.perplexity.ai" },
  custom: { name: "Custom (OpenAI-Compatible)", baseUrl: "" }
};

function detectAiProviderFromKeyClient(rawKey, baseUrl) {
  const k = (rawKey || "").trim();
  const u = (baseUrl || "").trim().toLowerCase();
  if (k.startsWith("AIza")) return "gemini";
  if (k.startsWith("sk-ant-")) return "anthropic";
  if (k.startsWith("sk-or-")) return "openrouter";
  if (k.startsWith("gsk_")) return "groq";
  if (k.startsWith("xai-")) return "xai";
  if (k.startsWith("pplx-")) return "perplexity";
  if (k.startsWith("fw_")) return "fireworks";
  if (k.startsWith("tgp_v1_") || k.startsWith("together_")) return "together";
  if (u.includes("generativelanguage.googleapis.com")) return "gemini";
  if (u.includes("api.anthropic.com")) return "anthropic";
  if (u.includes("openrouter.ai")) return "openrouter";
  if (u.includes("api.groq.com")) return "groq";
  if (u.includes("api.x.ai")) return "xai";
  if (u.includes("api.deepseek.com")) return "deepseek";
  if (u.includes("api.mistral.ai")) return "mistral";
  if (u.includes("api.together.xyz")) return "together";
  if (u.includes("api.fireworks.ai")) return "fireworks";
  if (u.includes("api.perplexity.ai")) return "perplexity";
  if (u.includes("api.openai.com")) return "openai";
  if (k.startsWith("sk-proj-") || k.startsWith("sk-svcacct-")) return "openai";
  if (k.startsWith("sk-")) return "openai";
  return "";
}

async function refreshAiStatusQuietly() {
  try {
    const r = await api("GET", "/api/ai/config");
    if (r && r.ok && r.config) {
      State.aiConfig = r.config;
      State.aiModels = r.config.models || [];
      State.aiSupportedProviders = r.supported_providers || [];
      updateAiStatusUi(r.config);
    }
  } catch (e) {}
}

function updateAiStatusUi(cfg) {
  const connected = !!(cfg && cfg.connected && cfg.has_api_key);
  const stPill = document.getElementById("aiStatusPill");
  const provPill = document.getElementById("aiProviderPill");
  const modPill = document.getElementById("aiActiveModelPill");
  const projPill = document.getElementById("aiActiveProjectPill");
  const subEl = document.getElementById("aiStatusSubtitle");
  const tabDot = document.getElementById("aiConfigTabDot");
  const maskBadge = document.getElementById("aiKeyMaskedBadge");

  if (stPill) {
    stPill.textContent = connected ? "Connected" : (cfg && cfg.has_api_key ? "Key Saved" : "No API Key");
    stPill.className = "pill " + (connected ? "pill-green" : "pill-red");
  }
  if (tabDot) {
    tabDot.className = "dot " + (connected ? "dot-green" : "dot-red");
  }
  if (provPill) {
    provPill.textContent = "Provider: " + ((cfg && cfg.provider_name) || "Auto");
  }
  if (modPill) {
    modPill.textContent = "Model: " + ((cfg && cfg.model_id) || "Not selected");
  }
  if (maskBadge) {
    maskBadge.textContent = (cfg && cfg.has_api_key) ? ("Saved: " + (cfg.api_key_masked || "••••••••")) : "";
  }
  const activeProj = getActiveProject();
  if (projPill) {
    projPill.textContent = activeProj ? ("Project: " + activeProj.name) : "Project: None selected";
  }
  if (subEl) {
    if (connected) {
      subEl.textContent = `Ready with ${cfg.provider_name} (${cfg.model_id || "default"}) · ${(cfg.models || []).length} model(s) loaded.`;
    } else {
      subEl.textContent = "Configure any AI API key — provider & live models auto-detect automatically.";
    }
  }
  const floatSub = document.getElementById("aiFloatSub");
  if (floatSub) {
    if (connected) {
      floatSub.textContent = `${cfg.provider_name || "AI"} · ${cfg.model_id || "default"}${activeProj ? (" · " + activeProj.name) : ""}`;
    } else {
      floatSub.textContent = "Tap 🔑 to set API key & auto-fetch models";
    }
  }
  updateAiChatHeadIndicators();
}

function renderAiModelsDropdowns(selectedModelId) {
  const sel = document.getElementById("aiModelSelect");
  const quickSel = document.getElementById("aiAgentModelQuick");
  const cntBadge = document.getElementById("aiModelsCountBadge");
  const filterQ = ((document.getElementById("aiModelFilter") && document.getElementById("aiModelFilter").value) || "").trim().toLowerCase();
  const models = State.aiModels || [];
  const filtered = models.filter(m => !filterQ || (m.id || "").toLowerCase().includes(filterQ) || (m.name || "").toLowerCase().includes(filterQ));
  const targetModel = selectedModelId || (State.aiConfig && State.aiConfig.model_id) || "";

  if (cntBadge) cntBadge.textContent = `${models.length} model(s)`;
  if (sel) {
    if (!filtered.length) {
      sel.innerHTML = `<option value="${esc(targetModel)}">${targetModel ? esc(targetModel) : "— Paste API key & click Detect / Fetch Models —"}</option>`;
    } else {
      sel.innerHTML = filtered.map(m => {
        const ctx = m.context_length ? ` (${Math.round(m.context_length / 1000)}k ctx)` : "";
        return `<option value="${esc(m.id)}" ${m.id === targetModel ? "selected" : ""}>${esc(m.id)}${ctx}</option>`;
      }).join("");
      if (targetModel && !filtered.some(m => m.id === targetModel)) {
        sel.insertAdjacentHTML("afterbegin", `<option value="${esc(targetModel)}" selected>${esc(targetModel)} (current)</option>`);
      }
    }
  }
  const quickOptsHtml = `<option value="">Use configured model (${esc(targetModel || "default")})</option>`
    + models.slice(0, 80).map(m => `<option value="${esc(m.id)}">${esc(m.id)}</option>`).join("");
  if (quickSel) {
    const prevVal = quickSel.value;
    quickSel.innerHTML = quickOptsHtml;
    if (prevVal) quickSel.value = prevVal;
  }
  const floatQuick = document.getElementById("aiFloatModelQuick");
  if (floatQuick) {
    const prevFloat = floatQuick.value;
    floatQuick.innerHTML = quickOptsHtml;
    if (prevFloat) floatQuick.value = prevFloat;
  }
}

function populateAiConfigForm(cfg) {
  if (!cfg) return;
  document.getElementById("aiApiKeyInput").value = "";
  const provSel = document.getElementById("aiProviderSelect");
  if (provSel && Array.from(provSel.options).some(o => o.value === cfg.provider)) {
    provSel.value = cfg.provider;
  }
  document.getElementById("aiBaseUrlInput").value = cfg.base_url || "";
  document.getElementById("aiModelCustomInput").value = cfg.model_id || "";
  const pill = document.getElementById("aiLiveDetectPill");
  if (pill) pill.textContent = cfg.provider_name || "Auto-Detect";
  State.aiModels = cfg.models || [];
  renderAiModelsDropdowns(cfg.model_id);
  updateAiStatusUi(cfg);
}

async function loadAiWorkspace() {
  UI.switchAiTab(State.aiTab || "agent");
  const r = await api("GET", "/api/ai/config");
  if (r && r.ok && r.config) {
    State.aiConfig = r.config;
    State.aiSupportedProviders = r.supported_providers || [];
    populateAiConfigForm(r.config);
  } else {
    updateAiStatusUi(State.aiConfig);
  }
  await Promise.all([syncAiAgentSession(), loadSavedAiSessionsList(), loadAiSkillCatalog()]);
  renderAiComposerAttachments();
}

async function loadAiSkillCatalog() {
  if (State.aiSkillCatalog && State.aiSkillCatalog.length) {
    renderAiSkillPackBars();
    return;
  }
  const r = await api("GET", "/api/ai/skills");
  if (r && r.ok && Array.isArray(r.skills)) {
    State.aiSkillCatalog = r.skills;
    renderAiSkillPackBars();
  }
}

function toggleAiSkillPack(skillId) {
  if (!skillId || skillId === "auto") {
    State.aiPinnedSkills = [];
    renderAiSkillPackBars();
    toast("AI Skill Packs set to ✨ Auto-Route");
    return;
  }
  const idx = State.aiPinnedSkills.indexOf(skillId);
  if (idx >= 0) {
    State.aiPinnedSkills.splice(idx, 1);
  } else {
    if (State.aiPinnedSkills.length >= 3) {
      State.aiPinnedSkills.shift();
    }
    State.aiPinnedSkills.push(skillId);
  }
  renderAiSkillPackBars();
}

function renderAiSkillPackBars() {
  const catalog = State.aiSkillCatalog || [];
  const pinned = State.aiPinnedSkills || [];
  const autoActive = pinned.length === 0;
  const html = `<button type="button" class="ai-skill-chip ${autoActive ? "active" : ""}" data-skill-id="auto" onclick="toggleAiSkillPack('auto')" title="Automatically inject relevant Android skill packs per prompt">✨ Auto</button>`
    + catalog.map(s => {
      const isOn = pinned.includes(s.id);
      return `<button type="button" class="ai-skill-chip ${isOn ? "active" : ""}" data-skill-id="${esc(s.id)}" title="${esc(s.summary || s.name)}" onclick="toggleAiSkillPack('${esc(s.id)}')">${esc(s.icon || "🧩")} ${esc(s.name)}</button>`;
    }).join("");
  const bar1 = document.getElementById("aiSkillPacksBar");
  const bar2 = document.getElementById("aiFloatSkillPacksBar");
  if (bar1) bar1.innerHTML = html;
  if (bar2) bar2.innerHTML = html;
}

async function loadSavedAiSessionsList() {
  const sel = document.getElementById("aiSessionSelect");
  if (!sel) return;
  const activeProj = getActiveProject();
  const pid = activeProj ? activeProj.id : "";
  const r = await api("GET", `/api/ai/agent/sessions?project_id=${encodeURIComponent(pid)}&limit=30`);
  if (!r || !r.ok) return;
  const list = r.sessions || [];
  if (!list.length) {
    sel.innerHTML = `<option value="${esc(State.aiSessionId || "")}">Current AI Session</option>`;
    return;
  }
  sel.innerHTML = list.map(s => {
    const lbl = `${s.title || s.session_id} (${s.total_tool_calls || 0} tools · ${Math.round(((s.total_input_tokens || 0) + (s.total_output_tokens || 0)) / 1000 * 10) / 10}k tok)`;
    return `<option value="${esc(s.session_id)}" ${s.session_id === State.aiSessionId ? "selected" : ""}>${esc(lbl)}</option>`;
  }).join("");
}

async function loadAiAuditLog() {
  const listEl = document.getElementById("aiAuditList");
  if (!listEl) return;
  const r = await api("GET", `/api/ai/agent/audit?session_id=${encodeURIComponent(State.aiSessionId || "")}&limit=60`);
  if (!r || !r.ok) {
    listEl.innerHTML = `<div class="muted">Could not load audit log.</div>`;
    return;
  }
  const entries = r.entries || [];
  listEl.innerHTML = entries.length ? entries.map(e => {
    const pillCls = e.status === "DONE" ? "pill-green" : (e.status === "REJECTED" ? "pill-amber" : "pill-red");
    return `<div class="list-row" style="padding:6px 8px">
      <div style="min-width:0;flex:1">
        <div class="toolbar-row" style="gap:5px;flex-wrap:wrap">
          <span class="pill ${pillCls} mono" style="font-size:10px">${esc(e.status)}</span>
          <strong class="mono" style="font-size:11.5px">${esc(e.tool_name)}</strong>
          <span class="muted mono" style="font-size:10.5px">step ${e.step || 0} · ${e.duration_ms || 0}ms${e.mutated ? " · edited" : ""}</span>
        </div>
        <div class="muted mono" style="font-size:11px;margin-top:2px;word-break:break-word">${esc(e.args_summary || "")}</div>
      </div>
      <span class="muted mono" style="font-size:10px">${fmtTime(e.created_at)}</span>
    </div>`;
  }).join("") : `<div class="muted">No tool calls recorded in this session yet.</div>`;
}

function handleAiKeyLivePreview() {
  const keyVal = (document.getElementById("aiApiKeyInput").value || "").trim();
  const baseVal = (document.getElementById("aiBaseUrlInput").value || "").trim();
  const provSel = document.getElementById("aiProviderSelect");
  const pill = document.getElementById("aiLiveDetectPill");
  const hint = document.getElementById("aiKeyDetectHint");

  if (!keyVal) {
    if (pill) pill.textContent = (State.aiConfig && State.aiConfig.provider_name) || "Auto-Detect";
    return;
  }
  const det = detectAiProviderFromKeyClient(keyVal, baseVal);
  if (det && AI_PROVIDER_DEFAULTS[det]) {
    const info = AI_PROVIDER_DEFAULTS[det];
    if (pill) pill.textContent = "Detected: " + info.name;
    if (provSel && provSel.value === "auto") {
      if (info.baseUrl) document.getElementById("aiBaseUrlInput").value = info.baseUrl;
    }
    if (hint) {
      hint.textContent = `Auto-detected provider: ${info.name}` + (keyVal.startsWith("sk-") && !keyVal.startsWith("sk-proj-") ? " (will auto-probe DeepSeek if OpenAI rejects key)" : "") + ". Click Save & Fetch Models.";
    }
  }
}

async function detectAndFetchAiModels(persistAfter = false) {
  const btn = document.getElementById("btnAiDetectFetchModels");
  const box = document.getElementById("aiConfigStatusBox");
  const orig = btn.textContent;
  btn.disabled = true;
  btn.textContent = "⏳ Fetching Models...";
  box.style.display = "flex";
  box.className = "gh-test-result mt-12";
  box.innerHTML = `<div class="muted">Auto-detecting provider and fetching live model catalog from API...</div>`;

  try {
    const r = await api("POST", "/api/ai/detect-models", {
      api_key: document.getElementById("aiApiKeyInput").value.trim(),
      provider: document.getElementById("aiProviderSelect").value,
      base_url: document.getElementById("aiBaseUrlInput").value.trim(),
      persist: persistAfter
    });
    if (r && r.ok) {
      State.aiModels = r.models || [];
      const provSel = document.getElementById("aiProviderSelect");
      if (provSel && Array.from(provSel.options).some(o => o.value === r.provider)) {
        provSel.value = r.provider;
      }
      document.getElementById("aiBaseUrlInput").value = r.base_url || "";
      document.getElementById("aiModelCustomInput").value = r.recommended_model || "";
      const pill = document.getElementById("aiLiveDetectPill");
      if (pill) pill.textContent = "Verified: " + (r.provider_name || r.provider);
      renderAiModelsDropdowns(r.recommended_model);

      box.className = "gh-test-result mt-12 ok";
      box.innerHTML = `
        <div class="card-head" style="margin-bottom:2px">
          <strong>✅ Connected to ${esc(r.provider_name || r.provider)}</strong>
          <span class="pill pill-green">${Number(r.model_count || 0)} model(s)</span>
        </div>
        <div class="muted mono">Base URL: ${esc(r.base_url || "")} · Recommended: ${esc(r.recommended_model || "")}</div>`;
      toast(`Detected ${r.provider_name}: loaded ${r.model_count} model(s)!`);
      if (persistAfter) await refreshAiStatusQuietly();
    } else {
      box.className = "gh-test-result mt-12 err";
      box.innerHTML = `
        <div class="card-head" style="margin-bottom:2px">
          <strong>❌ Provider Detection / Model Fetch Failed</strong>
          <span class="pill pill-red">${esc((r && r.error_code) || "ERROR")}</span>
        </div>
        <div class="muted" style="color:var(--red)">${esc((r && r.error) || "Could not verify API key or fetch models.")}</div>`;
      toast((r && r.error) || "Failed to fetch models");
    }
  } finally {
    btn.disabled = false;
    btn.textContent = orig;
  }
}

async function saveAiConfigAndFetch() {
  const btn = document.getElementById("btnAiSaveConfig");
  const box = document.getElementById("aiConfigStatusBox");
  const orig = btn.textContent;
  btn.disabled = true;
  btn.textContent = "⏳ Saving & Fetching...";
  try {
    const customModel = document.getElementById("aiModelCustomInput").value.trim();
    const selModel = document.getElementById("aiModelSelect").value.trim();
    const r = await api("POST", "/api/ai/config", {
      api_key: document.getElementById("aiApiKeyInput").value.trim(),
      provider: document.getElementById("aiProviderSelect").value,
      base_url: document.getElementById("aiBaseUrlInput").value.trim(),
      model_id: customModel || selModel,
      fetch_models: true
    });
    if (r && r.ok && r.config) {
      State.aiConfig = r.config;
      populateAiConfigForm(r.config);
      box.style.display = "flex";
      const fr = r.fetch_result;
      if (fr && !fr.ok) {
        box.className = "gh-test-result mt-12 err";
        box.innerHTML = `<div><strong>⚠ Key saved, model fetch warning:</strong> <span class="muted">${esc(fr.error || r.warning || "")}</span></div>`;
        toast(r.warning || "AI config saved with model fetch warning");
      } else {
        box.className = "gh-test-result mt-12 ok";
        box.innerHTML = `
          <div class="card-head" style="margin-bottom:2px">
            <strong>✅ Saved &amp; Connected: ${esc(r.config.provider_name)}</strong>
            <span class="pill pill-green">${Number(r.config.model_count || 0)} model(s)</span>
          </div>
          <div class="muted mono">Active Model: ${esc(r.config.model_id)} · Key: ${esc(r.config.api_key_masked || "saved")}</div>`;
        toast(`Saved ${r.config.provider_name} (${r.config.model_id})`);
      }
    } else {
      toast((r && r.error) || "Failed to save AI configuration");
    }
  } finally {
    btn.disabled = false;
    btn.textContent = orig;
  }
}

async function disconnectAiConfigAction() {
  if (!confirm("Remove your stored encrypted AI API key?")) return;
  const r = await api("POST", "/api/ai/disconnect", {});
  if (r && r.ok) {
    State.aiConfig = r.config || null;
    State.aiModels = [];
    populateAiConfigForm(r.config || { connected: false, has_api_key: false, provider: "gemini", models: [] });
    document.getElementById("aiConfigStatusBox").style.display = "none";
    toast("AI API key securely removed");
  } else {
    toast((r && r.error) || "Failed to remove API key");
  }
}

function renderColoredDiffHtml(diffText) {
  return String(diffText || "").split("\n").map(line => {
    if (line.startsWith("+ ")) return `<span class="ai-diff-add">${esc(line)}</span>`;
    if (line.startsWith("- ")) return `<span class="ai-diff-del">${esc(line)}</span>`;
    return `<span class="ai-diff-hdr">${esc(line)}</span>`;
  }).join("");
}

function renderAiComposerAttachments() {
  const chips = [];
  if (State.aiPendingBuildLog) {
    const lineCnt = State.aiPendingBuildLog.split(/\r?\n/).filter(Boolean).length;
    chips.push(`<span class="pill pill-amber">⚠ Build Error (${lineCnt} lines) <button type="button" class="btn btn-ghost btn-xs" style="margin-left:4px;padding:0 4px;min-height:18px" onclick="State.aiPendingBuildLog=''; renderAiComposerAttachments();">✕</button></span>`);
  }
  for (const f of State.aiPendingAttachedFiles) {
    chips.push(`<span class="pill pill-blue mono">📄 ${esc(f)} <button type="button" class="btn btn-ghost btn-xs" data-rm-file="${esc(f)}" style="margin-left:4px;padding:0 4px;min-height:18px" onclick="State.aiPendingAttachedFiles=State.aiPendingAttachedFiles.filter(x=>x!==this.dataset.rmFile); renderAiComposerAttachments();">✕</button></span>`);
  }
  const html = chips.join("");
  for (const id of ["aiComposerAttachments", "aiFloatComposerAttachments"]) {
    const box = document.getElementById(id);
    if (!box) continue;
    box.style.display = chips.length ? "flex" : "none";
    box.innerHTML = html;
  }
}

function updateAiChatHeadVisibility() {
  const fab = document.getElementById("aiChatHeadFab");
  if (!fab) return;
  const onFullAi = State.view === "ai";
  fab.classList.toggle("hidden-on-ai-view", onFullAi);
  fab.classList.toggle("overlay-open", !!State.aiOverlayOpen && !onFullAi);
  fab.setAttribute("aria-expanded", String(!!State.aiOverlayOpen));
}

function updateAiChatHeadIndicators() {
  const fab = document.getElementById("aiChatHeadFab");
  const dot = document.getElementById("aiFabStatusDot");
  const badge = document.getElementById("aiFabBadge");
  const st = State.aiSessionStatus || "IDLE";
  const connected = !!(State.aiConfig && State.aiConfig.connected && State.aiConfig.has_api_key);
  const running = st === "RUNNING";
  const awaiting = st === "AWAITING_APPROVAL";

  if (fab) {
    fab.classList.toggle("running", running);
    fab.classList.toggle("awaiting", awaiting);
  }
  if (dot) {
    dot.className = "ai-fab-status-dot dot " + (awaiting ? "dot-amber" : (running ? "dot-blue" : (connected ? "dot-green" : "dot-red")));
  }
  if (badge) {
    const minimized = !State.aiOverlayOpen && State.view !== "ai";
    if (minimized && awaiting) {
      badge.textContent = "!";
      badge.style.display = "inline-flex";
    } else if (minimized && State.aiFabUnreadCount > 0) {
      badge.textContent = State.aiFabUnreadCount > 9 ? "9+" : String(State.aiFabUnreadCount);
      badge.style.display = "inline-flex";
    } else {
      badge.style.display = "none";
    }
  }
}

async function setAiFloatingOverlayOpen(open) {
  const next = !!open;
  const wasOpen = !!State.aiOverlayOpen;
  State.aiOverlayOpen = next;
  if (next) {
    if (!wasOpen) State.aiOverlayOpenedAt = Date.now();
    State.aiFabUnreadCount = 0;
    if (State.sidebarOpen) setSidebarOpen(false);
    if (State.ideDrawerOpen) setIdeFilesDrawerOpen(false);
  }
  const ov = document.getElementById("aiFloatingOverlay");
  const bd = document.getElementById("aiFloatBackdrop");
  if (ov) {
    ov.classList.toggle("open", State.aiOverlayOpen);
    ov.setAttribute("aria-hidden", String(!State.aiOverlayOpen));
  }
  if (bd) {
    bd.classList.toggle("open", State.aiOverlayOpen);
    bd.setAttribute("aria-hidden", String(!State.aiOverlayOpen));
  }
  updateAiChatHeadVisibility();
  updateAiChatHeadIndicators();
  syncInlineSandboxOverlayVisibility();
  if (State.aiOverlayOpen) {
    renderAiComposerAttachments();
    if (!State.aiConfig) await refreshAiStatusQuietly();
    else updateAiStatusUi(State.aiConfig);
    renderAiModelsDropdowns();
    await syncAiAgentSession();
    // Only auto-focus on desktop so Android soft keyboard never causes a viewport jump mid-open
    if (window.innerWidth > 820) {
      const inp = document.getElementById("aiFloatPrompt");
      if (inp) setTimeout(() => { if (State.aiOverlayOpen) inp.focus(); }, 180);
    }
  }
}

function toggleAiFloatingOverlayExpanded() {
  State.aiOverlayExpanded = !State.aiOverlayExpanded;
  const ov = document.getElementById("aiFloatingOverlay");
  const btn = document.getElementById("btnAiFloatExpand");
  if (ov) ov.classList.toggle("expanded", State.aiOverlayExpanded);
  if (btn) btn.textContent = State.aiOverlayExpanded ? "🗕" : "⛶";
}

function initDraggableAiChatHead() {
  const fab = document.getElementById("aiChatHeadFab");
  if (!fab) return;
  const STORAGE_KEY = "apkbuilder_ai_fab_pos";
  const FAB_SIZE = 54;
  const EDGE_MARGIN = 12;

  const clampPos = (left, top) => {
    const bottomSafe = window.innerWidth <= 820 ? 72 : 18;
    const maxL = Math.max(EDGE_MARGIN, window.innerWidth - FAB_SIZE - EDGE_MARGIN);
    const maxT = Math.max(58, window.innerHeight - FAB_SIZE - bottomSafe);
    return {
      left: Math.max(EDGE_MARGIN, Math.min(maxL, left)),
      top: Math.max(58, Math.min(maxT, top))
    };
  };

  const applyPos = (left, top, persist = false) => {
    const c = clampPos(left, top);
    fab.style.left = c.left + "px";
    fab.style.top = c.top + "px";
    fab.style.right = "auto";
    fab.style.bottom = "auto";
    if (persist) {
      try { localStorage.setItem(STORAGE_KEY, JSON.stringify(c)); } catch (e) {}
    }
  };

  // Restore saved chat head position if available
  try {
    const saved = JSON.parse(localStorage.getItem(STORAGE_KEY) || "null");
    if (saved && typeof saved.left === "number" && typeof saved.top === "number") {
      applyPos(saved.left, saved.top, false);
    }
  } catch (e) {}

  const DRAG_THRESHOLD_PX = 14;
  let activePointerId = null;
  let dragged = false;
  let captured = false;
  let startX = 0, startY = 0, origLeft = 0, origTop = 0;
  let lastHandledAt = 0;
  let snapTimer = null;

  const snapToNearestEdge = (curLeft, curTop, persist) => {
    const snapLeft = (curLeft + FAB_SIZE / 2 < window.innerWidth / 2)
      ? EDGE_MARGIN
      : (window.innerWidth - FAB_SIZE - EDGE_MARGIN);
    fab.classList.add("snapping");
    clearTimeout(snapTimer);
    applyPos(snapLeft, curTop, persist);
    snapTimer = setTimeout(() => fab.classList.remove("snapping"), 240);
  };

  const cleanupPointer = (pointerId) => {
    activePointerId = null;
    fab.classList.remove("dragging");
    if (captured) {
      captured = false;
      try { fab.releasePointerCapture(pointerId); } catch (err) {}
    }
  };

  fab.addEventListener("pointerdown", (e) => {
    if (e.button !== undefined && e.button !== 0) return;
    if (activePointerId !== null) return;
    e.stopPropagation();
    activePointerId = e.pointerId;
    dragged = false;
    captured = false;
    fab.classList.remove("snapping");
    const rect = fab.getBoundingClientRect();
    startX = e.clientX;
    startY = e.clientY;
    origLeft = rect.left;
    origTop = rect.top;
  });

  window.addEventListener("pointermove", (e) => {
    if (activePointerId === null || e.pointerId !== activePointerId) return;
    const dx = e.clientX - startX;
    const dy = e.clientY - startY;
    if (!dragged && Math.hypot(dx, dy) >= DRAG_THRESHOLD_PX) {
      dragged = true;
      fab.classList.add("dragging");
      try { fab.setPointerCapture(e.pointerId); captured = true; } catch (err) {}
    }
    if (dragged) {
      e.preventDefault();
      applyPos(origLeft + dx, origTop + dy, false);
    }
  }, { passive: false });

  const endPointer = (e) => {
    if (activePointerId === null || e.pointerId !== activePointerId) return;
    const wasDragged = dragged;
    cleanupPointer(e.pointerId);
    lastHandledAt = Date.now();
    if (wasDragged) {
      e.preventDefault();
      e.stopPropagation();
      const rect = fab.getBoundingClientRect();
      snapToNearestEdge(rect.left, rect.top, true);
    } else {
      // Prevent trailing synthetic click from hitting #aiFloatBackdrop right after opening
      e.preventDefault();
      e.stopPropagation();
      setAiFloatingOverlayOpen(!State.aiOverlayOpen);
    }
  };

  window.addEventListener("pointerup", endPointer);
  window.addEventListener("pointercancel", (e) => {
    if (activePointerId === null || e.pointerId !== activePointerId) return;
    cleanupPointer(e.pointerId);
  });

  // Accessibility / keyboard fallback (deduped against pointerup)
  fab.addEventListener("click", (e) => {
    e.preventDefault();
    e.stopPropagation();
    if (Date.now() - lastHandledAt < 420) return;
    lastHandledAt = Date.now();
    setAiFloatingOverlayOpen(!State.aiOverlayOpen);
  });

  window.addEventListener("resize", () => {
    if (fab.style.left && fab.style.top) {
      const curL = parseFloat(fab.style.left);
      const curT = parseFloat(fab.style.top);
      const snappedL = curL + FAB_SIZE / 2 < window.innerWidth / 2
        ? EDGE_MARGIN : (window.innerWidth - FAB_SIZE - EDGE_MARGIN);
      applyPos(snappedL, curT, false);
    }
  });
}

function updateAiAgentRunControls(status, statusMsg) {
  State.aiSessionStatus = status || "IDLE";
  const running = status === "RUNNING" || status === "AWAITING_APPROVAL";
  const badgeText = running ? (statusMsg || status) : "Idle";
  const badgeCls = "pill mono " + (status === "AWAITING_APPROVAL" ? "pill-amber" : (running ? "pill-blue" : "pill-muted"));

  for (const id of ["aiAgentRunBadge", "aiFloatRunBadge"]) {
    const b = document.getElementById(id);
    if (b) { b.textContent = badgeText; b.className = badgeCls; }
  }
  for (const id of ["btnAiAgentStop", "btnAiFloatStop"]) {
    const sb = document.getElementById(id);
    if (sb) sb.style.display = running ? "inline-flex" : "none";
  }
  const sendBtn = document.getElementById("btnAiRunAgent");
  if (sendBtn) {
    sendBtn.disabled = running;
    sendBtn.textContent = running ? "⏳ Working..." : "➤ Send";
  }
  const floatSend = document.getElementById("btnAiFloatSend");
  if (floatSend) {
    floatSend.disabled = running;
    floatSend.textContent = running ? "⏳" : "➤";
  }
  updateAiChatHeadIndicators();
}

function buildAiChatTimelineHtml(items) {
  if (!items.length) {
    return `
      <div class="ai-chat-welcome">
        <strong>Interactive AI Coding Agent Ready</strong>
        <div class="muted mt-8">Talk to me naturally like Claude Code. I can directly inspect files, create missing files, edit code with live diffs, download missing files/assets into your project, run Termux shell commands (<code>curl</code>, <code>wget</code>, <code>keytool</code>, <code>git</code>, <code>pkg</code>), and verify fixes with Gradle.</div>
      </div>`;
  }

  return items.map(it => {
    if (it.type === "user") {
      const att = (it.attached_files || []).length ? `<div class="muted mono mt-8" style="font-size:11px">📎 ${it.attached_files.map(f => esc(f)).join(", ")}</div>` : "";
      const bl = it.has_build_log ? `<div class="muted mt-8" style="font-size:11px">⚠ Attached Gradle build error log</div>` : "";
      return `<div class="ai-msg-user">${esc(it.text || "")}${att}${bl}</div>`;
    }
    if (it.type === "thought") {
      return `<div class="ai-msg-thought">💭 Step ${Number(it.step || 1)}: ${esc(it.text || "")}</div>`;
    }
    if (it.type === "system") {
      return `<div class="ai-msg-system">${esc(it.text || "")}</div>`;
    }
    if (it.type === "error") {
      return `<div class="ai-msg-error">❌ ${esc(it.text || "")}</div>`;
    }
    if (it.type === "tool") {
      const st = String(it.status || "RUNNING");
      const cls = st === "DONE" ? "done" : (st === "ERROR" || st === "REJECTED" ? "err" : (st === "AWAITING_APPROVAL" ? "awaiting" : ""));
      const pillCls = st === "DONE" ? "pill-green" : (st === "ERROR" || st === "REJECTED" ? "pill-red" : (st === "AWAITING_APPROVAL" ? "pill-amber" : "pill-blue"));
      const approvalBar = (st === "AWAITING_APPROVAL" && it.approval_id) ? `
        <div class="toolbar-row mt-8">
          <button type="button" class="btn btn-primary btn-xs" onclick="resolveAiToolApproval('${esc(it.approval_id)}', true)">✅ Approve &amp; Run</button>
          <button type="button" class="btn btn-danger btn-xs" onclick="resolveAiToolApproval('${esc(it.approval_id)}', false)">✕ Reject</button>
        </div>` : "";
      const diffBlock = it.diff ? `<pre class="ai-diff-pre">${renderColoredDiffHtml(it.diff)}</pre>` : "";
      const outBlock = it.output ? `<pre class="ai-tool-output">${esc(it.output)}</pre>` : "";
      return `
        <div class="ai-tool-card ${cls}">
          <div class="ai-tool-head">
            <span class="ai-tool-summary mono">${esc(it.summary || it.tool || "Tool")}</span>
            <span class="pill ${pillCls}">${esc(st)}</span>
          </div>
          ${approvalBar}
          ${diffBlock}
          ${outBlock}
        </div>`;
    }
    if (it.type === "assistant") {
      const meta = (it.provider_name || it.model_id)
        ? `<div class="muted mono" style="font-size:11px">✨ ${esc(it.provider_name || "AI")} · ${esc(it.model_id || "")}</div>` : "";
      const actions = it.patch_batch_id ? `
        <div class="toolbar-row mt-8">
          <button type="button" class="btn btn-ghost btn-xs" onclick="rollbackAiTurnCheckpoint('${esc(it.patch_batch_id)}')">↩ Undo Turn (${Number(it.mutated_files || 0)} file(s))</button>
          <button type="button" class="btn btn-primary btn-xs" onclick="setAiFloatingOverlayOpen(false); UI.switchView('build'); startBuild();">▶ Build APK</button>
        </div>` : "";
      return `
        <div class="ai-msg-assistant">
          ${meta}
          <div class="ai-msg-body">${esc(it.text || "")}</div>
          ${actions}
        </div>`;
    }
    return "";
  }).join("");
}

function renderAiChatThread() {
  const html = buildAiChatTimelineHtml(State.aiSessionTimeline || []);
  for (const id of ["aiChatThread", "aiFloatChatThread"]) {
    const thread = document.getElementById(id);
    if (!thread) continue;
    thread.innerHTML = html;
    thread.scrollTop = thread.scrollHeight;
  }
}

async function maybeReloadEditorAfterAiMutation(timeline) {
  if (!timeline || !timeline.length) return;
  for (let i = timeline.length - 1; i >= 0; i--) {
    const it = timeline[i];
    if (it && it.type === "assistant" && it.patch_batch_id) {
      if (it.patch_batch_id !== State.aiLastReloadedBatchId) {
        State.aiLastReloadedBatchId = it.patch_batch_id;
        if (State.view === "editor") {
          await loadFileExplorer();
          if (State.activeFilePath) await openIdeFile(State.activeFilePath, false, 0, true);
        }
      }
      break;
    }
  }
}

function applyAiSessionSnapshot(r) {
  if (!r || !r.ok) return;
  State.aiSessionId = r.session_id || State.aiSessionId;
  const nextTimeline = r.timeline || [];
  const minimized = !State.aiOverlayOpen && State.view !== "ai";
  if (minimized && nextTimeline.length > State.aiLastKnownTimelineLen) {
    const newAsst = nextTimeline.slice(State.aiLastKnownTimelineLen).filter(x => x.type === "assistant").length;
    if (newAsst > 0) State.aiFabUnreadCount += newAsst;
  }
  State.aiLastKnownTimelineLen = nextTimeline.length;
  State.aiSessionTimeline = nextTimeline;
  const budgetPill = document.getElementById("aiBudgetPill");
  if (budgetPill) {
    const totalTok = (r.total_input_tokens || 0) + (r.total_output_tokens || 0);
    const maxTokStr = (r.max_tokens_per_turn || 0) > 0 ? `${Math.round(r.max_tokens_per_turn / 1000)}k` : "∞";
    budgetPill.textContent = `Steps: ${r.total_steps || 0} (cap ${r.max_steps_per_turn || 12}) · Tools: ${r.total_tool_calls || 0} · Tok: ${totalTok} (cap ${maxTokStr})`;
  }
  updateAiAgentRunControls(r.status || "IDLE", r.status_message || "");
  renderAiChatThread();
  if (r.status === "RUNNING" || r.status === "AWAITING_APPROVAL") {
    ensureAiAgentPolling();
  } else {
    stopAiAgentPolling();
    maybeReloadEditorAfterAiMutation(nextTimeline);
  }
}

async function syncAiAgentSession() {
  const activeProj = getActiveProject();
  const pid = activeProj ? activeProj.id : "";
  const r = await api("GET", `/api/ai/agent/session?session_id=${encodeURIComponent(State.aiSessionId || "")}&project_id=${encodeURIComponent(pid)}`);
  applyAiSessionSnapshot(r);
}

function ensureAiAgentPolling() {
  if (State.aiAgentPollTimer) return;
  State.aiAgentPollTimer = setInterval(async () => {
    await syncAiAgentSession();
  }, 900);
}

function stopAiAgentPolling() {
  if (State.aiAgentPollTimer) {
    clearInterval(State.aiAgentPollTimer);
    State.aiAgentPollTimer = null;
  }
}

function handleLiveAiAgentEvent(ev) {
  if (!ev) return;
  if (ev.kind === "thinking") {
    updateAiAgentRunControls("RUNNING", ev.message || ("Step " + ev.step + "..."));
    return;
  }
  if (ev.kind === "run_done") {
    syncAiAgentSession();
    return;
  }
  // Upsert timeline item live for instant feedback
  if (ev.id) {
    const idx = State.aiSessionTimeline.findIndex(x => x.id === ev.id);
    if (idx >= 0) State.aiSessionTimeline[idx] = ev;
    else State.aiSessionTimeline.push(ev);
    if (ev.kind === "approval_required") {
      updateAiAgentRunControls("AWAITING_APPROVAL", "Approval required");
    } else if (ev.kind === "tool_start") {
      updateAiAgentRunControls("RUNNING", ev.summary || ev.tool);
    }
    if (ev.kind === "tool_result" && String(ev.tool || "").startsWith("proot_") && State.view === "proot") {
      loadProotManager(true);
    }
    renderAiChatThread();
  }
}

async function sendAiAgentMessage(overrideText, overrideBuildLog, sourceInputId) {
  const activeInputId = sourceInputId || (State.aiOverlayOpen ? "aiFloatPrompt" : "aiAgentPrompt");
  const promptEl = document.getElementById(activeInputId) || document.getElementById("aiAgentPrompt");
  const text = (overrideText !== undefined ? overrideText : (promptEl ? promptEl.value : "")).trim();
  const buildLog = (overrideBuildLog !== undefined ? overrideBuildLog : State.aiPendingBuildLog).trim();
  if (!text && !buildLog) return toast("Type a message or attach a build error first");

  const activeProj = getActiveProject();
  const modelEl = State.aiOverlayOpen ? document.getElementById("aiFloatModelQuick") : document.getElementById("aiAgentModelQuick");
  const quickModel = (modelEl && modelEl.value) || "";
  const approveEl = State.aiOverlayOpen ? document.getElementById("aiFloatAutoApprove") : document.getElementById("aiAgentAutoApprove");
  const autoApprove = ((approveEl && approveEl.value) || "true") === "true";

  if (promptEl && overrideText === undefined) promptEl.value = "";
  const filesToSend = [...State.aiPendingAttachedFiles];
  State.aiPendingBuildLog = "";
  State.aiPendingAttachedFiles = [];
  renderAiComposerAttachments();

  updateAiAgentRunControls("RUNNING", "Starting agent...");
  const r = await api("POST", "/api/ai/agent/send", {
    session_id: State.aiSessionId || "",
    project_id: activeProj ? activeProj.id : "",
    message: text,
    build_log: buildLog,
    attached_files: filesToSend,
    model_id: quickModel,
    auto_approve: autoApprove,
    skills: State.aiPinnedSkills || []
  });
  if (!r || !r.ok) {
    updateAiAgentRunControls("IDLE", "Idle");
    return toast((r && r.error) || "Could not start AI agent turn");
  }
  applyAiSessionSnapshot(r);
}

async function resolveAiToolApproval(approvalId, approve) {
  const r = await api("POST", "/api/ai/agent/approve", {
    session_id: State.aiSessionId,
    approval_id: approvalId,
    approve: !!approve
  });
  applyAiSessionSnapshot(r);
}

async function stopAiAgentTurn() {
  if (!State.aiSessionId) return;
  const r = await api("POST", "/api/ai/agent/cancel", { session_id: State.aiSessionId });
  applyAiSessionSnapshot(r);
  toast("AI agent stopped");
}

async function startNewAiAgentChat() {
  const activeProj = getActiveProject();
  const r = await api("POST", "/api/ai/agent/reset", {
    session_id: State.aiSessionId || "",
    project_id: activeProj ? activeProj.id : ""
  });
  applyAiSessionSnapshot(r);
  loadSavedAiSessionsList();
  toast("Started a fresh persistent AI session");
}

async function rollbackAiTurnCheckpoint(batchId) {
  const r = await api("POST", "/api/ai/agent/rollback", {
    session_id: State.aiSessionId,
    patch_batch_id: batchId
  });
  if (r && r.ok) {
    toast(`Rolled back ${r.rolled_back_count} file(s)`);
    await syncAiAgentSession();
  } else {
    toast((r && r.error) || "Rollback failed");
  }
}

async function sendBuildFailureToAiAgent(autoRun) {
  const preText = (document.getElementById("buildLogsPre") && document.getElementById("buildLogsPre").textContent) || "";
  const errReport = (State.latestWhatWentWrong && State.latestWhatWentWrong.trim()) ? State.latestWhatWentWrong : preText;
  const analysis = State.wwwCrashAnalysis;
  const frames = (analysis && analysis.frames) || [];
  for (const f of frames.slice(0, 3)) {
    if (f && f.path && !State.aiPendingAttachedFiles.includes(f.path)) {
      State.aiPendingAttachedFiles.push(f.path);
    }
  }
  document.getElementById("aiLogInput").value = errReport;
  State.aiPendingBuildLog = errReport;
  renderAiComposerAttachments();

  // Open the floating AI overlay right on top of Build Center so logs stay visible behind it
  if (State.view !== "ai") {
    await setAiFloatingOverlayOpen(true);
  } else {
    UI.switchAiTab("agent");
  }
  if (autoRun) {
    const promptMsg = (analysis && analysis.ai_prompt_bundle)
      ? analysis.ai_prompt_bundle
      : "Inspect the project and this build error, create or download any missing files via Termux if needed, apply surgical fixes, and verify the Gradle build.";
    sendAiAgentMessage(promptMsg, errReport);
  }
}
