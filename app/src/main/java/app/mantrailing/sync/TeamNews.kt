package app.mantrailing.sync

import app.mantrailing.session.LaidTrail

/** Résultat de la synchronisation d'un espace ([spaceId] null : perso). */
data class SpaceReport(val spaceId: String?, val report: SyncReport)

/** Ce qui mérite d'être annoncé après une synchronisation, pour une équipe. */
sealed interface TeamNews {
    val team: Team
    val trail: LaidTrail

    /** Piste posée par un autre membre, arrivée sur ce téléphone : elle est prête à être travaillée. */
    data class NewTrail(override val team: Team, override val trail: LaidTrail) : TeamNews

    /** Piste posée ici, envoyée à l'équipe pour la première fois : les autres membres la reçoivent. */
    data class TrailShared(override val team: Team, override val trail: LaidTrail) : TeamNews
}

/** Une piste plus vieille que ça n'est plus annoncée (équipe rejointe, téléphone longtemps hors réseau…). */
const val TEAM_NEWS_MAX_AGE_SECONDS = 6 * 3600L

/**
 * Pistes à annoncer : celles des équipes, récentes, arrivées d'un autre membre ou envoyées d'ici pour la première fois.
 * Le premier téléchargement d'une équipe (tout y est nouveau) n'annonce rien.
 */
fun teamNews(
    reports: List<SpaceReport>,
    teams: List<Team>,
    nowSeconds: Long,
    decode: (SyncItem) -> LaidTrail = AppSyncStore::decodeTrail,
): List<TeamNews> = reports.flatMap { (spaceId, report) ->
    val team = teams.find { it.id == spaceId } ?: return@flatMap emptyList()
    fun recent(items: List<SyncItem>) = items.filter { it.kind == SyncKind.TRAIL && !it.deleted && it.json != null }
        .mapNotNull { runCatching { decode(it) }.getOrNull() }
        .filter { !it.archived && nowSeconds - it.endedAt <= TEAM_NEWS_MAX_AGE_SECONDS }
    val arrived = if (report.initial) emptyList() else recent(report.newItems).map { TeamNews.NewTrail(team, it) }
    arrived + recent(report.firstSent).map { TeamNews.TrailShared(team, it) }
}
