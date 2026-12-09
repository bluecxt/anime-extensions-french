// Copyright bluecxt
// SPDX-License-Identifier: Apache-2.0
package fr.bluecxt.core.extractors

import eu.kanade.tachiyomi.network.GET
import fr.bluecxt.core.model.ExtractedSource
import fr.bluecxt.core.utils.awaitSuccessOrUnavailable
import fr.bluecxt.core.utils.unpacker.autoUnpacker
import fr.bluecxt.core.utils.video.PlaylistUtils
import fr.bluecxt.core.utils.video.VideoThumbnails
import keiyoushi.utils.useAsJsoup
import okhttp3.OkHttpClient

class UpstreamExtractor(private val client: OkHttpClient) {
    private val playlistUtils by lazy { PlaylistUtils(client) }

    suspend fun videosFromUrl(url: String): List<ExtractedSource> = runCatching {
        val response = client.newCall(GET(url)).awaitSuccessOrUnavailable(url)
        val jsE = response.useAsJsoup().selectFirst("script:containsData(eval)")!!.data()
        val unpacked = autoUnpacker(jsE) ?: return emptyList()
        val masterUrl = unpacked.substringAfter("{file:\"").substringBefore("\"}")
        val thumbnails = VideoThumbnails.hintFromJwTracks(unpacked, url)
        playlistUtils.extractFromHls(masterUrl).onEach { it.thumbnails = it.thumbnails ?: thumbnails }
    }.getOrDefault(emptyList())
}
