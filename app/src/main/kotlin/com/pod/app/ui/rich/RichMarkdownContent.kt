package com.pod.app.ui.rich

import java.nio.charset.StandardCharsets

/**
 * 单条消息富内容的上限（见 docs/pod-app-android/04-富内容.md §4）。
 *
 * 超限时 [RichMarkdown] 降级为纯文本渲染，避免解析器在手机端处理异常大的消息。
 * 上限是**渲染保护**，不是消息存储限制：消息本身仍完整保存，只是不复用富文本渲染。
 */
object RichMarkdownLimits {

    /** 文本体积上限：128 KiB，按 UTF-8 字节数计（中文等多字节字符按实际编码计）。 */
    const val MAX_BYTES: Int = 128 * 1024

    /** 行数上限：500 行（按 `\n` 计；末行无换行也算一行）。 */
    const val MAX_LINES: Int = 500
}

/**
 * [RichMarkdown] 的内容分类结果。纯 Kotlin，不依赖 Compose / Android，因此可以用 JVM 单测覆盖。
 */
internal sealed interface RichMarkdownContent {

    /** 原始 Markdown 文本。 */
    val text: String

    /** 空文本 / 纯空白：不渲染任何内容。 */
    data object Empty : RichMarkdownContent {
        override val text: String = ""
    }

    /** 在限制以内，可以走富内容渲染。 */
    data class Renderable(override val text: String) : RichMarkdownContent

    /** 超过上限，降级为纯文本渲染。 */
    data class PlainTextFallback(
        override val text: String,
        val reason: Reason,
    ) : RichMarkdownContent {

        enum class Reason {
            /** UTF-8 字节数超过所配置上限（聊天默认 [RichMarkdownLimits.MAX_BYTES]）。 */
            TooManyBytes,

            /** 行数超过所配置上限（聊天默认 [RichMarkdownLimits.MAX_LINES]）。 */
            TooManyLines,
        }
    }
}

/**
 * 按富内容上限给消息文本分类；[RichMarkdown] 与单测共用这一份判定逻辑。
 *
 * 解析/缓存不在这里做：解析由 markdown-renderer 内部在 `Dispatchers.Default` 完成，
 * 结果缓存由后续聊天 UI 按 `messageId + contentHash` 负责。
 */
internal fun classifyRichMarkdown(
    text: String,
    maxBytes: Int = RichMarkdownLimits.MAX_BYTES,
    maxLines: Int = RichMarkdownLimits.MAX_LINES,
): RichMarkdownContent {
    if (text.isBlank()) return RichMarkdownContent.Empty

    val byteCount = text.toByteArray(StandardCharsets.UTF_8).size
    if (byteCount > maxBytes) {
        return RichMarkdownContent.PlainTextFallback(
            text = text,
            reason = RichMarkdownContent.PlainTextFallback.Reason.TooManyBytes,
        )
    }

    if (countMarkdownLines(text) > maxLines) {
        return RichMarkdownContent.PlainTextFallback(
            text = text,
            reason = RichMarkdownContent.PlainTextFallback.Reason.TooManyLines,
        )
    }

    return RichMarkdownContent.Renderable(text)
}

/** 行数统计：换行符数 + 1（空串为 0 行，但空串在分类前已被 [classifyRichMarkdown] 过滤）。 */
internal fun countMarkdownLines(text: String): Int {
    if (text.isEmpty()) return 0
    var lines = 1
    for (char in text) {
        if (char == '\n') lines++
    }
    return lines
}

/**
 * 粗略判断文本是否需要走 Markdown/LaTeX 渲染。
 *
 * 聊天里的短文本（如「历史消息 #3」「收到」）没有 Markdown 语义；直接走 [Text] 可以避免
 * 为每条消息启动解析器/测量管线。命中任一语法特征就交给富内容渲染，宁可多走一次解析，
 * 也不把真正的 Markdown 当纯文本。
 */
internal fun looksLikeRichMarkdown(text: String): Boolean {
    if (text.isBlank()) return false
    return RICH_MARKDOWN_MARKERS.containsMatchIn(text)
}

private val RICH_MARKDOWN_MARKERS = Regex(
    listOf(
        // 强调 / 删除线 / 行内代码 / 数学
        """\*\*|__|~~|`|\$""",
        // 斜体（成对单星/下划线；宁可误判）
        """(?<!\*)\*[^*\n]+\*(?!\*)|(?<!_)_[^_\n]+_(?!_)""",
        // 链接 / 图片 / 自动链接
        """\]\(|!\[|https?://""",
        // 标题 / 列表 / 引用 / 表格 / 围栏代码 / 分隔线
        """(?m)^\s{0,3}#{1,6}\s""",
        """(?m)^\s*[-+*]\s""",
        """(?m)^\s*\d+[.)]\s""",
        """(?m)^\s*>""",
        """(?m)^\s*\|.*\|""",
        """(?m)^\s*```""",
        """(?m)^\s*---+\s*$""",
        // 行内/块级 HTML 标签
        """<[A-Za-z][^>]*>""",
    ).joinToString("|"),
)
