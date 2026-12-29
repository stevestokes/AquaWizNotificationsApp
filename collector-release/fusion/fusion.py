"""AquaWiz manual-test import. Site identity and anchors are private local configuration."""
import datetime as dt
import math
import re
import json
from pathlib import Path
from decimal import Decimal
from zoneinfo import ZoneInfo, ZoneInfoNotFoundError

UTC=dt.timezone.utc
def site():
    obj=json.loads(Path('collector-site.json').read_text())
    if not re.fullmatch(r'[a-f0-9]{24}',obj['controller_id']):raise ValueError('controller id')
    if not re.fullmatch(r'AC[0-9]+:[0-9]+',obj['serial']):raise ValueError('controller serial')
    if set(obj['expected'])!={'Alk','Ca','Mg','NO3','PO4'}:raise ValueError('measurement anchors')
    return obj

def prefix():
    return site()['serial'].split(':')[1]+':'

def anchors():
    return site()['expected']
NAMES={'alkalinity':'Alk','alk':'Alk','calcium':'Ca','ca':'Ca','magnesium':'Mg',
       'mg':'Mg','nitrate':'NO3','no3':'NO3','phosphate':'PO4','po4':'PO4'}

def eastern(instant):
    try: return instant.astimezone(ZoneInfo('America/New_York'))
    except ZoneInfoNotFoundError:
        # Some DSM Python installs omit IANA data. US Eastern since 2007.
        u=instant.astimezone(UTC)
        start=dt.datetime(u.year,3,8,7,tzinfo=UTC)
        end=dt.datetime(u.year,11,1,6,tzinfo=UTC)
        start+=dt.timedelta(days=(6-start.weekday())%7)
        end+=dt.timedelta(days=(6-end.weekday())%7)
        return u.astimezone(dt.timezone(dt.timedelta(hours=-4 if start<=u<end else -5)))

def timestamp(value):
    s=str(value).strip()
    if re.fullmatch(r'\d{10}(?:\.\d{1,3})?|\d{13}',s):
        ms=int(Decimal(s)*(1 if len(s)==13 and '.' not in s else 1000))
        when=dt.datetime(1970,1,1,tzinfo=UTC)+dt.timedelta(milliseconds=ms)
    else:
        when=dt.datetime.fromisoformat(s.replace('Z','+00:00'))
        if when.tzinfo is None: raise ValueError('date missing timezone')
    if when.microsecond%1000: raise ValueError('submillisecond time')
    return eastern(when)

def build(name,reading,date,unit=None,kit=None):
    k=NAMES.get(str(name).strip().lower())
    if not k or isinstance(reading,bool): raise ValueError('unrecognized result')
    canonical='dKH' if k=='Alk' else 'ppm'
    if unit and str(unit).strip().lower()!=canonical.lower():raise ValueError('unexpected unit')
    t=timestamp(date)
    value=float(reading)
    if not math.isfinite(value) or value<0 or value>100000: raise ValueError('invalid number')
    # Same wall-clock millisecond identifier as the verified Fusion chart import.
    ms=round(t.replace(tzinfo=UTC).timestamp()*1000)
    out=dict(analyte=k,source='fusion',measured_at=t.isoformat(timespec='milliseconds'),
             reading=value,result_id=prefix()+str(ms),unit=canonical)
    if kit and str(kit).lower() not in ('none','unknown'):out['test_kit']=str(kit)
    return out

def check(rows,first):
    found=set()
    seen={}
    for row in rows:
        k=row['analyte']
        key=(k,row['result_id'])
        if key in seen and seen[key]!=row:raise ValueError('conflicting result')
        seen[key]=row
        stamp,val=anchors()[k]
        if key[1]==prefix()+str(stamp) and row['reading']==val:found.add(k)
    if not rows: raise ValueError('empty result set')
    if first and found!=set(anchors()):raise ValueError('baseline mismatch')
    return list(seen.values())

def fetch_log(session):
    import time
    page='/apex/'+site()['controller_id']+'/mlog'
    result=session.read('/api'+page+'?days=365&_='+str(time.time_ns()//1000000),
        headers={'Referer':'https://apexfusion.com'+page,'X-Requested-With':'XMLHttpRequest'})
    if not isinstance(result,list) or not result or not all(isinstance(x,dict) for x in result):
        raise ValueError('Expected nonempty Fusion measurement array')
    return result

def parse_log(raw,known=None):
    # Only learn a numeric type from a precise timestamp + result match.
    mapping={1:'Alk',2:'Ca',5:'NO3',6:'PO4'}
    if known:
        for code,name in known.items():
            if name not in anchors() or mapping.get(int(code),name)!=name:
                raise ValueError('saved type conflict')
            mapping[int(code)]=name
    prepared={}
    for entry in raw:
        uid=entry['_id']
        if not isinstance(uid,str) or not re.fullmatch('[a-f0-9]{24}',uid):raise ValueError('invalid id')
        if uid in prepared and prepared[uid]!=entry:raise ValueError('duplicate id')
        prepared[uid]=entry
        code=entry['type']
        if type(code)!=int:raise ValueError('invalid type')
        if code<=0 or entry.get('name'):continue
        ms=round(timestamp(entry['date']).replace(tzinfo=UTC).timestamp()*1000)
        for name,(stamp,value) in anchors().items():
            if ms==stamp and float(entry['value'])==value:
                if mapping.get(code,name)!=name or any(n==name and c!=code for c,n in mapping.items()):
                    raise ValueError('type mismatch')
                mapping[code]=name
    rows=[]
    ids={}
    for uid,entry in prepared.items():
        if entry['type'] not in mapping or entry.get('name'):continue
        row=build(mapping[entry['type']],entry['value'],entry['date'],entry.get('unit'))
        key=(row['analyte'],row['result_id'])
        if key in ids and ids[key]!=uid:raise ValueError('duplicate timestamp')
        ids[key]=uid
        rows.append(row)
    return check(rows,not known),mapping
