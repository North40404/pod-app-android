package com.pod.app.feature.podsystem

import com.pod.app.bridge.CoreErrorCodes
import com.pod.app.bridge.CoreEvent
import com.pod.app.ui.text.resolveForTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield

/**
 * Pod系统 store 单测（Fake PodCoreClient 替身 + InMemory 存储 + 注入时钟）：
 * created/resolved 合并、去重、未读、持久化/重启、pendingRequests 对账、派生过期、
 * 批准/拒绝成功 + stale 对账、登出清内存/账号隔离/wipe 清持久化。
 */
class PodSystemStoreTest {

    private class Fixture(
        initialPending: List<com.pod.app.bridge.PendingRequest> = emptyList(),
        storage: InMemoryPodSystemStorage = InMemoryPodSystemStorage(),
        // 既有用例（enrich 之前写的）不依赖补全计时器：用很长的 debounce 避免真实时间竞态；
        // 补全相关用例显式传 0（同步）或 120ms（验证合并）。
        enrichDebounceMs: Long = 60_000L,
    ) {
        var clock: Long = 1_000_000L
        val client = PodSystemTestClient().apply { pending = initialPending }
        val scope = podSystemTestScope()
        val storage = storage
        val store = PodSystemStore(
            client,
            storage,
            scope,
            now = { clock },
            enrichDebounceMs = enrichDebounceMs,
        )

        suspend fun authenticate(accountId: String = "acc1") {
            client.authenticate(accountId)
            yield()
        }

        suspend fun emit(event: CoreEvent) {
            client.emit(event)
        }

        fun close() {
            store.close()
            scope.cancel()
        }
    }

    // -----------------------------------------------------------------
    // created / resolved / dedupe / unread
    // -----------------------------------------------------------------

    @Test
    fun `created event adds pending entry persists and increments unread`() = runBlocking {
        val f = Fixture()
        try {
            f.authenticate()
            assertTrue(f.store.state.value.isAuthenticated)
            assertEquals(1, f.client.pendingCalls, "Authenticated 后立即用 pendingRequests() 对账")
            assertEquals(0, f.store.state.value.unreadCount)
            assertEquals(0L, f.store.lastActivity)
            assertFalse(f.store.state.value.reconciling)

            val created = deviceRequestEvent(
                requestId = "dr1",
                expiresAt = f.clock + 600_000L,
                serverTime = f.clock,
            )
            f.emit(created)
            var state = f.store.state.value
            assertEquals(1, state.entries.size)
            val e = state.entries.single()
            assertEquals("dr1", e.requestId)
            assertEquals("pending", e.state)
            assertEquals("d3", e.deviceId)
            assertEquals(TEST_PUBKEY_A, e.newDevicePubkey)
            assertEquals(TEST_FP_A, e.fingerprint)
            assertEquals(listOf("app"), e.roles)
            assertEquals(f.clock + 600_000L, e.expiresAt)
            assertEquals(f.clock, e.serverTime)
            assertEquals(f.clock, e.createdAt)
            assertEquals(f.clock, e.updatedAt)
            assertEquals("", e.deviceName)
            assertNull(e.platform)
            assertTrue(e.unread)
            assertEquals("created", e.lastEvent)
            assertEquals(1, state.unreadCount)
            assertEquals(f.clock, f.store.lastActivity)
            assertEquals(FingerprintStatus.VERIFIED, e.fingerprintCheck.status)
            assertTrue(e.isPendingNow(f.clock))

            // 已落盘（含事件才有的公钥）。
            val saved = assertNotNull(f.storage.load("acc1"))
            assertEquals(listOf("dr1"), saved.entries.map { it.requestId })
            assertTrue(saved.entries.single().unread)
            assertEquals(TEST_PUBKEY_A, saved.entries.single().newDevicePubkey)

            // markRead → 未读清零并持久化。
            f.store.markRead()
            state = f.store.state.value
            assertEquals(0, state.unreadCount)
            assertFalse(state.entries.single().unread)
            assertFalse(f.storage.load("acc1")!!.entries.single().unread)

            // 重复 created（同 requestId/event/state）→ 不新增、不 unread++、不动活动时间。
            f.clock += 5_000L
            f.emit(created)
            state = f.store.state.value
            assertEquals(1, state.entries.size)
            assertEquals(0, state.unreadCount)
            assertEquals(1_000_000L, state.entries.single().updatedAt)

            // 第二个请求 created → 新增 + unread++ + 按最近活动倒序。
            f.emit(
                deviceRequestEvent(
                    requestId = "dr2",
                    deviceId = "d4",
                    serverTime = f.clock,
                    expiresAt = f.clock + 600_000L,
                ),
            )
            state = f.store.state.value
            assertEquals(listOf("dr2", "dr1"), state.entries.map { it.requestId })
            assertEquals(1, state.unreadCount)
            assertEquals(f.clock, f.store.lastActivity)
            assertEquals(f.clock, state.entries.first().createdAt)
            assertEquals(2, f.storage.load("acc1")!!.entries.size)
        } finally {
            f.close()
        }
    }

    @Test
    fun `resolved updates terminal without extra unread and late created cannot resurrect`() = runBlocking {
        val f = Fixture()
        try {
            f.authenticate()
            f.emit(deviceRequestEvent(requestId = "dr1", expiresAt = 1_600_000L, serverTime = 1_000_000L))
            assertEquals(1, f.store.state.value.unreadCount)

            f.clock = 1_001_000L
            val resolved = deviceRequestEvent(
                requestId = "dr1",
                event = PodSystemContract.EVENT_RESOLVED,
                state = PodSystemContract.STATE_APPROVED,
                expiresAt = 1_600_000L,
                serverTime = f.clock,
            )
            f.emit(resolved)
            var state = f.store.state.value
            var e = state.entries.single()
            assertEquals("approved", e.state)
            assertEquals("resolved", e.lastEvent)
            assertEquals(f.clock, e.updatedAt)
            assertEquals(f.clock, state.lastActivity)
            assertTrue(e.unread, "created 带来的未读保持到 markRead")
            assertEquals(1, state.unreadCount, "resolved 不额外 unread++")
            assertFalse(e.isPendingNow(f.clock))

            // 重复 resolved（同 state）→ 去重，不改 updatedAt。
            f.clock = 1_002_000L
            f.emit(resolved)
            state = f.store.state.value
            assertEquals(1_001_000L, state.entries.single().updatedAt)

            // markRead → 0；之后重复 created / 迟到的 created 不得复活 pending 或加未读。
            f.store.markRead()
            assertEquals(0, f.store.state.value.unreadCount)
            f.clock = 1_003_000L
            f.emit(deviceRequestEvent(requestId = "dr1", expiresAt = 1_600_000L, serverTime = f.clock))
            state = f.store.state.value
            e = state.entries.single()
            assertEquals("approved", e.state, "已批准终态不被迟到的 created 回退")
            assertEquals(0, state.unreadCount)
            assertEquals(1_001_000L, e.updatedAt)

            // resolved 的另一个终态（rejected）→ 更新终态；已读状态保持 0。
            f.clock = 1_004_000L
            f.emit(
                deviceRequestEvent(
                    requestId = "dr1",
                    event = PodSystemContract.EVENT_RESOLVED,
                    state = PodSystemContract.STATE_REJECTED,
                    expiresAt = 1_600_000L,
                    serverTime = f.clock,
                ),
            )
            state = f.store.state.value
            e = state.entries.single()
            assertEquals("rejected", e.state)
            assertEquals(f.clock, e.updatedAt)
            assertEquals(0, state.unreadCount)

            // 未见过 created 的 resolved：落终态；是一条新的系统活动 → 未读。
            f.clock = 1_005_000L
            f.emit(
                deviceRequestEvent(
                    requestId = "dr9",
                    event = PodSystemContract.EVENT_RESOLVED,
                    state = PodSystemContract.STATE_REJECTED,
                    serverTime = f.clock,
                ),
            )
            state = f.store.state.value
            assertEquals(setOf("dr1", "dr9"), state.entries.map { it.requestId }.toSet())
            val unseen = assertNotNull(state.entry("dr9"))
            assertEquals("rejected", unseen.state)
            assertEquals("resolved", unseen.lastEvent)
            assertTrue(unseen.unread)
            assertEquals(1, state.unreadCount)
            assertEquals(f.clock, state.lastActivity)
        } finally {
            f.close()
        }
    }

    @Test
    fun `unknown event is ignored and unknown state is preserved`() = runBlocking {
        val f = Fixture()
        try {
            f.authenticate()
            // 未知 event：不落库、不改状态。
            f.emit(deviceRequestEvent(requestId = "dr-x", event = "warming", state = "pending", serverTime = f.clock))
            assertTrue(f.store.state.value.entries.isEmpty())
            // 未知 state 原样保留（不崩溃）。
            f.emit(deviceRequestEvent(requestId = "dr-y", state = "brand_new_state", serverTime = f.clock))
            val state = f.store.state.value
            val e = assertNotNull(state.entry("dr-y"))
            assertEquals("brand_new_state", e.state)
            assertTrue(e.unread)
            assertEquals("brand_new_state", e.effectiveState(f.clock + 10_000_000L))
            assertFalse(e.isPendingNow(f.clock))
            // 空 state 的 created 缺省为 pending。
            f.emit(deviceRequestEvent(requestId = "dr-z", state = "", serverTime = f.clock + 5))
            assertEquals("pending", f.store.state.value.entry("dr-z")!!.state)
        } finally {
            f.close()
        }
    }

    // -----------------------------------------------------------------
    // created 后的 deviceName/platform 补全对账（真机反馈：dr20 显示未命名设备）
    // -----------------------------------------------------------------

    @Test
    fun `created triggers pending requests enrichment for device name and platform without clobbering event data`() =
        runBlocking {
            val f = Fixture(enrichDebounceMs = 0L)
            try {
                f.authenticate()
                assertEquals(1, f.client.pendingCalls, "登录对账一次")
                // created 事件只有 deviceId/pubkey 等；deviceName/platform 只在 pending 列表里。
                // 登录时服务端还没有这条 pending；created 到达后才查得到（真机 dr20 → m4-phone / android）。
                f.client.pending = listOf(
                    pendingRequest(
                        requestId = "dr20",
                        deviceId = "d20",
                        deviceName = "m4-phone",
                        platform = "android",
                        fingerprint = TEST_FP_A,
                        roles = listOf("app"),
                        createdAt = 999_000L,
                        expiresAt = 1_600_000L,
                    ),
                )
                val eventTime = f.clock
                f.emit(
                    deviceRequestEvent(
                        requestId = "dr20",
                        deviceId = "d20",
                        serverTime = eventTime,
                        expiresAt = 1_600_000L,
                    ),
                )

                val state = f.store.state.value
                assertEquals(2, f.client.pendingCalls, "created 后应触发一次 pendingRequests() 补全对账")
                val e = assertNotNull(state.entry("dr20"))
                assertEquals("m4-phone", e.deviceName, "deviceName 从 pendingRequests() 补全")
                assertEquals("android", e.platform, "platform 从 pendingRequests() 补全")

                // 事件数据不得被服务端快照覆盖/清掉。
                assertEquals(TEST_PUBKEY_A, e.newDevicePubkey, "pubkey 保留事件值")
                assertEquals(TEST_FP_A, e.fingerprint, "fingerprint 保留事件值")
                assertEquals("pending", e.state, "新建 pending 状态保持")
                assertEquals(listOf("app"), e.roles)
                assertEquals("d20", e.deviceId)
                assertEquals(eventTime, e.createdAt, "createdAt 保留事件首次看到的时间")
                assertEquals(eventTime, e.updatedAt, "补全 name/platform 不是新活动，不改活动时间/排序")
                assertEquals("created", e.lastEvent, "lastEvent 仍是 created，不被对账改写成 reconciled")
                assertTrue(e.unread)
                assertEquals(1, state.unreadCount, "补全对账不额外 unread++")
                assertEquals(eventTime, state.lastActivity)
                assertEquals(FingerprintStatus.VERIFIED, e.fingerprintCheck.status, "补全后仍可本地重算核对")
                assertFalse(state.reconciling, "补全对账不进入登录 reconciling 状态")

                // 持久化也带上补全后的 name/platform，重启后无需再等对账。
                val saved = assertNotNull(f.storage.load("acc1")).entries.single()
                assertEquals("m4-phone", saved.deviceName)
                assertEquals("android", saved.platform)
                assertEquals(TEST_PUBKEY_A, saved.newDevicePubkey)
            } finally {
                f.close()
            }
        }

    @Test
    fun `enrichment does not end freshly created pending when pending list lags`() = runBlocking {
        val f = Fixture(enrichDebounceMs = 0L) // pendingRequests() 暂时返回空（列表尚未收敛）
        try {
            f.authenticate()
            val eventTime = f.clock
            f.emit(deviceRequestEvent(requestId = "dr20", serverTime = eventTime, expiresAt = 1_600_000L))

            val state = f.store.state.value
            assertEquals(2, f.client.pendingCalls, "created 后仍会补全对账一次")
            val e = assertNotNull(state.entry("dr20"))
            assertEquals("pending", e.state, "补全对账（enrichOnly）不得把刚到 created 的 pending 按缺失标 ended")
            assertTrue(e.isPendingNow(f.clock))
            assertEquals("created", e.lastEvent)
            assertEquals(eventTime, e.updatedAt, "不被当缺失而刷新活动时间")
            assertTrue(e.unread)
            assertEquals(1, state.unreadCount)
        } finally {
            f.close()
        }
    }

    @Test
    fun `enrichment does not resurrect resolved state or unread from stale pending snapshot`() = runBlocking {
        val f = Fixture(enrichDebounceMs = 0L)
        try {
            f.authenticate()
            f.client.pending = listOf(
                pendingRequest(
                    requestId = "dr1",
                    deviceId = "d3",
                    deviceName = "m4-phone",
                    platform = "android",
                    expiresAt = 1_600_000L,
                ),
            )
            f.emit(deviceRequestEvent(requestId = "dr1", deviceId = "d3", serverTime = 1_000_000L, expiresAt = 1_600_000L))
            assertEquals("m4-phone", f.store.state.value.entry("dr1")!!.deviceName, "created 后补全 name")

            f.store.markRead()
            assertEquals(0, f.store.state.value.unreadCount)
            // resolved（已批准）到达。
            f.clock = 1_001_000L
            f.emit(
                deviceRequestEvent(
                    requestId = "dr1",
                    event = PodSystemContract.EVENT_RESOLVED,
                    state = PodSystemContract.STATE_APPROVED,
                    serverTime = f.clock,
                    expiresAt = 1_600_000L,
                ),
            )
            assertEquals("approved", f.store.state.value.entry("dr1")!!.state)

            // 另一个 created 触发补全；服务端 pending 快照此时仍陈旧地包含 dr1(pending)（模拟旧快照/延迟）。
            f.client.pending = listOf(
                pendingRequest(
                    requestId = "dr1",
                    deviceId = "d3",
                    deviceName = "m4-phone",
                    platform = "android",
                    expiresAt = 1_600_000L,
                ),
                pendingRequest(
                    requestId = "dr2",
                    deviceId = "d4",
                    deviceName = "Pixel 9",
                    platform = "android",
                    expiresAt = 1_600_000L,
                ),
            )
            f.clock = 1_002_000L
            f.emit(deviceRequestEvent(requestId = "dr2", deviceId = "d4", serverTime = f.clock, expiresAt = 1_600_000L))
            assertEquals(3, f.client.pendingCalls, "login + dr1 补全 + dr2 补全")

            val state = f.store.state.value
            val dr1 = assertNotNull(state.entry("dr1"))
            assertEquals("approved", dr1.state, "enrich 不得把已批准终态回退成 pending（不复活旧事件）")
            assertFalse(dr1.isPendingNow(f.clock))
            assertEquals(1_001_000L, dr1.updatedAt, "已批准终态的活动时间不被补全刷新")
            assertFalse(dr1.unread, "已读后不被补全重新标未读")
            val dr2 = assertNotNull(state.entry("dr2"))
            assertEquals("pending", dr2.state)
            assertEquals("Pixel 9", dr2.deviceName, "新 created 的 dr2 也补全 name")
            assertEquals("android", dr2.platform)
            assertTrue(dr2.unread)
            assertEquals(1, state.unreadCount, "只有新 created 的 dr2 未读；dr1 的已读/终态不被回退")
            assertEquals("created", dr2.lastEvent)
            assertEquals(TEST_PUBKEY_A, dr2.newDevicePubkey, "dr2 的 pubkey 保留")
            assertEquals("resolved", dr1.lastEvent, "已批准终态的 lastEvent 保持 resolved，不被补全改写")
        } finally {
            f.close()
        }
    }

    @Test
    fun `created bursts coalesce into one debounced enrichment fetch`() = runBlocking {
        val f = Fixture(enrichDebounceMs = 120L)
        try {
            f.authenticate()
            assertEquals(1, f.client.pendingCalls)
            f.client.pending = listOf(
                pendingRequest(requestId = "dr1", deviceName = "m4-phone", platform = "android"),
                pendingRequest(requestId = "dr2", deviceName = "Pixel 9", platform = "android"),
            )
            // 同一 debounce 窗口内连续两条 created：只应发起一次补全请求（而不是每事件一次）。
            f.emit(deviceRequestEvent(requestId = "dr1", serverTime = 1_000_000L))
            f.emit(deviceRequestEvent(requestId = "dr2", serverTime = 1_000_000L))
            val enriched = withTimeout(3_000L) {
                f.store.state.first { state ->
                    state.entry("dr1")?.deviceName == "m4-phone" &&
                        state.entry("dr2")?.deviceName == "Pixel 9"
                }
            }
            assertEquals(2, f.client.pendingCalls, "login 1 次 + debounce 合并后的补全 1 次")
            assertTrue(enriched.entry("dr1")!!.unread)
            assertTrue(enriched.entry("dr2")!!.unread)
            assertEquals(2, enriched.unreadCount, "补全只补 name/platform，不改变 unread")
            assertEquals("pending", enriched.entry("dr1")!!.state)
            assertEquals("pending", enriched.entry("dr2")!!.state)
        } finally {
            f.close()
        }
    }

    // -----------------------------------------------------------------
    // 重启 / pendingRequests 对账
    // -----------------------------------------------------------------

    @Test
    fun `authenticated reconciles pending from server and restart preserves read state`() = runBlocking {
        val storage = InMemoryPodSystemStorage()
        val pending = listOf(
            pendingRequest(
                requestId = "dr1",
                deviceName = "iPad Air",
                platform = "ios",
                fingerprint = TEST_FP_A,
                expiresAt = 1_600_000L,
                createdAt = 900_000L,
            ),
        )
        val f = Fixture(initialPending = pending, storage = storage)
        try {
            f.authenticate()
            var state = f.store.state.value
            val e = state.entries.single()
            assertEquals("dr1", e.requestId)
            assertEquals("pending", e.state)
            assertEquals("", e.newDevicePubkey, "PendingRequest 无公钥字段")
            assertEquals("iPad Air", e.deviceName, "重建时合并服务端 deviceName")
            assertEquals("ios", e.platform, "重建时合并服务端 platform")
            assertEquals(TEST_FP_A, e.fingerprint)
            assertEquals(listOf("app"), e.roles)
            assertEquals(900_000L, e.createdAt)
            assertEquals(f.clock, e.updatedAt, "新发现的 pending 以发现时刻作为最近活动")
            assertEquals("reconciled", e.lastEvent)
            assertTrue(e.unread)
            assertEquals(1, state.unreadCount)
            assertEquals(f.clock, state.lastActivity)
            assertEquals(FingerprintStatus.UNAVAILABLE, e.fingerprintCheck.status)
            assertFalse(state.reconciling)
            assertEquals(listOf("dr1"), storage.load("acc1")!!.entries.map { it.requestId })

            f.store.markRead()
            assertEquals(0, f.store.state.value.unreadCount)

            // 「重启」：旧 store 关闭，新 store 复用同一 storage；服务端仍返回同一 pending。
            f.store.close()
            val scope2 = podSystemTestScope()
            val client2 = PodSystemTestClient().apply { this.pending = pending }
            var clock2 = 2_000_000L
            val store2 = PodSystemStore(client2, storage, scope2, now = { clock2 })
            try {
                client2.authenticate("acc1")
                yield()
                val restarted = store2.state.value
                assertEquals(1, restarted.entries.size)
                val e2 = restarted.entries.single()
                assertEquals("pending", e2.state)
                assertEquals("iPad Air", e2.deviceName)
                assertEquals("ios", e2.platform)
                assertEquals(0, restarted.unreadCount, "已读状态持久化：重启后不被重新标未读")
                assertEquals(1_000_000L, e2.updatedAt, "仍在 pending 的旧记录不因对账刷新活动时间")
                assertEquals(900_000L, e2.createdAt)
                assertFalse(restarted.reconciling)
                assertEquals(1, client2.pendingCalls)
            } finally {
                store2.close()
                scope2.cancel()
            }
        } finally {
            f.close()
        }
    }

    @Test
    fun `restart merges server enrichment while preserving event only fields`() = runBlocking {
        val storage = InMemoryPodSystemStorage()
        val f1 = Fixture(storage = storage)
        try {
            f1.authenticate()
            f1.emit(
                deviceRequestEvent(
                    requestId = "dr1",
                    expiresAt = 1_600_000L,
                    serverTime = 1_000_000L,
                ),
            )
            f1.store.markRead()
            assertEquals("created", storage.load("acc1")!!.entries.single().lastEvent)
        } finally {
            f1.close()
        }

        val scope2 = podSystemTestScope()
        val client2 = PodSystemTestClient().apply {
            pending = listOf(
                pendingRequest(
                    requestId = "dr1",
                    deviceName = "iPad Air",
                    platform = "ios",
                    expiresAt = 1_600_000L,
                    createdAt = 900_000L,
                ),
            )
        }
        var clock2 = 2_000_000L
        val store2 = PodSystemStore(client2, storage, scope2, now = { clock2 })
        try {
            client2.authenticate("acc1")
            yield()
            val state = store2.state.value
            val e = state.entries.single()
            assertEquals("dr1", e.requestId)
            assertEquals("pending", e.state)
            assertEquals("iPad Air", e.deviceName)
            assertEquals("ios", e.platform)
            assertEquals(TEST_PUBKEY_A, e.newDevicePubkey, "事件携带的公钥持久化保留")
            assertEquals(TEST_FP_A, e.fingerprint)
            assertEquals(listOf("app"), e.roles)
            assertEquals(1_000_000L, e.createdAt, "createdAt 保持首次看到的时间")
            assertEquals(1_000_000L, e.updatedAt)
            assertEquals(0, state.unreadCount)
            assertEquals(FingerprintStatus.VERIFIED, e.fingerprintCheck.status, "重启后仍能本地重算并核对")
            assertFalse(state.reconciling)

            // 重启后重复的 created：持久化的 seenEvents 仍能去重（不 unread++、不改 lastEvent）。
            client2.emit(
                deviceRequestEvent(
                    requestId = "dr1",
                    expiresAt = 1_600_000L,
                    serverTime = 1_000_000L,
                ),
            )
            yield()
            val after = store2.state.value
            assertEquals(1, after.entries.size)
            assertEquals(0, after.unreadCount)
            assertEquals("created", after.entries.single().lastEvent)
            assertEquals(1_000_000L, after.entries.single().updatedAt)
        } finally {
            store2.close()
            scope2.cancel()
        }
    }

    @Test
    fun `pending missing from server becomes ended or expired and new server pending is added`() = runBlocking {
        val storage = InMemoryPodSystemStorage()
        val f = Fixture(storage = storage)
        try {
            f.authenticate()
            f.emit(deviceRequestEvent(requestId = "dr1", expiresAt = f.clock + 600_000L, serverTime = f.clock))
            f.emit(deviceRequestEvent(requestId = "dr2", expiresAt = f.clock + 1_000L, serverTime = f.clock))
            f.store.markRead()
            assertEquals(2, f.store.state.value.entries.size)

            f.client.signOut()
            yield()
            assertFalse(f.store.state.value.isAuthenticated)
            assertEquals(emptyList(), f.store.state.value.entries)

            f.clock += 2_000L
            f.client.pending = listOf(
                pendingRequest(
                    requestId = "dr3",
                    deviceName = "新手机",
                    platform = "android",
                    expiresAt = f.clock + 600_000L,
                    createdAt = f.clock - 5_000L,
                ),
            )
            f.authenticate()
            val state = f.store.state.value
            assertEquals(setOf("dr1", "dr2", "dr3"), state.entries.map { it.requestId }.toSet())

            val dr1 = assertNotNull(state.entry("dr1"))
            assertEquals("ended", dr1.state, "本地 pending、服务端已无、尚未到期 → 已结束")
            assertEquals("reconciled", dr1.lastEvent)
            assertEquals(f.clock, dr1.updatedAt)
            assertFalse(dr1.unread)

            val dr2 = assertNotNull(state.entry("dr2"))
            assertEquals("expired", dr2.state, "本地 pending、服务端已无、已到期 → 已过期")
            assertEquals("reconciled", dr2.lastEvent)
            assertFalse(dr2.unread)

            val dr3 = assertNotNull(state.entry("dr3"))
            assertEquals("pending", dr3.state)
            assertEquals("新手机", dr3.deviceName)
            assertEquals("android", dr3.platform)
            assertTrue(dr3.unread)
            assertEquals(1, state.unreadCount, "只有新发现的 dr3 未读")
            assertEquals(f.clock, dr3.updatedAt)
            assertEquals(1, state.pendingCount(f.clock), "派生后仍待批准的只有 dr3")
            assertFalse(state.reconciling)
            assertEquals(2, f.client.pendingCalls)
        } finally {
            f.close()
        }
    }

    @Test
    fun `reconcile failure keeps persisted entries and clears reconciling`() = runBlocking {
        val storage = InMemoryPodSystemStorage()
        val f1 = Fixture(storage = storage)
        try {
            f1.authenticate()
            f1.emit(deviceRequestEvent(requestId = "dr1", expiresAt = f1.clock + 600_000L, serverTime = f1.clock))
        } finally {
            f1.close()
        }

        val scope2 = podSystemTestScope()
        val client2 = PodSystemTestClient().apply { pendingError = timeoutFailure() }
        val store2 = PodSystemStore(client2, storage, scope2, now = { 2_000_000L })
        try {
            client2.authenticate("acc1")
            yield()
            val state = store2.state.value
            assertEquals(listOf("dr1"), state.entries.map { it.requestId })
            assertEquals("pending", state.entries.single().state)
            assertFalse(state.reconciling, "对账失败也要结束 reconciling")
            assertNull(state.notice, "对账失败不弹错误提示（保留持久化内容，下次再对账）")
            assertEquals(1, client2.pendingCalls)
        } finally {
            store2.close()
            scope2.cancel()
        }
    }

    // -----------------------------------------------------------------
    // 过期派生
    // -----------------------------------------------------------------

    @Test
    fun `expiry is derived locally and blocks decide without calling core`() = runBlocking {
        val f = Fixture()
        try {
            f.authenticate()
            f.emit(deviceRequestEvent(requestId = "dr1", expiresAt = f.clock + 1_000L, serverTime = f.clock))
            var e = f.store.state.value.entries.single()
            assertEquals("pending", e.effectiveState(f.clock))
            assertEquals("pending", e.effectiveState(f.clock + 999L))
            assertTrue(e.isPendingNow(f.clock + 999L))
            assertEquals("expired", e.effectiveState(f.clock + 1_000L), "到达 expiresAt 即派生为已过期")
            assertFalse(e.isPendingNow(f.clock + 1_000L))
            assertEquals("pending", f.store.state.value.entries.single().state, "过期是派生的，不回写原始状态")
            assertEquals("新设备请求待批准：未命名设备", PodSystemCopy.preview(e, f.clock))
            assertTrue(PodSystemCopy.preview(e, f.clock + 1_000L)!!.contains("已过期"))

            f.clock += 1_000L
            assertEquals(0, f.store.state.value.pendingCount(f.clock))
            f.store.approve("dr1")
            val state = f.store.state.value
            assertEquals(emptyList(), f.client.approveCalls, "已过期请求不得调用 core 批准")
            assertEquals(null, state.action)
            e = state.entries.single()
            assertEquals("expired", e.state, "本地落 expired 终态")
            assertEquals("expired", e.lastEvent)
            assertEquals(f.clock, e.updatedAt)
            assertEquals(PodSystemNoticeKind.ERROR, state.notice!!.kind)
            assertEquals("该设备请求已过期，无法再批准或拒绝。", state.notice!!.message.resolveForTest())
            assertEquals("expired", f.storage.load("acc1")!!.entries.single().state)

            // 终态后再次调用 approver/reject 直接忽略（不发命令）。
            f.store.reject("dr1")
            assertEquals(emptyList(), f.client.rejectCalls)
        } finally {
            f.close()
        }
    }

    // -----------------------------------------------------------------
    // 批准 / 拒绝
    // -----------------------------------------------------------------

    @Test
    fun `approve and reject success mark resolved and remove from pending`() = runBlocking {
        val f = Fixture(
            initialPending = listOf(
                pendingRequest(requestId = "dr1", deviceName = "iPad Air", platform = "ios"),
                pendingRequest(requestId = "dr2", deviceName = "Pixel 9", platform = "android"),
            ),
        )
        try {
            f.authenticate()
            f.store.markRead()
            assertEquals(2, f.store.state.value.pendingCount(f.clock))

            f.store.approve("dr1")
            var state = f.store.state.value
            assertEquals(listOf("dr1"), f.client.approveCalls)
            assertEquals(null, state.action)
            val dr1 = assertNotNull(state.entry("dr1"))
            assertEquals("approved", dr1.state)
            assertFalse(dr1.isPendingNow(f.clock), "成功批准的请求不再 pending")
            assertEquals("local_approve", dr1.lastEvent)
            assertEquals(f.clock, dr1.updatedAt)
            assertEquals(1, state.pendingCount(f.clock), "只剩 dr2 待批准")
            assertEquals(0, state.unreadCount, "已读后操作成功不新增未读")
            assertEquals(PodSystemNoticeKind.INFO, state.notice!!.kind)
            assertEquals("已批准新设备：iPad Air", state.notice!!.message.resolveForTest())
            assertEquals("approved", f.storage.load("acc1")!!.entries.first { it.requestId == "dr1" }.state)

            f.store.reject("dr2")
            state = f.store.state.value
            assertEquals(listOf("dr2"), f.client.rejectCalls)
            assertEquals(null, state.action)
            val dr2 = assertNotNull(state.entry("dr2"))
            assertEquals("rejected", dr2.state)
            assertFalse(dr2.isPendingNow(f.clock))
            assertEquals(0, state.pendingCount(f.clock))
            assertEquals(PodSystemNoticeKind.INFO, state.notice!!.kind)
            assertEquals("已拒绝新设备：Pixel 9", state.notice!!.message.resolveForTest())
            assertEquals("rejected", f.storage.load("acc1")!!.entries.first { it.requestId == "dr2" }.state)
            // 终态之后不能再次操作。
            f.store.approve("dr2")
            assertEquals(listOf("dr2"), f.client.rejectCalls)
            assertEquals(listOf("dr1"), f.client.approveCalls)
        } finally {
            f.close()
        }
    }

    @Test
    fun `approve success via event keeps verified fingerprint data`() = runBlocking {
        val f = Fixture()
        try {
            f.authenticate()
            f.emit(deviceRequestEvent(requestId = "dr1", expiresAt = f.clock + 600_000L, serverTime = f.clock))
            f.store.markRead()
            f.store.approve("dr1")
            val state = f.store.state.value
            assertEquals(listOf("dr1"), f.client.approveCalls)
            val e = assertNotNull(state.entry("dr1"))
            assertEquals("approved", e.state)
            assertEquals(TEST_PUBKEY_A, e.newDevicePubkey)
            assertEquals(FingerprintStatus.VERIFIED, e.fingerprintCheck.status)
            assertEquals(0, state.pendingCount(f.clock))
            assertEquals("已批准新设备：未命名设备", state.notice!!.message.resolveForTest())
        } finally {
            f.close()
        }
    }

    @Test
    fun `non stale approve failure keeps pending and shows mapped error`() = runBlocking {
        val f = Fixture(initialPending = listOf(pendingRequest(requestId = "dr1", deviceName = "iPad Air")))
        try {
            f.authenticate()
            f.store.markRead()
            f.client.approveError = timeoutFailure()
            f.store.approve("dr1")
            val state = f.store.state.value
            assertEquals(listOf("dr1"), f.client.approveCalls)
            assertEquals(null, state.action)
            val e = assertNotNull(state.entry("dr1"))
            assertEquals("pending", e.state, "非 stale 失败保留待批准（可重试）")
            assertTrue(e.isPendingNow(f.clock))
            assertEquals(PodSystemNoticeKind.ERROR, state.notice!!.kind)
            assertEquals("网络超时，请稍后重试", state.notice!!.message.resolveForTest())
            assertEquals(1, f.client.pendingCalls, "非 stale 失败不需要重新对账")
            // 再次操作可重试（一次失败已消费）。
            f.store.approve("dr1")
            assertEquals(listOf("dr1", "dr1"), f.client.approveCalls)
            assertEquals("approved", f.store.state.value.entry("dr1")!!.state)
            assertEquals(PodSystemNoticeKind.INFO, f.store.state.value.notice!!.kind)
        } finally {
            f.close()
        }
    }

    @Test
    fun `stale approve failures reconcile to ended for every stale error code`() = runBlocking {
        val staleCodes = listOf(
            CoreErrorCodes.DEVICE_REQUEST_ALREADY_RESOLVED,
            CoreErrorCodes.DEVICE_REQUEST_NOT_FOUND,
            CoreErrorCodes.REQUEST_NOT_PENDING,
        )
        for (staleErrorCode in staleCodes) {
            val f = Fixture(initialPending = listOf(pendingRequest(requestId = "dr1")))
            try {
                f.authenticate()
                f.store.markRead()
                // 别的设备已处理：服务端待批准列表里已没有 dr1。
                f.client.pending = emptyList()
                f.client.approveError = protocolFailure(staleErrorCode)
                f.store.approve("dr1")

                val state = f.store.state.value
                assertEquals(listOf("dr1"), f.client.approveCalls, "errorCode=$staleErrorCode")
                assertEquals(null, state.action, "errorCode=$staleErrorCode")
                assertEquals("ended", state.entry("dr1")!!.state, "stale 后对账：不在 pending → 已结束 ($staleErrorCode)")
                assertEquals("reconciled", state.entry("dr1")!!.lastEvent, "errorCode=$staleErrorCode")
                assertEquals(0, state.unreadCount, "errorCode=$staleErrorCode")
                assertEquals(PodSystemNoticeKind.INFO, state.notice!!.kind, "errorCode=$staleErrorCode")
                assertEquals(
                    "该设备请求已被处理或已失效，已同步最新状态。",
                    state.notice!!.message.resolveForTest(),
                    "errorCode=$staleErrorCode",
                )
                assertEquals(2, f.client.pendingCalls, "stale 后重新拉 pendingRequests() 对账 ($staleErrorCode)")
                assertEquals("ended", f.storage.load("acc1")!!.entries.single().state, "errorCode=$staleErrorCode")
            } finally {
                f.close()
            }
        }
    }

    @Test
    fun `stale reject reconciles to ended when request is gone`() = runBlocking {
        val f = Fixture(initialPending = listOf(pendingRequest(requestId = "dr1")))
        try {
            f.authenticate()
            f.store.markRead()
            assertEquals("pending", f.store.state.value.entry("dr1")!!.state)
            f.client.pending = emptyList()
            f.client.rejectError = protocolFailure(CoreErrorCodes.DEVICE_REQUEST_ALREADY_RESOLVED)
            f.store.reject("dr1")
            val state = f.store.state.value
            assertEquals(listOf("dr1"), f.client.rejectCalls)
            assertEquals("ended", state.entry("dr1")!!.state)
            assertEquals(null, state.action)
            assertEquals(PodSystemNoticeKind.INFO, state.notice!!.kind)
            assertEquals(2, f.client.pendingCalls)
        } finally {
            f.close()
        }
    }

    @Test
    fun `stale failure keeps pending when server still lists the request after reconcile`() = runBlocking {
        val f = Fixture(initialPending = listOf(pendingRequest(requestId = "dr1", deviceName = "iPad Air")))
        try {
            f.authenticate()
            f.store.markRead()
            f.client.approveError = protocolFailure(CoreErrorCodes.DEVICE_REQUEST_ALREADY_RESOLVED)
            // pending 仍含 dr1（模拟服务端列表尚未收敛或临时不一致）。
            f.store.approve("dr1")
            val state = f.store.state.value
            assertEquals(null, state.action)
            assertEquals("pending", state.entry("dr1")!!.state, "服务端仍列出 → 保持待批准，允许用户重试")
            assertEquals(PodSystemNoticeKind.INFO, state.notice!!.kind)
            assertEquals("该设备请求已被处理或已失效，已同步最新状态。", state.notice!!.message.resolveForTest())
            assertEquals(2, f.client.pendingCalls)
            assertTrue(f.store.state.value.entry("dr1")!!.isPendingNow(f.clock))
        } finally {
            f.close()
        }
    }

    // -----------------------------------------------------------------
    // 清空记录（仅本机历史：保留仍待批准，删除其它全部）
    // -----------------------------------------------------------------

    @Test
    fun `clearableCount derives availability and clearHistory returns zero without changes when nothing is clearable`() =
        runBlocking {
            val storage = InMemoryPodSystemStorage()
            val f = Fixture(storage = storage)
            try {
                // 未认证：没有可清空的历史，也不写存储。
                assertEquals(0, f.store.clearHistory(f.clock))
                assertNull(storage.load("acc1"))

                f.authenticate()
                val emptyState = f.store.state.value
                assertEquals(0, emptyState.clearableCount(f.clock))
                assertEquals(0, f.store.clearHistory())
                assertEquals(emptyState, f.store.state.value, "没有记录时 clearHistory 不改状态")
                assertNull(f.store.state.value.notice)

                // 只有仍待批准（未到期）的记录：不可清空；返回 0 且状态/存储原样不动。
                f.emit(deviceRequestEvent(requestId = "dr-pending", expiresAt = f.clock + 1_000L, serverTime = f.clock))
                val pendingState = f.store.state.value
                val savedPending = storage.load("acc1")
                assertEquals(0, pendingState.clearableCount(f.clock), "待批准不算可清空")
                assertEquals(0, pendingState.clearableCount(f.clock + 999L))
                assertEquals(1, pendingState.clearableCount(f.clock + 1_000L), "到达 expiresAt 即派生为可清空的已过期")
                assertTrue(pendingState.entries.single().isPendingNow(f.clock))
                assertEquals(0, f.store.clearHistory(f.clock + 999L))
                assertEquals(pendingState, f.store.state.value, "无 clearable 时 clearHistory 不改状态")
                assertEquals(savedPending, storage.load("acc1"), "无 clearable 时不重写存储")
                assertNull(f.store.state.value.notice)

                // 默认参数 now() 生效：到期后逻辑过期的 pending 可被清空。
                f.clock += 1_000L
                assertEquals(1, f.store.state.value.clearableCount(f.clock))
                assertEquals(1, f.store.clearHistory())
                assertTrue(f.store.state.value.entries.isEmpty())
                assertTrue(storage.load("acc1")!!.entries.isEmpty())
                assertTrue(f.store.state.value.isAuthenticated, "清空后 PodSystem 会话仍在")
            } finally {
                f.close()
            }
        }

    @Test
    fun `clearHistory removes processed and logically expired records and keeps pending unread and seen events`() =
        runBlocking {
            val storage = InMemoryPodSystemStorage()
            val f = Fixture(storage = storage)
            try {
                f.authenticate()
                val t0 = f.clock
                val future = t0 + 600_000L
                val terminalStates = listOf(
                    "dr-approved" to PodSystemContract.STATE_APPROVED,
                    "dr-rejected" to PodSystemContract.STATE_REJECTED,
                    "dr-expired" to PodSystemContract.STATE_EXPIRED,
                    "dr-invalidated" to PodSystemContract.STATE_INVALIDATED,
                    "dr-ended" to PodSystemContract.STATE_ENDED,
                )
                // 已批准这条先收到 created 再收到 resolved：created 的 seenEvent 也要在清空后继续去重。
                f.emit(deviceRequestEvent(requestId = "dr-approved", expiresAt = future, serverTime = t0))
                for ((id, state) in terminalStates) {
                    f.emit(
                        deviceRequestEvent(
                            requestId = id,
                            event = PodSystemContract.EVENT_RESOLVED,
                            state = state,
                            expiresAt = future,
                            serverTime = t0,
                        ),
                    )
                }
                // 逻辑过期的 pending（expiresAt 到达后 isPendingNow=false）：必须按已过期清除。
                f.emit(deviceRequestEvent(requestId = "dr-expired-pending", expiresAt = t0 + 1_000L, serverTime = t0))
                // 仍待批准的记录：一条已读、一条未读（清空后 unread 不被改动）。
                f.emit(deviceRequestEvent(requestId = "dr-keep-read", expiresAt = future, serverTime = t0 + 1L))
                f.store.markRead()
                f.clock = t0 + 2_000L
                f.emit(deviceRequestEvent(requestId = "dr-keep-unread", expiresAt = future, serverTime = f.clock))

                val before = f.store.state.value
                assertEquals(8, before.entries.size)
                assertEquals(6, before.clearableCount(f.clock))
                assertEquals(2, before.pendingCount(f.clock))
                assertEquals(1, before.unreadCount)
                assertFalse(assertNotNull(before.entry("dr-expired-pending")).isPendingNow(f.clock))
                assertEquals(
                    PodSystemContract.STATE_PENDING,
                    before.entry("dr-expired-pending")!!.state,
                    "逻辑过期是派生的，不改写原始 state",
                )

                val savedBefore = assertNotNull(storage.load("acc1"))
                val seenBefore = savedBefore.seenEvents
                assertEquals(8, savedBefore.entries.size)
                val pendingCallsBefore = f.client.pendingCalls

                val removed = f.store.clearHistory()

                assertEquals(6, removed)
                val after = f.store.state.value
                assertEquals(listOf("dr-keep-unread", "dr-keep-read"), after.entries.map { it.requestId })
                assertTrue(assertNotNull(after.entry("dr-keep-unread")).unread, "待批准的未读状态保留")
                assertFalse(assertNotNull(after.entry("dr-keep-read")).unread, "已读待批准仍为已读")
                assertEquals(1, after.unreadCount)
                assertEquals(2, after.pendingCount(f.clock))
                assertEquals(0, after.clearableCount(f.clock))
                assertTrue(after.isAuthenticated, "清空后 PodSystem 会话仍常驻")
                assertEquals(f.clock, after.lastActivity)
                assertNull(after.action)
                val notice = assertNotNull(after.notice)
                assertEquals(PodSystemNoticeKind.INFO, notice.kind)
                assertEquals("已清空 6 条本机记录，待批准请求已保留。", notice.message.resolveForTest())
                // 仅本地清理：不联网，不调用批准/拒绝，也不写服务端审计。
                assertEquals(pendingCallsBefore, f.client.pendingCalls)
                assertTrue(f.client.approveCalls.isEmpty())
                assertTrue(f.client.rejectCalls.isEmpty())

                val savedAfter = assertNotNull(storage.load("acc1"))
                assertEquals(listOf("dr-keep-unread", "dr-keep-read"), savedAfter.entries.map { it.requestId })
                assertEquals(seenBefore, savedAfter.seenEvents, "seenEvents 必须原样保留")
                assertTrue(savedAfter.entries.single { it.requestId == "dr-keep-unread" }.unread)

                // 清空后重放曾经见过的迟到事件：seenEvents 仍在 → 不复活被删记录。
                f.emit(deviceRequestEvent(requestId = "dr-approved", expiresAt = future, serverTime = t0))
                f.emit(deviceRequestEvent(requestId = "dr-expired-pending", expiresAt = t0 + 1_000L, serverTime = t0))
                f.emit(
                    deviceRequestEvent(
                        requestId = "dr-approved",
                        event = PodSystemContract.EVENT_RESOLVED,
                        state = PodSystemContract.STATE_APPROVED,
                        expiresAt = future,
                        serverTime = t0,
                    ),
                )
                assertEquals(after.entries, f.store.state.value.entries, "迟到重复事件不得复活已清空记录")
            } finally {
                f.close()
            }
        }

    @Test
    fun `clearHistory retries reconcile when an in-flight pendingRequests was invalidated`() = runBlocking {
        val storage = InMemoryPodSystemStorage()
        val f = Fixture(storage = storage)
        try {
            f.authenticate()
            val t0 = f.clock
            val future = t0 + 600_000L
            f.emit(
                deviceRequestEvent(
                    requestId = "dr-cleared",
                    event = PodSystemContract.EVENT_RESOLVED,
                    state = PodSystemContract.STATE_APPROVED,
                    expiresAt = future,
                    serverTime = t0,
                ),
            )
            assertEquals(1, f.store.state.value.clearableCount(f.clock))

            // 重新登录会立即发起登录后的 pendingRequests() 对账；用 gate 把它挂在网络等待中。
            f.client.signOut()
            yield()
            val gate = CompletableDeferred<Unit>()
            f.client.pendingGate = gate
            f.client.pending = listOf(
                pendingRequest(
                    requestId = "dr-server",
                    deviceId = "d9",
                    deviceName = "服务端待批准设备",
                    expiresAt = future,
                    createdAt = t0,
                ),
            )
            f.client.authenticate("acc1")
            yield()
            val callsBeforeClear = f.client.pendingCalls
            assertTrue(f.store.state.value.reconciling, "登录后的 pendingRequests 对账在途")

            // 对账仍在等待时清空历史。旧实现 mutationSeq++ 后让唯一一次对账被丢弃且不再补拉，
            // 服务端的 dr-server 永远不会进入 Pod系统。
            val removed = f.store.clearHistory(f.clock)
            assertEquals(1, removed)
            gate.complete(Unit)

            withTimeout(3_000L) {
                f.store.state.first { state ->
                    !state.reconciling && state.entries.any { it.requestId == "dr-server" }
                }
            }
            val after = f.store.state.value
            assertTrue(
                after.entries.any { it.requestId == "dr-server" },
                "清空后必须在途对账失效后重新以服务端快照重建，不能丢掉服务端 pending",
            )
            assertFalse(after.entries.any { it.requestId == "dr-cleared" })
            assertFalse(after.reconciling)
            assertTrue(
                f.client.pendingCalls > callsBeforeClear,
                "旧对账被 mutationSeq 作废后必须发生一次新的 pendingRequests()",
            )
        } finally {
            f.close()
        }
    }

    @Test
    fun `clearing all history keeps conversation resident and persisted seen events survive restart`() = runBlocking {
        val storage = InMemoryPodSystemStorage()
        val f = Fixture(storage = storage)
        try {
            f.authenticate()
            val t0 = f.clock
            val expiresAt = t0 + 600_000L
            f.emit(deviceRequestEvent(requestId = "dr-approved", serverTime = t0, expiresAt = expiresAt))
            f.clock = t0 + 1_000L
            f.emit(
                deviceRequestEvent(
                    requestId = "dr-approved",
                    event = PodSystemContract.EVENT_RESOLVED,
                    state = PodSystemContract.STATE_APPROVED,
                    serverTime = f.clock,
                    expiresAt = expiresAt,
                ),
            )
            assertEquals(1, f.store.clearHistory())
            val cleared = f.store.state.value
            assertTrue(cleared.entries.isEmpty())
            assertTrue(cleared.isAuthenticated, "清空记录只清 entries，PodSystem 会话仍常驻")
            val summary = assertNotNull(PodSystemConversation.summary(cleared, f.clock))
            assertEquals(PodSystemContract.CONVERSATION_ID, summary.conversationId)
            assertEquals(PodSystemContract.EMPTY_PREVIEW, summary.lastPreview)
            assertEquals(0, summary.unreadCount)
            assertEquals(0L, summary.lastMessageAt)
            val saved = assertNotNull(storage.load("acc1"))
            assertTrue(saved.entries.isEmpty(), "持久化只保留过滤后的 entries")
            assertTrue(saved.seenEvents.isNotEmpty(), "seenEvents 持久化保留")

            // 重放旧事件不复活。
            f.emit(deviceRequestEvent(requestId = "dr-approved", serverTime = t0, expiresAt = expiresAt))
            assertTrue(f.store.state.value.entries.isEmpty())

            // 重启：持久化空 entries + 保留的 seenEvents 仍能阻止迟到重复事件复活。
            f.store.close()
            val scope2 = podSystemTestScope()
            val client2 = PodSystemTestClient()
            val store2 = PodSystemStore(client2, storage, scope2, now = { f.clock })
            try {
                client2.authenticate("acc1")
                yield()
                assertTrue(store2.state.value.entries.isEmpty())
                assertNotNull(PodSystemConversation.summary(store2.state.value, f.clock))
                client2.emit(
                    deviceRequestEvent(
                        requestId = "dr-approved",
                        event = PodSystemContract.EVENT_RESOLVED,
                        state = PodSystemContract.STATE_APPROVED,
                        serverTime = f.clock,
                        expiresAt = expiresAt,
                    ),
                )
                yield()
                assertTrue(store2.state.value.entries.isEmpty(), "重启后 seenEvents 仍去重，迟到事件不复活记录")
            } finally {
                store2.close()
                scope2.cancel()
            }
        } finally {
            f.close()
        }
    }

    // -----------------------------------------------------------------
    // 登出 / 账号隔离 / wipe
    // -----------------------------------------------------------------

    @Test
    fun `logout clears memory account isolation and wipe clears persisted data`() = runBlocking {
        val storage = InMemoryPodSystemStorage()
        val f = Fixture(storage = storage)
        try {
            f.authenticate("accA")
            f.emit(deviceRequestEvent(requestId = "drA", serverTime = f.clock))
            assertEquals(listOf("drA"), f.store.state.value.entries.map { it.requestId })
            assertEquals(listOf("drA"), storage.load("accA")!!.entries.map { it.requestId })

            f.client.signOut()
            yield()
            assertFalse(f.store.state.value.isAuthenticated)
            assertNull(f.store.state.value.accountId)
            assertEquals(emptyList(), f.store.state.value.entries, "登出清内存：旧账号记录不再显示")
            assertEquals(0, f.store.state.value.unreadCount)
            assertEquals(0L, f.store.state.value.lastActivity)
            assertEquals(0L, f.store.lastActivity)
            assertEquals(listOf("drA"), storage.load("accA")!!.entries.map { it.requestId }, "登出只清内存，不清该账号持久化")

            // 账号 B 看不到 A 的记录；B 自己的记录落入 B 的 key。
            f.authenticate("accB")
            f.emit(deviceRequestEvent(requestId = "drB", serverTime = f.clock + 100))
            val stateB = f.store.state.value
            assertEquals(listOf("drB"), stateB.entries.map { it.requestId })
            assertTrue(stateB.entries.none { it.requestId == "drA" }, "旧账号记录不得出现在新账号")
            assertEquals(listOf("drA"), storage.load("accA")!!.entries.map { it.requestId })
            assertEquals(listOf("drB"), storage.load("accB")!!.entries.map { it.requestId })

            // 切回 A：只看到 A 自己的记录，未读是 A 自己的状态（drA 未读 → 1）。
            f.client.signOut()
            yield()
            f.authenticate("accA")
            assertEquals(listOf("drA"), f.store.state.value.entries.map { it.requestId })
            assertEquals(1, f.store.state.value.unreadCount)

            // wipe：未认证态收到 ConversationsChanged(0) → 清空全部账号的持久化记录。
            f.client.signOut()
            yield()
            f.emit(CoreEvent.ConversationsChanged(0))
            assertTrue(storage.savedAccounts().isEmpty(), "wipe 信号应清空全部账号持久化")
            f.authenticate("accA")
            assertEquals(emptyList(), f.store.state.value.entries, "wipe 后旧账号记录不再出现")
            assertEquals(0, f.store.state.value.unreadCount)
        } finally {
            f.close()
        }
    }

    @Test
    fun `authenticated conversations changed does not wipe persisted data`() = runBlocking {
        val storage = InMemoryPodSystemStorage()
        val f = Fixture(storage = storage)
        try {
            f.authenticate("accA")
            f.emit(deviceRequestEvent(requestId = "drA", serverTime = f.clock))
            // 已认证时 core 可能因空会话列表投递 ConversationsChanged(0)（正常刷新），绝不能误当 wipe。
            f.emit(CoreEvent.ConversationsChanged(0))
            assertEquals(listOf("drA"), f.store.state.value.entries.map { it.requestId })
            assertEquals(listOf("drA"), storage.load("accA")!!.entries.map { it.requestId })
        } finally {
            f.close()
        }
    }

    @Test
    fun `shutdown clears in memory entries without deleting account storage`() = runBlocking {
        val storage = InMemoryPodSystemStorage()
        val f = Fixture(storage = storage)
        try {
            f.authenticate("accA")
            f.emit(deviceRequestEvent(requestId = "drA", serverTime = f.clock))
            f.emit(CoreEvent.Shutdown)
            assertFalse(f.store.state.value.isAuthenticated)
            assertEquals(emptyList(), f.store.state.value.entries)
            assertEquals(listOf("drA"), storage.load("accA")!!.entries.map { it.requestId })
        } finally {
            f.close()
        }
    }
}
