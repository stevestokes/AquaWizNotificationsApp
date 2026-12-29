package app.aquawiznotifier
import org.junit.Test
import org.junit.Assert.*
import java.time.*
import org.json.JSONObject

class TankTimelineTest {
    val day=LocalDate.parse("2026-12-25")
    @Test fun totalsHaveNoInventedTime(){
        val doses=listOf("Iodine","Boron").map{TankEvent("dose:"+it,"Dosing","Sentia",it,"1 mL",day=day)}
        val event=TankEvent("n","Alerts+Reef","Reef","Alert","",day.atTime(10,0).atZone(ZoneId.systemDefault()).toInstant())
        val rows=timelineRows(doses+event,"All","",null)
        assertEquals(2,rows.size)
        assertEquals(event,rows.first())
        assertNull(rows.last().at)
        assertTrue(rows.last().detail.contains("Boron"))
        assertEquals("Iodine",timelineRows(doses,"Dosing","iod",day).single().title)
        assertTrue(timelineRows(doses,"All","",day.plusDays(1)).isEmpty())
    }
    @Test fun lifecycle(){
        val r=JSONObject("""{"incidents":[{"id":"1","opened_at":"2026-12-25T12:00:00Z","closed_at":"2026-12-25T13:00:00Z","message":"Pump"}]}""")
        val rows=timelineRows(reefEvents(r),"Alerts","pump",null)
        assertEquals("Resolved",rows.first().title)
        assertEquals(2,rows.map{it.key}.distinct().size)
        assertEquals(reefEvents(r),reefEvents(r))
    }
    @Test fun sharedWebManualDosesParseByStableKey(){
        val row=JSONObject("""{"key":"event:web:pns-probio:2026-12-25","body":{"title":"PNS ProBio","type":"Manual+Dosing","source":"Manual dose","detail":"20 mL · noon is a date-only placeholder","day":"2026-12-25","at":"2026-12-25T17:00:00Z"}}""")
        val e=webHistoryEvent(row)!!
        assertEquals("web:pns-probio:2026-12-25",e.key)
        assertEquals(day,e.date);assertNull(e.at)
        assertEquals("PNS ProBio",timelineRows(listOf(e),"Dosing","pns",null).single().title)
        assertEquals(e,webHistoryEvent(row))
        val body=row.getJSONObject("body");body.put("detail","20 mL at 3 AM").put("at","2026-12-25T08:00:00Z")
        assertEquals(Instant.parse("2026-12-25T08:00:00Z"),webHistoryEvent(row)!!.at)
        row.put("key","journal:2026-12-25");assertNull(webHistoryEvent(row))
    }
    @Test fun manual(){
        val j=JSONObject("""{"2026-12-25":{"Supply":1.4,"NO3":8,"Note":"GFO"}}""")
        val row=timelineRows(journalEvents(j),"Dosing","GFO",null).single()
        assertTrue(row.detail.contains("8 ppm"))
        assertEquals(day,row.date)
    }
}