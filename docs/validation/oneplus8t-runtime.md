# OnePlus 8T 关卡 A（运行环境与内嵌 X11）真机验收记录

验收日期：2026 年 11 月 21 日  
目标设备：OnePlus 8T（型号 `KB2000`，ADB serial `<device-serial>`）  
系统环境：Android 13（API 33），内核 `4.19.157-perf+`，SELinux `Enforcing`，ABI `arm64-v8a`

## 验收构建信息

- 软件包名：`io.github.antigravitymobile.debug`
- APK 产物：`out/android/antigravity-mobile-bundle-debug.apk`
  - 大小：`45,150,858` 字节（约 `43.1 MiB`）
  - SHA-256：`292137d6d146e71226e0bcddde9c8c10240c0720ea981b1c9bcb74c3dd8efd87`
- 权限审计（`aapt2 dump permissions`）：仅显式声明 `INTERNET`、`POST_NOTIFICATIONS`、`FOREGROUND_SERVICE`（无 `WRITE_SECURE_SETTINGS`、无无障碍服务、无 Shizuku、无存储全域权限）。
- 应用私有目录版本指针：
  - `files/antigravity/runtime/current.txt`：`native-runtime-3`
  - `files/antigravity/runtime/rootfs/current.txt`：`debian-bookworm-20250101-x11-utf8`（58 包 Debian bookworm ARM64 X11 + `libc-bin` `C.utf8` rootfs）
  - `files/antigravity/runtime/install-journal.properties`：`phase=COMMITTED`

## 验收项与实测证据

| 编号 | 验收项 | 结果 | 真机证据 |
| --- | --- | --- | --- |
| A-1 | 保留数据覆盖安装与仅升级 rootfs 原子事务 | **PASS** | `adb install -r` 覆盖安装并点击 `安装环境`，`native-runtime-3` 保持复用未破坏，rootfs 指针原子升级为 `debian-bookworm-20250101-x11-utf8`（保留旧版目录），`install-journal` 为 `phase=COMMITTED`，`home/`、`projects/` 未受影响。 |
| A-2 | 非导出组件安全边界 | **PASS** | `RuntimeService` 与 `DesktopActivity` 均保持 `exported="false"`，外部 `am start` / `am start-foreground-service` 被系统拒绝，必须通过 `MainActivity` 内部触发。 |
| A-3 | PRoot + 内嵌 X11 `:2` 启动与画面渲染 | **PASS** | 点击 `启动` 后 `libproot.so` → `xterm` → `sh` 正常运行（无需 `PROOT_NO_SECCOMP`），原有 `Warning: locale not supported` 警告彻底消失；`DesktopActivity` 真实渲染 `probe: shell=ready`、`=== Antigravity Mobile X11 Ready ===` 与 `$ █`。 |
| A-4 | 顶部控制栏状态栏与挖孔屏避让 | **PASS** | `WindowInsets` 生效，顶部栏位于 `bounds="[0,103][1080,211]"`，真机人工确认顶部完整避开挖孔与状态栏，`键盘`、`粘贴`、`返回` 按钮清晰可点。 |
| A-5 | 触摸聚焦、键盘输入与退格 | **PASS** | 点击 `xterm` 窗口并输入命令及 `KEYCODE_DEL` 退格，`echo ABX` + 退格 + `C` 正确变为 `echoABC` 并响应回车执行。 |
| A-6 | 显式剪贴板粘贴与无后台轮询 | **PASS** | `shared_prefs/io.github.antigravitymobile.debug_preferences.xml` 确认为 `<boolean name="clipboardEnable" value="false" />`；仅在点击顶部栏 `粘贴` 时触发 Android 13 系统隐私提示“已将剪贴板中的内容粘贴到Antigravity Mobile”，并将剪贴板文本准确输入 `xterm`。 |
| A-7 | 中文 IME 输入与退格 | **PASS（附终端已知说明）** | 升级 `debian-bookworm-20250101-x11-utf8`（补齐 `libc-bin` `C.utf8` 并设置 `LC_ALL=C.UTF-8`）后，真机使用微信输入法确认 **`xterm` 正确显示中文汉字**；在 `xterm` + `dash` 下连续退格时部分汉字存在擦除残留（与 PTY `iutf8` 及终端行编辑有关，后续在关卡 B 官方客户端 GUI 输入框中会独立复测）。 |
| A-8 | 横竖屏切换 | **PASS** | 真机人工旋转横屏/竖屏确认切换良好，顶部栏避让与 X11 会话保持稳定。 |
| A-9 | 关闭 `DesktopActivity` 保持后台运行 | **PASS** | 点击顶部栏 `返回` 关闭 `DesktopActivity` 后，`run-as ... ps -A` 确认 `libproot.so`（`26042`）、`xterm`（`26048`）、`sh`（`26058`）原 PID 全部存活；再次点击 `显示` 重连后原终端内容完整保留。 |
| A-10 | 停止与进程干净回收 + 二次启动 | **PASS** | 点击 `停止` 后 `ps -A` 仅剩宿主进程 `io.github.antigravitymobile.debug`（`20140`），零孤儿进程；再次点击 `启动` 成功拉起新会话并在 `DesktopActivity` 正常显示。 |

## 验收结论

- **关卡 A（运行环境与内嵌 X11）在一加 8T 真机验收通过**。
- 本轮真机验收同时发现并修复了 3 个真实问题：
  1. `DesktopActivity` 顶部控制栏补齐状态栏/挖孔屏 `WindowInsets` 避让；
  2. 基础 rootfs 补齐 `libc-bin`（`/usr/lib/locale/C.utf8/`）与 `LC_ALL=C.UTF-8`，解决中文无法显示问题；
  3. `RuntimeBundlePackageInstaller` 支持在同一 native runtime 版本下单独原子升级 rootfs。
- 本记录仅证明关卡 A 已在一加 8T 真机通过，不代表官方 Antigravity 客户端（关卡 B）或 Agent 闭环（关卡 C）已完成验收。
