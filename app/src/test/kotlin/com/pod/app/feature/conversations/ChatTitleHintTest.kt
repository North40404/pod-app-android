package com.pod.app.feature.conversations

import com.pod.app.bridge.ConversationSummary
import com.pod.app.bridge.ConversationType
import com.pod.app.bridge.FakePodCoreConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking

/**
 * task-104：聊天页标题预填/加载占位回归。
 * - 有 titleHint（列表行 / 联系人 agent name）→ 首帧 state.title 已真名，不闪“会话”；
 * - 无 hint → 加载期间 ChatTitleLogic 给中性占位（不是 conversations_title 兜底）；
 * - 真实 meta 到达 → 真名；meta 已解析但 title 为空 → 才按现状 fallback；
 * - hint 只属于该 ChatViewModel，不向另一个会话泄漏。
 */
class ChatTitleHintTest {

    private val fallback = "会话"

    @Test
    fun `title display never uses conversations fallback before title is resolved`() {
        assertEquals(
            ChatTitleLogic.LOADING_PLACEHOLDER,
            ChatTitleLogic.displayTitle(ChatUiState(conversationId = "c1"), fallback),
            "无 hint 且 meta 未到：中性占位，不显示“会话”",
        )
        assertNotEquals(fallback, ChatTitleLogic.displayTitle(ChatUiState(conversationId = "c1"), fallback))
        assertEquals(
            "列表里的真名",
            ChatTitleLogic.displayTitle(ChatUiState(conversationId = "c1", title = "列表里的真名"), fallback),
            "有 hint 的初始 state 直接显示真名",
        )
        assertEquals(
            "真实标题",
            ChatTitleLogic.displayTitle(
                ChatUiState(conversationId = "c1", title = "真实标题", titleResolved = true),
                fallback,
            ),
        )
        assertEquals(
            fallback,
            ChatTitleLogic.displayTitle(
                ChatUiState(conversationId = "c1", title = "", titleResolved = true),
                fallback,
            ),
            "真实 title 加载完仍为空 → 才按现状用 conversations_title 兜底",
        )
    }

    @Test
    fun `hint prefills first frame and real meta replaces it`() = runBlocking {
        val scope = testScope()
        val client = startedClient(FakePodCoreConfig(commandDelayMs = 80L))
        try {
            val viewModel = ChatViewModel(
                conversationId = "c1",
                client = client,
                externalScope = scope,
                titleHint = "列表里的真名",
            )
            val first = viewModel.state.value
            assertEquals("列表里的真名", first.title, "有 hint：构造后首帧 state.title 已是真名")
            assertFalse(first.titleResolved, "真实 meta 尚未返回（延迟中）")
            assertEquals(ChatPhase.LOADING, first.phase)
            assertEquals("列表里的真名", ChatTitleLogic.displayTitle(first, fallback))

            val loaded = awaitChatState(viewModel) { it.titleResolved }
            assertEquals("小助手", loaded.title, "真实 meta 到达后以 core title 为准")
            assertEquals("小助手", ChatTitleLogic.displayTitle(loaded, fallback))
        } finally {
            scope.cancel()
            client.stop()
        }
    }

    @Test
    fun `without hint loading shows neutral placeholder then real title`() = runBlocking {
        val scope = testScope()
        val client = startedClient(FakePodCoreConfig(commandDelayMs = 80L))
        try {
            val viewModel = ChatViewModel(conversationId = "c1", client = client, externalScope = scope)
            val first = viewModel.state.value
            assertEquals("", first.title)
            assertFalse(first.titleResolved)
            assertEquals(ChatTitleLogic.LOADING_PLACEHOLDER, ChatTitleLogic.displayTitle(first, fallback))
            assertNotEquals(fallback, ChatTitleLogic.displayTitle(first, fallback), "加载中不得显示“会话”占位")

            val loaded = awaitChatState(viewModel) { it.titleResolved }
            assertEquals("小助手", loaded.title)
            assertEquals("小助手", ChatTitleLogic.displayTitle(loaded, fallback))
        } finally {
            scope.cancel()
            client.stop()
        }
    }

    @Test
    fun `resolved but empty real title falls back only after meta completes`() = runBlocking {
        val scope = testScope()
        val client = startedClient(FakePodCoreConfig(commandDelayMs = 80L))
        try {
            client.seedConversationsForOrderForTest(
                listOf(
                    ConversationSummary(
                        conversationId = "c1",
                        type = ConversationType.DM_AGENT,
                        title = "",
                        lastSeq = 45L,
                        readSeq = 43L,
                        unreadCount = 2,
                        lastMessageAt = 1_760_000_000_000L,
                        lastPreview = "历史消息",
                    ),
                ),
            )
            val viewModel = ChatViewModel(conversationId = "c1", client = client, externalScope = scope)
            assertEquals(
                ChatTitleLogic.LOADING_PLACEHOLDER,
                ChatTitleLogic.displayTitle(viewModel.state.value, fallback),
                "meta 未完成前不能提前显示“会话”",
            )
            val loaded = awaitChatState(viewModel) { it.titleResolved }
            assertEquals("", loaded.title, "真实 summary.title 为空：state 保持空")
            assertEquals(fallback, ChatTitleLogic.displayTitle(loaded, fallback), "解析完成且空 → 现状 fallback")
        } finally {
            scope.cancel()
            client.stop()
        }
    }

    @Test
    fun `titleHint is per conversation and does not leak to another ViewModel`() = runBlocking {
        val scope = testScope()
        val client = startedClient(FakePodCoreConfig(commandDelayMs = 80L))
        try {
            val c1 = ChatViewModel(
                conversationId = "c1",
                client = client,
                externalScope = scope,
                titleHint = "只属于 c1",
            )
            val c2 = ChatViewModel(conversationId = "c2", client = client, externalScope = scope)
            assertEquals("只属于 c1", c1.state.value.title)
            assertEquals("", c2.state.value.title, "c2 无 hint 时不能拿到 c1 的标题（无全局变量）")
            assertTrue(ChatTitleLogic.displayTitle(c2.state.value, fallback) != "只属于 c1")
        } finally {
            scope.cancel()
            client.stop()
        }
    }

    @Test
    fun `hint is only a prefill and a resolved empty real title falls back`() = runBlocking {
        val scope = testScope()
        val client = startedClient(FakePodCoreConfig(commandDelayMs = 80L))
        try {
            client.seedConversationsForOrderForTest(
                listOf(
                    ConversationSummary(
                        conversationId = "c1",
                        type = ConversationType.DM_AGENT,
                        title = "",
                        lastSeq = 45L,
                        readSeq = 43L,
                        unreadCount = 2,
                        lastMessageAt = 1_760_000_000_000L,
                        lastPreview = "历史消息",
                    ),
                ),
            )
            val viewModel = ChatViewModel(
                conversationId = "c1",
                client = client,
                externalScope = scope,
                titleHint = "联系人里的名字",
            )
            assertEquals("联系人里的名字", viewModel.state.value.title, "首帧用 hint 预填")
            val loaded = awaitChatState(viewModel) { it.titleResolved }
            assertEquals("", loaded.title, "真实 summary.title 为空 → hint 仅作预填，被解析结果取代")
            assertEquals(fallback, ChatTitleLogic.displayTitle(loaded, fallback), "解析完成且真实 title 为空 → 现状 fallback")
        } finally {
            scope.cancel()
            client.stop()
        }
    }

}
