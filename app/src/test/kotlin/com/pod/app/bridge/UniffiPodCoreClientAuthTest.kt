package com.pod.app.bridge

import com.pod.core.FfiException
import com.pod.core.FfiEvent
import com.pod.core.FfiLocalErrorKind
import com.pod.core.FfiLoginResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking

class UniffiPodCoreClientAuthTest {

    private suspend fun failureOf(block: suspend () -> Unit): CoreFailure {
        try {
            block()
        } catch (e: CoreException) {
            return e.failure
        }
        throw AssertionError("expected CoreException")
    }

    // ------------------------------------------------------------------
    // 生命周期
    // ------------------------------------------------------------------

    @Test
    fun startPassesConfigAndStoresAndDrainsAutoConfigureLoggedOut() = runBlocking {
        val h = ClientHarness(
            prefs = MemoryCorePrefs(serverBaseUrl = " https://pod.example.com/// "),
        )
        try {
            h.start()

            val config = h.gateway.config!!
            assertEquals("/tmp/pod-client-test", config.dataDir)
            assertEquals("https://pod.example.com", config.serverBaseUrl)
            assertNull(config.logFilter)
            assertEquals(2u, config.workerThreads)
            assertNull(config.accountId)
            assertNull(config.deviceId)
            assertTrue(h.gateway.keyStore === h.stores)
            assertTrue(h.gateway.secretStore === h.stores)

            assertEquals("https://pod.example.com", h.client.serverBaseUrl)
            assertEquals(SessionState.LoggedOut, h.client.sessionState.value)
            assertEquals(ConnectionPhase.OFFLINE, h.client.connectionPhase.value)
            assertEquals(1, h.log.countOf<CoreEvent.SessionStarted>())
            // startWithStores 的 auto-configure 入队 LoggedOut → 在 start() 内排空并被抑制。
            assertEquals(0, h.log.countOf<CoreEvent.SessionStateChanged>())

            // 幂等：再次 start 不重建 core。
            h.client.start()
            assertEquals(1, h.gateway.calls.count { it == "startWithStores" })

            // 泵空转一段时间后仍不应冒出陈旧 LoggedOut。
            delay(30)
            assertEquals(0, h.log.countOf<CoreEvent.SessionStateChanged>())
            assertTrue(h.handle.pollCalls.isNotEmpty())
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun startWithEmptyServerDoesNotAutoConfigure() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = ""))
        try {
            h.start()
            assertEquals("", h.gateway.config!!.serverBaseUrl)
            assertEquals("", h.client.serverBaseUrl)
            assertEquals(SessionState.LoggedOut, h.client.sessionState.value)
            assertEquals(1, h.log.countOf<CoreEvent.SessionStarted>())
            assertEquals(0, h.log.countOf<CoreEvent.SessionStateChanged>())
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun commandsBeforeStartFailWithNotReadyWithoutTouchingFfi() = runBlocking {
        val h = ClientHarness()
        try {
            assertEquals(
                CoreFailure.NotReady("core 未启动"),
                failureOf { h.client.login("acc0000000000", "pw") },
            )
            assertEquals(
                CoreFailure.NotReady("core 未启动"),
                failureOf { h.client.configureServer("https://pod.example.com") },
            )
            assertEquals(
                CoreFailure.NotReady("core 未启动"),
                failureOf { h.client.devices() },
            )
            assertEquals(
                CoreFailure.NotReady("core 未启动"),
                failureOf { h.client.wipe() },
            )
            // 未启动时 autoLogin 受门禁保护；auto_login_allowed 默认 true → NotReady（不调 FFI）。
            assertEquals(
                CoreFailure.NotReady("core 未启动"),
                failureOf { h.client.autoLogin() },
            )
            // stop 幂等：未启动直接返回，不发 Shutdown。
            h.client.stop()
            assertTrue(h.gateway.calls.isEmpty())
            assertEquals(0, h.log.countOf<CoreEvent.Shutdown>())
        } finally {
            h.close()
        }
    }

    @Test
    fun startFailureMapsFfiExceptionAndRuntimeErrors() = runBlocking {
        val h = ClientHarness()
        try {
            h.gateway.startFailure = FfiException.Local(FfiLocalErrorKind.STORAGE, "db open failed")
            val local = failureOf { h.client.start() }
            assertEquals(LocalFailureKind.STORAGE, (local as CoreFailure.Local).kind)
            assertEquals(CoreFailure.Local(LocalFailureKind.STORAGE, "db open failed"), local)
            assertEquals(SessionState.LoggedOut, h.client.sessionState.value)

            // 可重试：修复后再次 start 成功。
            h.gateway.startFailure = null
            h.client.start()
            assertTrue(h.log.countOf<CoreEvent.SessionStarted>() >= 1)
            h.client.stop()
            h.log.clear()

            // 非 Ffi 异常（JNA/初始化）→ Internal("ffi-load")。
            h.gateway.handle.running = false
            h.gateway.startFailure = IllegalStateException("jna boom")
            val internal = failureOf { h.client.start() }
            assertEquals(CoreFailure.Internal("ffi-load"), internal)
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun stopEmitsFinalSequenceAndIsIdempotent() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            h.handle.loginPasswordResult = FfiLoginResult.Authenticated(authSession())
            h.client.login("acc0000000000", "pw")
            awaitUntil { h.handle.pollCalls.isNotEmpty() }
            h.log.clear()

            h.client.stop()
            assertEquals(SessionState.LoggedOut, h.client.sessionState.value)
            assertEquals(ConnectionPhase.OFFLINE, h.client.connectionPhase.value)
            val tail = h.log.events.takeLast(3)
            assertTrue(tail[0] is CoreEvent.SessionStateChanged && (tail[0] as CoreEvent.SessionStateChanged).state is SessionState.LoggedOut)
            assertTrue(tail[1] is CoreEvent.ConnectionChanged && (tail[1] as CoreEvent.ConnectionChanged).phase == ConnectionPhase.OFFLINE)
            assertEquals(CoreEvent.Shutdown, tail[2])
            assertEquals(1, h.handle.shutdownCalls)
            assertTrue(h.handle.destroyed)

            // 幂等 + 停止后命令 NotReady（不触 FFI）。
            val before = h.gateway.calls.size
            h.client.stop()
            assertEquals(before, h.gateway.calls.size)
            assertEquals(
                CoreFailure.NotReady("core 未启动"),
                failureOf { h.client.devices() },
            )
            assertEquals("https://pod.example.com", h.client.serverBaseUrl)
        } finally {
            h.close()
        }
    }

    @Test
    fun stopDrainsQueuedEventsBeforeFinalSequence() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            h.handle.loginPasswordResult = FfiLoginResult.Authenticated(authSession())
            h.client.login("acc0000000000", "pw")
            awaitUntil { h.handle.pollCalls.isNotEmpty() }
            h.handle.clearEvents()
            h.handle.enqueue(FfiEvent.ConversationsChanged(count = 7L))
            h.log.clear()

            h.client.stop()
            val events = h.log.events
            assertTrue(events[0] is CoreEvent.ConversationsChanged)
            assertEquals(7, (events[0] as CoreEvent.ConversationsChanged).count)
            // stop 统一收尾（即便前面已有 LoggedOut 映射，也保证末三条为状态/离线/Shutdown）。
            assertTrue(events.dropLast(3).isNotEmpty())
            assertEquals(CoreEvent.Shutdown, events.last())
        } finally {
            h.close()
        }
    }

    @Test
    fun restartAfterStopWorks() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            h.client.stop()
            h.log.clear()
            h.client.start()
            assertTrue(h.log.countOf<CoreEvent.SessionStarted>() >= 1)
            assertEquals(SessionState.LoggedOut, h.client.sessionState.value)
            assertEquals("https://pod.example.com", h.client.serverBaseUrl)
        } finally {
            h.client.stop()
            h.close()
        }
    }

    // ------------------------------------------------------------------
    // login / autoLogin
    // ------------------------------------------------------------------

    @Test
    fun loginSuccessSetsStateBeforeReturnAndPumpEventIsDeduplicated() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com", autoLoginAllowed = false))
        try {
            h.start()
            val account = ffiAccount(accountId = "acc1111111111", nickname = "阿甲")
            h.handle.loginPasswordResult = FfiLoginResult.Authenticated(
                authSession(account = account, deviceId = "d7", seed = null),
            )
            h.log.clear()

            val result = h.client.login("acc1111111111", "secret")

            val authenticated = result as LoginResult.Authenticated
            assertEquals("acc1111111111", authenticated.session.account.accountId)
            assertEquals("阿甲", authenticated.session.account.nickname)
            assertEquals("d7", authenticated.session.deviceId)
            assertNull(authenticated.session.recoverySeed)
            // 命令返回前已置态 + emit（R4）。
            val state = h.client.sessionState.value as SessionState.Authenticated
            assertEquals("acc1111111111", state.account.accountId)
            assertEquals("d7", state.deviceId)
            assertEquals(1, h.log.countOf<CoreEvent.SessionStateChanged>())
            assertTrue(h.prefs.autoLoginAllowed)
            assertEquals(listOf("acc1111111111" to "secret"), h.handle.loginCalls)

            // 事件泵随后收到 core 的 Authenticated → 去重，不重复 emit。
            awaitUntil { h.handle.pollCalls.isNotEmpty() }
            delay(20)
            assertEquals(1, h.log.countOf<CoreEvent.SessionStateChanged>())
            assertEquals(SessionState.Authenticated(state.account, "d7"), h.client.sessionState.value)

            // 认证后首次刷新 best-effort：refreshSync → refreshConversations(200)。
            awaitUntil(description = "initial refresh") { h.handle.refreshSyncCalls.isNotEmpty() }
            awaitUntil(description = "refresh conversations") { h.handle.refreshConversationLimits.isNotEmpty() }
            assertEquals(200u, h.handle.refreshConversationLimits.first())
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun loginDeviceNotRegisteredDisablesAutoLogin() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com", autoLoginAllowed = true))
        try {
            h.start()
            h.handle.loginPasswordResult = FfiLoginResult.DeviceNotRegistered
            h.log.clear()
            assertEquals(LoginResult.DeviceNotRegistered, h.client.login("acc0000000000", "pw"))
            assertFalse(h.prefs.autoLoginAllowed)
            assertEquals(SessionState.LoggedOut, h.client.sessionState.value)
            assertEquals(0, h.log.countOf<CoreEvent.SessionStateChanged>())
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun loginOriginMismatchShortCircuitsWithoutCallingFfi() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://new.example.com"))
        try {
            h.start()
            h.handle.storedIdentityValue = ffiStoredIdentity(serverOrigin = "https://old.example.com")
            val result = h.client.login("acc0000000000", "pw")
            assertEquals(LoginResult.DeviceNotRegistered, result)
            assertTrue(h.handle.loginCalls.isEmpty())
            assertFalse(h.prefs.autoLoginAllowed)
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun loginSameOriginIgnoresCaseAndTrailingSlash() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            h.handle.storedIdentityValue = ffiStoredIdentity(serverOrigin = "https://Pod.Example.com/")
            h.handle.loginPasswordResult = FfiLoginResult.Authenticated(authSession())
            val result = h.client.login("acc0000000000", "pw")
            assertTrue(result is LoginResult.Authenticated)
            assertEquals(1, h.handle.loginCalls.size)
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun loginProtocolErrorPreservesAllFailureFieldsAndState() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            val protocol = FfiException.Protocol(
                code = "invalid_credentials",
                status = 401,
                serverMessage = "invalid credentials",
                retryable = false,
                details = null,
            )
            h.handle.loginPasswordFailure = protocol
            val failure = failureOf { h.client.login("acc0000000000", "bad") }
            assertEquals(CoreFailure.Protocol("invalid_credentials", 401, "invalid credentials", false, null), failure)
            assertEquals(SessionState.LoggedOut, h.client.sessionState.value)
            assertEquals(0, h.log.countOf<CoreEvent.AuthRequired>())
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun autoLoginGatesOnFlagServerAndOrigin() = runBlocking {
        // 1) flag=false：不启动也可直接返回，不调 FFI。
        val gated = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com", autoLoginAllowed = false))
        try {
            assertEquals(LoginResult.DeviceNotRegistered, gated.client.autoLogin())
            assertTrue(gated.handle.autoLoginCalls.isEmpty())
            assertTrue(gated.gateway.calls.isEmpty())
        } finally {
            gated.close()
        }

        // 2) server 为空：不调 FFI，返回 DeviceNotRegistered 并禁用自动登录。
        val noServer = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "", autoLoginAllowed = true))
        try {
            noServer.start()
            assertEquals(LoginResult.DeviceNotRegistered, noServer.client.autoLogin())
            assertTrue(noServer.handle.autoLoginCalls.isEmpty())
            assertFalse(noServer.prefs.autoLoginAllowed)
        } finally {
            noServer.client.stop()
            noServer.close()
        }

        // 3) origin 不一致：短路。
        val mismatch = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://new.example.com", autoLoginAllowed = true))
        try {
            mismatch.start()
            mismatch.handle.storedIdentityValue = ffiStoredIdentity(serverOrigin = "https://old.example.com")
            assertEquals(LoginResult.DeviceNotRegistered, mismatch.client.autoLogin())
            assertTrue(mismatch.handle.autoLoginCalls.isEmpty())
            assertFalse(mismatch.prefs.autoLoginAllowed)
        } finally {
            mismatch.client.stop()
            mismatch.close()
        }
    }

    @Test
    fun autoLoginSuccessAndDeviceNotRegistered() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com", autoLoginAllowed = true))
        try {
            h.start()
            val session = authSession(account = ffiAccount(accountId = "acc1111111111", nickname = "阿甲"), deviceId = "d8", seed = null)
            h.handle.storedIdentityValue = ffiStoredIdentity(accountId = "acc1111111111", deviceId = "d8", serverOrigin = "https://pod.example.com")
            h.handle.autoLoginResult = FfiLoginResult.Authenticated(session)
            h.log.clear()

            val result = h.client.autoLogin()
            val state = h.client.sessionState.value as SessionState.Authenticated
            assertEquals("acc1111111111", state.account.accountId)
            assertEquals("d8", state.deviceId)
            assertTrue(result is LoginResult.Authenticated)
            assertTrue(h.prefs.autoLoginAllowed)
            assertEquals(1, h.handle.autoLoginCalls.size)
            awaitUntil { h.handle.pollCalls.isNotEmpty() }
            delay(20)
            assertEquals(1, h.log.countOf<CoreEvent.SessionStateChanged>())

            // DeviceNotRegistered → 禁用自动登录。
            h.client.stop()
            h.log.clear()
            h.client.start()
            h.prefs.autoLoginAllowed = true
            h.handle.autoLoginResult = FfiLoginResult.DeviceNotRegistered
            assertEquals(LoginResult.DeviceNotRegistered, h.client.autoLogin())
            assertFalse(h.prefs.autoLoginAllowed)
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun autoLoginTransportFailureKeepsFlagAndPropagates() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com", autoLoginAllowed = true))
        try {
            h.start()
            h.handle.autoLoginFailure = FfiException.Transport("connect", "offline", true)
            val failure = failureOf { h.client.autoLogin() }
            assertEquals(CoreFailure.Transport(TransportKind.CONNECT, "offline", true), failure)
            assertTrue(h.prefs.autoLoginAllowed)
            assertEquals(SessionState.LoggedOut, h.client.sessionState.value)
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun autoLoginTransportFailureCanSucceedOnLaterRetryWithoutRecreatingClient() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com", autoLoginAllowed = true))
        try {
            h.start()
            h.handle.autoLoginFailure = FfiException.Transport("connect", "offline", true)
            failureOf { h.client.autoLogin() }
            assertTrue(h.prefs.autoLoginAllowed)
            assertEquals(1, h.handle.autoLoginCalls.size)

            // 网络恢复后同一个 client 再次 autoLogin：flag 与设备身份未被失败破坏。
            h.handle.autoLoginFailure = null
            val session = authSession(account = ffiAccount(accountId = "acc1111111111"), deviceId = "d8")
            h.handle.autoLoginResult = FfiLoginResult.Authenticated(session)
            val retried = h.client.autoLogin()

            assertTrue(retried is LoginResult.Authenticated)
            assertTrue(h.client.sessionState.value is SessionState.Authenticated)
            assertEquals(2, h.handle.autoLoginCalls.size)
            assertTrue(h.prefs.autoLoginAllowed)
        } finally {
            h.client.stop()
            h.close()
        }
    }

    // ------------------------------------------------------------------
    // register / recover / logout
    // ------------------------------------------------------------------

    @Test
    fun registerSendsNoDeviceNameAndUppercasesSeed() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            val session = authSession(
                account = ffiAccount(accountId = "acc2222222222", nickname = "新用户"),
                deviceId = "d9",
                seed = "abcdefghijklmnopqrstuvwxyz",
            )
            h.handle.registerResult = session
            h.log.clear()

            val issued = h.client.register(
                password = "pw",
                nickname = "新用户",
                inviteCode = "INV1",
            )

            assertEquals("ABCDEFGHIJKLMNOPQRSTUVWXYZ", issued.recoverySeed)
            assertEquals(26, issued.recoverySeed!!.length)
            assertEquals("acc2222222222", issued.account.accountId)
            assertEquals("d9", issued.deviceId)
            // 注册只传 password/nickname/inviteCode（deviceName 入参已彻底移除）。
            assertEquals(RegisterArgs("pw", "新用户", "INV1"), h.handle.registerCalls.single())
            assertTrue(h.prefs.autoLoginAllowed)
            assertTrue(h.client.sessionState.value is SessionState.Authenticated)
            assertEquals(1, h.log.countOf<CoreEvent.SessionStateChanged>())
            // 种子只经返回值；不落 prefs、不进事件、不进状态。
            assertFalse(h.prefs.serverBaseUrl.contains("ABCDEFGHIJKLMNOPQRSTUVWXYZ"))
            assertFalse(h.log.events.any { it.toString().contains("ABCDEFGHIJKLMNOPQRSTUVWXYZ") })
            awaitUntil { h.handle.pollCalls.isNotEmpty() }
            delay(20)
            assertEquals(1, h.log.countOf<CoreEvent.SessionStateChanged>())
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun recoverSendsOnlySeedAndPasswordAndUppercasesSeed() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            h.handle.recoverResult = authSession(seed = "bbbbbbbbbbbbbbbbbbbbbbbbbb")
            val recovered = h.client.recover("seed-with-dashes", "newpw")
            assertEquals("BBBBBBBBBBBBBBBBBBBBBBBBBB", recovered.recoverySeed)
            // 找回只传 recoverySeed/newPassword（deviceName 入参已彻底移除）。
            assertEquals(RecoverArgs("seed-with-dashes", "newpw"), h.handle.recoverCalls.single())
            assertTrue(h.client.sessionState.value is SessionState.Authenticated)
            assertTrue(h.prefs.autoLoginAllowed)
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun logoutEmitsLoggedOutAndDisablesAutoLogin() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            h.handle.loginPasswordResult = FfiLoginResult.Authenticated(authSession())
            h.client.login("acc0000000000", "pw")
            awaitUntil { h.handle.pollCalls.isNotEmpty() }
            assertTrue(h.prefs.autoLoginAllowed)
            h.log.clear()

            h.client.logout()
            assertFalse(h.prefs.autoLoginAllowed)
            awaitUntil(description = "logged out event") {
                h.client.sessionState.value is SessionState.LoggedOut
            }
            assertEquals(0, h.log.countOf<CoreEvent.AuthRequired>())
            assertTrue(h.log.ofType<CoreEvent.SessionStateChanged>().any { it.state is SessionState.LoggedOut })
            assertTrue(h.log.ofType<CoreEvent.ConnectionChanged>().any { it.phase == ConnectionPhase.OFFLINE })
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun logoutFailureIsThrownButLocalLogoutStillCompletes() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            h.handle.loginPasswordResult = FfiLoginResult.Authenticated(authSession())
            h.client.login("acc0000000000", "pw")
            awaitUntil { h.handle.pollCalls.isNotEmpty() }
            h.log.clear()
            h.handle.logoutFailure = FfiException.Transport("timeout", "slow", true)

            val failure = failureOf { h.client.logout() }
            assertEquals(CoreFailure.Transport(TransportKind.TIMEOUT, "slow", true), failure)
            assertFalse(h.prefs.autoLoginAllowed)
            // core 已本地登出；残留事件由泵切状态。
            awaitUntil(description = "logged out after failed logout") {
                h.client.sessionState.value is SessionState.LoggedOut
            }
            assertEquals(ConnectionPhase.OFFLINE, h.client.connectionPhase.value)
            assertEquals(1, h.handle.logoutCalls)
        } finally {
            h.client.stop()
            h.close()
        }
    }

    // ------------------------------------------------------------------
    // configureServer（同址短路 / 换址排空 / N1）
    // ------------------------------------------------------------------

    @Test
    fun configureServerSameUrlWhileAuthenticatedShortCircuits() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            h.handle.loginPasswordResult = FfiLoginResult.Authenticated(authSession())
            h.client.login("acc0000000000", "pw")
            awaitUntil { h.handle.pollCalls.isNotEmpty() }
            h.log.clear()

            h.client.configureServer("https://pod.example.com/")

            assertTrue(h.handle.configureCalls.isEmpty())
            assertTrue(h.client.sessionState.value is SessionState.Authenticated)
            assertTrue(h.prefs.autoLoginAllowed)
            assertEquals(0, h.log.countOf<CoreEvent.SessionStateChanged>())
            assertEquals("https://pod.example.com", h.client.serverBaseUrl)
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun configureServerSameUrlWhileLoggedOutStillConfiguresAndSuppressesLoggedOut() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            h.log.clear()
            h.client.configureServer("https://pod.example.com")
            assertEquals(listOf("https://pod.example.com"), h.handle.configureCalls)
            assertEquals(0, h.log.countOf<CoreEvent.SessionStateChanged>())
            assertEquals(SessionState.LoggedOut, h.client.sessionState.value)
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun configureServerNewUrlDrainsLoggedOutAndNextLoginIsNotOverwritten() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://old.example.com"))
        try {
            h.start()
            h.handle.loginPasswordResult = FfiLoginResult.Authenticated(authSession())
            h.client.login("acc0000000000", "pw")
            awaitUntil { h.handle.pollCalls.isNotEmpty() }
            h.log.clear()

            h.client.configureServer("https://new.example.com/")

            // 换址成功：规范化、持久化、禁用自动登录、命令内排空并 emit LoggedOut → OFFLINE。
            assertEquals(listOf("https://new.example.com/"), h.handle.configureCalls)
            assertEquals("https://new.example.com", h.client.serverBaseUrl)
            assertEquals("https://new.example.com", h.prefs.serverBaseUrl)
            assertFalse(h.prefs.autoLoginAllowed)
            assertEquals(SessionState.LoggedOut, h.client.sessionState.value)
            assertEquals(ConnectionPhase.OFFLINE, h.client.connectionPhase.value)
            val states = h.log.ofType<CoreEvent.SessionStateChanged>()
            assertEquals(1, states.size)
            assertTrue(states.single().state is SessionState.LoggedOut)
            assertTrue(h.log.ofType<CoreEvent.ConnectionChanged>().any { it.phase == ConnectionPhase.OFFLINE })

            // N1：随后登录成功置 Authenticated；泵不得再冒出陈旧 LoggedOut。
            h.log.clear()
            h.handle.loginPasswordResult = FfiLoginResult.Authenticated(
                authSession(account = ffiAccount(accountId = "acc3333333333"), deviceId = "d3"),
            )
            h.client.login("acc3333333333", "pw")
            assertTrue(h.client.sessionState.value is SessionState.Authenticated)
            awaitUntil { h.handle.pollCalls.isNotEmpty() }
            delay(40)
            assertTrue(h.log.ofType<CoreEvent.SessionStateChanged>().none { it.state is SessionState.LoggedOut })
            assertEquals(1, h.log.ofType<CoreEvent.SessionStateChanged>().size)
            assertTrue(h.client.sessionState.value is SessionState.Authenticated)
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun startAutoConfigureLoggedOutDoesNotOverwriteLogin() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            h.handle.loginPasswordResult = FfiLoginResult.Authenticated(authSession())
            h.client.login("acc0000000000", "pw")
            awaitUntil { h.handle.pollCalls.isNotEmpty() }
            delay(40)
            assertTrue(h.client.sessionState.value is SessionState.Authenticated)
            assertEquals(1, h.log.ofType<CoreEvent.SessionStateChanged>().size)
            assertTrue(h.log.ofType<CoreEvent.SessionStateChanged>().none { it.state is SessionState.LoggedOut })
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun configureServerInvalidUrlMapsLocalConfigAndKeepsSession() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            h.handle.loginPasswordResult = FfiLoginResult.Authenticated(authSession())
            h.client.login("acc0000000000", "pw")
            h.handle.configureFailure = FfiException.Local(FfiLocalErrorKind.CONFIG, "bad url")
            val before = h.client.sessionState.value

            val failure = failureOf { h.client.configureServer("ftp://bad") }

            assertEquals(CoreFailure.Local(LocalFailureKind.CONFIG, "bad url"), failure)
            assertEquals(before, h.client.sessionState.value)
            assertEquals("https://pod.example.com", h.client.serverBaseUrl)
            assertTrue(h.prefs.autoLoginAllowed)
        } finally {
            h.client.stop()
            h.close()
        }
    }

    // ------------------------------------------------------------------
    // AuthRequired 命令路径
    // ------------------------------------------------------------------

    @Test
    fun authRequiredCommandPathSynthesizesLoggedOutOfflineAndDisablesAutoLogin() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            h.handle.loginPasswordResult = FfiLoginResult.Authenticated(authSession())
            h.client.login("acc0000000000", "pw")
            awaitUntil { h.handle.pollCalls.isNotEmpty() }
            h.log.clear()
            h.handle.devicesFailure = FfiException.AuthRequired("device_revoked")

            val failure = failureOf { h.client.devices() }

            assertEquals(CoreFailure.AuthRequired("device_revoked"), failure)
            assertEquals(SessionState.LoggedOut, h.client.sessionState.value)
            assertEquals(ConnectionPhase.OFFLINE, h.client.connectionPhase.value)
            assertFalse(h.prefs.autoLoginAllowed)
            val events = h.log.events
            assertEquals(2, events.size)
            assertTrue(events[0] is CoreEvent.SessionStateChanged && (events[0] as CoreEvent.SessionStateChanged).state is SessionState.LoggedOut)
            assertTrue(events[1] is CoreEvent.ConnectionChanged && (events[1] as CoreEvent.ConnectionChanged).phase == ConnectionPhase.OFFLINE)
            // 命令路径不额外发 AuthRequired 事件（UI 从异常获得原因）。
            assertEquals(0, h.log.countOf<CoreEvent.AuthRequired>())

            // 已 LoggedOut 时再 AuthRequired：只抛异常/禁 flag，不重复状态事件。
            h.log.clear()
            h.handle.devicesFailure = FfiException.AuthRequired("login_required")
            val second = failureOf { h.client.devices() }
            assertEquals(CoreFailure.AuthRequired("login_required"), second)
            assertEquals(0, h.log.countOf<CoreEvent.SessionStateChanged>())
            assertFalse(h.prefs.autoLoginAllowed)
        } finally {
            h.client.stop()
            h.close()
        }
    }

    // ------------------------------------------------------------------
    // wipe
    // ------------------------------------------------------------------

    @Test
    fun wipeClearsIdentityDisablesAutoLoginEmitsEventsAndKeepsServer() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            h.handle.loginPasswordResult = FfiLoginResult.Authenticated(authSession())
            h.client.login("acc0000000000", "pw")
            awaitUntil { h.handle.pollCalls.isNotEmpty() }
            h.log.clear()

            h.client.wipe()

            assertEquals(1, h.clearAllCalls)
            assertEquals(1, h.handle.wipeCalls)
            assertFalse(h.prefs.autoLoginAllowed)
            assertEquals(SessionState.LoggedOut, h.client.sessionState.value)
            assertEquals(ConnectionPhase.OFFLINE, h.client.connectionPhase.value)
            // server 保留（core/Kotlin 都不清）。
            assertEquals("https://pod.example.com", h.client.serverBaseUrl)
            assertEquals("https://pod.example.com", h.prefs.serverBaseUrl)
            // 事件顺序与 Fake 对齐：LoggedOut → OFFLINE → ConversationsChanged(0)。
            val events = h.log.events
            assertEquals(3, events.size)
            assertTrue(events[0] is CoreEvent.SessionStateChanged && (events[0] as CoreEvent.SessionStateChanged).state is SessionState.LoggedOut)
            assertTrue(events[1] is CoreEvent.ConnectionChanged && (events[1] as CoreEvent.ConnectionChanged).phase == ConnectionPhase.OFFLINE)
            assertEquals(0, (events[2] as CoreEvent.ConversationsChanged).count)
            // 不销毁/重建 core。
            assertTrue(h.handle.calls.none { it == "shutdown" || it == "destroy" })
            assertEquals(1, h.gateway.calls.count { it == "startWithStores" })

            // wipe 后仍可立即登录（core 仍 running）。
            h.handle.loginPasswordResult = FfiLoginResult.Authenticated(authSession())
            h.client.login("acc0000000000", "pw")
            assertTrue(h.client.sessionState.value is SessionState.Authenticated)
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun wipeClearAllFailureIsLoggedButWipeStillSucceeds() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            h.handle.loginPasswordResult = FfiLoginResult.Authenticated(authSession())
            h.client.login("acc0000000000", "pw")
            h.clearAllFailure = IllegalStateException("disk")
            h.log.clear()

            h.client.wipe()

            assertEquals(SessionState.LoggedOut, h.client.sessionState.value)
            assertFalse(h.prefs.autoLoginAllowed)
            assertTrue(h.log.events.any { it is CoreEvent.ConversationsChanged })
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun wipeFailurePropagatesAndSkipsCleaner() = runBlocking {
        val h = ClientHarness(prefs = MemoryCorePrefs(serverBaseUrl = "https://pod.example.com"))
        try {
            h.start()
            h.handle.loginPasswordResult = FfiLoginResult.Authenticated(authSession())
            h.client.login("acc0000000000", "pw")
            h.handle.wipeFailure = FfiException.Local(FfiLocalErrorKind.STORAGE, "db")

            val failure = failureOf { h.client.wipe() }

            assertEquals(CoreFailure.Local(LocalFailureKind.STORAGE, "db"), failure)
            assertEquals(0, h.clearAllCalls)
            assertTrue(h.prefs.autoLoginAllowed)
            assertTrue(h.client.sessionState.value is SessionState.Authenticated)
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun allCommandsRequireStartedCore() = runBlocking {
        val h = ClientHarness()
        try {
            val commands: List<Pair<String, suspend () -> Unit>> = listOf(
                "logout" to { h.client.logout() },
                "pendingRequests" to { h.client.pendingRequests() },
                "devices" to { h.client.devices() },
                "revokeDevice" to { h.client.revokeDevice("d1") },
                "renameDevice" to { h.client.renameDevice("d1", "x") },
                "beginEnrollment" to { h.client.beginNewDeviceEnrollment("acc0000000000", "pw") },
                "completeEnrollment" to { h.client.completeNewDeviceEnrollment("req") },
                "conversations" to { h.client.conversations() },
                "agents" to { h.client.agents() },
                "moments" to { h.client.moments() },
            )
            for ((name, command) in commands) {
                val failure = failureOf { command() }
                assertEquals(CoreFailure.NotReady("core 未启动"), failure, "command=$name")
            }
            assertTrue(h.gateway.calls.isEmpty())
        } finally {
            h.close()
        }
    }
}
