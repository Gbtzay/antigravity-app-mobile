package io.github.antigravitymobile;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.net.Uri;
import android.os.Bundle;
import android.os.IBinder;
import android.widget.TextView;

import io.github.antigravitymobile.display.DesktopActivity;
import io.github.antigravitymobile.display.WebAppActivity;
import io.github.antigravitymobile.install.AppLayout;
import io.github.antigravitymobile.projects.ProjectTransfer;
import io.github.antigravitymobile.projects.SafProjectBridge;
import io.github.antigravitymobile.runtime.RuntimeService;
import io.github.antigravitymobile.runtime.RuntimeServiceCoordinator;

import java.io.File;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Bound control surface. Process ownership stays in RuntimeService; rotating
 * or closing this Activity does not stop the service.
 */
public final class MainActivity extends Activity {
    public static final String EXTRA_STAY_IN_CONTROL = "stay_in_control";
    private static final int REQUEST_IMPORT_PROJECT = 4101;
    private static final int REQUEST_EXPORT_PROJECT = 4102;

    private TextView statusView;
    private String notice;
    private String lastLog;
    private RuntimeService.RuntimeBinder serviceBinder;
    private boolean serviceBound;
    private RuntimeServiceCoordinator.Snapshot serviceSnapshot;
    private ProjectTransfer projectTransfer;
    private String pendingExportProject;
    private final ExecutorService transferExecutor = Executors.newSingleThreadExecutor();

    private final RuntimeServiceCoordinator.Listener serviceListener =
            new RuntimeServiceCoordinator.Listener() {
                @Override
                public void onSnapshot(RuntimeServiceCoordinator.Snapshot snapshot) {
                    runOnUiThread(() -> {
                        serviceSnapshot = snapshot;
                        notice = null;
                        render();
                    });
                }

                @Override
                public void onLog(long sessionId, boolean stderr, String line) {
                    runOnUiThread(() -> lastLog = (stderr ? "stderr: " : "stdout: ") + line);
                }
            };

    private final ServiceConnection serviceConnection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            serviceBinder = (RuntimeService.RuntimeBinder) service;
            serviceBound = true;
            serviceSnapshot = serviceBinder.snapshot();
            serviceBinder.addListener(serviceListener);
            render();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            serviceBinder = null;
            serviceBound = false;
            showNotice("运行服务连接已断开");
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        statusView = findViewById(R.id.status);
        AppLayout layout = new AppLayout(new File(getFilesDir(), "antigravity"));
        projectTransfer = new ProjectTransfer(layout);

        if (!getIntent().getBooleanExtra(EXTRA_STAY_IN_CONTROL, false)
                && hasInstalledClient(layout)) {
            startActivity(new Intent(this, DesktopActivity.class));
            finish();
            return;
        }

        findViewById(R.id.install).setOnClickListener(view ->
                requestInstall());
        findViewById(R.id.start).setOnClickListener(view ->
                requestStart());
        findViewById(R.id.stop).setOnClickListener(view ->
                requestStop());
        findViewById(R.id.display).setOnClickListener(view ->
                openDisplay());
        findViewById(R.id.importProject).setOnClickListener(view ->
                startImportProjectPicker());
        findViewById(R.id.exportProject).setOnClickListener(view ->
                chooseProjectToExport());
        findViewById(R.id.diagnostics).setOnClickListener(view ->
                showNotice(diagnostics()));
        render();
    }

    @Override
    protected void onDestroy() {
        transferExecutor.shutdownNow();
        super.onDestroy();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null || data.getData() == null) {
            return;
        }
        Uri treeUri = data.getData();
        if (requestCode == REQUEST_IMPORT_PROJECT) {
            runImportProject(treeUri);
        } else if (requestCode == REQUEST_EXPORT_PROJECT) {
            String projectName = pendingExportProject;
            pendingExportProject = null;
            if (projectName != null) {
                runExportProject(projectName, treeUri);
            }
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        Intent service = new Intent(this, RuntimeService.class);
        startService(service);
        serviceBound = bindService(service, serviceConnection, BIND_AUTO_CREATE);
    }

    @Override
    protected void onStop() {
        if (serviceBound) {
            if (serviceBinder != null) {
                serviceBinder.removeListener(serviceListener);
            }
            unbindService(serviceConnection);
            serviceBinder = null;
            serviceBound = false;
        }
        super.onStop();
    }

    private void requestInstall() {
        if (serviceBinder == null) {
            showNotice("运行服务尚未连接");
            return;
        }
        notice = "正在请求安装运行环境";
        render();
        serviceBinder.installRuntime();
    }

    private void requestStart() {
        if (serviceBinder == null) {
            showNotice("运行服务尚未连接");
            return;
        }
        notice = "正在请求启动运行环境";
        render();
        serviceBinder.startRuntime();
    }

    private void requestStop() {
        if (serviceBinder == null) {
            showNotice("运行服务尚未连接");
            return;
        }
        notice = "正在请求停止运行环境";
        render();
        serviceBinder.stopRuntime();
    }

    private void openDisplay() {
        if (serviceBinder == null) {
            showNotice("运行服务尚未连接");
            return;
        }
        startActivity(new Intent(this, DesktopActivity.class));
    }

    private static boolean hasInstalledClient(AppLayout layout) {
        try {
            File clientDir = layout.currentClientDirectory();
            return layout.currentVersion() != null
                    && layout.currentRootfsVersion() != null
                    && clientDir != null
                    && new File(clientDir, "Antigravity-arm64/antigravity").isFile();
        } catch (IOException ignored) {
            return false;
        }
    }

    private void showNotice(String value) {
        notice = value;
        render();
    }

    private void startImportProjectPicker() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivityForResult(intent, REQUEST_IMPORT_PROJECT);
    }

    private void chooseProjectToExport() {
        List<String> projects;
        try {
            projects = projectTransfer.listProjects();
        } catch (IOException failure) {
            showNotice("读取项目列表失败: " + failure.getMessage());
            return;
        }
        if (projects.isEmpty()) {
            showNotice("私有目录 /projects 中暂无可导出的项目");
            return;
        }
        String[] items = projects.toArray(new String[0]);
        new AlertDialog.Builder(this)
                .setTitle("选择要导出的项目（不含账号与凭据）")
                .setItems(items, (dialog, which) -> {
                    pendingExportProject = items[which];
                    Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                    intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                            | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                    startActivityForResult(intent, REQUEST_EXPORT_PROJECT);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void runImportProject(Uri treeUri) {
        showNotice("正在通过 SAF 导入项目到私有目录 /projects…");
        transferExecutor.execute(() -> {
            try {
                ProjectTransfer.TransferSummary summary = projectTransfer.importProject(
                        SafProjectBridge.fromDocumentTree(getContentResolver(), treeUri)
                );
                runOnUiThread(() -> showNotice(
                        "已导入项目 /projects/" + summary.projectName()
                                + "（" + summary.filesCopied() + " 个文件）"
                ));
            } catch (IOException | RuntimeException failure) {
                runOnUiThread(() -> showNotice("导入项目失败: " + failure.getMessage()));
            }
        });
    }

    private void runExportProject(String projectName, Uri treeUri) {
        showNotice("正在通过 SAF 导出项目 " + projectName + "…");
        transferExecutor.execute(() -> {
            try {
                ProjectTransfer.TransferSummary summary = projectTransfer.exportProject(
                        projectName,
                        SafProjectBridge.toDocumentTree(getContentResolver(), treeUri, projectName)
                );
                runOnUiThread(() -> showNotice(
                        "已导出项目 " + summary.projectName()
                                + "（" + summary.filesCopied() + " 个文件，仅含项目内容）"
                ));
            } catch (IOException | RuntimeException failure) {
                runOnUiThread(() -> showNotice("导出项目失败: " + failure.getMessage()));
            }
        });
    }

    private void render() {
        if (statusView != null) {
            statusView.setText(
                    notice == null && serviceSnapshot != null
                            ? serviceSnapshot.message()
                            : notice == null
                            ? "正在连接运行服务"
                            : notice
            );
        }
    }

    private String diagnostics() {
        if (serviceBinder != null) {
            return serviceBinder.diagnosticsSummary();
        }
        if (serviceSnapshot == null) {
            return "运行服务未连接";
        }
        return "安装=" + serviceSnapshot.installPhase()
                + "，运行=" + serviceSnapshot.runtimeState().phase()
                + "，会话=" + serviceSnapshot.runtimeState().sessionId()
                + "，显示=" + serviceSnapshot.runtimeState().displayAttached()
                + "，消息=" + serviceSnapshot.message()
                + (lastLog == null ? "" : "，最近日志=" + lastLog);
    }
}
