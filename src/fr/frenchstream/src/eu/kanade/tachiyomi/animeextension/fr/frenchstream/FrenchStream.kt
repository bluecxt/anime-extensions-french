// Copyright bluecxt
// SPDX-License-Identifier: Apache-2.0
package eu.kanade.tachiyomi.animeextension.fr.frenchstream

import android.util.Log
import eu.kanade.tachiyomi.animeextension.fr.frenchstream.dto.CatalogDto
import eu.kanade.tachiyomi.animeextension.fr.frenchstream.dto.DetailsItemDto
import eu.kanade.tachiyomi.animeextension.fr.frenchstream.dto.EpisodeUrlDto
import eu.kanade.tachiyomi.animeextension.fr.frenchstream.dto.MovieDto
import eu.kanade.tachiyomi.animeextension.fr.frenchstream.dto.SeriesDataDto
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SAnimeEpisodeUpdate
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import fr.bluecxt.core.FRENCHSTREAM_LOG
import fr.bluecxt.core.model.VoiceLanguage.VF
import fr.bluecxt.core.model.VoiceLanguage.VO
import fr.bluecxt.core.model.VoiceLanguage.VOSTFR
import fr.bluecxt.core.model.VoiceLanguage.VQF
import fr.bluecxt.core.source.ConfigurableSource
import fr.bluecxt.core.tmdb.TmdbMetadata
import fr.bluecxt.core.tmdb.fetchTmdbMetadataById
import fr.bluecxt.core.utils.JsoupExtensions
import fr.bluecxt.core.utils.runCatchingCancellable
import keiyoushi.utils.get
import keiyoushi.utils.parallelFlatMap
import keiyoushi.utils.parseAs
import keiyoushi.utils.post
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import okhttp3.FormBody

const val MOVIE_EP_NUMBER = -1

class FrenchStream :
    ConfigurableSource(),
    JsoupExtensions {
    override val supportsRelatedAnime: Boolean = false

    override val name = "French Stream"
    override val defaultBaseUrl = "https://french-stream.net"

    override val supportedServers = listOf(
        "Vidzy",
        "Uqload",
        "Filemoon",
        "Vidara",
        "Voe",
        "Dood",
        "Lulu",
        "FSVid",
        "Kakaflix",
        "Kokoflix",
    )
    override val supportedVoices = setOf(VOSTFR, VF, VQF, VO)
    override val lang = "fr"
    override val supportsLatest = true

    override fun getAnimeUrl(anime: SAnime): String = "$baseUrl/index.php?newsid=${anime.url}"

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage = CatalogDto.from(client.get("$baseUrl/index.php?cstart=$page", headers).useAsJsoup())

    // ============================== Latest ===============================
    override suspend fun getLatestUpdates(page: Int): AnimesPage = CatalogDto.from(client.get("$baseUrl/index.php?do=cat&category=s-tv&cstart=$page", headers).useAsJsoup())

    // ============================== Search ===============================
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.startsWith(PREFIX_SEARCH)) {
            val mediaId = query.removePrefix(PREFIX_SEARCH).trim()
            val anime = SAnime.create().apply {
                url = mediaId
            }
            return AnimesPage(listOf(getAnimeDetails(anime)), false)
        }
        val url = "$baseUrl/engine/ajax/search.php"
        val formBody = FormBody.Builder().apply {
            add("query", query)
            add("page", page.toString())
        }.build()
        return CatalogDto.from(client.post(url, headers, formBody).useAsJsoup(), isSearch = true)
    }

    // ============================== Anime Details ===============================
    override suspend fun getAnimeDetails(anime: SAnime): SAnime = loadDetails(anime).populate(anime)

    /**
     * Charge les métadonnées d'une fiche depuis sa page `newsid`.
     *
     * Séparé de [getAnimeDetails] pour que [getAnimeEpisodeUpdate] puisse demander la fiche et les
     * épisodes en même temps : les deux vivent sur des endpoints distincts.
     *
     * @param anime fiche à charger.
     */
    private suspend fun loadDetails(anime: SAnime): DetailsItemDto = DetailsItemDto.from(client.get("$baseUrl/index.php?newsid=${anime.url}").useAsJsoup())

    // ============================== Episodes ===============================
    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> = coroutineScope {
        val mediaId = anime.url

        val movieDeferred = async { loadMovie(mediaId) }
        val seriesDeferred = async { loadSeries(mediaId) }

        buildEpisodes(anime, mediaId, seriesDeferred.await(), movieDeferred.await())
    }

    /**
     * Charge la fiche « série » d'une œuvre : son script d'épisodes, ou `null` quand l'œuvre n'en
     * a pas (film, ou script absent).
     *
     * @param mediaId identifiant de l'œuvre sur le site.
     */
    private suspend fun loadSeries(mediaId: String): SeriesDataDto? = runCatchingCancellable {
        val seriesDto: SeriesDataDto = client.get("$baseUrl/static/series/$mediaId.js", headers).parseAs()
        seriesDto.takeIf { it.allEpisodes.isNotEmpty() }
    }.getOrNull()

    /**
     * Charge la fiche « film » d'une œuvre, ou `null` quand le site la refuse.
     *
     * C'est aussi la source du `tmdbId` qui complète les séries au script incomplet.
     *
     * @param mediaId identifiant de l'œuvre sur le site.
     */
    private suspend fun loadMovie(mediaId: String): MovieDto? = runCatchingCancellable {
        val movieDto: MovieDto = client.get("$baseUrl/engine/ajax/film_api.php?id=$mediaId", headers).parseAs()
        movieDto.takeIf { it.error == null }
    }.getOrNull()

    /**
     * Construit la liste d'épisodes à partir des deux fiches déjà chargées.
     *
     * @param anime fiche de l'œuvre, lue pour son titre (saison à compléter).
     * @param mediaId identifiant de l'œuvre sur le site.
     * @param seriesEpisodes fiche « série », `null` quand l'œuvre n'en a pas.
     * @param movieEpisodes fiche « film », `null` quand le site la refuse.
     */
    private suspend fun buildEpisodes(
        anime: SAnime,
        mediaId: String,
        seriesEpisodes: SeriesDataDto?,
        movieEpisodes: MovieDto?,
    ): List<SEpisode> {
        Log.d(FRENCHSTREAM_LOG, "incompleteEpisodeData = ${seriesEpisodes?.incompleteEpisodeData}")
        if (seriesEpisodes?.incompleteEpisodeData ?: false) {
            fillingMissingData(
                seriesEpisodes.toEpisodeList(mediaId),
                movieEpisodes?.meta?.tmdbId,
                anime.title,
            )?.let { return it }
        }

        return seriesEpisodes?.toEpisodeList(mediaId)
            ?: movieEpisodes?.toEpisodeList(mediaId)
            ?: emptyList()
    }

    // ================== Combined details and episodes refresh ==================

    /**
     * Rafraîchissement combiné des détails et des épisodes (API v17).
     *
     * La fiche, le script de série et la fiche de film vivent sur trois endpoints distincts :
     * aucun document n'est partageable, mais les trois requêtes sont indépendantes et partent donc
     * ensemble au lieu de s'enchaîner. Le découpage reste celui de [getAnimeDetails] puis
     * [getEpisodeList] : les épisodes sont construits après que la fiche a été appliquée, comme le
     * faisait le pont générique, et les drapeaux sont respectés strictement :
     *  - les deux à `false` : les arguments sont renvoyés tels quels, sans aucune requête ;
     *  - [fetchDetails] à `false` : la fiche fournie est renvoyée intacte ;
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
    ): SAnimeEpisodeUpdate = coroutineScope {
        if (!fetchDetails && !fetchEpisodes) return@coroutineScope SAnimeEpisodeUpdate(anime, episodes)

        val mediaId = anime.url
        val detailsDeferred = if (fetchDetails) async { loadDetails(anime) } else null
        val seriesDeferred = if (fetchEpisodes) async { loadSeries(mediaId) } else null
        val movieDeferred = if (fetchEpisodes) async { loadMovie(mediaId) } else null

        val updatedAnime = detailsDeferred?.await()?.populate(anime) ?: anime
        val updatedEpisodes = if (seriesDeferred != null && movieDeferred != null) {
            buildEpisodes(updatedAnime, mediaId, seriesDeferred.await(), movieDeferred.await())
        } else {
            episodes
        }
        SAnimeEpisodeUpdate(updatedAnime, updatedEpisodes)
    }

    private suspend fun fillingMissingData(
        episodes: List<SEpisode>,
        tmdbId: String?,
        animeName: String,
    ): List<SEpisode>? {
        val extractedId = tmdbId?.substringAfter("-")?.toIntOrNull() ?: return null
        val rawType = tmdbId.substringBefore("-")
        val type = if (rawType == "f") "movie" else "tv"
        val season = animeName.substringAfter("Saison").filter { it.isDigit() }.toIntOrNull() ?: 1

        val tmdbMetadata: TmdbMetadata = fetchTmdbMetadataById(extractedId, type, season, "fr-FR") ?: return null
        return episodes.map { episode ->
            val epNumber = episode.episode_number.toInt()
            val episodeMetaData = tmdbMetadata.episodeSummaries[epNumber] ?: return@map episode
            val metaName = episodeMetaData.first
            val metaThumb = episodeMetaData.second
            val metaSummary = episodeMetaData.third
            episode.apply {
                if (!name.contains("-")) {
                    name = buildString {
                        append("Épisode $epNumber")
                        if (metaName != null) append(" - $metaName")
                    }
                }
                preview_url = preview_url ?: metaThumb
                summary = summary ?: metaSummary
            }
            episode
        }
    }

    // ============================== Hosters ===============================
    override suspend fun getHosterList(episode: SEpisode): List<Hoster> {
        val episodeDto: EpisodeUrlDto = episode.url.parseAs()
        val isMovie = episodeDto.epNum == MOVIE_EP_NUMBER.toString()

        return if (isMovie) {
            val movieDto: MovieDto =
                client.get("$baseUrl/engine/ajax/film_api.php?id=${episodeDto.mediaId}", headers).parseAs()
            movieDto.toHosterList(episodeDto.langs)
        } else {
            val seriesDto: SeriesDataDto =
                client.get("$baseUrl/static/series/${episodeDto.mediaId}.js", headers).parseAs()
            seriesDto.toHosterList(episodeDto.epNum, episodeDto.langs)
        }
    }

    // ============================== Videos ===============================
    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val links: List<String> = hoster.hosterUrl.parseAs()

        return links.parallelFlatMap { link ->
            extractVideos(link, hoster.hosterName, supportedServers)
        }
    }

    companion object {
        const val PREFIX_SEARCH = "id:"
    }
}
