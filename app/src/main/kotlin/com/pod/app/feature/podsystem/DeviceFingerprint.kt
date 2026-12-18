package com.pod.app.feature.podsystem

import java.security.MessageDigest
import java.util.Base64
import java.util.Locale

/**
 * 本机指纹核对结果（M4 §4.2：必须显示**完整**指纹；`newDevicePubkey` 本地重算不一致 → 禁止批准）。
 *
 * - [VERIFIED]：有公钥且本地重算的 16 位小写 hex 与服务端字段一致；
 * - [MISMATCH]：有公钥但无法解码/长度不是 32 字节，或重算值 ≠ 服务端字段 → **禁止批准**；
 * - [UNAVAILABLE]：事件未携带公钥（`pendingRequests()` 的 [com.pod.app.bridge.PendingRequest]
 *   模型没有 `newDevicePubkey`，只有 `DeviceRequest` 事件有）→ 无法本地重算，只能展示服务端指纹
 *   并给出醒目提示（与既有「设置 → 信任设备」页同口径：服务端指纹可用于逐字符核对）。
 */
enum class FingerprintStatus { VERIFIED, MISMATCH, UNAVAILABLE }

/** [DeviceFingerprint.check] 的结果。 */
data class FingerprintCheck(
    val status: FingerprintStatus,
    /** 本机按公钥重算的 16 位小写 hex；[FingerprintStatus.UNAVAILABLE] 时为 null。 */
    val recomputed: String?,
    /** 服务端/事件给出的指纹（规范化后的 16 位小写 hex；缺失/非法时为 null）。 */
    val expected: String?,
) {
    /** 指纹不一致（或公钥非法）：禁止批准。 */
    val blocked: Boolean get() = status == FingerprintStatus.MISMATCH

    /** 是否允许批准：仅在 [FingerprintStatus.MISMATCH] 时禁止。 */
    val canApprove: Boolean get() = status != FingerprintStatus.MISMATCH
}

/**
 * 设备公钥指纹（协议 v0.4 §0）：
 * `SHA-256(raw 32-byte Ed25519 pubkey)` 前 8 字节 → 16 位小写 hex；
 * 展示格式为分组 `xxxx-xxxx-xxxx-xxxx`，canonical 用无分组小写 hex。
 *
 * `newDevicePubkey` 的线上编码是 **base64url 无填充**（43 字符，32 字节）。
 * 这里用 `java.util.Base64.getUrlDecoder()`（minSdk 26 可用；JVM 单测同一实现）。
 */
object DeviceFingerprint {

    /** Ed25519 公钥原始字节数。 */
    const val PUBKEY_BYTES: Int = 32

    /** 指纹 hex 字符数（8 字节）。 */
    const val FINGERPRINT_HEX_LENGTH: Int = 16

    private const val FINGERPRINT_BYTES: Int = 8
    private val ZERO_PADDED = Array(256) { it.toString(16).padStart(2, '0') }

    /**
     * 由 `newDevicePubkey`（base64url 无填充 32 字节）重算指纹 → 16 位小写 hex。
     *
     * 非 base64url、解码后不是 32 字节、或空串 → 返回 null（调用方按 [FingerprintStatus.MISMATCH]
     * 或 [FingerprintStatus.UNAVAILABLE] 处理）。
     */
    fun compute(newDevicePubkey: String): String? {
        val trimmed = newDevicePubkey.trim()
        if (trimmed.isEmpty()) return null
        val raw = try {
            Base64.getUrlDecoder().decode(trimmed)
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (raw.size != PUBKEY_BYTES) return null
        val digest = MessageDigest.getInstance("SHA-256").digest(raw)
        val out = StringBuilder(FINGERPRINT_HEX_LENGTH)
        for (index in 0 until FINGERPRINT_BYTES) {
            out.append(ZERO_PADDED[digest[index].toInt() and 0xFF])
        }
        return out.toString()
    }

    /**
     * 指纹归一化（用于比较）：去掉分组 `-`/空白/冒号等非字母数字字符并转小写。
     *
     * 例：`7C1D-2B4A-9E6F-0A83` → `7c1d2b4a9e6f0a83`；`ae216c2ef5247a37` 原样。
     */
    fun normalize(raw: String): String =
        raw.filter { it.isLetterOrDigit() }.lowercase(Locale.ROOT)

    /** 是否为合法的 16 位 hex 指纹（归一化后）。 */
    fun isValid(raw: String): Boolean {
        val hex = normalize(raw)
        return hex.length == FINGERPRINT_HEX_LENGTH && hex.all { it in '0'..'9' || it in 'a'..'f' }
    }

    /**
     * 展示用格式：合法 16 位 hex → 分组 `xxxx-xxxx-xxxx-xxxx`（完整 16 位，绝不截断）；
     * 其它内容原样 trim 返回（外部透传，不丢字符）。
     */
    fun display(raw: String): String {
        val hex = normalize(raw)
        if (!isValid(raw)) return raw.trim()
        return hex.chunked(4).joinToString("-")
    }

    /**
     * 核对 `newDevicePubkey` 与服务端 `fingerprint`。
     *
     * - 无公钥（空串）→ [FingerprintStatus.UNAVAILABLE]（无法本地重算）；
     * - 公钥非空但非法（不是 32 字节 base64url）→ [FingerprintStatus.MISMATCH]；
     * - 重算 16 hex 与服务端字段（归一化后）完全一致 → [FingerprintStatus.VERIFIED]；
     * - 其它（含服务端指纹缺失/非法）→ [FingerprintStatus.MISMATCH]。
     */
    fun check(newDevicePubkey: String, fingerprint: String): FingerprintCheck {
        val expectedHex = normalize(fingerprint).takeIf { isValid(fingerprint) }
        if (newDevicePubkey.isBlank()) {
            return FingerprintCheck(FingerprintStatus.UNAVAILABLE, recomputed = null, expected = expectedHex)
        }
        val computed = compute(newDevicePubkey)
            ?: return FingerprintCheck(FingerprintStatus.MISMATCH, recomputed = null, expected = expectedHex)
        return if (expectedHex != null && expectedHex == computed) {
            FingerprintCheck(FingerprintStatus.VERIFIED, recomputed = computed, expected = expectedHex)
        } else {
            FingerprintCheck(FingerprintStatus.MISMATCH, recomputed = computed, expected = expectedHex)
        }
    }
}
