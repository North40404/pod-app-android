package com.pod.app.feature.notifications

import com.pod.app.bridge.Message

/**
 * 通知去重（JVM 纯逻辑，`NotificationCoordinator` 内部使用）。
 *
 * 规则（契约 NOTIF-1 + 已拍板决定）：
 * - 每会话记录 `lastNotifiedSeq`：`seq <= lastNotifiedSeq` 一律不再通知（覆盖回放/乱序/重复）；
 * - 有界 `seen` 集合记录已通知的 `messageId`（缺失时用 `seq` key）：同一消息重复事件不重复通知；
 * - 容量满时按插入顺序淘汰最旧 key（避免长会话内存增长）；
 * - `clear()` 用于登出 / AuthRequired / Shutdown / 切账号；`ReadUpdated` 只取消通知，不清去重
 *   （避免已读后又把同一条旧消息通知出来）。
 */
class NotificationDedupe(private val maxSeen: Int = DEFAULT_MAX_SEEN) {

    private val lastNotifiedSeq = LinkedHashMap<String, Long>()
    private val seenKeys = LinkedHashSet<String>()
    private val seenDeviceRequests = LinkedHashSet<String>()

    /** 是否应该为这条消息发通知（只看去重，不看 eligibility/前后台/开关）。 */
    fun shouldNotify(conversationId: String, message: Message): Boolean {
        val last = lastNotifiedSeq[conversationId] ?: 0L
        if (message.seq <= last) return false
        return NotificationPolicy.notificationKey(message) !in seenKeys
    }

    /** 记录已通知；由调用方在 `notifier.notify` 成功后调用。 */
    fun record(conversationId: String, message: Message) {
        val previous = lastNotifiedSeq[conversationId] ?: 0L
        if (message.seq > previous) {
            lastNotifiedSeq[conversationId] = message.seq
        }
        seenKeys.add(NotificationPolicy.notificationKey(message))
        val cap = maxSeen.coerceAtLeast(1)
        while (seenKeys.size > cap) {
            val oldest = seenKeys.first()
            seenKeys.remove(oldest)
        }
    }

    fun lastNotifiedSeq(conversationId: String): Long = lastNotifiedSeq[conversationId] ?: 0L

    /**
     * 设备请求 `created` 通知去重：同一 `requestId` 只通知一次（直到 [clear]，如重新登录/登出）。
     * `resolved` 不通知，因此不进入这里。
     */
    fun shouldNotifyDeviceRequest(requestId: String): Boolean = requestId !in seenDeviceRequests

    /**
     * 记录已处理过的设备请求 `created`。调用方在**通过资格判定后立即记录**（即使因前台正在看
     * Pod系统 或通知开关关闭而未真正展示），确保重复 created 不会在之后突然补发/刷屏。
     */
    fun recordDeviceRequest(requestId: String) {
        seenDeviceRequests.add(requestId)
        val cap = maxSeen.coerceAtLeast(1)
        while (seenDeviceRequests.size > cap) {
            val oldest = seenDeviceRequests.first()
            seenDeviceRequests.remove(oldest)
        }
    }

    fun clear() {
        lastNotifiedSeq.clear()
        seenKeys.clear()
        seenDeviceRequests.clear()
    }

    internal fun seenCount(): Int = seenKeys.size

    internal fun seenDeviceRequestCount(): Int = seenDeviceRequests.size

    companion object {
        const val DEFAULT_MAX_SEEN = 128
    }
}
