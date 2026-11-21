package io.github.antigravitymobile.runtime;

import io.github.antigravitymobile.install.RuntimeInstaller;
import org.junit.Test;

import java.io.File;
import java.nio.file.Files;
import java.util.Collections;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public final class RuntimeServiceCoordinatorTest {
    @Test
    public void serializesInstallStartAndStop() throws Exception {
        FakeProcess process = new FakeProcess();
        RuntimeServiceCoordinator coordinator = coordinator(process, false);
        try {
            Future<?> install = coordinator.install(() -> RuntimeInstaller.InstallResult.COMMITTED);
            install.get(2, TimeUnit.SECONDS);
            assertEquals(
                    RuntimeServiceCoordinator.InstallPhase.READY,
                    coordinator.snapshot().installPhase()
            );

            Future<?> start = coordinator.start(RuntimeServiceCoordinatorTest::spec);
            start.get(2, TimeUnit.SECONDS);
            assertEquals(RuntimeState.Phase.RUNNING, coordinator.snapshot().runtimeState().phase());

            Future<?> stop = coordinator.stop(100L);
            stop.get(2, TimeUnit.SECONDS);
            assertEquals(RuntimeState.Phase.STOPPED, coordinator.snapshot().runtimeState().phase());
            assertFalse(process.isAlive());
        } finally {
            coordinator.close();
        }
    }

    @Test
    public void startBeforeInstallFailsWithoutLaunching() throws Exception {
        FakeProcess process = new FakeProcess();
        RuntimeServiceCoordinator coordinator = coordinator(process, false);
        try {
            try {
                coordinator.start(RuntimeServiceCoordinatorTest::spec).get(2, TimeUnit.SECONDS);
                fail("未安装运行环境不能启动");
            } catch (java.util.concurrent.ExecutionException expected) {
                assertTrue(expected.getCause() instanceof IllegalStateException);
            }
            assertFalse(process.started);
            assertEquals(RuntimeState.Phase.STOPPED, coordinator.snapshot().runtimeState().phase());
        } finally {
            coordinator.close();
        }
    }

    @Test
    public void failedInstallPublishesFailedPhase() throws Exception {
        RuntimeServiceCoordinator coordinator = coordinator(new FakeProcess(), false);
        try {
            try {
                coordinator.install(() -> {
                    throw new java.io.IOException("摘要不符");
                }).get(2, TimeUnit.SECONDS);
                fail("失败安装应传播错误");
            } catch (java.util.concurrent.ExecutionException expected) {
                assertEquals("摘要不符", expected.getCause().getMessage());
            }
            assertEquals(
                    RuntimeServiceCoordinator.InstallPhase.FAILED,
                    coordinator.snapshot().installPhase()
            );
            assertEquals("摘要不符", coordinator.snapshot().message());
        } finally {
            coordinator.close();
        }
    }

    @Test
    public void processExitIsObservedAfterStart() throws Exception {
        FakeProcess process = new FakeProcess();
        RuntimeServiceCoordinator coordinator = coordinator(process, true);
        try {
            coordinator.start(RuntimeServiceCoordinatorTest::spec).get(2, TimeUnit.SECONDS);
            process.exit(7);
            waitForPhase(coordinator, RuntimeState.Phase.CRASHED);
            assertTrue(coordinator.snapshot().message().contains("7"));
        } finally {
            coordinator.close();
        }
    }

    @Test
    public void probeRecordsOutputAndReportsSuccessOnZeroExit() throws Exception {
        FakeProcess process = new FakeProcess("probe: shell=ready\nprobe: filesystem=ok\n", "");
        RuntimeServiceCoordinator coordinator = coordinator(process, true);
        try {
            coordinator.probe(RuntimeServiceCoordinatorTest::spec).get(2, TimeUnit.SECONDS);
            process.exit(0);
            waitForMessage(coordinator, "运行环境探测通过");
            assertEquals(RuntimeState.Phase.STOPPED, coordinator.snapshot().runtimeState().phase());
            assertTrue(coordinator.snapshot().recentLogs().stream()
                    .anyMatch(line -> line.contains("probe: filesystem=ok")));
        } finally {
            coordinator.close();
        }
    }

    @Test
    public void explicitStopDoesNotGetOverwrittenByNonZeroSignalExit() throws Exception {
        FakeProcess process = new FakeProcess("", "", 143);
        RuntimeServiceCoordinator coordinator = coordinator(process, true);
        try {
            coordinator.start(RuntimeServiceCoordinatorTest::spec).get(2, TimeUnit.SECONDS);
            coordinator.stop(100L).get(2, TimeUnit.SECONDS);
            Thread.sleep(60L);
            assertEquals(RuntimeState.Phase.STOPPED, coordinator.snapshot().runtimeState().phase());
            assertEquals("运行环境已停止", coordinator.snapshot().message());
        } finally {
            coordinator.close();
        }
    }

    private static RuntimeServiceCoordinator coordinator(
            FakeProcess process,
            boolean initiallyInstalled
    ) {
        RuntimeController controller = new RuntimeController(new RuntimeController.ProcessPort() {
            @Override
            public Process start(GuestLaunchSpec spec) {
                process.started = true;
                return process;
            }

            @Override
            public void stop(Process value, long timeoutMillis) {
                value.destroy();
            }
        });
        return new RuntimeServiceCoordinator(controller, initiallyInstalled);
    }

    private static GuestLaunchSpec spec() throws java.io.IOException {
        File executable = new File(
                new File(System.getProperty("java.home"), "bin"),
                System.getProperty("os.name", "").toLowerCase().contains("win")
                        ? "java.exe"
                        : "java"
        );
        return new GuestLaunchSpec(
                executable,
                Collections.emptyList(),
                Collections.emptyMap(),
                Files.createTempDirectory("runtime-service").toFile()
        );
    }

    private static void waitForPhase(
            RuntimeServiceCoordinator coordinator,
            RuntimeState.Phase phase
    ) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2L);
        while (System.nanoTime() < deadline) {
            if (coordinator.snapshot().runtimeState().phase() == phase) {
                return;
            }
            Thread.sleep(10L);
        }
        assertEquals(phase, coordinator.snapshot().runtimeState().phase());
    }

    private static void waitForMessage(
            RuntimeServiceCoordinator coordinator,
            String expected
    ) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2L);
        while (System.nanoTime() < deadline) {
            if (expected.equals(coordinator.snapshot().message())) {
                return;
            }
            Thread.sleep(10L);
        }
        assertEquals(expected, coordinator.snapshot().message());
    }

    private static final class FakeProcess extends Process {
        private final byte[] stdoutBytes;
        private final byte[] stderrBytes;
        private final int destroyExitCode;
        private volatile boolean alive = true;
        private volatile boolean started;
        private volatile int code;

        private FakeProcess() {
            this("", "", 0);
        }

        private FakeProcess(String stdout, String stderr) {
            this(stdout, stderr, 0);
        }

        private FakeProcess(String stdout, String stderr, int destroyExitCode) {
            this.stdoutBytes = stdout.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            this.stderrBytes = stderr.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            this.destroyExitCode = destroyExitCode;
        }

        @Override
        public java.io.OutputStream getOutputStream() {
            return new java.io.OutputStream() {
                @Override
                public void write(int value) {
                }
            };
        }

        @Override
        public java.io.InputStream getInputStream() {
            return new java.io.ByteArrayInputStream(stdoutBytes);
        }

        @Override
        public java.io.InputStream getErrorStream() {
            return new java.io.ByteArrayInputStream(stderrBytes);
        }

        @Override
        public int waitFor() throws InterruptedException {
            while (alive) {
                Thread.sleep(5L);
            }
            return code;
        }

        @Override
        public boolean waitFor(long timeout, TimeUnit unit) {
            if (alive) {
                try {
                    Thread.sleep(Math.min(unit.toMillis(timeout), 20L));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
            return !alive;
        }

        @Override
        public int exitValue() {
            if (alive) {
                throw new IllegalThreadStateException();
            }
            return code;
        }

        @Override
        public void destroy() {
            exit(destroyExitCode);
        }

        @Override
        public Process destroyForcibly() {
            exit(destroyExitCode);
            return this;
        }

        @Override
        public boolean isAlive() {
            return alive;
        }

        private void exit(int code) {
            this.code = code;
            alive = false;
        }
    }
}
