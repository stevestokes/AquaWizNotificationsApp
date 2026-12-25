package app.aquawiznotifier

import android.app.Activity
import android.app.AlertDialog
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.View
import android.widget.*
import java.time.Instant
import java.time.LocalDate
import java.time.Duration
import java.util.Locale
import kotlin.concurrent.thread

internal class SentiaPanel(private val host: Activity, private val store: SecureStore) {
    private val prefs = host.getSharedPreferences("sentia_options",0)
    private val handler = Handler(Looper.getMainLooper())
    private val cloud = SentiaCloud()
    private var foreground = false
    private var busy = false
    private var generation = 0
    private var pausedForAuth = false
    private var lastRead = 0L
    private var lastHistory = 0L
    private var dosers = emptyList<SentiaDoser>()
    private var history = emptyMap<String,List<SentiaDose>>()
    private var collapsed = prefs.getBoolean("collapsed",false)
    private val enabled = CheckBox(host).apply {
        text = "Enable Sentia dosing monitor"
        setTextColor(AwUi.INK)
        isChecked = prefs.getBoolean("enabled",false)
    }
    private val notify = CheckBox(host).apply {
        text="Sentia refill notifications"
        setTextColor(AwUi.INK)
        isChecked=prefs.getBoolean("notify",false)
        setOnCheckedChangeListener { _, on -> prefs.edit().putBoolean("notify",on).apply() }
    }
    private val state = AwUi.label(host,"Not connected",13f)
    private val summary = AwUi.label(host,"",12f)
    private val heading = AwUi.label(host,"Sentia dosers",17f,true)
    private val rows = LinearLayout(host).apply { orientation = LinearLayout.VERTICAL }
    private val cardState = AwUi.label(host,"",12f)
    val card = LinearLayout(host).apply {
        orientation = LinearLayout.VERTICAL
        background = AwUi.surface(host)
        val p = AwUi.dp(host,16); setPadding(p,p,p,p)
        addView(heading); addView(cardState); addView(summary); addView(rows)
        visibility = View.GONE
        heading.setOnClickListener {
            collapsed = !collapsed
            prefs.edit().putBoolean("collapsed",collapsed).apply()
            render()
        }
    }
    private val connect = AwUi.button(host,"Connect Sentia account",true)
    private val forget = AwUi.button(host,"Disconnect Sentia")
    private val tick = Runnable { poll() }
    fun configure(parent: LinearLayout) {
        parent.addView(enabled); parent.addView(notify); parent.addView(state); parent.addView(connect); parent.addView(forget)
        enabled.setOnCheckedChangeListener { _, on ->
            prefs.edit().putBoolean("enabled",on).apply()
            generation++; pausedForAuth=false; lastRead=0; lastHistory=0
            handler.removeCallbacks(tick); render(); poll()
        }
        connect.setOnClickListener { signIn() }
        forget.setOnClickListener {
            generation++; store.saveSentiaSession(null); pausedForAuth=false
            dosers=emptyList(); history=emptyMap(); lastRead=0; lastHistory=0
            prefs.edit().remove("sentia_alerts").apply()
            handler.removeCallbacks(tick); state.text="Not connected"; render()
        }
        state.text = if (store.sentiaSession()!=null) "Connected; read-only" else "Not connected"
        render()
    }
    private fun field(hintText: String, type: Int) = EditText(host).apply {
        hint=hintText; contentDescription=hintText; inputType=type; setSingleLine(); isSaveEnabled=false
    }
    private fun signIn() {
        if (busy) return
        val email=field("Sentia email",InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS)
        val password=field("Sentia password",InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        val fields=LinearLayout(host).apply { orientation=LinearLayout.VERTICAL; addView(email); addView(password) }
        AlertDialog.Builder(host).setTitle("Connect Sentia (read-only)").setView(fields)
            .setMessage("Your password is used only for sign-in. No pump settings are changed.")
            .setNegativeButton("Cancel",null).setPositiveButton("Connect") { _, _ ->
                val account=email.text.toString().trim(); val pass=password.text.toString()
                password.text.clear()
                if (account.isBlank() || pass.isBlank()) { state.text="Enter email and password."; return@setPositiveButton }
                val g=++generation; busy=true; handler.removeCallbacks(tick); connect.isEnabled=false; state.text="Connecting…"
                thread {
                    val result=runCatching { val s=cloud.login(account,pass); s to cloud.inventory(s) }
                    handler.post {
                        busy=false; connect.isEnabled=true
                        if (g!=generation || host.isDestroyed) { if(!host.isDestroyed) schedule(); return@post }
                        result.onSuccess { (s,inventory) ->
                            store.saveSentiaSession(s.json()); pausedForAuth=false; dosers=inventory; history=emptyMap()
                            lastRead=System.currentTimeMillis(); lastHistory=0
                            state.text="Connected; read-only"
                            prefs.edit().remove("sentia_alerts").apply()
                            enabled.isChecked=true; render()
                        }.onFailure { state.text=message(it) }
                        poll()
                    }
                }
            }.show()
    }
    private fun message(e: Throwable) = (e as? SentiaError)?.message ?: "Unable to reach Sentia. Try again."
    fun resume() { foreground=true; render(); poll() }
    fun pause() { foreground=false; handler.removeCallbacks(tick) }
    private fun schedule(delay: Long=60000L) {
        handler.removeCallbacks(tick)
        if(foreground && enabled.isChecked && !pausedForAuth && store.sentiaSession()!=null) handler.postDelayed(tick,delay)
    }
    private fun poll() {
        handler.removeCallbacks(tick)
        if (!foreground || !enabled.isChecked || pausedForAuth || busy) return
        val session=SentiaSession.read(store.sentiaSession()) ?: return
        val g=generation; busy=true
        val getHistory=System.currentTimeMillis()-lastHistory>=900000L
        thread {
            var current=session
            val result=runCatching {
                val inventory=try { cloud.inventory(current) } catch(e: SentiaError) {
                    if(e.code!=401 && e.code!=403) throw e
                    current=cloud.refresh(current); cloud.inventory(current)
                }
                val records=mutableMapOf<String,List<SentiaDose>>()
                var historyFailed=false
                if(getHistory) for(d in inventory) {
                    try { records[d.id]=cloud.history(current,d.id) }
                    catch(e: Exception) { historyFailed=true; if(e is SentiaError && e.code==429) break }
                }
                Triple(inventory,records,historyFailed)
            }
            handler.post {
                busy=false
                if(g!=generation || host.isDestroyed) { if(!host.isDestroyed) schedule(); return@post }
                var delay=60000L
                result.onSuccess { (inventory,records,historyFailed) ->
                    if(current!=session) store.saveSentiaSession(current.json())
                    dosers=inventory; lastRead=System.currentTimeMillis()
                    if(getHistory) {
                        if(historyFailed) delay=300000L
                        history=(history + records).filterKeys { id -> inventory.any { it.id==id } }
                        lastHistory=lastRead
                    }
                    state.text=if(historyFailed) "Connected · some history unavailable" else "Connected; read-only"
                    dispatchAlerts(inventory)
                }.onFailure {
                    state.text=message(it)
                    if (it is SentiaError && it.code in listOf(401,403)) pausedForAuth=true
                    if (it is SentiaError && it.code==429) delay=300000L
                }
                render(); schedule(delay)
            }
        }
    }
    private fun dispatchAlerts(inventory: List<SentiaDoser>) {
        if(!foreground || !notify.isChecked || (Build.VERSION.SDK_INT >= 33 &&
            host.checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED)) return
        val manager=host.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if(!manager.areNotificationsEnabled()) return
        val channel="sentia_refill"
        manager.createNotificationChannel(NotificationChannel(channel,"Sentia refill warnings",NotificationManager.IMPORTANCE_DEFAULT))
        val previous=prefs.getStringSet("sentia_alerts",emptySet()).orEmpty()
        val current=inventory.mapNotNull { d -> d.warning?.let { d.id+":"+it } }.toSet()
        for(d in inventory) {
            val warning=d.warning ?: continue
            if(d.id+":"+warning in previous) continue
            manager.notify("sentia:"+d.id, 2401, Notification.Builder(host,channel)
                .setSmallIcon(android.R.drawable.stat_notify_error)
                .setContentTitle("Sentia · "+d.supplement)
                .setContentText(warning+" · "+fmt(d.remainingMl)+" mL estimated left")
                .setAutoCancel(true).build())
        }
        prefs.edit().putStringSet("sentia_alerts",current).apply()
    }
    private fun fmt(value: Double?) = value?.let { String.format(Locale.getDefault(),"%.1f",it) } ?: "—"
    private fun render() {
        val connected=store.sentiaSession()!=null
        card.visibility=if(enabled.isChecked && connected) View.VISIBLE else View.GONE
        forget.isEnabled=connected
        heading.text="Sentia dosers  " + if(collapsed) "⌄" else "⌃"
        cardState.text=if(lastRead==0L) state.text else {
            val age=(System.currentTimeMillis()-lastRead)/60000
            if(age>=3 || !state.text.toString().startsWith("Connected")) "Last read ${age}m ago · ${state.text}" else "Updated ${age}m ago · read-only"
        }
        val warnings=dosers.count { it.warning!=null }
        summary.text="${dosers.size} configured · $warnings refill warnings"
        rows.visibility=if(collapsed) View.GONE else View.VISIBLE
        rows.removeAllViews()
        val today=LocalDate.now()
        for(d in dosers) {
            val h=history[d.id].orEmpty()
            val todayMl=h.firstOrNull { it.date==today }?.ml
            val line=LinearLayout(host).apply {
                orientation=LinearLayout.VERTICAL
                val p=AwUi.dp(host,10); setPadding(0,p,0,p)
                addView(AwUi.label(host,"${d.supplement} · ${d.tank}",15f,true))
                addView(AwUi.label(host,"${fmt(d.remainingMl)} mL estimated left · ${fmt(d.dailyMl)} mL scheduled",13f))
                val current=if(todayMl==null) "Today: no history record" else "Today: ${fmt(todayMl)} mL reported"
                val age=d.lastStatus?.let { Duration.between(it,Instant.now()).toMinutes() }
                addView(AwUi.label(host,current + (d.daysLeft?.let { " · ~${fmt(it)} days left" } ?: "") + if(!d.active) " · inactive" else "",12f))
                val notices=listOfNotNull(d.warning,SentiaData.variation(h,today),if(age!=null && age>10) "Pump status is ${age}m old" else null)
                if(notices.isNotEmpty()) addView(AwUi.label(host,notices.joinToString(" · "),12f).apply { setTextColor(AwUi.WARNING) })
                addView(AwUi.button(host,"Dosing history").apply { setOnClickListener {
                    val body=if(h.isEmpty()) "No history received yet." else h.take(90).joinToString("\n") { "${it.date}    ${fmt(it.ml)} mL" }
                    val content=ScrollView(host).apply { addView(AwUi.label(host,body,15f).apply {
                        val pad=AwUi.dp(host,16); setPadding(pad,pad,pad,pad)
                    }) }
                    AlertDialog.Builder(host).setTitle(d.supplement+" · reported daily totals")
                        .setView(content).setPositiveButton("Done",null).show()
                } })
            }
            rows.addView(line)
        }
    }
}
