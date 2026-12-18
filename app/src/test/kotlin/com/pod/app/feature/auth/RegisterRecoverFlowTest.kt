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

/** 注册（一次性恢复种子弹窗）与找回（失败保留表单）流程。 */
class RegisterRecoverFlowTest {

    @Test
    fun registerShowsOneShotRecoverySeedThatRequiresLocalCodeConfirmation() = runBlocking {
        val client = loggedOutFake()
        client.start()
        val scope = authTestScope()
        val controller = AuthController(
            core = client,
            scope = scope,
            seedConfirmCodeGenerator = { "321654" },
        )
        controller.fillLoginForm()
        controller.showRegister()
        assertEquals(AuthScreen.REGISTER, controller.state.value.screen)

        controller.editRegisterPassword("fake-password")
        controller.editRegisterNickname("本机用户")

        assertTrue(controller.register(), "注册应成功")

        // 1) 成功后先弹一次性恢复种子，不直接回调登录。
        val withPrompt = controller.state.value
        val prompt = assertNotNull(withPrompt.recoverySeedPrompt, "注册成功必须弹出恢复种子确认")
        assertEquals(TEST_RECOVERY_SEED, prompt.seed, "应展示 core 返回的一次性恢复种子")
        assertEquals("321654", prompt.confirmCode, "确认数字应为本地生成的 6 位数字")
        assertNull(withPrompt.authenticated, "未完成本地确认前不能进入主界面")
        assertEquals(AuthScreen.REGISTER, withPrompt.screen)
        assertFalse(withPrompt.submitting)

        // 2) 错误数字不能关闭弹窗，也不能放行。
        controller.editSeedConfirmInput("000000")
        controller.confirmRecoverySeed()
        val afterWrongCode = controller.state.value
        val retainedPrompt = assertNotNull(
            afterWrongCode.recoverySeedPrompt,
            "确认数字错误时弹窗不能关闭",
        )
        val inputError = assertNotNull(retainedPrompt.inputError, "确认数字错误应给出内联提示")
        assertEquals("数字不一致，请核对后再确认。", inputError.resolveForTest())
        assertNull(afterWrongCode.authenticated)

        // 3) 正确数字 → 关闭弹窗、丢弃种子、给出不含种子的会话。
        controller.editSeedConfirmInput("321654")
        controller.confirmRecoverySeed()
        val done = controller.state.value
        assertNull(done.recoverySeedPrompt, "确认后应立即清空弹窗与种子")
        val session = assertNotNull(done.authenticated, "确认后应回调登录结果")
        assertEquals(TEST_ACCOUNT_ID, session.account.accountId)
        assertNull(session.recoverySeed, "交给根路由的会话不应包含恢复种子")
        assertFalse(
            done.toString().contains(TEST_RECOVERY_SEED),
            "确认后状态里不应残留恢复种子",
        )

        scope.cancel()
        client.stop()
    }

    @Test
    fun recoverFailureKeepsFormAndMapsCoreCodeToChinese() = runBlocking {
        val client = loggedOutFake()
        client.start()
        val scope = authTestScope()
        var receivedSeed = ""
        val stub = StubPodCoreClient(
            delegate = client,
            recoverOverride = { recoverySeed, _ ->
                receivedSeed = recoverySeed
                throw CoreException(
                    CoreFailure.Protocol(
                        code = CoreErrorCodes.INVALID_PROOF,
                        httpStatus = 400,
                        serverMessage = "invalid recovery proof (fake)",
                        retryable = false,
                    ),
                )
            },
        )
        val controller = AuthController(stub, scope)
        controller.fillLoginForm()
        controller.showRecover()

        val rawSeedInput = "abcd-efghjkmnpqrstvwxyz0123"
        controller.editRecoverySeed(rawSeedInput)
        controller.editRecoverPassword("new-fake-password")

        assertFalse(controller.recover(), "core 失败时找回应返回 false")

        // 归一化后才交给 core：小写/分隔符被规范化，长度 26；设备名不再作为认证参数上传。
        assertEquals(TEST_RECOVERY_SEED, receivedSeed)

        val state = controller.state.value
        assertEquals(AuthScreen.RECOVER, state.screen, "失败后应留在找回页")
        assertEquals(
            "恢复种子格式不正确，请核对后重试。",
            state.errorText?.resolveForTest(),
            "按 code 映射中文文案",
        )
        assertNull(state.authenticated)
        assertFalse(state.submitting)
        assertEquals(rawSeedInput, state.recover.recoverySeed, "失败后应保留用户输入的种子")
        assertEquals("new-fake-password", state.recover.newPassword, "失败后应保留新密码")

        scope.cancel()
        client.stop()
    }

    @Test
    fun seedIssuedByCoreIsDisplayedUppercaseAndDroppedAfterConfirm() = runBlocking {
        val client = loggedOutFake()
        client.start()
        val scope = authTestScope()
        val lowercaseSeed = TEST_RECOVERY_SEED.lowercase()
        val stub = StubPodCoreClient(
            delegate = client,
            // 模拟 Real 映射层之前的原始小写种子：AuthController 必须兜底成 26 字符大写再展示。
            registerOverride = { password, nickname, inviteCode ->
                client.register(password, nickname, inviteCode)
                    .copy(recoverySeed = lowercaseSeed)
            },
        )
        val controller = AuthController(
            core = stub,
            scope = scope,
            seedConfirmCodeGenerator = { "112233" },
        )
        controller.fillLoginForm()
        controller.showRegister()
        controller.editRegisterPassword("fake-password")

        assertTrue(controller.register())
        val prompt = assertNotNull(controller.state.value.recoverySeedPrompt)
        assertEquals(TEST_RECOVERY_SEED, prompt.seed, "种子展示必须为 26 字符大写")
        assertEquals(26, prompt.seed.length, "恢复种子为 26 字符")

        controller.editSeedConfirmInput("112233")
        controller.confirmRecoverySeed()
        val done = controller.state.value
        assertNull(done.recoverySeedPrompt, "确认后立即丢弃种子")
        assertNotNull(done.authenticated)
        assertFalse(done.toString().contains(TEST_RECOVERY_SEED), "状态里不得残留大写种子")
        assertFalse(done.toString().contains(lowercaseSeed), "状态里不得残留小写种子")

        scope.cancel()
        client.stop()
    }
}
