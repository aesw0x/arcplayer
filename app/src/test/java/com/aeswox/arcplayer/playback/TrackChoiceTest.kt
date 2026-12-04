package com.aeswox.arcplayer.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TrackChoiceTest {

    private val hindiThenEnglish = listOf(41, 42)

    @Test
    fun noChoiceLetsThePlayersOwnDefaultStand() {
        // The first open of a film nobody has touched: VLC's default language is the only opinion there is.
        assertNull(TrackChoice.resolve(null, reportedId = 41, availableIds = hindiThenEnglish))
    }

    @Test
    fun aChoiceAlreadyInPlaceIsLeftAlone() {
        // The steady state, hit on every Playing and Vout event. Pushing the track again here would
        // make a plain refresh of the list stutter the audio.
        assertNull(TrackChoice.resolve(42, reportedId = 42, availableIds = hindiThenEnglish))
    }

    @Test
    fun aTrackThePlayerChangedIsPutBack() {
        // The bug this exists for: English was picked, the film stalled, the re-open built a fresh
        // media and VLC answered with Hindi.
        assertEquals(42, TrackChoice.resolve(42, reportedId = 41, availableIds = hindiThenEnglish))
    }

    @Test
    fun aTrackThatIsNoLongerThereIsNotPushed() {
        // A re-read that dropped the second audio track. An id the player has never heard of is a
        // request it silently refuses, and the choice is gone for good.
        assertNull(TrackChoice.resolve(42, reportedId = 41, availableIds = listOf(41)))
    }

    @Test
    fun anUnparsedTrackListWaitsForTheNextRefresh() {
        // The list arrives empty for a beat after every media swap, so there is nothing to select yet
        // and the next event gets another turn.
        assertNull(TrackChoice.resolve(42, reportedId = -1, availableIds = emptyList()))
    }

    @Test
    fun disablingIsHonouredEvenThoughItIsNotATrack() {
        // "Disable Subtitles" is a real choice the viewer made, and OFF never appears in any list.
        assertEquals(TrackChoice.OFF, TrackChoice.resolve(TrackChoice.OFF, reportedId = 57, availableIds = listOf(57, 58)))
    }

    @Test
    fun anAutoSelectedSubtitleIsTurnedOffAgainAfterAStall() {
        // VLC defaults a subtitle track back on over the viewer's disable, on exactly the re-open that
        // resets the audio language.
        assertEquals(TrackChoice.OFF, TrackChoice.resolve(TrackChoice.OFF, reportedId = 57, availableIds = listOf(57)))
    }

    // ---- autodetectSubtitle: the film nobody has touched yet ----

    private val englishPhone = listOf("en-US")
    private val englishAndHindi = listOf<String?>(null, "eng", "hin")
    private val hindiThenNone = listOf<String?>("hin", null)

    @Test
    fun aFilmSpeakingTheViewersLanguageOpensWithNoCaptions() {
        // English audio on an English phone, with an English track sitting right there. This is the
        // autodetect viewers complain about, and it is the first rule for that reason.
        assertNull(TrackChoice.autodetectSubtitle(englishAndHindi, audioLanguage = "en", preferredLanguages = englishPhone))
        assertNull(TrackChoice.autodetectSubtitle(englishAndHindi, audioLanguage = "eng", preferredLanguages = englishPhone))
    }

    @Test
    fun aForeignFilmOpensWithTheViewersOwnCaptions() {
        // Hindi audio, an English phone, an English caption: the ordinary case the rule exists for.
        assertEquals(1, TrackChoice.autodetectSubtitle(englishAndHindi, audioLanguage = "hin", preferredLanguages = englishPhone))
    }

    @Test
    fun aForeignFilmWithNoMatchFallsBackToAnUntaggedCaption() {
        // The fuzzy half: the audio is known to be foreign, and a caption with no language is the
        // only one left that could be the viewer's.
        assertEquals(1, TrackChoice.autodetectSubtitle(hindiThenNone, audioLanguage = "hin", preferredLanguages = englishPhone))
    }

    @Test
    fun anUntaggedFilmNeverOpensWithAnUntaggedCaption() {
        // Audio with no language at all and a caption with none either: as likely the same language
        // as anything else, so nothing is put over the picture.
        assertNull(TrackChoice.autodetectSubtitle(listOf<String?>(null), audioLanguage = null, preferredLanguages = englishPhone))
    }

    @Test
    fun aForeignFilmWithNoCaptionsInReachStaysBare() {
        assertNull(TrackChoice.autodetectSubtitle(listOf("fra", "spa"), audioLanguage = "hin", preferredLanguages = englishPhone))
    }

    @Test
    fun aSystemThatNamesNoLanguageAutodetectsNothing() {
        assertNull(TrackChoice.autodetectSubtitle(englishAndHindi, audioLanguage = "hin", preferredLanguages = emptyList()))
    }

    @Test
    fun theViewersCaptionsWinOverAnUntaggedOne() {
        // Both are candidates for a foreign film; the one that says it is in the viewer's language goes first.
        val noneThenEnglish = listOf<String?>(null, "eng")
        assertEquals(1, TrackChoice.autodetectSubtitle(noneThenEnglish, audioLanguage = "hin", preferredLanguages = englishPhone))
    }
}
