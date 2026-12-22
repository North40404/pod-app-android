package com.pod.app.feature.profile

import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.pod.app.R
import com.pod.app.bridge.PodCoreClient
import com.pod.app.ui.accessibility.SemanticIds
import com.pod.app.ui.accessibility.podAccessibilityRoot
import com.pod.app.ui.components.AvatarImage
import com.pod.app.ui.text.UiMessage
import com.pod.app.ui.text.asString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 资料页入口：设置页「用户资料」与联系人列表「我」行都进入这里。 */
@Composable
fun ProfileRoute(
    podCore: PodCoreClient,
    openEpoch: Int,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val viewModel: ProfileViewModel = viewModel(factory = ProfileViewModel.factory(podCore))
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    LaunchedEffect(openEpoch) { viewModel.onOpen(openEpoch) }

    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var cropBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var loadingAvatar by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) {
            scope.launch {
                loadingAvatar = true
                val decoded = withContext(Dispatchers.IO) {
                    AvatarImageCodec.decodePicked(context.contentResolver, uri)
                }
                loadingAvatar = false
                if (decoded == null) {
                    viewModel.onAvatarPickFailed()
                } else {
                    cropBitmap = decoded
                }
            }
        }
    }

    ProfileScreenContent(
        state = state,
        loadingAvatar = loadingAvatar,
        onBack = onBack,
        onNicknameChange = viewModel::onNicknameChange,
        onPickAvatar = {
            if (!loadingAvatar && !state.saving) {
                picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            }
        },
        onClearAvatar = viewModel::onClearAvatar,
        onSave = viewModel::save,
        onDismissBanner = viewModel::dismissBanner,
        onDismissNotice = viewModel::dismissNotice,
        modifier = modifier,
    )

    cropBitmap?.let { bitmap ->
        AvatarCropDialog(
            bitmap = bitmap,
            onDismiss = { cropBitmap = null },
            onCropped = { dataUrl ->
                viewModel.onAvatarDraft(dataUrl)
                cropBitmap = null
            },
            onEncodeFailed = {
                cropBitmap = null
                viewModel.onAvatarEncodeFailed()
            },
        )
    }
}

@Composable
private fun ProfileScreenContent(
    state: ProfileUiState,
    loadingAvatar: Boolean,
    onBack: () -> Unit,
    onNicknameChange: (String) -> Unit,
    onPickAvatar: () -> Unit,
    onClearAvatar: () -> Unit,
    onSave: () -> Unit,
    onDismissBanner: () -> Unit,
    onDismissNotice: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.fillMaxSize().podAccessibilityRoot(),
        color = MaterialTheme.colorScheme.background,
    ) {
        Column(modifier = Modifier.fillMaxSize().testTag(SemanticIds.PROFILE_SCREEN)) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = onBack, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.profile_action_back))
                }
                Text(
                    text = stringResource(R.string.profile_title),
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onBackground,
                )
            }
            val account = state.account
            if (account == null) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        text = stringResource(R.string.profile_no_account),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        AvatarImage(
                            avatar = state.avatar,
                            fallbackName = account.nickname,
                            size = 112.dp,
                            contentDescription = stringResource(R.string.profile_avatar_description),
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(
                                onClick = onPickAvatar,
                                enabled = !state.saving && !loadingAvatar,
                                modifier = Modifier.heightIn(min = 48.dp)
                                    .testTag(SemanticIds.PROFILE_AVATAR_CHANGE),
                            ) {
                                Text(
                                    stringResource(
                                        if (loadingAvatar) R.string.profile_avatar_processing
                                        else R.string.profile_change_avatar,
                                    ),
                                )
                            }
                            TextButton(
                                onClick = onClearAvatar,
                                enabled = state.avatar != null && !state.saving,
                                modifier = Modifier.heightIn(min = 48.dp)
                                    .testTag(SemanticIds.PROFILE_AVATAR_CLEAR),
                            ) { Text(stringResource(R.string.profile_clear_avatar)) }
                        }
                    }

                    state.banner?.let { message ->
                        ProfileFeedbackBanner(
                            message = message,
                            isError = true,
                            onDismiss = onDismissBanner,
                        )
                    }
                    state.notice?.let { message ->
                        ProfileFeedbackBanner(
                            message = message,
                            isError = false,
                            onDismiss = onDismissNotice,
                        )
                    }

                    OutlinedTextField(
                        value = state.nicknameInput,
                        onValueChange = onNicknameChange,
                        enabled = !state.saving,
                        singleLine = true,
                        isError = state.nicknameError != null,
                        label = { Text(stringResource(R.string.profile_nickname_label)) },
                        supportingText = {
                            val error = state.nicknameError
                            if (error != null) {
                                Text(error.asString())
                            } else {
                                Text(
                                    stringResource(
                                        R.string.profile_nickname_counter,
                                        state.nicknameInput.codePointCount(0, state.nicknameInput.length),
                                        ProfileRules.MAX_NICKNAME_CHARS,
                                    ),
                                )
                            }
                        },
                        modifier = Modifier.fillMaxWidth().testTag(SemanticIds.PROFILE_NICKNAME_INPUT),
                    )

                    OutlinedTextField(
                        value = account.accountId,
                        onValueChange = {},
                        readOnly = true,
                        singleLine = true,
                        label = { Text(stringResource(R.string.profile_account_id_label)) },
                        supportingText = { Text(stringResource(R.string.profile_account_id_hint)) },
                        modifier = Modifier.fillMaxWidth().testTag(SemanticIds.PROFILE_ACCOUNT_ID),
                    )

                    Button(
                        onClick = onSave,
                        enabled = state.canSave,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .testTag(SemanticIds.PROFILE_SAVE),
                    ) {
                        Text(
                            stringResource(
                                if (state.saving) R.string.profile_saving else R.string.profile_save,
                            ),
                        )
                    }
                    Spacer(modifier = Modifier.height(24.dp))
                }
            }
        }
    }
}

@Composable
private fun ProfileFeedbackBanner(
    message: UiMessage,
    isError: Boolean,
    onDismiss: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = if (isError) MaterialTheme.colorScheme.errorContainer
        else MaterialTheme.colorScheme.secondaryContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = message.asString(),
                style = MaterialTheme.typography.bodyMedium,
                color = if (isError) MaterialTheme.colorScheme.onErrorContainer
                else MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(R.string.profile_dismiss))
            }
        }
    }
}
