copy (select session_date d, underlying u, date_trunc('minute', recv_ts) + interval '1 minute' m,
  (array_agg(price order by recv_ts))[1] o, max(price) h, min(price) l, (array_agg(price order by recv_ts desc))[1] c
 from md.index_tick where session_date in (__DAYS__) and underlying in ('NIFTY','SENSEX','INDIA_VIX')
 group by 1,2,3 order by 1,2,3) to stdout with csv header
