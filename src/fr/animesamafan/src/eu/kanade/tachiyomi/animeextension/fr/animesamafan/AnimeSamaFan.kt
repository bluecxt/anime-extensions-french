// Copyright bluecxt
// SPDX-License-Identifier: Apache-2.0
package eu.kanade.tachiyomi.animeextension.fr.animesamafan

import android.util.Log
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SAnimeEpisodeUpdate
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.util.parallelMap
import fr.bluecxt.core.filters.FilterSpec
import fr.bluecxt.core.preference.CommonPreferences
import fr.bluecxt.core.source.ConfigurableSource
import fr.bluecxt.core.tmdb.TmdbMetadata
import fr.bluecxt.core.tmdb.fetchTmdbMetadata
import fr.bluecxt.core.tmdb.filterSmartMetadata
import fr.bluecxt.core.tmdb.utils.sanitizeTitle
import fr.bluecxt.core.utils.MEMO_KEY_LANG
import fr.bluecxt.core.utils.MEMO_KEY_URL
import fr.bluecxt.core.utils.memoString
import fr.bluecxt.core.utils.safeRelativePath
import fr.bluecxt.core.utils.stringMemo
import keiyoushi.utils.useAsJsoup
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.jsoup.nodes.Document
import org.jsoup.select.Elements

/** Identité de l'extension et bornes de parsing. */
private const val EXTENSION_ID = 5887546926527754620L
private const val MIN_TITLE_LENGTH = 3
private const val MAX_SEASON_NUMBER = 20
private const val SEASON_SENTINEL_MOVIE = -2.0
private const val MIN_EPISODE_SUMMARIES = 5

/** Suffixe de saison retiré du titre d'affichage (« - Saison 2 », « Saison 2 »). */
private val SEASON_SUFFIX_REGEX = Regex("(?i)\\s*-\\s*Saison.*|\\s*Saison.*")

/** Titre de page réduit à « Saison N », sans nom d'œuvre. */
private val SEASON_ONLY_TITLE_REGEX = Regex("(?i)^Saison\\s*\\d+$")

/** Préfixe numérique d'un slug d'identifiant (`991-death-note`). */
private val NUMERIC_SLUG_PREFIX_REGEX = Regex("^\\d+-")

class AnimeSamaFan : ConfigurableSource() {
    override val supportsRelatedAnime: Boolean = false
    override val name = "AnimeSamaFan"
    override val id: Long = EXTENSION_ID

    override val defaultBaseUrl = "https://animesama.co"
    override val supportedServers = listOf("Sibnet", "Sendvid")

    override val baseUrl: String
        get() {
            val url = super.baseUrl.removeSuffix("/")
            val finalUrl = if (url.startsWith("http")) url else "https://$url"
            Log.d("AnimeSamaFan", "Base URL: $finalUrl")
            return finalUrl
        }

    override val lang = "fr"

    override val supportsLatest = true

    private val seasonRegex = Regex("""saison-(\d+)""")
    private val epNumRegex = Regex("[^0-9.]")

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .add("Referer", "$baseUrl/")

    // ================== Utils ==================

    private fun parseAnimePage(document: Document, fallbackPage: Int): AnimesPage {
        val items = document.select("div.catalog-card").map { element ->
            SAnime.create().apply {
                title = element.selectFirst(".card-title")?.text()?.trim().orEmpty()
                thumbnail_url = element.selectFirst("img.card-image")?.attr("abs:src")
                url = element.selectFirst("a")?.safeRelativePath() ?: ""
            }
        }

        val currentPage = document.selectFirst(".pagination a.pagination-item.active")?.text()?.trim()?.toIntOrNull() ?: fallbackPage
        val pagesInLinks = document.select(".pagination a.pagination-item[href]")
            .mapNotNull { it.attr("abs:href") }
            .mapNotNull { href ->
                try {
                    href.toHttpUrl().queryParameter("page")?.toIntOrNull()
                } catch (_: Exception) {
                    null
                }
            }
        val hasNextPage = pagesInLinks.any { it > currentPage }

        return AnimesPage(items, hasNextPage)
    }

    // ================== Catalogue (catalogue/) ===============
    private fun catalogueRequest(
        page: Int,
        query: String = "",
        type: String = "",
        genre: String = "",
    ): Request {
        val url = "$baseUrl/catalogue/".toHttpUrl().newBuilder().apply {
            addQueryParameter("page", page.toString())
            query.takeIf { it.isNotBlank() }?.let { addQueryParameter("search", it) }
            type.takeIf { it.isNotBlank() }?.let { addQueryParameter("type", it) }
            genre.takeIf { it.isNotBlank() }?.let { addQueryParameter("genre", it) }
        }.build()

        return GET(url.toString(), headers)
    }

    override val customFilters: List<FilterSpec>
        get() = listOf(
            select("Type", "type", TYPE_OPTIONS),
            select("Genre", "genre", GENRE_OPTIONS),
        )

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val response = client.newCall(catalogueRequest(page = page)).awaitSuccess()
        return parseAnimePage(response.useAsJsoup(), page)
    }

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        if (page > 1) return AnimesPage(emptyList(), false)
        val response = client.newCall(GET(baseUrl, headers)).awaitSuccess()
        val doc = response.useAsJsoup()
        return AnimesPage(parseLatestFromHome(doc), false)
    }

    private fun parseLatestFromHome(document: Document): List<SAnime> {
        val container = document.selectFirst("main.container") ?: document
        val sections = container.select("div.section:has(h1:contains(DERNIERS ANIMES SORTIS)), div.section:has(h1:contains(DERNIERS ÉPISODES AJOUTÉS))")

        return sections.flatMap { section ->
            section.select("div.catalog-card a[href], div.card-base a[href]").map { a ->
                val href = a.attr("href")
                val hubUrl = getHubUrl(href)
                val title = a.selectFirst(".card-title")?.text()?.trim().orEmpty()
                val thumb = a.selectFirst("img.card-image")?.attr("abs:src")

                SAnime.create().apply {
                    this.title = title
                    this.url = hubUrl
                    this.thumbnail_url = thumb
                }
            }
        }.distinctBy { it.url }
    }

    private fun getHubUrl(url: String): String {
        val segments = url.trim('/').split("/")
        return if (segments.size >= 2) {
            "/${segments[0]}/${segments[1].substringBefore(".html")}.html"
        } else {
            url
        }
    }

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val query = query.trim()

        if (query.startsWith(PREFIX_SEARCH)) {
            val id = query.removePrefix(PREFIX_SEARCH)
            val response = client.newCall(GET("$baseUrl/anime/$id", headers)).awaitSuccess()
            return urlparseDetailsAsSearchResult(response.useAsJsoup())
        }

        val url = "$baseUrl/catalogue/".toHttpUrl().newBuilder().apply {
            addQueryParameter("page", page.toString())
            if (query.isNotBlank()) addQueryParameter("search", query)
            applyFilters(filters)
        }.build()

        val response = client.newCall(GET(url.toString(), headers)).awaitSuccess()
        return parseAnimePage(response.useAsJsoup(), page)
    }

    private fun urlparseDetailsAsSearchResult(document: Document): AnimesPage {
        val titleElement = document.selectFirst("h1.anime-title") ?: document.selectFirst("h1")

        val anime = SAnime.create().apply {
            title = titleElement?.text()?.replace("VOSTFR", "", true)?.replace("VF", "", true)?.trim() ?: "Unknown Title"
            thumbnail_url = document.selectFirst(".anime-cover img")?.attr("abs:src")
                ?: document.selectFirst("meta[property=og:image]")?.attr("content")
            url = document.location().safeRelativePath(baseUrl) ?: ""
        }
        return AnimesPage(listOf(anime), false)
    }

    // ================== Details ==================

    /**
     * Charge la page d'une œuvre.
     *
     * Détails, saisons et liste d'épisodes partent tous de cette même page :
     * [getAnimeEpisodeUpdate] ne la lit donc qu'une fois pour les deux moitiés du rafraîchissement.
     *
     * @param path chemin relatif de la page, tel que porté par `SAnime.url`.
     * @return le document de la page, détaché de la réponse HTTP.
     */
    private suspend fun loadDetailsPage(path: String): Document = client.newCall(GET("$baseUrl$path", headers)).awaitSuccess().useAsJsoup()

    override suspend fun getAnimeDetails(anime: SAnime): SAnime = applyDetails(anime, loadDetailsPage(anime.url))

    /**
     * Applique à une fiche les métadonnées de sa page déjà chargée.
     *
     * Pose aussi le type de lecture (`fetch_type`) et la sentinelle de saison lus par l'application :
     * la page hub déclenche le mode saisons, une page de saison le mode épisodes.
     *
     * @param anime fiche mise à jour sur place.
     * @param document page de l'œuvre, telle que renvoyée par [loadDetailsPage].
     * @return la fiche mise à jour.
     */
    private suspend fun applyDetails(anime: SAnime, document: Document): SAnime {
        val docTitle = document.selectFirst("h1.anime-title")?.text()?.trim()
            ?: document.selectFirst("h1.season-title")?.text()?.trim()

        var pageTitle = docTitle ?: anime.title

        // Extract ID from URL for cache/logic
        val animeId = anime.url.substringAfter("/anime/").substringBefore("/")

        // If title is just "Saison X", try to get the real name from the URL slug
        pageTitle = resolvePageTitle(pageTitle, animeId)

        // Extract season number from URL and fix aberrant numbers (e.g. 32 -> 3)
        val sNum = getSeasonNumber(anime.url)

        val cleanTitle = sanitizeTitle(pageTitle)

        // Set title and season number
        val isAlreadySeason = anime.url.contains("saison-", ignoreCase = true) || (sNum > 1 && document.selectFirst(".seasons-grid") == null)

        // Use Core Engine for title optimization
        anime.coreOptimizeDisplayTitle(pageTitle, pageTitle.replace(SEASON_SUFFIX_REGEX, "").trim())
        // AniZen bypass: Force SEASON_SENTINEL_MOVIE to totally disable auto-labeling and use our provided title
        anime.coreSetSeasonNumber(SEASON_SENTINEL_MOVIE)

        // Baseline description from site
        applySiteDescription(anime, document)

        // Genres from site
        applySiteGenres(anime, document)

        // Determine target TMDB Season with continuation fallback
        val tmdbMetadata = fetchDetailsTmdbMetadata(cleanTitle, sNum)

        applyTmdbDetails(anime, tmdbMetadata, cleanTitle, sNum)

        // AniZen: If seasons grid is present with more than 1 season, set fetch type to Seasons
        // BUT only if we are not already on a specific season page to avoid infinite loops
        applyDetailsFetchType(anime, document, isAlreadySeason)

        return anime
    }

    private fun resolvePageTitle(pageTitle: String, animeId: String): String {
        // If title is just "Saison X", try to get the real name from the URL slug
        if (pageTitle.matches(SEASON_ONLY_TITLE_REGEX) || pageTitle.length < MIN_TITLE_LENGTH) {
            val slug = animeId.replace(NUMERIC_SLUG_PREFIX_REGEX, "").replace("-", " ").trim()
            if (slug.isNotBlank() && slug != "anime") return slug
        }
        return pageTitle
    }

    private fun applySiteDescription(anime: SAnime, document: Document) {
        // Baseline description from site
        val siteDescription = document.selectFirst(".synopsis-content p")?.text()
        if (!siteDescription.isNullOrBlank()) {
            anime.description = if (anime.description.isNullOrBlank()) siteDescription else "${anime.description}\n\n$siteDescription"
        }
    }

    private fun applySiteGenres(anime: SAnime, document: Document) {
        // Genres from site
        val siteGenres = document.select(".synopsis-content .anime-genres .genre-link")
            .map { it.text().trim() }
            .filter { it.isNotBlank() && !it.equals("Animes", true) }
        if (siteGenres.isNotEmpty()) {
            anime.genre = siteGenres.joinToString(", ")
        }
    }

    private suspend fun fetchDetailsTmdbMetadata(cleanTitle: String, sNum: Int): TmdbMetadata? {
        // Determine target TMDB Season with continuation fallback
        var tmdbMetadata = fetchTmdbMetadata(cleanTitle, sNum)
        if (sNum > 1 && (tmdbMetadata == null || tmdbMetadata.episodeSummaries.size < 2)) {
            tmdbMetadata = fetchTmdbMetadata(cleanTitle, sNum - 1)
        }
        return tmdbMetadata
    }

    private suspend fun applyTmdbDetails(anime: SAnime, tmdbMetadata: TmdbMetadata?, cleanTitle: String, sNum: Int) {
        // TMDB Fallbacks
        if (anime.genre.isNullOrBlank()) tmdbMetadata?.genre?.let { anime.genre = it }

        // Use TMDB summary only if it's specific (different from S1 or if we are on S1)
        applyTmdbSummary(anime, tmdbMetadata, cleanTitle, sNum)

        // Prepend release date
        tmdbMetadata?.releaseDate?.let { date ->
            if (anime.description?.contains(date) == false) {
                anime.description = "Date de sortie : $date\n\n${anime.description ?: ""}"
            }
        }

        (tmdbMetadata?.seasonPosterUrl ?: tmdbMetadata?.mainPosterUrl)?.let { anime.thumbnail_url = it }
        tmdbMetadata?.author?.let { anime.author = it }
        tmdbMetadata?.artist?.let { anime.artist = it }
        tmdbMetadata?.status?.let { anime.status = it }
    }

    private suspend fun applyTmdbSummary(anime: SAnime, tmdbMetadata: TmdbMetadata?, cleanTitle: String, sNum: Int) {
        // Use TMDB summary only if it's specific (different from S1 or if we are on S1)
        if (tmdbMetadata?.summary != null) {
            val s1Meta = if (sNum == 1) tmdbMetadata else fetchTmdbMetadata(cleanTitle, 1)
            if (sNum == 1 || tmdbMetadata.summary != s1Meta?.summary) {
                anime.description = tmdbMetadata.summary
            }
        }
    }

    private fun applyDetailsFetchType(anime: SAnime, document: Document, isAlreadySeason: Boolean) {
        // AniZen: If seasons grid is present with more than 1 season, set fetch type to Seasons
        // BUT only if we are not already on a specific season page to avoid infinite loops
        val seasonCards = document.select(".seasons-grid a.season-card")
        val hasMultipleSeasons = seasonCards.size > 1

        if (hasMultipleSeasons && !isAlreadySeason) {
            anime.coreSetFetchType(eu.kanade.tachiyomi.animesource.model.FetchType.Seasons)
        } else {
            anime.coreSetFetchType(eu.kanade.tachiyomi.animesource.model.FetchType.Episodes)
        }
    }

    // ================== Seasons ==================
    private fun getSeasonNumber(url: String): Int {
        var sNum = seasonRegex.find(url)?.groupValues?.get(1)?.toIntOrNull()
            ?: url.substringBefore(".html").substringAfterLast("-").toIntOrNull()
            ?: 1
        if (sNum > MAX_SEASON_NUMBER) sNum = sNum.toString().substring(0, 1).toIntOrNull() ?: 1
        return sNum
    }

    override suspend fun getSeasonList(anime: SAnime): List<SAnime> {
        val response = client.newCall(GET("$baseUrl${anime.url}", headers)).awaitSuccess()
        val document = response.useAsJsoup()
        val baseTitle = sanitizeTitle(anime.title)

        val seasonCards = document.select(".seasons-grid a.season-card")
        val siteSeasons = seasonCards.mapNotNull { element ->
            val sHref = element.attr("href")
            val siteSNum = getSeasonNumber(sHref)
            val sTitle = element.selectFirst(".season-title")?.text() ?: element.text().trim()
            val url = element.safeRelativePath() ?: return@mapNotNull null

            // Format full title for the engine: "[Name] - Saison [X]"
            val fullSeasonTitle = if (!sTitle.contains(baseTitle, true)) "$baseTitle - $sTitle" else sTitle
            Triple(fullSeasonTitle, url, siteSNum)
        }

        return coreBuildSeasonList(baseTitle, siteSeasons, anime.status).onEach { it.coreSetSeasonNumber(SEASON_SENTINEL_MOVIE) }
    }

    // ================== Episodes ==================
    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> = readEpisodes(anime, anime.url, loadDetailsPage(anime.url))

    /**
     * Construit la liste d'épisodes depuis la page d'œuvre déjà chargée.
     *
     * Quand la page est un hub sans carte d'épisode mais avec une grille de saisons, la première
     * saison est chargée et analysée à la place, pour ne pas renvoyer une liste vide sur un animé
     * à saison unique. Le décalage des numéros est ensuite calculé sur les onglets de saisons.
     *
     * @param anime fiche fournissant le titre de repli.
     * @param initialPath chemin de la page déjà chargée.
     * @param initialDocument page d'œuvre, telle que renvoyée par [loadDetailsPage].
     * @return les épisodes du plus récent au plus ancien.
     */
    private suspend fun readEpisodes(anime: SAnime, initialPath: String, initialDocument: Document): List<SEpisode> {
        Log.d("AnimeSamaFan", "getEpisodeList: initialPath='$initialPath'")

        // If it's a hub page with no episodes but has a seasons grid, follow the first one
        // (Avoids aggregation but ensures we find episodes for single-season animes)
        val episodeCards = initialDocument.select("a.episode-card, .episodes-grid a, .episodes-list a, .episode-item")
        val gridCards = initialDocument.select(".seasons-grid a.season-card")

        val (doc, path) = if (episodeCards.isEmpty() && gridCards.isNotEmpty()) {
            val firstUrl = gridCards.firstOrNull()?.safeRelativePath() ?: initialPath
            loadDetailsPage(firstUrl) to firstUrl
        } else {
            initialDocument to initialPath
        }

        val pageTitle = doc.selectFirst("h1.season-title")?.text()
            ?: doc.selectFirst("h1.anime-title")?.text()
            ?: anime.title

        val baseTitle = sanitizeTitle(pageTitle)
        val siteSNum = getSeasonNumber(path)

        // 1. Find season tabs to calculate offset dynamically (Hierarchical Mode)
        val tabs = doc.select(".tabs-container a.tab")
        val (finalOffset, finalOavOffset, finalTargetSNum) = if (tabs.isEmpty()) {
            Triple(0, 0, siteSNum)
        } else {
            val seasonLinks = tabs.mapNotNull { it.safeRelativePath() ?: return@mapNotNull null }.distinct()
            val currentIdx = seasonLinks.indexOfFirst { it == path }
            val seasonsToAnalyze = if (currentIdx >= 0) seasonLinks.take(currentIdx + 1) else listOf(path)

            val countsMap = seasonsToAnalyze.associate { sUrl ->
                val sNum = getSeasonNumber(sUrl)
                val sDoc = if (sUrl == path) doc else tryGetDocument("$baseUrl$sUrl")
                val siteCount = sDoc?.select("a.episode-card, .episodes-grid a, .episodes-list a, .episode-item")?.size ?: 0
                sNum to siteCount
            }

            val offsets = coreCalculateEpisodeOffset(baseTitle, siteSNum, countsMap)
            Triple(offsets.first, offsets.second, siteSNum)
        }

        return parseEpisodesFromDocument(doc, baseTitle, finalOffset, finalOavOffset, finalTargetSNum)
            .sortedByDescending { it.episode_number }
    }

    /**
     * Rafraîchit en une seule lecture d'épisodes et de détails (extensions-lib 17).
     *
     * Détails et liste d'épisodes partent de la même page d'œuvre : elle n'est chargée qu'une fois
     * dès que l'un des deux drapeaux est vrai, et pas du tout quand les deux sont faux. Les détails
     * sont appliqués avant les épisodes, comme dans l'enchaînement qu'ils remplacent — le titre
     * optimisé sert de repli au parsing.
     *
     * @param anime fiche à rafraîchir ; laissée intacte quand [fetchDetails] est faux.
     * @param episodes épisodes déjà connus, renvoyés tels quels quand [fetchEpisodes] est faux.
     * @param fetchDetails demande les métadonnées de la fiche (et son `fetch_type`).
     * @param fetchEpisodes demande la liste des épisodes.
     * @return la fiche et les épisodes rafraîchis selon les drapeaux.
     */
    override suspend fun getAnimeEpisodeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeEpisodeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeEpisodeUpdate(anime, episodes)

        val document = loadDetailsPage(anime.url)
        val updatedAnime = if (fetchDetails) applyDetails(anime, document) else anime
        val updatedEpisodes = if (fetchEpisodes) readEpisodes(updatedAnime, updatedAnime.url, document) else episodes
        return SAnimeEpisodeUpdate(updatedAnime, updatedEpisodes)
    }

    private fun extractEmbeddedPlayerUrl(document: Document): String? {
        val ogVideo = document.selectFirst("meta[property=og:video]")?.attr("content")?.trim().orEmpty()
        if (ogVideo.isNotBlank()) return ogVideo

        val embedUrl = document.selectFirst("meta[itemprop=embedUrl]")?.attr("content")?.trim().orEmpty()
        if (embedUrl.isNotBlank()) return embedUrl

        return null
    }

    private suspend fun tryGetDocument(url: String): Document? {
        Log.d("AnimeSamaFan", "tryGetDocument: url='$url'")
        return try {
            val response = client.newCall(GET(url, headers)).awaitSuccess()
            if (!response.isSuccessful) {
                Log.d("AnimeSamaFan", "tryGetDocument failed: code=${response.code}")
                return null
            }
            response.useAsJsoup()
        } catch (e: Exception) {
            Log.d("AnimeSamaFan", "tryGetDocument exception: ${e.message}")
            null
        }
    }

    private suspend fun parseEpisodesFromDocument(
        document: Document,
        animeTitle: String,
        siteOffset: Int,
        oavOffset: Int,
        tmdbSNumOverride: Int? = null,
    ): List<SEpisode> {
        val url = document.location()
        val sNum = resolveDocumentSeasonNumber(url, tmdbSNumOverride)

        // Fetch primary metadata with fallback for empty seasons
        val tmdbMetadata = fetchPrimaryTmdbMetadata(animeTitle, sNum)

        // Lazy load S0 metadata
        val tmdbS0Metadata = if (sNum > 0) fetchTmdbMetadata(animeTitle, 0)?.let { filterSmartMetadata(it, isSpecialSeason = true) } else null

        val episodeCards = document.select("a.episode-card, .episodes-grid a, .episodes-list a, .episode-item")
        Log.d("AnimeSamaFan", "parseEpisodesFromDocument cards found: ${episodeCards.size}")

        if (episodeCards.isEmpty()) {
            // Movie pages can have the player directly on the anime page with no episode list.
            val movieEpisode = extractEmbeddedMovieEpisode(document, url)
            if (movieEpisode != null) return movieEpisode
        }

        val rawEpisodes = parseEpisodeCards(episodeCards)

        val isMovie = url.contains("film", true) || url.contains("movie", true) || animeTitle.contains("FILM", true) || animeTitle.contains("MOVIE", true)
        val isOav = url.contains("oav", true) || url.contains("special", true) || animeTitle.contains("OAV", true) || animeTitle.contains("Special", true)

        return coreMapEpisodes(rawEpisodes, tmdbMetadata, tmdbS0Metadata, siteOffset to oavOffset, sNum, isMovie, isOav)
    }

    private fun resolveDocumentSeasonNumber(url: String, tmdbSNumOverride: Int?): Int {
        val seasonMatch = seasonRegex.find(url)
        return tmdbSNumOverride ?: seasonMatch?.groupValues?.get(1)?.toIntOrNull() ?: 1
    }

    private suspend fun fetchPrimaryTmdbMetadata(animeTitle: String, sNum: Int): TmdbMetadata? {
        // Fetch primary metadata with fallback for empty seasons
        var tmdbMetadata = fetchTmdbMetadata(animeTitle, sNum)
        if (sNum > 1 && (tmdbMetadata == null || (tmdbMetadata.episodeSummaries.size < 2))) {
            val fallback = fetchTmdbMetadata(animeTitle, sNum - 1)
            if (fallback != null && fallback.episodeSummaries.size > MIN_EPISODE_SUMMARIES) {
                tmdbMetadata = fallback
            }
        }
        return tmdbMetadata
    }

    private fun extractEmbeddedMovieEpisode(document: Document, url: String): List<SEpisode>? {
        // Movie pages can have the player directly on the anime page with no episode list.
        val embeddedPlayerUrl = extractEmbeddedPlayerUrl(document)
        val hasKnownPlayerIframe = document.select("iframe")
            .flatMap { listOf(it.attr("abs:src"), it.attr("abs:data-src")) }
            .any { src -> src.isNotBlank() && getServerName(src, supportedServers) != null }

        if (!hasKnownPlayerIframe && embeddedPlayerUrl == null) return null

        val episodeUrl = url.safeRelativePath(baseUrl) ?: return emptyList()
        return listOf(
            SEpisode.create().apply {
                this.url = episodeUrl
                name = "[Movie] Film"
                episode_number = 1f
                scanlator = "VOSTFR, VF"
            },
        )
    }

    private fun parseEpisodeCards(episodeCards: Elements): List<SEpisode> = episodeCards.mapNotNull { card ->
        val epUrl = card.safeRelativePath() ?: return@mapNotNull null
        val availableLangs = mutableListOf<String>()
        val langs = card.attr("data-langs").uppercase()
        if (langs.contains("VOSTFR")) availableLangs.add("VOSTFR")
        if (langs.contains("VF")) availableLangs.add("VF")

        SEpisode.create().apply {
            this.url = epUrl
            val epTitleRaw = card.selectFirst("h3.episode-title")?.text()
                ?: card.selectFirst(".episode-title")?.text()
                ?: card.text().trim()

            // Clean title only (Episode 1, etc.)
            name = epTitleRaw.replace("Épisode", "Episode", true).ifBlank { "Episode" }

            // Extract episode number
            val epNumStr = (card.selectFirst(".episode-number")?.text() ?: epNumRegex.replace(name, "")).replace(epNumRegex, "")
            episode_number = epNumStr.toFloatOrNull() ?: 0f
            scanlator = availableLangs.joinToString(", ").ifBlank { "VOSTFR" }
        }
    }

    // ================== Video (Extracteurs) ==================
    override suspend fun getHosterList(episode: SEpisode): List<Hoster> {
        val langsString = episode.scanlator ?: "VOSTFR"
        return langsString.split(", ").map { lang ->
            Hoster(hosterName = lang, memo = stringMemo(MEMO_KEY_URL to episode.url, MEMO_KEY_LANG to lang))
        }
    }

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val episodeUrl = hoster.memo.memoString(MEMO_KEY_URL)
        if (episodeUrl.isEmpty()) return emptyList()
        val lang = hoster.memo.memoString(MEMO_KEY_LANG)
        val langLabel = lang.uppercase()
        val urlWithLang = if (episodeUrl.contains("?")) {
            "$episodeUrl&lang=${lang.lowercase()}"
        } else {
            "$episodeUrl?lang=${lang.lowercase()}"
        }

        val doc = client.newCall(GET("$baseUrl$urlWithLang", headers)).awaitSuccess().useAsJsoup()
        val playerUrls = mutableListOf<String>()

        val iframes = doc.select("iframe")
        if (iframes.isNotEmpty()) {
            iframes.forEach { iframe ->
                val serverUrl = listOf(
                    iframe.attr("abs:src"),
                    iframe.attr("abs:data-src"),
                    iframe.attr("abs:data-lazy-src"),
                ).firstOrNull { it.isNotBlank() }.orEmpty()
                if (serverUrl.isNotBlank()) playerUrls.add(serverUrl)
            }
        } else {
            extractEmbeddedPlayerUrl(doc)?.let { playerUrls.add(it) }
        }

        return playerUrls.parallelMap { playerUrl ->
            extractVideos(playerUrl, langLabel, supportedServers)
        }.flatten()
    }

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val prefVoice = preferences.getString(CommonPreferences.PREF_VOICES_KEY, "VOSTFR")!!
        val player = preferences.getString(CommonPreferences.PREF_SERVER_KEY, "Sibnet")!!

        return this.sortedWith(
            compareByDescending<Hoster> { it.hosterName.contains("($prefVoice)", true) }
                .thenByDescending { it.hosterName.contains(player, true) },
        )
    }

    companion object {
        const val PREFIX_SEARCH = "id:"

        private val TYPE_OPTIONS = arrayOf(
            "Tous les types" to "",
            "Série" to "Series",
            "Film" to "Film",
        )

        private val GENRE_OPTIONS = arrayOf(
            "Tous les genres" to "",
            "Action" to "9",
            "Animes" to "1",
            "Aventure" to "13",
            "Comédie" to "11",
            "Crime" to "15",
            "Drame" to "12",
            "Famille" to "16",
            "Fantastique" to "14",
            "Films" to "2",
            "Guerre" to "17",
            "Horreur" to "22",
            "Mystère" to "18",
            "Romance" to "20",
            "Scans" to "50",
            "Science-Fiction" to "19",
            "Thriller" to "21",
            "Top Animes" to "3",
            "Voirdrama" to "48",
        )
    }
}
