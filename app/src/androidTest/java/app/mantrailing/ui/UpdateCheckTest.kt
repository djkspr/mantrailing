package app.mantrailing.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.mantrailing.UiState
import app.mantrailing.update.UpdateState
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Paramètres › À propos : recherche d'une mise à jour à la demande. */
@RunWith(AndroidJUnit4::class)
class UpdateCheckTest {
    @get:Rule
    val rule = createComposeRule()

    @Test
    fun a_jour() {
        var checks = 0
        rule.setContent {
            MaterialTheme {
                SettingsScreen(UiState(ready = true), SettingsActions(), SettingsPage.ABOUT, UpdateState.None, UpdateActions(onCheck = { checks++; true }))
            }
        }
        rule.onNodeWithTag("update-status").assertDoesNotExist()
        rule.onNodeWithTag("check-update").performClick()
        rule.onNodeWithTag("update-status").assertTextEquals("Mantrailing est à jour.")
        assertEquals(1, checks)
    }

    @Test
    fun pendant_la_recherche_le_bouton_attend() {
        val answer = CompletableDeferred<Boolean>()
        rule.setContent {
            MaterialTheme {
                SettingsScreen(UiState(ready = true), SettingsActions(), SettingsPage.ABOUT, UpdateState.None, UpdateActions(onCheck = { answer.await() }))
            }
        }
        rule.onNodeWithTag("check-update").performClick()
        rule.onNodeWithTag("check-update").assertTextEquals("Recherche…")
        answer.complete(false)
        rule.waitForIdle()
        rule.onNodeWithTag("update-status").assertTextEquals(
            "Google Play ne répond pas : vérifiez la connexion. Une appli installée sans passer par le Play Store ne peut pas être vérifiée ici.",
        )
    }

    @Test
    fun nouvelle_version_proposee_puis_installee() {
        var updates = 0
        var installs = 0
        val actions = UpdateActions(onUpdate = { updates++ }, onInstall = { installs++ }, onCheck = { true })
        rule.setContent {
            MaterialTheme { SettingsScreen(UiState(ready = true), SettingsActions(), SettingsPage.ABOUT, UpdateState.Available(66), actions) }
        }
        rule.onNodeWithTag("update-status").assertTextEquals("Une nouvelle version est disponible sur Google Play (66).")
        rule.onNodeWithTag("about-update").performClick()
        assertEquals(1, updates)
    }

    @Test
    fun version_telechargee_redemarrer() {
        var installs = 0
        rule.setContent {
            MaterialTheme {
                SettingsScreen(UiState(ready = true), SettingsActions(), SettingsPage.ABOUT, UpdateState.Downloaded, UpdateActions(onInstall = { installs++ }))
            }
        }
        rule.onNodeWithTag("about-install").performClick()
        assertEquals(1, installs)
    }
}
