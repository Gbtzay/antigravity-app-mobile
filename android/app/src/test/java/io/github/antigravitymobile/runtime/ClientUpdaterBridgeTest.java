package io.github.antigravitymobile.runtime;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;

public final class ClientUpdaterBridgeTest {
    @Rule
    public final TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void allowsPendingDebPathsAndBareDebNames() {
        assertEquals(
                "Antigravity.deb",
                ClientUpdaterBridge.validateDebFileName(
                        "  /tmp/cache/antigravity-updater/pending/Antigravity.deb\n"
                )
        );
        assertEquals(
                "Antigravity-2.38.0_arm64.deb",
                ClientUpdaterBridge.validateDebFileName("Antigravity-2.38.0_arm64.deb")
        );
    }

    @Test
    public void rejectsTraversalArbitraryPathsAndNonDebFiles() {
        assertNull(ClientUpdaterBridge.validateDebFileName("/etc/passwd"));
        assertNull(ClientUpdaterBridge.validateDebFileName("/tmp/other/Antigravity.deb"));
        assertNull(ClientUpdaterBridge.validateDebFileName(
                "/tmp/cache/antigravity-updater/pending/../Antigravity.deb"
        ));
        assertNull(ClientUpdaterBridge.validateDebFileName(
                "/tmp/cache/antigravity-updater/pending/sub/Antigravity.deb"
        ));
        assertNull(ClientUpdaterBridge.validateDebFileName("Antigravity.sh"));
        assertNull(ClientUpdaterBridge.validateDebFileName("Antigravity.deb\nrm -rf /"));
        assertNull(ClientUpdaterBridge.validateDebFileName(""));
        assertNull(ClientUpdaterBridge.validateDebFileName(null));
    }

    @Test
    public void consumesAndDeletesPendingRequestFile() throws Exception {
        File dir = temp.newFolder("updater-bridge");
        File req = new File(dir, ClientUpdaterBridge.REQUEST_FILE_NAME);
        Files.write(
                req.toPath(),
                "/tmp/cache/antigravity-updater/pending/Antigravity.deb\n"
                        .getBytes(StandardCharsets.UTF_8)
        );

        String fileName = ClientUpdaterBridge.consumePendingRequest(dir);

        assertEquals("Antigravity.deb", fileName);
        assertFalse(req.exists());
        assertNull(ClientUpdaterBridge.consumePendingRequest(dir));
    }
}
