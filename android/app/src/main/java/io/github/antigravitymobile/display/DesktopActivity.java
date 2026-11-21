package io.github.antigravitymobile.display;

import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.graphics.Color;
import android.graphics.Insets;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.termux.x11.ICmdEntryInterface;
import com.termux.x11.LorieView;
import com.termux.x11.MainActivity;

import io.github.antigravitymobile.runtime.RuntimeService;
import io.github.antigravitymobile.runtime.RuntimeServiceCoordinator;
import io.github.antigravitymobile.runtime.RuntimeState;

/**
 * Embedded X11 desktop display surface.
 *
 * <p>Process ownership remains in {@link RuntimeService}; closing or rotating
 * this Activity detaches the display without stopping the guest process.
 * Clipboard transfer is strictly user-triggered via the toolbar button.</p>
 */
public final class DesktopActivity extends MainActivity {
    private RuntimeService.RuntimeBinder runtimeBinder;
    private boolean runtimeBound;
    private long attachedSessionId;
    private TextView statusBanner;

    private final RuntimeServiceCoordinator.Listener runtimeListener =
            new RuntimeServiceCoordinator.Listener() {
                @Override
                public void onSnapshot(RuntimeServiceCoordinator.Snapshot snapshot) {
                    runOnUiThread(() -> handleRuntimeSnapshot(snapshot));
                }

                @Override
                public void onLog(long sessionId, boolean stderr, String line) {
                    // Runtime logs are persisted by RuntimeService and shown in diagnostics.
                }
            };

    private final ServiceConnection runtimeConnection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            runtimeBinder = (RuntimeService.RuntimeBinder) service;
            runtimeBound = true;
            runtimeBinder.addListener(runtimeListener);
            attachToX11AndSession();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            detachCurrentDisplay();
            runtimeBinder = null;
            runtimeBound = false;
            updateBanner("运行服务连接已断开");
        }
    };

    @Override
    protected boolean showsDisplayNotification() {
        // RuntimeService owns the single foreground notification.
        return false;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // Never poll the Android clipboard in the background; clipboard transfer
        // is strictly user-triggered from the control bar.
        if (prefs != null) {
            prefs.clipboardEnable.put(false);
            prefs.showAdditionalKbd.put(false);
            prefs.displayResolutionMode.put("native");
        }
        setExtraKeysVisible(false);
        installOverlayBar();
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
        detachCurrentDisplay();
        if (runtimeBound) {
            if (runtimeBinder != null) {
                runtimeBinder.removeListener(runtimeListener);
            }
            unbindService(runtimeConnection);
            runtimeBinder = null;
            runtimeBound = false;
        }
        super.onStop();
    }

    @Override
    protected void clientConnectedStateChanged() {
        super.clientConnectedStateChanged();
        runOnUiThread(() -> {
            LorieView view = getLorieView();
            boolean connected = view != null && view.connected();
            updateBanner(connected ? "X11 已连接 (:2)" : "正在连接 X11 显示服务…");
        });
    }

    private void attachToX11AndSession() {
        if (runtimeBinder == null) {
            return;
        }
        RuntimeServiceCoordinator.Snapshot snap = runtimeBinder.snapshot();
        if (snap.installPhase() == RuntimeServiceCoordinator.InstallPhase.READY
                && snap.runtimeState().phase() == RuntimeState.Phase.STOPPED) {
            updateBanner("正在启动 Antigravity 桌面…");
            runtimeBinder.startRuntime();
        }
        ICmdEntryInterface x11 = runtimeBinder.x11Service();
        if (x11 != null) {
            attachDirectX11Service(x11);
        }
        handleRuntimeSnapshot(runtimeBinder.snapshot());
    }

    private void handleRuntimeSnapshot(RuntimeServiceCoordinator.Snapshot snapshot) {
        if (snapshot == null) {
            return;
        }
        RuntimeState state = snapshot.runtimeState();
        long sessionId = state.sessionId();
        if (sessionId != 0L && sessionId != attachedSessionId && runtimeBinder != null) {
            attachedSessionId = sessionId;
            runtimeBinder.attachDisplay(sessionId);
        }
        ICmdEntryInterface x11 = runtimeBinder == null ? null : runtimeBinder.x11Service();
        if (x11 != null && getLorieView() != null && !getLorieView().connected()) {
            attachDirectX11Service(x11);
        }
        boolean connected = getLorieView() != null && getLorieView().connected();
        if (connected) {
            updateBanner("X11 已连接 (" + state.phase() + ")");
        } else {
            updateBanner(snapshot.message());
        }
    }

    private void detachCurrentDisplay() {
        if (runtimeBinder != null && attachedSessionId != 0L) {
            runtimeBinder.detachDisplay(attachedSessionId);
        }
        attachedSessionId = 0L;
    }

    private void installOverlayBar() {
        ViewGroup content = findViewById(android.R.id.content);
        if (content == null) {
            return;
        }
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(Color.argb(175, 18, 22, 30));
        int pad = dp(4);
        bar.setPadding(pad, pad, pad, pad);

        statusBanner = new TextView(this);
        statusBanner.setVisibility(View.GONE);

        bar.addView(actionButton("键盘", v -> {
            LorieView view = getLorieView();
            if (view != null) {
                view.toggleKeyboardVisible();
            }
        }));
        bar.addView(actionButton("粘贴", v -> pasteClipboardExplicitly()));
        bar.addView(actionButton("菜单", v -> showDesktopMenu()));

        FrameLayout.LayoutParams barParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.END
        );
        bar.setOnApplyWindowInsetsListener((view, insets) -> {
            int topInset;
            int rightInset;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Insets bars = insets.getInsets(
                        WindowInsets.Type.statusBars() | WindowInsets.Type.displayCutout()
                );
                topInset = bars.top;
                rightInset = bars.right;
            } else {
                topInset = insets.getSystemWindowInsetTop();
                rightInset = insets.getSystemWindowInsetRight();
            }
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) view.getLayoutParams();
            lp.topMargin = topInset + dp(4);
            lp.rightMargin = rightInset + dp(6);
            view.setLayoutParams(lp);
            return insets;
        });
        content.addView(bar, barParams);
        bar.requestApplyInsets();
    }

    private Button actionButton(String label, View.OnClickListener listener) {
        Button button = new Button(this);
        button.setText(label);
        button.setTextSize(12f);
        button.setAllCaps(false);
        button.setMinimumWidth(0);
        button.setMinWidth(0);
        button.setMinimumHeight(0);
        button.setMinHeight(0);
        int hPad = dp(10);
        int vPad = dp(4);
        button.setPadding(hPad, vPad, hPad, vPad);
        button.setOnClickListener(listener);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        params.leftMargin = dp(6);
        button.setLayoutParams(params);
        return button;
    }

    private void pasteClipboardExplicitly() {
        LorieView view = getLorieView();
        if (view == null || !view.connected()) {
            Toast.makeText(this, "X11 尚未连接，无法粘贴", Toast.LENGTH_SHORT).show();
            return;
        }
        ClipboardManager manager = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (manager == null || !manager.hasPrimaryClip()) {
            Toast.makeText(this, "剪贴板为空", Toast.LENGTH_SHORT).show();
            return;
        }
        ClipData clip = manager.getPrimaryClip();
        if (clip == null || clip.getItemCount() == 0) {
            Toast.makeText(this, "剪贴板为空", Toast.LENGTH_SHORT).show();
            return;
        }
        CharSequence text = clip.getItemAt(0).coerceToText(this);
        byte[] bytes = ClipboardBridge.preparePasteBytes(text);
        if (bytes == null) {
            Toast.makeText(this, "剪贴板中没有可发送文本", Toast.LENGTH_SHORT).show();
            return;
        }
        view.sendTextEvent(bytes);
        Toast.makeText(this, "已发送剪贴板文本", Toast.LENGTH_SHORT).show();
    }

    private void updateBanner(String text) {
        if (statusBanner != null && text != null) {
            statusBanner.setText(text);
        }
    }

    private void showDesktopMenu() {
        boolean extraKeysShown = prefs != null && prefs.showAdditionalKbd.get();
        String[] items = new String[] {
                extraKeysShown ? "隐藏底部扩展键栏" : "显示底部扩展键栏",
                "切换原生 WebView 视图（原生滚动/中文输入）",
                "打开控制台与 SAF 项目管理",
                "查看运行诊断",
                "停止后台服务"
        };
        new AlertDialog.Builder(this)
                .setTitle("Antigravity Mobile")
                .setItems(items, (dialog, which) -> {
                    if (which == 0 && prefs != null) {
                        boolean next = !extraKeysShown;
                        prefs.showAdditionalKbd.put(next);
                        setExtraKeysVisible(next);
                    } else if (which == 1) {
                        startActivity(new Intent(this, WebAppActivity.class));
                    } else if (which == 2) {
                        Intent control = new Intent(this, io.github.antigravitymobile.MainActivity.class);
                        control.putExtra(io.github.antigravitymobile.MainActivity.EXTRA_STAY_IN_CONTROL, true);
                        startActivity(control);
                        finish();
                    } else if (which == 3 && runtimeBinder != null) {
                        new AlertDialog.Builder(this)
                                .setTitle("运行诊断")
                                .setMessage(runtimeBinder.diagnosticsSummary())
                                .setPositiveButton("关闭", null)
                                .show();
                    } else if (which == 4 && runtimeBinder != null) {
                        runtimeBinder.stopRuntime();
                        Toast.makeText(this, "正在停止后台运行服务", Toast.LENGTH_SHORT).show();
                    }
                })
                .show();
    }

    private void setExtraKeysVisible(boolean visible) {
        View pager = findViewById(com.termux.x11.R.id.terminal_toolbar_view_pager);
        if (pager != null) {
            pager.setVisibility(visible ? View.VISIBLE : View.GONE);
        }
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
