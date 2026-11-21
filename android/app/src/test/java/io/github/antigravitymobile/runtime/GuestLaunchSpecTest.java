package io.github.antigravitymobile.runtime;

import org.junit.Test;

import java.io.File;
import java.nio.file.Files;
import java.util.Collections;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

public final class GuestLaunchSpecTest {
    @Test
    public void rejectsRelativeExecutable() throws Exception {
        File directory = Files.createTempDirectory("guest-spec").toFile();
        try {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> new GuestLaunchSpec(
                            new File("proot"),
                            Collections.emptyList(),
                            Collections.emptyMap(),
                            directory
                    )
            );
        } finally {
            directory.delete();
        }
    }

    @Test
    public void rejectsNulArguments() throws Exception {
        File executable = new File(
                new File(System.getProperty("java.home"), "bin"),
                System.getProperty("os.name", "").toLowerCase().contains("win")
                        ? "java.exe"
                        : "java"
        );
        File directory = Files.createTempDirectory("guest-spec").toFile();
        try {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> new GuestLaunchSpec(
                            executable,
                            Collections.singletonList("bad\0arg"),
                            Collections.emptyMap(),
                            directory
                    )
            );
        } finally {
            directory.delete();
        }
    }

    @Test
    public void keepsArgumentOrderAndControlledEnvironment() throws Exception {
        File executable = new File(
                new File(System.getProperty("java.home"), "bin"),
                System.getProperty("os.name", "").toLowerCase().contains("win")
                        ? "java.exe"
                        : "java"
        );
        File directory = Files.createTempDirectory("guest-spec").toFile();
        try {
            GuestLaunchSpec spec = new GuestLaunchSpec(
                    executable,
                    java.util.Arrays.asList("-version", "two"),
                    Collections.singletonMap("TMPDIR", "/private/tmp"),
                    directory
            );

            assertEquals(executable.getCanonicalFile(), spec.executable());
            assertEquals("-version", spec.arguments().get(0));
            assertEquals("two", spec.arguments().get(1));
            assertEquals("/private/tmp", spec.environment().get("TMPDIR"));
            assertEquals(directory.getCanonicalFile(), spec.workingDirectory());
        } finally {
            directory.delete();
        }
    }
}
