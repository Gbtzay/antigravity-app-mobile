package io.github.antigravitymobile.install;

import org.apache.commons.compress.archivers.ar.ArArchiveEntry;
import org.apache.commons.compress.archivers.ar.ArArchiveInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.tukaani.xz.XZInputStream;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/**
 * Pure-Java installer that unpacks an official Antigravity ARM64 {@code .deb}
 * package into a versioned directory under {@link AppLayout#clientVersionsDirectory()}
 * and atomically advances {@link AppLayout#currentClientPointer()}.
 *
 * <p>Official client binaries and {@code app.asar} are never modified; the
 * previous client version directory is preserved for rollback.</p>
 */
public final class DebClientInstaller {
    public static final String CLIENT_DIR_NAME = "Antigravity-arm64";
    public static final String CLIENT_BINARY_NAME = "antigravity";

    private static final String OPT_PREFIX = "opt/Antigravity/";
    private static final int COPY_BUFFER_BYTES = 64 * 1024;
    private static final Pattern SHA512_JSON_PATTERN =
            Pattern.compile("\"sha512\"\\s*:\\s*\"([A-Za-z0-9+/=]+)\"");

    private final AppLayout layout;

    public DebClientInstaller(AppLayout layout) {
        if (layout == null) {
            throw new IllegalArgumentException("应用目录不能为空");
        }
        this.layout = layout;
    }

    public static final class InstallResult {
        private final String version;
        private final String debVersion;
        private final File clientDirectory;
        private final int filesExtracted;

        public InstallResult(
                String version,
                String debVersion,
                File clientDirectory,
                int filesExtracted
        ) {
            this.version = version;
            this.debVersion = debVersion;
            this.clientDirectory = clientDirectory;
            this.filesExtracted = filesExtracted;
        }

        public String version() {
            return version;
        }

        public String debVersion() {
            return debVersion;
        }

        public File clientDirectory() {
            return clientDirectory;
        }

        public int filesExtracted() {
            return filesExtracted;
        }
    }

    /**
     * Verifies and installs a pending Antigravity ARM64 {@code .deb} file.
     *
     * @param debFile        the downloaded {@code .deb} archive.
     * @param updateInfoFile optional {@code update-info.json} written by
     *                       {@code electron-updater} containing a base64
     *                       {@code sha512} checksum.
     */
    public InstallResult installPendingDeb(File debFile, File updateInfoFile) throws IOException {
        if (debFile == null || !debFile.isFile()) {
            throw new IOException("更新安装包不存在");
        }
        layout.ensureDirectories();

        if (updateInfoFile != null && updateInfoFile.isFile()) {
            String expectedSha512 = readExpectedSha512(updateInfoFile);
            if (expectedSha512 != null) {
                String actualSha512 = computeSha512Base64(debFile);
                if (!expectedSha512.equals(actualSha512)) {
                    throw new IOException("更新包 SHA-512 校验失败");
                }
            }
        }

        File stagingDir = new File(
                layout.clientStagingDirectory(),
                "deb-" + System.currentTimeMillis() + "-" + System.nanoTime()
        );
        if (!stagingDir.mkdirs() && !stagingDir.isDirectory()) {
            throw new IOException("无法创建更新暂存目录: " + stagingDir);
        }

        boolean committed = false;
        try {
            File targetRoot = new File(stagingDir, CLIENT_DIR_NAME);
            if (!targetRoot.mkdirs() && !targetRoot.isDirectory()) {
                throw new IOException("无法创建客户端暂存目录: " + targetRoot);
            }

            DebControlMetadata metadata = null;
            int filesExtracted = 0;

            try (InputStream fileIn = new BufferedInputStream(new FileInputStream(debFile), COPY_BUFFER_BYTES);
                 ArArchiveInputStream arIn = new ArArchiveInputStream(fileIn)) {
                ArArchiveEntry arEntry;
                while ((arEntry = arIn.getNextEntry()) != null) {
                    String memberName = stripTrailingSlash(arEntry.getName());
                    if (memberName.startsWith("control.tar")) {
                        metadata = readControlMetadata(arIn, memberName);
                    } else if (memberName.startsWith("data.tar")) {
                        filesExtracted = extractDataTar(arIn, memberName, targetRoot);
                    }
                }
            }

            if (metadata == null) {
                throw new IOException("更新包缺少 control 元数据");
            }
            if (!"antigravity".equalsIgnoreCase(metadata.packageName)) {
                throw new IOException("更新包名称不匹配: " + metadata.packageName);
            }
            if (!"arm64".equalsIgnoreCase(metadata.architecture)) {
                throw new IOException("更新包架构不匹配: " + metadata.architecture);
            }
            if (metadata.version == null || metadata.version.isEmpty()) {
                throw new IOException("更新包缺少版本号");
            }
            if (filesExtracted == 0) {
                throw new IOException("更新包中未找到 /opt/Antigravity 客户端文件");
            }

            File entrypoint = new File(targetRoot, CLIENT_BINARY_NAME);
            if (!entrypoint.isFile()) {
                throw new IOException("更新包缺少客户端入口程序: " + CLIENT_BINARY_NAME);
            }
            if (!entrypoint.canExecute()) {
                //noinspection ResultOfMethodCallIgnored
                entrypoint.setExecutable(true, false);
            }

            String versionId = metadata.version + "-deb";
            try {
                ArtifactManifest.validateVersion(versionId);
            } catch (IllegalArgumentException invalid) {
                throw new IOException("更新包版本号非法: " + versionId, invalid);
            }

            File finalVersionDir = commitStagingDirectory(stagingDir, versionId);
            writePointerAtomically(layout.currentClientPointer(), versionId);
            committed = true;

            return new InstallResult(versionId, metadata.version, finalVersionDir, filesExtracted);
        } finally {
            if (!committed) {
                deleteRecursively(stagingDir);
            }
        }
    }

    private File commitStagingDirectory(File stagingDir, String versionId) throws IOException {
        File finalDir = new File(layout.clientVersionsDirectory(), versionId);
        File backupDir = null;
        if (finalDir.exists()) {
            backupDir = new File(
                    layout.clientStagingDirectory(),
                    "backup-" + versionId + "-" + System.nanoTime()
            );
            moveDirectory(finalDir, backupDir);
        }
        try {
            moveDirectory(stagingDir, finalDir);
        } catch (IOException failure) {
            if (backupDir != null && backupDir.exists() && !finalDir.exists()) {
                try {
                    moveDirectory(backupDir, finalDir);
                } catch (IOException ignored) {
                    // Best-effort restore of previous directory.
                }
            }
            throw failure;
        }
        if (backupDir != null) {
            deleteRecursively(backupDir);
        }
        return finalDir;
    }

    private static DebControlMetadata readControlMetadata(InputStream arEntryStream, String memberName)
            throws IOException {
        InputStream decompressed = wrapDecompressor(new NonClosingInputStream(arEntryStream), memberName);
        try (TarArchiveInputStream tarIn = new TarArchiveInputStream(decompressed)) {
            TarArchiveEntry entry;
            while ((entry = tarIn.getNextEntry()) != null) {
                String normalized = normalizeTarName(entry.getName());
                if ("control".equals(normalized) && !entry.isDirectory()) {
                    return parseControlText(readStreamUtf8(tarIn));
                }
            }
        }
        throw new IOException("control.tar 中未找到 control 文件");
    }

    private static int extractDataTar(
            InputStream arEntryStream,
            String memberName,
            File targetRoot
    ) throws IOException {
        Path canonicalRoot = targetRoot.getCanonicalFile().toPath();
        InputStream decompressed = wrapDecompressor(new NonClosingInputStream(arEntryStream), memberName);
        byte[] buffer = new byte[COPY_BUFFER_BYTES];
        int filesExtracted = 0;

        try (TarArchiveInputStream tarIn = new TarArchiveInputStream(decompressed)) {
            TarArchiveEntry entry;
            while ((entry = tarIn.getNextEntry()) != null) {
                String normalized = normalizeTarName(entry.getName());
                if (!normalized.startsWith(OPT_PREFIX)) {
                    continue;
                }
                String relative = normalized.substring(OPT_PREFIX.length());
                if (relative.isEmpty()) {
                    continue;
                }
                validateSafeRelativePath(relative);
                Path targetPath = canonicalRoot.resolve(relative).normalize();
                if (!targetPath.startsWith(canonicalRoot)) {
                    throw new IOException("检测到非法解压路径: " + entry.getName());
                }
                File targetFile = targetPath.toFile();

                if (entry.isDirectory()) {
                    ensureDirectory(targetFile);
                } else if (entry.isSymbolicLink()) {
                    ensureParentDirectory(targetFile);
                    Path linkTarget = Paths.get(entry.getLinkName());
                    if (linkTarget.isAbsolute()) {
                        throw new IOException("拒绝绝对路径符号链接: " + entry.getLinkName());
                    }
                    Path resolved = targetPath.getParent().resolve(linkTarget).normalize();
                    if (!resolved.startsWith(canonicalRoot)) {
                        throw new IOException("拒绝越界符号链接: " + entry.getLinkName());
                    }
                    Files.deleteIfExists(targetPath);
                    Files.createSymbolicLink(targetPath, linkTarget);
                    filesExtracted++;
                } else if (entry.isFile()) {
                    ensureParentDirectory(targetFile);
                    try (FileOutputStream output = new FileOutputStream(targetFile)) {
                        int read;
                        while ((read = tarIn.read(buffer)) != -1) {
                            output.write(buffer, 0, read);
                        }
                    }
                    if ((entry.getMode() & 0111) != 0) {
                        //noinspection ResultOfMethodCallIgnored
                        targetFile.setExecutable(true, false);
                    }
                    filesExtracted++;
                }
            }
        }
        return filesExtracted;
    }

    private static InputStream wrapDecompressor(InputStream rawStream, String memberName)
            throws IOException {
        if (memberName.endsWith(".xz")) {
            return new XZInputStream(rawStream);
        }
        if (memberName.endsWith(".gz")) {
            return new GZIPInputStream(rawStream, COPY_BUFFER_BYTES);
        }
        if (memberName.endsWith(".tar")) {
            return rawStream;
        }
        throw new IOException("不支持的 .deb 压缩格式: " + memberName);
    }

    private static DebControlMetadata parseControlText(String text) {
        String pkg = null;
        String version = null;
        String arch = null;
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(
                        new java.io.ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)),
                        StandardCharsets.UTF_8
                )
        )) {
            String line;
            while ((line = reader.readLine()) != null) {
                int colon = line.indexOf(':');
                if (colon <= 0) {
                    continue;
                }
                String key = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
                String value = line.substring(colon + 1).trim();
                if ("package".equals(key)) {
                    pkg = value;
                } else if ("version".equals(key)) {
                    version = value;
                } else if ("architecture".equals(key)) {
                    arch = value;
                }
            }
        } catch (IOException impossible) {
            throw new AssertionError(impossible);
        }
        return new DebControlMetadata(pkg, version, arch);
    }

    private static String readExpectedSha512(File updateInfoFile) throws IOException {
        String json = new String(
                Files.readAllBytes(updateInfoFile.toPath()),
                StandardCharsets.UTF_8
        );
        Matcher matcher = SHA512_JSON_PATTERN.matcher(json);
        return matcher.find() ? matcher.group(1) : null;
    }

    private static String computeSha512Base64(File file) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-512");
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
        byte[] buffer = new byte[COPY_BUFFER_BYTES];
        try (InputStream input = new BufferedInputStream(new FileInputStream(file), COPY_BUFFER_BYTES)) {
            int read;
            while ((read = input.read(buffer)) != -1) {
                digest.update(buffer, 0, read);
            }
        }
        return Base64.getEncoder().encodeToString(digest.digest());
    }

    private static String readStreamUtf8(InputStream input) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int read;
        while ((read = input.read(buffer)) != -1) {
            out.write(buffer, 0, read);
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private static String stripTrailingSlash(String name) {
        if (name == null) {
            return "";
        }
        String trimmed = name.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    private static String normalizeTarName(String name) {
        if (name == null) {
            return "";
        }
        String normalized = name;
        while (normalized.startsWith("./")) {
            normalized = normalized.substring(2);
        }
        while (normalized.startsWith("/")) {
            normalized = normalized.substring(1);
        }
        return normalized;
    }

    private static void validateSafeRelativePath(String relative) throws IOException {
        if (relative.indexOf('\0') >= 0 || relative.contains("\\")) {
            throw new IOException("非法文件路径: " + relative);
        }
        String[] segments = relative.split("/");
        for (String segment : segments) {
            if ("..".equals(segment)) {
                throw new IOException("检测到路径穿越: " + relative);
            }
        }
    }

    private static void ensureDirectory(File directory) throws IOException {
        if (directory.isDirectory()) {
            return;
        }
        if (!directory.mkdirs() && !directory.isDirectory()) {
            throw new IOException("无法创建目录: " + directory);
        }
    }

    private static void ensureParentDirectory(File file) throws IOException {
        File parent = file.getParentFile();
        if (parent != null) {
            ensureDirectory(parent);
        }
    }

    private static void moveDirectory(File source, File destination) throws IOException {
        try {
            Files.move(source.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException fallback) {
            Files.move(source.toPath(), destination.toPath());
        }
    }

    private static void writePointerAtomically(File pointerFile, String versionId) throws IOException {
        File parent = pointerFile.getParentFile();
        if (parent != null) {
            ensureDirectory(parent);
        }
        File tempFile = new File(parent, pointerFile.getName() + ".tmp." + System.nanoTime());
        Files.write(tempFile.toPath(), (versionId + "\n").getBytes(StandardCharsets.UTF_8));
        try {
            Files.move(
                    tempFile.toPath(),
                    pointerFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
            );
        } catch (AtomicMoveNotSupportedException fallback) {
            Files.move(
                    tempFile.toPath(),
                    pointerFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING
            );
        }
    }

    private static void deleteRecursively(File target) {
        if (target == null || !target.exists() && !Files.isSymbolicLink(target.toPath())) {
            return;
        }
        if (target.isDirectory() && !Files.isSymbolicLink(target.toPath())) {
            File[] children = target.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteRecursively(child);
                }
            }
        }
        //noinspection ResultOfMethodCallIgnored
        target.delete();
    }

    private static final class DebControlMetadata {
        final String packageName;
        final String version;
        final String architecture;

        DebControlMetadata(String packageName, String version, String architecture) {
            this.packageName = packageName;
            this.version = version;
            this.architecture = architecture;
        }
    }

    private static final class NonClosingInputStream extends InputStream {
        private final InputStream delegate;

        NonClosingInputStream(InputStream delegate) {
            this.delegate = delegate;
        }

        @Override
        public int read() throws IOException {
            return delegate.read();
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            return delegate.read(b, off, len);
        }

        @Override
        public void close() {
            // Keep parent ArArchiveInputStream open for subsequent ar members.
        }
    }
}
