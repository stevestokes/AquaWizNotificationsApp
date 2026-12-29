package app.aquawiznotifier

internal object DashboardChanges {
    fun needsRefresh(section: String, key: String?): Boolean {
        if (key == null || section == "status") return true
        if (key in connectionKeys) return true
        return when (section) {
            "home" -> key in historyKeys || key.startsWith("summary_") || key.startsWith("dosing_container_")
            "history", "timeline" -> key in historyKeys || key.startsWith("measurement_note_")
            else -> false
        }
    }
    private val connectionKeys = setOf("session","device","base_url","auth_paused")
    private val historyKeys = setOf("measurement_history","deleted_history_records","kh_calibrations")

    fun nearest(items: List<Measurement>, target: Long): Int? {
        if (items.isEmpty()) return null
        val index = items.binarySearchBy(target) { it.measuredAt.toEpochMilli() }
        if (index >= 0) return index
        val after = -index - 1
        if (after == 0) return 0
        if (after == items.size) return items.lastIndex
        return if (target - items[after-1].measuredAt.toEpochMilli() <=
            items[after].measuredAt.toEpochMilli() - target) after-1 else after
    }
}

