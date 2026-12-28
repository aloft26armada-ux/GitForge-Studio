/* GitForge Studio Module: js/exports_settings.js — Keystores, Artifact Exports, AGP 9 Templates & Theme Settings */
window.GitForgeModules.push({ name: "exports_settings.js", lines: 352 });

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
    window.location.href = withAuthToken(`/api/artifacts/${encodeURIComponent(artifactId)}/download`);
    return;
  }
  if (window.AndroidApkBuilder && window.AndroidApkBuilder.installArtifact) {
    window.AndroidApkBuilder.installArtifact(artifactId);
  } else {
    window.location.href = withAuthToken(`/api/artifacts/${encodeURIComponent(artifactId)}/download`);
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
  document.getElementById("templatesGrid").innerHTML = State.templates.map(t => {
    const agp = t.agp_version || "8.6.1";
    const isAgp9 = String(agp).startsWith("9.");
    return `
    <div class="template-item">
      <div class="card-head">
        <strong>${esc(t.title)}</strong>
        <div class="toolbar-row" style="gap:4px">
          <span class="pill ${isAgp9 ? "pill-green" : "pill-muted"} mono">AGP ${esc(agp)}</span>
          <span class="pill pill-blue">${esc(t.language)}</span>
        </div>
      </div>
      <p class="muted">${esc(t.description)}</p>
      <button class="btn btn-primary btn-sm" data-tpl-id="${esc(t.id)}" data-tpl-title="${esc(t.title)}" data-tpl-lang="${esc(t.language)}" data-tpl-ui="${esc(t.ui_framework)}" onclick="createFromTemplate(this.dataset.tplId, this.dataset.tplTitle, this.dataset.tplLang, this.dataset.tplUi)">Use Template</button>
    </div>`;
  }).join("");
}

async function createFromTemplate(id, title, lang, ui) {
  const tpl = (State.templates || []).find(x => x.id === id) || {};
  const cfg = tpl.agp_version ? {
    agp_version: tpl.agp_version,
    gradle_version: tpl.gradle_version || (String(tpl.agp_version).startsWith("9.") ? "9.0.0" : "8.7"),
    compile_sdk: tpl.compile_sdk || (String(tpl.agp_version).startsWith("9.") ? 36 : 35),
    target_sdk: tpl.compile_sdk || (String(tpl.agp_version).startsWith("9.") ? 36 : 35)
  } : undefined;
  const r = await api("POST", "/api/projects", {
    name: title.split(" ")[0] + " App",
    language: lang,
    ui_framework: ui,
    template_id: id,
    configuration: cfg
  });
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
  document.getElementById("setAiMaxSteps").value = r.ai_max_steps_per_turn || 12;
  document.getElementById("setAiMaxTokens").value = r.ai_max_tokens_per_turn !== undefined ? r.ai_max_tokens_per_turn : 60000;
  document.getElementById("setEnvInfo").textContent =
    `Global Cache Dir: ${r.cache_root}\nProjects Root: ${r.projects_root}\nAI Provider Connected: ${r.ai_connected ? "Yes" : "No (configure in AI Assistant -> API Key & Models)"}`;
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
