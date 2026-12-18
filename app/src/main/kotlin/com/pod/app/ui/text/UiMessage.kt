package com.pod.app.ui.text

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource

/**
 * 可渲染的 UI 文本：**资源 id + 格式化参数**，由 Compose 在渲染时解析。
 *
 * 为什么不用 `String`：
 * - ViewModel / UiState 是纯 JVM 代码（单测不依赖 Android Resources），不能直接 `getString`；
 * - 文案必须留在 `res/values/strings*.xml`，否则换语言/统一审计时又会散落；
 * - 动态文案（错误码、设备名、数量）通过位置参数 `%1$s` / `%1$d` 传入，参数本身也可以是
 *   [UiMessage]（嵌套文案在渲染时递归解析）。
 *
 * 约定：
 * - 本地文案一律用 [UiMessage.Res]（推荐 [uiText] 工厂）；
 * - [UiMessage.Raw] 只用于服务端/外部透传的原文兜底，不要用来放本地硬编码文案；
 * - Compose 侧用 [asString] 解析；JVM 单测用 `resolveForTest()`（见 test 源集）。
 */
sealed interface UiMessage {
    /** `strings.xml` 中的一条文案 + 格式化参数。 */
    data class Res(
        @StringRes val id: Int,
        val args: List<Any> = emptyList(),
    ) : UiMessage

    /** 外部透传原文（服务端错误兜底等）；本地 UI 文案禁止使用。 */
    data class Raw(val text: String) : UiMessage
}

/** 构造资源文案；参数按资源里的 `%1$s` / `%2$d` … 顺序传入。 */
fun uiText(@StringRes id: Int, vararg args: Any): UiMessage.Res =
    UiMessage.Res(id = id, args = args.toList())

/**
 * 在 Compose 中解析为最终字符串。
 *
 * 嵌套 [UiMessage] 参数会先解析为 `String`，再参与外层 `stringResource` 格式化。
 */
@Composable
fun UiMessage.asString(): String = when (this) {
    is UiMessage.Raw -> text
    is UiMessage.Res -> {
        val resolved = ArrayList<Any>(args.size)
        for (arg in args) {
            resolved.add(if (arg is UiMessage) arg.asString() else arg)
        }
        stringResource(id, *resolved.toTypedArray())
    }
}
