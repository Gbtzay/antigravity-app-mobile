package io.github.antigravitymobile.display;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.graphics.Color;
import android.graphics.Insets;
import android.net.Uri;
import android.net.http.SslError;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.webkit.SslErrorHandler;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import io.github.antigravitymobile.MainActivity;
import io.github.antigravitymobile.install.AppLayout;
import io.github.antigravitymobile.projects.ProjectTransfer;
import io.github.antigravitymobile.projects.SafProjectBridge;
import io.github.antigravitymobile.runtime.BrowserBridge;
import io.github.antigravitymobile.runtime.RuntimeService;
import io.github.antigravitymobile.runtime.RuntimeServiceCoordinator;
import io.github.antigravitymobile.runtime.RuntimeState;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Fullscreen native Android WebView host for Antigravity's local web UI.
 *
 * <p>Connects directly to the loopback {@code https://127.0.0.1:<port>/}
 * server started by the official Antigravity runtime inside PRoot, delivering
 * native 120Hz scrolling, native Android Chinese IME / backspace / clipboard,
 * mobile-first viewport sizing, and native SAF project management.</p>
 */
public final class WebAppActivity extends Activity {
    private static final int REQUEST_IMPORT_PROJECT = 4201;
    private static final int REQUEST_EXPORT_PROJECT = 4202;

    private WebView webView;
    private LinearLayout loadingOverlay;
    private TextView loadingStatus;
    private RuntimeService.RuntimeBinder runtimeBinder;
    private boolean runtimeBound;
    private String loadedUrl;
    private int expectedLoopbackPort = -1;
    private ProjectTransfer projectTransfer;
    private AppLayout appLayout;
    private String pendingExportProject;
    private final ExecutorService transferExecutor = Executors.newSingleThreadExecutor();

    private final RuntimeServiceCoordinator.Listener runtimeListener =
            new RuntimeServiceCoordinator.Listener() {
                @Override
                public void onSnapshot(RuntimeServiceCoordinator.Snapshot snapshot) {
                    runOnUiThread(() -> handleSnapshot(snapshot));
                }

                @Override
                public void onLog(long sessionId, boolean stderr, String line) {
                    // Handled via RuntimeService web URL listener.
                }
            };

    private final RuntimeService.WebUrlListener webUrlListener =
            url -> runOnUiThread(() -> loadLoopbackUrl(url));

    private final ServiceConnection runtimeConnection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            runtimeBinder = (RuntimeService.RuntimeBinder) service;
            runtimeBound = true;
            runtimeBinder.addListener(runtimeListener);
            runtimeBinder.addWebUrlListener(webUrlListener);
            RuntimeServiceCoordinator.Snapshot snap = runtimeBinder.snapshot();
            handleSnapshot(snap);
            String currentUrl = runtimeBinder.localWebUrl();
            if (currentUrl != null) {
                loadLoopbackUrl(currentUrl);
            } else if (snap.installPhase() == RuntimeServiceCoordinator.InstallPhase.READY
                    && snap.runtimeState().phase() == RuntimeState.Phase.STOPPED) {
                setLoadingText("正在启动本地 Antigravity 引擎…");
                runtimeBinder.startRuntime();
            }
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            runtimeBinder = null;
            runtimeBound = false;
            setLoadingText("运行服务连接已断开");
        }
    };

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        appLayout = new AppLayout(new File(getFilesDir(), "antigravity"));
        projectTransfer = new ProjectTransfer(appLayout);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#0f131a"));

        webView = new WebView(this);
        webView.setBackgroundColor(Color.parseColor("#0f131a"));
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setLoadWithOverviewMode(true);
        settings.setUseWideViewPort(true);
        settings.setSupportZoom(false);
        settings.setBuiltInZoomControls(false);
        settings.setMediaPlaybackRequiresUserGesture(false);

        webView.setWebChromeClient(new WebChromeClient());
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onReceivedSslError(
                    WebView view,
                    SslErrorHandler handler,
                    SslError error
            ) {
                // Only permit the self-signed certificate for our exact active
                // loopback 127.0.0.1:<port> endpoint; strictly reject all others.
                if (isExpectedLoopbackUrl(error == null ? null : error.getUrl())) {
                    handler.proceed();
                } else {
                    handler.cancel();
                }
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request == null ? null : request.getUrl();
                if (uri == null) {
                    return false;
                }
                String url = uri.toString();
                if (isExpectedLoopbackUrl(url)) {
                    return false;
                }
                String validated = BrowserBridge.validateExternalUrl(url);
                if (validated != null) {
                    openInExternalBrowser(validated);
                    return true;
                }
                return true;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                if (loadingOverlay != null && isExpectedLoopbackUrl(url)) {
                    loadingOverlay.setVisibility(View.GONE);
                }
            }
        });

        root.addView(webView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
        ));

        loadingOverlay = buildLoadingOverlay();
        root.addView(loadingOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
        ));

        LinearLayout floatingMenu = buildFloatingPill();
        FrameLayout.LayoutParams pillParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.END
        );
        root.addView(floatingMenu, pillParams);

        root.setOnApplyWindowInsetsListener((view, insets) -> {
            int top;
            int bottom;
            int left;
            int right;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Insets bars = insets.getInsets(
                        WindowInsets.Type.statusBars()
                                | WindowInsets.Type.displayCutout()
                                | WindowInsets.Type.ime()
                                | WindowInsets.Type.navigationBars()
                );
                top = bars.top;
                bottom = bars.bottom;
                left = bars.left;
                right = bars.right;
            } else {
                top = insets.getSystemWindowInsetTop();
                bottom = insets.getSystemWindowInsetBottom();
                left = insets.getSystemWindowInsetLeft();
                right = insets.getSystemWindowInsetRight();
            }
            webView.setPadding(left, top, right, bottom);
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) floatingMenu.getLayoutParams();
            lp.topMargin = top + dp(6);
            lp.rightMargin = right + dp(8);
            floatingMenu.setLayoutParams(lp);
            return insets;
        });

        setContentView(root);
        root.requestApplyInsets();
    }

    @Override
    protected void onStart() {
        super.onStart();
        Intent service = new Intent(this, RuntimeService.class);
        startService(service);
        runtimeBound = bindService(service, runtimeConnection, BIND_AUTO_CREATE);
    }

    @Override
    protected void onStop() {
        if (runtimeBound) {
            if (runtimeBinder != null) {
                runtimeBinder.removeListener(runtimeListener);
                runtimeBinder.removeWebUrlListener(webUrlListener);
            }
            unbindService(runtimeConnection);
            runtimeBinder = null;
            runtimeBound = false;
        }
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        transferExecutor.shutdownNow();
        if (webView != null) {
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
            return;
        }
        super.onBackPressed();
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

    private void handleSnapshot(RuntimeServiceCoordinator.Snapshot snapshot) {
        if (snapshot == null) {
            return;
        }
        if (snapshot.installPhase() != RuntimeServiceCoordinator.InstallPhase.READY) {
            setLoadingText("运行环境尚未安装，请返回控制台先安装");
            return;
        }
        RuntimeState.Phase phase = snapshot.runtimeState().phase();
        if (phase == RuntimeState.Phase.RUNNING) {
            if (loadedUrl == null) {
                setLoadingText("正在等待本地 Antigravity 服务就绪…");
            }
        } else if (phase == RuntimeState.Phase.STARTING) {
            setLoadingText("正在启动本地 Antigravity 引擎…");
        } else {
            loadedUrl = null;
            expectedLoopbackPort = -1;
            if (loadingOverlay != null) {
                loadingOverlay.setVisibility(View.VISIBLE);
            }
            setLoadingText(snapshot.message());
        }
    }

    private void loadLoopbackUrl(String url) {
        if (url == null || url.isEmpty() || webView == null) {
            return;
        }
        int port = extractLoopbackPort(url);
        if (port <= 0) {
            return;
        }
        if (url.equals(loadedUrl)) {
            return;
        }
        expectedLoopbackPort = port;
        loadedUrl = url;
        setLoadingText("正在加载 Antigravity 界面…");
        webView.loadUrl(url);
    }

    private boolean isExpectedLoopbackUrl(String url) {
        if (url == null || expectedLoopbackPort <= 0) {
            return false;
        }
        try {
            URI uri = URI.create(url);
            String host = uri.getHost();
            int port = uri.getPort();
            return ("127.0.0.1".equals(host) || "localhost".equals(host))
                    && port == expectedLoopbackPort;
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private static int extractLoopbackPort(String url) {
        try {
            URI uri = URI.create(url);
            if (!"https".equalsIgnoreCase(uri.getScheme())) {
                return -1;
            }
            if (!"127.0.0.1".equals(uri.getHost())) {
                return -1;
            }
            return uri.getPort();
        } catch (IllegalArgumentException invalid) {
            return -1;
        }
    }

    private LinearLayout buildLoadingOverlay() {
        LinearLayout overlay = new LinearLayout(this);
        overlay.setOrientation(LinearLayout.VERTICAL);
        overlay.setGravity(Gravity.CENTER);
        overlay.setBackgroundColor(Color.parseColor("#0f131a"));
        int pad = dp(24);
        overlay.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("Antigravity Mobile");
        title.setTextColor(Color.WHITE);
        title.setTextSize(24f);
        title.setGravity(Gravity.CENTER);
        overlay.addView(title);

        ProgressBar spinner = new ProgressBar(this);
        LinearLayout.LayoutParams spParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        spParams.topMargin = dp(20);
        overlay.addView(spinner, spParams);

        loadingStatus = new TextView(this);
        loadingStatus.setText("正在连接本地运行服务…");
        loadingStatus.setTextColor(Color.parseColor("#b0bac9"));
        loadingStatus.setTextSize(14f);
        loadingStatus.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams stParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        stParams.topMargin = dp(14);
        overlay.addView(loadingStatus, stParams);
        return overlay;
    }

    private LinearLayout buildFloatingPill() {
        LinearLayout pill = new LinearLayout(this);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setBackgroundColor(Color.argb(175, 22, 27, 36));
        int pad = dp(4);
        pill.setPadding(pad, pad, pad, pad);

        pill.addView(pillButton("项目", v -> showProjectsMenu()));
        pill.addView(pillButton("菜单", v -> showHostMenu()));
        return pill;
    }

    private Button pillButton(String label, View.OnClickListener listener) {
        Button button = new Button(this);
        button.setText(label);
        button.setTextSize(11f);
        button.setTextColor(Color.WHITE);
        button.setAllCaps(false);
        button.setBackgroundColor(Color.argb(160, 42, 52, 68));
        button.setMinimumWidth(0);
        button.setMinWidth(0);
        button.setMinimumHeight(0);
        button.setMinHeight(0);
        button.setPadding(dp(8), dp(4), dp(8), dp(4));
        button.setOnClickListener(listener);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        lp.leftMargin = dp(4);
        button.setLayoutParams(lp);
        return button;
    }

    private void showProjectsMenu() {
        String[] actions = new String[] {
                "查看私有项目目录 (/projects)",
                "新建项目文件夹",
                "导入项目 (Android 原生 SAF)",
                "导出项目 (Android 原生 SAF)"
        };
        new AlertDialog.Builder(this)
                .setTitle("工作区与项目")
                .setItems(actions, (dialog, which) -> {
                    if (which == 0) {
                        showProjectListDialog();
                    } else if (which == 1) {
                        promptCreateProject();
                    } else if (which == 2) {
                        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        startActivityForResult(intent, REQUEST_IMPORT_PROJECT);
                    } else if (which == 3) {
                        chooseProjectToExport();
                    }
                })
                .show();
    }

    private void showProjectListDialog() {
        try {
            List<String> projects = projectTransfer.listProjects();
            if (projects.isEmpty()) {
                Toast.makeText(this, "/projects 中暂无项目", Toast.LENGTH_SHORT).show();
                return;
            }
            StringBuilder msg = new StringBuilder("在 Antigravity 中可直接打开以下路径：\n");
            for (String name : projects) {
                msg.append("\n• /projects/").append(name);
            }
            new AlertDialog.Builder(this)
                    .setTitle("私有工作区列表")
                    .setMessage(msg.toString())
                    .setPositiveButton("知道了", null)
                    .show();
        } catch (IOException failure) {
            Toast.makeText(this, "读取项目失败: " + failure.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    private void promptCreateProject() {
        EditText input = new EditText(this);
        input.setHint("输入项目名称（如 my-app）");
        new AlertDialog.Builder(this)
                .setTitle("在 /projects 下新建项目")
                .setView(input)
                .setPositiveButton("创建", (d, w) -> {
                    try {
                        String name = ProjectTransfer.sanitizeProjectName(input.getText().toString());
                        appLayout.ensureDirectories();
                        File dir = new File(appLayout.projectsDirectory(), name);
                        if (dir.exists()) {
                            Toast.makeText(this, "项目已存在: " + name, Toast.LENGTH_SHORT).show();
                        } else if (dir.mkdirs()) {
                            Toast.makeText(this, "已创建 /projects/" + name, Toast.LENGTH_SHORT).show();
                        }
                    } catch (IllegalArgumentException | IOException err) {
                        Toast.makeText(this, "创建失败: " + err.getMessage(), Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void chooseProjectToExport() {
        try {
            List<String> projects = projectTransfer.listProjects();
            if (projects.isEmpty()) {
                Toast.makeText(this, "暂无可导出的项目", Toast.LENGTH_SHORT).show();
                return;
            }
            String[] items = projects.toArray(new String[0]);
            new AlertDialog.Builder(this)
                    .setTitle("选择要导出的项目")
                    .setItems(items, (dialog, which) -> {
                        pendingExportProject = items[which];
                        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                        startActivityForResult(intent, REQUEST_EXPORT_PROJECT);
                    })
                    .setNegativeButton("取消", null)
                    .show();
        } catch (IOException failure) {
            Toast.makeText(this, "读取项目失败: " + failure.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    private void showHostMenu() {
        String[] items = new String[] {
                "刷新界面",
                "切换 X11 桌面视图",
                "查看诊断信息",
                "返回宿主控制台",
                "停止后台服务"
        };
        new AlertDialog.Builder(this)
                .setTitle("Antigravity Mobile")
                .setItems(items, (dialog, which) -> {
                    if (which == 0 && webView != null) {
                        if (loadedUrl != null) {
                            webView.reload();
                        } else if (runtimeBinder != null && runtimeBinder.localWebUrl() != null) {
                            loadLoopbackUrl(runtimeBinder.localWebUrl());
                        }
                    } else if (which == 1) {
                        startActivity(new Intent(this, DesktopActivity.class));
                    } else if (which == 2 && runtimeBinder != null) {
                        new AlertDialog.Builder(this)
                                .setTitle("运行诊断")
                                .setMessage(runtimeBinder.diagnosticsSummary())
                                .setPositiveButton("关闭", null)
                                .show();
                    } else if (which == 3) {
                        Intent control = new Intent(this, MainActivity.class);
                        control.putExtra(MainActivity.EXTRA_STAY_IN_CONTROL, true);
                        startActivity(control);
                        finish();
                    } else if (which == 4 && runtimeBinder != null) {
                        runtimeBinder.stopRuntime();
                        Toast.makeText(this, "正在停止后台运行服务", Toast.LENGTH_SHORT).show();
                    }
                })
                .show();
    }

    private void runImportProject(Uri treeUri) {
        Toast.makeText(this, "正在导入项目到 /projects…", Toast.LENGTH_SHORT).show();
        transferExecutor.execute(() -> {
            try {
                ProjectTransfer.TransferSummary summary = projectTransfer.importProject(
                        SafProjectBridge.fromDocumentTree(getContentResolver(), treeUri)
                );
                runOnUiThread(() -> Toast.makeText(
                        this,
                        "已导入 /projects/" + summary.projectName() + "（" + summary.filesCopied() + " 文件）",
                        Toast.LENGTH_LONG
                ).show());
            } catch (IOException | RuntimeException err) {
                runOnUiThread(() -> Toast.makeText(
                        this,
                        "导入失败: " + err.getMessage(),
                        Toast.LENGTH_LONG
                ).show());
            }
        });
    }

    private void runExportProject(String projectName, Uri treeUri) {
        Toast.makeText(this, "正在导出 " + projectName + "…", Toast.LENGTH_SHORT).show();
        transferExecutor.execute(() -> {
            try {
                ProjectTransfer.TransferSummary summary = projectTransfer.exportProject(
                        projectName,
                        SafProjectBridge.toDocumentTree(getContentResolver(), treeUri, projectName)
                );
                runOnUiThread(() -> Toast.makeText(
                        this,
                        "已导出 " + summary.projectName() + "（" + summary.filesCopied() + " 文件）",
                        Toast.LENGTH_LONG
                ).show());
            } catch (IOException | RuntimeException err) {
                runOnUiThread(() -> Toast.makeText(
                        this,
                        "导出失败: " + err.getMessage(),
                        Toast.LENGTH_LONG
                ).show());
            }
        });
    }

    private void openInExternalBrowser(String url) {
        Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
        intent.addCategory(Intent.CATEGORY_BROWSABLE);
        try {
            startActivity(intent);
        } catch (ActivityNotFoundException missing) {
            Toast.makeText(this, "未找到可用的系统浏览器", Toast.LENGTH_SHORT).show();
        }
    }

    private void setLoadingText(String text) {
        if (loadingStatus != null && text != null) {
            loadingStatus.setText(text);
        }
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
