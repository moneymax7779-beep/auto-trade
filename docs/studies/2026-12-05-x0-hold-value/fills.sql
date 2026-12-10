copy (
select p.id pos, o.role, o.order_side, e.at, e.last_quantity qty, e.last_price px
from trade.position p
join trade.orders o on o.session_id = p.session_id and o.symbol = p.symbol and o.strategy_id is not distinct from p.strategy_id
join trade.order_event e on e.client_order_id = o.client_order_id and e.last_quantity > 0
where p.session_id in (__IDS__) and e.at between p.opened_at - interval '1 second' and p.closed_at + interval '5 second'
order by p.id, e.at, e.id) to stdout with csv header
