package app.aquawiznotifier
import org.junit.Test
import org.junit.Assert.*
import org.json.JSONObject
import java.time.*

class ReefInsightsTest {
    private val day=LocalDate.parse("2026-12-25")
    @Test fun sparseData(){
        val result=reefSignals(JSONObject(),JSONObject(),emptyList(),day).toMap()
        assertTrue(result.getValue("Alkalinity demand").contains("Learning"))
        assertTrue(result.getValue("Reading quality").contains("Verify"))
    }
    @Test fun demandAndPhosphate(){
        val log=JSONObject()
        val readings=(1L..7L).map{
            val date=day.minusDays(it)
            log.put(date.toString(),JSONObject().put("Supply",if(it==1L)1 else 2).put("PO4",if(it==1L).03 else .14).put("NO3",8))
            Measurement(8.4,date.atTime(19,0).toInstant(ZoneOffset.UTC))
        }
        val cards=reefSignals(JSONObject(),log,readings,day).toMap()
        assertTrue(cards.getValue("Alkalinity demand").contains("-50.00%"))
        assertTrue(cards.getValue("Nutrients · ppm").contains("limitation"))
        assertTrue(cards.values.any{it.contains("Inspect corals")})
    }
    @Test fun spike(){
        val report=JSONObject("""{"changes":[{"prev":8.33,"alk_dkh":5.44,"at_time":"2026-12-22T21:39:00Z"}]}""")
        assertTrue(reefSignals(report,JSONObject(),emptyList(),day).first().second.contains("5.44"))
    }
}