package com.pod.app.navigation

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.compose.ui.platform.LocalContext
import com.pod.app.bridge.PodCoreClient
import com.pod.app.feature.attachments.outgoing.AttachmentUploadHostViewModel
import com.pod.app.feature.attachments.outgoing.AttachmentUploadStore
import com.pod.app.feature.attachments.outgoing.OutgoingAttachmentStaging
import com.pod.app.feature.attachments.outgoing.outgoingStagingDir
import com.pod.app.feature.contacts.ContactsRoute
import com.pod.app.feature.conversations.ChatScreen
import com.pod.app.feature.conversations.ConversationsScreen
import com.pod.app.feature.conversations.GroupInfoRoute
import com.pod.app.feature.drive.DriveScreen
import com.pod.app.feature.moments.MomentsRoute
import com.pod.app.feature.notifications.NotificationPermissionChecker
import com.pod.app.feature.notifications.NotificationTester
import com.pod.app.feature.podsystem.PodSystemContract
import com.pod.app.feature.podsystem.PodSystemScreen
import com.pod.app.feature.podsystem.PodSystemStore
import com.pod.app.feature.profile.ProfileRoute
import com.pod.app.feature.settings.SettingsRoute
import com.pod.app.platform.AppPrefs
import com.pod.app.platform.attachments.AndroidAttachmentSource
import com.pod.app.perf.PerfTrace
import com.pod.app.perf.rememberFirstDrawPerfModifier
import kotlinx.coroutines.delay

/**
 * 主界面 Shell：`Scaffold` + 底部栏 + **保活的 5 个顶层 Tab** + 聊天覆盖层。
 *
 * # 为什么不再用 NavHost 承载顶层 Tab
 *
 * 旧实现每次切 Tab 都销毁上一页、重新组合新页，真机上首次切换约 60–100ms；聊天页返回后
 * 再点另一个 Tab 还会叠加返回栈恢复。现在 5 个顶层页只组合一次、一直留在 composition 里：
 * 切换只改变「谁被测量/绘制」，不重新组合整页，因此可以做到 1–2 帧内切换。
 *
 * 隐藏页用 0 尺寸约束测量（见 [KeepAliveTabs] 的自定义 `Layout`）：既保留组合与 ViewModel，
 * 又不参与布局、不绘制，避免常驻 5 层内容带来额外绘制开销。
 *
 * # 聊天页
 *
 * 聊天不再是 NavHost 目的地，而是盖在 Tab 上的覆盖层；返回时直接移除覆盖层，Tab 页状态
 * （滚动位置/草稿）原样保留。聊天页的 ViewModel 用独立 [ChatViewModelStoreOwner] 持有，
 * 关闭时清空，避免每个打开过的会话都留下一个 ViewModel。
 *
 * # 动效
 *
 * 测试阶段**关闭所有切页动效**：Tab 切换、聊天打开/关闭都是即时切换，不加 fade/slide。
 * 这样测到的点击 → 首帧耗时就是组合/布局/绘制的真实成本，不会被过渡动画掩盖或拉长。
 * 后续若要恢复轻量动效，应加在覆盖层/Tab 容器外层，并单独测量感知延迟。
 *
 * # 返回栈
 *
 * - 聊天打开时：返回关闭聊天（不销毁 Tab 状态）；
 * - 非「会话」Tab：返回回到「会话」；
 * - 「会话」Tab 且无聊天：交给系统默认（退出应用）。
 *
 * # Pod系统（M4 §4.2）
 *
 * 会话 id 为 [PodSystemContract.CONVERSATION_ID]（`pod_system`）时，聊天覆盖层**不**创建
 * `ChatScreen`/`ChatViewModel`，而是分支到本地只读的 [PodSystemScreen]（读 [PodSystemStore]）。
 * 通知点击沿既有 `pendingConversationId → openChat` 路径进入同一个 `openChatId`，因此
 * `activeConversationId` 抑制判定（应用可见且正在看 system id 时不通知）与返回逻辑都自然复用。
 */
@Composable
internal fun MainShell(
    core: PodCoreClient,
    appPrefs: AppPrefs,
    notificationPermission: NotificationPermissionChecker,
    notificationTester: NotificationTester?,
    podSystem: PodSystemStore,
    pendingConversationId: String? = null,
    onPendingConversationConsumed: () -> Unit = {},
    onActiveConversationChanged: (String?) -> Unit = {},
) {
    var selectedRoute by rememberSaveable {
        mutableStateOf(TopLevelDestination.Conversations.route)
    }
    val selected = TopLevelDestination.fromRoute(selectedRoute)
        ?: TopLevelDestination.Conversations

    var openChatId by rememberSaveable { mutableStateOf<String?>(null) }
    // task-104：本次进入聊天的 titleHint（列表 ConversationSummary.title / 联系人 agent name / 群 title）。
    // 仅与当前 openChatId 同生命周期；关闭/切会话/通知无 hint 路径会清空，绝不做跨会话全局缓存。
    var openChatTitleHint by rememberSaveable { mutableStateOf<String?>(null) }
    // 联系人页群聊行齿轮直达的群聊信息覆盖层（独立全屏；返回/解散都回联系人）。
    var contactGroupInfoId by rememberSaveable { mutableStateOf<String?>(null) }
    // 每次进入联系人 Tab / 从群聊信息返回时自增，触发联系人目录重读（含 active group 过滤）。
    var contactsRefreshEpoch by rememberSaveable { mutableIntStateOf(0) }
    var profileOpen by rememberSaveable { mutableStateOf(false) }
    var profileOpenEpoch by rememberSaveable { mutableIntStateOf(0) }
    var tabClickEpoch by remember { mutableIntStateOf(0) }

    LaunchedEffect(selected) {
        if (selected == TopLevelDestination.Contacts) contactsRefreshEpoch += 1
    }

    // 会话级 ViewModel 的 owner 挂在 Activity（而非 remember）上：配置变更（旋转）只重建组合，
    // 不重建 ChatViewModel/AttachmentViewModel → 在途下载、reader/viewer、聊天状态保留。
    // 关闭会话/切会话/退出登录（非配置销毁）才清空并回收。
    val chatStoreHost: ChatStoreHostViewModel = viewModel()
    // 账号级待发附件状态（Activity 级 ViewModel）：旋转/切换会话保留；登出/换号由 store 观察 sessionState 清。
    // SAF content URI 只经 AndroidAttachmentSource 复制到 app 私有 cache/outgoing-upload/<id>.part，不进 FFI。
    val appContext = LocalContext.current.applicationContext
    val attachmentUploadHost: AttachmentUploadHostViewModel = viewModel(key = "attachment_upload_host") {
        AttachmentUploadHostViewModel(
            client = core,
            staging = OutgoingAttachmentStaging(
                rootDir = outgoingStagingDir(appContext.filesDir),
                source = AndroidAttachmentSource(appContext),
            ),
        )
    }
    val activity = LocalContext.current.findActivity()
    DisposableEffect(chatStoreHost) {
        onDispose { if (activity?.isChangingConfigurations != true) chatStoreHost.closeCurrent() }
    }

    // 当前打开的会话 id 上报给根路由（通知协调器用于「正在查看该会话不通知」）。
    LaunchedEffect(openChatId) {
        if (openChatId == null) {
            chatStoreHost.closeCurrent()
            openChatTitleHint = null
        }
        onActiveConversationChanged(openChatId)
        // host-only warm-start 优先级：当前打开的会话最高；null/空串清除前台标记。
        core.hintWarmStartConversation(openChatId.orEmpty(), foreground = true)
    }
    DisposableEffect(Unit) {
        onDispose {
            onActiveConversationChanged(null)
            core.hintWarmStartConversation("", foreground = true)
        }
    }

    // 通知点击（或其它来源）的待打开会话：消费一次后清 pending；登录门禁由 PodApp 负责（MainShell 只在已登录时组合）。
    LaunchedEffect(pendingConversationId) {
        val conversationId = pendingConversationId?.trim().orEmpty()
        if (conversationId.isEmpty()) return@LaunchedEffect
        profileOpen = false
        contactGroupInfoId = null
        selectedRoute = TopLevelDestination.Conversations.route
        if (openChatId != conversationId) {
            PerfTrace.begin(PerfTrace.OP_CHAT)
            openChatId = conversationId
            // 通知 pendingConversationId 只有 id、没有标题：清掉上一个会话的 hint，显示加载占位。
            openChatTitleHint = null
        }
        onPendingConversationConsumed()
    }

    /** 打开聊天：titleHint 来自列表行 title / 联系人 agent name / 群 title；无 hint 传 null。 */
    val openChat: (String, String?) -> Unit = { conversationId, titleHint ->
        if (conversationId.isNotBlank()) {
            profileOpen = false
            contactGroupInfoId = null
            if (openChatId != conversationId) {
                PerfTrace.begin(PerfTrace.OP_CHAT)
                openChatId = conversationId
            }
            openChatTitleHint = titleHint?.takeIf { it.isNotBlank() }
        }
    }
    val closeChat: () -> Unit = {
        openChatId = null
        openChatTitleHint = null
        // 从联系人打开的聊天返回时，刷新联系人目录（群名/成员/隐藏状态可能已变）。
        if (selected == TopLevelDestination.Contacts) contactsRefreshEpoch += 1
    }
    val openProfile: () -> Unit = {
        contactGroupInfoId = null
        profileOpenEpoch += 1
        profileOpen = true
    }
    val closeContactGroupInfo: () -> Unit = {
        contactGroupInfoId = null
        contactsRefreshEpoch += 1
    }
    // 隐藏会话成功（Android 定案）：关闭聊天覆盖层并回到会话列表 tab——即使当前是从联系人等
    // 其它 tab 打开的聊天，也把 selectedRoute 切回 Conversations。
    val onChatHidden: () -> Unit = {
        selectedRoute = TopLevelDestination.Conversations.route
        openChatId = null
        openChatTitleHint = null
    }

    BackHandler(
        enabled = contactGroupInfoId != null || openChatId != null || profileOpen ||
            selected != TopLevelDestination.Conversations,
    ) {
        if (contactGroupInfoId != null) {
            closeContactGroupInfo()
        } else if (profileOpen) {
            profileOpen = false
        } else if (openChatId != null) {
            closeChat()
        } else {
            selectedRoute = TopLevelDestination.Conversations.route
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Scaffold(
            bottomBar = {
                // 聊天打开时底栏保留在 Scaffold 里但不露出来：聊天覆盖层是不透明的全屏层。
                // 保持 Scaffold 结构/内边距不变，避免打开聊天时 5 个保活 Tab 因约束变化而整组重测。
                PodBottomBar(
                    currentDestination = selected,
                    onNavigate = { target ->
                        if (target != selected) {
                            PerfTrace.begin(PerfTrace.OP_TAB)
                            tabClickEpoch += 1
                            selectedRoute = target.route
                        }
                    },
                )
            },
        ) { innerPadding ->
            KeepAliveTabs(
                selected = selected,
                clickEpoch = tabClickEpoch,
                core = core,
                appPrefs = appPrefs,
                notificationPermission = notificationPermission,
                notificationTester = notificationTester,
                podSystem = podSystem,
                onOpenConversation = openChat,
                onOpenProfile = openProfile,
                onOpenGroupInfo = { contactGroupInfoId = it },
                contactsRefreshEpoch = contactsRefreshEpoch,
                onSettingsLoggedOut = {
                    selectedRoute = TopLevelDestination.Conversations.route
                },
                onSettingsWipeCompleted = {
                    selectedRoute = TopLevelDestination.Conversations.route
                },
                onSettingsServerChanged = {
                    selectedRoute = TopLevelDestination.Conversations.route
                },
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
            )
        }
        openChatId?.let { conversationId ->
            // 透明 scrim 只负责吞掉覆盖层空白处的点击（防止点到底栏/背后的 Tab）；
            // 放在聊天 Surface 下方，聊天列表的滚动/输入等手势不会被它拦。
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {},
                    ),
            )
            ChatOverlay(
                conversationId = conversationId,
                titleHint = openChatTitleHint,
                core = core,
                appPrefs = appPrefs,
                podSystem = podSystem,
                chatStoreHost = chatStoreHost,
                attachmentStore = attachmentUploadHost.store,
                onBack = closeChat,
                onHidden = onChatHidden,
            )
        }
        if (profileOpen) {
            // 设置「用户资料」与联系人「我」行的共同目的地；Activity 级 ViewModel 持续存在，
            // openEpoch 只在真正重新进入时递增（旋转保留未保存草稿）。
            ProfileRoute(
                podCore = core,
                openEpoch = profileOpenEpoch,
                onBack = { profileOpen = false },
                modifier = Modifier.fillMaxSize().safeDrawingPadding(),
            )
        }
        contactGroupInfoId?.let { groupId ->
            // 联系人页群聊行齿轮：独立全屏群聊信息，不经过 ChatOverlay；返回/解散都直接回联系人。
            // scrim 吞掉空白处点击，防止点到底栏/背后联系人行。
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {},
                    ),
            )
            ContactGroupInfoOverlay(
                conversationId = groupId,
                core = core,
                onBack = closeContactGroupInfo,
                onDissolved = closeContactGroupInfo,
            )
        }
    }
}

/**
 * 联系人页齿轮直达的群聊信息覆盖层。
 *
 * 复用 [GroupInfoRoute]（同一套群管理状态机/UI），用独立的 ViewModelStoreOwner，
 * 关闭时 clear()（不会把 GroupInfoViewModel 泄漏到 Activity 作用域）；旋转时重新 load。
 */
@Composable
private fun ContactGroupInfoOverlay(
    conversationId: String,
    core: PodCoreClient,
    onBack: () -> Unit,
    onDissolved: () -> Unit,
) {
    val owner = remember(conversationId) { ContactGroupInfoStoreOwner() }
    DisposableEffect(owner) {
        onDispose { owner.viewModelStore.clear() }
    }
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = androidx.compose.material3.MaterialTheme.colorScheme.background,
    ) {
        CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
            GroupInfoRoute(
                conversationId = conversationId,
                client = core,
                onBack = onBack,
                onDissolved = onDissolved,
                modifier = Modifier.fillMaxSize().safeDrawingPadding(),
            )
        }
    }
}

private class ContactGroupInfoStoreOwner : ViewModelStoreOwner {
    override val viewModelStore = ViewModelStore()
}

/**
 * 5 个顶层 Tab 的保活容器。
 *
 * - 首帧只组合当前 Tab，之后每隔一帧预热一个其余 Tab，避免进入主界面的首帧承担 5 页组合；
 * - 当前 Tab 用完整约束测量并放置；其余 Tab 用 0 尺寸约束测量，保持组合与状态但不占布局、
 *   不绘制；
 * - 聊天打开时所有 Tab 都按 0 尺寸测量，聊天关闭后当前 Tab 重新测量，状态不变。
 */
@Composable
private fun KeepAliveTabs(
    selected: TopLevelDestination,
    clickEpoch: Int,
    core: PodCoreClient,
    appPrefs: AppPrefs,
    notificationPermission: NotificationPermissionChecker,
    notificationTester: NotificationTester?,
    podSystem: PodSystemStore,
    onOpenConversation: (String, String?) -> Unit,
    onOpenProfile: () -> Unit,
    onOpenGroupInfo: (String) -> Unit,
    contactsRefreshEpoch: Int,
    onSettingsLoggedOut: () -> Unit,
    onSettingsWipeCompleted: () -> Unit,
    onSettingsServerChanged: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val warmed = remember { mutableStateListOf(selected) }
    LaunchedEffect(Unit) {
        // 主界面首帧先完整画出来，再用空闲帧逐个预热；每次预热只组合一页。
        withFrameNanos { }
        delay(TAB_WARM_UP_DELAY_MS)
        TopLevelDestination.entries.forEach { destination ->
            if (destination !in warmed) {
                warmed.add(destination)
                withFrameNanos { }
            }
        }
    }

    val composed = TopLevelDestination.entries.filter { it == selected || it in warmed }
    Layout(
        modifier = modifier,
        content = {
            composed.forEach { destination ->
                key(destination) {
                    val visible = destination == selected
                    val contentModifier = if (visible) {
                        rememberFirstDrawPerfModifier(
                            operation = PerfTrace.OP_TAB,
                            key = "$clickEpoch:${destination.route}",
                            detail = destination.route,
                        ).fillMaxSize()
                    } else {
                        Modifier.fillMaxSize()
                    }
                    Box(modifier = contentModifier) {
                        TopLevelTabContent(
                            destination = destination,
                            core = core,
                            appPrefs = appPrefs,
                            notificationPermission = notificationPermission,
                            notificationTester = notificationTester,
                            podSystem = podSystem,
                            onOpenConversation = onOpenConversation,
                            onOpenProfile = onOpenProfile,
                            onOpenGroupInfo = onOpenGroupInfo,
                            contactsRefreshEpoch = contactsRefreshEpoch,
                            onSettingsLoggedOut = onSettingsLoggedOut,
                            onSettingsWipeCompleted = onSettingsWipeCompleted,
                            onSettingsServerChanged = onSettingsServerChanged,
                        )
                    }
                }
            }
        },
    ) { measurables, constraints ->
        val visibleIndex = composed.indexOf(selected)
        // 所有 Tab 始终按完整约束测量（包括隐藏页）：LazyColumn 的可见项会在预热时完成
        // 组合/测量并缓存，切换时只改变「谁被放置」，不再触发整页可见项重新组合。
        // 隐藏页不放置 → 不绘制、不参与命中测试，只是保留布局结果与状态。
        val placeables = measurables.map { measurable -> measurable.measure(constraints) }
        layout(constraints.maxWidth, constraints.maxHeight) {
            if (visibleIndex >= 0) {
                placeables[visibleIndex].place(0, 0)
            }
        }
    }
}

@Composable
private fun TopLevelTabContent(
    destination: TopLevelDestination,
    core: PodCoreClient,
    appPrefs: AppPrefs,
    notificationPermission: NotificationPermissionChecker,
    notificationTester: NotificationTester?,
    podSystem: PodSystemStore,
    onOpenConversation: (String, String?) -> Unit,
    onOpenProfile: () -> Unit,
    onOpenGroupInfo: (String) -> Unit,
    contactsRefreshEpoch: Int,
    onSettingsLoggedOut: () -> Unit,
    onSettingsWipeCompleted: () -> Unit,
    onSettingsServerChanged: (String) -> Unit,
) {
    when (destination) {
        TopLevelDestination.Conversations -> ConversationsScreen(
            client = core,
            onOpenConversation = onOpenConversation,
            podSystem = podSystem,
        )
        TopLevelDestination.Contacts -> ContactsRoute(
            podCore = core,
            onOpenConversation = onOpenConversation,
            onOpenProfile = onOpenProfile,
            onOpenGroupInfo = onOpenGroupInfo,
            refreshEpoch = contactsRefreshEpoch,
        )
        TopLevelDestination.Moments -> MomentsRoute(podCore = core)
        TopLevelDestination.Drive -> DriveScreen()
        TopLevelDestination.Settings -> SettingsRoute(
            podCore = core,
            appPrefs = appPrefs,
            notificationPermission = notificationPermission,
            notificationTester = notificationTester,
            onOpenProfile = onOpenProfile,
            onLoggedOut = onSettingsLoggedOut,
            onWipeCompleted = onSettingsWipeCompleted,
            onServerChanged = { onSettingsServerChanged(it) },
        )
    }
}

@Composable
private fun ChatOverlay(
    conversationId: String,
    titleHint: String?,
    core: PodCoreClient,
    appPrefs: AppPrefs,
    podSystem: PodSystemStore,
    chatStoreHost: ChatStoreHostViewModel,
    attachmentStore: AttachmentUploadStore,
    onBack: () -> Unit,
    onHidden: () -> Unit,
) {
    // Pod系统：本地合成、只读、普通会话 → 不经过 ChatViewModel / core messages。
    if (PodSystemContract.isPodSystemConversation(conversationId)) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = androidx.compose.material3.MaterialTheme.colorScheme.background,
        ) {
            PodSystemScreen(
                store = podSystem,
                onBack = onBack,
                modifier = Modifier
                    .fillMaxSize()
                    .safeDrawingPadding(),
            )
        }
        return
    }
    // 每个打开中的会话一个独立 ViewModelStore；owner 由 Activity 级 ChatStoreHostViewModel 持有，
    // 跨配置变更存活；关闭/切会话时由 host 清空（见 MainShell 的 openChatId 回调）。
    val owner = chatStoreHost.ownerFor(conversationId)
    // 群聊信息是独立全屏覆盖子页（不是弹窗）：在聊天覆盖层之上切换，返回回到聊天。
    var groupInfoOpen by rememberSaveable(conversationId) { mutableStateOf(false) }
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = androidx.compose.material3.MaterialTheme.colorScheme.background,
    ) {
        CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
            if (groupInfoOpen) {
                GroupInfoRoute(
                    conversationId = conversationId,
                    client = core,
                    onBack = { groupInfoOpen = false },
                    onDissolved = {
                        groupInfoOpen = false
                        onHidden()
                    },
                    modifier = Modifier.fillMaxSize().safeDrawingPadding(),
                )
            } else {
                ChatScreen(
                    conversationId = conversationId,
                    titleHint = titleHint,
                    client = core,
                    appPrefs = appPrefs,
                    attachmentStore = attachmentStore,
                    onBack = onBack,
                    onHidden = onHidden,
                    onOpenGroupInfo = { groupInfoOpen = true },
                    // ChatScreen 内部保留 imePadding；safeDrawing 先处理状态栏/导航栏/IME 的消费，
                    // 避免与宿主 Scaffold 的 padding 叠加。
                    modifier = Modifier
                        .fillMaxSize()
                        .safeDrawingPadding(),
                )
            }
        }
    }
}

internal class ChatViewModelStoreOwner : ViewModelStoreOwner {
    override val viewModelStore = ViewModelStore()
}

/** Activity 级会话 store 宿主：同一 conversationId 反复取到同一个 owner；切会话/关闭时清空旧 store。 */
internal class ChatStoreHostViewModel : ViewModel() {
    private var currentConversationId: String? = null
    private var currentOwner: ChatViewModelStoreOwner? = null

    fun ownerFor(conversationId: String): ViewModelStoreOwner {
        val existing = currentOwner
        if (currentConversationId == conversationId && existing != null) return existing
        existing?.viewModelStore?.clear()
        val next = ChatViewModelStoreOwner()
        currentConversationId = conversationId
        currentOwner = next
        return next
    }

    fun closeCurrent() {
        currentOwner?.viewModelStore?.clear()
        currentOwner = null
        currentConversationId = null
    }

    override fun onCleared() {
        closeCurrent()
        super.onCleared()
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

private const val TAB_WARM_UP_DELAY_MS = 500L
