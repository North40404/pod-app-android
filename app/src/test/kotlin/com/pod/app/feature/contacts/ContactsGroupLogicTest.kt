package com.pod.app.feature.contacts

import com.pod.app.R
import com.pod.app.bridge.ConversationMember
import com.pod.app.bridge.ConversationSummary
import com.pod.app.bridge.ConversationType
import com.pod.app.bridge.GroupSettings
import com.pod.app.bridge.MemberKind
import com.pod.app.bridge.MemberRole
import com.pod.app.ui.accessibility.SemanticIds
import com.pod.app.ui.text.resolveForTest
import com.pod.app.ui.text.uiText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 联系人页群聊目录纯逻辑：members/settings 单一来源、hidden 差集、活跃过滤与降级。 */
class ContactsGroupLogicTest {

    private fun group(
        id: String,
        title: String = "群$id",
        memberCount: Int = 2,
        maxMembers: Long? = 50L,
    ): ConversationSummary {
        val members = buildList {
            add(ConversationMember(MemberKind.ACCOUNT, "acc-me", MemberRole.OWNER, "我"))
            repeat((memberCount - 1).coerceAtLeast(0)) { i ->
                add(ConversationMember(MemberKind.AGENT, "a$i", MemberRole.MEMBER, "助手$i"))
            }
        }
        return ConversationSummary(
            conversationId = id,
            type = ConversationType.GROUP,
            title = title,
            members = members,
            settings = maxMembers?.let { GroupSettings("owner_only", true, it) },
        )
    }

    private fun dm(id: String = "c1"): ConversationSummary =
        ConversationSummary(conversationId = id, type = ConversationType.DM_AGENT, title = "小助手")

    @Test
    fun derivesMemberCountAndMaxFromConversationSingleSourceAndMarksHiddenByDifference() {
        val g1 = group("g1", "项目组", memberCount = 3, maxMembers = 50L)
        val g2 = group("g2", "暗号组", memberCount = 1, maxMembers = 50L)
        val rows = ContactsGroupLogic.groupRows(
            includingHidden = listOf(g1, g2, dm()),
            visible = listOf(dm(), g1),
            accountId = "acc-me",
            activeGroupIds = setOf("g1", "g2"),
        )
        assertEquals(2, rows.size)
        val r1 = rows.single { it.conversationId == "g1" }
        assertEquals("项目组", r1.title)
        assertEquals(3, r1.memberCount, "成员数来自 Conversation.members.size")
        assertEquals(50L, r1.maxMembers, "上限来自 Conversation.settings.maxMembers")
        assertFalse(r1.hidden)
        val r2 = rows.single { it.conversationId == "g2" }
        assertEquals(1, r2.memberCount)
        assertTrue(r2.hidden, "includingHidden 有、visible 没有 → 已隐藏")
    }

    @Test
    fun filtersDissolvedHiddenGroupsUsingActiveSnapshotButKeepsVisibleGroups() {
        val visible = group("g1")
        val hiddenActive = group("g2")
        val dissolved = group("g3", "已解散")
        val rows = ContactsGroupLogic.groupRows(
            includingHidden = listOf(visible, hiddenActive, dissolved),
            visible = listOf(visible),
            accountId = "acc-me",
            activeGroupIds = setOf("g1", "g2"),
        )
        assertEquals(listOf("g1", "g2"), rows.map { it.conversationId })
        assertTrue(rows.single { it.conversationId == "g2" }.hidden)

        // 服务端 active 快照可能滞后：visible 列表中的新群始终保留，不会误滤。
        val withStaleSnapshot = ContactsGroupLogic.groupRows(
            includingHidden = listOf(visible, hiddenActive),
            visible = listOf(visible),
            accountId = "acc-me",
            activeGroupIds = emptySet(),
        )
        assertEquals(listOf("g1"), withStaleSnapshot.map { it.conversationId })
    }

    @Test
    fun nullActiveSnapshotFallsBackToLocalKnownGroupsLikeWindows() {
        val visible = group("g1")
        val hidden = group("g2")
        val rows = ContactsGroupLogic.groupRows(
            includingHidden = listOf(visible, hidden),
            visible = listOf(visible),
            accountId = "acc-me",
            activeGroupIds = null,
        )
        assertEquals(listOf("g1", "g2"), rows.map { it.conversationId })
        assertFalse(rows[0].hidden)
        assertTrue(rows[1].hidden)
    }

    @Test
    fun contactsGroupSemanticTagsAreStableAndUnique() {
        val ids = listOf(
            SemanticIds.CONTACTS_MY_AGENTS_HEADER,
            SemanticIds.CONTACTS_GROUPS_HEADER,
            SemanticIds.CONTACTS_GROUPS_EMPTY,
            SemanticIds.CONTACTS_MY_AGENTS_EMPTY,
            SemanticIds.contactGroupRow("g1"),
            SemanticIds.contactGroupInfo("g1"),
            SemanticIds.contactGroupHiddenBadge("g1"),
            SemanticIds.contactGroupMembers("g1"),
            SemanticIds.CONTACTS_REFRESH,
            SemanticIds.CONTACTS_NEW_AGENT,
            SemanticIds.CONTACTS_ME_ROW,
            SemanticIds.contactRow("a1"),
            SemanticIds.contactEdit("a1"),
        )
        assertEquals(ids.size, ids.toSet().size, "contacts parity tags must not collide")
        assertTrue(ids.all { it.startsWith("contacts.") })
        assertEquals("contacts.group.row.g1", SemanticIds.contactGroupRow("g1"))
        assertEquals("contacts.group.info.g1", SemanticIds.contactGroupInfo("g1"))
    }

    @Test
    fun groupEditAndViewCopyMatchOwnerAndMemberBranches() {
        // owner 与 AgentRow 的「编辑」文字一致；群友为「查看」；内容描述都带群名以区分多个群。
        assertEquals("编辑", uiText(R.string.contacts_action_edit).resolveForTest())
        assertEquals("查看", uiText(R.string.contacts_group_action_view).resolveForTest())
        assertEquals(
            "编辑群聊『暗号组』",
            uiText(R.string.contacts_group_edit_action, "暗号组").resolveForTest(),
        )
        assertEquals(
            "查看群聊信息『暗号组』",
            uiText(R.string.contacts_group_view_info_action, "暗号组").resolveForTest(),
        )
        assertEquals("contacts.group.info.g1", SemanticIds.contactGroupInfo("g1"))
    }

    @Test
    fun ownerAndMemberActionsComeFromMembersAndAccountIdWithNoAccountFailSafe() {
        val ownerGroup = group("g1", "我的群")
        val ownerRow = ContactsGroupLogic.groupRows(
            includingHidden = listOf(ownerGroup),
            visible = listOf(ownerGroup),
            accountId = "acc-me",
        ).single()
        assertTrue(ownerRow.isOwner)
        assertEquals(ContactsGroupRowAction.EDIT, ContactsGroupLogic.actionFor(ownerRow))

        val memberGroup = ownerGroup.copy(
            members = listOf(
                ConversationMember(MemberKind.ACCOUNT, "acc-owner", MemberRole.OWNER, "群主"),
                ConversationMember(MemberKind.ACCOUNT, "acc-me", MemberRole.MEMBER, "我"),
                ConversationMember(MemberKind.AGENT, "a1", MemberRole.MEMBER, "小助手"),
            ),
        )
        val memberRow = ContactsGroupLogic.groupRows(
            includingHidden = listOf(memberGroup),
            visible = listOf(memberGroup),
            accountId = "acc-me",
        ).single()
        assertFalse(memberRow.isOwner, "群友不是 owner")
        assertEquals(ContactsGroupRowAction.VIEW, ContactsGroupLogic.actionFor(memberRow))

        val noAccountRow = ContactsGroupLogic.groupRows(
            includingHidden = listOf(ownerGroup),
            visible = listOf(ownerGroup),
            accountId = null,
        ).single()
        assertFalse(noAccountRow.isOwner, "无账号信息 fail-safe 不得显示编辑")
        assertEquals(ContactsGroupRowAction.VIEW, ContactsGroupLogic.actionFor(noAccountRow))
    }

    @Test
    fun contactsAccessibilityCopyMatchesSemanticTable() {
        val expanded = uiText(R.string.contacts_section_expanded).resolveForTest()
        val collapsed = uiText(R.string.contacts_section_collapsed).resolveForTest()
        assertEquals("已展开", expanded)
        assertEquals("已折叠", collapsed)
        assertEquals(
            "我的 agent，1 项，已展开",
            uiText(R.string.contacts_section_accessible, "我的 agent", 1, expanded).resolveForTest(),
        )
        assertEquals(
            "群聊，3 项，已折叠",
            uiText(R.string.contacts_section_accessible, "群聊", 3, collapsed).resolveForTest(),
        )
        val members = uiText(R.string.contacts_group_members, 2, 50).resolveForTest()
        assertEquals("成员 2/50", members)
        assertEquals("已隐藏", uiText(R.string.contacts_group_hidden).resolveForTest())
        assertEquals(
            "项目组，成员 2/50",
            uiText(R.string.contacts_group_accessible, "项目组", members).resolveForTest(),
        )
        assertEquals(
            "暗号组，成员 1/50，已隐藏，点击恢复显示并进入群聊",
            uiText(R.string.contacts_group_accessible_hidden, "暗号组", "成员 1/50").resolveForTest(),
        )
        assertEquals(
            "还没有群聊：到「会话」列表点「发起群聊」创建。",
            uiText(R.string.contacts_groups_empty).resolveForTest(),
        )
    }

    @Test
    fun missingSettingsShowsNullMaxAndRowsAreDedupedByConversationId() {
        val noSettings = group("g1", memberCount = 1, maxMembers = null)
        val rows = ContactsGroupLogic.groupRows(
            includingHidden = listOf(noSettings, noSettings),
            visible = listOf(noSettings),
            accountId = "acc-me",
            activeGroupIds = setOf("g1"),
        )
        assertEquals(1, rows.size)
        assertEquals(1, rows.single().memberCount)
        assertNull(rows.single().maxMembers)
        assertFalse(rows.single().hidden)
    }
}
