package app.aquawiznotifier

import android.app.*
import android.content.Context
import android.widget.*
import java.time.*
import java.util.Locale
import kotlin.concurrent.thread
import kotlin.math.abs
import org.json.JSONObject

internal fun JSONObject.rows(key:String) = optJSONArray(key)?.let { a ->
    List(a.length()){a.getJSONObject(it)}
}.orEmpty()
private fun Double.f() = if(isFinite()) "%.2f".format(Locale.US,this) else "—"
private fun List<Double>.median():Double = filter { it.isFinite() }.sorted().let {
    if(it.isEmpty()) Double.NaN else (it[it.size/2]+it[(it.size-1)/2])/2
}
internal fun reefSignals(report:JSONObject, log:JSONObject, history:List<Measurement>, today:LocalDate):List<Pair<String,String>> {
    val cards=mutableListOf<Pair<String,String>>()
    fun card(name:String,detail:String){cards.add(name to detail)}
    val days=report.rows("days").filter{it.optInt("samples")>=1320 && it.getString("d")<today.toString()}
    val base=days.drop(1).take(14)
    fun JSONObject.metric(k:String)=optDouble(k,Double.NaN)
    fun typical(k:String)=base.map{it.metric(k)}.median()
    val last=days.firstOrNull()
    val journal=log.keys().asSequence().filter{it.length==10}.sortedDescending().toList()
    fun tests(k:String):List<Pair<String,Double>> {
        val entries=mutableMapOf<String,Double>()
        report.rows("tests").filter{it.optString("analyte").equals(k,true)}.forEach{
            entries.putIfAbsent(Instant.parse(it.getString("at_time")).atZone(ZoneId.of("America/Detroit")).toLocalDate().toString(),it.metric("reading"))
        }
        journal.forEach{d->log.getJSONObject(d).metric(k).takeIf{it.isFinite()}?.let{entries[d]=it}}
        return entries.toList().sortedByDescending{it.first}
    }
    val no=tests("NO3");val po=tests("PO4")
    fun show(x:List<Pair<String,Double>>) = x.take(2).joinToString("  ·  "){it.first+"  "+it.second}.ifEmpty{"No tests"}
    val depleted=po.size>=2 && po[0].second<po[1].second*.5 && LocalDate.parse(po.first().first)>=today.minusDays(8)
    val events=report.rows("changes")
    val suspect=events.filter{abs(it.metric("alk_dkh")-it.metric("prev"))>=.75}
    val paired=history.sortedByDescending{it.measuredAt}.filter{it.trident?.alk!=null}.distinctBy{it.trident?.at}.take(30)
    fun gap(x:Measurement)=x.kh-x.trident!!.alk!!
    val offset=paired.drop(1).map(::gap).median()
    val disagreement=paired.size>=5 && abs(gap(paired.first())-offset)>.45
    val stale=events.firstOrNull()?.let{Instant.parse(it.getString("at_time")).isBefore(Instant.now().minusSeconds(43200))}?:true
    card("Reading quality",listOfNotNull(
        listOf("Alk","Ca","Mg").mapNotNull { k ->
            val flag=report.optJSONObject("fusion")?.optJSONObject("flags")?.optJSONObject(k)?.optString("flag")
            if(flag=="offset"||flag=="drift")"$k · manual vs Trident $flag. Retest before adjusting." else null
        }.joinToString("\n").takeIf{it.isNotBlank()},
        if(stale)"No observed Trident alk change in 12 h. Verify test times." else null,
        suspect.firstOrNull()?.let{"Verify swing "+it.optString("prev")+" → "+it.optString("alk_dkh")+" dKH · "+it.optString("at_time").take(16)+" UTC"},
        if(disagreement)"AquaWiz and Trident differ from their usual offset. Retest." else null,
        "Paired snapshots "+paired.size+" · typical AW minus Trident "+offset.f()+" dKH",
        "Manual Ca  "+show(tests("Ca"))+"\nManual alk  "+show(tests("Alk"))+"\nManual Mg  "+show(tests("Mg"))
    ).joinToString("\n"))
    val zone=ZoneId.of("America/Detroit")
    val aw=history.groupBy{it.measuredAt.atZone(zone).toLocalDate()}.mapValues{it.value.maxByOrNull{m->m.measuredAt}!!}
    val demands=tests("Supply").mapNotNull{(date,supply)->
        val d=LocalDate.parse(date)
        if(d>=today)return@mapNotNull null
        val end=aw[d]?:return@mapNotNull null
        val start=aw[d.minusDays(1)]?:return@mapNotNull null
        if(Duration.between(start.measuredAt,end.measuredAt).toMinutes() !in 1380..1500)return@mapNotNull null
        d to supply+start.kh-end.kh
    }
    val recent=demands.firstOrNull()
    fun baseline(n:Long)=demands.drop(1).filter{it.first>=today.minusDays(n+1)}.map{it.second}.takeIf{it.size>=4}?.median()?:Double.NaN
    val ref=baseline(14)
    val pct=if(recent!=null && recent.first==today.minusDays(1) && ref>.1)100*(recent.second/ref-1) else Double.NaN
    card("Alkalinity demand", (recent?.let{it.first.toString()+" · "+it.second.f()+" dKH/day"}?:"Log total delivered dKH for completed days with matched AquaWiz readings.")+
        "\n7 / 14 / 30 day medians   "+listOf(7L,14L,30L).joinToString("  /  "){baseline(it).f()}+
        "\n"+if(pct.isFinite())pct.f()+"% vs 14 days"+(if(abs(pct)>=15)" · Verify delivery and retest." else "") else "Learning · needs four prior days")
    val swing=last?.let{it.metric("high")-it.metric("low")}?:Double.NaN
    val normal=base.map{it.metric("high")-it.metric("low")}.median()
    val weak=base.size>=3 && swing<normal*.8
    val risk=listOfNotNull(if(pct<=-15)"Lower demand" else null,if(weak)"Narrower pH swing" else null,if(depleted)"Phosphate decline" else null)
    card("Daily review · "+today,when{
        risk.size>=2->risk.joinToString(" + ")+". Inspect corals, verify supply and retest nutrients."
        risk.isNotEmpty()->risk.first()+". Verify with a fresh test."
        else->"No combined warning in available signals. "+base.size+" reference days."
    })
    card("Nutrients · ppm","NO₃  "+show(no)+"\nPO₄  "+show(po)+"\n"+when{
        depleted && no.size>=2 && no[0].second>=no[1].second->"Possible phosphate limitation. Check export and retest."
        depleted->"Rapid phosphate decline. Verify GFO changes."
        listOf(no,po).any{it.isEmpty()||LocalDate.parse(it.first().first)<today.minusDays(7)}->"Weekly test due"
        else->"Latest weekly results available"
    })
    if(last!=null){
        val shift=last.metric("mean")-typical("mean")
        val night=last.metric("midnight")-last.metric("morning")
        val rise=last.metric("afternoon")-last.metric("morning")
        card("Display pH · "+last.optString("d"),"Range "+last.optString("low")+" – "+last.optString("high")+" · swing "+swing.f()+" vs "+normal.f()+
            "\nOvernight fall "+night.f()+" · daytime rise "+rise.f()+"\nMean shift "+shift.f()+
            (if(shift<-.1)" · Check CO₂ and aeration" else "")+
            (if(night>typical("midnight")-typical("morning")+.08 && last.metric("orp")<typical("orp")-25)" · Check respiration and aeration" else ""))
        val manualKeys=mutableListOf<String>()
        fun change(k:String):Double {
            val values=tests(k).filter{it.first<=today.toString() && it.first>=today.minusDays(90).toString()}
            if(values.isNotEmpty() && values.first().first>=today.minusDays(7).toString()){
                manualKeys.add(k)
                return if(values.size>=4)values.first().second-values.drop(1).take(14).map{it.second}.median() else Double.NaN
            }
            val key=k.lowercase(Locale.US)
            return last.metric(key)-typical(key)
        }
        val ca=change("Ca")
        val mg=change("Mg")
        val alk=change("Alk")
        card("Chemistry · change vs median","Manual within 7 days · "+manualKeys.joinToString().ifEmpty{"none"}+" · Trident fallback for others\nCa "+ca.f()+" ppm   Mg "+mg.f()+" ppm   Alk "+alk.f()+" dKH\n"+when{
            ca< -10 && mg< -25 && alk< -.3 && last.metric("salt")<typical("salt")-.5->"Check dilution and verify salinity."
            pct>15 && shift>.06 && ca< -5->"Possible precipitation. Inspect pumps and heaters."
            pct< -15 && ca>5->"Check for reduced calcification or changed dosing."
            abs(mg)>40 || abs(ca)>25->"Verify test and dosing history."
            else->"Compare against additions before interpreting consumption."
        })
    }
    journal.take(30).forEach{d->
        val note=log.getJSONObject(d).optString("Note")
        if(note.isNotBlank()){
            val i=days.indexOfFirst{it.optString("d")==d}
            val delta=if(i>0 && i<days.lastIndex)days[i-1].metric("mean")-days[i+1].metric("mean") else Double.NaN
            card(d+" · "+note,"Mean pH change across event "+delta.f()+" · association only")
        }
    }
    return cards
}

internal fun Context.reefOn()=getSharedPreferences("reef_options",0).let{it.getBoolean("apex",false)&&it.getBoolean("supabase",false)}
internal fun SecureStore.deviceKey()=selectedDevice()?:session()?.devices?.firstOrNull().orEmpty()
internal fun Context.book(store:SecureStore)=getSharedPreferences("reef_journal_"+store.deviceKey()+"_"+JSONObject(store.reefSession()?:"{}").optString("ref"),0)
internal class ReefInsights(private val host:Activity,private val store:SecureStore):ScrollView(host){
    private val body=LinearLayout(host).apply {
        orientation=LinearLayout.VERTICAL
        val p=AwUi.dp(host,16); setPadding(p,p,p,p)
    }
    private data class Dashboard(val report:JSONObject,val cards:List<Pair<String,String>>,val log:JSONObject)
    private var version=0
    private var loading=false
    private var lastFetch=0L
    private var error=false
    private var cache:Dashboard?=null
    private var account:android.content.SharedPreferences?=null
    private var statusLabel:TextView?=null
    private var refreshButton:Button?=null
    private val expanded=mutableSetOf<String>()
    init {
        isFillViewport=true
        setBackgroundColor(AwUi.HOME_BACKGROUND)
        addView(body,FrameLayout.LayoutParams(-1,-2))
    }
    private fun dp(n:Int)=AwUi.dp(host,n)
    private fun today()=LocalDate.now(ZoneId.of("America/Detroit"))
    private fun muted(t:String,size:Float=12f)=AwUi.label(host,t,size).apply { setTextColor(AwUi.MUTED) }
    private fun LinearLayout.space(n:Int=8)=addView(android.view.View(host),LinearLayout.LayoutParams(1,dp(n)))
    private fun panel(padding:Int=14)=LinearLayout(host).apply {
        orientation=LinearLayout.VERTICAL
        background=AwUi.surface(host)
        val p=dp(padding);setPadding(p,p,p,p)
    }
    private fun addCard(parent:LinearLayout,view:android.view.View) {
        parent.addView(view,LinearLayout.LayoutParams(-1,-2).apply{bottomMargin=dp(10)})
    }
    private fun section(title:String) {
        body.space(5)
        body.addView(AwUi.label(host,title,17f,true))
        body.space(8)
    }
    private fun row(vararg items:android.view.View)=LinearLayout(host).apply {
        orientation=LinearLayout.HORIZONTAL
        gravity=android.view.Gravity.CENTER_VERTICAL
        items.forEachIndexed { i,v -> addView(v,LinearLayout.LayoutParams(0,-2,1f).apply { if(i>0)leftMargin=dp(8) }) }
    }
    private fun metric(title:String,value:String,detail:String?=null,color:Int=AwUi.INK)=LinearLayout(host).apply {
        orientation=LinearLayout.VERTICAL
        addView(muted(title,11f))
        space(3)
        addView(AwUi.label(host,value,20f,true).apply{setTextColor(color)})
        if(!detail.isNullOrBlank()){space(2);addView(muted(detail,10f))}
    }
    private fun displayTime(raw:String):String=runCatching {
        Instant.parse(raw).atZone(ZoneId.systemDefault()).format(java.time.format.DateTimeFormatter.ofPattern("MMM d, h:mm a",Locale.getDefault()))
    }.getOrDefault(raw.take(16))
    private fun header(connected:Boolean) {
        body.addView(AwUi.label(host,"Reef Intelligence",28f,true))
        body.space(3)
        statusLabel=muted(when {
            !connected -> "Connect Apex to get started"
            loading -> "Updating reef data…"
            error -> if(cache==null) "Update failed · no current report" else "Update failed · showing last available report"
            lastFetch>0L -> "Updated "+Instant.ofEpochMilli(lastFetch).atZone(ZoneId.systemDefault()).format(java.time.format.DateTimeFormatter.ofPattern("h:mm a",Locale.getDefault()))
            else -> "Equipment and water chemistry"
        })
        body.addView(statusLabel)
        body.space(12)
        if(connected) {
            val logButton=AwUi.button(host,"Log entry",true).apply { setOnClickListener {
                val log=JSONObject(host.book(store).getString("log","{}") ?: "{}");entry(log)
            } }
            refreshButton=AwUi.button(host,"Refresh").apply { isEnabled=!loading;setOnClickListener { refresh(true) } }
            body.addView(row(logButton,refreshButton!!))
            body.space(12)
        }
    }
    private fun fold(key:String,title:String,summary:String?,color:Int=AwUi.BLUE,content:LinearLayout.()->Unit):LinearLayout=panel(12).apply {
        val arrow=AwUi.label(host,"",16f,true).apply {setTextColor(AwUi.MUTED)}
        val details=LinearLayout(host).apply {
            orientation=LinearLayout.VERTICAL
            space(10);content()
        }
        val subtitle=summary?.takeIf { it.isNotBlank() }?.let { muted(it,12f).apply { maxLines=2;ellipsize=android.text.TextUtils.TruncateAt.END } }
        val heading=LinearLayout(host).apply {
            orientation=LinearLayout.HORIZONTAL
            gravity=android.view.Gravity.CENTER_VERTICAL
            addView(android.view.View(host).apply { background=android.graphics.drawable.GradientDrawable().apply{
                shape=android.graphics.drawable.GradientDrawable.OVAL;setColor(color)
            } },LinearLayout.LayoutParams(dp(8),dp(8)).apply { rightMargin=dp(10) })
            addView(LinearLayout(host).apply {
                orientation=LinearLayout.VERTICAL
                addView(AwUi.label(host,title,15f,true))
                subtitle?.let { space(3);addView(it) }
            },LinearLayout.LayoutParams(0,-2,1f))
            addView(arrow)
            minimumHeight=dp(44)
            isFocusable=true
            setOnClickListener {
                if(key in expanded)expanded.remove(key) else expanded.add(key)
                val show=key in expanded
                details.visibility=if(show)android.view.View.VISIBLE else android.view.View.GONE
                subtitle?.visibility=if(show)android.view.View.GONE else android.view.View.VISIBLE
                arrow.text=if(show)"⌃" else "⌄"
                contentDescription=title+if(show)", expanded" else ", collapsed"
            }
        }
        addView(heading);addView(details)
        val show=key in expanded
        details.visibility=if(show)android.view.View.VISIBLE else android.view.View.GONE
        subtitle?.visibility=if(show)android.view.View.GONE else android.view.View.VISIBLE
        arrow.text=if(show)"⌃" else "⌄"
        heading.contentDescription=title+if(show)", expanded" else ", collapsed"
    }
    private fun incident(prefs:android.content.SharedPreferences,i:JSONObject):LinearLayout=panel(12).apply {
        val id=i.getString("id")
        val open=i.isNull("closed_at")
        addView(LinearLayout(host).apply {
            gravity=android.view.Gravity.CENTER_VERTICAL
            addView(AwUi.label(host,if(open)"Open alert" else "Resolved",13f,true).apply {
                setTextColor(if(open)AwUi.WARNING else AwUi.SUCCESS)
            },LinearLayout.LayoutParams(0,-2,1f))
            addView(muted(displayTime(i.optString("opened_at")),11f))
        })
        space(6)
        addView(AwUi.label(host,i.optString("message"),14f))
        space(8)
        val feedback=AwUi.button(host,prefs.getString(id,null)?:"Review alert").apply {
            textSize=12f
            setOnClickListener {
                AlertDialog.Builder(host).setTitle("Alert feedback").setItems(arrayOf("Confirmed","Dismissed","Clear feedback")){_,which->
                    prefs.edit().putString(id,listOf("Confirmed","Dismissed",null)[which]).apply()
                    TankLog.record(host,TankLog.reef(store),TankEvent("feedback:"+id+":"+Instant.now(),"Alerts+Reef+Manual","Alert feedback",listOf("Confirmed","Dismissed","Feedback cleared")[which],i.optString("message"),Instant.now()))
                    render()
                }.show()
            }
        }
        addView(feedback)
    }
    private fun latestTest(report:JSONObject,log:JSONObject,key:String):Pair<String,Double>? {
        val entries=mutableMapOf<String,Double>()
        report.rows("tests").filter{it.optString("analyte").equals(key,true)}.forEach {
            val date=runCatching{Instant.parse(it.getString("at_time")).atZone(ZoneId.of("America/Detroit")).toLocalDate().toString()}.getOrNull()
            val value=it.optDouble("reading",Double.NaN)
            if(date!=null && value.isFinite()) entries.putIfAbsent(date,value)
        }
        log.keys().asSequence().filter{it.length==10}.forEach { date ->
            log.optJSONObject(date)?.optDouble(key,Double.NaN)?.takeIf{it.isFinite()}?.let{entries[date]=it}
        }
        return entries.maxByOrNull { it.key }?.let { it.key to it.value }
    }
    private fun number(n:Double?,digits:Int=1):String=if(n!=null && n.isFinite()) String.format(Locale.getDefault(),"%.${digits}f",n) else "—"
    private fun render() {
        val oldY=scrollY
        body.removeAllViews()
        val connected=host.reefOn()&&store.reefSession()!=null
        header(connected)
        if(!connected) {
            addCard(body,panel().apply {
                addView(AwUi.label(host,"Connect your reef",19f,true));space(8)
                addView(muted("Enable Apex and Supabase in Config, then sign in.",14f))
            })
            return
        }
        val data=cache
        if(data==null) {
            addCard(body,panel().apply {
                addView(AwUi.label(host,if(loading)"Loading reef intelligence…" else "Report unavailable",18f,true))
                space(7);addView(muted(if(loading)"Checking equipment and test history." else "Check your connection and project migration. No current assessment.",13f))
            })
            return
        }
        val report=data.report
        val cards=data.cards
        val log=data.log
        val prefs=host.book(store)
        val check=report.optJSONObject("check")?:JSONObject()
        val at=runCatching{Instant.parse(check.getString("at"))}.getOrNull()
        val overdue=at==null||at.isBefore(Instant.now().minusSeconds(720))
        val incidents=report.rows("incidents")
        val active=incidents.filter{it.isNull("closed_at")}
        val review=cards.firstOrNull { it.first.startsWith("Daily review") }?.second
        val reviewWarning=review!=null && !review.startsWith("No combined warning")
        val status=when {
            active.isNotEmpty()->"Equipment needs attention"
            overdue->"Monitor overdue"
            reviewWarning->"Water chemistry needs review"
            else->"No open equipment alerts"
        }
        val statusColor=if(active.isNotEmpty()||overdue||reviewWarning)AwUi.WARNING else AwUi.SUCCESS
        addCard(body,panel().apply {
            addView(AwUi.label(host,status,18f,true).apply{setTextColor(statusColor)})
            space(12)
            addView(row(metric("Open alerts","${active.size}",color=if(active.isNotEmpty())AwUi.WARNING else AwUi.INK),
                metric("Monitor",if(overdue)"Overdue" else "Current",at?.let { displayTime(it.toString()) },if(overdue)AwUi.WARNING else AwUi.SUCCESS)))
            review?.let { space(12);addView(muted("Daily review",11f));space(3);addView(AwUi.label(host,it,13f).apply { if(reviewWarning)setTextColor(AwUi.WARNING) }) }
        })
        if(active.isNotEmpty()) {
            section("Active alerts")
            active.forEach{addCard(body,incident(prefs,it))}
        }
        section("Water chemistry")
        val last=report.rows("days").firstOrNull{it.optInt("samples")>=1320 && it.optString("d")<today().toString()}
        val day=last?.optString("d")?.takeIf { it.isNotBlank() }
        fun testMetric(label:String,key:String,unit:String,digits:Int):android.view.View {
            val reading=latestTest(report,log,key)
            return metric(label,number(reading?.second,digits),reading?.let{unit+" · "+it.first.takeLast(5)}?:unit)
        }
        fun dailyMetric(label:String,key:String,manual:String,unit:String,digits:Int):android.view.View {
            val reading=latestTest(report,log,manual)
            val v=last?.optDouble(key,Double.NaN)?.takeIf{it.isFinite()}
            val useManual=reading!=null && (v==null || day==null || reading.first>=today().minusDays(7).toString() && reading.first<=today().toString())
            val date=if(useManual)reading?.first else day
            return metric(label,number(if(useManual)reading?.second else v,digits),unit+(if(useManual)" · Manual" else " · Trident")+(date?.let{" · "+it.takeLast(5)}?:""))
        }
        addCard(body,panel().apply {
            addView(row(testMetric("NO₃","NO3","ppm",1),testMetric("PO₄","PO4","ppm",2)))
            space(12)
            addView(row(dailyMetric("Alkalinity","alk","Alk","dKH",2),dailyMetric("Calcium","ca","Ca","ppm",0)))
            space(12)
            val low=last?.optDouble("low",Double.NaN)?.takeIf{it.isFinite()}
            val high=last?.optDouble("high",Double.NaN)?.takeIf{it.isFinite()}
            addView(row(dailyMetric("Magnesium","mg","Mg","ppm",0),
                metric("Display pH",if(low!=null && high!=null)number(low,2)+"–"+number(high,2) else "—",day?.let { "Daily range · "+it.takeLast(5) })))
        })
        section("Manual tests")
        addCard(body,panel().apply{manualPanel(report.optJSONObject("fusion")?:JSONObject())})
        section("Insights")
        val notes=cards.filter{it.first.matches(Regex("""^\d{4}-\d{2}-\d{2}.*"""))}
        val regular=cards.filter{it !in notes && !it.first.startsWith("Daily review")}
        regular.forEach { (name,value)->
            val lines=value.lines().filter{it.isNotBlank()}
            val actionable=lines.firstOrNull { line ->
                listOf("Verify ","Check ","Retest","Inspect ","Possible ","Weekly test due","Rapid ").any { line.contains(it,true) }
            }
            val summary=actionable ?: when {
                name.startsWith("Nutrients")->lines.lastOrNull()
                name.startsWith("Trident")->lines.lastOrNull()
                else->lines.firstOrNull()
            }
            addCard(body,fold("signal:"+name.substringBefore(" · "),name,summary,if(actionable!=null)AwUi.WARNING else AwUi.BLUE) {
                lines.forEachIndexed { i,line ->
                    if(i>0)space(7)
                    addView(AwUi.label(host,line,13f))
                }
            })
        }
        val equipment=listOf(check.optString("reactor"),check.optString("power")).filter{it.isNotBlank()}
        addCard(body,fold("equipment","Equipment status",if(overdue)"Last check overdue" else "Last check "+(at?.let{displayTime(it.toString())}?:"—"),statusColor) {
            equipment.forEachIndexed { i,line -> if(i>0)space(8);addView(AwUi.label(host,line,13f)) }
            if(equipment.isEmpty())addView(muted("No equipment details reported."))
        })
        val past=incidents.filterNot{it.isNull("closed_at")}
        val confirmed=past.filter{prefs.getString(it.getString("id"),null)=="Confirmed"}
        val patterns=confirmed.flatMap{event->
            val day=runCatching{Instant.parse(event.getString("opened_at")).atZone(ZoneId.of("America/Detroit")).toLocalDate()}.getOrNull()
            if(day==null)emptyList() else (1L..3L).mapNotNull{log.optJSONObject(day.minusDays(it).toString())?.optString("Note")?.lowercase()?.trim()?.takeIf{it.isNotEmpty()}}
        }.groupingBy{it}.eachCount().filterValues{it>=2}
        section("Journal & history")
        addCard(body,fold("journal","Recent observations","${notes.size} journal notes") {
            if(notes.isEmpty())addView(muted("No observations recorded."))
            notes.forEachIndexed { i,(name,value)->
                if(i>0)space(10)
                addView(AwUi.label(host,name,13f,true));space(3);addView(muted(value,12f))
            }
            patterns.forEach { (note,count)->
                space(10);addView(AwUi.label(host,"Repeated observation",13f,true))
                addView(muted(note+" · "+count+" matches in the three days before confirmed incidents. Check for coincidence."))
            }
        })
        val dismissed=past.count { prefs.getString(it.getString("id"),null)=="Dismissed" }
        addCard(body,fold("incidents","Resolved alerts","${past.size} recent · ${confirmed.size} confirmed · $dismissed dismissed") {
            if(past.isEmpty())addView(muted("No resolved incidents."))
            past.take(8).forEach{addCard(this,incident(prefs,it))}
        })
        post { scrollTo(0,oldY) }
    }
    fun refresh(force:Boolean=false){
        val connected=host.reefOn()&&store.reefSession()!=null
        if(!connected) {
            version++;loading=false;cache=null;account=null;expanded.clear();error=false;lastFetch=0L;render();return
        }
        val prefs=host.book(store)
        if(account!=prefs) {
            version++;loading=false;cache=null;account=prefs;expanded.clear();error=false;lastFetch=0L;scrollTo(0,0)
        }
        if(loading && !force)return
        if(loading && force){version++;loading=false}
        if(!force && cache!=null && System.currentTimeMillis()-lastFetch<30000L)return
        val ticket=++version
        loading=true
        val log=JSONObject(prefs.getString("log","{}") ?: "{}")
        if(cache==null)render() else {
            statusLabel?.text="Updating reef data…"
            refreshButton?.isEnabled=false
        }
        thread{
            val result=runCatching{
                val report=ReefReader.withReader(store){api,token->api.report(token)}
                val serial=store.deviceKey()
                Dashboard(report,reefSignals(report,log,store.measurementHistory().filter{it.first.equals(serial,true)}.map{it.second},today()),log)
            }
            host.runOnUiThread{
                if(ticket!=version||host.isDestroyed)return@runOnUiThread
                if(!host.reefOn()||prefs!=host.book(store)){loading=false;return@runOnUiThread}
                loading=false;error=result.isFailure;lastFetch=System.currentTimeMillis()
                result.onSuccess{
                    cache=it
                    TankLog.report(host,TankLog.reef(store),it.report)
                    val review=it.cards.firstOrNull{card->card.first.startsWith("Daily review")}
                    if(review!=null) TankLog.record(host,TankLog.reef(store),TankEvent("review:"+today(),"Reef","Reef Intelligence","Daily review",review.second,day=today()))
                }
                render()
            }
        }
    }
    internal fun journalFromHistory(){ entry(JSONObject(host.book(store).getString("log","{}")?:"{}")) }
    private fun entry(log:JSONObject){
        val form=LinearLayout(host).apply{orientation=LinearLayout.VERTICAL;val p=dp(14);setPadding(p,p,p,p)}
        val inputs=listOf("Date","NO3","PO4","Alk","Ca","Mg","Supply","Note").associateWith{k->
            EditText(host).apply{
                hint=when(k){"Date"->"YYYY-MM-DD · Eastern";"Supply"->"Total delivered dKH for day";"Note"->"Maintenance / water change / observation";else->k+if(k=="Alk")" dKH" else " ppm"}
                form.addView(this)
            }
        }
        inputs.getValue("Date").setText(today().toString())
        val dialog=AlertDialog.Builder(host).setTitle("Device journal · blank keeps prior value").setView(ScrollView(host).apply{addView(form)}).setPositiveButton("Save",null).setNegativeButton("Cancel",null).show()
        dialog.getButton(-1).setOnClickListener{
            val date=inputs.getValue("Date")
            val d=runCatching{LocalDate.parse(date.text.toString())}.getOrNull()
            if(d==null||d>today()){date.error="Enter a valid date through today";return@setOnClickListener}
            val row=log.optJSONObject(d.toString())?:JSONObject()
            for((k,v) in inputs){
                val s=v.text.toString().trim()
                if(k=="Date"||s.isEmpty())continue
                if(k=="Note"){row.put(k,s);continue}
                val n=s.toDoubleOrNull()
                if(n==null||!n.isFinite()||n<0){v.error="Enter a nonnegative number";return@setOnClickListener}
                row.put(k,n)
            }
            log.put(d.toString(),row)
            host.book(store).edit().putString("log",log.toString()).apply()
            TankLog.changed?.invoke()
            dialog.dismiss();refresh(true)
        }
    }
}
internal fun criticalReefAlert(rule:String,message:String):Boolean = when {
    rule=="reactor_high_plateau" || rule=="telemetry" -> true
    rule.startsWith("power_deviation.") -> message.startsWith("ReturnW ·") ||
        message.startsWith("Frag-returnW ·") || message.startsWith("CA-CO2W ·")
    rule.isEmpty() -> message.startsWith("Reactor pH sustained high") ||
        message.startsWith("Apex feed missing")
    else -> false
}

internal fun checkReefAlerts(context:Context,store:SecureStore){
    if(!context.reefOn()||store.reefSession()==null)return
    val prefs=context.book(store)
    val report=ReefReader.withReader(store){api,token->api.report(token)}
    if(!context.reefOn()||prefs!=context.book(store))return
    TankLog.report(context,TankLog.reef(store),report)
    val manager=context.getSystemService(NotificationManager::class.java)?:return
    if(!manager.areNotificationsEnabled())return
    val channel="reef_equipment"
    manager.createNotificationChannel(NotificationChannel(channel,"Reef equipment",NotificationManager.IMPORTANCE_HIGH))
    if(manager.getNotificationChannel(channel)?.importance==0)return
    for(i in report.rows("incidents")){
        val id=i.getString("id")
        if(!i.isNull("closed_at")||prefs.contains("sent"+id)||prefs.contains(id))continue
        val msg=i.getString("message")
        val critical=criticalReefAlert(i.optString("rule_name"),msg)
        val icon=if(critical) R.drawable.ic_reef_critical else R.drawable.ic_reef_warning
        val title=if(critical) "🔴 Reef Intelligence · Critical" else "🟡 Reef Intelligence · Warning"
        manager.notify(id,501,Notification.Builder(context,channel)
            .setGroup("app.aquawiznotifier.reef."+id)
            .setSmallIcon(icon)
            .setColor(if(critical) 0xffd32f2f.toInt() else 0xffffc107.toInt())
            .setContentTitle(title).setContentText(msg).setStyle(Notification.BigTextStyle().bigText(msg)).setAutoCancel(true).build())
        TankLog.record(context,TankLog.reef(store),TankEvent("notice:"+id,"Alerts+Reef","Reef notification",if(critical)"Critical · Notification posted" else "Warning · Notification posted",msg,Instant.now()))
        prefs.edit().putBoolean("sent"+id,true).apply()
    }
}

