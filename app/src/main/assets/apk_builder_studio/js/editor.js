/* GitForge Studio Module: js/editor.js — Mobile Code Editor, Tabs, Offline Syntax & Symbol Bar */
window.GitForgeModules.push({ name: "editor.js", lines: 917 });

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
  const hl = document.getElementById("ideHighlightLayer");
  const stack = document.getElementById("ideEditorStack");
  if (hl) {
    hl.style.width = finalW + "px";
    hl.style.height = finalH + "px";
  }
  if (stack) {
    stack.style.width = finalW + "px";
    stack.style.height = finalH + "px";
  }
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

function resetIdeTabsOnProjectSwitch() {
  State.activeFilePath = "";
  State.ideExpandedDirs = new Set();
  State.ideTabs = [];
  const ta = document.getElementById("ideTextarea");
  if (ta) ta.value = "";
  const hl = document.getElementById("ideHighlightLayer");
  if (hl) hl.innerHTML = "";
  const activeLbl = document.getElementById("ideActiveFile");
  if (activeLbl) activeLbl.textContent = "Select a file...";
  renderIdeTabBar();
  updateIdeUndoRedoButtons();
}

function getActiveIdeTab() {
  if (!State.activeFilePath) return null;
  return State.ideTabs.find(t => t.path === State.activeFilePath) || null;
}

function syncCurrentTabStateFromDom() {
  const tab = getActiveIdeTab();
  const ta = document.getElementById("ideTextarea");
  const vp = document.getElementById("ideCodeViewport");
  if (!tab || !ta) return;
  tab.content = ta.value;
  tab.dirty = tab.content !== tab.savedContent;
  tab.selStart = ta.selectionStart || 0;
  tab.selEnd = ta.selectionEnd || 0;
  if (vp) {
    tab.scrollTop = vp.scrollTop;
    tab.scrollLeft = vp.scrollLeft;
  }
}

function renderIdeTabBar() {
  const bar = document.getElementById("ideTabBar");
  if (!bar) return;
  if (!State.ideTabs || !State.ideTabs.length) {
    bar.style.display = "none";
    bar.innerHTML = "";
    return;
  }
  bar.style.display = "flex";
  bar.innerHTML = State.ideTabs.map(t => {
    const baseName = t.path.includes("/") ? t.path.split("/").pop() : t.path;
    const isActive = t.path === State.activeFilePath;
    return `<div class="ide-tab mono ${isActive ? "active" : ""}" role="tab" aria-selected="${isActive}" title="${esc(t.path)}" data-tab-path="${esc(t.path)}" onclick="switchIdeTab(this.dataset.tabPath)">
      <span>${esc(baseName)}</span>
      ${t.dirty ? `<span class="ide-tab-dirty" title="Unsaved changes">•</span>` : ""}
      <button type="button" class="ide-tab-close" title="Close tab" data-close-path="${esc(t.path)}" onclick="event.stopPropagation(); closeIdeTab(this.dataset.closePath)">×</button>
    </div>`;
  }).join("");
}

function activateIdeTabObj(tab, targetLine = 0) {
  if (!tab) return;
  State.activeFilePath = tab.path;
  expandAncestorFolders(tab.path);
  const activeEl = document.getElementById("ideActiveFile");
  if (activeEl) activeEl.textContent = tab.path;
  const ext = tab.path.includes(".") ? tab.path.split(".").pop().toUpperCase() : "TEXT";
  const langEl = document.getElementById("ideLangBadge");
  if (langEl) langEl.textContent = ext;
  const statusEl = document.getElementById("ideSaveStatus");
  if (statusEl) statusEl.textContent = tab.dirty ? "Unsaved changes..." : "Autosave Ready";
  const ta = document.getElementById("ideTextarea");
  if (ta) {
    ta.value = tab.content || "";
  }
  updateLineNumbers();
  renderIdeSyntaxHighlight();
  renderIdeTabBar();
  renderIdeFileTree();
  updateIdeUndoRedoButtons();

  if (targetLine > 0) {
    scrollIdeToLine(targetLine);
  } else {
    const vp = document.getElementById("ideCodeViewport");
    if (vp) {
      vp.scrollTop = tab.scrollTop || 0;
      vp.scrollLeft = tab.scrollLeft || 0;
    }
  }
}

function switchIdeTab(path) {
  if (!path || path === State.activeFilePath) return;
  syncCurrentTabStateFromDom();
  const target = State.ideTabs.find(t => t.path === path);
  if (target) activateIdeTabObj(target, 0);
}

function closeIdeTab(path) {
  const idx = State.ideTabs.findIndex(t => t.path === path);
  if (idx < 0) return;
  const tab = State.ideTabs[idx];
  if (tab.dirty && !confirm(`Close "${path}" with unsaved changes?`)) return;
  State.ideTabs.splice(idx, 1);
  if (State.activeFilePath === path) {
    if (State.ideTabs.length) {
      const next = State.ideTabs[Math.min(idx, State.ideTabs.length - 1)];
      activateIdeTabObj(next, 0);
    } else {
      State.activeFilePath = "";
      const ta = document.getElementById("ideTextarea");
      if (ta) ta.value = "";
      const hl = document.getElementById("ideHighlightLayer");
      if (hl) hl.innerHTML = "";
      const activeEl = document.getElementById("ideActiveFile");
      if (activeEl) activeEl.textContent = "Select a file...";
      updateLineNumbers();
      renderIdeTabBar();
      renderIdeFileTree();
      updateIdeUndoRedoButtons();
    }
  } else {
    renderIdeTabBar();
  }
}

async function openIdeFile(path, closeDrawerAfter = false, targetLine = 0, forceReload = false) {
  const p = getActiveProject();
  if (!p || !path) return;
  syncCurrentTabStateFromDom();

  let existing = State.ideTabs.find(t => t.path === path);
  if (existing && !forceReload) {
    activateIdeTabObj(existing, targetLine);
    if (closeDrawerAfter) setIdeFilesDrawerOpen(false);
    return;
  }

  const r = await api("GET", `/api/projects/${p.id}/file?path=${encodeURIComponent(path)}`);
  if (!r.ok) return toast(r.error || "Could not open file");
  const content = r.content || "";
  if (existing) {
    existing.content = content;
    existing.savedContent = content;
    existing.dirty = false;
    existing.undoStack = [content];
    existing.redoStack = [];
  } else {
    existing = {
      path,
      content,
      savedContent: content,
      dirty: false,
      undoStack: [content],
      redoStack: [],
      scrollTop: 0,
      scrollLeft: 0,
      selStart: 0,
      selEnd: 0
    };
    State.ideTabs.push(existing);
    if (State.ideTabs.length > 12) {
      const dropIdx = State.ideTabs.findIndex(t => !t.dirty && t.path !== path);
      if (dropIdx >= 0) State.ideTabs.splice(dropIdx, 1);
    }
  }
  activateIdeTabObj(existing, targetLine);
  if (closeDrawerAfter) setIdeFilesDrawerOpen(false);
}

function pushIdeUndoSnapshot(immediate = false) {
  const tab = getActiveIdeTab();
  const ta = document.getElementById("ideTextarea");
  if (!tab || !ta) return;
  const commit = () => {
    const val = ta.value;
    if (!tab.undoStack.length || tab.undoStack[tab.undoStack.length - 1] !== val) {
      tab.undoStack.push(val);
      if (tab.undoStack.length > 80) tab.undoStack.shift();
      tab.redoStack = [];
      updateIdeUndoRedoButtons();
    }
  };
  clearTimeout(State.ideUndoDebounceTimer);
  if (immediate) commit();
  else State.ideUndoDebounceTimer = setTimeout(commit, 350);
}

function updateIdeUndoRedoButtons() {
  const tab = getActiveIdeTab();
  const u = document.getElementById("btnIdeUndo");
  const r = document.getElementById("btnIdeRedo");
  if (u) u.disabled = !(tab && tab.undoStack.length > 1);
  if (r) r.disabled = !(tab && tab.redoStack.length > 0);
}

function ideUndo() {
  const tab = getActiveIdeTab();
  const ta = document.getElementById("ideTextarea");
  if (!tab || !ta) return;
  clearTimeout(State.ideUndoDebounceTimer);
  if (tab.undoStack[tab.undoStack.length - 1] !== ta.value) {
    tab.undoStack.push(ta.value);
  }
  if (tab.undoStack.length <= 1) return;
  const cur = tab.undoStack.pop();
  tab.redoStack.push(cur);
  const prev = tab.undoStack[tab.undoStack.length - 1];
  ta.value = prev;
  tab.content = prev;
  tab.dirty = tab.content !== tab.savedContent;
  updateLineNumbers();
  renderIdeSyntaxHighlight();
  renderIdeTabBar();
  updateIdeUndoRedoButtons();
  ta.focus();
}

function ideRedo() {
  const tab = getActiveIdeTab();
  const ta = document.getElementById("ideTextarea");
  if (!tab || !ta || !tab.redoStack.length) return;
  const next = tab.redoStack.pop();
  tab.undoStack.push(next);
  ta.value = next;
  tab.content = next;
  tab.dirty = tab.content !== tab.savedContent;
  updateLineNumbers();
  renderIdeSyntaxHighlight();
  renderIdeTabBar();
  updateIdeUndoRedoButtons();
  ta.focus();
}

function insertIdeSymbolOrPair(sym, pair) {
  const ta = document.getElementById("ideTextarea");
  if (!ta) return;
  const tab = getActiveIdeTab();
  if (tab && tab.undoStack[tab.undoStack.length - 1] !== ta.value) {
    tab.undoStack.push(ta.value);
  }
  const start = ta.selectionStart || 0;
  const end = ta.selectionEnd || 0;
  const val = ta.value;
  let nextVal;
  let caretPos;
  if (pair && pair.length === 2) {
    const open = pair[0], close = pair[1];
    const selected = val.slice(start, end);
    nextVal = val.slice(0, start) + open + selected + close + val.slice(end);
    caretPos = selected.length ? (start + 1 + selected.length + 1) : (start + 1);
  } else {
    const ins = sym || "";
    nextVal = val.slice(0, start) + ins + val.slice(end);
    caretPos = start + ins.length;
  }
  ta.value = nextVal;
  ta.focus();
  ta.setSelectionRange(caretPos, caretPos);
  ta.dispatchEvent(new Event("input"));
  pushIdeUndoSnapshot(true);
}

function promptIdeGoToLine() {
  const ta = document.getElementById("ideTextarea");
  if (!ta || !State.activeFilePath) return toast("Open a file first");
  const totalLines = (ta.value.match(/\n/g) || []).length + 1;
  const raw = prompt(`Go to line (1–${totalLines}):`, "1");
  if (raw === null) return;
  const num = parseInt(raw.trim(), 10);
  if (!num || num < 1) return;
  scrollIdeToLine(num);
}

function formatActiveIdeCode() {
  const ta = document.getElementById("ideTextarea");
  const path = State.activeFilePath || "";
  if (!ta || !path) return toast("Open a file first");
  const tab = getActiveIdeTab();
  if (tab && tab.undoStack[tab.undoStack.length - 1] !== ta.value) {
    tab.undoStack.push(ta.value);
  }
  const ext = path.includes(".") ? path.split(".").pop().toLowerCase() : "";
  let formatted = ta.value;
  try {
    if (ext === "json") {
      formatted = JSON.stringify(JSON.parse(ta.value), null, 2) + "\n";
    } else if (ext === "xml" || ext === "html") {
      let indent = 0;
      formatted = ta.value.split(/\r?\n/).map(raw => {
        const t = raw.trim();
        if (!t) return "";
        if (/^<\//.test(t)) indent = Math.max(0, indent - 1);
        const line = "  ".repeat(indent) + t;
        if (/^<[A-Za-z][^>]*[^/]>$/.test(t) && !/<\/[^>]+>$/.test(t) && !/^<!/.test(t) && !/^<\?/.test(t)) {
          indent++;
        }
        return line;
      }).join("\n");
    } else {
      let indent = 0;
      const unit = (ext === "java" || ext === "kt" || ext === "kts" || ext === "gradle") ? "    " : "  ";
      formatted = ta.value.split(/\r?\n/).map(raw => {
        const t = raw.trim();
        if (!t) return "";
        if (/^[}\])]/.test(t)) indent = Math.max(0, indent - 1);
        const line = unit.repeat(indent) + t;
        const opens = (t.match(/\{/g) || []).length;
        const closes = (t.match(/\}/g) || []).length;
        if (opens > closes) indent += (opens - closes);
        else if (closes > opens && !/^[}\])]/.test(t)) indent = Math.max(0, indent - (closes - opens));
        return line;
      }).join("\n");
    }
  } catch (e) {
    return toast("Format skipped: " + (e.message || "syntax error"));
  }
  if (formatted !== ta.value) {
    ta.value = formatted;
    ta.dispatchEvent(new Event("input"));
    pushIdeUndoSnapshot(true);
    toast("Formatted " + (path.includes("/") ? path.split("/").pop() : path));
  } else {
    toast("Already formatted");
  }
}

// Offline Zero-CDN Single-Pass Syntax Highlighter (Kotlin, Java, XML, HTML, Gradle, JS, CSS, JSON, C/C++, Shell)
const IDE_KEYWORDS_BY_LANG = {
  code: new Set([
    "package","import","class","interface","object","enum","sealed","data","open","abstract","final","override",
    "public","private","protected","internal","static","volatile","synchronized","transient","native",
    "fun","val","var","const","lateinit","companion","init","constructor","super","this","void","new",
    "if","else","when","switch","case","default","for","while","do","break","continue","return","throw","try","catch","finally",
    "is","as","in","out","by","where","suspend","inline","noinline","crossinline","reified","typealias",
    "true","false","null","implements","extends","throws","instanceof","assert",
    "function","let","async","await","export","from","typeof","delete","of","def","task","plugins","dependencies","android",
    "struct","typedef","sizeof","include","define","ifdef","ifndef","endif","auto","constexpr","namespace","using","template"
  ]),
  sh: new Set([
    "if","then","else","elif","fi","for","while","do","done","case","esac","in","function","return","exit","export","unset","local","exec","set","shift"
  ])
};

function highlightCodeSyntax(code, filePath) {
  const ext = (filePath && filePath.includes(".")) ? filePath.split(".").pop().toLowerCase() : "";
  const isXml = ext === "xml" || ext === "html" || ext === "svg";
  const isJson = ext === "json";
  const isSh = ext === "sh" || ext === "bash" || ext === "zsh" || ext === "properties" || ext === "yml" || ext === "yaml";
  const isCss = ext === "css";
  const kwSet = isSh ? IDE_KEYWORDS_BY_LANG.sh : IDE_KEYWORDS_BY_LANG.code;

  if (isXml) {
    return code.replace(/<!--[\s\S]*?-->|<\/?[A-Za-z0-9_.:-]+|(?:\s+[A-Za-z0-9_.:-]+=)|"[^"\n]*"|'[^'\n]*'|[&<>]/g, (m) => {
      if (m.startsWith("<!--")) return `<span class="tok-cmt">${esc(m)}</span>`;
      if (m.startsWith("<") && m.length > 1) return `<span class="tok-tag">${esc(m)}</span>`;
      if (m.endsWith("=") && /^\s+/.test(m)) return `<span class="tok-attr">${esc(m)}</span>`;
      if (m.startsWith('"') || m.startsWith("'")) return `<span class="tok-str">${esc(m)}</span>`;
      return esc(m);
    });
  }

  if (isJson) {
    return code.replace(/"(?:\\.|[^"\\])*"(?=\s*:)|"(?:\\.|[^"\\])*"|\b(?:true|false|null)\b|-?\b\d+(?:\.\d+)?(?:[eE][+-]?\d+)?\b|[&<>]/g, (m, off, full) => {
      if (m.startsWith('"')) {
        const after = full.slice(off + m.length);
        const cls = /^\s*:/.test(after) ? "tok-attr" : "tok-str";
        return `<span class="${cls}">${esc(m)}</span>`;
      }
      if (/^(?:true|false|null)$/.test(m)) return `<span class="tok-kw">${esc(m)}</span>`;
      if (/^-?\d/.test(m)) return `<span class="tok-num">${esc(m)}</span>`;
      return esc(m);
    });
  }

  const tokenRe = isSh
    ? /#[^\n]*|"(?:\\.|[^"\\])*"|'[^']*'|\$[A-Za-z0-9_{}?#@!*]+|\b[A-Za-z_][A-Za-z0-9_-]*\b|\b\d+(?:\.\d+)?\b|[&<>]/g
    : /\/\*[\s\S]*?\*\/|\/\/[^\n]*|"(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*'|`(?:\\.|[^`\\])*`|@[A-Za-z_][A-Za-z0-9_]*|\b0x[0-9a-fA-F]+\b|\b\d+(?:\.\d+)?[fFlLdD]?\b|\b[A-Za-z_][A-Za-z0-9_]*\b|[&<>]/g;

  return code.replace(tokenRe, (m, off, full) => {
    if (m.startsWith("//") || m.startsWith("/*") || (isSh && m.startsWith("#"))) {
      return `<span class="tok-cmt">${esc(m)}</span>`;
    }
    if (m.startsWith('"') || m.startsWith("'") || m.startsWith("`")) {
      return `<span class="tok-str">${esc(m)}</span>`;
    }
    if (m.startsWith("@") || (isSh && m.startsWith("$"))) {
      return `<span class="tok-ann">${esc(m)}</span>`;
    }
    if (/^\d/.test(m)) {
      return `<span class="tok-num">${esc(m)}</span>`;
    }
    if (/^[A-Za-z_]/.test(m)) {
      if (isCss) {
        const after = full.slice(off + m.length);
        if (/^\s*:/.test(after)) return `<span class="tok-attr">${esc(m)}</span>`;
        return esc(m);
      }
      if (kwSet.has(m)) return `<span class="tok-kw">${esc(m)}</span>`;
      if (/^[A-Z][A-Za-z0-9_]*$/.test(m)) return `<span class="tok-type">${esc(m)}</span>`;
      const nextCh = full[off + m.length];
      if (nextCh === "(") return `<span class="tok-fn">${esc(m)}</span>`;
      return esc(m);
    }
    return esc(m);
  });
}

function renderIdeSyntaxHighlight() {
  const ta = document.getElementById("ideTextarea");
  const hl = document.getElementById("ideHighlightLayer");
  const btn = document.getElementById("btnIdeToggleHighlight");
  if (!ta || !hl) return;
  const code = ta.value || "";
  const shouldHighlight = State.ideSyntaxEnabled && code.length <= 120000;
  ta.classList.toggle("syntax-on", shouldHighlight);
  hl.style.display = shouldHighlight ? "block" : "none";
  if (btn) btn.classList.toggle("active-toggle", State.ideSyntaxEnabled);
  if (!shouldHighlight) {
    hl.innerHTML = "";
    return;
  }
  hl.innerHTML = highlightCodeSyntax(code, State.activeFilePath || "") + "\n";
}

function scrollIdeToLine(lineNumber) {
  const ta = document.getElementById("ideTextarea");
  const vp = document.getElementById("ideCodeViewport");
  if (!ta) return;
  const lines = ta.value.split("\n");
  const clamped = Math.max(1, Math.min(lines.length, Number(lineNumber) || 1));
  let offset = 0;
  for (let i = 0; i < clamped - 1; i++) offset += lines[i].length + 1;
  const lineLen = (lines[clamped - 1] || "").length;
  ta.focus();
  ta.setSelectionRange(offset, offset + lineLen);
  if (vp) {
    const lineHeightPx = Math.max(16, (State.ideFontSize || 13) * 1.55);
    const targetY = Math.max(0, Math.round((clamped - 1) * lineHeightPx - vp.clientHeight * 0.35));
    vp.scrollTop = targetY;
    vp.scrollLeft = 0;
  }
  const statusEl = document.getElementById("ideSaveStatus");
  if (statusEl) statusEl.textContent = `📍 Line ${clamped}`;
}

async function jumpToProjectFileLine(path, lineNumber = 1) {
  if (!path) return;
  hideInlineSandboxOverlay(false);
  if (State.view !== "editor") {
    UI.switchView("editor");
    await loadFileExplorer();
  }
  await openIdeFile(path, true, lineNumber);
  toast(`Jumped to ${path}:${lineNumber}`);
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
    const tab = getActiveIdeTab();
    if (tab) {
      tab.content = content;
      tab.savedContent = content;
      tab.dirty = false;
      renderIdeTabBar();
    }
    document.getElementById("ideSaveStatus").textContent = "Saved " + new Date().toLocaleTimeString();
    if (!silent) toast("Saved " + State.activeFilePath);
  }
}
