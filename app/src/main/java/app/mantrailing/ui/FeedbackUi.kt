package app.mantrailing.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import app.mantrailing.feedback.AppInfo
import app.mantrailing.feedback.Feedback
import app.mantrailing.feedback.FeedbackCategory
import app.mantrailing.feedback.FeedbackDraft
import app.mantrailing.feedback.FeedbackOutcome
import kotlinx.coroutines.launch

/**
 * Paramètres › Signaler un problème : un bug ou une idée, envoyé à l'équipe qui développe l'appli (ticket GitHub
 * public, créé par le serveur Mantrailing). Pas besoin de compte. Le texte reste dans le formulaire si l'envoi échoue.
 */
@Composable
fun FeedbackSetting(
    onSend: suspend (FeedbackDraft) -> FeedbackOutcome,
    app: AppInfo = remember { AppInfo.current() },
) {
    var category by rememberSaveable { mutableStateOf(FeedbackCategory.BUG) }
    var title by rememberSaveable { mutableStateOf("") }
    var description by rememberSaveable { mutableStateOf("") }
    var screenshot by rememberSaveable { mutableStateOf<String?>(null) }
    var sending by remember { mutableStateOf(false) }
    var outcome by remember { mutableStateOf<FeedbackOutcome?>(null) }
    val scope = rememberCoroutineScope()
    val uriHandler = LocalUriHandler.current
    val pickImage = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) screenshot = uri.toString()
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        val sent = outcome as? FeedbackOutcome.Sent
        if (sent != null) {
            Text(
                "Merci ! Votre signalement n° ${sent.number} est arrivé à l'équipe qui développe l'appli.",
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.testTag("feedback-status"),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { uriHandler.openUri(sent.url) }, modifier = Modifier.testTag("feedback-follow")) { Text("Suivre sur GitHub") }
                TextButton(
                    onClick = {
                        title = ""
                        description = ""
                        screenshot = null
                        outcome = null
                    },
                    modifier = Modifier.testTag("feedback-another"),
                ) { Text("Signaler autre chose") }
            }
            return@Column
        }

        Text(
            "Un bug, une idée ? Votre message arrive directement à l'équipe qui développe Mantrailing. Il devient un ticket " +
                "public sur GitHub : n'y mettez ni votre nom, ni votre adresse, ni vos lieux d'entraînement.",
            style = MaterialTheme.typography.bodyMedium,
        )
        Column(Modifier.selectableGroup()) {
            FeedbackCategory.entries.forEach {
                RadioChoice(it.label, it.detail, category == it, "feedback-${it.wire}") { category = it }
            }
        }
        OutlinedTextField(
            value = title,
            onValueChange = { title = it.take(120) },
            label = { Text("Titre") },
            supportingText = { Text("En une phrase : « La carte reste grise après une recherche »") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag("feedback-title"),
        )
        OutlinedTextField(
            value = description,
            onValueChange = { description = it.take(5000) },
            label = { Text("Description") },
            supportingText = {
                Text(
                    if (category == FeedbackCategory.BUG) "Ce que vous faisiez, ce qui s'est passé, ce que vous attendiez."
                    else "Ce qui vous aiderait, et dans quelle situation.",
                )
            },
            minLines = 4,
            modifier = Modifier.fillMaxWidth().testTag("feedback-description"),
        )
        if (screenshot == null) {
            OutlinedButton(
                onClick = { pickImage.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                modifier = Modifier.testTag("feedback-screenshot"),
            ) { Text("Joindre une capture d'écran") }
        } else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Capture d'écran jointe", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f).testTag("feedback-screenshot-attached"))
                TextButton(onClick = { screenshot = null }, modifier = Modifier.testTag("feedback-screenshot-remove")) { Text("Retirer") }
            }
            Text(
                "Elle sera visible par tous avec le ticket : vérifiez que la carte ne montre pas un lieu personnel (domicile…).",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        (outcome as? FeedbackOutcome.Failed)?.let {
            Text(it.message, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("feedback-status"))
        }
        Button(
            onClick = {
                sending = true
                outcome = null
                scope.launch {
                    outcome = onSend(FeedbackDraft(category, title, description, screenshot?.let(Uri::parse)))
                    sending = false
                }
            },
            enabled = !sending && Feedback.canSend(title, description),
            modifier = Modifier.fillMaxWidth().testTag("feedback-send"),
        ) { Text(if (sending) "Envoi…" else "Envoyer") }
        Text(
            "Envoyé avec : ${app.text}. Rien d'autre (ni compte, ni position).",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.testTag("feedback-app-info"),
        )
    }
}
