package com.pod.app

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.pod.app.ui.accessibility.SemanticIds
import com.pod.app.ui.accessibility.podAccessibilityRoot
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.pod.app.feature.notifications.NotificationContract
import com.pod.app.navigation.PodApp
import com.pod.app.platform.AppVisibility
import com.pod.app.ui.theme.PodAppTheme

/**
 * 单 Activity 入口。
 *
 * M3 新增：
 * - 注册 [AppVisibility]（started 计数），通知协调器据此判断「应用可见且正在查看该会话」；
 * - 读取通知点击 Intent 的 [NotificationContract.EXTRA_OPEN_CONVERSATION_ID]（`singleTop` +
 *   `onNewIntent`），作为 `pendingConversationId` 交给 [PodApp]；未登录/种子门禁期间由根路由保留，
 *   登录后再交给 `MainShell` 打开会话。
 */
class MainActivity : ComponentActivity() {

    /** 通知点击待打开的会话 id（未消费前跨 `onNewIntent`/登录流程保留）。 */
    private var pendingConversationId by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        // edge-to-edge：内容绘制到系统栏下方，由 Compose 的 WindowInsets 负责避让。
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        AppVisibility.register(application)
        pendingConversationId = intent?.openConversationId()
        // 读取后立即从 Intent 移除，避免配置变更重建 Activity 时重复消费同一次通知点击。
        intent?.removeExtra(NotificationContract.EXTRA_OPEN_CONVERSATION_ID)
        val appContainer = (application as PodApplication).container
        setContent {
            PodAppTheme {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .podAccessibilityRoot()
                        .testTag(SemanticIds.APP_ROOT),
                ) {
                    PodApp(
                        appContainer = appContainer,
                        pendingConversationId = pendingConversationId,
                        onPendingConversationConsumed = { pendingConversationId = null },
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val conversationId = intent.openConversationId()
        if (conversationId == null) {
            setIntent(intent)
            return
        }
        intent.removeExtra(NotificationContract.EXTRA_OPEN_CONVERSATION_ID)
        setIntent(intent)
        pendingConversationId = conversationId
    }

    private fun Intent.openConversationId(): String? =
        getStringExtra(NotificationContract.EXTRA_OPEN_CONVERSATION_ID)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
}
