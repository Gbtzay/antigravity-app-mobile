# Antigravity Mobile 用户指南

Antigravity Mobile 是一个运行在未 Root Android 手机上的本地宿主应用：它在应用私有目录中通过 **PRoot + Debian bookworm ARM64 用户空间 + 内嵌 Termux:X11 (`libXlorie.so`)** 运行官方 Linux ARM64 桌面版 **Google Antigravity App**。

## 权限与安全边界

- 仅申请 `INTERNET`、`POST_NOTIFICATIONS`、`FOREGROUND_SERVICE` 三项显式权限。
- 不需要 Root、Shizuku、无障碍服务、`WRITE_SECURE_SETTINGS` 或全域文件存储权限。
- 后台不轮询系统剪贴板，剪贴板粘贴仅在用户点击顶部栏 **粘贴** 按钮时触发。
- 官方 Antigravity 客户端归档单独安装于应用私有目录 `files/antigravity/client/versions/`，不进入公共源码或基础 rootfs；在非 Root Android PRoot 下启用 `--no-sandbox --disable-gpu`（外层仍受 Android 应用沙箱与 SELinux Enforcing 隔离）。

## 日常使用步骤

1. **安装运行环境**：首次打开应用，在主界面点击 **安装环境**，等待运行环境与 Debian ARM64 rootfs 校验并提交。
2. **启动与打开显示**：点击 **启动** 拉起后台 `RuntimeService`、X11 `:2` 服务与客户端，随后点击 **显示** 进入 `DesktopActivity`。
   - 关闭显示页面（点击顶部栏 **返回**）不会停止后台进程；需要彻底结束来宾进程时请在主界面点击 **停止**。
3. **输入与剪贴板**：
   - 点击顶部栏 **键盘** 唤起系统输入法（支持中文输入）。
   - 点击顶部栏 **粘贴** 将当前剪贴板文本显式发送到焦点窗口。
4. **Google 账号登录**：
   - 在客户端登录界面点击 **Continue with Google**，宿主会通过 `BrowserBridge` 自动唤起手机自带浏览器打开 `https://accounts.google.com`；
   - 完成登录后通过本机回环 `http://localhost:<port>/auth/callback` 自动回传给客户端。
   - 如需为客户端指定本地 HTTP/SOCKS5 代理，可在应用私有目录 `files/antigravity/home/.antigravity-proxy` 写入单行代理地址（例如 `http://127.0.0.1:7890`），宿主会自动注入 `NO_PROXY=127.0.0.1,localhost` 保护本地回调。
5. **项目导入与导出（SAF）**：
   - 点击 **导入项目 (SAF)** 通过系统文件选择器选择手机中的项目文件夹，安全复制到私有目录 `/projects/<项目名>`。
   - 点击 **导出项目 (SAF)** 选择私有目录中的单个项目并导出到手机指定目录；导出过程严格隔离，绝不包含 `home/`、账号信息、凭据或日志。
6. **诊断排查**：主界面点击 **诊断** 可查看当前 `native` / `rootfs` / `client` 版本指针、安装事务日志、X11 状态与最近访客输出日志。
