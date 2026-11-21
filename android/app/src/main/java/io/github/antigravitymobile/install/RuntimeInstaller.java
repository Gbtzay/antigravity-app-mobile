package io.github.antigravitymobile.install;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.UUID;

/**
 * Transactional installer for a verified runtime directory.
 *
 * <p>The caller owns lifecycle coordination and must pass
 * {@code runtimeStopped=true}. A failed copy never changes the current
 * pointer. User HOME and project directories are outside the version switch.</p>
 */
public final class RuntimeInstaller {
    public enum InstallResult {
        COMMITTED,
        FAILED
    }

    private final AppLayout layout;

    public RuntimeInstaller(AppLayout layout) {
        this.layout = layout;
    }

    public InstallResult install(
            File sourceRoot,
            ArtifactManifest manifest,
            boolean runtimeStopped
    ) throws IOException {
        if (!runtimeStopped) {
            throw new IllegalStateException("运行环境必须先停止才能安装");
        }
        layout.ensureDirectories();
        if (sourceRoot == null || !sourceRoot.isDirectory()) {
            throw new IOException("安装源目录不存在");
        }
        File destination = new File(layout.versionsDirectory(), manifest.version());
        if (destination.exists()) {
            throw new IOException("运行环境版本已存在: " + manifest.version());
        }

        String previousVersion = layout.currentVersion();
        File staging = new File(
                layout.stagingDirectory(),
                manifest.version() + "-" + UUID.randomUUID()
        );
        boolean published = false;
        boolean pointerUpdated = false;
        try {
            layout.journal().write(
                    InstallJournal.Phase.PREPARING,
                    manifest.version(),
                    "准备安装"
            );
            layout.journal().write(
                    InstallJournal.Phase.COPYING,
                    manifest.version(),
                    "复制并校验运行环境"
            );
            manifest.copyAndVerify(sourceRoot, staging);
            layout.journal().write(
                    InstallJournal.Phase.VERIFIED,
                    manifest.version(),
                    "文件校验通过"
            );
            moveWithoutReplace(staging, destination);
            published = true;
            writeCurrentPointer(manifest.version());
            pointerUpdated = true;
            layout.journal().write(
                    InstallJournal.Phase.COMMITTED,
                    manifest.version(),
                    "安装已提交"
            );
            return InstallResult.COMMITTED;
        } catch (IOException | RuntimeException failure) {
            if (pointerUpdated) {
                try {
                    restoreCurrentPointer(previousVersion);
                } catch (IOException ignored) {
                    // Keep the failure result. The journal still records the
                    // failed transaction for diagnostics and recovery.
                }
            }
            if (published && destination.exists()) {
                deleteRecursively(destination);
            }
            try {
                layout.journal().write(
                        InstallJournal.Phase.FAILED,
                        manifest.version(),
                        failure.getMessage() == null ? "安装失败" : failure.getMessage()
                );
            } catch (IOException ignored) {
                // Preserve the original failure result; diagnostics can report
                // that the journal itself could not be updated.
            }
            return InstallResult.FAILED;
        } finally {
            if (staging.exists()) {
                deleteRecursively(staging);
            }
        }
    }

    /**
     * Removes a version committed as one part of a larger install transaction
     * and restores the pointer that was active before it.
     */
    void rollbackCommittedVersion(String version, String previousVersion) throws IOException {
        layout.ensureDirectories();
        if (!version.equals(layout.currentVersion())) {
            throw new IOException("无法回滚未激活的运行环境版本: " + version);
        }
        restoreCurrentPointer(previousVersion);
        File destination = new File(layout.versionsDirectory(), version);
        if (destination.exists()) {
            deleteRecursively(destination);
        }
    }

    private void restoreCurrentPointer(String version) throws IOException {
        if (version == null) {
            if (layout.currentPointer().exists() && !layout.currentPointer().delete()) {
                throw new IOException("无法恢复空运行环境指针");
            }
            return;
        }
        writeCurrentPointer(version);
    }

    private void writeCurrentPointer(String version) throws IOException {
        File temporary = new File(
                layout.runtimeDirectory(),
                "current.txt.tmp-" + UUID.randomUUID()
        );
        try (BufferedWriter writer = new BufferedWriter(new FileWriter(temporary))) {
            writer.write(version);
            writer.newLine();
        }
        try {
            Files.move(
                    temporary.toPath(),
                    layout.currentPointer().toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING
            );
        } catch (java.nio.file.AtomicMoveNotSupportedException unsupported) {
            Files.move(
                    temporary.toPath(),
                    layout.currentPointer().toPath(),
                    StandardCopyOption.REPLACE_EXISTING
            );
        } finally {
            if (temporary.exists() && !temporary.delete()) {
                temporary.deleteOnExit();
            }
        }
    }

    private static void moveWithoutReplace(File source, File destination) throws IOException {
        File parent = destination.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) {
            throw new IOException("无法创建版本目录: " + parent);
        }
        try {
            Files.move(source.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE);
        } catch (java.nio.file.AtomicMoveNotSupportedException unsupported) {
            if (!source.renameTo(destination)) {
                throw new IOException("无法提交运行环境版本: " + destination);
            }
        }
    }

    private static void deleteRecursively(File file) throws IOException {
        if (!file.exists()) {
            return;
        }
        if (Files.isSymbolicLink(file.toPath())) {
            if (!file.delete()) {
                throw new IOException("无法删除链接: " + file);
            }
            return;
        }
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) {
                deleteRecursively(child);
            }
        }
        if (!file.delete()) {
            throw new IOException("无法删除安装暂存文件: " + file);
        }
    }
}
