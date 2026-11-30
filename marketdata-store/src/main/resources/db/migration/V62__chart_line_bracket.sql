-- Several waiting chart lines per index (user, 29 Nov 2026: "I can have multiple line strategies"; chose a bracket: up to
-- 3 waiting lines per index, the first whose entry is reached cancels the others). The index still has one trade at a
-- time: at most one FIRED line per day and index (the order manager keys a strategy's position by index). The limit of
-- 3 waiting lines and the "no new line while one is in a trade" rule are checked by ChartLineStore.arm under a lock.
drop index exec.chart_line_one_active;
create unique index chart_line_one_fired on exec.chart_line (session_date, underlying) where status = 'FIRED';
