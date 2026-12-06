package com.aeswox.arcplayer.tvserver

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TvServerReliabilityTest {

    @Test
    fun idlePolicyAutoStopsAfterFifteenMinutesOnlyWithNoActiveStreams() {
        val startMs = 1_000_000L
        val fifteenMinutesMs = 15L * 60L * 1000L

        assertFalse(
            TvIdlePolicy.shouldAutoStop(
                nowMs = startMs + fifteenMinutesMs - 1L,
                lastActivityMs = startMs,
                activeStreams = 0,
            )
        )
        assertTrue(
            TvIdlePolicy.shouldAutoStop(
                nowMs = startMs + fifteenMinutesMs,
                lastActivityMs = startMs,
                activeStreams = 0,
            )
        )
        assertFalse(
            TvIdlePolicy.shouldAutoStop(
                nowMs = startMs + 4L * fifteenMinutesMs,
                lastActivityMs = startMs,
                activeStreams = 1,
            )
        )
    }

    @Test
    fun addressRankingExcludesCellularAndVpnInterfacesAndPrefersWifi() {
        listOf(
            "rmnet_data0",
            "ccmni0",
            "tun0",
            "wg0",
            "tailscale0",
            "ppp0",
            "lo",
            "dummy0",
            "utun4",
        ).forEach { iface ->
            assertNull("Expected $iface to be excluded", TvAddress.rankInterface(iface))
        }

        assertEquals(0, TvAddress.rankInterface("wlan0"))
        assertEquals(0, TvAddress.rankInterface("swlan0"))
        assertEquals(1, TvAddress.rankInterface("eth0"))
        assertEquals(2, TvAddress.rankInterface("rndis0"))
    }

    @Test
    fun splitMoviePlaySelectionRespectsDownloadedCopyOrSplitParts() {
        val splitSlots = (1..7).map { listOf(-it.toLong()) }
        val fullSlots = listOf(listOf(-100L, -101L))

        // Saved full copy wins when Part 1 isn't downloaded yet
        assertEquals(
            fullSlots,
            ShelfLibrary.selectMoviePlaySlots(
                splitSlots = splitSlots,
                fullSlots = fullSlots,
                defaultToSplit = true,
                savedIds = setOf(-100L),
            ),
        )

        // Saved split parts win when full copy isn't saved
        assertEquals(
            splitSlots,
            ShelfLibrary.selectMoviePlaySlots(
                splitSlots = splitSlots,
                fullSlots = fullSlots,
                defaultToSplit = false,
                savedIds = setOf(-3L),
            ),
        )

        // Fallback follows default ordering when nothing is saved
        assertEquals(
            splitSlots,
            ShelfLibrary.selectMoviePlaySlots(
                splitSlots = splitSlots,
                fullSlots = fullSlots,
                defaultToSplit = true,
                savedIds = emptySet(),
            ),
        )
        assertEquals(
            fullSlots,
            ShelfLibrary.selectMoviePlaySlots(
                splitSlots = splitSlots,
                fullSlots = fullSlots,
                defaultToSplit = false,
                savedIds = emptySet(),
            ),
        )
    }
}
