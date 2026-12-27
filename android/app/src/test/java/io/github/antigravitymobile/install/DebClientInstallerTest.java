package io.github.antigravitymobile.install;

import org.apache.commons.compress.archivers.ar.ArArchiveEntry;
import org.apache.commons.compress.archivers.ar.ArArchiveOutputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.tukaani.xz.LZMA2Options;
import org.tukaani.xz.XZOutputStream;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public final class DebClientInstallerTest {
    @Rule
    public final TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void installsValidArm64DebAndPreservesPreviousVersion() throws Exception {
        AppLayout layout = new AppLayout(temp.newFolder("antigravity"));
        layout.ensureDirectories();

        // Seed an older client version so we verify rollback directory preservation.
        File oldDir = new File(layout.clientVersionsDirectory(), "2.35.2-deb/Antigravity-arm64");
        assertTrue(oldDir.mkdirs());
        Files.write(new File(oldDir, "antigravity").toPath(), "old".getBytes(StandardCharsets.UTF_8));
        Files.write(layout.currentClientPointer().toPath(), "2.35.2-deb\n".getBytes(StandardCharsets.UTF_8));

        Map<String, byte[]> dataFiles = new LinkedHashMap<>();
        dataFiles.put("./opt/Antigravity/antigravity", "#!/bin/sh\necho 2.38.0\n".getBytes(StandardCharsets.UTF_8));
        dataFiles.put("./opt/Antigravity/resources/package-type", "deb".getBytes(StandardCharsets.UTF_8));
        dataFiles.put("./usr/share/applications/antigravity.desktop", "[Desktop Entry]\n".getBytes(StandardCharsets.UTF_8));

        File debFile = temp.newFile("Antigravity.deb");
        writeSyntheticDeb(
                debFile,
                "Package: antigravity\nVersion: 2.38.0\nArchitecture: arm64\n",
                dataFiles
        );

        File updateInfo = temp.newFile("update-info.json");
        String sha512 = sha512Base64(Files.readAllBytes(debFile.toPath()));
        Files.write(
                updateInfo.toPath(),
                ("{\"fileName\":\"Antigravity.deb\",\"sha512\":\"" + sha512 + "\",\"isAdminRightsRequired\":false}")
                        .getBytes(StandardCharsets.UTF_8)
        );

        DebClientInstaller installer = new DebClientInstaller(layout);
        DebClientInstaller.InstallResult result = installer.installPendingDeb(debFile, updateInfo);

        assertEquals("2.38.0-deb", result.version());
        assertEquals("2.38.0", result.debVersion());
        assertEquals(2, result.filesExtracted());
        assertEquals("2.38.0-deb", layout.currentClientVersion());

        File installedBin = new File(layout.currentClientDirectory(), "Antigravity-arm64/antigravity");
        assertTrue(installedBin.isFile());
        assertTrue(installedBin.canExecute());
        assertEquals(
                "deb",
                new String(
                        Files.readAllBytes(
                                new File(layout.currentClientDirectory(), "Antigravity-arm64/resources/package-type").toPath()
                        ),
                        StandardCharsets.UTF_8
                )
        );
        // Old version must remain intact for rollback.
        assertTrue(new File(oldDir, "antigravity").isFile());
    }

    @Test
    public void rejectsCorruptedSha512WithoutChangingCurrentPointer() throws Exception {
        AppLayout layout = new AppLayout(temp.newFolder("antigravity"));
        layout.ensureDirectories();
        Files.write(layout.currentClientPointer().toPath(), "2.35.2-deb\n".getBytes(StandardCharsets.UTF_8));

        Map<String, byte[]> dataFiles = new LinkedHashMap<>();
        dataFiles.put("./opt/Antigravity/antigravity", "bin".getBytes(StandardCharsets.UTF_8));
        File debFile = temp.newFile("Antigravity.deb");
        writeSyntheticDeb(
                debFile,
                "Package: antigravity\nVersion: 2.38.0\nArchitecture: arm64\n",
                dataFiles
        );

        File updateInfo = temp.newFile("update-info.json");
        Files.write(
                updateInfo.toPath(),
                "{\"fileName\":\"Antigravity.deb\",\"sha512\":\"AAAA\"}".getBytes(StandardCharsets.UTF_8)
        );

        DebClientInstaller installer = new DebClientInstaller(layout);
        try {
            installer.installPendingDeb(debFile, updateInfo);
            fail("Expected SHA-512 mismatch to fail");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("SHA-512"));
        }
        assertEquals("2.35.2-deb", layout.currentClientVersion());
    }

    @Test
    public void rejectsWrongArchitectureAndLeavesCurrentPointerUntouched() throws Exception {
        AppLayout layout = new AppLayout(temp.newFolder("antigravity"));
        layout.ensureDirectories();
        Files.write(layout.currentClientPointer().toPath(), "2.35.2-deb\n".getBytes(StandardCharsets.UTF_8));

        Map<String, byte[]> dataFiles = new LinkedHashMap<>();
        dataFiles.put("./opt/Antigravity/antigravity", "bin".getBytes(StandardCharsets.UTF_8));
        File debFile = temp.newFile("Antigravity-amd64.deb");
        writeSyntheticDeb(
                debFile,
                "Package: antigravity\nVersion: 2.38.0\nArchitecture: amd64\n",
                dataFiles
        );

        DebClientInstaller installer = new DebClientInstaller(layout);
        try {
            installer.installPendingDeb(debFile, null);
            fail("Expected wrong architecture to fail");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("架构"));
        }
        assertEquals("2.35.2-deb", layout.currentClientVersion());
    }

    private static void writeSyntheticDeb(
            File target,
            String controlContent,
            Map<String, byte[]> dataFiles
    ) throws IOException {
        byte[] debianBinary = "2.0\n".getBytes(StandardCharsets.UTF_8);
        Map<String, byte[]> controlFiles = new LinkedHashMap<>();
        controlFiles.put("./control", controlContent.getBytes(StandardCharsets.UTF_8));
        byte[] controlTarXz = buildTarXz(controlFiles);
        byte[] dataTarXz = buildTarXz(dataFiles);

        try (ArArchiveOutputStream ar = new ArArchiveOutputStream(new FileOutputStream(target))) {
            putArEntry(ar, "debian-binary/", debianBinary);
            putArEntry(ar, "control.tar.xz/", controlTarXz);
            putArEntry(ar, "data.tar.xz/", dataTarXz);
        }
    }

    private static void putArEntry(ArArchiveOutputStream ar, String name, byte[] data)
            throws IOException {
        ArArchiveEntry entry = new ArArchiveEntry(name, data.length);
        ar.putArchiveEntry(entry);
        ar.write(data);
        ar.closeArchiveEntry();
    }

    private static byte[] buildTarXz(Map<String, byte[]> files) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (XZOutputStream xz = new XZOutputStream(out, new LZMA2Options(1));
             TarArchiveOutputStream tar = new TarArchiveOutputStream(xz)) {
            tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX);
            for (Map.Entry<String, byte[]> item : files.entrySet()) {
                TarArchiveEntry entry = new TarArchiveEntry(item.getKey());
                entry.setSize(item.getValue().length);
                entry.setMode(item.getKey().endsWith("/antigravity") ? 0755 : 0644);
                tar.putArchiveEntry(entry);
                tar.write(item.getValue());
                tar.closeArchiveEntry();
            }
        }
        return out.toByteArray();
    }

    private static String sha512Base64(byte[] data) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-512");
        return Base64.getEncoder().encodeToString(digest.digest(data));
    }
}
