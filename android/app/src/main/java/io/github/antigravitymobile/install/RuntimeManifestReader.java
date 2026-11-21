package io.github.antigravitymobile.install;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads the small JSON manifest emitted by the native runtime collector.
 *
 * <p>This parser intentionally accepts only the JSON types needed by the
 * runtime manifest and rejects duplicate keys. It keeps the Android install
 * transaction independent of a third-party JSON library.</p>
 */
public final class RuntimeManifestReader {
    private static final int MAX_MANIFEST_BYTES = 4 * 1024 * 1024;

    private RuntimeManifestReader() {
    }

    public static ArtifactManifest read(File manifestFile, String version) throws IOException {
        if (manifestFile == null || !manifestFile.isFile()) {
            throw new IOException("运行环境清单不存在");
        }
        long bytes = manifestFile.length();
        if (bytes > MAX_MANIFEST_BYTES) {
            throw new IOException("运行环境清单过大");
        }
        try (InputStream input = Files.newInputStream(manifestFile.toPath())) {
            return read(input, version);
        }
    }

    public static ArtifactManifest read(InputStream input, String version) throws IOException {
        if (input == null) {
            throw new IOException("运行环境清单输入为空");
        }
        byte[] content = readAtMost(input, MAX_MANIFEST_BYTES);
        if (content.length > MAX_MANIFEST_BYTES) {
            throw new IOException("运行环境清单过大");
        }
        try {
            Object root = new JsonParser(new String(content, StandardCharsets.UTF_8)).parse();
            Map<String, Object> rootObject = object(root, "根对象");
            Map<String, Object> collection = object(rootObject.get("collection"), "collection");
            Map<String, Object> runtime = object(collection.get("runtime"), "runtime");
            if (runtime.isEmpty()) {
                throw new IOException("运行环境清单 runtime 为空");
            }

            List<ArtifactManifest.Entry> entries = new ArrayList<>();
            for (Map.Entry<String, Object> item : runtime.entrySet()) {
                Map<String, Object> metadata = object(item.getValue(), item.getKey());
                long entryBytes = integer(metadata.get("bytes"), item.getKey() + ".bytes");
                String sha256 = string(metadata.get("sha256"), item.getKey() + ".sha256");
                entries.add(new ArtifactManifest.Entry(item.getKey(), entryBytes, sha256));
            }
            return new ArtifactManifest(version, entries);
        } catch (IllegalArgumentException invalid) {
            throw new IOException("运行环境清单字段非法", invalid);
        }
    }

    private static byte[] readAtMost(InputStream input, int maxBytes) throws IOException {
        java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream();
        byte[] buffer = new byte[8 * 1024];
        int total = 0;
        int read;
        while ((read = input.read(buffer)) != -1) {
            if (read > maxBytes - total) {
                throw new IOException("运行环境清单过大");
            }
            output.write(buffer, 0, read);
            total += read;
        }
        return output.toByteArray();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(Object value, String label) throws IOException {
        if (!(value instanceof Map)) {
            throw new IOException("运行环境清单缺少对象: " + label);
        }
        return (Map<String, Object>) value;
    }

    private static String string(Object value, String label) throws IOException {
        if (!(value instanceof String)) {
            throw new IOException("运行环境清单缺少字符串: " + label);
        }
        return (String) value;
    }

    private static long integer(Object value, String label) throws IOException {
        if (!(value instanceof Long) || ((Long) value) < 0L) {
            throw new IOException("运行环境清单缺少非负整数: " + label);
        }
        return (Long) value;
    }

    static final class JsonParser {
        private final String input;
        private int position;

        JsonParser(String input) {
            this.input = input;
        }

        Object parse() throws IOException {
            skipWhitespace();
            Object value = parseValue();
            skipWhitespace();
            if (position != input.length()) {
                throw error("JSON 后存在多余内容");
            }
            return value;
        }

        private Object parseValue() throws IOException {
            skipWhitespace();
            if (position >= input.length()) {
                throw error("JSON 值缺失");
            }
            char current = input.charAt(position);
            if (current == '{') {
                return parseObject();
            }
            if (current == '[') {
                return parseArray();
            }
            if (current == '"') {
                return parseString();
            }
            if (current == 't') {
                consumeLiteral("true");
                return Boolean.TRUE;
            }
            if (current == 'f') {
                consumeLiteral("false");
                return Boolean.FALSE;
            }
            if (current == 'n') {
                consumeLiteral("null");
                return null;
            }
            if (current == '-' || (current >= '0' && current <= '9')) {
                return parseInteger();
            }
            throw error("未知 JSON 值");
        }

        private Map<String, Object> parseObject() throws IOException {
            expect('{');
            Map<String, Object> result = new LinkedHashMap<>();
            skipWhitespace();
            if (consumeIf('}')) {
                return result;
            }
            while (true) {
                skipWhitespace();
                if (position >= input.length() || input.charAt(position) != '"') {
                    throw error("对象键必须是字符串");
                }
                String key = parseString();
                if (result.containsKey(key)) {
                    throw error("JSON 对象存在重复键: " + key);
                }
                skipWhitespace();
                expect(':');
                Object value = parseValue();
                result.put(key, value);
                skipWhitespace();
                if (consumeIf('}')) {
                    return result;
                }
                expect(',');
            }
        }

        private List<Object> parseArray() throws IOException {
            expect('[');
            List<Object> result = new ArrayList<>();
            skipWhitespace();
            if (consumeIf(']')) {
                return result;
            }
            while (true) {
                result.add(parseValue());
                skipWhitespace();
                if (consumeIf(']')) {
                    return result;
                }
                expect(',');
            }
        }

        private String parseString() throws IOException {
            expect('"');
            StringBuilder result = new StringBuilder();
            while (position < input.length()) {
                char current = input.charAt(position++);
                if (current == '"') {
                    return result.toString();
                }
                if (current < 0x20) {
                    throw error("字符串包含控制字符");
                }
                if (current != '\\') {
                    result.append(current);
                    continue;
                }
                if (position >= input.length()) {
                    throw error("字符串转义不完整");
                }
                char escaped = input.charAt(position++);
                switch (escaped) {
                    case '"':
                    case '\\':
                    case '/':
                        result.append(escaped);
                        break;
                    case 'b':
                        result.append('\b');
                        break;
                    case 'f':
                        result.append('\f');
                        break;
                    case 'n':
                        result.append('\n');
                        break;
                    case 'r':
                        result.append('\r');
                        break;
                    case 't':
                        result.append('\t');
                        break;
                    case 'u':
                        result.append(parseUnicode());
                        break;
                    default:
                        throw error("未知字符串转义");
                }
            }
            throw error("字符串没有结束引号");
        }

        private char parseUnicode() throws IOException {
            if (position + 4 > input.length()) {
                throw error("Unicode 转义不完整");
            }
            int value = 0;
            for (int index = 0; index < 4; index++) {
                int digit = Character.digit(input.charAt(position++), 16);
                if (digit < 0) {
                    throw error("Unicode 转义非法");
                }
                value = (value << 4) | digit;
            }
            return (char) value;
        }

        private Long parseInteger() throws IOException {
            int start = position;
            if (consumeIf('-')) {
                if (position >= input.length()) {
                    throw error("数字不完整");
                }
            }
            if (consumeIf('0')) {
                if (position < input.length()
                        && Character.isDigit(input.charAt(position))) {
                    throw error("数字不能有前导零");
                }
            } else {
                if (position >= input.length()
                        || !isDigitOneToNine(input.charAt(position))) {
                    throw error("数字格式非法");
                }
                while (position < input.length()
                        && Character.isDigit(input.charAt(position))) {
                    position++;
                }
            }
            if (position < input.length()
                    && (input.charAt(position) == '.'
                    || input.charAt(position) == 'e'
                    || input.charAt(position) == 'E')) {
                throw error("运行环境清单只允许整数");
            }
            try {
                return Long.parseLong(input.substring(start, position));
            } catch (NumberFormatException invalid) {
                throw error("数字超出范围");
            }
        }

        private boolean isDigitOneToNine(char value) {
            return value >= '1' && value <= '9';
        }

        private void consumeLiteral(String literal) throws IOException {
            if (!input.regionMatches(position, literal, 0, literal.length())) {
                throw error("JSON 字面量非法");
            }
            position += literal.length();
        }

        private void skipWhitespace() {
            while (position < input.length()) {
                char current = input.charAt(position);
                if (current != ' ' && current != '\n' && current != '\r' && current != '\t') {
                    return;
                }
                position++;
            }
        }

        private void expect(char expected) throws IOException {
            if (position >= input.length() || input.charAt(position) != expected) {
                throw error("JSON 缺少字符: " + expected);
            }
            position++;
        }

        private boolean consumeIf(char expected) {
            if (position < input.length() && input.charAt(position) == expected) {
                position++;
                return true;
            }
            return false;
        }

        private IOException error(String message) {
            return new IOException(message + "，位置=" + position);
        }
    }
}
