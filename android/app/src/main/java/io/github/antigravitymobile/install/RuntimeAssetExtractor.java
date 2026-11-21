package io.github.antigravitymobile.install;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;

/**
 * Extracts only the runtime files named by a packaged collector manifest.
 *
 * <p>The source abstraction is deliberately small so Android's
 * {@code AssetManager} can be adapted without coupling the transaction core
 * to an Activity or Service.</p>
 */
public final class RuntimeAssetExtractor {
    public interface AssetSource {
        InputStream open(String path) throws IOException;
    }

    public static final class ExtractedPackage {
        private final File runtimeRoot;
        private final ArtifactManifest manifest;

        private ExtractedPackage(File runtimeRoot, ArtifactManifest manifest) {
            this.runtimeRoot = runtimeRoot;
            this.manifest = manifest;
        }

        public File runtimeRoot() {
            return runtimeRoot;
        }

        public ArtifactManifest manifest() {
            return manifest;
        }
    }

    private RuntimeAssetExtractor() {
    }

    public static ExtractedPackage extract(
            AssetSource assets,
            File destinationRoot,
            String version
    ) throws IOException {
        if (assets == null) {
            throw new IllegalArgumentException("运行环境资源源不能为空");
        }
        File destination = requireEmptyDirectory(destinationRoot);
        ArtifactManifest manifest;
        InputStream manifestInput;
        try {
            manifestInput = assets.open("manifest.json");
        } catch (IOException missing) {
            throw new IOException("运行环境清单资源不存在", missing);
        }
        if (manifestInput == null) {
            throw new IOException("运行环境清单资源不存在");
        }
        try (InputStream input = manifestInput) {
            manifest = RuntimeManifestReader.read(input, version);
        }

        for (ArtifactManifest.Entry entry : manifest.entries()) {
            File output = contained(destination, entry.path());
            File parent = output.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()
                    && !parent.isDirectory()) {
                throw new IOException("无法创建运行环境资源目录: " + parent);
            }
            InputStream raw;
            try {
                raw = assets.open("runtime/" + entry.path());
            } catch (IOException missing) {
                throw new IOException("运行环境资源不存在: " + entry.path(), missing);
            }
            if (raw == null) {
                throw new IOException("运行环境资源不存在: " + entry.path());
            }
            try (InputStream assetInput = raw;
                 BufferedInputStream input = new BufferedInputStream(assetInput);
                 BufferedOutputStream outputStream =
                         new BufferedOutputStream(Files.newOutputStream(output.toPath()))) {
                byte[] buffer = new byte[16 * 1024];
                int read;
                while ((read = input.read(buffer)) != -1) {
                    outputStream.write(buffer, 0, read);
                }
            }
            if (!output.setReadable(true, false) || !output.setExecutable(true, false)) {
                throw new IOException("无法设置运行环境资源权限: " + entry.path());
            }
        }
        return new ExtractedPackage(destination, manifest);
    }

    private static File requireEmptyDirectory(File value) throws IOException {
        if (value == null) {
            throw new IllegalArgumentException("运行环境解包目录不能为空");
        }
        File directory = value.getCanonicalFile();
        if (directory.exists()) {
            if (!directory.isDirectory()) {
                throw new IOException("运行环境解包路径不是目录: " + directory);
            }
            String[] children = directory.list();
            if (children != null && children.length != 0) {
                throw new IOException("运行环境解包目录必须为空: " + directory);
            }
        } else if (!directory.mkdirs() && !directory.isDirectory()) {
            throw new IOException("无法创建运行环境解包目录: " + directory);
        }
        return directory;
    }

    private static File contained(File root, String relative) throws IOException {
        File candidate = new File(root, relative).getCanonicalFile();
        String rootPath = root.getCanonicalPath();
        String candidatePath = candidate.getCanonicalPath();
        if (!candidatePath.equals(rootPath)
                && !candidatePath.startsWith(rootPath + File.separator)) {
            throw new IOException("运行环境资源路径越界: " + relative);
        }
        return candidate;
    }
}
