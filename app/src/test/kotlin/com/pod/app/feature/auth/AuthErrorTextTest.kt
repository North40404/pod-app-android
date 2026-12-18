package com.pod.app.feature.auth

import com.pod.app.bridge.CoreErrorCodes
import com.pod.app.bridge.CoreFailure
import com.pod.app.bridge.LocalFailureKind
import com.pod.app.bridge.TransportKind
import com.pod.app.ui.text.resolveForTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * `CoreFailure` → 资源化中文文案的映射测试（`strings_auth.xml`）。
 *
 * 用 `resolveForTest()` 解析 `UiMessage.Res`，验证按 `code` / `reason` / `kind` 的分支、
 * 位置参数与兜底文案都真实可解析；M2 新增错误码与 `AuthRequired.reason` 细分见
 * `tmp/pod-app-android/m2/client-contract.md` §5.9 / `ffi-contract.md` §4.3.2。
 */
class AuthErrorTextTest {

    @Test
    fun protocolCodesMapToResourcesWithDynamicLimits() {
        assertMessage("账号或密码不正确。", protocol(CoreErrorCodes.INVALID_CREDENTIALS))
        assertMessage(
            "密码不符合要求（至少 ${AuthController.MIN_PASSWORD_LENGTH} 位）。",
            protocol(CoreErrorCodes.INVALID_PASSWORD),
        )
        assertMessage("账号 ID 格式不正确。", protocol(CoreErrorCodes.INVALID_ACCOUNT_ID))
        assertMessage(
            "昵称格式不正确（1–${AuthController.MAX_NICKNAME_CHARS} 个字符）。",
            protocol(CoreErrorCodes.INVALID_NICKNAME),
        )
        assertMessage("恢复种子格式不正确，请核对后重试。", protocol(CoreErrorCodes.INVALID_PROOF))
        assertMessage(
            "设备名应为 1–${AuthController.MAX_DEVICE_NAME_CHARS} 个字符。",
            protocol(CoreErrorCodes.INVALID_DEVICE_NAME),
        )
        assertMessage("请求参数不合法，请检查输入后重试。", protocol(CoreErrorCodes.INVALID_REQUEST))
        assertMessage(
            "入网请求不存在或已过期，请重新发起。",
            protocol(CoreErrorCodes.DEVICE_REQUEST_NOT_FOUND),
        )
        assertMessage(
            "入网请求已结束（批准/拒绝/过期），请重新发起。",
            protocol(CoreErrorCodes.DEVICE_REQUEST_ALREADY_RESOLVED),
        )
        assertMessage(
            "老设备还没有批准，请稍候再试。",
            protocol(CoreErrorCodes.REQUEST_NOT_PENDING),
        )
        assertMessage(
            "本机设备已被吊销，请重新注册或用恢复种子找回。",
            protocol(CoreErrorCodes.DEVICE_REVOKED),
        )
        assertMessage(
            "服务端不允许当前设备执行该操作。",
            protocol(CoreErrorCodes.FORBIDDEN_DEVICE),
        )
        assertMessage("该账号已被封禁，请联系服务支持。", protocol(CoreErrorCodes.ACCOUNT_BANNED))
        assertMessage("操作过于频繁，请稍后再试。", protocol(CoreErrorCodes.RATE_LIMITED))
        assertMessage("服务暂时不可用，请稍后重试。", protocol(CoreErrorCodes.UNAVAILABLE))
        assertMessage("请求的内容不存在。", protocol(CoreErrorCodes.NOT_FOUND))
        assertMessage("服务端内部错误，请稍后重试。", protocol(CoreErrorCodes.INTERNAL))
    }

    /**
     * M2 新增的服务端错误码（FFI 契约 §4.3.2）。
     *
     * 这里刻意用**线上字符串字面量**（而不是 `CoreErrorCodes` 常量），确保映射键就是协议 wire 值
     * （常量值写错时测试会失败）；`CoreErrorCodes` 已补齐同名常量。
     */
    @Test
    fun m2ProtocolCodesMapToResources() {
        val expected = listOf(
            "too_many_attempts" to "尝试过于频繁，请稍后再试。",
            "challenge_expired" to "登录挑战已过期，请重试。",
            "invalid_roles" to "设备角色参数不合法，请重新入网或联系服务支持。",
            "invalid_pubkey" to "设备公钥不合法，请重新发起入网。",
            "invalid_signature" to "设备签名校验失败，请重试登录。",
            "registration_closed" to "当前服务器未开放注册，请改用找回账号或新设备入网。",
            "invalid_invite_code" to "邀请码不正确或已失效。",
            "device_limit_reached" to "该账号的设备数量已达上限，请先在老设备上移除不用的设备。",
            "device_already_registered" to "本机（或该设备公钥）已经注册过，请直接登录或重新发起入网。",
            "device_request_exists" to "已有一条等待中的入网请求，请等待老设备批准或重新发起。",
            "forbidden_role" to "当前角色无权执行该操作。",
            "invalid_token" to "登录凭证已失效，请重新登录。",
        )
        for ((code, text) in expected) {
            assertMessage(text, protocol(code))
        }
    }

    @Test
    fun unknownProtocolCodeFallsBackToResourceWithCode() {
        assertMessage(
            "操作失败，请稍后重试（错误码：brand_new_code）",
            protocol("brand_new_code"),
        )
    }

    @Test
    fun genericFailuresUseResourcesAndIncidentId() {
        assertMessage(
            "客户端还没准备好，或本机已绑定其他账号。请稍后重试；若本机已绑定其他账号，可先清空本机数据后重试。",
            CoreFailure.NotReady("booting"),
        )
        assertMessage(
            "操作太频繁，请稍后再试。",
            CoreFailure.Backpressure("queue full"),
        )
        assertMessage(
            "客户端与服务端协议版本不一致，请升级应用后重试。",
            CoreFailure.VersionMismatch(expected = 4, got = 3),
        )
        assertMessage(
            "内部错误（事件号 inc-42），请稍后重试。",
            CoreFailure.Internal("inc-42"),
        )
        assertMessage("操作已取消。", CoreFailure.Cancelled)
    }

    /**
     * `AuthRequired.reason` 细分（client-contract §1.7 / §5.9）：稳定标签原样透传，UI 按表分支；
     * 未知 reason 与 `closed:<未知>` 必须回落通用文案，不崩溃、不展示原始标签。
     */
    @Test
    fun authRequiredReasonsMapToDedicatedResources() {
        val generic = "登录状态已失效，请重新登录。"
        val expected = listOf(
            "token_rejected" to generic,
            "login_required" to "请先登录后再操作。",
            "device_revoked" to "本机设备已被吊销，请重新入网或注册。",
            "account_terminated" to "账号已被停用，请联系服务支持。",
            "version_mismatch" to "客户端版本不兼容，请升级应用后重试。",
            "closed:device_revoked" to "本机设备已被吊销，请重新入网或注册。",
            "closed:banned" to "账号已被停用，请联系服务支持。",
            "closed:account_deleted" to "账号已被停用，请联系服务支持。",
            "closed:password_changed" to "密码已修改，请重新登录。",
            "closed:account_recovered" to "账号已通过恢复种子找回，请重新登录。",
            "closed:token_rotated" to "登录凭证已更新，请重新登录。",
            "closed:token_revoked" to generic,
            "closed:logout" to generic,
            "closed:some_future_reason" to generic,
            "some_future_reason" to generic,
            "" to generic,
        )
        for ((reason, text) in expected) {
            assertMessage(text, CoreFailure.AuthRequired(reason))
        }
    }

    @Test
    fun transportAndLocalFailuresUseResources() {
        val transportExpected = listOf(
            TransportKind.CONNECT to "无法连接服务器，请检查网络和服务器地址。",
            TransportKind.TIMEOUT to "请求超时，请检查网络后重试。",
            TransportKind.HTTP to "服务端响应异常，请稍后重试。",
            TransportKind.SSE to "实时连接异常，请稍后重试。",
            TransportKind.DECODE to "服务端返回的数据无法解析，可能需要升级应用。",
            TransportKind.CANCELLED to "网络请求已取消。",
        )
        for ((kind, expected) in transportExpected) {
            assertMessage(
                expected,
                CoreFailure.Transport(kind = kind, detail = "fake transport", retryable = true),
            )
        }

        val localExpected = listOf(
            LocalFailureKind.CONFIG to "本地配置或服务器地址不合法，请检查后重试。",
            LocalFailureKind.STORAGE to "本地存储读写失败，请检查存储空间后重试。",
            LocalFailureKind.CRYPTO to
                "本机身份密钥不可用（可能被系统清除）。可先用恢复种子找回，或清空本机数据后重新注册/让老设备批准入网。",
        )
        for ((kind, expected) in localExpected) {
            assertMessage(
                expected,
                CoreFailure.Local(kind = kind, detail = "fake local"),
            )
        }
    }

    private fun assertMessage(expected: String, failure: CoreFailure) {
        assertEquals(expected, failure.authMessage().resolveForTest())
    }

    private fun protocol(code: String) = CoreFailure.Protocol(
        code = code,
        httpStatus = 400,
        serverMessage = "server message (never shown)",
        retryable = false,
    )
}
