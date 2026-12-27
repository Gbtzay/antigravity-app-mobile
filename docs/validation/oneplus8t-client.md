# OnePlus 8T 关卡 B（官方 Antigravity 客户端）真机验收记录

验收日期：2026 年 11 月 21 日  
目标设备：OnePlus 8T（型号 `KB2000`，ADB serial `<device-serial>`）  
系统环境：Android 13（API 33），内核 `4.19.157-perf+`，SELinux `Enforcing`，ABI `arm64-v8a`

## 验收构建与版本信息

- **Android 宿主**：`io.github.antigravitymobile.debug`
  - 210 包客户端运行库 review APK：`out/android/antigravity-mobile-client-runtime-debug.apk`（`151,407,352` 字节，SHA-256 `9f56951d31b3eaef3ac8e4921ef13e9953bab0fd0aaea2ec9e47abe8c6706eef`）
  - 宿主增量调试 APK（含 `BrowserBridge`、独立 `/client` 挂载、可选代理配置）：`out/android/antigravity-mobile-bundle-debug.apk`（`45,284,685` 字节，SHA-256 `f3a059302bfdcc5b2510905d46bbb5d3ea0ebb4287107c6c48cfe3a561522b37`）
- **Native Runtime 指针**：`native-runtime-3`
- **Rootfs 指针**：`debian-bookworm-20250101-client`（210 包 Debian bookworm ARM64 客户端运行库，`15,477` 条目）
- **官方 Antigravity 客户端（独立版本目录，未打包进 APK 或 rootfs）**：
  - 本地归档：`downloads/client/Antigravity-2.32.1-arm64.tar.gz`（`212,761,213` 字节，SHA-256 `473e4cf16aed6f5f289118309f104deb1650245393d0f1e9d2a40b53e73236c9`）
  - 候选文件名版本：`2.32.1`
  - 归档内部 `Antigravity-arm64/version`：`44.9.1`（两项事实均保留）
  - 手机独立安装目录：`files/antigravity/client/versions/2.32.1-internal-44.9.1/`（指针 `files/antigravity/client/current.txt`）

## 已获用户明确授权的启动参数

- `--no-sandbox`：在无放宽参数启动时，实测 PRoot `-v 2` 在 `translate("/client/Antigravity-arm64/chrome-sandbox")` 后主进程及子进程立即以 `SIGTRAP`（signal 5）退出（Android 13 非 Root `untrusted_app` 无法创建 `CLONE_NEWUSER` 亦无法将 `chrome-sandbox` 设为 `root:root 4755`）。已披露残余风险并获用户书面授权启用 `--no-sandbox`，未修改任何官方二进制。
- `--disable-gpu`：实测日志显示 `Could not dlopen libGL.so.1` 后自动回退纯软件渲染，显式传入 `--disable-gpu` 作为软件渲染基线。

## 验收项与实测证据

| 编号 | 验收项 | 结果 | 真机证据 |
| --- | --- | --- | --- |
| B-1 | 210 包客户端运行库独立安装与指针保护 | **PASS** | 保留数据覆盖安装 `antigravity-mobile-client-runtime-debug.apk` 时原 `debian-bookworm-20250101-x11-utf8` 指针未变；点击 `安装环境` 后 18 秒内完成 15,477 条目（含非 ASCII 百分号编码资产）逐文件 SHA-256 校验与原子提交，`rootfs/current.txt` 切换为 `debian-bookworm-20250101-client`，旧版本目录完整保留。 |
| B-2 | 官方客户端独立部署与动态链接库解析 | **PASS** | 归档经真机 `sha256sum` 校验后解压至 `client/versions/2.32.1-internal-44.9.1/`；PRoot 内 `/lib/ld-linux-aarch64.so.1 --list /client/Antigravity-arm64/antigravity` 输出全部依赖 100% 解析成功（零 `not found`）。 |
| B-3 | `webm_encoder` 影响核实 | **PASS（不阻断启动与核心功能）** | 实测客户端主进程、`language_server` 与 WebUI 完整启动，未受 `resources/bin/webm_encoder` 的 `/usr/grte/v5/lib/ld-linux-aarch64.so.1` 解释器路径阻断。 |
| B-4 | 客户端 UI 渲染与进程树稳定 | **PASS** | 经 `MainActivity` → `启动` → `显示` 在 `DesktopActivity` 真实渲染出 **Welcome to Antigravity!** 登录界面（含 `Continue with Google`、`Use Business Account`）；进程树 `libproot.so` → `antigravity` + `language_server` + 3 个渲染进程稳定运行。 |
| B-5 | 真实浏览器 OAuth 登录与回环回调 | **PASS** | 点击 `Continue with Google` 通过 `BrowserBridge` + `/tmp/browser-bin/xdg-open` 自动唤起手机 Chrome 打开 `https://accounts.google.com`（日志仅记录 `scheme://host`，不记录 OAuth query/token）；回调走 `http://localhost:<port>/auth/callback`；补齐 Debian 140 个官方 Mozilla CA 根证书（`/etc/ssl/certs/ca-certificates.crt`）后，真机完成真实 Google 账号登录且登录态在重启后保持有效。 |
| B-6 | 工作区选择与在线模型对话 | **PASS（附 UX 记录）** | 补齐 `gdk-pixbuf` `loaders.cache`、`glib` `gschemas.compiled`、`shared-mime-info` `mime.cache` 后，解决 GTK 文件选择器崩溃问题；成功在私有目录选择工作区（`/projects/demo`），发送真实消息并**收到真实在线模型回复**（账号与内容已脱敏）。注：桌面 GTK3 文件选择框在手机竖屏触控下易用性一般，后续在关卡 C 结合原生 SAF 优化工作区管理。 |

## 本轮真机验收同步修复的根因问题

1. **Rootfs 静态解包缺少 Debian `postinst` 缓存**：
   - `/etc/ssl/certs/ca-certificates.crt` 缺失 → 导致 OAuth 回调换取 token 报 `x509` 证书错误；
   - `gdk-pixbuf` `loaders.cache`、`gschemas.compiled`、`mime.cache` 缺失 → 导致打开 GTK 文件选择框报 `Gtk:ERROR: Unrecognized image file format (SIGABRT)` 黑屏退出；
   - 已在一加 8T 补齐并在 `ProotLaunchSpecBuilder.java` 启动脚本中加入首次自动生成兜底。
2. **`RootfsManifest.java` 资产路径校验**：同步适配 `package_rootfs.py` 的 UTF-8 百分号编码规则，使 210 包客户端清单的 15,477 条目全部通过校验。
3. **`RuntimeBundlePackageInstaller.java` 仅升级 rootfs 事务**：支持在 `native-runtime-3` 版本不变时复用已安装 native runtime 并仅原子升级 rootfs。

## 验收结论

- **关卡 B（官方 Antigravity 客户端启动、真实浏览器 OAuth 登录与在线模型回复）已在一加 8T 真机验收通过**。
- 下一步进入**关卡 C**（SAF 项目导入导出、Request Review 命令审批、本地文件读写与重启持久化验证）。

## 2026-11-27：2.35.2 隔离试跑（未切换日常版本）

在同一台一加 8T（Android 13 / API 33），保持 2.32.1 会话运行。从该客户端配置的 Linux ARM64 更新清单取得官方 `Antigravity.deb`（`168372696` 字节）。整包 SHA-512 与清单一致：`4c031b5ce2feda0a6425750a93a267bbfc6a44caeb449b3e751bfa3cb78297f1e4797a9a3d788216b6e65d20dceb23750d0ade81642041e11c315535d0ea8e6b`。仅解包应用文件，未运行 Debian 安装脚本；手机上全部 454 个普通文件的 SHA-256 与已校验的内容一致，应用自身版本为 `2.35.2`，`resources/package-type` 为 `deb`。

- **隔离**：通过独立 PRoot 进程启动，试跑文件保留在应用私有目录 `files/antigravity/trial-2352-cwaPDEsq/`。新版使用独立的 HOME、项目目录、用户配置和临时目录；复用已有 Debian 运行库和 X11 显示，未加载旧用户资料。
- **启动通过**：手机上使用来宾动态加载器检查主程序（99 条库映射）和语言服务（6 条），均无缺失。连续三次采样观察到新版主程序及 `language_server`，且新 X11 窗口的 PID 属于试跑进程树。
- **在线检查通过**：临时用户配置的 `main.log` 在 `Checking for update` 后约三秒记录 `Update for version 2.35.2 is not available (latest version: 2.35.2, downgrade is allowed).` 和 `[AutoUpdater] Up to date (2.35.2)`。这与旧 `.tar.gz` 版本在发起请求前跳过检查不同。
- **退出与边界**：50 秒到时结束试跑，确认试跑的 PRoot 已退出；原有主程序、语言服务和 X11 窗口仍在，`client/current.txt` 仍是 `2.32.1-internal-44.9.1`。本次未登录新账号、迁移旧账号资料或测试在线对话；当时没有高于 2.35.2 的更新可供下载，**不能据此断言自动下载安装下一版可用**。

## 2026-11-27：2.35.2 切为日常版本

- **备份与回退**：通过宿主「停止」退出旧会话，确认来宾进程已退出后，在应用私有目录 `files/antigravity/rollback-2.32.1-20261127T1531Z/` 创建备份（权限 `0700`）。其中 `home/` 的 3053 个普通文件、`projects/` 的 3 个普通文件逐一通过 SHA-256 对比；目录、文件类型、链接目标、权限及原 `current.txt` 也与源一致。未将用户资料导出手机。
- **正式启动通过**：在 `client/versions/2.35.2-deb/Antigravity-arm64/` 核对 454 个普通文件，原子替换 `client/current.txt` 后，从原宿主控制台启动。实际 PRoot 进程已挂载新版客户端及原 HOME、原项目；客户端、`language_server` 和 X11 窗口均已启动。切换后重新比对，项目内容和目录结构与备份一致。旧客户端目录仍在。
- **网络复核**：日常会话保留原有本机 HTTP 代理，客户端开始检查更新后报告 `net::ERR_EMPTY_RESPONSE`，语言服务获取 OAuth 令牌时报告 `EOF`。在同一台手机的 Debian 运行环境中，对相同的公开更新清单进行对照：验证 TLS 后直连返回 HTTP 200、版本 2.35.2；走原代理在 13 秒内没有收到 HTTP 响应。未变更代理，未退出账号，未验证在线对话。这个结果与使用独立配置时的更新检查成功并不矛盾。
- **如需回退**：先停止来宾，再将客户端指针原子切回 `2.32.1-internal-44.9.1`。需要回退用户资料时，先另存切换后有变化的资料，再从上述私有备份恢复；不要用快照直接覆盖后来编辑的项目。

## 2026-11-27：开启代理后复测

用户确认上轮代理未开启。开启后，在同一台一加 8T 上用原配置启动日常版 `2.35.2-deb`，未修改代理设置。台北时间 **23:39:13**，本次启动的客户端日志记录 `Checking for update`，**23:39:14** 返回 `Up to date (2.35.2)`。在手机的 Debian 环境中，经同一代理单独请求公开的 ARM64 更新清单也返回 HTTP 200，清单版本为 2.35.2。更新检查已恢复；本次没有发送对话消息，也没有更高版本可用于验证自动安装。
