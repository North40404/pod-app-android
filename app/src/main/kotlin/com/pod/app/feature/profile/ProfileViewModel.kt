package com.pod.app.feature.profile

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.pod.app.R
import com.pod.app.bridge.AccountInfo
import com.pod.app.bridge.CoreErrorCodes
import com.pod.app.bridge.CoreException
import com.pod.app.bridge.CoreFailure
import com.pod.app.bridge.PodCoreClient
import com.pod.app.bridge.SessionState
import com.pod.app.ui.text.uiText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** 用户资料页 ViewModel：本人昵称/头像草稿、保存状态与账号 ID 投影。 */
class ProfileViewModel(
    private val podCore: PodCoreClient,
    private val scope: CoroutineScope? = null,
) : ViewModel() {
    private val workScope: CoroutineScope get() = scope ?: viewModelScope
    private val _uiState = MutableStateFlow(ProfileUiState())
    val uiState: StateFlow<ProfileUiState> = _uiState.asStateFlow()

    private var lastOpenEpoch: Int = Int.MIN_VALUE

    init {
        // 创建时先放入当前账号，避免页面首帧短暂显示「未登录」；onOpen 仍会按 epoch 正式初始化草稿。
        currentAccount()?.let { account ->
            _uiState.value = ProfileUiState(
                account = account,
                nicknameInput = account.nickname,
                avatar = account.avatar,
            )
        }
        // 会话离开（退出/wipe/换服）后清空草稿，下一次登录不显示旧账号的资料；
        // 同一次打开期间的保存由 updateProfile 的返回值更新。
        workScope.launch {
            podCore.sessionState.collect { session ->
                if (session !is SessionState.Authenticated) {
                    lastOpenEpoch = Int.MIN_VALUE
                    _uiState.value = ProfileUiState()
                }
            }
        }
    }

    /** 每次从入口打开页面调用；同一 epoch 的旋转重组不覆盖未保存草稿。 */
    fun onOpen(epoch: Int) {
        if (epoch == lastOpenEpoch) return
        lastOpenEpoch = epoch
        val account = currentAccount() ?: run {
            _uiState.value = ProfileUiState()
            return
        }
        _uiState.value = ProfileUiState(
            account = account,
            nicknameInput = account.nickname,
            avatar = account.avatar,
        )
    }

    fun onNicknameChange(raw: String) {
        _uiState.update { state ->
            if (state.saving) return@update state
            state.copy(
                nicknameInput = raw.take(ProfileRules.MAX_NICKNAME_INPUT_CHARS),
                nicknameError = null,
                banner = null,
                notice = null,
            )
        }
    }

    /** 裁剪确认后的 JPEG data URL 写入草稿；不在这里联网，点保存才提交。 */
    fun onAvatarDraft(dataUrl: String) {
        if (!AvatarDataUrl.isDataImageUrl(dataUrl) || !ProfileRules.isWithinAvatarLimit(dataUrl)) {
            _uiState.update { it.copy(banner = uiText(R.string.profile_error_invalid_avatar)) }
            return
        }
        _uiState.update { it.copy(avatar = dataUrl, banner = null, notice = null) }
    }

    fun onAvatarPickFailed() {
        _uiState.update { it.copy(banner = uiText(R.string.profile_error_avatar_read_failed)) }
    }

    fun onAvatarEncodeFailed() {
        _uiState.update { it.copy(banner = uiText(R.string.profile_error_avatar_encode_failed)) }
    }

    /** 清空头像只清草稿；点保存后向服务端发送 `avatar=""`。 */
    fun onClearAvatar() {
        _uiState.update { state ->
            if (state.saving) return@update state
            state.copy(avatar = null, banner = null, notice = null)
        }
    }

    fun dismissBanner() {
        _uiState.update { it.copy(banner = null) }
    }

    fun dismissNotice() {
        _uiState.update { it.copy(notice = null) }
    }

    /** 校验昵称 → 只提交发生变化的字段 → 用服务端回填 AccountInfo 更新页面基准。 */
    fun save() {
        val state = _uiState.value
        val account = state.account ?: return
        if (state.saving) return
        val nicknameError = ProfileRules.validateNickname(state.nicknameInput)
        if (nicknameError != null) {
            _uiState.update { it.copy(nicknameError = nicknameError, banner = null, notice = null) }
            return
        }
        val normalized = ProfileRules.normalizeNickname(state.nicknameInput)
        val nicknameArg = normalized.takeIf { it != account.nickname }
        val avatarArg = when {
            state.avatar == account.avatar -> null
            state.avatar == null -> ""
            else -> state.avatar
        }
        if (nicknameArg == null && avatarArg == null) return
        _uiState.update { it.copy(saving = true, nicknameError = null, banner = null, notice = null) }
        workScope.launch {
            try {
                val updated = podCore.updateProfile(nickname = nicknameArg, avatar = avatarArg)
                _uiState.update { current ->
                    current.copy(
                        account = updated,
                        nicknameInput = updated.nickname,
                        avatar = updated.avatar,
                        saving = false,
                        nicknameError = null,
                        banner = null,
                        notice = uiText(R.string.profile_saved),
                    )
                }
            } catch (e: CoreException) {
                val failure = e.failure
                val message = failure.toProfileMessage()
                val fieldError = if (
                    failure is CoreFailure.Protocol && failure.code == CoreErrorCodes.INVALID_NICKNAME
                ) {
                    message
                } else {
                    null
                }
                _uiState.update { current ->
                    current.copy(
                        saving = false,
                        nicknameError = fieldError,
                        banner = if (fieldError == null || message == null) message else null,
                    )
                }
            }
        }
    }

    private fun currentAccount(): AccountInfo? =
        (podCore.sessionState.value as? SessionState.Authenticated)?.account

    companion object {
        fun factory(podCore: PodCoreClient): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    require(modelClass.isAssignableFrom(ProfileViewModel::class.java)) {
                        "Unknown ViewModel class: ${modelClass.name}"
                    }
                    return ProfileViewModel(podCore) as T
                }
            }
    }
}
