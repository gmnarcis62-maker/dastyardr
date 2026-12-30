package com.example

import com.example.speech.SpeechEngineError
import com.example.speech.audio.WavFileHelper
import com.example.speech.ditfa.DitfaOnlineSpeechEngine
import com.example.speech.vosk.VoskModelManager
import com.example.speech.vosk.VoskOfflineSpeechEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SpeechPhase3UnitTest {

    @Test
    fun wavHeader_hasValidRiffWavePcmFormat() {
        val pcmBytes = 32_000L // 1 second at 16kHz 16-bit mono
        val header = WavFileHelper.buildHeader(pcmBytes)
        assertEquals(WavFileHelper.HEADER_SIZE, header.size)
        assertEquals("RIFF", String(header.copyOfRange(0, 4)))
        assertEquals("WAVE", String(header.copyOfRange(8, 12)))
        assertEquals("fmt ", String(header.copyOfRange(12, 16)))
        assertEquals("data", String(header.copyOfRange(36, 40)))
    }

    @Test
    fun rmsAudioLevel_distinguishesSilenceFromSignal() {
        val silence = ByteArray(1024)
        assertEquals(0f, WavFileHelper.calculateNormalizedRms(silence, silence.size), 0.001f)

        val loud = ByteArray(1024)
        var i = 0
        while (i + 1 < loud.size) {
            loud[i] = 0x00
            loud[i + 1] = 0x40 // amplitude ~16384
            i += 2
        }
        assertTrue(WavFileHelper.calculateNormalizedRms(loud, loud.size) > 0.5f)
    }

    @Test
    fun voskJsonParser_parsesPartialAndFinalText() {
        assertEquals(
            "بیمار شکایت از سردرد دارد",
            VoskOfflineSpeechEngine.parseTextField("""{"text": "بیمار شکایت از سردرد دارد"}""", "text")
        )
        assertEquals(
            "سردرد",
            VoskOfflineSpeechEngine.parseTextField("""{"partial": "سردرد"}""", "partial")
        )
        assertEquals("", VoskOfflineSpeechEngine.parseTextField("invalid-json", "text"))
    }

    @Test
    fun ditfaVerboseJsonParser_extractsTextDurationAndHeaders() {
        val raw = """{"task":"transcribe","language":"persian","duration":4.2,"text":"تب و لرز از دیروز"}"""
        val meta = DitfaOnlineSpeechEngine.parseVerboseJsonResponse(
            rawBody = raw,
            chargeMode = "paid",
            audioSecondsHeader = "4.2"
        )
        assertEquals("تب و لرز از دیروز", meta.text)
        assertEquals("persian", meta.detectedLanguage)
        assertEquals(4.2, meta.durationSeconds!!, 0.01)
        assertEquals("paid", meta.chargeMode)
    }

    @Test
    fun ditfaErrorMapper_mapsDocumentedStatusCodes() {
        assertTrue(DitfaOnlineSpeechEngine.mapHttpError(401, "") is SpeechEngineError.AuthFailed)
        assertTrue(DitfaOnlineSpeechEngine.mapHttpError(402, "") is SpeechEngineError.QuotaExceeded)
        assertTrue(DitfaOnlineSpeechEngine.mapHttpError(429, "rate_limited") is SpeechEngineError.RateLimited)
        assertTrue(DitfaOnlineSpeechEngine.mapHttpError(400, "too_long") is SpeechEngineError.AudioTooLong)
        assertTrue(DitfaOnlineSpeechEngine.mapHttpError(503, "busy") is SpeechEngineError.ConnectionFailed)
    }

    @Test(expected = SecurityException::class)
    fun voskUnzipSafely_rejectsZipSlipTraversal() {
        val tempZip = File.createTempFile("zipslip", ".zip")
        val targetDir = java.nio.file.Files.createTempDirectory("extract_test").toFile()
        try {
            ZipOutputStream(FileOutputStream(tempZip)).use { zos ->
                zos.putNextEntry(ZipEntry("../evil.txt"))
                zos.write("bad".toByteArray())
                zos.closeEntry()
            }
            VoskModelManager.unzipSafely(tempZip, targetDir)
        } finally {
            tempZip.delete()
            targetDir.deleteRecursively()
        }
    }
}
