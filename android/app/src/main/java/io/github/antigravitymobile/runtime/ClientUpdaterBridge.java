package io.github.antigravitymobile.runtime;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.regex.Pattern;

/**
 * Pure-Java validation and request reader for guest-to-Android client update
 * handoff.
 *
 * <p>Only single-segment {@code .deb} filenames under
 * {@code /tmp/cache/antigravity-updater/pending/} are permitted so the guest
 * cannot ask the Android host to read arbitrary paths.</p>
 */
public final class ClientUpdaterBridge {
    public static final int MAX_REQUEST_BYTES = 1024;
    public static final String REQUEST_FILE_NAME = "install-deb.req";
    public static final String GUEST_PENDING_PREFIX = "/tmp/cache/antigravity-updater/pending/";

    private static final Pattern SAFE_DEB_NAME =
            Pattern.compile("^[A-Za-z0-9._-]+\\.deb$");

    private ClientUpdaterBridge() {
    }

    /**
     * Validates a raw guest update request and returns the safe bare
     * {@code .deb} filename, or {@code null} if invalid.
     */
    public static String validateDebFileName(String rawRequest) {
        if (rawRequest == null) {
            return null;
        }
        String trimmed = rawRequest.trim();
        if (trimmed.isEmpty() || trimmed.length() > MAX_REQUEST_BYTES) {
            return null;
        }
        for (int index = 0; index < trimmed.length(); index++) {
            char ch = trimmed.charAt(index);
            if (ch <= 0x1f || ch == 0x7f) {
                return null;
            }
        }
        String candidate = trimmed;
        if (candidate.startsWith(GUEST_PENDING_PREFIX)) {
            candidate = candidate.substring(GUEST_PENDING_PREFIX.length());
        }
        if (candidate.contains("/") || candidate.contains("\\") || candidate.contains("..")) {
            return null;
        }
        if (!SAFE_DEB_NAME.matcher(candidate).matches()) {
            return null;
        }
        return candidate;
    }

    /**
     * Reads and consumes a pending client update request file if present.
     *
     * @return a validated bare {@code .deb} filename, or {@code null} when no
     *         valid request is pending.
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
            if (length <= 0L || length > MAX_REQUEST_BYTES) {
                return null;
            }
            String content = new String(
                    Files.readAllBytes(requestFile.toPath()),
                    StandardCharsets.UTF_8
            );
            return validateDebFileName(content);
        } catch (IOException ignored) {
            return null;
        } finally {
            // Always remove consumed or malformed request files so they never loop.
            //noinspection ResultOfMethodCallIgnored
            requestFile.delete();
        }
    }
}
