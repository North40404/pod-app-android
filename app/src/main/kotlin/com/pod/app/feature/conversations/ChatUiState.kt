package com.pod.app.feature.conversations

import com.pod.app.bridge.ConnectionPhase
import com.pod.app.bridge.ConversationMember
import com.pod.app.bridge.ConversationType
import com.pod.app.bridge.GroupSettings
import com.pod.app.bridge.MemberRole
import com.pod.app.bridge.Message
import com.pod.app.feature.attachments.outgoing.AttachmentSendGate
import com.pod.app.feature.podsystem.PodSystemContract
import com.pod.app.feature.attachments.outgoing.PendingAttachment
import com.pod.app.ui.text.UiMessage

/** 显式远端更早历史的状态；和本地 `MessagePage.hasMore` 完全独立。 */
enum class RemoteOlderState {
    IDLE,
    LOADING,
    FAILED,
    COMPLETED,
}

/** 聊天页阶段（`docs/pod-app-android/02-UI与页面.md` §6 的 Loading/Content/Empty/Error）。 */
enum class ChatPhase {
    LOADING,
    CONTENT,
    EMPTY,
    ERROR,
}

/** 聊天页顶栏 `…` 菜单动作：Compose 只发动作，由 ChatViewModel.onMenuAction 统一处理。 */
enum class ChatMenuAction {
    GROUP_INFO,
    PIN,
    MUTE,
    HIDE_CONVERSATION,
    CLEAR_MESSAGES,
    DISSOLVE_GROUP,
}

/** 「清空聊天记录」普通二次确认的弹窗状态：NONE → CONFIRM → CLEARING → NONE。 */
enum class ChatClearDialogState {
    NONE,
    CONFIRM,
    CLEARING,
}

/** 群聊「解散群聊」二次确认状态（owner only）；DISSOLVING 时禁用弹窗按钮。 */
enum class ChatGroupDissolveDialogState {
    NONE,
    CONFIRM,
    DISSOLVING,
}

/**
 * 对端输入状态。
 *
 * @property memberId 成员 id（agent/account），仅用于同一成员的覆盖判断。
 * @property displayName 展示名（事件里是发送时快照；缺失时为空串，由聊天页顶栏用
 *   `R.string.chat_sender_fallback_account` 兜底）。
 * @property expiresAt 过期时刻（毫秒，来自 `CoreEvent.TypingChanged.expiresAt`）。
 */
data class PeerTyping(
    val memberId: String?,
    val displayName: String,
    val expiresAt: Long,
)

/** 只读 transient 引用 jump 状态（quoteJump != null 时 ChatScreen 进入只读目标窗口）。 */
data class QuoteJumpState(
    val targetMessageId: String,
    val targetSeq: Long,
    /** 由 context messages 映射的临时展示 Message（rowId=-seq；绝不并入 messages）。 */
    val messages: List<Message>,
    val afterLoaded: Boolean,
    val afterErrorCode: String? = null,
)

/**
 * 聊天页唯一 UiState（不可变数据类）。
 *
 * @property messages 展示顺序窗口：已确认按 `seq` 升序 + 乐观行末尾（见 [ChatMessageLogic.sortWindow]）；
 *   Compose 侧用 `LazyColumn(reverseLayout = true)` 反向渲染。
 * @property hasMore 是否还有更早消息（`MessagePage.hasMore`，缓存在状态里避免重复请求）。
 * @property loadingOlder 历史分页请求在途。
 * @property error 首屏加载错误（阻塞态；非空且 phase=ERROR 时展示错误页）；`UiError.message`
 *   是资源文案（[com.pod.app.ui.text.UiMessage]），`code` / `retryable` 保留供诊断与重试入口判断。
 * @property notice 非阻塞提示（发送失败/已读上报失败/同步错误），展示为可关闭的横幅；
 *   同样是 [UiError]（`message` 为资源文案，Compose 侧 `asString()` 解析）。
 * @property unreadCount 当前会话未读数（进入会话后本地立即清零，网络失败不回滚）。
 * @property readSeq 本机已读游标（只进不退）。
 * @property connectionPhase 连接阶段（来自快照 + `ConnectionChanged` 事件）。
 * @property peerTyping 对端正在输入（按 `expiresAt` 定时清除）。
 * @property readOnly 只读：`dm_agent` 的联系人已被删除（保留历史、不能继续发送）；M4。
 * @property hideInFlight 隐藏会话命令在途（菜单动作禁用，防重复点击）。
 * @property hidden 隐藏成功的一次性导航信号：ChatScreen 读到此标志后回调 onHidden，
 *   MainShell 关闭聊天覆盖层并回到会话列表 tab。
 * @property clearDialog 清空聊天记录二次确认状态；CLEARING 时按钮禁用防重复提交。
 * @property clearRevision 清空成功一次的单调 revision；ChatScreen 观察它通知 AttachmentViewModel 收口
 *   该会话的附件传输/覆盖层（0 = 尚未清空）。
 * @property lastSeq 已见服务器高水位（消息页 `lastSeq` / 收到消息的 seq / 会话快照的最大值）；
 *   只用于识别清空后迟到的旧事件，不直接展示。
 */
data class ChatUiState(
    val conversationId: String,
    /** 顶栏标题：可能来自打开时预填的 titleHint（首帧即真名），或 core 会话 meta。 */
    val title: String = "",
    /**
     * 真实会话 meta 是否已解析过一次（含 summary title 为空/无此会话的返回）。
     * false 且 [title] 为空：顶栏显示中性占位（不是“会话”）；true 且 title 仍空才用
     * R.string.conversations_title 现状兜底（见 [ChatTitleLogic]）。
     */
    val titleResolved: Boolean = false,
    val phase: ChatPhase = ChatPhase.LOADING,
    val messages: List<Message> = emptyList(),
    val hasMore: Boolean = false,
    val loadingOlder: Boolean = false,
    val error: UiError? = null,
    val notice: UiError? = null,
    val unreadCount: Int = 0,
    val readSeq: Long = 0L,
    val connectionPhase: ConnectionPhase = ConnectionPhase.OFFLINE,
    val peerTyping: PeerTyping? = null,
    val readOnly: Boolean = false,
    val hideInFlight: Boolean = false,
    val hidden: Boolean = false,
    val clearDialog: ChatClearDialogState = ChatClearDialogState.NONE,
    val clearRevision: Long = 0L,
    val lastSeq: Long = 0L,
    /** core 窗口尚未 warm-start 完成：首屏空但仍有服务端窗口要取，不能显示「还没有消息」。 */
    val awaitingWarmStart: Boolean = false,
    /** 显式远端更早历史的独立状态（不由本地 `hasMore` 推导）。 */
    val remoteOlderState: RemoteOlderState = RemoteOlderState.IDLE,
    val remoteOlderError: UiError? = null,
    /** 最近一次远端更早页的 `serverHasMore`（不是本地 MessagePage.hasMore）。 */
    val remoteHasMore: Boolean? = null,
    /** 会话类型/成员/设置（来自 ConversationSummary 单一来源；用于群聊菜单/群聊信息）。 */
    val conversationType: ConversationType? = null,
    val members: List<ConversationMember> = emptyList(),
    val settings: GroupSettings? = null,
    /** 当前登录账号 id（只用于从 members 推导 myRole；不另存 role/owner 字段）。 */
    val currentAccountId: String? = null,
    val groupDissolveDialog: ChatGroupDissolveDialogState = ChatGroupDissolveDialogState.NONE,
    /** 解散成功的一次性导航信号：ChatScreen 关闭聊天并回会话列表。 */
    val groupDissolved: Boolean = false,
    /** 聊天列表跟随/「回到底部」本地 UI 状态（非 core/服务端 unread；默认贴底、清零）。 */
    val scrollFollow: ChatScrollFollowState = ChatScrollFollowState(conversationId),
    /** 当前会话待发附件（来自账号级 AttachmentUploadStore；按选择顺序）。 */
    val pendingAttachments: List<PendingAttachment> = emptyList(),
    /** 全部 Ready 才 open；WAITING/UPLOAD_FAILED/EXPIRED 时发送按钮禁用并显示原因。 */
    val attachmentGate: AttachmentSendGate = AttachmentSendGate.Open,
    /** 待发区 notice（队列满/超出上限/quota/读取失败等，可关闭）。 */
    val attachmentNotice: UiMessage? = null,
    // ---- 会话增强（FFI19）：pin/mute 偏好、引用、transient jump ----
    val pinnedAt: Long? = null,
    val muted: Boolean = false,
    /** pin/mute setter 在途：禁 menu 重复点击，等 pref/ConversationsChanged 或异常释放。 */
    val preferenceInFlight: Boolean = false,
    val quoteTarget: QuoteTarget? = null,
    /** 内存引用原文缓存（messageId → 原文；jump 返回/选中时写入）——不落库、不进协议/通知。 */
    val quoteSources: Map<String, Message> = emptyMap(),
    /** 非 null：只读 transient 目标窗口已打开（composer 隐藏、不可再引用/发送/已读）。 */
    val quoteJump: QuoteJumpState? = null,
    /** 远端 context 请求在途（主窗口保留，不打开 jump）；防重复点击。 */
    val quoteJumpLoading: Boolean = false,
    /** 本地命中或 jump 成功后的短时高亮 key（messageId）；约 2s 清。 */
    val highlightMessageKey: String? = null,
    /** 同一消息再次点击时递增，触发滚动高亮 effect 重跑。 */
    val highlightNonce: Long = 0L,
) {
    /** 非贴底阅读期间累计的新尾消息数（本地 UI 计数；不参与 markRead）。 */
    val missedNewMessages: Int get() = scrollFollow.missedNewMessages

    /** 右下角「回到底部 / N 条新消息」按钮是否显示。 */
    val showScrollToBottom: Boolean get() = scrollFollow.showJumpToBottom
    /** 下一次 `messagesBefore(beforeSeq=...)` 的锚点。 */
    val headSeq: Long? get() = ChatMessageLogic.headSeq(messages)

    /** 是否允许触发本地 `messagesBefore`（旧 hasMore 契约，只表示本地分页）。 */
    val canLoadOlder: Boolean get() = ChatMessageLogic.canLoadOlder(hasMore, headSeq)

    /** 本地页已用尽后，用户显式上滑可发起远端更早页的条件。 */
    val canRequestRemoteOlder: Boolean
        get() {
            val head = headSeq ?: return false
            return !hasMore && messages.isNotEmpty() && head > 1L &&
                remoteOlderState != RemoteOlderState.COMPLETED && remoteOlderState != RemoteOlderState.LOADING
        }

    /** 仅 group 才显示「群聊信息」；DM/Pod系统不走本页菜单。 */
    val isGroup: Boolean get() = conversationType == ConversationType.GROUP

    /** owner 从 Conversation.members 推导（kind=account && role=owner），不存 ownerAccountId。 */
    val groupOwnerAccountId: String? get() = GroupChatLogic.ownerAccountId(members)

    /** 我的群角色也从 members 当前账号项推导；非群/非成员为 null。 */
    val myGroupRole: MemberRole? get() = GroupChatLogic.myRole(members, currentAccountId)

    val isGroupOwner: Boolean get() = isGroup && myGroupRole == MemberRole.OWNER

    /** `…` 菜单项是否可用：隐藏/清空/群解散/pin-mute 在途或确认弹窗打开时不再响应新菜单动作。 */
    val menuActionsEnabled: Boolean
        get() = !hideInFlight && !hidden && !preferenceInFlight && clearDialog == ChatClearDialogState.NONE &&
            groupDissolveDialog == ChatGroupDissolveDialogState.NONE && !groupDissolved

    /** PodSystem 永不置顶/不免打扰（ChatScreen 实际不创建 ChatViewModel；纯逻辑也防御）。 */
    val isPodSystem: Boolean get() = conversationId == PodSystemContract.CONVERSATION_ID

    /** 当前引用块（主窗口/缓存解析；只读展示与点击 jump 用）。 */
    fun quoteBlockFor(message: Message): QuoteBlock? = QuoteLogic.blockFor(message, messages, quoteSources)

    /** composer 引用预览（由 quoteTarget + 当前原文/缓存派生）；不可得时为 null。 */
    val quotePreview: QuotePreview?
        get() = quoteTarget?.let { QuoteLogic.previewForTarget(it, messages, quoteSources) }

    /** 无本地消息时「清空聊天记录」置灰（隐藏/清空进行中也一并禁用）。 */
    val canClearMessages: Boolean get() = messages.isNotEmpty() && menuActionsEnabled

    /** 有附件且全部 Ready：允许空文本发送（最终仍由 ChatViewModel/FFI 校验）。 */
    val hasReadyAttachments: Boolean get() = pendingAttachments.isNotEmpty() && attachmentGate.isOpen
}
