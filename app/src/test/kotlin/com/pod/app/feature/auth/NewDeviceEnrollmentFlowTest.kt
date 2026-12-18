package com.pod.app.feature.auth

import com.pod.app.bridge.CoreErrorCodes
import com.pod.app.bridge.CoreException
import com.pod.app.bridge.CoreFailure
import com.pod.app.bridge.LoginResult
import com.pod.app.bridge.NewDeviceEnrollment
import com.pod.app.bridge.NewDeviceEnrollmentState
import com.pod.app.bridge.PodCoreClient
import com.pod.app.bridge.SessionState
import com.pod.app.bridge.TransportKind
import com.pod.app.ui.text.resolveForTest
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking

/**
 * 新设备入网：begin → 16 位指纹 → poll(2s，测试注入 1–2ms) → approved → complete。
 *
 * EX-4 覆盖（`docs/pod-app-android/11-M2收尾与M3契约.md` §2）：
 * - 轮询只在 `pending` 继续；`approved` → complete；`rejected` / `expired` / `invalidated` / **未知 state**
 *   全部停机并显示终态文案（未知走 `auth_pending_terminal_unknown`），poll 调用次数不再增长；
 * - 404 `device_request_not_found` / 409 `device_request_already_resolved`（poll 或 complete）→ 终态，
 *   `errorText == null`、`canRetry == false`（不显示 Retry），不再轮询 / 不再自动重试；
 *   409 从 `details.reason` 还原 `rejected/expired/invalidated`，解析失败回落通用结束文案；
 * - 409 `request_not_pending`（complete）→ 恢复轮询（有界：自动恢复 1 次后转阻塞错误 + 手动重试）；
 * - cancel 只清本地记录：404/409 视为已结束不报错；其它失败提示「本地入网记录清理失败…（服务端请求会过期失效）」。
 *
 * 精确的 404/409 错误信封用 [StubPodCoreClient] 注入；`rejected`/`expired` 另用 Fake 的
 * `enrollmentOutcome` 走一遍真实 Fake 路径。
 */
class NewDeviceEnrollmentFlowTest {

    @Test
    fun loginDeviceNotRegisteredAutoEnrollsShowsFingerprintThenApprovesAndCompletes() = runBlocking {
        val client = loggedOutFake(autoResolveEnrollmentPolls = 2)
        client.start()
        val scope = authTestScope()
        // M4 §0.2：登录返回 DeviceNotRegistered → 自动 beginNewDeviceEnrollment → 等待老设备批准。
        val stub = deviceNotRegisteredStub(client)
        val controller = AuthController(
            core = stub,
            scope = scope,
            enrollmentPollIntervalMs = 2L,
        )
        controller.fillLoginForm()

        assertTrue(controller.login(), "DeviceNotRegistered 登录应自动进入等待批准")

        // 自动 begin 之后：直接停在等待批准页、展示 16 位指纹（轮询由 ViewModel 协程接管）。
        assertEquals(AuthScreen.NEW_DEVICE_PENDING, controller.state.value.screen)
        assertNull(controller.state.value.errorText, "自动入网不应展示错误")
        val waiting = assertNotNull(controller.state.value.pendingApproval)
        assertEquals(NewDeviceEnrollmentState.PENDING, waiting.state)
        assertEquals(ApprovalSource.ENROLLMENT, waiting.source)
        assertNotNull(waiting.requestId)
        assertTrue(waiting.polling, "pending 阶段应处于自动轮询状态")
        assertTrue(
            Regex("[0-9a-f]{16}").matches(waiting.fingerprint),
            "应展示 16 位指纹：${waiting.fingerprint}",
        )
        assertEquals("Pod移动端", waiting.deviceName, "Fake/服务端默认设备名（响应字段，仅展示）")
        assertNull(controller.state.value.authenticated, "未批准前不应登录")

        // 轮询：第 1 次 pending、第 2 次 approved → 自动 complete 登录。
        awaitUntil("入网 approved 后应完成登录") {
            controller.state.value.authenticated != null
        }

        val session = assertNotNull(controller.state.value.authenticated)
        assertEquals("d100", session.deviceId, "complete 后应切换到新设备身份")
        assertEquals(TEST_ACCOUNT_ID, session.account.accountId)
        assertNull(controller.state.value.pendingApproval, "登录后等待状态应清空")
        assertTrue(client.sessionState.value is SessionState.Authenticated)
        assertNull(controller.state.value.errorText)

        scope.cancel()
        client.stop()
    }

    @Test
    fun rejectedEnrollmentIsTerminalAndCancelReturnsToLogin() = runBlocking {
        // 场景 A：老设备拒绝 → 终态，停止轮询，不登录。
        val rejectedClient = loggedOutFake(
            autoResolveEnrollmentPolls = 1,
            enrollmentOutcome = NewDeviceEnrollmentState.REJECTED,
        )
        rejectedClient.start()
        val rejectedScope = authTestScope()
        val rejectedController = newDeviceController(deviceNotRegisteredStub(rejectedClient), rejectedScope)
        rejectedController.beginEnrollment()

        awaitUntil("入网请求应进入 rejected 终态") {
            rejectedController.state.value.pendingApproval?.isTerminal == true
        }

        val terminal = assertNotNull(rejectedController.state.value.pendingApproval)
        assertEquals(NewDeviceEnrollmentState.REJECTED, terminal.state)
        assertFalse(terminal.polling, "终态应停止轮询")
        assertNull(rejectedController.state.value.authenticated, "被拒绝不应登录")
        assertNull(terminal.errorText, "终态不应带阻塞错误（否则会显示可循环 Retry）")
        assertFalse(terminal.canRetry, "终态不显示重试按钮")
        val terminalText = assertNotNull(terminal.terminalStateText).resolveForTest()
        assertTrue(terminalText.contains("拒绝"), "终态应展示中文拒绝文案：$terminalText")
        assertEquals(
            "老设备拒绝了本次入网请求。请核对设备名后重新发起，或联系老设备持有人。",
            terminalText,
            "终态应展示中文拒绝文案",
        )

        rejectedController.showLogin()
        assertEquals(AuthScreen.LOGIN, rejectedController.state.value.screen)
        assertNull(rejectedController.state.value.pendingApproval)

        rejectedScope.cancel()
        rejectedClient.stop()

        // 场景 B：用户取消等待 → 调 core cancel，回登录页，且不会随后自动登录。
        val cancelClient = loggedOutFake(autoResolveEnrollmentPolls = -1)
        cancelClient.start()
        val cancelScope = authTestScope()
        val cancelController = newDeviceController(deviceNotRegisteredStub(cancelClient), cancelScope)
        cancelController.beginEnrollment()
        val requestId = assertNotNull(cancelController.state.value.pendingApproval?.requestId)

        cancelController.cancelNewDeviceEnrollmentNow()

        val cancelled = cancelController.state.value
        assertEquals(AuthScreen.LOGIN, cancelled.screen)
        assertNull(cancelled.pendingApproval)
        assertNull(cancelled.authenticated)
        val cancelNotice = assertNotNull(cancelled.noticeText).resolveForTest()
        assertTrue(cancelNotice.contains("取消"), "取消后应给出中文提示：$cancelNotice")
        assertEquals("已取消等待老设备批准。", cancelNotice)
        // core 侧也进入 invalidated（本地取消，不撤销服务端）。
        assertEquals(
            NewDeviceEnrollmentState.INVALIDATED,
            cancelClient.pollNewDeviceEnrollment(requestId).state,
        )
        delay(20L)
        assertNull(cancelController.state.value.authenticated, "取消后不应自动登录")

        cancelScope.cancel()
        cancelClient.stop()
    }

    // -----------------------------------------------------------------
    // EX-4：轮询终态（expired / invalidated / 未知 state）
    // -----------------------------------------------------------------

    @Test
    fun expiredEnrollmentStopsPollingWithExpiredTerminalText() = runBlocking {
        val client = loggedOutFake(
            autoResolveEnrollmentPolls = 1,
            enrollmentOutcome = NewDeviceEnrollmentState.EXPIRED,
        )
        client.start()
        val scope = authTestScope()
        val polls = AtomicInteger(0)
        val stub = StubPodCoreClient(
            delegate = client,
            loginOverride = { _, _ -> LoginResult.DeviceNotRegistered },
            pollEnrollmentOverride = { requestId ->
                polls.incrementAndGet()
                client.pollNewDeviceEnrollment(requestId)
            },
        )
        val controller = newDeviceController(stub, scope)
        controller.beginEnrollment()

        awaitUntil("入网请求应进入 expired 终态") {
            controller.state.value.pendingApproval?.isTerminal == true
        }

        val terminal = assertNotNull(controller.state.value.pendingApproval)
        assertEquals(NewDeviceEnrollmentState.EXPIRED, terminal.state)
        assertEquals(
            "入网请求已过期。请重新发起新设备入网。",
            assertNotNull(terminal.terminalStateText).resolveForTest(),
        )
        assertNull(terminal.errorText, "终态 errorText 必须为 null（不显示 Retry）")
        assertFalse(terminal.canRetry, "终态不显示重试按钮")
        assertFalse(terminal.polling, "终态应停止轮询")
        assertNull(controller.state.value.authenticated)

        val callsAtTerminal = polls.get()
        assertEquals(1, callsAtTerminal, "expired 应在第 1 次 poll 后停机")
        delay(40L)
        assertEquals(callsAtTerminal, polls.get(), "终态后不应再 poll")

        scope.cancel()
        client.stop()
    }

    @Test
    fun invalidatedEnrollmentStopsPollingWithInvalidatedTerminalText() = runBlocking {
        // 走 Fake 的任意 enrollmentOutcome（EX-4 Fake 支持 invalidated，不再回退 approved）。
        val client = loggedOutFake(
            autoResolveEnrollmentPolls = 1,
            enrollmentOutcome = NewDeviceEnrollmentState.INVALIDATED,
        )
        client.start()
        val scope = authTestScope()
        val polls = AtomicInteger(0)
        val stub = StubPodCoreClient(
            delegate = client,
            loginOverride = { _, _ -> LoginResult.DeviceNotRegistered },
            pollEnrollmentOverride = { requestId ->
                polls.incrementAndGet()
                client.pollNewDeviceEnrollment(requestId)
            },
        )
        val controller = newDeviceController(stub, scope)
        controller.beginEnrollment()

        awaitUntil("入网请求应进入 invalidated 终态") {
            controller.state.value.pendingApproval?.isTerminal == true
        }

        val terminal = assertNotNull(controller.state.value.pendingApproval)
        assertEquals(NewDeviceEnrollmentState.INVALIDATED, terminal.state)
        assertEquals(
            "本次等待已取消。可以重新发起新设备入网。",
            assertNotNull(terminal.terminalStateText).resolveForTest(),
        )
        assertNull(terminal.errorText)
        assertFalse(terminal.canRetry)
        assertFalse(terminal.polling)
        assertNull(controller.state.value.authenticated)

        val callsAtTerminal = polls.get()
        assertEquals(1, callsAtTerminal, "invalidated 应在第 1 次 poll 后停机")
        delay(40L)
        assertEquals(callsAtTerminal, polls.get(), "终态后不应再 poll")

        scope.cancel()
        client.stop()
    }

    @Test
    fun unknownEnrollmentStateStopsPollingAndShowsUnknownTerminalText() = runBlocking {
        // EX-4 核心回归：旧实现只对 known terminal 停机，未知 state 会一直 poll。
        // Fake 原样保留任意 enrollmentOutcome 字符串（未知 state 不再回退 approved）。
        val client = loggedOutFake(
            autoResolveEnrollmentPolls = 1,
            enrollmentOutcome = "future_state",
        )
        client.start()
        val scope = authTestScope()
        val polls = AtomicInteger(0)
        val stub = StubPodCoreClient(
            delegate = client,
            loginOverride = { _, _ -> LoginResult.DeviceNotRegistered },
            pollEnrollmentOverride = { requestId ->
                polls.incrementAndGet()
                client.pollNewDeviceEnrollment(requestId)
            },
        )
        val controller = newDeviceController(stub, scope)
        controller.beginEnrollment()

        awaitUntil("未知 state 也应进入终态") {
            controller.state.value.pendingApproval?.isTerminal == true
        }

        val terminal = assertNotNull(controller.state.value.pendingApproval)
        assertEquals("future_state", terminal.state)
        assertEquals(
            "入网请求状态异常（future_state），请返回登录后重试。",
            assertNotNull(terminal.terminalStateText).resolveForTest(),
        )
        assertFalse(terminal.isWaiting, "未知 state 不应停在等待态")
        assertFalse(terminal.polling, "未知 state 必须停止轮询")
        assertNull(terminal.errorText, "未知 state 是终态：不给可循环的 Retry")
        assertFalse(terminal.canRetry)
        assertNull(controller.state.value.authenticated)

        val callsAtTerminal = polls.get()
        assertEquals(1, callsAtTerminal, "未知 state 应在第 1 次 poll 后停机")
        delay(40L)
        assertEquals(callsAtTerminal, polls.get(), "未知 state 终态后不应再 poll")

        scope.cancel()
        client.stop()
    }

    // -----------------------------------------------------------------
    // EX-4：404 / 409 已结束（poll 与 complete）
    // -----------------------------------------------------------------

    @Test
    fun pollNotFoundEntersTerminalWithoutRetryAndStopsPolling() = runBlocking {
        val client = loggedOutFake(autoResolveEnrollmentPolls = -1)
        client.start()
        val scope = authTestScope()
        val polls = AtomicInteger(0)
        val stub = StubPodCoreClient(
            delegate = client,
            loginOverride = { _, _ -> LoginResult.DeviceNotRegistered },
            pollEnrollmentOverride = {
                polls.incrementAndGet()
                throw protocol(404, CoreErrorCodes.DEVICE_REQUEST_NOT_FOUND)
            },
        )
        val controller = newDeviceController(stub, scope)
        controller.beginEnrollment()

        awaitUntil("poll 404 应进入终态") {
            controller.state.value.pendingApproval?.isTerminal == true
        }

        val terminal = assertNotNull(controller.state.value.pendingApproval)
        assertEquals(
            "入网请求已失效，请重新发起新设备入网。",
            assertNotNull(terminal.terminalStateText).resolveForTest(),
            "404 应显示专用「请求已失效」终态文案",
        )
        assertNull(terminal.errorText, "404 已结束：errorText 必须为 null")
        assertFalse(terminal.canRetry, "404 已结束：不显示重试按钮（不再无限 Retry）")
        assertFalse(terminal.isWaiting)
        assertFalse(terminal.polling)
        assertNull(controller.state.value.authenticated)

        val callsAtTerminal = polls.get()
        assertEquals(1, callsAtTerminal)
        delay(40L)
        assertEquals(callsAtTerminal, polls.get(), "404 终态后不应再轮询")

        scope.cancel()
        client.stop()
    }

    @Test
    fun pollAlreadyResolvedMapsReasonFromDetailsAndStopsPolling() = runBlocking {
        val expectedByReason = linkedMapOf(
            "rejected" to "老设备拒绝了本次入网请求。请核对设备名后重新发起，或联系老设备持有人。",
            "expired" to "入网请求已过期。请重新发起新设备入网。",
            "invalidated" to "本次等待已取消。可以重新发起新设备入网。",
        )
        for ((reason, expectedText) in expectedByReason) {
            val client = loggedOutFake(autoResolveEnrollmentPolls = -1)
            client.start()
            val scope = authTestScope()
            val polls = AtomicInteger(0)
            val stub = StubPodCoreClient(
                delegate = client,
                loginOverride = { _, _ -> LoginResult.DeviceNotRegistered },
                pollEnrollmentOverride = {
                    polls.incrementAndGet()
                    throw protocol(
                        status = 409,
                        code = CoreErrorCodes.DEVICE_REQUEST_ALREADY_RESOLVED,
                        details = """{"reason":"$reason"}""",
                    )
                },
            )
            val controller = newDeviceController(stub, scope)
            controller.beginEnrollment()

            awaitUntil("$reason：409 resolved 应进入终态") {
                controller.state.value.pendingApproval?.isTerminal == true
            }

            val terminal = assertNotNull(controller.state.value.pendingApproval)
            assertEquals(reason, terminal.state, "409 details.reason 应还原为对应终态 state")
            assertEquals(
                expectedText,
                assertNotNull(terminal.terminalStateText).resolveForTest(),
            )
            assertNull(terminal.errorText, "$reason：终态 errorText 必须为 null")
            assertFalse(terminal.canRetry, "$reason：终态不显示重试按钮")
            assertFalse(terminal.polling, "$reason：终态应停止轮询")
            assertNull(controller.state.value.authenticated)

            val callsAtTerminal = polls.get()
            assertEquals(1, callsAtTerminal, "$reason：应在第 1 次 poll 后停机")
            delay(30L)
            assertEquals(callsAtTerminal, polls.get(), "$reason：终态后不应再 poll")

            scope.cancel()
            client.stop()
        }
    }

    @Test
    fun pollAlreadyResolvedWithoutUsableReasonFallsBackToGenericTerminal() = runBlocking {
        val unusableDetails = listOf(
            null,
            "",
            "not-json",
            """{"reason":"something_new"}""",
            """{"reason":123}""",
            """{"other":"rejected"}""",
        )
        for (details in unusableDetails) {
            val client = loggedOutFake(autoResolveEnrollmentPolls = -1)
            client.start()
            val scope = authTestScope()
            val polls = AtomicInteger(0)
            val stub = StubPodCoreClient(
                delegate = client,
                loginOverride = { _, _ -> LoginResult.DeviceNotRegistered },
                pollEnrollmentOverride = {
                    polls.incrementAndGet()
                    throw protocol(
                        status = 409,
                        code = CoreErrorCodes.DEVICE_REQUEST_ALREADY_RESOLVED,
                        details = details,
                    )
                },
            )
            val controller = newDeviceController(stub, scope)
            controller.beginEnrollment()

            awaitUntil("details 不可用（$details）也应进入终态") {
                controller.state.value.pendingApproval?.isTerminal == true
            }

            val terminal = assertNotNull(controller.state.value.pendingApproval)
            assertEquals(
                "入网请求已结束（可能已被拒绝、过期或取消），请重新发起新设备入网。",
                assertNotNull(terminal.terminalStateText).resolveForTest(),
                "reason 解析失败应回落通用「已结束」终态文案（details=$details）",
            )
            assertNull(terminal.errorText, "details=$details：不保留阻塞错误")
            assertFalse(terminal.canRetry, "details=$details：不显示重试按钮")
            assertFalse(terminal.polling)

            val callsAtTerminal = polls.get()
            assertEquals(1, callsAtTerminal)
            delay(20L)
            assertEquals(callsAtTerminal, polls.get(), "details=$details：终态后不应再 poll")

            scope.cancel()
            client.stop()
        }
    }

    @Test
    fun completeNotFoundEntersTerminalWithoutRetry() = runBlocking {
        val client = loggedOutFake(autoResolveEnrollmentPolls = -1)
        client.start()
        val scope = authTestScope()
        val polls = AtomicInteger(0)
        val completes = AtomicInteger(0)
        val stub = StubPodCoreClient(
            delegate = client,
            loginOverride = { _, _ -> LoginResult.DeviceNotRegistered },
            pollEnrollmentOverride = { requestId ->
                polls.incrementAndGet()
                enrollmentSnapshot(requestId, NewDeviceEnrollmentState.APPROVED)
            },
            completeEnrollmentOverride = {
                completes.incrementAndGet()
                throw protocol(404, CoreErrorCodes.DEVICE_REQUEST_NOT_FOUND)
            },
        )
        val controller = newDeviceController(stub, scope)
        controller.beginEnrollment()

        awaitUntil("complete 404 应进入终态") {
            controller.state.value.pendingApproval?.isTerminal == true
        }

        val terminal = assertNotNull(controller.state.value.pendingApproval)
        assertEquals(
            "入网请求已失效，请重新发起新设备入网。",
            assertNotNull(terminal.terminalStateText).resolveForTest(),
        )
        assertNull(terminal.errorText, "complete 404 已结束：errorText 必须为 null")
        assertFalse(terminal.canRetry, "complete 404 已结束：不显示重试按钮")
        assertFalse(terminal.checking, "不应停留在「正在完成入网」")
        assertFalse(terminal.polling)
        assertNull(controller.state.value.authenticated)

        delay(40L)
        assertEquals(1, polls.get(), "complete 404 终态后不再轮询")
        assertEquals(1, completes.get(), "complete 404 终态后不再自动重试 complete")

        scope.cancel()
        client.stop()
    }

    @Test
    fun completeAlreadyResolvedMapsReasonOrFallsBackAndEntersTerminal() = runBlocking {
        val cases = listOf(
            CompleteResolvedCase(
                details = """{"reason":"rejected"}""",
                expectedState = NewDeviceEnrollmentState.REJECTED,
                expectedText = "老设备拒绝了本次入网请求。请核对设备名后重新发起，或联系老设备持有人。",
            ),
            CompleteResolvedCase(
                details = """{"reason":"expired"}""",
                expectedState = NewDeviceEnrollmentState.EXPIRED,
                expectedText = "入网请求已过期。请重新发起新设备入网。",
            ),
            CompleteResolvedCase(
                details = null,
                expectedState = null,
                expectedText = "入网请求已结束（可能已被拒绝、过期或取消），请重新发起新设备入网。",
            ),
        )
        for (case in cases) {
            val client = loggedOutFake(autoResolveEnrollmentPolls = -1)
            client.start()
            val scope = authTestScope()
            val polls = AtomicInteger(0)
            val completes = AtomicInteger(0)
            val stub = StubPodCoreClient(
                delegate = client,
                loginOverride = { _, _ -> LoginResult.DeviceNotRegistered },
                pollEnrollmentOverride = { requestId ->
                    polls.incrementAndGet()
                    enrollmentSnapshot(requestId, NewDeviceEnrollmentState.APPROVED)
                },
                completeEnrollmentOverride = {
                    completes.incrementAndGet()
                    throw protocol(
                        status = 409,
                        code = CoreErrorCodes.DEVICE_REQUEST_ALREADY_RESOLVED,
                        details = case.details,
                    )
                },
            )
            val controller = newDeviceController(stub, scope)
            controller.beginEnrollment()

            awaitUntil("complete 409 resolved（details=${case.details}）应进入终态") {
                controller.state.value.pendingApproval?.isTerminal == true
            }

            val terminal = assertNotNull(controller.state.value.pendingApproval)
            if (case.expectedState != null) {
                assertEquals(case.expectedState, terminal.state, "complete 409 reason 应还原 state")
            }
            assertEquals(
                case.expectedText,
                assertNotNull(terminal.terminalStateText).resolveForTest(),
            )
            assertNull(terminal.errorText, "complete 已结束：errorText 必须为 null（无 Retry）")
            assertFalse(terminal.canRetry, "complete 已结束：不显示重试按钮")
            assertFalse(terminal.checking)
            assertFalse(terminal.polling)
            assertNull(controller.state.value.authenticated)

            delay(40L)
            assertEquals(1, polls.get(), "complete 已结束终态后不再轮询")
            assertEquals(1, completes.get(), "complete 已结束终态后不再自动重试 complete")

            scope.cancel()
            client.stop()
        }
    }

    // -----------------------------------------------------------------
    // EX-4：complete 409 request_not_pending（恢复轮询，有界）
    // -----------------------------------------------------------------

    @Test
    fun completeNotPendingResumesPollingThenCompletes() = runBlocking {
        val client = loggedOutFake(autoResolveEnrollmentPolls = -1)
        client.start()
        val scope = authTestScope()
        val polls = AtomicInteger(0)
        val completes = AtomicInteger(0)
        val pollStates = listOf(
            NewDeviceEnrollmentState.APPROVED,
            NewDeviceEnrollmentState.PENDING,
            NewDeviceEnrollmentState.APPROVED,
        )
        val stub = StubPodCoreClient(
            delegate = client,
            loginOverride = { _, _ -> LoginResult.DeviceNotRegistered },
            pollEnrollmentOverride = { requestId ->
                val index = polls.getAndIncrement()
                val state = pollStates.getOrElse(index) { NewDeviceEnrollmentState.PENDING }
                enrollmentSnapshot(requestId, state)
            },
            completeEnrollmentOverride = {
                if (completes.getAndIncrement() == 0) {
                    throw protocol(409, CoreErrorCodes.REQUEST_NOT_PENDING)
                }
                testAuthSession()
            },
        )
        val controller = newDeviceController(stub, scope)
        controller.beginEnrollment()

        awaitUntil("complete 遇 request_not_pending 应恢复轮询并最终完成登录") {
            controller.state.value.authenticated != null
        }

        val session = assertNotNull(controller.state.value.authenticated)
        assertEquals("d100", session.deviceId)
        assertNull(controller.state.value.pendingApproval, "登录后等待状态应清空")
        assertEquals(2, completes.get(), "complete 共 2 次：首次 not_pending → 恢复轮询后再 complete")
        assertEquals(3, polls.get(), "poll 共 3 次：approved → pending → approved")

        scope.cancel()
        client.stop()
    }

    @Test
    fun completeNotPendingRepeatedStopsWithManualRetryInsteadOfLoopingForever() = runBlocking {
        val client = loggedOutFake(autoResolveEnrollmentPolls = -1)
        client.start()
        val scope = authTestScope()
        val polls = AtomicInteger(0)
        val completes = AtomicInteger(0)
        val stub = StubPodCoreClient(
            delegate = client,
            loginOverride = { _, _ -> LoginResult.DeviceNotRegistered },
            pollEnrollmentOverride = { requestId ->
                polls.incrementAndGet()
                enrollmentSnapshot(requestId, NewDeviceEnrollmentState.APPROVED)
            },
            completeEnrollmentOverride = {
                completes.incrementAndGet()
                throw protocol(409, CoreErrorCodes.REQUEST_NOT_PENDING)
            },
        )
        val controller = newDeviceController(stub, scope)
        controller.beginEnrollment()

        awaitUntil("连续 request_not_pending 后应停在阻塞错误（可手动重试）") {
            controller.state.value.pendingApproval?.errorText != null
        }

        val blocked = assertNotNull(controller.state.value.pendingApproval)
        assertEquals(NewDeviceEnrollmentState.PENDING, blocked.state, "回到等待态等待人工处理")
        assertFalse(blocked.polling, "自动轮询已停止")
        assertFalse(blocked.isTerminal, "不是终态：允许手动重试")
        assertTrue(blocked.canRetry, "应显示重试按钮（不再是「已批准但 Retry 死循环」）")
        assertEquals("老设备还没有批准，请稍候再试。", blocked.errorText?.resolveForTest())
        assertNull(blocked.message)
        assertFalse(blocked.checking)
        assertNull(controller.state.value.authenticated)

        delay(40L)
        assertEquals(2, polls.get(), "自动恢复有上限：poll 2 次后停止")
        assertEquals(2, completes.get(), "自动恢复有上限：complete 2 次后停止")

        // 手动重试：状态是 pending（非 approved）→ 重启轮询；再次连续 not_pending 仍会有界停止。
        controller.retryEnrollmentCheck()
        awaitUntil("手动重试后仍应有界停止") {
            polls.get() >= 4 && controller.state.value.pendingApproval?.errorText != null
        }
        delay(30L)
        assertEquals(4, polls.get(), "手动重试后仍应有界：poll 不再增长")
        assertEquals(4, completes.get(), "手动重试后仍应有界：complete 不再增长")
        assertNull(controller.state.value.authenticated)

        scope.cancel()
        client.stop()
    }

    // -----------------------------------------------------------------
    // EX-4：取消等待（只清本地，不撤销服务端）
    // -----------------------------------------------------------------

    @Test
    fun cancelCleanupFailureEmbedsNestedAuthMessageInNotice() = runBlocking {
        // 本地入网记录清理失败（可重试网络错误）：外层提示应嵌套映射后的错误文案，
        // 且措辞是「本地清理失败 + 服务端请求会过期失效」，不再称「撤销服务端请求」。
        val client = loggedOutFake(autoResolveEnrollmentPolls = -1)
        client.start()
        val scope = authTestScope()
        val stub = StubPodCoreClient(
            delegate = client,
            loginOverride = { _, _ -> LoginResult.DeviceNotRegistered },
            cancelEnrollmentOverride = {
                throw CoreException(
                    CoreFailure.Transport(
                        kind = TransportKind.TIMEOUT,
                        detail = "cancel timed out (fake)",
                        retryable = true,
                    ),
                )
            },
        )
        val controller = newDeviceController(stub, scope)
        controller.beginEnrollment()

        controller.cancelNewDeviceEnrollmentNow()

        val cancelled = controller.state.value
        assertEquals(AuthScreen.LOGIN, cancelled.screen)
        assertNull(cancelled.pendingApproval)
        assertNull(cancelled.authenticated)
        assertEquals(
            "已停止等待；本地入网记录清理失败：请求超时，请检查网络后重试。（服务端请求会过期失效）",
            cancelled.noticeText?.resolveForTest(),
            "清理失败应把嵌套的 authMessage 拼进外层提示，且措辞不再称撤销服务端请求",
        )

        scope.cancel()
        client.stop()
    }

    @Test
    fun cancelTreatsResolvedRequestAsEndedWithoutFailureNotice() = runBlocking {
        val failures = listOf(
            protocol(404, CoreErrorCodes.DEVICE_REQUEST_NOT_FOUND),
            protocol(409, CoreErrorCodes.DEVICE_REQUEST_ALREADY_RESOLVED),
            protocol(409, CoreErrorCodes.REQUEST_NOT_PENDING),
        )
        for (failure in failures) {
            val client = loggedOutFake(autoResolveEnrollmentPolls = -1)
            client.start()
            val scope = authTestScope()
            val stub = StubPodCoreClient(
                delegate = client,
                loginOverride = { _, _ -> LoginResult.DeviceNotRegistered },
                cancelEnrollmentOverride = { throw failure },
            )
            val controller = newDeviceController(stub, scope)
            controller.beginEnrollment()
            assertNotNull(controller.state.value.pendingApproval?.requestId)

            controller.cancelNewDeviceEnrollmentNow()

            val cancelled = controller.state.value
            assertEquals(AuthScreen.LOGIN, cancelled.screen, "${failure.failure.code}：取消后回登录页")
            assertNull(cancelled.pendingApproval)
            assertNull(cancelled.authenticated)
            assertEquals(
                "已取消等待老设备批准。",
                cancelled.noticeText?.resolveForTest(),
                "${failure.failure.code}：请求已结束，视为清理成功、不提示失败",
            )

            scope.cancel()
            client.stop()
        }
    }

    // -----------------------------------------------------------------
    // M4 §0.2：终态「重新发起入网」复用登录表单保留的凭据（无独立填表页）
    // -----------------------------------------------------------------

    @Test
    fun restartEnrollmentAfterTerminalReusesRetainedLoginCredentials() = runBlocking {
        val client = loggedOutFake(
            autoResolveEnrollmentPolls = 1,
            enrollmentOutcome = NewDeviceEnrollmentState.REJECTED,
        )
        client.start()
        val scope = authTestScope()
        val polls = AtomicInteger(0)
        val stub = StubPodCoreClient(
            delegate = client,
            loginOverride = { _, _ -> LoginResult.DeviceNotRegistered },
            pollEnrollmentOverride = { requestId ->
                polls.incrementAndGet()
                client.pollNewDeviceEnrollment(requestId)
            },
        )
        val controller = newDeviceController(stub, scope)
        controller.beginEnrollment()

        awaitUntil("首次入网应进入 rejected 终态") {
            controller.state.value.pendingApproval?.isTerminal == true
        }
        val firstRequestId = assertNotNull(controller.state.value.pendingApproval?.requestId)
        assertEquals(1, polls.get())

        // 终态页「重新发起入网」：没有独立填表页，直接用登录表单里保留的账号/密码/服务器重新 begin。
        controller.restartNewDeviceEnrollment()
        awaitUntil("重新发起入网应生成新请求并再次进入终态") {
            controller.state.value.pendingApproval?.isTerminal == true && polls.get() >= 2
        }

        val restarted = assertNotNull(controller.state.value.pendingApproval)
        assertEquals(AuthScreen.NEW_DEVICE_PENDING, controller.state.value.screen)
        assertEquals(NewDeviceEnrollmentState.REJECTED, restarted.state)
        val restartedRequestId = assertNotNull(restarted.requestId)
        assertTrue(restartedRequestId != firstRequestId, "重新发起应生成新的入网请求")
        assertEquals(TEST_SERVER_URL, client.serverBaseUrl)
        assertNull(controller.state.value.errorText)
        assertNull(controller.state.value.authenticated)

        controller.showLogin()
        assertEquals(AuthScreen.LOGIN, controller.state.value.screen)
        assertNull(controller.state.value.pendingApproval)

        scope.cancel()
        client.stop()
    }

    // -----------------------------------------------------------------
    // helpers
    // -----------------------------------------------------------------

    private class CompleteResolvedCase(
        val details: String?,
        val expectedState: String?,
        val expectedText: String,
    )

    private fun newDeviceController(
        core: PodCoreClient,
        scope: CoroutineScope,
    ): AuthController = AuthController(
        core = core,
        scope = scope,
        enrollmentPollIntervalMs = 1L,
    )

    private suspend fun AuthController.beginEnrollment() {
        fillLoginForm()
        assertTrue(login(), "DeviceNotRegistered 登录应自动进入等待批准")
        assertEquals(AuthScreen.NEW_DEVICE_PENDING, state.value.screen)
        assertNotNull(state.value.pendingApproval, "自动入网后应有等待状态")
    }

    private fun enrollmentSnapshot(requestId: String, state: String) = NewDeviceEnrollment(
        requestId = requestId,
        deviceId = "d100",
        deviceName = "Pod移动端",
        fingerprint = "0123456789abcdef",
        state = state,
    )

    private fun protocol(
        status: Int,
        code: String,
        details: String? = null,
        retryable: Boolean = false,
    ): CoreException = CoreException(
        CoreFailure.Protocol(
            code = code,
            httpStatus = status,
            serverMessage = "fake server message (never shown)",
            retryable = retryable,
            details = details,
        ),
    )
}
