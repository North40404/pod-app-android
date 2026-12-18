package com.pod.app.perf

import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import com.pod.app.BuildConfig
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * 真机延迟探针（**仅 debug 构建输出 Logcat**，release 构建里 begin/end 均为空操作）。
 *
 * 目的：把「点击 → 新页面/新内容真正画到屏幕上」的耗时和 gfxinfo 的帧数分开记录。
 * - [begin] 在用户点击回调里记录起点；
 * - [rememberFirstDrawPerfModifier] 在目标内容第一次参与绘制时记录终点；
 * - 结果以 `PodPerf` tag 输出，例如：
 *   `I/PodPerf: tab -> first draw 82.4 ms [contacts]`
 *
 * 说明：起点是 Compose `onClick`（手指抬起后），不是 ACTION_DOWN；终点是首帧绘制录制时刻，
 * GPU 真正上屏还会晚半帧到一帧。它衡量的是「点击响应后应用多久开始画新内容」，
 * 不含系统输入延迟，也不含 100ms 过渡动画（本版已关闭）。
 */
object PerfTrace {
    const val TAG = "PodPerf"
    const val OP_TAB = "tab"
    const val OP_CHAT = "chat"

    private val pendingNs = ConcurrentHashMap<String, Long>()

    /**
     * debug 构建下的落盘文件：真机 ROM 可能整体抑制 Java 日志（实测 vivo 只放行部分 E 日志，
     * 且 `log.tag` 会被系统反复重置为 E），落盘比 logcat 更可靠；release 构建为 null。
     */
    @Volatile
    private var logFile: File? = null

    fun init(file: File) {
        if (!BuildConfig.DEBUG) return
        logFile = file
        runCatching { file.delete() }
    }

    fun begin(operation: String) {
        if (!BuildConfig.DEBUG) return
        pendingNs[operation] = System.nanoTime()
    }

    fun end(operation: String, detail: String? = null) {
        if (!BuildConfig.DEBUG) return
        val start = pendingNs.remove(operation) ?: return
        val costMs = (System.nanoTime() - start) / 1_000_000.0
        val suffix = if (detail.isNullOrBlank()) "" else " [$detail]"
        val line = "$operation -> first draw ${String.format(Locale.US, "%.1f", costMs)} ms$suffix"
        // 用 ERROR 级别而不是 INFO：部分国产 ROM（实测 vivo V2131A）默认 `log.tag=E`，
        // 会丢弃 Log.i；探针只在 debug 构建输出，用 E 不影响 release，也便于在真机 logcat 读取。
        Log.e(TAG, line)
        appendToFile(line)
    }

    private fun appendToFile(line: String) {
        val file = logFile ?: return
        try {
            synchronized(this) {
                file.appendText("$line\n", Charsets.UTF_8)
            }
        } catch (_: IOException) {
            // 性能探针不能影响业务：写失败就算了。
        }
    }
}

/**
 * 在 [key] 对应的一轮内容里，第一次绘制时结束一次 [PerfTrace.end]。
 *
 * key 变化（例如切换 Tab、重新打开会话）会重置标记；同一轮里的后续重组/重绘不重复计时。
 */
@Composable
fun rememberFirstDrawPerfModifier(
    operation: String,
    key: Any?,
    detail: String? = null,
): Modifier {
    val fired = remember(key) { booleanArrayOf(false) }
    return remember(operation, key, detail) {
        Modifier.drawWithContent {
            if (!fired[0]) {
                fired[0] = true
                PerfTrace.end(operation, detail)
            }
            drawContent()
        }
    }
}
