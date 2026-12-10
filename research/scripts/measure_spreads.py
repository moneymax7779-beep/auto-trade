"""A-867 cost input: ATM option and index-future half-spreads near the close, from own-capture minute bars.

For each own-capture day, index (NIFTY, SENSEX) and option expiry after the day: the strike nearest the index's 15:20
close; per leg the half-spread (ask - bid) / 2 of every 15:00-15:29 bar with both quotes, averaged; then the straddle's
two half-spreads as a fraction of its mid. Futures: the nearest contract's half-spread over 15:00-15:29 as a fraction
of price. Writes /out/a867-spreads.json (the medians the panel uses) and prints the table.
usage: python scripts/measure_spreads.py /data/research
"""
import json
import sys

import duckdb

root = sys.argv[1]
c = duckdb.connect()
c.execute("SET TimeZone='Asia/Kolkata'")
opt = c.execute(f"""
with idx as (
  select session_date, underlying, close as spot from read_parquet('{root}/min1/index/*.parquet')
  where ist = '15:20' and underlying in ('NIFTY', 'SENSEX')),
q as (
  select o.session_date, o.underlying, o.expiry, o.strike, o.option_type, avg((o.ask - o.bid) / 2) as hs,
         avg((o.ask + o.bid) / 2) as mid, count(*) as bars
  from read_parquet('{root}/min1/option/*.parquet') o
  where o.underlying in ('NIFTY', 'SENSEX') and o.ist between '15:00' and '15:29' and o.bid > 0 and o.ask > o.bid
    and o.expiry > o.session_date
  group by all),
atm as (
  select q.*, idx.spot, row_number() over (partition by q.session_date, q.underlying, q.expiry, q.option_type
         order by abs(q.strike - idx.spot)) as rk
  from q join idx using (session_date, underlying)),
leg as (select * from atm where rk = 1),
ex as (
  select session_date, underlying, expiry, dense_rank() over (partition by session_date, underlying order by expiry) as erank
  from (select distinct session_date, underlying, expiry from leg))
select l.session_date, l.underlying, ex.erank, l.expiry, sum(l.hs) as hs_pts, sum(l.mid) as straddle_mid,
       sum(l.hs) / sum(l.mid) as hs_frac, min(l.bars) as bars
from leg l join ex using (session_date, underlying, expiry)
group by all having count(*) = 2
order by 1, 2, 3""").df()
fut = c.execute(f"""
with f as (
  select session_date, underlying, expiry, avg((ask - bid) / 2 / ((ask + bid) / 2)) as hs_frac
  from read_parquet('{root}/min1/future/*.parquet')
  where underlying in ('NIFTY', 'SENSEX') and ist between '15:00' and '15:29' and bid > 0 and ask > bid
  group by all),
r as (select *, row_number() over (partition by session_date, underlying order by expiry) as rk from f)
select session_date, underlying, hs_frac from r where rk = 1""").df()
out = {'source': 'own-capture min1 bars, 15:00-15:29, ATM strike nearest the 15:20 index close', 'options': {},
       'futures': {}}
for (u, r), g in opt.groupby(['underlying', 'erank']):
    out['options'][f'{u}:{r}'] = {'days': int(len(g)), 'from': str(g.session_date.min()), 'to': str(g.session_date.max()),
                                  'straddle_halfspread_frac_median': float(g.hs_frac.median()),
                                  'straddle_halfspread_frac_p75': float(g.hs_frac.quantile(0.75)),
                                  'straddle_halfspread_pts_median': float(g.hs_pts.median())}
for u, g in fut.groupby('underlying'):
    out['futures'][u] = {'days': int(len(g)), 'halfspread_frac_median': float(g.hs_frac.median())}
json.dump(out, open('/out/a867-spreads.json', 'w'), indent=1)
print(json.dumps(out, indent=1))
