package com.aeswox.arcplayer.metadata

import com.aeswox.arcplayer.BuildConfig
import org.junit.Assume.assumeTrue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Opt-in live integration checks against https://api4.thetvdb.com/v4 with TMDB disabled.
 *
 * Skipped automatically in offline/default Gradle test runs unless `-DrunLiveTvdb=true` is passed.
 */
class TvdbLiveFallbackTest {

    private val tvdbKey: String = BuildConfig.TVDB_API_KEY

    @Before
    fun requireOptIn() {
        assumeTrue(
            "Opt-in live TVDB test (pass -DrunLiveTvdb=true)",
            System.getProperty("runLiveTvdb") == "true" && tvdbKey.isNotBlank()
        )
    }

    @Test
    fun mediaLibraryMatchesAllFourKungFuPandaMoviesViaTvdb() {
        val files = listOf(
            "Kung.Fu.Panda.2008.1080p.NF.WEB-DL.DDP5.1.Atmos.AV1-.mkv" to "Kung Fu Panda",
            "Kung.Fu.Panda.2.2011.1080p.BluRay.Hindi.English.DD.5.mkv" to "Kung Fu Panda 2",
            "Kung Fu Panda 3 (2016) 1080p Bluray AV1 (Eng Opus 7.1 - .mkv" to "Kung Fu Panda 3",
            "Kung Fu Panda 4 2024 1080p 10bit DS4K AMZN WEBRip TAM-TEL DD.mkv" to "Kung Fu Panda 4"
        )
        for ((fileName, expectedTitle) in files) {
            val card = MediaLibrary.cardFor(fileName, apiKey = "", tvdbApiKey = tvdbKey)
            assertNotNull("Expected match for $fileName", card)
            card!!
            println("[LIVE_KFP] file=$fileName -> title=${card.title} source=${card.source} id=${card.providerId} tmdbId=${card.effectiveTmdbId} logo=${card.logoUrl} poster=${card.posterUrl}")
            assertEquals("tvdb", card.source)
            assertFalse(card.isSeries)
            assertEquals(expectedTitle, card.title)
            assertNotNull(card.providerId)
            assertTrue(card.posterUrl?.startsWith("https://artworks.thetvdb.com/") == true)
            assertNotNull("Expected remote TMDB id for $expectedTitle", card.effectiveTmdbId)
        }
    }

    @Test
    fun mediaLibraryMatchesSeriesAndRegionalEnglishTitleViaTvdb() {
        val dexter = MediaLibrary.cardFor("Dexter.S01E01.1080p.BluRay.mkv", apiKey = "", tvdbApiKey = tvdbKey)
        assertNotNull(dexter)
        dexter!!
        println("[LIVE_SERIES] title=${dexter.title} source=${dexter.source} id=${dexter.providerId} tmdbId=${dexter.effectiveTmdbId} logo=${dexter.logoUrl} poster=${dexter.posterUrl}")
        assertEquals("tvdb", dexter.source)
        assertTrue(dexter.isSeries)
        assertEquals("Dexter", dexter.title)
        assertNotNull(dexter.logoUrl)
        assertEquals(1405, dexter.effectiveTmdbId)
        assertNotNull(dexter.posterUrl)

        val manjummel = MediaLibrary.cardFor("Manjummel.Boys.2024.1080p.mkv", apiKey = "", tvdbApiKey = tvdbKey)
        assertNotNull(manjummel)
        manjummel!!
        println("[LIVE_REGIONAL] title=${manjummel.title} source=${manjummel.source} id=${manjummel.providerId} tmdbId=${manjummel.effectiveTmdbId} poster=${manjummel.posterUrl}")
        assertEquals("tvdb", manjummel.source)
        assertEquals("Manjummel Boys", manjummel.title)
        assertNotNull(manjummel.posterUrl)
    }

    @Test
    fun catalogueApiTitleDetailsAndExistingTmdbCardFallback() {
        val movieDetail = CatalogueApi.titleDetail("", tvdbKey, 362, isSeries = false, source = "tvdb")
        assertNotNull(movieDetail)
        movieDetail!!
        println("[LIVE_DETAIL_MOVIE] year=${movieDetail.startYear} runtime=${movieDetail.runtimeMinutes} genres=${movieDetail.genres} castCount=${movieDetail.cast.size} maturity=${movieDetail.maturity} tmdbId=${movieDetail.tmdbId} backdrop=${movieDetail.backdropUrl}")
        assertTrue(movieDetail.overview.isNotBlank())
        assertTrue(movieDetail.genres.isNotEmpty())
        assertTrue(movieDetail.runtimeMinutes > 0)
        assertTrue(movieDetail.cast.isNotEmpty())
        assertTrue(movieDetail.cast.all { it.source == "tvdb" })
        assertNotNull(movieDetail.backdropUrl)
        assertNull(movieDetail.voteScore)
        assertEquals(9502, movieDetail.tmdbId)

        val seriesDetail = CatalogueApi.titleDetail("", tvdbKey, 79349, isSeries = true, source = "tvdb")
        assertNotNull(seriesDetail)
        seriesDetail!!
        println("[LIVE_DETAIL_SERIES] years=${seriesDetail.startYear}-${seriesDetail.endYear} seasons=${seriesDetail.seasons.map { it.number }} tmdbId=${seriesDetail.tmdbId} backdrop=${seriesDetail.backdropUrl}")
        assertTrue(seriesDetail.isSeries)
        assertTrue((1..8).all { s -> seriesDetail.seasons.any { it.number == s } })
        assertEquals(1405, seriesDetail.tmdbId)
        assertNotNull(seriesDetail.backdropUrl)
        assertNull(seriesDetail.voteScore)

        val existingCardFallback = CatalogueApi.titleDetail(
            tmdbKey = "",
            tvdbKey = tvdbKey,
            providerId = 9502,
            isSeries = false,
            source = "tmdb",
            fallbackTitle = "Kung Fu Panda",
            fallbackYear = 2008
        )
        assertNotNull(existingCardFallback)
        existingCardFallback!!
        println("[LIVE_DETAIL_TMDB_FALLBACK] genres=${existingCardFallback.genres} cast=${existingCardFallback.cast.size} backdrop=${existingCardFallback.backdropUrl}")
        assertTrue(existingCardFallback.overview.isNotBlank())
        assertTrue(existingCardFallback.cast.isNotEmpty())
        assertNotNull(existingCardFallback.backdropUrl)
    }

    @Test
    fun catalogueApiEpisodesAndByNameFallbackFilterToTargetSeason() {
        val directEps = CatalogueApi.episodes("", tvdbKey, 79349, season = 1, source = "tvdb")
        assertNotNull(directEps)
        directEps!!
        println("[LIVE_EPISODES_DIRECT] count=${directEps.size} first=${directEps.firstOrNull()?.title} still=${directEps.firstOrNull()?.stillUrl}")
        assertEquals(12, directEps.size)
        assertTrue(directEps.all { it.season == 1 })
        assertEquals((1..12).toList(), directEps.map { it.number })
        assertTrue(directEps.all { it.title.isNotBlank() })
        assertTrue(directEps.all { it.stillUrl?.startsWith("https://artworks.thetvdb.com/") == true })

        val fallbackEps = CatalogueApi.episodes(
            tmdbKey = "",
            tvdbKey = tvdbKey,
            showId = 1405,
            season = 1,
            source = "tmdb",
            fallbackTitle = "Dexter",
            fallbackYear = 2006
        )
        assertNotNull(fallbackEps)
        fallbackEps!!
        println("[LIVE_EPISODES_FALLBACK] count=${fallbackEps.size}")
        assertEquals(12, fallbackEps.size)
        assertEquals((1..12).toList(), fallbackEps.map { it.number })
    }

    @Test
    fun catalogueApiFixMatchSearchAndPersonFallback() {
        val results = CatalogueApi.search("", tvdbKey, "Kung Fu Panda")
        println("[LIVE_SEARCH] count=${results.size} titles=${results.take(4).map { "${it.title}(${it.year})[${it.source}]" }}")
        assertTrue(results.isNotEmpty())
        assertTrue(results.all { it.source == "tvdb" })
        assertTrue(results.any { it.title == "Kung Fu Panda" && !it.posterUrl.isNullOrBlank() })

        val person = CatalogueApi.person("", tvdbKey, personId = null, name = "Jack Black", source = "tmdb")
        assertNotNull(person)
        person!!
        println("[LIVE_PERSON] name=${person.name} source=${person.source} credits=${person.credits.size} top3=${person.credits.take(3).map { it.title }} photo=${person.photoUrl}")
        assertEquals("tvdb", person.source)
        assertNotNull(person.photoUrl)
        assertTrue(person.credits.isNotEmpty())
    }

    @Test
    fun imdbBridgeFallsBackToTvdbAndArtworkDownloadsSuccessfully() {
        val bridged = TvdbSource(tvdbKey).byImdbId("tt0441773", MediaGuess.Movie("Kung Fu Panda", 2008))
        assertNotNull(bridged)
        bridged!!
        println("[LIVE_IMDB_BRIDGE] title=${bridged.title} source=${bridged.source} id=${bridged.providerId} logo=${bridged.logoUrl} poster=${bridged.posterUrl}")
        assertEquals("tvdb", bridged.source)
        assertEquals(362, bridged.providerId)
        assertNotNull(bridged.posterUrl)

        val posterBytes = HttpJson.getBytes(bridged.posterUrl!!)
        assertNotNull(posterBytes)
        println("[LIVE_ART_POSTER] bytes=${posterBytes!!.size}")
        assertTrue(posterBytes.size >= 2048)

        val eps = CatalogueApi.episodes("", tvdbKey, 79349, season = 1, source = "tvdb")!!
        val stillUrl = eps.first().stillUrl!!
        val stillBytes = HttpJson.getBytes(stillUrl)
        assertNotNull(stillBytes)
        println("[LIVE_ART_STILL] bytes=${stillBytes!!.size} url=$stillUrl")
        assertTrue(stillBytes.size >= 2048)
    }
}
