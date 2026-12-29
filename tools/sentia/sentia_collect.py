#!/usr/bin/env python3
"""Optional NAS collector: Sentia read-only + scoped Supabase collector, stdlib only."""
import json
import os
import re
import time
import uuid
import urllib.request
import urllib.error
from datetime import datetime, timezone, date

BASE = "https://seachem.thingscloud.it/api/"
SETTINGS = ("SENTIA_EMAIL", "SENTIA_PASSWORD", "SUPABASE_URL", "SUPABASE_KEY",
            "SUPABASE_COLLECTOR_EMAIL", "SUPABASE_COLLECTOR_PASSWORD")

class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None

OPENER = urllib.request.build_opener(NoRedirect())

def request(url, body=None, headers=None):
    h = {"Accept": "application/json", **(headers or {})}
    if body is not None:
        h["Content-Type"] = "application/json"
    req = urllib.request.Request(url, data=None if body is None else json.dumps(body).encode(), headers=h)
    with OPENER.open(req, timeout=20) as r:
        data = r.read()
    return json.loads(data) if data else None

def sentia(route, token=None, body=None):
    allowed = route in ("mobile/login", "mobile/authenticate") if body is not None else (
        route == "aquariums?full" or re.fullmatch(r"devices/[A-Za-z0-9_-]+/doses_history", route))
    if not allowed:
        raise ValueError("Blocked Sentia route")
    result = request(BASE+route, body, {"Authorization": "Bearer "+token} if token else {})
    if result.get("result") is False:
        raise ValueError("Sentia request rejected")
    return result

def find(data, names):
    if isinstance(data, dict):
        for name in names:
            if isinstance(data.get(name), str) and data[name]:
                return data[name]
        for value in data.values():
            result = find(value, names)
            if result:
                return result

def login():
    email = os.environ["SENTIA_EMAIL"]
    response = sentia("mobile/login", body={"email":email,"password":os.environ["SENTIA_PASSWORD"],"identifier":uuid.uuid4().hex[:16]})
    token = find(response, ("token","access_token","session_token"))
    if not token:
        device = find(response, ("device_token",))
        if device:
            response = sentia("mobile/authenticate", body={"email":email,"device_token":device})
            token = find(response, ("token","access_token","session_token"))
    if not token:
        raise ValueError("No Sentia token")
    return token

def number(value):
    if isinstance(value,(int,float)) and not isinstance(value,bool) and 0 <= value < float("inf"):
        return value
    return None

def normalize_inventory(response, now):
    records = []
    for aquarium in response["data"]:
        for device in aquarium.get("Devices") or []:
            dosing = device.get("DeviceDosing") or {}
            supplement = (dosing.get("Supplement") or {}).get("name")
            ident = str(device.get("id",""))
            if not supplement or not re.fullmatch(r"[A-Za-z0-9_-]+",ident):
                continue
            schedules = dosing.get("Schedules") or []
            idx = dosing.get("active_schedule_idx")
            schedule = schedules[idx-1] if isinstance(idx,int) and 1 <= idx <= len(schedules) else {}
            volume, supplied = number(dosing.get("reservoir_ml")), number(dosing.get("supplied_ml"))
            remaining = max(0, volume-supplied) if volume is not None and supplied is not None else None
            daily = number(schedule.get("daily_dose"))
            active = dosing.get("status") == 1
            every_day = schedule.get("day_interval") == 1 and schedule.get("day_of_week") in (
                "[false,false,false,false,false,false,false]", "[true,true,true,true,true,true,true]", [False]*7, [True]*7, None, "")
            records.append({"device_id":ident,"aquarium":aquarium.get("name") or "Aquarium","supplement":supplement,
                "active":active,"reservoir_ml":remaining,"daily_ml":daily,
                "days_left":remaining/daily if active and every_day and remaining is not None and daily else None,
                "alert_low":device.get("alert_reservoir_low") is True,"alert_empty":device.get("alert_reservoir_empty") is True,
                "device_updated_at":device.get("last_status_update"),"collected_at":now})
    return records

def normalize_history(ident, response):
    rows = {}
    for row in response["data"]:
        try:
            day = date.fromisoformat(row["day"]).isoformat()
        except (KeyError, ValueError, TypeError):
            continue
        ml = number(row.get("total_doses_ml"))
        if ml is not None:
            rows[day] = {"device_id":ident,"day":day,"total_ml":ml,"vendor_updated_at":row.get("updated_at")}
    return list(rows.values())

class Supabase:
    def __init__(self):
        self.url = os.environ["SUPABASE_URL"].rstrip("/")
        self.key = os.environ["SUPABASE_KEY"]
        if not re.fullmatch(r"https://[a-z0-9]{20}\.supabase\.co", self.url) or not self.key.startswith("sb_publishable_"):
            raise ValueError("Use project URL and publishable key only")
        self.token = None
        self.expires = 0
    def headers(self):
        if time.monotonic() >= self.expires:
            r = request(self.url+"/auth/v1/token?grant_type=password",
                {"email":os.environ["SUPABASE_COLLECTOR_EMAIL"],"password":os.environ["SUPABASE_COLLECTOR_PASSWORD"]},{"apikey":self.key})
            self.token=r["access_token"]; self.expires=time.monotonic()+max(0,r["expires_in"]-60)
            assignments=request(self.url+"/rest/v1/aw_access?select=role_name",headers={"apikey":self.key,"Authorization":"Bearer "+self.token})
            if not any(a["role_name"]=="collector" for a in assignments):
                self.expires=0; raise ValueError("Collector role required")
        return {"apikey":self.key,"Authorization":"Bearer "+self.token}
    def upsert(self, table, conflict, rows):
        if rows:
            request(self.url+"/rest/v1/"+table+"?on_conflict="+conflict,rows,
                {**self.headers(),"Prefer":"resolution=merge-duplicates,return=minimal"})

def main():
    if any(not os.environ.get(k) for k in SETTINGS):
        raise SystemExit("Missing required environment settings; see README.")
    db=Supabase()
    token=None; history_due=0
    while True:
        start=time.monotonic(); delay=60
        try:
            if token is None:
                token=login()
            try:
                inventory=sentia("aquariums?full",token)
            except urllib.error.HTTPError as e:
                if e.code not in (401,403): raise
                token=login(); inventory=sentia("aquariums?full",token)
            now=datetime.now(timezone.utc).isoformat()
            rows=normalize_inventory(inventory,now)
            db.upsert("aw_sentia_current","device_id",rows)
            if start>=history_due:
                for row in rows:
                    ident=row["device_id"]
                    db.upsert("aw_sentia_doses","device_id,day",normalize_history(ident,sentia("devices/"+ident+"/doses_history",token)))
                history_due=time.monotonic()+900
            print("Sentia sync OK:",len(rows),"configured dosers",flush=True)
        except urllib.error.HTTPError as e:
            print("Sentia sync HTTP error:",e.code,flush=True)
            delay=300 if e.code in (401,403,429) else 60
        except Exception as e:
            print("Sentia sync failed:",type(e).__name__,flush=True)
            delay=300
        time.sleep(max(1,delay-(time.monotonic()-start)))

if __name__ == "__main__":
    main()
