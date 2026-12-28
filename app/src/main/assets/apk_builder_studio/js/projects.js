/* GitForge Studio Module: js/projects.js — Dashboard & Projects CRUD / Import / Config */
window.GitForgeModules.push({ name: "projects.js", lines: 178 });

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
          <button type="button" class="btn ${active ? "btn-secondary" : "btn-primary"} btn-xs" data-action="select-project" data-project-id="${esc(p.id)}">${active ? "✓ Active" : "Open"}</button>
          <button type="button" class="btn btn-secondary btn-xs" data-action="duplicate-project" data-pid="${esc(p.id)}" data-pname="${esc(p.name)}">Duplicate</button>
          <a class="btn btn-ghost btn-xs" href="${esc(withAuthToken(`/api/projects/${p.id}/export-zip`))}">Export ZIP</a>
          <button type="button" class="btn btn-danger btn-xs" data-action="delete-project" data-project-id="${esc(p.id)}">Delete</button>
        </div>

        <!-- Inline Collapsible Project Configuration (Collapsed by Default) -->
        <div class="project-cfg-box ${cfgExpanded ? "expanded" : ""}" data-project-cfg="${esc(p.id)}">
          <button type="button" class="project-cfg-toggle" aria-expanded="${cfgExpanded}" data-action="toggle-project-config" data-project-id="${esc(p.id)}">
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
              <button type="button" class="btn btn-primary btn-sm" data-action="save-project-config" data-project-id="${esc(p.id)}">💾 Save Configuration</button>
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
  resetIdeTabsOnProjectSwitch();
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
