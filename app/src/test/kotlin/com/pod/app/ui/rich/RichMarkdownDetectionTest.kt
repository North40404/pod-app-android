package com.pod.app.ui.rich

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 纯文本快路径的判定测试：不能把真正的 Markdown/LaTeX 当纯文本。 */
class RichMarkdownDetectionTest {

    @Test
    fun `short chat messages without markup stay on plain fast path`() {
        assertFalse(looksLikeRichMarkdown("历史消息 #45：这两条未读，用来验证未读角标"))
        assertFalse(looksLikeRichMarkdown("收到 @，链路正常。seq 12"))
        assertFalse(looksLikeRichMarkdown("Issue #123 不是标题"))
        assertFalse(looksLikeRichMarkdown("这条消息发送失败，可在气泡上重试"))
    }

    @Test
    fun `inline markdown and math take the rich path`() {
        assertTrue(looksLikeRichMarkdown("这是 **粗体** 和 `code`"))
        assertTrue(looksLikeRichMarkdown("行内公式 \$E = mc^2\$"))
        assertTrue(looksLikeRichMarkdown("链接 https://example.com/a"))
        assertTrue(looksLikeRichMarkdown("~~删除线~~"))
    }

    @Test
    fun `block markdown takes the rich path`() {
        assertTrue(looksLikeRichMarkdown("# 标题\n正文"))
        assertTrue(looksLikeRichMarkdown("- 第一项\n- 第二项"))
        assertTrue(looksLikeRichMarkdown("> 引用"))
        assertTrue(looksLikeRichMarkdown("| 列 A | 列 B |\n|---|---|\n| 1 | 2 |"))
        assertTrue(looksLikeRichMarkdown("```kotlin\nval x = 1\n```"))
        assertTrue(looksLikeRichMarkdown("<b>html</b>"))
    }

    @Test
    fun `blank content is not rich`() {
        assertFalse(looksLikeRichMarkdown(""))
        assertFalse(looksLikeRichMarkdown("   \n"))
    }
}
