// Copyright bluecxt
// SPDX-License-Identifier: Apache-2.0
package fr.bluecxt.core.tmdb

import android.util.Log
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.awaitSuccess
import fr.bluecxt.core.TMDB_LOG
import fr.bluecxt.core.source.Source
import fr.bluecxt.core.tmdb.dto.TmdbAlternativeTitlesResponse
import fr.bluecxt.core.tmdb.dto.TmdbDetailResponse
import fr.bluecxt.core.tmdb.dto.TmdbEpisodeDto
import fr.bluecxt.core.tmdb.dto.TmdbEpisodeGroupResponse
import fr.bluecxt.core.tmdb.dto.TmdbSearchResponse
import fr.bluecxt.core.tmdb.dto.TmdbSearchResult
import fr.bluecxt.core.tmdb.dto.TmdbSeasonImagesResponse
import fr.bluecxt.core.tmdb.dto.TmdbSeasonResponse
import fr.bluecxt.core.tmdb.utils.calculateSimilarityScore
import fr.bluecxt.core.tmdb.utils.sanitizeTitle
import keiyoushi.core.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import java.net.URLEncoder

/** Nombre maximal d'entrées conservées dans le cache TMDB. */
private const val METADATA_CACHE_MAX_SIZE = 250

private val TMDB_API_KEY = BuildConfig.TMDB_API
private const val TMDB_BASE_URL = "https://api.themoviedb.org/3"
private val tmdbCache: MutableMap<String, TmdbMetadata?> = java.util.Collections.synchronizedMap(
    object : LinkedHashMap<String, TmdbMetadata?>(METADATA_CACHE_MAX_ENTRIES, METADATA_CACHE_LOAD_FACTOR, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, TmdbMetadata?>): Boolean = size > METADATA_CACHE_MAX_SIZE
    },
)

private val tmdbJson = Json {
    ignoreUnknownKeys = true
    coerceInputValues = true
}

private val ignoredRegex by lazy {
    val terms = try {
        val jsonStream = Source::class.java.getResourceAsStream("/tmdb_ignored.json")
        val jsonString = jsonStream?.bufferedReader()?.use { it.readText() } ?: "[]"
        tmdbJson.decodeFromString<List<String>>(jsonString)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        emptyList()
    }
    Regex("(?i)(" + terms.joinToString("|").ifEmpty { "NOMATCH" } + ")")
}

/** Capacité et facteur de charge du cache de métadonnées TMDB. */
private const val METADATA_CACHE_MAX_ENTRIES = 64
private const val METADATA_CACHE_LOAD_FACTOR = 0.75f

/** Score minimal pour retenir un résultat de recherche. */
private const val MIN_MATCH_SCORE = 50

/** Identifiant TMDB du genre Animation. */
private const val TMDB_ANIMATION_GENRE_ID = 16

/** Bonus appliqué aux résultats animés lors de la sélection. */
private const val ANIMATION_SCORE_BONUS = 25

/**
 * Fetches TMDB metadata specifically for a movie.
 * Returns a result only if there is a single exact match to ensure accuracy.
 */
suspend fun Source.fetchTmdbMovieMetadata(query: String, lang: String = "fr-FR"): TmdbMetadata? {
    val searchUrl = "$TMDB_BASE_URL/search/movie?api_key=$TMDB_API_KEY&query=${URLEncoder.encode(query, "UTF-8")}&language=$lang"
    return try {
        val response = client.newCall(GET(searchUrl)).awaitSuccess().use { it.body.string() }
        val searchDto = tmdbJson.decodeFromString<TmdbSearchResponse>(response)
        if (searchDto.results.size == 1) {
            val id = searchDto.results[0].id
            constructMetadata(id, "movie", 1, lang)
        } else {
            null
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }
}

/**
 * Fetches TMDB metadata using a smart two-step search.
 */
suspend fun Source.fetchTmdbMetadata(title: String, season: Int = 1, type: String? = null, lang: String = "fr-FR"): TmdbMetadata? {
    if (title.isBlank()) return null
    val cacheKey = "$title-$season-$type-$lang"
    if (tmdbCache.containsKey(cacheKey)) {
        val cached = tmdbCache[cacheKey]
        Log.d(TMDB_LOG, "Cache hit for '$title' (season $season, type $type): found=${cached != null}")
        return cached
    }

    Log.d(TMDB_LOG, "TMDB Search start for '$title' (season $season, type $type, lang $lang)")

    // Step 1: Search with full title
    val firstAttempt = performTmdbSearch(title, season, type, lang)
    if (firstAttempt != null) {
        Log.d(TMDB_LOG, "TMDB Search success for full title '$title'")
        tmdbCache[cacheKey] = firstAttempt
        return firstAttempt
    }

    Log.d(TMDB_LOG, "TMDB Search failed for '$title', checking backup with sanitized title...")

    // Step 2: If failed, search with sanitized title
    val cleanTitle = sanitizeTitle(title)
    if (cleanTitle != title && cleanTitle.isNotBlank()) {
        Log.d(TMDB_LOG, "TMDB Backup Search start with sanitized title '$cleanTitle'")
        val secondAttempt = performTmdbSearch(cleanTitle, season, type, lang)
        if (secondAttempt != null) {
            Log.d(TMDB_LOG, "TMDB Backup Search success with sanitized title '$cleanTitle'")
            tmdbCache[cacheKey] = secondAttempt
            return secondAttempt
        } else {
            Log.d(TMDB_LOG, "TMDB Backup Search failed for sanitized title '$cleanTitle'")
        }
    } else {
        Log.d(TMDB_LOG, "TMDB Backup Search skipped (sanitized title is same or empty)")
    }

    Log.d(TMDB_LOG, "TMDB Search totally failed for '$title'")
    tmdbCache[cacheKey] = null
    return null
}

/**
 * Filters TMDB metadata to remove non-fiction content (PVs, recaps, interviews).
 */
fun Source.filterSmartMetadata(meta: TmdbMetadata, isSpecialSeason: Boolean = false): TmdbMetadata {
    val filteredSummaries = meta.episodeSummaries.values
        .filter { triple ->
            val (title, _, summary) = triple
            val isIgnoredTitle = title?.let { ignoredRegex.containsMatchIn(it) } ?: false
            val hasNoSummary = summary.isNullOrBlank()

            !(isIgnoredTitle || (isSpecialSeason && hasNoSummary))
        }
        .mapIndexed { index, triple -> (index + 1) to triple }
        .toMap()

    return meta.copy(episodeSummaries = filteredSummaries)
}

/**
 * Fetches TMDB metadata directly by ID.
 * the type can be "tv", "series" or "movie"
 */
suspend fun Source.fetchTmdbMetadataById(id: Int, type: String, season: Int = 1, lang: String = "fr-FR"): TmdbMetadata? = try {
    val typeClean = if (type == "tv" || type == "series") "tv" else "movie"
    constructMetadata(id, typeClean, season, lang)
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    null
}

private fun tmdbSearchPath(type: String?): String = when (type?.lowercase()) {
    "movie", "film" -> "search/movie"
    "tv", "series", "série" -> "search/tv"
    else -> "search/multi"
}

private fun tmdbTargetType(type: String?): String? = when (type?.lowercase()) {
    "movie", "film" -> "movie"
    "tv", "series", "série" -> "tv"
    else -> null
}

private fun tmdbSearchUrl(query: String, type: String?, lang: String): String {
    val searchPath = tmdbSearchPath(type)
    return "$TMDB_BASE_URL/$searchPath?api_key=$TMDB_API_KEY&query=${URLEncoder.encode(query, "UTF-8")}&language=$lang"
}

private fun tmdbImageUrl(path: String?): String? = path?.takeIf { it.isNotBlank() }?.let { "https://image.tmdb.org/t/p/w500$it" }

private suspend fun Source.searchEnglishFallback(query: String, season: Int, type: String?, lang: String): TmdbMetadata? {
    if (lang == "en-US") return null
    Log.d(TMDB_LOG, "No results for '$query' in $lang, trying English backup (en-US)...")
    val enAttempt = performTmdbSearch(query, season, type, "en-US")
    if (enAttempt != null) {
        Log.d(TMDB_LOG, "English backup search success for '$query'")
    } else {
        Log.d(TMDB_LOG, "English backup search failed for '$query'")
    }
    return enAttempt
}

private suspend fun Source.alternativeTitleScore(query: String, mediaType: String, id: Int): Int {
    var altScore = 0
    try {
        val altUrl = "$TMDB_BASE_URL/$mediaType/$id/alternative_titles?api_key=$TMDB_API_KEY"
        val altRes = client.newCall(GET(altUrl)).awaitSuccess().use { it.body.string() }
        val altDto = tmdbJson.decodeFromString<TmdbAlternativeTitlesResponse>(altRes)
        for (alt in altDto.results) {
            altScore = maxOf(altScore, calculateSimilarityScore(query, alt.title))
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {}
    return altScore
}

private fun candidateMediaType(res: TmdbSearchResult, targetType: String?): String? {
    val mType = res.mediaType ?: (targetType ?: "tv")
    if (mType != "movie" && mType != "tv") return null
    if (targetType != null && mType != targetType) return null
    return mType
}

private suspend fun Source.candidateScore(query: String, mediaType: String, res: TmdbSearchResult): Int? {
    val resultTitle = res.name?.ifBlank { null } ?: res.title.orEmpty()
    val resultOriginalTitle = res.originalName?.ifBlank { null } ?: res.originalTitle.orEmpty()

    val score = maxOf(calculateSimilarityScore(query, resultTitle), calculateSimilarityScore(query, resultOriginalTitle))

    if (score < MIN_MATCH_SCORE) {
        if (alternativeTitleScore(query, mediaType, res.id) < MIN_MATCH_SCORE) return null
    }
    return score
}

private suspend fun Source.selectBestMatch(query: String, results: List<TmdbSearchResult>, targetType: String?): TmdbSearchResult? {
    var bestMatch: TmdbSearchResult? = null
    var highestScore = -1
    var maxVotes = -1
    var bestIsAnimation = false

    for (res in results) {
        val mType = candidateMediaType(res, targetType) ?: continue
        val score = candidateScore(query, mType, res) ?: continue

        val votes = res.voteCount
        val isAnimation = res.genreIds.contains(TMDB_ANIMATION_GENRE_ID)

        // Selection score calculation: Similarity score + 25 bonus points if media is Animation
        val finalScore = maxOf(score, MIN_MATCH_SCORE) + (if (isAnimation) ANIMATION_SCORE_BONUS else 0)
        if (finalScore > highestScore) {
            highestScore = finalScore
            maxVotes = votes
            bestIsAnimation = isAnimation
            bestMatch = res
        } else if (finalScore == highestScore) {
            if (isAnimation && !bestIsAnimation) {
                bestIsAnimation = true
                maxVotes = votes
                bestMatch = res
            } else if (isAnimation == bestIsAnimation && votes > maxVotes) {
                maxVotes = votes
                bestMatch = res
            }
        }
    }

    return bestMatch
}

private suspend fun Source.performTmdbSearch(query: String, season: Int, type: String? = null, lang: String = "fr-FR"): TmdbMetadata? {
    val searchUrl = tmdbSearchUrl(query, type, lang)

    try {
        val response = client.newCall(GET(searchUrl)).awaitSuccess().use { it.body.string() }
        val searchDto = tmdbJson.decodeFromString<TmdbSearchResponse>(response)
        val results = searchDto.results

        if (results.isEmpty()) {
            return searchEnglishFallback(query, season, type, lang)
        }

        val targetType = tmdbTargetType(type)
        val bestMatch = selectBestMatch(query, results, targetType)

        if (bestMatch == null) {
            return if (lang != "en-US") performTmdbSearch(query, season, type, "en-US") else null
        }

        val id = bestMatch.id
        val mediaType = bestMatch.mediaType ?: (targetType ?: "tv")

        return constructMetadata(id, mediaType, season, lang)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        return if (lang != "en-US") performTmdbSearch(query, season, type, "en-US") else null
    }
}

private fun TmdbDetailResponse.resolveStatus(): Int = when (status) {
    "Ended", "Released" -> SAnime.COMPLETED
    "Returning Series", "In Production", "Pilot" -> SAnime.ONGOING
    "Planned" -> SAnime.UPCOMING
    "Canceled" -> SAnime.CANCELLED
    else -> SAnime.UNKNOWN
}

private fun TmdbDetailResponse.resolveReleaseDate(): String? = firstAirDate?.ifBlank { null } ?: releaseDate?.takeIf { it.isNotBlank() }

private fun TmdbDetailResponse.resolveGenre(): String? = genres.map { it.name }.filter { it.isNotBlank() }.joinToString(", ").takeIf { it.isNotBlank() }

private fun TmdbDetailResponse.resolveArtist(): String? = productionCompanies.map { it.name }.filter { it.isNotBlank() }.joinToString(", ").takeIf { it.isNotBlank() }

private fun TmdbDetailResponse.resolveAuthor(): String? {
    val authorList = mutableListOf<String>()
    createdBy.forEach { creator ->
        if (creator.name.isNotBlank()) authorList.add(creator.name)
    }
    credits?.crew?.forEach { member ->
        if (member.job in listOf("Director", "Series Director", "Comic Book", "Novel", "Original Story", "Author", "Series Composition", "Writer", "Original Creator", "Story", "Screenplay", "Original Concept")) {
            if (member.name.isNotBlank()) authorList.add(member.name)
        }
    }
    return authorList.distinct().joinToString(", ").takeIf { it.isNotBlank() }
}

private fun buildMovieMetadata(
    id: Int,
    mediaType: String,
    detailDto: TmdbDetailResponse,
    mainPoster: String?,
    mainSummary: String?,
    author: String?,
    artist: String?,
    status: Int,
    genre: String?,
    releaseDate: String?,
): TmdbMetadata {
    val backdrop = tmdbImageUrl(detailDto.backdropPath)
    val movieTitle = detailDto.title?.ifBlank { null } ?: detailDto.name.orEmpty()
    return TmdbMetadata(
        summary = mainSummary,
        releaseDate = releaseDate,
        mainPosterUrl = mainPoster,
        seasonPosterUrl = mainPoster,
        posterUrl = mainPoster,
        author = author,
        artist = artist,
        status = status,
        genre = genre,
        episodeSummaries = mapOf(1 to Triple(movieTitle, backdrop, mainSummary)),
        tmdbId = id,
        type = mediaType,
    )
}

private suspend fun Source.fetchSeasonEpisodes(id: Int, season: Int, lang: String, mainSummary: String?): Pair<String?, List<TmdbEpisodeDto>> = try {
    val langSeasonBody = client.newCall(GET("$TMDB_BASE_URL/tv/$id/season/$season?api_key=$TMDB_API_KEY&language=$lang")).awaitSuccess().use { it.body.string() }
    val seasonDto = tmdbJson.decodeFromString<TmdbSeasonResponse>(langSeasonBody)
    (seasonDto.overview?.takeIf { it.isNotBlank() } ?: mainSummary) to seasonDto.episodes
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    mainSummary to emptyList<TmdbEpisodeDto>()
}

private suspend fun Source.fetchSeasonPoster(id: Int, season: Int, originalLang: String, fallback: String?): String? = try {
    val imagesUrl = "$TMDB_BASE_URL/tv/$id/season/$season/images?api_key=$TMDB_API_KEY"
    val imagesBody = client.newCall(GET(imagesUrl)).awaitSuccess().use { it.body.string() }
    val imagesDto = tmdbJson.decodeFromString<TmdbSeasonImagesResponse>(imagesBody)
    val posters = imagesDto.posters

    val bestPoster = posters.firstOrNull { it.iso6391 == "fr" }
        ?: posters.firstOrNull { it.iso6391 == originalLang }
        ?: posters.firstOrNull { it.iso6391 == "en" }
        ?: posters.firstOrNull { it.iso6391 == null }

    if (bestPoster?.filePath?.isNotBlank() == true) {
        "https://image.tmdb.org/t/p/w500${bestPoster.filePath}"
    } else {
        fallback
    }
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    fallback
}

private fun needsLanguageFallback(hasSeason: Boolean, langEpisodes: List<TmdbEpisodeDto>, genericRegex: Regex): Boolean {
    var needsFallback = hasSeason && langEpisodes.isEmpty()
    if (hasSeason && !needsFallback) {
        for (ep in langEpisodes) {
            val name = ep.name.orEmpty()
            if (name.isBlank() || name.matches(genericRegex) || ep.overview.isNullOrBlank()) {
                needsFallback = true
                break
            }
        }
    }
    return needsFallback
}

private suspend fun Source.fetchEnglishEpisodes(id: Int, season: Int, lang: String, needsFallback: Boolean): List<TmdbEpisodeDto>? {
    if (!needsFallback || lang == "en-US") return null
    return try {
        val enSeasonBody = client.newCall(GET("$TMDB_BASE_URL/tv/$id/season/$season?api_key=$TMDB_API_KEY&language=en-US")).awaitSuccess().use { it.body.string() }
        tmdbJson.decodeFromString<TmdbSeasonResponse>(enSeasonBody).episodes
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }
}

private fun needsOriginalFallback(fallbackEpisodes: List<TmdbEpisodeDto>?, genericRegex: Regex): Boolean {
    var needsOriginal = fallbackEpisodes != null && fallbackEpisodes.isNotEmpty()
    if (needsOriginal) {
        needsOriginal = false
        for (ep in fallbackEpisodes!!) {
            val name = ep.name.orEmpty()
            if (name.isBlank() || name.matches(genericRegex) || ep.overview.isNullOrBlank()) {
                needsOriginal = true
                break
            }
        }
    }
    return needsOriginal
}

private suspend fun Source.fetchOriginalEpisodes(id: Int, season: Int, originalLang: String, needsOriginal: Boolean): List<TmdbEpisodeDto>? {
    if (!needsOriginal || originalLang == "en" || originalLang == "fr") return null
    return try {
        val origSeasonBody = client.newCall(GET("$TMDB_BASE_URL/tv/$id/season/$season?api_key=$TMDB_API_KEY&language=$originalLang")).awaitSuccess().use { it.body.string() }
        tmdbJson.decodeFromString<TmdbSeasonResponse>(origSeasonBody).episodes
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }
}

private fun fillEpisodeMap(epMap: MutableMap<Int, Triple<String?, String?, String?>>, source: List<TmdbEpisodeDto>?, genericRegex: Regex) {
    if (source == null) return
    for (ep in source) {
        val num = ep.episodeNumber
        val name = ep.name?.trim()?.takeIf { it.isNotBlank() && !it.matches(genericRegex) }
        val summary = ep.overview?.trim()?.takeIf { it.isNotBlank() }
        val thumb = ep.stillPath?.takeIf { it.isNotBlank() }?.let { "https://image.tmdb.org/t/p/w500$it" }

        val existing = epMap[num]
        epMap[num] = Triple(existing?.first ?: name, existing?.second ?: thumb, existing?.third ?: summary)
    }
}

private fun seasonEpisodeOffset(detailDto: TmdbDetailResponse, season: Int): Int {
    if (season <= 0) return 0
    var offset = 0
    for (s in detailDto.seasons) {
        if (s.seasonNumber in 1 until season) {
            offset += s.episodeCount
        }
    }
    return offset
}

private fun fillOffsetEpisode(epMap: MutableMap<Int, Triple<String?, String?, String?>>, ep: TmdbEpisodeDto, relNum: Int, genericRegex: Regex) {
    if (epMap[relNum]?.first != null) return
    val name = ep.name?.trim()?.takeIf { it.isNotBlank() && !it.matches(genericRegex) }
    val summary = ep.overview?.trim()?.takeIf { it.isNotBlank() }
    val thumb = ep.stillPath?.takeIf { it.isNotBlank() }?.let { "https://image.tmdb.org/t/p/w500$it" }
    epMap[relNum] = Triple(name, thumb, summary)
}

private suspend fun Source.applySeasonOffset(
    epMap: MutableMap<Int, Triple<String?, String?, String?>>,
    genericRegex: Regex,
    id: Int,
    lang: String,
    offset: Int,
) {
    if (offset <= 0) return
    try {
        val s1Body = client.newCall(GET("$TMDB_BASE_URL/tv/$id/season/1?api_key=$TMDB_API_KEY&language=$lang")).awaitSuccess().use { it.body.string() }
        val s1Dto = tmdbJson.decodeFromString<TmdbSeasonResponse>(s1Body)
        for (ep in s1Dto.episodes) {
            val absNum = ep.episodeNumber
            if (absNum > offset) {
                val relNum = absNum - offset
                fillOffsetEpisode(epMap, ep, relNum, genericRegex)
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {}
}

private suspend fun Source.buildTvMetadata(
    id: Int,
    mediaType: String,
    season: Int,
    lang: String,
    detailDto: TmdbDetailResponse,
    mainPoster: String?,
    mainSummary: String?,
    author: String?,
    artist: String?,
    status: Int,
    genre: String?,
    releaseDate: String?,
): TmdbMetadata {
    val originalLang = detailDto.originalLanguage ?: "ja"

    // Check if the requested season actually exists on TMDB to avoid 404 responses
    val hasSeason = detailDto.seasons.any { it.seasonNumber == season }

    // TV Series - Fetch season data in the requested language (e.g. fr-FR)
    val seasonData = if (hasSeason) fetchSeasonEpisodes(id, season, lang, mainSummary) else null
    val langEpisodes = seasonData?.second ?: emptyList()
    val seasonSummary = seasonData?.first ?: mainSummary

    // Select season poster with strict language fallback priority (FR -> VO -> EN -> Textless -> mainPoster)
    val seasonPoster = if (hasSeason) fetchSeasonPoster(id, season, originalLang, mainPoster) else mainPoster

    // Check if fallback to English is needed (if titles/summaries are missing or generic)
    val genericRegex = Regex("(?i)^(Episode|Épisode)\\s*\\d+$|^第\\d+[話回]$|^\\d+$")
    val needsFallback = needsLanguageFallback(hasSeason, langEpisodes, genericRegex)
    val fallbackEpisodes = fetchEnglishEpisodes(id, season, lang, needsFallback)

    // Check if original language fallback (e.g. ja-JP) is needed
    val needsOriginal = needsOriginalFallback(fallbackEpisodes, genericRegex)
    val origEpisodes = fetchOriginalEpisodes(id, season, originalLang, needsOriginal)

    val epMap = mutableMapOf<Int, Triple<String?, String?, String?>>()

    // Merges episode details prioritizing the requested language, then English, then original language
    fillEpisodeMap(epMap, langEpisodes, genericRegex)
    fillEpisodeMap(epMap, fallbackEpisodes, genericRegex)
    fillEpisodeMap(epMap, origEpisodes, genericRegex)

    // Robust season fallback for sites that group multiple seasons into a single list
    val offset = seasonEpisodeOffset(detailDto, season)
    applySeasonOffset(epMap, genericRegex, id, lang, offset)

    return TmdbMetadata(
        summary = seasonSummary,
        releaseDate = releaseDate,
        mainPosterUrl = mainPoster,
        seasonPosterUrl = seasonPoster,
        posterUrl = seasonPoster ?: mainPoster,
        author = author,
        artist = artist,
        status = status,
        genre = genre,
        episodeSummaries = epMap,
        tmdbId = id,
        type = mediaType,
    )
}

private suspend fun Source.constructMetadata(id: Int, mediaType: String, season: Int, lang: String): TmdbMetadata? = try {
    val detailUrl = "$TMDB_BASE_URL/$mediaType/$id?api_key=$TMDB_API_KEY&language=$lang&append_to_response=credits"
    val detailResponse = client.newCall(GET(detailUrl)).awaitSuccess().use { it.body.string() }
    val detailDto = tmdbJson.decodeFromString<TmdbDetailResponse>(detailResponse)

    val mainPoster = tmdbImageUrl(detailDto.posterPath)
    val mainSummary = detailDto.overview?.takeIf { it.isNotBlank() }

    val artist = detailDto.resolveArtist()

    val status = detailDto.resolveStatus()

    val releaseDate = detailDto.resolveReleaseDate()

    val genre = detailDto.resolveGenre()

    val author = detailDto.resolveAuthor()

    if (mediaType == "movie") {
        buildMovieMetadata(id, mediaType, detailDto, mainPoster, mainSummary, author, artist, status, genre, releaseDate)
    } else {
        buildTvMetadata(id, mediaType, season, lang, detailDto, mainPoster, mainSummary, author, artist, status, genre, releaseDate)
    }
} catch (e: Exception) {
    Log.e(TMDB_LOG, "Error constructing metadata for id=$id, type=$mediaType, season=$season", e)
    null
}

/**
 * Fetches TMDB metadata using an explicit Episode Group ID.
 */
suspend fun Source.fetchTmdbEpisodeGroupMetadata(
    episodeGroupId: String,
    seasonNumber: Int = 1,
    lang: String = "fr-FR",
): TmdbMetadata? {
    val groupUrl = "$TMDB_BASE_URL/tv/episode_group/$episodeGroupId?api_key=$TMDB_API_KEY&language=$lang"
    return try {
        val response = client.newCall(GET(groupUrl)).awaitSuccess().use { it.body.string() }
        val groupDto = tmdbJson.decodeFromString<TmdbEpisodeGroupResponse>(response)

        val targetGroup = groupDto.groups.find { it.order == seasonNumber }
            ?: groupDto.groups.find { fr.bluecxt.core.tmdb.utils.extractSeasonNumber(it.name.orEmpty()) == seasonNumber }
            ?: groupDto.groups.getOrNull(seasonNumber - 1)
            ?: return null

        val summaries = targetGroup.episodes.associate { ep ->
            val still = ep.stillPath?.let { "https://image.tmdb.org/t/p/w500$it" }
            ep.episodeNumber to Triple(ep.name, still, ep.overview)
        }

        TmdbMetadata(
            summary = targetGroup.name,
            releaseDate = null,
            mainPosterUrl = null,
            seasonPosterUrl = null,
            author = null,
            artist = null,
            status = 0,
            genre = null,
            episodeSummaries = summaries,
            episodeOffset = 0,
        )
    } catch (e: Exception) {
        Log.e(TMDB_LOG, "Failed to fetch episode group $episodeGroupId: ${e.message}")
        null
    }
}
