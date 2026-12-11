package app.mantrailing.ui

import kotlinx.coroutines.launch
import androidx.compose.runtime.rememberCoroutineScope
import app.mantrailing.update.UpdateState
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import kotlinx.coroutines.delay
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.RadioButton
import androidx.compose.ui.semantics.Role
import app.mantrailing.BuildConfig
import app.mantrailing.UiState
import app.mantrailing.feedback.FeedbackDraft
import app.mantrailing.feedback.FeedbackOutcome
import app.mantrailing.offline.OfflineZone
import app.mantrailing.offline.offlineSummary
import app.mantrailing.session.NoteType
import app.mantrailing.session.TrackSource
import app.mantrailing.session.Dog

const val PRIVACY_POLICY_URL = "https://djkspr.github.io/mantrailing-site/politique-confidentialite.html"

data class SettingsActions(
    val onBack: () -> Unit = {},
    val onLogin: (String, String) -> Unit = { _, _ -> },
    /** Réimporte les chiens du compte Tractive. */
    val onSyncDogs: () -> Unit = {},
    val onAddDog: (String) -> Unit = {},
    val onRenameDog: (Dog, String) -> Unit = { _, _ -> },
    val onDeleteDog: (Dog) -> Unit = {},
    val onSelectDog: (Dog) -> Unit = {},
    /** Partage un chien avec une équipe, ou le reprend en perso. */
    val onMoveDog: (Dog, String?) -> Unit = { _, _ -> },
    /** Progrès d'un chien. */
    val onDogProgress: (Dog) -> Unit = {},
    val onLogout: () -> Unit = {},
    val onWeenectLogin: (String, String) -> Unit = { _, _ -> },
    val onWeenectLogout: () -> Unit = {},
    /** Réimporte les traceurs du compte Weenect. */
    val onSyncWeenect: () -> Unit = {},
    val onTrackSource: (TrackSource) -> Unit = {},
    val onQuickNotes: (List<NoteType>) -> Unit = {},
    /** Écran d'aide (mode d'emploi). */
    val onOpenHelp: () -> Unit = {},
    val cloud: CloudActions = CloudActions(),
    /** Revoir le tour guidé du premier lancement. */
    val onReplayTour: () -> Unit = {},
    /** Supprime une zone de carte téléchargée. */
    val onDeleteOfflineZone: (OfflineZone) -> Unit = {},
    /** Envoie un signalement (bug ou idée) à l'équipe de l'appli. */
    val onSendFeedback: suspend (FeedbackDraft) -> FeedbackOutcome = { FeedbackOutcome.Failed("Signalement indisponible.") },
)

/** Rubriques des paramètres : chacune a sa page, le menu les résume en une ligne. */
enum class SettingsPage(val title: String, val tag: String) {
    DOGS("Chiens", "dogs"),
    COLLARS("Colliers GPS", "collars"),
    BACKUP("Sauvegarde en ligne", "backup"),
    TEAMS("Équipes", "teams"),
    NOTES("Notes rapides", "notes"),
    OFFLINE("Cartes hors ligne", "offline"),
    FEEDBACK("Signaler un problème", "feedback"),
    ABOUT("À propos", "about"),
}

/** Résumé d'une rubrique, affiché sous son nom dans le menu. */
fun settingsSummary(page: SettingsPage, state: UiState, now: Long): String = when (page) {
    SettingsPage.DOGS -> when {
        state.dogs.isEmpty() -> "Aucun chien : ajoutez-les pour séparer leurs recherches"
        else -> state.dogs.joinToString { if (it.id == state.activeDogId && state.dogs.size > 1) "${it.name} (actif)" else it.name }
    }
    SettingsPage.COLLARS -> {
        val accounts = listOfNotNull("Tractive".takeIf { state.tractive != null }, "Weenect".takeIf { state.weenect != null })
        val collars = state.dogs.any { state.collarSourceOf(it) != null }
        val source = if (collars && state.trackSource != TrackSource.PHONE) "trace par le collier" else "trace par le téléphone"
        (if (accounts.isEmpty()) "Aucun collier connecté" else accounts.joinToString(" et ") + " connecté" + if (accounts.size > 1) "s" else "") + " · $source"
    }
    SettingsPage.BACKUP -> when {
        !state.cloud.available -> "Pas encore disponible"
        state.cloud.email == null -> "Désactivée"
        else -> "Activée" + (if (state.cloud.wifiOnly) " (Wi-Fi seulement)" else "") + " · " +
            syncStatus(state.cloud, now).removeSuffix(".").replaceFirstChar { it.lowercase() }
    }
    SettingsPage.TEAMS -> when {
        state.cloud.email == null -> "Avec la sauvegarde en ligne : famille, club…"
        state.cloud.teams.isEmpty() -> "Aucune équipe"
        else -> state.cloud.teams.joinToString { it.name }
    }
    SettingsPage.OFFLINE -> state.offlineDownload?.let { "Téléchargement en cours · ${it.percent} %" } ?: offlineSummary(state.offlineZones)
    SettingsPage.NOTES -> "${state.quickNotes.size} bouton${if (state.quickNotes.size > 1) "s" else ""} pendant la recherche"
    SettingsPage.FEEDBACK -> "Un bug, une idée : écrivez à l'équipe de l'appli"
    SettingsPage.ABOUT -> "Confidentialité, version ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"
}

/**
 * Paramètres : un menu court (une ligne par rubrique, avec son état), chaque rubrique sur sa propre page.
 * [initialPage] : page ouverte directement (tests, scènes de présentation).
 */
@Composable
fun SettingsScreen(
    state: UiState,
    actions: SettingsActions,
    initialPage: SettingsPage? = null,
    update: UpdateState = UpdateState.None,
    updateActions: UpdateActions = UpdateActions(),
) {
    var page by rememberSaveable { mutableStateOf(initialPage) }
    // Retour du téléphone : d'une rubrique vers le menu.
    BackHandler(enabled = page != null) { page = null }
    // Heure relue chaque minute pour « synchronisé il y a… ».
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(60_000)
            now = System.currentTimeMillis()
        }
    }
    // Barre de titre fixe (le « ← » reste toujours visible) ; seul le contenu défile, depuis le haut à chaque page.
    Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
        Row(Modifier.padding(start = 16.dp, top = 16.dp, end = 16.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(
                onClick = { if (page != null) page = null else actions.onBack() },
                modifier = Modifier.semantics { contentDescription = "Retour" },
            ) { Text("←", style = MaterialTheme.typography.headlineSmall) }
            Text(page?.title ?: "Paramètres", style = MaterialTheme.typography.headlineSmall)
        }
        key(page) {
            Column(
                Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                SettingsPageContent(page, state, actions, now, update, updateActions) { page = it }
            }
        }
    }
}

@Composable
private fun SettingsPageContent(
    page: SettingsPage?,
    state: UiState,
    actions: SettingsActions,
    now: Long,
    update: UpdateState,
    updateActions: UpdateActions,
    onOpen: (SettingsPage?) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        when (page) {
            null -> SettingsMenu(state, now, actions.onOpenHelp) { onOpen(it) }
            SettingsPage.DOGS -> DogsSetting(
                state.dogs, state.activeDogId, actions.onSelectDog, actions.onAddDog, actions.onRenameDog, actions.onDeleteDog,
                teams = state.cloud.teams, onMove = actions.onMoveDog, onProgress = actions.onDogProgress,
            )
            SettingsPage.COLLARS -> CollarsSetting(state, actions)
            SettingsPage.BACKUP -> CloudSetting(state.cloud, now, actions.cloud)
            SettingsPage.TEAMS -> if (state.cloud.email == null) {
                Text(
                    "Les équipes passent par la sauvegarde en ligne : activez-la d'abord pour créer ou rejoindre une équipe.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                OutlinedButton(onClick = { onOpen(SettingsPage.BACKUP) }) { Text("Sauvegarde en ligne") }
            } else {
                TeamsSetting(state.cloud, actions.cloud, state.liveSharing)
            }
            SettingsPage.NOTES -> QuickNotesSetting(state.quickNotes, actions.onQuickNotes)
            SettingsPage.OFFLINE -> OfflineMapsSetting(state.offlineZones, state.offlineDownload, actions.onDeleteOfflineZone)
            SettingsPage.FEEDBACK -> FeedbackSetting(actions.onSendFeedback)
            SettingsPage.ABOUT -> AboutSetting(actions.onReplayTour, update, updateActions)
        }
    }
}

@Composable
private fun SettingsMenu(state: UiState, now: Long, onOpenHelp: () -> Unit, onOpen: (SettingsPage) -> Unit) {
    Column {
        SettingsPage.entries.forEachIndexed { i, page ->
            if (i > 0) HorizontalDivider()
            Row(
                Modifier.fillMaxWidth().clickable(role = Role.Button) { onOpen(page) }.padding(vertical = 14.dp).testTag("settings-${page.tag}"),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(page.title, style = MaterialTheme.typography.titleMedium)
                    Text(
                        settingsSummary(page, state, now),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                    )
                }
                Text("›", style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        // Mode d'emploi : ouvre l'écran d'aide, hors des rubriques de réglages.
        HorizontalDivider()
        Row(
            Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onOpenHelp).padding(vertical = 14.dp).testTag("settings-help"),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("Aide", style = MaterialTheme.typography.titleMedium)
                Text("Mode d'emploi, définitions, tour guidé", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text("›", style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** Colliers GPS : comptes des fabricants, et la source utilisée pour la trace du chien. */
@Composable
private fun CollarsSetting(state: UiState, actions: SettingsActions) {
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        // Un seul message pour les deux comptes (connexion refusée, chiens importés…).
        if (state.busy) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
        state.message?.let {
            Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary, modifier = Modifier.testTag("collars-message"))
        }
        Text("Tractive", style = MaterialTheme.typography.titleMedium)
        if (state.tractive == null) {
            LoginForm(state, actions.onLogin, brand = "Tractive", tagPrefix = "")
        } else {
            val collars = state.dogs.filter { it.hasCollar }
            Card(Modifier.fillMaxWidth().testTag("tractive-account")) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Compte Tractive connecté", style = MaterialTheme.typography.titleMedium)
                    Text(
                        if (collars.isEmpty()) "Aucun chien avec collier." else "Avec collier : ${collars.joinToString { it.name }}",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        OutlinedButton(onClick = actions.onSyncDogs, enabled = !state.busy) { Text("Actualiser les chiens") }
                        TextButton(onClick = actions.onLogout) { Text("Se déconnecter") }
                    }
                }
            }
        }
        HorizontalDivider()
        Text("Weenect", style = MaterialTheme.typography.titleMedium)
        if (state.weenect == null) {
            LoginForm(state, actions.onWeenectLogin, brand = "Weenect", tagPrefix = "weenect-")
        } else {
            val collars = state.dogs.filter { it.weenectTrackerId != null }
            Card(Modifier.fillMaxWidth().testTag("weenect-account")) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Compte Weenect connecté", style = MaterialTheme.typography.titleMedium)
                    Text(
                        if (collars.isEmpty()) "Aucun chien avec traceur." else "Avec traceur : ${collars.joinToString { it.name }}",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        OutlinedButton(onClick = actions.onSyncWeenect, enabled = !state.busy) { Text("Actualiser les chiens") }
                        TextButton(onClick = actions.onWeenectLogout) { Text("Se déconnecter") }
                    }
                }
            }
        }
        Text(
            "Garmin Alpha ou autre GPS : exportez la trace en fichier GPX, puis « Importer un fichier GPX » depuis le menu de l'accueil.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        HorizontalDivider()
        TrackSourceSetting(state, actions.onTrackSource)
    }
}

@Composable
private fun AboutSetting(onReplayTour: () -> Unit, update: UpdateState, updateActions: UpdateActions) {
    val uriHandler = LocalUriHandler.current
    val scope = rememberCoroutineScope()
    // null : pas encore demandé ; vrai : Google Play a répondu ; faux : pas de réponse.
    var answered by remember { mutableStateOf<Boolean?>(null) }
    var checking by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Mantrailing ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})", style = MaterialTheme.typography.titleMedium)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = {
                    checking = true
                    scope.launch {
                        answered = updateActions.onCheck()
                        checking = false
                    }
                },
                enabled = !checking && update !is UpdateState.Downloading,
                modifier = Modifier.testTag("check-update"),
            ) { Text(if (checking) "Recherche…" else "Rechercher une mise à jour") }
            if (checking) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
        }
        updateCheckText(answered, update)?.let { Text(it, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("update-status")) }
        when (update) {
            is UpdateState.Available -> Button(onClick = updateActions.onUpdate, modifier = Modifier.testTag("about-update")) { Text("Mettre à jour") }
            UpdateState.Downloaded -> Button(onClick = updateActions.onInstall, modifier = Modifier.testTag("about-install")) { Text("Redémarrer pour installer") }
            else -> Unit
        }
        TextButton(onClick = onReplayTour, modifier = Modifier.testTag("replay-tour")) { Text("Revoir le tour guidé") }
        TextButton(onClick = { uriHandler.openUri(PRIVACY_POLICY_URL) }) { Text("Politique de confidentialité") }
        Text(
            "Application indépendante, ni affiliée à Tractive ni à Weenect, ni approuvée par eux.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** Résultat d'une recherche de mise à jour, ou de ce que Google Play a déjà signalé ; null : rien à dire. */
fun updateCheckText(answered: Boolean?, update: UpdateState): String? = when (update) {
    is UpdateState.Available -> "Une nouvelle version est disponible sur Google Play (${update.versionCode})."
    is UpdateState.Downloading -> "Téléchargement de la nouvelle version : ${update.percent} %."
    UpdateState.Downloaded -> "Nouvelle version téléchargée : elle s'installe au redémarrage de l'appli."
    UpdateState.None -> when (answered) {
        true -> "Mantrailing est à jour."
        false -> "Google Play ne répond pas : vérifiez la connexion. Une appli installée sans passer par le Play Store ne peut pas être vérifiée ici."
        null -> null
    }
}

@Composable
private fun TrackSourceSetting(state: UiState, onSelect: (TrackSource) -> Unit) {
    // Sans choix enregistré : le collier s'il y en a un, sinon le téléphone (comme au démarrage d'une recherche).
    val collars = state.dogs.any { state.collarSourceOf(it) != null }
    val selected = when {
        !collars -> TrackSource.PHONE
        else -> state.trackSource ?: TrackSource.TRACTIVE
    }
    Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("Trace du chien", style = MaterialTheme.typography.titleMedium)
        Text("Source utilisée pour enregistrer les recherches. Un chien sans collier est toujours suivi au téléphone.", style = MaterialTheme.typography.bodySmall)
        SourceOption(
            label = "Collier du chien",
            detail = if (collars) "Tractive (mode LIVE) ou Weenect (super live), activé automatiquement pendant la recherche." else "Connecte d'abord un compte Tractive ou Weenect ci-dessus.",
            selected = selected == TrackSource.TRACTIVE,
            enabled = collars,
            onClick = { onSelect(TrackSource.TRACTIVE) },
        )
        SourceOption(
            label = "GPS du téléphone",
            detail = "Le téléphone du maître-chien, à quelques mètres du chien au bout de la longe.",
            selected = selected == TrackSource.PHONE,
            enabled = true,
            onClick = { onSelect(TrackSource.PHONE) },
        )
    }
}

@Composable
private fun SourceOption(label: String, detail: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null, enabled = enabled)
        Column(Modifier.padding(start = 8.dp)) {
            Text(label, style = MaterialTheme.typography.bodyLarge)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun LoginForm(state: UiState, onLogin: (String, String) -> Unit, brand: String, tagPrefix: String) {
    var email by rememberSaveable { mutableStateOf("") }
    var password by rememberSaveable { mutableStateOf("") }
    val canSubmit = email.isNotBlank() && password.isNotEmpty() && !state.busy

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            "Connecte ton compte $brand pour récupérer la trace GPS du collier. " +
                "Le mot de passe n'est pas conservé : seul un jeton de connexion reste sur le téléphone.",
            style = MaterialTheme.typography.bodyMedium,
        )
        OutlinedTextField(
            value = email, onValueChange = { email = it },
            label = { Text("Email $brand") }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Next),
            modifier = Modifier.fillMaxWidth().testTag("${tagPrefix}email"),
        )
        OutlinedTextField(
            value = password, onValueChange = { password = it },
            label = { Text("Mot de passe") }, singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
            modifier = Modifier.fillMaxWidth().testTag("${tagPrefix}password"),
        )
        Button(onClick = { onLogin(email, password) }, enabled = canSubmit, modifier = Modifier.fillMaxWidth().testTag("${tagPrefix}login")) {
            if (state.busy) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp) else Text("Se connecter")
        }
    }
}

