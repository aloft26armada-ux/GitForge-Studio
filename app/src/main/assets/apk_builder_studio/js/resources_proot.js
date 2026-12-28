/* GitForge Studio Module: js/resources_proot.js — Resource Cache Manager & PRoot Linux / Embedded X11 */
window.GitForgeModules.push({ name: "resources_proot.js", lines: 416 });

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
          <button class="btn btn-ghost btn-xs" data-action="verify-resource" data-res-id="${esc(r.id)}">Verify</button>
          <button class="btn btn-ghost btn-xs" data-action="toggle-pin-resource" data-res-id="${esc(r.id)}" data-pinned="${!r.pinned ? "true" : "false"}">${r.pinned ? "📌 Unpin" : "Pin"}</button>
          <button class="btn btn-danger btn-xs" data-action="remove-resource" data-res-id="${esc(r.id)}">Remove</button>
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
  const wsPill = document.getElementById("prootWorkspacePill");
  if (wsPill) {
    const mount = st.workspace_guest_mount || "/workspace";
    wsPill.textContent = `📂 ${mount} Mounted`;
    wsPill.title = `Projects auto-mounted: ${st.workspace_host_dir || "$HOME/apkbuilder-projects"} -> ${mount}`;
  }
  const sub = document.getElementById("prootStorageSub");
  if (sub) {
    const freeStr = st.free_bytes ? `Free storage: ${fmtBytes(st.free_bytes)} · ` : "";
    sub.textContent = `${freeStr}Embedded Termux:X11 (:lorie) · Projects mounted at ${st.workspace_guest_mount || "/workspace"}`;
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
        ? `<button type="button" class="btn btn-primary btn-xs" data-action="proot-launch" data-alias="${esc(d.alias)}">🖥 Launch X11</button>
           <button type="button" class="btn btn-secondary btn-xs" data-action="proot-shell" data-alias="${esc(d.alias)}">⌘ Shell</button>
           <button type="button" class="btn btn-ghost btn-xs" data-action="proot-setup-de" data-alias="${esc(d.alias)}">⚙ Setup DE</button>
           <button type="button" class="btn btn-ghost btn-xs" data-action="proot-backup" data-alias="${esc(d.alias)}">💾 Backup</button>
           <button type="button" class="btn btn-ghost btn-xs" data-action="proot-reset" data-alias="${esc(d.alias)}">🔄 Reset</button>
           <button type="button" class="btn btn-danger btn-xs" data-action="proot-remove" data-alias="${esc(d.alias)}">🗑 Remove</button>`
        : `<button type="button" class="btn btn-primary btn-xs" data-action="proot-install-preset" data-alias="${esc(d.alias)}" data-with-desktop="true">⬇ Install + Desktop</button>
           <button type="button" class="btn btn-secondary btn-xs" data-action="proot-install-preset" data-alias="${esc(d.alias)}" data-with-desktop="false">⬇ Base CLI Only</button>`;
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
        <button type="button" class="proot-app-tile ${a.installed ? "installed" : ""}" title="${esc(a.description || a.name)}" data-action="proot-install-app" data-app-id="${esc(a.id)}" data-app-name="${esc(a.name)}" data-installed="${a.installed ? "true" : "false"}">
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
      <button type="button" class="btn btn-secondary btn-xs" data-action="proot-restore-backup" data-backup-name="${esc(b.name)}">↺ Restore</button>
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
