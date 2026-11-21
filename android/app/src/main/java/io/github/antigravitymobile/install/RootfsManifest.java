package io.github.antigravitymobile.install;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Verified Debian guest filesystem entries.
 *
 * <p>Regular files carry bytes and a digest. Directories and links are
 * recreated from metadata, so APK asset extraction never follows a guest
 * symlink through the host filesystem.</p>
 */
public final class RootfsManifest {
    public enum Type {
        DIRECTORY,
        FILE,
        SYMLINK
    }

    private final String version;
    private final List<Entry> entries;

    public RootfsManifest(String version, List<Entry> entries) {
        ArtifactManifest.validateVersion(version);
        if (entries == null || entries.isEmpty()) {
            throw new IllegalArgumentException("rootfs 清单不能为空");
        }
        List<Entry> copy = new ArrayList<>(entries);
        Set<String> paths = new HashSet<>();
        for (Entry entry : copy) {
            if (!paths.add(entry.path())) {
                throw new IllegalArgumentException("rootfs 清单存在重复路径: " + entry.path());
            }
        }
        copy.sort(Comparator
                .comparingInt((Entry entry) -> depth(entry.path()))
                .thenComparing(Entry::path));
        this.version = version;
        this.entries = Collections.unmodifiableList(copy);
    }

    public String version() {
        return version;
    }

    public List<Entry> entries() {
        return entries;
    }

    public void copyAndVerify(File sourceRoot, File targetRoot) throws IOException {
        File source = sourceRoot.getCanonicalFile();
        File target = targetRoot.getCanonicalFile();
        if (!source.isDirectory()) {
            throw new IOException("rootfs 安装源目录不存在");
        }
        ensureDirectory(target);
        for (Entry entry : entries) {
            File output = containedWithoutFollowingLinks(target, entry.path());
            if (entry.type() == Type.DIRECTORY) {
                File input = containedWithoutFollowingLinks(source, entry.path());
                if (!input.isDirectory() || Files.isSymbolicLink(input.toPath())) {
                    throw new IOException("rootfs 目录不存在或不是普通目录: " + entry.path());
                }
                ensureDirectory(output);
                continue;
            }
            File parent = output.getParentFile();
            ensureDirectory(parent);
            if (entry.type() == Type.SYMLINK) {
                if (output.exists() || Files.isSymbolicLink(output.toPath())) {
                    throw new IOException("rootfs 目标已存在: " + entry.path());
                }
                Files.createSymbolicLink(output.toPath(), Paths.get(entry.target()));
                continue;
            }
            File input = containedWithoutFollowingLinks(source, entry.path());
            if (!input.isFile() || Files.isSymbolicLink(input.toPath())) {
                throw new IOException("rootfs 文件不存在或不是普通文件: " + entry.path());
            }
            copyAndVerifyFile(input, output, entry);
            if ((entry.mode() & 0100) != 0 && !output.setExecutable(true, false)) {
                throw new IOException("无法保留 rootfs 可执行权限: " + entry.path());
            }
            if (!output.setReadable(true, false)) {
                throw new IOException("无法设置 rootfs 文件可读: " + entry.path());
            }
        }
    }

    private static int depth(String path) {
        int depth = 1;
        for (int index = 0; index < path.length(); index++) {
            if (path.charAt(index) == '/') {
                depth++;
            }
        }
        return depth;
    }

    private static File containedWithoutFollowingLinks(File root, String relative)
            throws IOException {
        ArtifactManifest.validateRelativePath(relative);
        File candidate = new File(root, relative);
        File current = root;
        String[] components = relative.split("/");
        for (int index = 0; index < components.length - 1; index++) {
            current = new File(current, components[index]);
            if (Files.isSymbolicLink(current.toPath())) {
                throw new IOException("rootfs 路径经过符号链接: " + relative);
            }
        }
        return candidate;
    }

    private static void copyAndVerifyFile(File input, File output, Entry entry)
            throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
        long bytes = 0;
        try (BufferedInputStream in = new BufferedInputStream(new FileInputStream(input));
             BufferedOutputStream out = new BufferedOutputStream(new FileOutputStream(output))) {
            byte[] buffer = new byte[16 * 1024];
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
                digest.update(buffer, 0, read);
                bytes += read;
            }
        }
        String actual = hex(digest.digest());
        if (bytes != entry.bytes() || !actual.equals(entry.sha256())) {
            if (!output.delete()) {
                throw new IOException("rootfs 摘要不符且无法清理临时文件: " + entry.path());
            }
            throw new IOException(String.format(
                    Locale.ROOT,
                    "rootfs 文件校验失败: %s (bytes=%d/%d, sha256=%s/%s)",
                    entry.path(), bytes, entry.bytes(), actual, entry.sha256()
            ));
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            result.append(String.format(Locale.ROOT, "%02x", value & 0xff));
        }
        return result.toString();
    }

    private static void ensureDirectory(File directory) throws IOException {
        if (directory.exists()) {
            if (!directory.isDirectory() || Files.isSymbolicLink(directory.toPath())) {
                throw new IOException("rootfs 路径不是普通目录: " + directory);
            }
            return;
        }
        if (!directory.mkdirs() && !directory.isDirectory()) {
            throw new IOException("无法创建 rootfs 目录: " + directory);
        }
    }

    public static final class Entry {
        private final String path;
        private final Type type;
        private final long bytes;
        private final String sha256;
        private final int mode;
        private final String target;
        private final String asset;

        public Entry(
                String path,
                Type type,
                long bytes,
                String sha256,
                int mode,
                String target,
                String asset
        ) {
            this.path = ArtifactManifest.validateRelativePath(path);
            if (type == null) {
                throw new IllegalArgumentException("rootfs 类型不能为空");
            }
            this.type = type;
            if (type == Type.FILE) {
                if (bytes < 0L) {
                    throw new IllegalArgumentException("rootfs 文件大小不能为负数");
                }
                if (sha256 == null || !sha256.matches("[0-9a-fA-F]{64}")) {
                    throw new IllegalArgumentException("非法 rootfs SHA-256: " + sha256);
                }
                if (mode < 0 || mode > 07777) {
                    throw new IllegalArgumentException("非法 rootfs 文件权限: " + mode);
                }
                String expectedAsset;
                if (path.startsWith("guest/")) {
                    expectedAsset = "guest/" + path.substring("guest/".length());
                } else {
                    String encoded = encodeAssetPath(path);
                    expectedAsset = path.endsWith(".gz")
                            ? "rootfs/" + encoded + ".antigravity-gzip"
                            : "rootfs/" + encoded;
                }
                if (asset == null || !asset.equals(expectedAsset)) {
                    throw new IllegalArgumentException("rootfs 文件资产路径不匹配: " + path);
                }
            } else if (type == Type.SYMLINK) {
                validateTarget(this.path, target);
            }
            this.bytes = bytes;
            this.sha256 = sha256 == null ? null : sha256.toLowerCase(Locale.ROOT);
            this.mode = mode;
            this.target = target;
            this.asset = asset;
        }

        public String path() {
            return path;
        }

        public Type type() {
            return type;
        }

        public long bytes() {
            return bytes;
        }

        public String sha256() {
            return sha256;
        }

        public int mode() {
            return mode;
        }

        public String target() {
            return target;
        }

        public String asset() {
            return asset;
        }

        private static String encodeAssetPath(String path) {
            byte[] utf8 = path.getBytes(StandardCharsets.UTF_8);
            StringBuilder encoded = new StringBuilder(utf8.length);
            for (byte item : utf8) {
                int value = item & 0xff;
                if (isSafeAssetByte(value)) {
                    encoded.append((char) value);
                } else {
                    encoded.append('%')
                            .append(HEX_UPPER[(value >>> 4) & 0x0f])
                            .append(HEX_UPPER[value & 0x0f]);
                }
            }
            return encoded.toString();
        }

        private static boolean isSafeAssetByte(int value) {
            return (value >= 'A' && value <= 'Z')
                    || (value >= 'a' && value <= 'z')
                    || (value >= '0' && value <= '9')
                    || value == '/'
                    || value == '-'
                    || value == '.'
                    || value == '_'
                    || value == '~'
                    || value == '+'
                    || value == '='
                    || value == '@';
        }

        private static final char[] HEX_UPPER = "0123456789ABCDEF".toCharArray();

        private static void validateTarget(String path, String target) {
            if (target == null || target.isEmpty() || target.indexOf('\0') >= 0
                    || target.indexOf('\\') >= 0) {
                throw new IllegalArgumentException("非法 rootfs 符号链接目标: " + path);
            }
            ArrayDeque<String> components = new ArrayDeque<>();
            if (!target.startsWith("/")) {
                String[] parent = path.split("/");
                for (int index = 0; index < parent.length - 1; index++) {
                    components.addLast(parent[index]);
                }
            }
            for (String component : target.split("/")) {
                if (component.isEmpty() || ".".equals(component)) {
                    continue;
                }
                if ("..".equals(component)) {
                    if (components.isEmpty()) {
                        throw new IllegalArgumentException("rootfs 符号链接越出根目录: " + path);
                    }
                    components.removeLast();
                } else {
                    components.addLast(component);
                }
            }
        }
    }
}
