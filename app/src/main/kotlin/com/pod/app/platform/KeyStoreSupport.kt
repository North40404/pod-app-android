package com.pod.app.platform

import com.pod.core.FfiKeyStoreException
import com.pod.core.FfiSecretNamespace
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * AES-GCM 包裹器抽象：生产实现是 [AndroidKeyProvider]（AndroidKeyStore alias `pod-identity-v1`），
 * JVM 单测用 `javax.crypto` 临时密钥实现（只验证格式/AAD/错误路径，不替代真机 Keystore）。
 *
 * 契约（ffi-contract §5.4）：
 * - `encrypt` 返回 `iv(12) || ciphertext || tag(16)`（每次随机 12B IV）；
 * - `decrypt` 接收同一格式；失败必须抛 [FfiKeyStoreException.Corrupt]（tag/AAD/格式错）或
 *   `Invalidated` / `Unavailable` / `Timeout` / `Io`；
 * - 不得在异常 message/日志中输出明文或密钥材料。
 */
interface KeyProvider {
    fun encrypt(plaintext: ByteArray, aad: ByteArray): ByteArray

    fun decrypt(envelope: ByteArray, aad: ByteArray): ByteArray
}

/**
 * 对 Keystore 操作加 2 秒看门狗（lead M2 任务要求；ffi-contract §5.4 的 `Timeout` 预留）。
 *
 * 阻塞的 Binder 调用无法真正取消：超时后 `future.cancel(true)` 仅发中断并把 `Timeout` 交还 core
 * （Rust 适配器对 `Unavailable`/`Timeout` 重试 1 次）；后台线程最终自行返回。使用单线程 daemon
 * executor 串行化 Keystore 操作，避免超时后并发堆积。**只用于 AndroidKeyProvider 的加解密/取密钥**，
 * 不包文件 I/O。
 */
class KeyStoreTimeoutGuard(
    private val timeoutMs: Long = 2_000L,
    threadName: String = "pod-keystore",
) {
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, threadName).apply { isDaemon = true }
    }

    fun <T> execute(block: () -> T): T {
        val future = executor.submit(Callable { block() })
        return try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            future.cancel(true)
            throw FfiKeyStoreException.Timeout()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw FfiKeyStoreException.Unavailable()
        } catch (e: ExecutionException) {
            throw when (val cause = e.cause) {
                is FfiKeyStoreException -> cause
                is RuntimeException -> cause
                is Error -> cause
                is Exception -> RuntimeException(cause)
                else -> RuntimeException("keystore operation failed")
            }
        }
    }
}

// ---------------------------------------------------------------------------
// 格式常量 / AAD（ffi-contract §5.4；core/03 §3.4）
// ---------------------------------------------------------------------------

/** `DeviceKeyRecord` 长度：`PODK`(4) + version(1) + alg(1) + keyIdLen(1) + keyId(22) + seed(32) = 61。 */
const val KEY_RECORD_BYTES: Int = 61

/** 当前记录格式版本（`record[4]`；AAD 的一部分；M2 仅 1，未知版本按 Corrupt）。 */
const val KEY_RECORD_FORMAT_VERSION: Int = 1

/** GCM：12B IV + 16B tag。 */
const val ENVELOPE_MIN_BYTES: Int = 12 + 16

/** 防异常大文件（正常记录 < 1KiB；token JSON 也很小）。 */
const val ENVELOPE_MAX_BYTES: Int = 64 * 1024

private val KEY_ID_PATTERN = Regex("^[A-Za-z0-9_-]{22}$")
private val SECRET_NAME_PATTERN = Regex("^[A-Za-z0-9_-]{1,64}$")
private val KEY_RECORD_MAGIC = byteArrayOf('P'.code.toByte(), 'O'.code.toByte(), 'D'.code.toByte(), 'K'.code.toByte())

/** device key 记录 AAD：`"pod-v1:" + keyId + ":" + formatVersion`（UTF-8）。 */
fun keyAad(keyId: String, formatVersion: Int = KEY_RECORD_FORMAT_VERSION): ByteArray =
    "pod-v1:$keyId:$formatVersion".toByteArray(Charsets.UTF_8)

/** secret 记录 AAD：`"pod-v1:secret:" + namespace.wire + ":" + name`（UTF-8；**无** `:1` 后缀）。 */
fun secretAad(namespaceWire: String, name: String): ByteArray =
    "pod-v1:secret:$namespaceWire:$name".toByteArray(Charsets.UTF_8)

/** `FfiSecretNamespace` → 稳定 wire 串（`token` / `cursor_hmac`）。 */
fun secretNamespaceWire(namespace: FfiSecretNamespace): String = when (namespace) {
    FfiSecretNamespace.TOKEN -> "token"
    FfiSecretNamespace.CURSOR_HMAC -> "cursor_hmac"
}

fun isValidKeyId(keyId: String): Boolean = KEY_ID_PATTERN.matches(keyId)

fun isValidSecretName(name: String): Boolean = SECRET_NAME_PATTERN.matches(name)

/**
 * 校验 `DeviceKeyRecord` 原始字节（`PODK` + version + alg + keyId(22) + seed(32) 等共 61B）。
 *
 * @return `formatVersion`（用于 AAD；M2 恒 1）。
 * @throws FfiKeyStoreException.Corrupt 长度/magic/version 非法。
 */
fun validateKeyRecord(record: ByteArray): Int {
    if (record.size != KEY_RECORD_BYTES) {
        throw FfiKeyStoreException.Corrupt()
    }
    if (!record.copyOfRange(0, KEY_RECORD_MAGIC.size).contentEquals(KEY_RECORD_MAGIC)) {
        throw FfiKeyStoreException.Corrupt()
    }
    val version = record[KEY_RECORD_MAGIC.size].toInt() and 0xFF
    if (version != KEY_RECORD_FORMAT_VERSION) {
        throw FfiKeyStoreException.Corrupt()
    }
    return version
}

// ---------------------------------------------------------------------------
// 纯 JVM 可测的文件存储（不依赖 AndroidKeyStore；由 AndroidKeyStore 包装为 foreign trait）
// ---------------------------------------------------------------------------

/**
 * `filesDir/identity/` 的加密文件存储（Kotlin 侧实现 Android Keystore 包裹；core 只看到明文记录）。
 *
 * 布局（ffi-contract §5.4）：
 * ```
 * <root>/keys/<keyId>.bin                     # keyId: ^[A-Za-z0-9_-]{22}$
 * <root>/secrets/<namespace>/<name>.bin       # namespace: token|cursor_hmac；name: ^[A-Za-z0-9_-]{1,64}$
 * ```
 * 文件字节 = `iv(12) || ciphertext || tag(16)`；AAD 绑定逻辑 key/namespace+name。
 *
 * 线程安全：公开方法 `@Synchronized`（Keystore 回调可能来自不同线程；实际由客户端 `ffiGate` 串行）。
 * 错误：文件缺失 → `null`/`false`；格式/加密校验失败 → `Corrupt`；文件 I/O → `Io`；
 * 其它平台错误由 [KeyProvider] 原样抛（`Invalidated`/`Unavailable`/`Timeout`…）。
 */
class IdentityFileStore(
    private val root: File,
    private val provider: KeyProvider,
) {
    private val keysDir: File get() = File(root, "keys")
    private val secretsDir: File get() = File(root, "secrets")

    @Synchronized
    fun loadKey(keyId: String): ByteArray? {
        requireKeyId(keyId)
        val file = File(keysDir, "$keyId.bin")
        val envelope = readEnvelopeOrNull(file) ?: return null
        // 记录格式版本在解密前不可见（无额外文件头）；M2 仅支持 formatVersion=1 的 AAD。
        // 解密成功后校验记录；版本不符/截断/魔数错 → Corrupt。
        val plain = provider.decrypt(envelope, keyAad(keyId))
        return try {
            validateKeyRecord(plain)
            plain.copyOf()
        } finally {
            plain.fill(0)
        }
    }

    @Synchronized
    fun saveKey(keyId: String, record: ByteArray) {
        requireKeyId(keyId)
        val formatVersion = validateKeyRecord(record)
        val plain = record.copyOf()
        try {
            val envelope = provider.encrypt(plain, keyAad(keyId, formatVersion))
            writeEnvelope(File(keysDir, "$keyId.bin"), envelope)
        } finally {
            plain.fill(0)
        }
    }

    @Synchronized
    fun deleteKey(keyId: String): Boolean {
        requireKeyId(keyId)
        return deleteFile(File(keysDir, "$keyId.bin"))
    }

    @Synchronized
    fun getSecret(namespace: FfiSecretNamespace, name: String): ByteArray? {
        val wire = secretNamespaceWire(namespace)
        requireSecretName(name)
        val file = File(File(secretsDir, wire), "$name.bin")
        val envelope = readEnvelopeOrNull(file) ?: return null
        val plain = provider.decrypt(envelope, secretAad(wire, name))
        return try {
            plain.copyOf()
        } finally {
            plain.fill(0)
        }
    }

    @Synchronized
    fun putSecret(namespace: FfiSecretNamespace, name: String, value: ByteArray) {
        val wire = secretNamespaceWire(namespace)
        requireSecretName(name)
        val plain = value.copyOf()
        try {
            val envelope = provider.encrypt(plain, secretAad(wire, name))
            writeEnvelope(File(File(secretsDir, wire), "$name.bin"), envelope)
        } finally {
            plain.fill(0)
        }
    }

    @Synchronized
    fun deleteSecret(namespace: FfiSecretNamespace, name: String): Boolean {
        val wire = secretNamespaceWire(namespace)
        requireSecretName(name)
        return deleteFile(File(File(secretsDir, wire), "$name.bin"))
    }

    /**
     * `wipe()` 后兜底：清空 `keys/`、`secrets/` 下所有文件（保留 root；不删 AndroidKeyStore alias，
     * 下次 `save` 可复用；alias 失效/被删时由 `Invalidated` 路径引导重新入网/注册）。
     */
    @Synchronized
    fun clearAll() {
        try {
            if (keysDir.exists() && !keysDir.deleteRecursively()) {
                throw FfiKeyStoreException.Io("clear keys failed")
            }
            if (secretsDir.exists() && !secretsDir.deleteRecursively()) {
                throw FfiKeyStoreException.Io("clear secrets failed")
            }
        } catch (e: FfiKeyStoreException) {
            throw e
        } catch (e: SecurityException) {
            throw FfiKeyStoreException.Io("clear identity denied")
        }
    }

    // ---- 内部 ----

    private fun requireKeyId(keyId: String) {
        if (!isValidKeyId(keyId)) {
            throw FfiKeyStoreException.Corrupt()
        }
    }

    private fun requireSecretName(name: String) {
        if (!isValidSecretName(name)) {
            throw FfiKeyStoreException.Corrupt()
        }
    }

    private fun readEnvelopeOrNull(file: File): ByteArray? {
        if (!file.isFile) return null
        val length = file.length()
        if (length < ENVELOPE_MIN_BYTES || length > ENVELOPE_MAX_BYTES) {
            throw FfiKeyStoreException.Corrupt()
        }
        val bytes = try {
            file.readBytes()
        } catch (e: FileNotFoundException) {
            return null
        } catch (e: IOException) {
            throw FfiKeyStoreException.Io("read identity file failed")
        } catch (e: SecurityException) {
            throw FfiKeyStoreException.Io("read identity file denied")
        }
        if (bytes.size < ENVELOPE_MIN_BYTES || bytes.size > ENVELOPE_MAX_BYTES) {
            throw FfiKeyStoreException.Corrupt()
        }
        return bytes
    }

    private fun writeEnvelope(file: File, envelope: ByteArray) {
        val parent = file.parentFile ?: throw FfiKeyStoreException.Io("identity path invalid")
        if (!parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) {
            throw FfiKeyStoreException.Io("identity dir create failed")
        }
        val tmp = File(parent, "${file.name}.tmp")
        try {
            FileOutputStream(tmp).use { output ->
                output.write(envelope)
                output.fd.sync()
            }
            try {
                Files.move(
                    tmp.toPath(),
                    file.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (e: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (e: FfiKeyStoreException) {
            tmp.delete()
            throw e
        } catch (e: IOException) {
            tmp.delete()
            throw FfiKeyStoreException.Io("write identity file failed")
        } catch (e: SecurityException) {
            tmp.delete()
            throw FfiKeyStoreException.Io("write identity file denied")
        }
    }

    private fun deleteFile(file: File): Boolean {
        File(file.parentFile, "${file.name}.tmp").delete()
        if (!file.exists()) return false
        if (file.delete()) return true
        throw FfiKeyStoreException.Io("delete identity file failed")
    }
}
