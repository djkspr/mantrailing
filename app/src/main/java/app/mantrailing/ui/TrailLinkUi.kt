package app.mantrailing.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import app.mantrailing.session.LaidTrail
import app.mantrailing.session.TrailSession

/**
 * Piste du traceur à associer à une recherche déjà faite : posée sur un autre téléphone de l'équipe et arrivée après
 * le départ du chien, ou mauvaise piste choisie au départ. [candidates] : pistes du même espace, posées avant.
 */
@Composable
fun TrailLinkDialog(
    session: TrailSession,
    candidates: List<LaidTrail>,
    teamName: String?,
    onLink: (trailId: String?) -> Unit,
    onDismiss: () -> Unit,
) {
    var trailId by rememberSaveable { mutableStateOf(session.trailId ?: candidates.firstOrNull()?.id) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (session.trailId == null) "Associer la piste du traceur" else "Piste suivie") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    if (candidates.isEmpty()) {
                        "Aucune piste posée dans les 48 h avant cette recherche" +
                            (teamName?.let { " pour « $it »" } ?: " dans l'espace perso") +
                            ". Une piste posée sur un autre téléphone apparaît ici une fois synchronisée."
                    } else {
                        "Pistes posées avant le départ du chien" + (teamName?.let { " pour « $it »" } ?: "") +
                            " : la trace du chien sera comparée à celle choisie."
                    },
                    style = MaterialTheme.typography.bodyMedium,
                )
                Column(Modifier.selectableGroup()) {
                    candidates.forEach { trail ->
                        RadioChoice(
                            "Posée ${formatSessionDate(trail.startedAt)}" + (trail.laidBy?.let { " par $it" } ?: ""),
                            formatDistance(trailLength(trail)) + " · " + formatDuration(session.startedAt - trail.endedAt) + " avant le départ",
                            trailId == trail.id, "link-trail-${trail.id}",
                        ) { trailId = trail.id }
                    }
                    if (session.trailId != null) RadioChoice("Sans piste", null, trailId == null, "link-no-trail") { trailId = null }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onLink(trailId) },
                enabled = trailId != session.trailId,
                modifier = Modifier.testTag("link-trail-confirm"),
            ) { Text(if (trailId == null) "Retirer la piste" else "Associer") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Annuler") } },
    )
}
