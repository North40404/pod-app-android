package com.pod.app.bridge

import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/** 分页/校验上限（与 pod-core `MAX_QUERY_LIMIT`、协议 §4.5 对齐）。 */
object PodCoreLimits {
    const val MESSAGE_PAGE_SIZE = 50
    const val MOMENT_PAGE_SIZE = 20
    const val MAX_PAGE_LIMIT = 200
    const val MAX_MOMENT_TEXT_CHARS = 4000
    const val MAX_AGENT_NAME_CHARS = 32
    const val DEFAULT_AGENT_VISIBILITY = "private"
    /** 服务端 `avatar` 字段（data URL 原文）的字节硬上限。 */
    const val MAX_AVATAR_DATA_URL_BYTES = 65_535
}

/** `clientMsgId` 生成器（1–64 个 `[A-Za-z0-9_-]`，满足 pod-core `ClientMsgId` 校验）。 */
object ClientMsgIds {
    /** 生成一个新的幂等键；重试时必须复用同一个值，不要重新生成。 */
    fun newId(): String = UUID.randomUUID().toString()
}

/**
 * 进程级 Rust core（pod-core）桥接边界 —— Kotlin UI 侧唯一依赖的 core 契约。
 *
 * # 约束（docs/pod-app-android/01-架构与模块.md、02-UI与页面.md、03-core与FFI.md）
 *
 * - Compose / ViewModel 只依赖本接口，**不**直接 new `FakePodCoreClient`，也不 import UniFFI 生成类；
 * - 所有命令是 `suspend`，在 core 单线程调度器上串行执行；禁止在 composition / 主线程同步调用；
 * - 事件经 [events] 单向下发；**事件流不重放**：ViewModel 先订阅再发命令，晚到用快照/分页补齐；
 * - 命令失败抛 [CoreException]，UI 按 [CoreFailure.code] 映射文案；不得 `catch (Exception)` 静默；
 * - 所有 ID 用 `String`，时间为毫秒（`Long`）；本接口不暴露 token / 设备密钥 / 恢复种子以外敏感值
 *   （恢复种子只经 [AuthSession.recoverySeed] 一次性返回，调用方用完即弃）。
 *
 * # 线程/生命周期
 *
 * - [start] / [stop] 幂等；App/根 ViewModel 启动时调一次 `start`，进程退出/切账号时 `stop`；
 * - [sessionState]、[connectionPhase] 是便捷快照 Flow；权威顺序仍以 [events] 为准；
 * - 登录成功后才会有会话/消息数据；`LoggedOut` 时读接口返回空列表、网络命令抛
 *   [CoreFailure.AuthRequired]，不会 crash。
 *
 * # 实现
 *
 * - 生产实现：UniFFI 接入后包装 core 的 `pollEvents` + 单线程 dispatcher（尚未实现）；
 * - 开发/预览实现：[FakePodCoreClient]（仅内存数据，供页面并行开发与 ViewModel 测试）。
 */
interface PodCoreClient {
    /**
     * core 事件流（单订阅多播；无重放）。
     *
     * 订阅者应在调用 [start] 前开始收集，否则会漏掉 `SessionStarted` 等早期事件。
     */
    val events: Flow<CoreEvent>

    /** 会话状态快照（路由门禁用；事件流仍会投递 [CoreEvent.SessionStateChanged]）。 */
    val sessionState: StateFlow<SessionState>

    /** 连接阶段快照（离线横幅用；事件流仍会投递 [CoreEvent.ConnectionChanged]）。 */
    val connectionPhase: StateFlow<ConnectionPhase>

    /** 当前服务端地址（展示/设置页用；切换走 [configureServer]）。 */
    val serverBaseUrl: String

    // -----------------------------------------------------------------
    // 生命周期
    // -----------------------------------------------------------------

    /** 启动 core（幂等）。打开本地库、发 [CoreEvent.SessionStarted]；不自动登录。 */
    suspend fun start()

    /** 停止 core（幂等）。发 [CoreEvent.Shutdown] 后不再有事件；UI 应先停采集再清状态。 */
    suspend fun stop()

    /**
     * FLOW-PERF-08：把事件泵从空闲退避里唤醒，立即恢复快轮询（应用回前台时调用）。
     *
     * 默认 no-op：Fake/旧实现无需改变；真实实现（UniffiPodCoreClient）会打断退避等待。
     */
    fun wakeEventPump() {}

    /**
     * 设置/切换服务端地址（如 `https://pod.example.com`；末尾 `/` 可省略）。
     *
     * 切换会清空内存会话（需重新登录）；地址非法抛 [CoreFailure.Protocol] `invalid_request`。
     */
    suspend fun configureServer(baseUrl: String)

    // -----------------------------------------------------------------
    // 认证与账号
    // -----------------------------------------------------------------

    /**
     * 密码 + 设备签名登录（auto-login 关闭时用；设备密钥仍须已存在）。
     *
     * 不接收设备名（设备名权威在服务端；改名走 [renameDevice]）。
     *
     * @return [LoginResult.Authenticated] / [LoginResult.DeviceNotRegistered] /
     * [LoginResult.PendingApproval]；网络/协议错误抛 [CoreException]。
     */
    suspend fun login(
        accountId: String,
        password: String,
    ): LoginResult

    /** 用本机设备密钥自动登录；本机无可用身份返回 [LoginResult.DeviceNotRegistered]。 */
    suspend fun autoLogin(): LoginResult

    /**
     * 注册账号 + 本机首设备（成功即已登录）。
     *
     * 返回的 [AuthSession.recoverySeed] 必须让用户抄走（一次性展示），随后丢弃。
     * 本机已绑定其它账号时抛 [CoreFailure.NotReady]（先 [wipe]）。
     * 设备名由服务端按平台分配（Android → `Pod移动端`）；之后改名走 [renameDevice]。
     */
    suspend fun register(
        password: String,
        nickname: String? = null,
        inviteCode: String? = null,
    ): AuthSession

    /**
     * 用恢复种子找回账号（成功即已登录，返回**新**恢复种子）。
     *
     * @param recoverySeed 26 字符 Crockford base32。
     * @param newPassword 新密码（非空）。
     * 不接收设备名（服务端按平台分配默认名）；之后改名走 [renameDevice]。
     */
    suspend fun recover(
        recoverySeed: String,
        newPassword: String,
    ): AuthSession

    /**
     * 更新当前登录账号的本人资料（`PATCH /auth/me`，FFI interface 10 引入，当前 interface 11）。
     *
     * - 两个字段都可选，但至少给一个；`null` 表示不修改。
     * - `nickname` 非空：服务端 trim 后按 1–32 个 Unicode 码点且不含控制字符规范化；
     * - `avatar`：`""` 清空头像；非空为 data URL 原文（服务端只做 ≤65535 字节长度校验）。
     * - 成功返回服务端回填的新 [AccountInfo]，并同步当前 `sessionState` 的 account；
     *   失败抛 [CoreException]，不改变本地已展示资料。
     */
    suspend fun updateProfile(nickname: String? = null, avatar: String? = null): AccountInfo

    /** 登出（清 token、保留设备密钥；网络失败也完成本地登出）。 */
    suspend fun logout()

    /**
     * 清空本机数据（账号绑定/本地库/草稿；服务端账号不受影响）。
     *
     * 会回到 `LoggedOut`，之后需重新注册或找回；UI 必须二次确认后调用。
     */
    suspend fun wipe()

    // -----------------------------------------------------------------
    // 新设备 pending 与设备管理
    // -----------------------------------------------------------------

    /** 本账号待批准的新设备请求（需要已登录；按创建时间倒序）。 */
    suspend fun pendingRequests(): List<PendingRequest>

    /** 批准一条 pending（用本机 app 设备私钥签名）；已处理/不存在抛协议错误。 */
    suspend fun approvePendingRequest(requestId: String)

    /** 拒绝一条 pending（幂等目标：已处理抛 `device_request_already_resolved`）。 */
    suspend fun rejectPendingRequest(requestId: String)

    /** 账号全部设备（当前设备在前，已吊销的也返回，UI 可置灰）。 */
    suspend fun devices(): List<DeviceInfo>

    /** 吊销指定设备；吊销当前设备抛 `forbidden_device`。 */
    suspend fun revokeDevice(deviceId: String)

    /**
     * 重命名**当前设备**（设备名权威在服务端；改名唯一渠道）。
     *
     * - 名字先 trim，须 1–32 字符且不含控制字符，否则 `Protocol 400 invalid_device_name`；
     * - 仅当前设备可改名：其它未吊销设备 → `Protocol 403 forbidden_device`；
     *   不存在/跨账号/已吊销 → `Protocol 404 device_not_found`；
     * - 成功返回服务端回填的 [DeviceInfo]（`current = true`、`name` 为 trim 后新名）；不发事件，
     *   不改会话/token/账号；调用方用返回值更新设备列表/本地显示缓存；
     * - 401 → [CoreFailure.AuthRequired]（走既有认证失效路径）。
     */
    suspend fun renameDevice(deviceId: String, name: String): DeviceInfo

    /**
     * 删除一台**已吊销**的设备（M4 §3.1；硬删设备行及服务端级联数据）。
     *
     * - 成功不产生 core 事件；调用方随后刷新 [devices]（该行不再返回）；
     * - 不存在/跨账号 → `Protocol 404 device_not_found`；
     * - 当前设备 → `Protocol 400 cannot_purge_current_device`；
     * - 存在但未吊销 → `Protocol 409 device_not_revoked`；
     * - 401 → [CoreFailure.AuthRequired]（走既有认证失效路径）。
     */
    suspend fun purgeDevice(deviceId: String)

    // -----------------------------------------------------------------
    // 新设备入网（Android 作为新设备；不要用 pendingRequests 代替）
    // -----------------------------------------------------------------

    /*
     * 流程：begin → UI 展示 enrollment.fingerprint 等待老设备批准 → poll（pending/approved/…）
     * → complete 换到新设备会话。
     *
     * 说明：
     * - 只能在 `LoggedOut` 时调用；已登录抛 [CoreFailure.NotReady]；
     * - `requestToken` / 设备密钥材料由 core 内部持有，不经过本接口、不进 UI state；
     * - 老设备侧批准/拒绝走 `pendingRequests` + `approvePendingRequest` / `rejectPendingRequest`；
     * - 本机组不通过 `pendingRequests` 查询自己的入网请求（那是「待我批准」列表）。
     */

    /**
     * 开始新设备入网：用账号 + 密码向服务端创建入网请求（不上送设备名）。
     *
     * 成功后 UI 立即展示 [NewDeviceEnrollment.fingerprint]；`state` 初始为
     * [NewDeviceEnrollmentState.PENDING]；[NewDeviceEnrollment.deviceName] 为服务端分配的默认名
     * （Android → `Pod移动端`，由 poll 回填展示）。改名走 [renameDevice]（完成入网后）。
     * 网络/协议失败抛 [CoreException]。
     */
    suspend fun beginNewDeviceEnrollment(
        accountId: String,
        password: String,
    ): NewDeviceEnrollment

    /**
     * 轮询入网请求状态（UI 自行节流，建议 2–5s）。
     *
     * 返回 `pending` / `approved` / `rejected` / `expired` / `invalidated`；
     * 终态后停止轮询。请求不存在抛 `device_request_not_found`。
     */
    suspend fun pollNewDeviceEnrollment(requestId: String): NewDeviceEnrollment

    /**
     * 老设备已批准后完成入网：落设备身份、切到已登录会话。
     *
     * 成功发 [CoreEvent.SessionStateChanged]（Authenticated）+ 连接事件；
     * 未批准抛 `request_not_pending`，已拒绝/过期/取消抛
     * `device_request_already_resolved`。
     */
    suspend fun completeNewDeviceEnrollment(requestId: String): AuthSession

    /**
     * 本机放弃入网（取消等待）：本地把请求置 `invalidated`；已完成的入网不受影响。
     *
     * 只清理本地状态，不向服务端撤销（老设备侧仍可能显示该请求，直至过期）。
     */
    suspend fun cancelNewDeviceEnrollment(requestId: String)

    // -----------------------------------------------------------------
    // 会话与消息
    // -----------------------------------------------------------------

    /** 会话列表快照（只读本地；按 core 排序：置顶优先、最后消息时间倒序）。 */
    suspend fun conversations(limit: Int = PodCoreLimits.MAX_PAGE_LIMIT): List<ConversationSummary>

    /**
     * 含已隐藏会话的本地列表快照（只读本地；按 core 排序）。
     *
     * 用途：「清空所有聊天记录」后逐会话 `report_read(last_seq)`；以及联系人页「群聊」栏
     * 展示隐藏但仍活跃的群（配合 [conversations] 差集标「已隐藏」）。普通会话列表仍用
     * [conversations]（不显示已隐藏会话）。
     */
    suspend fun conversationsIncludingHidden(
        limit: Int = PodCoreLimits.MAX_PAGE_LIMIT,
    ): List<ConversationSummary>

    /**
     * 网络刷新服务端会话列表（`GET /conversations`，core 落库并 emit `ConversationsChanged`）。
     *
     * 返回服务端当前活跃会话快照（含「本地隐藏但服务端仍活跃」的 group；不含已解散群）。
     * 用于联系人页「群聊」栏的 active group 过滤：FFI 摘要不暴露 hidden 标记，本地
     * `hidden_at` 也无法区分手动隐藏与已解散（两者都 hidden），必须借服务端活跃 group id。
     * 失败按 [CoreException] 抛出，调用方可以保留上次 active 集合/降级，不阻塞本地目录。
     */
    suspend fun refreshConversations(
        limit: Int = PodCoreLimits.MAX_PAGE_LIMIT,
    ): List<ConversationSummary>

    /**
     * 隐藏会话（仅本机列表软隐藏；保留历史/未读/草稿/游标，不联网）。
     *
     * 成功后 core 发 `ConversationsChanged`；`atMs` 是本地隐藏时间（毫秒）。
     */
    suspend fun hideConversation(conversationId: String, atMs: Long)

    /** 恢复显示隐藏会话（从联系人再次打开时显式调用；新尾消息由 core 自动恢复）。 */
    suspend fun unhideConversation(conversationId: String)

    /**
     * FFI19 本地 pin setter：`pinned=true` 由 core 单调 token（已 pin 再 true 幂等不 bump）；
     * 成功 core 发 [CoreEvent.ConversationPreferenceChanged] → [CoreEvent.ConversationsChanged]；不联网。
     * `pod_system`/不存在会话 → NotFound；host 不得自行算 pinned_at。
     */
    suspend fun setConversationPinned(conversationId: String, pinned: Boolean, atMs: Long)

    /** FFI19 本地 mute setter：成功 core 发 pref → ConversationsChanged；不联网、不清 unread。 */
    suspend fun setConversationMuted(conversationId: String, muted: Boolean)

    /**
     * 清空本机某会话消息并返回删除条数；保留会话/lastSeq/readSeq/水位，服务端消息不动。
     * 本地列表预览与未读清零，成功后 core 发 `ConversationsChanged`。
     */
    suspend fun clearConversationMessages(conversationId: String): Int

    /**
     * 清空本机全部普通会话的消息并返回删除条数（含已隐藏会话，不含本地合成的 Pod 系统）。
     * 保留会话/游标/水位、不改隐藏状态；本地预览/未读清零，服务端不动。
     */
    suspend fun clearAllConversationMessages(): Int

    /** 某会话最近一页消息（初始 `limit` 建议 50；含未结算的乐观行，排在末尾）。 */
    suspend fun messagesLatest(
        conversationId: String,
        limit: Int = PodCoreLimits.MESSAGE_PAGE_SIZE,
    ): MessagePage

    /**
     * 某会话 `seq < beforeSeq` 的更早一页（上滑加载历史）。
     *
     * 传当前窗口最小已确认 `seq`（即上一页 [MessagePage.headSeq]）；[MessagePage.hasMore] 为
     * `false` 即「已到最早」，停止加载。
     */
    suspend fun messagesBefore(
        conversationId: String,
        beforeSeq: Long,
        limit: Int = PodCoreLimits.MESSAGE_PAGE_SIZE,
    ): MessagePage

    /**
     * FFI19 只读 target-anchored 上下文窗口（引用 jump）：beforeSeq=T+1、afterSeq=T，≤2 次网络；
     * **不写 DB、不改 recv/synced/window_state/floor、不进 H1 scheduler**；成功/普通失败零事件。
     * 调用不得占用普通 ffiGate：实现走独立 messageContextGate + 无门 IO 两阶段（sync FFI）。
     */
    suspend fun readMessageContext(
        conversationId: String,
        targetMessageId: String,
        targetSeq: Long,
        limit: Int = PodCoreLimits.MESSAGE_PAGE_SIZE,
    ): MessageContextWindow

    // -----------------------------------------------------------------
    // Sync window / warm-start / 显式远端更早历史（FFI interface 12）
    // -----------------------------------------------------------------

    /** core 窗口策略产生的待 warm-start 列表（只读本地；排序仅为 interface 返回顺序）。 */
    suspend fun pendingWarmStarts(): List<PendingWarm>

    /**
     * 为一个 `warm_pending` 会话取最新窗口（core 负责 W/gap/水位）；成功后 core 发常规消息事件。
     * 正常自动路径由 H1/FFI17 scheduler action 驱动；本方法保留为明确的手动/诊断 escape hatch，
     * 直接调用不会通知 scheduler（混用前/后需 reset+trigger，见设计 §5.5），UI 不应在循环里直调。
     */
    suspend fun warmStartConversation(conversationId: String): WarmStartOutcome

    /**
     * host-only 的 warm 成功通知：scheduler action 的 `WarmCompleted`(stale=false) 或手动
     * `warmStartConversation` 非 stale 成功时发出。已打开的聊天页收到本会话通知后必须重读
     * `messagesLatest` 并用结果**替换** state.messages：
     * core 已在 commit 中 DELETE 旧窗口并 emit 新窗口 replay 消息，不能继续 merge 留下旧岛。
     * 不是 core 事件、不写水位、不替代 [events]；实现可用额外缓冲的非重放 SharedFlow。
     */
    val warmStartResults: Flow<WarmStartOutcome>

    /**
     * **显式**远端更早历史回源（`GET messages?beforeSeq`）；只应在用户上滑且本地小页用尽后调用。
     * 返回的 [OlderHistoryOutcome.serverHasMore] 与本地 [MessagePage.hasMore] 独立，不可互写。
     */
    suspend fun loadOlderMessages(
        conversationId: String,
        beforeSeq: Long,
        limit: Int = PodCoreLimits.MESSAGE_PAGE_SIZE,
    ): OlderHistoryOutcome

    /**
     * UI → core 调度器的非持久优先级提示：最近打开/屏幕可见的会话优先 warm-start。
     * [foreground] = true 表示当前打开的会话；传空串+true 清除前台。实现转发 FFI17
     * `syncSchedulerHintWarmStart`（去重/上限/排序在 core）；不写水位。默认空实现。
     */
    fun hintWarmStartConversation(conversationId: String, foreground: Boolean = false) {}

    // -----------------------------------------------------------------
    // Group chat 管理（一期：本人 + 自己的 agents；FFI interface 13）
    // 权限/校验/上限/归属都以 server/core 为准，host 不复制规则、不直接请求网络。
    // 成功写回/事件由 core 发既有 ConversationsChanged；返回的 ConversationSummary 是单一 DTO 快照。
    // -----------------------------------------------------------------

    /** 建群：owner 自动为当前账号；[agentIds] 可空；[settings] null 由 server 用默认值。 */
    suspend fun createGroup(
        name: String,
        agentIds: List<String> = emptyList(),
        settings: GroupSettingsPatch? = null,
    ): ConversationSummary

    /** owner 改群名；返回 core 写回后的最新会话快照。 */
    suspend fun renameGroup(groupId: String, name: String): ConversationSummary

    /** owner 改群设置（patch 只含可改两项；不发送 maxMembers）。返回 server 的完整 settings 快照。 */
    suspend fun updateGroupSettings(groupId: String, patch: GroupSettingsPatch): GroupSettings

    /** owner 邀请自己的 agent 入群；返回最新会话快照。 */
    suspend fun addGroupAgent(groupId: String, agentId: String): ConversationSummary

    /** owner 移除成员（一期只需 memberKind=agent；[memberKind] 原样传 FFI 的 wire 字符串）。 */
    suspend fun removeGroupMember(groupId: String, memberKind: String, memberId: String): ConversationSummary

    /** owner 解散群聊；成功后 core 隐藏本地会话、清窗口并 emit ConversationsChanged。 */
    suspend fun dissolveGroup(groupId: String)

    /**
     * 发送文本（乐观追加 + 服务端结算）。
     *
     * - 先发 [CoreEvent.MessageAppended]（`PENDING`, `seq=0`），成功结算后发
     *   [CoreEvent.MessageUpdated]（`SYNCED`, 有 `seq/messageId`）；
     * - 失败时消息置 `FAILED` 并发 [CoreEvent.MessageUpdated]，本方法抛 [CoreException]；
     *   调用方保留原 [clientMsgId]，用 [retrySend] 复用同幂等键重试（不新增消息行）；
     * - 空文本抛 `empty_message`；`clientMsgId` 非法抛 `invalid_client_msg_id`。
     *
     * @return 结算后的消息（`SYNCED`）。失败路径不返回，调用方以事件/查询为准。
     */
    suspend fun sendText(
        conversationId: String,
        text: String,
        clientMsgId: String = ClientMsgIds.newId(),
        replyToMessageId: String? = null,
    ): Message

    /** 重试一条失败发送（复用同 `clientMsgId`，不新增行）；已结算/发送中幂等返回原消息。 */
    suspend fun retrySend(clientMsgId: String): Message

    /** 标记已读（本地游标立即推进，网络上报尽力而为；`readSeq` 只进不退）。 */
    suspend fun markRead(conversationId: String, readSeq: Long)

    /** 上报输入状态（`typing=false` 停止）；UI 侧自行节流。 */
    suspend fun setTyping(conversationId: String, typing: Boolean)

    /**
     * 下载聊天附件并把字节原子写入 `destPath`，返回写入的字节数（ATT-1，1.0 只收不发）。
     *
     * - `fileId` 为 32 位小写 hex；`destPath` 由宿主提供，**父目录必须已存在**（本方法不创建目录）；
     *   FFI 只在成功后落盘（临时文件 → rename），失败不留半成品。
     * - **不占 `ffiGate`**（M4 §2.2）：下载由 core FFI16 DownloadManager scheduler 调度；waitResult 在独立 IO 线程，
     *   进行中事件泵（`pollEvents`）、发送文本、刷新、backfill 等其它命令照常执行。原 Kotlin `downloadGate` 已删除。
     * - 下载期间若会话已切换（登出/换服/重新登录/wipe/stop/AuthRequired），旧结果作废并抛
     *   [CoreFailure.Cancelled]、不修改新会话状态；epoch 切换会取消活跃下载。最终代次校验与 commit
     *   在会话锁内线性化：切换先于 commit → 不提交文件；commit 已成功后才切换 → 文件已合法提交，
     *   但等待收尾仍可能因 epoch 已变而抛 Cancelled（Cancelled 不再保证绝无已提交文件）。
     * - 失败抛 [CoreException]：401 → `AuthRequired`（并走既有登出状态路径）；404 → `Protocol`；
     *   IO/磁盘失败 → `Local(STORAGE)`；网络 → `Transport`；非法 id → `Protocol(400)`。
     * - 不产生 core 事件；缓存命中/并发去重/缓存目录（`<filesDir>/cache/attachments/<fileId>`）
     *   由宿主附件层负责，`wipe` 会清空该目录。
     */
    suspend fun downloadAttachment(fileId: String, destPath: String): Long

    /**
     * 开始一次可读进度、可取消的附件下载（FFI interface 16；初版 interface 9 的 additive 扩展），
     * 立即返回句柄，不等待下载完成。
     *
     * - [downloadClass] 决定调度预算（Interactive 16 / ChatAttach 32 / DriveBulk 16）；[origin] 区分用户显式操作
     *   与可见图片自动加载（仅 Interactive 允许 AUTO_PREFETCH，水位 8、不报错）。默认参数保持旧调用语义
     *   （CHAT_ATTACH + EXPLICIT，旧 `start_attachment_download_to_path` 同口径）。
     * - 调度与 single-flight 由 core FFI DownloadManager 负责：同 fileId 的多次订阅只下一次网络；
     *   本方法调用不再经过 Kotlin `downloadGate` 串行（**不占 `ffiGate`**；等待期间事件泵、发送、刷新照常）。
     *   `destPath` 的父目录仍由宿主先创建。
     * - **按订阅返回句柄**：显式队列满 → `CoreFailure.Backpressure`（可重试，UI 文案「下载队列已满，请稍后再试」）；
     *   AutoPrefetch 超水位/队列满 → FFI 内部 deferred（返回挂起句柄，不报错）；deferred 上限溢出 → Backpressure，
     *   自动调用方须静默 skip（不 Failed/不 notice）。同 key 高优订阅由 core 处理 promote；origin 固定首次来源，不升级。
     * - 每个句柄对应一个 FFI subscription；[AttachmentDownload.cancel] 只取消本订阅（最后一个订阅者才真正
     *   中止网络，同 fileId 多订阅共享一次 transfer/进度/结果）。句柄的 [AttachmentDownload.progress] 随时可读
     *   （线程安全快照，`total == null` 表示未知）；[AttachmentDownload.awaitResult] 挂起等待最终字节数，
     *   在独立 IO 线程上调用 FFI `waitResult()`，不持有 `ffiGate`。
     * - 取消/登出/换服/重登/wipe/stop → 活跃句柄收到 cancel / 代次作废为 [CoreFailure.Cancelled]，
     *   不修改新会话状态；epoch 校验与 FFI start 同持 `ffiGate`；401 仅在代次未变时走既有认证失效收尾；
     *   其它失败形态与 [downloadAttachment] 相同。
     * - 取消在写盘提交前生效 → 不写目标、不留半成品；成功后的最终 `progress().received == awaitResult()`；
     *   成功订阅需宿主处理完成后 `AttachmentDownload.ackProcessed()`，ack 后才销毁 FFI 句柄；失败/取消立即销毁。
     * - 旧 [downloadAttachment] 保持无进度/无公开取消的界面语义，但内部委派本方法；同样受活跃取消与代次保护。
     *   （原 `downloadGate` 已删除；并发/单飞/排队由 core DownloadManager + scheduler 负责。）
     */
    suspend fun startAttachmentDownload(
        fileId: String,
        destPath: String,
        downloadClass: AttachmentDownloadClass = AttachmentDownloadClass.CHAT_ATTACH,
        origin: AttachmentDownloadOrigin = AttachmentDownloadOrigin.EXPLICIT,
    ): AttachmentDownload

    // -----------------------------------------------------------------
    // 联系人 / agent
    // -----------------------------------------------------------------

    /** 自有 agent 列表（需要已登录；`conversationId` 为本地已知的 `dm_agent` 会话）。 */
    suspend fun agents(): List<AgentSummary>

    /** 新建自有 agent（名字 trim 后 1–32 字符；1.0 只支持 `visibility=private`）。 */
    suspend fun createAgent(
        name: String,
        visibility: String = PodCoreLimits.DEFAULT_AGENT_VISIBILITY,
    ): AgentSummary

    /**
     * 编辑自有 agent（`name` / `avatar` / `visibility` 至少给一个；未知 agent 抛 `agent_not_found`）。
     * `avatar == null` 不改，`""` 清空，非空为 data URL 原文；服务端按字节上限校验。
     * 只能改本人创建的 agent。
     */
    suspend fun updateAgent(
        agentId: String,
        name: String? = null,
        avatar: String? = null,
        visibility: String? = null,
    ): AgentSummary

    /**
     * 删除自有联系人（M4 §3.2 修订口径：仅软删 agent，**不**解绑桥接、**不**动设备/凭证）。
     *
     * - 不删除历史消息、不隐藏/不改本地会话；成功不产生 core 事件，调用方刷新 [agents]/会话；
     * - 未知 agent → `Protocol 404 agent_not_found`；
     * - 401 → [CoreFailure.AuthRequired]（走既有认证失效路径）。
     */
    suspend fun deleteAgent(agentId: String)

    /** 打开某 agent 的 `dm_agent` 会话：本地已有直接返回，否则创建并返回新会话 id。 */
    suspend fun ensureDmAgentConversation(agentId: String): String

    // -----------------------------------------------------------------
    // 动态（1.0 本地）
    // -----------------------------------------------------------------

    /** 动态分页（本地 SQLite；`cursor` 原样回传，`null` 为第一页）。 */
    suspend fun moments(
        limit: Int = PodCoreLimits.MOMENT_PAGE_SIZE,
        cursor: String? = null,
    ): MomentPage

    /** 发布本地动态（不联网；正文非空且 ≤4000 字符）。 */
    suspend fun createMoment(text: String, agentId: String? = null): Moment

    /** 编辑本地动态正文（`momentId` 不变；空正文/超长抛协议错误）。 */
    suspend fun updateMoment(momentId: String, text: String): Moment

    /** 删除本地动态（软删；不存在也视为成功，不抛错）。 */
    suspend fun deleteMoment(momentId: String)

    // -----------------------------------------------------------------
    // 附件上传（FFI interface 14；T6 Android）
    // -----------------------------------------------------------------

    /**
     * 批量开始上传（原子预检；返回同序 queued 快照，后续进度经 [CoreEvent.AttachmentUploadUpdated]）。
     * 队列满/批量过大时抛 [CoreFailure.Backpressure]（整批拒绝，不新增项）。
     */
    suspend fun startAttachmentUploads(requests: List<AttachmentUploadRequest>): List<AttachmentUploadView>

    /** 取消/移除上传（幂等）：queued 零网络；uploading 取消；ready 进入 cancelled + best-effort DELETE。 */
    suspend fun cancelAttachmentUpload(uploadId: Long)

    /**
     * 本地已把 draft 附件 consume 进发送消息（乐观行已建）后，释放 per-conv ≤10 草稿名额。
     * 幂等、无网络、不 DELETE server pending；只移除 ready/failed/expired/cancelled 的 manager 项，
     * queued/uploading 忽略（先 cancel）。失败消息重试仍用本地 row refs，不依赖 manager ready 项。
     */
    suspend fun releaseAttachmentUploadDrafts(conversationId: String, uploadIds: List<Long>)

    /** 手动重试 failed 上传（复用同 upload_id；返回新状态快照）。 */
    suspend fun retryAttachmentUpload(uploadId: Long): AttachmentUploadView

    /**
     * 带附件发送（chat id 引用；[attachments] 必须来自 Ready 上传的 200 快照，按选择顺序传入）。
     * 旧 [sendText] 不变；空文本仅允许与附件一起发送。
     */
    suspend fun sendTextWithAttachments(
        conversationId: String,
        text: String,
        clientMsgId: String,
        replyToMessageId: String? = null,
        attachments: List<AttachmentInfo>,
    ): Message

    /** 缓存的上传限制（无网络；fromServer=false 为协议默认兜底）。 */
    suspend fun attachmentLimits(): AttachmentLimits

    /** 刷新 /info 的 limits 并更新缓存（网络；失败由调用方按 [CoreException] 决定是否沿用默认）。 */
    suspend fun refreshAttachmentLimits(): AttachmentLimits

    /** 缓存的上传配额用量（无网络；默认 0）。 */
    suspend fun attachmentUsage(): AttachmentUsage

    /** 刷新 /attachments/usage 并更新缓存（网络）。 */
    suspend fun refreshAttachmentUsage(): AttachmentUsage

    // -----------------------------------------------------------------
    // 服务器附件配额清理（FFI interface 15；task-64 Android UI）
    // -----------------------------------------------------------------

    /** 拉取服务器可清理附件 preview（server 权威分桶/字节/usage；客户端不做日期计算，不缓存）。 */
    suspend fun attachmentCleanupPreview(): AttachmentCleanupPreview

    /** 按 scope 执行服务器附件清理（older_than_7d / within_7d / all）；返回 removedFiles/removedBytes/usage。 */
    suspend fun cleanupAttachments(scope: String): AttachmentCleanupResult

    // -----------------------------------------------------------------
    // H2 / FFI18 通知规则 NotificationGate
    // -----------------------------------------------------------------

    /**
     * 唯一通知规则入口（core NotificationGate）：传入事件投影 + host flags + 单调 nowMs，
     * 返回 None/Show/Cancel。Android host 不得本地判资格/去重/节流/拼文案；Reset 必须由事件流按序调用。
     */
    suspend fun notificationDispatch(
        input: NotificationGateInput,
        host: NotificationGateHost,
        nowMs: Long,
    ): NotificationGateAction
}
