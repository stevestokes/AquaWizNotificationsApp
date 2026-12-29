package app.aquawiznotifier

import org.json.JSONArray
import org.json.JSONObject
import java.net.URL
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import javax.net.ssl.HttpsURLConnection

internal class SentiaError(message: String, val code: Int = 0, val authRejected: Boolean = code==401) : Exception(message)
internal fun sentiaAuthRejection(status: Int, route: String, hint: String): Boolean {
    if(status==401) return true
    if(route=="mobile/login" || route=="mobile/authenticate") return status==400 || status==403 || status in 200..299
    val value=hint.lowercase(java.util.Locale.ROOT)
    return (status==403 || status in 200..299) && (
        value.contains("invalid_token") || value.contains("token_expired") ||
        value.contains("unauthenticated") || value.contains("not authenticated") ||
        (("token" in value || "bearer" in value || "jwt" in value) &&
            listOf("expired","invalid","revoked","unauthorized","not valid").any { it in value }))
}
internal class SentiaCredentials(val email: String,val password: String,val identifier: String) {
    fun json() = JSONObject().put("email",email).put("password",password).put("identifier",identifier).toString()
    override fun toString() = "SentiaCredentials(redacted)"
    companion object {
        fun create(email: String,password: String) = SentiaCredentials(email,password,
            UUID.randomUUID().toString().replace("-","").take(16))
        fun read(raw: String?) = runCatching {
            val j=JSONObject(raw ?: return null)
            SentiaCredentials(j.getString("email"),j.getString("password"),j.getString("identifier"))
                .takeIf { it.email.isNotBlank() && it.password.isNotEmpty() && it.identifier.matches(Regex("[a-fA-F0-9]{16}")) }
        }.getOrNull()
    }
}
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
            if (status !in 200..299) {
                // Inspect only a bounded response hint; never expose vendor bodies or credentials.
                val hint=runCatching {
                    c.errorStream?.bufferedReader()?.use { reader ->
                        val buffer=CharArray(2048)
                        val count=reader.read(buffer)
                        if(count>0)String(buffer,0,count) else ""
                    }.orEmpty()
                }.getOrDefault("")+" "+c.getHeaderField("WWW-Authenticate").orEmpty()
                val rejected=sentiaAuthRejection(status,route,hint)
                throw SentiaError(when {
                    rejected -> "Sentia sign-in expired or was rejected."
                    status==403 -> "Sentia denied access to this request."
                    status==429 -> "Sentia rate limit reached; waiting before retry."
                    else -> "Sentia unavailable (HTTP $status)."
                },status,rejected)
            }
            val result = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
            if (result.opt("result") == false) {
                val hint=listOf("message","error","error_description","code").joinToString(" ") { result.optString(it) }.take(2048)
                throw SentiaError("Sentia rejected the request.",status,sentiaAuthRejection(status,route,hint))
            }
            return result
        } finally { c.disconnect() }
    }
}
internal data class SentiaSession(val email: String, val token: String, val deviceToken: String?) {
    fun json() = JSONObject().put("email",email).put("token",token).put("deviceToken",deviceToken).toString()
    override fun toString() = "SentiaSession(redacted)"
    // JWT expiry is only an additional hint when the server refuses access (opaque tokens also work).
    fun expiredAt(now: Instant=Instant.now()): Boolean = runCatching {
        val pieces=token.split('.')
        if(pieces.size!=3 || pieces[1].length>8192) return@runCatching false
        val payload=JSONObject(String(java.util.Base64.getUrlDecoder().decode(pieces[1]),Charsets.UTF_8))
        val expiry=payload.optLong("exp",0L)
        expiry>0L && expiry<=now.epochSecond
    }.getOrDefault(false)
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
internal object ReefElementSymbols {
    private val names = mapOf(
        "boron" to "B", "calcium" to "Ca", "chromium" to "Cr", "cobalt" to "Co",
        "copper" to "Cu", "fluoride" to "F", "fluorine" to "F", "iron" to "Fe",
        "iodine" to "I", "iodide" to "I", "magnesium" to "Mg", "manganese" to "Mn",
        "molybdenum" to "Mo", "nickel" to "Ni", "potassium" to "K", "rubidium" to "Rb",
        "selenium" to "Se", "silicon" to "Si", "sodium" to "Na", "strontium" to "Sr",
        "vanadium" to "V", "zinc" to "Zn", "barium" to "Ba", "lithium" to "Li",
        "bromine" to "Br", "bromide" to "Br", "sulfur" to "S", "sulphur" to "S"
    )
    private val symbols = names.values.associateBy { it.lowercase(java.util.Locale.ROOT) }
    data class Label(val name: String, val concentration: String? = null)
    // Concentration suffixes are presentation metadata, not part of the element's identity.
    private val concentrationSuffix = Regex("""^(.+?)\s*(?:@\s*)?\(?\s*(\d+(?:[.,]\d+)?)\s*(?:[x×]|\(\s*x\s*\))\s*\)?\s*$""",RegexOption.IGNORE_CASE)
    fun label(raw: String): Label {
        val value=raw.trim()
        val match=concentrationSuffix.matchEntire(value) ?: return Label(value)
        val name=match.groupValues[1].trim().trimEnd('@').trim()
        if(name.isBlank()) return Label(value)
        return Label(name,match.groupValues[2]+"×")
    }
    fun resolve(name: String, reportedSymbol: String?): String? =
        names[label(name).name.lowercase(java.util.Locale.ROOT)] ?:
        reportedSymbol?.trim()?.lowercase(java.util.Locale.ROOT)?.let { symbols[it] }
}
internal data class SentiaDoser(
    val id: String, val tank: String, val supplement: String, val active: Boolean,
    val remainingMl: Double?, val dailyMl: Double?, val low: Boolean, val empty: Boolean,
    val minimumMl: Double?, val lastStatus: Instant?, val dailySchedule: Boolean,
    val capacityMl: Double? = null, val position: Int? = null,
    val schedules: List<SentiaSchedule> = emptyList(),
    val reportedSymbol: String? = null
) {
    val displayName: String get() = ReefElementSymbols.label(supplement).name
    val concentrationLabel: String? get() = ReefElementSymbols.label(supplement).concentration
    val elementSymbol: String? get() = ReefElementSymbols.resolve(supplement,reportedSymbol)
    val reservoirFraction: Double? get() = if (capacityMl != null && capacityMl > 0 && remainingMl != null) (remainingMl/capacityMl).coerceIn(0.0,1.0) else null
    val daysLeft: Double? get() = if (active && dailySchedule && dailyMl != null && dailyMl > 0 && remainingMl != null) remainingMl/dailyMl else null
    val warning: String? get() = when {
        empty -> "Reservoir empty (Sentia alert)"
        low -> "Reservoir low (Sentia alert)"
        daysLeft != null && daysLeft!! <= 3 -> "Estimated refill within 3 days"
        else -> null
    }
}
internal data class SentiaSchedule(val selected: Boolean, val dailyMl: Double?, val unitMl: Double?,
    val dosesPerDay: Int?, val startMinute: Int?, val endMinute: Int?, val intervalDays: Int?,
    val daysOfWeek: List<Boolean>) {
    fun window(): String? {
        fun clock(m: Int?): String? = m?.takeIf { it in 0..1439 }?.let {
            java.time.LocalTime.of(it/60,it%60).format(java.time.format.DateTimeFormatter.ofPattern("h:mm a",java.util.Locale.getDefault()))
        }
        val start=clock(startMinute) ?: return null
        return clock(endMinute)?.let { "$start – $it" } ?: start
    }
    fun recurrence(): String? = when {
        daysOfWeek.size == 7 && daysOfWeek.all { it } -> "Every day"
        daysOfWeek.size == 7 && daysOfWeek.any { it } -> "Selected weekdays"
        intervalDays == 1 -> "Every day"
        intervalDays != null && intervalDays > 1 -> "Every $intervalDays days"
        else -> null
    }
}
internal data class SentiaDose(val date: LocalDate, val ml: Double)

/** Daily maintenance is an annotation, never a replacement for Sentia's raw reading. */
internal data class SentiaMaintenance(
    val pumpId: String, val date: LocalDate, val supplement: String, val tank: String,
    val excludedMl: Double, val refillMl: Double, val note: String, val updatedAt: Instant
) {
    init {
        require(pumpId.isNotBlank() && excludedMl.isFinite() && excludedMl>=0 &&
            refillMl.isFinite() && refillMl>=0)
    }
    fun actualMl(reported: Double?): Double? {
        if(reported==null || !reported.isFinite() || reported<0) return null
        // A fresh maintenance annotation can precede the vendor's next history update.
        if(reported+0.000001<excludedMl) return null
        return (reported-excludedMl).coerceAtLeast(0.0)
    }
    fun json()=JSONObject().put("pumpId",pumpId).put("date",date.toString())
        .put("supplement",supplement).put("tank",tank).put("excludedMl",excludedMl)
        .put("refillMl",refillMl).put("note",note).put("updatedAt",updatedAt.toString())
    companion object {
        fun read(j:JSONObject)=runCatching {
            SentiaMaintenance(j.getString("pumpId"),LocalDate.parse(j.getString("date")),
                j.getString("supplement"),j.getString("tank"),j.getDouble("excludedMl"),
                j.getDouble("refillMl"),j.optString("note"),Instant.parse(j.getString("updatedAt")))
        }.getOrNull()
    }
}
internal fun correctedSentiaHistory(raw:List<SentiaDose>,maintenance:List<SentiaMaintenance>):List<SentiaDose> {
    val byDay=maintenance.associateBy { it.date }
    return raw.mapNotNull { row ->
        val correction=byDay[row.date]
        if(correction==null) row else correction.actualMl(row.ml)?.let { row.copy(ml=it) }
    }
}

internal object SentiaData {
    fun inventory(r: JSONObject): List<SentiaDoser> {
        val aquariums = r.getJSONArray("data")
        return aquariums.objects().flatMap { a ->
            (a.optJSONArray("Devices") ?: JSONArray()).objects().mapNotNull { d ->
                val dosing = d.optJSONObject("DeviceDosing") ?: return@mapNotNull null
                val supplementInfo = dosing.optJSONObject("Supplement") ?: return@mapNotNull null
                val supplement = supplementInfo.text("name") ?: return@mapNotNull null
                val id = d.text("id")?.takeIf { it.matches(Regex("[A-Za-z0-9_-]+")) } ?: return@mapNotNull null
                val rawSchedules = dosing.optJSONArray("Schedules")
                val index = dosing.optInt("active_schedule_idx",0)-1
                val schedule = rawSchedules?.optJSONObject(index)
                fun JSONObject.positiveInt(key: String) = optInt(key,-1).takeIf { it>0 }
                fun JSONObject.minute(key: String) = optInt(key,-1).takeIf { it in 0..1439 }
                val schedules = rawSchedules?.objects()?.mapIndexed { i, row ->
                    val days = runCatching { JSONArray(row.optString("day_of_week")).let { a ->
                        (0 until a.length()).map { a.optBoolean(it) }
                    } }.getOrDefault(emptyList())
                    SentiaSchedule(i==index,row.num("daily_dose"),row.num("unit_dose"),
                        row.positiveInt("daily_dose_number"),row.minute("start_time"),row.minute("end_time"),
                        row.positiveInt("day_interval"),days)
                }.orEmpty()
                val reservoir = dosing.num("reservoir_ml")
                val supplied = dosing.num("supplied_ml")
                val remaining = if (reservoir != null && supplied != null) (reservoir-supplied).coerceAtLeast(0.0) else null
                val everyDay = schedule?.optInt("day_interval") == 1 &&
                    schedule.optString("day_of_week").let { it.isBlank() || it == "[false,false,false,false,false,false,false]" || it == "[true,true,true,true,true,true,true]" }
                SentiaDoser(id,a.text("name") ?: "Aquarium",supplement,dosing.optInt("status",-1)==1,
                    remaining,schedule?.num("daily_dose"),d.optBoolean("alert_reservoir_low"),
                    d.optBoolean("alert_reservoir_empty"),dosing.num("reservoir_min_ml"),
                    runCatching { Instant.parse(d.getString("last_status_update")) }.getOrNull(),everyDay,
                    reservoir,dosing.optInt("position",-1).takeIf { it>=0 },schedules,supplementInfo.text("symbol"))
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
    private fun session(email: String, r: JSONObject, oldDevice: String? = null, authResponse: Boolean=false): SentiaSession {
        val device = r.findToken(setOf("device_token")) ?: oldDevice
        val token = r.findToken(setOf("token","access_token","session_token"))
            ?: throw SentiaError("Sentia returned no session token.",0,authResponse)
        return SentiaSession(email,token,device)
    }
    fun login(email: String,password: String): SentiaSession = login(SentiaCredentials.create(email,password))
    fun login(credentials: SentiaCredentials): SentiaSession {
        val email=credentials.email
        val r = transport.call("mobile/login",null,JSONObject().put("email",email).put("password",credentials.password)
            .put("identifier",credentials.identifier))
        val device = r.findToken(setOf("device_token"))
        if (r.findToken(setOf("token","access_token","session_token")) == null && device != null)
            return refresh(SentiaSession(email,"",device))
        return session(email,r,authResponse=true)
    }
    fun refresh(s: SentiaSession): SentiaSession {
        val device = s.deviceToken ?: throw SentiaError("Sign in to Sentia again.",401)
        return session(s.email,transport.call("mobile/authenticate",null,
            JSONObject().put("email",s.email).put("device_token",device)),device,authResponse=true)
    }
    fun inventory(s: SentiaSession) = SentiaData.inventory(transport.call("aquariums?full",s.token,null))
    fun history(s: SentiaSession,id: String): List<SentiaDose> {
        require(id.matches(Regex("[A-Za-z0-9_-]+")))
        return SentiaData.history(transport.call("devices/$id/doses_history",s.token,null))
    }
}

/** One recovery budget per poll: use the bearer first, then device token, then saved sign-in if rejected. */
internal class SentiaReadSession(private val cloud: SentiaCloud, initial: SentiaSession,private val credentials: () -> SentiaCredentials?) {
    var session=initial
        private set
    private var deviceAttempted=false
    private var passwordAttempted=false
    val recoveryAttempted get()=deviceAttempted||passwordAttempted
    private fun rejection(e: SentiaError): Boolean=e.authRejected || (e.code==403 && session.expiredAt())
    fun <T> read(operation:(SentiaSession)->T): T {
        val initialError=try { return operation(session) } catch(e: SentiaError) {
            if(!rejection(e)) throw e
            e
        }
        if(!deviceAttempted && !passwordAttempted && session.deviceToken!=null) {
            deviceAttempted=true
            try {
                session=cloud.refresh(session)
                return operation(session)
            } catch(e: SentiaError) {
                if(!rejection(e))throw e
            }
        }
        val saved=if(passwordAttempted) null else credentials()?.takeIf { it.email.equals(session.email,true) }
        if(!passwordAttempted && saved!=null) {
            passwordAttempted=true
            session=cloud.login(saved)
            return operation(session)
        }
        if(!passwordAttempted) throw SentiaError("Connect Sentia once to enable automatic sign-in.",401,true)
        throw initialError
    }
}
