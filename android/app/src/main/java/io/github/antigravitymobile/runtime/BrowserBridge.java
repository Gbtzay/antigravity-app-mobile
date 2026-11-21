package io.github.antigravitymobile.runtime;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Locale;

/**
 * Pure-Java validation and request reader for guest-to-Android browser handoff.
 *
 * <p>Only {@code https://} URLs and loopback {@code http://127.0.0.1} /
 * {@code http://localhost} URLs are permitted so the guest cannot invoke
 * arbitrary Android intents, {@code file://}, or {@code javascript:} URIs.</p>
 */
public final class BrowserBridge {
    public static final int MAX_URL_BYTES = 8 * 1024;
    public static final String REQUEST_FILE_NAME = "open-url.req";

    private BrowserBridge() {
    }

    public static String validateExternalUrl(String rawUrl) {
        if (rawUrl == null) {
            return null;
        }
        String trimmed = rawUrl.trim();
        if (trimmed.isEmpty() || trimmed.length() > MAX_URL_BYTES) {
            return null;
        }
        for (int index = 0; index < trimmed.length(); index++) {
            char ch = trimmed.charAt(index);
            if (ch <= 0x1f || ch == 0x7f) {
                return null;
            }
        }
        URI uri;
        try {
            uri = new URI(trimmed);
        } catch (URISyntaxException invalid) {
            return null;
        }
        String scheme = uri.getScheme();
        if (scheme == null) {
            return null;
        }
        String normalizedScheme = scheme.toLowerCase(Locale.ROOT);
        String host = uri.getHost();
        if (host == null || host.isEmpty()) {
            return null;
        }
        if ("https".equals(normalizedScheme)) {
            return trimmed;
        }
        if ("http".equals(normalizedScheme)) {
            String normalizedHost = host.toLowerCase(Locale.ROOT);
            if ("127.0.0.1".equals(normalizedHost) || "localhost".equals(normalizedHost)) {
                return trimmed;
            }
        }
        return null;
    }

    /**
     * Reads and consumes a pending browser-open request file if present.
     *
     * @return a validated URL, or {@code null} when no valid request is pending.
     */
    public static String consumePendingRequest(File bridgeDirectory) {
        if (bridgeDirectory == null || !bridgeDirectory.isDirectory()) {
            return null;
        }
        File requestFile = new File(bridgeDirectory, REQUEST_FILE_NAME);
        if (!requestFile.isFile()) {
            return null;
        }
        try {
            long length = requestFile.length();
            if (length <= 0L || length > MAX_URL_BYTES) {
                return null;
            }
            String content = new String(
                    Files.readAllBytes(requestFile.toPath()),
                    StandardCharsets.UTF_8
            );
            return validateExternalUrl(content);
        } catch (IOException ignored) {
            return null;
        } finally {
            // Always remove consumed or malformed request files so they never loop.
            //noinspection ResultOfMethodCallIgnored
            requestFile.delete();
        }
    }
}
