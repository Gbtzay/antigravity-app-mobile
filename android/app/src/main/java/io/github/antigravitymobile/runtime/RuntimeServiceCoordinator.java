package io.github.antigravitymobile.runtime;

import io.github.antigravitymobile.install.RuntimeInstaller;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Serialized command owner used by the Android runtime service.
 *
 * <p>The coordinator has no Android dependency. It keeps install and process
 * transitions on one command executor while process exit and output readers
 * run on separate monitor workers.</p>
 */
public final class RuntimeServiceCoordinator implements AutoCloseable {
    public enum InstallPhase {
        NOT_INSTALLED,
        INSTALLING,
        READY,
        FAILED
    }

    public interface InstallOperation {
        RuntimeInstaller.InstallResult install() throws IOException;
    }

    public interface LaunchSpecProvider {
        GuestLaunchSpec create() throws IOException;
    }

    private interface ThrowingOperation {
        void run() throws Exception;
    }

    public interface Listener {
        void onSnapshot(Snapshot snapshot);

        void onLog(long sessionId, boolean stderr, String line);
    }

    public static final class Snapshot {
        private final InstallPhase installPhase;
        private final RuntimeState runtimeState;
        private final String message;
        private final List<String> recentLogs;

        private Snapshot(
                InstallPhase installPhase,
                RuntimeState runtimeState,
                String message,
                List<String> recentLogs
        ) {
            this.installPhase = installPhase;
            this.runtimeState = runtimeState;
            this.message = message;
            this.recentLogs = recentLogs;
        }

        public InstallPhase installPhase() {
            return installPhase;
        }

        public RuntimeState runtimeState() {
            return runtimeState;
        }

        public String message() {
            return message;
        }

        public List<String> recentLogs() {
            return recentLogs;
        }
    }

    private static final int MAX_LOG_LINES = 64;
    private static final int MAX_LINE_LENGTH = 256;

    private final RuntimeController controller;
    private final ExecutorService commandExecutor;
    private final ExecutorService monitorExecutor;
    private final List<Listener> listeners = new CopyOnWriteArrayList<>();
    private final Deque<String> recentLogs = new ArrayDeque<>();
    private InstallPhase installPhase;
    private String message;
    private boolean closed;

    public RuntimeServiceCoordinator(RuntimeController controller, boolean initiallyInstalled) {
        if (controller == null) {
            throw new IllegalArgumentException("运行控制器不能为空");
        }
        this.controller = controller;
        this.commandExecutor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "antigravity-runtime-command");
            thread.setDaemon(true);
            return thread;
        });
        this.monitorExecutor = Executors.newCachedThreadPool(runnable -> {
            Thread thread = new Thread(runnable, "antigravity-runtime-monitor");
            thread.setDaemon(true);
            return thread;
        });
        this.installPhase = initiallyInstalled
                ? InstallPhase.READY
                : InstallPhase.NOT_INSTALLED;
        this.message = initiallyInstalled
                ? "运行环境已就绪"
                : "尚未安装运行环境";
    }

    public Snapshot snapshot() {
        synchronized (this) {
            return snapshotLocked();
        }
    }

    public void addListener(Listener listener) {
        if (listener == null) {
            throw new IllegalArgumentException("运行服务监听器不能为空");
        }
        listeners.add(listener);
        listener.onSnapshot(snapshot());
    }

    public void removeListener(Listener listener) {
        listeners.remove(listener);
    }

    public Future<?> install(InstallOperation operation) {
        if (operation == null) {
            throw new IllegalArgumentException("安装操作不能为空");
        }
        return submit(() -> {
            synchronized (this) {
                if (controller.state().phase() != RuntimeState.Phase.STOPPED) {
                    throw new IllegalStateException("运行环境必须先停止才能安装");
                }
                installPhase = InstallPhase.INSTALLING;
                message = "正在安装运行环境";
                publishLocked();
            }
            try {
                RuntimeInstaller.InstallResult result = operation.install();
                synchronized (this) {
                    if (result == RuntimeInstaller.InstallResult.COMMITTED) {
                        installPhase = InstallPhase.READY;
                        message = "运行环境已就绪";
                    } else {
                        installPhase = InstallPhase.FAILED;
                        message = "运行环境安装失败";
                    }
                    publishLocked();
                }
            } catch (IOException | RuntimeException failure) {
                synchronized (this) {
                    installPhase = InstallPhase.FAILED;
                    message = nonBlank(failure.getMessage(), "运行环境安装失败");
                    publishLocked();
                }
                throw failure;
            }
        });
    }

    public Future<?> start(LaunchSpecProvider provider) {
        return launch(
                provider,
                "运行环境进程运行中",
                "运行环境已停止",
                "运行环境异常退出，退出码=",
                "运行环境启动失败"
        );
    }

    public Future<?> probe(LaunchSpecProvider provider) {
        return launch(
                provider,
                "正在执行运行环境探测",
                "运行环境探测通过",
                "运行环境探测失败，退出码=",
                "运行环境探测启动失败"
        );
    }

    private Future<?> launch(
            LaunchSpecProvider provider,
            String runningMessage,
            String normalExitMessage,
            String abnormalExitPrefix,
            String failureFallbackMessage
    ) {
        if (provider == null) {
            throw new IllegalArgumentException("启动规格提供器不能为空");
        }
        return submit(() -> {
            synchronized (this) {
                if (installPhase != InstallPhase.READY) {
                    throw new IllegalStateException("运行环境尚未就绪");
                }
            }
            try {
                GuestLaunchSpec spec = provider.create();
                long sessionId = controller.start(spec);
                Process process = controller.activeProcess(sessionId);
                if (process == null) {
                    throw new IOException("运行控制器没有活动进程");
                }
                synchronized (this) {
                    message = runningMessage;
                    publishLocked();
                }
                monitorProcess(sessionId, process, normalExitMessage, abnormalExitPrefix);
            } catch (IOException | RuntimeException failure) {
                synchronized (this) {
                    String detail = nonBlank(failure.getMessage(), failureFallbackMessage);
                    message = detail;
                    recordLogLocked(0L, true, detail);
                    publishLocked();
                }
                throw failure;
            }
        });
    }

    public Future<?> stop(long timeoutMillis) {
        if (timeoutMillis < 0L) {
            throw new IllegalArgumentException("停止超时时间不能为负数");
        }
        return submit(() -> {
            try {
                controller.stop(timeoutMillis);
                synchronized (this) {
                    message = "运行环境已停止";
                    publishLocked();
                }
            } catch (IOException | RuntimeException failure) {
                synchronized (this) {
                    message = nonBlank(failure.getMessage(), "运行环境停止失败");
                    publishLocked();
                }
                throw failure;
            }
        });
    }

    public void attachDisplay(long sessionId) {
        submit(() -> {
            controller.attachDisplay(sessionId);
            synchronized (this) {
                publishLocked();
            }
        });
    }

    public void detachDisplay(long sessionId) {
        submit(() -> {
            controller.detachDisplay(sessionId);
            synchronized (this) {
                publishLocked();
            }
        });
    }

    @Override
    public void close() {
        synchronized (this) {
            if (closed) {
                return;
            }
            closed = true;
        }
        try {
            if (controller.state().phase() != RuntimeState.Phase.STOPPED) {
                controller.stop(2_000L);
            }
        } catch (IOException | RuntimeException ignored) {
            // Service destruction cannot report a synchronous failure. The
            // last published state remains available to diagnostics.
        }
        commandExecutor.shutdownNow();
        monitorExecutor.shutdownNow();
    }

    private Future<?> submit(ThrowingOperation operation) {
        synchronized (this) {
            if (closed) {
                throw new IllegalStateException("运行服务已关闭");
            }
        }
        return commandExecutor.submit(() -> {
            operation.run();
            return null;
        });
    }

    private void monitorProcess(
            long sessionId,
            Process process,
            String normalExitMessage,
            String abnormalExitPrefix
    ) {
        Future<?> stdoutFuture = monitorOutput(sessionId, process.getInputStream(), false);
        Future<?> stderrFuture = monitorOutput(sessionId, process.getErrorStream(), true);
        monitorExecutor.execute(() -> {
            int exitCode;
            try {
                exitCode = process.waitFor();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            }
            awaitQuietly(stdoutFuture, 500L);
            awaitQuietly(stderrFuture, 500L);
            try {
                commandExecutor.execute(() -> {
                    if (!controller.processExited(sessionId, exitCode)) {
                        return;
                    }
                    synchronized (this) {
                        message = exitCode == 0
                                ? normalExitMessage
                                : abnormalExitPrefix + exitCode;
                        publishLocked();
                    }
                });
            } catch (RejectedExecutionException ignored) {
                // Service destruction intentionally discards late process
                // callbacks after the command executor has been closed.
            }
        });
    }

    private Future<?> monitorOutput(long sessionId, InputStream stream, boolean stderr) {
        return monitorExecutor.submit(() -> {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(stream, StandardCharsets.UTF_8)
            )) {
                String line;
                while ((line = reader.readLine()) != null) {
                    deliverLog(sessionId, stderr, line);
                }
            } catch (IOException failure) {
                RuntimeState state = controller.state();
                boolean stoppingOrInactive = state.sessionId() != sessionId
                        || state.phase() == RuntimeState.Phase.STOPPING
                        || state.phase() == RuntimeState.Phase.STOPPED;
                if (!stoppingOrInactive) {
                    deliverLog(
                            sessionId,
                            true,
                            "读取访客进程日志失败: " + nonBlank(failure.getMessage(), "I/O error")
                    );
                }
            }
        });
    }

    private void deliverLog(long sessionId, boolean stderr, String line) {
        String bounded = truncate(line);
        synchronized (this) {
            recordLogLocked(sessionId, stderr, bounded);
        }
        for (Listener listener : listeners) {
            listener.onLog(sessionId, stderr, bounded);
        }
    }

    private void recordLogLocked(long sessionId, boolean stderr, String line) {
        String prefix = (sessionId > 0L ? "#" + sessionId + " " : "")
                + (stderr ? "stderr: " : "stdout: ");
        recentLogs.addLast(prefix + truncate(line));
        while (recentLogs.size() > MAX_LOG_LINES) {
            recentLogs.removeFirst();
        }
    }

    private Snapshot snapshotLocked() {
        return new Snapshot(
                installPhase,
                controller.state(),
                message,
                Collections.unmodifiableList(new ArrayList<>(recentLogs))
        );
    }

    private void publishLocked() {
        Snapshot snapshot = snapshotLocked();
        for (Listener listener : listeners) {
            listener.onSnapshot(snapshot);
        }
    }

    private static void awaitQuietly(Future<?> future, long timeoutMillis) {
        try {
            future.get(timeoutMillis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException ignored) {
            // Best-effort flush of remaining output before publishing exit state.
        }
    }

    private static String truncate(String value) {
        if (value == null) {
            return "";
        }
        return value.length() <= MAX_LINE_LENGTH
                ? value
                : value.substring(0, MAX_LINE_LENGTH) + "...";
    }

    private static String nonBlank(String value, String fallback) {
        return value == null || value.trim().isEmpty() ? fallback : value;
    }
}
