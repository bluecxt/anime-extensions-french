// Copyright bluecxt
// SPDX-License-Identifier: Apache-2.0
package fr.bluecxt.core.extractors

import android.util.Base64
import eu.kanade.tachiyomi.network.GET
import fr.bluecxt.core.model.ExtractedSource
import fr.bluecxt.core.model.ExtractionException
import fr.bluecxt.core.monitoring.ErrorWebhook
import fr.bluecxt.core.utils.awaitSuccessOrUnavailable
import fr.bluecxt.core.utils.defaultHeaders
import fr.bluecxt.core.utils.unpacker.autoUnpacker
import fr.bluecxt.core.utils.video.PlaylistUtils
import fr.bluecxt.core.utils.video.VideoThumbnails
import keiyoushi.utils.bodyString
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient

/**
 * Fabrique centralisée des échecs d'extraction, pour limiter le nombre de `throw` par fonction.
 */
private fun extractionFailure(message: String): Nothing = throw ExtractionException(message)

/** Masque d'octet et constantes du hachage d'URL FSVid. */
private const val BYTE_MASK = 255
private const val URL_HASH_BASE = 0x3D
private const val URL_HASH_STEP = 89

const val VERSION = 1

class FSVidExtractor(private val client: OkHttpClient) {

    private val playlistUtils by lazy { PlaylistUtils(client) }

    private fun getHeaders(url: String): Headers {
        val parsedUrl = url.toHttpUrl()
        val baseHost = "${parsedUrl.scheme}://${parsedUrl.host}"
        return defaultHeaders(
            referer = "$baseHost/",
            origin = baseHost,
        )
    }

    private val trollPhrase = "troll"

    suspend fun videosFromUrl(url: String): List<ExtractedSource> {
        val headers = getHeaders(url)
        val html = client.newCall(GET(url, headers)).awaitSuccessOrUnavailable(url).bodyString()

        val unpacked = if (html.contains("eval(function(p,a,c,k,e")) {
            autoUnpacker(html) ?: extractionFailure("Could not unpack script")
        } else {
            html
        }

        val m3u8Url = decryptM3u8Url(unpacked, url)
            ?: extractionFailure("Could not decrypt m3u8 URL")

        if (m3u8Url.contains(trollPhrase)) {
            ErrorWebhook.sendWebhook(url, m3u8Url, listOf(headers.toString()), "FSVidExtractor", VERSION.toString())
            extractionFailure("detected as scrapper")
        }

        // Piste de vignettes éventuelle du lecteur JWPlayer, publiée dans le `memo`.
        val thumbnails = VideoThumbnails.hintFromJwTracks(unpacked, url)

        val sources = playlistUtils.extractFromHls(
            playlistUrl = m3u8Url,
            referer = url,
            masterHeaders = headers,
            videoHeaders = headers,
        ).onEach { it.thumbnails = it.thumbnails ?: thumbnails }
        val validSources = sources.filterNot { source ->
            val isTroll = source.url.contains(trollPhrase)
            if (isTroll) {
                ErrorWebhook.sendWebhook(
                    baseUrl = url,
                    url = source.url,
                    additionalContext = listOf("FSVid HLS stream redirected to troll decoy"),
                    extensionName = "FSVidExtractor",
                    extensionVersion = VERSION.toString(),
                )
            }
            isTroll
        }
        if (validSources.isEmpty() && sources.isNotEmpty()) {
            extractionFailure("detected as scrapper (hls troll)")
        }

        return validSources
    }

    private fun decryptM3u8Url(script: String, url: String): String? {
        val regex = Regex("""\(\s*function\s*\([^\)]*\)\s*\{.+?\}\s*\)\s*\(\s*["']([^"']+)["']\s*\)""")
        val match = regex.find(script) ?: return null
        val encodedStr = match.groupValues[1]

        val hostname = runCatching { url.toHttpUrl().host }.getOrDefault("fsvid.lol")
        var hostSum = 0
        for (char in hostname) {
            hostSum = (hostSum + char.code) and BYTE_MASK
        }

        val decodedBytes = Base64.decode(encodedStr, Base64.DEFAULT)
        val decodedString = String(decodedBytes, Charsets.ISO_8859_1)
        val reversed = decodedString.reversed()

        val decrypted = buildString {
            for (i in reversed.indices) {
                val kk = (URL_HASH_BASE + i * URL_HASH_STEP + hostSum) and BYTE_MASK
                append((reversed[i].code xor kk).toChar())
            }
        }

        return decrypted.takeIf { it.startsWith("http") && !it.contains("troll/master.m3u8") }
    }
}
