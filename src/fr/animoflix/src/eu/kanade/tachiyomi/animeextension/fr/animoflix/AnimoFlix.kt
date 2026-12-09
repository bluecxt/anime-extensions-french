// Copyright bluecxt
// SPDX-License-Identifier: Apache-2.0
package eu.kanade.tachiyomi.animeextension.fr.animoflix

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
import fr.bluecxt.core.ANIMOFLIX_LOG
import fr.bluecxt.core.filters.FilterSpec
import fr.bluecxt.core.source.ConfigurableSource
import fr.bluecxt.core.tmdb.TmdbMetadata
import fr.bluecxt.core.tmdb.fetchTmdbMetadata
import fr.bluecxt.core.tmdb.fetchTmdbMovieMetadata
import fr.bluecxt.core.utils.parseStatus
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.encodeToString
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Response
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document

/** Sentinelles de saison utilisées par le core : film et OVA. */
private const val SEASON_SENTINEL_MOVIE = -2.0
private const val SEASON_SENTINEL_OVA = -3.0

/** Titre d'épisode réduit à « Episode N », sans libellé propre. */
private val EPISODE_NUMBER_TITLE_REGEX = Regex("""(?i)^Episode\s*\d+$""")

class AnimoFlix : ConfigurableSource() {
    override val supportsRelatedAnime: Boolean = false

    override val name = "AnimoFlix"

    override val lang = "fr"

    override val supportsLatest = true

    override val supportedServers = listOf("Sibnet", "Sendvid", "Mymail", "Vidmoly", "Embed4me")

    override val defaultBaseUrl = "https://animoflix.to"

    companion object {
        private val seasonRegex = Regex("""(?i)(?:Saison|Season)\s*(\d+)|(\d+)$""")
        private val epNumRegex = Regex("""(\d+(?:\.\d+)?)""")
        private val cleanTitleRegex = Regex("""(?i)(?:Saison|Season)\s*\d+|FILM|MOVIE|OAV|OVA|\(TV\)|\(Film\)|\(OAV\)|\(OVA\)|\s+\d+$""")

        private val GENRE_OPTIONS = arrayOf(
            "Tous les genres" to "",
            "Action" to "Action",
            "Aventure" to "Aventure",
            "Comédie" to "Comédie",
            "Drame" to "Drame",
            "Fantastique" to "Fantastique",
            "Fantasy" to "Fantasy",
            "Horreur" to "Horreur",
            "Mystère" to "Mystère",
            "Romance" to "Romance",
            "Science-Fiction" to "Science-Fiction",
            "Slice of Life" to "Slice of Life",
            "Sport" to "Sport",
            "Thriller" to "Thriller",
            "Isekai" to "Isekai",
            "Ecchi" to "Ecchi",
            "Harem" to "Harem",
            "Mecha" to "Mecha",
            "Magie" to "Magie",
            "Super pouvoirs" to "Super pouvoirs",
        )

        private val STATUS_OPTIONS = arrayOf(
            "Tous les statuts" to "",
            "En cours" to "ongoing",
            "Terminé" to "completed",
        )

        private val LANG_OPTIONS = arrayOf(
            "Toutes" to "",
            "VF" to "VF",
            "VOSTFR" to "VOSTFR",
        )

        private val TYPE_OPTIONS = arrayOf(
            "Tous les types" to "",
            "Série" to "serie",
            "Film" to "film",
            "OAV" to "oav",
            "Scans" to "scans",
            "Anime + Scans" to "both",
        )

        private val SORT_OPTIONS = arrayOf(
            "Plus récents" to "recent",
            "A → Z" to "az",
        )

        private val LETTER_OPTIONS = (listOf("Toutes" to "") + ('A'..'Z').map { it.toString() to it.toString() }).toTypedArray()
    }
    private fun parseSeasonNumber(title: String): Double {
        val t = title.trim()
        return when {
            t.contains("Film", true) || t.contains("Movie", true) -> SEASON_SENTINEL_MOVIE

            t.contains("OAV", true) || t.contains("OVA", true) -> SEASON_SENTINEL_OVA

            else -> {
                val result = seasonRegex.find(t)
                val num = result?.groupValues?.get(1)?.ifBlank { null } ?: result?.groupValues?.get(2)?.ifBlank { null }
                num?.toDoubleOrNull() ?: 1.0
            }
        }
    }

    private fun getHubUrl(url: String): String {
        val segments = url.trim('/').split("/")
        return if (segments.size >= 2) {
            "/${segments[0]}/${segments[1]}/"
        } else {
            if (url.endsWith("/")) url else "$url/"
        }
    }

    private fun fixUrl(url: String): String {
        if (url.startsWith("http", true)) return url
        return if (url.startsWith("/")) "$baseUrl$url" else "$baseUrl/$url"
    }

    private fun getCleanTitle(title: String): String = title.replace(cleanTitleRegex, "").trim()

    private suspend fun getBestTmdbMetadata(fullTitle: String, url: String, sNum: Double): TmdbMetadata? {
        val baseTitle = getCleanTitle(fullTitle)
        val hubName = url.trim('/').split("/").getOrNull(1)?.replace("-", " ") ?: ""

        return when {
            sNum == SEASON_SENTINEL_MOVIE -> fetchTmdbMovieMetadata(baseTitle) ?: fetchTmdbMetadata(baseTitle)
            sNum == SEASON_SENTINEL_OVA -> fetchTmdbMetadata(baseTitle, 0)
            else -> fetchTmdbMetadata(baseTitle, sNum.toInt()) ?: fetchTmdbMetadata(hubName, sNum.toInt())
        }
    }

    // ================== Catalogue (/catalogue/) ==================

    override val customFilters: List<FilterSpec>
        get() = listOf(
            select("Genre", "genre", GENRE_OPTIONS),
            select("Statut", "status", STATUS_OPTIONS),
            select("Langue", "lang", LANG_OPTIONS),
            select("Type", "type", TYPE_OPTIONS),
            select("Trier par", "sort", SORT_OPTIONS),
            select("Lettre", "letter", LETTER_OPTIONS),
        )

    private fun parseCatalogueAjaxResponse(response: Response, page: Int): AnimesPage {
        val body = response.body.string()
        val jsonObj = JSONObject(body)

        val cardsHtml = jsonObj.optString("cards").ifBlank { jsonObj.optString("animeCards") }
        val paginationHtml = jsonObj.optString("pagination")

        val cardsDoc = Jsoup.parseBodyFragment(cardsHtml, baseUrl)
        val items = cardsDoc.select(".cat-card a[href], .anime-card-pro a[href]")
            .mapNotNull { a ->
                val href = a.attr("href").trim()
                if (href.isBlank()) return@mapNotNull null

                val absUrl = fixUrl(href)
                val path = try {
                    absUrl.toHttpUrl().encodedPath
                } catch (_: Exception) {
                    href
                }

                val title = a.selectFirst(".cat-title, .card-title-pro")?.text()?.trim().orEmpty()
                val thumb = a.selectFirst("img.cat-img, img.card-image-pro")?.attr("abs:src")
                    ?.takeIf { it.isNotBlank() }
                    ?: a.selectFirst("img.cat-img, img.card-image-pro")?.attr("src")

                SAnime.create().apply {
                    this.url = path
                    this.title = title
                    this.thumbnail_url = thumb
                }
            }
            .distinctBy { it.url }

        val paginationDoc = Jsoup.parseBodyFragment(paginationHtml, baseUrl)
        val pages = paginationDoc.select(".cat-pager a[data-page], .pagination-pro a[data-page]")
            .mapNotNull { it.attr("data-page").toIntOrNull() }
        val hasNextPage = pages.any { it > page }

        return AnimesPage(items, hasNextPage)
    }
    override suspend fun getPopularAnime(page: Int): AnimesPage {
        // Site behavior: when "sort" is omitted (or invalid), it behaves like a "views"/popular sort.
        val url = "$baseUrl/catalogue/".toHttpUrl().newBuilder()
            .addQueryParameter("ajax", "1")
            .addQueryParameter("page", page.toString())
            .build()
        val response = client.newCall(GET(url.toString(), headers)).awaitSuccess()
        return parseCatalogueAjaxResponse(response, page)
    }

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        if (page > 1) return AnimesPage(emptyList(), false)
        val response = client.newCall(GET(baseUrl, headers)).awaitSuccess()
        val doc = response.useAsJsoup()
        return AnimesPage(parseLatestFromHome(doc), false)
    }

    private fun parseLatestFromHome(document: Document): List<SAnime> = document.select("div.section:has(h1:contains(DERNIERS ÉPISODES))")
        .flatMap { section ->
            section.select("div.card-base a[href]").map { a ->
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
        }
        .distinctBy { it.url }

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val url = "$baseUrl/catalogue/".toHttpUrl().newBuilder()
            .addQueryParameter("ajax", "1")
            .addQueryParameter("page", page.toString())
            .apply {
                val q = query.trim()
                if (q.isNotBlank()) addQueryParameter("search", q)
                applyFilters(filters)
            }
            .build()
        val response = client.newCall(GET(url.toString(), headers)).awaitSuccess()
        return parseCatalogueAjaxResponse(response, page)
    }

    /**
     * Charge la page d'une œuvre.
     *
     * Détails et liste d'épisodes lisent la même page : [getAnimeEpisodeUpdate] la charge donc
     * une seule fois pour les deux.
     *
     * @param anime fiche dont l'URL relative désigne la page à charger.
     * @return le document de la page, détaché de la réponse HTTP.
     */
    private suspend fun loadWorkPage(anime: SAnime): Document {
        val response = client.newCall(GET("$baseUrl${anime.url}", headers)).awaitSuccess()
        return response.useAsJsoup()
    }

    override suspend fun getAnimeDetails(anime: SAnime): SAnime = applyDetails(anime, loadWorkPage(anime))

    /**
     * Applique à une fiche les métadonnées de sa page déjà chargée.
     *
     * @param anime fiche mise à jour sur place.
     * @param document page de l'œuvre, telle que renvoyée par [loadWorkPage].
     * @return la fiche mise à jour.
     */
    private suspend fun applyDetails(anime: SAnime, document: Document): SAnime {
        val fullTitle = document.selectFirst("h1.hero-title, h1.anime-title-pro, h1")?.text() ?: anime.title
        val sSegment = anime.url.trim('/').split("/").lastOrNull() ?: ""
        val sName = if (sSegment.contains("saison", true) || sSegment.contains("season", true)) sSegment else fullTitle

        anime.title = fullTitle
        anime.season_number = parseSeasonNumber(sName)

        anime.description = document.selectFirst(".hero-synopsis-text, .synopsis-text")?.text()
        anime.genre = document.select(".hero-badges span, .genre-tag").joinToString { it.text() }
        val statusText = document.selectFirst(".cat-status-badge, .status-ongoing, .status-completed")?.text()
        anime.status = statusText.orEmpty().parseStatus()
        anime.thumbnail_url = document.selectFirst("img.cat-img, img.poster-image")?.attr("abs:src")
            ?: document.selectFirst("meta[property=og:image]")?.attr("content")

        // TMDB Metadata with type precision
        val tmdbType = if (anime.season_number == SEASON_SENTINEL_MOVIE) "movie" else "tv"
        val tmdbMetadata = fetchTmdbMetadata(getCleanTitle(fullTitle), type = tmdbType)

        tmdbMetadata?.summary?.let { anime.description = it }
        tmdbMetadata?.releaseDate?.let { date ->
            anime.description = "Date de sortie : $date\n\n${anime.description ?: ""}"
        }
        tmdbMetadata?.mainPosterUrl?.let { anime.thumbnail_url = it }
        tmdbMetadata?.author?.let { anime.author = it }
        tmdbMetadata?.artist?.let { anime.artist = it }
        tmdbMetadata?.status?.let { anime.status = it }

        return anime
    }

    // ================== Seasons ==================
    override suspend fun getSeasonList(anime: SAnime): List<SAnime> {
        val hubUrl = getHubUrl(anime.url)
        val response = client.newCall(GET(baseUrl + hubUrl, headers)).awaitSuccess()
        val document = response.useAsJsoup()
        val seasonCards = document.select(".seasons-grid a.season-card")

        return if (seasonCards.isNotEmpty()) {
            seasonCards.map { card ->
                SAnime.create().apply {
                    val sTitle = card.selectFirst(".season-card-title, .season-title")?.text() ?: ""
                    title = sTitle
                    url = card.attr("href").let { if (it.startsWith("http")) it.toHttpUrl().encodedPath else it }
                    thumbnail_url = anime.thumbnail_url
                    season_number = parseSeasonNumber(sTitle)
                    initialized = true
                }
            }
        } else {
            emptyList()
        }
    }

    // ================== Episodes ==================
    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> = parseEpisodes(anime, loadWorkPage(anime))

    /**
     * Construit la liste d'épisodes depuis une page d'œuvre déjà chargée.
     *
     * Deux formes de page coexistent : la page de saison, qui porte ses cartes d'épisodes, et la
     * page hub, qui ne porte que la grille des saisons — chacune est alors chargée, en parallèle,
     * puis analysée comme une page de saison.
     *
     * @param anime fiche fournissant l'URL et le titre de repli.
     * @param document page de l'œuvre, telle que renvoyée par [loadWorkPage].
     * @return les épisodes du plus récent au plus ancien.
     */
    private suspend fun parseEpisodes(anime: SAnime, document: Document): List<SEpisode> {
        val episodeCards = document.select("a.sw-ep-card, a.episode-card")
        val seasonCards = document.select(".seasons-grid a.season-card")

        return if (episodeCards.isEmpty() && seasonCards.isNotEmpty()) {
            // HUB MODE
            coroutineScope {
                seasonCards.map { card ->
                    async(Dispatchers.IO) {
                        val seasonName = card.selectFirst(".season-card-title, .season-title")?.text() ?: ""
                        val seasonUrl = card.attr("href").let { if (it.startsWith("http")) it else baseUrl + it }
                        val seasonResponse = client.newCall(GET(seasonUrl, headers)).awaitSuccess()

                        parseEpisodesFromSeasonPage(seasonResponse.useAsJsoup(), seasonName, seasonCards.size, anime.title, seasonUrl)
                    }
                }.awaitAll().flatten().asReversed()
            }
        } else {
            // SEASON MODE
            val sSegment = anime.url.trim('/').split("/").lastOrNull() ?: ""
            val totalSeasons = document.select(".seasons-grid a.season-card").size.let { if (it == 0) 1 else it }
            val baseTitle = document.selectFirst("h1.hero-title, h1.anime-title-pro, h1")?.text() ?: anime.title
            parseEpisodesFromSeasonPage(document, sSegment, totalSeasons, baseTitle, anime.url).asReversed()
        }
    }

    /**
     * Rafraîchit en une seule lecture d'épisodes et de détails (extensions-lib 17).
     *
     * Les deux méthodes lisent la même page d'œuvre : elle n'est chargée qu'une fois dès que l'un
     * des deux drapeaux est vrai, et pas du tout quand les deux sont faux.
     *
     * @param anime fiche à rafraîchir ; laissée intacte quand [fetchDetails] est faux.
     * @param episodes épisodes déjà connus, renvoyés tels quels quand [fetchEpisodes] est faux.
     * @param fetchDetails demande les métadonnées de la fiche.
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

        val document = loadWorkPage(anime)
        val updatedAnime = if (fetchDetails) applyDetails(anime, document) else anime
        val updatedEpisodes = if (fetchEpisodes) parseEpisodes(updatedAnime, document) else episodes
        return SAnimeEpisodeUpdate(updatedAnime, updatedEpisodes)
    }

    private suspend fun parseEpisodesFromSeasonPage(document: Document, seasonName: String, totalSeasons: Int, animeTitle: String, animeUrl: String): List<SEpisode> {
        val (episodesMap, titlesMap) = buildEpisodeMaps(document)

        // --- Simplified Metadata Fetching ---
        val sNumRaw = parseSeasonNumber(seasonName)
        val tmdbMetadata = getBestTmdbMetadata(animeTitle, animeUrl, sNumRaw)

        return episodesMap.keys.sorted().map { epNum ->
            val langs = episodesMap[epNum]!!
            SEpisode.create().apply {
                episode_number = epNum
                val siteEpTitle = titlesMap[epNum] ?: "Episode $epNum"

                // Metadata direct lookup only
                val epMeta = tmdbMetadata?.episodeSummaries?.get(episodeLookupIndex(sNumRaw, epNum))
                val tmdbName = epMeta?.first

                // GEMINI.md Naming Rules: [S1] Episode Y - [Titre]
                name = buildSeasonEpisodeName(siteEpTitle, epNum, tmdbName, totalSeasons, seasonName, sNumRaw)

                scanlator = buildScanlator(langs)

                this.preview_url = epMeta?.second
                this.summary = epMeta?.third
                url = json.encodeToString(langs)
            }
        }
    }

    private fun buildEpisodeMaps(document: Document): Pair<MutableMap<Float, MutableMap<String, String>>, MutableMap<Float, String>> {
        val allEpisodeCards = document.select("a.sw-ep-card, a.episode-card")
        val episodesMap = mutableMapOf<Float, MutableMap<String, String>>()
        val titlesMap = mutableMapOf<Float, String>()

        allEpisodeCards.forEach { card ->
            val url = card.attr("href").let { if (it.startsWith("http")) it else baseUrl + it }
            val epTitle = card.selectFirst(".sw-ep-title, h3.episode-title")?.text() ?: "Episode"
            val epNumRaw = card.selectFirst(".episode-number, .sw-ep-title")?.text() ?: epTitle
            val epNum = epNumRegex.find(epNumRaw)?.groupValues?.get(1)?.toFloatOrNull() ?: 0f

            if (!episodesMap.containsKey(epNum)) {
                episodesMap[epNum] = mutableMapOf()
                titlesMap[epNum] = epTitle.replace("Épisode", "Episode", true)
            }
            val epLabel = card.selectFirst(".sw-ep-label")?.text()?.trim()
            episodesMap[epNum]!![detectEpisodeLang(epLabel, url)] = url
        }
        return episodesMap to titlesMap
    }

    private fun detectEpisodeLang(epLabel: String?, url: String): String = when {
        epLabel?.contains("VF", true) == true -> "VF"
        epLabel?.contains("VOSTFR", true) == true -> "VOSTFR"
        url.contains("/vf/") -> "VF"
        else -> "VOSTFR"
    }

    private fun episodeLookupIndex(sNumRaw: Double, epNum: Float): Int = if (sNumRaw == SEASON_SENTINEL_MOVIE) 1 else epNum.toInt()

    private fun buildSeasonEpisodeName(
        siteEpTitle: String,
        epNum: Float,
        tmdbName: String?,
        totalSeasons: Int,
        seasonName: String,
        sNumRaw: Double,
    ): String {
        val formattedName = formatEpisodeDisplayName(siteEpTitle, epNum, tmdbName)

        return if (totalSeasons > 1 && seasonName.isNotBlank()) {
            val sN = sNumRaw
            val sPrefix = when {
                sN == SEASON_SENTINEL_MOVIE -> "[Movie]"
                sN == SEASON_SENTINEL_OVA -> "[OVA]"
                sN > 0 -> "[S${sN.toInt()}]"
                else -> "[Special]"
            }
            "$sPrefix $formattedName"
        } else {
            formattedName
        }
    }

    private fun formatEpisodeDisplayName(siteEpTitle: String, epNum: Float, tmdbName: String?): String = if (siteEpTitle.matches(EPISODE_NUMBER_TITLE_REGEX) || siteEpTitle.isBlank()) {
        if (tmdbName != null) "Episode ${epNum.toInt()} - $tmdbName" else "Episode ${epNum.toInt()}"
    } else {
        if (siteEpTitle.contains("Episode", true)) siteEpTitle else "Episode ${epNum.toInt()} - $siteEpTitle"
    }

    private fun buildScanlator(langs: Map<String, String>): String {
        val scanlatorsList = mutableListOf<String>()
        if (langs.containsKey("VOSTFR")) scanlatorsList.add("VOSTFR")
        if (langs.containsKey("VF")) scanlatorsList.add("VF")
        return scanlatorsList.joinToString(", ")
    }

    // ================== Hoster ==================
    override suspend fun getHosterList(episode: SEpisode): List<Hoster> {
        val hosterList = mutableListOf<Hoster>()
        val langsMap = try {
            json.decodeFromString<Map<String, String>>(episode.url)
        } catch (e: Exception) {
            Log.w(ANIMOFLIX_LOG, "Échec du décodage de la liste des hosters", e)
            return emptyList()
        }

        langsMap.forEach { (lang, url) ->
            hosterList.add(Hoster(hosterUrl = url, hosterName = lang, lazy = true))
        }
        return hosterList
    }

    // ================== Video ==================
    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val lang = hoster.hosterName
        val url = hoster.hosterUrl

        val response = client.newCall(GET(url, headers)).awaitSuccess()
        val document = response.useAsJsoup()

        return document.select("select#epLecteurSelect option, select#lecteurSelect option, select.ep-select option")
            .mapNotNull { option ->
                val playerUrl = option.attr("value").trim()
                if (playerUrl.isBlank() || playerUrl.startsWith("#") || playerUrl.equals("about:blank", true)) {
                    null
                } else {
                    playerUrl
                }
            }
            .distinct()
            .flatMap { playerUrl ->
                extractVideos(
                    playerUrl = playerUrl,
                    lang = lang,
                    allowedServers = supportedServers,
                )
            }
    }
}
