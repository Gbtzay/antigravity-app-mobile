package io.github.antigravitymobile.install;

import java.io.File;
import java.io.IOException;
import java.util.UUID;

/**
 * Connects rootfs APK assets to the rootfs installation transaction.
 */
public final class RootfsPackageInstaller {
    private final RootfsInstaller installer;

    public RootfsPackageInstaller(AppLayout layout) {
        this.installer = new RootfsInstaller(layout);
    }

    public RuntimeInstaller.InstallResult installFromAssets(
            RuntimeAssetExtractor.AssetSource assets,
            File extractionParent,
            String version,
            boolean runtimeStopped
    ) throws IOException {
        if (!runtimeStopped) {
            throw new IllegalStateException("运行环境必须先停止才能安装 rootfs");
        }
        if (extractionParent == null) {
            throw new IllegalArgumentException("rootfs 解包父目录不能为空");
        }
        if (!extractionParent.exists()
                && !extractionParent.mkdirs()
                && !extractionParent.isDirectory()) {
            throw new IOException("无法创建 rootfs 解包父目录: " + extractionParent);
        }
        File extractionRoot = new File(
                extractionParent,
                version + "-" + UUID.randomUUID()
        );
        try {
            RootfsAssetExtractor.ExtractedPackage extracted =
                    RootfsAssetExtractor.extract(assets, extractionRoot, version);
            return installer.install(
                    extracted.rootfsRoot(),
                    extracted.manifest(),
                    true
            );
        } finally {
            deleteRecursively(extractionRoot);
        }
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
            throw new IOException("无法清理 rootfs 解包目录: " + file);
        }
    }
}
