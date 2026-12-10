copy (select underlying u, (bar_start at time zone 'Asia/Kolkata')::date d,
  (array_agg(open order by bar_start))[1] o, max(high) h, min(low) l, (array_agg(close order by bar_start desc))[1] c, count(*) n
 from hist.candle where kind='INDEX' and underlying in ('NIFTY','SENSEX','BANKNIFTY') and bar_start >= '2024-09-01'
 group by 1,2 order by 1,2) to stdout with csv header
