# Antigravity Mobile (Unofficial)

> **免责声明 / Disclaimer**  
> 本项目是一个**非官方（Unofficial）**独立社区适配工程，与 Google LLC 无任何关联，亦未获得 Google 的认可、赞助或授权。  
> "Google" 与 "Antigravity" 均为 Google LLC 的商标。本仓库**不包含也不再分发**任何 Google 官方 Antigravity 客户端程序、专有二进制文件、商标图标或账号凭据；用户必须自行从 Google 官方合法渠道获取 Linux ARM64 客户端，并自行遵守 Google 的相关服务条款。

## 项目简介

Antigravity Mobile 是一个运行在**未 Root Android 手机**上的原生 Android 宿主应用。它在应用私有目录中通过 **PRoot + Debian bookworm ARM64 用户空间 + 内嵌 Termux:X11 (`libXlorie.so`) + Openbox** 承载官方 Linux ARM64 桌面版 Google Antigravity App，并保留官方本地执行与浏览器 OAuth 登录体验。

- **真机验证范围**：当前仅在 **OnePlus 8T (`KB2000`, Android 13 / API 33, SELinux `Enforcing`, `arm64-v8a`)** 上完成真机实测，不保证在其他机型或 Android 版本上可直接运行。
- **许可证**：宿主与适配源码采用 [GNU GPL-3.0](LICENSE)；第三方组件声明见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。

## 核心特性与安全边界

- **最小权限原则**：仅显式申请 `INTERNET`、`POST_NOTIFICATIONS`、`FOREGROUND_SERVICE` 三项权限；不需要 Root、Shizuku、无障碍服务、`WRITE_SECURE_SETTINGS` 或全域文件存储权限。
- **不篡改官方客户端**：官方客户端归档独立安装于应用私有目录 `files/antigravity/client/versions/`，不进入 APK、不进入基础 rootfs，不修改 `antigravity` 二进制或 `app.asar`。
- **显式剪贴板传输**：默认关闭后台剪贴板轮询（`clipboardEnable=false`），仅在用户手动点击顶部栏「粘贴」时读取剪贴板。
- **真实浏览器 OAuth 交接**：通过 `BrowserBridge` 仅允许将 `https://` 及本机回环 `http://127.0.0.1` / `localhost` 交接给系统浏览器完成官方登录，日志不记录任何 OAuth 参数或凭据。
- **原生 SAF 项目导入导出**：通过 Android Storage Access Framework (`ACTION_OPEN_DOCUMENT_TREE`) 复制导入/导出私有 `/projects/` 目录中的项目，拒绝路径穿越与符号链接，绝不导出 `home/`、账号信息或日志。
- **非 Root PRoot 沙箱说明**：Android 13 非 Root `untrusted_app` 无法创建 Linux `CLONE_NEWUSER` 命名空间或设置 `chrome-sandbox` 为 `root:root 4755`，因此在 PRoot 中启动客户端时传入 `--no-sandbox --disable-gpu`；外层仍受 Android 应用沙箱与 SELinux `Enforcing` 隔离，但来宾内部不再具备 Chromium 二次内核命名空间隔离，请知悉并自行评估风险。

## 文档导航

- 构建环境与复现指南：[docs/build.md](docs/build.md)
- 用户使用指南：[docs/user-guide.md](docs/user-guide.md)
- Debian ARM64 Rootfs 说明：[docs/rootfs.md](docs/rootfs.md)
- 官方客户端兼容性记录：[docs/client-compatibility.md](docs/client-compatibility.md)
- OnePlus 8T 真机验收记录：
  - 关卡 A（运行环境与内嵌 X11）：[docs/validation/oneplus8t-runtime.md](docs/validation/oneplus8t-runtime.md)
  - 关卡 B（官方客户端启动、OAuth 登录与在线对话）：[docs/validation/oneplus8t-client.md](docs/validation/oneplus8t-client.md)
  - 关卡 C（SAF 项目管理、持久化与测试夹具）：[docs/validation/oneplus8t-agent.md](docs/validation/oneplus8t-agent.md)

## 致谢与贡献者

- **维护者**：[Gbtzay](https://github.com/Gbtzay) (`xB70sR71`)
- **AI 协作撰稿与开发**：Antigravity（Google DeepMind 开发的 AI 编程助手；仅作为开发协作工具参与，不代表 Google 官方背书）

本项目在宿主构建、X11 显示与 PRoot 适配过程中参考或使用了以下开源项目：

- [Termux:X11](https://github.com/termux/termux-x11)（GPL-3.0）
- [PRoot](https://github.com/termux/proot)、[talloc](https://talloc.samba.org/)、[libandroid-shmem](https://github.com/termux/libandroid-shmem)
- [Debian](https://www.debian.org/) 与 [Openbox](http://openbox.org/)
- 架构调研亦参考了社区项目 [codex-desktop-android](https://github.com/JinShichang/codex-desktop-android)
