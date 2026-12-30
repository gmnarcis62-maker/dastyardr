package com.example.core.backup

/**
 * Versioned, portable encrypted backup format specification for Doctor Assistant (`DABK` v1).
 *
 * Binary layout:
 *  - [4 bytes]  ASCII magic: "DABK"
 *  - [2 bytes]  Format version (big-endian uint16, currently 1)
 *  - [4 bytes]  UTF-8 JSON header length (big-endian uint32, bounded 1..16_384)
 *  - [N bytes]  Canonical UTF-8 JSON [BackupHeader]
 *  - Repeated [BackupHeader.chunkCount] times:
 *      - [4 bytes]  Chunk ciphertext+tag length (big-endian uint32)
 *      - [L bytes]  AES-256-GCM ciphertext + 128-bit authentication tag
 *        AAD = SHA-256(magic || versionBytes || headerLenBytes || headerJsonBytes)
 *              || chunkIndex (8 bytes BE) || isLastChunk (1 byte: 0x01 / 0x00)
 *  - EOF (any trailing bytes are strictly rejected).
 */
object BackupFormatConstants {
    val MAGIC_BYTES: ByteArray = byteArrayOf('D'.code.toByte(), 'A'.code.toByte(), 'B'.code.toByte(), 'K'.code.toByte())
    const val FORMAT_VERSION: Int = 1
    const val APP_ID: String = "com.aistudio.doctorassistant.qvxkmp"
    const val CURRENT_DB_SCHEMA_VERSION: Int = 2
    const val FILE_EXTENSION: String = "dabak"
    const val MIME_TYPE: String = "application/octet-stream"

    const val KDF_PBKDF2_HMAC_SHA256: String = "PBKDF2_HMAC_SHA256"
    const val CIPHER_AES_256_GCM: String = "AES_256_GCM"

    // OWASP-aligned baseline for PBKDF2-HMAC-SHA256 (strong offline brute-force resistance).
    const val DEFAULT_KDF_ITERATIONS: Int = 600_000
    const val MIN_ALLOWED_KDF_ITERATIONS: Int = 100_000
    const val MAX_ALLOWED_KDF_ITERATIONS: Int = 2_000_000

    const val SALT_LENGTH_BYTES: Int = 32 // 256-bit salt
    const val KEY_LENGTH_BITS: Int = 256
    const val GCM_NONCE_LENGTH_BYTES: Int = 12 // 96-bit nonce
    const val GCM_TAG_LENGTH_BITS: Int = 128 // 128-bit auth tag
    const val GCM_TAG_LENGTH_BYTES: Int = 16

    const val DEFAULT_CHUNK_SIZE_BYTES: Int = 64 * 1024 // 64 KiB
    const val MIN_CHUNK_SIZE_BYTES: Int = 16 * 1024
    const val MAX_CHUNK_SIZE_BYTES: Int = 1024 * 1024

    const val MAX_HEADER_BYTES: Int = 16 * 1024
    const val MAX_PAYLOAD_BYTES: Long = 256L * 1024L * 1024L // 256 MiB hard safety bound
    const val MAX_CHUNKS: Int = 65_536

    // Inner archive entry allowlist (strict anti Zip-Slip / unexpected file protection)
    const val ENTRY_MANIFEST: String = "manifest.json"
    const val ENTRY_DATABASE: String = "database.db"
    const val ENTRY_SETTINGS: String = "settings.json"
    const val MAX_MANIFEST_BYTES: Long = 256L * 1024L
    const val MAX_SETTINGS_BYTES: Long = 256L * 1024L
    const val MAX_EXTRACTED_DB_BYTES: Long = 240L * 1024L * 1024L
}

data class BackupHeader(
    val formatVersion: Int,
    val appId: String,
    val schemaVersion: Int,
    val kdfAlgorithm: String,
    val kdfIterations: Int,
    val saltBase64: String,
    val cipherAlgorithm: String,
    val chunkSizeBytes: Int,
    val baseNonceBase64: String,
    val chunkCount: Int,
    val payloadPlainSize: Long,
    val createdAtEpochMs: Long,
    val createdDateJalali: String
)

data class BackupSettingsPayload(
    val doctorName: String = "",
    val clinicName: String = "",
    val medicalCouncilCode: String = "",
    val themeMode: String = "SYSTEM",
    val selectedSpeechEngine: String = "VOSK_OFFLINE",
    val speechSelectionMode: String = "AUTO",
    val autoFallbackToOffline: Boolean = true,
    val onlineAudioConsentGranted: Boolean = false,
    val ditfaMonthlyQuotaLimit: Int = 500,
    val ditfaMonthlyQuotaUsed: Int = 0
)

/**
 * Stored ONLY inside the authenticated AES-256-GCM encrypted payload.
 * [snapshotDbKeyBase64] is a fresh ephemeral 256-bit key protecting `database.db`
 * while staged on disk so patient data is never written in plaintext even transiently.
 */
data class BackupManifest(
    val backupFormatVersion: Int,
    val appId: String,
    val dbSchemaVersion: Int,
    val createdAtEpochMs: Long,
    val createdDateJalali: String,
    val tableRowCounts: Map<String, Long>,
    val databaseSizeBytes: Long,
    val dbSha256Hex: String,
    val settingsSha256Hex: String,
    val snapshotDbKeyBase64: String,
    val apiTokenExcludedForSecurity: Boolean = true
)

data class LastBackupMetadata(
    val createdAtEpochMs: Long = 0L,
    val createdDateJalali: String = "",
    val sizeBytes: Long = 0L,
    val fileName: String = ""
)

data class BackupProgress(
    val stageFa: String,
    val fraction: Float
)

enum class BackupErrorCode {
    WEAK_PASSWORD,
    RATE_LIMITED,
    INVALID_FORMAT,
    UNSUPPORTED_VERSION,
    INVALID_PARAMETERS,
    WRONG_PASSWORD_OR_TAMPERED,
    TRUNCATED_OR_CORRUPTED,
    ARCHIVE_VALIDATION_FAILED,
    DATABASE_INTEGRITY_FAILED,
    SCHEMA_VERSION_UNSUPPORTED,
    IO_ERROR,
    CANCELLED,
    KEYSTORE_UNAVAILABLE,
    RESTORE_SWAP_FAILED_ROLLED_BACK
}

data class BackupInspectionSummary(
    val formatVersion: Int,
    val dbSchemaVersion: Int,
    val createdAtEpochMs: Long,
    val createdDateJalali: String,
    val fileSizeBytes: Long,
    val tableRowCounts: Map<String, Long>,
    val totalRecords: Long,
    val doctorName: String,
    val clinicName: String,
    val apiTokenExcludedForSecurity: Boolean
)

sealed interface BackupCreateResult {
    data class Success(
        val metadata: LastBackupMetadata,
        val tableRowCounts: Map<String, Long>,
        val totalRecords: Long
    ) : BackupCreateResult

    data class Failure(
        val code: BackupErrorCode,
        val messageFa: String
    ) : BackupCreateResult
}

sealed interface BackupInspectResult {
    data class Valid(val summary: BackupInspectionSummary) : BackupInspectResult

    data class Failure(
        val code: BackupErrorCode,
        val messageFa: String,
        val retryAfterSeconds: Long = 0L
    ) : BackupInspectResult
}

sealed interface BackupRestoreResult {
    data class Success(
        val summary: BackupInspectionSummary,
        val settingsRestored: Boolean
    ) : BackupRestoreResult

    data class Failure(
        val code: BackupErrorCode,
        val messageFa: String,
        val existingDataPreserved: Boolean = true,
        val retryAfterSeconds: Long = 0L
    ) : BackupRestoreResult
}
