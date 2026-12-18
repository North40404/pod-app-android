package com.pod.app.feature.auth

import com.pod.app.R
import com.pod.app.bridge.CoreErrorCodes
import com.pod.app.bridge.CoreFailure
import com.pod.app.bridge.LocalFailureKind
import com.pod.app.bridge.TransportKind
import com.pod.app.ui.text.ProtocolErrorText
import com.pod.app.ui.text.UiMessage
import com.pod.app.ui.text.uiText

/**
 * [CoreFailure] → 用户可见文案（[UiMessage]，资源在 `strings_auth.xml`）。
 *
 * 硬规则（`docs/pod-app-android/02-UI与页面.md` §6、bridge KDoc）：
 * - core/Fake 只给机读字段，**文案由 Kotlin 维护**；
 * - 不展示 `CoreException.message` / `CoreFailure.debugDetail`（原始服务端文案只进日志/诊断）；
 * - 未知 code 给兜底文案并带上 code，方便用户报障；
 * - `when` 穷尽 `CoreFailure` 的全部子类型（新增子类型会编译失败提醒补文案）。
 *
 * M2 对齐（`tmp/pod-app-android/m2/client-contract.md` §5.9 / `ffi-contract.md` §4.3.2）：
 * - `Protocol` 补齐 `too_many_attempts` / `challenge_expired` / `registration_closed` /
 *   `invalid_invite_code` / `device_limit_reached` 等新码（`bridge/CoreErrorCodes` 已补齐常量）；
 * - `AuthRequired.reason` 按稳定标签细分（`token_rejected` / `device_revoked` /
 *   `account_terminated` / `version_mismatch` / `login_required` / `closed:<reason>` / 未知）；
 * - `Local(CONFIG)` / `Local(CRYPTO)` 文案改为可操作的引导（含清空本机数据）。
 */
internal fun CoreFailure.authMessage(): UiMessage = when (this) {
    is CoreFailure.Protocol -> protocolMessage()
    is CoreFailure.Transport -> transportMessage()
    is CoreFailure.Local -> localMessage()
    is CoreFailure.NotReady -> uiText(R.string.auth_error_not_ready)
    is CoreFailure.AuthRequired -> authRequiredMessage(reason)
    is CoreFailure.Backpressure -> uiText(R.string.auth_error_backpressure)
    is CoreFailure.VersionMismatch -> uiText(R.string.auth_error_version_mismatch)
    is CoreFailure.Internal -> uiText(R.string.auth_error_internal, incidentId)
    CoreFailure.Cancelled -> uiText(R.string.auth_error_cancelled)
}

/** 服务端错误信封：优先按稳定 `code` 映射。 */
private fun CoreFailure.Protocol.protocolMessage(): UiMessage = when (code) {
    CoreErrorCodes.INVALID_CREDENTIALS -> uiText(R.string.auth_error_invalid_credentials)
    CoreErrorCodes.INVALID_PASSWORD ->
        uiText(R.string.auth_error_invalid_password, AuthController.MIN_PASSWORD_LENGTH)
    CoreErrorCodes.INVALID_ACCOUNT_ID -> uiText(R.string.auth_error_invalid_account_id)
    CoreErrorCodes.INVALID_NICKNAME ->
        uiText(R.string.auth_error_invalid_nickname, AuthController.MAX_NICKNAME_CHARS)
    CoreErrorCodes.INVALID_PROOF -> uiText(R.string.auth_error_invalid_proof)
    CoreErrorCodes.INVALID_DEVICE_NAME ->
        uiText(R.string.auth_error_invalid_device_name, AuthController.MAX_DEVICE_NAME_CHARS)
    CoreErrorCodes.DEVICE_REQUEST_NOT_FOUND -> uiText(R.string.auth_error_device_request_not_found)
    CoreErrorCodes.DEVICE_REQUEST_ALREADY_RESOLVED ->
        uiText(R.string.auth_error_device_request_resolved)
    CoreErrorCodes.REQUEST_NOT_PENDING -> uiText(R.string.auth_error_request_not_pending)
    CoreErrorCodes.DEVICE_REVOKED -> uiText(R.string.auth_error_device_revoked)
    CoreErrorCodes.FORBIDDEN_DEVICE -> uiText(R.string.auth_error_forbidden_device)
    CoreErrorCodes.ACCOUNT_BANNED -> uiText(R.string.auth_error_account_banned)
    // ---- M2 新增（FFI 契约 §4.3.2）----
    CoreErrorCodes.TOO_MANY_ATTEMPTS -> uiText(R.string.auth_error_too_many_attempts)
    CoreErrorCodes.CHALLENGE_EXPIRED -> uiText(R.string.auth_error_challenge_expired)
    CoreErrorCodes.INVALID_ROLES -> uiText(R.string.auth_error_invalid_roles)
    CoreErrorCodes.INVALID_PUBKEY -> uiText(R.string.auth_error_invalid_pubkey)
    CoreErrorCodes.INVALID_SIGNATURE -> uiText(R.string.auth_error_invalid_signature)
    CoreErrorCodes.REGISTRATION_CLOSED -> uiText(R.string.auth_error_registration_closed)
    CoreErrorCodes.INVALID_INVITE_CODE -> uiText(R.string.auth_error_invalid_invite_code)
    CoreErrorCodes.DEVICE_LIMIT_REACHED -> uiText(R.string.auth_error_device_limit_reached)
    CoreErrorCodes.DEVICE_ALREADY_REGISTERED ->
        uiText(R.string.auth_error_device_already_registered)
    CoreErrorCodes.DEVICE_REQUEST_EXISTS -> uiText(R.string.auth_error_device_request_exists)
    CoreErrorCodes.FORBIDDEN_ROLE -> uiText(R.string.auth_error_forbidden_role)
    CoreErrorCodes.INVALID_TOKEN -> uiText(R.string.auth_error_invalid_token)
    else -> ProtocolErrorText.base(code) ?: ProtocolErrorText.unknown(code, R.string.auth_error_unknown_code)
}

/**
 * `AuthRequired.reason` 的稳定标签（`ffi-contract.md` §4.3.1：`error.rs::auth_reason_tag`；
 * `bridge` 目前没有对应的 reason 常量，先放在 auth 包内，Real 侧原样透传这些字符串）：
 * `token_rejected` / `device_revoked` / `account_terminated` / `version_mismatch` /
 * `login_required` / `closed:<closed.reason>` / 其它 raw。
 */
internal object AuthRequiredReasons {
    const val TOKEN_REJECTED = "token_rejected"
    const val LOGIN_REQUIRED = "login_required"
    const val DEVICE_REVOKED = "device_revoked"
    const val ACCOUNT_TERMINATED = "account_terminated"
    const val VERSION_MISMATCH = "version_mismatch"
    const val CLOSED_PREFIX = "closed:"

    // closed:<reason>（SSE 终态断开）
    const val CLOSED_BANNED = "banned"
    const val CLOSED_ACCOUNT_BANNED = "account_banned"
    const val CLOSED_ACCOUNT_DELETED = "account_deleted"
    const val CLOSED_TOKEN_REVOKED = "token_revoked"
    const val CLOSED_PASSWORD_CHANGED = "password_changed"
    const val CLOSED_ACCOUNT_RECOVERED = "account_recovered"
    const val CLOSED_LOGOUT = "logout"
    const val CLOSED_TOKEN_ROTATED = "token_rotated"
}

/**
 * 需要重新认证的原因细分：未知/前向兼容一律回落到通用「登录状态已失效，请重新登录。」。
 *
 * 真实路径的 `reason` 由 Kotlin 客户端原样透传（`UniffiPodCoreClient`），这里只做文案分支。
 */
private fun authRequiredMessage(reason: String): UiMessage {
    val tag = reason.trim()
    return when (tag) {
        AuthRequiredReasons.TOKEN_REJECTED -> uiText(R.string.auth_error_auth_required)
        AuthRequiredReasons.LOGIN_REQUIRED -> uiText(R.string.auth_error_auth_required_login_required)
        AuthRequiredReasons.DEVICE_REVOKED ->
            uiText(R.string.auth_error_auth_required_device_revoked)

        AuthRequiredReasons.ACCOUNT_TERMINATED ->
            uiText(R.string.auth_error_auth_required_account_terminated)

        AuthRequiredReasons.VERSION_MISMATCH ->
            uiText(R.string.auth_error_auth_required_version_mismatch)

        else -> if (tag.startsWith(AuthRequiredReasons.CLOSED_PREFIX)) {
            closedAuthRequiredMessage(tag.removePrefix(AuthRequiredReasons.CLOSED_PREFIX))
        } else {
            // 其它 raw（前向兼容）：通用「登录状态已失效，请重新登录」。
            uiText(R.string.auth_error_auth_required)
        }
    }
}

/** `closed:<reason>`：按服务端终态原因细分；未知 reason 仍回落通用文案。 */
private fun closedAuthRequiredMessage(reason: String): UiMessage = when (reason) {
    AuthRequiredReasons.DEVICE_REVOKED ->
        uiText(R.string.auth_error_auth_required_device_revoked)

    AuthRequiredReasons.CLOSED_BANNED,
    AuthRequiredReasons.CLOSED_ACCOUNT_BANNED,
    AuthRequiredReasons.CLOSED_ACCOUNT_DELETED,
    AuthRequiredReasons.ACCOUNT_TERMINATED,
    -> uiText(R.string.auth_error_auth_required_account_terminated)

    AuthRequiredReasons.CLOSED_PASSWORD_CHANGED ->
        uiText(R.string.auth_error_auth_required_password_changed)

    AuthRequiredReasons.CLOSED_ACCOUNT_RECOVERED ->
        uiText(R.string.auth_error_auth_required_account_recovered)

    AuthRequiredReasons.CLOSED_TOKEN_ROTATED ->
        uiText(R.string.auth_error_auth_required_token_rotated)

    // token_revoked / logout / 未知 closed 原因：允许重新登录即可恢复，用通用文案。
    else -> uiText(R.string.auth_error_auth_required)
}

/** 传输层：按 kind 给可操作的网络提示。 */
private fun CoreFailure.Transport.transportMessage(): UiMessage = when (kind) {
    TransportKind.CONNECT -> uiText(R.string.auth_error_transport_connect)
    TransportKind.TIMEOUT -> uiText(R.string.auth_error_transport_timeout)
    TransportKind.HTTP -> uiText(R.string.auth_error_transport_http)
    TransportKind.SSE -> uiText(R.string.auth_error_transport_sse)
    TransportKind.DECODE -> uiText(R.string.auth_error_transport_decode)
    TransportKind.CANCELLED -> uiText(R.string.auth_error_transport_cancelled)
}

/** 本地错误：配置/存储/密钥域（`Local(CONFIG)` 常见于 Real 的非法服务器地址）。 */
private fun CoreFailure.Local.localMessage(): UiMessage = when (kind) {
    LocalFailureKind.CONFIG -> uiText(R.string.auth_error_local_config)
    LocalFailureKind.STORAGE -> uiText(R.string.auth_error_local_storage)
    LocalFailureKind.CRYPTO -> uiText(R.string.auth_error_local_crypto)
}
