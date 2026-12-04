package com.aeswox.arcplayer.playback

import java.util.Locale

/**
 * What a track is called in the track sheets, and the answer a language tag gives.
 *
 * The LibVLC engine has its own wording — `Track 1 - [English]`, with a `Disable` row at the top of
 * every list — and a viewer who switches engines should find the same sheets saying the same
 * things. Media3 hands back a `Format` with a bare ISO code where a container wrote one and nothing
 * where it didn't, so this is where that becomes the line the sheet draws.
 *
 * Pure, like the rest of the rules in this app: it reads a tag and answers a string.
 */
object TrackLabels {

    /** libVLC's own name for the row that turns a track type off. */
    const val DISABLED = "Disable"

    /** The name of an audio track: its own title, else libVLC's numbered form. */
    fun audio(index: Int, label: String?, language: String?): String = named("Track", index, label, language)

    /** The name of a subtitle track, in the same form. */
    fun subtitle(index: Int, label: String?, language: String?): String = named("Subtitle", index, label, language)

    private fun named(kind: String, index: Int, label: String?, language: String?): String {
        label?.takeIf { it.isNotBlank() }?.let { return it }
        val languageName = languageName(language) ?: return "$kind ${index + 1}"
        return "$kind ${index + 1} - [$languageName]"
    }

    /** The English name of a language as a container writes it, or null when the tag names nothing. */
    fun languageName(tag: String?): String? {
        val code = iso639_1(tag) ?: return null
        val name = runCatching { Locale.forLanguageTag(code).getDisplayLanguage(Locale.ENGLISH) }.getOrDefault("")
        return name.takeIf { it.isNotBlank() }
    }

    /**
     * A language tag in its two-letter form, which is the only form two tags can be compared in.
     *
     * A Matroska file says `eng`, an MP4 says `en`, and the system says `en`: three spellings of one
     * language. The two-letter spelling is the one Java can always name, so every tag is brought to
     * it first — a three-letter code through the system's own table of locales, which is the same
     * table Android and a desktop JVM both carry.
     *
     * Null for no tag, for `und`, and for a code the table has never heard of.
     */
    fun iso639_1(tag: String?): String? {
        val code = tag?.trim()?.lowercase(Locale.US)?.substringBefore('-')
            ?.takeIf { it.isNotEmpty() && it != "und" } ?: return null
        if (code.length <= 2) return code
        if (code.length == 3) {
            // getISO3Language throws for a locale the table gives no three-letter code, which is
            // the same answer as "not this one".
            return Locale.getAvailableLocales().firstOrNull { locale ->
                runCatching { locale.getISO3Language().equals(code, ignoreCase = true) }.getOrDefault(false)
            }?.language?.takeIf { it.length == 2 }
        }
        return null
    }
}
