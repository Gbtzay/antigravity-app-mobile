package io.github.antigravitymobile.display;

import org.junit.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public final class ClipboardBridgeTest {
    @Test
    public void returnsNullForEmptyOrNulOnlyClipboard() {
        assertNull(ClipboardBridge.preparePasteBytes(null));
        assertNull(ClipboardBridge.preparePasteBytes(""));
        assertNull(ClipboardBridge.preparePasteBytes("\0\0"));
    }

    @Test
    public void normalizesLineEndingsAndPreservesChineseUtf8() {
        byte[] result = ClipboardBridge.preparePasteBytes("第一行\r\n第二行\r第三行\0");
        assertNotNull(result);
        assertEquals("第一行\n第二行\n第三行", new String(result, StandardCharsets.UTF_8));
    }

    @Test
    public void truncatesOversizedUtf8OnValidCharacterBoundary() {
        StringBuilder large = new StringBuilder();
        for (int index = 0; index < 30_000; index++) {
            large.append("中");
        }
        byte[] result = ClipboardBridge.preparePasteBytes(large);
        assertNotNull(result);
        assertTrue(result.length <= ClipboardBridge.MAX_PASTE_BYTES);
        assertEquals(0, result.length % 3);
        String decoded = new String(result, StandardCharsets.UTF_8);
        assertTrue(decoded.startsWith("中中中"));
        assertTrue(decoded.endsWith("中"));
    }
}
