package io.github.antigravitymobile.runtime;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

import com.termux.x11.ICmdEntryInterface;

import io.github.antigravitymobile.display.X11DisplayServer;
import io.github.antigravitymobile.install.AndroidAssetSource;
import io.github.antigravitymobile.install.AppLayout;
import io.github.antigravitymobile.install.DebClientInstaller;
import io.github.antigravitymobile.install.InstallJournal;
import io.github.antigravitymobile.install.RuntimeBundlePackageInstaller;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Android lifecycle adapter for the serialized runtime coordinator.
 *
 * <p>The service owns the process session. Activities may bind and unbind
 * without stopping the guest process. Installation validates and commits the
 * packaged native runtime and Debian rootfs together; probe and start build
 * verified PRoot launch specifications backed by APK-extracted native
 * libraries.</p>
 */
public final class RuntimeService extends Service {
    public static final String ACTION_INSTALL = "io.github.antigravitymobile.action.INSTALL";
    public static final String ACTION_PROBE = "io.github.antigravitymobile.action.PROBE";
    public static final String ACTION_START = "io.github.antigravitymobile.action.START";
    public static final String ACTION_STOP = "io.github.antigravitymobile.action.STOP";

    private static final String LOG_TAG = "AntigravityRuntime";
    private static final String CHANNEL_ID = "antigravity-runtime";
    private static final int NOTIFICATION_ID = 4017;
    public interface WebUrlListener {
        void onLocalWebUrl(String url);
    }

    private static final String RUNTIME_VERSION = "native-runtime-3";
    private static final long MAX_LOG_FILE_BYTES = 64L * 1024L;
    private static final long BROWSER_BRIDGE_POLL_MS = 300L;
    private static final Pattern LOCAL_WEB_URL_PATTERN =
            Pattern.compile("https://127\\.0\\.0\\.1:(\\d+)/");

    private final RuntimeBinder binder = new RuntimeBinder();
    private final Object logFileLock = new Object();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final List<WebUrlListener> webUrlListeners = new CopyOnWriteArrayList<>();
    private final ExecutorService updaterExecutor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "antigravity-client-updater");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicBoolean clientUpdateInProgress = new AtomicBoolean(false);
    private RuntimeServiceCoordinator coordinator;
    private RuntimeBundlePackageInstaller packageInstaller;
    private ProotLaunchSpecBuilder launchSpecBuilder;
    private X11DisplayServer x11Server;
    private AppLayout layout;
    private boolean browserBridgePolling;
    private volatile String localWebUrl;

    private final Runnable browserBridgePoller = new Runnable() {
        @Override
        public void run() {
            if (!browserBridgePolling) {
                return;
            }
            pollBrowserBridgeOnce();
            mainHandler.postDelayed(this, BROWSER_BRIDGE_POLL_MS);
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        layout = new AppLayout(new File(getFilesDir(), "antigravity"));
        boolean installed = hasCurrentBundle();
        packageInstaller = new RuntimeBundlePackageInstaller(layout);
        String nativeLibDirPath = getApplicationInfo().nativeLibraryDir;
        File nativeLibDir = nativeLibDirPath == null ? null : new File(nativeLibDirPath);
        launchSpecBuilder = new ProotLaunchSpecBuilder(layout, nativeLibDir);
        x11Server = new X11DisplayServer(this, layout);
        coordinator = new RuntimeServiceCoordinator(
                new RuntimeController(new GuestLauncher()),
                installed
        );
        createNotificationChannel();
        coordinator.addListener(new RuntimeServiceCoordinator.Listener() {
            @Override
            public void onSnapshot(RuntimeServiceCoordinator.Snapshot snapshot) {
                updateNotification(snapshot);
                if (snapshot.runtimeState().phase() == RuntimeState.Phase.RUNNING) {
                    startBrowserBridgePolling();
                } else {
                    stopBrowserBridgePolling();
                    localWebUrl = null;
                    if (snapshot.runtimeState().phase() == RuntimeState.Phase.STOPPED
                            || snapshot.runtimeState().phase() == RuntimeState.Phase.CRASHED) {
                        pollClientUpdaterBridgeOnce();
                    }
                }
                appendSessionLog("state: install=" + snapshot.installPhase()
                        + " runtime=" + snapshot.runtimeState().phase()
                        + " session=" + snapshot.runtimeState().sessionId()
                        + " msg=" + snapshot.message());
            }

            @Override
            public void onLog(long sessionId, boolean stderr, String line) {
                String entry = "session#" + sessionId + (stderr ? " stderr: " : " stdout: ") + line;
                if (stderr) {
                    Log.w(LOG_TAG, entry);
                } else {
                    Log.i(LOG_TAG, entry);
                    detectLocalWebUrl(line);
                }
                appendSessionLog(entry);
            }
        });
        startForeground(NOTIFICATION_ID, notification(coordinator.snapshot()));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null) {
            String action = intent.getAction();
            if (ACTION_INSTALL.equals(action)) {
                binder.installRuntime();
            } else if (ACTION_PROBE.equals(action)) {
                binder.probeRuntime();
            } else if (ACTION_START.equals(action)) {
                binder.startRuntime();
            } else if (ACTION_STOP.equals(action)) {
                binder.stopRuntime();
            }
        }
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override
    public void onDestroy() {
        stopBrowserBridgePolling();
        updaterExecutor.shutdownNow();
        if (coordinator != null) {
            coordinator.close();
        }
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }

    private boolean hasCurrentBundle() {
        try {
            layout.ensureDirectories();
            return layout.currentVersion() != null
                    && layout.currentRootfsVersion() != null;
        } catch (IOException failure) {
            return false;
        }
    }

    private void installRuntime() {
        coordinator.install(() -> packageInstaller.installFromAssets(
                new AndroidAssetSource(getAssets()),
                new File(getCacheDir(), "runtime-bundle-extract"),
                RUNTIME_VERSION,
                null,
                true
        ));
    }

    private void probeRuntime() {
        coordinator.probe(() -> launchSpecBuilder.buildProbeSpec());
    }

    private void startRuntime() {
        coordinator.start(() -> {
            x11Server.ensureStarted();
            return launchSpecBuilder.buildInteractiveSessionSpec();
        });
    }

    private void stopRuntime() {
        localWebUrl = null;
        coordinator.stop(2_000L);
    }

    private void detectLocalWebUrl(String line) {
        if (line == null) {
            return;
        }
        Matcher matcher = LOCAL_WEB_URL_PATTERN.matcher(line);
        if (!matcher.find()) {
            return;
        }
        String url = "https://127.0.0.1:" + matcher.group(1) + "/";
        if (!url.equals(localWebUrl)) {
            localWebUrl = url;
            for (WebUrlListener listener : webUrlListeners) {
                listener.onLocalWebUrl(url);
            }
        }
    }

    private void startBrowserBridgePolling() {
        mainHandler.post(() -> {
            if (!browserBridgePolling) {
                browserBridgePolling = true;
                mainHandler.post(browserBridgePoller);
            }
        });
    }

    private void stopBrowserBridgePolling() {
        mainHandler.post(() -> {
            browserBridgePolling = false;
            mainHandler.removeCallbacks(browserBridgePoller);
        });
    }

    private void pollBrowserBridgeOnce() {
        if (layout == null) {
            return;
        }
        pollClientUpdaterBridgeOnce();
        String url = BrowserBridge.consumePendingRequest(layout.browserBridgeDirectory());
        if (url == null) {
            return;
        }
        Uri parsed = Uri.parse(url);
        // Log only scheme and host; never record OAuth query parameters or tokens.
        String safeOrigin = parsed.getScheme() + "://" + parsed.getHost();
        Log.i(LOG_TAG, "Opening external browser for " + safeOrigin);
        appendSessionLog("browser-bridge: open " + safeOrigin);
        Intent intent = new Intent(Intent.ACTION_VIEW, parsed);
        intent.addCategory(Intent.CATEGORY_BROWSABLE);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            startActivity(intent);
        } catch (ActivityNotFoundException missing) {
            Log.w(LOG_TAG, "No browser available for " + safeOrigin);
            appendSessionLog("browser-bridge: no browser available");
        }
    }

    private void pollClientUpdaterBridgeOnce() {
        if (layout == null || clientUpdateInProgress.get()) {
            return;
        }
        String debFileName = ClientUpdaterBridge.consumePendingRequest(layout.updaterBridgeDirectory());
        if (debFileName == null) {
            return;
        }
        if (!clientUpdateInProgress.compareAndSet(false, true)) {
            return;
        }
        Log.i(LOG_TAG, "Received client auto-update request: " + debFileName);
        appendSessionLog("client-updater: received request " + debFileName);
        updaterExecutor.execute(() -> applyPendingClientUpdate(debFileName));
    }

    private void applyPendingClientUpdate(String debFileName) {
        try {
            updateNotificationMessage("正在安装 Antigravity 客户端更新…");
            try {
                coordinator.stop(3_000L).get();
            } catch (Exception stopFailure) {
                Log.w(LOG_TAG, "Error stopping session before client update", stopFailure);
                appendSessionLog("client-updater: stop warning " + stopFailure.getMessage());
            }

            File pendingDir = layout.updaterCachePendingDirectory();
            File debFile = new File(pendingDir, debFileName);
            File updateInfoFile = new File(pendingDir, "update-info.json");
            DebClientInstaller installer = new DebClientInstaller(layout);
            DebClientInstaller.InstallResult result =
                    installer.installPendingDeb(debFile, updateInfoFile);

            // Best-effort cleanup of consumed pending update files.
            //noinspection ResultOfMethodCallIgnored
            debFile.delete();
            //noinspection ResultOfMethodCallIgnored
            updateInfoFile.delete();

            String successMessage = "已更新至 Antigravity " + result.debVersion() + "，正在自动重启…";
            Log.i(LOG_TAG, "Client update committed: " + result.version()
                    + " (" + result.filesExtracted() + " files)");
            appendSessionLog("client-updater: committed " + result.version()
                    + " files=" + result.filesExtracted());
            updateNotificationMessage(successMessage);
            startRuntime();
        } catch (Exception failure) {
            String detail = failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage();
            Log.e(LOG_TAG, "Client auto-update failed: " + detail, failure);
            appendSessionLog("client-updater: failed " + detail);
            updateNotificationMessage("客户端更新失败: " + detail);
        } finally {
            clientUpdateInProgress.set(false);
        }
    }

    private void updateNotificationMessage(String text) {
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager != null) {
            Notification notification = new Notification.Builder(this, CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setContentTitle("Antigravity Mobile")
                    .setContentText(text)
                    .setOngoing(true)
                    .setCategory(Notification.CATEGORY_SERVICE)
                    .build();
            manager.notify(NOTIFICATION_ID, notification);
        }
    }

    private String diagnosticsSummary() {
        RuntimeServiceCoordinator.Snapshot snapshot = coordinator.snapshot();
        StringBuilder builder = new StringBuilder();
        builder.append("安装=").append(snapshot.installPhase())
                .append("，运行=").append(snapshot.runtimeState().phase())
                .append("，会话=").append(snapshot.runtimeState().sessionId())
                .append("，显示=").append(snapshot.runtimeState().displayAttached())
                .append("，X11=").append(x11Server != null && x11Server.isReady() ? "READY(:2)" : "STOPPED")
                .append("\n消息=").append(snapshot.message());
        try {
            builder.append("\nnative=").append(nonNull(layout.currentVersion(), "未安装"))
                    .append("，rootfs=").append(nonNull(layout.currentRootfsVersion(), "未安装"))
                    .append("，client=").append(nonNull(layout.currentClientVersion(), "未安装"));
            InstallJournal.Record record = layout.journal().read();
            if (record != null) {
                builder.append("\n安装日志=").append(record.phase())
                        .append("(").append(record.version()).append("): ")
                        .append(record.message());
            }
        } catch (IOException failure) {
            builder.append("\n布局读取失败=").append(failure.getMessage());
        }
        List<String> logs = snapshot.recentLogs();
        if (!logs.isEmpty()) {
            builder.append("\n最近日志:");
            int start = Math.max(0, logs.size() - 8);
            for (int index = start; index < logs.size(); index++) {
                builder.append("\n").append(logs.get(index));
            }
        }
        return builder.toString();
    }

    private void appendSessionLog(String line) {
        if (layout == null) {
            return;
        }
        synchronized (logFileLock) {
            try {
                File logsDir = layout.logsDirectory();
                if (!logsDir.isDirectory() && !logsDir.mkdirs()) {
                    return;
                }
                File logFile = new File(logsDir, "runtime-session.log");
                boolean append = logFile.length() < MAX_LOG_FILE_BYTES;
                try (BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(
                        new FileOutputStream(logFile, append),
                        StandardCharsets.UTF_8
                ))) {
                    writer.write(line);
                    writer.newLine();
                }
            } catch (IOException ignored) {
                // Diagnostic file persistence must not break service lifecycle.
            }
        }
    }

    private static String nonNull(String value, String fallback) {
        return value == null ? fallback : value;
    }

    private void createNotificationChannel() {
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID,
                "Antigravity 运行环境",
                NotificationManager.IMPORTANCE_LOW
        );
        channel.setDescription("显示本地运行环境的生命周期状态");
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager != null) {
            manager.createNotificationChannel(channel);
        }
    }

    private Notification notification(RuntimeServiceCoordinator.Snapshot snapshot) {
        return new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("Antigravity Mobile")
                .setContentText(snapshot.message())
                .setOngoing(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .build();
    }

    private void updateNotification(RuntimeServiceCoordinator.Snapshot snapshot) {
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager != null) {
            manager.notify(NOTIFICATION_ID, notification(snapshot));
        }
    }

    public final class RuntimeBinder extends Binder {
        public RuntimeServiceCoordinator.Snapshot snapshot() {
            return coordinator.snapshot();
        }

        public void installRuntime() {
            RuntimeService.this.installRuntime();
        }

        public void probeRuntime() {
            RuntimeService.this.probeRuntime();
        }

        public void startRuntime() {
            RuntimeService.this.startRuntime();
        }

        public void stopRuntime() {
            RuntimeService.this.stopRuntime();
        }

        public String diagnosticsSummary() {
            return RuntimeService.this.diagnosticsSummary();
        }

        public boolean isX11Ready() {
            return x11Server != null && x11Server.isReady();
        }

        public String localWebUrl() {
            return localWebUrl;
        }

        public void addWebUrlListener(WebUrlListener listener) {
            if (listener != null) {
                webUrlListeners.add(listener);
            }
        }

        public void removeWebUrlListener(WebUrlListener listener) {
            webUrlListeners.remove(listener);
        }

        public ICmdEntryInterface x11Service() {
            return x11Server == null ? null : x11Server.serviceInterface();
        }

        public void attachDisplay(long sessionId) {
            coordinator.attachDisplay(sessionId);
        }

        public void detachDisplay(long sessionId) {
            coordinator.detachDisplay(sessionId);
        }

        public void addListener(RuntimeServiceCoordinator.Listener listener) {
            coordinator.addListener(listener);
        }

        public void removeListener(RuntimeServiceCoordinator.Listener listener) {
            coordinator.removeListener(listener);
        }
    }
}
