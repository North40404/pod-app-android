package com.pod.app.feature.moments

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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.pod.app.ui.accessibility.podAccessibilityRoot
import com.pod.app.ui.accessibility.SemanticIds
import com.pod.app.R
import com.pod.app.bridge.Moment
import com.pod.app.bridge.MomentAuthorKind
import com.pod.app.bridge.PodCoreClient
import com.pod.app.ui.text.UiMessage
import com.pod.app.ui.text.asString
import com.pod.app.ui.theme.PodSizes
import com.pod.app.ui.theme.PodSpacing
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val MOMENT_TIME_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofPattern("MM-dd HH:mm")

/** 动态时间展示（本地时区，`MM-dd HH:mm`；1.0 不做相对时间）。 */
private fun formatMomentTime(epochMillis: Long): String =
    MOMENT_TIME_FORMATTER.format(
        Instant.ofEpochMilli(epochMillis).atZone(ZoneId.systemDefault()),
    )

/**
 * 动态页真实入口（由根导航注入进程级 core）。
 *
 * 1.0 动态是本地存储，发布/编辑/删除均在弹窗内完成，不需要额外导航目标。
 */
@Composable
fun MomentsRoute(
    podCore: PodCoreClient,
    modifier: Modifier = Modifier,
) {
    val viewModel: MomentsViewModel = viewModel(factory = MomentsViewModel.factory(podCore))
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    MomentsScreenContent(
        state = state,
        onRefresh = viewModel::refresh,
        onLoadMore = viewModel::loadMore,
        onCreateMoment = { viewModel.openEditor(null) },
        onEditMoment = viewModel::openEditor,
        onDeleteMoment = viewModel::requestDelete,
        onEditorTextChange = viewModel::updateEditorText,
        onEditorDismiss = viewModel::dismissEditor,
        onEditorSave = viewModel::saveEditor,
        onDeleteDismiss = viewModel::dismissDelete,
        onDeleteConfirm = viewModel::confirmDelete,
        onDismissBanner = viewModel::dismissBanner,
        modifier = modifier,
    )
}

@Composable
private fun MomentsScreenContent(
    state: MomentsUiState,
    onRefresh: () -> Unit,
    onLoadMore: () -> Unit,
    onCreateMoment: () -> Unit,
    onEditMoment: (Moment) -> Unit,
    onDeleteMoment: (Moment) -> Unit,
    onEditorTextChange: (String) -> Unit,
    onEditorDismiss: () -> Unit,
    onEditorSave: () -> Unit,
    onDeleteDismiss: () -> Unit,
    onDeleteConfirm: () -> Unit,
    onDismissBanner: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .testTag(SemanticIds.MOMENTS_SCREEN)
            .padding(horizontal = PodSpacing.x16),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = PodSpacing.x16, bottom = PodSpacing.x8),
        ) {
            Text(
                text = stringResource(R.string.moments_title),
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (state.refreshing) {
                Spacer(modifier = Modifier.width(PodSpacing.x12))
                CircularProgressIndicator(
                    modifier = Modifier.size(PodSizes.iconMedium),
                    strokeWidth = PodSpacing.x2,
                )
            }
            Spacer(modifier = Modifier.weight(1f))
            TextButton(
                onClick = onRefresh,
                enabled = !state.isBusy,
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget).testTag(SemanticIds.MOMENTS_REFRESH),
            ) {
                Text(stringResource(R.string.moments_action_refresh))
            }
            Spacer(modifier = Modifier.width(PodSpacing.x4))
            Button(
                onClick = onCreateMoment,
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget).testTag(SemanticIds.MOMENTS_CREATE),
            ) {
                Text(stringResource(R.string.moments_action_publish))
            }
        }

        state.banner?.let { message ->
            ErrorBanner(message = message, onDismiss = onDismissBanner)
        }

        val loadError = state.loadError
        when {
            state.loading -> CenteredLoading(text = stringResource(R.string.moments_loading))
            loadError != null -> CenteredError(
                message = loadError,
                retryable = state.loadErrorRetryable,
                onRetry = onRefresh,
            )
            state.items.isEmpty() -> EmptyMoments(onCreateMoment = onCreateMoment)
            else -> LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    top = PodSpacing.x4,
                    bottom = PodSpacing.x24,
                ),
                verticalArrangement = Arrangement.spacedBy(PodSpacing.x8),
            ) {
                items(state.items, key = { it.momentId }) { moment ->
                    MomentCard(
                        moment = moment,
                        onEdit = { onEditMoment(moment) },
                        onDelete = { onDeleteMoment(moment) },
                    )
                }
                if (state.hasMore || state.loadingMore) {
                    item {
                        Row(
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = PodSpacing.x8),
                        ) {
                            if (state.loadingMore) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(PodSizes.iconLarge),
                                    strokeWidth = PodSpacing.x2,
                                )
                            } else {
                                TextButton(
                                    onClick = onLoadMore,
                                    modifier = Modifier.heightIn(min = PodSizes.minTouchTarget),
                                ) {
                                    Text(stringResource(R.string.moments_action_load_more))
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    state.editor?.let { editor ->
        MomentEditorDialog(
            editor = editor,
            onTextChange = onEditorTextChange,
            onDismiss = onEditorDismiss,
            onSave = onEditorSave,
        )
    }

    state.deleteCandidate?.let { moment ->
        DeleteMomentDialog(
            moment = moment,
            deleting = state.deleting,
            onDismiss = onDeleteDismiss,
            onConfirm = onDeleteConfirm,
        )
    }
}

@Composable
private fun MomentCard(
    moment: Moment,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    val unnamedAuthor = stringResource(R.string.moments_author_unnamed)
    Card(modifier = Modifier.fillMaxWidth().testTag(SemanticIds.momentRow(moment.momentId))) {
        Column(
            modifier = Modifier.padding(
                horizontal = PodSpacing.x12,
                vertical = PodSpacing.x10,
            ),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                AuthorAvatar(moment)
                Spacer(modifier = Modifier.width(PodSpacing.x10))
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = moment.author.name.ifBlank { unnamedAuthor },
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        Spacer(modifier = Modifier.width(PodSpacing.x6))
                        AuthorKindBadge(kind = moment.author.kind)
                    }
                    Text(
                        text = formatMomentTime(moment.createdAt),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(modifier = Modifier.height(PodSpacing.x8))
            Text(
                text = moment.text,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(modifier = Modifier.height(PodSpacing.x4))
            Row(
                horizontalArrangement = Arrangement.End,
                modifier = Modifier.fillMaxWidth(),
            ) {
                TextButton(
                    onClick = onEdit,
                    modifier = Modifier.heightIn(min = PodSizes.minTouchTarget),
                ) {
                    Text(stringResource(R.string.moments_action_edit))
                }
                TextButton(
                    onClick = onDelete,
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = MaterialTheme.colorScheme.error,
                    ),
                    modifier = Modifier.heightIn(min = PodSizes.minTouchTarget),
                ) {
                    Text(stringResource(R.string.moments_action_delete))
                }
            }
        }
    }
}

@Composable
private fun AuthorAvatar(moment: Moment) {
    val fallbackLabel = stringResource(R.string.moments_avatar_fallback)
    val label = moment.author.avatar?.takeIf { it.isNotBlank() }
        ?: moment.author.name.take(1).ifEmpty { fallbackLabel }
    Surface(
        shape = CircleShape,
        color = MaterialTheme.colorScheme.tertiaryContainer,
        modifier = Modifier.size(PodSizes.avatarSmall),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(
                text = label,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onTertiaryContainer,
            )
        }
    }
}

@Composable
private fun AuthorKindBadge(kind: MomentAuthorKind) {
    Surface(
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.secondaryContainer,
    ) {
        Text(
            text = when (kind) {
                MomentAuthorKind.ACCOUNT -> stringResource(R.string.moments_author_kind_account)
                MomentAuthorKind.AGENT -> stringResource(R.string.moments_author_kind_agent)
            },
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSecondaryContainer,
            modifier = Modifier.padding(
                horizontal = PodSpacing.x6,
                vertical = PodSpacing.x2,
            ),
        )
    }
}

@Composable
private fun ErrorBanner(message: UiMessage, onDismiss: () -> Unit) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = PodSpacing.x4),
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
                Text(stringResource(R.string.moments_action_dismiss))
            }
        }
    }
}

@Composable
private fun CenteredLoading(text: String) {
    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        CircularProgressIndicator()
        Spacer(modifier = Modifier.height(PodSpacing.x12))
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun CenteredError(message: UiMessage, retryable: Boolean, onRetry: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = PodSpacing.x24),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = message.asString(),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(PodSpacing.x16))
        if (retryable) {
            Button(
                onClick = onRetry,
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget),
            ) {
                Text(stringResource(R.string.moments_action_retry))
            }
        }
    }
}

@Composable
private fun EmptyMoments(onCreateMoment: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = PodSpacing.x24),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = stringResource(R.string.moments_empty_title),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(modifier = Modifier.height(PodSpacing.x8))
        Text(
            text = stringResource(R.string.moments_empty_description),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(PodSpacing.x16))
        Button(
            onClick = onCreateMoment,
            modifier = Modifier.heightIn(min = PodSizes.minTouchTarget),
        ) {
            Text(stringResource(R.string.moments_action_publish))
        }
    }
}

@Composable
private fun MomentEditorDialog(
    editor: MomentEditorState,
    onTextChange: (String) -> Unit,
    onDismiss: () -> Unit,
    onSave: () -> Unit,
) {
    AlertDialog(
            modifier = Modifier.podAccessibilityRoot(),
        onDismissRequest = onDismiss,
        title = {
            Text(
                stringResource(
                    if (editor.isCreate) {
                        R.string.moments_editor_title_create
                    } else {
                        R.string.moments_editor_title_edit
                    },
                ),
            )
        },
        text = {
            Column {
                OutlinedTextField(
                    value = editor.text,
                    onValueChange = onTextChange,
                    label = { Text(stringResource(R.string.moments_editor_text_label)) },
                    enabled = !editor.saving,
                    isError = editor.isTextTooLong || editor.error != null,
                    minLines = 4,
                    maxLines = 10,
                    supportingText = {
                        Text(
                            stringResource(
                                R.string.moments_editor_text_counter,
                                editor.text.length,
                                MomentsInputRules.MAX_TEXT_CHARS,
                            ),
                        )
                    },
                    modifier = Modifier.fillMaxWidth().testTag(SemanticIds.MOMENTS_EDITOR_INPUT),
                )
                if (editor.isTextTooLong) {
                    Text(
                        text = stringResource(
                            R.string.moments_validation_text_too_long,
                            MomentsInputRules.MAX_TEXT_CHARS,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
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
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget).testTag(SemanticIds.MOMENTS_EDITOR_CONFIRM),
            ) {
                Text(
                    stringResource(
                        if (editor.saving) {
                            R.string.moments_action_saving
                        } else {
                            R.string.moments_action_save
                        },
                    ),
                )
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                enabled = !editor.saving,
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget).testTag(SemanticIds.MOMENTS_EDITOR_CANCEL),
            ) {
                Text(stringResource(R.string.moments_action_cancel))
            }
        },
    )
}

@Composable
private fun DeleteMomentDialog(
    moment: Moment,
    deleting: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
            modifier = Modifier.podAccessibilityRoot(),
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.moments_delete_title)) },
        text = {
            Column {
                Text(
                    text = stringResource(R.string.moments_delete_description),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(modifier = Modifier.height(PodSpacing.x8))
                Text(
                    text = moment.text,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                enabled = !deleting,
                colors = ButtonDefaults.textButtonColors(
                    contentColor = MaterialTheme.colorScheme.error,
                ),
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget).testTag(SemanticIds.MOMENTS_DELETE_CONFIRM),
            ) {
                Text(
                    stringResource(
                        if (deleting) {
                            R.string.moments_action_deleting
                        } else {
                            R.string.moments_action_delete
                        },
                    ),
                )
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                enabled = !deleting,
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget).testTag(SemanticIds.MOMENTS_DELETE_CANCEL),
            ) {
                Text(stringResource(R.string.moments_action_cancel))
            }
        },
    )
}
