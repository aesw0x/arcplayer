package com.aeswox.arcplayer.stream

import org.junit.Assert.assertEquals
import org.junit.Test

class ReadableSpansTest {

    @Test
    fun emptyHasZeroReadableBytes() {
        assertEquals(0L, ReadableSpans.EMPTY.readableFrom(0L))
        assertEquals(0L, ReadableSpans.EMPTY.readableFrom(-1L))
    }

    @Test
    fun disjointHeadAndTailSpansStaySeparate() {
        val spans = ReadableSpans.EMPTY
            .plus(0L, 1_000L)
            .plus(9_000L, 10_000L)

        assertEquals(2, spans.spans.size)
        assertEquals(1_000L, spans.readableFrom(0L))
        assertEquals(400L, spans.readableFrom(600L))
        assertEquals(0L, spans.readableFrom(1_000L))
        assertEquals(0L, spans.readableFrom(5_000L))
        assertEquals(1_000L, spans.readableFrom(9_000L))
        assertEquals(250L, spans.readableFrom(9_750L))
        assertEquals(0L, spans.readableFrom(10_000L))
    }

    @Test
    fun overlappingAndAdjacentSpansMergeCleanly() {
        val spans = ReadableSpans.EMPTY
            .plus(0L, 1_000L)
            .plus(2_000L, 3_000L)
            .plus(1_000L, 2_000L)

        assertEquals(1, spans.spans.size)
        assertEquals(ReadableSpans.Span(0L, 3_000L), spans.spans.single())
        assertEquals(2_500L, spans.readableFrom(500L))
    }

    @Test
    fun emptyOrInvertedIntervalsAreIgnored() {
        val initial = ReadableSpans.EMPTY.plus(100L, 200L)
        assertEquals(initial, initial.plus(500L, 500L))
        assertEquals(initial, initial.plus(600L, 400L))
    }
}
