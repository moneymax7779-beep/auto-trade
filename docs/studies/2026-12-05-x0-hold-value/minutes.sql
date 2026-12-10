copy (
with p as (
  select id, underlying u, split_part(symbol,' ',2)::float k, split_part(symbol,' ',3) t,
    to_date(split_part(symbol,' ',4)||' '||split_part(symbol,' ',5)||' '||split_part(symbol,' ',6),'DD MON YY') x,
    opened_at, closed_at from trade.position where session_id in (__IDS__) and quantity > 0)
select p.id pos, m, q.recv_ts, q.bid, q.ask, q.ltp, q.iv, q.delta, q.gamma, q.theta, q.vega, q.bidq, q.tbq, q.tsq
from p cross join lateral generate_series(date_trunc('minute', p.opened_at) + interval '1 minute', p.closed_at, interval '1 minute') m
left join lateral (
  select recv_ts, bid_px[1] bid, ask_px[1] ask, ltp, iv, delta, gamma, theta, vega, (select sum(x) from unnest(bid_qty[1:5]) x) bidq, total_buy_qty tbq, total_sell_qty tsq from md.option_tick o
  where o.underlying = p.u and o.expiry = p.x and o.strike = p.k and o.option_type = p.t
    and o.recv_ts <= m and o.recv_ts > m - interval '60 second' and o.bid_px[1] > 0 and o.ask_px[1] > o.bid_px[1]
  order by o.recv_ts desc limit 1) q on true
order by p.id, m) to stdout with csv header
