package app.mantrailing.track

import app.mantrailing.tractive.Position
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GpsFilterTest {
    private val t0 = 1_800_000_000L

    // ≈ 1,1 m par 0,00001° de latitude : un pas de 0,000013° ≈ 1,4 m/s, la marche du traceur.
    private fun fix(second: Long, north: Double, accuracy: Double?, east: Double = 0.0) =
        Position(t0 + second, 48.0 + north, 2.0 + east, uncertainty = accuracy)

    /** Positions retenues au fil des décisions, comme le fait l'enregistrement. */
    private fun run(filter: GpsFilter, fixes: List<Position>): List<Position> {
        var kept = emptyList<Position>()
        for (f in fixes) {
            when (val d = filter.offer(f)) {
                GpsDecision.Rejected -> Unit
                is GpsDecision.Accepted -> kept = kept + d.points
                is GpsDecision.Restarted -> kept = d.points
            }
        }
        return kept
    }

    @Test
    fun `le depart attend une bonne precision`() {
        val filter = GpsFilter()
        val kept = run(filter, listOf(fix(0, 0.0, 28.0), fix(1, 0.0, 19.0), fix(2, 0.0, 8.0), fix(3, 0.000013, 6.0)))
        assertEquals(listOf(t0 + 2, t0 + 3), kept.map { it.time })
        assertEquals(6.0, filter.lastAccuracyMeters!!, 0.0)
    }

    @Test
    fun `sans bonne precision, le depart se fait quand meme apres un moment`() {
        val fixes = (0L..50L).map { fix(it, it * 0.000013, 20.0) }
        val kept = run(GpsFilter(startPatienceSeconds = 45), fixes)
        assertEquals(t0 + 45, kept.first().time)
    }

    @Test
    fun `positions trop imprecises ecartees, ou sans precision`() {
        val kept = run(GpsFilter(), listOf(fix(0, 0.0, 5.0), fix(1, 0.000013, 45.0), fix(2, 0.000026, null), fix(3, 0.00004, 5.0)))
        assertEquals(listOf(t0, t0 + 3), kept.map { it.time })
    }

    @Test
    fun `faux point de depart efface quand le GPS se cale ailleurs`() {
        // Premier point annoncé précis à 10 m mais décalé de ≈ 80 m à l'est ; le GPS se cale ensuite.
        val bad = fix(0, 0.0, 10.0, east = 0.0011)
        val good = (1L..6L).map { fix(it, it * 0.000013, 5.0) }
        val kept = run(GpsFilter(), listOf(bad) + good)
        assertEquals((1L..6L).map { t0 + it }, kept.map { it.time })
        assertTrue(kept.all { it.lon == 2.0 })
    }

    @Test
    fun `un point aberrant isole est ecarte, la trace continue`() {
        val walk = (0L..9L).map { fix(it, it * 0.000013, 5.0) }
        val glitch = fix(10, 10 * 0.000013, 8.0, east = 0.002)
        val after = (11L..14L).map { fix(it, it * 0.000013, 5.0) }
        val kept = run(GpsFilter(), walk + glitch + after)
        assertEquals(14, kept.size)
        assertTrue(kept.none { it.time == t0 + 10 })
    }

    @Test
    fun `apres le debut, un saut confirme est garde sans effacer la piste`() {
        // 2 min de marche, puis la position reprend 150 m plus loin (sortie d'un bâtiment) et s'y confirme.
        val walk = (0L..120L).map { fix(it, it * 0.000013, 5.0) }
        val jump = (121L..124L).map { fix(it, 0.003 + it * 0.000013, 5.0) }
        val kept = run(GpsFilter(), walk + jump)
        assertEquals(t0, kept.first().time)
        assertEquals(121 + 4, kept.size)
    }

    @Test
    fun `appli relancee pendant l'enregistrement - reprise sans attendre`() {
        val before = listOf(fix(0, 0.0, 5.0), fix(1, 0.000013, 5.0))
        val filter = GpsFilter(before)
        assertEquals(GpsDecision.Accepted(listOf(fix(5, 0.00006, 15.0))), filter.offer(fix(5, 0.00006, 15.0)))
    }
}
