package com.pod.app.platform

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.security.keystore.UserNotAuthenticatedException
import com.pod.app.bridge.BridgeLog
import com.pod.app.bridge.LocalIdentityCleaner
import com.pod.core.FfiKeyStore
import com.pod.core.FfiKeyStoreException
import com.pod.core.FfiSecretNamespace
import com.pod.core.FfiSecretStore
import java.io.File
import java.io.IOException
import java.security.InvalidAlgorithmParameterException
import java.security.InvalidKeyException
import java.security.KeyStore
import java.security.KeyStoreException
import java.security.NoSuchAlgorithmException
import java.security.NoSuchProviderException
import java.security.ProviderException
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** AndroidKeyStore 主密钥别名（core/03 §3.4、ffi-contract §5.4）。 */
const val ANDROID_KEYSTORE_ALIAS: String = "pod-identity-v1"

private const val ANDROID_KEYSTORE_PROVIDER = "AndroidKeyStore"
private const val AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding"
private const val GCM_TAG_BITS = 128
private const val GCM_IV_BYTES = 12

/**
 * 生产 [KeyProvider]：用 AndroidKeyStore 中的 **AES-256-GCM** 主密钥（alias `pod-identity-v1`，
 * 不可导出、不设 `userAuthenticationRequired`）包裹 `DeviceKeyRecord` / token 记录。
 *
 * - 生成：`KeyGenerator` + `KeyGenParameterSpec`（GCM、NoPadding、256、随机 IV）；API 28+ 先尝试
 *   StrongBox，`ProviderException`/`IllegalStateException` 时回退 TEE/软件（静默；记录诊断）；
 * - 加解密输出/输入 `iv(12) || ciphertext || tag(16)`；每次随机 IV；失败分类映射
 *   `Invalidated` / `Corrupt` / `Unavailable`（`Timeout` 由 [KeyStoreTimeoutGuard] 产生；`Io` 由文件层产生）；
 * - 2s 看门狗包裹 Keystore 操作（超时 → `Timeout`；Rust 适配器会重试 1 次）；
 * - 读路径不自动创建 alias：blob 存在但 alias 缺失 → `Invalidated`；写路径 alias 缺失才创建；
 * - **不在回调里调 `FfiCore`/客户端/`runBlocking`**；不打印明文/密钥材料；`@Synchronized` 串行。
 */
class AndroidKeyProvider(
    private val alias: String = ANDROID_KEYSTORE_ALIAS,
    private val timeoutGuard: KeyStoreTimeoutGuard = KeyStoreTimeoutGuard(),
) : KeyProvider {

    override fun encrypt(plaintext: ByteArray, aad: ByteArray): ByteArray =
        timeoutGuard.execute {
            try {
                val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
                cipher.init(Cipher.ENCRYPT_MODE, loadOrCreateKey())
                cipher.updateAAD(aad)
                val iv = cipher.iv
                require(iv.size == GCM_IV_BYTES) { "unexpected GCM IV length" }
                val ciphertext = cipher.doFinal(plaintext)
                iv + ciphertext
            } catch (e: Throwable) {
                throw mapFailure(e)
            }
        }

    override fun decrypt(envelope: ByteArray, aad: ByteArray): ByteArray =
        timeoutGuard.execute {
            try {
                if (envelope.size < ENVELOPE_MIN_BYTES) {
                    throw FfiKeyStoreException.Corrupt()
                }
                val iv = envelope.copyOfRange(0, GCM_IV_BYTES)
                val ciphertext = envelope.copyOfRange(GCM_IV_BYTES, envelope.size)
                val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
                cipher.init(Cipher.DECRYPT_MODE, requireExistingKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
                cipher.updateAAD(aad)
                cipher.doFinal(ciphertext)
            } catch (e: Throwable) {
                throw mapFailure(e)
            }
        }

    @Synchronized
    private fun loadOrCreateKey(): SecretKey = loadExistingKeyOrNull() ?: createKey()

    private fun requireExistingKey(): SecretKey =
        loadExistingKeyOrNull() ?: throw FfiKeyStoreException.Invalidated()

    private fun loadExistingKeyOrNull(): SecretKey? {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE_PROVIDER)
        keyStore.load(null)
        if (!keyStore.containsAlias(alias)) return null
        val key = keyStore.getKey(alias, null)
        return key as? SecretKey ?: throw FfiKeyStoreException.Invalidated()
    }

    private fun createKey(): SecretKey {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                return generateKey(strongBox = true)
            } catch (e: Exception) {
                // StrongBox 不可用/被占用/OEM 实现差异：回退 TEE/软件（不阻断）。
                // 兜底 TEE 生成若仍失败，异常会继续上抛并由 mapFailure 分类（不吞错）。
                BridgeLog.warn("keystore", "StrongBox unavailable (${e.javaClass.simpleName}); fallback")
            }
        }
        return generateKey(strongBox = false)
    }

    private fun generateKey(strongBox: Boolean): SecretKey {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE_PROVIDER)
        val builder = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            // 锁屏后后台自动登录/SSE 需签名：不要求用户认证（core/03 §3.4）。
            .setUserAuthenticationRequired(false)
        if (strongBox && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            builder.setIsStrongBoxBacked(true)
        }
        generator.init(builder.build())
        return generator.generateKey()
    }

    /** 异常分类（AndroidKeyStore → FFI 错误；见 ffi-contract §5.4-C）。 */
    private fun mapFailure(error: Throwable): Nothing = when (error) {
        is FfiKeyStoreException -> throw error
        is KeyPermanentlyInvalidatedException -> throw FfiKeyStoreException.Invalidated()
        is UnrecoverableKeyException -> throw FfiKeyStoreException.Invalidated()
        is AEADBadTagException -> throw FfiKeyStoreException.Corrupt()
        is KeyStoreException,
        is ProviderException,
        is NoSuchAlgorithmException,
        is NoSuchProviderException,
        is InvalidAlgorithmParameterException,
        is InvalidKeyException,
        is UserNotAuthenticatedException,
        is IOException,
        is SecurityException,
        -> throw FfiKeyStoreException.Unavailable()
        else -> throw error
    }
}

/**
 * Android 侧 `FfiKeyStore` + `FfiSecretStore` 实现（foreign trait 生成的 Kotlin 接口）。
 *
 * 目录：`<filesDir>/identity/{keys/<keyId>.bin, secrets/<namespace>/<name>.bin}`（`allowBackup=false`）。
 * 加密/格式/AAD/错误分类在 [IdentityFileStore] + [KeyProvider]；本类只做接口适配与 `clearAll`。
 *
 * **回调内禁止**：调 `FfiCore`/`UniffiPodCoreClient`/`runBlocking`/改 Compose；只访问文件与 Keystore。
 * 未捕获的运行时异常由 UniFFI 走 `UnexpectedUniFFICallbackError` → `Unavailable`（不要在实现里
 * `catch (Exception)` 后返回 null，否则会把「密钥不可用」伪装成「无密钥」）。
 */
class AndroidKeyStore(
    identityDir: File,
    provider: KeyProvider = AndroidKeyProvider(),
) : FfiKeyStore, FfiSecretStore, LocalIdentityCleaner {

    private val store = IdentityFileStore(identityDir, provider)

    // ---- FfiKeyStore ----
    override fun load(keyId: String): ByteArray? = store.loadKey(keyId)

    override fun save(keyId: String, record: ByteArray) = store.saveKey(keyId, record)

    override fun delete(keyId: String): Boolean = store.deleteKey(keyId)

    // ---- FfiSecretStore ----
    override fun get(namespace: FfiSecretNamespace, name: String): ByteArray? =
        store.getSecret(namespace, name)

    override fun put(namespace: FfiSecretNamespace, name: String, value: ByteArray) =
        store.putSecret(namespace, name, value)

    override fun delete(namespace: FfiSecretNamespace, name: String): Boolean =
        store.deleteSecret(namespace, name)

    // ---- LocalIdentityCleaner（wipe 兜底）----
    override fun clearAll() = store.clearAll()
}
