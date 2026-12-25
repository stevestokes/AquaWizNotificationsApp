package app.aquawiznotifier
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
class SentiaTest {
    private val sample = JSONObject("""{"result":true,"data":[{"name":"Test tank","Devices":[{"id":123,"alert_reservoir_low":true,"DeviceDosing":{"status":1,"Supplement":{"name":"Example"},"reservoir_ml":100,"supplied_ml":80,"active_schedule_idx":2,"Schedules":[{"daily_dose":1},{"daily_dose":10,"day_interval":1,"day_of_week":"[false,false,false,false,false,false,false]"}]}},{"id":456,"DeviceDosing":{"Supplement":null}}]}]}""")
    @Test fun inventory() {
        val d=SentiaData.inventory(sample).single()
        assertEquals(20.0,d.remainingMl!!,0.001)
        assertEquals(10.0,d.dailyMl!!,0.001)
        assertEquals(2.0,d.daysLeft!!,0.001)
        assertTrue(d.warning!!.contains("low"))
    }
    @Test fun actualRecordsNotMissingDays() {
        val today=LocalDate.parse("2026-12-25")
        val rows=listOf(SentiaDose(today,0.0))+(2L..7L).map {SentiaDose(today.minusDays(it),10.0)}
        assertNull(SentiaData.variation(rows,today))
        assertNotNull(SentiaData.variation(rows+SentiaDose(today.minusDays(1),3.0),today))
    }
    @Test fun routesAndAuth() {
        val routes=mutableListOf<String>()
        val cloud=SentiaCloud(SentiaTransport { route,token,body ->
            routes.add(route)
            when(route) {
                "mobile/login" -> {
                    assertNull(token); assertTrue(body!!.getString("identifier").matches(Regex("[0-9a-f]{16}")))
                    JSONObject("""{"result":true,"data":{"token":"fake","device_token":"test"}}""")
                }
                "aquariums?full" -> { assertEquals("fake",token); assertNull(body); sample }
                "devices/123/doses_history" -> JSONObject("""{"data":[{"day":"2026-12-24","total_doses_ml":10.5}]}""")
                else -> error("Unexpected route")
            }
        })
        val s=cloud.login("test@example.org","fake")
        assertEquals("fake",SentiaSession.read(s.json())!!.token)
        assertEquals(1,cloud.inventory(s).size)
        assertEquals(10.5,cloud.history(s,"123").single().ml,0.001)
        assertEquals(3,routes.size)
        assertThrows(IllegalArgumentException::class.java) { cloud.history(s,"../modify") }
        assertThrows(IllegalArgumentException::class.java) { SentiaHttps.call("devices/123",null,JSONObject()) }
    }
}
