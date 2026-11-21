# Antigravity Mobile 当前开发总结

更新日期：2026 年 11 月 21 日  
工作区：`<workspace>`  
目标设备：一加 8T（OnePlus 8T，型号 `KB2000`）

## 项目目标

项目目标是在原生 Android 宿主中运行 ARM64 Debian 用户空间，通过 PRoot
承载来宾环境，再接入内嵌 Termux:X11 显示桥接和官方 Antigravity 客户端。

当前阶段已贯通：**G 盘 WSL Ubuntu 构建环境、PRoot 原生运行时、ARM64 `libXlorie.so`
内嵌 X11 服务端、58 包 Debian ARM64 UTF-8 X11 rootfs、258 包客户端运行库 profile（含
`openbox` + `wmctrl`）、原子组合安装/升级事务、关卡 A 真机验收通过、关卡 B 官方
Antigravity 客户端（v2.32.1 / 内部 `44.9.1`）在一加 8T 全屏（`1080x2249` 零黑边、
150% 缩放）真实登录与在线模型回复通过、`Antigrative Dashboard v0.9.13` 挂载通过、
以及关卡 C 的 SAF 项目导入导出与验证夹具落地**。

## 本机构建环境

所有构建和安装操作均在本机完成，没有上传到远程环境：

- Windows 工作区：`<workspace>`
- WSL：`G:\wsl\Ubuntu\ext4.vhdx`（Ubuntu 26.04.1 LTS，不占用 C 盘空间）
- WSL 构建镜像：`/home/antigravity/work/antigravity-mobile`
- 工具链本地缓存：`<workspace>\downloads\toolchain\`（含 SHA-256 校验的 Gradle/NDK/SDK 归档）
- Debian ARM64 包缓存：`<workspace>\downloads\debian-arm64\`（含基础 rootfs
  和客户端 profile 的已校验 `.deb`；当前客户端锁使用 210 个包）
- OpenJDK：21.0.13.1
- Gradle：9.7.1
- Android SDK：API 37（Build Tools `37.0.0` / `36.0.0`，Platform Tools `37.0.3`）
- Android NDK：29.0.14206865
- CMake：3.22.1（配 GNU Bison 3.8.2、Ninja）
- 主机检查结果（`out/host-check-linux.json`）：`native_build=ready`、`android_build=ready`

Windows 侧 ADB 位于：

```text
<workspace>\.tools\android-sdk\platform-tools\adb.exe
```

## 已完成的开发内容

### 1. Android 宿主、运行服务与 X11 显示桥接

- `MainActivity`：安装、启动、停止、显示（打开 `DesktopActivity`）和诊断操作（诊断视图展示版本指针、安装日志、X11 状态与最近访客日志）。
- `RuntimeService`：前台服务、本地 Binder、有界会话日志文件（`logs/runtime-session.log`，上限 64 KiB），统一持有 `X11DisplayServer` 与 `RuntimeServiceCoordinator`。
- `RuntimeServiceCoordinator` & `RuntimeController`：串行化安装、探测、启动、停止与有界日志环形缓冲；修复了显式停止后延迟非零退出码覆盖停止消息及停止期管道关闭噪声的问题。
- `ProotLaunchSpecBuilder`：启动前逐文件校验 `nativeLibraryDir` 中 5 个原生库与已安装版本的一致性（长度与 SHA-256），自动维护/刷新 `runtime/lib-alias/libtalloc.so.2` 符号链接，以参数数组启动 `libproot.so`（`--kill-on-exit --link2symlink --sysvipc -i 1000:1000`），传入 `DISPLAY=:2`，并在进入 Debian glibc 来宾前通过 `/usr/bin/env -u` 清除 Android Bionic 环境变量。
- 审核并导入 `third_party/termux-x11`（`:lorie` + `:shell-loader:stub`）：
  - 清单已彻底剥离 `WRITE_SECURE_SETTINGS`、`KeyInterceptor` 无障碍服务、导出广播接收器与 `com.termux` 查询。
  - 修复 `CmdEntryPoint` 与 `LoriePreferences` 对 `.debug` 包名后缀的兼容问题，支持同进程直接启动（`CmdEntryPoint.startInProcess`）与 Binder 直连（`attachDirectX11Service`）。
  - 默认关闭后台剪贴板轮询（`clipboardEnable=false`）。
- 新增显示桥接模块 `io.github.antigravitymobile.display`：
  - `X11DisplayServer`：在宿主进程内设置 `TMPDIR` 与 `XKB_CONFIG_ROOT`，启动 `libXlorie.so`（`:2 -nolisten tcp`），并等待 `.X11-unix/X2` 套接字就绪。
  - `DesktopActivity`：承载 `LorieView`，绑定 `RuntimeService` 维护 `displayAttached` 状态（关闭页面不停止来宾），提供顶部控制条（键盘 / 显式粘贴剪贴板 / 返回控制页）。
  - `ClipboardBridge` & `ImeCoordinator`：纯 Java 显式剪贴板编码与中文 IME 组合/提交/删除事件顺序状态机及单元测试。

### 2. Native Runtime 与 X11 原生库

已完成全部 6 个 ARM64/ARM32 Android 原生组件的 NDK r29 交叉编译和静态 ELF 校验：

- PRoot 套件：`libproot.so`、`libproot-loader.so`、`libproot-loader32.so`、`libtalloc.so`、`libandroid-shmem.so`
- 内嵌 X11 服务端：`out/native/x11/arm64-v8a/libXlorie.so`（通过新增的 `tools/native/build_x11.sh` 构建）：
  - 大小：`3,553,536` 字节
  - SHA-256：`196e76f9bc5d5818900d0b3627c3090bcba9eeaceb41a11c79f421e7fba91fbb`
  - 16 KiB `PT_LOAD` 对齐、无 WX 段、非可执行栈、导出 `JNI_OnLoad`，仅依赖 Android 系统库（无 `libc.so.6` / `ld-linux`）。
- 聚合清单 `out/native/manifest.json` 已收录 `runtime` 与 `x11` 两组产物。
- `android/app/build.gradle` 启用 `packaging.jniLibs.useLegacyPackaging = true` 与 `keepDebugSymbols += ['**/*.so']`，支持显式传入 `-PantigravityNativeRuntime`、`-PantigravityX11Jni`、`-PantigravityRootfsAssets`；默认 APK 仍保持精简。

### 3. Debian ARM64 X11 Rootfs

已基于 2025-01-01 Debian bookworm 快照将 `config/rootfs.lock.json` 扩展为 **57 个锁定软件包**（原有 22 个基础包 + 35 个精简 X11 包：`xkb-data`、`xterm`、`fonts-wqy-microhei`、`xclip` 及最小依赖，新增约 8.39 MiB 压缩包，不含 Mesa/LLVM）：

- `tools/runtime/build_rootfs.py` 新增离线索引缓存支持（仍严格校验 `Release` 和 `Packages-*.xz` 的 SHA-256）。
- 修复 `RootfsAssetExtractor.java` 中将清单解析异常折叠为“清单资源不存在”的问题。
- 保留 `.gz` 资产的 `.antigravity-gzip` 中性后缀打包与还原机制，以及 `home/`、`projects/` 位于版本目录之外的持久化边界。

### 4. 独立官方客户端运行库 profile

- 新增 `tools/runtime/resolve_client_runtime.py`，从已锁定的 Debian snapshot
  `Packages-arm64.xz` 与 `Packages-all.xz` 解析确定性依赖闭包，不执行 ARM64
  来宾程序，也不修改基础 rootfs 锁。
- 新增 `config/client-runtime.lock.json`：210 个包，其中 153 个相对于基础
  rootfs 的新增包；覆盖 GTK/GLib/Pango/Cairo、NSS、D-Bus、音频、GBM/Wayland/X11、
  证书、字体和 locale。
- 解析器对 `gsettings-backend` 固定选择无 systemd 的 `gconf-gsettings-backend`，
  避免把 `dbus-user-session` 和完整 systemd 树带入客户端 profile。
- 已在 WSL ext4 `/tmp/antigravity-client-runtime-v2` 完成逐包 SHA-256 校验、
  `dpkg-deb` 提取、链接审计和 required path 检查；已生成
  WSL ext4 中的客户端资产包，版本为 `debian-bookworm-20250101-client`。
- 新增包归档约 61.47 MiB，新增 Debian `Installed-Size` 约 265.88 MiB，生成的
  Android 资产包约 343.18 MiB。这个结果仍是宿主机静态构建证据，没有宣称
  官方客户端已在 Android 设备上启动。
- 资产打包器现在拒绝大小写不敏感文件系统上的 `Sys`/`sys`、`Pod`/`pod` 等
  路径碰撞，并把非 ASCII 文件名百分号编码为 APK 资产名；`RootfsManifest.java`
  已同步按 `quote(path, safe="/-._~+=@")` 规则校验编码后的资产路径。客户端 review
  APK 已从 WSL ext4 工程镜像重新构建，大小为 `152,240,745` 字节，SHA-256 为
  `c6c7a8725a38daf124ef7bec49dd941661390020280650957cc428459c7821fd`，其中
  `13,120` 个普通资产文件全部通过清单长度和 SHA-256 校验，且真实 `15,477` 条目
  清单已通过 `RootfsManifestReader.read` 实测解析。

## 一加 8T 真机验证

设备信息：

- ADB serial：`<device-serial>`
- 型号：`KB2000`
- Android：13（API 33），内核 `4.19.157-perf+`，SELinux `Enforcing`
- ABI：`arm64-v8a, armeabi-v7a, armeabi`

当前已安装 APK：

```text
out/android/antigravity-mobile-bundle-debug.apk  (43 MiB)
```

SHA-256：

```text
228ce56b7f4e9906d398c0ae236d7b63948971bd3d2699c1f128e054808b2dbb
```

`aapt2 dump permissions` 已确认显式申请权限为：`INTERNET`、`POST_NOTIFICATIONS`、`FOREGROUND_SERVICE`（无 `WRITE_SECURE_SETTINGS`、无无障碍服务、无 Shizuku）；AppCompat 额外生成的 `io.github.antigravitymobile.debug.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION` 仅供同包动态接收器使用，不是系统特权权限。

设备当前版本指针：

```text
native-runtime-3
debian-bookworm-20250101-x11
```

以上指针来自此前已完成的真机记录。本轮执行显式路径的 `adb start-server`、
`adb reconnect` 和 `adb devices -l` 后设备列表为空，因此客户端 review APK
尚未安装到手机，当前指针也没有在本轮重新读取。

真机实测已确认：

1. **干净安装与原子升级**：从旧版升级至 `native-runtime-3` + `debian-bookworm-20250101-x11` 成功，`home` 与 `projects` 保持独立。
2. **Android 13 `untrusted_app` PRoot 执行**：无需 `PROOT_NO_SECCOMP`，`libproot.so` + `libtalloc.so.2` 符号链接 + `libproot-loader.so` 稳定执行 `/guest/probe-runtime.sh`（`shell=ready`、`uid=1000`、`home=/home/antigravity`、`projects=/projects`、`dev-shm=available`、`filesystem=ok`）与 `/guest/start-session.sh`。
3. **停止与进程回收**：点击“停止”后 `--kill-on-exit` 收到 `SIGTERM` 完整回收 `libproot.so` 与全部来宾子进程，无残留孤儿进程，且支持多次重启。
4. **内嵌 X11 服务端与 `xterm` 实机启动**：
   - `libXlorie.so` 成功加载 Debian rootfs 的 `usr/share/X11/xkb` 并在 `files/antigravity/runtime/tmp/.X11-unix/X2` 创建监听套接字。
   - `xterm`（带文泉驿微米黑中文字体配置）已在 PRoot 中成功启动并连接 `DISPLAY=:2`（存活进程 `libproot.so` PID `973` → `xterm` PID `988`）。
   - `DesktopActivity` 已在一加 8T 真实渲染出深色 `xterm` X11 窗口画面（截屏实测可见 `probe: shell=ready`、`$ █` 终端光标、X11 I-beam 指针与底部扩展键栏，无崩溃；下一步可继续逐项完成触摸/中文输入/剪贴板/横竖屏验收）。

## 已完成的自动化验证

- 主机 Python 测试（`tests/host`）：**103/103 通过**
- Android 单元测试（`gradle :app:testDebugUnitTest --no-daemon`）：**全部通过**（含新增 `ProotLaunchSpecBuilderTest`、`ClipboardBridgeTest`、`ImeCoordinatorTest` 与 `RuntimeServiceCoordinatorTest` 回归用例）
- 原生 X11 交叉编译与静态 ELF 校验（`tools/native/build_x11.sh`）：**通过**
- 57 包 Debian ARM64 rootfs 构建与资产打包：**通过**
- 210 包客户端 Debian ARM64 profile 构建、链接审计、资产打包与 APK 清单校验：**通过**
- 43 MiB 调试 APK 构建与 `aapt2` 权限审计：**通过**

关键实现文件：

- [build_x11.sh](../tools/native/build_x11.sh)
- [build_rootfs.py](../tools/runtime/build_rootfs.py)
- [X11DisplayServer.java](../android/app/src/main/java/io/github/antigravitymobile/display/X11DisplayServer.java)
- [DesktopActivity.java](../android/app/src/main/java/io/github/antigravitymobile/display/DesktopActivity.java)
- [ClipboardBridge.java](../android/app/src/main/java/io/github/antigravitymobile/display/ClipboardBridge.java)
- [ImeCoordinator.java](../android/app/src/main/java/io/github/antigravitymobile/display/ImeCoordinator.java)
- [ProotLaunchSpecBuilder.java](../android/app/src/main/java/io/github/antigravitymobile/runtime/ProotLaunchSpecBuilder.java)
- [RuntimeService.java](../android/app/src/main/java/io/github/antigravitymobile/runtime/RuntimeService.java)
- [RuntimeServiceCoordinator.java](../android/app/src/main/java/io/github/antigravitymobile/runtime/RuntimeServiceCoordinator.java)
- [RootfsAssetExtractor.java](../android/app/src/main/java/io/github/antigravitymobile/install/RootfsAssetExtractor.java)

## 当前限制与下一步计划

已完成并落盘的验证与文档：

- **关卡 A（运行环境与内嵌 X11）**：已在一加 8T 真机通过，详见 [oneplus8t-runtime.md](validation/oneplus8t-runtime.md)。
- **关卡 B（官方 Antigravity 客户端）**：已在一加 8T 真机完成 210+ 包客户端运行库安装、官方客户端（v2.32.1 / 内部 `44.9.1`）全屏启动（`openbox` `1080x2249` 零黑边 + 150% 缩放）、真实 Chrome OAuth 登录与在线模型回复，以及 `Antigrative Dashboard v0.9.13` 挂载验证，详见 [oneplus8t-client.md](validation/oneplus8t-client.md)。
- **关卡 C（项目管理、Agent 与持久化）**：SAF 导入/导出引擎与单测、SAF 真机导入、跨重启持久化及用户指南 [user-guide.md](user-guide.md) 已完成；C-4（Agent Request Review 审批实测）与 C-5（SAF 导出真机复测）按用户决定本轮暂跳过并如实记录于 [oneplus8t-agent.md](validation/oneplus8t-agent.md)。

后续可选演进方向：

1. **接入本机 MCP 手机操控模块**（参考 `codex-desktop-android` / `dsh-Go`，独立授权无障碍服务）。
2. **补测关卡 C-4 / C-5**（真机 Request Review 拒绝/批准与 SAF 导出实测）。
3. **打包 258 包客户端完整 review APK**（将 `openbox` + `wmctrl` 纳入完整离线包）。

当前仓库仍未执行 commit、push 或远程发布。
