// Only read-only requests to fixed vendor hosts. No raw upstream messages in responses or logs.
const originHeaders={"Access-Control-Allow-Origin":"*","Access-Control-Allow-Headers":"authorization,apikey,content-type","Access-Control-Allow-Methods":"POST,OPTIONS","Cache-Control":"no-store"}
const result=(state,extra={},status=200)=>Response.json({state,...extra},{headers:originHeaders,status})
const aw='https://server.aquawiz.net/api/v1/', sentia='https://seachem.thingscloud.it/api/'
class Rejected extends Error{}
async function request(url,body=null,token=''){
 const r=await fetch(url,{redirect:'error',signal:AbortSignal.timeout(10000),method:body?'POST':'GET',headers:{'Content-Type':'application/json',Accept:'application/json',...(token?{Authorization:'Bearer '+token}:{})},body:body?JSON.stringify(body):undefined})
 if(r.status===401)throw new Rejected()
 if(r.status>=500||r.status===429)throw Error()
 const json=await r.json()
 const hint=JSON.stringify([json.error,json.message,json.detail]).slice(0,600)
 if((r.status===403||r.ok)&&/invalid_token|token_expired|unauthenticated|not authenticated|(?:token|jwt|bearer).{0,35}(?:invalid|expired|revoked)|(?:expired|invalid).{0,25}token/i.test(hint))throw new Rejected()
 if(!r.ok){if(body&&[400,403].includes(r.status))throw new Rejected();throw Error()}
 return json
}
function find(o,keys,depth=0){
 if(!o||typeof o!=='object'||depth>6)return ''
 for(const k of keys)if(typeof o[k]==='string'&&o[k])return o[k]
 for(const v of Object.values(o)){let match=find(v,keys,depth+1);if(match)return match}
 return ''
}
async function login(c,device=false){
 const isAw=c.provider==='aquawiz'
 const json=isAw?await request(aw+'KH/auth',{user:c.user,password:c.password,token:{access_token:''}}):
 device?await request(sentia+'mobile/authenticate',{email:c.user,device_token:c.device}):
 await request(sentia+'mobile/login',{email:c.user,password:c.password,identifier:c.identifier})
 const next=find(json,['device_token'])
 c.device=next||c.device
 c.token=find(json,['access_token','session_token','accessToken','token'])
 if(!c.token&&next&&!device&&!isAw)return login(c,true)
 if(!c.token)throw new Rejected()
}
async function read(c){
 if(c.provider==='aquawiz'){
 const since=new Date(Date.now()-86400000).toISOString()
 const j=await request(aw+'query/device/'+encodeURIComponent(c.serial)+'/graph?date='+encodeURIComponent(since),null,c.token)
 if(!Array.isArray(j.results))throw Error()
 return {readings:j.results.map(([stamp,b])=>{
 const raw=Number(b?.field22),kh=raw>20?raw/1000:raw
 const measuredAt=Number(stamp)>0?Number(stamp)*(Number(stamp)<1e12?1000:1):Date.parse(stamp)
 return {measuredAt,kh}
 }).filter(m=>m.kh>=2&&m.kh<=20&&Number.isFinite(m.measuredAt)&&m.measuredAt<=Date.now()+60000).slice(-200)}
 }
 const j=await request(sentia+'aquariums?full',null,c.token)
 if(!Array.isArray(j.data))throw Error()
 return {pumps:j.data.flatMap(a=>(a.Devices||[]).flatMap(d=>{
 const b=d.DeviceDosing
 if(!b?.Supplement?.name||!d.id)return []
 const n=b.Schedules?.[Number(b.active_schedule_idx)-1]
 return [{id:String(d.id),color:typeof d.DeviceColor?.value==='string'&&/^[0-9a-f]{6}$/i.test(d.DeviceColor.value)?d.DeviceColor.value:null,name:String(b.Supplement.name),tank:String(a.name||'Aquarium'),daily:n?.daily_dose==null?null:Number(n.daily_dose),
 remaining:b.reservoir_ml!=null&&b.supplied_ml!=null?Math.max(0,b.reservoir_ml-b.supplied_ml):null,
 seen:d.last_status_update||null,warning:d.alert_reservoir_empty?'Reservoir empty':d.alert_reservoir_low?'Reservoir low':''}]
 }))}
}
async function useSession(c,initial){
 if(initial)await login(c)
 try{return await read(c)}catch(e){
 if(initial||!(e instanceof Rejected))throw e
 if(c.provider==='sentia'&&c.device){
 try{await login(c,true)}catch(f){if(!(f instanceof Rejected))throw f;await login(c)}
 }else await login(c)
 return await read(c)
 }
}
Deno.serve(async req=>{
 if(req.method==='OPTIONS')return new Response(null,{headers:originHeaders})
 if(req.method!=='POST')return result('invalid',{},405)
 const url=Deno.env.get('SUPABASE_URL'),key=Deno.env.get('SUPABASE_SERVICE_ROLE_KEY')
 const authorization=req.headers.get('authorization')||''
 if(!authorization.startsWith('Bearer '))return result('denied',{},401)
 try{
 const auth=await fetch(url+'/auth/v1/user',{headers:{apikey:key,authorization}})
 if(!auth.ok)return result('denied',{},401)
 const account_id=(await auth.json()).id
 const {provider,action,user,password,serial}=await req.json()
 if(!account_id||!['sentia','aquawiz'].includes(provider)||!['connect','read','remove'].includes(action))return result('invalid',{},400)
 const initial=action==='connect'
 if(initial&&(!user||typeof user!=='string'||user.length>254||typeof password!=='string'||!password||password.length>512||(provider==='aquawiz'&&!/^[A-Za-z0-9_-]{1,80}$/.test(serial||''))))return result('invalid')
 const request_id=crypto.randomUUID()
 async function db(op,payload=null){
 const r=await fetch(url+'/rest/v1/rpc/aw_vendor_private',{method:'POST',headers:{apikey:key,Authorization:'Bearer '+key,'Content-Type':'application/json'},body:JSON.stringify({account_id,provider,op,request_id,payload})})
 if(!r.ok)throw Error()
 return r.json()
 }
 const lease=await db(action)
 if(lease.state!=='ready')return result(lease.state)
 const c=initial?{provider,user:user.trim(),password,serial:String(serial||'').trim().toUpperCase(),identifier:crypto.randomUUID().replaceAll('-','').slice(0,16)}:lease.data
 if(c.paused){await db('release');return result('reconnect')}
 const old=c.token
 try{
 const data=await useSession(c,initial)
 if(initial||old!==c.token)await db('save',c)
 else await db('release')
 return result('connected',data)
 }catch(e){
 if(!initial&&e instanceof Rejected){c.paused=true;await db('save',c)}
 else await db('release')
 return result(e instanceof Rejected?'reconnect':'unavailable')
 }
 }catch{return result('unavailable')}
})
