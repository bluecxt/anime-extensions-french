// Copyright bluecxt
// SPDX-License-Identifier: Apache-2.0
package fr.bluecxt.core.extractors

import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.network.GET
import fr.bluecxt.core.model.ExtractedSource
import fr.bluecxt.core.model.ExtractionException
import fr.bluecxt.core.utils.awaitSuccessOrUnavailable
import fr.bluecxt.core.utils.unpacker.autoUnpacker
import fr.bluecxt.core.utils.video.PlaylistUtils
import fr.bluecxt.core.utils.video.VideoThumbnails
import keiyoushi.utils.UrlUtils
import keiyoushi.utils.parallelCatchingFlatMap
import keiyoushi.utils.useAsJsoup
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient

/**
 * Fabrique centralisée des échecs d'extraction, pour limiter le nombre de `throw` par fonction.
 */
private fun extractionFailure(message: String): Nothing = throw ExtractionException(message)

class MinochinosExtractor(private val client: OkHttpClient) {

    private val playlistUtils by lazy { PlaylistUtils(client) }
    private val json = Json {
        isLenient = true
        ignoreUnknownKeys = true
    }

    suspend fun videosFromUrl(url: String): List<ExtractedSource> {
        val response = client.newCall(GET(url)).awaitSuccessOrUnavailable(url)
        val document = response.useAsJsoup()

        val script = document.select("script").find {
            it.html().contains("eval(function(p,a,c,k,e,d)")
        }?.html() ?: extractionFailure("MinoChinos: Could not find packed script")

        val unpacked = autoUnpacker(script) ?: extractionFailure("MinoChinos: Could not unpack script")

        // Extract links from the unpacked script
        // var links={"hls3":"...","hls4":"...","hls2":"..."};
        val linksJson = unpacked.substringAfter("var links=", "").substringBefore(";", "")
        if (linksJson.isEmpty()) extractionFailure("MinoChinos: Could not find links in unpacked script")

        val videoEntries = linkRegex.findAll(linksJson).map {
            it.groupValues[1] to it.groupValues[2]
        }.filter { (key, _) -> key == "hls3" }.toList()

        if (videoEntries.isEmpty()) extractionFailure("MinoChinos: No hls3 links found in script")

        val subtitleList = extractSubtitles(unpacked, url)
        val thumbnails = VideoThumbnails.hintFromJwTracks(unpacked, url)

        val result = videoEntries.parallelCatchingFlatMap { (key, videoUrl) ->
            val fixedUrl = if (videoUrl.startsWith("/")) {
                val urlObj = url.toHttpUrl()
                "${urlObj.scheme}://${urlObj.host}$videoUrl"
            } else {
                videoUrl
            }

            playlistUtils.extractFromHls(
                fixedUrl,
                referer = url,
                subtitleList = subtitleList,
            ).onEach { it.thumbnails = it.thumbnails ?: thumbnails }
        }

        if (result.isEmpty()) extractionFailure("MinoChinos: Failed to extract any videos from links")

        return result
    }

    private fun extractSubtitles(script: String, baseUrl: String): List<Track> = try {
        val subtitleStr = script
            .substringAfter("tracks")
            .substringAfter("[")
            .substringBefore("]")
        json.decodeFromString<List<TrackDto>>("[$subtitleStr]")
            .filter { it.kind.equals("captions", true) }
            .mapNotNull {
                UrlUtils.fixUrl(it.file, baseUrl)?.let { url ->
                    Track(url, it.label ?: "")
                }
            }
    } catch (_: SerializationException) {
        emptyList()
    }

    @Serializable
    private data class TrackDto(
        val file: String,
        val kind: String,
        val label: String? = null,
    )

    companion object {
        private val linkRegex = Regex(""""(hls\d?)"\s*:\s*"([^"]+)"""")
    }
}
