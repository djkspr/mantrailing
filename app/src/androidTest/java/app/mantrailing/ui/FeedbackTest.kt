package app.mantrailing.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.mantrailing.UiState
import app.mantrailing.feedback.AppInfo
import app.mantrailing.feedback.FeedbackCategory
import app.mantrailing.feedback.FeedbackDraft
import app.mantrailing.feedback.FeedbackOutcome
import app.mantrailing.feedback.Screenshot
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Paramètres › Signaler un problème. */
@RunWith(AndroidJUnit4::class)
class FeedbackTest {
    @get:Rule
    val rule = createComposeRule()

    private val app = AppInfo("0.1.0 (70)", "15 (API 35)", "Google Pixel 8")

    private fun page(onSend: suspend (FeedbackDraft) -> FeedbackOutcome) = rule.setContent {
        // Défilement comme dans les paramètres : le bouton d'envoi est sous le formulaire.
        MaterialTheme { Column(Modifier.verticalScroll(rememberScrollState())) { FeedbackSetting(onSend, app) } }
    }

    @Test
    fun rubrique_dans_le_menu_des_parametres() {
        rule.setContent { MaterialTheme { SettingsScreen(UiState(ready = true), SettingsActions()) } }
        rule.onNodeWithTag("settings-feedback").performScrollTo().performClick()
        rule.onNodeWithText("Signaler un problème").assertExists()
        rule.onNodeWithTag("feedback-send").performScrollTo().assertIsNotEnabled()
    }

    @Test
    fun idee_envoyee_puis_signaler_autre_chose() {
        val drafts = mutableListOf<FeedbackDraft>()
        page { drafts += it; FeedbackOutcome.Sent(12, "https://github.com/x/y/issues/12") }

        rule.onNodeWithTag("feedback-app-info").assertTextContains("version 0.1.0 (70), Android 15 (API 35), Google Pixel 8", substring = true)
        rule.onNodeWithTag("feedback-suggestion").performClick()
        rule.onNodeWithTag("feedback-title").performTextInput("Mode nuit")
        rule.onNodeWithTag("feedback-send").assertIsNotEnabled()
        rule.onNodeWithTag("feedback-description").performTextInput("Un affichage plus sombre le soir.")
        rule.onNodeWithTag("feedback-send").performScrollTo().assertIsEnabled().performClick()

        rule.onNodeWithTag("feedback-status").assertTextEquals("Merci ! Votre signalement n° 12 est arrivé à l'équipe qui développe l'appli.")
        assertEquals(listOf(FeedbackDraft(FeedbackCategory.SUGGESTION, "Mode nuit", "Un affichage plus sombre le soir.")), drafts)

        // Formulaire vidé : rien à envoyer.
        rule.onNodeWithTag("feedback-another").performClick()
        rule.onNodeWithTag("feedback-send").performScrollTo().assertIsNotEnabled()
    }

    @Test
    fun echec_message_affiche_texte_garde() {
        val answer = CompletableDeferred<FeedbackOutcome>()
        page { answer.await() }

        rule.onNodeWithTag("feedback-title").performTextInput("Carte grise")
        rule.onNodeWithTag("feedback-description").performTextInput("Après une recherche.")
        rule.onNodeWithTag("feedback-send").performScrollTo().performClick()
        rule.onNodeWithTag("feedback-send").assertTextEquals("Envoi…").assertIsNotEnabled()

        answer.complete(FeedbackOutcome.Failed("Pas de connexion : réessayez quand le téléphone a du réseau. Votre texte est gardé."))
        rule.waitForIdle()
        rule.onNodeWithTag("feedback-status").assertTextEquals("Pas de connexion : réessayez quand le téléphone a du réseau. Votre texte est gardé.")
        rule.onNodeWithTag("feedback-title").assertTextContains("Carte grise")
        rule.onNodeWithTag("feedback-send").assertTextEquals("Envoyer").assertIsEnabled()
    }

    @Test
    fun capture_reduite_en_jpeg_sous_la_limite() {
        val big = Bitmap.createBitmap(3200, 2000, Bitmap.Config.ARGB_8888).apply {
            // Bruit : une image unie se compresse trop bien pour vérifier la limite de taille.
            val random = java.util.Random(1)
            for (x in 0 until width step 4) for (y in 0 until height step 4) setPixel(x, y, Color.rgb(random.nextInt(256), random.nextInt(256), random.nextInt(256)))
        }
        val bytes = Screenshot.compress(big, maxSide = 1600, maxBytes = 1_500_000)

        assertTrue(bytes.size <= 1_500_000)
        assertEquals(0xFF, bytes[0].toInt() and 0xFF)
        assertEquals(0xD8, bytes[1].toInt() and 0xFF)
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        assertEquals(1600, decoded.width)
        assertEquals(1000, decoded.height)
    }
}
