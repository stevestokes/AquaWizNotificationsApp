const assert=require('node:assert/strict')
let queue=[],calls=[]
async function fetch(url,params){
 calls.push(url)
 const [status,data]=queue.shift()
 return {status,ok:status===200,json:async()=>data}
}

const vendor=require('node:fs').readFileSync(require('node:path').join(__dirname,'../supabase/functions/reef-vendors/index.ts'),'utf8').split('Deno.serve')[0]
const {useSession,Rejected}=new Function('fetch',vendor+';return {useSession,Rejected}')(fetch)
;(async()=>{
 let c={provider:'sentia',token:'old',device:'dev',user:'demo',password:'dummy'}
 queue=[[401,{}],[401,{}],[200,{access_token:'t2'}],[200,{data:[]}]]
 await useSession(c,false)
 assert.equal(c.token,'t2');assert.equal(calls.length,4)
 for(let code of [500,429,403]){
 queue=[[code,{}]];calls=[];await assert.rejects(useSession(c,false));assert.equal(calls.length,1)
 }
 c={provider:'aquawiz',token:'old',serial:'DEV',user:'test',password:'dummy'}
 calls=[];queue=[[401,{}],[200,{token:{access_token:'new'}}],[200,{results:[[1700000000,{field22:8140}]]}]]
 assert.equal((await useSession(c,false)).readings[0].kh,8.14)
 assert.equal(calls.length,3)
 calls=[];queue=[[401,{}],[200,{access_token:'new'}],[401,{}]]
 await assert.rejects(useSession(c,false),Rejected);assert.equal(calls.length,3)
 console.log('Recovery tests passed')
})()