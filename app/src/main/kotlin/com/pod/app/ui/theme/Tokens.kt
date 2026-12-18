package com.pod.app.ui.theme

import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 间距 token（4dp 基准为主，保留少量 1/2/6/10/14/18 等实际用到的像素刻度）。
 *
 * 页面 padding、Spacer、Arrangement.spacedBy、offset 等间距一律走这里，不再直接写 `4.dp`/`8.dp`。
 * 数值命名（`x8` = 8dp）刻意保持无歧义，避免 `small/medium` 在不同页面漂移。
 */
object PodSpacing {
    val x1 = 1.dp
    val x2 = 2.dp
    val x3 = 3.dp
    val x4 = 4.dp
    val x6 = 6.dp
    val x8 = 8.dp
    val x10 = 10.dp
    val x12 = 12.dp
    val x14 = 14.dp
    val x16 = 16.dp
    val x18 = 18.dp
    val x20 = 20.dp
    val x24 = 24.dp
    val x32 = 32.dp
    val x36 = 36.dp
    val x40 = 40.dp
    val x44 = 44.dp
    val x48 = 48.dp
    val x56 = 56.dp
    val x64 = 64.dp
    val x72 = 72.dp
    val x320 = 320.dp
}

/** 组件尺寸 token（触摸目标、头像、图标、栏高、气泡宽度等）。 */
object PodSizes {
    val minTouchTarget = 48.dp
    val bottomBarHeight = 64.dp
    val topBarMinHeight = 56.dp
    val avatarSmall = 36.dp
    val avatarMedium = 40.dp
    val avatarLarge = 44.dp
    val iconSmall = 16.dp
    val iconMedium = 18.dp
    val iconLarge = 20.dp
    val aboutLabelWidth = 72.dp
    val chatBubbleMaxWidth = 320.dp
}

/** 形状圆角 token（气泡/输入框等）。 */
object PodCorners {
    val bubble = 14.dp
    val textField = 20.dp
}

/** 字体细节 token（Material3 Typography 之外的少量字距）。 */
object PodTypeScale {
    val trackingTight = 1.sp
    val trackingNormal = 2.sp
    val trackingWide = 4.sp
}
