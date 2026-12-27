package io.github.antigravitymobile.runtime;

import io.github.antigravitymobile.install.AppLayout;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Builds validated PRoot {@link GuestLaunchSpec} instances from the installed
 * native runtime, Debian rootfs, and APK extracted native library directory.
 *
 * <p>On Android 10+ with modern target SDK, {@code execve} is restricted to
 * APK-extracted native libraries ({@code nativeLibraryDir}). This builder
 * verifies that each required native library in {@code nativeLibraryDir}
 * matches the installed manifest-verified runtime version bit-for-bit, ensures
 * the {@code libtalloc.so.2} alias symlink exists in a private directory, and
 * emits an argument array with an explicit environment allowlist.</p>
 */
public final class ProotLaunchSpecBuilder {
    public static final String GUEST_HOME = "/home/antigravity";
    public static final String GUEST_PROJECTS = "/projects";
    public static final String GUEST_DISPLAY = ":2";
    public static final String GUEST_PROBE_SCRIPT = "/guest/probe-runtime.sh";
    public static final String GUEST_SESSION_SCRIPT = "/guest/start-session.sh";

    private static final String ABI_DIR = "arm64-v8a";
    private static final String LIB_PROOT = "libproot.so";
    private static final String LIB_LOADER = "libproot-loader.so";
    private static final String LIB_LOADER_32 = "libproot-loader32.so";
    private static final String LIB_TALLOC = "libtalloc.so";
    private static final String LIB_TALLOC_ALIAS = "libtalloc.so.2";
    private static final String LIB_ANDROID_SHMEM = "libandroid-shmem.so";

    private static final List<String> REQUIRED_NATIVE_LIBS = Collections.unmodifiableList(
            Arrays.asList(
                    LIB_PROOT,
                    LIB_LOADER,
                    LIB_LOADER_32,
                    LIB_TALLOC,
                    LIB_ANDROID_SHMEM
            )
    );

    private static final List<String> EXECUTABLE_NATIVE_LIBS = Collections.unmodifiableList(
            Arrays.asList(
                    LIB_PROOT,
                    LIB_LOADER,
                    LIB_LOADER_32
            )
    );

    private static final String MINIMAL_SESSION_SCRIPT =
            "sh " + GUEST_PROBE_SCRIPT
                    + " && printf 'session: ready pid=%s\\n' \"$$\""
                    + " && trap 'printf \"session: stopping\\n\"; exit 0' TERM INT"
                    + " && while :; do sleep 60 & wait $!; done";

    private static final String X11_SESSION_SCRIPT =
            "sh " + GUEST_PROBE_SCRIPT
                    + " && printf 'session: x11-starting display=%s pid=%s\\n' \"$DISPLAY\" \"$$\""
                    + " && exec /usr/bin/xterm -u8 -fa 'WenQuanYi Micro Hei Mono' -fs 16"
                    + " -bg '#12161e' -fg '#f0f4f8' -title 'Antigravity Mobile X11'"
                    + " -e /bin/sh -c 'sh " + GUEST_PROBE_SCRIPT
                    + " && printf \"\\n=== Antigravity Mobile X11 Ready ===\\n\" && exec /bin/sh'";
    private static final String CLIENT_ENTRYPOINT_REL = "Antigravity-arm64/antigravity";
    private static final String CLIENT_SESSION_SCRIPT =
            "sh " + GUEST_PROBE_SCRIPT
                    + " && mkdir -p /tmp/browser-bin /tmp/browser-bridge /tmp/updater-bridge /tmp/cache /home/antigravity/.config"
                    + " && cat > /tmp/browser-bin/xdg-open <<'EOF'\n"
                    + "#!/bin/sh\n"
                    + "set -eu\n"
                    + "URL=\"${1:-}\"\n"
                    + "case \"$URL\" in\n"
                    + "  https://*|http://127.0.0.1/*|http://127.0.0.1:*|http://localhost/*|http://localhost:*) ;;\n"
                    + "  *) exit 1 ;;\n"
                    + "esac\n"
                    + "mkdir -p /tmp/browser-bridge\n"
                    + "printf '%s\\n' \"$URL\" > /tmp/browser-bridge/open-url.req.$$\n"
                    + "mv /tmp/browser-bridge/open-url.req.$$ /tmp/browser-bridge/open-url.req\n"
                    + "EOF\n"
                    + "chmod 755 /tmp/browser-bin/xdg-open"
                    + " && cat > /tmp/browser-bin/sudo <<'EOF'\n"
                    + "#!/bin/sh\n"
                    + "set -eu\n"
                    + "CMD=\"$*\"\n"
                    + "case \"$CMD\" in\n"
                    + "  *\"dpkg -i /tmp/cache/antigravity-updater/pending/\"*.deb*)\n"
                    + "    REST=\"${CMD#*dpkg -i }\"\n"
                    + "    DEB_PATH=\"${REST%% *}\"\n"
                    + "    DEB_PATH=\"${DEB_PATH#\\'}\"\n"
                    + "    DEB_PATH=\"${DEB_PATH%\\'}\"\n"
                    + "    DEB_PATH=\"${DEB_PATH#\\\"}\"\n"
                    + "    DEB_PATH=\"${DEB_PATH%\\\"}\"\n"
                    + "    if [ -n \"$DEB_PATH\" ] && [ -f \"$DEB_PATH\" ]; then\n"
                    + "      mkdir -p /tmp/updater-bridge\n"
                    + "      printf '%s\\n' \"$DEB_PATH\" > /tmp/updater-bridge/install-deb.req.$$\n"
                    + "      mv /tmp/updater-bridge/install-deb.req.$$ /tmp/updater-bridge/install-deb.req\n"
                    + "      exit 0\n"
                    + "    fi\n"
                    + "    ;;\n"
                    + "esac\n"
                    + "printf 'sudo: unsupported command in container\\n' >&2\n"
                    + "exit 1\n"
                    + "EOF\n"
                    + "chmod 755 /tmp/browser-bin/sudo"
                    + " && export PATH=\"/tmp/browser-bin:$PATH\""
                    + " BROWSER=/tmp/browser-bin/xdg-open"
                    + " XDG_CONFIG_HOME=/home/antigravity/.config"
                    + " LANGUAGE=zh_CN:zh:en"
                    + " GDK_SCALE=2 GDK_DPI_SCALE=1"
                    + " && if [ ! -s /etc/ssl/certs/ca-certificates.crt ] && [ -d /usr/share/ca-certificates/mozilla ]; then"
                    + " cat /usr/share/ca-certificates/mozilla/*.crt > /tmp/ca-certificates.crt"
                    + " && export SSL_CERT_FILE=/tmp/ca-certificates.crt; fi"
                    + " && if [ ! -s /usr/lib/aarch64-linux-gnu/gdk-pixbuf-2.0/2.10.0/loaders.cache ]"
                    + " && [ -x /usr/lib/aarch64-linux-gnu/gdk-pixbuf-2.0/gdk-pixbuf-query-loaders ]; then"
                    + " /usr/lib/aarch64-linux-gnu/gdk-pixbuf-2.0/gdk-pixbuf-query-loaders"
                    + " > /usr/lib/aarch64-linux-gnu/gdk-pixbuf-2.0/2.10.0/loaders.cache; fi"
                    + " && if [ ! -s /usr/share/glib-2.0/schemas/gschemas.compiled ]"
                    + " && [ -x /usr/lib/aarch64-linux-gnu/glib-2.0/glib-compile-schemas ]"
                    + " && [ -d /usr/share/glib-2.0/schemas ]; then"
                    + " /usr/lib/aarch64-linux-gnu/glib-2.0/glib-compile-schemas /usr/share/glib-2.0/schemas; fi"
                    + " && if [ ! -s /usr/share/mime/mime.cache ]"
                    + " && [ -x /usr/bin/update-mime-database ]"
                    + " && [ -d /usr/share/mime/packages ]; then"
                    + " /usr/bin/update-mime-database /usr/share/mime; fi"
                    + " && PROXY_ARGS=\"\""
                    + " && if [ -f /home/antigravity/.antigravity-proxy ]; then"
                    + " PROXY_URL=\"$(head -n 1 /home/antigravity/.antigravity-proxy | tr -d '\\r\\n')\";"
                    + " case \"$PROXY_URL\" in"
                    + " http://*|https://*|socks5://*) export HTTP_PROXY=\"$PROXY_URL\" HTTPS_PROXY=\"$PROXY_URL\""
                    + " http_proxy=\"$PROXY_URL\" https_proxy=\"$PROXY_URL\" ALL_PROXY=\"$PROXY_URL\""
                    + " NO_PROXY=\"127.0.0.1,localhost\" no_proxy=\"127.0.0.1,localhost\";"
                    + " PROXY_ARGS=\"--proxy-server=$PROXY_URL --proxy-bypass-list=127.0.0.1;localhost\" ;;"
                    + " esac; fi"
                    + " && if [ -x /usr/bin/openbox ]; then"
                    + " mkdir -p /home/antigravity/.config/openbox"
                    + " && cat > /home/antigravity/.config/openbox/rc.xml <<'OBEOF'\n"
                    + "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                    + "<openbox_config xmlns=\"http://openbox.org/3.4/rc\">\n"
                    + "  <desktops><number>1</number></desktops>\n"
                    + "  <applications>\n"
                    + "    <application class=\"*\">\n"
                    + "      <decor>no</decor>\n"
                    + "      <maximized>yes</maximized>\n"
                    + "      <fullscreen>yes</fullscreen>\n"
                    + "    </application>\n"
                    + "  </applications>\n"
                    + "</openbox_config>\n"
                    + "OBEOF\n"
                    + " /usr/bin/openbox --config-file /home/antigravity/.config/openbox/rc.xml >/dev/null 2>&1 & fi"
                    + " && if [ -x /usr/bin/wmctrl ]; then"
                    + " (i=0; while [ $i -lt 40 ]; do"
                    + " wid=$(/usr/bin/wmctrl -l 2>/dev/null | head -n 1 | cut -d' ' -f1);"
                    + " if [ -n \"$wid\" ]; then /usr/bin/wmctrl -i -r \"$wid\" -b add,fullscreen; break; fi;"
                    + " sleep 0.5; i=$((i+1)); done) >/dev/null 2>&1 & fi"
                    + " && printf 'session: client-starting display=%s pid=%s\\n' \"$DISPLAY\" \"$$\""
                    + " && cd /client/Antigravity-arm64"
                    + " && exec /client/Antigravity-arm64/antigravity --no-sandbox --disable-gpu"
                    + " --lang=zh-CN --ozone-platform=x11 --force-device-scale-factor=1.5"
                    + " --start-maximized"
                    + " --remote-debugging-port=0 --remote-debugging-address=127.0.0.1 $PROXY_ARGS";

    private final AppLayout layout;
    private final File nativeLibraryDir;

    public ProotLaunchSpecBuilder(AppLayout layout, File nativeLibraryDir) {
        if (layout == null) {
            throw new IllegalArgumentException("应用目录不能为空");
        }
        this.layout = layout;
        this.nativeLibraryDir = nativeLibraryDir;
    }

    /**
     * Builds a spec that executes {@code /guest/probe-runtime.sh} inside PRoot.
     */
    public GuestLaunchSpec buildProbeSpec() throws IOException {
        return buildCommandSpec(
                Arrays.asList("/bin/sh", GUEST_PROBE_SCRIPT),
                Collections.emptyMap()
        );
    }

    /**
     * Builds a spec that launches {@code /guest/start-session.sh} with a
     * minimal guest shell that runs the runtime probe and stays alive until
     * stopped.
     */
    public GuestLaunchSpec buildMinimalSessionSpec() throws IOException {
        return buildCommandSpec(
                Arrays.asList(
                        "/bin/sh",
                        GUEST_SESSION_SCRIPT,
                        "-c",
                        MINIMAL_SESSION_SCRIPT
                ),
                Collections.singletonMap("ANTIGRAVITY_CLIENT_COMMAND", "/bin/sh")
        );
    }

    /**
     * Builds a spec that launches {@code /guest/start-session.sh} with an
     * interactive X11 {@code xterm} session when available, or falls back to
     * the minimal shell session.
     */
    public GuestLaunchSpec buildInteractiveSessionSpec() throws IOException {
        File clientDir = layout.currentClientDirectory();
        if (clientDir != null && new File(clientDir, CLIENT_ENTRYPOINT_REL).isFile()) {
            return buildCommandSpec(
                    Arrays.asList(
                            "/bin/sh",
                            GUEST_SESSION_SCRIPT,
                            "-c",
                            CLIENT_SESSION_SCRIPT
                    ),
                    Collections.singletonMap("ANTIGRAVITY_CLIENT_COMMAND", "/bin/sh")
            );
        }
        File rootfsDir = layout.currentRootfsDirectory();
        if (rootfsDir != null && new File(rootfsDir, "usr/bin/xterm").isFile()) {
            return buildCommandSpec(
                    Arrays.asList(
                            "/bin/sh",
                            GUEST_SESSION_SCRIPT,
                            "-c",
                            X11_SESSION_SCRIPT
                    ),
                    Collections.singletonMap("ANTIGRAVITY_CLIENT_COMMAND", "/bin/sh")
            );
        }
        return buildMinimalSessionSpec();
    }

    /**
     * Builds a PRoot launch spec for an explicit guest command argument array.
     */
    public GuestLaunchSpec buildCommandSpec(
            List<String> guestCommand,
            Map<String, String> extraGuestEnvironment
    ) throws IOException {
        if (guestCommand == null || guestCommand.isEmpty()) {
            throw new IllegalArgumentException("访客启动命令不能为空");
        }
        layout.ensureDirectories();

        File installedNativeVersionDir = layout.currentVersionDirectory();
        if (installedNativeVersionDir == null || !installedNativeVersionDir.isDirectory()) {
            throw new IOException("尚未安装 native runtime，无法构建 PRoot 启动规格");
        }
        File installedAbiDir = new File(installedNativeVersionDir, ABI_DIR);
        if (!installedAbiDir.isDirectory()) {
            throw new IOException("已安装 native runtime 缺少 " + ABI_DIR + " 目录");
        }

        File rootfsDir = layout.currentRootfsDirectory();
        if (rootfsDir == null || !rootfsDir.isDirectory()) {
            throw new IOException("尚未安装 Debian rootfs，无法构建 PRoot 启动规格");
        }
        verifyRootfsStructure(rootfsDir);

        if (nativeLibraryDir == null || !nativeLibraryDir.isDirectory()) {
            throw new IOException("APK 原生库目录不存在，请使用带原生运行时的 APK 构建");
        }
        File canonicalNativeLibDir = nativeLibraryDir.getCanonicalFile();
        verifyNativeBinaries(canonicalNativeLibDir, installedAbiDir.getCanonicalFile());

        File tallocTarget = new File(canonicalNativeLibDir, LIB_TALLOC).getCanonicalFile();
        File aliasDir = layout.libAliasDirectory().getCanonicalFile();
        ensureSymlink(new File(aliasDir, LIB_TALLOC_ALIAS), tallocTarget);

        File prootExecutable = new File(canonicalNativeLibDir, LIB_PROOT).getCanonicalFile();
        File loaderExecutable = new File(canonicalNativeLibDir, LIB_LOADER).getCanonicalFile();
        File loader32Executable = new File(canonicalNativeLibDir, LIB_LOADER_32).getCanonicalFile();
        File canonicalRootfs = rootfsDir.getCanonicalFile();
        File canonicalTmp = layout.tmpDirectory().getCanonicalFile();
        File canonicalShm = layout.shmDirectory().getCanonicalFile();
        File canonicalHome = layout.homeDirectory().getCanonicalFile();
        File canonicalProjects = layout.projectsDirectory().getCanonicalFile();

        List<String> arguments = new ArrayList<>();
        arguments.add("--kill-on-exit");
        arguments.add("--link2symlink");
        arguments.add("--sysvipc");
        arguments.add("-i");
        arguments.add("1000:1000");
        arguments.add("-r");
        arguments.add(canonicalRootfs.getPath());
        arguments.add("-w");
        arguments.add(GUEST_PROJECTS);
        arguments.add("-b");
        arguments.add("/dev");
        arguments.add("-b");
        arguments.add("/proc");
        arguments.add("-b");
        arguments.add(canonicalShm.getPath() + ":/dev/shm");
        arguments.add("-b");
        arguments.add(canonicalTmp.getPath() + ":/tmp");
        arguments.add("-b");
        arguments.add(canonicalHome.getPath() + ":" + GUEST_HOME);
        arguments.add("-b");
        arguments.add(canonicalProjects.getPath() + ":" + GUEST_PROJECTS);
        File clientDir = layout.currentClientDirectory();
        if (clientDir != null && clientDir.isDirectory()) {
            arguments.add("-b");
            arguments.add(clientDir.getCanonicalFile().getPath() + ":/client");
        }

        // Strip Android Bionic/PRoot-specific variables before entering the
        // Debian glibc userland so guest binaries never resolve Bionic libraries.
        arguments.add("/usr/bin/env");
        arguments.add("-u");
        arguments.add("LD_LIBRARY_PATH");
        arguments.add("-u");
        arguments.add("PROOT_LOADER");
        arguments.add("-u");
        arguments.add("PROOT_LOADER_32");
        arguments.add("-u");
        arguments.add("PROOT_TMP_DIR");
        arguments.add("TMPDIR=/tmp");
        arguments.addAll(guestCommand);

        Map<String, String> environment = new LinkedHashMap<>();
        environment.put(
                "LD_LIBRARY_PATH",
                aliasDir.getPath() + File.pathSeparator + canonicalNativeLibDir.getPath()
        );
        environment.put("PROOT_LOADER", loaderExecutable.getPath());
        environment.put("PROOT_LOADER_32", loader32Executable.getPath());
        environment.put("PROOT_TMP_DIR", canonicalTmp.getPath());
        environment.put("TMPDIR", canonicalTmp.getPath());
        environment.put("HOME", GUEST_HOME);
        environment.put("ANTIGRAVITY_PROJECTS", GUEST_PROJECTS);
        environment.put("DISPLAY", GUEST_DISPLAY);
        environment.put("XDG_CACHE_HOME", "/tmp/cache");
        environment.put("PATH", "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin");
        environment.put("LANG", "C.UTF-8");
        environment.put("LC_ALL", "C.UTF-8");
        environment.put("TERM", "xterm-256color");
        if (extraGuestEnvironment != null) {
            environment.putAll(extraGuestEnvironment);
        }

        return new GuestLaunchSpec(
                prootExecutable,
                arguments,
                environment,
                canonicalProjects
        );
    }

    private static void verifyRootfsStructure(File rootfsDir) throws IOException {
        requireEntryPresent(new File(rootfsDir, "bin/sh"), "Debian rootfs 缺少 /bin/sh");
        requireEntryPresent(new File(rootfsDir, "usr/bin/env"), "Debian rootfs 缺少 /usr/bin/env");
        requireRegularFile(
                new File(rootfsDir, "guest/probe-runtime.sh"),
                "Debian rootfs 缺少 /guest/probe-runtime.sh"
        );
        requireRegularFile(
                new File(rootfsDir, "guest/start-session.sh"),
                "Debian rootfs 缺少 /guest/start-session.sh"
        );
    }

    private static void verifyNativeBinaries(File nativeLibDir, File installedAbiDir)
            throws IOException {
        for (String name : REQUIRED_NATIVE_LIBS) {
            File installed = new File(installedAbiDir, name);
            if (!installed.isFile()) {
                throw new IOException("已安装 native runtime 缺少文件: " + name);
            }
            File packaged = new File(nativeLibDir, name);
            if (!packaged.isFile()) {
                throw new IOException("APK 原生库目录缺少可执行组件: " + name);
            }
            if (EXECUTABLE_NATIVE_LIBS.contains(name) && !packaged.canExecute()) {
                throw new IOException("APK 原生库组件不可执行: " + name);
            }
            if (installed.length() != packaged.length()
                    || !sha256(installed).equals(sha256(packaged))) {
                throw new IOException("APK 原生库组件与已验证 native runtime 摘要不一致: " + name);
            }
        }
    }

    private static void ensureSymlink(File linkFile, File targetFile) throws IOException {
        Path linkPath = linkFile.toPath();
        Path expectedTarget = Paths.get(targetFile.getPath());
        if (Files.isSymbolicLink(linkPath)) {
            Path actualTarget = Files.readSymbolicLink(linkPath);
            if (expectedTarget.equals(actualTarget)) {
                return;
            }
            Files.delete(linkPath);
        } else if (Files.exists(linkPath)) {
            Files.delete(linkPath);
        }
        Files.createSymbolicLink(linkPath, expectedTarget);
    }

    private static void requireEntryPresent(File entry, String message) throws IOException {
        Path path = entry.toPath();
        if (!entry.exists() && !Files.isSymbolicLink(path)) {
            throw new IOException(message);
        }
    }

    private static void requireRegularFile(File file, String message) throws IOException {
        if (!file.isFile()) {
            throw new IOException(message);
        }
    }

    private static String sha256(File file) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
        byte[] buffer = new byte[16 * 1024];
        try (BufferedInputStream input = new BufferedInputStream(new FileInputStream(file))) {
            int read;
            while ((read = input.read(buffer)) != -1) {
                digest.update(buffer, 0, read);
            }
        }
        byte[] hash = digest.digest();
        StringBuilder result = new StringBuilder(hash.length * 2);
        for (byte value : hash) {
            result.append(String.format(Locale.ROOT, "%02x", value & 0xff));
        }
        return result.toString();
    }
}
