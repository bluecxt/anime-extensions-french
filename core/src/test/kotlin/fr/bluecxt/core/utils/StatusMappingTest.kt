// Copyright bluecxt
// SPDX-License-Identifier: Apache-2.0
package fr.bluecxt.core.utils

import eu.kanade.tachiyomi.animesource.model.SAnime
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Vérifie le mapping texte → statut, en particulier les statuts qu'extensions-lib 17 ajoute
 * (`ON_HIATUS`, `UPCOMING`) et qui doivent être distingués de `COMPLETED`.
 */
class StatusMappingTest {

    @Test
    fun `maps ongoing labels`() {
        assertEquals(SAnime.ONGOING, "En cours".parseStatus())
        assertEquals(SAnime.ONGOING, "ongoing".parseStatus())
        assertEquals(SAnime.ONGOING, "Returning Series".parseStatus())
    }

    @Test
    fun `maps completed labels`() {
        assertEquals(SAnime.COMPLETED, "Terminé".parseStatus())
        assertEquals(SAnime.COMPLETED, "ended".parseStatus())
        assertEquals(SAnime.COMPLETED, "  Released  ".parseStatus())
    }

    @Test
    fun `maps hiatus labels`() {
        assertEquals(SAnime.ON_HIATUS, "En pause".parseStatus())
        assertEquals(SAnime.ON_HIATUS, "on hold".parseStatus())
    }

    @Test
    fun `maps upcoming labels`() {
        assertEquals(SAnime.UPCOMING, "À venir".parseStatus())
        assertEquals(SAnime.UPCOMING, "prochainement".parseStatus())
        assertEquals(SAnime.UPCOMING, "Planned".parseStatus())
        assertEquals(SAnime.UPCOMING, "not yet aired".parseStatus())
    }

    @Test
    fun `maps cancelled labels`() {
        assertEquals(SAnime.CANCELLED, "Annulé".parseStatus())
        assertEquals(SAnime.CANCELLED, "canceled".parseStatus())
    }

    @Test
    fun `leaves unknown labels unknown`() {
        assertEquals(SAnime.UNKNOWN, "".parseStatus())
        assertEquals(SAnime.UNKNOWN, "?".parseStatus())
    }

    @Test
    fun `keeps the v17 status values stable`() {
        assertEquals(0, SAnime.UNKNOWN)
        assertEquals(1, SAnime.ONGOING)
        assertEquals(2, SAnime.COMPLETED)
        assertEquals(3, SAnime.LICENSED)
        assertEquals(4, SAnime.PUBLISHING_FINISHED)
        assertEquals(5, SAnime.CANCELLED)
        assertEquals(6, SAnime.ON_HIATUS)
        assertEquals(7, SAnime.UPCOMING)
    }
}
