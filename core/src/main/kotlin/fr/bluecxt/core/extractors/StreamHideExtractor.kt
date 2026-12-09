// Copyright bluecxt
// SPDX-License-Identifier: Apache-2.0
package fr.bluecxt.core.extractors

import android.util.Log
import eu.kanade.tachiyomi.network.GET
import fr.bluecxt.core.model.ExtractedSource
import fr.bluecxt.core.utils.awaitSuccessOrUnavailable
import fr.bluecxt.core.utils.unpacker.autoUnpacker
import fr.bluecxt.core.utils.video.PlaylistUtils
import fr.bluecxt.core.utils.video.VideoThumbnails
import keiyoushi.utils.useAsJsoup
import okhttp3.Headers
import okhttp3.OkHttpClient

class StreamHideExtractor(private val client: OkHttpClient, private val headers: Headers) {
    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

    suspend fun videosFromUrl(url: String): List<ExtractedSource> = runCatching {
        val embedUrl = getEmbedUrl(url)
        val response = client.newCall(GET(embedUrl, headers)).awaitSuccessOrUnavailable(embedUrl)
        val doc = response.useAsJsoup()
        val scriptBody = doc.selectFirst("script:containsData(m3u8)")?.data()
            ?.let { script ->
                if (script.contains("eval(function(p,a,c")) {
                    autoUnpacker(script)
                } else {
                    script
                }
            }
        val masterUrl = scriptBody
            ?.substringAfter("source", "")
            ?.substringAfter("file:\"", "")
            ?.substringBefore("\"", "")
            ?.takeIf(String::isNotBlank)
            ?: return emptyList()

        Log.d("StreamHideExtractor", "Playlist URL: $masterUrl")
        val thumbnails = scriptBody?.let { VideoThumbnails.hintFromJwTracks(it, url) }
        playlistUtils.extractFromHls(
            playlistUrl = masterUrl,
            referer = url,
            masterHeaders = headers,
            videoHeaders = headers,
        ).onEach { it.thumbnails = it.thumbnails ?: thumbnails }
    }.getOrElse { emptyList() }

    private fun getEmbedUrl(url: String): String = when {
        url.contains("/d/") -> url.replace("/d/", "/v/")
        url.contains("/download/") -> url.replace("/download/", "/v/")
        url.contains("/file/") -> url.replace("/file/", "/v/")
        else -> url.replace("/f/", "/v/")
    }
}
