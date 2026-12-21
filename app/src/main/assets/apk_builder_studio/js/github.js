/* GitForge Studio Module: js/github.js — Unified GitHub Workspace & Two-Way Local Git / Visual Diff */
window.GitForgeModules.push({ name: "github.js", lines: 1031 });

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
      loadGithubProjectFiles(),
      loadLocalGitStatus(true)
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

function getSelectedGhProjectId() {
  const el = document.getElementById("ghProjectSelect");
  return ((el && el.value) || State.activeProjectId || "").trim();
}

async function reloadWorkspaceAfterGitMutation() {
  await Promise.all([loadGithubProjectFiles(), loadLocalGitStatus(true)]);
  if (State.view === "editor") {
    await loadFileExplorer();
  }
  for (const tab of [...State.ideTabs]) {
    if (!tab.dirty) {
      await openIdeFile(tab.path, false, 0, true);
    }
  }
}

async function loadLocalGitStatus(silent = false) {
  const pid = getSelectedGhProjectId();
  if (!pid) {
    renderLocalGitStatus(null);
    return;
  }
  const r = await api("GET", `/api/git/status?project_id=${encodeURIComponent(pid)}`);
  if (!r || !r.ok) {
    if (!silent) toast((r && r.error) || "Could not read local Git status");
    return;
  }
  renderLocalGitStatus(r);
}

function renderLocalGitStatus(st) {
  State.ghLocalGitStatus = st || null;
  const brPill = document.getElementById("ghLocalBranchPill");
  const abPill = document.getElementById("ghAheadBehindPill");
  const dirtyPill = document.getElementById("ghDirtyCountPill");
  const stashPill = document.getElementById("ghStashCountPill");
  const brSel = document.getElementById("ghLocalBranchSelect");
  const listEl = document.getElementById("ghChangedFilesList");

  if (!st || !st.is_git_repo) {
    if (brPill) { brPill.textContent = "Local repo not initialized"; brPill.className = "pill pill-muted mono"; }
    if (abPill) abPill.textContent = "↑0 ↓0";
    if (dirtyPill) { dirtyPill.textContent = "Tap Fetch/Pull to link"; dirtyPill.className = "pill pill-muted mono"; }
    if (stashPill) stashPill.style.display = "none";
    if (brSel) brSel.innerHTML = `<option value="">— No local branches —</option>`;
    if (listEl) listEl.innerHTML = `<div class="muted" style="font-size:11.5px">No local <code>.git</code> directory yet. Tap <strong>🔄 Fetch</strong> or <strong>⬇ Pull (--rebase)</strong> to initialize &amp; link to origin.</div>`;
    return;
  }

  const curBr = st.current_branch || "HEAD";
  if (brPill) { brPill.textContent = `🌿 ${curBr}`; brPill.className = "pill pill-blue mono"; }
  const ahead = Number(st.ahead || 0);
  const behind = Number(st.behind || 0);
  if (abPill) {
    abPill.textContent = (ahead === 0 && behind === 0) ? "✓ Synced" : `↑${ahead} ↓${behind}`;
    abPill.className = "pill mono " + (behind > 0 ? "pill-amber" : (ahead > 0 ? "pill-blue" : "pill-green"));
  }
  const changed = st.changed_files || [];
  if (dirtyPill) {
    dirtyPill.textContent = changed.length ? `${changed.length} changed` : "Clean ✓";
    dirtyPill.className = "pill mono " + (changed.length ? "pill-amber" : "pill-green");
  }
  const stashes = st.stashes || [];
  if (stashPill) {
    stashPill.style.display = stashes.length ? "inline-flex" : "none";
    stashPill.textContent = `📦 ${stashes.length} stash${stashes.length === 1 ? "" : "es"}`;
  }

  if (brSel) {
    const locals = st.local_branches || [];
    const remotes = (st.remote_branches || []).map(rb => rb.replace(/^origin\//, "")).filter(b => b && !locals.includes(b));
    const opts = [];
    for (const b of locals) opts.push(`<option value="${esc(b)}" ${b === curBr ? "selected" : ""}>${esc(b)}</option>`);
    for (const b of remotes) opts.push(`<option value="${esc(b)}">origin/${esc(b)}</option>`);
    brSel.innerHTML = opts.length ? opts.join("") : `<option value="${esc(curBr)}">${esc(curBr)}</option>`;
  }

  if (listEl) {
    if (!changed.length) {
      listEl.innerHTML = `<div class="muted" style="font-size:11.5px">Working tree clean on <code>${esc(curBr)}</code>.</div>`;
    } else {
      listEl.innerHTML = changed.map(f => {
        const checked = State.ghStagedPaths.has(f.path);
        const badgeCls = f.badge === "D" ? "pill-red" : (f.badge === "A" || f.badge === "U" ? "pill-green" : "pill-amber");
        return `<div class="git-changed-row">
          <label class="toolbar-row" style="gap:6px;min-width:0;flex:1;cursor:pointer">
            <input type="checkbox" ${checked ? "checked" : ""} data-git-chg="${esc(f.path)}" onchange="toggleGhFileStage(this.dataset.gitChg, this.checked)" />
            <span class="pill ${badgeCls} mono" style="font-size:10px;padding:1px 5px">${esc(f.badge)}</span>
            <span class="mono" style="overflow:hidden;text-overflow:ellipsis;white-space:nowrap" title="${esc(f.path)}">${esc(f.path)}</span>
          </label>
          <button type="button" class="btn btn-ghost btn-xs" data-diff-path="${esc(f.path)}" onclick="openGhVisualDiff(this.dataset.diffPath)">👁 Diff</button>
        </div>`;
      }).join("");
    }
  }
}

function stageOnlyChangedGitFiles() {
  const st = State.ghLocalGitStatus;
  if (!st || !st.changed_files || !st.changed_files.length) {
    return toast("No modified local Git files to stage");
  }
  State.ghStagedPaths = new Set(st.changed_files.map(f => f.path));
  State.ghStageAllActive = false;
  renderLocalGitStatus(st);
  renderGhFilePicker();
  updateGhStagedSummary();
  toast(`Staged ${State.ghStagedPaths.size} changed file(s) for commit`);
}

async function openGhVisualDiff(relPath) {
  const pid = getSelectedGhProjectId();
  if (!pid || !relPath) return;
  const r = await api("GET", `/api/git/diff?project_id=${encodeURIComponent(pid)}&path=${encodeURIComponent(relPath)}`);
  if (!r || !r.ok) return toast((r && r.error) || "Could not load diff");
  State.ghCurrentDiffPath = relPath;
  const box = document.getElementById("ghVisualDiffBox");
  const pathEl = document.getElementById("ghVisualDiffPath");
  const statsEl = document.getElementById("ghVisualDiffStats");
  const contentEl = document.getElementById("ghVisualDiffContent");
  if (box) box.style.display = "block";
  if (pathEl) pathEl.textContent = relPath + (r.untracked ? " (New File)" : "");
  if (statsEl) statsEl.textContent = `+${r.additions || 0} -${r.deletions || 0}`;
  if (contentEl) {
    const raw = r.diff || "(No textual diff available)";
    contentEl.innerHTML = raw.split(/\r?\n/).map(ln => {
      let cls = "diff-ln";
      if (ln.startsWith("@@")) cls += " diff-hunk";
      else if (ln.startsWith("+++") || ln.startsWith("---") || ln.startsWith("diff ") || ln.startsWith("index ")) cls += " diff-meta";
      else if (ln.startsWith("+")) cls += " diff-add";
      else if (ln.startsWith("-")) cls += " diff-del";
      return `<div class="${cls}">${esc(ln)}</div>`;
    }).join("");
  }
}

async function runGhGitFetch() {
  const pid = getSelectedGhProjectId();
  if (!pid) return toast("Select a project first");
  toast("Fetching latest remote refs...");
  const r = await api("POST", "/api/git/fetch", { project_id: pid });
  if (r && r.ok) {
    if (r.status) renderLocalGitStatus(r.status);
    toast(r.message || "Fetched from origin");
  } else {
    toast((r && r.error) || "git fetch failed");
  }
}

async function runGhGitPullRebase() {
  const pid = getSelectedGhProjectId();
  if (!pid) return toast("Select a project first");
  const br = (document.getElementById("ghPushBranch") && document.getElementById("ghPushBranch").value.trim())
    || (State.ghLocalGitStatus && State.ghLocalGitStatus.current_branch) || "main";
  toast(`Pulling origin/${br} (--rebase)...`);
  const r = await api("POST", "/api/git/pull", { project_id: pid, branch: br, rebase: true });
  if (r && r.ok) {
    if (r.status) renderLocalGitStatus(r.status);
    await reloadWorkspaceAfterGitMutation();
    toast(r.message || "Pulled latest changes");
  } else {
    toast((r && r.error) || "git pull failed");
    loadLocalGitStatus(true);
  }
}

async function runGhCheckoutLocalBranch(createNew = false) {
  const pid = getSelectedGhProjectId();
  if (!pid) return toast("Select a project first");
  let branch = "";
  if (createNew) {
    branch = (prompt("New branch name:", "feature/new-change") || "").trim();
  } else {
    branch = (document.getElementById("ghLocalBranchSelect") && document.getElementById("ghLocalBranchSelect").value) || "";
  }
  if (!branch) return toast("Select or enter a branch name");
  const r = await api("POST", "/api/git/branch", { project_id: pid, branch, create: !!createNew });
  if (r && r.ok) {
    if (document.getElementById("ghPushBranch")) document.getElementById("ghPushBranch").value = branch;
    if (r.status) renderLocalGitStatus(r.status);
    await reloadWorkspaceAfterGitMutation();
    toast(r.message || ("Switched to " + branch));
  } else {
    toast((r && r.error) || "Branch switch failed");
  }
}

async function runGhGitStash(action) {
  const pid = getSelectedGhProjectId();
  if (!pid) return toast("Select a project first");
  let msg = "";
  if (action === "push") {
    msg = (prompt("Optional stash message:", "WIP changes") || "").trim();
  }
  const r = await api("POST", "/api/git/stash", { project_id: pid, action, message: msg, include_untracked: true });
  if (r && r.ok) {
    if (r.status) renderLocalGitStatus(r.status);
    await reloadWorkspaceAfterGitMutation();
    toast(r.message || ("git stash " + action + " completed"));
  } else {
    toast((r && r.error) || ("git stash " + action + " failed"));
  }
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
