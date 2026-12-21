package com.termux.app.apkbuilder;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Locale;

/**
 * Multi-distro PRoot Desktop Environment presets (XFCE4, LXQt, Openbox),
 * selectable GPU acceleration profiles (Software llvmpipe, Mali VirGL, Adreno Zink+Turnip),
 * PulseAudio TCP forwarding, and self-hosted embedded Termux:X11 (:lorie) launcher scripts.
 */
public final class ProotDesktopPreset {

    public static final String DE_XFCE = "xfce";
    public static final String DE_LXQT = "lxqt";
    public static final String DE_OPENBOX = "openbox";

    public static final String GPU_SOFTWARE = "software";
    public static final String GPU_VIRGL = "virgl";
    public static final String GPU_TURNIP = "turnip";
    public static final String GUEST_CLEAN_PATH = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin";
    public static final String GUEST_WORKSPACE_MOUNT = "/workspace";
    public static final String HOST_PROJECTS_REL_HOME = "apkbuilder-projects";

    private ProotDesktopPreset() {
    }

    @NonNull
    public static String normalizeDesktop(@Nullable String raw) {
        String v = raw != null ? raw.trim().toLowerCase(Locale.US) : "";
        if (DE_LXQT.equals(v)) return DE_LXQT;
        if (DE_OPENBOX.equals(v)) return DE_OPENBOX;
        return DE_XFCE;
    }

    @NonNull
    public static String normalizeGpu(@Nullable String raw) {
        String v = raw != null ? raw.trim().toLowerCase(Locale.US) : "";
        if (GPU_VIRGL.equals(v)) return GPU_VIRGL;
        if (GPU_TURNIP.equals(v)) return GPU_TURNIP;
        return GPU_SOFTWARE;
    }

    @NonNull
    public static JSONArray getDesktopPresetsJson() {
        JSONArray arr = new JSONArray();
        try {
            arr.put(new JSONObject()
                .put("id", DE_XFCE)
                .put("name", "XFCE4 Desktop")
                .put("desc", "Full desktop taskbar, file manager, and best compatibility on Android"));
            arr.put(new JSONObject()
                .put("id", DE_LXQT)
                .put("name", "LXQt Lightweight")
                .put("desc", "Modern lightweight Qt desktop ideal for 4-6 GB RAM phones"));
            arr.put(new JSONObject()
                .put("id", DE_OPENBOX)
                .put("name", "Openbox Ultra-Lite")
                .put("desc", "Minimal window manager with lowest RAM and storage footprint"));
        } catch (Exception ignored) {
        }
        return arr;
    }

    @NonNull
    public static JSONArray getGpuProfilesJson() {
        JSONArray arr = new JSONArray();
        try {
            arr.put(new JSONObject()
                .put("id", GPU_SOFTWARE)
                .put("name", "Software (llvmpipe)")
                .put("desc", "Universal CPU rendering — works reliably on every Android phone"));
            arr.put(new JSONObject()
                .put("id", GPU_VIRGL)
                .put("name", "Mali / Generic (VirGL)")
                .put("desc", "Hardware-accelerated OpenGL via virgl_test_server_android"));
            arr.put(new JSONObject()
                .put("id", GPU_TURNIP)
                .put("name", "Snapdragon Adreno (Zink + Turnip)")
                .put("desc", "Vulkan-backed Mesa Zink + Freedreno Turnip GPU acceleration"));
        } catch (Exception ignored) {
        }
        return arr;
    }

    /**
     * Generates a POSIX shell script that installs the requested Desktop Environment inside
     * the PRoot container across APT (Ubuntu/Debian/Kali), Pacman (Arch), APK (Alpine),
     * or DNF (Fedora), and writes `/usr/local/bin/gitforge-start-desktop`.
     */
    @NonNull
    public static String buildDesktopSetupScript(@NonNull String alias, @Nullable String desktopRaw) {
        String safeAlias = sanitizeAlias(alias);
        String de = normalizeDesktop(desktopRaw);

        String aptPkgs;
        String pacmanPkgs;
        String apkPkgs;
        String dnfPkgs;
        String sessionCmd;

        if (DE_LXQT.equals(de)) {
            aptPkgs = "lxqt-core openbox lxterminal dbus-x11 x11-xserver-utils mesa-utils fonts-dejavu-core";
            pacmanPkgs = "lxqt openbox qterminal dbus xorg-xauth mesa mesa-utils adwaita-icon-theme ttf-dejavu";
            apkPkgs = "lxqt-desktop openbox dbus-x11 font-dejavu mesa-dri-gallium";
            dnfPkgs = "lxqt-session openbox lxterminal dbus-x11 dejavu-sans-fonts";
            sessionCmd = "startlxqt";
        } else if (DE_OPENBOX.equals(de)) {
            aptPkgs = "openbox obconf tint2 xterm dbus-x11 x11-xserver-utils mesa-utils fonts-dejavu-core";
            pacmanPkgs = "openbox tint2 xterm dbus xorg-xauth mesa mesa-utils adwaita-icon-theme ttf-dejavu";
            apkPkgs = "openbox tint2 xterm dbus-x11 font-dejavu mesa-dri-gallium";
            dnfPkgs = "openbox tint2 xterm dbus-x11 dejavu-sans-fonts";
            sessionCmd = "openbox-session";
        } else {
            aptPkgs = "xfce4 xfce4-terminal dbus-x11 x11-xserver-utils mesa-utils fonts-dejavu-core";
            pacmanPkgs = "xfce4 xfce4-terminal dbus xorg-xauth mesa mesa-utils adwaita-icon-theme ttf-dejavu";
            apkPkgs = "xfce4 xfce4-terminal dbus-x11 font-dejavu mesa-dri-gallium";
            dnfPkgs = "xfce4-session xfwm4 xfce4-panel xfdesktop xfce4-terminal dbus-x11 dejavu-sans-fonts";
            sessionCmd = "startxfce4";
        }

        String guestScript =
            "set -e\n"
            + "export PATH=" + GUEST_CLEAN_PATH + "\n"
            + "export DEBIAN_FRONTEND=noninteractive\n"
            + "echo '[PRoot] Installing " + de.toUpperCase(Locale.US) + " desktop inside container...'\n"
            + "if command -v apt-get >/dev/null 2>&1; then\n"
            + "  apt-get update -y\n"
            + "  apt-get install -y --no-install-recommends " + aptPkgs + "\n"
            + "elif command -v pacman >/dev/null 2>&1; then\n"
            + "  sed -i 's/^CheckSpace/#CheckSpace/' /etc/pacman.conf 2>/dev/null || true\n"
            + "  grep -q '^DisableSandbox' /etc/pacman.conf 2>/dev/null || sed -i '/^\\[options\\]/a DisableSandbox' /etc/pacman.conf 2>/dev/null || true\n"
            + "  pacman -Sy --noconfirm --needed " + pacmanPkgs + "\n"
            + "elif command -v apk >/dev/null 2>&1; then\n"
            + "  apk update && apk add --no-cache " + apkPkgs + "\n"
            + "elif command -v dnf >/dev/null 2>&1; then\n"
            + "  dnf install -y " + dnfPkgs + "\n"
            + "else\n"
            + "  echo 'Unsupported package manager inside PRoot container' >&2\n"
            + "  exit 1\n"
            + "fi\n"
            + "mkdir -p /usr/local/bin\n"
            + buildBwrapProotShimSnippet()
            + "cat > /usr/local/bin/gitforge-start-desktop <<'GFEOF'\n"
            + "#!/bin/sh\n"
            + "export PATH=" + GUEST_CLEAN_PATH + "\n"
            + "export DISPLAY=\"${DISPLAY:-:0}\"\n"
            + "export NO_AT_BRIDGE=1\n"
            + "export PULSE_LATENCY_MSEC=60\n"
            + "export XDG_RUNTIME_DIR=\"${XDG_RUNTIME_DIR:-/tmp/runtime-root}\"\n"
            + "unset DBUS_SESSION_BUS_ADDRESS DBUS_SESSION_BUS_PID\n"
            + "mkdir -p \"$XDG_RUNTIME_DIR\" \"$HOME/.config/xfce4/xfconf/xfce-perchannel-xml\" \"$HOME/.config/pulse\" \"$HOME/.config/autostart\" /var/lib/dbus 2>/dev/null || true\n"
            + "chmod 700 \"$XDG_RUNTIME_DIR\" 2>/dev/null || true\n"
            + "if command -v dbus-uuidgen >/dev/null 2>&1; then\n"
            + "  [ -s /etc/machine-id ] || dbus-uuidgen --ensure=/etc/machine-id 2>/dev/null || true\n"
            + "  [ -s /var/lib/dbus/machine-id ] || dbus-uuidgen --ensure 2>/dev/null || true\n"
            + "fi\n"
            + "# Disable xfwm4 hardware compositor (prevents black screen on Android Termux-X11)\n"
            + "cat > \"$HOME/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml\" <<'XFEOF'\n"
            + "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
            + "<channel name=\"xfwm4\" version=\"1.0\">\n"
            + "  <property name=\"general\" type=\"empty\">\n"
            + "    <property name=\"use_compositing\" type=\"bool\" value=\"false\"/>\n"
            + "    <property name=\"vblank_mode\" type=\"string\" value=\"off\"/>\n"
            + "  </property>\n"
            + "</channel>\n"
            + "XFEOF\n"
            + "# Disable screen lockers & power blankers inside container\n"
            + "for _blk in xfce4-power-manager light-locker xscreensaver; do\n"
            + "  printf '[Desktop Entry]\\nHidden=true\\n' > \"$HOME/.config/autostart/${_blk}.desktop\" 2>/dev/null || true\n"
            + "done\n"
            + "if [ -n \"$PULSE_SERVER\" ]; then\n"
            + "  printf 'autospawn = no\\ndefault-server = %s\\n' \"$PULSE_SERVER\" > \"$HOME/.config/pulse/client.conf\"\n"
            + "else\n"
            + "  printf 'autospawn = no\\n' > \"$HOME/.config/pulse/client.conf\"\n"
            + "fi\n"
            + "command -v xset >/dev/null 2>&1 && xset s off -dpms s noblank >/dev/null 2>&1 || true\n"
            + "if command -v dbus-run-session >/dev/null 2>&1; then\n"
            + "  exec dbus-run-session -- " + sessionCmd + "\n"
            + "elif command -v dbus-launch >/dev/null 2>&1; then\n"
            + "  exec dbus-launch --exit-with-session " + sessionCmd + "\n"
            + "else\n"
            + "  exec " + sessionCmd + "\n"
            + "fi\n"
            + "GFEOF\n"
            + "chmod +x /usr/local/bin/gitforge-start-desktop\n"
            + "echo '[PRoot] Desktop setup complete (" + de.toUpperCase(Locale.US) + ").'\n";

        return "set -e\n"
            + "proot-distro login " + shQuote(safeAlias) + " --shared-tmp -- /bin/sh -c " + shQuote(guestScript) + "\n";
    }

    /**
     * Generates a self-hosted embedded Termux:X11 (:lorie) + GPU + PulseAudio + PRoot Desktop
     * launch script that executes `com.termux.x11.CmdEntryPoint` directly from GitForge Studio's
     * own APK via `app_process` — requiring zero external Termux:X11 APK installation!
     */
    @NonNull
    public static String buildEmbeddedX11LaunchScript(@Nullable String apkPath,
                                                      @NonNull String alias,
                                                      @Nullable String desktopRaw,
                                                      @Nullable String gpuRaw,
                                                      boolean enableAudio) {
        return buildEmbeddedX11LaunchScript(apkPath, null, alias, desktopRaw, gpuRaw, enableAudio);
    }

    @NonNull
    public static String buildEmbeddedX11LaunchScript(@Nullable String apkPath,
                                                      @Nullable String nativeLibDir,
                                                      @NonNull String alias,
                                                      @Nullable String desktopRaw,
                                                      @Nullable String gpuRaw,
                                                      boolean enableAudio) {
        String safeAlias = sanitizeAlias(alias);
        String de = normalizeDesktop(desktopRaw);
        String gpu = normalizeGpu(gpuRaw);
        String safeApk = apkPath != null ? apkPath.trim() : "";
        String safeNativeDir = nativeLibDir != null ? nativeLibDir.trim() : "";

        String sessionCmd = DE_LXQT.equals(de) ? "startlxqt"
            : (DE_OPENBOX.equals(de) ? "openbox-session" : "startxfce4");

        // 3B. Hardware GPU Pre-Flight Probe with Automatic Software Rendering (llvmpipe) Fallback
        //     Prevents silent black screens on MediaTek / Mali / restricted Adreno chipsets.
        StringBuilder gpuSetup = new StringBuilder();
        gpuSetup.append("EFFECTIVE_GPU=").append(shQuote(gpu)).append("\n");
        if (GPU_VIRGL.equals(gpu)) {
            gpuSetup.append("if command -v virgl_test_server_android >/dev/null 2>&1; then\n")
                .append("  VIRGL_ALIVE=0\n")
                .append("  if [ -f \"$STATE_DIR/virgl.pid\" ] && kill -0 \"$(cat \"$STATE_DIR/virgl.pid\" 2>/dev/null)\" 2>/dev/null; then\n")
                .append("    VIRGL_ALIVE=1\n")
                .append("  elif pgrep -f '[v]irgl_test_server_android' >/dev/null 2>&1; then\n")
                .append("    VIRGL_ALIVE=1\n")
                .append("  fi\n")
                .append("  if [ \"$VIRGL_ALIVE\" = \"0\" ]; then\n")
                .append("    echo '[GPU] Starting VirGL hardware acceleration server...'\n")
                .append("    nohup virgl_test_server_android > \"$STATE_DIR/virgl.log\" 2>&1 &\n")
                .append("    VIRGL_PID=$!\n")
                .append("    echo \"$VIRGL_PID\" > \"$STATE_DIR/virgl.pid\"\n")
                .append("    sleep 1\n")
                .append("    if kill -0 \"$VIRGL_PID\" 2>/dev/null; then VIRGL_ALIVE=1; fi\n")
                .append("  fi\n")
                .append("  if [ \"$VIRGL_ALIVE\" = \"0\" ]; then\n")
                .append("    echo '[GPU] VirGL server crashed or unsupported on this GPU — auto-falling back to Mesa software (llvmpipe).'\n")
                .append("    EFFECTIVE_GPU='software'\n")
                .append("  fi\n")
                .append("else\n")
                .append("  echo '[GPU] virglrenderer-android not installed — auto-falling back to Mesa software (llvmpipe).'\n")
                .append("  EFFECTIVE_GPU='software'\n")
                .append("fi\n");
        } else if (GPU_TURNIP.equals(gpu)) {
            gpuSetup.append("if [ ! -e /dev/kgsl-3d0 ]; then\n")
                .append("  echo '[GPU] Adreno Turnip (/dev/kgsl-3d0) not available on this device — auto-falling back to Mesa software (llvmpipe).'\n")
                .append("  EFFECTIVE_GPU='software'\n")
                .append("fi\n");
        }

        // 3C. Non-Blocking PulseAudio TCP Readiness Probe (prevents XFCE panel/applet audio deadlocks!)
        String audioSetup;
        if (enableAudio) {
            audioSetup =
                "PULSE_READY=0\n"
                + "if command -v pulseaudio >/dev/null 2>&1; then\n"
                + "  pulseaudio --start --load='module-native-protocol-tcp auth-ip-acl=127.0.0.1 auth-anonymous=1' --exit-idle-time=-1 >/dev/null 2>&1 || true\n"
                + "  _pi=0\n"
                + "  while [ \"$_pi\" -lt 4 ]; do\n"
                + "    if command -v python3 >/dev/null 2>&1; then\n"
                + "      if python3 -c \"import socket; s=socket.create_connection(('127.0.0.1',4713),0.4); s.close()\" 2>/dev/null; then\n"
                + "        PULSE_READY=1; break\n"
                + "      fi\n"
                + "    elif pgrep -f '[p]ulseaudio' >/dev/null 2>&1; then\n"
                + "      PULSE_READY=1; break\n"
                + "    fi\n"
                + "    sleep 0.5\n"
                + "    _pi=$((_pi + 1))\n"
                + "  done\n"
                + "fi\n"
                + "if [ \"$PULSE_READY\" = \"1\" ]; then\n"
                + "  echo '[Audio] PulseAudio TCP verified listening on 127.0.0.1:4713'\n"
                + "else\n"
                + "  echo '[Audio] PulseAudio unresponsive — disabling audio socket inside PRoot to prevent XFCE deadlock.'\n"
                + "fi\n";
        } else {
            audioSetup = "PULSE_READY=0\n";
        }

        String guestPreflight =
            "export PATH=" + GUEST_CLEAN_PATH + "; "
            + "if [ -x /usr/local/bin/gitforge-start-desktop ] || command -v " + sessionCmd + " >/dev/null 2>&1; then "
            + "  exit 0; "
            + "else "
            + "  echo '[PRoot] Desktop command (" + sessionCmd + ") is not installed inside " + safeAlias + " yet. Tap \"⚙ Setup DE\" first!' >&2; "
            + "  exit 42; "
            + "fi";

        // Dynamic guest launcher:
        //  - Verifies /tmp/.X11-unix/X0 (Unix socket) else falls back to DISPLAY=127.0.0.1:0 (TCP)
        //  - Forces XFCE4 xfwm4 use_compositing=false & disables screen blankers/lockers
        //  - Sets NO_AT_BRIDGE=1 and autospawn=no in ~/.config/pulse/client.conf (no audio/D-Bus deadlock)
        //  - Applies GPU env from $1 (virgl/turnip/software) and probes GLX with software fallback
        String guestLaunch =
            "EFF_GPU=\"$1\"; PA_OK=\"$2\";\n"
            + "export PATH=" + GUEST_CLEAN_PATH + " NO_AT_BRIDGE=1 PULSE_LATENCY_MSEC=60 XDG_RUNTIME_DIR=/tmp/runtime-root\n"
            + "unset DBUS_SESSION_BUS_ADDRESS DBUS_SESSION_BUS_PID\n"
            + "mkdir -p /tmp/runtime-root /usr/local/bin /var/lib/dbus \"$HOME/.config/xfce4/xfconf/xfce-perchannel-xml\" \"$HOME/.config/pulse\" \"$HOME/.config/autostart\" 2>/dev/null || true\n"
            + "chmod 700 /tmp/runtime-root 2>/dev/null || true\n"
            + "if command -v dbus-uuidgen >/dev/null 2>&1; then\n"
            + "  [ -s /etc/machine-id ] || dbus-uuidgen --ensure=/etc/machine-id 2>/dev/null || true\n"
            + "  [ -s /var/lib/dbus/machine-id ] || dbus-uuidgen --ensure 2>/dev/null || true\n"
            + "fi\n"
            + buildBwrapProotShimSnippet()
            + "if [ -S /tmp/.X11-unix/X0 ]; then export DISPLAY=:0; else export DISPLAY=127.0.0.1:0; fi\n"
            + "if [ \"$PA_OK\" = \"1\" ]; then\n"
            + "  export PULSE_SERVER=tcp:127.0.0.1:4713\n"
            + "  printf 'autospawn = no\\ndefault-server = tcp:127.0.0.1:4713\\n' > \"$HOME/.config/pulse/client.conf\"\n"
            + "else\n"
            + "  unset PULSE_SERVER\n"
            + "  printf 'autospawn = no\\n' > \"$HOME/.config/pulse/client.conf\"\n"
            + "fi\n"
            + "if [ \"$EFF_GPU\" = \"virgl\" ]; then\n"
            + "  export GALLIUM_DRIVER=virpipe MESA_GL_VERSION_OVERRIDE=4.0\n"
            + "elif [ \"$EFF_GPU\" = \"turnip\" ]; then\n"
            + "  export MESA_LOADER_DRIVER_OVERRIDE=zink GALLIUM_DRIVER=zink TU_DEBUG=noconform\n"
            + "else\n"
            + "  export LIBGL_ALWAYS_SOFTWARE=1 GALLIUM_DRIVER=llvmpipe\n"
            + "fi\n"
            + "if [ \"$EFF_GPU\" != \"software\" ] && command -v glxinfo >/dev/null 2>&1; then\n"
            + "  if ! timeout 3 glxinfo -B >/dev/null 2>&1; then\n"
            + "    echo '[GPU] Hardware GLX probe failed inside container — switching to Mesa llvmpipe software rendering.'\n"
            + "    unset GALLIUM_DRIVER MESA_LOADER_DRIVER_OVERRIDE TU_DEBUG MESA_GL_VERSION_OVERRIDE\n"
            + "    export LIBGL_ALWAYS_SOFTWARE=1 GALLIUM_DRIVER=llvmpipe\n"
            + "  fi\n"
            + "fi\n"
            + "cat > \"$HOME/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml\" <<'XFEOF'\n"
            + "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
            + "<channel name=\"xfwm4\" version=\"1.0\">\n"
            + "  <property name=\"general\" type=\"empty\">\n"
            + "    <property name=\"use_compositing\" type=\"bool\" value=\"false\"/>\n"
            + "    <property name=\"vblank_mode\" type=\"string\" value=\"off\"/>\n"
            + "  </property>\n"
            + "</channel>\n"
            + "XFEOF\n"
            + "for _blk in xfce4-power-manager light-locker xscreensaver; do\n"
            + "  printf '[Desktop Entry]\\nHidden=true\\n' > \"$HOME/.config/autostart/${_blk}.desktop\" 2>/dev/null || true\n"
            + "done\n"
            + "command -v xset >/dev/null 2>&1 && xset s off -dpms s noblank >/dev/null 2>&1 || true\n"
            + "if command -v dbus-run-session >/dev/null 2>&1; then\n"
            + "  exec dbus-run-session -- " + sessionCmd + "\n"
            + "elif [ -x /usr/local/bin/gitforge-start-desktop ]; then\n"
            + "  exec /usr/local/bin/gitforge-start-desktop\n"
            + "elif command -v dbus-launch >/dev/null 2>&1; then\n"
            + "  exec dbus-launch --exit-with-session " + sessionCmd + "\n"
            + "else\n"
            + "  exec " + sessionCmd + "\n"
            + "fi\n";

        StringBuilder sb = new StringBuilder();
        sb.append("set -e\n");
        sb.append("unset LD_PRELOAD\n");
        sb.append("STATE_DIR=\"$HOME/.gitforge-proot\"\n");
        sb.append("mkdir -p \"$STATE_DIR\" \"$PREFIX/tmp/.X11-unix\" \"$HOME/").append(HOST_PROJECTS_REL_HOME).append("\" 2>/dev/null || true\n");
        sb.append("chmod 1777 \"$PREFIX/tmp\" \"$PREFIX/tmp/.X11-unix\" 2>/dev/null || true\n");
        sb.append("export TMPDIR=\"$PREFIX/tmp\"\n");

        // 1. Pre-flight check that the requested desktop environment is actually installed in the container
        sb.append("proot-distro login ").append(shQuote(safeAlias))
          .append(" --shared-tmp -- /bin/sh -c ").append(shQuote(guestPreflight)).append("\n");

        // 2. Locate host APK & extracted nativeLibraryDir (for libXlorie.so) for embedded CmdEntryPoint
        sb.append("APK_PATH=").append(shQuote(safeApk)).append("\n");
        sb.append("NATIVE_LIB_DIR=").append(shQuote(safeNativeDir)).append("\n");
        sb.append("if [ -z \"$APK_PATH\" ] || [ ! -f \"$APK_PATH\" ]; then\n");
        sb.append("  APK_PATH=\"$(pm path com.termux 2>/dev/null | head -n 1 | sed 's/^package://')\"\n");
        sb.append("fi\n");
        sb.append("if [ -z \"$APK_PATH\" ] || [ ! -f \"$APK_PATH\" ]; then\n");
        sb.append("  echo '[X11] Could not locate GitForge Studio APK path for embedded X11 server.' >&2\n");
        sb.append("  exit 1\n");
        sb.append("fi\n");
        sb.append("if [ -z \"$NATIVE_LIB_DIR\" ] || [ ! -f \"$NATIVE_LIB_DIR/libXlorie.so\" ]; then\n");
        sb.append("  _APK_DIR=\"$(dirname \"$APK_PATH\")\"\n");
        sb.append("  for _ld in \"$_APK_DIR/lib/arm64\" \"$_APK_DIR/lib/arm64-v8a\" \"$_APK_DIR/lib/arm\" \"$_APK_DIR/lib/x86_64\"; do\n");
        sb.append("    if [ -f \"$_ld/libXlorie.so\" ]; then NATIVE_LIB_DIR=\"$_ld\"; break; fi\n");
        sb.append("  done\n");
        sb.append("fi\n");

        // 3. Resolve XKB_CONFIG_ROOT required by libXlorie.so (cmdentrypoint.cpp)
        sb.append("if [ -z \"$XKB_CONFIG_ROOT\" ] || [ ! -d \"$XKB_CONFIG_ROOT\" ]; then\n");
        sb.append("  for _xkb in \\\n");
        sb.append("    \"$PREFIX/share/X11/xkb\" \\\n");
        sb.append("    \"$PREFIX/share/xkeyboard-config-2\" \\\n");
        sb.append("    \"$PREFIX/var/lib/proot-distro/containers/").append(safeAlias).append("/rootfs/usr/share/X11/xkb\" \\\n");
        sb.append("    \"$HOME/.local/share/proot-distro/containers/").append(safeAlias).append("/rootfs/usr/share/X11/xkb\" \\\n");
        sb.append("    \"$PREFIX/var/lib/proot-distro/installed-rootfs/").append(safeAlias).append("/usr/share/X11/xkb\"; do\n");
        sb.append("    if [ -d \"$_xkb\" ]; then export XKB_CONFIG_ROOT=\"$_xkb\"; break; fi\n");
        sb.append("  done\n");
        sb.append("fi\n");
        sb.append("if [ -z \"$XKB_CONFIG_ROOT\" ] || [ ! -d \"$XKB_CONFIG_ROOT\" ]; then\n");
        sb.append("  echo '[X11] Installing xkeyboard-config in Termux for embedded X11 server...'\n");
        sb.append("  pkg install -y xkeyboard-config >/dev/null 2>&1 || true\n");
        sb.append("  [ -d \"$PREFIX/share/X11/xkb\" ] && export XKB_CONFIG_ROOT=\"$PREFIX/share/X11/xkb\"\n");
        sb.append("  [ -z \"$XKB_CONFIG_ROOT\" ] && [ -d \"$PREFIX/share/xkeyboard-config-2\" ] && export XKB_CONFIG_ROOT=\"$PREFIX/share/xkeyboard-config-2\"\n");
        sb.append("fi\n");

        // 4. Clean stale desktop sessions & verify whether :0 UNIX socket is genuinely responsive (prevents stale socket hangs!)
        sb.append("if [ -f \"$STATE_DIR/session.pid\" ]; then kill \"$(cat \"$STATE_DIR/session.pid\" 2>/dev/null)\" 2>/dev/null || true; rm -f \"$STATE_DIR/session.pid\"; fi\n");
        sb.append("pkill -f '[x]fce4-session|[x]fwm4|[x]fce4-panel|[l]xqt-session|[o]penbox-session' >/dev/null 2>&1 || true\n");
        sb.append("X11_ALIVE=0\n");
        sb.append("if [ -S \"$PREFIX/tmp/.X11-unix/X0\" ]; then\n");
        sb.append("  _PROC_OK=0\n");
        sb.append("  if [ -f \"$STATE_DIR/x11.pid\" ] && kill -0 \"$(cat \"$STATE_DIR/x11.pid\" 2>/dev/null)\" 2>/dev/null; then\n");
        sb.append("    _PROC_OK=1\n");
        sb.append("  elif pgrep -f '[a]pp_process.*[C]mdEntryPoint|[t]ermux-x11' >/dev/null 2>&1; then\n");
        sb.append("    _PROC_OK=1\n");
        sb.append("  fi\n");
        sb.append("  if [ \"$_PROC_OK\" = \"1\" ]; then\n");
        sb.append("    if command -v python3 >/dev/null 2>&1; then\n");
        sb.append("      if python3 -c \"import socket; s=socket.socket(socket.AF_UNIX,socket.SOCK_STREAM); s.settimeout(0.8); s.connect('$PREFIX/tmp/.X11-unix/X0'); s.close()\" 2>/dev/null; then\n");
        sb.append("        X11_ALIVE=1\n");
        sb.append("      else\n");
        sb.append("        echo '[X11] Stale or unresponsive :0 socket detected — resetting X11 server...'\n");
        sb.append("      fi\n");
        sb.append("    else\n");
        sb.append("      X11_ALIVE=1\n");
        sb.append("    fi\n");
        sb.append("  fi\n");
        sb.append("fi\n");

        sb.append("if [ \"$X11_ALIVE\" = \"0\" ]; then\n");
        sb.append("  echo '[X11] Starting embedded GitForge X11 display server (:0)...'\n");
        sb.append("  pkill -9 -f '[a]pp_process.*[C]mdEntryPoint|[t]ermux-x11' >/dev/null 2>&1 || true\n");
        sb.append("  rm -f \"$PREFIX/tmp/.X11-unix/X0\" \"$PREFIX/tmp/.X0-lock\" \"$STATE_DIR/x11.pid\" \"$STATE_DIR/x11-server.log\" 2>/dev/null || true\n");
        sb.append("  (unset LD_LIBRARY_PATH LD_PRELOAD; ")
          .append("export CLASSPATH=\"$APK_PATH\" TMPDIR=\"$PREFIX/tmp\" XKB_CONFIG_ROOT=\"$XKB_CONFIG_ROOT\" TERMUX_X11_NATIVE_LIB_DIR=\"$NATIVE_LIB_DIR\"; ")
          .append("exec /system/bin/app_process -Xnoimage-dex2oat / --nice-name=termux-x11 com.termux.x11.CmdEntryPoint :0 -listen tcp) ")
          .append("< /dev/null > \"$STATE_DIR/x11-server.log\" 2>&1 &\n");
        sb.append("  X11_PID=$!\n");
        sb.append("  echo \"$X11_PID\" > \"$STATE_DIR/x11.pid\"\n");
        sb.append("  _i=0\n");
        sb.append("  while [ \"$_i\" -lt 16 ]; do\n");
        sb.append("    if [ -S \"$PREFIX/tmp/.X11-unix/X0\" ] && kill -0 \"$X11_PID\" 2>/dev/null; then\n");
        sb.append("      X11_ALIVE=1\n");
        sb.append("      break\n");
        sb.append("    fi\n");
        sb.append("    if ! kill -0 \"$X11_PID\" 2>/dev/null; then\n");
        sb.append("      break\n");
        sb.append("    fi\n");
        sb.append("    sleep 0.5\n");
        sb.append("    _i=$((_i + 1))\n");
        sb.append("  done\n");
        sb.append("  if [ \"$X11_ALIVE\" = \"0\" ]; then\n");
        sb.append("    echo '[X11] Embedded X11 server failed to bind :0 (APK='\"$APK_PATH\"', LIB='\"$NATIVE_LIB_DIR\"', XKB='\"$XKB_CONFIG_ROOT\"'). Server log:' >&2\n");
        sb.append("    if [ -s \"$STATE_DIR/x11-server.log\" ]; then\n");
        sb.append("      cat \"$STATE_DIR/x11-server.log\" >&2 || true\n");
        sb.append("    else\n");
        sb.append("      echo '(x11-server.log was empty — checking logcat for PID '\"$X11_PID\"'...)' >&2\n");
        sb.append("      logcat -d -t 25 --pid=\"$X11_PID\" 2>/dev/null >&2 || logcat -d -t 25 -s CmdEntryPoint:* LorieNative:* AndroidRuntime:* 2>/dev/null >&2 || true\n");
        sb.append("    fi\n");
        sb.append("    exit 1\n");
        sb.append("  fi\n");
        sb.append("  echo '[X11] Embedded X11 display server (:0) is listening!'\n");
        sb.append("else\n");
        sb.append("  echo '[X11] Embedded X11 display server (:0) already running.'\n");
        sb.append("fi\n");

        sb.append(audioSetup);
        sb.append(gpuSetup);
        sb.append("echo '[PRoot] Launching ").append(de.toUpperCase(Locale.US))
          .append(" desktop for ").append(safeAlias).append(" (GPU='\"$EFFECTIVE_GPU\"', Audio='\"$PULSE_READY\"')...'\n");
        sb.append("nohup proot-distro login ").append(shQuote(safeAlias))
          .append(" --shared-tmp --bind \"$HOME/").append(HOST_PROJECTS_REL_HOME).append(":").append(GUEST_WORKSPACE_MOUNT)
          .append("\" -- /bin/sh -c ")
          .append(shQuote(guestLaunch)).append(" _ \"$EFFECTIVE_GPU\" \"$PULSE_READY\"")
          .append(" > \"$STATE_DIR/x11-session.log\" 2>&1 &\n");
        sb.append("SESS_PID=$!\n");
        sb.append("echo \"$SESS_PID\" > \"$STATE_DIR/session.pid\"\n");
        sb.append("sleep 2\n");
        sb.append("if ! kill -0 \"$SESS_PID\" 2>/dev/null; then\n");
        sb.append("  echo '[PRoot] Desktop session exited immediately! Session log:' >&2\n");
        sb.append("  tail -n 40 \"$STATE_DIR/x11-session.log\" >&2 || true\n");
        sb.append("  exit 1\n");
        sb.append("fi\n");
        sb.append("echo '[X11] Desktop session running (PID '\"$SESS_PID\"')! Switching to embedded X11 display...'\n");
        return sb.toString();
    }

    @NonNull
    public static String buildStopDaemonsScript() {
        return "STATE_DIR=\"$HOME/.gitforge-proot\"\n"
            + "for _pf in \"$STATE_DIR/session.pid\" \"$STATE_DIR/x11.pid\" \"$STATE_DIR/virgl.pid\"; do\n"
            + "  if [ -f \"$_pf\" ]; then\n"
            + "    kill \"$(cat \"$_pf\" 2>/dev/null)\" 2>/dev/null || true\n"
            + "    rm -f \"$_pf\"\n"
            + "  fi\n"
            + "done\n"
            + "pkill -f '[a]pp_process.*[C]mdEntryPoint' >/dev/null 2>&1 || true\n"
            + "pkill -f '[t]ermux-x11' >/dev/null 2>&1 || true\n"
            + "pkill -f '[v]irgl_test_server_android' >/dev/null 2>&1 || true\n"
            + "pkill -f '[x]fce4-session' >/dev/null 2>&1 || true\n"
            + "pkill -f '[l]xqt-session' >/dev/null 2>&1 || true\n"
            + "pkill -f '[o]penbox' >/dev/null 2>&1 || true\n"
            + "pulseaudio --kill >/dev/null 2>&1 || pkill -f '[p]ulseaudio' >/dev/null 2>&1 || true\n"
            + "rm -f \"$PREFIX/tmp/.X11-unix/X0\" \"$PREFIX/tmp/.X0-lock\" 2>/dev/null || true\n"
            + "echo '[X11] Stopped embedded X11 display server, VirGL, PulseAudio, and desktop sessions.'\n";
    }

    /**
     * Installs an idempotent PRoot-safe `bwrap` (bubblewrap) passthrough shim at `/usr/local/bin/bwrap`
     * and replaces `/usr/bin/bwrap` (preserving `/usr/bin/bwrap.real`).
     *
     * Fixes the fatal GTK3 / gdk-pixbuf2 2.44+ / glycin crash on Arch Linux, Debian 14, Fedora, and
     * Ubuntu 26.04 inside rootless Android PRoot where `bwrap --unshare-all --seccomp` exits with 1
     * and aborts `xfce4-session`, `xfce4-panel`, `xfdesktop`, Firefox, and GIMP with SIGABRT (signal 6).
     */
    @NonNull
    public static String buildBwrapProotShimSnippet() {
        return "if ! grep -q 'GITFORGE_PROOT_BWRAP_SHIM' /usr/local/bin/bwrap 2>/dev/null || ! grep -q 'GITFORGE_PROOT_BWRAP_SHIM' /usr/bin/bwrap 2>/dev/null; then\n"
            + "  mkdir -p /usr/local/bin 2>/dev/null || true\n"
            + "  cat > /usr/local/bin/bwrap <<'BWEOF'\n"
            + "#!/bin/sh\n"
            + "# GITFORGE_PROOT_BWRAP_SHIM\n"
            + "while [ $# -gt 0 ]; do\n"
            + "  case \"$1\" in\n"
            + "    --) shift; break ;;\n"
            + "    --unshare-all|--unshare-user|--unshare-user-try|--unshare-ipc|--unshare-pid|--unshare-net|--unshare-uts|--unshare-cgroup|--unshare-cgroup-try|--share-net|--die-with-parent|--new-session|--clearenv|--as-pid-1|--disable-userns|--assert-userns-disabled|--version|--help)\n"
            + "      shift ;;\n"
            + "    --chdir|--dev|--proc|--tmpfs|--mqueue|--dir|--remount-ro|--unsetenv|--seccomp|--add-seccomp-fd|--uid|--gid|--hostname|--cap-add|--cap-drop|--userns|--userns2|--pidns|--info-fd|--json-status-fd|--sync-fd|--block-fd|--userns-block-fd|--exec-label|--file-label|--size|--perms|--lock-file|--overlay-src)\n"
            + "      shift 2 2>/dev/null || shift $# ;;\n"
            + "    --ro-bind|--ro-bind-try|--bind|--bind-try|--dev-bind|--dev-bind-try|--symlink|--file|--bind-data|--ro-bind-data|--chmod|--tmp-overlay)\n"
            + "      shift 3 2>/dev/null || shift $# ;;\n"
            + "    --setenv)\n"
            + "      if [ $# -ge 3 ]; then\n"
            + "        case \"$2\" in\n"
            + "          XDG_CACHE_HOME) export XDG_CACHE_HOME=\"$3\"; mkdir -p \"$3\" 2>/dev/null || true ;;\n"
            + "        esac\n"
            + "        shift 3\n"
            + "      else\n"
            + "        shift $#\n"
            + "      fi ;;\n"
            + "    --overlay|--ro-overlay)\n"
            + "      shift 4 2>/dev/null || shift $# ;;\n"
            + "    -*) shift ;;\n"
            + "    *) break ;;\n"
            + "  esac\n"
            + "done\n"
            + "[ $# -gt 0 ] || exit 0\n"
            + "exec \"$@\"\n"
            + "BWEOF\n"
            + "  chmod +x /usr/local/bin/bwrap 2>/dev/null || true\n"
            + "  if [ -e /usr/bin/bwrap ] && ! grep -q 'GITFORGE_PROOT_BWRAP_SHIM' /usr/bin/bwrap 2>/dev/null; then\n"
            + "    [ -e /usr/bin/bwrap.real ] || mv /usr/bin/bwrap /usr/bin/bwrap.real 2>/dev/null || true\n"
            + "  fi\n"
            + "  cp /usr/local/bin/bwrap /usr/bin/bwrap 2>/dev/null && chmod +x /usr/bin/bwrap 2>/dev/null || true\n"
            + "fi\n";
    }

    @NonNull
    public static String sanitizeAlias(@NonNull String raw) {
        String cleaned = raw.trim().replaceAll("[^A-Za-z0-9._-]", "");
        return cleaned.isEmpty() ? "ubuntu" : cleaned;
    }

    @NonNull
    public static String shQuote(@NonNull String s) {
        return "'" + s.replace("'", "'\"'\"'") + "'";
    }
}
