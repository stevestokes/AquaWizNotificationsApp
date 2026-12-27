package app.aquawiznotifier

import org.json.JSONArray
import org.json.JSONObject
import java.net.URL
import java.time.Instant
import java.time.Duration
import java.util.Locale
import javax.net.ssl.HttpsURLConnection

internal data class ReefProject(val ref: String, val key: String) {
    init {
        require(ref.matches(Regex("[a-z0-9]{20}"))) { "Enter the 20-character Supabase project reference." }
        require(key.matches(Regex("sb_publishable_[A-Za-z0-9_-]+"))) { "Use a Supabase publishable key only." }
    }
    val base get() = "https://$ref.supabase.co"
}

internal class ReefError(message: String) : Exception(message)

internal fun interface ReefTransport {
    fun call(project: ReefProject, path: String, bearer: String?, body: JSONObject?): String
}

internal object ReefHttps : ReefTransport {
    override fun call(project: ReefProject, path: String, bearer: String?, body: JSONObject?): String {
        val c = URL(project.base + path).openConnection() as HttpsURLConnection
        try {
            c.instanceFollowRedirects = false
            c.useCaches = false
            c.connectTimeout = 10000
            c.readTimeout = 12000
            c.setRequestProperty("apikey", project.key)
            bearer?.let { c.setRequestProperty("Authorization", "Bearer $it") }
            if (body != null) {
                c.requestMethod = "POST"
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write(body.toString().toByteArray()) }
            }
            when (c.responseCode) {
                in 200..299 -> return c.inputStream.bufferedReader().use { it.readText() }
                400, 401 -> throw ReefError("Check the project key and sign in again.")
                403 -> throw ReefError("Check reader access with the project owner.")
                429 -> throw ReefError("Too many requests. Try again later.")
                else -> throw ReefError("Supabase unavailable (HTTP ${c.responseCode}).")
            }
        } finally { c.disconnect() }
    }
}

internal data class ReefSnapshot(val at: Instant, val inputs: JSONObject) {
    fun displayPh(): Double? = inputs.optDouble("base_pH",Double.NaN).takeIf { it > 0 && it <= 14 }
    fun age(now: Instant): String {
        val seconds = Duration.between(at, now).seconds
        return when {
            seconds < -90 -> "Clock mismatch"
            seconds >= 180 -> "Stale · ${seconds/60} min ago"
            seconds >= 60 -> "${seconds/60} min ago"
            else -> "Just received"
        }
    }
    fun value(id: String, precision: Int = 0): String {
        val n = inputs.optDouble(id, Double.NaN)
        return if (n.isFinite()) String.format(Locale.getDefault(), "%.${precision}f", n) else "—"
    }
}

internal class ReefCloud(private val project: ReefProject, private val transport: ReefTransport = ReefHttps) {
    fun signIn(email: String, password: String) = token("password",
        JSONObject().put("email",email).put("password",password))
    fun refresh(refreshToken: String) = token("refresh_token",JSONObject().put("refresh_token",refreshToken))
    private fun token(grant: String, params: JSONObject): JSONObject {
        val r = JSONObject(transport.call(project,"/auth/v1/token?grant_type=$grant",null,params))
        return JSONObject().put("ref",project.ref).put("key",project.key)
            .put("access",r.getString("access_token")).put("refresh",r.getString("refresh_token"))
            .put("until",Instant.now().epochSecond + r.getLong("expires_in"))
    }
    fun checkReader(access: String) {
        val rows = JSONArray(transport.call(project,"/rest/v1/aw_access?select=role_name&limit=1",access,null))
        if (rows.optJSONObject(0)?.optString("role_name") != "reader")
            throw ReefError("Use a dedicated reader account. Keep the collector login on the NAS.")
    }
    // Use the original observation timestamp inside each completed 5-minute bucket.
    fun displayPhHistory(access: String, now: Instant): ApexPhHistory {
        val points = ApexPhHistory()
        fun add(path: String, aggregated: Boolean) {
            val rows = JSONArray(transport.call(project,path,access,null))
            for(i in 0 until rows.length()) {
                val row = rows.getJSONObject(i)
                val data = if (aggregated) row.optJSONObject("readings") ?: continue else row
                val at = runCatching { Instant.parse(data.getString(if (aggregated) "at" else "observed_at")) }.getOrNull() ?: continue
                points.add(at,data.optDouble("ph",Double.NaN))
            }
        }
        add("/rest/v1/aw_chemistry?select=readings&observed_at=gte.${now.minusSeconds(259200)}&order=observed_at.desc&limit=900",true)
        add("/rest/v1/aw_samples?select=observed_at,ph&observed_at=gte.${now.minusSeconds(10800)}&order=observed_at.desc&limit=185",false)
        return points
    }
    fun sync(access:String,cursor:Long,edits:JSONArray)=JSONObject(transport.call(project,"/rest/v1/rpc/aw_sync",access,JSONObject().put("cursor_rev",cursor).put("edits",edits)))
    fun report(access:String) = JSONObject(transport.call(project,"/rest/v1/rpc/aw_reef_report",access,JSONObject()))
    fun latest(access: String): ReefSnapshot {
        val rows = JSONArray(transport.call(project,
            "/rest/v1/aw_current?source=eq.apex&select=observed_at,payload&limit=1",access,null))
        val row = rows.optJSONObject(0) ?: throw ReefError("No Apex data available. Check the collector and reader access.")
        return ReefSnapshot(Instant.parse(row.getString("observed_at")),row.getJSONObject("payload").getJSONObject("inputs"))
    }
}

internal class ApexPhHistory {
    private val values = java.util.TreeMap<Instant,Double>()
    fun add(at: Instant, ph: Double) {
        if(ph > 0 && ph <= 14) values[at] = ph
    }
    fun at(time: Instant): Double? = values.floorEntry(time)
        ?.takeIf { Duration.between(it.key,time).seconds <= 300 }?.value
}
