package com.ljyh.mei.download

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class DownloadStagingCacheTest {

    private lateinit var root: File
    private lateinit var cache: DownloadStagingCache

    @Before fun setUp() {
        root = Files.createTempDirectory("staging").toFile()
        cache = DownloadStagingCache(root)
    }

    @After fun tearDown() {
        root.deleteRecursively()
    }

    private fun write(name: String, bytes: Int, modifiedAt: Long = System.currentTimeMillis()) {
        val file = File(cache.dir(), name)
        file.writeBytes(ByteArray(bytes) { 1 })
        file.setLastModified(modifiedAt)
    }

    @Test fun fileForIsStableAndSeparatedByQuality() {
        val a = cache.fileFor("12345", "LOSSLESS")
        val b = cache.fileFor("12345", "LOSSLESS")
        val c = cache.fileFor("12345", "EXHIGH")
        assertEquals(a, b)
        assertNotEquals(a, c)
        assertTrue(a.name.endsWith(DownloadStagingCache.PART_SUFFIX))
        assertTrue(a.parentFile == root)
    }

    @Test fun discardRemovesOnlyTheTargetQuality() {
        val lossless = cache.fileFor("42", "LOSSLESS").apply { writeBytes(ByteArray(128)) }
        val high = cache.fileFor("42", "EXHIGH").apply { writeBytes(ByteArray(64)) }
        cache.discard("42", "LOSSLESS")
        assertTrue(!lossless.exists())
        assertTrue(high.exists())
    }

    @Test fun sweepOrphansDeletesFilesNoTaskRefersTo() {
        val keepName = cache.fileNameFor("keep", "LOSSLESS")
        write(keepName, 100)
        write("orphan_abcdef.part", 100)
        val removed = cache.sweepOrphans(setOf(keepName))
        assertEquals(1, removed)
        assertTrue(File(cache.dir(), keepName).exists())
        assertTrue(!File(cache.dir(), "orphan_abcdef.part").exists())
    }

    @Test fun evictionDropsOldestUnprotectedFilesFirst() {
        val now = System.currentTimeMillis()
        val protectedName = cache.fileNameFor("protected", "LOSSLESS")
        val oldest = cache.fileNameFor("oldest", "LOSSLESS")
        val newer = cache.fileNameFor("newer", "LOSSLESS")
        write(protectedName, 100, now - 30_000)
        write(oldest, 100, now - 20_000)
        write(newer, 100, now - 10_000)
        val freed = cache.evictIfNeeded(setOf(protectedName), maxBytes = 250)
        assertEquals(100L, freed)
        assertTrue(File(cache.dir(), protectedName).exists())
        assertTrue(!File(cache.dir(), oldest).exists())
        assertTrue(File(cache.dir(), newer).exists())
    }

    @Test fun expiredFilesAreRemovedUnlessProtected() {
        val old = System.currentTimeMillis() - DownloadStagingCache.RETENTION_MS - 60_000
        val protectedName = cache.fileNameFor("p", "LOSSLESS")
        val staleName = cache.fileNameFor("s", "LOSSLESS")
        write(protectedName, 10, old)
        write(staleName, 10, old)
        val removed = cache.deleteExpired(setOf(protectedName))
        assertEquals(1, removed)
        assertTrue(File(cache.dir(), protectedName).exists())
        assertTrue(!File(cache.dir(), staleName).exists())
    }
}
