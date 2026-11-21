package io.github.antigravitymobile.install;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Reads the host-generated rootfs asset manifest.
 */
public final class RootfsManifestReader {
    private static final int MAX_MANIFEST_BYTES = 16 * 1024 * 1024;

    private RootfsManifestReader() {
    }

    public static RootfsManifest read(InputStream input, String version) throws IOException {
        if (input == null) {
            throw new IOException("rootfs 清单输入为空");
        }
        byte[] content = readAtMost(input, MAX_MANIFEST_BYTES);
        try {
            Object parsed = new RuntimeManifestReader.JsonParser(
                    new String(content, StandardCharsets.UTF_8)
            ).parse();
            Map<String, Object> root = object(parsed, "根对象");
            String manifestVersion = string(root.get("version"), "version");
            if (version != null && !version.equals(manifestVersion)) {
                throw new IOException("rootfs 清单版本不匹配");
            }
            if (!string(root.get("status"), "status").startsWith("rootfs asset package")) {
                throw new IOException("rootfs 清单不是受审计的资产包");
            }
            if (integer(root.get("schema"), "schema") != 1L) {
                throw new IOException("不支持的 rootfs 清单版本");
            }
            if (!"arm64".equals(string(root.get("architecture"), "architecture"))) {
                throw new IOException("rootfs 清单架构不是 arm64");
            }
            Map<String, Object> rootfs = object(root.get("rootfs"), "rootfs");
            if (rootfs.isEmpty()) {
                throw new IOException("rootfs 清单为空");
            }
            List<RootfsManifest.Entry> entries = new ArrayList<>();
            for (Map.Entry<String, Object> item : rootfs.entrySet()) {
                String path = item.getKey();
                Map<String, Object> metadata = object(item.getValue(), path);
                String type = string(metadata.get("type"), path + ".type");
                if ("directory".equals(type)) {
                    entries.add(new RootfsManifest.Entry(
                            path,
                            RootfsManifest.Type.DIRECTORY,
                            0L,
                            null,
                            0,
                            null,
                            null
                    ));
                } else if ("symlink".equals(type)) {
                    entries.add(new RootfsManifest.Entry(
                            path,
                            RootfsManifest.Type.SYMLINK,
                            0L,
                            null,
                            0,
                            string(metadata.get("target"), path + ".target"),
                            null
                    ));
                } else if ("file".equals(type)) {
                    long bytes = integer(metadata.get("bytes"), path + ".bytes");
                    long mode = integer(metadata.get("mode"), path + ".mode");
                    if (mode > Integer.MAX_VALUE) {
                        throw new IOException("rootfs 文件权限超出范围: " + path);
                    }
                    entries.add(new RootfsManifest.Entry(
                            path,
                            RootfsManifest.Type.FILE,
                            bytes,
                            string(metadata.get("sha256"), path + ".sha256"),
                            (int) mode,
                            null,
                            string(metadata.get("asset"), path + ".asset")
                    ));
                } else {
                    throw new IOException("未知 rootfs 条目类型: " + path);
                }
            }
            Object guestValue = root.get("guest");
            Map<String, Object> guest = guestValue == null
                    ? Collections.emptyMap()
                    : object(guestValue, "guest");
            for (Map.Entry<String, Object> item : guest.entrySet()) {
                String guestPath = item.getKey();
                Map<String, Object> metadata = object(item.getValue(), guestPath);
                String type = string(metadata.get("type"), guestPath + ".type");
                if (!"file".equals(type)) {
                    throw new IOException("guest 资源必须是普通文件: " + guestPath);
                }
                long bytes = integer(metadata.get("bytes"), guestPath + ".bytes");
                long mode = integer(metadata.get("mode"), guestPath + ".mode");
                if (mode > Integer.MAX_VALUE) {
                    throw new IOException("guest 文件权限超出范围: " + guestPath);
                }
                entries.add(new RootfsManifest.Entry(
                        "guest/" + guestPath,
                        RootfsManifest.Type.FILE,
                        bytes,
                        string(metadata.get("sha256"), guestPath + ".sha256"),
                        (int) mode,
                        null,
                        string(metadata.get("asset"), guestPath + ".asset")
                ));
            }
            return new RootfsManifest(manifestVersion, entries);
        } catch (IllegalArgumentException invalid) {
            throw new IOException("rootfs 清单字段非法", invalid);
        }
    }

    private static byte[] readAtMost(InputStream input, int maxBytes) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[8 * 1024];
        int total = 0;
        int read;
        while ((read = input.read(buffer)) != -1) {
            if (read > maxBytes - total) {
                throw new IOException("rootfs 清单过大");
            }
            output.write(buffer, 0, read);
            total += read;
        }
        return output.toByteArray();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(Object value, String label) throws IOException {
        if (!(value instanceof Map)) {
            throw new IOException("rootfs 清单缺少对象: " + label);
        }
        return (Map<String, Object>) value;
    }

    private static String string(Object value, String label) throws IOException {
        if (!(value instanceof String)) {
            throw new IOException("rootfs 清单缺少字符串: " + label);
        }
        return (String) value;
    }

    private static long integer(Object value, String label) throws IOException {
        if (!(value instanceof Long) || ((Long) value) < 0L) {
            throw new IOException("rootfs 清单缺少非负整数: " + label);
        }
        return (Long) value;
    }
}
