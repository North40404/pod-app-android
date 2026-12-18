package com.pod.app.feature.conversations

import com.pod.app.bridge.ConnectionPhase
import com.pod.app.bridge.Message

/** 聊天页阶段（`docs/pod-app-android/02-UI与页面.md` §6 的 Loading/Content/Empty/Error）。 */
enum class ChatPhase {
    LOADING,
    CONTENT,
    EMPTY,
    ERROR,
}

/** 聊天页顶栏 `…` 菜单动作：Compose 只发动作，由 ChatViewModel.onMenuAction 统一处理。 */
enum class ChatMenuAction {
    HIDE_CONVERSATION,
    CLEAR_MESSAGES,
}

/** 「清空聊天记录」普通二次确认的弹窗状态：NONE → CONFIRM → CLEARING → NONE。 */
enum class ChatClearDialogState {
    NONE,
    CONFIRM,
    CLEARING,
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
    val title: String = "",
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
) {
    /** 下一次 `messagesBefore(beforeSeq=...)` 的锚点。 */
    val headSeq: Long? get() = ChatMessageLogic.headSeq(messages)

    /** 是否允许触发上滑分页。 */
    val canLoadOlder: Boolean get() = ChatMessageLogic.canLoadOlder(hasMore, headSeq)

    /** `…` 菜单项是否可用：隐藏/清空在途或确认弹窗打开时不再响应新的菜单动作。 */
    val menuActionsEnabled: Boolean
        get() = !hideInFlight && !hidden && clearDialog == ChatClearDialogState.NONE

    /** 无本地消息时「清空聊天记录」置灰（隐藏/清空进行中也一并禁用）。 */
    val canClearMessages: Boolean get() = messages.isNotEmpty() && menuActionsEnabled
}
