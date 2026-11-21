package io.github.antigravitymobile.install;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;

/**
 * Extracts the host-generated rootfs asset package without following links.
 */
public final class RootfsAssetExtractor {
    public static final class ExtractedPackage {
        private final File rootfsRoot;
        private final RootfsManifest manifest;

        private ExtractedPackage(File rootfsRoot, RootfsManifest manifest) {
            this.rootfsRoot = rootfsRoot;
            this.manifest = manifest;
        }

        public File rootfsRoot() {
            return rootfsRoot;
        }

        public RootfsManifest manifest() {
            return manifest;
        }
    }

    private RootfsAssetExtractor() {
    }

    public static ExtractedPackage extract(
            RuntimeAssetExtractor.AssetSource assets,
            File destinationRoot,
            String version
    ) throws IOException {
        if (assets == null) {
            throw new IllegalArgumentException("rootfs 资源源不能为空");
        }
        File destination = requireEmptyDirectory(destinationRoot);
        InputStream manifestStream;
        try {
            manifestStream = assets.open("rootfs-manifest.json");
        } catch (IOException missing) {
            throw new IOException("rootfs 清单资源不存在", missing);
        }
        if (manifestStream == null) {
            throw new IOException("rootfs 清单资源不存在");
        }
        RootfsManifest manifest;
        try (InputStream input = manifestStream) {
            manifest = RootfsManifestReader.read(input, version);
        }

        for (RootfsManifest.Entry entry : manifest.entries()) {
            File output = containedWithoutFollowingLinks(destination, entry.path());
            if (entry.type() == RootfsManifest.Type.DIRECTORY) {
                ensureDirectory(output);
                continue;
            }
            File parent = output.getParentFile();
            ensureDirectory(parent);
            if (entry.type() == RootfsManifest.Type.SYMLINK) {
                continue;
            }
            InputStream raw;
            try {
                raw = assets.open(entry.asset());
            } catch (IOException missing) {
                throw new IOException("rootfs 资源不存在: " + entry.path(), missing);
            }
            if (raw == null) {
                throw new IOException("rootfs 资源不存在: " + entry.path());
            }
            try (InputStream assetInput = raw;
                 BufferedInputStream input = new BufferedInputStream(assetInput);
                 BufferedOutputStream outputStream =
                         new BufferedOutputStream(new FileOutputStream(output))) {
                byte[] buffer = new byte[16 * 1024];
                int read;
                while ((read = input.read(buffer)) != -1) {
                    outputStream.write(buffer, 0, read);
                }
            }
        }
        return new ExtractedPackage(destination, manifest);
    }

    private static File requireEmptyDirectory(File value) throws IOException {
        if (value == null) {
            throw new IllegalArgumentException("rootfs 解包目录不能为空");
        }
        File directory = value.getCanonicalFile();
        if (directory.exists()) {
            if (!directory.isDirectory()) {
                throw new IOException("rootfs 解包路径不是目录: " + directory);
            }
            String[] children = directory.list();
            if (children != null && children.length != 0) {
                throw new IOException("rootfs 解包目录必须为空: " + directory);
            }
        } else if (!directory.mkdirs() && !directory.isDirectory()) {
            throw new IOException("无法创建 rootfs 解包目录: " + directory);
        }
        return directory;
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
                throw new IOException("rootfs 解包路径经过符号链接: " + relative);
            }
        }
        return candidate;
    }

    private static void ensureDirectory(File directory) throws IOException {
        if (directory.exists()) {
            if (!directory.isDirectory() || Files.isSymbolicLink(directory.toPath())) {
                throw new IOException("rootfs 解包路径不是普通目录: " + directory);
            }
            return;
        }
        if (!directory.mkdirs() && !directory.isDirectory()) {
            throw new IOException("无法创建 rootfs 解包目录: " + directory);
        }
    }
}
