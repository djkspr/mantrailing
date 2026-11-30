package app.mantrailing.session

import app.mantrailing.tractive.Position
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CoachTest {
    private val start = 1_800_000_000L
    private val track = (0..10).map { Position(start + it * 60L, 48.0 + it * 0.001, 2.0) }
    private val search = TrailSession(
        "s1", "Rex", TrackSource.PHONE, start, start + 600, listOf(track), dogId = "rex", spaceId = "club",
        notes = listOf(SearchNote("mine", start + 30, NoteType.HESITATION)),
    )

    private fun coach(
        id: String, at: Long, searchId: String? = null, dogId: String? = null, dogName: String = "Rex", spaceId: String? = "club",
    ) = CoachSession(
        id, spaceId, start - 30, start + 640, dogName, dogId, searchId, coachName = "Bob",
        notes = listOf(SearchNote("n-$id", at, NoteType.TRACK_LOST, "trop vite")),
    )

    @Test
    fun `notes suivies en direct - rattachees a cette recherche, placees sur la trace`() {
        val notes = coachNotesFor(search, listOf(coach("a", start + 120, searchId = "s1"), coach("b", start + 120, searchId = "autre")))
        assertEquals(listOf("n-a"), notes.map { it.id })
        assertEquals("Bob", notes.single().author)
        assertEquals(48.002, notes.single().lat!!, 1e-9)
    }

    @Test
    fun `sans direct - meme equipe, meme chien, pendant la recherche`() {
        val all = listOf(
            coach("ok", start + 300, dogId = "rex"),
            coach("nom", start + 300, dogName = "rex"), // chien sans identifiant : par son nom
            coach("autre-chien", start + 300, dogId = "nala"),
            coach("autre-equipe", start + 300, dogId = "rex", spaceId = "famille"),
            coach("avant", start - 3600, dogId = "rex").copy(startedAt = start - 4000, endedAt = start - 3500),
        )
        assertEquals(listOf("n-ok", "n-nom"), coachNotesFor(search, all).map { it.id })
    }

    @Test
    fun `recherche avec les notes des coachs - triees, sans doublon`() {
        val stored = search.copy(notes = search.notes + SearchNote("n-a", start + 120, NoteType.TRACK_LOST, author = "Bob"))
        val shown = stored.withCoachNotes(listOf(coach("a", start + 120, searchId = "s1"), coach("c", start + 60, searchId = "s1")))
        assertEquals(listOf("mine", "n-c", "n-a"), shown.notes.map { it.id })
        assertTrue(search.withCoachNotes(emptyList()) === search)
    }

    @Test
    fun `libelle d'une note de coach`() {
        assertEquals("Perte de piste — trop vite (coach : Bob)", SearchNote("n", 0, NoteType.TRACK_LOST, "trop vite", author = "Bob").detail)
        assertEquals("Hésitation", SearchNote("n", 0, NoteType.HESITATION).detail)
    }
}
