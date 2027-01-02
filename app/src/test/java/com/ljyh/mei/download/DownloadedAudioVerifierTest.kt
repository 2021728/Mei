package com.ljyh.mei.download

import com.ljyh.mei.playback.source.QualityTier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DownloadedAudioVerifierTest {

    private val verifier = DownloadedAudioVerifier()

    @Test fun flacStreamInfoGivesExactRateDepthAndDuration() {
        // 44.1 kHz / 16 bit / 10 s of 16/44.1 FLAC.
        val result = verifier.verifyHead(flac(44_100, 16, 441_000L), sizeBytes = 1_100_000)
        assertEquals("flac", result?.facts?.container)
        assertEquals(44_100, result?.facts?.sampleRate)
        assertEquals(16, result?.facts?.bitDepth)
        assertEquals(10_000L, result?.facts?.durationMs)
        assertEquals(QualityTier.Lossless, result?.tier)
    }

    @Test fun hiResFlacIsDetectedByDepthOrRate() {
        // 24 bit / 44.1 kHz already counts as Hi-Res, and so does 96 kHz / 16 bit.
        assertEquals(QualityTier.HiRes, verifier.verifyHead(flac(44_100, 24, 441_000L), 3_000_000)?.tier)
        assertEquals(QualityTier.HiRes, verifier.verifyHead(flac(96_000, 16, 960_000L), 20_000_000)?.tier)
    }

    @Test fun mp3FrameHeaderDistinguishes320kFrom128k() {
        val high = verifier.verifyHead(mp3Frame(bitrateIndex = 14, sampleIndex = 0), sizeBytes = 1_000_000)
        assertEquals("mp3", high?.facts?.container)
        assertEquals(44_100, high?.facts?.sampleRate)
        assertEquals(320, high?.facts?.bitrateKbps)
        assertEquals(QualityTier.High, high?.tier)

        val low = verifier.verifyHead(mp3Frame(bitrateIndex = 9, sampleIndex = 0), sizeBytes = 400_000)
        assertEquals(128, low?.facts?.bitrateKbps)
        assertEquals(QualityTier.Low, low?.tier)
    }

    @Test fun unknownBytesAreNotGuessed() {
        assertNull(verifier.verifyHead(ByteArray(64), 1_000))
    }

    @Test fun mp4BytesAreNotMistakenForALowBitrateMp3() {
        // M4A/AAC (NetEase's 320k response) with a stray sync-like sequence in its payload: the
        // MP4 signature must send it to the taglib/platform path instead of a fake 12 kHz frame.
        val mp4 = ByteArray(8192).also {
            "ftypM4A isom".toByteArray().copyInto(it, 4)
            it[2048] = 0xFF.toByte()
            it[2049] = 0xE2.toByte()
            it[2050] = 0x14.toByte()
            it[2051] = 0x00
        }
        assertNull(verifier.verifyHead(mp4, mp4.size.toLong()))
    }

    @Test fun loneSyncWordInsideRandomDataIsIgnored() {
        // A valid-looking frame header followed by zeros does not chain to a second frame.
        val junk = ByteArray(8192).also {
            it[100] = 0xFF.toByte()
            it[101] = 0xFB.toByte()
            it[102] = 0xE0.toByte()
            it[103] = 0x00
        }
        assertNull(verifier.verifyHead(junk, junk.size.toLong()))
    }

    @Test fun judgeDistinguishesMatchFallbackBelowFloorAndUnknown() {
        assertEquals(
            QualityVerdict.MATCH,
            DownloadQualityJudge.verdict(QualityTier.Lossless, QualityTier.Lossless, 200_000, 200_000),
        )
        assertEquals(
            QualityVerdict.FALLBACK,
            DownloadQualityJudge.verdict(QualityTier.Lossless, QualityTier.High, 200_000, 200_000),
        )
        assertEquals(
            QualityVerdict.BELOW_FLOOR,
            DownloadQualityJudge.verdict(QualityTier.Lossless, QualityTier.Low, 200_000, 200_000),
        )
        assertEquals(
            QualityVerdict.UNKNOWN,
            DownloadQualityJudge.verdict(QualityTier.Lossless, null, 200_000, 200_000),
        )
        assertEquals(
            QualityVerdict.DURATION_MISMATCH,
            DownloadQualityJudge.verdict(QualityTier.Lossless, QualityTier.Lossless, 120_000, 200_000),
        )
        // A standard request keeps its own floor: nothing sits below it.
        assertEquals(
            QualityVerdict.MATCH,
            DownloadQualityJudge.verdict(QualityTier.Low, QualityTier.Low, 100_000, 100_000),
        )
    }

    @Test fun downloadFloorIs320kUnlessTheRequestIsLower() {
        assertEquals(QualityTier.High, DownloadQualityJudge.floorFor(QualityTier.HiRes))
        assertEquals(QualityTier.High, DownloadQualityJudge.floorFor(QualityTier.Lossless))
        assertEquals(QualityTier.High, DownloadQualityJudge.floorFor(QualityTier.High))
        assertEquals(QualityTier.Low, DownloadQualityJudge.floorFor(QualityTier.Low))
    }

    @Test fun durationToleranceShrinksWithSongLength() {
        assertEquals(2_000L, DownloadQualityJudge.toleranceMs(120_000L))
        assertEquals(3_000L, DownloadQualityJudge.toleranceMs(300_000L))
        assertEquals(5_000L, DownloadQualityJudge.toleranceMs(600_000L))
        assertEquals(5_000L, DownloadQualityJudge.toleranceMs(1_800_000L))
        // Ten seconds missing from a four-minute song is now rejected (old tolerance was 15 s).
        assertEquals(
            QualityVerdict.DURATION_MISMATCH,
            DownloadQualityJudge.verdict(QualityTier.Lossless, QualityTier.Lossless, 230_000, 240_000),
        )
        // A small metadata drift inside the tolerance still passes.
        assertEquals(
            QualityVerdict.MATCH,
            DownloadQualityJudge.verdict(QualityTier.Lossless, QualityTier.Lossless, 238_500, 240_000),
        )
    }

    // region fixtures

    private fun flac(sampleRate: Int, bitDepth: Int, totalSamples: Long): ByteArray {
        val streamInfo = ByteArray(34)
        val p = 0
        streamInfo[p + 10] = ((sampleRate shr 12) and 0xFF).toByte()
        streamInfo[p + 11] = ((sampleRate shr 4) and 0xFF).toByte()
        streamInfo[p + 12] = (((sampleRate and 0x0F) shl 4) or
            ((1 and 0x07) shl 1) or ((bitDepth - 1) ushr 4 and 0x01)).toByte()
        streamInfo[p + 13] = ((((bitDepth - 1) and 0x0F) shl 4) or
            ((totalSamples ushr 32).toInt() and 0x0F)).toByte()
        streamInfo[p + 14] = ((totalSamples ushr 24).toInt() and 0xFF).toByte()
        streamInfo[p + 15] = ((totalSamples ushr 16).toInt() and 0xFF).toByte()
        streamInfo[p + 16] = ((totalSamples ushr 8).toInt() and 0xFF).toByte()
        streamInfo[p + 17] = (totalSamples.toInt() and 0xFF).toByte()
        return "fLaC".toByteArray() +
            byteArrayOf(0x00, 0x00, 0x00, 34) +
            streamInfo + ByteArray(32)
    }

    /** Consecutive MPEG-1 Layer III frames (44.1 kHz, no padding, no CRC). */
    private fun mp3Frame(bitrateIndex: Int, sampleIndex: Int): ByteArray {
        val kbps = intArrayOf(0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 0)[bitrateIndex]
        val frameLength = 144 * kbps * 1000 / 44_100
        val frames = 4
        val out = ByteArray(frameLength * frames)
        for (f in 0 until frames) {
            val p = f * frameLength
            out[p] = 0xFF.toByte()
            out[p + 1] = 0xFB.toByte()
            out[p + 2] = ((bitrateIndex shl 4) or (sampleIndex shl 2)).toByte()
            out[p + 3] = 0x00
        }
        return out
    }

    // endregion
}
