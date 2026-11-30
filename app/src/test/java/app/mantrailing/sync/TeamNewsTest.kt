package app.mantrailing.sync

import app.mantrailing.session.LaidTrail
import app.mantrailing.tractive.Position
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TeamNewsTest {
    private val now = 1_800_000_000L
    private val club = Team("t1", "Club du dimanche")
    private val json = Json { encodeDefaults = true }

    private fun trail(id: String, endedAt: Long, laidBy: String? = "Julie") = LaidTrail(
        id, endedAt - 600, endedAt, listOf(Position(endedAt - 600, 48.0, 2.0), Position(endedAt, 48.001, 2.0)),
        spaceId = "t1", laidBy = laidBy,
    )

    private fun item(t: LaidTrail) = SyncItem(SyncKind.TRAIL, t.id, 1, json = json.encodeToString(LaidTrail.serializer(), t))

    @Test
    fun `piste arrivee d'un autre membre annoncee, piste envoyee d'ici confirmee`() {
        val theirs = trail("p1", now - 300)
        val mine = trail("p2", now - 60)
        val news = teamNews(
            listOf(SpaceReport("t1", SyncReport(1, 1, newItems = listOf(item(theirs)), firstSent = listOf(item(mine))))),
            listOf(club), now,
        )
        assertEquals(listOf(TeamNews.NewTrail(club, theirs), TeamNews.TrailShared(club, mine)), news)
    }

    @Test
    fun `rien pour l'espace perso, les recherches, les vieilles pistes, le premier telechargement`() {
        val old = trail("p1", now - TEAM_NEWS_MAX_AGE_SECONDS - 1)
        val recent = trail("p2", now - 60)
        val session = SyncItem(SyncKind.SESSION, "s1", 1, json = "{}")
        val reports = listOf(
            SpaceReport(null, SyncReport(0, 1, newItems = listOf(item(recent)))),
            SpaceReport("t1", SyncReport(0, 2, newItems = listOf(item(old), session))),
            SpaceReport("t1", SyncReport(0, 1, newItems = listOf(item(recent)), initial = true)),
            SpaceReport("autre", SyncReport(0, 1, newItems = listOf(item(recent)))),
        )
        assertTrue(teamNews(reports, listOf(club), now).isEmpty())
    }

    @Test
    fun `texte de la notification`() {
        assertEquals(
            "Posée par Julie à 10:05 pour « Club » · 820 m. Elle est prête à être travaillée.",
            newTrailText("Club", "Julie", "10:05", 820.4),
        )
        assertEquals(
            "Posée à 10:05 pour « Club » · 1,2 km. Elle est prête à être travaillée.",
            newTrailText("Club", null, "10:05", 1_234.0),
        )
    }
}
