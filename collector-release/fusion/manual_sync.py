"""After the original collector. Never changes sensor state or reads Fusion credentials."""
import os,json,datetime as dt,math,fcntl,time,sqlite3
from pathlib import Path
from collector import save,URL,KEY,fetch,init,get,put,HTTPError

def validate(r):
    k=r['analyte']
    if k not in ('Ca','Mg','NO3','PO4','Alk') or r['unit']!=('dKH' if k=='Alk' else 'ppm'): raise ValueError()
    t=dt.datetime.fromisoformat(r['measured_at'])
    if t.tzinfo is None or not 2010<=t.year or t.timestamp()>time.time()+3600: raise ValueError()
    local=int(round(t.replace(tzinfo=dt.timezone.utc).timestamp()*1000))
    from fusion import prefix
    if r['result_id']!=prefix()+str(local) or r['source']!='fusion': raise ValueError()
    if not 0<=float(r['reading'])<100000: raise ValueError()
    out={x:r[x] for x in ['analyte','unit','reading','result_id','source','measured_at']}
    if r.get('test_kit') and r['test_kit'] in ('API','Hanna','Salifert','Aquaforest','Nyos','Red Sea','Elos','Seachem'):
        out.update(test_kit=r['test_kit'],kit_source='fusion')
    return out

def enqueue(db,rows):
    with db:
        for row in rows:
            r=validate(row)
            key=r['analyte']+':'+r['result_id']
            old=db.execute("select body from queue where tab='tests' and k=?",(key,)).fetchone()
            if old:
                before=json.loads(old[0])
                before.pop('observed_at')
                if 'test_kit' in before and 'test_kit' not in r:
                    r.update(test_kit=before['test_kit'],kit_source='fusion')
                if before==r: continue
            r['observed_at']=dt.datetime.now(dt.timezone.utc).isoformat()
            db.execute("insert or replace into queue(tab,k,body,sent) values('tests',?,?,0)",(key,json.dumps(r,allow_nan=False)))

def send(db):
    for kit in (False,True):
        pending=db.execute("select k,body from queue where tab='tests' and sent=0 order by k limit 400").fetchall()
        batch=[(k,json.loads(b)) for k,b in pending if ('"test_kit"' in b)==kit]
        if not batch: continue
        if float(get(db,'expires'))<time.time()+30: return
        h={'apikey':KEY,'Authorization':'Bearer '+get(db,'token'),'Content-Type':'application/json','Prefer':'resolution=merge-duplicates,return=minimal'}
        fetch(URL+'/rest/v1/aw_tests',[r for k,r in batch],h)
        with db: db.executemany("update queue set sent=1 where tab='tests' and k=?",[(k,) for k,r in batch])


def main():
    from adapter import read_tests,SignInRejected
    from fusion import site
    os.umask(0o077)
    conf=Path('fusion.json')
    if not conf.is_file():return
    with open('.manual.lock','a') as lock:
        try:fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
        except BlockingIOError:return
        db=init('reef.sqlite')
        try:
            if get(db,'serial')!=site()['serial'] or not json.loads(Path('settings.json').read_text())['cloud']:return
            version=str(conf.stat().st_mtime_ns)
            changed=version!=get(db,'fusion_version')
            marker=Path('retry-fusion.txt')
            release=os.environ.get('AW_COLLECTOR_VERSION','local')
            forced=get(db,'fusion_retry_version')!=release
            if marker.is_file() and not marker.is_symlink():
                marker.unlink()
                forced=True
            state=None
            if forced or changed or (get(db,'fusion_blocked')!='1' and time.time()>=float(get(db,'fusion_next'))):
                with db:
                    put(db,'fusion_retry_version',release)
                    put(db,'fusion_next',time.time()+900)
                try:
                    with db:
                        put(db,'fusion_version',version)
                        put(db,'fusion_blocked',0)
                    known=json.loads(get(db,'fusion_types')) or None
                    rows,mapping=read_tests(conf,known,changed)
                    enqueue(db,rows)
                    with db:
                        put(db,'fusion_types',json.dumps(mapping))
                        put(db,'fusion_checked',time.time())
                    state='ok'
                except SignInRejected:
                    with db:put(db,'fusion_blocked',1)
                    state='login'
                except Exception as err:
                    state='error'
            if state:
                with db:put(db,'fusion_pending_state',state)
            send(db)
            status=get(db,'fusion_pending_state')
            if status in ('ok','login','error') and not db.execute("select 1 from queue where tab='tests' and sent=0 limit 1").fetchone():
                with db:
                    if status=='ok':put(db,'fusion_last_ok',get(db,'fusion_checked'))
                    last=float(get(db,'fusion_last_ok'))
                    stamp=dt.datetime.now(dt.timezone.utc).isoformat()
                    success=dt.datetime.fromtimestamp(last,dt.timezone.utc).isoformat() if last else None
                    save(db,'current','fusion',dict(source='fusion',observed_at=stamp,received_at=stamp,
                         payload=dict(state=status,success=success,version=release,apex_version=os.environ.get('AW_APEX_VERSION','local'))),True)
                    put(db,'fusion_pending_state',0)
        except Exception as err:
            raise SystemExit(1)
        finally:db.close()
if __name__=='__main__':main()
