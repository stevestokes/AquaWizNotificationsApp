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
    val colors=listOf(mint,sky,gold,pink)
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
        c.drawRoundRect(0f,0f,w,height/density,14f,14f,pen.apply{color=0xff102e43.toInt()})
        pen.textSize=10f
        if(pick!=null)c.drawRoundRect(x(selected)-step/2,5f,x(selected)+step/2,height/density-5,6f,6f,pen.apply{color=0x304de4cd})
        pen.color=0xffbcd3df.toInt()
        if(all.isEmpty())c.drawText("No measurements in this range",12f,54f,pen)
        else for(i in 0..2){
            val y=18f+40*i
            c.drawLine(56f,y,w-6,y,pen.apply{color=0x334ea8bf})
            c.drawText("%.2f".format(high-(high-low)*i/2),5f,y+3,pen.apply{color=0xffbcd3df.toInt()})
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
    names.forEach{k->bar.addView(AwUi.button(context,k,k==active).apply{
        textSize=12f;setPadding(1,AwUi.dp(context,10),1,AwUi.dp(context,10))
        setOnClickListener{change(k)}
    },LinearLayout.LayoutParams(0,-2,1f).apply{marginEnd=3})}
    addView(bar)
}
private fun LinearLayout.line(s:String,strong:Boolean=false){
    addView(AwUi.label(context,s,if(strong)16f else 13f,strong).apply{setPadding(0,10,0,10)})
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
    choices(listOf("Alk","Ca","Mg","NO3","PO4"),k){manualPanel(f,it)}
    val rows=f.rows("points").filter{it.optString("k")==k}.reversed()
    if(rows.isEmpty()){line("No Fusion tests yet");return}
    val unit=if(k=="Alk")" dKH" else " ppm"
    val latest=rows.last()
    line(k+"   "+latest.optString("v")+unit+"  ·  "+latest.optString("d"),true)
    val times=rows.map{Instant.parse(it.getString("at_time")).toEpochMilli()}
    fun points(key:String)=rows.mapIndexedNotNull{i,r->if(r.isNull(key))null else
        (if(times.last()==times.first())0.5 else .04+.92*(times[i]-times.first())/(times.last()-times.first())) to r.getDouble(key)}
    addView(ReefPlot(context,listOf(points("v"),points("tr")),listOf(rows.first().getString("d"),"",latest.getString("d"))),-1,AwUi.dp(context,130))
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
internal fun LinearLayout.reefMap(events:List<TankEvent>,history:List<Measurement>,n:Int=7){
    removeAllViews()
    val end=LocalDate.now(reefZone)
    val days=(n-1 downTo 0).map{end.minusDays(it.toLong())}
    val grouped=events.groupBy{it.at?.atZone(reefZone)?.toLocalDate()?:it.date}
    val readings=history.groupBy{it.measuredAt.atZone(reefZone).toLocalDate()}
    choices(listOf("7 days","14 days","30 days"),"$n days"){reefMap(events,history,it.substringBefore(" ").toInt())}
    line("Alkalinity · dKH   /   Mint AquaWiz   ·   Blue Trident   ·   Gold manual")
    fun trace(value:(Measurement)->Double?)=days.mapIndexedNotNull{i,d->
        readings[d]?.sortedBy{it.measuredAt}?.mapNotNull(value)?.lastOrNull()?.let{(i+.5)/n to it}}
    val lanes=listOf("Readings","Dosing","Manual","Alerts").mapIndexed{i,k->days.map{d->
        grouped[d].orEmpty().count{k in it.type || i==3 && it.type=="Reef" || i==2 && listOf("Reef","Readings","Dosing","Alerts").none{k2->k2 in it.type}}}}
    val details=LinearLayout(context).apply{orientation=LinearLayout.VERTICAL}
    fun select(i:Int){
        details.removeAllViews()
        val items=grouped[days[i]].orEmpty().sortedByDescending{it.at}
        details.line(days[i].toString()+"   ·   "+items.size+" events",true)
        items.forEach{details.line((it.at?.let{a->clockFmt.format(a).takeLast(5)}?:"Day only")+"   "+it.title,true)
            details.line(it.source+" · "+it.detail)}
    }
    val manual=days.flatMapIndexed{i,d->grouped[d].orEmpty().filter{it.key.startsWith("test:Alk:")}.mapNotNull{e->e.title.substringAfterLast(" ").toDoubleOrNull()?.let{(i+.5)/n to it}}}
    val plot=ReefPlot(context,listOf(trace{it.kh},trace{it.trident?.alk},manual),days.map{it.toString().takeLast(5)},lanes,::select)
    addView(plot,-1,AwUi.dp(context,225))
    line("Last reading each day · larger dots mean more activity. Tap a day for details (ET).")
    val controls=LinearLayout(context)
    listOf("Previous day" to -1,"Next day" to 1).forEach{(title,delta)->
        controls.addView(AwUi.button(context,title).apply{
            textSize=12f
            setOnClickListener{
                plot.selected=(plot.selected+delta).coerceIn(days.indices)
                plot.invalidate()
                select(plot.selected)
            }
        },LinearLayout.LayoutParams(0,-2,1f))
    }
    addView(controls)
    addView(details);select(n-1)
}
