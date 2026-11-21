package io.github.antigravitymobile.runtime;

import java.util.Objects;

/**
 * Immutable process-session state exposed to the service and UI layers.
 *
 * <p>{@link Phase#RUNNING} means that the controlled guest process is alive.
 * Display attachment is tracked separately, so a process launch is not
 * mistaken for a ready desktop window.</p>
 */
public final class RuntimeState {
    public enum Phase {
        STOPPED,
        STARTING,
        RUNNING,
        STOPPING,
        CRASHED
    }

    private final Phase phase;
    private final long sessionId;
    private final boolean displayAttached;
    private final String message;

    private RuntimeState(
            Phase phase,
            long sessionId,
            boolean displayAttached,
            String message
    ) {
        this.phase = Objects.requireNonNull(phase);
        this.sessionId = sessionId;
        this.displayAttached = displayAttached;
        this.message = Objects.requireNonNull(message);
    }

    public static RuntimeState stopped() {
        return new RuntimeState(Phase.STOPPED, 0L, false, "运行环境已停止");
    }

    public static RuntimeState starting(long sessionId) {
        return new RuntimeState(Phase.STARTING, sessionId, false, "正在启动运行环境");
    }

    public static RuntimeState running(long sessionId) {
        return new RuntimeState(Phase.RUNNING, sessionId, false, "运行环境进程运行中");
    }

    public static RuntimeState stopping(long sessionId) {
        return new RuntimeState(Phase.STOPPING, sessionId, false, "正在停止运行环境");
    }

    public static RuntimeState crashed(String message) {
        return new RuntimeState(
                Phase.CRASHED,
                0L,
                false,
                nonBlank(message, "运行环境异常退出")
        );
    }

    public RuntimeState withDisplayAttached(boolean attached) {
        if (phase != Phase.RUNNING && phase != Phase.STARTING) {
            return this;
        }
        String nextMessage = attached
                ? "运行环境显示已附着"
                : (phase == Phase.STARTING ? "正在启动运行环境" : "运行环境进程运行中");
        return new RuntimeState(phase, sessionId, attached, nextMessage);
    }

    public Phase phase() {
        return phase;
    }

    public long sessionId() {
        return sessionId;
    }

    public boolean displayAttached() {
        return displayAttached;
    }

    public String message() {
        return message;
    }

    private static String nonBlank(String value, String fallback) {
        return value == null || value.trim().isEmpty() ? fallback : value;
    }
}
