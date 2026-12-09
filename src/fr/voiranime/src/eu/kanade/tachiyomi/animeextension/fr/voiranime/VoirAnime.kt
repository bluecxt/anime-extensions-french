// Copyright bluecxt
// SPDX-License-Identifier: Apache-2.0
@file:Suppress("SpellCheckingInspection")

package eu.kanade.tachiyomi.animeextension.fr.voiranime

import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SAnimeEpisodeUpdate
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.awaitSuccess
import fr.bluecxt.core.source.ConfigurableSource
import fr.bluecxt.core.tmdb.fetchTmdbMetadata
import fr.bluecxt.core.utils.MEMO_KEY_LANG
import fr.bluecxt.core.utils.fromMemo
import fr.bluecxt.core.utils.memoOf
import fr.bluecxt.core.utils.memoString
import fr.bluecxt.core.utils.safeRelativePath
import keiyoushi.utils.parallelCatchingFlatMap
import keiyoushi.utils.parallelMap
import keiyoushi.utils.useAsJsoup
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.encodeToJsonElement
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.jsoup.nodes.Document

/** Clé `memo` des URLs de lecteurs lues pour une langue. */
private const val MEMO_KEY_URLS = "urls"

private val LANGUAGE_REGEX = Regex("""\b(VOSTFR|VF|VA|VO)\b""", RegexOption.IGNORE_CASE)

/** Numéro d'une saison dans le titre de sa carte (« Saison 2 », « Partie 1 »). */
private val SEASON_NUMBER_REGEX = Regex("""(?i)(?:saison|partie)\s*(\d+)""")

/** Numéro d'un épisode dans le titre de sa carte. */
private val EPISODE_NUMBER_REGEX = Regex("""(?i)(?:episode|épisode)\s*(\d+(?:\.\d+)?)""")

/** Ancien format de lecteurs, embarqué en objet JS dans la page d'épisode. */
private val READERS_JSON_REGEX = Regex("""const\s+readers\s*=\s*(\{.*?\});""")

class VoirAnime : ConfigurableSource() {
    override val supportsRelatedAnime: Boolean = false

    override val name = "VoirAnime"
    override val defaultBaseUrl = "https://voiranime.rip"

    override val lang = "fr"
    override val supportsLatest = true

    override val supportedServers = listOf("Embed4me", "Uqload", "Voe", "Dood", "Vidmoly", "Sendvid", "Filemoon")

    // ============================== Popular & Latest ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val url = if (page == 1) "$baseUrl/catalogue/" else "$baseUrl/catalogue/?page=$page"
        val response = client.newCall(GET(url, headers)).awaitSuccess()
        val document = response.useAsJsoup()
        val items = document.select("div.anime-grid a.card-base").mapNotNull { link ->
            val path = link.safeRelativePath() ?: return@mapNotNull null
            val title = link.selectFirst("h2.card-title")?.text()
                ?: link.selectFirst("img.card-image")?.attr("alt")
                ?: return@mapNotNull null
            val thumb = link.selectFirst("img.card-image")?.attr("abs:src")
            SAnime.create().apply {
                this.url = path
                this.title = title
                this.thumbnail_url = thumb
            }
        }
        val hasNextPage = document.selectFirst("link[rel=next]") != null
        return AnimesPage(items, hasNextPage)
    }

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        if (page > 1) {
            return AnimesPage(emptyList(), false)
        }
        val response = client.newCall(GET(baseUrl, headers)).awaitSuccess()
        val document = response.useAsJsoup()

        // 1. Try 'Derniers animes sortis' (completedAnimeSlider)
        val completedItems = document.select("#completedAnimeSlider div.xcatalog a").mapNotNull { link ->
            val path = link.safeRelativePath() ?: return@mapNotNull null
            val title = link.selectFirst("div.xcatalog-title")?.text()?.trim() ?: return@mapNotNull null
            val thumb = link.selectFirst("img.xcard-img")?.attr("abs:src")
            SAnime.create().apply {
                this.url = path
                this.title = title
                this.thumbnail_url = thumb
            }
        }

        // 2. Also extract from latest episode sliders (VOSTFR and VF) to catch actively updating ongoing series
        val recentEpisodeItems = document.select("#latestVostfrSlider div.xcard a, #latestVfSlider div.xcard a").mapNotNull { link ->
            val epPath = link.safeRelativePath() ?: return@mapNotNull null
            val title = link.selectFirst("div.xcard-title")?.text()?.trim() ?: return@mapNotNull null
            val thumb = link.selectFirst("img.xcard-img")?.attr("abs:src")

            // Derive anime URL from episode path: e.g. "/bleach/thousand-year.../episode-10/vostfr/" -> "/bleach/"
            val animePath = "/" + epPath.trim('/').substringBefore('/') + "/"
            SAnime.create().apply {
                this.url = animePath
                this.title = title
                this.thumbnail_url = thumb
            }
        }

        val allItems = (completedItems + recentEpisodeItems)
            .distinctBy { it.url }

        return if (allItems.isNotEmpty()) {
            AnimesPage(allItems, false)
        } else {
            getPopularAnime(page)
        }
    }

    // =============================== Search ===============================
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val url = "$baseUrl/search".toHttpUrl().newBuilder()
            .addQueryParameter("q", query)
            .apply {
                if (page > 1) addQueryParameter("page", page.toString())
            }
            .build()
        val response = client.newCall(GET(url.toString(), headers)).awaitSuccess()
        val document = response.useAsJsoup()
        val items = document.select("a.card-base").mapNotNull { link ->
            val path = link.safeRelativePath() ?: return@mapNotNull null
            val title = link.selectFirst("h2.card-title")?.text()
                ?: link.selectFirst("img.card-image")?.attr("alt")
                ?: return@mapNotNull null
            val thumb = link.selectFirst("img.card-image")?.attr("abs:src")
            SAnime.create().apply {
                this.url = path
                this.title = title
                this.thumbnail_url = thumb
            }
        }
        val hasNextPage = document.selectFirst("link[rel=next]") != null
        return AnimesPage(items, hasNextPage)
    }

    // =========================== Anime Details ============================

    /**
     * Rafraîchit les métadonnées d'une fiche depuis sa page.
     *
     * @param anime fiche à rafraîchir.
     */
    override suspend fun getAnimeDetails(anime: SAnime): SAnime = refreshDetails(anime, loadAnimeDocument(anime))

    /**
     * Charge la page d'une fiche.
     *
     * C'est la ressource que les détails et les épisodes ont en commun : [getAnimeDetails] et
     * [getEpisodeList] lisent la même URL, et [getAnimeEpisodeUpdate] ne la charge donc qu'une
     * fois.
     *
     * @param anime fiche dont la page est lue.
     */
    private suspend fun loadAnimeDocument(anime: SAnime): Document = client.newCall(GET("$baseUrl${anime.url}", headers)).awaitSuccess().useAsJsoup()

    /**
     * Applique à une fiche les métadonnées d'une page déjà chargée.
     *
     * Séparé de [getAnimeDetails] pour que [getAnimeEpisodeUpdate] partage une seule lecture de la
     * page entre les détails et la liste d'épisodes.
     *
     * @param anime fiche à mettre à jour sur place.
     * @param document page de la fiche.
     */
    private suspend fun refreshDetails(anime: SAnime, document: Document): SAnime {
        anime.title = document.selectFirst("h1.hero-title")?.text() ?: anime.title
        anime.description = document.selectFirst("div.synopsis-content")?.text()
            ?: document.selectFirst("p.synopsis")?.text()
            ?: anime.description
        anime.genre = document.select("div.genre-item span, div.genre-tag").joinToString { it.text() }
        anime.thumbnail_url = document.selectFirst("img.hero-poster, div.card-image-container img")?.attr("abs:src")
            ?: anime.thumbnail_url

        val tmdbMetadata = fetchTmdbMetadata(anime.title)
        tmdbMetadata?.summary?.let { anime.description = it }
        tmdbMetadata?.mainPosterUrl?.let { anime.thumbnail_url = it }
        tmdbMetadata?.author?.let { anime.author = it }
        tmdbMetadata?.artist?.let { anime.artist = it }
        tmdbMetadata?.status?.let { anime.status = it }

        return anime
    }

    // ============================== Episodes ==============================

    /**
     * Liste les épisodes d'une fiche, depuis sa page et celles de ses saisons.
     *
     * @param anime fiche dont on veut les épisodes.
     */
    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> = readEpisodes(loadAnimeDocument(anime))

    /**
     * Lit les épisodes d'une page de fiche déjà chargée.
     *
     * Séparé de [getEpisodeList] pour que [getAnimeEpisodeUpdate] réutilise la page lue pour les
     * détails. Quand la fiche déclare des saisons, leurs pages sont indépendantes et lues en
     * parallèle, dans l'ordre des cartes.
     *
     * @param document page de la fiche.
     */
    private suspend fun readEpisodes(document: Document): List<SEpisode> {
        val seasonCards = document.select("div.seasons-grid a.season-card")
        if (seasonCards.isEmpty()) return parseEpisodesFromDoc(document, null).asReversed()

        val multipleSeasons = seasonCards.size > 1
        val seasons = seasonCards.mapIndexedNotNull { index, card ->
            val path = card.safeRelativePath() ?: return@mapIndexedNotNull null
            val title = card.selectFirst("h3.season-title")?.text() ?: "Saison ${index + 1}"
            val number = SEASON_NUMBER_REGEX.find(title)?.groupValues?.get(1)?.toIntOrNull() ?: (index + 1)
            path to number
        }

        return seasons.parallelMap { (path, number) ->
            val seasonDocument = client.newCall(GET("$baseUrl$path", headers)).awaitSuccess().useAsJsoup()
            parseEpisodesFromDoc(seasonDocument, if (multipleSeasons) number else null)
        }.flatten().asReversed()
    }

    /**
     * Rafraîchissement combiné des détails et des épisodes (API v17).
     *
     * Les deux méthodes lisent la même page de fiche : elle n'est chargée qu'une seule fois, puis
     * partagée par [refreshDetails] et [readEpisodes]. Les drapeaux sont respectés strictement :
     *  - les deux à `false` : aucun appel réseau, arguments renvoyés tels quels ;
     *  - [fetchDetails] à `false` : la fiche fournie n'est pas modifiée ;
     *  - [fetchEpisodes] à `false` : la page n'est lue que pour les détails, et la liste fournie
     *    est renvoyée telle quelle.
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

        // One page read for both halves: the hero block and the episode grid are on the same page.
        val document = loadAnimeDocument(anime)
        val updatedAnime = if (fetchDetails) refreshDetails(anime, document) else anime
        val updatedEpisodes = if (fetchEpisodes) readEpisodes(document) else episodes
        return SAnimeEpisodeUpdate(updatedAnime, updatedEpisodes)
    }

    private fun parseEpisodesFromDoc(document: Document, seasonNumber: Int?): List<SEpisode> {
        val sPrefix = if (seasonNumber != null) "[S$seasonNumber] " else ""
        return document.select("div.episodes-grid a.episode-card").mapNotNull { card ->
            val path = card.safeRelativePath() ?: return@mapNotNull null
            val rawTitle = card.selectFirst("h3.episode-title")?.text()?.trim() ?: "Episode"
            val epNumStr = EPISODE_NUMBER_REGEX.find(rawTitle)?.groupValues?.get(1) ?: "1"
            val langs = card.select(".episode-langs span, .lang-badge")
                .map { it.text().trim().uppercase() }
                .filter { it.isNotBlank() }
                .distinct()
                .joinToString(", ")

            SEpisode.create().apply {
                url = path
                name = "$sPrefix$rawTitle"
                episode_number = epNumStr.toFloatOrNull() ?: 1f
                scanlator = langs.ifBlank { "VOSTFR" }
            }
        }
    }

    // ============================ Video Links =============================
    override suspend fun getHosterList(episode: SEpisode): List<Hoster> {
        val response = client.newCall(GET("$baseUrl${episode.url}", headers)).awaitSuccess()
        val document = response.use { it.useAsJsoup() }

        val fromDom = document.select("section.vr-readers").mapNotNull { section ->
            val lang = LANGUAGE_REGEX.find(section.selectFirst("h2")?.text().orEmpty())
                ?.groupValues?.get(1)?.uppercase() ?: return@mapNotNull null
            val urls = section.select("#epLecteurSelect option").mapNotNull { option ->
                option.attr("value")
                    .takeIf { it.isNotBlank() && !option.attr("data-restricted").equals("true", true) }
            }.distinct()
            if (urls.isEmpty()) {
                null
            } else {
                Hoster(
                    hosterName = lang,
                    hosterUrl = urls.first(),
                    memo = memoOf(MEMO_KEY_LANG to JsonPrimitive(lang), MEMO_KEY_URLS to Json.encodeToJsonElement(urls)),
                )
            }
        }
        if (fromDom.isNotEmpty()) return fromDom.sortHosters()

        // Ancien format : objet JS `const readers = {...};`
        val html = document.html()
        val readersJson = READERS_JSON_REGEX.find(html)?.groupValues?.get(1)
            ?: return emptyList()

        val json = JSONObject(readersJson)
        val hosters = mutableListOf<Hoster>()
        val keys = json.keys()
        while (keys.hasNext()) {
            val langKey = keys.next()
            val array = json.optJSONArray(langKey) ?: continue
            val urls = (0 until array.length())
                .map { array.optString(it) }
                .filter { it.isNotBlank() }
                .distinct()

            if (urls.isNotEmpty()) {
                val lang = langKey.uppercase()
                hosters.add(
                    Hoster(
                        hosterName = lang,
                        hosterUrl = urls.first(),
                        memo = memoOf(MEMO_KEY_LANG to JsonPrimitive(lang), MEMO_KEY_URLS to Json.encodeToJsonElement(urls)),
                    ),
                )
            }
        }
        return hosters.sortHosters()
    }

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val lang = hoster.memo.memoString(MEMO_KEY_LANG).uppercase().ifEmpty { "VOSTFR" }
        val urls = Json.fromMemo<List<String>>(hoster.memo, MEMO_KEY_URLS).orEmpty()
        if (urls.isEmpty()) return emptyList()

        return urls.parallelCatchingFlatMap { playerUrl ->
            extractVideos(playerUrl, lang, supportedServers)
        }
    }

    companion object {
        const val PREFIX_SEARCH = "id:"
    }
}
