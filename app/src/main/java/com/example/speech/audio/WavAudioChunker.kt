package com.example.speech.audio

import com.example.core.security.SecureFileUtils
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import kotlin.math.min

data class AudioChunk(
    val index: Int,
    val file: File,
    val startOffsetBytes: Long,
    val pcmLengthBytes: Long
) {
    val durationSeconds: Double
        get() = pcmLengthBytes.toDouble() / WavFileHelper.BYTES_PER_SECOND.toDouble()
}

/**
 * Splits long 16 kHz / 16-bit / mono WAV files into valid standalone WAV chunks
 * strictly below Ditfa's 2-minute / 25 MB limit.
 *
 * Boundary quality design:
 * - Searches backward within a quiet-window (83s..95s) for the lowest-energy 250ms silence frame.
 * - Cuts cleanly at that quiet frame (zero byte overlap, zero byte loss, 2-byte PCM aligned).
 * - Sum of all chunk PCM byte lengths ALWAYS equals the original PCM data length exactly.
 */
object WavAudioChunker {
    const val DEFAULT_TARGET_CHUNK_SECONDS = 95
    const val DEFAULT_SEARCH_WINDOW_SECONDS = 12
    private const val ENERGY_WINDOW_BYTES = WavFileHelper.BYTES_PER_SECOND / 4 // 250 ms = 8000 bytes

    fun splitIntoChunks(
        sourceWav: File,
        outputDir: File,
        targetChunkSeconds: Int = DEFAULT_TARGET_CHUNK_SECONDS,
        searchWindowSeconds: Int = DEFAULT_SEARCH_WINDOW_SECONDS
    ): List<AudioChunk> {
        require(sourceWav.exists() && sourceWav.length() > WavFileHelper.HEADER_SIZE) {
            "فایل صوتی برای قطعه‌بندی نامعتبر یا خالی است."
        }
        outputDir.mkdirs()
        restrictOwnerOnly(outputDir, isDirectory = true)

        val totalPcmBytes = (sourceWav.length() - WavFileHelper.HEADER_SIZE).let {
            it - (it % WavFileHelper.BYTES_PER_SAMPLE)
        }
        val targetBytes = targetChunkSeconds.toLong() * WavFileHelper.BYTES_PER_SECOND
        val windowBytes = searchWindowSeconds.toLong() * WavFileHelper.BYTES_PER_SECOND

        // If already fits comfortably under target limit, return single reference without copying
        if (totalPcmBytes <= targetBytes) {
            return listOf(
                AudioChunk(
                    index = 0,
                    file = sourceWav,
                    startOffsetBytes = 0L,
                    pcmLengthBytes = totalPcmBytes
                )
            )
        }

        val chunks = mutableListOf<AudioChunk>()
        RandomAccessFile(sourceWav, "r").use { raf ->
            var cursor = 0L
            var chunkIndex = 0
            while (cursor < totalPcmBytes) {
                val remaining = totalPcmBytes - cursor
                val chunkEnd = if (remaining <= targetBytes) {
                    totalPcmBytes
                } else {
                    val searchEnd = min(cursor + targetBytes, totalPcmBytes)
                    val searchStart = (searchEnd - windowBytes).coerceAtLeast(cursor + WavFileHelper.BYTES_PER_SECOND)
                    findQuietestBoundary(raf, searchStart, searchEnd)
                }

                val chunkPcmLen = (chunkEnd - cursor).let { it - (it % WavFileHelper.BYTES_PER_SAMPLE) }
                val outFile = File(outputDir, "chunk_${chunkIndex}_${System.currentTimeMillis()}.wav")
                writeChunkWav(raf, cursor, chunkPcmLen, outFile)

                chunks.add(
                    AudioChunk(
                        index = chunkIndex,
                        file = outFile,
                        startOffsetBytes = cursor,
                        pcmLengthBytes = chunkPcmLen
                    )
                )
                cursor += chunkPcmLen
                chunkIndex++
            }
        }
        return chunks
    }

    private fun findQuietestBoundary(
        raf: RandomAccessFile,
        searchStartPcmOffset: Long,
        searchEndPcmOffset: Long
    ): Long {
        val alignedStart = searchStartPcmOffset - (searchStartPcmOffset % WavFileHelper.BYTES_PER_SAMPLE)
        val alignedEnd = searchEndPcmOffset - (searchEndPcmOffset % WavFileHelper.BYTES_PER_SAMPLE)
        if (alignedEnd - alignedStart <= ENERGY_WINDOW_BYTES) return alignedEnd

        val buffer = ByteArray(ENERGY_WINDOW_BYTES)
        var bestOffset = alignedEnd
        var bestEnergy = Float.MAX_VALUE
        var pos = alignedStart

        try {
            while (pos + ENERGY_WINDOW_BYTES <= alignedEnd) {
                raf.seek(WavFileHelper.HEADER_SIZE + pos)
                val read = raf.read(buffer, 0, ENERGY_WINDOW_BYTES)
                if (read >= 2) {
                    val energy = WavFileHelper.calculateNormalizedRms(buffer, read)
                    if (energy < bestEnergy) {
                        bestEnergy = energy
                        bestOffset = pos + (ENERGY_WINDOW_BYTES / 2)
                    }
                }
                pos += ENERGY_WINDOW_BYTES / 2 // 125ms step
            }
        } finally {
            SecureFileUtils.wipeBytes(buffer)
        }
        return bestOffset - (bestOffset % WavFileHelper.BYTES_PER_SAMPLE)
    }

    private fun writeChunkWav(
        raf: RandomAccessFile,
        pcmStartOffset: Long,
        pcmLength: Long,
        outFile: File
    ) {
        val buffer = ByteArray(16 * 1024)
        try {
            FileOutputStream(outFile).use { fos ->
                fos.write(WavFileHelper.buildHeader(pcmLength))
                raf.seek(WavFileHelper.HEADER_SIZE + pcmStartOffset)
                var remaining = pcmLength
                while (remaining > 0L) {
                    val toRead = min(buffer.size.toLong(), remaining).toInt()
                    val read = raf.read(buffer, 0, toRead)
                    if (read <= 0) break
                    fos.write(buffer, 0, read)
                    remaining -= read
                }
                fos.flush()
            }
            restrictOwnerOnly(outFile, isDirectory = false)
        } catch (t: Throwable) {
            SecureFileUtils.secureDelete(outFile)
            throw t
        } finally {
            SecureFileUtils.wipeBytes(buffer)
        }
    }

    fun cleanupChunkFiles(chunks: List<AudioChunk>, sourceWav: File) {
        chunks.forEach { chunk ->
            if (chunk.file.absolutePath != sourceWav.absolutePath && chunk.file.exists()) {
                SecureFileUtils.secureDelete(chunk.file)
            }
        }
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
}
