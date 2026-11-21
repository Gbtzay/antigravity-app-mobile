package io.github.antigravitymobile.install;

import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public final class RuntimeInstallerTest {
    @Test
    public void installsVerifiedFilesAndCommitsPointer() throws Exception {
        File root = Files.createTempDirectory("antigravity-install").toFile();
        try {
            File source = new File(root, "source");
            write(new File(source, "runtime/arm64-v8a/proot"), "proot");
            write(new File(source, "runtime/arm64-v8a/talloc"), "talloc");
            ArtifactManifest manifest = manifestFor(source, "runtime-v1",
                    "runtime/arm64-v8a/proot", "runtime/arm64-v8a/talloc");
            AppLayout layout = new AppLayout(new File(root, "app"));
            RuntimeInstaller installer = new RuntimeInstaller(layout);

            RuntimeInstaller.InstallResult result = installer.install(source, manifest, true);

            assertEquals(RuntimeInstaller.InstallResult.COMMITTED, result);
            assertEquals("runtime-v1", layout.currentVersion());
            assertEquals("proot", read(new File(layout.currentVersionDirectory(), "runtime/arm64-v8a/proot")));
            assertEquals("COMMITTED", layout.journal().read().phase().name());
        } finally {
            deleteRecursively(root);
        }
    }

    @Test
    public void digestMismatchDoesNotReplaceExistingVersion() throws Exception {
        File root = Files.createTempDirectory("antigravity-install").toFile();
        try {
            File source = new File(root, "source");
            write(new File(source, "runtime/arm64-v8a/proot"), "tampered");
            AppLayout layout = new AppLayout(new File(root, "app"));
            write(layout.currentPointer(), "old\n");
            ArtifactManifest manifest = new ArtifactManifest(
                    "runtime-v2",
                    Collections.singletonList(new ArtifactManifest.Entry(
                            "runtime/arm64-v8a/proot", 5, repeat("00", 32)
                    ))
            );

            RuntimeInstaller.InstallResult result =
                    new RuntimeInstaller(layout).install(source, manifest, true);

            assertEquals(RuntimeInstaller.InstallResult.FAILED, result);
            assertEquals("old", layout.currentVersion());
            assertEquals("FAILED", layout.journal().read().phase().name());
            assertFalse(new File(layout.versionsDirectory(), "runtime-v2").exists());
        } finally {
            deleteRecursively(root);
        }
    }

    @Test
    public void runningRuntimeBlocksInstallationBeforeWriting() throws Exception {
        File root = Files.createTempDirectory("antigravity-install").toFile();
        try {
            File source = new File(root, "source");
            write(new File(source, "runtime/arm64-v8a/proot"), "proot");
            ArtifactManifest manifest = manifestFor(source, "runtime-v1",
                    "runtime/arm64-v8a/proot");
            AppLayout layout = new AppLayout(new File(root, "app"));

            try {
                new RuntimeInstaller(layout).install(source, manifest, false);
                fail("running runtime must reject installation");
            } catch (IllegalStateException expected) {
                assertTrue(expected.getMessage().contains("停止"));
            }
            assertFalse(layout.journalFile().exists());
        } finally {
            deleteRecursively(root);
        }
    }

    @Test
    public void homeAndProjectsRemainOutsideVersionSwitch() throws Exception {
        File root = Files.createTempDirectory("antigravity-install").toFile();
        try {
            File source = new File(root, "source");
            write(new File(source, "runtime/arm64-v8a/proot"), "proot");
            AppLayout layout = new AppLayout(new File(root, "app"));
            write(new File(layout.homeDirectory(), "settings.json"), "keep");
            write(new File(layout.projectsDirectory(), "sample.txt"), "keep");
            ArtifactManifest manifest = manifestFor(source, "runtime-v1",
                    "runtime/arm64-v8a/proot");

            new RuntimeInstaller(layout).install(source, manifest, true);

            assertEquals("keep", read(new File(layout.homeDirectory(), "settings.json")));
            assertEquals("keep", read(new File(layout.projectsDirectory(), "sample.txt")));
        } finally {
            deleteRecursively(root);
        }
    }

    private static ArtifactManifest manifestFor(File source, String version, String... paths)
            throws Exception {
        List<ArtifactManifest.Entry> entries = new java.util.ArrayList<>();
        for (String path : paths) {
            File file = new File(source, path);
            byte[] bytes = Files.readAllBytes(file.toPath());
            entries.add(new ArtifactManifest.Entry(path, bytes.length, sha256(bytes)));
        }
        return new ArtifactManifest(version, entries);
    }

    private static String sha256(byte[] bytes) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
        StringBuilder result = new StringBuilder();
        for (byte value : digest) {
            result.append(String.format("%02x", value & 0xff));
        }
        return result.toString();
    }

    private static String repeat(String value, int count) {
        StringBuilder result = new StringBuilder(value.length() * count);
        for (int index = 0; index < count; index++) {
            result.append(value);
        }
        return result.toString();
    }

    private static void write(File file, String content) throws Exception {
        File parent = file.getParentFile();
        if (parent != null && !parent.mkdirs() && !parent.isDirectory()) {
            throw new IllegalStateException("cannot create " + parent);
        }
        Files.write(file.toPath(), content.getBytes(StandardCharsets.UTF_8));
    }

    private static String read(File file) throws Exception {
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }

    private static void deleteRecursively(File file) throws Exception {
        if (!file.exists()) {
            return;
        }
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) {
                deleteRecursively(child);
            }
        }
        if (!file.delete()) {
            throw new IllegalStateException("cannot delete " + file);
        }
    }
}
