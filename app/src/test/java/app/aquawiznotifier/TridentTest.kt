package app.aquawiznotifier

import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import org.json.JSONObject

class TridentTest {
    private val now = Instant.parse("2026-12-21T01:00:00Z")
    private val snapshot = Trident(now,8.74,423.0,1386.0)

    @Test fun alertFieldsAreIndependent() {
        assertEquals("",snapshot.summary { false })
        assertEquals("Trident · Ca 423 ppm",snapshot.summary { it == ChartSeries.TRIDENT_CA })
        assertEquals("Trident · Alk 8.74 dKH · Mg 1386 ppm",snapshot.summary { it != ChartSeries.TRIDENT_CA })
    }

    @Test fun skipInvalidOrOldSnapshots() {
        val input=JSONObject().put("9_0",8.74).put("9_1",0)
        val s=ReefSnapshot(now,input)
        assertNull(Trident.from(s,now.plusSeconds(180)))
        assertNull(Trident.from(s,now.minusSeconds(120)))
        assertEquals("Trident · Alk 8.74 dKH",Trident.from(s,now)?.summary())
        assertNull(Trident.from(ReefSnapshot(now,JSONObject()),now))
    }

    @Test fun survivesHistoryRefreshWithoutChangingIdentity() {
        val a=Measurement(8.12,now,trident=Trident.parse(JSONObject(snapshot.json().toString())))
        val b=Measurement(8.12,now,rawId="graph:1")
        for (list in listOf(listOf(a,b),listOf(b,a))) {
            val merged=HistoryMerge.merge(list.map { "device" to it }).single().second
            assertEquals(snapshot,merged.trident)
            assertEquals(8.12,merged.kh,0.0001)
            assertEquals("graph:1",merged.rawId)
        }
    }

    @Test fun mineralValuesNeverDistortAlkalinity() {
        val m=Measurement(8.12,now,trident=snapshot)
        val bounds=ChartBounds.calculate(listOf(m),null,null,ChartSeries.values().toSet())
        assertTrue(bounds.second >= 8.74 && bounds.second < 10)
        assertTrue(ChartSeries.values().filter { it.trident }.none { it.defaultVisible })
    }
}