package com.ljyh.mei.download

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Request
import okhttp3.Response
import okio.Buffer
import okio.buffer
import okio.sink
import timber.log.Timber
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/** One candidate URL the downloader may try. Header/URL expired => resolve again. */
data class DownloadHint(
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val fileType: String? = null,
)

enum class FetchFailure { HTTP_ERROR, SOURCE_EXPIRED, NETWORK, INCOMPLETE, IO_ERROR, ABORTED }

sealed interface FetchOutcome {
    /** All bytes on disk; caller still has to run [AudioIntegrityVerifier] before publishing. */
    data class Complete(
        val bytes: Long,
        val totalBytes: Long?,
        val etag: String?,
        val lastModified: String?,
    ) : FetchOutcome

    /** Network hiccup / HTTP 5xx / short read: keep the staged bytes and retry later. */
    data class Retryable(
        val failure: FetchFailure,
        val bytesOnDisk: Long,
        val httpCode: Int? = null,
    ) : FetchOutcome

    /** The URL is no longer usable (403/404/410): resolve the source chain again. */
    data class NeedsResolve(
        val failure: FetchFailure,
        val bytesOnDisk: Long,
        val httpCode: Int? = null,
    ) : FetchOutcome

    data class Fatal(val failure: FetchFailure, val httpCode: Int? = null) : FetchOutcome

    /** User paused the task; staged bytes stay on disk. */
    data class Aborted(val bytesOnDisk: Long) : FetchOutcome
}

internal data class ContentRange(val start: Long, val end: Long, val total: Long?)

/**
 * Resumable single-file fetcher working on a [DownloadStagingCache] `.part` file.
 *
 * Correctness rules:
 * - resumes only with a validator (`ETag` / `Last-Modified`) via `Range` + `If-Range`, so bytes
 *   from two different responses are never stitched together silently;
 * - a `200` reply to a ranged request truncates and restarts from zero;
 * - a `206` reply must start exactly at the current offset;
 * - success requires the written byte count to equal the total the server stated (or a total
 *   obtained by the caller); an unknown total is handed to the integrity verifier.
 */
class ResumableDownloader(private val callFactory: Call.Factory) {

    suspend fun fetch(
        staging: File,
        hint: DownloadHint,
        expectedBytes: Long? = null,
        etag: String? = null,
        lastModified: String? = null,
        shouldStop: () -> Boolean = { false },
        onHeaders: suspend (etag: String?, lastModified: String?, total: Long?) -> Unit = { _, _, _ -> },
        onBytes: suspend (downloaded: Long, total: Long?) -> Unit = { _, _ -> },
    ): FetchOutcome = withContext(Dispatchers.IO) {
        var offset = if (staging.isFile) staging.length() else 0L
        val validator = etag?.takeIf { it.isNotBlank() } ?: lastModified?.takeIf { it.isNotBlank() }
        if (offset > 0 && validator == null) {
            // No validator means we cannot prove the remote file is the same one: start over.
            runCatching { staging.delete() }
            offset = 0L
        }
        try {
            val builder = Request.Builder().url(hint.url)
            hint.headers.forEach { (name, value) -> builder.header(name, value) }
            if (offset > 0) {
                builder.header("Range", "bytes=$offset-")
                builder.header("If-Range", validator!!)
            }
            callFactory.newCall(builder.build()).execute().use { resp ->
                val code = resp.code
                when {
                    code == 206 -> {
                        val range = parseContentRange(resp.header("Content-Range"))
                        if (range == null || range.start != offset) {
                            truncate(staging)
                            return@withContext FetchOutcome.Retryable(FetchFailure.HTTP_ERROR, 0L, code)
                        }
                        val total = range.total ?: expectedBytes
                        val outEtag = resp.header("ETag") ?: etag
                        val outLastModified = resp.header("Last-Modified") ?: lastModified
                        onHeaders(outEtag, outLastModified, total)
                        stream(
                            resp, staging, append = true, offset = offset, total = total,
                            etag = outEtag,
                            lastModified = outLastModified,
                            shouldStop = shouldStop, onBytes = onBytes,
                        )
                    }
                    code == 200 -> {
                        // The server ignored Range (or this was a fresh request): rewrite from zero.
                        val total = resp.body.contentLength().takeIf { it >= 0 }
                        val outEtag = resp.header("ETag")
                        val outLastModified = resp.header("Last-Modified")
                        onHeaders(outEtag, outLastModified, total)
                        stream(
                            resp, staging, append = false, offset = 0L, total = total,
                            etag = outEtag,
                            lastModified = outLastModified,
                            shouldStop = shouldStop, onBytes = onBytes,
                        )
                    }
                    code == 416 -> {
                        if (offset > 0) {
                            FetchOutcome.Complete(offset, expectedBytes ?: offset, etag, lastModified)
                        } else {
                            FetchOutcome.Fatal(FetchFailure.HTTP_ERROR, code)
                        }
                    }
                    code == 401 || code == 403 || code == 404 || code == 410 ->
                        FetchOutcome.NeedsResolve(
                            FetchFailure.SOURCE_EXPIRED, sizeNow(staging), code,
                        )
                    code == 408 || code == 429 || code >= 500 ->
                        FetchOutcome.Retryable(FetchFailure.HTTP_ERROR, sizeNow(staging), code)
                    else -> FetchOutcome.Fatal(FetchFailure.HTTP_ERROR, code)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: IOException) {
            Timber.tag("ResumableDownloader").w("fetch interrupted: %s", error.javaClass.simpleName)
            FetchOutcome.Retryable(FetchFailure.NETWORK, sizeNow(staging))
        } catch (error: Exception) {
            Timber.tag("ResumableDownloader").w("fetch failed: %s", error.javaClass.simpleName)
            FetchOutcome.Fatal(FetchFailure.HTTP_ERROR)
        }
    }

    private suspend fun stream(
        response: Response,
        staging: File,
        append: Boolean,
        offset: Long,
        total: Long?,
        etag: String?,
        lastModified: String?,
        shouldStop: () -> Boolean,
        onBytes: suspend (downloaded: Long, total: Long?) -> Unit,
    ): FetchOutcome {
        val source = response.body.source()
        val buffer = Buffer()
        var written = if (append) offset else 0L
        var lastPercent = -1
        try {
            FileOutputStream(staging, append).use { fos ->
                fos.sink().buffer().use { sink ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        if (shouldStop()) {
                            sink.flush()
                            fos.fd.sync()
                            return FetchOutcome.Aborted(fos.channel.size())
                        }
                        val read = source.read(buffer, 64 * 1024)
                        if (read == -1L) break
                        sink.write(buffer, read)
                        written += read
                        if (total != null && total > 0) {
                            val percent = (written * 100 / total).toInt().coerceIn(0, 100)
                            if (percent != lastPercent) {
                                lastPercent = percent
                                onBytes(written, total)
                            }
                        }
                    }
                    sink.flush()
                    fos.fd.sync()
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: IOException) {
            Timber.tag("ResumableDownloader").w("stream interrupted: %s", error.javaClass.simpleName)
            return FetchOutcome.Retryable(FetchFailure.NETWORK, sizeNow(staging))
        }
        val actual = sizeNow(staging)
        return when {
            total != null && actual != total -> FetchOutcome.Retryable(FetchFailure.INCOMPLETE, actual)
            actual <= 0L -> FetchOutcome.Fatal(FetchFailure.IO_ERROR)
            else -> FetchOutcome.Complete(actual, total, etag, lastModified)
        }
    }

    private fun sizeNow(file: File): Long = if (file.isFile) file.length() else 0L

    private fun truncate(file: File) {
        runCatching {
            if (file.isFile) FileOutputStream(file, false).use { it.channel.truncate(0) }
        }
    }

    companion object {
        private val CONTENT_RANGE = Regex("bytes\\s+(\\d+)-(\\d+)/(\\d+|\\*)")

        internal fun parseContentRange(header: String?): ContentRange? {
            val match = CONTENT_RANGE.find(header ?: return null) ?: return null
            val start = match.groupValues[1].toLongOrNull() ?: return null
            val end = match.groupValues[2].toLongOrNull() ?: return null
            val totalText = match.groupValues[3]
            val total = if (totalText == "*") null else totalText.toLongOrNull()
            return ContentRange(start, end, total)
        }
    }
}
