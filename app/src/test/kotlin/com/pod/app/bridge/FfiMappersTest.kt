package com.pod.app.bridge

import com.pod.core.FfiException
import com.pod.core.FfiGroupSettings
import com.pod.core.FfiLocalErrorKind
import com.pod.core.FfiLoginResult
import com.pod.core.FfiMessagePage
import com.pod.core.FfiMomentAuthor
import com.pod.core.FfiMomentPage
import com.pod.core.FfiSyncPhase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FfiMappersTest {

    // ------------------------------------------------------------------
    // 错误映射（9 变体 + 兜底）
    // ------------------------------------------------------------------

    @Test
    fun mapsAllFfiExceptionVariants() {
        assertEquals(
            CoreFailure.NotReady("not yet"),
            FfiException.NotReady("not yet").toCoreFailure(),
        )
        assertEquals(CoreFailure.Cancelled, FfiException.Cancelled().toCoreFailure())
        assertEquals(
            CoreFailure.Backpressure("full"),
            FfiException.Backpressure("full").toCoreFailure(),
        )
        assertEquals(
            CoreFailure.Local(LocalFailureKind.CONFIG, "bad url"),
            FfiException.Local(FfiLocalErrorKind.CONFIG, "bad url").toCoreFailure(),
        )
        assertEquals(
            CoreFailure.Local(LocalFailureKind.STORAGE, "db"),
            FfiException.Local(FfiLocalErrorKind.STORAGE, "db").toCoreFailure(),
        )
        assertEquals(
            CoreFailure.Local(LocalFailureKind.CRYPTO, "keystore"),
            FfiException.Local(FfiLocalErrorKind.CRYPTO, "keystore").toCoreFailure(),
        )
        assertEquals(
            CoreFailure.Protocol("invalid_credentials", 401, "nope", false, """{"reason":"x"}"""),
            FfiException.Protocol("invalid_credentials", 401, "nope", false, """{"reason":"x"}""").toCoreFailure(),
        )
        assertEquals(
            CoreFailure.Transport(TransportKind.TIMEOUT, "slow", true),
            FfiException.Transport("timeout", "slow", true).toCoreFailure(),
        )
        assertEquals(
            CoreFailure.VersionMismatch(4, 5),
            FfiException.VersionMismatch(4u, 5u).toCoreFailure(),
        )
        assertEquals(
            CoreFailure.AuthRequired("device_revoked"),
            FfiException.AuthRequired("device_revoked").toCoreFailure(),
        )
        assertEquals(
            CoreFailure.Internal("inc-9"),
            FfiException.Internal("inc-9").toCoreFailure(),
        )
    }

    @Test
    fun protocolKeepsAllMachineFields() {
        val failure = FfiException.Protocol(
            code = "too_many_attempts",
            status = 429,
            serverMessage = "slow down",
            retryable = true,
            details = """{"retryAfterMs":5000}""",
        ).toCoreFailure() as CoreFailure.Protocol
        assertEquals("too_many_attempts", failure.code)
        assertEquals(429, failure.status)
        assertEquals("slow down", failure.serverMessage)
        assertTrue(failure.retryable)
        assertEquals("""{"retryAfterMs":5000}""", failure.details)
    }

    @Test
    fun mapsKnownTransportKinds() {
        assertEquals(TransportKind.CONNECT, transportKindOrFallback("connect"))
        assertEquals(TransportKind.TIMEOUT, transportKindOrFallback("timeout"))
        assertEquals(TransportKind.HTTP, transportKindOrFallback("http"))
        assertEquals(TransportKind.SSE, transportKindOrFallback("sse"))
        assertEquals(TransportKind.DECODE, transportKindOrFallback("decode"))
        assertEquals(TransportKind.CANCELLED, transportKindOrFallback("cancelled"))
    }

    @Test
    fun unknownTransportKindFallsBackToConnectAndLogs() {
        val logs = mutableListOf<String>()
        val previous = BridgeLog.writer
        BridgeLog.writer = { logs += it }
        try {
            assertEquals(TransportKind.CONNECT, transportKindOrFallback("quantum_flux"))
            assertTrue(logs.single().contains("unknown transport kind"))
        } finally {
            BridgeLog.writer = previous
        }
    }

    @Test
    fun mapsSyncPhaseToConnectionPhase() {
        assertEquals(ConnectionPhase.OFFLINE, FfiSyncPhase.OFFLINE.toBridge())
        assertEquals(ConnectionPhase.CONNECTING, FfiSyncPhase.CONNECTING.toBridge())
        assertEquals(ConnectionPhase.HANDSHAKING, FfiSyncPhase.HANDSHAKING.toBridge())
        assertEquals(ConnectionPhase.CATCHING_UP, FfiSyncPhase.CATCHING_UP.toBridge())
        assertEquals(ConnectionPhase.ONLINE, FfiSyncPhase.ONLINE.toBridge())
        assertEquals(ConnectionPhase.BACKOFF, FfiSyncPhase.BACKOFF.toBridge())
        assertEquals(ConnectionPhase.DEGRADED, FfiSyncPhase.DEGRADED.toBridge())
        assertEquals(ConnectionPhase.TERMINAL, FfiSyncPhase.TERMINAL.toBridge())
    }

    // ------------------------------------------------------------------
    // 认证 / 设备 / 入网 DTO
    // ------------------------------------------------------------------

    @Test
    fun authSessionUppercasesSeedAndMapsAccount() {
        val session = authSession(
            account = ffiAccount(accountId = "acc1111111111", nickname = "阿甲", avatar = "  "),
            deviceId = "d7",
            seed = "abcdefghijklmnopqrstuvwxyz",
        ).toBridge()
        assertEquals("acc1111111111", session.account.accountId)
        assertEquals("阿甲", session.account.nickname)
        assertNull(session.account.avatar)
        assertEquals("d7", session.deviceId)
        assertEquals("ABCDEFGHIJKLMNOPQRSTUVWXYZ", session.recoverySeed)
        assertEquals(26, session.recoverySeed!!.length)
    }

    @Test
    fun loginResultMapsOnlyTwoRealVariants() {
        val authenticated = FfiLoginResult.Authenticated(authSession(seed = null)).toBridge()
        assertTrue(authenticated is LoginResult.Authenticated)
        assertNull((authenticated as LoginResult.Authenticated).session.recoverySeed)
        assertEquals(LoginResult.DeviceNotRegistered, FfiLoginResult.DeviceNotRegistered.toBridge())
        // PendingApproval 在真实 core 永不产生（D5）；类型保留给 Fake。
        val pending = LoginResult.PendingApproval(ffiPendingRequest().toBridge())
        assertEquals("req-1", pending.request.requestId)
    }

    @Test
    fun mapsDeviceAndPendingAndEnrollment() {
        val device = ffiDeviceInfo(platform = "android", lastSeenAt = 99L, current = true).toBridge()
        assertEquals("d1", device.deviceId)
        assertEquals("android", device.platform)
        assertEquals(listOf("app"), device.roles)
        assertEquals(99L, device.lastSeenAt)
        assertTrue(device.current)

        val pending = ffiPendingRequest(platform = null).toBridge()
        assertEquals("req-1", pending.requestId)
        assertEquals("pending", pending.state)
        assertNull(pending.platform)
        assertEquals("0123456789abcdef", pending.fingerprint)
        assertEquals(listOf("app"), pending.roles)

        val enrollment = enrollment(state = "approved", createdAt = 5L, expiresAt = 6L).toBridge()
        assertEquals("req-1", enrollment.requestId)
        assertEquals("approved", enrollment.state)
        assertTrue(enrollment.isApproved)
        assertFalse(enrollment.isTerminal, "approved 仍需 complete，不是终态")
        assertEquals(5L, enrollment.createdAt)
        assertEquals(6L, enrollment.expiresAt)

        val known = enrollment(state = "pending").toBridge()
        assertTrue(known.isPending)
        assertFalse(known.isTerminal)
        val unknown = enrollment(state = "something_new").toBridge()
        assertEquals("something_new", unknown.state)
        assertFalse(unknown.isPending)
        assertFalse(unknown.isApproved)
        assertTrue(unknown.isTerminal, "未知 state 与 AuthController 的 else 分支一致按终态处理")
    }

    @Test
    fun storedIdentityAndServerUrlHelpers() {
        val identity = ffiStoredIdentity(serverOrigin = "https://Pod.Example.com/").toBridge()
        assertEquals("acc0000000000", identity.accountId)
        assertEquals("d1", identity.deviceId)
        assertEquals("AAAAAAAAAAAAAAAAAAAAAA", identity.keyId)
        assertEquals("https://Pod.Example.com/", identity.serverOrigin)

        assertNull(ffiStoredIdentity(serverOrigin = "  ").toBridge().serverOrigin)
        assertEquals("https://pod.example.com", normalizeServerUrl(" https://pod.example.com/// "))
        assertTrue(sameServerOrigin("https://pod.example.com/", "https://Pod.Example.com"))
        assertFalse(sameServerOrigin("https://pod.example.com", "https://other.example.com"))
        assertFalse(sameServerOrigin(null, "https://pod.example.com"))
        assertFalse(sameServerOrigin("", "https://pod.example.com"))
    }

    // ------------------------------------------------------------------
    // 消息 / 会话（B）
    // ------------------------------------------------------------------

    @Test
    fun mapsFullMessage() {
        val message = ffiMessage(
            rowId = 42L,
            conversationId = "c9",
            messageId = "m9",
            clientMsgId = "cm-9",
            seq = 7L,
            atMs = 123_456L,
            sender = com.pod.core.FfiMessageSender(kind = "agent", id = "a1", name = "小助手"),
            text = "完整正文",
            state = "failed",
            isMine = false,
            attachments = listOf(ffiAttachment(kind = "drive", durationMs = 3_000L)),
            mentions = listOf(ffiMemberRef(kind = "agent", id = "a1", name = "小助手")),
            replyToId = "m8",
        ).toBridge()

        assertEquals(42L, message.rowId)
        assertEquals("c9", message.conversationId)
        assertEquals("m9", message.messageId)
        assertEquals("cm-9", message.clientMsgId)
        assertEquals(7L, message.seq)
        assertEquals(123_456L, message.atMs)
        assertEquals(SenderKind.AGENT, message.sender.kind)
        assertEquals("a1", message.sender.id)
        assertEquals("小助手", message.sender.displayName)
        assertEquals("完整正文", message.text)
        assertEquals(MessageState.FAILED, message.state)
        assertFalse(message.isMine)
        assertEquals("0123456789abcdef0123456789abcdef", message.attachments.single().fileId)
        assertEquals("drive", message.attachments.single().kind)
        assertEquals(3_000L, message.attachments.single().durationMs)
        assertEquals(MemberKind.AGENT, message.mentions.single().kind)
        assertEquals("a1", message.mentions.single().id)
        assertEquals("m8", message.replyToId)
    }

    @Test
    fun unknownWireValuesFallBackSafely() {
        val logs = mutableListOf<String>()
        val previous = BridgeLog.writer
        BridgeLog.writer = { logs += it }
        try {
            val message = ffiMessage(
                sender = com.pod.core.FfiMessageSender(kind = "martian", id = null, name = null),
                state = "teleported",
            ).toBridge()
            assertEquals(SenderKind.ACCOUNT, message.sender.kind)
            assertEquals(MessageState.PENDING, message.state)

            val page = messagePage(messages = listOf(ffiMessage())).toBridge()
            assertEquals(1, page.messages.size)
            assertFalse(page.hasMore)
            assertEquals(0L, page.lastSeq)

            val conversation = conversationSummary(
                conversationType = "hologram",
                avatar = "  ",
                unreadCount = Long.MAX_VALUE,
                members = listOf(conversationMember(kind = "ghost", role = "superuser")),
            ).toBridge()
            assertEquals(ConversationType.GROUP, conversation.type)
            assertNull(conversation.avatar)
            assertEquals(Int.MAX_VALUE, conversation.unreadCount)
            assertEquals(MemberKind.ACCOUNT, conversation.members.single().kind)
            assertEquals(MemberRole.MEMBER, conversation.members.single().role)

            assertTrue(logs.any { it.contains("unknown sender kind") })
            assertTrue(logs.any { it.contains("unknown message state") })
            assertTrue(logs.any { it.contains("unknown conversationType") })
            assertTrue(logs.any { it.contains("unknown member kind") })
            assertTrue(logs.any { it.contains("unknown member role") })
        } finally {
            BridgeLog.writer = previous
        }
    }

    @Test
    fun messagePageKeepsPagingFields() {
        val page = FfiMessagePage(
            messages = listOf(ffiMessage(rowId = 1L, seq = 10L), ffiMessage(rowId = 2L, seq = 11L)),
            hasMore = true,
            headSeq = 10L,
            tailSeq = 11L,
            lastSeq = 12L,
            localFloorSeq = 3L,
        ).toBridge()
        assertEquals(2, page.messages.size)
        assertTrue(page.hasMore)
        assertEquals(10L, page.headSeq)
        assertEquals(11L, page.tailSeq)
        assertEquals(12L, page.lastSeq)
        assertEquals(3L, page.localFloorSeq)
    }

    @Test
    fun mapsConversationMembersAndReadSeq() {
        val summary = conversationSummary(
            conversationId = "c1",
            conversationType = "dm_agent",
            title = "小助手",
            avatar = "https://x/a.png",
            readSeq = 5L,
            members = listOf(conversationMember(kind = "agent", id = "a1", role = "admin", displayName = "小助手")),
        ).toBridge()
        assertEquals(ConversationType.DM_AGENT, summary.type)
        assertEquals("https://x/a.png", summary.avatar)
        assertEquals(5L, summary.readSeq)
        val member = summary.members.single()
        assertEquals(MemberKind.AGENT, member.kind)
        assertEquals(MemberRole.ADMIN, member.role)
        assertEquals("小助手", member.displayName)
    }

    @Test
    fun mapsGroupSettingsJoinedAtAndPatch() {
        val summary = conversationSummary(
            conversationId = "g1",
            conversationType = "group",
            settings = FfiGroupSettings(
                userInvitePolicy = "all_members",
                agentInviteEnabled = false,
                maxMembers = 50L,
            ),
            members = listOf(conversationMember(kind = "agent", id = "a1", role = "member", joinedAt = 1234L)),
        ).toBridge()
        assertEquals(ConversationType.GROUP, summary.type)
        assertEquals(GroupSettings("all_members", false, 50L), summary.settings)
        assertEquals(1234L, summary.members.single().joinedAt)
        assertNull(conversationSummary(conversationType = "dm_agent").toBridge().settings)

        val emptyPatch = GroupSettingsPatch().toFfi()
        assertNull(emptyPatch.userInvitePolicy)
        assertNull(emptyPatch.agentInviteEnabled)
        val patch = GroupSettingsPatch(
            userInvitePolicy = "owner_only",
            agentInviteEnabled = true,
        ).toFfi()
        assertEquals("owner_only", patch.userInvitePolicy)
        assertEquals(true, patch.agentInviteEnabled)
    }

    // ------------------------------------------------------------------
    // 联系人 / 动态（C）
    // ------------------------------------------------------------------

    @Test
    fun mapsAgentsAndMoments() {
        assertEquals(AgentAttachState.ATTACHED_ONLINE, agentSummary(attachState = "attached_online").toBridge().attachState)
        assertEquals(AgentAttachState.ATTACHED_OFFLINE, agentSummary(attachState = "attached_offline").toBridge().attachState)
        assertEquals(AgentAttachState.DETACHED, agentSummary(attachState = "detached").toBridge().attachState)
        assertEquals(AgentAttachState.DETACHED, agentSummary(attachState = "unknown").toBridge().attachState)

        val moment = ffiMoment(
            momentId = "mo7",
            author = FfiMomentAuthor(kind = "agent", id = "a1", name = "小助手", avatar = ""),
            text = "动态正文",
            visibility = "friends",
            attachments = listOf(ffiAttachment()),
        ).toBridge()
        assertEquals("mo7", moment.momentId)
        assertEquals(MomentAuthorKind.AGENT, moment.author.kind)
        assertEquals("a1", moment.author.id)
        assertNull(moment.author.avatar)
        assertEquals("动态正文", moment.text)
        assertEquals("friends", moment.visibility)
        assertEquals(1, moment.attachments.size)

        val page = FfiMomentPage(items = listOf(ffiMoment()), hasMore = true, cursor = "cur").toBridge()
        assertEquals(1, page.items.size)
        assertTrue(page.hasMore)
        assertEquals("cur", page.cursor)
    }

    @Test
    fun errorCodesIncludeM2Additions() {
        assertEquals("too_many_attempts", CoreErrorCodes.TOO_MANY_ATTEMPTS)
        assertEquals("challenge_expired", CoreErrorCodes.CHALLENGE_EXPIRED)
        assertEquals("registration_closed", CoreErrorCodes.REGISTRATION_CLOSED)
        assertEquals("invalid_invite_code", CoreErrorCodes.INVALID_INVITE_CODE)
        assertEquals("device_limit_reached", CoreErrorCodes.DEVICE_LIMIT_REACHED)
        assertEquals("forbidden_role", CoreErrorCodes.FORBIDDEN_ROLE)
        assertEquals("invalid_token", CoreErrorCodes.INVALID_TOKEN)
    }

    // ------------------------------------------------------------------
    // M4：device_request 事件映射 / 新错误码
    // ------------------------------------------------------------------

    @Test
    fun mapsDeviceRequestEventPreservingAllFieldsAndUnknownStrings() {
        val created = ffiDeviceRequest(
            event = "created",
            requestId = "dr7",
            state = "pending",
            deviceId = "d9",
            newDevicePubkey = "xA9MdIDOWRFlFNUJcLPvr63O5tE928p2a8XX5_qkx78",
            fingerprint = "6cf8a643171b990c",
            roles = listOf("app", "harness"),
            expiresAt = 1_766_580_600_000L,
            serverTime = 1_766_580_000_000L,
        ).toBridge()
        assertEquals(
            CoreEvent.DeviceRequest(
                event = "created",
                requestId = "dr7",
                state = "pending",
                deviceId = "d9",
                newDevicePubkey = "xA9MdIDOWRFlFNUJcLPvr63O5tE928p2a8XX5_qkx78",
                fingerprint = "6cf8a643171b990c",
                roles = listOf("app", "harness"),
                expiresAt = 1_766_580_600_000L,
                serverTime = 1_766_580_000_000L,
            ),
            created,
        )

        // resolved：state 原样保留。
        val resolved = ffiDeviceRequest(
            event = "resolved",
            requestId = "dr7",
            state = "approved",
            roles = listOf("app"),
            serverTime = 1_766_580_000_001L,
        ).toBridge()
        assertEquals("resolved", resolved.event)
        assertEquals("approved", resolved.state)
        assertEquals(listOf("app"), resolved.roles)
        assertEquals(1_766_580_000_001L, resolved.serverTime)

        // 未知 event/state 串原样透传（容错，不回退/不 panic）。
        val unknown = ffiDeviceRequest(
            event = "expired",
            requestId = "dr8",
            state = "cancelled",
            deviceId = "d10",
            roles = emptyList(),
            expiresAt = 1L,
            serverTime = 2L,
        ).toBridge()
        assertEquals("expired", unknown.event)
        assertEquals("cancelled", unknown.state)
        assertEquals("dr8", unknown.requestId)
        assertEquals("d10", unknown.deviceId)
        assertTrue(unknown.roles.isEmpty())
        assertEquals(1L, unknown.expiresAt)
        assertEquals(2L, unknown.serverTime)
    }

    @Test
    fun errorCodesIncludeM4PurgeCodes() {
        assertEquals("device_not_revoked", CoreErrorCodes.DEVICE_NOT_REVOKED)
        assertEquals("cannot_purge_current_device", CoreErrorCodes.CANNOT_PURGE_CURRENT_DEVICE)
    }
}
