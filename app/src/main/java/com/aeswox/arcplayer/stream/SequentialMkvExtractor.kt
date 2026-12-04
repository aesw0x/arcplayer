package com.aeswox.arcplayer.stream

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.SeekPoint
import java.io.RandomAccessFile
import kotlin.math.abs

/**
 * Wraps [delegate] (expected to be a `MatroskaExtractor` running with `FLAG_DISABLE_SEEK_FOR_CUES`)
 * and replaces any `SeekMap.Unseekable` emission with [ClusterScanningSeekMap] so CDN/sequential
 * MKV streams support Continue Watching resume and seeking anywhere within already-downloaded bytes.
 */
@OptIn(UnstableApi::class)
class SequentialMkvExtractor(
    private val delegate: Extractor,
    private val filePath: () -> String?,
    private val readablePrefixBytes: () -> Long,
) : Extractor by delegate {

    override fun init(output: ExtractorOutput) {
        val wrapped = object : ExtractorOutput by output {
            override fun seekMap(seekMap: SeekMap) {
                val effective = if (!seekMap.isSeekable &&
                    seekMap.durationUs > 0L &&
                    seekMap.durationUs != C.TIME_UNSET
                ) {
                    ClusterScanningSeekMap(
                        filePath = filePath,
                        durationUs = seekMap.durationUs,
                        readablePrefixBytes = readablePrefixBytes,
                    )
                } else {
                    seekMap
                }
                output.seekMap(effective)
            }
        }
        delegate.init(wrapped)
    }
}

internal data class MkvHeaderScan(
    val firstClusterOffset: Long,
    val timecodeScaleNs: Long,
)

internal data class ClusterHit(
    val byteOffset: Long,
    val timeUs: Long,
)

/**
 * [SeekMap] that resolves seek timestamps for cue-less / sequential Matroska streams by probing
 * actual `Cluster` (`0x1F 43 B6 75`) timestamps strictly within `0..readablePrefixBytes` on disk.
 */
@OptIn(UnstableApi::class)
internal class ClusterScanningSeekMap(
    private val filePath: () -> String?,
    private val durationUs: Long,
    private val readablePrefixBytes: () -> Long,
) : SeekMap {

    @Volatile
    private var cachedHeader: MkvHeaderScan? = null

    override fun isSeekable(): Boolean = true

    override fun getDurationUs(): Long = durationUs

    override fun getSeekPoints(timeUs: Long): SeekMap.SeekPoints {
        val clampedTargetUs = timeUs.coerceIn(0L, durationUs.coerceAtLeast(1L))
        val path = filePath() ?: return SeekMap.SeekPoints(SeekPoint.START)
        val prefixLimit = readablePrefixBytes().coerceAtLeast(0L)
        if (prefixLimit <= 64L || durationUs <= 0L) {
            return SeekMap.SeekPoints(SeekPoint.START)
        }

        val hit = runCatching {
            RandomAccessFile(path, "r").use { raf ->
                val readableEnd = minOf(prefixLimit, raf.length())
                if (readableEnd <= 64L) return@use null

                val header = ensureHeaderScanned(raf, readableEnd)
                    ?: return@use null
                val firstCluster = header.firstClusterOffset
                if (firstCluster < 0L || readableEnd <= firstCluster + 16L) {
                    return@use null
                }

                if (clampedTargetUs <= 0L) {
                    val atStart = parseClusterAt(raf, firstCluster, readableEnd, header.timecodeScaleNs, durationUs)
                        ?: ClusterHit(firstCluster, 0L)
                    return@use atStart
                }

                val fileLength = raf.length().coerceAtLeast(readableEnd)
                resolveCluster(
                    raf = raf,
                    targetUs = clampedTargetUs,
                    durationUs = durationUs,
                    firstClusterOffset = firstCluster,
                    fileLength = fileLength,
                    readableEnd = readableEnd,
                    timecodeScaleNs = header.timecodeScaleNs,
                )
            }
        }.getOrNull()

        return if (hit != null) {
            SeekMap.SeekPoints(SeekPoint(hit.timeUs, hit.byteOffset))
        } else {
            SeekMap.SeekPoints(SeekPoint.START)
        }
    }

    private fun ensureHeaderScanned(raf: RandomAccessFile, readableEnd: Long): MkvHeaderScan? {
        cachedHeader?.let { return it }
        val scanLimit = minOf(MAX_HEADER_SCAN_BYTES, readableEnd)
        val parsed = scanMkvHeaderUntilCluster(raf, scanLimit) ?: return null
        cachedHeader = parsed
        return parsed
    }

    private fun resolveCluster(
        raf: RandomAccessFile,
        targetUs: Long,
        durationUs: Long,
        firstClusterOffset: Long,
        fileLength: Long,
        readableEnd: Long,
        timecodeScaleNs: Long,
    ): ClusterHit {
        var bestBefore: ClusterHit? = parseClusterAt(
            raf = raf,
            offset = firstClusterOffset,
            maxOffset = readableEnd,
            timecodeScaleNs = timecodeScaleNs,
            durationUs = durationUs,
        )
        var bestAfter: ClusterHit? = null

        var lowByte = firstClusterOffset
        var lowTimeUs = bestBefore?.timeUs ?: 0L
        var highByte = readableEnd
        var highTimeUs = if (readableEnd >= fileLength) durationUs else -1L

        val initialEstimate = (firstClusterOffset +
            ((fileLength - firstClusterOffset).toDouble() * targetUs / durationUs).toLong())
            .coerceIn(firstClusterOffset, (readableEnd - 32L).coerceAtLeast(firstClusterOffset))

        var probe = initialEstimate
        repeat(MAX_PROBE_ITERATIONS) { step ->
            val hit = findClusterNear(
                raf = raf,
                probeOffset = probe,
                minOffset = lowByte,
                maxOffset = minOf(highByte, readableEnd),
                scanRadius = if (step == 0) INITIAL_SCAN_RADIUS else REFINE_SCAN_RADIUS,
                timecodeScaleNs = timecodeScaleNs,
                durationUs = durationUs,
            ) ?: findClusterNear(
                raf = raf,
                probeOffset = probe,
                minOffset = firstClusterOffset,
                maxOffset = readableEnd,
                scanRadius = FALLBACK_SCAN_RADIUS,
                timecodeScaleNs = timecodeScaleNs,
                durationUs = durationUs,
            ) ?: return@repeat

            if (hit.timeUs <= targetUs) {
                if (bestBefore == null || hit.timeUs >= bestBefore.timeUs) bestBefore = hit
            } else {
                if (bestAfter == null || hit.timeUs <= bestAfter.timeUs) bestAfter = hit
            }

            if (abs(hit.timeUs - targetUs) <= TARGET_TOLERANCE_US) {
                return hit
            }

            if (hit.timeUs < targetUs) {
                if (hit.byteOffset + 16L > lowByte) {
                    lowByte = hit.byteOffset + 16L
                    lowTimeUs = hit.timeUs
                }
                if (highTimeUs < 0L && readableEnd - hit.byteOffset <= TAIL_SCAN_MARGIN_BYTES) {
                    // Already at the end of cached bytes; return the latest cached cluster cleanly.
                    return hit
                }
            } else {
                if (hit.byteOffset < highByte) {
                    highByte = hit.byteOffset
                    highTimeUs = hit.timeUs
                }
            }

            if (highByte <= lowByte + 64L) return@repeat

            probe = if (highTimeUs > lowTimeUs && highTimeUs >= targetUs) {
                val frac = ((targetUs - lowTimeUs).toDouble() / (highTimeUs - lowTimeUs)).coerceIn(0.0, 1.0)
                (lowByte + ((highByte - lowByte) * frac).toLong()).coerceIn(lowByte, highByte - 32L)
            } else {
                val span = (fileLength - firstClusterOffset).coerceAtLeast(1L)
                val est = firstClusterOffset + (span.toDouble() * targetUs / durationUs).toLong()
                est.coerceIn(lowByte, (highByte - 32L).coerceAtLeast(lowByte))
            }
        }

        val before = bestBefore
        val after = bestAfter
        return when {
            before != null && after != null -> {
                if (abs(after.timeUs - targetUs) < abs(targetUs - before.timeUs)) after else before
            }
            before != null -> before
            after != null -> after
            else -> ClusterHit(byteOffset = firstClusterOffset, timeUs = 0L)
        }
    }

    companion object {
        private const val MAX_HEADER_SCAN_BYTES = 16L * 1024L * 1024L
        private const val INITIAL_SCAN_RADIUS = 2L * 1024L * 1024L
        private const val REFINE_SCAN_RADIUS = 1L * 1024L * 1024L
        private const val FALLBACK_SCAN_RADIUS = 6L * 1024L * 1024L
        private const val TAIL_SCAN_MARGIN_BYTES = 1L * 1024L * 1024L
        private const val MAX_PROBE_ITERATIONS = 4
        private const val TARGET_TOLERANCE_US = 2_000_000L
    }
}

private const val EBML_HEADER_ID = 0x1A45DFA3L
private const val SEGMENT_ID = 0x18538067L
private const val INFO_ID = 0x1549A966L
private const val TIMECODE_SCALE_ID = 0x2AD7B1L
private const val CLUSTER_ID = 0x1F43B675L
private const val CLUSTER_TIMESTAMP_ID = 0xE7L
private const val CRC32_ID = 0xBFL
private const val CLUSTER_POSITION_ID = 0xA7L
private const val CLUSTER_PREV_SIZE_ID = 0xABL
private const val VOID_ID = 0xECL

private const val DEFAULT_TIMECODE_SCALE_NS = 1_000_000L
private const val MAX_CLUSTER_BYTES = 128L * 1024L * 1024L
private const val CHUNK_BYTES = 128 * 1024

private class EbmlElement(
    val id: Long,
    val size: Long,
    val isUnknownSize: Boolean,
    val dataStart: Int,
)

internal fun scanMkvHeaderUntilCluster(raf: RandomAccessFile, readableLimit: Long): MkvHeaderScan? {
    if (readableLimit < 16L) return null
    val headerBuf = ByteArray(32)
    fun readElementAt(offset: Long): Pair<EbmlElement, Long>? {
        val avail = (readableLimit - offset).toInt().coerceAtMost(headerBuf.size)
        if (avail < 2) return null
        raf.seek(offset)
        raf.readFully(headerBuf, 0, avail)
        val elem = readEbmlElement(headerBuf, 0, avail) ?: return null
        return elem to (offset + elem.dataStart)
    }

    var timecodeScaleNs = DEFAULT_TIMECODE_SCALE_NS
    val (ebml, ebmlDataStart) = readElementAt(0L) ?: return null
    if (ebml.id != EBML_HEADER_ID || ebml.isUnknownSize) return null

    val segmentOffset = ebmlDataStart + ebml.size
    if (segmentOffset >= readableLimit) return null
    val (segment, segmentDataStart) = readElementAt(segmentOffset) ?: return null
    if (segment.id != SEGMENT_ID) return null

    var pos = segmentDataStart
    while (pos < readableLimit) {
        val (child, childDataStart) = readElementAt(pos) ?: return null
        when (child.id) {
            INFO_ID -> {
                if (!child.isUnknownSize && child.size in 1L..262_144L && childDataStart + child.size <= readableLimit) {
                    val infoBytes = ByteArray(child.size.toInt())
                    raf.seek(childDataStart)
                    raf.readFully(infoBytes)
                    var infoPos = 0
                    while (infoPos < infoBytes.size) {
                        val infoChild = readEbmlElement(infoBytes, infoPos, infoBytes.size) ?: break
                        if (infoChild.id == TIMECODE_SCALE_ID && infoChild.size in 1L..8L) {
                            val scale = readEbmlUInt(infoBytes, infoChild.dataStart, infoChild.size.toInt())
                            if (scale > 0L) timecodeScaleNs = scale
                        }
                        val nextInfo = elementEnd(infoChild, infoBytes.size)
                        if (nextInfo <= infoPos) break
                        infoPos = nextInfo
                    }
                }
            }
            CLUSTER_ID -> return MkvHeaderScan(pos, timecodeScaleNs)
        }
        if (child.isUnknownSize || child.size < 0L) return null
        val next = childDataStart + child.size
        if (next <= pos) return null
        pos = next
    }
    return null
}

internal fun parseMkvHeaderInfo(head: ByteArray, limit: Int = head.size): MkvHeaderScan {
    var timecodeScaleNs = DEFAULT_TIMECODE_SCALE_NS
    val ebml = readEbmlElement(head, 0, limit) ?: return MkvHeaderScan(0L, timecodeScaleNs)
    if (ebml.id != EBML_HEADER_ID) return MkvHeaderScan(0L, timecodeScaleNs)

    val segmentStart = elementEnd(ebml, limit)
    val segment = readEbmlElement(head, segmentStart, limit) ?: return MkvHeaderScan(0L, timecodeScaleNs)
    if (segment.id != SEGMENT_ID) return MkvHeaderScan(0L, timecodeScaleNs)

    var pos = segment.dataStart
    while (pos < limit) {
        val child = readEbmlElement(head, pos, limit) ?: break
        when (child.id) {
            INFO_ID -> {
                val infoEnd = elementEnd(child, limit)
                var infoPos = child.dataStart
                while (infoPos < infoEnd) {
                    val infoChild = readEbmlElement(head, infoPos, infoEnd) ?: break
                    if (infoChild.id == TIMECODE_SCALE_ID && infoChild.size in 1L..8L) {
                        val scale = readEbmlUInt(head, infoChild.dataStart, infoChild.size.toInt())
                        if (scale > 0L) timecodeScaleNs = scale
                    }
                    val nextInfo = elementEnd(infoChild, infoEnd)
                    if (nextInfo <= infoPos) break
                    infoPos = nextInfo
                }
            }
            CLUSTER_ID -> return MkvHeaderScan(pos.toLong(), timecodeScaleNs)
        }
        if (child.isUnknownSize) break
        val next = elementEnd(child, limit)
        if (next <= pos) break
        pos = next
    }
    return MkvHeaderScan(pos.toLong().coerceAtLeast(segment.dataStart.toLong()), timecodeScaleNs)
}

internal fun findClusterNear(
    raf: RandomAccessFile,
    probeOffset: Long,
    minOffset: Long,
    maxOffset: Long,
    scanRadius: Long,
    timecodeScaleNs: Long,
    durationUs: Long,
): ClusterHit? {
    val start = maxOf(minOffset, probeOffset - scanRadius)
    val end = minOf(maxOffset, probeOffset + scanRadius)
    if (end - start < 16L) return null

    // Search forward from probe first, then backward if nothing landed ahead of probe.
    val forward = scanRangeForCluster(
        raf = raf,
        rangeStart = maxOf(minOffset, probeOffset - 32_768L),
        rangeEnd = end,
        preferClosestTo = probeOffset,
        maxOffset = maxOffset,
        timecodeScaleNs = timecodeScaleNs,
        durationUs = durationUs,
    )
    if (forward != null) return forward

    if (probeOffset > start) {
        return scanRangeForCluster(
            raf = raf,
            rangeStart = start,
            rangeEnd = minOf(maxOffset, probeOffset + 32_768L),
            preferClosestTo = probeOffset,
            maxOffset = maxOffset,
            timecodeScaleNs = timecodeScaleNs,
            durationUs = durationUs,
        )
    }
    return null
}

private fun scanRangeForCluster(
    raf: RandomAccessFile,
    rangeStart: Long,
    rangeEnd: Long,
    preferClosestTo: Long,
    maxOffset: Long,
    timecodeScaleNs: Long,
    durationUs: Long,
): ClusterHit? {
    if (rangeEnd - rangeStart < 16L) return null
    val buffer = ByteArray(CHUNK_BYTES)
    var best: ClusterHit? = null
    var bestDist = Long.MAX_VALUE
    var cursor = rangeStart
    while (cursor < rangeEnd - 8L) {
        val toRead = minOf(CHUNK_BYTES.toLong(), rangeEnd - cursor).toInt()
        raf.seek(cursor)
        raf.readFully(buffer, 0, toRead)
        for (i in 0..(toRead - 4)) {
            if (buffer[i] == 0x1F.toByte() &&
                buffer[i + 1] == 0x43.toByte() &&
                buffer[i + 2] == 0xB6.toByte() &&
                buffer[i + 3] == 0x75.toByte()
            ) {
                val candidateOffset = cursor + i
                val hit = parseClusterAt(raf, candidateOffset, maxOffset, timecodeScaleNs, durationUs)
                if (hit != null) {
                    val dist = abs(candidateOffset - preferClosestTo)
                    if (dist < bestDist) {
                        best = hit
                        bestDist = dist
                    }
                    if (candidateOffset >= preferClosestTo) return best
                }
            }
        }
        val advance = (toRead - 3).coerceAtLeast(1)
        cursor += advance
    }
    return best
}

internal fun parseClusterAt(
    raf: RandomAccessFile,
    offset: Long,
    maxOffset: Long,
    timecodeScaleNs: Long,
    durationUs: Long,
): ClusterHit? {
    if (offset < 0L || maxOffset - offset < 10L) return null
    val headLen = minOf(64L, maxOffset - offset).toInt()
    val buf = ByteArray(headLen)
    raf.seek(offset)
    raf.readFully(buf)

    val cluster = readEbmlElement(buf, 0, headLen) ?: return null
    if (cluster.id != CLUSTER_ID) return null
    if (!cluster.isUnknownSize && (cluster.size < 8L || cluster.size > MAX_CLUSTER_BYTES)) return null

    var childPos = cluster.dataStart
    repeat(6) {
        if (childPos >= headLen) return null
        val child = readEbmlElement(buf, childPos, headLen) ?: return null
        when (child.id) {
            CLUSTER_TIMESTAMP_ID -> {
                if (child.size !in 1L..8L) return null
                val rawTicks = readEbmlUInt(buf, child.dataStart, child.size.toInt())
                if (rawTicks < 0L) return null
                val timeUs = (rawTicks * timecodeScaleNs) / 1_000L
                if (timeUs > durationUs + 60_000_000L) return null
                return ClusterHit(byteOffset = offset, timeUs = timeUs)
            }
            CRC32_ID, CLUSTER_POSITION_ID, CLUSTER_PREV_SIZE_ID, VOID_ID -> {
                val next = elementEnd(child, headLen)
                if (next <= childPos) return null
                childPos = next
            }
            else -> return null
        }
    }
    return null
}

private fun elementEnd(element: EbmlElement, limit: Int): Int {
    if (element.isUnknownSize) return limit
    return minOf(element.dataStart.toLong() + element.size, limit.toLong()).toInt()
}

private fun readEbmlElement(bytes: ByteArray, at: Int, limit: Int): EbmlElement? {
    if (at < 0 || at >= limit || at >= bytes.size) return null
    val idLength = ebmlVintLength(bytes[at].toInt() and 0xFF)
    if (idLength == 0 || idLength > 4) return null
    val sizeAt = at + idLength
    if (sizeAt >= limit || sizeAt >= bytes.size) return null
    val sizeLength = ebmlVintLength(bytes[sizeAt].toInt() and 0xFF)
    if (sizeLength == 0 || sizeAt + sizeLength > limit || sizeAt + sizeLength > bytes.size) return null

    var id = 0L
    for (i in 0 until idLength) {
        id = (id shl 8) or (bytes[at + i].toLong() and 0xFF)
    }
    val firstDataMask = (1 shl (8 - sizeLength)) - 1
    val allOnesValue = (1L shl (7 * sizeLength)) - 1L
    var size = (bytes[sizeAt].toLong() and 0xFF) and firstDataMask.toLong()
    for (i in 1 until sizeLength) {
        size = (size shl 8) or (bytes[sizeAt + i].toLong() and 0xFF)
    }
    val isUnknown = size == allOnesValue
    return EbmlElement(id = id, size = if (isUnknown) -1L else size, isUnknownSize = isUnknown, dataStart = sizeAt + sizeLength)
}

private fun readEbmlUInt(bytes: ByteArray, at: Int, length: Int): Long {
    if (length <= 0 || length > 8 || at < 0 || at + length > bytes.size) return -1L
    var value = 0L
    for (i in 0 until length) {
        value = (value shl 8) or (bytes[at + i].toLong() and 0xFF)
    }
    return value
}

private fun ebmlVintLength(first: Int): Int = when {
    first and 0x80 != 0 -> 1
    first and 0x40 != 0 -> 2
    first and 0x20 != 0 -> 3
    first and 0x10 != 0 -> 4
    first and 0x08 != 0 -> 5
    first and 0x04 != 0 -> 6
    first and 0x02 != 0 -> 7
    first and 0x01 != 0 -> 8
    else -> 0
}
