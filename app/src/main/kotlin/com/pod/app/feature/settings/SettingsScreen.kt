package com.pod.app.feature.settings

import android.Manifest
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.viewmodel.compose.viewModel
import com.pod.app.ui.accessibility.podAccessibilityRoot
import com.pod.app.ui.accessibility.SemanticIds
import com.pod.app.BuildConfig
import com.pod.app.R
import com.pod.app.bridge.AttachmentCleanupScope
import com.pod.app.bridge.DeviceRequestState
import com.pod.app.bridge.AccountInfo
import com.pod.app.bridge.DeviceInfo
import com.pod.app.bridge.PendingRequest
import com.pod.app.bridge.PodCoreClient
import com.pod.app.bridge.normalizeServerUrl
import com.pod.app.bridge.sameServerOrigin
import com.pod.app.feature.attachments.AttachmentPaths
import com.pod.app.feature.notifications.NotificationPermissionChecker
import com.pod.app.feature.notifications.NotificationTester
import com.pod.app.platform.AppPrefs
import com.pod.app.platform.attachments.AndroidAttachmentDownloadLocation
import com.pod.app.platform.notifications.NotificationPermissions
import com.pod.app.ui.components.AvatarImage
import com.pod.app.ui.text.UiMessage
import com.pod.app.ui.text.PlatformLabels
import com.pod.app.ui.text.asString
import com.pod.app.ui.theme.PodCorners
import com.pod.app.ui.theme.PodSizes
import com.pod.app.ui.theme.PodSpacing
import com.pod.app.ui.theme.PodTypeScale
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val DEVICE_TIME_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

/** 设备最近活跃时间（本地时区）；`null` 表示从未上线（文案走资源）。 */
@Composable
private fun formatDeviceTime(epochMillis: Long?): String {
    if (epochMillis == null) return stringResource(R.string.settings_device_never_online)
    return DEVICE_TIME_FORMATTER.format(
        Instant.ofEpochMilli(epochMillis).atZone(ZoneId.systemDefault()),
    )
}

/** 待批准请求有效期（本地时区 `yyyy-MM-dd HH:mm`）。 */
private fun formatExpiryTime(epochMillis: Long): String =
    DEVICE_TIME_FORMATTER.format(
        Instant.ofEpochMilli(epochMillis).atZone(ZoneId.systemDefault()),
    )

/**
 * 设置页真实入口（由根导航注入进程级 core）。
 *
 * 退出登录 / 清空本机数据 / 切换服务器成功后，[SettingsViewModel] 发一次性事件：
 * - [SettingsEvent.LoggedOut] → [onLoggedOut]
 * - [SettingsEvent.Wiped] → [onWipeCompleted]
 * - [SettingsEvent.ServerConfigured] → [onServerChanged]（登录态失效，需重新认证）
 *
 * 默认回调为空，便于根路由逐步接入。
 */
@Composable
fun SettingsRoute(
    podCore: PodCoreClient,
    appPrefs: AppPrefs,
    notificationPermission: NotificationPermissionChecker,
    notificationTester: NotificationTester?,
    onOpenProfile: () -> Unit = {},
    onLoggedOut: () -> Unit = {},
    onWipeCompleted: () -> Unit = {},
    onServerChanged: (String) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val viewModel: SettingsViewModel = viewModel(
        factory = SettingsViewModel.factory(
            podCore = podCore,
            appPrefs = appPrefs,
            notificationPermission = notificationPermission,
            notificationTester = notificationTester,
            attachmentCacheDir = AttachmentPaths.cacheDir(context.filesDir),
        ),
    )
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    // Android 13+：用户在本页开启开关时请求 POST_NOTIFICATIONS；结果回来后持久化/刷新状态。
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            viewModel.setNotificationsEnabled(true)
        } else {
            viewModel.onNotificationPermissionDenied()
        }
        viewModel.refreshNotificationState()
    }
    // 「更改下载位置…」：SAF 目录选择器；成功取得持久读/写授权才落 AppPrefs，取消不改旧值。
    val downloadLocationLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        if (uri != null) {
            val previous = viewModel.uiState.value.attachmentDownloadTreeUri
            if (AndroidAttachmentDownloadLocation.takePersistablePermission(context, uri)) {
                if (previous != null && previous != uri.toString()) {
                    AndroidAttachmentDownloadLocation.releasePersistablePermission(
                        context,
                        Uri.parse(previous),
                    )
                }
                viewModel.setAttachmentDownloadLocation(uri.toString())
            } else {
                viewModel.onAttachmentDownloadLocationFailed()
            }
        }
    }
    // 回到前台时刷新：桌面/其它设备可能在后台期间发起新设备入网请求。
    // 与 ViewModel init/登录后的自动加载共用 loading 守卫，不会重复发命令。
    LifecycleResumeEffect(viewModel) {
        viewModel.refreshAll()
        viewModel.refreshNotificationState()
        onPauseOrDispose { }
    }
    val currentOnLoggedOut by rememberUpdatedState(onLoggedOut)
    val currentOnWipeCompleted by rememberUpdatedState(onWipeCompleted)
    val currentOnServerChanged by rememberUpdatedState(onServerChanged)
    LaunchedEffect(viewModel) {
        viewModel.events.collect { event ->
            when (event) {
                SettingsEvent.LoggedOut -> currentOnLoggedOut()
                SettingsEvent.Wiped -> currentOnWipeCompleted()
                is SettingsEvent.ServerConfigured -> currentOnServerChanged(event.baseUrl)
            }
        }
    }
    SettingsScreenContent(
        state = state,
        onRefreshAll = viewModel::refreshAll,
        onRequestApprove = viewModel::requestApprove,
        onRequestReject = viewModel::requestReject,
        onPendingConfirmDismiss = viewModel::dismissPendingConfirm,
        onPendingConfirm = viewModel::confirmPendingDecision,
        onDismissNotice = viewModel::dismissNotice,
        onOpenProfile = onOpenProfile,
        onRequestRevoke = viewModel::requestRevoke,
        onRequestPurge = viewModel::requestPurge,
        onRequestRename = viewModel::requestRename,
        onRequestLogout = viewModel::requestLogout,
        onOpenWipe = viewModel::openWipeDialog,
        onRequestClearAllChats = viewModel::requestClearAllChats,
        onChangeDownloadLocation = { downloadLocationLauncher.launch(null) },
        onResetDownloadLocation = {
            viewModel.uiState.value.attachmentDownloadTreeUri?.let { uri ->
                AndroidAttachmentDownloadLocation.releasePersistablePermission(context, Uri.parse(uri))
            }
            viewModel.resetAttachmentDownloadLocation()
        },
        onOpenServerEditor = viewModel::openServerEditor,
        onServerSwitchDismiss = viewModel::dismissServerSwitch,
        onServerSwitchConfirm = viewModel::confirmServerSwitch,
        onNotificationsToggle = { enabled ->
            if (!enabled) {
                viewModel.setNotificationsEnabled(false)
            } else if (viewModel.uiState.value.notificationsRuntimePermissionRequired) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                viewModel.setNotificationsEnabled(true)
            }
        },
        onOpenNotificationSettings = { NotificationPermissions.openSystemSettings(context) },
        onSendTestNotification = viewModel::sendTestNotification,
        onDismissBanner = viewModel::dismissBanner,
        onServerInputChange = viewModel::updateServerInput,
        onServerSave = viewModel::saveServer,
        onServerDismiss = viewModel::dismissServerEditor,
        onWipeInputChange = viewModel::updateWipeInput,
        onWipeConfirm = viewModel::confirmWipe,
        onWipeDismiss = viewModel::dismissWipeDialog,
        onClearAllChatsConfirm = viewModel::confirmClearAllChats,
        onClearAllChatsDismiss = viewModel::dismissClearAllChats,
        onClearAttachmentCache = viewModel::clearAttachmentCache,
        onOpenAttachmentCleanupDialog = viewModel::openAttachmentCleanupDialog,
        onRetryAttachmentCleanupPreview = viewModel::retryAttachmentCleanupPreview,
        onSelectAttachmentCleanupScope = viewModel::selectAttachmentCleanupScope,
        onRequestAttachmentCleanupConfirm = viewModel::requestAttachmentCleanupConfirm,
        onDismissAttachmentCleanupConfirm = viewModel::dismissAttachmentCleanupConfirm,
        onConfirmAttachmentCleanup = viewModel::confirmAttachmentCleanup,
        onRetryAttachmentCleanup = viewModel::retryAttachmentCleanup,
        onDismissAttachmentCleanupDialog = viewModel::dismissAttachmentCleanupDialog,
        onRetryAttachmentUsage = viewModel::refreshServerAttachmentUsage,
        onRevokeConfirm = viewModel::confirmRevoke,
        onRevokeDismiss = viewModel::dismissRevoke,
        onPurgeConfirm = viewModel::confirmPurge,
        onPurgeDismiss = viewModel::dismissPurge,
        onRenameInputChange = viewModel::updateRenameInput,
        onRenameConfirm = viewModel::confirmRename,
        onRenameDismiss = viewModel::dismissRename,
        onLogoutConfirm = viewModel::confirmLogout,
        onLogoutDismiss = viewModel::dismissLogout,
        modifier = modifier,
    )
}

@Composable
private fun SettingsScreenContent(
    state: SettingsUiState,
    onRefreshAll: () -> Unit,
    onRequestApprove: (PendingRequest) -> Unit,
    onRequestReject: (PendingRequest) -> Unit,
    onPendingConfirmDismiss: () -> Unit,
    onPendingConfirm: () -> Unit,
    onDismissNotice: () -> Unit,
    onOpenProfile: () -> Unit,
    onRequestRevoke: (DeviceInfo) -> Unit,
    onRequestPurge: (DeviceInfo) -> Unit,
    onRequestRename: (DeviceInfo) -> Unit,
    onRequestLogout: () -> Unit,
    onOpenWipe: () -> Unit,
    onRequestClearAllChats: () -> Unit,
    onChangeDownloadLocation: () -> Unit,
    onResetDownloadLocation: () -> Unit,
    onOpenServerEditor: () -> Unit,
    onServerSwitchDismiss: () -> Unit,
    onServerSwitchConfirm: () -> Unit,
    onNotificationsToggle: (Boolean) -> Unit,
    onOpenNotificationSettings: () -> Unit,
    onSendTestNotification: () -> Unit,
    onDismissBanner: () -> Unit,
    onServerInputChange: (String) -> Unit,
    onServerSave: () -> Unit,
    onServerDismiss: () -> Unit,
    onWipeInputChange: (String) -> Unit,
    onWipeConfirm: () -> Unit,
    onWipeDismiss: () -> Unit,
    onClearAllChatsConfirm: () -> Unit,
    onClearAllChatsDismiss: () -> Unit,
    onClearAttachmentCache: () -> Unit,
    onOpenAttachmentCleanupDialog: () -> Unit,
    onRetryAttachmentCleanupPreview: () -> Unit,
    onSelectAttachmentCleanupScope: (AttachmentCleanupScope) -> Unit,
    onRequestAttachmentCleanupConfirm: () -> Unit,
    onDismissAttachmentCleanupConfirm: () -> Unit,
    onConfirmAttachmentCleanup: () -> Unit,
    onRetryAttachmentCleanup: () -> Unit,
    onDismissAttachmentCleanupDialog: () -> Unit,
    onRetryAttachmentUsage: () -> Unit,
    onRevokeConfirm: () -> Unit,
    onRevokeDismiss: () -> Unit,
    onPurgeConfirm: () -> Unit,
    onPurgeDismiss: () -> Unit,
    onRenameInputChange: (String) -> Unit,
    onRenameConfirm: () -> Unit,
    onRenameDismiss: () -> Unit,
    onLogoutConfirm: () -> Unit,
    onLogoutDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val darkTheme = isSystemInDarkTheme()
    LazyColumn(
        modifier = modifier.fillMaxSize().testTag(SemanticIds.SETTINGS_SCREEN),
        contentPadding = PaddingValues(horizontal = PodSpacing.x16, vertical = PodSpacing.x16),
        verticalArrangement = Arrangement.spacedBy(PodSpacing.x8),
    ) {
        item(key = "header") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(R.string.settings_title),
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(modifier = Modifier.weight(1f))
                TextButton(
                    onClick = onRefreshAll,
                    enabled = !state.devicesLoading && !state.pendingLoading &&
                        state.account != null,
                    modifier = Modifier
                        .heightIn(min = PodSizes.minTouchTarget)
                        .testTag(SemanticIds.SETTINGS_REFRESH_ALL),
                ) {
                    Text(stringResource(R.string.settings_refresh_devices))
                }
            }
        }

        state.banner?.let { message ->
            item(key = "banner") {
                ErrorBanner(message = message, onDismiss = onDismissBanner)
            }
        }
        state.notice?.let { message ->
            item(key = "notice") {
                NoticeBanner(message = message, onDismiss = onDismissNotice)
            }
        }

        item(key = "account_section") {
            SectionTitle(stringResource(R.string.settings_section_account_devices))
        }
        item(key = "account_card") { AccountCard(state = state, onOpenProfile = onOpenProfile) }
        item(key = "pending_card") {
            PendingRequestsCard(
                state = state,
                onRefresh = onRefreshAll,
                onApprove = onRequestApprove,
                onReject = onRequestReject,
            )
        }
        item(key = "devices_card") {
            DevicesCard(
                state = state,
                onRefresh = onRefreshAll,
                onRequestRevoke = onRequestRevoke,
                onRequestPurge = onRequestPurge,
                onRequestRename = onRequestRename,
            )
        }
        item(key = "account_actions") {
            AccountActions(
                state = state,
                onRequestLogout = onRequestLogout,
                onOpenWipe = onOpenWipe,
            )
        }

        item(key = "server_section") { SectionTitle(stringResource(R.string.settings_section_server)) }
        item(key = "server_card") {
            ServerCard(state = state, onOpenServerEditor = onOpenServerEditor)
        }

        item(key = "notifications_section") {
            SectionTitle(stringResource(R.string.settings_section_notifications))
        }
        item(key = "notifications_card") {
            NotificationsCard(
                state = state,
                onToggle = onNotificationsToggle,
                onOpenSystemSettings = onOpenNotificationSettings,
                onSendTest = onSendTestNotification,
            )
        }

        item(key = "appearance_section") {
            SectionTitle(stringResource(R.string.settings_section_appearance))
        }
        item(key = "appearance_card") { AppearanceCard(darkTheme = darkTheme) }

        item(key = "files_cache_section") {
            SectionTitle(stringResource(R.string.settings_section_files_cache))
        }
        item(key = "files_cache_card") {
            FilesAndCacheCard(
                state = state,
                onRequestClearAllChats = onRequestClearAllChats,
                onClearAttachmentCache = onClearAttachmentCache,
                onChangeDownloadLocation = onChangeDownloadLocation,
                onResetDownloadLocation = onResetDownloadLocation,
            )
        }
        item(key = "server_attachments_card") {
            ServerAttachmentsCard(
                state = state,
                onOpenCleanup = onOpenAttachmentCleanupDialog,
                onRetryUsage = onRetryAttachmentUsage,
            )
        }

        item(key = "about_section") { SectionTitle(stringResource(R.string.settings_section_about)) }
        item(key = "about_card") { AboutCard() }
    }

    state.serverEditor?.let { editor ->
        // 仅“已登录且确实改了 origin”才提示会重新认证；同址保存改走「地址未变化」提示。
        val serverChanged = !sameServerOrigin(normalizeServerUrl(editor.input), state.serverBaseUrl)
        ServerEditorDialog(
            editor = editor,
            requiresReauth = state.isAuthenticated && serverChanged,
            onInputChange = onServerInputChange,
            onDismiss = onServerDismiss,
            onSave = onServerSave,
        )
    }

    state.serverSwitchConfirm?.let { confirm ->
        ServerSwitchConfirmDialog(
            confirm = confirm,
            onDismiss = onServerSwitchDismiss,
            onConfirm = onServerSwitchConfirm,
        )
    }

    state.revokeCandidate?.let { device ->
        RevokeDeviceDialog(
            device = device,
            revoking = state.revoking,
            onDismiss = onRevokeDismiss,
            onConfirm = onRevokeConfirm,
        )
    }

    state.purgeCandidate?.let { device ->
        PurgeDeviceDialog(
            device = device,
            purging = state.purging,
            onDismiss = onPurgeDismiss,
            onConfirm = onPurgeConfirm,
        )
    }

    state.renameDialog?.let { dialog ->
        RenameDeviceDialog(
            dialog = dialog,
            onInputChange = onRenameInputChange,
            onDismiss = onRenameDismiss,
            onConfirm = onRenameConfirm,
        )
    }

    if (state.logoutConfirmVisible) {
        LogoutConfirmDialog(
            loggingOut = state.loggingOut,
            onDismiss = onLogoutDismiss,
            onConfirm = onLogoutConfirm,
        )
    }

    state.wipeDialog?.let { dialog ->
        WipeConfirmDialog(
            dialog = dialog,
            onInputChange = onWipeInputChange,
            onDismiss = onWipeDismiss,
            onConfirm = onWipeConfirm,
        )
    }

    state.clearAllChatsDialog?.let { dialog ->
        ClearAllChatsDialog(
            dialog = dialog,
            onDismiss = onClearAllChatsDismiss,
            onConfirm = onClearAllChatsConfirm,
        )
    }

    state.attachmentCleanupDialog?.let { dialog ->
        if (dialog.confirmVisible) {
            AttachmentCleanupConfirmDialog(
                dialog = dialog,
                onDismiss = onDismissAttachmentCleanupConfirm,
                onConfirm = onConfirmAttachmentCleanup,
            )
        } else {
            AttachmentCleanupDialog(
                dialog = dialog,
                onScopeChange = onSelectAttachmentCleanupScope,
                onRetryPreview = onRetryAttachmentCleanupPreview,
                onRequestCleanup = onRequestAttachmentCleanupConfirm,
                onRetryCleanup = onRetryAttachmentCleanup,
                onDismiss = onDismissAttachmentCleanupDialog,
            )
        }
    }

    state.pendingConfirm?.let { confirm ->
        PendingDecisionDialog(
            confirm = confirm,
            onDismiss = onPendingConfirmDismiss,
            onConfirm = onPendingConfirm,
        )
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(top = PodSpacing.x8, bottom = PodSpacing.x2),
    )
}

@Composable
private fun AccountCard(state: SettingsUiState, onOpenProfile: () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(PodSpacing.x16),
            verticalArrangement = Arrangement.spacedBy(PodSpacing.x4),
        ) {
            Text(
                text = stringResource(R.string.settings_account_label),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val account: AccountInfo? = state.account
            if (account == null) {
                Text(
                    text = stringResource(R.string.settings_account_logged_out),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            } else {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onOpenProfile)
                        .heightIn(min = PodSizes.minTouchTarget)
                        .testTag(SemanticIds.SETTINGS_PROFILE_ENTRY),
                ) {
                    AvatarImage(
                        avatar = account.avatar,
                        fallbackName = account.nickname,
                        size = PodSizes.avatarMedium,
                    )
                    Spacer(modifier = Modifier.width(PodSpacing.x12))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = account.nickname,
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = stringResource(R.string.settings_account_id, account.accountId),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text(
                        text = stringResource(R.string.settings_profile_entry),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            val currentDeviceLabel = state.currentDevice?.name ?: state.currentDeviceId
                ?: stringResource(R.string.settings_value_none)
            Text(
                text = stringResource(R.string.settings_current_device, currentDeviceLabel),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

@Composable
private fun PendingRequestsCard(
    state: SettingsUiState,
    onRefresh: () -> Unit,
    onApprove: (PendingRequest) -> Unit,
    onReject: (PendingRequest) -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(PodSpacing.x16)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(R.string.settings_pending_title),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                if (state.pendingRequests.isNotEmpty()) {
                    Tag(
                        text = state.pendingRequests.size.toString(),
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                }
                Spacer(modifier = Modifier.weight(1f))
                if (state.pendingLoading && state.pendingRequests.isNotEmpty()) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(PodSizes.iconMedium),
                        strokeWidth = PodSpacing.x2,
                    )
                }
            }
            Text(
                text = stringResource(R.string.settings_pending_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            state.pendingError?.let { message ->
                Spacer(modifier = Modifier.height(PodSpacing.x8))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = message.asString(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.weight(1f),
                    )
                    if (state.pendingErrorRetryable) {
                        TextButton(
                            onClick = onRefresh,
                            modifier = Modifier.heightIn(min = PodSizes.minTouchTarget),
                        ) {
                            Text(stringResource(R.string.settings_retry))
                        }
                    }
                }
            }
            when {
                state.account == null -> Text(
                    text = stringResource(R.string.settings_pending_login_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                state.pendingLoading && state.pendingRequests.isEmpty() -> {
                    Spacer(modifier = Modifier.height(PodSpacing.x8))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(PodSizes.iconMedium),
                            strokeWidth = PodSpacing.x2,
                        )
                        Spacer(modifier = Modifier.width(PodSpacing.x8))
                        Text(
                            text = stringResource(R.string.settings_pending_loading),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                state.pendingRequests.isEmpty() && state.pendingError == null -> {
                    Spacer(modifier = Modifier.height(PodSpacing.x8))
                    Text(
                        text = stringResource(R.string.settings_pending_empty),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = stringResource(R.string.settings_pending_refresh_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                else -> state.pendingRequests.forEach { request ->
                    PendingRequestRow(
                        request = request,
                        action = state.pendingAction,
                        refreshing = state.pendingLoading,
                        onApprove = { onApprove(request) },
                        onReject = { onReject(request) },
                    )
                }
            }
        }
    }
}

/**
 * 单条待批准请求：设备名（缺失兜底）、平台、roles、状态、有效期、**完整指纹**（等宽突出、
 * 不截断不重排）与批准/拒绝按钮。
 *
 * 任意批准/拒绝进行中时所有按钮禁用（防重复）；当前行按钮文案切到「批准中…」/「拒绝中…」。
 */
@Composable
private fun PendingRequestRow(
    request: PendingRequest,
    action: PendingActionState?,
    refreshing: Boolean,
    onApprove: () -> Unit,
    onReject: () -> Unit,
) {
    // 任何批准/拒绝进行中、或列表正在刷新时禁用按钮（防重复 / 防基于过期列表操作）。
    val busy = action != null || refreshing
    val inFlight = action?.takeIf { it.requestId == request.requestId }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = PodSpacing.x12),
    ) {
        Text(
            text = pendingDisplayName(request),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(modifier = Modifier.height(PodSpacing.x4))
        PendingDeviceDetails(request = request, showExpiry = true)
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.End,
            modifier = Modifier.fillMaxWidth(),
        ) {
            TextButton(
                onClick = onReject,
                enabled = !busy,
                colors = ButtonDefaults.textButtonColors(
                    contentColor = MaterialTheme.colorScheme.error,
                ),
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget),
            ) {
                Text(
                    stringResource(
                        if (inFlight?.decision == PendingDecision.REJECT) {
                            R.string.settings_pending_rejecting
                        } else {
                            R.string.settings_pending_reject
                        },
                    ),
                )
            }
            Spacer(modifier = Modifier.width(PodSpacing.x4))
            Button(
                onClick = onApprove,
                enabled = !busy,
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget),
            ) {
                Text(
                    stringResource(
                        if (inFlight?.decision == PendingDecision.APPROVE) {
                            R.string.settings_pending_approving
                        } else {
                            R.string.settings_pending_approve
                        },
                    ),
                )
            }
        }
    }
}

/**
 * 待批准请求的设备信息块（列表行与确认弹窗共用）：平台、roles、状态、可选有效期、
 * 完整指纹面板。指纹原样展示（不截断/不重排），等宽字体 + 独立底色突出。
 */
@Composable
private fun PendingDeviceDetails(
    request: PendingRequest,
    showExpiry: Boolean,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(PodSpacing.x2),
    ) {
        Text(
            text = stringResource(
                R.string.settings_pending_platform,
                pendingPlatformLabel(request.platform),
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = stringResource(
                R.string.settings_pending_roles,
                pendingRolesValue(request.roles),
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = stringResource(
                R.string.settings_pending_state,
                pendingStateLabel(request.state),
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (showExpiry && request.expiresAt > 0L) {
            Text(
                text = stringResource(
                    R.string.settings_pending_expires,
                    formatExpiryTime(request.expiresAt),
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(modifier = Modifier.height(PodSpacing.x4))
        PendingFingerprintPanel(fingerprint = request.fingerprint)
    }
}

/** 完整指纹展示面板：等宽字体 + 明显底色；`softWrap` 允许窄屏/大字号换行，绝不截断。 */
@Composable
private fun PendingFingerprintPanel(fingerprint: String, modifier: Modifier = Modifier) {
    Surface(
        shape = RoundedCornerShape(PodCorners.bubble),
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(PodSpacing.x12)) {
            Text(
                text = stringResource(R.string.settings_pending_fingerprint_label),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(PodSpacing.x4))
            Text(
                text = fingerprint,
                style = MaterialTheme.typography.titleMedium.copy(
                    fontFamily = FontFamily.Monospace,
                    letterSpacing = PodTypeScale.trackingTight,
                ),
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

/** 待批准请求设备名：缺失/空白兜底为「未命名设备」，其余原样展示。 */
@Composable
private fun pendingDisplayName(request: PendingRequest): String =
    PlatformLabels.deviceDisplayName(request.deviceName).asString()

/** 平台可读名：已知平台走资源；null/空白走「未知平台」；未知取值原样兜底。 */
@Composable
private fun pendingPlatformLabel(platform: String?): String =
    PlatformLabels.platformLabel(platform).asString()

/** roles 展示值：原样协议角色（app/harness），用资源分隔符连接；空列表走「未声明」。 */
@Composable
private fun pendingRolesValue(roles: List<String>): String {
    val normalized = roles.map { it.trim() }.filter { it.isNotEmpty() }
    if (normalized.isEmpty()) return stringResource(R.string.settings_pending_roles_empty)
    val separator = stringResource(R.string.settings_pending_role_separator)
    return normalized.joinToString(separator)
}

/** 请求状态文案：`pending` 走「等待批准」，其它取值原样兜底（不因服务端新增状态而崩溃）。 */
@Composable
private fun pendingStateLabel(state: String): String {
    val trimmed = state.trim()
    return when (DeviceRequestState.fromWire(trimmed)) {
        DeviceRequestState.PENDING -> stringResource(R.string.settings_pending_state_pending)
        else -> stringResource(R.string.settings_pending_state_unknown, trimmed)
    }
}

@Composable
private fun DevicesCard(
    state: SettingsUiState,
    onRefresh: () -> Unit,
    onRequestRevoke: (DeviceInfo) -> Unit,
    onRequestPurge: (DeviceInfo) -> Unit,
    onRequestRename: (DeviceInfo) -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(PodSpacing.x16)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(R.string.settings_devices_title),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(modifier = Modifier.weight(1f))
                if (state.devicesLoading) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(PodSizes.iconMedium),
                        strokeWidth = PodSpacing.x2,
                    )
                } else {
                    TextButton(
                        onClick = onRefresh,
                        enabled = state.account != null,
                        modifier = Modifier.heightIn(min = PodSizes.minTouchTarget),
                    ) {
                        Text(stringResource(R.string.settings_refresh))
                    }
                }
            }
            Text(
                text = stringResource(R.string.settings_devices_revoke_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            state.devicesError?.let { message ->
                Spacer(modifier = Modifier.height(PodSpacing.x8))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = message.asString(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.weight(1f),
                    )
                    if (state.devicesErrorRetryable) {
                        TextButton(
                            onClick = onRefresh,
                            modifier = Modifier.heightIn(min = PodSizes.minTouchTarget),
                        ) {
                            Text(stringResource(R.string.settings_retry))
                        }
                    }
                }
            }
            if (state.account == null) {
                Text(
                    text = stringResource(R.string.settings_devices_login_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else if (state.devices.isEmpty() && !state.devicesLoading &&
                state.devicesError == null
            ) {
                Text(
                    text = stringResource(R.string.settings_devices_empty),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            state.devices.forEach { device ->
                DeviceRow(
                    device = device,
                    revoking = state.revoking,
                    purging = state.purging,
                    onRevoke = { onRequestRevoke(device) },
                    onPurge = { onRequestPurge(device) },
                    onRename = { onRequestRename(device) },
                )
            }
        }
    }
}

@Composable
private fun DeviceRow(
    device: DeviceInfo,
    revoking: Boolean,
    purging: Boolean,
    onRevoke: () -> Unit,
    onPurge: () -> Unit,
    onRename: () -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = PodSpacing.x10),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = device.name,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (device.current) {
                    Tag(
                        text = stringResource(R.string.settings_device_tag_current),
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                }
                if (device.revokedAt != null) {
                    Tag(
                        text = stringResource(R.string.settings_device_tag_revoked),
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    )
                }
            }
            val platform = device.platform
                ?: stringResource(R.string.settings_device_unknown_platform)
            val lastSeen = formatDeviceTime(device.lastSeenAt)
            Text(
                text = stringResource(
                    R.string.settings_device_platform_fingerprint,
                    platform,
                    device.fingerprint,
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = stringResource(R.string.settings_device_last_seen, lastSeen),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        when {
            // 重命名唯一入口：仅当前设备自己的行（未吊销）提供；其它行一律没有。
            device.current && device.revokedAt == null -> TextButton(
                onClick = onRename,
                enabled = !revoking && !purging,
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget),
            ) {
                Text(stringResource(R.string.settings_device_rename))
            }
            !device.current && device.revokedAt == null -> TextButton(
                onClick = onRevoke,
                enabled = !revoking && !purging,
                colors = ButtonDefaults.textButtonColors(
                    contentColor = MaterialTheme.colorScheme.error,
                ),
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget),
            ) {
                Text(stringResource(R.string.settings_device_revoke))
            }
            !device.current && device.revokedAt != null -> TextButton(
                onClick = onPurge,
                enabled = !purging && !revoking,
                colors = ButtonDefaults.textButtonColors(
                    contentColor = MaterialTheme.colorScheme.error,
                ),
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget),
            ) {
                Text(
                    stringResource(
                        if (purging) {
                            R.string.settings_device_purging
                        } else {
                            R.string.settings_device_purge
                        },
                    ),
                )
            }
        }
    }
}

@Composable
private fun Tag(text: String, containerColor: Color, contentColor: Color) {
    Surface(
        shape = MaterialTheme.shapes.small,
        color = containerColor,
        modifier = Modifier.padding(start = PodSpacing.x6),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = contentColor,
            modifier = Modifier.padding(horizontal = PodSpacing.x6, vertical = PodSpacing.x2),
        )
    }
}

@Composable
private fun AccountActions(
    state: SettingsUiState,
    onRequestLogout: () -> Unit,
    onOpenWipe: () -> Unit,
) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(PodSpacing.x8),
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth(),
    ) {
        TextButton(
            onClick = onRequestLogout,
            enabled = state.isAuthenticated && !state.loggingOut,
            modifier = Modifier.heightIn(min = PodSizes.minTouchTarget).testTag(SemanticIds.SETTINGS_LOGOUT),
        ) {
            Text(stringResource(R.string.settings_logout))
        }
        TextButton(
            onClick = onOpenWipe,
            colors = ButtonDefaults.textButtonColors(
                contentColor = MaterialTheme.colorScheme.error,
            ),
            modifier = Modifier.heightIn(min = PodSizes.minTouchTarget).testTag(SemanticIds.SETTINGS_WIPE),
        ) {
            Text(stringResource(R.string.settings_wipe))
        }
    }
}

@Composable
private fun ServerCard(state: SettingsUiState, onOpenServerEditor: () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(PodSpacing.x16),
            verticalArrangement = Arrangement.spacedBy(PodSpacing.x4),
        ) {
            Text(
                text = stringResource(R.string.settings_section_server),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            val displayUrl = if (state.serverBaseUrl.isBlank()) {
                stringResource(R.string.settings_server_unset)
            } else {
                state.serverBaseUrl
            }
            Text(
                text = displayUrl,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (state.isAuthenticated) {
                Text(
                    text = stringResource(R.string.settings_server_switch_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            TextButton(
                onClick = onOpenServerEditor,
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget),
            ) {
                Text(stringResource(R.string.settings_server_edit))
            }
        }
    }
}

/**
 * 「通知」分节：消息通知开关 + 仅进程存活可靠说明 + 系统未授权提示/去系统设置 + 发送测试通知。
 *
 * 开关值 = App 级偏好（默认 true）；系统权限状态来自 [SettingsUiState.notificationsSystemEnabled]。
 * 开启且需要 Android 13+ 运行时权限时，由 `SettingsRoute` 先请求权限（拒绝则回到关闭并提示）。
 */
@Composable
private fun NotificationsCard(
    state: SettingsUiState,
    onToggle: (Boolean) -> Unit,
    onOpenSystemSettings: () -> Unit,
    onSendTest: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(PodSpacing.x16),
            verticalArrangement = Arrangement.spacedBy(PodSpacing.x4),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.settings_notifications_switch),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = stringResource(R.string.settings_notifications_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(modifier = Modifier.width(PodSpacing.x8))
                Switch(
                    checked = state.notificationsEnabled,
                    onCheckedChange = onToggle,
                    modifier = Modifier.heightIn(min = PodSizes.minTouchTarget),
                )
            }
            if (!state.notificationsSystemEnabled) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = stringResource(R.string.settings_notifications_system_disabled),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        onClick = onOpenSystemSettings,
                        modifier = Modifier.heightIn(min = PodSizes.minTouchTarget),
                    ) {
                        Text(stringResource(R.string.settings_notifications_open_system))
                    }
                }
            }
            TextButton(
                onClick = onSendTest,
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget),
            ) {
                Text(stringResource(R.string.settings_notifications_test))
            }
        }
    }
}

@Composable
private fun AppearanceCard(darkTheme: Boolean) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(PodSpacing.x16),
            verticalArrangement = Arrangement.spacedBy(PodSpacing.x4),
        ) {
            Text(
                text = stringResource(R.string.settings_section_appearance),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            val currentTheme = stringResource(
                if (darkTheme) {
                    R.string.settings_appearance_dark
                } else {
                    R.string.settings_appearance_light
                },
            )
            Text(
                text = stringResource(R.string.settings_appearance_follow_system),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = stringResource(R.string.settings_appearance_current, currentTheme),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = stringResource(R.string.settings_appearance_font_size_soon),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * 「文件与缓存」分节：下载位置（默认图片→相册 `Pictures/Pod`、非图片→`下载/Pod`；可 SAF 自定义）
 * + 清空所有聊天记录入口（普通二次确认，不输入数字）。
 *
 * 下载位置是 App 级偏好（不要求登录）；清空聊天记录入口只在已登录、非退出登录中且未打开确认弹窗
 * 时可用，ViewModel 侧有同样的门禁与防重复。
 */
@Composable
private fun FilesAndCacheCard(
    state: SettingsUiState,
    onRequestClearAllChats: () -> Unit,
    onClearAttachmentCache: () -> Unit,
    onChangeDownloadLocation: () -> Unit,
    onResetDownloadLocation: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(PodSpacing.x16),
            verticalArrangement = Arrangement.spacedBy(PodSpacing.x4),
        ) {
            Text(
                text = stringResource(R.string.settings_download_location_title),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            val downloadTreeUri = state.attachmentDownloadTreeUri
            val locationValue = if (downloadTreeUri == null) {
                stringResource(R.string.settings_download_location_default)
            } else {
                val label = AndroidAttachmentDownloadLocation.displayLabel(Uri.parse(downloadTreeUri))
                    ?: stringResource(R.string.settings_download_location_custom_fallback)
                stringResource(R.string.settings_download_location_custom, label)
            }
            Text(
                text = locationValue,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(PodSpacing.x8),
            ) {
                TextButton(
                    onClick = onChangeDownloadLocation,
                    modifier = Modifier.heightIn(min = PodSizes.minTouchTarget),
                ) {
                    Text(stringResource(R.string.settings_download_location_change))
                }
                TextButton(
                    onClick = onResetDownloadLocation,
                    enabled = downloadTreeUri != null,
                    modifier = Modifier.heightIn(min = PodSizes.minTouchTarget),
                ) {
                    Text(stringResource(R.string.settings_download_location_reset))
                }
            }
            Text(
                text = stringResource(R.string.settings_download_location_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(PodSpacing.x8))
            Text(
                text = stringResource(R.string.settings_cache_clear_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            TextButton(
                onClick = onClearAttachmentCache,
                enabled = !state.attachmentCacheClearing,
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget),
            ) {
                Text(
                    stringResource(
                        if (state.attachmentCacheClearing) R.string.settings_cache_clearing
                        else R.string.settings_cache_clear_entry,
                    ),
                )
            }
            Spacer(modifier = Modifier.height(PodSpacing.x8))
            Text(
                text = stringResource(R.string.settings_clear_all_chats_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            TextButton(
                onClick = onRequestClearAllChats,
                enabled = state.isAuthenticated && !state.loggingOut &&
                    state.clearAllChatsDialog == null,
                colors = ButtonDefaults.textButtonColors(
                    contentColor = MaterialTheme.colorScheme.error,
                ),
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget),
            ) {
                Text(stringResource(R.string.settings_clear_all_chats_entry))
            }
        }
    }
}

@Composable
private fun ServerAttachmentsCard(
    state: SettingsUiState,
    onOpenCleanup: () -> Unit,
    onRetryUsage: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(PodSpacing.x16),
            verticalArrangement = Arrangement.spacedBy(PodSpacing.x4),
        ) {
            Text(
                text = stringResource(R.string.settings_attachment_cleanup_title),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            val usage = state.attachmentUsage
            if (usage != null) {
                Text(
                    text = stringResource(
                        R.string.settings_attachment_cleanup_usage,
                        formatAttachmentCleanupBytes(usage.usedBytes),
                        formatAttachmentCleanupBytes(usage.quotaBytes),
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.testTag(SemanticIds.SETTINGS_ATTACHMENT_CLEANUP_USAGE),
                )
            } else if (state.attachmentUsageLoading) {
                Text(
                    text = stringResource(R.string.settings_attachment_cleanup_usage_loading),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Text(
                    text = state.attachmentUsageError?.asString()
                        ?: stringResource(R.string.settings_attachment_cleanup_usage_unavailable),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (usage != null && state.attachmentUsageError != null) {
                Text(
                    text = state.attachmentUsageError.asString(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (state.attachmentUsageError != null) {
                TextButton(
                    onClick = onRetryUsage,
                    enabled = !state.attachmentUsageLoading,
                    modifier = Modifier
                        .heightIn(min = PodSizes.minTouchTarget)
                        .testTag(SemanticIds.SETTINGS_ATTACHMENT_CLEANUP_USAGE_RETRY),
                ) {
                    Text(stringResource(R.string.settings_attachment_cleanup_retry))
                }
            }
            Text(
                text = stringResource(R.string.settings_attachment_cleanup_attached_only_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            TextButton(
                onClick = onOpenCleanup,
                enabled = state.isAuthenticated && !state.loggingOut && state.attachmentCleanupDialog == null,
                modifier = Modifier
                    .heightIn(min = PodSizes.minTouchTarget)
                    .testTag(SemanticIds.SETTINGS_ATTACHMENT_CLEANUP_ENTRY),
            ) {
                Text(stringResource(R.string.settings_attachment_cleanup_entry))
            }
        }
    }
}

/**
 * 「清理服务器附件」主弹窗：loading/error+retry → 下拉选择范围（默认 7 天外）→ count/bytes →
 * 主按钮「清理…」（count=0 禁用）→ 普通二次确认。文案坚持「只清理已发送附件（不含上传中/待发）」；
 * usage 是含 pending 的账号用量，不把它与 buckets 之和画等号，也不在客户端计算日期。
 */
@Composable
private fun AttachmentCleanupDialog(
    dialog: AttachmentCleanupDialogState,
    onScopeChange: (AttachmentCleanupScope) -> Unit,
    onRetryPreview: () -> Unit,
    onRequestCleanup: () -> Unit,
    onRetryCleanup: () -> Unit,
    onDismiss: () -> Unit,
) {
    var scopeExpanded by remember { mutableStateOf(false) }
    val scopeLabel = stringResource(dialog.scope.labelRes())
    val scopeDescription = stringResource(R.string.settings_attachment_cleanup_scope_current, scopeLabel)
    AlertDialog(
        modifier = Modifier.podAccessibilityRoot().testTag(SemanticIds.SETTINGS_ATTACHMENT_CLEANUP_DIALOG),
        onDismissRequest = { if (!dialog.cleaning) onDismiss() },
        title = { Text(stringResource(R.string.settings_attachment_cleanup_dialog_title)) },
        text = {
            Column {
                if (dialog.loading) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(modifier = Modifier.size(PodSizes.iconSmall), strokeWidth = PodSpacing.x2)
                        Spacer(modifier = Modifier.width(PodSpacing.x8))
                        Text(stringResource(R.string.settings_attachment_cleanup_preview_loading))
                    }
                } else if (dialog.preview == null) {
                    dialog.error?.let { errorText ->
                        Text(
                            text = errorText.asString(),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.testTag(SemanticIds.SETTINGS_ATTACHMENT_CLEANUP_ERROR),
                        )
                    }
                    Spacer(modifier = Modifier.height(PodSpacing.x8))
                    TextButton(
                        onClick = onRetryPreview,
                        modifier = Modifier
                            .heightIn(min = PodSizes.minTouchTarget)
                            .testTag(SemanticIds.SETTINGS_ATTACHMENT_CLEANUP_RETRY),
                    ) {
                        Text(stringResource(R.string.settings_attachment_cleanup_retry))
                    }
                } else {
                    Text(
                        text = stringResource(R.string.settings_attachment_cleanup_scope_label),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Box {
                        OutlinedButton(
                            onClick = { scopeExpanded = true },
                            enabled = !dialog.cleaning,
                            modifier = Modifier
                                .heightIn(min = PodSizes.minTouchTarget)
                                .testTag(SemanticIds.SETTINGS_ATTACHMENT_CLEANUP_SCOPE)
                                .semantics { contentDescription = scopeDescription },
                        ) {
                            Text(scopeLabel)
                            Spacer(modifier = Modifier.width(PodSpacing.x8))
                            Text("▾")
                        }
                        DropdownMenu(
                            expanded = scopeExpanded,
                            onDismissRequest = { scopeExpanded = false },
                        ) {
                            AttachmentCleanupScope.entries.forEach { scope ->
                                val label = stringResource(scope.labelRes())
                                DropdownMenuItem(
                                    text = { Text(if (scope == dialog.scope) "$label ✓" else label) },
                                    onClick = {
                                        scopeExpanded = false
                                        onScopeChange(scope)
                                    },
                                    enabled = !dialog.cleaning,
                                    modifier = Modifier.testTag(
                                        SemanticIds.settingsAttachmentCleanupScope(scope.wire),
                                    ),
                                )
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(PodSpacing.x8))
                    Text(
                        text = stringResource(
                            R.string.settings_attachment_cleanup_summary,
                            dialog.selectedFileCount,
                            formatAttachmentCleanupBytes(dialog.selectedBytes),
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.testTag(SemanticIds.SETTINGS_ATTACHMENT_CLEANUP_SUMMARY),
                    )
                    Spacer(modifier = Modifier.height(PodSpacing.x4))
                    Text(
                        text = stringResource(R.string.settings_attachment_cleanup_attached_only_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    dialog.error?.let { errorText ->
                        Spacer(modifier = Modifier.height(PodSpacing.x8))
                        Text(
                            text = errorText.asString(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.testTag(SemanticIds.SETTINGS_ATTACHMENT_CLEANUP_ERROR),
                        )
                        TextButton(
                            onClick = onRetryCleanup,
                            enabled = !dialog.cleaning,
                            modifier = Modifier
                                .heightIn(min = PodSizes.minTouchTarget)
                                .testTag(SemanticIds.SETTINGS_ATTACHMENT_CLEANUP_RETRY),
                        ) {
                            Text(stringResource(R.string.settings_attachment_cleanup_retry))
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (dialog.preview != null && !dialog.loading) {
                TextButton(
                    onClick = onRequestCleanup,
                    enabled = dialog.canRequestCleanup,
                    modifier = Modifier
                        .heightIn(min = PodSizes.minTouchTarget)
                        .testTag(SemanticIds.SETTINGS_ATTACHMENT_CLEANUP_SUBMIT),
                ) {
                    Text(
                        stringResource(
                            if (dialog.cleaning) R.string.settings_attachment_cleanup_cleaning
                            else R.string.settings_attachment_cleanup_action,
                        ),
                    )
                }
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                enabled = !dialog.cleaning,
                modifier = Modifier
                    .heightIn(min = PodSizes.minTouchTarget)
                    .testTag(SemanticIds.SETTINGS_ATTACHMENT_CLEANUP_CANCEL),
            ) {
                Text(stringResource(R.string.settings_attachment_cleanup_cancel))
            }
        },
    )
}

/** 普通二次确认（非输入确认码）：显示 preview 的 count/bytes；确认/取消均在提交中禁用防双击。 */
@Composable
private fun AttachmentCleanupConfirmDialog(
    dialog: AttachmentCleanupDialogState,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        modifier = Modifier.podAccessibilityRoot(),
        onDismissRequest = { if (!dialog.cleaning) onDismiss() },
        title = { Text(stringResource(R.string.settings_attachment_cleanup_confirm_title)) },
        text = {
            Column {
                Text(
                    text = stringResource(
                        R.string.settings_attachment_cleanup_confirm_message,
                        dialog.selectedFileCount,
                        formatAttachmentCleanupBytes(dialog.selectedBytes),
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(modifier = Modifier.height(PodSpacing.x4))
                Text(
                    text = stringResource(R.string.settings_attachment_cleanup_attached_only_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                enabled = !dialog.cleaning,
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                modifier = Modifier
                    .heightIn(min = PodSizes.minTouchTarget)
                    .testTag(SemanticIds.SETTINGS_ATTACHMENT_CLEANUP_CONFIRM),
            ) {
                Text(
                    stringResource(
                        if (dialog.cleaning) R.string.settings_attachment_cleanup_cleaning
                        else R.string.settings_attachment_cleanup_confirm_action,
                    ),
                )
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                enabled = !dialog.cleaning,
                modifier = Modifier
                    .heightIn(min = PodSizes.minTouchTarget)
                    .testTag(SemanticIds.SETTINGS_ATTACHMENT_CLEANUP_CONFIRM_CANCEL),
            ) {
                Text(stringResource(R.string.settings_attachment_cleanup_cancel))
            }
        },
    )
}

@Composable
private fun AboutCard() {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(PodSpacing.x16),
            verticalArrangement = Arrangement.spacedBy(PodSpacing.x6),
        ) {
            Text(
                text = stringResource(R.string.settings_section_about),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            AboutRow(
                label = stringResource(R.string.settings_about_version),
                value = BuildConfig.VERSION_NAME,
            )
            AboutRow(
                label = stringResource(R.string.settings_about_protocol_version),
                value = BuildConfig.PROTOCOL_VERSION.toString(),
            )
            AboutRow(
                label = stringResource(R.string.settings_about_build_info),
                value = stringResource(R.string.settings_about_build_info_placeholder),
            )
            AboutRow(
                label = stringResource(R.string.settings_about_licenses),
                value = stringResource(R.string.settings_about_licenses_placeholder),
            )
        }
    }
}

@Composable
private fun AboutRow(label: String, value: String) {
    Row(verticalAlignment = Alignment.Top) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(PodSizes.aboutLabelWidth),
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun ErrorBanner(message: UiMessage, onDismiss: () -> Unit) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(
                start = PodSpacing.x16,
                end = PodSpacing.x8,
                top = PodSpacing.x4,
                bottom = PodSpacing.x4,
            ),
        ) {
            Text(
                text = message.asString(),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.weight(1f),
            )
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget),
            ) {
                Text(stringResource(R.string.settings_banner_dismiss))
            }
        }
    }
}

/** 成功/提示横幅（非错误色，如「已批准设备：X」）；一次性，可手动关闭。 */
@Composable
private fun NoticeBanner(message: UiMessage, onDismiss: () -> Unit) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(
                start = PodSpacing.x16,
                end = PodSpacing.x8,
                top = PodSpacing.x4,
                bottom = PodSpacing.x4,
            ),
        ) {
            Text(
                text = message.asString(),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.weight(1f),
            )
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget),
            ) {
                Text(stringResource(R.string.settings_banner_dismiss))
            }
        }
    }
}

@Composable
private fun ServerEditorDialog(
    editor: ServerEditorState,
    requiresReauth: Boolean,
    onInputChange: (String) -> Unit,
    onDismiss: () -> Unit,
    onSave: () -> Unit,
) {
    AlertDialog(
            modifier = Modifier.podAccessibilityRoot(),
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.settings_server_edit)) },
        text = {
            Column {
                OutlinedTextField(
                    value = editor.input,
                    onValueChange = onInputChange,
                    label = { Text(stringResource(R.string.settings_server_address_label)) },
                    placeholder = {
                        Text(stringResource(R.string.settings_server_address_placeholder))
                    },
                    singleLine = true,
                    enabled = !editor.saving,
                    isError = editor.error != null,
                    supportingText = {
                        if (requiresReauth) {
                            Text(stringResource(R.string.settings_server_reauth_hint))
                        } else {
                            Text(stringResource(R.string.settings_server_scheme_hint))
                        }
                    },
                    modifier = Modifier.fillMaxWidth().testTag(SemanticIds.SETTINGS_SERVER_EDIT_INPUT),
                )
                editor.error?.let { errorText ->
                    Text(
                        text = errorText.asString(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = onSave,
                enabled = !editor.saving,
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget).testTag(SemanticIds.SETTINGS_SERVER_EDIT_CONFIRM),
            ) {
                Text(
                    stringResource(
                        if (editor.saving) R.string.settings_saving else R.string.settings_save,
                    ),
                )
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                enabled = !editor.saving,
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget).testTag(SemanticIds.SETTINGS_SERVER_EDIT_CANCEL),
            ) {
                Text(stringResource(R.string.settings_cancel))
            }
        },
    )
}

@Composable
private fun RevokeDeviceDialog(
    device: DeviceInfo,
    revoking: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
            modifier = Modifier.podAccessibilityRoot(),
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.settings_revoke_dialog_title)) },
        text = {
            Text(
                text = stringResource(R.string.settings_revoke_dialog_message, device.name),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
        },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                enabled = !revoking,
                colors = ButtonDefaults.textButtonColors(
                    contentColor = MaterialTheme.colorScheme.error,
                ),
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget).testTag(SemanticIds.SETTINGS_REVOKE_CONFIRM),
            ) {
                Text(
                    stringResource(
                        if (revoking) {
                            R.string.settings_device_revoking
                        } else {
                            R.string.settings_device_revoke
                        },
                    ),
                )
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                enabled = !revoking,
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget).testTag(SemanticIds.SETTINGS_REVOKE_CANCEL),
            ) {
                Text(stringResource(R.string.settings_cancel))
            }
        },
    )
}

/**
 * 删除已吊销设备的普通二次确认（不输入数字；危险色确认按钮，不默认聚焦）。
 *
 * 文案明确：永久删除该设备的记录与凭证、历史消息保留、当前设备不可删除。
 */
@Composable
private fun PurgeDeviceDialog(
    device: DeviceInfo,
    purging: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
            modifier = Modifier.podAccessibilityRoot(),
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.settings_purge_dialog_title)) },
        text = {
            Text(
                text = stringResource(R.string.settings_purge_dialog_message, device.name),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
        },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                enabled = !purging,
                colors = ButtonDefaults.textButtonColors(
                    contentColor = MaterialTheme.colorScheme.error,
                ),
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget).testTag(SemanticIds.SETTINGS_PURGE_CONFIRM),
            ) {
                Text(
                    stringResource(
                        if (purging) {
                            R.string.settings_device_purging
                        } else {
                            R.string.settings_device_purge
                        },
                    ),
                )
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                enabled = !purging,
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget).testTag(SemanticIds.SETTINGS_PURGE_CANCEL),
            ) {
                Text(stringResource(R.string.settings_cancel))
            }
        },
    )
}

/**
 * 重命名当前设备弹窗（唯一改名入口：信任设备列表里仅当前设备自己的行提供「重命名」）。
 *
 * 预填当前设备名、单行输入；本地校验（trim 非空、1–32 字符、无控制字符）与服务端错误
 * 都显示在弹窗内；保存中禁用输入与按钮；取消不调用 core。
 */
@Composable
private fun RenameDeviceDialog(
    dialog: DeviceRenameState,
    onInputChange: (String) -> Unit,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val trimmedLength = dialog.input.trim().let { it.codePointCount(0, it.length) }
    AlertDialog(
            modifier = Modifier.podAccessibilityRoot(),
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.settings_rename_dialog_title)) },
        text = {
            Column {
                Text(
                    text = stringResource(R.string.settings_rename_dialog_message),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.height(PodSpacing.x8))
                OutlinedTextField(
                    value = dialog.input,
                    onValueChange = onInputChange,
                    label = { Text(stringResource(R.string.settings_rename_field_label)) },
                    singleLine = true,
                    enabled = !dialog.saving,
                    isError = dialog.error != null,
                    supportingText = {
                        Text(
                            stringResource(
                                R.string.settings_rename_name_counter,
                                trimmedLength,
                                DeviceNameRules.MAX_NAME_CHARS,
                            ),
                        )
                    },
                    modifier = Modifier.fillMaxWidth().testTag(SemanticIds.SETTINGS_RENAME_INPUT),
                )
                dialog.error?.let { errorText ->
                    Text(
                        text = errorText.asString(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                enabled = !dialog.saving,
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget).testTag(SemanticIds.SETTINGS_RENAME_CONFIRM),
            ) {
                Text(
                    stringResource(
                        if (dialog.saving) R.string.settings_saving else R.string.settings_save,
                    ),
                )
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                enabled = !dialog.saving,
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget).testTag(SemanticIds.SETTINGS_RENAME_CANCEL),
            ) {
                Text(stringResource(R.string.settings_cancel))
            }
        },
    )
}

@Composable
private fun LogoutConfirmDialog(
    loggingOut: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
            modifier = Modifier.podAccessibilityRoot(),
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.settings_logout)) },
        text = {
            Text(
                text = stringResource(R.string.settings_logout_dialog_message),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
        },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                enabled = !loggingOut,
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget).testTag(SemanticIds.SETTINGS_LOGOUT_CONFIRM),
            ) {
                Text(
                    stringResource(
                        if (loggingOut) R.string.settings_logging_out else R.string.settings_logout,
                    ),
                )
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                enabled = !loggingOut,
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget).testTag(SemanticIds.SETTINGS_LOGOUT_CANCEL),
            ) {
                Text(stringResource(R.string.settings_cancel))
            }
        },
    )
}

@Composable
private fun WipeConfirmDialog(
    dialog: WipeDialogState,
    onInputChange: (String) -> Unit,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
            modifier = Modifier.podAccessibilityRoot(),
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.settings_wipe)) },
        text = {
            Column {
                Text(
                    text = stringResource(R.string.settings_wipe_dialog_message),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
                Spacer(modifier = Modifier.height(PodSpacing.x8))
                Text(
                    text = stringResource(R.string.settings_wipe_dialog_input_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.height(PodSpacing.x4))
                Text(
                    text = dialog.challenge,
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(modifier = Modifier.height(PodSpacing.x8))
                OutlinedTextField(
                    value = dialog.input,
                    onValueChange = onInputChange,
                    label = { Text(stringResource(R.string.settings_wipe_dialog_input_label)) },
                    singleLine = true,
                    enabled = !dialog.wiping,
                    isError = dialog.error != null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    supportingText = {
                        Text(
                            stringResource(
                                R.string.settings_wipe_dialog_progress,
                                dialog.input.length,
                            ),
                        )
                    },
                    modifier = Modifier.fillMaxWidth().testTag(SemanticIds.SETTINGS_WIPE_INPUT),
                )
                dialog.error?.let { errorText ->
                    Text(
                        text = errorText.asString(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                enabled = dialog.confirmed && !dialog.wiping,
                colors = ButtonDefaults.textButtonColors(
                    contentColor = MaterialTheme.colorScheme.error,
                ),
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget).testTag(SemanticIds.SETTINGS_WIPE_CONFIRM),
            ) {
                Text(
                    stringResource(
                        if (dialog.wiping) R.string.settings_wiping else R.string.settings_wipe,
                    ),
                )
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                enabled = !dialog.wiping,
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget).testTag(SemanticIds.SETTINGS_WIPE_CANCEL),
            ) {
                Text(stringResource(R.string.settings_cancel))
            }
        },
    )
}

/**
 * 「清空所有聊天记录」普通二次确认弹窗（不输入数字；与清空本机数据的 6 位确认码流程无关）。
 *
 * 确认按钮危险色；清空中禁用确认/取消并切到「清空中…」。取快照/清空失败时保留弹窗并在
 * 正文下方显示映射后的错误，按钮恢复可点以允许重试。
 */
@Composable
private fun ClearAllChatsDialog(
    dialog: ClearAllChatsDialogState,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
            modifier = Modifier.podAccessibilityRoot(),
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.settings_clear_all_chats_dialog_title)) },
        text = {
            Column {
                Text(
                    text = stringResource(R.string.settings_clear_all_chats_dialog_message),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(modifier = Modifier.height(PodSpacing.x4))
                Text(
                    text = stringResource(R.string.settings_clear_all_chats_dialog_irreversible),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
                dialog.error?.let { errorText ->
                    Spacer(modifier = Modifier.height(PodSpacing.x8))
                    Text(
                        text = errorText.asString(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                enabled = !dialog.clearing,
                colors = ButtonDefaults.textButtonColors(
                    contentColor = MaterialTheme.colorScheme.error,
                ),
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget).testTag(SemanticIds.SETTINGS_CLEAR_CHATS_CONFIRM),
            ) {
                Text(
                    stringResource(
                        if (dialog.clearing) {
                            R.string.settings_clear_all_chats_clearing
                        } else {
                            R.string.settings_clear_all_chats_confirm
                        },
                    ),
                )
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                enabled = !dialog.clearing,
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget).testTag(SemanticIds.SETTINGS_CLEAR_CHATS_CANCEL),
            ) {
                Text(stringResource(R.string.settings_cancel))
            }
        },
    )
}

/**
 * 批准/拒绝待批准请求的二次确认弹窗。
 *
 * 展示设备名、平台、roles 与**完整 16 位指纹**（等宽突出），并再次提示核对指纹；
 * 确认按钮文案分别为「批准」/「拒绝」，取消不调用 core。
 */
@Composable
private fun PendingDecisionDialog(
    confirm: PendingConfirmState,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val isApprove = confirm.decision == PendingDecision.APPROVE
    val request = confirm.request
    AlertDialog(
            modifier = Modifier.podAccessibilityRoot(),
        onDismissRequest = onDismiss,
        title = {
            Text(
                stringResource(
                    if (isApprove) {
                        R.string.settings_pending_confirm_approve_title
                    } else {
                        R.string.settings_pending_confirm_reject_title
                    },
                ),
            )
        },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    text = stringResource(
                        if (isApprove) {
                            R.string.settings_pending_confirm_approve_message
                        } else {
                            R.string.settings_pending_confirm_reject_message
                        },
                        pendingDisplayName(request),
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(modifier = Modifier.height(PodSpacing.x12))
                PendingDeviceDetails(request = request, showExpiry = false)
                Spacer(modifier = Modifier.height(PodSpacing.x8))
                Text(
                    text = stringResource(R.string.settings_pending_confirm_security_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                colors = if (isApprove) {
                    ButtonDefaults.textButtonColors()
                } else {
                    ButtonDefaults.textButtonColors(
                        contentColor = MaterialTheme.colorScheme.error,
                    )
                },
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget).testTag(SemanticIds.SETTINGS_PENDING_CONFIRM),
            ) {
                Text(
                    stringResource(
                        if (isApprove) {
                            R.string.settings_pending_approve
                        } else {
                            R.string.settings_pending_reject
                        },
                    ),
                )
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget).testTag(SemanticIds.SETTINGS_PENDING_CANCEL),
            ) {
                Text(stringResource(R.string.settings_cancel))
            }
        },
    )
}

/**
 * 异址切换服务器的二次确认弹窗（EX-3）：展示 from → to 与“切换后需重新登录/其它账号先清空本机数据”；
 * 取消不调用 core、不登出；切换中禁用按钮防重复。
 */
@Composable
private fun ServerSwitchConfirmDialog(
    confirm: ServerSwitchConfirmState,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val fromDisplay = confirm.fromUrl.ifBlank { stringResource(R.string.settings_server_unset) }
    AlertDialog(
            modifier = Modifier.podAccessibilityRoot(),
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.settings_server_switch_confirm_title)) },
        text = {
            Text(
                text = stringResource(
                    R.string.settings_server_switch_confirm_message,
                    fromDisplay,
                    confirm.toUrl,
                ),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
        },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                enabled = !confirm.saving,
                colors = ButtonDefaults.textButtonColors(
                    contentColor = MaterialTheme.colorScheme.error,
                ),
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget).testTag(SemanticIds.SETTINGS_SERVER_SWITCH_CONFIRM),
            ) {
                Text(
                    stringResource(
                        if (confirm.saving) {
                            R.string.settings_server_switching
                        } else {
                            R.string.settings_server_switch_confirm_action
                        },
                    ),
                )
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                enabled = !confirm.saving,
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget).testTag(SemanticIds.SETTINGS_SERVER_SWITCH_CANCEL),
            ) {
                Text(stringResource(R.string.settings_cancel))
            }
        },
    )
}
