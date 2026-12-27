package io.github.antigravitymobile.install;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * Stable private-directory layout for runtime versions and user data.
 *
 * <p>The current pointer is a small text file rather than a symlink so that
 * it can be replaced atomically on Android filesystems. HOME and projects are
 * deliberately outside the version directories and are never removed by an
 * install.</p>
 */
public final class AppLayout {
    private final File root;
    private final File runtime;
    private final File versions;
    private final File staging;
    private final File currentPointer;
    private final File rootfs;
    private final File rootfsVersions;
    private final File rootfsStaging;
    private final File currentRootfsPointer;
    private final File client;
    private final File clientVersions;
    private final File clientStaging;
    private final File currentClientPointer;
    private final File tmp;
    private final File shm;
    private final File libAlias;
    private final File logs;
    private final File home;
    private final File projects;
    private final InstallJournal journal;

    public AppLayout(File root) {
        this.root = root.getAbsoluteFile();
        this.runtime = new File(this.root, "runtime");
        this.versions = new File(runtime, "versions");
        this.staging = new File(runtime, ".staging");
        this.currentPointer = new File(runtime, "current.txt");
        this.rootfs = new File(runtime, "rootfs");
        this.rootfsVersions = new File(rootfs, "versions");
        this.rootfsStaging = new File(rootfs, ".staging");
        this.currentRootfsPointer = new File(rootfs, "current.txt");
        this.client = new File(this.root, "client");
        this.clientVersions = new File(client, "versions");
        this.clientStaging = new File(client, ".staging");
        this.currentClientPointer = new File(client, "current.txt");
        this.tmp = new File(runtime, "tmp");
        this.shm = new File(runtime, "shm");
        this.libAlias = new File(runtime, "lib-alias");
        this.logs = new File(this.root, "logs");
        this.home = new File(this.root, "home");
        this.projects = new File(this.root, "projects");
        this.journal = new InstallJournal(new File(runtime, "install-journal.properties"));
    }

    public File rootDirectory() {
        return root;
    }

    public File runtimeDirectory() {
        return runtime;
    }

    public File versionsDirectory() {
        return versions;
    }

    public File stagingDirectory() {
        return staging;
    }

    public File currentPointer() {
        return currentPointer;
    }

    public File rootfsDirectory() {
        return rootfs;
    }

    public File rootfsVersionsDirectory() {
        return rootfsVersions;
    }

    public File rootfsStagingDirectory() {
        return rootfsStaging;
    }

    public File currentRootfsPointer() {
        return currentRootfsPointer;
    }

    public File clientDirectory() {
        return client;
    }

    public File clientVersionsDirectory() {
        return clientVersions;
    }

    public File clientStagingDirectory() {
        return clientStaging;
    }

    public File currentClientPointer() {
        return currentClientPointer;
    }

    public File journalFile() {
        return journal.file();
    }

    public InstallJournal journal() {
        return journal;
    }

    public File homeDirectory() {
        return home;
    }

    public File projectsDirectory() {
        return projects;
    }

    public File tmpDirectory() {
        return tmp;
    }

    public File shmDirectory() {
        return shm;
    }

    public File libAliasDirectory() {
        return libAlias;
    }

    public File logsDirectory() {
        return logs;
    }

    public void ensureDirectories() throws IOException {
        ensureDirectory(root);
        ensureDirectory(runtime);
        ensureDirectory(versions);
        ensureDirectory(staging);
        ensureDirectory(rootfs);
        ensureDirectory(rootfsVersions);
        ensureDirectory(rootfsStaging);
        ensureDirectory(client);
        ensureDirectory(clientVersions);
        ensureDirectory(clientStaging);
        ensureDirectory(tmp);
        ensureDirectory(shm);
        ensureDirectory(libAlias);
        ensureDirectory(logs);
        ensureDirectory(home);
        ensureDirectory(projects);
    }

    public String currentVersion() throws IOException {
        if (!currentPointer.isFile()) {
            return null;
        }
        String version = new String(
                Files.readAllBytes(currentPointer.toPath()),
                StandardCharsets.UTF_8
        ).trim();
        if (version.isEmpty()) {
            throw new IOException("当前运行环境指针为空");
        }
        try {
            ArtifactManifest.validateVersion(version);
        } catch (IllegalArgumentException invalid) {
            throw new IOException("当前运行环境指针非法", invalid);
        }
        return version;
    }

    public File currentVersionDirectory() throws IOException {
        String version = currentVersion();
        return version == null ? null : new File(versions, version);
    }

    public String currentRootfsVersion() throws IOException {
        if (!currentRootfsPointer.isFile()) {
            return null;
        }
        String version = new String(
                Files.readAllBytes(currentRootfsPointer.toPath()),
                StandardCharsets.UTF_8
        ).trim();
        if (version.isEmpty()) {
            throw new IOException("当前 rootfs 指针为空");
        }
        try {
            ArtifactManifest.validateVersion(version);
        } catch (IllegalArgumentException invalid) {
            throw new IOException("当前 rootfs 指针非法", invalid);
        }
        return version;
    }

    public File currentRootfsDirectory() throws IOException {
        String version = currentRootfsVersion();
        return version == null ? null : new File(rootfsVersions, version);
    }

    public String currentClientVersion() throws IOException {
        if (!currentClientPointer.isFile()) {
            return null;
        }
        String version = new String(
                Files.readAllBytes(currentClientPointer.toPath()),
                StandardCharsets.UTF_8
        ).trim();
        if (version.isEmpty()) {
            throw new IOException("当前客户端指针为空");
        }
        try {
            ArtifactManifest.validateVersion(version);
        } catch (IllegalArgumentException invalid) {
            throw new IOException("当前客户端指针非法", invalid);
        }
        return version;
    }

    public File currentClientDirectory() throws IOException {
        String version = currentClientVersion();
        return version == null ? null : new File(clientVersions, version);
    }

    public File browserBridgeDirectory() {
        return new File(tmp, "browser-bridge");
    }

    public File updaterBridgeDirectory() {
        return new File(tmp, "updater-bridge");
    }

    public File updaterCachePendingDirectory() {
        return new File(new File(new File(tmp, "cache"), "antigravity-updater"), "pending");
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
}
