package io.github.antigravitymobile.install;

import java.io.File;
import java.io.IOException;
import java.util.UUID;

/**
 * Connects a packaged runtime directory and its collector manifest to the
 * transactional installer.
 */
public final class RuntimePackageInstaller {
    private final RuntimeInstaller installer;

    public RuntimePackageInstaller(AppLayout layout) {
        this.installer = new RuntimeInstaller(layout);
    }

    /**
     * Installs a directory whose paths match the manifest keys, for example
     * {@code arm64-v8a/libproot.so}.
     */
    public RuntimeInstaller.InstallResult install(
            File runtimeRoot,
            File manifestFile,
            String version,
            boolean runtimeStopped
    ) throws IOException {
        ArtifactManifest manifest = RuntimeManifestReader.read(manifestFile, version);
        return installer.install(runtimeRoot, manifest, runtimeStopped);
    }

    /**
     * Extracts an APK-style asset package into a unique temporary directory,
     * installs it transactionally, and removes the extraction directory.
     */
    public RuntimeInstaller.InstallResult installFromAssets(
            RuntimeAssetExtractor.AssetSource assets,
            File extractionParent,
            String version,
            boolean runtimeStopped
    ) throws IOException {
        if (!runtimeStopped) {
            throw new IllegalStateException("运行环境必须先停止才能安装");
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
                version + "-" + UUID.randomUUID()
        );
        try {
            RuntimeAssetExtractor.ExtractedPackage extracted =
                    RuntimeAssetExtractor.extract(assets, extractionRoot, version);
            return installer.install(
                    extracted.runtimeRoot(),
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
            throw new IOException("无法清理运行环境解包目录: " + file);
        }
    }
}
