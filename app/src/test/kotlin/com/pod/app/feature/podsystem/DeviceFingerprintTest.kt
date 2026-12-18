package com.pod.app.feature.podsystem

import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 本机指纹重算/核对（M4 §4.2）：
 * `SHA-256(raw 32-byte Ed25519 pubkey)` 前 8 字节 → 16 位小写 hex；展示分组 `xxxx-xxxx-xxxx-xxxx`。
 * 固定向量与 Fake/服务端/桌面测试同一口径。
 */
class DeviceFingerprintTest {

    @Test
    fun computesKnownVectorsFromBase64UrlPubkey() {
        assertEquals("ae216c2ef5247a37", DeviceFingerprint.compute(TEST_PUBKEY_A))
        assertEquals("630dcd2966c43366", DeviceFingerprint.compute(TEST_PUBKEY_B))
        // 前后空白容忍；解码结果仍是 32 字节。
        assertEquals("ae216c2ef5247a37", DeviceFingerprint.compute("  $TEST_PUBKEY_A  "))
    }

    @Test
    fun rejectsMalformedOrWrongLengthPubkeys() {
        assertNull(DeviceFingerprint.compute(""))
        assertNull(DeviceFingerprint.compute("   "))
        assertNull(DeviceFingerprint.compute("fake-device-pubkey-d3"), "非 32 字节的 base64url 必须拒绝")
        assertNull(DeviceFingerprint.compute("not base64url !!"))
        // 31 字节 / 33 字节的 base64url。
        assertNull(DeviceFingerprint.compute(Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(31) { 1 })))
        assertNull(DeviceFingerprint.compute(Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(33) { 1 })))
    }

    @Test
    fun displaysFullGroupedFingerprintWithoutTruncation() {
        assertEquals("ae21-6c2e-f524-7a37", DeviceFingerprint.display("ae216c2ef5247a37"))
        assertEquals("ae21-6c2e-f524-7a37", DeviceFingerprint.display("AE216C2EF5247A37"))
        // 旧式带分组/大写的服务端值也归一成同一展示。
        assertEquals("7c1d-2b4a-9e6f-0a83", DeviceFingerprint.display("7C1D-2B4A-9E6F-0A83"))
        // 16 位全部保留（4 组 × 4），不截断。
        assertEquals(19, DeviceFingerprint.display("ae216c2ef5247a37").length)
        // 非 16 hex 的外部值原样透传（不丢字符、不伪造分组）。
        assertEquals("not-a-hex-value", DeviceFingerprint.display("not-a-hex-value"))
        assertEquals("", DeviceFingerprint.display(""))
    }

    @Test
    fun normalizeAndValidity() {
        assertEquals("ae216c2ef5247a37", DeviceFingerprint.normalize(" AE21-6C2E-F524-7A37 "))
        assertTrue(DeviceFingerprint.isValid("ae216c2ef5247a37"))
        assertTrue(DeviceFingerprint.isValid("AE21-6C2E-F524-7A37"))
        assertFalse(DeviceFingerprint.isValid("ae216c2ef5247a3"), "缺 1 位不合法")
        assertFalse(DeviceFingerprint.isValid("ae216c2ef5247a37ff"), "多 2 位不合法")
        assertFalse(DeviceFingerprint.isValid("zzzzzzzzzzzzzzzz"))
    }

    @Test
    fun checkVerifiedWhenRecomputedMatchesServerFingerprint() {
        val verified = DeviceFingerprint.check(TEST_PUBKEY_A, TEST_FP_A)
        assertEquals(FingerprintStatus.VERIFIED, verified.status)
        assertEquals(TEST_FP_A, verified.recomputed)
        assertEquals(TEST_FP_A, verified.expected)
        assertFalse(verified.blocked)
        assertTrue(verified.canApprove)

        // 服务端给带分组/大写格式（展示口径）时也视为一致。
        val dashed = DeviceFingerprint.check(TEST_PUBKEY_A, "AE21-6C2E-F524-7A37")
        assertEquals(FingerprintStatus.VERIFIED, dashed.status)
        assertEquals(TEST_FP_A, dashed.recomputed)
    }

    @Test
    fun checkMismatchBlocksApproval() {
        val mismatch = DeviceFingerprint.check(TEST_PUBKEY_A, TEST_FP_B)
        assertEquals(FingerprintStatus.MISMATCH, mismatch.status)
        assertEquals(TEST_FP_A, mismatch.recomputed, "展示本地重算值")
        assertEquals(TEST_FP_B, mismatch.expected)
        assertTrue(mismatch.blocked)
        assertFalse(mismatch.canApprove, "指纹不一致必须禁用批准")

        // 服务端指纹缺失/非法也无法确认 → 视为不一致（禁止批准）。
        assertEquals(FingerprintStatus.MISMATCH, DeviceFingerprint.check(TEST_PUBKEY_A, "").status)
        assertEquals(FingerprintStatus.MISMATCH, DeviceFingerprint.check(TEST_PUBKEY_A, "xyz").status)
        assertFalse(DeviceFingerprint.check(TEST_PUBKEY_A, "").canApprove)

        // 有公钥但公钥本身非法（无法重算）→ 不一致，禁止批准（不能当成「已核对」）。
        val invalidPubkey = DeviceFingerprint.check("fake-device-pubkey-d3", TEST_FP_A)
        assertEquals(FingerprintStatus.MISMATCH, invalidPubkey.status)
        assertNull(invalidPubkey.recomputed)
        assertFalse(invalidPubkey.canApprove)
    }

    @Test
    fun checkUnavailableWhenEventCarriesNoPubkey() {
        // PendingRequest 没有 newDevicePubkey → 事件重建的记录拿不到公钥：只能展示服务端指纹。
        val unavailable = DeviceFingerprint.check("", TEST_FP_A)
        assertEquals(FingerprintStatus.UNAVAILABLE, unavailable.status)
        assertNull(unavailable.recomputed)
        assertEquals(TEST_FP_A, unavailable.expected)
        assertFalse(unavailable.blocked, "无公钥不是 mismatch（UI 提示未能本地重算）")
        assertTrue(unavailable.canApprove)
    }
}
