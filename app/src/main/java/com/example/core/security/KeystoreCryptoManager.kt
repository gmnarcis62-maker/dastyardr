package com.example.core.security

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import android.util.Base64
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec

enum class KeySecurityTier {
    STRONGBOX,
    TRUSTED_ENVIRONMENT,
    SOFTWARE,
    UNKNOWN
}

data class KeystoreHardwareReport(
    val keystoreAccessible: Boolean,
    val keyExists: Boolean,
    val isInsideSecureHardware: Boolean,
    val securityTier: KeySecurityTier,
    val deviceSupportsStrongBox: Boolean
)

/**
 * Protects sensitive local secrets (e.g., optional user-entered Ditfa token, sensitive notes)
 * using AES-256-GCM backed by the Android Keystore hardware/OS-protected key storage.
 * Compatible with Android 7/8+ (API 24+). Zero hardcoded keys ever exist in code or APK.
 */
interface SecretVault {
    fun encrypt(plainText: String): String
    fun decrypt(encodedCipherText: String): String?
    fun encryptBytes(plainBytes: ByteArray): ByteArray =
        Base64.decode(encrypt(Base64.encodeToString(plainBytes, Base64.NO_WRAP)), Base64.NO_WRAP)
    fun decryptBytesStrict(cipherBytes: ByteArray): Result<ByteArray> = runCatching {
        val text = decrypt(Base64.encodeToString(cipherBytes, Base64.NO_WRAP))
            ?: throw IllegalStateException("رمزگشایی ناموفق بود.")
        Base64.decode(text, Base64.NO_WRAP)
    }
    fun isHardwareBackedAvailable(): Boolean
    fun hasMasterKey(): Boolean
}

class KeystoreCryptoManager(
    private val keyAlias: String = DEFAULT_KEY_ALIAS
) : SecretVault {

    override fun encrypt(plainText: String): String {
        val plainBytes = plainText.toByteArray(StandardCharsets.UTF_8)
        return try {
            val payload = encryptBytes(plainBytes)
            Base64.encodeToString(payload, Base64.NO_WRAP)
        } finally {
            plainBytes.fill(0)
        }
    }

    override fun decrypt(encodedCipherText: String): String? {
        if (encodedCipherText.isBlank()) return null
        val payload = runCatching { Base64.decode(encodedCipherText, Base64.NO_WRAP) }.getOrNull()
            ?: return null
        val result = decryptBytesStrict(payload)
        val decrypted = result.getOrNull() ?: return null
        return try {
            String(decrypted, StandardCharsets.UTF_8)
        } finally {
            decrypted.fill(0)
        }
    }

    override fun encryptBytes(plainBytes: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey())
        val iv = cipher.iv
        val cipherBytes = cipher.doFinal(plainBytes)
        val payload = ByteArray(iv.size + cipherBytes.size)
        System.arraycopy(iv, 0, payload, 0, iv.size)
        System.arraycopy(cipherBytes, 0, payload, iv.size, cipherBytes.size)
        return payload
    }

    override fun decryptBytesStrict(cipherBytes: ByteArray): Result<ByteArray> {
        return runCatching {
            if (cipherBytes.size <= GCM_IV_LENGTH_BYTES) {
                throw IllegalArgumentException("داده رمزنگاری‌شده آسیب دیده یا ناقص است.")
            }
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            val existingEntry = keyStore.getEntry(keyAlias, null) as? KeyStore.SecretKeyEntry
                ?: throw IllegalStateException("کلید Android Keystore یافت نشد یا نامعتبر شده است.")
            val iv = cipherBytes.copyOfRange(0, GCM_IV_LENGTH_BYTES)
            val body = cipherBytes.copyOfRange(GCM_IV_LENGTH_BYTES, cipherBytes.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                existingEntry.secretKey,
                GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv)
            )
            cipher.doFinal(body)
        }
    }

    /**
     * Checks whether the OS `AndroidKeyStore` service is accessible.
     * Note: This does NOT verify hardware TEE/StrongBox backing; call [inspectHardwareSecurity]
     * for true `KeyInfo.isInsideSecureHardware` and security-level reporting.
     */
    override fun isHardwareBackedAvailable(): Boolean = runCatching {
        KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        true
    }.getOrDefault(false)

    /**
     * Queries the actual Android Keystore key attributes (`KeyInfo.isInsideSecureHardware` and
     * API 31+ `securityLevel`) plus device StrongBox feature support.
     */
    fun inspectHardwareSecurity(context: Context? = null): KeystoreHardwareReport {
        val supportsStrongBox = if (context != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching {
                context.packageManager.hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE)
            }.getOrDefault(false)
        } else {
            false
        }
        val keyStore = runCatching {
            KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        }.getOrNull() ?: return KeystoreHardwareReport(
            keystoreAccessible = false,
            keyExists = false,
            isInsideSecureHardware = false,
            securityTier = KeySecurityTier.UNKNOWN,
            deviceSupportsStrongBox = supportsStrongBox
        )
        val keyExists = runCatching { keyStore.containsAlias(keyAlias) }.getOrDefault(false)
        if (!keyExists) {
            return KeystoreHardwareReport(
                keystoreAccessible = true,
                keyExists = false,
                isInsideSecureHardware = false,
                securityTier = KeySecurityTier.UNKNOWN,
                deviceSupportsStrongBox = supportsStrongBox
            )
        }
        return runCatching {
            val existing = keyStore.getEntry(keyAlias, null) as? KeyStore.SecretKeyEntry
                ?: return@runCatching KeystoreHardwareReport(
                    keystoreAccessible = true,
                    keyExists = true,
                    isInsideSecureHardware = false,
                    securityTier = KeySecurityTier.UNKNOWN,
                    deviceSupportsStrongBox = supportsStrongBox
                )
            val factory = SecretKeyFactory.getInstance(existing.secretKey.algorithm, ANDROID_KEYSTORE)
            val info = factory.getKeySpec(existing.secretKey, KeyInfo::class.java) as KeyInfo
            val tier = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                when (info.securityLevel) {
                    KeyProperties.SECURITY_LEVEL_STRONGBOX -> KeySecurityTier.STRONGBOX
                    KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT -> KeySecurityTier.TRUSTED_ENVIRONMENT
                    KeyProperties.SECURITY_LEVEL_SOFTWARE -> KeySecurityTier.SOFTWARE
                    else -> KeySecurityTier.UNKNOWN
                }
            } else {
                @Suppress("DEPRECATION")
                if (info.isInsideSecureHardware) KeySecurityTier.TRUSTED_ENVIRONMENT else KeySecurityTier.SOFTWARE
            }
            @Suppress("DEPRECATION")
            val insideHardware = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                tier == KeySecurityTier.STRONGBOX || tier == KeySecurityTier.TRUSTED_ENVIRONMENT
            } else {
                info.isInsideSecureHardware
            }
            KeystoreHardwareReport(
                keystoreAccessible = true,
                keyExists = true,
                isInsideSecureHardware = insideHardware,
                securityTier = tier,
                deviceSupportsStrongBox = supportsStrongBox
            )
        }.getOrElse {
            KeystoreHardwareReport(
                keystoreAccessible = true,
                keyExists = true,
                isInsideSecureHardware = false,
                securityTier = KeySecurityTier.UNKNOWN,
                deviceSupportsStrongBox = supportsStrongBox
            )
        }
    }

    override fun hasMasterKey(): Boolean = runCatching {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        keyStore.containsAlias(keyAlias)
    }.getOrDefault(false)

    /**
     * Generates/returns the AES-256-GCM key without ever overwriting an existing key.
     */
    fun getOrCreateSecretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existingKey = keyStore.getEntry(keyAlias, null) as? KeyStore.SecretKeyEntry
        if (existingKey != null) return existingKey.secretKey

        val keyGenerator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            ANDROID_KEYSTORE
        )
        val spec = KeyGenParameterSpec.Builder(
            keyAlias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(AES_KEY_SIZE_BITS)
            .setRandomizedEncryptionRequired(true)
            .build()
        keyGenerator.init(spec)
        return keyGenerator.generateKey()
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val DEFAULT_KEY_ALIAS = "doctor_assistant_master_aes_key_v1"
        const val DB_WRAP_KEY_ALIAS = "doctor_assistant_db_wrap_key_v1"
        const val AUDIO_AES_KEY_ALIAS = "doctor_assistant_audio_aes_key_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_IV_LENGTH_BYTES = 12
        private const val GCM_TAG_LENGTH_BITS = 128
        private const val AES_KEY_SIZE_BITS = 256
    }
}
