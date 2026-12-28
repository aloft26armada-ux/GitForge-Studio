/* GitForge Studio Module: js/boot.js — DOMContentLoaded Event Wiring & Studio Bootstrap */
window.GitForgeModules.push({ name: "boot.js", lines: 1053 });

// ============================================================================
// DELEGATED EVENT DISPATCHER (CSP script-src 'self' — zero inline handlers)
// ============================================================================
function registerDelegatedStudioEvents() {
  document.addEventListener("click", (ev) => {
    const target = ev.target && ev.target.closest ? ev.target.closest("[data-action]") : null;
    if (!target) return;
    const action = target.dataset.action;
    const d = target.dataset;
    switch (action) {
      // Navigation & Modals
      case "switch-view":
        UI.switchView(d.targetView || d.view);
        break;
      case "new-project-modal":
        UI.switchView("projects");
        UI.openCreateProjectModal();
        break;
      case "close-modal":
        UI.closeModal(d.modal);
        break;

      // Projects
      case "select-project":
        selectProject(d.projectId);
        break;
      case "duplicate-project":
        duplicateProject(d.pid, d.pname);
        break;
      case "delete-project":
        deleteProject(d.projectId);
        break;
      case "toggle-project-config":
        toggleProjectConfig(d.projectId);
        break;
      case "save-project-config":
        saveProjectConfig(d.projectId, target);
        break;

      // Code Editor
      case "toggle-ide-folder":
        toggleIdeFolder(d.folderPath);
        break;
      case "open-ide-file":
        if (d.line !== undefined) {
          openIdeFile(d.filePath, d.focusTab === "true", Number(d.line || 1));
        } else {
          openIdeFile(d.filePath, d.focusTab === "true");
        }
        break;
      case "switch-ide-tab":
        switchIdeTab(d.tabPath);
        break;
      case "close-ide-tab":
        ev.stopPropagation();
        closeIdeTab(d.closePath);
        break;
      case "jump-file-line":
        jumpToProjectFileLine(d.filePath, Number(d.line || 1));
        break;

      // Live Preview
      case "select-inspected-view":
        selectInspectedViewIndex(Number(d.viewIdx));
        break;
      case "toggle-inline-fullscreen":
        toggleInlineSandboxFullscreen();
        break;
      case "lp-build-reload":
        triggerLivePreviewBuildAndReload(d.force !== "false");
        break;
      case "lp-node-btn":
        logLivePreviewEvent("Button clicked: " + (d.lbl || ""));
        toast("App: " + (d.lbl || ""));
        break;
      case "lp-node-tab":
        if (target.parentElement) {
          target.parentElement.querySelectorAll(".lp-node-tab").forEach(b => b.classList.remove("active"));
        }
        target.classList.add("active");
        logLivePreviewEvent("Tab selected: " + (d.lbl || ""));
        break;

      // Build Center & Artifacts
      case "install-artifact":
        installNativeApk(d.artId, d.artType);
        break;
      case "rename-artifact":
        renameExportArtifact(d.artId, d.artName);
        break;
      case "delete-artifact":
        deleteExportArtifact(d.artId, d.artName, d.buildId);
        break;
      case "analyze-artifact":
        analyzeHistoryArtifact(d.buildId, d.artId);
        break;
      case "toggle-history-details":
        toggleHistoryArtifactDetails(d.buildId);
        break;
      case "view-build-logs":
        viewBuildLogs(d.buildId, true);
        break;
      case "copy-build-failure":
        copyBuildFailureById(d.buildId, target);
        break;

      // Signing & Templates
      case "assign-signing":
        assignSigningToActiveProject(d.signingId);
        break;
      case "delete-signing":
        deleteSigning(d.signingId);
        break;
      case "create-from-template":
        createFromTemplate(d.tplId, d.tplTitle, d.tplLang, d.tplUi);
        break;

      // GitHub
      case "gh-visual-diff":
        openGhVisualDiff(d.diffPath);
        break;
      case "gh-unstage-file":
        toggleGhFileStage(d.rmPath, false);
        renderGhFilePicker();
        break;

      // AI Assistant
      case "toggle-ai-skill":
        toggleAiSkillPack(d.skillId);
        break;
      case "ai-clear-build-log":
        State.aiPendingBuildLog = "";
        renderAiComposerAttachments();
        break;
      case "ai-rm-attached-file":
        State.aiPendingAttachedFiles = State.aiPendingAttachedFiles.filter(x => x !== d.rmFile);
        renderAiComposerAttachments();
        break;
      case "ai-resolve-approval":
        resolveAiToolApproval(d.approvalId, d.approved === "true");
        break;
      case "ai-rollback-turn":
        rollbackAiTurnCheckpoint(d.patchBatchId);
        break;
      case "ai-build-apk":
        setAiFloatingOverlayOpen(false);
        UI.switchView("build");
        startBuild();
        break;

      // Resource Manager & PRoot Linux
      case "verify-resource":
        verifyResource(d.resId);
        break;
      case "toggle-pin-resource":
        togglePinResource(d.resId, d.pinned === "true");
        break;
      case "remove-resource":
        removeResource(d.resId);
        break;
      case "proot-launch":
        prootLaunchDesktop(d.alias);
        break;
      case "proot-shell":
        openProotInteractiveShell(d.alias);
        break;
      case "proot-setup-de":
        prootSetupDesktop(d.alias);
        break;
      case "proot-backup":
        prootBackupDistro(d.alias);
        break;
      case "proot-reset":
        prootResetDistro(d.alias);
        break;
      case "proot-remove":
        prootRemoveDistro(d.alias);
        break;
      case "proot-install-preset":
        prootInstallPreset(d.alias, d.withDesktop === "true");
        break;
      case "proot-install-app":
        prootInstallDesktopApp(d.appId, d.appName, d.installed === "true");
        break;
      case "proot-restore-backup":
        prootRestoreBackup(d.backupName);
        break;
    }
  });

  document.addEventListener("change", (ev) => {
    const target = ev.target && ev.target.closest ? ev.target.closest("[data-change-action]") : null;
    if (!target) return;
    const action = target.dataset.changeAction;
    const d = target.dataset;
    switch (action) {
      case "lp-toggle":
        logLivePreviewEvent("Toggled " + (d.lbl || "") + ": " + target.checked);
        break;
      case "lp-input":
        logLivePreviewEvent("Input #" + (d.nodeId || "field") + " updated");
        break;
      case "gh-stage-file":
        toggleGhFileStage(d.gitChg || d.ghFile, target.checked);
        break;
      case "gh-stage-folder":
        toggleGhFolderStage(d.ghFolder, target.checked);
        break;
    }
  });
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
  registerDelegatedStudioEvents();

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
    resetIdeTabsOnProjectSwitch();
    State.ghStagedPaths = new Set();
    State.ghStageAllActive = false;
    UI.switchView(State.view);
  };
  document.getElementById("btnQuickBuild").onclick = () => startBuild(false);

  // Projects actions
  document.getElementById("btnNewProject").onclick = () => UI.openCreateProjectModal();
  document.getElementById("btnConfirmCreateProject").onclick = async () => {
    const stack = (document.getElementById("npAgpStack") && document.getElementById("npAgpStack").value) || "agp9";
    const isAgp9 = stack === "agp9";
    const lang = document.getElementById("npLang").value;
    const ui = document.getElementById("npUi").value;
    const sdk = Number(document.getElementById("npSdk").value || (isAgp9 ? 36 : 35));
    const tplId = isAgp9 && lang === "kotlin"
      ? (ui === "compose" ? "agp9_compose_m3" : "agp9_kotlin_xml")
      : (ui === "compose" ? "kotlin_compose" : (lang === "java" ? "java_native" : "kotlin_xml"));
    const r = await api("POST", "/api/projects", {
      name: document.getElementById("npName").value || "My Android App",
      package_name: document.getElementById("npPkg").value,
      language: lang,
      ui_framework: ui,
      template_id: tplId,
      configuration: {
        agp_version: isAgp9 ? "9.0.0" : "8.6.1",
        gradle_version: isAgp9 ? "9.0.0" : "8.7",
        compile_sdk: sdk,
        target_sdk: sdk,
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
  document.getElementById("btnLpToggleInspector").onclick = () => setLivePreviewInspectorEnabled(!State.lpInspectorEnabled);
  document.getElementById("btnLpCaptureHierarchy").onclick = captureLivePreviewViewHierarchy;
  document.getElementById("btnLpAskAiWidget").onclick = askAiAboutInspectedWidget;
  document.querySelectorAll("#lpLogcatLevelChips [data-log-level]").forEach(btn => {
    btn.addEventListener("click", () => {
      State.lpLogcatLevel = btn.dataset.logLevel || "ALL";
      document.querySelectorAll("#lpLogcatLevelChips [data-log-level]").forEach(b => {
        b.classList.toggle("active", b === btn);
        b.classList.toggle("btn-secondary", b === btn);
        b.classList.toggle("btn-ghost", b !== btn);
      });
      renderFilteredLivePreviewLogcat();
    });
  });
  document.getElementById("lpLogcatSearchInput").addEventListener("input", (e) => {
    State.lpLogcatQuery = e.target.value || "";
    renderFilteredLivePreviewLogcat();
  });
  document.getElementById("btnLpCopyLogcat").onclick = () => {
    const txt = (document.getElementById("lpRuntimeLogPre") && document.getElementById("lpRuntimeLogPre").textContent) || "";
    copyTextReliably(txt, "Copied filtered Logcat");
  };
  document.getElementById("btnLpSendLogToAi").onclick = () => sendLivePreviewCrashToAi(false);
  document.getElementById("btnLpFixCrashWithAi").onclick = () => sendLivePreviewCrashToAi(true);
  document.getElementById("btnLpRefreshLogcat").onclick = refreshLivePreviewLogcat;
  document.getElementById("btnLpClearLogcat").onclick = () => {
    State.lpRuntimeEvents = [];
    State.lpRawLogcatText = "";
    State.lpInlineLastError = "";
    renderLivePreviewCrashRecovery(null);
    renderFilteredLivePreviewLogcat();
  };

  // Code Editor — Containerless Flow, 2D Scroll, Pinch Zoom & Compact Search Toggle
  initIdePinchAndScroll();
  applyIdeZoomStyle(State.ideFontSize, false);
  const ta = document.getElementById("ideTextarea");
  ta.addEventListener("input", () => {
    const tab = getActiveIdeTab();
    if (tab) {
      tab.content = ta.value;
      tab.dirty = tab.content !== tab.savedContent;
      renderIdeTabBar();
    }
    updateLineNumbers();
    renderIdeSyntaxHighlight();
    pushIdeUndoSnapshot(false);
    document.getElementById("ideSaveStatus").textContent = "Unsaved changes...";
    clearTimeout(State.autosaveTimer);
    State.autosaveTimer = setTimeout(() => saveIdeFile(true), 1200);
  });
  ta.addEventListener("keydown", (e) => {
    if (e.key === "Tab") {
      e.preventDefault();
      insertIdeSymbolOrPair("  ", null);
      return;
    }
    if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === "s") {
      e.preventDefault();
      saveIdeFile(false);
    } else if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === "z" && !e.shiftKey) {
      e.preventDefault();
      ideUndo();
    } else if ((e.ctrlKey || e.metaKey) && (e.key.toLowerCase() === "y" || (e.shiftKey && e.key.toLowerCase() === "z"))) {
      e.preventDefault();
      ideRedo();
    } else if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === "g") {
      e.preventDefault();
      promptIdeGoToLine();
    }
  });
  document.getElementById("btnIdeToggleHighlight").onclick = () => {
    State.ideSyntaxEnabled = !State.ideSyntaxEnabled;
    try { localStorage.setItem("apkbuilder_ide_syntax", String(State.ideSyntaxEnabled)); } catch (e) {}
    renderIdeSyntaxHighlight();
    toast(State.ideSyntaxEnabled ? "Syntax highlighting enabled" : "Plain text editor mode");
  };
  document.getElementById("btnIdeUndo").onclick = ideUndo;
  document.getElementById("btnIdeRedo").onclick = ideRedo;
  document.getElementById("btnIdeFormat").onclick = formatActiveIdeCode;
  document.getElementById("btnIdeGoToLine").onclick = promptIdeGoToLine;
  document.querySelectorAll("#ideSymbolBar [data-ide-sym], #ideSymbolBar [data-ide-pair]").forEach(btn => {
    btn.addEventListener("pointerdown", (e) => { e.preventDefault(); });
    btn.addEventListener("click", () => {
      insertIdeSymbolOrPair(btn.dataset.ideSym || "", btn.dataset.idePair || "");
    });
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
    const caseSens = !!(document.getElementById("chkIdeSearchCase") && document.getElementById("chkIdeSearchCase").checked);
    const useRegex = !!(document.getElementById("chkIdeSearchRegex") && document.getElementById("chkIdeSearchRegex").checked);
    const r = await api("POST", `/api/projects/${p.id}/search`, { query: q, case_sensitive: caseSens, regex: useRegex });
    const resEl = document.getElementById("ideSearchResults");
    if (!r.ok) {
      resEl.innerHTML = `<div class="muted mt-8" style="color:var(--red)">${esc(r.error || "Search failed")}</div>`;
      return;
    }
    const hits = r.hits || [];
    const fileSet = new Set(hits.map(h => h.path));
    resEl.innerHTML = hits.length
      ? (`<div class="muted mono" style="font-size:11px;padding:2px 4px">${hits.length} match(es) in ${fileSet.size} file(s)</div>` +
        hits.map(h => `<div class="tree-row mono" style="font-size:11.5px" data-action="open-ide-file" data-file-path="${esc(h.path)}" data-line="${Number(h.line || 1)}" data-focus-tab="false"><strong style="color:var(--accent)">${esc(h.path)}:${Number(h.line || 1)}</strong> — ${esc(h.preview)}</div>`).join(""))
      : `<div class="muted mt-8">No matches</div>`;
  };
  document.getElementById("btnIdeClearSearch").onclick = () => {
    const resEl = document.getElementById("ideSearchResults");
    if (resEl) resEl.innerHTML = "";
    const qEl = document.getElementById("ideSearchQuery");
    if (qEl) qEl.value = "";
  };
  document.getElementById("btnIdeReplace").onclick = async () => {
    const p = getActiveProject();
    if (!p) return;
    const q = document.getElementById("ideSearchQuery").value;
    const rep = document.getElementById("ideReplaceText").value;
    const caseSens = !!(document.getElementById("chkIdeSearchCase") && document.getElementById("chkIdeSearchCase").checked);
    const useRegex = !!(document.getElementById("chkIdeSearchRegex") && document.getElementById("chkIdeSearchRegex").checked);
    if (!q || !confirm(`Replace all occurrences of "${q}" with "${rep}" across project?`)) return;
    const r = await api("POST", `/api/projects/${p.id}/search`, { query: q, replace: rep, case_sensitive: caseSens, regex: useRegex });
    if (!r.ok) return toast(r.error || "Replace failed");
    const affected = new Set((r.hits || []).map(h => h.path));
    toast(`Replaced in ${(r.hits || []).length} line(s) across ${affected.size} file(s)`);
    for (const tab of [...State.ideTabs]) {
      if (affected.has(tab.path)) {
        await openIdeFile(tab.path, false, 0, true);
      }
    }
    if (State.activeFilePath) await openIdeFile(State.activeFilePath, false, 0, true);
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
  document.getElementById("aiSessionSelect").onchange = async (e) => {
    const chosenId = (e.target.value || "").trim();
    if (!chosenId) return;
    State.aiSessionId = chosenId;
    await syncAiAgentSession();
    const drawer = document.getElementById("aiAuditDrawer");
    if (drawer && drawer.style.display !== "none") loadAiAuditLog();
  };
  document.getElementById("btnAiDeleteSession").onclick = async () => {
    if (!State.aiSessionId) return;
    if (!confirm("Delete this saved AI session and its tool audit history?")) return;
    await api("DELETE", `/api/ai/agent/sessions/${encodeURIComponent(State.aiSessionId)}`);
    State.aiSessionId = "";
    await syncAiAgentSession();
    await loadSavedAiSessionsList();
    toast("Deleted saved AI session");
  };
  document.getElementById("btnAiToggleAudit").onclick = () => {
    const drawer = document.getElementById("aiAuditDrawer");
    if (!drawer) return;
    const open = drawer.style.display === "none";
    drawer.style.display = open ? "block" : "none";
    if (open) loadAiAuditLog();
  };
  document.getElementById("btnAiRefreshAudit").onclick = loadAiAuditLog;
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
          <button class="btn btn-primary btn-xs" data-action="switch-view" data-target-view="build">Review Build Preparation</button>
          <button class="btn btn-secondary btn-xs" data-action="switch-view" data-target-view="preview">📱 Open Live Preview</button>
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
      loadGithubProjectFiles(),
      loadLocalGitStatus(true)
    ]);
  };
  document.getElementById("btnGhReloadFiles").onclick = () => { loadGithubProjectFiles(); loadLocalGitStatus(true); };
  document.getElementById("btnGhGitFetch").onclick = runGhGitFetch;
  document.getElementById("btnGhGitPull").onclick = runGhGitPullRebase;
  document.getElementById("btnGhGitStash").onclick = () => runGhGitStash("push");
  document.getElementById("btnGhGitStashPop").onclick = () => runGhGitStash("pop");
  document.getElementById("btnGhGitStatusRefresh").onclick = () => loadLocalGitStatus(false);
  document.getElementById("btnGhCheckoutLocalBranch").onclick = () => runGhCheckoutLocalBranch(false);
  document.getElementById("btnGhCreateLocalBranch").onclick = () => runGhCheckoutLocalBranch(true);
  document.getElementById("btnGhStageChangedOnly").onclick = stageOnlyChangedGitFiles;
  document.getElementById("btnGhDiffClose").onclick = () => {
    const b = document.getElementById("ghVisualDiffBox");
    if (b) b.style.display = "none";
  };
  document.getElementById("btnGhDiffOpenEditor").onclick = () => {
    if (State.ghCurrentDiffPath) jumpToProjectFileLine(State.ghCurrentDiffPath, 1);
  };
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
      ai_max_steps_per_turn: Number(document.getElementById("setAiMaxSteps").value || 12),
      ai_max_tokens_per_turn: Number(document.getElementById("setAiMaxTokens").value || 60000)
    });
    if (r.ok) {
      applyCustomThemeColors(colors, false);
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
  loadAiSkillCatalog();
  updateAiChatHeadVisibility();

  getStudioAuthToken();
  const initialHash = (window.location.hash || "").replace(/^#/, "").split("&")[0];
  const hasBgBuild = await syncActiveBackgroundBuild(!initialHash);
  if (initialHash && document.getElementById("view-" + initialHash)) {
    UI.switchView(initialHash);
  } else if (!hasBgBuild) {
    await loadDashboard();
  }
});
