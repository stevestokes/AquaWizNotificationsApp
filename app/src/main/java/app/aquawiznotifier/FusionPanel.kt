package app.aquawiznotifier

import android.content.Context
import android.graphics.*
import android.view.*
import android.widget.*
import java.time.*
import java.time.format.DateTimeFormatter
import org.json.JSONObject

private val reefZone=ZoneId.of("America/Detroit")
private val clockFmt=DateTimeFormatter.ofPattern("MMM d, HH:mm").withZone(reefZone)
private fun stampOf(s:String)=runCatching{clockFmt.format(Instant.parse(s))}.getOrDefault("—")
private val mint=0xff58e0c3.toInt()
private val sky=0xff95baff.toInt()
private val gold=0xffffce77.toInt()
private val pink=0xffff8994.toInt()
private typealias LineData=List<Pair<Double,Double>>
private class ReefPlot(c:Context,val series:List<LineData>,val ticks:List<String>,
    val lanes:List<List<Int>> = emptyList(),val pick:((Int)->Unit)?=null):View(c){
    var selected=ticks.lastIndex
    val pen=Paint(Paint.ANTI_ALIAS_FLAG)
    val colors=if(AppAppearance.dark)listOf(mint,sky,gold,pink) else listOf(0xff007769.toInt(),0xff196add.toInt(),0xffa45608.toInt(),AwUi.DANGER)
    val all=series.flatten().map{it.second}
    val low=all.minOrNull()?:0.0
    val high=all.maxOrNull()?:0.0
    init {
        contentDescription="Trend from "+ticks.first()+" to "+ticks.last()+". Range "+low+" to "+high
        if(pick!=null)setOnClickListener{pick.invoke(selected)}
    }
    override fun onTouchEvent(e:MotionEvent):Boolean{
        if(pick==null)return false
        if(e.action==MotionEvent.ACTION_UP){
            selected=(((e.x/resources.displayMetrics.density-56)/(width/resources.displayMetrics.density-62))*ticks.size).toInt().coerceIn(ticks.indices)
            invalidate();performClick()
        }
        return true
    }
    override fun onDraw(c:Canvas){
        val density=resources.displayMetrics.density
        c.scale(density,density)
        val w=width/density
        val span=w-62
        val step=span/ticks.size
        fun x(i:Int)=56+step*(i+.5f)
        c.drawRoundRect(0f,0f,w,height/density,14f,14f,pen.apply{color=AwUi.SURFACE})
        pen.textSize=10f
        if(pick!=null)c.drawRoundRect(x(selected)-step/2,5f,x(selected)+step/2,height/density-5,6f,6f,pen.apply{color=0x24287df0})
        pen.color=AwUi.MUTED
        if(all.isEmpty())c.drawText("No measurements in this range",12f,54f,pen)
        else for(i in 0..2){
            val y=18f+40*i
            c.drawLine(56f,y,w-6,y,pen.apply{color=0x334ea8bf})
            c.drawText("%.2f".format(high-(high-low)*i/2),5f,y+3,pen.apply{color=AwUi.MUTED})
        }
        ticks.forEachIndexed{i,s->if(i==0||i==ticks.lastIndex||ticks.size<=7&&step>34||i==ticks.size/2 && ticks.size>3)
            c.drawText(s,(x(i)-pen.measureText(s)/2).coerceIn(4f,w-pen.measureText(s)-4),119f,pen)}
        series.forEachIndexed{i,line->
            pen.color=colors[i];pen.strokeWidth=1.7f
            var prev:PointF?=null
            line.forEach{(f,v)->
                val a=56+span*f.toFloat()
                val b=if(high==low)58f else 98f-80*((v-low)/(high-low)).toFloat()
                if(i<2)prev?.let{if(a-it.x<step*2||lanes.isEmpty())c.drawLine(it.x,it.y,a,b,pen)}
                c.drawCircle(a,b,if(i==2)3.6f else 2f,pen)
                prev=PointF(a,b)
            }
        }
        lanes.forEachIndexed{i,counts->
            val y=140f+i*23
            pen.color=colors[i]
            c.drawText(listOf("Tests","Doses","Manual","Reef")[i],7f,y+3,pen)
            counts.forEachIndexed{j,n->c.drawCircle(x(j),y,if(n==0)1.4f else minOf(step*.45f,3f+n,8f),pen.apply{color=if(n==0)0x406698ab else colors[i]})}
        }
    }
}
private fun LinearLayout.choices(names:List<String>,active:String,change:(String)->Unit){
    val bar=LinearLayout(context)
    names.forEachIndexed{i,k->bar.addView(AwUi.button(context,k,k==active).apply{
        textSize=12f;setPadding(AwUi.dp(context,2),AwUi.dp(context,10),AwUi.dp(context,2),AwUi.dp(context,10))
        minimumHeight=AwUi.dp(context,40)
        setOnClickListener{change(k)}
    },AwUi.equal(context,i))}
    addView(bar,AwUi.stacked(context,AwUi.SECTION_GAP))
}
private fun LinearLayout.line(s:String,strong:Boolean=false){
    addView(AwUi.label(context,s,if(strong)16f else 13f,strong).apply{setPadding(0,AwUi.dp(context,4),0,AwUi.dp(context,4))})
}
internal fun LinearLayout.manualPanel(f:JSONObject,k:String="Alk"){
    removeAllViews()
    val h=f.optJSONObject("health")
    val state=when{
        h==null->"Awaiting collector update"
        h.optString("state")=="login"->"Check sign-in"
        h.optString("state")!="ok"->"Check failed"
        runCatching{Instant.parse(h.getString("success")).isAfter(Instant.now().minusSeconds(2100))}.getOrDefault(false)->"Connected"
        else->"Overdue"
    }
    line("Fusion · "+state,true)
    line(if(h==null)"Last import · "+stampOf(f.optString("imported")) else "Last success · "+stampOf(h.optString("success")))
    if(h!=null && !h.isNull("version")) {
        val v=h.optString("version")
        val apex=if(h.isNull("apex_version"))"" else h.optString("apex_version")
        if(v.isNotBlank())line("Collector · "+v+(if(apex.isNotBlank())" · Apex "+apex else ""))
    }
    choices(listOf("Alk","Ca","Mg","NO3","PO4"),k){manualPanel(f,it)}
    val rows=f.rows("points").filter{it.optString("k")==k}.reversed()
    if(rows.isEmpty()){line("No Fusion tests yet");return}
    val unit=if(k=="Alk")" dKH" else " ppm"
    val latest=rows.last()
    line(k+"   "+latest.optString("v")+unit+"  ·  "+latest.optString("d"),true)
    val times=rows.map{Instant.parse(it.getString("at_time")).toEpochMilli()}
    fun points(key:String)=rows.mapIndexedNotNull{i,r->if(r.isNull(key))null else
        (if(times.last()==times.first())0.5 else .04+.92*(times[i]-times.first())/(times.last()-times.first())) to r.getDouble(key)}
    addView(ReefPlot(context,listOf(points("v"),points("tr")),listOf(rows.first().getString("d"),"",latest.getString("d"))),AwUi.stacked(context,AwUi.CONTROL_GAP,AwUi.dp(context,130)))
    val flag=f.optJSONObject("flags")?.optJSONObject(k)
    if(flag!=null){
        line("Mint · manual    Blue · Trident snapshot ≤15 min before test")
        val msg=when(flag.optString("flag")){
            "drift"->"Possible drift · verify with a repeat test"
            "offset"->"Persistent offset · verify both tests"
            "stable"->"No repeated shift detected"
            "stale"->"Comparison overdue"
            else->"Building baseline"
        }
        line(msg+" · "+flag.optInt("days")+" paired days",true)
    }
    rows.takeLast(4).reversed().forEach{r->
        val kit=if(r.isNull("kit"))"Unknown kit" else r.optString("kit")+(if(r.optString("origin")=="user")" (confirmed)" else "")
        line(stampOf(r.getString("at_time"))+" · "+kit+" · "+r.optString("v")+unit+
            (if(r.isNull("tr"))"" else "\nTrident "+r.optString("tr")+" · manual minus Trident %+.2f".format(r.getDouble("gap"))))
    }
}
internal class ReefViewState(var n:Int=7,var day:LocalDate=LocalDate.now(reefZone),var category:String="All",var expanded:Boolean=false)
internal fun LinearLayout.reefMap(events:List<TankEvent>,history:List<Measurement>,state:ReefViewState,failed:Boolean,amounts:Map<String,Double>,open:(TankEvent)->Unit){
    removeAllViews()
    fun px(v:Int)=AwUi.dp(context,v)
    fun stack()=LinearLayout(context).apply{orientation=LinearLayout.VERTICAL}
    fun LinearLayout.card(pad:Int=14):LinearLayout=HeroCardLayout(context).also{
        it.orientation=LinearLayout.VERTICAL
        it.setPadding(px(pad),px(pad),px(pad),px(pad))
        addView(it,LinearLayout.LayoutParams(-1,-2).apply{topMargin=px(AwUi.SECTION_GAP)})
    }
    fun LinearLayout.txt(value:String,size:Int,color:Int=AwUi.INK,bold:Boolean=false)=AwUi.label(context,value,size.toFloat(),bold).also{
        it.setTextColor(color);it.setPadding(0,px(2),0,px(2));addView(it)
    }
    fun redraw():Unit=reefMap(events,history,state,failed,amounts,open)
    val n=state.n
    val end=LocalDate.now(reefZone)
    val days=(n-1 downTo 0).map{end.minusDays(it.toLong())}
    if(state.day !in days)state.day=days.first()
    val grouped=events.groupBy{it.at?.atZone(reefZone)?.toLocalDate()?:it.date}
    val readings=history.groupBy{it.measuredAt.atZone(reefZone).toLocalDate()}
    txt("Reef timeline",26,bold=true)
    if(failed)txt("Some events could not be loaded",13,AwUi.WARNING)
    choices(listOf("7 days","14 days","30 days"),"$n days"){state.n=it.substringBefore(" ").toInt();redraw()}
    val hero=stack()
    addView(hero)
    val graph=card(12)
    graph.txt("Alkalinity   ·   dKH",16,AwUi.INK,true)
    val legend=LinearLayout(context)
    listOf("● AquaWiz" to if(AppAppearance.dark)mint else 0xff007769.toInt(),"● Trident" to if(AppAppearance.dark)sky else 0xff196add.toInt(),"● Manual" to if(AppAppearance.dark)gold else 0xffa45608.toInt()).forEach{(name,color)->
        legend.addView(AwUi.label(context,name,12f,true).apply{setTextColor(color)},LinearLayout.LayoutParams(0,-2,1f))}
    graph.addView(legend,AwUi.stacked(context))
    fun trace(value:(Measurement)->Double?)=days.mapIndexedNotNull{i,d->
        readings[d]?.sortedBy{it.measuredAt}?.mapNotNull(value)?.lastOrNull()?.let{(i+.5)/n to it}}
    val categories=listOf("Readings","Dosing","Manual","Reef")
    fun matches(e:TankEvent,k:String)=k=="All"||k in e.type.split("+")||k=="Reef"&&"Alerts" in e.type
    val lanes=categories.map{k->days.map{d->grouped[d].orEmpty().count{matches(it,k)}}}
    val details=stack()
    val manual=days.flatMapIndexed{i,d->grouped[d].orEmpty().filter{it.key.startsWith("test:Alk:")}.sortedBy{it.at}.mapNotNull{e->e.title.substringAfterLast(" ").toDoubleOrNull()?.let{(i+.5)/n to it}}}
    val aw=trace{it.kh}
    val tr=trace{it.trident?.alk}
    fun select(i:Int){
        if(state.day!=days[i])state.expanded=false
        state.day=days[i]
        hero.removeAllViews();details.removeAllViews()
        val items=grouped[state.day].orEmpty().sortedByDescending{it.at}
        val title=state.day.format(DateTimeFormatter.ofPattern("EEE, MMM d"))
        fun reading(data:LineData)=data.lastOrNull{(it.first*n).toInt()==i}?.second?.let{"%.2f".format(it)}?:"—"
        hero.addView(SummaryHero(context).apply{show("AquaWiz · dKH",reading(aw),"Trident · dKH",reading(tr))},
            LinearLayout.LayoutParams(-1,-2).apply{topMargin=px(AwUi.SECTION_GAP)})
        hero.txt("$title   ·   ${items.size} events   ·   Manual "+reading(manual)+" dKH",13,AwUi.MUTED).apply{setPadding(0,px(AwUi.CONTROL_GAP),0,0)}
        val mix=details.card()
        mix.txt("Activity  ·  "+title,17,bold=true)
        val values=lanes.map{it[i]}
        val paints=listOf(AwUi.BLUE,AwUi.SUCCESS,AwUi.WARNING,AwUi.DANGER)
        categories.forEachIndexed{j,k->
            val bar=LinearLayout(context).apply{gravity=Gravity.CENTER_VERTICAL}
            bar.addView(AwUi.label(context,k,13f,state.category==k),px(78),-2)
            val track=LinearLayout(context).apply{background=AwUi.surface(context,AwUi.GRID,5,false)}
            track.weightSum=(values.maxOrNull()?:1).coerceAtLeast(1).toFloat()
            if(values[j]>0)track.addView(View(context).apply{background=AwUi.surface(context,paints[j],5,false)},LinearLayout.LayoutParams(0,-1,values[j].toFloat()))
            bar.addView(track,LinearLayout.LayoutParams(0,px(8),1f))
            bar.addView(AwUi.label(context,values[j].toString(),14f,true).apply{gravity=Gravity.END},px(42),-2)
            bar.setOnClickListener{state.category=if(state.category==k)"All" else k;state.expanded=false;select(i)}
            mix.addView(bar,-1,px(39))
        }
        mix.txt("Tap a bar to filter. Events can have multiple tags.",12,AwUi.MUTED)
        val filtered=items.filter{matches(it,state.category)}
        details.choices(listOf("All","Alerts","Dosing","Manual"),state.category){state.category=it;state.expanded=false;select(i)}
        details.txt(state.category+"  ·  "+filtered.size+" events",16,bold=true).apply{setPadding(0,px(AwUi.SECTION_GAP),0,0)}
        if(filtered.isEmpty())details.txt("No matching events this day.",14,AwUi.MUTED)
        val dosing=state.category=="Dosing"
        val doses=if(dosing)doseLines(filtered,amounts) else emptyList()
        val summarized=doses.flatMap{it.events}.map{it.key}.toSet()
        val remaining=filtered.filterNot{it.key in summarized}
        if(doses.isNotEmpty()){
            val ledger=details.card(pad=12)
            ledger.txt("Daily doses",17,bold=true)
            doses.forEachIndexed{j,dose->
                if(j>0)ledger.addView(View(context).apply{setBackgroundColor(AwUi.GRID)},-1,px(1).coerceAtLeast(1))
                val row=LinearLayout(context).apply{gravity=Gravity.CENTER_VERTICAL;minimumHeight=px(51)}
                val label=stack()
                label.txt(dose.name,15,bold=true)
                if(doses.any{it!==dose && it.name==dose.name && it.source!=dose.source})label.txt(dose.source,11,AwUi.MUTED)
                row.addView(label,LinearLayout.LayoutParams(0,-2,1f))
                row.addView(AwUi.label(context,dose.amount,16f,true).apply{
                    setPadding(px(8),px(6),px(8),px(6))
                    setTextColor(if(AppAppearance.dark)sky else 0xff1258ad.toInt())
                    background=AwUi.surface(context,AwUi.ICON_SURFACE,10,false)
                })
                row.setOnClickListener{
                    val text=dose.events.joinToString("\n\n"){e->
                        (e.at?.let{clockFmt.format(it)+" ET"}?:"Day only")+" · "+e.source+"\n"+
                            (amounts[e.key]?.let{"$it mL · "} ?: "")+e.title+"\n"+e.detail
                    }
                    android.app.AlertDialog.Builder(context).setTitle(dose.name+" · "+dose.amount)
                        .setMessage(text).setPositiveButton("Done",null).show()
                }
                ledger.addView(row,-1,-2)
            }
        }
        if(dosing && remaining.isNotEmpty())details.txt("Other activity",15,bold=true)
        (if(state.expanded)remaining else remaining.take(6)).forEach{event->
            val tile=details.card()
            tile.txt((event.at?.let{a->clockFmt.format(a).takeLast(5)+" ET"}?:"Day only")+"   ·   "+event.source,12,if("Alerts" in event.type)AwUi.DANGER else AwUi.MUTED,true)
            tile.txt(event.title,16,bold=true)
            if(!dosing && event.detail.isNotBlank())tile.txt(event.detail,13,AwUi.MUTED).maxLines=2
            tile.setOnClickListener{open(event)}
        }
        if(remaining.size>6)details.addView(AwUi.button(context,if(state.expanded)"Show fewer" else "Show all "+remaining.size).apply{setOnClickListener{state.expanded=!state.expanded;select(i)}},AwUi.stacked(context,AwUi.SECTION_GAP))
    }
    val plot=ReefPlot(context,listOf(aw,tr,manual),days.map{it.toString().takeLast(5)},lanes,::select)
    graph.addView(plot,AwUi.stacked(context,AwUi.CONTROL_GAP,px(225)))
    graph.txt("Tap a date. Larger dots indicate more activity.",12,AwUi.MUTED)
    val controls=LinearLayout(context)
    listOf("Previous day" to -1,"Next day" to 1).forEachIndexed{i,(title,delta)->
        controls.addView(AwUi.button(context,title).apply{
            textSize=12f
            setOnClickListener{
                plot.selected=(plot.selected+delta).coerceIn(days.indices)
                plot.invalidate()
                select(plot.selected)
            }
        },AwUi.equal(context,i))
    }
    addView(controls,AwUi.stacked(context,AwUi.SECTION_GAP))
    addView(details)
    plot.selected=days.indexOf(state.day)
    select(plot.selected)
}
