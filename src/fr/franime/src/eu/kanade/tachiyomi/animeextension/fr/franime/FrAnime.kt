// Copyright bluecxt
// SPDX-License-Identifier: Apache-2.0
package eu.kanade.tachiyomi.animeextension.fr.franime

import android.util.Log
import eu.kanade.tachiyomi.animeextension.fr.franime.dto.Anime
import eu.kanade.tachiyomi.animeextension.fr.franime.dto.Season
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.FetchType
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SAnimeEpisodeUpdate
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.get
import fr.bluecxt.core.HUB_SEASON_NUMBER
import fr.bluecxt.core.source.ConfigurableSource
import fr.bluecxt.core.tmdb.TmdbMetadata
import fr.bluecxt.core.tmdb.fetchTmdbMetadata
import fr.bluecxt.core.utils.MEMO_KEY_LANG
import fr.bluecxt.core.utils.memoInt
import fr.bluecxt.core.utils.memoString
import fr.bluecxt.core.utils.parallelCatchingCancellableFlatMap
import fr.bluecxt.core.utils.stringMemo
import keiyoushi.utils.parseAs
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import uy.kohesive.injekt.injectLazy

/** Clé `memo` de l'identifiant d'animé du catalogue FrAnime. */
private const val MEMO_KEY_ANIME_ID = "animeId"

/** Clé `memo` de l'index de saison, base zéro. */
private const val MEMO_KEY_SEASON_INDEX = "seasonIndex"

/** Clé `memo` de l'index d'épisode, base zéro. */
private const val MEMO_KEY_EPISODE_INDEX = "episodeIndex"

/** Heuristiques de recherche et de matching de FrAnime. */
private const val MAX_YEAR_DISTANCE = 30
private const val WORD_MATCH_WEIGHT = 90
private const val DISTANCE_SIMILARITY_WEIGHT = 80
private const val PAGES_CHUNK_SIZE = 20
private const val XOR_KEY_MAX = 255
private const val HEX_RADIX = 16

class FrAnime : ConfigurableSource() {
    override val supportsRelatedAnime: Boolean = false

    override val name = "FrAnime"

    override val defaultBaseUrl = "https://franime.fr"
    override val supportedServers =
        listOf("Sibnet", "Sendvid", "Vidmoly", "Filemoon", "Lulu", "Embed4me", "Minochinos", "Okru", "Uqload")

    override val defaultServer = "Vidmoly"

    override val client = super.client.newBuilder()
        .addInterceptor { chain ->
            val request = chain.request()
            val url = request.url.toString()
            if (url.contains("nautiljon.com")) {
                val newRequest = request.newBuilder()
                    .removeHeader("Referer")
                    .removeHeader("Origin")
                    .header("Referer", "https://www.nautiljon.com/")
                    .header("Accept", "image/avif,image/webp,image/apng,image/svg+xml,image/*,*/*;q=0.8")
                    .header("Sec-Fetch-Site", "same-origin")
                    .header("Sec-Fetch-Mode", "no-cors")
                    .header("Sec-Fetch-Dest", "image")
                    .build()
                chain.proceed(newRequest)
            } else {
                chain.proceed(request)
            }
        }
        .build()

    private val domain: String
        get() = baseUrl.toHttpUrl().host

    private val baseApiUrl: String
        get() = "https://api.$domain/api"

    private val baseApiAnimeUrl: String
        get() = "$baseApiUrl/anime"

    override val lang = "fr"

    override val supportsLatest = true

    override fun headersBuilder() = super.headersBuilder()
        .add("Referer", "$baseUrl/")
        .add("Origin", baseUrl)

    override val json: Json by injectLazy()

    companion object {
        const val PREFIX_SEARCH = "id:"

        /**
         * Libellés renvoyés par l'API dans `lecteurs` qui ne désignent pas un hébergeur
         * jouable (téléchargement direct ou lecteur retiré du site).
         */
        private const val TELECHARGEMENT_PREFIX = "TELECHARGEMENT"
        private const val INDISPONIBLE = "INDISPONIBLE"

        private val kaiRegex = Regex("(?i)\\s*Kai\\s*")
        private val alphanumericRegex = Regex("[^a-z0-9]")
        private val emptySpaceRegex = Regex("\\s+")
        private val titleRegex = Regex("[^A-Za-z0-9 ]")
    }

    private val database by lazy {
        runBlocking {
            client.get("$baseApiUrl/animes/", headers)
                .parseAs<List<Anime>>(json)
                .distinctBy { it.sourceUrl.ifEmpty { it.id.toString() } }
        }
    }

    override suspend fun getPopularAnime(page: Int) = pagesToAnimesPage(database.sortedByDescending { it.note }, page)

    override suspend fun getLatestUpdates(page: Int) = pagesToAnimesPage(database.asReversed(), page)

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val trimmedQuery = query.trim()
        if (trimmedQuery.isBlank()) return AnimesPage(emptyList(), false)

        if (trimmedQuery.lowercase().startsWith(PREFIX_SEARCH)) {
            val id = trimmedQuery.substring(PREFIX_SEARCH.length).trim()
            val result = database.filter { it.id.toString() == id || titleToUrl(it.originalTitle) == id }
            return pagesToAnimesPage(result, page)
        }

        val results = database.map { anime ->
            val titles = listOfNotNull(
                anime.title,
                anime.originalTitle,
                anime.titlesAlt.en,
                anime.titlesAlt.enJp,
                anime.titlesAlt.jaJp,
                titleToUrl(anime.originalTitle).replace("-", " "),
            )
            val maxScore = titles.maxOfOrNull { similarityScore(trimmedQuery, it) } ?: 0
            anime to maxScore
        }.filter { it.second > MAX_YEAR_DISTANCE }
            .sortedByDescending { it.second }
            .map { it.first }

        return pagesToAnimesPage(results, page)
    }

    override suspend fun getAnimeDetails(anime: SAnime): SAnime = refreshDetails(anime, lookupAnime(anime.url), TmdbMetadataMemo())

    /**
     * Applique à une fiche les métadonnées d'une entrée de catalogue déjà résolue.
     *
     * Séparé de [getAnimeDetails] pour que [getAnimeEpisodeUpdate] ne résolve l'entrée qu'une fois et
     * partage ses recherches TMDB avec [getEpisodeList].
     *
     * @param anime fiche à mettre à jour sur place.
     * @param lookup entrée de catalogue et chemin nettoyé de l'URL.
     * @param tmdb mémo des recherches TMDB de la passe courante.
     */
    private suspend fun refreshDetails(anime: SAnime, lookup: AnimeLookup, tmdb: TmdbMetadataMemo): SAnime {
        val searchTitle = resolveDetailsSearchTitle(lookup.animeData, anime.title)
        val sNumFromUrl = seasonFromUrl(anime.url)
        val searchQueries = buildTmdbSearchQueries(lookup.animeData, searchTitle)
        val tmdbMetadata = fetchFirstTmdbMetadata(searchQueries, sNumFromUrl, tmdb)

        anime.description = buildAnimeDescription(lookup.animeData, tmdbMetadata)
        applyTmdbPosterAndCredits(anime, tmdbMetadata)
        applyDetailsFetchType(anime, lookup.animeData, sNumFromUrl)

        anime.initialized = true
        return anime
    }

    /**
     * Rafraîchissement combiné des détails et des épisodes (API v17).
     *
     * La base locale n'est résolue qu'une fois et les recherches TMDB des détails sont réutilisées
     * par la liste d'épisodes quand elles portent sur la même saison, là où l'enchaînement
     * [getAnimeDetails] puis [getEpisodeList] refaisait les deux travaux.
     *
     * Les drapeaux sont respectés strictement :
     *  - les deux à `false` : les arguments sont renvoyés tels quels, sans toucher à la base ;
     *  - [fetchDetails] à `false` : l'objet fourni est renvoyé intact ;
     *  - [fetchEpisodes] à `false` : la liste fournie est renvoyée telle quelle.
     *
     * @param anime fiche à rafraîchir.
     * @param episodes épisodes déjà connus, renvoyés tels quels si [fetchEpisodes] est faux.
     * @param fetchDetails demande les métadonnées de la fiche.
     * @param fetchEpisodes demande la liste des épisodes.
     */
    override suspend fun getAnimeEpisodeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeEpisodeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeEpisodeUpdate(anime, episodes)

        val lookup = lookupAnime(anime.url)
        val tmdb = TmdbMetadataMemo()
        val updatedAnime = if (fetchDetails) refreshDetails(anime, lookup, tmdb) else anime
        if (!fetchEpisodes) return SAnimeEpisodeUpdate(updatedAnime, episodes)

        // La base est déjà chargée et l'entrée résolue : seule une fiche absente du catalogue échoue,
        // exactement comme dans [getEpisodeList].
        val animeData = lookup.animeData ?: error("Anime introuvable")
        return SAnimeEpisodeUpdate(updatedAnime, parseEpisodes(updatedAnime, animeData, lookup.cleanUrl, tmdb))
    }

    /** Chemin nettoyé d'une URL de fiche et l'entrée de catalogue correspondante, si elle existe. */
    private data class AnimeLookup(val cleanUrl: String, val animeData: Anime?)

    /**
     * Résout une URL de fiche en une entrée du catalogue local.
     *
     * La base est chargée une seule fois par instance (voir [database]) : cette résolution ne coûte
     * qu'un parcours en mémoire, partagé par les deux moitiés d'un rafraîchissement combiné.
     *
     * @param url URL de la fiche, avec ou sans ancre de saison.
     */
    private fun lookupAnime(url: String): AnimeLookup {
        val cleanUrl = url.substringBefore("#").substringBefore("?")
        val pathSegment = (baseUrl + cleanUrl).toHttpUrl().encodedPathSegments.last()
        return AnimeLookup(cleanUrl, findAnimeData(pathSegment))
    }

    /** Numéro de saison demandé par l'URL, `null` pour une fiche de hub. */
    private fun seasonFromUrl(url: String): Int? = url.substringAfter("#s", "").substringBefore("|").toIntOrNull()

    private fun findAnimeData(pathSegment: String): Anime? = database.firstOrNull { it.id.toString() == pathSegment }
        ?: database.firstOrNull { titleToUrl(it.originalTitle) == pathSegment }

    private fun resolveDetailsSearchTitle(animeData: Anime?, fallbackTitle: String): String = animeData?.title?.takeIf { it.isNotBlank() } ?: animeData?.originalTitle ?: fallbackTitle

    private fun buildTmdbSearchQueries(animeData: Anime?, searchTitle: String): MutableList<String> {
        val tmdbSearchTitle = searchTitle.replace(kaiRegex, " ").trim()
        val searchQueries = mutableListOf(tmdbSearchTitle)
        animeData?.titlesAlt?.en?.let { if (it.isNotBlank()) searchQueries.add(it) }
        animeData?.titlesAlt?.enJp?.let { if (it.isNotBlank()) searchQueries.add(it) }
        animeData?.titlesAlt?.jaJp?.let { if (it.isNotBlank()) searchQueries.add(it) }
        return searchQueries
    }

    private suspend fun fetchFirstTmdbMetadata(searchQueries: List<String>, sNumFromUrl: Int?, tmdb: TmdbMetadataMemo): TmdbMetadata? {
        var tmdbMetadata: TmdbMetadata? = null
        for (query in searchQueries.distinct()) {
            tmdbMetadata = tmdb.lookup(query, sNumFromUrl)
            if (tmdbMetadata != null) break
        }
        return tmdbMetadata
    }

    /**
     * Mémo des recherches TMDB d'une même passe.
     *
     * Les détails et la liste d'épisodes cherchent souvent la même saison : retenir le résultat
     * évite de relancer la recherche (et son repli sur un titre nettoyé) une seconde fois.
     */
    private inner class TmdbMetadataMemo {
        private val entries = mutableMapOf<Pair<String, Int>, TmdbMetadata?>()

        /**
         * Métadonnées de [query] pour [season], ou `null` si la recherche n'a rien donné.
         *
         * @param query titre recherché.
         * @param season saison demandée, `null` quand l'URL n'en désigne aucune (saison 1 par défaut).
         */
        suspend fun lookup(query: String, season: Int?): TmdbMetadata? {
            // `fetchTmdbMetadata` traite une saison absente comme la saison 1 : même clé, même appel.
            val key = query to (season ?: 1)
            if (entries.containsKey(key)) return entries[key]
            return fetchTmdbMetadata(key.first, key.second).also { entries[key] = it }
        }
    }

    private fun buildAnimeDescription(animeData: Anime?, tmdbMetadata: TmdbMetadata?): String = buildString {
        animeData?.let {
            if (!tmdbMetadata?.releaseDate.isNullOrBlank()) {
                append("Date de sortie : ${tmdbMetadata.releaseDate}\n")
            } else if (!it.startDate.isNullOrBlank()) {
                append("Date de sortie : ${it.startDate}\n")
            }
            append("Note : ${it.note} / 10\n\n")
        }

        val synopsis = tmdbMetadata?.summary ?: animeData?.description?.replace("\\n", "\n")
        append(synopsis ?: "")
    }.trim()

    private fun applyTmdbPosterAndCredits(anime: SAnime, tmdbMetadata: TmdbMetadata?) {
        (tmdbMetadata?.seasonPosterUrl ?: tmdbMetadata?.mainPosterUrl)?.let { anime.thumbnail_url = it }
        tmdbMetadata?.author?.let { anime.author = it }
        tmdbMetadata?.artist?.let { anime.artist = it }
    }

    private fun applyDetailsFetchType(anime: SAnime, animeData: Anime?, sNumFromUrl: Int?) {
        if (sNumFromUrl == null && animeData != null && animeData.seasons.size > 1) {
            anime.fetch_type = FetchType.Seasons
        } else {
            anime.fetch_type = FetchType.Episodes
            if (sNumFromUrl != null) anime.season_number = HUB_SEASON_NUMBER
        }
    }

    override suspend fun getSeasonList(anime: SAnime): List<SAnime> {
        val cleanUrl = anime.url.substringBefore("#").substringBefore("?")
        val url = (baseUrl + cleanUrl).toHttpUrl()
        val pathSegment = url.encodedPathSegments.last()
        val animeData = database.firstOrNull { it.id.toString() == pathSegment }
            ?: database.firstOrNull { titleToUrl(it.originalTitle) == pathSegment } ?: error("Anime introuvable")

        val searchTitle = animeData.title.takeIf { it.isNotBlank() } ?: animeData.originalTitle
        val tmdbSearchTitle = searchTitle.replace(kaiRegex, " ").trim()

        val siteSeasons = animeData.seasons.mapIndexed { index, season ->
            val seasonNum = index + 1
            val tmdbSNum = season.title.replace("Saison ", "").toDoubleOrNull()?.toInt() ?: seasonNum
            val sTitle = if (season.title.contains(
                    searchTitle,
                    ignoreCase = true,
                )
            ) {
                season.title
            } else {
                "$searchTitle ${season.title}"
            }
            val sUrl = "$cleanUrl#s$seasonNum"
            Triple(sTitle, sUrl, tmdbSNum)
        }

        return coreBuildSeasonList(
            tmdbSearchTitle,
            siteSeasons,
            parseStatus(animeData.status, animeData.seasons.size, animeData.seasons.size),
        )
            .onEach { it.season_number = HUB_SEASON_NUMBER }
    }

    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
        val lookup = lookupAnime(anime.url)
        val animeData = lookup.animeData ?: error("Anime introuvable")
        return parseEpisodes(anime, animeData, lookup.cleanUrl, TmdbMetadataMemo())
    }

    /**
     * Construit la liste d'épisodes d'une fiche depuis une entrée de catalogue déjà résolue.
     *
     * Séparé de [getEpisodeList] pour que [getAnimeEpisodeUpdate] ne relise pas la base et réutilise
     * les métadonnées TMDB des détails quand la saison demandée est la même.
     *
     * @param anime fiche dont on veut les épisodes.
     * @param animeData entrée de catalogue déjà résolue.
     * @param cleanUrl chemin de la fiche, sans ancre ni paramètres.
     * @param tmdb mémo des recherches TMDB de la passe courante.
     */
    private suspend fun parseEpisodes(
        anime: SAnime,
        animeData: Anime,
        cleanUrl: String,
        tmdb: TmdbMetadataMemo,
    ): List<SEpisode> {
        val searchTitle = animeData.title.takeIf { it.isNotBlank() } ?: animeData.originalTitle
        val isKai = isKaiAnime(searchTitle, animeData)
        val tmdbSearchTitle = searchTitle.replace(kaiRegex, " ").trim()

        val sNumFromUrl = seasonFromUrl(anime.url)
        val seasonsToProcess = selectSeasonsToProcess(animeData, sNumFromUrl)

        val format = animeData.format.uppercase()
        val isMovie = format == "FILM"
        val isOavFormat = format == "OVA" || format == "SPECIAL"
        val isSingleEpisode = seasonsToProcess.size == 1 && seasonsToProcess[0].first.episodes.size == 1

        var globalEpisodeNumber = 1f
        val allEpisodes = mutableListOf<SEpisode>()

        for ((season, seasonNumber) in seasonsToProcess) {
            val mappedEpisodes = mapSeasonEpisodes(
                animeData = animeData,
                season = season,
                seasonNumber = seasonNumber,
                sNumFromUrl = sNumFromUrl,
                isKai = isKai,
                tmdbSearchTitle = tmdbSearchTitle,
                isMovie = isMovie,
                isOavFormat = isOavFormat,
                isSingleEpisode = isSingleEpisode,
                searchTitle = searchTitle,
                cleanUrl = cleanUrl,
                tmdb = tmdb,
            )
            globalEpisodeNumber = applyEpisodePostProcessing(
                mappedEpisodes = mappedEpisodes,
                isKai = isKai,
                isSingleEpisode = isSingleEpisode,
                format = format,
                searchTitle = searchTitle,
                sNumFromUrl = sNumFromUrl,
                seasonCount = seasonsToProcess.size,
                globalEpisodeNumber = globalEpisodeNumber,
            )
            allEpisodes.addAll(mappedEpisodes)
        }
        return allEpisodes.asReversed()
    }

    private fun isKaiAnime(searchTitle: String, animeData: Anime): Boolean = searchTitle.contains("Kai", ignoreCase = true) || animeData.format.equals("KAI", ignoreCase = true)

    private fun selectSeasonsToProcess(animeData: Anime, sNumFromUrl: Int?): List<Pair<Season, Int>> = if (sNumFromUrl != null) {
        listOf(animeData.seasons[sNumFromUrl - 1] to sNumFromUrl)
    } else {
        animeData.seasons.mapIndexed { index, season -> season to (index + 1) }
    }

    private fun computeSeasonOffsets(animeData: Anime, sNumFromUrl: Int?, seasonNumber: Int, tmdbSNum: Int): Pair<Int, Int> = if (sNumFromUrl != null) {
        var siteOffset = 0
        for (i in 0 until (seasonNumber - 1)) {
            val prevSeason = animeData.seasons[i]
            val prevTmdbS = prevSeason.title.replace("Saison ", "").toDoubleOrNull()?.toInt() ?: (i + 1)
            if (prevTmdbS == tmdbSNum) siteOffset += prevSeason.episodes.size
        }
        siteOffset to 0
    } else {
        Pair(0, 0)
    }

    private suspend fun mapSeasonEpisodes(
        animeData: Anime,
        season: Season,
        seasonNumber: Int,
        sNumFromUrl: Int?,
        isKai: Boolean,
        tmdbSearchTitle: String,
        isMovie: Boolean,
        isOavFormat: Boolean,
        isSingleEpisode: Boolean,
        searchTitle: String,
        cleanUrl: String,
        tmdb: TmdbMetadataMemo,
    ): List<SEpisode> {
        val tmdbSNum = season.title.replace("Saison ", "").toDoubleOrNull()?.toInt() ?: seasonNumber
        val offsets = computeSeasonOffsets(animeData, sNumFromUrl, seasonNumber, tmdbSNum)

        val tmdbMetadata = if (isKai) null else tmdb.lookup(tmdbSearchTitle, tmdbSNum)

        val rawEpisodes = season.episodes.mapIndexedNotNull { eIndex, episode ->
            val availableLangs = mutableListOf<String>()
            if (episode.languages.vo.players.isNotEmpty()) availableLangs.add("VOSTFR")
            if (episode.languages.vf.players.isNotEmpty()) availableLangs.add("VF")

            if (availableLangs.isEmpty()) return@mapIndexedNotNull null

            SEpisode.create().apply {
                val epNumber = eIndex + 1
                setUrlWithoutDomain("$cleanUrl?s=$seasonNumber&ep=$epNumber")
                var epTitle = episode.title?.trim() ?: ""
                epTitle = epTitle.replace("Épisode", "Episode", true)
                name = if (isSingleEpisode) searchTitle else epTitle
                episode_number = epNumber.toFloat()
                scanlator = availableLangs.joinToString(", ")
            }
        }

        val seasonIsOav = isOavFormat || season.title.contains("OAV", true) || season.title.contains("Special", true)

        return coreMapEpisodes(
            rawEpisodes = rawEpisodes,
            tmdbMetadata = tmdbMetadata,
            tmdbS0Metadata = null,
            offsets = offsets,
            sNum = tmdbSNum,
            isMovie = isMovie,
            isOav = seasonIsOav,
        )
    }

    private fun applyEpisodePostProcessing(
        mappedEpisodes: List<SEpisode>,
        isKai: Boolean,
        isSingleEpisode: Boolean,
        format: String,
        searchTitle: String,
        sNumFromUrl: Int?,
        seasonCount: Int,
        globalEpisodeNumber: Float,
    ): Float {
        var currentEpisodeNumber = globalEpisodeNumber
        mappedEpisodes.forEach {
            if (isKai) {
                it.preview_url = null
                it.summary = null
            }
            if (isSingleEpisode) {
                val prefix = when (format) {
                    "FILM" -> "[Movie] "
                    "OVA", "SPECIAL" -> "[Special] "
                    else -> ""
                }
                it.name = "$prefix$searchTitle".trim()
            }
            if (sNumFromUrl == null && seasonCount > 1) it.episode_number = currentEpisodeNumber++
        }
        return currentEpisodeNumber
    }

    override suspend fun getHosterList(episode: SEpisode): List<Hoster> {
        val url = (baseUrl + episode.url).toHttpUrl()
        val seasonNumber = url.queryParameter("s")?.toIntOrNull() ?: 1
        val episodeNumber = url.queryParameter("ep")?.toIntOrNull() ?: 1
        val pathSegment = url.encodedPathSegments.last { it.isNotBlank() }
        val animeData = database.firstOrNull { it.id.toString() == pathSegment }
            ?: database.firstOrNull { titleToUrl(it.originalTitle) == pathSegment } ?: error("Anime introuvable")
        val episodeData = animeData.seasons[seasonNumber - 1].episodes[episodeNumber - 1]

        val hosters = mutableListOf<Hoster>()
        if (episodeData.languages.vo.players.isNotEmpty()) {
            hosters.add(
                Hoster(
                    hosterName = "VOSTFR",
                    memo = hosterMemo(animeData.id.toString(), seasonNumber - 1, episodeNumber - 1, "vo"),
                ),
            )
        }
        if (episodeData.languages.vf.players.isNotEmpty()) {
            hosters.add(
                Hoster(
                    hosterName = "VF",
                    memo = hosterMemo(animeData.id.toString(), seasonNumber - 1, episodeNumber - 1, "vf"),
                ),
            )
        }
        return hosters
    }

    /**
     * `memo` d'un hoster : de quoi retrouver l'épisode dans le catalogue local, et sa langue.
     *
     * @param animeId identifiant de l'animé dans le catalogue.
     * @param seasonIdx index de saison, base zéro.
     * @param episodeIdx index d'épisode, base zéro.
     * @param lang `vo` ou `vf`.
     */
    private fun hosterMemo(animeId: String, seasonIdx: Int, episodeIdx: Int, lang: String): JsonObject = stringMemo(
        MEMO_KEY_ANIME_ID to animeId,
        MEMO_KEY_SEASON_INDEX to seasonIdx.toString(),
        MEMO_KEY_EPISODE_INDEX to episodeIdx.toString(),
        MEMO_KEY_LANG to lang,
    )

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val animeId = hoster.memo.memoString(MEMO_KEY_ANIME_ID).takeIf { it.isNotEmpty() } ?: return emptyList()
        val seasonIdx = hoster.memo.memoInt(MEMO_KEY_SEASON_INDEX)
        val episodeIdx = hoster.memo.memoInt(MEMO_KEY_EPISODE_INDEX)
        val lang = hoster.memo.memoString(MEMO_KEY_LANG)

        val animeData = database.firstOrNull { it.id.toString() == animeId } ?: error("Anime introuvable")
        val episodeData = animeData.seasons[seasonIdx].episodes[episodeIdx]
        val players = if (lang == "vo") episodeData.languages.vo.players else episodeData.languages.vf.players

        val langLabel = if (lang == "vo") "VOSTFR" else "VF"

        return players.withIndex()
            .filter { (_, player) ->
                !player.startsWith(TELECHARGEMENT_PREFIX, true) && !player.equals(INDISPONIBLE, true)
            }
            .parallelCatchingCancellableFlatMap { (playerIdx, _) ->
                val responseBody = client.get("$baseApiAnimeUrl/$animeId/$seasonIdx/$episodeIdx/$lang/$playerIdx", headers)
                    .use { it.body.string() }

                val playerUrl = resolvePlayerUrl(responseBody)
                extractVideos(playerUrl, langLabel, supportedServers)
            }
    }

    private fun resolvePlayerUrl(responseBody: String): String {
        if (!responseBody.contains("watch2")) {
            return if (!responseBody.startsWith("http")) {
                decryptFrAnime(responseBody) ?: responseBody
            } else {
                responseBody
            }
        }
        val uri = responseBody.toHttpUrl()
        var decoded: String? = null
        for (paramName in uri.queryParameterNames) {
            val paramVal = uri.queryParameter(paramName) ?: continue
            decoded = decryptFrAnime(paramVal)
            if (decoded != null) break
        }
        return decoded ?: responseBody
    }

    private fun normalize(s: String): String = s.lowercase()
        .replace(alphanumericRegex, " ")
        .replace(emptySpaceRegex, " ")
        .trim()

    private fun editDistance(s1: String, s2: String): Int {
        val dp = IntArray(s2.length + 1) { it }
        for (i in 1..s1.length) {
            var prev = dp[0]
            dp[0] = i
            for (j in 1..s2.length) {
                val temp = dp[j]
                if (s1[i - 1] == s2[j - 1]) {
                    dp[j] = prev
                } else {
                    dp[j] = 1 + minOf(prev, minOf(dp[j - 1], dp[j]))
                }
                prev = temp
            }
        }
        return dp[s2.length]
    }

    private fun similarityScore(query: String, target: String): Int {
        val q = normalize(query)
        val t = normalize(target)
        if (q.isEmpty()) return 0
        if (t == q) return 100
        if (t.contains(q)) return 95
        val qWords = q.split(" ").filter { it.length > 1 }
        val tWords = t.split(" ")
        if (qWords.isNotEmpty()) {
            val wordMatches = qWords.count { qw -> tWords.any { tw -> tw == qw } }
            val wordScore = (wordMatches.toDouble() / qWords.size * WORD_MATCH_WEIGHT).toInt()
            if (wordScore > 0) return wordScore
        }
        val longer = if (q.length > t.length) q else t
        if (longer.isEmpty()) return 0
        val dist = editDistance(q, t)
        return ((longer.length - dist).toDouble() / longer.length * DISTANCE_SIMILARITY_WEIGHT).toInt()
    }

    private fun pagesToAnimesPage(pages: List<Anime>, page: Int): AnimesPage {
        val chunks = pages.chunked(PAGES_CHUNK_SIZE)
        val hasNextPage = chunks.size > page
        val entries = pageToSAnimes(chunks.getOrNull(page - 1) ?: emptyList())
        return AnimesPage(entries, hasNextPage)
    }

    private fun titleToUrl(title: String) = titleRegex.replace(title, "").replace(" ", "-").lowercase()

    private fun pageToSAnimes(page: List<Anime>): List<SAnime> = page.map { anime ->
        SAnime.create().apply {
            title = anime.title.takeIf { it.isNotBlank() }
                ?: anime.originalTitle.takeIf { it.isNotBlank() }
                ?: anime.titlesAlt.en?.takeIf { it.isNotBlank() }
                ?: anime.titlesAlt.enJp?.takeIf { it.isNotBlank() }
                ?: anime.titlesAlt.jaJp?.takeIf { it.isNotBlank() }
                ?: "Anime ${anime.id}"
            thumbnail_url = anime.poster
            genre = anime.genres.joinToString()
            status = parseStatus(anime.status, anime.seasons.size, anime.seasons.size)
            description = buildString {
                if (!anime.startDate.isNullOrBlank()) append("Date de sortie : ${anime.startDate}\n")
                if (anime.format.isNotBlank()) append("Format : ${anime.format}\n")
                append("Note : ${anime.note} / 10\n\n")
                append(anime.description)
            }
            setUrlWithoutDomain("/anime/${anime.id}")
            fetch_type = if (anime.seasons.size > 1) {
                FetchType.Seasons
            } else {
                FetchType.Episodes
            }
        }
    }

    private fun parseStatus(statusString: String?, seasonCount: Int = 1, season: Int = 1): Int {
        if (season < seasonCount) return SAnime.COMPLETED
        return when (statusString?.trim()) {
            "EN COURS" -> SAnime.ONGOING
            "TERMINÉ" -> SAnime.COMPLETED
            else -> SAnime.UNKNOWN
        }
    }

    private fun decryptFrAnime(encrypted: String): String? {
        if (encrypted.isEmpty()) return null
        val hexData = try {
            String(android.util.Base64.decode(encrypted, android.util.Base64.DEFAULT))
        } catch (e: Exception) {
            Log.w("FrAnime", "Échec du décodage Base64 du lien chiffré", e)
            return null
        }
        if (hexData.isEmpty()) return null
        var echecJournalise = false
        for (key in 0..XOR_KEY_MAX) {
            val sb = StringBuilder()
            try {
                var i = 0
                while (i < hexData.length) {
                    val hex = hexData.substring(i, i + 2)
                    val charCode = hex.toInt(HEX_RADIX)
                    sb.append((charCode xor key).toChar())
                    i += 2
                }
                val result = sb.toString()
                if (result.startsWith("http")) return result
            } catch (e: Exception) {
                // Une seule trace par appel : l'échec se répète pour chaque clé testée.
                if (!echecJournalise) {
                    Log.w("FrAnime", "Échec du déchiffrement XOR avec la clé $key", e)
                    echecJournalise = true
                }
                continue
            }
        }
        return null
    }
}
