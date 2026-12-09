// Copyright bluecxt
// SPDX-License-Identifier: Apache-2.0
package eu.kanade.tachiyomi.animeextension.fr.frenchmanga

import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SAnimeEpisodeUpdate
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.network.await
import eu.kanade.tachiyomi.network.awaitSuccess
import fr.bluecxt.core.model.RateLimitException
import fr.bluecxt.core.source.ConfigurableSource
import fr.bluecxt.core.tmdb.fetchTmdbMetadata
import fr.bluecxt.core.utils.runCatchingCancellable
import keiyoushi.utils.get
import keiyoushi.utils.parallelMapNotNull
import keiyoushi.utils.useAsJsoup
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.Headers
import okhttp3.Request
import uy.kohesive.injekt.injectLazy

private const val TOO_MANY_REQUEST_CODE = 429

/** Numéro de saison porté par un titre (« Saison 2 », « Season 2 »). */
private val SEASON_NUMBER_REGEX = Regex("""(?i)(?:Saison|Season)\s*(\d+)""")

/** Étiquette de version retirée du titre d'affichage (« (VF+VOSTFR) », « (UNCUT) »). */
private val CLEAN_TITLE_REGEX = Regex("(?i)\\s*\\((VF|VOSTFR|VF\\+VOSTFR|VOST|UNCUT)\\)")

open class FrenchManga(
    override val name: String = "French-Manga",
    protected open val prefUrlDefault: String = "https://w16.french-manga.net",
) : ConfigurableSource() {
    override val supportsRelatedAnime: Boolean = false

    override val defaultBaseUrl = prefUrlDefault

    override val lang = "fr"

    override val supportsLatest = true

    override val supportedServers = listOf(
        "Lulu",
        "Voe",
        "Sibnet",
        "Vidmoly",
        "Vidzy",
    )

    override val json: Json by injectLazy()

    @Serializable
    data class AnimeUrl(
        val ids: List<String>,
    )

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .add("Referer", "$baseUrl/")
        .add("Cookie", "skin_name=MGV1")

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val response = client.newCall(GET("$baseUrl/manga-streaming-1/coups-de-cur/page/$page/?m_orderby=views", headers)).awaitSuccess()
        val document = response.useAsJsoup()
        val animes = document.select("div.short").map { element ->
            SAnime.create().apply {
                val link = element.selectFirst("a.short-poster")!!
                val newsId = link.attr("href").substringAfter("newsid=", "").substringBefore("&")
                    .takeIf { it.isNotEmpty() } ?: link.attr("abs:href").substringAfterLast("/").substringBefore("-")

                url = newsId
                title = element.selectFirst(".short-title")!!.text()
                thumbnail_url = link.selectFirst("img")?.attr("abs:src")

                val version = element.selectFirst(".film-version")?.text()?.trim()
                if (!version.isNullOrEmpty()) {
                    title += " ($version)"
                }
            }
        }
        val hasNextPage = document.selectFirst(".pagi-nav a:contains(Suivant), .pagi-nav a:contains(Next)") != null
        return AnimesPage(unifyAnimes(animes), hasNextPage)
    }

    private fun unifyAnimes(animes: List<SAnime>): List<SAnime> = animes.distinctBy { it.url }.groupBy {
        it.title.replace(CLEAN_TITLE_REGEX, "").trim()
    }.map { (title, versions) ->
        val anime = versions.first()
        anime.title = title

        val allVersions = versions.flatMap { v ->
            val vText = CLEAN_TITLE_REGEX.find(v.title)?.groupValues?.get(1) ?: ""
            vText.split("+", "/")
        }.map { it.trim().uppercase() }.distinct().filter { it.isNotEmpty() }

        if (allVersions.isNotEmpty()) {
            anime.title += " (${allVersions.joinToString("+")})"
        }

        val ids = versions.map { it.url }.distinct()
        anime.url = json.encodeToString(AnimeUrl(ids))
        anime
    }

    // =============================== Latest ===============================
    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val response = client.newCall(GET("$baseUrl/manga-streaming/page/$page/", headers)).awaitSuccess()
        val document = response.useAsJsoup()
        val animes = document.select("div.short").map { element ->
            SAnime.create().apply {
                val link = element.selectFirst("a.short-poster")!!
                val newsId = link.attr("href").substringAfter("newsid=", "").substringBefore("&")
                    .takeIf { it.isNotEmpty() } ?: link.attr("abs:href").substringAfterLast("/").substringBefore("-")
                url = newsId
                title = element.selectFirst(".short-title")!!.text()
                thumbnail_url = link.selectFirst("img")?.attr("abs:src")
            }
        }
        val hasNextPage = document.selectFirst(".pagi-nav a:contains(Suivant), .pagi-nav a:contains(Next)") != null
        return AnimesPage(unifyAnimes(animes), hasNextPage)
    }

    // =============================== Search ===============================
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.startsWith(PREFIX_SEARCH)) {
            val id = query.removePrefix(PREFIX_SEARCH)
            val response = client.newCall(GET("$baseUrl/index.php?newsid=$id", headers)).awaitSuccess()
            val document = response.useAsJsoup()
            val anime = SAnime.create().apply {
                title = document.selectFirst("h1")?.text() ?: ""
                url = json.encodeToString(AnimeUrl(listOf(id)))
                thumbnail_url = document.selectFirst(".fposter img")?.attr("abs:src")
            }
            return AnimesPage(listOf(anime).filter(::isValidSearchAnime), false)
        }
        val formBody = okhttp3.FormBody.Builder()
            .add("query", query)
            .add("page", page.toString())
            .build()

        val response = client.newCall(
            Request.Builder()
                .url("$baseUrl/engine/ajax/search.php")
                .post(formBody)
                .headers(headers)
                .addHeader("X-Requested-With", "XMLHttpRequest")
                .build(),
        ).await()

        if (response.code == TOO_MANY_REQUEST_CODE) {
            response.close()
            throw RateLimitException("Trop de requêtes. Veuillez patienter quelques secondes avant de réessayer.")
        }
        if (!response.isSuccessful) {
            val code = response.code
            response.close()
            throw HttpException(code)
        }

        val document = org.jsoup.Jsoup.parse(response.body.string(), baseUrl)
        val animes = document.select("div.search-item").map { element ->
            SAnime.create().apply {
                val onclick = element.attr("onclick")
                val path = onclick.substringAfter("'").substringBefore("'")
                url = path.substringAfterLast("/").substringBefore("-")
                title = element.selectFirst(".search-title")?.text() ?: ""
                thumbnail_url = element.selectFirst(".search-poster img")?.attr("abs:src")
            }
        }
        return AnimesPage(unifyAnimes(animes).filter(::isValidSearchAnime), false)
    }

    private fun isValidSearchAnime(anime: SAnime): Boolean {
        val t = anime.title.trim()
        val u = anime.url.trim()
        if (t.isBlank() || u.isBlank()) return false
        val low = t.lowercase()
        if (low == "unknown" || low == "unknown title" || low == "inconnu") return false
        return true
    }

    // =========================== Anime Details ============================
    override suspend fun getAnimeDetails(anime: SAnime): SAnime {
        val ids = try {
            json.decodeFromString<AnimeUrl>(anime.url).ids
        } catch (_: Exception) {
            listOf(anime.url)
        }
        val response = client.newCall(GET("$baseUrl/index.php?newsid=${ids.first()}", headers)).awaitSuccess()
        val document = response.useAsJsoup()

        anime.artist = document.selectFirst("li:contains(Studio)")?.ownText()?.trim() ?: ""
        anime.author = document.select("li:contains(Director) a").joinToString { it.text().trim() }
        anime.title = document.selectFirst("#s-title")?.text() ?: anime.title
        anime.description = (document.selectFirst(".fdesc")?.text() ?: document.select(".full-story").text()).trim()
        anime.genre = document.select(".genres a, .full-inf li:contains(Genre) a").joinToString { it.text() }
        anime.thumbnail_url = document.selectFirst(".fposter img")?.attr("abs:src") ?: anime.thumbnail_url

        // TMDB Metadata
        val tmdbMetadata = fetchTmdbMetadata(cleanTitle(anime.title))
        tmdbMetadata?.summary?.let { anime.description = it }

        return anime
    }

    // ============================== Episodes ==============================
    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
        val ids = try {
            json.decodeFromString<AnimeUrl>(anime.url).ids
        } catch (_: Exception) {
            listOf(anime.url)
        }

        val tmdbMetadata = fetchTmdbMetadata(cleanTitle(anime.title))
        val sNumMatch = SEASON_NUMBER_REGEX.find(anime.title)
        val sNum = sNumMatch?.groupValues?.get(1)?.toIntOrNull() ?: 1
        val sPrefix = if (sNumMatch != null && sNum > 1) "[S$sNum] " else ""

        val episodesMap = fetchAndMergeEpisodes(ids)

        return episodesMap.map { (epNum, langMap) ->
            val epNumInt = epNum.toIntOrNull() ?: 1
            SEpisode.create().apply {
                episode_number = epNum.toFloatOrNull() ?: 0f
                name = "${sPrefix}Episode $epNum"
                url = buildJsonObject {
                    put("epNum", epNum)
                    put("langs", JsonObject(langMap))
                }.toString()

                scanlator = listOfNotNull(
                    if (langMap.containsKey("vostfr")) "VOSTFR" else null,
                    if (langMap.containsKey("vf")) "VF" else null,
                ).joinToString(", ")

                // TMDB Metadata
                val epMeta = tmdbMetadata?.episodeSummaries?.get(epNumInt)
                preview_url = epMeta?.second
                summary = epMeta?.third
            }
        }.sortedByDescending { it.episode_number }
    }

    /**
     * Rafraîchit détails et épisodes (extensions-lib 17).
     *
     * Les deux moitiés ne partagent aucune lecture : les détails lisent la page HTML
     * `index.php?newsid=…`, alors que les épisodes interrogent TMDB puis l'API AJAX
     * `manga_episodes_api.php`, une requête par identifiant de version. Les appels restent donc
     * séparés, et séquentiels : la liste d'épisodes réutilise le titre que les détails viennent
     * d'écrire, et c'est aussi le comportement de l'enchaînement qu'ils remplacent.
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

        val updatedAnime = if (fetchDetails) getAnimeDetails(anime) else anime
        val updatedEpisodes = if (fetchEpisodes) getEpisodeList(updatedAnime) else episodes
        return SAnimeEpisodeUpdate(updatedAnime, updatedEpisodes)
    }

    @OptIn(ExperimentalSerializationApi::class)
    private suspend fun fetchAndMergeEpisodes(ids: List<String>): Map<String, Map<String, JsonObject>> {
        val responses = ids.parallelMapNotNull { newsId ->
            runCatchingCancellable {
                val ajaxUrl = "$baseUrl/engine/ajax/manga_episodes_api.php?id=$newsId"
                client.get(ajaxUrl, headers).use { res ->
                    val stream = res.body.byteStream()
                    json.decodeFromStream<JsonObject>(stream)
                }
            }.getOrNull()
        }
        val episodesMap = mutableMapOf<String, MutableMap<String, MutableMap<String, JsonElement>>>()
        val targetLangs = arrayOf("vf", "vostfr")

        for (jsonObj in responses) {
            for (lang in targetLangs) {
                val episodes = jsonObj[lang] as? JsonObject ?: continue

                for ((epNum, hosters) in episodes) {
                    val hosterObj = hosters as? JsonObject ?: continue
                    val langMap = episodesMap.getOrPut(epNum) { mutableMapOf() }
                    val targetHosters = langMap.getOrPut(lang) { mutableMapOf() }
                    targetHosters.putAll(hosterObj)
                }
            }
        }
        val finalMap = HashMap<String, Map<String, JsonObject>>(episodesMap.size, 1.0f)
        for ((epNum, langMap) in episodesMap) {
            val finalLangMap = HashMap<String, JsonObject>(langMap.size, 1.0f)
            for ((lang, hostersMap) in langMap) {
                finalLangMap[lang] = JsonObject(hostersMap)
            }
            finalMap[epNum] = finalLangMap
        }

        return finalMap
    }

    // ============================ Video Links =============================
    override suspend fun getHosterList(episode: SEpisode): List<Hoster> {
        val epData = json.parseToJsonElement(episode.url).jsonObject
        val langs = epData["langs"]?.jsonObject ?: return emptyList()

        return langs.map { (langType, langHosters) ->
            val urls = langHosters.jsonObject.values.map { it.jsonPrimitive.content }
            Hoster(
                hosterName = langType.uppercase(),
                hosterUrl = json.encodeToString(urls),
            )
        }
    }

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val playerUrls = json.decodeFromString<List<String>>(hoster.hosterUrl)
        val lang = hoster.hosterName

        return playerUrls.flatMap { playerUrl ->
            extractVideos(playerUrl, lang, supportedServers)
        }
    }

    override fun getAnimeUrl(anime: SAnime): String {
        val ids = try {
            json.decodeFromString<AnimeUrl>(anime.url).ids
        } catch (_: Exception) {
            listOf(anime.url)
        }
        return "$baseUrl/index.php?newsid=${ids.first()}"
    }

    // ============================ Utils =============================

    private fun cleanTitle(title: String): String = title.replace(CLEAN_TITLE_REGEX, "").trim()

    companion object {
        const val PREFIX_SEARCH = "id:"
    }
}
