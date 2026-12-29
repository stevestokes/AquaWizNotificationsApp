CREATE OR REPLACE FUNCTION aw_fusion_private.dashboard()
 RETURNS jsonb
 LANGUAGE sql
 STABLE
 SET search_path TO ''
AS $function$
with t as materialized (
select analyte k,measured_at at_time,(measured_at at time zone 'America/Detroit')::date d,reading v,test_kit kit,kit_source origin,paired_value tr,paired_at snap,round((reading-paired_value)::numeric,3) gap
from public.aw_tests where source='fusion' and measured_at is not null and measured_at<=now() and analyte in ('Alk','Ca','Mg','NO3','PO4') order by measured_at desc limit 2000),
p as (select *,row_number() over(partition by k order by d desc) n from (
select distinct on(k,d) k,d,gap,case k when 'Alk' then 0.30 when 'Ca' then 20 else 75 end lim from t where gap is not null and at_time>now()-interval '90 days' order by k,d desc,at_time desc) a),
b as (select k,count(*) days,max(d) recent, max(lim) lim, percentile_cont(0.5) within group(order by gap) filter(where n between 3 and 5) base from p group by k),
flags as (select k,days,case
 when recent < (now() at time zone 'America/Detroit')::date-7 then 'stale'
 when days>=5 and (min(gap-base) filter(where n<=2)>=lim or max(gap-base) filter(where n<=2)<=-lim) then 'drift'
 when days>=3 and (min(gap) filter(where n<=3)>=lim or max(gap) filter(where n<=3)<=-lim) then 'offset'
 when days<5 then 'building' else 'stable' end flag from p join b using(k,lim) group by k,days,recent,lim)
select jsonb_build_object('points',coalesce((select jsonb_agg(jsonb_strip_nulls(to_jsonb(t)) order by at_time desc) from t),'[]'),
'flags',coalesce((select jsonb_object_agg(k,jsonb_build_object('days',days,'flag',flag)) from flags),'{}'),
'health',(select jsonb_build_object('attempt',observed_at,'state',payload->>'state','success',payload->>'success','version',payload->>'version','apex_version',payload->>'apex_version') from public.aw_current where source='fusion'),
'imported',(select max(observed_at) from public.aw_tests where source='fusion'))
$function$
;
