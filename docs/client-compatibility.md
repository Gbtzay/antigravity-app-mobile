# Antigravity Linux 客户端兼容性

候选归档位于 `downloads/client/Antigravity-2.32.1-arm64.tar.gz`。本机静态检查记录在 `out/project-review-client-explicit.json`，对应摘要为：

- 文件大小：`212,761,213` 字节
- SHA-256：`473e4cf16aed6f5f289118309f104deb1650245393d0f1e9d2a40b53e73236c9`
- 归档入口：`Antigravity-arm64/antigravity`
- 归档中的 `version` 文件：`44.9.1`
- 主程序和已发现的辅助 ELF 均为 AArch64
- 主程序解释器：`/lib/ld-linux-aarch64.so.1`
- `resources/bin/webm_encoder` 的解释器：`/usr/grte/v5/lib/ld-linux-aarch64.so.1`

这只证明归档完整、路径安全、入口存在，并完成了有界的 ELF 头部和动态依赖解析。它没有证明 Android 设备上的加载器、glibc/GTK/X11 依赖、Electron sandbox、浏览器登录交接、凭据存储或 Agent 命令执行可用。

## 当前客户端运行库 profile

已根据主程序的静态 `DT_NEEDED` 结果建立独立的
`config/client-runtime.lock.json`。它以已验证的
`debian-bookworm-20250101-x11` 为基础，补齐 GTK/GLib/Pango/Cairo、NSS、
D-Bus、ALSA/PulseAudio、GBM/Wayland/X11、字体、证书和 UTF-8 locale。这个
profile 不会改写当前手机上的基础 rootfs 指针，也没有把官方客户端归档放入
rootfs。

当前锁定结果：

- 共 `210` 个 Debian ARM64 包，其中相对于 57 包基础 rootfs 新增 `153` 个。
- 新增包归档大小：`64,452,224` 字节，约 `61.47 MiB`。
- 当前 profile 的完整锁定包大小：`82,776,794` 字节，约 `78.94 MiB`。
- 新增包按 Debian `Installed-Size` 计算约 `278,822,912` 字节，约
  `265.88 MiB`；完整客户端依赖闭包约 `335,204,352` 字节，约 `319.68 MiB`。
- 已在 WSL ext4 临时目录生成并校验客户端资产，资产文件总大小约
  `359,849,551` 字节，即 `343.18 MiB`。资产清单包含 `15,475` 个条目
  （`13,118` 个普通文件、`475` 个符号链接和 `1,882` 个目录）。
- 已从 WSL ext4 工程镜像构建客户端 review APK：
  `out/android/antigravity-mobile-client-runtime-debug.apk`，大小
  `152,240,745` 字节，SHA-256 为
  `c6c7a8725a38daf124ef7bec49dd941661390020280650957cc428459c7821fd`
  （已包含 `RootfsManifest` 百分号编码资产路径校验修复）。
  APK 内 `13,120` 个普通资产文件均通过清单长度和 SHA-256 校验，真实清单
  （`15,477` 条目）已通过 `RootfsManifestReader.read` 解析验证；官方客户端
  归档没有进入 APK。

为避免把 `dbus-user-session` 和完整 systemd 树带入 Android 来宾，锁解析器在
`gsettings-backend` 的 Debian 可选依赖中选择了 `gconf-gsettings-backend`。
这是当前 profile 的可审计依赖选择，是否满足 Electron/GTK 的实际配置访问仍需
官方客户端启动测试确认。

锁定包已经下载到 `downloads/debian-arm64/`，每个归档都按锁中的字节数和
SHA-256 校验。构建器和资产打包器都在 WSL 的 ext4 文件系统中运行。由于
客户端依赖中包含大小写不同的 `PAM.7.gz` 与 `pam.7.gz`，不要把组装中的
临时 rootfs 或资产输出放在 `/mnt/g` 这类大小写不敏感挂载点；否则
`Sys`/`sys`、`Pod`/`pod` 等路径可能在 Gradle 处理时合并。推荐使用 `/tmp`
或 `/home` 下的 WSL ext4 目录：

```bash
cd /home/antigravity/work/antigravity-mobile
bash tools/runtime/build_rootfs.sh \
  --lock config/client-runtime.lock.json \
  --package-cache "/mnt/g/antigravity mobile/downloads/debian-arm64" \
  --output /tmp/antigravity-client-runtime

python3 tools/runtime/package_rootfs.py \
  --rootfs /tmp/antigravity-client-runtime \
  --output /tmp/antigravity-client-runtime-assets \
  --version debian-bookworm-20250101-client
```

打包器在检测到大小写不敏感的输出文件系统会直接拒绝这类路径，避免生成
清单与 APK 内容不一致的试包。

对于包含非 ASCII 字符的来宾文件名，打包器会把 APK 资产名做百分号编码，
清单中的来宾路径保持不变，Android 安装器据此读取并还原原始路径。

APK 也必须从 `/home/antigravity/work/antigravity-mobile` 这个 WSL ext4
工程镜像构建；只把资产输入放在 `/tmp` 而从 `/mnt/g` 运行 Gradle 仍可能在
中间资产目录合并大小写不同的路径。客户端 review APK 的构建参数为：

```bash
cd /home/antigravity/work/antigravity-mobile/android
gradle \
  -PantigravityNativeRuntime=/home/antigravity/work/antigravity-mobile/out/native/runtime \
  -PantigravityX11Jni=/home/antigravity/work/antigravity-mobile/out/native/x11 \
  -PantigravityRootfsAssets=/tmp/antigravity-client-runtime-assets \
  :app:assembleDebug --no-daemon
```

构建结果目前只代表“宿主机已锁定、构建并静态审计”。客户端 review APK 尚未
安装到一加 8T；本轮 ADB 设备列表为空，也没有在 Android 上启动官方客户端，
因此客户端状态仍是 `static-inspected`，不能写成 `device-verified`。

当前阻断项如下：

1. 仍需在 Debian ARM64 来宾中运行官方入口，核对 GTK/Electron/NSS 的实际加载结果和
   软件渲染路径。
2. `webm_encoder` 使用 `/usr/grte/v5/lib/ld-linux-aarch64.so.1`。这一路径是否为启动必需、
   是否能在 Debian ARM64 来宾中满足，必须通过真实启动证据确定。
3. 尚未在目标手机上验证显示、输入、认证回调、凭据目录和真实 Agent 工作流。
4. 文件名中的候选版本 `2.32.1` 与归档内部 `version` 文件的 `44.9.1` 不一致。后续版本
   清单必须同时保留这两个事实，不能把文件名当作客户端版本证明。

在上述问题完成前，客户端状态保持为 `static-inspected`，不能标记为 `device-verified`，也不能把归档放入 APK 或基础 rootfs。
