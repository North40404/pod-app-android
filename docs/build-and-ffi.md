# 构建与 FFI

## 前置环境

| 组件 | 版本/要求 |
|---|---|
| JDK | 21（Gradle 工具链；bytecode target 17） |
| Android SDK | platform 36、build-tools 36.0.0；`ANDROID_HOME`/`ANDROID_SDK_ROOT` 指向 SDK |
| Gradle | 9.5.0，由仓库 wrapper 固定 |
| AGP / Kotlin | 9.3.1 / 2.4.20（`org.jetbrains.kotlin.android` + Compose compiler plugin） |
| Compose | BOM 2026.06.01，material3 1.5.0-alpha08 |
| SDK | compileSdk/targetSdk 36，minSdk 26 |
| Rust（仅在重建 core 时） | stable 工具链；`aarch64-linux-android`、`x86_64-linux-android` 目标；`cargo-ndk`；`ANDROID_NDK_HOME` |

`gradle/libs.versions.toml` 是依赖版本的单一来源（无动态版本）。`gradle.properties` 通过 `android.builtInKotlin=false` 和 `android.newDsl=false` 固定使用 Kotlin Gradle Plugin 2.4.x；升级 compileSdk/Compose 前先核对这套版本的兼容性。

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

- `testDebugUnitTest` 的结果 XML 在 `app/build/test-results/testDebugUnitTest/`。
- 依赖解析已声明镜像与官方源；离线环境可设置 `GRADLE_USER_HOME` 指向预热缓存目录。不要把本机路径写入仓库。
- `-PpodCoreBackend=fake` 只在 debug/预览/离线 UI 开发时选择内存 Fake；debug 默认 real，release 强制 real（`build.gradle.kts` 中覆盖）。
- 1.0 release 构建启用 R8 与资源压缩，`abiFilters` 仅保留 `arm64-v8a`；debug 可按工具链生成多 ABI 调试库。

## core 快照在 `rust/core/`

发布快照中，Rust 内核源码位于 `rust/core/`，与 Android 客户端同批交付；它不是独立发布的仓库，也不需要单独下载。仓库根的 `CORE_REV`（若有）记录对应 core 版本/提交标识。`rust/` 同时包含生成绑定所需的小工具与 PowerShell 帮助脚本。

- **Gradle 不会编译 Rust**：构建前需要 `app/src/main/jniLibs/<abi>/libpod_core.so` 与生成的 `app/src/main/java/com/pod/core/pod_core.kt`（源码包的 `.gitignore` 将两者视为构建产物）。
- 如只需构建/测试 Android 源码派生逻辑，使用已有 FFI 产物即可；如修改了 `rust/core` 或 FFI 契约，就必须重建 `.so` 与 Kotlin 绑定。
- core 使用 UniFFI 0.33.0；生成器与运行期版本必须一致。`Cargo.toml`、`Cargo.lock` 与 `uniffi.toml` 随 core 快照提供。

## 重建 FFI（需要 Rust/NDK）

1. 准备 Rust 目标：`rustup target add aarch64-linux-android x86_64-linux-android`，并安装 `cargo-ndk`（锁定版本）。设置 `ANDROID_NDK_HOME`。
2. 在仓库内 `rust/` 的发布快照脚本中，按说明运行构建（默认 release、支持 `-Abis arm64-v8a` 等参数）；等价流程是：
   - `cargo ndk -t <abi> -o app/src/main/jniLibs build --manifest-path rust/core/Cargo.toml --features ffi`（release 加 `--release`）；
   - 用 UniFFI 生成器从 `libpod_core.so` 生成 Kotlin 到 `app/src/main/java/`，配置使用 `rust/uniffi-global.toml`/core 的 `uniffi.toml`。
3. 确认 `app/src/main/jniLibs/<abi>/libpod_core.so` 与 `app/src/main/java/com/pod/core/pod_core.kt` 同批生成，再执行 Gradle 编译与单测。

**当前契约版本**：应用协议 **v4**，FFI interface **9**。`UniffiPodCoreClient` 是 `PodCoreClient` 接口的真实实现，内置全部 FFI DTO 映射、错误映射、事件泵、附件可取消下载与代次校验。FFI interface 版本常量、ABI 断言和生成绑定之间有 checksum 校验；升级 FFI 时需同步更新版本、重新生成绑定并让测试通过。

## 常见构建检查

- 找不到 `com.pod.core.FfiCore`：说明生成的 Kotlin 绑定未生成/未加入源集。
- `UnsatisfiedLinkError` 或 ABI 不匹配：检查 `app/src/main/jniLibs/<abi>/libpod_core.so` 与设备/模拟器 ABI，以及 JNA 的 Android AAR 依赖。
- 测试用了真实网络或 keystore：JVM 单测应注入 `FakePodCoreClient`/内存 KeyStore；真实 Keystore、SAF、通知功能需在 Android 设备验。
