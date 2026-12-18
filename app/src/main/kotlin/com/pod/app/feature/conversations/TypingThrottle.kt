package com.pod.app.feature.conversations

/**
 * 输入状态上报节流（`setTyping`）。
 *
 * 契约：UI 自行节流（`PodCoreClient.setTyping` KDoc、`bridge-usage.md` §4.10）。规则：
 * - 输入非空：窗口（默认 2s）内最多上报一次 `typing=true`；
 * - 输入被清空 / 发送 / 空闲超时：若之前上报过 `true`，补一条 `typing=false`；
 * - 时钟由构造参数注入，单测可精确控制。
 */
class TypingThrottle(
    private val windowMs: Long = DEFAULT_WINDOW_MS,
    private val now: () -> Long = { System.currentTimeMillis() },
) {

    private var lastReportedAtMs: Long? = null
    private var active = false

    /**
     * 输入变化。
     *
     * @return 需要上报的 typing 值；`null` 表示窗口内节流、无需上报。
     */
    fun onInput(hasText: Boolean): Boolean? {
        val nowMs = now()
        if (!hasText) return stopIfActive(nowMs)
        if (active) {
            val last = lastReportedAtMs
            if (last != null && nowMs - last < windowMs) return null
        }
        active = true
        lastReportedAtMs = nowMs
        return true
    }

    /** 空闲超时 / 发送完成 / 离开会话：返回是否还需要补一条 `typing=false`。 */
    fun onIdle(): Boolean = stopIfActive(now()) != null

    private fun stopIfActive(nowMs: Long): Boolean? {
        if (!active) return null
        active = false
        lastReportedAtMs = nowMs
        return false
    }

    companion object {
        /** 节流窗口：2s（`docs/pod-app-android/02-UI与页面.md` 建议值）。 */
        const val DEFAULT_WINDOW_MS: Long = 2_000L
    }
}
