# 架构

## 分层

```text
Compose Screens / Components
        ↓ StateFlow<UiState> / 一次性事件
ViewModels + AppContainer（手工 DI）
        ↓ suspend 命令 + Flow<CoreEvent>
bridge：PodCoreClient / UniffiPodCoreClient / FfiMappers
        ↓ UniFFI（JNI + JNA）
pod-core（rust/core）：runtime::Core、SQLite、sync/SSE、crypto、HTTP
```

- UI 只读 ViewModel 的 `StateFlow<UiState>`、只发用户动作回调，不直接调 FFI，也不读写 SQLite 或 Keystore。
- `PodApplication` 持有进程级 `AppContainer`；`AppContainerFactory` 按构建参数选择真实 `UniffiPodCoreClient` 或开发/测试用的 `FakePodCoreClient`（release 固定 real）。
- `bridge` 负责 DTO 映射、错误映射、事件分发和线程切换，不实现业务规则；界面与 ViewModel 只依赖 `PodCoreClient` 接口。
- 业务内核在 `rust/core/`。协议为 v4，FFI interface 为 9。

## 目录

```text
app/src/main/kotlin/com/pod/app/
├─ MainActivity.kt / PodApplication.kt   单 Activity、进程容器
├─ navigation/                        主 Shell、五 Tab 保活、聊天覆盖层
├─ bridge/                            PodCoreClient、UniFFI 客户端、模型/错误映射
├─ feature/                           auth、conversations、contacts、moments、drive、settings、attachments、podsystem、notifications
├─ ui/                                theme、可访问语义、RichMarkdown、资源文案
├─ platform/                         AndroidKeyStore、偏好存储、附件导出、通知
app/src/main/java/com/pod/core/          UniFFI 生成的 Kotlin 绑定（pod_core.kt）
app/src/main/jniLibs/                    libpod_core.so（arm64-v8a / x86_64 调试构建）
rust/core/                              pod-core 源码快照（随本仓库发布）
rust/                                   Android 绑定生成/构建脚本
```

## 数据归属与持久化

- **普通会话与消息**：归 `pod-core` 的本地 SQLite 所有，位于应用私有 `filesDir/profile.db`（schema 由 core 迁移管理，含 conversations / cursors / messages / outbox / files / attachments / moments 等）。Android 侧拿到的 `ConversationSummary`、`Message` 都是快照投影，不是第二份数据库。
- **身份与设备密钥**：`filesDir/identity/` 保存由 Android Keystore 保护的密文身份材料；设备密钥/恢复种子不进入 UI。token 只保留在 core 内存。
- **附件缓存**：`filesDir/cache/attachments/<fileId>`，由 Android 的 `AttachmentViewModel` / `AttachmentCache` 管理；写入后按 64 MiB / 256 个文件的预算做最旧修改时间淘汰。`share/` 下是供系统分享/打开时带原始文件名的只读副本。
- **Android 偏好**：`SharedPreferences` 的 `pod_prefs`（通知/外观/下载位置/设备名缓存等）、`pod_core`（服务器与自动登录开关等宿主配置）和 `pod_system`（Pod 系统本地历史，按账号 key 隔离）。它们不是消息数据库。
- **Pod 系统**：是 Android 端按设备请求事件合成的本地只读普通会话，不是 core 会话表、也不写服务端聊天记录；历史在本机 `pod_system` 偏好里，session 只负责显示状态。
- 没有 Room、DataStore 或第二个 SQLite：持久化由 core 的 SQLite 与应用私有偏好/文件组成。

## 线程、事件与生命周期

- 每个进程一个 `PodCoreClient`。除带独立下载通道的附件外，FFI 命令由内部 `Mutex` 串行，运行在后台调度器；事件泵用 `pollEvents` 批量读取，再映射为 `CoreEvent` 供多个 ViewModel/控制器收集。
- 事件是离散事实，不可静默丢：`events` 共享流缓冲满时采用挂起背压；事件处理都在调用线程同步完成状态更新。`MessageAppended`、`MessageUpdated`、`ReadUpdated`、`ConversationChanged`、`DeviceRequest` 等事件驱动状态机，查询返回的快照用于补偿。
- 附件下载不占主命令锁：可取消的下载句柄通过独立 `downloadGate` 串行；轮询进度、取消、旧代次结果丢弃由 `UniffiPodCoreClient` 与 `AttachmentViewModel` 分层处理。取消后迟到的旧结果按 attempt 身份丢弃。
- 顶层五个 Tab 在进入主界面后保活组合；聊天是覆盖在 Tab 上的全屏层。聊天/附件两个 ViewModel 存在由 Activity 级宿主持有的会话 `ViewModelStore` 中：配置变更保留下载、阅读器与查看器状态，关闭会话、切会话或退出登录时显式清空。
- `MainShell` 用 `openChatId` 表示当前覆盖层会话；`ChatScreen` 在页面处于 RESUMED 时才自动已读，首屏返回晚于退后台时不会把消息误标已读。
- 通知在进程存活时由事件驱动；没有 FCM 或前台服务。Android 13+ 会按需请求通知权限。

## 状态与事件约定

- ViewModel 的唯一状态是 `StateFlow<UiState>`；一次性提示/导航用 `Channel` 或一次性字段，不写回业务数据。
- 消息按 `seq` 排序，`messageId` / `clientMsgId` / 本地 rowId 用于幂等合并；乐观发送先本地呈现，成功后原地结算，失败可复用同一个 `clientMsgId` 重试。
- 可读游标只进不退；隐藏会话只是本机列表软隐藏，不删历史/未读/游标；清空聊天只清本机消息、预览与未读；清空后到达的迟到旧事件按服务器高水位过滤。
- 所有用户可见文案来自 Android 字符串资源；错误以 `UiError`/`UiMessage` 携带资源与参数，不把异常栈或敏感信息直接送入 UI。

## 边界

1.0 只支持单机单账号、与 agent 的私聊以及本地 Pod 系统会话；群聊、好友、附件上传与网盘功能不在 1.0 范围。服务端是网络状态的权威，core 负责本地对账与持久化，Android 层不复制同步逻辑。
