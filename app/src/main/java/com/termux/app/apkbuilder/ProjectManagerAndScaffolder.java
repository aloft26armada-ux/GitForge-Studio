package com.termux.app.apkbuilder;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.termux.TermuxConstants;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import java.util.Set;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Project Management, Template Scaffolding, Visual Builder -> Android XML/Code Sync,
 * and Advanced IDE File Operations (Explorer, Search/Replace, ZIP/Git Import/Export).
 */
public final class ProjectManagerAndScaffolder {

    private static final Set<String> SKIP_DIRS = new HashSet<>(Arrays.asList(
        ".git", ".gradle", "build", ".idea", "node_modules", "__pycache__"
    ));

    private static final Set<String> SECRET_EXTENSIONS = new HashSet<>(Arrays.asList(
        ".jks", ".keystore", ".p12", ".pfx", ".bks"
    ));

    private static final Set<String> PUBLIC_DEBUG_KEYSTORE_NAMES = new HashSet<>(Arrays.asList(
        "testkey_untrusted.jks",
        "testkey_untrusted.keystore",
        "debug.keystore",
        "debug.jks",
        "android_debug.keystore",
        "androiddebug.keystore",
        "testkey.jks",
        "testkey.keystore",
        "test.jks",
        "test.keystore"
    ));

    private final ApkBuilderDatabaseHelper mDb;
    private final File mProjectsRoot;

    public ProjectManagerAndScaffolder(@NonNull Context context) {
        this(ApkBuilderDatabaseHelper.getInstance(context),
            new File(TermuxConstants.TERMUX_HOME_DIR_PATH, "apkbuilder-projects"));
    }

    public ProjectManagerAndScaffolder(@NonNull ApkBuilderDatabaseHelper db, @NonNull File projectsRoot) {
        this.mDb = db;
        this.mProjectsRoot = projectsRoot;
        if (!mProjectsRoot.exists()) {
            //noinspection ResultOfMethodCallIgnored
            mProjectsRoot.mkdirs();
        }
    }

    @NonNull
    public File getProjectsRoot() {
        return mProjectsRoot;
    }

    @NonNull
    public JSONArray getTemplatesCatalog() {
        JSONArray arr = new JSONArray();
        try {
            arr.put(makeTemplate("agp9_compose_m3", "AGP 9.0 Compose + Material 3", "jetpack_compose", "kotlin", "compose",
                "Modern AGP 9.0 + Gradle 9.0 app with built-in Kotlin, lazy androidComponents API, Compose BOM & edge-to-edge Material 3.", "9.0.0", "9.0.0", 36));
            arr.put(makeTemplate("agp9_kotlin_xml", "AGP 9.0 Kotlin XML (Built-In Kotlin)", "native_android", "kotlin", "xml",
                "AGP 9.0 + Gradle 9.0 built-in Kotlin template with ViewBinding, configuration-cache safety, and Visual Builder XML sync.", "9.0.0", "9.0.0", 36));
            arr.put(makeTemplate("kotlin_xml", "Kotlin Material App (XML)", "native_android", "kotlin", "xml",
                "Standard Android Kotlin app with Material 3 components and full Visual Builder sync."));
            arr.put(makeTemplate("kotlin_compose", "Jetpack Compose Modern App", "jetpack_compose", "kotlin", "compose",
                "Declarative Jetpack Compose UI with Material 3 dark/light theme and navigation."));
            arr.put(makeTemplate("java_native", "Java Native Android App", "native_android", "java", "xml",
                "Classic Java 17 Android app compatible with Visual Builder XML layouts and fast compilation."));
            arr.put(makeTemplate("material_dashboard", "Mobile Dashboard & Analytics", "native_android", "kotlin", "xml",
                "Multi-card KPI dashboard with bottom navigation, tabs, switches, and progress widgets."));
            arr.put(makeTemplate("webview_hybrid", "WebView Hybrid App", "native_android", "kotlin", "xml",
                "Native Android container wrapping an embedded HTML5/JS WebView with toolbar and progress bar."));
            arr.put(makeTemplate("utility_tool", "Utility & Form App", "native_android", "kotlin", "xml",
                "Input forms, validation cards, lists, and action buttons wired to real Android activities."));
        } catch (Exception ignored) {
        }
        return arr;
    }

    @NonNull
    private static JSONObject makeTemplate(String id, String title, String framework, String language, String ui, String desc) throws Exception {
        return makeTemplate(id, title, framework, language, ui, desc, "8.6.1", "8.7", 35);
    }

    @NonNull
    private static JSONObject makeTemplate(String id, String title, String framework, String language, String ui,
                                           String desc, String agpVersion, String gradleVersion, int compileSdk) throws Exception {
        JSONObject o = new JSONObject();
        o.put("id", id);
        o.put("title", title);
        o.put("framework", framework);
        o.put("language", language);
        o.put("ui_framework", ui);
        o.put("description", desc);
        o.put("agp_version", agpVersion);
        o.put("gradle_version", gradleVersion);
        o.put("compile_sdk", compileSdk);
        return o;
    }

    @NonNull
    public JSONObject createProject(@NonNull String ownerId, @NonNull String name,
                                    @Nullable String packageName, @Nullable String language,
                                    @Nullable String uiFramework, @Nullable String templateId,
                                    @Nullable JSONObject configOverrides) throws Exception {
        String cleanName = name.trim().isEmpty() ? "MyAndroidApp" : name.trim();
        String slug = cleanName.toLowerCase(Locale.US).replaceAll("[^a-z0-9]+", "_").replaceAll("^_+|_+$", "");
        if (slug.isEmpty()) slug = "app";
        String pkg = (packageName != null && !packageName.trim().isEmpty())
            ? packageName.trim() : ("com.builder." + slug);
        String lang = (language != null && !language.trim().isEmpty()) ? language.trim().toLowerCase(Locale.US) : "kotlin";
        String ui = (uiFramework != null && !uiFramework.trim().isEmpty()) ? uiFramework.trim().toLowerCase(Locale.US) : "xml";
        String tpl = (templateId != null && !templateId.trim().isEmpty()) ? templateId.trim() : ("compose".equals(ui) ? "kotlin_compose" : "kotlin_xml");
        boolean isAgp9Template = tpl.startsWith("agp9_")
            || (configOverrides != null && configOverrides.optString("agp_version", "").startsWith("9."));
        String framework = "compose".equals(ui) || "kotlin_compose".equals(tpl) || "agp9_compose_m3".equals(tpl)
            ? "jetpack_compose" : "native_android";

        String projectId = "proj_" + UUID.randomUUID().toString().substring(0, 10);
        File projectDir = new File(mProjectsRoot, projectId + "_" + slug);
        if (!projectDir.exists() && !projectDir.mkdirs()) {
            throw new IOException("Could not create project directory: " + projectDir.getAbsolutePath());
        }

        String defaultGradle = isAgp9Template ? "9.0.0" : "8.7";
        String defaultAgp = isAgp9Template ? "9.0.0" : "8.6.1";
        int defaultSdk = isAgp9Template ? 36 : 35;

        String gradleVer = configOverrides != null && !configOverrides.optString("gradle_version", "").trim().isEmpty()
            ? configOverrides.optString("gradle_version", defaultGradle).trim() : defaultGradle;
        String agpVer = configOverrides != null && !configOverrides.optString("agp_version", "").trim().isEmpty()
            ? configOverrides.optString("agp_version", defaultAgp).trim() : defaultAgp;
        int compileSdk = configOverrides != null ? configOverrides.optInt("compile_sdk", defaultSdk) : defaultSdk;
        int targetSdk = configOverrides != null ? configOverrides.optInt("target_sdk", defaultSdk) : defaultSdk;
        int minSdk = configOverrides != null ? configOverrides.optInt("min_sdk", 24) : 24;
        String buildTools = configOverrides != null ? configOverrides.optString("build_tools", compileSdk + ".0.0") : (compileSdk + ".0.0");
        String javaVer = configOverrides != null ? configOverrides.optString("java_version", "17") : "17";

        JSONObject config = new JSONObject();
        config.put("ui_framework", ui);
        config.put("template_id", tpl);
        config.put("gradle_version", gradleVer);
        config.put("agp_version", agpVer);
        config.put("compile_sdk", compileSdk);
        config.put("target_sdk", targetSdk);
        config.put("min_sdk", minSdk);
        config.put("build_tools", buildTools);
        config.put("java_version", javaVer);
        config.put("version_name", "1.0.0");
        config.put("version_code", 1);

        scaffoldAndroidProjectFiles(projectDir, cleanName, pkg, lang, ui, tpl, config);

        long now = System.currentTimeMillis();
        JSONObject record = new JSONObject();
        record.put("id", projectId);
        record.put("owner_id", ownerId);
        record.put("name", cleanName);
        record.put("package_name", pkg);
        record.put("framework", framework);
        record.put("language", lang);
        record.put("source_location", projectDir.getAbsolutePath());
        record.put("configuration", config);
        record.put("created_at", now);
        record.put("updated_at", now);
        mDb.upsertProject(record);
        return record;
    }

    public void updateProjectConfiguration(@NonNull String ownerId, @NonNull String projectId,
                                           @Nullable String newName, @Nullable String newPkg,
                                           @Nullable JSONObject configUpdates) throws Exception {
        JSONObject proj = mDb.getProject(projectId, ownerId);
        if (proj == null) throw new IOException("Project not found");
        if (newName != null && !newName.trim().isEmpty()) proj.put("name", newName.trim());
        if (newPkg != null && !newPkg.trim().isEmpty()) proj.put("package_name", newPkg.trim());
        JSONObject cfg = proj.optJSONObject("configuration");
        if (cfg == null) cfg = new JSONObject();
        if (configUpdates != null) {
            java.util.Iterator<String> it = configUpdates.keys();
            while (it.hasNext()) {
                String k = it.next();
                cfg.put(k, configUpdates.get(k));
            }
        }
        proj.put("configuration", cfg);
        proj.put("updated_at", System.currentTimeMillis());
        mDb.upsertProject(proj);

        // Reflect Gradle wrapper / SDK changes back into project files so requirement detection reads live values
        File dir = new File(proj.optString("source_location"));
        if (dir.isDirectory() && configUpdates != null) {
            if (configUpdates.has("gradle_version")) {
                String gv = cfg.optString("gradle_version", "8.7");
                writeText(new File(dir, "gradle/wrapper/gradle-wrapper.properties"),
                    "distributionBase=GRADLE_USER_HOME\n" +
                    "distributionPath=wrapper/dists\n" +
                    "distributionUrl=https\\://services.gradle.org/distributions/gradle-" + gv + "-bin.zip\n" +
                    "zipStoreBase=GRADLE_USER_HOME\n" +
                    "zipStorePath=wrapper/dists\n");
            }
            if (configUpdates.has("compile_sdk") || configUpdates.has("target_sdk") || configUpdates.has("min_sdk")
                    || configUpdates.has("build_tools") || configUpdates.has("java_version")) {
                writeText(new File(dir, "gradle.properties"),
                    "org.gradle.jvmargs=-Xmx2048m -XX:MaxMetaspaceSize=768m -Dfile.encoding=UTF-8\n" +
                    "org.gradle.parallel=true\n" +
                    "org.gradle.caching=true\n" +
                    "org.gradle.vfs.watch=true\n" +
                    "kotlin.incremental=true\n" +
                    "kotlin.caching.enabled=true\n" +
                    "android.useAndroidX=true\n" +
                    "android.nonTransitiveRClass=true\n" +
                    "android.nonFinalResIds=true\n" +
                    "compileSdkVersion=" + cfg.optInt("compile_sdk", 35) + "\n" +
                    "targetSdkVersion=" + cfg.optInt("target_sdk", 35) + "\n" +
                    "minSdkVersion=" + cfg.optInt("min_sdk", 24) + "\n" +
                    "buildToolsVersion=" + cfg.optString("build_tools", "35.0.0") + "\n");
            }
        }
    }

    private void scaffoldAndroidProjectFiles(@NonNull File dir, @NonNull String appName, @NonNull String pkg,
                                             @NonNull String lang, @NonNull String ui, @NonNull String templateId,
                                             @NonNull JSONObject cfg) throws Exception {
        String gradleVer = cfg.optString("gradle_version", "8.7");
        String agpVer = cfg.optString("agp_version", "8.6.1");
        int compileSdk = cfg.optInt("compile_sdk", 35);
        int targetSdk = cfg.optInt("target_sdk", 35);
        int minSdk = cfg.optInt("min_sdk", 24);
        String buildTools = cfg.optString("build_tools", compileSdk + ".0.0");
        String javaVer = cfg.optString("java_version", "17");
        boolean isKotlin = "kotlin".equalsIgnoreCase(lang);
        boolean isCompose = "compose".equalsIgnoreCase(ui)
            || "kotlin_compose".equalsIgnoreCase(templateId)
            || "agp9_compose_m3".equalsIgnoreCase(templateId);
        boolean isAgp9 = agpVer.startsWith("9.") || templateId.startsWith("agp9_");

        writeText(new File(dir, "settings.gradle"),
            "pluginManagement {\n" +
            "    repositories {\n" +
            "        google {\n" +
            "            content {\n" +
            "                includeGroupByRegex(\"com\\\\.android.*\")\n" +
            "                includeGroupByRegex(\"com\\\\.google.*\")\n" +
            "                includeGroupByRegex(\"androidx.*\")\n" +
            "            }\n" +
            "        }\n" +
            "        mavenCentral()\n" +
            "        gradlePluginPortal()\n" +
            "    }\n" +
            "}\n" +
            "dependencyResolutionManagement {\n" +
            "    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)\n" +
            "    repositories {\n" +
            "        google {\n" +
            "            content {\n" +
            "                includeGroupByRegex(\"com\\\\.android.*\")\n" +
            "                includeGroupByRegex(\"com\\\\.google.*\")\n" +
            "                includeGroupByRegex(\"androidx.*\")\n" +
            "            }\n" +
            "        }\n" +
            "        mavenCentral()\n" +
            "    }\n" +
            "}\n" +
            "rootProject.name = \"" + escapeGroovy(appName) + "\"\n" +
            "include ':app'\n");

        writeText(new File(dir, "gradle.properties"),
            "org.gradle.jvmargs=-Xmx2048m -XX:MaxMetaspaceSize=768m -Dfile.encoding=UTF-8\n" +
            "org.gradle.parallel=true\n" +
            "org.gradle.caching=true\n" +
            "org.gradle.vfs.watch=true\n" +
            "org.gradle.configuration-cache=true\n" +
            "kotlin.incremental=true\n" +
            "kotlin.caching.enabled=true\n" +
            "android.useAndroidX=true\n" +
            "android.nonTransitiveRClass=true\n" +
            "android.nonFinalResIds=true\n" +
            (isAgp9 ? "android.builtInKotlin=true\n" : ""));

        writeText(new File(dir, "gradle/wrapper/gradle-wrapper.properties"),
            "distributionBase=GRADLE_USER_HOME\n" +
            "distributionPath=wrapper/dists\n" +
            "distributionUrl=https\\://services.gradle.org/distributions/gradle-" + gradleVer + "-bin.zip\n" +
            "zipStoreBase=GRADLE_USER_HOME\n" +
            "zipStorePath=wrapper/dists\n");

        StringBuilder rootGradle = new StringBuilder();
        rootGradle.append("plugins {\n");
        rootGradle.append("    id 'com.android.application' version '").append(agpVer).append("' apply false\n");
        if (isKotlin && !isAgp9) {
            rootGradle.append("    id 'org.jetbrains.kotlin.android' version '2.0.21' apply false\n");
        }
        if (isCompose && isAgp9) {
            rootGradle.append("    id 'org.jetbrains.kotlin.plugin.compose' version '2.1.20' apply false\n");
        }
        rootGradle.append("}\n");
        writeText(new File(dir, "build.gradle"), rootGradle.toString());

        StringBuilder appGradle = new StringBuilder();
        appGradle.append("plugins {\n    id 'com.android.application'\n");
        if (isKotlin && !isAgp9) {
            appGradle.append("    id 'org.jetbrains.kotlin.android'\n");
        }
        if (isCompose && isAgp9) {
            appGradle.append("    id 'org.jetbrains.kotlin.plugin.compose'\n");
        }
        appGradle.append("}\n\nandroid {\n");
        appGradle.append("    namespace '").append(pkg).append("'\n");
        appGradle.append("    compileSdk ").append(compileSdk).append("\n");
        appGradle.append("    buildToolsVersion '").append(buildTools).append("'\n\n");
        appGradle.append("    defaultConfig {\n");
        appGradle.append("        applicationId '").append(pkg).append("'\n");
        appGradle.append("        minSdk ").append(minSdk).append("\n");
        appGradle.append("        targetSdk ").append(targetSdk).append("\n");
        appGradle.append("        versionCode ").append(cfg.optInt("version_code", 1)).append("\n");
        appGradle.append("        versionName '").append(cfg.optString("version_name", "1.0.0")).append("'\n");
        appGradle.append("    }\n\n    buildTypes {\n        release {\n            minifyEnabled false\n");
        appGradle.append("            proguardFiles getDefaultProguardFile('proguard-android-optimize.txt'), 'proguard-rules.pro'\n");
        appGradle.append("        }\n    }\n\n    compileOptions {\n");
        appGradle.append("        sourceCompatibility JavaVersion.VERSION_").append(javaVer).append("\n");
        appGradle.append("        targetCompatibility JavaVersion.VERSION_").append(javaVer).append("\n");
        appGradle.append("    }\n");
        if (isKotlin && !isAgp9) {
            appGradle.append("    kotlinOptions {\n        jvmTarget = '").append(javaVer).append("'\n    }\n");
        }
        if (isCompose || isAgp9) {
            appGradle.append("    buildFeatures {\n");
            if (isCompose) appGradle.append("        compose true\n");
            if (isAgp9 && !isCompose) appGradle.append("        viewBinding true\n");
            appGradle.append("    }\n");
        }
        appGradle.append("}\n");
        if (isAgp9) {
            appGradle.append("\n// Lazy AGP 9.0 Variant API (Configuration-Cache & Project-Isolation safe)\n");
            appGradle.append("androidComponents {\n");
            appGradle.append("    onVariants(selector().all()) { variant ->\n");
            appGradle.append("        // Configure per-variant outputs lazily here without reading project.ext at execution time\n");
            appGradle.append("    }\n");
            appGradle.append("}\n");
        }
        appGradle.append("\ndependencies {\n");
        appGradle.append("    implementation 'androidx.core:core-ktx:1.15.0'\n");
        appGradle.append("    implementation 'androidx.appcompat:appcompat:1.7.0'\n");
        appGradle.append("    implementation 'com.google.android.material:material:1.12.0'\n");
        if (isCompose) {
            appGradle.append("    implementation platform('androidx.compose:compose-bom:2025.05.00')\n");
            appGradle.append("    implementation 'androidx.activity:activity-compose:1.10.1'\n");
            appGradle.append("    implementation 'androidx.compose.ui:ui'\n");
            appGradle.append("    implementation 'androidx.compose.ui:ui-tooling-preview'\n");
            appGradle.append("    implementation 'androidx.compose.material3:material3'\n");
        }
        appGradle.append("}\n");
        writeText(new File(dir, "app/build.gradle"), appGradle.toString());
        writeText(new File(dir, "app/proguard-rules.pro"), "# ProGuard rules for " + appName + "\n");

        writeText(new File(dir, "app/src/main/AndroidManifest.xml"),
            "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n" +
            "<manifest xmlns:android=\"http://schemas.android.com/apk/res/android\">\n" +
            ("webview_hybrid".equals(templateId) ? "    <uses-permission android:name=\"android.permission.INTERNET\" />\n" : "") +
            "    <application\n" +
            "        android:allowBackup=\"true\"\n" +
            "        android:label=\"@string/app_name\"\n" +
            "        android:theme=\"@style/Theme.Material3.DayNight.NoActionBar\">\n" +
            "        <activity\n" +
            "            android:name=\".MainActivity\"\n" +
            "            android:exported=\"true\">\n" +
            "            <intent-filter>\n" +
            "                <action android:name=\"android.intent.action.MAIN\" />\n" +
            "                <category android:name=\"android.intent.category.LAUNCHER\" />\n" +
            "            </intent-filter>\n" +
            "        </activity>\n" +
            "    </application>\n" +
            "</manifest>\n");

        writeText(new File(dir, "app/src/main/res/values/strings.xml"),
            "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n" +
            "<resources>\n    <string name=\"app_name\">" + escapeXml(appName) + "</string>\n</resources>\n");

        JSONObject visualSchema = createDefaultVisualSchema(appName, templateId);
        saveVisualSchemaAndGenerate(dir, pkg, lang, visualSchema, true);
        if (isCompose && isKotlin) {
            String pkgPath = pkg.replace('.', '/');
            File mainKt = new File(dir, "app/src/main/java/" + pkgPath + "/MainActivity.kt");
            writeText(mainKt, buildComposeMainActivityKt(pkg, appName));
        }
    }

    @NonNull
    private static String buildComposeMainActivityKt(@NonNull String pkg, @NonNull String appName) {
        String safeTitle = appName.replace("\"", "\\\"");
        return "package " + pkg + "\n\n"
            + "import android.os.Bundle\n"
            + "import androidx.activity.ComponentActivity\n"
            + "import androidx.activity.compose.setContent\n"
            + "import androidx.activity.enableEdgeToEdge\n"
            + "import androidx.compose.foundation.layout.Arrangement\n"
            + "import androidx.compose.foundation.layout.Column\n"
            + "import androidx.compose.foundation.layout.fillMaxSize\n"
            + "import androidx.compose.foundation.layout.fillMaxWidth\n"
            + "import androidx.compose.foundation.layout.padding\n"
            + "import androidx.compose.material3.Button\n"
            + "import androidx.compose.material3.Card\n"
            + "import androidx.compose.material3.ExperimentalMaterial3Api\n"
            + "import androidx.compose.material3.MaterialTheme\n"
            + "import androidx.compose.material3.Scaffold\n"
            + "import androidx.compose.material3.Text\n"
            + "import androidx.compose.material3.TopAppBar\n"
            + "import androidx.compose.runtime.Composable\n"
            + "import androidx.compose.runtime.getValue\n"
            + "import androidx.compose.runtime.mutableIntStateOf\n"
            + "import androidx.compose.runtime.saveable.rememberSaveable\n"
            + "import androidx.compose.runtime.setValue\n"
            + "import androidx.compose.ui.Modifier\n"
            + "import androidx.compose.ui.unit.dp\n\n"
            + "class MainActivity : ComponentActivity() {\n"
            + "    override fun onCreate(savedInstanceState: Bundle?) {\n"
            + "        super.onCreate(savedInstanceState)\n"
            + "        enableEdgeToEdge()\n"
            + "        setContent {\n"
            + "            MaterialTheme {\n"
            + "                MainScreen(title = \"" + safeTitle + "\")\n"
            + "            }\n"
            + "        }\n"
            + "    }\n"
            + "}\n\n"
            + "@OptIn(ExperimentalMaterial3Api::class)\n"
            + "@Composable\n"
            + "fun MainScreen(title: String) {\n"
            + "    var count by rememberSaveable { mutableIntStateOf(0) }\n"
            + "    Scaffold(\n"
            + "        topBar = { TopAppBar(title = { Text(title) }) }\n"
            + "    ) { innerPadding ->\n"
            + "        Column(\n"
            + "            modifier = Modifier\n"
            + "                .fillMaxSize()\n"
            + "                .padding(innerPadding)\n"
            + "                .padding(16.dp),\n"
            + "            verticalArrangement = Arrangement.spacedBy(12.dp)\n"
            + "        ) {\n"
            + "            Card(modifier = Modifier.fillMaxWidth()) {\n"
            + "                Column(\n"
            + "                    modifier = Modifier.padding(16.dp),\n"
            + "                    verticalArrangement = Arrangement.spacedBy(8.dp)\n"
            + "                ) {\n"
            + "                    Text(text = title, style = MaterialTheme.typography.headlineSmall)\n"
            + "                    Text(\n"
            + "                        text = \"Built with GitForge Studio · AGP 9.0 + Material 3 Compose\",\n"
            + "                        style = MaterialTheme.typography.bodyMedium\n"
            + "                    )\n"
            + "                    Text(\n"
            + "                        text = \"Tap count: $count\",\n"
            + "                        style = MaterialTheme.typography.titleMedium\n"
            + "                    )\n"
            + "                }\n"
            + "            }\n"
            + "            Button(\n"
            + "                onClick = { count++ },\n"
            + "                modifier = Modifier.fillMaxWidth()\n"
            + "            ) {\n"
            + "                Text(\"Increment Counter\")\n"
            + "            }\n"
            + "        }\n"
            + "    }\n"
            + "}\n";
    }

    @NonNull
    public JSONObject loadVisualSchema(@NonNull File projectDir, @NonNull String appName) {
        File f = new File(projectDir, ".apkbuilder/screens.json");
        if (f.isFile()) {
            try {
                return new JSONObject(BuildRequirementDetector.readFileQuietly(f));
            } catch (Exception ignored) {
            }
        }
        try {
            return createDefaultVisualSchema(appName, "kotlin_xml");
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    @NonNull
    public JSONObject createDefaultVisualSchema(@NonNull String appName, @NonNull String templateId) throws Exception {
        JSONArray comps = new JSONArray();
        comps.put(makeComponent("toolbar_main", "Toolbar", appName, "match_parent", "wrap_content"));
        comps.put(makeComponent("card_hero", "Card", "Welcome to " + appName, "match_parent", "wrap_content"));
        comps.put(makeComponent("txt_headline", "Text", appName + " — Built with GitForge Studio", "match_parent", "wrap_content"));
        if ("webview_hybrid".equals(templateId)) {
            comps.put(makeComponent("webview_main", "WebView", "https://developer.android.com", "match_parent", "420dp"));
        } else if ("material_dashboard".equals(templateId)) {
            comps.put(makeComponent("progress_kpi", "ProgressIndicator", "72", "match_parent", "wrap_content"));
            comps.put(makeComponent("switch_sync", "Switch", "Real-Time Telemetry Sync", "match_parent", "wrap_content"));
            comps.put(makeComponent("btn_refresh", "Button", "Refresh Metrics", "match_parent", "wrap_content"));
        } else {
            comps.put(makeComponent("input_main", "TextInput", "Enter a note or command...", "match_parent", "wrap_content"));
            comps.put(makeComponent("btn_primary", "Button", "Get Started", "match_parent", "wrap_content"));
        }

        JSONObject mainScreen = new JSONObject();
        mainScreen.put("id", "screen_main");
        mainScreen.put("name", "MainActivity");
        mainScreen.put("layout_file", "activity_main.xml");
        mainScreen.put("components", comps);

        JSONObject schema = new JSONObject();
        schema.put("version", 1);
        schema.put("screens", new JSONArray(Collections.singletonList(mainScreen)));
        return schema;
    }

    @NonNull
    private static JSONObject makeComponent(String id, String type, String text, String w, String h) throws Exception {
        JSONObject c = new JSONObject();
        c.put("id", id);
        c.put("type", type);
        c.put("text", text);
        c.put("width", w);
        c.put("height", h);
        c.put("padding", 12);
        c.put("marginBottom", 10);
        c.put("textColor", "#E2E8F0");
        c.put("backgroundColor", "");
        return c;
    }

    @NonNull
    public JSONObject saveVisualSchemaAndGenerate(@NonNull File projectDir, @NonNull String packageName,
                                                  @NonNull String language, @NonNull JSONObject schema,
                                                  boolean overwriteApproved) throws Exception {
        File metaDir = new File(projectDir, ".apkbuilder");
        //noinspection ResultOfMethodCallIgnored
        metaDir.mkdirs();
        File hashFile = new File(metaDir, "generated_hashes.json");
        JSONObject prevHashes = hashFile.isFile()
            ? new JSONObject(BuildRequirementDetector.readFileQuietly(hashFile))
            : new JSONObject();

        JSONArray screens = schema.optJSONArray("screens");
        if (screens == null) screens = new JSONArray();

        JSONArray conflicts = new JSONArray();
        List<File> targetFiles = new ArrayList<>();
        List<String> targetContents = new ArrayList<>();

        String pkgPath = packageName.replace('.', '/');
        boolean isKotlin = "kotlin".equalsIgnoreCase(language);

        for (int i = 0; i < screens.length(); i++) {
            JSONObject screen = screens.getJSONObject(i);
            String screenName = screen.optString("name", "MainActivity").replaceAll("[^A-Za-z0-9_]", "");
            if (screenName.isEmpty()) screenName = "Screen" + (i + 1);
            String layoutName = screen.optString("layout_file", "activity_" + screenName.toLowerCase(Locale.US) + ".xml");
            if (!layoutName.endsWith(".xml")) layoutName += ".xml";

            File layoutFile = new File(projectDir, "app/src/main/res/layout/" + layoutName);
            targetFiles.add(layoutFile);
            targetContents.add(generateAndroidXmlForScreen(screen));

            String ext = isKotlin ? ".kt" : ".java";
            File actFile = new File(projectDir, "app/src/main/java/" + pkgPath + "/" + screenName + ext);
            targetFiles.add(actFile);
            targetContents.add(generateActivityCodeForScreen(packageName, screenName, layoutName.replace(".xml", ""), isKotlin));
        }

        if (!overwriteApproved) {
            for (File f : targetFiles) {
                if (f.isFile()) {
                    String rel = getRelativePath(projectDir, f);
                    String recordedHash = prevHashes.optString(rel, "");
                    String currentHash = GlobalResourceCacheManager.computeFileSha256(f);
                    if (!recordedHash.isEmpty() && !recordedHash.equalsIgnoreCase(currentHash)) {
                        conflicts.put(rel);
                    }
                }
            }
            if (conflicts.length() > 0) {
                JSONObject blocked = new JSONObject();
                blocked.put("ok", false);
                blocked.put("requires_approval", true);
                blocked.put("modified_files", conflicts);
                blocked.put("error", "Custom user code detected in " + conflicts.length()
                    + " file(s). Explicit user approval is required before Visual Builder overwrites them.");
                return blocked;
            }
        }

        JSONArray generatedPaths = new JSONArray();
        for (int i = 0; i < targetFiles.size(); i++) {
            File f = targetFiles.get(i);
            writeText(f, targetContents.get(i));
            String rel = getRelativePath(projectDir, f);
            prevHashes.put(rel, GlobalResourceCacheManager.computeFileSha256(f));
            generatedPaths.put(rel);
        }
        writeText(new File(metaDir, "screens.json"), schema.toString(2));
        writeText(hashFile, prevHashes.toString(2));

        JSONObject res = new JSONObject();
        res.put("ok", true);
        res.put("generated_files", generatedPaths);
        return res;
    }

    @NonNull
    public static String generateAndroidXmlForScreen(@NonNull JSONObject screen) {
        StringBuilder xml = new StringBuilder();
        xml.append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n");
        xml.append("<ScrollView xmlns:android=\"http://schemas.android.com/apk/res/android\"\n");
        xml.append("    xmlns:app=\"http://schemas.android.com/apk/res-auto\"\n");
        xml.append("    android:layout_width=\"match_parent\"\n");
        xml.append("    android:layout_height=\"match_parent\"\n");
        xml.append("    android:fillViewport=\"true\">\n\n");
        xml.append("    <LinearLayout\n");
        xml.append("        android:layout_width=\"match_parent\"\n");
        xml.append("        android:layout_height=\"wrap_content\"\n");
        xml.append("        android:orientation=\"vertical\"\n");
        xml.append("        android:padding=\"16dp\">\n\n");

        JSONArray comps = screen.optJSONArray("components");
        if (comps != null) {
            for (int i = 0; i < comps.length(); i++) {
                JSONObject c = comps.optJSONObject(i);
                if (c != null) xml.append(renderComponentToXml(c, i));
            }
        }

        xml.append("    </LinearLayout>\n</ScrollView>\n");
        return xml.toString();
    }

    @NonNull
    private static String renderComponentToXml(@NonNull JSONObject c, int idx) {
        String type = c.optString("type", "Text");
        String id = c.optString("id", "view_" + idx).replaceAll("[^A-Za-z0-9_]", "_");
        String text = escapeXml(c.optString("text", type));
        String width = sanitizeDimen(c.optString("width", "match_parent"));
        String height = sanitizeDimen(c.optString("height", "wrap_content"));
        int marginBottom = c.optInt("marginBottom", 10);

        String tag;
        String extra = "";
        switch (type) {
            case "Button":
                tag = "com.google.android.material.button.MaterialButton";
                extra = "            android:text=\"" + text + "\"\n";
                break;
            case "Image":
                tag = "ImageView";
                extra = "            android:contentDescription=\"" + text + "\"\n            android:scaleType=\"centerCrop\"\n";
                break;
            case "TextInput":
                tag = "EditText";
                extra = "            android:hint=\"" + text + "\"\n            android:inputType=\"text\"\n";
                break;
            case "PasswordField":
                tag = "EditText";
                extra = "            android:hint=\"" + text + "\"\n            android:inputType=\"textPassword\"\n";
                break;
            case "Card":
                return "        <com.google.android.material.card.MaterialCardView\n" +
                    "            android:id=\"@+id/" + id + "\"\n" +
                    "            android:layout_width=\"" + width + "\"\n" +
                    "            android:layout_height=\"" + height + "\"\n" +
                    "            android:layout_marginBottom=\"" + marginBottom + "dp\"\n" +
                    "            app:cardCornerRadius=\"12dp\"\n            app:cardElevation=\"2dp\">\n" +
                    "            <TextView\n                android:layout_width=\"match_parent\"\n" +
                    "                android:layout_height=\"wrap_content\"\n                android:padding=\"14dp\"\n" +
                    "                android:text=\"" + text + "\" />\n" +
                    "        </com.google.android.material.card.MaterialCardView>\n\n";
            case "Container":
            case "Column":
                tag = "LinearLayout";
                extra = "            android:orientation=\"vertical\"\n            android:padding=\"10dp\"\n";
                break;
            case "Row":
                tag = "LinearLayout";
                extra = "            android:orientation=\"horizontal\"\n            android:padding=\"8dp\"\n";
                break;
            case "List":
                tag = "ListView";
                height = "wrap_content".equals(height) ? "220dp" : height;
                break;
            case "Toolbar":
                tag = "com.google.android.material.appbar.MaterialToolbar";
                extra = "            app:title=\"" + text + "\"\n";
                break;
            case "NavigationBar":
                tag = "com.google.android.material.bottomnavigation.BottomNavigationView";
                break;
            case "Tabs":
                tag = "com.google.android.material.tabs.TabLayout";
                break;
            case "Dialog":
                tag = "com.google.android.material.button.MaterialButton";
                extra = "            android:text=\"Open Dialog: " + text + "\"\n";
                break;
            case "Switch":
                tag = "com.google.android.material.materialswitch.MaterialSwitch";
                extra = "            android:text=\"" + text + "\"\n";
                break;
            case "Checkbox":
                tag = "CheckBox";
                extra = "            android:text=\"" + text + "\"\n";
                break;
            case "RadioButton":
                tag = "RadioButton";
                extra = "            android:text=\"" + text + "\"\n";
                break;
            case "ProgressIndicator":
                tag = "ProgressBar";
                extra = "            style=\"?android:attr/progressBarStyleHorizontal\"\n            android:progress=\"65\"\n";
                break;
            case "WebView":
                tag = "WebView";
                height = "wrap_content".equals(height) ? "360dp" : height;
                break;
            default:
                tag = "TextView";
                extra = "            android:text=\"" + text + "\"\n            android:textSize=\"16sp\"\n";
                break;
        }
        return "        <" + tag + "\n" +
            "            android:id=\"@+id/" + id + "\"\n" +
            "            android:layout_width=\"" + width + "\"\n" +
            "            android:layout_height=\"" + height + "\"\n" +
            "            android:layout_marginBottom=\"" + marginBottom + "dp\"\n" +
            extra +
            "            />\n\n";
    }

    @NonNull
    private static String generateActivityCodeForScreen(@NonNull String pkg, @NonNull String className,
                                                        @NonNull String layoutBase, boolean isKotlin) {
        if (isKotlin) {
            return "package " + pkg + "\n\nimport android.os.Bundle\nimport androidx.appcompat.app.AppCompatActivity\n\n" +
                "class " + className + " : AppCompatActivity() {\n" +
                "    override fun onCreate(savedInstanceState: Bundle?) {\n" +
                "        super.onCreate(savedInstanceState)\n" +
                "        setContentView(R.layout." + layoutBase + ")\n    }\n}\n";
        }
        return "package " + pkg + ";\n\nimport android.os.Bundle;\nimport androidx.appcompat.app.AppCompatActivity;\n\n" +
            "public class " + className + " extends AppCompatActivity {\n" +
            "    @Override\n    protected void onCreate(Bundle savedInstanceState) {\n" +
            "        super.onCreate(savedInstanceState);\n" +
            "        setContentView(R.layout." + layoutBase + ");\n    }\n}\n";
    }

    @NonNull
    public JSONObject importZipProject(@NonNull String ownerId, @NonNull String name, @NonNull File zipFile) throws Exception {
        String cleanName = name.trim().isEmpty() ? zipFile.getName().replace(".zip", "") : name.trim();
        String slug = cleanName.toLowerCase(Locale.US).replaceAll("[^a-z0-9]+", "_");
        String projectId = "proj_" + UUID.randomUUID().toString().substring(0, 10);
        File targetDir = new File(mProjectsRoot, projectId + "_" + slug);
        GlobalResourceCacheManager.safeExtractZip(zipFile, targetDir);
        File projectRoot = detectGradleRoot(targetDir);
        return registerImportedDirectory(ownerId, projectId, cleanName, projectRoot);
    }

    @NonNull
    public JSONObject importGitRepository(@NonNull String ownerId, @NonNull String name, @NonNull String gitUrl) throws Exception {
        if (!gitUrl.startsWith("https://") && !gitUrl.startsWith("git@")) {
            throw new IllegalArgumentException("Only https:// or git@ repository URLs are allowed");
        }
        String cleanName = name.trim().isEmpty() ? "git_project" : name.trim();
        String slug = cleanName.toLowerCase(Locale.US).replaceAll("[^a-z0-9]+", "_");
        String projectId = "proj_" + UUID.randomUUID().toString().substring(0, 10);
        File targetDir = new File(mProjectsRoot, projectId + "_" + slug);

        File gitBin = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "bin/git");
        String cmd = gitBin.isFile() ? gitBin.getAbsolutePath() : "git";
        ProcessBuilder pb = new ProcessBuilder(cmd, "clone", "--depth", "1", gitUrl, targetDir.getAbsolutePath());
        pb.redirectErrorStream(true);
        Process p = pb.start();
        int exit = p.waitFor();
        if (exit != 0) throw new IOException("git clone failed with exit code " + exit);
        JSONObject rec = registerImportedDirectory(ownerId, projectId, cleanName, detectGradleRoot(targetDir));
        try {
            JSONObject cfg = rec.optJSONObject("configuration");
            if (cfg == null) cfg = new JSONObject();
            cfg.put("git_url", gitUrl.trim());
            rec.put("configuration", cfg);
            mDb.upsertProject(rec);
        } catch (Exception ignored) {
        }
        return rec;
    }

    @NonNull
    private JSONObject registerImportedDirectory(@NonNull String ownerId, @NonNull String projectId,
                                                 @NonNull String name, @NonNull File projectRoot) throws Exception {
        JSONObject manifest = BuildRequirementDetector.analyzeProject(projectId, projectRoot, "debug", "apk", null);
        JSONObject cfg = new JSONObject();
        cfg.put("gradle_version", manifest.optJSONObject("gradle") != null ? manifest.optJSONObject("gradle").optString("required_version", "8.7") : "8.7");
        cfg.put("agp_version", manifest.optJSONObject("android_gradle_plugin") != null ? manifest.optJSONObject("android_gradle_plugin").optString("required_version", "8.6.1") : "8.6.1");
        JSONObject sdk = manifest.optJSONObject("android_sdk");
        cfg.put("compile_sdk", sdk != null ? sdk.optInt("compile_sdk", 35) : 35);
        cfg.put("target_sdk", sdk != null ? sdk.optInt("target_sdk", 35) : 35);
        cfg.put("min_sdk", sdk != null ? sdk.optInt("min_sdk", 24) : 24);
        cfg.put("build_tools", sdk != null ? sdk.optString("build_tools", "35.0.0") : "35.0.0");
        cfg.put("java_version", manifest.optJSONObject("java") != null ? manifest.optJSONObject("java").optString("required_version", "17") : "17");

        long now = System.currentTimeMillis();
        JSONObject rec = new JSONObject();
        rec.put("id", projectId);
        rec.put("owner_id", ownerId);
        rec.put("name", name);
        rec.put("package_name", "com.imported." + name.toLowerCase(Locale.US).replaceAll("[^a-z0-9]", ""));
        rec.put("framework", manifest.optString("framework", "native_android"));
        rec.put("language", manifest.optBoolean("uses_kotlin", false) ? "kotlin" : "java");
        rec.put("source_location", projectRoot.getAbsolutePath());
        rec.put("configuration", cfg);
        rec.put("created_at", now);
        rec.put("updated_at", now);
        mDb.upsertProject(rec);
        return rec;
    }

    @NonNull
    public JSONObject duplicateProject(@NonNull String ownerId, @NonNull String sourceProjectId, @NonNull String newName) throws Exception {
        JSONObject src = mDb.getProject(sourceProjectId, ownerId);
        if (src == null) throw new IOException("Source project not found");
        File srcDir = new File(src.optString("source_location"));
        if (!srcDir.isDirectory()) throw new IOException("Source project folder missing");

        String newId = "proj_" + UUID.randomUUID().toString().substring(0, 10);
        String slug = newName.toLowerCase(Locale.US).replaceAll("[^a-z0-9]+", "_");
        File dstDir = new File(mProjectsRoot, newId + "_" + slug);
        copyDirectoryFiltered(srcDir, dstDir);

        JSONObject copy = new JSONObject(src.toString());
        long now = System.currentTimeMillis();
        copy.put("id", newId);
        copy.put("name", newName);
        copy.put("source_location", dstDir.getAbsolutePath());
        copy.put("created_at", now);
        copy.put("updated_at", now);
        mDb.upsertProject(copy);
        return copy;
    }

    @NonNull
    public File exportProjectSourceZip(@NonNull File projectDir, @NonNull File outZip) throws IOException {
        File parent = outZip.getParentFile();
        if (parent != null && !parent.exists()) {
            //noinspection ResultOfMethodCallIgnored
            parent.mkdirs();
        }
        try (ZipOutputStream zos = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(outZip)))) {
            zipDirRecursive(projectDir, projectDir, zos);
        }
        return outZip;
    }

    @NonNull
    public List<JSONObject> listProjectFiles(@NonNull File projectDir) {
        List<JSONObject> out = new ArrayList<>();
        walkFiles(projectDir, projectDir, out, 0);
        Collections.sort(out, Comparator.comparing(o -> o.optString("path")));
        return out;
    }

    /**
     * Lists ALL project files and directories for GitHub staging/committing with NO
     * artificial file count limit (skipping build artifacts, .git internals, and secrets).
     */
    @NonNull
    public List<JSONObject> listAllProjectFilesForGit(@NonNull File projectDir) {
        List<JSONObject> out = new ArrayList<>();
        Set<String> visitedDirs = new HashSet<>();
        walkFilesUnlimited(projectDir, projectDir, out, visitedDirs, 0);
        Collections.sort(out, Comparator.comparing(o -> o.optString("path")));
        return out;
    }

    private void walkFilesUnlimited(@NonNull File root, @NonNull File dir,
                                    @NonNull List<JSONObject> out,
                                    @NonNull Set<String> visitedDirs, int depth) {
        if (depth > 64 || !dir.isDirectory()) return;
        try {
            String canon = dir.getCanonicalPath();
            if (!visitedDirs.add(canon)) return;
        } catch (IOException e) {
            return;
        }
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File k : kids) {
            String n = k.getName();
            if (k.isDirectory()) {
                if (SKIP_DIRS.contains(n) || ".cxx".equals(n)) continue;
                try {
                    JSONObject o = new JSONObject();
                    o.put("path", getRelativePath(root, k));
                    o.put("name", n);
                    o.put("type", "dir");
                    o.put("size", 0L);
                    out.add(o);
                } catch (Exception ignored) {
                }
                walkFilesUnlimited(root, k, out, visitedDirs, depth + 1);
            } else {
                String relForCheck = getRelativePath(root, k);
                if (isBlockedSecret(relForCheck) || "local.properties".equals(n)) continue;
                try {
                    JSONObject o = new JSONObject();
                    o.put("path", getRelativePath(root, k));
                    o.put("name", n);
                    o.put("type", "file");
                    o.put("size", k.length());
                    out.add(o);
                } catch (Exception ignored) {
                }
            }
        }
    }

    private void walkFiles(@NonNull File root, @NonNull File dir, @NonNull List<JSONObject> out, int depth) {
        if (depth > 16 || out.size() > 4000 || !dir.isDirectory()) return;
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File k : kids) {
            String n = k.getName();
            if (k.isDirectory()) {
                if (SKIP_DIRS.contains(n)) continue;
                try {
                    JSONObject o = new JSONObject();
                    o.put("path", getRelativePath(root, k));
                    o.put("name", n);
                    o.put("type", "dir");
                    o.put("size", 0);
                    out.add(o);
                } catch (Exception ignored) {
                }
                walkFiles(root, k, out, depth + 1);
            } else {
                if (isBlockedSecret(getRelativePath(root, k))) continue;
                try {
                    JSONObject o = new JSONObject();
                    o.put("path", getRelativePath(root, k));
                    o.put("name", n);
                    o.put("type", "file");
                    o.put("size", k.length());
                    out.add(o);
                } catch (Exception ignored) {
                }
            }
        }
    }

    @NonNull
    public File resolveSafeProjectFile(@NonNull File projectDir, @NonNull String relPath) throws IOException {
        String clean = relPath.replace('\\', '/').replaceAll("^/+", "");
        if (clean.isEmpty() || isBlockedSecret(clean)) {
            throw new SecurityException("Invalid or restricted file path: " + relPath);
        }
        File target = new File(projectDir, clean);
        String rootCanon = projectDir.getCanonicalPath() + File.separator;
        String targetCanon = target.getCanonicalPath();
        if (!targetCanon.startsWith(rootCanon)) {
            throw new SecurityException("Path traversal blocked: " + relPath);
        }
        return target;
    }

    @NonNull
    @NonNull
    public JSONArray searchInProject(@NonNull File projectDir, @NonNull String query, @Nullable String replacement) throws IOException {
        return searchInProject(projectDir, query, replacement, true, false);
    }

    @NonNull
    public JSONArray searchInProject(@NonNull File projectDir, @NonNull String query,
                                     @Nullable String replacement, boolean caseSensitive,
                                     boolean useRegex) throws IOException {
        JSONArray hits = new JSONArray();
        if (query.isEmpty()) return hits;

        int flags = caseSensitive ? 0 : (Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
        Pattern pat;
        try {
            pat = Pattern.compile(useRegex ? query : Pattern.quote(query), flags);
        } catch (PatternSyntaxException pse) {
            throw new IllegalArgumentException("Invalid search regex: " + pse.getDescription());
        }

        String literalRep = replacement != null ? Matcher.quoteReplacement(replacement) : null;
        for (JSONObject f : listProjectFiles(projectDir)) {
            if (!"file".equals(f.optString("type")) || hits.length() >= 150) continue;
            String rel = f.optString("path");
            File target = resolveSafeProjectFile(projectDir, rel);
            if (target.length() > 512 * 1024) continue;
            String content = BuildRequirementDetector.readFileQuietly(target);
            Matcher fullMatcher = pat.matcher(content);
            if (!fullMatcher.find()) continue;
            if (replacement != null) {
                String updated = useRegex
                    ? pat.matcher(content).replaceAll(replacement)
                    : pat.matcher(content).replaceAll(literalRep);
                writeText(target, updated);
            }
            String[] lines = content.split("\n", -1);
            for (int i = 0; i < lines.length && hits.length() < 150; i++) {
                if (pat.matcher(lines[i]).find()) {
                    try {
                        JSONObject h = new JSONObject();
                        h.put("path", rel);
                        h.put("line", i + 1);
                        h.put("preview", lines[i].trim());
                        h.put("replaced", replacement != null);
                        hits.put(h);
                    } catch (Exception ignored) {
                    }
                }
            }
        }
        return hits;
    }

    @NonNull
    private static File detectGradleRoot(@NonNull File dir) {
        if (hasGradleMarker(dir)) return dir;
        File[] kids = dir.listFiles();
        if (kids != null) {
            for (File k : kids) {
                if (k.isDirectory() && !k.getName().startsWith(".") && hasGradleMarker(k)) return k;
            }
        }
        return dir;
    }

    private static boolean hasGradleMarker(@NonNull File dir) {
        return new File(dir, "settings.gradle").isFile() || new File(dir, "settings.gradle.kts").isFile()
            || new File(dir, "build.gradle").isFile() || new File(dir, "build.gradle.kts").isFile();
    }

    private static void copyDirectoryFiltered(@NonNull File src, @NonNull File dst) throws IOException {
        if (!dst.exists() && !dst.mkdirs()) throw new IOException("Cannot create dir: " + dst.getAbsolutePath());
        File[] kids = src.listFiles();
        if (kids == null) return;
        for (File k : kids) {
            if (k.isDirectory()) {
                if (!SKIP_DIRS.contains(k.getName())) copyDirectoryFiltered(k, new File(dst, k.getName()));
            } else if (!isBlockedSecret(k.getName())) {
                try (FileInputStream fis = new FileInputStream(k); FileOutputStream fos = new FileOutputStream(new File(dst, k.getName()))) {
                    byte[] buf = new byte[16384];
                    int n;
                    while ((n = fis.read(buf)) > 0) fos.write(buf, 0, n);
                }
            }
        }
    }

    private static void zipDirRecursive(@NonNull File root, @NonNull File current, @NonNull ZipOutputStream zos) throws IOException {
        File[] kids = current.listFiles();
        if (kids == null) return;
        byte[] buf = new byte[16384];
        for (File k : kids) {
            if (k.isDirectory()) {
                if (!SKIP_DIRS.contains(k.getName())) zipDirRecursive(root, k, zos);
            } else if (!isBlockedSecret(k.getName())) {
                zos.putNextEntry(new ZipEntry(getRelativePath(root, k)));
                try (FileInputStream fis = new FileInputStream(k)) {
                    int n;
                    while ((n = fis.read(buf)) > 0) zos.write(buf, 0, n);
                }
                zos.closeEntry();
            }
        }
    }

    public static boolean isPublicDebugKeystore(@NonNull String nameOrPath) {
        String norm = nameOrPath.replace('\\', '/').toLowerCase(Locale.US);
        // Never treat files inside private signing directories as public debug keystores
        if (norm.startsWith(".signing/") || norm.contains("/.signing/")
                || norm.contains("apkbuilder_private_keys/")
                || norm.contains("apkbuilder-keystores/")) {
            return false;
        }
        int slash = norm.lastIndexOf('/');
        String base = slash >= 0 ? norm.substring(slash + 1) : norm;
        if (PUBLIC_DEBUG_KEYSTORE_NAMES.contains(base)) {
            return true;
        }
        return (base.endsWith(".jks") || base.endsWith(".keystore"))
            && (base.contains("untrusted") || base.startsWith("testkey") || base.contains("debug_test"));
    }

    public static boolean isBlockedSecret(@NonNull String nameOrPath) {
        String lower = nameOrPath.replace('\\', '/').toLowerCase(Locale.US);
        if (lower.endsWith("keystore.properties")) return true;
        if (isPublicDebugKeystore(lower)) return false;
        for (String ext : SECRET_EXTENSIONS) {
            if (lower.endsWith(ext)) return true;
        }
        return false;
    }

    @NonNull
    public static String getRelativePath(@NonNull File root, @NonNull File child) {
        String r = root.getAbsolutePath();
        String c = child.getAbsolutePath();
        if (c.startsWith(r)) {
            String rel = c.substring(r.length()).replace('\\', '/');
            return rel.startsWith("/") ? rel.substring(1) : rel;
        }
        return child.getName();
    }

    public static void writeText(@NonNull File file, @NonNull String content) throws IOException {
        File parent = file.getParentFile();
        if (parent != null && !parent.exists()) {
            //noinspection ResultOfMethodCallIgnored
            parent.mkdirs();
        }
        try (FileOutputStream fos = new FileOutputStream(file)) {
            fos.write(content.getBytes(StandardCharsets.UTF_8));
            fos.flush();
        }
    }

    @NonNull
    private static String sanitizeDimen(@NonNull String v) {
        String s = v.trim();
        if (s.equals("match_parent") || s.equals("wrap_content") || s.matches("\\d+(?:dp|sp|px)")) return s;
        return "wrap_content";
    }

    @NonNull
    private static String escapeXml(@NonNull String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    @NonNull
    private static String escapeGroovy(@NonNull String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
