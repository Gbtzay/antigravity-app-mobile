package io.github.antigravitymobile.display;

import java.nio.charset.StandardCharsets;

/**
 * Explicit user-triggered clipboard payload boundary.
 *
 * <p>Background clipboard polling is deliberately disabled in the X11 host.
 * Text is only transferred when the user triggers a paste action.</p>
 */
public final class ClipboardBridge {
    public static final int MAX_PASTE_BYTES = 64 * 1024;

    private ClipboardBridge() {
    }

    /**
     * Normalizes line endings, removes NUL bytes, and encodes a bounded UTF-8
     * payload suitable for {@code LorieView.sendTextEvent}.
     *
     * @return UTF-8 bytes to send, or {@code null} when nothing remains to send.
     */
    public static byte[] preparePasteBytes(CharSequence rawText) {
        if (rawText == null || rawText.length() == 0) {
            return null;
        }
        String normalized = rawText.toString()
                .replace("\r\n", "\n")
                .replace('\r', '\n')
                .replace("\0", "");
        if (normalized.isEmpty()) {
            return null;
        }
        byte[] bytes = normalized.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= MAX_PASTE_BYTES) {
            return bytes;
        }
        // Truncate cleanly on a UTF-8 character boundary.
        int limit = MAX_PASTE_BYTES;
        while (limit > 0 && (bytes[limit] & 0xC0) == 0x80) {
            limit--;
        }
        if (limit == 0) {
            return null;
        }
        byte[] bounded = new byte[limit];
        System.arraycopy(bytes, 0, bounded, 0, limit);
        return bounded;
    }
}
