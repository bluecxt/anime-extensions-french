// Copyright bluecxt
// SPDX-License-Identifier: Apache-2.0
package eu.kanade.tachiyomi.animeextension.fr.movix

import eu.kanade.tachiyomi.animeextension.fr.movix.dto.CpasmalRes
import eu.kanade.tachiyomi.animeextension.fr.movix.dto.MovixDramaResponse
import eu.kanade.tachiyomi.animeextension.fr.movix.dto.MovixFstreamResponse
import eu.kanade.tachiyomi.animeextension.fr.movix.dto.MovixImdbResponse
import eu.kanade.tachiyomi.animeextension.fr.movix.dto.MovixMovieLinksResponse
import eu.kanade.tachiyomi.animeextension.fr.movix.dto.MovixPurstreamResponse
import eu.kanade.tachiyomi.animeextension.fr.movix.dto.MovixTmdbResponse
import eu.kanade.tachiyomi.animeextension.fr.movix.dto.MovixTvLinksResponse
import eu.kanade.tachiyomi.animeextension.fr.movix.dto.MovixWiflixResponse
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SAnimeEpisodeUpdate
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.awaitSuccess
import fr.bluecxt.core.model.VoiceLanguage.VA
import fr.bluecxt.core.model.VoiceLanguage.VCN
import fr.bluecxt.core.model.VoiceLanguage.VF
import fr.bluecxt.core.model.VoiceLanguage.VOSTFR
import fr.bluecxt.core.preference.CommonPreferences
import fr.bluecxt.core.source.ConfigurableSource
import fr.bluecxt.core.utils.addClientHints
import fr.bluecxt.core.utils.memoOf
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import uy.kohesive.injekt.injectLazy

/** Clé `memo` du chemin d'API à interroger. */
internal const val MEMO_KEY_API_PATH = "apiPath"

/** Clé `memo` du type de média (`movie` ou `tv`). */
internal const val MEMO_KEY_TYPE = "type"

/** Clé `memo` de l'identifiant TMDB. */
internal const val MEMO_KEY_TMDB_ID = "tmdbId"

/** Clé `memo` de la saison demandée, vide hors série. */
internal const val MEMO_KEY_SEASON = "season"

/** Clé `memo` de l'épisode demandé, vide hors série. */
internal const val MEMO_KEY_EPISODE = "episode"

/** Clé `memo` de la liste de lecteurs natifs d'une fiche. */
internal const val MEMO_KEY_PLAYERS = "players"

/** Clé `memo` de la langue d'un hoster natif. */
internal const val MEMO_KEY_LANG = "lang"

private val MOVIX_REDIRECT_REGEX = Regex("""La seule adresse active de Movix est <a href="(https://[^"]+)"""")

abstract class BaseMovix(override val name: String) : ConfigurableSource() {
    override val defaultBaseUrl = "https://movix.dog"
    override val lang = "fr"
    override val supportsLatest = true
    override val json: Json by injectLazy()

    // Default servers from Movix
    override val supportedServers = listOf(
        "Sibnet", "Sendvid", "Vidmoly", "Filemoon", "Dood", "Streamtape",
        "Vidoza", "Voe", "Minochinos", "Embed4me", "Lulu", "Uqload",
        "Okru", "Mymail", "Vidara", "Streamix",
    )
    override val defaultServer = "Vidmoly"
    override val supportedVoices = setOf(VOSTFR, VF, VA, VCN)

    protected var dynamicBaseUrl: String? = null

    override val baseUrl: String
        get() {
            val prefUrl = preferences.getString(CommonPreferences.PREF_URL_KEY, null)?.ifEmpty { null } ?: ""
            if (prefUrl.isNotEmpty() && prefUrl != "https://movix.online") {
                dynamicBaseUrl = prefUrl
                return prefUrl
            }
            dynamicBaseUrl?.let { return it }
            return fetchAndSaveRealUrl()
        }

    override val baseUrlSummary: String
        get() = "Laissez vide pour trouver automatiquement le domaine actif via movix.online. Actuel: $baseUrl"

    private fun fetchAndSaveRealUrl(): String = try {
        val html = client.newCall(GET("https://movix.online/")).execute().use { it.body.string() }
        val match = MOVIX_REDIRECT_REGEX.find(html)
        if (match != null) {
            val domain = match.groupValues[1].removeSuffix("/")
            preferences.edit().putString(CommonPreferences.PREF_URL_KEY, domain).apply()
            dynamicBaseUrl = domain
            domain
        } else {
            defaultBaseUrl
        }
    } catch (_: Exception) {
        defaultBaseUrl
    }

    protected val domain: String
        get() = baseUrl.toHttpUrl().host

    protected val apiUrl: String
        get() = "https://api.$domain"

    protected val apiHeaders
        get() = headersBuilder()
            .set("Referer", "$baseUrl/")
            .removeAll("Origin")
            .addClientHints()
            .build()

    companion object {
        const val PREFIX_SEARCH = "id:"
    }

    /**
     * Ressource partagée par un rafraîchissement combiné des détails et des épisodes (API v17).
     *
     * Une session est ouverte quand au moins un des deux drapeaux est vrai. Elle charge
     * paresseusement ce que les deux moitiés lisent en commun (document TMDB, entrée de cache) et
     * le sert sans le relire. Les deux sources concrètes ne codent que ce chargement et
     * l'application des champs ; toute la logique de drapeaux vit dans [getAnimeEpisodeUpdate].
     */
    protected abstract class UpdateSession {
        /**
         * Applique à [anime] les métadonnées de la fiche.
         *
         * @param anime fiche à mettre à jour sur place.
         */
        abstract suspend fun refreshDetails(anime: SAnime): SAnime

        /**
         * Construit la liste d'épisodes de [anime] depuis la ressource déjà chargée.
         *
         * @param anime fiche dont on veut les épisodes.
         */
        abstract suspend fun readEpisodes(anime: SAnime): List<SEpisode>
    }

    /**
     * Ouvre la session de rafraîchissement de [anime].
     *
     * @param anime fiche dont les détails et les épisodes peuvent être demandés.
     */
    protected abstract fun openUpdateSession(anime: SAnime): UpdateSession

    /**
     * Rafraîchit les métadonnées d'une fiche depuis sa ressource (API v17).
     *
     * Passe par [openUpdateSession] : le même chemin que [getAnimeEpisodeUpdate], donc une seule
     * définition de la lecture pour les deux points d'entrée.
     *
     * @param anime fiche à rafraîchir.
     */
    override suspend fun getAnimeDetails(anime: SAnime): SAnime = openUpdateSession(anime).refreshDetails(anime)

    /**
     * Liste les épisodes d'une fiche depuis sa ressource (API v17).
     *
     * Passe par [openUpdateSession] : le même chemin que [getAnimeEpisodeUpdate].
     *
     * @param anime fiche dont on veut les épisodes.
     */
    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> = openUpdateSession(anime).readEpisodes(anime)

    /**
     * Rafraîchissement combiné des détails et des épisodes (API v17).
     *
     * Les drapeaux sont respectés strictement :
     *  - les deux à `false` : les arguments sont renvoyés tels quels, sans ouvrir de session ;
     *  - [fetchDetails] à `false` : l'objet fourni est renvoyé intact ;
     *  - [fetchEpisodes] à `false` : la liste fournie est renvoyée telle quelle.
     *
     * La session est ouverte une seule fois : sa ressource commune n'est donc chargée qu'une fois,
     * et zéro fois quand les deux drapeaux sont faux.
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

        val session = openUpdateSession(anime)
        val updatedAnime = if (fetchDetails) session.refreshDetails(anime) else anime
        if (!fetchEpisodes) return SAnimeEpisodeUpdate(updatedAnime, episodes)
        return SAnimeEpisodeUpdate(updatedAnime, session.readEpisodes(updatedAnime))
    }

    /**
     * Construit un hoster Movix.
     *
     * Le `memo` porte le chemin d'API et le contexte de lecture (type, TMDB, saison, épisode) :
     * c'est tout ce que [getVideoList] a besoin de savoir, sans re-découper une chaîne.
     *
     * @param name nom affiché du hoster.
     * @param apiPath chemin relatif de l'API à interroger.
     * @param type `movie` ou `tv`.
     * @param tmdbId identifiant TMDB du média.
     * @param season saison demandée, `null` hors série.
     * @param ep épisode demandé, `null` hors série.
     */
    private fun movixHoster(name: String, apiPath: String, type: String, tmdbId: String, season: String?, ep: String?): Hoster = Hoster(
        hosterName = name,
        memo = memoOf(
            MEMO_KEY_API_PATH to JsonPrimitive(apiPath),
            MEMO_KEY_TYPE to JsonPrimitive(type),
            MEMO_KEY_TMDB_ID to JsonPrimitive(tmdbId),
            MEMO_KEY_SEASON to JsonPrimitive(season.orEmpty()),
            MEMO_KEY_EPISODE to JsonPrimitive(ep.orEmpty()),
        ),
    )

    protected fun buildMovixHosters(
        type: String,
        tmdbId: String,
        season: String?,
        ep: String?,
    ): List<Hoster> {
        val query = if (type == "tv" && season != null && ep != null) "?season=$season&episode=$ep" else ""
        return buildList {
            add(movixHoster("Movix", "links/$type/$tmdbId$query", type, tmdbId, season, ep))
            add(movixHoster("MovixTmdb", "tmdb/$type/$tmdbId$query", type, tmdbId, season, ep))
            add(movixHoster("IMDB", "imdb/$type/$tmdbId", type, tmdbId, season, ep))
            if (type == "movie") {
                add(movixHoster("FStream", "fstream/$type/$tmdbId", type, tmdbId, season, ep))
                add(movixHoster("Wiflix", "wiflix/$type/$tmdbId", type, tmdbId, season, ep))
                add(movixHoster("Cpasmal", "cpasmal/$type/$tmdbId", type, tmdbId, season, ep))
            } else {
                add(movixHoster("FStream", "fstream/$type/$tmdbId/season/$season", type, tmdbId, season, ep))
                add(movixHoster("Wiflix", "wiflix/$type/$tmdbId/$season", type, tmdbId, season, ep))
                add(movixHoster("Cpasmal", "cpasmal/$type/$tmdbId/$season/$ep", type, tmdbId, season, ep))
                add(movixHoster("Drama", "drama/$type/$tmdbId$query", type, tmdbId, season, ep))
            }
            add(
                movixHoster(
                    "Purstream",
                    if (type == "movie") "purstream/movie/$tmdbId/stream" else "purstream/tv/$tmdbId/stream$query",
                    type,
                    tmdbId,
                    season,
                    ep,
                ),
            )
        }
    }

    protected suspend fun fetchApiResponse(targetUrl: String): String? {
        val res = client.newCall(
            Request.Builder()
                .url(targetUrl)
                .headers(apiHeaders)
                .build(),
        ).awaitSuccess()

        val location = res.header("location")
        if (res.isRedirect && !location.isNullOrBlank()) {
            res.close()
            return client.newCall(
                Request.Builder().url(location).headers(apiHeaders).build(),
            ).awaitSuccess().use { it.body.string() }
        }

        return res.use { it.body.string() }
    }

    protected fun isValidResponse(response: String): Boolean {
        val lower = response.lowercase()
        return listOf("success", "player_links", "iframe_src", "series", "sources", "players", "links", "purstream_id", "wiflix")
            .any { lower.contains(it) }
    }

    protected fun extractLinks(brand: String, response: String, type: String, episode: String?): List<String> {
        val links = mutableListOf<String>()
        val fixedResponse = response.replace("\"players\":", "\"links\":")

        when (brand) {
            "Movix" -> extractMovixLinks(response, type, links)

            "MovixTmdb" -> extractMovixTmdbLinks(response, links)

            "IMDB" -> extractImdbLinks(response, episode, links)

            "FStream" -> extractFstreamLinks(fixedResponse, type, episode, links)

            "Wiflix" -> extractWiflixLinks(response, type, episode, links)

            "Cpasmal" -> json.decodeFromString<CpasmalRes>(fixedResponse).links?.values?.flatten()?.forEach { it.url?.let(links::add) }

            "Drama" -> json.decodeFromString<MovixDramaResponse>(response).data?.forEach { it.link?.let(links::add) }

            "Purstream" -> json.decodeFromString<MovixPurstreamResponse>(response).sources?.forEach { source ->
                source.url?.takeIf { it.isNotBlank() }?.let(links::add)
            }
        }

        return links.distinct()
    }

    private fun extractMovixLinks(response: String, type: String, links: MutableList<String>) {
        if (type == "movie") {
            json.decodeFromString<MovixMovieLinksResponse>(response).data?.links?.let(links::addAll)
        } else {
            json.decodeFromString<MovixTvLinksResponse>(response).data?.forEach { data ->
                data.links?.let(links::addAll)
            }
        }
    }

    private fun extractMovixTmdbLinks(response: String, links: MutableList<String>) {
        val res = json.decodeFromString<MovixTmdbResponse>(response)
        res.playerLinks?.forEach { it.decodedUrl?.let(links::add) }
        res.currentEpisode?.playerLinks?.forEach { it.decodedUrl?.let(links::add) }
        res.iframeSrc?.let(links::add)
        res.currentEpisode?.iframeSrc?.let(links::add)
    }

    private fun extractImdbLinks(response: String, episode: String?, links: MutableList<String>) {
        val seriesList = json.decodeFromString<MovixImdbResponse>(response).series ?: return
        for (series in seriesList) {
            val episodes = series.seasons.orEmpty().flatMap { it.episodes.orEmpty() }
            for (ep in episodes) {
                val matches = episode == null || ep.number == episode || ep.number?.toIntOrNull() == episode.toIntOrNull()
                if (!matches) continue
                for (version in ep.versions?.values.orEmpty()) {
                    version.players.orEmpty().mapNotNull { it.link }.forEach(links::add)
                }
            }
        }
    }

    private fun extractFstreamLinks(fixedResponse: String, type: String, episode: String?, links: MutableList<String>) {
        val res = json.decodeFromString<MovixFstreamResponse>(fixedResponse)
        if (type == "movie") {
            res.links?.values?.flatten()?.forEach { it.url?.let(links::add) }
        } else {
            val target = res.episodes?.entries?.find {
                it.key == episode || it.key.toIntOrNull() == episode?.toIntOrNull()
            }?.value
            target?.languages?.values?.flatten()?.forEach { it.url?.let(links::add) }
        }
    }

    private fun extractWiflixLinks(response: String, type: String, episode: String?, links: MutableList<String>) {
        val res = json.decodeFromString<MovixWiflixResponse>(response)
        if (type == "movie") {
            res.movie?.values?.flatten()?.forEach { it.url?.let(links::add) }
        } else {
            val epData = res.episodes?.entries?.find {
                it.key == episode || it.key.toIntOrNull() == episode?.toIntOrNull()
            }?.value
            epData?.vf?.forEach { it.url?.let(links::add) }
            epData?.vostfr?.forEach { it.url?.let(links::add) }
        }
    }
}
