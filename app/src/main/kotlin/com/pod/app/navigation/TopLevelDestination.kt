package com.pod.app.navigation

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import com.pod.app.R

/**
 * 底部导航固定 5 项，顺序与桌面端一致：会话 / 联系人 / 动态 / 网盘 / 设置。
 *
 * 详情页（聊天、agent 详情、动态编辑、网盘目录等）后续按全屏压栈接入，不进入本列表。
 */
enum class TopLevelDestination(
    val route: String,
    @StringRes val labelRes: Int,
    @DrawableRes val iconRes: Int,
) {
    Conversations(
        route = "conversations",
        labelRes = R.string.tab_conversations,
        iconRes = R.drawable.ic_tab_conversations,
    ),
    Contacts(
        route = "contacts",
        labelRes = R.string.tab_contacts,
        iconRes = R.drawable.ic_tab_contacts,
    ),
    Moments(
        route = "moments",
        labelRes = R.string.tab_moments,
        iconRes = R.drawable.ic_tab_moments,
    ),
    Drive(
        route = "drive",
        labelRes = R.string.tab_drive,
        iconRes = R.drawable.ic_tab_drive,
    ),
    Settings(
        route = "settings",
        labelRes = R.string.tab_settings,
        iconRes = R.drawable.ic_tab_settings,
    ),
    ;

    companion object {
        fun fromRoute(route: String?): TopLevelDestination? =
            entries.firstOrNull { it.route == route }

        /**
         * 是否顶层 Tab 路由（唯一决定底部栏显隐的纯函数）。
         *
         * 聊天详情（[ChatRoute.PATTERN]）等压栈页不是顶层路由，返回 `false` → 隐藏底部栏；
         * 登录前由根门禁直接不渲染主 Shell，不依赖本判断。
         */
        fun isTopLevelRoute(route: String?): Boolean = fromRoute(route) != null
    }
}
