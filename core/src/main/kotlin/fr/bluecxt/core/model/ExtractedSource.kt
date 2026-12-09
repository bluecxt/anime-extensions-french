// Copyright bluecxt
// SPDX-License-Identifier: Apache-2.0
package fr.bluecxt.core.model

import eu.kanade.tachiyomi.animesource.model.Track
import fr.bluecxt.core.utils.video.VideoThumbnails
import okhttp3.Headers

data class ExtractedSource(
    val url: String,
    val quality: String? = null, // ex: "720p"
    val frameRate: String? = null, // ex: "30fps"
    var headers: Headers? = null,
    var subtitleTracks: List<Track> = emptyList(),
    var audioTracks: List<Track> = emptyList(),
    var isError: Boolean = false,
    /** Piste de vignettes de seeking publiée par l'extracteur, `null` s'il n'en connaît pas. */
    var thumbnails: VideoThumbnails.Hint? = null,
)
