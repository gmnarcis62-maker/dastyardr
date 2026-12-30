package com.example.core.security

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.SecureRandom
import java.util.Arrays
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Chunked AES-256-GCM streaming file encryptor for any sensitive audio recording that
 * must persist temporarily (e.g., pending resume chunks or saved local audio notes).
 *
 * Hardened DAEA v1 file format:
 * - Magic header: 5 bytes `"DAEA\u0001"`
 * - Repeated data frames:
 *   `[4-byte frame index][12-byte unique random IV][4-byte ciphertext length][ciphertext + 16-byte GCM tag]`
 *   - GCM AAD = `MAGIC_HEADER (5B) || CHUNK_SIZE_BYTES (4B) || frameIndex (4B)`.
 *   - Authenticates header, structural chunk size, and strict frame ordering.
 * - Authenticated end marker trailer:
 *   `[4-byte END_MARKER (0xFFFFFFFF)][12-byte unique random IV][4-byte trailer cipher len][AES-GCM(frameCount:4B || totalPlainBytes:8B) + 16B tag]`
 *   - GCM AAD = `MAGIC_HEADER (5B) || CHUNK_SIZE_BYTES (4B) || END_MARKER (4B) || frameCount (4B)`.
 *   - Prevents truncation with a forged `0xFFFFFFFF` sentinel, empty-file spoofing, and frame dropping.
 *
 * All frame and trailer IVs are enforced unique during both encryption and decryption.
 * Memory footprint stays bounded (~64 KB streaming buffer) for disk operations, and
 * `decryptToByteArray` enforces [DEFAULT_MAX_MEMORY_AUDIO_BYTES] with a wipeable output buffer.
 */
class EncryptedAudioStore(
    private val keyProvider: () -> SecretKey
) {
    private val random = SecureRandom()

    fun encryptFile(sourcePlainFile: File, targetEncryptedFile: File): Result<File> = runCatching {
        require(sourcePlainFile.exists() && sourcePlainFile.isFile) {
            "فایل صوتی مبدأ برای رمزنگاری یافت نشد."
        }
        targetEncryptedFile.parentFile?.mkdirs()
        targetEncryptedFile.parentFile?.let { restrictOwnerOnly(it, isDirectory = true) }
        val key = keyProvider()
        val tmpFile = File(targetEncryptedFile.parentFile, "${targetEncryptedFile.name}.tmp")
        var wroteTargetFallback = false

        try {
            val buffer = ByteArray(CHUNK_SIZE_BYTES)
            val seenIvs = HashSet<IvKey>()
            try {
                BufferedInputStream(FileInputStream(sourcePlainFile), CHUNK_SIZE_BYTES).use { input ->
                    val fos = FileOutputStream(tmpFile)
                    restrictOwnerOnly(tmpFile, isDirectory = false)
                    DataOutputStream(BufferedOutputStream(fos, CHUNK_SIZE_BYTES)).use { out ->
                        out.write(MAGIC_HEADER)
                        var frameIndex = 0
                        var totalPlainBytes = 0L
                        while (true) {
                            val read = input.read(buffer)
                            if (read == -1) break
                            val iv = generateUniqueIv(seenIvs)
                            val aad = buildFrameAad(frameIndex)
                            var encryptedFrame: ByteArray? = null
                            try {
                                val cipher = Cipher.getInstance(TRANSFORMATION)
                                cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
                                cipher.updateAAD(aad)
                                encryptedFrame = cipher.doFinal(buffer, 0, read)

                                out.writeInt(frameIndex)
                                out.write(iv)
                                out.writeInt(encryptedFrame.size)
                                out.write(encryptedFrame)
                            } finally {
                                SecureFileUtils.wipeBytes(iv)
                                SecureFileUtils.wipeBytes(aad)
                                SecureFileUtils.wipeBytes(encryptedFrame)
                            }
                            totalPlainBytes += read.toLong()
                            frameIndex++
                        }

                        // Write authenticated END_MARKER trailer binding exact frameCount & totalPlainBytes
                        val endIv = generateUniqueIv(seenIvs)
                        val endAad = buildEndMarkerAad(frameIndex)
                        val endPayload = buildEndMarkerPayload(frameIndex, totalPlainBytes)
                        var endCipher: ByteArray? = null
                        try {
                            val endCipherObj = Cipher.getInstance(TRANSFORMATION)
                            endCipherObj.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, endIv))
                            endCipherObj.updateAAD(endAad)
                            endCipher = endCipherObj.doFinal(endPayload)

                            out.writeInt(END_MARKER)
                            out.write(endIv)
                            out.writeInt(endCipher.size)
                            out.write(endCipher)
                        } finally {
                            SecureFileUtils.wipeBytes(endIv)
                            SecureFileUtils.wipeBytes(endAad)
                            SecureFileUtils.wipeBytes(endPayload)
                            SecureFileUtils.wipeBytes(endCipher)
                        }
                        out.flush()
                    }
                }
            } finally {
                SecureFileUtils.wipeBytes(buffer)
                seenIvs.clear()
            }
            if (!tmpFile.renameTo(targetEncryptedFile)) {
                wroteTargetFallback = true
                tmpFile.copyTo(targetEncryptedFile, overwrite = true)
                SecureFileUtils.secureDelete(tmpFile)
            }
            restrictOwnerOnly(targetEncryptedFile, isDirectory = false)
            targetEncryptedFile
        } catch (t: Throwable) {
            SecureFileUtils.secureDelete(tmpFile)
            if (wroteTargetFallback) {
                SecureFileUtils.secureDelete(targetEncryptedFile)
            }
            throw t
        }
    }

    fun decryptFile(sourceEncryptedFile: File, targetPlainFile: File): Result<File> = runCatching {
        require(sourceEncryptedFile.exists() && sourceEncryptedFile.isFile) {
            "فایل صوتی رمزنگاری‌شده یافت نشد."
        }
        targetPlainFile.parentFile?.mkdirs()
        targetPlainFile.parentFile?.let { restrictOwnerOnly(it, isDirectory = true) }
        val key = keyProvider()
        val tmpFile = File(targetPlainFile.parentFile, "${targetPlainFile.name}.tmp")
        var wroteTargetFallback = false

        try {
            val seenIvs = HashSet<IvKey>()
            try {
                DataInputStream(BufferedInputStream(FileInputStream(sourceEncryptedFile), CHUNK_SIZE_BYTES)).use { input ->
                    val header = ByteArray(MAGIC_HEADER.size)
                    input.readFully(header)
                    if (!header.contentEquals(MAGIC_HEADER)) {
                        throw SecurityException("فرمت فایل صوتی رمزنگاری‌شده نامعتبر است.")
                    }

                    val fos = FileOutputStream(tmpFile)
                    restrictOwnerOnly(tmpFile, isDirectory = false)
                    BufferedOutputStream(fos, CHUNK_SIZE_BYTES).use { out ->
                        var expectedFrameIndex = 0
                        var totalPlainBytes = 0L
                        while (true) {
                            val frameMarker = input.readInt()
                            if (frameMarker == END_MARKER) {
                                verifyEndMarker(input, key, seenIvs, expectedFrameIndex, totalPlainBytes)
                                break
                            }
                            if (frameMarker != expectedFrameIndex) {
                                throw SecurityException("ترتیب قطعات فایل صوتی رمزنگاری‌شده آسیب دیده است.")
                            }
                            val iv = ByteArray(GCM_IV_BYTES)
                            var cipherBytes: ByteArray? = null
                            var plainBytes: ByteArray? = null
                            var aad: ByteArray? = null
                            try {
                                input.readFully(iv)
                                registerUniqueIvOrThrow(seenIvs, iv)
                                val cipherLen = input.readInt()
                                if (cipherLen <= GCM_TAG_BYTES || cipherLen > MAX_FRAME_CIPHER_BYTES) {
                                    throw SecurityException("اندازه قطعه صوتی رمزنگاری‌شده نامعتبر است.")
                                }
                                cipherBytes = ByteArray(cipherLen)
                                input.readFully(cipherBytes)

                                aad = buildFrameAad(expectedFrameIndex)
                                val cipher = Cipher.getInstance(TRANSFORMATION)
                                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
                                cipher.updateAAD(aad)
                                plainBytes = cipher.doFinal(cipherBytes)
                                totalPlainBytes += plainBytes.size.toLong()
                                out.write(plainBytes)
                            } finally {
                                SecureFileUtils.wipeBytes(iv)
                                SecureFileUtils.wipeBytes(aad)
                                SecureFileUtils.wipeBytes(cipherBytes)
                                SecureFileUtils.wipeBytes(plainBytes)
                            }
                            expectedFrameIndex++
                        }
                        if (input.read() != -1) {
                            throw SecurityException("داده اضافی غیرمجاز در انتهای فایل صوتی رمزنگاری‌شده شناسایی شد.")
                        }
                        out.flush()
                    }
                }
            } finally {
                seenIvs.clear()
            }
            if (!tmpFile.renameTo(targetPlainFile)) {
                wroteTargetFallback = true
                tmpFile.copyTo(targetPlainFile, overwrite = true)
                SecureFileUtils.secureDelete(tmpFile)
            }
            restrictOwnerOnly(targetPlainFile, isDirectory = false)
            targetPlainFile
        } catch (t: Throwable) {
            SecureFileUtils.secureDelete(tmpFile)
            if (wroteTargetFallback) {
                SecureFileUtils.secureDelete(targetPlainFile)
            }
            throw t
        }
    }

    /**
     * Decrypts a chunked encrypted audio file strictly into RAM (no plaintext file written to disk).
     * Uses a wipeable output stream so intermediate reallocation buffers are zeroed immediately.
     * Callers must wipe the returned ByteArray via [SecureFileUtils.wipeBytes] in a `finally` block.
     */
    fun decryptToByteArray(
        sourceEncryptedFile: File,
        maxBytes: Long = DEFAULT_MAX_MEMORY_AUDIO_BYTES
    ): Result<ByteArray> = runCatching {
        require(sourceEncryptedFile.exists() && sourceEncryptedFile.isFile) {
            "فایل صوتی رمزنگاری‌شده یافت نشد."
        }
        val key = keyProvider()
        val output = WipeableByteArrayOutputStream()
        val seenIvs = HashSet<IvKey>()
        var totalPlainBytes = 0L

        try {
            DataInputStream(BufferedInputStream(FileInputStream(sourceEncryptedFile), CHUNK_SIZE_BYTES)).use { input ->
                val header = ByteArray(MAGIC_HEADER.size)
                input.readFully(header)
                if (!header.contentEquals(MAGIC_HEADER)) {
                    throw SecurityException("فرمت فایل صوتی رمزنگاری‌شده نامعتبر است.")
                }

                var expectedFrameIndex = 0
                while (true) {
                    val frameMarker = input.readInt()
                    if (frameMarker == END_MARKER) {
                        verifyEndMarker(input, key, seenIvs, expectedFrameIndex, totalPlainBytes)
                        break
                    }
                    if (frameMarker != expectedFrameIndex) {
                        throw SecurityException("ترتیب قطعات فایل صوتی رمزنگاری‌شده آسیب دیده است.")
                    }
                    val iv = ByteArray(GCM_IV_BYTES)
                    var cipherBytes: ByteArray? = null
                    var plainBytes: ByteArray? = null
                    var aad: ByteArray? = null
                    try {
                        input.readFully(iv)
                        registerUniqueIvOrThrow(seenIvs, iv)
                        val cipherLen = input.readInt()
                        if (cipherLen <= GCM_TAG_BYTES || cipherLen > MAX_FRAME_CIPHER_BYTES) {
                            throw SecurityException("اندازه قطعه صوتی رمزنگاری‌شده نامعتبر است.")
                        }
                        val projectedPlainLen = (cipherLen - GCM_TAG_BYTES).toLong()
                        if (totalPlainBytes + projectedPlainLen > maxBytes) {
                            throw SecurityException("اندازه فایل صوتی بیش از سقف مجاز حافظه موقت است.")
                        }
                        cipherBytes = ByteArray(cipherLen)
                        input.readFully(cipherBytes)

                        aad = buildFrameAad(expectedFrameIndex)
                        val cipher = Cipher.getInstance(TRANSFORMATION)
                        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
                        cipher.updateAAD(aad)
                        plainBytes = cipher.doFinal(cipherBytes)
                        totalPlainBytes += plainBytes.size.toLong()
                        if (totalPlainBytes > maxBytes) {
                            throw SecurityException("اندازه فایل صوتی بیش از سقف مجاز حافظه موقت است.")
                        }
                        output.write(plainBytes)
                    } finally {
                        SecureFileUtils.wipeBytes(iv)
                        SecureFileUtils.wipeBytes(aad)
                        SecureFileUtils.wipeBytes(cipherBytes)
                        SecureFileUtils.wipeBytes(plainBytes)
                    }
                    expectedFrameIndex++
                }
                if (input.read() != -1) {
                    throw SecurityException("داده اضافی غیرمجاز در انتهای فایل صوتی رمزنگاری‌شده شناسایی شد.")
                }
            }
            output.takeAndWipe()
        } finally {
            seenIvs.clear()
            output.wipeAndReset()
        }
    }

    private fun verifyEndMarker(
        input: DataInputStream,
        key: SecretKey,
        seenIvs: HashSet<IvKey>,
        expectedFrameCount: Int,
        expectedTotalPlainBytes: Long
    ) {
        val endIv = ByteArray(GCM_IV_BYTES)
        var endCipher: ByteArray? = null
        var endPlain: ByteArray? = null
        var endAad: ByteArray? = null
        try {
            input.readFully(endIv)
            registerUniqueIvOrThrow(seenIvs, endIv)
            val endCipherLen = input.readInt()
            if (endCipherLen != END_PAYLOAD_BYTES + GCM_TAG_BYTES) {
                throw SecurityException("نشانگر پایان فایل صوتی رمزنگاری‌شده ناقص یا دست‌کاری‌شده است.")
            }
            endCipher = ByteArray(endCipherLen)
            input.readFully(endCipher)

            endAad = buildEndMarkerAad(expectedFrameCount)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, endIv))
            cipher.updateAAD(endAad)
            endPlain = cipher.doFinal(endCipher)

            if (endPlain.size != END_PAYLOAD_BYTES) {
                throw SecurityException("ساختار نشانگر پایان فایل صوتی نامعتبر است.")
            }
            val recordedFrameCount = bytesToInt(endPlain, 0)
            val recordedTotalBytes = bytesToLong(endPlain, 4)
            if (recordedFrameCount != expectedFrameCount || recordedTotalBytes != expectedTotalPlainBytes) {
                throw SecurityException("تطابق تعداد قطعات یا اندازه نهایی فایل صوتی تأیید نشد.")
            }
        } finally {
            SecureFileUtils.wipeBytes(endIv)
            SecureFileUtils.wipeBytes(endAad)
            SecureFileUtils.wipeBytes(endCipher)
            SecureFileUtils.wipeBytes(endPlain)
        }
    }

    private fun generateUniqueIv(seenIvs: HashSet<IvKey>): ByteArray {
        val iv = ByteArray(GCM_IV_BYTES)
        repeat(MAX_IV_GENERATION_ATTEMPTS) {
            random.nextBytes(iv)
            val key = IvKey(iv.copyOf())
            if (seenIvs.add(key)) {
                return iv
            }
        }
        SecureFileUtils.wipeBytes(iv)
        throw SecurityException("تولید بردار اولیه یکتا (IV) ناموفق بود.")
    }

    private fun registerUniqueIvOrThrow(seenIvs: HashSet<IvKey>, iv: ByteArray) {
        if (!seenIvs.add(IvKey(iv.copyOf()))) {
            throw SecurityException("بردار اولیه تکراری (IV reuse) در فایل صوتی شناسایی شد.")
        }
    }

    private fun buildFrameAad(frameIndex: Int): ByteArray {
        val out = ByteArray(MAGIC_HEADER.size + 4 + 4)
        System.arraycopy(MAGIC_HEADER, 0, out, 0, MAGIC_HEADER.size)
        writeInt(out, MAGIC_HEADER.size, CHUNK_SIZE_BYTES)
        writeInt(out, MAGIC_HEADER.size + 4, frameIndex)
        return out
    }

    private fun buildEndMarkerAad(frameCount: Int): ByteArray {
        val out = ByteArray(MAGIC_HEADER.size + 4 + 4 + 4)
        System.arraycopy(MAGIC_HEADER, 0, out, 0, MAGIC_HEADER.size)
        writeInt(out, MAGIC_HEADER.size, CHUNK_SIZE_BYTES)
        writeInt(out, MAGIC_HEADER.size + 4, END_MARKER)
        writeInt(out, MAGIC_HEADER.size + 8, frameCount)
        return out
    }

    private fun buildEndMarkerPayload(frameCount: Int, totalPlainBytes: Long): ByteArray {
        val out = ByteArray(END_PAYLOAD_BYTES)
        writeInt(out, 0, frameCount)
        writeLong(out, 4, totalPlainBytes)
        return out
    }

    private fun restrictOwnerOnly(file: File, isDirectory: Boolean) {
        runCatching {
            file.setReadable(false, false)
            file.setReadable(true, true)
            file.setWritable(false, false)
            file.setWritable(true, true)
            if (isDirectory) {
                file.setExecutable(false, false)
                file.setExecutable(true, true)
            }
        }
    }

    fun isEncryptedAudioFile(file: File): Boolean {
        if (!file.exists() || file.length() < MAGIC_HEADER.size) return false
        return runCatching {
            FileInputStream(file).use { fis ->
                val buf = ByteArray(MAGIC_HEADER.size)
                fis.read(buf) == MAGIC_HEADER.size && buf.contentEquals(MAGIC_HEADER)
            }
        }.getOrDefault(false)
    }

    private fun writeInt(target: ByteArray, offset: Int, value: Int) {
        target[offset] = ((value ushr 24) and 0xFF).toByte()
        target[offset + 1] = ((value ushr 16) and 0xFF).toByte()
        target[offset + 2] = ((value ushr 8) and 0xFF).toByte()
        target[offset + 3] = (value and 0xFF).toByte()
    }

    private fun writeLong(target: ByteArray, offset: Int, value: Long) {
        for (i in 0 until 8) {
            target[offset + i] = ((value ushr ((7 - i) * 8)) and 0xFFL).toByte()
        }
    }

    private fun bytesToInt(src: ByteArray, offset: Int): Int =
        ((src[offset].toInt() and 0xFF) shl 24) or
            ((src[offset + 1].toInt() and 0xFF) shl 16) or
            ((src[offset + 2].toInt() and 0xFF) shl 8) or
            (src[offset + 3].toInt() and 0xFF)

    private fun bytesToLong(src: ByteArray, offset: Int): Long {
        var result = 0L
        for (i in 0 until 8) {
            result = (result shl 8) or (src[offset + i].toLong() and 0xFFL)
        }
        return result
    }

    /**
     * Value-equality wrapper around a 12-byte IV so duplicate IVs can be detected safely.
     */
    private class IvKey(private val bytes: ByteArray) {
        private val hash = Arrays.hashCode(bytes)
        override fun equals(other: Any?): Boolean =
            other is IvKey && bytes.contentEquals(other.bytes)
        override fun hashCode(): Int = hash
    }

    /**
     * ByteArrayOutputStream that zeros its internal buffer on growth and reset, and avoids
     * keeping a second plaintext copy when returning the finalized byte array.
     */
    private class WipeableByteArrayOutputStream : ByteArrayOutputStream(8192) {
        override fun write(b: ByteArray, off: Int, len: Int) {
            val needed = count + len
            if (needed > buf.size) {
                val oldBuf = buf
                val newSize = maxOf(oldBuf.size * 2, needed)
                val newBuf = ByteArray(newSize)
                System.arraycopy(oldBuf, 0, newBuf, 0, count)
                buf = newBuf
                oldBuf.fill(0)
            }
            super.write(b, off, len)
        }

        fun takeAndWipe(): ByteArray {
            if (count == buf.size) {
                val result = buf
                buf = ByteArray(0)
                count = 0
                return result
            }
            val result = buf.copyOf(count)
            wipeAndReset()
            return result
        }

        fun wipeAndReset() {
            buf.fill(0)
            count = 0
        }
    }

    companion object {
        private val MAGIC_HEADER = byteArrayOf('D'.code.toByte(), 'A'.code.toByte(), 'E'.code.toByte(), 'A'.code.toByte(), 1)
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_IV_BYTES = 12
        private const val GCM_TAG_BITS = 128
        private const val GCM_TAG_BYTES = GCM_TAG_BITS / 8
        private const val CHUNK_SIZE_BYTES = 64 * 1024
        private const val MAX_FRAME_CIPHER_BYTES = CHUNK_SIZE_BYTES + GCM_TAG_BYTES + 1024
        private const val END_MARKER = -1
        private const val END_PAYLOAD_BYTES = 4 + 8 // frameCount (Int) + totalPlainBytes (Long)
        private const val MAX_IV_GENERATION_ATTEMPTS = 8
        const val DEFAULT_MAX_MEMORY_AUDIO_BYTES = 10L * 1024L * 1024L
    }
}
