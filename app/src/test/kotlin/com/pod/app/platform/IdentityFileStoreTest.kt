package com.pod.app.platform

import com.pod.core.FfiKeyStoreException
import com.pod.core.FfiSecretNamespace
import java.io.File
import java.nio.file.Files
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `IdentityFileStore` 纯 JVM 测试：用 `javax.crypto` 的临时 AES-256-GCM 密钥模拟主密钥，
 * 验证文件布局/`iv||ct||tag` 格式/AAD 绑定/错误分类/原子写/clearAll/超时看门狗。
 * （AndroidKeyStore 本体需真机/instrumented；此处不依赖 Android。）
 */
class IdentityFileStoreTest {

    // ------------------------------------------------------------------
    // JVM 测试用 AES-GCM KeyProvider（只验证 envelope 语义）
    // ------------------------------------------------------------------

    private class JvmAesGcmKeyProvider : KeyProvider {
        private val key: SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        private val random = SecureRandom()

        var encryptCalls: Int = 0
        var decryptCalls: Int = 0
        var encryptFailure: Throwable? = null
        var decryptFailure: Throwable? = null

        override fun encrypt(plaintext: ByteArray, aad: ByteArray): ByteArray {
            encryptCalls += 1
            encryptFailure?.let { throw it }
            val iv = ByteArray(12).also(random::nextBytes)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
            cipher.updateAAD(aad)
            return iv + cipher.doFinal(plaintext)
        }

        override fun decrypt(envelope: ByteArray, aad: ByteArray): ByteArray {
            decryptCalls += 1
            decryptFailure?.let { throw it }
            if (envelope.size < 28) throw FfiKeyStoreException.Corrupt()
            return try {
                val iv = envelope.copyOfRange(0, 12)
                val ciphertext = envelope.copyOfRange(12, envelope.size)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
                cipher.updateAAD(aad)
                cipher.doFinal(ciphertext)
            } catch (e: AEADBadTagException) {
                throw FfiKeyStoreException.Corrupt()
            } catch (e: GeneralSecurityException) {
                throw FfiKeyStoreException.Unavailable()
            }
        }
    }

    private fun <T> withStore(
        block: (root: File, provider: JvmAesGcmKeyProvider, store: IdentityFileStore) -> T,
    ): T {
        val root = Files.createTempDirectory("pod-identity-test").toFile()
        val provider = JvmAesGcmKeyProvider()
        try {
            return block(root, provider, IdentityFileStore(root, provider))
        } finally {
            root.deleteRecursively()
        }
    }

    private fun keyId(fill: Char = 'A'): String = fill.toString().repeat(22)

    private fun record(
        seedByte: Byte = 0x5A.toByte(),
        version: Byte = 1.toByte(),
        magic: String = "PODK",
    ): ByteArray {
        val out = ByteArray(KEY_RECORD_BYTES)
        magic.toByteArray(Charsets.US_ASCII).copyInto(out, 0)
        out[4] = version
        out[5] = 1 // alg ed25519
        out[6] = 22 // keyIdLen
        for (i in 0 until 22) out[7 + i] = 'K'.code.toByte()
        for (i in 0 until 32) out[29 + i] = seedByte
        return out
    }

    // ------------------------------------------------------------------
    // key 记录
    // ------------------------------------------------------------------

    @Test
    fun keyRecordSaveLoadRoundTripAndFileLayout() = withStore { root, provider, store ->
        val id = keyId()
        val plain = record(seedByte = 0x5A)
        assertEquals(61, plain.size)

        store.saveKey(id, plain)

        val file = File(root, "keys/$id.bin")
        assertTrue(file.isFile)
        assertEquals(12 + 61 + 16, file.length().toInt())
        val onDisk = file.readBytes()
        assertFalse(onDisk.contentEquals(plain))
        // 密文里不得出现明文记录/魔数/整段 seed（0x5A 连续 32 字节）。
        assertFalse(indexOfSubsequence(onDisk, "PODK".toByteArray(Charsets.US_ASCII)) >= 0)
        assertFalse(indexOfSubsequence(onDisk, ByteArray(8) { 0x5A.toByte() }) >= 0)
        assertEquals(1, provider.encryptCalls)

        // 往返（含新 store 实例，模拟进程重启后读回）。
        assertTrue(plain.contentEquals(store.loadKey(id)))
        assertTrue(plain.contentEquals(IdentityFileStore(root, provider).loadKey(id)))
        assertEquals(2, provider.decryptCalls)

        // 删除语义：不存在 → false；删后 load → null。
        assertTrue(store.deleteKey(id))
        assertFalse(store.deleteKey(id))
        assertNull(store.loadKey(id))
        assertFalse(file.exists())
    }

    @Test
    fun keyAadBindsKeyIdAndVersionAndRejectsTamper() = withStore { root, provider, store ->
        val idA = keyId('A')
        val idB = keyId('B')
        store.saveKey(idA, record())

        // 把 A 的密文复制给 B：AAD 不匹配 → Corrupt（不是静默当作无密钥）。
        val keysDir = File(root, "keys")
        File(keysDir, "$idA.bin").copyTo(File(keysDir, "$idB.bin"))
        assertFailsWith<FfiKeyStoreException.Corrupt> { store.loadKey(idB) }

        // 篡改 tag 1 字节 → Corrupt。
        val fileA = File(keysDir, "$idA.bin")
        val tampered = fileA.readBytes()
        tampered[tampered.lastIndex] = (tampered[tampered.lastIndex].toInt() xor 0x01).toByte()
        fileA.writeBytes(tampered)
        assertFailsWith<FfiKeyStoreException.Corrupt> { store.loadKey(idA) }

        // 截断 < 28B → Corrupt。
        fileA.writeBytes(ByteArray(27))
        assertFailsWith<FfiKeyStoreException.Corrupt> { store.loadKey(idA) }

        // 超长 → Corrupt。
        fileA.writeBytes(ByteArray(ENVELOPE_MAX_BYTES + 1))
        assertFailsWith<FfiKeyStoreException.Corrupt> { store.loadKey(idA) }

        // 合法密文但记录版本不符（用 v2 保存会直接被拒；这里验证保存端）。
        assertFailsWith<FfiKeyStoreException.Corrupt> { store.saveKey(idA, record(version = 2)) }
        assertFailsWith<FfiKeyStoreException.Corrupt> { store.saveKey(idA, record().copyOf(60)) }
        assertFailsWith<FfiKeyStoreException.Corrupt> { store.saveKey(idA, record(magic = "NOPE")) }
        assertFailsWith<FfiKeyStoreException.Corrupt> { store.saveKey("short", record()) }
        assertFailsWith<FfiKeyStoreException.Corrupt> { store.saveKey("../evil/../x", record()) }
        assertFailsWith<FfiKeyStoreException.Corrupt> { store.loadKey("short") }
        assertFailsWith<FfiKeyStoreException.Corrupt> { store.deleteKey("short") }
        Unit
    }

    @Test
    fun keyRecordValidationChecksMagicVersionAndLength() {
        assertEquals(1, validateKeyRecord(record()))
        assertFailsWith<FfiKeyStoreException.Corrupt> { validateKeyRecord(record(version = 0)) }
        assertFailsWith<FfiKeyStoreException.Corrupt> { validateKeyRecord(record(version = 2)) }
        assertFailsWith<FfiKeyStoreException.Corrupt> { validateKeyRecord(record(magic = "pODK")) }
        assertFailsWith<FfiKeyStoreException.Corrupt> { validateKeyRecord(ByteArray(60)) }
        assertFailsWith<FfiKeyStoreException.Corrupt> { validateKeyRecord(ByteArray(62)) }
        assertTrue(isValidKeyId("A".repeat(22)))
        assertFalse(isValidKeyId("A".repeat(21)))
        assertFalse(isValidKeyId("A".repeat(23)))
        assertFalse(isValidKeyId("A".repeat(21) + "/"))
        assertTrue(isValidSecretName("abc_DEF-123"))
        assertFalse(isValidSecretName(""))
        assertFalse(isValidSecretName("a".repeat(65)))
        assertFalse(isValidSecretName("../x"))
    }

    @Test
    fun aadStringsMatchContract() {
        assertEquals("pod-v1:${keyId()}:1", String(keyAad(keyId(), 1), Charsets.UTF_8))
        assertEquals("pod-v1:secret:token:name-1", String(secretAad("token", "name-1"), Charsets.UTF_8))
        assertEquals("pod-v1:secret:cursor_hmac:name-1", String(secretAad("cursor_hmac", "name-1"), Charsets.UTF_8))
        assertEquals("token", secretNamespaceWire(FfiSecretNamespace.TOKEN))
        assertEquals("cursor_hmac", secretNamespaceWire(FfiSecretNamespace.CURSOR_HMAC))
    }

    // ------------------------------------------------------------------
    // secret 记录 / clearAll
    // ------------------------------------------------------------------

    @Test
    fun secretRoundTripBindingAndClearAll() = withStore { root, provider, store ->
        val value = """{"accessToken":"tok","refreshToken":"ref"}""".toByteArray(Charsets.UTF_8)
        store.putSecret(FfiSecretNamespace.TOKEN, "name-1", value)

        val file = File(root, "secrets/token/name-1.bin")
        assertTrue(file.isFile)
        assertEquals(12 + value.size + 16, file.length().toInt())
        val onDisk = file.readBytes()
        assertFalse(indexOfSubsequence(onDisk, "accessToken".toByteArray(Charsets.US_ASCII)) >= 0)
        assertTrue(value.contentEquals(store.getSecret(FfiSecretNamespace.TOKEN, "name-1")))

        // 换 namespace / 换 name → AAD 不匹配 → Corrupt。
        val tokenDir = File(root, "secrets/token")
        File(root, "secrets/cursor_hmac").mkdirs()
        file.copyTo(File(root, "secrets/cursor_hmac/name-1.bin"))
        assertFailsWith<FfiKeyStoreException.Corrupt> {
            store.getSecret(FfiSecretNamespace.CURSOR_HMAC, "name-1")
        }
        File(root, "secrets/cursor_hmac/name-2.bin").delete()
        file.copyTo(File(root, "secrets/cursor_hmac/name-2.bin"))
        assertFailsWith<FfiKeyStoreException.Corrupt> {
            store.getSecret(FfiSecretNamespace.CURSOR_HMAC, "name-2")
        }
        tokenDir.listFiles()?.forEach { it.delete() }
        File(root, "secrets/cursor_hmac").deleteRecursively()

        assertFailsWith<FfiKeyStoreException.Corrupt> { store.getSecret(FfiSecretNamespace.TOKEN, "../x") }
        assertFailsWith<FfiKeyStoreException.Corrupt> {
            store.putSecret(FfiSecretNamespace.TOKEN, "bad name", ByteArray(1))
        }

        store.putSecret(FfiSecretNamespace.TOKEN, "name-2", byteArrayOf(1, 2, 3))
        store.saveKey(keyId(), record())
        store.clearAll()
        assertFalse(File(root, "keys").exists())
        assertFalse(File(root, "secrets").exists())
        assertNull(store.loadKey(keyId()))
        assertNull(store.getSecret(FfiSecretNamespace.TOKEN, "name-2"))
        // clearAll 后仍可重新写入（目录按需创建）。
        store.saveKey(keyId(), record())
        assertNotNull(store.loadKey(keyId()))
        Unit
    }

    @Test
    fun deleteSecretReturnsTruthyAndIgnoresMissing() = withStore { _, _, store ->
        assertFalse(store.deleteSecret(FfiSecretNamespace.TOKEN, "nope"))
        store.putSecret(FfiSecretNamespace.TOKEN, "nope", byteArrayOf(9))
        assertTrue(store.deleteSecret(FfiSecretNamespace.TOKEN, "nope"))
        assertFalse(store.deleteSecret(FfiSecretNamespace.TOKEN, "nope"))
        assertNull(store.getSecret(FfiSecretNamespace.TOKEN, "nope"))
    }

    // ------------------------------------------------------------------
    // 错误传播 / I/O 映射
    // ------------------------------------------------------------------

    @Test
    fun providerErrorsPropagateUnchanged() = withStore { _, provider, store ->
        store.saveKey(keyId(), record())

        provider.decryptFailure = FfiKeyStoreException.Invalidated()
        assertFailsWith<FfiKeyStoreException.Invalidated> { store.loadKey(keyId()) }

        provider.decryptFailure = FfiKeyStoreException.Unavailable()
        assertFailsWith<FfiKeyStoreException.Unavailable> { store.loadKey(keyId()) }

        provider.decryptFailure = FfiKeyStoreException.Timeout()
        assertFailsWith<FfiKeyStoreException.Timeout> { store.loadKey(keyId()) }

        provider.decryptFailure = FfiKeyStoreException.Io("io")
        assertFailsWith<FfiKeyStoreException.Io> { store.loadKey(keyId()) }

        provider.decryptFailure = null
        provider.encryptFailure = FfiKeyStoreException.Unavailable()
        assertFailsWith<FfiKeyStoreException.Unavailable> { store.saveKey(keyId(), record()) }

        // 非 FfiKeyStoreException 的运行时不吞（由 UniFFI 走 UnexpectedUniFFICallbackError → Unavailable）。
        provider.encryptFailure = IllegalStateException("boom")
        assertFailsWith<IllegalStateException> { store.saveKey(keyId(), record()) }
        Unit
    }

    @Test
    fun fileIoErrorsMapToIo() {
        val temp = Files.createTempDirectory("pod-identity-io-test").toFile()
        try {
            // root 是普通文件 → keys 目录无法创建 → Io。
            val rootFile = File(temp, "not-a-dir")
            rootFile.writeText("x")
            val store = IdentityFileStore(rootFile, JvmAesGcmKeyProvider())
            assertFailsWith<FfiKeyStoreException.Io> { store.saveKey(keyId(), record()) }
            assertNull(store.loadKey(keyId()))
        } finally {
            temp.deleteRecursively()
        }
    }

    // ------------------------------------------------------------------
    // 2s 看门狗（可注入短超时）
    // ------------------------------------------------------------------

    @Test
    fun timeoutGuardReturnsTimeoutAndUnwrapsErrors() {
        val slowGuard = KeyStoreTimeoutGuard(timeoutMs = 40L)
        assertFailsWith<FfiKeyStoreException.Timeout> {
            slowGuard.execute {
                Thread.sleep(500L)
            }
        }

        val guard = KeyStoreTimeoutGuard(timeoutMs = 2_000L)
        assertEquals(42, guard.execute { 42 })
        assertFailsWith<FfiKeyStoreException.Invalidated> {
            guard.execute { throw FfiKeyStoreException.Invalidated() }
        }
        assertFailsWith<IllegalStateException> {
            guard.execute { throw IllegalStateException("boom") }
        }
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private fun indexOfSubsequence(haystack: ByteArray, needle: ByteArray): Int {
        if (needle.isEmpty()) return 0
        outer@ for (i in 0..(haystack.size - needle.size)) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
    }
}
