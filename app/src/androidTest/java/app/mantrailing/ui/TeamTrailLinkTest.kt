package app.mantrailing.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.mantrailing.CloudState
import app.mantrailing.UiState
import app.mantrailing.session.LaidTrail
import app.mantrailing.session.TrackSource
import app.mantrailing.session.TrailSession
import app.mantrailing.sync.Team
import app.mantrailing.tractive.Position
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Piste du traceur (autre téléphone de l'équipe) associée après coup à la recherche du chien. */
@RunWith(AndroidJUnit4::class)
class TeamTrailLinkTest {
    @get:Rule
    val rule = createComposeRule()

    private val start = 1_794_906_000L
    private val club = CloudState(available = true, email = "moi@example.org", teams = listOf(Team("club", "Club du dimanche")))
    private val search = TrailSession(
        "s1", "Rex", TrackSource.PHONE, start, start + 600,
        listOf(listOf(Position(start, 48.0, 2.0), Position(start + 60, 48.001, 2.0))), spaceId = "club",
    )
    private val laid = LaidTrail(
        "p1", start - 2400, start - 1800, listOf(Position(start - 2400, 48.0, 2.0), Position(start - 1800, 48.001, 2.0)),
        spaceId = "club", laidBy = "Julie",
    )

    @Test
    fun recherche_sans_piste_la_piste_de_l_equipe_est_proposee_puis_associee() {
        var linked: String? = "aucune"
        rule.setContent {
            MaterialTheme {
                TrackScreen(
                    UiState(ready = true, cloud = club, openedSession = search, trails = listOf(laid)),
                    TrackActions(onLinkTrail = { linked = it }),
                )
            }
        }
        rule.onNodeWithText("Une piste posée avant cette recherche est disponible", substring = true).assertExists()
        rule.onNodeWithText("Piste").performClick()
        rule.onNodeWithText("Associer la piste du traceur").assertExists()
        rule.onNodeWithText("pour « Club du dimanche »", substring = true).assertExists()
        rule.onNodeWithText("par Julie", substring = true).assertExists()
        rule.onNodeWithText("30 min avant le départ", substring = true).assertExists()
        rule.onNodeWithTag("link-trail-confirm").performClick()
        assertEquals("p1", linked)
    }

    @Test
    fun piste_deja_associee_peut_etre_retiree() {
        var linked: String? = "aucune"
        val withTrail = search.copy(trailId = "p1", trail = laid.points, trailEndedAt = laid.endedAt)
        rule.setContent {
            MaterialTheme {
                TrackScreen(
                    UiState(ready = true, cloud = club, openedSession = withTrail, trails = listOf(laid)),
                    TrackActions(onLinkTrail = { linked = it }),
                )
            }
        }
        rule.onNodeWithText("Une piste posée avant cette recherche", substring = true).assertDoesNotExist()
        rule.onNodeWithText("Piste").performClick()
        rule.onNodeWithText("Piste suivie").assertExists()
        // Même piste choisie : rien à changer.
        rule.onNodeWithTag("link-trail-confirm").assertIsNotEnabled()
        rule.onNodeWithTag("link-no-trail").performClick()
        rule.onNodeWithText("Retirer la piste").performClick()
        assertEquals(null, linked)
    }

    @Test
    fun aucune_piste_dans_l_equipe_explique_pourquoi() {
        rule.setContent {
            MaterialTheme { TrackScreen(UiState(ready = true, cloud = club, openedSession = search), TrackActions()) }
        }
        rule.onNodeWithText("Piste").performClick()
        rule.onNodeWithText("apparaît ici une fois synchronisée", substring = true).assertExists()
    }
}
