package io.github.antigravitymobile.runtime;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Starts and stops one guest process without a shell.
 *
 * <p>This class deliberately contains no Android or PRoot assumptions. It is
 * the host-side process boundary used by later runtime orchestration.</p>
 */
public final class GuestLauncher {
    public Process start(GuestLaunchSpec spec) throws IOException {
        if (spec == null) {
            throw new IllegalArgumentException("访客启动规格不能为空");
        }
        ProcessBuilder builder = new ProcessBuilder(spec.command());
        builder.directory(spec.workingDirectory());
        builder.redirectErrorStream(false);

        Map<String, String> environment = builder.environment();
        environment.clear();
        environment.putAll(spec.environment());
        return builder.start();
    }

    /**
     * Requests graceful termination, then escalates to a forced termination.
     */
    public void stop(Process process, long timeoutMillis) throws IOException {
        if (process == null) {
            throw new IllegalArgumentException("访客进程不能为空");
        }
        if (timeoutMillis < 0) {
            throw new IllegalArgumentException("停止超时时间不能为负数");
        }
        if (!process.isAlive()) {
            return;
        }

        process.destroy();
        if (await(process, timeoutMillis)) {
            return;
        }
        process.destroyForcibly();
        if (!await(process, Math.max(timeoutMillis, 1_000L))) {
            throw new IOException("无法在超时内停止访客进程");
        }
    }

    private static boolean await(Process process, long timeoutMillis) throws IOException {
        try {
            return process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("等待访客进程结束时被中断", interrupted);
        }
    }
}
