package com.ljyh.mei.download

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import com.ljyh.mei.playback.source.AudioFormatTier
import com.ljyh.mei.playback.source.QualityTier
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs

/** What the platform decoder could read from a container. */
data class PlatformProbeResult(
    val available: Boolean,
    val durationMs: Long? = null,
    val startDecodable: Boolean = false,
    val tailDecodable: Boolean = false,
    val mime: String? = null,
    val sampleRate: Int? = null,
    val bitrate: Int? = null,
)

interface AudioPlatformProbe {
    fun probe(file: File): PlatformProbeResult
    fun probeUri(context: Context, uri: Uri): PlatformProbeResult = PlatformProbeResult(false)
}

/** MediaExtractor is an independent decoder from the header parser in [DownloadedAudioVerifier]. */
class AndroidAudioProbe : AudioPlatformProbe {
    override fun probe(file: File): PlatformProbeResult = runCatching {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            probeExtractor(extractor)
        } finally {
            runCatching { extractor.release() }
        }
    }.getOrElse { PlatformProbeResult(available = false) }

    override fun probeUri(context: Context, uri: Uri): PlatformProbeResult = runCatching {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, uri, null)
            probeExtractor(extractor)
        } finally {
            runCatching { extractor.release() }
        }
    }.getOrElse { PlatformProbeResult(available = false) }

    private fun probeExtractor(extractor: MediaExtractor): PlatformProbeResult {
        var audioTrack = -1
        var format: MediaFormat? = null
        for (index in 0 until extractor.trackCount) {
            val candidate = extractor.getTrackFormat(index)
            val mime = runCatching { candidate.getString(MediaFormat.KEY_MIME) }.getOrNull().orEmpty()
            if (mime.startsWith("audio/")) {
                audioTrack = index
                format = candidate
                break
            }
        }
        if (audioTrack < 0 || format == null) return PlatformProbeResult(available = false)
        val durationUs = runCatching {
            if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else -1L
        }.getOrDefault(-1L)
        extractor.selectTrack(audioTrack)
        val buffer = java.nio.ByteBuffer.allocate(256 * 1024)
        extractor.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
        val startOk = readOne(extractor, buffer)
        val tailOk = if (durationUs > 2_000_000L) {
            extractor.seekTo(durationUs - 2_000_000L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            readOne(extractor, buffer)
        } else {
            startOk
        }
        return PlatformProbeResult(
            available = true,
            durationMs = durationUs.takeIf { it > 0 }?.div(1000L),
            startDecodable = startOk,
            tailDecodable = tailOk,
            mime = runCatching { format.getString(MediaFormat.KEY_MIME) }.getOrNull(),
            sampleRate = runCatching {
                if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) format.getInteger(MediaFormat.KEY_SAMPLE_RATE) else null
            }.getOrNull(),
            bitrate = runCatching {
                if (format.containsKey(MediaFormat.KEY_BIT_RATE)) format.getInteger(MediaFormat.KEY_BIT_RATE) else null
            }.getOrNull(),
        )
    }

    private fun readOne(extractor: MediaExtractor, buffer: java.nio.ByteBuffer): Boolean {
        return runCatching {
            buffer.clear()
            val size = extractor.readSampleData(buffer, 0)
            size > 0 && extractor.sampleTime >= 0
        }.getOrDefault(false)
    }
}

enum class IntegrityVerdict { OK, TRUNCATED, SIZE_MISMATCH, DURATION_MISMATCH, UNDECODABLE }

data class IntegrityReport(
    val ok: Boolean,
    val verdict: IntegrityVerdict,
    val facts: DownloadedAudioVerifier.Facts?,
    val tier: QualityTier?,
    val durationMs: Long?,
    val bytes: Long,
    val detail: String = "",
)

/**
 * Decides whether a staged file is a complete, decodable audio file of the expected duration
 * before anything is tagged or published. Three independent signals:
 * 1. byte count equals what HTTP stated (`expectedBytes`);
 * 2. the container header parses and yields a quality tier and a duration;
 * 3. the platform decoder can read the start and the last two seconds of the file, and its
 *    duration matches the expected song duration within [DownloadQualityJudge.toleranceMs].
 */
@Singleton
class AudioIntegrityVerifier @Inject constructor(
    private val headerVerifier: DownloadedAudioVerifier,
) {
    internal var platformProbe: AudioPlatformProbe? = AndroidAudioProbe()

    fun verify(
        file: File,
        expectedBytes: Long? = null,
        expectedDurationMs: Long? = null,
    ): IntegrityReport {
        val bytes = file.length()
        if (bytes <= 0L) return failure(IntegrityVerdict.UNDECODABLE, bytes, "文件为空或不可读")
        if (expectedBytes != null && expectedBytes > 0 && bytes != expectedBytes) {
            return failure(
                IntegrityVerdict.SIZE_MISMATCH, bytes,
                "文件大小 $bytes 与期望 $expectedBytes 不一致",
            )
        }
        val header = headerVerifier.verify(file)
        val probe = platformProbe?.probe(file)?.takeIf { it.available }
        var facts = header.facts
        var tier = header.tier
        // A huge embedded cover can push the MP3 frame past the header read window; fall back
        // to the platform decoder's format description before giving up on the container.
        if ((facts == null || tier == null) && probe != null) {
            val mime = probe.mime
            val probeTier = AudioFormatTier.of(mime, probe.sampleRate, probe.bitrate, null)
            if (probeTier != null) {
                tier = probeTier
                facts = DownloadedAudioVerifier.Facts(
                    container = mime?.substringAfter('/') ?: "unknown",
                    mime = mime,
                    sampleRate = probe.sampleRate,
                    bitDepth = null,
                    bitrateKbps = probe.bitrate?.let { it / 1000 },
                    durationMs = probe.durationMs,
                )
            }
        }
        if (facts == null || tier == null) {
            return failure(IntegrityVerdict.UNDECODABLE, bytes, "无法识别音频格式")
        }
        if (probe != null) {
            if (!probe.startDecodable) {
                return failure(IntegrityVerdict.UNDECODABLE, bytes, "文件开头无法解码", facts, tier)
            }
            if (!probe.tailDecodable) {
                return failure(IntegrityVerdict.TRUNCATED, bytes, "文件尾部无法解码，可能不完整", facts, tier)
            }
        }
        val durationMs = probe?.durationMs?.takeIf { it > 0 } ?: facts.durationMs
        if (expectedDurationMs != null && expectedDurationMs > 0) {
            if (durationMs == null || durationMs <= 0) {
                return failure(IntegrityVerdict.UNDECODABLE, bytes, "无法读取音频时长", facts, tier)
            }
            val tolerance = DownloadQualityJudge.toleranceMs(expectedDurationMs)
            if (abs(expectedDurationMs - durationMs) > tolerance) {
                return failure(
                    IntegrityVerdict.DURATION_MISMATCH, bytes,
                    "实测时长 ${durationMs / 1000}s，期望 ${expectedDurationMs / 1000}s（容差 ${tolerance / 1000}s）",
                    facts, tier,
                )
            }
        }
        return IntegrityReport(
            ok = true, verdict = IntegrityVerdict.OK, facts = facts, tier = tier,
            durationMs = durationMs, bytes = bytes,
        )
    }

    /** Platform decoder check for a stored file / MediaStore URI (used by the local ledger). */
    fun probeUri(context: Context, uri: Uri): PlatformProbeResult =
        platformProbe?.probeUri(context, uri) ?: PlatformProbeResult(available = false)

    private fun failure(
        verdict: IntegrityVerdict,
        bytes: Long,
        detail: String,
        facts: DownloadedAudioVerifier.Facts? = null,
        tier: QualityTier? = null,
    ) = IntegrityReport(false, verdict, facts, tier, null, bytes, detail)
}
