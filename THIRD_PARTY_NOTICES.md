# 第三方组件与许可

本仓库的 Android 依赖至少包含以下第三方组件。发布 APK/AAB 或安装包时，必须随附对应的许可与声明；正式发布前补齐完整许可文本（本文件是清单，不替代上游 LICENSE）。

| 组件 | 用途 | 许可 / 义务 |
|---|---|---|
| AndroidX / Jetpack Compose / Activity / Lifecycle / Navigation | UI、生命周期、导航 | Apache-2.0；保留 AndroidX 许可声明 |
| Kotlin / kotlinx-coroutines | 语言与协程 | Apache-2.0 |
| `io.github.huarangmeng:markdown-renderer:1.6.3` | Markdown / 代码 / 表格 / 图片 | MIT |
| `io.github.huarangmeng:latex-*:1.6.3` | 公式排版（由 markdown-renderer 传递） | MIT；随包带 KaTeX 字体资源，字体署名/许可以上游 `THIRD_PARTY_NOTICES` 为准 |
| `io.github.huarangmeng:codehighlight-*` | 代码语法高亮 | MIT |
| `io.github.huarangmeng:diagram-*` | Mermaid/PlantUML/DOT（1.0 可裁剪） | MIT |
| Coil3 / Ktor3 | 图片加载 | Apache-2.0 |
| JUnit 4 | 仅 JVM 单测 | EPL-1.0（测试依赖，不进 APK） |
| JNA（FFI 接入后） | UniFFI Kotlin 绑定调用 `.so` | Apache-2.0 / LGPL-2.1 双许可；接入时补声明 |

发布前动作：

1. 从最终 APK/AAB 的实际依赖树重新生成本清单；不要只按源码 `libs.versions.toml`。
2. 将 Markdown/LaTeX/CodeHigh 上游的 `THIRD_PARTY_NOTICES` 与 KaTeX 字体许可复制进发布材料。
3. 若排除 `diagram-render`，从清单中移除对应项并重新验证。
4. 不把第三方源码当作自有代码；本仓库自有代码按根 [LICENSE](LICENSE)（MIT）。
