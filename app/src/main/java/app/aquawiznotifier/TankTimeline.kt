package app.aquawiznotifier

import android.app.AlertDialog
import android.content.Context
import android.graphics.Typeface
import android.view.*
import android.widget.*
import java.time.*
import java.time.format.DateTimeFormatter
import java.util.UUID

internal fun timelineRows(items:List<TankEvent>,filter:String,query:String,from:LocalDate?):List<TankEvent>{
    val matches=items.filter{e->
        (from==null || e.date>=from) && (filter=="All" || filter in e.type.split("+")) &&
            (query.isBlank() || listOf(e.source,e.title,e.detail,e.date.toString()).any{it.contains(query.trim(),true)})
    }
    val (daily,rest)=matches.partition{it.key.startsWith("dose:")}
    val groups=daily.groupBy{it.date to it.source}.map{(key,rows)->
        val sorted=rows.sortedBy{it.title}
        val lines=sorted.joinToString("\n"){it.title+"   "+it.detail}
        TankEvent("summary:"+key,"Dosing",key.second,if(rows.size==1)sorted.first().title else "Daily totals · "+rows.size+" pumps",
            if(rows.size==1)sorted.first().detail else lines,day=key.first)
    }
    return (rest+groups).sortedWith(compareByDescending<TankEvent>{it.date}.thenByDescending{it.at}.thenBy{it.key})
}

internal class TankTimeline(private val host:MainActivity,private val store:SecureStore,
    private val summary:SummaryHero,private val legacy:HistoryAdapter):BaseAdapter(){
    var visible=false
    private val viewState=ReefViewState()
    private val canvasBody=LinearLayout(host).apply {
        orientation=LinearLayout.VERTICAL
        val pad=AwUi.dp(host,16)
        setPadding(pad,AwUi.dp(host,12),pad,pad)
    }
    fun dashboard():View=ScrollView(host).apply{
        setBackgroundColor(AwUi.HOME_BACKGROUND)
        addView(canvasBody)
    }
    private var source=emptyList<TankEvent>()
    private var rows=emptyList<TankEvent>()
    private var filter="All"
    private var query=""
    private var days=0
    private var failed=false
    private var generation=0
    private val clock=DateTimeFormatter.ofPattern("h:mm a")
    private val calendar=DateTimeFormatter.ofPattern("EEE, MMM d, yyyy")
    private fun dp(n:Int)=AwUi.dp(host,n)
    fun refresh(){
        val ticket=++generation
        TankLog.read(host,store){events,error->
            if(ticket!=generation||host.isDestroyed)return@read
            failed=error
            val list=store.measurementHistory()
            legacy.submit(list)
            val amounts=mutableMapOf<String,Double>()
            val local=(0 until legacy.count).map{index->
                val item=legacy.measurementAt(index)
                if(item==null){
                    val event=legacy.getItem(index) as KhCalibrationEvent
                    TankEvent("local:$index","Manual+Readings","Calibration",event.description(),event.serial,event.recordedAt)
                }else{
                    val (serial,m)=item
                    m.doseMl?.let{amounts["local:$index"]=it}
                    val note=store.measurementNote(serial,m)
                    val tags="Readings"+(if((m.doseMl?:0.0)>0)"+Dosing" else "")+(if(note.isNotBlank())"+Manual" else "")
                    TankEvent("local:$index",tags,"AquaWiz",m.kh.toString()+" dKH",
                        listOfNotNull(note,serial,m.trident?.summary(),m.doseMl?.let{"$it mL"},m.apexPh?.let{"Apex pH $it"}).joinToString(" "),m.measuredAt)
                }
            }
            source=events+local
            if(visible){
                val serial=store.deviceKey()
                canvasBody.reefMap(source,list.filter{it.first.equals(serial,true)}.map{it.second},viewState,error,amounts){event->
                    openEvent(event,::refresh)
                }
            }
            applyFilter()
        }
    }
    private fun applyFilter(){
        val from=if(days==0)null else LocalDate.now().minusDays(days-1L)
        rows=timelineRows(source,filter,query,from)
        summary.show(if(failed)"Partial history" else "Entries",rows.size.toString(),"Alert events",rows.count{"Alerts" in it.type}.toString())
        notifyDataSetChanged()
    }
    fun controls():View{
        val controls=LinearLayout(host).apply{orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL}
        val chips=mutableListOf<TextView>()
        fun paint(){
            chips.forEach{
                val active=it.text.toString()==filter
                it.background=AwUi.surface(host,if(active)AwUi.BLUE else AwUi.SURFACE,18,!active)
                it.setTextColor(if(active)android.graphics.Color.WHITE else AwUi.INK)
            }
        }
        for(key in listOf("All","Alerts","Dosing","Readings","Manual","Reef")){
            val chip=AwUi.label(host,key,13f,true).apply{
                setPadding(dp(15),dp(10),dp(15),dp(10))
                setOnClickListener{filter=key;paint();applyFilter()}
            }
            chips.add(chip);controls.addView(chip,LinearLayout.LayoutParams(-2,-2).apply{if(chips.size>1)marginStart=dp(AwUi.CONTROL_GAP)})
        }
        paint()
        return HorizontalScrollView(host).apply{isHorizontalScrollBarEnabled=false;addView(controls);setPadding(0,0,0,dp(10))}
    }
    fun toolbar()=LinearLayout(host).apply{
        gravity=Gravity.CENTER_VERTICAL
        addView(AwUi.label(host,"History",26f,true),LinearLayout.LayoutParams(0,-2,1f))
        addView(AwUi.button(host,"Search").apply{
            textSize=13f
            setOnClickListener{
                val input=EditText(host).apply{hint="Element, equipment, note, YYYY-MM-DD";setText(query)}
                val range=Spinner(host).apply{
                    adapter=ArrayAdapter(host,android.R.layout.simple_spinner_dropdown_item,listOf("All dates","Today","7 days","30 days","90 days"))
                    setSelection(listOf(0,1,7,30,90).indexOf(days))
                }
                val form=LinearLayout(host).apply{orientation=LinearLayout.VERTICAL;setPadding(dp(18),dp(8),dp(18),dp(8));addView(input);addView(range)}
                AlertDialog.Builder(host).setTitle("Search tank history").setView(form)
                    .setPositiveButton("Apply"){_,_->query=input.text.toString().trim();days=listOf(0,1,7,30,90)[range.selectedItemPosition];text=if(query.isEmpty()&&days==0)"Search" else "Filtered";applyFilter()}
                    .setNeutralButton("Clear"){_,_->query="";days=0;text="Search";applyFilter()}.setNegativeButton("Cancel",null).show()
            }
        },LinearLayout.LayoutParams(-2,-2).apply{marginStart=dp(AwUi.CONTROL_GAP)})
        addView(AwUi.button(host,"+ Log",true).apply{textSize=13f;setOnClickListener{
            AlertDialog.Builder(host).setTitle("Add to history").setItems(arrayOf("Dose, maintenance or observation","Water tests & daily supply")){_,which->
                if(which==0)newEntry() else host.logWaterTest()
            }.show()
        }},LinearLayout.LayoutParams(-2,-2).apply{marginStart=dp(AwUi.CONTROL_GAP)})
    }
    private fun newEntry(){
        val form=LinearLayout(host).apply{orientation=LinearLayout.VERTICAL;setPadding(dp(20),dp(8),dp(20),dp(8))}
        val choices=listOf("Manual dose","Maintenance","Observation")
        val kind=Spinner(host).apply{adapter=ArrayAdapter(host,android.R.layout.simple_spinner_dropdown_item,choices)}
        form.addView(kind)
        fun field(label:String)=EditText(host).apply{hint=label;form.addView(this,AwUi.stacked(host))}
        val name=field("Supplement or event")
        val detail=field("Amount and unit, result or notes")
        val fmt=DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm").withResolverStyle(java.time.format.ResolverStyle.STRICT)
        val date=field("Local date and time").apply{setText(LocalDateTime.now().format(fmt))}
        form.addView(AwUi.label(host,"Local time · YYYY-MM-DD HH:mm",12f))
        val dialog=AlertDialog.Builder(host).setTitle("Log tank event").setView(ScrollView(host).apply{addView(form)})
            .setPositiveButton("Save",null).setNegativeButton("Cancel",null).show()
        dialog.getButton(-1).setOnClickListener{
            val at=runCatching{LocalDateTime.parse(date.text.toString(),fmt).atZone(ZoneId.systemDefault()).toInstant()}.getOrNull()
            if(at==null||at.isAfter(Instant.now())){date.error="Enter a valid past or current time";return@setOnClickListener}
            if(name.text.isBlank()){name.error="Required";return@setOnClickListener}
            if(detail.text.isBlank()&&kind.selectedItemPosition==0){detail.error="Include amount and unit";return@setOnClickListener}
            TankLog.record(host,TankLog.local(store),TankEvent("manual:"+UUID.randomUUID(),
                if(kind.selectedItemPosition==0)"Manual+Dosing" else "Manual",choices[kind.selectedItemPosition],name.text.toString(),detail.text.toString(),at))
            dialog.dismiss()
            refresh()
        }
    }
    override fun getCount()=rows.size
    override fun getItem(position:Int)=rows[position]
    override fun getItemId(position:Int)=position.toLong()
    private fun index(e:TankEvent)=e.key.removePrefix("local:").toIntOrNull()
    fun open(pos:Int,updated:()->Unit){
        openEvent(rows[pos],updated)
    }
    private fun openEvent(e:TankEvent,updated:()->Unit){
        val index=index(e)
        if(index!=null){
            val (serial,m)=legacy.measurementAt(index)?:run{AlertDialog.Builder(host).setMessage(e.title+"\n"+e.detail).setPositiveButton("Done",null).show();return}
            MeasurementNoteDialog(host,serial,m,store,updated).show()
        }else AlertDialog.Builder(host).setTitle(e.title).setMessage(e.source+"\n"+stamp(e)+"\n\n"+e.detail).setPositiveButton("Done",null).show()
    }
    private fun stamp(e:TankEvent)=calendar.format(e.date)+" · "+(e.at?.atZone(ZoneId.systemDefault())?.format(clock)?:"Day only")
    override fun getViewTypeCount()=3
    override fun getItemViewType(position:Int)=index(rows[position])?.let{legacy.getItemViewType(it)}?:2
    private class Holder(val day:TextView,val content:LinearLayout,val meta:TextView,val title:TextView,val detail:TextView)
    private fun create()=LinearLayout(host).apply{
        orientation=LinearLayout.VERTICAL
        val day=AwUi.label(host,"",14f,true).apply{setPadding(dp(12),dp(15),dp(10),dp(9));setBackgroundColor(AwUi.HOME_BACKGROUND)}
        addView(day,LinearLayout.LayoutParams(-1,-2))
        val body=LinearLayout(host).apply{orientation=LinearLayout.VERTICAL}
        addView(body,LinearLayout.LayoutParams(-1,-2))
        tag=Holder(day,body,AwUi.label(host,"",12f,true),AwUi.label(host,"",16f,true),AwUi.label(host,"",13f))
    }
    override fun getView(position:Int,convertView:View?,parent:ViewGroup):View{
        val root=convertView as? LinearLayout?:create()
        val h=root.tag as Holder
        val e=rows[position]
        h.day.visibility=if(rows.getOrNull(position-1)?.date==e.date)View.GONE else View.VISIBLE
        h.day.text=when(e.date){LocalDate.now()->"Today";LocalDate.now().minusDays(1)->"Yesterday";else->calendar.format(e.date)}
        val body=h.content
        val old=body.getChildAt(0)
        body.removeAllViews()
        val i=index(e)
        if(i!=null){
            body.addView(legacy.getView(i,old,parent))
        }else{
            val color=when{
                e.title.startsWith("Resolved")||e.title.startsWith("Cleared")->AwUi.SUCCESS
                e.title.startsWith("Critical")->AwUi.DANGER
                "Alerts" in e.type->AwUi.WARNING
                "Dosing" in e.type->AwUi.SUCCESS
                else->AwUi.BLUE
            }
            body.setPadding(dp(14),dp(12),dp(14),dp(12))
            h.meta.text=(e.at?.atZone(ZoneId.systemDefault())?.format(clock)?:"Day only")+"   ·   "+e.source
            h.meta.setTextColor(color)
            h.title.text=e.title
            h.title.setPadding(0,dp(4),0,dp(3))
            h.detail.setTextColor(AwUi.SECONDARY)
            h.detail.text=if(e.key.startsWith("summary:")&&e.detail.contains("\n"))e.detail.lines().take(2).joinToString("    ·    ")+"   ›" else e.detail
            h.detail.maxLines=2
            h.detail.ellipsize=android.text.TextUtils.TruncateAt.END
            h.detail.visibility=if(e.detail.isBlank())View.GONE else View.VISIBLE
            body.addView(h.meta);body.addView(h.title);body.addView(h.detail)
        }
        return root
    }
}
