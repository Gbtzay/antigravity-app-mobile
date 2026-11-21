package io.github.antigravitymobile.display;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.system.ErrnoException;
import android.system.Os;

import com.termux.x11.CmdEntryPoint;
import com.termux.x11.ICmdEntryInterface;

import io.github.antigravitymobile.install.AppLayout;

import java.io.File;
import java.io.IOException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Owns the embedded Termux:X11 ({@code libXlorie.so}) server in-process.
 *
 * <p>The X11 Unix domain socket is placed under {@code AppLayout.tmpDirectory()}
 * (bind-mounted into the PRoot guest as {@code /tmp}), so guest processes with
 * {@code DISPLAY=:2} connect without opening any TCP listener.</p>
 */
public final class X11DisplayServer {
    public static final String DISPLAY_NUMBER = ":2";
    private static final String SOCKET_RELATIVE = ".X11-unix/X2";
    private static final long START_TIMEOUT_MILLIS = 10_000L;
    private static final long SOCKET_WAIT_MILLIS = 5_000L;

    private final Context context;
    private final AppLayout layout;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private volatile CmdEntryPoint entryPoint;
    private volatile String lastError;

    public X11DisplayServer(Context context, AppLayout layout) {
        if (context == null) {
            throw new IllegalArgumentException("Context 不能为空");
        }
        if (layout == null) {
            throw new IllegalArgumentException("应用目录不能为空");
        }
        this.context = context.getApplicationContext();
        this.layout = layout;
    }

    public boolean isReady() {
        return entryPoint != null && socketFile().exists();
    }

    public String lastError() {
        return lastError;
    }

    public ICmdEntryInterface serviceInterface() {
        return entryPoint;
    }

    public File socketFile() {
        return new File(layout.tmpDirectory(), SOCKET_RELATIVE);
    }

    /**
     * Ensures the embedded X11 server is running and listening on {@code :2}.
     * Fails closed if {@code libXlorie.so} is unavailable or the socket does
     * not appear within the timeout.
     */
    public synchronized ICmdEntryInterface ensureStarted() throws IOException {
        if (entryPoint != null && socketFile().exists()) {
            return entryPoint;
        }
        layout.ensureDirectories();
        File tmpDir = layout.tmpDirectory().getCanonicalFile();
        try {
            Os.setenv("TMPDIR", tmpDir.getPath(), true);
            File rootfsDir = layout.currentRootfsDirectory();
            if (rootfsDir == null || !rootfsDir.isDirectory()) {
                lastError = "尚未安装 Debian rootfs，无法提供 XKB 键盘配置";
                throw new IOException(lastError);
            }
            File xkbRoot = new File(rootfsDir, "usr/share/X11/xkb");
            if (!new File(xkbRoot, "rules/evdev").isFile()) {
                lastError = "Debian rootfs 缺少 XKB 键盘数据 (usr/share/X11/xkb/rules/evdev)";
                throw new IOException(lastError);
            }
            Os.setenv("XKB_CONFIG_ROOT", xkbRoot.getCanonicalPath(), true);
        } catch (ErrnoException failure) {
            lastError = "无法设置 X11 环境变量: " + failure.getMessage();
            throw new IOException(lastError, failure);
        }

        if (entryPoint == null) {
            CompletableFuture<CmdEntryPoint> started = new CompletableFuture<>();
            Runnable startTask = () -> {
                try {
                    CmdEntryPoint created = CmdEntryPoint.startInProcess(
                            context,
                            new String[]{DISPLAY_NUMBER, "-nolisten", "tcp"}
                    );
                    started.complete(created);
                } catch (Throwable failure) {
                    started.completeExceptionally(failure);
                }
            };
            if (Looper.myLooper() == Looper.getMainLooper()) {
                startTask.run();
            } else {
                mainHandler.post(startTask);
            }
            try {
                entryPoint = started.get(START_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                lastError = "启动 X11 显示服务被中断";
                throw new IOException(lastError, interrupted);
            } catch (TimeoutException timeout) {
                lastError = "启动 X11 显示服务超时";
                throw new IOException(lastError, timeout);
            } catch (ExecutionException failure) {
                Throwable cause = failure.getCause() == null ? failure : failure.getCause();
                lastError = "启动 X11 显示服务失败: " + cause.getMessage();
                throw new IOException(lastError, cause);
            }
        }

        waitForSocket(socketFile(), SOCKET_WAIT_MILLIS);
        lastError = null;
        return entryPoint;
    }

    private void waitForSocket(File socket, long timeoutMillis) throws IOException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (System.nanoTime() < deadline) {
            if (socket.exists()) {
                return;
            }
            try {
                Thread.sleep(50L);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                lastError = "等待 X11 套接字就绪时被中断";
                throw new IOException(lastError, interrupted);
            }
        }
        lastError = "X11 套接字未就绪: " + socket.getPath();
        throw new IOException(lastError);
    }
}
