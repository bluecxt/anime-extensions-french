// Copyright bluecxt
// SPDX-License-Identifier: Apache-2.0
package fr.bluecxt.core.extractors

import eu.kanade.tachiyomi.network.GET
import fr.bluecxt.core.model.ExtractedSource
import fr.bluecxt.core.model.ExtractionException
import fr.bluecxt.core.utils.awaitSuccessOrUnavailable
import fr.bluecxt.core.utils.defaultHeaders
import fr.bluecxt.core.utils.unpacker.autoUnpacker
import fr.bluecxt.core.utils.video.PlaylistUtils
import fr.bluecxt.core.utils.video.VideoThumbnails
import keiyoushi.utils.bodyString
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import java.util.regex.Pattern

// writed using https://github.com/skoruppa/docchi-stremio-addon/blob/main/app/players/lulustream.py

class LuluExtractor(private val client: OkHttpClient) {

    private val playlistUtils by lazy { PlaylistUtils(client) }

    private fun getHeaders(url: String): Headers {
        val parsedUrl = url.toHttpUrl()
        val baseHost = "${parsedUrl.scheme}://${parsedUrl.host}"
        return defaultHeaders(
            referer = "$baseHost/",
            origin = baseHost,
        )
    }

    suspend fun videosFromUrl(url: String): List<ExtractedSource> {
        val headers = getHeaders(url)
        val html = client.newCall(GET(url, headers)).awaitSuccessOrUnavailable(url).bodyString()
        val m3u8Url = extractM3u8Url(html)
        val fixedUrl = fixM3u8Link(m3u8Url)
        val thumbnails = thumbnailHint(html, url)

        return playlistUtils.extractFromHls(
            playlistUrl = fixedUrl,
            referer = url,
            masterHeaders = headers,
            videoHeaders = headers,
        ).onEach { it.thumbnails = it.thumbnails ?: thumbnails }
    }

    private fun extractM3u8Url(html: String): String = when {
        html.contains("eval(function(p,a,c,k,e") -> {
            val unpacked = autoUnpacker(html) ?: throw ExtractionException("LuluExtractor: Could not unpack script")
            Pattern.compile("sources:\\[\\{file:\"([^\"]+)\"")
                .matcher(unpacked)
                .takeIf { it.find() }
                ?.group(1) ?: throw ExtractionException("LuluExtractor: Could not find m3u8 in unpacked script")
        }

        else -> {
            Pattern.compile("sources: \\[\\{file:\"(https?://[^\"]+)\"")
                .matcher(html)
                .takeIf { it.find() }
                ?.group(1) ?: throw ExtractionException("LuluExtractor: Could not find m3u8 in HTML")
        }
    }

    /**
     * Piste de vignettes du lecteur, quand il en publie une.
     *
     * Le script n'est dépacké une seconde fois que si la page mentionne des vignettes, pour
     * ne pas payer le déballage sur les pages qui n'en ont pas.
     *
     * @param html page du lecteur.
     * @param url URL de la page, base des URLs relatives.
     * @return l'indice de vignettes, ou `null`.
     */
    private fun thumbnailHint(html: String, url: String): VideoThumbnails.Hint? {
        if (!html.contains("thumbnails", ignoreCase = true)) return null
        val script = if (html.contains("eval(function(p,a,c,k,e")) {
            autoUnpacker(html) ?: return null
        } else {
            html
        }
        return VideoThumbnails.hintFromJwTracks(script, url)
    }

    private fun fixM3u8Link(link: String): String {
        val paramOrder = listOf("t", "s", "e", "f")
        val params = Pattern.compile("[?&]([^=]*)=([^&]*)").matcher(link).let { matcher ->
            generateSequence { if (matcher.find()) matcher.group(1) to matcher.group(2) else null }.toList()
        }

        val paramDict = mutableMapOf<String, String>()
        val extraParams = mutableMapOf<String, String>()

        params.forEachIndexed { index, (key, value) ->
            if (key.isNullOrEmpty()) {
                if (index < paramOrder.size) {
                    if (value != null) {
                        paramDict[paramOrder[index]] = value
                    }
                }
            } else {
                if (value != null) {
                    extraParams[key] = value
                }
            }
        }

        extraParams["i"] = "0.3"
        extraParams["sp"] = "0"

        val baseUrl = link.split("?")[0]

        val fixedLink = baseUrl.toHttpUrl().newBuilder()
        paramOrder.filter { paramDict.containsKey(it) }.forEach { key ->
            fixedLink.addQueryParameter(key, paramDict[key])
        }
        extraParams.forEach { (key, value) ->
            fixedLink.addQueryParameter(key, value)
        }

        return fixedLink.build().toString()
    }
}
