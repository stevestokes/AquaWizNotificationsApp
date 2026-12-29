package app.aquawiznotifier

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.os.Handler
import android.os.Looper
import java.time.*
import java.util.concurrent.Executors
import org.json.JSONObject

internal data class TankEvent(val key:String,val type:String,val source:String,val title:String,
    val detail:String,val at:Instant?=null,val day:LocalDate?=null) {
    val date get()=day ?: at!!.atZone(ZoneId.systemDefault()).toLocalDate()
}

internal fun journalEvents(log:JSONObject):List<TankEvent> = log.keys().asSequence().mapNotNull { key ->
    val day=runCatching{LocalDate.parse(key)}.getOrNull()?:return@mapNotNull null
    val data=log.optJSONObject(key)?:return@mapNotNull null
    val lines=listOf("Alk","Ca","Mg","NO3","PO4","Supply","Note").mapNotNull { k ->
        if(data.isNull(k))null else when(k){
            "Note"->data.optString(k)
            "Supply"->"Supplied "+data.optString(k)+" dKH"
            "Alk"->"Alk "+data.optString(k)+" dKH"
            else->k+" "+data.optString(k)+" ppm"
        }
    }
    if(lines.isEmpty())null else TankEvent("journal:"+key,if(data.has("Supply"))"Manual+Dosing" else "Manual","Reef journal","Tests & observations",lines.joinToString("  ·  "),day=day)
}.toList()

internal fun reefEvents(report:JSONObject):List<TankEvent> {
    val result=mutableListOf<TankEvent>()
    for(i in report.rows("incidents")){
        val id=i.optString("id")
        val msg=i.optString("message")
        val level=if(criticalReefAlert(i.optString("rule_name"),msg))"Critical" else "Warning"
        for(field in listOf("opened_at","closed_at")){
            val at=runCatching{Instant.parse(i.optString(field))}.getOrNull()?:continue
            result.add(TankEvent("incident:$id:$field","Alerts+Reef","Reef Intelligence",if(field=="opened_at")level+" · Opened" else "Resolved",msg,at))
        }
    }
    for(t in report.rows("tests")){
        val at=runCatching{Instant.parse(t.optString("at_time"))}.getOrNull()?:continue
        val name=t.optString("analyte")
        result.add(TankEvent("test:$name:$at","Manual+Reef","Reef data",name+" · "+t.optString("reading"),"Recorded test",at))
    }
    for(t in report.rows("changes")){
        val at=runCatching{Instant.parse(t.optString("at_time"))}.getOrNull()?:continue
        result.add(TankEvent("trident:$at","Readings+Reef","Trident","Alk "+t.optString("alk_dkh")+" dKH","Previously "+t.optString("prev")+" dKH · change observed by Apex",at))
    }
    return result
}

/** Private app storage, scoped to the Sentia account; no vendor or cloud writes. */
internal object SentiaMaintenanceStore {
    private fun prefs(c:Context)=c.applicationContext.getSharedPreferences("sentia_maintenance",Context.MODE_PRIVATE)
    private fun key(email:String)=java.security.MessageDigest.getInstance("SHA-256")
        .digest(email.trim().lowercase(java.util.Locale.ROOT).toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 255) }
    @Synchronized fun read(c:Context,email:String):List<SentiaMaintenance> {
        val raw=runCatching { org.json.JSONArray(prefs(c).getString(key(email),"[]")) }.getOrElse { org.json.JSONArray() }
        return (0 until raw.length()).mapNotNull { i -> raw.optJSONObject(i)?.let(SentiaMaintenance::read) }
    }
    @Synchronized fun save(c:Context,email:String,pumpId:String,date:LocalDate,value:SentiaMaintenance?):Boolean {
        val rows=read(c,email).filterNot { it.pumpId==pumpId && it.date==date }+listOfNotNull(value)
        val json=org.json.JSONArray()
        rows.forEach { json.put(it.json()) }
        return prefs(c).edit().putString(key(email),json.toString()).commit()
    }
}

internal fun sentiaMaintenanceEvents(raw:List<TankEvent>,maintenance:List<SentiaMaintenance>):List<TankEvent> {
    val byKey=maintenance.associateBy { "dose:"+it.pumpId+":"+it.date }
    val adjusted=raw.map { event ->
        val m=byKey[event.key]
        val reported=event.detail.removeSuffix(" mL").toDoubleOrNull()
        if(m==null || m.excludedMl==0.0 || reported==null) event else {
            val actual=m.actualMl(reported)
            event.copy(detail=(actual?.let { "$it mL actual" } ?: "Awaiting sync")+
                " · "+m.excludedMl+" mL excluded · "+reported+" mL reported")
        }
    }
    return adjusted+maintenance.map { m ->
        val detail=listOfNotNull(
            m.refillMl.takeIf { it>0 }?.let { "Refilled $it mL" },
            m.excludedMl.takeIf { it>0 }?.let { "Excluded $it mL (priming / calibration)" },
            m.note.takeIf { it.isNotBlank() }).joinToString(" · ")
        TankEvent("sentia-maintenance:"+m.pumpId+":"+m.date,"Manual+Dosing","Sentia maintenance · "+m.tank,
            m.supplement+" · maintenance",detail,
            at=m.updatedAt.takeIf { it.atZone(ZoneId.systemDefault()).toLocalDate()==m.date },day=m.date)
    }
}

internal object TankLog {
    private val executor=Executors.newSingleThreadExecutor()
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private var helper:SQLiteOpenHelper?=null
    var changed:(()->Unit)?=null
    private fun db(c:Context):SQLiteDatabase {
        if(helper==null)helper=object:SQLiteOpenHelper(c.applicationContext,"tank_timeline.db",null,1){
            override fun onCreate(db:SQLiteDatabase){
                db.execSQL("CREATE TABLE events(scope TEXT,k TEXT,kind TEXT,src TEXT,title TEXT,detail TEXT,stamp TEXT,day TEXT,PRIMARY KEY(scope,k))")
                db.execSQL("CREATE TABLE states(scope TEXT,k TEXT,v TEXT,PRIMARY KEY(scope,k))")
            }
            override fun onUpgrade(db:SQLiteDatabase,oldVersion:Int,newVersion:Int){}
        }
        return helper!!.writableDatabase
    }
    fun reef(store:SecureStore)="reef:"+store.deviceKey()+":"+JSONObject(store.reefSession()?:"{}").optString("ref")
    fun sentia(email:String)="sentia:"+email.trim().lowercase()
    fun local(store:SecureStore)="tank:"+store.deviceKey()
    private fun write(c:Context,scope:String,onComplete:((Boolean)->Unit)?=null,block:(SQLiteDatabase,(TankEvent)->Unit)->Unit){
        val app=c.applicationContext
        executor.execute{
            var dirty=false
            runCatching{
                val db=db(app)
                db.beginTransaction()
                try {
                    val insert=db.compileStatement("INSERT OR REPLACE INTO events SELECT ?,?,?,?,?,?,?,? WHERE NOT EXISTS (SELECT 1 FROM events WHERE scope=? AND k=? AND kind=? AND src=? AND title=? AND detail=? AND stamp=? AND day=?)")
                    insert.use { statement->
                        block(db){e->
                            val fields=listOf(scope,e.key,e.type,e.source,e.title,e.detail,e.at?.toString().orEmpty(),e.day?.toString().orEmpty())
                            (fields+fields).forEachIndexed{index,s->statement.bindString(index+1,s)}
                            if(statement.executeInsert()!=-1L)dirty=true
                        }
                    }
                    db.setTransactionSuccessful()
                } finally {db.endTransaction()}
            }.onSuccess{main.post{if(dirty)changed?.invoke();onComplete?.invoke(true)}}.onFailure{android.util.Log.w("TankLog","Timeline write unavailable");main.post{onComplete?.invoke(false)}}
        }
    }
    fun record(c:Context,scope:String,e:TankEvent)=write(c,scope){_,put->put(e)}
    fun importWebHistory(c:Context,scope:String,events:List<TankEvent>,done:(Boolean)->Unit)=
        write(c,scope,done){_,put->events.forEach(put)}
    fun report(c:Context,scope:String,r:JSONObject)=write(c,scope){_,put->reefEvents(r).forEach(put)}
    fun pumps(c:Context,email:String,pumps:List<SentiaDoser>,records:Map<String,List<SentiaDose>>,warnings:Map<String,List<String>>){
        val scope=sentia(email)
        val now=Instant.now()
        write(c,scope){db,put->
            for(d in pumps){
                val label=d.tank+" · "+d.supplement
                for(row in records[d.id].orEmpty()){
                    put(TankEvent("dose:"+d.id+":"+row.date,"Dosing","Sentia · "+d.tank,d.supplement,row.ml.toString()+" mL",day=row.date))
                }
                val previous=db.rawQuery("SELECT v FROM states WHERE scope=? AND k=?",arrayOf(scope,d.id)).use{if(it.moveToFirst())it.getString(0) else ""}
                val next=warnings[d.id].orEmpty().joinToString(" · ")
                if(previous==next)continue
                db.execSQL("INSERT OR REPLACE INTO states VALUES(?,?,?)",arrayOf(scope,d.id,next))
                put(TankEvent("status:"+d.id+":"+now,"Alerts+Dosing","Sentia",if(next.isEmpty())"Cleared · "+label else label,next.ifEmpty{previous},now))
            }
        }
    }
    fun read(c:Context,store:SecureStore,raw:Boolean=false,done:(List<TankEvent>,Boolean)->Unit){
        val app=c.applicationContext
        executor.execute{
            val data=runCatching{
                val scopes=mutableListOf(local(store))
                if(store.reefSession()!=null)scopes.add(reef(store))
                val sentiaAccount=SentiaSession.read(store.sentiaSession())?.email
                sentiaAccount?.let { scopes.add(sentia(it)) }
                val list=mutableListOf<TankEvent>()
                db(app).rawQuery("SELECT k,kind,src,title,detail,stamp,day FROM events WHERE scope IN ("+scopes.joinToString(","){"?"}+")",scopes.toTypedArray()).use{cursor->
                    while(cursor.moveToNext()){
                        list.add(TankEvent(cursor.getString(0),cursor.getString(1),cursor.getString(2),cursor.getString(3),cursor.getString(4),
                            cursor.getString(5).takeIf{it.isNotEmpty()}?.let{Instant.parse(it)},cursor.getString(6).takeIf{it.isNotEmpty()}?.let{LocalDate.parse(it)}))
                    }
                }
                if(raw)return@runCatching list.toList()
                val annotated=if(sentiaAccount!=null) sentiaMaintenanceEvents(list,SentiaMaintenanceStore.read(app,sentiaAccount)) else list
                annotated+journalEvents(JSONObject(app.book(store).getString("log","{}")?:"{}"))
            }
            main.post{done(data.getOrDefault(emptyList()),data.isFailure)}
        }
    }
}