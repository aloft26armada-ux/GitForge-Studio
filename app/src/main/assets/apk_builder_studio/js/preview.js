/* GitForge Studio Module: js/preview.js — Live Real App Preview, Sandbox Bridge, Inspector & Logcat */
window.GitForgeModules.push({ name: "preview.js", lines: 932 });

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

const LP_DEVICE_SPECS = {
  phone:    { w: 360, h: 640, label: "Phone" },
  compact:  { w: 320, h: 568, label: "Compact" },
  tall:     { w: 412, h: 915, label: "Tall 20:9" },
  foldable: { w: 580, h: 680, label: "Foldable" },
  tablet:   { w: 768, h: 1024, label: "Tablet" }
};

function classifyLpLogLine(line) {
  const t = String(line || "").trim();
  if (!t) return "OTHER";
  const m = t.match(/(?:^|\s)([VDIWEFA])(?:\/|\s+[^\s:]+\s*:)/);
  if (m) {
    const c = m[1];
    if (c === "E" || c === "F" || c === "A") return "ERROR";
    if (c === "W") return "WARN";
    if (c === "I") return "INFO";
    return "DEBUG";
  }
  const low = t.toLowerCase();
  if (low.includes("exception") || low.includes("fatal") || low.includes("crash") || low.includes("[err]") || low.startsWith("caused by:")) return "ERROR";
  if (low.includes("warn") || low.includes("[warn]")) return "WARN";
  if (low.startsWith("===") || low.startsWith("[")) return "INFO";
  return "OTHER";
}

function renderFilteredLivePreviewLogcat() {
  const pre = document.getElementById("lpRuntimeLogPre");
  const raw = State.lpRawLogcatText || State.lpRuntimeEvents.join("\n") || "";
  const lines = raw ? raw.split(/\r?\n/).filter(l => l.trim().length > 0) : [];
  let errs = 0, warns = 0, infos = 0;
  const lvl = State.lpLogcatLevel || "ALL";
  const q = (State.lpLogcatQuery || "").trim().toLowerCase();
  const matched = [];
  for (const l of lines) {
    const c = classifyLpLogLine(l);
    if (c === "ERROR") errs++;
    else if (c === "WARN") warns++;
    else if (c === "INFO") infos++;
    const lvlOk = lvl === "ALL"
      || (lvl === "ERROR" && c === "ERROR")
      || (lvl === "WARN" && (c === "WARN" || c === "ERROR"))
      || (lvl === "INFO" && c === "INFO");
    const qOk = !q || l.toLowerCase().includes(q);
    if (lvlOk && qOk) matched.push(l);
  }
  const eChip = document.getElementById("chipLpLogErr");
  const wChip = document.getElementById("chipLpLogWarn");
  const iChip = document.getElementById("chipLpLogInfo");
  if (eChip) eChip.textContent = `E (${errs})`;
  if (wChip) wChip.textContent = `W (${warns})`;
  if (iChip) iChip.textContent = `I (${infos})`;
  if (pre) {
    pre.textContent = matched.length ? matched.join("\n") : (lines.length ? `No logcat lines matching ${lvl}${q ? ` + "${q}"` : ""}.` : "Interact with the app or tap ↻ Logcat to inspect real device runtime output.");
    pre.scrollTop = pre.scrollHeight;
  }
}

function logLivePreviewEvent(msg) {
  const now = new Date();
  const ts = now.toTimeString().slice(0, 8);
  State.lpRuntimeEvents.push(`[${ts}] ${msg}`);
  if (State.lpRuntimeEvents.length > 80) State.lpRuntimeEvents.shift();
  State.lpRawLogcatText = State.lpRuntimeEvents.join("\n");
  renderFilteredLivePreviewLogcat();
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
  const preset = State.lpDevicePreset || "phone";
  frame.classList.remove("preset-phone", "preset-compact", "preset-tall", "preset-foldable", "preset-tablet", "landscape", "app-light");
  frame.classList.add("preset-" + preset);
  if (State.lpLandscape) frame.classList.add("landscape");
  if (State.lpAppLight) frame.classList.add("app-light");
  const dimPill = document.getElementById("lpViewportDimPill");
  if (dimPill) {
    const spec = LP_DEVICE_SPECS[preset] || LP_DEVICE_SPECS.phone;
    const w = State.lpLandscape ? spec.h : spec.w;
    const h = State.lpLandscape ? spec.w : spec.h;
    dimPill.textContent = `${w}×${h} · ${State.lpLandscape ? "Land" : "Port"}`;
  }
}

function setLivePreviewInspectorEnabled(enabled) {
  State.lpInspectorEnabled = !!enabled;
  const btn = document.getElementById("btnLpToggleInspector");
  const card = document.getElementById("lpViewInspectorCard");
  if (btn) btn.classList.toggle("active-toggle", State.lpInspectorEnabled);
  if (card) card.style.display = State.lpInspectorEnabled ? "block" : "none";
  if (window.AndroidApkBuilder && typeof window.AndroidApkBuilder.setInlineViewInspectorEnabled === "function") {
    window.AndroidApkBuilder.setInlineViewInspectorEnabled(State.lpInspectorEnabled);
  }
  if (State.lpInspectorEnabled) {
    captureLivePreviewViewHierarchy();
    toast("🔍 View Inspector active — tap any widget in Live Preview");
  }
}

function captureLivePreviewViewHierarchy() {
  const listEl = document.getElementById("lpInspectorTreeList");
  if (!listEl) return;
  if (State.lpInlineSandboxMounted && window.AndroidApkBuilder && typeof window.AndroidApkBuilder.captureInlineViewHierarchy === "function") {
    try {
      const raw = window.AndroidApkBuilder.captureInlineViewHierarchy();
      const parsed = JSON.parse(raw || "{}");
      const nodes = (parsed && parsed.nodes) || [];
      State.lpInspectorTree = nodes;
      renderLpInspectorTree(nodes);
      return;
    } catch (e) {}
  }
  // Fallback: inspect pre-build XML layout nodes rendered inside #lpAppViewport
  const vp = document.getElementById("lpAppViewport");
  if (!vp) return;
  const domNodes = [];
  const vpRect = vp.getBoundingClientRect();
  vp.querySelectorAll("[class*='lp-node']").forEach((el, idx) => {
    const r = el.getBoundingClientRect();
    domNodes.push({
      depth: 0,
      simple_name: el.tagName.toLowerCase() + "." + (el.className || "").split(" ")[0],
      class_name: el.className || el.tagName,
      id: el.id ? ("#" + el.id) : ("node_" + idx),
      visibility: "VISIBLE",
      left: Math.round(r.left - vpRect.left),
      top: Math.round(r.top - vpRect.top),
      width: Math.round(r.width),
      height: Math.round(r.height),
      padding: getComputedStyle(el).padding || "0",
      clickable: el.tagName === "BUTTON" || el.tagName === "INPUT",
      has_click_listener: el.tagName === "BUTTON",
      text: (el.textContent || "").trim().slice(0, 80)
    });
  });
  State.lpInspectorTree = domNodes;
  renderLpInspectorTree(domNodes);
}

function renderLpInspectorTree(nodes) {
  const listEl = document.getElementById("lpInspectorTreeList");
  if (!listEl) return;
  if (!nodes || !nodes.length) {
    listEl.innerHTML = `<div class="muted" style="font-size:11px">No live views captured yet. Start the app preview and tap 🌳 Refresh Tree.</div>`;
    return;
  }
  listEl.innerHTML = nodes.slice(0, 80).map((n, idx) => {
    const padPx = Math.min(48, (n.depth || 0) * 10);
    const idTag = n.id ? `<span style="color:var(--accent)">${esc(n.id)}</span>` : "";
    const clk = n.has_click_listener ? " 👆" : "";
    return `<div class="lp-tree-node mono" style="padding-left:${8 + padPx}px" onclick="selectInspectedViewIndex(${idx})">
      <span style="overflow:hidden;text-overflow:ellipsis;white-space:nowrap">${esc(n.simple_name || "View")} ${idTag}${clk}</span>
      <span class="muted">${n.width || 0}×${n.height || 0}</span>
    </div>`;
  }).join("");
}

function selectInspectedViewIndex(idx) {
  const node = State.lpInspectorTree && State.lpInspectorTree[idx];
  if (!node) return;
  renderInspectedViewDetails(node);
  if (window.AndroidApkBuilder && typeof window.AndroidApkBuilder.highlightInlineViewBounds === "function" && State.lpInlineSandboxMounted) {
    const lbl = `${node.simple_name || "View"}${node.id ? " " + node.id : ""} (${node.width}x${node.height})`;
    window.AndroidApkBuilder.highlightInlineViewBounds(node.left || 0, node.top || 0, node.width || 1, node.height || 1, lbl);
  }
}

function renderInspectedViewDetails(node) {
  State.lpInspectedNode = node || null;
  const box = document.getElementById("lpInspectorDetailsBox");
  const askBtn = document.getElementById("btnLpAskAiWidget");
  if (!box) return;
  if (!node) {
    box.textContent = "Inspector active — tap any widget on the preview screen.";
    if (askBtn) askBtn.style.display = "none";
    return;
  }
  if (askBtn) askBtn.style.display = "inline-flex";
  const lines = [
    `Widget:     ${node.simple_name || "View"} (${node.class_name || ""})`,
    `ID:         ${node.id || "(no id)"}`,
    `Bounds:     x=${node.left || 0}, y=${node.top || 0}, ${node.width || 0}×${node.height || 0} px`,
    `Padding:    ${node.padding || "0,0,0,0"} | Visibility: ${node.visibility || "VISIBLE"}`,
    `Interact:   clickable=${!!node.clickable} | onClickListener=${!!node.has_click_listener} | enabled=${node.enabled !== false}`
  ];
  if (node.text) lines.push(`Text:       "${node.text}"`);
  box.textContent = lines.join("\n");
}

window.__onInlineViewInspected = (node) => {
  if (!node) return;
  renderInspectedViewDetails(node);
};

async function askAiAboutInspectedWidget() {
  const n = State.lpInspectedNode;
  if (!n) return toast("Tap a widget in Live Preview first");
  const summary = `Inspect and help me improve/fix this live UI widget:\n`
    + `- Class: ${n.class_name || n.simple_name}\n`
    + `- ID: ${n.id || "(none)"}\n`
    + `- Bounds: (${n.left}, ${n.top}) ${n.width}x${n.height} px | Padding: ${n.padding}\n`
    + `- Clickable: ${n.clickable} | hasOnClickListener: ${n.has_click_listener}\n`
    + (n.text ? `- Text: "${n.text}"\n` : "");
  setLivePreviewInspectorEnabled(false);
  hideInlineSandboxOverlay(false);
  if (State.view !== "ai") await setAiFloatingOverlayOpen(true);
  else UI.switchAiTab("agent");
  const inp = document.getElementById(State.aiOverlayOpen ? "aiFloatPrompt" : "aiAgentPrompt");
  if (inp) { inp.value = summary; inp.focus(); }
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
      const iframeSrc = entry.sandbox_url ? `${entry.sandbox_url}?t=${Date.now()}` : withAuthToken(`${entry.url}?t=${Date.now()}`);
      vp.innerHTML = `<iframe class="lp-webview-iframe" src="${esc(iframeSrc)}" sandbox="allow-scripts allow-forms allow-modals"></iframe>`;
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
    const firstWebEntry = (State.lpData && State.lpData.web_entries && State.lpData.web_entries[0]) ? State.lpData.web_entries[0] : null;
    const firstWeb = firstWebEntry ? (firstWebEntry.sandbox_url || firstWebEntry.url || "") : "";
    const src = firstWeb || (String(attrs.tag || "").startsWith("http") ? attrs.tag : "about:blank");
    if (src === "about:blank") {
      return `<div class="lp-node-card"><div class="mono" style="font-size:11px;color:var(--accent)">WebView (${esc(node.id || "webview")})</div><div class="muted mt-8">Tap <strong>▶ Run Native on Device</strong> for live hardware WebView browsing.</div></div>`;
    }
    return `<iframe class="lp-webview-iframe" src="${esc(src)}" sandbox="allow-scripts allow-forms"></iframe>`;
  }
  if (tag.includes("Switch") || tag.includes("CheckBox") || tag.includes("RadioButton")) {
    const inpType = tag.includes("RadioButton") ? "radio" : "checkbox";
    const lbl = text || node.id || tag;
    return `<label class="lp-node-toggle"${styleAttr}><input type="${inpType}" data-lbl="${esc(lbl)}" onchange="logLivePreviewEvent('Toggled ' + this.dataset.lbl + ': ' + this.checked)" /><span>${esc(lbl)}</span></label>`;
  }
  if (tag.includes("ProgressBar")) {
    const pct = Math.max(0, Math.min(100, Number(attrs.progress || 65)));
    return `<div class="lp-node-progress"><div style="width:${pct}%"></div></div>`;
  }
  if (tag.includes("EditText") || tag.includes("TextInput")) {
    const isPwd = String(attrs.inputType || "").toLowerCase().includes("password");
    return `<input class="lp-node-input" type="${isPwd ? "password" : "text"}" placeholder="${esc(hint || text || "Enter text...")}" data-node-id="${esc(node.id || "field")}" onchange="logLivePreviewEvent('Input #' + this.dataset.nodeId + ' updated')" />`;
  }
  if (tag.includes("Button")) {
    const lbl = text || node.id || "Button";
    return `<button type="button" class="lp-node-btn"${styleAttr} data-lbl="${esc(lbl)}" onclick="logLivePreviewEvent('Button clicked: ' + this.dataset.lbl); toast('App: ' + this.dataset.lbl)">${esc(lbl)}</button>`;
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
    const logsText = r.logs || "No logs yet.";
    State.lpRawLogcatText = logsText;
    renderFilteredLivePreviewLogcat();
    const combinedForCrash = [State.lpInlineLastError || "", r.sandbox_logs || "", logsText].join("\n").trim();
    if (/Exception|Error|CRASH|FATAL|at\s+[A-Za-z0-9_.$]+\([A-Za-z0-9_.-]+\.(?:kt|java):\d+\)/.test(combinedForCrash)) {
      analyzeLivePreviewCrashLogs(combinedForCrash);
    } else {
      renderLivePreviewCrashRecovery(null);
    }
  }
}

async function analyzeLivePreviewCrashLogs(logText) {
  const p = getActiveProject();
  if (!p || !logText || !logText.trim()) return renderLivePreviewCrashRecovery(null);
  const r = await api("POST", `/api/projects/${encodeURIComponent(p.id)}/analyze-crash`, {
    log_text: logText,
    source: "runtime"
  });
  if (r && r.ok && r.has_crash) {
    renderLivePreviewCrashRecovery(r);
  } else {
    renderLivePreviewCrashRecovery(null);
  }
}

function renderLivePreviewCrashRecovery(analysis) {
  State.lpCrashAnalysis = analysis || null;
  const box = document.getElementById("lpCrashRecoveryBox");
  const sumEl = document.getElementById("lpCrashSummary");
  const rowEl = document.getElementById("lpCrashFramesRow");
  const jumpBtn = document.getElementById("btnLpJumpToCrash");
  if (!box) return;
  if (!analysis || !analysis.has_crash) {
    box.style.display = "none";
    if (sumEl) sumEl.textContent = "";
    if (rowEl) rowEl.innerHTML = "";
    if (jumpBtn) jumpBtn.style.display = "none";
    return;
  }
  box.style.display = "block";
  if (sumEl) sumEl.textContent = analysis.exception_summary || "Crash stack frame located in project source.";
  const frames = analysis.frames || [];
  const primary = analysis.primary_frame || frames[0] || null;
  if (jumpBtn) {
    if (primary && primary.path) {
      jumpBtn.style.display = "inline-flex";
      jumpBtn.textContent = `📍 ${primary.file_name}:${primary.line}`;
      jumpBtn.onclick = () => jumpToProjectFileLine(primary.path, primary.line);
    } else {
      jumpBtn.style.display = "none";
    }
  }
  if (rowEl) {
    rowEl.innerHTML = frames.slice(0, 4).map(f =>
      `<button type="button" class="crash-frame-chip mono" data-file-path="${esc(f.path)}" data-line="${Number(f.line || 1)}" onclick="jumpToProjectFileLine(this.dataset.filePath, Number(this.dataset.line || 1))">📍 ${esc(f.path)}:${Number(f.line || 1)}</button>`
    ).join("");
  }
}

async function sendLivePreviewCrashToAi(autoRun = true) {
  const preText = (document.getElementById("lpRuntimeLogPre") && document.getElementById("lpRuntimeLogPre").textContent) || "";
  const errReport = [State.lpInlineLastError || "", preText].filter(Boolean).join("\n").trim();
  if (!errReport) return toast("No Live Preview crash or logcat output yet");

  const analysis = State.lpCrashAnalysis;
  const frames = (analysis && analysis.frames) || [];
  for (const f of frames.slice(0, 3)) {
    if (f && f.path && !State.aiPendingAttachedFiles.includes(f.path)) {
      State.aiPendingAttachedFiles.push(f.path);
    }
  }
  const bundleText = (analysis && analysis.ai_prompt_bundle) ? analysis.ai_prompt_bundle : errReport;
  State.aiPendingBuildLog = errReport;
  if (document.getElementById("aiLogInput")) document.getElementById("aiLogInput").value = errReport;
  renderAiComposerAttachments();

  hideInlineSandboxOverlay(false);
  if (State.view !== "ai") {
    await setAiFloatingOverlayOpen(true);
  } else {
    UI.switchAiTab("agent");
  }
  if (autoRun) {
    sendAiAgentMessage(bundleText, errReport);
  }
}
