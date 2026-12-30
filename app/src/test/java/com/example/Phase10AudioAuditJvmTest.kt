package com.example

import com.example.core.security.EncryptedAudioStore
import com.example.core.security.SecureFileUtils
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Phase 10 pure JVM cryptographic audit tests for hardened DAEA v1 format:
 * - Header & structural metadata authentication
 * - Authenticated END_MARKER trailer preventing truncation with forged 0xFFFFFFFF
 * - Frame duplication, deletion, reordering, IV tamper, byte insertion/removal
 * - Strict IV uniqueness across all data frames and END_MARKER trailer
 * - Wrong key / failing key provider leaving zero plaintext files
 * - Exact 0-byte and 64 KiB boundary round-trips
 */
class Phase10AudioAuditJvmTest {

    private val magic = byteArrayOf('D'.code.toByte(), 'A'.code.toByte(), 'E'.code.toByte(), 'A'.code.toByte(), 1)
    private val chunkSize = 64 * 1024
    private val endMarker = -1

    private fun newTempDir(): File = Files.createTempDirectory("phase10_daea_").toFile()

    private fun generateKey(): SecretKey =
        KeyGenerator.getInstance("AES").apply { init(256, SecureRandom()) }.generateKey()

    private data class ParsedFrame(
        val index: Int,
        val iv: ByteArray,
        val cipherBytes: ByteArray,
        val rawOffset: Int,
        val rawLength: Int
    )

    private fun parseFramesAndTrailer(data: ByteArray): Pair<List<ParsedFrame>, ByteArray> {
        val frames = mutableListOf<ParsedFrame>()
        var pos = magic.size
        while (pos + 4 <= data.size) {
            val marker = ByteBuffer.wrap(data, pos, 4).int
            if (marker == endMarker) {
                return frames to data.copyOfRange(pos, data.size)
            }
            val iv = data.copyOfRange(pos + 4, pos + 16)
            val cipherLen = ByteBuffer.wrap(data, pos + 16, 4).int
            val cipherBytes = data.copyOfRange(pos + 20, pos + 20 + cipherLen)
            val frameLen = 4 + 12 + 4 + cipherLen
            frames.add(ParsedFrame(marker, iv, cipherBytes, pos, frameLen))
            pos += frameLen
        }
        error("END_MARKER not found in encrypted file")
    }

    private fun buildAad(frameIndex: Int): ByteArray {
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use {
            it.write(magic)
            it.writeInt(chunkSize)
            it.writeInt(frameIndex)
        }
        return out.toByteArray()
    }

    private fun buildEndAad(frameCount: Int): ByteArray {
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use {
            it.write(magic)
            it.writeInt(chunkSize)
            it.writeInt(endMarker)
            it.writeInt(frameCount)
        }
        return out.toByteArray()
    }

    @Test
    fun headerVersionTamper_isRejected() {
        val dir = newTempDir()
        try {
            val store = EncryptedAudioStore { generateKey() }
            val key = generateKey()
            val keyedStore = EncryptedAudioStore { key }
            val src = File(dir, "in.wav").apply { writeBytes(ByteArray(70 * 1024) { 7 }) }
            val enc = File(dir, "in.enc")
            assertTrue(keyedStore.encryptFile(src, enc).isSuccess)

            val tamperedBytes = enc.readBytes().also { it[4] = 2 }
            val tamperedFile = File(dir, "bad_ver.enc").apply { writeBytes(tamperedBytes) }
            val out = File(dir, "out.wav")
            assertTrue(keyedStore.decryptFile(tamperedFile, out).isFailure)
            assertFalse(out.exists())
            assertTrue(keyedStore.decryptToByteArray(tamperedFile).isFailure)
            assertTrue(store.decryptToByteArray(enc).isFailure)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun frameDeletionWithForgedPlaintextEndMarker_isRejected() {
        val dir = newTempDir()
        try {
            val key = generateKey()
            val store = EncryptedAudioStore { key }
            // 3 frames (160 KiB)
            val plain = ByteArray(160 * 1024).also { SecureRandom().nextBytes(it) }
            val src = File(dir, "multi.wav").apply { writeBytes(plain) }
            val enc = File(dir, "multi.enc")
            assertTrue(store.encryptFile(src, enc).isSuccess)
            val raw = enc.readBytes()
            val (frames, trailer) = parseFramesAndTrailer(raw)
            assertEquals(3, frames.size)

            // Attack 1: Drop frame 2 and append bare 0xFFFFFFFF sentinel
            val bareTrunc = File(dir, "bare_trunc.enc")
            DataOutputStream(bareTrunc.outputStream()).use { out ->
                out.write(magic)
                out.write(raw, frames[0].rawOffset, frames[0].rawLength)
                out.write(raw, frames[1].rawOffset, frames[1].rawLength)
                out.writeInt(endMarker)
            }
            assertTrue(store.decryptFile(bareTrunc, File(dir, "out1.wav")).isFailure)
            assertTrue(store.decryptToByteArray(bareTrunc).isFailure)

            // Attack 2: Drop frame 2 and reuse the REAL original authenticated END_MARKER trailer
            val reusedTrailer = File(dir, "reused_trailer.enc")
            DataOutputStream(reusedTrailer.outputStream()).use { out ->
                out.write(magic)
                out.write(raw, frames[0].rawOffset, frames[0].rawLength)
                out.write(raw, frames[1].rawOffset, frames[1].rawLength)
                out.write(trailer)
            }
            assertTrue(store.decryptFile(reusedTrailer, File(dir, "out2.wav")).isFailure)
            assertTrue(store.decryptToByteArray(reusedTrailer).isFailure)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun frameDuplicationAndIvTamper_areRejected() {
        val dir = newTempDir()
        try {
            val key = generateKey()
            val store = EncryptedAudioStore { key }
            val plain = ByteArray(150 * 1024).also { SecureRandom().nextBytes(it) }
            val src = File(dir, "dup.wav").apply { writeBytes(plain) }
            val enc = File(dir, "dup.enc")
            assertTrue(store.encryptFile(src, enc).isSuccess)
            val raw = enc.readBytes()
            val (frames, trailer) = parseFramesAndTrailer(raw)
            assertTrue(frames.size >= 2)

            // Duplicate frame 0 (even with index overwritten to 1, GCM AAD & IV uniqueness catch it)
            val dupFile = File(dir, "duplicated.enc")
            DataOutputStream(dupFile.outputStream()).use { out ->
                out.write(magic)
                out.write(raw, frames[0].rawOffset, frames[0].rawLength)
                // Rewrite copy of frame 0 with index = 1
                out.writeInt(1)
                out.write(frames[0].iv)
                out.writeInt(frames[0].cipherBytes.size)
                out.write(frames[0].cipherBytes)
                out.write(trailer)
            }
            assertTrue(store.decryptFile(dupFile, File(dir, "out_dup.wav")).isFailure)
            assertTrue(store.decryptToByteArray(dupFile).isFailure)

            // Flip 1 bit inside frame 0 IV
            val ivFlipped = raw.copyOf()
            ivFlipped[magic.size + 4] = (ivFlipped[magic.size + 4].toInt() xor 0x80).toByte()
            val ivFlippedFile = File(dir, "iv_flip.enc").apply { writeBytes(ivFlipped) }
            assertTrue(store.decryptFile(ivFlippedFile, File(dir, "out_iv.wav")).isFailure)
            assertTrue(store.decryptToByteArray(ivFlippedFile).isFailure)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun duplicateIvReuseAcrossFrames_andTrailerIvTamper_areRejected() {
        val dir = newTempDir()
        try {
            val key = generateKey()
            val store = EncryptedAudioStore { key }
            val reusedIv = ByteArray(12) { 0x5A }
            val endIv = ByteArray(12) { 0xA5.toByte() }
            val chunk0 = ByteArray(128) { 1 }
            val chunk1 = ByteArray(128) { 2 }

            // Craft a synthetically valid-looking 2-frame file that REUSES the same IV across frames 0 & 1
            val crafted = File(dir, "iv_reuse.enc")
            DataOutputStream(crafted.outputStream()).use { out ->
                out.write(magic)
                for ((idx, body) in listOf(chunk0, chunk1).withIndex()) {
                    val c = Cipher.getInstance("AES/GCM/NoPadding")
                    c.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, reusedIv))
                    c.updateAAD(buildAad(idx))
                    val ct = c.doFinal(body)
                    out.writeInt(idx)
                    out.write(reusedIv)
                    out.writeInt(ct.size)
                    out.write(ct)
                }
                val endPayload = ByteBuffer.allocate(12).putInt(2).putLong(256L).array()
                val ec = Cipher.getInstance("AES/GCM/NoPadding")
                ec.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, endIv))
                ec.updateAAD(buildEndAad(2))
                val ect = ec.doFinal(endPayload)
                out.writeInt(endMarker)
                out.write(endIv)
                out.writeInt(ect.size)
                out.write(ect)
            }
            assertTrue(store.decryptFile(crafted, File(dir, "out_reuse.wav")).isFailure)
            assertTrue(store.decryptToByteArray(crafted).isFailure)

            // Craft file where END_MARKER reuses frame 0's IV
            val craftedEndReuse = File(dir, "end_iv_reuse.enc")
            DataOutputStream(craftedEndReuse.outputStream()).use { out ->
                out.write(magic)
                val c = Cipher.getInstance("AES/GCM/NoPadding")
                c.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, reusedIv))
                c.updateAAD(buildAad(0))
                val ct = c.doFinal(chunk0)
                out.writeInt(0)
                out.write(reusedIv)
                out.writeInt(ct.size)
                out.write(ct)

                val endPayload = ByteBuffer.allocate(12).putInt(1).putLong(128L).array()
                val ec = Cipher.getInstance("AES/GCM/NoPadding")
                ec.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, reusedIv))
                ec.updateAAD(buildEndAad(1))
                val ect = ec.doFinal(endPayload)
                out.writeInt(endMarker)
                out.write(reusedIv)
                out.writeInt(ect.size)
                out.write(ect)
            }
            assertTrue(store.decryptFile(craftedEndReuse, File(dir, "out_end_reuse.wav")).isFailure)
            assertTrue(store.decryptToByteArray(craftedEndReuse).isFailure)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun byteInsertionRemoval_incompleteTrailer_andKeyFailure_areRejectedCleanly() {
        val dir = newTempDir()
        try {
            val key = generateKey()
            val store = EncryptedAudioStore { key }
            val plain = ByteArray(70 * 1024).also { SecureRandom().nextBytes(it) }
            val src = File(dir, "src.wav").apply { writeBytes(plain) }
            val enc = File(dir, "src.enc")
            assertTrue(store.encryptFile(src, enc).isSuccess)
            val raw = enc.readBytes()

            // Byte inserted in the middle
            val mid = raw.size / 2
            val inserted = raw.copyOfRange(0, mid) + byteArrayOf(0x7F) + raw.copyOfRange(mid, raw.size)
            val insFile = File(dir, "ins.enc").apply { writeBytes(inserted) }
            assertTrue(store.decryptToByteArray(insFile).isFailure)

            // Byte removed in the middle
            val removed = raw.copyOfRange(0, mid) + raw.copyOfRange(mid + 1, raw.size)
            val remFile = File(dir, "rem.enc").apply { writeBytes(removed) }
            assertTrue(store.decryptToByteArray(remFile).isFailure)

            // Truncated inside END_MARKER trailer (missing last 5 bytes)
            val halfTrailer = File(dir, "half_trailer.enc").apply {
                writeBytes(raw.copyOfRange(0, raw.size - 5))
            }
            assertTrue(store.decryptFile(halfTrailer, File(dir, "out_half.wav")).isFailure)
            assertTrue(store.decryptToByteArray(halfTrailer).isFailure)

            // Invalid/thrown Keystore key provider fails safely with zero output file
            val brokenKeyStore = EncryptedAudioStore {
                throw IllegalStateException("KeyPermanentlyInvalidatedException simulation")
            }
            val outBroken = File(dir, "out_broken.wav")
            assertTrue(brokenKeyStore.decryptFile(enc, outBroken).isFailure)
            assertFalse(outBroken.exists())
            assertTrue(brokenKeyStore.decryptToByteArray(enc).isFailure)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun emptyFile_andExactChunkBoundary_roundTripAndWipeCleanly() {
        val dir = newTempDir()
        try {
            val key = generateKey()
            val store = EncryptedAudioStore { key }

            for (size in listOf(0, chunkSize, chunkSize * 2)) {
                val payload = ByteArray(size).also { SecureRandom().nextBytes(it) }
                val src = File(dir, "b_$size.wav").apply { writeBytes(payload) }
                val enc = File(dir, "b_$size.enc")
                val dec = File(dir, "b_${size}_dec.wav")

                assertTrue("encrypt failed for $size", store.encryptFile(src, enc).isSuccess)
                assertTrue("decryptFile failed for $size", store.decryptFile(enc, dec).isSuccess)
                assertArrayEquals(payload, dec.readBytes())

                val mem = store.decryptToByteArray(enc).getOrThrow()
                try {
                    assertArrayEquals(payload, mem)
                } finally {
                    SecureFileUtils.wipeBytes(mem)
                }
                assertTrue(mem.all { it == 0.toByte() })
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
