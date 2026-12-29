package app.aquawiznotifier
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
class SentiaTest {
    private val sample = JSONObject("""{"result":true,"data":[{"name":"Test tank","Devices":[{"id":123,"alert_reservoir_low":true,"DeviceDosing":{"status":1,"Supplement":{"name":"Example"},"reservoir_ml":100,"supplied_ml":80,"active_schedule_idx":2,"Schedules":[{"daily_dose":1},{"daily_dose":10,"day_interval":1,"day_of_week":"[false,false,false,false,false,false,false]"}]}},{"id":456,"DeviceDosing":{"Supplement":null}}]}]}""")
    @Test fun symbolsUseChemicalCasing() {
        val expected = mapOf("Cobalt" to "Co","Iron" to "Fe","Manganese" to "Mn",
            "Nickel" to "Ni","Selenium" to "Se","Zinc" to "Zn","Chromium" to "Cr","Vanadium" to "V")
        expected.forEach { (name,symbol) -> assertEquals(symbol,ReefElementSymbols.resolve(name,null)) }
        assertEquals("Fe",ReefElementSymbols.resolve("Custom iron solution","FE"))
        assertEquals("Fe",ReefElementSymbols.resolve("Iron","IR"))
        assertNull(ReefElementSymbols.resolve("Mixed supplement",null))
        assertNull(ReefElementSymbols.resolve("Mixed supplement","XX"))
        val payload=JSONObject(sample.toString())
        val supplement=payload.getJSONArray("data").getJSONObject(0).getJSONArray("Devices")
            .getJSONObject(0).getJSONObject("DeviceDosing").getJSONObject("Supplement")
        supplement.put("name","Custom solution").put("symbol","MN")
        assertEquals("Mn",SentiaData.inventory(payload).single().elementSymbol)
    }
    @Test fun concentrationSuffixPreservesElementAndStrength() {
        val examples = listOf(
            Triple("Iron @5×","Fe","5×"),
            Triple("Nickel @2x","Ni","2×"),
            Triple("Manganese @5X","Mn","5×"),
            Triple("Cobalt (2.5x)","Co","2.5×"),
            Triple("Zinc 4(x)","Zn","4×"),
            Triple("Selenium@ 3 x","Se","3×")
        )
        examples.forEach { (raw,symbol,strength) ->
            assertEquals(symbol,ReefElementSymbols.resolve(raw,null))
            assertEquals(strength,ReefElementSymbols.label(raw).concentration)
        }
        assertEquals("Iron",ReefElementSymbols.label("Iron @5×").name)
        assertNull(ReefElementSymbols.label("Chromium").concentration)
        assertEquals("Complex",ReefElementSymbols.label("Complex").name)
        assertNull(ReefElementSymbols.resolve("Complex 5x",null))
        val pump=SentiaData.inventory(sample).single().copy(supplement="Iron @5×")
        assertEquals("Fe",pump.elementSymbol)
        assertEquals("Iron",pump.displayName)
        assertEquals("5×",pump.concentrationLabel)
        assertEquals("Iron @5×",pump.supplement)
    }
    @Test fun trendRelativeScaleKeepsMissingDaysDistinct() {
        val line=SentiaTrendLine("pump","Fe",0,listOf(0.0,null,2.5,5.0))
        assertEquals(listOf(0.0,null,2.5,5.0),line.plotted(false))
        assertEquals(listOf(0.0,null,50.0,100.0),line.plotted(true))
        assertEquals(listOf(0.0,null),line.copy(values=listOf(0.0,null)).plotted(true))
        assertEquals(listOf(null,null),line.copy(values=listOf(null,null)).plotted(true))
    }
    @Test fun inventory() {
        val d=SentiaData.inventory(sample).single()
        assertEquals(20.0,d.remainingMl!!,0.001)
        assertEquals(.2,d.reservoirFraction!!,0.001)
        assertEquals(2,d.schedules.size)
        assertFalse(d.schedules[0].selected)
        assertTrue(d.schedules[1].selected)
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
    @Test fun validBearerDoesNotLoadCredentials() {
        val cloud=SentiaCloud(SentiaTransport { route,token,body ->
            assertEquals("aquariums?full",route); assertEquals("old",token); assertNull(body); sample
        })
        val reader=SentiaReadSession(cloud,SentiaSession("test@example.org","old","device")) {
            error("Credentials must not be decrypted for valid bearer")
        }
        assertEquals(1,reader.read { cloud.inventory(it) }.size)
        assertFalse(reader.recoveryAttempted)
    }
    @Test fun refreshBeforePasswordAndRetryWithNewBearer() {
        val calls=mutableListOf<String>()
        val saved=SentiaCredentials.create("test@example.org","fake")
        var loaded=0
        val cloud=SentiaCloud(SentiaTransport { route,token,body ->
            calls.add(route)
            when(route) {
                "mobile/authenticate" -> throw SentiaError("Rejected",401)
                "mobile/login" -> {
                    assertEquals(saved.identifier,body!!.getString("identifier"))
                    assertEquals(saved.password,body.getString("password"))
                    JSONObject("""{"data":{"token":"new","device_token":"next"}}""")
                }
                "aquariums?full" -> if(token=="old") throw SentiaError("Expired",401) else sample
                "devices/123/doses_history" -> {
                    assertEquals("new",token)
                    JSONObject("""{"data":[{"day":"2026-12-24","total_doses_ml":10.5}]}""")
                }
                else -> error("Unexpected route")
            }
        })
        val reader=SentiaReadSession(cloud,SentiaSession(saved.email,"old","device")) { loaded++; saved }
        assertEquals(1,reader.read { cloud.inventory(it) }.size)
        assertEquals("new",reader.session.token)
        assertEquals(10.5,reader.read { cloud.history(it,"123") }.single().ml,0.001)
        assertEquals(1,loaded)
        assertEquals(listOf("aquariums?full","mobile/authenticate","mobile/login","aquariums?full","devices/123/doses_history"),calls)
        assertEquals(saved.identifier,SentiaCredentials.read(saved.json())!!.identifier)
        assertFalse(saved.toString().contains(saved.password))
        assertFalse(reader.session.toString().contains("new"))
    }
    @Test fun deviceTokenRecoveryDoesNotLoadPassword() {
        val calls=mutableListOf<String>()
        val cloud=SentiaCloud(SentiaTransport { route,token,_ ->
            calls.add(route)
            if(route=="mobile/authenticate") JSONObject("""{"data":{"token":"new"}}""")
            else if(token=="old") throw SentiaError("Expired",401) else sample
        })
        val reader=SentiaReadSession(cloud,SentiaSession("test@example.org","old","device")) {
            error("Password not needed")
        }
        assertEquals(1,reader.read { cloud.inventory(it) }.size)
        assertEquals("new",reader.session.token)
        assertEquals(listOf("aquariums?full","mobile/authenticate","aquariums?full"),calls)
    }
    @Test fun nonAuthErrorsNeverTriggerLogin() {
        for(code in listOf(403,429,500)) {
            val cloud=SentiaCloud(SentiaTransport { route,_,_ ->
                assertEquals("aquariums?full",route)
                throw SentiaError("Unavailable",code)
            })
            val reader=SentiaReadSession(cloud,SentiaSession("test@example.org","old","device")) {
                error("Non-auth failure must not load credentials")
            }
            assertThrows(SentiaError::class.java) { reader.read { cloud.inventory(it) } }
            assertFalse(reader.recoveryAttempted)
        }
        assertTrue(sentiaAuthRejection(403,"aquariums?full","Bearer error=invalid_token"))
        assertFalse(sentiaAuthRejection(403,"aquariums?full","Permission denied"))
        assertFalse(sentiaAuthRejection(429,"mobile/login","Rate limit"))
    }
    @Test fun rejectedPasswordIsNotRetriedInSamePoll() {
        var logins=0
        val saved=SentiaCredentials.create("test@example.org","fake")
        val cloud=SentiaCloud(SentiaTransport { route,_,_ ->
            if(route=="mobile/login") logins++
            throw SentiaError("Rejected",401)
        })
        val reader=SentiaReadSession(cloud,SentiaSession(saved.email,"old",null)) { saved }
        repeat(2) { assertThrows(SentiaError::class.java) { reader.read { cloud.inventory(it) } } }
        assertEquals(1,logins)
    }
    @Test fun maintenanceExcludesPrimingWithoutChangingRawDose() {
        val day=LocalDate.parse("2026-12-26")
        val m=SentiaMaintenance("pump",day,"Cobalt","Reef",40.0,500.0,"Primed empty line",java.time.Instant.parse("2026-12-26T16:00:00Z"))
        val raw=listOf(SentiaDose(day,40.0),SentiaDose(day.minusDays(1),2.0))
        assertEquals(0.0,m.actualMl(40.0)!!,0.00001)
        assertEquals(2.5,m.actualMl(42.5)!!,0.00001)
        assertNull(m.actualMl(null))
        assertNull(m.actualMl(20.0))
        assertEquals(40.0,raw.first().ml,0.00001)
        assertEquals(listOf(SentiaDose(day,0.0),raw[1]),correctedSentiaHistory(raw,listOf(m)))
        assertEquals(raw,correctedSentiaHistory(raw,emptyList()))
        assertEquals(m,SentiaMaintenance.read(m.json()))
    }
    @Test fun maintenanceTimelineRetainsOriginalAndRefill() {
        val day=LocalDate.parse("2026-12-26")
        val m=SentiaMaintenance("pump",day,"Cobalt","Reef",40.0,500.0,"Primed empty line",java.time.Instant.parse("2026-12-26T16:00:00Z"))
        val raw=TankEvent("dose:pump:$day","Dosing","Sentia · Reef","Cobalt","42.5 mL",day=day)
        val rows=sentiaMaintenanceEvents(listOf(raw),listOf(m))
        assertEquals(2,rows.size)
        assertTrue(rows.first().detail.contains("2.5 mL actual"))
        assertTrue(rows.first().detail.contains("42.5 mL reported"))
        assertTrue(rows.last().detail.contains("Refilled 500.0 mL"))
        assertTrue(rows.last().detail.contains("Primed empty line"))
        assertEquals("42.5 mL",raw.detail)
        assertEquals(listOf(raw),sentiaMaintenanceEvents(listOf(raw),emptyList()))
    }
    @Test fun scheduleWindowUsesMinutes() {
        val s=SentiaSchedule(true,10.0,2.5,4,660,1260,1,listOf(false,false,false,false,false,false,false))
        assertEquals("Every day",s.recurrence())
        assertEquals(java.time.LocalTime.of(11,0).format(java.time.format.DateTimeFormatter.ofPattern("h:mm a"))+" – "+java.time.LocalTime.of(21,0).format(java.time.format.DateTimeFormatter.ofPattern("h:mm a")),s.window())
        assertNull(s.copy(startMinute=1441).window())
    }
}
