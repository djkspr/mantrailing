package app.mantrailing

import app.mantrailing.feedback.Feedback
import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.IntentCompat
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.compose.viewModel
import app.mantrailing.recording.PhoneRecordingService
import app.mantrailing.session.SCENT_ARTICLE_SUGGESTIONS
import app.mantrailing.session.StartDecision
import app.mantrailing.session.TrackSource
import app.mantrailing.session.availableTrails
import app.mantrailing.session.decideSource
import app.mantrailing.session.logSuggestions
import app.mantrailing.sync.TeamNotifier
import app.mantrailing.ui.CloudActions
import app.mantrailing.ui.GpxImportDialog
import app.mantrailing.ui.HelpScreen
import app.mantrailing.ui.ProgressScreen
import app.mantrailing.ui.SessionsActions
import app.mantrailing.ui.SessionsScreen
import app.mantrailing.ui.SettingsActions
import app.mantrailing.ui.SettingsScreen
import app.mantrailing.ui.SourceChoiceDialog
import app.mantrailing.ui.SpaceChoiceDialog
import app.mantrailing.ui.TrackActions
import app.mantrailing.ui.TrackScreen
import app.mantrailing.ui.TrailChoiceDialog
import app.mantrailing.ui.TrainingLogDialog
import app.mantrailing.ui.UpdateActions
import app.mantrailing.update.AppUpdates
import app.mantrailing.update.UpdateState
import com.google.android.play.core.appupdate.AppUpdateManagerFactory
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.time.Instant

class MainActivity : ComponentActivity() {
    // Mises à jour proposées par Google Play (version installée depuis le Play Store).
    private lateinit var updates: AppUpdates
    private val updateLauncher = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) {
        // Refus ou abandon dans la fenêtre de Google Play : la mise à jour reste proposée à la prochaine vérification.
    }

    /** Fichier GPX ouvert ou partagé avec l'appli, en attente d'import. */
    private val openedFile = MutableStateFlow<Uri?>(null)
    /** Piste annoncée par une notification d'équipe, à afficher. */
    private val trailToOpen = MutableStateFlow<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Pas après une rotation : le fichier a déjà été lu.
        if (savedInstanceState == null) {
            openedFile.value = gpxUriOf(intent)
            trailToOpen.value = intent?.getStringExtra(TeamNotifier.EXTRA_OPEN_TRAIL)
        }
        updates = AppUpdates(AppUpdateManagerFactory.create(this))
        setContent {
            MantrailingTheme {
                Surface(Modifier.fillMaxSize()) {
                    val update by updates.state.collectAsStateWithLifecycle()
                    val file by openedFile.collectAsStateWithLifecycle()
                    val trailId by trailToOpen.collectAsStateWithLifecycle()
                    App(
                        openedFile = file,
                        onFileHandled = { openedFile.value = null },
                        trailToOpen = trailId,
                        onTrailOpened = { trailToOpen.value = null },
                        update = update,
                        updateActions = UpdateActions(
                            onUpdate = { updates.start(updateLauncher) },
                            onInstall = updates::install,
                            onCheck = { updates.check() },
                        ),
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        gpxUriOf(intent)?.let { openedFile.value = it }
        intent.getStringExtra(TeamNotifier.EXTRA_OPEN_TRAIL)?.let { trailToOpen.value = it }
    }

    // À l'ouverture et à chaque retour dans l'appli : une version plus récente ? un téléchargement terminé entre-temps ?
    override fun onResume() {
        super.onResume()
        lifecycleScope.launch { updates.check() }
    }

    override fun onDestroy() {
        updates.dispose()
        super.onDestroy()
    }
}

private enum class Screen { HOME, SETTINGS, SESSIONS, HELP, PROGRESS }

/** Fichier reçu par « Ouvrir avec » ou « Partager ». */
internal fun gpxUriOf(intent: Intent?): Uri? = when (intent?.action) {
    Intent.ACTION_VIEW -> intent.data
    Intent.ACTION_SEND -> IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
    else -> null
}

@Composable
private fun App(
    vm: MainViewModel = viewModel(),
    openedFile: Uri? = null,
    onFileHandled: () -> Unit = {},
    trailToOpen: String? = null,
    onTrailOpened: () -> Unit = {},
    update: UpdateState = UpdateState.None,
    updateActions: UpdateActions = UpdateActions(),
) {
    val state by vm.state.collectAsStateWithLifecycle()
    // « Plus tard » : plus proposé avant la prochaine ouverture de l'appli (le téléchargement en cours reste affiché).
    var updateLater by rememberSaveable { mutableStateOf(false) }
    val shownUpdate = if (updateLater && update is UpdateState.Available) UpdateState.None else update
    val context = LocalContext.current
    var screen by rememberSaveable { mutableStateOf(Screen.HOME) }
    // Écran d'où l'aide a été ouverte (accueil ou paramètres) : le retour y ramène.
    var helpFrom by rememberSaveable { mutableStateOf(Screen.HOME) }
    // Progrès d'un chien : ouverts depuis « Mes pistes » ou les paramètres, on y revient.
    var progressFrom by rememberSaveable { mutableStateOf(Screen.SESSIONS) }
    var progressDogId by rememberSaveable { mutableStateOf<String?>(null) }
    fun openProgress(dogId: String?, from: Screen) {
        progressDogId = dogId ?: state.activeDogId
        progressFrom = from
        screen = Screen.PROGRESS
    }
    fun openHelp(from: Screen) {
        helpFrom = from
        screen = Screen.HELP
    }
    // Fichier GPX ouvert avec l'appli : même import que depuis le menu, sur l'écran d'accueil.
    LaunchedEffect(openedFile) {
        val uri = openedFile ?: return@LaunchedEffect
        screen = Screen.HOME
        vm.importGpx(uri)
        onFileHandled()
    }
    // Piste annoncée par une notification d'équipe : affichée dès qu'elle est sur le téléphone.
    LaunchedEffect(trailToOpen, state.trails) {
        val trail = trailToOpen?.let { id -> state.trails.find { it.id == id } } ?: return@LaunchedEffect
        screen = Screen.HOME
        if (state.recording == null) vm.openTrail(trail)
        onTrailOpened()
    }
    // À l'écran : coup d'œil régulier aux équipes (nouvelle piste posée par un autre membre).
    LifecycleStartEffect(vm) {
        vm.setForeground(true)
        onStopOrDispose { vm.setForeground(false) }
    }
    var askSource by remember { mutableStateOf(false) }
    var askTrail by remember { mutableStateOf(false) }
    // En attente de l'autorisation de localisation : pose de piste, ou recherche (choix à mémoriser, piste suivie).
    var pendingLayTrail by remember { mutableStateOf(false) }
    var rememberPendingChoice by remember { mutableStateOf(false) }
    var pendingTrailId by remember { mutableStateOf<String?>(null) }
    // Mode formateur demandé pour la recherche à démarrer : largeur du couloir (null : recherche normale).
    var pendingCorridor by remember { mutableStateOf<Int?>(null) }
    // Espace (perso ou équipe) de la piste ou recherche à démarrer.
    var pendingSpaceId by remember { mutableStateOf<String?>(null) }
    // Choix de l'espace demandé : pour poser une piste (true) ou pour une recherche (false).
    var askSpaceForTrail by remember { mutableStateOf<Boolean?>(null) }
    var spaceDefault by remember { mutableStateOf<String?>(null) }

    // Compte de démonstration saisi dans les paramètres : retour à la carte.
    LaunchedEffect(state.demo) {
        if (screen == Screen.SETTINGS && state.demo) screen = Screen.HOME
    }

    // Fichier GPX choisi dans le téléphone (Téléchargements, Drive…) : lu, puis on demande ce que c'est.
    val gpxPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let(vm::importGpx) }

    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        when {
            result[Manifest.permission.ACCESS_FINE_LOCATION] != true ->
                vm.showMessage("Sans l'autorisation de localisation précise, le téléphone ne peut rien enregistrer.")
            pendingLayTrail -> vm.startTrailLaying(pendingSpaceId)
            else -> vm.startRecording(TrackSource.PHONE, rememberPendingChoice, pendingTrailId, pendingSpaceId, pendingCorridor)
        }
    }

    fun requestLocation() {
        val permissions = buildList {
            add(Manifest.permission.ACCESS_FINE_LOCATION)
            add(Manifest.permission.ACCESS_COARSE_LOCATION)
            // Notification d'enregistrement en cours (l'enregistrement fonctionne aussi sans).
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) add(Manifest.permission.POST_NOTIFICATIONS)
        }
        permissionLauncher.launch(permissions.toTypedArray())
    }

    fun layTrailIn(spaceId: String?) {
        pendingSpaceId = spaceId
        if (PhoneRecordingService.hasLocationPermission(context)) {
            vm.startTrailLaying(spaceId)
        } else {
            pendingLayTrail = true
            requestLocation()
        }
    }

    /** Pose d'une piste ; avec des équipes, on demande d'abord pour qui. */
    fun layTrail() {
        if (state.cloud.teams.isEmpty()) {
            layTrailIn(null)
        } else {
            spaceDefault = state.lastSpaceId?.takeIf { id -> state.cloud.teams.any { it.id == id } }
            askSpaceForTrail = true
        }
    }

    fun startWith(source: TrackSource, remember: Boolean) {
        if (source == TrackSource.PHONE && !PhoneRecordingService.hasLocationPermission(context)) {
            pendingLayTrail = false
            rememberPendingChoice = remember
            requestLocation()
        } else {
            vm.startRecording(source, remember, pendingTrailId, pendingSpaceId, pendingCorridor)
        }
    }

    /** Recherche dans l'espace [spaceId] : source de la trace, proposée si besoin, puis départ. */
    fun searchIn(spaceId: String?) {
        pendingSpaceId = spaceId
        // Mode formateur : l'équipe est située par le GPS de ce téléphone, sans choix de source.
        if (pendingCorridor != null) {
            startWith(TrackSource.PHONE, remember = false)
            return
        }
        when (val decision = decideSource(state.trackSource, state.collarReady)) {
            StartDecision.AskSource -> askSource = true
            is StartDecision.Start -> startWith(decision.source, remember = false)
        }
    }

    /**
     * Recherche sur [trailId] (ou sans piste). Avec des équipes, on demande pour qui : par défaut l'équipe
     * de la piste suivie, sinon celle de la dernière fois.
     */
    fun beginSearch(trailId: String?, corridorMeters: Int? = null) {
        pendingTrailId = trailId
        pendingCorridor = corridorMeters.takeIf { trailId != null }
        if (state.cloud.teams.isEmpty()) {
            searchIn(null)
        } else {
            val trailSpace = state.trails.find { it.id == trailId }?.spaceId
            spaceDefault = (if (trailId != null) trailSpace else state.lastSpaceId)?.takeIf { id -> state.cloud.teams.any { it.id == id } }
            askSpaceForTrail = false
        }
    }

    when {
        !state.ready -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        screen == Screen.HELP -> {
            BackHandler { screen = helpFrom }
            HelpScreen(onBack = { screen = helpFrom }, onReplayTour = { vm.replayTour(); screen = Screen.HOME })
        }
        screen == Screen.SETTINGS -> {
            BackHandler { screen = Screen.HOME }
            SettingsScreen(
                state,
                SettingsActions(
                    onBack = { screen = Screen.HOME },
                    onReplayTour = { vm.replayTour(); screen = Screen.HOME },
                    onSendFeedback = { draft -> Feedback.send(context.applicationContext, draft) },
                    onLogin = vm::login,
                    onSyncDogs = vm::syncTractiveDogs,
                    onAddDog = vm::addDog,
                    onRenameDog = vm::renameDog,
                    onDeleteDog = vm::deleteDog,
                    onSelectDog = vm::selectDog,
                    onMoveDog = vm::moveDog,
                    onDogProgress = { dog -> openProgress(dog.id, Screen.SETTINGS) },
                    onLogout = vm::logout,
                    onDeleteOfflineZone = vm::deleteOfflineZone,
                    onWeenectLogin = vm::loginWeenect,
                    onWeenectLogout = vm::logoutWeenect,
                    onSyncWeenect = vm::syncWeenectDogs,
                    onTrackSource = vm::setTrackSource,
                    onQuickNotes = vm::setQuickNotes,
                    onOpenHelp = { openHelp(Screen.SETTINGS) },
                    cloud = CloudActions(
                        onLiveSharing = vm::setLiveSharing,
                        // Le choix du compte Google s'affiche au-dessus de l'activité.
                        onSignIn = { vm.signInCloud(context) },
                        onSignOut = vm::signOutCloud,
                        onDelete = { vm.deleteCloudData(context) },
                        onWifiOnly = vm::setSyncWifiOnly,
                        onSyncNow = vm::syncNow,
                        onKeepDays = vm::setKeepDays,
                        onCreateTeam = vm::createTeam,
                        onInvite = vm::createInvite,
                        onDismissInvite = vm::dismissInvite,
                        onJoin = vm::joinTeam,
                        onLeave = vm::leaveTeam,
                    ),
                ),
                update = update,
                // Vérification demandée : une mise à jour remise à « plus tard » est de nouveau proposée.
                updateActions = updateActions.copy(onCheck = { updateLater = false; updateActions.onCheck() }),
            )
        }
        screen == Screen.PROGRESS -> {
            BackHandler { screen = progressFrom }
            ProgressScreen(state.sessions, state.trails, state.dogs, progressDogId, onBack = { screen = progressFrom })
        }
        screen == Screen.SESSIONS -> {
            BackHandler { screen = Screen.HOME }
            SessionsScreen(
                state.sessions,
                state.trails,
                state.dogs,
                SessionsActions(
                    onBack = { screen = Screen.HOME },
                    onOpen = { vm.openSession(it); screen = Screen.HOME },
                    onDelete = vm::deleteSession,
                    onOpenTrail = { vm.openTrail(it); screen = Screen.HOME },
                    onDeleteTrail = vm::deleteTrail,
                    onMoveSession = vm::moveSession,
                    onMoveTrail = vm::moveTrail,
                    onProgress = { dogId -> openProgress(dogId, Screen.SESSIONS) },
                ),
                teams = state.cloud.teams,
            )
        }
        else -> TrackScreen(
            state,
            TrackActions(
                onRangeChange = vm::setRange,
                onLoad = vm::loadTrack,
                onLive = vm::setLive,
                onOpenSettings = { screen = Screen.SETTINGS },
                onSelectDog = vm::selectDog,
                onStartDemo = vm::startDemo,
                onExitDemo = vm::exitDemo,
                onDismissMessage = vm::dismissMessage,
                onStartRecording = {
                    // Pistes posées récemment et pas encore travaillées : on demande laquelle le chien suit.
                    if (availableTrails(state.trails, state.sessions, Instant.now().epochSecond).isNotEmpty()) askTrail = true
                    else beginSearch(null)
                },
                onLayTrail = ::layTrail,
                onStartSearchOnTrail = { beginSearch(it.id) },
                onStopRecording = vm::stopRecording,
                onOpenSessions = { screen = Screen.SESSIONS },
                onOpenHelp = { openHelp(Screen.HOME) },
                onCloseSession = vm::closeSession,
                onExportPdf = vm::exportPdf,
                onExportGpx = vm::exportGpx,
                onOpenLog = vm::openLogEditor,
                onLinkTrail = vm::linkTrail,
                onDownloadArea = vm::downloadOfflineArea,
                onCancelDownload = vm::cancelOfflineDownload,
                onFinishTour = vm::finishTour,
                // Le type MIME d'un .gpx varie selon l'appli qui l'a enregistré : tous les fichiers sont proposés.
                onImportGpx = { gpxPicker.launch(arrayOf("*/*")) },
                // Pendant un coaching, les notes sont celles du coach.
                onAddNote = { type, comment -> if (vm.state.value.coaching != null) vm.addCoachNote(type, comment) else vm.addNote(type, comment) },
                onUndoNote = { if (vm.state.value.coaching != null) vm.undoCoachNote() else vm.undoLastNote() },
                onLoadLiveSearches = vm::loadLiveSearches,
                onStartCoaching = vm::startCoaching,
                onFinishCoaching = vm::finishCoaching,
                onUpdateNote = vm::updateNote,
                onDeleteNote = vm::deleteNote,
                onCommentLastNote = vm::commentLastNote,
            ),
            update = shownUpdate,
            updateActions = updateActions.copy(onLater = { updateLater = true }),
        )
    }

    if (askTrail) {
        val now = Instant.now().epochSecond
        TrailChoiceDialog(
            trails = availableTrails(state.trails, state.sessions, now),
            now = now,
            onChoose = { trail -> askTrail = false; beginSearch(trail?.id) },
            onDismiss = { askTrail = false },
            onChooseInstructor = { trail, corridor -> askTrail = false; beginSearch(trail.id, corridor) },
            corridorDefault = state.corridorMeters,
        )
    }

    askSpaceForTrail?.let { forTrail ->
        SpaceChoiceDialog(
            title = if (forTrail) "Piste posée pour…" else "Recherche pour…",
            teams = state.cloud.teams,
            selected = spaceDefault,
            onChoose = { spaceId -> askSpaceForTrail = null; if (forTrail) layTrailIn(spaceId) else searchIn(spaceId) },
            onDismiss = { askSpaceForTrail = null },
        )
    }

    if (askSource) {
        SourceChoiceDialog(
            onChoose = { source -> askSource = false; startWith(source, remember = true) },
            onDismiss = { askSource = false },
            brand = if (state.collarSourceOf(state.activeDog) == TrackSource.WEENECT) "Weenect" else "Tractive",
        )
    }

    // Carnet d'entraînement : proposé en fin de pose ou de recherche, ou ouvert avec « Carnet ».
    state.logEditor?.let { target ->
        val logs = state.sessions.map { it.log } + state.trails.map { it.log }
        val initial = if (target.trail) state.trails.find { it.id == target.id }?.log else state.sessions.find { it.id == target.id }?.log
        key(target) {
            TrainingLogDialog(
                initial = initial,
                forTrail = target.trail,
                runnerSuggestions = logSuggestions(logs, { it.runner }),
                scentSuggestions = logSuggestions(logs, { it.scentArticle }, SCENT_ARTICLE_SUGGESTIONS),
                placeSuggestions = logSuggestions(logs, { it.place }),
                onSave = vm::saveLog,
                onDismiss = vm::closeLogEditor,
            )
        }
    }

    state.gpxImport?.let { track ->
        GpxImportDialog(
            track, state.dogs, state.activeDogId, state.trails,
            onTrail = vm::importGpxAsTrail,
            onSearch = vm::importGpxAsSearch,
            onDismiss = vm::cancelGpxImport,
        )
    }
}

/** Orange de la trace du chien, repris en couleur principale. */
val DogTrackColor = Color(0xFFD9480F)

@Composable
fun MantrailingTheme(content: @Composable () -> Unit) {
    val colors = if (isSystemInDarkTheme()) {
        darkColorScheme(primary = Color(0xFFFF8A50), secondary = Color(0xFF9CCC65))
    } else {
        lightColorScheme(primary = DogTrackColor, secondary = Color(0xFF558B2F))
    }
    MaterialTheme(colorScheme = colors, content = content)
}
