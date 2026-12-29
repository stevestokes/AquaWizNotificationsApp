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
import android.view.MotionEvent
import android.graphics.drawable.GradientDrawable
import android.graphics.DashPathEffect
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
    private var pausedForAuth = prefs.getBoolean("auth_paused",false)
    private var lastRead = 0L
    private var lastHistory = 0L
    private var dosers = emptyList<SentiaDoser>()
    private var history = emptyMap<String,List<SentiaDose>>()
    private var maintenance = emptyList<SentiaMaintenance>()
    private var maintenanceAccount: String? = null
    private fun syncMaintenance(email:String?) {
        if(email!=maintenanceAccount) {
            maintenanceAccount=email
            maintenance=if(email==null) emptyList() else SentiaMaintenanceStore.read(host,email)
        }
    }
    private fun maintenanceFor(id:String,date:LocalDate)=maintenance.firstOrNull { it.pumpId==id && it.date==date }
    private fun actualHistory(id:String)=correctedSentiaHistory(history[id].orEmpty(),maintenance.filter { it.pumpId==id })

    private var shown = false
    private var aquarium: String? = null
    private var alertsOnly = false
    private var trendDays = prefs.getInt("trend_days",7).takeIf { it==7 || it==30 } ?: 7
    private var trendRelative = prefs.getBoolean("trend_relative",false)
    private val trendHidden = mutableSetOf<String>()
    private var trendSelectedDate: LocalDate? = null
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
                addView(AwUi.label(host,"Sentia",26f,true))
                addView(connectionLabel)
            },LinearLayout.LayoutParams(0,-2,1f))
            addView(refresh,LinearLayout.LayoutParams(-2,-2))
        })
        addView(scroll,LinearLayout.LayoutParams(-1,0,1f))
    }
    private val connect = AwUi.button(host,"Connect Sentia account",true)
    private val forget = AwUi.button(host,"Disconnect Sentia")
    private val tick = Runnable { poll() }
    private fun setAuthPause(value: Boolean) {
        pausedForAuth=value
        prefs.edit().putBoolean("auth_paused",value).apply()
    }
    fun configure(parent: LinearLayout) {
        parent.addView(View(host).apply{setBackgroundColor(AwUi.GRID)},AwUi.stacked(host,AwUi.SECTION_GAP,dp(1).coerceAtLeast(1)))
        parent.addView(AwUi.label(host,"Sentia",14f,true),AwUi.stacked(host,AwUi.SECTION_GAP))
        listOf(enabled,notify,state,connect,forget).forEach { parent.addView(it,AwUi.stacked(host)) }
        enabled.setOnCheckedChangeListener { _, on ->
            prefs.edit().putBoolean("enabled",on).apply()
            generation++; setAuthPause(false); lastRead=0; lastHistory=0; nextPollAt=0; lastRender=null
            handler.removeCallbacks(tick); render(); poll()
        }
        connect.setOnClickListener { signIn() }
        forget.setOnClickListener {
            generation++; store.saveSentiaSession(null); syncMaintenance(null); setAuthPause(false)
            dosers=emptyList(); history=emptyMap(); lastRead=0; lastHistory=0; nextPollAt=0; aquarium=null; alertsOnly=false; trendHidden.clear(); trendSelectedDate=null; lastRender=null
            prefs.edit().remove("sentia_alerts").apply()
            handler.removeCallbacks(tick); state.text="Not connected"; render()
        }
        state.text = if(pausedForAuth) "Sentia sign-in required." else if (store.sentiaSession()!=null) "Connected; read-only" else "Not connected"
        render()
    }
    private fun field(hintText: String, type: Int) = EditText(host).apply {
        hint=hintText; contentDescription=hintText; inputType=type; setSingleLine(); isSaveEnabled=false
    }
    private fun signIn() {
        if (busy) return
        val email=field("Sentia email",InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS).apply {
            setText(SentiaSession.read(store.sentiaSession())?.email.orEmpty())
        }
        val password=field("Sentia password",InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        val fields=LinearLayout(host).apply { orientation=LinearLayout.VERTICAL; addView(email); addView(password) }
        AlertDialog.Builder(host).setTitle("Connect Sentia (read-only)").setView(fields)
            .setMessage("Sign-in is saved encrypted on this device to recover an expired session. Disconnect to remove it. No pump settings are changed.")
            .setNegativeButton("Cancel",null).setPositiveButton("Connect") { _, _ ->
                val account=email.text.toString().trim(); val pass=password.text.toString()
                password.text.clear()
                if (account.isBlank() || pass.isBlank()) { state.text="Enter email and password."; render(); return@setPositiveButton }
                val savedCredentials=SentiaCredentials.create(account,pass)
                val g=++generation; busy=true; handler.removeCallbacks(tick); connect.isEnabled=false; state.text="Connecting…"; render()
                thread {
                    val result=runCatching { val s=cloud.login(savedCredentials); s to cloud.inventory(s) }
                    handler.post {
                        busy=false; connect.isEnabled=true
                        if (g!=generation || host.isDestroyed) { if(!host.isDestroyed) schedule(); return@post }
                        result.onSuccess { (s,inventory) ->
                            if(runCatching { store.saveSentiaConnection(s.json(),savedCredentials.json()) }.isFailure) {
                                state.text="Unable to save encrypted Sentia sign-in. Try again."
                                render(); return@onSuccess
                            }
                            setAuthPause(false); syncMaintenance(s.email); dosers=inventory; history=emptyMap()
                            lastRead=System.currentTimeMillis(); lastHistory=0; aquarium=null; alertsOnly=false; trendHidden.clear(); trendSelectedDate=null; nextPollAt=0; lastRender=null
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
    fun reloadMaintenance(){ maintenanceAccount=null;lastRender=null;render() }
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
        val rawSession=store.sentiaSession() ?: return
        val session=SentiaSession.read(rawSession) ?: return
        val reader=SentiaReadSession(cloud,session) {
            if(store.sentiaSession()==rawSession) SentiaCredentials.read(store.sentiaCredentials()) else null
        }
        val g=generation; busy=true; render()
        val getHistory=System.currentTimeMillis()-lastHistory>=900000L
        thread {
            val result=runCatching {
                val inventory=reader.read { cloud.inventory(it) }
                val records=mutableMapOf<String,List<SentiaDose>>()
                var historyFailed=false
                if(getHistory) for(d in inventory) {
                    try { records[d.id]=reader.read { cloud.history(it,d.id) } }
                    catch(e: Exception) {
                        if(e is SentiaError && (e.authRejected || (e.code==403 && reader.session.expiredAt()))) throw e
                        historyFailed=true
                        if(e is SentiaError && e.code==429) break
                    }
                }
                Triple(inventory,records,historyFailed)
            }
            handler.post {
                busy=false
                if(g!=generation || host.isDestroyed) { if(!host.isDestroyed) schedule(); return@post }
                var delay=60000L
                // Do not resurrect a connection that was removed or replaced during the request.
                if(store.sentiaSession()!=rawSession) { render(); schedule(); return@post }
                if(reader.session!=session) {
                    val persisted=runCatching { store.replaceSentiaSession(rawSession,reader.session.json()) }
                    if(persisted.getOrDefault(false)!=true) {
                        state.text="Unable to save updated Sentia session."
                        render(); schedule(300000L); return@post
                    }
                }
                result.onSuccess { (inventory,records,historyFailed) ->
                    syncMaintenance(session.email)
                    dosers=inventory; lastRead=System.currentTimeMillis()
                    if(getHistory) {
                        if(historyFailed) delay=300000L
                        history=(history + records).filterKeys { id -> inventory.any { it.id==id } }
                        lastHistory=lastRead
                    }
                    state.text=if(historyFailed) "Connected · some history unavailable" else "Connected; read-only"
                    val warnings=inventory.associate{d->d.id to notices(d).map{if(it.startsWith("Pump status is "))"Pump status is stale" else it}}
                    TankSync.inventory(host,session.email,inventory)
                    TankLog.pumps(host,session.email,inventory,records,warnings)
                    dispatchAlerts(inventory,session.email)
                }.onFailure {
                    state.text=message(it)
                    if (it is SentiaError && (it.authRejected || (it.code==403 && reader.session.expiredAt()))) setAuthPause(true)
                    if (reader.recoveryAttempted || (it is SentiaError && it.code in listOf(403,429))) delay=300000L
                }
                nextPollAt=if(delay>60000L) System.currentTimeMillis()+delay else 0L
                render(); schedule(delay)
            }
        }
    }
    private fun dispatchAlerts(inventory: List<SentiaDoser>,email:String) {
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
            TankLog.record(host,TankLog.sentia(email),TankEvent("sentia-notice:"+d.id+":"+Instant.now(),"Dosing+Alerts","Sentia notification",d.tank+" · "+d.supplement,warning+" · "+fmt(d.remainingMl)+" mL estimated left",Instant.now()))
        }
        prefs.edit().putStringSet("sentia_alerts",current).apply()
    }
    private fun dp(n: Int) = AwUi.dp(host,n)
    private fun fmt(value: Double?) = value?.let { String.format(Locale.getDefault(),"%.1f",it) } ?: "—"
    private fun muted(value: String, size: Float=12f) = AwUi.label(host,value,size).apply { setTextColor(AwUi.MUTED) }
    private fun LinearLayout.space(n: Int=8) = addView(View(host),LinearLayout.LayoutParams(1,dp(n)))
    private fun panel(): LinearLayout = HeroCardLayout(host).apply {
        orientation=LinearLayout.VERTICAL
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
        SentiaData.variation(actualHistory(d.id),LocalDate.now()),
        statusAge(d)?.takeIf { it>10 }?.let { "Pump status is ${it}m old" })
    private fun render() {
        val session=SentiaSession.read(store.sentiaSession())
        syncMaintenance(session?.email)
        val connected=session!=null
        forget.isEnabled=store.hasSentiaConnection()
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
            if(dosers.isEmpty() || !allowed || pausedForAuth) state.text.toString() else "",dosers.map { it.copy(lastStatus=null) },history,maintenance,aquarium,alertsOnly,trendDays,trendRelative,LocalDate.now(),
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
                    "Connect once to save your encrypted sign-in locally and recover expired sessions automatically. Pump settings stay in Sentia.",14f))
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
        addPanel(body,SummaryHero(host).apply{show("Active pumps","${selected.count{it.active}} / ${selected.size}","Needs review",warningCount.toString())})
        addPanel(body,panel().apply {
            addView(AwUi.label(host,aquarium ?: if(tanks.size==1) tanks.single() else "All aquariums",19f,true))
            space(10)
            addView(muted("Refill warnings · $lowCount"))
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
        addPanel(body,trendCard(selected))
        scroll.post { scroll.scrollTo(0,oldY) }
    }
    private fun trendColor(d: SentiaDoser): Int = when(d.elementSymbol) {
        "Co" -> 0xFF2479D8.toInt()
        "Cr" -> 0xFF8D62C9.toInt()
        "Fe" -> 0xFFD65A83.toInt()
        "Mn" -> 0xFF388D67.toInt()
        "Ni" -> 0xFF008C9A.toInt()
        "Se" -> 0xFFB56B24.toInt()
        "V" -> 0xFF6B88B2.toInt()
        "Zn" -> 0xFFB19B16.toInt()
        else -> accent(d)
    }
    private fun trendCard(pumps: List<SentiaDoser>): View = panel().apply {
        addView(AwUi.label(host,"Dosing trends",19f,true))
        space(8)
        addView(metricRow(AwUi.button(host,"7 days",trendDays==7).apply {
            setOnClickListener { trendDays=7; prefs.edit().putInt("trend_days",7).apply(); render() }
        },AwUi.button(host,"30 days",trendDays==30).apply {
            setOnClickListener { trendDays=30; prefs.edit().putInt("trend_days",30).apply(); render() }
        }))
        space(6)
        addView(metricRow(AwUi.button(host,"mL",!trendRelative).apply {
            setOnClickListener { trendRelative=false; prefs.edit().putBoolean("trend_relative",false).apply(); render() }
        },AwUi.button(host,"Relative",trendRelative).apply {
            setOnClickListener { trendRelative=true; prefs.edit().putBoolean("trend_relative",true).apply(); render() }
        }))
        space(6)
        addView(muted(if(trendRelative) "100% = each pump’s highest adjusted daily dose in this range." else "Actual daily volume in mL; maintenance excluded.",11f))
        val today=LocalDate.now()
        val dates=(trendDays-1 downTo 0).map { today.minusDays(it.toLong()) }
        val ordered=pumps.sortedWith(compareBy({it.elementSymbol ?: it.displayName},{it.tank},{it.position ?: Int.MAX_VALUE}))
        val duplicateSymbols=ordered.groupingBy { it.elementSymbol ?: it.displayName }.eachCount()
        val lines=ordered.map { d ->
            val name=d.elementSymbol ?: d.displayName
            val label=if((duplicateSymbols[name] ?: 0)>1) name+" "+(d.concentrationLabel ?: d.tank) else name
            val byDate=actualHistory(d.id).associate { it.date to it.ml }
            SentiaTrendLine(d.id,label,trendColor(d),dates.map { byDate[it] })
        }
        if(lines.isEmpty() || lines.none { line -> line.values.any { it!=null } }) {
            space(12)
            addView(muted("No reported dosing history in this range.",14f))
            return@apply
        }
        trendHidden.retainAll(dosers.map { it.id }.toSet())
        if(lines.all { it.id in trendHidden }) trendHidden.removeAll(lines.map { it.id }.toSet())
        val selected=trendSelectedDate?.takeIf { it in dates } ?: today
        val selectedLabel=AwUi.label(host,"",13f,true)
        var renderLegend: () -> Unit = {}
        val chart=SentiaDosingTrendChart(host,dates,lines.filter { it.id !in trendHidden },trendRelative,dates.indexOf(selected))
        space(8)
        addView(chart,LinearLayout.LayoutParams(-1,dp(222)))
        space(4)
        addView(LinearLayout(host).apply {
            gravity=Gravity.CENTER_VERTICAL
            addView(selectedLabel,LinearLayout.LayoutParams(0,-2,1f))
            addView(AwUi.button(host,"Show all").apply {
                textSize=12f
                setOnClickListener { trendHidden.removeAll(lines.map { it.id }.toSet()); chart.setLines(lines); renderLegend() }
            })
        })
        space(4)
        val chips=linkedMapOf<String,TextView>()
        // A single legend also serves as the selected-day value readout and series filter.
        fun updateLegend() {
            val date=dates[chart.selectedIndex]
            selectedLabel.text=date.format(DateTimeFormatter.ofPattern("EEE, MMM d",Locale.getDefault()))+
                if(date==today) " · partial day" else ""
            for(line in lines) {
                val chip=chips[line.id] ?: continue
                val selectedLine=line.id !in trendHidden
                chip.isSelected=selectedLine
                val value=line.values[chart.selectedIndex]
                chip.text=line.label+"\n"+(value?.let { fmt(it)+" mL" } ?: "—")
                chip.contentDescription=line.label+", "+(value?.let { fmt(it)+" milliliters" } ?: "no record")+
                    if(selectedLine) ", visible, tap to hide" else ", hidden, tap to show"
                chip.setTextColor(if(selectedLine) line.color else AwUi.MUTED)
                chip.background=GradientDrawable().apply {
                    cornerRadius=dp(10).toFloat()
                    setColor(if(selectedLine) (line.color and 0x00FFFFFF) or 0x18000000 else AwUi.SURFACE)
                    setStroke(dp(1),if(selectedLine) line.color else AwUi.BORDER)
                }
            }
        }
        renderLegend={ updateLegend() }
        lines.chunked(4).forEach { group ->
            addView(LinearLayout(host).apply {
                orientation=LinearLayout.HORIZONTAL
                group.forEach { line ->
                    val chip=AwUi.label(host,"",12f,true).apply {
                        gravity=Gravity.CENTER
                        minimumHeight=dp(44)
                        setPadding(dp(3),dp(5),dp(3),dp(5))
                        isFocusable=true
                        setOnClickListener {
                            if(line.id in trendHidden) trendHidden.remove(line.id)
                            else if(lines.count { it.id !in trendHidden }>1) trendHidden.add(line.id)
                            chart.setLines(lines.filter { it.id !in trendHidden })
                            updateLegend()
                        }
                    }
                    chips[line.id]=chip
                    addView(chip,LinearLayout.LayoutParams(0,-2,1f).apply { rightMargin=dp(4) })
                }
                repeat(4-group.size) { addView(View(host),LinearLayout.LayoutParams(0,1,1f)) }
            })
            space(4)
        }
        chart.onDateSelected={ index ->
            trendSelectedDate=dates[index]
            updateLegend()
        }
        updateLegend()
        space(3)
        addView(muted("Tap a day or element. Missing records are gaps, not zero.",11f))
    }
    private fun pumpCard(d: SentiaDoser): View = panel().apply {
        val color=accent(d)
        val warnings=notices(d)
        val today=actualHistory(d.id).firstOrNull { it.date==LocalDate.now() }?.ml
        val adjustment=maintenanceFor(d.id,LocalDate.now())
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
                space(8)
                addView(LinearLayout(host).apply {
                    orientation=LinearLayout.HORIZONTAL
                    gravity=Gravity.BOTTOM
                    fun metricCell(label: String,value: String,valueColor: Int=AwUi.INK) = LinearLayout(host).apply {
                        orientation=LinearLayout.VERTICAL
                        gravity=Gravity.CENTER_HORIZONTAL
                        addView(muted(label,11f).apply { gravity=Gravity.CENTER })
                        space(2)
                        addView(AwUi.label(host,value,17f,true).apply {
                            gravity=Gravity.CENTER
                            setTextColor(valueColor)
                        })
                    }
                    addView(metricCell("Days left",d.daysLeft?.let { "~"+fmt(it) } ?: "—",
                        if(d.warning!=null) AwUi.WARNING else AwUi.INK),LinearLayout.LayoutParams(0,-2,1f))
                    addView(metricCell("Daily mL",fmt(d.dailyMl)),LinearLayout.LayoutParams(0,-2,1f))
                    addView(metricCell(if((adjustment?.excludedMl ?: 0.0)>0) "Actual mL" else "Today mL",fmt(today)).apply {
                        if(today==null) contentDescription="Today: no confirmed dosing record"
                    },LinearLayout.LayoutParams(0,-2,1f))
                })
                if((adjustment?.excludedMl ?: 0.0)>0) {
                    space(4)
                    addView(muted(if(today==null) "Priming correction pending sync" else fmt(adjustment!!.excludedMl)+" mL maintenance excluded",11f))
                }
            },LinearLayout.LayoutParams(0,-2,0.70f))
        },LinearLayout.LayoutParams(-1,-2))
    }
    private fun editMaintenance(d:SentiaDoser,date:LocalDate) {
        val email=SentiaSession.read(store.sentiaSession())?.email ?: return
        val existing=maintenanceFor(d.id,date)
        val raw=history[d.id].orEmpty().firstOrNull { it.date==date }?.ml
        val form=LinearLayout(host).apply {
            orientation=LinearLayout.VERTICAL
            val pad=dp(20); setPadding(pad,dp(10),pad,dp(10))
        }
        form.addView(muted(date.format(DateTimeFormatter.ofPattern("EEE, MMM d, yyyy"))+
            " · Sentia reported "+(raw?.let { fmt(it)+" mL" } ?: "no record"),13f))
        form.space(10)
        form.addView(muted("Enter the total volume for this day that did not enter the aquarium. Include priming or calibration only if counted by Sentia.",13f))
        fun volume(label:String,value:Double?):EditText {
            form.space(10); form.addView(AwUi.label(host,label,13f,true))
            return EditText(host).apply {
                inputType=InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
                hint="0"; setSingleLine(); contentDescription=label
                if(value!=null && value>0) setText(java.math.BigDecimal.valueOf(value).stripTrailingZeros().toPlainString())
                form.addView(this)
            }
        }
        val excluded=volume("Non-tank volume (mL)",existing?.excludedMl)
        val refill=volume("Refilled / prepared volume (mL)",existing?.refillMl)
        form.space(10)
        val note=EditText(host).apply {
            hint="Reason or maintenance note"; setText(existing?.note.orEmpty())
            inputType=InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            setLines(2); contentDescription="Maintenance note"; form.addView(this)
        }
        form.space(8)
        form.addView(muted("Actual = Sentia reported − non-tank volume. Reservoir usage and pump settings are unchanged.",12f))
        fun persist(value:SentiaMaintenance?):Boolean {
            if(SentiaSession.read(store.sentiaSession())?.email!=email) {
                Toast.makeText(host,"Sentia account changed. Reopen the pump.",Toast.LENGTH_LONG).show(); return false
            }
            if(!SentiaMaintenanceStore.save(host,email,d.id,date,value)) {
                Toast.makeText(host,"Unable to save maintenance. Try again.",Toast.LENGTH_LONG).show(); return false
            }
            maintenance=SentiaMaintenanceStore.read(host,email)
            lastRender=null; render(); TankLog.changed?.invoke()
            return true
        }
        val builder=AlertDialog.Builder(host).setTitle(d.displayName+" · maintenance")
            .setView(ScrollView(host).apply { addView(form) })
            .setPositiveButton("Save",null).setNegativeButton("Cancel",null)
        if(existing!=null) builder.setNeutralButton("Remove",null)
        val dialog=builder.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            fun parse(input:EditText):Double? {
                val str=input.text.toString().trim()
                return (if(str.isEmpty()) 0.0 else str.replace(',','.').toDoubleOrNull())
                    ?.takeIf { it.isFinite() && it>=0 } ?: run { input.error="Enter a valid non-negative volume"; null }
            }
            val nonTank=parse(excluded) ?: return@setOnClickListener
            val filled=parse(refill) ?: return@setOnClickListener
            val reason=note.text.toString().trim()
            if(nonTank==0.0 && filled==0.0 && reason.isBlank()) {
                note.error="Enter a volume or note"; return@setOnClickListener
            }
            val entry=SentiaMaintenance(d.id,date,d.supplement,d.tank,nonTank,filled,reason,Instant.now())
            if(persist(entry)) { dialog.dismiss(); showDetail(d.id) }
        }
        if(existing!=null) dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            AlertDialog.Builder(host).setTitle("Remove maintenance entry?")
                .setMessage("The original Sentia dose will be shown again.")
                .setNegativeButton("Cancel",null).setPositiveButton("Remove") { _,_ ->
                    if(persist(null)) { dialog.dismiss(); showDetail(d.id) }
                }.show()
        }
    }
    private fun showDetail(id: String) {
        val d=dosers.firstOrNull { it.id==id } ?: return
        val h=actualHistory(id)
        lateinit var detailDialog: AlertDialog
        fun edit(date:LocalDate) { detailDialog.dismiss(); editMaintenance(d,date) }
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
            val date=LocalDate.now()
            val m=maintenanceFor(id,date)
            val raw=history[id].orEmpty().firstOrNull { it.date==date }?.ml
            val actual=h.firstOrNull { it.date==date }?.ml
            addView(AwUi.label(host,"Today's dosing",17f,true)); space(8)
            addView(metricRow(metric("Sentia reported",fmt(raw)+" mL"),metric("Actual to tank",fmt(actual)+" mL")))
            if(m!=null) {
                space(8)
                addView(muted(listOfNotNull(m.excludedMl.takeIf { it>0 }?.let { fmt(it)+" mL excluded" },
                    m.refillMl.takeIf { it>0 }?.let { fmt(it)+" mL refill" },
                    m.note.takeIf { it.isNotBlank() }).joinToString(" · "),13f))
                if(raw==null || actual==null) { space(4); addView(muted("Awaiting Sentia history sync.")) }
            }
            space(10)
            addView(AwUi.button(host,if(m==null) "Log maintenance / adjust dose" else "Edit maintenance / correction",true).apply {
                setOnClickListener { edit(date) }
            })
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
                rangeBody.addView(muted("Adjusted totals. Tap a date to log maintenance. Missing days are not zero."))
                dates.asReversed().forEach { date ->
                    rangeBody.space(8)
                    val m=maintenanceFor(id,date)
                    rangeBody.addView(metricRow(muted(date.format(DateTimeFormatter.ofPattern("EEE, MMM d"))+
                        if(m!=null) " · adjusted" else ""),
                        AwUi.label(host,(byDate[date]?.let { fmt(it)+" mL" } ?: "No record")+"  ›",13f,true).apply { gravity=Gravity.END }).apply {
                            setOnClickListener { edit(date) }; isFocusable=true
                        })
                }
            }
            val week=AwUi.button(host,"7 days",true)
            val month=AwUi.button(host,"30 days")
            fun select(days: Int) { AwUi.styleButton(week,days==7); AwUi.styleButton(month,days==30); range(days) }
            week.setOnClickListener { select(7) }; month.setOnClickListener { select(30) }
            addView(metricRow(week,month))
            space(10); addView(rangeBody); range(7)
        })
        detailDialog=AlertDialog.Builder(host).apply { if(d.elementSymbol==null) setTitle(d.supplement) }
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

internal data class SentiaTrendLine(val id: String,val label: String,val color: Int,val values: List<Double?>) {
    fun plotted(relative: Boolean): List<Double?> {
        if(!relative) return values
        val peak=values.filterNotNull().maxOrNull() ?: return values
        return values.map { value -> value?.let { if(peak>0) it/peak*100 else 0.0 } }
    }
}

private class SentiaDosingTrendChart(
    context: Context, private val dates: List<LocalDate>, initialLines: List<SentiaTrendLine>,
    private val relative: Boolean, initialSelection: Int
) : View(context) {
    private val paint=Paint(Paint.ANTI_ALIAS_FLAG)
    private var lines=initialLines
    var selectedIndex=initialSelection.coerceIn(0,dates.lastIndex)
        private set
    var onDateSelected: ((Int)->Unit)? = null
    private val density=resources.displayMetrics.density
    private val labelSize=11f*resources.displayMetrics.scaledDensity
    private val dateFormat=DateTimeFormatter.ofPattern("MMM d",Locale.getDefault())
    private var leftEdge=0f
    private var rightEdge=0f
    init {
        isClickable=true
        isFocusable=true
        contentDescription="Dosing trend chart. Tap a date to see reported values."
    }
    fun setLines(newLines: List<SentiaTrendLine>) { lines=newLines; invalidate() }
    private fun axis(value: Double): String = if(relative) "${value.roundToInt()}%" else
        java.text.DecimalFormat("0.##",java.text.DecimalFormatSymbols.getInstance(Locale.getDefault())).format(value)
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val transformed=lines.map { it to it.plotted(relative) }
        val available=transformed.flatMap { it.second }.filterNotNull()
        val peak=available.maxOrNull() ?: 0.0
        val scale=if(relative) 100.0 else {
            val safe=peak.coerceAtLeast(0.1)
            val step=Math.pow(10.0,kotlin.math.floor(kotlin.math.log10(safe)))/2
            (kotlin.math.ceil(safe/step)*step).coerceAtLeast(0.1)
        }
        paint.textSize=labelSize
        paint.style=Paint.Style.FILL
        leftEdge=paint.measureText(axis(scale))+10*density
        rightEdge=width-7*density
        val top=9*density
        val bottom=height-labelSize-13*density
        if(rightEdge<=leftEdge || bottom<=top) return
        fun x(i: Int)=leftEdge+(rightEdge-leftEdge)*i/(dates.size-1).coerceAtLeast(1)
        fun y(v: Double)=bottom-((v/scale).coerceIn(0.0,1.0)*(bottom-top)).toFloat()
        for(i in 0..3) {
            val v=scale*i/3
            val pos=y(v)
            paint.style=Paint.Style.STROKE; paint.strokeWidth=density; paint.color=AwUi.GRID
            canvas.drawLine(leftEdge,pos,rightEdge,pos,paint)
            paint.style=Paint.Style.FILL; paint.color=AwUi.MUTED; paint.textAlign=Paint.Align.RIGHT
            canvas.drawText(axis(v),leftEdge-5*density,pos+labelSize*0.35f,paint)
        }
        paint.style=Paint.Style.FILL
        paint.color=AwUi.MUTED
        paint.textAlign=Paint.Align.LEFT
        canvas.drawText(dates.first().format(dateFormat),leftEdge,bottom+labelSize+6*density,paint)
        paint.textAlign=Paint.Align.CENTER
        if(dates.size>4) {
            val mid=dates.size/2
            canvas.drawText(dates[mid].format(dateFormat),x(mid),bottom+labelSize+6*density,paint)
        }
        paint.textAlign=Paint.Align.RIGHT
        canvas.drawText("Today",rightEdge,bottom+labelSize+6*density,paint)
        // A single cursor highlights the corresponding raw values in the legend.
        paint.style=Paint.Style.STROKE
        paint.color=AwUi.MUTED
        paint.strokeWidth=density
        paint.pathEffect=DashPathEffect(floatArrayOf(3*density,3*density),0f)
        canvas.drawLine(x(selectedIndex),top,x(selectedIndex),bottom,paint)
        paint.pathEffect=null
        if(available.isEmpty()) {
            paint.style=Paint.Style.FILL; paint.textAlign=Paint.Align.CENTER; paint.color=AwUi.MUTED
            canvas.drawText("No records for visible pumps",(leftEdge+rightEdge)/2,(top+bottom)/2,paint)
            return
        }
        transformed.forEach { (line,values) ->
            paint.color=line.color
            paint.strokeWidth=1.8f*density
            paint.strokeCap=Paint.Cap.ROUND
            paint.style=Paint.Style.STROKE
            // Leave true gaps wherever the vendor returned no record.
            for(i in 1 until values.size) {
                val previous=values[i-1]; val current=values[i]
                if(previous!=null && current!=null) {
                    if(i==values.lastIndex) paint.pathEffect=DashPathEffect(floatArrayOf(4*density,4*density),0f)
                    canvas.drawLine(x(i-1),y(previous),x(i),y(current),paint)
                    paint.pathEffect=null
                }
            }
            values.forEachIndexed { i,value ->
                if(value==null) return@forEachIndexed
                val isolated=(i==0 || values[i-1]==null) && (i==values.lastIndex || values[i+1]==null)
                if(dates.size<=7 || i==selectedIndex || isolated) {
                    paint.style=if(i==values.lastIndex) Paint.Style.STROKE else Paint.Style.FILL
                    paint.strokeWidth=1.5f*density
                    canvas.drawCircle(x(i),y(value),if(i==selectedIndex) 3.5f*density else 2.0f*density,paint)
                }
            }
        }
        paint.style=Paint.Style.FILL
    }
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when(event.actionMasked) {
            MotionEvent.ACTION_DOWN -> return true
            MotionEvent.ACTION_UP -> {
                if(rightEdge>leftEdge) {
                    selectedIndex=(((event.x-leftEdge)/(rightEdge-leftEdge))*(dates.size-1)).roundToInt().coerceIn(0,dates.lastIndex)
                    onDateSelected?.invoke(selectedIndex)
                    contentDescription="Dosing trend chart. Selected "+dates[selectedIndex].format(dateFormat)
                    invalidate()
                }
                performClick()
                return true
            }
            MotionEvent.ACTION_CANCEL -> return true
        }
        return true
    }
    override fun performClick(): Boolean { super.performClick(); return true }
}

