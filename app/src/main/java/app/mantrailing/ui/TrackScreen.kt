package app.mantrailing.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.mantrailing.TimeRange
import app.mantrailing.UiState
import app.mantrailing.demo.DemoSession
import app.mantrailing.offline.AVERAGE_TILE_BYTES
import app.mantrailing.offline.Area
import app.mantrailing.offline.OFFLINE_MAX_TILES
import app.mantrailing.offline.OfflineDownload
import app.mantrailing.offline.downloadArea
import app.mantrailing.offline.estimateTiles
import app.mantrailing.offline.formatBytes
import app.mantrailing.recording.corridorText
import app.mantrailing.session.Dog
import app.mantrailing.session.LAYING_CATEGORIES
import app.mantrailing.session.LAYING_QUICK_NOTES
import app.mantrailing.session.LaidTrail
import app.mantrailing.session.NoteCategory
import app.mantrailing.session.NoteType
import app.mantrailing.session.RecordingKind
import app.mantrailing.session.SEARCH_CATEGORIES
import app.mantrailing.session.SearchNote
import app.mantrailing.session.TrackSource
import app.mantrailing.session.locateNotes
import app.mantrailing.session.trailCandidates
import app.mantrailing.sync.LiveSearch
import app.mantrailing.track.CORRIDOR_CHOICES
import app.mantrailing.track.CorridorStatus
import app.mantrailing.track.DEFAULT_CORRIDOR_METERS
import app.mantrailing.track.TrackStats
import app.mantrailing.track.TrailDeviation
import app.mantrailing.track.pathLengthMeters
import app.mantrailing.update.UpdateState
import kotlinx.coroutines.delay
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

private val DATE_FORMAT = DateTimeFormatter.ofPattern("EEE d MMM", Locale.FRENCH)
private val TIME_FORMAT = DateTimeFormatter.ofPattern("HH:mm")

data class TrackActions(
    val onRangeChange: (TimeRange) -> Unit = {},
    val onLoad: () -> Unit = {},
    val onLive: (Boolean) -> Unit = {},
    val onOpenSettings: () -> Unit = {},
    /** Choisir le chien qui va chercher. */
    val onSelectDog: (Dog) -> Unit = {},
    val onStartDemo: () -> Unit = {},
    val onExitDemo: () -> Unit = {},
    val onDismissMessage: () -> Unit = {},
    /** Démarrer la recherche du chien. */
    val onStartRecording: () -> Unit = {},
    /** Le traceur commence à poser la piste. */
    val onLayTrail: () -> Unit = {},
    /** Démarrer la recherche directement sur la piste affichée. */
    val onStartSearchOnTrail: (LaidTrail) -> Unit = {},
    /** Terminer l'enregistrement ; pour une recherche, avec son issue (Trouvé…) ajoutée aux notes. */
    val onStopRecording: (NoteType?) -> Unit = {},
    val onOpenSessions: () -> Unit = {},
    val onCloseSession: () -> Unit = {},
    /** Rapport PDF de la recherche ou de la piste affichée. */
    val onExportPdf: () -> Unit = {},
    /** Fichier GPX de la recherche ou de la piste affichée. */
    val onExportGpx: () -> Unit = {},
    /** Carnet d'entraînement de la recherche ou de la piste affichée. */
    val onOpenLog: () -> Unit = {},
    /** Associer à la recherche affichée la piste du traceur (null : la retirer). */
    val onLinkTrail: (String?) -> Unit = {},
    /** Mode coach : recherches en cours dans une équipe, début et fin du coaching. */
    val onLoadLiveSearches: (teamId: String) -> Unit = {},
    val onStartCoaching: (teamId: String, dogName: String, dogId: String?, live: LiveSearch?) -> Unit = { _, _, _, _ -> },
    val onFinishCoaching: () -> Unit = {},
    /** Choisir un fichier GPX à importer (Garmin, autre appareil ou appli). */
    val onImportGpx: () -> Unit = {},
    /** Écran d'aide (mode d'emploi). */
    val onOpenHelp: () -> Unit = {},
    /** Télécharger le plan IGN de la zone affichée, pour l'usage sans réseau. */
    val onDownloadArea: (Area) -> Unit = {},
    val onCancelDownload: () -> Unit = {},
    val onAddNote: (NoteType, String?) -> Unit = { _, _ -> },
    val onUndoNote: () -> Unit = {},
    val onUpdateNote: (SearchNote) -> Unit = {},
    val onDeleteNote: (SearchNote) -> Unit = {},
    /** Précision ajoutée à la dernière note posée (danger, point d'attention du traceur). */
    val onCommentLastNote: (String) -> Unit = {},
    /** Tour guidé terminé ou passé : il ne sera plus montré au lancement. */
    val onFinishTour: () -> Unit = {},
)

/** Écran d'accueil : la carte, la pose d'une piste, la recherche en cours, ou une piste / recherche enregistrée. */
@Composable
fun TrackScreen(
    state: UiState,
    actions: TrackActions,
    update: UpdateState = UpdateState.None,
    updateActions: UpdateActions = UpdateActions(),
) {
    var menuOpen by remember { mutableStateOf(false) }
    // Zone affichée par la carte, et zone proposée au téléchargement (confirmation).
    var visibleArea by remember { mutableStateOf<Area?>(null) }
    var askDownload by remember { mutableStateOf<Area?>(null) }
    var linkTrail by remember { mutableStateOf(false) }
    var askCoach by remember { mutableStateOf(false) }
    var showPeriod by rememberSaveable { mutableStateOf(false) }
    var showAllNotes by rememberSaveable { mutableStateOf(false) }
    var showNotesList by rememberSaveable { mutableStateOf(false) }
    var editedNoteId by rememberSaveable { mutableStateOf<String?>(null) }
    var askOutcome by rememberSaveable { mutableStateOf(false) }
    // Signalement du traceur à préciser, et signalement affiché (lecture seule).
    var detailFor by rememberSaveable { mutableStateOf<NoteType?>(null) }
    var trailNoteId by rememberSaveable { mutableStateOf<String?>(null) }
    // Départ du chien, pour situer les notes dans le temps.
    val notesStart = state.openedSession?.startedAt ?: DemoSession.segments.first().first().time
    val title = when {
        state.demo -> "${DemoSession.DOG_NAME} (démo)"
        state.openedSession != null -> state.openedSession.dogName
        state.openedTrail != null -> "Piste posée"
        state.recording != null && state.recording.kind == RecordingKind.SEARCH -> state.recording.dogName
        else -> state.activeDog?.name ?: "Mantrailing"
    }
    // Accueil sans rien d'ouvert : le titre permet de choisir le chien qui va chercher.
    val choosingDog = state.dogs.isNotEmpty() && !state.demo && state.recording == null &&
        state.openedSession == null && state.openedTrail == null
    // Tour guidé du premier lancement : jamais pendant un enregistrement ni dans la démo.
    val touring = state.showTour && state.recording == null && !state.demo
    val tourRegistry = remember { TourRegistry() }
    CompositionLocalProvider(LocalTourRegistry provides tourRegistry.takeIf { touring }) {
    Box(Modifier.fillMaxSize()) {
    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (choosingDog) {
                    DogPicker(state.dogs, state.activeDog, actions.onSelectDog, actions.onOpenSettings, Modifier.weight(1f).tourTarget(TourTarget.TITLE))
                } else {
                    Text(title, style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f).tourTarget(TourTarget.TITLE))
                }
                if (state.connected && !state.demo && state.recording == null) {
                    OutlinedButton(onClick = { actions.onLive(true) }, enabled = !state.busy) { Text("Activer LIVE") }
                }
                Box {
                    TextButton(onClick = { menuOpen = true }, modifier = Modifier.tourTarget(TourTarget.MENU).semantics { contentDescription = "Menu" }) { Text("⋮") }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        DropdownMenuItem(text = { Text("Mes pistes") }, onClick = { menuOpen = false; actions.onOpenSessions() })
                        if (state.recording == null && !state.demo) {
                            if (state.coaching == null) {
                                DropdownMenuItem(
                                    text = { Text("Coacher une recherche") },
                                    onClick = { menuOpen = false; askCoach = true },
                                    modifier = Modifier.testTag("menu-coach"),
                                )
                            }
                            DropdownMenuItem(text = { Text("Importer un fichier GPX") }, onClick = { menuOpen = false; actions.onImportGpx() })
                            DropdownMenuItem(
                                text = { Text("Télécharger cette zone") },
                                enabled = visibleArea != null && state.offlineDownload == null,
                                onClick = { menuOpen = false; askDownload = visibleArea },
                            )
                        }
                        if (state.connected && !state.demo) {
                            DropdownMenuItem(
                                text = { Text(if (showPeriod) "Masquer la recherche par période" else "Trace du collier sur une période") },
                                onClick = { menuOpen = false; showPeriod = !showPeriod },
                            )
                            DropdownMenuItem(text = { Text("Arrêter le LIVE") }, onClick = { menuOpen = false; actions.onLive(false) })
                        }
                        if (state.demo) {
                            DropdownMenuItem(text = { Text("Quitter la démo") }, onClick = { menuOpen = false; actions.onExitDemo() })
                        } else if (state.recording == null) {
                            DropdownMenuItem(text = { Text("Séance de démonstration") }, onClick = { menuOpen = false; actions.onStartDemo() })
                        }
                        DropdownMenuItem(text = { Text("Paramètres") }, onClick = { menuOpen = false; actions.onOpenSettings() })
                        DropdownMenuItem(text = { Text("Aide") }, onClick = { menuOpen = false; actions.onOpenHelp() })
                    }
                }
            }
            UpdateBanner(update, recording = state.recording != null, actions = updateActions)
            when {
                state.coaching != null -> {
                    CoachBanner(state, actions.onFinishCoaching)
                    QuickNotesBar(
                        state.quickNotes, state.coachNotes, state.coaching.startedAt,
                        onAdd = { actions.onAddNote(it, null) }, onOther = { showAllNotes = true }, onUndo = actions.onUndoNote,
                    )
                }
                state.recording != null -> {
                    RecordingBanner(state) {
                        // Issue de la recherche demandée, sauf si elle a déjà été notée.
                        val searching = state.recording.kind == RecordingKind.SEARCH
                        if (searching && state.recordingNotes.none { it.type.category == NoteCategory.END }) askOutcome = true
                        else actions.onStopRecording(null)
                    }
                    if (state.recording.kind == RecordingKind.SEARCH) {
                        QuickNotesBar(
                            state.quickNotes, state.recordingNotes, state.recording.startedAt,
                            onAdd = { actions.onAddNote(it, null) }, onOther = { showAllNotes = true }, onUndo = actions.onUndoNote,
                        )
                    } else {
                        // Le traceur signale ce que le maître-chien devra savoir ; précision proposée pour un danger.
                        QuickNotesBar(
                            LAYING_QUICK_NOTES, state.recordingNotes, state.recording.startedAt,
                            onAdd = { type ->
                                actions.onAddNote(type, null)
                                if (type.isWarning) detailFor = type
                            },
                            onOther = { showAllNotes = true }, onUndo = actions.onUndoNote,
                        )
                    }
                }
                state.demo -> InfoBar(
                    "Séance de démonstration : données fictives. Piste de ${formatDuration(DemoSession.segments.first().first().time - DemoSession.trailEndedAt)}.",
                    "Quitter" to actions.onExitDemo,
                )
                state.openedSession != null -> InfoBar(
                    buildString {
                        append("Recherche du ${formatSessionDate(state.openedSession.startedAt)} · ${sourceLabel(state.openedSession.source)}")
                        state.openedSession.trailAgeSeconds?.let { append(" · piste de ${formatDuration(it)}") }
                        state.openedSession.corridorMeters?.let { m ->
                            val exits = state.openedSession.corridorExits ?: 0
                            append("\nMode formateur : couloir de $m m · $exits sortie${if (exits > 1) "s" else ""}")
                        }
                        state.openedSession.weather?.let { append("\nMétéo au départ : ${it.summary}") }
                        state.openedSession.trailWeather?.let { append("\nPendant la pose : ${it.summary}") }
                        state.openedSession.log?.summary?.takeIf { it.isNotEmpty() }?.let { append("\nCarnet : $it") }
                        // Piste posée sur un autre téléphone, arrivée après le départ du chien : à associer.
                        if (state.openedSession.trailId == null && trailCandidates(state.openedSession, state.trails).isNotEmpty()) {
                            append("\nUne piste posée avant cette recherche est disponible : « Piste » pour l'associer.")
                        }
                    },
                    "Piste" to { linkTrail = true },
                    "Carnet" to actions.onOpenLog,
                    "Fermer" to actions.onCloseSession,
                    export = { ExportMenu(state.exporting, actions) },
                )
                state.openedTrail != null -> InfoBar(
                    "Piste posée le ${formatSessionDate(state.openedTrail.startedAt)}" +
                        (state.openedTrail.weather?.let { "\nMétéo pendant la pose : ${it.summary}" } ?: "") +
                        (state.openedTrail.log?.summary?.takeIf { it.isNotEmpty() }?.let { "\nCarnet : $it" } ?: ""),
                    "Carnet" to actions.onOpenLog,
                    "Lancer la recherche" to { actions.onStartSearchOnTrail(state.openedTrail) },
                    "Fermer" to actions.onCloseSession,
                    export = { ExportMenu(state.exporting, actions) },
                )
                else -> {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = actions.onLayTrail, enabled = !state.busy,
                            modifier = Modifier.weight(1f).testTag("lay").tourTarget(TourTarget.LAY),
                        ) { Text("Poser une piste") }
                        Button(
                            onClick = actions.onStartRecording, enabled = !state.busy,
                            modifier = Modifier.weight(1f).testTag("record").tourTarget(TourTarget.RECORD),
                        ) { Text("Démarrer une recherche") }
                    }
                    if (state.connected && showPeriod) {
                        RangePicker(state.range, actions.onRangeChange)
                        OutlinedButton(
                            onClick = actions.onLoad, enabled = !state.busy && state.range.isValid,
                            modifier = Modifier.fillMaxWidth().testTag("load"),
                        ) {
                            if (state.busy) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp) else Text("Afficher la trace du collier")
                        }
                    }
                }
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            // Pendant la pose, la piste se dessine au fil des pas, avec les signalements déjà placés.
            val laying = state.recording?.kind == RecordingKind.TRAIL
            val layingNotes = remember(laying, state.recordingNotes, state.recordingTrack) {
                if (laying) locateNotes(state.recordingNotes, state.recordingTrack) else emptyList()
            }
            // Mode formateur : piste visible avec son couloir, trace de l'équipe en direct, la carte la suit.
            val corridorMeters = state.recording?.corridorMeters
            TrackMap(
                if (corridorMeters != null) listOf(state.recordingTrack).filter { it.isNotEmpty() } else state.segments,
                Modifier.fillMaxSize(), trail = if (laying) state.recordingTrack else state.trailLine,
                notes = state.notes + state.trailNotes + layingNotes, follow = laying || corridorMeters != null || state.coachLive != null,
                corridorMeters = corridorMeters,
                onNoteClick = { note -> if (state.trailNotes.any { it.id == note.id }) trailNoteId = note.id else editedNoteId = note.id },
                onVisibleArea = { visibleArea = it },
            )
            state.offlineDownload?.let { OfflineProgress(it, actions.onCancelDownload, Modifier.align(Alignment.TopStart).padding(8.dp)) }
            val idle = !state.demo && state.recording == null && state.coaching == null && state.openedSession == null && state.openedTrail == null && state.segments.isEmpty()
            if (state.tractive == null && state.dogs.isEmpty() && idle && !touring) Welcome(actions, Modifier.align(Alignment.Center))
            state.message?.let { msg ->
                Surface(
                    onClick = actions.onDismissMessage,
                    color = MaterialTheme.colorScheme.inverseSurface,
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.align(Alignment.BottomCenter).padding(12.dp),
                ) { Text(msg, Modifier.padding(12.dp), color = MaterialTheme.colorScheme.inverseOnSurface) }
            }
        }
        val deviation = remember(state.trailLine, state.segments) { TrailDeviation.of(state.trailLine, state.segments.flatten()) }
        when {
            state.stats != null && state.stats.pointCount > 0 -> StatsPanel(state.stats, deviation, state.notes.size) { showNotesList = true }
            state.openedTrail != null -> TrailPanel(state.openedTrail)
        }
    }
    if (touring) GuidedTourOverlay(tourRegistry, actions.onFinishTour)
    }
    }
    if (askOutcome) {
        OutcomeDialog(onFinish = { askOutcome = false; actions.onStopRecording(it) }, onDismiss = { askOutcome = false })
    }
    if (askCoach) {
        CoachStartDialog(
            teams = state.cloud.teams.takeIf { state.cloud.enabled }.orEmpty(),
            dogs = state.dogs,
            liveSearches = state.liveSearches,
            liveFailed = state.liveSearchesFailed,
            onLoadLive = actions.onLoadLiveSearches,
            onStart = { team, dog, dogId, live -> askCoach = false; actions.onStartCoaching(team, dog, dogId, live) },
            onDismiss = { askCoach = false },
        )
    }
    if (linkTrail && state.openedSession != null) {
        TrailLinkDialog(
            session = state.openedSession,
            candidates = trailCandidates(state.openedSession, state.trails),
            teamName = state.openedSession.spaceId?.let(state.cloud::spaceName),
            onLink = { linkTrail = false; actions.onLinkTrail(it) },
            onDismiss = { linkTrail = false },
        )
    }
    askDownload?.let { area ->
        OfflineDownloadDialog(area, onConfirm = { askDownload = null; actions.onDownloadArea(it) }, onDismiss = { askDownload = null })
    }
    if (showAllNotes) {
        val laying = state.recording?.kind == RecordingKind.TRAIL
        AllNotesDialog(
            onPick = { type, comment ->
                actions.onAddNote(type, comment)
                showAllNotes = false
                if (laying && type.isWarning) detailFor = type
            },
            onDismiss = { showAllNotes = false },
            categories = if (laying) LAYING_CATEGORIES else SEARCH_CATEGORIES,
        )
    }
    detailFor?.let { type ->
        WarningDetailDialog(type, onSave = { actions.onCommentLastNote(it); detailFor = null }, onDismiss = { detailFor = null })
    }
    state.trailNotes.find { it.id == trailNoteId }?.let { note ->
        val layingStart = state.openedTrail?.startedAt ?: state.trails.find { it.id == state.openedSession?.trailId }?.startedAt
        TrailNoteDialog(note, layingStart, onDismiss = { trailNoteId = null })
    }
    if (showNotesList) {
        NotesListDialog(state.notes, notesStart, onSelect = { showNotesList = false; editedNoteId = it.id }, onDismiss = { showNotesList = false })
    }
    state.notes.find { it.id == editedNoteId }?.let { note ->
        NoteEditDialog(
            note, notesStart,
            onSave = { actions.onUpdateNote(it); editedNoteId = null },
            onDelete = { actions.onDeleteNote(it); editedNoteId = null },
            onDismiss = { editedNoteId = null },
        )
    }
}

/** « Exporter » : rapport PDF ou fichier GPX, à envoyer ou enregistrer ; « Export… » pendant la création. */
@Composable
private fun ExportMenu(exporting: Boolean, actions: TrackActions) {
    var open by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { open = true }, enabled = !exporting, modifier = Modifier.testTag("export")) {
            Text(if (exporting) "Export…" else "Exporter")
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(text = { Text("Rapport PDF") }, onClick = { open = false; actions.onExportPdf() })
            DropdownMenuItem(text = { Text("Fichier GPX") }, onClick = { open = false; actions.onExportGpx() })
        }
    }
}

/** Avant le premier point retenu : le GPS se cale, on attend avant de partir (sinon le départ serait décalé). */
fun gpsWaitingText(accuracyMeters: Double?, laying: Boolean): String {
    val who = if (laying) "Restez au départ" else "Attendez avant de lancer le chien"
    return if (accuracyMeters == null) "En attente du GPS du téléphone… $who."
    else "GPS en cours de réglage (précision %.0f m) : %s.".format(Locale.FRENCH, accuracyMeters, who.replaceFirstChar { it.lowercase() })
}

@Composable
private fun InfoBar(text: String, vararg actions: Pair<String, () -> Unit>, export: (@Composable () -> Unit)? = null) {
    Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = MaterialTheme.shapes.medium) {
        Column(Modifier.fillMaxWidth().padding(start = 12.dp, top = 8.dp)) {
            Text(text, Modifier.padding(end = 12.dp), style = MaterialTheme.typography.bodyMedium)
            Row(Modifier.align(Alignment.End)) {
                export?.invoke()
                actions.forEach { (label, onClick) -> TextButton(onClick = onClick) { Text(label) } }
            }
        }
    }
}

@Composable
private fun RecordingBanner(state: UiState, onStop: () -> Unit) {
    val recording = state.recording ?: return
    var now by remember { mutableLongStateOf(Instant.now().epochSecond) }
    LaunchedEffect(recording.id) {
        while (true) {
            now = Instant.now().epochSecond
            delay(1_000)
        }
    }
    val laying = recording.kind == RecordingKind.TRAIL
    val elapsed = formatDuration((now - recording.startedAt).coerceAtLeast(0))
    Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = MaterialTheme.shapes.medium, modifier = Modifier.testTag("recording")) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                if (laying) "Pose de la piste · $elapsed · ${formatDistance(pathLengthMeters(state.recordingTrack))}" else "Recherche de ${recording.dogName} · $elapsed",
                style = MaterialTheme.typography.titleMedium,
            )
            recording.spaceId?.let { Text("Pour l'équipe « ${state.cloud.spaceName(it)} »", style = MaterialTheme.typography.bodySmall) }
            Text(
                when {
                    recording.source == TrackSource.PHONE && state.recordingPoints == 0 -> gpsWaitingText(state.gpsAccuracy, laying)
                    laying -> "Parcours du traceur au GPS du téléphone · ${state.recordingPoints} positions"
                    recording.source == TrackSource.PHONE -> "GPS du téléphone · ${state.recordingPoints} positions"
                    recording.source == TrackSource.WEENECT -> "Collier Weenect (super live) · trace récupérée à l'arrivée"
                    else -> "Collier Tractive (mode LIVE) · trace récupérée à l'arrivée"
                },
                style = MaterialTheme.typography.bodyMedium,
            )
            if (!laying) {
                val trail = recording.trailId?.let { id -> state.trails.find { it.id == id } }
                Text(
                    trail?.let {
                        "Sur la piste posée il y a ${formatDuration((recording.startedAt - it.endedAt).coerceAtLeast(0))}" +
                            if (recording.instructor) "" else " (affichée à l'arrivée)"
                    } ?: "Sans piste enregistrée",
                    style = MaterialTheme.typography.bodySmall,
                )
                recording.corridorMeters?.let { CorridorBanner(it, state.corridor) }
                // Recherche d'équipe : suivie en direct, notes des coachs reçues pendant la recherche.
                if (recording.spaceId != null) LiveCoachLine(state.liveOnline, state.liveCoachNotes)
                // Dangers et points d'attention signalés par le traceur : annoncés, sans montrer le tracé.
                trail?.warnings?.takeIf { it.isNotEmpty() }?.let { TrailWarnings(it, trail.startedAt) }
            }
            Button(onClick = onStop, enabled = !state.busy, modifier = Modifier.fillMaxWidth()) {
                if (state.busy) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                else Text(if (laying) "Terminer la pose" else "Terminer la recherche")
            }
        }
    }
}

/** Mode formateur : couloir choisi, distance de l'équipe à la piste, alerte en rouge hors du couloir. */
@Composable
fun CorridorBanner(widthMeters: Int, status: CorridorStatus?) {
    val outside = status?.outside == true
    Surface(
        color = if (outside) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.secondaryContainer,
        shape = MaterialTheme.shapes.small,
        // Lu d'un bloc par le lecteur d'écran (couloir, distance, alerte).
        modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}.testTag("corridor-status"),
    ) {
        Column(Modifier.padding(horizontal = 10.dp, vertical = 6.dp)) {
            Text(
                "Mode formateur · couloir de $widthMeters m" + (status?.exits?.takeIf { it > 0 }?.let { " · $it sortie${if (it > 1) "s" else ""}" } ?: ""),
                style = MaterialTheme.typography.labelMedium,
                color = if (outside) MaterialTheme.colorScheme.onError else MaterialTheme.colorScheme.onSecondaryContainer,
            )
            Text(
                status?.let(::corridorText) ?: "En attente du GPS du téléphone…",
                style = MaterialTheme.typography.titleMedium,
                color = if (outside) MaterialTheme.colorScheme.onError else MaterialTheme.colorScheme.onSecondaryContainer,
            )
        }
    }
}

/** Première recherche avec un collier connecté : on propose le collier, le choix est gardé. */
@Composable
fun SourceChoiceDialog(onChoose: (TrackSource) -> Unit, onDismiss: () -> Unit, brand: String = "Tractive") {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Trace du chien") },
        text = {
            Text(
                "Le collier $brand du chien donne la trace la plus fidèle : " +
                    (if (brand == "Weenect") "le super live sera activé pendant la recherche. " else "le mode LIVE sera activé pendant la recherche. ") +
                    "Sinon, la trace est prise par le GPS de ce téléphone, porté par le maître-chien.\n\n" +
                    "Ce choix sera gardé pour les prochaines recherches ; il se change dans les paramètres.",
            )
        },
        confirmButton = { Button(onClick = { onChoose(TrackSource.TRACTIVE) }) { Text("Collier $brand") } },
        dismissButton = { TextButton(onClick = { onChoose(TrackSource.PHONE) }) { Text("GPS du téléphone") } },
    )
}

/** Au départ d'une recherche : quelle piste posée le chien va-t-il suivre ? */
@Composable
fun TrailChoiceDialog(
    trails: List<LaidTrail>,
    now: Long,
    onChoose: (LaidTrail?) -> Unit,
    onDismiss: () -> Unit,
    /** Mode formateur proposé : piste choisie et largeur du couloir (null : option absente). */
    onChooseInstructor: ((LaidTrail, Int) -> Unit)? = null,
    corridorDefault: Int = DEFAULT_CORRIDOR_METERS,
) {
    var instructor by rememberSaveable { mutableStateOf(false) }
    var corridor by rememberSaveable { mutableIntStateOf(corridorDefault) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Quelle piste ?") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    if (instructor) "Mode formateur : la piste est affichée, et ce téléphone vibre quand l'équipe sort du couloir."
                    else "La piste ne sera affichée qu'à l'arrivée du chien.",
                    style = MaterialTheme.typography.bodySmall,
                )
                if (onChooseInstructor != null) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Mode formateur (piste visible, alerte de couloir)", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                        Switch(checked = instructor, onCheckedChange = { instructor = it }, modifier = Modifier.testTag("instructor-mode"))
                    }
                    if (instructor) {
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            CORRIDOR_CHOICES.forEach { m ->
                                FilterChip(
                                    selected = corridor == m, onClick = { corridor = m }, label = { Text("$m m") },
                                    modifier = Modifier.testTag("corridor-$m"),
                                )
                            }
                        }
                        Text(
                            "Le formateur suit l'équipe avec ce téléphone : c'est son GPS qui situe l'équipe, même avec un collier.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                trails.forEach { trail ->
                    OutlinedButton(
                        onClick = { if (instructor && onChooseInstructor != null) onChooseInstructor(trail, corridor) else onChoose(trail) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.fillMaxWidth()) {
                            Text("Posée il y a ${formatDuration((now - trail.endedAt).coerceAtLeast(0))}")
                            Text(
                                "%.2f km · %s".format(Locale.FRENCH, trailLength(trail) / 1000, formatSessionDate(trail.startedAt)),
                                style = MaterialTheme.typography.bodySmall,
                            )
                            if (trail.warnings.isNotEmpty()) {
                                val n = trail.warnings.size
                                Text("⚠ $n signalement${if (n > 1) "s" else ""} du traceur", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { if (!instructor) TextButton(onClick = { onChoose(null) }) { Text("Sans piste") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Annuler") } },
    )
}

/** « 820 m », puis « 1,24 km ». */
fun formatDistance(meters: Double): String =
    if (meters < 1_000) "%.0f m".format(Locale.FRENCH, meters) else "%.2f km".format(Locale.FRENCH, meters / 1000)

/** Longueur de la piste ; gardée à part quand le parcours n'est plus qu'en ligne. */
fun trailLength(trail: LaidTrail) = trail.lengthMeters ?: pathLengthMeters(trail.points)

@Composable
private fun TrailPanel(trail: LaidTrail) {
    Surface(tonalElevation = 2.dp, modifier = Modifier.fillMaxWidth().testTag("trail-stats")) {
        Row(Modifier.padding(12.dp)) {
            Stat("Longueur", "%.2f km".format(Locale.FRENCH, trailLength(trail) / 1000), Modifier.weight(1f))
            Stat("Pose", formatDuration(trail.endedAt - trail.startedAt), Modifier.weight(1f))
            Stat("Points", "${trail.points.size}", Modifier.weight(1f))
        }
    }
}

fun sourceLabel(source: TrackSource) = when (source) {
    TrackSource.TRACTIVE -> "collier Tractive"
    TrackSource.WEENECT -> "collier Weenect"
    TrackSource.PHONE -> "GPS du téléphone"
    TrackSource.GPX -> "fichier GPX"
}

private val SESSION_DATE_FORMAT = DateTimeFormatter.ofPattern("EEE d MMM 'à' HH:mm", Locale.FRENCH)

fun formatSessionDate(epochSeconds: Long, zone: ZoneId = ZoneId.systemDefault()): String =
    Instant.ofEpochSecond(epochSeconds).atZone(zone).format(SESSION_DATE_FORMAT)

@Composable
private fun Welcome(actions: TrackActions, modifier: Modifier) {
    Card(modifier.padding(24.dp).testTag("welcome")) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Bienvenue !", style = MaterialTheme.typography.titleLarge)
            Text(
                "Le traceur enregistre son parcours avec « Poser une piste ». « Démarrer une recherche » enregistre " +
                    "ensuite la trace du chien avec le GPS du téléphone, ou avec son collier si vous connectez votre compte Tractive ou Weenect. " +
                    "Ajoutez vos chiens pour que chacun garde ses recherches.",
                style = MaterialTheme.typography.bodyMedium,
            )
            Button(onClick = actions.onOpenSettings, modifier = Modifier.fillMaxWidth()) {
                Text("Ajouter mes chiens")
            }
            OutlinedButton(onClick = actions.onStartDemo, modifier = Modifier.fillMaxWidth()) { Text("Voir une séance de démonstration") }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RangePicker(range: TimeRange, onChange: (TimeRange) -> Unit) {
    var dialog by remember { mutableStateOf<String?>(null) }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        OutlinedButton(onClick = { dialog = "date" }, modifier = Modifier.weight(1.4f)) { Text(range.date.format(DATE_FORMAT)) }
        OutlinedButton(onClick = { dialog = "start" }, modifier = Modifier.weight(1f).testTag("start")) { Text(range.start.format(TIME_FORMAT)) }
        Text("→")
        OutlinedButton(onClick = { dialog = "end" }, modifier = Modifier.weight(1f).testTag("end")) { Text(range.end.format(TIME_FORMAT)) }
    }
    if (!range.isValid) Text("L'heure de fin doit être après le début.", color = MaterialTheme.colorScheme.error)

    when (dialog) {
        "date" -> {
            val initial = range.date.atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli()
            val today = LocalDate.now()
            val picker = rememberDatePickerState(
                initialSelectedDateMillis = initial,
                selectableDates = object : androidx.compose.material3.SelectableDates {
                    override fun isSelectableDate(utcTimeMillis: Long) =
                        !Instant.ofEpochMilli(utcTimeMillis).atZone(ZoneOffset.UTC).toLocalDate().isAfter(today)
                },
            )
            DatePickerDialog(
                onDismissRequest = { dialog = null },
                confirmButton = {
                    TextButton(onClick = {
                        picker.selectedDateMillis?.let {
                            onChange(range.copy(date = Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate()))
                        }
                        dialog = null
                    }) { Text("OK") }
                },
                dismissButton = { TextButton(onClick = { dialog = null }) { Text("Annuler") } },
            ) { DatePicker(picker) }
        }
        "start", "end" -> {
            val isStart = dialog == "start"
            val current = if (isStart) range.start else range.end
            val picker = rememberTimePickerState(current.hour, current.minute, is24Hour = true)
            AlertDialog(
                onDismissRequest = { dialog = null },
                title = { Text(if (isStart) "Début" else "Fin") },
                text = { TimePicker(picker) },
                confirmButton = {
                    TextButton(onClick = {
                        val t = LocalTime.of(picker.hour, picker.minute)
                        onChange(if (isStart) range.copy(start = t) else range.copy(end = t))
                        dialog = null
                    }) { Text("OK") }
                },
                dismissButton = { TextButton(onClick = { dialog = null }) { Text("Annuler") } },
            )
        }
    }
}

@Composable
private fun StatsPanel(stats: TrackStats, deviation: TrailDeviation?, notesCount: Int = 0, onShowNotes: () -> Unit = {}) {
    Surface(tonalElevation = 2.dp, modifier = Modifier.fillMaxWidth().testTag("stats")) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(Modifier.fillMaxWidth()) {
                Stat("Distance", "%.2f km".format(Locale.FRENCH, stats.distanceMeters / 1000), Modifier.weight(1f))
                Stat("Durée", formatDuration(stats.durationSeconds), Modifier.weight(1f))
                Stat("Points", "${stats.pointCount}", Modifier.weight(1f))
            }
            if (deviation != null) {
                // Comparaison avec la piste du traceur : c'est ce qui intéresse le maître-chien.
                Row(Modifier.fillMaxWidth().testTag("deviation")) {
                    Stat("Écart moyen", "%.0f m".format(deviation.meanMeters), Modifier.weight(1f))
                    Stat("Écart max", "%.0f m".format(deviation.maxMeters), Modifier.weight(1f))
                    Stat("Sur la piste", "%.0f %%".format(deviation.onTrailShare * 100), Modifier.weight(1f))
                }
                Row(Modifier.fillMaxWidth()) {
                    Stat("Piste couverte", "%.0f %%".format(deviation.coverage * 100), Modifier.weight(1f))
                    Stat("Arrivée", if (deviation.reachedEnd) "Atteinte" else "Pas atteinte", Modifier.weight(1f))
                    NotesButton(notesCount, onShowNotes, Modifier.weight(1f))
                }
                return@Column
            }
            Row(Modifier.fillMaxWidth()) {
                Stat("1 point toutes les", stats.medianIntervalSeconds?.let { formatDuration(it) } ?: "–", Modifier.weight(1f))
                Stat("Précision", stats.medianUncertaintyMeters?.let { "± %.0f m".format(it) } ?: "–", Modifier.weight(1f))
                Stat("Par GPS", "%.0f %%".format(stats.gpsShare * 100), Modifier.weight(1f))
            }
            if ((stats.medianIntervalSeconds ?: 0) > 20) {
                Text(
                    "Points trop espacés pour du mantrailing : active le mode LIVE avant la recherche.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (notesCount > 0) NotesButton(notesCount, onShowNotes, Modifier)
        }
    }
}

/** Accès aux notes de la recherche (aussi touchables sur la carte). */
@Composable
private fun NotesButton(count: Int, onClick: () -> Unit, modifier: Modifier) {
    if (count == 0) {
        Spacer(modifier)
        return
    }
    TextButton(onClick = onClick, modifier = modifier.testTag("notes-button")) {
        Text("$count note${if (count > 1) "s" else ""}", style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
private fun Stat(label: String, value: String, modifier: Modifier) {
    Column(modifier) {
        Text(label, style = MaterialTheme.typography.labelSmall)
        Text(value, style = MaterialTheme.typography.titleMedium)
    }
}

fun formatDuration(seconds: Long): String = when {
    seconds < 60 -> "$seconds s"
    seconds < 3600 -> "${seconds / 60} min" + (seconds % 60).let { if (it > 0) " ${it}s" else "" }
    else -> "${seconds / 3600} h ${"%02d".format((seconds % 3600) / 60)}"
}

/** Téléchargement de carte en cours, sur la carte : pourcentage et « Annuler ». */
@Composable
private fun OfflineProgress(download: OfflineDownload, onCancel: () -> Unit, modifier: Modifier) {
    Surface(color = MaterialTheme.colorScheme.surface, shape = MaterialTheme.shapes.medium, tonalElevation = 4.dp, modifier = modifier.testTag("offline-progress")) {
        Column(Modifier.padding(start = 12.dp, top = 8.dp, end = 4.dp).width(220.dp)) {
            Text("Carte hors ligne · ${download.percent} %", style = MaterialTheme.typography.labelLarge)
            LinearProgressIndicator(progress = { download.percent / 100f }, modifier = Modifier.fillMaxWidth().padding(top = 6.dp, end = 8.dp))
            TextButton(onClick = onCancel, modifier = Modifier.align(Alignment.End)) { Text("Annuler") }
        }
    }
}

/** Confirmation avant de télécharger : zone, estimation du nombre de tuiles et du poids. */
@Composable
fun OfflineDownloadDialog(visible: Area, onConfirm: (Area) -> Unit, onDismiss: () -> Unit) {
    val area = remember(visible) { downloadArea(visible) }
    val tiles = remember(area) { estimateTiles(area) }
    val tooBig = tiles > OFFLINE_MAX_TILES
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Télécharger cette zone ?") },
        text = {
            Text(
                buildString {
                    if (area != visible) append("Carte trop dézoomée : seuls les 3 km autour du centre seront téléchargés.\n\n")
                    append("Plan IGN, du quartier au chemin : environ $tiles tuiles, ${formatBytes(tiles * AVERAGE_TILE_BYTES)}. ")
                    append(if (tooBig) "C'est trop : rapprochez la carte du terrain d'entraînement." else "La carte de cette zone s'affichera ensuite sans réseau (Wi-Fi conseillé).")
                },
                modifier = Modifier.testTag("offline-estimate"),
            )
        },
        confirmButton = {
            Button(onClick = { onConfirm(visible) }, enabled = !tooBig, modifier = Modifier.testTag("offline-confirm")) { Text("Télécharger") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Annuler") } },
    )
}
