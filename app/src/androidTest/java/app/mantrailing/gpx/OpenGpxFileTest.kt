package app.mantrailing.gpx

import android.content.Intent
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.core.content.FileProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.mantrailing.MainActivity
import app.mantrailing.export.reportsDir
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Un fichier GPX ouvert avec l'appli (gestionnaire de fichiers, pièce jointe, « Partager ») arrive dans l'import. */
@RunWith(AndroidJUnit4::class)
class OpenGpxFileTest {
    @get:Rule
    val rule = createEmptyComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun gpxUri(): android.net.Uri {
        val file = File(reportsDir(context).apply { mkdirs() }, "Sortie du dimanche.gpx")
        file.writeText(
            """<?xml version="1.0"?><gpx version="1.1" creator="test"><trk><name>Sortie du dimanche</name><trkseg>
               <trkpt lat="48.4254" lon="2.6402"><time>2026-11-29T09:00:00Z</time></trkpt>
               <trkpt lat="48.4260" lon="2.6402"><time>2026-11-29T09:05:00Z</time></trkpt>
               </trkseg></trk></gpx>""",
        )
        return FileProvider.getUriForFile(context, "${context.packageName}.files", file)
    }

    @Test
    fun l_appli_est_proposee_pour_ouvrir_un_gpx() {
        for (type in listOf("application/gpx+xml", "application/octet-stream", "text/xml")) {
            val view = Intent(Intent.ACTION_VIEW).setDataAndType(gpxUri(), type)
            val handlers = context.packageManager.queryIntentActivities(view, 0).map { it.activityInfo.packageName }
            assertTrue("$type : $handlers", context.packageName in handlers)
        }
        val share = Intent(Intent.ACTION_SEND).setType("application/gpx+xml")
        assertTrue(context.packageManager.queryIntentActivities(share, 0).any { it.activityInfo.packageName == context.packageName })
    }

    @Test
    fun fichier_ouvert_avec_l_appli_propose_l_import() {
        val intent = Intent(context, MainActivity::class.java)
            .setAction(Intent.ACTION_VIEW)
            .setDataAndType(gpxUri(), "application/gpx+xml")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        ActivityScenario.launch<MainActivity>(intent).use {
            rule.waitUntil(10_000) { rule.onAllNodesWithTextCount("Importer « Sortie du dimanche »") > 0 }
            rule.onNodeWithText("Importer « Sortie du dimanche »").assertExists()
        }
    }

    @Test
    fun fichier_partage_vers_l_appli_propose_l_import() {
        val intent = Intent(context, MainActivity::class.java)
            .setAction(Intent.ACTION_SEND)
            .setType("application/gpx+xml")
            .putExtra(Intent.EXTRA_STREAM, gpxUri())
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        ActivityScenario.launch<MainActivity>(intent).use {
            rule.waitUntil(10_000) { rule.onAllNodesWithTextCount("Importer « Sortie du dimanche »") > 0 }
        }
    }

    private fun androidx.compose.ui.test.junit4.ComposeTestRule.onAllNodesWithTextCount(text: String) =
        onAllNodes(androidx.compose.ui.test.hasText(text)).fetchSemanticsNodes().size
}
