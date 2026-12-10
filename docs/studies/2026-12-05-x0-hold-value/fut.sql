copy (with f as (select *, min(expiry) over (partition by session_date, underlying) near from md.future_tick where session_date in (__DAYS__) and underlying in ('NIFTY','SENSEX'))
 select session_date d, underlying u, date_trunc('minute', recv_ts) + interval '1 minute' m,
  (array_agg(price order by recv_ts desc))[1] c, max(volume) vol, (array_agg(session_vwap order by recv_ts desc))[1] vwap,
  (array_agg(oi order by recv_ts desc))[1] oi
 from f where expiry = near group by 1,2,3 order by 1,2,3) to stdout with csv header
