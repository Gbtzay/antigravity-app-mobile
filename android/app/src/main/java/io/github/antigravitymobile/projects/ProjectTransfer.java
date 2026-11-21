package io.github.antigravitymobile.projects;

import io.github.antigravitymobile.install.AppLayout;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Copy-based project import and export within {@code projects/}.
 *
 * <p>Imports reject path traversal, escaping symlinks, and unbounded trees.
 * Exports are strictly restricted to a single project subdirectory under
 * {@link AppLayout#projectsDirectory()} and never include {@code home/},
 * credentials, logs, or runtime directories.</p>
 */
public final class ProjectTransfer {
    public static final int MAX_FILES = 10_000;
    public static final long MAX_TOTAL_BYTES = 512L * 1024L * 1024L;

    public interface ImportEntry {
        String relativePath();
        boolean isDirectory();
        InputStream openInput() throws IOException;
    }

    public interface ImportSource {
        String suggestedName();
        List<ImportEntry> entries() throws IOException;
    }

    public interface ExportSink {
        void createDirectory(String relativePath) throws IOException;
        OutputStream openOutput(String relativePath) throws IOException;
    }

    public static final class TransferSummary {
        private final String projectName;
        private final int filesCopied;
        private final long bytesCopied;

        public TransferSummary(String projectName, int filesCopied, long bytesCopied) {
            this.projectName = projectName;
            this.filesCopied = filesCopied;
            this.bytesCopied = bytesCopied;
        }

        public String projectName() {
            return projectName;
        }

        public int filesCopied() {
            return filesCopied;
        }

        public long bytesCopied() {
            return bytesCopied;
        }
    }

    private final AppLayout layout;

    public ProjectTransfer(AppLayout layout) {
        if (layout == null) {
            throw new IllegalArgumentException("应用目录不能为空");
        }
        this.layout = layout;
    }

    public static String validateRelativePath(String raw) {
        if (raw == null || raw.isEmpty() || raw.startsWith("/")
                || raw.contains("\\") || raw.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("非法相对路径: " + raw);
        }
        String[] parts = raw.split("/", -1);
        for (String part : parts) {
            if (part.isEmpty() || ".".equals(part) || "..".equals(part)) {
                throw new IllegalArgumentException("非法相对路径: " + raw);
            }
            for (int index = 0; index < part.length(); index++) {
                char ch = part.charAt(index);
                if (ch <= 0x1f || ch == 0x7f) {
                    throw new IllegalArgumentException("非法相对路径: " + raw);
                }
            }
        }
        return raw;
    }

    public static String sanitizeProjectName(String raw) {
        if (raw == null) {
            throw new IllegalArgumentException("项目名称不能为空");
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || ".".equals(trimmed) || "..".equals(trimmed)
                || trimmed.contains("/") || trimmed.contains("\\")
                || trimmed.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("非法项目名称: " + raw);
        }
        for (int index = 0; index < trimmed.length(); index++) {
            char ch = trimmed.charAt(index);
            if (ch <= 0x1f || ch == 0x7f) {
                throw new IllegalArgumentException("项目名称包含控制字符");
            }
        }
        return trimmed;
    }

    public List<String> listProjects() throws IOException {
        layout.ensureDirectories();
        File projectsRoot = layout.projectsDirectory().getCanonicalFile();
        File[] children = projectsRoot.listFiles();
        if (children == null || children.length == 0) {
            return Collections.emptyList();
        }
        List<String> names = new ArrayList<>();
        for (File child : children) {
            if (child.isDirectory() && !Files.isSymbolicLink(child.toPath())) {
                names.add(child.getName());
            }
        }
        Collections.sort(names);
        return Collections.unmodifiableList(names);
    }

    public TransferSummary importProject(ImportSource source) throws IOException {
        if (source == null) {
            throw new IllegalArgumentException("导入源不能为空");
        }
        layout.ensureDirectories();
        String projectName = sanitizeProjectName(source.suggestedName());
        File projectsRoot = layout.projectsDirectory().getCanonicalFile();
        File targetDir = new File(projectsRoot, projectName);
        if (targetDir.exists() || Files.isSymbolicLink(targetDir.toPath())) {
            throw new IOException("项目已存在，拒绝覆盖: " + projectName);
        }
        File stagingDir = new File(projectsRoot, ".import-staging-" + System.nanoTime());
        if (!stagingDir.mkdirs()) {
            throw new IOException("无法创建导入暂存目录");
        }
        int filesCopied = 0;
        long bytesCopied = 0L;
        try {
            List<ImportEntry> entries = source.entries();
            if (entries == null) {
                throw new IOException("导入源条目列表为空");
            }
            for (ImportEntry entry : entries) {
                if (entry == null) {
                    continue;
                }
                String rel = validateRelativePath(entry.relativePath());
                File out = containedWithoutFollowingLinks(stagingDir, rel);
                if (entry.isDirectory()) {
                    ensureDirectory(out);
                    continue;
                }
                filesCopied++;
                if (filesCopied > MAX_FILES) {
                    throw new IOException("导入项目文件数超出上限: " + MAX_FILES);
                }
                ensureDirectory(out.getParentFile());
                try (InputStream raw = entry.openInput()) {
                    if (raw == null) {
                        throw new IOException("无法读取导入文件: " + rel);
                    }
                    bytesCopied += copyBounded(raw, out, MAX_TOTAL_BYTES - bytesCopied);
                }
            }
            if (!stagingDir.renameTo(targetDir)) {
                throw new IOException("无法提交导入项目目录: " + projectName);
            }
            return new TransferSummary(projectName, filesCopied, bytesCopied);
        } catch (IOException | RuntimeException failure) {
            deleteRecursively(stagingDir);
            throw failure;
        }
    }

    public TransferSummary exportProject(String rawProjectName, ExportSink sink) throws IOException {
        if (sink == null) {
            throw new IllegalArgumentException("导出目标不能为空");
        }
        layout.ensureDirectories();
        String projectName = sanitizeProjectName(rawProjectName);
        File projectsRoot = layout.projectsDirectory().getCanonicalFile();
        File projectDir = new File(projectsRoot, projectName);
        if (!projectDir.exists() || !projectDir.isDirectory()
                || Files.isSymbolicLink(projectDir.toPath())) {
            throw new IOException("项目不存在或不是普通目录: " + projectName);
        }
        File canonicalProject = projectDir.getCanonicalFile();
        if (!canonicalProject.getParentFile().equals(projectsRoot)) {
            throw new IOException("导出路径越出私有项目目录: " + projectName);
        }
        int[] counts = new int[1];
        long[] bytes = new long[1];
        exportWalk(canonicalProject, "", sink, counts, bytes);
        return new TransferSummary(projectName, counts[0], bytes[0]);
    }

    private void exportWalk(
            File currentDir,
            String prefix,
            ExportSink sink,
            int[] filesCopied,
            long[] bytesCopied
    ) throws IOException {
        File[] children = currentDir.listFiles();
        if (children == null) {
            return;
        }
        List<File> sorted = new ArrayList<>();
        Collections.addAll(sorted, children);
        sorted.sort((a, b) -> a.getName().compareTo(b.getName()));
        for (File child : sorted) {
            if (Files.isSymbolicLink(child.toPath())) {
                throw new IOException("拒绝导出符号链接: " + child.getName());
            }
            String rel = prefix.isEmpty() ? child.getName() : prefix + "/" + child.getName();
            validateRelativePath(rel);
            if (child.isDirectory()) {
                sink.createDirectory(rel);
                exportWalk(child, rel, sink, filesCopied, bytesCopied);
            } else if (child.isFile()) {
                filesCopied[0]++;
                if (filesCopied[0] > MAX_FILES) {
                    throw new IOException("导出项目文件数超出上限: " + MAX_FILES);
                }
                try (BufferedInputStream input = new BufferedInputStream(new FileInputStream(child));
                     OutputStream rawOut = sink.openOutput(rel)) {
                    if (rawOut == null) {
                        throw new IOException("无法打开导出目标文件: " + rel);
                    }
                    try (BufferedOutputStream output = new BufferedOutputStream(rawOut)) {
                        byte[] buffer = new byte[16 * 1024];
                        int read;
                        while ((read = input.read(buffer)) != -1) {
                            bytesCopied[0] += read;
                            if (bytesCopied[0] > MAX_TOTAL_BYTES) {
                                throw new IOException("导出项目大小超出上限");
                            }
                            output.write(buffer, 0, read);
                        }
                    }
                }
            }
        }
    }

    private static long copyBounded(InputStream raw, File destination, long remainingBytes)
            throws IOException {
        long copied = 0L;
        try (BufferedInputStream input = new BufferedInputStream(raw);
             BufferedOutputStream output = new BufferedOutputStream(new FileOutputStream(destination))) {
            byte[] buffer = new byte[16 * 1024];
            int read;
            while ((read = input.read(buffer)) != -1) {
                if (read > remainingBytes - copied) {
                    throw new IOException("导入项目大小超出上限");
                }
                output.write(buffer, 0, read);
                copied += read;
            }
        }
        return copied;
    }

    private static File containedWithoutFollowingLinks(File root, String relative)
            throws IOException {
        File candidate = new File(root, relative);
        File current = root;
        String[] components = relative.split("/");
        for (int index = 0; index < components.length - 1; index++) {
            current = new File(current, components[index]);
            if (Files.isSymbolicLink(current.toPath())) {
                throw new IOException("导入路径经过符号链接: " + relative);
            }
        }
        return candidate;
    }

    private static void ensureDirectory(File directory) throws IOException {
        if (directory.exists()) {
            if (!directory.isDirectory() || Files.isSymbolicLink(directory.toPath())) {
                throw new IOException("目标路径不是普通目录: " + directory);
            }
            return;
        }
        if (!directory.mkdirs() && !directory.isDirectory()) {
            throw new IOException("无法创建目录: " + directory);
        }
    }

    private static void deleteRecursively(File file) {
        if (file == null || !file.exists()) {
            return;
        }
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) {
                deleteRecursively(child);
            }
        }
        //noinspection ResultOfMethodCallIgnored
        file.delete();
    }
}
