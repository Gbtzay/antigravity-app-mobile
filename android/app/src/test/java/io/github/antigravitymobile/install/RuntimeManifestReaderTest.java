package io.github.antigravitymobile.install;

import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public final class RuntimeManifestReaderTest {
    @Test
    public void readsRuntimeEntriesAndInstallsThem() throws Exception {
        File root = Files.createTempDirectory("runtime-package").toFile();
        try {
            File source = new File(root, "runtime");
            write(new File(source, "arm64-v8a/libproot.so"), "proot");
            File manifest = new File(root, "manifest.json");
            write(manifest, "{"
                    + "\"schema\":1,"
                    + "\"collection\":{\"runtime\":{"
                    + "\"arm64-v8a/libproot.so\":{"
                    + "\"bytes\":5,"
                    + "\"sha256\":\"5f611c8065f8477a000ba04f664286df6e5743472dad634026d0d7e5f0ac7e51\""
                    + "}}}}");

            ArtifactManifest parsed = RuntimeManifestReader.read(manifest, "runtime-v1");
            assertEquals("runtime-v1", parsed.version());
            assertEquals(1, parsed.entries().size());
            assertEquals("arm64-v8a/libproot.so", parsed.entries().get(0).path());

            AppLayout layout = new AppLayout(new File(root, "app"));
            RuntimeInstaller.InstallResult result =
                    new RuntimePackageInstaller(layout).install(
                            source,
                            manifest,
                            "runtime-v1",
                            true
                    );

            assertEquals(RuntimeInstaller.InstallResult.COMMITTED, result);
            assertEquals(
                    "proot",
                    new String(
                            Files.readAllBytes(
                                    new File(
                                            layout.currentVersionDirectory(),
                                            "arm64-v8a/libproot.so"
                                    ).toPath()
                            ),
                            StandardCharsets.UTF_8
                    )
            );
        } finally {
            delete(root);
        }
    }

    @Test
    public void rejectsDuplicateRuntimeKeys() throws Exception {
        File root = Files.createTempDirectory("runtime-manifest").toFile();
        try {
            File manifest = new File(root, "manifest.json");
            write(manifest, "{"
                    + "\"collection\":{\"runtime\":{"
                    + "\"arm64-v8a/a\":{\"bytes\":1,\"sha256\":\""
                    + repeat("00", 32)
                    + "\"},"
                    + "\"arm64-v8a/a\":{\"bytes\":1,\"sha256\":\""
                    + repeat("00", 32)
                    + "\"}"
                    + "}}}");
            try {
                RuntimeManifestReader.read(manifest, "runtime-v1");
                fail("重复清单键必须拒绝");
            } catch (java.io.IOException expected) {
                assertTrue(expected.getMessage().contains("重复"));
            }
        } finally {
            delete(root);
        }
    }

    @Test
    public void rejectsMissingRuntimeCollection() throws Exception {
        File root = Files.createTempDirectory("runtime-manifest").toFile();
        try {
            File manifest = new File(root, "manifest.json");
            write(manifest, "{\"collection\":{\"x\":{}}}");
            try {
                RuntimeManifestReader.read(manifest, "runtime-v1");
                fail("缺少 runtime 集合必须拒绝");
            } catch (java.io.IOException expected) {
                assertTrue(expected.getMessage().contains("runtime"));
            }
        } finally {
            delete(root);
        }
    }

    @Test
    public void rejectsTrailingJsonAndPathTraversal() throws Exception {
        File root = Files.createTempDirectory("runtime-manifest").toFile();
        try {
            File manifest = new File(root, "manifest.json");
            write(manifest, "{"
                    + "\"collection\":{\"runtime\":{"
                    + "\"../escape\":{\"bytes\":1,\"sha256\":\""
                    + repeat("00", 32)
                    + "\"}"
                    + "}}} trailing");
            try {
                RuntimeManifestReader.read(manifest, "runtime-v1");
                fail("非法 JSON 或路径必须拒绝");
            } catch (java.io.IOException expected) {
                assertTrue(expected.getMessage().contains("JSON")
                        || expected.getMessage().contains("路径"));
            }
        } finally {
            delete(root);
        }
    }

    private static String repeat(String value, int count) {
        StringBuilder result = new StringBuilder(value.length() * count);
        for (int index = 0; index < count; index++) {
            result.append(value);
        }
        return result.toString();
    }

    private static void write(File file, String value) throws Exception {
        File parent = file.getParentFile();
        if (parent != null && !parent.mkdirs() && !parent.isDirectory()) {
            throw new IllegalStateException("cannot create " + parent);
        }
        Files.write(file.toPath(), value.getBytes(StandardCharsets.UTF_8));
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
