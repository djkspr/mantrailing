package app.mantrailing

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.mantrailing.data.AppStorage
import app.mantrailing.data.SessionStore
import app.mantrailing.demo.DemoSession
import app.mantrailing.export.ReportMap
import app.mantrailing.export.caption
import app.mantrailing.export.renderReportMap
import app.mantrailing.export.reportsDir
import app.mantrailing.export.sessionReport
import app.mantrailing.export.shareReport
import app.mantrailing.export.trailReport
import app.mantrailing.export.writeReportPdf
import app.mantrailing.gpx.Gpx
import app.mantrailing.gpx.GpxException
import app.mantrailing.gpx.GpxOutTrack
import app.mantrailing.gpx.GpxTrack
import app.mantrailing.gpx.GpxWaypoint
import app.mantrailing.gpx.writeGpx
import app.mantrailing.offline.Area
import app.mantrailing.offline.OFFLINE_MAX_TILES
import app.mantrailing.offline.OfflineDownload
import app.mantrailing.offline.OfflineMaps
import app.mantrailing.offline.OfflineZone
import app.mantrailing.offline.downloadArea
import app.mantrailing.offline.estimateTiles
import app.mantrailing.recording.PhoneRecordingService
import app.mantrailing.session.ActiveRecording
import app.mantrailing.sync.LiveSearch
import app.mantrailing.sync.LiveApi
import app.mantrailing.session.withCoachNotes
import app.mantrailing.session.CoachSession
import app.mantrailing.session.CoachRun
import app.mantrailing.session.DEFAULT_KEEP_ON_PHONE_DAYS
import app.mantrailing.session.DEFAULT_QUICK_NOTES
import app.mantrailing.session.Dog
import app.mantrailing.session.LaidTrail
import app.mantrailing.session.LaidTrailRepository
import app.mantrailing.session.NoteType
import app.mantrailing.session.NotesBuffer
import app.mantrailing.session.RecordingKind
import app.mantrailing.session.SearchNote
import app.mantrailing.session.SessionRepository
import app.mantrailing.session.TrackSource
import app.mantrailing.session.TrailSession
import app.mantrailing.session.TrainingLog
import app.mantrailing.session.locateNotes
import app.mantrailing.session.mergeTractivePets
import app.mantrailing.session.mergeWeenectTrackers
import app.mantrailing.session.stampChangedDogs
import app.mantrailing.session.weenectIgnoreKey
import app.mantrailing.session.withTrail
import app.mantrailing.sync.AppSyncStore
import app.mantrailing.sync.CloudAccount
import app.mantrailing.sync.CloudConfig
import app.mantrailing.sync.CloudSync
import app.mantrailing.sync.SyncEvents
import app.mantrailing.sync.SyncItem
import app.mantrailing.sync.SyncKind
import app.mantrailing.sync.SyncScheduler
import app.mantrailing.sync.Team
import app.mantrailing.sync.TrailShareReminderWorker
import app.mantrailing.track.CorridorStatus
import app.mantrailing.track.DEFAULT_CORRIDOR_METERS
import app.mantrailing.track.TrackStats
import app.mantrailing.tractive.Position
import app.mantrailing.tractive.Session
import app.mantrailing.tractive.TractiveApi
import app.mantrailing.tractive.TractiveAuthException
import app.mantrailing.ui.formatSessionDate
import app.mantrailing.ui.sourceLabel
import app.mantrailing.weather.WeatherApi
import app.mantrailing.weenect.WeenectApi
import app.mantrailing.weenect.WeenectAuthException
import app.mantrailing.weenect.WeenectSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.UUID

/** Période à interroger, en heure locale (une sortie tient dans une journée). */
data class TimeRange(val date: LocalDate, val start: LocalTime, val end: LocalTime) {
    fun from(zone: ZoneId = ZoneId.systemDefault()) = date.atTime(start).atZone(zone).toInstant()
    fun to(zone: ZoneId = ZoneId.systemDefault()) = date.atTime(end).atZone(zone).toInstant()
    val isValid get() = start < end

    companion object {
        /** Les [hours] dernières heures, sans remonter avant minuit. */
        fun lastHours(hours: Long, now: LocalDateTime = LocalDateTime.now()): TimeRange {
            val start = now.minusHours(hours)
            val startTime = if (start.toLocalDate() == now.toLocalDate()) start.toLocalTime() else LocalTime.MIDNIGHT
            // Fin arrondie à la minute suivante pour inclure les dernières positions (sans passer minuit).
            val end = now.toLocalTime().truncatedTo(ChronoUnit.MINUTES).let { if (it.hour == 23 && it.minute == 59) it else it.plusMinutes(1) }
            return TimeRange(now.toLocalDate(), startTime.truncatedTo(ChronoUnit.MINUTES), end)
        }
    }
}

/** Coaching en direct : trace du chien reçue du téléphone du maître-chien. */
data class CoachLive(
    val track: List<Position> = emptyList(),
    /** Dernière lecture réussie (secondes). */
    val lastReadAt: Long? = null,
    val online: Boolean = false,
    /** Le maître-chien a terminé sa recherche. */
    val ended: Boolean = false,
)

/** Le super live Weenect dure quelques minutes : redemandé avant qu'il s'arrête. */
private const val WEENECT_LIVE_RENEW_MS = 4 * 60_000L

data class UiState(
    val ready: Boolean = false,
    /** Compte Tractive connecté. */
    val tractive: Session? = null,
    /** Compte Weenect connecté. */
    val weenect: WeenectSession? = null,
    /** Tour guidé affiché sur l'accueil (premier lancement, ou revu depuis les paramètres). */
    val showTour: Boolean = false,
    /** Mode formateur : position de l'équipe par rapport au couloir de la recherche en cours. */
    val corridor: CorridorStatus? = null,
    /** Dernière largeur de couloir choisie (mode formateur). */
    val corridorMeters: Int = DEFAULT_CORRIDOR_METERS,
    /** Fichier GPX lu, en attente : piste posée ou trace d'un chien ? */
    val gpxImport: GpxTrack? = null,
    /** Carnet d'entraînement ouvert (proposé en fin de pose ou de recherche, ou demandé ensuite). */
    val logEditor: LogTarget? = null,
    /** Chiens de l'équipe. */
    val dogs: List<Dog> = emptyList(),
    /** Chien sélectionné : c'est lui qui cherche. */
    val activeDogId: String? = null,
    val range: TimeRange = TimeRange.lastHours(3),
    val busy: Boolean = false,
    /** Rapport PDF en cours de création. */
    val exporting: Boolean = false,
    val message: String? = null,
    val segments: List<List<Position>> = emptyList(),
    val stats: TrackStats? = null,
    val loadedOnce: Boolean = false,
    /** Séance fictive affichée, sans compte Tractive. */
    val demo: Boolean = false,
    /** Source choisie pour la trace du chien (null : pas encore choisie). */
    val trackSource: TrackSource? = null,
    /** Piste en cours d'enregistrement. */
    val recording: ActiveRecording? = null,
    /** Positions du téléphone enregistrées pour la piste en cours. */
    val recordingPoints: Int = 0,
    /** Précision (m) de la dernière position du GPS du téléphone pendant l'enregistrement. */
    val gpsAccuracy: Double? = null,
    /** Ces positions, pour tracer la piste sur la carte pendant qu'on la pose. */
    val recordingTrack: List<Position> = emptyList(),
    /** Pistes enregistrées, la plus récente d'abord. */
    val sessions: List<TrailSession> = emptyList(),
    /** Recherche enregistrée affichée sur la carte. */
    val openedSession: TrailSession? = null,
    /** Pistes posées par le traceur, la plus récente d'abord. */
    val trails: List<LaidTrail> = emptyList(),
    /** Piste posée affichée seule sur la carte (avant la recherche). */
    val openedTrail: LaidTrail? = null,
    /** Piste du traceur dessinée sur la carte (avec ou sans trace du chien). */
    val trailLine: List<Position> = emptyList(),
    /** Notes posées pendant la recherche en cours. */
    val recordingNotes: List<SearchNote> = emptyList(),
    /** Notes rapides proposées pendant la recherche. */
    val quickNotes: List<NoteType> = DEFAULT_QUICK_NOTES,
    /** Notes affichées sur la carte (recherche enregistrée ou démo). */
    val notes: List<SearchNote> = emptyList(),
    /** Signalements du traceur affichés sur la carte (piste posée, ou piste suivie par la recherche), en lecture seule. */
    val trailNotes: List<SearchNote> = emptyList(),
    /** Sauvegarde en ligne. */
    val cloud: CloudState = CloudState(),
    /** Espace de la dernière piste ou recherche (null : perso), proposé la fois suivante. */
    val lastSpaceId: String? = null,
    /** Zones de carte téléchargées pour l'usage sans réseau. */
    val offlineZones: List<OfflineZone> = emptyList(),
    /** Téléchargement de carte en cours. */
    val offlineDownload: OfflineDownload? = null,
    /** Mode coach : recherche d'un autre coachée depuis ce téléphone. */
    val coaching: CoachRun? = null,
    /** Notes prises pendant ce coaching. */
    val coachNotes: List<SearchNote> = emptyList(),
    /** Coaching d'une recherche suivie en direct : trace du chien reçue. */
    val coachLive: CoachLive? = null,
    /** Recherches en cours dans l'équipe choisie, à coacher en direct (null : en cours de lecture). */
    val liveSearches: List<LiveSearch>? = emptyList(),
    /** Lecture des recherches en direct impossible (pas de réseau…). */
    val liveSearchesFailed: Boolean = false,
    /** Recherche en cours ici, suivie en direct par l'équipe : notes des coachs reçues. */
    val liveCoachNotes: List<SearchNote> = emptyList(),
    /** Recherche en cours ici publiée en direct pour l'équipe (dernier envoi réussi). */
    val liveOnline: Boolean = false,
    /** Recherches d'équipe suivies en direct par les autres membres. */
    val liveSharing: Boolean = true,
    /** Notes des coachs, rattachées aux recherches à l'affichage. */
    val coachSessions: List<CoachSession> = emptyList(),
) {
    val activeDog: Dog? get() = dogs.find { it.id == activeDogId }

    /** Le collier Tractive du chien sélectionné est utilisable (mode LIVE, trace sur une période). */
    val connected get() = tractive != null && activeDog?.trackerId != null
    val dogName get() = activeDog?.name ?: "Mon chien"

    /** Le chien sélectionné porte un collier dont le compte est connecté (Tractive ou Weenect). */
    val collarReady get() = collarSourceOf(activeDog) != null

    /** Source réelle de la trace pour [dog] : son collier, si le compte de la marque est connecté. */
    fun collarSourceOf(dog: Dog?): TrackSource? = when {
        dog == null -> null
        dog.trackerId != null && tractive != null -> TrackSource.TRACTIVE
        dog.weenectTrackerId != null && weenect != null -> TrackSource.WEENECT
        else -> null
    }

    /** Collier de [dogId], si le compte Tractive est connecté. */
    fun trackerOf(dogId: String?): String? = tractive?.let { dogs.find { it.id == dogId }?.trackerId }

    /** Traceur Weenect de [dogId], si le compte Weenect est connecté. */
    fun weenectTrackerOf(dogId: String?): String? = weenect?.let { dogs.find { it.id == dogId }?.weenectTrackerId }
}

/** Piste posée ([trail] vrai) ou recherche dont on remplit le carnet d'entraînement. */
data class LogTarget(val trail: Boolean, val id: String)

/** Code d'invitation créé pour une équipe, à transmettre. */
data class Invite(val teamName: String, val code: String)

/** Sauvegarde en ligne et équipes, vues par l'écran des paramètres. */
data class CloudState(
    /** Serveur de sauvegarde configuré dans cette version de l'appli. */
    val available: Boolean = false,
    /** Compte Google connecté (null : sauvegarde désactivée). */
    val email: String? = null,
    val wifiOnly: Boolean = true,
    val syncing: Boolean = false,
    /** Connexion, déconnexion, création d'équipe… en cours. */
    val busy: Boolean = false,
    val lastSyncAt: Long? = null,
    val lastError: String? = null,
    /** Équipes dont on est membre. */
    val teams: List<Team> = emptyList(),
    /** Jours gardés en entier sur le téléphone (null : tout). */
    val keepDays: Int? = DEFAULT_KEEP_ON_PHONE_DAYS,
    /** Code d'invitation à transmettre, une fois créé. */
    val invite: Invite? = null,
    /** Résultat de la dernière action (connexion, suppression…), affiché dans les paramètres. */
    val message: String? = null,
) {
    val enabled: Boolean get() = email != null

    /** Nom d'un espace pour l'affichage : « Perso » ou le nom de l'équipe. */
    fun spaceName(spaceId: String?): String = spaceId?.let { id -> teams.find { it.id == id }?.name ?: "Équipe" } ?: "Perso"
}

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val store = SessionStore(app)
    private val api = TractiveApi()
    private val weenectApi = WeenectApi()
    private val offlineMaps = OfflineMaps(app)
    /** Zone en cours de téléchargement (pour l'annuler). */
    private var downloadingZone: Long? = null
    /** Renouvellement du super live Weenect pendant une recherche. */
    private var weenectLive: Job? = null
    private val weatherApi = WeatherApi()
    private val repository = AppStorage.sessions(app)
    private val trailRepository = AppStorage.trails(app)
    private val notesBuffer = NotesBuffer(File(app.filesDir, "recording/notes.jsonl"))
    private val coachBuffer = NotesBuffer(File(app.filesDir, "coach-run/notes.jsonl"))
    private val coachRepository = AppStorage.coaching(app)
    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private fun journalOf(spaceId: String?) = AppStorage.syncJournal(getApplication(), spaceId)

    init {
        // Cartes hors ligne : cache des zones regardées agrandi, puis liste des zones téléchargées.
        viewModelScope.launch {
            runCatching { offlineMaps.raiseAmbientCache() }
            refreshOfflineZones()
        }
        viewModelScope.launch {
            val tractive = store.tractive.first()
            val weenect = store.weenect.first()
            val dogs = store.dogs.first()
            val activeDogId = store.activeDogId.first()?.takeIf { id -> dogs.any { it.id == id } } ?: dogs.firstOrNull()?.id
            val recording = store.activeRecording.first()
            val sessions = withContext(Dispatchers.IO) { repository.list() }
            val trails = withContext(Dispatchers.IO) { trailRepository.list() }
            _state.update {
                it.copy(
                    ready = true, tractive = tractive, weenect = weenect, dogs = dogs, activeDogId = activeDogId, trackSource = store.trackSource.first(),
                    recording = recording, sessions = sessions, trails = trails,
                    quickNotes = store.quickNotes.first(), lastSpaceId = store.lastSpaceId.first(),
                    recordingNotes = if (recording != null) withContext(Dispatchers.IO) { notesBuffer.read() } else emptyList(),
                    showTour = !store.tourDone.first() && recording == null,
                    corridorMeters = store.corridorMeters.first(),
                    liveSharing = store.liveSharing.first(),
                    // Mode formateur repris après un redémarrage : la piste reste affichée.
                    trailLine = if (recording?.corridorMeters != null) trails.find { t -> t.id == recording.trailId }?.points.orEmpty() else emptyList(),
                )
            }
            // Enregistre la liste (migration du chien unique d'avant) ; compte connecté sans chien lié : import.
            store.saveDogs(dogs, activeDogId)
            if (tractive != null && dogs.none { it.tractivePetId != null }) syncTractiveDogs()
            if (weenect != null && dogs.none { it.weenectTrackerId != null }) syncWeenectDogs()
            // Appli relancée pendant une recherche d'équipe : elle reste suivie en direct.
            if (recording?.kind == RecordingKind.SEARCH) publishLive(recording)
            // Appli relancée pendant une recherche au collier Weenect : le super live est entretenu.
            if (recording?.source == TrackSource.WEENECT) keepWeenectLive(recording)
            // Appli relancée pendant un enregistrement au GPS du téléphone : on le reprend.
            if (recording?.source == TrackSource.PHONE && !PhoneRecordingService.running.value &&
                PhoneRecordingService.hasLocationPermission(getApplication())
            ) {
                PhoneRecordingService.start(
                    getApplication(), layingTrail = recording.kind == RecordingKind.TRAIL,
                    guideTrailId = recording.trailId.takeIf { recording.corridorMeters != null }, corridorMeters = recording.corridorMeters,
                )
            }
        }
        viewModelScope.launch {
            PhoneRecordingService.track.collect { track -> _state.update { it.copy(recordingPoints = track.size, recordingTrack = track) } }
        }
        viewModelScope.launch {
            PhoneRecordingService.accuracy.collect { accuracy -> _state.update { it.copy(gpsAccuracy = accuracy) } }
        }
        viewModelScope.launch {
            PhoneRecordingService.corridorStatus.collect { status -> _state.update { it.copy(corridor = status) } }
        }
        viewModelScope.launch { initCloud() }
        viewModelScope.launch {
            val coaching = store.coachRun.first()
            val coachSessions = withContext(Dispatchers.IO) { coachRepository.list() }
            val coachNotes = if (coaching != null) withContext(Dispatchers.IO) { coachBuffer.read() } else emptyList()
            _state.update { it.copy(coaching = coaching, coachNotes = coachNotes, coachSessions = coachSessions) }
            if (coaching?.searchId != null) followLive(coaching)
        }
    }

    // ---------- Sauvegarde en ligne et équipes ----------

    private suspend fun initCloud() {
        val app = getApplication<Application>()
        val available = CloudConfig.isAvailable
        val user = if (available) CloudAccount.current(app) else null
        val email = user?.let { it.email ?: it.name }
        val wifiOnly = store.syncWifiOnly.first()
        _state.update {
            it.copy(
                cloud = it.cloud.copy(
                    available = available, email = email, wifiOnly = wifiOnly,
                    teams = if (email != null) store.cloudTeams.first() else emptyList(), keepDays = store.keepOnPhoneDays.first(),
                ),
            )
        }
        refreshSyncState()
        if (email != null) SyncScheduler.enable(app, wifiOnly)
        // Synchronisation terminée (tâche de fond) : on relit ce qui a pu arriver d'un autre téléphone ou d'une équipe.
        var seen = SyncEvents.status.value.completed
        SyncEvents.status.collect { status ->
            _state.update { it.copy(cloud = it.cloud.copy(syncing = status.running)) }
            if (status.completed != seen) {
                seen = status.completed
                reloadFromDisk()
                refreshSyncState()
            }
        }
    }

    private suspend fun refreshSyncState() {
        val sync = journalOf(null).read()
        // Compte déconnecté par la tâche de fond (jeton refusé) : l'écran le montre.
        val user = CloudAccount.current(getApplication())
        val teams = if (user != null) store.cloudTeams.first() else emptyList()
        _state.update {
            it.copy(
                cloud = it.cloud.copy(
                    email = user?.let { u -> u.email ?: u.name }, lastSyncAt = sync.lastSyncAt, lastError = sync.lastError, teams = teams,
                ),
            )
        }
    }

    private suspend fun reloadFromDisk() {
        val sessions = withContext(Dispatchers.IO) { repository.list() }
        val trails = withContext(Dispatchers.IO) { trailRepository.list() }
        val coachSessions = withContext(Dispatchers.IO) { coachRepository.list() }
        val dogs = store.dogs.first()
        val activeDogId = store.activeDogId.first()?.takeIf { id -> dogs.any { it.id == id } } ?: dogs.firstOrNull()?.id
        _state.update { s ->
            s.copy(
                sessions = sessions, trails = trails, dogs = dogs, activeDogId = activeDogId, coachSessions = coachSessions,
                // Élément affiché supprimé ailleurs (ou équipe quittée) : on le referme.
                openedSession = s.openedSession?.let { o -> sessions.find { it.id == o.id }?.withCoachNotes(coachSessions) },
                openedTrail = s.openedTrail?.takeIf { o -> trails.any { it.id == o.id } },
            )
        }
    }

    /** Un changement fait ici sera envoyé (quand le réseau demandé sera là). */
    private fun syncChanges() {
        val cloud = _state.value.cloud
        if (cloud.enabled) SyncScheduler.syncSoon(getApplication(), cloud.wifiOnly)
    }

    /** Suppression faite ici dans l'espace [spaceId], à transmettre aux autres téléphones. */
    private suspend fun recordDeletion(kind: SyncKind, id: String, spaceId: String?) {
        if (_state.value.cloud.enabled) journalOf(spaceId).recordDeletion(kind, id)
    }

    /** Connexion Google ; [activityContext] affiche le choix du compte. */
    fun signInCloud(activityContext: Context) = cloudAction {
        val user = CloudAccount.signIn(activityContext)
        val email = user.email ?: user.name
        _state.update { it.copy(cloud = it.cloud.copy(email = email, message = "Sauvegarde activée.")) }
        SyncScheduler.enable(getApplication(), _state.value.cloud.wifiOnly)
        refreshTeams()
    }

    /** Équipes du compte, relues au serveur ; données des équipes quittées retirées du téléphone. */
    private suspend fun refreshTeams() {
        val app = getApplication<Application>()
        val api = CloudConfig.api(app) ?: return
        val teams = api.me().teams
        store.cloudTeams.first().filter { old -> teams.none { it.id == old.id } }.forEach { AppSyncStore.forgetSpace(app, it.id) }
        store.saveCloudTeams(teams)
        _state.update { it.copy(cloud = it.cloud.copy(teams = teams)) }
        reloadFromDisk()
    }

    private suspend fun api() = CloudConfig.api(getApplication()) ?: error("Active d'abord la sauvegarde en ligne.")

    /** Nouvelle équipe (famille, club…), vide : on y met ensuite ce que l'on veut partager. */
    fun createTeam(name: String) = cloudAction {
        val clean = name.trim().takeIf { it.isNotEmpty() } ?: return@cloudAction
        val team = api().createTeam(clean)
        refreshTeams()
        _state.update { it.copy(cloud = it.cloud.copy(message = "Équipe « ${team.name} » créée : invite ses membres.")) }
    }

    /** Code à transmettre à un membre de la famille, au traceur… */
    fun createInvite(team: Team) = cloudAction {
        val code = api().createInvite(team.id)
        _state.update { it.copy(cloud = it.cloud.copy(invite = Invite(team.name, code))) }
    }

    fun dismissInvite() = _state.update { it.copy(cloud = it.cloud.copy(invite = null)) }

    /** Rejoint une équipe : on reçoit ce qui s'y fait, rien de ce que l'on a déjà n'y est envoyé. */
    fun joinTeam(code: String) = cloudAction {
        val team = api().join(code)
        refreshTeams()
        _state.update { it.copy(cloud = it.cloud.copy(message = "Tu as rejoint « ${team.name} ».")) }
        SyncScheduler.syncNow(getApplication())
    }

    /** Quitte l'équipe : ses données sont retirées du téléphone (elles restent à l'équipe). */
    fun leaveTeam(team: Team) = cloudAction {
        api().leave(team.id)
        refreshTeams()
        _state.update { it.copy(cloud = it.cloud.copy(message = "Tu as quitté « ${team.name} ».")) }
    }

    fun signOutCloud() = cloudAction {
        val app = getApplication<Application>()
        SyncScheduler.disable(app)
        // Les données des équipes leur appartiennent : elles ne restent pas sur le téléphone sans compte.
        store.cloudTeams.first().forEach { AppSyncStore.forgetSpace(app, it.id) }
        CloudAccount.signOut(app)
        AppStorage.resetAllJournals(app)
        store.saveCloudTeams(emptyList())
        _state.update { it.copy(cloud = it.cloud.copy(email = null, teams = emptyList(), lastSyncAt = null, lastError = null)) }
        reloadFromDisk()
    }

    /** Supprime l'espace perso en ligne et le compte, quitte les équipes ; les données perso du téléphone restent. */
    fun deleteCloudData(activityContext: Context) = cloudAction {
        val app = getApplication<Application>()
        SyncScheduler.disable(app)
        CloudAccount.deleteEverything(activityContext)
        store.cloudTeams.first().forEach { AppSyncStore.forgetSpace(app, it.id) }
        AppStorage.resetAllJournals(app)
        store.saveCloudTeams(emptyList())
        _state.update {
            it.copy(
                cloud = it.cloud.copy(
                    email = null, teams = emptyList(), lastSyncAt = null, lastError = null,
                    message = "Sauvegarde en ligne et compte supprimés. Tes données perso restent sur ce téléphone.",
                ),
            )
        }
        reloadFromDisk()
    }

    fun setSyncWifiOnly(wifiOnly: Boolean) {
        viewModelScope.launch {
            store.saveSyncWifiOnly(wifiOnly)
            _state.update { it.copy(cloud = it.cloud.copy(wifiOnly = wifiOnly)) }
            if (_state.value.cloud.enabled) SyncScheduler.enable(getApplication(), wifiOnly)
        }
    }

    /** Jours gardés en entier sur le téléphone ; le reste n'est plus qu'en ligne (appliqué à la synchronisation). */
    fun setKeepDays(days: Int?) {
        viewModelScope.launch {
            store.saveKeepOnPhoneDays(days)
            _state.update { it.copy(cloud = it.cloud.copy(keepDays = days)) }
            syncChanges()
        }
    }

    fun syncNow() {
        if (_state.value.cloud.enabled) SyncScheduler.syncNow(getApplication())
    }

    /** Version complète d'un élément qui n'est plus qu'en ligne. */
    private suspend fun download(kind: SyncKind, id: String, spaceId: String?): SyncItem {
        val app = getApplication<Application>()
        val api = CloudConfig.api(app) ?: error("Reconnecte la sauvegarde en ligne pour l'afficher.")
        return try {
            api.backend(spaceId).get(kind, id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error("Elle n'est plus que dans la sauvegarde en ligne : il faut du réseau pour l'afficher.")
        } ?: error("Introuvable dans la sauvegarde en ligne.")
    }

    private suspend fun fullSession(session: TrailSession): TrailSession =
        if (!session.archived) session
        else AppSyncStore.decodeSession(download(SyncKind.SESSION, session.id, session.spaceId)).copy(spaceId = session.spaceId)

    private suspend fun fullTrail(trail: LaidTrail): LaidTrail =
        if (!trail.archived) trail
        else AppSyncStore.decodeTrail(download(SyncKind.TRAIL, trail.id, trail.spaceId)).copy(spaceId = trail.spaceId)

    /** Partage la recherche avec une équipe, ou la reprend en perso ([spaceId] null). */
    fun moveSession(session: TrailSession, spaceId: String?) = run {
        if (session.spaceId == spaceId) return@run
        val moved = fullSession(session).copy(spaceId = spaceId, archived = false, summary = null, updatedAt = System.currentTimeMillis())
        withContext(Dispatchers.IO) { repository.save(moved) }
        recordDeletion(SyncKind.SESSION, session.id, session.spaceId)
        _state.update { s ->
            s.copy(
                sessions = s.sessions.map { if (it.id == moved.id) moved else it },
                openedSession = s.openedSession?.let { if (it.id == moved.id) moved else it },
                message = "Recherche déplacée dans « ${s.cloud.spaceName(spaceId)} ».",
            )
        }
        syncChanges()
    }

    fun moveTrail(trail: LaidTrail, spaceId: String?) = run {
        if (trail.spaceId == spaceId) return@run
        val moved = fullTrail(trail).copy(spaceId = spaceId, archived = false, lengthMeters = null, updatedAt = System.currentTimeMillis())
        withContext(Dispatchers.IO) { trailRepository.save(moved) }
        recordDeletion(SyncKind.TRAIL, trail.id, trail.spaceId)
        _state.update { s ->
            s.copy(
                trails = s.trails.map { if (it.id == moved.id) moved else it },
                openedTrail = s.openedTrail?.let { if (it.id == moved.id) moved else it },
                message = "Piste déplacée dans « ${s.cloud.spaceName(spaceId)} ».",
            )
        }
        syncChanges()
    }

    /** Partage le chien avec une équipe (toute l'équipe pourra le faire chercher), ou le reprend en perso. */
    fun moveDog(dog: Dog, spaceId: String?) {
        if (dog.spaceId == spaceId) return
        viewModelScope.launch {
            recordDeletion(SyncKind.DOG, dog.id, dog.spaceId)
            saveDogs(_state.value.dogs.map { if (it.id == dog.id) it.copy(spaceId = spaceId) else it }, _state.value.activeDogId)
        }
    }

    private fun cloudAction(block: suspend () -> Unit) {
        viewModelScope.launch {
            _state.update { it.copy(cloud = it.cloud.copy(busy = true, message = null)) }
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: GetCredentialCancellationException) {
                // Choix du compte abandonné : rien à signaler.
            } catch (e: Exception) {
                _state.update { it.copy(cloud = it.cloud.copy(message = "Échec : ${e.message ?: e.javaClass.simpleName}")) }
            } finally {
                _state.update { it.copy(cloud = it.cloud.copy(busy = false)) }
            }
        }
    }

    fun login(email: String, password: String) = run {
        if (DemoSession.isDemoAccount(email, password)) {
            startDemo()
            _state.update { it.copy(message = "Compte de démonstration : séance fictive affichée sur l'accueil.") }
            return@run
        }
        val session = api.login(email.trim(), password)
        store.saveSession(session)
        _state.update { it.copy(tractive = session, demo = false, segments = emptyList(), stats = null) }
        fetchTractiveDogs()
    }

    fun startDemo() = _state.update {
        it.copy(
            demo = true,
            openedSession = null,
            openedTrail = null,
            range = DemoSession.range,
            segments = DemoSession.segments,
            stats = TrackStats.of(DemoSession.segments),
            trailLine = DemoSession.trail,
            notes = DemoSession.notes,
            trailNotes = emptyList(),
            loadedOnce = true,
            message = null,
        )
    }

    fun exitDemo() = _state.update {
        it.copy(
            demo = false, range = TimeRange.lastHours(3), segments = emptyList(), stats = null,
            trailLine = emptyList(), notes = emptyList(), trailNotes = emptyList(), loadedOnce = false, message = null,
        )
    }

    // ---------- Chiens ----------

    /** Importe (ou met à jour) les chiens du compte Tractive. */
    fun syncTractiveDogs() = run { fetchTractiveDogs() }

    private suspend fun fetchTractiveDogs() {
        val session = _state.value.tractive ?: return
        val pets = api.pets(session)
        val s = _state.value
        val merged = mergeTractivePets(s.dogs, pets, store.ignoredPetIds.first())
        // Premier import : le chien sélectionné est le premier qui porte un collier.
        val active = s.activeDogId?.takeIf { id -> merged.any { it.id == id } }
            ?: (merged.firstOrNull { it.hasCollar } ?: merged.firstOrNull())?.id
        saveDogs(merged, active)
        _state.update {
            it.copy(
                message = when {
                    pets.isEmpty() -> "Aucun animal trouvé sur ce compte Tractive."
                    else -> "Chiens Tractive à jour : ${pets.joinToString { p -> p.name }}."
                },
            )
        }
    }

    /** Connexion au compte Weenect : ses traceurs deviennent des chiens (ou sont liés aux chiens de même nom). */
    fun loginWeenect(email: String, password: String) = run {
        val session = weenectApi.login(email.trim(), password)
        store.saveWeenect(session)
        _state.update { it.copy(weenect = session) }
        fetchWeenectDogs()
    }

    fun logoutWeenect() {
        viewModelScope.launch {
            store.saveWeenect(null)
            _state.update { it.copy(weenect = null) }
        }
    }

    /** Importe (ou met à jour) les chiens du compte Weenect. */
    fun syncWeenectDogs() = run { fetchWeenectDogs() }

    private suspend fun fetchWeenectDogs() {
        val session = _state.value.weenect ?: return
        val trackers = weenectApi.trackers(session)
        val s = _state.value
        val merged = mergeWeenectTrackers(s.dogs, trackers, store.ignoredPetIds.first())
        val active = s.activeDogId?.takeIf { id -> merged.any { it.id == id } }
            ?: (merged.firstOrNull { it.hasCollar } ?: merged.firstOrNull())?.id
        saveDogs(merged, active)
        _state.update {
            it.copy(
                message = when {
                    trackers.isEmpty() -> "Aucun traceur trouvé sur ce compte Weenect."
                    else -> "Chiens Weenect à jour : ${trackers.joinToString { t -> t.name }}."
                },
            )
        }
    }

    private suspend fun saveDogs(dogs: List<Dog>, activeDogId: String?) {
        val before = _state.value.dogs
        val stamped = stampChangedDogs(before, dogs, System.currentTimeMillis())
        store.saveDogs(stamped, activeDogId)
        _state.update { it.copy(dogs = stamped, activeDogId = activeDogId) }
        if (stamped != before) syncChanges()
    }

    /** Chien qui va chercher ; on revient à la carte vierge. */
    fun selectDog(dog: Dog) {
        viewModelScope.launch {
            if (_state.value.recording != null) return@launch
            saveDogs(_state.value.dogs, dog.id)
            _state.update { it.clearedDisplay() }
        }
    }

    /** Nouveau chien sans collier (sa trace sera prise au téléphone) ; il devient le chien sélectionné. */
    fun addDog(name: String) {
        val clean = name.trim().takeIf { it.isNotEmpty() } ?: return
        viewModelScope.launch {
            val dog = Dog(UUID.randomUUID().toString(), clean)
            saveDogs(_state.value.dogs + dog, dog.id)
        }
    }

    fun renameDog(dog: Dog, name: String) {
        val clean = name.trim().takeIf { it.isNotEmpty() } ?: return
        viewModelScope.launch {
            saveDogs(_state.value.dogs.map { if (it.id == dog.id) it.copy(name = clean) else it }, _state.value.activeDogId)
        }
    }

    /** Retire le chien de l'appli ; ses recherches restent dans « Mes pistes ». */
    fun deleteDog(dog: Dog) {
        viewModelScope.launch {
            val s = _state.value
            if (s.recording?.dogId == dog.id) return@launch
            // Animal Tractive retiré (le chat de la maison…) : pas réimporté à la prochaine synchronisation.
            dog.tractivePetId?.let { store.saveIgnoredPetIds(store.ignoredPetIds.first() + it) }
            dog.weenectTrackerId?.let { store.saveIgnoredPetIds(store.ignoredPetIds.first() + weenectIgnoreKey(it)) }
            recordDeletion(SyncKind.DOG, dog.id, dog.spaceId)
            val remaining = s.dogs.filter { it.id != dog.id }
            saveDogs(remaining, s.activeDogId?.takeIf { it != dog.id } ?: remaining.firstOrNull()?.id)
        }
    }

    fun setRange(range: TimeRange) = _state.update { it.copy(range = range) }

    fun loadTrack() = run {
        val s = _state.value
        if (s.demo) return@run
        val session = s.tractive ?: return@run
        val tracker = s.activeDog?.trackerId ?: error("Ce chien n'a pas de collier associé.")
        require(s.range.isValid) { "L'heure de fin doit être après l'heure de début." }
        val segments = api.positions(session, tracker, s.range.from(), s.range.to())
        _state.update {
            it.copy(
                openedSession = null,
                openedTrail = null,
                trailLine = emptyList(),
                segments = segments,
                stats = TrackStats.of(segments),
                loadedOnce = true,
                message = if (segments.isEmpty()) "Aucune position sur cette période." else null,
            )
        }
    }

    fun setLive(active: Boolean) = run {
        val s = _state.value
        if (s.demo) return@run
        val session = s.tractive ?: return@run
        val tracker = s.activeDog?.trackerId ?: error("Ce chien n'a pas de collier associé.")
        api.setLiveTracking(session, tracker, active)
        _state.update {
            it.copy(message = if (active) "Mode LIVE demandé : il peut mettre une minute à démarrer sur le collier." else "Mode LIVE arrêté.")
        }
    }

    // ---------- Enregistrement : pose de la piste et recherche ----------

    fun setTrackSource(source: TrackSource) {
        viewModelScope.launch {
            store.saveTrackSource(source)
            _state.update { it.copy(trackSource = source) }
        }
    }

    /** Le traceur pose la piste : son parcours est enregistré au GPS du téléphone (autorisation déjà accordée). */
    fun startTrailLaying(spaceId: String? = null) = run {
        if (_state.value.recording != null) return@run
        val recording = ActiveRecording(
            UUID.randomUUID().toString(), _state.value.dogName, TrackSource.PHONE, Instant.now().epochSecond, RecordingKind.TRAIL,
            spaceId = spaceId,
        )
        withContext(Dispatchers.IO) {
            PhoneRecordingService.bufferOf(getApplication()).clear()
            notesBuffer.clear()
        }
        PhoneRecordingService.start(getApplication(), layingTrail = true)
        store.saveActiveRecording(recording)
        store.saveLastSpaceId(recording.spaceId)
        _state.update { it.copy(lastSpaceId = recording.spaceId, recordingNotes = emptyList()) }
        _state.update { it.copy(recording = recording).clearedDisplay() }
    }

    /**
     * Démarre la recherche du chien. Pour le GPS du téléphone, l'autorisation de localisation doit déjà être accordée.
     * [remember] : enregistre [source] comme choix pour les recherches suivantes.
     * [trailId] : piste posée que le chien va suivre.
     */
    /**
     * [corridorMeters] : mode formateur (piste visible, alerte quand l'équipe sort d'un couloir de cette largeur) ;
     * la position de l'équipe est alors celle de ce téléphone, porté par le formateur.
     */
    fun startRecording(
        source: TrackSource, remember: Boolean = false, trailId: String? = null, spaceId: String? = null, corridorMeters: Int? = null,
    ) = run {
        if (_state.value.recording != null) return@run
        val instructor = corridorMeters != null && trailId != null
        if (remember) {
            store.saveTrackSource(source)
            _state.update { it.copy(trackSource = source) }
        }
        val s = _state.value
        // « Collier » choisi : celui que porte le chien, Tractive ou Weenect. Mode formateur : toujours ce téléphone.
        val actual = if (instructor) {
            TrackSource.PHONE
        } else if (source.isCollar) {
            s.collarSourceOf(s.activeDog) ?: error("${s.dogName} n'a pas de collier connecté : connecte son compte dans les paramètres.")
        } else {
            source
        }
        val recording = ActiveRecording(
            UUID.randomUUID().toString(), s.dogName, actual, Instant.now().epochSecond, RecordingKind.SEARCH, trailId, s.activeDog?.id, spaceId,
            corridorMeters = corridorMeters.takeIf { instructor },
        )
        if (instructor) {
            store.saveCorridorMeters(corridorMeters)
            _state.update { it.copy(corridorMeters = corridorMeters) }
        }
        var message: String? = null
        when (actual) {
            TrackSource.PHONE -> {
                withContext(Dispatchers.IO) { PhoneRecordingService.bufferOf(getApplication()).clear() }
                PhoneRecordingService.start(getApplication(), guideTrailId = recording.trailId.takeIf { instructor }, corridorMeters = recording.corridorMeters)
            }
            TrackSource.TRACTIVE -> {
                val session = s.tractive ?: error("Connecte d'abord le collier Tractive dans les paramètres.")
                val tracker = s.activeDog?.trackerId ?: error("${s.dogName} n'a pas de collier associé.")
                // Sans le mode LIVE, le collier n'envoie qu'un point toutes les quelques minutes.
                message = try {
                    api.setLiveTracking(session, tracker, true)
                    "Recherche démarrée, mode LIVE demandé au collier."
                } catch (e: TractiveAuthException) {
                    throw e
                } catch (e: Exception) {
                    "Recherche démarrée, mais le mode LIVE n'a pas pu être activé : active-le dans l'appli Tractive."
                }
            }
            TrackSource.WEENECT -> {
                val session = s.weenect ?: error("Connecte d'abord le compte Weenect dans les paramètres.")
                val tracker = s.activeDog?.weenectTrackerId ?: error("${s.dogName} n'a pas de traceur Weenect associé.")
                message = try {
                    weenectApi.superLive(session, tracker)
                    "Recherche démarrée, super live demandé au traceur Weenect."
                } catch (e: WeenectAuthException) {
                    throw e
                } catch (e: Exception) {
                    "Recherche démarrée, mais le super live n'a pas pu être activé : active-le dans l'appli Weenect."
                }
            }
            TrackSource.GPX -> error("Une trace GPX s'importe depuis le menu, elle ne s'enregistre pas.")
        }
        if (actual == TrackSource.WEENECT) keepWeenectLive(recording)
        if (instructor) {
            message = "Mode formateur : piste affichée, ce téléphone vibre si l'équipe sort du couloir de ${corridorMeters} m."
        }
        withContext(Dispatchers.IO) { notesBuffer.clear() }
        store.saveActiveRecording(recording)
        store.saveLastSpaceId(recording.spaceId)
        _state.update { it.copy(lastSpaceId = recording.spaceId) }
        _state.update { it.copy(recording = recording, recordingNotes = emptyList(), message = message).clearedDisplay() }
        publishLive(recording)
        // Mode formateur : la piste suivie est affichée pendant la recherche.
        if (instructor) {
            val guide = _state.value.trails.find { it.id == trailId }?.let { fullTrail(it) }
            _state.update { it.copy(trailLine = guide?.points.orEmpty()) }
        }
    }

    // ---------- Notes pendant la recherche, ou signalements du traceur pendant la pose ----------

    /** Note posée maintenant ; sa position sera retrouvée sur la trace (ou le parcours du traceur) à la fin. */
    fun addNote(type: NoteType, comment: String? = null) {
        val recording = _state.value.recording ?: return
        val note = SearchNote(UUID.randomUUID().toString(), Instant.now().epochSecond, type, comment?.trim()?.takeIf { it.isNotEmpty() })
        viewModelScope.launch {
            withContext(Dispatchers.IO) { notesBuffer.append(note) }
            if (_state.value.recording?.id == recording.id) _state.update { it.copy(recordingNotes = it.recordingNotes + note) }
        }
    }

    /** Précision ajoutée à la dernière note (« chien au portail », « route passante »…), après coup. */
    fun commentLastNote(comment: String) {
        val clean = comment.trim().takeIf { it.isNotEmpty() } ?: return
        val last = _state.value.recordingNotes.lastOrNull() ?: return
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                val notes = notesBuffer.read().map { if (it.id == last.id) it.copy(comment = clean) else it }
                notesBuffer.clear()
                notes.forEach(notesBuffer::append)
            }
            _state.update { s -> s.copy(recordingNotes = s.recordingNotes.map { if (it.id == last.id) it.copy(comment = clean) else it }) }
        }
    }

    /** Annule la dernière note (appui par erreur, le chien tire sur la longe…). */
    fun undoLastNote() {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { notesBuffer.removeLast() }
            _state.update { it.copy(recordingNotes = it.recordingNotes.dropLast(1)) }
        }
    }

    /** Complète ou corrige une note d'une recherche enregistrée. */
    fun updateNote(note: SearchNote) = editNotes { notes -> notes.map { if (it.id == note.id) note else it } }

    fun deleteNote(note: SearchNote) = editNotes { notes -> notes.filter { it.id != note.id } }

    private fun editNotes(change: (List<SearchNote>) -> List<SearchNote>) {
        val session = _state.value.openedSession ?: return
        val updated = session.copy(notes = change(session.notes), updatedAt = System.currentTimeMillis())
        viewModelScope.launch {
            withContext(Dispatchers.IO) { repository.save(updated) }
            syncChanges()
            _state.update {
                it.copy(
                    openedSession = updated,
                    notes = updated.notes,
                    sessions = it.sessions.map { old -> if (old.id == updated.id) updated else old },
                )
            }
        }
    }

    fun setQuickNotes(types: List<NoteType>) {
        viewModelScope.launch {
            store.saveQuickNotes(types)
            _state.update { it.copy(quickNotes = types) }
        }
    }

    /** Termine l'enregistrement en cours : pose de la piste ou recherche du chien. */
    fun stopRecording(outcome: NoteType? = null) = run {
        val recording = _state.value.recording ?: return@run
        when (recording.kind) {
            RecordingKind.TRAIL -> finishTrail(recording)
            RecordingKind.SEARCH -> finishSearch(recording, outcome)
        }
    }

    private suspend fun finishTrail(recording: ActiveRecording) {
        val endedAt = Instant.now().epochSecond
        val points = withContext(Dispatchers.IO) { PhoneRecordingService.stop(getApplication()) }
        store.saveActiveRecording(null)
        if (points.isEmpty()) {
            _state.update { it.copy(recording = null, message = "Aucune position GPS enregistrée : la piste n'a pas été gardée.") }
            return
        }
        // Signalements du traceur, placés sur son parcours.
        val notes = locateNotes(withContext(Dispatchers.IO) { notesBuffer.read() }, points)
        val laidBy = CloudAccount.current(getApplication())?.name
        val trail = LaidTrail(
            recording.id, recording.startedAt, endedAt, points, updatedAt = System.currentTimeMillis(), spaceId = recording.spaceId,
            notes = notes, laidBy = laidBy,
        )
        withContext(Dispatchers.IO) {
            trailRepository.save(trail)
            notesBuffer.clear()
        }
        syncChanges()
        // Piste d'équipe : elle doit partir vite. Si la synchronisation attend le Wi-Fi, le traceur est prévenu dès qu'un réseau est là.
        val cloud = _state.value.cloud
        val forTeam = trail.spaceId != null && cloud.enabled
        if (forTeam && cloud.wifiOnly) TrailShareReminderWorker.schedule(getApplication(), trail.id)
        _state.update {
            it.copy(
                recording = null,
                trails = listOf(trail) + it.trails.filter { old -> old.id != trail.id },
                message = when {
                    forTeam && cloud.wifiOnly -> "Piste enregistrée. Synchronisation en Wi-Fi seulement : envoie-la à l'équipe depuis la notification."
                    forTeam -> "Piste enregistrée, envoyée à l'équipe dès que le réseau le permet."
                    else -> "Piste enregistrée. Laisse-la vieillir, puis lance la recherche."
                },
            )
        }
        showTrail(trail)
        fetchTrailWeather(trail)
        _state.update { it.copy(logEditor = LogTarget(trail = true, id = trail.id)) }
    }

    private suspend fun finishSearch(recording: ActiveRecording, outcome: NoteType?) {
        val endedAt = Instant.now().epochSecond
        endLive(recording)
        // Issue choisie en terminant : notée à l'heure de fin (écrite avant la relecture des notes).
        if (outcome != null) withContext(Dispatchers.IO) { notesBuffer.append(SearchNote(UUID.randomUUID().toString(), endedAt, outcome)) }
        // Sorties du couloir (mode formateur), lues avant l'arrêt du GPS qui les efface.
        val corridorExits = PhoneRecordingService.corridorStatus.value?.exits?.takeIf { recording.corridorMeters != null }
        var message: String? = null
        val segments: List<List<Position>> = when (recording.source) {
            TrackSource.PHONE -> {
                val points = withContext(Dispatchers.IO) { PhoneRecordingService.stop(getApplication()) }
                if (points.isEmpty()) message = "Aucune position GPS enregistrée : signal trop faible ?"
                listOf(points).filter { it.isNotEmpty() }
            }
            TrackSource.TRACTIVE, TrackSource.WEENECT -> fetchCollarTrack(recording.source, recording.dogId, recording.startedAt, endedAt).also { segs ->
                if (segs.isEmpty()) message = "Trace du collier pas encore disponible : rouvre la recherche un peu plus tard depuis « Mes pistes »."
                if (recording.source == TrackSource.TRACTIVE) stopLiveQuietly(recording.dogId)
                weenectLive?.cancel()
            }
            TrackSource.GPX -> emptyList()
        }
        val trail = recording.trailId?.let { id ->
            _state.value.trails.find { it.id == id } ?: withContext(Dispatchers.IO) { trailRepository.load(id) }
        }
        val notes = withContext(Dispatchers.IO) { notesBuffer.read() }
        val session = TrailSession(
            recording.id, recording.dogName, recording.source, recording.startedAt, endedAt, segments,
            trailId = trail?.id, trail = trail?.points.orEmpty(), trailEndedAt = trail?.endedAt,
            notes = locateNotes(notes, segments.flatten()), dogId = recording.dogId, updatedAt = System.currentTimeMillis(), spaceId = recording.spaceId,
            trailNotes = trail?.notes.orEmpty(), trailWeather = trail?.weather, log = trail?.log?.forSearch(),
            corridorMeters = recording.corridorMeters, corridorExits = corridorExits ?: recording.corridorMeters?.let { 0 },
        )
        withContext(Dispatchers.IO) {
            repository.save(session)
            notesBuffer.clear()
        }
        syncChanges()
        store.saveActiveRecording(null)
        _state.update {
            it.copy(
                recording = null,
                recordingNotes = emptyList(),
                sessions = listOf(session) + it.sessions.filter { old -> old.id != session.id },
                message = message,
            )
        }
        showSession(session)
        fetchSessionWeather(session)
        _state.update { it.copy(logEditor = LogTarget(trail = false, id = session.id)) }
    }

    /** Positions du collier de [dogId] pendant la recherche (avec une marge d'une minute). Vide en cas d'échec réseau. */
    private suspend fun fetchCollarTrack(source: TrackSource, dogId: String?, startedAt: Long, endedAt: Long): List<List<Position>> {
        val s = _state.value
        val from = Instant.ofEpochSecond(startedAt - 60)
        val to = Instant.ofEpochSecond(endedAt + 60)
        return try {
            when (source) {
                TrackSource.TRACTIVE -> {
                    val session = s.tractive ?: return emptyList()
                    val tracker = s.trackerOf(dogId) ?: return emptyList()
                    api.positions(session, tracker, from, to)
                }
                TrackSource.WEENECT -> {
                    val session = s.weenect ?: return emptyList()
                    val tracker = s.weenectTrackerOf(dogId) ?: return emptyList()
                    listOf(weenectApi.positions(session, tracker, from, to)).filter { it.isNotEmpty() }
                }
                else -> emptyList()
            }
        } catch (e: TractiveAuthException) {
            throw e
        } catch (e: WeenectAuthException) {
            throw e
        } catch (e: Exception) {
            emptyList()
        }
    }

    /**
     * Le super live Weenect s'arrête seul après quelques minutes : il est redemandé toutes les 4 minutes
     * tant que la recherche dure (appli ouverte ou en arrière-plan).
     */
    private fun keepWeenectLive(recording: ActiveRecording) {
        weenectLive?.cancel()
        weenectLive = viewModelScope.launch {
            while (true) {
                delay(WEENECT_LIVE_RENEW_MS)
                val s = _state.value
                if (s.recording?.id != recording.id) break
                val session = s.weenect ?: break
                val tracker = s.weenectTrackerOf(recording.dogId) ?: break
                runCatching { weenectApi.superLive(session, tracker) }
            }
        }
    }

    private suspend fun stopLiveQuietly(dogId: String?) {
        val s = _state.value
        val session = s.tractive ?: return
        val tracker = s.trackerOf(dogId) ?: return
        runCatching { api.setLiveTracking(session, tracker, false) }
    }

    // ---------- Mes pistes ----------

    fun openSession(opened: TrailSession) = run {
        // Recherche qui n'est plus qu'en ligne : téléchargée pour l'affichage (le téléphone garde le résumé).
        val session = fullSession(opened)
        showSession(session)
        fetchSessionWeather(session)
        // Recherche au collier enregistrée avant que Tractive ait transmis les positions : nouvel essai.
        val dogId = session.dogId ?: _state.value.dogs.find { it.name == session.dogName }?.id
        val collarKnown = when (session.source) {
            TrackSource.TRACTIVE -> _state.value.trackerOf(dogId) != null
            TrackSource.WEENECT -> _state.value.weenectTrackerOf(dogId) != null
            else -> false
        }
        if (collarKnown && session.segments.isEmpty()) {
            val segments = fetchCollarTrack(session.source, dogId, session.startedAt, session.endedAt)
            if (segments.isEmpty()) {
                _state.update { it.copy(message = "Le collier n'a toujours pas transmis de positions pour cette recherche.") }
            } else {
                // Notes posées avant que le collier ait transmis ses positions : on les place maintenant.
                val updated = session.copy(
                    segments = segments, notes = locateNotes(session.notes, segments.flatten()), updatedAt = System.currentTimeMillis(),
                )
                withContext(Dispatchers.IO) { repository.save(updated) }
                syncChanges()
                _state.update { it.copy(sessions = it.sessions.map { old -> if (old.id == updated.id) updated else old }) }
                showSession(updated)
            }
        }
    }

    private fun showSession(stored: TrailSession) = _state.update {
        // Notes des coachs de l'équipe rattachées à l'affichage (elles restent à part dans la sauvegarde).
        val session = stored.withCoachNotes(it.coachSessions)
        it.copy(
            openedSession = session, openedTrail = null, demo = false, segments = session.segments,
            stats = TrackStats.of(session.segments), trailLine = session.trail, notes = session.notes, trailNotes = session.trailNotes,
            loadedOnce = true,
        )
    }

    /**
     * Associe la piste du traceur à la recherche affichée (posée sur un autre téléphone de l'équipe, arrivée après
     * le départ du chien), ou la change ; [trailId] null : la recherche n'a plus de piste.
     */
    fun linkTrail(trailId: String?) = run {
        val session = _state.value.openedSession ?: return@run
        val trail = trailId?.let { id ->
            val known = _state.value.trails.find { it.id == id } ?: withContext(Dispatchers.IO) { trailRepository.load(id) }
            fullTrail(known ?: error("Piste introuvable."))
        }
        val updated = session.withTrail(trail)
        withContext(Dispatchers.IO) { repository.save(updated) }
        syncChanges()
        _state.update {
            it.copy(
                sessions = it.sessions.map { old -> if (old.id == updated.id) updated else old },
                message = if (trail == null) "La recherche n'a plus de piste associée." else "Piste du traceur associée : la comparaison est faite.",
            )
        }
        showSession(updated)
    }

    // ---------- Mode coach ----------

    /** Recherches en cours dans l'équipe [spaceId], à coacher en direct (celle de ce téléphone exclue). */
    fun loadLiveSearches(spaceId: String) {
        _state.update { it.copy(liveSearches = null, liveSearchesFailed = false) }
        viewModelScope.launch {
            val api = CloudConfig.api(getApplication())
            val list = api?.let { runCatching { LiveApi(it).searches(spaceId) }.getOrNull() }
            val here = _state.value.recording?.id
            _state.update { it.copy(liveSearches = list?.filter { s -> s.id != here }.orEmpty(), liveSearchesFailed = list == null) }
        }
    }

    /**
     * Commence à coacher la recherche de [dogName] dans l'équipe [spaceId] ; [live] : recherche suivie en direct
     * (trace du chien sur la carte, notes transmises au maître-chien pendant la recherche).
     */
    fun startCoaching(spaceId: String, dogName: String, dogId: String?, live: LiveSearch?) = run {
        val s = _state.value
        if (s.recording != null || s.coaching != null) return@run
        val coaching = CoachRun(
            UUID.randomUUID().toString(), spaceId, Instant.now().epochSecond, live?.dogName ?: dogName.trim().ifEmpty { "Chien" },
            dogId.takeIf { live == null }, live?.id, live?.handlerName, live?.trailId,
        )
        withContext(Dispatchers.IO) { coachBuffer.clear() }
        store.saveCoachRun(coaching)
        val trail = coaching.trailId?.let { id -> s.trails.find { it.id == id } }
        _state.update {
            it.copy(coaching = coaching, coachNotes = emptyList(), coachLive = live?.let { CoachLive() }).clearedDisplay()
                .copy(trailLine = trail?.points.orEmpty(), trailNotes = trail?.notes.orEmpty())
        }
        if (coaching.searchId != null) followLive(coaching)
    }

    /** Note du coach, à l'heure où elle est prise ; transmise tout de suite au maître-chien en direct. */
    fun addCoachNote(type: NoteType, comment: String? = null) {
        val coaching = _state.value.coaching ?: return
        val note = SearchNote(UUID.randomUUID().toString(), Instant.now().epochSecond, type, comment?.trim()?.takeIf { it.isNotEmpty() })
        viewModelScope.launch {
            withContext(Dispatchers.IO) { coachBuffer.append(note) }
            _state.update { it.copy(coachNotes = it.coachNotes + note) }
            refreshCoachMap()
            if (coaching.searchId != null) sendCoachNotes(coaching)
        }
    }

    fun undoCoachNote() {
        viewModelScope.launch {
            val removed = withContext(Dispatchers.IO) { coachBuffer.removeLast() } ?: return@launch
            sentCoachNotes -= removed.id
            _state.update { it.copy(coachNotes = it.coachNotes.filter { n -> n.id != removed.id }) }
            refreshCoachMap()
        }
    }

    /** Fin du coaching : les notes sont gardées et partagées avec l'équipe, elles rejoindront la recherche du chien. */
    fun finishCoaching() = run {
        val coaching = _state.value.coaching ?: return@run
        coachFollow?.cancel()
        val notes = withContext(Dispatchers.IO) { coachBuffer.read() }
        // Dernier envoi en direct des notes pas encore parties (le maître-chien les voit avant de terminer).
        if (coaching.searchId != null) runCatching { sendCoachNotes(coaching) }
        val message = if (notes.isEmpty()) {
            "Coaching terminé, sans note."
        } else {
            val saved = CoachSession(
                coaching.id, coaching.spaceId, coaching.startedAt, Instant.now().epochSecond, coaching.dogName, coaching.dogId,
                coaching.searchId, CloudAccount.current(getApplication())?.name, notes, updatedAt = System.currentTimeMillis(),
            )
            withContext(Dispatchers.IO) { coachRepository.save(saved) }
            syncChanges()
            _state.update { it.copy(coachSessions = listOf(saved) + it.coachSessions) }
            "${notes.size} note${if (notes.size > 1) "s" else ""} de coach enregistrée${if (notes.size > 1) "s" else ""} : elles rejoignent la recherche de ${coaching.dogName} dans l'équipe."
        }
        withContext(Dispatchers.IO) { coachBuffer.clear() }
        store.saveCoachRun(null)
        sentCoachNotes.clear()
        _state.update { it.copy(coaching = null, coachNotes = emptyList(), coachLive = null, message = message).clearedDisplay() }
    }

    /** Notes déjà transmises au maître-chien (une note renvoyée est ignorée par le serveur). */
    private val sentCoachNotes = mutableSetOf<String>()
    private var coachFollow: Job? = null

    private suspend fun sendCoachNotes(coaching: CoachRun) {
        val team = coaching.spaceId ?: return
        val searchId = coaching.searchId ?: return
        val api = CloudConfig.api(getApplication()) ?: return
        val pending = _state.value.coachNotes.filter { it.id !in sentCoachNotes }
        for (note in pending) {
            runCatching { LiveApi(api).sendNote(team, searchId, note) }.onSuccess { sentCoachNotes += note.id }.onFailure { return }
        }
    }

    /** Coaching en direct : trace du chien lue toutes les quelques secondes, notes en attente renvoyées. */
    private fun followLive(coaching: CoachRun) {
        coachFollow?.cancel()
        coachFollow = viewModelScope.launch {
            val team = coaching.spaceId ?: return@launch
            val searchId = coaching.searchId ?: return@launch
            var after = 0L
            while (_state.value.coaching?.id == coaching.id) {
                val api = CloudConfig.api(getApplication())
                val update = api?.let { runCatching { LiveApi(it).read(team, searchId, after, notesAfter = NO_NOTES) }.getOrNull() }
                if (update != null) {
                    after = update.points.lastOrNull()?.time ?: after
                    _state.update { s ->
                        val live = s.coachLive ?: CoachLive()
                        s.copy(coachLive = live.copy(track = live.track + update.points, lastReadAt = Instant.now().epochSecond, online = true, ended = update.search.ended))
                    }
                    refreshCoachMap()
                    sendCoachNotes(coaching)
                } else {
                    _state.update { s -> s.copy(coachLive = (s.coachLive ?: CoachLive()).copy(online = false)) }
                }
                delay(LIVE_FOLLOW_MS)
            }
        }
    }

    /** Carte du coach : trace du chien reçue en direct, ses notes placées dessus. */
    private fun refreshCoachMap() = _state.update { s ->
        val track = s.coachLive?.track.orEmpty()
        s.copy(segments = if (track.isEmpty()) emptyList() else listOf(track), notes = locateNotes(s.coachNotes, track))
    }

    /** Partager ses recherches d'équipe en direct (mode coach) ; réglage des équipes. */
    fun setLiveSharing(enabled: Boolean) {
        viewModelScope.launch {
            store.saveLiveSharing(enabled)
            _state.update { it.copy(liveSharing = enabled) }
        }
    }

    // ---------- Recherche d'équipe suivie en direct (côté maître-chien) ----------

    private var livePublisher: Job? = null

    /**
     * Recherche d'équipe en cours ici : publiée pour que les autres membres la coachent. La trace du chien part toutes
     * les 5 s (GPS du téléphone) ou toutes les 30 s (collier, lue chez le fabricant), et les notes des coachs arrivent.
     * Sans réseau, on réessaie : rien n'est perdu, la recherche est enregistrée sur le téléphone comme d'habitude.
     */
    private fun publishLive(recording: ActiveRecording) {
        val team = recording.spaceId ?: return
        val cloud = _state.value.cloud
        if (!_state.value.liveSharing || recording.kind != RecordingKind.SEARCH) return
        livePublisher?.cancel()
        livePublisher = viewModelScope.launch {
            if (!cloud.enabled && CloudAccount.current(getApplication()) == null) return@launch
            var published = false
            var sentUpTo = 0L
            var notesAfter = 0L
            var lastCollarRead = 0L
            while (_state.value.recording?.id == recording.id) {
                val api = CloudConfig.api(getApplication())
                if (api != null) {
                    val live = LiveApi(api)
                    val ok = runCatching {
                        if (!published) {
                            live.publish(team, recording.id, recording.dogName, recording.startedAt, recording.trailId)
                            published = true
                        }
                        val now = Instant.now().epochSecond
                        val points = when {
                            recording.source == TrackSource.PHONE -> PhoneRecordingService.track.value
                            recording.source.isCollar && now - lastCollarRead >= COLLAR_LIVE_S -> {
                                lastCollarRead = now
                                fetchCollarTrack(recording.source, recording.dogId, recording.startedAt, now).flatten()
                            }
                            else -> emptyList()
                        }.filter { it.time > sentUpTo }
                        if (points.isNotEmpty()) {
                            live.sendPoints(team, recording.id, points)
                            sentUpTo = points.maxOf { it.time }
                        }
                        val update = live.read(team, recording.id, after = NO_POINTS, notesAfter = notesAfter)
                        if (update.notes.isNotEmpty()) {
                            notesAfter = update.notes.maxOf { it.seq }
                            val known = _state.value.liveCoachNotes.map { it.id }.toSet()
                            val fresh = update.notes.map { it.note }.filter { it.id !in known }
                            if (fresh.isNotEmpty()) _state.update { it.copy(liveCoachNotes = it.liveCoachNotes + fresh) }
                        }
                    }.isSuccess
                    _state.update { it.copy(liveOnline = ok) }
                }
                delay(LIVE_PUBLISH_MS)
            }
        }
    }

    /** Recherche terminée : plus proposée aux coachs (essai unique, sans réseau elle disparaît d'elle-même). */
    private fun endLive(recording: ActiveRecording) {
        livePublisher?.cancel()
        livePublisher = null
        _state.update { it.copy(liveCoachNotes = emptyList(), liveOnline = false) }
        val team = recording.spaceId ?: return
        viewModelScope.launch {
            val api = CloudConfig.api(getApplication()) ?: return@launch
            runCatching { LiveApi(api).publish(team, recording.id, recording.dogName, recording.startedAt, recording.trailId, ended = true) }
        }
    }

    /** Appli à l'écran : coup d'œil aux équipes chaque minute, pour voir arriver une piste posée par un autre membre. */
    private var teamWatch: Job? = null

    fun setForeground(foreground: Boolean) {
        teamWatch?.cancel()
        teamWatch = null
        if (!foreground) return
        teamWatch = viewModelScope.launch {
            while (true) {
                val cloud = _state.value.cloud
                if (cloud.enabled && cloud.teams.isNotEmpty()) {
                    runCatching { withContext(Dispatchers.IO) { CloudSync.checkTeams(getApplication()) } }
                }
                delay(TEAM_WATCH_MS)
            }
        }
    }

    fun openTrail(trail: LaidTrail) = run {
        val full = fullTrail(trail)
        showTrail(full)
        fetchTrailWeather(full)
    }

    // ---------- Météo (Open-Meteo), récupérée après coup : sans réseau, nouvel essai à la prochaine ouverture ----------

    /** La météo n'est disponible que sur les 3 derniers mois. */
    private fun weatherStillAvailable(epochSeconds: Long) = Instant.now().epochSecond - epochSeconds < 90 * 86_400L

    /** Météo au début de la pose, au premier point du parcours du traceur. */
    private fun fetchTrailWeather(trail: LaidTrail) {
        val start = trail.points.firstOrNull() ?: return
        if (trail.weather != null || trail.archived || !weatherStillAvailable(trail.startedAt)) return
        viewModelScope.launch {
            val weather = weatherApi.at(start.lat, start.lon, trail.startedAt) ?: return@launch
            val current = withContext(Dispatchers.IO) { trailRepository.load(trail.id) } ?: return@launch
            if (current.weather != null || current.archived) return@launch
            val updated = current.copy(weather = weather, updatedAt = System.currentTimeMillis())
            withContext(Dispatchers.IO) { trailRepository.save(updated) }
            _state.update { s ->
                s.copy(
                    trails = s.trails.map { if (it.id == updated.id) updated else it },
                    openedTrail = s.openedTrail?.let { if (it.id == updated.id) updated else it },
                )
            }
            syncChanges()
        }
    }

    /** Météo au départ du chien, au premier point de sa trace (ou au départ de la piste suivie). */
    private fun fetchSessionWeather(session: TrailSession) {
        val start = session.segments.firstOrNull()?.firstOrNull() ?: session.trail.firstOrNull() ?: return
        if (session.weather != null || session.archived || !weatherStillAvailable(session.startedAt)) return
        viewModelScope.launch {
            val weather = weatherApi.at(start.lat, start.lon, session.startedAt) ?: return@launch
            val current = withContext(Dispatchers.IO) { repository.load(session.id) } ?: return@launch
            if (current.weather != null || current.archived) return@launch
            val updated = current.copy(weather = weather, updatedAt = System.currentTimeMillis())
            withContext(Dispatchers.IO) { repository.save(updated) }
            _state.update { s ->
                s.copy(
                    sessions = s.sessions.map { if (it.id == updated.id) updated else it },
                    openedSession = s.openedSession?.let { if (it.id == updated.id) updated else it },
                )
            }
            syncChanges()
        }
    }

    private fun showTrail(trail: LaidTrail) = _state.update {
        it.copy(
            openedTrail = trail, openedSession = null, demo = false, segments = emptyList(),
            stats = null, trailLine = trail.points, notes = emptyList(), trailNotes = trail.notes, loadedOnce = true,
        )
    }

    fun closeSession() = _state.update { it.clearedDisplay() }

    // ---------- Carnet d'entraînement ----------

    /** Carnet de la piste ou de la recherche affichée. */
    fun openLogEditor() {
        val s = _state.value
        val target = s.openedSession?.let { LogTarget(false, it.id) } ?: s.openedTrail?.let { LogTarget(true, it.id) } ?: return
        _state.update { it.copy(logEditor = target) }
    }

    fun closeLogEditor() = _state.update { it.copy(logEditor = null) }

    /** Enregistre le carnet (vide : retiré) et le synchronise avec la piste ou la recherche. */
    fun saveLog(log: TrainingLog) {
        val target = _state.value.logEditor ?: return
        val clean = log.cleaned()
        viewModelScope.launch {
            val now = System.currentTimeMillis()
            if (target.trail) {
                val current = _state.value.trails.find { it.id == target.id }
                    ?: withContext(Dispatchers.IO) { trailRepository.load(target.id) } ?: return@launch
                val updated = current.copy(log = clean, updatedAt = now)
                withContext(Dispatchers.IO) { trailRepository.save(updated) }
                _state.update { s ->
                    s.copy(
                        logEditor = null,
                        trails = s.trails.map { if (it.id == updated.id) updated else it },
                        openedTrail = s.openedTrail?.let { if (it.id == updated.id) it.copy(log = clean, updatedAt = now) else it },
                    )
                }
            } else {
                val current = _state.value.sessions.find { it.id == target.id }
                    ?: withContext(Dispatchers.IO) { repository.load(target.id) } ?: return@launch
                val updated = current.copy(log = clean, updatedAt = now)
                withContext(Dispatchers.IO) { repository.save(updated) }
                _state.update { s ->
                    s.copy(
                        logEditor = null,
                        sessions = s.sessions.map { if (it.id == updated.id) updated else it },
                        openedSession = s.openedSession?.let { if (it.id == updated.id) it.copy(log = clean, updatedAt = now) else it },
                    )
                }
            }
            syncChanges()
        }
    }

    // ---------- Cartes hors ligne ----------

    private suspend fun refreshOfflineZones() {
        runCatching { offlineMaps.zones() }.onSuccess { zones -> _state.update { it.copy(offlineZones = zones) } }
    }

    /**
     * Télécharge le plan IGN de la zone affichée (ou de 3 km autour de son centre si la carte est trop dézoomée),
     * pour s'en servir sans réseau. Le téléchargement continue si l'on change d'écran.
     */
    fun downloadOfflineArea(visible: Area) {
        if (_state.value.offlineDownload != null) return
        val area = downloadArea(visible)
        val tiles = estimateTiles(area)
        if (tiles > OFFLINE_MAX_TILES) {
            _state.update { it.copy(message = "Zone trop grande : rapprochez la carte du terrain d'entraînement.") }
            return
        }
        val now = Instant.now().epochSecond
        val name = "Zone du ${formatSessionDate(now)}"
        _state.update { it.copy(offlineDownload = OfflineDownload(name, 0, tiles)) }
        viewModelScope.launch {
            try {
                downloadingZone = offlineMaps.download(
                    area, name, now,
                    onProgress = { p -> _state.update { s -> s.copy(offlineDownload = s.offlineDownload?.copy(percent = p)) } },
                    onDone = { error ->
                        downloadingZone = null
                        _state.update {
                            it.copy(
                                offlineDownload = null,
                                message = error ?: "« $name » téléchargée : la carte s'affiche sans réseau dans cette zone.",
                            )
                        }
                        viewModelScope.launch { refreshOfflineZones() }
                    },
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(offlineDownload = null, message = "Téléchargement impossible : ${e.message}") }
            }
        }
    }

    fun cancelOfflineDownload() {
        val id = downloadingZone
        downloadingZone = null
        _state.update { it.copy(offlineDownload = null) }
        viewModelScope.launch {
            id?.let { runCatching { offlineMaps.delete(it) } }
            refreshOfflineZones()
        }
    }

    fun deleteOfflineZone(zone: OfflineZone) {
        viewModelScope.launch {
            runCatching { offlineMaps.delete(zone.id) }
                .onFailure { e -> _state.update { it.copy(message = "Suppression impossible : ${e.message}") } }
            refreshOfflineZones()
        }
    }

    // ---------- Import d'un fichier GPX (Garmin, autre appareil ou appli) ----------

    /** Lit le fichier choisi ; on demande ensuite si c'est une piste posée ou la trace d'un chien. */
    fun importGpx(uri: Uri) = run {
        val app = getApplication<Application>()
        val track = withContext(Dispatchers.IO) {
            app.contentResolver.openInputStream(uri)?.use { Gpx.parse(it) } ?: throw GpxException("Fichier illisible.")
        }
        _state.update { it.copy(gpxImport = track) }
    }

    fun cancelGpxImport() = _state.update { it.copy(gpxImport = null) }

    /** Heure de départ du fichier ; sans heures dans le fichier, la trace est datée de maintenant. */
    private fun datedImport(track: GpxTrack): Pair<GpxTrack, String?> =
        if (track.hasTimes) track to null
        else track.startingAt(Instant.now().epochSecond) to "Le fichier ne donne pas l'heure des points : la trace est datée de l'import."

    /** Le fichier est le parcours du traceur : nouvelle piste posée. */
    fun importGpxAsTrail() = run {
        val (track, note) = datedImport(_state.value.gpxImport ?: return@run)
        val points = track.points
        val trail = LaidTrail(
            UUID.randomUUID().toString(), track.startedAt!!, track.endedAt!!, points,
            updatedAt = System.currentTimeMillis(), spaceId = null,
        )
        withContext(Dispatchers.IO) { trailRepository.save(trail) }
        syncChanges()
        _state.update {
            it.copy(gpxImport = null, trails = listOf(trail) + it.trails, message = note ?: "Piste importée.")
        }
        showTrail(trail)
        fetchTrailWeather(trail)
    }

    /** Le fichier est la trace de [dogId] ; [trailId] : piste posée qu'il suivait. */
    fun importGpxAsSearch(dogId: String?, trailId: String?) = run {
        val (track, note) = datedImport(_state.value.gpxImport ?: return@run)
        val s = _state.value
        val dog = s.dogs.find { it.id == dogId }
        val trail = trailId?.let { id -> s.trails.find { it.id == id } }?.let { fullTrail(it) }
        val session = TrailSession(
            UUID.randomUUID().toString(), dog?.name ?: s.dogName, TrackSource.GPX, track.startedAt!!, track.endedAt!!, track.segments,
            trailId = trail?.id, trail = trail?.points.orEmpty(), trailEndedAt = trail?.endedAt,
            dogId = dog?.id, updatedAt = System.currentTimeMillis(), spaceId = trail?.spaceId ?: dog?.spaceId,
            trailNotes = trail?.notes.orEmpty(), trailWeather = trail?.weather, log = trail?.log?.forSearch(),
        )
        withContext(Dispatchers.IO) { repository.save(session) }
        syncChanges()
        _state.update {
            it.copy(gpxImport = null, sessions = listOf(session) + it.sessions, message = note ?: "Trace de ${session.dogName} importée.")
        }
        showSession(session)
        fetchSessionWeather(session)
    }

    // ---------- Rapport PDF de la recherche ou de la piste affichée ----------

    /** Crée le PDF (carte, chiffres, météo, notes) et propose de l'envoyer ou de l'enregistrer. */
    fun exportPdf() {
        val s = _state.value
        if (s.exporting) return
        val session = s.openedSession
        val trail = s.openedTrail
        val (report, map) = when {
            session != null -> sessionReport(session, s.cloud.spaceName(session.spaceId)) to
                ReportMap(session.segments, session.trail, session.trailNotes.sortedBy { it.time } + session.notes.sortedBy { it.time })
            trail != null -> trailReport(trail, s.cloud.spaceName(trail.spaceId)) to
                ReportMap(trail = trail.points, notes = trail.notes.sortedBy { it.time })
            else -> return
        }
        _state.update { it.copy(exporting = true) }
        viewModelScope.launch {
            val app = getApplication<Application>()
            val file = runCatching {
                val image = renderReportMap(app, map)
                withContext(Dispatchers.IO) {
                    val dir = reportsDir(app)
                    dir.deleteRecursively()
                    File(dir, report.fileName).also { writeReportPdf(report, image, it, map.notes, map.caption()) }
                }
            }.getOrNull()
            _state.update { it.copy(exporting = false, message = if (file == null) "Le rapport PDF n'a pas pu être créé." else it.message) }
            file?.let { shareReport(app, it) }
        }
    }

    /**
     * Fichier GPX de la recherche ou de la piste affichée (Garmin, Komoot, Google Earth…) : trace du chien d'abord
     * (c'est elle que Mantrailing reprend à l'import), puis la piste suivie ; notes et signalements en points nommés.
     */
    fun exportGpx() {
        val s = _state.value
        if (s.exporting) return
        val session = s.openedSession
        val trail = s.openedTrail
        val (name, tracks, notes) = when {
            session != null -> Triple(
                "Recherche de ${session.dogName}",
                listOf(
                    GpxOutTrack("Trace de ${session.dogName}", session.segments, listOfNotNull(sourceLabel(session.source), session.log?.summary?.takeIf { it.isNotEmpty() }).joinToString(" · ")),
                    GpxOutTrack("Piste du traceur", listOf(session.trail)),
                ),
                session.trailNotes + session.notes,
            )
            trail != null -> Triple("Piste posée", listOf(GpxOutTrack("Piste du traceur", listOf(trail.points))), trail.notes)
            else -> return
        }
        if (tracks.all { t -> t.segments.all { it.isEmpty() } }) {
            _state.update { it.copy(message = "Rien à exporter : la trace n'est pas sur ce téléphone.") }
            return
        }
        val fileName = when {
            session != null -> sessionReport(session, s.cloud.spaceName(session.spaceId)).fileName
            else -> trailReport(trail!!, s.cloud.spaceName(trail.spaceId)).fileName
        }.removeSuffix(".pdf") + ".gpx"
        val waypoints = notes.sortedBy { it.time }.mapNotNull { n ->
            val lat = n.lat ?: return@mapNotNull null
            val lon = n.lon ?: return@mapNotNull null
            GpxWaypoint(lat, lon, n.time, n.detail, n.type.category.label)
        }
        _state.update { it.copy(exporting = true) }
        viewModelScope.launch {
            val app = getApplication<Application>()
            val file = runCatching {
                withContext(Dispatchers.IO) {
                    val dir = reportsDir(app)
                    dir.deleteRecursively()
                    dir.mkdirs()
                    File(dir, fileName).also { f -> f.bufferedWriter().use { writeGpx(it, name, tracks, waypoints) } }
                }
            }.getOrNull()
            _state.update { it.copy(exporting = false, message = if (file == null) "Le fichier GPX n'a pas pu être créé." else it.message) }
            file?.let { shareReport(app, it, "application/gpx+xml") }
        }
    }

    /** Plus rien d'affiché sur la carte. */
    private fun UiState.clearedDisplay() = copy(
        demo = false, openedSession = null, openedTrail = null, segments = emptyList(), stats = null,
        trailLine = emptyList(), notes = emptyList(), trailNotes = emptyList(), loadedOnce = false,
    )

    fun deleteTrail(trail: LaidTrail) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { trailRepository.delete(trail.id) }
            recordDeletion(SyncKind.TRAIL, trail.id, trail.spaceId)
            syncChanges()
            _state.update { s ->
                val updated = s.copy(trails = s.trails.filter { it.id != trail.id })
                if (s.openedTrail?.id == trail.id) updated.clearedDisplay() else updated
            }
        }
    }

    fun deleteSession(session: TrailSession) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { repository.delete(session.id) }
            recordDeletion(SyncKind.SESSION, session.id, session.spaceId)
            syncChanges()
            _state.update {
                it.copy(
                    sessions = it.sessions.filter { old -> old.id != session.id },
                    openedSession = it.openedSession?.takeIf { opened -> opened.id != session.id },
                )
            }
            if (_state.value.openedSession == null && _state.value.segments.isNotEmpty() && !_state.value.demo) closeSession()
        }
    }

    fun logout() {
        viewModelScope.launch {
            store.clearTractive()
            _state.update { it.copy(tractive = null, segments = emptyList(), stats = null, openedSession = null, loadedOnce = false) }
        }
    }

    /** Tour guidé terminé ou passé : plus montré au lancement. */
    fun finishTour() {
        _state.update { it.copy(showTour = false) }
        viewModelScope.launch { store.saveTourDone(true) }
    }

    /** Revoir le tour guidé (paramètres, aide) : sur l'accueil, carte vierge. */
    fun replayTour() = _state.update { it.clearedDisplay().copy(showTour = true) }

    fun dismissMessage() = _state.update { it.copy(message = null) }

    fun showMessage(message: String) = _state.update { it.copy(message = message) }

    /** Lance une action réseau : indicateur d'attente, message d'erreur, déconnexion si le jeton est refusé. */
    private companion object {
        const val TEAM_WATCH_MS = 60_000L
        const val LIVE_PUBLISH_MS = 5_000L
        const val LIVE_FOLLOW_MS = 4_000L
        /** Collier : trace relue chez le fabricant toutes les 30 s pendant la recherche suivie en direct. */
        const val COLLAR_LIVE_S = 30L
        /** Curseurs « tout est déjà lu » : positions (secondes) ou notes, quand seules les autres intéressent. */
        const val NO_POINTS = 1_000_000_000_000L
        const val NO_NOTES = 1_000_000_000_000_000L
    }

    private fun run(block: suspend () -> Unit) {
        viewModelScope.launch {
            _state.update { it.copy(busy = true, message = null) }
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: TractiveAuthException) {
                val wasLoggedIn = _state.value.tractive != null
                store.clearTractive()
                _state.update {
                    it.copy(
                        tractive = null,
                        message = if (wasLoggedIn) "Session Tractive expirée, reconnecte-toi dans les paramètres." else "Email ou mot de passe incorrect.",
                    )
                }
            } catch (e: WeenectAuthException) {
                val wasLoggedIn = _state.value.weenect != null
                store.saveWeenect(null)
                _state.update {
                    it.copy(
                        weenect = null,
                        message = if (wasLoggedIn) "Session Weenect expirée, reconnecte-toi dans les paramètres." else "Email ou mot de passe Weenect incorrect.",
                    )
                }
            } catch (e: Exception) {
                _state.update { it.copy(message = e.message ?: e.javaClass.simpleName) }
            } finally {
                _state.update { it.copy(busy = false) }
            }
        }
    }
}
