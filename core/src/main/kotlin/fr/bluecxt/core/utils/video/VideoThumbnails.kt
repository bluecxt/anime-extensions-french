// Copyright bluecxt
// SPDX-License-Identifier: Apache-2.0
package fr.bluecxt.core.utils.video

import eu.kanade.tachiyomi.animesource.model.ThumbnailInfo
import eu.kanade.tachiyomi.animesource.model.TileInfo
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.awaitSuccess
import fr.bluecxt.core.utils.runCatchingCancellable
import keiyoushi.utils.UrlUtils
import keiyoushi.utils.bodyString
import kotlinx.serialization.Serializable
import okhttp3.Headers
import okhttp3.OkHttpClient
import kotlin.math.roundToLong

/** En-têtes qu'un CDN de vignettes rejette : ils ne doivent jamais être propagés. */
private val CREDENTIAL_HEADERS = listOf("Authorization", "Proxy-Authorization", "Cookie")

/** Début de cue WebVTT (`00:00:00.000 --> 00:00:10.000`). */
private val CUE_TIMING_REGEX = Regex("""^\s*((?:\d+:)?\d+:\d+(?:[.,]\d+)?)\s*-->""")

/** Rectangle d'une tuile dans la planche, suffixe standard WebVTT. */
private val TILE_REGEX = Regex("""#xywh=(\d+),(\d+),(\d+),(\d+)""")

/** `URI="…"` d'une balise HLS. */
private val URI_ATTRIBUTE_REGEX = Regex("""URI="([^"]+)"""")

/** `RESOLUTION=200x112` d'une balise `#EXT-X-TILES`. */
private val TILES_RESOLUTION_REGEX = Regex("""RESOLUTION=(\d+)x(\d+)""")

/** `LAYOUT=5x4` d'une balise `#EXT-X-TILES`. */
private val TILES_LAYOUT_REGEX = Regex("""LAYOUT=(\d+)x(\d+)""")

/** `DURATION=10.0` d'une balise `#EXT-X-TILES`. */
private val TILES_DURATION_REGEX = Regex("""DURATION=([\d.]+)""")

/**
 * Entrée `tracks` d'un script JWPlayer qui désigne une piste de vignettes.
 *
 * Les deux ordres existent en production (`file` avant `kind`, et l'inverse), d'où l'alternative.
 */
private val JW_THUMBNAILS_REGEX = Regex(
    """file\s*:\s*"([^"]+)"[^{}]*?kind\s*:\s*"thumbnails"""" +
        """|kind\s*:\s*"thumbnails"[^{}]*?file\s*:\s*"([^"]+)"""",
)

/** Balises WebVTT qui ne portent jamais d'URL de tuile. */
private val NON_CUE_PREFIXES = listOf("WEBVTT", "NOTE", "STYLE", "REGION", "X-TIMESTAMP-MAP")

/** Nombre de lignes explorées après `#EXT-X-IMAGE-STREAM-INF` pour trouver `#EXT-X-TILES`. */
private const val IMAGE_STREAM_LOOKAHEAD = 4

/** Millisecondes dans une seconde, pour la conversion des horodatages WebVTT. */
private const val MILLIS_PER_SECOND = 1_000L

/**
 * Vignettes de seeking (`getVideoThumbnails`, extensions-lib 17).
 *
 * Un extracteur ne fabrique pas les vignettes : il publie un [Hint] dans le `memo` de la vidéo
 * (piste WebVTT, planche unique ou grille HLS), et cette fabrique les résout quand l'application
 * demande un aperçu. Le travail par hôte se limite donc à repérer la piste.
 */
object VideoThumbnails {

    /** Clé `memo` sous laquelle une vidéo publie son [Hint]. */
    const val MEMO_KEY: String = "thumbnails"

    /**
     * Ce qu'un extracteur sait des vignettes d'une vidéo.
     *
     * @property vttUrl piste WebVTT qui décrit chaque tuile (`#xywh`), cas le plus courant.
     * @property imageUrls planche(s) d'images, quand aucune piste ne les décrit.
     * @property grid grille régulière d'une planche unique (`#EXT-X-TILES`).
     */
    @Serializable
    data class Hint(
        val vttUrl: String? = null,
        val imageUrls: List<String> = emptyList(),
        val grid: Grid? = null,
    ) {
        /** Indique si l'indice porte au moins une information exploitable. */
        val isUsable: Boolean get() = !vttUrl.isNullOrBlank() || imageUrls.isNotEmpty()
    }

    /**
     * Découpage régulier d'une planche unique.
     *
     * @property columns nombre de colonnes.
     * @property rows nombre de lignes.
     * @property tileWidth largeur d'une tuile, en pixels.
     * @property tileHeight hauteur d'une tuile, en pixels.
     * @property durationMs durée couverte par une tuile, en millisecondes.
     */
    @Serializable
    data class Grid(
        val columns: Int,
        val rows: Int,
        val tileWidth: Int,
        val tileHeight: Int,
        val durationMs: Long,
    ) {
        /** Nombre total de tuiles de la planche. */
        val tileCount: Int get() = columns * rows
    }

    /**
     * En-têtes à envoyer au CDN des vignettes : ceux de la vidéo, sans credentials.
     *
     * Certains hôtes servent la piste avec le `Referer` de la vidéo mais rejettent le cookie ou
     * l'en-tête d'autorisation, qui n'ont aucune raison d'aller au CDN.
     *
     * @param headers en-têtes de la vidéo.
     * @return les en-têtes nettoyés, ou [Headers.EMPTY] s'il n'y en avait pas.
     */
    fun tileHeaders(headers: Headers): Headers {
        if (headers.size == 0) return Headers.EMPTY
        val builder = headers.newBuilder()
        CREDENTIAL_HEADERS.forEach { builder.removeAll(it) }
        return builder.build()
    }

    /**
     * Résout un [Hint] en vignettes exploitables par l'application.
     *
     * @param client client HTTP de la source.
     * @param hint indice publié par l'extracteur.
     * @param headers en-têtes de la vidéo, nettoyés avant l'appel.
     * @return les vignettes, ou `null` quand la piste est absente ou illisible.
     */
    suspend fun resolve(client: OkHttpClient, hint: Hint, headers: Headers): ThumbnailInfo? {
        hint.vttUrl?.takeIf { it.isNotBlank() }?.let { vttUrl ->
            return runCatchingCancellable { fetchVtt(client, vttUrl, headers) }.getOrNull()
        }
        val grid = hint.grid
        if (grid != null && hint.imageUrls.isNotEmpty()) return gridInfo(hint.imageUrls, grid)
        return null
    }

    /**
     * Télécharge une piste WebVTT et la convertit en vignettes.
     *
     * @param client client HTTP de la source.
     * @param vttUrl URL de la piste.
     * @param headers en-têtes de la vidéo, nettoyés avant l'appel.
     * @return les vignettes, ou `null` quand la piste ne décrit aucune tuile.
     */
    private suspend fun fetchVtt(client: OkHttpClient, vttUrl: String, headers: Headers): ThumbnailInfo? {
        val body = client.newCall(GET(vttUrl, tileHeaders(headers))).awaitSuccess().bodyString()
        return parseVtt(body, vttUrl)
    }

    /**
     * Analyse une piste WebVTT de vignettes.
     *
     * Chaque cue porte l'URL de sa tuile suivie de `#xywh=x,y,w,h`, éventuellement relative à
     * [vttUrl]. Les cues sans rectangle exploitable sont ignorés.
     *
     * @param body contenu de la piste.
     * @param vttUrl URL de la piste, base des URLs relatives.
     * @return les tuiles et leurs planches, ou `null` si aucune tuile n'est décrite.
     */
    fun parseVtt(body: String, vttUrl: String): ThumbnailInfo? {
        if (body.isBlank()) return null
        val lines = body.lineSequence()
        val imageUrls = LinkedHashSet<String>()
        val tiles = ArrayList<TileInfo>()
        var pendingStartMs = -1L

        for (line in lines) {
            val timing = CUE_TIMING_REGEX.find(line)
            if (timing != null) {
                pendingStartMs = parseTimestamp(timing.groupValues[1]) ?: -1L
                continue
            }
            if (pendingStartMs < 0 || line.isBlank()) continue
            if (NON_CUE_PREFIXES.any { line.startsWith(it) }) {
                pendingStartMs = -1L
                continue
            }

            val tile = TILE_REGEX.find(line) ?: continue
            val rawImageUrl = line.substringBefore("#").trim()
            if (rawImageUrl.isEmpty()) {
                pendingStartMs = -1L
                continue
            }
            val imageUrl = UrlUtils.fixUrl(rawImageUrl, vttUrl) ?: continue
            val imageIndex = imageUrls.run {
                val existing = indexOf(imageUrl)
                if (existing >= 0) existing else size.also { add(imageUrl) }
            }
            tiles.add(
                TileInfo(
                    imageIndex = imageIndex,
                    timeMs = pendingStartMs,
                    x = tile.groupValues[1].toIntOrNull() ?: 0,
                    y = tile.groupValues[2].toIntOrNull() ?: 0,
                    width = tile.groupValues[3].toIntOrNull() ?: 0,
                    height = tile.groupValues[4].toIntOrNull() ?: 0,
                ),
            )
            pendingStartMs = -1L
        }

        if (tiles.isEmpty()) return null
        return ThumbnailInfo(tiles, imageUrls.toList())
    }

    /**
     * Fabrique les tuiles d'une planche régulière décrite par sa [grid].
     *
     * @param imageUrls planche de la piste image.
     * @param grid découpage de la planche.
     * @return les tuiles, une par case utile.
     */
    fun gridInfo(imageUrls: List<String>, grid: Grid): ThumbnailInfo {
        val imageIndex = imageUrls.lastIndex
        val tiles = ArrayList<TileInfo>(grid.tileCount)
        for (index in 0 until grid.tileCount) {
            tiles.add(
                TileInfo(
                    imageIndex = imageIndex,
                    timeMs = index * grid.durationMs,
                    x = (index % grid.columns) * grid.tileWidth,
                    y = (index / grid.columns) * grid.tileHeight,
                    width = grid.tileWidth,
                    height = grid.tileHeight,
                ),
            )
        }
        return ThumbnailInfo(tiles, imageUrls)
    }

    /**
     * Repère une piste image dans un playlist HLS maître.
     *
     * @param masterPlaylist contenu du playlist maître.
     * @param masterUrl URL du playlist maître, base des URLs relatives.
     * @return l'indice correspondant, ou `null` quand le playlist n'en déclare pas.
     */
    fun hintFromMaster(masterPlaylist: String, masterUrl: String): Hint? {
        if (!masterPlaylist.contains(IMAGE_STREAM_TAG)) return null
        val lines = masterPlaylist.lines()
        for ((index, line) in lines.withIndex()) {
            if (!line.startsWith(IMAGE_STREAM_TAG)) continue
            val uri = URI_ATTRIBUTE_REGEX.find(line)?.groupValues?.get(1)?.takeIf { it.isNotBlank() } ?: continue
            val absoluteUrl = UrlUtils.fixUrl(uri, masterUrl) ?: continue
            if (absoluteUrl.contains(".vtt", ignoreCase = true)) return Hint(vttUrl = absoluteUrl)

            val tilesLine = (1..IMAGE_STREAM_LOOKAHEAD)
                .mapNotNull { offset -> lines.getOrNull(index + offset) }
                .takeWhile { !it.startsWith(STREAM_INF_TAG) && !it.startsWith(EXTINF_TAG) }
                .firstOrNull { it.startsWith(TILES_TAG) }
                ?: continue
            val grid = parseTiles(tilesLine) ?: continue
            return Hint(imageUrls = listOf(absoluteUrl), grid = grid)
        }
        return null
    }

    /**
     * Repère la piste de vignettes d'un script JWPlayer dépacké.
     *
     * @param script script du lecteur, déjà dépacké.
     * @param baseUrl URL de la page qui a servi le script, base des URLs relatives.
     * @return l'indice correspondant, ou `null` quand le lecteur n'en publie pas.
     */
    fun hintFromJwTracks(script: String, baseUrl: String): Hint? {
        if (!script.contains("thumbnails", ignoreCase = true)) return null
        val match = JW_THUMBNAILS_REGEX.find(script) ?: return null
        val rawUrl = match.groupValues[1].ifEmpty { match.groupValues[2] }
        if (rawUrl.isBlank()) return null
        val absoluteUrl = UrlUtils.fixUrl(rawUrl, baseUrl) ?: return null
        return Hint(vttUrl = absoluteUrl)
    }

    /**
     * Lit une balise `#EXT-X-TILES`.
     *
     * @param line ligne complète de la balise.
     * @return la grille décrite, ou `null` si un attribut manque.
     */
    private fun parseTiles(line: String): Grid? {
        val resolution = TILES_RESOLUTION_REGEX.find(line) ?: return null
        val layout = TILES_LAYOUT_REGEX.find(line) ?: return null
        val duration = TILES_DURATION_REGEX.find(line) ?: return null
        val tileWidth = resolution.groupValues[1].toIntOrNull() ?: return null
        val tileHeight = resolution.groupValues[2].toIntOrNull() ?: return null
        val columns = layout.groupValues[1].toIntOrNull() ?: return null
        val rows = layout.groupValues[2].toIntOrNull() ?: return null
        val durationMs = (duration.groupValues[1].toDoubleOrNull() ?: return null).times(MILLIS_PER_SECOND).toLong()
        if (tileWidth <= 0 || tileHeight <= 0 || columns <= 0 || rows <= 0 || durationMs <= 0) return null
        return Grid(columns, rows, tileWidth, tileHeight, durationMs)
    }

    /**
     * Convertit un horodatage WebVTT en millisecondes.
     *
     * @param timestamp `HH:MM:SS.mmm` ou `MM:SS.mmm`, virgule ou point.
     * @return l'instant en millisecondes, ou `null` si le format est inattendu.
     */
    private fun parseTimestamp(timestamp: String): Long? {
        val parts = timestamp.replace(',', '.').split(':')
        val seconds = parts.lastOrNull()?.toDoubleOrNull() ?: return null
        val minutes = parts.getOrNull(parts.lastIndex - 1)?.toLongOrNull() ?: 0L
        val hours = if (parts.size > 2) parts.first().toLongOrNull() ?: 0L else 0L
        return ((hours * 60 + minutes) * 60) * MILLIS_PER_SECOND + (seconds * MILLIS_PER_SECOND).roundToLong()
    }

    /** Balise HLS qui déclare une piste image. */
    private const val IMAGE_STREAM_TAG = "#EXT-X-IMAGE-STREAM-INF"

    /** Balise HLS de variante vidéo, qui clôt la description d'une piste image. */
    private const val STREAM_INF_TAG = "#EXT-X-STREAM-INF"

    /** Balise HLS de segment, qui clôt la description d'une piste image. */
    private const val EXTINF_TAG = "#EXTINF"

    /** Balise HLS qui décrit le découpage d'une planche unique. */
    private const val TILES_TAG = "#EXT-X-TILES"
}
