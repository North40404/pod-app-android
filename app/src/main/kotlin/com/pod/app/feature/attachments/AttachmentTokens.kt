package com.pod.app.feature.attachments

import androidx.compose.ui.unit.dp

/**
 * 附件卡片/查看器的尺寸 token（附件专属值；其余间距/圆角复用 `PodSpacing`/`PodSizes`/`PodCorners`，
 * 不在 UI 里写裸 dp）。
 */
internal object AttachmentTokens {
    /** 图片缩略图卡片宽度（气泡内宽 ≤ 气泡；对齐桌面端 220×160 初始占位）。 */
    val imageWidth = 220.dp

    /** 图片缩略图最大高度（超长图按比例收窄高度）。 */
    val imageMaxHeight = 320.dp

    /** 图片卡片圆角。 */
    val imageCorner = 12.dp

    /** 文件卡片圆角。 */
    val cardCorner = 12.dp

    /** 文件类型图标占位宽。 */
    val iconBox = 28.dp

    /** 下载/加载 spinner 尺寸。 */
    val progressSize = 20.dp

    /** spinner 线宽。 */
    val progressStroke = 2.dp

    /** 按钮/取消等交互控件的最小 touch target（Material 48dp）。 */
    val touchTarget = 48.dp

    /** 查看器顶栏最小高度。 */
    val viewerTopBarMinHeight = 52.dp

    /** 图片占位/加载中/错误态宽高比（4:3；协议附件元数据无 width/height）。 */
    const val placeholderRatio: Float = 4f / 3f

    /** 查看器捏合缩放上限。 */
    const val maxViewerZoom: Float = 4f

    /** 文本预览阅读器正文最大宽度（对齐桌面 860；宽屏居中显示，行宽不过长）。 */
    val readerMaxWidth = 860.dp
}
