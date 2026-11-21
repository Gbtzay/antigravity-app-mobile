package io.github.antigravitymobile.install;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Properties;
import java.util.UUID;

/**
 * Small crash-recovery record for install transactions.
 */
public final class InstallJournal {
    public enum Phase {
        PREPARING,
        COPYING,
        VERIFIED,
        COMMITTED,
        FAILED
    }

    private final File file;

    public InstallJournal(File file) {
        this.file = file.getAbsoluteFile();
    }

    public File file() {
        return file;
    }

    public synchronized void write(Phase phase, String version, String message) throws IOException {
        if (phase == null) {
            throw new IllegalArgumentException("安装阶段不能为空");
        }
        ArtifactManifest.validateVersion(version);
        Properties properties = new Properties();
        properties.setProperty("schema", "1");
        properties.setProperty("phase", phase.name());
        properties.setProperty("version", version);
        properties.setProperty("message", sanitize(message));
        properties.setProperty("updatedAt", Long.toString(System.currentTimeMillis()));

        File parent = file.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) {
            throw new IOException("无法创建安装日志目录: " + parent);
        }
        File temporary = new File(parent, file.getName() + ".tmp-" + UUID.randomUUID());
        try (FileOutputStream output = new FileOutputStream(temporary)) {
            properties.store(output, "Antigravity runtime install journal");
        }
        try {
            Files.move(
                    temporary.toPath(),
                    file.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING
            );
        } catch (java.nio.file.AtomicMoveNotSupportedException unsupported) {
            Files.move(
                    temporary.toPath(),
                    file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING
            );
        } finally {
            if (temporary.exists() && !temporary.delete()) {
                temporary.deleteOnExit();
            }
        }
    }

    public synchronized Record read() throws IOException {
        if (!file.isFile()) {
            return null;
        }
        Properties properties = new Properties();
        try (FileInputStream input = new FileInputStream(file)) {
            properties.load(input);
        }
        if (!"1".equals(properties.getProperty("schema"))) {
            throw new IOException("不支持的安装日志版本");
        }
        Phase phase;
        try {
            phase = Phase.valueOf(properties.getProperty("phase", ""));
        } catch (IllegalArgumentException invalid) {
            throw new IOException("安装日志阶段无效", invalid);
        }
        String version = properties.getProperty("version");
        try {
            ArtifactManifest.validateVersion(version);
        } catch (IllegalArgumentException invalid) {
            throw new IOException("安装日志版本无效", invalid);
        }
        long updatedAt;
        try {
            updatedAt = Long.parseLong(properties.getProperty("updatedAt", ""));
        } catch (NumberFormatException invalid) {
            throw new IOException("安装日志时间无效", invalid);
        }
        return new Record(
                phase,
                version,
                properties.getProperty("message", ""),
                updatedAt
        );
    }

    private static String sanitize(String message) {
        if (message == null) {
            return "";
        }
        return message.replace('\r', ' ').replace('\n', ' ');
    }

    public static final class Record {
        private final Phase phase;
        private final String version;
        private final String message;
        private final long updatedAt;

        private Record(Phase phase, String version, String message, long updatedAt) {
            this.phase = phase;
            this.version = version;
            this.message = message;
            this.updatedAt = updatedAt;
        }

        public Phase phase() {
            return phase;
        }

        public String version() {
            return version;
        }

        public String message() {
            return message;
        }

        public long updatedAt() {
            return updatedAt;
        }
    }
}
