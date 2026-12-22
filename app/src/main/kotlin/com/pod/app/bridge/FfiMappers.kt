package com.pod.app.bridge

import com.pod.core.FfiAccountInfo
import com.pod.core.FfiAgentSummary
import com.pod.core.FfiAttachmentCleanupBucket
import com.pod.core.FfiAttachmentCleanupPreview
import com.pod.core.FfiAttachmentCleanupResult
import com.pod.core.FfiAttachmentInfo
import com.pod.core.FfiAttachmentLimits
import com.pod.core.FfiAttachmentUploadError
import com.pod.core.FfiBackfillResult
import com.pod.core.FfiAttachmentUploadRequest
import com.pod.core.FfiAttachmentUploadView
import com.pod.core.FfiAttachmentUsage
import com.pod.core.FfiAuthSession
import com.pod.core.FfiConversationMember
import com.pod.core.FfiConversationSummary
import com.pod.core.FfiDeviceInfo
import com.pod.core.FfiDownloadClass
import com.pod.core.FfiDownloadOrigin
import com.pod.core.FfiEvent
import com.pod.core.FfiException
import com.pod.core.FfiGroupSettings
import com.pod.core.FfiGroupSettingsPatch
import com.pod.core.FfiLocalErrorKind
import com.pod.core.FfiLoginResult
import com.pod.core.FfiMemberRef
import com.pod.core.FfiContextMessage
import com.pod.core.FfiMessage
import com.pod.core.FfiMessageContextWindow
import com.pod.core.FfiMessagePage
import com.pod.core.FfiMessageSender
import com.pod.core.FfiMoment
import com.pod.core.FfiMomentAuthor
import com.pod.core.FfiMomentPage
import com.pod.core.FfiNewDeviceEnrollment
import com.pod.core.FfiOlderHistoryOutcome
import com.pod.core.FfiPendingRequest
import com.pod.core.FfiPendingWarm
import com.pod.core.FfiWarmStartOutcome
import com.pod.core.FfiBackfillDeferReason
import com.pod.core.FfiBackfillFailReason
import com.pod.core.FfiNotificationAction
import com.pod.core.FfiNotificationContent
import com.pod.core.FfiNotificationConversation
import com.pod.core.FfiNotificationHost
import com.pod.core.FfiNotificationInput
import com.pod.core.FfiSyncAction
import com.pod.core.FfiSyncEffect
import com.pod.core.FfiSyncFailure
import com.pod.core.FfiSyncFailureKind
import com.pod.core.FfiSyncJobKind
import com.pod.core.FfiSyncPoll
import com.pod.core.FfiSyncTrigger
import com.pod.core.FfiStoredIdentity
import com.pod.core.FfiSyncPhase

/**
 * FFI 生成类型 ↔ bridge 模型 / [CoreFailure] 的纯映射（不触发 native；JVM 单测覆盖）。
 *
 * 约定（ffi-contract §4.4.2/§4.5）：
 * - 异常 1:1 映射，保留 `code/status/retryable/details`；未知 `Transport.kind` 兜底 `CONNECT`；
 * - 线上可扩展枚举串遇未知值：写诊断并回退到安全默认（替代方案 `UNKNOWN` 枚举留 M3）；
 * - 不在此处记录/传播 token、恢复种子、密码、消息正文。
 */

/** `FfiStoredIdentity` 的 bridge 内部投影（诊断/换服短路/自动登录防误判；不含机密）。 */
data class StoredIdentity(
    val accountId: String,
    val deviceId: String,
    val keyId: String,
    val serverOrigin: String?,
)

/** 服务端地址归一：与 core `normalize_base_url` 一致（trim + 去尾 `/`）。 */
fun normalizeServerUrl(raw: String): String = raw.trim().trimEnd('/')

/**
 * 比较两个 server origin/base URL 是否指向同一地址（忽略大小写与尾斜杠）。
 *
 * 只用于 Kotlin 侧换服短路/自动登录门禁；core 的 `meta.serverOrigin` 校验仍是权威兜底。
 */
fun sameServerOrigin(a: String?, b: String?): Boolean {
    if (a.isNullOrBlank() || b.isNullOrBlank()) return false
    return normalizeServerUrl(a).equals(normalizeServerUrl(b), ignoreCase = true)
}

// ---------------------------------------------------------------------------
// 错误映射
// ---------------------------------------------------------------------------

/** 未知 `Transport.kind` 的安全兜底（ffi-contract §4.3）；不新增枚举值，避免 UI `when` 扩散。 */
fun transportKindOrFallback(wire: String): TransportKind =
    when (wire) {
        "connect" -> TransportKind.CONNECT
        "timeout" -> TransportKind.TIMEOUT
        "http" -> TransportKind.HTTP
        "sse" -> TransportKind.SSE
        "decode" -> TransportKind.DECODE
        "cancelled" -> TransportKind.CANCELLED
        else -> {
            BridgeLog.warn("mapper", "unknown transport kind=${wire.take(32)} -> CONNECT")
            TransportKind.CONNECT
        }
    }

/** `FfiException → CoreFailure`（9 变体穷尽；字段原样保留）。 */
fun FfiException.toCoreFailure(): CoreFailure = when (this) {
    is FfiException.NotReady -> CoreFailure.NotReady(reason)
    is FfiException.Cancelled -> CoreFailure.Cancelled
    is FfiException.Backpressure -> CoreFailure.Backpressure(reason)
    is FfiException.Local -> CoreFailure.Local(kind.toBridge(), detail)
    is FfiException.Protocol -> CoreFailure.Protocol(
        code = code,
        httpStatus = status,
        serverMessage = serverMessage,
        retryable = retryable,
        details = details,
    )
    is FfiException.Transport -> CoreFailure.Transport(
        kind = transportKindOrFallback(kind),
        detail = detail,
        retryable = retryable,
    )
    is FfiException.VersionMismatch -> CoreFailure.VersionMismatch(
        expected = expected.toInt(),
        got = got.toInt(),
    )
    is FfiException.AuthRequired -> CoreFailure.AuthRequired(reason)
    is FfiException.Internal -> CoreFailure.Internal(incidentId)
}

fun FfiLocalErrorKind.toBridge(): LocalFailureKind = when (this) {
    FfiLocalErrorKind.CONFIG -> LocalFailureKind.CONFIG
    FfiLocalErrorKind.STORAGE -> LocalFailureKind.STORAGE
    FfiLocalErrorKind.CRYPTO -> LocalFailureKind.CRYPTO
}

fun FfiSyncPhase.toBridge(): ConnectionPhase = when (this) {
    FfiSyncPhase.OFFLINE -> ConnectionPhase.OFFLINE
    FfiSyncPhase.CONNECTING -> ConnectionPhase.CONNECTING
    FfiSyncPhase.HANDSHAKING -> ConnectionPhase.HANDSHAKING
    FfiSyncPhase.CATCHING_UP -> ConnectionPhase.CATCHING_UP
    FfiSyncPhase.ONLINE -> ConnectionPhase.ONLINE
    FfiSyncPhase.BACKOFF -> ConnectionPhase.BACKOFF
    FfiSyncPhase.DEGRADED -> ConnectionPhase.DEGRADED
    FfiSyncPhase.TERMINAL -> ConnectionPhase.TERMINAL
}

// ---------------------------------------------------------------------------
// 认证 / 设备 / 入网
// ---------------------------------------------------------------------------

fun FfiAccountInfo.toBridge(): AccountInfo = AccountInfo(
    accountId = accountId,
    nickname = nickname,
    avatar = avatar?.takeIf { it.isNotBlank() },
)

/**
 * 认证结果映射。恢复种子由 FFI 返回 26 字符小写 canonical；Kotlin 统一 `.uppercase()`
 * 以对齐 Fake/现有 UI 展示；`recover` 输入由 core 归一化。
 */
fun FfiAuthSession.toBridge(): AuthSession = AuthSession(
    account = account.toBridge(),
    deviceId = deviceId,
    recoverySeed = recoverySeed?.takeIf { it.isNotEmpty() }?.uppercase(),
)

/** `FfiLoginResult` 只有两态；`LoginResult.PendingApproval` 在真实 core 永不产生（D5）。 */
fun FfiLoginResult.toBridge(): LoginResult = when (this) {
    is FfiLoginResult.Authenticated -> LoginResult.Authenticated(session.toBridge())
    FfiLoginResult.DeviceNotRegistered -> LoginResult.DeviceNotRegistered
}

fun FfiStoredIdentity.toBridge(): StoredIdentity = StoredIdentity(
    accountId = accountId,
    deviceId = deviceId,
    keyId = keyId,
    serverOrigin = serverOrigin?.takeIf { it.isNotBlank() },
)

fun FfiDeviceInfo.toBridge(): DeviceInfo = DeviceInfo(
    deviceId = deviceId,
    name = name,
    platform = platform,
    roles = roles,
    fingerprint = fingerprint,
    createdAt = createdAt,
    lastSeenAt = lastSeenAt,
    revokedAt = revokedAt,
    current = current,
)

fun FfiPendingRequest.toBridge(): PendingRequest = PendingRequest(
    requestId = requestId,
    state = state,
    deviceId = deviceId,
    deviceName = deviceName,
    platform = platform,
    fingerprint = fingerprint,
    roles = roles,
    createdAt = createdAt,
    expiresAt = expiresAt,
)

/**
 * `FfiEvent.DeviceRequest → CoreEvent.DeviceRequest`（纯映射；字段原样保留，含未知 `event`/`state` 串）。
 *
 * 不解析/校验 `newDevicePubkey`（公开值）与 `fingerprint`（由 UI 做本地核对）。
 */
fun FfiEvent.DeviceRequest.toBridge(): CoreEvent.DeviceRequest = CoreEvent.DeviceRequest(
    event = event,
    requestId = requestId,
    state = state,
    deviceId = deviceId,
    newDevicePubkey = newDevicePubkey,
    fingerprint = fingerprint,
    roles = roles,
    expiresAt = expiresAt,
    serverTime = serverTime,
)

fun FfiNewDeviceEnrollment.toBridge(): NewDeviceEnrollment = NewDeviceEnrollment(
    requestId = requestId,
    deviceId = deviceId,
    deviceName = deviceName,
    fingerprint = fingerprint,
    state = state,
    createdAt = createdAt,
    expiresAt = expiresAt,
)

// ---------------------------------------------------------------------------
// 会话 / 消息（B）
// ---------------------------------------------------------------------------

private fun parseConversationType(wire: String): ConversationType =
    when (wire) {
        "dm_user" -> ConversationType.DM_USER
        "dm_agent" -> ConversationType.DM_AGENT
        "group" -> ConversationType.GROUP
        else -> {
            BridgeLog.warn("mapper", "unknown conversationType=${wire.take(32)} -> GROUP")
            ConversationType.GROUP
        }
    }

private fun parseMemberKind(wire: String): MemberKind =
    when (wire) {
        "account" -> MemberKind.ACCOUNT
        "agent" -> MemberKind.AGENT
        else -> {
            BridgeLog.warn("mapper", "unknown member kind=${wire.take(32)} -> ACCOUNT")
            MemberKind.ACCOUNT
        }
    }

private fun parseMemberRole(wire: String): MemberRole =
    when (wire) {
        "owner" -> MemberRole.OWNER
        "admin" -> MemberRole.ADMIN
        "member" -> MemberRole.MEMBER
        else -> {
            BridgeLog.warn("mapper", "unknown member role=${wire.take(32)} -> MEMBER")
            MemberRole.MEMBER
        }
    }

private fun parseSenderKind(wire: String): SenderKind =
    when (wire) {
        "account" -> SenderKind.ACCOUNT
        "agent" -> SenderKind.AGENT
        "system" -> SenderKind.SYSTEM
        else -> {
            BridgeLog.warn("mapper", "unknown sender kind=${wire.take(32)} -> ACCOUNT")
            SenderKind.ACCOUNT
        }
    }

private fun parseMessageState(wire: String): MessageState =
    when (wire) {
        "synced" -> MessageState.SYNCED
        "pending" -> MessageState.PENDING
        "failed" -> MessageState.FAILED
        "abandoned" -> MessageState.ABANDONED
        else -> {
            BridgeLog.warn("mapper", "unknown message state=${wire.take(32)} -> PENDING")
            MessageState.PENDING
        }
    }


fun FfiAttachmentInfo.toBridge(): AttachmentInfo = AttachmentInfo(
    fileId = fileId,
    kind = kind,
    name = name,
    mime = mime,
    size = size,
    durationMs = durationMs,
)

/** sendTextWithAttachments 只接受来自 Ready 上传 200 的附件快照；这里原样转换为 FFI 输入。 */
fun AttachmentInfo.toFfi(): FfiAttachmentInfo = FfiAttachmentInfo(
    fileId = fileId,
    kind = kind,
    name = name,
    mime = mime,
    size = size,
    durationMs = durationMs,
)

fun FfiAttachmentUploadError.toBridge(): AttachmentUploadError = AttachmentUploadError(
    code = code,
    message = message,
    retryable = retryable,
    retryAfterMs = retryAfterMs,
)

fun FfiAttachmentUploadView.toBridge(): AttachmentUploadView = AttachmentUploadView(
    uploadId = uploadId.toLong(),
    conversationId = conversationId,
    state = AttachmentUploadState.fromWire(state),
    bytesSent = bytesSent.toLong(),
    totalBytes = totalBytes.toLong(),
    attachment = attachment?.toBridge(),
    expiresAtMs = expiresAtMs,
    error = error?.toBridge(),
    attempt = attempt.toInt(),
)

fun AttachmentUploadRequest.toFfi(): FfiAttachmentUploadRequest = FfiAttachmentUploadRequest(
    conversationId = conversationId,
    sourcePath = sourcePath,
    displayName = displayName,
    declaredSize = declaredSize?.takeIf { it >= 0L }?.toULong(),
)

fun FfiAttachmentLimits.toBridge(): AttachmentLimits = AttachmentLimits(
    fileMaxBytes = fileMaxBytes.toLong(),
    attachmentQuotaBytes = attachmentQuotaBytes.toLong(),
    attachmentPendingTtlMs = attachmentPendingTtlMs.toLong(),
    maxAttachmentsPerMessage = maxAttachmentsPerMessage.toInt(),
    fromServer = fromServer,
)

fun FfiAttachmentUsage.toBridge(): AttachmentUsage = AttachmentUsage(
    usedBytes = usedBytes,
    quotaBytes = quotaBytes,
    fileCount = fileCount,
)

/** FFI u64 → 显示/计数 Long 的安全饱和转换（配额字节/文件数不会超过 Long.MAX）。 */
private fun ULong.toBridgeLong(): Long = if (this > Long.MAX_VALUE.toULong()) Long.MAX_VALUE else toLong()

fun FfiAttachmentCleanupBucket.toBridge(): AttachmentCleanupBucket = AttachmentCleanupBucket(
    scope = scope,
    fileCount = fileCount.toBridgeLong(),
    bytes = bytes.toBridgeLong(),
)

fun FfiAttachmentCleanupPreview.toBridge(): AttachmentCleanupPreview = AttachmentCleanupPreview(
    cutoffAt = cutoffAt,
    buckets = buckets.map { it.toBridge() },
    usage = usage.toBridge(),
)

fun FfiAttachmentCleanupResult.toBridge(): AttachmentCleanupResult = AttachmentCleanupResult(
    scope = scope,
    removedFiles = removedFiles.toBridgeLong(),
    removedBytes = removedBytes.toBridgeLong(),
    usage = usage.toBridge(),
)

fun FfiMemberRef.toBridge(): MemberRef = MemberRef(
    kind = parseMemberKind(kind),
    id = id,
    displayName = name,
)

fun FfiMessageSender.toBridge(): MessageSender = MessageSender(
    kind = parseSenderKind(kind),
    id = id,
    displayName = name,
)

fun FfiMessage.toBridge(): Message = Message(
    rowId = rowId,
    conversationId = conversationId,
    messageId = messageId,
    clientMsgId = clientMsgId,
    seq = seq,
    atMs = atMs,
    sender = sender.toBridge(),
    text = text,
    state = parseMessageState(state),
    isMine = isMine,
    attachments = attachments.map { it.toBridge() },
    mentions = mentions.map { it.toBridge() },
    replyToId = replyToId,
    replyToSeq = replyToSeq,
)

fun FfiContextMessage.toBridge(): ContextMessage = ContextMessage(
    messageId = messageId,
    conversationId = conversationId,
    seq = seq,
    atMs = atMs,
    sender = sender.toBridge(),
    text = text,
    attachments = attachments.map { it.toBridge() },
    mentions = mentions.map { it.toBridge() },
    isMine = isMine,
    replyToId = replyToId,
    replyToSeq = replyToSeq,
)

fun FfiMessageContextWindow.toBridge(): MessageContextWindow = MessageContextWindow(
    messages = messages.map { it.toBridge() },
    targetFound = targetFound,
    afterLoaded = afterLoaded,
    afterErrorCode = afterErrorCode,
)

private fun Long.toIntClamped(): Int =
    when {
        this <= 0L -> 0
        this >= Int.MAX_VALUE.toLong() -> Int.MAX_VALUE
        else -> toInt()
    }

fun FfiMessagePage.toBridge(): MessagePage = MessagePage(
    messages = messages.map { it.toBridge() },
    hasMore = hasMore,
    headSeq = headSeq,
    tailSeq = tailSeq,
    lastSeq = lastSeq,
    localFloorSeq = localFloorSeq,
)

fun FfiPendingWarm.toBridge(): PendingWarm = PendingWarm(
    conversationId = conversationId,
    targetSeq = targetSeq,
    generation = generation,
    serverRetainedFromSeq = serverRetainedFromSeq,
    remoteHasMore = remoteHasMore,
    updatedAt = updatedAt,
)

fun FfiWarmStartOutcome.toBridge(): WarmStartOutcome = WarmStartOutcome(
    conversationId = conversationId,
    fetched = fetched.toInt(),
    applied = applied.toInt(),
    headSeq = headSeq,
    lastSeq = lastSeq,
    recvSeq = recvSeq,
    syncedSeq = syncedSeq,
    localFloorSeq = localFloorSeq,
    stale = stale,
)

fun FfiOlderHistoryOutcome.toBridge(): OlderHistoryOutcome = OlderHistoryOutcome(
    conversationId = conversationId,
    fetched = fetched.toInt(),
    applied = applied.toInt(),
    headSeq = headSeq,
    tailSeq = tailSeq,
    localFloorSeq = localFloorSeq,
    serverHasMore = serverHasMore,
    retainedFromSeq = retainedFromSeq,
)

fun FfiConversationMember.toBridge(): ConversationMember = ConversationMember(
    kind = parseMemberKind(kind),
    id = id,
    role = parseMemberRole(role),
    displayName = displayName,
    avatar = avatar?.takeIf { it.isNotBlank() },
    joinedAt = joinedAt,
)

fun FfiConversationSummary.toBridge(): ConversationSummary = ConversationSummary(
    conversationId = conversationId,
    type = parseConversationType(conversationType),
    title = title,
    avatar = avatar?.takeIf { it.isNotBlank() },
    lastSeq = lastSeq,
    readSeq = readSeq,
    unreadCount = unreadCount.toIntClamped(),
    lastPreview = lastPreview,
    lastMessageAt = lastMessageAt,
    draftText = draftText,
    muted = muted,
    pinnedAt = pinnedAt,
    updatedAt = updatedAt,
    members = members.map { it.toBridge() },
    settings = settings?.toBridge(),
)

/** 群设置快照的 FFI → bridge 映射（仅 group 的摘要带 settings）。 */
fun FfiGroupSettings.toBridge(): GroupSettings = GroupSettings(
    userInvitePolicy = userInvitePolicy,
    agentInviteEnabled = agentInviteEnabled,
    maxMembers = maxMembers,
)

/** 群设置 patch 的 bridge → FFI 映射：null 保持 null（FFI 序列化时为 None skip）。 */
fun GroupSettingsPatch.toFfi(): FfiGroupSettingsPatch = FfiGroupSettingsPatch(
    userInvitePolicy = userInvitePolicy,
    agentInviteEnabled = agentInviteEnabled,
)

// ---------------------------------------------------------------------------
// 联系人 / 动态（C）
// ---------------------------------------------------------------------------

private fun parseAttachState(wire: String): AgentAttachState =
    when (wire) {
        "attached_online" -> AgentAttachState.ATTACHED_ONLINE
        "attached_offline" -> AgentAttachState.ATTACHED_OFFLINE
        "detached" -> AgentAttachState.DETACHED
        else -> {
            BridgeLog.warn("mapper", "unknown attach_state=${wire.take(32)} -> DETACHED")
            AgentAttachState.DETACHED
        }
    }

private fun parseMomentAuthorKind(wire: String): MomentAuthorKind =
    when (wire) {
        "account" -> MomentAuthorKind.ACCOUNT
        "agent" -> MomentAuthorKind.AGENT
        else -> {
            BridgeLog.warn("mapper", "unknown moment author kind=${wire.take(32)} -> ACCOUNT")
            MomentAuthorKind.ACCOUNT
        }
    }

fun FfiAgentSummary.toBridge(): AgentSummary = AgentSummary(
    agentId = agentId,
    name = name,
    avatar = avatar?.takeIf { it.isNotBlank() },
    visibility = visibility,
    attachState = parseAttachState(attachState),
    harnessId = harnessId,
    conversationId = conversationId,
)

fun FfiMomentAuthor.toBridge(): MomentAuthor = MomentAuthor(
    kind = parseMomentAuthorKind(kind),
    id = id,
    name = name,
    avatar = avatar?.takeIf { it.isNotBlank() },
)

fun FfiMoment.toBridge(): Moment = Moment(
    momentId = momentId,
    author = author.toBridge(),
    text = text,
    createdAt = createdAt,
    visibility = visibility,
    attachments = attachments.map { it.toBridge() },
)

fun FfiMomentPage.toBridge(): MomentPage = MomentPage(
    items = items.map { it.toBridge() },
    hasMore = hasMore,
    cursor = cursor,
)

/** bridge 下载调度枚举 → FFI16 生成 enum（仅在 bridge 层出现 com.pod.core 类型）。 */
internal fun AttachmentDownloadClass.toFfi(): FfiDownloadClass = when (this) {
    AttachmentDownloadClass.INTERACTIVE -> FfiDownloadClass.INTERACTIVE
    AttachmentDownloadClass.CHAT_ATTACH -> FfiDownloadClass.CHAT_ATTACH
    AttachmentDownloadClass.DRIVE_BULK -> FfiDownloadClass.DRIVE_BULK
}

internal fun AttachmentDownloadOrigin.toFfi(): FfiDownloadOrigin = when (this) {
    AttachmentDownloadOrigin.EXPLICIT -> FfiDownloadOrigin.EXPLICIT
    AttachmentDownloadOrigin.AUTO_PREFETCH -> FfiDownloadOrigin.AUTO_PREFETCH
}

/** H1 / FFI17 report 反向映射：bridge BackfillResult → 生成 FfiBackfillResult。 */
fun BackfillResult.toFfiBackfillResult(): FfiBackfillResult = FfiBackfillResult(
    fetched = fetched.toUInt(),
    applied = applied.toUInt(),
    lastSeq = lastSeq,
    complete = complete,
)

/** H1 / FFI17 report 反向映射：保留 lastSeq（crop）与 stale。 */
fun WarmStartOutcome.toFfiWarmStartOutcome(): FfiWarmStartOutcome = FfiWarmStartOutcome(
    conversationId = conversationId,
    fetched = fetched.toUInt(),
    applied = applied.toUInt(),
    headSeq = headSeq,
    lastSeq = lastSeq,
    recvSeq = recvSeq,
    syncedSeq = syncedSeq,
    localFloorSeq = localFloorSeq,
    stale = stale,
)

fun PendingWarm.toFfiPendingWarm(): FfiPendingWarm = FfiPendingWarm(
    conversationId = conversationId,
    targetSeq = targetSeq,
    generation = generation,
    serverRetainedFromSeq = serverRetainedFromSeq,
    remoteHasMore = remoteHasMore,
    updatedAt = updatedAt,
)

// ---- H1 / FFI17 sync maintenance scheduler mappings ----

fun FfiSyncAction.toBridge(): SyncSchedulerAction = SyncSchedulerAction(
    jobId = jobId.toLong(),
    kind = when (kind) {
        FfiSyncJobKind.BACKFILL -> SyncSchedulerKind.BACKFILL
        FfiSyncJobKind.WARM_START -> SyncSchedulerKind.WARM_START
    },
    conversationId = conversationId,
    afterSeq = afterSeq,
    untilSeq = untilSeq,
    limit = limit.toInt(),
    round = round.toInt(),
    attempt = attempt.toInt(),
    generation = generation,
)

fun FfiSyncPoll.toBridge(): SyncSchedulerPoll = SyncSchedulerPoll(
    action = action?.toBridge(),
    wakeAtMs = wakeAtMs?.toLong(),
)

fun FfiSyncEffect.toBridge(): SyncSchedulerEffect = when (this) {
    is FfiSyncEffect.BackfillCompleted -> SyncSchedulerEffect.BackfillCompleted(
        conversationId = conversationId,
        rounds = rounds.toInt(),
        fetched = fetched.toInt(),
        applied = applied.toInt(),
        lastSeq = lastSeq,
    )
    is FfiSyncEffect.BackfillDeferred -> SyncSchedulerEffect.BackfillDeferred(
        conversationId = conversationId,
        reason = when (reason) {
            FfiBackfillDeferReason.RETRY_EXHAUSTED -> SyncBackfillDeferReason.RETRY_EXHAUSTED
            FfiBackfillDeferReason.INCOMPLETE -> SyncBackfillDeferReason.INCOMPLETE
            FfiBackfillDeferReason.NO_PROGRESS -> SyncBackfillDeferReason.NO_PROGRESS
            FfiBackfillDeferReason.NOT_READY -> SyncBackfillDeferReason.NOT_READY
            FfiBackfillDeferReason.CANCELLED -> SyncBackfillDeferReason.CANCELLED
        },
        code = code,
    )
    is FfiSyncEffect.BackfillFailed -> SyncSchedulerEffect.BackfillFailed(
        conversationId = conversationId,
        reason = when (reason) {
            FfiBackfillFailReason.NOT_FOUND -> SyncBackfillFailReason.NOT_FOUND
            FfiBackfillFailReason.FATAL -> SyncBackfillFailReason.FATAL
        },
        code = code,
    )
    is FfiSyncEffect.WarmCompleted -> SyncSchedulerEffect.WarmCompleted(
        conversationId = conversationId,
        fetched = fetched.toInt(),
        applied = applied.toInt(),
        lastSeq = lastSeq,
    )
    is FfiSyncEffect.WarmStale -> SyncSchedulerEffect.WarmStale(
        conversationId = conversationId,
        generation = generation,
    )
    is FfiSyncEffect.WarmFailed -> SyncSchedulerEffect.WarmFailed(
        conversationId = conversationId,
        generation = generation,
        attempt = attempt.toInt(),
        retryAfterMs = retryAfterMs.toLong(),
        code = code,
    )
    is FfiSyncEffect.WarmTerminal -> SyncSchedulerEffect.WarmTerminal(
        conversationId = conversationId,
        generation = generation,
        code = code,
    )
    is FfiSyncEffect.AuthRequired -> SyncSchedulerEffect.AuthRequired(conversationId)
}

fun SyncSchedulerTrigger.toFfi(): FfiSyncTrigger = when (this) {
    SyncSchedulerTrigger.ONLINE -> FfiSyncTrigger.ONLINE
    SyncSchedulerTrigger.OFFLINE -> FfiSyncTrigger.OFFLINE
    SyncSchedulerTrigger.SYNC_STATE_CHANGED -> FfiSyncTrigger.SYNC_STATE_CHANGED
    SyncSchedulerTrigger.REFRESH_SUCCEEDED -> FfiSyncTrigger.REFRESH_SUCCEEDED
    SyncSchedulerTrigger.AUTH_SUCCEEDED -> FfiSyncTrigger.AUTH_SUCCEEDED
}

fun SyncFailureFacts.toFfi(): FfiSyncFailure = FfiSyncFailure(
    kind = when (kind) {
        SyncFailureKind.TRANSPORT -> FfiSyncFailureKind.TRANSPORT
        SyncFailureKind.PROTOCOL -> FfiSyncFailureKind.PROTOCOL
        SyncFailureKind.BACKPRESSURE -> FfiSyncFailureKind.BACKPRESSURE
        SyncFailureKind.AUTH_REQUIRED -> FfiSyncFailureKind.AUTH_REQUIRED
        SyncFailureKind.NOT_READY -> FfiSyncFailureKind.NOT_READY
        SyncFailureKind.CANCELLED -> FfiSyncFailureKind.CANCELLED
        SyncFailureKind.OTHER -> FfiSyncFailureKind.OTHER
    },
    httpStatus = httpStatus?.toUShort(),
    retryable = retryable,
    code = code,
)

// ---- H2 / FFI18 NotificationGate bridge ↔ generated mappings ----

fun NotificationGateConversation.toFfi(): FfiNotificationConversation = FfiNotificationConversation(
    isGroup = isGroup,
    title = title,
    unreadCount = unreadCount,
    muted = muted,
)

fun NotificationGateHost.toFfi(): FfiNotificationHost = FfiNotificationHost(
    authenticated = authenticated,
    notificationsEnabled = notificationsEnabled,
    systemEnabled = systemEnabled,
    appVisible = appVisible,
    activeConversationId = activeConversationId,
)

/** bridge Message → 生成 FfiMessage（NotificationGate 只读其资格/正文/附件字段；mentions 不参与 gate）。 */
fun Message.toFfiNotificationMessage(): FfiMessage = FfiMessage(
    rowId = rowId,
    conversationId = conversationId,
    messageId = messageId,
    clientMsgId = clientMsgId,
    seq = seq,
    atMs = atMs,
    sender = FfiMessageSender(kind = sender.kind.wire, id = sender.id, name = sender.displayName),
    text = text,
    state = state.wire,
    isMine = isMine,
    attachments = attachments.map { it.toFfi() },
    mentions = emptyList(),
    replyToId = replyToId,
    replyToSeq = replyToSeq,
)

fun NotificationGateInput.toFfi(): FfiNotificationInput = when (this) {
    is NotificationGateInput.MessageAppended -> FfiNotificationInput.MessageAppended(
        message = message.toFfiNotificationMessage(),
        replay = replay,
        conversation = conversation.toFfi(),
    )
    is NotificationGateInput.DeviceRequest -> FfiNotificationInput.DeviceRequest(
        event = event,
        requestId = requestId,
        serverTimeMs = serverTimeMs,
    )
    is NotificationGateInput.ReadUpdated -> FfiNotificationInput.ReadUpdated(
        conversationId = conversationId,
        readSeq = readSeq,
        peer = peer,
    )
    NotificationGateInput.Reset -> FfiNotificationInput.Reset
}

fun FfiNotificationContent.toBridge(): NotificationGateContent = NotificationGateContent(
    conversationId = conversationId,
    title = title,
    body = body,
    unreadCount = unreadCount,
    whenMs = whenMs,
)

fun FfiNotificationAction.toBridge(): NotificationGateAction = when (this) {
    is FfiNotificationAction.Show -> NotificationGateAction.Show(content.toBridge())
    is FfiNotificationAction.Cancel -> NotificationGateAction.Cancel(conversationId)
    FfiNotificationAction.None -> NotificationGateAction.None
}
