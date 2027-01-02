package com.ljyh.mei.download

import com.ljyh.mei.playback.source.AudioFormatTier
import com.ljyh.mei.playback.source.QualityTier
import org.jaudiotagger.audio.AudioFileIO
import javax.inject.Inject
import java.io.File
import java.io.InputStream
import java.io.ByteArrayOutputStream

/**
 * Reads what a downloaded or stored audio file really is (container, sample rate, bit depth,
 * bitrate, duration) and classifies it into a [QualityTier]. Sources can announce a quality;
 * only the bytes on disk can prove it.
 *
 * FLAC, MP3 and WAV headers are parsed here directly so the logic is testable on plain JVM and
 * reads only a small head of the file. Everything else falls back to jaudiotagger's header parser.
 */
class DownloadedAudioVerifier @Inject constructor() {

    data class Facts(
        val container: String,
        val mime: String?,
        val sampleRate: Int?,
        val bitDepth: Int?,
        val bitrateKbps: Int?,
        val durationMs: Long?,
    )

    data class Result(val facts: Facts?, val tier: QualityTier?)

    fun verify(file: File): Result {
        val size = file.length()
        if (size <= 0) return Result(null, null)
        val head = try {
            file.inputStream().use { readHead(it) }
        } catch (_: Exception) {
            return Result(null, null)
        }
        parseHead(head, size)?.let { return it }
        return verifyWithTagLib(file, size) ?: Result(null, null)
    }

    /** Header-only verification for streams (content:// URIs); returns null for other containers. */
    fun verifyHead(head: ByteArray, sizeBytes: Long): Result? = parseHead(head, sizeBytes)

    /** Reads at most [headSize] bytes from a local file for header-only checks. */
    fun readHead(input: InputStream, headSize: Int = HEAD_LIMIT): ByteArray =
        try {
            input.use { readUpTo(it, headSize) }
        } catch (_: Exception) {
            ByteArray(0)
        }

    private fun parseHead(bytes: ByteArray, sizeBytes: Long): Result? =
        parseFlac(bytes, sizeBytes) ?: parseWav(bytes, sizeBytes) ?: run {
            // MP4/M4A streams (AAC) must not be scanned for MPEG audio frames: random bytes in
            // their moov/mdat boxes look like 12 kHz / 8 kbps sync words and would be misread as
            // a low-quality MP3. Leave them to taglib or the platform decoder.
            if (looksLikeMp4(bytes)) return@run null
            parseMp3(bytes, sizeBytes)
        }

    private fun looksLikeMp4(b: ByteArray): Boolean =
        b.size >= 12 && b[4] == 'f'.code.toByte() && b[5] == 't'.code.toByte() &&
            b[6] == 'y'.code.toByte() && b[7] == 'p'.code.toByte()

    private fun parseFlac(b: ByteArray, size: Long): Result? {
        if (b.size < 8 || b[0] != 'f'.code.toByte() || b[1] != 'L'.code.toByte() ||
            b[2] != 'a'.code.toByte() || b[3] != 'C'.code.toByte()
        ) return null
        // Walk metadata blocks to the STREAMINFO block (type 0).
        var pos = 4
        while (pos + 4 <= b.size) {
            val type = b[pos].toInt() and 0x7F
            val length = ((b[pos + 1].toInt() and 0xFF) shl 16) or
                ((b[pos + 2].toInt() and 0xFF) shl 8) or (b[pos + 3].toInt() and 0xFF)
            val dataStart = pos + 4
            if (type == 0) {
                if (dataStart + 18 > b.size) return null
                val p = dataStart
                val sampleRate = ((b[p + 10].toInt() and 0xFF) shl 12) or
                    ((b[p + 11].toInt() and 0xFF) shl 4) or
                    ((b[p + 12].toInt() and 0xF0) ushr 4)
                val bitDepth = (((b[p + 12].toInt() and 0x01) shl 4) or
                    ((b[p + 13].toInt() and 0xF0) ushr 4)) + 1
                val totalSamples = ((b[p + 13].toLong() and 0x0F) shl 32) or
                    ((b[p + 14].toLong() and 0xFF) shl 24) or
                    ((b[p + 15].toLong() and 0xFF) shl 16) or
                    ((b[p + 16].toLong() and 0xFF) shl 8) or
                    (b[p + 17].toLong() and 0xFF)
                if (sampleRate <= 0) return null
                val durationMs = if (totalSamples > 0) totalSamples * 1000L / sampleRate else null
                val kbps = if (durationMs != null && durationMs > 0) {
                    (size * 8 / durationMs).toInt()
                } else null
                val facts = Facts("flac", "audio/flac", sampleRate, bitDepth, kbps, durationMs)
                return Result(facts, AudioFormatTier.of("audio/flac", sampleRate, kbps?.times(1000), bitDepth))
            }
            pos = dataStart + length
        }
        return null
    }

    private fun parseMp3(b: ByteArray, size: Long): Result? {
        var i = 0
        if (b.size >= 10 && b[0] == 'I'.code.toByte() && b[1] == 'D'.code.toByte() && b[2] == '3'.code.toByte()) {
            val tagSize = ((b[6].toInt() and 0x7F) shl 21) or ((b[7].toInt() and 0x7F) shl 14) or
                ((b[8].toInt() and 0x7F) shl 7) or (b[9].toInt() and 0x7F)
            i = 10 + tagSize
        }
        while (i + 4 <= b.size) {
            val b0 = b[i].toInt() and 0xFF
            val b1 = b[i + 1].toInt() and 0xFF
            if (b0 == 0xFF && (b1 and 0xE0) == 0xE0) {
                val versionBits = (b1 ushr 3) and 0x03
                val layerBits = (b1 ushr 1) and 0x03
                val b2 = b[i + 2].toInt() and 0xFF
                val b3 = b[i + 3].toInt() and 0xFF
                val bitrateIdx = (b2 ushr 4) and 0x0F
                val sampleIdx = (b2 ushr 2) and 0x03
                val channelMode = (b3 ushr 6) and 0x03
                val valid = versionBits != 1 && layerBits != 0 &&
                    bitrateIdx != 0 && bitrateIdx != 15 && sampleIdx != 3
                if (valid) {
                    val version = when (versionBits) { 3 -> 1; 2 -> 2; else -> 25 }
                    // Layer bits: 01 = Layer III, 10 = Layer II, 11 = Layer I.
                    val layer = when (layerBits) { 1 -> 3; 2 -> 2; else -> 1 }
                    val bitrateKbps = bitrateTable(version, layer).getOrNull(bitrateIdx) ?: 0
                    val sampleRate = sampleRateTable(version).getOrNull(sampleIdx) ?: 0
                    if (bitrateKbps > 0 && sampleRate > 0) {
                        val samplesPerFrame = when {
                            layer == 3 -> if (version == 1) 1152 else 576
                            layer == 2 -> 1152
                            else -> 384
                        }
                        val padding = (b2 ushr 1) and 0x01
                        val frameLength = when (layer) {
                            1 -> (12 * bitrateKbps * 1000 / sampleRate + padding) * 4
                            2 -> 144 * bitrateKbps * 1000 / sampleRate + padding
                            else -> (if (version == 1) 144 else 72) * bitrateKbps * 1000 / sampleRate + padding
                        }
                        // A lone sync word is not enough: the next frame must sit exactly one frame
                        // length later with a matching header, or we are looking at random bytes.
                        val next = i + frameLength
                        val chained = frameLength <= 0 || next + 4 > b.size ||
                            isMatchingFrameHeader(b, next, version, layer, sampleRate)
                        if (frameLength > 0 && chained) {
                            val frames = xingFrames(b, i, version, channelMode)
                            val durationMs: Long? = when {
                                frames != null && frames > 0 ->
                                    frames * samplesPerFrame * 1000L / sampleRate
                                else -> size * 8 / bitrateKbps
                            }
                            val avgKbps = if (durationMs != null && durationMs > 0) {
                                ((size * 8) / durationMs).toInt().coerceAtLeast(1)
                            } else bitrateKbps
                            val facts = Facts("mp3", "audio/mpeg", sampleRate, null, avgKbps, durationMs)
                            return Result(facts, AudioFormatTier.of("audio/mpeg", sampleRate, avgKbps * 1000, null))
                        }
                    }
                }
            }
            i++
        }
        return null
    }

    /** True when [pos] holds a frame header with the same MPEG version, layer and sample rate. */
    private fun isMatchingFrameHeader(
        b: ByteArray,
        pos: Int,
        version: Int,
        layer: Int,
        sampleRate: Int,
    ): Boolean {
        if (pos + 4 > b.size) return false
        val b0 = b[pos].toInt() and 0xFF
        val b1 = b[pos + 1].toInt() and 0xFF
        if (b0 != 0xFF || (b1 and 0xE0) != 0xE0) return false
        val versionBits = (b1 ushr 3) and 0x03
        val layerBits = (b1 ushr 1) and 0x03
        if (versionBits == 1 || layerBits == 0) return false
        val nextVersion = when (versionBits) { 3 -> 1; 2 -> 2; else -> 25 }
        val nextLayer = when (layerBits) { 1 -> 3; 2 -> 2; else -> 1 }
        if (nextVersion != version || nextLayer != layer) return false
        val b2 = b[pos + 2].toInt() and 0xFF
        val bitrateIdx = (b2 ushr 4) and 0x0F
        val sampleIdx = (b2 ushr 2) and 0x03
        if (bitrateIdx == 0 || bitrateIdx == 15 || sampleIdx == 3) return false
        return sampleRateTable(nextVersion).getOrNull(sampleIdx) == sampleRate
    }

    private fun xingFrames(b: ByteArray, frameStart: Int, version: Int, channelMode: Int): Long? {
        // Xing/Info sits after the side information block of an MPEG-1/2 Layer III frame.
        val sideInfo = when {
            version == 1 && channelMode == 3 -> 17
            version == 1 -> 32
            channelMode == 3 -> 9
            else -> 17
        }
        val x = frameStart + 4 + sideInfo
        if (x + 12 > b.size) return null
        val tag = String(b, x, 4, Charsets.ISO_8859_1)
        if (tag != "Xing" && tag != "Info") return null
        val flags = be32(b, x + 4)
        if ((flags and 1L) == 0L) return null
        return be32(b, x + 8).takeIf { it > 0 }
    }

    private fun parseWav(b: ByteArray, size: Long): Result? {
        if (b.size < 44 || b[0] != 'R'.code.toByte() || b[1] != 'I'.code.toByte() ||
            b[2] != 'F'.code.toByte() || b[3] != 'F'.code.toByte() ||
            b[8] != 'W'.code.toByte() || b[9] != 'A'.code.toByte() ||
            b[10] != 'V'.code.toByte() || b[11] != 'E'.code.toByte()
        ) return null
        var pos = 12
        var sampleRate = 0
        var byteRate = 0
        var bitDepth: Int? = null
        while (pos + 8 <= b.size) {
            val id = String(b, pos, 4, Charsets.ISO_8859_1)
            val chunkSize = le32(b, pos + 4)
            val body = pos + 8
            if (id == "fmt " && body + 16 <= b.size) {
                sampleRate = le32(b, body + 4).toInt()
                byteRate = le32(b, body + 8).toInt()
                bitDepth = le16(b, body + 14).takeIf { it > 0 }
            }
            if (id == "data") {
                if (sampleRate <= 0 || byteRate <= 0) return null
                val dataSize = if (size > body) (size - body.coerceAtLeast(0)) else (chunkSize and 0xFFFFFFFFL)
                val durationMs = if (byteRate > 0) dataSize * 1000L / byteRate else null
                val facts = Facts("wav", "audio/wav", sampleRate, bitDepth, byteRate * 8 / 1000, durationMs)
                return Result(facts, AudioFormatTier.of("audio/wav", sampleRate, byteRate * 8, bitDepth))
            }
            val advance = chunkSize.toLong().let { if (it <= 0) 4 else it + (it and 1) }
            if (body + advance > Int.MAX_VALUE) break
            pos = body + advance.toInt()
        }
        return null
    }

    private fun verifyWithTagLib(file: File, size: Long): Result? {
        val header = runCatching { AudioFileIO.read(file).audioHeader }.getOrNull() ?: return null
        val sampleRate = runCatching { header.sampleRateAsNumber }.getOrNull()?.takeIf { it > 0 }
            ?: runCatching { header.sampleRate.toIntOrNull() }.getOrNull()
        val bitDepth = runCatching { header.bitsPerSample }.getOrNull()?.takeIf { it > 0 }
        val bitrateKbps = runCatching { header.bitRateAsNumber.toInt() }.getOrNull()?.takeIf { it > 0 }
            ?: runCatching { header.bitRate.toIntOrNull() }.getOrNull()
        val seconds = runCatching { header.trackLength }.getOrNull()?.takeIf { it > 0 }
        val container = runCatching { header.encodingType }.getOrNull()?.lowercase()?.takeIf { it.isNotBlank() }
            ?: file.extension.lowercase().takeIf { it.isNotBlank() }
            ?: return null
        val mime = mimeFor(container)
        val durationMs = seconds?.let { it * 1000L }
        val facts = Facts(container, mime, sampleRate, bitDepth, bitrateKbps, durationMs)
        val tier = AudioFormatTier.of(mime, sampleRate, bitrateKbps?.times(1000), bitDepth)
        return Result(facts, tier)
    }

    private fun mimeFor(container: String): String? = when {
        container.contains("flac") -> "audio/flac"
        container.contains("mp3") || container.contains("mpeg") -> "audio/mpeg"
        container.contains("mp4") || container.contains("m4a") || container.contains("aac") -> "audio/mp4"
        container.contains("ogg") || container.contains("opus") || container.contains("vorbis") -> "audio/ogg"
        container.contains("wav") -> "audio/wav"
        container.contains("aiff") -> "audio/aiff"
        else -> null
    }

    private fun bitrateTable(version: Int, layer: Int): IntArray = when {
        version == 1 && layer == 3 -> MP3_BITRATE_V1_L3
        version != 1 && layer == 3 -> MP3_BITRATE_V2_L3
        version == 1 && layer == 2 -> MP3_BITRATE_V1_L2
        else -> MP3_BITRATE_V2_L12
    }

    private fun sampleRateTable(version: Int): IntArray = when (version) {
        1 -> intArrayOf(44100, 48000, 32000)
        2 -> intArrayOf(22050, 24000, 16000)
        else -> intArrayOf(11025, 12000, 8000)
    }

    private fun readUpTo(input: InputStream, limit: Int): ByteArray {
        val out = ByteArrayOutputStream(minOf(limit, 8192))
        val buf = ByteArray(8192)
        var left = limit
        while (left > 0) {
            val n = input.read(buf, 0, minOf(buf.size, left))
            if (n < 0) break
            out.write(buf, 0, n)
            left -= n
        }
        return out.toByteArray()
    }

    private fun be32(b: ByteArray, i: Int): Long =
        ((b[i].toLong() and 0xFF) shl 24) or ((b[i + 1].toLong() and 0xFF) shl 16) or
            ((b[i + 2].toLong() and 0xFF) shl 8) or (b[i + 3].toLong() and 0xFF)

    private fun le16(b: ByteArray, i: Int): Int =
        (b[i].toInt() and 0xFF) or ((b[i + 1].toInt() and 0xFF) shl 8)

    private fun le32(b: ByteArray, i: Int): Long =
        (b[i].toLong() and 0xFF) or ((b[i + 1].toLong() and 0xFF) shl 8) or
            ((b[i + 2].toLong() and 0xFF) shl 16) or ((b[i + 3].toLong() and 0xFF) shl 24)

    companion object {
        const val HEAD_LIMIT = 256 * 1024

        private val MP3_BITRATE_V1_L3 = intArrayOf(0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 0)
        private val MP3_BITRATE_V2_L3 = intArrayOf(0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160, 0)
        private val MP3_BITRATE_V1_L2 = intArrayOf(0, 32, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 384, 0)
        private val MP3_BITRATE_V2_L12 = intArrayOf(0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160, 0)
    }
}
