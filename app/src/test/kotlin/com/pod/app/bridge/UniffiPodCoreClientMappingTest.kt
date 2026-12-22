package com.pod.app.bridge

import com.pod.core.FfiException
import com.pod.core.FfiLoginResult
import com.pod.core.FfiMomentAuthor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking

class UniffiPodCoreClientMappingTest {

    private suspend fun failureOf(block: suspend () -> Unit): CoreFailure {
        try {
            block()
        } catch (e: CoreException) {
            return e.failure
        }
        throw AssertionError("expected CoreException")
    }

    // ------------------------------------------------------------------
    // 新设备入网
    // ------------------------------------------------------------------

    @Test
    fun beginAndPollEnrollmentMapFieldsWithoutTouchingSession() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            h.log.clear()
            h.handle.beginResult = enrollment(
                requestId = "req-9",
                deviceId = "d9",
                deviceName = "Android 新设备",
                fingerprint = "fedcba9876543210",
                state = "pending",
                createdAt = 1_000L,
                expiresAt = 601_000L,
            )

            val started = h.client.beginNewDeviceEnrollment("acc0000000000", "pw")

            assertEquals("req-9", started.requestId)
            assertEquals("d9", started.deviceId)
            assertEquals("Android 新设备", started.deviceName)
            assertEquals("fedcba9876543210", started.fingerprint)
            assertEquals("pending", started.state)
            assertTrue(started.isPending)
            assertEquals(1_000L, started.createdAt)
            assertEquals(601_000L, started.expiresAt)
            // 入网只传 accountId/password（deviceName 入参已彻底移除）；deviceName 来自响应回填。
            assertEquals("acc0000000000" to "pw", h.handle.beginCalls.single())
            assertEquals(SessionState.LoggedOut, h.client.sessionState.value)
            assertEquals(0, h.log.events.size)

            h.handle.pollResult = enrollment(requestId = "req-9", state = "approved")
            val approved = h.client.pollNewDeviceEnrollment("req-9")
            assertEquals("approved", approved.state)
            assertTrue(approved.isApproved)
            assertFalse(approved.isTerminal, "approved 仍需 complete，不是终态")
            assertEquals(listOf("req-9"), h.handle.pollEnrollmentCalls)
            assertEquals(SessionState.LoggedOut, h.client.sessionState.value)
            assertEquals(0, h.log.events.size)

            // 未知 state 原样透传；UI 不自动 complete。
            h.handle.pollResult = enrollment(requestId = "req-9", state = "waiting_room")
            val unknown = h.client.pollNewDeviceEnrollment("req-9")
            assertEquals("waiting_room", unknown.state)
            assertTrue(unknown.isTerminal, "未知 state 与 AuthController 的 else 分支一致按终态处理")
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun completeEnrollmentAuthenticatesAndRepeatIsIdempotent() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com", autoLoginAllowed = false))
        try {
            h.start()
            val session = authSession(
                account = ffiAccount(accountId = "acc1111111111", nickname = "阿甲"),
                deviceId = "d2",
                seed = null,
            )
            h.handle.completeResult = session
            h.log.clear()

            val first = h.client.completeNewDeviceEnrollment("req-1")
            assertEquals("acc1111111111", first.account.accountId)
            assertEquals("d2", first.deviceId)
            assertNull(first.recoverySeed)
            val state = h.client.sessionState.value as SessionState.Authenticated
            assertEquals("acc1111111111", state.account.accountId)
            assertEquals("d2", state.deviceId)
            assertTrue(h.prefs.autoLoginAllowed)
            assertEquals(1, h.log.countOf<CoreEvent.SessionStateChanged>())

            awaitUntil(description = "complete triggers refresh") { h.handle.refreshSyncCalls.isNotEmpty() }
            awaitUntil(description = "pump") { h.handle.pollCalls.isNotEmpty() }
            delay(25)
            assertEquals(1, h.log.countOf<CoreEvent.SessionStateChanged>())

            // 重复 complete：幂等返回同一 session，不重复 emit。
            val second = h.client.completeNewDeviceEnrollment("req-1")
            assertEquals(first, second)
            assertEquals(listOf("req-1", "req-1"), h.handle.completeCalls)
            delay(30)
            assertEquals(1, h.log.countOf<CoreEvent.SessionStateChanged>())
            assertEquals(SessionState.Authenticated(state.account, "d2"), h.client.sessionState.value)
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun completeEnrollmentErrorsKeepProtocolFields() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            h.handle.completeFailure = FfiException.Protocol(
                code = CoreErrorCodes.REQUEST_NOT_PENDING,
                status = 409,
                serverMessage = "老设备尚未批准",
                retryable = false,
                details = null,
            )
            val pending = failureOf { h.client.completeNewDeviceEnrollment("req-1") }
            assertEquals(
                CoreFailure.Protocol(CoreErrorCodes.REQUEST_NOT_PENDING, 409, "老设备尚未批准", false, null),
                pending,
            )
            assertEquals(SessionState.LoggedOut, h.client.sessionState.value)

            h.handle.completeFailure = FfiException.Protocol(
                code = CoreErrorCodes.DEVICE_REQUEST_ALREADY_RESOLVED,
                status = 409,
                serverMessage = "已拒绝",
                retryable = false,
                details = """{"reason":"rejected"}""",
            )
            val resolved = failureOf { h.client.completeNewDeviceEnrollment("req-1") }
            assertEquals(
                CoreFailure.Protocol(
                    CoreErrorCodes.DEVICE_REQUEST_ALREADY_RESOLVED,
                    409,
                    "已拒绝",
                    false,
                    """{"reason":"rejected"}""",
                ),
                resolved,
            )

            h.handle.completeFailure = FfiException.Protocol(
                code = CoreErrorCodes.DEVICE_REQUEST_NOT_FOUND,
                status = 404,
                serverMessage = "not found",
                retryable = false,
                details = null,
            )
            val gone = failureOf { h.client.completeNewDeviceEnrollment("req-1") }
            assertEquals(404, gone.status)
            assertEquals(CoreErrorCodes.DEVICE_REQUEST_NOT_FOUND, gone.code)
            assertEquals(0, h.log.countOf<CoreEvent.SessionStateChanged>())
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun cancelEnrollmentIsLocalAndLaterPollReturns404() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            h.log.clear()
            h.client.cancelNewDeviceEnrollment("req-1")
            assertEquals(listOf("req-1"), h.handle.cancelCalls)
            assertEquals(SessionState.LoggedOut, h.client.sessionState.value)
            assertTrue(h.log.events.isEmpty())

            // core E4：cancel 后记录被移除，poll/complete → 404（UI 的 isEnrollmentAlreadyResolved 已处理）。
            h.handle.pollFailure = FfiException.Protocol(
                code = CoreErrorCodes.DEVICE_REQUEST_NOT_FOUND,
                status = 404,
                serverMessage = "入网请求不存在或已过期",
                retryable = false,
                details = null,
            )
            val gone = failureOf { h.client.pollNewDeviceEnrollment("req-1") }
            assertEquals(404, gone.status)
            assertEquals(CoreErrorCodes.DEVICE_REQUEST_NOT_FOUND, gone.code)

            // cancel 抛错也按 FFI 映射（core 正常不抛；这里是防御路径）。
            h.handle.cancelFailure = FfiException.Transport("connect", "down", true)
            val failure = failureOf { h.client.cancelNewDeviceEnrollment("req-1") }
            assertEquals(CoreFailure.Transport(TransportKind.CONNECT, "down", true), failure)
        } finally {
            h.client.stop()
            h.close()
        }
    }

    // ------------------------------------------------------------------
    // 设备 / pending
    // ------------------------------------------------------------------

    @Test
    fun pendingAndDeviceManagementMapArgumentsAndFailures() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            h.handle.deviceRequestsResult = listOf(
                ffiPendingRequest(requestId = "req-2", deviceName = "新手机", platform = "android"),
                ffiPendingRequest(requestId = "req-3", state = "pending", roles = listOf("app")),
            )
            val pending = h.client.pendingRequests()
            assertEquals(2, pending.size)
            assertEquals("req-2", pending[0].requestId)
            assertEquals("新手机", pending[0].deviceName)
            assertEquals("android", pending[0].platform)
            assertEquals("0123456789abcdef", pending[0].fingerprint)
            assertEquals(listOf("app"), pending[0].roles)

            h.client.approvePendingRequest("req-2")
            h.client.rejectPendingRequest("req-3")
            assertEquals(listOf("req-2"), h.handle.approveCalls)
            assertEquals(listOf("req-3"), h.handle.rejectCalls)

            h.handle.devicesResult = listOf(
                ffiDeviceInfo(deviceId = "d1", name = "本机", current = true),
                ffiDeviceInfo(deviceId = "d2", name = "旧手机", current = false, revokedAt = 123L),
            )
            val devices = h.client.devices()
            assertEquals(2, devices.size)
            assertTrue(devices[0].current)
            assertNull(devices[0].revokedAt)
            assertEquals(123L, devices[1].revokedAt)
            h.client.revokeDevice("d2")
            assertEquals(listOf("d2"), h.handle.revokeCalls)

            h.handle.approveFailure = FfiException.Protocol(
                CoreErrorCodes.DEVICE_REQUEST_ALREADY_RESOLVED,
                409,
                "already",
                false,
                null,
            )
            val approveFailure = failureOf { h.client.approvePendingRequest("req-2") }
            assertEquals(409, approveFailure.status)
            assertEquals(CoreErrorCodes.DEVICE_REQUEST_ALREADY_RESOLVED, approveFailure.code)

            h.handle.revokeFailure = FfiException.Protocol(
                CoreErrorCodes.FORBIDDEN_DEVICE,
                403,
                "current device",
                false,
                null,
            )
            val revokeFailure = failureOf { h.client.revokeDevice("d1") }
            assertEquals(CoreErrorCodes.FORBIDDEN_DEVICE, revokeFailure.code)
        } finally {
            h.client.stop()
            h.close()
        }
    }

    // ------------------------------------------------------------------
    // B：会话 / 消息 / 发送 / 重试 / 已读 / typing
    // ------------------------------------------------------------------

    @Test
    fun conversationsAndMessagesMapPagingAndArguments() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            h.handle.conversationsResult = listOf(
                conversationSummary(
                    conversationId = "c1",
                    conversationType = "group",
                    title = "群聊",
                    readSeq = 11L,
                    lastSeq = 12L,
                    unreadCount = 1L,
                    members = listOf(conversationMember(kind = "agent", id = "a1", role = "member", displayName = "小助手")),
                ),
            )
            val conversations = h.client.conversations()
            assertEquals(1, conversations.size)
            val c1 = conversations.single()
            assertEquals(ConversationType.GROUP, c1.type)
            assertEquals(11L, c1.readSeq)
            assertEquals(12L, c1.lastSeq)
            assertEquals(MemberKind.AGENT, c1.members.single().kind)
            assertEquals(MemberRole.MEMBER, c1.members.single().role)
            assertEquals(listOf(200u), h.handle.conversationQueries)

            val page = messagePage(
                messages = listOf(
                    ffiMessage(rowId = 1L, conversationId = "c1", messageId = "m1", seq = 10L, text = "旧"),
                    ffiMessage(rowId = 2L, conversationId = "c1", messageId = "m2", seq = 11L, text = "新"),
                ),
                hasMore = true,
                headSeq = 10L,
                tailSeq = 11L,
                lastSeq = 12L,
                localFloorSeq = 3L,
            )
            h.handle.messagesLatestResult = page
            h.handle.messagesBeforeResult = page

            val latest = h.client.messagesLatest("c1", limit = 50)
            assertEquals(2, latest.messages.size)
            assertEquals("新", latest.messages[1].text)
            assertTrue(latest.hasMore)
            assertEquals(12L, latest.lastSeq)
            assertEquals(3L, latest.localFloorSeq)
            assertEquals(listOf("c1" to 50u), h.handle.messagesLatestCalls)

            val before = h.client.messagesBefore("c1", beforeSeq = 10L, limit = 25)
            assertEquals(2, before.messages.size)
            assertEquals(listOf(Triple("c1", 10L, 25u)), h.handle.messagesBeforeCalls)

            h.handle.messagesFailure = FfiException.Protocol(
                CoreErrorCodes.CONVERSATION_NOT_FOUND,
                404,
                "no conversation",
                false,
                null,
            )
            val failure = failureOf { h.client.messagesLatest("missing") }
            assertEquals(CoreErrorCodes.CONVERSATION_NOT_FOUND, failure.code)
            assertEquals(404, failure.status)
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun sendRetryReadAndTypingMapArgumentsAndResult() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            val sent = ffiMessage(
                rowId = 7L,
                conversationId = "c1",
                messageId = "m7",
                clientMsgId = "cm-7",
                seq = 7L,
                text = "回复正文",
                state = "synced",
                isMine = true,
                replyToId = "m6",
            )
            h.handle.sendTextResult = sent
            h.handle.retrySendResult = sent.copy(state = "pending", messageId = null, seq = 0L)

            val message = h.client.sendText("c1", "回复正文", "cm-7", replyToMessageId = "m6")
            assertEquals("m7", message.messageId)
            assertEquals("回复正文", message.text)
            assertEquals("m6", message.replyToId)
            assertEquals(MessageState.SYNCED, message.state)
            assertEquals(
                Quad<String, String, String, String?>("c1", "回复正文", "cm-7", "m6"),
                h.handle.sendTextCalls.single(),
            )

            val retried = h.client.retrySend("cm-7")
            assertEquals(MessageState.PENDING, retried.state)
            assertEquals(listOf("cm-7"), h.handle.retrySendCalls)

            h.client.markRead("c1", 9L)
            h.client.setTyping("c1", true)
            h.client.setTyping("c1", false)
            assertEquals(listOf("c1" to 9L), h.handle.markReadCalls)
            assertEquals(listOf("c1" to true, "c1" to false), h.handle.typingCalls)

            h.handle.sendTextFailure = FfiException.Transport("timeout", "slow", true)
            val sendFailure = failureOf { h.client.sendText("c1", "x", "cm-8") }
            assertEquals(CoreFailure.Transport(TransportKind.TIMEOUT, "slow", true), sendFailure)

            h.handle.retrySendFailure = FfiException.Protocol(
                CoreErrorCodes.NOT_FOUND,
                404,
                "unknown clientMsgId",
                false,
                null,
            )
            val retryFailure = failureOf { h.client.retrySend("cm-unknown") }
            assertEquals(404, retryFailure.status)
            assertEquals(CoreErrorCodes.NOT_FOUND, retryFailure.code)
        } finally {
            h.client.stop()
            h.close()
        }
    }

    // ------------------------------------------------------------------
    // C：联系人 / 动态
    // ------------------------------------------------------------------

    @Test
    fun agentsMapAttachStateAndPassArguments() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            h.handle.agentsResult = listOf(
                agentSummary(agentId = "a1", attachState = "attached_online"),
                agentSummary(agentId = "a2", attachState = "attached_offline"),
                agentSummary(agentId = "a3", attachState = "detached"),
            )
            val agents = h.client.agents()
            assertEquals(listOf(AgentAttachState.ATTACHED_ONLINE, AgentAttachState.ATTACHED_OFFLINE, AgentAttachState.DETACHED), agents.map { it.attachState })

            h.handle.createAgentResult = agentSummary(agentId = "a9", name = "新助手", attachState = "detached")
            val created = h.client.createAgent("新助手", "private")
            assertEquals("a9", created.agentId)
            assertEquals("新助手", created.name)
            assertEquals(AgentAttachState.DETACHED, created.attachState)
            assertEquals(listOf("新助手" to "private"), h.handle.createAgentCalls)

            h.handle.updateAgentResult = agentSummary(agentId = "a9", name = "改名助手")
            val updated = h.client.updateAgent("a9", name = "改名助手", visibility = null)
            assertEquals("改名助手", updated.name)
            assertEquals(
                listOf<Quad<String, String?, String?, String?>>(
                    Quad("a9", "改名助手", null, null),
                ),
                h.handle.updateAgentCalls,
            )

            val avatar = "data:image/jpeg;base64,AAAA"
            h.handle.updateAgentResult = agentSummary(agentId = "a9", name = "改名助手", avatar = avatar)
            val avatarUpdated = h.client.updateAgent("a9", avatar = avatar)
            assertEquals(avatar, avatarUpdated.avatar)
            val avatarCall: Quad<String, String?, String?, String?> = Quad("a9", null, avatar, null)
            assertEquals(avatarCall, h.handle.updateAgentCalls.last())

            h.handle.ensureDmResult = "c-agent-9"
            assertEquals("c-agent-9", h.client.ensureDmAgentConversation("a9"))
            assertEquals(listOf("a9"), h.handle.ensureDmCalls)

            h.handle.createAgentFailure = FfiException.Protocol(
                CoreErrorCodes.AGENT_LIMIT_REACHED,
                403,
                "limit",
                false,
                null,
            )
            val failure = failureOf { h.client.createAgent("再多一个", "private") }
            assertEquals(CoreErrorCodes.AGENT_LIMIT_REACHED, failure.code)
            assertEquals(403, failure.status)
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun momentsMapPagingCrudAndNotFound() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            val author = FfiMomentAuthor(kind = "account", id = "acc0000000000", name = "我", avatar = null)
            h.handle.momentsResult = com.pod.core.FfiMomentPage(
                items = listOf(
                    ffiMoment(momentId = "mo2", author = author, text = "第二条", createdAt = 200L),
                    ffiMoment(momentId = "mo1", author = author, text = "第一条", createdAt = 100L),
                ),
                hasMore = true,
                cursor = "next-cursor",
            )
            val page = h.client.moments(limit = 20, cursor = "cur-1")
            assertEquals(2, page.items.size)
            assertEquals("第二条", page.items[0].text)
            assertEquals("next-cursor", page.cursor)
            assertTrue(page.hasMore)
            assertEquals(listOf<Pair<UInt, String?>>(20u to "cur-1"), h.handle.listMomentsCalls)

            val created = ffiMoment(momentId = "mo3", author = author, text = "新动态", createdAt = 300L)
            h.handle.createMomentResult = created
            val moment = h.client.createMoment("新动态", agentId = null)
            assertEquals("mo3", moment.momentId)
            assertEquals("新动态", moment.text)
            assertEquals(listOf<Pair<String, String?>>("新动态" to null), h.handle.createMomentCalls)

            val edited = created.copy(text = "改过的动态")
            h.handle.updateMomentResult = edited
            val updated = h.client.updateMoment("mo3", "改过的动态")
            assertEquals("改过的动态", updated.text)
            assertEquals(listOf("mo3" to "改过的动态"), h.handle.updateMomentCalls)

            h.client.deleteMoment("mo3")
            assertEquals(listOf("mo3"), h.handle.deleteMomentCalls)

            h.handle.updateMomentFailure = FfiException.Protocol(
                CoreErrorCodes.NOT_FOUND,
                404,
                "不存在或已删除",
                false,
                null,
            )
            val failure = failureOf { h.client.updateMoment("mo404", "x") }
            assertEquals(404, failure.status)
            assertEquals(CoreErrorCodes.NOT_FOUND, failure.code)
        } finally {
            h.client.stop()
            h.close()
        }
    }

    // ------------------------------------------------------------------
    // M4：purgeDevice / deleteAgent 转发与协议码
    // ------------------------------------------------------------------

    @Test
    fun purgeDeviceAndDeleteAgentForwardAndPassThroughProtocolCodes() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            h.log.clear()

            h.client.purgeDevice("d2")
            assertEquals(listOf("d2"), h.handle.purgeCalls)
            h.client.deleteAgent("a1")
            assertEquals(listOf("a1"), h.handle.deleteAgentCalls)
            assertTrue(h.log.events.isEmpty(), "success emits no core events")

            // 当前设备 400 cannot_purge_current_device。
            h.handle.purgeFailure = FfiException.Protocol(
                CoreErrorCodes.CANNOT_PURGE_CURRENT_DEVICE,
                400,
                "current device",
                false,
                null,
            )
            val current = failureOf { h.client.purgeDevice("d1") }
            assertEquals(CoreErrorCodes.CANNOT_PURGE_CURRENT_DEVICE, current.code)
            assertEquals(400, current.status)
            assertFalse(current.retryable)

            // 未吊销 409 device_not_revoked。
            h.handle.purgeFailure = FfiException.Protocol(
                CoreErrorCodes.DEVICE_NOT_REVOKED,
                409,
                "not revoked",
                false,
                null,
            )
            val notRevoked = failureOf { h.client.purgeDevice("d2") }
            assertEquals(CoreErrorCodes.DEVICE_NOT_REVOKED, notRevoked.code)
            assertEquals(409, notRevoked.status)

            // 不存在 404 device_not_found。
            h.handle.purgeFailure = FfiException.Protocol(
                CoreErrorCodes.DEVICE_NOT_FOUND,
                404,
                "missing",
                false,
                null,
            )
            val missing = failureOf { h.client.purgeDevice("d404") }
            assertEquals(CoreErrorCodes.DEVICE_NOT_FOUND, missing.code)
            assertEquals(404, missing.status)

            // 联系人不存在 404 agent_not_found。
            h.handle.deleteAgentFailure = FfiException.Protocol(
                CoreErrorCodes.AGENT_NOT_FOUND,
                404,
                "missing",
                false,
                null,
            )
            val noAgent = failureOf { h.client.deleteAgent("a404") }
            assertEquals(CoreErrorCodes.AGENT_NOT_FOUND, noAgent.code)
            assertEquals(404, noAgent.status)
            // 未登录时协议错误也不会改会话状态（仍为 LoggedOut）、不发事件。
            assertEquals(SessionState.LoggedOut, h.client.sessionState.value)
            assertTrue(h.log.events.isEmpty(), "non-auth protocol errors must not emit auth events")

            // 401 → 既有 AuthRequired 路径（LoggedOut + OFFLINE + auto_login_allowed=false；命令路径不发 AuthRequired 事件）。
            h.handle.loginPasswordResult = FfiLoginResult.Authenticated(authSession())
            h.client.login("acc0000000000", "pw")
            awaitUntil(description = "logged in") { h.client.sessionState.value is SessionState.Authenticated }
            h.handle.deleteAgentFailure = FfiException.AuthRequired("device_revoked")
            h.log.clear()

            val auth = failureOf { h.client.deleteAgent("a1") }

            assertEquals(CoreFailure.AuthRequired("device_revoked"), auth)
            assertEquals(SessionState.LoggedOut, h.client.sessionState.value)
            assertEquals(ConnectionPhase.OFFLINE, h.client.connectionPhase.value)
            assertFalse(h.prefs.autoLoginAllowed)
            assertEquals(0, h.log.countOf<CoreEvent.AuthRequired>())
            assertTrue(
                h.log.ofType<CoreEvent.SessionStateChanged>().single().state is SessionState.LoggedOut,
            )
            assertTrue(
                h.log.ofType<CoreEvent.ConnectionChanged>().single().phase == ConnectionPhase.OFFLINE,
            )
        } finally {
            h.client.stop()
            h.close()
        }
    }

    // ------------------------------------------------------------------
    // 设备名规则：renameDevice 转发 / 返回映射 / 协议码透传
    // ------------------------------------------------------------------

    @Test
    fun renameDeviceForwardsMapsReturnAndPassesProtocolCodes() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            h.handle.loginPasswordResult = FfiLoginResult.Authenticated(authSession())
            h.client.login("acc0000000000", "pw")
            awaitUntil(description = "logged in") { h.client.sessionState.value is SessionState.Authenticated }
            awaitUntil(description = "initial refresh") { h.handle.refreshSyncCalls.isNotEmpty() }
            delay(20)
            h.log.clear()
            val baselineRefresh = h.handle.refreshSyncCalls.size

            h.handle.renameResult = ffiDeviceInfo(
                deviceId = "d1",
                name = "我的手机",
                platform = "android",
                roles = listOf("app"),
                fingerprint = "0123456789abcdef",
                lastSeenAt = 99L,
                current = true,
            )
            val renamed = h.client.renameDevice("d1", "  我的手机  ")

            // 入参原样转发（trim/校验在 core/服务端；客户端不预处理名字）。
            assertEquals(listOf("d1" to "  我的手机  "), h.handle.renameCalls)
            assertEquals("d1", renamed.deviceId)
            assertEquals("我的手机", renamed.name)
            assertEquals("android", renamed.platform)
            assertEquals(listOf("app"), renamed.roles)
            assertTrue(renamed.current)
            assertEquals(99L, renamed.lastSeenAt)
            // 改名不换 token/会话、不清缓存、不触发刷新、不发事件。
            assertTrue(h.client.sessionState.value is SessionState.Authenticated)
            assertTrue(h.prefs.autoLoginAllowed)
            assertTrue(h.log.events.isEmpty(), "rename success emits no core events")
            delay(20)
            assertEquals(baselineRefresh, h.handle.refreshSyncCalls.size, "rename must not trigger refresh")

            // 403 forbidden_device（非当前设备）；400 invalid_device_name；404 device_not_found 原样透传。
            h.handle.renameFailure = FfiException.Protocol(
                CoreErrorCodes.FORBIDDEN_DEVICE,
                403,
                "only current device",
                false,
                null,
            )
            val forbidden = failureOf { h.client.renameDevice("d2", "x") }
            assertEquals(CoreErrorCodes.FORBIDDEN_DEVICE, forbidden.code)
            assertEquals(403, forbidden.status)

            h.handle.renameFailure = FfiException.Protocol(
                CoreErrorCodes.INVALID_DEVICE_NAME,
                400,
                "bad name",
                false,
                null,
            )
            val invalidName = failureOf { h.client.renameDevice("d1", "   ") }
            assertEquals(CoreErrorCodes.INVALID_DEVICE_NAME, invalidName.code)
            assertEquals(400, invalidName.status)

            h.handle.renameFailure = FfiException.Protocol(
                CoreErrorCodes.DEVICE_NOT_FOUND,
                404,
                "missing",
                false,
                null,
            )
            val missing = failureOf { h.client.renameDevice("d404", "x") }
            assertEquals(CoreErrorCodes.DEVICE_NOT_FOUND, missing.code)
            assertEquals(404, missing.status)

            assertTrue(h.client.sessionState.value is SessionState.Authenticated)
            assertTrue(h.prefs.autoLoginAllowed)
            assertTrue(h.log.events.isEmpty(), "non-auth rename errors must not emit events")

            // 401 → 既有 AuthRequired 路径（LoggedOut + OFFLINE + auto_login_allowed=false）。
            h.handle.renameFailure = FfiException.AuthRequired("device_revoked")
            val auth = failureOf { h.client.renameDevice("d1", "x") }
            assertEquals(CoreFailure.AuthRequired("device_revoked"), auth)
            assertEquals(SessionState.LoggedOut, h.client.sessionState.value)
            assertEquals(ConnectionPhase.OFFLINE, h.client.connectionPhase.value)
            assertFalse(h.prefs.autoLoginAllowed)
            assertEquals(0, h.log.countOf<CoreEvent.AuthRequired>())
        } finally {
            h.client.stop()
            h.close()
        }
    }
}
