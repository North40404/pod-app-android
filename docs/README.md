# pod-app-android 文档

本目录是 Android 客户端 1.0.0 的对外说明。README 只做入口和速览，细节在这里；源码与测试命令以当前仓库为准。

## 文档索引

| 文档 | 内容 |
|---|---|
| [架构](architecture.md) | 分层与目录、core/FFI 关系、数据归属、并发与生命周期、导航 |
| [功能](features.md) | 1.0 已实现功能、范围边界与已知限制 |
| [构建与 FFI](build-and-ffi.md) | 工具链、Gradle 命令、`rust/core/` 快照、绑定与原生库 |
| [签名与发布](release-signing.md) | 签名环境变量、release 变体、发布检查单 |
| [测试](testing.md) | 自动测试命令、覆盖范围、真机/验收说明 |
| [安全](security.md) | 设备身份与密钥、本地数据、权限、网络与附件边界 |

## 一分钟了解

- 客户端：Kotlin + Jetpack Compose，单 Activity、五 Tab（会话/联系人/动态/网盘/设置），聊天为覆盖层。
- 内核：Rust `pod-core` 的源码快照位于 `rust/core/`；UniFFI 在进程内桥接，Kotlin 生成绑定在 `app/src/main/java/com/pod/core/`。
- 协议：协议 v4；FFI interface 9；应用版本 1.0.0（versionCode 1）。
- 构建：Gradle wrapper 9.5.0、AGP 9.3.1、Kotlin 2.4.20；JDK 21；compileSdk/targetSdk 36、minSdk 26。
- 验证：`gradlew.bat :app:compileDebugKotlin :app:testDebugUnitTest --offline --console=plain`。详细命令见[测试](testing.md)。

## 仓库关系

`pod-app-win` 是 Windows 桌面端，`pod-app-android` 是 Android 移动端，`pod-server-go` 是 Go 服务端。`pod-core` 不单独发布仓库：它以源码快照放在两个客户端仓库中（本仓库是 `rust/core/`）。客户端使用同一份 core 快照语义与服务端协议 v4 通信。

## 相关文件

- 根目录：[README.md](../README.md)；许可证文本 `LICENSE`、第三方声明 `THIRD_PARTY_NOTICES.md`
- core 快照：`rust/core/`
- 构建脚本：`rust/`、Gradle wrapper 与 `app/build.gradle.kts`
