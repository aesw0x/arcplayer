package com.aeswox.arcplayer.stream

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import com.aeswox.arcplayer.cloud.MkvSeekIndex
import java.io.ByteArrayOutputStream
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(UnstableApi::class)
class SequentialMkvExtractorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `cluster seek map locates clusters inside cached prefix`() {
        val built = buildSyntheticMkv(
            timecodeScaleNs = 1_000_000L,
            clusterTimesMs = listOf(0L, 60_000L, 120_000L, 180_000L, 240_000L),
            clusterPayloadBytes = 64 * 1024,
        )
        val file = writeTempMkv(built.bytes + ByteArray(64 * 1024))
        val durationUs = 300_000_000L
        val readableBytes = built.bytes.size.toLong()

        val seekMap = ClusterScanningSeekMap(
            filePath = { file.absolutePath },
            durationUs = durationUs,
            readablePrefixBytes = { readableBytes },
        )

        assertTrue(seekMap.isSeekable)
        assertEquals(durationUs, seekMap.durationUs)

        val seek120 = seekMap.getSeekPoints(120_000_000L).first
        assertEquals(120_000_000L, seek120.timeUs)
        assertEquals(built.clusterOffsets[2], seek120.position)

        val seek180 = seekMap.getSeekPoints(180_000_000L).first
        assertEquals(180_000_000L, seek180.timeUs)
        assertEquals(built.clusterOffsets[3], seek180.position)
    }

    @Test
    fun `cluster seek map never reads past readable prefix into sparse tail`() {
        val built = buildSyntheticMkv(
            timecodeScaleNs = 500_000L,
            clusterTimesMs = listOf(0L, 60_000L, 120_000L, 180_000L, 240_000L),
            clusterPayloadBytes = 64 * 1024,
        )
        // Truncate readable prefix right after the 120s cluster ends; 180s and 240s are treated as uncached.
        val cachedEnd = built.clusterOffsets[3]
        val file = writeTempMkv(built.bytes)
        val durationUs = 300_000_000L

        val seekMap = ClusterScanningSeekMap(
            filePath = { file.absolutePath },
            durationUs = durationUs,
            readablePrefixBytes = { cachedEnd },
        )

        // Seeking to 240s must clamp strictly within [firstClusterOffset, cachedEnd].
        val clampedSeek = seekMap.getSeekPoints(240_000_000L).first
        assertTrue(
            "Expected position ${clampedSeek.position} < cachedEnd $cachedEnd",
            clampedSeek.position < cachedEnd,
        )
        assertTrue(
            "Expected timestamp ${clampedSeek.timeUs} <= 120s",
            clampedSeek.timeUs <= 120_000_000L,
        )
        assertEquals(built.clusterOffsets[2], clampedSeek.position)
    }

    @Test
    fun `cluster seek map skips large attachments past 256 KB to locate first cluster`() {
        val built = buildSyntheticMkv(
            timecodeScaleNs = 1_000_000L,
            clusterTimesMs = listOf(0L, 60_000L, 120_000L),
            clusterPayloadBytes = 64 * 1024,
            attachmentBytes = 512 * 1024,
        )
        val file = writeTempMkv(built.bytes)
        val durationUs = 180_000_000L

        val seekMap = ClusterScanningSeekMap(
            filePath = { file.absolutePath },
            durationUs = durationUs,
            readablePrefixBytes = { built.bytes.size.toLong() },
        )

        val seek0 = seekMap.getSeekPoints(0L).first
        assertEquals(0L, seek0.timeUs)
        assertEquals(built.clusterOffsets[0], seek0.position)

        val seek60 = seekMap.getSeekPoints(60_000_000L).first
        assertEquals(60_000_000L, seek60.timeUs)
        assertEquals(built.clusterOffsets[1], seek60.position)
    }

    private fun writeTempMkv(bytes: ByteArray): File =
        tempFolder.newFile("sample.mkv").apply { writeBytes(bytes) }

    private data class SyntheticMkv(
        val bytes: ByteArray,
        val clusterOffsets: List<Long>,
    )

    private fun buildSyntheticMkv(
        timecodeScaleNs: Long,
        clusterTimesMs: List<Long>,
        clusterPayloadBytes: Int,
        attachmentBytes: Int = 0,
    ): SyntheticMkv {
        val out = ByteArrayOutputStream()
        // Minimal EBML header (ID 0x1A45DFA3)
        val ebml = MkvSeekIndex.ElementBuilder().apply {
            container(0x1A45DFA3L) {
                uint(0x4286L, 1L)
                uint(0x42F7L, 1L)
            }
        }.toByteArray()
        out.write(ebml)

        // Segment header (ID 0x18538067 + unknown size 0x01FFFFFFFFFFFFFF)
        out.write(byteArrayOf(0x18, 0x53, 0x80.toByte(), 0x67))
        out.write(
            byteArrayOf(
                0x01,
                0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(),
                0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(),
            )
        )

        // Info element with TimecodeScale (0x2AD7B1)
        val info = MkvSeekIndex.ElementBuilder().apply {
            container(0x1549A966L) {
                uint(0x2AD7B1L, timecodeScaleNs)
            }
        }.toByteArray()
        out.write(info)

        if (attachmentBytes > 0) {
            val attachments = MkvSeekIndex.ElementBuilder().apply {
                raw(0x1941A469L, ByteArray(attachmentBytes) { 0x5A })
            }.toByteArray()
            out.write(attachments)
        }

        val clusterOffsets = mutableListOf<Long>()
        val scaleMsDivisor = (timecodeScaleNs / 1_000_000.0).coerceAtLeast(0.001)
        val dummyBlock = ByteArray(clusterPayloadBytes) { 0x2A }
        clusterTimesMs.forEach { timeMs ->
            clusterOffsets += out.size().toLong()
            val rawTicks = (timeMs / scaleMsDivisor).toLong()
            val cluster = MkvSeekIndex.ElementBuilder().apply {
                container(0x1F43B675L) {
                    uint(0xE7L, rawTicks, length = 4)
                    raw(0xA3L, dummyBlock)
                }
            }.toByteArray()
            out.write(cluster)
        }

        return SyntheticMkv(out.toByteArray(), clusterOffsets)
    }
}
