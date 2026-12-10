copy (select p.id pos, p.session_id, (p.opened_at at time zone 'Asia/Kolkata')::date d, p.underlying, p.symbol, p.strategy_id, p.exit_reason,
 p.opened_at, p.closed_at, p.quantity, p.average_cost, p.average_exit, p.realised, p.costs, p.net
 from trade.position p where p.session_id in (__IDS__) order by p.id) to stdout with csv header
