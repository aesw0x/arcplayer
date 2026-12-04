package com.aeswox.arcplayer.playback

/**
 * Deciding which elementary stream the player should be told to use.
 *
 * VLC picks a track of its own every time it is handed a fresh media — its own language preference,
 * which is not the one the viewer pressed. This is the rule for when that default may stand and when
 * it has to be overruled, with no player in sight so it can be tested on its own.
 */
object TrackChoice {

    /** libVLC's "no track": the id that turns subtitles off, and never appears in a track list. */
    const val OFF = -1

    /**
     * The id to push into the player, or null to leave it alone.
     *
     * Nothing is pushed while no preference exists, because then VLC's default is the only opinion
     * there is. Nothing is pushed when the player already sits on the wanted track, which is the
     * common case and the reason a refresh of the list never disturbs playback.
     *
     * A real id is only pushed when the freshly enumerated list still carries it. The list arrives
     * empty for a beat at the start of every media, and a track can vanish if the file is re-read
     * differently; pushing an id the player does not know is how a choice silently becomes nothing.
     * [OFF] skips that check because a disabled track is never in the list to begin with.
     */
    fun resolve(preferredId: Int?, reportedId: Int, availableIds: Collection<Int>): Int? {
        val wanted = preferredId ?: return null
        if (wanted == reportedId) return null
        if (wanted == OFF || availableIds.any { it == wanted }) return wanted
        return null
    }

    /**
     * The subtitle track to start a film on when nobody has asked for one, or null for none.
     *
     * This is libVLC's "fuzzy" autodetect, which is what a viewer has been getting since the first
     * release: a film already speaking the viewer's language needs no captions; one speaking another
     * language gets the first caption in the viewer's language; and failing that — a file whose
     * captions carry no language at all — the first of those. A player that picks nothing by itself
     * unless the system's captioning is on, as Media3 does, answers the same way by asking this.
     *
     * The three answers are deliberately ordered the way a viewer would reason. A film speaking the
     * viewer's language never opens with captions over it — that is the one autodetect viewers
     * complain about. A film known to speak something else opens with the viewer's own captions
     * when it has them. Only that film — one whose audio language is *known* to be foreign — falls
     * back to a caption with no language on it, because for a film whose audio carries no tag at
     * all, an untagged caption is as likely to be the same language as anything else.
     *
     * [subtitleLanguages] and [audioLanguage] are the tags as the container wrote them and
     * [preferredLanguages] the system's own, so `eng` and `en-US` are the same language here.
     */
    fun autodetectSubtitle(
        subtitleLanguages: List<String?>,
        audioLanguage: String?,
        preferredLanguages: Collection<String>
    ): Int? {
        val preferred = preferredLanguages.mapNotNull { TrackLabels.iso639_1(it) }.toSet()
        if (preferred.isEmpty()) return null
        val audio = TrackLabels.iso639_1(audioLanguage)
        if (audio != null && audio in preferred) return null
        val inViewerLanguage = subtitleLanguages.indexOfFirst { TrackLabels.iso639_1(it) in preferred }
        if (inViewerLanguage != -1) return inViewerLanguage
        if (audio == null) return null
        return subtitleLanguages.indexOfFirst { TrackLabels.iso639_1(it) == null }.takeIf { it != -1 }
    }
}
