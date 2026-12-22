package com.pod.app.bridge

import com.pod.core.FfiException
import com.pod.core.FfiLoginResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.runBlocking

/** FFI interface 10：updateProfile 的转发、成功回填与失败不改状态。 */
class UniffiPodCoreClientProfileTest {
    private suspend fun failureOf(block: suspend () -> Unit): CoreFailure =
        try {
            block()
            error("expected CoreException")
        } catch (e: CoreException) {
            e.failure
        }

    private suspend fun loginOldProfile(h: ClientHarness): Pair<com.pod.core.FfiAccountInfo, String> {
        val old = ffiAccount(accountId = "acc0000000000", nickname = "旧昵称", avatar = null)
        h.handle.loginPasswordResult = FfiLoginResult.Authenticated(authSession(account = old, deviceId = "d1"))
        val result = h.client.login("acc0000000000", "password")
        check(result is LoginResult.Authenticated)
        return old to "D1"
    }

    @Test
    fun updateProfileForwardsBothFieldsAndUpdatesAuthenticatedAccount() = runBlocking {
        val h = ClientHarness()
        try {
            h.start()
            loginOldProfile(h)
            val avatar = "data:image/jpeg;base64,AAAA"
            val updated = ffiAccount(accountId = "acc0000000000", nickname = "新昵称", avatar = avatar)
            h.handle.updateProfileResult = updated
            h.log.clear()

            val returned = h.client.updateProfile(nickname = "新昵称", avatar = avatar)

            assertEquals("新昵称", returned.nickname)
            assertEquals(avatar, returned.avatar)
            assertEquals("新昵称" to avatar, h.handle.updateProfileCalls.single())
            val state = h.client.sessionState.value
            check(state is SessionState.Authenticated)
            assertEquals(updated.accountId, state.account.accountId)
            assertEquals("新昵称", state.account.nickname)
            assertEquals(avatar, state.account.avatar)
            assertEquals(0, h.log.countOf<CoreEvent.SessionStateChanged>(), "资料更新不是登录/登出事件")
            val cacheField = UniffiPodCoreClient::class.java.getDeclaredField("accountCache")
            cacheField.isAccessible = true
            assertEquals(updated.accountId, (cacheField.get(h.client) as AccountInfo).accountId)
            assertEquals("新昵称", (cacheField.get(h.client) as AccountInfo).nickname)
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun updateProfilePassesNullForUnchangedAndEmptyStringForClear() = runBlocking {
        val h = ClientHarness()
        try {
            h.start()
            loginOldProfile(h)
            h.handle.updateProfileResult = ffiAccount(accountId = "acc0000000000", nickname = "旧昵称", avatar = null)

            h.client.updateProfile(avatar = "")

            assertEquals(null to "", h.handle.updateProfileCalls.single())
        } finally {
            h.client.stop()
            h.close()
        }
    }

    @Test
    fun updateProfileFailureLeavesAccountStateUnchanged() = runBlocking {
        val h = ClientHarness()
        try {
            h.start()
            val (old, _) = loginOldProfile(h)
            h.handle.updateProfileFailure = FfiException.Protocol(
                "invalid_nickname",
                400,
                "bad",
                false,
                null,
            )
            val before = h.client.sessionState.value

            val failure = failureOf { h.client.updateProfile(nickname = "x".repeat(33)) }

            assertEquals(CoreErrorCodes.INVALID_NICKNAME, failure.code)
            assertEquals(before, h.client.sessionState.value)
            val state = h.client.sessionState.value
            check(state is SessionState.Authenticated)
            assertEquals(old.nickname, state.account.nickname)
            assertNull(state.account.avatar)
        } finally {
            h.client.stop()
            h.close()
        }
    }
}
