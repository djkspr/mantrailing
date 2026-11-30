package app.mantrailing.track

import app.mantrailing.session.MAX_PHONE_ACCURACY_M
import app.mantrailing.tractive.Position

/** Ce que l'enregistrement fait d'une position reçue du GPS du téléphone. */
sealed interface GpsDecision {
    /** Position écartée (trop imprécise, ou saut impossible). */
    data object Rejected : GpsDecision

    /** À ajouter à la suite de la trace. */
    data class Accepted(val points: List<Position>) : GpsDecision

    /** Départ faux (GPS qui démarrait) : la trace recommence à ces positions. */
    data class Restarted(val points: List<Position>) : GpsDecision
}

/**
 * Tri des positions du GPS du téléphone pendant l'enregistrement.
 *
 * Au démarrage, le GPS donne souvent quelques positions décalées de plusieurs dizaines de mètres avant de se caler :
 * la piste partait alors d'un faux point de départ. Ici :
 * - le premier point n'est retenu qu'avec une bonne précision ([startAccuracyMeters]) ; si elle ne vient pas,
 *   la meilleure précision raisonnable est acceptée au bout de [startPatienceSeconds] ;
 * - un saut impossible à pied (plus de [maxSpeed] m/s, marge de précision comprise) est écarté ; si les positions
 *   suivantes confirment le nouvel endroit, c'est le point précédent qui était faux : en début d'enregistrement,
 *   la trace repart de là (faux départ effacé), plus tard elle reprend simplement là (sortie de tunnel, de bâtiment).
 *
 * [initial] : positions déjà enregistrées (appli relancée pendant l'enregistrement).
 */
class GpsFilter(
    initial: List<Position> = emptyList(),
    private val maxAccuracyMeters: Double = MAX_PHONE_ACCURACY_M.toDouble(),
    private val startAccuracyMeters: Double = 12.0,
    private val startPatienceSeconds: Long = 45,
    private val maxSpeed: Double = 7.0,
    private val warmUpSeconds: Long = 90,
    private val confirmations: Int = 3,
) {
    private var first: Position? = initial.firstOrNull()
    private var last: Position? = initial.lastOrNull()
    private var firstFixAt: Long? = null
    private val pending = mutableListOf<Position>()

    /** Précision de la dernière position reçue, retenue ou non (pour dire au traceur d'attendre le GPS). */
    var lastAccuracyMeters: Double? = null
        private set

    /** Vrai tant qu'aucune position n'est retenue. */
    val waitingForStart: Boolean get() = last == null

    fun offer(position: Position): GpsDecision {
        val accuracy = position.uncertainty
        lastAccuracyMeters = accuracy
        if (accuracy == null || accuracy > maxAccuracyMeters) return GpsDecision.Rejected
        val previous = last ?: return offerStart(position, accuracy)

        if (plausible(previous, position)) {
            pending.clear()
            last = position
            return GpsDecision.Accepted(listOf(position))
        }
        // Saut : mis de côté ; confirmé par les positions suivantes, c'est le point d'avant qui était faux.
        if (pending.isNotEmpty() && !plausible(pending.last(), position)) pending.clear()
        pending += position
        if (pending.size < confirmations) return GpsDecision.Rejected
        val settled = pending.toList()
        pending.clear()
        last = settled.last()
        val start = first ?: settled.first()
        return if (settled.first().time - start.time <= warmUpSeconds) {
            first = settled.first()
            GpsDecision.Restarted(settled)
        } else {
            GpsDecision.Accepted(settled)
        }
    }

    private fun offerStart(position: Position, accuracy: Double): GpsDecision {
        val since = firstFixAt ?: position.time.also { firstFixAt = it }
        val patient = position.time - since >= startPatienceSeconds
        if (accuracy > startAccuracyMeters && !patient) return GpsDecision.Rejected
        first = position
        last = position
        return GpsDecision.Accepted(listOf(position))
    }

    private fun plausible(from: Position, to: Position): Boolean {
        val seconds = (to.time - from.time).coerceAtLeast(1)
        val margin = (from.uncertainty ?: maxAccuracyMeters) + (to.uncertainty ?: maxAccuracyMeters)
        return distanceMeters(from, to) <= maxSpeed * seconds + margin
    }
}
