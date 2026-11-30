package app.mantrailing.session

/** Une piste ne peut avoir été suivie que si elle était posée avant le départ du chien (5 min de tolérance d'horloge). */
private const val CLOCK_TOLERANCE_SECONDS = 300L

/** Au-delà, une piste n'est plus proposée pour une recherche (âge de piste maximal raisonnable). */
private const val MAX_TRAIL_AGE_SECONDS = 48 * 3600L

/**
 * Pistes que [session] a pu suivre, à associer après coup : même espace (la même équipe, ou perso),
 * terminées avant le départ du chien, depuis moins de 48 h. La plus récente d'abord.
 */
fun trailCandidates(session: TrailSession, trails: List<LaidTrail>): List<LaidTrail> =
    trails.filter {
        !it.archived && it.spaceId == session.spaceId &&
            it.endedAt <= session.startedAt + CLOCK_TOLERANCE_SECONDS &&
            session.startedAt - it.endedAt <= MAX_TRAIL_AGE_SECONDS
    }.sortedByDescending { it.endedAt }

/**
 * La recherche avec la piste du traceur ([trail] null : sans piste). Comparaison, signalements du traceur, météo de la pose
 * et carnet de la piste suivent ; ce que le maître-chien a déjà noté dans son carnet est gardé.
 */
fun TrailSession.withTrail(trail: LaidTrail?, nowMillis: Long = System.currentTimeMillis()): TrailSession {
    val fromTrail = trail?.log?.forSearch()
    val mergedLog = when {
        log == null -> fromTrail
        fromTrail == null -> log
        else -> log.copy(
            runner = log.runner ?: fromTrail.runner,
            scentArticle = log.scentArticle ?: fromTrail.scentArticle,
            place = log.place ?: fromTrail.place,
            terrain = log.terrain.ifEmpty { fromTrail.terrain },
            difficulties = log.difficulties.ifEmpty { fromTrail.difficulties },
        )
    }
    return copy(
        trailId = trail?.id,
        trail = trail?.points.orEmpty(),
        trailEndedAt = trail?.endedAt,
        trailNotes = trail?.notes.orEmpty(),
        trailWeather = trail?.weather,
        log = mergedLog,
        updatedAt = nowMillis,
    )
}
