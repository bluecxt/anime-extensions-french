// Copyright bluecxt
// SPDX-License-Identifier: Apache-2.0
package fr.bluecxt.core.extractors

import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.POST
import eu.kanade.tachiyomi.network.awaitSuccess
import fr.bluecxt.core.model.ExtractedSource
import fr.bluecxt.core.model.ExtractionException
import fr.bluecxt.core.utils.awaitSuccessOrUnavailable
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.OkHttpClient

/** Racine du lecteur VK. */
private const val VK_URL = "https://vk.com"

/** Endpoint qui échange le jeton invité contre les flux de la vidéo. */
private const val VK_API_URL = "https://api.vk.com/method/video.getEmbed?v=5.293"

/** Jeton invité présent dans la page d'embed. */
private val VK_TOKEN_REGEX = Regex(""""access_token":"([^"]+)"""")

/** `hash` optionnel d'une vidéo non publique, recopié tel quel dans l'appel API. */
private val VK_HASH_REGEX = Regex("""[?&]hash=(\w+)""")

/** Formes d'URL d'un lecteur VK : `video_ext.php` et `/video-1_2`. */
private val VK_VIDEO_ID_REGEXES = listOf(
    Regex("""[?&]oid=(-?\d+)[^&]*&id=(\d+)"""),
    Regex("""(?:video|clip)(-?\d+)_(\d+)"""),
)

/** Qualité d'un flux, lue dans les clés `mp4_720` de la réponse. */
private val VK_STREAM_QUALITY_REGEX = Regex("""^mp4_(\d+)$""")

/** Json de la réponse : elle porte des champs que le modèle ignore. */
private val vkJson = Json { ignoreUnknownKeys = true }

/**
 * Résout un lecteur VK (`vk.com/video_ext.php` ou `vk.com/video-…`) en sources jouables.
 *
 * La page d'embed ne contient plus les URLs des flux : elle porte un jeton invité, que
 * `video.getEmbed` échange contre les `mp4_*` de la vidéo. C'est le chemin du lecteur VK
 * lui-même, et le seul qui rende encore les flux sur les pages servies aux extensions.
 *
 * Portage de `aniyomi.lib.vkextractor` de `yuzono/anime-extensions`.
 *
 * @param client client HTTP de la source.
 * @param headers en-têtes de la source : seul l'agent utilisateur en est repris.
 */
class VkExtractor(private val client: OkHttpClient, headers: Headers) {

    /** Seul l'agent utilisateur est repris de la source : ses autres en-têtes visent son site. */
    private val vkHeaders = Headers.Builder()
        .add("Accept", "*/*")
        .add("Origin", VK_URL)
        .add("Referer", "$VK_URL/")
        .apply { headers["User-Agent"]?.let { add("User-Agent", it) } }
        .build()

    /**
     * Résout un lecteur VK en sources extraites.
     *
     * @param url URL du lecteur, avec ou sans `hash`.
     * @return une source par qualité `mp4` disponible, de la meilleure à la moins bonne.
     * @throws ExtractionException quand VK refuse la vidéo (privée, supprimée…) ou ne rend aucun flux.
     */
    suspend fun videosFromUrl(url: String): List<ExtractedSource> {
        val match = VK_VIDEO_ID_REGEXES.firstNotNullOfOrNull { it.find(url) }
            ?: extractionFailure("Vk: no video id in $url")
        val ownerId = match.groupValues[1]
        val videoId = match.groupValues[2]
        val hash = VK_HASH_REGEX.find(url)?.groupValues?.get(1)

        val embedUrl = buildString {
            append("$VK_URL/video_ext.php?oid=$ownerId&id=$videoId")
            if (hash != null) append("&hash=$hash")
        }
        val embed = client.newCall(GET(embedUrl, vkHeaders)).awaitSuccessOrUnavailable(embedUrl)
        val token = VK_TOKEN_REGEX.find(embed.use { it.body.string() })?.groupValues?.get(1)
            ?: extractionFailure("Vk: guest token not found")

        // Le CDN ne sert que la sorte de navigateur qui a demandé les flux : on reprend l'agent
        // utilisateur réellement envoyé, même quand la source n'en pose pas elle-même.
        val streamHeaders = vkHeaders.newBuilder()
            .apply { embed.request.header("User-Agent")?.let { set("User-Agent", it) } }
            .build()

        val body = FormBody.Builder()
            .add("owner_id", ownerId)
            .add("video_id", videoId)
            .add("access_token", token)
            .apply { if (hash != null) add("hash", hash) }
            .build()
        val result = client.newCall(POST(VK_API_URL, streamHeaders, body))
            .awaitSuccess()
            .use { vkJson.decodeFromString<VkEmbedResponse>(it.body.string()) }

        result.error?.let { extractionFailure("Vk: ${it.message}") }
        val streams = result.response?.video?.mp4Streams().orEmpty()
        if (streams.isEmpty()) extractionFailure("Vk: no video URL in response")

        return streams.map { (quality, videoUrl) ->
            ExtractedSource(url = videoUrl, quality = "${quality}p", headers = streamHeaders)
        }
    }

    private fun extractionFailure(message: String): Nothing = throw ExtractionException(message)
}

/** Réponse de `video.getEmbed` : la vidéo ou l'erreur VK. */
@Serializable
internal class VkEmbedResponse(
    val response: VkEmbedResult? = null,
    val error: VkApiError? = null,
)

/** Échec renvoyé par VK quand la vidéo est privée, supprimée ou bloquée. */
@Serializable
internal class VkApiError(
    @SerialName("error_msg") val message: String,
)

/** Enveloppe `response` de l'API. */
@Serializable
internal class VkEmbedResult(
    val video: VkEmbedVideo? = null,
)

/** Vidéo telle que l'API la décrit, dont les flux `mp4_*`. */
@Serializable
internal class VkEmbedVideo(
    val files: JsonObject? = null,
) {
    /**
     * Flux `mp4` par qualité, du meilleur au moins bon.
     *
     * Les autres clés (`hls`, `dash_sep`, `failover_host`) sont ignorées : l'application lit
     * directement les `mp4_*`.
     */
    fun mp4Streams(): List<Pair<Int, String>> = files.orEmpty()
        .mapNotNull { (key, value) ->
            val quality = VK_STREAM_QUALITY_REGEX.matchEntire(key)
                ?.groupValues
                ?.get(1)
                ?.toIntOrNull()
                ?: return@mapNotNull null
            val videoUrl = (value as? JsonPrimitive)?.contentOrNull
                ?.takeIf { it.startsWith("http") }
                ?: return@mapNotNull null
            quality to videoUrl
        }
        .sortedByDescending { it.first }
}
