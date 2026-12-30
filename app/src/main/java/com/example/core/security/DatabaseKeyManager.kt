package com.example.core.security

import android.content.Context
import java.io.File
import java.security.SecureRandom

enum class DatabaseKeyFailureReason {
    KEYSTORE_UNAVAILABLE,
    WRAPPED_KEY_CORRUPTED,
    KEY_LOST_FOR_EXISTING_DATABASE
}

sealed interface DatabaseKeyStatus {
    /**
     * Caller MUST wipe [passphraseBytes] via [SecureFileUtils.wipeBytes] once passed
     * to SQLCipher (or rely on `clearPassphrase = true` in SupportOpenHelperFactory).
     */
    data class Ready(val passphraseBytes: ByteArray) : DatabaseKeyStatus

    data class Unavailable(
        val reason: DatabaseKeyFailureReason,
        val userMessageFa: String,
        val hasExistingEncryptedDb: Boolean
    ) : DatabaseKeyStatus
}

/**
 * Generates and protects the 256-bit SQLCipher database key using Android Keystore (AES-256-GCM).
 *
 * Strict safety guarantees:
 * - Zero hardcoded keys or static passphrases in code, resources, or APK.
 * - Wrapped key blob is stored in `noBackupFilesDir` (excluded from cloud backup & device transfer).
 * - If an encrypted database OR wrapped key blob already exists and decryption fails (or the
 *   Keystore key vanished/invalidated), this manager NEVER generates a new key and NEVER wipes
 *   the database; instead it returns [DatabaseKeyStatus.Unavailable] so the app enters a safe
 *   recovery lock screen with zero silent data loss.
 */
class DatabaseKeyManager(
    private val noBackupDir: File,
    private val keyVault: SecretVault,
    private val encryptedDbFileProvider: () -> File,
    private val secureRandom: SecureRandom = SecureRandom()
) {
    constructor(
        context: Context,
        encryptedDbName: String,
        keyVault: SecretVault = KeystoreCryptoManager(KeystoreCryptoManager.DB_WRAP_KEY_ALIAS)
    ) : this(
        noBackupDir = context.noBackupFilesDir,
        keyVault = keyVault,
        encryptedDbFileProvider = { context.getDatabasePath(encryptedDbName) }
    )

    private val wrappedKeyFile: File
        get() = File(noBackupDir, WRAPPED_KEY_FILE_NAME)

    fun hasWrappedKeyFile(): Boolean = wrappedKeyFile.exists() && wrappedKeyFile.length() > 0L

    fun obtainDatabaseKey(): DatabaseKeyStatus {
        val dbExists = encryptedDbFileProvider().let { it.exists() && it.length() > 0L }
        val keyBlobExists = wrappedKeyFile.exists()

        // Case 1: Key blob already exists — strictly decrypt it, NEVER regenerate!
        if (keyBlobExists) {
            val cipherBlob = runCatching { wrappedKeyFile.readBytes() }.getOrElse {
                return DatabaseKeyStatus.Unavailable(
                    reason = DatabaseKeyFailureReason.WRAPPED_KEY_CORRUPTED,
                    userMessageFa = "فایل کلید رمزنگاری پایگاه داده قابل خواندن نیست. برای جلوگیری از ازبین‌رفتن پرونده‌های بیماران، دیتابیس جدید ساخته نشد.",
                    hasExistingEncryptedDb = dbExists
                )
            }
            val decryptRes = keyVault.decryptBytesStrict(cipherBlob)
            val rawKey = decryptRes.getOrNull()
            if (rawKey == null || rawKey.size != RAW_KEY_LENGTH_BYTES) {
                SecureFileUtils.wipeBytes(rawKey)
                val reason = if (!keyVault.hasMasterKey()) {
                    DatabaseKeyFailureReason.KEY_LOST_FOR_EXISTING_DATABASE
                } else {
                    DatabaseKeyFailureReason.WRAPPED_KEY_CORRUPTED
                }
                return DatabaseKeyStatus.Unavailable(
                    reason = reason,
                    userMessageFa = "کلید امنیتی Android Keystore برای باز کردن پایگاه داده رمزنگاری‌شده در دسترس نیست یا نامعتبر شده است. اطلاعات قبلی دست‌نخورده باقی مانده‌اند.",
                    hasExistingEncryptedDb = dbExists
                )
            }
            val hexPassphrase = bytesToHexAscii(rawKey)
            SecureFileUtils.wipeBytes(rawKey)
            return DatabaseKeyStatus.Ready(hexPassphrase)
        }

        // Case 2: Encrypted DB exists, but wrapped key blob is missing — refuse to create a new key!
        if (dbExists) {
            return DatabaseKeyStatus.Unavailable(
                reason = DatabaseKeyFailureReason.KEY_LOST_FOR_EXISTING_DATABASE,
                userMessageFa = "پایگاه داده رمزنگاری‌شده روی دستگاه وجود دارد اما کلید آن یافت نشد. برای حفظ داده‌های قبلی، هیچ دیتابیس جدید و خالی ساخته نشد.",
                hasExistingEncryptedDb = true
            )
        }

        // Case 3: Clean install or first-time migration from plaintext DB -> create fresh 256-bit key
        if (!keyVault.isHardwareBackedAvailable()) {
            return DatabaseKeyStatus.Unavailable(
                reason = DatabaseKeyFailureReason.KEYSTORE_UNAVAILABLE,
                userMessageFa = "سرویس Android Keystore در این دستگاه در دسترس نیست.",
                hasExistingEncryptedDb = false
            )
        }

        val freshRawKey = ByteArray(RAW_KEY_LENGTH_BYTES)
        secureRandom.nextBytes(freshRawKey)
        return try {
            val wrappedBlob = keyVault.encryptBytes(freshRawKey)
            SecureFileUtils.writeAtomicWithSync(wrappedKeyFile, wrappedBlob)

            // Round-trip verification before ever trusting this key to encrypt patient records
            val verifyBytes = keyVault.decryptBytesStrict(wrappedKeyFile.readBytes()).getOrThrow()
            val matches = verifyBytes.contentEquals(freshRawKey)
            SecureFileUtils.wipeBytes(verifyBytes)
            if (!matches) {
                SecureFileUtils.secureDelete(wrappedKeyFile)
                return DatabaseKeyStatus.Unavailable(
                    reason = DatabaseKeyFailureReason.WRAPPED_KEY_CORRUPTED,
                    userMessageFa = "بررسی صحت کلید جدید ناموفق بود.",
                    hasExistingEncryptedDb = false
                )
            }

            val hexPassphrase = bytesToHexAscii(freshRawKey)
            DatabaseKeyStatus.Ready(hexPassphrase)
        } catch (_: Throwable) {
            SecureFileUtils.secureDelete(wrappedKeyFile)
            DatabaseKeyStatus.Unavailable(
                reason = DatabaseKeyFailureReason.KEYSTORE_UNAVAILABLE,
                userMessageFa = "ایجاد یا ذخیره‌سازی امن کلید رمزنگاری پایگاه داده با خطا مواجه شد.",
                hasExistingEncryptedDb = false
            )
        } finally {
            SecureFileUtils.wipeBytes(freshRawKey)
        }
    }

    /**
     * Converts 32 random bytes to 64 lowercase ASCII hex bytes so the passphrase is
     * deterministic and 100% safe across SQLCipher PRAGMA/API boundaries.
     */
    private fun bytesToHexAscii(bytes: ByteArray): ByteArray {
        val hexChars = "0123456789abcdef"
        val out = ByteArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = hexChars[v ushr 4].code.toByte()
            out[i * 2 + 1] = hexChars[v and 0x0F].code.toByte()
        }
        return out
    }

    companion object {
        const val WRAPPED_KEY_FILE_NAME = "doctor_assistant_db_key.wrapped"
        const val RAW_KEY_LENGTH_BYTES = 32 // 256-bit key
    }
}
