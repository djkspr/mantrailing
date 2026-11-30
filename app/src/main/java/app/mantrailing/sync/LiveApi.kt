package app.mantrailing.sync

import app.mantrailing.session.SearchNote
import app.mantrailing.tractive.Position
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

/** Recherche en cours dans une équipe, telle que les autres membres la voient pour la suivre (mode coach). */
@Serializable
data class LiveSearch(
    val id: String,
    val dogName: String,
    val handlerName: String,
    val startedAt: Long,
    val trailId: String? = null,
    val ended: Boolean = false,
    /** Lancée par ce compte (sur ce téléphone ou un autre). */
    val mine: Boolean = false,
)

@Serializable
data class LivePoint(val t: Long, val lat: Double, val lon: Double)

/** Note d'un coach reçue en direct ; [seq] : ordre d'arrivée sur le serveur, curseur de la réception suivante. */
data class LiveNote(val seq: Long, val note: SearchNote)

/** Ce qui est arrivé depuis la dernière lecture. */
data class LiveUpdate(val search: LiveSearch, val points: List<Position>, val notes: List<LiveNote>)

@Serializable
private data class LiveMeta(val dogName: String, val startedAt: Long, val trailId: String? = null, val ended: Boolean = false)

@Serializable
private data class LivePoints(val points: List<LivePoint>)

@Serializable
private data class LiveList(val searches: List<LiveSearch>)

@Serializable
private data class WireNote(val seq: Long, val id: String, val author: String, val json: String)

@Serializable
private data class WireUpdate(val search: LiveSearch, val points: List<LivePoint> = emptyList(), val notes: List<WireNote> = emptyList())

@Serializable
private data class NoteBody(val id: String, val json: String)

/** Recherche en direct sur l'API : publiée par le maître-chien, suivie et annotée par le coach. [team] : id de l'équipe. */
class LiveApi(private val api: CloudApi) {
    suspend fun publish(team: String, searchId: String, dogName: String, startedAt: Long, trailId: String?, ended: Boolean = false) {
        api.call("PUT", "spaces/$team/live/$searchId", json.encodeToString(LiveMeta.serializer(), LiveMeta(dogName, startedAt, trailId, ended)))
    }

    suspend fun sendPoints(team: String, searchId: String, points: List<Position>) {
        for (chunk in points.chunked(MAX_POINTS_PER_CALL)) {
            val body = LivePoints(chunk.map { LivePoint(it.time, it.lat, it.lon) })
            api.call("POST", "spaces/$team/live/$searchId/points", json.encodeToString(LivePoints.serializer(), body))
        }
    }

    suspend fun searches(team: String): List<LiveSearch> =
        json.decodeFromString(LiveList.serializer(), api.call("GET", "spaces/$team/live")).searches

    /** Positions après [after] (secondes) et notes après [notesAfter]. */
    suspend fun read(team: String, searchId: String, after: Long, notesAfter: Long): LiveUpdate =
        decodeUpdate(api.call("GET", "spaces/$team/live/$searchId?after=$after&notesAfter=$notesAfter"))

    suspend fun sendNote(team: String, searchId: String, note: SearchNote) {
        val body = NoteBody(note.id, json.encodeToString(SearchNote.serializer(), note))
        api.call("POST", "spaces/$team/live/$searchId/notes", json.encodeToString(NoteBody.serializer(), body))
    }

    companion object {
        private const val MAX_POINTS_PER_CALL = 500

        /** Notes illisibles (version plus récente de l'appli) ignorées ; l'auteur est celui du compte qui l'a envoyée. */
        internal fun decodeUpdate(text: String): LiveUpdate {
            val wire = json.decodeFromString(WireUpdate.serializer(), text)
            return LiveUpdate(
                wire.search,
                wire.points.map { Position(it.t, it.lat, it.lon, sensor = LIVE_SENSOR) },
                wire.notes.mapNotNull { n ->
                    runCatching { json.decodeFromString(SearchNote.serializer(), n.json) }.getOrNull()
                        ?.let { LiveNote(n.seq, it.copy(id = n.id, author = n.author)) }
                },
            )
        }

        const val LIVE_SENSOR = "LIVE"
    }
}
