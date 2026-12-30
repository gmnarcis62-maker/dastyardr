package com.example.core.backup

import com.example.core.security.SecureFileUtils
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

class BackupFormatException(
    val code: BackupErrorCode,
    val messageFa: String
) : Exception(messageFa)

/**
 * Pure JCA/JVM cryptographic container engine for portable `DABK` v1 backups.
 *
 * Uses strictly standard algorithms:
 * - Key derivation: PBKDF2WithHmacSHA256 (32-byte random salt, 600,000 default iterations)
 * - Authenticated encryption: AES-256-GCM (chunked streaming, 128-bit tag per chunk)
 * - Nonce uniqueness: fresh 96-bit random base nonce XOR big-endian uint64 chunk index
 * - Integrity binding: SHA-256 digest of exact preamble + header JSON + chunkIndex + isLastChunk
 *   supplied as GCM AAD for every chunk.
 */
class BackupCryptoEngine(
    private val secureRandom: SecureRandom = SecureRandom(),
    private val defaultKdfIterations: Int = BackupFormatConstants.DEFAULT_KDF_ITERATIONS,
    private val defaultChunkSizeBytes: Int = BackupFormatConstants.DEFAULT_CHUNK_SIZE_BYTES
) {
    private val moshi: Moshi = Moshi.Builder()
        .addLast(KotlinJsonAdapterFactory())
        .build()

    private val headerAdapter = moshi.adapter(BackupHeader::class.java)

    /**
     * Reads and validates only the unencrypted versioned envelope header without loading payload.
     */
    fun readHeader(inputStream: InputStream): Pair<BackupHeader, ByteArray> {
        val dataIn = DataInputStream(inputStream)
        val magic = ByteArray(BackupFormatConstants.MAGIC_BYTES.size)
        try {
            dataIn.readFully(magic)
        } catch (_: EOFException) {
            throw BackupFormatException(
                BackupErrorCode.INVALID_FORMAT,
                "فایل انتخاب‌شده خالی یا نامعتبر است."
            )
        }
        if (!magic.contentEquals(BackupFormatConstants.MAGIC_BYTES)) {
            throw BackupFormatException(
                BackupErrorCode.INVALID_FORMAT,
                "این فایل یک پشتیبان معتبر Doctor Assistant نیست."
            )
        }

        val version = try {
            dataIn.readUnsignedShort()
        } catch (_: EOFException) {
            throw BackupFormatException(
                BackupErrorCode.TRUNCATED_OR_CORRUPTED,
                "ساختار فایل پشتیبان ناقص است."
            )
        }
        if (version != BackupFormatConstants.FORMAT_VERSION) {
            throw BackupFormatException(
                BackupErrorCode.UNSUPPORTED_VERSION,
                "نسخه قالب این فایل پشتیبان ($version) توسط این نسخه از برنامه پشتیبانی نمی‌شود."
            )
        }

        val headerLen = try {
            dataIn.readInt()
        } catch (_: EOFException) {
            throw BackupFormatException(
                BackupErrorCode.TRUNCATED_OR_CORRUPTED,
                "طول سربرگ فایل پشتیبان ناقص است."
            )
        }
        if (headerLen <= 0 || headerLen > BackupFormatConstants.MAX_HEADER_BYTES) {
            throw BackupFormatException(
                BackupErrorCode.INVALID_PARAMETERS,
                "اندازه سربرگ فایل پشتیبان خارج از بازه مجاز است."
            )
        }

        val headerBytes = ByteArray(headerLen)
        try {
            dataIn.readFully(headerBytes)
        } catch (_: EOFException) {
            throw BackupFormatException(
                BackupErrorCode.TRUNCATED_OR_CORRUPTED,
                "سربرگ فایل پشتیبان ناقص یا آسیب‌دیده است."
            )
        }

        val headerJson = String(headerBytes, StandardCharsets.UTF_8)
        val header = runCatching { headerAdapter.fromJson(headerJson) }.getOrNull()
            ?: throw BackupFormatException(
                BackupErrorCode.INVALID_FORMAT,
                "اطلاعات سربرگ فایل پشتیبان قابل خواندن نیست."
            )

        validateHeaderParameters(header, version)
        val headerDigest = computeHeaderDigest(version, headerLen, headerBytes)
        return header to headerDigest
    }

    /**
     * Encrypts [plainPayloadFile] into [outputStream] using a freshly derived key from [passwordChars].
     * Caller owns [outputStream] closing; [passwordChars] is NOT mutated by this method so callers
     * can wipe it cleanly in their own `finally` block.
     */
    fun encryptPayloadToStream(
        plainPayloadFile: File,
        outputStream: OutputStream,
        passwordChars: CharArray,
        schemaVersion: Int,
        createdAtEpochMs: Long,
        createdDateJalali: String,
        kdfIterations: Int = defaultKdfIterations,
        chunkSizeBytes: Int = defaultChunkSizeBytes,
        onProgress: (Float) -> Unit = {}
    ): BackupHeader {
        require(plainPayloadFile.exists() && plainPayloadFile.length() > 0L) {
            "داده پشتیبان برای رمزنگاری موجود نیست."
        }
        val plainSize = plainPayloadFile.length()
        if (plainSize > BackupFormatConstants.MAX_PAYLOAD_BYTES) {
            throw BackupFormatException(
                BackupErrorCode.INVALID_PARAMETERS,
                "حجم داده پشتیبان از سقف مجاز امنیتی بیشتر است."
            )
        }

        val chunkCountLong = (plainSize + chunkSizeBytes - 1L) / chunkSizeBytes
        if (chunkCountLong <= 0L || chunkCountLong > BackupFormatConstants.MAX_CHUNKS) {
            throw BackupFormatException(
                BackupErrorCode.INVALID_PARAMETERS,
                "تعداد قطعات فایل پشتیبان خارج از محدوده مجاز است."
            )
        }
        val chunkCount = chunkCountLong.toInt()

        val salt = ByteArray(BackupFormatConstants.SALT_LENGTH_BYTES).also { secureRandom.nextBytes(it) }
        val baseNonce = ByteArray(BackupFormatConstants.GCM_NONCE_LENGTH_BYTES).also { secureRandom.nextBytes(it) }

        val header = BackupHeader(
            formatVersion = BackupFormatConstants.FORMAT_VERSION,
            appId = BackupFormatConstants.APP_ID,
            schemaVersion = schemaVersion,
            kdfAlgorithm = BackupFormatConstants.KDF_PBKDF2_HMAC_SHA256,
            kdfIterations = kdfIterations,
            saltBase64 = encodeBase64NoPad(salt),
            cipherAlgorithm = BackupFormatConstants.CIPHER_AES_256_GCM,
            chunkSizeBytes = chunkSizeBytes,
            baseNonceBase64 = encodeBase64NoPad(baseNonce),
            chunkCount = chunkCount,
            payloadPlainSize = plainSize,
            createdAtEpochMs = createdAtEpochMs,
            createdDateJalali = createdDateJalali
        )
        validateHeaderParameters(header, BackupFormatConstants.FORMAT_VERSION)

        val headerBytes = headerAdapter.toJson(header).toByteArray(StandardCharsets.UTF_8)
        if (headerBytes.size > BackupFormatConstants.MAX_HEADER_BYTES) {
            throw BackupFormatException(
                BackupErrorCode.INVALID_PARAMETERS,
                "اندازه سربرگ فایل پشتیبان بیش از حد مجاز است."
            )
        }
        val headerDigest = computeHeaderDigest(
            BackupFormatConstants.FORMAT_VERSION,
            headerBytes.size,
            headerBytes
        )

        val keyBytes = deriveKeyBytes(passwordChars, salt, kdfIterations)
        val secretKey: SecretKey = SecretKeySpec(keyBytes, "AES")
        try {
            val dataOut = DataOutputStream(BufferedOutputStream(outputStream))
            dataOut.write(BackupFormatConstants.MAGIC_BYTES)
            dataOut.writeShort(BackupFormatConstants.FORMAT_VERSION)
            dataOut.writeInt(headerBytes.size)
            dataOut.write(headerBytes)

            val buffer = ByteArray(chunkSizeBytes)
            FileInputStream(plainPayloadFile).use { fis ->
                var chunkIndex = 0L
                var totalRead = 0L
                while (chunkIndex < chunkCountLong) {
                    val read = readUpToChunk(fis, buffer)
                    if (read <= 0) {
                        throw BackupFormatException(
                            BackupErrorCode.IO_ERROR,
                            "خواندن کامل فایل موقت پشتیبان ناموفق بود."
                        )
                    }
                    val isLast = chunkIndex == chunkCountLong - 1L
                    val nonce = deriveChunkNonce(baseNonce, chunkIndex)
                    val aad = buildChunkAad(headerDigest, chunkIndex, isLast)

                    val cipher = Cipher.getInstance(GCM_TRANSFORMATION)
                    cipher.init(
                        Cipher.ENCRYPT_MODE,
                        secretKey,
                        GCMParameterSpec(BackupFormatConstants.GCM_TAG_LENGTH_BITS, nonce)
                    )
                    cipher.updateAAD(aad)
                    val encryptedChunk = cipher.doFinal(buffer, 0, read)

                    dataOut.writeInt(encryptedChunk.size)
                    dataOut.write(encryptedChunk)

                    totalRead += read.toLong()
                    chunkIndex += 1L
                    onProgress(totalRead.toFloat() / plainSize.toFloat())
                }
            }
            dataOut.flush()
            return header
        } finally {
            SecureFileUtils.wipeBytes(keyBytes)
            SecureFileUtils.wipeBytes(salt)
            SecureFileUtils.wipeBytes(baseNonce)
        }
    }

    /**
     * Authenticates and decrypts [inputStream] into [destPlainPayloadFile].
     * Guarantees [destPlainPayloadFile] is securely deleted if ANY chunk fails tag verification,
     * length check, truncation check, or trailing-byte check.
     */
    fun decryptStreamToPayload(
        inputStream: InputStream,
        destPlainPayloadFile: File,
        passwordChars: CharArray,
        onProgress: (Float) -> Unit = {},
        isCancelled: () -> Boolean = { false }
    ): BackupHeader {
        val buffered = BufferedInputStream(inputStream)
        val (header, headerDigest) = readHeader(buffered)

        val salt = decodeBase64Strict(header.saltBase64, BackupFormatConstants.SALT_LENGTH_BYTES, "salt")
        val baseNonce = decodeBase64Strict(
            header.baseNonceBase64,
            BackupFormatConstants.GCM_NONCE_LENGTH_BYTES,
            "nonce"
        )
        val keyBytes = deriveKeyBytes(passwordChars, salt, header.kdfIterations)
        val secretKey: SecretKey = SecretKeySpec(keyBytes, "AES")
        val dataIn = DataInputStream(buffered)

        var totalWritten = 0L
        var completedOk = false
        try {
            destPlainPayloadFile.parentFile?.mkdirs()
            FileOutputStream(destPlainPayloadFile).use { fos ->
                for (i in 0 until header.chunkCount) {
                    if (isCancelled()) {
                        throw BackupFormatException(
                            BackupErrorCode.CANCELLED,
                            "عملیات لغو شد."
                        )
                    }
                    val chunkIndex = i.toLong()
                    val isLast = i == header.chunkCount - 1

                    val cipherLen = try {
                        dataIn.readInt()
                    } catch (_: EOFException) {
                        throw BackupFormatException(
                            BackupErrorCode.TRUNCATED_OR_CORRUPTED,
                            "فایل پشتیبان ناقص است و برخی قطعات آن از بین رفته‌اند."
                        )
                    }
                    val maxCipherLen = header.chunkSizeBytes + BackupFormatConstants.GCM_TAG_LENGTH_BYTES
                    if (cipherLen <= BackupFormatConstants.GCM_TAG_LENGTH_BYTES || cipherLen > maxCipherLen) {
                        throw BackupFormatException(
                            BackupErrorCode.TRUNCATED_OR_CORRUPTED,
                            "ساختار قطعات فایل پشتیبان نامعتبر یا دستکاری‌شده است."
                        )
                    }

                    val cipherChunk = ByteArray(cipherLen)
                    try {
                        dataIn.readFully(cipherChunk)
                    } catch (_: EOFException) {
                        throw BackupFormatException(
                            BackupErrorCode.TRUNCATED_OR_CORRUPTED,
                            "فایل پشتیبان ناقص است."
                        )
                    }

                    val nonce = deriveChunkNonce(baseNonce, chunkIndex)
                    val aad = buildChunkAad(headerDigest, chunkIndex, isLast)

                    val cipher = Cipher.getInstance(GCM_TRANSFORMATION)
                    cipher.init(
                        Cipher.DECRYPT_MODE,
                        secretKey,
                        GCMParameterSpec(BackupFormatConstants.GCM_TAG_LENGTH_BITS, nonce)
                    )
                    cipher.updateAAD(aad)

                    val plainChunk = try {
                        cipher.doFinal(cipherChunk)
                    } catch (_: AEADBadTagException) {
                        throw BackupFormatException(
                            BackupErrorCode.WRONG_PASSWORD_OR_TAMPERED,
                            "رمز عبور اشتباه است یا فایل پشتیبان دستکاری شده است."
                        )
                    } finally {
                        SecureFileUtils.wipeBytes(cipherChunk)
                    }

                    totalWritten += plainChunk.size.toLong()
                    if (totalWritten > header.payloadPlainSize || totalWritten > BackupFormatConstants.MAX_PAYLOAD_BYTES) {
                        SecureFileUtils.wipeBytes(plainChunk)
                        throw BackupFormatException(
                            BackupErrorCode.TRUNCATED_OR_CORRUPTED,
                            "اندازه محتوای رمزگشایی‌شده با سربرگ فایل تطابق ندارد."
                        )
                    }

                    fos.write(plainChunk)
                    SecureFileUtils.wipeBytes(plainChunk)
                    onProgress(totalWritten.toFloat() / header.payloadPlainSize.toFloat().coerceAtLeast(1f))
                }
                fos.flush()
                runCatching { fos.fd.sync() }
            }

            if (totalWritten != header.payloadPlainSize) {
                throw BackupFormatException(
                    BackupErrorCode.TRUNCATED_OR_CORRUPTED,
                    "حجم نهایی فایل بازیابی‌شده ناقص است."
                )
            }

            // Strictly reject any appended trailing bytes
            if (buffered.read() != -1) {
                throw BackupFormatException(
                    BackupErrorCode.WRONG_PASSWORD_OR_TAMPERED,
                    "داده‌های اضافی یا دستکاری‌شده در انتهای فایل پشتیبان شناسایی شد."
                )
            }

            completedOk = true
            return header
        } finally {
            if (!completedOk) {
                SecureFileUtils.secureDelete(destPlainPayloadFile)
            }
            SecureFileUtils.wipeBytes(keyBytes)
            SecureFileUtils.wipeBytes(salt)
            SecureFileUtils.wipeBytes(baseNonce)
        }
    }

    private fun validateHeaderParameters(header: BackupHeader, outerVersion: Int) {
        if (header.formatVersion != outerVersion || header.formatVersion != BackupFormatConstants.FORMAT_VERSION) {
            throw BackupFormatException(
                BackupErrorCode.UNSUPPORTED_VERSION,
                "نسخه سربرگ فایل پشتیبان پشتیبانی نمی‌شود."
            )
        }
        if (header.appId != BackupFormatConstants.APP_ID) {
            throw BackupFormatException(
                BackupErrorCode.INVALID_FORMAT,
                "این فایل پشتیبان متعلق به برنامه Doctor Assistant نیست."
            )
        }
        if (header.schemaVersion <= 0 || header.schemaVersion > BackupFormatConstants.CURRENT_DB_SCHEMA_VERSION) {
            throw BackupFormatException(
                BackupErrorCode.SCHEMA_VERSION_UNSUPPORTED,
                "نسخه ساختار پایگاه داده در این فایل پشتیبان (${header.schemaVersion}) توسط این نسخه پشتیبانی نمی‌شود. لطفاً برنامه را به‌روزرسانی کنید."
            )
        }
        if (header.kdfAlgorithm != BackupFormatConstants.KDF_PBKDF2_HMAC_SHA256) {
            throw BackupFormatException(
                BackupErrorCode.INVALID_PARAMETERS,
                "الگوریتم مشتق‌سازی کلید در این فایل پشتیبانی نمی‌شود."
            )
        }
        if (header.kdfIterations < BackupFormatConstants.MIN_ALLOWED_KDF_ITERATIONS ||
            header.kdfIterations > BackupFormatConstants.MAX_ALLOWED_KDF_ITERATIONS
        ) {
            throw BackupFormatException(
                BackupErrorCode.INVALID_PARAMETERS,
                "تعداد تکرارهای امنیتی KDF در فایل پشتیبان خارج از بازه مجاز است."
            )
        }
        if (header.cipherAlgorithm != BackupFormatConstants.CIPHER_AES_256_GCM) {
            throw BackupFormatException(
                BackupErrorCode.INVALID_PARAMETERS,
                "الگوریتم رمزنگاری این فایل پشتیبان پشتیبانی نمی‌شود."
            )
        }
        if (header.chunkSizeBytes < BackupFormatConstants.MIN_CHUNK_SIZE_BYTES ||
            header.chunkSizeBytes > BackupFormatConstants.MAX_CHUNK_SIZE_BYTES
        ) {
            throw BackupFormatException(
                BackupErrorCode.INVALID_PARAMETERS,
                "اندازه قطعات فایل پشتیبان خارج از محدوده امن است."
            )
        }
        if (header.payloadPlainSize <= 0L || header.payloadPlainSize > BackupFormatConstants.MAX_PAYLOAD_BYTES) {
            throw BackupFormatException(
                BackupErrorCode.INVALID_PARAMETERS,
                "اندازه داده پشتیبان خارج از بازه مجاز است."
            )
        }
        if (header.chunkCount <= 0 || header.chunkCount > BackupFormatConstants.MAX_CHUNKS) {
            throw BackupFormatException(
                BackupErrorCode.INVALID_PARAMETERS,
                "تعداد قطعات فایل پشتیبان نامعتبر است."
            )
        }
        val expectedChunks = (header.payloadPlainSize + header.chunkSizeBytes - 1L) / header.chunkSizeBytes
        if (expectedChunks != header.chunkCount.toLong()) {
            throw BackupFormatException(
                BackupErrorCode.INVALID_PARAMETERS,
                "تعداد قطعات با حجم کل فایل تطابق ندارد."
            )
        }
        // Validate base64 lengths upfront
        decodeBase64Strict(header.saltBase64, BackupFormatConstants.SALT_LENGTH_BYTES, "salt")
        decodeBase64Strict(header.baseNonceBase64, BackupFormatConstants.GCM_NONCE_LENGTH_BYTES, "nonce")
    }

    private fun decodeBase64Strict(value: String, expectedLength: Int, fieldName: String): ByteArray {
        val decoded = decodeBase64NoPad(value)
            ?: throw BackupFormatException(
                BackupErrorCode.INVALID_PARAMETERS,
                "پارامتر رمزنگاری ($fieldName) نامعتبر است."
            )
        if (decoded.size != expectedLength) {
            SecureFileUtils.wipeBytes(decoded)
            throw BackupFormatException(
                BackupErrorCode.INVALID_PARAMETERS,
                "طول پارامتر رمزنگاری ($fieldName) نامعتبر است."
            )
        }
        return decoded
    }

    private fun deriveKeyBytes(passwordChars: CharArray, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(passwordChars, salt, iterations, BackupFormatConstants.KEY_LENGTH_BITS)
        return try {
            val factory = SecretKeyFactory.getInstance(PBKDF2_ALGORITHM)
            factory.generateSecret(spec).encoded
        } catch (_: Throwable) {
            throw BackupFormatException(
                BackupErrorCode.INVALID_PARAMETERS,
                "پشتیبانی از الگوریتم مشتق‌سازی کلید (PBKDF2-HMAC-SHA256) روی این دستگاه در دسترس نیست."
            )
        } finally {
            spec.clearPassword()
        }
    }

    private fun computeHeaderDigest(version: Int, headerLen: Int, headerBytes: ByteArray): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(BackupFormatConstants.MAGIC_BYTES)
        md.update(ByteBuffer.allocate(2).putShort(version.toShort()).array())
        md.update(ByteBuffer.allocate(4).putInt(headerLen).array())
        md.update(headerBytes)
        return md.digest()
    }

    /**
     * Derives a unique 96-bit nonce per chunk by XORing the last 8 bytes of [baseNonce]
     * with the big-endian chunk index. Prevents any GCM nonce reuse across the backup.
     */
    private fun deriveChunkNonce(baseNonce: ByteArray, chunkIndex: Long): ByteArray {
        val nonce = baseNonce.copyOf()
        val indexBytes = ByteBuffer.allocate(8).putLong(chunkIndex).array()
        val offset = nonce.size - 8
        for (i in 0 until 8) {
            nonce[offset + i] = (nonce[offset + i].toInt() xor indexBytes[i].toInt()).toByte()
        }
        return nonce
    }

    private fun buildChunkAad(headerDigest: ByteArray, chunkIndex: Long, isLast: Boolean): ByteArray {
        val buffer = ByteBuffer.allocate(headerDigest.size + 8 + 1)
        buffer.put(headerDigest)
        buffer.putLong(chunkIndex)
        buffer.put(if (isLast) 1.toByte() else 0.toByte())
        return buffer.array()
    }

    private fun readUpToChunk(input: InputStream, buffer: ByteArray): Int {
        var total = 0
        while (total < buffer.size) {
            val n = input.read(buffer, total, buffer.size - total)
            if (n == -1) break
            total += n
        }
        return total
    }

    companion object {
        private const val PBKDF2_ALGORITHM = "PBKDF2WithHmacSHA256"
        private const val GCM_TRANSFORMATION = "AES/GCM/NoPadding"

        fun sha256Hex(file: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).use { fis ->
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val n = fis.read(buf)
                    if (n <= 0) break
                    md.update(buf, 0, n)
                }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }

        fun sha256Hex(bytes: ByteArray): String {
            val md = MessageDigest.getInstance("SHA-256")
            return md.digest(bytes).joinToString("") { "%02x".format(it) }
        }

        private const val B64_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

        fun encodeBase64NoPad(input: ByteArray): String {
            val out = StringBuilder(((input.size + 2) / 3) * 4)
            var i = 0
            while (i < input.size) {
                val b0 = input[i].toInt() and 0xFF
                val hasB1 = i + 1 < input.size
                val hasB2 = i + 2 < input.size
                val b1 = if (hasB1) input[i + 1].toInt() and 0xFF else 0
                val b2 = if (hasB2) input[i + 2].toInt() and 0xFF else 0
                val n = (b0 shl 16) or (b1 shl 8) or b2
                out.append(B64_ALPHABET[(n ushr 18) and 0x3F])
                out.append(B64_ALPHABET[(n ushr 12) and 0x3F])
                if (hasB1) out.append(B64_ALPHABET[(n ushr 6) and 0x3F])
                if (hasB2) out.append(B64_ALPHABET[n and 0x3F])
                i += 3
            }
            return out.toString()
        }

        fun decodeBase64NoPad(encoded: String): ByteArray? {
            if (encoded.isEmpty()) return ByteArray(0)
            val cleaned = encoded.trimEnd('=')
            val rem = cleaned.length % 4
            if (rem == 1) return null
            val outLen = (cleaned.length * 3) / 4
            val out = ByteArray(outLen)
            var outIdx = 0
            var i = 0
            while (i < cleaned.length) {
                val c0 = b64Index(cleaned[i])
                val c1 = if (i + 1 < cleaned.length) b64Index(cleaned[i + 1]) else -1
                val c2 = if (i + 2 < cleaned.length) b64Index(cleaned[i + 2]) else -2
                val c3 = if (i + 3 < cleaned.length) b64Index(cleaned[i + 3]) else -2
                if (c0 < 0 || c1 < 0 || c2 == -1 || c3 == -1) return null
                val v2 = if (c2 >= 0) c2 else 0
                val v3 = if (c3 >= 0) c3 else 0
                val n = (c0 shl 18) or (c1 shl 12) or (v2 shl 6) or v3
                out[outIdx++] = (n ushr 16).toByte()
                if (c2 >= 0 && outIdx < outLen) out[outIdx++] = (n ushr 8).toByte()
                if (c3 >= 0 && outIdx < outLen) out[outIdx++] = n.toByte()
                i += 4
            }
            return out
        }

        private fun b64Index(ch: Char): Int = when (ch) {
            in 'A'..'Z' -> ch - 'A'
            in 'a'..'z' -> ch - 'a' + 26
            in '0'..'9' -> ch - '0' + 52
            '+' -> 62
            '/' -> 63
            else -> -1
        }
    }
}
