package com.pod.app.bridge

import com.pod.core.FfiAccountInfo
import com.pod.core.FfiAgentSummary
import com.pod.core.FfiAttachmentCleanupPreview
import com.pod.core.FfiAttachmentCleanupResult
import com.pod.core.FfiAttachmentLimits
import com.pod.core.FfiAttachmentProgress
import com.pod.core.FfiAttachmentUploadRequest
import com.pod.core.FfiAttachmentUploadView
import com.pod.core.FfiAttachmentUsage
import com.pod.core.FfiAuthSession
import com.pod.core.FfiConversationSummary
import com.pod.core.FfiCoreConfig
import com.pod.core.FfiDeviceInfo
import com.pod.core.FfiDownloadClass
import com.pod.core.FfiDownloadOrigin
import com.pod.core.FfiEvent
import com.pod.core.FfiGroupSettings
import com.pod.core.FfiGroupSettingsPatch
import com.pod.core.FfiKeyStore
import com.pod.core.FfiLoginResult
import com.pod.core.FfiMessage
import com.pod.core.FfiMessageContextWindow
import com.pod.core.FfiMessagePage
import com.pod.core.FfiMoment
import com.pod.core.FfiMomentPage
import com.pod.core.FfiNewDeviceEnrollment
import com.pod.core.FfiOlderHistoryOutcome
import com.pod.core.FfiPendingRequest
import com.pod.core.FfiPendingWarm
import com.pod.core.FfiWarmStartOutcome
import com.pod.core.FfiSecretStore
import com.pod.core.FfiStoredIdentity

/**
 * `backfillConversation` 的单次结果（bridge 域；FFI `FfiBackfillResult` 映射）。
 *
 * - [fetched]：本次从服务端读到的消息条数（含已存在/重复）；
 * - [applied]：实际落库/更新/结算的条数（含幂等命中）；
 * - [lastSeq]：本次处理到的最大 seq（无则 = 入参 `afterSeq`）；
 * - [complete]：是否已覆盖 `untilSeq` 或服务端已无更多；`false` 时 host 以
 *   `(lastSeq, untilSeq)` 续调（总计 ≤10 轮/缺口）。
 */
data class BackfillResult(
    val fetched: Int,
    val applied: Int,
    val lastSeq: Long,
    val complete: Boolean,
)

/**
 * 真实客户端的 FFI 边界（窄端口；便于纯 JVM 单测注入 `FakeFfiGateway`，不加载 native）。
 *
 * - 生产实现 [UniffiFfiGateway] 直接转发生成的 `com.pod.core.FfiCore`；
 * - 方法名与 `ffi-contract.md` 附录 A 一致；`FfiCoreHandle` 是运行期实例（启动后存在、`destroy` 后失效）；
 * - 多数方法同步阻塞，调用方（[UniffiPodCoreClient]）在 `ffiGate` + `Dispatchers.Default` 内串行调用；
 *   下载（FFI16）只在短 `ffiGate` 内 start，`waitResult()` 在独立 IO 线程，**不占 `ffiGate`**（无 Kotlin downloadGate）；
 * - `com.pod.core` 只允许出现在 `bridge/` 与 `platform/`，feature/UI 不得依赖本文件。
 */
interface FfiGateway {
    /**
     * 生产唯一启动入口（`FfiCore.startWithStores`）：建 runtime、开库、安装两个 store，
     * 并在 `config.serverBaseUrl` 非空时 best-effort `configure_server`。
     *
     * 失败抛 `FfiException`（或 JNA/绑定加载的 `Throwable`，由客户端映射为 `Internal`）。
     */
    fun startWithStores(
        config: FfiCoreConfig,
        keyStore: FfiKeyStore,
        secretStore: FfiSecretStore,
    ): FfiCoreHandle
}

/**
 * 一次 `startWithStores` 得到的 core 运行期句柄。
 *
 * 只暴露 bridge 真正用到的方法（含 backfill + platform + 附件下载 + 设备改名 + 事件/配置/身份/刷新/销毁）；
 * 未导出的可选 FFI 方法（`server_base_url`/`get_moment`/`probe_server`）不在此列。
 */
/**
 * FFI 可取消附件下载句柄（`com.pod.core.FfiAttachmentDownload` 的窄适配；只允许 bridge 使用）。
 *
 * - [progress]：线程安全进度快照，`total == null` 表示未知；
 * - [cancel]：幂等、任意线程可调（在写盘提交前生效 → 不落盘）；
 * - [waitResult]：同步阻塞等待最终字节数，失败抛 `FfiException`（取消/代次变化 → `Cancelled`）；
 * - [destroy]：释放 native 句柄（不隐式取消后台 task，调用方先 `cancel()`/等 `waitResult()`）。
 */
interface FfiAttachmentDownloadHandle {
    fun progress(): FfiAttachmentProgress

    fun cancel()

    fun waitResult(): ULong

    /** FFI16：成功订阅在宿主处理（decode/preview/fanout/保存）完成后 ack，core 才释放 permit。 */
    fun ackProcessed()

    fun destroy()
}

interface FfiCoreHandle {
    fun configureServer(baseUrl: String)

    /**
     * EX-5：设置注册/找回/入网时上送的设备平台（`"android"`；`null`/空 → 不上送）。
     *
     * 宿主能力而非账号数据：`wipe`/`configureServer` 不重置。启动后 best-effort 调用，
     * 失败由 [UniffiPodCoreClient.start] 只记录日志、不阻断启动。
     */
    fun setDevicePlatform(platform: String?)

    fun storedIdentity(): FfiStoredIdentity?

    fun pollEvents(max: UInt): List<FfiEvent>

    fun shutdown()

    fun isRunning(): Boolean

    fun loginPassword(accountId: String, password: String): FfiLoginResult

    fun autoLogin(): FfiLoginResult

    fun register(
        password: String,
        nickname: String?,
        inviteCode: String?,
    ): FfiAuthSession

    fun recover(recoverySeed: String, newPassword: String): FfiAuthSession

    fun logout()

    fun wipe()

    fun listDeviceRequests(): List<FfiPendingRequest>

    fun approveDeviceRequest(requestId: String)

    fun rejectDeviceRequest(requestId: String)

    fun listDevices(): List<FfiDeviceInfo>

    fun revokeDevice(deviceId: String)

    /** 删除已吊销设备（M4 §3.1；`POST /auth/devices/{deviceId}/purge`）；成功后由宿主刷新 `listDevices`。 */
    fun purgeDevice(deviceId: String)

    /**
     * 重命名当前设备（`PATCH /auth/devices/{deviceId}`；仅当前设备可改名，其它设备服务端返回
     * `forbidden_device`）；返回服务端回填的 `FfiDeviceInfo`。
     */
    fun renameDevice(deviceId: String, name: String): FfiDeviceInfo

    /** 更新本人资料（FFI interface 10）；返回服务端回填的账号资料。 */
    fun updateProfile(nickname: String?, avatar: String?): FfiAccountInfo

    fun beginDeviceEnrollment(accountId: String, password: String): FfiNewDeviceEnrollment

    fun pollDeviceEnrollment(requestId: String): FfiNewDeviceEnrollment

    fun completeDeviceEnrollment(requestId: String): FfiAuthSession

    fun cancelDeviceEnrollment(requestId: String)

    // ---- 阶段 B ----
    fun refreshSync(): Long

    fun refreshConversations(limit: UInt): List<FfiConversationSummary>

    fun conversations(limit: UInt): List<FfiConversationSummary>

    fun conversationsIncludingHidden(limit: UInt): List<FfiConversationSummary>

    fun hideConversation(conversationId: String, atMs: Long)

    fun unhideConversation(conversationId: String)

    /** FFI19 本地 pin setter（成功 core 发 ConversationPreferenceChanged → ConversationsChanged）。 */
    fun setConversationPinned(conversationId: String, pinned: Boolean, atMs: Long)

    /** FFI19 本地 mute setter（成功 core 发 ConversationPreferenceChanged → ConversationsChanged）。 */
    fun setConversationMuted(conversationId: String, muted: Boolean)

    /**
     * FFI19 **sync** 只读 target context（core 短锁→锁外 before/after 两段网络→短锁 finish）。
     * Kotlin 调用方不得占 ffiGate；走独立 messageContextGate + IO dispatcher 的无门路径。
     */
    fun readMessageContext(
        conversationId: String,
        targetMessageId: String,
        targetSeq: Long,
        limit: UInt,
    ): FfiMessageContextWindow

    fun clearConversationMessages(conversationId: String): UInt

    fun clearAllConversationMessages(): UInt

    fun messagesLatest(conversationId: String, limit: UInt): FfiMessagePage

    fun messagesBefore(conversationId: String, beforeSeq: Long, limit: UInt): FfiMessagePage

    // ---- Sync window / warm-start（FFI interface 12）----

    /** 读取 core 持久化的待 warm-start 列表（仅 warm_pending；同步、纯本地）。 */
    fun pendingWarmStarts(): List<FfiPendingWarm>

    /** 对一个 warm_pending 会话做最新窗口回源；结果 stale 时 core 不写窗口。 */
    fun warmStartConversation(conversationId: String): FfiWarmStartOutcome

    /** 显式远端更早历史回源（GET messages?beforeSeq，不改 recv/synced/read）。 */
    fun loadOlderMessages(conversationId: String, beforeSeq: Long, limit: UInt): FfiOlderHistoryOutcome

    fun sendText(
        conversationId: String,
        text: String,
        clientMsgId: String,
        replyToMessageId: String?,
    ): FfiMessage

    fun retrySend(clientMsgId: String): FfiMessage

    fun markRead(conversationId: String, readSeq: Long)

    fun setTyping(conversationId: String, typing: Boolean)

    // ---- M3 附件（11-M2收尾与M3契约 §ATT-1；FFI interface=4）----
    /**
     * 下载 `GET /attachments/{fileId}` 并原子写入 `destPath`，返回写入字节数。
     *
     * - 仅接受 32 位小写 hex `fileId`（core 校验；非法 → `Protocol 400 invalid_request`）；
     * - `destPath` 的父目录必须已存在（FFI 不创建/不解释目录）；失败不留半成品；
     * - 401 → `FfiException.AuthRequired`（core 已清 token/停同步/发事件）；
     *   404 → `Protocol`；IO 失败 → `Local(STORAGE)`；不新增错误变体。
     * - 同步调用，但**不占 Kotlin `ffiGate`**，core 侧 I/O 期间也不持 `Mutex<Core>`（M4 §2.2）；
     *   下载挂起期间其它 FFI 命令/`pollEvents` 可并发执行。代次已变时 core 返回
     *   `FfiException.Cancelled`（或丢弃旧结果，不提交目标文件）。
     */
    fun downloadAttachmentToPath(fileId: String, destPath: String): Long

    // ---- 附件进度/取消（FFI interface 9）----
    /**
     * 开始一次可取消的附件下载并立即返回句柄（前置校验与 [downloadAttachmentToPath] 相同）。
     *
     * FFI 侧网络/等待不持 `Mutex<Core>`，但 `waitResult()` 会阻塞调用线程；调用方（[UniffiPodCoreClient]）
     * 在独立 IO 线程等待（不再有 Kotlin downloadGate 串行），不占 `ffiGate`。返回的句柄不把 FFI 类型
     * 暴露给上层（由 [UniffiPodCoreClient] 包装成 bridge 的 `AttachmentDownload`）。旧接口=ChatAttach+Explicit。
     */
    fun startAttachmentDownloadToPath(fileId: String, destPath: String): FfiAttachmentDownloadHandle

    /**
     * FFI interface 16：带调度类与来源的下载订阅入口。
     *
     * 只做 core scheduler 的 subscribe（不等待网络；auto deferred 仍返回句柄）；
     * 显式队列满/auto deferred 溢出 → `FfiException.Backpressure`。
     * 旧 [startAttachmentDownloadToPath] 等价于 `CHAT_ATTACH + EXPLICIT`。
     */
    fun startAttachmentDownloadWithClass(
        fileId: String,
        destPath: String,
        downloadClass: FfiDownloadClass,
        downloadOrigin: FfiDownloadOrigin,
    ): FfiAttachmentDownloadHandle

    // ---- H1 同步维护调度（FFI interface 17）----
    // 全部 bridge DTO；生成 FfiSync* 类型只在 UniffiFfiGateway 内部转换。
    fun syncSchedulerEnqueueBackfill(conversationId: String, afterSeq: Long, untilSeq: Long)
    fun syncSchedulerUpdateWarmCandidates(candidates: List<PendingWarm>)
    fun syncSchedulerHintWarmStart(conversationId: String, foreground: Boolean)
    fun syncSchedulerOnTrigger(trigger: SyncSchedulerTrigger)
    fun syncSchedulerNext(nowMs: Long): SyncSchedulerPoll
    fun syncSchedulerReportBackfill(
        jobId: Long,
        nowMs: Long,
        result: BackfillResult,
    ): List<SyncSchedulerEffect>
    fun syncSchedulerReportBackfillError(
        jobId: Long,
        nowMs: Long,
        failure: SyncFailureFacts,
    ): List<SyncSchedulerEffect>
    fun syncSchedulerReportWarm(
        jobId: Long,
        nowMs: Long,
        result: WarmStartOutcome,
    ): List<SyncSchedulerEffect>
    fun syncSchedulerReportWarmError(
        jobId: Long,
        nowMs: Long,
        failure: SyncFailureFacts,
    ): List<SyncSchedulerEffect>
    fun syncSchedulerReset()

    // ---- Backfill（10-Backfill 契约 §4/§5；FFI interface=3）----
    /**
     * 补拉 `(afterSeq, untilSeq]` 的消息缺口；单次内部最多 10 页。
     *
     * 失败抛 `FfiException`（401 → `AuthRequired`；404/400 非重试；Transport/5xx/429 →
     * 由 host 重试；core 不为此发 `Event::Error`）。**调用期间占 `ffiGate`/`Mutex<Core>`**，
     * 事件泵会延迟到调用结束（契约接受）。
     */
    fun backfillConversation(
        conversationId: String,
        afterSeq: Long,
        untilSeq: Long,
        limit: UInt,
    ): BackfillResult

    // ---- 阶段 C ----
    fun listAgents(): List<FfiAgentSummary>

    fun createAgent(name: String, visibility: String): FfiAgentSummary

    fun updateAgent(agentId: String, name: String?, avatar: String?, visibility: String?): FfiAgentSummary

    /** 删除联系人（M4 §3.2：仅软删 agent，不 detach、不删本地会话/消息）；成功不发事件。 */
    fun deleteAgent(agentId: String)

    fun ensureDmAgentConversation(agentId: String): String

    // ---- 群聊一期（FFI interface 13）----
    fun createGroup(
        name: String,
        agentIds: List<String>,
        settings: FfiGroupSettingsPatch?,
    ): FfiConversationSummary

    fun renameGroup(groupId: String, name: String): FfiConversationSummary

    fun updateGroupSettings(groupId: String, patch: FfiGroupSettingsPatch): FfiGroupSettings

    fun addGroupAgent(groupId: String, agentId: String): FfiConversationSummary

    fun removeGroupMember(groupId: String, memberKind: String, memberId: String): FfiConversationSummary

    fun dissolveGroup(groupId: String)

    fun listMoments(limit: UInt, cursor: String?): FfiMomentPage

    fun createMoment(text: String, agentId: String?): FfiMoment

    fun updateMoment(momentId: String, text: String): FfiMoment

    fun deleteMoment(momentId: String)

    // ---- 附件上传（FFI interface 14）；高层的待发区/调度接入由 T6 继续 ----
    fun startAttachmentUploads(
        requests: List<FfiAttachmentUploadRequest>,
    ): List<FfiAttachmentUploadView> =
        throw UnsupportedOperationException("FFI14 upload bridge not implemented in this gateway")

    fun cancelAttachmentUpload(uploadId: ULong): Unit =
        throw UnsupportedOperationException("FFI14 upload bridge not implemented in this gateway")

    fun releaseAttachmentUploadDrafts(conversationId: String, uploadIds: List<ULong>): Unit =
        throw UnsupportedOperationException("FFI14 upload bridge not implemented in this gateway")

    fun retryAttachmentUpload(uploadId: ULong): FfiAttachmentUploadView =
        throw UnsupportedOperationException("FFI14 upload bridge not implemented in this gateway")

    fun sendTextWithAttachments(
        conversationId: String,
        text: String,
        clientMsgId: String,
        replyToMessageId: String?,
        attachments: List<com.pod.core.FfiAttachmentInfo>,
    ): FfiMessage = throw UnsupportedOperationException("FFI14 upload bridge not implemented in this gateway")

    fun attachmentLimits(): FfiAttachmentLimits =
        throw UnsupportedOperationException("FFI14 upload bridge not implemented in this gateway")

    fun refreshAttachmentLimits(): FfiAttachmentLimits =
        throw UnsupportedOperationException("FFI14 upload bridge not implemented in this gateway")

    fun attachmentUsage(): FfiAttachmentUsage =
        throw UnsupportedOperationException("FFI14 upload bridge not implemented in this gateway")

    fun refreshAttachmentUsage(): FfiAttachmentUsage =
        throw UnsupportedOperationException("FFI14 upload bridge not implemented in this gateway")

    // ---- 服务器附件清理（FFI interface 15，additive） ----
    fun attachmentCleanupPreview(): FfiAttachmentCleanupPreview =
        throw UnsupportedOperationException("FFI15 cleanup bridge not implemented in this gateway")

    fun cleanupAttachments(scope: String): FfiAttachmentCleanupResult =
        throw UnsupportedOperationException("FFI15 cleanup bridge not implemented in this gateway")

    // ---- H2 / FFI18 NotificationGate ----
    fun notificationDispatch(
        input: NotificationGateInput,
        host: NotificationGateHost,
        nowMs: Long,
    ): NotificationGateAction

    /** 释放 native 句柄（`FfiCore.destroy()`）；只由 [`UniffiPodCoreClient.stop`] 调用。 */
    fun destroy()
}

/**
 * 清空本机身份材料（`filesDir/identity/` 的 keys/secrets；`wipe()` 成功后调用）。
 *
 * 由 `platform.AndroidKeyStore.clearAll()` 实现；`wipe()` 之后 core 已清已知 key/token，
 * 这里兜底清残留旧 key / pending key / secret。失败由客户端记录，不阻断 wipe。
 */
fun interface LocalIdentityCleaner {
    fun clearAll()
}
