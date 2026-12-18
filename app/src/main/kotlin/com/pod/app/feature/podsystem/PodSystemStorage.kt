package com.pod.app.feature.podsystem

import android.content.Context
import java.util.Base64

/**
 * 某账号 Pod系统 的持久化快照。
 *
 * @property entries 设备请求记录（按最近活动倒序；调用方负责裁剪上限）。
 * @property seenEvents 已处理过的 `(requestId,event,state)` 去重 key（重启后仍能抑制重复事件）。
 */
data class PodSystemPersisted(
    val entries: List<PodSystemEntry> = emptyList(),
    val seenEvents: List<String> = emptyList(),
)

/**
 * Pod系统 的账号级本地存储端口（注入式：单测用 [InMemoryPodSystemStorage]；
 * 生产用 [AndroidPodSystemStorage] 写 `SharedPreferences("pod_system")`）。
 *
 * 按 `accountId` 分 key 存储 → 切换账号/登出后旧账号记录不会被新账号看到。
 * 接口是同步的（数据量小、低频）：生产实现用 `commit()` 立即落盘，避免进程被杀丢状态。
 */
interface PodSystemStorage {
    /** 读取该账号的持久化快照；不存在/损坏返回 null（调用方按空状态处理）。 */
    fun load(accountId: String): PodSystemPersisted?

    /** 覆盖保存该账号的快照（幂等）。 */
    fun save(accountId: String, persisted: PodSystemPersisted)

    /** 清掉某账号的记录。 */
    fun clear(accountId: String)

    /** 清掉全部账号的记录（`wipe()` 清空本机数据时用）。 */
    fun clearAll()
}

/** 内存实现（JVM 单测 / 预览用）：语义与 Android 实现一致（按账号隔离、可模拟「重启」）。 */
class InMemoryPodSystemStorage : PodSystemStorage {
    private val byAccount = LinkedHashMap<String, PodSystemPersisted>()

    override fun load(accountId: String): PodSystemPersisted? = byAccount[accountId]

    override fun save(accountId: String, persisted: PodSystemPersisted) {
        byAccount[accountId] = persisted
    }

    override fun clear(accountId: String) {
        byAccount.remove(accountId)
    }

    override fun clearAll() {
        byAccount.clear()
    }

    /** 当前有持久化数据的账号（测试断言用）。 */
    fun savedAccounts(): Set<String> = byAccount.keys.toSet()
}

/**
 * Android 实现：`SharedPreferences("pod_system")`，每个账号一个 key（`account:<accountId>`），
 * 值是用 [PodSystemCodec] 编码的纯文本（不加密：只有设备请求公开字段，无 token/私钥）。
 *
 * 用 `commit()` 而非 `apply()`：事件落盘需要尽快完成，避免进程被杀后丢掉 unread/pending 记录。
 */
class AndroidPodSystemStorage(context: Context) : PodSystemStorage {
    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun load(accountId: String): PodSystemPersisted? {
        val raw = prefs.getString(keyFor(accountId), null) ?: return null
        return PodSystemCodec.decode(raw)
    }

    override fun save(accountId: String, persisted: PodSystemPersisted) {
        prefs.edit().putString(keyFor(accountId), PodSystemCodec.encode(persisted)).commit()
    }

    override fun clear(accountId: String) {
        prefs.edit().remove(keyFor(accountId)).commit()
    }

    override fun clearAll() {
        prefs.edit().clear().commit()
    }

    companion object {
        const val PREFS_NAME = "pod_system"
        const val KEY_PREFIX = "account:"

        fun keyFor(accountId: String): String = KEY_PREFIX + accountId
    }
}

/**
 * Pod系统 快照的行文本编码（纯 Kotlin/JVM 可测；不依赖 JSON 库/Android）。
 *
 * 格式（UTF-8 文本，`SharedPreferences` 字符串）：
 * ```
 * v2
 * E|<field>|<field>|...        // 一条 PodSystemEntry，固定 14 个字段
 * S|<encoded seen key>         // 已处理的 (requestId,event,state) 去重 key
 * ```
 * 每个字段独立 base64url（无填充）编码：`~` = null，`.` = 空串，其余为 base64url（不会含 `|`/`,`）。
 * 兼容历史 `v1` 行：v1 的 E 行在 roles 与 expiresAt 之间曾多存 1 个字段，解码时直接跳过该旧字段
 * （不进入任何模型字段），其余字段按新下标映射；新写入统一为 `v2`。
 * 解码对未知行/损坏行/版本不符容错（跳过或返回 null），绝不抛异常。
 */
internal object PodSystemCodec {
    private const val VERSION = "v2"
    private const val LEGACY_VERSION = "v1"
    private const val FIELD_SEP = "|"
    private const val LIST_SEP = ","
    private const val TAG_ENTRY = "E"
    private const val TAG_SEEN = "S"
    private const val NULL_MARKER = "~"
    private const val EMPTY_MARKER = "."
    private const val FIELD_COUNT = 14

    /** v1 E 行比 v2 多 1 个已移除的旧字段（位置在 roles 之后）。 */
    private const val LEGACY_EXTRA_FIELDS = 1
    private const val LEGACY_FIELD_COUNT = FIELD_COUNT + LEGACY_EXTRA_FIELDS
    private const val LEGACY_EXTRA_AFTER_INDEX = 5

    fun encode(persisted: PodSystemPersisted): String = buildString {
        append(VERSION)
        for (entry in persisted.entries) {
            append('\n').append(TAG_ENTRY).append(FIELD_SEP).append(encodeEntry(entry))
        }
        for (key in persisted.seenEvents) {
            append('\n').append(TAG_SEEN).append(FIELD_SEP).append(enc(key))
        }
    }

    fun decode(raw: String): PodSystemPersisted? {
        if (raw.isEmpty()) return null
        val lines = raw.split('\n')
        val legacy = when (lines.firstOrNull()?.trim()) {
            VERSION -> false
            LEGACY_VERSION -> true
            else -> return null
        }
        val entries = ArrayList<PodSystemEntry>()
        val seen = ArrayList<String>()
        for (index in 1 until lines.size) {
            val line = lines[index]
            if (line.startsWith("$TAG_ENTRY$FIELD_SEP")) {
                decodeEntry(line.substring(TAG_ENTRY.length + FIELD_SEP.length), legacy)?.let { entries += it }
            } else if (line.startsWith("$TAG_SEEN$FIELD_SEP")) {
                dec(line.substring(TAG_SEEN.length + FIELD_SEP.length))?.let { seen += it }
            }
        }
        return PodSystemPersisted(entries = entries, seenEvents = seen)
    }

    private fun encodeEntry(entry: PodSystemEntry): String = listOf(
        enc(entry.requestId),
        enc(entry.state),
        enc(entry.deviceId),
        enc(entry.newDevicePubkey),
        enc(entry.fingerprint),
        entry.roles.joinToString(LIST_SEP) { enc(it) },
        entry.expiresAt.toString(),
        entry.serverTime.toString(),
        entry.createdAt.toString(),
        entry.updatedAt.toString(),
        enc(entry.deviceName),
        encNullable(entry.platform),
        if (entry.unread) "1" else "0",
        enc(entry.lastEvent),
    ).joinToString(FIELD_SEP)

    private fun decodeEntry(payload: String, legacy: Boolean): PodSystemEntry? {
        val fields = payload.split(FIELD_SEP)
        val required = if (legacy) LEGACY_FIELD_COUNT else FIELD_COUNT
        if (fields.size < required) return null
        // v1 行在 roles（下标 5）之后多 1 个已移除的旧字段：跳过它，后续字段整体后移 1 位。
        fun field(index: Int): String {
            val actual = if (legacy && index > LEGACY_EXTRA_AFTER_INDEX) {
                index + LEGACY_EXTRA_FIELDS
            } else {
                index
            }
            return fields[actual]
        }
        val requestId = dec(field(0)) ?: return null
        if (requestId.isEmpty()) return null
        return PodSystemEntry(
            requestId = requestId,
            state = dec(field(1))?.takeIf { it.isNotEmpty() } ?: PodSystemContract.STATE_PENDING,
            deviceId = dec(field(2)).orEmpty(),
            newDevicePubkey = dec(field(3)).orEmpty(),
            fingerprint = dec(field(4)).orEmpty(),
            roles = decodeRoles(field(5)),
            expiresAt = field(6).toLongOrNull() ?: 0L,
            serverTime = field(7).toLongOrNull() ?: 0L,
            createdAt = field(8).toLongOrNull() ?: 0L,
            updatedAt = field(9).toLongOrNull() ?: 0L,
            deviceName = dec(field(10)).orEmpty(),
            platform = dec(field(11)),
            unread = field(12) == "1",
            lastEvent = dec(field(13)).orEmpty(),
        )
    }

    private fun decodeRoles(field: String): List<String> {
        if (field.isEmpty()) return emptyList()
        return field.split(LIST_SEP).mapNotNull { dec(it) }.filter { it.isNotEmpty() }
    }

    private fun enc(value: String): String =
        if (value.isEmpty()) {
            EMPTY_MARKER
        } else {
            Base64.getUrlEncoder().withoutPadding()
                .encodeToString(value.toByteArray(Charsets.UTF_8))
        }

    private fun encNullable(value: String?): String = value?.let(::enc) ?: NULL_MARKER

    private fun dec(field: String): String? = when (field) {
        NULL_MARKER -> null
        EMPTY_MARKER -> ""
        else -> try {
            String(Base64.getUrlDecoder().decode(field), Charsets.UTF_8)
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}
