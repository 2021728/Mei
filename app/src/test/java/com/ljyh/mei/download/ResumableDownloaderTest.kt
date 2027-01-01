package com.ljyh.mei.download

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicReference

class ResumableDownloaderTest {

    private lateinit var server: HttpServer
    private lateinit var dir: File
    private lateinit var baseUrl: String
    private val client = OkHttpClient()
    private val downloader by lazy { ResumableDownloader(client) }
    private val content = ByteArray(200_000) { (it % 251).toByte() }

    @Before fun setUp() {
        dir = Files.createTempDirectory("resume").toFile()
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.start()
        baseUrl = "http://127.0.0.1:${server.address.port}"
    }

    @After fun tearDown() {
        server.stop(0)
        dir.deleteRecursively()
    }

    private fun handle(path: String, block: (HttpExchange) -> Unit) {
        server.createContext(path) { exchange ->
            try {
                block(exchange)
            } finally {
                exchange.close()
            }
        }
    }

    private fun staging(bytes: Int? = null): File = File(dir, "target.part").apply {
        if (bytes != null) writeBytes(content.copyOf(bytes))
    }

    @Test fun fullDownloadRecordsEtagAndBytes() = runBlocking {
        handle("/full") { exchange ->
            exchange.responseHeaders.add("ETag", "\"v1\"")
            exchange.sendResponseHeaders(200, content.size.toLong())
            exchange.responseBody.use { it.write(content) }
        }
        val file = staging()
        var headersSeen: Pair<String?, Long?>? = null
        val outcome = downloader.fetch(
            staging = file,
            hint = DownloadHint("$baseUrl/full"),
            onHeaders = { etag, _, total -> headersSeen = etag to total },
        )
        assertTrue(outcome is FetchOutcome.Complete)
        outcome as FetchOutcome.Complete
        assertEquals(content.size.toLong(), outcome.bytes)
        assertEquals("\"v1\"", outcome.etag)
        assertEquals("\"v1\"" to content.size.toLong(), headersSeen)
        assertArrayEquals(content, file.readBytes())
    }

    @Test fun resumesWithRangeAndIfRangeWhenValidatorMatches() = runBlocking {
        val offset = 70_000
        val rangeHeader = AtomicReference<String?>()
        val ifRangeHeader = AtomicReference<String?>()
        handle("/resume") { exchange ->
            rangeHeader.set(exchange.requestHeaders.getFirst("Range"))
            ifRangeHeader.set(exchange.requestHeaders.getFirst("If-Range"))
            val remaining = content.size - offset
            exchange.responseHeaders.add("ETag", "\"v1\"")
            exchange.responseHeaders.add("Content-Range", "bytes $offset-${content.size - 1}/${content.size}")
            exchange.sendResponseHeaders(206, remaining.toLong())
            exchange.responseBody.use { it.write(content, offset, remaining) }
        }
        val file = staging(offset)
        val outcome = downloader.fetch(
            staging = file,
            hint = DownloadHint("$baseUrl/resume"),
            etag = "\"v1\"",
        )
        assertEquals("bytes=$offset-", rangeHeader.get())
        assertEquals("\"v1\"", ifRangeHeader.get())
        assertTrue(outcome is FetchOutcome.Complete)
        assertEquals(content.size.toLong(), (outcome as FetchOutcome.Complete).bytes)
        assertArrayEquals(content, file.readBytes())
    }

    @Test fun serverIgnoringRangeRewritesFromZero() = runBlocking {
        handle("/ignores-range") { exchange ->
            exchange.sendResponseHeaders(200, content.size.toLong())
            exchange.responseBody.use { it.write(content) }
        }
        val file = staging(70_000)
        val outcome = downloader.fetch(
            staging = file,
            hint = DownloadHint("$baseUrl/ignores-range"),
            etag = "\"v1\"",
        )
        assertTrue(outcome is FetchOutcome.Complete)
        assertEquals(content.size.toLong(), file.length())
        assertArrayEquals(content, file.readBytes())
    }

    @Test fun partialFileWithoutValidatorRestartsInsteadOfAppending() = runBlocking {
        val rangeHeader = AtomicReference<String?>()
        handle("/no-validator") { exchange ->
            rangeHeader.set(exchange.requestHeaders.getFirst("Range"))
            exchange.sendResponseHeaders(200, content.size.toLong())
            exchange.responseBody.use { it.write(content) }
        }
        val file = staging(70_000)
        val outcome = downloader.fetch(
            staging = file,
            hint = DownloadHint("$baseUrl/no-validator"),
            etag = null,
            lastModified = null,
        )
        assertNull(rangeHeader.get())
        assertTrue(outcome is FetchOutcome.Complete)
        assertArrayEquals(content, file.readBytes())
    }

    @Test fun expiredUrlReportsNeedsResolveAndKeepsStagedBytes() = runBlocking {
        handle("/gone") { exchange -> exchange.sendResponseHeaders(403, -1) }
        val file = staging(12_345)
        val outcome = downloader.fetch(
            staging = file,
            hint = DownloadHint("$baseUrl/gone"),
            etag = "\"v1\"",
        )
        assertTrue(outcome is FetchOutcome.NeedsResolve)
        assertEquals(12_345L, (outcome as FetchOutcome.NeedsResolve).bytesOnDisk)
        assertEquals(12_345L, file.length())
    }

    @Test fun alreadyCompleteFileReportsCompleteOn416() = runBlocking {
        handle("/too-far") { exchange -> exchange.sendResponseHeaders(416, -1) }
        val file = staging(content.size)
        val outcome = downloader.fetch(
            staging = file,
            hint = DownloadHint("$baseUrl/too-far"),
            etag = "\"v1\"",
            expectedBytes = content.size.toLong(),
        )
        assertTrue(outcome is FetchOutcome.Complete)
        assertEquals(content.size.toLong(), (outcome as FetchOutcome.Complete).bytes)
    }

    @Test fun serverErrorIsRetryableAndKeepsBytes() = runBlocking {
        handle("/error") { exchange -> exchange.sendResponseHeaders(503, -1) }
        val file = staging(5_000)
        val outcome = downloader.fetch(
            staging = file,
            hint = DownloadHint("$baseUrl/error"),
            etag = "\"v1\"",
        )
        assertTrue(outcome is FetchOutcome.Retryable)
        assertEquals(5_000L, file.length())
    }
}
