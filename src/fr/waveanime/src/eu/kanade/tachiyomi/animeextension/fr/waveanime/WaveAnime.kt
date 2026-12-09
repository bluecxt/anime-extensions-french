// Copyright bluecxt
// SPDX-License-Identifier: Apache-2.0
package eu.kanade.tachiyomi.animeextension.fr.waveanime

import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SAnimeEpisodeUpdate
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import fr.bluecxt.core.extractors.WaveplayerExtractor
import fr.bluecxt.core.monitoring.ErrorWebhook.sendWebhook
import fr.bluecxt.core.source.ConfigurableSource
import fr.bluecxt.core.tmdb.fetchTmdbMetadata
import fr.bluecxt.core.utils.MEMO_KEY_URL
import fr.bluecxt.core.utils.memoOf
import fr.bluecxt.core.utils.memoString
import fr.bluecxt.core.utils.runCatchingCancellable
import keiyoushi.utils.get
import keiyoushi.utils.parseAs
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

class WaveAnime : ConfigurableSource() {
    override val supportsRelatedAnime: Boolean = false

    override val name = "WaveAnime"

    // CONFIGURATION
    override val defaultBaseUrl = "https://waveanime.fr"
    override val supportedServers = listOf("WavePlayer")
    override val forceShowQualityPreference = true
    override val supportedQualities = arrayOf("Highest", "1440", "1080", "720", "480", "360")

    override val lang = "fr"

    override val supportsLatest = true

    @Serializable
    data class WaveSerieSummary(
        val id: String,
        val title: String,
        val format: String? = null,
        @SerialName("release_year") val releaseYear: Int? = null,
    )

    @Serializable
    data class WaveGenre(val id: Int, val name: String)

    @Serializable
    data class WaveSerieInfo(
        val id: String,
        @SerialName("title_jpn") val titleJpn: String? = null,
        @SerialName("title_eng") val titleEng: String? = null,
        @SerialName("title_fra") val titleFra: String? = null,
        val format: String? = null,
    )

    @Serializable
    data class WaveEpisode(
        val id: String,
        val title: String? = null,
        val number: Int,
        @SerialName("season_number") val seasonNumber: Int = 1,
        // L'API renvoie tantôt un entier, tantôt un booléen : on reste tolérant.
        @SerialName("has_thumbnail") val hasThumbnail: JsonElement? = null,
    )

    @Serializable
    data class WaveSeason(
        val id: String,
        val number: Int,
        val title: String? = null,
        val synopsis: String? = null,
        val episodes: List<WaveEpisode> = emptyList(),
    )

    @Serializable
    data class WaveSerieDetails(
        val serie: WaveSerieInfo,
        val genres: List<WaveGenre> = emptyList(),
        val themes: List<WaveGenre> = emptyList(),
        val seasons: List<WaveSeason> = emptyList(),
        val episodes: List<WaveEpisode> = emptyList(),
    )

    @Serializable
    data class WaveEpisodeTrack(
        @SerialName("episode_id") val episodeId: String,
        val type: String,
        val language: String,
        val flags: Int = 0,
    )

    @Serializable
    data class WaveEpisodeResponse(
        val episode: WaveEpisode,
        val tracks: List<WaveEpisodeTrack> = emptyList(),
    )

    // =============================== Popular & Latest ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage {
        if (page > 1) return AnimesPage(emptyList(), false)
        val series = client.get("$baseUrl/api/series", headers).parseAs<List<WaveSerieSummary>>(json)
        val animes = series.map { s ->
            SAnime.create().apply {
                url = "/series/${s.id}"
                title = s.title
                thumbnail_url = "$baseUrl/media/covers/${s.id}-small.jpeg"
            }
        }
        return AnimesPage(animes, false)
    }

    override suspend fun getLatestUpdates(page: Int): AnimesPage = getPopularAnime(page)

    // =============================== Search ===============================
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val series = client.get("$baseUrl/api/series", headers).parseAs<List<WaveSerieSummary>>(json)
        val trimmed = query.trim()
        val filtered = if (trimmed.isNotBlank()) {
            series.filter { it.title.contains(trimmed, ignoreCase = true) }
        } else {
            series
        }
        val animes = filtered.map { s ->
            SAnime.create().apply {
                url = "/series/${s.id}"
                title = s.title
                thumbnail_url = "$baseUrl/media/covers/${s.id}-small.jpeg"
            }
        }
        return AnimesPage(animes, false)
    }

    // =========================== Anime Details ============================

    /**
     * Rafraîchit les métadonnées d'une fiche depuis l'API de la série.
     *
     * @param anime fiche à rafraîchir.
     */
    override suspend fun getAnimeDetails(anime: SAnime): SAnime = refreshDetails(anime, loadSeries(anime))

    /**
     * Charge la fiche d'API d'une série.
     *
     * C'est la ressource que les détails et les épisodes ont en commun : [getAnimeDetails] et
     * [getEpisodeList] lisent la même réponse JSON, et [getAnimeEpisodeUpdate] ne la charge donc
     * qu'une fois.
     *
     * @param anime fiche dont la série est lue.
     */
    private suspend fun loadSeries(anime: SAnime): WaveSerieDetails {
        val id = anime.url.trim('/').substringAfterLast("/")
        return client.get("$baseUrl/api/series/$id", headers).parseAs<WaveSerieDetails>(json)
    }

    /**
     * Applique à une fiche les métadonnées d'une fiche d'API déjà chargée.
     *
     * Séparé de [getAnimeDetails] pour que [getAnimeEpisodeUpdate] partage une seule lecture de
     * l'API entre les détails et la liste d'épisodes.
     *
     * @param anime fiche à mettre à jour sur place.
     * @param details fiche d'API de la série.
     */
    private suspend fun refreshDetails(anime: SAnime, details: WaveSerieDetails): SAnime {
        val id = anime.url.trim('/').substringAfterLast("/")

        val mainTitle = details.serie.titleFra
            ?: details.serie.titleJpn
            ?: details.serie.titleEng
            ?: anime.title

        anime.title = mainTitle
        anime.description = details.seasons.firstOrNull()?.synopsis ?: ""
        anime.genre = (details.genres + details.themes).joinToString { it.name }
        anime.status = SAnime.COMPLETED
        anime.thumbnail_url = "$baseUrl/media/covers/$id-small.jpeg"

        // TMDB Enrichment
        val tmdbType = tmdbTypeFromFormat(details.serie.format)
        val tmdbMetadata = fetchTmdbMetadata(mainTitle, type = tmdbType)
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

    private fun tmdbTypeFromFormat(format: String?): String? = when (format?.uppercase()) {
        "FILM" -> "movie"
        "SERIE", "TV", "ONA", "OAV", "SPECIAL" -> "tv"
        else -> null
    }

    // ============================== Episodes ==============================

    /**
     * Liste les épisodes d'une fiche, depuis l'API de la série.
     *
     * @param anime fiche dont on veut les épisodes.
     */
    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> = parseEpisodes(loadSeries(anime))

    /**
     * Construit les épisodes d'une fiche d'API déjà chargée.
     *
     * Séparé de [getEpisodeList] pour que [getAnimeEpisodeUpdate] réutilise la fiche lue pour les
     * détails.
     *
     * @param details fiche d'API de la série.
     */
    private fun parseEpisodes(details: WaveSerieDetails): List<SEpisode> {
        val episodes = mutableListOf<SEpisode>()
        val multipleSeasons = details.seasons.size > 1

        details.episodes.forEach { ep ->
            val sPrefix = if (multipleSeasons) "[S${ep.seasonNumber}] " else ""
            val titlePart = if (!ep.title.isNullOrBlank()) " - ${ep.title}" else ""
            episodes.add(
                SEpisode.create().apply {
                    url = ep.id
                    name = "${sPrefix}Épisode ${ep.number}$titlePart"
                    episode_number = ep.number.toFloat()
                    scanlator = "Saison ${ep.seasonNumber}"
                },
            )
        }

        if (episodes.size == 1 && details.serie.format.equals("film", ignoreCase = true)) {
            episodes[0].name = "Film"
        }

        return episodes.asReversed()
    }

    /**
     * Rafraîchissement combiné des détails et des épisodes (API v17).
     *
     * Les deux méthodes lisent la même fiche d'API : elle n'est chargée qu'une seule fois, puis
     * partagée par [refreshDetails] et [parseEpisodes]. Les drapeaux sont respectés strictement :
     *  - les deux à `false` : aucun appel réseau, arguments renvoyés tels quels ;
     *  - [fetchDetails] à `false` : la fiche fournie n'est pas modifiée ;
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

        // One API read for both halves: the series payload carries the details and the episodes.
        val details = loadSeries(anime)
        val updatedAnime = if (fetchDetails) refreshDetails(anime, details) else anime
        val updatedEpisodes = if (fetchEpisodes) parseEpisodes(details) else episodes
        return SAnimeEpisodeUpdate(updatedAnime, updatedEpisodes)
    }

    // ============================ Video Links =============================
    override suspend fun getHosterList(episode: SEpisode): List<Hoster> = listOf(Hoster(hosterName = "WavePlayer (DASH)", memo = memoOf(MEMO_KEY_URL, episode.url)))

    private val waveplayerExtractor by lazy { WaveplayerExtractor(client, headers) }

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val storedUrl = hoster.memo.memoString(MEMO_KEY_URL)
        if (storedUrl.isEmpty()) return emptyList()
        val episodeId = storedUrl.trim('/').substringAfterLast("/").substringBefore(".mpd")
        val masterUrl = "$baseUrl/playback/$episodeId/manifest.mpd"

        val tracks = fetchSubtitles(episodeId)
        val rawSources = waveplayerExtractor.videosFromUrl(
            masterUrl = masterUrl,
            refererUrl = "$baseUrl/watch/$episodeId",
            subtitleTracks = tracks,
            onQualityError = { message -> sendWebhook(masterUrl, message) },
        )

        return rawSources.map { source ->
            source.buildFromSource(lang = null, name = "(DASH) WavePlayer")
        }
    }

    private suspend fun fetchSubtitles(episodeId: String): List<Track> = runCatchingCancellable {
        val data = client.get("$baseUrl/api/episodes/$episodeId", headers).parseAs<WaveEpisodeResponse>(json)

        data.tracks.filter { it.type == "subtitle" }.map { track ->
            val flagSuffix = if (track.flags == 1) "forced" else "full"
            val trackUrl = "$baseUrl/playback/subtitles/${track.episodeId}-${track.language}-$flagSuffix.ass"
            val label = if (track.language == "fra") "Français (${if (track.flags == 1) "Forcés" else "Complets"})" else track.language
            Track(trackUrl, label)
        }
    }.getOrDefault(emptyList())
}
