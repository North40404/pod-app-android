# 架构

当前快照的接口基线：应用协议 **v4**、FFI interface **19**、core 本地 SQLite **schema v5**。

## 分层

```text
Compose Screens / Components
        ↓ StateFlow<UiState> / 一次性事件
ViewModels + AppContainer（手工 DI）
        ↓ suspend 命令 + Flow<CoreEvent>
bridge：PodCoreClient / UniffiPodCoreClient / Fake* / FfiMappers
        ↓ UniFFI（JNI + JNA）
pod-core（rust/core）：runtime::Core、SQLite、sync/SSE、crypto、HTTP、调度器
```

- UI 只读 ViewModel 的 `StateFlow<UiState>`、只发用户动作回调，不直接调 FFI，也不读写 SQLite 或 Keystore。
- `PodApplication` 持有进程级 `AppContainer`；`AppContainerFactory` 按构建/开发参数选择真实 `UniffiPodCoreClient` 或仅用于测试与显式预览的 `FakePodCoreClient`（release 固定真实 core）。
- `bridge` 负责 DTO 映射、错误映射、事件分发、线程切换与 epoch/生命周期校验，不实现业务规则；界面与 ViewModel 只依赖 `PodCoreClient` 接口。
- 业务规则与持久化在 `rust/core/`：认证、设备信任、会话/消息、群聊、附件上传下载调度、同步维护调度、通知 gate、本地动态与本地存储。
- FFI interface 19 在既有认证/会话/消息/群聊/附件/同步调度/通知规则之上，新增会话偏好（置顶/免打扰写入与偏好事件）、引用 `replyToSeq` 与历史引用只读上下文窗口 `readMessageContext`。

## 目录

```text
app/src/main/kotlin/com/pod/app/
├─ MainActivity.kt / PodApplication.kt        单 Activity、进程容器
├─ navigation/                               主 Shell、五 Tab 保活、聊天/群信息/资料覆盖层
├─ bridge/                                   PodCoreClient、UniFFI 客户端、模型/错误映射、Fake
├─ feature/                                  auth、conversations、contacts、moments、drive、settings、
│                                             attachments（含 outgoing 上传）、notifications、podsystem、profile
├─ ui/                                       theme、可访问语义、text/UiMessage、RichMarkdown、通用组件
└─ platform/                                 AndroidKeyStore、偏好存储、附件导出、通知等平台边界
app/src/main/java/com/pod/core/                UniFFI 生成的 Kotlin 绑定（pod_core.kt；构建产物）
app/src/main/jniLibs/<abi>/libpod_core.so     原生库（构建产物，debug 可多 ABI）
rust/core/                                     pod-core 源码快照
rust/                                          Android 绑定生成工具与辅助脚本
```

`app/src/main/java/com/pod/core/` 与 `app/src/main/jniLibs/` 均在 `.gitignore` 中，不随仓库提交；构建前需由同批 core 产物提供。

## 数据归属与持久化

- **普通会话与消息**归 `pod-core` 的本地 SQLite 所有，位于应用私有 `filesDir/profile.db`。schema 由 core 迁移管理（当前 v5），包含会话、游标、消息、出站队列、文件/附件、动态、设置、同步窗口等。Android 侧拿到的 `ConversationSummary`、`Message` 都是快照投影，不是第二份数据库。
- **会话偏好与排序**：置顶时间与免打扰标记存于 core 会话表（`pinned_at` / `muted`）；v4 迁移建立统一置顶排序索引，v5 为消息/出站队列补 `reply_to_seq` 并支撑回填索引。排序以 core 的会话快照为唯一来源，Android 不做本地 pinned 重排。
- **同步窗口**：v3 起持久化 `window_state`、最远已同步 `synced_seq` 与服务端窗口信息；warm-start/回填的排序、优先级、重试与唤醒由 core 维护，Android 只转发 UI hint 并消费结果。
- **身份与设备密钥**：`filesDir/identity/` 保存由 Android Keystore 保护的密文身份材料；设备密钥/恢复种子不进入 UI。token 只保留在 core 内存。
- **附件缓存**：`filesDir/cache/attachments/<fileId>`，由 Android 附件层管理；写入后按 64 MiB / 256 个文件的预算按最旧修改时间淘汰。`share/` 下是供系统分享/打开时带原始文件名的只读副本。
- **待发附件 staging**：从系统选择器取到的 content URI 只在 Android 侧流式复制到应用私有 `filesDir/cache/outgoing-upload/<localId>.part`；core 只拿到校验后的私有路径，不接触原始 URI。发送前上传与草稿配额由 core 管理，失败/取消后的暂存文件按策略清理。
- **Android 偏好**：`SharedPreferences` 的 `pod_prefs`（通知/外观/下载位置/设备名缓存等）、`pod_core`（服务器与自动登录开关等宿主配置）和 `pod_system`（Pod 系统本地历史，按账号 key 隔离）是明文应用私有偏好，不是消息数据库。
- **Pod 系统**是 Android 按设备请求事件合成的本地只读会话（有独立历史，不是 core 会话表，也不写服务端聊天记录）。
- **引用上下文与摘要**只存在于内存：引用摘要由原文派生，不落库、不进协议/通知；历史原文窗口由 `readMessageContext` 临时返回，不写主消息窗口或数据库。复制文本只写系统剪贴板。
- 没有 Room、DataStore 或第二个 SQLite：持久化由 core 的 SQLite 与应用私有偏好/文件组成。

## 线程、事件与调度

- 每个进程一个 `PodCoreClient`。普通 FFI 命令由内部 `ffiGate` 串行，运行在后台调度器；事件泵用 `pollEvents` 批量读取，再映射为 `CoreEvent` 供多个 ViewModel/控制器收集。发布版 `UniffiPodCoreClient` 是唯一真实实现。
- **附件下载**：下载订阅、同 key join/promote、优先级、自动预取（可见的小图片）与队列由 core 的下载管理器调度。Android 保持每个用途/来源的订阅句柄、进度快照轮询、取消与 epoch/attempt 校验；旧的迟到结果不会覆盖新任务。下载不占普通命令的串行门。
- **附件上传**：上传的多 attempt 自动重试、排队与进度状态由 core 上传管理器处理；Android 负责选择/staging、待发区、发送门与气泡；失败终态由用户手动重试且复用同一 `clientMsgId`。
- **同步维护**：缺口回填（Backfill）与历史窗口 warm-start 由 core 的同步维护调度器统一排序/去重/重试；Android 侧只有一个维护 worker，按 action → 执行 → report → 下一个/唤醒时间推进，不保存第二份调度队列或 epoch。
- **通知**：资格、免打扰、去重/节流、标题正文与设备请求规则在 core 的 NotificationGate；Android 是薄协调器：按序把事件转成 gate 输入/主机状态并执行 None/Show/Cancel。事件订阅只入无界 FIFO，唯一有序 worker 负责 dispatch 与重置，避免 Reset 与后续事件乱序。
- **历史引用上下文**：`readMessageContext` 是独立只读调用；Android 用单独的 context gate 串行 context，FFI 门只做短租约捕获 handle/epoch，真正的网络调用在 IO 调度器上执行，不持普通命令门。`contextEpoch`/活跃租约与延迟销毁旧 core 保证登出/切换/停止时旧结果作废且不悬空。
- **会话内事件**：`MessageAppended`、`MessageUpdated`、`ReadUpdated`、`ConversationChanged`、`ConversationPreferenceChanged`、`ConversationsChanged` 等驱动状态机；偏好事件先于列表全量刷新到达，Android 先即时更新行，再由 core 快照收敛 canonical 顺序。
- 五个主 Tab 进入主界面后保活组合；聊天是覆盖在 Tab 上的全屏层，群聊信息/资料页为子页。聊天与附件 ViewModel 由会话级 `ViewModelStore` 持有：配置变更保留下载、阅读器与查看器状态；关闭会话、切会话或退出登录时清理。
- `MainShell` 用当前会话 id 表示覆盖层；聊天页仅在处于 RESUMED 时自动已读，后台收到消息不标记已读；退出登录/清空/切换会话会清理引用与 transient 窗口等内存态。
- 通知在进程存活时由事件驱动；没有 FCM 或前台服务。Android 13+ 按需请求通知权限。

## 状态与事件约定

- ViewModel 的唯一状态是 `StateFlow<UiState>`；一次性提示/导航用一次性字段或 Channel，不写回业务数据。
- 消息按 `seq` 排序，`messageId` / `clientMsgId` / 本地 rowId 用于幂等合并；乐观发送先本地呈现，成功后原地结算，失败复用同一 `clientMsgId` 重试，不新增行。`replyToId` / `replyToSeq` 随消息与出站队列持久化。
- 群聊权限（owner/角色/成员数）从 `Conversation.members` 推导并由服务端最终裁决；Android 不保存第二份权限字段。
- 置顶/免打扰是 core 本地偏好（不联网）：setter 成功后先发偏好事件，再发列表刷新；Android 收到事件即时更新行状态，排序与持久化由 core 统一。Pod 系统会话不提供置顶/免打扰。
- 引用：只允许 synced/seq>0/有 messageId/非 SYSTEM 的主窗口消息作为目标。摘要按空白折叠 + 前 80 Unicode scalar（超出加 `…`）；纯附件用 `[附件] 名称` 摘要。自己消息的引用 sender 以 `isMine` 显示「我」，不再依赖可能为空的 displayName。点引用块优先在主窗口本地滚动高亮；否则读取只读 context 窗口（不改主窗口、不写库、不标记已读），after 部分失败可重试，可回最新。
- 消息操作菜单：长按只打开菜单（Material3 DropdownMenu，锚定气泡）；「引用」需有引用资格且非只读/transient；「复制文本」只依赖 `message.text` 非空，原文写入系统剪贴板并显示「已复制」。纯附件无文字不提供复制；文本选区关闭，统一走菜单。
- 可读游标只进不退；隐藏会话只是本机列表软隐藏，不删历史/未读/游标；清空聊天只清本机消息、预览与未读，保留会话与游标；清空后到达的旧事件按服务器高水位过滤。
- 所有用户可见文案来自 Android 字符串资源；错误以 `UiError`/`UiMessage` 携带资源与参数，不把异常栈或敏感信息直接送入 UI。

## 边界

- 单机单账号（同一安装不提供多账号切换）；服务端是网络状态的权威，core 负责本地对账与持久化，Android 不复制同步逻辑。
- 不做端到端内容加密；依赖 HTTPS 传输与设备密钥体系。
- 通知只在进程存活时有效；不接 FCM、无前台服务。
- 消息只支持发送/引用/重试/复制等，不提供编辑或撤回；不做文本选区/框选。
- 网盘仅保留入口壳（固定占位），完整浏览/上传/分享等留待后续；富内容在本地 Compose 渲染，不使用 WebView。
