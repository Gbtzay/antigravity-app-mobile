package io.github.antigravitymobile.runtime;

import java.io.IOException;

/**
 * Single owner for one guest process session.
 *
 * <p>The Android service will call this class from its serialized command
 * executor. The controller itself synchronizes state transitions so stale
 * display or process callbacks cannot change a later session.</p>
 */
public final class RuntimeController {
    public interface ProcessPort {
        Process start(GuestLaunchSpec spec) throws IOException;

        void stop(Process process, long timeoutMillis) throws IOException;
    }

    private final ProcessPort processPort;
    private RuntimeState state = RuntimeState.stopped();
    private Process process;
    private long nextSessionId;

    public RuntimeController(GuestLauncher launcher) {
        this(portFor(launcher));
    }

    public RuntimeController(ProcessPort processPort) {
        if (processPort == null) {
            throw new IllegalArgumentException("进程端口不能为空");
        }
        this.processPort = processPort;
    }

    public synchronized RuntimeState state() {
        return state;
    }

    public synchronized Process activeProcess(long sessionId) {
        return matchesActiveSession(sessionId) ? process : null;
    }

    public synchronized long start(GuestLaunchSpec spec) throws IOException {
        require(
                state.phase() == RuntimeState.Phase.STOPPED
                        || state.phase() == RuntimeState.Phase.CRASHED,
                "当前运行状态不允许启动"
        );
        if (spec == null) {
            throw new IllegalArgumentException("访客启动规格不能为空");
        }

        long sessionId = ++nextSessionId;
        state = RuntimeState.starting(sessionId);
        try {
            process = processPort.start(spec);
            if (process == null) {
                throw new IOException("进程端口返回空进程");
            }
            state = RuntimeState.running(sessionId);
            return sessionId;
        } catch (IOException | RuntimeException failure) {
            process = null;
            state = RuntimeState.crashed(failure.getMessage());
            if (failure instanceof IOException) {
                throw (IOException) failure;
            }
            throw failure;
        }
    }

    public synchronized void stop(long timeoutMillis) throws IOException {
        if (timeoutMillis < 0) {
            throw new IllegalArgumentException("停止超时时间不能为负数");
        }
        if (state.phase() == RuntimeState.Phase.STOPPED) {
            return;
        }
        if (process == null) {
            state = RuntimeState.stopped();
            return;
        }

        long sessionId = state.sessionId();
        state = RuntimeState.stopping(sessionId);
        try {
            processPort.stop(process, timeoutMillis);
            if (process.isAlive()) {
                throw new IOException("进程端口返回前访客进程仍在运行");
            }
            process = null;
            state = RuntimeState.stopped();
        } catch (IOException | RuntimeException failure) {
            state = RuntimeState.crashed(failure.getMessage());
            if (failure instanceof IOException) {
                throw (IOException) failure;
            }
            throw failure;
        }
    }

    public synchronized void attachDisplay(long sessionId) {
        if (matchesActiveSession(sessionId)) {
            state = state.withDisplayAttached(true);
        }
    }

    public synchronized void detachDisplay(long sessionId) {
        if (matchesActiveSession(sessionId)) {
            state = state.withDisplayAttached(false);
        }
    }

    /**
     * Records an actual child exit. Exit events for old sessions are ignored.
     *
     * @return {@code true} if the exit matched the active session and updated state.
     */
    public synchronized boolean processExited(long sessionId, int exitCode) {
        if (!matchesActiveSession(sessionId)) {
            return false;
        }
        process = null;
        if (exitCode == 0) {
            state = RuntimeState.stopped();
        } else {
            state = RuntimeState.crashed("运行环境异常退出，退出码=" + exitCode);
        }
        return true;
    }

    private boolean matchesActiveSession(long sessionId) {
        return sessionId != 0L
                && state.sessionId() == sessionId
                && (state.phase() == RuntimeState.Phase.STARTING
                || state.phase() == RuntimeState.Phase.RUNNING
                || state.phase() == RuntimeState.Phase.STOPPING);
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalStateException(message);
        }
    }

    private static ProcessPort portFor(GuestLauncher launcher) {
        if (launcher == null) {
            throw new IllegalArgumentException("访客启动器不能为空");
        }
        return new ProcessPort() {
            @Override
            public Process start(GuestLaunchSpec spec) throws IOException {
                return launcher.start(spec);
            }

            @Override
            public void stop(Process process, long timeoutMillis) throws IOException {
                launcher.stop(process, timeoutMillis);
            }
        };
    }
}
