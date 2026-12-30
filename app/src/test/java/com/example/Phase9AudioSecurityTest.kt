package com.example

import com.example.core.security.EncryptedAudioStore
import com.example.core.security.SecureFileUtils
import com.example.speech.audio.WavAudioChunker
import com.example.speech.audio.WavFileHelper
import com.example.speech.ditfa.DitfaOnlineSpeechEngine
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.security.SecureRandom
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * Phase 9 pure JVM audio security unit tests:
 * - Chunked AES-256-GCM encryption/decryption (file and in-memory zero-plaintext-on-disk)
 * - Tamper, frame-reorder, truncation, and trailing-byte injection rejection
 * - WavAudioChunker secure chunk cleanup preserving source WAV
 * - Ditfa secret redaction ensuring API tokens never leak in error strings
 */
class Phase9AudioSecurityTest {

    private fun newTempDir(): File = Files.createTempDirectory("phase9_audio_").toFile()

    private fun generateAes256Key(): SecretKey =
        KeyGenerator.getInstance("AES").apply { init(256, SecureRandom()) }.generateKey()

    @Test
    fun encryptedAudioStore_multiFrame_roundTripsFileAndInMemoryBytes() {
        val dir = newTempDir()
        try {
            val key = generateAes256Key()
            val store = EncryptedAudioStore { key }

            // > 192 KiB forces multiple 64 KiB GCM frames with unique IVs & frame-index AAD
            val plainPayload = ByteArray(192 * 1024 + 321).also { SecureRandom().nextBytes(it) }
            val plainFile = File(dir, "sample.wav").apply { writeBytes(plainPayload) }
            val encFile = File(dir, "sample.wav.enc")
            val decFile = File(dir, "sample_dec.wav")

            assertTrue(store.encryptFile(plainFile, encFile).isSuccess)
            assertTrue(store.isEncryptedAudioFile(encFile))
            assertFalse(encFile.readBytes().contentEquals(plainPayload))

            // Disk round-trip
            assertTrue(store.decryptFile(encFile, decFile).isSuccess)
            assertArrayEquals(plainPayload, decFile.readBytes())

            // In-memory zero-plaintext-on-disk round-trip + buffer wipe
            val memRes = store.decryptToByteArray(encFile)
            assertTrue(memRes.isSuccess)
            val memBytes = memRes.getOrThrow()
            try {
                assertArrayEquals(plainPayload, memBytes)
            } finally {
                SecureFileUtils.wipeBytes(memBytes)
            }
            assertTrue(memBytes.all { it == 0.toByte() })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun encryptedAudioStore_rejectsTamperReorderTruncationAndTrailingBytes() {
        val dir = newTempDir()
        try {
            val key = generateAes256Key()
            val store = EncryptedAudioStore { key }

            // 150 KiB => 3 frames
            val plainPayload = ByteArray(150 * 1024).also { SecureRandom().nextBytes(it) }
            val plainFile = File(dir, "multi.wav").apply { writeBytes(plainPayload) }
            val encFile = File(dir, "multi.wav.enc")
            assertTrue(store.encryptFile(plainFile, encFile).isSuccess)
            val originalEnc = encFile.readBytes()

            // 1. Ciphertext bit flip
            val flipped = originalEnc.copyOf()
            flipped[flipped.size / 2] = (flipped[flipped.size / 2].toInt() xor 0x01).toByte()
            val flippedFile = File(dir, "flipped.enc").apply { writeBytes(flipped) }
            val outFlipped = File(dir, "out_flipped.wav")
            assertTrue(store.decryptFile(flippedFile, outFlipped).isFailure)
            assertFalse(outFlipped.exists())
            assertTrue(store.decryptToByteArray(flippedFile).isFailure)

            // 2. Trailing byte appended after END_MARKER
            val trailingFile = File(dir, "trailing.enc").apply {
                writeBytes(originalEnc + byteArrayOf(0x42))
            }
            val outTrailing = File(dir, "out_trailing.wav")
            assertTrue(store.decryptFile(trailingFile, outTrailing).isFailure)
            assertFalse(outTrailing.exists())
            assertTrue(store.decryptToByteArray(trailingFile).isFailure)

            // 3. Truncated (missing END_MARKER)
            val truncatedFile = File(dir, "truncated.enc").apply {
                writeBytes(originalEnc.copyOfRange(0, originalEnc.size - 8))
            }
            assertTrue(store.decryptFile(truncatedFile, File(dir, "out_trunc.wav")).isFailure)
            assertTrue(store.decryptToByteArray(truncatedFile).isFailure)

            // 4. Frame reordering (swap frame 0 and frame 1)
            val frames = mutableListOf<ByteArray>()
            var pos = 5 // magic header
            while (pos + 4 <= originalEnc.size) {
                val marker = ByteBuffer.wrap(originalEnc, pos, 4).int
                if (marker == -1) break
                val cipherLen = ByteBuffer.wrap(originalEnc, pos + 16, 4).int
                val frameTotal = 4 + 12 + 4 + cipherLen
                frames.add(originalEnc.copyOfRange(pos, pos + frameTotal))
                pos += frameTotal
            }
            assertTrue(frames.size >= 2)
            val reorderedFile = File(dir, "reordered.enc")
            FileOutputStream(reorderedFile).use { fos ->
                fos.write(originalEnc, 0, 5)
                fos.write(frames[1])
                fos.write(frames[0])
                for (i in 2 until frames.size) fos.write(frames[i])
                fos.write(byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte()))
            }
            assertTrue(store.decryptFile(reorderedFile, File(dir, "out_reorder.wav")).isFailure)
            assertTrue(store.decryptToByteArray(reorderedFile).isFailure)

            // 5. Wrong key rejection
            val otherStore = EncryptedAudioStore { generateAes256Key() }
            assertTrue(otherStore.decryptToByteArray(encFile).isFailure)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun encryptedAudioStore_decryptToByteArray_enforcesMaxBytesLimit() {
        val dir = newTempDir()
        try {
            val store = EncryptedAudioStore { generateAes256Key() }
            val plainFile = File(dir, "big.wav").apply { writeBytes(ByteArray(80 * 1024)) }
            val encFile = File(dir, "big.wav.enc")
            assertTrue(store.encryptFile(plainFile, encFile).isSuccess)
            assertTrue(store.decryptToByteArray(encFile, maxBytes = 32 * 1024L).isFailure)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun wavAudioChunker_cleanupChunkFiles_deletesSyntheticChunksAndPreservesSource() {
        val dir = newTempDir()
        val chunksDir = File(dir, "chunks")
        try {
            val pcmLen = 6 * WavFileHelper.BYTES_PER_SECOND.toLong()
            val source = File(dir, "source.wav").apply {
                FileOutputStream(this).use { fos ->
                    fos.write(WavFileHelper.buildHeader(pcmLen))
                    fos.write(ByteArray(pcmLen.toInt()))
                }
            }
            val chunks = WavAudioChunker.splitIntoChunks(
                sourceWav = source,
                outputDir = chunksDir,
                targetChunkSeconds = 3,
                searchWindowSeconds = 1
            )
            assertTrue(chunks.size >= 2)
            assertTrue(chunks.all { it.file.exists() })

            WavAudioChunker.cleanupChunkFiles(chunks, source)
            assertTrue("Source WAV must stay intact", source.exists())
            assertTrue(chunks.all { !it.file.exists() })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun ditfaRedactSecrets_masksTokensInErrorMessagesAndExceptions() {
        val secret = "sk-dp-SuperSecretDoctorToken_987654321"
        val raw = "Authorization failed for Bearer $secret during upload"
        val sanitized = DitfaOnlineSpeechEngine.redactSecrets(raw)
        assertFalse(sanitized.contains("sk-dp-"))
        assertFalse(sanitized.contains("SuperSecretDoctorToken"))
        assertTrue(sanitized.contains("[کلید مخفی]"))
        assertEquals("audio.wav", DitfaOnlineSpeechEngine.NEUTRAL_UPLOAD_FILENAME)
    }
}
