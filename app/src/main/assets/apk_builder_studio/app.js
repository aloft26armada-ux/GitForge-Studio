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
  prootAutoOpenX11OnSuccess: false
};

async function api(method, path, body, timeoutMs = 0) {
  const opts = { method, headers: { "Content-Type": "application/json" } };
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
    .replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;").replace(/"/g, "&quot;");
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
    const es = new EventSource("/api/events");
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

// ============================================================================
// 1. DASHBOARD & PROJECTS
// ============================================================================
async function loadDashboard() {
  const [health, builds] = await Promise.all([api("GET", "/api/health"), api("GET", "/api/builds")]);
  if (health.ok) {
    updateGlobalResourceBar(health.cache);
    document.getElementById("dashProjectsCount").textContent = health.projects_count || 0;
    document.getElementById("dashCacheCount").textContent = health.cache.total_cached_resources || 0;
    document.getElementById("dashCacheSub").textContent = fmtBytes(health.cache.total_cache_bytes) + " persisted globally";
    document.getElementById("dashHitRate").textContent = (health.cache.hit_rate_percent || 0) + "%";
    document.getElementById("dashHitSub").textContent = `${health.cache.total_hits || 0} hits · ${health.cache.total_misses || 0} misses`;
    document.getElementById("dashArtifactsCount").textContent = health.artifacts_count || 0;
  }
  const el = document.getElementById("dashRecentBuilds");
  const list = (builds.builds || []).slice(0, 6);
  el.innerHTML = list.length ? list.map(b => `
    <div class="list-row">
      <div>
        <strong>${esc(b.build_type.toUpperCase())} ${esc(b.output_format.toUpperCase())}</strong>
        <div class="muted">${esc(b.id)} · Hits ${b.cache_hit_count} / Misses ${b.cache_miss_count}</div>
      </div>
      <span class="pill ${statusPillClass(b.status)}">${esc(b.status)}</span>
    </div>`).join("") : `<div class="muted">No builds yet. Create or select a project and click Build APK.</div>`;
}

function renderProjectsList() {
  const grid = document.getElementById("projectsGrid");
  if (!grid) return;
  if (!State.projects.length) {
    grid.innerHTML = `<p class="muted">No Android projects yet. Create one, import a ZIP/Git repository, or pick a template.</p>`;
    return;
  }

  grid.innerHTML = State.projects.map(p => {
    const cfg = p.configuration || {};
    const active = p.id === State.activeProjectId;
    const cfgExpanded = State.expandedProjectConfigIds.has(p.id);
    return `
      <div class="project-item ${active ? "active-project" : ""}" data-project-card="${esc(p.id)}">
        <div class="project-item-head">
          <div class="project-item-title-wrap">
            <div class="project-item-title-row">
              <strong>${esc(p.name)}</strong>
              ${active ? `<span class="pill pill-green">ACTIVE</span>` : ""}
            </div>
            <div class="muted mono project-item-pkg">${esc(p.package_name)}</div>
          </div>
          <div class="project-item-pills">
            <span class="pill pill-blue">${esc(p.language)}</span>
          </div>
        </div>
        <div class="muted mt-8">SDK ${cfg.compile_sdk || 35} · Gradle ${esc(cfg.gradle_version || "8.7")} · AGP ${esc(cfg.agp_version || "8.6.1")} · JDK ${esc(cfg.java_version || "17")}</div>
        <div class="toolbar-row mt-12">
          <button type="button" class="btn ${active ? "btn-secondary" : "btn-primary"} btn-xs" onclick="selectProject('${esc(p.id)}')">${active ? "✓ Active" : "Open"}</button>
          <button type="button" class="btn btn-secondary btn-xs" data-pid="${esc(p.id)}" data-pname="${esc(p.name)}" onclick="duplicateProject(this.dataset.pid, this.dataset.pname)">Duplicate</button>
          <a class="btn btn-ghost btn-xs" href="/api/projects/${esc(p.id)}/export-zip">Export ZIP</a>
          <button type="button" class="btn btn-danger btn-xs" onclick="deleteProject('${esc(p.id)}')">Delete</button>
        </div>

        <!-- Inline Collapsible Project Configuration (Collapsed by Default) -->
        <div class="project-cfg-box ${cfgExpanded ? "expanded" : ""}" data-project-cfg="${esc(p.id)}">
          <button type="button" class="project-cfg-toggle" aria-expanded="${cfgExpanded}" onclick="toggleProjectConfig('${esc(p.id)}')">
            <span class="project-cfg-toggle-left">
              <span class="project-cfg-chevron" aria-hidden="true">▸</span>
              <span>⚙ Project Configuration</span>
            </span>
            <span class="muted">${cfgExpanded ? "Collapse" : "Expand"}</span>
          </button>
          <div class="project-cfg-body">
            <div class="form-grid">
              <div><label>Project Name</label><input class="input" data-cfg-field="name" value="${esc(p.name || "")}" /></div>
              <div><label>Package ID</label><input class="input" data-cfg-field="package_name" value="${esc(p.package_name || "")}" /></div>
              <div><label>Gradle Version</label><input class="input" data-cfg-field="gradle_version" value="${esc(cfg.gradle_version || "8.7")}" /></div>
              <div><label>AGP Version</label><input class="input" data-cfg-field="agp_version" value="${esc(cfg.agp_version || "8.6.1")}" /></div>
              <div><label>Compile SDK</label><input type="number" class="input" data-cfg-field="compile_sdk" value="${cfg.compile_sdk || 35}" /></div>
              <div><label>Target SDK</label><input type="number" class="input" data-cfg-field="target_sdk" value="${cfg.target_sdk || 35}" /></div>
              <div><label>Min SDK</label><input type="number" class="input" data-cfg-field="min_sdk" value="${cfg.min_sdk || 24}" /></div>
              <div><label>Build Tools</label><input class="input" data-cfg-field="build_tools" value="${esc(cfg.build_tools || "35.0.0")}" /></div>
              <div><label>Required Java</label><input class="input" data-cfg-field="java_version" value="${esc(cfg.java_version || "17")}" /></div>
            </div>
            <div class="project-cfg-actions">
              <button type="button" class="btn btn-primary btn-sm" onclick="saveProjectConfig('${esc(p.id)}', this)">💾 Save Configuration</button>
            </div>
          </div>
        </div>
      </div>`;
  }).join("");
}

function toggleProjectConfig(projectId) {
  if (State.expandedProjectConfigIds.has(projectId)) {
    State.expandedProjectConfigIds.delete(projectId);
  } else {
    State.expandedProjectConfigIds.add(projectId);
  }
  renderProjectsList();
}

async function saveProjectConfig(projectId, btnEl) {
  const box = btnEl ? btnEl.closest(".project-cfg-box") : null;
  if (!box) return;
  const val = (field) => {
    const el = box.querySelector(`[data-cfg-field="${field}"]`);
    return el ? el.value : "";
  };
  const r = await api("PUT", `/api/projects/${encodeURIComponent(projectId)}`, {
    name: val("name"),
    package_name: val("package_name"),
    configuration: {
      gradle_version: val("gradle_version"),
      agp_version: val("agp_version"),
      compile_sdk: Number(val("compile_sdk") || 35),
      target_sdk: Number(val("target_sdk") || 35),
      min_sdk: Number(val("min_sdk") || 24),
      build_tools: val("build_tools"),
      java_version: val("java_version")
    }
  });
  toast(r.ok ? "Project configuration updated" : (r.error || "Update failed"));
  if (r.ok) await loadProjects();
}

async function loadProjects() {
  const r = await api("GET", "/api/projects");
  State.projects = r.projects || [];
  if (!State.activeProjectId && State.projects.length) State.activeProjectId = State.projects[0].id;
  if (State.activeProjectId && !State.projects.some(p => p.id === State.activeProjectId)) {
    State.activeProjectId = State.projects.length ? State.projects[0].id : "";
  }
  const sel = document.getElementById("globalProjectSelect");
  sel.innerHTML = State.projects.length
    ? State.projects.map(p => `<option value="${esc(p.id)}" ${p.id === State.activeProjectId ? "selected" : ""}>${esc(p.name)} (${esc(p.language)})</option>`).join("")
    : `<option value="">No projects yet</option>`;

  renderProjectsList();
}

function resetLivePreviewStateOnProjectSwitch() {
  State.lpLoadSeq++;
  State.lpFetchInFlight = false;
  State.lpData = null;
  State.lpSelectedScreen = "";
  State.lpRuntimeEvents = [];
  State.lpInlineSandboxMounted = false;
  State.lpInlineFullscreen = false;
  State.lpInlineLastError = "";
  State.lpLastSentRectKey = "";
  stopLivePreviewAutoSync();
  hideInlineSandboxOverlay(true);
}

function selectProject(id) {
  if (State.activeProjectId !== id) {
    resetLivePreviewStateOnProjectSwitch();
  }
  State.activeProjectId = id;
  State.activeFilePath = "";
  State.ideExpandedDirs = new Set();
  document.getElementById("globalProjectSelect").value = id;
  renderProjectsList();
  toast("Active project switched");
}

async function duplicateProject(id, name) {
  const r = await api("POST", `/api/projects/${id}/duplicate`, { name: name + " Copy" });
  if (r.ok) { toast("Project duplicated"); loadProjects(); } else toast(r.error || "Duplicate failed");
}

async function deleteProject(id) {
  if (!confirm("Delete this project and its isolated source directory?")) return;
  const r = await api("DELETE", `/api/projects/${id}`);
  if (r.ok) {
    State.expandedProjectConfigIds.delete(id);
    toast("Project deleted");
    loadProjects();
  } else toast(r.error || "Delete failed");
}

// ============================================================================
// 3. LIVE REAL APP PREVIEW (PHYSICAL DEVICE RUNTIME + INTERACTIVE STAGE)
// ============================================================================
function stopLivePreviewAutoSync() {
  if (State.lpSyncTimer) {
    clearInterval(State.lpSyncTimer);
    State.lpSyncTimer = null;
  }
}

function ensureLivePreviewAutoSync() {
  stopLivePreviewAutoSync();
  if (!State.lpAutoSync || State.view !== "preview") return;
  State.lpSyncTimer = setInterval(() => {
    // Pause background polling while the native inline sandbox is actively running cleanly
    if (State.view === "preview" && !document.hidden && !State.lpFetchInFlight && !State.lpInlineSandboxMounted) {
      loadLivePreview(true);
    }
  }, 10000);
}

function logLivePreviewEvent(msg) {
  const now = new Date();
  const ts = now.toTimeString().slice(0, 8);
  State.lpRuntimeEvents.push(`[${ts}] ${msg}`);
  if (State.lpRuntimeEvents.length > 80) State.lpRuntimeEvents.shift();
  const pre = document.getElementById("lpRuntimeLogPre");
  if (pre) {
    pre.textContent = State.lpRuntimeEvents.join("\n");
    pre.scrollTop = pre.scrollHeight;
  }
}

function updateLivePreviewClock() {
  const el = document.getElementById("lpClockTime");
  if (!el) return;
  const d = new Date();
  el.textContent = String(d.getHours()).padStart(2, "0") + ":" + String(d.getMinutes()).padStart(2, "0");
}

function applyLivePreviewFrameStyle() {
  const frame = document.getElementById("lpDeviceFrame");
  if (!frame) return;
  frame.classList.remove("preset-phone", "preset-compact", "preset-tablet", "landscape", "app-light");
  frame.classList.add("preset-" + (State.lpDevicePreset || "phone"));
  if (State.lpLandscape) frame.classList.add("landscape");
  if (State.lpAppLight) frame.classList.add("app-light");
}

function hasInlineSandboxBridge() {
  return !!(window.AndroidApkBuilder && typeof window.AndroidApkBuilder.mountInlineSandbox === "function");
}

function isStudioOverlayBlockingPreview() {
  if (State.view !== "preview") return true;
  if (State.sidebarOpen || State.aiOverlayOpen || State.ideDrawerOpen) return true;
  const modal = document.getElementById("createProjectModal");
  if (modal && modal.style.display && modal.style.display !== "none") return true;
  return false;
}

function computeInlineViewportRect() {
  const vp = document.getElementById("lpAppViewport");
  if (!vp) return null;
  const r = vp.getBoundingClientRect();
  const mainEl = document.getElementById("mainContent");
  const mr = mainEl ? mainEl.getBoundingClientRect() : { top: 0, bottom: window.innerHeight };
  return {
    left: r.left,
    top: r.top,
    width: r.width,
    height: r.height,
    clipTop: Math.max(0, mr.top),
    clipBottom: Math.min(window.innerHeight, mr.bottom)
  };
}

function hideInlineSandboxOverlay(destroy = false) {
  State.lpLastSentRectKey = "";
  if (destroy) {
    State.lpInlineSandboxMounted = false;
    State.lpInlineFullscreen = false;
  }
  if (window.AndroidApkBuilder && typeof window.AndroidApkBuilder.hideInlineSandbox === "function") {
    window.AndroidApkBuilder.hideInlineSandbox(!!destroy);
  }
}

function syncInlineSandboxOverlayVisibility() {
  if (!hasInlineSandboxBridge()) return;
  if (isStudioOverlayBlockingPreview()) {
    if (!State.lpInlineFullscreen && State.lpLastSentRectKey !== "HIDDEN") {
      State.lpLastSentRectKey = "HIDDEN";
      window.AndroidApkBuilder.hideInlineSandbox(false);
    }
    return;
  }
  const rect = computeInlineViewportRect();
  if (!rect || rect.width < 10 || rect.height < 10) return;
  const p = getActiveProject();
  const matchesActiveProj = !!(p && State.lpData && State.lpData.project_id === p.id);
  const shouldUseInline = !!(matchesActiveProj && State.lpData.has_built_apk && State.lpInlineSandboxMounted && !String(State.lpSelectedScreen || "").startsWith("web:"));
  if (shouldUseInline) {
    const key = [
      Math.round(rect.left), Math.round(rect.top),
      Math.round(rect.width), Math.round(rect.height),
      Math.round(rect.clipTop), Math.round(rect.clipBottom)
    ].join(",");
    if (key === State.lpLastSentRectKey) return;
    State.lpLastSentRectKey = key;
    window.AndroidApkBuilder.updateInlineSandboxBounds(
      rect.left, rect.top, rect.width, rect.height, rect.clipTop, rect.clipBottom, true
    );
  } else if (State.lpLastSentRectKey !== "HIDDEN") {
    State.lpLastSentRectKey = "HIDDEN";
    window.AndroidApkBuilder.hideInlineSandbox(false);
  }
}

function scheduleInlineSandboxBoundsSync() {
  if (State.lpInlineSyncRaf) return;
  State.lpInlineSyncRaf = requestAnimationFrame(() => {
    State.lpInlineSyncRaf = 0;
    syncInlineSandboxOverlayVisibility();
  });
}

window.__syncInlineSandboxRect = scheduleInlineSandboxBoundsSync;
window.__onInlineSandboxState = (st) => {
  if (!st) return;
  State.lpInlineSandboxMounted = !!st.mounted;
  State.lpInlineFullscreen = !!st.fullscreen;
  State.lpInlineLastError = st.error || "";
  const devPill = document.getElementById("lpDeviceInstallPill");
  if (devPill) {
    if (st.mounted && st.mode === "SANDBOX") {
      devPill.textContent = `⚡ Live Running · ${st.activity || "App"}`;
      devPill.className = "pill pill-green mono";
    } else if (st.mounted && st.mode === "COMPILED_LAYOUT") {
      devPill.textContent = "📦 Compiled 9:16 · Tap ⛶ for Full App";
      devPill.className = "pill pill-amber mono";
    } else if (st.mode === "ISOLATED_READY") {
      devPill.textContent = "🛡 Isolated Sandbox Ready (Tap ⛶)";
      devPill.className = "pill pill-blue mono";
    } else if (st.mode === "DEPTH_LIMIT") {
      devPill.textContent = "🔁 Live Preview Inside Preview";
      devPill.className = "pill pill-blue mono";
    } else if (st.error) {
      devPill.textContent = "⚠ Sandbox Error";
      devPill.className = "pill pill-red mono";
    }
  }
  const fsBtn = document.getElementById("btnLpFullscreen");
  if (fsBtn) {
    fsBtn.textContent = State.lpInlineFullscreen ? "🗕 Exit Full Screen" : "⛶ Full Screen";
  }
  if (st.mode === "LOADING") {
    const devPillEl = document.getElementById("lpDeviceInstallPill");
    if (devPillEl) {
      devPillEl.textContent = "⏳ Starting Sandbox...";
      devPillEl.className = "pill pill-blue mono";
    }
    return;
  }
  if (st.mode === "DEPTH_LIMIT") {
    const vp = document.getElementById("lpAppViewport");
    if (vp) {
      vp.innerHTML = `
        <div class="lp-node-container" style="padding:20px;text-align:center;justify-content:center;height:100%;gap:10px">
          <div class="lp-node-card" style="padding:16px">
            <div style="font-size:22px">🔁</div>
            <div style="font-weight:700;margin-top:4px">Running Inside Live Preview</div>
            <div class="muted" style="font-size:11.5px;margin-top:6px">You are interacting with the live self-previewed Studio. Nested preview-inside-preview is capped at 1 level to prevent infinite loops.</div>
          </div>
        </div>`;
    }
    return;
  }
  if (st.mode === "ISOLATED_READY") {
    const vp = document.getElementById("lpAppViewport");
    if (vp) {
      vp.innerHTML = `
        <div class="lp-node-container" style="padding:20px;text-align:center;justify-content:center;height:100%;gap:10px">
          <div class="lp-node-card" style="padding:16px">
            <div style="font-size:22px">🛡</div>
            <div style="font-weight:700;margin-top:4px">${esc(st.activity || "App")}</div>
            <div class="muted" style="font-size:11.5px;margin-top:6px">Runs safely inside an isolated Android sandbox process so GitForge Studio stays responsive.</div>
            <button type="button" class="lp-node-btn" style="margin-top:12px;width:100%" onclick="toggleInlineSandboxFullscreen()">⛶ Launch Isolated Full Screen</button>
          </div>
        </div>`;
    }
    return;
  }
  if (st.error) {
    logLivePreviewEvent("Sandbox: " + st.error);
    refreshLivePreviewLogcat();
  } else if (st.mounted && st.activity) {
    logLivePreviewEvent("Live Sandbox mounted: " + st.activity + " (9:16 inline)");
  }
};

function autoMountInlineSandboxIfReady(forceReload = false) {
  if (!hasInlineSandboxBridge()) return false;
  if (isStudioOverlayBlockingPreview()) {
    window.AndroidApkBuilder.hideInlineSandbox(false);
    return false;
  }
  const p = getActiveProject();
  const r = State.lpData;
  if (!p || !r || !r.has_built_apk) {
    hideInlineSandboxOverlay(true);
    return false;
  }
  // If user explicitly picked a pure HTML asset, render inside iframe instead
  if (String(State.lpSelectedScreen || "").startsWith("web:")) {
    hideInlineSandboxOverlay(false);
    return false;
  }

  requestAnimationFrame(() => {
    if (isStudioOverlayBlockingPreview()) return;
    const rect = computeInlineViewportRect();
    if (!rect || rect.width < 10 || rect.height < 10) return;
    const artId = r.latest_apk ? (r.latest_apk.id || "") : "";
    let targetEntry = "";
    if (String(State.lpSelectedScreen || "").startsWith("activity:")) {
      targetEntry = State.lpSelectedScreen;
    }
    window.AndroidApkBuilder.mountInlineSandbox(
      p.id, artId, targetEntry,
      rect.left, rect.top, rect.width, rect.height,
      rect.clipTop, rect.clipBottom, !!forceReload
    );
  });
  return true;
}

async function loadLivePreview(silent = false, forceRemount = false) {
  updateLivePreviewClock();
  applyLivePreviewFrameStyle();
  if (silent && State.lpFetchInFlight) return;
  const p = getActiveProject();
  if (!p) {
    resetLivePreviewStateOnProjectSwitch();
    document.getElementById("lpAppTitle").textContent = "Live Real App Preview";
    document.getElementById("lpPackageSubtitle").textContent = "Create or select a project to preview and run natively on this device.";
    document.getElementById("lpAppViewport").innerHTML = `<div class="muted" style="padding:28px;text-align:center">No project selected. Create or import an Android project first.</div>`;
    return;
  }

  const switchingProject = !!(State.lpData && State.lpData.project_id && State.lpData.project_id !== p.id);
  if (switchingProject) {
    resetLivePreviewStateOnProjectSwitch();
  }
  if (!silent && !State.lpData) {
    hideInlineSandboxOverlay(false);
    document.getElementById("lpAppTitle").textContent = p.name || "Loading Preview...";
    document.getElementById("lpAppViewport").innerHTML = `
      <div class="lp-node-container" style="padding:24px;text-align:center;justify-content:center;height:100%">
        <div class="muted mono" style="font-size:11.5px">⏳ Loading ${esc(p.name || "project")} preview...</div>
      </div>`;
  }

  const seq = ++State.lpLoadSeq;
  const reqProjId = p.id;
  State.lpFetchInFlight = true;
  let r = null;
  try {
    r = await api("GET", `/api/projects/${encodeURIComponent(reqProjId)}/preview`, undefined, 12000);
  } finally {
    if (seq === State.lpLoadSeq) State.lpFetchInFlight = false;
  }

  // Discard stale responses if user switched projects or navigated away mid-fetch
  if (seq !== State.lpLoadSeq || State.activeProjectId !== reqProjId || State.view !== "preview") {
    return;
  }
  if (!r || !r.ok) {
    if (!silent) toast((r && r.error) || "Could not load Live Preview");
    return;
  }

  const prevProjId = State.lpData ? State.lpData.project_id : "";
  const prevMtime = State.lpData ? State.lpData.latest_source_mtime : 0;
  const prevApkId = State.lpData && State.lpData.latest_apk ? (State.lpData.latest_apk.id + ":" + (State.lpData.latest_apk.file_mtime || 0)) : "";
  const newApkId = r.latest_apk ? (r.latest_apk.id + ":" + (r.latest_apk.file_mtime || 0)) : "";
  const projChanged = prevProjId !== reqProjId;
  const apkChanged = projChanged || prevApkId !== newApkId;
  const changed = forceRemount || !silent || !State.lpData || projChanged || prevMtime !== r.latest_source_mtime || apkChanged;

  State.lpData = r;
  renderLivePreviewChrome(r);
  if (changed) {
    renderLivePreviewScreenSelector(r);
    renderLivePreviewViewport(forceRemount || apkChanged);
  } else {
    syncInlineSandboxOverlayVisibility();
  }
  ensureLivePreviewAutoSync();
}

function renderLivePreviewChrome(r) {
  const inst = r.device_install || {};
  const isInstalled = !!inst.installed;
  const hasApk = !!r.has_built_apk;
  const needsRebuild = !!r.needs_rebuild;

  document.getElementById("lpAppTitle").textContent = r.app_label || r.project_name || "Android App";
  document.getElementById("lpPackageSubtitle").textContent = `${r.package_name || "—"} · ${(r.layouts || []).length} layout(s) · ${(r.web_entries || []).length} HTML asset(s)`;
  document.getElementById("lpDeviceModelLabel").textContent = r.device_model || "";

  const apkPill = document.getElementById("lpApkStatusPill");
  if (apkPill) {
    if (!hasApk) {
      apkPill.textContent = "APK Not Built";
      apkPill.className = "pill pill-muted mono";
    } else if (needsRebuild) {
      apkPill.textContent = "Source Changed · Rebuild";
      apkPill.className = "pill pill-amber mono";
    } else {
      apkPill.textContent = `APK Ready (${fmtBytes(r.latest_apk.file_size || 0)})`;
      apkPill.className = "pill pill-green mono";
    }
  }

  const devPill = document.getElementById("lpDeviceInstallPill");
  if (devPill) {
    if (hasApk) {
      devPill.textContent = "Zero-Install Sandbox Ready ⚡";
      devPill.className = "pill pill-green mono";
    } else if (isInstalled) {
      devPill.textContent = `Installed${inst.version_name ? (" v" + inst.version_name) : ""} ✓`;
      devPill.className = "pill pill-green mono";
    } else {
      devPill.textContent = "Build Once to Run Sandbox";
      devPill.className = "pill pill-blue mono";
    }
  }

  const fsBtn = document.getElementById("btnLpFullscreen");
  if (fsBtn) {
    fsBtn.disabled = !hasApk;
    fsBtn.textContent = State.lpInlineFullscreen ? "🗕 Exit Full Screen" : "⛶ Full Screen";
  }

  const primaryBtn = document.getElementById("btnLpInstallOrLaunch");
  if (primaryBtn) {
    if (isInstalled && !needsRebuild) {
      primaryBtn.textContent = "🚀 Open Installed";
    } else if (hasApk) {
      primaryBtn.textContent = "📲 Install APK";
    } else {
      primaryBtn.textContent = "📲 Install";
    }
  }

  if (r.sandbox_logs && r.sandbox_logs.trim()) {
    const pre = document.getElementById("lpRuntimeLogPre");
    if (pre && (!State.lpRuntimeEvents.length || pre.textContent.includes("Interact with the app"))) {
      pre.textContent = r.sandbox_logs;
      pre.scrollTop = pre.scrollHeight;
    }
  }

  const mf = r.manifest || {};
  const acts = mf.activities || [];
  const perms = mf.permissions || [];
  const metaBox = document.getElementById("lpManifestMeta");
  if (metaBox) {
    metaBox.innerHTML = `
      <div><strong>Package:</strong> <span class="mono">${esc(r.package_name || "—")}</span></div>
      <div class="mt-8"><strong>Launcher:</strong> <span class="mono">${esc(mf.launcher_activity || "MainActivity")}</span> (${acts.length} activity/activities)</div>
      <div class="mt-8"><strong>Permissions (${perms.length}):</strong> <span class="mono">${perms.length ? perms.slice(0, 6).map(x => esc(x.replace("android.permission.", ""))).join(", ") + (perms.length > 6 ? "…" : "") : "None"}</span></div>
      ${r.latest_apk ? `<div class="mt-8"><strong>Latest APK:</strong> <span class="mono">${esc(r.latest_apk.file_name || r.latest_apk.id)}</span></div>` : ""}`;
  }
}

function renderLivePreviewScreenSelector(r) {
  const sel = document.getElementById("lpScreenSelect");
  if (!sel) return;
  const opts = [];
  const mf = r.manifest || {};
  if (r.has_built_apk && (mf.activities || []).length) {
    for (const a of mf.activities) {
      const shortName = String(a.name || "").split(".").pop() || a.name;
      opts.push({ value: "activity:" + a.name, label: (a.launcher ? "⚡ " : "▶ ") + shortName + " (Live Sandbox)" });
    }
  }
  for (const w of (r.web_entries || [])) {
    opts.push({ value: "web:" + w.name, label: "🌐 " + w.name });
  }
  for (const l of (r.layouts || [])) {
    opts.push({ value: "layout:" + l.name, label: "📄 " + l.name });
  }
  if (!opts.length) {
    opts.push({ value: "", label: r.uses_compose ? "🎨 Jetpack Compose App" : "No screens detected" });
  }
  const hasCur = opts.some(o => o.value === State.lpSelectedScreen);
  if (!hasCur) {
    const mainLay = opts.find(o => o.value === "layout:activity_main.xml");
    const mainWeb = opts.find(o => o.value.startsWith("web:"));
    const mainAct = opts.find(o => o.value.startsWith("activity:"));
    State.lpSelectedScreen = (mainAct || mainWeb || mainLay || opts[0]).value;
  }
  sel.innerHTML = opts.map(o => `<option value="${esc(o.value)}" ${o.value === State.lpSelectedScreen ? "selected" : ""}>${esc(o.label)}</option>`).join("");
}

function renderLivePreviewViewport(forceRemount = false) {
  const vp = document.getElementById("lpAppViewport");
  if (!vp || !State.lpData) return;
  const key = State.lpSelectedScreen || "";
  const r = State.lpData;

  if (key.startsWith("web:")) {
    hideInlineSandboxOverlay(false);
    const name = key.slice(4);
    const entry = (r.web_entries || []).find(w => w.name === name);
    if (entry) {
      vp.innerHTML = `<iframe class="lp-webview-iframe" src="${esc(entry.url)}?t=${Date.now()}" sandbox="allow-scripts allow-same-origin allow-forms allow-modals"></iframe>`;
      return;
    }
  }

  // AUTOMATICALLY mount the real Zero-Install Live Sandbox directly inside this 9:16 viewport!
  if (r.has_built_apk && hasInlineSandboxBridge()) {
    vp.innerHTML = `
      <div class="lp-node-container" style="padding:22px;text-align:center;justify-content:center;height:100%">
        <div class="muted mono" style="font-size:11.5px">⚡ Loading live app in 9:16 sandbox...</div>
      </div>`;
    autoMountInlineSandboxIfReady(forceRemount);
    return;
  }

  hideInlineSandboxOverlay(true);

  if (key.startsWith("layout:")) {
    const name = key.slice(7);
    const lay = (r.layouts || []).find(l => l.name === name);
    if (lay && lay.tree) {
      const banner = `<div style="padding:8px 10px;background:rgba(251,191,36,0.12);border-bottom:1px solid var(--amber);display:flex;align-items:center;justify-content:space-between;gap:6px"><span style="font-size:11px">Pre-build 9:16 snapshot — build once to auto-run live</span><button type="button" class="btn btn-primary btn-xs" onclick="triggerLivePreviewBuildAndReload(true)">⚡ Build</button></div>`;
      vp.innerHTML = banner + renderAndroidViewNodeHtml(lay.tree, 0);
      return;
    }
  }

  if (r.uses_compose) {
    const screens = (r.compose_screens || []).slice(0, 8).map(c => `<span class="pill pill-blue mono" style="margin:2px">@Composable ${esc(c.name)}</span>`).join("");
    vp.innerHTML = `
      <div class="lp-node-container" style="padding:20px;text-align:center;gap:12px">
        <div class="lp-node-card" style="padding:16px">
          <div style="font-size:24px">🎨</div>
          <div style="font-weight:700;margin-top:4px">Jetpack Compose Android App</div>
          <div class="mt-8" style="display:flex;flex-wrap:wrap;justify-content:center">${screens}</div>
          <button type="button" class="lp-node-btn" style="margin-top:14px;width:100%" onclick="triggerLivePreviewBuildAndReload(true)">⚡ Build Once to Auto-Load Live App</button>
          <div class="muted" style="font-size:11px;margin-top:8px">After building, your Compose app automatically loads live inside this 9:16 frame without installing.</div>
        </div>
      </div>`;
    return;
  }

  vp.innerHTML = `<div class="muted" style="padding:28px;text-align:center">Build the project once — the live app will automatically load inside this 9:16 preview without installing.</div>`;
}

function toggleInlineSandboxFullscreen() {
  const p = getActiveProject();
  if (!p) return toast("Select a project first");
  if (!State.lpData || !State.lpData.has_built_apk) {
    return triggerLivePreviewBuildAndReload(true);
  }
  if (hasInlineSandboxBridge() && typeof window.AndroidApkBuilder.setInlineSandboxFullscreen === "function") {
    if (!State.lpInlineSandboxMounted && !State.lpInlineFullscreen) {
      autoMountInlineSandboxIfReady(false);
    }
    window.AndroidApkBuilder.setInlineSandboxFullscreen(!State.lpInlineFullscreen);
  } else {
    launchNativeLivePreviewOnDevice(false);
  }
}

function renderAndroidViewNodeHtml(node, depth) {
  if (!node) return "";
  const tag = String(node.tag || "View");
  const attrs = node.attrs || {};
  const text = node.resolved_text || "";
  const hint = node.resolved_hint || "";
  const bg = node.resolved_bg || "";
  const textColor = node.resolved_text_color || "";
  const children = node.children || [];
  const childHtml = children.map(c => renderAndroidViewNodeHtml(c, depth + 1)).join("");

  const inlineStyleParts = [];
  if (bg && (bg.startsWith("#") || bg === "transparent")) inlineStyleParts.push(`background:${bg}`);
  if (textColor && textColor.startsWith("#")) inlineStyleParts.push(`color:${textColor}`);
  const styleAttr = inlineStyleParts.length ? ` style="${esc(inlineStyleParts.join(";"))}"` : "";

  if (tag.includes("Toolbar")) {
    return `<div class="lp-node-toolbar"${styleAttr}>${esc(text || (State.lpData && State.lpData.app_label) || "App")}</div>`;
  }
  if (tag.includes("CardView")) {
    return `<div class="lp-node-card"${styleAttr}>${childHtml || esc(text)}</div>`;
  }
  if (tag.includes("LinearLayout") || tag.includes("ScrollView") || tag.includes("FrameLayout") || tag.includes("RelativeLayout") || tag.includes("ConstraintLayout") || tag.includes("CoordinatorLayout") || tag.includes("DrawerLayout")) {
    const isRow = String(attrs.orientation || "").toLowerCase() === "horizontal";
    return `<div class="lp-node-container ${isRow ? "lp-node-row" : ""}"${styleAttr}>${childHtml}</div>`;
  }
  if (tag.includes("WebView")) {
    const firstWeb = (State.lpData && State.lpData.web_entries && State.lpData.web_entries[0]) ? State.lpData.web_entries[0].url : "";
    const src = firstWeb || (String(attrs.tag || "").startsWith("http") ? attrs.tag : "about:blank");
    if (src === "about:blank") {
      return `<div class="lp-node-card"><div class="mono" style="font-size:11px;color:var(--accent)">WebView (${esc(node.id || "webview")})</div><div class="muted mt-8">Tap <strong>▶ Run Native on Device</strong> for live hardware WebView browsing.</div></div>`;
    }
    return `<iframe class="lp-webview-iframe" src="${esc(src)}" sandbox="allow-scripts allow-same-origin allow-forms"></iframe>`;
  }
  if (tag.includes("Switch") || tag.includes("CheckBox") || tag.includes("RadioButton")) {
    const inpType = tag.includes("RadioButton") ? "radio" : "checkbox";
    const lbl = text || node.id || tag;
    return `<label class="lp-node-toggle"${styleAttr}><input type="${inpType}" onchange="logLivePreviewEvent('Toggled ${esc(lbl)}: ' + this.checked)" /><span>${esc(lbl)}</span></label>`;
  }
  if (tag.includes("ProgressBar")) {
    const pct = Math.max(0, Math.min(100, Number(attrs.progress || 65)));
    return `<div class="lp-node-progress"><div style="width:${pct}%"></div></div>`;
  }
  if (tag.includes("EditText") || tag.includes("TextInput")) {
    const isPwd = String(attrs.inputType || "").toLowerCase().includes("password");
    return `<input class="lp-node-input" type="${isPwd ? "password" : "text"}" placeholder="${esc(hint || text || "Enter text...")}" onchange="logLivePreviewEvent('Input #${esc(node.id || "field")} updated')" />`;
  }
  if (tag.includes("Button")) {
    const lbl = text || node.id || "Button";
    return `<button type="button" class="lp-node-btn"${styleAttr} onclick="logLivePreviewEvent('Button clicked: ${esc(lbl)}'); toast('App: ${esc(lbl)}')">${esc(lbl)}</button>`;
  }
  if (tag.includes("TabLayout")) {
    const labels = (text || "Tab 1 | Tab 2 | Tab 3").split("|").map(s => s.trim()).filter(Boolean);
    return `<div class="lp-node-tabs">${labels.map((l, idx) => `<button type="button" class="lp-node-tab ${idx === 0 ? "active" : ""}" onclick="this.parentElement.querySelectorAll('.lp-node-tab').forEach(b=>b.classList.remove('active')); this.classList.add('active'); logLivePreviewEvent('Tab selected: ${esc(l)}')">${esc(l)}</button>`).join("")}</div>`;
  }
  if (tag.includes("ImageView")) {
    return `<div class="lp-node-card" style="text-align:center"><span class="muted">🖼 ImageView (${esc(node.id || "image")})</span></div>`;
  }
  if (tag.includes("TextView")) {
    return `<div class="lp-node-text"${styleAttr}>${esc(text || hint || "")}</div>`;
  }
  if (childHtml) {
    return `<div class="lp-node-container"${styleAttr}>${childHtml}</div>`;
  }
  return text ? `<div class="lp-node-text"${styleAttr}>${esc(text)}</div>` : "";
}

function launchNativeLivePreviewOnDevice(autoBuildIfMissing = true) {
  const p = getActiveProject();
  if (!p) return toast("Select a project first");
  if (autoBuildIfMissing && (!State.lpData || !State.lpData.has_built_apk)) {
    triggerLivePreviewBuildAndReload(true);
    return;
  }
  const artId = State.lpData && State.lpData.latest_apk ? (State.lpData.latest_apk.id || "") : "";
  let targetName = "";
  if (State.lpSelectedScreen.startsWith("activity:")) targetName = State.lpSelectedScreen;
  else if (State.lpSelectedScreen.startsWith("layout:")) targetName = State.lpSelectedScreen.slice(7);
  else if (State.lpSelectedScreen.startsWith("web:")) targetName = "assets/" + State.lpSelectedScreen.slice(4);

  logLivePreviewEvent("Launching Zero-Install Live Sandbox on physical device" + (targetName ? (" (" + targetName + ")") : "") + "...");
  if (window.AndroidApkBuilder && typeof window.AndroidApkBuilder.launchNativeLivePreview === "function") {
    window.AndroidApkBuilder.launchNativeLivePreview(p.id, artId, targetName);
  } else {
    toast("Zero-Install Live Sandbox requires running inside the Android APK app.");
  }
}

async function handleLivePreviewInstallOrLaunch(splitScreen = false) {
  const p = getActiveProject();
  if (!p || !State.lpData) return toast("Select a project first");
  const pkg = State.lpData.package_name || p.package_name;
  const inst = State.lpData.device_install || {};
  const latestApk = State.lpData.latest_apk;

  if (inst.installed && (splitScreen || !State.lpData.needs_rebuild)) {
    logLivePreviewEvent(`Launching installed app ${pkg}${splitScreen ? " (Split Screen)" : ""}...`);
    if (window.AndroidApkBuilder && typeof window.AndroidApkBuilder.launchInstalledApp === "function") {
      window.AndroidApkBuilder.launchInstalledApp(pkg, splitScreen);
    } else {
      toast("Launch installed app works on physical Android device.");
    }
    return;
  }

  if (latestApk && latestApk.id) {
    logLivePreviewEvent("Opening Android installer for " + (latestApk.file_name || latestApk.id) + "...");
    installNativeApk(latestApk.id, "apk");
    return;
  }

  await triggerLivePreviewBuildAndReload();
}

async function triggerLivePreviewBuildAndReload(autoLaunchSandbox = true) {
  const p = getActiveProject();
  if (!p) return toast("Select a project first");
  State.lpAutoLaunchSandboxAfterBuild = !!autoLaunchSandbox;
  logLivePreviewEvent("Compiling incremental Debug APK for Zero-Install Live Sandbox...");
  const r = await api("POST", "/api/builds", { project_id: p.id, build_type: "debug", output_format: "apk" });
  if (!r || !r.ok) {
    State.lpAutoLaunchSandboxAfterBuild = false;
    return toast((r && r.error) || "Could not start build");
  }
  State.activeBuildJobId = r.build_job_id;
  toast(autoLaunchSandbox
    ? "Building Debug APK — Zero-Install Live Sandbox will launch automatically when ready!"
    : "Building Debug APK — Live Preview will refresh automatically on completion.");
}

async function resetLivePreviewSandboxData() {
  const p = getActiveProject();
  if (!p) return toast("Select a project first");
  const pkg = (State.lpData && State.lpData.package_name) || p.package_name || "";
  const r = await api("POST", `/api/projects/${encodeURIComponent(p.id)}/preview/clear-sandbox`, { package_name: pkg });
  if (r && r.ok) {
    State.lpRuntimeEvents = [];
    const pre = document.getElementById("lpRuntimeLogPre");
    if (pre) pre.textContent = "Sandbox app data & logs cleared.";
    toast("Cleared isolated sandbox data for " + pkg);
  }
}

async function runAdbSilentInstallAndLaunch() {
  const p = getActiveProject();
  if (!p) return toast("Select a project first");
  const btn = document.getElementById("btnLpAdbHotInstall");
  const orig = btn.textContent;
  btn.disabled = true;
  btn.textContent = "⏳ ADB Installing...";
  try {
    const r = await api("POST", `/api/projects/${encodeURIComponent(p.id)}/preview/adb-install`, {});
    if (r && r.ok) {
      logLivePreviewEvent("ADB silent install & launch succeeded for " + (r.package_name || p.package_name));
      toast("Installed & launched via ADB!");
      await loadLivePreview(true);
    } else if (r && !r.adb_available && State.lpData && State.lpData.latest_apk) {
      logLivePreviewEvent("ADB not paired — opening Android native installer.");
      installNativeApk(State.lpData.latest_apk.id, "apk");
    } else {
      logLivePreviewEvent("ADB install: " + ((r && r.error) || "failed"));
      toast((r && r.error) || "ADB install failed");
    }
  } finally {
    btn.disabled = false;
    btn.textContent = orig;
  }
}

async function refreshLivePreviewLogcat() {
  const p = getActiveProject();
  if (!p) return;
  const pkg = (State.lpData && State.lpData.package_name) || p.package_name || "";
  const r = await api("GET", `/api/projects/${encodeURIComponent(p.id)}/preview/logcat?package=${encodeURIComponent(pkg)}`);
  if (r && r.ok) {
    const pre = document.getElementById("lpRuntimeLogPre");
    if (pre) {
      pre.textContent = r.logs || "No logs yet.";
      pre.scrollTop = pre.scrollHeight;
    }
  }
}

// ============================================================================
// 4. CODE EDITOR (ADVANCED IDE + TOP-RIGHT FOLDER DRAWER)
// ============================================================================
function setSidebarOpen(open) {
  State.sidebarOpen = !!open;
  if (State.sidebarOpen && State.ideDrawerOpen) {
    setIdeFilesDrawerOpen(false);
  }
  const sidebar = document.getElementById("sidebar");
  const backdrop = document.getElementById("sidebarBackdrop");
  const btn = document.getElementById("btnMenuToggle");
  if (sidebar) sidebar.classList.toggle("open", State.sidebarOpen);
  if (backdrop) backdrop.classList.toggle("open", State.sidebarOpen);
  if (btn) btn.setAttribute("aria-expanded", String(State.sidebarOpen));
  syncInlineSandboxOverlayVisibility();
}

function setIdeFilesDrawerOpen(open) {
  State.ideDrawerOpen = !!open;
  if (State.ideDrawerOpen && State.sidebarOpen) {
    setSidebarOpen(false);
  }
  const drawer = document.getElementById("ideFilesDrawer");
  const backdrop = document.getElementById("ideDrawerBackdrop");
  const btn = document.getElementById("btnIdeFilesDrawer");
  if (drawer) {
    drawer.classList.toggle("open", State.ideDrawerOpen);
    drawer.setAttribute("aria-hidden", String(!State.ideDrawerOpen));
  }
  if (backdrop) backdrop.classList.toggle("open", State.ideDrawerOpen);
  if (btn) btn.setAttribute("aria-expanded", String(State.ideDrawerOpen));
}

function buildIdeFolderTree(entries) {
  const root = { name: "", path: "", type: "dir", children: new Map() };
  const ensureDir = (dirPath) => {
    const parts = String(dirPath || "").split("/").filter(Boolean);
    let cur = root;
    let acc = "";
    for (const part of parts) {
      acc = acc ? (acc + "/" + part) : part;
      let next = cur.children.get(part);
      if (!next || next.type !== "dir") {
        next = { name: part, path: acc, type: "dir", children: new Map() };
        cur.children.set(part, next);
      }
      cur = next;
    }
    return cur;
  };

  for (const item of entries || []) {
    const cleanPath = String(item.path || "").replace(/^\/+|\/+$/g, "");
    if (!cleanPath) continue;
    if (item.type === "dir") {
      ensureDir(cleanPath);
    } else {
      const parts = cleanPath.split("/").filter(Boolean);
      const fileName = parts.pop();
      const parent = ensureDir(parts.join("/"));
      parent.children.set(fileName, {
        name: fileName,
        path: cleanPath,
        type: "file",
        size: item.size || 0
      });
    }
  }
  return root;
}

function expandAncestorFolders(filePath) {
  const parts = String(filePath || "").split("/").filter(Boolean);
  let acc = "";
  for (let i = 0; i < parts.length - 1; i++) {
    acc = acc ? (acc + "/" + parts[i]) : parts[i];
    State.ideExpandedDirs.add(acc);
  }
}

function ideFileIconAndTag(name) {
  const lower = String(name || "").toLowerCase();
  if (lower.endsWith(".kt") || lower.endsWith(".kts")) return { icon: "🟣", tag: "KT" };
  if (lower.endsWith(".java")) return { icon: "☕", tag: "JAVA" };
  if (lower.endsWith(".xml")) return { icon: "🧩", tag: "XML" };
  if (lower.endsWith(".gradle")) return { icon: "🐘", tag: "GRDL" };
  if (lower.endsWith(".json")) return { icon: "🧾", tag: "JSON" };
  if (lower.endsWith(".c") || lower.endsWith(".cpp") || lower.endsWith(".h")) return { icon: "⚙️", tag: "C++" };
  if (lower.endsWith(".sh")) return { icon: "💻", tag: "SH" };
  if (lower.endsWith(".md") || lower.endsWith(".txt")) return { icon: "📝", tag: "DOC" };
  if (lower.endsWith(".html") || lower.endsWith(".css") || lower.endsWith(".js")) return { icon: "🌐", tag: "WEB" };
  return { icon: "📄", tag: "" };
}

function collectAllFolderPaths(node, out) {
  for (const child of node.children.values()) {
    if (child.type === "dir") {
      out.push(child.path);
      collectAllFolderPaths(child, out);
    }
  }
}

function countTreeFiles(node) {
  let n = 0;
  for (const child of node.children.values()) {
    n += child.type === "dir" ? countTreeFiles(child) : 1;
  }
  return n;
}

function filterTreeNode(node, query) {
  if (!query) return node;
  if (node.type === "file") {
    return (node.path.toLowerCase().includes(query) || node.name.toLowerCase().includes(query)) ? node : null;
  }
  const matchedChildren = new Map();
  const folderMatches = node.path && (node.path.toLowerCase().includes(query) || node.name.toLowerCase().includes(query));
  for (const [k, child] of node.children.entries()) {
    if (folderMatches) {
      matchedChildren.set(k, child);
    } else {
      const sub = filterTreeNode(child, query);
      if (sub) matchedChildren.set(k, sub);
    }
  }
  if (matchedChildren.size === 0 && !folderMatches) return null;
  return { name: node.name, path: node.path, type: "dir", children: matchedChildren };
}

function renderFolderNodeHtml(node, forceExpand) {
  const children = Array.from(node.children.values()).sort((a, b) => {
    if (a.type !== b.type) return a.type === "dir" ? -1 : 1;
    return a.name.localeCompare(b.name);
  });

  return children.map(child => {
    if (child.type === "dir") {
      const expanded = forceExpand || State.ideExpandedDirs.has(child.path);
      const count = countTreeFiles(child);
      const encodedPath = encodeURIComponent(child.path);
      return `
        <div class="tree-folder-group">
          <div class="tree-row tree-folder-row" data-folder-path="${esc(encodedPath)}" onclick="toggleIdeFolder(decodeURIComponent(this.dataset.folderPath))">
            <span class="tree-chevron">${expanded ? "▾" : "▸"}</span>
            <span class="tree-icon">${expanded ? "📂" : "📁"}</span>
            <span class="tree-name">${esc(child.name)}</span>
            <span class="tree-count">${count}</span>
          </div>
          <div class="tree-children ${expanded ? "" : "collapsed"}">
            ${renderFolderNodeHtml(child, forceExpand)}
          </div>
        </div>`;
    }
    const active = child.path === State.activeFilePath;
    const meta = ideFileIconAndTag(child.name);
    const encodedPath = encodeURIComponent(child.path);
    return `
      <div class="tree-row tree-file-row ${active ? "active" : ""}" data-file-path="${esc(encodedPath)}" title="${esc(child.path)}" onclick="openIdeFile(decodeURIComponent(this.dataset.filePath), true)">
        <span class="tree-chevron"></span>
        <span class="tree-icon">${meta.icon}</span>
        <span class="tree-name">${esc(child.name)}</span>
        ${meta.tag ? `<span class="tree-ext-tag">${meta.tag}</span>` : ""}
      </div>`;
  }).join("");
}

function toggleIdeFolder(folderPath) {
  if (State.ideExpandedDirs.has(folderPath)) {
    State.ideExpandedDirs.delete(folderPath);
  } else {
    State.ideExpandedDirs.add(folderPath);
  }
  renderIdeFileTree();
}

function renderIdeFileTree() {
  const treeEl = document.getElementById("ideFileTree");
  if (!treeEl) return;
  const p = getActiveProject();
  const labelEl = document.getElementById("ideDrawerProjectLabel");
  const badgeEl = document.getElementById("ideFilesCountBadge");

  const fileEntries = (State.ideFiles || []).filter(f => f.type === "file");
  if (badgeEl) badgeEl.textContent = String(fileEntries.length);
  if (labelEl) {
    labelEl.textContent = p ? `${p.name} · ${fileEntries.length} files` : "No project selected";
  }

  if (!p) {
    treeEl.innerHTML = `<div class="muted" style="padding:12px">Select or create a project to browse files.</div>`;
    return;
  }
  if (!State.ideFiles || !State.ideFiles.length) {
    treeEl.innerHTML = `<div class="muted" style="padding:12px">No files found in this project.</div>`;
    return;
  }

  const rootNode = buildIdeFolderTree(State.ideFiles);
  const query = (State.ideTreeFilter || "").trim().toLowerCase();
  const filtered = query ? filterTreeNode(rootNode, query) : rootNode;
  if (!filtered || filtered.children.size === 0) {
    treeEl.innerHTML = `<div class="muted" style="padding:12px">No files or folders match "${esc(State.ideTreeFilter)}".</div>`;
    return;
  }
  treeEl.innerHTML = `<div class="ide-tree-inner">${renderFolderNodeHtml(filtered, !!query)}</div>`;
}

async function loadFileExplorer() {
  const p = getActiveProject();
  if (!p) {
    State.ideFiles = [];
    renderIdeFileTree();
    return;
  }
  const r = await api("GET", `/api/projects/${p.id}/files`);
  State.ideFiles = r.files || [];

  // Default expand top-level folders on initial project load so the structure is immediately clear
  if (State.ideExpandedDirs.size === 0) {
    const rootNode = buildIdeFolderTree(State.ideFiles);
    for (const child of rootNode.children.values()) {
      if (child.type === "dir") State.ideExpandedDirs.add(child.path);
    }
  }

  const hasCurrent = State.activeFilePath && State.ideFiles.some(f => f.type === "file" && f.path === State.activeFilePath);
  if (!hasCurrent) {
    State.activeFilePath = "";
    const first = State.ideFiles.find(f => f.type === "file" && (f.path.endsWith(".kt") || f.path.endsWith(".java") || f.path.endsWith("build.gradle")));
    if (first) {
      await openIdeFile(first.path, false);
      return;
    }
  } else {
    expandAncestorFolders(State.activeFilePath);
  }
  renderIdeFileTree();
}

let _ideMeasureCtx = null;
function measureMonoLineWidth(line, fontSize) {
  if (!_ideMeasureCtx) {
    const c = document.createElement("canvas");
    _ideMeasureCtx = c.getContext("2d");
  }
  const expanded = line.replace(/\t/g, "    ");
  if (_ideMeasureCtx) {
    _ideMeasureCtx.font = `${fontSize}px ui-monospace, SFMono-Regular, Menlo, Consolas, monospace`;
    return _ideMeasureCtx.measureText(expanded).width;
  }
  return expanded.length * fontSize * 0.62;
}

function applyIdeZoomStyle(fontSize, persist = true) {
  const clamped = Math.max(State.ideMinFontSize, Math.min(State.ideMaxFontSize, Number(fontSize) || State.ideBaseFontSize));
  const rounded = Math.round(clamped * 100) / 100;
  State.ideFontSize = rounded;
  const lineHeightPx = Math.round(rounded * 1.55 * 100) / 100;
  const vp = document.getElementById("ideCodeViewport");
  if (vp) {
    vp.style.setProperty("--ide-font-size", rounded + "px");
    vp.style.setProperty("--ide-line-height", lineHeightPx + "px");
  }
  const pct = Math.round((rounded / State.ideBaseFontSize) * 100);
  const badge = document.getElementById("btnIdeZoomReset");
  if (badge) badge.textContent = pct + "%";
  if (persist) {
    try { localStorage.setItem("apkbuilder_ide_font_size", String(rounded)); } catch (e) {}
  }
  syncIdeCanvasMetrics();
}

function syncIdeCanvasMetrics() {
  const vp = document.getElementById("ideCodeViewport");
  const ta = document.getElementById("ideTextarea");
  const ln = document.getElementById("ideLineNumbers");
  if (!vp || !ta || !ln) return;

  const text = ta.value || "";
  const lines = text.split("\n");
  const lineCount = Math.max(1, lines.length);
  const fontSize = State.ideFontSize || 13;
  const lineHeightPx = Math.round(fontSize * 1.55 * 100) / 100;

  // Measure the true widest line so code flows horizontally according to its own structure
  let maxCharsLine = "";
  for (let i = 0; i < lines.length; i++) {
    if (lines[i].length > maxCharsLine.length) maxCharsLine = lines[i];
  }
  const measuredW = measureMonoLineWidth(maxCharsLine, fontSize) * 1.04 + 160;
  const gutterW = ln.offsetWidth || 50;
  const minTextW = Math.max(260, (vp.clientWidth || 360) - gutterW);
  const finalW = Math.ceil(Math.max(minTextW, measuredW));

  const contentH = Math.ceil(lineCount * lineHeightPx) + 196;
  const finalH = Math.max(vp.clientHeight || 440, contentH);

  ta.style.width = finalW + "px";
  ta.style.height = finalH + "px";
  ln.style.minHeight = finalH + "px";
}

function initIdePinchAndScroll() {
  const vp = document.getElementById("ideCodeViewport");
  const canvas = document.getElementById("ideCodeCanvas");
  const badge = document.getElementById("btnIdeZoomReset");
  if (!vp || !canvas || vp._pinchBound) return;
  vp._pinchBound = true;

  let pinching = false;
  let startDist = 0;
  let startFontSize = State.ideFontSize;
  let startScrollLeft = 0;
  let startScrollTop = 0;
  let startMidX = 0;
  let startMidY = 0;
  let curMidX = 0;
  let curMidY = 0;
  let liveScale = 1;
  let rafId = 0;

  const touchDist = (t1, t2) => Math.hypot(t2.clientX - t1.clientX, t2.clientY - t1.clientY);
  const touchMid = (t1, t2, rect) => ({
    x: ((t1.clientX + t2.clientX) / 2) - rect.left,
    y: ((t1.clientY + t2.clientY) / 2) - rect.top
  });

  const renderPinchFrame = () => {
    rafId = 0;
    if (!pinching) return;
    const dx = curMidX - startMidX;
    const dy = curMidY - startMidY;
    canvas.style.transform = `translate3d(${dx}px, ${dy}px, 0) scale(${liveScale})`;
    if (badge) {
      const pct = Math.round(((startFontSize * liveScale) / State.ideBaseFontSize) * 100);
      badge.textContent = pct + "%";
    }
  };

  vp.addEventListener("touchstart", (e) => {
    if (e.touches.length === 2) {
      e.preventDefault();
      pinching = true;
      const rect = vp.getBoundingClientRect();
      startDist = Math.max(10, touchDist(e.touches[0], e.touches[1]));
      const mid = touchMid(e.touches[0], e.touches[1], rect);
      startMidX = mid.x;
      startMidY = mid.y;
      curMidX = mid.x;
      curMidY = mid.y;
      startFontSize = State.ideFontSize;
      startScrollLeft = vp.scrollLeft;
      startScrollTop = vp.scrollTop;
      liveScale = 1;
      const originX = startScrollLeft + startMidX;
      const originY = startScrollTop + startMidY;
      canvas.style.transformOrigin = `${originX}px ${originY}px`;
      vp.classList.add("pinching");
    }
  }, { passive: false });

  vp.addEventListener("touchmove", (e) => {
    if (!pinching || e.touches.length < 2) return;
    e.preventDefault();
    const rect = vp.getBoundingClientRect();
    const dist = Math.max(10, touchDist(e.touches[0], e.touches[1]));
    const mid = touchMid(e.touches[0], e.touches[1], rect);
    curMidX = mid.x;
    curMidY = mid.y;

    const rawScale = dist / startDist;
    const minScale = State.ideMinFontSize / startFontSize;
    const maxScale = State.ideMaxFontSize / startFontSize;
    liveScale = Math.max(minScale, Math.min(maxScale, rawScale));

    if (!rafId) rafId = requestAnimationFrame(renderPinchFrame);
  }, { passive: false });

  const finishPinch = () => {
    if (!pinching) return;
    pinching = false;
    if (rafId) { cancelAnimationFrame(rafId); rafId = 0; }
    const targetSize = Math.max(State.ideMinFontSize, Math.min(State.ideMaxFontSize, startFontSize * liveScale));
    const committedScale = targetSize / startFontSize;
    const focalContentX = startScrollLeft + startMidX;
    const focalContentY = startScrollTop + startMidY;

    canvas.style.transform = "";
    canvas.style.transformOrigin = "0 0";
    vp.classList.remove("pinching");

    applyIdeZoomStyle(targetSize, true);

    // Anchor scroll position so the exact code under the pinch midpoint stays put
    vp.scrollLeft = Math.max(0, Math.round(focalContentX * committedScale - curMidX));
    vp.scrollTop = Math.max(0, Math.round(focalContentY * committedScale - curMidY));
  };

  vp.addEventListener("touchend", (e) => {
    if (pinching && e.touches.length < 2) finishPinch();
  });
  vp.addEventListener("touchcancel", finishPinch);

  // Desktop / Trackpad Ctrl+Wheel smooth pinch-zoom
  vp.addEventListener("wheel", (e) => {
    if (!e.ctrlKey && !e.metaKey) return;
    e.preventDefault();
    const rect = vp.getBoundingClientRect();
    const mx = e.clientX - rect.left;
    const my = e.clientY - rect.top;
    const oldSize = State.ideFontSize;
    const factor = e.deltaY < 0 ? 1.1 : (1 / 1.1);
    const nextSize = Math.max(State.ideMinFontSize, Math.min(State.ideMaxFontSize, oldSize * factor));
    if (Math.abs(nextSize - oldSize) < 0.05) return;
    const ratio = nextSize / oldSize;
    const fx = vp.scrollLeft + mx;
    const fy = vp.scrollTop + my;
    applyIdeZoomStyle(nextSize, true);
    vp.scrollLeft = Math.max(0, Math.round(fx * ratio - mx));
    vp.scrollTop = Math.max(0, Math.round(fy * ratio - my));
  }, { passive: false });

  window.addEventListener("resize", () => {
    if (State.view === "editor") syncIdeCanvasMetrics();
  });
}

async function openIdeFile(path, closeDrawerAfter = false) {
  const p = getActiveProject();
  if (!p) return;
  const r = await api("GET", `/api/projects/${p.id}/file?path=${encodeURIComponent(path)}`);
  if (!r.ok) return toast(r.error || "Could not open file");
  State.activeFilePath = path;
  expandAncestorFolders(path);
  document.getElementById("ideActiveFile").textContent = path;
  const ext = path.includes(".") ? path.split(".").pop().toUpperCase() : "TEXT";
  document.getElementById("ideLangBadge").textContent = ext;
  const ta = document.getElementById("ideTextarea");
  ta.value = r.content || "";
  updateLineNumbers();
  renderIdeFileTree();
  const vp = document.getElementById("ideCodeViewport");
  if (vp) { vp.scrollTop = 0; vp.scrollLeft = 0; }
  if (closeDrawerAfter) setIdeFilesDrawerOpen(false);
}

function updateLineNumbers() {
  const ta = document.getElementById("ideTextarea");
  const lines = (ta.value.match(/\n/g) || []).length + 1;
  let out = "";
  for (let i = 1; i <= lines; i++) out += i + "\n";
  document.getElementById("ideLineNumbers").textContent = out;
  syncIdeCanvasMetrics();
}

async function saveIdeFile(silent = false) {
  const p = getActiveProject();
  if (!p || !State.activeFilePath) return;
  const content = document.getElementById("ideTextarea").value;
  const r = await api("POST", `/api/projects/${p.id}/file`, { path: State.activeFilePath, content });
  if (r.ok) {
    document.getElementById("ideSaveStatus").textContent = "Saved " + new Date().toLocaleTimeString();
    if (!silent) toast("Saved " + State.activeFilePath);
  }
}

// ============================================================================
// 5. BUILD CENTER & DEDICATED RESOURCE PREPARATION SCREEN
// ============================================================================
function renderBgBuildTopBanner(activeJob) {
  const banner = document.getElementById("bgBuildBanner");
  if (!banner) return;
  if (!activeJob) {
    banner.style.display = "none";
    return;
  }
  banner.style.display = "flex";
  document.getElementById("bgBuildBannerTitle").textContent =
    "Building " + (activeJob.project_name || "Project") + " — " + (activeJob.label || activeJob.state || "Running");
  document.getElementById("bgBuildBannerDetail").textContent =
    activeJob.detail || "Running in background (safe to switch apps or lock screen)";
  document.getElementById("bgBuildBannerPct").textContent = (activeJob.progress || 0) + "%";
}

async function applyActiveBackgroundBuilds(activeList, autoSwitchToBuild = false) {
  const list = Array.isArray(activeList) ? activeList : [];
  if (!list.length) {
    renderBgBuildTopBanner(null);
    // If we were tracking a build that finished while the app was backgrounded, sync its final state & full log
    if (State.activeBuildJobId) {
      const r = await api("GET", `/api/builds/${encodeURIComponent(State.activeBuildJobId)}`);
      if (r.ok && r.build) {
        const st = r.build.status || "";
        if (st === "SUCCESS" || st === "FAILED" || st === "CANCELLED") {
          renderBuildStateBanner(st, st === "SUCCESS" ? "Build Succeeded" : ("Build " + st),
            r.build.error_summary || ("Completed in background (" + st + ")"), st === "SUCCESS" ? 100 : 100);
          await viewBuildLogs(State.activeBuildJobId, false);
          await loadBuildHistory();
        }
      }
    }
    return false;
  }

  const active = list[0];
  State.activeBuildJobId = active.build_job_id;
  if (active.project_id && State.projects.some(p => p.id === active.project_id)) {
    State.activeProjectId = active.project_id;
    const sel = document.getElementById("globalProjectSelect");
    if (sel) sel.value = active.project_id;
  }
  renderBgBuildTopBanner(active);
  renderBuildStateBanner(active.state, active.label, active.detail, active.progress);
  await viewBuildLogs(active.build_job_id, false);
  if (autoSwitchToBuild && State.view !== "build") {
    UI.switchView("build");
  }
  return true;
}

async function syncActiveBackgroundBuild(autoSwitchToBuild = false) {
  try {
    const r = await api("GET", "/api/builds/active");
    if (!r.ok) return false;
    return await applyActiveBackgroundBuilds(r.active_builds || [], autoSwitchToBuild);
  } catch (e) {
    return false;
  }
}

function refreshBackgroundProtectionUi() {
  const bgStrip = document.getElementById("buildBgStrip");
  const stripText = document.getElementById("buildBgStripText");
  const buildBtn = document.getElementById("btnBuildAllowBg");
  const setStatus = document.getElementById("setBgBuildStatus");
  const setBtn = document.getElementById("btnSetAllowBg");

  if (!window.AndroidApkBuilder || typeof window.AndroidApkBuilder.getBackgroundBuildStatus !== "function") {
    if (bgStrip) bgStrip.style.display = "none";
    if (setBtn) setBtn.style.display = "none";
    return;
  }
  try {
    const st = JSON.parse(window.AndroidApkBuilder.getBackgroundBuildStatus() || "{}");
    const unrestricted = !!st.battery_unrestricted;
    const notifOk = st.notifications_enabled !== false;
    const lockTag = st.wake_lock_held ? " · WakeLock Active" : "";
    if (unrestricted && notifOk) {
      // Keep Build Center ultra-clean when background builds are already unrestricted
      if (bgStrip) bgStrip.style.display = "none";
      if (setStatus) setStatus.textContent = "✅ Unrestricted background battery enabled & notifications allowed" + lockTag + ".";
      if (setBtn) setBtn.textContent = "✅ Unrestricted Enabled";
    } else {
      if (bgStrip) bgStrip.style.display = "flex";
      if (stripText) stripText.textContent = "⚠️ Battery optimization may pause background builds.";
      if (buildBtn) buildBtn.style.display = "inline-flex";
      if (setStatus) setStatus.textContent = "⚠️ Battery optimization is restricting background CPU. Tap Allow Unrestricted.";
      if (setBtn) setBtn.textContent = "🔋 Allow Unrestricted";
    }
  } catch (e) {
  }
}

function requestUnrestrictedBackgroundBuilds() {
  if (window.AndroidApkBuilder && typeof window.AndroidApkBuilder.requestIgnoreBatteryOptimizations === "function") {
    window.AndroidApkBuilder.requestIgnoreBatteryOptimizations();
  } else {
    toast("Open Android Settings → Battery → Termux → Unrestricted");
  }
}

window.syncActiveBackgroundBuild = syncActiveBackgroundBuild;
window.refreshBackgroundProtectionUi = refreshBackgroundProtectionUi;

async function refreshTurboBuildStatusUi() {
  try {
    const r = await api("GET", "/api/builds/active");
    if (!r || !r.ok) return;
    const tc = r.turbo_config || {};
    const daemonOn = !!r.gradle_daemon_running;
    const chkDaemon = document.getElementById("chkTurboWarmDaemon");
    const chkHot = document.getElementById("chkTurboHotAssets");
    if (chkDaemon) chkDaemon.checked = tc.warm_daemon !== false;
    if (chkHot) chkHot.checked = tc.asset_hot_repackage !== false;
    const turboPill = document.getElementById("buildTurboPill");
    if (turboPill) {
      const hotTag = tc.asset_hot_repackage !== false ? " · 1s Hot Assets" : "";
      turboPill.textContent = tc.warm_daemon !== false ? `⚡ Turbo Gradle${hotTag}` : `Gradle Safe Mode${hotTag}`;
      turboPill.className = "pill mono " + (tc.warm_daemon !== false ? "pill-green" : "pill-blue");
    }
    const daemonPill = document.getElementById("buildDaemonPill");
    if (daemonPill) {
      daemonPill.textContent = daemonOn ? "🔥 Daemon Warm" : "Daemon Idle";
      daemonPill.className = "pill mono " + (daemonOn ? "pill-green" : "pill-muted");
    }
  } catch (ignored) {
  }
}

async function saveQuickTurboToggles() {
  const warmDaemon = !!(document.getElementById("chkTurboWarmDaemon") && document.getElementById("chkTurboWarmDaemon").checked);
  const hotAssets = !!(document.getElementById("chkTurboHotAssets") && document.getElementById("chkTurboHotAssets").checked);
  const r = await api("POST", "/api/settings", {
    turbo_warm_daemon: warmDaemon,
    turbo_parallel: true,
    turbo_config_cache: warmDaemon,
    turbo_debug_device_filter: true,
    turbo_asset_hot_repackage: hotAssets
  });
  if (r && r.ok) {
    toast(warmDaemon ? "Turbo Incremental Gradle enabled" : "Low-RAM --no-daemon mode enabled");
    refreshTurboBuildStatusUi();
  }
}

async function stopWarmGradleDaemon() {
  const p = getActiveProject();
  toast("Stopping warm Gradle daemon(s)...");
  const r = await api("POST", "/api/builds/stop-daemon", { project_id: p ? p.id : "" });
  toast(r && r.ok ? (r.message || "Gradle daemon stopped") : ((r && r.error) || "Could not stop daemon"));
  refreshTurboBuildStatusUi();
}

async function loadBuildCenter() {
  const p = getActiveProject();
  const lbl = document.getElementById("buildProjectLabel");
  if (lbl) lbl.textContent = p ? (p.name + " · " + p.package_name) : "No project selected";
  refreshBackgroundProtectionUi();
  refreshTurboBuildStatusUi();
  await loadBuildHistory();
  const hasRunning = await syncActiveBackgroundBuild(false);
  if (p && !hasRunning) await analyzeRequirementsOnly();
}

async function analyzeRequirementsOnly() {
  const p = getActiveProject();
  if (!p) return toast("Select a project first");
  const buildType = document.getElementById("buildTypeSelect").value;
  const outputFormat = document.getElementById("buildFormatSelect").value;
  const r = await api("POST", `/api/projects/${p.id}/analyze`, { build_type: buildType, output_format: outputFormat });
  if (!r.ok || !r.manifest) return toast(r.error || "Requirement analysis failed");
  renderManifestPreparation(r.manifest);
}

function setBuildPrepCollapsed(collapsed, fromUser = false) {
  State.prepCollapsed = !!collapsed;
  if (fromUser) State.prepUserPinned = true;
  const card = document.getElementById("buildPrepCard");
  const hdr = document.getElementById("buildPrepHeader");
  if (!card) return;
  card.classList.toggle("collapsed", State.prepCollapsed);
  if (hdr) hdr.setAttribute("aria-expanded", String(!State.prepCollapsed));
}

function updateBuildLogMeta(fullText) {
  const text = String(fullText || "");
  const lines = text ? text.split(/\r?\n/).filter(Boolean).length : 0;
  const cntEl = document.getElementById("buildLogLineCount");
  if (cntEl) cntEl.textContent = lines.toLocaleString() + " lines";
}

function extractWhatWentWrongClient(fullText) {
  const raw = String(fullText || "");
  if (!raw.trim()) return "";
  const lines = raw.split(/\r?\n/);
  let failStart = -1;
  for (let i = 0; i < lines.length; i++) {
    const stripped = lines[i].replace(/^\[[A-Z0-9:_-]+\]\s*/, "");
    if (stripped.startsWith("FAILURE: Build failed with an exception")
        || stripped.startsWith("* What went wrong:")
        || stripped.startsWith("* Where:")) {
      failStart = i;
      break;
    }
  }
  const out = [];
  const scanEnd = failStart >= 0 ? failStart : lines.length;
  for (let i = 0; i < scanEnd; i++) {
    const ln = lines[i];
    const stripped = ln.replace(/^\[[A-Z0-9:_-]+\]\s*/, "");
    const low = stripped.toLowerCase();
    const isFailedTask = stripped.startsWith("> Task ") && stripped.endsWith("FAILED");
    const isCompilerErr = stripped.startsWith("e: ")
      || /^\/.+\.(java|kt|c|cpp|h|hpp|xml):\d+.*(error:|ERROR:|fatal error:)/.test(stripped)
      || low.includes("cannot link executable")
      || low.includes("syntax error:")
      || stripped.startsWith("ERROR:")
      || ln.startsWith("[ERROR]")
      || ln.startsWith("[COMPAT:ERROR]");
    if (isFailedTask || isCompilerErr) {
      out.push(ln);
      if (isCompilerErr && !isFailedTask) {
        for (let k = 1; k <= 3 && (i + k) < scanEnd; k++) {
          const nextLn = lines[i + k];
          const nextStripped = nextLn.replace(/^\[[A-Z0-9:_-]+\]\s*/, "");
          if (!nextStripped.trim() || nextStripped.startsWith("> Task ") || nextStripped.startsWith("FAILURE:")) break;
          if (nextStripped.includes("^") || nextStripped.startsWith("  ") || nextStripped.startsWith("\t")
              || nextStripped.startsWith("symbol:") || nextStripped.startsWith("location:")) {
            out.push(nextLn);
            i++;
          } else break;
        }
      }
    }
  }
  if (failStart >= 0) {
    if (out.length) out.push("");
    for (let i = failStart; i < lines.length; i++) out.push(lines[i]);
  } else if (!out.length) {
    for (const ln of lines) {
      if (ln.startsWith("[ERROR]") || ln.includes("BUILD FAILED") || ln.includes("Exception:")) out.push(ln);
    }
  }
  return out.join("\n").trim();
}

function updateWhatWentWrongPanel(reportText) {
  const clean = String(reportText || "").trim();
  State.latestWhatWentWrong = clean;
  const box = document.getElementById("whatWentWrongBox");
  const pre = document.getElementById("whatWentWrongPre");
  const sub = document.getElementById("wwwSubtitle");
  if (!box || !pre) return;
  const retryGradleBtn = document.getElementById("btnRetryWithGradle");
  if (clean) {
    box.style.display = "block";
    pre.textContent = clean;
    const errLines = clean.split(/\r?\n/).length;
    if (sub) sub.textContent = errLines + " lines";
    if (retryGradleBtn) {
      retryGradleBtn.style.display = State.lastBuildUsedScript ? "inline-flex" : "none";
    }
  } else {
    box.style.display = "none";
    pre.textContent = "";
    if (retryGradleBtn) retryGradleBtn.style.display = "none";
  }
}

function appendBuildLogLine(line) {
  const pre = document.getElementById("buildLogsPre");
  if (!pre) return;
  if (pre.textContent === "No build logs yet." || pre.textContent === "Waiting for real build worker events...") pre.textContent = "";
  const atBottom = (pre.scrollHeight - pre.scrollTop - pre.clientHeight) < 48;
  pre.textContent += line + "\n";
  if (atBottom) pre.scrollTop = pre.scrollHeight;
  updateBuildLogMeta(pre.textContent);

  const low = line.toLowerCase();
  if (line.startsWith("[ERROR]") || line.includes("FAILURE:") || line.includes("* What went wrong:")
      || line.includes("FAILED") || low.includes("error:") || low.includes("cannot link executable")) {
    const extracted = extractWhatWentWrongClient(pre.textContent);
    if (extracted) updateWhatWentWrongPanel(extracted);
  }
}

function getSelectedBuildScriptObj() {
  const sum = State.buildScriptsSummary;
  if (!sum || !Array.isArray(sum.scripts) || !sum.scripts.length) return null;
  const sel = document.getElementById("buildScriptSelect");
  const curPath = (sel && sel.value) || sum.selected_script || sum.recommended_script || "";
  return sum.scripts.find(s => s.path === curPath) || sum.scripts[0];
}

function renderBuildScriptBanner(summary) {
  State.buildScriptsSummary = summary || null;
  const banner = document.getElementById("buildScriptBanner");
  if (!banner) return;
  const scripts = (summary && summary.scripts) || [];
  const ciHints = (summary && summary.ci_hints) || [];
  if (!scripts.length && !ciHints.length) {
    banner.style.display = "none";
    return;
  }
  banner.style.display = "block";

  const sel = document.getElementById("buildScriptSelect");
  const modeSel = document.getElementById("buildExecModeSelect");
  const argsInp = document.getElementById("buildScriptArgsInput");

  if (sel) {
    const preferred = (summary && (summary.selected_script || summary.recommended_script)) || "";
    sel.innerHTML = scripts.length
      ? scripts.map(s => `<option value="${esc(s.path)}" ${s.path === preferred ? "selected" : ""}>${esc(s.path)}${s.trusted ? " ✓" : ""}</option>`).join("")
      : `<option value="">CI Workflow Hint Only</option>`;
  }
  const active = getSelectedBuildScriptObj();
  if (modeSel) {
    const effMode = (summary && summary.effective_mode) || "gradle";
    modeSel.value = active && active.trusted ? effMode : "gradle";
  }
  if (argsInp) {
    const savedArgs = (summary && summary.script_args) || "";
    argsInp.value = savedArgs || (active && active.suggested_args) || "";
  }
  updateSelectedBuildScriptDetails();
}

function updateSelectedBuildScriptDetails() {
  const active = getSelectedBuildScriptObj();
  const titleEl = document.getElementById("buildScriptTitle");
  const rolePill = document.getElementById("buildScriptRolePill");
  const trustPill = document.getElementById("buildScriptTrustPill");
  const trustBtn = document.getElementById("btnTrustBuildScript");
  const revokeBtn = document.getElementById("btnRevokeBuildScript");
  const inspectBtn = document.getElementById("btnInspectBuildScript");
  const detailsEl = document.getElementById("buildScriptDetails");
  const ciHints = (State.buildScriptsSummary && State.buildScriptsSummary.ci_hints) || [];

  if (!active) {
    if (titleEl) titleEl.textContent = "💡 CI Workflow Hints";
    if (rolePill) rolePill.textContent = "READ-ONLY";
    if (trustPill) { trustPill.textContent = "Gradle"; trustPill.className = "pill pill-muted mono"; }
    if (trustBtn) trustBtn.style.display = "none";
    if (revokeBtn) revokeBtn.style.display = "none";
    if (inspectBtn) inspectBtn.style.display = "none";
    if (detailsEl) {
      detailsEl.innerHTML = ciHints.map(h =>
        `<div><strong>${esc(h.file)}:</strong> <span class="mono">${(h.commands || []).map(c => esc(c)).join(" ; ")}</span></div>`).join("");
    }
    return;
  }

  if (titleEl) titleEl.textContent = `📜 ${active.path}`;
  if (rolePill) {
    const roleLabel = active.role === "FULL_BUILD" ? "Full Build Script"
      : (active.role === "PRE_BUILD_HOOK" ? "Pre-Build Hook" : "Task Runner");
    rolePill.textContent = roleLabel;
  }
  if (trustPill) {
    if (active.trusted) {
      trustPill.textContent = `Trusted (${active.short_sha256}) ✓`;
      trustPill.className = "pill pill-green mono";
    } else if (active.hash_changed) {
      trustPill.textContent = "Modified — Re-approve";
      trustPill.className = "pill pill-red mono";
    } else {
      trustPill.textContent = "Unverified";
      trustPill.className = "pill pill-amber mono";
    }
  }
  if (trustBtn) {
    trustBtn.style.display = "inline-flex";
    trustBtn.textContent = active.trusted ? "💾 Save Mode" : (active.hash_changed ? "✅ Re-Approve" : "✅ Trust & Use");
  }
  if (revokeBtn) revokeBtn.style.display = active.trusted ? "inline-flex" : "none";
  if (inspectBtn) inspectBtn.style.display = "inline-flex";

  const lines = [];
  const caps = active.capabilities || [];
  if (caps.length) {
    lines.push(`<div><strong>Detected:</strong> ${caps.map(c => `<span class="pill pill-muted" style="margin-right:4px">${esc(c)}</span>`).join("")}</div>`);
  }
  const missing = active.missing_tools || [];
  if (missing.length) {
    lines.push(`<div class="build-script-warn">⚠ Missing Termux CLI tools: <span class="mono">${missing.map(m => esc(m)).join(", ")}</span></div>`);
  }
  for (const w of (active.warnings || [])) {
    lines.push(`<div class="build-script-warn">⚠ ${esc(w)}</div>`);
  }
  if (ciHints.length) {
    lines.push(`<div><strong>CI Hint (${esc(ciHints[0].file)}):</strong> <span class="mono">${(ciHints[0].commands || []).slice(0, 2).map(c => esc(c)).join(" ; ")}</span></div>`);
  }
  if (detailsEl) detailsEl.innerHTML = lines.join("");
}

async function trustAndUseSelectedBuildScript() {
  const p = getActiveProject();
  const active = getSelectedBuildScriptObj();
  if (!p || !active) return toast("No build script selected");
  const modeSel = document.getElementById("buildExecModeSelect");
  const argsInp = document.getElementById("buildScriptArgsInput");
  let chosenMode = modeSel ? modeSel.value : "script";
  if (chosenMode === "gradle" && !active.trusted) {
    chosenMode = active.role === "PRE_BUILD_HOOK" ? "prebuild_gradle" : "script";
    if (modeSel) modeSel.value = chosenMode;
  }
  const r = await api("POST", `/api/projects/${encodeURIComponent(p.id)}/build-scripts/trust`, {
    script_path: active.path,
    mode: chosenMode,
    script_args: argsInp ? argsInp.value.trim() : "",
    approve: true
  });
  if (r && r.ok) {
    renderBuildScriptBanner(r);
    toast(`Trusted ${active.path} (${chosenMode})`);
  } else {
    toast((r && r.error) || "Could not approve build script");
  }
}

async function revokeSelectedBuildScriptTrust() {
  const p = getActiveProject();
  const active = getSelectedBuildScriptObj();
  if (!p || !active) return;
  const r = await api("POST", `/api/projects/${encodeURIComponent(p.id)}/build-scripts/revoke`, {
    script_path: active.path
  });
  if (r && r.ok) {
    renderBuildScriptBanner(r);
    toast(`Revoked trust for ${active.path} (switched to Standard Gradle)`);
  }
}

function renderManifestPreparation(mf) {
  if (mf && mf.build_scripts) {
    renderBuildScriptBanner(mf.build_scripts);
  }
  const missing = (mf.missing_resources || []).length;
  const cached = (mf.cached_resources || []).length;
  const total = cached + missing;
  updateGlobalResourceBar(State.cacheStats, missing);
  const sumEl = document.getElementById("prepSummaryCounts");
  if (sumEl) sumEl.textContent = missing > 0 ? `${cached}/${total} cached` : `${total}/${total} cached`;

  const badge = document.getElementById("prepReadinessBadge");
  if (mf.ready_to_build) {
    badge.className = "pill pill-green";
    badge.textContent = "Ready";
  } else {
    badge.className = "pill pill-amber";
    badge.textContent = missing + " missing";
  }

  const compatEl = document.getElementById("prepCompatIssues");
  const issues = mf.compatibility_issues || [];
  compatEl.innerHTML = issues.map(i => `
    <div class="list-row">
      <span><strong>${esc(i.code)}</strong> · ${esc(i.message)}</span>
      <span class="pill ${i.severity === "ERROR" ? "pill-red" : (i.severity === "WARNING" ? "pill-amber" : "pill-blue")}">${esc(i.severity)}</span>
    </div>`).join("");

  const list = document.getElementById("prepItemsList");
  const items = mf.required_resources || [];
  list.innerHTML = items.map(it => {
    const cls = it.classification || "MISSING";
    const reused = cls === "EXACT_MATCH" || cls === "COMPATIBLE_REUSE";
    const label = reused ? "Cached" : (cls === "CORRUPTED" ? "Corrupted" : "Missing");
    const pillCls = reused ? "pill-green" : (cls === "CORRUPTED" ? "pill-red" : "pill-amber");
    return `
      <div class="prep-row">
        <div>
          <strong>${esc(it.resource_name)}</strong>
          <div class="muted">${esc(it.resource_type)} · v${esc(it.required_version)}</div>
        </div>
        <span class="pill ${pillCls}">${label}</span>
      </div>`;
  }).join("");
}

function renderLivePrepRows() {
  const rows = Object.values(State.activePrepRows);
  if (!rows.length) return;
  let readyCnt = 0;
  for (const r of rows) {
    const st = r.status || "WAITING";
    if (st === "CACHED_REUSED" || st === "INSTALLED") readyCnt++;
  }
  const sumEl = document.getElementById("prepSummaryCounts");
  if (sumEl) sumEl.textContent = `${readyCnt}/${rows.length} ready`;

  const list = document.getElementById("prepItemsList");
  list.innerHTML = rows.map(r => {
    const st = r.status || "WAITING";
    const pillCls = (st === "CACHED_REUSED" || st === "INSTALLED") ? "pill-green"
      : (st.includes("FAIL") || st.includes("CORRUPT") ? "pill-red" : "pill-amber");
    const shortSt = st === "CACHED_REUSED" ? "Cached" : (st === "INSTALLED" ? "Installed" : st);
    return `
      <div class="prep-row">
        <div>
          <strong>${esc(r.resource_name)}</strong>
          <div class="muted">${esc(r.resource_type)} · v${esc(r.version)}</div>
        </div>
        <span class="pill ${pillCls}">${esc(shortSt)}</span>
      </div>`;
  }).join("");
}

function renderBuildStateBanner(state, label, detail, progress) {
  document.getElementById("buildStateLabel").textContent = label || state;
  document.getElementById("buildStateDetail").textContent = detail || "";
  const pill = document.getElementById("buildStatePill");
  pill.textContent = state;
  pill.className = "pill " + statusPillClass(state);
  document.getElementById("buildProgressBar").style.width = (progress || 0) + "%";

  const running = !["CREATED", "SUCCESS", "FAILED", "CANCELLED"].includes(state);
  document.getElementById("btnCancelBuild").style.display = running ? "inline-flex" : "none";

  const readyBadge = document.getElementById("prepReadinessBadge");
  if (state === "READY_TO_BUILD" || state === "QUEUED" || state === "COMPILING" || state === "PACKAGING" || state === "SIGNING" || state === "VERIFYING_ARTIFACT" || state === "SUCCESS") {
    readyBadge.className = "pill pill-green";
    readyBadge.textContent = "Ready";
    if (!State.prepUserPinned) setBuildPrepCollapsed(true, false);
  } else if (state === "FAILED") {
    readyBadge.className = "pill pill-red";
    readyBadge.textContent = "Failed";
  }
}

async function startBuild(forceStandardGradle = false) {
  const p = getActiveProject();
  if (!p) return toast("Create or select a project first");
  State.activePrepRows = {};
  document.getElementById("buildLogsPre").textContent = "";
  updateBuildLogMeta("");
  updateWhatWentWrongPanel("");
  const buildType = document.getElementById("buildTypeSelect").value;
  const outputFormat = document.getElementById("buildFormatSelect").value;

  const modeSel = document.getElementById("buildExecModeSelect");
  const scriptSel = document.getElementById("buildScriptSelect");
  const argsInp = document.getElementById("buildScriptArgsInput");
  const activeScript = getSelectedBuildScriptObj();

  let buildMode = forceStandardGradle ? "gradle" : ((modeSel && modeSel.value) || "gradle");
  const scriptPath = (scriptSel && scriptSel.value) || "";
  const scriptArgs = (argsInp && argsInp.value.trim()) || "";

  if (!forceStandardGradle && buildMode !== "gradle") {
    if (!activeScript || !activeScript.trusted) {
      toast("Approve & trust the build script first (or switch to Standard Gradle)");
      return;
    }
  }
  State.lastBuildUsedScript = buildMode !== "gradle";

  const payload = {
    project_id: p.id,
    build_type: buildType,
    output_format: outputFormat,
    build_mode: buildMode,
    script_path: buildMode !== "gradle" ? scriptPath : "",
    script_args: buildMode !== "gradle" ? scriptArgs : ""
  };
  const r = await api("POST", "/api/builds", payload);
  if (!r.ok) return toast(r.error || "Could not start build");
  State.activeBuildJobId = r.build_job_id;
  UI.switchView("build");
  renderBuildStateBanner("CREATED", "Build Started", buildMode !== "gradle" ? ("Preparing script: " + scriptPath) : "Analyzing project requirements...", 5);
  toast("Build job started: " + r.build_job_id);
}

function setBuildHistoryCollapsed(collapsed) {
  State.historyCollapsed = !!collapsed;
  const card = document.getElementById("buildHistoryCard");
  const hdr = document.getElementById("buildHistoryHeader");
  if (card) card.classList.toggle("collapsed", State.historyCollapsed);
  if (hdr) hdr.setAttribute("aria-expanded", String(!State.historyCollapsed));
  renderBuildHistory();
}

function toggleHistoryArtifactDetails(buildJobId) {
  if (State.expandedHistoryDetailIds.has(buildJobId)) {
    State.expandedHistoryDetailIds.delete(buildJobId);
  } else {
    State.expandedHistoryDetailIds.add(buildJobId);
  }
  renderBuildHistory();
}

function renderBuildHistory() {
  const list = State.buildHistoryItems || [];
  const total = list.length;
  const visible = State.historyCollapsed ? list.slice(0, 1) : list;

  const cntEl = document.getElementById("buildHistoryCount");
  if (cntEl) {
    if (total === 0) cntEl.textContent = "0";
    else if (State.historyCollapsed && total > 1) cntEl.textContent = `1 of ${total}`;
    else cntEl.textContent = String(total);
  }

  document.getElementById("buildHistoryList").innerHTML = visible.length ? visible.map(b => {
    const art = (State.artifactsByBuildJobId || {})[b.id] || null;
    const m = art && art.metadata ? art.metadata : {};
    const storagePath = art ? (art.storage_location || "") : "";
    const fileName = art
      ? (m.file_name || (storagePath ? storagePath.split("/").pop() : "") || (m.app_name ? (m.app_name + "." + (art.artifact_type || "apk")) : art.id))
      : "";
    const artType = art ? (art.artifact_type || b.output_format || "apk") : (b.output_format || "apk");
    const isApk = String(artType).toLowerCase() === "apk";
    const builtAt = art ? (m.build_timestamp || fmtTime(m.build_timestamp_ms || art.created_at)) : fmtTime(b.started_at);
    const detailsOpen = art && State.expandedHistoryDetailIds.has(b.id);
    const perms = (m.requested_permissions || []).join(", ") || "None";

    return `
      <div class="build-history-item ${detailsOpen ? "details-open" : ""}">
        <div class="build-history-head">
          <div class="build-history-info">
            <div class="build-history-title ${art ? "mono" : ""}">
              ${art ? esc(fileName) : `${esc(b.build_type.toUpperCase())} ${esc(b.output_format.toUpperCase())} · <span class="mono">${esc(b.id)}</span>`}
            </div>
            <div class="muted build-history-meta">
              ${esc(builtAt)}${art ? ` · ${fmtBytes(art.file_size)}` : ""} · ${b.cache_hit_count} cached${b.offline_mode ? " · Offline" : ""}
            </div>
            ${b.error_summary ? `<div class="muted build-history-meta" style="color:var(--red)">${esc(b.error_summary)}</div>` : ""}
          </div>
          <span class="pill ${statusPillClass(b.status)}">${esc(b.status)}</span>
        </div>

        <div class="build-history-actions">
          ${art ? `
            <button type="button" class="btn btn-secondary btn-xs" data-art-id="${esc(art.id)}" data-art-type="${esc(artType)}" onclick="installNativeApk(this.dataset.artId, this.dataset.artType)" title="${isApk ? "Install APK on Android" : "AAB bundle — tap to download"}">📲 Install</button>
            <a class="btn btn-primary btn-xs" href="/api/artifacts/${esc(art.id)}/download">⬇ Download</a>
            <button type="button" class="btn btn-ghost btn-xs" data-art-id="${esc(art.id)}" data-art-name="${esc(fileName)}" onclick="renameExportArtifact(this.dataset.artId, this.dataset.artName)">✏️ Rename</button>
            <button type="button" class="btn btn-danger btn-xs" data-art-id="${esc(art.id)}" data-art-name="${esc(fileName)}" data-build-id="${esc(b.id)}" onclick="deleteExportArtifact(this.dataset.artId, this.dataset.artName, this.dataset.buildId)">🗑 Delete</button>
            <button type="button" class="btn btn-ghost btn-xs ${detailsOpen ? "active-toggle" : ""}" onclick="toggleHistoryArtifactDetails('${esc(b.id)}')">${detailsOpen ? "Hide Info" : "Info"}</button>
          ` : ""}
          <button type="button" class="btn btn-ghost btn-xs" onclick="viewBuildLogs('${esc(b.id)}', true)">Logs</button>
          ${b.status === "FAILED" ? `<button type="button" class="btn btn-danger btn-xs" onclick="copyBuildFailureById('${esc(b.id)}', this)">📋 Copy Error</button>` : ""}
        </div>

        ${art ? `
          <div class="history-art-details">
            <div class="export-detail-grid">
              <div class="export-detail-kv">
                <span class="export-detail-k">App Name</span>
                <span class="export-detail-v">${esc(m.app_name || "—")}</span>
              </div>
              <div class="export-detail-kv">
                <span class="export-detail-k">Package</span>
                <span class="export-detail-v mono">${esc(m.package_name || "—")}</span>
              </div>
              <div class="export-detail-kv">
                <span class="export-detail-k">Version &amp; SDK</span>
                <span class="export-detail-v mono">v${esc(m.version_name || "1.0")} (${m.version_code || 1}) · Min ${m.min_sdk || "—"} / Target ${m.target_sdk || "—"}</span>
              </div>
              <div class="export-detail-kv">
                <span class="export-detail-k">Build Job</span>
                <span class="export-detail-v mono">${esc(b.id)}</span>
              </div>
              <div class="export-detail-kv">
                <span class="export-detail-k">SHA-256</span>
                <span class="export-detail-v mono">${esc(art.sha256 || "—")}</span>
              </div>
              <div class="export-detail-kv">
                <span class="export-detail-k">Signing Certificate</span>
                <span class="export-detail-v mono">${esc(m.signing_certificate_sha256 || "Debug / Unsigned")}</span>
              </div>
              <div class="export-detail-kv">
                <span class="export-detail-k">Permissions</span>
                <span class="export-detail-v">${esc(perms)}</span>
              </div>
              <div class="export-detail-kv">
                <span class="export-detail-k">Storage Path</span>
                <span class="export-detail-v mono">${esc(storagePath || "—")}</span>
              </div>
            </div>
          </div>
        ` : ""}
      </div>`;
  }).join("") : `<div class="muted">No builds yet.</div>`;
}

async function loadBuildHistory() {
  const [bRes, aRes] = await Promise.all([api("GET", "/api/builds"), api("GET", "/api/artifacts")]);
  State.buildHistoryItems = bRes.builds || [];
  const byJob = {};
  for (const a of (aRes.artifacts || [])) {
    if (a.build_job_id && !byJob[a.build_job_id]) {
      byJob[a.build_job_id] = a;
    }
  }
  State.artifactsByBuildJobId = byJob;
  renderBuildHistory();
}

async function clearAllBuildHistoryAndApks(e) {
  if (e) {
    e.preventDefault();
    e.stopPropagation();
  }
  const btn = document.getElementById("btnClearBuildHistory");
  const origText = btn ? btn.textContent : "🗑 Clear All";
  if (btn) {
    btn.disabled = true;
    btn.textContent = "⏳ Clearing...";
  }
  try {
    const r = await api("POST", "/api/builds/clear-history", {});
    if (!r || !r.ok) {
      return toast((r && r.error) || "Could not clear build history");
    }
    State.expandedHistoryDetailIds.clear();
    const skippedActive = Number(r.skipped_active_builds || 0);
    if (skippedActive === 0) {
      State.activeBuildJobId = "";
      const logsPre = document.getElementById("buildLogsPre");
      if (logsPre) logsPre.textContent = "No build logs yet.";
      updateBuildLogMeta("");
      updateWhatWentWrongPanel("");
    }
    await loadBuildHistory();
    const delBuilds = Number(r.deleted_builds || 0);
    const delArts = Number(r.deleted_artifacts || 0);
    const freed = Number(r.freed_bytes || 0);
    if (delBuilds === 0 && delArts === 0) {
      toast(skippedActive > 0 ? "Active build preserved; no finished history to delete" : "Build history and APKs are already empty");
    } else {
      const skippedNote = skippedActive > 0 ? ` (${skippedActive} active kept)` : "";
      toast(`Deleted ${delBuilds} build(s) & ${delArts} APK(s)${freed > 0 ? (" · freed " + fmtBytes(freed)) : ""}${skippedNote}`);
    }
  } finally {
    if (btn) {
      btn.disabled = false;
      btn.textContent = origText;
    }
  }
}

async function copyBuildFailureById(buildJobId, btnEl) {
  const r = await api("GET", `/api/builds/${buildJobId}/logs`);
  if (!r.ok) return toast("Could not load build error log");
  const report = (r.what_went_wrong && r.what_went_wrong.trim())
    ? r.what_went_wrong
    : (extractWhatWentWrongClient(r.logs || "") || r.error_summary || r.logs || "");
  await copyTextToClipboard(report, "What Went Wrong", btnEl);
}

async function viewBuildLogs(buildJobId, scrollToCard = false) {
  State.activeBuildJobId = buildJobId;
  const r = await api("GET", `/api/builds/${buildJobId}/logs`);
  if (r.ok) {
    const pre = document.getElementById("buildLogsPre");
    const fullText = r.logs || "(No logs yet)";
    pre.textContent = fullText;
    pre.scrollTop = pre.scrollHeight;
    updateBuildLogMeta(fullText);
    const www = (r.what_went_wrong && r.what_went_wrong.trim())
      ? r.what_went_wrong
      : extractWhatWentWrongClient(fullText);
    updateWhatWentWrongPanel(www);
    if (scrollToCard) {
      document.getElementById("buildLogsCard").scrollIntoView({ behavior: "smooth", block: "start" });
    }
  }
}

// ============================================================================
// 6. RESOURCE MANAGER
// ============================================================================
async function loadResourceManager() {
  const r = await api("GET", "/api/resources");
  if (!r.ok) return;
  State.resources = r.resources || [];
  State.downloads = r.downloads || [];
  const s = r.stats || {};
  updateGlobalResourceBar(s);

  document.getElementById("rmTotalCount").textContent = s.total_cached_resources || 0;
  document.getElementById("rmVerifiedSub").textContent = `${s.verified_resources || 0} verified · ${s.pinned_resources || 0} pinned`;
  document.getElementById("rmStorageUsed").textContent = fmtBytes(s.total_cache_bytes || 0);
  document.getElementById("rmStorageLimit").textContent = "Limit: " + fmtBytes(s.max_cache_bytes || 0) + " · Free: " + fmtBytes(s.available_disk_bytes || 0);
  document.getElementById("rmHitRate").textContent = (s.hit_rate_percent || 0) + "%";
  document.getElementById("rmMissRate").textContent = `Miss rate: ${s.miss_rate_percent || 0}%`;
  document.getElementById("rmActiveDl").textContent = s.downloads_in_progress || 0;
  document.getElementById("rmFailedDl").textContent = `${s.failed_downloads || 0} failed · ${s.reusable_package_types || 0} package types`;

  renderResourceTable();

  document.getElementById("rmDownloadsList").innerHTML = State.downloads.length ? State.downloads.map(d => `
    <div class="list-row">
      <div>
        <strong>${esc(d.resource_name)} (${esc(d.version)})</strong>
        <div class="muted mono">${esc(d.source)} · Retries: ${d.retry_count} · Checksum: ${esc(d.checksum_status)}</div>
        ${d.error_message ? `<div class="muted" style="color:var(--red)">${esc(d.error_message)}</div>` : ""}
      </div>
      <span class="pill ${statusPillClass(d.status)}">${esc(d.status)}</span>
    </div>`).join("") : `<div class="muted">No download jobs recorded yet.</div>`;
}

function renderResourceTable() {
  const q = (document.getElementById("rmSearchInput").value || "").toLowerCase();
  const rows = State.resources.filter(r => !q || (r.resource_name + " " + r.resource_type + " " + r.version).toLowerCase().includes(q));
  document.getElementById("rmResourcesBody").innerHTML = rows.length ? rows.map(r => `
    <tr>
      <td><strong>${esc(r.resource_name)}</strong><div class="muted">${esc(r.resource_type)} · ${esc(r.source_repository)}</div></td>
      <td class="mono">${esc(r.version)}</td>
      <td>${fmtBytes(r.size_bytes)}</td>
      <td>
        <span class="pill ${r.verification_status === "VERIFIED" ? "pill-green" : "pill-red"}">${esc(r.verification_status)}</span>
        <div class="muted mono">${esc((r.checksum || "").slice(0, 14))}…</div>
      </td>
      <td>${r.usage_count || 0} builds<div class="muted">${fmtTime(r.last_used_at)}</div></td>
      <td>
        <div class="toolbar-row">
          <button class="btn btn-ghost btn-xs" onclick="verifyResource('${esc(r.id)}')">Verify</button>
          <button class="btn btn-ghost btn-xs" onclick="togglePinResource('${esc(r.id)}', ${!r.pinned})">${r.pinned ? "📌 Unpin" : "Pin"}</button>
          <button class="btn btn-danger btn-xs" onclick="removeResource('${esc(r.id)}')">Remove</button>
        </div>
      </td>
    </tr>`).join("") : `<tr><td colspan="6" class="muted">No cached resources yet. Start a build to populate the persistent global cache.</td></tr>`;
}

async function verifyResource(id) {
  const r = await api("POST", `/api/resources/${id}/verify`, {});
  toast(r.ok ? "SHA-256 verification passed" : (r.error || "Verification failed"));
  loadResourceManager();
}
async function togglePinResource(id, pinned) {
  const r = await api("POST", `/api/resources/${id}/pin`, { pinned });
  toast(r.ok ? (pinned ? "Resource pinned (protected from cleanup)" : "Resource unpinned") : "Pin update failed");
  loadResourceManager();
}
async function removeResource(id) {
  const r = await api("DELETE", `/api/resources/${id}`);
  toast(r.ok ? "Cached resource removed" : (r.error || "Removal blocked"));
  loadResourceManager();
}

// ============================================================================
// 6B. LINUX PROOT DISTRO MANAGER & EMBEDDED TERMUX:X11 DESKTOP
// ============================================================================
function fmtRelativeTime(ms) {
  if (!ms || ms <= 0) return "";
  const diff = Math.max(0, Math.floor((Date.now() - ms) / 1000));
  if (diff < 60) return "Used just now";
  if (diff < 3600) return `Used ${Math.floor(diff / 60)}m ago`;
  if (diff < 86400) return `Used ${Math.floor(diff / 3600)}h ago`;
  return `Used ${Math.floor(diff / 86400)}d ago`;
}

function appendProotConsoleLine(line) {
  const pre = document.getElementById("prootConsolePre");
  if (!pre || !line) return;
  if (pre.textContent.startsWith("Select a modified distro preset")) pre.textContent = "";
  pre.textContent += (pre.textContent ? "\n" : "") + line;
  const lines = pre.textContent.split("\n");
  if (lines.length > 400) pre.textContent = lines.slice(-400).join("\n");
  pre.scrollTop = pre.scrollHeight;
}

function updateProotTaskPill(running, taskName, stateLabel) {
  const pill = document.getElementById("prootTaskStatusPill");
  const cancelBtn = document.getElementById("btnProotCancelTask");
  if (pill) {
    if (running) {
      pill.textContent = taskName || "Running...";
      pill.className = "pill pill-amber mono";
    } else if (stateLabel === "SUCCESS") {
      pill.textContent = "Ready ✓";
      pill.className = "pill pill-green mono";
    } else if (stateLabel === "FAILED") {
      pill.textContent = "Failed";
      pill.className = "pill pill-red mono";
    } else {
      pill.textContent = "Idle";
      pill.className = "pill pill-muted mono";
    }
  }
  if (cancelBtn) cancelBtn.style.display = running ? "inline-flex" : "none";
}

function handleProotTaskStateEvent(d) {
  if (!d) return;
  const running = d.state === "RUNNING";
  updateProotTaskPill(running, d.task_name || "", d.state);
  if (d.state === "SUCCESS") {
    toast(`${d.task_name || "PRoot task"} completed!`);
    if (State.prootAutoOpenX11OnSuccess) {
      State.prootAutoOpenX11OnSuccess = false;
      openEmbeddedX11Display();
    }
    if (State.view === "proot") loadProotManager(true);
  } else if (d.state === "FAILED") {
    State.prootAutoOpenX11OnSuccess = false;
    toast(`${d.task_name || "PRoot task"} failed: ${d.detail || "check console"}`);
    if (State.view === "proot") loadProotManager(true);
  }
}

function openEmbeddedX11Display() {
  if (window.AndroidApkBuilder && typeof window.AndroidApkBuilder.openEmbeddedX11 === "function") {
    window.AndroidApkBuilder.openEmbeddedX11();
  } else {
    toast("Embedded Termux:X11 display requires running inside the Android APK.");
  }
}

function openProotInteractiveShell(alias) {
  if (!alias) return;
  if (window.AndroidApkBuilder && typeof window.AndroidApkBuilder.openProotShell === "function") {
    window.AndroidApkBuilder.openProotShell(alias);
  } else {
    toast(`Run in Termux: proot-distro login ${alias} --shared-tmp`);
  }
}

async function loadProotManager(silent = false) {
  const qs = State.prootTargetAppDistro ? `?target_distro=${encodeURIComponent(State.prootTargetAppDistro)}` : "";
  const [data, logsRes] = await Promise.all([
    api("GET", "/api/proot/distros" + qs),
    silent ? Promise.resolve(null) : api("GET", "/api/proot/logs")
  ]);
  if (!data || !data.ok) {
    if (!silent) toast((data && data.error) || "Could not load PRoot Distro Manager");
    return;
  }
  State.prootData = data;
  State.prootTargetAppDistro = data.target_app_distro || "";
  renderProotStatusBar(data.status || {});
  renderProotDistrosAndApps(data);
  renderProotBackups(data.backups || []);

  if (logsRes && logsRes.ok && logsRes.logs && logsRes.logs.trim()) {
    const pre = document.getElementById("prootConsolePre");
    if (pre) {
      pre.textContent = logsRes.logs.trim();
      pre.scrollTop = pre.scrollHeight;
    }
  }
}

function renderProotStatusBar(st) {
  const toolPill = document.getElementById("prootToolPill");
  if (toolPill) {
    if (st.proot_distro_installed) {
      toolPill.textContent = st.proot_distro_version || "proot-distro Ready ✓";
      toolPill.className = "pill pill-green mono";
    } else {
      toolPill.textContent = "proot-distro Not Installed";
      toolPill.className = "pill pill-amber mono";
    }
  }
  const x11Pill = document.getElementById("prootX11Pill");
  if (x11Pill) {
    x11Pill.textContent = st.x11_running ? "X11 :0 Live ●" : "X11 :0 Off";
    x11Pill.className = "pill mono " + (st.x11_running ? "pill-green" : "pill-muted");
  }
  const audioPill = document.getElementById("prootAudioPill");
  if (audioPill) {
    audioPill.textContent = st.pulseaudio_running ? "PulseAudio On" : "Audio Off";
    audioPill.className = "pill mono " + (st.pulseaudio_running ? "pill-blue" : "pill-muted");
  }
  const virglPill = document.getElementById("prootVirglPill");
  if (virglPill) {
    virglPill.textContent = st.virgl_running ? "VirGL On" : "VirGL Off";
    virglPill.className = "pill mono " + (st.virgl_running ? "pill-blue" : "pill-muted");
  }
  const kaPill = document.getElementById("prootKeepAlivePill");
  if (kaPill) {
    kaPill.textContent = st.x11_keepalive_active ? "🛡 Keep-Alive On" : (st.battery_unrestricted ? "Battery Unrestricted ✓" : "⚠ Battery Restricted");
    kaPill.className = "pill mono " + (st.x11_keepalive_active ? "pill-green" : (st.battery_unrestricted ? "pill-blue" : "pill-amber"));
  }
  const unresBtn = document.getElementById("btnProotAllowUnrestricted");
  if (unresBtn) {
    unresBtn.style.display = st.battery_unrestricted ? "none" : "inline-flex";
  }
  const sub = document.getElementById("prootStorageSub");
  if (sub) {
    const freeStr = st.free_bytes ? `Free storage: ${fmtBytes(st.free_bytes)} · ` : "";
    sub.textContent = `${freeStr}Embedded Termux:X11 (:lorie) · Rootless ARM64 Containers`;
  }
  const deSel = document.getElementById("prootDesktopSelect");
  if (deSel && st.preferred_desktop && !deSel._userTouched) deSel.value = st.preferred_desktop;
  const gpuSel = document.getElementById("prootGpuSelect");
  if (gpuSel && st.preferred_gpu && !gpuSel._userTouched) gpuSel.value = st.preferred_gpu;
  updateProotTaskPill(!!st.task_running, st.task_name || "", "");
}

function renderProotDistrosAndApps(data) {
  const filter = State.prootFilter || "all";
  const q = (State.prootSearch || "").trim().toLowerCase();
  const distros = data.distros || [];
  const installedDistros = distros.filter(d => d.installed);

  const countPill = document.getElementById("prootInstalledCountPill");
  if (countPill) countPill.textContent = `${installedDistros.length} installed`;

  const distrosSec = document.getElementById("prootDistrosSection");
  const appsSec = document.getElementById("prootAppsSection");
  if (distrosSec) distrosSec.style.display = filter === "apps" ? "none" : "block";
  if (appsSec) appsSec.style.display = (filter === "installed" || filter === "presets") ? "none" : "block";

  const filteredDistros = distros.filter(d => {
    if (filter === "installed" && !d.installed) return false;
    if (filter === "presets" && d.custom) return false;
    if (!q) return true;
    return (d.display_name || "").toLowerCase().includes(q)
      || (d.alias || "").toLowerCase().includes(q)
      || (d.tag || "").toLowerCase().includes(q)
      || (d.summary || "").toLowerCase().includes(q);
  });

  const listEl = document.getElementById("prootDistrosList");
  if (listEl) {
    listEl.innerHTML = filteredDistros.length ? filteredDistros.map(d => {
      const sizeStr = d.installed && d.size_bytes > 0 ? fmtBytes(d.size_bytes) : (d.approx_size || "");
      const usedStr = d.installed ? fmtRelativeTime(d.last_used_at) : "";
      const deBadge = d.desktop_installed
        ? `<span class="pill pill-green mono">🖥 ${esc(String(d.detected_desktop || "desktop").toUpperCase())}</span>`
        : (d.installed ? `<span class="pill pill-muted mono">CLI Only</span>` : `<span class="pill pill-blue mono">${esc(d.tag || "Preset")}</span>`);
      const instBadge = d.installed
        ? `<span class="pill pill-green mono">Installed ✓</span>`
        : `<span class="pill pill-muted mono">${esc(d.oci_image || d.alias)}</span>`;
      const actions = d.installed
        ? `<button type="button" class="btn btn-primary btn-xs" onclick="prootLaunchDesktop('${esc(d.alias)}')">🖥 Launch X11</button>
           <button type="button" class="btn btn-secondary btn-xs" onclick="openProotInteractiveShell('${esc(d.alias)}')">⌘ Shell</button>
           <button type="button" class="btn btn-ghost btn-xs" onclick="prootSetupDesktop('${esc(d.alias)}')">⚙ Setup DE</button>
           <button type="button" class="btn btn-ghost btn-xs" onclick="prootBackupDistro('${esc(d.alias)}')">💾 Backup</button>
           <button type="button" class="btn btn-ghost btn-xs" onclick="prootResetDistro('${esc(d.alias)}')">🔄 Reset</button>
           <button type="button" class="btn btn-danger btn-xs" onclick="prootRemoveDistro('${esc(d.alias)}')">🗑 Remove</button>`
        : `<button type="button" class="btn btn-primary btn-xs" onclick="prootInstallPreset('${esc(d.alias)}', true)">⬇ Install + Desktop</button>
           <button type="button" class="btn btn-secondary btn-xs" onclick="prootInstallPreset('${esc(d.alias)}', false)">⬇ Base CLI Only</button>`;
      return `
        <div class="proot-distro-row ${d.installed ? "installed" : ""}">
          <div class="proot-distro-head">
            <div>
              <div class="toolbar-row" style="gap:6px;flex-wrap:wrap">
                <strong>${esc(d.display_name)}</strong>
                ${instBadge}
                ${deBadge}
                ${sizeStr ? `<span class="muted mono" style="font-size:11px">${esc(sizeStr)}</span>` : ""}
                ${usedStr ? `<span class="muted mono" style="font-size:11px">· ${esc(usedStr)}</span>` : ""}
              </div>
              <div class="muted mt-8" style="font-size:12px">${esc(d.summary || "")}</div>
            </div>
            <div class="proot-distro-actions">${actions}</div>
          </div>
        </div>`;
    }).join("") : `<div class="muted">No matching PRoot distros found.</div>`;
  }

  // Target distro selector for 1-Tap Desktop Apps
  const targetSel = document.getElementById("prootAppTargetSelect");
  if (targetSel) {
    if (installedDistros.length) {
      targetSel.innerHTML = installedDistros.map(d =>
        `<option value="${esc(d.alias)}" ${d.alias === State.prootTargetAppDistro ? "selected" : ""}>${esc(d.display_name)} (${esc(d.alias)})</option>`
      ).join("");
    } else {
      targetSel.innerHTML = `<option value="">Install a distro first</option>`;
    }
  }

  // 1-Tap Desktop Apps Grid
  const appsGrid = document.getElementById("prootAppsGrid");
  if (appsGrid) {
    const apps = (data.desktop_apps || []).filter(a => {
      if (!q) return true;
      return (a.name || "").toLowerCase().includes(q)
        || (a.category || "").toLowerCase().includes(q)
        || (a.description || "").toLowerCase().includes(q);
    });
    appsGrid.innerHTML = apps.length ? apps.map(a => {
      const badge = a.installed
        ? `<span class="pill pill-green mono" style="font-size:10px">Installed ✓</span>`
        : `<span class="pill pill-blue mono" style="font-size:10px">1-Tap</span>`;
      const lu = fmtRelativeTime(a.last_used_at);
      return `
        <button type="button" class="proot-app-tile ${a.installed ? "installed" : ""}" title="${esc(a.description || a.name)}" onclick="prootInstallDesktopApp('${esc(a.id)}', '${esc(a.name)}', ${a.installed ? "true" : "false"})">
          <div class="proot-app-icon">${esc(a.icon || "📦")}</div>
          <div class="proot-app-name">${esc(a.name)}</div>
          <div class="proot-app-cat">${esc(lu || a.category || "App")}</div>
          ${badge}
        </button>`;
    }).join("") : `<div class="muted">No matching desktop apps.</div>`;
  }
}

function renderProotBackups(backups) {
  const el = document.getElementById("prootBackupsList");
  if (!el) return;
  el.innerHTML = backups.length ? backups.map(b => `
    <div class="list-row">
      <div>
        <strong class="mono" style="font-size:12px">${esc(b.name)}</strong>
        <div class="muted mono" style="font-size:11px">${fmtBytes(b.size_bytes || 0)} · ${fmtTime(b.modified_at)}</div>
      </div>
      <button type="button" class="btn btn-secondary btn-xs" onclick="prootRestoreBackup('${esc(b.name)}')">↺ Restore</button>
    </div>`).join("") : `<div class="muted">No container backups yet. Tap 💾 Backup on any installed distro.</div>`;
}

async function prootBootstrapTools() {
  const r = await api("POST", "/api/proot/bootstrap", {});
  toast(r.ok ? "Installing/upgrading proot-distro + PulseAudio + VirGL..." : (r.error || "Failed to start bootstrap"));
}

async function prootInstallPreset(alias, withDesktop) {
  const de = (document.getElementById("prootDesktopSelect") && document.getElementById("prootDesktopSelect").value) || "xfce";
  const r = await api("POST", "/api/proot/install", { alias, setup_desktop: !!withDesktop, desktop: de });
  toast(r.ok ? `Installing ${alias}${withDesktop ? (" + " + de.toUpperCase()) : ""}...` : (r.error || "Install failed"));
}

async function prootInstallCustomOci() {
  const img = (document.getElementById("prootCustomOciInput").value || "").trim();
  const customName = (document.getElementById("prootCustomNameInput").value || "").trim();
  if (!img) return toast("Enter an OCI image tag (e.g. ubuntu:26.04 or debian:trixie)");
  const de = (document.getElementById("prootDesktopSelect") && document.getElementById("prootDesktopSelect").value) || "xfce";
  const r = await api("POST", "/api/proot/install", { image: img, custom_name: customName, setup_desktop: false, desktop: de });
  toast(r.ok ? `Installing custom image ${img}...` : (r.error || "Custom install failed"));
}

async function prootSetupDesktop(alias) {
  const de = (document.getElementById("prootDesktopSelect") && document.getElementById("prootDesktopSelect").value) || "xfce";
  const r = await api("POST", "/api/proot/desktop/setup", { alias, desktop: de });
  toast(r.ok ? `Setting up ${de.toUpperCase()} desktop in ${alias}...` : (r.error || "Desktop setup failed"));
}

async function prootLaunchDesktop(alias) {
  const de = (document.getElementById("prootDesktopSelect") && document.getElementById("prootDesktopSelect").value) || "xfce";
  const gpu = (document.getElementById("prootGpuSelect") && document.getElementById("prootGpuSelect").value) || "software";
  const audio = !!(document.getElementById("prootAudioCheck") && document.getElementById("prootAudioCheck").checked);
  State.prootAutoOpenX11OnSuccess = true;
  const r = await api("POST", "/api/proot/desktop/launch", { alias, desktop: de, gpu, audio });
  if (!r.ok) {
    State.prootAutoOpenX11OnSuccess = false;
    return toast(r.error || "Desktop launch failed");
  }
  toast(`Launching ${alias} (${de.toUpperCase()} · ${gpu}) on embedded X11...`);
}

async function prootStopX11Daemons() {
  const r = await api("POST", "/api/proot/desktop/stop", {});
  toast(r.ok ? "Stopping embedded X11, VirGL & PulseAudio daemons..." : (r.error || "Stop failed"));
}

async function prootInstallDesktopApp(appId, appName, alreadyInstalled) {
  const target = (document.getElementById("prootAppTargetSelect") && document.getElementById("prootAppTargetSelect").value) || State.prootTargetAppDistro;
  if (!target) return toast("Install a PRoot Linux distro first before installing desktop apps.");
  if (alreadyInstalled && !confirm(`${appName} is already installed in ${target}. Reinstall / repair it?`)) return;
  const r = await api("POST", "/api/proot/apps/install", { alias: target, app_id: appId });
  toast(r.ok ? `Installing ${appName} into ${target}...` : (r.error || "App install failed"));
}

async function prootBackupDistro(alias) {
  const r = await api("POST", "/api/proot/backup", { alias });
  toast(r.ok ? `Backing up ${alias} to $HOME/proot-backups...` : (r.error || "Backup failed"));
}

async function prootRestoreBackup(name) {
  if (!confirm(`Restore PRoot container from backup "${name}"?`)) return;
  const r = await api("POST", "/api/proot/restore", { backup: name });
  toast(r.ok ? `Restoring ${name}...` : (r.error || "Restore failed"));
}

async function prootResetDistro(alias) {
  if (!confirm(`Reset (clean reinstall) PRoot container "${alias}"? Existing files inside the container will be wiped.`)) return;
  const r = await api("POST", "/api/proot/reset", { alias });
  toast(r.ok ? `Resetting ${alias}...` : (r.error || "Reset failed"));
}

async function prootRemoveDistro(alias) {
  if (!confirm(`Permanently remove PRoot container "${alias}" and its rootfs?`)) return;
  const r = await api("DELETE", `/api/proot/${encodeURIComponent(alias)}`);
  toast(r.ok ? `Removing ${alias}...` : (r.error || "Remove failed"));
}

// ============================================================================
// 7. KEYSTORES AND SIGNING & BUILT ARTIFACT ACTIONS
// ============================================================================
async function loadKeystoresAndSigning() {
  const signs = await api("GET", "/api/signing");
  const sList = signs.configs || [];
  const activeProj = getActiveProject();
  const projById = {};
  for (const pr of (State.projects || [])) projById[pr.id] = pr.name || pr.id;
  document.getElementById("signingConfigsList").innerHTML = sList.length ? sList.map(s => {
    const pName = projById[s.project_id] || s.project_id || "Unassigned";
    const isActiveMatch = !!(activeProj && s.project_id === activeProj.id);
    const fileLabel = s.file_name ? ` · ${esc(s.file_name)}` : "";
    const statusPill = s.file_exists === false
      ? `<span class="pill pill-red mono">Missing file</span>`
      : (isActiveMatch ? `<span class="pill pill-green mono">Active Project</span>` : `<span class="pill pill-muted mono">${esc(pName)}</span>`);
    const assignBtn = (!isActiveMatch && activeProj && s.file_exists !== false)
      ? `<button type="button" class="btn btn-secondary btn-xs" onclick="assignSigningToActiveProject('${esc(s.id)}')">Use Here</button>`
      : "";
    return `
    <div class="list-row">
      <div>
        <div><strong>Alias: ${esc(s.key_alias)}</strong><span class="muted mono">${fileLabel}</span> ${statusPill}</div>
        <div class="muted mono">SHA-256: ${esc((s.sha256_fingerprint || "").slice(0, 32))}…</div>
      </div>
      <div class="toolbar-row" style="gap:6px">
        ${assignBtn}
        <button type="button" class="btn btn-danger btn-xs" onclick="deleteSigning('${esc(s.id)}')">Delete</button>
      </div>
    </div>`;
  }).join("") : `<div class="muted">No release signing keystores configured yet.</div>`;
}

async function assignSigningToActiveProject(id) {
  const p = getActiveProject();
  if (!p) return toast("Select a project first");
  const r = await api("POST", `/api/signing/${encodeURIComponent(id)}/assign`, { project_id: p.id });
  toast(r.ok ? `Assigned keystore to ${p.name}` : (r.error || "Failed to assign keystore"));
  loadKeystoresAndSigning();
}

function installNativeApk(artifactId, artifactType = "apk") {
  if (String(artifactType).toLowerCase() === "aab") {
    toast("Android cannot install raw .aab directly — downloading bundle (build APK to install directly).");
    window.location.href = `/api/artifacts/${encodeURIComponent(artifactId)}/download`;
    return;
  }
  if (window.AndroidApkBuilder && window.AndroidApkBuilder.installArtifact) {
    window.AndroidApkBuilder.installArtifact(artifactId);
  } else {
    window.location.href = `/api/artifacts/${encodeURIComponent(artifactId)}/download`;
  }
}

async function renameExportArtifact(artifactId, currentFileName) {
  const nextName = prompt("Rename APK / AAB file:", currentFileName || "");
  if (nextName === null) return;
  const trimmed = nextName.trim();
  if (!trimmed || trimmed === currentFileName) return;
  const r = await api("POST", `/api/artifacts/${encodeURIComponent(artifactId)}/rename`, { name: trimmed });
  if (r.ok && r.artifact) {
    const newName = (r.artifact.metadata && r.artifact.metadata.file_name) || trimmed;
    toast("Renamed to " + newName);
    await loadBuildHistory();
  } else {
    toast(r.error || "Rename failed");
  }
}

async function deleteExportArtifact(artifactId, currentFileName, buildJobId = "") {
  if (!confirm(`Delete "${currentFileName || artifactId}" permanently from disk?`)) return;
  const r = await api("DELETE", `/api/artifacts/${encodeURIComponent(artifactId)}`);
  if (r.ok) {
    if (buildJobId) State.expandedHistoryDetailIds.delete(buildJobId);
    toast(`Deleted ${currentFileName || "artifact"}${r.freed_bytes ? " (" + fmtBytes(r.freed_bytes) + " freed)" : ""}`);
    await loadBuildHistory();
  } else {
    toast(r.error || "Delete failed");
  }
}

async function deleteSigning(id) {
  await api("DELETE", `/api/signing/${id}`);
  toast("Signing configuration deleted");
  loadKeystoresAndSigning();
}

// ============================================================================
// 8. TEMPLATES, 9. AI ASSISTANT, 10. SETTINGS
// ============================================================================
async function loadTemplates() {
  const r = await api("GET", "/api/templates");
  State.templates = r.templates || [];
  document.getElementById("templatesGrid").innerHTML = State.templates.map(t => `
    <div class="template-item">
      <div class="card-head">
        <strong>${esc(t.title)}</strong>
        <span class="pill pill-blue">${esc(t.language)}</span>
      </div>
      <p class="muted">${esc(t.description)}</p>
      <button class="btn btn-primary btn-sm" onclick="createFromTemplate('${esc(t.id)}','${esc(t.title)}','${esc(t.language)}','${esc(t.ui_framework)}')">Use Template</button>
    </div>`).join("");
}

async function createFromTemplate(id, title, lang, ui) {
  const r = await api("POST", "/api/projects", { name: title.split(" ")[0] + " App", language: lang, ui_framework: ui, template_id: id });
  if (r.ok && r.project) {
    State.activeProjectId = r.project.id;
    await loadProjects();
    toast("Created project from template: " + r.project.name);
    UI.switchView("preview");
  }
}

const THEME_PRESETS = {
  silver_cyan: { theme: "dark", bg: "#323740", line: "#00F0FF", border: "#00F0FF", glow: 65 },
  silver_light: { theme: "light", bg: "#C7CED8", line: "#00B8D9", border: "#00B8D9", glow: 60 },
  silver_violet: { theme: "dark", bg: "#353442", line: "#C084FC", border: "#38BDF8", glow: 72 },
  silver_emerald: { theme: "dark", bg: "#2E3A38", line: "#34F5A8", border: "#34F5A8", glow: 68 }
};

let themePersistTimer = null;

function clampNum(v, min, max) {
  return Math.max(min, Math.min(max, Number(v) || 0));
}

function hexToRgb(hex) {
  const clean = String(hex || "").trim().replace(/^#/, "");
  if (!/^[0-9a-fA-F]{6}$/.test(clean)) return { r: 50, g: 55, b: 64 };
  return {
    r: parseInt(clean.slice(0, 2), 16),
    g: parseInt(clean.slice(2, 4), 16),
    b: parseInt(clean.slice(4, 6), 16)
  };
}

function hexToRgba(hex, alpha) {
  const { r, g, b } = hexToRgb(hex);
  const a = Math.max(0, Math.min(1, Number(alpha) || 0));
  return `rgba(${r}, ${g}, ${b}, ${a.toFixed(3)})`;
}

function hexToHsl(hex) {
  let { r, g, b } = hexToRgb(hex);
  r /= 255; g /= 255; b /= 255;
  const max = Math.max(r, g, b), min = Math.min(r, g, b);
  let h = 0, s = 0;
  const l = (max + min) / 2;
  if (max !== min) {
    const d = max - min;
    s = l > 0.5 ? d / (2 - max - min) : d / (max + min);
    if (max === r) h = ((g - b) / d + (g < b ? 6 : 0)) * 60;
    else if (max === g) h = ((b - r) / d + 2) * 60;
    else h = ((r - g) / d + 4) * 60;
  }
  return { h: Math.round(h), s: Math.round(s * 100), l: Math.round(l * 100) };
}

function hslToHex(h, s, l) {
  const hh = ((Number(h) % 360) + 360) % 360;
  const ss = clampNum(s, 0, 100) / 100;
  const ll = clampNum(l, 0, 100) / 100;
  const c = (1 - Math.abs(2 * ll - 1)) * ss;
  const x = c * (1 - Math.abs(((hh / 60) % 2) - 1));
  const m = ll - c / 2;
  let r = 0, g = 0, b = 0;
  if (hh < 60) { r = c; g = x; b = 0; }
  else if (hh < 120) { r = x; g = c; b = 0; }
  else if (hh < 180) { r = 0; g = c; b = x; }
  else if (hh < 240) { r = 0; g = x; b = c; }
  else if (hh < 300) { r = x; g = 0; b = c; }
  else { r = c; g = 0; b = x; }
  const toHex = (v) => Math.round((v + m) * 255).toString(16).padStart(2, "0").toUpperCase();
  return `#${toHex(r)}${toHex(g)}${toHex(b)}`;
}

function loadStoredThemeColors() {
  const theme = localStorage.getItem("apkbuilder_theme") || "dark";
  const def = theme === "light" ? THEME_PRESETS.silver_light : THEME_PRESETS.silver_cyan;
  return {
    theme,
    bg: localStorage.getItem("apkbuilder_bg_color") || def.bg,
    line: localStorage.getItem("apkbuilder_line_color") || def.line,
    border: localStorage.getItem("apkbuilder_border_color") || def.border,
    glow: clampNum(localStorage.getItem("apkbuilder_glow_intensity") ?? def.glow, 0, 100)
  };
}

function syncThemeSlidersFromColors(cfg) {
  const setTriple = (prefix, hex, minL, maxL) => {
    const hsl = hexToHsl(hex);
    const lClamped = clampNum(hsl.l, minL, maxL);
    const elH = document.getElementById("sl" + prefix + "H");
    const elS = document.getElementById("sl" + prefix + "S");
    const elL = document.getElementById("sl" + prefix + "L");
    if (elH) elH.value = hsl.h;
    if (elS) elS.value = hsl.s;
    if (elL) elL.value = lClamped;
    const nH = document.getElementById("num" + prefix + "H");
    const nS = document.getElementById("num" + prefix + "S");
    const nL = document.getElementById("num" + prefix + "L");
    if (nH) nH.textContent = hsl.h + "°";
    if (nS) nS.textContent = hsl.s + "%";
    if (nL) nL.textContent = lClamped + "%";
    const sw = document.getElementById("swatch" + prefix);
    if (sw) sw.style.background = hex;
    const hv = document.getElementById("hex" + prefix + "Val");
    if (hv) hv.textContent = hex.toUpperCase();
  };
  setTriple("Bg", cfg.bg, 6, 90);
  setTriple("Line", cfg.line, 20, 85);
  setTriple("Border", cfg.border, 20, 85);
  const gEl = document.getElementById("slGlowIntensity");
  const gNum = document.getElementById("numGlowIntensity");
  if (gEl) gEl.value = cfg.glow;
  if (gNum) gNum.textContent = cfg.glow + "%";
}

function readThemeColorsFromSliders() {
  const bg = hslToHex(
    document.getElementById("slBgH").value,
    document.getElementById("slBgS").value,
    document.getElementById("slBgL").value
  );
  const line = hslToHex(
    document.getElementById("slLineH").value,
    document.getElementById("slLineS").value,
    document.getElementById("slLineL").value
  );
  const border = hslToHex(
    document.getElementById("slBorderH").value,
    document.getElementById("slBorderS").value,
    document.getElementById("slBorderL").value
  );
  const glow = clampNum(document.getElementById("slGlowIntensity").value, 0, 100);
  const bgHsl = hexToHsl(bg);
  return { theme: bgHsl.l >= 56 ? "light" : "dark", bg, line, border, glow };
}

function applyCustomThemeColors(cfg, persistRemote = false) {
  const bg = /^#[0-9a-fA-F]{6}$/.test(cfg.bg || "") ? cfg.bg.toUpperCase() : "#323740";
  const line = /^#[0-9a-fA-F]{6}$/.test(cfg.line || "") ? cfg.line.toUpperCase() : "#00F0FF";
  const border = /^#[0-9a-fA-F]{6}$/.test(cfg.border || "") ? cfg.border.toUpperCase() : "#00F0FF";
  const glow = clampNum(cfg.glow ?? 65, 0, 100);
  const bgHsl = hexToHsl(bg);
  const isLight = bgHsl.l >= 56;
  const mode = isLight ? "light" : "dark";
  const glowFactor = glow / 100;

  const elevatedBg = hslToHex(bgHsl.h, bgHsl.s, clampNum(bgHsl.l + 4, 6, 95));
  const surfaceBg = hslToHex(bgHsl.h, bgHsl.s, clampNum(bgHsl.l + 3, 6, 94));
  const borderHsl = hexToHsl(border);
  const accentColor = isLight ? hslToHex(borderHsl.h, clampNum(borderHsl.s, 45, 100), clampNum(borderHsl.l, 26, 44)) : border;

  const root = document.documentElement;
  root.setAttribute("data-theme", mode);
  root.style.setProperty("--bg", bg);
  root.style.setProperty("--bg-elevated", elevatedBg);
  root.style.setProperty("--surface", surfaceBg);
  root.style.setProperty("--surface-2", isLight ? "rgba(15, 23, 42, 0.065)" : "rgba(226, 232, 240, 0.09)");
  root.style.setProperty("--text", isLight ? "#0f172a" : "#f8fafc");
  root.style.setProperty("--muted", isLight ? "#334155" : "#cbd5e1");

  root.style.setProperty("--line-hex", line);
  root.style.setProperty("--line-color", hexToRgba(line, isLight ? 0.78 : 0.62));
  root.style.setProperty("--line-soft", hexToRgba(line, isLight ? 0.45 : 0.34));
  root.style.setProperty("--line-glow", hexToRgba(line, 0.62 * glowFactor));

  root.style.setProperty("--border", hexToRgba(border, isLight ? 0.78 : 0.60));
  root.style.setProperty("--border-soft", hexToRgba(border, isLight ? 0.46 : 0.34));
  root.style.setProperty("--neon", border);
  root.style.setProperty("--accent", accentColor);
  root.style.setProperty("--neon-glow", hexToRgba(border, 0.80 * glowFactor));
  root.style.setProperty("--neon-glow-soft", hexToRgba(border, 0.40 * glowFactor));
  root.style.setProperty("--neon-glow-inset", hexToRgba(border, 0.24 * glowFactor));

  localStorage.setItem("apkbuilder_theme", mode);
  localStorage.setItem("apkbuilder_bg_color", bg);
  localStorage.setItem("apkbuilder_line_color", line);
  localStorage.setItem("apkbuilder_border_color", border);
  localStorage.setItem("apkbuilder_glow_intensity", String(glow));

  const setThemeEl = document.getElementById("setTheme");
  if (setThemeEl) setThemeEl.value = mode;
  syncThemeSlidersFromColors({ theme: mode, bg, line, border, glow });

  if (window.AndroidApkBuilder && typeof window.AndroidApkBuilder.enforceBlackStatusBarFromUi === "function") {
    try { window.AndroidApkBuilder.enforceBlackStatusBarFromUi(); } catch (e) {}
  }

  if (persistRemote) {
    clearTimeout(themePersistTimer);
    themePersistTimer = setTimeout(() => {
      api("POST", "/api/settings", {
        theme: mode,
        bg_color: bg,
        line_color: line,
        border_color: border,
        glow_intensity: glow
      });
    }, 220);
  }
}

async function loadSettings() {
  const r = await api("GET", "/api/settings");
  if (!r.ok) return;
  document.getElementById("setTheme").value = r.theme || "dark";
  document.getElementById("setMaxCacheMb").value = r.max_cache_mb || 8192;
  document.getElementById("setBuildTimeout").value = r.build_timeout_sec || 1800;
  document.getElementById("setPreferOffline").value = String(!!r.prefer_offline);
  document.getElementById("setTurboWarmDaemon").value = String(r.turbo_warm_daemon !== false);
  document.getElementById("setTurboHotAssets").value = String(r.turbo_asset_hot_repackage !== false);
  document.getElementById("setGeminiModel").value = r.gemini_model || "gemini-2.5-flash";
  document.getElementById("setEnvInfo").textContent =
    `Global Cache Dir: ${r.cache_root}\nProjects Root: ${r.projects_root}\nGemini API Key Configured: ${r.has_gemini_api_key ? "Yes" : "No"}`;
  const def = r.theme === "light" ? THEME_PRESETS.silver_light : THEME_PRESETS.silver_cyan;
  applyCustomThemeColors({
    theme: r.theme || "dark",
    bg: r.bg_color || def.bg,
    line: r.line_color || def.line,
    border: r.border_color || def.border,
    glow: r.glow_intensity ?? def.glow
  }, false);
  refreshBackgroundProtectionUi();
  refreshGithubStatusBadgeQuietly();
  refreshAiStatusQuietly();
}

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
  await syncAiAgentSession();
  renderAiComposerAttachments();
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
          if (State.activeFilePath) await openIdeFile(State.activeFilePath, false);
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
    auto_approve: autoApprove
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
  toast("Started a fresh AI coding session");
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
    sendAiAgentMessage(
      "Inspect the project and this build error, create or download any missing files via Termux if needed, apply surgical fixes, and verify the Gradle build.",
      errReport
    );
  }
}

// ============================================================================
// 11. GITHUB INTEGRATION (CONFIG, TEST CONNECTION, REPOS, COMMIT & PUSH, HISTORY)
// ============================================================================
const GH_FILE_WARN_BYTES = 50 * 1024 * 1024;
const GH_MAX_FILE_BYTES = 100 * 1024 * 1024;
const GH_MAX_PUSH_BYTES = 2 * 1024 * 1024 * 1024;

async function refreshGithubStatusBadgeQuietly() {
  try {
    const r = await api("GET", "/api/github/config");
    if (r.ok && r.config) {
      State.ghConfig = r.config;
      updateGithubStatusUi(r.config);
    }
  } catch (e) {}
}

function describeAutoDetectSource(source) {
  const map = {
    git_config: "Auto-detected from project .git/config",
    project_meta: "Auto-detected from imported Git URL",
    github_repo_match: "Auto-matched to project on GitHub",
    single_scoped_repo: "Auto-detected from single-repo PAT",
    github_recent_repo: "Auto-selected latest GitHub repository",
    github_user: "Owner auto-detected from GitHub account"
  };
  return map[source] || "";
}

function updateGithubStatusUi(cfg) {
  const connected = !!(cfg && cfg.connected && cfg.has_token);
  const pill = document.getElementById("ghConnectionPill");
  const tabDot = document.getElementById("ghTabStatusDot");
  const userBadge = document.getElementById("ghUsernameBadge");
  const tokBadge = document.getElementById("ghTokenMaskedBadge");
  const sumEl = document.getElementById("ghStatusSummary");
  const repoPill = document.getElementById("ghActiveRepoPill");
  const brPill = document.getElementById("ghActiveBranchPill");
  const detBadge = document.getElementById("ghAutoDetectSourceBadge");

  const owner = (cfg && cfg.repo_owner) || "";
  const repo = (cfg && cfg.repo_name) || "";
  const branch = (cfg && cfg.branch) || "main";

  if (pill) {
    pill.textContent = connected ? "Connected" : "Disconnected";
    pill.className = "pill " + (connected ? "pill-green" : "pill-red");
  }
  if (tabDot) {
    tabDot.className = "dot " + (connected ? "dot-green" : "dot-red");
  }
  if (userBadge) {
    userBadge.textContent = cfg && cfg.github_username ? ("@" + cfg.github_username) : "";
  }
  if (tokBadge) {
    tokBadge.textContent = cfg && cfg.has_token ? ("Saved: " + (cfg.token_masked || "••••••••")) : "";
  }
  if (repoPill) {
    repoPill.textContent = (owner && repo) ? `Repo: ${owner}/${repo}` : (owner ? `Owner: ${owner} (select repo)` : "Repo: Not detected");
    repoPill.className = "pill mono " + ((owner && repo) ? "pill-blue" : "pill-muted");
  }
  if (brPill) {
    brPill.textContent = `Branch: ${branch}`;
  }
  if (detBadge) {
    const srcText = State.ghDetected && State.ghDetected.auto_filled ? describeAutoDetectSource(State.ghDetected.source) : "";
    detBadge.textContent = srcText;
  }
  if (sumEl) {
    if (connected && owner && repo) {
      sumEl.textContent = `Synchronized with ${owner}/${repo} on branch "${branch}"`;
    } else if (connected) {
      sumEl.textContent = "GitHub connected. Select a repository or click Auto-Detect & Sync.";
    } else if (owner && repo) {
      sumEl.textContent = `Detected ${owner}/${repo} — add your PAT to connect and push.`;
    } else {
      sumEl.textContent = "Connect your GitHub account — repo owner, name, branch, and commits auto-sync across your project.";
    }
  }
}

function populateGithubForm(cfg) {
  if (!cfg) return;
  document.getElementById("ghUsername").value = cfg.github_username || "";
  document.getElementById("ghToken").value = "";
  document.getElementById("ghRepoOwner").value = cfg.repo_owner || "";
  document.getElementById("ghRepoName").value = cfg.repo_name || "";
  document.getElementById("ghRepoUrl").value = cfg.repo_url || (cfg.repo_owner && cfg.repo_name ? `https://github.com/${cfg.repo_owner}/${cfg.repo_name}` : "");
  const br = cfg.branch || "main";
  document.getElementById("ghBranch").value = br;
  document.getElementById("ghPushBranch").value = br;
  const brPreset = document.getElementById("ghBranchPreset");
  if (brPreset) {
    const hasOpt = Array.from(brPreset.options).some(o => o.value === br);
    brPreset.value = hasOpt ? br : "__custom__";
  }
  document.getElementById("ghDefaultMsg").value = cfg.default_commit_message || "Update project files from GitForge Studio";
  const commitMsgEl = document.getElementById("ghCommitMessage");
  if (commitMsgEl && !commitMsgEl.value.trim()) {
    commitMsgEl.value = cfg.default_commit_message || "Update project files from GitForge Studio";
  }
  document.getElementById("ghAuthorName").value = cfg.author_name || "";
  document.getElementById("ghAuthorEmail").value = cfg.author_email || "";
  updateGithubStatusUi(cfg);
}

function renderGithubRepoSummaryFromState() {
  const box = document.getElementById("ghRepoSummaryBox");
  if (!box) return;
  const repoObj = State.ghRepoDetails;
  if (!repoObj) {
    box.style.display = "none";
    return;
  }
  const lc = State.ghLatestCommit;
  box.style.display = "flex";
  box.innerHTML = `
    <div class="card-head" style="margin-bottom:2px">
      <div>
        <strong>${esc(repoObj.full_name)}</strong>
        <span class="pill ${repoObj.private ? "pill-amber" : "pill-blue"}" style="margin-left:6px">${repoObj.private ? "Private" : "Public"}</span>
        <span class="pill pill-green" style="margin-left:4px">Default: ${esc(repoObj.default_branch)}</span>
      </div>
      <a class="btn btn-ghost btn-xs" href="${esc(repoObj.html_url)}" target="_blank" rel="noopener">Open Repo ↗</a>
    </div>
    ${repoObj.description ? `<div class="muted">${esc(repoObj.description)}</div>` : ""}
    <div class="muted">
      ${lc ? `Latest commit on <strong>${esc(repoObj.active_branch)}</strong>: <span class="mono">${esc(lc.short_sha)}</span> — ${esc(lc.subject)} (${esc(lc.author_name || lc.author_login || "Unknown")} · ${fmtTime(lc.date)}) <a href="${esc(lc.html_url)}" target="_blank" rel="noopener" style="color:var(--accent)">View ↗</a>`
        : `No commits yet on branch <strong>${esc(repoObj.active_branch)}</strong>.`}
    </div>`;
}

function renderGithubCommitsFromState() {
  const listEl = document.getElementById("ghCommitHistoryList");
  const lblEl = document.getElementById("ghHistoryBranchLabel");
  if (!listEl) return;
  const cfg = State.ghConfig || {};
  const owner = cfg.repo_owner || "";
  const repo = cfg.repo_name || "";
  const branch = cfg.branch || "main";
  if (lblEl) {
    lblEl.textContent = (owner && repo) ? `${owner}/${repo} · branch: ${branch}` : "Auto-synced with active repository & branch";
  }
  const commits = State.ghCommits || [];
  const cntBadge = document.getElementById("ghTabCommitsBadge");
  if (cntBadge) {
    cntBadge.textContent = String(commits.length);
    cntBadge.style.display = commits.length > 0 ? "inline-flex" : "none";
  }
  if (!commits.length) {
    listEl.innerHTML = `<div class="muted">${(owner && repo) ? `No commits found on branch "${esc(branch)}".` : "Connect a repository to view commit history."}</div>`;
    return;
  }
  listEl.innerHTML = commits.map(c => `
    <div class="gh-commit-row">
      <div class="gh-commit-main">
        <div class="gh-commit-msg">${esc(c.subject || c.message || "(no message)")}</div>
        <div class="gh-commit-meta">
          <span class="pill pill-blue mono">${esc(c.short_sha)}</span>
          <span class="pill pill-muted">${esc(c.branch || branch)}</span>
          <span>${esc(c.author_name || c.author_login || "Unknown")}</span>
          <span class="mono">${c.date ? fmtTime(c.date) : ""}</span>
        </div>
      </div>
      <a class="btn btn-ghost btn-xs" href="${esc(c.html_url)}" target="_blank" rel="noopener">GitHub ↗</a>
    </div>`).join("");
}

function applyUnifiedGithubPayload(r) {
  if (!r) return;
  if (r.detected) State.ghDetected = r.detected;
  if (r.config) {
    State.ghConfig = r.config;
    populateGithubForm(r.config);
  }
  if (Array.isArray(r.repositories)) {
    State.ghRepos = r.repositories;
    renderGithubRepoSelect();
  }
  if (Array.isArray(r.branches)) {
    const activeBr = (r.repository && r.repository.active_branch) || (r.config && r.config.branch) || "main";
    updateBranchDropdowns(r.branches, activeBr);
  }
  if (r.repository !== undefined) {
    State.ghRepoDetails = r.repository || null;
  }
  if (r.latest_commit !== undefined) {
    State.ghLatestCommit = r.latest_commit || null;
  }
  if (Array.isArray(r.commits)) {
    State.ghCommits = r.commits;
  }
  renderGithubRepoSummaryFromState();
  renderGithubCommitsFromState();
  if (State.ghConfig) updateGithubStatusUi(State.ghConfig);
}

function syncGhProjectDropdown() {
  const sel = document.getElementById("ghProjectSelect");
  if (!sel) return;
  const current = State.activeProjectId || sel.value;
  sel.innerHTML = State.projects.length
    ? State.projects.map(p => `<option value="${esc(p.id)}" ${p.id === current ? "selected" : ""}>${esc(p.name)} (${esc(p.language)})</option>`).join("")
    : `<option value="">No projects yet</option>`;
  if (current) sel.value = current;
}

async function syncUnifiedGithubState(options = {}) {
  syncGhProjectDropdown();
  const pid = options.project_id !== undefined
    ? options.project_id
    : ((document.getElementById("ghProjectSelect") && document.getElementById("ghProjectSelect").value) || State.activeProjectId || "");

  const payload = Object.assign({
    project_id: pid,
    auto_detect: options.auto_detect !== false,
    force_detect_repo: !!options.force_detect_repo,
    save: !!options.save
  }, options.overrides || {});

  const r = await api("POST", "/api/github/sync", payload);
  if (r && r.ok) {
    applyUnifiedGithubPayload(r);
  }
  return r;
}

async function loadUnifiedGithubWorkspace(forceDetect = false) {
  syncGhProjectDropdown();
  const btn = document.getElementById("btnGhAutoDetectSync");
  const orig = btn ? btn.textContent : "";
  if (btn) { btn.disabled = true; btn.textContent = "⏳ Syncing..."; }
  try {
    const [syncRes] = await Promise.all([
      syncUnifiedGithubState({ force_detect_repo: forceDetect, auto_detect: true }),
      loadGithubProjectFiles()
    ]);
    if (forceDetect && syncRes && syncRes.ok) {
      const cfg = syncRes.config || {};
      if (cfg.repo_owner && cfg.repo_name) {
        const src = syncRes.detected && syncRes.detected.source ? (" (" + describeAutoDetectSource(syncRes.detected.source) + ")") : "";
        toast(`Synced: ${cfg.repo_owner}/${cfg.repo_name} @ ${cfg.branch || "main"}${src}`);
      } else if (syncRes.warning) {
        toast(syncRes.warning);
      } else {
        toast("GitHub workspace synchronized");
      }
    }
  } finally {
    if (btn) { btn.disabled = false; btn.textContent = orig; }
  }
}

function parseGithubUrlInputs() {
  const urlVal = (document.getElementById("ghRepoUrl").value || "").trim();
  const m = urlVal.match(/^(?:(?:https?|ssh|git):\/\/(?:[^@\/\s]+@)?|(?:git@))?(?:www\.)?github\.com[:\/]([A-Za-z0-9_.-]+)\/([A-Za-z0-9_.-]+?)(?:\.git)?(?:\/.*)?$/i)
    || urlVal.match(/^([A-Za-z0-9_.-]+)\/([A-Za-z0-9_.-]+)$/);
  if (m) {
    const owner = m[1];
    const repo = m[2].replace(/\.git$/i, "");
    document.getElementById("ghRepoOwner").value = owner;
    document.getElementById("ghRepoName").value = repo;
    document.getElementById("ghRepoUrl").value = `https://github.com/${owner}/${repo}`;
    if (State.ghConfig) {
      State.ghConfig.repo_owner = owner;
      State.ghConfig.repo_name = repo;
      State.ghConfig.repo_url = `https://github.com/${owner}/${repo}`;
      updateGithubStatusUi(State.ghConfig);
    }
  }
}

function syncGithubUrlFromOwnerRepo() {
  let o = (document.getElementById("ghRepoOwner").value || "").trim();
  let n = (document.getElementById("ghRepoName").value || "").trim();
  // Support typing "owner/repo" directly into Repo Name
  if (n.includes("/")) {
    const parts = n.split("/").filter(Boolean);
    if (parts.length >= 2) {
      o = parts[parts.length - 2];
      n = parts[parts.length - 1].replace(/\.git$/i, "");
      document.getElementById("ghRepoOwner").value = o;
      document.getElementById("ghRepoName").value = n;
    }
  }
  if (o && n) {
    document.getElementById("ghRepoUrl").value = `https://github.com/${o}/${n}`;
  }
  if (State.ghConfig) {
    State.ghConfig.repo_owner = o;
    State.ghConfig.repo_name = n;
    updateGithubStatusUi(State.ghConfig);
  }
}

async function saveGithubConfig() {
  const btn = document.getElementById("btnGhSaveConfig");
  const orig = btn.textContent;
  btn.disabled = true;
  btn.textContent = "⏳ Saving & Syncing...";
  try {
    parseGithubUrlInputs();
    const pid = (document.getElementById("ghProjectSelect").value || State.activeProjectId || "").trim();
    const r = await syncUnifiedGithubState({
      save: true,
      auto_detect: true,
      project_id: pid,
      overrides: {
        github_username: document.getElementById("ghUsername").value.trim(),
        access_token: document.getElementById("ghToken").value.trim(),
        repo_owner: document.getElementById("ghRepoOwner").value.trim(),
        repo_name: document.getElementById("ghRepoName").value.trim(),
        repo_url: document.getElementById("ghRepoUrl").value.trim(),
        branch: document.getElementById("ghBranch").value.trim() || "main",
        default_commit_message: document.getElementById("ghDefaultMsg").value.trim(),
        author_name: document.getElementById("ghAuthorName").value.trim(),
        author_email: document.getElementById("ghAuthorEmail").value.trim()
      }
    });
    if (r && r.ok && r.config) {
      document.getElementById("ghCommitMessage").value = r.config.default_commit_message || "";
      const target = (r.config.repo_owner && r.config.repo_name) ? ` (${r.config.repo_owner}/${r.config.repo_name})` : "";
      toast("GitHub saved & synchronized" + target);
    } else {
      toast((r && r.error) || "Failed to save GitHub configuration");
    }
  } finally {
    btn.disabled = false;
    btn.textContent = orig;
  }
}

async function testGithubConnection() {
  const btn = document.getElementById("btnGhTestConnection");
  const box = document.getElementById("ghTestResultBox");
  const orig = btn.textContent;
  btn.disabled = true;
  btn.textContent = "⏳ Testing...";
  box.style.display = "flex";
  box.className = "gh-test-result mt-12";
  box.innerHTML = `<div class="muted">Contacting GitHub API to verify token, user, auto-detected repository, and branch...</div>`;

  try {
    const pid = (document.getElementById("ghProjectSelect").value || State.activeProjectId || "").trim();
    const payload = {
      project_id: pid,
      access_token: document.getElementById("ghToken").value.trim(),
      repo_owner: document.getElementById("ghRepoOwner").value.trim(),
      repo_name: document.getElementById("ghRepoName").value.trim(),
      repo_url: document.getElementById("ghRepoUrl").value.trim(),
      branch: document.getElementById("ghBranch").value.trim() || "main"
    };
    const r = await api("POST", "/api/github/test", payload);
    const checks = r.checks || [];
    if (r.authenticated_username) document.getElementById("ghUsername").value = r.authenticated_username;
    if (r.repo_owner) document.getElementById("ghRepoOwner").value = r.repo_owner;
    if (r.repo_name) document.getElementById("ghRepoName").value = r.repo_name;
    syncGithubUrlFromOwnerRepo();

    box.className = "gh-test-result mt-12 " + (r.ok ? "ok" : "err");
    box.innerHTML = `
      <div class="card-head" style="margin-bottom:4px">
        <strong>${r.ok ? "✅ GitHub Connection Successful" : "❌ Connection Check Failed"}</strong>
        <span class="pill ${r.ok ? "pill-green" : "pill-red"}">${r.ok ? "VERIFIED" : esc(r.error_code || "FAILED")}</span>
      </div>
      ${checks.map(c => `
        <div class="gh-check-row">
          <span><strong>${c.ok ? "✓" : "✕"} ${esc(c.label)}</strong></span>
          <span class="muted">${esc(c.detail)}</span>
        </div>`).join("")}
      ${r.error ? `<div class="muted" style="color:var(--red)">${esc(r.error)}</div>` : ""}`;

    if (r.ok) {
      toast("GitHub connection verified (@" + (r.authenticated_username || "ok") + ")");
      // Immediately synchronize repos, branches, latest commit & history across the entire workspace
      await syncUnifiedGithubState({ project_id: pid, auto_detect: true });
    } else {
      toast(r.error || "GitHub connection test failed");
    }
  } finally {
    btn.disabled = false;
    btn.textContent = orig;
  }
}

async function disconnectGithub() {
  if (!confirm("Disconnect GitHub and securely remove your stored Personal Access Token?")) return;
  const r = await api("POST", "/api/github/disconnect", {});
  if (r.ok) {
    State.ghConfig = r.config || null;
    State.ghRepos = [];
    State.ghRepoDetails = null;
    State.ghBranches = [];
    State.ghLatestCommit = null;
    State.ghCommits = [];
    State.ghDetected = null;
    populateGithubForm(r.config || { connected: false, has_token: false, branch: "main" });
    document.getElementById("ghTestResultBox").style.display = "none";
    document.getElementById("ghRepoSummaryBox").style.display = "none";
    document.getElementById("ghRepoSelect").innerHTML = `<option value="">— Select an existing GitHub repository —</option>`;
    renderGithubCommitsFromState();
    toast("GitHub disconnected and credentials wiped");
  } else {
    toast(r.error || "Disconnect failed");
  }
}

async function loadGithubRepositories() {
  const btn = document.getElementById("btnGhLoadRepos");
  const orig = btn.textContent;
  btn.disabled = true;
  btn.textContent = "⏳ Loading...";
  try {
    const q = (document.getElementById("ghRepoSearch").value || "").trim();
    const r = await api("GET", "/api/github/repos" + (q ? ("?q=" + encodeURIComponent(q)) : ""));
    if (!r.ok) {
      toast(r.error || "Failed to load repositories");
      return;
    }
    State.ghRepos = r.repositories || [];
    renderGithubRepoSelect();
    toast(`Loaded ${State.ghRepos.length} GitHub repository(s)`);
  } finally {
    btn.disabled = false;
    btn.textContent = orig;
  }
}

function renderGithubRepoSelect() {
  const sel = document.getElementById("ghRepoSelect");
  if (!sel) return;
  const q = (document.getElementById("ghRepoSearch").value || "").trim().toLowerCase();
  const filtered = State.ghRepos.filter(r => !q || (r.full_name || "").toLowerCase().includes(q) || (r.description || "").toLowerCase().includes(q));
  const curFull = ((document.getElementById("ghRepoOwner").value || "").trim() + "/" + (document.getElementById("ghRepoName").value || "").trim()).toLowerCase();
  sel.innerHTML = `<option value="">— Select from ${filtered.length} repository(s) —</option>`
    + filtered.map(r => `<option value="${esc(r.full_name)}" ${r.full_name.toLowerCase() === curFull ? "selected" : ""}>${esc(r.full_name)} ${r.private ? "🔒" : "🌐"} (${esc(r.default_branch)})</option>`).join("");
}

function updateBranchDropdowns(branches, activeBranch) {
  State.ghBranches = branches || [];
  const names = new Set(["main", "master"]);
  for (const b of State.ghBranches) if (b.name) names.add(b.name);
  if (activeBranch) names.add(activeBranch);

  const switchSel = document.getElementById("ghBranchSwitchSelect");
  if (switchSel) {
    switchSel.innerHTML = Array.from(names).map(n =>
      `<option value="${esc(n)}" ${n === activeBranch ? "selected" : ""}>Branch: ${esc(n)}</option>`).join("");
  }
  const presetSel = document.getElementById("ghBranchPreset");
  if (presetSel) {
    presetSel.innerHTML = Array.from(names).map(n =>
      `<option value="${esc(n)}" ${n === activeBranch ? "selected" : ""}>${esc(n)}</option>`).join("")
      + `<option value="__custom__">Custom...</option>`;
  }
}

async function loadGithubRepoInfo(silent = false) {
  const owner = (document.getElementById("ghRepoOwner").value || "").trim();
  const repo = (document.getElementById("ghRepoName").value || "").trim();
  const branch = (document.getElementById("ghBranch").value || "main").trim();
  if (!owner || !repo) {
    if (!silent) toast("Enter or select a repository first");
    return;
  }
  const box = document.getElementById("ghRepoSummaryBox");
  box.style.display = "flex";
  box.innerHTML = `<div class="muted">Loading repository details for ${esc(owner)}/${esc(repo)}...</div>`;

  const r = await api("GET", `/api/github/repo?owner=${encodeURIComponent(owner)}&repo=${encodeURIComponent(repo)}&branch=${encodeURIComponent(branch)}`);
  if (!r.ok || !r.repository) {
    box.innerHTML = `<div class="muted" style="color:var(--red)">${esc(r.error || "Could not load repository info")}</div>`;
    if (!silent) toast(r.error || "Failed to load repository info");
    return;
  }
  const repoObj = r.repository;
  updateBranchDropdowns(r.branches || [], repoObj.active_branch || branch);
  const lc = r.latest_commit;
  box.innerHTML = `
    <div class="card-head" style="margin-bottom:2px">
      <div>
        <strong>${esc(repoObj.full_name)}</strong>
        <span class="pill ${repoObj.private ? "pill-amber" : "pill-blue"}" style="margin-left:6px">${repoObj.private ? "Private" : "Public"}</span>
        <span class="pill pill-green" style="margin-left:4px">Default: ${esc(repoObj.default_branch)}</span>
      </div>
      <a class="btn btn-ghost btn-xs" href="${esc(repoObj.html_url)}" target="_blank" rel="noopener">Open Repo ↗</a>
    </div>
    ${repoObj.description ? `<div class="muted">${esc(repoObj.description)}</div>` : ""}
    <div class="muted">
      ${lc ? `Latest commit on <strong>${esc(repoObj.active_branch)}</strong>: <span class="mono">${esc(lc.short_sha)}</span> — ${esc(lc.subject)} (${esc(lc.author_name || lc.author_login || "Unknown")} · ${fmtTime(lc.date)}) <a href="${esc(lc.html_url)}" target="_blank" rel="noopener" style="color:var(--accent)">View ↗</a>`
        : `No commits yet on branch <strong>${esc(repoObj.active_branch)}</strong>.`}
    </div>`;
}

async function loadGithubCommits(silent = false) {
  const owner = (document.getElementById("ghRepoOwner").value || "").trim();
  const repo = (document.getElementById("ghRepoName").value || "").trim();
  const branch = (document.getElementById("ghBranch").value || "main").trim();
  const listEl = document.getElementById("ghCommitHistoryList");
  const lblEl = document.getElementById("ghHistoryBranchLabel");

  if (!owner || !repo) {
    if (!silent) toast("Select a repository first");
    return;
  }
  if (lblEl) lblEl.textContent = `${owner}/${repo} · branch: ${branch}`;
  listEl.innerHTML = `<div class="muted">Loading commit history...</div>`;

  const r = await api("GET", `/api/github/commits?owner=${encodeURIComponent(owner)}&repo=${encodeURIComponent(repo)}&branch=${encodeURIComponent(branch)}&per_page=25`);
  if (!r.ok) {
    listEl.innerHTML = `<div class="muted" style="color:var(--red)">${esc(r.error || "Could not load commits")}</div>`;
    if (!silent) toast(r.error || "Failed to load commit history");
    return;
  }
  const commits = r.commits || [];
  if (!commits.length) {
    listEl.innerHTML = `<div class="muted">No commits found on branch "${esc(branch)}".</div>`;
    return;
  }
  listEl.innerHTML = commits.map(c => `
    <div class="gh-commit-row">
      <div class="gh-commit-main">
        <div class="gh-commit-msg">${esc(c.subject || c.message || "(no message)")}</div>
        <div class="gh-commit-meta">
          <span class="pill pill-blue mono">${esc(c.short_sha)}</span>
          <span class="pill pill-muted">${esc(c.branch || branch)}</span>
          <span>${esc(c.author_name || c.author_login || "Unknown")}</span>
          <span class="mono">${c.date ? fmtTime(c.date) : ""}</span>
        </div>
      </div>
      <a class="btn btn-ghost btn-xs" href="${esc(c.html_url)}" target="_blank" rel="noopener">GitHub ↗</a>
    </div>`).join("");
}

async function loadGithubProjectFiles() {
  syncGhProjectDropdown();
  const pid = (document.getElementById("ghProjectSelect").value || State.activeProjectId || "").trim();
  const sub = document.getElementById("ghPushProjectSubtitle");
  const listEl = document.getElementById("ghFilePickerList");
  if (!pid) {
    State.ghProjectFiles = [];
    State.ghStagedPaths = new Set();
    State.ghStageAllActive = false;
    if (sub) sub.textContent = "Create or select a project first to commit files.";
    listEl.innerHTML = `<div class="muted">No project selected.</div>`;
    updateGhStagedSummary();
    return;
  }
  const proj = State.projects.find(p => p.id === pid);
  if (sub && proj) sub.textContent = `Project: ${proj.name} (${proj.package_name})`;
  listEl.innerHTML = `<div class="muted">Scanning all project files...</div>`;

  const r = await api("GET", `/api/projects/${encodeURIComponent(pid)}/git-files`);
  if (!r.ok) {
    listEl.innerHTML = `<div class="muted" style="color:var(--red)">${esc(r.error || "Could not load project files")}</div>`;
    return;
  }
  State.ghProjectFiles = r.files || [];
  const validFiles = new Set(State.ghProjectFiles.filter(f => f.type === "file").map(f => f.path));
  for (const p of Array.from(State.ghStagedPaths)) {
    if (!validFiles.has(p)) State.ghStagedPaths.delete(p);
  }
  renderGhFilePicker();
  updateGhStagedSummary();
}

function renderGhFilePicker() {
  const listEl = document.getElementById("ghFilePickerList");
  if (!listEl) return;
  const q = (document.getElementById("ghFileFilter").value || "").trim().toLowerCase();
  const entries = State.ghProjectFiles.filter(f => !q || f.path.toLowerCase().includes(q));
  if (!entries.length) {
    listEl.innerHTML = `<div class="muted">No matching project files.</div>`;
    return;
  }

  const MAX_DOM_ROWS = 400;
  const shown = entries.slice(0, MAX_DOM_ROWS);
  const fileEntries = State.ghProjectFiles.filter(f => f.type === "file");

  listEl.innerHTML = shown.map(e => {
    if (e.type === "dir") {
      const pfx = e.path + "/";
      const under = fileEntries.filter(f => f.path.startsWith(pfx));
      const stagedUnder = under.filter(f => State.ghStagedPaths.has(f.path)).length;
      const allChecked = under.length > 0 && stagedUnder === under.length;
      return `
        <label class="gh-picker-row">
          <span class="gh-picker-left">
            <input type="checkbox" ${allChecked ? "checked" : ""} data-gh-folder="${esc(e.path)}" onchange="toggleGhFolderStage(this.dataset.ghFolder, this.checked)" />
            <span class="gh-picker-path gh-picker-folder">📁 ${esc(e.path)}/</span>
          </span>
          <span class="muted mono">${stagedUnder}/${under.length}</span>
        </label>`;
    }
    const checked = State.ghStagedPaths.has(e.path);
    const overMax = e.size > GH_MAX_FILE_BYTES;
    const overWarn = !overMax && e.size > GH_FILE_WARN_BYTES;
    const sizeBadge = overMax
      ? `<span class="pill pill-red">${fmtBytes(e.size)} &gt; 100 MiB</span>`
      : (overWarn ? `<span class="pill pill-amber">${fmtBytes(e.size)}</span>` : `<span class="muted mono">${fmtBytes(e.size)}</span>`);
    return `
      <label class="gh-picker-row">
        <span class="gh-picker-left">
          <input type="checkbox" ${checked ? "checked" : ""} data-gh-file="${esc(e.path)}" onchange="toggleGhFileStage(this.dataset.ghFile, this.checked)" />
          <span class="gh-picker-path mono">📄 ${esc(e.path)}</span>
        </span>
        ${sizeBadge}
      </label>`;
  }).join("") + (entries.length > MAX_DOM_ROWS
    ? `<div class="muted" style="padding:6px 4px">Showing ${MAX_DOM_ROWS} of ${entries.length} entries — use Filter to inspect specific files or click <strong>Stage All Files</strong> to stage every file without limit.</div>`
    : "");
}

function toggleGhFileStage(path, checked) {
  if (checked) State.ghStagedPaths.add(path);
  else {
    State.ghStagedPaths.delete(path);
    State.ghStageAllActive = false;
  }
  updateGhStagedSummary();
}

function toggleGhFolderStage(folderPath, checked) {
  const pfx = folderPath + "/";
  for (const f of State.ghProjectFiles) {
    if (f.type === "file" && f.path.startsWith(pfx)) {
      if (checked) State.ghStagedPaths.add(f.path);
      else State.ghStagedPaths.delete(f.path);
    }
  }
  if (!checked) State.ghStageAllActive = false;
  renderGhFilePicker();
  updateGhStagedSummary();
}

function stageAllGhFiles() {
  State.ghStagedPaths = new Set();
  for (const f of State.ghProjectFiles) {
    if (f.type === "file") State.ghStagedPaths.add(f.path);
  }
  State.ghStageAllActive = true;
  renderGhFilePicker();
  updateGhStagedSummary();
  toast(`Staged all ${State.ghStagedPaths.size.toLocaleString()} project files`);
}

function clearAllGhStaged() {
  State.ghStagedPaths = new Set();
  State.ghStageAllActive = false;
  renderGhFilePicker();
  updateGhStagedSummary();
}

function updateGhStagedSummary() {
  const pill = document.getElementById("ghStagedSummaryPill");
  const prev = document.getElementById("ghStagedPreviewList");
  const fileMap = new Map();
  for (const f of State.ghProjectFiles) {
    if (f.type === "file") fileMap.set(f.path, f.size || 0);
  }
  let totalBytes = 0;
  let overLimitCount = 0;
  const stagedArr = [];
  for (const p of State.ghStagedPaths) {
    const sz = fileMap.get(p) || 0;
    totalBytes += sz;
    if (sz > GH_MAX_FILE_BYTES) overLimitCount++;
    stagedArr.push({ path: p, size: sz });
  }
  const overPush = totalBytes > GH_MAX_PUSH_BYTES;
  if (pill) {
    pill.textContent = `${stagedArr.length.toLocaleString()} files · ${fmtBytes(totalBytes)}`;
    pill.className = "pill mono " + ((overLimitCount > 0 || overPush) ? "pill-red" : "pill-blue");
  }
  const tabStaged = document.getElementById("ghTabStagedBadge");
  if (tabStaged) {
    tabStaged.textContent = stagedArr.length.toLocaleString();
    tabStaged.style.display = stagedArr.length > 0 ? "inline-flex" : "none";
  }
  if (prev) {
    if (!stagedArr.length) {
      prev.innerHTML = `<div class="muted">No files staged yet.</div>`;
    } else {
      const MAX_PREVIEW = 200;
      prev.innerHTML = stagedArr.slice(0, MAX_PREVIEW).map(it => `
        <div class="list-row" style="padding:5px 0">
          <div class="mono" style="font-size:11.5px">${esc(it.path)}</div>
          <div class="toolbar-row">
            <span class="muted mono">${fmtBytes(it.size)}</span>
            <button type="button" class="btn btn-ghost btn-xs" data-rm-path="${esc(it.path)}" onclick="toggleGhFileStage(this.dataset.rmPath, false); renderGhFilePicker();">✕</button>
          </div>
        </div>`).join("") + (stagedArr.length > MAX_PREVIEW
          ? `<div class="muted" style="padding:6px 0">+ ${(stagedArr.length - MAX_PREVIEW).toLocaleString()} more staged file(s) ready to commit.</div>`
          : "");
    }
  }
}

function renderGhPushProgress(phase, pct, msg, done, total) {
  const box = document.getElementById("ghPushProgressBox");
  const bar = document.getElementById("ghPushProgressBar");
  const phEl = document.getElementById("ghPushProgressPhase");
  const detEl = document.getElementById("ghPushProgressDetail");
  if (!box) return;
  box.style.display = "block";
  if (bar) bar.style.width = Math.max(0, Math.min(100, pct || 0)) + "%";
  if (phEl) phEl.textContent = phase || "Pushing...";
  if (detEl) detEl.textContent = msg || (total ? `${done}/${total} files` : "");
}

async function commitAndPushToGithub() {
  const pid = (document.getElementById("ghProjectSelect").value || State.activeProjectId || "").trim();
  if (!pid) return toast("Select a project first");
  if (State.ghStagedPaths.size === 0 && !State.ghStageAllActive) {
    return toast("Stage at least one file or click Stage All Files first");
  }
  const owner = (document.getElementById("ghRepoOwner").value || "").trim();
  const repo = (document.getElementById("ghRepoName").value || "").trim();
  const branch = (document.getElementById("ghPushBranch").value || document.getElementById("ghBranch").value || "main").trim();
  const message = (document.getElementById("ghCommitMessage").value || document.getElementById("ghDefaultMsg").value || "Update project files").trim();
  if (!owner || !repo) return toast("Configure GitHub repository owner and name first");

  const btn = document.getElementById("btnGhCommitPush");
  const resBox = document.getElementById("ghCommitResultBox");
  btn.disabled = true;
  btn.textContent = "⏳ Committing & Pushing...";
  resBox.style.display = "none";
  renderGhPushProgress("PREPARING", 3, "Starting GitHub commit & push...", 0, State.ghStagedPaths.size);

  const payload = {
    project_id: pid,
    repo_owner: owner,
    repo_name: repo,
    branch,
    commit_message: message,
    author_name: (document.getElementById("ghAuthorName").value || "").trim(),
    author_email: (document.getElementById("ghAuthorEmail").value || "").trim(),
    create_branch_if_missing: !!document.getElementById("ghCreateBranchCheck").checked
  };
  if (State.ghStageAllActive) {
    payload.stage_all = true;
  } else {
    payload.files = Array.from(State.ghStagedPaths);
  }

  const startRes = await api("POST", "/api/github/commit", payload);
  if (!startRes.ok || !startRes.push_job_id) {
    btn.disabled = false;
    btn.textContent = "🚀 Commit & Push to GitHub";
    renderGhPushProgress("FAILED", 0, startRes.error || "Push failed", 0, 0);
    resBox.style.display = "block";
    resBox.innerHTML = `<div class="www-box"><div class="www-head"><strong>❌ Commit Failed</strong></div><div class="www-pre">${esc(startRes.error || "Unknown error")}</div></div>`;
    return toast(startRes.error || "Commit & push failed");
  }

  State.ghActivePushJobId = startRes.push_job_id;
  if (State.ghPushPollTimer) clearInterval(State.ghPushPollTimer);
  State.ghPushPollTimer = setInterval(async () => {
    const jr = await api("GET", `/api/github/push-jobs/${encodeURIComponent(State.ghActivePushJobId)}`);
    if (!jr) return;
    renderGhPushProgress(jr.phase, jr.progress, jr.message, jr.files_done, jr.files_total);
    if (jr.status === "SUCCESS" || jr.status === "FAILED") {
      clearInterval(State.ghPushPollTimer);
      State.ghPushPollTimer = null;
      btn.disabled = false;
      btn.textContent = "🚀 Commit & Push to GitHub";
      resBox.style.display = "block";
      if (jr.status === "SUCCESS") {
        const warns = (jr.warnings || []).length
          ? `<div class="muted mt-8" style="color:var(--amber)">⚠ ${jr.warnings.map(w => esc(w)).join("<br/>")}</div>`
          : "";
        const transportLabel = jr.transport === "native_git_packfile" ? "⚡ Native Git Packfile" : "⚡ Fast Parallel REST";
        const elapsedSec = jr.elapsed_ms ? ((jr.elapsed_ms / 1000).toFixed(1) + "s") : "";
        const skipped = Number(jr.files_skipped_unchanged || 0);
        const skippedNote = skipped > 0 ? ` · ${skipped.toLocaleString()} unchanged skipped` : "";
        const titleText = jr.already_up_to_date
          ? `✅ Already Up to Date on ${esc(jr.repo_full_name)} (${esc(jr.branch)})`
          : `✅ Committed &amp; Pushed to ${esc(jr.repo_full_name)} (${esc(jr.branch)})`;
        resBox.innerHTML = `
          <div class="banner">
            <div class="card-head" style="margin-bottom:4px">
              <strong>${titleText}</strong>
              <div class="toolbar-row">
                <span class="pill pill-green">${transportLabel}${elapsedSec ? (" · " + elapsedSec) : ""}</span>
                <a class="btn btn-primary btn-xs" href="${esc(jr.commit_url)}" target="_blank" rel="noopener">View Commit on GitHub ↗</a>
              </div>
            </div>
            <div class="muted mono">SHA: ${esc(jr.commit_sha)} · ${Number(jr.files_committed || 0).toLocaleString()} changed${skippedNote} · ${fmtBytes(jr.total_bytes || 0)}</div>
            ${warns}
          </div>`;
        toast(jr.already_up_to_date ? "Already up to date with GitHub!" : ("Pushed commit " + (jr.short_sha || "") + " in " + (elapsedSec || "seconds") + "!"));
        await syncUnifiedGithubState({ project_id: pid, auto_detect: false });
      } else {
        resBox.innerHTML = `
          <div class="www-box">
            <div class="www-head"><strong>❌ Push Failed (${esc(jr.error_code || "ERROR")})</strong></div>
            <div class="www-pre">${esc(jr.error || "Commit failed")}</div>
          </div>`;
        toast(jr.error || "GitHub push failed");
      }
    }
  }, 600);
}

function applyTheme(theme) {
  const preset = theme === "light" ? THEME_PRESETS.silver_light : THEME_PRESETS.silver_cyan;
  const cur = loadStoredThemeColors();
  applyCustomThemeColors({
    theme: preset.theme,
    bg: preset.bg,
    line: cur.line || preset.line,
    border: cur.border || preset.border,
    glow: cur.glow ?? preset.glow
  }, false);
}

function statusPillClass(st) {
  const s = String(st || "").toUpperCase();
  if (s === "SUCCESS" || s === "COMPLETED" || s === "READY_TO_BUILD" || s === "VERIFIED") return "pill-green";
  if (s === "FAILED" || s === "CORRUPTED" || s === "CANCELLED") return "pill-red";
  if (s.includes("DOWNLOAD") || s.includes("COMPIL") || s.includes("VERIFY")) return "pill-amber";
  return "pill-blue";
}

// ============================================================================
// EVENT WIRING
// ============================================================================
document.addEventListener("DOMContentLoaded", async () => {
  // Prevent recursive Studio-inside-iframe boot (which would exhaust WebView's 6-socket pool)
  if (window.self !== window.top) {
    document.body.innerHTML = `<div style="padding:24px;font-family:sans-serif;color:#e2e8f0;background:#0f172a;min-height:100vh;display:flex;align-items:center;justify-content:center;text-align:center">GitForge Studio preview guard: nested studio iframe blocked.</div>`;
    return;
  }
  applyCustomThemeColors(loadStoredThemeColors(), false);

  document.querySelectorAll("[data-view]").forEach(b => b.addEventListener("click", () => UI.switchView(b.dataset.view)));
  document.getElementById("btnMenuToggle").onclick = (e) => {
    e.stopPropagation();
    setSidebarOpen(!State.sidebarOpen);
  };
  const sidebarBackdrop = document.getElementById("sidebarBackdrop");
  const closeSidebarOnBackdrop = (e) => {
    e.preventDefault();
    e.stopPropagation();
    setSidebarOpen(false);
  };
  sidebarBackdrop.addEventListener("pointerdown", closeSidebarOnBackdrop);
  sidebarBackdrop.addEventListener("click", closeSidebarOnBackdrop);
  const toggleTheme = () => {
    const next = document.documentElement.getAttribute("data-theme") === "dark" ? "light" : "dark";
    const preset = next === "light" ? THEME_PRESETS.silver_light : THEME_PRESETS.silver_cyan;
    const cur = loadStoredThemeColors();
    applyCustomThemeColors({
      theme: next,
      bg: preset.bg,
      line: cur.line || preset.line,
      border: cur.border || preset.border,
      glow: cur.glow ?? preset.glow
    }, true);
  };
  document.getElementById("btnThemeToggle").onclick = toggleTheme;
  document.getElementById("btnThemeToggleMobile").onclick = toggleTheme;
  document.getElementById("btnOpenTerminal").onclick = () => {
    if (window.AndroidApkBuilder && window.AndroidApkBuilder.openTermuxTerminal) window.AndroidApkBuilder.openTermuxTerminal();
  };
  document.getElementById("globalProjectSelect").onchange = (e) => {
    resetLivePreviewStateOnProjectSwitch();
    State.activeProjectId = e.target.value;
    State.activeFilePath = "";
    State.ideExpandedDirs = new Set();
    State.ghStagedPaths = new Set();
    State.ghStageAllActive = false;
    UI.switchView(State.view);
  };
  document.getElementById("btnQuickBuild").onclick = () => startBuild(false);

  // Projects actions
  document.getElementById("btnNewProject").onclick = () => UI.openCreateProjectModal();
  document.getElementById("btnConfirmCreateProject").onclick = async () => {
    const r = await api("POST", "/api/projects", {
      name: document.getElementById("npName").value || "My Android App",
      package_name: document.getElementById("npPkg").value,
      language: document.getElementById("npLang").value,
      ui_framework: document.getElementById("npUi").value,
      configuration: {
        compile_sdk: Number(document.getElementById("npSdk").value || 35),
        target_sdk: Number(document.getElementById("npSdk").value || 35),
        java_version: document.getElementById("npJava").value
      }
    });
    if (r.ok && r.project) {
      State.activeProjectId = r.project.id;
      UI.closeModal("createProjectModal");
      await loadProjects();
      toast("Created project: " + r.project.name);
    } else toast(r.error || "Create failed");
  };

  document.getElementById("btnImportZip").onclick = () => document.getElementById("hiddenZipInput").click();
  document.getElementById("hiddenZipInput").onchange = (e) => {
    const file = e.target.files[0];
    if (!file) return;
    const reader = new FileReader();
    reader.onload = async () => {
      const b64 = String(reader.result).split(",")[1] || "";
      const r = await api("POST", "/api/projects/import-zip", { name: file.name.replace(/\.zip$/i, ""), zip_base64: b64 });
      if (r.ok && r.project) { State.activeProjectId = r.project.id; await loadProjects(); toast("Imported ZIP project!"); }
      else toast(r.error || "ZIP import failed");
    };
    reader.readAsDataURL(file);
  };
  document.getElementById("btnImportGit").onclick = async () => {
    const url = prompt("Enter HTTPS or SSH Git repository URL:");
    if (!url) return;
    const name = prompt("Project name:", "GitAndroidApp") || "GitAndroidApp";
    toast("Cloning Git repository...");
    const r = await api("POST", "/api/projects/import-git", { name, git_url: url });
    if (r.ok && r.project) { State.activeProjectId = r.project.id; await loadProjects(); toast("Imported Git repo!"); }
    else toast(r.error || "Git import failed");
  };

  // Live Real App Preview Event Wiring (Auto-Loaded 9:16 Inline Sandbox + Full Screen)
  document.getElementById("btnLpFullscreen").onclick = toggleInlineSandboxFullscreen;
  document.getElementById("btnLpInstallOrLaunch").onclick = () => handleLivePreviewInstallOrLaunch(false);
  document.getElementById("btnLpSplitLaunch").onclick = () => handleLivePreviewInstallOrLaunch(true);
  document.getElementById("btnLpBuildReload").onclick = () => triggerLivePreviewBuildAndReload(true);
  document.getElementById("btnLpResetSandbox").onclick = resetLivePreviewSandboxData;
  document.getElementById("lpScreenSelect").onchange = (e) => {
    State.lpSelectedScreen = e.target.value;
    renderLivePreviewViewport(true);
    logLivePreviewEvent("Switched preview screen -> " + e.target.value);
  };
  document.getElementById("lpDevicePreset").onchange = (e) => {
    State.lpDevicePreset = e.target.value;
    applyLivePreviewFrameStyle();
    scheduleInlineSandboxBoundsSync();
  };
  document.getElementById("btnLpRotate").onclick = () => {
    State.lpLandscape = !State.lpLandscape;
    applyLivePreviewFrameStyle();
    scheduleInlineSandboxBoundsSync();
  };
  document.getElementById("btnLpThemeToggle").onclick = () => {
    State.lpAppLight = !State.lpAppLight;
    applyLivePreviewFrameStyle();
  };
  document.getElementById("btnLpAutoSync").onclick = function () {
    State.lpAutoSync = !State.lpAutoSync;
    this.classList.toggle("active-toggle", State.lpAutoSync);
    this.textContent = State.lpAutoSync ? "● Live" : "○ Paused";
    if (State.lpAutoSync) ensureLivePreviewAutoSync();
    else stopLivePreviewAutoSync();
  };
  document.getElementById("btnLpRefreshNow").onclick = () => {
    loadLivePreview(false, true);
    toast("Live Preview reloaded");
  };
  document.getElementById("btnLpNavBack").onclick = () => {
    if (window.AndroidApkBuilder && typeof window.AndroidApkBuilder.inlineSandboxGoBack === "function") {
      window.AndroidApkBuilder.inlineSandboxGoBack();
    }
    logLivePreviewEvent("App Back pressed");
  };
  document.getElementById("btnLpNavHome").onclick = () => {
    if (window.AndroidApkBuilder && typeof window.AndroidApkBuilder.inlineSandboxRestart === "function") {
      window.AndroidApkBuilder.inlineSandboxRestart();
    } else {
      renderLivePreviewViewport(true);
    }
    logLivePreviewEvent("Restarted live app");
  };
  document.getElementById("btnLpNavRecents").onclick = toggleInlineSandboxFullscreen;

  // Keep embedded 9:16 native sandbox synced with scroll & viewport resize
  const lpMainScroll = document.getElementById("mainContent");
  if (lpMainScroll) {
    lpMainScroll.addEventListener("scroll", scheduleInlineSandboxBoundsSync, { passive: true });
  }
  window.addEventListener("scroll", scheduleInlineSandboxBoundsSync, { passive: true });
  window.addEventListener("resize", scheduleInlineSandboxBoundsSync);
  const lpVpObsTarget = document.getElementById("lpAppViewport");
  if (lpVpObsTarget && typeof ResizeObserver === "function") {
    new ResizeObserver(scheduleInlineSandboxBoundsSync).observe(lpVpObsTarget);
  }
  document.getElementById("btnLpAdbHotInstall").onclick = runAdbSilentInstallAndLaunch;
  document.getElementById("btnLpAppInfo").onclick = () => {
    const pkg = State.lpData && State.lpData.package_name;
    if (!pkg) return toast("No package detected");
    if (window.AndroidApkBuilder && window.AndroidApkBuilder.openAppSystemSettings) {
      window.AndroidApkBuilder.openAppSystemSettings(pkg);
    } else toast("App Info requires running on Android device");
  };
  document.getElementById("btnLpUninstall").onclick = () => {
    const pkg = State.lpData && State.lpData.package_name;
    if (!pkg) return toast("No package detected");
    if (window.AndroidApkBuilder && window.AndroidApkBuilder.uninstallApp) {
      window.AndroidApkBuilder.uninstallApp(pkg);
    } else toast("Uninstall requires running on Android device");
  };
  document.getElementById("btnLpRefreshLogcat").onclick = refreshLivePreviewLogcat;
  document.getElementById("btnLpClearLogcat").onclick = () => {
    State.lpRuntimeEvents = [];
    document.getElementById("lpRuntimeLogPre").textContent = "Cleared.";
  };

  // Code Editor — Containerless Flow, 2D Scroll, Pinch Zoom & Compact Search Toggle
  initIdePinchAndScroll();
  applyIdeZoomStyle(State.ideFontSize, false);
  const ta = document.getElementById("ideTextarea");
  ta.addEventListener("input", () => {
    updateLineNumbers();
    document.getElementById("ideSaveStatus").textContent = "Unsaved changes...";
    clearTimeout(State.autosaveTimer);
    State.autosaveTimer = setTimeout(() => saveIdeFile(true), 1200);
  });
  document.getElementById("btnIdeZoomIn").onclick = () => applyIdeZoomStyle(State.ideFontSize + 1.5, true);
  document.getElementById("btnIdeZoomOut").onclick = () => applyIdeZoomStyle(State.ideFontSize - 1.5, true);
  document.getElementById("btnIdeZoomReset").onclick = () => {
    applyIdeZoomStyle(State.ideBaseFontSize, true);
    toast("Zoom reset to 100%");
  };
  document.getElementById("btnIdeToggleSearch").onclick = function () {
    const bar = document.getElementById("ideSearchBar");
    const open = bar.style.display === "none";
    bar.style.display = open ? "flex" : "none";
    this.setAttribute("aria-expanded", String(open));
    if (open) document.getElementById("ideSearchQuery").focus();
    setTimeout(syncIdeCanvasMetrics, 50);
  };
  document.getElementById("btnIdeSave").onclick = () => saveIdeFile(false);
  const createIdeFileAction = async () => {
    const p = getActiveProject();
    if (!p) return toast("Select a project first");
    const rel = prompt("New relative file path:", "app/src/main/java/NewHelper.kt");
    if (!rel) return;
    const r = await api("POST", `/api/projects/${p.id}/file`, { path: rel, content: "// " + rel + "\n" });
    if (r.ok) { await loadFileExplorer(); openIdeFile(rel, true); }
    else toast(r.error || "Could not create file");
  };
  document.getElementById("btnIdeNewFile").onclick = createIdeFileAction;
  document.getElementById("btnIdeDrawerNewFile").onclick = createIdeFileAction;

  // Separate Top-Right Project Files Drawer Controls
  document.getElementById("btnIdeFilesDrawer").onclick = (e) => {
    e.stopPropagation();
    const next = !State.ideDrawerOpen;
    if (next) loadFileExplorer();
    setIdeFilesDrawerOpen(next);
  };
  document.getElementById("btnCloseIdeDrawer").onclick = () => setIdeFilesDrawerOpen(false);
  const ideDrawerBackdrop = document.getElementById("ideDrawerBackdrop");
  const closeIdeDrawerOnBackdrop = (e) => {
    e.preventDefault();
    e.stopPropagation();
    setIdeFilesDrawerOpen(false);
  };
  ideDrawerBackdrop.addEventListener("pointerdown", closeIdeDrawerOnBackdrop);
  ideDrawerBackdrop.addEventListener("click", closeIdeDrawerOnBackdrop);
  document.getElementById("btnIdeRefreshFiles").onclick = async () => {
    await loadFileExplorer();
    toast("Project files refreshed");
  };
  document.getElementById("ideTreeFilter").oninput = (e) => {
    State.ideTreeFilter = e.target.value || "";
    renderIdeFileTree();
  };
  document.getElementById("btnIdeExpandAll").onclick = () => {
    const allDirs = [];
    collectAllFolderPaths(buildIdeFolderTree(State.ideFiles), allDirs);
    State.ideExpandedDirs = new Set(allDirs);
    renderIdeFileTree();
  };
  document.getElementById("btnIdeCollapseAll").onclick = () => {
    State.ideExpandedDirs = new Set();
    renderIdeFileTree();
  };
  // Universal tap-outside auto-close guard for all drawers & modal backdrops
  document.addEventListener("pointerdown", (e) => {
    const target = e.target;
    if (State.sidebarOpen) {
      const sidebar = document.getElementById("sidebar");
      const menuBtn = document.getElementById("btnMenuToggle");
      if (sidebar && !sidebar.contains(target) && (!menuBtn || !menuBtn.contains(target))) {
        setSidebarOpen(false);
      }
    }
    if (State.ideDrawerOpen) {
      const ideDrawer = document.getElementById("ideFilesDrawer");
      const ideBtn = document.getElementById("btnIdeFilesDrawer");
      if (ideDrawer && !ideDrawer.contains(target) && (!ideBtn || !ideBtn.contains(target))) {
        setIdeFilesDrawerOpen(false);
      }
    }
  }, true);

  const createModal = document.getElementById("createProjectModal");
  if (createModal) {
    createModal.addEventListener("pointerdown", (e) => {
      if (e.target === createModal) UI.closeModal("createProjectModal");
    });
  }

  window.addEventListener("resize", () => {
    if (window.innerWidth > 820 && State.sidebarOpen) setSidebarOpen(false);
  });

  document.addEventListener("keydown", (e) => {
    if (e.key === "Escape") {
      if (State.ideDrawerOpen) setIdeFilesDrawerOpen(false);
      if (State.sidebarOpen) setSidebarOpen(false);
      if (createModal && createModal.style.display !== "none") UI.closeModal("createProjectModal");
    }
  });
  document.getElementById("btnIdeSearch").onclick = async () => {
    const p = getActiveProject();
    if (!p) return;
    const q = document.getElementById("ideSearchQuery").value;
    const r = await api("POST", `/api/projects/${p.id}/search`, { query: q });
    document.getElementById("ideSearchResults").innerHTML = (r.hits || []).map(h =>
      `<div class="tree-row" onclick="openIdeFile('${esc(h.path)}')">${esc(h.path)}:${h.line} — ${esc(h.preview)}</div>`).join("") || `<div class="muted mt-8">No matches</div>`;
  };
  document.getElementById("btnIdeReplace").onclick = async () => {
    const p = getActiveProject();
    if (!p) return;
    const q = document.getElementById("ideSearchQuery").value;
    const rep = document.getElementById("ideReplaceText").value;
    if (!q || !confirm(`Replace all occurrences of "${q}" with "${rep}" across project?`)) return;
    const r = await api("POST", `/api/projects/${p.id}/search`, { query: q, replace: rep });
    toast("Replaced in " + (r.hits || []).length + " line(s)");
    if (State.activeFilePath) openIdeFile(State.activeFilePath);
  };

  // Build Center
  document.getElementById("btnAnalyzeReqs").onclick = analyzeRequirementsOnly;
  document.getElementById("btnStartBuild").onclick = () => startBuild(false);
  document.getElementById("btnStopGradleDaemon").onclick = stopWarmGradleDaemon;
  document.getElementById("chkTurboWarmDaemon").onchange = saveQuickTurboToggles;
  document.getElementById("chkTurboHotAssets").onchange = saveQuickTurboToggles;
  document.getElementById("btnRetryWithGradle").onclick = () => {
    const modeSel = document.getElementById("buildExecModeSelect");
    if (modeSel) modeSel.value = "gradle";
    startBuild(true);
  };
  document.getElementById("buildScriptSelect").onchange = () => {
    const active = getSelectedBuildScriptObj();
    const argsInp = document.getElementById("buildScriptArgsInput");
    if (argsInp && active) argsInp.value = active.suggested_args || "";
    updateSelectedBuildScriptDetails();
  };
  document.getElementById("btnTrustBuildScript").onclick = trustAndUseSelectedBuildScript;
  document.getElementById("btnRevokeBuildScript").onclick = revokeSelectedBuildScriptTrust;
  document.getElementById("btnInspectBuildScript").onclick = async () => {
    const active = getSelectedBuildScriptObj();
    if (!active) return;
    UI.switchView("editor");
    await loadFileExplorer();
    await openIdeFile(active.path, false);
  };
  document.getElementById("btnCancelBuild").onclick = async () => {
    if (!State.activeBuildJobId) return;
    await api("POST", `/api/builds/${State.activeBuildJobId}/cancel`, {});
    toast("Build cancellation requested");
  };

  // Collapsible Preparation (Collapsed by Default)
  setBuildPrepCollapsed(true, false);
  const togglePrep = () => setBuildPrepCollapsed(!State.prepCollapsed, true);
  document.getElementById("buildPrepHeader").onclick = togglePrep;
  document.getElementById("buildPrepHeader").onkeydown = (e) => {
    if (e.key === "Enter" || e.key === " ") { e.preventDefault(); togglePrep(); }
  };

  // Collapsible History (Collapsed by Default — Shows Latest 1)
  setBuildHistoryCollapsed(true);
  const toggleHistory = () => setBuildHistoryCollapsed(!State.historyCollapsed);
  document.getElementById("buildHistoryHeader").onclick = toggleHistory;
  document.getElementById("buildHistoryHeader").onkeydown = (e) => {
    if (e.key === "Enter" || e.key === " ") { e.preventDefault(); toggleHistory(); }
  };
  const clearHistBtn = document.getElementById("btnClearBuildHistory");
  clearHistBtn.addEventListener("pointerdown", (e) => e.stopPropagation());
  clearHistBtn.onclick = clearAllBuildHistoryAndApks;

  // End-to-End Real-Time Build Logs & Direct "What Went Wrong" Copy
  const copyWhatWentWrongHandler = async (btnEl) => {
    let report = State.latestWhatWentWrong || extractWhatWentWrongClient(document.getElementById("buildLogsPre").textContent);
    if (!report && State.activeBuildJobId) {
      const r = await api("GET", `/api/builds/${State.activeBuildJobId}/logs`);
      if (r.ok) {
        report = (r.what_went_wrong && r.what_went_wrong.trim()) ? r.what_went_wrong : extractWhatWentWrongClient(r.logs || "");
      }
    }
    if (!report) {
      return toast("No errors / What Went Wrong block detected in current build log");
    }
    await copyTextToClipboard(report, "What Went Wrong", btnEl);
  };
  document.getElementById("btnCopyWhatWentWrong").onclick = function () { copyWhatWentWrongHandler(this); };

  document.getElementById("btnCopyFullLog").onclick = async function () {
    let text = document.getElementById("buildLogsPre").textContent || "";
    if (State.activeBuildJobId) {
      const r = await api("GET", `/api/builds/${State.activeBuildJobId}/logs`);
      if (r.ok && r.logs && r.logs.length > text.length) text = r.logs;
    }
    await copyTextToClipboard(text, "full build log", this);
  };

  document.getElementById("btnToggleLogWrap").onclick = function () {
    State.logWrap = !State.logWrap;
    document.getElementById("buildLogsPre").classList.toggle("wrap-on", State.logWrap);
    this.classList.toggle("active-toggle", State.logWrap);
  };

  document.getElementById("btnToggleLogExpand").onclick = function () {
    State.logExpanded = !State.logExpanded;
    document.getElementById("buildLogsCard").classList.toggle("expanded-console", State.logExpanded);
    this.textContent = State.logExpanded ? "Compact" : "Expand";
  };

  document.getElementById("btnClearBuildLog").onclick = () => {
    document.getElementById("buildLogsPre").textContent = "";
    updateBuildLogMeta("");
    updateWhatWentWrongPanel("");
  };

  document.getElementById("btnDiagnoseBuildLog").onclick = () => sendBuildFailureToAiAgent(false);
  document.getElementById("btnFixWithAi").onclick = () => sendBuildFailureToAiAgent(true);

  // Resource Manager
  document.getElementById("rmSearchInput").oninput = renderResourceTable;
  document.getElementById("btnRmRefresh").onclick = loadResourceManager;
  document.getElementById("btnRmCleanupPlan").onclick = async () => {
    const r = await api("POST", "/api/resources/cleanup-plan", { target_mb: 512 });
    if (r.ok && r.plan) {
      const b = document.getElementById("rmCleanupBanner");
      b.style.display = "block";
      b.textContent = `Recoverable: ${fmtBytes(r.plan.recoverable_bytes)} · Protected (pinned/active): ${r.plan.protected_count} · Candidates: ${(r.plan.recommended_removals || []).length}`;
    }
  };
  document.getElementById("btnRmRunCleanup").onclick = async () => {
    if (!confirm("Remove unused unpinned cached resources via LRU policy?")) return;
    const r = await api("POST", "/api/resources/cleanup", { target_mb: 512 });
    toast(r.ok ? `Removed ${r.removed_count} resource(s), reclaimed ${fmtBytes(r.reclaimed_bytes)}` : "Cleanup failed");
    loadResourceManager();
  };

  // PRoot Linux Distro Manager Event Wiring
  document.getElementById("btnProotOpenX11").onclick = openEmbeddedX11Display;
  document.getElementById("btnProotBootstrap").onclick = prootBootstrapTools;
  document.getElementById("btnProotStopX11").onclick = prootStopX11Daemons;
  document.getElementById("btnProotRefresh").onclick = () => { loadProotManager(false); toast("PRoot status refreshed"); };
  document.getElementById("btnProotInstallCustom").onclick = prootInstallCustomOci;
  document.getElementById("btnProotAllowUnrestricted").onclick = requestUnrestrictedBackgroundBuilds;
  document.getElementById("btnProotCopyPhantomFix").onclick = function () {
    copyTextToClipboard(
      "adb shell \"/system/bin/device_config set_sync_disabled_for_tests persistent; /system/bin/device_config put activity_manager max_phantom_processes 2147483647\"",
      "ADB Phantom Process fix", this
    );
  };
  document.querySelectorAll("[data-proot-filter]").forEach(btn => {
    btn.addEventListener("click", () => {
      State.prootFilter = btn.dataset.prootFilter || "all";
      document.querySelectorAll("[data-proot-filter]").forEach(b => b.classList.toggle("active", b === btn));
      if (State.prootData) renderProotDistrosAndApps(State.prootData);
    });
  });
  document.getElementById("prootSearchInput").addEventListener("input", (e) => {
    State.prootSearch = e.target.value || "";
    if (State.prootData) renderProotDistrosAndApps(State.prootData);
  });
  document.getElementById("prootDesktopSelect").onchange = function () { this._userTouched = true; };
  document.getElementById("prootGpuSelect").onchange = function () { this._userTouched = true; };
  document.getElementById("prootAppTargetSelect").onchange = (e) => {
    State.prootTargetAppDistro = e.target.value || "";
    loadProotManager(true);
  };
  document.getElementById("btnProotCancelTask").onclick = async () => {
    await api("POST", "/api/proot/cancel", {});
    toast("Cancelled active PRoot task");
  };
  document.getElementById("btnProotCopyLogs").onclick = function () {
    copyTextToClipboard(document.getElementById("prootConsolePre").textContent || "", "PRoot logs", this);
  };
  document.getElementById("btnProotClearLogs").onclick = async () => {
    await api("POST", "/api/proot/logs/clear", {});
    document.getElementById("prootConsolePre").textContent = "Logs cleared.";
  };

  // Keystores and Signing
  document.getElementById("btnRefreshSigning").onclick = loadKeystoresAndSigning;
  document.getElementById("btnGenerateKeystore").onclick = async () => {
    const p = getActiveProject();
    if (!p) return toast("Select a project first");
    const storePass = document.getElementById("ksStorePass").value;
    const keyPass = document.getElementById("ksKeyPass").value || storePass;
    const r = await api("POST", "/api/signing/generate", {
      project_id: p.id,
      key_alias: document.getElementById("ksAlias").value,
      validity_years: Number(document.getElementById("ksYears").value || 25),
      store_password: storePass,
      key_password: keyPass,
      common_name: document.getElementById("ksCn").value,
      organization: document.getElementById("ksOrg").value
    });
    toast(r.ok ? "Generated & saved persistent release keystore!" : (r.error || "Keystore generation failed"));
    if (r.ok) {
      document.getElementById("ksStorePass").value = "";
      document.getElementById("ksKeyPass").value = "";
    }
    loadKeystoresAndSigning();
  };
  document.getElementById("btnUploadKeystore").onclick = () => {
    const p = getActiveProject();
    const f = document.getElementById("ksUploadFile").files[0];
    if (!p || !f) return toast("Select a project and keystore file");
    const storePass = document.getElementById("ksUploadStorePass").value;
    const keyPass = document.getElementById("ksUploadKeyPass").value || storePass;
    const reader = new FileReader();
    reader.onload = async () => {
      const b64 = String(reader.result).split(",")[1] || "";
      const r = await api("POST", "/api/signing/upload", {
        project_id: p.id, file_name: f.name, keystore_base64: b64,
        key_alias: document.getElementById("ksUploadAlias").value,
        store_password: storePass,
        key_password: keyPass
      });
      toast(r.ok ? "Keystore uploaded, verified & saved persistently!" : (r.error || "Upload failed"));
      if (r.ok) {
        document.getElementById("ksUploadStorePass").value = "";
        document.getElementById("ksUploadKeyPass").value = "";
      }
      loadKeystoresAndSigning();
    };
    reader.readAsDataURL(f);
  };

  // AI Assistant — Tabs, Multi-Provider Config, Live Model Fetching & Coding/Fix Agent
  document.querySelectorAll("[data-ai-tab]").forEach(btn => {
    btn.addEventListener("click", () => UI.switchAiTab(btn.dataset.aiTab));
  });
  document.getElementById("btnAiQuickOpenConfig").onclick = () => UI.switchAiTab("config");
  document.getElementById("aiApiKeyInput").addEventListener("input", handleAiKeyLivePreview);
  document.getElementById("aiProviderSelect").onchange = (e) => {
    const p = e.target.value;
    const pill = document.getElementById("aiLiveDetectPill");
    if (p === "auto") {
      handleAiKeyLivePreview();
      return;
    }
    const info = AI_PROVIDER_DEFAULTS[p];
    if (info) {
      if (pill) pill.textContent = info.name;
      if (info.baseUrl) document.getElementById("aiBaseUrlInput").value = info.baseUrl;
    }
  };
  document.getElementById("aiModelFilter").addEventListener("input", () => renderAiModelsDropdowns());
  document.getElementById("aiModelSelect").onchange = (e) => {
    if (e.target.value) document.getElementById("aiModelCustomInput").value = e.target.value;
  };
  document.getElementById("btnAiDetectFetchModels").onclick = () => detectAndFetchAiModels(false);
  document.getElementById("btnAiSaveConfig").onclick = saveAiConfigAndFetch;
  document.getElementById("btnAiDisconnect").onclick = disconnectAiConfigAction;
  document.getElementById("btnAiAttachCurrentFile").onclick = () => {
    if (!State.activeFilePath) return toast("Open a file in Code Editor first");
    if (!State.aiPendingAttachedFiles.includes(State.activeFilePath)) {
      State.aiPendingAttachedFiles.push(State.activeFilePath);
    }
    renderAiComposerAttachments();
    toast("Attached " + State.activeFilePath);
  };
  document.getElementById("btnAiLoadLatestBuildErr").onclick = () => {
    const preText = (document.getElementById("buildLogsPre") && document.getElementById("buildLogsPre").textContent) || "";
    const txt = (State.latestWhatWentWrong && State.latestWhatWentWrong.trim()) ? State.latestWhatWentWrong : preText;
    if (!txt || txt === "No build logs yet.") return toast("No build log available yet");
    State.aiPendingBuildLog = txt;
    renderAiComposerAttachments();
    toast("Attached latest build error log");
  };
  document.getElementById("btnAiQuickFixMissing").onclick = () => {
    sendAiAgentMessage("Inspect the project directory and build files, identify any missing required files or resources, create them or download them using Termux/download_file into the project, and verify with Gradle.");
  };
  document.getElementById("btnAiQuickVerifyGradle").onclick = () => {
    sendAiAgentMessage("Run Gradle verification on the active project, diagnose any failures, fix them directly in the project files, and re-verify until it passes.");
  };
  document.getElementById("btnAiQuickProotStatus").onclick = () => {
    sendAiAgentMessage("Use proot_list_distros to inspect installed PRoot Linux containers, embedded X11/PulseAudio/VirGL daemon status, and available 1-tap desktop apps, then summarize what is ready or suggest next steps.");
  };
  document.getElementById("btnAiRunAgent").onclick = () => sendAiAgentMessage();
  document.getElementById("aiAgentPrompt").addEventListener("keydown", (e) => {
    if (e.key === "Enter" && !e.shiftKey) {
      e.preventDefault();
      sendAiAgentMessage();
    }
  });
  document.getElementById("btnAiAgentStop").onclick = stopAiAgentTurn;
  document.getElementById("btnAiAgentNewChat").onclick = startNewAiAgentChat;
  document.getElementById("btnAiSendDiagToAgent").onclick = () => {
    State.aiPendingBuildLog = document.getElementById("aiLogInput").value;
    renderAiComposerAttachments();
    UI.switchAiTab("agent");
  };

  // Floating AI Chat Head & Overlay Session Event Wiring (2-way synced with full AI view)
  initDraggableAiChatHead();
  const aiFloatBackdrop = document.getElementById("aiFloatBackdrop");
  const closeAiFloatOnBackdrop = (e) => {
    if (!State.aiOverlayOpen) return;
    e.preventDefault();
    e.stopPropagation();
    // Ignore trailing synthetic click / stray touch right after opening the overlay
    if (Date.now() - State.aiOverlayOpenedAt < 400) return;
    setAiFloatingOverlayOpen(false);
  };
  aiFloatBackdrop.addEventListener("pointerdown", closeAiFloatOnBackdrop);
  aiFloatBackdrop.addEventListener("click", closeAiFloatOnBackdrop);
  document.getElementById("btnAiFloatClose").onclick = (e) => {
    e.stopPropagation();
    setAiFloatingOverlayOpen(false);
  };
  document.getElementById("btnAiFloatExpand").onclick = toggleAiFloatingOverlayExpanded;
  document.getElementById("btnAiFloatFullView").onclick = () => {
    setAiFloatingOverlayOpen(false);
    State.aiTab = "agent";
    UI.switchView("ai");
    UI.switchAiTab("agent");
  };
  document.getElementById("btnAiFloatConfig").onclick = () => {
    setAiFloatingOverlayOpen(false);
    State.aiTab = "config";
    UI.switchView("ai");
    UI.switchAiTab("config");
  };
  document.getElementById("aiFloatAutoApprove").onchange = (e) => {
    const fullSel = document.getElementById("aiAgentAutoApprove");
    if (fullSel) fullSel.value = e.target.value;
  };
  document.getElementById("aiAgentAutoApprove").onchange = (e) => {
    const floatSel = document.getElementById("aiFloatAutoApprove");
    if (floatSel) floatSel.value = e.target.value;
  };
  document.getElementById("aiFloatModelQuick").onchange = (e) => {
    const fullSel = document.getElementById("aiAgentModelQuick");
    if (fullSel) fullSel.value = e.target.value;
  };
  document.getElementById("aiAgentModelQuick").onchange = (e) => {
    const floatSel = document.getElementById("aiFloatModelQuick");
    if (floatSel) floatSel.value = e.target.value;
  };
  document.getElementById("btnAiFloatStop").onclick = stopAiAgentTurn;
  document.getElementById("btnAiFloatNewChat").onclick = startNewAiAgentChat;
  document.getElementById("btnAiFloatAttachFile").onclick = () => document.getElementById("btnAiAttachCurrentFile").click();
  document.getElementById("btnAiFloatLoadBuildErr").onclick = () => document.getElementById("btnAiLoadLatestBuildErr").click();
  document.getElementById("btnAiFloatFixMissing").onclick = () => document.getElementById("btnAiQuickFixMissing").click();
  document.getElementById("btnAiFloatVerify").onclick = () => document.getElementById("btnAiQuickVerifyGradle").click();
  document.getElementById("btnAiFloatProot").onclick = () => document.getElementById("btnAiQuickProotStatus").click();
  document.getElementById("btnAiFloatSend").onclick = () => sendAiAgentMessage(undefined, undefined, "aiFloatPrompt");
  document.getElementById("aiFloatPrompt").addEventListener("keydown", (e) => {
    if (e.key === "Enter" && !e.shiftKey) {
      e.preventDefault();
      sendAiAgentMessage(undefined, undefined, "aiFloatPrompt");
    }
  });
  document.addEventListener("keydown", (e) => {
    if (e.key === "Escape" && State.aiOverlayOpen) {
      setAiFloatingOverlayOpen(false);
    }
  });

  // AI Assistant — Generator & Diagnostics
  document.getElementById("btnAiGenerate").onclick = async () => {
    const prompt = document.getElementById("aiPromptInput").value.trim();
    if (!prompt) return toast("Describe the Android app you want to generate");
    const r = await api("POST", "/api/ai/generate", { prompt, language: document.getElementById("aiLangSelect").value });
    if (!r.ok) return toast(r.error || "Generation failed");
    State.activeProjectId = r.project.id;
    await loadProjects();
    const mf = r.requirements_manifest || {};
    document.getElementById("aiGenOutput").innerHTML = `
      <div class="banner">
        <strong>Project Created: ${esc(r.project.name)}</strong> (${esc(r.project.package_name)})
        <div class="muted mt-8">${esc(r.notes)}</div>
        <div class="muted mt-8">Detected: JDK ${esc(mf.java?.required_version)} · Gradle ${esc(mf.gradle?.required_version)} · SDK ${mf.android_sdk?.compile_sdk} · Cached: ${(mf.cached_resources || []).length} · Missing: ${(mf.missing_resources || []).length}</div>
        <div class="toolbar-row mt-8">
          <button class="btn btn-primary btn-xs" onclick="UI.switchView('build')">Review Build Preparation</button>
          <button class="btn btn-secondary btn-xs" onclick="UI.switchView('preview')">📱 Open Live Preview</button>
        </div>
      </div>`;
  };
  document.getElementById("btnAiDiagnose").onclick = async () => {
    const log = document.getElementById("aiLogInput").value;
    const r = await api("POST", "/api/ai/diagnose", { build_log: log });
    const diags = r.diagnostics || [];
    document.getElementById("aiDiagOutput").innerHTML = diags.length ? diags.map(d => `
      <div class="list-row">
        <div>
          <span class="pill pill-red">${esc(d.kind.toUpperCase())}</span> <strong>${esc(d.file ? d.file + ":" + d.line : "Gradle")}</strong>
          <div class="mono mt-8">${esc(d.message)}</div>
          <div class="muted mt-8">💡 Fix: ${esc(d.suggested_fix)}</div>
        </div>
      </div>`).join("") : `<div class="muted">${esc(r.summary || "No errors detected.")}</div>`;
  };

  // Theme Color Sliders (live preview + auto-persist for Studio & Termux Shell)
  const onThemeSliderInput = () => {
    const nextCfg = readThemeColorsFromSliders();
    applyCustomThemeColors(nextCfg, true);
  };
  [
    "slBgH", "slBgS", "slBgL",
    "slLineH", "slLineS", "slLineL",
    "slBorderH", "slBorderS", "slBorderL",
    "slGlowIntensity"
  ].forEach(id => {
    const el = document.getElementById(id);
    if (el) el.addEventListener("input", onThemeSliderInput);
  });

  document.getElementById("setTheme").onchange = (e) => {
    const next = e.target.value === "light" ? "light" : "dark";
    const preset = next === "light" ? THEME_PRESETS.silver_light : THEME_PRESETS.silver_cyan;
    const cur = readThemeColorsFromSliders();
    applyCustomThemeColors({
      theme: next,
      bg: preset.bg,
      line: cur.line,
      border: cur.border,
      glow: cur.glow
    }, true);
  };

  document.querySelectorAll("[data-theme-preset]").forEach(btn => {
    btn.addEventListener("click", () => {
      const p = THEME_PRESETS[btn.dataset.themePreset];
      if (!p) return;
      applyCustomThemeColors(p, true);
      toast("Applied preset: " + btn.textContent.trim());
    });
  });

  document.getElementById("btnResetThemeColors").onclick = () => {
    applyCustomThemeColors(THEME_PRESETS.silver_cyan, true);
    toast("Theme colors reset to Silver Grey & Neon Cyan");
  };

  // Projects Tabs & Synchronized GitHub Inner Tabs Event Wiring
  document.querySelectorAll("[data-projects-tab]").forEach(btn => {
    btn.addEventListener("click", () => UI.switchProjectsTab(btn.dataset.projectsTab));
  });
  document.querySelectorAll("[data-gh-tab]").forEach(btn => {
    btn.addEventListener("click", () => UI.switchGithubTab(btn.dataset.ghTab, true));
  });
  document.getElementById("btnGhAutoDetectSync").onclick = () => loadUnifiedGithubWorkspace(true);
  document.getElementById("ghRepoUrl").addEventListener("change", parseGithubUrlInputs);
  document.getElementById("ghRepoUrl").addEventListener("blur", parseGithubUrlInputs);
  document.getElementById("ghRepoOwner").addEventListener("input", syncGithubUrlFromOwnerRepo);
  document.getElementById("ghRepoName").addEventListener("input", syncGithubUrlFromOwnerRepo);

  const syncBranchAcrossWorkspace = (br, persistNow) => {
    const clean = (br || "").trim();
    document.getElementById("ghBranch").value = clean;
    document.getElementById("ghPushBranch").value = clean;
    const sw = document.getElementById("ghBranchSwitchSelect");
    if (sw && Array.from(sw.options).some(o => o.value === clean)) sw.value = clean;
    const bp = document.getElementById("ghBranchPreset");
    if (bp) bp.value = Array.from(bp.options).some(o => o.value === clean) ? clean : "__custom__";
    if (State.ghConfig) {
      State.ghConfig.branch = clean || "main";
      updateGithubStatusUi(State.ghConfig);
    }
    if (persistNow && clean) {
      clearTimeout(State.ghBranchSyncTimer);
      State.ghBranchSyncTimer = setTimeout(() => {
        syncUnifiedGithubState({ save: true, auto_detect: false, overrides: { branch: clean } });
      }, 350);
    }
  };

  document.getElementById("ghBranchPreset").onchange = (e) => {
    if (e.target.value !== "__custom__") {
      syncBranchAcrossWorkspace(e.target.value, true);
    } else {
      document.getElementById("ghBranch").focus();
    }
  };
  document.getElementById("ghBranch").addEventListener("input", (e) => syncBranchAcrossWorkspace(e.target.value, true));
  document.getElementById("ghPushBranch").addEventListener("input", (e) => syncBranchAcrossWorkspace(e.target.value, true));
  document.getElementById("btnGhSaveConfig").onclick = saveGithubConfig;
  document.getElementById("btnGhTestConnection").onclick = testGithubConnection;
  document.getElementById("btnGhDisconnect").onclick = disconnectGithub;
  document.getElementById("btnGhLoadRepos").onclick = loadGithubRepositories;
  document.getElementById("btnGhRefreshRepoInfo").onclick = () => syncUnifiedGithubState({ auto_detect: false });
  document.getElementById("ghRepoSearch").addEventListener("input", renderGithubRepoSelect);
  document.getElementById("ghRepoSelect").onchange = async (e) => {
    const full = e.target.value;
    if (!full) return;
    const found = State.ghRepos.find(r => r.full_name === full);
    const parts = full.split("/");
    const nextOwner = parts[0] || "";
    const nextRepo = parts[1] || "";
    const nextUrl = (found && found.html_url) || `https://github.com/${full}`;
    const nextBr = (found && found.default_branch) || document.getElementById("ghBranch").value || "main";
    // Persist & synchronize repo selection across Config, Repo Info, Commit & Push, and Commit History!
    await syncUnifiedGithubState({
      save: true,
      auto_detect: false,
      overrides: { repo_owner: nextOwner, repo_name: nextRepo, repo_url: nextUrl, branch: nextBr }
    });
    toast(`Switched repository to ${full} (${nextBr})`);
  };
  document.getElementById("ghBranchSwitchSelect").onchange = async (e) => {
    const br = e.target.value;
    if (!br) return;
    await syncUnifiedGithubState({
      save: true,
      auto_detect: false,
      overrides: { branch: br }
    });
    toast(`Switched branch to ${br}`);
  };
  document.getElementById("ghProjectSelect").onchange = async (e) => {
    const pid = e.target.value;
    if (pid) {
      State.activeProjectId = pid;
      const gSel = document.getElementById("globalProjectSelect");
      if (gSel) gSel.value = pid;
    }
    State.ghStagedPaths = new Set();
    State.ghStageAllActive = false;
    await Promise.all([
      syncUnifiedGithubState({ project_id: pid, auto_detect: true, force_detect_repo: true }),
      loadGithubProjectFiles()
    ]);
  };
  document.getElementById("btnGhReloadFiles").onclick = loadGithubProjectFiles;
  document.getElementById("ghFileFilter").addEventListener("input", renderGhFilePicker);
  document.getElementById("btnGhStageAll").onclick = stageAllGhFiles;
  document.getElementById("btnGhClearStaged").onclick = clearAllGhStaged;
  document.getElementById("btnGhToggleStagedPreview").onclick = function () {
    State.ghStagedPreviewOpen = !State.ghStagedPreviewOpen;
    document.getElementById("ghStagedPreviewList").style.display = State.ghStagedPreviewOpen ? "block" : "none";
    this.textContent = State.ghStagedPreviewOpen ? "Hide Preview" : "Show Preview";
  };
  document.getElementById("btnGhCommitPush").onclick = commitAndPushToGithub;
  document.getElementById("btnGhRefreshCommits").onclick = () => loadGithubCommits(false);

  // Settings
  document.getElementById("btnSaveSettings").onclick = async () => {
    const colors = readThemeColorsFromSliders();
    const r = await api("POST", "/api/settings", {
      theme: document.getElementById("setTheme").value,
      bg_color: colors.bg,
      line_color: colors.line,
      border_color: colors.border,
      glow_intensity: colors.glow,
      max_cache_mb: Number(document.getElementById("setMaxCacheMb").value || 8192),
      build_timeout_sec: Number(document.getElementById("setBuildTimeout").value || 1800),
      prefer_offline: document.getElementById("setPreferOffline").value === "true",
      turbo_warm_daemon: document.getElementById("setTurboWarmDaemon").value === "true",
      turbo_config_cache: document.getElementById("setTurboWarmDaemon").value === "true",
      turbo_asset_hot_repackage: document.getElementById("setTurboHotAssets").value === "true",
      gemini_model: document.getElementById("setGeminiModel").value,
      gemini_api_key: document.getElementById("setGeminiKey").value
    });
    if (r.ok) {
      applyCustomThemeColors(colors, false);
      document.getElementById("setGeminiKey").value = "";
      toast("Settings & theme colors saved");
      loadSettings();
    }
  };

  // Background build controls & app-resume sync
  const openBuildFromBanner = () => UI.switchView("build");
  document.getElementById("bgBuildBanner").onclick = openBuildFromBanner;
  document.getElementById("btnBgBuildOpen").onclick = (e) => { e.stopPropagation(); openBuildFromBanner(); };
  document.getElementById("btnBuildAllowBg").onclick = requestUnrestrictedBackgroundBuilds;
  document.getElementById("btnSetAllowBg").onclick = requestUnrestrictedBackgroundBuilds;

  document.addEventListener("visibilitychange", () => {
    if (document.hidden) {
      // Close SSE cleanly while backgrounded so WebView never leaves a stalled loopback socket;
      // backend Foreground Service keeps compiling and logging to disk uninterrupted.
      disconnectSse();
    } else {
      connectSse();
      syncActiveBackgroundBuild(false);
      refreshBackgroundProtectionUi();
    }
  });
  window.addEventListener("pagehide", disconnectSse);
  window.addEventListener("focus", () => {
    syncActiveBackgroundBuild(false);
    refreshBackgroundProtectionUi();
  });

  // Sync persisted Studio & Termux Shell theme colors on startup
  api("GET", "/api/settings").then(s => {
    if (s && s.ok) {
      const def = s.theme === "light" ? THEME_PRESETS.silver_light : THEME_PRESETS.silver_cyan;
      applyCustomThemeColors({
        theme: s.theme || "dark",
        bg: s.bg_color || def.bg,
        line: s.line_color || def.line,
        border: s.border_color || def.border,
        glow: s.glow_intensity ?? def.glow
      }, false);
    }
  }).catch(() => {});

  connectSse();
  await loadProjects();
  refreshBackgroundProtectionUi();
  refreshGithubStatusBadgeQuietly();
  refreshAiStatusQuietly();
  updateAiChatHeadVisibility();

  const initialHash = (window.location.hash || "").replace(/^#/, "");
  const hasBgBuild = await syncActiveBackgroundBuild(!initialHash);
  if (initialHash && document.getElementById("view-" + initialHash)) {
    UI.switchView(initialHash);
  } else if (!hasBgBuild) {
    await loadDashboard();
  }
});
