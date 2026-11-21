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

public final class BrowserBridgeTest {
    @Rule
    public final TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void allowsHttpsAndLoopbackHttpUrls() {
        assertEquals(
                "https://accounts.google.com/o/oauth2/v2/auth?client_id=abc",
                BrowserBridge.validateExternalUrl(
                        "  https://accounts.google.com/o/oauth2/v2/auth?client_id=abc\n"
                )
        );
        assertEquals(
                "http://127.0.0.1:39007/callback?code=ok",
                BrowserBridge.validateExternalUrl("http://127.0.0.1:39007/callback?code=ok")
        );
        assertEquals(
                "http://localhost:8080/login",
                BrowserBridge.validateExternalUrl("http://localhost:8080/login")
        );
    }

    @Test
    public void rejectsDangerousSchemesAndNonLoopbackHttp() {
        assertNull(BrowserBridge.validateExternalUrl("http://example.com/login"));
        assertNull(BrowserBridge.validateExternalUrl("file:///etc/passwd"));
        assertNull(BrowserBridge.validateExternalUrl("javascript:alert(1)"));
        assertNull(BrowserBridge.validateExternalUrl("intent://scan/#Intent;end"));
        assertNull(BrowserBridge.validateExternalUrl("https://accounts.google.com/\nfoo"));
        assertNull(BrowserBridge.validateExternalUrl(""));
        assertNull(BrowserBridge.validateExternalUrl(null));
    }

    @Test
    public void consumesAndDeletesPendingRequestFile() throws Exception {
        File dir = temp.newFolder("browser-bridge");
        File req = new File(dir, BrowserBridge.REQUEST_FILE_NAME);
        Files.write(
                req.toPath(),
                "https://accounts.google.com/o/oauth2/auth\n".getBytes(StandardCharsets.UTF_8)
        );

        String url = BrowserBridge.consumePendingRequest(dir);

        assertEquals("https://accounts.google.com/o/oauth2/auth", url);
        assertFalse(req.exists());
        assertNull(BrowserBridge.consumePendingRequest(dir));
    }
}
