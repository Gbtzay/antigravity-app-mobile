# OnePlus 8T 关卡 C（项目导入导出、Agent 执行与持久化）验收记录

验收日期：2026 年 11 月 21 日  
目标设备：OnePlus 8T（型号 `KB2000`，ADB serial `<device-serial>`）  
系统环境：Android 13（API 33），内核 `4.19.157-perf+`，SELinux `Enforcing`，ABI `arm64-v8a`

## 验收范围与构建信息

- 宿主模块：`ProjectTransfer.java`、`SafProjectBridge.java`、`MainActivity.java`、`DesktopActivity.java`、`WebAppActivity.java`、`ProotLaunchSpecBuilder.java`
- 权限审计（`aapt2 dump permissions`）：零新增存储权限，仍仅显式声明 `INTERNET`、`POST_NOTIFICATIONS`、`FOREGROUND_SERVICE`。
- 自动化验证：
  - 主机 Python 测试（`tests/host`，含 `test_agent_result_verifier.py`）：**100/100 通过**
  - Android 单元测试（`gradle :app:testDebugUnitTest --no-daemon`，含 `ProjectTransferTest`、`BrowserBridgeTest`）：**全部通过**

## 验收项与实测状态

| 编号 | 验收项 | 结果 | 证据说明 |
| --- | --- | --- | --- |
| C-1 | 原生 SAF 项目导入（零存储权限） | **PASS（真机实测）** | 通过 `MainActivity` → `导入项目 (SAF)` 将手机 `Download/agent-smoke` 导入至私有目录 `files/antigravity/projects/agent-smoke/`，`README.md`（272B）、`greet.sh`（35B）、`test.sh`（197B）全部完整落盘。 |
| C-2 | 安全边界（路径穿越、符号链接、凭据隔离） | **PASS（单元测试覆盖）** | `ProjectTransferTest` 覆盖导入 `../escape.txt` 拒绝、导出 `../home` 拒绝、导出符号链接拒绝及 `home/secret-token.txt` 绝不被导出。 |
| C-3 | 路线 A 全屏交互与跨重启持久化 | **PASS（真机实测）** | Openbox + `wmctrl` 实测窗口几何 `0,0 1080x2249`（100% 全屏铺满无黑边，150% 移动端缩放）；多次停止/重启后登录态、`/projects/agent-smoke` 及 `Antigrative Dashboard v0.9.13` 均持久保持。 |
| C-4 | Agent 修改文件与 Request Review 审批 | **DEFERRED（用户本轮跳过真机操作）** | 测试夹具 `tests/fixtures/agent-smoke/` 与验证脚本 `tools/device/verify_agent_result.py` 已就位；本轮核验 `greet.sh` 仍为原始内容，未在真机执行该轮 Agent 审批操作，留待后续需要时补测。 |
| C-5 | 原生 SAF 项目导出真机复测 | **DEFERRED（用户本轮跳过真机操作）** | 代码与单测已就位，本轮未在手机端执行导出到 `/sdcard/Download/` 的人工操作，留待后续补测。 |

## 结论

- 关卡 C 的 SAF 导入、全屏持久化、安全边界单测及验收夹具/脚本均已落地并通过验证；C-4 与 C-5 按用户决定本轮暂跳过，记录保持诚实透明，未将其虚标为真机已测。
