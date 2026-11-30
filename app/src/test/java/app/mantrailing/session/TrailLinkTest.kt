package app.mantrailing.session

import app.mantrailing.tractive.Position
import app.mantrailing.weather.Weather
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TrailLinkTest {
    private val start = 1_800_000_000L
    private val dog = listOf(Position(start, 48.0, 2.0), Position(start + 60, 48.001, 2.0))
    private val search = TrailSession(
        "s1", "Rex", TrackSource.PHONE, start, start + 600, listOf(dog), spaceId = "club",
        log = TrainingLog(rating = 4, reward = "balle"),
    )

    private fun trail(id: String, endedAt: Long, spaceId: String? = "club") =
        LaidTrail(id, endedAt - 600, endedAt, listOf(Position(endedAt - 600, 48.0, 2.0), Position(endedAt, 48.001, 2.0)), spaceId = spaceId)

    @Test
    fun `pistes proposees - meme equipe, posees avant le depart, moins de 48 h, la plus recente d'abord`() {
        val trails = listOf(
            trail("ancienne", start - 3 * 3600),
            trail("recente", start - 1800),
            trail("horloge", start + 120), // horloges des deux téléphones un peu décalées
            trail("apres", start + 900),
            trail("trop-vieille", start - 49 * 3600),
            trail("perso", start - 1800, spaceId = null),
            trail("archivee", start - 1800).copy(archived = true),
        )
        assertEquals(listOf("horloge", "recente", "ancienne"), trailCandidates(search, trails).map { it.id })
    }

    @Test
    fun `piste associee - comparaison, signalements, meteo et carnet du traceur repris`() {
        val danger = SearchNote("n1", start - 1500, NoteType.DANGER, "portail", lat = 48.0005, lon = 2.0)
        val weather = Weather(start - 2400, 8.0, 10.0, 270, 12.0, 80, 0.0, 90)
        val laid = trail("p1", start - 1800).copy(
            notes = listOf(danger), weather = weather,
            log = TrainingLog(runner = "Julie", scentArticle = "T-shirt", rating = 2, reward = "rien"),
        )
        val linked = search.withTrail(laid, nowMillis = 42)

        assertEquals("p1", linked.trailId)
        assertEquals(laid.points, linked.trail)
        assertEquals(laid.endedAt, linked.trailEndedAt)
        assertEquals(1800L, linked.trailAgeSeconds)
        assertEquals(listOf(danger), linked.trailNotes)
        assertEquals(weather, linked.trailWeather)
        assertEquals("Julie", linked.log?.runner)
        assertEquals("T-shirt", linked.log?.scentArticle)
        // Ce que le maître-chien a noté reste à lui.
        assertEquals(4, linked.log?.rating)
        assertEquals("balle", linked.log?.reward)
        assertEquals(42L, linked.updatedAt)
    }

    @Test
    fun `piste retiree`() {
        val linked = search.withTrail(trail("p1", start - 1800)).withTrail(null, nowMillis = 7)
        assertNull(linked.trailId)
        assertTrue(linked.trail.isEmpty())
        assertNull(linked.trailEndedAt)
        assertEquals(7L, linked.updatedAt)
    }
}
