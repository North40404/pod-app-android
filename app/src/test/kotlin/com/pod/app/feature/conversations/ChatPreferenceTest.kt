package com.pod.app.feature.conversations

import com.pod.app.bridge.CoreEvent
import com.pod.app.bridge.CoreEventRecorder
import com.pod.app.bridge.CoreFailure
import com.pod.app.bridge.FakePodCoreConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking

/** FFI19 pin/mute：ChatUiState 初始/事件收敛、菜单动作、in-flight/错误、H5 事件顺序。 */
class ChatPreferenceTest {

    @Test
    fun `initial state reflects pinnedAt and muted from conversation summary`() = runBlocking {
        val scope = testScope()
        val client = startedClient()
        try {
            client.setPinnedAtForTest("c1", 500L)
            client.setConversationMuted("c1", true)
            val vm = ChatViewModel(conversationId = "c1", client = client, externalScope = scope)
            val loaded = awaitChatState(vm) { it.pinnedAt == 500L && it.muted }
            assertEquals(500L, loaded.pinnedAt)
            assertTrue(loaded.muted)
            assertFalse(loaded.preferenceInFlight)
            assertTrue(ChatMenuAction.PIN in ChatMenuLogic.actions(loaded))
            assertTrue(ChatMenuAction.MUTE in ChatMenuLogic.actions(loaded))
        } finally {
            scope.cancel()
            client.stop()
        }
    }

    @Test
    fun `pin menu action calls core setter and converges through pref event and snapshot`() = runBlocking {
        val scope = testScope()
        val client = startedClient()
        val recorder = CoreEventRecorder(client)
        try {
            val vm = ChatViewModel(conversationId = "c1", client = client, externalScope = scope, now = { 7_777L })
            awaitChatState(vm) { it.phase == ChatPhase.CONTENT && it.titleResolved }
            assertEquals(null, vm.state.value.pinnedAt)

            vm.onMenuAction(ChatMenuAction.PIN)
            val pinned = awaitChatState(vm) { it.pinnedAt != null && !it.preferenceInFlight }
            assertEquals(7_777L, pinned.pinnedAt, "core token 由 atMs 决定；host 不自行计算")
            assertEquals(Triple("c1", true, 7_777L), client.setConversationPinnedCalls.last())
            val prefIndex = recorder.events.indexOfFirst { it is CoreEvent.ConversationPreferenceChanged }
            val changedIndex = recorder.events.indexOfLast { it is CoreEvent.ConversationsChanged }
            assertTrue(prefIndex >= 0 && prefIndex < changedIndex, "pref 必须先于 ConversationsChanged")
            val pref = recorder.events[prefIndex] as CoreEvent.ConversationPreferenceChanged
            assertEquals("c1", pref.conversationId)
            assertEquals(7_777L, pref.pinnedAt)
            assertEquals(false, pref.muted)

            vm.onMenuAction(ChatMenuAction.PIN)
            val unpinned = awaitChatState(vm) { it.pinnedAt == null && !it.preferenceInFlight }
            assertNull(unpinned.pinnedAt)
            assertEquals(Triple("c1", false, 7_777L), client.setConversationPinnedCalls.last())
        } finally {
            recorder.close()
            scope.cancel()
            client.stop()
        }
    }

    @Test
    fun `mute menu action toggles muted without changing unread or readSeq`() = runBlocking {
        val scope = testScope()
        val client = startedClient()
        try {
            val vm = ChatViewModel(conversationId = "c1", client = client, externalScope = scope)
            val before = awaitChatState(vm) { it.phase == ChatPhase.CONTENT }
            val beforeUnread = before.unreadCount
            val beforeReadSeq = before.readSeq

            vm.onMenuAction(ChatMenuAction.MUTE)
            val muted = awaitChatState(vm) { it.muted && !it.preferenceInFlight }
            assertTrue(muted.muted)
            assertEquals(beforeUnread, muted.unreadCount, "mute 不改 unread")
            assertEquals(beforeReadSeq, muted.readSeq, "mute 不改 readSeq")
            assertEquals("c1" to true, client.setConversationMutedCalls.last())

            vm.onMenuAction(ChatMenuAction.MUTE)
            val unmuted = awaitChatState(vm) { !it.muted && !it.preferenceInFlight }
            assertFalse(unmuted.muted)
            assertEquals("c1" to false, client.setConversationMutedCalls.last())
            assertEquals(beforeUnread, unmuted.unreadCount)
        } finally {
            scope.cancel()
            client.stop()
        }
    }

    @Test
    fun `preference setter failure clears in-flight and keeps previous state with notice`() = runBlocking {
        val scope = testScope()
        val client = startedClient()
        try {
            val vm = ChatViewModel(conversationId = "c1", client = client, externalScope = scope)
            awaitChatState(vm) { it.phase == ChatPhase.CONTENT }
            client.failNextSetConversationMuted = CoreFailure.Backpressure("busy")
            vm.onMenuAction(ChatMenuAction.MUTE)
            val failed = awaitChatState(vm) { !it.preferenceInFlight && it.notice != null }
            assertFalse(failed.muted, "失败不得乐观改状态")
            val notice = assertNotNull(failed.notice)
            assertEquals("backpressure", notice.code)
            assertEquals(1, client.setConversationMutedCalls.size)
        } finally {
            scope.cancel()
            client.stop()
        }
    }

    @Test
    fun `preference in-flight disables menu and blocks duplicate setter calls`() = runBlocking {
        val scope = testScope()
        val client = startedClient(FakePodCoreConfig(commandDelayMs = 80L))
        try {
            val vm = ChatViewModel(conversationId = "c1", client = client, externalScope = scope)
            awaitChatState(vm) { it.phase == ChatPhase.CONTENT && it.titleResolved }
            vm.onMenuAction(ChatMenuAction.MUTE)
            assertTrue(vm.state.value.preferenceInFlight)
            assertFalse(vm.state.value.menuActionsEnabled)
            // 在途重复点击：menuActionsEnabled=false → 必须被忽略，不产生第二个 setter 调用。
            vm.onMenuAction(ChatMenuAction.MUTE)
            val muted = awaitChatState(vm) { it.muted && !it.preferenceInFlight }
            assertTrue(muted.muted)
            assertEquals(1, client.setConversationMutedCalls.size, "in-flight 期间重复菜单动作必须被拦截")
        } finally {
            scope.cancel()
            client.stop()
        }
    }
}
