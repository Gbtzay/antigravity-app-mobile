package io.github.antigravitymobile.install;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public final class RuntimeAssetExtractorTest {
    @Test
    public void extractsOnlyManifestEntries() throws Exception {
        File root = Files.createTempDirectory("runtime-assets").toFile();
        try {
            Map<String, byte[]> values = new HashMap<>();
            values.put("manifest.json", manifest("arm64-v8a/libproot.so", "proot"));
            values.put("runtime/arm64-v8a/libproot.so", bytes("proot"));
            values.put("runtime/unlisted.txt", bytes("ignore"));

            RuntimeAssetExtractor.ExtractedPackage result =
                    RuntimeAssetExtractor.extract(
                            source(values),
                            new File(root, "extracted"),
                            "runtime-v1"
                    );

            assertEquals(
                    "proot",
                    new String(
                            Files.readAllBytes(
                                    new File(
                                            result.runtimeRoot(),
                                            "arm64-v8a/libproot.so"
                                    ).toPath()
                            ),
                            StandardCharsets.UTF_8
                    )
            );
            assertTrue(!new File(result.runtimeRoot(), "unlisted.txt").exists());
        } finally {
            delete(root);
        }
    }

    @Test
    public void missingAssetFailsWithoutAcceptingPartialInput() throws Exception {
        File root = Files.createTempDirectory("runtime-assets").toFile();
        try {
            Map<String, byte[]> values = new HashMap<>();
            values.put("manifest.json", manifest("arm64-v8a/libproot.so", "proot"));
            try {
                RuntimeAssetExtractor.extract(
                        source(values),
                        new File(root, "extracted"),
                        "runtime-v1"
                );
                fail("缺少清单文件必须失败");
            } catch (java.io.IOException expected) {
                assertTrue(expected.getMessage().contains("资源不存在"));
            }
        } finally {
            delete(root);
        }
    }

    @Test
    public void refusesNonEmptyDestination() throws Exception {
        File root = Files.createTempDirectory("runtime-assets").toFile();
        try {
            File destination = new File(root, "extracted");
            destination.mkdirs();
            Files.write(new File(destination, "old").toPath(), bytes("old"));
            try {
                RuntimeAssetExtractor.extract(
                        source(new HashMap<String, byte[]>()),
                        destination,
                        "runtime-v1"
                );
                fail("非空解包目录必须失败");
            } catch (java.io.IOException expected) {
                assertTrue(expected.getMessage().contains("为空"));
            }
        } finally {
            delete(root);
        }
    }

    @Test
    public void packageInstallerCommitsAndCleansExtractionDirectory() throws Exception {
        File root = Files.createTempDirectory("runtime-assets").toFile();
        try {
            Map<String, byte[]> values = new HashMap<>();
            values.put("manifest.json", manifest("arm64-v8a/libproot.so", "proot"));
            values.put("runtime/arm64-v8a/libproot.so", bytes("proot"));
            AppLayout layout = new AppLayout(new File(root, "app"));

            RuntimeInstaller.InstallResult result =
                    new RuntimePackageInstaller(layout).installFromAssets(
                            source(values),
                            new File(root, "extract"),
                            "runtime-v1",
                            true
                    );

            assertEquals(RuntimeInstaller.InstallResult.COMMITTED, result);
            assertEquals("runtime-v1", layout.currentVersion());
            File[] extractionChildren = new File(root, "extract").listFiles();
            assertTrue(extractionChildren == null || extractionChildren.length == 0);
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

    private static byte[] manifest(String path, String content) throws Exception {
        String sha256 = sha256(bytes(content));
        return ("{\"collection\":{\"runtime\":{\""
                + path
                + "\":{\"bytes\":"
                + content.length()
                + ",\"sha256\":\""
                + sha256
                + "\"}}}}").getBytes(StandardCharsets.UTF_8);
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
