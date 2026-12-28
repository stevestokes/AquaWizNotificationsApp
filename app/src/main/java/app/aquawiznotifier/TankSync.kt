package app.aquawiznotifier

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.*
import java.time.*
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

internal fun webHistoryEvent(row:JSONObject):TankEvent? {
    val key=row.optString("key")
    if(!key.startsWith("event:web:"))return null
    val body=row.optJSONObject("body")?:return null
    val parsedAt=body.optString("at").takeIf { it.isNotBlank() && it!="null" }?.let { runCatching { Instant.parse(it) }.getOrNull() }
    val day=body.optString("day").takeIf { it.isNotBlank() && it!="null" }?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
    val at=if(day!=null && body.optString("detail").contains("date-only placeholder",ignoreCase=true)) null else parsedAt
    if(at==null && day==null)return null
    return TankEvent(key.removePrefix("event:"),body.optString("type","Manual"),body.optString("source","Manual dose"),
        body.optString("title","Tank event"),body.optString("detail"),at,day)
}

internal object TankSync {
    private val running=AtomicBoolean()
    private val downloadRunning=AtomicBoolean()
    private fun digest(value:String)=java.security.MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).let{
        android.util.Base64.encodeToString(it,android.util.Base64.NO_WRAP)
    }
    fun historyStatus(context:Context,s:SecureStore):String =
        context.getSharedPreferences("tank_history_status",0).getString("last:"+digest(s.deviceKey()),"Shared history · Supabase")
            ?: "Shared history · Supabase"
    private fun readerId(session:JSONObject):String?=runCatching {
        val encoded=session.getString("access").split('.')[1]
        JSONObject(String(android.util.Base64.decode(encoded,android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP),Charsets.UTF_8)).getString("sub")
    }.getOrNull()
    // Pull-only recovery path. It never sends edits, and does not depend on the upload cursor.
    // Replaying server web events is idempotent in TankLog, including after a reinstall.
    fun downloadHistory(context:Context,s:SecureStore,done:(String)->Unit) {
        val c=context.applicationContext
        val main=Handler(Looper.getMainLooper())
        if(!c.reefOn() || s.reefSession()==null) {
            done("Enable Apex and Supabase and connect your reader in Config.");return
        }
        val serial=s.deviceKey()
        if(serial.isBlank()) { done("Select your AquaWiz controller in Config.");return }
        if(!downloadRunning.compareAndSet(false,true)) { done("History sync already running.");return }
        thread(name="tank-history-download") {
            fun finish(message:String) {
                downloadRunning.set(false)
                main.post { done(message) }
            }
            try {
                val session=JSONObject(s.reefSession()?:error("Reader disconnected"))
                if(session.optString("ref")!="jfyhnyybvlhjoksjious") {
                    finish("Wrong Supabase project. Check Config.");return@thread
                }
                val identity=readerId(session) ?: throw ReefError("Reconnect the Supabase reader in Config.")
                val events=linkedMapOf<String,TankEvent>()
                var cursor=0L
                var pages=0
                while(true) {
                    val response=ReefReader.withReader(s){api,access->
                        if(readerId(JSONObject().put("access",access))!=identity) throw ReefError("Reader changed. Try Sync Now again.")
                        api.sync(access,cursor,JSONArray())
                    }
                    val rows=response.getJSONArray("items")
                    for(i in 0 until rows.length()) {
                        val row=rows.getJSONObject(i)
                        cursor=maxOf(cursor,row.getLong("rev"))
                        val event=webHistoryEvent(row) ?: continue
                        events[event.key]=event
                    }
                    if(rows.length()<300) break
                    check(++pages<100) { "Too many pages" }
                }
                // Do not put old-account data into a different tank after reconnecting.
                val current=JSONObject(s.reefSession()?:"{}")
                if(!c.reefOn() || s.deviceKey()!=serial || current.optString("ref")!=session.optString("ref") || readerId(current)!=identity) {
                    finish("Connection changed. Try Sync Now again.");return@thread
                }
                TankLog.importWebHistory(c,"tank:"+serial,events.values.toList()) { ok ->
                    if(ok) {
                        val stamp=java.time.ZonedDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("MMM d, h:mm a"))
                        val status="Synced ${events.size} shared events · "+stamp
                        c.getSharedPreferences("tank_history_status",0).edit().putString("last:"+digest(serial),status).apply()
                        finish(status)
                    } else finish("Could not save history locally. Try again.")
                }
            } catch(e:Exception) {
                finish(if(e is ReefError) e.message ?: "Reader sync failed." else "History sync failed. Check connection and try again.")
            }
        }
    }
    fun start(context:Context,s:SecureStore,done:()->Unit={}){
        val c=context.applicationContext
        if(!c.reefOn()||s.reefSession()==null||!running.compareAndSet(false,true))return
        TankLog.read(c,s,raw=true){events,failed->
            thread(name="tank-sync"){
                try{
                    if(failed)return@thread
                    val session=JSONObject(s.reefSession()?:return@thread)
                    if(session.optString("ref")!="jfyhnyybvlhjoksjious")return@thread
                    val serial=s.deviceKey()
                    if(serial.isBlank())return@thread
                    val email=SentiaSession.read(s.sentiaSession())?.email
                    val book=c.book(s)
                    val scope=digest(serial+"|"+email)
                    val prefs=c.getSharedPreferences("tank_sync_"+scope,0)
                    val map=linkedMapOf<String,JSONObject>()
                    val deleted=s.deletedHistoryRecords()
                    val measurements=mutableMapOf<String,Measurement>()
                    for((sn,m) in s.measurementHistory().filter{it.first.equals(serial,true)}){
                        val id=s.measurementHistoryKey(sn,m)
                        measurements[id]=m
                        map["reading:"+id]=s.measurementJson(sn,m)
                        val note=s.measurementNote(sn,m)
                        if(note.isNotBlank()||prefs.contains("h:note:"+id))map["note:"+id]=JSONObject().put("text",note)
                        val hidden=id in deleted
                        if(hidden||prefs.contains("h:hidden:"+id))map["hidden:"+id]=JSONObject().put("value",hidden)
                    }
                    for(cal in s.calibrationEvents(serial)){
                        val id=s.calibrationHistoryKey(cal)
                        map["cal:"+id]=JSONObject().put("title",cal.description()).put("at",cal.recordedAt.toString()).put("hidden",id in deleted)
                    }
                    val log=JSONObject(book.getString("log","{}")?:"{}")
                    for(k in log.keys())map["journal:"+k]=log.getJSONObject(k)
                    for((k,v) in book.all)if(v is String && k!="log" && v in listOf("Confirmed","Dismissed"))map["feedback:"+k]=JSONObject().put("value",v)
                    for(e in events.filterNot { it.key.startsWith("web:") })map["event:"+e.key]=JSONObject().put("title",e.title).put("type",e.type).put("source",e.source).put("detail",e.detail).put("at",e.at?.toString()).put("day",e.day?.toString())
                    if(email!=null){
                        val pumps=JSONArray(c.getSharedPreferences("tank_pumps",0).getString(digest(email),"[]"))
                        for(i in 0 until pumps.length()){val p=pumps.getJSONObject(i);map["pump:"+p.getString("id")]=p}
                        for(m in SentiaMaintenanceStore.read(c,email))map["correction:"+m.pumpId+":"+m.date]=m.json()
                    }
                    for(k in prefs.all.keys.filter{it.startsWith("h:correction:")||it.startsWith("h:feedback:")}){
                        if(!map.containsKey(k.drop(2)))map[k.drop(2)]=JSONObject().put("removed",true)
                    }
                    val pending=map.keys.filter{prefs.getString("h:"+it,null)!=digest(map[it].toString())}.toMutableSet()
                    var touched=false
                    var loops=0
                    do {
                        val edits=JSONArray()
                        for(k in pending.take(100))edits.put(JSONObject().put("key",k).put("base",prefs.getLong("v:"+k,0)).put("body",map[k]))
                        val result=ReefReader.withReader(s){api,access->api.sync(access,prefs.getLong("cursor",0),edits)}
                        if(!c.reefOn()||book!=c.book(s)||serial!=s.deviceKey()||email!=SentiaSession.read(s.sentiaSession())?.email)return@thread
                        val update=prefs.edit()
                        val saved=result.getJSONObject("saved")
                        for(k in saved.keys()){
                            update.putLong("v:"+k,saved.getLong(k)).putString("h:"+k,digest(map[k].toString()))
                            pending.remove(k)
                        }
                        val conflicts=result.getJSONArray("conflicts")
                        for(i in 0 until conflicts.length()){
                            val k=conflicts.getString(i)
                            pending.remove(k)
                            if(k.startsWith("journal:")||k.startsWith("correction:")||k.startsWith("note:")){
                                TankLog.record(c,TankLog.local(s),TankEvent("conflict:"+digest(k+map[k]),"Manual","Sync conflict","Local copy · "+k.substringBefore(':'),map[k].toString(),Instant.now()))
                            }
                        }
                        val rows=result.rows("items")
                        for(row in rows){
                            val k=row.getString("key")
                            val rev=row.getLong("rev")
                            val body=row.getJSONObject("body")
                            val id=k.substringAfter(':')
                            update.putLong("cursor",rev)
                            if(saved.has(k)||prefs.getLong("v:"+k,0)>=rev)continue
                            if(k in pending)continue
                            when(k.substringBefore(':')){
                                "journal"->{
                                    val latest=JSONObject(book.getString("log","{}")?:"{}")
                                    if(latest.optJSONObject(id)?.toString()!=log.optJSONObject(id)?.toString())return@thread
                                    latest.put(id,body);book.edit().putString("log",latest.toString()).apply()
                                }
                                "feedback"->book.edit().putString(id,if(body.optBoolean("removed"))null else body.optString("value")).apply()
                                "note"->measurements[id]?.let{s.saveMeasurementNote(serial,it,body.optString("text"))}
                                "hidden"->if(id in measurements)s.setHistoryRecordDeleted(id,body.optBoolean("value"))
                                "correction"->if(email!=null){
                                    val date=LocalDate.parse(id.substringAfterLast(':'))
                                    val correction=if(body.optBoolean("removed"))null else SentiaMaintenance.read(body)?:continue
                                    check(SentiaMaintenanceStore.save(c,email,id.substringBeforeLast(':'),date,correction))
                                }
                                "event"->webHistoryEvent(row)?.let { TankLog.record(c,TankLog.local(s),it) }
                            }
                            update.putLong("v:"+k,rev).putString("h:"+k,digest(body.toString()))
                            touched=true
                        }
                        check(update.commit())
                    }while((rows.size==300||pending.isNotEmpty())&&++loops<80)
                    if(touched)Handler(Looper.getMainLooper()).post{done()}
                }catch(_:Exception){s.appendActivity("Web sync incomplete. Will retry on next refresh.")}
                finally{running.set(false)}
            }
        }
    }
    fun inventory(c:Context,email:String,pumps:List<SentiaDoser>){
        val a=JSONArray()
        pumps.forEach{d->a.put(JSONObject().put("id",d.id).put("tank",d.tank).put("name",d.supplement)
            .put("daily",d.dailyMl).put("remaining",d.remainingMl).put("warning",d.warning).put("active",d.active).put("seen",d.lastStatus?.toString()))}
        c.getSharedPreferences("tank_pumps",0).edit().putString(digest(email),a.toString()).apply()
    }
}