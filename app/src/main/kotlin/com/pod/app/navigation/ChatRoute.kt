package com.pod.app.navigation

import java.io.ByteArrayOutputStream

/**
 * 聊天详情路由：`chat/{conversationId}`（全屏压栈页，不显示底部栏）。
 *
 * 约定：
 * - 会话 id 作为**路径段**进入 Navigation，必须先转义：id 里一旦出现 `/`、空格、`?`、`#`
 *   或中文，不转义会让 NavDeepLink 匹配失败或把参数截断；
 * - 转义/还原都用纯 Kotlin 实现（不依赖 `android.net.Uri`），JVM 单测可以直接覆盖，
 *   也避免不同 Navigation 版本对参数“是否已自动解码”的差异；
 * - 会话 id 由 pod-core 生成，实际字符集是安全字符（字母/数字/`-`/`_`）；这里仍按通用
 *   规则处理，多做的转义没有副作用。**id 中不要出现 `%`**，否则在“Navigation 已解码 +
 *   本函数再解码”的组合下无法保证可逆（真实 id 不含 `%`）。
 */
object ChatRoute {

    /** 路由参数名（同时用于 [PATTERN] 与 `NavBackStackEntry.arguments` 取值）。 */
    const val ARGUMENT: String = "conversationId"

    /** `NavHost` 注册用路由模板。 */
    const val PATTERN: String = "chat/{$ARGUMENT}"

    private const val HEX = "0123456789ABCDEF"

    /** 由会话 id 生成可 `navigate()` 的路由串；空 id 由调用方拦截，不要导航到 `chat/`。 */
    fun of(conversationId: String): String = "chat/${encode(conversationId)}"

    /**
     * 还原 `NavBackStackEntry.arguments?.getString(ARGUMENT)` 的原始参数。
     *
     * 缺失/空白返回 `null`：调用方应显示可返回的错误页，而不是把空 id 传给 core
     * （core 会以 `conversation_not_found` / 协议错误失败）。
     */
    fun conversationIdFrom(rawArgument: String?): String? =
        rawArgument?.let(::decode)?.takeIf { it.isNotBlank() }

    /**
     * 把任意字符串编码成单一路径段。
     *
     * 只保留 RFC 3986 unreserved 字符（`A-Z a-z 0-9 - _ . ~`），其余按 UTF-8 字节
     * `%HH` 转义；因此 `/`、空格、中文、emoji 都会变成安全字符。
     */
    internal fun encode(value: String): String = buildString(value.length) {
        for (byte in value.toByteArray(Charsets.UTF_8)) {
            val code = byte.toInt() and 0xFF
            if (isUnreserved(code)) {
                append(code.toChar())
            } else {
                append('%')
                append(HEX[code ushr 4])
                append(HEX[code and 0x0F])
            }
        }
    }

    /**
     * [encode] 的逆操作；对不含 `%` 的输入原样返回（幂等，Navigation 预先解码时也安全）。
     *
     * 非法 `%` 序列不抛异常，原样返回：路由参数异常不应让 App 在组装导航时崩溃。
     */
    internal fun decode(value: String): String {
        if ('%' !in value) return value
        val buffer = ByteArrayOutputStream(value.length)
        var index = 0
        while (index < value.length) {
            val char = value[index]
            if (char == '%') {
                if (index + 2 >= value.length) return value
                val high = hexValue(value[index + 1])
                val low = hexValue(value[index + 2])
                if (high < 0 || low < 0) return value
                buffer.write((high shl 4) or low)
                index += 3
            } else {
                // 已经是明文（可能被 Navigation 解码过）：按 UTF-8 重新写入，保证与纯 ASCII 行为一致。
                buffer.write(char.toString().toByteArray(Charsets.UTF_8))
                index += 1
            }
        }
        return String(buffer.toByteArray(), Charsets.UTF_8)
    }

    private fun isUnreserved(code: Int): Boolean =
        code in 'A'.code..'Z'.code ||
            code in 'a'.code..'z'.code ||
            code in '0'.code..'9'.code ||
            code == '-'.code ||
            code == '_'.code ||
            code == '.'.code ||
            code == '~'.code

    private fun hexValue(char: Char): Int = when (char) {
        in '0'..'9' -> char - '0'
        in 'a'..'f' -> char - 'a' + 10
        in 'A'..'F' -> char - 'A' + 10
        else -> -1
    }
}
