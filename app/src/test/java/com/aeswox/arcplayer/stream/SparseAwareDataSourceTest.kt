package com.aeswox.arcplayer.stream

import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class SparseAwareDataSourceTest {

    @Test
    fun readsIncrementallyAndCachesSpanUntilExhausted() {
        val temp = File.createTempFile("sparse_test", ".bin").apply { deleteOnExit() }
        val payload = ByteArray(100) { (it + 1).toByte() }
        temp.writeBytes(payload)

        val queries = mutableListOf<Long>()
        val gateCalls = AtomicInteger(0)
        val reader = SparseFileReader(temp.absolutePath, 0L, -1L) { offset ->
            queries += offset
            when (gateCalls.incrementAndGet()) {
                1 -> 40L
                2 -> 60L
                else -> 0L
            }
        }

        val out = ByteArray(100)
        // First read of 15 bytes triggers gate #1 (returns 40 readable bytes).
        assertEquals(15, reader.read(out, 0, 15))
        // Second read of 25 bytes stays inside cachedReadableUntil = 40 without re-querying.
        assertEquals(25, reader.read(out, 15, 25))
        assertEquals(listOf(0L), queries)

        // Next read at offset 40 triggers gate #2 (returns 60 bytes -> up to 100).
        assertEquals(60, reader.read(out, 40, 60))
        assertEquals(listOf(0L, 40L), queries)
        assertArrayEquals(payload, out)

        // End of file returns -1 without calling gate again.
        assertEquals(-1, reader.read(out, 0, 10))
        assertEquals(listOf(0L, 40L), queries)
        reader.close()
    }

    @Test(expected = IOException::class)
    fun throwsIOExceptionWhenTimeoutReturnsZeroBytes() {
        val temp = File.createTempFile("sparse_timeout", ".bin").apply { deleteOnExit() }
        temp.writeBytes(ByteArray(32))
        val reader = SparseFileReader(temp.absolutePath, 0L, -1L) { 0L }
        try {
            reader.read(ByteArray(16), 0, 16)
        } finally {
            reader.close()
        }
    }

    @Test(expected = InterruptedIOException::class)
    fun throwsInterruptedIOExceptionOnCancellation() {
        val temp = File.createTempFile("sparse_cancel", ".bin").apply { deleteOnExit() }
        temp.writeBytes(ByteArray(32))
        val reader = SparseFileReader(temp.absolutePath, 0L, -1L) {
            throw CancellationException("stopped")
        }
        try {
            reader.read(ByteArray(16), 0, 16)
        } finally {
            reader.close()
        }
    }
}
