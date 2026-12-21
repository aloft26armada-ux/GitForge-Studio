package com.termux.app.apkbuilder;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.termux.TermuxConstants;

import org.json.JSONArray;
import org.json.JSONObject;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;

/**
 * Live Real App Preview Manager.
 *
 * Bridges the physical Android device runtime with the active Android project:
 *  - Parses real AndroidManifest.xml, app/build.gradle(.kts) applicationId, res/values/*.xml,
 *    res/layout/*.xml, and assets/**\/*.html into a live, interactive preview bundle.
 *  - Inspects physical device PackageManager state (installed version, launchability) and
 *    checks whether the latest compiled APK is up to date with current project source files.
 *  - Supports silent Termux ADB hot-install & activity launch when wireless ADB is paired,
 *    and reads live device logcat filtered for the target app package.
 */
public final class LiveAppPreviewManager {

    private static final Pattern PAT_APP_ID = Pattern.compile("applicationId\\s*[=\\s]+[\"']([A-Za-z0-9_.]+)[\"']");
    private static final Pattern PAT_NAMESPACE = Pattern.compile("namespace\\s*[=\\s]+[\"']([A-Za-z0-9_.]+)[\"']");

    private final Context mContext;
    private final ApkBuilderDatabaseHelper mDb;

    public LiveAppPreviewManager(@NonNull Context context, @NonNull ApkBuilderDatabaseHelper db) {
        this.mContext = context.getApplicationContext();
        this.mDb = db;
    }

    @NonNull
    public JSONObject buildLivePreviewState(@NonNull String ownerId, @NonNull JSONObject project) throws Exception {
        String projectId = project.optString("id", "");
        File projectDir = new File(project.optString("source_location", ""));
        String fallbackPkg = project.optString("package_name", "com.example.app");
        String fallbackName = project.optString("name", "Android App");

        // 1. Parse res/values/* (strings, colors, dimens, themes)
        Map<String, String> strings = new LinkedHashMap<>();
        Map<String, String> colors = new LinkedHashMap<>();
        Map<String, String> dimens = new LinkedHashMap<>();
        File resDir = resolveResDir(projectDir);
        if (resDir != null) {
            parseValuesResources(new File(resDir, "values"), strings, colors, dimens);
        }

        // 2. Parse AndroidManifest.xml + applicationId from build.gradle(.kts)
        JSONObject manifestInfo = parseManifestAndPackage(projectDir, fallbackPkg, fallbackName, strings);
        String realPackage = manifestInfo.optString("package_name", fallbackPkg);
        String appLabel = manifestInfo.optString("app_label", fallbackName);

        // 3. Discover and parse all res/layout/*.xml files into interactive view trees
        JSONArray layouts = new JSONArray();
        if (resDir != null) {
            File layoutDir = new File(resDir, "layout");
            if (layoutDir.isDirectory()) {
                File[] xmlFiles = layoutDir.listFiles((d, n) -> n.toLowerCase(Locale.US).endsWith(".xml"));
                if (xmlFiles != null) {
                    Arrays.sort(xmlFiles, Comparator.comparing(File::getName));
                    // Put activity_main.xml first if present
                    List<File> ordered = new ArrayList<>(Arrays.asList(xmlFiles));
                    ordered.sort((a, b) -> {
                        boolean am = "activity_main.xml".equalsIgnoreCase(a.getName());
                        boolean bm = "activity_main.xml".equalsIgnoreCase(b.getName());
                        if (am != bm) return am ? -1 : 1;
                        return a.getName().compareToIgnoreCase(b.getName());
                    });
                    for (File lf : ordered) {
                        JSONObject layoutObj = new JSONObject();
                        layoutObj.put("name", lf.getName());
                        layoutObj.put("res_name", lf.getName().replaceFirst("\\.xml$", ""));
                        layoutObj.put("rel_path", ProjectManagerAndScaffolder.getRelativePath(projectDir, lf));
                        layoutObj.put("modified_at", lf.lastModified());
                        layoutObj.put("tree", parseLayoutXmlToJson(lf, strings, colors, dimens));
                        layouts.put(layoutObj);
                    }
                }
            }
        }

        // 4. Discover web/hybrid HTML entrypoints under app/src/main/assets/
        JSONArray webEntries = new JSONArray();
        File assetsDir = resolveAssetsDir(projectDir);
        if (assetsDir != null && assetsDir.isDirectory()) {
            List<File> htmls = new ArrayList<>();
            collectHtmlAssets(assetsDir, htmls, 0);
            htmls.sort((a, b) -> {
                boolean ai = "index.html".equalsIgnoreCase(a.getName());
                boolean bi = "index.html".equalsIgnoreCase(b.getName());
                if (ai != bi) return ai ? -1 : 1;
                return a.getAbsolutePath().compareToIgnoreCase(b.getAbsolutePath());
            });
            for (File hf : htmls) {
                String relAsset = ProjectManagerAndScaffolder.getRelativePath(assetsDir, hf);
                webEntries.put(new JSONObject()
                    .put("name", relAsset)
                    .put("url", "/api/projects/" + projectId + "/preview-asset/" + relAsset)
                    .put("modified_at", hf.lastModified()));
            }
        }

        // 5. Find latest built Debug APK (preferred for Live Preview) or newest built APK
        JSONObject latestApk = null;
        JSONObject fallbackApk = null;
        long latestSourceMtime = findLatestSourceTimestamp(projectDir);
        List<JSONObject> arts = mDb.listArtifacts(projectId, ownerId);
        for (JSONObject art : arts) {
            if ("apk".equalsIgnoreCase(art.optString("artifact_type", ""))) {
                File f = new File(art.optString("storage_location", ""));
                if (f.isFile() && f.length() > 0) {
                    JSONObject cand = new JSONObject(art.toString());
                    cand.put("file_name", f.getName());
                    cand.put("file_mtime", f.lastModified());
                    boolean isDebug = f.getName().toLowerCase(Locale.US).contains("debug")
                        || "debug".equalsIgnoreCase(art.optString("build_type", ""));
                    if (isDebug && latestApk == null) {
                        latestApk = cand;
                        break;
                    }
                    if (fallbackApk == null) fallbackApk = cand;
                }
            }
        }
        if (latestApk == null) {
            File debugDiskApk = findNewestDebugApkOnDisk(projectDir);
            if (debugDiskApk != null && debugDiskApk.isFile()) {
                latestApk = new JSONObject()
                    .put("id", "")
                    .put("artifact_type", "apk")
                    .put("storage_location", debugDiskApk.getAbsolutePath())
                    .put("file_name", debugDiskApk.getName())
                    .put("file_size", debugDiskApk.length())
                    .put("file_mtime", debugDiskApk.lastModified())
                    .put("created_at", debugDiskApk.lastModified());
            } else if (fallbackApk != null) {
                latestApk = fallbackApk;
            } else {
                File diskApk = BuildScriptManager.harvestBuiltArtifact(projectDir, "apk", 0L, null);
                if (diskApk != null && diskApk.isFile()) {
                    latestApk = new JSONObject()
                        .put("id", "")
                        .put("artifact_type", "apk")
                        .put("storage_location", diskApk.getAbsolutePath())
                        .put("file_name", diskApk.getName())
                        .put("file_size", diskApk.length())
                        .put("file_mtime", diskApk.lastModified())
                        .put("created_at", diskApk.lastModified());
                }
            }
        }
        boolean hasBuiltApk = latestApk != null;
        long apkBuiltMs = latestApk != null ? Math.max(latestApk.optLong("created_at", 0L), latestApk.optLong("file_mtime", 0L)) : 0L;
        boolean needsRebuild = !hasBuiltApk || (latestSourceMtime > (apkBuiltMs + 1500L));

        // 5b. Detect Jetpack Compose screens (@Composable functions)
        JSONArray composeScreens = detectComposeScreens(projectDir);

        // 6. Inspect real physical Android device install state via PackageManager
        JSONObject deviceInstall = inspectInstalledPackage(realPackage);

        JSONObject colorsJson = new JSONObject();
        for (Map.Entry<String, String> e : colors.entrySet()) colorsJson.put(e.getKey(), e.getValue());
        JSONObject stringsJson = new JSONObject();
        for (Map.Entry<String, String> e : strings.entrySet()) stringsJson.put(e.getKey(), e.getValue());

        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("project_id", projectId);
        out.put("project_name", fallbackName);
        out.put("app_label", appLabel);
        out.put("package_name", realPackage);
        out.put("language", project.optString("language", "kotlin"));
        out.put("manifest", manifestInfo);
        out.put("layouts", layouts);
        out.put("web_entries", webEntries);
        out.put("colors", colorsJson);
        out.put("strings", stringsJson);
        out.put("compose_screens", composeScreens);
        out.put("uses_compose", composeScreens.length() > 0);
        out.put("sandbox_ready", hasBuiltApk);
        out.put("sandbox_logs", ApkSandboxRuntime.getLogs(projectId));
        out.put("has_built_apk", hasBuiltApk);
        out.put("latest_apk", latestApk != null ? latestApk : JSONObject.NULL);
        out.put("latest_source_mtime", latestSourceMtime);
        out.put("needs_rebuild", needsRebuild);
        out.put("device_install", deviceInstall);
        out.put("device_model", Build.MANUFACTURER + " " + Build.MODEL + " (Android " + Build.VERSION.RELEASE + ", API " + Build.VERSION.SDK_INT + ")");
        return out;
    }

    @NonNull
    public JSONObject inspectInstalledPackage(@NonNull String packageName) {
        JSONObject out = new JSONObject();
        try {
            out.put("package_name", packageName);
            out.put("installed", false);
            out.put("launchable", false);
            out.put("version_name", "");
            out.put("version_code", 0L);
            out.put("last_update_time", 0L);
            if (packageName.trim().isEmpty()) return out;

            PackageManager pm = mContext.getPackageManager();
            if (pm == null) return out;
            try {
                PackageInfo pi = pm.getPackageInfo(packageName, 0);
                if (pi != null) {
                    out.put("installed", true);
                    out.put("version_name", pi.versionName != null ? pi.versionName : "");
                    long vCode = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P ? pi.getLongVersionCode() : pi.versionCode;
                    out.put("version_code", vCode);
                    out.put("last_update_time", pi.lastUpdateTime);
                    Intent launch = pm.getLaunchIntentForPackage(packageName);
                    out.put("launchable", launch != null);
                }
            } catch (PackageManager.NameNotFoundException ignored) {
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    /**
     * Reads recent physical-device logcat filtered for the target app package.
     */
    @NonNull
    public JSONObject readDeviceLogcat(@NonNull String packageName, int maxLines) {
        JSONObject out = new JSONObject();
        int limit = Math.max(20, Math.min(400, maxLines));
        try {
            String rawLog = "";
            String source = "system_logcat";

            // Try Termux ADB first (captures other apps' PIDs reliably on Android 11+ when paired)
            File adbBin = findAdbBinary();
            if (adbBin != null) {
                String devices = runQuickCmd(Arrays.asList(adbBin.getAbsolutePath(), "devices"), 4);
                if (hasOnlineAdbDevice(devices)) {
                    String pid = runQuickCmd(Arrays.asList(adbBin.getAbsolutePath(), "shell", "pidof", "-s", packageName), 4).trim();
                    if (!pid.isEmpty() && pid.matches("^\\d+$")) {
                        rawLog = runQuickCmd(Arrays.asList(adbBin.getAbsolutePath(), "logcat", "-d", "-v", "time", "--pid=" + pid, "-t", String.valueOf(limit)), 6);
                        source = "adb_pid_" + pid;
                    } else {
                        rawLog = runQuickCmd(Arrays.asList(adbBin.getAbsolutePath(), "logcat", "-d", "-v", "time", "-t", "300"), 6);
                        rawLog = filterLinesForPackage(rawLog, packageName, limit);
                        source = "adb_filtered";
                    }
                }
            }

            if (rawLog.trim().isEmpty()) {
                String sysLog = runQuickCmd(Arrays.asList("/system/bin/logcat", "-d", "-v", "time", "-t", "250"), 5);
                rawLog = filterLinesForPackage(sysLog, packageName, limit);
            }

            out.put("ok", true);
            out.put("package_name", packageName);
            out.put("source", source);
            out.put("logs", rawLog.trim().isEmpty()
                ? ("No recent runtime logs captured for " + packageName + ". Launch the app on the device and tap Refresh Logcat.")
                : rawLog);
        } catch (Exception e) {
            try {
                out.put("ok", true)
                    .put("package_name", packageName)
                    .put("source", "unavailable")
                    .put("logs", "Logcat unavailable: " + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()));
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    /**
     * Attempts silent APK install & launch via Termux wireless ADB if an online device is connected.
     * Returns adb_available=false cleanly if ADB isn't paired so the UI falls back to native installer.
     */
    @NonNull
    public JSONObject tryAdbSilentInstallAndLaunch(@NonNull String ownerId, @NonNull JSONObject project) throws Exception {
        String projectId = project.optString("id", "");
        File projectDir = new File(project.optString("source_location", ""));
        JSONObject manifest = parseManifestAndPackage(projectDir, project.optString("package_name", ""), project.optString("name", ""), Collections.emptyMap());
        String pkg = manifest.optString("package_name", project.optString("package_name", ""));

        File apkFile = null;
        for (JSONObject art : mDb.listArtifacts(projectId, ownerId)) {
            if ("apk".equalsIgnoreCase(art.optString("artifact_type", ""))) {
                File f = new File(art.optString("storage_location", ""));
                if (f.isFile()) { apkFile = f; break; }
            }
        }
        if (apkFile == null) {
            return new JSONObject().put("ok", false).put("adb_available", false).put("error", "No compiled APK found. Build the project first.");
        }

        File adbBin = findAdbBinary();
        if (adbBin == null) {
            return new JSONObject().put("ok", false).put("adb_available", false)
                .put("error", "Termux ADB not found (using Android native installer instead).");
        }
        String devs = runQuickCmd(Arrays.asList(adbBin.getAbsolutePath(), "devices"), 5);
        if (!hasOnlineAdbDevice(devs)) {
            return new JSONObject().put("ok", false).put("adb_available", false)
                .put("error", "No paired wireless ADB device online (using Android native installer instead).");
        }

        String installOut = runQuickCmd(Arrays.asList(adbBin.getAbsolutePath(), "install", "-r", "-t", apkFile.getAbsolutePath()), 45);
        boolean ok = installOut.contains("Success");
        String launchOut = "";
        if (ok && !pkg.isEmpty()) {
            launchOut = runQuickCmd(Arrays.asList(adbBin.getAbsolutePath(), "shell", "monkey", "-p", pkg, "-c", "android.intent.category.LAUNCHER", "1"), 8);
        }
        return new JSONObject()
            .put("ok", ok)
            .put("adb_available", true)
            .put("package_name", pkg)
            .put("install_output", installOut.trim())
            .put("launch_output", launchOut.trim())
            .put("error", ok ? "" : ("ADB install failed: " + installOut.trim()));
    }

    @Nullable
    public File resolvePreviewAssetFile(@NonNull File projectDir, @NonNull String relAssetPath) {
        String clean = relAssetPath.replace('\\', '/').replaceAll("^/+", "");
        if (clean.isEmpty() || clean.contains("..")) return null;
        File assetsDir = resolveAssetsDir(projectDir);
        if (assetsDir != null) {
            File f = new File(assetsDir, clean);
            if (isFileInside(assetsDir, f)) return f;
        }
        File resDir = resolveResDir(projectDir);
        if (resDir != null) {
            File f = new File(resDir, clean);
            if (isFileInside(resDir, f)) return f;
        }
        return null;
    }

    // =========================================================================
    // MANIFEST, RESOURCES & XML LAYOUT PARSING
    // =========================================================================

    @Nullable
    public static File findNewestDebugApkOnDisk(@NonNull File projectDir) {
        File best = null;
        for (String rel : new String[]{"app/build/outputs/apk/debug", "app/build/intermediates/apk/debug", "build/outputs/apk/debug", "build/intermediates/apk/debug"}) {
            File dir = new File(projectDir, rel);
            if (!dir.isDirectory()) continue;
            File[] kids = dir.listFiles();
            if (kids == null) continue;
            for (File k : kids) {
                if (k.isFile() && k.length() > 0 && k.getName().toLowerCase(Locale.US).endsWith(".apk")) {
                    if (best == null || k.lastModified() > best.lastModified()) best = k;
                }
            }
        }
        return best;
    }

    @Nullable
    public static File findLatestApkOnDisk(@NonNull ApkBuilderDatabaseHelper db,
                                           @NonNull String ownerId,
                                           @NonNull String projectId,
                                           @NonNull File projectDir) {
        File fallback = null;
        for (JSONObject art : db.listArtifacts(projectId, ownerId)) {
            if ("apk".equalsIgnoreCase(art.optString("artifact_type", ""))) {
                File f = new File(art.optString("storage_location", ""));
                if (f.isFile() && f.length() > 0) {
                    if (f.getName().toLowerCase(Locale.US).contains("debug")) return f;
                    if (fallback == null) fallback = f;
                }
            }
        }
        File debugDisk = findNewestDebugApkOnDisk(projectDir);
        if (debugDisk != null) return debugDisk;
        if (fallback != null) return fallback;
        File diskApk = BuildScriptManager.harvestBuiltArtifact(projectDir, "apk", 0L, null);
        return (diskApk != null && diskApk.isFile() && diskApk.length() > 0) ? diskApk : null;
    }

    @NonNull
    public static JSONArray detectComposeScreens(@NonNull File projectDir) {
        JSONArray out = new JSONArray();
        List<File> ktFiles = new ArrayList<>();
        File srcDir = new File(projectDir, "app/src/main");
        if (!srcDir.isDirectory()) srcDir = new File(projectDir, "src/main");
        if (srcDir.isDirectory()) collectKotlinFiles(srcDir, ktFiles, 0);
        Pattern pat = Pattern.compile("@Composable\\s+(?:private\\s+|internal\\s+|public\\s+)?fun\\s+([A-Za-z0-9_]+)\\s*\\(");
        for (File kf : ktFiles) {
            String txt = BuildRequirementDetector.readFileQuietly(kf);
            if (!txt.contains("@Composable")) continue;
            Matcher m = pat.matcher(txt);
            while (m.find() && out.length() < 20) {
                try {
                    out.put(new JSONObject()
                        .put("name", m.group(1))
                        .put("file", ProjectManagerAndScaffolder.getRelativePath(projectDir, kf)));
                } catch (Exception ignored) {
                }
            }
        }
        return out;
    }

    private static void collectKotlinFiles(@NonNull File dir, @NonNull List<File> out, int depth) {
        if (depth > 8 || !dir.isDirectory() || out.size() >= 60) return;
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File k : kids) {
            if (k.isDirectory()) collectKotlinFiles(k, out, depth + 1);
            else if (k.getName().endsWith(".kt")) out.add(k);
        }
    }

    @Nullable
    public static File resolveResDir(@NonNull File projectDir) {
        File appRes = new File(projectDir, "app/src/main/res");
        if (appRes.isDirectory()) return appRes;
        File rootRes = new File(projectDir, "src/main/res");
        return rootRes.isDirectory() ? rootRes : null;
    }

    @Nullable
    public static File resolveAssetsDir(@NonNull File projectDir) {
        File appAssets = new File(projectDir, "app/src/main/assets");
        if (appAssets.isDirectory()) return appAssets;
        File rootAssets = new File(projectDir, "src/main/assets");
        return rootAssets.isDirectory() ? rootAssets : null;
    }

    @NonNull
    public static JSONObject parseManifestAndPackage(@NonNull File projectDir,
                                                     @NonNull String fallbackPkg,
                                                     @NonNull String fallbackLabel,
                                                     @NonNull Map<String, String> strings) {
        JSONObject out = new JSONObject();
        String pkg = fallbackPkg;
        String appLabel = fallbackLabel;
        String launcherActivity = "";
        JSONArray activities = new JSONArray();
        JSONArray permissions = new JSONArray();

        try {
            // Prefer applicationId from app/build.gradle(.kts) since AGP 8+ sets package there
            for (String gradleRel : new String[]{"app/build.gradle", "app/build.gradle.kts", "build.gradle", "build.gradle.kts"}) {
                File gf = new File(projectDir, gradleRel);
                if (!gf.isFile()) continue;
                String txt = BuildRequirementDetector.readFileQuietly(gf);
                Matcher mApp = PAT_APP_ID.matcher(txt);
                if (mApp.find()) {
                    pkg = mApp.group(1).trim();
                    break;
                }
                Matcher mNs = PAT_NAMESPACE.matcher(txt);
                if (mNs.find() && (pkg.isEmpty() || pkg.startsWith("com.imported."))) {
                    pkg = mNs.group(1).trim();
                }
            }

            File mf = new File(projectDir, "app/src/main/AndroidManifest.xml");
            if (!mf.isFile()) mf = new File(projectDir, "src/main/AndroidManifest.xml");
            if (mf.isFile()) {
                Document doc = parseXmlSafe(mf);
                if (doc != null) {
                    Element rootEl = doc.getDocumentElement();
                    String mfPkg = rootEl.getAttribute("package");
                    if (mfPkg != null && !mfPkg.trim().isEmpty() && (pkg.isEmpty() || pkg.startsWith("com.imported."))) {
                        pkg = mfPkg.trim();
                    }

                    NodeList permNodes = rootEl.getElementsByTagName("uses-permission");
                    for (int i = 0; i < permNodes.getLength(); i++) {
                        Element pe = (Element) permNodes.item(i);
                        String pName = getAndroidAttr(pe, "name");
                        if (!pName.isEmpty()) permissions.put(pName);
                    }

                    NodeList appNodes = rootEl.getElementsByTagName("application");
                    if (appNodes.getLength() > 0) {
                        Element appEl = (Element) appNodes.item(0);
                        String rawLabel = getAndroidAttr(appEl, "label");
                        if (!rawLabel.isEmpty()) {
                            appLabel = resolveResourceValue(rawLabel, strings, Collections.emptyMap(), Collections.emptyMap());
                        }
                    }

                    NodeList actNodes = rootEl.getElementsByTagName("activity");
                    for (int i = 0; i < actNodes.getLength(); i++) {
                        Element ae = (Element) actNodes.item(i);
                        String aName = getAndroidAttr(ae, "name");
                        if (aName.isEmpty()) continue;
                        boolean isLauncher = false;
                        NodeList cats = ae.getElementsByTagName("category");
                        for (int c = 0; c < cats.getLength(); c++) {
                            if ("android.intent.category.LAUNCHER".equals(getAndroidAttr((Element) cats.item(c), "name"))) {
                                isLauncher = true;
                                break;
                            }
                        }
                        if (isLauncher && launcherActivity.isEmpty()) launcherActivity = aName;
                        activities.put(new JSONObject()
                            .put("name", aName)
                            .put("launcher", isLauncher)
                            .put("label", resolveResourceValue(getAndroidAttr(ae, "label"), strings, Collections.emptyMap(), Collections.emptyMap())));
                    }
                }
            }

            if (strings.containsKey("app_name") && (appLabel.isEmpty() || appLabel.startsWith("@string/"))) {
                appLabel = strings.get("app_name");
            }

            out.put("package_name", pkg);
            out.put("app_label", appLabel);
            out.put("launcher_activity", launcherActivity);
            out.put("activities", activities);
            out.put("permissions", permissions);
        } catch (Exception ignored) {
        }
        return out;
    }

    public static void parseValuesResources(@NonNull File valuesDir,
                                            @NonNull Map<String, String> strings,
                                            @NonNull Map<String, String> colors,
                                            @NonNull Map<String, String> dimens) {
        if (!valuesDir.isDirectory()) return;
        File[] files = valuesDir.listFiles((d, n) -> n.toLowerCase(Locale.US).endsWith(".xml"));
        if (files == null) return;
        for (File f : files) {
            Document doc = parseXmlSafe(f);
            if (doc == null || doc.getDocumentElement() == null) continue;
            NodeList kids = doc.getDocumentElement().getChildNodes();
            for (int i = 0; i < kids.getLength(); i++) {
                Node n = kids.item(i);
                if (n.getNodeType() != Node.ELEMENT_NODE) continue;
                Element el = (Element) n;
                String tag = el.getTagName();
                String name = el.getAttribute("name");
                String val = el.getTextContent() != null ? el.getTextContent().trim() : "";
                if (name == null || name.isEmpty()) continue;
                if ("string".equals(tag)) strings.put(name, val);
                else if ("color".equals(tag)) colors.put(name, val);
                else if ("dimen".equals(tag)) dimens.put(name, val);
            }
        }
    }

    @NonNull
    public static JSONObject parseLayoutXmlToJson(@NonNull File xmlFile,
                                                  @NonNull Map<String, String> strings,
                                                  @NonNull Map<String, String> colors,
                                                  @NonNull Map<String, String> dimens) {
        Document doc = parseXmlSafe(xmlFile);
        if (doc == null || doc.getDocumentElement() == null) {
            JSONObject fallback = new JSONObject();
            try {
                fallback.put("tag", "TextView")
                    .put("resolved_text", "Could not parse XML layout: " + xmlFile.getName())
                    .put("attrs", new JSONObject())
                    .put("children", new JSONArray());
            } catch (Exception ignored) {}
            return fallback;
        }
        return elementToJsonNode(doc.getDocumentElement(), strings, colors, dimens, 0);
    }

    @NonNull
    private static JSONObject elementToJsonNode(@NonNull Element el,
                                                @NonNull Map<String, String> strings,
                                                @NonNull Map<String, String> colors,
                                                @NonNull Map<String, String> dimens,
                                                int depth) {
        JSONObject node = new JSONObject();
        try {
            String fullTag = el.getTagName();
            String shortTag = fullTag.contains(".") ? fullTag.substring(fullTag.lastIndexOf('.') + 1) : fullTag;
            node.put("tag", shortTag);
            node.put("full_tag", fullTag);

            JSONObject attrs = new JSONObject();
            NamedNodeMap map = el.getAttributes();
            String rawId = "";
            String rawText = "";
            String rawHint = "";
            String rawTitle = "";
            String rawBg = "";
            String rawTextColor = "";

            for (int i = 0; i < map.getLength(); i++) {
                Node attr = map.item(i);
                String name = attr.getNodeName();
                if (name.startsWith("xmlns")) continue;
                String local = name.contains(":") ? name.substring(name.indexOf(':') + 1) : name;
                String rawVal = attr.getNodeValue() != null ? attr.getNodeValue().trim() : "";
                String resolved = resolveResourceValue(rawVal, strings, colors, dimens);
                attrs.put(local, resolved);
                if ("id".equals(local)) rawId = rawVal.replaceFirst("^@\\+?id/", "");
                else if ("text".equals(local)) rawText = resolved;
                else if ("hint".equals(local)) rawHint = resolved;
                else if ("title".equals(local)) rawTitle = resolved;
                else if ("background".equals(local) || "cardBackgroundColor".equals(local)) rawBg = resolved;
                else if ("textColor".equals(local)) rawTextColor = resolved;
            }

            node.put("id", rawId);
            node.put("attrs", attrs);
            node.put("resolved_text", !rawText.isEmpty() ? rawText : rawTitle);
            node.put("resolved_hint", rawHint);
            node.put("resolved_bg", rawBg);
            node.put("resolved_text_color", rawTextColor);

            JSONArray children = new JSONArray();
            if (depth < 14) {
                NodeList nl = el.getChildNodes();
                for (int i = 0; i < nl.getLength(); i++) {
                    Node child = nl.item(i);
                    if (child.getNodeType() == Node.ELEMENT_NODE) {
                        children.put(elementToJsonNode((Element) child, strings, colors, dimens, depth + 1));
                    }
                }
            }
            node.put("children", children);
        } catch (Exception ignored) {
        }
        return node;
    }

    @NonNull
    public static String resolveResourceValue(@NonNull String raw,
                                              @NonNull Map<String, String> strings,
                                              @NonNull Map<String, String> colors,
                                              @NonNull Map<String, String> dimens) {
        if (raw.startsWith("@string/")) {
            String key = raw.substring("@string/".length());
            return strings.containsKey(key) ? strings.get(key) : raw;
        }
        if (raw.startsWith("@color/")) {
            String key = raw.substring("@color/".length());
            return colors.containsKey(key) ? colors.get(key) : raw;
        }
        if (raw.startsWith("@dimen/")) {
            String key = raw.substring("@dimen/".length());
            return dimens.containsKey(key) ? dimens.get(key) : raw;
        }
        if ("@android:color/white".equals(raw)) return "#FFFFFF";
        if ("@android:color/black".equals(raw)) return "#000000";
        if ("@android:color/transparent".equals(raw)) return "transparent";
        return raw;
    }

    @NonNull
    private static String getAndroidAttr(@NonNull Element el, @NonNull String localName) {
        String v = el.getAttribute("android:" + localName);
        if (v != null && !v.isEmpty()) return v.trim();
        v = el.getAttribute(localName);
        return v != null ? v.trim() : "";
    }

    @Nullable
    private static Document parseXmlSafe(@NonNull File xmlFile) {
        try {
            DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
            dbf.setNamespaceAware(false);
            dbf.setExpandEntityReferences(false);
            DocumentBuilder db = dbf.newDocumentBuilder();
            return db.parse(xmlFile);
        } catch (Exception e) {
            return null;
        }
    }

    private static void collectHtmlAssets(@NonNull File dir, @NonNull List<File> out, int depth) {
        if (depth > 5 || !dir.isDirectory() || out.size() >= 30) return;
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File k : kids) {
            String name = k.getName();
            if (k.isDirectory()) {
                // Exclude Hybrid APK Studio's own UI bundle to prevent recursive iframe + SSE exhaustion
                if ("apk_builder_studio".equalsIgnoreCase(name)) continue;
                collectHtmlAssets(k, out, depth + 1);
            } else if (name.toLowerCase(Locale.US).endsWith(".html")) {
                out.add(k);
            }
        }
    }

    private static final int MAX_MTIME_SCAN_ENTRIES = 1500;

    private static long findLatestSourceTimestamp(@NonNull File projectDir) {
        long latest = 0L;
        int[] visited = new int[]{0};
        for (String sub : new String[]{"app/src", "app/build.gradle", "app/build.gradle.kts", "build.gradle", "src"}) {
            if (visited[0] >= MAX_MTIME_SCAN_ENTRIES) break;
            File target = new File(projectDir, sub);
            if (target.isFile()) {
                latest = Math.max(latest, target.lastModified());
                visited[0]++;
            } else if (target.isDirectory()) {
                latest = Math.max(latest, scanMaxMtime(target, 0, visited));
            }
        }
        return latest;
    }

    private static long scanMaxMtime(@NonNull File dir, int depth, @NonNull int[] visited) {
        if (depth > 8 || !dir.isDirectory() || visited[0] >= MAX_MTIME_SCAN_ENTRIES) return 0L;
        long max = 0L;
        File[] kids = dir.listFiles();
        if (kids == null) return 0L;
        for (File k : kids) {
            if (visited[0]++ >= MAX_MTIME_SCAN_ENTRIES) break;
            String n = k.getName();
            if (k.isDirectory()) {
                if (".git".equals(n) || "build".equals(n) || ".gradle".equals(n) || ".cxx".equals(n)
                        || "node_modules".equals(n) || ".apkbuilder".equals(n)) continue;
                max = Math.max(max, scanMaxMtime(k, depth + 1, visited));
            } else {
                max = Math.max(max, k.lastModified());
            }
        }
        return max;
    }

    private static boolean isFileInside(@NonNull File root, @NonNull File target) {
        try {
            if (!target.isFile()) return false;
            String rc = root.getCanonicalPath() + File.separator;
            String tc = target.getCanonicalPath();
            return tc.startsWith(rc);
        } catch (Exception e) {
            return false;
        }
    }

    @Nullable
    private static File findAdbBinary() {
        for (File f : new File[]{
            new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "bin/adb"),
            new File(TermuxConstants.TERMUX_HOME_DIR_PATH, "build-cache/android-sdk/platform-tools/adb")
        }) {
            if (f.isFile() && f.canExecute()) return f;
        }
        return null;
    }

    private static boolean hasOnlineAdbDevice(@NonNull String devicesOutput) {
        for (String line : devicesOutput.split("\\r?\\n")) {
            String t = line.trim();
            if (t.isEmpty() || t.startsWith("List of devices")) continue;
            if (t.endsWith("\tdevice") || t.contains(" device")) return true;
        }
        return false;
    }

    @NonNull
    private static String filterLinesForPackage(@NonNull String rawLog, @NonNull String pkg, int maxLines) {
        String[] lines = rawLog.split("\\r?\\n");
        String shortPkg = pkg.contains(".") ? pkg.substring(pkg.lastIndexOf('.') + 1) : pkg;
        List<String> matched = new ArrayList<>();
        for (String l : lines) {
            if (l.contains(pkg) || (!shortPkg.isEmpty() && shortPkg.length() >= 4 && l.contains(shortPkg))
                    || l.contains("AndroidRuntime") || l.contains("FATAL EXCEPTION")) {
                matched.add(l);
            }
        }
        int start = Math.max(0, matched.size() - maxLines);
        StringBuilder sb = new StringBuilder();
        for (int i = start; i < matched.size(); i++) sb.append(matched.get(i)).append('\n');
        return sb.toString();
    }

    @NonNull
    private static String runQuickCmd(@NonNull List<String> cmd, int timeoutSec) {
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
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
                        if (baos.size() < 256 * 1024) baos.write(buf, 0, n);
                    }
                } catch (Exception ignored) {
                }
            });
            t.start();
            boolean done = p.waitFor(timeoutSec, TimeUnit.SECONDS);
            if (!done) p.destroyForcibly();
            t.join(1500L);
            return new String(baos.toByteArray(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }
}
