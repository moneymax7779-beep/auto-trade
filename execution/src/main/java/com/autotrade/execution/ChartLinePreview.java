package com.autotrade.execution;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import javax.sql.DataSource;

import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The dry fan-out behind a chart line's ticket (plan docs/plans/2026-11-28-chart-line-live-plan.md section 4.3): for every
 * enabled subscription to {@value ChartLineStore#STRATEGY}, what a PAPER or a LIVE line would do on that account, worked
 * out from the same rules the fan-out and the follower apply (read-only, nothing is written):
 * <ul>
 *   <li>a PAPER line: PAPER books trade it; any other account takes nothing (its paper twin trades it where the twin
 *       subscribes);</li>
 *   <li>a LIVE line: PAPER books on paper, DRY_RUN accounts simulated, a LIVE account LIVE only when LIVE trading is on
 *       for it and chart-line is in its effective LIVE list (risk file, the owner's list, the account's choice, V35),
 *       at its risk file's chart-line lot ceiling (v22 live.max_lots).</li>
 * </ul>
 * The follower still checks everything again at the entry (capital, kill switches, loss limits, broker session).
 */
public final class ChartLinePreview {

    /** One subscriber: {@code outcome} PAPER, DRY_RUN, LIVE or NONE, and why. */
    public record Target(long accountId, String account, String broker, String mode, String outcome, Integer maxLots,
                         String why) {

        public Map<String, Object> toMap() {
            Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("accountId", accountId);
            m.put("account", account);
            m.put("broker", broker);
            m.put("mode", mode);
            m.put("outcome", outcome);
            m.put("maxLots", maxLots);
            m.put("why", why);
            return m;
        }
    }

    private final JdbcTemplate jdbc;
    private final LiveStrategies liveStrategies;
    private final KillSwitches kills;
    private final com.autotrade.account.AccountStore accounts;

    public ChartLinePreview(DataSource dataSource) {
        this.jdbc = new JdbcTemplate(dataSource);
        this.liveStrategies = new LiveStrategies(dataSource);
        this.kills = new KillSwitches(dataSource);
        this.accounts = new com.autotrade.account.AccountStore(dataSource);
    }

    /** Every enabled chart-line subscriber and what a line of {@code mode} (PAPER or LIVE) would do there. */
    public List<Target> resolve(String mode) {
        boolean live = "LIVE".equals(mode);
        List<Target> out = new ArrayList<>();
        boolean off = liveStrategies.off().contains(ChartLineStore.STRATEGY);
        for (Map<String, Object> a : jdbc.queryForList("select a.id, a.display_name, a.broker_type, a.risk_file, "
                + "a.live_trading_enabled, a.trade_mode as account_mode, coalesce(s.mode_override, a.trade_mode) as mode "
                + "from acct.strategy_subscription s "
                + "join acct.broker_account a on a.id = s.broker_account_id where s.strategy_id = ? and s.enabled "
                + "and a.enabled and a.account_role = 'FOLLOWER_TRADE' and a.mirror_of is null order by a.id",
                ChartLineStore.STRATEGY)) {
            long id = ((Number) a.get("id")).longValue();
            String name = (String) a.get("display_name");
            String broker = (String) a.get("broker_type");
            String accountMode = (String) a.get("mode");
            // review 28 Nov 2026: what the follower's check refuses is shown as nothing (V35 OFF, a kill switch, a real
            // account whose subscription is overridden to PAPER: check() takes a PAPER line on a PAPER account only)
            if (off) {
                out.add(new Target(id, name, broker, accountMode, "NONE", null, "chart-line is turned OFF (Strategies)"));
                continue;
            }
            String killed = accounts.byId(id).map(acc -> kills.engaged(acc, ChartLineStore.STRATEGY, null)).orElse(null);
            if (killed != null) {
                out.add(new Target(id, name, broker, accountMode, "NONE", null, "a kill switch is engaged: " + killed));
                continue;
            }
            if ("PAPER".equals(accountMode) && !"PAPER".equals(a.get("account_mode"))) {
                out.add(new Target(id, name, broker, accountMode, "NONE", null, "a real account with a PAPER override "
                        + "takes no chart line (its paper twin does, if it subscribes)"));
                continue;
            }
            if ("PAPER".equals(accountMode)) {
                out.add(new Target(id, name, broker, accountMode, "PAPER", null, "a paper book"));
            } else if (!live) {
                out.add(new Target(id, name, broker, accountMode, "NONE", null,
                        "a PAPER line reaches paper books only (this account's paper twin takes it if it subscribes)"));
            } else if ("DRY_RUN".equals(accountMode)) {
                out.add(new Target(id, name, broker, accountMode, "DRY_RUN", maxLots(a), "orders simulated"));
            } else if (!Boolean.TRUE.equals(a.get("live_trading_enabled"))) {
                out.add(new Target(id, name, broker, accountMode, "NONE", null, "LIVE trading is not enabled on it"));
            } else {
                FollowerRisk risk;
                try {
                    risk = FollowerRisk.load(Path.of((String) a.get("risk_file")));
                } catch (RuntimeException e) {
                    out.add(new Target(id, name, broker, accountMode, "NONE", null, "its risk file is not readable"));
                    continue;
                }
                List<String> effective = liveStrategies.effective(id, risk);
                if (!effective.contains(ChartLineStore.STRATEGY)) {
                    out.add(new Target(id, name, broker, accountMode, "NONE", null, "chart-line is not in its LIVE list ("
                            + risk.version() + ", the owner's and the account's choice)"));
                } else {
                    out.add(new Target(id, name, broker, accountMode, "LIVE",
                            risk.strategyLimits().maxLotsFor(ChartLineStore.STRATEGY), risk.version()));
                }
            }
        }
        return out;
    }

    private static Integer maxLots(Map<String, Object> account) {
        try {
            return FollowerRisk.load(Path.of((String) account.get("risk_file"))).strategyLimits()
                    .maxLotsFor(ChartLineStore.STRATEGY);
        } catch (RuntimeException e) {
            return null;
        }
    }
}
