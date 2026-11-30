package app.mantrailing.sync

import app.mantrailing.CoachLive
import app.mantrailing.session.NoteType
import app.mantrailing.tractive.Position
import app.mantrailing.ui.coachStatusText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveApiTest {
    @Test
    fun `lecture d'une recherche en direct - positions et notes, l'auteur est le compte qui l'a envoyee`() {
        val text = """{"search":{"id":"s1","dogName":"Rex","handlerName":"Alice","startedAt":1000,"trailId":"p1","ended":false,"mine":false,"updatedAt":"x"},
            "points":[{"t":1001,"lat":48.1,"lon":2.2}],
            "notes":[{"seq":7,"id":"n1","author":"Bob","json":"{\"id\":\"autre\",\"time\":1002,\"type\":\"HESITATION\",\"author\":\"Usurpé\"}"},
                     {"seq":8,"id":"n2","author":"Bob","json":"{\"id\":\"n2\",\"time\":1003,\"type\":\"TYPE_FUTUR\"}"}]}"""
        val update = LiveApi.decodeUpdate(text)
        assertEquals("Alice", update.search.handlerName)
        assertEquals(listOf(Position(1001, 48.1, 2.2, sensor = LiveApi.LIVE_SENSOR)), update.points)
        assertEquals(1, update.notes.size) // note d'une version plus récente de l'appli : ignorée
        val note = update.notes.single()
        assertEquals(7L, note.seq)
        assertEquals("n1", note.note.id)
        assertEquals("Bob", note.note.author)
        assertEquals(NoteType.HESITATION, note.note.type)
    }

    @Test
    fun `etat du coaching affiche au coach`() {
        val now = 2_000L
        assertTrue(coachStatusText(null, null, "Rex", now).startsWith("Sans le direct : vos notes rejoindront la recherche de Rex"))
        assertEquals(
            "En direct avec Alice · en attente de la trace du chien…",
            coachStatusText("Alice", CoachLive(online = true), "Rex", now),
        )
        val track = listOf(Position(1_900, 48.0, 2.0), Position(1_995, 48.001, 2.0))
        assertEquals("En direct avec Alice · 111 m · position il y a 5 s", coachStatusText("Alice", CoachLive(track, online = true), "Rex", now))
        assertTrue(coachStatusText("Alice", CoachLive(track, online = false), "Rex", now).startsWith("Réseau perdu"))
        assertTrue(coachStatusText("Alice", CoachLive(track, online = true, ended = true), "Rex", now).startsWith("Alice a terminé"))
    }
}
