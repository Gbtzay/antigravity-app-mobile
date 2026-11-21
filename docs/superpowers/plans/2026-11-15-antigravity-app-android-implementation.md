# Antigravity App Android 首阶段实施计划

- 日期：2026-11-15；最后更新：2026-11-21。
- 依据：`docs/superpowers/specs/2026-11-15-antigravity-app-android-design.md`，用户已批准书面规格并要求继续制定实施计划。
- 提交策略：用户现已提供并确认当前仓库 Git 作者身份 `xB70sR17 <gbtzay@163.com>`，并授权开始实现；未明确要求提交或上传，暂不执行 commit、push 或创建远程仓库。
- 当前交付（计划形成时的状态）：任务 1 已完成本机构建环境恢复；任务 3 已完成候选归档的静态检查记录；任务 4 已建立可构建的最小 Android 宿主和状态机；任务 5 已完成 PRoot、匹配加载器、talloc 和 android-shmem 的 NDK 交叉编译及静态 ELF 清单，并提供显式的 APK assets 打包开关；任务 6 已完成 Debian ARM64 rootfs 的锁定包闭包、索引摘要校验、构建器、来宾探测脚本、布局测试和一次静态审计构建；任务 7 已完成应用私有目录布局、native/rootfs 清单读取、APK 资源解包、摘要校验、安装日志和版本切换事务的纯 Java 核心及单元测试；任务 8 已完成参数数组访客启动器、会话控制器、服务协调器、Android 前台服务/Binder 骨架和界面安装/启停接入及单元测试；任务 9 已完成 native/rootfs 组合安装事务、失败回滚、guest 脚本安装、`.gz` APK 资产字节保持和真实一加 8T 安装验证。该行保留为历史计划快照，当前实施状态见下方交接修正。
- 交接修正（2026-11-21）：上条“当前剩余”是计划形成时的历史快照。实际代码已补齐 PRoot 启动规格、来宾探测/会话、内嵌 X11 和 57 包 X11 rootfs，并已有一加 8T 的 PRoot + X11 `xterm` 记录；当前实施状态以 `docs/progress-summary-2026-11-21.md` 和 `docs/handoff-2026-11-21.md` 为准。
- 目标设备：一加 8T，Android 13，12 GB／256 GB，未 Root。

## 1. 目标与边界

实现原生 Android 宿主，在应用私有目录运行 PRoot + Debian ARM64，通过内嵌 Termux:X11 显示官方 Antigravity App。真实模型请求仍由在线服务完成。

首阶段验收必须贯通官方客户端启动、用户登录、真实回复、项目文件读写、命令审批、命令执行和重新打开后的持久化。不得以模拟页面或固定回复替代真实链路。

不加入完整 IDE、原生聊天重写、手机自动操控、远程连接、Root、Shizuku、所有文件访问、音视频及应用商店发布。

本计划中的源码路径和工具命令是实施接口；实现已开始，实际完成范围以源码、测试和构建记录为准，不能将计划文字当作执行成功证据。

## 2. 当前环境证据与准备条件

2026-11-15 的只读核查结果：

- 工作区为 `G:/antigravity mobile`，本地 Git 仓库已初始化，没有完成任何提交。
- `java -version` 成功：Temurin OpenJDK `21.0.13+9-LTS`。
- `gradle --version` 返回命令不存在，`where.exe gradle` 未找到全局 Gradle。后续使用项目 Gradle Wrapper，不要求全局安装。
- `adb devices -l` 返回命令不存在，`where.exe adb.exe` 未找到 PATH 中的 ADB。不能据此断言磁盘上没有 SDK，也不能断言手机未连接。
- `ANDROID_HOME` 和 `ANDROID_SDK_ROOT` 当前为空。
- `where.exe wsl.exe` 找到 `C:/Windows/System32/wsl.exe`；原生 PowerShell 调用 `--status` 返回 `-444`，`--list --verbose` 返回 `-1`，无有效发行版列表。WSL 是否能用于构建尚未证实。
- 尚未下载官方 Antigravity 安装包、Android SDK／NDK 或运行镜像，也未执行真机测试。

任务 1 必须先解决 Linux 构建可用性；需要管理员操作、启用 Windows 功能、重启或安装大型工具链时先说明影响并取得所需授权，不自动修改系统。

## 3. 工程选择和依赖来源

### 3.1 最小工程

- Android 主代码采用 Java 17 语言级别，构建使用 JDK 21；沿用已核查的 X11 Java 接口，避免为简单启动器引入另一套 UI 框架。
- 原生启动组件使用 NDK C／C++；来宾启动用 Shell；构建清单、归档处理和主机验证用 Python 3。
- 应用标识使用独立的 `io.github.antigravitymobile`，展示名称明确非官方，不能覆盖已有的官方或参考项目应用。
- 当前宿主 `minSdk = 30`、`targetSdk = 37`，ABI 为 `arm64-v8a`；唯一验收设备仍是 Android 13 的一加 8T。API 30 是原生 PRoot 交叉编译的下限，不构成其他设备已兼容的承诺。
- 参考构建候选：AGP `9.3.1`、Gradle `9.7.1`、NDK `29.0.14206865`、CMake `3.22.1`、compile／target SDK `37`。这些来自参考仓库，不是本机已安装工具。任务 1 需核实官方可获取性和兼容性，再将可用组合写入锁定文件；不使用浮动 latest，不以降低 target SDK 绕过限制。

### 3.2 参考源码和复用边界

固定参考版本：

- `JinShichang/codex-desktop-android@0f33100cce568926ddf9f887bb4ac8890a35e43f`。
- `ccch1mneyyy/dsh-Go@2e34b4c8c684e9ec549e518a0b9ec146c6e3b5c0`。

已经核查的 Codex 参考入口：

- `android/settings.gradle`、`android/build.gradle`、`android/app/build.gradle`。
- `android/app/src/main/AndroidManifest.xml`。
- `android/app/src/main/java/com/ai/codex/CodexActivity.java`。
- `android/app/src/main/java/com/termux/x11/` 宿主运行服务目录。
- `vendor/termux-x11/lorie/build.gradle` 及其 Manifest。
- `tools/install/native/README.md`、`tools/gpu/build-x11.sh`。
- `runtime/guest/codex-session.sh`。

X11 快照已有宿主适配，可作为候选复用基础；其依赖 `:shell-loader:stub`，必须按实际构建图引入，不能只复制一个 Java 类。其 Manifest 还包含 `WRITE_SECURE_SETTINGS` 等本项目不需要的内容，最终合并 Manifest 必须审查。

PRoot 来源在参考配方中锁定为 `termux/proot@7266fb3e8516535682f5a9c8f3a7e70f6506eddb`，android-shmem 为 `7f0bd7e25dbdd146265aff7c6a890029e374622d`，talloc 为 `2.4.3`。复用前逐项审查补丁，而不是机械复制参考项目全部兼容开关。

dsh-Go 本阶段仅参考安装生命周期和数据保留设计，不导入其 AGPL 手机控制或 Flutter UI；若后来需要复制代码，另行核对许可证相容性。

不复用 Codex app-server、原生执行器、Shizuku transport、工作区 ASAR 补丁、账号桥及设备专用 GPU 配置。

## 4. 依赖顺序与检查方式

主路径：任务 1 → 任务 2、3 → 任务 4 至 8 → 关卡 A → 任务 9、10 → 关卡 B → 任务 11 至 13 → 关卡 C → 任务 14。

任务 2 与任务 3 可并行；原生构建与宿主纯状态逻辑可以在接口明确后并行。安装格式、会话状态和桥接协议必须先收敛，再分别实现消费者，不能由不同模块独立发明字段。

每项先设计可自动化的测试与失败用例，随实现保留；每个关卡及最终收尾集中执行相应完整检查，不在每次小编辑后反复全量构建。文档更改仅做文档检查。

没有真机时可继续完成不依赖真机的源码和构建任务，但关卡 A／B／C 只能保持未验证，不能用主机测试替代。被关卡阻断的兼容性工作不得凭假设继续定案。

## 5. 逐项实施任务

### 任务 1：恢复构建能力并记录工具链

目标文件：

- 新建 `tools/check_host.py`。
- 新建 `config/toolchain.lock.json`。
- 新建 `docs/build.md`。
- 新建 `.gitignore`，排除 SDK、下载包、产物、密钥和设备私有证据。

步骤：

1. 复核 WSL 故障与可用 Linux 方案；仅在获得所需系统权限后修复或安装，不自动重启 Windows。
2. 选择 Linux 文件系统中的构建目录；Windows 工作区是源码入口，不把 NDK 构建树放在 `G:/` 映射目录。
3. 明确 Android SDK／NDK、Linux JDK、CMake、Python 3 和构建依赖的来源及路径。Windows JDK 可用不代表 Linux JDK 已就绪。
4. 定位已有 SDK 或按明确路径安装必要组件；获取可调用的 ADB。由用户在手机上确认 USB 调试授权，始终显式选择设备。
5. 锁定工具版本和官方分发摘要。主机检查输出区分缺失、不可执行、版本不符和设备未授权，不扫描或读取用户账号配置。

验收命令接口：`python tools/check_host.py --report out/host-check.json`。Linux 原生构建就绪与 Windows ADB 就绪分别报告，缺一不可伪报通过。

### 任务 2：锁定上游源码与许可

目标文件：

- 新建 `config/sources.lock.json`。
- 新建 `tools/fetch_sources.py`。
- 新建 `THIRD_PARTY_NOTICES.md`、`LICENSE`。
- 新建 `third_party/notices/` 中各组件的实际许可文件。

步骤：

1. 从固定提交获取参考源码和实际复用组件；保存仓库、提交、文件摘要、许可证和已存在补丁的来源。
2. 分析 X11 Java／JNI／stub 的真实依赖关系，保留必要模块及署名；移除 Codex 专用功能必须在源代码层断开依赖，不能仅隐藏界面。
3. 独立检查 PRoot 共享内存、终止信号和加载器补丁的必要性，避免把命名空间兼容伪装当作安全能力。
4. 将宿主按 GPL 兼容方式许可；分别保留依赖义务。任何二进制分发同时准备对应源码与构建材料。

失败条件：来源不匹配、许可证缺失或依赖无法解释时停止组件引入。不得从不明 APK 提取原生库作为正式输入。

### 任务 3：审查官方 Linux ARM64 客户端

目标文件：

- 新建 `tools/client/inspect_client.py`。
- 新建 `config/client-candidate.json`。
- 新建 `tests/host/test_client_inspection.py`。
- 新建 `docs/client-compatibility.md`。

步骤：

1. 从已核查的官方来源取得 Antigravity App 候选 `2.32.1`，保存在忽略的 `downloads/`，不加入公开源码或基础 rootfs。
2. 在执行前检查归档安全、ELF 架构、解释器、动态依赖、入口和必要子进程；记录实际摘要，不填写占位哈希。
3. 找出实际浏览器打开入口、回调机制、凭据存储、客户端数据位置及终端权限配置方式；未知项明确列为真机验证条件。
4. 将获取和静态检查状态与真机兼容状态分开保存。若存在必须的非 ARM64 组件或无法满足的内核要求，先报告阻断原因。

测试覆盖错误架构、缺失入口、损坏归档与路径越界。静态报告成功仍不代表登录或 Agent 可以运行。

### 任务 4：建立最小 Android 工程和模块接口

目标文件：

- 新建 `android/settings.gradle`、`android/build.gradle`、`android/gradle.properties`。
- 新建 `android/gradlew`、`android/gradlew.bat`、`android/gradle/wrapper/gradle-wrapper.properties` 及官方生成的 wrapper JAR。
- 新建 `android/app/build.gradle`、`android/app/src/main/AndroidManifest.xml`。
- 新建 `android/app/src/main/java/io/github/antigravitymobile/MainActivity.java`。
- 新建 `android/app/src/main/res/` 下实际所需界面、文案及非官方图标资源。
- 将审核后的 X11 源码纳入 `third_party/termux-x11/`，按其真实模块关系接入。

步骤：

1. 将任务 1 的版本落入 Wrapper 和构建配置，启用依赖锁定与验证。
2. 界面只提供安装／启动／停止／显示／诊断操作，不创建模拟对话功能。
3. App 初始权限限定为网络、必要的前台服务、通知；若运行中确实需要 WakeLock，定义其持有和释放边界，不全程无条件持有。
4. 审查合并后的权限、组件导出、备份策略及 X11 默认服务，移除 `WRITE_SECURE_SETTINGS`、无障碍、ADB、Shizuku 等不需要的权限或入口。
5. 确保应用标识、X11 host ID、Java 与 JNI 协议一致，不依赖硬编码的参考项目包名。

### 任务 5：构建并验证 Android 原生组件

目标文件：

- 新建 `tools/native/build_runtime.sh`、`tools/native/build_x11.sh`。
- 新建 `tools/native/verify_elf.py`、`tools/native/collect_manifest.py`。
- 新建 `native/patches/` 中实际采用的补丁及来源说明。
- 新建 `tests/host/test_elf_validation.py`。

步骤：

1. 按审核过的源码和工具链构建 PRoot、配套加载器、talloc、android-shmem 和 X11 JNI 库。
2. 保留真实编译／链接探测，禁止通过伪造成功值绕过依赖检查。
3. 校验 ARM64 Android ABI、解释器、SONAME、依赖库、入口和内存段权限；区分 Android Bionic 与 Debian GNU ELF。
4. 记录 PRoot 与加载器配套关系、talloc SONAME 别名和共享内存目录要求；编译时路径与宿主启动协议共用清单，不复制 `/codex/runtime` 等旧路径。
5. 产物写入 `out/native/`；`collect_manifest.py` 接受 `--runtime out/native/runtime --x11 out/native/x11 --output out/native/manifest.json`，核实两组实际文件与来源后聚合清单，供 APK 打包验证使用。APK 缺少必需库时应构建失败，不产出外观完整但无法执行的安装包。

命令接口：`bash tools/native/build_runtime.sh --lock config/toolchain.lock.json --output out/native/runtime` 和 `bash tools/native/build_x11.sh --lock config/toolchain.lock.json --output out/native/x11`。

### 任务 6：构建无账号的 Linux 基础环境

目标文件：

- 新建 `tools/runtime/build_rootfs.sh`。
- 新建 `config/rootfs.lock.json`。
- 新建 `runtime/guest/start-session.sh`、`runtime/guest/probe-runtime.sh`。
- 新建 `tests/host/test_rootfs_layout.py`。

步骤：

1. 选定签名可验证的 Debian ARM64 软件包快照并锁定版本；依任务 3 的依赖报告加入必要桌面库、D-Bus、轻量窗口管理、字体及测试工具。
2. 如果 x86_64 构建主机需要 QEMU 来生成 ARM64 rootfs，明确这只用于构建阶段，不加入手机运行路径，也不构成手机上的 x86 模拟方案。
3. 分离基础系统、客户端版本、用户 HOME 和项目目录。启动参数根据宿主提供的实际目录生成，不引用维护者绝对路径。
4. 软件渲染作为初始显示基线；先不打包一加 13 专用 Mesa／Turnip 驱动。
5. 输出基础归档、完整清单、大小及摘要；不得包含官方安装包、用户凭据或个人项目。

命令接口：`bash tools/runtime/build_rootfs.sh --lock config/rootfs.lock.json --output out/runtime`。基础系统升级不在本阶段自动化处理范围内。

### 任务 7：实现安装事务和持久数据布局

目标文件：

- 新建 `android/app/src/main/java/io/github/antigravitymobile/install/ArtifactManifest.java`。
- 新建 `android/app/src/main/java/io/github/antigravitymobile/install/RuntimeInstaller.java`。
- 新建 `android/app/src/main/java/io/github/antigravitymobile/install/InstallJournal.java`。
- 新建 `android/app/src/main/java/io/github/antigravitymobile/storage/AppLayout.java`。
- 新建上述逻辑对应的 `android/app/src/test/java/io/github/antigravitymobile/` 测试。

步骤：

1. 明确安装格式版本、来源信任、大小、摘要、空间预算及所需 ABI；Android 解析器和构建工具使用同一协议样本测试。
2. 安装到应用私有暂存目录，保留 Linux 权限及合法链接，同时阻止归档成员或链接越出目标根目录。
3. 在所有校验通过后才切换可用版本；事务日志支持识别中断阶段，不自动清空旧环境。
4. HOME／项目目录不随客户端升级替换。运行中的会话阻止更新，提示用户先结束任务。
5. 旧二进制可保留，但用户数据迁移后不能未经验证自动降级。卸载清数据风险在界面明确说明。

测试覆盖正常安装、摘要不符、磁盘不足、路径穿越、中途崩溃、重复恢复、安装与启动竞争、用户文件不被覆盖。

### 任务 8：统一生命周期与 X11 输入输出

目标文件：

- 新建 `android/app/src/main/java/io/github/antigravitymobile/runtime/RuntimeService.java`。
- 新建 `android/app/src/main/java/io/github/antigravitymobile/runtime/RuntimeController.java`。
- 新建 `android/app/src/main/java/io/github/antigravitymobile/runtime/RuntimeState.java`。
- 新建 `android/app/src/main/java/io/github/antigravitymobile/runtime/GuestLauncher.java`。
- 新建 `android/app/src/main/java/io/github/antigravitymobile/display/DesktopActivity.java`。
- 新建 `android/app/src/main/java/io/github/antigravitymobile/display/ImeCoordinator.java`。
- 新建 `android/app/src/main/java/io/github/antigravitymobile/display/ClipboardBridge.java`。
- 新建 `android/app/src/test/java/io/github/antigravitymobile/runtime/RuntimeControllerTest.java`。
- 新建 `android/app/src/androidTest/java/io/github/antigravitymobile/RuntimeSmokeTest.java`。

步骤：

1. 前台服务作为唯一会话管理者；UI 通过绑定服务读取状态，区分安装状态、运行状态和显示附着状态。
2. 启动过程依次确认 X11、来宾与窗口就绪；以当前会话身份关联回调。重复点击、旋转及旧进程事件不能产生重复启动或污染新会话。
3. 使用参数数组和受控环境启动 PRoot，确认 Android 13 应用 UID 下的 ELF 执行限制，不依赖 Shell 命令字符串拼接。
4. 实现显式停止及子进程回收；等待真实退出再报告停止。只关闭 DesktopActivity 不停止服务；异常退出不重跑任务。
5. 通过通用输入通道验证中文组合输入、删除、滚动、缩放、软键盘布局和剪贴板。若必须引入 CDP 或版本相关 DOM 注入，先提交必要性和边界，不默默实施。

关卡 A：执行 Shell／文件权限／链接／共享内存探测，真实显示 X11 测试窗口，完成触摸、中文输入、旋转、停止和重启。记录在 `docs/validation/oneplus8t-runtime.md`。没有真机证据不能进入“运行环境已验证”状态。

### 任务 9：接入官方客户端并验证图形路径

目标文件：

- 新建 `android/app/src/main/java/io/github/antigravitymobile/client/ClientDescriptor.java`。
- 新建 `android/app/src/main/java/io/github/antigravitymobile/client/ClientInstaller.java`。
- 新建 `runtime/guest/start-antigravity.sh`。
- 更新 `docs/client-compatibility.md`。

步骤：

1. 按任务 3 的实际客户端布局安装到独立版本目录，绑定持久 HOME／项目路径。
2. 从真实入口启动，保留可诊断的退出码，不以“进程已创建”当作“客户端可用”。
3. 先验证软件渲染，再通过真实 GPU 能力与驱动证据评估 Adreno 650 硬件加速；记录实际选用路径，不按设备名称选择驱动。
4. 若必须降低 Chromium 沙箱保护，记录失败证据、所需参数、作用范围与残余风险，取得单独授权后才应用；未授权时保持阻塞。
5. 不复制 Codex 专用 ASAR 适配、不伪造 namespace 支持、不默认开启调试端口。

### 任务 10：完成浏览器交接与官方登录

目标文件：

- 新建 `android/app/src/main/java/io/github/antigravitymobile/bridge/BrowserBridge.java`。
- 新建 `runtime/guest/open-browser.sh`。
- 新建 `android/app/src/test/java/io/github/antigravitymobile/bridge/BrowserBridgeTest.java`。
- 仅当实际登录流程需要时，新建 `android/app/src/main/java/io/github/antigravitymobile/bridge/AuthCallbackActivity.java` 并更新 Manifest。

步骤：

1. 依真实流程让官方客户端的浏览器打开请求交给 Android 浏览器；本机桥只接受明确的浏览器交接操作，不暴露任意命令执行接口。
2. 若官方使用 loopback 回调，验证 Android 浏览器能抵达对应本机监听；若使用自定义 URI，精确声明已确认的入口并将回调交还原客户端。
3. 不重新发明账号系统，不篡改原 OAuth 参数；保留客户端原有 state／PKCE 等校验。会话取消、超时或切换后拒绝旧交接事件。
4. 检查密钥环兼容；需要辅助存储时单独设计最小边界，不通过明文口令参数或日志传输凭据。
5. 登录、二次验证和条款确认由用户本人完成。

关卡 B：真实启动原 App，登录成功，在手机私有项目中获得在线模型回复；记录 `docs/validation/oneplus8t-client.md`，遮盖账号信息。只看到登录页面不算通过。

### 任务 11：完成项目导入导出和移动使用闭环

目标文件：

- 新建 `android/app/src/main/java/io/github/antigravitymobile/storage/ProjectTransfer.java`。
- 新建 `android/app/src/test/java/io/github/antigravitymobile/storage/ProjectTransferTest.java`。
- 更新 `android/app/src/main/java/io/github/antigravitymobile/MainActivity.java`。
- 新建 `docs/user-guide.md`。

步骤：

1. 通过 Storage Access Framework 选择文件或项目归档并复制到私有工作区，明确这是导入副本，不是实时同步。
2. 导出由用户选择目的位置；不得将整个 HOME 或凭据目录隐式打包为“项目”。
3. 处理取消、覆盖同名文件确认、空间不足、损坏输入和非法链接；对有效 Linux 项目保留已承诺的权限语义。
4. 文档说明私有目录卸载即删除，以及项目导出不等于完整环境备份。

### 任务 12：验证真实 Agent 文件和命令执行

目标文件：

- 新建 `tests/fixtures/agent-smoke/` 下一个无秘密、无外部副作用的小型项目。
- 新建 `tools/device/verify_agent_result.py`。
- 新建 `docs/validation/oneplus8t-agent.md`。

步骤：

1. 按官方界面设置 Request Review，核对具体账号可用的权限模式，不直接修改未知配置字段。
2. 让 Agent 读取样例、创建和修改文件，并请求运行项目内的小测试；由用户看到并完成命令审批。
3. 检查实际文件变化、测试输出及退出码，不能只信任聊天中的“完成”。
4. 再验证拒绝审批时命令不执行，重新打开后项目与已保存会话可读。
5. 若官方必需的执行子进程与 Android 不兼容，报告调用链与系统错误，提出新的适配方案等待确认；不把 Codex 执行器接上冒充 Antigravity 执行。

### 任务 13：验证中断、数据完整性和诊断隐私

目标文件：

- 新建 `android/app/src/main/java/io/github/antigravitymobile/diagnostics/DiagnosticExporter.java`。
- 新建 `android/app/src/test/java/io/github/antigravitymobile/diagnostics/DiagnosticExporterTest.java`。
- 新建 `android/app/src/androidTest/java/io/github/antigravitymobile/RuntimeLifecycleTest.java`。
- 新建 `docs/validation/oneplus8t-failure-cases.md`。

步骤：

1. 测试通知权限拒绝、断网、后台切换、系统回收、用户停止、安装中断和更新被运行会话阻止。
2. 验证没有自动重发提示词、重复审批或重跑命令；客户端自有重试与宿主行为分别记录。
3. 使用无真实用户数据的专用测试环境完成故障注入，严禁通过卸载用户正在用的应用来获得干净环境。
4. 诊断按结构化字段白名单导出版本、退出码及阶段信息；默认不导出原客户端完整日志、环境变量、聊天、认证 URL 查询参数和凭据。
5. 新版本试运行改变了数据格式时，不自动将旧程序指向新数据；保留现场并说明恢复边界。

关卡 C：任务 12 和 13 的设备证据完整，关键项全部通过；失败与未执行分别记录，不能笼统写“测试通过”。

### 任务 14：打包、完整检查和交付

目标文件：

- 新建 `tools/package/verify_apk.py`。
- 更新 `docs/build.md`、`docs/user-guide.md`、`THIRD_PARTY_NOTICES.md`。
- 新建 `README.md`、`docs/release-checklist.md`。

步骤：

1. 从干净输入重建宿主与基础镜像，验证 APK 的 ABI、必需原生库、摘要清单、组件导出、权限和签名。
2. 私人账号、官方客户端安装包、签名材料及无关调试载荷不得混入公开源码或基础镜像。
3. 同时构建测试 APK，确认 `androidx.test.runner.AndroidJUnitRunner` 与测试依赖已配置。校验通过后将主 APK 和 instrumentation APK 分别导出至 `out/app-debug.apk`、`out/app-debug-androidTest.apk`，连同摘要传回 Windows 工作区并再次比对。验证首次安装而非只验证覆盖更新；保留原签名用于更新，签名冲突不能自动卸载旧应用解决。
4. 在同一版本组合上完成关卡 A／B／C 的最终回归，记录版本、渲染路径、启动耗时、峰值内存及已知限制。
5. 交付测试 APK、基础环境准备工具、官方客户端获取说明、完整构建步骤和证据摘要。不执行 Git 提交或上传。

## 6. 统一验证入口

以下命令在对应工具和文件实现后才运行，目前不是已执行记录。

主机测试：

- `python -m unittest discover -s tests/host -v`。
- `python -m compileall -q tools tests`。
- `python tools/check_host.py --report out/host-check.json`。

Linux 构建工作区中的 Android 检查：

- `(cd android && ./gradlew --no-daemon :app:testDebugUnitTest :app:lintDebug :app:assembleDebug :app:assembleDebugAndroidTest)`。
- `python tools/package/verify_apk.py --apk android/app/build/outputs/apk/debug/app-debug.apk --native-manifest out/native/manifest.json`，其中原生构建聚合步骤负责生成 `out/native/manifest.json`，不手填摘要。

Windows 侧设备步骤：

- `adb devices -l`，只有已授权且用户选定的设备才能用于安装。
- `adb -s "$ANDROID_SERIAL" install -r "out/app-debug.apk"`。
- `adb -s "$ANDROID_SERIAL" install -r "out/app-debug-androidTest.apk"`。
- `adb -s "$ANDROID_SERIAL" shell am instrument -w io.github.antigravitymobile.test/androidx.test.runner.AndroidJUnitRunner`；主机解析实际 instrumentation 结果，不能只依赖 ADB 进程退出码判断通过。若构建环境能直接连接设备，也可使用 `:app:connectedDebugAndroidTest`，但不假设 WSL 自动具备 USB 透传。

禁止把“没有设备所以跳过”计为通过。所有测试操作仅使用本项目包名与专用测试数据，不清理其他应用。

## 7. 执行时仍需的用户参与

- 构建环境需要系统功能启用、管理员操作或重启时，确认具体操作。
- 提供并授权一加 8T 的 ADB 连接。
- 官方账号登录、二次验证和模型任务必要的用户审批。
- 如必须降低 Chromium 沙箱、修改闭源客户端或引入原设计之外的桥接能力，单独审阅并授权。

这不表示每次普通源码编辑都需重新审批。已批准规格内的实现按计划推进，只有真实权限边界或范围变化才暂停确认。

## 8. 计划完成与实现完成的区分

本计划形成后，设计阶段清单可以完成；实施任务不得随之标为完成。开始实现时，以任务 1—14 建立新的执行清单，按实际证据逐项更新。

若构建环境或设备条件暂不可用，应交付已完成的可检查内容并精确说明阻塞点，而非声称移植完成。首阶段最终成功必须以同一版本的原 App 在用户的一加 8T 上贯通核心链路为准。
