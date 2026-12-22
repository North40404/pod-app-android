package com.pod.app.feature.conversations

import com.pod.app.R
import com.pod.app.bridge.Message
import com.pod.app.bridge.MessageSender
import com.pod.app.bridge.MessageState
import com.pod.app.bridge.SenderKind
import com.pod.app.ui.accessibility.SemanticIds
import com.pod.app.ui.text.resolveForTest
import com.pod.app.ui.text.uiText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 「回到底部 / N 条新消息」纯逻辑：显示阈值、数字/箭头切换、missed 累加/清零与判定。 */
class ChatScrollFollowLogicTest {

    private fun reading(beyondOneScreen: Boolean = false, missed: Int = 0) = ChatScrollFollowState(
        conversationId = "c1",
        isAtBottom = false,
        beyondOneScreen = beyondOneScreen,
        missedNewMessages = missed,
    )

    private fun message(
        seq: Long,
        messageId: String? = "m$seq",
        clientMsgId: String? = null,
    ): Message = Message(
        rowId = seq,
        conversationId = "c1",
        messageId = messageId,
        clientMsgId = clientMsgId,
        seq = seq,
        atMs = seq * 1000L,
        sender = MessageSender(SenderKind.AGENT, "a1", "小助手"),
        text = "消息 $seq",
        state = MessageState.SYNCED,
        isMine = false,
    )

    @Test
    fun listPositionDrivesBottomBeyondOneScreenAndClearsMissedAtBottom() {
        val initial = ChatScrollFollowLogic.initial("c1")
        assertTrue(initial.isAtBottom)
        assertEquals(0, initial.missedNewMessages)
        assertFalse(initial.showJumpToBottom)

        val slightlyUp = ChatScrollFollowLogic.onListPosition(initial, firstVisibleItemIndex = 3, visibleItemCount = 4)
        assertFalse(slightlyUp.isAtBottom)
        assertFalse(slightlyUp.beyondOneScreen, "3 个已滚出项 <= 4 个可见项：未超过一屏")
        assertFalse(slightlyUp.showJumpToBottom, "无 missed 且未超过一屏：隐藏按钮")

        val oneAndMore = ChatScrollFollowLogic.onListPosition(initial, firstVisibleItemIndex = 5, visibleItemCount = 4)
        assertFalse(oneAndMore.isAtBottom)
        assertTrue(oneAndMore.beyondOneScreen)
        assertTrue(oneAndMore.showJumpToBottom, "非贴底且离底超过一屏：显示箭头")
        assertNull(oneAndMore.missedBadgeText)

        val withMissed = slightlyUp.copy(missedNewMessages = 2)
        val backAtBottom = ChatScrollFollowLogic.onListPosition(withMissed, firstVisibleItemIndex = 0, visibleItemCount = 4)
        assertTrue(backAtBottom.isAtBottom)
        assertFalse(backAtBottom.beyondOneScreen)
        assertEquals(0, backAtBottom.missedNewMessages, "滚回底部 missed 清零")
        assertFalse(backAtBottom.showJumpToBottom)
    }

    @Test
    fun isBeyondOneScreenIsStrictlyMoreThanVisibleItems() {
        assertFalse(ChatScrollFollowLogic.isBeyondOneScreen(0, 5))
        assertFalse(ChatScrollFollowLogic.isBeyondOneScreen(5, 5))
        assertTrue(ChatScrollFollowLogic.isBeyondOneScreen(6, 5))
        assertTrue(ChatScrollFollowLogic.isBeyondOneScreen(1, 0))
    }

    @Test
    fun onlyNonBottomNewTailMessagesAccumulate() {
        var state = reading(beyondOneScreen = false)
        state = ChatScrollFollowLogic.onNewTailMessage(state, isNewTail = true)
        assertEquals(1, state.missedNewMessages)
        state = ChatScrollFollowLogic.onNewTailMessage(state, isNewTail = true)
        assertEquals(2, state.missedNewMessages)
        state = ChatScrollFollowLogic.onNewTailMessage(state, isNewTail = false)
        assertEquals(2, state.missedNewMessages, "update / replay / 旧历史不计")

        val atBottom = ChatScrollFollowLogic.initial("c1")
        val stillZero = ChatScrollFollowLogic.onNewTailMessage(atBottom, isNewTail = true)
        assertEquals(0, stillZero.missedNewMessages, "贴底收到新消息不累计")
    }

    @Test
    fun newTailDetectionExcludesOldUpdatedPendingAndDuplicateRows() {
        val previous = listOf(message(1), message(2, clientMsgId = "cm-2"), message(3))
        assertTrue(ChatScrollFollowLogic.isNewTailMessage(previous, message(4)))
        assertFalse(ChatScrollFollowLogic.isNewTailMessage(previous, message(3)), "已有 seq 不是新尾")
        assertFalse(ChatScrollFollowLogic.isNewTailMessage(previous, message(2)), "更早前插不计")
        assertFalse(ChatScrollFollowLogic.isNewTailMessage(previous, message(4, messageId = "m3")), "同 messageId 更新")
        assertFalse(ChatScrollFollowLogic.isNewTailMessage(previous, message(0)), "乐观/未结算 seq=0")
        assertFalse(
            ChatScrollFollowLogic.isNewTailMessage(previous, message(4, clientMsgId = "cm-2")),
            "同 clientMsgId 的回显/结算更新不算新尾",
        )
        assertTrue(ChatScrollFollowLogic.isNewTailMessage(emptyList(), message(1)))
    }

    @Test
    fun badgeTextSwitchesBetweenArrowNumberAndOverflow() {
        assertNull(ChatScrollFollowLogic.missedBadgeText(0))
        assertEquals("1", ChatScrollFollowLogic.missedBadgeText(1))
        assertEquals("99", ChatScrollFollowLogic.missedBadgeText(99))
        assertEquals("99+", ChatScrollFollowLogic.missedBadgeText(100))
        assertEquals("99+", ChatScrollFollowLogic.missedBadgeText(250))

        assertTrue(reading(missed = 1).showJumpToBottom, "非贴底 + missed > 0 → 显示")
        assertEquals("1", reading(missed = 1).missedBadgeText, "有 missed 时数字徽标替代箭头")
        val overflow = reading(missed = 120)
        assertTrue(overflow.showJumpToBottom)
        assertEquals("99+", overflow.missedBadgeText)
        assertFalse(ChatScrollFollowState(conversationId = "c1", isAtBottom = true, missedNewMessages = 3).showJumpToBottom)
    }

    @Test
    fun jumpToBottomClearsStateAndConversationSwitchStartsFresh() {
        val missed = reading(missed = 4)
        val jumped = ChatScrollFollowLogic.onJumpToBottom(missed)
        assertTrue(jumped.isAtBottom)
        assertFalse(jumped.beyondOneScreen)
        assertEquals(0, jumped.missedNewMessages)
        assertFalse(jumped.showJumpToBottom)

        val switched = ChatScrollFollowLogic.onConversationSwitched(jumped.copy(missedNewMessages = 4), "c2")
        assertEquals("c2", switched.conversationId)
        assertEquals(0, switched.missedNewMessages, "切会话清零")
        assertTrue(switched.isAtBottom)
        assertEquals(jumped, ChatScrollFollowLogic.onConversationSwitched(jumped, "c1"), "同会话不变")

        val cleared = ChatScrollFollowLogic.onMessagesCleared(reading(missed = 7))
        assertEquals(0, cleared.missedNewMessages, "清空清零")
        assertTrue(cleared.isAtBottom)
        val replaced = ChatScrollFollowLogic.onWindowReplaced(reading(missed = 7))
        assertEquals(0, replaced.missedNewMessages, "warm 窗口替换清 missed")
        assertFalse(replaced.isAtBottom, "窗口替换不偷改用户当前位置信号（由 listState 再校准）")
    }

    @Test
    fun scrollBottomSemanticTagAndAccessibilityCopyAreStable() {
        assertEquals("chat.scroll_bottom", SemanticIds.CHAT_SCROLL_BOTTOM)
        assertEquals("回到底部", uiText(R.string.chat_scroll_to_bottom).resolveForTest())
        assertEquals(
            "2 条新消息，回到底部",
            uiText(R.string.chat_scroll_new_messages, 2).resolveForTest(),
        )
        assertEquals(
            "99+ 条新消息，回到底部",
            uiText(R.string.chat_scroll_new_messages_overflow).resolveForTest(),
        )
    }

    @Test
    fun onlyFirstPageOrAtBottomAutoScrollsToNewest() {
        assertTrue(ChatScrollFollowLogic.shouldAutoScrollOnNewest(isFirstPage = true, atBottom = false))
        assertTrue(ChatScrollFollowLogic.shouldAutoScrollOnNewest(isFirstPage = false, atBottom = true))
        assertFalse(ChatScrollFollowLogic.shouldAutoScrollOnNewest(isFirstPage = false, atBottom = false), "阅读历史时新消息不自动拉底")
    }
}
