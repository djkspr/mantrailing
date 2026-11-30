package app.mantrailing.sync

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import app.mantrailing.MainActivity
import app.mantrailing.R
import app.mantrailing.data.AppStorage
import app.mantrailing.data.SessionStore
import app.mantrailing.session.LaidTrail
import app.mantrailing.track.pathLengthMeters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.TimeUnit

/** Notifications d'équipe : nouvelle piste à travailler, piste envoyée, piste à envoyer. */
object TeamNotifier {
    const val EXTRA_OPEN_TRAIL = "open_trail"
    private const val CHANNEL_ID = "team"
    private val hour = DateTimeFormatter.ofPattern("HH:mm", Locale.FRENCH)

    /** Annonce les nouveautés des équipes trouvées par une synchronisation. */
    suspend fun publish(context: Context, reports: List<SpaceReport>) {
        // Une annonce manquée ne doit pas faire échouer la synchronisation.
        runCatching {
            val teams = SessionStore(context).cloudTeams.first()
            teamNews(reports, teams, Instant.now().epochSecond).forEach { show(context, it) }
        }
    }

    fun show(context: Context, news: TeamNews) {
        val trail = news.trail
        val at = hour.format(Instant.ofEpochSecond(trail.startedAt).atZone(ZoneId.systemDefault()))
        val length = trail.lengthMeters ?: pathLengthMeters(trail.points)
        when (news) {
            is TeamNews.NewTrail -> {
                cancel(context, reminderId(trail.id))
                notify(
                    context, newTrailId(trail.id), "Nouvelle piste à travailler",
                    newTrailText(news.team.name, trail.laidBy, at, length),
                    openTrail = trail.id,
                )
            }
            is TeamNews.TrailShared -> {
                cancel(context, reminderId(trail.id))
                notify(
                    context, sharedId(trail.id), "Piste envoyée à l'équipe",
                    "« ${news.team.name} » est prévenue : la piste de $at est prête à être travaillée.",
                    openTrail = trail.id,
                )
            }
        }
    }

    /** Piste d'équipe pas encore envoyée (Wi-Fi seulement), alors qu'un réseau mobile est là. */
    fun showShareReminder(context: Context, trail: LaidTrail, teamName: String) {
        val at = hour.format(Instant.ofEpochSecond(trail.startedAt).atZone(ZoneId.systemDefault()))
        val send = PendingIntent.getBroadcast(
            context, reminderId(trail.id),
            Intent(context, SendTrailReceiver::class.java).putExtra(EXTRA_TRAIL_ID, trail.id),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        notify(
            context, reminderId(trail.id), "Piste pas encore envoyée à l'équipe",
            "Synchronisation en Wi-Fi seulement : envoyez la piste de $at pour que « $teamName » puisse la travailler.",
            openTrail = trail.id,
            action = NotificationCompat.Action(0, "Envoyer maintenant", send),
        )
    }

    fun cancel(context: Context, id: Int) = NotificationManagerCompat.from(context).cancel(id)

    internal fun reminderId(trailId: String) = ("reminder-$trailId").hashCode()
    private fun newTrailId(trailId: String) = ("new-$trailId").hashCode()
    private fun sharedId(trailId: String) = ("shared-$trailId").hashCode()

    private fun notify(context: Context, id: Int, title: String, text: String, openTrail: String, action: NotificationCompat.Action? = null) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU
        ) {
            return
        }
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Équipe", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Nouvelle piste posée dans une équipe, piste envoyée ou à envoyer"
            },
        )
        val open = PendingIntent.getActivity(
            context, id,
            Intent(context, MainActivity::class.java).putExtra(EXTRA_OPEN_TRAIL, openTrail).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setAutoCancel(true)
            .apply { action?.let(::addAction) }
            .build()
        runCatching { NotificationManagerCompat.from(context).notify(id, notification) }
    }
}

/** « Posée par Julie à 10:05 pour « Club du dimanche » · 820 m. » */
fun newTrailText(teamName: String, laidBy: String?, at: String, lengthMeters: Double): String {
    val who = laidBy?.let { "par $it " }.orEmpty()
    val length = if (lengthMeters >= 1000) "%.1f km".format(Locale.FRENCH, lengthMeters / 1000) else "%.0f m".format(Locale.FRENCH, lengthMeters)
    return "Posée ${who}à $at pour « $teamName » · $length. Elle est prête à être travaillée."
}

private const val EXTRA_TRAIL_ID = "trail_id"

/** « Envoyer maintenant » depuis la notification : synchronisation sur n'importe quel réseau. */
class SendTrailReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        SyncScheduler.syncNow(context)
        intent.getStringExtra(EXTRA_TRAIL_ID)?.let { TeamNotifier.cancel(context, TeamNotifier.reminderId(it)) }
    }
}

/**
 * Piste d'équipe posée alors que la synchronisation attend le Wi-Fi : dès qu'un réseau est là, on prévient le traceur
 * qu'elle n'est pas encore partie (ou on l'envoie tout de suite si c'est du Wi-Fi).
 */
class TrailShareReminderWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val context = applicationContext
        val trailId = inputData.getString(EXTRA_TRAIL_ID) ?: return Result.success()
        val trail = AppStorage.trails(context).load(trailId) ?: return Result.success()
        val spaceId = trail.spaceId ?: return Result.success()
        if (CloudConfig.api(context) == null) return Result.success()
        val pushed = AppStorage.syncJournal(context, spaceId).read().pushed.containsKey(keyOf(SyncKind.TRAIL, trailId))
        if (pushed) return Result.success()
        if (unmetered(context)) {
            SyncScheduler.syncNow(context)
        } else {
            val team = SessionStore(context).cloudTeams.first().find { it.id == spaceId } ?: return Result.success()
            TeamNotifier.showShareReminder(context, trail, team.name)
        }
        return Result.success()
    }

    private fun unmetered(context: Context): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }

    companion object {
        fun schedule(context: Context, trailId: String) {
            val request = OneTimeWorkRequestBuilder<TrailShareReminderWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setInputData(workDataOf(EXTRA_TRAIL_ID to trailId))
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork("share-$trailId", ExistingWorkPolicy.REPLACE, request)
        }
    }
}

/**
 * Coup d'œil régulier aux équipes, sur n'importe quel réseau et sans rien envoyer : une piste posée par un autre
 * membre est annoncée même quand la synchronisation complète attend le Wi-Fi.
 */
class TeamCheckWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = try {
        CloudSync.checkTeams(applicationContext)
        Result.success()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.success() // nouvel essai au prochain passage
    }

    companion object {
        private const val NAME = "team-check"

        fun enable(context: Context) {
            val request = PeriodicWorkRequestBuilder<TeamCheckWorker>(15, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.KEEP, request)
        }

        fun disable(context: Context) = WorkManager.getInstance(context).cancelUniqueWork(NAME)
    }
}
