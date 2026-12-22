package com.pod.app.bridge

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/** FakePodCoreClient 群聊一期：单人 owner + 自有 agents、settings、邀请/移除/解散、错误码与单一 DTO 快照。 */
class FakePodCoreClientGroupTest {

    private suspend fun failureOf(block: suspend () -> Unit): CoreFailure =
        try {
            block()
            error("expected CoreException")
        } catch (e: CoreException) {
            e.failure
        }

    @Test
    fun groupAdminLifecycleUsesConversationMembersAndSettingsSingleSource() = runBlocking {
        val client = FakePodCoreClient()
        client.start()
        val log = EventLog(client)
        try {
            val me = (client.sessionState.value as SessionState.Authenticated).account.accountId
            val a2 = client.createAgent("第二助手", "private")
            assertEquals("a2", a2.agentId)

            val group = client.createGroup(" 产品小组 ", listOf("a1", "a2"))
            assertEquals("g1", group.conversationId)
            assertEquals(ConversationType.GROUP, group.type)
            assertEquals("产品小组", group.title)
            assertEquals(3, group.members.size)
            val owner = group.members.single { it.kind == MemberKind.ACCOUNT && it.role == MemberRole.OWNER }
            assertEquals(me, owner.id)
            assertTrue(group.members.filter { it.kind == MemberKind.AGENT }.all { it.joinedAt > 0L })
            val settings = assertNotNull(group.settings)
            assertEquals("owner_only", settings.userInvitePolicy)
            assertTrue(settings.agentInviteEnabled)
            assertEquals(50L, settings.maxMembers)
            assertEquals(group, client.conversations().single { it.conversationId == "g1" })
            assertTrue(log.events.any { it is CoreEvent.ConversationsChanged })
            assertTrue(log.events.none { it is CoreEvent.ConversationChanged }, "群操作沿用 core ConversationsChanged 快照刷新")

            log.clear()
            val renamed = client.renameGroup("g1", "新群名")
            assertEquals("新群名", renamed.title)
            assertEquals("新群名", client.conversations().single { it.conversationId == "g1" }.title)
            assertTrue(log.events.any { it is CoreEvent.ConversationsChanged })

            val disabled = client.updateGroupSettings("g1", GroupSettingsPatch(agentInviteEnabled = false))
            assertFalse(disabled.agentInviteEnabled)
            assertEquals("owner_only", disabled.userInvitePolicy)
            assertEquals(50L, disabled.maxMembers)
            assertEquals(disabled, client.conversations().single { it.conversationId == "g1" }.settings)

            val a3 = client.createAgent("第三助手", "private")
            val blocked = failureOf { client.addGroupAgent("g1", a3.agentId) }
            assertTrue(blocked is CoreFailure.Protocol)
            assertEquals(CoreErrorCodes.AGENT_INVITE_DISABLED, blocked.code)
            assertEquals(403, blocked.status)

            client.updateGroupSettings("g1", GroupSettingsPatch(agentInviteEnabled = true))
            val added = client.addGroupAgent("g1", a3.agentId)
            assertEquals(4, added.members.size)
            assertTrue(added.members.any { it.kind == MemberKind.AGENT && it.id == a3.agentId })
            val duplicate = failureOf { client.addGroupAgent("g1", a3.agentId) }
            assertEquals(CoreErrorCodes.ALREADY_MEMBER, duplicate.code)
            assertEquals(409, duplicate.status)

            val removed = client.removeGroupMember("g1", MemberKind.AGENT.wire, "a1")
            assertEquals(3, removed.members.size)
            assertTrue(removed.members.none { it.kind == MemberKind.AGENT && it.id == "a1" })
            val ownerRemoval = failureOf {
                client.removeGroupMember("g1", MemberKind.ACCOUNT.wire, me)
            }
            assertEquals(CoreErrorCodes.CANNOT_REMOVE_OWNER, ownerRemoval.code)
            assertEquals(403, ownerRemoval.status)

            val incoming = client.simulateIncomingMessage(
                "g1",
                "大家好",
                sender = MessageSender(SenderKind.AGENT, "a2", "第二助手"),
            )
            assertEquals("第二助手", incoming.sender.displayName)
            assertEquals("g1", client.messagesLatest("g1", 50).messages.last().conversationId)

            client.dissolveGroup("g1")
            assertTrue(client.conversations().none { it.conversationId == "g1" })
            val gone = failureOf { client.renameGroup("g1", "已解散") }
            assertTrue(gone is CoreFailure.Protocol)
            assertEquals(CoreErrorCodes.GROUP_NOT_FOUND, gone.code)
            assertEquals(404, gone.status)
        } finally {
            log.close()
            client.stop()
        }
    }

    @Test
    fun groupCreateAndSettingsValidationMirrorServerErrors() = runBlocking {
        val client = FakePodCoreClient()
        client.start()
        try {
            val emptyName = failureOf { client.createGroup("   ", emptyList()) }
            assertTrue(emptyName is CoreFailure.Protocol)
            assertEquals(CoreErrorCodes.INVALID_GROUP_NAME, emptyName.code)
            assertEquals(400, emptyName.status)

            val invalidMember = failureOf { client.createGroup("x", listOf("no-such-agent")) }
            assertEquals(CoreErrorCodes.INVALID_MEMBER, invalidMember.code)
            assertEquals(400, invalidMember.status)

            val inviteDisabled = failureOf {
                client.createGroup("x", listOf("a1"), GroupSettingsPatch(agentInviteEnabled = false))
            }
            assertEquals(CoreErrorCodes.AGENT_INVITE_DISABLED, inviteDisabled.code)
            assertEquals(403, inviteDisabled.status)

            val onlyOwner = client.createGroup("只有我", emptyList())
            assertEquals("g1", onlyOwner.conversationId)
            assertEquals(1, onlyOwner.members.size)
            assertEquals(MemberRole.OWNER, onlyOwner.members.single().role)
            assertEquals("只有我", onlyOwner.title)
            assertEquals(50L, onlyOwner.settings?.maxMembers)

            val emptyPatch = failureOf { client.updateGroupSettings("g1", GroupSettingsPatch()) }
            assertEquals(CoreErrorCodes.INVALID_REQUEST, emptyPatch.code)
            assertEquals(400, emptyPatch.status)
            val badPolicy = failureOf {
                client.updateGroupSettings("g1", GroupSettingsPatch(userInvitePolicy = "anyone"))
            }
            assertEquals(CoreErrorCodes.INVALID_REQUEST, badPolicy.code)

            val allMembers = client.updateGroupSettings(
                "g1",
                GroupSettingsPatch(userInvitePolicy = "all_members"),
            )
            assertEquals("all_members", allMembers.userInvitePolicy)
            assertTrue(allMembers.agentInviteEnabled)

            client.failNextCreateGroup = CoreFailure.Protocol("unavailable", 503, "busy", true)
            val injected = failureOf { client.createGroup("失败一次", emptyList()) }
            assertEquals("unavailable", injected.code)
            assertEquals(3, client.conversations().size, "失败不得留下半成品群")
            val after = client.createGroup("恢复", emptyList())
            assertEquals("g2", after.conversationId)
        } finally {
            client.stop()
        }
    }

    @Test
    fun groupMemberLimitAndRemoveMissingMemberAreServerShaped() = runBlocking {
        val client = FakePodCoreClient()
        client.start()
        try {
            val group = client.createGroup("限额组", emptyList())
            assertEquals(50L, group.settings?.maxMembers)
            // Fake 按 settings.maxMembers 计数（owner 也计入）；直接验证 50 上限语义。
            val added = mutableListOf<String>()
            for (i in 1..49) {
                val agent = client.createAgent("批量$i", "private")
                val summary = client.addGroupAgent(group.conversationId, agent.agentId)
                added += agent.agentId
                assertEquals(1 + i, summary.members.size)
            }
            val lastAgent = client.createAgent("第50位", "private")
            val limit = failureOf { client.addGroupAgent(group.conversationId, lastAgent.agentId) }
            assertEquals(CoreErrorCodes.MEMBER_LIMIT_EXCEEDED, limit.code)
            assertEquals(409, limit.status)
            val missing = failureOf {
                client.removeGroupMember(group.conversationId, MemberKind.AGENT.wire, "missing")
            }
            assertEquals(CoreErrorCodes.GROUP_NOT_FOUND, missing.code)
            assertEquals(404, missing.status)
        } finally {
            client.stop()
        }
    }
}
