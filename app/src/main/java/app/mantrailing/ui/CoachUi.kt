package app.mantrailing.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import app.mantrailing.UiState
import app.mantrailing.session.Dog
import app.mantrailing.session.SearchNote
import app.mantrailing.sync.LiveSearch
import app.mantrailing.sync.Team
import app.mantrailing.track.pathLengthMeters
import kotlinx.coroutines.delay
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val hourFormat = DateTimeFormatter.ofPattern("HH:mm", Locale.FRENCH)
private fun hourOf(epochSeconds: Long) = hourFormat.format(Instant.ofEpochSecond(epochSeconds).atZone(ZoneId.systemDefault()))

/**
 * Mode coach : choix de la recherche à coacher. En direct, la trace du chien s'affiche et les notes arrivent au
 * maître-chien pendant la recherche ; sans réseau, les notes rejoignent sa recherche ensuite (même équipe, même chien).
 */
@Composable
fun CoachStartDialog(
    teams: List<Team>,
    dogs: List<Dog>,
    liveSearches: List<LiveSearch>?,
    liveFailed: Boolean,
    onLoadLive: (teamId: String) -> Unit,
    onStart: (teamId: String, dogName: String, dogId: String?, live: LiveSearch?) -> Unit,
    onDismiss: () -> Unit,
) {
    if (teams.isEmpty()) {
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text("Coacher une recherche") },
            text = {
                Text(
                    "Le coach et le maître-chien doivent être dans la même équipe : activez la sauvegarde en ligne, " +
                        "puis créez une équipe ou rejoignez la sienne (Paramètres › Équipes).",
                )
            },
            confirmButton = { TextButton(onClick = onDismiss) { Text("OK") } },
        )
        return
    }
    var teamId by rememberSaveable { mutableStateOf(teams.first().id) }
    var liveId by rememberSaveable { mutableStateOf<String?>(null) }
    val teamDogs = dogs.filter { it.spaceId == teamId }
    var dogId by rememberSaveable(teamId) { mutableStateOf(teamDogs.firstOrNull()?.id) }
    var typedName by rememberSaveable { mutableStateOf("") }
    LaunchedEffect(teamId) { onLoadLive(teamId) }
    // Une seule recherche en cours : choisie d'office.
    LaunchedEffect(liveSearches) { if (liveId == null && liveSearches?.size == 1) liveId = liveSearches.single().id }
    val live = liveSearches?.find { it.id == liveId }
    val dogName = teamDogs.find { it.id == dogId }?.name ?: typedName.trim()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Coacher une recherche") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Vos notes, prises sur ce téléphone, rejoignent la recherche du chien, placées sur sa trace.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (teams.size > 1) {
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        teams.forEach { team ->
                            FilterChip(selected = team.id == teamId, onClick = { teamId = team.id; liveId = null }, label = { Text(team.name) })
                        }
                    }
                }
                Text("Recherches en cours", style = MaterialTheme.typography.labelLarge)
                Column(Modifier.selectableGroup()) {
                    when {
                        liveSearches == null -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                            Text("Recherche des recherches en cours…", style = MaterialTheme.typography.bodySmall)
                        }
                        liveFailed -> Text(
                            "Pas de réseau : coachez sans le direct, vos notes rejoindront la recherche ensuite.",
                            style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("coach-offline"),
                        )
                        liveSearches.isEmpty() -> Text(
                            "Aucune recherche en cours dans l'équipe pour l'instant.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    liveSearches.orEmpty().forEach { s ->
                        RadioChoice(
                            "${s.dogName} · ${s.handlerName}", "En direct, depuis ${hourOf(s.startedAt)}",
                            liveId == s.id, "coach-live-${s.id}",
                        ) { liveId = s.id }
                    }
                    RadioChoice("Sans le direct", "Notes seules, rattachées ensuite à la recherche", liveId == null, "coach-no-live") { liveId = null }
                }
                if (live == null) {
                    Text("Chien coaché", style = MaterialTheme.typography.labelLarge)
                    if (teamDogs.isNotEmpty()) {
                        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            teamDogs.forEach { dog -> FilterChip(selected = dog.id == dogId, onClick = { dogId = dog.id }, label = { Text(dog.name) }) }
                            FilterChip(selected = dogId == null, onClick = { dogId = null }, label = { Text("Autre") })
                        }
                    }
                    if (dogId == null) {
                        OutlinedTextField(
                            typedName, { typedName = it.take(60) }, label = { Text("Nom du chien") }, singleLine = true,
                            modifier = Modifier.fillMaxWidth().testTag("coach-dog-name"),
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onStart(teamId, live?.dogName ?: dogName, dogId.takeIf { live == null }, live) },
                enabled = live != null || dogName.isNotEmpty(),
                modifier = Modifier.testTag("coach-start"),
            ) { Text("Coacher") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Annuler") } },
    )
}

/** Coaching en cours : chien, direct ou non, et fin. */
@Composable
fun CoachBanner(state: UiState, onStop: () -> Unit) {
    val coaching = state.coaching ?: return
    var now by remember { mutableLongStateOf(Instant.now().epochSecond) }
    LaunchedEffect(coaching.id) {
        while (true) {
            now = Instant.now().epochSecond
            delay(1_000)
        }
    }
    val live = state.coachLive
    Surface(color = MaterialTheme.colorScheme.tertiaryContainer, shape = MaterialTheme.shapes.medium, modifier = Modifier.testTag("coaching")) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                "Coaching de ${coaching.dogName} · ${formatDuration((now - coaching.startedAt).coerceAtLeast(0))}",
                style = MaterialTheme.typography.titleMedium,
            )
            Text(coachStatusText(coaching.handlerName, live, coaching.dogName, now), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("coach-status"))
            Button(onClick = onStop, enabled = !state.busy, modifier = Modifier.fillMaxWidth().testTag("coach-stop")) { Text("Terminer le coaching") }
        }
    }
}

/** « En direct · recherche de Julie · 820 m, il y a 4 s », ou l'explication du mode sans direct. */
fun coachStatusText(handlerName: String?, live: app.mantrailing.CoachLive?, dogName: String, now: Long): String = when {
    live == null -> "Sans le direct : vos notes rejoindront la recherche de $dogName dans l'équipe, une fois synchronisées."
    live.ended -> "${handlerName ?: "Le maître-chien"} a terminé la recherche : terminez le coaching pour garder vos notes."
    live.track.isEmpty() && live.online -> "En direct avec ${handlerName ?: "le maître-chien"} · en attente de la trace du chien…"
    !live.online -> "Réseau perdu : vos notes partiront dès qu'il revient (et rejoindront la recherche dans tous les cas)."
    else -> {
        val ago = now - live.track.last().time
        "En direct avec ${handlerName ?: "le maître-chien"} · ${formatDistance(pathLengthMeters(live.track))} · " +
            if (ago < 60) "position il y a ${ago.coerceAtLeast(0)} s" else "position il y a ${formatDuration(ago)}"
    }
}

/** Côté maître-chien : recherche suivie en direct, et dernière note reçue d'un coach. */
@Composable
fun LiveCoachLine(online: Boolean, notes: List<SearchNote>) {
    val last = notes.lastOrNull()
    if (!online && last == null) return
    Column(Modifier.testTag("live-coach")) {
        if (online) Text("Suivie en direct par l'équipe", style = MaterialTheme.typography.bodySmall)
        last?.let {
            Text(
                "Coach ${it.author ?: ""} à ${hourOf(it.time)} : ${it.detail.substringBefore(" (coach :")}".replace("  ", " "),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.tertiary,
            )
        }
    }
}
