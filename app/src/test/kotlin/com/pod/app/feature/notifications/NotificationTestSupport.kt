package com.pod.app.feature.notifications

import com.pod.app.bridge.AttachmentInfo
import com.pod.app.bridge.CoreEvent
import com.pod.app.bridge.FakePodCoreClient
import com.pod.app.bridge.Message
import com.pod.app.bridge.MessageSender
import com.pod.app.bridge.MessageState
import com.pod.app.bridge.PodCoreClient
import com.pod.app.bridge.SenderKind
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.merge

/** JVM 单测用通知文案 fake（固定字符串，不依赖 Android Resources）。 */
internal object TestNotificationCopy : NotificationCopy {
    override fun fallbackTitle(): String = "新消息"

    override fun senderFallback(kind: SenderKind): String = when (kind) {
        SenderKind.ACCOUNT -> "对方"
        SenderKind.AGENT -> "Agent"
        SenderKind.SYSTEM -> "系统"
    }

    override fun attachmentSummary(name: String, count: Int): String {
        val display = name.trim().ifEmpty { "未命名文件" }
        return if (count <= 1) "[附件] $display" else "[附件] $display 等 $count 个文件"
    }

    override fun emptyBody(): String = "收到一条新消息"

    override fun podSystemTitle(): String = "Pod系统"

    override fun podSystemDeviceRequestBody(): String = "有新设备请求待批准，请核对指纹"
}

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
 * 测试用 [PodCoreClient]：委托 [FakePodCoreClient]，额外提供一条可注入事件的 `injected` 流。
 *
 * 用于模拟真实 core 的边界事件（`replay=true`、`AuthRequired`、`Shutdown`、peer 已读、
 * muted 的 `ConversationChanged` 等），Fake 自身没有这些钩子。
 */
internal class EventInjectingClient(
    private val delegate: FakePodCoreClient,
) : PodCoreClient by delegate {

    private val injected = MutableSharedFlow<CoreEvent>(extraBufferCapacity = 64, replay = 0)

    override val events: Flow<CoreEvent> = merge(delegate.events, injected)

    suspend fun emit(event: CoreEvent) {
        injected.emit(event)
    }
}
