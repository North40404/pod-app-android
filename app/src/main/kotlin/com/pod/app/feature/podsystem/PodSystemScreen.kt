package com.pod.app.feature.podsystem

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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pod.app.ui.accessibility.SemanticIds
import com.pod.app.ui.accessibility.podAccessibilityRoot
import com.pod.app.R
import com.pod.app.ui.text.asString
import com.pod.app.ui.theme.PodCorners
import com.pod.app.ui.theme.PodSizes
import com.pod.app.ui.theme.PodSpacing
import com.pod.app.ui.theme.PodTypeScale
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/** 详情页刷新派生过期的节拍（到期后自动把待批准卡片变「已过期」并禁用按钮）。 */
private const val EXPIRY_TICK_MS = 1_000L

/**
 * 顶栏溢出按钮的「更多」图标（自绘竖向三点）：项目没有 material-icons 依赖，
 * 不能用 Icons.Default.MoreVert，也不为此新增依赖。
 */
private val PodSystemMoreIcon: ImageVector by lazy {
    ImageVector.Builder(
        name = "PodSystemMore",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        path(fill = SolidColor(Color.Black)) {
            for (centerY in floatArrayOf(5f, 12f, 19f)) {
                moveTo(10f, centerY)
                arcToRelative(2f, 2f, 0f, false, true, 4f, 0f)
                arcToRelative(2f, 2f, 0f, false, true, -4f, 0f)
                close()
            }
        }
    }.build()
}

/** 当前打开确认弹窗的目标（UI 局部状态；确认后调用 store 的批准/拒绝）。 */
private data class PodSystemConfirmTarget(
    val requestId: String,
    val decision: PodSystemDecision,
)

/**
 * 「Pod系统」详情页（本地合成、只读、普通会话）——**不经过** `ChatViewModel` / core `messages`。
 *
 * - 顶栏：返回 + 专用头像 + 蓝色「Pod系统」标题（+ 只读副标题）；
 *   右侧溢出菜单只有「清空记录」一项（无可清空记录时禁用）→ 普通二次确认 → 仅清本机非待批准历史；
 * - 列表：最新活动在前；每条显示发送者「Pod系统」（官方身份，不是「服务器」）、设备信息、
 *   **完整**指纹（有公钥时为本机重算值）、有效期/终态时间；
 * - 待批准卡片：`[拒绝][批准]` → 二次确认弹窗（再次展示完整指纹与设备信息）→ store 调
 *   `approvePendingRequest`/`rejectPendingRequest`；指纹不一致（公钥重算 ≠ 服务端）时**禁用批准**
 *   并显示警告；过期由 `nowMs` 每秒派生，到期自动禁用按钮；
 * - 非待批准记录：显示 已批准/已拒绝/已过期/已作废/已结束 + 时间；
 * - 无输入框/不可发送：底部固定只读提示；
 * - 打开/停留期间自动 `markRead()`（清未读 + 通知协调器取消 `pod_system` 通知）；
 * - 空线程仍显示「暂无系统通知」。
 *
 * @param store 进程内 Pod系统 store（`PodApp` 创建，`MainShell` 在 `pod_system` 分支传入）。
 * @param onBack 顶栏返回（回到会话列表）。
 */
@Composable
fun PodSystemScreen(
    store: PodSystemStore,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by store.state.collectAsStateWithLifecycle()
    var nowMs by remember(store) { mutableLongStateOf(store.nowMs()) }
    var confirm by remember(store) { mutableStateOf<PodSystemConfirmTarget?>(null) }
    var clearConfirm by remember(store) { mutableStateOf(false) }

    // 过期是派生的：定时推进 nowMs，让待批准卡片到期后自动变「已过期」、禁用批准/拒绝。
    LaunchedEffect(store) {
        while (isActive) {
            delay(EXPIRY_TICK_MS)
            nowMs = store.nowMs()
        }
    }
    // 打开（RESUMED）即已读；停留期间新到的系统活动也会被立即标已读。
    LifecycleResumeEffect(store) {
        store.markRead()
        onPauseOrDispose { }
    }
    LaunchedEffect(state.unreadCount) {
        if (state.unreadCount > 0) store.markRead()
    }

    val clearableCount = state.clearableCount(nowMs)
    Column(modifier = modifier.fillMaxSize()) {
        PodSystemTopBar(
            onBack = onBack,
            canClear = clearableCount > 0,
            onClearRequest = { clearConfirm = true },
        )
        state.notice?.let { notice ->
            PodSystemNoticeBanner(notice = notice, onDismiss = store::dismissNotice)
        }
        if (state.reconciling) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        if (state.entries.isEmpty()) {
            PodSystemEmptyState(
                reconciling = state.reconciling,
                modifier = Modifier.weight(1f).fillMaxWidth(),
            )
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = PodSpacing.x12, vertical = PodSpacing.x12),
                verticalArrangement = Arrangement.spacedBy(PodSpacing.x10),
            ) {
                items(items = state.entries, key = { it.requestId }) { entry ->
                    PodSystemEntryItem(
                        entry = entry,
                        nowMs = nowMs,
                        action = state.action,
                        onApprove = {
                            confirm = PodSystemConfirmTarget(
                                requestId = entry.requestId,
                                decision = PodSystemDecision.APPROVE,
                            )
                        },
                        onReject = {
                            confirm = PodSystemConfirmTarget(
                                requestId = entry.requestId,
                                decision = PodSystemDecision.REJECT,
                            )
                        },
                    )
                }
            }
        }
        PodSystemReadOnlyFooter()
    }

    // 确认弹窗：记录在弹窗期间被处理/过期/进入其它操作时自动收起，避免对失效记录确认。
    val target = confirm
    val activeEntry = target?.let { state.entry(it.requestId) }
        ?.takeIf { it.isPendingNow(nowMs) && state.action == null }
    // 记录在弹窗期间被其它设备处理/过期（或操作已开始）：自动收起确认弹窗（不在构图中改状态）。
    LaunchedEffect(target, activeEntry) {
        if (target != null && activeEntry == null) confirm = null
    }
    if (target != null && activeEntry != null) {
        PodSystemConfirmDialog(
            entry = activeEntry,
            decision = target.decision,
            onDismiss = { confirm = null },
            onConfirm = {
                confirm = null
                when (target.decision) {
                    PodSystemDecision.APPROVE -> store.approve(target.requestId)
                    PodSystemDecision.REJECT -> store.reject(target.requestId)
                }
            },
        )
    }

    // 清空记录：普通二次确认（非数字确认）；确认后只清本机非待批准记录（不联网）。
    LaunchedEffect(state.isAuthenticated) {
        if (!state.isAuthenticated) clearConfirm = false
    }
    if (clearConfirm && state.isAuthenticated) {
        PodSystemClearHistoryDialog(
            clearableCount = clearableCount,
            onDismiss = { clearConfirm = false },
            onConfirm = {
                clearConfirm = false
                store.clearHistory()
            },
        )
    }
}

@Composable
private fun PodSystemTopBar(
    onBack: () -> Unit,
    canClear: Boolean,
    onClearRequest: () -> Unit,
) {
    var menuExpanded by remember { mutableStateOf(false) }
    Surface(color = MaterialTheme.colorScheme.surface, tonalElevation = PodSpacing.x1) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = PodSizes.topBarMinHeight)
                .padding(start = PodSpacing.x4, end = PodSpacing.x4),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(
                onClick = onBack,
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget),
            ) {
                Text(stringResource(R.string.pod_system_action_back))
            }
            Spacer(Modifier.width(PodSpacing.x4))
            PodSystemAvatar(size = PodSizes.avatarMedium)
            Spacer(Modifier.width(PodSpacing.x8))
            Column(Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.pod_system_title),
                    style = MaterialTheme.typography.titleMedium,
                    // 「Pod系统」显式链接蓝（不是主题紫色 primary）。
                    color = PodSystemColors.accent(),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = stringResource(R.string.pod_system_subtitle),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Box {
                IconButton(
                    onClick = { menuExpanded = true },
                    modifier = Modifier.heightIn(min = PodSizes.minTouchTarget),
                ) {
                    Icon(
                        imageVector = PodSystemMoreIcon,
                        contentDescription = stringResource(R.string.pod_system_action_more),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                DropdownMenu(
                    expanded = menuExpanded,
                    onDismissRequest = { menuExpanded = false },
                ) {
                    // 溢出菜单只有「清空记录」一项；没有可清空的记录时禁用。
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.pod_system_action_clear_history)) },
                        onClick = {
                            menuExpanded = false
                            onClearRequest()
                        },
                        enabled = canClear,
                        modifier = Modifier.heightIn(min = PodSizes.minTouchTarget),
                    )
                }
            }
        }
    }
}

@Composable
private fun PodSystemEmptyState(reconciling: Boolean, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.padding(horizontal = PodSpacing.x32),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        PodSystemAvatar(size = PodSizes.avatarLarge)
        Spacer(Modifier.height(PodSpacing.x12))
        Text(
            text = stringResource(R.string.pod_system_empty_title),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(PodSpacing.x8))
        Text(
            text = stringResource(R.string.pod_system_empty_hint),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        if (reconciling) {
            Spacer(Modifier.height(PodSpacing.x12))
            Text(
                text = stringResource(R.string.pod_system_loading),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }
}

/** 只读底部提示（**没有**输入框/发送按钮：Pod系统 不可回复）。 */
@Composable
private fun PodSystemReadOnlyFooter() {
    Surface(color = MaterialTheme.colorScheme.surface, tonalElevation = PodSpacing.x1) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = PodSpacing.x16, vertical = PodSpacing.x12),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.pod_system_readonly_footer),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun PodSystemNoticeBanner(notice: PodSystemNotice, onDismiss: () -> Unit) {
    val isError = notice.kind == PodSystemNoticeKind.ERROR
    val containerColor = if (isError) {
        MaterialTheme.colorScheme.errorContainer
    } else {
        MaterialTheme.colorScheme.surfaceVariant
    }
    val contentColor = if (isError) {
        MaterialTheme.colorScheme.onErrorContainer
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(color = containerColor, modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    start = PodSpacing.x16,
                    end = PodSpacing.x8,
                    top = PodSpacing.x2,
                    bottom = PodSpacing.x2,
                ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = notice.message.asString(),
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodySmall,
                color = contentColor,
            )
            TextButton(onClick = onDismiss) {
                Text(
                    text = stringResource(R.string.pod_system_action_dismiss),
                    style = MaterialTheme.typography.labelMedium,
                )
            }
        }
    }
}

/**
 * 一条系统记录：发送者行（Pod系统 官方头像+蓝字+时间）+ 可操作卡片。
 *
 * 待批准：完整设备信息 + 指纹核对 + `[拒绝][批准]`（mismatch 禁用批准；操作中全部禁用）；
 * 终态：显示状态 + 时间（已批准/已拒绝/已过期/已作废/已结束）。
 */
@Composable
private fun PodSystemEntryItem(
    entry: PodSystemEntry,
    nowMs: Long,
    action: PodSystemAction?,
    onApprove: () -> Unit,
    onReject: () -> Unit,
) {
    val pending = entry.isPendingNow(nowMs)
    val check = entry.fingerprintCheck
    val inFlight = action?.takeIf { it.requestId == entry.requestId }
    val busy = action != null
    val activityTime = PodSystemCopy.formatTime(entry.activityAt)

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = PodSpacing.x4, vertical = PodSpacing.x4),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            PodSystemAvatar(size = PodSizes.avatarSmall)
            Spacer(Modifier.width(PodSpacing.x8))
            Text(
                // 官方身份固定叫「Pod系统」，绝不显示「服务器」。
                text = stringResource(R.string.pod_system_sender),
                style = MaterialTheme.typography.titleSmall,
                color = PodSystemColors.accent(),
            )
            Spacer(Modifier.weight(1f))
            if (activityTime.isNotEmpty()) {
                Text(
                    text = activityTime,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Spacer(Modifier.height(PodSpacing.x4))
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(PodCorners.bubble),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(PodSpacing.x14),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = entry.displayName,
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.width(PodSpacing.x8))
                    PodSystemStateChip(entry = entry, nowMs = nowMs)
                }
                Spacer(Modifier.height(PodSpacing.x8))
                PodSystemEntryDetails(entry = entry, showExpiry = true)
                if (pending) {
                    Spacer(Modifier.height(PodSpacing.x8))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically,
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
                                    if (inFlight?.decision == PodSystemDecision.REJECT) {
                                        R.string.pod_system_action_rejecting
                                    } else {
                                        R.string.pod_system_action_reject
                                    },
                                ),
                            )
                        }
                        Spacer(Modifier.width(PodSpacing.x4))
                        Button(
                            onClick = onApprove,
                            // 指纹不一致（或公钥非法）→ 禁止批准；其它操作进行中/过期也禁用。
                            enabled = !busy && check.canApprove,
                            modifier = Modifier.heightIn(min = PodSizes.minTouchTarget),
                        ) {
                            Text(
                                stringResource(
                                    if (inFlight?.decision == PodSystemDecision.APPROVE) {
                                        R.string.pod_system_action_approving
                                    } else {
                                        R.string.pod_system_action_approve
                                    },
                                ),
                            )
                        }
                    }
                } else {
                    Spacer(Modifier.height(PodSpacing.x8))
                    val stateText = PodSystemCopy.stateLabel(entry, nowMs).asString()
                    val timeText = activityTime.ifEmpty {
                        stringResource(R.string.pod_system_value_missing)
                    }
                    Text(
                        text = stringResource(R.string.pod_system_state_updated_at, stateText, timeText),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun PodSystemStateChip(entry: PodSystemEntry, nowMs: Long) {
    val pending = entry.isPendingNow(nowMs)
    val accent = PodSystemColors.accent()
    val containerColor = if (pending) {
        accent.copy(alpha = 0.14f)
    } else {
        MaterialTheme.colorScheme.surfaceVariant
    }
    val contentColor = if (pending) accent else MaterialTheme.colorScheme.onSurfaceVariant
    Surface(
        shape = RoundedCornerShape(PodSpacing.x8),
        color = containerColor,
    ) {
        Text(
            text = PodSystemCopy.stateLabel(entry, nowMs).asString(),
            modifier = Modifier.padding(horizontal = PodSpacing.x8, vertical = PodSpacing.x2),
            style = MaterialTheme.typography.labelSmall,
            color = contentColor,
        )
    }
}

/**
 * 卡片/确认弹窗共用的设备信息块：设备名外的 platform/roles/deviceId/有效期 +
 * 完整指纹面板 + 核对结果提示。
 */
@Composable
private fun PodSystemEntryDetails(
    entry: PodSystemEntry,
    showExpiry: Boolean,
) {
    val check = entry.fingerprintCheck
    Column(verticalArrangement = Arrangement.spacedBy(PodSpacing.x2)) {
        PodSystemDetailRow(
            label = stringResource(R.string.pod_system_field_platform),
            value = PodSystemCopy.platformLabel(entry.platform).asString(),
        )
        PodSystemDetailRow(
            label = stringResource(R.string.pod_system_field_roles),
            value = PodSystemCopy.rolesValue(
                entry.roles,
                stringResource(R.string.pod_system_roles_separator),
            ) ?: stringResource(R.string.pod_system_roles_empty),
        )
        PodSystemDetailRow(
            label = stringResource(R.string.pod_system_field_device_id),
            value = entry.deviceId.trim().ifEmpty { stringResource(R.string.pod_system_value_missing) },
            monospace = true,
        )
        if (showExpiry && entry.expiresAt > 0L) {
            PodSystemDetailRow(
                label = stringResource(R.string.pod_system_field_expires_at),
                value = PodSystemCopy.formatTime(entry.expiresAt).ifEmpty {
                    stringResource(R.string.pod_system_value_missing)
                },
            )
        }
        Spacer(Modifier.height(PodSpacing.x6))
        PodSystemFingerprintPanel(entry = entry, check = check)
        when (check.status) {
            FingerprintStatus.VERIFIED -> Text(
                text = stringResource(R.string.pod_system_fingerprint_verified),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            FingerprintStatus.MISMATCH -> Text(
                text = stringResource(R.string.pod_system_fingerprint_mismatch),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
            FingerprintStatus.UNAVAILABLE -> Text(
                text = stringResource(R.string.pod_system_fingerprint_unavailable),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun PodSystemDetailRow(
    label: String,
    value: String,
    monospace: Boolean = false,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = PodSpacing.x1),
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            text = label,
            modifier = Modifier.width(PodSizes.aboutLabelWidth),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = value,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodySmall.copy(
                fontFamily = if (monospace) FontFamily.Monospace else FontFamily.Default,
            ),
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

/**
 * 完整指纹面板（等宽、可换行、不截断）：
 * - 有公钥 → 显示**本机重算**的 16 位 hex 分组（`xxxx-xxxx-xxxx-xxxx`）；
 * - 无公钥 → 显示服务端指纹并明确标注「指纹（服务端）」；
 * - 不一致 → 本机重算值用错误色，并额外列出服务端指纹（见上方提示）。
 */
@Composable
private fun PodSystemFingerprintPanel(entry: PodSystemEntry, check: FingerprintCheck) {
    val showLocal = check.recomputed != null
    val labelRes = if (showLocal) {
        R.string.pod_system_fingerprint_local
    } else {
        R.string.pod_system_fingerprint_server
    }
    val primary = if (showLocal) check.recomputed.orEmpty() else entry.fingerprint
    val missing = stringResource(R.string.pod_system_value_missing)
    Surface(
        shape = RoundedCornerShape(PodCorners.bubble),
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(PodSpacing.x12)) {
            Text(
                text = stringResource(labelRes),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(PodSpacing.x4))
            Text(
                text = DeviceFingerprint.display(primary).ifEmpty { missing },
                // 完整 16 位（分组展示），绝不截断；softWrap 允许窄屏/大字号换行。
                style = MaterialTheme.typography.titleMedium.copy(
                    fontFamily = FontFamily.Monospace,
                    letterSpacing = PodTypeScale.trackingTight,
                ),
                color = if (check.status == FingerprintStatus.MISMATCH) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
            )
            if (check.status == FingerprintStatus.MISMATCH && showLocal) {
                Spacer(Modifier.height(PodSpacing.x4))
                Text(
                    text = stringResource(
                        R.string.pod_system_fingerprint_server_value,
                        DeviceFingerprint.display(entry.fingerprint).ifEmpty { missing },
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

/**
 * 批准/拒绝二次确认弹窗：复用卡片同一份设备信息 + 完整指纹（本机重算/服务端）+ 核对提示；
 * 确认后由调用方调 store 的批准/拒绝（不在这里直接调 core）。
 * 指纹不一致时「批准」确认按钮禁用（可拒绝）；取消不调用 core。
 */
@Composable
private fun PodSystemConfirmDialog(
    entry: PodSystemEntry,
    decision: PodSystemDecision,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val isApprove = decision == PodSystemDecision.APPROVE
    val check = entry.fingerprintCheck
    AlertDialog(
            modifier = Modifier.podAccessibilityRoot(),
        onDismissRequest = onDismiss,
        title = {
            Text(
                stringResource(
                    if (isApprove) {
                        R.string.pod_system_confirm_approve_title
                    } else {
                        R.string.pod_system_confirm_reject_title
                    },
                ),
            )
        },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    text = stringResource(
                        if (isApprove) {
                            R.string.pod_system_confirm_approve_message
                        } else {
                            R.string.pod_system_confirm_reject_message
                        },
                        entry.displayName,
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.height(PodSpacing.x12))
                PodSystemEntryDetails(entry = entry, showExpiry = true)
                Spacer(Modifier.height(PodSpacing.x8))
                Text(
                    text = stringResource(R.string.pod_system_confirm_security_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                enabled = !isApprove || check.canApprove,
                colors = if (isApprove) {
                    ButtonDefaults.textButtonColors()
                } else {
                    ButtonDefaults.textButtonColors(
                        contentColor = MaterialTheme.colorScheme.error,
                    )
                },
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget).testTag(SemanticIds.POD_SYSTEM_PENDING_CONFIRM),
            ) {
                Text(
                    stringResource(
                        if (isApprove) {
                            R.string.pod_system_action_approve
                        } else {
                            R.string.pod_system_action_reject
                        },
                    ),
                )
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget).testTag(SemanticIds.POD_SYSTEM_PENDING_CANCEL),
            ) {
                Text(stringResource(R.string.pod_system_action_cancel))
            }
        },
    )
}

/**
 * 「清空记录」普通二次确认（不是 6 位数字确认）：只清本机已处理/已过期等非待批准记录，
 * 仍待批准的请求保留，不影响服务端；确认后由调用方调 `store.clearHistory()`。
 */
@Composable
private fun PodSystemClearHistoryDialog(
    clearableCount: Int,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
            modifier = Modifier.podAccessibilityRoot(),
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.pod_system_confirm_clear_title)) },
        text = {
            Text(
                text = stringResource(R.string.pod_system_confirm_clear_message, clearableCount),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
        },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                enabled = clearableCount > 0,
                colors = ButtonDefaults.textButtonColors(
                    contentColor = MaterialTheme.colorScheme.error,
                ),
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget).testTag(SemanticIds.POD_SYSTEM_CLEAR_HISTORY_CONFIRM),
            ) {
                Text(stringResource(R.string.pod_system_action_clear_history))
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget).testTag(SemanticIds.POD_SYSTEM_CLEAR_HISTORY_CANCEL),
            ) {
                Text(stringResource(R.string.pod_system_action_cancel))
            }
        },
    )
}
