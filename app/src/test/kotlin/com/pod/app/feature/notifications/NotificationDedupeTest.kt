package com.pod.app.feature.notifications

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 通知去重器单测：lastNotifiedSeq + 有界 seen messageId。 */
class NotificationDedupeTest {

    @Test
    fun `dedupes same message and non-increasing seq per conversation`() {
        val dedupe = NotificationDedupe()
        val first = testMessage(messageId = "m1", seq = 46L)
        assertTrue(dedupe.shouldNotify("c1", first))
        dedupe.record("c1", first)
        assertFalse(dedupe.shouldNotify("c1", first), "同一消息重复事件不重复通知")
        assertFalse(
            dedupe.shouldNotify("c1", testMessage(messageId = "m2", seq = 46L)),
            "seq <= lastNotifiedSeq 不通知",
        )
        assertFalse(
            dedupe.shouldNotify("c1", testMessage(messageId = "m3", seq = 45L)),
            "更旧 seq 不通知",
        )
        assertTrue(dedupe.shouldNotify("c1", testMessage(messageId = "m4", seq = 47L)))
        dedupe.record("c1", testMessage(messageId = "m4", seq = 47L))
        assertFalse(
            dedupe.shouldNotify("c1", testMessage(messageId = "m4", seq = 48L)),
            "已见过的 messageId 即使 seq 更大也不重复通知",
        )
        assertEquals(47L, dedupe.lastNotifiedSeq("c1"))

        // 不同会话各自独立。
        assertTrue(
            dedupe.shouldNotify("c2", testMessage(conversationId = "c2", messageId = "m-c2", seq = 1L)),
        )
    }

    @Test
    fun `clear resets seq and seen state`() {
        val dedupe = NotificationDedupe()
        val message = testMessage(messageId = "m1", seq = 46L)
        dedupe.record("c1", message)
        assertFalse(dedupe.shouldNotify("c1", message))
        dedupe.clear()
        assertEquals(0L, dedupe.lastNotifiedSeq("c1"))
        assertTrue(dedupe.shouldNotify("c1", message), "clear 后（如重新登录）可重新通知")
    }

    @Test
    fun `seen keys are bounded`() {
        val dedupe = NotificationDedupe(maxSeen = 3)
        for (index in 1..5) {
            dedupe.record("c1", testMessage(messageId = "m$index", seq = index.toLong()))
        }
        assertEquals(3, dedupe.seenCount())
        assertEquals(5L, dedupe.lastNotifiedSeq("c1"))
    }
}
