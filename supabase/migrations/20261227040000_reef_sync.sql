create table public.aw_sync_items(
 owner uuid not null references auth.users on delete cascade, key text not null check(length(key) between 1 and 500),
 body jsonb not null check(jsonb_typeof(body)='object' and octet_length(body::text)<=32768),
 rev bigint generated always as identity, modified timestamptz not null default now(),primary key(owner,key),unique(rev));
alter table public.aw_sync_items enable row level security;
revoke all on public.aw_sync_items from public, anon, authenticated;
create function public.aw_sync(cursor_rev bigint default 0, edits jsonb default '[]') returns jsonb
language plpgsql security definer set search_path='' as $$
declare u uuid:=auth.uid(); e jsonb; v bigint; rejects jsonb:='[]'; saved jsonb:='{}'; rows jsonb;
begin
if not exists(select from public.aw_access where user_id=u and role_name='reader') then raise exception 'Reader required' using errcode='42501'; end if;
if jsonb_array_length(edits)>150 then raise exception 'Batch too large'; end if;
perform pg_advisory_xact_lock(4981065);
for e in select value from jsonb_array_elements(edits) loop
 if not (e->>'key' ~ '^(journal|event|reading|cal|pump|correction|feedback|note|hidden|task):') then raise exception 'Invalid key';end if;
 select rev into v from public.aw_sync_items where owner=u and key=e->>'key';
 if coalesce(v,0)<>coalesce((e->>'base')::bigint,0) then
 rejects=rejects||jsonb_build_array(e->>'key');continue;end if;
 if v is null then
 insert into public.aw_sync_items(owner,key,body) values(u,e->>'key',e->'body') returning rev into v;
 else
 update public.aw_sync_items set body=e->'body',rev=default,modified=now() where owner=u and key=e->>'key' returning rev into v;
 end if;
 saved=saved||jsonb_build_object(e->>'key',v);
end loop;
select coalesce(jsonb_agg(x order by rev),'[]') into rows from (select key,body,rev,modified from public.aw_sync_items where owner=u and rev>cursor_rev order by rev limit 300)x;
return jsonb_build_object('items',rows,'saved',saved,'conflicts',rejects);
end $$;
revoke all on function public.aw_sync(bigint,jsonb) from public,anon;
grant execute on function public.aw_sync(bigint,jsonb) to authenticated;