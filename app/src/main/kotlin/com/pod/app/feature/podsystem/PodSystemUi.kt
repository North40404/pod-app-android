package com.pod.app.feature.podsystem

import androidx.compose.foundation.Image
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import com.pod.app.R
import com.pod.app.ui.theme.PodSizes

/**
 * Pod系统 的显式「链接蓝」——Material3 默认 primary 是紫色系，不能拿来做「Pod系统」标题色。
 *
 * 浅色 `#1A73E8` / 深色 `#8AB4F8`（Google link blue 及其深色可读变体），列表行与详情页标题
 * 共用同一 [accent]；仅用于「Pod系统」官方身份文字/待批准 chip，不用于普通会话。
 */
object PodSystemColors {
    val LinkBlue: Color = Color(0xFF1A73E8)
    val LinkBlueDark: Color = Color(0xFF8AB4F8)

    /** 当前主题下的 Pod系统 强调蓝（浅色深蓝 / 深色浅蓝）。 */
    @Composable
    fun accent(): Color = if (isSystemInDarkTheme()) LinkBlueDark else LinkBlue
}

/**
 * Pod系统 会话头像：`R.drawable.pod_system_avatar`（512×512 PNG 已带圆角，不裁剪、不 tint）。
 *
 * 列表行（44dp）与详情顶栏（40dp）复用；官方身份不随主题变色。
 */
@Composable
fun PodSystemAvatar(
    size: Dp = PodSizes.avatarLarge,
    modifier: Modifier = Modifier,
) {
    Image(
        painter = painterResource(R.drawable.pod_system_avatar),
        contentDescription = null,
        contentScale = ContentScale.Fit,
        modifier = modifier.size(size),
    )
}
