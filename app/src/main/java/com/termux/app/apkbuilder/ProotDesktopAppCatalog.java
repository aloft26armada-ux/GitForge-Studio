package com.termux.app.apkbuilder;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Curated 1-Tap ARM64 Linux Desktop Apps Catalog for PRoot containers.
 *
 * Supports APT (Ubuntu/Debian/Kali), Pacman (Arch), APK (Alpine), and DNF (Fedora),
 * performs zero-subprocess rootfs detection for installed apps, and automatically patches
 * Chromium and VS Code `.desktop` launchers with `--no-sandbox` for Termux:X11.
 */
public final class ProotDesktopAppCatalog {

    public static final class DesktopAppSpec {
        public final String id;
        public final String name;
        public final String icon;
        public final String category;
        public final String description;
        public final String aptPkg;
        public final String pacmanPkg;
        public final String apkPkg;
        public final String dnfPkg;
        public final List<String> detectPaths;
        public final boolean needsNoSandboxPatch;

        public DesktopAppSpec(String id, String name, String icon, String category, String description,
                              String aptPkg, String pacmanPkg, String apkPkg, String dnfPkg,
                              List<String> detectPaths, boolean needsNoSandboxPatch) {
            this.id = id;
            this.name = name;
            this.icon = icon;
            this.category = category;
            this.description = description;
            this.aptPkg = aptPkg;
            this.pacmanPkg = pacmanPkg;
            this.apkPkg = apkPkg;
            this.dnfPkg = dnfPkg;
            this.detectPaths = detectPaths;
            this.needsNoSandboxPatch = needsNoSandboxPatch;
        }
    }

    private static final List<DesktopAppSpec> CATALOG = Collections.unmodifiableList(Arrays.asList(
        new DesktopAppSpec("vscode", "VS Code", "💙", "Development",
            "Visual Studio Code ARM64 IDE (auto-patched with --no-sandbox)",
            "__VSCODE_ARM64__", "code", "code-oss", "code",
            Arrays.asList("usr/bin/code", "usr/share/code/code", "usr/bin/code-oss"), true),
        new DesktopAppSpec("chromium", "Chromium", "🌐", "Browser",
            "Fast desktop browser (auto-patched with --no-sandbox for PRoot)",
            "chromium", "chromium", "chromium", "chromium",
            Arrays.asList("usr/bin/chromium", "usr/bin/chromium-browser"), true),
        new DesktopAppSpec("firefox", "Firefox", "🦊", "Browser",
            "Mozilla Firefox ESR / Desktop web browser",
            "firefox-esr", "firefox", "firefox", "firefox",
            Arrays.asList("usr/bin/firefox", "usr/bin/firefox-esr"), false),
        new DesktopAppSpec("dev_suite", "Dev Suite", "🛠️", "Development",
            "Git, Python 3, pip, Node.js, GCC, Make, CMake, and curl",
            "git python3 python3-pip nodejs npm build-essential cmake curl wget",
            "git python python-pip nodejs npm base-devel cmake curl wget",
            "git python3 py3-pip nodejs npm build-base cmake curl wget",
            "git python3 python3-pip nodejs npm gcc gcc-c++ make cmake curl wget",
            Arrays.asList("usr/bin/gcc", "usr/bin/node"), false),
        new DesktopAppSpec("libreoffice", "LibreOffice", "📄", "Office",
            "Writer, Calc, and Impress full Linux office suite",
            "libreoffice", "libreoffice-fresh", "libreoffice", "libreoffice",
            Arrays.asList("usr/bin/libreoffice", "usr/bin/soffice"), false),
        new DesktopAppSpec("gimp", "GIMP", "🎨", "Design",
            "GNU Image Manipulation Program for raster editing",
            "gimp", "gimp", "gimp", "gimp",
            Arrays.asList("usr/bin/gimp"), false),
        new DesktopAppSpec("vlc", "VLC Media", "🎬", "Media",
            "Universal desktop audio & video media player",
            "vlc", "vlc", "vlc", "vlc",
            Arrays.asList("usr/bin/vlc"), false),
        new DesktopAppSpec("inkscape", "Inkscape", "✒️", "Design",
            "Professional SVG vector graphics editor",
            "inkscape", "inkscape", "inkscape", "inkscape",
            Arrays.asList("usr/bin/inkscape"), false),
        new DesktopAppSpec("krita", "Krita", "🖌️", "Design",
            "Digital painting and illustration studio",
            "krita", "krita", "krita", "krita",
            Arrays.asList("usr/bin/krita"), false),
        new DesktopAppSpec("audacity", "Audacity", "🎧", "Media",
            "Multi-track audio recorder and editor",
            "audacity", "audacity", "audacity", "audacity",
            Arrays.asList("usr/bin/audacity"), false),
        new DesktopAppSpec("geany", "Geany IDE", "⚡", "Development",
            "Lightweight fast C/C++/Python/Java desktop code editor",
            "geany", "geany", "geany", "geany",
            Arrays.asList("usr/bin/geany"), false),
        new DesktopAppSpec("blender", "Blender 3D", "🧊", "Design",
            "3D modeling, sculpting, and rendering suite",
            "blender", "blender", "blender", "blender",
            Arrays.asList("usr/bin/blender"), false),
        new DesktopAppSpec("filezilla", "FileZilla", "📡", "Network",
            "Graphical FTP / SFTP / FTPS file transfer client",
            "filezilla", "filezilla", "filezilla", "filezilla",
            Arrays.asList("usr/bin/filezilla"), false),
        new DesktopAppSpec("thunderbird", "Thunderbird", "✉️", "Office",
            "Desktop email, calendar, and RSS client",
            "thunderbird", "thunderbird", "thunderbird", "thunderbird",
            Arrays.asList("usr/bin/thunderbird"), false),
        new DesktopAppSpec("evince", "PDF Viewer", "📕", "Office",
            "Fast PDF and document reader (Evince / Atril)",
            "evince", "evince", "evince", "evince",
            Arrays.asList("usr/bin/evince", "usr/bin/atril"), false),
        new DesktopAppSpec("sqlitebrowser", "SQLite DB", "🗄️", "Development",
            "DB Browser for SQLite graphical database inspector",
            "sqlitebrowser", "sqlitebrowser", "sqlitebrowser", "sqlitebrowser",
            Arrays.asList("usr/bin/sqlitebrowser"), false),
        new DesktopAppSpec("qbittorrent", "qBittorrent", "⬇️", "Network",
            "Lightweight open-source BitTorrent desktop client",
            "qbittorrent", "qbittorrent", "qbittorrent", "qbittorrent",
            Arrays.asList("usr/bin/qbittorrent"), false),
        new DesktopAppSpec("sec_tools", "Security CLI", "🛡️", "Security",
            "Nmap, Netcat, Tcpdump, Hydra, and Python security utilities",
            "nmap netcat-openbsd tcpdump whois dnsutils",
            "nmap openbsd-netcat tcpdump whois bind",
            "nmap nmap-ncat tcpdump whois bind-tools",
            "nmap nmap-ncat tcpdump whois bind-utils",
            Arrays.asList("usr/bin/nmap"), false)
    ));

    private ProotDesktopAppCatalog() {
    }

    @NonNull
    public static List<DesktopAppSpec> getAllSpecs() {
        return CATALOG;
    }

    @Nullable
    public static DesktopAppSpec findById(@Nullable String id) {
        if (id == null) return null;
        String clean = id.trim().toLowerCase(Locale.US);
        for (DesktopAppSpec s : CATALOG) {
            if (s.id.equals(clean)) return s;
        }
        return null;
    }

    /**
     * Zero-subprocess detection of installed desktop apps by probing binaries directly
     * inside the PRoot rootfs directory.
     */
    @NonNull
    public static Set<String> detectInstalledAppsInRootfs(@Nullable File rootfsDir) {
        Set<String> installed = new LinkedHashSet<>();
        if (rootfsDir == null || !rootfsDir.isDirectory()) return installed;
        for (DesktopAppSpec spec : CATALOG) {
            for (String rel : spec.detectPaths) {
                File f = new File(rootfsDir, rel);
                if (f.exists()) {
                    installed.add(spec.id);
                    break;
                }
            }
        }
        return installed;
    }

    @NonNull
    public static JSONArray buildCatalogJson(@Nullable Set<String> installedIds,
                                             @Nullable Map<String, Long> appLastUsedMap) {
        List<DesktopAppSpec> sorted = new ArrayList<>(CATALOG);
        sorted.sort((a, b) -> {
            long la = appLastUsedMap != null && appLastUsedMap.containsKey(a.id) ? appLastUsedMap.get(a.id) : 0L;
            long lb = appLastUsedMap != null && appLastUsedMap.containsKey(b.id) ? appLastUsedMap.get(b.id) : 0L;
            if (la != lb) return Long.compare(lb, la);
            boolean ia = installedIds != null && installedIds.contains(a.id);
            boolean ib = installedIds != null && installedIds.contains(b.id);
            if (ia != ib) return ia ? -1 : 1;
            return Integer.compare(CATALOG.indexOf(a), CATALOG.indexOf(b));
        });

        JSONArray arr = new JSONArray();
        for (DesktopAppSpec s : sorted) {
            try {
                boolean isInst = installedIds != null && installedIds.contains(s.id);
                long lu = appLastUsedMap != null && appLastUsedMap.containsKey(s.id) ? appLastUsedMap.get(s.id) : 0L;
                arr.put(new JSONObject()
                    .put("id", s.id)
                    .put("name", s.name)
                    .put("icon", s.icon)
                    .put("category", s.category)
                    .put("description", s.description)
                    .put("installed", isInst)
                    .put("last_used_at", lu)
                    .put("needs_no_sandbox_patch", s.needsNoSandboxPatch));
            } catch (Exception ignored) {
            }
        }
        return arr;
    }

    /**
     * Generates a POSIX shell script to install a 1-tap desktop app inside the chosen PRoot container
     * and applies automatic `--no-sandbox` `.desktop` launcher fixes where required (Chromium / VS Code).
     */
    @NonNull
    public static String buildInstallAppScript(@NonNull String alias, @NonNull String appId) {
        DesktopAppSpec spec = findById(appId);
        if (spec == null) {
            throw new IllegalArgumentException("Unknown desktop app: " + appId);
        }
        String safeAlias = ProotDesktopPreset.sanitizeAlias(alias);

        StringBuilder guest = new StringBuilder();
        guest.append("set -e\n");
        guest.append("export DEBIAN_FRONTEND=noninteractive\n");
        guest.append("echo '[App] Installing ").append(spec.name).append(" inside ").append(safeAlias).append("...'\n");

        if ("__VSCODE_ARM64__".equals(spec.aptPkg)) {
            guest.append("if command -v apt-get >/dev/null 2>&1; then\n")
                .append("  apt-get update -y\n")
                .append("  apt-get install -y --no-install-recommends curl ca-certificates gnupg libasound2t64 libgbm1 libnss3 libxkbfile1 2>/dev/null || ")
                .append("apt-get install -y --no-install-recommends curl ca-certificates gnupg libgbm1 libnss3 libxkbfile1\n")
                .append("  curl -fsSL 'https://code.visualstudio.com/sha/download?build=stable&os=linux-deb-arm64' -o /tmp/vscode-arm64.deb\n")
                .append("  apt-get install -y /tmp/vscode-arm64.deb || (dpkg -i /tmp/vscode-arm64.deb; apt-get -f install -y)\n")
                .append("  rm -f /tmp/vscode-arm64.deb\n")
                .append("elif command -v pacman >/dev/null 2>&1; then\n")
                .append("  sed -i 's/^CheckSpace/#CheckSpace/' /etc/pacman.conf 2>/dev/null || true\n")
                .append("  grep -q '^DisableSandbox' /etc/pacman.conf 2>/dev/null || sed -i '/^\\[options\\]/a DisableSandbox' /etc/pacman.conf 2>/dev/null || true\n")
                .append("  pacman -Sy --noconfirm --needed ").append(spec.pacmanPkg).append("\n")
                .append("elif command -v apk >/dev/null 2>&1; then\n")
                .append("  apk add --no-cache ").append(spec.apkPkg).append("\n")
                .append("elif command -v dnf >/dev/null 2>&1; then\n")
                .append("  dnf install -y ").append(spec.dnfPkg).append("\n")
                .append("fi\n");
        } else if ("chromium".equals(spec.id)) {
            guest.append("if command -v apt-get >/dev/null 2>&1; then\n")
                .append("  apt-get update -y\n")
                .append("  apt-get install -y --no-install-recommends chromium 2>/dev/null || apt-get install -y --no-install-recommends chromium-browser\n")
                .append("elif command -v pacman >/dev/null 2>&1; then\n")
                .append("  sed -i 's/^CheckSpace/#CheckSpace/' /etc/pacman.conf 2>/dev/null || true\n")
                .append("  grep -q '^DisableSandbox' /etc/pacman.conf 2>/dev/null || sed -i '/^\\[options\\]/a DisableSandbox' /etc/pacman.conf 2>/dev/null || true\n")
                .append("  pacman -Sy --noconfirm --needed ").append(spec.pacmanPkg).append("\n")
                .append("elif command -v apk >/dev/null 2>&1; then\n")
                .append("  apk add --no-cache ").append(spec.apkPkg).append("\n")
                .append("elif command -v dnf >/dev/null 2>&1; then\n")
                .append("  dnf install -y ").append(spec.dnfPkg).append("\n")
                .append("fi\n");
        } else if ("firefox".equals(spec.id)) {
            guest.append("if command -v apt-get >/dev/null 2>&1; then\n")
                .append("  apt-get update -y\n")
                .append("  apt-get install -y --no-install-recommends firefox-esr 2>/dev/null || apt-get install -y --no-install-recommends firefox\n")
                .append("elif command -v pacman >/dev/null 2>&1; then\n")
                .append("  sed -i 's/^CheckSpace/#CheckSpace/' /etc/pacman.conf 2>/dev/null || true\n")
                .append("  grep -q '^DisableSandbox' /etc/pacman.conf 2>/dev/null || sed -i '/^\\[options\\]/a DisableSandbox' /etc/pacman.conf 2>/dev/null || true\n")
                .append("  pacman -Sy --noconfirm --needed ").append(spec.pacmanPkg).append("\n")
                .append("elif command -v apk >/dev/null 2>&1; then\n")
                .append("  apk add --no-cache ").append(spec.apkPkg).append("\n")
                .append("elif command -v dnf >/dev/null 2>&1; then\n")
                .append("  dnf install -y ").append(spec.dnfPkg).append("\n")
                .append("fi\n");
        } else {
            guest.append("if command -v apt-get >/dev/null 2>&1; then\n")
                .append("  apt-get update -y\n")
                .append("  apt-get install -y --no-install-recommends ").append(spec.aptPkg).append("\n")
                .append("elif command -v pacman >/dev/null 2>&1; then\n")
                .append("  sed -i 's/^CheckSpace/#CheckSpace/' /etc/pacman.conf 2>/dev/null || true\n")
                .append("  grep -q '^DisableSandbox' /etc/pacman.conf 2>/dev/null || sed -i '/^\\[options\\]/a DisableSandbox' /etc/pacman.conf 2>/dev/null || true\n")
                .append("  pacman -Sy --noconfirm --needed ").append(spec.pacmanPkg).append("\n")
                .append("elif command -v apk >/dev/null 2>&1; then\n")
                .append("  apk add --no-cache ").append(spec.apkPkg).append("\n")
                .append("elif command -v dnf >/dev/null 2>&1; then\n")
                .append("  dnf install -y ").append(spec.dnfPkg).append("\n")
                .append("fi\n");
        }

        if (spec.needsNoSandboxPatch) {
            guest.append("for _df in /usr/share/applications/*chromium*.desktop /usr/share/applications/*code*.desktop; do\n")
                .append("  [ -f \"$_df\" ] || continue\n")
                .append("  if ! grep -q -- '--no-sandbox' \"$_df\"; then\n")
                .append("    sed -i 's|^Exec=\\([^ ]*\\)|Exec=\\1 --no-sandbox|g' \"$_df\" 2>/dev/null || true\n")
                .append("  fi\n")
                .append("done\n")
                .append("echo '[App] Applied PRoot --no-sandbox launcher patch.'\n");
        }
        guest.append("echo '[App] ").append(spec.name).append(" installed successfully.'\n");

        return "set -e\n"
            + "proot-distro login " + ProotDesktopPreset.shQuote(safeAlias)
            + " --shared-tmp -- sh -lc " + ProotDesktopPreset.shQuote(guest.toString()) + "\n";
    }
}
