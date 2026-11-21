package io.github.antigravitymobile.runtime;

import io.github.antigravitymobile.install.AppLayout;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public final class ProotLaunchSpecBuilderTest {
    private static final List<String> NATIVE_LIBS = Arrays.asList(
            "libproot.so",
            "libproot-loader.so",
            "libproot-loader32.so",
            "libtalloc.so",
            "libandroid-shmem.so"
    );

    @Test
    public void buildsProbeSpecWithVerifiedNativeLibsAndTallocAlias() throws Exception {
        File root = Files.createTempDirectory("proot-spec-probe").toFile();
        try {
            Fixture fixture = Fixture.create(root);
            ProotLaunchSpecBuilder builder = new ProotLaunchSpecBuilder(
                    fixture.layout,
                    fixture.nativeLibDir
            );

            GuestLaunchSpec spec = builder.buildProbeSpec();

            assertEquals(
                    new File(fixture.nativeLibDir, "libproot.so").getCanonicalFile(),
                    spec.executable()
            );
            assertEquals(
                    fixture.layout.projectsDirectory().getCanonicalFile(),
                    spec.workingDirectory()
            );
            assertTrue(spec.arguments().contains("--kill-on-exit"));
            assertTrue(spec.arguments().contains("--link2symlink"));
            assertTrue(spec.arguments().contains("--sysvipc"));
            assertTrue(spec.arguments().contains("/usr/bin/env"));
            assertTrue(spec.arguments().contains(ProotLaunchSpecBuilder.GUEST_PROBE_SCRIPT));

            File alias = new File(fixture.layout.libAliasDirectory(), "libtalloc.so.2");
            assertTrue(Files.isSymbolicLink(alias.toPath()));
            assertEquals(
                    new File(fixture.nativeLibDir, "libtalloc.so").getCanonicalPath(),
                    Files.readSymbolicLink(alias.toPath()).toString()
            );
            assertEquals(
                    new File(fixture.nativeLibDir, "libproot-loader.so").getCanonicalPath(),
                    spec.environment().get("PROOT_LOADER")
            );
            assertEquals(
                    new File(fixture.nativeLibDir, "libproot-loader32.so").getCanonicalPath(),
                    spec.environment().get("PROOT_LOADER_32")
            );
            assertEquals(
                    fixture.layout.tmpDirectory().getCanonicalPath(),
                    spec.environment().get("TMPDIR")
            );
            assertEquals(
                    fixture.layout.tmpDirectory().getCanonicalPath(),
                    spec.environment().get("PROOT_TMP_DIR")
            );
            assertEquals(
                    ProotLaunchSpecBuilder.GUEST_DISPLAY,
                    spec.environment().get("DISPLAY")
            );
            assertTrue(spec.environment().get("LD_LIBRARY_PATH")
                    .startsWith(fixture.layout.libAliasDirectory().getCanonicalPath()
                            + File.pathSeparator));
        } finally {
            deleteRecursively(root);
        }
    }

    @Test
    public void buildsMinimalSessionSpecWithGuestClientCommand() throws Exception {
        File root = Files.createTempDirectory("proot-spec-session").toFile();
        try {
            Fixture fixture = Fixture.create(root);
            ProotLaunchSpecBuilder builder = new ProotLaunchSpecBuilder(
                    fixture.layout,
                    fixture.nativeLibDir
            );

            GuestLaunchSpec spec = builder.buildMinimalSessionSpec();

            assertEquals("/bin/sh", spec.environment().get("ANTIGRAVITY_CLIENT_COMMAND"));
            assertTrue(spec.arguments().contains(ProotLaunchSpecBuilder.GUEST_SESSION_SCRIPT));
        } finally {
            deleteRecursively(root);
        }
    }

    @Test
    public void updatesStaleTallocSymlinkWhenNativeLibDirMoves() throws Exception {
        File root = Files.createTempDirectory("proot-spec-refresh").toFile();
        try {
            Fixture fixture = Fixture.create(root);
            File alias = new File(fixture.layout.libAliasDirectory(), "libtalloc.so.2");
            Files.createSymbolicLink(alias.toPath(), Paths.get("/old/apk/lib/arm64/libtalloc.so"));

            new ProotLaunchSpecBuilder(fixture.layout, fixture.nativeLibDir).buildProbeSpec();

            assertEquals(
                    new File(fixture.nativeLibDir, "libtalloc.so").getCanonicalPath(),
                    Files.readSymbolicLink(alias.toPath()).toString()
            );
        } finally {
            deleteRecursively(root);
        }
    }

    @Test
    public void failsClosedWhenNativeBinaryDigestDoesNotMatchInstalledVersion() throws Exception {
        File root = Files.createTempDirectory("proot-spec-mismatch").toFile();
        try {
            Fixture fixture = Fixture.create(root);
            writeExecutable(new File(fixture.nativeLibDir, "libproot.so"), "tampered-binary");

            ProotLaunchSpecBuilder builder = new ProotLaunchSpecBuilder(
                    fixture.layout,
                    fixture.nativeLibDir
            );
            try {
                builder.buildProbeSpec();
                fail("摘要不一致必须拒绝构建启动规格");
            } catch (IOException expected) {
                assertTrue(expected.getMessage().contains("摘要不一致"));
            }
        } finally {
            deleteRecursively(root);
        }
    }

    @Test
    public void failsClosedWhenPackagedNativeBinaryIsMissing() throws Exception {
        File root = Files.createTempDirectory("proot-spec-missing").toFile();
        try {
            Fixture fixture = Fixture.create(root);
            assertTrue(new File(fixture.nativeLibDir, "libproot-loader.so").delete());

            ProotLaunchSpecBuilder builder = new ProotLaunchSpecBuilder(
                    fixture.layout,
                    fixture.nativeLibDir
            );
            try {
                builder.buildProbeSpec();
                fail("缺少原生库组件必须拒绝构建启动规格");
            } catch (IOException expected) {
                assertTrue(expected.getMessage().contains("libproot-loader.so"));
            }
        } finally {
            deleteRecursively(root);
        }
    }

    @Test
    public void failsClosedWhenRootfsPointerIsMissing() throws Exception {
        File root = Files.createTempDirectory("proot-spec-no-rootfs").toFile();
        try {
            Fixture fixture = Fixture.create(root);
            assertTrue(fixture.layout.currentRootfsPointer().delete());

            ProotLaunchSpecBuilder builder = new ProotLaunchSpecBuilder(
                    fixture.layout,
                    fixture.nativeLibDir
            );
            try {
                builder.buildProbeSpec();
                fail("缺少 rootfs 指针必须拒绝构建启动规格");
            } catch (IOException expected) {
                assertTrue(expected.getMessage().contains("rootfs"));
            }
        } finally {
            deleteRecursively(root);
        }
    }

    private static final class Fixture {
        final AppLayout layout;
        final File nativeLibDir;

        private Fixture(AppLayout layout, File nativeLibDir) {
            this.layout = layout;
            this.nativeLibDir = nativeLibDir;
        }

        static Fixture create(File root) throws Exception {
            AppLayout layout = new AppLayout(new File(root, "app"));
            layout.ensureDirectories();
            File nativeVersionDir = new File(layout.versionsDirectory(), "native-runtime-2");
            File installedAbi = new File(nativeVersionDir, "arm64-v8a");
            File nativeLibDir = new File(root, "apk-native-libs");
            for (String lib : NATIVE_LIBS) {
                String content = "payload-" + lib;
                writeExecutable(new File(installedAbi, lib), content);
                writeExecutable(new File(nativeLibDir, lib), content);
            }
            writeFile(layout.currentPointer(), "native-runtime-2\n");

            File rootfsDir = new File(layout.rootfsVersionsDirectory(), "debian-bookworm-20250101");
            writeExecutable(new File(rootfsDir, "bin/dash"), "#!/bin/sh\n");
            Files.createSymbolicLink(
                    new File(rootfsDir, "bin/sh").toPath(),
                    Paths.get("dash")
            );
            writeExecutable(new File(rootfsDir, "usr/bin/env"), "#!/bin/sh\n");
            writeFile(new File(rootfsDir, "guest/probe-runtime.sh"), "echo probe: ok\n");
            writeFile(new File(rootfsDir, "guest/start-session.sh"), "exec \"$@\"\n");
            writeFile(layout.currentRootfsPointer(), "debian-bookworm-20250101\n");

            return new Fixture(layout, nativeLibDir);
        }
    }

    private static void writeFile(File file, String content) throws IOException {
        File parent = file.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException("无法创建目录: " + parent);
        }
        Files.write(file.toPath(), content.getBytes(StandardCharsets.UTF_8));
    }

    private static void writeExecutable(File file, String content) throws IOException {
        writeFile(file, content);
        if (!file.setExecutable(true, false)) {
            throw new IOException("无法设置可执行权限: " + file);
        }
    }

    private static void deleteRecursively(File file) throws IOException {
        Path path = file.toPath();
        if (!file.exists() && !Files.isSymbolicLink(path)) {
            return;
        }
        if (Files.isSymbolicLink(path)) {
            Files.delete(path);
            return;
        }
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) {
                deleteRecursively(child);
            }
        }
        Files.delete(path);
    }
}
