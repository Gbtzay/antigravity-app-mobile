package io.github.antigravitymobile.install;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public final class RuntimeBundlePackageInstallerTest {
    @Test
    public void installsNativeRuntimeAndRootfsTogether() throws Exception {
        File root = Files.createTempDirectory("runtime-bundle-assets").toFile();
        try {
            Map<String, byte[]> values = values();
            AppLayout layout = new AppLayout(new File(root, "app"));

            RuntimeInstaller.InstallResult result =
                    new RuntimeBundlePackageInstaller(layout).installFromAssets(
                            source(values),
                            new File(root, "extract"),
                            "native-v2",
                            null,
                            true
                    );

            assertEquals(RuntimeInstaller.InstallResult.COMMITTED, result);
            assertEquals("native-v2", layout.currentVersion());
            assertEquals("rootfs-v1", layout.currentRootfsVersion());
            assertEquals(
                    "proot",
                    read(new File(
                            layout.currentVersionDirectory(),
                            "arm64-v8a/libproot.so"
                    ))
            );
            assertEquals(
                    "dash",
                    read(new File(
                            layout.currentRootfsDirectory(),
                            "bin/dash"
                    ))
            );
            assertTrue(Files.isSymbolicLink(new File(
                    layout.currentRootfsDirectory(),
                    "bin/sh"
            ).toPath()));
            assertEquals(
                    "dash",
                    Files.readSymbolicLink(new File(
                            layout.currentRootfsDirectory(),
                            "bin/sh"
                    ).toPath()).toString()
            );
            File[] extractionChildren = new File(root, "extract").listFiles();
            assertTrue(extractionChildren == null || extractionChildren.length == 0);
        } finally {
            delete(root);
        }
    }

    @Test
    public void rootfsCommitFailureRollsBackNativeVersion() throws Exception {
        File root = Files.createTempDirectory("runtime-bundle-rollback").toFile();
        try {
            Map<String, byte[]> values = values();
            AppLayout layout = new AppLayout(new File(root, "app"));
            layout.ensureDirectories();
            assertTrue(new File(
                    layout.rootfsVersionsDirectory(),
                    "rootfs-v1"
            ).mkdirs());

            try {
                new RuntimeBundlePackageInstaller(layout).installFromAssets(
                        source(values),
                        new File(root, "extract"),
                        "native-v2",
                        "rootfs-v1",
                        true
                );
                fail("rootfs commit conflict must fail");
            } catch (IOException expected) {
                assertTrue(expected.getMessage().contains("rootfs 版本已存在"));
            }

            assertFalse(new File(
                    layout.versionsDirectory(),
                    "native-v2"
            ).exists());
            assertEquals(null, layout.currentVersion());
            assertEquals(null, layout.currentRootfsVersion());
            assertTrue(layout.journal().read().phase() == InstallJournal.Phase.FAILED);
        } finally {
            delete(root);
        }
    }

    @Test
    public void missingRootfsManifestDoesNotPublishNativeVersion() throws Exception {
        File root = Files.createTempDirectory("runtime-bundle-missing-rootfs").toFile();
        try {
            Map<String, byte[]> values = values();
            values.remove("rootfs-manifest.json");
            AppLayout layout = new AppLayout(new File(root, "app"));

            try {
                new RuntimeBundlePackageInstaller(layout).installFromAssets(
                        source(values),
                        new File(root, "extract"),
                        "native-v2",
                        "rootfs-v1",
                        true
                );
                fail("missing rootfs manifest must fail before native commit");
            } catch (IOException expected) {
                assertTrue(expected.getMessage().contains("rootfs 清单资源不存在"));
            }

            assertEquals(null, layout.currentVersion());
            assertFalse(new File(
                    layout.versionsDirectory(),
                    "native-v2"
            ).exists());
        } finally {
            delete(root);
        }
    }

    private static Map<String, byte[]> values() throws Exception {
        Map<String, byte[]> values = new HashMap<>();
        values.put(
                "manifest.json",
                ("{\"collection\":{\"runtime\":{\"arm64-v8a/libproot.so\":"
                        + "{\"bytes\":5,\"sha256\":\""
                        + sha256(bytes("proot"))
                        + "\"}}}}").getBytes(StandardCharsets.UTF_8)
        );
        values.put("runtime/arm64-v8a/libproot.so", bytes("proot"));
        values.put(
                "rootfs-manifest.json",
                ("{\"schema\":1,\"status\":\"rootfs asset package; Android execution not tested\","
                        + "\"version\":\"rootfs-v1\",\"architecture\":\"arm64\","
                        + "\"rootfs\":{\"bin\":{\"type\":\"directory\"},"
                        + "\"bin/dash\":{\"type\":\"file\",\"asset\":\"rootfs/bin/dash\","
                        + "\"bytes\":4,\"mode\":493,\"sha256\":\""
                        + sha256(bytes("dash"))
                        + "\"},\"bin/sh\":{\"type\":\"symlink\",\"target\":\"dash\"}}}")
                        .getBytes(StandardCharsets.UTF_8)
        );
        values.put("rootfs/bin/dash", bytes("dash"));
        return values;
    }

    private static RuntimeAssetExtractor.AssetSource source(Map<String, byte[]> values) {
        return path -> {
            byte[] value = values.get(path);
            if (value == null) {
                throw new java.io.FileNotFoundException(path);
            }
            return new ByteArrayInputStream(value);
        };
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static String read(File file) throws Exception {
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }

    private static String sha256(byte[] value) throws Exception {
        byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(value);
        StringBuilder result = new StringBuilder();
        for (byte item : digest) {
            result.append(String.format("%02x", item & 0xff));
        }
        return result.toString();
    }

    private static void delete(File file) {
        if (!file.exists()) {
            return;
        }
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) {
                delete(child);
            }
        }
        file.delete();
    }
}
