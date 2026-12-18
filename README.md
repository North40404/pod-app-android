# pod-app-android

Pod App 的 **Android 客户端**（1.0.0）：Kotlin + Jetpack Compose 界面，业务内核为 Rust `pod-core`，经 UniFFI 在进程内调用。

## 仓库关系

| 仓库 | 定位 |
|---|---|
| `pod-app-win` | Windows 桌面客户端 |
| `pod-app-android`（本仓库） | Android 移动端客户端 |
| `pod-server-go` | Go 服务端 |

`pod-core` 不是独立发布的仓库，而是以源码快照随两个客户端发布：本仓库位于 `rust/core/`（桌面端在各自快照的对应位置）。两个客户端使用同一版本的 core、协议与数据模型；服务端使用协议 v4。

## 1.0 功能概览

- 账号与设备信任：密码登录、可选邀请码注册、恢复种子找回、自动登录、新设备入网等待/批准、设备列表、当前设备重命名、退出与清空本机数据。
- 会话与聊天：会话列表、分页历史、乐观发送与失败重试、已读与输入状态、SSE 同步、缺口补拉（Backfill）、隐藏会话、清空本机聊天记录。
- 联系人与动态：agent 联系人、私聊入口；仅本机的动态发布/编辑/删除。
- 附件：图片查看、文本阅读器、下载进度/取消、失败重试、保存到相册/下载目录、自定义 SAF 下载位置、打开与分享、附件缓存。
- 设置与本地通知：信任设备、服务器地址、通知开关、下载位置、缓存清理；Pod 系统本地会话用于查看并处理设备请求；通知仅依赖进程存活，不接 FCM。
- 富内容：Markdown/GFM 表格、代码高亮与 LaTeX 公式，使用 Compose 原生渲染，不启用 WebView。

1.0 的边界：网盘仅保留入口壳；附件以接收、查看和保存为主，不提供发送上传；群聊/好友不在 1.0 范围；单机单账号。

## 架构速览

```text
Jetpack Compose Screens
        ↓  StateFlow<UiState> / 一次性事件
ViewModels + manual DI (PodApplication / AppContainer)
        ↓  suspend commands + Flow<CoreEvent>
bridge (PodCoreClient / UniffiPodCoreClient)
        ↓  UniFFI (Kotlin + JNA)
pod-core (Rust) — SQLite / auth / sync / crypto / HTTP
```

普通会话与消息由 `pod-core` 的本地 SQLite 持有；Android 侧另用 `SharedPreferences` 保存界面偏好和 Pod 系统本地历史。`rust/core/` 是 core 源码快照；`app/src/main/jniLibs/` 与 `app/src/main/java/com/pod/core/` 是原生库/生成的 FFI 绑定产物。单 Activity、底部五个 Tab（会话/联系人/动态/网盘/设置），聊天是保活 Tab 之上的覆盖层。

## 快速构建

前置：JDK 21、Android SDK（platform 36、build-tools 36.0.0）、可用的 Gradle 依赖缓存。

```powershell
.\gradlew.bat :app:compileDebugKotlin :app:testDebugUnitTest --offline --console=plain
.\gradlew.bat :app:assembleDebug
.\gradlew.bat :app:assembleRelease
```

仓库锁定的版本：Gradle 9.5.0、AGP 9.3.1、Kotlin 2.4.20、Compose BOM 2026.06.01；`compileSdk/targetSdk = 36`，`minSdk = 26`，`applicationId = com.pod.app`（debug 后缀 `.dev`）。FFI interface 9，协议 v4。

正式 release 签名只从环境变量读取：`POD_RELEASE_STORE_FILE`、`POD_RELEASE_STORE_PASSWORD`、`POD_RELEASE_KEY_ALIAS`、`POD_RELEASE_KEY_PASSWORD`。仓库不含 keystore 或口令；未设置时产出未签名包。

## 文档

- [docs/README.md](docs/README.md) — 文档索引
- [docs/architecture.md](docs/architecture.md) — 架构、数据归属与线程模型
- [docs/features.md](docs/features.md) — 1.0 功能与范围边界
- [docs/build-and-ffi.md](docs/build-and-ffi.md) — 工具链、core 快照、FFI 构建
- [docs/release-signing.md](docs/release-signing.md) — 签名环境变量与发布检查
- [docs/testing.md](docs/testing.md) — 测试命令、覆盖与验收
- [docs/security.md](docs/security.md) — 密钥、本地数据与权限边界

许可证：根目录 `LICENSE`（MIT）；第三方组件见 `THIRD_PARTY_NOTICES.md`。
