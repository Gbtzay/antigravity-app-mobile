package io.github.antigravitymobile.install;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.UUID;

/**
 * Installs one verified rootfs version beside, and independently from, native
 * runtime versions.
 */
public final class RootfsInstaller {
    private final AppLayout layout;

    public RootfsInstaller(AppLayout layout) {
        if (layout == null) {
            throw new IllegalArgumentException("应用目录不能为空");
        }
        this.layout = layout;
    }

    public RuntimeInstaller.InstallResult install(
            File sourceRoot,
            RootfsManifest manifest,
            boolean runtimeStopped
    ) throws IOException {
        if (!runtimeStopped) {
            throw new IllegalStateException("运行环境必须先停止才能安装 rootfs");
        }
        layout.ensureDirectories();
        if (sourceRoot == null || !sourceRoot.isDirectory()) {
            throw new IOException("rootfs 安装源目录不存在");
        }
        File destination = new File(layout.rootfsVersionsDirectory(), manifest.version());
        if (destination.exists()) {
            throw new IOException("rootfs 版本已存在: " + manifest.version());
        }

        String previousVersion = layout.currentRootfsVersion();
        File staging = new File(
                layout.rootfsStagingDirectory(),
                manifest.version() + "-" + UUID.randomUUID()
        );
        boolean published = false;
        boolean pointerUpdated = false;
        try {
            layout.journal().write(
                    InstallJournal.Phase.PREPARING,
                    manifest.version(),
                    "准备安装 rootfs"
            );
            layout.journal().write(
                    InstallJournal.Phase.COPYING,
                    manifest.version(),
                    "复制并校验 rootfs"
            );
            manifest.copyAndVerify(sourceRoot, staging);
            layout.journal().write(
                    InstallJournal.Phase.VERIFIED,
                    manifest.version(),
                    "rootfs 文件校验通过"
            );
            moveWithoutReplace(staging, destination);
            published = true;
            writeCurrentPointer(manifest.version());
            pointerUpdated = true;
            layout.journal().write(
                    InstallJournal.Phase.COMMITTED,
                    manifest.version(),
                    "rootfs 安装已提交"
            );
            return RuntimeInstaller.InstallResult.COMMITTED;
        } catch (IOException | RuntimeException failure) {
            if (pointerUpdated) {
                try {
                    restoreCurrentPointer(previousVersion);
                } catch (IOException ignored) {
                    // Keep the failed transaction visible in the journal.
                }
            }
            if (published && destination.exists()) {
                deleteRecursively(destination);
            }
            try {
                layout.journal().write(
                        InstallJournal.Phase.FAILED,
                        manifest.version(),
                        failure.getMessage() == null ? "rootfs 安装失败" : failure.getMessage()
                );
            } catch (IOException ignored) {
                // Preserve the original failure result.
            }
            return RuntimeInstaller.InstallResult.FAILED;
        } finally {
            if (staging.exists()) {
                deleteRecursively(staging);
            }
        }
    }

    /**
     * Removes a rootfs version committed as one part of a larger install
     * transaction and restores the previous rootfs pointer.
     */
    void rollbackCommittedVersion(String version, String previousVersion) throws IOException {
        layout.ensureDirectories();
        if (!version.equals(layout.currentRootfsVersion())) {
            throw new IOException("无法回滚未激活的 rootfs 版本: " + version);
        }
        restoreCurrentPointer(previousVersion);
        File destination = new File(layout.rootfsVersionsDirectory(), version);
        if (destination.exists()) {
            deleteRecursively(destination);
        }
    }

    private void restoreCurrentPointer(String version) throws IOException {
        if (version == null) {
            if (layout.currentRootfsPointer().exists()
                    && !layout.currentRootfsPointer().delete()) {
                throw new IOException("无法恢复空 rootfs 指针");
            }
            return;
        }
        writeCurrentPointer(version);
    }

    private void writeCurrentPointer(String version) throws IOException {
        File temporary = new File(
                layout.rootfsDirectory(),
                "current.txt.tmp-" + UUID.randomUUID()
        );
        try (BufferedWriter writer = new BufferedWriter(new FileWriter(temporary))) {
            writer.write(version);
            writer.newLine();
        }
        try {
            Files.move(
                    temporary.toPath(),
                    layout.currentRootfsPointer().toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING
            );
        } catch (java.nio.file.AtomicMoveNotSupportedException unsupported) {
            Files.move(
                    temporary.toPath(),
                    layout.currentRootfsPointer().toPath(),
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
        if (parent != null && !parent.isDirectory()
                && !parent.mkdirs() && !parent.isDirectory()) {
            throw new IOException("无法创建 rootfs 版本目录: " + parent);
        }
        try {
            Files.move(source.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE);
        } catch (java.nio.file.AtomicMoveNotSupportedException unsupported) {
            if (!source.renameTo(destination)) {
                throw new IOException("无法提交 rootfs 版本: " + destination);
            }
        }
    }

    private static void deleteRecursively(File file) throws IOException {
        if (!file.exists() && !Files.isSymbolicLink(file.toPath())) {
            return;
        }
        if (Files.isSymbolicLink(file.toPath())) {
            if (!file.delete()) {
                throw new IOException("无法删除 rootfs 链接: " + file);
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
            throw new IOException("无法删除 rootfs 安装目录: " + file);
        }
    }
}
