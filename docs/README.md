# pod-app-android 文档

本目录是 Android 客户端当前快照（2026-12-23）的对外说明。根目录 README 只做入口速览，细节在这里；源码与测试命令以当前仓库为准。

## 当前快照

- 应用版本 `1.0.0`（versionCode 1），包名 `com.pod.app`（debug 后缀 `.dev`）。
- 应用协议 **v4**；FFI interface **19**；core 本地 SQLite **schema v5**。
- Android JVM 测试基线：**117 个测试套件 / 795 条测试 / 0 失败**（以实际运行报告为准）。
- 生成绑定与原生库是构建产物，不随仓库提交；构建前需准备 `app/src/main/java/com/pod/core/pod_core.kt` 与 `app/src/main/jniLibs/<abi>/libpod_core.so`。

## 文档索引

| 文档 | 内容 |
|---|---|
| [架构](architecture.md) | 分层与目录、core/FFI 关系、数据归属、并发与生命周期、状态约定 |
| [功能](features.md) | 当前已实现功能、交互规则与范围边界 |
| [构建与 FFI](build-and-ffi.md) | 工具链、Gradle 命令、`rust/core/` 快照、绑定与原生库 |
| [签名与发布](release-signing.md) | 签名环境变量、release 变体、发布检查单 |
| [测试](testing.md) | 自动测试命令、覆盖范围、真机/验收说明 |
| [安全](security.md) | 设备身份与密钥、本地数据、权限、网络与附件边界 |

## 一分钟了解

- **客户端**：Kotlin + Jetpack Compose；单 Activity、底部五个 Tab（会话/联系人/动态/网盘/设置），聊天、群聊信息与资料页为覆盖层/子页。
- **内核**：Rust `pod-core` 快照位于 `rust/core/`；UniFFI 在进程内桥接，Kotlin 生成绑定在 `app/src/main/java/com/pod/core/`（构建产物）。
- **当前能力**：账号与设备信任、私聊与群聊一期、附件收发与下载调度、通知协调器与免打扰/置顶、历史引用与只读原文窗口、消息操作菜单（引用/复制文本，无文本选区）、纯附件气泡、同步回填与 warm-start、隐藏/清空本机会话、本地动态、Pod 系统、富内容与设置。
- **构建**：Gradle wrapper 9.5.0、AGP 9.3.1、Kotlin 2.4.20；JDK 21；compileSdk/targetSdk 36、minSdk 26。
- **验证**：`gradlew.bat :app:compileDebugKotlin :app:testDebugUnitTest --offline --console=plain`。详细命令见[测试](testing.md)。

## 仓库关系

`pod-app-win` 是 Windows 桌面端，`pod-app-android` 是 Android 移动端，`pod-server-go` 是 Go 服务端（协议 v4）。`pod-core` 不单独发布仓库：它以源码快照放在客户端仓库中（本仓库是 `rust/core/`），两端共享同一套协议与数据模型。

## 相关文件

- 根目录：[README.md](../README.md)；许可证文本 `LICENSE`、第三方声明 `THIRD_PARTY_NOTICES.md`
- core 快照：`rust/core/`；绑定生成工具：`rust/`
- 构建脚本：Gradle wrapper、`app/build.gradle.kts`、`gradle/libs.versions.toml`
