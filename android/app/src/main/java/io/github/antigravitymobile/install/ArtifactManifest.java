package io.github.antigravitymobile.install;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Install-time allowlist and digest contract.
 *
 * <p>The manifest is deliberately represented as a small Java value object.
 * Parsing a packaged JSON document belongs to the package reader; once parsed,
 * the installer only accepts these validated entries.</p>
 */
public final class ArtifactManifest {
    private final String version;
    private final List<Entry> entries;

    public ArtifactManifest(String version, List<Entry> entries) {
        validateVersion(version);
        if (entries == null || entries.isEmpty()) {
            throw new IllegalArgumentException("安装清单不能为空");
        }
        List<Entry> copy = new ArrayList<>(entries);
        Set<String> paths = new HashSet<>();
        for (Entry entry : copy) {
            if (!paths.add(entry.path())) {
                throw new IllegalArgumentException("安装清单存在重复路径: " + entry.path());
            }
        }
        this.version = version;
        this.entries = Collections.unmodifiableList(copy);
    }

    public String version() {
        return version;
    }

    public List<Entry> entries() {
        return entries;
    }

    /**
     * Copy the allowlisted files and verify bytes while copying.
     */
    public void copyAndVerify(File sourceRoot, File targetRoot) throws IOException {
        File source = sourceRoot.getCanonicalFile();
        File target = targetRoot.getCanonicalFile();
        ensureDirectory(target);
        for (Entry entry : entries) {
            File input = contained(source, entry.path());
            if (!input.isFile()) {
                throw new IOException("安装清单文件不存在或不是普通文件: " + entry.path());
            }
            File output = contained(target, entry.path());
            File parent = output.getParentFile();
            ensureDirectory(parent);
            copyAndVerifyFile(input, output, entry);
            if (!output.setReadable(true, false)) {
                throw new IOException("无法设置文件可读: " + entry.path());
            }
            if (input.canExecute() && !output.setExecutable(true, false)) {
                throw new IOException("无法保留可执行权限: " + entry.path());
            }
        }
    }

    public static void validateVersion(String version) {
        if (version == null || version.isEmpty() || !version.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")) {
            throw new IllegalArgumentException("非法运行环境版本: " + version);
        }
    }

    static String validateRelativePath(String path) {
        if (path == null || path.isEmpty() || path.indexOf('\0') >= 0
                || path.startsWith("/") || path.indexOf('\\') >= 0) {
            throw new IllegalArgumentException("非法安装路径: " + path);
        }
        String[] components = path.split("/", -1);
        for (String component : components) {
            if (component.isEmpty() || ".".equals(component) || "..".equals(component)) {
                throw new IllegalArgumentException("非法安装路径: " + path);
            }
        }
        return path;
    }

    private static File contained(File root, String relative) throws IOException {
        File candidate = new File(root, validateRelativePath(relative)).getCanonicalFile();
        String rootPath = root.getCanonicalPath();
        String candidatePath = candidate.getCanonicalPath();
        if (!candidatePath.equals(rootPath)
                && !candidatePath.startsWith(rootPath + File.separator)) {
            throw new IOException("安装路径越出目标目录: " + relative);
        }
        return candidate;
    }

    private static void copyAndVerifyFile(File input, File output, Entry entry) throws IOException {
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
                throw new IOException("摘要不符且无法清理临时文件: " + entry.path());
            }
            throw new IOException(String.format(
                    Locale.ROOT,
                    "文件校验失败: %s (bytes=%d/%d, sha256=%s/%s)",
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
            if (!directory.isDirectory()) {
                throw new IOException("路径不是目录: " + directory);
            }
            return;
        }
        if (!directory.mkdirs() && !directory.isDirectory()) {
            throw new IOException("无法创建目录: " + directory);
        }
    }

    public static final class Entry {
        private final String path;
        private final long bytes;
        private final String sha256;

        public Entry(String path, long bytes, String sha256) {
            this.path = validateRelativePath(path);
            if (bytes < 0) {
                throw new IllegalArgumentException("文件大小不能为负数");
            }
            if (sha256 == null || !sha256.matches("[0-9a-fA-F]{64}")) {
                throw new IllegalArgumentException("非法 SHA-256: " + sha256);
            }
            this.bytes = bytes;
            this.sha256 = sha256.toLowerCase(Locale.ROOT);
        }

        public String path() {
            return path;
        }

        public long bytes() {
            return bytes;
        }

        public String sha256() {
            return sha256;
        }
    }
}
