package com.termux.app.apkbuilder;

import android.content.Context;
import android.os.Build;
import android.os.PowerManager;
import android.os.StatFs;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.termux.TermuxConstants;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * PRoot Distro Manager for GitForge Studio.
 *
 * Manages rootless Linux containers via proot-distro v5.11+ with:
 *  - Curated Modified Distro Presets (Ubuntu 26.04 Dev Workstation, Debian 13 Lite,
 *    Kali Rolling / NetHunter Lite, Alpine 3.25 Ultra-Lite, Arch Linux ARM, Fedora 45)
 *    plus arbitrary OCI/Docker Hub/GHCR image installation.
 *  - Embedded self-hosted Termux:X11 (:lorie) desktop launching, GPU backend switching,
 *    PulseAudio TCP audio forwarding, and daemon control.
 *  - Persistent `$HOME/.gitforge-proot/state.json` tracking last-used timestamps and preferences,
 *    plus `$HOME/proot-backups/` tar.gz backups (strictly isolated from keystores & build cache).
 *  - Real-time streaming log ring buffer + BuildEventBus SSE publishing (`proot_log`, `proot_state`).
 */
public final class ProotDistroManager {

    private static final int MAX_LOG_LINES = 400;
    private static final int MAX_SIZE_SCAN_FILES = 3500;

    public static final class ModifiedDistroPreset {
        public final String alias;
        public final String displayName;
        public final String ociImage;
        public final String tag;
        public final String pkgManager;
        public final String defaultDesktop;
        public final String summary;
        public final String approxSize;

        public ModifiedDistroPreset(String alias, String displayName, String ociImage, String tag,
                                    String pkgManager, String defaultDesktop, String summary, String approxSize) {
            this.alias = alias;
            this.displayName = displayName;
            this.ociImage = ociImage;
            this.tag = tag;
            this.pkgManager = pkgManager;
            this.defaultDesktop = defaultDesktop;
            this.summary = summary;
            this.approxSize = approxSize;
        }
    }

    private static final List<ModifiedDistroPreset> MODIFIED_PRESETS = Collections.unmodifiableList(Arrays.asList(
        new ModifiedDistroPreset("ubuntu", "Ubuntu 26.04 LTS", "ubuntu:26.04", "Dev Workstation",
            "apt", ProotDesktopPreset.DE_XFCE,
            "Latest Ubuntu LTS with 1-tap XFCE4 desktop, PulseAudio, and VS Code / Chromium PRoot patches", "~650 MB"),
        new ModifiedDistroPreset("debian", "Debian 13 (Trixie)", "debian:trixie", "Lite Desktop",
            "apt", ProotDesktopPreset.DE_XFCE,
            "Rock-solid Debian Trixie tuned for fast low-RAM XFCE4 or LXQt desktop usage", "~520 MB"),
        new ModifiedDistroPreset("kali", "Kali Linux (Rolling)", "kalilinux/kali-rolling", "NetHunter Lite",
            "apt", ProotDesktopPreset.DE_XFCE,
            "Rootless Kali Rolling container with optional XFCE4 GUI and security CLI toolset", "~780 MB"),
        new ModifiedDistroPreset("alpine", "Alpine Linux 3.25", "alpine:3.25", "Ultra-Lite",
            "apk", ProotDesktopPreset.DE_OPENBOX,
            "Tiny musl-based container (<300 MB) ideal for fast Openbox desktop or headless scripts", "~180 MB"),
        new ModifiedDistroPreset("archlinux", "Arch Linux ARM", "menci/archlinuxarm:base", "Rolling",
            "pacman", ProotDesktopPreset.DE_XFCE,
            "Cutting-edge rolling Arch Linux ARM container with Pacman desktop & dev packages", "~620 MB"),
        new ModifiedDistroPreset("fedora", "Fedora Linux 45", "fedora:45", "Workstation",
            "dnf", ProotDesktopPreset.DE_XFCE,
            "Modern Fedora Linux container with up-to-date toolchains and XFCE4/LXQt support", "~680 MB")
    ));

    private final Context mContext;
    private static final Pattern PAT_V4_HEADER =
        Pattern.compile("^[\\*\\-\\u2022]\\s+(.+?)\\s+<\\s*([A-Za-z0-9._-]+)\\s*>(.*)$");
    private static final Pattern PAT_PLAIN_BULLET =
        Pattern.compile("^[\\*\\-\\u2022]\\s+([A-Za-z0-9._-]+)(?:\\s+.*)?$");

    private final File mStateDir;
    private final File mStateFile;
    private final File mBackupsDir;
    private final File mInstalledRootfsDir;
    @Nullable
    private final File mV5ContainersDir;
    @Nullable
    private final File mXdgContainersDir;

    private final ExecutorService mTaskExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "GitForge-PRoot");
        t.setDaemon(false);
        return t;
    });
    private final List<String> mLogLines = new ArrayList<>();
    private final AtomicBoolean mTaskRunning = new AtomicBoolean(false);
    private volatile String mCurrentTaskName = "";
    private volatile String mCurrentTaskAlias = "";
    private volatile Process mActiveProcess = null;

    public ProotDistroManager(@NonNull Context context) {
        this(context,
            new File(TermuxConstants.TERMUX_HOME_DIR_PATH, ".gitforge-proot"),
            new File(TermuxConstants.TERMUX_HOME_DIR_PATH, "proot-backups"),
            new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "var/lib/proot-distro/installed-rootfs"),
            new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "var/lib/proot-distro/containers"),
            new File(TermuxConstants.TERMUX_HOME_DIR_PATH, ".local/share/proot-distro/containers"));
    }

    public ProotDistroManager(@NonNull Context context, @NonNull File stateDir,
                              @NonNull File backupsDir, @NonNull File installedRootfsDir) {
        this(context, stateDir, backupsDir, installedRootfsDir,
            installedRootfsDir.getParentFile() != null
                ? new File(installedRootfsDir.getParentFile(), "containers") : null,
            null);
    }

    public ProotDistroManager(@NonNull Context context, @NonNull File stateDir,
                              @NonNull File backupsDir, @NonNull File installedRootfsDir,
                              @Nullable File v5ContainersDir, @Nullable File xdgContainersDir) {
        this.mContext = context.getApplicationContext();
        this.mStateDir = stateDir;
        this.mStateFile = new File(stateDir, "state.json");
        this.mBackupsDir = backupsDir;
        this.mInstalledRootfsDir = installedRootfsDir;
        this.mV5ContainersDir = v5ContainersDir;
        this.mXdgContainersDir = xdgContainersDir;
        if (!mStateDir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            mStateDir.mkdirs();
        }
        if (!mBackupsDir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            mBackupsDir.mkdirs();
        }
    }

    @NonNull
    public static List<ModifiedDistroPreset> getModifiedPresets() {
        return MODIFIED_PRESETS;
    }

    @Nullable
    public static ModifiedDistroPreset findPreset(@Nullable String alias) {
        if (alias == null) return null;
        String clean = alias.trim().toLowerCase(Locale.US);
        for (ModifiedDistroPreset p : MODIFIED_PRESETS) {
            if (p.alias.equals(clean)) return p;
        }
        return null;
    }

    // =========================================================================
    // PERSISTENT STATE (LAST USED + PREFERRED GPU/DE) IN $HOME/.gitforge-proot
    // =========================================================================

    @NonNull
    public synchronized JSONObject readState() {
        if (mStateFile.isFile()) {
            try {
                String raw = BuildRequirementDetector.readFileQuietly(mStateFile);
                if (!raw.trim().isEmpty()) return new JSONObject(raw);
            } catch (Exception ignored) {
            }
        }
        JSONObject def = new JSONObject();
        try {
            def.put("distro_last_used", new JSONObject());
            def.put("app_last_used", new JSONObject());
            def.put("distro_desktop", new JSONObject());
            def.put("preferred_gpu", ProotDesktopPreset.GPU_SOFTWARE);
            def.put("preferred_desktop", ProotDesktopPreset.DE_XFCE);
        } catch (Exception ignored) {
        }
        return def;
    }

    public synchronized void saveState(@NonNull JSONObject state) {
        try {
            GlobalResourceCacheManager.writeAtomicText(mStateFile, state.toString(2));
        } catch (Exception ignored) {
        }
    }

    public synchronized void recordDistroUsed(@NonNull String alias) {
        if (alias.trim().isEmpty()) return;
        try {
            JSONObject st = readState();
            JSONObject map = st.optJSONObject("distro_last_used");
            if (map == null) { map = new JSONObject(); st.put("distro_last_used", map); }
            map.put(ProotDesktopPreset.sanitizeAlias(alias), System.currentTimeMillis());
            saveState(st);
        } catch (Exception ignored) {
        }
    }

    public synchronized void recordAppUsed(@NonNull String appId) {
        if (appId.trim().isEmpty()) return;
        try {
            JSONObject st = readState();
            JSONObject map = st.optJSONObject("app_last_used");
            if (map == null) { map = new JSONObject(); st.put("app_last_used", map); }
            map.put(appId.trim(), System.currentTimeMillis());
            saveState(st);
        } catch (Exception ignored) {
        }
    }

    public synchronized void savePreferences(@Nullable String desktop, @Nullable String gpu) {
        try {
            JSONObject st = readState();
            if (desktop != null && !desktop.trim().isEmpty()) {
                st.put("preferred_desktop", ProotDesktopPreset.normalizeDesktop(desktop));
            }
            if (gpu != null && !gpu.trim().isEmpty()) {
                st.put("preferred_gpu", ProotDesktopPreset.normalizeGpu(gpu));
            }
            saveState(st);
        } catch (Exception ignored) {
        }
    }

    @NonNull
    private static Map<String, Long> jsonToLongMap(@Nullable JSONObject obj) {
        Map<String, Long> out = new HashMap<>();
        if (obj == null) return out;
        Iterator<String> keys = obj.keys();
        while (keys.hasNext()) {
            String k = keys.next();
            out.put(k, obj.optLong(k, 0L));
        }
        return out;
    }

    // =========================================================================
    // RUNTIME STATUS, ROOTFS DISCOVERY & CATALOG PAYLOAD
    // =========================================================================

    @NonNull
    public JSONObject getRuntimeStatus() {
        JSONObject out = new JSONObject();
        try {
            File prootBin = new File(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH, "proot");
            File pdBin = new File(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH, "proot-distro");
            boolean prootInstalled = prootBin.isFile();
            boolean pdInstalled = pdBin.isFile();
            String pdVersion = "";
            if (pdInstalled) {
                String verOut = runQuickShell("proot-distro --version 2>&1 | head -n 1", 4).trim();
                pdVersion = verOut;
            }

            String psOut = runQuickShell(
                "([ -S \"$PREFIX/tmp/.X11-unix/X0\" ] && pgrep -f '[a]pp_process.*[C]mdEntryPoint|[t]ermux-x11' >/dev/null 2>&1) && echo X11=1 || echo X11=0; "
                + "pgrep -f '[p]ulseaudio' >/dev/null 2>&1 && echo PA=1 || echo PA=0; "
                + "pgrep -f '[v]irgl_test_server_android' >/dev/null 2>&1 && echo VIRGL=1 || echo VIRGL=0",
                5
            );
            boolean x11 = psOut.contains("X11=1");
            boolean pa = psOut.contains("PA=1");
            boolean virgl = psOut.contains("VIRGL=1");

            long freeBytes = getAvailableStorageBytes();
            JSONObject st = readState();

            out.put("ok", true);
            out.put("proot_installed", prootInstalled);
            out.put("proot_distro_installed", pdInstalled);
            out.put("proot_distro_version", pdVersion);
            boolean batteryUnrestricted = true;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                try {
                    PowerManager pm = (PowerManager) mContext.getSystemService(Context.POWER_SERVICE);
                    if (pm != null) batteryUnrestricted = pm.isIgnoringBatteryOptimizations(mContext.getPackageName());
                } catch (Throwable ignored) {
                }
            }
            out.put("x11_running", x11);
            out.put("pulseaudio_running", pa);
            out.put("virgl_running", virgl);
            out.put("x11_keepalive_active", ApkBuildForegroundService.isProotX11KeepAliveActive());
            out.put("battery_unrestricted", batteryUnrestricted);
            out.put("android_sdk", Build.VERSION.SDK_INT);
            out.put("embedded_x11_available", true);
            out.put("free_bytes", freeBytes);
            out.put("task_running", mTaskRunning.get());
            out.put("task_name", mCurrentTaskName);
            out.put("task_alias", mCurrentTaskAlias);
            out.put("preferred_desktop", st.optString("preferred_desktop", ProotDesktopPreset.DE_XFCE));
            out.put("preferred_gpu", st.optString("preferred_gpu", ProotDesktopPreset.GPU_SOFTWARE));
            out.put("backups_dir", mBackupsDir.getAbsolutePath());
            out.put("workspace_host_dir", new File(TermuxConstants.TERMUX_HOME_DIR_PATH, ProotDesktopPreset.HOST_PROJECTS_REL_HOME).getAbsolutePath());
            out.put("workspace_guest_mount", ProotDesktopPreset.GUEST_WORKSPACE_MOUNT);
        } catch (Exception e) {
            try { out.put("ok", false).put("error", String.valueOf(e.getMessage())); } catch (Exception ignored) {}
        }
        return out;
    }

    @NonNull
    public JSONObject buildDistrosAndAppsPayload(@Nullable String targetAppDistro) {
        JSONObject out = new JSONObject();
        try {
            JSONObject st = readState();
            Map<String, Long> distroLastUsed = jsonToLongMap(st.optJSONObject("distro_last_used"));
            Map<String, Long> appLastUsed = jsonToLongMap(st.optJSONObject("app_last_used"));

            // Discover installed containers across proot-distro v5.x (containers/<alias>/rootfs),
            // XDG user containers ($HOME/.local/share/proot-distro/containers/<alias>/rootfs),
            // legacy v4.x (installed-rootfs/<alias>), AND live `proot-distro list` CLI output.
            Map<String, File> installedMap = discoverInstalledContainers();

            List<JSONObject> installedList = new ArrayList<>();
            List<JSONObject> availablePresets = new ArrayList<>();
            Set<String> presetAliases = new LinkedHashSet<>();

            for (ModifiedDistroPreset p : MODIFIED_PRESETS) {
                presetAliases.add(p.alias);
                boolean isInst = installedMap.containsKey(p.alias);
                File rootfs = installedMap.get(p.alias);
                JSONObject card = buildDistroCardJson(
                    p.alias, p.displayName, p.ociImage, p.tag, p.pkgManager,
                    p.defaultDesktop, p.summary, p.approxSize,
                    isInst, false, rootfs, distroLastUsed.getOrDefault(p.alias, 0L)
                );
                if (isInst) installedList.add(card);
                else availablePresets.add(card);
            }

            // Include any custom-named / OCI installed containers not in the default preset list
            for (Map.Entry<String, File> e : installedMap.entrySet()) {
                if (presetAliases.contains(e.getKey())) continue;
                String alias = e.getKey();
                File rootfs = e.getValue();
                installedList.add(buildDistroCardJson(
                    alias, alias, alias, "Custom Container", detectPkgManagerInRootfs(rootfs),
                    ProotDesktopPreset.DE_XFCE, "Custom PRoot Linux container", "Installed",
                    true, true, rootfs, distroLastUsed.getOrDefault(alias, 0L)
                ));
            }

            // Sort installed containers by last-used descending, then name
            installedList.sort((a, b) -> {
                long la = a.optLong("last_used_at", 0L);
                long lb = b.optLong("last_used_at", 0L);
                if (la != lb) return Long.compare(lb, la);
                return a.optString("display_name", "").compareToIgnoreCase(b.optString("display_name", ""));
            });

            // Determine target distro for 1-Tap Desktop Apps grid
            String chosenTarget = targetAppDistro != null ? targetAppDistro.trim() : "";
            if (chosenTarget.isEmpty() || !installedMap.containsKey(chosenTarget)) {
                chosenTarget = !installedList.isEmpty() ? installedList.get(0).optString("alias", "") : "";
            }
            Set<String> installedAppIds = !chosenTarget.isEmpty()
                ? ProotDesktopAppCatalog.detectInstalledAppsInRootfs(installedMap.get(chosenTarget))
                : Collections.emptySet();

            JSONArray distrosArr = new JSONArray();
            for (JSONObject item : installedList) distrosArr.put(item);
            for (JSONObject item : availablePresets) distrosArr.put(item);

            // List existing backups in $HOME/proot-backups
            JSONArray backupsArr = new JSONArray();
            File[] bFiles = mBackupsDir.isDirectory() ? mBackupsDir.listFiles() : null;
            if (bFiles != null) {
                Arrays.sort(bFiles, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
                for (File bf : bFiles) {
                    if (bf.isFile() && (bf.getName().endsWith(".tar.gz") || bf.getName().endsWith(".tar.xz") || bf.getName().endsWith(".tar"))) {
                        backupsArr.put(new JSONObject()
                            .put("name", bf.getName())
                            .put("path", bf.getAbsolutePath())
                            .put("size_bytes", bf.length())
                            .put("modified_at", bf.lastModified()));
                    }
                }
            }

            out.put("ok", true);
            out.put("distros", distrosArr);
            out.put("installed_count", installedList.size());
            out.put("target_app_distro", chosenTarget);
            out.put("desktop_apps", ProotDesktopAppCatalog.buildCatalogJson(installedAppIds, appLastUsed));
            out.put("desktop_presets", ProotDesktopPreset.getDesktopPresetsJson());
            out.put("gpu_profiles", ProotDesktopPreset.getGpuProfilesJson());
            out.put("backups", backupsArr);
            out.put("status", getRuntimeStatus());
        } catch (Exception e) {
            try { out.put("ok", false).put("error", String.valueOf(e.getMessage())); } catch (Exception ignored) {}
        }
        return out;
    }

    /**
     * Discovers all installed PRoot containers across v5.x (`containers/<name>/rootfs`),
     * XDG user storage, legacy v4.x (`installed-rootfs/<name>`), and `proot-distro list` CLI output.
     * Map values may be null if a container was reported by `proot-distro list` in a custom location.
     */
    @NonNull
    public Map<String, File> discoverInstalledContainers() {
        Map<String, File> installedMap = new LinkedHashMap<>();
        scanContainersDir(mV5ContainersDir, true, installedMap);
        scanContainersDir(mXdgContainersDir, true, installedMap);
        scanContainersDir(mInstalledRootfsDir, false, installedMap);

        // Live `proot-distro list` fallback so any container known to the CLI is always marked Installed
        File pdBin = new File(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH, "proot-distro");
        if (pdBin.isFile()) {
            String listOut = runQuickShell("proot-distro list 2>&1", 4);
            if (!listOut.trim().isEmpty()) {
                for (String alias : parseInstalledAliasesFromListOutput(listOut)) {
                    if (!installedMap.containsKey(alias)) {
                        installedMap.put(alias, resolveRootfsForAlias(alias));
                    }
                }
            }
        }
        return installedMap;
    }

    private void scanContainersDir(@Nullable File baseDir, boolean v5Layout, @NonNull Map<String, File> out) {
        if (baseDir == null || !baseDir.isDirectory()) return;
        File[] dirs = baseDir.listFiles();
        if (dirs == null) return;
        Arrays.sort(dirs, (a, b) -> a.getName().compareToIgnoreCase(b.getName()));
        for (File d : dirs) {
            if (!d.isDirectory() || d.getName().startsWith(".")) continue;
            String alias = d.getName();
            if (out.containsKey(alias)) continue;
            if (v5Layout) {
                File rootfsSub = new File(d, "rootfs");
                out.put(alias, rootfsSub.isDirectory() ? rootfsSub : d);
            } else {
                out.put(alias, d);
            }
        }
    }

    @Nullable
    private File resolveRootfsForAlias(@NonNull String alias) {
        if (mV5ContainersDir != null) {
            File c = new File(mV5ContainersDir, alias);
            File rf = new File(c, "rootfs");
            if (rf.isDirectory()) return rf;
            if (c.isDirectory()) return c;
        }
        if (mXdgContainersDir != null) {
            File c = new File(mXdgContainersDir, alias);
            File rf = new File(c, "rootfs");
            if (rf.isDirectory()) return rf;
            if (c.isDirectory()) return c;
        }
        File v4 = new File(mInstalledRootfsDir, alias);
        return v4.isDirectory() ? v4 : null;
    }

    /**
     * Parses installed container aliases from both proot-distro v5.x (`Installed containers:`
     * section or table rows) and legacy v4.x (`* Ubuntu < ubuntu >` / `Installed: yes`) output.
     */
    @NonNull
    public static Set<String> parseInstalledAliasesFromListOutput(@NonNull String rawOutput) {
        Set<String> found = new LinkedHashSet<>();
        if (rawOutput.trim().isEmpty()) return found;
        String clean = rawOutput.replaceAll("\\u001B\\[[;\\d]*[ -/]*[@-~]", "");
        String[] lines = clean.split("\\r?\\n");

        boolean inV5Installed = false;
        String pendingAlias = "";
        boolean pendingInstalled = false;

        for (String rawLine : lines) {
            String trimmed = rawLine.trim();
            if (trimmed.isEmpty()) continue;
            String low = trimmed.toLowerCase(Locale.US);

            if (low.startsWith("installed containers") || low.startsWith("installed distributions")) {
                if (!pendingAlias.isEmpty() && pendingInstalled) found.add(pendingAlias);
                pendingAlias = "";
                pendingInstalled = false;
                inV5Installed = true;
                continue;
            }
            if (low.startsWith("supported distributions") || low.startsWith("available distributions")
                    || low.startsWith("install one") || low.startsWith("no containers")) {
                if (!pendingAlias.isEmpty() && pendingInstalled) found.add(pendingAlias);
                pendingAlias = "";
                pendingInstalled = false;
                inV5Installed = false;
                continue;
            }

            Matcher v4m = PAT_V4_HEADER.matcher(trimmed);
            if (v4m.matches()) {
                if (!pendingAlias.isEmpty() && pendingInstalled) found.add(pendingAlias);
                pendingAlias = v4m.group(2).trim();
                String tail = v4m.group(3) != null ? v4m.group(3).toLowerCase(Locale.US) : "";
                pendingInstalled = tail.contains("installed") && !tail.contains("not");
                continue;
            }

            if (inV5Installed) {
                Matcher bm = PAT_PLAIN_BULLET.matcher(trimmed);
                if (bm.matches()) {
                    String tok = bm.group(1).trim();
                    if (!tok.isEmpty() && !"name".equalsIgnoreCase(tok) && !"none".equalsIgnoreCase(tok)) {
                        found.add(tok);
                    }
                    continue;
                }
                // Handle plain tabular v5.x output: "ubuntu    ubuntu:24.04    ..."
                if (!trimmed.startsWith("-") && !low.startsWith("name ") && !low.startsWith("alias:")
                        && !low.startsWith("status:") && !low.startsWith("installed:")) {
                    String firstTok = trimmed.split("\\s+")[0].trim();
                    if (firstTok.matches("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")
                            && !"none".equalsIgnoreCase(firstTok)
                            && !"container".equalsIgnoreCase(firstTok)) {
                        found.add(firstTok);
                        continue;
                    }
                }
            }

            if (low.startsWith("alias:")) {
                pendingAlias = trimmed.substring("alias:".length()).trim();
            } else if (low.startsWith("installed:") || low.startsWith("status:")) {
                int colon = low.indexOf(':');
                String val = colon >= 0 ? low.substring(colon + 1).trim() : "";
                pendingInstalled = "yes".equals(val) || "true".equals(val) || "1".equals(val)
                    || (val.contains("installed") && !val.contains("not"));
            }
        }
        if (!pendingAlias.isEmpty() && pendingInstalled) {
            found.add(pendingAlias);
        }
        return found;
    }

    @NonNull
    private JSONObject buildDistroCardJson(String alias, String displayName, String ociImage, String tag,
                                           String pkgManager, String defaultDesktop, String summary,
                                           String approxSize, boolean installed, boolean custom,
                                           @Nullable File rootfs, long lastUsedAt) throws Exception {
        String detectedDe = installed ? detectDesktopInRootfs(rootfs) : "";
        long sizeBytes = installed ? estimateDirSizeBounded(rootfs) : 0L;
        return new JSONObject()
            .put("alias", alias)
            .put("display_name", displayName)
            .put("oci_image", ociImage)
            .put("tag", tag)
            .put("pkg_manager", pkgManager)
            .put("default_desktop", defaultDesktop)
            .put("detected_desktop", detectedDe)
            .put("desktop_installed", !detectedDe.isEmpty())
            .put("summary", summary)
            .put("approx_size", approxSize)
            .put("installed", installed)
            .put("custom", custom)
            .put("size_bytes", sizeBytes)
            .put("last_used_at", lastUsedAt);
    }

    @NonNull
    public static String detectDesktopInRootfs(@Nullable File rootfs) {
        if (rootfs == null || !rootfs.isDirectory()) return "";
        if (new File(rootfs, "usr/bin/startxfce4").exists()) return ProotDesktopPreset.DE_XFCE;
        if (new File(rootfs, "usr/bin/startlxqt").exists()) return ProotDesktopPreset.DE_LXQT;
        if (new File(rootfs, "usr/bin/openbox-session").exists() || new File(rootfs, "usr/bin/openbox").exists()) {
            return ProotDesktopPreset.DE_OPENBOX;
        }
        return "";
    }

    @NonNull
    public static String detectPkgManagerInRootfs(@Nullable File rootfs) {
        if (rootfs == null || !rootfs.isDirectory()) return "apt";
        if (new File(rootfs, "usr/bin/apt-get").exists()) return "apt";
        if (new File(rootfs, "usr/bin/pacman").exists()) return "pacman";
        if (new File(rootfs, "sbin/apk").exists() || new File(rootfs, "usr/bin/apk").exists()) return "apk";
        if (new File(rootfs, "usr/bin/dnf").exists()) return "dnf";
        return "apt";
    }

    // =========================================================================
    // SCRIPT BUILDERS (TESTABLE & POSIX /bin/sh COMPATIBLE)
    // =========================================================================

    @NonNull
    public static String buildBootstrapProotScript() {
        return "set -e\n"
            + "echo '[PRoot] Updating Termux packages and installing proot + proot-distro + PulseAudio...'\n"
            + "pkg update -y || apt-get update -y || true\n"
            + "pkg install -y proot proot-distro pulseaudio xkeyboard-config tar xz-utils curl || true\n"
            + "pkg install -y x11-repo >/dev/null 2>&1 || true\n"
            + "pkg install -y virglrenderer-android >/dev/null 2>&1 || true\n"
            + "if command -v proot-distro >/dev/null 2>&1; then\n"
            + "  echo \"[PRoot] Installed: $(proot-distro --version 2>&1 | head -n 1)\"\n"
            + "else\n"
            + "  echo '[PRoot] Attempting pip fallback for proot-distro v5.11+...'\n"
            + "  pkg install -y python python-pip && pip install --upgrade proot-distro\n"
            + "fi\n"
            + "echo '[PRoot] Bootstrap complete.'\n";
    }

    @NonNull
    public static String buildInstallDistroScript(@NonNull String aliasOrImage,
                                                  @Nullable String customName,
                                                  boolean autoSetupDesktop,
                                                  @Nullable String desktopId) {
        String trimmed = aliasOrImage.trim();
        ModifiedDistroPreset preset = findPreset(trimmed);
        String targetAlias = (customName != null && !customName.trim().isEmpty())
            ? ProotDesktopPreset.sanitizeAlias(customName)
            : (preset != null ? preset.alias : ProotDesktopPreset.sanitizeAlias(trimmed.replace(':', '-').replace('/', '-')));
        String ociImage = preset != null ? preset.ociImage : trimmed;
        String classicAlias = preset != null ? preset.alias : targetAlias;

        StringBuilder sb = new StringBuilder();
        sb.append("set -e\n");
        sb.append("if ! command -v proot-distro >/dev/null 2>&1; then\n");
        sb.append("  echo '[PRoot] proot-distro not found — bootstrapping first...'\n");
        sb.append("  pkg update -y && pkg install -y proot proot-distro pulseaudio tar xz-utils\n");
        sb.append("fi\n");
        String qAlias = ProotDesktopPreset.shQuote(targetAlias);
        sb.append("ALREADY_INSTALLED=0\n");
        sb.append("if [ -d \"$PREFIX/var/lib/proot-distro/containers/\"'").append(targetAlias).append("' ] ")
          .append("|| [ -d \"$HOME/.local/share/proot-distro/containers/\"'").append(targetAlias).append("' ] ")
          .append("|| [ -d \"$PREFIX/var/lib/proot-distro/installed-rootfs/\"'").append(targetAlias).append("' ]; then\n");
        sb.append("  ALREADY_INSTALLED=1\n");
        sb.append("fi\n");
        sb.append("if [ \"$ALREADY_INSTALLED\" = \"1\" ]; then\n");
        sb.append("  echo '[PRoot] Container ").append(targetAlias).append(" is already installed — reusing existing container.'\n");
        sb.append("else\n");
        sb.append("  echo '[PRoot] Installing Linux container ").append(targetAlias).append("...'\n");
        // Support both proot-distro v5.11+ (OCI image + --name) and classic alias syntax gracefully
        if (ociImage.contains(":") || ociImage.contains("/")) {
            sb.append("  if proot-distro install --help 2>&1 | grep -q -- '--name'; then\n");
            if ("menci/archlinuxarm:base".equals(ociImage)) {
                sb.append("    if ! proot-distro install --name ").append(qAlias)
                  .append(" ").append(ProotDesktopPreset.shQuote(ociImage)).append("; then\n");
                sb.append("      echo '[PRoot] Primary Arch ARM image failed — retrying with fallback ghcr.io/fwcd/archlinux:latest...'\n");
                sb.append("      proot-distro install --name ").append(qAlias)
                  .append(" 'ghcr.io/fwcd/archlinux:latest'\n");
                sb.append("    fi\n");
            } else {
                sb.append("    proot-distro install --name ").append(qAlias)
                  .append(" ").append(ProotDesktopPreset.shQuote(ociImage)).append("\n");
            }
            sb.append("  else\n");
            sb.append("    proot-distro install ").append(ProotDesktopPreset.shQuote(classicAlias)).append("\n");
            sb.append("  fi\n");
        } else {
            sb.append("  proot-distro install ").append(ProotDesktopPreset.shQuote(classicAlias)).append("\n");
        }
        sb.append("fi\n");
        if (preset != null && "pacman".equals(preset.pkgManager)) {
            String archPrep =
                "if [ -f /etc/pacman.conf ]; then "
                + "sed -i 's/^CheckSpace/#CheckSpace/' /etc/pacman.conf 2>/dev/null || true; "
                + "grep -q '^DisableSandbox' /etc/pacman.conf 2>/dev/null || sed -i '/^\\[options\\]/a DisableSandbox' /etc/pacman.conf 2>/dev/null || true; "
                + "fi";
            sb.append("proot-distro login ").append(qAlias)
              .append(" --shared-tmp -- /bin/sh -c ").append(ProotDesktopPreset.shQuote(archPrep))
              .append(" >/dev/null 2>&1 || true\n");
        }

        if (autoSetupDesktop) {
            String de = (desktopId != null && !desktopId.trim().isEmpty())
                ? desktopId : (preset != null ? preset.defaultDesktop : ProotDesktopPreset.DE_XFCE);
            sb.append(ProotDesktopPreset.buildDesktopSetupScript(targetAlias, de));
        }
        sb.append("echo '[PRoot] Container ").append(targetAlias).append(" is ready!'\n");
        return sb.toString();
    }

    @NonNull
    public static String buildResetDistroScript(@NonNull String alias) {
        String safeAlias = ProotDesktopPreset.sanitizeAlias(alias);
        return "set -e\n"
            + "echo '[PRoot] Resetting (reinstalling) container " + safeAlias + "...'\n"
            + "proot-distro reset " + ProotDesktopPreset.shQuote(safeAlias) + "\n"
            + "echo '[PRoot] Reset complete for " + safeAlias + ".'\n";
    }

    @NonNull
    public static String buildRemoveDistroScript(@NonNull String alias) {
        String safeAlias = ProotDesktopPreset.sanitizeAlias(alias);
        return "set -e\n"
            + "echo '[PRoot] Removing container " + safeAlias + "...'\n"
            + "proot-distro remove " + ProotDesktopPreset.shQuote(safeAlias) + "\n"
            + "echo '[PRoot] Removed " + safeAlias + ".'\n";
    }

    @NonNull
    public static String buildBackupDistroScript(@NonNull String alias, @NonNull File backupFile) {
        String safeAlias = ProotDesktopPreset.sanitizeAlias(alias);
        return "set -e\n"
            + "mkdir -p " + ProotDesktopPreset.shQuote(backupFile.getParentFile().getAbsolutePath()) + "\n"
            + "echo '[PRoot] Backing up " + safeAlias + " -> " + backupFile.getName() + "...'\n"
            + "proot-distro backup --output " + ProotDesktopPreset.shQuote(backupFile.getAbsolutePath())
            + " " + ProotDesktopPreset.shQuote(safeAlias) + "\n"
            + "echo '[PRoot] Backup saved: " + backupFile.getAbsolutePath() + "'\n";
    }

    @NonNull
    public static String buildRestoreDistroScript(@NonNull File backupFile) {
        return "set -e\n"
            + "echo '[PRoot] Restoring backup " + backupFile.getName() + "...'\n"
            + "proot-distro restore " + ProotDesktopPreset.shQuote(backupFile.getAbsolutePath()) + "\n"
            + "echo '[PRoot] Restore complete.'\n";
    }

    // =========================================================================
    // ASYNC STREAMING OPERATIONS (WIRED TO /api/proot/* & SSE BuildEventBus)
    // =========================================================================

    @NonNull
    public JSONObject startBootstrapAsync() {
        return startAsyncTask("Bootstrap PRoot Tools", "", buildBootstrapProotScript(), null);
    }

    @NonNull
    public JSONObject startInstallDistroAsync(@NonNull String aliasOrImage, @Nullable String customName,
                                              boolean autoSetupDesktop, @Nullable String desktopId) {
        if (aliasOrImage.trim().isEmpty()) {
            return errorJson("Provide a distro alias or OCI image (e.g. ubuntu, debian, alpine, or ubuntu:26.04)");
        }
        ModifiedDistroPreset p = findPreset(aliasOrImage);
        String targetAlias = (customName != null && !customName.trim().isEmpty())
            ? ProotDesktopPreset.sanitizeAlias(customName)
            : (p != null ? p.alias : ProotDesktopPreset.sanitizeAlias(aliasOrImage.replace(':', '-').replace('/', '-')));
        String script = buildInstallDistroScript(aliasOrImage, customName, autoSetupDesktop, desktopId);
        return startAsyncTask("Install " + targetAlias, targetAlias, script, () -> recordDistroUsed(targetAlias));
    }

    @NonNull
    public JSONObject startSetupDesktopAsync(@NonNull String alias, @Nullable String desktopId) {
        String safeAlias = ProotDesktopPreset.sanitizeAlias(alias);
        String de = ProotDesktopPreset.normalizeDesktop(desktopId);
        savePreferences(de, null);
        String script = ProotDesktopPreset.buildDesktopSetupScript(safeAlias, de);
        return startAsyncTask("Setup " + de.toUpperCase(Locale.US) + " (" + safeAlias + ")", safeAlias, script,
            () -> recordDistroUsed(safeAlias));
    }

    @NonNull
    public JSONObject startLaunchDesktopAsync(@NonNull String alias, @Nullable String desktopId,
                                              @Nullable String gpuMode, boolean enableAudio) {
        String safeAlias = ProotDesktopPreset.sanitizeAlias(alias);
        String de = ProotDesktopPreset.normalizeDesktop(desktopId);
        String gpu = ProotDesktopPreset.normalizeGpu(gpuMode);
        savePreferences(de, gpu);
        recordDistroUsed(safeAlias);
        String apkPath = mContext.getApplicationInfo() != null ? mContext.getApplicationInfo().sourceDir : "";
        String nativeLibDir = mContext.getApplicationInfo() != null ? mContext.getApplicationInfo().nativeLibraryDir : "";
        String script = ProotDesktopPreset.buildEmbeddedX11LaunchScript(apkPath, nativeLibDir, safeAlias, de, gpu, enableAudio);
        String keepAliveLabel = safeAlias + " (" + de.toUpperCase(Locale.US) + ")";
        ApkBuildForegroundService.startProotX11KeepAlive(mContext, keepAliveLabel);
        return startAsyncTask("Launch X11 (" + safeAlias + ")", safeAlias, script,
            () -> ApkBuildForegroundService.startProotX11KeepAlive(mContext, keepAliveLabel));
    }

    @NonNull
    public JSONObject startStopDaemonsAsync() {
        ApkBuildForegroundService.stopProotX11KeepAlive(mContext);
        return startAsyncTask("Stop X11 Daemons", "", ProotDesktopPreset.buildStopDaemonsScript(),
            () -> ApkBuildForegroundService.stopProotX11KeepAlive(mContext));
    }

    @NonNull
    public JSONObject startInstallAppAsync(@NonNull String alias, @NonNull String appId) {
        String safeAlias = ProotDesktopPreset.sanitizeAlias(alias);
        ProotDesktopAppCatalog.DesktopAppSpec spec = ProotDesktopAppCatalog.findById(appId);
        if (spec == null) return errorJson("Unknown desktop app: " + appId);
        String script = ProotDesktopAppCatalog.buildInstallAppScript(safeAlias, appId);
        return startAsyncTask("Install " + spec.name + " -> " + safeAlias, safeAlias, script, () -> {
            recordDistroUsed(safeAlias);
            recordAppUsed(spec.id);
        });
    }

    @NonNull
    public JSONObject startBackupDistroAsync(@NonNull String alias) {
        String safeAlias = ProotDesktopPreset.sanitizeAlias(alias);
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
        File backupFile = new File(mBackupsDir, safeAlias + "-" + stamp + ".tar.gz");
        return startAsyncTask("Backup " + safeAlias, safeAlias, buildBackupDistroScript(safeAlias, backupFile),
            () -> recordDistroUsed(safeAlias));
    }

    @NonNull
    public JSONObject startRestoreDistroAsync(@NonNull String backupPathOrName) {
        String clean = backupPathOrName.trim();
        if (clean.isEmpty() || clean.contains("..")) return errorJson("Invalid backup filename");
        File bf = new File(clean);
        if (!bf.isAbsolute()) bf = new File(mBackupsDir, clean);
        if (!bf.isFile()) return errorJson("Backup file not found: " + bf.getName());
        return startAsyncTask("Restore " + bf.getName(), "", buildRestoreDistroScript(bf), null);
    }

    @NonNull
    public JSONObject startResetDistroAsync(@NonNull String alias) {
        String safeAlias = ProotDesktopPreset.sanitizeAlias(alias);
        return startAsyncTask("Reset " + safeAlias, safeAlias, buildResetDistroScript(safeAlias),
            () -> recordDistroUsed(safeAlias));
    }

    @NonNull
    public JSONObject startRemoveDistroAsync(@NonNull String alias) {
        String safeAlias = ProotDesktopPreset.sanitizeAlias(alias);
        return startAsyncTask("Remove " + safeAlias, safeAlias, buildRemoveDistroScript(safeAlias), null);
    }

    @NonNull
    public static String buildExecCommandScript(@NonNull String alias, @NonNull String command) {
        String safeAlias = ProotDesktopPreset.sanitizeAlias(alias);
        return "mkdir -p \"$HOME/" + ProotDesktopPreset.HOST_PROJECTS_REL_HOME + "\" 2>/dev/null || true\n"
            + "proot-distro login " + ProotDesktopPreset.shQuote(safeAlias)
            + " --shared-tmp --bind \"$HOME/" + ProotDesktopPreset.HOST_PROJECTS_REL_HOME + ":" + ProotDesktopPreset.GUEST_WORKSPACE_MOUNT + "\""
            + " -- sh -lc " + ProotDesktopPreset.shQuote(command) + "\n";
    }

    @NonNull
    public JSONObject startExecCommandAsync(@NonNull String alias, @NonNull String command) {
        String safeAlias = ProotDesktopPreset.sanitizeAlias(alias);
        if (command.trim().isEmpty()) return errorJson("Command is empty");
        String script = buildExecCommandScript(safeAlias, command);
        return startAsyncTask("Exec (" + safeAlias + ")", safeAlias, script, () -> recordDistroUsed(safeAlias));
    }

    @NonNull
    public JSONObject cancelActiveTask() {
        Process p = mActiveProcess;
        if (p != null) {
            try { p.destroyForcibly(); } catch (Throwable ignored) {}
            appendLog("WARN", "Cancelled active PRoot task: " + mCurrentTaskName);
        }
        JSONObject out = new JSONObject();
        try { out.put("ok", true).put("cancelled", p != null); } catch (Exception ignored) {}
        return out;
    }

    @NonNull
    public JSONObject getLogsJson() {
        JSONObject out = new JSONObject();
        try {
            StringBuilder sb = new StringBuilder();
            synchronized (mLogLines) {
                for (String l : mLogLines) sb.append(l).append('\n');
            }
            out.put("ok", true)
                .put("task_running", mTaskRunning.get())
                .put("task_name", mCurrentTaskName)
                .put("task_alias", mCurrentTaskAlias)
                .put("logs", sb.toString());
        } catch (Exception ignored) {
        }
        return out;
    }

    public void clearLogs() {
        synchronized (mLogLines) {
            mLogLines.clear();
        }
    }

    @NonNull
    private JSONObject startAsyncTask(@NonNull String taskName, @NonNull String targetAlias,
                                      @NonNull String shellScript, @Nullable Runnable onSuccess) {
        if (!mTaskRunning.compareAndSet(false, true)) {
            return errorJson("Another PRoot task is already running: " + mCurrentTaskName);
        }
        mCurrentTaskName = taskName;
        mCurrentTaskAlias = targetAlias;
        publishState("RUNNING", taskName, targetAlias, "");
        appendLog("PROOT", "=== Starting: " + taskName + " ===");

        mTaskExecutor.execute(() -> {
            int exitCode = -1;
            try {
                File shBin = new File(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH, "sh");
                String shellPath = shBin.isFile() ? shBin.getAbsolutePath() : "/system/bin/sh";
                File taskScriptFile = new File(mStateDir, "active-task.sh");
                GlobalResourceCacheManager.writeAtomicText(taskScriptFile, shellScript);
                //noinspection ResultOfMethodCallIgnored
                taskScriptFile.setExecutable(true, true);
                ProcessBuilder pb = new ProcessBuilder(shellPath, taskScriptFile.getAbsolutePath());
                pb.directory(new File(TermuxConstants.TERMUX_HOME_DIR_PATH).isDirectory()
                    ? new File(TermuxConstants.TERMUX_HOME_DIR_PATH) : mStateDir);
                pb.redirectErrorStream(true);
                Map<String, String> env = pb.environment();
                String prefix = TermuxConstants.TERMUX_PREFIX_DIR_PATH;
                env.put("PREFIX", prefix);
                env.put("HOME", TermuxConstants.TERMUX_HOME_DIR_PATH);
                env.put("TMPDIR", prefix + "/tmp");
                env.put("PATH", prefix + "/bin:" + System.getenv("PATH"));
                env.put("LD_LIBRARY_PATH", prefix + "/lib");
                env.remove("LD_PRELOAD");
                env.put("LANG", "en_US.UTF-8");
                env.put("TERM", "xterm-256color");

                Process proc = pb.start();
                mActiveProcess = proc;
                try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        appendLog("OUT", line);
                    }
                }
                exitCode = proc.waitFor();
                if (exitCode == 0) {
                    if (onSuccess != null) {
                        try { onSuccess.run(); } catch (Throwable ignored) {}
                    }
                    appendLog("PROOT", "=== Completed: " + taskName + " (exit 0) ===");
                    publishState("SUCCESS", taskName, targetAlias, "Completed successfully");
                } else {
                    appendLog("ERR", "=== Failed: " + taskName + " (exit " + exitCode + ") ===");
                    publishState("FAILED", taskName, targetAlias, "Exited with code " + exitCode);
                }
            } catch (Throwable t) {
                String msg = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
                appendLog("ERR", "Task error: " + msg);
                publishState("FAILED", taskName, targetAlias, msg);
            } finally {
                mActiveProcess = null;
                mTaskRunning.set(false);
            }
        });

        JSONObject res = new JSONObject();
        try {
            res.put("ok", true)
                .put("started", true)
                .put("task_name", taskName)
                .put("task_alias", targetAlias);
        } catch (Exception ignored) {
        }
        return res;
    }

    private void appendLog(@NonNull String level, @NonNull String line) {
        String ts = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
        String formatted = "[" + ts + "] [" + level + "] " + line;
        synchronized (mLogLines) {
            mLogLines.add(formatted);
            while (mLogLines.size() > MAX_LOG_LINES) mLogLines.remove(0);
        }
        try {
            BuildEventBus.publish("proot_log", new JSONObject()
                .put("level", level)
                .put("line", formatted)
                .put("task_name", mCurrentTaskName));
        } catch (Exception ignored) {
        }
    }

    private void publishState(@NonNull String state, @NonNull String taskName,
                              @NonNull String alias, @NonNull String detail) {
        try {
            BuildEventBus.publish("proot_state", new JSONObject()
                .put("state", state)
                .put("task_name", taskName)
                .put("task_alias", alias)
                .put("detail", detail));
        } catch (Exception ignored) {
        }
    }

    @NonNull
    private static JSONObject errorJson(@NonNull String msg) {
        JSONObject o = new JSONObject();
        try { o.put("ok", false).put("error", msg); } catch (Exception ignored) {}
        return o;
    }

    private long getAvailableStorageBytes() {
        try {
            File target = mStateDir.exists() ? mStateDir : mContext.getFilesDir();
            StatFs sf = new StatFs(target.getAbsolutePath());
            return sf.getAvailableBytes();
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    private static long estimateDirSizeBounded(@Nullable File dir) {
        if (dir == null || !dir.isDirectory()) return 0L;
        int[] visited = new int[]{0};
        return scanDirBytes(dir, 0, visited);
    }

    private static long scanDirBytes(@NonNull File dir, int depth, @NonNull int[] visited) {
        if (depth > 8 || visited[0] >= MAX_SIZE_SCAN_FILES) return 0L;
        File[] kids = dir.listFiles();
        if (kids == null) return 0L;
        long total = 0L;
        for (File k : kids) {
            if (visited[0]++ >= MAX_SIZE_SCAN_FILES) break;
            if (k.isDirectory()) {
                String n = k.getName();
                if ("proc".equals(n) || "sys".equals(n) || "dev".equals(n)) continue;
                total += scanDirBytes(k, depth + 1, visited);
            } else {
                total += k.length();
            }
        }
        return total;
    }

    @NonNull
    private static String runQuickShell(@NonNull String cmd, int timeoutSec) {
        try {
            File shBin = new File(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH, "sh");
            String shellPath = shBin.isFile() ? shBin.getAbsolutePath() : "/system/bin/sh";
            ProcessBuilder pb = new ProcessBuilder(shellPath, "-c", cmd);
            pb.redirectErrorStream(true);
            Map<String, String> env = pb.environment();
            String prefix = TermuxConstants.TERMUX_PREFIX_DIR_PATH;
            env.put("PREFIX", prefix);
            env.put("HOME", TermuxConstants.TERMUX_HOME_DIR_PATH);
            env.put("PATH", prefix + "/bin:" + System.getenv("PATH"));
            env.put("LD_LIBRARY_PATH", prefix + "/lib");
            Process p = pb.start();
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            Thread t = new Thread(() -> {
                try (InputStream is = p.getInputStream()) {
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = is.read(buf)) > 0) {
                        if (baos.size() < 64 * 1024) baos.write(buf, 0, n);
                    }
                } catch (Exception ignored) {
                }
            });
            t.start();
            boolean done = p.waitFor(timeoutSec, TimeUnit.SECONDS);
            if (!done) p.destroyForcibly();
            t.join(1200L);
            return new String(baos.toByteArray(), StandardCharsets.UTF_8);
        } catch (Throwable ignored) {
            return "";
        }
    }
}
