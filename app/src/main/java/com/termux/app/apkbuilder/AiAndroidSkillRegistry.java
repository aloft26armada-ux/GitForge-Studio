package com.termux.app.apkbuilder;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Modular Android Skill Pack Registry for GitForge Studio's built-in AI Coding Agent.
 *
 * Injects compact, domain-accurate Android engineering guidance only when relevant
 * (either via automatic prompt/project/build-log scoring or explicit user-pinned chips,
 * capped at MAX_EXPLICIT_SKILLS=3 / MAX_AUTO_SKILLS=2 to prevent prompt bloat).
 */
public final class AiAndroidSkillRegistry {

    public static final int MAX_AUTO_SKILLS = 2;
    public static final int MAX_EXPLICIT_SKILLS = 3;

    public static final class SkillPack {
        public final String id;
        public final String icon;
        public final String name;
        public final String summary;
        public final List<String> keywords;
        public final String guidance;

        public SkillPack(@NonNull String id, @NonNull String icon, @NonNull String name,
                         @NonNull String summary, @NonNull List<String> keywords,
                         @NonNull String guidance) {
            this.id = id;
            this.icon = icon;
            this.name = name;
            this.summary = summary;
            this.keywords = keywords;
            this.guidance = guidance;
        }
    }

    private static final List<SkillPack> PACKS = Collections.unmodifiableList(Arrays.asList(
        new SkillPack(
            "compose_m3",
            "🎨",
            "Jetpack Compose & M3",
            "Modern Compose BOM, Material 3, state hoisting, edge-to-edge WindowInsets",
            Arrays.asList("compose", "composable", "material3", "material 3", "scaffold", "lazycolumn",
                "remember", "stateflow", "navigation-compose", "modifier", "viewmodel", "jetpack"),
            "- Use Material 3 (`androidx.compose.material3.*`) and Compose BOM; avoid legacy `androidx.compose.material` (M2) imports.\n"
                + "- Hoist state via immutable UI state data classes + `StateFlow`/`collectAsState()`; use `rememberSaveable` for rotation-safe local UI state.\n"
                + "- Always consume `Scaffold` `innerPadding` and `WindowInsets.safeDrawing` / `statusBarsPadding()` for Android 15 edge-to-edge compliance.\n"
                + "- Keep `Modifier` order intentional (padding after clickable/background vs before) and supply stable `key` lambdas in `LazyColumn`/`LazyRow`."
        ),
        new SkillPack(
            "agp9_gradle",
            "⚙️",
            "AGP 9 & Turbo Gradle",
            "AGP 8.6–9.0, built-in Kotlin, configuration-cache safety, KSP, fast builds",
            Arrays.asList("gradle", "agp", "build.gradle", "settings.gradle", "configuration cache",
                "configuration-cache", "ksp", "kapt", "aapt2", "dependency", "maven", "plugin",
                "kotlin-android", "variant", "assembledebug", "assemblerelease", "proguard", "r8"),
            "- Keep tasks Configuration-Cache safe: NEVER capture `project` or read `project.ext` inside `doLast {}` / `doFirst {}`; resolve values at configuration time into local `def`/`val` variables or `Provider` inputs.\n"
                + "- On AGP 9.0+, prefer built-in Kotlin (`android.builtInKotlin=true`) and lazy `androidComponents { onVariants { ... } }` instead of deprecated `applicationVariants.all`.\n"
                + "- Prefer KSP over `kapt` for Room/Moshi/Hilt, avoid dynamic `+` dependency versions, and scope `google { content { includeGroupByRegex(...) } }` in `settings.gradle`.\n"
                + "- On Termux ARM64 builds, pass `-Pandroid.aapt2FromMavenOverride=\"$PREFIX/bin/aapt2\"` and keep `BUILD_TIMESTAMP` static in Debug builds so incremental caches stay warm."
        ),
        new SkillPack(
            "ndk_termux_arm64",
            "🔧",
            "NDK / C++ & ARM64",
            "CMake/ndk-build on Termux ARM64, 16 KB page alignment, static libc++, JNI",
            Arrays.asList("ndk", "cmake", "cmakelists", "android.mk", "jni", "cpp", "c++", "clang",
                "lld", "libxlorie", "libc++", "so ", ".so", "16kb", "16 kb", "page-size", "elf", "x86_64", "arm64"),
            "- Target `arm64-v8a` cleanly on Termux ARM64 hosts using Termux `clang`/`ld.lld`/`cmake`/`ninja` bridged against the Android NDK sysroot.\n"
                + "- Enforce 16 KB ELF page alignment for Android 15+ compatibility via linker flags `-Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384`.\n"
                + "- With `APP_STL := c++_static`, link `libc++_static.a` + `libc++abi.a` and never accidentally emit `-lc++_shared`.\n"
                + "- In JNI code, always pair `GetStringUTFChars`/`ReleaseStringUTFChars`, check `ExceptionCheck()`, and promote cross-thread jobjects with `NewGlobalRef`."
        ),
        new SkillPack(
            "proot_x11",
            "🐧",
            "PRoot Linux & X11",
            "proot-distro v5.x, embedded Termux:X11 (:lorie), bwrap/glycin, VirGL/Turnip",
            Arrays.asList("proot", "proot-distro", "x11", "lorie", "xfce", "lxqt", "openbox",
                "virgl", "turnip", "zink", "llvmpipe", "pulseaudio", "bwrap", "glycin", "archlinux", "ubuntu", "debian", "kali", "alpine"),
            "- `proot-distro` v5.x stores containers at `$PREFIX/var/lib/proot-distro/containers/<alias>/rootfs` (and `--name` instead of legacy `--override-alias`).\n"
                + "- For Arch Linux ARM64 use `menci/archlinuxarm:base` (or `ghcr.io/fwcd/archlinux:latest`), disable `CheckSpace` and add `DisableSandbox` in `/etc/pacman.conf`.\n"
                + "- Inside PRoot, modern GTK3/`gdk-pixbuf2` 2.44+ invokes `bwrap --unshare-all --seccomp` which fails without user namespaces — keep the `/usr/bin/bwrap` passthrough shim active.\n"
                + "- Prevent X11 black screens by setting `xfwm4` `use_compositing=false`, passing `XKB_CONFIG_ROOT` and extracted `TERMUX_X11_NATIVE_LIB_DIR`, probing `:0` + TCP `127.0.0.1:4713` non-blockingly, and auto-falling back to Mesa `llvmpipe` when VirGL/Turnip fails."
        ),
        new SkillPack(
            "android_security_perf",
            "🛡️",
            "Android 12–15 & Security",
            "PendingIntent immutability, FGS types, scoped storage, main-thread & crypto safety",
            Arrays.asList("security", "permission", "pendingintent", "foreground", "service",
                "wakelock", "anr", "crash", "memory", "leak", "keystore", "encrypt", "token",
                "csrf", "fileprovider", "android 14", "android 15", "phantom", "notification", "exported"),
            "- Always specify `PendingIntent.FLAG_IMMUTABLE` (or `FLAG_MUTABLE` only with explicit intents), explicit `android:exported` on components with intent-filters, and typed `startForeground(id, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_*)` on API 29+.\n"
                + "- Request `POST_NOTIFICATIONS` at runtime on API 33+, use `FileProvider` for cross-app file URIs, and never perform disk/network I/O on the Android main/UI thread.\n"
                + "- Protect secrets: use AES-256-GCM with unique IVs, never commit `*.jks`/`*.keystore`/`keystore.properties`, and use constant-time comparison (`MessageDigest.isEqual`) for tokens."
        ),
        new SkillPack(
            "xml_views_compat",
            "📐",
            "XML Views & Layouts",
            "ConstraintLayout, RecyclerView, non-transitive R, ViewBinding, Material themes",
            Arrays.asList("xml", "layout", "constraintlayout", "recyclerview", "linearlayout",
                "textview", "button", "fragment", "appcompat", "drawable", "vector", "theme", "style", "viewbinding", "inflate"),
            "- Respect `android.nonTransitiveRClass=true` and `android.nonFinalResIds=true`: reference each resource from its owning package `R` and use `if/else` instead of `switch` on `R.id.*` in library modules.\n"
                + "- Keep XML layouts flat (`ConstraintLayout` or simple `LinearLayout`), avoid nested `match_parent` inside `ScrollView`, and use `dp` for dimensions and `sp` for text.\n"
                + "- Match AppCompat/Material theme attributes (`?attr/colorSurface`, `?attr/colorOnSurface`) so both light and dark modes stay readable."
        )
    ));

    private AiAndroidSkillRegistry() {
    }

    @NonNull
    public static List<SkillPack> getAllPacks() {
        return PACKS;
    }

    @Nullable
    public static SkillPack findById(@Nullable String id) {
        if (id == null) return null;
        String clean = id.trim().toLowerCase(Locale.US);
        for (SkillPack p : PACKS) {
            if (p.id.equals(clean)) return p;
        }
        return null;
    }

    @NonNull
    public static JSONArray getCatalogJson() {
        JSONArray arr = new JSONArray();
        for (SkillPack p : PACKS) {
            try {
                arr.put(new JSONObject()
                    .put("id", p.id)
                    .put("icon", p.icon)
                    .put("name", p.name)
                    .put("summary", p.summary));
            } catch (Exception ignored) {
            }
        }
        return arr;
    }

    /**
     * Resolves the optimal compact set of skill packs for a single agent turn.
     *  - If explicitSkillIds contains valid IDs (and not only "auto"), honors up to MAX_EXPLICIT_SKILLS (3).
     *  - Otherwise auto-scores project metadata + user prompt + build log and selects up to MAX_AUTO_SKILLS (2).
     */
    @NonNull
    public static List<SkillPack> selectRelevantSkills(@Nullable JSONObject project,
                                                       @Nullable File projectDir,
                                                       @Nullable String userPrompt,
                                                       @Nullable String buildLog,
                                                       @Nullable List<String> explicitSkillIds) {
        // 1. Check explicit user-pinned skill IDs first
        if (explicitSkillIds != null && !explicitSkillIds.isEmpty()) {
            Set<String> seen = new LinkedHashSet<>();
            List<SkillPack> explicit = new ArrayList<>();
            for (String raw : explicitSkillIds) {
                if (raw == null) continue;
                String id = raw.trim().toLowerCase(Locale.US);
                if (id.isEmpty() || "auto".equals(id)) continue;
                if ("none".equals(id)) return Collections.emptyList();
                SkillPack pack = findById(id);
                if (pack != null && seen.add(pack.id)) {
                    explicit.add(pack);
                    if (explicit.size() >= MAX_EXPLICIT_SKILLS) break;
                }
            }
            if (!explicit.isEmpty()) return explicit;
        }

        // 2. Auto-route by scoring prompt, build log, and active project structure
        String combined = ((userPrompt != null ? userPrompt : "") + "\n" + (buildLog != null ? buildLog : ""))
            .toLowerCase(Locale.US);
        Map<String, Integer> scores = new LinkedHashMap<>();
        for (SkillPack p : PACKS) {
            int score = 0;
            for (String kw : p.keywords) {
                if (combined.contains(kw)) score += 3;
            }
            scores.put(p.id, score);
        }

        // Light project-context boost (only breaks ties or strengthens relevant match)
        if (project != null) {
            String ui = project.optString("ui_framework", "").toLowerCase(Locale.US);
            String tpl = project.optString("template_id", "").toLowerCase(Locale.US);
            if ("compose".equals(ui) || tpl.contains("compose")) {
                scores.put("compose_m3", scores.get("compose_m3") + 1);
            } else if ("xml".equals(ui)) {
                scores.put("xml_views_compat", scores.get("xml_views_compat") + 1);
            }
        }
        if (projectDir != null && projectDir.isDirectory()) {
            if (new File(projectDir, "app/src/main/cpp").isDirectory()
                    || new File(projectDir, "CMakeLists.txt").isFile()) {
                scores.put("ndk_termux_arm64", scores.get("ndk_termux_arm64") + 1);
            }
        }

        List<SkillPack> candidates = new ArrayList<>();
        for (SkillPack p : PACKS) {
            if (scores.getOrDefault(p.id, 0) >= 3) {
                candidates.add(p);
            }
        }
        candidates.sort((a, b) -> Integer.compare(scores.getOrDefault(b.id, 0), scores.getOrDefault(a.id, 0)));
        if (candidates.size() > MAX_AUTO_SKILLS) {
            return new ArrayList<>(candidates.subList(0, MAX_AUTO_SKILLS));
        }
        return candidates;
    }

    @NonNull
    public static String renderSkillPromptSection(@Nullable List<SkillPack> skills) {
        if (skills == null || skills.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        sb.append("ACTIVE ANDROID SKILL PACKS (apply these grounded best practices):\n");
        for (SkillPack s : skills) {
            sb.append("[").append(s.name).append("]\n").append(s.guidance).append("\n");
        }
        sb.append("\n");
        return sb.toString();
    }

    @NonNull
    public static JSONArray toSkillIdsJson(@Nullable List<SkillPack> skills) {
        JSONArray arr = new JSONArray();
        if (skills != null) {
            for (SkillPack s : skills) arr.put(s.id);
        }
        return arr;
    }
}
