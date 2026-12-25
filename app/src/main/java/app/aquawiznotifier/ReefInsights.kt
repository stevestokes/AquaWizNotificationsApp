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
        val ca=last.metric("ca")-typical("ca")
        val mg=last.metric("mg")-typical("mg")
        val alk=last.metric("alk")-typical("alk")
        card("Trident · last daily snapshots","Change vs median · Ca "+ca.f()+" ppm   Mg "+mg.f()+" ppm   Alk "+alk.f()+" dKH\n"+when{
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

private fun Context.reefOn()=getSharedPreferences("reef_options",0).let{it.getBoolean("apex",false)&&it.getBoolean("supabase",false)}
private fun SecureStore.deviceKey()=selectedDevice()?:session()?.devices?.firstOrNull().orEmpty()
private fun Context.book(store:SecureStore)=getSharedPreferences("reef_journal_"+store.deviceKey()+"_"+JSONObject(store.reefSession()?:"{}").optString("ref"),0)
internal class ReefInsights(private val host:Activity,private val store:SecureStore):ScrollView(host){
    private val body=LinearLayout(host).apply{orientation=LinearLayout.VERTICAL;val p=AwUi.dp(host,16);setPadding(p,p,p,p)}
    init{addView(body)}
    private var version=0
    private fun title(t:String){body.addView(AwUi.label(host,t,23f,true))}
    private fun card(name:String,value:String){
        val p=AwUi.dp(host,14)
        val box=LinearLayout(host).apply{
            orientation=LinearLayout.VERTICAL
            background=AwUi.surface(host)
            setPadding(p,p,p,p)
            addView(AwUi.label(host,name,16f,true))
            addView(AwUi.label(host,value,14f).apply{setPadding(0,p/2,0,0)})
        }
        body.addView(box,LinearLayout.LayoutParams(-1,-2).apply{topMargin=p})
    }
    private fun action(t:String,f:()->Unit){body.addView(AwUi.button(host,t).apply{setOnClickListener{f()}})}
    private fun today()=LocalDate.now(ZoneId.of("America/Detroit"))
    fun refresh(){
        val ticket=++version
        body.removeAllViews();title("Reef intelligence")
        if(!host.reefOn()||store.reefSession()==null){card("Connect your reef","Enable Apex and Supabase in Config and sign in.");return}
        val prefs=host.book(store)
        val log=JSONObject(prefs.getString("log","{}")!!)
        action("Log tests or maintenance"){entry(log)}
        action("Refresh"){refresh()}
        val loading=AwUi.label(host,"Checking equipment…",14f)
        body.addView(loading)
        thread{
            val result=runCatching{
                val report=ReefReader.withReader(store){api,token->api.report(token)}
                val serial=store.deviceKey()
                report to reefSignals(report,log,store.measurementHistory().filter{it.first.equals(serial,true)}.map{it.second},today())
            }
            host.runOnUiThread{
                if(ticket!=version||host.isDestroyed||!host.reefOn()||prefs!=host.book(store))return@runOnUiThread
                body.removeView(loading)
                result.onSuccess{(report,cards)->
                    val check=report.optJSONObject("check")?:JSONObject()
                    val at=runCatching{Instant.parse(check.getString("at"))}.getOrNull()
                    val old=at==null||at.isBefore(Instant.now().minusSeconds(720))
                    val incidents=report.rows("incidents")
                    val active=incidents.filter{it.isNull("closed_at")}
                    card(if(old)"Monitor overdue" else "Equipment · "+active.size+" open",listOfNotNull(at?.atZone(ZoneId.systemDefault())?.toLocalDateTime()?.toString()?.take(16),check.optString("reactor"),check.optString("power")).joinToString("\n"))
                    fun incident(i:JSONObject){
                        val id=i.getString("id")
                        card((if(i.isNull("closed_at"))"Open" else "Resolved")+" · "+i.optString("opened_at").take(16)+" UTC",i.optString("message"))
                        action(prefs.getString(id,null)?:"Confirm or dismiss"){
                            AlertDialog.Builder(host).setItems(arrayOf("Confirmed","Dismissed","Clear feedback")){_,which->
                                prefs.edit().putString(id,listOf("Confirmed","Dismissed",null)[which]).apply();refresh()
                            }.show()
                        }
                    }
                    active.forEach(::incident)
                    cards.forEach{card(it.first,it.second)}
                    val past=incidents.filterNot{it.isNull("closed_at")}
                    val confirmed=past.filter{prefs.getString(it.getString("id"),null)=="Confirmed"}
                    val patterns=confirmed.flatMap{event->
                        val day=Instant.parse(event.getString("opened_at")).atZone(ZoneId.of("America/Detroit")).toLocalDate()
                        (1L..3L).mapNotNull{log.optJSONObject(day.minusDays(it).toString())?.optString("Note")?.lowercase()?.trim()?.takeIf{it.isNotEmpty()}}
                    }.groupingBy{it}.eachCount().filterValues{it>=2}
                    patterns.forEach{(note,count)->card("Repeated observation",note+" · "+count+" matches in the three days before confirmed incidents. Check for coincidence.")}
                    if(past.isNotEmpty()){
                        card("Recent incidents","Confirmed "+past.count{prefs.getString(it.getString("id"),null)=="Confirmed"}+" · dismissed "+past.count{prefs.getString(it.getString("id"),null)=="Dismissed"})
                        past.take(8).forEach(::incident)
                    }
                }.onFailure{card("Report unavailable","Check connection and project migration. No current assessment.")}
            }
        }
    }
    private fun entry(log:JSONObject){
        val form=LinearLayout(host).apply{orientation=LinearLayout.VERTICAL}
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
            dialog.dismiss();refresh()
        }
    }
}
internal fun checkReefAlerts(context:Context,store:SecureStore){
    if(!context.reefOn()||store.reefSession()==null)return
    val prefs=context.book(store)
    val report=ReefReader.withReader(store){api,token->api.report(token)}
    if(!context.reefOn()||prefs!=context.book(store))return
    val manager=context.getSystemService(NotificationManager::class.java)?:return
    if(!manager.areNotificationsEnabled())return
    val channel="reef_equipment"
    manager.createNotificationChannel(NotificationChannel(channel,"Reef equipment",NotificationManager.IMPORTANCE_HIGH))
    if(manager.getNotificationChannel(channel)?.importance==0)return
    for(i in report.rows("incidents")){
        val id=i.getString("id")
        if(!i.isNull("closed_at")||prefs.contains("sent"+id)||prefs.contains(id))continue
        val msg=i.getString("message")
        manager.notify(id,501,Notification.Builder(context,channel).setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle("AquaWiz · Check reef").setContentText(msg).setStyle(Notification.BigTextStyle().bigText(msg)).setAutoCancel(true).build())
        prefs.edit().putBoolean("sent"+id,true).apply()
    }
}
