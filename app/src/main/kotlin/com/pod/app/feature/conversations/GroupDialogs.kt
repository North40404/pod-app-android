package com.pod.app.feature.conversations

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import com.pod.app.R
import com.pod.app.ui.accessibility.SemanticIds
import com.pod.app.ui.accessibility.podAccessibilityRoot
import com.pod.app.ui.text.asString
import com.pod.app.ui.theme.PodSizes
import com.pod.app.ui.theme.PodSpacing

/** 群名修改弹窗（owner only）；错误显示在弹窗内，保存中禁用按钮。 */
@Composable
internal fun GroupRenameDialog(
    state: GroupRenameDialogState,
    onNameChange: (String) -> Unit,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        modifier = Modifier.podAccessibilityRoot(),
        onDismissRequest = { if (!state.saving) onDismiss() },
        title = { Text(stringResource(R.string.group_info_rename_dialog_title)) },
        text = {
            Column {
                OutlinedTextField(
                    value = state.name,
                    onValueChange = onNameChange,
                    label = { Text(stringResource(R.string.group_info_rename_input_label)) },
                    singleLine = true,
                    enabled = !state.saving,
                    isError = state.error != null,
                    modifier = Modifier.fillMaxWidth().testTag(SemanticIds.GROUP_INFO_RENAME_INPUT),
                )
                state.error?.let { error ->
                    Spacer(Modifier.height(PodSpacing.x8))
                    Text(
                        text = error.message.asString(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                enabled = !state.saving,
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget).testTag(SemanticIds.GROUP_INFO_RENAME_CONFIRM),
            ) {
                Text(
                    stringResource(
                        if (state.saving) R.string.group_info_rename_saving else R.string.group_info_rename_confirm,
                    ),
                )
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                enabled = !state.saving,
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget).testTag(SemanticIds.GROUP_INFO_RENAME_CANCEL),
            ) { Text(stringResource(R.string.group_info_rename_cancel)) }
        },
    )
}

/** 移除 agent 的普通二次确认；只列被移除者名字，历史保留。 */
@Composable
internal fun GroupRemoveMemberDialog(
    state: GroupRemoveMemberDialogState,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val name = state.member.displayName.ifBlank {
        stringResource(R.string.group_info_member_agent_fallback)
    }
    AlertDialog(
        modifier = Modifier.podAccessibilityRoot(),
        onDismissRequest = { if (!state.removing) onDismiss() },
        title = { Text(stringResource(R.string.group_info_remove_dialog_title)) },
        text = {
            Text(
                text = stringResource(R.string.group_info_remove_dialog_message, name),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
        },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                enabled = !state.removing,
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget).testTag(SemanticIds.GROUP_INFO_REMOVE_CONFIRM),
            ) {
                Text(
                    stringResource(
                        if (state.removing) R.string.group_info_remove_removing else R.string.group_info_remove_confirm,
                    ),
                )
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                enabled = !state.removing,
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget).testTag(SemanticIds.GROUP_INFO_REMOVE_CANCEL),
            ) { Text(stringResource(R.string.group_info_remove_cancel)) }
        },
    )
}

/** 解散群聊二次确认；Chat `…` 菜单和群聊信息页共用（tag 由调用方传）。 */
@Composable
internal fun GroupDissolveConfirmationDialog(
    dissolving: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
    confirmTestTag: String,
    cancelTestTag: String,
) {
    AlertDialog(
        modifier = Modifier.podAccessibilityRoot(),
        onDismissRequest = { if (!dissolving) onDismiss() },
        title = { Text(stringResource(R.string.chat_group_dissolve_dialog_title)) },
        text = {
            Text(
                text = stringResource(R.string.chat_group_dissolve_dialog_message),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
        },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                enabled = !dissolving,
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget).testTag(confirmTestTag),
            ) {
                Text(
                    stringResource(
                        if (dissolving) R.string.group_dissolve_dissolving else R.string.group_dissolve_confirm,
                    ),
                )
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                enabled = !dissolving,
                modifier = Modifier.heightIn(min = PodSizes.minTouchTarget).testTag(cancelTestTag),
            ) { Text(stringResource(R.string.group_dissolve_cancel)) }
        },
    )
}
