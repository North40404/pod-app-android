package com.pod.app.feature.notifications

import com.pod.app.bridge.AttachmentInfo
import com.pod.app.bridge.FakePodCoreClient
import com.pod.app.bridge.Message
import com.pod.app.bridge.MessageSender
import com.pod.app.bridge.MessageState
import com.pod.app.bridge.NotificationGateAction
import com.pod.app.bridge.NotificationGateContent
import com.pod.app.bridge.NotificationGateHost
import com.pod.app.bridge.NotificationGateInput
import com.pod.app.bridge.SenderKind

/** 记录型通知器：断言 notify/cancel/cancelAll 调用。 */
internal class RecordingNotifier : MessageNotifier {
    data class Sent(val conversationId: String, val content: NotificationContent)

    val sent: MutableList<Sent> = mutableListOf()
    val cancelled: MutableList<String> = mutableListOf()
    var cancelAllCount: Int = 0
        private set

    override fun notify(conversationId: String, content: NotificationContent) {
        sent += Sent(conversationId, content)
    }

    override fun cancel(conversationId: String) {
        cancelled += conversationId
    }

    override fun cancelAll() {
        cancelAllCount += 1
    }

    fun clear() {
        sent.clear()
        cancelled.clear()
        cancelAllCount = 0
    }
}

/** 构造测试消息（默认：c1 的 agent 实时新消息，seq=46，isMine=false，SYNCED）。 */
internal fun testMessage(
    conversationId: String = "c1",
    messageId: String? = "m-test-1",
    seq: Long = 46L,
    text: String = "你好，Pod",
    isMine: Boolean = false,
    state: MessageState = MessageState.SYNCED,
    senderKind: SenderKind = SenderKind.AGENT,
    senderName: String? = "小助手",
    attachments: List<AttachmentInfo> = emptyList(),
    atMs: Long = 1_700_000_000_000L,
    rowId: Long = 1L,
): Message = Message(
    rowId = rowId,
    conversationId = conversationId,
    messageId = messageId,
    clientMsgId = null,
    seq = seq,
    atMs = atMs,
    sender = MessageSender(kind = senderKind, id = "sender-1", displayName = senderName),
    text = text,
    state = state,
    isMine = isMine,
    attachments = attachments,
)

/**
 * 测试侧 NotificationGate 替身（仅用于 Coordinator adapter 集成测试；Rust core gate 才是权威）。
 * 语义按 notification-rules-design-v0 §3-§5：轻量复刻旧本地规则/去重所覆盖场景
 * + 1s/3 节流（可由测试 now 控制）；不进入生产代码，不替代 core 单测/golden。
 */
internal class TestNotificationGate(
    private val enforceThrottle: Boolean = true,
    private val maxSeen: Int = 128,
) {
    private val lastNotifiedSeq = HashMap<String, Long>()
    private val seenKeys = LinkedHashSet<String>()
    private val seenDeviceRequests = LinkedHashSet<String>()
    private val messageLastAtMs = HashMap<String, Long>()
    private var rateSecond: Long = -1L
    private var rateCount: Int = 0

    fun dispatch(
        input: NotificationGateInput,
        host: NotificationGateHost,
        nowMs: Long,
    ): NotificationGateAction = when (input) {
        is NotificationGateInput.MessageAppended -> messageAppended(input, host, nowMs)
        is NotificationGateInput.DeviceRequest -> deviceRequest(input, host)
        is NotificationGateInput.ReadUpdated -> readUpdated(input)
        NotificationGateInput.Reset -> {
            reset()
            NotificationGateAction.None
        }
    }

    fun reset() {
        lastNotifiedSeq.clear()
        seenKeys.clear()
        seenDeviceRequests.clear()
        messageLastAtMs.clear()
        rateSecond = -1L
        rateCount = 0
    }

    private fun messageAppended(
        input: NotificationGateInput.MessageAppended,
        host: NotificationGateHost,
        nowMs: Long,
    ): NotificationGateAction {
        val message = input.message
        val conversation = input.conversation
        if (input.replay || message.isMine || message.state != MessageState.SYNCED) return NotificationGateAction.None
        if (message.seq <= 0L || message.sender.kind == SenderKind.SYSTEM) return NotificationGateAction.None
        if (conversation.muted) return NotificationGateAction.None
        if (!host.authenticated || !host.notificationsEnabled || !host.systemEnabled) return NotificationGateAction.None
        if (host.appVisible && host.activeConversationId != null &&
            host.activeConversationId == message.conversationId
        ) return NotificationGateAction.None
        if (message.seq <= (lastNotifiedSeq[message.conversationId] ?: 0L)) return NotificationGateAction.None
        val key = keyOf(message)
        if (key in seenKeys) return NotificationGateAction.None
        if (enforceThrottle) {
            val last = messageLastAtMs[message.conversationId]
            if (last != null && nowMs >= last && nowMs - last < 1_000L) return NotificationGateAction.None
            val second = nowMs / 1_000L
            if (second != rateSecond) {
                rateSecond = second
                rateCount = 0
            }
            if (rateCount >= 3) return NotificationGateAction.None
        }
        val content = buildContent(message, conversation)
        lastNotifiedSeq[message.conversationId] = maxOf(lastNotifiedSeq[message.conversationId] ?: 0L, message.seq)
        addSeen(seenKeys, key)
        if (enforceThrottle) {
            messageLastAtMs[message.conversationId] = nowMs
            rateCount += 1
        }
        return NotificationGateAction.Show(content)
    }

    private fun deviceRequest(input: NotificationGateInput.DeviceRequest, host: NotificationGateHost): NotificationGateAction {
        if (!host.authenticated) return NotificationGateAction.None
        if (!input.event.trim().equals("created", ignoreCase = true)) return NotificationGateAction.None
        val requestId = input.requestId.trim()
        if (requestId.isEmpty() || requestId in seenDeviceRequests) return NotificationGateAction.None
        addSeen(seenDeviceRequests, requestId)
        if (!host.notificationsEnabled || !host.systemEnabled) return NotificationGateAction.None
        if (host.appVisible && host.activeConversationId == "pod_system") return NotificationGateAction.None
        return NotificationGateAction.Show(
            NotificationGateContent(
                conversationId = "pod_system",
                title = "Pod系统",
                body = "有新设备请求待批准，请核对指纹",
                unreadCount = 0L,
                whenMs = input.serverTimeMs.coerceAtLeast(0L),
            ),
        )
    }

    private fun readUpdated(input: NotificationGateInput.ReadUpdated): NotificationGateAction {
        if (input.peer) return NotificationGateAction.None
        val last = lastNotifiedSeq[input.conversationId] ?: 0L
        return if (input.readSeq >= last) {
            NotificationGateAction.Cancel(input.conversationId)
        } else {
            NotificationGateAction.None
        }
    }

    private fun buildContent(
        message: Message,
        conversation: com.pod.app.bridge.NotificationGateConversation,
    ): NotificationGateContent {
        val senderName = message.sender.displayName?.trim().orEmpty()
        val senderDisplay = senderName.ifEmpty { senderFallback(message.sender.kind) }
        val rawTitle = conversation.title.trim()
        val title = rawTitle.ifEmpty { senderDisplay.ifEmpty { "新消息" } }
        val text = collapseWhitespace(message.text)
        val base = when {
            text.isNotEmpty() -> text
            message.attachments.isNotEmpty() -> {
                val firstName = message.attachments.first().name.trim().ifEmpty { "未命名文件" }
                val n = message.attachments.size
                if (n == 1) "[附件] $firstName" else "[附件] $firstName 等 $n 个文件"
            }
            else -> "收到一条新消息"
        }
        val full = if (conversation.isGroup && rawTitle.isNotEmpty() && senderDisplay.isNotEmpty()) {
            "$senderDisplay：$base"
        } else {
            base
        }
        return NotificationGateContent(
            conversationId = message.conversationId,
            title = title,
            body = truncateScalars(full, 120),
            unreadCount = conversation.unreadCount.coerceAtLeast(0L) + 1L,
            whenMs = message.atMs,
        )
    }

    private fun senderFallback(kind: SenderKind): String = when (kind) {
        SenderKind.ACCOUNT -> "对方"
        SenderKind.AGENT -> "Agent"
        SenderKind.SYSTEM -> "系统"
    }

    private fun keyOf(message: Message): String {
        val id = message.messageId?.trim().orEmpty()
        return if (id.isNotEmpty()) "id:$id" else "seq:${message.conversationId}:${message.seq}"
    }

    private fun addSeen(set: LinkedHashSet<String>, value: String) {
        set.add(value)
        while (set.size > maxSeen.coerceAtLeast(1)) set.remove(set.first())
    }

    private fun collapseWhitespace(text: String): String {
        val out = StringBuilder()
        var pendingSpace = false
        for (ch in text) {
            if (ch.isWhitespace()) {
                if (out.isNotEmpty()) pendingSpace = true
            } else {
                if (pendingSpace) {
                    out.append(' ')
                    pendingSpace = false
                }
                out.append(ch)
            }
        }
        return out.toString()
    }

    private fun truncateScalars(text: String, maxScalars: Int): String {
        if (text.codePointCount(0, text.length) <= maxScalars) return text
        val end = text.offsetByCodePoints(0, maxScalars)
        return text.substring(0, end) + "…"
    }
}

/** 安装测试 gate 到 FakePodCoreClient 的脚本化 notificationDispatch。 */
internal fun installNotificationGate(
    core: FakePodCoreClient,
    gate: TestNotificationGate = TestNotificationGate(),
): TestNotificationGate {
    core.notificationDispatchHandler = gate::dispatch
    return gate
}
