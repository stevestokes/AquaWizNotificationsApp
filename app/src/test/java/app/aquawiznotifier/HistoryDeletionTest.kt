package app.aquawiznotifier

import android.content.Context
import android.graphics.Paint
import android.view.View
import android.widget.Button
import android.widget.TextView
import java.time.Instant
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class HistoryDeletionTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val at = Instant.now().minusSeconds(300).truncatedTo(java.time.temporal.ChronoUnit.MINUTES).plusSeconds(10)
    private val first = Measurement(8.0, at, doseMl = 3.0)
    private val second = Measurement(8.2, at.minusSeconds(3600), doseMl = 2.0)
    @Before fun clear() {
        context.getSharedPreferences("aquawiz_notifier", Context.MODE_PRIVATE).edit().clear().commit()
        java.io.File(context.filesDir, "measurement-support").deleteRecursively()
    }
    @Test fun localDeletionSurvivesRefetchRestartAndDisconnectWithoutLosingTheRecordOrNote() {
        val store = SecureStore(context)
        store.saveMeasurements("KH1-A", listOf(first, second))
        store.saveMeasurementNote("KH1-A", first, "Ignore this test")
        store.setLastMeasurementEpochMs(at.toEpochMilli())
        store.setLastFingerprint("keep-anchor")
        store.setHistoryRecordDeleted(store.measurementHistoryKey(" kh1-a ", first), true)
        store.saveMeasurement("KH1-A", first.copy(measuredAt = at.plusMillis(1), ph = 8.3))
        val restarted = SecureStore(context)
        assertEquals(2, restarted.measurementHistory().size)
        assertEquals(listOf(second), restarted.activeMeasurementHistory().map { it.second })
        assertTrue(restarted.isMeasurementDeleted("KH1-A", first))
        assertFalse(restarted.isMeasurementDeleted("KH1-B", first))
        assertFalse(restarted.isMeasurementDeleted("KH1-A", second))
        assertEquals("Ignore this test", restarted.measurementNote("KH1-A", first))
        assertEquals("keep-anchor", restarted.lastFingerprint())
        assertEquals(at.toEpochMilli(), restarted.lastMeasurementEpochMs())
        assertEquals(1, JSONObject(restarted.supportData()).getJSONArray("deletedHistoryRecords").length())
        restarted.clearSession(); restarted.clearMonitoringState()
        assertTrue(SecureStore(context).isMeasurementDeleted("KH1-A", first))
        restarted.setHistoryRecordDeleted(store.measurementHistoryKey("KH1-A", first), false)
        assertEquals(2, restarted.activeMeasurementHistory().size)
    }
    @Test fun deleteAndRestoreButtonsKeepHistoryVisibleAndClearStrikethroughOnRecycling() {
        val store = SecureStore(context)
        var changes = 0
        val adapter = HistoryAdapter(context, store) { changes++ }
        adapter.submit(listOf("KH1-A" to first, "KH1-A" to second))
        val row = adapter.getView(0, null, null)
        row.findViewWithTag<Button>("history_delete_restore").performClick()
        assertEquals(2, adapter.count)
        val deleted = adapter.getView(0, row, null)
        assertEquals("Restore", deleted.findViewWithTag<Button>("history_delete_restore").text)
        assertTrue(deleted.contentDescription.startsWith("Deleted locally."))
        assertTrue(deleted.findViewWithTag<TextView>("measurement_note").paintFlags and Paint.STRIKE_THRU_TEXT_FLAG != 0)
        val active = adapter.getView(1, deleted, null)
        assertEquals("Delete", active.findViewWithTag<Button>("history_delete_restore").text)
        assertEquals(0, active.findViewWithTag<TextView>("measurement_note").paintFlags and Paint.STRIKE_THRU_TEXT_FLAG)
        adapter.getView(0, active, null).findViewWithTag<Button>("history_delete_restore").performClick()
        assertFalse(store.isMeasurementDeleted("KH1-A", first))
        assertEquals(2, changes)
    }
    @Test fun dashboardExcludesDeletedReadingsCachedNetworkPointsAndCalibrationMarkersThenRestoresThem() {
        val store = SecureStore(context)
        store.setSelectedDevice("KH1-A")
        store.saveMeasurements("KH1-A", listOf(first, second))
        val event = store.recordKhCalibration("KH1-A", 8.4, at.minusSeconds(60))
        val home = HomeDashboardView(context, store)
        fun homeField(name: String) = home.javaClass.getDeclaredField(name).apply { isAccessible = true }
        val chart = homeField("chart").get(home) as HomeChartView
        fun chartItems(name: String) = chart.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(chart) as List<*>
        assertEquals(2, chartItems("items").size)
        assertEquals(1, chartItems("calibrations").size)
        homeField("pointsDevice").set(home, "KH1-A")
        homeField("points").set(home, listOf(first))
        store.setHistoryRecordDeleted(store.measurementHistoryKey("KH1-A", first), true)
        store.setHistoryRecordDeleted(store.calibrationHistoryKey(event), true)
        home.refreshFromLocal()
        assertEquals(listOf(second), chartItems("items"))
        assertTrue(chartItems("calibrations").isEmpty())
        val summary = home.findViewWithTag<TextView>("reading_overview").text.toString()
        assertTrue(summary.contains("8.20–8.20"))
        val adapter = HistoryAdapter(context, store)
        adapter.submit(store.measurementHistory())
        val position = (0 until adapter.count).first { adapter.getItem(it) is KhCalibrationEvent }
        val row = adapter.getView(position, null, null)
        assertTrue(row.findViewWithTag<TextView>("calibration_event").paintFlags and Paint.STRIKE_THRU_TEXT_FLAG != 0)
        row.findViewWithTag<Button>("history_delete_restore").performClick()
        home.refreshFromLocal()
        assertEquals(1, chartItems("calibrations").size)
        store.setHistoryRecordDeleted(store.measurementHistoryKey("KH1-A", second), true)
        home.refreshFromLocal()
        assertTrue(chartItems("items").isEmpty())
        store.setHistoryRecordDeleted(store.measurementHistoryKey("KH1-A", first), false)
        home.refreshFromLocal()
        assertEquals(listOf(first), chartItems("items"))
    }
}
