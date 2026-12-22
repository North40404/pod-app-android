# 构建与 FFI

当前接口基线：应用协议 **v4**、FFI interface **19**、core 本地 SQLite **schema v5**；Android JVM 测试基线 **117 个测试套件 / 795 条测试 / 0 失败**。

## 前置环境

| 组件 | 版本/要求 |
|---|---|
| JDK | 21（Gradle 工具链；bytecode target 17） |
| Android SDK | platform 36、build-tools 36.0.0；`ANDROID_HOME`/`ANDROID_SDK_ROOT` 指向 SDK |
| Gradle | 9.5.0，由仓库 wrapper 固定 |
| AGP / Kotlin | 9.3.1 / 2.4.20（`org.jetbrains.kotlin.android` + Compose compiler plugin） |
| Compose | BOM 2026.06.01；material3 1.5.0-alpha08；markdown-renderer 1.6.3 |
| SDK | compileSdk/targetSdk 36，minSdk 26 |
| Rust（仅在重建 core 时） | stable 工具链；`aarch64-linux-android`、`x86_64-linux-android` 目标；`cargo-ndk`；`ANDROID_NDK_HOME` |
| UniFFI | 0.33.0（生成器与运行期严格同版本） |

`gradle/libs.versions.toml` 是依赖版本的单一来源（无动态版本）。`gradle.properties` 通过 `android.builtInKotlin=false` 与 `android.newDsl=false` 固定使用 Kotlin Gradle Plugin 2.4.x；升级 compileSdk/Compose 前先核对兼容性。

## Gradle 命令

Windows 使用 `gradlew.bat`，Linux/macOS 使用 `./gradlew`：

```powershell
# 离线编译 Kotlin + 跑全量 JVM 单测
.\gradlew.bat :app:compileDebugKotlin :app:testDebugUnitTest --offline --console=plain

# debug APK（applicationId 带 .dev 后缀，可与正式包并存）
.\gradlew.bat :app:assembleDebug

# release（未设置签名环境变量时为未签名包）
.\gradlew.bat :app:assembleRelease
```

- 测试 XML 在 `app/build/test-results/testDebugUnitTest/`，HTML 报告在 `app/build/reports/tests/testDebugUnitTest/`。
- 依赖解析已声明镜像与官方源；离线环境可设置自己的 `GRADLE_USER_HOME` 指向预热缓存。不要把本机路径或账号信息写进仓库。
- `-PpodCoreBackend=fake` 只在 debug/预览/离线 UI 开发时选择内存 Fake；debug 默认 real，release 强制 real。
- release 启用 R8 与资源压缩，`abiFilters` 只保留 `arm64-v8a`；debug 可按工具链生成多 ABI 调试库。

## core 快照与构建产物

Rust 内核源码快照位于 `rust/core/`，与 Android 客户端同批交付，不是独立发布的仓库。仓库根 `CORE_REV` 记录快照标识。

快照**不包含**生成绑定与原生库（`.gitignore` 排除）：

- `app/src/main/java/com/pod/core/pod_core.kt` — UniFFI 生成的 Kotlin 绑定（当前对应 FFI interface 19）；
- `app/src/main/jniLibs/<abi>/libpod_core.so` — Android 原生库（debug 可多 ABI，release 仅 arm64-v8a）。

Gradle **不编译 Rust**：只需 Android 源码派生逻辑时，准备好同批生成的上述产物即可；若改动了 `rust/core` 或 FFI 契约，必须重建 `.so` 与 Kotlin 绑定后再编译/测试。

## 重建 FFI（需要 Rust/NDK）

`rust/` 提供 `bootstrap-android.ps1`、`build-rust.ps1`、`check-android-env.ps1` 与绑定生成器 workspace；`rust/uniffi-global.toml` 把导出 crate 映射到 core 的 `uniffi.toml`。

> **快照目录差异**：这些辅助脚本/配置按原开发工作区的相邻目录布局编写（期望 core 位于相邻的 `pod-core/`）。本仓库把 core 放在 `rust/core/`；在独立快照里直接运行脚本重建前，请先把 `rust/build-rust.ps1` 的 `$podCore`（以及 `bootstrap-android.ps1` 的工作区根）与 `rust/uniffi-global.toml` 的 `[crate-roots]` 指向 `rust/core/` 与 `rust/core/uniffi.toml`。仅构建 Android 项目不需要运行这些脚本。

等价的重建步骤：

1. 安装 Rust 目标：`rustup target add aarch64-linux-android x86_64-linux-android`；安装 `cargo-ndk`；设置 `ANDROID_NDK_HOME`。
2. 交叉编译 core 到 `app/src/main/jniLibs`（默认 release；按需 `--release`/debug）：
   ```powershell
   cargo ndk -t arm64-v8a -t x86_64 -o app/src/main/jniLibs build --manifest-path rust/core/Cargo.toml --features ffi --release
   ```
3. 用 `rust/` 的绑定生成器从 `libpod_core.so` 生成 Kotlin 到 `app/src/main/java/`，配置使用 `rust/uniffi-global.toml` / `rust/core/uniffi.toml`（crate name `pod_core`、包 `com.pod.core`）。
4. 确认 `.so` 与 `pod_core.kt` 同批生成与 ABI 一致，再执行 Gradle 编译与单测；需要重新生成时见 `rust/build-rust.ps1` 的参数说明（`-Configuration`、`-Abis`、`-SkipBuild`、`-SkipBindings`）。

当前 FFI interface 19 覆盖：生命周期与事件泵、认证/设备/资料、会话与消息、群聊一期、附件上传（选择/staging 后绑定）、附件下载调度与取消、服务器附件清理、同步维护调度（Backfill/warm-start）、通知 gate、会话偏好（置顶/免打扰）与偏好事件、历史引用只读上下文（`readMessageContext`）与 `replyToSeq`。`UniffiPodCoreClient` 是 `PodCoreClient` 的真实实现，负责 DTO/错误映射、事件泵、调度适配、epoch 与生命周期校验。

FFI 生成绑定与原生库必须同批；`FFI_INTERFACE_VERSION`、ABI 信息与生成绑定 checksum 在运行时/测试中校验。升级 FFI 时需同步 core、重新生成绑定、更新 Kotlin 映射与 Fake/测试，并跑通全量。

## 常见构建检查

- 找不到 `com.pod.core.FfiCore`：生成的 Kotlin 绑定未生成/未加入源集（`app/src/main/java/com/pod/core/`）。
- `UnsatisfiedLinkError` 或 ABI 不匹配：检查 `app/src/main/jniLibs/<abi>/libpod_core.so` 与设备 ABI，以及 JNA 的 Android AAR 依赖。
- `pod_core.kt` 函数签名/事件分支不匹配：生成绑定与当前 core/FFI interface 不同批；重新生成并适配 bridge。
- 测试使用真实网络或 Keystore：JVM 单测应注入 `FakePodCoreClient`/内存 KeyStore；真实 Keystore、SAF、通知、图片解码与剪贴板需在 Android 设备验证。
- 仅改文档/测试时不要运行会写 release 产物的任务；发布打包见[签名与发布](release-signing.md)。
