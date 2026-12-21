package app.aquawiznotifier

import android.content.Context
import org.json.JSONObject
import java.time.Duration
import java.time.Instant
import java.util.Locale
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/** Apex observation time, not a claimed Trident test time. */
data class Trident(val at: Instant, val alk: Double?, val ca: Double?, val mg: Double?) {
    fun json() = JSONObject().put("at",at.toEpochMilli()).put("alk",alk).put("ca",ca).put("mg",mg)

    fun summary(enabled: (ChartSeries) -> Boolean = { true }): String {
        val parts = listOfNotNull(
            alk?.takeIf { enabled(ChartSeries.TRIDENT_ALK) }?.let { "Alk %.2f dKH".format(Locale.US,it) },
            ca?.takeIf { enabled(ChartSeries.TRIDENT_CA) }?.let { "Ca %.0f ppm".format(Locale.US,it) },
            mg?.takeIf { enabled(ChartSeries.TRIDENT_MG) }?.let { "Mg %.0f ppm".format(Locale.US,it) }
        )
        return if (parts.isEmpty()) "" else "Trident · " + parts.joinToString(" · ")
    }

    companion object {
        private fun JSONObject.read(k: String) = optDouble(k,Double.NaN).takeIf { it.isFinite() && it > 0 }
        fun parse(j: JSONObject): Trident? {
            val at = j.optLong("at").takeIf { it > 0 } ?: return null
            return Trident(Instant.ofEpochMilli(at),j.read("alk"),j.read("ca"),j.read("mg"))
        }
        internal fun from(s: ReefSnapshot, now: Instant): Trident? {
            if (Duration.between(s.at,now).seconds !in -90L..179L) return null
            return with(s.inputs) {
                Trident(s.at,read("9_0"),read("9_1"),read("9_2"))
                    .takeIf { it.alk != null || it.ca != null || it.mg != null }
            }
        }
    }
}

internal object ReefReader {
    private val refreshLock = Any()
    private fun enabled(context: Context) = context.getSharedPreferences("reef_options",0).let {
        it.getBoolean("apex",false) && it.getBoolean("supabase",false)
    }

    // Serialize token rotation across the dashboard and WorkManager.
    fun read(store: SecureStore): ReefSnapshot = withReader(store) { api, access -> api.latest(access) }

    fun <T> withReader(store: SecureStore, action: (ReefCloud,String)->T): T {
        val (api, session) = synchronized(refreshLock) {
            val raw = store.reefSession() ?: throw ReefError("Connect a reader in Config.")
            val old = JSONObject(raw)
            val client = ReefCloud(ReefProject(old.getString("ref"),old.getString("key")))
            val token = if (old.getLong("until") < Instant.now().epochSecond + 90) {
                val updated = client.refresh(old.getString("refresh")).toString()
                check(store.replaceReefSession(raw,updated))
                updated
            } else raw
            client to token
        }
        val snapshot = action(api,JSONObject(session).getString("access"))
        check(store.reefSession()==session)
        return snapshot
    }

    // Never hold an AquaWiz alert for a slow or offline Supabase project.
    fun capture(context: Context, store: SecureStore): ReefSnapshot? {
        if (!enabled(context)) return null
        val task = FutureTask { read(store).takeIf { Duration.between(it.at,Instant.now()).seconds in -90L..179L } }
        return try {
            Thread(task,"trident-snapshot").start()
            task.get(4,TimeUnit.SECONDS)?.takeIf { enabled(context) }
        } catch (_: Exception) {
            null
        }
    }
}
