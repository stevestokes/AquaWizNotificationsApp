package app.aquawiznotifier

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import java.time.Instant
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class SecureStore(context: Context) {
    private val captures = IngestionCaptureStore(java.io.File(context.filesDir, "measurement-support"),
        recentLimit = if (BuildConfig.VERSION_NAME.contains("diagnostic")) 256 else 64)
    private val retainedDosingEvidence by lazy { captures.dosingEvidence() }
    private val confirmedDailySummaries by lazy { captures.confirmedDailySummaryIdentities() }
    fun captureIngestion(record: JSONObject) = captures.record(record)
    fun supportData(): String = JSONObject(captures.export(selectedDevice(), BuildConfig.VERSION_NAME))
        .put("deletedHistoryRecords", JSONArray(deletedHistoryRecords().sorted()))
        .put("diagnosticBuild", BuildConfig.VERSION_NAME.contains("diagnostic"))
        .put("calibrations", JSONArray(calibrationEvents(selectedDevice()).map { it.toJson() }))
        .put("state", JSONObject().put("authPaused", authPaused()).put("hasSession", session() != null)
            .put("lastPollEpochMs", lastPollEpochMs()).put("nextPollEpochMs", nextPollEpochMs())
            .put("androidSdk", android.os.Build.VERSION.SDK_INT).put("timeZone", java.time.ZoneId.systemDefault().id))
        .toString(2)

    private fun diagnosticEvent(event: String) {
        if (BuildConfig.VERSION_NAME.contains("diagnostic")) captureIngestion(JSONObject()
            .put("type", "session-event").put("event", event).put("serial", selectedDevice())
            .put("capturedAt", Instant.now().toString()))
    }

    private val prefs = context.getSharedPreferences("aquawiz_notifier", Context.MODE_PRIVATE)
    companion object { private val historyLock = Any(); private val activityLock = Any() }
    private val alias = "aquawiz_notifier_key_v1"

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(alias, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build()
        )
        return generator.generateKey()
    }

    private fun encrypt(text: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val data = cipher.doFinal(text.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(cipher.iv + data, Base64.NO_WRAP)
    }

    private fun decrypt(blob: String): String? = runCatching {
        val all = Base64.decode(blob, Base64.NO_WRAP)
        val iv = all.copyOfRange(0, 12)
        val data = all.copyOfRange(12, all.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
        String(cipher.doFinal(data), Charsets.UTF_8)
    }.getOrNull()

    internal fun observeChanges(listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener, enable: Boolean) {
        if (enable) prefs.registerOnSharedPreferenceChangeListener(listener)
        else prefs.unregisterOnSharedPreferenceChangeListener(listener)
    }

    internal fun sentiaSession(): String? = prefs.getString("sentia_session",null)?.let(::decrypt)
    internal fun hasSentiaConnection(): Boolean = prefs.contains("sentia_session") || prefs.contains("sentia_credentials")
    internal fun sentiaCredentials(): String? = prefs.getString("sentia_credentials",null)?.let(::decrypt)

    // Both values are encrypted with the Android Keystore-backed AES/GCM key before persistence.
    internal fun saveSentiaConnection(session: String,credentials: String) = synchronized(prefs) {
        val sessionBlob=encrypt(session)
        val credentialsBlob=encrypt(credentials)
        check(prefs.edit().putString("sentia_session",sessionBlob)
            .putString("sentia_credentials",credentialsBlob).commit()) { "Unable to save Sentia connection." }
    }
    internal fun replaceSentiaSession(expected: String,value: String): Boolean = synchronized(prefs) {
        if(sentiaSession()!=expected) false else {
            prefs.edit().putString("sentia_session",encrypt(value)).apply()
            true
        }
    }
    internal fun saveSentiaSession(value: String?) = synchronized(prefs) {
        if(value==null) prefs.edit().remove("sentia_session").remove("sentia_credentials").apply()
        else prefs.edit().putString("sentia_session",encrypt(value)).apply()
    }

    internal fun reefSession(): String? = prefs.getString("reef_session",null)?.let(::decrypt)

    internal fun replaceReefSession(old: String, new: String): Boolean = synchronized(prefs) {
        if (reefSession() != old) false else { saveReefSession(new); true }
    }

    internal fun saveReefSession(value: String?) = synchronized(prefs) {
        prefs.edit().putString("reef_session", value?.let(::encrypt)).apply()
    }

    fun saveSession(session: Session) {
        diagnosticEvent("session-saved")
        val json = JSONObject()
            .put("username", session.username)
            .put("accessToken", session.accessToken)
            .put("devices", session.devices.joinToString("\u001f"))
        prefs.edit().putString("session", encrypt(json.toString())).apply()
    }

    fun session(): Session? {
        val raw = prefs.getString("session", null)?.let(::decrypt) ?: return null
        return runCatching {
            val j = JSONObject(raw)
            Session(
                j.getString("username"),
                j.getString("accessToken"),
                j.optString("devices").split("\u001f").filter { it.isNotBlank() },
            )
        }.getOrNull()
    }

    fun migrateWebLogin() {
        session()?.let(::saveSession)
        prefs.edit().putInt("auth_method", 0).putBoolean("shared_token_mode", true).apply()
    }

    fun clearSession() {
        diagnosticEvent("session-cleared")
        prefs.edit().remove("session").apply()
    }

    fun clearMonitoringState() {
        prefs.edit()
            .remove("last_fingerprint")
            .remove("last_measurement_ms")
            .remove("last_kh")
            .remove("last_poll_ms")
            .remove("next_poll_ms")
            .remove("last_error")
            .remove("auth_paused")
            .apply()
    }

    fun selectedDevice(): String? = prefs.getString("device", null)
    fun setSelectedDevice(serial: String) = prefs.edit().putString("device", serial.trim()).apply()
    fun lastFingerprint(): String? = prefs.getString("last_fingerprint", null)
    fun setLastFingerprint(v: String) = prefs.edit().putString("last_fingerprint", v).apply()
    fun lastMeasurementEpochMs(): Long? = if (prefs.contains("last_measurement_ms")) prefs.getLong("last_measurement_ms", 0) else null
    fun setLastMeasurementEpochMs(v: Long) = prefs.edit().putLong("last_measurement_ms", v).apply()
    fun lastKh(): Double? = if (prefs.contains("last_kh")) java.lang.Double.longBitsToDouble(prefs.getLong("last_kh", 0)) else null
    fun setLastKh(v: Double) = prefs.edit().putLong("last_kh", java.lang.Double.doubleToRawLongBits(v)).apply()
    fun lastPollEpochMs(): Long? = if (prefs.contains("last_poll_ms")) prefs.getLong("last_poll_ms", 0) else null
    fun setLastPollEpochMs(v: Long) = prefs.edit().putLong("last_poll_ms", v).apply()
    fun lastError(): String? = prefs.getString("last_error", null)
    fun setLastError(v: String?) = prefs.edit().apply { if (v.isNullOrBlank()) remove("last_error") else putString("last_error", v.take(500)) }.apply()
    fun nextPollEpochMs(): Long? = if (prefs.contains("next_poll_ms")) prefs.getLong("next_poll_ms", 0) else null
    fun setNextPollEpochMs(v: Long) = prefs.edit().putLong("next_poll_ms", v).apply()
    fun clearNextPollEpochMs() = prefs.edit().remove("next_poll_ms").apply()
    fun authPaused(): Boolean = prefs.getBoolean("auth_paused", false)
    fun setAuthPaused(v: Boolean) {
        diagnosticEvent(if (v) "monitoring-paused-auth-rejection" else "monitoring-resumed")
        prefs.edit().putBoolean("auth_paused", v).apply()
    }
    fun sharedTokenMode(): Boolean = prefs.getBoolean("shared_token_mode", false)
    fun setSharedTokenMode(v: Boolean) = prefs.edit().putBoolean("shared_token_mode", v).apply()

    fun authMethod(): Int = 0
    fun setAuthMethod(v: Int) = prefs.edit().putInt("auth_method", 0).apply()

    fun chartVisible(series: ChartSeries) = prefs.getBoolean("chart_visible_" + series.name, series.defaultVisible)
    fun setChartVisible(series: ChartSeries, visible: Boolean) = prefs.edit().putBoolean("chart_visible_" + series.name, visible).apply()
    fun chartLineStyle(series: ChartSeries): ChartLineStyle = runCatching {
        ChartLineStyle.valueOf(prefs.getString("chart_style_" + series.name, "SOLID") ?: "SOLID")
    }.getOrDefault(ChartLineStyle.SOLID)
    fun setChartLineStyle(series: ChartSeries, style: ChartLineStyle) = prefs.edit().putString("chart_style_" + series.name, style.name).apply()
    fun chartRange(): String = prefs.getString("chart_range", "DAY") ?: "DAY"
    fun setChartRange(range: String) = prefs.edit().putString("chart_range", range).apply()
    fun showStatusTab(): Boolean = prefs.getBoolean("show_status_tab", false)
    fun setShowStatusTab(visible: Boolean) = prefs.edit().putBoolean("show_status_tab", visible).apply()

    fun saveDeviceSummary(serial: String, summary: DeviceSummary) {
        val json = JSONObject().put("field8", summary.khTarget?.times(1000))
            .put("field10", summary.trueTankKh?.times(1000))
            .put("field15", summary.khDeviation?.times(1000)).put("latest_ph", summary.phProbeStatus)
            .put("field14", summary.dosingRemainingMl).put("field16", summary.dosingWarningMl)
            .put("field5", summary.dosingField5).put("field6", summary.dosingField6).put("field13", summary.measurementSchedule)
        prefs.edit().putString("summary_" + serial.uppercase(), json.toString()).apply()
    }
    fun dosingAmountPerDkh(serial: String): Double? = DosingCalculation.amountPerDkh(serial, deviceSummary(serial)?.dosingField5)

    fun deviceSummary(serial: String): DeviceSummary? = prefs.getString("summary_" + serial.uppercase(), null)?.let { DeviceSummaryJson.parse(it, serial) }

    // Container size is a display preference, not an AquaWiz controller setting.
    fun dosingContainerMl(serial: String): Double? = prefs.getString("dosing_container_" + serial.uppercase(), null)
        ?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0 }
    fun setDosingContainerMl(serial: String, volume: Double) {
        require(volume.isFinite() && volume > 0) { "Enter a full container volume greater than zero" }
        prefs.edit().putString("dosing_container_" + serial.uppercase(), volume.toString()).apply()
    }

    fun measurementIntervalMinutes(): Long = prefs.getLong("measurement_interval", 60L).coerceIn(15L, 24L * 60L)
    fun setMeasurementIntervalMinutes(v: Long) = prefs.edit().putLong("measurement_interval", v.coerceIn(15L, 24L * 60L)).apply()
    fun baseUrl(): String = prefs.getString("base_url", AquaWizApi.GLOBAL_BASE) ?: AquaWizApi.GLOBAL_BASE
    fun setBaseUrl(v: String) = prefs.edit().putString("base_url", v.trimEnd('/')).apply()

    fun lastUpdateCheckEpochMs(): Long? = if (prefs.contains("last_update_check_ms")) prefs.getLong("last_update_check_ms", 0L) else null
    fun setLastUpdateCheckEpochMs(v: Long) = prefs.edit().putLong("last_update_check_ms", v).apply()
    fun latestReleaseVersion(): String? = prefs.getString("latest_release_version", null)
    fun setLatestReleaseVersion(v: String) = prefs.edit().putString("latest_release_version", v).apply()
    fun latestReleaseUrl(): String? = prefs.getString("latest_release_url", null)
    fun setLatestReleaseUrl(v: String) = prefs.edit().putString("latest_release_url", v).apply()
    fun lastUpdateNotifiedVersion(): String? = prefs.getString("last_update_notified_version", null)
    fun setLastUpdateNotifiedVersion(v: String) = prefs.edit().putString("last_update_notified_version", v).apply()
    fun lastUpdateError(): String? = prefs.getString("last_update_error", null)
    fun setLastUpdateError(v: String?) = prefs.edit().apply {
        if (v.isNullOrBlank()) remove("last_update_error") else putString("last_update_error", v.take(500))
    }.apply()

    fun showPhOpenAir(): Boolean = prefs.getBoolean("notify_ph_open_air", true)
    fun setShowPhOpenAir(v: Boolean) = prefs.edit().putBoolean("notify_ph_open_air", v).apply()
    fun showDeltaPh(): Boolean = prefs.getBoolean("notify_delta_ph", true)
    fun setShowDeltaPh(v: Boolean) = prefs.edit().putBoolean("notify_delta_ph", v).apply()
    fun showDoseMl(): Boolean = prefs.getBoolean("notify_dose_ml", true)
    fun setShowDoseMl(v: Boolean) = prefs.edit().putBoolean("notify_dose_ml", v).apply()

    fun saveMeasurement(serial: String, measurement: Measurement) {
        saveMeasurements(serial, listOf(measurement))
    }

    // Keep annotations separate from server readings: refetching or merging cannot overwrite them.
    fun measurementNote(serial: String, measurement: Measurement): String =
        prefs.getString("measurement_note_" + HistoryMerge.readingKey(serial, measurement), "").orEmpty()

    fun saveMeasurementNote(serial: String, measurement: Measurement, note: String) {
        val key = "measurement_note_" + HistoryMerge.readingKey(serial, measurement)
        prefs.edit().apply {
            if (note.isBlank()) remove(key) else putString(key, note.trim())
        }.apply()
    }

    fun measurementHistoryKey(serial: String, measurement: Measurement) = "measurement|" + HistoryMerge.readingKey(serial, measurement)
    fun calibrationHistoryKey(event: KhCalibrationEvent) = "calibration|" + event.serial.trim().uppercase(java.util.Locale.ROOT) + "|" + event.id
    fun deletedHistoryRecords(): Set<String> = synchronized(historyLock) {
        prefs.getStringSet("deleted_history_records", emptySet()).orEmpty().toSet()
    }
    fun isMeasurementDeleted(serial: String, measurement: Measurement) = measurementHistoryKey(serial, measurement) in deletedHistoryRecords()
    fun setHistoryRecordDeleted(key: String, deleted: Boolean) {
        require(key.startsWith("measurement|") || key.startsWith("calibration|"))
        synchronized(historyLock) {
            val keys = deletedHistoryRecords().toMutableSet()
            val changed = if (deleted) keys.add(key) else keys.remove(key)
            if (!changed) return
            prefs.edit().putStringSet("deleted_history_records", keys).apply()
        }
        appendActivity((if (deleted) "Deleted locally from chart: " else "Restored to chart: ") + key)
    }
    fun activeMeasurementHistory(): List<Pair<String, Measurement>> {
        val deleted = deletedHistoryRecords()
        return measurementHistory().filter { (serial, m) -> measurementHistoryKey(serial, m) !in deleted }
    }

    fun saveMeasurements(serial: String, measurements: List<Measurement>) {
        synchronized(historyLock) {
        if (measurements.isEmpty()) return

        val existing = measurementHistory()
        val adjusted = measurements.filter { MeasurementValidity.isNotFuture(it) }.map { m ->
            val previous = existing.firstOrNull { it.first.equals(serial, true) && HistoryMerge.sameReading(it.second, m) }?.second
            // Preserve the conversion recorded for a reading when its raw demand is unchanged.
            if (m.doseRawField26 != null && previous?.doseAmountPerDkh != null && m.doseRawField26 == previous.doseRawField26)
                serial to m.copy(doseMl = previous.doseMl, doseAmountPerDkh = previous.doseAmountPerDkh)
            else serial to resolveDosing(serial, m)
        }
        val merged = HistoryMerge.merge(adjusted + existing)

        val updated = JSONArray()
        merged.forEach { (deviceSerial, measurement) ->
            updated.put(measurementJson(deviceSerial, measurement))
        }
        prefs.edit().putString("measurement_history", updated.toString()).apply()
        captures.record(JSONObject().put("type", "history-save").put("serial", serial)
            .put("capturedAt", Instant.now().toString()).put("timeZone", java.time.ZoneId.systemDefault().id)
            .put("incomingReadings", JSONArray(measurements.map { measurementJson(serial, it) }))
            .put("storedReadings", JSONArray(merged.filter { (device, row) ->
                device.equals(serial, true) && measurements.any { HistoryMerge.sameReading(it, row) }
            }.map { (device, row) -> measurementJson(device, row) })))

        merged.firstOrNull()?.let { (deviceSerial, measurement) ->
            saveLatestMeasurement(deviceSerial, measurement)
        }
        }
    }

    fun measurementHistory(): List<Pair<String, Measurement>> = synchronized(historyLock) {
        val history = runCatching { JSONArray(prefs.getString("measurement_history", "[]") ?: "[]") }.getOrElse { JSONArray() }
        val parsed = buildList {
            for (i in 0 until history.length()) {
                val parsed = parseMeasurementJson(history.optJSONObject(i)) ?: continue
                add(parsed)
            }
        }
        val removedSummaries = parsed.filter { (serial, m) -> summaryIdentity(serial, m) in confirmedDailySummaries }
        val merged = HistoryMerge.merge(parsed.filter { (serial, m) ->
            MeasurementValidity.isNotFuture(m) && summaryIdentity(serial, m) !in confirmedDailySummaries
        }.map { (serial, m) -> serial to resolveDosing(serial, m) })
        // Repair already-saved duplicate/partial rows on the first read after upgrade.
        if (merged != parsed) {
            val updated = JSONArray()
            merged.forEach { (serial, measurement) -> updated.put(measurementJson(serial, measurement)) }
            prefs.edit().putString("measurement_history", updated.toString()).apply()
            if (parsed.any { !MeasurementValidity.isNotFuture(it.second) } || removedSummaries.isNotEmpty()) {
                val removedAnchor = removedSummaries.any { (serial, m) ->
                    serial.equals(selectedDevice(), true) && m.measuredAt.toEpochMilli() == lastMeasurementEpochMs()
                }
                if (removedAnchor || lastMeasurementEpochMs()?.let { it > Instant.now().plusSeconds(300).toEpochMilli() } == true) {
                    prefs.edit().remove("last_measurement_ms").remove("last_fingerprint").remove("last_kh").remove("next_poll_ms").apply()
                    merged.firstOrNull { it.first.equals(selectedDevice(), true) }?.second?.let {
                        setLastMeasurementEpochMs(it.measuredAt.toEpochMilli()); setLastFingerprint(it.fingerprint); setLastKh(it.kh)
                    }
                }
                if (merged.isEmpty()) prefs.edit().remove("last_measurement_json").apply()
            }
            merged.firstOrNull()?.let { (serial, measurement) -> saveLatestMeasurement(serial, measurement) }
        }
        merged
    }

    private fun resolveDosing(serial: String, m: Measurement): Measurement {
        if (m.rawId?.startsWith("graph:") != true) return m
        if (m.doseSchemaVersion >= 2 && m.doseAmountPerDkh != null) return m
        val retained = retainedDosingEvidence[HistoryMerge.readingKey(serial, m)]
        val raw = retained?.doseRawField26 ?: m.doseRawField26 ?: if (m.doseSchemaVersion < 2) m.doseMl?.times(2) else null
        // Historical unknown settings are not replaced with today's setting. A fresh one-day
        // response can restore them with its captured setting; otherwise retain raw demand only.
        val amount = retained?.doseAmountPerDkh ?: if (m.doseSchemaVersion >= 2 && !m.measuredAt.isBefore(Instant.now().minusSeconds(86400)))
            dosingAmountPerDkh(serial) else null
        return m.copy(doseMl = DosingCalculation.millilitres(raw, amount), doseRawField26 = raw,
            doseAmountPerDkh = amount, doseSchemaVersion = 2)
    }

    fun lastStoredMeasurement(): Pair<String, Measurement>? {
        val history = measurementHistory()
        history.firstOrNull { it.first.equals(selectedDevice(), true) }?.let { return it }
        history.firstOrNull()?.let { return it }
        val raw = prefs.getString("last_measurement_json", null) ?: return null
        return runCatching { parseMeasurementJson(JSONObject(raw)) }.getOrNull()?.takeIf { MeasurementValidity.isNotFuture(it.second) }
            ?.let { (serial, m) -> serial to resolveDosing(serial, m) }
    }

    private fun saveLatestMeasurement(serial: String, measurement: Measurement) {
        prefs.edit().putString("last_measurement_json", measurementJson(serial, measurement).toString()).apply()
    }

    internal fun measurementJson(serial: String, m: Measurement): JSONObject = JSONObject()
        .put("serial", serial)
        .put("fingerprint", m.fingerprint)
        .put("kh", m.kh)
        .put("measuredAt", m.measuredAt.toEpochMilli())
        .put("rawId", m.rawId)
        .put("ph", m.ph)
        .put("phOpenAir", m.phOpenAir)
        .put("deltaPh", m.deltaPh)
        .put("doseMl", m.doseMl)
        .put("trident",m.trident?.json()).put("apexPh",m.apexPh)
        .put("doseRawField26", m.doseRawField26).put("doseAmountPerDkh", m.doseAmountPerDkh).put("doseSchemaVersion", m.doseSchemaVersion)

    private fun parseMeasurementJson(j: JSONObject?): Pair<String, Measurement>? {
        j ?: return null
        val serial = j.optString("serial").takeIf { it.isNotBlank() } ?: return null
        val kh = j.optDouble("kh", Double.NaN).takeIf { !it.isNaN() } ?: return null
        val measuredAt = j.optLong("measuredAt", 0L).takeIf { it > 0L } ?: return null
        fun optDoubleOrNull(key: String): Double? =
            if (!j.has(key) || j.isNull(key)) null else j.optDouble(key, Double.NaN).takeIf { !it.isNaN() }
        return serial to Measurement(
            kh = kh,
            measuredAt = Instant.ofEpochMilli(measuredAt),
            rawId = if (!j.has("rawId") || j.isNull("rawId")) null else j.optString("rawId").takeIf { it.isNotBlank() },
            ph = optDoubleOrNull("ph"),
            phOpenAir = optDoubleOrNull("phOpenAir"),
            deltaPh = optDoubleOrNull("deltaPh"),
            doseMl = optDoubleOrNull("doseMl"),
            apexPh = optDoubleOrNull("apexPh"),
            trident = j.optJSONObject("trident")?.let { Trident.parse(it) },
            doseRawField26 = optDoubleOrNull("doseRawField26"), doseAmountPerDkh = optDoubleOrNull("doseAmountPerDkh"),
            doseSchemaVersion = j.optInt("doseSchemaVersion", if (j.optString("rawId").startsWith("graph:")) 1 else 2),
        )
    }

    fun calibrationEvents(serial: String? = null): List<KhCalibrationEvent> = synchronized(historyLock) {
        val rows = runCatching { JSONArray(prefs.getString("kh_calibrations", "[]")) }.getOrElse { JSONArray() }
        (0 until rows.length()).mapNotNull { rows.optJSONObject(it)?.let(KhCalibrationEvent::parse) }
            .filter { serial == null || it.serial.equals(serial.trim(), true) }.sortedByDescending { it.recordedAt }
    }

    fun recordKhCalibration(serial: String, newKh: Double, at: Instant = Instant.now()): KhCalibrationEvent {
        require(serial.isNotBlank() && newKh.isFinite() && newKh >= 0)
        val event = synchronized(historyLock) {
            val previous = measurementHistory().firstOrNull { it.first.equals(serial.trim(), true) && !it.second.measuredAt.isAfter(at) }?.second?.kh
            val entry = KhCalibrationEvent(java.util.UUID.randomUUID().toString(), serial.trim().uppercase(java.util.Locale.ROOT), at, newKh, previous)
            val events = (calibrationEvents() + entry).sortedByDescending { it.recordedAt }.take(2000)
            prefs.edit().putString("kh_calibrations", JSONArray(events.map { it.toJson() }).toString()).apply()
            entry
        }
        appendActivity("[${event.serial}] ${event.description()}. Request accepted; applies at the next measurement or KHA SYNC. Local record.")
        return event
    }

    fun appendActivity(message: String) {
        synchronized(activityLock) {
        val timestamp = AppDates.format(Instant.now())
        val line = "[$timestamp] $message"
        val current = prefs.getString("activity_log", "").orEmpty()
        val updated = if (current.isBlank()) line else current + "\n" + line
        val lines = updated.lineSequence().toList()
        val retained = if (lines.size > 5000) lines.takeLast(5000) else lines
        prefs.edit().putString("activity_log", retained.joinToString("\n")).apply()
        }
    }

    fun activityLog(): String = AppDates.normalizeActivityLog(prefs.getString("activity_log", "").orEmpty())
}
