package app.mantrailing.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.mantrailing.CloudState
import app.mantrailing.CoachLive
import app.mantrailing.UiState
import app.mantrailing.session.ActiveRecording
import app.mantrailing.session.CoachRun
import app.mantrailing.session.Dog
import app.mantrailing.session.NoteType
import app.mantrailing.session.RecordingKind
import app.mantrailing.session.SearchNote
import app.mantrailing.session.TrackSource
import app.mantrailing.sync.LiveSearch
import app.mantrailing.sync.Team
import app.mantrailing.tractive.Position
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.time.Instant

/** Mode coach : le coach note la recherche d'un autre depuis son téléphone, en direct ou non. */
@RunWith(AndroidJUnit4::class)
class CoachModeTest {
    @get:Rule
    val rule = createComposeRule()

    private val club = Team("club", "Club du dimanche")
    private val cloud = CloudState(available = true, email = "coach@example.org", teams = listOf(club))
    private val live = LiveSearch("s1", "Rex", "Alice", 1_794_906_000L)

    @Test
    fun sans_equipe_le_mode_coach_explique_quoi_faire() {
        rule.setContent { MaterialTheme { TrackScreen(UiState(ready = true), TrackActions()) } }
        rule.onNodeWithText("⋮").performClick()
        rule.onNodeWithTag("menu-coach").performClick()
        rule.onNodeWithText("dans la même équipe", substring = true).assertExists()
    }

    @Test
    fun recherche_en_direct_choisie_et_coachee() {
        var loaded: String? = null
        var started: Pair<String, LiveSearch?>? = null
        rule.setContent {
            MaterialTheme {
                TrackScreen(
                    UiState(ready = true, cloud = cloud, liveSearches = listOf(live)),
                    TrackActions(onLoadLiveSearches = { loaded = it }, onStartCoaching = { team, _, _, l -> started = team to l }),
                )
            }
        }
        rule.onNodeWithText("⋮").performClick()
        rule.onNodeWithTag("menu-coach").performClick()
        rule.waitForIdle()
        assertEquals("club", loaded)
        rule.onNodeWithText("Rex · Alice").assertExists()
        rule.onNodeWithTag("coach-start").performClick()
        assertEquals("club" to live, started)
    }

    @Test
    fun sans_reseau_coaching_sans_direct_avec_le_nom_du_chien() {
        var started: Triple<String, String, LiveSearch?>? = null
        rule.setContent {
            MaterialTheme {
                TrackScreen(
                    UiState(ready = true, cloud = cloud, liveSearches = emptyList(), liveSearchesFailed = true, dogs = listOf(Dog("d1", "Nala", spaceId = "autre"))),
                    TrackActions(onStartCoaching = { team, dog, _, l -> started = Triple(team, dog, l) }),
                )
            }
        }
        rule.onNodeWithText("⋮").performClick()
        rule.onNodeWithTag("menu-coach").performClick()
        rule.onNodeWithTag("coach-offline").assertExists()
        rule.onNodeWithTag("coach-start").assertIsNotEnabled()
        rule.onNodeWithTag("coach-dog-name").performTextInput("Rex")
        rule.onNodeWithTag("coach-start").performClick()
        assertEquals(Triple("club", "Rex", null), started)
    }

    @Test
    fun coaching_en_cours_notes_et_fin() {
        val now = Instant.now().epochSecond
        val coaching = CoachRun("c1", "club", now - 120, "Rex", searchId = "s1", handlerName = "Alice")
        val track = listOf(Position(now - 60, 48.0, 2.0), Position(now - 3, 48.001, 2.0))
        val notes = mutableListOf<NoteType>()
        var stops = 0
        rule.setContent {
            MaterialTheme {
                TrackScreen(
                    UiState(ready = true, cloud = cloud, coaching = coaching, coachLive = CoachLive(track, online = true)),
                    TrackActions(onAddNote = { t, _ -> notes += t }, onFinishCoaching = { stops++ }),
                )
            }
        }
        rule.onNodeWithText("Coaching de Rex", substring = true).assertExists()
        rule.onNodeWithTag("coach-status").assertTextContains("En direct avec Alice · 111 m", substring = true)
        // Pas de pose ni de recherche pendant le coaching.
        rule.onNodeWithTag("lay").assertDoesNotExist()
        rule.onNodeWithText("Hésitation").performClick()
        assertEquals(listOf(NoteType.HESITATION), notes)
        rule.onNodeWithTag("coach-stop").performClick()
        assertEquals(1, stops)
    }

    @Test
    fun le_maitre_chien_voit_la_note_du_coach_pendant_sa_recherche() {
        val now = Instant.now().epochSecond
        val recording = ActiveRecording("s1", "Rex", TrackSource.PHONE, now - 300, RecordingKind.SEARCH, spaceId = "club")
        val note = SearchNote("n1", now - 10, NoteType.TRACK_LOST, "trop vite", author = "Bob")
        rule.setContent {
            MaterialTheme {
                TrackScreen(UiState(ready = true, cloud = cloud, recording = recording, liveOnline = true, liveCoachNotes = listOf(note)), TrackActions())
            }
        }
        rule.onNodeWithText("Suivie en direct par l'équipe").assertExists()
        rule.onNodeWithText("Coach Bob à", substring = true).assertTextContains("Perte de piste — trop vite", substring = true)
    }

    @Test
    fun reglage_du_direct_dans_les_equipes() {
        var shared: Boolean? = null
        rule.setContent {
            MaterialTheme {
                SettingsScreen(
                    UiState(ready = true, cloud = cloud, liveSharing = true),
                    SettingsActions(cloud = CloudActions(onLiveSharing = { shared = it })),
                    SettingsPage.TEAMS,
                )
            }
        }
        rule.onNodeWithTag("live-sharing").performClick()
        assertEquals(false, shared)
    }
}
