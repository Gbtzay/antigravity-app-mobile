package io.github.antigravitymobile;

import java.util.Objects;

/**
 * Owns the authoritative installation and runtime state for the host.
 *
 * <p>The state machine deliberately does not start processes or touch the UI.
 * Those responsibilities belong to the service and activity layers that will
 * consume this contract in later implementation steps.</p>
 */
public final class SessionStateMachine {
    public enum InstallState {
        NOT_INSTALLED,
        INSTALLING,
        READY,
        FAILED
    }

    public enum RuntimeState {
        STOPPED,
        STARTING,
        RUNNING,
        STOPPING,
        CRASHED
    }

    private InstallState installState = InstallState.NOT_INSTALLED;
    private RuntimeState runtimeState = RuntimeState.STOPPED;
    private String message = "尚未安装运行环境";

    public synchronized Snapshot snapshot() {
        return new Snapshot(installState, runtimeState, message);
    }

    public synchronized Snapshot beginInstall() {
        require(runtimeState == RuntimeState.STOPPED, "运行环境必须先停止才能安装");
        require(
                installState == InstallState.NOT_INSTALLED || installState == InstallState.FAILED,
                "当前安装状态不允许重新安装"
        );
        installState = InstallState.INSTALLING;
        message = "正在准备安装";
        return snapshot();
    }

    public synchronized Snapshot markInstallReady() {
        require(installState == InstallState.INSTALLING, "没有正在进行的安装事务");
        installState = InstallState.READY;
        runtimeState = RuntimeState.STOPPED;
        message = "运行环境已就绪";
        return snapshot();
    }

    public synchronized Snapshot markInstallFailed(String reason) {
        require(installState == InstallState.INSTALLING, "没有正在进行的安装事务");
        installState = InstallState.FAILED;
        runtimeState = RuntimeState.STOPPED;
        message = nonBlank(reason, "安装失败");
        return snapshot();
    }

    public synchronized Snapshot beginStart() {
        require(installState == InstallState.READY, "运行环境尚未就绪");
        require(runtimeState == RuntimeState.STOPPED, "当前运行状态不允许启动");
        runtimeState = RuntimeState.STARTING;
        message = "正在启动运行环境";
        return snapshot();
    }

    public synchronized Snapshot markRunning() {
        require(runtimeState == RuntimeState.STARTING, "运行环境不在启动阶段");
        runtimeState = RuntimeState.RUNNING;
        message = "运行环境运行中";
        return snapshot();
    }

    public synchronized Snapshot beginStop() {
        require(
                runtimeState == RuntimeState.STARTING
                        || runtimeState == RuntimeState.RUNNING
                        || runtimeState == RuntimeState.CRASHED,
                "当前运行状态不需要停止"
        );
        runtimeState = RuntimeState.STOPPING;
        message = "正在停止运行环境";
        return snapshot();
    }

    public synchronized Snapshot markStopped() {
        require(runtimeState == RuntimeState.STOPPING, "没有正在进行的停止事务");
        runtimeState = RuntimeState.STOPPED;
        message = "运行环境已停止";
        return snapshot();
    }

    public synchronized Snapshot markCrashed(String reason) {
        require(
                runtimeState == RuntimeState.STARTING || runtimeState == RuntimeState.RUNNING,
                "当前运行状态不允许标记异常退出"
        );
        runtimeState = RuntimeState.CRASHED;
        message = nonBlank(reason, "运行环境异常退出");
        return snapshot();
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalStateException(message);
        }
    }

    private static String nonBlank(String value, String fallback) {
        return value == null || value.trim().isEmpty() ? fallback : value;
    }

    public static final class Snapshot {
        private final InstallState installState;
        private final RuntimeState runtimeState;
        private final String message;

        private Snapshot(InstallState installState, RuntimeState runtimeState, String message) {
            this.installState = Objects.requireNonNull(installState);
            this.runtimeState = Objects.requireNonNull(runtimeState);
            this.message = Objects.requireNonNull(message);
        }

        public InstallState installState() {
            return installState;
        }

        public RuntimeState runtimeState() {
            return runtimeState;
        }

        public String message() {
            return message;
        }
    }
}
