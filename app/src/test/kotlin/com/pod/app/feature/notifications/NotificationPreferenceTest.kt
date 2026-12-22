package com.pod.app.feature.notifications

import com.pod.app.bridge.CoreEvent
import com.pod.app.bridge.FakePodCoreClient
import com.pod.app.bridge.awaitUntil
import com.pod.app.feature.podsystem.PodSystemContract
import com.pod.app.platform.InMemoryAppPrefs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield

/** FFI19 H-5：ConversationPreferenceChanged 在同一 A1 worker → muted meta/cancel；不 Reset；DeviceRequest 不受影响。 */
class NotificationPreferenceTest {

    @Test
    fun `muted preference updates meta cancels current notification and suppresses next message until unmute`() = runBlocking {
        val core = FakePodCoreClient()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val notifier = RecordingNotifier()
        val prefs = InMemoryAppPrefs()
        var clock = 0L
        val job = scope.launch {
            NotificationCoordinator(
                core = core,
                prefs = prefs,
                notifier = notifier,
                isAppVisible = { false },
                activeConversationId = { null },
                isSystemNotificationEnabled = { true },
                nowMs = { clock += 2_000L; clock },
            ).run()
        }
        try {
            core.start()
            installNotificationGate(core)
            awaitUntil(description = "bootstrap reset dispatched") {
                core.notificationDispatchCalls.any { it.input is com.pod.app.bridge.NotificationGateInput.Reset }
            }
            val resetsBeforePreference = core.notificationDispatchCalls.count { it.input is com.pod.app.bridge.NotificationGateInput.Reset }
            notifier.clear()

            core.simulateIncomingMessage("c1", "before mute")
            assertEquals(1, notifier.sent.size, "初始消息应 Show")
            val shown = notifier.sent.single()

            // pin pref：不改 gate/meta、不取消通知、不 Reset。
            core.setConversationPinned("c1", true, atMs = 123L)
            awaitUntil(description = "pin pref processed") { core.setConversationPinnedCalls.isNotEmpty() }
            yield()
            assertEquals(1, notifier.sent.size)
            assertTrue(notifier.cancelled.none { it == "c1" }, "pin 不得取消通知")
            assertEquals(resetsBeforePreference, core.notificationDispatchCalls.count { it.input is com.pod.app.bridge.NotificationGateInput.Reset }, "pin pref 不 Reset gate")

            // muted=true：同一 worker 更新 meta → cancel 当前通知一次；不 Reset/不清 dedupe。
            core.setConversationMuted("c1", true)
            awaitUntil(description = "mute pref cancels current notification") {
                notifier.cancelled.count { it == "c1" } == 1
            }
            assertEquals(1, notifier.cancelled.count { it == "c1" }, "mute 只取消一次")
            assertEquals(1, notifier.sent.size, "mute 不补发旧通知")
            assertEquals(resetsBeforePreference, core.notificationDispatchCalls.count { it.input is com.pod.app.bridge.NotificationGateInput.Reset }, "mute pref 不 Reset gate/不清 dedupe")

            // 后续新消息：gate 读 meta.muted=true → None（不给通知）。
            core.simulateIncomingMessage("c1", "muted message")
            awaitUntil(description = "muted message reached gate") {
                core.notificationDispatchCalls.any {
                    (it.input as? com.pod.app.bridge.NotificationGateInput.MessageAppended)?.message?.text == "muted message"
                }
            }
            assertTrue(notifier.cancelled.count { it == "c1" } == 1)
            assertEquals(1, notifier.sent.size, "muted 后新消息不 Show")
            val mutedCall = core.notificationDispatchCalls.last {
                (it.input as? com.pod.app.bridge.NotificationGateInput.MessageAppended)?.message?.text == "muted message"
            }
            val mutedAppend = mutedCall.input as com.pod.app.bridge.NotificationGateInput.MessageAppended
            assertTrue(mutedAppend.conversation.muted, "coordinator 必须把 pref.muted 更新进 gate meta")
            assertEquals(shown.content.title, mutedAppend.conversation.title)

            // DeviceRequest 不走 muted：仍 Show Pod系统。
            core.simulateDeviceRequest(event = "created", requestId = "dr-muted-test")
            awaitUntil(description = "device request still notifies while muted") {
                notifier.sent.any { it.conversationId == PodSystemContract.CONVERSATION_ID }
            }
            assertTrue(notifier.sent.any { it.conversationId == PodSystemContract.CONVERSATION_ID })

            // unmute → 新消息重新可 Show（gate 的 last/seen 未清，新 seq 正常）。
            core.setConversationMuted("c1", false)
            awaitUntil(description = "unmute pref processed") {
                core.notificationDispatchCalls.any {
                    (it.input as? com.pod.app.bridge.NotificationGateInput.MessageAppended)?.conversation?.muted == false
                } || notifier.sent.size == 2
            }
            val beforeUnmute = notifier.sent.size
            core.simulateIncomingMessage("c1", "after unmute")
            awaitUntil(description = "unmuted message shows") { notifier.sent.size > beforeUnmute }
            assertTrue(notifier.sent.last().content.body.contains("after unmute"))
        } finally {
            job.cancel()
            scope.cancel()
            core.stop()
        }
    }

    @Test
    fun `preference event with cache miss creates muted placeholder meta then message is suppressed`() = runBlocking {
        val core = FakePodCoreClient()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val notifier = RecordingNotifier()
        val prefs = InMemoryAppPrefs()
        var clock = 0L
        val job = scope.launch {
            NotificationCoordinator(
                core = core,
                prefs = prefs,
                notifier = notifier,
                isAppVisible = { false },
                activeConversationId = { null },
                isSystemNotificationEnabled = { true },
                nowMs = { clock += 2_000L; clock },
            ).run()
        }
        try {
            core.start()
            installNotificationGate(core)
            awaitUntil(description = "bootstrap") { core.notificationDispatchCalls.isNotEmpty() }
            notifier.clear()
            // 无任何 ConversationChanged/preload meta：直接消费 pref(cX, muted=true) → placeholder。
            core.emitCoreEventForTest(CoreEvent.ConversationPreferenceChanged("cX", pinnedAt = null, muted = true))
            core.emitCoreEventForTest(
                CoreEvent.MessageAppended(
                    testMessage(
                        conversationId = "cX",
                        messageId = "mx-3",
                        seq = 3L,
                        text = "cache miss muted",
                    ),
                    replay = false,
                ),
            )
            awaitUntil(description = "cache miss message reached gate") {
                core.notificationDispatchCalls.any {
                    (it.input as? com.pod.app.bridge.NotificationGateInput.MessageAppended)?.message?.conversationId == "cX"
                }
            }
            val call = core.notificationDispatchCalls.last {
                (it.input as? com.pod.app.bridge.NotificationGateInput.MessageAppended)?.message?.conversationId == "cX"
            }
            val append = call.input as com.pod.app.bridge.NotificationGateInput.MessageAppended
            assertTrue(append.conversation.muted, "cache miss pref 写 muted placeholder")
            assertEquals("", append.conversation.title)
            assertEquals(false, append.conversation.isGroup)
            assertEquals(0L, append.conversation.unreadCount)
            assertTrue(notifier.sent.none { it.conversationId == "cX" })
        } finally {
            job.cancel()
            scope.cancel()
            core.stop()
        }
    }
}
