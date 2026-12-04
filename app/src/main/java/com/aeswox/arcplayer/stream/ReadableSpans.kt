package com.aeswox.arcplayer.stream

/**
 * Sorted, non-overlapping half-open byte intervals `[from, to)` known to be readable on disk.
 *
 * Telegram delivers disjoint pieces (for example the container header at offset 0 and the seek cue
 * table at the tail, plus any seek target window). Tracking every delivered span rather than only a
 * single contiguous run lets a sparse-aware reader serve cached regions immediately and wait only
 * when its read head steps into an un-downloaded gap.
 */
data class ReadableSpans(val spans: List<Span>) {

    data class Span(val from: Long, val to: Long)

    /** Returns a new [ReadableSpans] containing `[from, to)`, merging overlapping or adjacent spans. */
    fun plus(from: Long, to: Long): ReadableSpans {
        if (to <= from) return this
        val merged = ArrayList<Span>(spans.size + 1)
        var newFrom = from
        var newTo = to
        var inserted = false
        for (span in spans) {
            when {
                span.to < newFrom -> merged.add(span)
                span.from > newTo -> {
                    if (!inserted) {
                        merged.add(Span(newFrom, newTo))
                        inserted = true
                    }
                    merged.add(span)
                }
                else -> {
                    newFrom = minOf(newFrom, span.from)
                    newTo = maxOf(newTo, span.to)
                }
            }
        }
        if (!inserted) merged.add(Span(newFrom, newTo))
        return ReadableSpans(merged)
    }

    /** Bytes readable contiguously starting at [offset], or `0L` if [offset] sits in a hole. */
    fun readableFrom(offset: Long): Long {
        if (offset < 0L) return 0L
        for (span in spans) {
            if (offset < span.from) return 0L
            if (offset < span.to) return span.to - offset
        }
        return 0L
    }

    companion object {
        val EMPTY = ReadableSpans(emptyList())
    }
}
