package com.pod.app.ui.rich

import androidx.compose.foundation.ScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import com.hrm.codehigh.renderer.CodeDefaults
import com.hrm.latex.renderer.model.LatexConfig
import com.hrm.latex.renderer.model.LatexTheme
import com.hrm.markdown.renderer.Markdown
import com.hrm.markdown.renderer.MarkdownDefaults
import com.hrm.markdown.renderer.MarkdownInteractions

/**
 * Agent 消息的富内容渲染入口：Markdown + GFM 表格 + 代码高亮 + LaTeX 公式，纯 Compose（无 WebView）。
 *
 * 复用说明（见 docs/pod-app-android/04-富内容.md）：
 * - 只用于 **agent 消息**；用户/系统消息保持纯文本。
 * - 默认 `enableScroll = false`，给外层 `LazyColumn` 用：组件按完整内容高度布局，不再套一层
 *   垂直滚动容器，避免和外层列表抢纵向手势。
 * - [externalScrollState] 的类型是 `androidx.compose.foundation.ScrollState`（不是
 *   `LazyListState`），只用于脚注点击后恢复位置，不会新增滚动容器。因此：
 *   - 外层是 `Column + verticalScroll(rememberScrollState())` 时，把该 `ScrollState` 传进来即可；
 *   - 外层是 `LazyColumn` 时传不进来（类型不匹配），此时脚注跳转/返回定位在列表里不可用，
 *     但正文、表格、代码块、公式渲染不受影响。
 * - 主题：正文/表格显式用 [MarkdownDefaults.material3Colors()]（跟随最近一层 `MaterialTheme`）；
 *   代码块用 [CodeDefaults]（跟随 [darkTheme]）；公式用 [LatexTheme.material3()]（跟随 `MaterialTheme`）。
 *   调用方必须保证 `MaterialTheme` 的深/浅色与 [darkTheme] 一致，否则正文与代码块配色会分裂。
 * - 空文本不渲染；超过 [RichMarkdownLimits] 时降级纯文本。
 *
 * 该组件**不做**网络/DB/缓存：解析由库内部在后台线程完成；解析结果缓存、流式增量
 * （`isStreaming` / `MarkdownParserConfig.LlmStreaming`）和全局错误兜底由后续聊天 UI 按
 * `messageId + contentHash` 接入，不在本组件里提前绑定。
 *
 * 典型用法：
 * ```kotlin
 * LazyColumn {
 *     items(messages, key = { it.id }) { message ->
 *         if (message.isAgent) {
 *             RichMarkdown(
 *                 markdown = message.content,
 *                 darkTheme = isDark,
 *                 modifier = Modifier.fillMaxWidth(),
 *                 onLinkClick = { url -> /* 后续接导航；null 时走系统浏览器 */ },
 *             )
 *         } else {
 *             Text(message.content) // 用户/系统消息保持纯文本
 *         }
 *     }
 * }
 * ```
 *
 * TODO(chat-ui): 聊天页接入时补充 `isStreaming`/解析缓存（按 `messageId + contentHash`）
 * 与远端图片加载（Manifest 已声明 INTERNET 权限）；真机回归表格横向滚动、
 * 代码块复制、公式深浅色对比度与 200 条消息滚动。
 *
 * @param markdown 消息原文（消息列表里直接取字段，不要在这里拼字符串）。
 * @param darkTheme 当前是否深色主题；用于代码块配色（库的 `codeColors` 无法读取 `MaterialTheme`）。
 * @param modifier 外层布局修饰符。
 * @param onLinkClick 链接点击回调；默认 null，走库内平台 URI 打开（后续接导航时由调用方接管）。
 * @param externalScrollState 外层 `ScrollState`（Column + verticalScroll 场景）；仅在
 *   `enableScroll = false` 时用于脚注返回定位，`LazyColumn` 场景保持 null。
 * @param enableScroll 是否启用组件内部纵向滚动；默认 false（给 LazyColumn 用）。
 * @param enableSelection 是否允许长按选择/复制正文（默认 true）。
 * @param maxBytes 富内容字节预算；聊天默认 [RichMarkdownLimits.MAX_BYTES]，文本预览传 256 KiB。
 * @param maxLines 富内容行数预算；聊天默认 [RichMarkdownLimits.MAX_LINES]，文本预览不按行数限制。
 */
@Composable
fun RichMarkdown(
    markdown: String,
    darkTheme: Boolean,
    modifier: Modifier = Modifier,
    onLinkClick: ((String) -> Unit)? = null,
    externalScrollState: ScrollState? = null,
    enableScroll: Boolean = false,
    enableSelection: Boolean = true,
    maxBytes: Int = RichMarkdownLimits.MAX_BYTES,
    maxLines: Int = RichMarkdownLimits.MAX_LINES,
) {
    // 按原文缓存分类结果：流式更新时每次只重算一次上限判定，不重复分配 UTF-8 数组。
    val content = remember(markdown, maxBytes, maxLines) {
        classifyRichMarkdown(markdown, maxBytes, maxLines)
    }
    when (content) {
        RichMarkdownContent.Empty -> Unit

        is RichMarkdownContent.PlainTextFallback -> PlainTextFallback(
            text = content.text,
            modifier = modifier,
        )

        is RichMarkdownContent.Renderable -> {
            // 每次重组都会调用这些 @Composable 默认色板；库内部按颜色对象 remember，不会重复测量。
            val colors = MarkdownDefaults.material3Colors()
            val latexConfig = LatexConfig(theme = LatexTheme.material3())
            val codeColors = if (darkTheme) CodeDefaults.darkColors() else CodeDefaults.lightColors()
            val interactions = if (onLinkClick == null) {
                MarkdownInteractions.Default
            } else {
                MarkdownInteractions(onLinkClick = onLinkClick)
            }
            Markdown(
                markdown = content.text,
                modifier = modifier,
                colors = colors,
                codeColors = codeColors,
                latexConfig = latexConfig,
                enableScroll = enableScroll,
                enableSelection = enableSelection,
                interactions = interactions,
                externalScrollState = externalScrollState,
            )
        }
    }
}

/**
 * 超限降级：原文纯文本展示，不再解析。保留换行与所有字符，用户仍能看到完整内容。
 * 这里刻意不接选择/复制，避免为超限内容再创建一套 Compose 选择管线；后续如需要可外层包
 * `SelectionContainer`。
 */
@Composable
private fun PlainTextFallback(
    text: String,
    modifier: Modifier,
) {
    Text(
        text = text,
        modifier = modifier,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurface,
    )
}
