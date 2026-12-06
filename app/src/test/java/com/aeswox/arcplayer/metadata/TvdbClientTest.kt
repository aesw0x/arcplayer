package com.aeswox.arcplayer.metadata

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TvdbClientTest {

    @Test
    fun normalizeTvdbImageHandlesRelativeHttpsHttpAndRejectsUntrustedHosts() {
        assertEquals(
            "https://artworks.thetvdb.com/banners/episodes/79349/1285811.jpg",
            normalizeTvdbImage("/banners/episodes/79349/1285811.jpg")
        )
        assertEquals(
            "https://artworks.thetvdb.com/banners/movies/362/posters/362.jpg",
            normalizeTvdbImage("https://artworks.thetvdb.com/banners/movies/362/posters/362.jpg")
        )
        assertEquals(
            "https://artworks.thetvdb.com/banners/v4/movie/339249/posters/abc.jpg",
            normalizeTvdbImage("http://artworks.thetvdb.com/banners/v4/movie/339249/posters/abc.jpg")
        )
        assertNull(normalizeTvdbImage(null))
        assertNull(normalizeTvdbImage("   "))
        assertNull(normalizeTvdbImage("null"))
        assertNull(normalizeTvdbImage("https://evil.example.com/poster.jpg"))
    }

    @Test
    fun tvdbEnglishNamePrefersEnglishTranslationOverNativeScript() {
        val manjummel = JSONObject(
            """
            {
              "name": "മഞ്ഞുമ്മൽ ബോയ്സ്",
              "translations": { "eng": "Manjummel Boys", "mal": "മഞ്ഞുമ്മൽ ബോയ്സ്" }
            }
            """.trimIndent()
        )
        assertEquals("Manjummel Boys", tvdbEnglishName(manjummel))

        val plain = JSONObject("""{ "name": "Kung Fu Panda" }""")
        assertEquals("Kung Fu Panda", tvdbEnglishName(plain))
    }

    @Test
    fun tvdbRemoteTmdbIdExtractsFromExtendedAndSearchShapes() {
        val extended = JSONArray(
            """
            [
              {"sourceName": "IMDB", "id": "tt0441773", "type": 2},
              {"sourceName": "TheMovieDB.com", "id": "9502", "type": 10}
            ]
            """.trimIndent()
        )
        assertEquals(9502, tvdbRemoteTmdbId(extended))

        val typeOnly = JSONArray("""[{"id": "1405", "type": 12}]""")
        assertEquals(1405, tvdbRemoteTmdbId(typeOnly))
        assertNull(tvdbRemoteTmdbId(JSONArray("""[{"sourceName": "IMDB", "id": "tt0441773", "type": 2}]""")))
    }

    @Test
    fun parseTvdbMovieDetailParsesAllFieldsAndKeepsVoteScoreNull() {
        val data = JSONObject(
            """
            {
              "year": "2008",
              "runtime": 95,
              "score": 1000002,
              "genres": [{"name": "Adventure"}, {"name": "Animation"}],
              "contentRatings": [{"country": "jpn", "name": "G"}, {"country": "usa", "name": "PG"}],
              "translations": {
                "overviewTranslations": [
                  {"language": "fra", "overview": "French"},
                  {"language": "eng", "overview": "When the Valley of Peace is threatened..."}
                ]
              },
              "remoteIds": [
                {"sourceName": "IMDB", "id": "tt0441773", "type": 2},
                {"sourceName": "TheMovieDB.com", "id": "9502", "type": 10}
              ],
              "artworks": [
                {"type": 14, "language": "eng", "image": "https://artworks.thetvdb.com/banners/movies/362/posters/362.jpg", "score": 5},
                {"type": 15, "language": null, "image": "https://artworks.thetvdb.com/banners/movies/362/backgrounds/362.jpg", "score": 10}
              ],
              "characters": [
                {"peopleType": "Director", "personName": "Mark Osborne", "name": "Director", "peopleId": 101},
                {"peopleType": "Writer", "personName": "Jonathan Aibel", "name": "Writer", "peopleId": 102},
                {"peopleType": "Actor", "personName": "Jack Black", "name": "Po (voice)", "peopleId": 290491, "personImgURL": "/banners/person/290491/primary.jpg"}
              ]
            }
            """.trimIndent()
        )
        val detail = parseTvdbMovieDetail(data)
        assertEquals(false, detail.isSeries)
        assertEquals("When the Valley of Peace is threatened...", detail.overview)
        assertEquals(listOf("Adventure", "Animation"), detail.genres)
        assertEquals(2008, detail.startYear)
        assertEquals(95, detail.runtimeMinutes)
        assertEquals(listOf("Mark Osborne"), detail.directors)
        assertEquals(listOf("Jonathan Aibel"), detail.writers)
        assertEquals(1, detail.cast.size)
        assertEquals("Jack Black", detail.cast[0].name)
        assertEquals("Po (voice)", detail.cast[0].role)
        assertEquals("tvdb", detail.cast[0].source)
        assertEquals("https://artworks.thetvdb.com/banners/person/290491/primary.jpg", detail.cast[0].photoUrl)
        assertEquals("https://artworks.thetvdb.com/banners/movies/362/backgrounds/362.jpg", detail.backdropUrl)
        assertEquals("PG", detail.maturity)
        assertNull(detail.voteScore)
        assertEquals(9502, detail.tmdbId)
    }

    @Test
    fun parseTvdbSeriesDetailAndClearLogo() {
        val data = JSONObject(
            """
            {
              "firstAired": "2006-10-01",
              "lastAired": "2013-09-22",
              "averageRuntime": 53,
              "score": 1951614,
              "genres": [{"name": "Crime"}, {"name": "Drama"}],
              "remoteIds": [{"sourceName": "TheMovieDB.com", "id": "1405", "type": 12}],
              "artworks": [
                {"type": 23, "language": "ita", "image": "https://artworks.thetvdb.com/banners/v4/series/79349/clearlogo/ita.png", "score": 99},
                {"type": 23, "language": "eng", "image": "https://artworks.thetvdb.com/banners/v4/series/79349/clearlogo/vector.svg", "score": 100},
                {"type": 23, "language": "eng", "image": "https://artworks.thetvdb.com/banners/v4/series/79349/clearlogo/611b48a0840d5.png", "score": 10},
                {"type": 3, "language": null, "image": "https://artworks.thetvdb.com/banners/fanart/original/79349-16.jpg", "score": 15}
              ],
              "seasons": [
                {"number": 2, "name": "", "image": "/banners/v4/season/17604/posters/s2.jpg", "type": {"type": "official"}},
                {"number": 1, "name": "Season 1", "image": "/banners/v4/season/16279/posters/s1.jpg", "type": {"type": "official"}},
                {"number": 1, "name": "DVD S1", "image": "/banners/dvd.jpg", "type": {"type": "dvd"}}
              ]
            }
            """.trimIndent()
        )
        val detail = parseTvdbSeriesDetail(data)
        assertTrue(detail.isSeries)
        assertEquals(2006, detail.startYear)
        assertEquals(2013, detail.endYear)
        assertEquals(53, detail.runtimeMinutes)
        assertEquals(1405, detail.tmdbId)
        assertNull(detail.voteScore)
        assertEquals(2, detail.seasons.size)
        assertEquals(listOf(1, 2), detail.seasons.map { it.number })
        assertEquals("Season 2", detail.seasons[1].title)

        val logo = parseTvdbClearLogo(data.getJSONArray("artworks"), isSeries = true)
        assertEquals("https://artworks.thetvdb.com/banners/v4/series/79349/clearlogo/611b48a0840d5.png", logo)
    }

    @Test
    fun parseTvdbEpisodesFiltersStrictlyByTargetSeason() {
        val episodes = JSONArray(
            """
            [
              {"seasonNumber": 0, "number": 1, "name": "Early Cuts", "overview": "Special", "runtime": 2, "image": "/banners/s0e1.jpg"},
              {"seasonNumber": 1, "number": 2, "name": "Crocodile", "overview": "Ep 2", "runtime": 53, "image": "/banners/s1e2.jpg"},
              {"seasonNumber": 1, "number": 1, "name": "Dexter", "overview": "Pilot", "runtime": 55, "image": "/banners/s1e1.jpg"}
            ]
            """.trimIndent()
        )
        val parsed = parseTvdbEpisodes(episodes, targetSeason = 1)
        assertEquals(2, parsed.size)
        assertEquals(listOf(1, 2), parsed.map { it.number })
        assertEquals("Dexter", parsed[0].title)
        assertEquals("https://artworks.thetvdb.com/banners/s1e1.jpg", parsed[0].stillUrl)
    }

    @Test
    fun parseTvdbPersonPreservesCreditsUnderPersonCreditsRank() {
        val data = JSONObject(
            """
            {
              "id": 290491,
              "name": "Jack Black",
              "birth": "1969-08-28",
              "birthPlace": "Santa Monica, California, USA",
              "image": "/banners/person/290491/primary.jpg",
              "biographies": [{"language": "eng", "biography": "Actor and musician."}],
              "characters": [
                {
                  "name": "Po",
                  "movieId": 362,
                  "movie": {"name": "Kung Fu Panda", "image": "https://artworks.thetvdb.com/banners/movies/362/posters/362.jpg", "year": "2008"},
                  "isFeatured": true,
                  "sort": 1
                },
                {
                  "name": "Self",
                  "movieId": 999,
                  "movie": {"name": "Talk Show", "image": "https://artworks.thetvdb.com/banners/movies/999/posters/999.jpg", "year": "2020"},
                  "isFeatured": false,
                  "sort": 20
                }
              ]
            }
            """.trimIndent()
        )
        val person = parseTvdbPerson(290491, data)
        assertNotNull(person)
        assertEquals("tvdb", person!!.source)
        assertEquals("https://artworks.thetvdb.com/banners/person/290491/primary.jpg", person.photoUrl)
        assertEquals("Actor and musician.", person.biography)
        assertEquals(1, person.credits.size)
        assertEquals("Kung Fu Panda", person.credits[0].title)
    }

    @Test
    fun cacheKeysAndEffectiveTmdbIdPreserveBackwardsCompatibility() {
        assertEquals("9502/movie", titleDetailKey(9502, isSeries = false))
        assertEquals("9502/movie", titleDetailKey(9502, isSeries = false, source = "tmdb"))
        assertEquals("tvdb:362/movie", titleDetailKey(362, isSeries = false, source = "tvdb"))
        assertEquals("290491", personDetailKey(290491, source = "tmdb"))
        assertEquals("tvdb:290491", personDetailKey(290491, source = "tvdb"))

        val tmdbCard = MediaCard("Dexter", null, null, source = "tmdb", providerId = 1405, isSeries = true)
        assertEquals(1405, tmdbCard.effectiveTmdbId)

        val tvdbCard = MediaCard("Dexter", null, null, source = "tvdb", providerId = 79349, isSeries = true, tmdbId = 1405)
        assertEquals(1405, tvdbCard.effectiveTmdbId)
    }

    @Test
    fun mediaSourcesChainOrdersTvdbBehindTmdb() {
        assertEquals(
            listOf("tmdb", "tvdb", "anilist", "imdb", "wikipedia"),
            MediaSources.chain(apiKey = "tmdbKey", tvdbApiKey = "tvdbKey").map { it.name }
        )
        assertEquals(
            listOf("tmdb", "anilist", "imdb", "wikipedia"),
            MediaSources.chain(apiKey = "tmdbKey", tvdbApiKey = "").map { it.name }
        )
        assertEquals(
            listOf("tvdb", "anilist", "imdb", "wikipedia"),
            MediaSources.chain(apiKey = "", tvdbApiKey = "tvdbKey").map { it.name }
        )
    }
}
