package app.mantrailing.ui

import app.mantrailing.update.UpdateState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateCheckTextTest {
    @Test
    fun `resultat de la recherche manuelle`() {
        assertNull(updateCheckText(null, UpdateState.None))
        assertEquals("Mantrailing est à jour.", updateCheckText(true, UpdateState.None))
        assertTrue(updateCheckText(false, UpdateState.None)!!.startsWith("Google Play ne répond pas"))
        assertEquals("Une nouvelle version est disponible sur Google Play (66).", updateCheckText(true, UpdateState.Available(66)))
        assertEquals("Téléchargement de la nouvelle version : 40 %.", updateCheckText(null, UpdateState.Downloading(40)))
        assertTrue(updateCheckText(true, UpdateState.Downloaded)!!.contains("redémarrage"))
    }
}
