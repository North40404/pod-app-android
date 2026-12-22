package com.pod.app.feature.conversations

import com.pod.app.bridge.Message

/**
 * 聊天页「回到底部 / N 条新消息」的本地列表跟随状态（不是核心/服务端未读）。
 *
 * - [isAtBottom]：`firstVisibleItemIndex == 0`（reverseLayout 下 index 0 是最新消息）；
 * - [beyondOneScreen]：Compose 的 LazyListState 不暴露总内容高/距底像素，按「已滚出视口的新消息
 *   item 数 > 当前可见 item 数」近似「离底 > 一屏」（等行高时精确，变高时是保守近似）；
 * - [missedNewMessages]：非贴底阅读态期间新到达的尾部消息数；贴底/回底/清空/切会话归零。
 *
 * 这是纯内存 UI 状态：不写 core/DB/服务端，也不参与 markRead 的 unread/readSeq 计算。
 */
data class ChatScrollFollowState(
    val conversationId: String = "",
    val isAtBottom: Boolean = true,
    val beyondOneScreen: Boolean = false,
    val missedNewMessages: Int = 0,
) {
   /** 右下角「回到底部 / N 条新消息」按钮是否显示。 */
    val showJumpToBottom: Boolean get() = ChatScrollFollowLogic.shouldShowJumpToBottom(this)

    /** 非空 = 数字徽标文本（1..99 原样，>99 固定 99+）；null = 显示下箭头。 */
    val missedBadgeText: String? get() = ChatScrollFollowLogic.missedBadgeText(missedNewMessages)
}

object ChatScrollFollowLogic {
    const val MAX_BADGE_COUNT: Int = 99

    fun initial(conversationId: String): ChatScrollFollowState = ChatScrollFollowState(conversationId)

    /** 切换会话：与上次不同的 conversationId 时全部归零（同一会话保留）。 */
    fun onConversationSwitched(state: ChatScrollFollowState, conversationId: String): ChatScrollFollowState =
        if (state.conversationId == conversationId) state else initial(conversationId)

    fun isAtBottom(firstVisibleItemIndex: Int): Boolean = firstVisibleItemIndex <= 0

    /** 已滚出视口的 item 数（firstVisibleItemIndex）超过一屏可见 item 数 → 认为离底 > 一屏。 */
    fun isBeyondOneScreen(firstVisibleItemIndex: Int, visibleItemCount: Int): Boolean =
        firstVisibleItemIndex > visibleItemCount.coerceAtLeast(0)

    /** 由 ChatScreen 的 listState 位置驱动：更新贴底/离底一屏，并在贴底时清零 missed。 */
    fun onListPosition(
        state: ChatScrollFollowState,
        firstVisibleItemIndex: Int,
        visibleItemCount: Int,
    ): ChatScrollFollowState {
        val atBottom = isAtBottom(firstVisibleItemIndex)
        return state.copy(
            isAtBottom = atBottom,
            beyondOneScreen = !atBottom && isBeyondOneScreen(firstVisibleItemIndex, visibleItemCount),
            missedNewMessages = if (atBottom) 0 else state.missedNewMessages,
        )
    }

    /**
     * 是否是一条「新到达的尾部消息」（用于 missed 计数）。
     *
     * - seq<=0 的乐观/未结算行不是服务端新尾；
     * - seq 必须严格大于窗口内已有最大 seq；
     * - 已有同 messageId/clientMsgId 行（更新/回显/重放）不算新增；
     * - 前插的旧消息 seq 更小 → false（上滑加载更早不计）。
     */
    fun isNewTailMessage(previous: List<Message>, incoming: Message): Boolean {
        if (incoming.seq <= 0L) return false
        val highestSeq = previous.maxOfOrNull { it.seq } ?: 0L
        if (incoming.seq <= highestSeq) return false
        return previous.none { existing ->
            (incoming.messageId != null && existing.messageId == incoming.messageId) ||
                (incoming.clientMsgId != null && existing.clientMsgId == incoming.clientMsgId)
        }
    }

    /** 仅非贴底时累计 1 条新尾；贴底收到的新消息不计数（normal atBottom clear）。 */
    fun onNewTailMessage(state: ChatScrollFollowState, isNewTail: Boolean): ChatScrollFollowState =
        if (!isNewTail || state.isAtBottom) state
        else state.copy(missedNewMessages = state.missedNewMessages + 1)

    /** 点按钮：重置为贴底并清零（同时由 UI 滚到 index 0）。 */
    fun onJumpToBottom(state: ChatScrollFollowState): ChatScrollFollowState =
        state.copy(isAtBottom = true, beyondOneScreen = false, missedNewMessages = 0)

    /** 清空聊天记录：messages 为空 → 贴底/清零。 */
    fun onMessagesCleared(state: ChatScrollFollowState): ChatScrollFollowState =
        state.copy(isAtBottom = true, beyondOneScreen = false, missedNewMessages = 0)

    /** warm 窗口整体替换：旧窗口的 missed 不再适用（保留用户当前贴底/位置信号，由 listState 再校准）。 */
    fun onWindowReplaced(state: ChatScrollFollowState): ChatScrollFollowState =
        state.copy(missedNewMessages = 0)

    /** Windows 同口径：非贴底 && (missed>0 || 离底>一屏) 才显示按钮。 */
    fun shouldShowJumpToBottom(state: ChatScrollFollowState): Boolean =
        !state.isAtBottom && (state.missedNewMessages > 0 || state.beyondOneScreen)

    /** 数字徽标：1..99 原样；>99 显示 99+；0 → null（显示下箭头）。 */
    fun missedBadgeText(missedNewMessages: Int): String? = when {
        missedNewMessages <= 0 -> null
        missedNewMessages > MAX_BADGE_COUNT -> "99+"
        else -> missedNewMessages.toString()
    }

    /** 新消息自动贴底只在首屏或已贴底时发生；阅读历史时绝不自动拉底。 */
    fun shouldAutoScrollOnNewest(isFirstPage: Boolean, atBottom: Boolean): Boolean =
        isFirstPage || atBottom
}
