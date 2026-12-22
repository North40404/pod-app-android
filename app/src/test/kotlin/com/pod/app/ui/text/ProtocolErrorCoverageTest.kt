package com.pod.app.ui.text

import com.pod.app.R
import com.pod.app.bridge.CoreErrorCodes
import com.pod.app.bridge.CoreFailure
import com.pod.app.feature.auth.authMessage
import com.pod.app.feature.conversations.userMessage
import com.pod.app.feature.settings.toSettingsMessage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * F06 覆盖矩阵：遍历全部 CoreErrorCodes，每页要么显式映射，要么走本地 unknown 兜底。
 * 未覆盖列表是显式声明（有意 fallback），新增协议码会让测试失败，提示补映射或声明。
 */
class ProtocolErrorCoverageTest {
    private fun protocol(code: String): CoreFailure = CoreFailure.Protocol(
        code = code,
        httpStatus = 400,
        serverMessage = "server raw text",
        retryable = false,
    )

    private fun authFallsBack(code: String): Boolean =
        protocol(code).authMessage().resolveForTest() ==
            uiText(R.string.auth_error_unknown_code, code).resolveForTest()

    private fun settingsFallsBack(code: String): Boolean =
        protocol(code).toSettingsMessage()?.resolveForTest() ==
            uiText(R.string.settings_error_unknown, code).resolveForTest()

    private fun conversationsFallBack(code: String): Boolean =
        protocol(code).userMessage().resolveForTest() == UiMessage.Raw("server raw text").resolveForTest()

    @Test
    fun everyProtocolCodeIsExplicitlyHandledOrDeclaredFallback() {
        val codes = allCoreErrorCodes()
        val unresolved = codes.filter { code ->
            authFallsBack(code) && settingsFallsBack(code) && conversationsFallBack(code)
        }.toSet()
        val declaredFallback = setOf(
            CoreErrorCodes.INVALID_CURSOR,
            CoreErrorCodes.INVALID_AGENT_NAME,
            CoreErrorCodes.INVALID_VISIBILITY,
            CoreErrorCodes.AGENT_NOT_FOUND,
            CoreErrorCodes.AGENT_LIMIT_REACHED,
            // 新增于用户资料/头像：由 profile/contacts 页面显式映射，其它三面走各自兜底。
            CoreErrorCodes.INVALID_AVATAR,
        )
        assertEquals(declaredFallback, unresolved, "未见任何 mapper 显式处理的 code 必须显式声明 fallback")
    }

    @Test
    fun everyProtocolCodeProducesANonEmptyMessageOnAllThreeSurfaces() {
        for (code in allCoreErrorCodes()) {
            val failure = protocol(code)
            assertTrue(failure.authMessage().resolveForTest().isNotBlank(), "auth $code")
            assertNotNull(failure.toSettingsMessage()?.resolveForTest()?.takeIf { it.isNotBlank() }, "settings $code")
            assertTrue(failure.userMessage().resolveForTest().isNotBlank(), "conversations $code")
        }
    }

    @Test
    fun sharedBaseCoversCommonProtocolCodesOnEverySurface() {
        for (code in listOf(
            CoreErrorCodes.INVALID_REQUEST,
            CoreErrorCodes.RATE_LIMITED,
            CoreErrorCodes.UNAVAILABLE,
            CoreErrorCodes.NOT_FOUND,
            CoreErrorCodes.INTERNAL,
        )) {
            assertNotNull(ProtocolErrorText.base(code), code)
            assertTrue(!authFallsBack(code), "auth $code")
            assertTrue(!conversationsFallBack(code), "conversations $code")
        }
    }

    private fun allCoreErrorCodes(): List<String> {
        val fields = CoreErrorCodes::class.java.declaredFields
        return fields.mapNotNull { field ->
            field.isAccessible = true
            if (field.type == String::class.java) field.get(null) as? String else null
        }.distinct().sorted()
    }
}
