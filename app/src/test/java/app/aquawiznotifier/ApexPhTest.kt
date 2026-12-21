package app.aquawiznotifier

import java.time.Instant
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ApexPhTest {
    private val at = Instant.parse("2026-12-21T05:00:00Z")

    @Test fun displayAndReactorAreSeparate() {
        val snapshot = ReefSnapshot(at,JSONObject().put("base_pH",8.18).put("base_pH2",6.62))
        val m = Measurement(8.4,at,ph=8.12,apexPh=snapshot.displayPh())
        assertEquals(8.18, ChartSeries.APEX_PH.value(m))
        assertEquals(8.12, ChartSeries.PH.value(m))
        assertFalse(ChartSeries.APEX_PH.defaultVisible)
        assertNull(ReefSnapshot(at,JSONObject().put("base_pH2",6.62)).displayPh())
        assertEquals(8.18, HistoryMerge.merge(listOf("A" to m, "A" to m.copy(rawId="graph:1",apexPh=null))).single().second.apexPh)
    }

    @Test fun chartUsesOnlyPriorReadingsWithinFiveMinutes() {
        val cloud=ReefCloud(ReefProject("abcdefghijklmnopqrst","sb_publishable_test")) { _,path,_,_ ->
            if (path.contains("aw_chemistry"))
                """[{"readings":{"at":"2026-12-21T04:30:00Z","ph":8.11}}]"""
            else """[{"observed_at":"2026-12-21T05:00:00Z","ph":8.18}]"""
        }
        val history=cloud.displayPhHistory("test",at)
        assertEquals(8.11,history.at(at.minusSeconds(1700)))
        assertNull(history.at(at.minusSeconds(1)))
        assertEquals(8.18,history.at(at.plusSeconds(300)))
        assertNull(history.at(at.plusSeconds(301)))
    }
}