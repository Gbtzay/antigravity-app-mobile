package io.github.antigravitymobile.install;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public final class RootfsManifestReaderTest {
    @Test
    public void readsFilesDirectoriesAndGuestSymlinks() throws Exception {
        byte[] content = manifest();

        RootfsManifest manifest = RootfsManifestReader.read(
                new ByteArrayInputStream(content),
                "debian-bookworm-20250101"
        );

        assertEquals("debian-bookworm-20250101", manifest.version());
        assertEquals(4, manifest.entries().size());
        assertEquals(RootfsManifest.Type.DIRECTORY, manifest.entries().get(0).type());
        assertEquals(RootfsManifest.Type.FILE, manifest.entries().get(1).type());
        assertEquals(RootfsManifest.Type.SYMLINK, manifest.entries().get(2).type());
        assertEquals("dash", manifest.entries().get(2).target());
        assertEquals("guest/probe-runtime.sh", manifest.entries().get(3).path());
    }

    @Test
    public void acceptsPercentEncodedNonAsciiAndSpecialAssetPaths() throws Exception {
        byte[] bytes = "cert".getBytes(StandardCharsets.UTF_8);
        String sha256 = sha256(bytes);
        String nonAsciiPath = "usr/share/ca-certificates/NetLock_Arany_=Class_Gold=_F\u0151tan\u00fas\u00edtv\u00e1ny.crt";
        String nonAsciiAsset = "rootfs/usr/share/ca-certificates/NetLock_Arany_=Class_Gold=_F%C5%91tan%C3%BAs%C3%ADtv%C3%A1ny.crt";
        String specialGzPath = "usr/share/doc/pkg:arm64/README 1.gz";
        String specialGzAsset = "rootfs/usr/share/doc/pkg%3Aarm64/README%201.gz.antigravity-gzip";
        String content = "{\"schema\":1,\"status\":\"rootfs asset package; Android execution not tested\","
                + "\"version\":\"debian-bookworm-20250101-client\",\"architecture\":\"arm64\","
                + "\"rootfs\":{"
                + "\"" + nonAsciiPath + "\":{\"type\":\"file\",\"asset\":\"" + nonAsciiAsset + "\","
                + "\"bytes\":4,\"mode\":420,\"sha256\":\"" + sha256 + "\"},"
                + "\"" + specialGzPath + "\":{\"type\":\"file\",\"asset\":\"" + specialGzAsset + "\","
                + "\"bytes\":4,\"mode\":420,\"sha256\":\"" + sha256 + "\"}}}";

        RootfsManifest manifest = RootfsManifestReader.read(
                new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8)),
                null
        );

        assertEquals("debian-bookworm-20250101-client", manifest.version());
        assertEquals(2, manifest.entries().size());
        assertEquals(nonAsciiPath, manifest.entries().get(0).path());
        assertEquals(nonAsciiAsset, manifest.entries().get(0).asset());
        assertEquals(specialGzPath, manifest.entries().get(1).path());
        assertEquals(specialGzAsset, manifest.entries().get(1).asset());
    }

    @Test
    public void rejectsUnencodedNonAsciiAssetPath() throws Exception {
        byte[] bytes = "cert".getBytes(StandardCharsets.UTF_8);
        String sha256 = sha256(bytes);
        String nonAsciiPath = "usr/share/ca-certificates/F\u0151tan.crt";
        String content = "{\"schema\":1,\"status\":\"rootfs asset package; Android execution not tested\","
                + "\"version\":\"v1\",\"architecture\":\"arm64\","
                + "\"rootfs\":{"
                + "\"" + nonAsciiPath + "\":{\"type\":\"file\",\"asset\":\"rootfs/" + nonAsciiPath + "\","
                + "\"bytes\":4,\"mode\":420,\"sha256\":\"" + sha256 + "\"}}}";
        try {
            RootfsManifestReader.read(
                    new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8)),
                    "v1"
            );
            fail("unencoded non-ASCII asset path must be rejected");
        } catch (java.io.IOException expected) {
            assertTrue(expected.getMessage().contains("字段非法"));
        }
    }

    @Test
    public void rejectsSymlinkThatEscapesGuestRoot() throws Exception {
        String content = "{\"schema\":1,\"status\":\"rootfs asset package; Android execution not tested\","
                + "\"version\":\"v1\",\"architecture\":\"arm64\","
                + "\"rootfs\":{\"bin/sh\":{\"type\":\"symlink\",\"target\":\"../../host\"}}}";
        try {
            RootfsManifestReader.read(
                    new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8)),
                    "v1"
            );
            fail("rootfs link escape must be rejected");
        } catch (java.io.IOException expected) {
            assertTrue(expected.getMessage().contains("字段非法"));
        }
    }

    private static byte[] manifest() throws Exception {
        byte[] bytes = "dash".getBytes(StandardCharsets.UTF_8);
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

    private static String sha256(byte[] value) throws Exception {
        byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(value);
        StringBuilder result = new StringBuilder();
        for (byte item : digest) {
            result.append(String.format("%02x", item & 0xff));
        }
        return result.toString();
    }
}
