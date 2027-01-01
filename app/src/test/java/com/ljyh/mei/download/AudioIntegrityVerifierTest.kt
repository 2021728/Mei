package com.ljyh.mei.download

import com.ljyh.mei.playback.source.QualityTier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AudioIntegrityVerifierTest {

    private class FakeProbe(
        private val durationMs: Long?,
        private val startOk: Boolean = true,
        private val tailOk: Boolean = true,
        private val available: Boolean = true,
    ) : AudioPlatformProbe {
        override fun probe(file: File): PlatformProbeResult = PlatformProbeResult(
            available = available,
            durationMs = durationMs,
            startDecodable = startOk,
            tailDecodable = tailOk,
        )
    }

    private fun verifier(probe: AudioPlatformProbe?) = AudioIntegrityVerifier(DownloadedAudioVerifier()).apply {
        platformProbe = probe
    }

    private fun flacFile(durationMs: Long = 10_000L, extra: Int = 2048): File {
        val sampleRate = 44_100
        val totalSamples = sampleRate.toLong() * durationMs / 1000L
        val streamInfo = ByteArray(34)
        streamInfo[10] = ((sampleRate shr 12) and 0xFF).toByte()
        streamInfo[11] = ((sampleRate shr 4) and 0xFF).toByte()
        streamInfo[12] = (((sampleRate and 0x0F) shl 4) or ((1 and 0x07) shl 1)).toByte()
        streamInfo[13] = (((16 - 1) and 0x0F) shl 4 or ((totalSamples ushr 32).toInt() and 0x0F)).toByte()
        streamInfo[14] = ((totalSamples ushr 24).toInt() and 0xFF).toByte()
        streamInfo[15] = ((totalSamples ushr 16).toInt() and 0xFF).toByte()
        streamInfo[16] = ((totalSamples ushr 8).toInt() and 0xFF).toByte()
        streamInfo[17] = (totalSamples.toInt() and 0xFF).toByte()
        val bytes = "fLaC".toByteArray() + byteArrayOf(0x00, 0x00, 0x00, 34) + streamInfo + ByteArray(extra)
        val file = File.createTempFile("integrity-", ".flac")
        file.writeBytes(bytes)
        file.deleteOnExit()
        return file
    }

    @Test fun completeFlacWithMatchingSizeAndDecodableTailPasses() {
        val file = flacFile()
        val report = verifier(FakeProbe(10_000L)).verify(file, expectedBytes = file.length(), expectedDurationMs = 10_000L)
        assertTrue(report.ok)
        assertEquals(IntegrityVerdict.OK, report.verdict)
        assertEquals(QualityTier.Lossless, report.tier)
        assertEquals(10_000L, report.durationMs)
    }

    @Test fun sizeMismatchIsRejectedBeforeAnythingElse() {
        val file = flacFile()
        val report = verifier(FakeProbe(10_000L)).verify(file, expectedBytes = file.length() + 10, expectedDurationMs = 10_000L)
        assertFalse(report.ok)
        assertEquals(IntegrityVerdict.SIZE_MISMATCH, report.verdict)
    }

    @Test fun undecodableTailIsReportedAsTruncated() {
        val file = flacFile()
        val report = verifier(FakeProbe(10_000L, tailOk = false)).verify(file, expectedBytes = null, expectedDurationMs = null)
        assertFalse(report.ok)
        assertEquals(IntegrityVerdict.TRUNCATED, report.verdict)
    }

    @Test fun missingTenSecondsFailsTheTighterDurationTolerance() {
        val file = flacFile(durationMs = 230_000L, extra = 4096)
        val report = verifier(FakeProbe(230_000L)).verify(file, expectedBytes = null, expectedDurationMs = 240_000L)
        assertFalse(report.ok)
        assertEquals(IntegrityVerdict.DURATION_MISMATCH, report.verdict)
    }

    @Test fun smallMetadataDifferenceWithinTwoSecondsPasses() {
        val file = flacFile(durationMs = 238_500L, extra = 4096)
        val report = verifier(FakeProbe(239_000L)).verify(file, expectedBytes = null, expectedDurationMs = 240_000L)
        assertTrue(report.ok)
    }

    @Test fun corruptBytesAreUndecodable() {
        val file = File.createTempFile("integrity-", ".bin").apply { writeBytes(ByteArray(4096) { 7 }) }
        val report = verifier(FakeProbe(null, available = false)).verify(file)
        assertFalse(report.ok)
        assertEquals(IntegrityVerdict.UNDECODABLE, report.verdict)
        file.delete()
    }
}
