package com.pod.app.feature.podsystem

import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Pod系统 持久化：行文本 codec 往返、损坏/旧版容错、按账号隔离（InMemory 语义与 Android 实现一致）。 */
class PodSystemStorageTest {

    private fun fullEntry(requestId: String = "dr-1") = PodSystemEntry(
        requestId = requestId,
        state = PodSystemContract.STATE_APPROVED,
        deviceId = "d9",
        newDevicePubkey = TEST_PUBKEY_A,
        fingerprint = TEST_FP_A,
        roles = listOf("app", "harness"),
        expiresAt = 1_700_000_600_000L,
        serverTime = 1_700_000_100_000L,
        createdAt = 1_700_000_000_000L,
        updatedAt = 1_700_000_200_000L,
        deviceName = "我的 iPad | 测试\n换行",
        platform = "ios",
        unread = true,
        lastEvent = "resolved",
    )

    private fun sparseEntry(requestId: String = "dr-2") = PodSystemEntry(
        requestId = requestId,
        state = "some_unknown_state",
        deviceId = "",
        newDevicePubkey = "",
        fingerprint = "",
        roles = emptyList(),
        expiresAt = 0L,
        serverTime = 0L,
        createdAt = 0L,
        updatedAt = 0L,
        deviceName = "",
        platform = null,
        unread = false,
        lastEvent = "",
    )

    @Test
    fun `codec roundtrips all fields including nulls empty strings and separators`() {
        val persisted = PodSystemPersisted(
            entries = listOf(fullEntry(), sparseEntry()),
            seenEvents = listOf(
                "dr-1\u0000created\u0000pending",
                "dr-1\u0000resolved\u0000approved",
                "dr-2\u0000resolved\u0000rejected",
            ),
        )
        val encoded = PodSystemCodec.encode(persisted)
        assertTrue(encoded.startsWith("v2\n"), "带版本头（当前 v2）")
        // 字段里的 | , 换行等都被独立 base64url 编码，不会破坏行/字段分隔。
        val decoded = PodSystemCodec.decode(encoded)
        assertEquals(persisted, decoded)
    }

    @Test
    fun `blank and corrupt payloads decode defensively`() {
        assertNull(PodSystemCodec.decode(""))
        assertNull(PodSystemCodec.decode("not-a-pod-system-payload"))
        assertNull(PodSystemCodec.decode("v9\nE|whatever"), "未知版本返回 null（按空状态处理）")

        // 未知行/缺失字段的 E 行被跳过，不影响其它合法行。
        val valid = PodSystemCodec.encode(PodSystemPersisted(entries = listOf(fullEntry())))
        val mixed = "$valid\nE|too|few\nS|!!!notbase64!!!\nGARBAGE"
        val decoded = assertNotNull(PodSystemCodec.decode(mixed))
        assertEquals(listOf("dr-1"), decoded.entries.map { it.requestId })
        assertEquals(emptyList(), decoded.seenEvents, "非法 seen key 被跳过")

        // 空 payload（只有版本头）→ 空快照。
        assertEquals(PodSystemPersisted(), PodSystemCodec.decode("v2"))
        assertEquals(PodSystemPersisted(), PodSystemCodec.decode("v1"))
    }

    @Test
    fun `payload does not contain raw device name or fingerprint plaintext`() {
        val encoded = PodSystemCodec.encode(PodSystemPersisted(entries = listOf(fullEntry())))
        assertTrue("我的 iPad" !in encoded, "设备名等字段做 base64url 编码，不原样落文本")
        assertTrue(TEST_FP_A !in encoded, "指纹也不以明文落在编码串中")
    }

    // -----------------------------------------------------------------
    // 旧 SharedPreferences 兼容（v1 行在 roles 与 expiresAt 之间多 1 个已移除的旧字段）
    // -----------------------------------------------------------------

    private fun enc(value: String): String =
        if (value.isEmpty()) {
            "."
        } else {
            Base64.getUrlEncoder().withoutPadding().encodeToString(value.toByteArray(Charsets.UTF_8))
        }

    /** 手写一条历史 v1 E 行（比 v2 多 1 个旧字段；该旧字段解码时须被跳过，不进入任何模型字段）。 */
    private fun legacyV1EntryLine(entry: PodSystemEntry, removedLegacyField: String): String {
        val fields = listOf(
            enc(entry.requestId),
            enc(entry.state),
            enc(entry.deviceId),
            enc(entry.newDevicePubkey),
            enc(entry.fingerprint),
            entry.roles.joinToString(",") { enc(it) },
            enc(removedLegacyField),
            entry.expiresAt.toString(),
            entry.serverTime.toString(),
            entry.createdAt.toString(),
            entry.updatedAt.toString(),
            enc(entry.deviceName),
            entry.platform?.let(::enc) ?: "~",
            if (entry.unread) "1" else "0",
            enc(entry.lastEvent),
        )
        return "E|" + fields.joinToString("|")
    }

    @Test
    fun `legacy v1 payload with removed extra field decodes and is rewritten as v2`() {
        val full = fullEntry()
        val sparse = sparseEntry()
        val legacy = buildString {
            append("v1\n")
            append(legacyV1EntryLine(full, removedLegacyField = "legacy-extra"))
            append('\n')
            append(legacyV1EntryLine(sparse, removedLegacyField = "legacy-extra-2"))
            append("\nS|").append(enc("dr-1\u0000created\u0000pending"))
        }
        val decoded = assertNotNull(
            PodSystemCodec.decode(legacy),
            "旧版 v1 数据必须可读（忽略已移除的旧字段），不能因字段数变化丢历史/崩溃",
        )
        assertEquals(listOf(full, sparse), decoded.entries)
        assertEquals(listOf("dr-1\u0000created\u0000pending"), decoded.seenEvents)

        // 重新保存后统一为 v2（14 字段），旧字段被彻底丢弃、不回写。
        val rewritten = PodSystemCodec.encode(decoded)
        assertTrue(rewritten.startsWith("v2\n"))
        assertEquals(decoded, PodSystemCodec.decode(rewritten))
        assertTrue("legacy-extra" !in rewritten)
        assertTrue("legacy-extra-2" !in rewritten)
    }

    @Test
    fun `new v2 payload rejects truncated entries and tolerates extra trailing fields`() {
        val valid = PodSystemCodec.encode(PodSystemPersisted(entries = listOf(fullEntry()))).split('\n')
        val payload = valid[1].removePrefix("E|")
        // 少一个字段（旧 15 字段被截成 14 以内的 v2）→ 丢弃该行，不崩溃。
        val truncated = "v2\nE|" + payload.split('|').dropLast(1).joinToString("|")
        assertEquals(emptyList(), assertNotNull(PodSystemCodec.decode(truncated)).entries)
        // 未来追加字段（v2 之后多了尾随字段）→ 已有 14 字段仍可读（前向容错）。
        val extended = "v2\nE|" + payload + "|extraFutureField"
        assertEquals(listOf(fullEntry()), assertNotNull(PodSystemCodec.decode(extended)).entries)
    }

    @Test
    fun `in memory storage isolates accounts and clears as requested`() {
        val storage = InMemoryPodSystemStorage()
        assertNull(storage.load("accA"))
        val a = PodSystemPersisted(entries = listOf(fullEntry("drA")), seenEvents = listOf("seenA"))
        val b = PodSystemPersisted(entries = listOf(fullEntry("drB")), seenEvents = listOf("seenB"))
        storage.save("accA", a)
        storage.save("accB", b)

        assertEquals(a, storage.load("accA"))
        assertEquals(b, storage.load("accB"))
        assertNull(storage.load("accC"), "其它账号读不到 A/B 的记录")
        assertEquals(setOf("accA", "accB"), storage.savedAccounts())

        storage.clear("accA")
        assertNull(storage.load("accA"))
        assertEquals(b, storage.load("accB"), "清 A 不影响 B")

        storage.clearAll()
        assertNull(storage.load("accB"))
        assertTrue(storage.savedAccounts().isEmpty())
    }

    @Test
    fun `android key is namespaced per account`() {
        assertEquals("account:acc0000000001", AndroidPodSystemStorage.keyFor("acc0000000001"))
        assertEquals("pod_system", AndroidPodSystemStorage.PREFS_NAME)
    }
}
