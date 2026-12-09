// Copyright bluecxt
// SPDX-License-Identifier: Apache-2.0
package eu.kanade.tachiyomi.animeextension.fr.animesama.model

import kotlinx.serialization.Serializable

/**
 * Stored payload of an episode, and therefore its primary key in the client database.
 *
 * It holds only what never changes while the episode exists: the season it belongs to and its
 * number. Links and page tokens are deliberately excluded. The page token rotates every day, so
 * storing it here would rewrite every episode URL at each rotation, make the client see brand new
 * episodes and lose the watched state (see CONTRIBUTING section 1).
 *
 * The hosters are rebuilt from the season page when an episode is opened, where a valid token can
 * be read at the same time.
 *
 * @property seasonPath season root, for example `/catalogue/relife/saison1`.
 * @property number episode number, starting at 1.
 */
@Serializable
internal data class EpisodeKey(
    val seasonPath: String,
    val number: Int,
)
