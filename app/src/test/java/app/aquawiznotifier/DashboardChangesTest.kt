package app.aquawiznotifier

import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class DashboardChangesTest {
    @Test fun backgroundBookkeepingDoesNotRefreshReadings() {
        for (key in listOf("last_poll_ms","next_poll_ms","activity_log","reef_session","chart_range")) {
            assertFalse(DashboardChanges.needsRefresh("home",key))
            assertFalse(DashboardChanges.needsRefresh("history",key))
        }
        assertTrue(DashboardChanges.needsRefresh("status","last_poll_ms"))
    }

    @Test fun relevantUpdatesStillReachTheirSections() {
        for (section in listOf("home","history")) {
            for (key in listOf("measurement_history","kh_calibrations","deleted_history_records","device",null))
                assertTrue(DashboardChanges.needsRefresh(section,key))
        }
        assertTrue(DashboardChanges.needsRefresh("home","summary_A"))
        assertTrue(DashboardChanges.needsRefresh("history","measurement_note_A"))
        assertFalse(DashboardChanges.needsRefresh("home","measurement_note_A"))
    }

    @Test fun selectionMatchesLinearScanIncludingTiesAndEdges() {
        assertNull(DashboardChanges.nearest(emptyList(),0))
        val points = List(2000) { Measurement(8.0,Instant.ofEpochMilli(it*60000L)) }
        for (target in listOf(-100L,0L,29999L,30000L,30001L,75000000L,120000000L))
            assertEquals(points.indices.minByOrNull { kotlin.math.abs(points[it].measuredAt.toEpochMilli()-target) },
                DashboardChanges.nearest(points,target))
    }
}
