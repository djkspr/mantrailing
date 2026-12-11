package app.mantrailing.feedback

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import app.mantrailing.BuildConfig
import app.mantrailing.sync.CloudApi
import app.mantrailing.sync.CloudConfig
import app.mantrailing.sync.CloudException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Base64
import kotlin.math.max
import kotlin.math.roundToInt

/** Signalement : un problème (bug) ou une idée d'amélioration. */
enum class FeedbackCategory(val wire: String, val label: String, val detail: String) {
    BUG("bug", "Un problème", "Quelque chose ne marche pas comme prévu"),
    SUGGESTION("suggestion", "Une idée", "Une amélioration, ce qui vous manque"),
}

/** Ce que la personne a rempli ; [screenshot] : image choisie dans la galerie (facultative). */
data class FeedbackDraft(
    val category: FeedbackCategory,
    val title: String,
    val description: String,
    val screenshot: Uri? = null,
)

sealed interface FeedbackOutcome {
    /** Ticket créé : [number] et [url] du ticket GitHub (public), pour le suivre. */
    data class Sent(val number: Int, val url: String) : FeedbackOutcome

    data class Failed(val message: String) : FeedbackOutcome
}

/** Joint à chaque signalement pour comprendre le problème ; rien qui identifie la personne. */
@Serializable
data class AppInfo(val version: String, val android: String, val device: String) {
    val text: String get() = "version $version, Android $android, $device"

    companion object {
        fun current() = AppInfo(
            version = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
            android = "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
            device = listOf(Build.MANUFACTURER, Build.MODEL).filter { it.isNotBlank() }.distinct()
                .joinToString(" ") { it.replaceFirstChar(Char::uppercase) }.take(80),
        )
    }
}

@Serializable
private data class FeedbackBody(
    val category: String,
    val title: String,
    val description: String,
    val app: AppInfo,
    val screenshot: String? = null,
)

@Serializable
private data class FeedbackReply(val number: Int, val url: String)

private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

/** POST /feedback de l'API Mantrailing : le serveur en fait un ticket GitHub. Aucun compte nécessaire. */
class FeedbackApi(private val api: CloudApi) {
    suspend fun send(category: FeedbackCategory, title: String, description: String, app: AppInfo, screenshotBase64: String?): FeedbackOutcome.Sent {
        val reply = json.decodeFromString(FeedbackReply.serializer(), api.call("POST", "feedback", encode(category, title, description, app, screenshotBase64)))
        return FeedbackOutcome.Sent(reply.number, reply.url)
    }

    companion object {
        internal fun encode(category: FeedbackCategory, title: String, description: String, app: AppInfo, screenshotBase64: String?) =
            json.encodeToString(FeedbackBody.serializer(), FeedbackBody(category.wire, title.trim(), description.trim(), app, screenshotBase64))
    }
}

object Feedback {
    const val MIN_TITLE = 3

    fun canSend(title: String, description: String) = title.trim().length >= MIN_TITLE && description.isNotBlank()

    /** Envoie le signalement ; l'erreur rendue est un message à afficher tel quel. */
    suspend fun send(context: Context, draft: FeedbackDraft): FeedbackOutcome {
        if (CloudConfig.apiUrl.isEmpty()) return FeedbackOutcome.Failed("Signalement indisponible dans cette version.")
        return try {
            val screenshot = draft.screenshot?.let { uri ->
                withContext(Dispatchers.Default) { Screenshot.toJpegBase64(context, uri) }
                    ?: return FeedbackOutcome.Failed("Cette image ne peut pas être lue : choisissez-en une autre, ou retirez-la.")
            }
            FeedbackApi(CloudApi(CloudConfig.apiUrl)).send(draft.category, draft.title, draft.description, AppInfo.current(), screenshot)
        } catch (e: CloudException) {
            FeedbackOutcome.Failed(e.message ?: "Erreur du serveur.")
        } catch (_: IOException) {
            FeedbackOutcome.Failed("Pas de connexion : réessayez quand le téléphone a du réseau. Votre texte est gardé.")
        }
    }
}

/** Capture d'écran réduite avant l'envoi : JPEG, 1600 px au plus de côté, 1,5 Mo au plus (le serveur en accepte 2). */
object Screenshot {
    fun toJpegBase64(context: Context, uri: Uri, maxSide: Int = 1600, maxBytes: Int = 1_500_000): String? {
        val resolver = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) } ?: return null
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxSide) sample *= 2
        val decoded = resolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: return null
        val bytes = compress(decoded, maxSide, maxBytes)
        return Base64.getEncoder().encodeToString(bytes)
    }

    internal fun compress(bitmap: Bitmap, maxSide: Int, maxBytes: Int): ByteArray {
        val longest = max(bitmap.width, bitmap.height)
        val scaled = if (longest > maxSide) {
            val ratio = maxSide.toDouble() / longest
            Bitmap.createScaledBitmap(bitmap, (bitmap.width * ratio).roundToInt().coerceAtLeast(1), (bitmap.height * ratio).roundToInt().coerceAtLeast(1), true)
        } else {
            bitmap
        }
        var quality = 85
        while (true) {
            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)
            if (out.size() <= maxBytes || quality <= 30) return out.toByteArray()
            quality -= 15
        }
    }
}
