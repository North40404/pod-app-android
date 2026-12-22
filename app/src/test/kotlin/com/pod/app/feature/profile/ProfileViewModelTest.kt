package com.pod.app.feature.profile

import com.pod.app.bridge.CoreFailure
import com.pod.app.bridge.FakePodCoreClient
import com.pod.app.bridge.SessionState
import com.pod.app.bridge.TransportKind
import com.pod.app.ui.text.resolveForTest
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class ProfileViewModelTest {
    private lateinit var core: FakePodCoreClient
    private lateinit var scope: CoroutineScope

    private val sampleAvatar: String
        get() = AvatarDataUrl.JPEG_PREFIX + Base64.getEncoder().encodeToString(byteArrayOf(9, 8, 7))

    @BeforeTest
    fun setUp() {
        core = FakePodCoreClient()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    }

    @AfterTest
    fun tearDown() = runBlocking {
        scope.cancel()
        core.stop()
    }

    private suspend fun ProfileViewModel.awaitState(
        predicate: (ProfileUiState) -> Boolean,
    ): ProfileUiState = withTimeout(2_000L) { uiState.first(predicate) }

    @Test
    fun openShowsCurrentAccountReadonlyFieldsAndSaveUpdatesSessionState() = runBlocking {
        core.start()
        val current = (core.sessionState.value as SessionState.Authenticated).account
        val viewModel = ProfileViewModel(core, scope)
        viewModel.onOpen(1)

        val initial = viewModel.uiState.value
        assertEquals(current.nickname, initial.nicknameInput)
        assertEquals(current.avatar, initial.avatar)
        assertEquals(current.accountId, initial.account?.accountId)
        assertFalse(initial.canSave)
        assertFalse(initial.hasChanges)

        viewModel.onNicknameChange("  新昵称  ")
        viewModel.onAvatarDraft(sampleAvatar)
        assertTrue(viewModel.uiState.value.canSave)
        viewModel.save()

        val saved = viewModel.awaitState { !it.saving && it.notice != null }
        assertEquals("新昵称", saved.account?.nickname)
        assertEquals("新昵称", saved.nicknameInput)
        assertEquals(sampleAvatar, saved.avatar)
        assertEquals("资料已保存", saved.notice?.resolveForTest())
        assertFalse(saved.saving)
        assertFalse(saved.hasChanges)
        assertEquals(listOf<Pair<String?, String?>>("新昵称" to sampleAvatar), core.updateProfileCalls)
        assertEquals(saved.account, (core.sessionState.value as SessionState.Authenticated).account)
    }

    @Test
    fun unchangedFieldsAreNotSentAndClearAvatarSendsEmptyString() = runBlocking {
        core.start()
        val viewModel = ProfileViewModel(core, scope)
        viewModel.onOpen(1)
        viewModel.onAvatarDraft(sampleAvatar)
        viewModel.save()
        viewModel.awaitState { !it.saving && it.notice != null }
        assertEquals(1, core.updateProfileCalls.size)

        viewModel.onClearAvatar()
        assertTrue(viewModel.uiState.value.canSave)
        viewModel.onNicknameChange(viewModel.uiState.value.account!!.nickname)
        viewModel.save()
        val cleared = viewModel.awaitState { !it.saving && it.avatar == null && it.notice != null }
        assertNull(cleared.avatar)
        assertEquals(null, core.updateProfileCalls.last().first)
        assertEquals("", core.updateProfileCalls.last().second, "清空头像必须发送空串而不是 null")
        assertEquals(null, (core.sessionState.value as SessionState.Authenticated).account.avatar)
        // 未改动时再次保存不发第二个请求。
        val before = core.updateProfileCalls.size
        viewModel.save()
        assertEquals(before, core.updateProfileCalls.size)
    }

    @Test
    fun localNicknameValidationBlocksRequestAndShowsFieldError() = runBlocking {
        core.start()
        val viewModel = ProfileViewModel(core, scope)
        viewModel.onOpen(1)
        viewModel.onNicknameChange("   ")

        viewModel.save()

        val state = viewModel.uiState.value
        assertEquals("昵称不能为空", state.nicknameError?.resolveForTest())
        assertFalse(state.saving)
        assertTrue(core.updateProfileCalls.isEmpty())
        assertEquals(state.account, (core.sessionState.value as SessionState.Authenticated).account)
    }

    @Test
    fun failedSaveKeepsBaselineAndDraftThenShowsMappedBanner() = runBlocking {
        core.start()
        val before = (core.sessionState.value as SessionState.Authenticated).account
        val viewModel = ProfileViewModel(core, scope)
        viewModel.onOpen(1)
        viewModel.onNicknameChange("未保存昵称")
        core.failNextProfileUpdate = CoreFailure.Transport(TransportKind.CONNECT, "offline", retryable = true)

        viewModel.save()

        val failed = viewModel.awaitState { !it.saving && it.banner != null }
        assertEquals("未保存昵称", failed.nicknameInput)
        assertEquals(before, failed.account)
        assertNull(failed.notice)
        assertEquals("网络连接失败，请检查网络后重试", failed.banner?.resolveForTest())
        assertEquals(before, (core.sessionState.value as SessionState.Authenticated).account)
    }

    @Test
    fun invalidAvatarDraftIsRejectedAndEpochControlsDraftReset() = runBlocking {
        core.start()
        val viewModel = ProfileViewModel(core, scope)
        viewModel.onOpen(1)
        val initial = viewModel.uiState.value

        viewModel.onAvatarDraft("https://not-allowed.example/avatar.png")
        assertEquals("头像数据无效或超过大小限制", viewModel.uiState.value.banner?.resolveForTest())
        assertEquals(initial.avatar, viewModel.uiState.value.avatar)

        viewModel.onNicknameChange("草稿")
        viewModel.onOpen(1)
        assertEquals("草稿", viewModel.uiState.value.nicknameInput, "同 epoch 重组不清草稿")
        viewModel.onOpen(2)
        assertEquals(initial.account?.nickname, viewModel.uiState.value.nicknameInput)
        assertNull(viewModel.uiState.value.notice)
    }
}
