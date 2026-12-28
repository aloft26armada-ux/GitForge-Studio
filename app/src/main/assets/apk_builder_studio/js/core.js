/* GitForge Studio Module: js/core.js — Core State, Session Auth, API Client, Router & SSE */
window.GitForgeModules = window.GitForgeModules || [];
window.GitForgeModules.push({ name: "core.js", lines: 520 });

/* Hybrid Android APK Builder Studio — Complete Frontend Controller */
const State = {
  view: "dashboard",
  projects: [],
  activeProjectId: "",
  templates: [],
  lpData: null,
  lpSelectedScreen: "",
  lpDevicePreset: "phone",
  lpLandscape: false,
  lpAppLight: false,
  lpAutoSync: true,
  lpSyncTimer: null,
  lpRuntimeEvents: [],
  lpAutoLaunchSandboxAfterBuild: false,
  lpInlineSandboxMounted: false,
  lpInlineFullscreen: false,
  lpInlineLastError: "",
  lpInlineSyncRaf: 0,
  lpLastSentRectKey: "",
  lpLoadSeq: 0,
  lpFetchInFlight: false,
  ideFiles: [],
  ideExpandedDirs: new Set(),
  sidebarOpen: false,
  ideDrawerOpen: false,
  ideTreeFilter: "",
  ideFontSize: Number(localStorage.getItem("apkbuilder_ide_font_size") || 13),
  ideBaseFontSize: 13,
  ideMinFontSize: 7,
  ideMaxFontSize: 34,
  activeFilePath: "",
  autosaveTimer: null,
  sseSource: null,
  activeBuildJobId: "",
  activePrepRows: {},
  prepCollapsed: true,
  prepUserPinned: false,
  historyCollapsed: true,
  buildHistoryItems: [],
  logWrap: true,
  logExpanded: false,
  latestWhatWentWrong: "",
  buildScriptsSummary: null,
  lastBuildUsedScript: false,
  expandedProjectConfigIds: new Set(),
  artifactsByBuildJobId: {},
  expandedHistoryDetailIds: new Set(),
  projectsTab: "list",
  ghTab: "config",
  aiTab: "agent",
  aiConfig: null,
  aiModels: [],
  aiSupportedProviders: [],
  aiSessionId: "",
  aiSessionTimeline: [],
  aiSessionStatus: "IDLE",
  aiPendingBuildLog: "",
  aiPendingAttachedFiles: [],
  aiAgentPollTimer: null,
  aiOverlayOpen: false,
  aiOverlayOpenedAt: 0,
  aiOverlayExpanded: false,
  aiFabUnreadCount: 0,
  aiLastKnownTimelineLen: 0,
  aiLastReloadedBatchId: "",
  ghConfig: null,
  ghRepos: [],
  ghRepoDetails: null,
  ghBranches: [],
  ghLatestCommit: null,
  ghCommits: [],
  ghDetected: null,
  ghBranchSyncTimer: null,
  ghProjectFiles: [],
  ghStagedPaths: new Set(),
  ghStageAllActive: false,
  ghStagedPreviewOpen: false,
  ghActivePushJobId: "",
  ghPushPollTimer: null,
  resources: [],
  downloads: [],
  cacheStats: {},
  prootData: null,
  prootFilter: "all",
  prootSearch: "",
  prootTargetAppDistro: "",
  prootAutoOpenX11OnSuccess: false,
  authToken: "",
  lpCrashAnalysis: null,
  wwwCrashAnalysis: null,
  ideTabs: [],
  ideSyntaxEnabled: (localStorage.getItem("apkbuilder_ide_syntax") !== "false"),
  ideUndoDebounceTimer: null,
  ghLocalGitStatus: null,
  ghCurrentDiffPath: "",
  aiSkillCatalog: [],
  aiPinnedSkills: [],
  lpRawLogcatText: "",
  lpLogcatLevel: "ALL",
  lpLogcatQuery: "",
  lpInspectorEnabled: false,
  lpInspectedNode: null,
  lpInspectorTree: [],
  artifactQualityById: {}
};

function getStudioAuthToken() {
  if (State.authToken) return State.authToken;
  try {
    if (window.AndroidApkBuilder && typeof window.AndroidApkBuilder.getSessionToken === "function") {
      const t = String(window.AndroidApkBuilder.getSessionToken() || "").trim();
      if (t) {
        State.authToken = t;
        stripAuthTokenFromHash();
        return t;
      }
    }
  } catch (ignored) {}
  try {
    const rawHash = String(window.location.hash || "").replace(/^#/, "");
    const m = rawHash.match(/(?:^|&)gf_token=([A-Za-z0-9_-]+)/);
    if (m && m[1]) {
      State.authToken = m[1];
      stripAuthTokenFromHash();
      return State.authToken;
    }
  } catch (ignored) {}
  return "";
}

function stripAuthTokenFromHash() {
  try {
    const rawHash = String(window.location.hash || "").replace(/^#/, "");
    if (!rawHash.includes("gf_token=")) return;
    const clean = rawHash.replace(/(?:^|&)gf_token=[A-Za-z0-9_-]+/g, "").replace(/^&+|&+$/g, "");
    history.replaceState(null, "", window.location.pathname + window.location.search + (clean ? "#" + clean : ""));
  } catch (ignored) {}
}

function withAuthToken(url) {
  const tok = getStudioAuthToken();
  if (!tok || !url) return url;
  if (String(url).includes("gf_token=")) return url;
  return url + (String(url).includes("?") ? "&" : "?") + "gf_token=" + encodeURIComponent(tok);
}

async function api(method, path, body, timeoutMs = 0) {
  const headers = { "Content-Type": "application/json" };
  const tok = getStudioAuthToken();
  if (tok) headers["X-GitForge-Token"] = tok;
  const opts = { method, headers };
  if (body !== undefined && method !== "GET") opts.body = JSON.stringify(body);
  let ctrl = null;
  let timer = null;
  if (timeoutMs > 0 && typeof AbortController === "function") {
    ctrl = new AbortController();
    opts.signal = ctrl.signal;
    timer = setTimeout(() => ctrl.abort(), timeoutMs);
  }
  try {
    const res = await fetch(path, opts);
    const data = await res.json().catch(() => ({ ok: false, error: "Invalid JSON response" }));
    if (!res.ok && data.ok === undefined) data.ok = false;
    return data;
  } catch (e) {
    return { ok: false, error: (e && e.name === "AbortError") ? "Request timed out" : String((e && e.message) || "Network error") };
  } finally {
    if (timer) clearTimeout(timer);
  }
}

function fmtBytes(b) {
  const n = Number(b || 0);
  if (n < 1024) return n + " B";
  if (n < 1024 * 1024) return (n / 1024).toFixed(1) + " KB";
  if (n < 1024 * 1024 * 1024) return (n / (1024 * 1024)).toFixed(1) + " MB";
  return (n / (1024 * 1024 * 1024)).toFixed(2) + " GB";
}

function fmtTime(ms) {
  if (!ms) return "—";
  return new Date(ms).toLocaleString();
}

function esc(s) {
  return String(s == null ? "" : s)
    .replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;").replace(/"/g, "&quot;").replace(/'/g, "&#39;");
}

function toast(msg) {
  const t = document.getElementById("toast");
  t.textContent = msg;
  t.classList.add("show");
  clearTimeout(toast._tm);
  toast._tm = setTimeout(() => t.classList.remove("show"), 3200);
}

async function copyTextToClipboard(text, label, buttonEl) {
  const payload = String(text || "");
  if (!payload.trim()) {
    toast("Nothing to copy yet");
    return false;
  }
  let ok = false;
  try {
    if (window.AndroidApkBuilder && typeof window.AndroidApkBuilder.copyToClipboard === "function") {
      ok = !!window.AndroidApkBuilder.copyToClipboard(payload);
    }
  } catch (e) {
    ok = false;
  }
  if (!ok && navigator.clipboard && navigator.clipboard.writeText) {
    try {
      await navigator.clipboard.writeText(payload);
      ok = true;
    } catch (e) {
      ok = false;
    }
  }
  if (!ok) {
    try {
      const ta = document.createElement("textarea");
      ta.value = payload;
      ta.setAttribute("readonly", "");
      ta.style.position = "fixed";
      ta.style.opacity = "0";
      ta.style.top = "0";
      ta.style.left = "0";
      document.body.appendChild(ta);
      ta.focus();
      ta.select();
      ok = document.execCommand("copy");
      document.body.removeChild(ta);
    } catch (e) {
      ok = false;
    }
  }
  if (ok) {
    toast("Copied " + (label || "text") + " (" + payload.length.toLocaleString() + " chars)");
    if (buttonEl) {
      const orig = buttonEl.dataset.origLabel || buttonEl.textContent;
      buttonEl.dataset.origLabel = orig;
      buttonEl.textContent = "✓ Copied!";
      clearTimeout(buttonEl._copyTimer);
      buttonEl._copyTimer = setTimeout(() => { buttonEl.textContent = orig; }, 1800);
    }
  } else {
    toast("Copy failed — select text directly in the log box");
  }
  return ok;
}

const UI = {
  switchView(view) {
    State.view = view;
    document.querySelectorAll(".view").forEach(v => v.classList.remove("active"));
    const el = document.getElementById("view-" + view);
    if (el) el.classList.add("active");
    const mainContent = document.getElementById("mainContent");
    if (mainContent) mainContent.classList.toggle("editor-fullscreen", view === "editor");
    document.body.classList.toggle("on-build-view", view === "build");
    document.querySelectorAll("[data-view]").forEach(b => b.classList.toggle("active", b.dataset.view === view));
    setSidebarOpen(false);
    setIdeFilesDrawerOpen(false);

    const titles = {
      dashboard: "Dashboard", projects: "Projects", preview: "Live Real App Preview",
      editor: "Code Editor", build: "Build Center", resources: "Resource Manager",
      proot: "Linux PRoot Distros",
      exports: "Keystores and Signing", templates: "Templates", ai: "AI Assistant", settings: "Settings"
    };
    document.getElementById("pageTitle").textContent = titles[view] || "Studio";

    if (view === "dashboard") loadDashboard();
    if (view === "projects") {
      loadProjects();
      if (State.projectsTab === "github") {
        loadUnifiedGithubWorkspace(false);
      } else {
        refreshGithubStatusBadgeQuietly();
      }
    }
    if (view === "preview") {
      loadLivePreview();
    } else {
      stopLivePreviewAutoSync();
      hideInlineSandboxOverlay(false);
    }
    if (view === "editor") loadFileExplorer();
    if (view === "build") loadBuildCenter();
    if (view === "resources") loadResourceManager();
    if (view === "proot") loadProotManager();
    if (view === "exports") loadKeystoresAndSigning();
    if (view === "templates") loadTemplates();
    if (view === "ai") {
      setAiFloatingOverlayOpen(false);
      loadAiWorkspace();
    }
    if (view === "settings") {
      loadSettings();
    }
    updateAiChatHeadVisibility();
  },
  switchAiTab(tab) {
    const valid = ["agent", "config", "diag", "gen"];
    State.aiTab = valid.includes(tab) ? tab : "agent";
    const map = {
      agent: ["aiTabAgent", "aiPanelAgent"],
      config: ["aiTabConfig", "aiPanelConfig"],
      diag: ["aiTabDiag", "aiPanelDiag"],
      gen: ["aiTabGen", "aiPanelGen"]
    };
    for (const [key, [btnId, panelId]] of Object.entries(map)) {
      const active = key === State.aiTab;
      const btn = document.getElementById(btnId);
      const panel = document.getElementById(panelId);
      if (btn) {
        btn.classList.toggle("active", active);
        btn.setAttribute("aria-selected", String(active));
      }
      if (panel) {
        panel.style.display = active ? "block" : "none";
        panel.classList.toggle("active", active);
      }
    }
  },
  switchProjectsTab(tab) {
    State.projectsTab = tab === "github" ? "github" : "list";
    const isGh = State.projectsTab === "github";
    const tList = document.getElementById("projectsTabList");
    const tGh = document.getElementById("projectsTabGithub");
    const pList = document.getElementById("projectsPanelList");
    const pGh = document.getElementById("projectsPanelGithub");
    if (tList) { tList.classList.toggle("active", !isGh); tList.setAttribute("aria-selected", String(!isGh)); }
    if (tGh) { tGh.classList.toggle("active", isGh); tGh.setAttribute("aria-selected", String(isGh)); }
    if (pList) pList.style.display = isGh ? "none" : "block";
    if (pGh) pGh.style.display = isGh ? "block" : "none";
    if (!isGh) loadProjects();
    if (isGh) {
      UI.switchGithubTab(State.ghTab || "config", false);
      loadUnifiedGithubWorkspace(false);
    }
  },
  switchGithubTab(tab, refreshIfNeeded = true) {
    const valid = ["config", "repos", "push", "history"];
    State.ghTab = valid.includes(tab) ? tab : "config";
    const map = {
      config: ["ghTabConfig", "ghSecConfig"],
      repos: ["ghTabRepos", "ghSecRepos"],
      push: ["ghTabPush", "ghSecPush"],
      history: ["ghTabHistory", "ghSecHistory"]
    };
    for (const [key, [btnId, panelId]] of Object.entries(map)) {
      const active = key === State.ghTab;
      const btn = document.getElementById(btnId);
      const panel = document.getElementById(panelId);
      if (btn) {
        btn.classList.toggle("active", active);
        btn.setAttribute("aria-selected", String(active));
      }
      if (panel) {
        panel.style.display = active ? "block" : "none";
        panel.classList.toggle("active", active);
      }
    }
    if (refreshIfNeeded) {
      if (State.ghTab === "push") {
        if (!State.ghProjectFiles.length) loadGithubProjectFiles();
        else updateGhStagedSummary();
        loadLocalGitStatus(true);
      } else if (State.ghTab === "repos") {
        renderGithubRepoSelect();
        renderGithubRepoSummaryFromState();
      } else if (State.ghTab === "history") {
        renderGithubCommitsFromState();
      }
    }
  },
  openCreateProjectModal() {
    if (State.view === "projects" && State.projectsTab !== "list") {
      UI.switchProjectsTab("list");
    }
    document.getElementById("createProjectModal").style.display = "grid";
    syncInlineSandboxOverlayVisibility();
  },
  closeModal(id) {
    document.getElementById(id).style.display = "none";
    syncInlineSandboxOverlayVisibility();
  }
};

function getActiveProject() {
  return State.projects.find(p => p.id === State.activeProjectId) || null;
}

function updateGlobalResourceBar(stats, missingCount) {
  if (!stats) return;
  State.cacheStats = stats;
  const st = stats.system_status || "READY";
  document.getElementById("rsSystemStatus").textContent = st;
  const dot = document.getElementById("rsStatusDot");
  dot.className = "dot " + (st === "READY" ? "dot-green" : (st === "DOWNLOADING" ? "dot-amber" : "dot-red"));
  document.getElementById("rsCachedCount").textContent = stats.total_cached_resources || 0;
  document.getElementById("rsCacheSize").textContent = fmtBytes(stats.total_cache_bytes || 0);
  document.getElementById("rsDiskFree").textContent = fmtBytes(stats.available_disk_bytes || 0);
  if (missingCount !== undefined) document.getElementById("rsMissingCount").textContent = missingCount;
  const dl = stats.downloads_in_progress || 0;
  document.getElementById("rsDownloadActivity").textContent = dl > 0 ? (dl + " active") : "Idle";
  document.getElementById("rsHitRate").textContent = (stats.hit_rate_percent || 0) + "%";
}

function disconnectSse() {
  if (State.sseSource) {
    try { State.sseSource.close(); } catch (e) {}
    State.sseSource = null;
  }
}

function connectSse() {
  disconnectSse();
  try {
    const es = new EventSource(withAuthToken("/api/events"));
    State.sseSource = es;
    es.addEventListener("connected", (e) => {
      document.getElementById("sseBadge").textContent = "SSE Live";
      const d = JSON.parse(e.data);
      if (d.cache) updateGlobalResourceBar(d.cache);
      if (d.active_builds && d.active_builds.length) {
        applyActiveBackgroundBuilds(d.active_builds, false);
      } else {
        syncActiveBackgroundBuild(false);
      }
    });
    es.addEventListener("build_state", (e) => {
      const d = JSON.parse(e.data);
      if (!State.activeBuildJobId || d.build_job_id === State.activeBuildJobId) {
        State.activeBuildJobId = d.build_job_id;
        renderBuildStateBanner(d.state, d.label, d.detail, d.progress);
      }
      const isTerminal = d.state === "SUCCESS" || d.state === "FAILED" || d.state === "CANCELLED";
      if (!isTerminal) {
        renderBgBuildTopBanner({
          build_job_id: d.build_job_id,
          project_name: (getActiveProject() && getActiveProject().name) || "Android Project",
          label: d.label || d.state,
          detail: d.detail || "",
          progress: d.progress || 0
        });
      } else {
        renderBgBuildTopBanner(null);
      }
      refreshCacheStatusQuietly();
      if (isTerminal) {
        loadBuildHistory();
        if (d.build_job_id && (!State.activeBuildJobId || d.build_job_id === State.activeBuildJobId)) {
          viewBuildLogs(d.build_job_id, false);
        }
        if (d.state === "SUCCESS") {
          const activeProj = getActiveProject();
          if (activeProj && window.AndroidApkBuilder && typeof window.AndroidApkBuilder.invalidateInlineSandbox === "function") {
            window.AndroidApkBuilder.invalidateInlineSandbox(activeProj.id);
          }
          State.lpAutoLaunchSandboxAfterBuild = false;
          toast("Build succeeded! Auto-loading Live App Preview (9:16)...");
          if (State.view === "preview") {
            loadLivePreview(false, true);
          } else {
            // Automatically open Live Preview page & mount the freshly built APK in the 9:16 viewport!
            UI.switchView("preview");
          }
        }
      }
    });
    es.addEventListener("resource_prep", (e) => {
      const d = JSON.parse(e.data);
      const key = d.resource_type + ":" + d.version;
      State.activePrepRows[key] = d;
      renderLivePrepRows();
      refreshCacheStatusQuietly();
    });
    es.addEventListener("build_log", (e) => {
      const d = JSON.parse(e.data);
      if (!State.activeBuildJobId || d.build_job_id === State.activeBuildJobId) {
        appendBuildLogLine(`[${d.level}] ${d.line}`);
      }
    });
    es.addEventListener("github_push", (e) => {
      const d = JSON.parse(e.data);
      if (State.ghActivePushJobId && d.push_job_id === State.ghActivePushJobId) {
        renderGhPushProgress(d.phase, d.progress, d.message, d.files_done, d.files_total);
      }
    });
    es.addEventListener("ai_agent_event", (e) => {
      const d = JSON.parse(e.data);
      if (State.aiSessionId && d.session_id === State.aiSessionId) {
        handleLiveAiAgentEvent(d);
      }
    });
    es.addEventListener("proot_log", (e) => {
      const d = JSON.parse(e.data);
      appendProotConsoleLine(d.line || "");
    });
    es.addEventListener("proot_state", (e) => {
      const d = JSON.parse(e.data);
      handleProotTaskStateEvent(d);
    });
    es.onerror = () => {
      document.getElementById("sseBadge").textContent = "Reconnecting...";
    };
  } catch (err) {
    console.error(err);
  }
}

async function refreshCacheStatusQuietly() {
  const r = await api("GET", "/api/resources/status");
  if (r.ok && r.stats) updateGlobalResourceBar(r.stats);
}
