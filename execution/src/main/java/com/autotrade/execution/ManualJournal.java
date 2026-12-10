package com.autotrade.execution;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.sql.DataSource;

import org.springframework.jdbc.core.JdbcTemplate;

import com.autotrade.account.BrokerAccount;

/**
 * The manual buy's journal (V80; user 10 Dec 2026: "yes build 1, 2 and 6 on a branch"). {@link #record} writes what the
 * trader saw at the click (the contract, quote, Greeks, size and stop plan); {@link #report} adds what happened, read
 * when it is shown: the fill and its slippage against the quote, the best and worst index and premium move while the
 * position was held (from the captured ticks), the exit, the net and the net in R (over the planned loss at the stop),
 * and the previous session's index range, plus a summary. Nothing is a signal: it measures the trader's own trades so
 * that a stop, size or exit rule is judged on them before it is built (our own research: every systematic stop, target
 * and breakeven rule tested on the strategies failed).
 */
public final class ManualJournal {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    /** The most rows a report reads (newest first). */
    static final int MAX_ROWS = 200;

    private final JdbcTemplate jdbc;

    public ManualJournal(DataSource dataSource) {
        this.jdbc = new JdbcTemplate(dataSource);
    }

    /** One buy as the panel placed it; written once (a second write of the same intent changes nothing). */
    public void record(BrokerAccount account, ManualOrders.Placed placed, ManualOrders.AutoPick auto, int lots, String actor,
                       LocalDate day, Instant at) {
        ManualOrders.Candidate c = placed.pick().chosen();
        ManualOrders.Greeks g = auto.greeks().getOrDefault(c.token(), ManualOrders.Greeks.NONE);
        ManualOrders.Plan plan = auto.plan();
        jdbc.update("insert into exec.manual_journal (trade_intent_id, broker_account_id, session_date, clicked_at, actor, "
                + "mode, underlying, option_side, symbol, strike, expiry, lot_size, lots, spot, bid, ask, spread_pct, iv, delta, "
                + "gamma, theta_per_lot_day, stop_mode, index_stop, index_target, broker_stop_pct, loss_at_stop, worst_loss, "
                + "reward_at_target, risk_budget, sizing) values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, "
                + "?, ?, ?, ?, ?, ?, ?, ?, ?) on conflict (trade_intent_id) do nothing", placed.intentId(), account.id(),
                Date.valueOf(day), Timestamp.from(at), actor, placed.mode(), placed.pick().underlying(), placed.pick().side(),
                c.symbol(), c.strike(), Date.valueOf(c.expiry()), c.lotSize(), lots, placed.pick().spot(),
                c.bid() > 0 ? c.bid() : null, c.ask(), finite(c.spreadPct()), finite(g.iv()), finite(g.delta()),
                finite(g.gamma()), Double.isFinite(g.thetaPerDay()) ? g.thetaPerDay() * c.lotSize() : null, plan.mode(),
                plan.indexStop(), plan.indexTarget(), plan.brokerStopPct(), lots * plan.lossPerLot(),
                lots * plan.worstPerLot(), plan.rewardPerLot() == null ? null : lots * plan.rewardPerLot(),
                auto.riskBudget(), auto.sizing());
    }

    private static Double finite(double v) {
        return Double.isFinite(v) ? v : null;
    }

    /** The account's journal from {@code from} to {@code to} (inclusive), newest first, with its summary. */
    public Map<String, Object> report(long accountId, LocalDate from, LocalDate to) {
        List<Map<String, Object>> rows = new ArrayList<>();
        Map<String, Double> prevRange = new HashMap<>();
        for (Map<String, Object> j : jdbc.queryForList("select * from exec.manual_journal where broker_account_id = ? and "
                + "session_date between ? and ? order by clicked_at desc limit " + MAX_ROWS, accountId, Date.valueOf(from),
                Date.valueOf(to))) {
            rows.add(row(j, prevRange));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("from", from.toString());
        out.put("to", to.toString());
        out.put("summary", summary(rows));
        out.put("trades", rows);
        return out;
    }

    private Map<String, Object> row(Map<String, Object> j, Map<String, Double> prevRange) {
        long intent = ((Number) j.get("trade_intent_id")).longValue();
        String underlying = (String) j.get("underlying");
        String side = (String) j.get("option_side");
        double dir = "PE".equals(side) ? -1 : 1;
        LocalDate day = ((Date) j.get("session_date")).toLocalDate();
        double spot = num(j.get("spot"));
        double ask = num(j.get("ask"));
        Double bid = j.get("bid") == null ? null : num(j.get("bid"));
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("intentId", intent);
        r.put("day", day.toString());
        r.put("at", ((Timestamp) j.get("clicked_at")).toInstant().atZone(IST).toLocalTime().withNano(0).toString());
        r.put("mode", j.get("mode"));
        r.put("underlying", underlying);
        r.put("side", side);
        r.put("symbol", j.get("symbol"));
        r.put("lots", j.get("lots"));
        r.put("spot", spot);
        r.put("ask", ask);
        r.put("spreadPct", j.get("spread_pct"));
        r.put("delta", j.get("delta"));
        r.put("iv", j.get("iv"));
        r.put("stopMode", j.get("stop_mode"));
        r.put("indexStop", j.get("index_stop"));
        r.put("indexTarget", j.get("index_target"));
        r.put("brokerStopPct", j.get("broker_stop_pct"));
        r.put("plannedLoss", Math.round(num(j.get("loss_at_stop"))));
        r.put("plannedReward", j.get("reward_at_target") == null ? null : Math.round(num(j.get("reward_at_target"))));
        String key = underlying + "|" + day;
        r.put("prevDayRangePct", prevRange.computeIfAbsent(key, k -> previousRangePct(underlying, day)));
        Map<String, Object> pos = jdbc.queryForList("select id, status, quantity_open, average_entry, opened_at, closed_at, "
                + "exit_reason, realised_gross, charges from exec.position where entry_trade_intent_id = ? order by id limit 1",
                intent).stream().findFirst().orElse(null);
        String state = jdbc.queryForList("select state from exec.trade_intent where id = ?", String.class, intent).stream()
                .findFirst().orElse(null);
        r.put("state", state);
        if (pos == null) {
            r.put("filled", 0);
            return r;
        }
        Long filled = jdbc.queryForObject("select coalesce(sum(quantity_filled), 0) from exec.order_execution where "
                + "trade_intent_id = ? and role = 'ENTRY'", Long.class, intent);
        boolean isClosed = "CLOSED".equals(pos.get("status"));
        int lots = ((Number) j.get("lots")).intValue(), lotSize = ((Number) j.get("lot_size")).intValue();
        // the entry's broker fills; a paper fill writes no order rows: what is open, or (closed) what was bought
        long qty = filled != null && filled > 0 ? filled
                : isClosed ? (long) lots * lotSize : ((Number) pos.get("quantity_open")).longValue();
        double entry = num(pos.get("average_entry"));
        Instant opened = ((Timestamp) pos.get("opened_at")).toInstant();
        Instant closed = pos.get("closed_at") == null ? null : ((Timestamp) pos.get("closed_at")).toInstant();
        r.put("filled", qty);
        r.put("entry", entry);
        r.put("slippage", Math.round((entry - ask) * qty));                      // paid over the ask seen (+ = worse)
        r.put("paidOverMid", bid == null ? null : Math.round((entry - (ask + bid) / 2) * qty));
        r.put("status", pos.get("status"));
        r.put("exitReason", pos.get("exit_reason"));
        r.put("heldMinutes", Math.round(java.time.Duration.between(opened, closed == null ? Instant.now() : closed)
                .toSeconds() / 6.0) / 10.0);
        Instant until = closed == null ? Instant.now() : closed;
        Map<String, Object> idx = jdbc.queryForList("select max(price) hi, min(price) lo from md.index_tick where underlying = ? "
                + "and session_date = ? and recv_ts between ? and ?", underlying, Date.valueOf(day), Timestamp.from(opened),
                Timestamp.from(until)).getFirst();
        if (idx.get("hi") != null) {
            double hi = num(idx.get("hi")), lo = num(idx.get("lo"));
            r.put("bestIndexMove", round1(dir > 0 ? hi - spot : spot - lo));
            r.put("worstIndexMove", round1(dir > 0 ? lo - spot : spot - hi));
        }
        Map<String, Object> prem = jdbc.queryForList("select max(bid_px[1]) hi, min(bid_px[1]) filter (where bid_px[1] > 0) lo "
                + "from md.option_tick where underlying = ? and expiry = ? and strike = ? and option_type = ? and recv_ts "
                + "between ? and ?", underlying, j.get("expiry"), j.get("strike"), side, Timestamp.from(opened),
                Timestamp.from(until)).getFirst();
        if (prem.get("hi") != null) {
            r.put("bestPremium", Math.round((num(prem.get("hi")) - entry) * qty));      // best bid while held, vs paid
            r.put("worstPremium", prem.get("lo") == null ? null : Math.round((num(prem.get("lo")) - entry) * qty));
        }
        if (isClosed) {
            double net = (pos.get("realised_gross") == null ? 0 : num(pos.get("realised_gross")))
                    - (pos.get("charges") == null ? 0 : num(pos.get("charges")));
            r.put("net", Math.round(net));
            double planned = num(j.get("loss_at_stop")) * qty / Math.max(1.0, (double) lots * lotSize);
            r.put("r", planned > 0 ? Math.round(net / planned * 100) / 100.0 : null);
        }
        return r;
    }

    /** The previous session's index range in % of its last price (our own capture), or null. */
    private Double previousRangePct(String underlying, LocalDate day) {
        Map<String, Object> m = jdbc.queryForList("with d as (select max(session_date) d from md.index_tick where underlying = ? "
                + "and session_date < ? and session_date >= ?) select max(price) hi, min(price) lo, (select price from "
                + "md.index_tick t, d where t.underlying = ? and t.session_date = d.d order by recv_ts desc limit 1) last "
                + "from md.index_tick t, d where t.underlying = ? and t.session_date = d.d", underlying, Date.valueOf(day),
                Date.valueOf(day.minusDays(10)), underlying, underlying).getFirst();
        if (m.get("hi") == null || m.get("last") == null || !(num(m.get("last")) > 0)) {
            return null;
        }
        return Math.round((num(m.get("hi")) - num(m.get("lo"))) / num(m.get("last")) * 10_000) / 100.0;
    }

    /** Counts, net, average R, slippage and the exit mix of the closed trades; and the same split by stop mode. */
    static Map<String, Object> summary(List<Map<String, Object>> rows) {
        Map<String, Object> out = new LinkedHashMap<>();
        List<Map<String, Object>> closed = rows.stream().filter(r -> r.get("net") != null).toList();
        out.put("buys", rows.size());
        out.put("closed", closed.size());
        out.put("open", rows.stream().filter(r -> "OPEN".equals(r.get("status"))).count());
        out.put("notFilled", rows.stream().filter(r -> Long.valueOf(0).equals(toLong(r.get("filled")))).count());
        out.putAll(stats(closed));
        Map<String, Object> byMode = new LinkedHashMap<>();
        for (String mode : List.of("PREMIUM", "INDEX")) {
            List<Map<String, Object>> m = closed.stream().filter(r -> mode.equals(r.get("stopMode"))).toList();
            if (!m.isEmpty()) {
                Map<String, Object> s = new LinkedHashMap<>();
                s.put("closed", m.size());
                s.putAll(stats(m));
                byMode.put(mode, s);
            }
        }
        out.put("byStopMode", byMode);
        Map<String, Long> exits = new LinkedHashMap<>();
        closed.forEach(r -> exits.merge(String.valueOf(r.get("exitReason")), 1L, Long::sum));
        out.put("exits", exits);
        return out;
    }

    private static Map<String, Object> stats(List<Map<String, Object>> closed) {
        Map<String, Object> out = new LinkedHashMap<>();
        double net = 0, wins = 0, grossWin = 0, grossLoss = 0, slip = 0, rSum = 0;
        int rN = 0;
        for (Map<String, Object> r : closed) {
            double n = num(r.get("net"));
            net += n;
            if (n > 0) {
                wins++;
                grossWin += n;
            } else {
                grossLoss -= n;
            }
            if (r.get("slippage") != null) {
                slip += num(r.get("slippage"));
            }
            if (r.get("r") != null) {
                rSum += num(r.get("r"));
                rN++;
            }
        }
        int n = closed.size();
        out.put("net", Math.round(net));
        out.put("winRate", n == 0 ? null : Math.round(wins / n * 1000) / 10.0);
        out.put("avgNet", n == 0 ? null : Math.round(net / n));
        out.put("profitFactor", grossLoss > 0 ? Math.round(grossWin / grossLoss * 100) / 100.0 : null);
        out.put("avgR", rN == 0 ? null : Math.round(rSum / rN * 100) / 100.0);
        out.put("slippage", Math.round(slip));
        return out;
    }

    private static Long toLong(Object o) {
        return o == null ? null : ((Number) o).longValue();
    }

    private static double num(Object o) {
        return o == null ? Double.NaN : ((Number) o).doubleValue();
    }

    private static double round1(double v) {
        return Math.round(v * 10) / 10.0;
    }
}
