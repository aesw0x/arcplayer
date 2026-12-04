package com.aeswox.arcplayer.stream

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.io.IOException
import java.io.InterruptedIOException
import java.io.RandomAccessFile
import kotlinx.coroutines.CancellationException

/**
 * Sequential reader over a sparse file on disk that blocks on [awaitReadableBytes] before
 * stepping past the end of delivered spans, preventing reads of `0x00` filler bytes.
 */
internal class SparseFileReader(
    path: String,
    startPosition: Long,
    requestedLength: Long,
    private val awaitReadableBytes: (offset: Long) -> Long
) {
    private var file: RandomAccessFile? = RandomAccessFile(path, "r")
    private var position: Long = startPosition
    private var bytesRemaining: Long
    private var cachedReadableUntil: Long = 0L

    @Volatile
    private var closed: Boolean = false

    val initialRemaining: Long get() = bytesRemaining

    init {
        val raf = file!!
        try {
            raf.seek(startPosition)
            val totalLength = raf.length()
            bytesRemaining = if (requestedLength >= 0L) {
                requestedLength
            } else {
                (totalLength - startPosition).coerceAtLeast(0L)
            }
        } catch (t: Throwable) {
            runCatching { raf.close() }
            file = null
            throw t
        }
    }

    fun read(buffer: ByteArray, offset: Int, readLength: Int): Int {
        if (readLength == 0) return 0
        if (bytesRemaining == 0L) return -1
        if (closed) throw InterruptedIOException("SparseFileReader closed")
        val raf = file ?: throw IOException("SparseFileReader closed")

        if (position >= cachedReadableUntil) {
            val readable = try {
                awaitReadableBytes(position)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw InterruptedIOException("Interrupted while waiting for sparse bytes").initCause(e)
            } catch (e: CancellationException) {
                throw InterruptedIOException("Cancelled while waiting for sparse bytes").initCause(e)
            }
            if (closed) throw InterruptedIOException("SparseFileReader closed")
            if (readable <= 0L) {
                throw IOException("Timed out waiting for sparse bytes at $position")
            }
            cachedReadableUntil = position + readable
        }

        val toRead = minOf(
            readLength.toLong(),
            bytesRemaining,
            cachedReadableUntil - position
        ).toInt().coerceAtLeast(1)
        val n = raf.read(buffer, offset, toRead)
        if (n < 0) return -1
        position += n
        bytesRemaining -= n
        return n
    }

    fun close() {
        closed = true
        try {
            file?.close()
        } finally {
            file = null
        }
    }
}

/**
 * Media3 [DataSource] that blocks on sparse byte gaps instead of reading `0x00` filler bytes from
 * a pre-stretched Telegram cache file.
 *
 * Non-sparse sources (local files, HTTP/HTTPS streams, external subtitle URIs) pass straight through
 * to [delegate] with zero overhead.
 */
@OptIn(UnstableApi::class)
class SparseAwareDataSource(
    private val delegate: DataSource,
    private val isSparseFile: (Uri) -> Boolean,
    private val awaitReadableBytes: (uri: Uri, offset: Long) -> Long
) : DataSource {

    private val transferListeners = ArrayList<TransferListener>(2)
    private var reader: SparseFileReader? = null
    private var activeDataSpec: DataSpec? = null
    private var openedUri: Uri? = null
    private var opened: Boolean = false
    private var usingDelegate: Boolean = false

    override fun addTransferListener(transferListener: TransferListener) {
        if (!transferListeners.contains(transferListener)) {
            transferListeners.add(transferListener)
        }
        delegate.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        usingDelegate = false
        val uri = dataSpec.uri
        val path = uri.path
        if (!isSparseFile(uri) || uri.scheme != "file" || path.isNullOrBlank()) {
            usingDelegate = true
            return delegate.open(dataSpec)
        }
        transferListeners.forEach { it.onTransferInitializing(this, dataSpec, false) }
        val requested = if (dataSpec.length != C.LENGTH_UNSET.toLong()) dataSpec.length else -1L
        val created = SparseFileReader(path, dataSpec.position, requested) { offset ->
            awaitReadableBytes(uri, offset)
        }
        reader = created
        activeDataSpec = dataSpec
        openedUri = uri
        opened = true
        transferListeners.forEach { it.onTransferStart(this, dataSpec, false) }
        return created.initialRemaining
    }

    override fun read(buffer: ByteArray, offset: Int, readLength: Int): Int {
        if (usingDelegate) return delegate.read(buffer, offset, readLength)
        val active = reader ?: throw IOException("SparseAwareDataSource not opened")
        val n = active.read(buffer, offset, readLength)
        if (n < 0) return C.RESULT_END_OF_INPUT
        if (n > 0) {
            activeDataSpec?.let { spec ->
                transferListeners.forEach { it.onBytesTransferred(this, spec, false, n) }
            }
        }
        return n
    }

    override fun getUri(): Uri? = if (usingDelegate) delegate.uri else openedUri

    override fun getResponseHeaders(): Map<String, List<String>> =
        if (usingDelegate) delegate.responseHeaders else emptyMap()

    override fun close() {
        if (usingDelegate) {
            usingDelegate = false
            delegate.close()
            return
        }
        val spec = activeDataSpec
        activeDataSpec = null
        openedUri = null
        try {
            reader?.close()
        } finally {
            reader = null
            if (opened) {
                opened = false
                if (spec != null) {
                    transferListeners.forEach { it.onTransferEnd(this, spec, false) }
                }
            }
        }
    }
}
