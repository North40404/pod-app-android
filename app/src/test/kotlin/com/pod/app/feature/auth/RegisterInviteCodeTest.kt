package com.pod.app.feature.auth

import com.pod.app.bridge.CoreErrorCodes
import com.pod.app.bridge.CoreException
import com.pod.app.bridge.CoreFailure
import com.pod.app.ui.text.resolveForTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking

/** 注册邀请码（邀请码可选）：trim 后经 core.register(inviteCode) 传递、成功清空、失败保留并映射错误。 */
class RegisterInviteCodeTest {

    @Test
    fun filledInviteCodeIsTrimmedAndPassedToCoreRegister() = runBlocking {
        val client = loggedOutFake()
        client.start()
        val scope = authTestScope()
        var received: Triple<String, String?, String?>? = null
        val stub = StubPodCoreClient(
            delegate = client,
            registerOverride = { password, nickname, inviteCode ->
                received = Triple(password, nickname, inviteCode)
                client.register(password, nickname, inviteCode)
            },
        )
        val controller = AuthController(stub, scope)
        controller.fillLoginForm()
        controller.showRegister()
        controller.editRegisterPassword("fake-password")
        controller.editRegisterNickname("  本机用户  ")
        controller.editRegisterInviteCode("  INVITE-CODE-01  ")

        assertTrue(controller.register(), "填了邀请码的注册应成功")
        assertEquals(
            Triple("fake-password", "本机用户", "INVITE-CODE-01"),
            received,
            "邀请码应 trim 后经 core.register(inviteCode=...) 传入",
        )

        scope.cancel()
        client.stop()
    }

    @Test
    fun blankInviteCodeIsPassedAsNull() = runBlocking {
        for (raw in listOf("", "   ", "\t\n")) {
            val client = loggedOutFake()
            client.start()
            val scope = authTestScope()
            var calls = 0
            var received: String? = "unset"
            val stub = StubPodCoreClient(
                delegate = client,
                registerOverride = { password, nickname, inviteCode ->
                    calls += 1
                    received = inviteCode
                    client.register(password, nickname, inviteCode)
                },
            )
            val controller = AuthController(stub, scope)
            controller.fillLoginForm()
            controller.showRegister()
            controller.editRegisterPassword("fake-password")
            controller.editRegisterInviteCode(raw)

            assertTrue(controller.register(), "邀请码为空白时注册应成功（raw=${raw.replace("\n", "\\n")}）")
            assertEquals(1, calls)
            assertNull(received, "邀请码为空/全空白时应传 null，不上送空串")

            scope.cancel()
            client.stop()
        }
    }

    @Test
    fun successfulRegisterClearsPasswordAndInviteCode() = runBlocking {
        val client = loggedOutFake()
        client.start()
        val scope = authTestScope()
        val controller = AuthController(
            core = client,
            scope = scope,
            seedConfirmCodeGenerator = { "123456" },
        )
        controller.fillLoginForm()
        controller.showRegister()
        controller.editRegisterPassword("fake-password")
        controller.editRegisterNickname("本机用户")
        controller.editRegisterInviteCode("  INVITE-01  ")

        assertTrue(controller.register())
        val state = controller.state.value
        assertEquals("", state.register.password, "注册成功后应清空密码")
        assertEquals("", state.register.inviteCode, "注册成功后应清空邀请码")
        assertNotNull(state.recoverySeedPrompt, "成功后仍进入一次性恢复种子确认")
        assertNull(state.errorText)

        scope.cancel()
        client.stop()
    }

    @Test
    fun inviteCodeFailureKeepsInputAndMapsInvalidInviteCode() = runBlocking {
        val client = loggedOutFake()
        client.start()
        val scope = authTestScope()
        val stub = StubPodCoreClient(
            delegate = client,
            registerOverride = { _, _, _ ->
                throw CoreException(
                    CoreFailure.Protocol(
                        code = CoreErrorCodes.INVALID_INVITE_CODE,
                        httpStatus = 403,
                        serverMessage = "invalid invite code (fake)",
                        retryable = false,
                    ),
                )
            },
        )
        val controller = AuthController(stub, scope)
        controller.fillLoginForm()
        controller.showRegister()
        controller.editRegisterPassword("fake-password")
        controller.editRegisterInviteCode("  WRONG-CODE  ")

        assertFalse(controller.register(), "core 拒绝邀请码时注册应失败")
        val state = controller.state.value
        assertEquals(AuthScreen.REGISTER, state.screen, "失败后应留在注册页")
        assertFalse(state.submitting)
        assertEquals("邀请码不正确或已失效。", state.errorText?.resolveForTest())
        assertEquals("  WRONG-CODE  ", state.register.inviteCode, "失败后应保留邀请码原输入")
        assertEquals("fake-password", state.register.password, "失败后应保留密码")
        assertNull(state.recoverySeedPrompt)
        assertNull(state.authenticated)

        scope.cancel()
        client.stop()
    }
}
