package com.pod.app.bridge

/**
 * 真实客户端的最小诊断日志出口（仅 bridge/platform 用；不进入 UI，不写文件）。
 *
 * 生产由 `platform/AppContainerFactory` 接到 `android.util.Log`；JVM 单测默认静默，可按需替换
 * [writer] 做断言。**禁止**把 token / 恢复种子 / 密码 / 设备密钥记录 / 消息正文传进来。
 */
object BridgeLog {
    /** 日志格式：`"<scope>: <message>"`。只允许放类名、稳定标签、非敏感 ID。 */
    @Volatile
    var writer: ((String) -> Unit)? = null

    fun warn(scope: String, message: String) {
        val sink = writer ?: return
        runCatching { sink("$scope: $message") }
    }
}
