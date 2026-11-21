package io.github.antigravitymobile.install;

import java.io.File;
import java.io.IOException;
import java.util.UUID;

/**
 * Installs the native runtime and its Debian rootfs as one service operation.
 *
 * <p>Both packages are extracted and validated before either installer starts.
 * If the rootfs commit fails after the native version has been published, the
 * native version is rolled back to its previous pointer so a partial bundle
 * cannot be reported as ready.</p>
 */
public final class RuntimeBundlePackageInstaller {
    private final AppLayout layout;
    private final RuntimeInstaller runtimeInstaller;
    private final RootfsInstaller rootfsInstaller;

    public RuntimeBundlePackageInstaller(AppLayout layout) {
        if (layout == null) {
            throw new IllegalArgumentException("应用目录不能为空");
        }
        this.layout = layout;
        this.runtimeInstaller = new RuntimeInstaller(layout);
        this.rootfsInstaller = new RootfsInstaller(layout);
    }

    public RuntimeInstaller.InstallResult installFromAssets(
            RuntimeAssetExtractor.AssetSource assets,
            File extractionParent,
            String runtimeVersion,
            String rootfsVersion,
            boolean runtimeStopped
    ) throws IOException {
        if (!runtimeStopped) {
            throw new IllegalStateException("运行环境必须先停止才能安装完整运行环境");
        }
        if (assets == null) {
            throw new IllegalArgumentException("运行环境资源源不能为空");
        }
        if (extractionParent == null) {
            throw new IllegalArgumentException("运行环境解包父目录不能为空");
        }
        if (!extractionParent.exists()
                && !extractionParent.mkdirs()
                && !extractionParent.isDirectory()) {
            throw new IOException("无法创建运行环境解包父目录: " + extractionParent);
        }

        File extractionRoot = new File(
                extractionParent,
                "bundle-" + UUID.randomUUID()
        );
        String previousRuntimeVersion = layout.currentVersion();
        String previousRootfsVersion = layout.currentRootfsVersion();
        boolean runtimeCommitted = false;
        boolean rootfsCommitted = false;
        try {
            RuntimeAssetExtractor.ExtractedPackage runtime =
                    RuntimeAssetExtractor.extract(
                            assets,
                            new File(extractionRoot, "runtime"),
                            runtimeVersion
                    );
            RootfsAssetExtractor.ExtractedPackage rootfs =
                    RootfsAssetExtractor.extract(
                            assets,
                            new File(extractionRoot, "rootfs"),
                            rootfsVersion
                    );
            rootfsVersion = rootfs.manifest().version();

            layout.ensureDirectories();
            layout.journal().write(
                    InstallJournal.Phase.PREPARING,
                    runtimeVersion,
                    "准备安装 native runtime 和 rootfs"
            );
            File currentNativeDir = layout.currentVersionDirectory();
            boolean reuseInstalledNative = runtimeVersion.equals(previousRuntimeVersion)
                    && currentNativeDir != null
                    && currentNativeDir.isDirectory()
                    && !rootfsVersion.equals(previousRootfsVersion);
            if (!reuseInstalledNative) {
                RuntimeInstaller.InstallResult nativeResult = runtimeInstaller.install(
                        runtime.runtimeRoot(),
                        runtime.manifest(),
                        true
                );
                if (nativeResult != RuntimeInstaller.InstallResult.COMMITTED) {
                    return nativeResult;
                }
                runtimeCommitted = true;
            }

            RuntimeInstaller.InstallResult rootfsResult = rootfsInstaller.install(
                    rootfs.rootfsRoot(),
                    rootfs.manifest(),
                    true
            );
            if (rootfsResult != RuntimeInstaller.InstallResult.COMMITTED) {
                if (runtimeCommitted) {
                    rollbackNative(
                            runtimeVersion,
                            previousRuntimeVersion,
                            rootfsVersion,
                            previousRootfsVersion
                    );
                }
                return rootfsResult;
            }
            rootfsCommitted = true;
            layout.journal().write(
                    InstallJournal.Phase.COMMITTED,
                    runtimeVersion,
                    "native runtime 和 rootfs 安装已提交"
            );
            return RuntimeInstaller.InstallResult.COMMITTED;
        } catch (IOException | RuntimeException failure) {
            if (rootfsCommitted) {
                try {
                    rootfsInstaller.rollbackCommittedVersion(
                            rootfsVersion,
                            previousRootfsVersion
                    );
                } catch (IOException rollbackFailure) {
                    failure.addSuppressed(rollbackFailure);
                }
            }
            if (runtimeCommitted) {
                try {
                    runtimeInstaller.rollbackCommittedVersion(
                            runtimeVersion,
                            previousRuntimeVersion
                    );
                } catch (IOException rollbackFailure) {
                    failure.addSuppressed(rollbackFailure);
                }
            }
            try {
                layout.journal().write(
                        InstallJournal.Phase.FAILED,
                        runtimeVersion,
                        failure.getMessage() == null
                                ? "完整运行环境安装失败"
                                : failure.getMessage()
                );
            } catch (IOException journalFailure) {
                failure.addSuppressed(journalFailure);
            }
            throw failure;
        } finally {
            deleteRecursively(extractionRoot);
        }
    }

    private void rollbackNative(
            String runtimeVersion,
            String previousRuntimeVersion,
            String rootfsVersion,
            String previousRootfsVersion
    ) throws IOException {
        try {
            runtimeInstaller.rollbackCommittedVersion(
                    runtimeVersion,
                    previousRuntimeVersion
            );
        } catch (IOException rollbackFailure) {
            rollbackFailure.addSuppressed(new IOException(
                    "rootfs 版本未提交，之前的 rootfs 指针保持为 "
                            + previousRootfsVersion
            ));
            throw rollbackFailure;
        }
        layout.journal().write(
                InstallJournal.Phase.FAILED,
                runtimeVersion,
                "rootfs 安装失败，已回滚 native runtime"
        );
    }

    private static void deleteRecursively(File file) throws IOException {
        if (!file.exists()) {
            return;
        }
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) {
                deleteRecursively(child);
            }
        }
        if (!file.delete()) {
            throw new IOException("无法清理完整运行环境解包目录: " + file);
        }
    }
}
