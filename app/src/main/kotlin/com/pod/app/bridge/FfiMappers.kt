package com.pod.app.bridge

import com.pod.core.FfiAccountInfo
import com.pod.core.FfiAgentSummary
import com.pod.core.FfiAttachmentInfo
import com.pod.core.FfiAuthSession
import com.pod.core.FfiConversationMember
import com.pod.core.FfiConversationSummary
import com.pod.core.FfiDeviceInfo
import com.pod.core.FfiEvent
import com.pod.core.FfiException
import com.pod.core.FfiLocalErrorKind
import com.pod.core.FfiLoginResult
import com.pod.core.FfiMemberRef
import com.pod.core.FfiMessage
import com.pod.core.FfiMessagePage
import com.pod.core.FfiMessageSender
import com.pod.core.FfiMoment
import com.pod.core.FfiMomentAuthor
import com.pod.core.FfiMomentPage
import com.pod.core.FfiNewDeviceEnrollment
import com.pod.core.FfiPendingRequest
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

fun FfiConversationMember.toBridge(): ConversationMember = ConversationMember(
    kind = parseMemberKind(kind),
    id = id,
    role = parseMemberRole(role),
    displayName = displayName,
    avatar = avatar?.takeIf { it.isNotBlank() },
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
