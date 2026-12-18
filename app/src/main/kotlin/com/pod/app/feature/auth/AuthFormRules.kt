package com.pod.app.feature.auth

import com.pod.app.R
import com.pod.app.bridge.normalizeServerUrl
import com.pod.app.ui.text.UiMessage
import com.pod.app.ui.text.uiText
import java.util.Locale

/**
 * 登录前表单的本地字段规则（单一来源，F04）。
 *
 * 与服务端 / core 同口径：
 * - accountId：13 位 Crockford base32（`[0-9abcdefghjkmnpqrstvwxyz]`），输入先 trim + 小写；
 * - 新密码（注册 / 找回）：8–128 个 Unicode 码点，禁 NUL、禁首尾空白（服务端 `ValidatePassword`）；
 * - 登录密码只要求非空（服务端密码登录不套用新密码格式规则，错密码统一 `invalid_credentials`）；
 * - 昵称（已 trim）：上限 32 个 Unicode 码点；空串不上送，由服务端回退默认昵称；
 * - server URL：对齐 core `normalize_base_url`（http/https、需有主机名、无空白 / query / fragment）。
 *
 * 本地校验只为即时反馈；服务端仍会二次校验，错误文案由 `AuthErrorText` 统一映射。
 */
internal object AuthFormRules {
    const val MIN_PASSWORD_LENGTH: Int = 8
    const val MAX_PASSWORD_LENGTH: Int = 128
    const val MAX_NICKNAME_CHARS: Int = 32
    const val RECOVERY_SEED_LENGTH: Int = 26

    private val ACCOUNT_ID_PATTERN = Regex("^[0-9abcdefghjkmnpqrstvwxyz]{13}$")
    private val SERVER_URL_PREFIXES = listOf("http://", "https://")
    private const val RECOVERY_SEED_ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"

    /** 与服务端 `NormalizeAccountID` 一致：trim + 小写。 */
    fun normalizeAccountId(raw: String): String = raw.trim().lowercase(Locale.ROOT)

    /** 恢复种子输入归一（忽略空白 / 连字符，转大写）。 */
    fun normalizeRecoverySeed(raw: String): String =
        raw.filterNot { it.isWhitespace() || it == '-' }.uppercase(Locale.ROOT)

    /** 登录 / 重新发起入网：按表单顺序返回第一条错误；`null` 表示通过。 */
    fun validateLogin(serverUrl: String, accountId: String, password: String): UiMessage? =
        listOfNotNull(
            serverUrlError(serverUrl),
            accountIdError(accountId),
            loginPasswordError(password),
        ).firstOrNull()

    /** 注册：按表单顺序返回第一条错误（邀请码无本地格式规则，由服务端判定）。 */
    fun validateRegister(serverUrl: String, password: String, nickname: String): UiMessage? =
        listOfNotNull(
            serverUrlError(serverUrl),
            newPasswordError(password),
            nicknameError(nickname),
        ).firstOrNull()

    /** 找回：按表单顺序返回第一条错误；[normalizedSeed] 为 [normalizeRecoverySeed] 的结果。 */
    fun validateRecover(serverUrl: String, normalizedSeed: String, newPassword: String): UiMessage? =
        listOfNotNull(
            serverUrlError(serverUrl),
            recoverySeedError(normalizedSeed),
            newPasswordError(newPassword),
        ).firstOrNull()

    /**
     * 与 core `normalize_base_url` 同口径的 server base URL 谓词（auth 与设置共用）。
     *
     * 只接受 http/https；scheme 后必须有主机名（不能为空或以 `/` 开头）；
     * 不得含空白、query 或 fragment。归一化见 [normalizeServerUrl]。
     */
    fun isValidServerUrl(raw: String): Boolean {
        val url = normalizeServerUrl(raw)
        val rest = SERVER_URL_PREFIXES
            .firstOrNull { url.startsWith(it) }
            ?.let { url.removePrefix(it) }
            ?: return false
        return rest.isNotEmpty() &&
            !rest.startsWith('/') &&
            url.none { it.isWhitespace() } &&
            '?' !in rest &&
            '#' !in rest
    }

    private fun serverUrlError(serverUrl: String): UiMessage? = when {
        serverUrl.isEmpty() -> uiText(R.string.auth_error_server_url_required)
        !isValidServerUrl(serverUrl) -> uiText(R.string.auth_error_server_url_invalid)
        else -> null
    }

    private fun accountIdError(accountId: String): UiMessage? = when {
        accountId.isEmpty() -> uiText(R.string.auth_error_account_id_required)
        !ACCOUNT_ID_PATTERN.matches(accountId) -> uiText(R.string.auth_error_account_id_format)
        else -> null
    }

    private fun loginPasswordError(password: String): UiMessage? =
        if (password.isEmpty()) uiText(R.string.auth_error_password_required) else null

    private fun newPasswordError(password: String): UiMessage? {
        val length = password.codePointCount(0, password.length)
        return when {
            password.isEmpty() -> uiText(R.string.auth_error_password_required)
            length < MIN_PASSWORD_LENGTH ->
                uiText(R.string.auth_error_password_too_short, MIN_PASSWORD_LENGTH)

            length > MAX_PASSWORD_LENGTH ->
                uiText(R.string.auth_error_password_too_long, MAX_PASSWORD_LENGTH)

            '\u0000' in password || password.trim() != password ->
                uiText(R.string.auth_error_password_invalid_chars)

            else -> null
        }
    }

    private fun nicknameError(trimmedNickname: String): UiMessage? =
        if (trimmedNickname.codePointCount(0, trimmedNickname.length) > MAX_NICKNAME_CHARS) {
            uiText(R.string.auth_error_nickname_too_long, MAX_NICKNAME_CHARS)
        } else {
            null
        }

    private fun recoverySeedError(seed: String): UiMessage? =
        if (seed.length == RECOVERY_SEED_LENGTH && seed.all { it in RECOVERY_SEED_ALPHABET }) {
            null
        } else {
            uiText(R.string.auth_error_recovery_seed_shape, RECOVERY_SEED_LENGTH)
        }
}
