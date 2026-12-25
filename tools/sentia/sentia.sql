-- Shared reef workspace, matching the existing aw_access reader/collector model.
create table public.aw_sentia_current (
    device_id text primary key,
    aquarium text not null,
    supplement text not null,
    active boolean not null,
    reservoir_ml numeric check (reservoir_ml >= 0),
    daily_ml numeric check (daily_ml >= 0),
    days_left numeric check (days_left >= 0),
    alert_low boolean not null,
    alert_empty boolean not null,
    device_updated_at timestamptz,
    collected_at timestamptz not null
);
create table public.aw_sentia_doses (
    device_id text not null,
    day date not null,
    total_ml numeric not null check (total_ml >= 0),
    vendor_updated_at timestamptz,
    primary key(device_id,day)
);
create index aw_sentia_doses_day_idx on public.aw_sentia_doses(day);
alter table public.aw_sentia_current enable row level security;
alter table public.aw_sentia_doses enable row level security;
revoke all on public.aw_sentia_current, public.aw_sentia_doses from public, anon, authenticated;
grant select, insert, update on public.aw_sentia_current, public.aw_sentia_doses to authenticated;
do $$
declare t text;
begin
    foreach t in array array['aw_sentia_current','aw_sentia_doses'] loop
      execute format('create policy read_reef on public.%I for select to authenticated using (exists (select 1 from public.aw_access where user_id=(select auth.uid())))',t);
      execute format('create policy ingest on public.%I for insert to authenticated with check (exists (select 1 from public.aw_access where user_id=(select auth.uid()) and role_name=''collector''))',t);
      execute format('create policy refresh_data on public.%I for update to authenticated using (exists (select 1 from public.aw_access where user_id=(select auth.uid()) and role_name=''collector'')) with check (exists (select 1 from public.aw_access where user_id=(select auth.uid()) and role_name=''collector''))',t);
    end loop;
end $$;
comment on column public.aw_sentia_current.reservoir_ml is 'Estimated remaining volume from configured reservoir minus supplied volume, not a sensor reading.';
comment on table public.aw_sentia_doses is 'Reported daily totals; missing records are unknown. Device identity is stable, current supplement assignment may change.';
