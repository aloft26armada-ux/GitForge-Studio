# GitForge Studio

**GitForge Studio** is an on-device Android IDE, APK/AAB build studio, live zero-install app preview host, AI coding agent, GitHub sync client, and PRoot Linux desktop manager packaged inside a unified **Termux All-in-One** (`com.termux`) Android application.

---

## Architecture Overview

GitForge Studio combines a single-APK merged Termux runtime with an embedded loopback developer studio:

- **Studio UI (`app/src/main/assets/apk_builder_studio/`)**
  - Modular HTML/CSS/JS developer studio (`index.html`, `styles.css`, `js/core.js`, `js/projects.js`, `js/preview.js`, `js/editor.js`, `js/build.js`, `js/resources_proot.js`, `js/exports_settings.js`, `js/ai.js`, `js/github.js`, `js/boot.js`) hosted in `ApkBuilderActivity`.
- **Loopback Studio Server (`com.termux.app.apkbuilder.*`)**
  - `ApkBuilderLocalServer` — Loopback (`127.0.0.1`) HTTP/1.1 + SSE server with per-launch 256-bit session tokens, Host/Origin locks, CSP headers, read-only scoped preview tokens, and streaming asset downloads.
  - `ApkBuildOrchestrator`, `TurboBuildAccelerator`, `BuildScriptManager`, `GlobalResourceCacheManager`, `ResourceDownloaderAndProvisioner` — 18-state Gradle & custom-script Android build pipeline with shared offline resource caching.
  - `ApkSigningAndAnalyzerManager`, `ApkQualityAndAlignmentAnalyzer` — Keystore generation/import, APK/AAB signing, size breakdown, and 16 KB ELF page-alignment checks.
  - `ApkSandboxRuntime`, `LiveAppPreviewManager`, `NativeLivePreviewActivity`, `LivePreviewViewInspector` — Zero-install live APK preview (inline 9:16 + isolated `:preview_sandbox` process) and web asset preview.
  - `AiAgentOrchestrator`, `AiAppAssistantEngine`, `AiAndroidSkillRegistry`, `CrashRecoveryAnalyzer` — Multi-provider LLM coding assistant with persistent SQLite sessions, checkpoints/rollback, SSRF-guarded downloads, and crash-to-fix navigation.
  - `GitHubIntegrationManager`, `LocalGitWorkflowManager` — Two-way native Git workflow (status, diff, fetch/pull/rebase, branch, stash) and encrypted-PAT GitHub push/sync.
  - `ProotDistroManager`, `ProotDesktopPreset`, `ProotDesktopAppCatalog` — Rootless Linux container management with embedded Termux:X11 (`:lorie`) desktop launch and PulseAudio forwarding.
  - `ApkBuilderDatabaseHelper` — SQLite persistence with versioned schema migrations, atomic cascading deletes (preserving release signing keystores), and non-blocking passive WAL checkpoints.
- **Merged Termux Modules**
  - `:app`, `:termux-shared`, `:terminal-emulator`, `:terminal-view` — Core Termux terminal emulator & bootstrap host.
  - `:termux-api` — Embedded Termux:API library module.
  - `:termux-boot` — Embedded Termux:Boot library module.
  - `:lorie`, `:shell-loader`, `:shell-loader:stub` — Embedded Termux:X11 X server (`libXlorie.so`) and companion `.deb`/`.pkg.tar.xz` loader builder.

For detailed notes on the four-repository Termux merge, ARM64 Termux native builds, and X11 companion packages, see [`README_MERGED.md`](README_MERGED.md).

---

## Security Model

- **Loopback & Origin Isolation**: `ApkBuilderLocalServer` binds strictly to `127.0.0.1`, validates `Host` and `Origin` headers against DNS rebinding/CSRF, enforces a per-launch 256-bit `X-GitForge-Token`, and sets `Content-Security-Policy` headers.
- **Sandboxed Web Previews**: Untrusted project HTML previews load inside opaque-origin iframes (`sandbox="allow-scripts allow-forms ..."` without `allow-same-origin`) via a separate read-only preview token so previewed code cannot access `AndroidApkBuilder` or Studio APIs.
- **Safe Native Downloads**: Local Studio artifact and ZIP downloads are handled in-process via `FileProvider` share/save sheets so loopback tokens are never leaked to external browsers.
- **Encrypted Credentials & SSRF Guards**: GitHub PATs and AI API keys are encrypted at rest with AES-256-GCM (`AndroidKeyStore` with owner-only `0600` fallback), and `AiAgentOrchestrator` blocks loopback, link-local, metadata, and private-network targets on `download_file`.

---

## Building & Testing

### Prerequisites
- JDK 17+
- Android SDK (Platform 36, Build-Tools `36.0.0`, CMake 3.22+, NDK `29.0.14206865`)
- Node.js (for frontend JS syntax verification)
- Native X11 host tools: `git`, `python3`, `bison`, `patch`

### Fetch Termux:X11 Native Submodules
```bash
bash ./scripts/fetch-x11-submodules.sh
```

### Validate Frontend JS & Run Unit Tests
```bash
for f in app/src/main/assets/apk_builder_studio/js/*.js; do
  node --check "$f"
done

chmod +x ./gradlew
./gradlew :app:testDebugUnitTest --stacktrace
```

### Build Merged Debug APKs & X11 Companion Package
```bash
./gradlew :app:assembleDebug :shell-loader:buildCompanionPackage --stacktrace
```
- Merged APKs: `app/build/outputs/apk/debug/termux-all-in-one_*.apk`
- Companion X11 packages: `shell-loader/build/outputs/companion/`

---

## Upstream Attribution & Licensing

This project builds upon the open-source [Termux](https://termux.dev) ecosystem (`termux-app`, `termux-api`, `termux-boot`, and `termux-x11`). See [`LICENSE.md`](LICENSE.md) and [`LICENSE-TERMUX-X11`](LICENSE-TERMUX-X11) for full license terms.
