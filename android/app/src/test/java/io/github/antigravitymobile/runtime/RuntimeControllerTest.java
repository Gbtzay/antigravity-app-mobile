package io.github.antigravitymobile.runtime;

import org.junit.Test;

import java.io.File;
import java.nio.file.Files;
import java.util.Collections;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public final class RuntimeControllerTest {
    @Test
    public void assignsSessionAndRejectsDuplicateStart() throws Exception {
        FakeProcess process = new FakeProcess();
        RuntimeController controller = new RuntimeController(new FakeProcessPort(process));

        long session = controller.start(spec());

        assertTrue(session > 0L);
        assertEquals(RuntimeState.Phase.RUNNING, controller.state().phase());
        assertEquals(session, controller.state().sessionId());
        try {
            controller.start(spec());
            fail("第二次启动应被拒绝");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("启动"));
        }
    }

    @Test
    public void stopWaitsForProcessAndDetachesDisplay() throws Exception {
        FakeProcess process = new FakeProcess();
        RuntimeController controller = new RuntimeController(new FakeProcessPort(process));
        long session = controller.start(spec());

        controller.attachDisplay(session);
        assertTrue(controller.state().displayAttached());
        controller.stop(100L);

        assertFalse(process.isAlive());
        assertEquals(RuntimeState.Phase.STOPPED, controller.state().phase());
        assertFalse(controller.state().displayAttached());
        assertEquals(0L, controller.state().sessionId());
    }

    @Test
    public void ignoresStaleDisplayAndExitEvents() throws Exception {
        FakeProcess first = new FakeProcess();
        FakeProcessPort port = new FakeProcessPort(first);
        RuntimeController controller = new RuntimeController(port);
        long firstSession = controller.start(spec());
        controller.stop(100L);

        FakeProcess second = new FakeProcess();
        port.next = second;
        long secondSession = controller.start(spec());
        assertNotEquals(firstSession, secondSession);

        controller.attachDisplay(firstSession);
        controller.processExited(firstSession, 1);
        assertEquals(RuntimeState.Phase.RUNNING, controller.state().phase());
        assertFalse(controller.state().displayAttached());

        controller.attachDisplay(secondSession);
        assertTrue(controller.state().displayAttached());
        controller.processExited(secondSession, 0);
        assertEquals(RuntimeState.Phase.STOPPED, controller.state().phase());
        assertEquals(0L, controller.state().sessionId());
    }

    @Test
    public void launchFailureLeavesCrashedStateWithoutSession() throws Exception {
        RuntimeController controller = new RuntimeController(new FakeProcessPort(null));

        try {
            controller.start(spec());
            fail("启动失败应抛出异常");
        } catch (java.io.IOException expected) {
            assertEquals(RuntimeState.Phase.CRASHED, controller.state().phase());
            assertEquals(0L, controller.state().sessionId());
            assertFalse(controller.state().displayAttached());
        }
    }

    private static GuestLaunchSpec spec() throws Exception {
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
                Files.createTempDirectory("runtime-controller").toFile()
        );
    }

    private static final class FakeProcessPort implements RuntimeController.ProcessPort {
        private FakeProcess next;

        private FakeProcessPort(FakeProcess next) {
            this.next = next;
        }

        @Override
        public Process start(GuestLaunchSpec spec) throws java.io.IOException {
            if (next == null) {
                throw new java.io.IOException("simulated launch failure");
            }
            return next;
        }

        @Override
        public void stop(Process process, long timeoutMillis) {
            process.destroy();
        }
    }

    private static final class FakeProcess extends Process {
        private boolean alive = true;

        @Override
        public OutputStream getOutputStream() {
            return new OutputStream();
        }

        @Override
        public InputStream getInputStream() {
            return new InputStream();
        }

        @Override
        public InputStream getErrorStream() {
            return new InputStream();
        }

        @Override
        public int waitFor() {
            alive = false;
            return 0;
        }

        @Override
        public boolean waitFor(long timeout, java.util.concurrent.TimeUnit unit) {
            alive = false;
            return true;
        }

        @Override
        public int exitValue() {
            if (alive) {
                throw new IllegalThreadStateException("still alive");
            }
            return 0;
        }

        @Override
        public void destroy() {
            alive = false;
        }

        @Override
        public Process destroyForcibly() {
            alive = false;
            return this;
        }

        @Override
        public boolean isAlive() {
            return alive;
        }
    }

    private static final class OutputStream extends java.io.OutputStream {
        @Override
        public void write(int value) {
        }
    }

    private static final class InputStream extends java.io.InputStream {
        @Override
        public int read() {
            return -1;
        }
    }
}
