package com.pod.app.bridge

import com.pod.core.FfiException
import com.pod.core.FfiGroupSettings
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/** FFI interface 13：六个群管理方法的 1:1 转发、GroupSettings/Patch 映射与错误映射。 */
class UniffiPodCoreClientGroupTest {

    private suspend fun failureOf(block: suspend () -> Unit): CoreFailure =
        try {
            block()
            error("expected CoreException")
        } catch (e: CoreException) {
            e.failure
        }

    private fun sampleGroup(): com.pod.core.FfiConversationSummary = ffiGroupSummary(
        conversationId = "g1",
        title = "三人小组",
        members = listOf(
            conversationMember(
                kind = "account", id = "acc0000000001", role = "owner",
                displayName = "我", joinedAt = 100L,
            ),
            conversationMember(
                kind = "agent", id = "a1", role = "member",
                displayName = "小助手", joinedAt = 101L,
            ),
        ),
        settings = FfiGroupSettings("owner_only", true, 50L),
    )

    @Test
    fun mapsAndForwardsAllSixGroupMethods() = runBlocking {
        val h = ClientHarness()
        try {
            h.start()
            val sample = sampleGroup()
            h.handle.createGroupResult = sample
            val created = h.client.createGroup(
                name = "三人小组",
                agentIds = listOf("a1"),
                settings = GroupSettingsPatch(agentInviteEnabled = true),
            )
            assertEquals("g1", created.conversationId)
            assertEquals(ConversationType.GROUP, created.type)
            assertEquals("三人小组", created.title)
            assertEquals(2, created.members.size)
            assertEquals(101L, created.members[1].joinedAt)
            assertEquals(GroupSettings("owner_only", true, 50L), assertNotNull(created.settings))
            val createCall = h.handle.createGroupCalls.single()
            assertEquals("三人小组", createCall.first)
            assertEquals(listOf("a1"), createCall.second)
            assertEquals(true, createCall.third?.agentInviteEnabled)
            assertNull(createCall.third?.userInvitePolicy)

            h.handle.createGroupResult = ffiGroupSummary("g2", "空群", settings = FfiGroupSettings("owner_only", true, 50L))
            h.client.createGroup("空群", emptyList(), settings = null)
            assertNull(h.handle.createGroupCalls.last().third, "create settings=null 保持 None（默认由 server 定）")

            h.handle.renameGroupResult = ffiGroupSummary("g1", "新群名", sample.members, sample.settings!!)
            val renamed = h.client.renameGroup("g1", "新群名")
            assertEquals("新群名", renamed.title)
            assertEquals("g1" to "新群名", h.handle.renameGroupCalls.single())

            h.handle.updateGroupSettingsResult = FfiGroupSettings("owner_only", false, 50L)
            val updated = h.client.updateGroupSettings(
                "g1",
                GroupSettingsPatch(agentInviteEnabled = false),
            )
            assertEquals(GroupSettings("owner_only", false, 50L), updated)
            val patchCall = h.handle.updateGroupSettingsCalls.single()
            assertEquals("g1", patchCall.first)
            assertNull(patchCall.second.userInvitePolicy)
            assertEquals(false, patchCall.second.agentInviteEnabled)

            h.handle.addGroupAgentResult = sample
            assertEquals("g1", h.client.addGroupAgent("g1", "a1").conversationId)
            assertEquals("g1" to "a1", h.handle.addGroupAgentCalls.single())

            h.handle.removeGroupMemberResult = sample
            assertEquals(
                "g1",
                h.client.removeGroupMember("g1", MemberKind.AGENT.wire, "a1").conversationId,
            )
            assertEquals(Triple("g1", "agent", "a1"), h.handle.removeGroupMemberCalls.single())

            h.client.dissolveGroup("g1")
            assertEquals(listOf("g1"), h.handle.dissolveGroupCalls)
            assertTrue(h.handle.calls.containsAll(listOf("createGroup", "renameGroup", "updateGroupSettings", "addGroupAgent", "removeGroupMember", "dissolveGroup")))
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun refreshConversationsExposesServerActiveSnapshotForContactsFilter() = runBlocking {
        val h = ClientHarness()
        try {
            h.start()
            val active = ffiGroupSummary("g1", "仍然活跃的群")
            h.handle.refreshConversationsResult = listOf(active)
            val rows = h.client.refreshConversations(77)
            assertEquals(1, rows.size)
            assertEquals("g1", rows.single().conversationId)
            assertEquals(ConversationType.GROUP, rows.single().type)
            assertEquals("仍然活跃的群", rows.single().title)
            assertEquals(77u, h.handle.refreshConversationLimits.last())

            h.handle.refreshConversationsFailure = FfiException.Protocol("unavailable", 503, "down", true, null)
            val failure = failureOf { h.client.refreshConversations() }
            assertEquals("unavailable", failure.code)
            assertTrue(failure.retryable)
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun groupErrorsMapThroughExistingCoreFailure() = runBlocking {
        val h = ClientHarness()
        try {
            h.start()
            h.handle.createGroupFailure = FfiException.Protocol(
                "agent_invite_disabled", 403, "已关闭", false, null,
            )
            val failure = failureOf { h.client.createGroup("三人组", listOf("a1")) }
            assertTrue(failure is CoreFailure.Protocol)
            assertEquals(CoreErrorCodes.AGENT_INVITE_DISABLED, failure.code)
            assertEquals(403, failure.status)
            assertFalse(failure.retryable)

            h.handle.renameGroupFailure = FfiException.Protocol("not_group_owner", 403, "no", false, null)
            assertEquals(CoreErrorCodes.NOT_GROUP_OWNER, failureOf { h.client.renameGroup("g1", "x") }.code)

            h.handle.removeGroupMemberFailure = FfiException.Protocol("cannot_remove_owner", 403, "no", false, null)
            assertEquals(
                CoreErrorCodes.CANNOT_REMOVE_OWNER,
                failureOf { h.client.removeGroupMember("g1", "account", "acc1") }.code,
            )

            h.handle.dissolveGroupFailure = FfiException.Protocol("group_not_found", 404, "gone", false, null)
            assertEquals(CoreErrorCodes.GROUP_NOT_FOUND, failureOf { h.client.dissolveGroup("g1") }.code)
        } finally {
            h.client.stop()
            h.close()
        }
    }
}
