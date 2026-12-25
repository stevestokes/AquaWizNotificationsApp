package app.aquawiznotifier

import org.json.JSONArray
import org.json.JSONObject
import java.net.URL
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import javax.net.ssl.HttpsURLConnection

internal class SentiaError(message: String, val code: Int = 0) : Exception(message)
internal fun interface SentiaTransport {
    fun call(route: String, token: String?, body: JSONObject?): JSONObject
}
internal object SentiaHttps : SentiaTransport {
    override fun call(route: String, token: String?, body: JSONObject?): JSONObject {
        require(if (body != null) route in listOf("mobile/login","mobile/authenticate")
            else route == "aquariums?full" || route.matches(Regex("devices/[A-Za-z0-9_-]+/doses_history")))
        val c = URL("https://seachem.thingscloud.it/api/" + route).openConnection() as HttpsURLConnection
        try {
            c.instanceFollowRedirects = false
            c.useCaches = false
            c.connectTimeout = 10000
            c.readTimeout = 15000
            c.setRequestProperty("Accept","application/json")
            token?.let { c.setRequestProperty("Authorization","Bearer $it") }
            if (body != null) {
                c.requestMethod = "POST"; c.doOutput = true
                c.setRequestProperty("Content-Type","application/json")
                c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            }
            val status = c.responseCode
            if (status !in 200..299) throw SentiaError(when(status) {
                401,403 -> "Sentia sign-in expired or was rejected."
                429 -> "Sentia rate limit reached; waiting before retry."
                else -> "Sentia unavailable (HTTP $status)."
            },status)
            val result = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
            if (result.opt("result") == false) throw SentiaError("Sentia rejected the request.")
            return result
        } finally { c.disconnect() }
    }
}
internal data class SentiaSession(val email: String, val token: String, val deviceToken: String?) {
    fun json() = JSONObject().put("email",email).put("token",token).put("deviceToken",deviceToken).toString()
    companion object {
        fun read(raw: String?) = runCatching {
            val j = JSONObject(raw ?: return null)
            SentiaSession(j.getString("email"), j.getString("token"), j.text("deviceToken"))
        }.getOrNull()
    }
}
private fun JSONObject.text(key: String) = optString(key).takeIf { it.isNotBlank() && it != "null" }
private fun JSONObject.num(key: String) = optDouble(key,Double.NaN).takeIf { it.isFinite() && it >= 0 }
private fun JSONArray.objects() = (0 until length()).mapNotNull { optJSONObject(it) }
private fun JSONObject.findToken(names: Set<String>): String? {
    for (name in names) (opt(name) as? String)?.takeIf { it.isNotBlank() }?.let { return it }
    for (key in keys()) (opt(key) as? JSONObject)?.findToken(names)?.let { return it }
    return null
}
internal data class SentiaDoser(
    val id: String, val tank: String, val supplement: String, val active: Boolean,
    val remainingMl: Double?, val dailyMl: Double?, val low: Boolean, val empty: Boolean,
    val minimumMl: Double?, val lastStatus: Instant?, val dailySchedule: Boolean
) {
    val daysLeft: Double? get() = if (active && dailySchedule && dailyMl != null && dailyMl > 0 && remainingMl != null) remainingMl/dailyMl else null
    val warning: String? get() = when {
        empty -> "Reservoir empty (Sentia alert)"
        low -> "Reservoir low (Sentia alert)"
        daysLeft != null && daysLeft!! <= 3 -> "Estimated refill within 3 days"
        else -> null
    }
}
internal data class SentiaDose(val date: LocalDate, val ml: Double)
internal object SentiaData {
    fun inventory(r: JSONObject): List<SentiaDoser> {
        val aquariums = r.getJSONArray("data")
        return aquariums.objects().flatMap { a ->
            (a.optJSONArray("Devices") ?: JSONArray()).objects().mapNotNull { d ->
                val dosing = d.optJSONObject("DeviceDosing") ?: return@mapNotNull null
                val supplement = dosing.optJSONObject("Supplement")?.text("name") ?: return@mapNotNull null
                val id = d.text("id")?.takeIf { it.matches(Regex("[A-Za-z0-9_-]+")) } ?: return@mapNotNull null
                val schedule = dosing.optJSONArray("Schedules")?.optJSONObject(dosing.optInt("active_schedule_idx",0)-1)
                val reservoir = dosing.num("reservoir_ml")
                val supplied = dosing.num("supplied_ml")
                val remaining = if (reservoir != null && supplied != null) (reservoir-supplied).coerceAtLeast(0.0) else null
                val everyDay = schedule?.optInt("day_interval") == 1 &&
                    schedule.optString("day_of_week").let { it.isBlank() || it == "[false,false,false,false,false,false,false]" || it == "[true,true,true,true,true,true,true]" }
                SentiaDoser(id,a.text("name") ?: "Aquarium",supplement,dosing.optInt("status",-1)==1,
                    remaining,schedule?.num("daily_dose"),d.optBoolean("alert_reservoir_low"),
                    d.optBoolean("alert_reservoir_empty"),dosing.num("reservoir_min_ml"),
                    runCatching { Instant.parse(d.getString("last_status_update")) }.getOrNull(),everyDay)
            }
        }.distinctBy { it.id }.sortedWith(compareBy({it.tank},{it.supplement}))
    }
    fun history(r: JSONObject): List<SentiaDose> = r.getJSONArray("data").objects().mapNotNull { d ->
        val date = runCatching { LocalDate.parse(d.getString("day")) }.getOrNull() ?: return@mapNotNull null
        val ml = d.num("total_doses_ml") ?: return@mapNotNull null
        SentiaDose(date,ml)
    }.distinctBy { it.date }.sortedByDescending { it.date }
    // Compare only actual completed-day records; missing days are unknown, not zero.
    fun variation(rows: List<SentiaDose>, today: LocalDate): String? {
        val closed = rows.filter { it.date < today }.sortedByDescending { it.date }
        val latest = closed.firstOrNull()?.takeIf { it.date == today.minusDays(1) } ?: return null
        val baseline = closed.drop(1).take(7).map { it.ml }.sorted()
        if (baseline.size < 4) return null
        val median = baseline[baseline.size/2]
        if (median <= 0 || kotlin.math.abs(latest.ml-median) < 0.1 || kotlin.math.abs(latest.ml-median)/median < .3) return null
        return "Recorded dose differs from recent history; check schedule changes."
    }
}
internal class SentiaCloud(private val transport: SentiaTransport = SentiaHttps) {
    private fun session(email: String, r: JSONObject, oldDevice: String? = null): SentiaSession {
        val device = r.findToken(setOf("device_token")) ?: oldDevice
        val token = r.findToken(setOf("token","access_token","session_token"))
            ?: throw SentiaError("Sentia returned no session token.")
        return SentiaSession(email,token,device)
    }
    fun login(email: String,password: String): SentiaSession {
        val r = transport.call("mobile/login",null,JSONObject().put("email",email).put("password",password)
            .put("identifier", UUID.randomUUID().toString().replace("-","").take(16)))
        val device = r.findToken(setOf("device_token"))
        if (r.findToken(setOf("token","access_token","session_token")) == null && device != null)
            return refresh(SentiaSession(email,"",device))
        return session(email,r)
    }
    fun refresh(s: SentiaSession): SentiaSession {
        val device = s.deviceToken ?: throw SentiaError("Sign in to Sentia again.",401)
        return session(s.email,transport.call("mobile/authenticate",null,
            JSONObject().put("email",s.email).put("device_token",device)),device)
    }
    fun inventory(s: SentiaSession) = SentiaData.inventory(transport.call("aquariums?full",s.token,null))
    fun history(s: SentiaSession,id: String): List<SentiaDose> {
        require(id.matches(Regex("[A-Za-z0-9_-]+")))
        return SentiaData.history(transport.call("devices/$id/doses_history",s.token,null))
    }
}
