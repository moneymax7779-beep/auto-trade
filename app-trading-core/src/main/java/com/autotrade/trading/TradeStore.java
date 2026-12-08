package com.autotrade.trading;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import javax.sql.DataSource;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;

import com.autotrade.broker.OrderRequest;
import com.autotrade.broker.OrderUpdate;
import com.autotrade.oms.ManagedPosition;
import com.autotrade.strategy.Decision;
import com.autotrade.strategy.OrderIntent;
import com.autotrade.strategy.SideView;

import tools.jackson.databind.json.JsonMapper;

/** Persists everything a trading session does (trade.* and ops.kill_switch_event). */
final class TradeStore {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(TradeStore.class);

    private final JdbcTemplate jdbc;

    TradeStore(DataSource dataSource) {
        this.jdbc = new JdbcTemplate(dataSource);
    }

    long startSession(String account, String mode, LocalDate session, String feed, String strategyId,
                      String strategyHash, Map<String, String> configs, String codeVersion) {
        GeneratedKeyHolder keys = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            var statement = connection.prepareStatement("insert into trade.session (account, mode, session_date, feed, "
                    + "strategy_id, strategy_hash, configs, code_version, status) values (?,?,?,?,?,?,?::jsonb,?,'RUNNING')",
                    new String[] {"id"});
            statement.setString(1, account);
            statement.setString(2, mode);
            statement.setObject(3, session);
            statement.setString(4, feed);
            statement.setString(5, strategyId);
            statement.setString(6, strategyHash);
            statement.setString(7, JSON.writeValueAsString(configs));
            statement.setString(8, codeVersion);
            return statement;
        }, keys);
        return keys.getKey().longValue();
    }

    /** The research.run holding the session's feature snapshots (V28). */
    void snapshotRun(long session, long run) {
        jdbc.update("update trade.session set snapshot_run_id = ? where id = ?", run, session);
    }

    void endSession(long id, String status, Map<String, Object> summary, String error) {
        jdbc.update("update trade.session set status = ?, ended_at = now(), summary = ?::jsonb, error = ? where id = ?",
                status, JSON.writeValueAsString(summary), error, id);
    }

    /**
     * Live sessions a crash or restart left RUNNING (no process will ever end them): marked STOPPED,
     * ended at their last recorded decision (or their start), so nothing shows them as live.
     * Replay sessions run in their own processes and are left alone.
     */
    int closeOrphanedLiveSessions(String account) {
        return closeOrphaned(account, "PAPER_LIVE");
    }

    /**
     * The same for the shadow account's replays, which only the always-on service runs (in-process, after the
     * close): one left RUNNING at its start was cut short by a restart or crash.
     */
    int closeOrphanedShadowSessions(String account) {
        return closeOrphaned(account, "PAPER_REPLAY");
    }

    private int closeOrphaned(String account, String mode) {
        return jdbc.update("update trade.session s set status = 'STOPPED', ended_at = coalesce((select max(d.snap_time) "
                + "from trade.decision d where d.session_id = s.id), s.started_at), error = coalesce(s.error, "
                + "'not closed by its process (service restarted or crashed); closed at the next service start') "
                + "where s.mode = ? and s.status = 'RUNNING' and s.account = ?", mode, account);
    }

    /**
     * Whether the account has a session on the day that ran with the config file {@code configName} (a key of
     * {@code configs}) and was not cut short (STOPPED): DONE, FAILED or still RUNNING.
     */
    boolean ranWith(String account, LocalDate session, String configName) {
        Boolean ran = jdbc.queryForObject("select exists (select 1 from trade.session where account = ? and session_date = ? "
                + "and status <> 'STOPPED' and jsonb_exists(configs, ?))", Boolean.class, account, session, configName);
        return Boolean.TRUE.equals(ran);
    }

    void order(long session, ManagedPosition position, String role, OrderRequest request, Instant at) {
        jdbc.update("insert into trade.orders (client_order_id, session_id, underlying, option_side, role, order_side, "
                        + "order_type, symbol, quantity, limit_price, trigger_price, sent_at, strategy_id) "
                        + "values (?,?,?,?,?,?,?,?,?,?,?,?,?) on conflict (client_order_id) do nothing",
                request.clientOrderId(), session, position.underlying(), position.side().name(), role,
                request.side().name(), request.type().name(), request.symbol(), request.quantity(), request.limitPrice(),
                request.triggerPrice() > 0 ? request.triggerPrice() : null, ts(at), position.strategy());
    }

    void orderEvent(OrderUpdate update) {
        jdbc.update("insert into trade.order_event (client_order_id, status, filled, average_price, last_quantity, "
                        + "last_price, at, message) values (?,?,?,?,?,?,?,?)",
                update.clientOrderId(), update.status().name(), update.filledQuantity(),
                update.averagePrice() > 0 ? update.averagePrice() : null, update.lastFillQuantity(),
                update.lastFillPrice() > 0 ? update.lastFillPrice() : null, ts(update.time()), update.message());
    }

    void position(long session, ManagedPosition position) {
        long bought = position.boughtQuantity();
        boolean shortLeg = position.direction() == ManagedPosition.Direction.SHORT;     // A-358
        // average exit from the realised P&L: realised = (exit − cost) × quantity sold (all of it once closed); for a
        // short, realised = (credit − buy-back) × quantity bought back
        Double exit = bought > 0 && position.quantity() == 0
                ? (shortLeg ? position.averageCost() - position.realised() / bought : position.averageCost() + position.realised() / bought)
                : null;
        jdbc.update("insert into trade.position (session_id, underlying, option_side, symbol, opened_at, closed_at, "
                        + "stages, exit_reason, realised, costs, net, strategy_id, quantity, lot_size, average_cost, "
                        + "average_exit, direction) values (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                session, position.underlying(), position.side().name(), position.contract().symbol(),
                ts(position.openedAt()), ts(position.closedAt()),
                position.stages().toArray(new String[0]), position.exitReason(), position.realised(), position.costs(),
                position.net(), position.strategy(), bought, position.contract().lotSize(),
                bought > 0 ? position.averageCost() : null, exit, position.direction().name());
    }

    void decision(long session, String strategyId, Decision decision, double spot) {
        StringBuilder orders = new StringBuilder();
        for (OrderIntent order : decision.orders()) {
            orders.append(orders.isEmpty() ? "" : " ").append(order.action()).append(':')
                    .append(order.side() == null ? "CE+PE" : order.side())
                    // a straddle is sized by its premium budget (rupees), not in lots
                    .append(':').append(order.action() == OrderIntent.Action.ENTER_STRADDLE
                            ? Math.round(order.premiumBudget()) : order.lots())
                    .append(':').append(order.reason());
        }
        jdbc.update("insert into trade.decision (session_id, underlying, snap_time, spot, ce_stage, pe_stage, ce_scores, "
                        + "pe_scores, state, orders, strategy_id) values (?,?,?,?,?,?,?::jsonb,?::jsonb,?::jsonb,?,?) "
                        + "on conflict do nothing",
                session, decision.underlying(), ts(decision.time()), Double.isFinite(spot) ? spot : null,
                decision.ce().stage().name(), decision.pe().stage().name(), scores(decision.ce()), scores(decision.pe()),
                JSON.writeValueAsString(decision.state()), orders.isEmpty() ? null : orders.toString(), strategyId);
    }

    /** A strategy's entry or add request with its context, approved or refused (A-033). */
    void candidate(long session, String strategyId, String underlying, Instant at, String action, String side,
                   String reason, boolean approved, String refusal, double spot, Map<String, Object> context) {
        candidate(session, strategyId, underlying, at, action, side, reason, approved, refusal, spot, context, null);
    }

    /**
     * As above, with {@code regimeAt}: the obs_time of the trade.regime_snapshot it was decided under (Regime Phase 0, V75).
     * Null = regime snapshots off: the statement is then exactly the pre-V75 one, so a database without V75 still works.
     */
    void candidate(long session, String strategyId, String underlying, Instant at, String action, String side,
                   String reason, boolean approved, String refusal, double spot, Map<String, Object> context,
                   Instant regimeAt) {
        if (regimeAt != null) {
            try {
                jdbc.update("insert into trade.candidate (session_id, strategy_id, underlying, at, action, side, reason, "
                                + "approved, refusal, spot, context, regime_at) values (?,?,?,?,?,?,?,?,?,?,?::jsonb,?)",
                        session, strategyId, underlying, ts(at), action, side, reason, approved, refusal,
                        Double.isFinite(spot) ? spot : null, JSON.writeValueAsString(context), ts(regimeAt));
                return;
            } catch (org.springframework.dao.DataAccessException e) {
                // e.g. regime snapshots on against a database without V75: the link is lost, never the candidate itself
                log.warn("candidate regime link not saved, recording it without: {}", e.getMessage());
            }
        }
        jdbc.update("insert into trade.candidate (session_id, strategy_id, underlying, at, action, side, reason, approved, "
                        + "refusal, spot, context) values (?,?,?,?,?,?,?,?,?,?,?::jsonb)",
                session, strategyId, underlying, ts(at), action, side, reason, approved, refusal,
                Double.isFinite(spot) ? spot : null, JSON.writeValueAsString(context));
    }

    void rejection(long session, String strategyId, String underlying, String intent, String reason, Instant at) {
        jdbc.update("insert into trade.rejection (session_id, underlying, intent, reason, at, strategy_id) "
                        + "values (?,?,?,?,?,?)",
                session, underlying, intent, reason, ts(at), strategyId);
    }

    void killSwitch(Long session, String scope, boolean engaged, String reason, Instant at, String by) {
        jdbc.update("insert into ops.kill_switch_event (session_id, scope, engaged, reason, at, by_whom) "
                + "values (?,?,?,?,?,?)", session, scope, engaged, reason, ts(at), by);
    }

    List<Map<String, Object>> orders(long session) {
        return jdbc.queryForList("select o.client_order_id, o.underlying, o.role, o.order_side, o.order_type, o.symbol, "
                + "o.quantity, o.limit_price, o.trigger_price, o.sent_at, e.status, e.filled, e.average_price "
                + "from trade.orders o left join lateral (select status, filled, average_price from trade.order_event "
                + "where client_order_id = o.client_order_id order by id desc limit 1) e on true "
                + "where o.session_id = ? order by o.sent_at", session);
    }

    /** Stage, scores and the named conditions that held (the evidence behind the stage). */
    private static String scores(SideView view) {
        List<String> held = view.conditions().entrySet().stream().filter(Map.Entry::getValue).map(Map.Entry::getKey)
                .toList();
        return JSON.writeValueAsString(Map.of("stage", view.stage().name(), "early", finite(view.earlyScore()),
                "confirm", finite(view.confirmScore()), "runner", finite(view.runnerScore()),
                "cas", finite(view.casScore()), "held", held));
    }

    private static double finite(double value) {
        return Double.isFinite(value) ? Math.round(value * 100) / 100.0 : -1;
    }

    private static Timestamp ts(Instant instant) {
        return instant == null ? null : Timestamp.from(instant);
    }
}
