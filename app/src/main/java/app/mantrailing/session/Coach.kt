package app.mantrailing.session

import kotlinx.serialization.Serializable
import java.io.File

/**
 * Notes prises par un coach sur la recherche d'une autre équipe (maître-chien et chien), depuis son propre téléphone.
 * Synchronisées dans l'équipe, elles rejoignent la recherche du chien à l'affichage, placées sur sa trace à leur heure.
 */
@Serializable
data class CoachSession(
    val id: String,
    /** Équipe de la recherche coachée. */
    val spaceId: String?,
    val startedAt: Long,
    val endedAt: Long,
    val dogName: String,
    val dogId: String? = null,
    /** Recherche suivie en direct (null : coaching sans réseau, rattaché ensuite par l'heure et le chien). */
    val searchId: String? = null,
    /** Nom du coach (compte de sauvegarde). */
    val coachName: String? = null,
    val notes: List<SearchNote> = emptyList(),
    /** Dernière modification, en millisecondes (sauvegarde en ligne). */
    val updatedAt: Long? = null,
) {
    val version: Long get() = updatedAt ?: (endedAt * 1000)
}

class CoachRepository(dir: File) : JsonDirRepository<CoachSession>(dir, CoachSession.serializer(), { it.id }, { it.startedAt })

/** Coaching en cours sur ce téléphone (conservé pour survivre à l'arrêt de l'appli). */
@Serializable
data class CoachRun(
    val id: String,
    val spaceId: String?,
    val startedAt: Long,
    val dogName: String,
    val dogId: String? = null,
    /** Recherche suivie en direct, et celui qui la mène. */
    val searchId: String? = null,
    val handlerName: String? = null,
    /** Piste suivie par le chien (affichée au coach si elle est sur ce téléphone). */
    val trailId: String? = null,
)

/** Une minute de marge : les horloges des téléphones ne sont jamais tout à fait d'accord. */
private const val COACH_CLOCK_MARGIN_SECONDS = 60L

/**
 * Notes des coachs pour [session] : celles prises en suivant cette recherche en direct, ou, sans direct, celles prises
 * dans la même équipe pendant la recherche (pour le même chien quand il est connu). Placées sur la trace du chien.
 */
fun coachNotesFor(session: TrailSession, coaching: List<CoachSession>): List<SearchNote> {
    val from = session.startedAt - COACH_CLOCK_MARGIN_SECONDS
    val to = session.endedAt + COACH_CLOCK_MARGIN_SECONDS
    val notes = coaching.filter { c ->
        c.spaceId == session.spaceId && when {
            c.searchId != null -> c.searchId == session.id
            c.endedAt < from || c.startedAt > to -> false
            c.dogId != null && session.dogId != null -> c.dogId == session.dogId
            else -> c.dogName.equals(session.dogName, ignoreCase = true)
        }
    }.flatMap { c -> c.notes.map { it.copy(author = it.author ?: c.coachName ?: "Coach") } }
        .filter { it.time in from..to }
    return locateNotes(notes, session.segments.flatten())
}

/** La recherche avec les notes de ses coachs (celles déjà gardées dans la recherche ne sont pas doublées). */
fun TrailSession.withCoachNotes(coaching: List<CoachSession>): TrailSession {
    val known = notes.map { it.id }.toSet()
    val extra = coachNotesFor(this, coaching).filter { it.id !in known }
    return if (extra.isEmpty()) this else copy(notes = (notes + extra).sortedBy { it.time })
}
