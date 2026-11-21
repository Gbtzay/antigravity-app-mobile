package io.github.antigravitymobile.runtime;

import org.junit.Test;

import java.io.File;
import java.nio.file.Files;
import java.util.Collections;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public final class GuestLauncherTest {
    @Test
    public void startsWithoutShellAndStopsAChildProcess() throws Exception {
        String javaExecutable = new File(
                new File(System.getProperty("java.home"), "bin"),
                isWindows() ? "java.exe" : "java"
        ).getAbsolutePath();
        File workingDirectory = Files.createTempDirectory("guest-launcher").toFile();
        GuestLaunchSpec spec = new GuestLaunchSpec(
                new File(javaExecutable),
                java.util.Arrays.asList(
                        "-cp",
                        System.getProperty("java.class.path"),
                        SleepMain.class.getName()
                ),
                Collections.singletonMap("ANTIGRAVITY_TEST", "1"),
                workingDirectory
        );
        Process process = new GuestLauncher().start(spec);
        try {
            assertTrue(process.isAlive());
            new GuestLauncher().stop(process, 2_000);
            assertFalse(process.isAlive());
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
            delete(workingDirectory);
        }
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }

    private static void delete(File file) {
        if (!file.exists()) {
            return;
        }
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) {
                delete(child);
            }
        }
        file.delete();
    }

    public static final class SleepMain {
        public static void main(String[] args) throws Exception {
            Thread.sleep(30_000L);
        }
    }
}
