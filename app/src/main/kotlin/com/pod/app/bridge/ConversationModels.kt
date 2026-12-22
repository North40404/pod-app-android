package com.pod.app.bridge

/**
 * 会话类型（协议线上串 `dm_user` / `dm_agent` / `group`，v4 冻结三值）。
 *
 * UI 必须按 [type] 判定单聊/群，禁止按 `conversationId` 前缀猜（core 规则）。
 */
enum class ConversationType(val wire: String) {
    DM_USER("dm_user"),
    DM_AGENT("dm_agent"),
    GROUP("group"),
}

/** 会话成员/提及对象类型（协议 `account` / `agent`）。 */
enum class MemberKind(val wire: String) {
    ACCOUNT("account"),
    AGENT("agent"),
}

/** 消息发送者类型（协议 `account` / `agent` / `system`；只有 `account` 本人算「我」）。 */
enum class SenderKind(val wire: String) {
    ACCOUNT("account"),
    AGENT("agent"),
    SYSTEM("system"),
}

/** 群成员角色（协议 `owner` / `admin` / `member`）。 */
enum class MemberRole(val wire: String) {
    OWNER("owner"),
    ADMIN("admin"),
    MEMBER("member"),
}

/** 会话成员快照（仅展示与 @ 补全；权限判定永远在服务端）。 */
data class ConversationMember(
    val kind: MemberKind,
    val id: String,
    val role: MemberRole,
    val displayName: String = "",
    val avatar: String? = null,
    val joinedAt: Long = 0L,
)

/** 群设置完整快照（来自 `Conversation.settings` 单一来源；仅 group 的摘要会带非空值）。 */
data class GroupSettings(
    val userInvitePolicy: String,
    val agentInviteEnabled: Boolean,
    val maxMembers: Long,
)

/** 群设置 patch（None/null = 不改该字段，不发送）。 */
data class GroupSettingsPatch(
    val userInvitePolicy: String? = null,
    val agentInviteEnabled: Boolean? = null,
)

/**
 * 会话列表行（字段对齐 pod-core `db::Conversation` 的展示子集）。
 *
 * - 排序唯一 owner = core：`hidden_at ASC NULLS FIRST → pinned_at IS NOT NULL DESC → pinned_at DESC →
 *   lastMessageAt DESC → conversationId ASC`；host/UI 不得重排普通行（H4）；
 * - [unreadCount] 服务端为权威、本地派生；UI 的 `99+` 自行格式化；
 * - [readSeq] 本机已读游标（只进不退），`unreadCount` 由它和消息派生；
 * - [draftText] / [muted] / [pinnedAt] 为本地状态。
 */
data class ConversationSummary(
    val conversationId: String,
    val type: ConversationType,
    val title: String,
    val avatar: String? = null,
    val lastSeq: Long = 0L,
    val readSeq: Long = 0L,
    val unreadCount: Int = 0,
    val lastPreview: String? = null,
    val lastMessageAt: Long = 0L,
    val draftText: String = "",
    val muted: Boolean = false,
    val pinnedAt: Long? = null,
    val updatedAt: Long = 0L,
    val members: List<ConversationMember> = emptyList(),
    /** 群设置（仅 group Some；来自 core `Conversation.settings`，不另存一份）。 */
    val settings: GroupSettings? = null,
)

/** 消息发送者快照（`system` 消息的 [id] 为 `null`）。 */
data class MessageSender(
    val kind: SenderKind,
    val id: String? = null,
    val displayName: String? = null,
)

/** mention/成员引用（[displayName] 是发送时快照，不参与身份判定）。 */
data class MemberRef(
    val kind: MemberKind,
    val id: String,
    val displayName: String? = null,
)

/** 附件快照（不含字节；字节走后续文件接口，1.0 只收不传）。 */
data class AttachmentInfo(
    val fileId: String,
    /** 协议线上串：`chat` / `drive`。 */
    val kind: String,
    val name: String,
    val mime: String = "application/octet-stream",
    val size: Long = 0L,
    val durationMs: Long? = null,
)

/**
 * 消息本地状态（对齐 pod-core `db::MessageState` 的四个线上取值）。
 *
 * 状态机：`PENDING → SYNCED`（结算）/ `PENDING → FAILED`（可重试）/
 * `FAILED → PENDING`（`retrySend` 复用同 `clientMsgId`）/ `FAILED → ABANDONED`（终止态）。
 */
enum class MessageState(val wire: String) {
    SYNCED("synced"),
    PENDING("pending"),
    FAILED("failed"),
    ABANDONED("abandoned"),
    ;

    /** 已结算（有 `messageId` / `seq`）。 */
    val isSettled: Boolean get() = this == SYNCED

    /** 发送中（乐观行）。 */
    val isPending: Boolean get() = this == PENDING

    /** 可手动重试。 */
    val canRetry: Boolean get() = this == FAILED
}

/**
 * 一条消息（字段对齐 pod-core `db::MessageRow` 的展示子集）。
 *
 * 约定：
 * - [rowId] 是本地稳定行 id，乐观行结算前后不变，可作为 `LazyColumn` 的兜底 key；
 * - [messageId] 服务端不可变 id（乐观未结算为 `null`），结算后才有；
 * - [clientMsgId] 客户端幂等键（乐观行身份，结算后保留），重试复用它；
 * - [seq] 会话内序号（`0` = 未确认；已结算 `>= 1`），列表按它排序；
 * - [isMine] 仅本账号本人发出为 `true`（自己 agent 的消息算 `false`，计入未读）；
 * - [attachments] 只给元数据，聊天页按 [AttachmentInfo.fileId] 走文件接口取字节。
 */
data class Message(
    val rowId: Long,
    val conversationId: String,
    val messageId: String?,
    val clientMsgId: String?,
    val seq: Long,
    val atMs: Long,
    val sender: MessageSender,
    val text: String,
    val state: MessageState,
    val isMine: Boolean,
    val attachments: List<AttachmentInfo> = emptyList(),
    val mentions: List<MemberRef> = emptyList(),
    val replyToId: String? = null,
    /** 引用目标的 seq（协议 replyTo.seq 的本地持久镜像）；与 replyToId 成对；旧数据/未回填可为 null。 */
    val replyToSeq: Long? = null,
) {
    /** 是否尚未结算的乐观行（`seq == 0`）。 */
    val isOptimistic: Boolean get() = seq <= 0L

    /**
     * 列表去重 key：结算后优先用 [messageId]，乐观期用 [clientMsgId]。
     *
     * 结算时两个 id 的变化由 core 保证：`clientMsgId` 保留、`messageId` 从 `null` 变有值，
     * 因此 UI 需按 `messageId ?: clientMsgId ?: rowId` 作为 key（与 02-UI §3 一致）。
     */
    val listKey: String get() = messageId ?: clientMsgId ?: "row:$rowId"
}

/**
 * 一页消息（字段对齐 pod-core `db::MessagePage` / `EarlierPage`）。
 *
 * [messages] 始终是展示顺序（已确认 `seq` 升序，乐观行末尾）；
 * `messagesLatest` 与 `messagesBefore` 使用同一形状：
 * - [hasMore]：本请求方向上是否还有更早消息（`false` = 已到本地最早）；
 * - [headSeq] / [tailSeq]：本页最小/最大已确认 `seq`（空页为 `null`）；
 * - [lastSeq]：会话本地高水位（服务端 `lastSeq` 的本地镜像）；
 * - [localFloorSeq]：本地可提供的最小连续 `seq`，更早需回源；1.0 UI 只看 [hasMore]。
 */
data class MessagePage(
    val messages: List<Message>,
    val hasMore: Boolean,
    val headSeq: Long?,
    val tailSeq: Long?,
    val lastSeq: Long,
    val localFloorSeq: Long,
)
