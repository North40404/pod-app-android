package com.pod.app.ui.rich

import com.hrm.markdown.parser.MarkdownParserConfig
import com.hrm.markdown.parser.ast.ContainerNode
import com.hrm.markdown.parser.ast.Document
import com.hrm.markdown.parser.ast.FencedCodeBlock
import com.hrm.markdown.parser.ast.InlineMath
import com.hrm.markdown.parser.ast.MathBlock
import com.hrm.markdown.parser.ast.Node
import com.hrm.markdown.parser.ast.Table
import com.hrm.markdown.parser.ast.TableCell
import com.hrm.markdown.parser.ast.TableRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * markdown-renderer 1.6.3 的纯 JVM 解析冒烟测试（不需要 Android 设备/Robolectric）。
 *
 * 目的：证明 1 KB 左右的真实 agent 消息样例（中文 + GFM 表格 + 行内/块级公式 + 围栏代码）
 * 在**主工程依赖图**下能解析、不崩溃，且能解析出预期 AST 节点。
 *
 * 渲染（Compose）层无法在无设备环境像素级验证，这里的编译期覆盖由 `:app:assembleDebug`
 * 通过 [RichMarkdown] 对 `Markdown(...)` 的调用共同保证；真机手势/视觉回归见集成报告剩余风险。
 */
class RichMarkdownParserSmokeTest {

    private val sample: String = """
        # 富内容回归样例

        这是 agent 消息的常见组合：中文段落、**粗体**、*斜体*、`inline code`、
        链接 [Pod](https://example.com) 与行内公式 ${'$'}E = mc^2${'$'}。

        > 引用块：${'$'}a^2 + b^2 = c^2${'$'} 与中文混排。

        | 列 | 说明 | 结果 |
        | --- | :---: | ---: |
        | 表格 | 中文单元格 | ${'$'}x${'$'} |
        | 对齐 | 行内代码 `f()` | 42 |

        ```kotlin
        fun hello(name: String): String = "你好，${'$'}name"
        ```

        块级公式：

        ${'$'}${'$'}
        \int_{0}^{1} x^{2}\,\mathrm{d}x = \frac{1}{3}
        ${'$'}${'$'}

        - 任务列表
        - [x] 已完成
        - [ ] 未完成

        ## 说明

        这里再补一段稍长的中文，用来接近真实 agent 回复的体量：列表、引用、行内代码、
        粗体与公式通常会在同一条消息里混合出现，渲染器需要保证中文断行、标点挤压和
        公式基线都不错位，并且深浅色切换后对比度仍然可读。

        ### 小结

        1. 表格：GFM 表头 / 对齐 / 单元格行内格式
        2. 代码：语言标签 + 横向滚动 + 复制
        3. 公式：行内 ${'$'}...${'$'} 与块级 ${'$'}${'$'}...${'$'}${'$'}
    """.trimIndent()

    private fun flatten(root: Node): List<Node> {
        val out = ArrayList<Node>(256)
        fun walk(node: Node) {
            out.add(node)
            if (node is ContainerNode) node.children.forEach(::walk)
        }
        walk(root)
        return out
    }

    private fun parse(): Document = MarkdownParserConfig().newParser().parse(sample)

    @Test
    fun `one kilobyte sample is renderable and parses into expected nodes`() {
        val content = classifyRichMarkdown(sample)
        assertTrue(
            "1 KB 样例应落在富内容上限内，实际: $content",
            content is RichMarkdownContent.Renderable,
        )

        val bytes = sample.toByteArray(Charsets.UTF_8).size
        assertTrue("样例应约 1 KB，实际 ${bytes}B", bytes in 800..2_048)
        assertTrue("样例应包含中文", sample.contains("中文"))

        val document = parse()
        val all = flatten(document)

        val tables = all.filterIsInstance<Table>()
        val rows = all.filterIsInstance<TableRow>()
        val cells = all.filterIsInstance<TableCell>()
        val inlineMath = all.filterIsInstance<InlineMath>()
        val blockMath = all.filterIsInstance<MathBlock>()
        val fences = all.filterIsInstance<FencedCodeBlock>()

        println(
            "[RICH] bytes=$bytes tables=${tables.size} rows=${rows.size} cells=${cells.size} " +
                "inlineMath=${inlineMath.size} blockMath=${blockMath.size} fences=${fences.size}",
        )

        assertEquals("应解析出 1 个 GFM 表格", 1, tables.size)
        assertTrue("表格应有表头 + 数据行", rows.size >= 2)
        assertTrue("表格单元格数", cells.size >= 6)
        assertTrue("应有行内公式", inlineMath.size >= 2)
        assertTrue("应有块级公式", blockMath.size >= 1)
        assertTrue("应有围栏代码块", fences.size >= 1)
        assertEquals("代码语言标签", "kotlin", fences.first().language)
        assertTrue("块级公式 literal 保留", blockMath.first().literal.contains("\\int"))
    }

    @Test
    fun `repeated parsing of the sample stays stable`() {
        val document = parse()
        val firstRevisionNodes = flatten(document).size
        repeat(3) {
            assertEquals("重复解析节点数应稳定", firstRevisionNodes, flatten(parse()).size)
        }
    }
}
