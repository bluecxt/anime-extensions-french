// Copyright bluecxt
// SPDX-License-Identifier: Apache-2.0
package eu.kanade.tachiyomi.animeextension.fr.southtv

import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.FetchType
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SAnimeEpisodeUpdate
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.awaitSuccess
import fr.bluecxt.core.HUB_SEASON_NUMBER
import fr.bluecxt.core.model.VoiceLanguage.VF
import fr.bluecxt.core.source.ConfigurableSource
import fr.bluecxt.core.tmdb.TmdbMetadata
import fr.bluecxt.core.tmdb.fetchTmdbMetadataById
import fr.bluecxt.core.utils.MEMO_KEY_URL
import fr.bluecxt.core.utils.memoOf
import fr.bluecxt.core.utils.memoString
import fr.bluecxt.core.utils.withDefaultHeaders
import okhttp3.Request

private const val TMDB_ID_SOUTHPARK = 2190
private const val TMDB_ID_CREED = 1219926
private const val TMDB_ID_PANDAV = 1190012
private const val TMDB_ID_OBES = 1290938
private const val TMDB_ID_STREAMWAR1 = 974691
private const val TMDB_ID_STREAMWAR2 = 993729
private const val TMDB_ID_POSTCOVID1 = 874299
private const val TMDB_ID_POSTCOVID2 = 874300
private const val TMDB_ID_SOUTHPARKMOVIE = 9473

/** Déclaration JS du nombre d'épisodes par saison, lue sur la page d'accueil. */
private val EPISODES_PER_SEASON_REGEX = Regex("""const\s+episodesPerSeason\s*=\s*\[(.*?)\]""")

private data class MediaInfo(
    val title: String,
    val urlSuffix: String,
    val tmdbId: Int,
    val isMovie: Boolean = true,
)

private val mediaList = listOf(
    MediaInfo("South Park", "southpark", TMDB_ID_SOUTHPARK, isMovie = false),
    MediaInfo("Creed", "films/creed.mp4", TMDB_ID_CREED, isMovie = true),
    MediaInfo("Panda Verse", "films/pandav.mp4", TMDB_ID_PANDAV, isMovie = true),
    MediaInfo("The end of Obesity", "films/obes.mp4", TMDB_ID_OBES, isMovie = true),
    MediaInfo("Streaming War P1", "films/streamwar1.mp4", TMDB_ID_STREAMWAR1, isMovie = true),
    MediaInfo("Streaming War P2", "films/streamwar2.mp4", TMDB_ID_STREAMWAR2, isMovie = true),
    MediaInfo("Post Covid P1", "southpark/s24e3.mp4", TMDB_ID_POSTCOVID1, isMovie = true),
    MediaInfo("Post Covid P2", "southpark/s24e4.mp4", TMDB_ID_POSTCOVID2, isMovie = true),
    MediaInfo("South Park le Film", "films/Filmsouthpark.mp4", TMDB_ID_SOUTHPARKMOVIE, isMovie = true),
)

class SouthTV : ConfigurableSource() {
    override val supportsRelatedAnime: Boolean = false

    override val name = "SouthTV"
    override val defaultBaseUrl = "https://southtv.fr"
    override val supportedServers = listOf("SouthTV")
    override val forceShowQualityPreference = false
    override val forceShowVoicesPreference = false
    override val supportedVoices = setOf(VF)

    override val lang = "fr"
    override val supportsLatest = false

// ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = AnimesPage(getAnimeList(), false)

    private suspend fun getAnimeList(): List<SAnime> = mediaList.map { media ->
        val meta = fetchTmdbMetadataById(media.tmdbId, if (media.isMovie) "movie" else "tv")

        SAnime.create().apply {
            title = media.title
            url = media.urlSuffix
            status = if (media.isMovie) SAnime.COMPLETED else SAnime.ONGOING
            thumbnail_url = meta?.seasonPosterUrl ?: meta?.mainPosterUrl
        }
    }

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val filtered = getAnimeList().filter { it.title.contains(query, ignoreCase = true) }
        return AnimesPage(filtered, false)
    }

    // =========================== Anime Details ============================

    /**
     * Rafraîchit les métadonnées d'une fiche depuis TMDB.
     *
     * @param anime fiche à rafraîchir.
     */
    override suspend fun getAnimeDetails(anime: SAnime): SAnime {
        val info = getTmdbID(anime.url) ?: return anime
        val seasonNumber = anime.url.substringAfter("#s=").toIntOrNull()
        val meta = loadTmdb(info, tmdbSeasonForDetails(seasonNumber)) ?: return anime
        return refreshDetails(anime, seasonNumber, info.first, meta)
    }

    /**
     * Applique à une fiche les métadonnées TMDB d'une saison d'ores et déjà chargée.
     *
     * Séparé de [getAnimeDetails] pour que [getAnimeEpisodeUpdate] réutilise la lecture TMDB faite
     * pour les épisodes au lieu de la refaire.
     *
     * @param anime fiche à mettre à jour sur place.
     * @param seasonNumber saison désignée par l'URL (`#s=`), ou `null`.
     * @param type type TMDB de l'œuvre (`tv` ou `movie`), ou `null` quand l'URL est inconnue.
     * @param meta métadonnées de la saison lue, ou `null` quand TMDB ne renvoie rien.
     */
    private fun refreshDetails(anime: SAnime, seasonNumber: Int?, type: String?, meta: TmdbMetadata?): SAnime {
        if (type == null || meta == null) return anime

        if (seasonNumber != null) {
            anime.title = "${anime.title} Saison $seasonNumber"
        }

        anime.author = meta.author
        anime.artist = meta.artist
        anime.genre = meta.genre
        anime.status = meta.status
        anime.thumbnail_url = meta.seasonPosterUrl ?: meta.mainPosterUrl ?: anime.thumbnail_url

        anime.description = buildString {
            if (meta.releaseDate != null) append("Date de sortie : ${meta.releaseDate}\n\n")
            append(meta.summary ?: "")
        }
        anime.fetch_type = if (type == "tv" && anime.url == "southpark") FetchType.Seasons else FetchType.Episodes

        return anime
    }

    // ============================== Episodes ==============================

    override suspend fun getSeasonList(anime: SAnime): List<SAnime> = fetchEpisodesPerSeason().mapIndexed { index, media ->
        val seasonIndex = index + 1
        val (type, id) = getTmdbID(anime.url) ?: Pair("", 0)
        val meta = fetchTmdbMetadataById(id, type, seasonIndex)

        SAnime.create().apply {
            title = anime.title + " Saison $seasonIndex"
            season_number = HUB_SEASON_NUMBER // seasonIndex.toDouble()
            url = anime.url + "#s=$seasonIndex"
            thumbnail_url = meta?.seasonPosterUrl ?: meta?.mainPosterUrl ?: anime.thumbnail_url
        }
    }

    /**
     * Liste les épisodes d'une fiche.
     *
     * @param anime fiche dont on veut les épisodes.
     */
    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
        val seasonNumber = anime.url.substringAfter("#s=").toIntOrNull()
        val info = getTmdbID(anime.url)
        val meta = loadTmdb(info, tmdbSeasonForEpisodes(info?.first, seasonNumber))
        return buildEpisodes(anime, seasonNumber, meta)
    }

    /**
     * Rafraîchissement combiné des détails et des épisodes (API v17).
     *
     * Les deux moitiés lisent le même enregistrement TMDB : il n'est demandé qu'une seule fois,
     * puis partagé par [refreshDetails] et [buildEpisodes]. Le nombre d'épisodes vient en plus de
     * la page d'accueil, et n'est lu que si [fetchEpisodes] est vrai. Les drapeaux sont respectés
     * strictement :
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

        val info = getTmdbID(anime.url)
        val seasonNumber = anime.url.substringAfter("#s=").toIntOrNull()
        val detailsSeason = tmdbSeasonForDetails(seasonNumber)
        val episodesSeason = tmdbSeasonForEpisodes(info?.first, seasonNumber)

        // One TMDB read serves both halves; they only diverge for a movie URL that carries a
        // season suffix, which the details honour and the episode list ignores.
        val episodesMeta = if (fetchEpisodes) loadTmdb(info, episodesSeason) else null
        val detailsMeta = when {
            !fetchDetails -> null
            fetchEpisodes && detailsSeason == episodesSeason -> episodesMeta
            else -> loadTmdb(info, detailsSeason)
        }

        val updatedAnime = if (fetchDetails) refreshDetails(anime, seasonNumber, info?.first, detailsMeta) else anime
        if (!fetchEpisodes) return SAnimeEpisodeUpdate(updatedAnime, episodes)
        return SAnimeEpisodeUpdate(updatedAnime, buildEpisodes(updatedAnime, seasonNumber, episodesMeta))
    }

    /**
     * Construit la liste d'épisodes d'une fiche.
     *
     * Séparé de [getEpisodeList] pour que [getAnimeEpisodeUpdate] réutilise les métadonnées TMDB
     * partagées avec les détails.
     *
     * @param anime fiche dont on veut les épisodes.
     * @param seasonNumber saison désignée par l'URL (`#s=`), ou `null`.
     * @param meta métadonnées TMDB de la saison, ou `null`.
     */
    private suspend fun buildEpisodes(anime: SAnime, seasonNumber: Int?, meta: TmdbMetadata?): List<SEpisode> {
        val episodesPerSeason = fetchEpisodesPerSeason()
        val count = if (seasonNumber != null) {
            episodesPerSeason.getOrNull(seasonNumber - 1) ?: 0
        } else {
            1
        }

        return List(count) { index ->
            createEpisode(anime.url, seasonNumber ?: 1, index + 1, meta)
        }.asReversed()
    }

    /**
     * Saison TMDB lue par [getAnimeDetails] : celle de l'URL, ou la première.
     *
     * @param seasonNumber saison désignée par l'URL (`#s=`), ou `null`.
     */
    private fun tmdbSeasonForDetails(seasonNumber: Int?): Int = seasonNumber ?: 1

    /**
     * Saison TMDB lue par [getEpisodeList] : une œuvre qui n'est pas une série n'en a qu'une.
     *
     * @param type type TMDB de l'œuvre, ou `null` quand l'URL est inconnue.
     * @param seasonNumber saison désignée par l'URL (`#s=`), ou `null`.
     */
    private fun tmdbSeasonForEpisodes(type: String?, seasonNumber: Int?): Int = if (type == "tv") tmdbSeasonForDetails(seasonNumber) else 1

    /**
     * Lit les métadonnées TMDB d'une saison.
     *
     * @param info type et identifiant TMDB, ou `null` quand l'URL n'est pas reconnue.
     * @param season saison demandée.
     */
    private suspend fun loadTmdb(info: Pair<String, Int>?, season: Int): TmdbMetadata? = info?.let { fetchTmdbMetadataById(it.second, it.first, season) }

    private fun createEpisode(animeUrl: String, seasonNumber: Int, episodeNumber: Int, meta: TmdbMetadata?): SEpisode {
        val (title, thumb, summary) = meta?.episodeSummaries?.get(episodeNumber) ?: Triple(null, null, null)

        return SEpisode.create().apply {
            episode_number = episodeNumber.toFloat()
            name = buildEpisodeName(seasonNumber, episodeNumber, title)
            url = buildEpisodeUrl(animeUrl, seasonNumber, episodeNumber)
            preview_url = thumb
            this.summary = summary
        }
    }

    private fun buildEpisodeName(seasonNumber: Int, episodeNumber: Int, title: String?): String = buildString {
        if (seasonNumber > 1) append("[S$seasonNumber]")
        append("Episode $episodeNumber")
        if (title != null) append(" - $title")
    }

    private fun buildEpisodeUrl(animeUrl: String, seasonNumber: Int, episodeNumber: Int): String = buildString {
        val url = animeUrl.substringBefore("#")
        if (url.contains("/")) {
            append(url)
        } else {
            append(url)
            append("/")
            append("s$seasonNumber")
            append("e$episodeNumber")
            append(".mp4")
        }
    }

    private suspend fun fetchEpisodesPerSeason(): List<Int> {
        val request = Request.Builder().url(baseUrl).headers(headers).build()
        val body = client.newCall(request).awaitSuccess().body.string()
        return EPISODES_PER_SEASON_REGEX.find(body)?.groupValues?.get(1)
            ?.split(",")
            ?.mapNotNull { it.trim().toIntOrNull() }
            ?: emptyList()
    }

    // ============================ Video Links =============================

    override suspend fun getHosterList(episode: SEpisode): List<Hoster> = listOf(Hoster(hosterName = "SouthTV", memo = memoOf(MEMO_KEY_URL, episode.url)))

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val url = hoster.memo.memoString(MEMO_KEY_URL)
        if (url.isEmpty()) return emptyList()
        val videoUrl = "$baseUrl/$url"
        return listOf(Video(videoUrl = videoUrl, videoTitle = "SouthTV").withDefaultHeaders(baseUrl))
    }

    // ============================ Utils =============================

    private fun getTmdbID(url: String): Pair<String, Int>? {
        val media = mediaList.find { url.contains(it.urlSuffix) } ?: return null

        return (if (media.isMovie) "movie" else "tv") to media.tmdbId
    }
}
