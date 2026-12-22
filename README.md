# pod-app-android

Pod App 的 **Android 客户端**：Kotlin + Jetpack Compose，业务内核为 Rust `pod-core`，通过 UniFFI 在进程内调用。

当前快照（2026-12-23）：应用 1.0.0（versionCode 1） · 协议 v4 · FFI interface 19 · core 本地 schema v5 · 117 个测试套件 / 795 条 JVM 单元测试。

## 仓库关系

| 仓库 | 定位 |
|---|---|
| `pod-app-win` | Windows 桌面客户端 |
| `pod-app-android`（本仓库） | Android 移动端客户端 |
| `pod-server-go` | Go 服务端（协议 v4） |

`pod-core` 不单独发布仓库：它以源码快照 `rust/core/` 随客户端交付，Windows 与 Android 使用同一套协议与数据模型；服务端是网络状态的权威，客户端不重写同步、密钥与本地存储规则。

## 能力速览

- **账号与设备信任**：密码登录、邀请码注册、恢复种子找回、自动登录、新设备入网等待/批准、设备列表与重命名/吊销、退出登录与清空本机数据；个人资料（昵称、头像裁剪）。
- **会话与消息**：私聊与群聊一期（建群、群信息、改群名、邀请自己的 agent、移除 agent、群设置、群主解散）；乐观发送与失败重试、已读/typing、SSE 同步、缺口回填与历史窗口预热（warm-start）、隐藏会话、清空本机记录。
- **会话增强**：置顶/免打扰写入与 UI（列表图标、未读灰点、排序由 core 统一）；历史引用（长按→引用、摘要、原文只读窗口与回最新）；消息操作菜单（长按→「引用 / 复制文本」，写系统剪贴板并提示「已复制」；不做文本选区）；纯附件气泡不渲染空文本。
- **附件**：接收/查看/保存/分享、缓存；下载由 core 调度（可取消、进度、失败重试）；发送（SAF 选择器、上传进度/取消、失败重试与发送门），支持纯附件消息；服务器附件用量与清理。
- **通知**：通知资格/去重/节流由 core 通知规则决定，本地只投递；免打扰会取消当前通知并抑制后续，当前会话/应用可见时抑制，设备请求始终通知；仅进程存活时有效，不接 FCM、无前台服务。
- **其它**：agent 联系人、本地动态、Pod 系统设备请求、设置与下载位置、Markdown/GFM/代码/LaTeX 富内容（无 WebView）、网盘入口壳。
- **范围**：单机单账号；不含端到端加密；不做消息编辑/撤回或文本选区；完整网盘、后台推送等留待后续。详见 [docs/features.md](docs/features.md)。

## 架构速览

```text
Jetpack Compose Screens
        ↓ StateFlow<UiState> / one-shot events
ViewModels + AppContainer (manual DI)
        ↓ suspend commands + Flow<CoreEvent>
bridge (PodCoreClient / UniffiPodCoreClient / fakes)
        ↓ UniFFI (Kotlin + JNA)
pod-core (Rust) — SQLite schema v5 / auth / sync / SSE / crypto / HTTP / schedulers
```

普通会话、消息、偏好与同步窗口由 core 的本地 SQLite 持有；Android 侧保存 UiState 投影、界面偏好与附件缓存。`rust/core/` 是 core 源码快照，`app/src/main/java/com/pod/core/` 与 `app/src/main/jniLibs/` 是生成绑定/原生库（构建产物，不随仓库提交）。详见 [docs/architecture.md](docs/architecture.md)。

## 快速构建

前置：JDK 21、Android SDK（platform 36、build-tools 36.0.0）、可用的 Gradle 依赖缓存；重建 core 另需 Rust 工具链与 NDK。快照不包含生成的 FFI 绑定与 `.so`，请先按 [构建与 FFI](docs/build-and-ffi.md) 准备。

```powershell
.\gradlew.bat :app:compileDebugKotlin :app:testDebugUnitTest --offline --console=plain
.\gradlew.bat :app:assembleDebug
.\gradlew.bat :app:assembleRelease
```

Linux/macOS 将 `gradlew.bat` 换为 `./gradlew`。

版本锁定：Gradle 9.5.0、AGP 9.3.1、Kotlin 2.4.20、Compose BOM 2026.06.01；compileSdk/targetSdk 36、minSdk 26；applicationId `com.pod.app`（debug 后缀 `.dev`）。release 签名只从 `POD_RELEASE_STORE_FILE`、`POD_RELEASE_STORE_PASSWORD`、`POD_RELEASE_KEY_ALIAS`、`POD_RELEASE_KEY_PASSWORD` 环境变量读取，未设置时产出未签名包；详见 [签名与发布](docs/release-signing.md)。

## 文档

- [docs/README.md](docs/README.md) — 文档索引与一分钟速览
- [docs/architecture.md](docs/architecture.md) — 分层、数据归属、线程/事件与生命周期
- [docs/features.md](docs/features.md) — 当前功能、交互与范围边界
- [docs/build-and-ffi.md](docs/build-and-ffi.md) — 工具链、core 快照与 FFI 重建
- [docs/release-signing.md](docs/release-signing.md) — 签名环境变量、发布步骤与检查单
- [docs/testing.md](docs/testing.md) — 自动测试、覆盖范围、真机验收
- [docs/security.md](docs/security.md) — 密钥、本地数据、权限与信任边界

许可证：根目录 `LICENSE`（MIT）；第三方组件见 `THIRD_PARTY_NOTICES.md`。
