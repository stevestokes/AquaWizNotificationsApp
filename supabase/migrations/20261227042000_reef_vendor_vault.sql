create table aw_monitor.vendor_login (
 owner uuid references auth.users on delete restrict, vendor text check (vendor in ('sentia','aquawiz')), secret_id uuid references vault.secrets,
 lease uuid, until_at timestamptz, next_try timestamptz, primary key(owner,vendor)
);
alter table aw_monitor.vendor_login enable row level security;
revoke all on aw_monitor.vendor_login from anon,authenticated,public;
create function public.aw_vendor_private(account_id uuid,provider text,op text,request_id uuid,payload jsonb default null)
returns jsonb language plpgsql security definer set search_path='' as $$
declare item aw_monitor.vendor_login%rowtype; data jsonb;
begin
if provider not in ('sentia','aquawiz') or not exists(select 1 from public.aw_access where user_id=account_id and role_name='reader') then raise exception 'Denied' using errcode='42501';end if;
insert into aw_monitor.vendor_login(owner,vendor) values(account_id,provider) on conflict do nothing;
select * into item from aw_monitor.vendor_login where owner=account_id and vendor=provider for update;
if op='remove' then
 update aw_monitor.vendor_login set secret_id=null,lease=null,until_at=null,next_try=null where owner=account_id and vendor=provider;
 if item.secret_id is not null then delete from vault.secrets where id=item.secret_id;end if;
 return '{"state":"disconnected"}';
elsif op in ('read','connect') then
 if item.until_at>now() or item.next_try>now() then return '{"state":"waiting"}'; end if;
 if op='read' and item.secret_id is null then return '{"state":"disconnected"}'; end if;
 update aw_monitor.vendor_login set lease=request_id,until_at=now()+interval '80 seconds',next_try=now()+case when op='connect' then interval '10 seconds' else interval '75 seconds' end where owner=account_id and vendor=provider;
 if op='read' then select decrypted_secret::jsonb into data from vault.decrypted_secrets where id=item.secret_id;end if;
 return jsonb_build_object('state','ready','data',data);
end if;
if item.lease is distinct from request_id or item.until_at<now() then raise exception 'Stale request';end if;
if op='save' and payload is not null then
 if item.secret_id is null then item.secret_id:=vault.create_secret(payload::text);
 else perform vault.update_secret(item.secret_id,payload::text);end if;
elsif op<>'release' then raise exception 'Unknown operation';end if;
update aw_monitor.vendor_login set secret_id=item.secret_id,lease=null,until_at=null where owner=account_id and vendor=provider;
return '{"state":"ok"}';
end $$;
revoke all on function public.aw_vendor_private(uuid,text,text,uuid,jsonb) from public,anon,authenticated;
grant execute on function public.aw_vendor_private(uuid,text,text,uuid,jsonb) to service_role;