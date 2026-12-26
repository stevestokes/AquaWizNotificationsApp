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
import android.view.Gravity
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt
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
    private var shown = false
    private var aquarium: String? = null
    private var alertsOnly = false
    private var lastRender: String? = null
    private var nextPollAt = 0L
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
    private val connectionLabel = AwUi.label(host,"Not connected",12f).apply { setTextColor(AwUi.MUTED) }
    private val refresh = AwUi.button(host,"Refresh").apply { setOnClickListener {
        if (!busy && System.currentTimeMillis() >= nextPollAt) poll()
    } }
    private val body = LinearLayout(host).apply {
        orientation = LinearLayout.VERTICAL
        val p=dp(16); setPadding(p,dp(8),p,dp(16))
    }
    private val scroll = ScrollView(host).apply {
        isFillViewport = true
        clipToPadding=false
        addView(body,FrameLayout.LayoutParams(-1,-2))
    }
    val page = LinearLayout(host).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(AwUi.HOME_BACKGROUND)
        addView(LinearLayout(host).apply {
            gravity=Gravity.CENTER_VERTICAL
            val pad=dp(16); setPadding(pad,pad,pad,dp(8))
            addView(LinearLayout(host).apply {
                orientation=LinearLayout.VERTICAL
                addView(AwUi.label(host,"Sentia",28f,true))
                addView(connectionLabel)
            },LinearLayout.LayoutParams(0,-2,1f))
            addView(refresh,LinearLayout.LayoutParams(-2,-2))
        })
        addView(scroll,LinearLayout.LayoutParams(-1,0,1f))
    }
    private val connect = AwUi.button(host,"Connect Sentia account",true)
    private val forget = AwUi.button(host,"Disconnect Sentia")
    private val tick = Runnable { poll() }
    fun configure(parent: LinearLayout) {
        parent.addView(enabled); parent.addView(notify); parent.addView(state); parent.addView(connect); parent.addView(forget)
        enabled.setOnCheckedChangeListener { _, on ->
            prefs.edit().putBoolean("enabled",on).apply()
            generation++; pausedForAuth=false; lastRead=0; lastHistory=0; nextPollAt=0; lastRender=null
            handler.removeCallbacks(tick); render(); poll()
        }
        connect.setOnClickListener { signIn() }
        forget.setOnClickListener {
            generation++; store.saveSentiaSession(null); pausedForAuth=false
            dosers=emptyList(); history=emptyMap(); lastRead=0; lastHistory=0; nextPollAt=0; aquarium=null; alertsOnly=false; lastRender=null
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
                if (account.isBlank() || pass.isBlank()) { state.text="Enter email and password."; render(); return@setPositiveButton }
                val g=++generation; busy=true; handler.removeCallbacks(tick); connect.isEnabled=false; state.text="Connecting…"; render()
                thread {
                    val result=runCatching { val s=cloud.login(account,pass); s to cloud.inventory(s) }
                    handler.post {
                        busy=false; connect.isEnabled=true
                        if (g!=generation || host.isDestroyed) { if(!host.isDestroyed) schedule(); return@post }
                        result.onSuccess { (s,inventory) ->
                            store.saveSentiaSession(s.json()); pausedForAuth=false; dosers=inventory; history=emptyMap()
                            lastRead=System.currentTimeMillis(); lastHistory=0; aquarium=null; alertsOnly=false; nextPollAt=0; lastRender=null
                            state.text="Connected; read-only"
                            prefs.edit().remove("sentia_alerts").apply()
                            enabled.isChecked=true; render()
                        }.onFailure { state.text=message(it) }
                        render(); poll()
                    }
                }
            }.show()
    }
    private fun message(e: Throwable) = (e as? SentiaError)?.message ?: "Unable to reach Sentia. Try again."
    fun onShown() { shown=true; render() }
    fun onHidden() { shown=false }
    fun resume() { foreground=true; render(); poll() }
    fun pause() { foreground=false; handler.removeCallbacks(tick) }
    private fun schedule(delay: Long=60000L) {
        handler.removeCallbacks(tick)
        if(foreground && enabled.isChecked && !pausedForAuth && store.sentiaSession()!=null) {
            val remaining=(nextPollAt-System.currentTimeMillis()).coerceAtLeast(0L)
            handler.postDelayed(tick,maxOf(delay,remaining))
        }
    }
    private fun poll() {
        handler.removeCallbacks(tick)
        if (!foreground || !enabled.isChecked || pausedForAuth || busy) return
        if (System.currentTimeMillis()<nextPollAt) { schedule(0); return }
        val session=SentiaSession.read(store.sentiaSession()) ?: return
        val g=generation; busy=true; render()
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
                nextPollAt=if(delay>60000L) System.currentTimeMillis()+delay else 0L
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
    private fun dp(n: Int) = AwUi.dp(host,n)
    private fun fmt(value: Double?) = value?.let { String.format(Locale.getDefault(),"%.1f",it) } ?: "—"
    private fun muted(value: String, size: Float=12f) = AwUi.label(host,value,size).apply { setTextColor(AwUi.MUTED) }
    private fun LinearLayout.space(n: Int=8) = addView(View(host),LinearLayout.LayoutParams(1,dp(n)))
    private fun panel(): LinearLayout = LinearLayout(host).apply {
        orientation=LinearLayout.VERTICAL
        background=AwUi.surface(host)
        val p=dp(14); setPadding(p,p,p,p)
    }
    private fun addPanel(parent: LinearLayout, child: View) {
        parent.addView(child,LinearLayout.LayoutParams(-1,-2).apply { bottomMargin=dp(10) })
    }
    private fun metric(title: String, value: String, color: Int=AwUi.INK) = LinearLayout(host).apply {
        orientation=LinearLayout.VERTICAL
        addView(muted(title))
        space(4)
        addView(AwUi.label(host,value,20f,true).apply { setTextColor(color) })
    }
    private fun metricRow(vararg values: View): LinearLayout = LinearLayout(host).apply {
        gravity=Gravity.CENTER_VERTICAL
        values.forEachIndexed { index,v ->
            addView(v,LinearLayout.LayoutParams(0,-2,1f).apply { if(index>0) leftMargin=dp(8) })
        }
    }
    private fun accent(d: SentiaDoser): Int {
        val palette=intArrayOf(0xFF2479D8.toInt(),0xFF008C9A.toInt(),0xFF8D62C9.toInt(),
            0xFFB56B24.toInt(),0xFF388D67.toInt(),0xFFD65A83.toInt(),0xFF6B88B2.toInt())
        return palette[Math.floorMod(d.displayName.lowercase(Locale.ROOT).hashCode(),palette.size)]
    }
    private fun statusAge(d: SentiaDoser): Long? = d.lastStatus?.let { Duration.between(it,Instant.now()).toMinutes() }
    private fun notices(d: SentiaDoser): List<String> = listOfNotNull(d.warning,
        SentiaData.variation(history[d.id].orEmpty(),LocalDate.now()),
        statusAge(d)?.takeIf { it>10 }?.let { "Pump status is ${it}m old" })
    private fun render() {
        val connected=store.sentiaSession()!=null
        forget.isEnabled=connected
        if (!shown) return
        val allowed=enabled.isChecked && connected
        val age=if(lastRead==0L) null else (System.currentTimeMillis()-lastRead).coerceAtLeast(0L)/60000
        connectionLabel.text=when {
            busy -> if(connected) "Refreshing • read-only" else "Connecting…"
            !connected -> state.text
            !enabled.isChecked -> "Monitoring paused"
            age==null -> state.text
            else -> "Updated ${age}m ago · ${state.text}"
        }
        refresh.isEnabled=allowed && !busy && !pausedForAuth && System.currentTimeMillis()>=nextPollAt
        val signature=listOf(allowed,connected,if(dosers.isEmpty() || !allowed || pausedForAuth) busy else false,pausedForAuth,
            if(dosers.isEmpty() || !allowed || pausedForAuth) state.text.toString() else "",dosers.map { it.copy(lastStatus=null) },history,aquarium,alertsOnly,LocalDate.now(),
            dosers.map { notices(it) }).toString()
        if(signature==lastRender) return
        lastRender=signature
        val oldY=scroll.scrollY
        body.removeAllViews()
        if(!allowed || pausedForAuth) {
            addPanel(body,panel().apply {
                addView(AwUi.label(host,when { pausedForAuth -> "Sign in again"; connected -> "Monitoring is paused"; else -> "Connect your dosers" },20f,true))
                space()
                addView(muted(if(connected && !pausedForAuth) "Resume monitoring to see your pumps and their dosing history." else
                    "Use your Sentia account to view reservoirs, schedules and recorded doses. Pump settings stay in the Sentia app.",14f))
                space(14)
                addView(AwUi.button(host,if(connected && !pausedForAuth) "Resume monitoring" else "Connect Sentia",true).apply {
                    isEnabled=!busy
                    setOnClickListener { if(connected && !pausedForAuth) enabled.isChecked=true else signIn() }
                })
            })
            return
        }
        if(dosers.isEmpty()) {
            addPanel(body,panel().apply {
                addView(AwUi.label(host,if(busy) "Loading dosers…" else if(lastRead==0L) "Waiting for Sentia" else "No configured dosers",19f,true))
                space()
                addView(muted(if(lastRead==0L) state.text.toString() else "Configured dosing pumps will appear here.",14f))
            })
            return
        }
        val tanks=dosers.map { it.tank }.distinct()
        if(aquarium !in tanks) aquarium=null
        val selected=dosers.filter { aquarium==null || it.tank==aquarium }
        val warningCount=selected.count { notices(it).isNotEmpty() }
        val lowCount=selected.count { it.warning!=null }
        addPanel(body,panel().apply {
            addView(AwUi.label(host,aquarium ?: if(tanks.size==1) tanks.single() else "All aquariums",19f,true))
            space(10)
            addView(metricRow(metric("Active pumps","${selected.count { it.active }}/${selected.size}"),
                metric("Refill warnings","$lowCount",if(lowCount>0) AwUi.WARNING else AwUi.SUCCESS),
                metric("Needs review","$warningCount",if(warningCount>0) AwUi.WARNING else AwUi.SUCCESS)))
            if(tanks.size>1) {
                space(12)
                addView(AwUi.button(host,"Choose aquarium · "+(aquarium ?: "All")).apply { setOnClickListener {
                    val options=listOf("All aquariums")+tanks
                    AlertDialog.Builder(host).setTitle("Filter aquariums").setSingleChoiceItems(options.toTypedArray(),if(aquarium==null) 0 else tanks.indexOf(aquarium)+1) { dialog,index ->
                        aquarium=if(index==0) null else tanks[index-1]; dialog.dismiss(); render()
                    }.setNegativeButton("Cancel",null).show()
                } })
            }
            space(10)
            addView(metricRow(AwUi.button(host,"All pumps",!alertsOnly).apply { setOnClickListener { alertsOnly=false; render() } },
                AwUi.button(host,"Needs review ($warningCount)",alertsOnly).apply { setOnClickListener { alertsOnly=true; render() } }))
        })
        val visible=selected.filter { !alertsOnly || notices(it).isNotEmpty() }
            .sortedWith(compareBy<SentiaDoser>({ if(it.empty) 0 else if(it.low) 1 else if(it.warning!=null) 2 else if(notices(it).isNotEmpty()) 3 else 4 },{it.tank},{it.position ?: Int.MAX_VALUE},{it.supplement}))
        if(visible.isEmpty()) addPanel(body,panel().apply { addView(AwUi.label(host,"No pumps need attention",15f,true)) })
        visible.groupBy { it.tank }.forEach { (tank,pumps) ->
            if(tanks.size>1 && aquarium==null) {
                body.addView(AwUi.label(host,tank,16f,true)); body.space(8)
            }
            pumps.forEach { d -> addPanel(body,pumpCard(d)) }
        }
        scroll.post { scroll.scrollTo(0,oldY) }
    }
    private fun pumpCard(d: SentiaDoser): View = panel().apply {
        val color=accent(d)
        val warnings=notices(d)
        val today=history[d.id].orEmpty().firstOrNull { it.date==LocalDate.now() }?.ml
        val padding=dp(10); setPadding(padding,padding,padding,padding)
        setOnClickListener { showDetail(d.id) }
        isFocusable=true
        addView(LinearLayout(host).apply {
            orientation=LinearLayout.HORIZONTAL
            gravity=Gravity.CENTER_VERTICAL
            addView(LinearLayout(host).apply {
                orientation=LinearLayout.VERTICAL
                gravity=Gravity.CENTER
                val symbol=d.elementSymbol
                if(symbol!=null) {
                    addView(AwUi.label(host,symbol,54f,true).apply {
                        gravity=Gravity.CENTER
                        setTextColor(color)
                        maxLines=1
                        setAutoSizeTextTypeUniformWithConfiguration(24,54,1,android.util.TypedValue.COMPLEX_UNIT_SP)
                    },LinearLayout.LayoutParams(-1,dp(64)))
                    addView(AwUi.label(host,d.displayName,13f,true).apply { gravity=Gravity.CENTER })
                    d.concentrationLabel?.let { concentration ->
                        addView(muted(concentration,11f).apply { gravity=Gravity.CENTER; contentDescription="$concentration concentration" })
                    }
                } else {
                    addView(AwUi.label(host,d.supplement,16f,true).apply { gravity=Gravity.CENTER })
                }
            },LinearLayout.LayoutParams(0,-2,0.30f).apply { rightMargin=dp(9) })
            addView(LinearLayout(host).apply {
                orientation=LinearLayout.VERTICAL
                val status=when {
                    d.empty -> "Empty"
                    d.low || d.warning!=null -> "Refill"
                    warnings.isNotEmpty() -> "Review"
                    !d.active -> "Inactive"
                    else -> ""
                }
                addView(LinearLayout(host).apply {
                    gravity=Gravity.CENTER_VERTICAL
                    addView(muted("Reservoir · est.",11f),LinearLayout.LayoutParams(0,-2,1f))
                    addView(AwUi.label(host,listOf(status,"›").filter { it.isNotEmpty() }.joinToString("  "),13f,true).apply {
                        setTextColor(if(warnings.isNotEmpty()) AwUi.WARNING else AwUi.MUTED)
                    })
                })
                addView(LinearLayout(host).apply {
                    gravity=Gravity.CENTER_VERTICAL
                    addView(AwUi.label(host,d.remainingMl?.let { fmt(it)+" mL" } ?: "—",17f,true),LinearLayout.LayoutParams(0,-2,1f))
                    addView(muted(d.reservoirFraction?.let { "${(it*100).roundToInt()}%" } ?: "—",12f))
                })
                space(3)
                addView(ReservoirMeter(host,d.reservoirFraction,if(d.warning!=null) AwUi.WARNING else color),LinearLayout.LayoutParams(-1,dp(6)))
                space(3)
                d.daysLeft?.let { days ->
                    addView(AwUi.label(host,"~${fmt(days)} days left",11f).apply {
                        setTextColor(if(d.warning!=null) AwUi.WARNING else AwUi.MUTED)
                    })
                }
                space(7)
                addView(LinearLayout(host).apply {
                    orientation=LinearLayout.HORIZONTAL
                    fun doseCell(label: String,value: String) = LinearLayout(host).apply {
                        orientation=LinearLayout.VERTICAL
                        addView(muted(label,11f))
                        addView(AwUi.label(host,value,16f,true))
                    }
                    addView(doseCell("Daily",d.dailyMl?.let { fmt(it)+" mL" } ?: "—"),LinearLayout.LayoutParams(0,-2,1f).apply { rightMargin=dp(5) })
                    addView(doseCell("Today",today?.let { fmt(it)+" mL" } ?: "—").apply {
                        if(today==null) contentDescription="Today: no reported dosing record"
                    },LinearLayout.LayoutParams(0,-2,1f))
                })
                d.schedules.firstOrNull { it.selected && it.dosesPerDay!=null && it.unitMl!=null && it.dosesPerDay>1 }?.let { schedule ->
                    space(3)
                    addView(muted("${schedule.dosesPerDay} × ${fmt(schedule.unitMl)} mL",11f))
                }
            },LinearLayout.LayoutParams(0,-2,0.70f))
        },LinearLayout.LayoutParams(-1,-2))
    }
    private fun showDetail(id: String) {
        val d=dosers.firstOrNull { it.id==id } ?: return
        val h=history[id].orEmpty()
        val container=LinearLayout(host).apply { orientation=LinearLayout.VERTICAL; val p=dp(14);setPadding(p,p,p,p) }
        if(d.elementSymbol!=null) {
            container.addView(AwUi.label(host,d.elementSymbol!!,54f,true).apply { setTextColor(accent(d)) })
            container.space(3)
            container.addView(AwUi.label(host,d.displayName,17f,true))
            d.concentrationLabel?.let { container.space(3); container.addView(muted("$it concentration",13f)) }
            container.space(6)
        }
        container.addView(muted(d.tank+" · Read-only"))
        container.space(8)
        addPanel(container,panel().apply {
            addView(AwUi.label(host,"Reservoir",17f,true)); space(8)
            addView(metricRow(metric("Estimated remaining",fmt(d.remainingMl)+" mL"),metric("Days to refill",d.daysLeft?.let { "~"+fmt(it) } ?: "—")))
            space(8); addView(ReservoirMeter(host,d.reservoirFraction,if(d.warning!=null) AwUi.WARNING else accent(d)),LinearLayout.LayoutParams(-1,dp(12)))
            space(6); addView(muted("Configured capacity: "+fmt(d.capacityMl)+" mL · Low threshold: "+fmt(d.minimumMl)+" mL"))
            notices(d).forEach { space(6); addView(AwUi.label(host,it,12f,true).apply { setTextColor(AwUi.WARNING) }) }
        })
        addPanel(container,panel().apply {
            addView(AwUi.label(host,"Schedules",17f,true))
            if(d.schedules.isEmpty()) { space(); addView(muted("No schedules reported.")) }
            d.schedules.forEachIndexed { i,s ->
                space(12)
                addView(AwUi.label(host,"Schedule ${i+1} · "+if(s.selected && d.active) "Active" else if(s.selected) "Selected, inactive" else "Inactive",14f,true))
                space(5)
                addView(muted(listOfNotNull(s.dailyMl?.let { fmt(it)+" mL per dosing day" },s.dosesPerDay?.let { "$it doses/day" },s.unitMl?.let { fmt(it)+" mL per dose" }).joinToString(" · ")))
                s.window()?.let { space(4); addView(muted("Configured window: $it")) }
                s.recurrence()?.let { space(4); addView(muted(it)) }
            }
            if(d.lastStatus!=null) { space(10);addView(muted("Pump status: "+d.lastStatus.atZone(java.time.ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("MMM d, h:mm a",Locale.getDefault())))) }
        })
        addPanel(container,panel().apply {
            addView(AwUi.label(host,"Dosing history",17f,true));space(8)
            val rangeBody=LinearLayout(host).apply { orientation=LinearLayout.VERTICAL }
            fun range(days: Int) {
                rangeBody.removeAllViews()
                val today=LocalDate.now()
                val dates=(days-1 downTo 0).map { today.minusDays(it.toLong()) }
                val byDate=h.associate { it.date to it.ml }
                val values=dates.map { byDate[it] }
                val recorded=values.filterNotNull()
                rangeBody.addView(muted("${recorded.size}/$days days reported · "+if(recorded.isEmpty()) "No records" else fmt(recorded.sum())+" mL total"))
                rangeBody.space(8)
                if(recorded.isNotEmpty()) {
                    rangeBody.addView(DoseHistoryChart(host,values,accent(d)),LinearLayout.LayoutParams(-1,dp(112)))
                    rangeBody.addView(metricRow(muted(dates.first().format(DateTimeFormatter.ofPattern("MMM d"))),muted("Today").apply { gravity=Gravity.END }))
                    rangeBody.space(6)
                }
                rangeBody.addView(muted("Missing days are not zero. Today's record may be incomplete."))
                dates.asReversed().forEach { date ->
                    rangeBody.space(8)
                    rangeBody.addView(metricRow(muted(date.format(DateTimeFormatter.ofPattern("EEE, MMM d"))),
                        AwUi.label(host,byDate[date]?.let { fmt(it)+" mL" } ?: "No record",13f,true).apply { gravity=Gravity.END }))
                }
            }
            val week=AwUi.button(host,"7 days",true)
            val month=AwUi.button(host,"30 days")
            fun select(days: Int) { AwUi.styleButton(week,days==7); AwUi.styleButton(month,days==30); range(days) }
            week.setOnClickListener { select(7) }; month.setOnClickListener { select(30) }
            addView(metricRow(week,month))
            space(10); addView(rangeBody); range(7)
        })
        AlertDialog.Builder(host).apply { if(d.elementSymbol==null) setTitle(d.supplement) }
            .setView(ScrollView(host).apply { addView(container) }).setPositiveButton("Done",null).show()
    }
}

private class ReservoirMeter(context: Context, private val fraction: Double?, private val color: Int): View(context) {
    private val p=Paint(Paint.ANTI_ALIAS_FLAG)
    init { contentDescription=fraction?.let { "Estimated reservoir ${(it*100).roundToInt()} percent" } ?: "Reservoir level unavailable" }
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val r=height/2f; p.color=AwUi.GRID
        canvas.drawRoundRect(RectF(0f,0f,width.toFloat(),height.toFloat()),r,r,p)
        fraction?.takeIf { it>0 }?.let {
            p.color=color
            canvas.drawRoundRect(RectF(0f,0f,(width*it).toFloat(),height.toFloat()),r,r,p)
        }
    }
}
private class DoseHistoryChart(context: Context, private val values: List<Double?>, private val color: Int): View(context) {
    private val paint=Paint(Paint.ANTI_ALIAS_FLAG)
    init { contentDescription="Reported daily dosing chart; missing days have no bar." }
    override fun onDraw(canvas: Canvas) {
        val max=values.filterNotNull().maxOrNull()?.coerceAtLeast(0.1) ?: return
        val unit=width.toFloat()/values.size.coerceAtLeast(1)
        val bottom=height.toFloat()-2
        paint.color=AwUi.GRID
        for(i in 0..3) { val y=bottom*i/3; canvas.drawLine(0f,y,width.toFloat(),y,paint) }
        values.forEachIndexed { i,value ->
            val left=i*unit+unit*0.17f
            if(value==null) return@forEachIndexed
            paint.color=color
            val bar=(value/max*bottom).toFloat().coerceAtLeast(2f)
            canvas.drawRoundRect(RectF(left,bottom-bar,left+unit*0.66f,bottom),2f,2f,paint)
        }
    }
}
