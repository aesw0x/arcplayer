package com.aeswox.arcplayer.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TrackLabelsTest {

    @Test
    fun aNamedTrackKeepsItsOwnName() {
        // A Matroska track with a title — "Commentary", "English SDH" — is named by its maker.
        assertEquals("Commentary", TrackLabels.audio(index = 2, label = "Commentary", language = "eng"))
        assertEquals("Signs only", TrackLabels.subtitle(index = 0, label = "Signs only", language = "en"))
    }

    @Test
    fun anUnnamedTrackIsNumberedTheWayLibVlcNumbersIt() {
        // The sheet a LibVLC viewer has always read; Media3 has to say the same thing or the
        // engine switch shows up as a renamed row.
        assertEquals("Track 1 - [English]", TrackLabels.audio(index = 0, label = null, language = "eng"))
        assertEquals("Subtitle 2 - [Hindi]", TrackLabels.subtitle(index = 1, label = null, language = "hin"))
    }

    @Test
    fun aTrackWithNoLanguageIsOnlyNumbered() {
        assertEquals("Track 3", TrackLabels.audio(index = 2, label = null, language = null))
        assertEquals("Subtitle 1", TrackLabels.subtitle(index = 0, label = "", language = ""))
    }

    @Test
    fun aBlankLabelCountsAsNoLabel() {
        assertEquals("Track 1", TrackLabels.audio(index = 0, label = "   ", language = null))
    }

    @Test
    fun everySpellingOfALanguageGivesTheSameName() {
        // A Matroska file says eng, an MP4 says en, and both have to read as English.
        for (tag in listOf("en", "eng", "EN", " en ")) {
            assertEquals("English", TrackLabels.languageName(tag))
        }
    }

    @Test
    fun aLanguageTheTableHasNeverHeardOfNamesNothing() {
        // Not a tag, the explicit "undetermined" tag, and a code with no two-letter spelling.
        assertNull(TrackLabels.languageName(null))
        assertNull(TrackLabels.languageName("und"))
        assertNull(TrackLabels.languageName("zzz"))
        assertNull(TrackLabels.languageName("external"))
    }

    @Test
    fun twoTagsAreTheSameLanguageHoweverTheyAreSpelled() {
        assertEquals("en", TrackLabels.iso639_1("eng"))
        assertEquals("en", TrackLabels.iso639_1("en-US"))
        assertEquals("hi", TrackLabels.iso639_1("hin"))
        assertEquals("en", TrackLabels.iso639_1("EN"))
    }

    @Test
    fun aTagThatIsNotALanguageIsNotOne() {
        assertNull(TrackLabels.iso639_1(null))
        assertNull(TrackLabels.iso639_1(""))
        assertNull(TrackLabels.iso639_1("und"))
        assertNull(TrackLabels.iso639_1("zzz"))
    }
}
