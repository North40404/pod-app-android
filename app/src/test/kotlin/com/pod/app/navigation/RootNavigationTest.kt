package com.pod.app.navigation

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 根路由纯函数单测（纯 JVM，不依赖 Android/Compose/Navigation runtime）。
 *
 * 覆盖三块最容易出回归的逻辑：
 * 1. 聊天路由的路径段 encode/decode；
 * 2. 顶层 Tab 判定 = 底部栏显隐（聊天详情必须不算顶层）；
 * 3. 底部栏 Tab 的顺序与唯一性（顺序是产品契约：会话/联系人/动态/网盘/设置）。
 */
class RootNavigationTest {

    @Test
    fun chatRouteEncodesConversationIdAsSinglePathSegment() {
        val ids = listOf(
            "conv_123",
            "dm_agent_1",
            "conv/with space?x#y&z=1",
            "会话-1",
            "emoji-🚀",
            "plus+percent%41",
        )
        for (id in ids) {
            val route = ChatRoute.of(id)
            assertTrue(route.startsWith("chat/"), "聊天路由必须以 chat/ 开头：$route")
            val pathSegment = route.removePrefix("chat/")
            assertFalse(pathSegment.contains('/'), "id 里的 / 必须转义成单一路径段：$route")
            assertFalse(pathSegment.contains(' '), "id 里的空格必须转义：$route")
            assertFalse(pathSegment.contains('?'), "id 里的 ? 必须转义：$route")
            assertFalse(pathSegment.contains('#'), "id 里的 # 必须转义：$route")
            assertEquals(id, ChatRoute.conversationIdFrom(pathSegment), "encode/decode 必须可逆：$id")
        }
    }

    @Test
    fun chatRouteConversationIdFromRejectsMissingOrBlankArgument() {
        assertNull(ChatRoute.conversationIdFrom(null))
        assertNull(ChatRoute.conversationIdFrom(""))
        assertNull(ChatRoute.conversationIdFrom("   "))
        // 非法 % 转义不抛异常：路由参数异常不能在导航时崩溃。
        assertEquals("%zz", ChatRoute.conversationIdFrom("%zz"))
        assertEquals("%", ChatRoute.conversationIdFrom("%"))
    }

    @Test
    fun chatDetailIsNotTopLevelSoBottomBarIsHidden() {
        assertFalse(TopLevelDestination.isTopLevelRoute(ChatRoute.PATTERN))
        assertFalse(TopLevelDestination.isTopLevelRoute(ChatRoute.of("conv_1")))
        assertNull(TopLevelDestination.fromRoute(ChatRoute.PATTERN))
        assertNull(TopLevelDestination.fromRoute(ChatRoute.of("conv_1")))
        // 登录前/未知路由同样不显示底部栏。
        assertFalse(TopLevelDestination.isTopLevelRoute(null))
        assertFalse(TopLevelDestination.isTopLevelRoute("auth"))
    }

    @Test
    fun topLevelTabsKeepContractOrderAndAreUnique() {
        val expectedRoutes = listOf(
            "conversations",
            "contacts",
            "moments",
            "drive",
            "settings",
        )
        val routes = TopLevelDestination.entries.map { it.route }
        assertEquals(expectedRoutes, routes, "底部栏 Tab 顺序是产品契约，不要重排")
        assertEquals(5, routes.size, "1.0 底部栏固定 5 项")
        assertEquals(routes.size, routes.distinct().size, "Tab 路由不能重复")
        for (destination in TopLevelDestination.entries) {
            assertTrue(TopLevelDestination.isTopLevelRoute(destination.route))
            assertEquals(destination, TopLevelDestination.fromRoute(destination.route))
        }
    }
}
