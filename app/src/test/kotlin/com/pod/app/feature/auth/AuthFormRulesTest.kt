package com.pod.app.feature.auth

import com.pod.app.ui.text.resolveForTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking

/** F04：登录前表单字段规则统一在 AuthFormRules，并与服务端 ValidatePassword / Crockford accountId 同口径。 */
class AuthFormRulesTest {
    private val server = "https://pod.example.com"
    private val validAccountId = "acc0000000001"

    @Test
    fun accountIdRequires13CharCrockfordBase32AfterTrimAndLowercase() {
        assertEquals("acc0000000001", AuthFormRules.normalizeAccountId("  ACC0000000001  "))
        assertNull(
            AuthFormRules.validateLogin(
                server,
                AuthFormRules.normalizeAccountId("  ACC0000000001  "),
                "x",
            ),
        )
        assertEquals(
            "请填写账号 ID。",
            AuthFormRules.validateLogin(server, "", "x")?.resolveForTest(),
        )

        val invalidIds = listOf(
            validAccountId.dropLast(1),
            validAccountId + "1",
            validAccountId.dropLast(1) + "i",
            validAccountId.dropLast(1) + "l",
            validAccountId.dropLast(1) + "o",
            validAccountId.dropLast(1) + "u",
            validAccountId.dropLast(1) + "-",
            validAccountId.uppercase(),
        )
        for (accountId in invalidIds) {
            assertEquals(
                "账号 ID 应为 13 位小写 Crockford 字符（不含 I、L、O、U），请核对后重试。",
                AuthFormRules.validateLogin(server, accountId, "x")?.resolveForTest(),
                "非法 accountId 应被本地拦下：$accountId",
            )
        }
    }

    @Test
    fun newPasswordMatchesServerRulesAndCountsUnicodeCodePoints() {
        assertEquals(
            "密码至少 8 位。",
            AuthFormRules.validateRegister(server, "1234567", "")?.resolveForTest(),
        )
        assertNull(AuthFormRules.validateRegister(server, "12345678", ""))
        assertNull(AuthFormRules.validateRegister(server, "a".repeat(128), ""))
        assertEquals(
            "密码不能超过 128 个字符。",
            AuthFormRules.validateRegister(server, "a".repeat(129), "")?.resolveForTest(),
        )

        // 4 个 emoji 是 4 个码点（UTF-16 长度 8）：必须按码点判为过短。
        assertEquals(
            "密码至少 8 位。",
            AuthFormRules.validateRegister(server, "😀".repeat(4), "")?.resolveForTest(),
        )
        assertNull(AuthFormRules.validateRegister(server, "😀".repeat(8), ""))
        assertNull(AuthFormRules.validateRegister(server, "😀".repeat(128), ""))
        assertEquals(
            "密码不能超过 128 个字符。",
            AuthFormRules.validateRegister(server, "😀".repeat(129), "")?.resolveForTest(),
        )

        val whitespaceOrNul = listOf(" password", "password ", "\tpassword", "password\n", "pass\u0000word")
        for (password in whitespaceOrNul) {
            assertEquals(
                "密码不能包含 NUL 空字符，且首尾不能是空白。",
                AuthFormRules.validateRegister(server, password, "")?.resolveForTest(),
                "服务端拒绝的密码本地也应拦下：${password.replace("\u0000", "\\0")}",
            )
        }
        assertNull(AuthFormRules.validateRegister(server, "pass word", ""), "内部空格允许")
        assertEquals(
            "密码至少 8 位。",
            AuthFormRules.validateRecover(server, TEST_RECOVERY_SEED, "short")?.resolveForTest(),
            "找回的新密码与注册密码同规则",
        )
    }

    @Test
    fun loginPasswordOnlyRequiresNonEmpty() {
        assertEquals(
            "请填写密码。",
            AuthFormRules.validateLogin(server, validAccountId, "")?.resolveForTest(),
        )
        assertNull(
            AuthFormRules.validateLogin(server, validAccountId, "short"),
            "登录密码不做新密码格式校验，错密码由服务端统一 invalid_credentials",
        )
    }

    @Test
    fun nicknameLimitCountsCodePointsAndEmptyFallsBackToServerDefault() {
        assertNull(AuthFormRules.validateRegister(server, "fake-password", ""))
        assertNull(AuthFormRules.validateRegister(server, "fake-password", "x".repeat(32)))
        assertNull(
            AuthFormRules.validateRegister(server, "fake-password", "😀".repeat(32)),
            "32 个 emoji 是 32 个码点（UTF-16 长度 64），应通过",
        )
        for (nickname in listOf("x".repeat(33), "😀".repeat(33))) {
            assertEquals(
                "昵称不能超过 32 个字符。",
                AuthFormRules.validateRegister(server, "fake-password", nickname)?.resolveForTest(),
            )
        }
    }

    @Test
    fun serverUrlPredicateMatchesCoreNormalizeBaseUrl() {
        val valid = listOf(
            "https://pod.example.com",
            "http://127.0.0.1:8800",
            " https://pod.example.com/// ",
            "https://pod.example.com/prefix",
        )
        for (url in valid) {
            assertTrue(AuthFormRules.isValidServerUrl(url), "应接受合法 server URL：$url")
        }

        val invalid = listOf(
            "",
            "   ",
            "ftp://pod.example.com",
            "https://",
            "https:///path",
            "https://pod.example.com?x=1",
            "https://pod.example.com/#frag",
            "https://pod.example.com/a b",
            "https://pod.example.com\nx",
        )
        for (url in invalid) {
            assertFalse(AuthFormRules.isValidServerUrl(url), "应拒绝非法 server URL：$url")
        }

        val error = assertNotNull(AuthFormRules.validateLogin("ftp://pod.example.com", validAccountId, "x"))
        assertTrue(error.resolveForTest().contains("服务器地址不合法"), error.resolveForTest())
    }

    @Test
    fun controllerRejectsInvalidAccountIdBeforeCallingCore() = runBlocking {
        val client = loggedOutFake()
        client.start()
        val scope = authTestScope()
        var loginCalls = 0
        val stub = StubPodCoreClient(
            delegate = client,
            loginOverride = { accountId, password ->
                loginCalls += 1
                client.login(accountId, password)
            },
        )
        val controller = AuthController(stub, scope)
        controller.fillLoginForm()
        controller.editAccountId("acc000000000i")

        assertFalse(controller.login())
        assertEquals(
            "账号 ID 应为 13 位小写 Crockford 字符（不含 I、L、O、U），请核对后重试。",
            controller.state.value.errorText?.resolveForTest(),
        )
        assertEquals(0, loginCalls, "非法账号不应调用 core.login")
        assertEquals(AuthScreen.LOGIN, controller.state.value.screen)

        // 大写 / 首尾空白经归一化后仍可登录，并让小写后的 accountId 进入 core。
        var receivedAccountId = ""
        val normalizedStub = StubPodCoreClient(
            delegate = client,
            loginOverride = { accountId, password ->
                receivedAccountId = accountId
                client.login(accountId, password)
            },
        )
        val normalizedController = AuthController(normalizedStub, scope)
        normalizedController.fillLoginForm()
        normalizedController.editAccountId("  ACC0000000001  ")
        assertTrue(normalizedController.login())
        assertEquals(validAccountId, receivedAccountId)

        scope.cancel()
        client.stop()
    }

    @Test
    fun controllerRejectsOutOfContractPasswordAndNicknameBeforeCallingCore() = runBlocking {
        val client = loggedOutFake()
        client.start()
        val scope = authTestScope()
        var registerCalls = 0
        val stub = StubPodCoreClient(
            delegate = client,
            registerOverride = { password, nickname, inviteCode ->
                registerCalls += 1
                client.register(password, nickname, inviteCode)
            },
        )
        val controller = AuthController(stub, scope)
        controller.fillLoginForm()
        controller.showRegister()

        controller.editRegisterPassword(" password")
        assertFalse(controller.register())
        assertEquals(
            "密码不能包含 NUL 空字符，且首尾不能是空白。",
            controller.state.value.errorText?.resolveForTest(),
        )
        controller.editRegisterPassword("a".repeat(129))
        assertFalse(controller.register())
        assertEquals("密码不能超过 128 个字符。", controller.state.value.errorText?.resolveForTest())
        controller.editRegisterPassword("fake-password")
        controller.editRegisterNickname("😀".repeat(33))
        assertFalse(controller.register())
        assertEquals("昵称不能超过 32 个字符。", controller.state.value.errorText?.resolveForTest())
        assertEquals(0, registerCalls, "本地校验失败不应调用 core.register")

        controller.editRegisterNickname("x".repeat(32))
        assertTrue(controller.register(), "32 个 ASCII 字符的昵称应通过")
        assertEquals(1, registerCalls)

        scope.cancel()
        client.stop()
    }
}
