package com.pod.app.feature.conversations

import com.pod.app.bridge.CoreErrorCodes
import com.pod.app.bridge.CoreFailure
import com.pod.app.bridge.LocalFailureKind
import com.pod.app.bridge.TransportKind
import com.pod.app.ui.text.UiMessage
import com.pod.app.ui.text.resolveForTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `CoreFailure` → `UiError`/`UiMessage` 的文案映射单测：确认用户文案来自
 * `strings_conversations.xml`（`resolveForTest()` 解析），且 `code`/`retryable` 保留。
 */
class UiErrorTest {

    @Test
    fun mapsCoreFailureBranchesToResourceCopy() {
        assertEquals(
            "内核尚未就绪，请稍后重试",
            CoreFailure.NotReady("not started").userMessage().resolveForTest(),
        )
        assertEquals("操作已取消", CoreFailure.Cancelled.userMessage().resolveForTest())
        assertEquals(
            "本机任务繁忙，请稍后重试",
            CoreFailure.Backpressure("queue full").userMessage().resolveForTest(),
        )
        assertEquals(
            "本地配置不可用，请检查服务器设置",
            CoreFailure.Local(LocalFailureKind.CONFIG, "bad url").userMessage().resolveForTest(),
        )
        assertEquals(
            "本地存储不可用，请清理空间后重试",
            CoreFailure.Local(LocalFailureKind.STORAGE, "disk full").userMessage().resolveForTest(),
        )
        assertEquals(
            "本机密钥不可用，请重新登录",
            CoreFailure.Local(LocalFailureKind.CRYPTO, "key missing").userMessage().resolveForTest(),
        )
        assertEquals(
            "客户端与服务端协议版本不一致，请升级应用后重试",
            CoreFailure.VersionMismatch(expected = 4, got = 3).userMessage().resolveForTest(),
        )
        assertEquals(
            "登录状态已失效，请重新登录",
            CoreFailure.AuthRequired("token_expired").userMessage().resolveForTest(),
        )
        // incidentId 作为格式化参数进入资源文案。
        assertEquals(
            "内部错误（inc-42），请稍后重试",
            CoreFailure.Internal("inc-42").userMessage().resolveForTest(),
        )
        // 本地文案必须是资源（Res），不能用 Raw 承载硬编码中文。
        assertTrue(CoreFailure.NotReady("x").userMessage() is UiMessage.Res)
    }

    @Test
    fun mapsProtocolCodesAndFallsBackToServerMessageOrLocalDefault() {
        assertEquals(
            "不能发送空消息",
            protocol(CoreErrorCodes.EMPTY_MESSAGE).userMessage().resolveForTest(),
        )
        assertEquals("消息内容过长", protocol(CoreErrorCodes.TEXT_TOO_LONG).userMessage().resolveForTest())
        assertEquals(
            "消息标识无效，请重新发送",
            protocol(CoreErrorCodes.INVALID_CLIENT_MSG_ID).userMessage().resolveForTest(),
        )
        assertEquals("分页参数无效", protocol(CoreErrorCodes.INVALID_LIMIT).userMessage().resolveForTest())
        assertEquals(
            "会话不存在或已被删除",
            protocol(CoreErrorCodes.CONVERSATION_NOT_FOUND).userMessage().resolveForTest(),
        )
        assertEquals("内容不存在或已被删除", protocol(CoreErrorCodes.NOT_FOUND).userMessage().resolveForTest())
        assertEquals("操作太频繁，请稍后再试", protocol(CoreErrorCodes.RATE_LIMITED).userMessage().resolveForTest())
        assertEquals("服务暂不可用，请稍后重试", protocol(CoreErrorCodes.UNAVAILABLE).userMessage().resolveForTest())
        assertEquals("服务端内部错误，请稍后重试", protocol(CoreErrorCodes.INTERNAL).userMessage().resolveForTest())

        // 未知码：服务端文案非空时原样透传（Raw）。
        val passthrough = protocol("some_unknown_code", serverMessage = "服务端原文")
        assertEquals(UiMessage.Raw("服务端原文"), passthrough.userMessage())
        assertEquals("服务端原文", passthrough.userMessage().resolveForTest())

        // 未知码且服务端文案为空/空白：退回本地资源文案（带错误码参数）。
        assertEquals(
            "请求失败（some_unknown_code），请稍后重试",
            protocol("some_unknown_code", serverMessage = "").userMessage().resolveForTest(),
        )
        assertEquals(
            "请求失败（some_unknown_code），请稍后重试",
            protocol("some_unknown_code", serverMessage = "   ").userMessage().resolveForTest(),
        )
    }

    @Test
    fun mapsGroupProtocolCodesToLocalGroupCopy() {
        val expectations = mapOf(
            CoreErrorCodes.INVALID_GROUP_NAME to "群聊名称需为 1–40 个字符，且不能包含控制字符",
            CoreErrorCodes.INVALID_MEMBER to "成员无效或无法加入该群聊",
            CoreErrorCodes.NOT_GROUP_OWNER to "只有群主可以执行此操作",
            CoreErrorCodes.CANNOT_REMOVE_OWNER to "不能移除群主",
            CoreErrorCodes.AGENT_INVITE_DISABLED to "已关闭 agent 邀请",
            CoreErrorCodes.GROUP_NOT_FOUND to "群聊不存在或已被解散",
            CoreErrorCodes.ALREADY_MEMBER to "该 agent 已在群聊中",
            CoreErrorCodes.MEMBER_LIMIT_EXCEEDED to "群成员数量已达上限",
            CoreErrorCodes.FORBIDDEN_ROLE to "当前身份无权管理群聊",
        )
        for ((code, expected) in expectations) {
            assertEquals(expected, protocol(code).userMessage().resolveForTest(), code)
        }
    }

    @Test
    fun mapsTransportKindsToResourceCopy() {
        assertEquals(
            "网络连接失败，请检查网络后重试",
            transport(TransportKind.CONNECT).userMessage().resolveForTest(),
        )
        assertEquals("网络超时，请稍后重试", transport(TransportKind.TIMEOUT).userMessage().resolveForTest())
        assertEquals("服务端响应异常，请稍后重试", transport(TransportKind.HTTP).userMessage().resolveForTest())
        assertEquals(
            "实时连接已断开，正在尝试重连",
            transport(TransportKind.SSE).userMessage().resolveForTest(),
        )
        assertEquals(
            "服务端数据格式异常，请稍后重试",
            transport(TransportKind.DECODE).userMessage().resolveForTest(),
        )
        assertEquals("网络请求已取消", transport(TransportKind.CANCELLED).userMessage().resolveForTest())
    }

    @Test
    fun toUiErrorKeepsCodeAndRetryable() {
        val failure = CoreFailure.Protocol(
            code = CoreErrorCodes.RATE_LIMITED,
            httpStatus = 429,
            serverMessage = "",
            retryable = true,
        )
        val error = failure.toUiError()
        assertEquals("rate_limited", error.code)
        assertTrue(error.retryable)
        assertEquals("操作太频繁，请稍后再试", error.message.resolveForTest())

        val notReady = CoreFailure.NotReady("not started").toUiError()
        assertEquals("not_ready", notReady.code)
        assertTrue(notReady.retryable)
        assertEquals("内核尚未就绪，请稍后重试", notReady.message.resolveForTest())
    }

    private fun protocol(code: String, serverMessage: String = ""): CoreFailure.Protocol =
        CoreFailure.Protocol(
            code = code,
            httpStatus = 400,
            serverMessage = serverMessage,
            retryable = false,
        )

    private fun transport(kind: TransportKind): CoreFailure.Transport =
        CoreFailure.Transport(kind = kind, detail = "fake detail", retryable = true)
}
