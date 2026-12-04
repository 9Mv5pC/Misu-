package com.example.misu.coresecurity

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.example.misu.model.SavedClientSession
import com.example.misu.util.MisuLogger
import java.io.File
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * AEAD cipher abstraction for encrypting persisted client session-resume records.
 * Production uses [AndroidKeyStoreResumeCipher] (hardware-backed AES-256-GCM when available)
 * and never falls back to plaintext storage.
 */
interface ResumeBlobCipher {
    fun encrypt(plaintext: ByteArray, aad: ByteArray): ByteArray
    fun decrypt(blob: ByteArray, aad: ByteArray): ByteArray
}

class AndroidKeyStoreResumeCipher(
    private val keyAlias: String = DEFAULT_KEY_ALIAS
) : ResumeBlobCipher {

    @Synchronized
    private fun getOrCreateSecretKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = ks.getEntry(keyAlias, null) as? KeyStore.SecretKeyEntry
        if (existing != null) {
            return existing.secretKey
        }
        val keyGenerator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            "AndroidKeyStore"
        )
        val spec = KeyGenParameterSpec.Builder(
            keyAlias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()
        keyGenerator.init(spec)
        return keyGenerator.generateKey()
    }

    override fun encrypt(plaintext: ByteArray, aad: ByteArray): ByteArray {
        val secretKey = getOrCreateSecretKey()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey)
        cipher.updateAAD(aad)
        val iv = cipher.iv
        require(iv.size in 12..32) { "Unexpected GCM IV length ${iv.size}" }
        val ciphertext = cipher.doFinal(plaintext)
        return ByteArray(2 + iv.size + ciphertext.size).apply {
            this[0] = FORMAT_VERSION
            this[1] = iv.size.toByte()
            System.arraycopy(iv, 0, this, 2, iv.size)
            System.arraycopy(ciphertext, 0, this, 2 + iv.size, ciphertext.size)
        }
    }

    override fun decrypt(blob: ByteArray, aad: ByteArray): ByteArray {
        require(blob.size > 16) { "Truncated encrypted resume blob" }
        require(blob[0] == FORMAT_VERSION) { "Unsupported resume blob format ${blob[0]}" }
        val ivLen = blob[1].toInt() and 0xFF
        require(ivLen in 12..32 && blob.size > 2 + ivLen + 16) { "Invalid IV length $ivLen" }
        val iv = blob.copyOfRange(2, 2 + ivLen)
        val ciphertext = blob.copyOfRange(2 + ivLen, blob.size)
        val secretKey = getOrCreateSecretKey()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(128, iv))
        cipher.updateAAD(aad)
        return cipher.doFinal(ciphertext)
    }

    companion object {
        private const val DEFAULT_KEY_ALIAS = "misu_client_session_resume_aes256"
        private const val FORMAT_VERSION: Byte = 1
    }
}

/**
 * Encrypted at-rest store for Client session-resume credentials and persistent device ID.
 * Never writes plaintext session secrets, cert pins, or resume keys to disk.
 */
class ClientSessionResumeStore(
    private val context: Context,
    private val cipher: ResumeBlobCipher = AndroidKeyStoreResumeCipher(),
    private val storageFile: File = File(context.filesDir, "misu_resume_session.enc")
) {
    private val aad = "misu-client-resume-v1".toByteArray(StandardCharsets.UTF_8)

    @Synchronized
    fun getOrCreateStableDeviceId(): String {
        val prefs = context.getSharedPreferences(IDENTITY_PREFS, Context.MODE_PRIVATE)
        val existing = prefs.getString(KEY_DEVICE_ID, null)?.trim()
        if (!existing.isNullOrEmpty()) return existing
        val generated = "dev-" + UUID.randomUUID().toString().replace("-", "").take(10)
        prefs.edit().putString(KEY_DEVICE_ID, generated).apply()
        return generated
    }

    @Synchronized
    fun saveSession(session: SavedClientSession): Boolean {
        return try {
            val plaintext = session.toJsonString().toByteArray(StandardCharsets.UTF_8)
            val encrypted = cipher.encrypt(plaintext, aad)
            plaintext.fill(0)
            storageFile.parentFile?.mkdirs()
            val tmpFile = File(storageFile.parentFile, "${storageFile.name}.tmp")
            tmpFile.writeBytes(encrypted)
            if (storageFile.exists()) {
                storageFile.delete()
            }
            if (!tmpFile.renameTo(storageFile)) {
                storageFile.writeBytes(encrypted)
                tmpFile.delete()
            }
            MisuLogger.logSecurity(
                true,
                "RESUME_STORE",
                "Saved encrypted resume metadata for session ${session.hostSessionId}"
            )
            true
        } catch (e: Throwable) {
            MisuLogger.logSecurity(
                false,
                "RESUME_STORE",
                "Failed to encrypt resume metadata (failing closed, nothing written in plaintext): ${e.message}"
            )
            false
        }
    }

    @Synchronized
    fun loadSession(): SavedClientSession? {
        if (!storageFile.exists() || storageFile.length() == 0L) return null
        return try {
            val blob = storageFile.readBytes()
            val plaintextBytes = cipher.decrypt(blob, aad)
            val json = String(plaintextBytes, StandardCharsets.UTF_8)
            plaintextBytes.fill(0)
            SavedClientSession.fromJsonString(json).getOrNull()
        } catch (e: Throwable) {
            MisuLogger.logSecurity(
                false,
                "RESUME_STORE",
                "Could not decrypt saved resume session: ${e.message}"
            )
            null
        }
    }

    @Synchronized
    fun clearSession() {
        runCatching {
            if (storageFile.exists()) {
                val len = storageFile.length().toInt().coerceIn(0, 64 * 1024)
                if (len > 0) {
                    storageFile.writeBytes(ByteArray(len))
                }
                storageFile.delete()
            }
            val tmpFile = File(storageFile.parentFile, "${storageFile.name}.tmp")
            if (tmpFile.exists()) {
                tmpFile.delete()
            }
        }
        MisuLogger.logInfo("RESUME_STORE", "Cleared saved client session resume metadata")
    }

    companion object {
        private const val IDENTITY_PREFS = "misu_device_identity"
        private const val KEY_DEVICE_ID = "local_device_id"
    }
}
