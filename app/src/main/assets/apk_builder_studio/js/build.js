/* GitForge Studio Module: js/build.js — Build Center, Turbo Gradle, Logs, History & 16KB Analyzer */
window.GitForgeModules.push({ name: "build.js", lines: 916 });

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
    analyzeBuildErrorFrames(clean);
  } else {
    box.style.display = "none";
    pre.textContent = "";
    if (retryGradleBtn) retryGradleBtn.style.display = "none";
    renderBuildErrorFrames(null);
  }
}

async function analyzeBuildErrorFrames(errText) {
  const p = getActiveProject();
  if (!p || !errText) return renderBuildErrorFrames(null);
  const r = await api("POST", `/api/projects/${encodeURIComponent(p.id)}/analyze-crash`, {
    log_text: errText,
    source: "build"
  });
  if (r && r.ok && r.frames && r.frames.length) {
    renderBuildErrorFrames(r);
  } else {
    renderBuildErrorFrames(null);
  }
}

function renderBuildErrorFrames(analysis) {
  State.wwwCrashAnalysis = analysis || null;
  const row = document.getElementById("wwwFramesRow");
  const btn = document.getElementById("btnWwwJumpToError");
  const frames = (analysis && analysis.frames) || [];
  const primary = (analysis && analysis.primary_frame) || frames[0] || null;
  if (btn) {
    if (primary && primary.path) {
      btn.style.display = "inline-flex";
      btn.textContent = `📍 ${primary.file_name}:${primary.line}`;
      btn.onclick = () => jumpToProjectFileLine(primary.path, primary.line);
    } else {
      btn.style.display = "none";
    }
  }
  if (row) {
    if (frames.length) {
      row.style.display = "flex";
      row.innerHTML = frames.slice(0, 4).map(f =>
        `<button type="button" class="crash-frame-chip mono" data-file-path="${esc(f.path)}" data-line="${Number(f.line || 1)}" onclick="jumpToProjectFileLine(this.dataset.filePath, Number(this.dataset.line || 1))">📍 ${esc(f.path)}:${Number(f.line || 1)}</button>`
      ).join("");
    } else {
      row.style.display = "none";
      row.innerHTML = "";
    }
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

async function analyzeHistoryArtifact(buildJobId, artifactId) {
  if (!artifactId) return;
  State.expandedHistoryDetailIds.add(buildJobId);
  renderBuildHistory();
  toast("Analyzing APK size & 16 KB ELF alignment...");
  const r = await api("GET", `/api/artifacts/${encodeURIComponent(artifactId)}/analyze`);
  if (!r || !r.ok || !r.quality_report) {
    return toast((r && r.error) || "Artifact analysis failed");
  }
  State.artifactQualityById[artifactId] = r.quality_report;
  renderBuildHistory();
  const st = r.quality_report.page_16kb_status || "NO_64BIT_LIBS";
  toast(st === "FAIL" ? "⚠ Found unaligned 64-bit .so libs (< 16 KB)" : "APK size & 16 KB alignment report ready");
}

function renderArtifactQualityReportHtml(artId, qr) {
  if (!qr || !qr.ok) return "";
  const segs = qr.size_breakdown || [];
  const barHtml = segs.filter(s => s.compressed_bytes > 0).map(s =>
    `<div class="apk-seg-${esc(s.id)}" style="width:${Math.max(1.5, Number(s.percent || 0))}%" title="${esc(s.label)}: ${fmtBytes(s.compressed_bytes)} (${s.percent}%)"></div>`
  ).join("");
  const legendHtml = segs.map(s =>
    `<span class="apk-legend-item mono"><span class="apk-legend-dot apk-seg-${esc(s.id)}"></span>${esc(s.label)}: <strong>${fmtBytes(s.compressed_bytes)}</strong> (${s.percent}%)</span>`
  ).join("");

  const p16 = qr.page_16kb_status || "NO_64BIT_LIBS";
  const p16Cls = p16 === "PASS" ? "pill-green" : (p16 === "FAIL" ? "pill-red" : "pill-blue");
  const p16Txt = p16 === "PASS"
    ? `✅ 16 KB Aligned (${qr.page_16kb_aligned_count || 0} 64-bit .so)`
    : (p16 === "FAIL"
      ? `⚠ 16 KB FAIL (${qr.page_16kb_unaligned_count || 0} unaligned)`
      : "✓ Pure DEX / No 64-bit .so");

  const abis = qr.abis || [];
  const abiHtml = abis.length
    ? abis.map(a => `<span class="pill pill-muted mono" style="font-size:10px">${esc(a.abi)}: ${a.lib_count} .so · ${fmtBytes(a.compressed_bytes)}</span>`).join(" ")
    : "";

  const warns = qr.warnings || [];
  const warnHtml = warns.length
    ? `<div class="apk-qa-list">${warns.map(w => {
        const cls = w.severity === "HIGH" ? "pill-red" : (w.severity === "WARN" ? "pill-amber" : "pill-blue");
        return `<div class="apk-qa-row">
          <div style="min-width:0;flex:1">
            <span class="pill ${cls} mono" style="font-size:9.5px">${esc(w.severity)}</span>
            <strong style="margin-left:4px">${esc(w.title)}</strong>
            <div class="muted" style="margin-top:2px">${esc(w.detail)}</div>
          </div>
        </div>`;
      }).join("")}</div>`
    : "";

  const libs = qr.native_libs || [];
  const libsHtml = libs.length
    ? `<div class="muted mono mt-8" style="font-size:10.5px">Native Libraries (16 KB ELF + ZIP Alignment):</div>
       <div class="apk-qa-list">${libs.slice(0, 16).map(l => {
         const ok = !!l.pass_16kb;
         const cls = ok ? "pill-green" : "pill-red";
         const alignLbl = l.min_pt_load_align >= 1024 ? ((l.min_pt_load_align / 1024) + " KB") : (l.min_pt_load_align + " B");
         return `<div class="apk-qa-row mono">
           <span style="overflow:hidden;text-overflow:ellipsis;white-space:nowrap" title="${esc(l.path)}">${esc(l.abi)}/${esc(l.name)}</span>
           <span class="toolbar-row" style="gap:4px;flex-shrink:0">
             <span class="muted">${fmtBytes(l.compressed_bytes)}</span>
             <span class="pill ${cls}" style="font-size:9.5px">${ok ? "✓" : "✕"} ${esc(alignLbl)}</span>
           </span>
         </div>`;
       }).join("")}</div>`
    : "";

  const topFiles = qr.top_files || [];
  const topHtml = topFiles.length
    ? `<div class="muted mono mt-8" style="font-size:10.5px">Largest Files Inside Artifact:</div>
       <div class="apk-qa-list">${topFiles.slice(0, 6).map(f =>
         `<div class="apk-qa-row mono">
           <span style="overflow:hidden;text-overflow:ellipsis;white-space:nowrap" title="${esc(f.path)}">${esc(f.path)}</span>
           <span class="muted" style="flex-shrink:0">${fmtBytes(f.compressed_bytes)} (${f.percent}%)</span>
         </div>`
       ).join("")}</div>`
    : "";

  return `<div class="apk-qa-box">
    <div class="toolbar-row" style="justify-content:space-between;gap:6px;flex-wrap:wrap">
      <strong style="font-size:12px">📊 APK Size &amp; 16 KB Quality Analyzer</strong>
      <div class="toolbar-row" style="gap:5px;flex-wrap:wrap">
        <span class="pill ${p16Cls} mono" style="font-size:10.5px">${p16Txt}</span>
        <span class="pill pill-muted mono" style="font-size:10.5px">${qr.dex_count || 0} DEX</span>
      </div>
    </div>
    <div class="apk-size-bar">${barHtml}</div>
    <div class="apk-size-legend">${legendHtml}</div>
    ${abiHtml ? `<div class="toolbar-row mt-8" style="gap:5px;flex-wrap:wrap">${abiHtml}</div>` : ""}
    ${warnHtml}
    ${libsHtml}
    ${topHtml}
  </div>`;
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
            <a class="btn btn-primary btn-xs" href="${esc(withAuthToken(`/api/artifacts/${art.id}/download`))}">⬇ Download</a>
            <button type="button" class="btn btn-ghost btn-xs" data-art-id="${esc(art.id)}" data-art-name="${esc(fileName)}" onclick="renameExportArtifact(this.dataset.artId, this.dataset.artName)">✏️ Rename</button>
            <button type="button" class="btn btn-danger btn-xs" data-art-id="${esc(art.id)}" data-art-name="${esc(fileName)}" data-build-id="${esc(b.id)}" onclick="deleteExportArtifact(this.dataset.artId, this.dataset.artName, this.dataset.buildId)">🗑 Delete</button>
            <button type="button" class="btn btn-secondary btn-xs" onclick="analyzeHistoryArtifact('${esc(b.id)}', '${esc(art.id)}')" title="Inspect APK size breakdown &amp; 16 KB .so alignment">📊 Analyze</button>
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
            ${renderArtifactQualityReportHtml(art.id, State.artifactQualityById[art.id] || m.quality_report || null)}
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
