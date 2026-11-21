package io.github.antigravitymobile.install;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public final class RootfsPackageInstallerTest {
    @Test
    public void installsRootfsFilesAndRecreatesLinks() throws Exception {
        File root = Files.createTempDirectory("rootfs-assets").toFile();
        try {
            Map<String, byte[]> values = new HashMap<>();
            values.put("rootfs-manifest.json", manifest());
            values.put("rootfs/bin/dash", bytes("dash"));
            values.put("guest/probe-runtime.sh", bytes("dash"));
            AppLayout layout = new AppLayout(new File(root, "app"));

            RuntimeInstaller.InstallResult result =
                    new RootfsPackageInstaller(layout).installFromAssets(
                            source(values),
                            new File(root, "extract"),
                            "debian-bookworm-20250101",
                            true
                    );

            assertEquals(RuntimeInstaller.InstallResult.COMMITTED, result);
            assertEquals("debian-bookworm-20250101", layout.currentRootfsVersion());
            File installed = new File(layout.currentRootfsDirectory(), "bin");
            assertEquals("dash", new String(
                    Files.readAllBytes(new File(installed, "dash").toPath()),
                    StandardCharsets.UTF_8
            ));
            assertTrue(Files.isSymbolicLink(new File(installed, "sh").toPath()));
            assertEquals(
                    "dash",
                    Files.readSymbolicLink(new File(installed, "sh").toPath()).toString()
            );
            assertEquals(
                    "dash",
                    new String(
                            Files.readAllBytes(new File(
                                    layout.currentRootfsDirectory(),
                                    "guest/probe-runtime.sh"
                            ).toPath()),
                            StandardCharsets.UTF_8
                    )
            );
            File[] extractionChildren = new File(root, "extract").listFiles();
            assertTrue(extractionChildren == null || extractionChildren.length == 0);
        } finally {
            delete(root);
        }
    }

    @Test
    public void runningRuntimeBlocksRootfsInstallation() throws Exception {
        File root = Files.createTempDirectory("rootfs-assets").toFile();
        try {
            AppLayout layout = new AppLayout(new File(root, "app"));
            try {
                new RootfsInstaller(layout).install(
                        new File(root, "source"),
                        new RootfsManifest(
                                "v1",
                                java.util.Collections.singletonList(
                                        new RootfsManifest.Entry(
                                                "bin",
                                                RootfsManifest.Type.DIRECTORY,
                                                0,
                                                null,
                                                0,
                                                null,
                                                null
                                        )
                                )
                        ),
                        false
                );
                throw new AssertionError("running runtime must block rootfs installation");
            } catch (IllegalStateException expected) {
                assertTrue(expected.getMessage().contains("停止"));
            }
        } finally {
            delete(root);
        }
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

    private static byte[] manifest() throws Exception {
        byte[] bytes = bytes("dash");
        String sha256 = sha256(bytes);
        String json = "{\"schema\":1,\"status\":\"rootfs asset package; Android execution not tested\","
                + "\"version\":\"debian-bookworm-20250101\","
                + "\"architecture\":\"arm64\",\"rootfs\":{"
                + "\"bin\":{\"type\":\"directory\"},"
                + "\"bin/dash\":{\"type\":\"file\",\"asset\":\"rootfs/bin/dash\","
                + "\"bytes\":4,\"mode\":493,\"sha256\":\"" + sha256 + "\"},"
                + "\"bin/sh\":{\"type\":\"symlink\",\"target\":\"dash\"}},"
                + "\"guest\":{\"probe-runtime.sh\":{\"type\":\"file\","
                + "\"asset\":\"guest/probe-runtime.sh\",\"bytes\":4,\"mode\":493,"
                + "\"sha256\":\"" + sha256(bytes) + "\"}}}";
        return json.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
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
