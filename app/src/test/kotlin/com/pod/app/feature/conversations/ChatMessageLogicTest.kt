package com.pod.app.feature.conversations

import com.pod.app.R
import com.pod.app.bridge.ConnectionPhase
import com.pod.app.bridge.Message
import com.pod.app.bridge.MessagePage
import com.pod.app.bridge.MessageSender
import com.pod.app.bridge.MessageState
import com.pod.app.bridge.SenderKind
import com.pod.app.ui.text.resolveForTest
import com.pod.app.ui.text.uiText
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 消息窗口/时间格式化/typing 节流的纯函数单测（不依赖 core / Android）。 */
class ChatMessageLogicTest {

    @Test
    fun optimisticRowSettlesInPlaceAndIgnoresStalePendingReplay() {
        val pending = message(
            rowId = 7L,
            seq = 0L,
            messageId = null,
            clientMsgId = "cmid-1",
            state = MessageState.PENDING,
            isMine = true,
        )
        val settled = pending.copy(
            messageId = "m46",
            seq = 46L,
            state = MessageState.SYNCED,
        )

        val afterAppend = ChatMessageLogic.mergePage(emptyList(), pageOf(pending))
        assertEquals(1, afterAppend.size)
        assertEquals("cmid-1", afterAppend.single().listKey)

        val afterSettle = ChatMessageLogic.mergeMessage(afterAppend, settled)
        assertEquals(1, afterSettle.size, "结算后必须原位替换，不能新增一行")
        assertEquals("m46", afterSettle.single().messageId)
        assertEquals(46L, afterSettle.single().seq)
        assertEquals(MessageState.SYNCED, afterSettle.single().state)
        assertEquals(pending.rowId, afterSettle.single().rowId, "rowId 结算前后不变")
        assertEquals(pending.clientMsgId, afterSettle.single().clientMsgId, "clientMsgId 结算后保留")

        // 乱序/补发的旧 PENDING 不能把已结算行退回「发送中」
        val afterReplay = ChatMessageLogic.mergeMessage(afterSettle, pending)
        assertEquals(MessageState.SYNCED, afterReplay.single().state)
        assertEquals(1, afterReplay.size)

        // 同一 messageId 的重复事件按 id 去重
        val afterDuplicate = ChatMessageLogic.mergeMessage(afterReplay, settled)
        assertEquals(1, afterDuplicate.size)
    }

    @Test
    fun earlierPagePrependsDedupesAndStopsAtFloor() {
        val firstPage = (11L..20L).map { message(rowId = it, seq = it) }
        val earlierPage = (1L..10L).map { message(rowId = it, seq = it) }

        val merged = ChatMessageLogic.mergePage(firstPage, pageOf(*earlierPage.toTypedArray()))
        assertEquals((1L..20L).toList(), merged.map { it.seq }, "前插后仍按 seq 升序")
        assertEquals(1L, ChatMessageLogic.headSeq(merged))
        assertEquals(20L, ChatMessageLogic.maxConfirmedSeq(merged))

        // 重叠页/重复请求不会产生重复行
        val afterDuplicatePage = ChatMessageLogic.mergePage(merged, pageOf(*earlierPage.toTypedArray()))
        assertEquals(20, afterDuplicatePage.size)
        assertEquals(20, afterDuplicatePage.map { it.listKey }.toSet().size)

        assertTrue(ChatMessageLogic.canLoadOlder(hasMore = true, headSeq = 2L))
        assertFalse(ChatMessageLogic.canLoadOlder(hasMore = false, headSeq = 2L), "hasMore=false 必须停止")
        assertFalse(ChatMessageLogic.canLoadOlder(hasMore = true, headSeq = 1L), "seq=1 已到最早")
        assertFalse(ChatMessageLogic.canLoadOlder(hasMore = true, headSeq = null))
    }

    @Test
    fun conversationListTimeBranchesByDayAndYear() {
        val zone = ZoneId.of("Asia/Shanghai")
        val now = at(2026, 12, 14, 10, 0, zone)

        assertEquals(
            ListTimeLabel.Text("09:30"),
            ConversationTime.listTime(at(2026, 12, 14, 9, 30, zone), now, zone),
        )
        // 「昨天」走资源（`conversations_time_yesterday`），这里同时校验类型与资源文案。
        assertEquals(
            ListTimeLabel.Yesterday,
            ConversationTime.listTime(at(2026, 12, 13, 22, 0, zone), now, zone),
        )
        assertEquals("昨天", uiText(R.string.conversations_time_yesterday).resolveForTest())
        assertEquals(
            ListTimeLabel.Text("12-01"),
            ConversationTime.listTime(at(2026, 12, 1, 8, 0, zone), now, zone),
        )
        assertEquals(
            ListTimeLabel.Text("2025-12-31"),
            ConversationTime.listTime(at(2025, 12, 31, 23, 59, zone), now, zone),
        )
        assertEquals(ListTimeLabel.None, ConversationTime.listTime(0L, now, zone), "无时间不渲染 1970")

        assertEquals("09:30", ConversationTime.messageTime(at(2026, 12, 14, 9, 30, zone), zone))
        assertEquals("", ConversationTime.messageTime(0L, zone))
    }

    @Test
    fun typingThrottleReportsAtMostOncePerWindow() {
        var nowMs = 10_000L
        val throttle = TypingThrottle(windowMs = 2_000L, now = { nowMs })

        assertEquals(true, throttle.onInput(hasText = true))
        assertNull(throttle.onInput(hasText = true), "2s 窗口内的连续输入不重复上报")
        nowMs += 2_500L
        assertEquals(true, throttle.onInput(hasText = true))

        assertEquals(false, throttle.onInput(hasText = false), "清空输入要补一条 typing=false")
        assertNull(throttle.onInput(hasText = false), "未上报过 true 时不再补 false")

        assertEquals(true, throttle.onInput(hasText = true))
        assertEquals(true, throttle.onIdle(), "空闲超时要补 typing=false")
        assertEquals(false, throttle.onIdle())
    }

    @Test
    fun unreadBadgeAndStateLabels() {
        assertNull(UiText.unreadBadge(0))
        assertEquals("2", UiText.unreadBadge(2))
        assertEquals("99+", UiText.unreadBadge(120))

        assertNull(UiText.messageStateLabel(MessageState.SYNCED))
        assertEquals("发送中…", UiText.messageStateLabel(MessageState.PENDING)?.resolveForTest())
        assertEquals("发送失败", UiText.messageStateLabel(MessageState.FAILED)?.resolveForTest())
        assertEquals("已放弃", UiText.messageStateLabel(MessageState.ABANDONED)?.resolveForTest())
    }

    @Test
    fun connectionAndSenderLabelsComeFromResources() {
        assertEquals("离线", UiText.connectionLabel(ConnectionPhase.OFFLINE).resolveForTest())
        assertEquals("连接中…", UiText.connectionLabel(ConnectionPhase.CONNECTING).resolveForTest())
        assertEquals("握手中…", UiText.connectionLabel(ConnectionPhase.HANDSHAKING).resolveForTest())
        assertEquals("同步中…", UiText.connectionLabel(ConnectionPhase.CATCHING_UP).resolveForTest())
        assertEquals("在线", UiText.connectionLabel(ConnectionPhase.ONLINE).resolveForTest())
        assertEquals("重连中…", UiText.connectionLabel(ConnectionPhase.BACKOFF).resolveForTest())
        assertEquals("连接不稳定", UiText.connectionLabel(ConnectionPhase.DEGRADED).resolveForTest())
        assertEquals("连接已关闭", UiText.connectionLabel(ConnectionPhase.TERMINAL).resolveForTest())

        // displayName 缺失/空白时按类型兜底（资源文案）。
        assertEquals("对方", UiText.senderName(SenderKind.ACCOUNT, null).resolveForTest())
        assertEquals("Agent", UiText.senderName(SenderKind.AGENT, "  ").resolveForTest())
        assertEquals("系统", UiText.senderName(SenderKind.SYSTEM, null).resolveForTest())
        // 非空 displayName 是 core 透传的动态展示名：原样展示，不进资源。
        assertEquals("小助手", UiText.senderName(SenderKind.AGENT, "小助手").resolveForTest())
    }

    /**
     * FLOW-PERF-07 语义回归：随机化 ops（新确认/乐观插入/结算/回放/改文本）下，
     * 增量 mergeMessage 的结果必须与「全量 mergePage（旧 mergeInto+sortWindow）」逐条完全一致。
     */
    @Test
    fun mergeMessageMatchesFullSortOracleAcrossRandomizedOps() {
        val random = kotlin.random.Random(20261219)
        var messages: List<Message> = emptyList()
        var nextSeq = 1L
        var nextRow = 1L
        val pending = ArrayDeque<Pair<Long, String>>()
        repeat(800) { step ->
            val op = random.nextInt(6)
            val incoming: Message = when {
                op == 0 && pending.isNotEmpty() -> {
                    val (rowId, clientMsgId) = pending.removeFirst()
                    val seq = nextSeq++
                    message(
                        rowId = rowId,
                        seq = seq,
                        messageId = "m$seq",
                        clientMsgId = clientMsgId,
                        state = MessageState.SYNCED,
                    )
                }
                op == 1 -> {
                    val rowId = nextRow++
                    val clientMsgId = "cm-$rowId"
                    pending.add(rowId to clientMsgId)
                    message(
                        rowId = rowId,
                        seq = 0L,
                        messageId = null,
                        clientMsgId = clientMsgId,
                        state = MessageState.PENDING,
                        isMine = true,
                    )
                }
                messages.isEmpty() || op == 5 -> {
                    val seq = nextSeq++
                    message(rowId = nextRow++, seq = seq, messageId = "m$seq")
                }
                op == 2 -> messages[random.nextInt(messages.size)]
                op == 3 -> messages[random.nextInt(messages.size)].copy(text = "upd-$step")
                else -> messages[random.nextInt(messages.size)].copy(text = "gap-$step", isMine = true)
            }
            val oracle = ChatMessageLogic.mergePage(messages, pageOf(incoming))
            val actual = ChatMessageLogic.mergeMessage(messages, incoming)
            assertEquals(oracle, actual, "step=$step op=$op")
            messages = actual
        }
    }

    /**
     * FLOW-PERF-07 性能证明（红→绿）：20,000 条已加载窗口上，增量有序插入对比旧的
     * 「toMutableList + indexOfFirst + sortedWith」路径（这里用仍保留全量排序的 mergePage 作
     * 等价基线）；新路径应快数倍以上，否则失败。
     */
    @Test
    fun mergeMessageAvoidsFullSortOnLargeWindow() {
        val n = 20_000
        val appends = 8
        val base = (1L..n.toLong()).map { message(rowId = it, seq = it) }

        // JIT 预热两条路径（各 3 次），避免「先跑的小计更慢」的测量偏差。
        var warm = base
        var warmLegacy = base
        repeat(3) { round ->
            warm = ChatMessageLogic.mergeMessage(
                warm,
                message(rowId = n + 100L + round, seq = n + 100L + round),
            )
            warmLegacy = ChatMessageLogic.mergePage(
                warmLegacy,
                pageOf(message(rowId = n + 200L + round, seq = n + 200L + round)),
            )
        }

        var incremental = base
        val newStart = System.nanoTime()
        for (i in 1..appends) {
            incremental = ChatMessageLogic.mergeMessage(
                incremental,
                message(rowId = n + i.toLong(), seq = n + i.toLong()),
            )
        }
        val incrementalNs = System.nanoTime() - newStart

        var legacy = base
        val oldStart = System.nanoTime()
        for (i in 1..appends) {
            legacy = ChatMessageLogic.mergePage(
                legacy,
                pageOf(message(rowId = n + i.toLong(), seq = n + i.toLong())),
            )
        }
        val legacyNs = System.nanoTime() - oldStart

        assertEquals(legacy, incremental, "两路径结果必须一致")
        println(
            "FLOW-PERF-07 benchmark n=$n appends=$appends " +
                "incremental=$incrementalNs ns legacy=$legacyNs ns " +
                "ratio=${legacyNs.toDouble() / incrementalNs.coerceAtLeast(1)}",
        )
        assertTrue(
            incrementalNs * 2 < legacyNs,
            "增量 merge 应显著快于全量排序（incremental=$incrementalNs legacy=$legacyNs）",
        )
    }

    // -----------------------------------------------------------------
    // 构造辅助
    // -----------------------------------------------------------------

    private fun message(
        rowId: Long,
        seq: Long,
        messageId: String? = if (seq > 0L) "m$seq" else null,
        clientMsgId: String? = null,
        state: MessageState = MessageState.SYNCED,
        text: String = "消息 $seq",
        isMine: Boolean = false,
    ): Message = Message(
        rowId = rowId,
        conversationId = "c1",
        messageId = messageId,
        clientMsgId = clientMsgId,
        seq = seq,
        atMs = 1_760_000_000_000L + seq * 60_000L,
        sender = MessageSender(SenderKind.ACCOUNT, "acc0000000002", "对方"),
        text = text,
        state = state,
        isMine = isMine,
    )

    private fun pageOf(vararg messages: Message): MessagePage = MessagePage(
        messages = messages.toList(),
        hasMore = false,
        headSeq = messages.map { it.seq }.filter { it > 0L }.minOrNull(),
        tailSeq = messages.map { it.seq }.filter { it > 0L }.maxOrNull(),
        lastSeq = messages.map { it.seq }.maxOrNull() ?: 0L,
        localFloorSeq = 1L,
    )

    private fun at(year: Int, month: Int, day: Int, hour: Int, minute: Int, zone: ZoneId): Long =
        LocalDateTime.of(year, month, day, hour, minute).atZone(zone).toInstant().toEpochMilli()
}
