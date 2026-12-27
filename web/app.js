'use strict'
const base='https://jfyhnyybvlhjoksjious.supabase.co', apikey='sb_publishable_wQe9IYcHANJGzQ9wbzog0Q_nH3_ZpC2'
const $=s=>document.querySelector(s),esc=v=>String(v??'').replace(/[&<>"']/g,c=>'&#'+c.charCodeAt(0)+';'),now=()=>new Date().toISOString(),date=v=>new Date(v).toLocaleString('en-US',{month:'short',day:'numeric',year:'numeric',hour:'numeric',minute:'2-digit'}),day=()=>new Date().toLocaleDateString('sv-SE',{timeZone:'America/Detroit'})
let session=null,gen=0,refreshing=false,tab='Overview',metric='ph',range=1,filter='All',query='',cursor=0,records=new Map(),report={},samples=[],channels=[],pumps=[],doses=[],show=60
const vendors={sentia:{},aquawiz:{}}
const vendorNames={sentia:'Sentia',aquawiz:'AquaWiz'}
async function vendor(provider,action,fields={}){
 const id=gen,v=vendors[provider]
 if(v.busy)return
 v.busy=true
 try{
 const response=await api('/functions/v1/reef-vendors',{provider,action,...fields})
 if(id!==gen)return
 if(response.state==='waiting')return 'waiting'
 if(response.state==='connected'||response.state==='disconnected'){
 v.result=response;v.updated=date(now())
 }
 v.state=response.state
 return v.state
 }catch{v.state='unavailable';return v.state}
 finally{v.busy=false}
}
function connections(){
 return '<article><h2>Cloud connections</h2><p>Optional · Encrypted in Supabase Vault. The dashboard checks the vendor while this page is open. Disconnect to remove saved cloud credentials.</p>'+Object.keys(vendors).map(k=>{
 const v=vendors[k],connected=v.state==='connected'
 return row(vendorNames[k],(v.state||'Checking')+(v.updated?' · '+v.updated:''),'Read only', '<div class="row">'+btn(connected?'Replace':'Connect','connect',k)+(v.state!=='disconnected'?btn('Disconnect','remove',k):'')+'</div>')
 }).join('')+'</article>'
}
function account(provider,remove){
 const aw=provider==='aquawiz',name=vendorNames[provider]
 $('#edit h2').textContent=(remove?'Disconnect ':'Connect ')+name
 $('#fields').innerHTML=remove?'<p>Remove the cloud password and session? Android sign-in and tank history will remain intact.</p>':
 '<p>Save this sign-in encrypted in Supabase Vault. '+(aw?'Global server only. A new sign-in can interrupt an existing AquaWiz session.':'Sentia will try the device token before signing in again.')+'</p><label>'+(aw?'Username':'Email')+'<input name="user" autocomplete="off" required type="'+(aw?'text':'email')+'"></label><label>Password<input name="password" autocomplete="off" required type="password"></label>'+(aw?'<label>Controller serial<input name="serial" required pattern="[A-Za-z0-9_\\-]+"></label>':'')
 $('#problem').textContent=''
 $('#save').textContent=remove?'Disconnect':'Save & verify'
 dialog.showModal()
 $('#edit').onsubmit=async e=>{
 e.preventDefault();$('#save').disabled=true;$('#cancel').disabled=true
 const state=await vendor(provider,remove?'remove':'connect',Object.fromEntries(new FormData(e.target)))
 e.target.reset();$('#save').disabled=false;$('#cancel').disabled=false
 if(state===(remove?'disconnected':'connected')){dialog.close();render()}
 else $('#problem').textContent=state==='waiting'?'Please wait 90 seconds and retry.':state==='reconnect'?'Sign-in rejected. Verify the account and controller.':'Unable to verify. Check the connection and try again.'
 }
}
const sections=['Overview','History','Dosing','Intelligence','Equipment','Chemistry','Maintenance','Settings']
const metrics={ph:['Display pH',''],alk_dkh:['Trident alk','dKH'],reactor_ph:['Reactor pH',''],display_temp_f:['Display temp','°F'],ca_ppm:['Calcium','ppm'],mg_ppm:['Magnesium','ppm'],orp_mv:['ORP','mV'],salt_raw:['Salt probe','raw'],aw:['AquaWiz alk','dKH']}
const options=(xs,v)=>xs.map(x=>'<option '+(x===v?'selected':'')+'>'+esc(x)+'</option>').join('')
const row=(name,detail,label='',action='')=>'<div class="item"><div><div class="tag">'+esc(label)+'</div><h3>'+esc(name)+'</h3><p>'+esc(detail)+'</p></div>'+action+'</div>'
const btn=(label,action,key='')=>'<button class="ghost" data-act="'+action+'" data-key="'+esc(key)+'">'+esc(label)+'</button>'
const entries=p=>Array.from(records).filter(([k,r])=>k.startsWith(p+':')&&!r.body.removed).map(([k,r])=>[k.slice(p.length+1),r.body])
const get=k=>records.get(k)?.body||{}
const stat=(name,value,unit='',hint='')=>'<div class="card"><small>'+esc(name)+'</small><div class="value">'+esc(value??'—')+'<small style="display:inline">'+esc(unit)+'</small></div><small>'+esc(hint)+'</small></div>'
async function api(path,data,token=session?.access_token){
 const res=await fetch(base+path,{method:data?'POST':'GET',cache:'no-store',headers:{apikey,'Content-Type':'application/json',...(token?{Authorization:'Bearer '+token}:{})},body:data?JSON.stringify(data):undefined})
 if(!res.ok)throw Error(res.status===401?'Sign in again.':res.status===403?'Reader permission required.':'Request failed ('+res.status+'). Check your connection or account.')
 return res.status===204?null:res.json()
}
async function sync(edits=[]){
 const id=gen
 let page
 do{
 page=await api('/rest/v1/rpc/aw_sync',{cursor_rev:cursor,edits})
 if(gen!==id)throw Error('Session changed')
 for(const item of page.items){records.set(item.key,item);cursor=item.rev}
 if(page.conflicts.length)throw Error('Another device changed this entry. Close and reopen to review it.')
 edits=[]
 }while(page.items.length===300)
}
async function refresh(){
 if(!session||refreshing||$('#edit').closest('dialog').open)return
 refreshing=true
 const id=gen
 try{
 if(session.expires_at*1000<Date.now()+90000){let next=await api('/auth/v1/token?grant_type=refresh_token',{refresh_token:session.refresh_token},null);if(id!==gen)return;session=next}
 if(Date.now()-(refresh.lastVendor||0)>150000){
 refresh.lastVendor=Date.now()
 await Promise.all(Object.keys(vendors).filter(k=>!['disconnected','reconnect'].includes(vendors[k].state)).map(k=>vendor(k,'read')))
 }
 const path='/rest/v1/'
 const [r,s,c,p,d]=await Promise.all([api(path+'rpc/aw_reef_report',{}),api(path+'aw_samples?select=observed_at,ph,reactor_ph,alk_dkh,ca_ppm,mg_ppm,display_temp_f,orp_mv,salt_raw,watts,amps&order=observed_at.desc&limit=1'),channels.length?channels:api(path+'aw_channels?select=label,did&channel_type=eq.pwr'),api(path+'aw_sentia_current?select=*'),api(path+'aw_sentia_doses?select=*&order=day.desc&limit=500'),sync()])
 if(id!==gen)return
 if(!r)throw Error('Reader access required')
 report=r;channels=c;pumps=p;doses=d
 if(!samples.length||Date.now()-lastPlot>300000){
 const recent=await api(path+'aw_samples?select=observed_at,ph,reactor_ph,alk_dkh,ca_ppm,mg_ppm,display_temp_f,orp_mv,salt_raw&order=observed_at.desc&limit=360')
 if(id!==gen)return
 samples=recent.reverse();lastPlot=Date.now()
 }
 if(s.length){if(samples.at(-1)?.observed_at===s[0].observed_at)samples.pop();samples.push(s[0])}
 $('#status').textContent=s.length?(Date.now()-Date.parse(s[0].observed_at)>300000?'STALE':'APEX')+'  /  '+date(s[0].observed_at):'No samples'
 if(!$('dialog').open&&document.activeElement?.tagName!=='INPUT')render()
 }catch(e){if(id===gen)$('#status').textContent='Sync paused · '+e.message}
 finally{refreshing=false}
}
let lastPlot=0
$('#auth').onsubmit=async e=>{
 e.preventDefault();$('#error').textContent='Signing in…'
 try{session=await api('/auth/v1/token?grant_type=password',Object.fromEntries(new FormData(e.target)),null);await sync()
 $('#login').hidden=true;$('#shell').hidden=false;e.target.reset();$('#error').textContent='';await refresh()
 }catch(err){session=null;$('#error').textContent=err.message}
}
$('#logout').onclick=async()=>{gen++;const token=session?.access_token;session=null;$('#shell').hidden=true;$('#view').replaceChildren();try{await api('/auth/v1/logout?scope=local',{},token)}catch{}location.reload()}
$('#reload').onclick=refresh
setInterval(()=>{if(!document.hidden)refresh()},90000)
function readings(){
 const all=entries('reading'),times=new Set(all.map(([,m])=>Math.floor(m.measuredAt/60000)))
 return all.filter(([k])=>!get('hidden:'+k).value).concat((vendors.aquawiz.result?.readings||[]).filter(m=>!times.has(Math.floor(m.measuredAt/60000))).map(m=>['live:'+m.measuredAt,m])).sort((a,b)=>b[1].measuredAt-a[1].measuredAt)
}
function chart(){
 return '<article class="hero"><div class="between"><h2>Water trends</h2><div class="row"><select id="metric" aria-label="Metric">'+Object.keys(metrics).map(k=>'<option value="'+k+'" '+(metric===k?'selected':'')+'>'+metrics[k][0]+'</option>').join('')+'</select><select id="range" aria-label="Period"><option value="1">6 hours</option><option value="7" '+(range===7?'selected':'')+'>7 days</option><option value="30" '+(range===30?'selected':'')+'>30 days</option></select></div></div><canvas class="chart"></canvas><small id="tip"></small></article>'
}
function plot(){
 const canvas=$('canvas');if(!canvas)return
 const key={ph:'mean',alk_dkh:'alk',ca_ppm:'ca',mg_ppm:'mg',orp_mv:'orp',salt_raw:'salt',display_temp_f:'tmax'}[metric]
 const points=(metric==='aw'?readings().map(([,m])=>[m.measuredAt,m.kh]):range===1?samples.map(s=>[Date.parse(s.observed_at),s[metric]]):(report.days||[]).map(s=>[Date.parse(s.d+'T12:00:00'),s[key]])).filter(([t,v])=>Number.isFinite(v)&&t>Date.now()-(range===1?6:range*24)*3600000).sort((a,b)=>a[0]-b[0])
 const w=canvas.clientWidth,h=canvas.clientHeight,ctx=canvas.getContext('2d'),ratio=devicePixelRatio||1
 canvas.width=w*ratio;canvas.height=h*ratio;ctx.scale(ratio,ratio)
 if(!points.length){$('#tip').textContent='No data for this interval. Try a different period.';return}
 const v=points.map(a=>a[1]),min=Math.min(...v),max=Math.max(...v),first=points[0][0],last=points.at(-1)[0]
 const x=t=>47+(w-60)*(t-first)/(last-first||1),y=n=>15+(h-54)*(max===min?.5:(max-n)/(max-min))
 ctx.font='12px system-ui';ctx.fillStyle='#b3d8de';ctx.strokeStyle='#ffffff22'
 for(let i=0;i<5;i++){const n=min+(max-min)*i/4;ctx.fillText(n.toFixed(2),0,y(n)+4);ctx.beginPath();ctx.moveTo(46,y(n));ctx.lineTo(w,y(n));ctx.stroke();if(max===min)break}
 ctx.beginPath();points.forEach(([t,n])=>ctx.lineTo(x(t),y(n)));ctx.lineWidth=2.5;ctx.strokeStyle='#5ff2d0';ctx.stroke()
 const grad=ctx.createLinearGradient(0,0,0,h);grad.addColorStop(0,'#3fdfbd55');grad.addColorStop(1,'#3fdfbd00');ctx.lineTo(x(last),h-32);ctx.lineTo(x(first),h-32);ctx.closePath();ctx.fillStyle=grad;ctx.fill()
 ctx.fillStyle='#c4efec';ctx.beginPath();ctx.arc(x(last),y(v.at(-1)),4,0,7);ctx.fill()
 for(let i=0;i<=(w<500?2:4);i++){let t=first+(last-first)*i/(w<500?2:4);ctx.fillText(new Date(t).toLocaleString('en-US',range===1?{hour:'numeric',minute:'2-digit'}:{month:'short',day:'numeric'}),Math.min(w-62,x(t)-18),h-5)}
 const tip=([t,n])=>$('#tip').textContent=(range===1||metric==='aw'?date(t):new Date(t).toLocaleDateString()+' · '+({mean:'daily mean',tmax:'primary temp high',orp:'daily low',salt:'daily mean'}[key]||'daily last'))+'  ·  '+n.toFixed(2)+' '+metrics[metric][1]
 tip(points.at(-1));canvas.onpointermove=e=>tip(points.reduce((a,b)=>Math.abs(x(a[0])-e.offsetX)<Math.abs(x(b[0])-e.offsetX)?a:b))
}
window.onresize=plot
const chemistryTiles = new Map()
for(const [family,list] of Object.entries({
 metal:'22 Ti Titanium,23 V Vanadium,24 Cr Chromium,25 Mn Manganese,26 Fe Iron,27 Co Cobalt,28 Ni Nickel,29 Cu Copper,30 Zn Zinc,42 Mo Molybdenum,74 W Tungsten',
 salt:'3 Li Lithium,11 Na Sodium,12 Mg Magnesium,19 K Potassium,20 Ca Calcium,37 Rb Rubidium,38 Sr Strontium,56 Ba Barium',
 halo:'9 F Fluorine Fluoride,17 Cl Chlorine Chloride,35 Br Bromine Bromide,53 I Iodine Iodide',
 other:'5 B Boron,14 Si Silicon Silica,15 P Phosphorus,16 S Sulfur Sulphur,34 Se Selenium,50 Sn Tin'
})){
 for(const item of list.split(',')){
  const [number,symbol,...names]=item.split(' ')
  for(const label of [symbol,...names])chemistryTiles.set(label.toLowerCase(),{number,symbol,family})
 }
}
function pumpStyle(hex){
 if(typeof hex!=='string'||!/^[a-f0-9]{6}$/i.test(hex))return ''
 const linear=hex.match(/../g).map(pair=>{
  const c=parseInt(pair,16)/255
  return c<=0.04045?c/12.92:((c+0.055)/1.055)**2.4
 })
 const luminance=linear[0]*.2126+linear[1]*.7152+linear[2]*.0722
 return ' style="--wash:#'+hex+';--ink:'+(luminance>.179?'#000':'#fff')+'"'
}
function pumpTile(p,k,total){
 const key=String(p.name||'').trim().replace(/\s*@?\s*(?:\d+(?:\.\d+)?x|x\d+)$/i,'').trim().toLowerCase()
 const element=chemistryTiles.get(key)
 const {family,number,symbol}=element||{family:'mix',number:'',symbol:'◇'}
 return '<section class="pumpTile '+family+'"'+pumpStyle(p.color)+'><div class="atom"><div><b>'+number+'</b><span>'+esc(p.tank)+'</span></div><strong aria-hidden="true">'+symbol+'</strong><h2>'+esc(p.name||'Supplement')+'</h2></div>'+
 '<div class="amount"><small>Today</small><b>'+esc(actual(k,total))+'</b><span>'+ml(p.daily)+' mL scheduled</span><span>'+ml(p.remaining,1)+' mL remaining</span>'+
 (p.warning?'<p class="danger">'+esc(p.warning)+'</p>':'')+btn('Maintenance','correct',k)+'<small>'+(p.seen?date(p.seen):'Status time unavailable')+'</small></div></section>'
}
function pumpData(){
 let m=new Map(pumps.map(p=>[p.device_id,{name:p.supplement,tank:p.aquarium,remaining:p.reservoir_ml,daily:p.daily_ml,active:p.active,seen:p.collected_at}]))
 for(let [id,p] of entries('pump'))m.set(id,p)
 for(const p of vendors.sentia.result?.pumps||[])m.set(p.id,{...m.get(p.id),...p})
 return m
}
function doseMap(){
 let m=new Map(doses.map(d=>[d.device_id+':'+d.day,d.total_ml]))
 for(let [k,b] of entries('event'))if(k.startsWith('dose:'))m.set(k.slice(5),parseFloat(b.detail))
 return m
}
function ml(value,digits=3){
 if(value==null||value===''||!Number.isFinite(Number(value)))return '—'
 return Number(value).toLocaleString('en-US',{maximumFractionDigits:digits,useGrouping:false})
}
function actual(k,v){let off=get('correction:'+k).excludedMl||0;return v==null||v<off?'Pending':ml(v-off)+' mL'}
function timeline(){
 const m=new Map(),add=(k,t,cat,title,detail='',action='')=>m.set(k,{t,cat,title,detail,action})
 for(const [k,b] of entries('event'))if(!k.startsWith('dose:'))add(k,b.at||b.day,b.type,b.title,b.source+' · '+b.detail)
 for(const [id,b] of readings())add(id,new Date(b.measuredAt).toISOString(),'Readings'+(b.doseMl?' + Dosing':''),b.kh+' dKH · AquaWiz',[b.doseMl!=null?ml(b.doseMl)+' mL':'',b.apexPh?'pH '+b.apexPh:'',get('note:'+id).text].filter(Boolean).join(' · '),id.startsWith('live:')?'':btn('Note','note',id))
 for(const [k,b] of entries('cal'))if(!b.hidden)add(k,b.at,'Manual',b.title)
 for(const [k,b] of entries('journal'))add(k,k,'Manual','Water tests & notes',Object.entries(b).map(([n,v])=>n+' '+v).join(' · '),btn('Edit','journal',k))
 for(const [k,b] of entries('correction'))add(k,b.date,'Dosing · Manual',b.supplement+' maintenance',ml(b.excludedMl)+' mL excluded · '+ml(b.refillMl)+' mL refill · '+b.note,btn('Edit','correct',k))
 const ps=pumpData()
 for(const [k,v] of doseMap())add('dose:'+k,k.slice(-10),'Dosing',ps.get(k.slice(0,-11))?.name||'Sentia',actual(k,v)+' actual · '+ml(v)+' mL reported',btn('Adjust','correct',k))
 for(const i of report.incidents||[])for(const f of ['opened_at','closed_at'])if(i[f])add('incident:'+i.id+':'+f,i[f],'Reef · Alerts',f==='opened_at'?'Opened':'Resolved',i.message)
 return [...m.values()].filter(x=>x.t).sort((a,b)=>Date.parse(b.t)-Date.parse(a.t))
}
function feed(){
 const results=timeline().filter(x=>(filter==='All'||x.cat.includes(filter))&&[x.t,x.title,x.detail,x.cat].join(' ').toLowerCase().includes(query.toLowerCase()))
 return results.slice(0,show).map(x=>row(x.title,x.detail,(x.t.length===10?x.t+' · Day only':date(x.t))+' · '+x.cat,x.action)).join('')+(results.length>show?btn('Load more','more'):'')||'<p>No matching history.</p>'
}
function render(){
 $('nav').innerHTML=sections.map(n=>'<button data-tab="'+n+'" class="'+(tab===n?'active':'')+'">'+n+'</button>').join('')
 $('#heading').textContent=tab
 const s=samples.at(-1)||{},aw=readings()[0]?.[1],inc=report.incidents||[],open=inc.filter(i=>!i.closed_at)
 const stats='<div class="stats">'+stat('AquaWiz',aw?.kh,'dKH',aw?date(aw.measuredAt):'Awaiting Android')+stat('Trident',s.alk_dkh,'dKH')+stat('Display pH',s.ph)+stat('Display temperature',s.display_temp_f,'°F')+'</div>'
 const alerts=list=>list.map(i=>row(i.closed_at?'Resolved':get('feedback:'+i.id).value||'Open incident',i.message,date(i.opened_at),btn('Review','feedback',i.id))).join('')||'<p>No incidents in this report.</p>'
 const check=report.check||{}
 const monitor='<article><div class="between"><h2>Reef Intelligence</h2><b class="'+(open.length?'danger':'ok')+'">'+open.length+' open</b></div><p>'+esc(check.reactor)+'</p><p>'+esc(check.power)+'</p><small>Last evaluation · '+(check.at?date(check.at):'Unavailable')+'</small>'+ (open.length?alerts(open):'')+'</article>'
 let html=''
 if(tab==='Overview')html=stats+chart()+monitor+'<article><div class="between"><h2>Recent activity</h2>'+btn('Full timeline','history')+'</div>'+timeline().slice(0,5).map(x=>row(x.title,x.detail,x.t.length===10?x.t:date(x.t))).join('')+'</article>'
 if(tab==='History')html='<div class="row filters"><input id="search" type="search" placeholder="Search tank history" value="'+esc(query)+'"><select id="filter" aria-label="Filter">'+options(['All','Alerts','Dosing','Readings','Manual','Reef'],filter)+'</select></div><article id="feed">'+feed()+'</article>'
 if(tab==='Chemistry')html=stats+chart()+'<div class="grid">'+['ca_ppm','mg_ppm','reactor_ph','salt_raw','orp_mv'].map(k=>stat(metrics[k][0],s[k],metrics[k][1])).join('')+'</div><article><div class="between"><h2>Water tests</h2>'+btn('Log tests','journal',day())+'</div>'+entries('journal').sort((a,b)=>b[0].localeCompare(a[0])).map(([d,b])=>row(d,Object.entries(b).map(([k,v])=>k+' '+v).join(' · '),'',btn('Edit','journal',d))).join('')+'</article>'
 if(tab==='Intelligence')html=monitor+'<article><h2>Daily reviews</h2>'+entries('event').filter(([k])=>k.startsWith('review:')).reverse().slice(0,14).map(([,v])=>row(v.day,v.detail)).join('')+'<p class="note">Reviews sync when Reef Intelligence runs on Android.</p></article><article><h2>Resolved incidents</h2>'+alerts(inc.filter(i=>i.closed_at))+'</article>'
 if(tab==='Dosing'){
 const amounts=doseMap()
 html='<div class="pumpGrid">'+[...pumpData()].map(([id,p])=>{
 const k=id+':'+day()
 return pumpTile(p,k,amounts.get(k))
 }).join('')+'</div>'+(pumpData().size?'':'<article>Waiting for a Sentia inventory sync from Android.</article>')+'<article><h2>Dosing history</h2>'+timeline().filter(x=>x.cat.includes('Dosing')).slice(0,40).map(x=>row(x.title,x.detail,x.t.length===10?x.t:date(x.t),x.action)).join('')+'</article>'
 }
 if(tab==='Equipment')html=monitor+'<div class="grid">'+(s.watts||[]).map((w,i)=>stat(channels.find(c=>c.did===([7,8,10][Math.floor(i/8)]+'_P'+(8+i%8)))?.label||'Outlet '+(i+1),w,'W',(s.amps?.[i]??'—')+' A')).join('')+'</div>'
 if(tab==='Maintenance')html='<article><div class="between"><h2>Maintenance log</h2>'+btn('Log maintenance','new')+'</div>'+timeline().filter(x=>x.cat.includes('Manual')).slice(0,80).map(x=>row(x.title,x.detail,x.t.length===10?x.t:date(x.t),x.action)).join('')+'</article>'
 if(tab==='Settings')html=connections()+'<article><h2>Connections</h2>'+row('Supabase',session.user.email,'Reader')+row('AquaWiz',readings().length+' measurements · '+pumpData().size+' pumps','Android sync')+row('Apex',s.observed_at?date(s.observed_at):'No data','Synology collector')+'<p>Open this page to refresh every 90 seconds. Keep Android connected to sync local data. Android credentials stay on your phone. Optional cloud logins are separate. Journal dates use Eastern time.</p></article>'
 $('#view').innerHTML=html
 if($('#metric')){$('#metric').onchange=e=>{metric=e.target.value;plot()};$('#range').onchange=e=>{range=+e.target.value;plot()};plot()}
 if($('#search')){$('#search').oninput=e=>{query=e.target.value;show=60;$('#feed').innerHTML=feed()};$('#filter').onchange=e=>{filter=e.target.value;show=60;$('#feed').innerHTML=feed()}}
}
const dialog=$('dialog')
function edit(action,id){
 let key='',title='',fields='',build
 const field=(name,label,val='',type='text',required=false)=>'<label>'+esc(label)+'<input type="'+type+'" name="'+name+'" value="'+esc(val??'')+'" '+(required?'required ':'')+(type==='number'?'min="0" step="any"':'maxlength="1000"')+'></label>'
 if(action==='journal'){
 key='journal:'+id;title='Water tests · '+id;const b=get(key)
 fields=field('date','Test date (Eastern)',id,'date',true)+['Alk','Ca','Mg','NO3','PO4','Supply','Note'].map(k=>field(k,k==='Note'?'Note':k==='Supply'?'Total supplied · dKH':k+(k==='Alk'?' · dKH':' · ppm'),b[k],k==='Note'?'text':'number')).join('')
 build=v=>{if(v.date!==id){edit('journal',v.date);throw Error('Review the selected date before saving.')}if(v.date>day())throw Error('Choose today or earlier.');delete v.date;const out={};for(const [k,x] of Object.entries(v))if(x!=='')out[k]=k==='Note'?x:+x;if(!Object.keys(out).length)throw Error('Enter a result or note.');return out}
 }else if(action==='correct'){
 key='correction:'+id;const b=get(key),pumpId=id.slice(0,-11),p=pumpData().get(pumpId)
 if(!p)return
 title=p.name+' · '+id.slice(-10);fields=field('excludedMl','Priming or calibration · mL',b.excludedMl||0,'number',true)+field('refillMl','Refill · mL',b.refillMl||0,'number',true)+field('note','Reason',b.note)
 build=v=>({pumpId,date:id.slice(-10),supplement:p.name,tank:p.tank,updatedAt:now(),excludedMl:+v.excludedMl,refillMl:+v.refillMl,note:v.note})
 }else if(action==='note'){key='note:'+id;title='Measurement note';fields=field('text','Note',get(key).text);build=v=>v}
 else if(action==='feedback'){key='feedback:'+id;title='Review incident';fields='<label>Assessment<select name="value">'+options(['Confirmed','Dismissed','Clear'],get(key).value)+'</select></label>';build=v=>v.value==='Clear'?{removed:true}:v}
 else{
 key='event:web:'+crypto.randomUUID();title='Log tank event'
 fields='<label>Type<select name="category">'+options(['Maintenance','Manual dose','Observation','Water tests'])+'</select></label>'+field('title','Supplement or event','','text',true)+field('detail','Amount, units or details')+field('at','Local time',new Date(Date.now()-new Date().getTimezoneOffset()*60000).toISOString().slice(0,16),'datetime-local',true)
 build=v=>{if(new Date(v.at)>new Date())throw Error('Choose a past or current time.');if(v.category==='Manual dose'&&!v.detail.trim())throw Error('Include the amount and unit.');return {at:new Date(v.at).toISOString(),title:v.title,source:v.category,type:v.category==='Manual dose'?'Manual+Dosing':'Manual',detail:v.detail}}
 }
 const baseRev=records.get(key)?.rev||0
 $('#edit h2').textContent=title;$('#fields').innerHTML=fields;$('#problem').textContent=''
 if(!dialog.open)dialog.showModal()
 if(action==='journal')$('#fields input').onchange=e=>{if(e.target.value)edit('journal',e.target.value)}
 if(action==='new')$('#fields select').onchange=e=>{if(e.target.value==='Water tests')edit('journal',day())}
 $('#edit').onsubmit=async e=>{e.preventDefault();$('#save').disabled=true
 try{let body=build(Object.fromEntries(new FormData(e.target)));await sync([{key,base:baseRev,body}]);dialog.close();render()}
 catch(err){$('#problem').textContent=err.message}finally{$('#save').disabled=false}}
}
dialog.onclose=()=>{$('#fields').replaceChildren();$('#save').textContent='Save'}
$('#cancel').onclick=()=>dialog.close()
$('#add').onclick=()=>edit('new')
document.addEventListener('click',e=>{
 const {tab:t,act,key}=e.target.dataset
 if(t||act==='history'){tab=t||'History';render();window.scrollTo(0,0)}
 else if(act==='more'){show+=60;$('#feed').innerHTML=feed()}
 else if(act==='connect'||act==='remove')account(key,act==='remove')
 else if(act)edit(act,key)
})

