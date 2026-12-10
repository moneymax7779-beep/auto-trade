package com.autotrade.exec.app;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Telegram alerts for the accounts that trade through a real broker session (DRY_RUN and LIVE), code review 3 Nov 2026:
 * the worker engaged kill switches (an exit the chase could not fill, a stop that could not be placed, an order whose
 * outcome is unknown, a reconciliation difference), lost broker sessions, instrument mismatches, flattens and the
 * end-of-day square-off (and, since this review, exit retries) only into exec.audit_log and the log, so nobody was told. Every {@code alert-ms} the audit rows
 * written since the last look are sent (an "already engaged" repeat once per reason and day), and for LIVE accounts each
 * filled or rejected order. Read-only on the database; a failed send is logged by the notifier, never thrown. Rows
 * before the worker started are not sent. An alert about a family member's account (a DAILY_SWITCH workspace, V29) also
 * goes to that member's own linked chat, and a LIVE day sent back to PAPER by a lost session is one of them.
 */
@Component
class ExecutionAlerts {

    private static final Logger log = LoggerFactory.getLogger(ExecutionAlerts.class);
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final List<String> ACTIONS = List.of("KILL_ACCOUNT", "KILL_ACCOUNT_ALREADY_ENGAGED", "BROKER_SESSION_LOST",
            "INSTRUMENT_MAPPING_MISMATCH", "EOD_SQUARE_OFF", "FLATTEN", "END_OF_DAY", "EXIT_RETRY", "MODE_PAPER_SESSION_LOST",
            "LATE_FILL", "SELLS_CUT",             // review 8 Nov 2026: a fill adopted late, our sells cut to the broker's holding
            "DAILY_LOSS_STOP",                    // v11: the daily loss with open positions reached: everything sold
            "NET_SHORT",                          // 16 Nov 2026: a contract net short across products (hand NRML sell)
            "SPLIT_PRODUCT",                      // review 16 Nov 2026: another product sold against our holding
            "EGRESS_REFUSED",                     // 16 Nov 2026: a LIVE account with positions has no route (its address)
            "LIVE_ROUTE_REFUSED",                 // review 16 Nov 2026: the same for any other LIVE refusal
            "CANARY_LEFTOVER",                    // 16 Nov 2026: a canary left a fill or an order at the broker
            "NO_MARKET_DATA", "MODE_PAPER_NO_MARKET_DATA", "MODE_PAPER_CANARY_FAILED",   // 23 Nov 2026: the broker refuses this app prices
            "ENTRY_TO_PAPER_TWIN",                // 23 Nov 2026: an entry the broker could not take went to the twin
            "SIGNAL_NOT_FILLED",                  // 24 Nov 2026: the signal's entry did not fill; this fill is kept
            "RECONCILIATION_FAILING", "RECONCILIATION_RESTORED",    // review 2 Dec 2026: broker reads failing / back
            "STOP_ENDED", "STOP_GAPPED", "STOP_TRIGGERED_UNFILLED");  // 9 Dec 2026 (G1/G2): a stop ended unsold, a gapped stop

    /** One message, and the member workspace it is also for (null: the admin's only). */
    record Alert(String text, Long memberTenant) {
    }

    private final JdbcTemplate jdbc;
    private final TelegramNotifier telegram;
    private long lastAudit = -1;
    private long lastOrderCheck = -1;
    private final Set<String> sent = new HashSet<>();
    private LocalDate sentDay;

    ExecutionAlerts(DataSource dataSource, TelegramNotifier telegram) {
        this.jdbc = new JdbcTemplate(dataSource);
        this.telegram = telegram;
    }

    @Scheduled(fixedDelayString = "${autotrade.execution.alert-ms:10000}", initialDelay = 10000)
    void check() {
        try {
            LocalDate today = LocalDate.now(IST);
            if (!today.equals(sentDay)) {
                sent.clear();
                sentDay = today;
            }
            for (Alert alert : collect()) {
                telegram.send(alert.text());
                if (alert.memberTenant() != null) {
                    telegram.sendToMembers(alert.memberTenant(), alert.text());
                }
            }
        } catch (RuntimeException e) {
            log.warn("execution alerts: {}", e.getMessage());
        }
    }

    /** The messages due now (and the read positions moved past them). */
    List<Alert> collect() {
        if (lastAudit < 0) {                                       // first look: start from now, never replay history
            lastAudit = jdbc.queryForObject("select coalesce(max(id), 0) from exec.audit_log", Long.class);
            lastOrderCheck = jdbc.queryForObject("select coalesce(max(id), 0) from exec.order_execution", Long.class);
            return List.of();
        }
        List<Alert> out = new java.util.ArrayList<>();
        for (Map<String, Object> r : jdbc.queryForList("select l.id, l.action, l.detail::text detail, a.display_name, "
                + "a.trade_mode, case when t.trading_control = 'DAILY_SWITCH' then t.id end member_tenant, "
                + "coalesce(l.detail ->> 'by_admin', '') = 'true' by_admin "
                + "from exec.audit_log l join acct.broker_account a on a.id = l.broker_account_id "
                + "join acct.tenant t on t.id = a.tenant_id "
                + "where l.id > ? and l.action = any(?) and (a.trade_mode in ('LIVE', 'DRY_RUN') "
                + "or l.action = 'CANARY_LEFTOVER') order by l.id", lastAudit,     // a canary's real order, in any mode
                ACTIONS.toArray(new String[0]))) {
            lastAudit = Math.max(lastAudit, ((Number) r.get("id")).longValue());
            String action = (String) r.get("action");
            String detail = (String) r.get("detail");
            if (action.equals("END_OF_DAY") && detail.matches(".*\"difference\"\\s*:\\s*\"(0\\.0|0|-0\\.0)\".*")) {
                continue;                                          // reconciled to the rupee: nothing to say
            }
            String text = r.get("display_name") + " (" + r.get("trade_mode") + "): " + action + " " + detail;
            if (action.equals("KILL_ACCOUNT_ALREADY_ENGAGED") && !sent.add(text)) {
                continue;
            }
            // admin exit desk review (20 Nov 2026): an admin's flatten tells the members once, with the admin's reason,
            // through AdminExits; here it goes to the admin chat only (never a second message to the members)
            Long member = r.get("member_tenant") == null || Boolean.TRUE.equals(r.get("by_admin")) ? null
                    : ((Number) r.get("member_tenant")).longValue();
            out.add(new Alert(text + (action.startsWith("KILL_ACCOUNT") ? "\nNew entries stop; exits continue. Check the "
                    + "Accounts page and release the switch there once it is understood."
                    : action.equals("MODE_PAPER_SESSION_LOST") ? "\nThe broker session was lost while LIVE: new signals "
                    + "paper-trade; open LIVE positions keep their broker stop and their exits wait for the next login. "
                    + "Log in again, then switch LIVE again if you want."
                    : action.equals("MODE_PAPER_NO_MARKET_DATA") || action.equals("NO_MARKET_DATA") ? "\nThe broker "
                    + "refuses this app market data (Kite: the app needs the paid Connect plan), so orders cannot be priced: "
                    + "new signals paper-trade. Logging in again does not fix it: upgrade the app, log in, run the canary "
                    + "and switch LIVE again."
                    : action.equals("MODE_PAPER_CANARY_FAILED") ? "\nA canary did not pass on the LIVE broker: new "
                    + "signals paper-trade. Switch LIVE again after a canary passes."
                    : action.equals("ENTRY_TO_PAPER_TWIN") ? "\nThe broker could not take this entry; it was made on the "
                    + "paper twin instead (no real order)."
                    : action.equals("SIGNAL_NOT_FILLED") ? "\nThe signal account's own entry did not fill, so the "
                    + "strategy is not managing this position: it was NOT sold. It keeps its broker stop and the end-of-day "
                    + "square-off; exit it from Positions when you want."
                    : action.equals("DAILY_LOSS_STOP") ? "\nThe daily loss limit (closed + open) is reached: every open "
                    + "position is being sold and no new entries today. It trades again tomorrow."
                    : action.equals("RECONCILIATION_FAILING") ? "\nThe broker's positions and orders cannot be read, so "
                    + "trades placed by hand cannot be seen: new entries are held; exits and broker stops continue. Check "
                    + "the broker login and the broker's own app."
                    : action.equals("RECONCILIATION_RESTORED") ? "\nThe broker can be read again: entries resume."
                    : action.equals("STOP_ENDED") ? "\nThe position's broker stop ended at the broker without selling "
                    + "(cancelled or rejected there). The app places it again (see action); the third time in a day new "
                    + "entries stop. If you cancelled it to sell by hand, use the app's Exit instead."
                    : action.equals("STOP_GAPPED") ? "\nThe stop triggered but the price fell through its limit, so it could "
                    + "not fill: the position was sold at the bid (see result; what is left is tried again)."
                    : action.equals("STOP_TRIGGERED_UNFILLED") ? "\nThe stop triggered and is still resting unfilled. "
                    + "Check the position; exit it from Positions if needed." : ""),
                    member));
        }
        // today's LIVE orders placed since the worker started that filled or were rejected: one message each
        for (Map<String, Object> r : jdbc.queryForList("select e.id, e.role, e.order_side, e.quantity_filled, "
                + "e.average_fill_price, e.status, e.raw_error, e.client_tag, a.display_name, coalesce(p.symbol, '') symbol, "
                + "case when t.trading_control = 'DAILY_SWITCH' then t.id end member_tenant "
                + "from exec.order_execution e join acct.broker_account a on a.id = e.broker_account_id "
                + "join acct.tenant t on t.id = a.tenant_id left join exec.position p on p.entry_trade_intent_id = e.trade_intent_id and p.broker_account_id = "
                + "e.broker_account_id where e.id > ? and a.trade_mode = 'LIVE' and e.status = 'REJECTED' "
                // 17 Nov 2026: fills are said per position by PositionAlerts (BUY / SELL / SOLD), rejections here
                // review 8 Nov 2026: a stop our own guard refused was never sent (the stop's state is alerted elsewhere)
                + "and not (e.role = 'STOP' and e.status = 'REJECTED' and coalesce(e.raw_error, '') like 'LIVE guard:%') "
                + "and (e.updated_at at time zone 'Asia/Kolkata')::date = (now() at time zone 'Asia/Kolkata')::date "
                + "order by e.id", lastOrderCheck)) {
            if (!sent.add("order:" + r.get("id") + ":" + r.get("status"))) {
                continue;
            }
            out.add(new Alert(r.get("display_name") + " (LIVE): " + r.get("role") + " " + r.get("order_side") + " "
                    + r.get("symbol") + " " + r.get("status") + (r.get("status").equals("FILLED") ? " "
                    + r.get("quantity_filled") + " at " + r.get("average_fill_price") : ": " + r.get("raw_error")) + " ("
                    + r.get("client_tag") + ")", r.get("member_tenant") == null ? null
                    : ((Number) r.get("member_tenant")).longValue()));
        }
        return out;
    }
}
