package com.autotrade.trading;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;

import com.autotrade.config.ThresholdConfig;
import com.autotrade.core.build.CodeVersion;
import com.autotrade.core.history.CombinedSessionHistory;
import com.autotrade.core.history.SessionHistory;
import com.autotrade.features.config.FeatureConfig;
import com.autotrade.instruments.InstrumentStore;
import com.autotrade.md.live.ReplayAsLiveFeed;
import com.autotrade.md.store.OwnSessionHistory;
import com.autotrade.md.store.ReferenceStore;
import com.autotrade.md.zt.ZtReadOnlyDataSource;
import com.autotrade.md.zt.ZtSessionHistory;
import com.autotrade.risk.RiskLimits;
import com.autotrade.sim.CostModel;
import com.autotrade.sim.FillModel;
import com.autotrade.strategy.Strategies;
import com.autotrade.strategy.StrategyFactory;
import com.zaxxer.hikari.HikariDataSource;

/**
 * Shadow mode: candidate strategies run on a finished live day's own capture (the same ticks, books and
 * auction data the live session received, so the decisions are the ones they would have made live), on a
 * separate account (SHADOW-1) with the live risk, costs and fills. No order reaches any broker; the result is
 * stored like any replay and summarised for the alerts. Never touches the live session.
 */
final class ShadowRunner {

    static final String ACCOUNT = "SHADOW-1";
    private static final Logger log = LoggerFactory.getLogger(ShadowRunner.class);

    private final TradingProperties properties;
    private final DataSource target;

    ShadowRunner(TradingProperties properties, DataSource target) {
        this.properties = properties;
        this.target = target;
    }

    /** The summaries of the files that ran ({@code null} when none did) and the files that failed, with the reason. */
    record Outcome(String summary, List<String> failed) {
    }

    /**
     * Runs the shadow strategies on {@code session}, each in its own session on the shadow account (so two versions of
     * one strategy can be compared, and none takes another's capital).
     */
    Outcome run(LocalDate session) {
        return run(session, properties.trading().shadowStrategyFiles());
    }

    /**
     * The same for the given strategy files only. A file that fails is reported and the rest still run (one bad file
     * must not cost the other strategies their day); a failed file has no finished session, so {@link #pending} keeps it.
     */
    Outcome run(LocalDate session, List<String> files) {
        if (files == null || files.isEmpty()) {
            return new Outcome(null, List.of());
        }
        List<String> summaries = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        for (String file : files) {
            try {
                summaries.add(runOne(session, List.of(file)));
            } catch (Exception e) {
                log.warn("shadow {} on {} failed: {}", file, session, e.getMessage(), e);
                failed.add(Path.of(file).getFileName() + ": " + e.getMessage());
            }
        }
        return new Outcome(summaries.isEmpty() ? null : String.join("\n\n", summaries), List.copyOf(failed));
    }

    /**
     * The shadow strategy files with no session on {@code session} yet, or only one a restart cut short (STOPPED):
     * the ones the after-close run still has to do. A run interrupted part-way resumes with these.
     */
    List<String> pending(LocalDate session) {
        List<String> files = properties.trading().shadowStrategyFiles();
        if (files == null || files.isEmpty()) {
            return List.of();
        }
        TradeStore store = new TradeStore(target);
        return files.stream().filter(file -> !store.ranWith(ACCOUNT, session, Path.of(file).getFileName().toString()))
                .toList();
    }

    private String runOne(LocalDate session, List<String> files) throws Exception {
        TradingProperties.Trading t = properties.trading();
        List<ThresholdConfig> strategyFiles = files.stream().map(file -> ThresholdConfig.load(Path.of(file))).toList();
        ThresholdConfig featuresFile = ThresholdConfig.load(Path.of(t.featuresFile()));
        com.autotrade.features.config.ExchangeFiles exchangeFiles = com.autotrade.features.config.ExchangeFiles.load(t.exchangeFile());
        ThresholdConfig exchangeFile = exchangeFiles.forSession(session);
        ThresholdConfig costsFile = ThresholdConfig.load(Path.of(t.costsFile()));
        ThresholdConfig riskFile = ThresholdConfig.load(Path.of(t.riskFile()));
        FeatureConfig features = FeatureConfig.from(featuresFile, exchangeFile);
        List<StrategyFactory> strategies = new ArrayList<>();
        Map<String, String> hashes = new LinkedHashMap<>();
        for (ThresholdConfig file : strategyFiles) {
            strategies.add(Strategies.create(file));
        }
        List<ThresholdConfig> all = new ArrayList<>(strategyFiles);
        all.add(featuresFile);
        all.addAll(exchangeFiles.all());                     // every listed file (one run identity), as SessionRunner
        all.addAll(List.of(costsFile, riskFile));
        for (ThresholdConfig file : all) {
            hashes.put(file.sourceName(), file.contentHash());
        }
        TradingProperties.Source s = properties.source();
        try (HikariDataSource zt = ZtReadOnlyDataSource.open(new ZtReadOnlyDataSource.Settings(s.url(), s.username(),
                s.password(), s.passwordFile(), s.passwordKey(), "autotrade-shadow", 2))) {
            ReferenceStore reference = new ReferenceStore(target);
            SessionHistory history = new CombinedSessionHistory(new ZtSessionHistory(zt), new OwnSessionHistory(target),
                    reference);
            history = com.autotrade.md.store.SessionHistories.forFeatures(history, features.barBackfill(), target);   // v12
            TradingSession.Settings settings = new TradingSession.Settings(TradingSession.Mode.PAPER_REPLAY, ACCOUNT,
                    session, t.underlyings(), t.tradeUnderlyingList(), features, history, strategies,
                    RiskLimits.from(riskFile), CostModel.from(costsFile), FillModel.from(costsFile, t.fillModel()),
                    new InstrumentStore(target).latest(session), hashes, CodeVersion.current());
            TradingSession shadow = new TradingSession(settings,
                    new ReplayAsLiveFeed(new OwnCaptureSource(target), session, t.underlyings(), 0), new TradeStore(target));
            Map<String, Object> result = shadow.run();
            log.info("shadow {} on {}: {}", files, session, result);
            return summary(session, files, shadow.status().get("session"), result);
        }
    }

    private String summary(LocalDate session, List<String> files, Object sessionId, Map<String, Object> result) {
        JdbcTemplate jdbc = new JdbcTemplate(target);
        StringBuilder text = new StringBuilder("Shadow " + session + " (" + String.join(", ",
                files.stream().map(f -> Path.of(f).getFileName().toString()).toList()) + "), session " + sessionId + ":\n");
        jdbc.query("select strategy_id, symbol, to_char(opened_at at time zone 'Asia/Kolkata', 'HH24:MI') o, "
                + "to_char(closed_at at time zone 'Asia/Kolkata', 'HH24:MI') c, quantity, lot_size, average_cost, "
                + "average_exit, exit_reason, net from trade.position where session_id = ? and quantity > 0 order by opened_at",
                rs -> {
                    text.append(String.format("• %s %s %s–%s %d lots %.2f → %.2f %s ₹%,.0f%n", rs.getString("strategy_id"),
                            rs.getString("symbol"), rs.getString("o"), rs.getString("c"),
                            rs.getLong("quantity") / Math.max(1, rs.getInt("lot_size")), rs.getDouble("average_cost"),
                            rs.getDouble("average_exit"), rs.getString("exit_reason"), rs.getDouble("net")));
                }, sessionId);
        Object net = result.get("net");
        Long live = jdbc.query("select (summary->>'net')::bigint from trade.session where mode = 'PAPER_LIVE' "
                + "and account = ? and session_date = ? order by id desc limit 1", rs -> rs.next() ? rs.getLong(1) : null,
                properties.trading().account(), session);           // PAPER-1, not the signal source (SIGNAL-1)
        text.append("Shadow net ₹").append(net).append(" · live net ₹").append(live == null ? "–" : live);
        return text.toString();
    }
}
