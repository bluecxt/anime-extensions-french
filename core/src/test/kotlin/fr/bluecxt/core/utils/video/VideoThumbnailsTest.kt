// Copyright bluecxt
// SPDX-License-Identifier: Apache-2.0
package fr.bluecxt.core.utils.video

import okhttp3.Headers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Vérifie l'analyse des pistes de vignettes : WebVTT (`#xywh`), piste image HLS et scripts
 * JWPlayer. Aucun réseau : la fabrique est testée sur des charges réalistes.
 */
class VideoThumbnailsTest {

    private val spriteUrl = "https://cdn.example.com/sprite.jpg"

    @Test
    fun `parses one sprite with three cues`() {
        val vtt = """
            WEBVTT

            00:00:00.000 --> 00:00:10.000
            $spriteUrl#xywh=0,0,200,112

            00:00:10.000 --> 00:00:20.000
            $spriteUrl#xywh=200,0,200,112

            00:01:00.500 --> 00:01:10.500
            $spriteUrl#xywh=0,112,200,112
        """.trimIndent()

        val info = requireNotNull(VideoThumbnails.parseVtt(vtt, "https://cdn.example.com/t.vtt"))
        val tiles = info.tileInfo

        assertEquals(3, tiles.size)
        assertEquals(listOf(spriteUrl), info.imageTileUrls)
        assertEquals(0L, tiles[0].timeMs)
        assertEquals(10_000L, tiles[1].timeMs)
        assertEquals(60_500L, tiles[2].timeMs)
        assertEquals(200, tiles[1].x)
        assertEquals(0, tiles[1].y)
        assertEquals(112, tiles[2].y)
        assertEquals(200, tiles[2].width)
        assertEquals(112, tiles[2].height)
        assertEquals(0, tiles[2].imageIndex)
    }

    @Test
    fun `resolves relative sprite urls against the track`() {
        val vtt = """
            WEBVTT

            00:00:05.000 --> 00:00:15.000
            sprite.jpg#xywh=0,0,160,90
        """.trimIndent()

        val info = requireNotNull(VideoThumbnails.parseVtt(vtt, "https://cdn.example.com/path/t.vtt"))

        assertEquals(listOf("https://cdn.example.com/path/sprite.jpg"), info.imageTileUrls)
        assertEquals(5_000L, info.tileInfo.single().timeMs)
    }

    @Test
    fun `accepts a comma as decimal separator`() {
        val vtt = """
            WEBVTT

            00:00:01,500 --> 00:00:11,500
            $spriteUrl#xywh=0,0,10,10
        """.trimIndent()

        val info = requireNotNull(VideoThumbnails.parseVtt(vtt, "https://cdn.example.com/t.vtt"))

        assertEquals(1_500L, info.tileInfo.single().timeMs)
    }

    @Test
    fun `indexes one image per sprite`() {
        val vtt = """
            WEBVTT

            00:00:00.000 --> 00:00:10.000
            https://cdn.example.com/a.jpg#xywh=0,0,100,100

            00:00:10.000 --> 00:00:20.000
            https://cdn.example.com/b.jpg#xywh=100,0,100,100

            00:00:20.000 --> 00:00:30.000
            https://cdn.example.com/a.jpg#xywh=200,0,100,100
        """.trimIndent()

        val info = requireNotNull(VideoThumbnails.parseVtt(vtt, "https://cdn.example.com/t.vtt"))

        assertEquals(listOf("https://cdn.example.com/a.jpg", "https://cdn.example.com/b.jpg"), info.imageTileUrls)
        assertEquals(listOf(0, 1, 0), info.tileInfo.map { it.imageIndex })
    }

    @Test
    fun `returns null when no cue carries a tile`() {
        val vtt = """
            WEBVTT

            00:00:00.000 --> 00:00:10.000
            <v Speaker>Bonjour</v>
        """.trimIndent()

        assertNull(VideoThumbnails.parseVtt(vtt, "https://cdn.example.com/t.vtt"))
        assertNull(VideoThumbnails.parseVtt("", "https://cdn.example.com/t.vtt"))
    }

    @Test
    fun `reads an image stream pointing to a webvtt track`() {
        val master = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=1280x720
            video_720.m3u8
            #EXT-X-IMAGE-STREAM-INF:BANDWIDTH=10000,RESOLUTION=200x112,CODECS="jpeg"
            #EXT-X-TILES:RESOLUTION=200x112,LAYOUT=5x4,DURATION=10.000
            thumbs/sprite.jpg
            #EXT-X-IMAGE-STREAM-INF:BANDWIDTH=10001,URI="thumbs/sprite.vtt"
        """.trimIndent()

        val hint = requireNotNull(VideoThumbnails.hintFromMaster(master, "https://cdn.example.com/master.m3u8"))
        assertEquals("https://cdn.example.com/thumbs/sprite.vtt", hint.vttUrl)
    }

    @Test
    fun `reads a grid from EXT-X-TILES`() {
        val master = """
            #EXTM3U
            #EXT-X-IMAGE-STREAM-INF:BANDWIDTH=10000,URI="thumbs/grid.jpg"
            #EXT-X-TILES:RESOLUTION=160x90,LAYOUT=4x3,DURATION=8.5
        """.trimIndent()

        val hint = requireNotNull(VideoThumbnails.hintFromMaster(master, "https://cdn.example.com/master.m3u8"))
        val grid = requireNotNull(hint.grid)

        assertEquals("https://cdn.example.com/thumbs/grid.jpg", hint.imageUrls.single())
        assertEquals(4, grid.columns)
        assertEquals(3, grid.rows)
        assertEquals(160, grid.tileWidth)
        assertEquals(90, grid.tileHeight)
        assertEquals(8_500L, grid.durationMs)
        assertEquals(12, grid.tileCount)
    }

    @Test
    fun `has no hint without an image stream`() {
        val master = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=1280x720
            video_720.m3u8
        """.trimIndent()

        assertNull(VideoThumbnails.hintFromMaster(master, "https://cdn.example.com/master.m3u8"))
    }

    @Test
    fun `builds tiles of a regular grid`() {
        val grid = VideoThumbnails.Grid(columns = 3, rows = 2, tileWidth = 100, tileHeight = 50, durationMs = 2_000)
        val info = VideoThumbnails.gridInfo(listOf(spriteUrl), grid)
        val tiles = info.tileInfo

        assertEquals(6, tiles.size)
        assertEquals(0L, tiles[0].timeMs)
        assertEquals(10_000L, tiles.last().timeMs)
        assertEquals(100, tiles[1].x)
        assertEquals(0, tiles[1].y)
        assertEquals(0, tiles[3].x)
        assertEquals(50, tiles[3].y)
        assertTrue(tiles.all { it.width == 100 && it.height == 50 })
    }

    @Test
    fun `finds the thumbnails track of a jwplayer script`() {
        val fileFirst = """tracks: [{file: "https://cdn.example.com/sli.vtt", kind: "thumbnails"}]"""
        val kindFirst = """tracks: [{kind: "thumbnails", file: "sli.vtt"}]"""

        assertEquals(
            "https://cdn.example.com/sli.vtt",
            requireNotNull(VideoThumbnails.hintFromJwTracks(fileFirst, "https://uqload.to/embed-x.html")).vttUrl,
        )
        assertEquals(
            "https://uqload.to/sli.vtt",
            requireNotNull(VideoThumbnails.hintFromJwTracks(kindFirst, "https://uqload.to/embed-x.html")).vttUrl,
        )
        assertNull(VideoThumbnails.hintFromJwTracks("""sources: [{file: "x.m3u8"}]""", "https://uqload.to/e.html"))
    }

    @Test
    fun `drops credentials before hitting the tile cdn`() {
        val headers = Headers.Builder()
            .set("Referer", "https://uqload.to/")
            .set("Authorization", "Bearer secret")
            .set("Proxy-Authorization", "Basic secret")
            .set("Cookie", "session=secret")
            .build()

        val cleaned = VideoThumbnails.tileHeaders(headers)

        assertEquals("https://uqload.to/", cleaned["Referer"])
        assertNull(cleaned["Authorization"])
        assertNull(cleaned["Proxy-Authorization"])
        assertNull(cleaned["Cookie"])
        assertEquals(Headers.EMPTY, VideoThumbnails.tileHeaders(Headers.EMPTY))
    }
}
