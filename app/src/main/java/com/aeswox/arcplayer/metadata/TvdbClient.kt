package com.aeswox.arcplayer.metadata

import org.json.JSONArray
import org.json.JSONObject

private const val TVDB_BASE = "https://api4.thetvdb.com/v4"
private const val TVDB_TOKEN_TTL_MS = 25L * 24L * 60L * 60L * 1000L

/**
 * Bearer JWT cache for TheTVDB v4.
 *
 * TVDB authenticates with a short-lived token minted from [BuildConfig.TVDB_API_KEY] rather than a
 * query parameter. The token is kept in memory per key, refreshed after 25 days, and refreshed
 * immediately once if the server answers 401.
 */
internal object TvdbAuth {

    private var cachedKey: String = ""
    private var cachedToken: String = ""
    private var fetchedAtMs: Long = 0L

    fun get(apiKey: String, url: String): JSONObject? {
        val response = getResponse(apiKey, url) ?: return null
        return if (response.code in 200..299) response.body else null
    }

    fun getResponse(apiKey: String, url: String): JsonResponse? {
        if (apiKey.isBlank()) return null
        val token = tokenFor(apiKey) ?: return null
        val first = HttpJson.getResponse(url, mapOf("Authorization" to "Bearer $token")) ?: return null
        if (first.code != 401) return first
        invalidate(apiKey, token)
        val fresh = tokenFor(apiKey) ?: return null
        return HttpJson.getResponse(url, mapOf("Authorization" to "Bearer $fresh"))
    }

    @Synchronized
    private fun tokenFor(apiKey: String): String? {
        val now = System.currentTimeMillis()
        if (cachedKey == apiKey && cachedToken.isNotBlank() && now - fetchedAtMs < TVDB_TOKEN_TTL_MS) {
            return cachedToken
        }
        val body = JSONObject().put("apikey", apiKey).toString()
        val response = HttpJson.post("$TVDB_BASE/login", body) ?: return null
        val token = response.optJSONObject("data")?.optString("token")?.nullIfBlank() ?: return null
        cachedKey = apiKey
        cachedToken = token
        fetchedAtMs = System.currentTimeMillis()
        return token
    }

    @Synchronized
    private fun invalidate(apiKey: String, staleToken: String) {
        if (cachedKey == apiKey && cachedToken == staleToken) {
            cachedToken = ""
            fetchedAtMs = 0L
        }
    }
}

internal fun normalizeTvdbImage(raw: String?): String? {
    val trimmed = raw.nullIfBlank()?.trim() ?: return null
    return when {
        trimmed.startsWith("/") -> "https://artworks.thetvdb.com$trimmed"
        trimmed.startsWith("http://artworks.thetvdb.com/", ignoreCase = true) ->
            "https://" + trimmed.removePrefix("http://")
        trimmed.startsWith("https://artworks.thetvdb.com/", ignoreCase = true) ||
            trimmed.startsWith("https://thetvdb.com/", ignoreCase = true) ||
            trimmed.startsWith("https://www.thetvdb.com/", ignoreCase = true) -> trimmed
        else -> null
    }
}

internal fun tvdbEnglishName(row: JSONObject): String? =
    row.optJSONObject("translations")?.optString("eng")?.nullIfBlank()
        ?: row.optString("name").nullIfBlank()

internal fun tvdbRemoteTmdbId(remoteIds: JSONArray?): Int? {
    for (row in remoteIds.objects()) {
        val sourceName = row.optString("sourceName")
        val type = row.optInt("type")
        if (sourceName.equals("TheMovieDB.com", ignoreCase = true) || type == 10 || type == 12) {
            row.optString("id").trim().toIntOrNull()?.takeIf { it > 0 }?.let { return it }
        }
    }
    return null
}

internal fun tvdbSearchId(row: JSONObject): Int? =
    row.optString("tvdb_id").trim().toIntOrNull()?.takeIf { it > 0 }
        ?: row.optString("id").substringAfterLast('-').trim().toIntOrNull()?.takeIf { it > 0 }
        ?: row.optInt("id").takeIf { it > 0 }

internal fun tvdbSearchYear(row: JSONObject): Int? =
    row.optString("year").trim().take(4).toIntOrNull()?.let(::positiveYear)
        ?: yearOf(row.optString("first_air_time").nullIfBlank())

private fun tvdbEnglishOverview(row: JSONObject): String {
    val fromList = row.optJSONObject("translations")
        ?.optJSONArray("overviewTranslations")
        ?.objects()
        ?.firstOrNull { it.optString("language") == "eng" }
        ?.optString("overview")
        ?.nullIfBlank()
    if (fromList != null) return fromList
    val fromMap = row.optJSONObject("overviews")?.optString("eng")?.nullIfBlank()
    return fromMap ?: row.optString("overview").orEmpty()
}

private fun tvdbBackdrop(artworks: JSONArray?, isSeries: Boolean): String? {
    val targetType = if (isSeries) 3 else 15
    var bestUrl: String? = null
    var bestPriority = -1
    var bestScore = Double.NEGATIVE_INFINITY
    for (row in artworks.objects()) {
        if (row.optInt("type") != targetType) continue
        val url = normalizeTvdbImage(row.optString("image")) ?: continue
        val lang = row.optString("language").nullIfBlank()
        val priority = when {
            lang == null -> 2
            lang == "eng" -> 1
            else -> 0
        }
        val score = row.optDouble("score", 0.0)
        if (priority > bestPriority || (priority == bestPriority && score > bestScore)) {
            bestPriority = priority
            bestScore = score
            bestUrl = url
        }
    }
    return bestUrl
}

internal fun parseTvdbClearLogo(artworks: JSONArray?, isSeries: Boolean): String? {
    val targetType = if (isSeries) 23 else 25
    var bestUrl: String? = null
    var bestPriority = -1
    var bestScore = Double.NEGATIVE_INFINITY
    for (row in artworks.objects()) {
        if (row.optInt("type") != targetType) continue
        val url = normalizeTvdbImage(row.optString("image")) ?: continue
        if (url.substringBefore('?').endsWith(".svg", ignoreCase = true)) continue
        val lang = row.optString("language").nullIfBlank()
        if (lang != null && lang != "eng") continue
        val priority = if (lang == "eng") 2 else 1
        val score = row.optDouble("score", 0.0)
        if (priority > bestPriority || (priority == bestPriority && score > bestScore)) {
            bestPriority = priority
            bestScore = score
            bestUrl = url
        }
    }
    return bestUrl
}

private fun tvdbMaturity(ratings: JSONArray?): String? {
    val rows = ratings.objects()
    val usa = rows.firstOrNull {
        it.optString("country").equals("usa", ignoreCase = true) && it.optString("name").isNotBlank()
    }
    return usa?.optString("name")?.nullIfBlank()
        ?: rows.firstNotNullOfOrNull { it.optString("name").nullIfBlank() }
}

private fun tvdbCharactersByRole(characters: JSONArray?, roleType: String): List<String> =
    characters.objects()
        .filter { it.optString("peopleType").equals(roleType, ignoreCase = true) }
        .mapNotNull { it.optString("personName").nullIfBlank() }
        .distinct()
        .take(3)

private fun tvdbCast(characters: JSONArray?): List<CastMember> =
    characters.objects()
        .filter { it.optString("peopleType").equals("Actor", ignoreCase = true) }
        .mapNotNull { row ->
            val personName = row.optString("personName").nullIfBlank() ?: return@mapNotNull null
            CastMember(
                name = personName,
                role = row.optString("name").orEmpty(),
                photoUrl = normalizeTvdbImage(
                    row.optString("personImgURL").nullIfBlank() ?: row.optString("image")
                ),
                personId = row.optInt("peopleId").takeIf { it > 0 },
                source = "tvdb"
            )
        }
        .take(20)

private fun tvdbGenres(genres: JSONArray?): List<String> =
    genres.objects().mapNotNull { it.optString("name").nullIfBlank() }

internal fun parseTvdbMovieDetail(data: JSONObject): TitleDetail {
    val characters = data.optJSONArray("characters")
    return TitleDetail(
        isSeries = false,
        overview = tvdbEnglishOverview(data),
        genres = tvdbGenres(data.optJSONArray("genres")),
        startYear = yearOf(data.optString("year").nullIfBlank())
            ?: yearOf(data.optString("first_release_date").nullIfBlank()),
        endYear = null,
        runtimeMinutes = data.optInt("runtime"),
        directors = tvdbCharactersByRole(characters, "Director"),
        writers = tvdbCharactersByRole(characters, "Writer"),
        cast = tvdbCast(characters),
        seasons = emptyList(),
        backdropUrl = tvdbBackdrop(data.optJSONArray("artworks"), isSeries = false),
        maturity = tvdbMaturity(data.optJSONArray("contentRatings")),
        // TVDB `score` is a site popularity counter, not a 0-10 user rating.
        voteScore = null,
        seasonsFetched = true,
        tmdbId = tvdbRemoteTmdbId(data.optJSONArray("remoteIds"))
    )
}

internal fun parseTvdbSeriesDetail(data: JSONObject): TitleDetail {
    val characters = data.optJSONArray("characters")
    val seasons = data.optJSONArray("seasons").objects()
        .filter { row ->
            val orderType = row.optJSONObject("type")?.optString("type").nullIfBlank()
            orderType == null || orderType.equals("official", ignoreCase = true)
        }
        .mapNotNull { row ->
            val number = row.optInt("number", -1)
            if (number < 0) return@mapNotNull null
            val rawName = row.optString("name").nullIfBlank()
            SeasonCard(
                number = number,
                title = rawName ?: if (number == 0) "Specials" else "Season $number",
                posterUrl = normalizeTvdbImage(row.optString("image")),
                episodeCount = 0
            )
        }
        .distinctBy { it.number }
        .sortedBy { it.number }

    return TitleDetail(
        isSeries = true,
        overview = tvdbEnglishOverview(data),
        genres = tvdbGenres(data.optJSONArray("genres")),
        startYear = yearOf(data.optString("firstAired").nullIfBlank())
            ?: yearOf(data.optString("year").nullIfBlank()),
        endYear = yearOf(data.optString("lastAired").nullIfBlank()),
        runtimeMinutes = data.optInt("averageRuntime"),
        directors = tvdbCharactersByRole(characters, "Director"),
        writers = tvdbCharactersByRole(characters, "Writer"),
        cast = tvdbCast(characters),
        seasons = seasons,
        backdropUrl = tvdbBackdrop(data.optJSONArray("artworks"), isSeries = true),
        maturity = tvdbMaturity(data.optJSONArray("contentRatings")),
        // TVDB `score` is a site popularity counter, not a 0-10 user rating.
        voteScore = null,
        seasonsFetched = false,
        tmdbId = tvdbRemoteTmdbId(data.optJSONArray("remoteIds"))
    )
}

internal fun parseTvdbEpisodes(episodesArray: JSONArray?, targetSeason: Int): List<EpisodeDetail> =
    episodesArray.objects()
        .mapNotNull { row ->
            val seasonNum = row.optInt("seasonNumber", -1)
            if (seasonNum != targetSeason) return@mapNotNull null
            val epNum = row.optInt("number", -1)
            if (epNum < 0) return@mapNotNull null
            EpisodeDetail(
                season = targetSeason,
                number = epNum,
                title = row.optString("name").orEmpty(),
                overview = row.optString("overview").orEmpty(),
                stillUrl = normalizeTvdbImage(row.optString("image")),
                runtimeMinutes = row.optInt("runtime")
            )
        }
        .distinctBy { it.number }
        .sortedBy { it.number }

internal fun parseTvdbPerson(personId: Int, data: JSONObject): PersonDetail? {
    val resolvedId = data.optInt("id").takeIf { it > 0 } ?: personId
    if (resolvedId <= 0) return null
    val name = tvdbEnglishName(data) ?: data.optString("name").nullIfBlank() ?: return null
    val bios = data.optJSONArray("biographies").objects()
    val biography = bios.firstOrNull { it.optString("language") == "eng" }
        ?.optString("biography")?.nullIfBlank()
        ?: bios.firstOrNull()?.optString("biography").orEmpty()

    val credits = data.optJSONArray("characters").objects().mapNotNull { row ->
        val movieId = row.optInt("movieId")
        val seriesId = row.optInt("seriesId")
        val isSeries = seriesId > 0 && movieId <= 0
        val creditId = if (isSeries) seriesId else movieId
        if (creditId <= 0) return@mapNotNull null
        val target = row.optJSONObject(if (isSeries) "series" else "movie") ?: return@mapNotNull null
        val creditTitle = target.optString("name").nullIfBlank() ?: return@mapNotNull null
        val year = target.optString("year").nullIfBlank()?.take(4)?.toIntOrNull()?.let(::positiveYear)
        val posterUrl = normalizeTvdbImage(target.optString("image"))
        val featuredVotes = if (row.optBoolean("isFeatured")) 500 else 50
        val sortRank = row.optInt("sort", 50).coerceIn(0, 99)
        PersonCredit(
            id = creditId,
            isSeries = isSeries,
            title = creditTitle,
            year = year,
            posterUrl = posterUrl,
            character = row.optString("name").orEmpty(),
            popularity = (100 - sortRank).coerceAtLeast(1).toDouble(),
            voteCount = featuredVotes
        )
    }

    return PersonDetail(
        id = resolvedId,
        name = name,
        biography = biography,
        birthday = data.optString("birth").nullIfBlank(),
        deathday = data.optString("death").nullIfBlank(),
        placeOfBirth = data.optString("birthPlace").nullIfBlank(),
        photoUrl = normalizeTvdbImage(data.optString("image")),
        credits = PersonCredits.rank(credits).take(120),
        source = "tvdb"
    )
}

/**
 * TheTVDB v4 automatic fallback catalogue behind TMDB.
 */
internal class TvdbSource(private val apiKey: String) : MediaSource {

    override val name = "tvdb"

    override fun lookup(guess: MediaGuess): MediaOutcome = when (guess) {
        is MediaGuess.Movie -> search(guess.title, guess.year, isSeries = false, subtitle = null)
        is MediaGuess.Episode -> search(guess.series, guess.year, isSeries = true, subtitle = episodeLabel(guess))
        is MediaGuess.Unnamed -> MediaOutcome.NoMatch
    }

    private fun search(
        query: String,
        year: Int?,
        isSeries: Boolean,
        subtitle: String?
    ): MediaOutcome {
        val type = if (isSeries) "series" else "movie"
        val firstParams = buildList {
            add("query" to query)
            add("type" to type)
            add("limit" to "10")
            if (year != null) add("year" to year.toString())
        }
        var response = TvdbAuth.getResponse(apiKey, HttpJson.url("$TVDB_BASE/search", *firstParams.toTypedArray()))
        var rows = response?.takeIf { it.code in 200..299 }?.body?.optJSONArray("data").objects()
        if (rows.isEmpty() && year != null) {
            response = TvdbAuth.getResponse(
                apiKey,
                HttpJson.url("$TVDB_BASE/search", "query" to query, "type" to type, "limit" to "10")
            )
            rows = response?.takeIf { it.code in 200..299 }?.body?.optJSONArray("data").objects()
        }
        if (rows.isEmpty()) {
            val code = response?.code ?: -1
            return if (code in 200..299 || code == 404) MediaOutcome.NoMatch else MediaOutcome.Unreachable
        }

        val candidates = rows.map { row ->
            val bonus = if (isSeries && isAnimeLike(row)) 1 else 0
            TitleScore.Candidate(
                title = tvdbEnglishName(row).orEmpty(),
                year = tvdbSearchYear(row),
                bonus = bonus
            )
        }
        val chosen = TitleScore.bestIndex(candidates, query, year)
        if (chosen < 0) return MediaOutcome.NoMatch
        val row = rows[chosen]
        val tvdbId = tvdbSearchId(row) ?: return MediaOutcome.NoMatch
        val title = tvdbEnglishName(row) ?: query
        val resolvedYear = tvdbSearchYear(row)
        return MediaOutcome.Found(
            MediaMatch(
                title = title,
                subtitle = subtitle ?: resolvedYear?.toString(),
                posterUrl = normalizeTvdbImage(row.optString("image_url")),
                source = name,
                logoUrl = TvdbDetails.logo(apiKey, tvdbId, isSeries),
                providerId = tvdbId,
                isSeries = isSeries,
                tmdbId = tvdbRemoteTmdbId(row.optJSONArray("remote_ids"))
            )
        )
    }

    internal fun byImdbId(imdbId: String, guess: MediaGuess): MediaMatch? {
        if (!imdbId.startsWith("tt") || apiKey.isBlank()) return null
        val isSeries = guess is MediaGuess.Episode
        val response = TvdbAuth.get(apiKey, "$TVDB_BASE/search/remoteid/$imdbId") ?: return null
        val key = if (isSeries) "series" else "movie"
        val entries = buildList {
            response.optJSONArray("data")?.objects()?.let(::addAll)
            response.optJSONObject("data")?.let(::add)
        }
        val item = entries.firstNotNullOfOrNull { it.optJSONObject(key) } ?: return null
        val id = item.optInt("id").takeIf { it > 0 } ?: return null
        val title = tvdbEnglishName(item) ?: return null
        val resolvedYear = item.optString("year").nullIfBlank()?.take(4)?.toIntOrNull()?.let(::positiveYear)
            ?: yearOf(item.optString("firstAired").nullIfBlank())
        return MediaMatch(
            title = title,
            subtitle = episodeLabel(guess) ?: resolvedYear?.toString(),
            posterUrl = normalizeTvdbImage(item.optString("image")),
            source = name,
            logoUrl = TvdbDetails.logo(apiKey, id, isSeries),
            providerId = id,
            isSeries = isSeries
        )
    }

    private fun isAnimeLike(row: JSONObject): Boolean {
        if (row.optString("primary_language").equals("jpn", ignoreCase = true)) return true
        val genres = row.optJSONArray("genres") ?: return false
        for (i in 0 until genres.length()) {
            val label = genres.optJSONObject(i)?.optString("name") ?: genres.optString(i)
            if (label.equals("Animation", ignoreCase = true) || label.equals("Anime", ignoreCase = true)) {
                return true
            }
        }
        return false
    }
}

object TvdbDetails {

    fun title(apiKey: String, providerId: Int, isSeries: Boolean): TitleDetail? {
        if (apiKey.isBlank() || providerId <= 0) return null
        val kind = if (isSeries) "series" else "movies"
        val response = TvdbAuth.get(apiKey, "$TVDB_BASE/$kind/$providerId/extended?meta=translations")
            ?: return null
        val data = response.optJSONObject("data") ?: return null
        return if (isSeries) parseTvdbSeriesDetail(data) else parseTvdbMovieDetail(data)
    }

    fun titleByName(apiKey: String, title: String, year: Int?, isSeries: Boolean): TitleDetail? {
        val id = resolveIdByName(apiKey, title, year, isSeries) ?: return null
        return title(apiKey, id, isSeries)
    }

    fun logo(apiKey: String, providerId: Int, isSeries: Boolean): String? {
        if (apiKey.isBlank() || providerId <= 0) return null
        val kind = if (isSeries) "series" else "movies"
        val response = TvdbAuth.get(apiKey, "$TVDB_BASE/$kind/$providerId/extended") ?: return null
        val artworks = response.optJSONObject("data")?.optJSONArray("artworks") ?: return null
        return parseTvdbClearLogo(artworks, isSeries)
    }

    fun episodesOrNull(apiKey: String, showId: Int, season: Int): List<EpisodeDetail>? {
        if (apiKey.isBlank() || showId <= 0 || season < 0) return null
        val eng = fetchSeasonEpisodes(apiKey, showId, season, language = "eng")
        if (!eng.isNullOrEmpty()) return eng
        val fallback = fetchSeasonEpisodes(apiKey, showId, season, language = null)
        return fallback ?: eng
    }

    fun episodesByName(
        apiKey: String,
        seriesName: String,
        year: Int?,
        season: Int
    ): List<EpisodeDetail>? {
        val id = resolveIdByName(apiKey, seriesName, year, isSeries = true) ?: return null
        return episodesOrNull(apiKey, id, season)
    }

    private fun fetchSeasonEpisodes(
        apiKey: String,
        showId: Int,
        season: Int,
        language: String?
    ): List<EpisodeDetail>? {
        val langSegment = if (language.isNullOrBlank()) "" else "/$language"
        val collected = ArrayList<EpisodeDetail>()
        var page = 0
        var sawSuccess = false
        while (page < 5) {
            val url = HttpJson.url(
                "$TVDB_BASE/series/$showId/episodes/official$langSegment",
                "season" to season.toString(),
                "page" to page.toString()
            )
            val response = TvdbAuth.get(apiKey, url) ?: break
            sawSuccess = true
            val data = response.optJSONObject("data") ?: break
            collected += parseTvdbEpisodes(data.optJSONArray("episodes"), season)
            val nextLink = response.optJSONObject("links")?.optString("next")?.nullIfBlank()
            if (collected.isNotEmpty() || nextLink == null) break
            page++
        }
        return if (sawSuccess) collected.distinctBy { it.number }.sortedBy { it.number } else null
    }

    internal fun resolveIdByName(apiKey: String, title: String, year: Int?, isSeries: Boolean): Int? {
        val trimmed = title.trim()
        if (apiKey.isBlank() || trimmed.isBlank()) return null
        val type = if (isSeries) "series" else "movie"
        val url = HttpJson.url("$TVDB_BASE/search", "query" to trimmed, "type" to type, "limit" to "8")
        val rows = TvdbAuth.get(apiKey, url)?.optJSONArray("data").objects()
        if (rows.isEmpty()) return null
        val candidates = rows.map { TitleScore.Candidate(tvdbEnglishName(it).orEmpty(), tvdbSearchYear(it)) }
        val chosen = TitleScore.bestIndex(candidates, trimmed, year)
        if (chosen < 0) return null
        return tvdbSearchId(rows[chosen])
    }
}

object TvdbSearch {

    fun search(apiKey: String, query: String): List<TmdbSearchResult> {
        val trimmed = query.trim()
        if (apiKey.isBlank() || trimmed.isBlank()) return emptyList()
        val response = TvdbAuth.get(
            apiKey,
            HttpJson.url("$TVDB_BASE/search", "query" to trimmed, "limit" to "20")
        ) ?: return emptyList()
        return response.optJSONArray("data").objects().mapNotNull { row ->
            val type = row.optString("type")
            if (type != "movie" && type != "series") return@mapNotNull null
            val id = tvdbSearchId(row) ?: return@mapNotNull null
            val title = tvdbEnglishName(row) ?: return@mapNotNull null
            TmdbSearchResult(
                id = id,
                title = title,
                year = tvdbSearchYear(row),
                isSeries = type == "series",
                posterUrl = normalizeTvdbImage(row.optString("image_url")),
                overview = tvdbEnglishOverview(row).nullIfBlank(),
                isAnimation = row.optString("primary_language").equals("jpn", ignoreCase = true),
                source = "tvdb",
                tmdbId = tvdbRemoteTmdbId(row.optJSONArray("remote_ids"))
            )
        }
    }
}

object TvdbPeople {

    fun person(apiKey: String, personId: Int): PersonDetail? {
        if (apiKey.isBlank() || personId <= 0) return null
        val data = TvdbAuth.get(apiKey, "$TVDB_BASE/people/$personId/extended")
            ?.optJSONObject("data") ?: return null
        return parseTvdbPerson(personId, data)
    }

    fun idByName(apiKey: String, name: String): Int? {
        val trimmed = name.trim()
        if (apiKey.isBlank() || trimmed.isBlank()) return null
        val rows = TvdbAuth.get(
            apiKey,
            HttpJson.url("$TVDB_BASE/search", "query" to trimmed, "type" to "person", "limit" to "5")
        )?.optJSONArray("data").objects()
        return rows.firstOrNull { it.optString("name").equals(trimmed, ignoreCase = true) }
            ?.let(::tvdbSearchId)
            ?: rows.firstOrNull()?.let(::tvdbSearchId)
    }
}

/**
 * Single entry point for title details, episodes, logos, search, and cast pages.
 *
 * Routes directly to TheTVDB when the card came from TVDB, and otherwise tries TMDB first before
 * falling back cleanly to TheTVDB when TMDB is unavailable or unconfigured.
 */
object CatalogueApi {

    fun titleDetail(
        tmdbKey: String,
        tvdbKey: String,
        providerId: Int,
        isSeries: Boolean,
        source: String = "tmdb",
        fallbackTitle: String? = null,
        fallbackYear: Int? = null
    ): TitleDetail? {
        if (source == "tvdb") return TvdbDetails.title(tvdbKey, providerId, isSeries)
        TmdbDetails.title(tmdbKey, providerId, isSeries)?.let { return it }
        return fallbackTitle?.let { TvdbDetails.titleByName(tvdbKey, it, fallbackYear, isSeries) }
    }

    fun episodes(
        tmdbKey: String,
        tvdbKey: String,
        showId: Int,
        season: Int,
        source: String = "tmdb",
        fallbackTitle: String? = null,
        fallbackYear: Int? = null
    ): List<EpisodeDetail>? {
        if (source == "tvdb") return TvdbDetails.episodesOrNull(tvdbKey, showId, season)
        val tmdbResult = TmdbDetails.episodesOrNull(tmdbKey, showId, season)
        if (!tmdbResult.isNullOrEmpty()) return tmdbResult
        val tvdbFallback = fallbackTitle?.let { TvdbDetails.episodesByName(tvdbKey, it, fallbackYear, season) }
        return tvdbFallback ?: tmdbResult
    }

    fun logo(
        tmdbKey: String,
        tvdbKey: String,
        providerId: Int,
        isSeries: Boolean,
        source: String = "tmdb"
    ): String? = if (source == "tvdb") {
        TvdbDetails.logo(tvdbKey, providerId, isSeries)
    } else {
        TmdbDetails.logo(tmdbKey, providerId, isSeries)
    }

    fun search(tmdbKey: String, tvdbKey: String, query: String): List<TmdbSearchResult> {
        val tmdbResults = TmdbSearch.search(tmdbKey, query)
        if (tmdbResults.isNotEmpty()) return tmdbResults
        return TvdbSearch.search(tvdbKey, query)
    }

    fun person(
        tmdbKey: String,
        tvdbKey: String,
        personId: Int?,
        name: String,
        source: String = "tmdb"
    ): PersonDetail? {
        if (source == "tvdb") {
            val id = personId ?: TvdbPeople.idByName(tvdbKey, name)
            return id?.let { TvdbPeople.person(tvdbKey, it) }
        }
        val tmdbId = personId ?: TmdbPeople.idByName(tmdbKey, name)
        tmdbId?.let { TmdbPeople.person(tmdbKey, it) }?.let { return it }
        val tvdbId = TvdbPeople.idByName(tvdbKey, name) ?: return null
        return TvdbPeople.person(tvdbKey, tvdbId)
    }
}
