package com.autotrade.execution;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import javax.sql.DataSource;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.autotrade.account.AccountRole;
import com.autotrade.account.BrokerAccount;
import com.autotrade.account.TradeMode;

/**
 * The trader's BUY CE / BUY PE (user, 9 Nov 2026: "buy the best ATM PE CE ... and when I click EXIT it should exit the
 * order in LIVE/PAPER"). A buy is not a side path: it is one {@code exec.signal_decision} of strategy {@link #STRATEGY}
 * in a copy group the account follows, one MANUAL {@code exec.trade_batch} and one {@code exec.trade_intent} for that
 * account only, written in one transaction and announced like any decision. The account's next turn (at once, woken by
 * the decision) runs it through {@link FollowerSimulator}: every risk check and kill switch, the venue's order rules
 * (marketable limit at the ask + buffer, the rest cancelled after the timeout), LiveGuard on a LIVE account, then the
 * position's broker stop at {@link #STOP_PCT}. Followers never copy it ({@link FanOut} skips the strategy).
 * <p>
 * Choices (user, 9 Nov 2026): follower accounts only (PAPER, DRY_RUN and LIVE; never the signal source), {@link #LOTS}
 * lot, NIFTY or SENSEX at the nearest expiry, "best ATM" = of the strikes around spot (the nearest and one either side),
 * the one with the tightest bid-ask spread among those with a fresh two-sided quote and at least the order's quantity
 * on the ask; a 25 % broker stop. Buys between {@link #FIRST_BUY} and {@link #LAST_BUY} IST; one manual position per
 * index at a time. EXIT ({@link ExecutionLoop#manualExit}) cancels a manual buy not yet run and sells the index's manual
 * position as the per-position Exit does.
 */
public final class ManualOrders {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(ManualOrders.class);

    /** The strategy id of manual orders (P&amp;L, reconciliation and the LIVE risk file's strategy list read it). */
    public static final String STRATEGY = "manual";
    public static final int LOTS = 1;
    /** A chart order's largest size (the account's own lot, capital and loss checks still apply on top). */
    public static final int MAX_LOTS = 10;
    public static final double STOP_PCT = 25;

    /**
     * User 9 Dec 2026: when one lot at {@link #STOP_PCT} does not fit the account's stop-risk room (its day loss limit less
     * the open positions' stops and today's loss), the buy takes one lot with its broker stop tightened to fit, never
     * tighter than this (or the file's pool.min_stop_pct when its pool fits stops); refused only below it.
     */
    public static final double MIN_FITTED_STOP_PCT = 10;

    /** The tightest broker stop a manual buy is fitted to on an account on {@code risk}. */
    public static double fittedStopFloor(FollowerRisk risk) {
        return risk != null && risk.pool() != null && risk.pool().fitsStop() ? risk.pool().minStopPct()
                : MIN_FITTED_STOP_PCT;
    }
    public static final List<String> UNDERLYINGS = List.of("NIFTY", "SENSEX");
    static final LocalTime FIRST_BUY = LocalTime.of(9, 15);
    /**
     * The manual desk's own last buy (and a chart order's latest "valid until"). Main 16 Nov 2026 moved the LIVE last
     * entry into each broker's rules (BrokerRules: ZERODHA 15:10, Kotak Neo and Groww 15:05), and FollowerSimulator
     * refuses every LIVE entry after its account's broker time, manual ones included; this check only answers early.
     */
    static final LocalTime LAST_BUY = LocalTime.of(15, 10);
    /** A quote older than this does not count (the capture may have stopped). */
    static final Duration QUOTE_MAX_AGE = Duration.ofSeconds(30);
    static final Duration SPOT_MAX_AGE = Duration.ofSeconds(60);
    /** A strike whose spread is wider than this is not bought (the "tightest" of three wide books is still wide). */
    static final double MAX_SPREAD_PCT = 5;
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    /** The advisory lock class of an account's manual buy (one buy written at a time per account). */
    private static final int BUY_LOCK_CLASS = 7103;

    /**
     * Why a LIVE manual buy on {@code account} would be refused now, or null (user 7 Dec 2026: "even the manual trade
     * should be eligible for LIVE trade"; 9 Dec 2026: "manual trading is always allowed by any trader account"). The
     * LIVE gates of {@link FollowerSimulator}'s check, so the panel's reason and the buy's refusal say what the follower
     * would: the risk file has LIVE limits, manual is not turned OFF by the owner, and the file's manual day loss
     * (follower-risk v29/v30: Rs 10,000) is not reached. A manual buy is not one of the strategies chosen for LIVE (the
     * file's list, the owner's global list, the account's or today's plan's choice): those choose the system's trades.
     * The day loss counted here is the closed manual positions' net today; the follower's check also marks an open one at
     * the bid (one per index, so a second buy on the other index can still be refused there).
     */
    public static String liveRefusal(DataSource dataSource, BrokerAccount account, FollowerRisk risk, LocalDate day) {
        String file = risk.version();
        if (risk.live() == null) {
            return "its risk file " + file + " has no LIVE limits";
        }
        LiveStrategies live = new LiveStrategies(dataSource);
        if (live.off().contains(STRATEGY)) {
            return "manual is turned OFF by the owner (Strategies)";
        }
        double limit = risk.strategyLimits().dailyLossFor(STRATEGY);
        if (Double.isFinite(limit)) {
            Double net = new JdbcTemplate(dataSource).queryForObject("select coalesce(sum(realised_gross - charges), 0) "
                    + "from exec.position where broker_account_id = ? and strategy_id = ? and status = 'CLOSED' "
                    + "and (closed_at at time zone 'Asia/Kolkata')::date = ?", Double.class, account.id(), STRATEGY,
                    Date.valueOf(day));
            double lost = net == null ? 0 : -net;
            if (lost >= limit) {
                return String.format("manual lost Rs %,.0f today on this account, at or past its own limit of Rs %,.0f "
                        + "(%s): no new manual buy today; exits still work", lost, limit, file);
            }
        }
        return null;
    }

    /** One strike looked at; {@code refusal} says why it cannot be bought (null: it can). */
    public record Candidate(long token, String symbol, double strike, LocalDate expiry, int lotSize, double bid, double ask,
                            long askQuantity, double spreadPct, Instant quoteAt, String refusal) {
    }

    /** The contract a buy would take now: {@code chosen} of {@code candidates}. */
    public record Pick(String underlying, String side, double spot, Instant spotAt, Candidate chosen,
                       List<Candidate> candidates) {

        public String instrumentKey() {
            return InstrumentKeys.normalize(null, chosen.token());
        }
    }

    /** A buy written for the account's turn. */
    public record Placed(long decisionId, long intentId, Pick pick, long quantity, String mode) {
    }

    private final DataSource dataSource;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final KillSwitches kills;
    private final TradingDay tradingDay;
    private Clock clock = Clock.systemUTC();

    public ManualOrders(DataSource dataSource) {
        this.dataSource = dataSource;
        this.jdbc = new JdbcTemplate(dataSource);
        this.transactions = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        this.kills = new KillSwitches(dataSource);
        this.tradingDay = new TradingDay(dataSource);
    }

    /** Tests: the clock of the trading hours and of quote freshness. */
    ManualOrders withClock(Clock clock) {
        this.clock = clock;
        return this;
    }

    // ------------------------------------------------------------------------------------------------- the contract

    /** The best ATM contract of {@code underlying} / {@code side} now; IllegalArgumentException when none can be bought. */
    public Pick pick(String underlying, String side, LocalDate day) {
        return pick(underlying, side, day, LOTS, Map.of());
    }

    /**
     * Why no index price is there (user 25 Nov 2026: before the open the desk said "the market feed is not running", which
     * read as a fault): outside 09:15-15:30 IST on a weekday, or on a weekend, the market is closed; inside those hours the
     * feed is not running. Exchange holidays are not known here and read as the feed not running.
     */
    static String noSpotReason(Instant now) {
        java.time.ZonedDateTime t = now.atZone(IST);
        boolean weekend = t.getDayOfWeek() == java.time.DayOfWeek.SATURDAY || t.getDayOfWeek() == java.time.DayOfWeek.SUNDAY;
        LocalTime time = t.toLocalTime();
        if (weekend || time.isBefore(MARKET_OPEN) || !time.isBefore(MARKET_CLOSE)) {
            return "the market is closed (it trades 09:15-15:30 IST on weekdays)";
        }
        return "the market feed is not running";
    }

    static final LocalTime MARKET_OPEN = LocalTime.of(9, 15);
    static final LocalTime MARKET_CLOSE = LocalTime.of(15, 30);

    /** The contract a buy on {@code account} would take now: a contract the account already holds is not bought again. */
    public Pick pick(BrokerAccount account, String underlying, String side, LocalDate day) {
        return pick(underlying, side, day, LOTS, held(account.id()));
    }

    /**
     * Review 9 Nov 2026: a manual buy of a contract a strategy of the account already holds would share its token, and a
     * late sell is booked against the token's oldest open position, so one could close the other: such a strike is
     * skipped. {@code held}: token -> the strategy holding it.
     */
    Pick pick(String underlying, String side, LocalDate day, int lots, Map<Long, String> held) {
        return pick(underlying, side, day, lots, held, 1);
    }

    /** As above over {@code width} strikes either side of ATM. */
    Pick pick(String underlying, String side, LocalDate day, int lots, Map<Long, String> held, int width) {
        String u = checkUnderlying(underlying);
        String s = checkSide(side);
        Instant now = clock.instant();
        Timestamp quoteFrom = Timestamp.from(now.minus(QUOTE_MAX_AGE));
        // review 9 Nov 2026: both time bounds, so a stopped feed never sends the read back through older chunks
        List<Map<String, Object>> spot = jdbc.queryForList("select price, recv_ts from md.index_tick where underlying = ? "
                + "and session_date = ? and recv_ts > ? and recv_ts <= ? order by recv_ts desc limit 1", u, Date.valueOf(day),
                Timestamp.from(now.minus(SPOT_MAX_AGE)), Timestamp.from(now.plusSeconds(5)));
        if (spot.isEmpty()) {
            throw new IllegalArgumentException("no " + u + " spot in the last " + SPOT_MAX_AGE.toSeconds()
                    + " s: " + noSpotReason(now) + ", nothing bought");
        }
        double price = ((Number) spot.getFirst().get("price")).doubleValue();
        Instant spotAt = ((Timestamp) spot.getFirst().get("recv_ts")).toInstant();
        // the strikes quoted lately at the nearest expiry (the capture follows a band around ATM)
        Timestamp listedFrom = Timestamp.from(now.minus(Duration.ofMinutes(5)));
        LocalDate expiry = jdbc.queryForList("select min(expiry) from md.option_tick where underlying = ? and session_date = ? "
                + "and option_type = ? and expiry >= ? and recv_ts > ?", Date.class, u, Date.valueOf(day), s,
                Date.valueOf(day), listedFrom).stream().filter(java.util.Objects::nonNull).map(Date::toLocalDate)
                .findFirst().orElseThrow(() -> new IllegalArgumentException("no " + u + " " + s
                        + " quotes in the last 5 minutes: the option capture is not running"));
        List<Double> strikes = jdbc.queryForList("select distinct strike from md.option_tick where underlying = ? "
                + "and session_date = ? and option_type = ? and expiry = ? and recv_ts > ? order by strike", Double.class, u,
                Date.valueOf(day), s, Date.valueOf(expiry), listedFrom);
        List<Candidate> candidates = new ArrayList<>();
        for (double strike : aroundSpot(strikes, price, width)) {
            candidates.add(candidate(u, s, day, expiry, strike, quoteFrom, listedFrom, lots, held));
        }
        Candidate best = best(candidates, price);
        if (best == null) {
            StringBuilder why = new StringBuilder("no " + u + " " + s + " near spot " + round(price) + " can be bought now:");
            candidates.forEach(c -> why.append(' ').append(c.symbol()).append(" (").append(c.refusal()).append(");"));
            throw new IllegalArgumentException(why.toString());
        }
        return new Pick(u, s, price, spotAt, best, List.copyOf(candidates));
    }

    // ------------------------------------------------------------------------------------- the automatic choice (2 Dec 2026)

    /**
     * User, 1 Dec 2026: "I just click on buy ce / pe - you just have to decide and trade based on the best". The delta a
     * BUY aims at: between ATM (0.5) and one strike in the money (~0.6): most of the index's move per rupee of premium,
     * less time decay as a share of it than out of the money. A choice, not a forecast (no strike predicts direction).
     */
    public static final double TARGET_DELTA = 0.55;
    /** The share of the account's capital a manual buy may lose at its broker stop (the pool's own cap when it applies). */
    public static final double RISK_PCT = 2;
    /** Strikes either side of ATM the automatic choice looks at (ATM +- 2). */
    static final int AUTO_WIDTH = 2;
    /** The rate in the delta (features.v15 greeks.risk_free_rate) and the expiry's close (the index options' 15:30). */
    static final double RATE = 0.065;
    static final LocalTime EXPIRY_CLOSE = LocalTime.of(15, 30);

    /** A candidate's implied volatility and Greeks (NaN when its price has no implied volatility). */
    public record Greeks(double iv, double delta, double gamma, double thetaPerDay) {
        public static final Greeks NONE = new Greeks(Double.NaN, Double.NaN, Double.NaN, Double.NaN);
    }

    /**
     * What a BUY on the account would do now: the contract (the buyable strike whose delta is nearest {@link #TARGET_DELTA},
     * the tighter spread on a tie), its lots and the reasoning. {@code riskPerLot}: what one lot loses at the broker stop;
     * {@code riskBudget}: what the buy may lose ({@code riskPct} % of {@code capital}). {@code warnings} (user 9 Dec
     * 2026): why the account's turn would refuse it as things stand (the stop-risk room under the loss limit, the day's
     * loss stop), shown before the click.
     */
    public record AutoPick(Pick pick, Map<Long, Greeks> greeks, int lots, double riskPerLot, double riskBudget,
                           double riskPct, double capital, String sizing, List<String> warnings, Plan plan,
                           Double lossRoom, int autoLots, boolean ownLots) {

        public Greeks chosenGreeks() {
            return greeks.getOrDefault(pick.chosen().token(), Greeks.NONE);
        }
    }

    /**
     * The trader's index lines for a buy (user 10 Dec 2026: "build 1, 2 and 6"): the stop (required) and the target
     * (null: none) as index prices. The position is sold when the index reaches either (the execution worker's index-stop
     * and spot-exit watchers, PAPER and LIVE alike); a wider broker stop rests under them for when the worker or the feed
     * is down.
     */
    public record IndexLines(double stop, Double target) {
    }

    /** Who the index lines of a manual buy are set by (the stop and spot-exit tables' set_by). */
    public static final String LINES_ACTOR = "manual-lines";

    /**
     * How a buy's stop works and what it risks, per lot, for the card and the journal. {@code mode} PREMIUM: the broker
     * stop {@code brokerStopPct} % below the price paid is the stop ({@code stopPoints}: about how far the index must
     * move against the position to reach it, by the delta); INDEX: the trader's index stop (and target) lines are, the
     * broker stop a safety net under them. {@code lossPerLot}: the planned loss at the stop (INDEX: the index line's move
     * times the delta plus the spread paid; PREMIUM: the broker stop filled at its limit), what the size is budgeted on;
     * {@code worstPerLot}: the loss if only the broker stop acts, what the account's stop-risk room is checked against;
     * {@code rewardPerLot}: the gain at the target line by the delta less the spread (null: no target).
     */
    public record Plan(String mode, double brokerStopPct, Double indexStop, Double indexTarget, double stopPoints,
                       Double targetPoints, double lossPerLot, double worstPerLot, Double rewardPerLot) {

        /** The reward at the target over the loss at the stop; null without a target. */
        public Double rewardRisk() {
            return rewardPerLot == null || !(lossPerLot > 0) ? null : rewardPerLot / lossPerLot;
        }

        public boolean index() {
            return "INDEX".equals(mode);
        }
    }

    /**
     * The trader's lines checked against the index now, rounded to two decimals; IllegalArgumentException with the
     * reason when they cannot be used: a CE's stop must be below the index (a PE's above) by at least twice the noise
     * buffer ({@link ChartLines#defaultBuffer}), a target beyond the index by more than the buffer, neither more than
     * {@link SpotTargets#MAX_AWAY} from it (a typo).
     */
    static IndexLines checkLines(String underlying, String side, double spot, IndexLines l) {
        double buffer = ChartLines.defaultBuffer(underlying), d = "PE".equals(side) ? -1 : 1;
        Double stop = SpotTargets.level(l.stop());
        if (stop == null) {
            throw new IllegalArgumentException("the index stop: an index price above 0");
        }
        if (d * (spot - stop) < 2 * buffer) {
            throw new IllegalArgumentException(String.format(java.util.Locale.ROOT, "a %s's index stop must be %s the "
                    + "index (%.2f) by at least %.0f points; %.2f is not", side, d > 0 ? "below" : "above", spot, 2 * buffer,
                    stop));
        }
        if (Math.abs(stop / spot - 1) > SpotTargets.MAX_AWAY) {
            throw new IllegalArgumentException(String.format(java.util.Locale.ROOT, "the index stop %.2f is more than %d %% "
                    + "from %s (%.2f): check the level", stop, Math.round(SpotTargets.MAX_AWAY * 100), underlying, spot));
        }
        Double target = l.target() == null ? null : SpotTargets.level(l.target());
        if (l.target() != null && target == null) {
            throw new IllegalArgumentException("the index target: an index price above 0, or none");
        }
        if (target != null) {
            if (d * (target - spot) <= buffer) {
                throw new IllegalArgumentException(String.format(java.util.Locale.ROOT, "a %s's index target must be %s the "
                        + "index (%.2f) by more than %.0f points; %.2f is not", side, d > 0 ? "above" : "below", spot,
                        buffer, target));
            }
            if (Math.abs(target / spot - 1) > SpotTargets.MAX_AWAY) {
                throw new IllegalArgumentException(String.format(java.util.Locale.ROOT, "the index target %.2f is more than "
                        + "%d %% from %s (%.2f): check the level", target, Math.round(SpotTargets.MAX_AWAY * 100),
                        underlying, spot));
            }
        }
        return new IndexLines(stop, target);
    }

    /**
     * The broker stop that rests under an index stop, as a percentage below the price paid (as {@link
     * ChartLines#safetyStopPct}, with the contract's own move to the line): where the option should be when the index
     * reaches the stop line ({@code ask} less {@code lossPerUnit}), less a further 15 %; never closer than 15 % nor
     * wider than 60 %. It fires only if the index stop did not act first.
     */
    static double backstopPct(double ask, double lossPerUnit) {
        if (!(ask > 0)) {
            return 60;
        }
        double atStop = ask - lossPerUnit;
        if (!(atStop > 0)) {
            return 60;
        }
        double pct = 100 * (1 - 0.85 * atStop / ask);
        return Math.round(Math.max(15, Math.min(60, pct)) * 10) / 10.0;
    }

    /** The automatic choice for the account now; IllegalArgumentException when nothing can be bought. */
    public AutoPick autoPick(BrokerAccount account, String underlying, String side, LocalDate day) {
        return autoPick(account, underlying, side, day, (String) null, (IndexLines) null);
    }

    /**
     * How much worse (in delta from the target) the contract the trader confirmed may be than the best now and still be
     * bought (review 2 Dec 2026): two strikes near the same delta swap places as the index ticks, and without this a
     * confirm in that moment was refused again and again.
     */
    static final double KEEP_CONFIRMED_GAP = 0.05;

    /** As above; {@code confirmed} (nullable): kept when still buyable and within {@link #KEEP_CONFIRMED_GAP} of the best. */
    AutoPick autoPick(BrokerAccount account, String underlying, String side, LocalDate day, String confirmed) {
        return autoPick(account, underlying, side, day, confirmed, null);
    }

    /** The automatic choice with the trader's index lines ({@code lines} null: the 25 % premium stop, as before). */
    public AutoPick autoPick(BrokerAccount account, String underlying, String side, LocalDate day, IndexLines lines) {
        return autoPick(account, underlying, side, day, null, lines);
    }

    /**
     * As above with the trader's own lots (user 10 Dec 2026: "Manual trading should allow me to enter or select number of
     * lots"; null: the automatic size): see {@link #autoPick(BrokerAccount, String, String, LocalDate, String, IndexLines,
     * Integer)}.
     */
    public AutoPick autoPick(BrokerAccount account, String underlying, String side, LocalDate day, IndexLines lines,
                             Integer lots) {
        return autoPick(account, underlying, side, day, null, lines, lots);
    }

    AutoPick autoPick(BrokerAccount account, String underlying, String side, LocalDate day, String confirmed,
                      IndexLines lines) {
        return autoPick(account, underlying, side, day, confirmed, lines, null);
    }

    /**
     * As above. With {@code lines} (user 10 Dec 2026) the size is budgeted on the loss at the index stop (its move by the
     * contract's delta, plus the spread paid), and the broker stop under it ({@link #backstopPct}) is what the account's
     * stop-risk room is checked against; without them, the 25 % broker stop is both. {@code want} (user 10 Dec 2026;
     * null: the automatic size) is the trader's own lots, 1 to {@link #MAX_LOTS}: bought as asked within what can be
     * bought at all (the cash and the lots offered at the ask, {@link #capLots}) and the account's stop-risk room, never
     * cut to the risk budget; a size over the budget is said in the warnings.
     */
    AutoPick autoPick(BrokerAccount account, String underlying, String side, LocalDate day, String confirmed,
                      IndexLines lines, Integer want) {
        if (want != null && (want < 1 || want > MAX_LOTS)) {
            throw new IllegalArgumentException("lots: 1 to " + MAX_LOTS);
        }
        String u = checkUnderlying(underlying);
        String s = checkSide(side);
        Map<Long, String> held = held(account.id());
        Pick wide = pick(u, s, day, 1, held, AUTO_WIDTH);           // every buyable strike of ATM +- 2, one lot
        Instant now = clock.instant();
        double years = Math.max(60, java.time.Duration.between(now, wide.chosen().expiry().atTime(EXPIRY_CLOSE)
                .atZone(IST).toInstant()).getSeconds()) / (365.0 * 24 * 3600);
        boolean call = s.equals("CE");
        Map<Long, Greeks> greeks = new LinkedHashMap<>();
        for (Candidate c : wide.candidates()) {
            double mid = (c.bid() + c.ask()) / 2;
            double iv = c.bid() > 0 && c.ask() > 0
                    ? com.autotrade.features.greeks.BlackScholes.impliedVol(call, mid, wide.spot(), c.strike(), years, RATE)
                    : Double.NaN;
            if (Double.isFinite(iv)) {
                var g = com.autotrade.features.greeks.BlackScholes.greeks(call, wide.spot(), c.strike(), years, RATE, iv);
                greeks.put(c.token(), new Greeks(iv, g.delta(), g.gamma(), g.theta()));
            } else {
                greeks.put(c.token(), Greeks.NONE);
            }
        }
        Candidate best = byDelta(wide.candidates(), greeks, wide.spot());
        if (best == null) {
            best = wide.chosen();                                    // no delta anywhere: the tightest spread, as before
        }
        Candidate kept = keepConfirmed(wide.candidates(), greeks, best, confirmed);
        if (kept != null) {
            best = kept;
        }
        // the size: what keeps the loss at the 25 % broker stop within the risk budget; 1 to MAX_LOTS lots, within the
        // capital (90 %, the broker funds' buffer) and what is offered on the ask
        // the equity the account's turn sizes from (capital movements; realised net when compounding), not the bare capital
        double capital = com.autotrade.account.CapitalPolicy.equity(account,
                new com.autotrade.account.AccountStore(dataSource).capitalMovements(account.id(), day),
                realisedNet(account.id(), account.equityFrom(), day));
        double riskPct = RISK_PCT;
        String sizing = RISK_PCT + " % of the capital at the stop";
        FollowerRisk risk = null;
        try {
            risk = FollowerRisk.load(java.nio.file.Path.of(account.riskFile()));
            if (risk.pool() != null && risk.pool().applies(capital)) {
                // v28: a pool fitted to the day's loss: a manual buy (its fixed 25 % stop) risks at most the day's limit
                riskPct = risk.pool().fitsStop() ? Math.min(risk.pool().maxRiskPct(), risk.limits().dailyLossPct())
                        : risk.pool().maxRiskPct();
                sizing = "the small-account pool: " + riskPct + " % of the capital at the stop";
            }
        } catch (RuntimeException e) {
            // an unreadable risk file: the manual 2 %, and the account's turn refuses what its file does not allow
        }
        double lotCost = best.ask() * best.lotSize();
        double offset = risk == null || risk.orders() == null ? 5 : risk.orders().stopLimitOffsetPct();
        Greeks chosen = greeks.getOrDefault(best.token(), Greeks.NONE);
        double absDelta = Double.isFinite(chosen.delta()) && Math.abs(chosen.delta()) > 0 ? Math.abs(chosen.delta())
                : TARGET_DELTA;
        double spreadPaid = Math.max(0, best.ask() - best.bid());          // bought at the ask, sold at the bid
        double brokerStop = STOP_PCT;
        double riskPerLot;                                                  // the planned loss a lot: what the size budgets
        double worstPerLot;                                                 // the broker stop's: what the room checks
        double lossPerUnit = Double.NaN;
        IndexLines checked = lines == null ? null : checkLines(u, s, wide.spot(), lines);
        double dir = call ? 1 : -1;
        if (checked == null) {
            riskPerLot = lotCost * stopShare(STOP_PCT, offset);             // the stop-limit fills up to 5 % below
            worstPerLot = riskPerLot;
        } else {
            double move = dir * (wide.spot() - checked.stop()) + ChartLines.defaultBuffer(u);   // fired a buffer past
            lossPerUnit = absDelta * move + spreadPaid;
            riskPerLot = lossPerUnit * best.lotSize();
            brokerStop = backstopPct(best.ask(), lossPerUnit);
            worstPerLot = lotCost * stopShare(brokerStop, offset);
            sizing = sizing.replace("at the stop", "at the index stop");
        }
        double budget = riskPct / 100 * capital;
        // user 9 Dec 2026: on a broker-routed account the cash is the broker's (its funds as last read today, less the
        // file's buffer), not the allocation; with no reading the account's turn checks the broker's funds itself
        Funds funds = account.tradeMode().needsBrokerFunds() ? brokerFunds(account.id(), day) : null;
        double buffer = risk == null ? 10 : risk.limits().brokerFundsBufferPct();
        double cash = account.tradeMode().needsBrokerFunds()
                ? (funds == null ? Double.POSITIVE_INFINITY : funds.available() * (1 - buffer / 100) / 0.9)
                : capital;
        int lots = lots(lotCost, riskPerLot, budget, cash, best.askQuantity(), best.lotSize());
        if (lots < 1) {
            throw new IllegalArgumentException(funds != null
                    ? String.format("one lot of %s costs %.0f, over the broker's usable funds %.0f (free %.0f less %.0f %%, "
                    + "read %s IST): nothing bought", best.symbol(), lotCost, funds.available() * (1 - buffer / 100),
                    funds.available(), buffer, hhmm(funds.at()))
                    : String.format("one lot of %s costs %.0f, over 90 %% of %s's capital %.0f: nothing bought",
                    best.symbol(), lotCost, account.displayName(), capital));
        }
        List<String> warnings = new ArrayList<>();
        int autoLots = lots;
        if (want != null) {
            int cap = capLots(lotCost, cash, best.askQuantity(), best.lotSize());
            lots = Math.min(want, cap);
            sizing = want <= cap ? String.format("your %d lot(s) (the automatic size would be %d)", want, autoLots)
                    : String.format("your %d lots cut to %d: %s", want, cap, cap >= MAX_LOTS ? MAX_LOTS + " lots at most"
                    : Math.floor(0.9 * cash / lotCost) <= cap ? "what the " + (funds != null ? "broker's usable funds" : "capital")
                    + " can pay for" : "the lots offered at the ask");
            if (lots * riskPerLot > budget) {
                warnings.add(String.format("%d lot(s) lose about Rs %,.0f at the %s: over the Rs %,.0f (%s %% of the "
                        + "capital) that the automatic size of %d lot(s) keeps to", lots, lots * riskPerLot,
                        checked == null ? "broker stop" : "index stop", budget, riskPct, autoLots));
            }
        } else if (riskPerLot > budget) {
            sizing += String.format(" (one lot risks %.0f, over the %.0f budget: one lot, the least)", riskPerLot, budget);
        }
        Double lossRoom = null;                                        // what is left of the day's stop-risk room
        if (risk != null) {
            StopRoom room = stopRoom(account, risk, capital, day);
            if (room != null) {
                lossRoom = Math.max(0, room.room());
                long fit = worstPerLot > 0 ? (long) Math.floor(room.room() / worstPerLot) : lots;
                if (fit >= 1 && fit < lots) {
                    // the account's turn takes fewer lots rather than none ("up to"): the quote says so first
                    sizing += String.format(" (%d lot(s): what the stop-risk room of %.0f allows)", fit, room.room());
                    lots = (int) fit;
                } else if (fit < 1 && fittedStop(lotCost, offset, room.room(), floorFor(risk, lossPerUnit, best.ask())) > 0) {
                    // user 9 Dec 2026: one lot with a tighter broker stop instead of a refusal; said before the click.
                    // With index lines (10 Dec 2026) never tighter than where the option is at the index stop
                    double stop = fittedStop(lotCost, offset, room.room(), floorFor(risk, lossPerUnit, best.ask()));
                    if (checked != null) {
                        brokerStop = Math.min(brokerStop, stop);
                        worstPerLot = lotCost * stopShare(brokerStop, offset);
                    }
                    lots = 1;
                    warnings.add(String.format("one lot only, with its broker stop at about %.1f %% instead of %.0f %%: "
                            + "at %.0f %% one lot risks Rs %,.0f, but only Rs %,.0f of the Rs %,.0f day loss limit is left "
                            + "(open positions' stops Rs %,.0f, lost today Rs %,.0f). Raise the loss limit to at least "
                            + "Rs %,.0f (Accounts page or today's plan) for the full stop", stop,
                            plannedStop(checked, lossPerUnit, best.ask()), plannedStop(checked, lossPerUnit, best.ask()),
                            fullWorst(lotCost, offset, checked, lossPerUnit, best.ask()), Math.max(0, room.room()), room.limit(), room.openStops(), room.lostToday(),
                            Math.ceil((room.limit() + (fullWorst(lotCost, offset, checked, lossPerUnit, best.ask())
                                    - room.room()) / (risk.maxStopRiskPct() / 100)) / 100) * 100));
                } else if (fit < 1) {
                    double need = room.limit() + (worstPerLot - room.room()) / (risk.maxStopRiskPct() / 100);
                    warnings.add(String.format("one lot risks Rs %,.0f at the %.0f %% broker stop, but only Rs %,.0f of "
                            + "the Rs %,.0f day loss limit is left (open positions' stops Rs %,.0f, lost today Rs %,.0f), "
                            + "not enough even with the broker stop at " + floorFor(risk, lossPerUnit, best.ask())
                            + " %%: this buy would be refused. Raise the loss limit to at least Rs %,.0f (Accounts page or "
                            + "today's plan) to take it", worstPerLot, brokerStop, Math.max(0, room.room()), room.limit(),
                            room.openStops(), room.lostToday(), Math.ceil(need / 100) * 100));
                }
            }
        }
        if (dayStopped(account.id(), day)) {
            warnings.add("the day's loss stop fired on this account earlier today: no new buy today (exits still work)");
        }
        Pick pick = new Pick(wide.underlying(), wide.side(), wide.spot(), wide.spotAt(), best, wide.candidates());
        Plan plan;
        if (checked == null) {
            // about how far the index must move against the position for the 25 % stop, by the delta (10 Dec 2026: the
            // card says it, so a premium stop can be compared with the trader's own lines)
            plan = new Plan("PREMIUM", STOP_PCT, null, null,
                    Math.round(STOP_PCT / 100 * best.ask() / absDelta * 10) / 10.0, null, riskPerLot, worstPerLot, null);
        } else {
            Double targetPts = checked.target() == null ? null
                    : Math.round(dir * (checked.target() - wide.spot()) * 100) / 100.0;
            Double reward = targetPts == null ? null : (absDelta * targetPts - spreadPaid) * best.lotSize();
            plan = new Plan("INDEX", brokerStop, checked.stop(), checked.target(),
                    Math.round(dir * (wide.spot() - checked.stop()) * 100) / 100.0, targetPts, riskPerLot, worstPerLot,
                    reward);
        }
        return new AutoPick(pick, greeks, lots, riskPerLot, budget, riskPct, capital, sizing, List.copyOf(warnings), plan,
                lossRoom, autoLots, want != null);
    }

    /** The tightest broker stop a buy is fitted to: the file's floor, with index lines never inside the line's own move. */
    static double floorFor(FollowerRisk risk, double lossPerUnit, double ask) {
        return Math.max(fittedStopFloor(risk), lineFloor(lossPerUnit, ask));
    }

    /**
     * The tightest broker stop under an index stop (10 Dec 2026): the premium the option is expected to lose by the time
     * the index reaches the line, as a percentage of the ask rounded up to half a percent (at most 60); 0 without lines.
     * A broker stop fitted tighter would sell before the trader's line.
     */
    static double lineFloor(double lossPerUnit, double ask) {
        return Double.isFinite(lossPerUnit) && ask > 0 ? Math.min(60, Math.ceil(200 * lossPerUnit / ask) / 2) : 0;
    }

    /** The broker stop a buy plans before any fitting: 25 % (premium) or the backstop under the index line. */
    private static double plannedStop(IndexLines checked, double lossPerUnit, double ask) {
        return checked == null ? STOP_PCT : backstopPct(ask, lossPerUnit);
    }

    /** What one lot loses at the planned (unfitted) broker stop. */
    private static double fullWorst(double lotCost, double offset, IndexLines checked, double lossPerUnit, double ask) {
        return lotCost * stopShare(checked == null ? STOP_PCT : backstopPct(ask, lossPerUnit), offset);
    }

    /**
     * The loosest broker stop (at most {@link #STOP_PCT}, rounded down to 0.5 %) at which one lot costing {@code lotCost}
     * loses at most {@code room} filled at its limit, as the account's turn fits it (charges aside); 0 when even
     * {@code floor} % loses more.
     */
    static double fittedStop(double lotCost, double offsetPct, double room, double floor) {
        if (!(lotCost > 0) || !(room > 0)) {
            return 0;
        }
        double stop = Math.min(STOP_PCT, Math.floor(200 * (1 - (1 - room / lotCost) / (1 - offsetPct / 100))) / 2);
        return stop >= floor ? stop : 0;
    }

    /** The loss share of a position stopped at {@code stopPct} with its stop-limit {@code offsetPct} under the trigger. */
    static double stopShare(double stopPct, double offsetPct) {
        return 1 - (1 - stopPct / 100) * (1 - offsetPct / 100);
    }

    /** The broker's free funds as the engine last read them today (exec.broker_funds_reading, V76). */
    record Funds(double available, Instant at) {
    }

    private Funds brokerFunds(long accountId, LocalDate day) {
        return jdbc.query("select available, read_at from exec.broker_funds_reading where broker_account_id = ? "
                + "and read_at >= ?", rs -> rs.next() ? new Funds(rs.getDouble("available"),
                rs.getTimestamp("read_at").toInstant()) : null, accountId,
                Timestamp.from(day.atStartOfDay(IST).toInstant()));
    }

    /**
     * The stop-risk room as the account's turn counts it (follower-risk v14/v15, {@link FollowerSimulator}): the cap
     * (max_stop_risk_pct_of_daily_loss of the account's own loss limit, else the file's % of the equity), less what the
     * open positions could lose to their broker stops, less today's realised loss when the file counts it. Null when the
     * file does not cap stop risk.
     */
    record StopRoom(double limit, double openStops, double lostToday, double room) {
    }

    private StopRoom stopRoom(BrokerAccount account, FollowerRisk risk, double equity, LocalDate day) {
        if (!risk.capsStopRisk()) {
            return null;
        }
        Double own = jdbc.queryForObject("select daily_loss_limit from acct.broker_account where id = ?", Double.class,
                account.id());
        double limit = own != null && own > 0 ? own : equity * risk.limits().dailyLossPct() / 100;
        double offset = risk.orders() == null ? 0 : risk.orders().stopLimitOffsetPct();
        double defaultStop = risk.orders() == null ? Double.NaN : risk.orders().defaultStopPct();
        double openStops = 0;
        for (Map<String, Object> pos : jdbc.queryForList("select quantity_open, average_entry, stop_pct from exec.position "
                + "where broker_account_id = ? and status = 'OPEN' and quantity_open > 0", account.id())) {
            double stop = pos.get("stop_pct") == null ? defaultStop : ((Number) pos.get("stop_pct")).doubleValue();
            openStops += ((Number) pos.get("quantity_open")).longValue() * ((Number) pos.get("average_entry")).doubleValue()
                    * (Double.isNaN(stop) ? 1 : stopShare(stop, offset));
        }
        double lost = 0;
        if (risk.stopRiskCountsRealised()) {
            Double net = jdbc.queryForObject("select coalesce(sum(realised_gross - charges), 0) from exec.position where "
                    + "broker_account_id = ? and status = 'CLOSED' and (closed_at at time zone 'Asia/Kolkata')::date = ?",
                    Double.class, account.id(), Date.valueOf(day));
            lost = Math.max(0, net == null ? 0 : -net);
        }
        double cap = limit * risk.maxStopRiskPct() / 100;
        return new StopRoom(cap, openStops, lost, cap - openStops - lost);
    }

    /** Whether the day's loss stop already fired on the account (it holds all day, whatever the limit is now). */
    private boolean dayStopped(long accountId, LocalDate day) {
        return Boolean.TRUE.equals(jdbc.queryForObject("select exists (select 1 from exec.audit_log where broker_account_id "
                + "= ? and action = 'DAILY_LOSS_STOP' and (at at time zone 'Asia/Kolkata')::date = ?) or exists (select 1 "
                + "from exec.trade_intent where broker_account_id = ? and reject_code = 'DAILY_LOSS' and (created_at at "
                + "time zone 'Asia/Kolkata')::date = ?)", Boolean.class, accountId, Date.valueOf(day), accountId,
                Date.valueOf(day)));
    }

    /** The confirmed candidate when it is still buyable and its delta within {@link #KEEP_CONFIRMED_GAP} of the best. */
    static Candidate keepConfirmed(List<Candidate> candidates, Map<Long, Greeks> greeks, Candidate best, String confirmed) {
        if (confirmed == null || confirmed.equals(best.symbol())) {
            return null;
        }
        double bestDelta = greeks.getOrDefault(best.token(), Greeks.NONE).delta();
        for (Candidate c : candidates) {
            double d = greeks.getOrDefault(c.token(), Greeks.NONE).delta();
            if (c.symbol().equals(confirmed) && c.refusal() == null && Double.isFinite(d) && Double.isFinite(bestDelta)
                    && deltaGap(d) <= deltaGap(bestDelta) + KEEP_CONFIRMED_GAP + 1e-9) {
                return c;
            }
        }
        return null;
    }

    /** Realised net of the account's closed positions from {@code from} to before {@code until} (as its turn counts it). */
    private double realisedNet(long accountId, LocalDate from, LocalDate until) {
        if (from == null) {
            return 0;
        }
        Double net = jdbc.queryForObject("select coalesce(sum(realised_gross - charges), 0) from exec.position "
                + "where broker_account_id = ? and status = 'CLOSED' and (closed_at at time zone 'Asia/Kolkata')::date >= ? "
                + "and (closed_at at time zone 'Asia/Kolkata')::date < ?", Double.class, accountId, Date.valueOf(from),
                Date.valueOf(until));
        return net == null ? 0 : net;
    }

    /**
     * The lots of an automatic buy: as many as keep the loss at the stop within {@code budget}, at least 1, at most
     * {@link #MAX_LOTS}, within 90 % of {@code capital} and the ask's quantity. 0: one lot costs over 90 % of the capital.
     */
    static int lots(double lotCost, double riskPerLot, double budget, double capital, long askQuantity, int lotSize) {
        int byCash = (int) Math.floor(0.9 * capital / lotCost);
        if (byCash < 1) {
            return 0;
        }
        int byRisk = (int) Math.floor(budget / riskPerLot);
        int byBook = (int) Math.min(MAX_LOTS, askQuantity / Math.max(1, lotSize));
        return Math.max(1, Math.min(MAX_LOTS, Math.min(byRisk, Math.min(byCash, byBook))));
    }

    /**
     * The most lots that can be bought at all (user 10 Dec 2026, the trader's own lots): within 90 % of {@code cash}, the
     * lots offered at the ask and {@link #MAX_LOTS}; at least 1 (the caller has checked one lot is payable).
     */
    static int capLots(double lotCost, double cash, long askQuantity, int lotSize) {
        long byCash = (long) Math.floor(0.9 * cash / lotCost);
        long byBook = askQuantity / Math.max(1, lotSize);
        return (int) Math.max(1, Math.min(MAX_LOTS, Math.min(byCash, byBook)));
    }

    /** How far a delta is from {@link #TARGET_DELTA}, to 0.01: deltas closer than that are a tie (the spread decides). */
    static double deltaGap(double delta) {
        return Math.round(Math.abs(Math.abs(delta) - TARGET_DELTA) * 100) / 100.0;
    }

    /** The buyable candidate whose |delta| is nearest {@link #TARGET_DELTA} (to 0.01; the tighter spread on a tie); null: none. */
    static Candidate byDelta(List<Candidate> candidates, Map<Long, Greeks> greeks, double spot) {
        return candidates.stream().filter(c -> c.refusal() == null)
                .filter(c -> Double.isFinite(greeks.getOrDefault(c.token(), Greeks.NONE).delta()))
                .min(Comparator.<Candidate>comparingDouble(c -> deltaGap(greeks.get(c.token()).delta()))
                        .thenComparingDouble(Candidate::spreadPct).thenComparingDouble(c -> Math.abs(c.strike() - spot)))
                .orElse(null);
    }

    /**
     * The trader's one-click BUY (2 Dec 2026): the automatic choice re-made now; refused when its contract is no longer the
     * one confirmed; the lots confirmed, never more than the choice now allows.
     */
    public Placed buyAuto(BrokerAccount account, long copyGroupId, String underlying, String side, String expectedSymbol,
                          int confirmedLots, String actor, LocalDate day) {
        return buyAuto(account, copyGroupId, underlying, side, expectedSymbol, confirmedLots, actor, day, null);
    }

    /**
     * As above with the trader's index lines (user 10 Dec 2026; null: the 25 % premium stop): the decision carries them
     * (index_stop, index_target) and the broker stop under them ({@link Plan#brokerStopPct}); the account's turn gives
     * the filled position its index stop and spot exit ({@link FollowerSimulator}). Each buy is written to the journal
     * ({@link ManualJournal}) after it commits; a journal failure is logged and never undoes the buy.
     */
    public Placed buyAuto(BrokerAccount account, long copyGroupId, String underlying, String side, String expectedSymbol,
                          int confirmedLots, String actor, LocalDate day, IndexLines lines) {
        return buyAuto(account, copyGroupId, underlying, side, expectedSymbol, confirmedLots, actor, day, lines, false);
    }

    /**
     * As above; {@code ownLots} (user 10 Dec 2026): {@code confirmedLots} are the trader's own, so the choice is re-made
     * with them ({@link #autoPick} with {@code want}) rather than cut to the automatic size.
     */
    public Placed buyAuto(BrokerAccount account, long copyGroupId, String underlying, String side, String expectedSymbol,
                          int confirmedLots, String actor, LocalDate day, IndexLines lines, boolean ownLots) {
        AutoPick auto = autoPick(account, underlying, side, day, expectedSymbol, lines, ownLots ? confirmedLots : null);
        int lots = Math.max(1, Math.min(confirmedLots, auto.lots()));
        String s = side == null ? "" : side.trim().toUpperCase(java.util.Locale.ROOT);
        Plan plan = auto.plan();
        Map<String, Double> extra = new LinkedHashMap<>();
        String linesNote = "";
        if (plan.index()) {
            extra.put("index_stop", plan.indexStop());
            linesNote = ", index stop " + plan.indexStop();
            if (plan.indexTarget() != null) {
                extra.put("index_target", plan.indexTarget());
                linesNote += ", target " + plan.indexTarget();
            }
            linesNote += ", broker stop " + plan.brokerStopPct() + " %";
            // the account's turn never fits the broker stop inside the index line (FollowerSimulator.enterFixed)
            extra.put("min_stop_pct", lineFloor(plan.lossPerLot() / auto.pick().chosen().lotSize(),
                    auto.pick().chosen().ask()));
        }
        Placed placed = buy(account, copyGroupId, underlying, side, expectedSymbol, actor, day, lots, plan.brokerStopPct(),
                "manual BUY " + s + " (auto: delta " + round(Math.abs(auto.chosenGreeks().delta())) + ", " + lots
                        + (auto.ownLots() ? " lot(s), the trader's" : " lot(s)") + linesNote + ") by " + actor, "MANUAL:" + account.id() + ":" + UUID.randomUUID(),
                auto.pick(), extra);
        try {
            new ManualJournal(dataSource).record(account, placed, auto, lots, actor, day, clock.instant());
        } catch (RuntimeException e) {
            log.warn("account {} ({}): manual buy {} not written to the journal: {}", account.id(), account.displayName(),
                    placed.intentId(), e.toString());
        }
        return placed;
    }

    /**
     * Moves (or sets) the index stop of the account's open manual position {@code positionId} to {@code level} (user 10 Dec
     * 2026: the stop line of a manual buy is dragged on the chart like a line order's): refused when the index is already
     * at or beyond it (that is Exit now), when it is more than {@link SpotTargets#MAX_AWAY} from the index, when no recent
     * index price is known, or while the stop is selling. A stop may move past the entry (a trail). Returns the stop.
     */
    public SpotTargets.View moveIndexStop(BrokerAccount account, long positionId, double level, String actor) {
        Map<String, Object> pos = jdbc.queryForList("select underlying, option_side, symbol from exec.position where id = ? and "
                + "broker_account_id = ? and strategy_id = ? and status = 'OPEN' and quantity_open > 0", positionId,
                account.id(), STRATEGY).stream().findFirst().orElseThrow(() -> new IllegalArgumentException("no open manual "
                        + "position " + positionId + " on " + account.displayName()));
        String u = (String) pos.get("underlying"), side = (String) pos.get("option_side");
        Double rounded = SpotTargets.level(level);
        if (rounded == null) {
            throw new IllegalArgumentException("the index stop: an index price above 0");
        }
        SpotTargets stops = SpotTargets.stops(dataSource);
        SpotTargets.Spot spot = stops.latest(u);
        if (spot == null || spot.ageSeconds() > SpotTargets.STALE.toSeconds()) {
            throw new IllegalArgumentException("no recent " + u + " price: the stop cannot be checked or watched; nothing moved");
        }
        SpotTargets.Direction against = "CE".equals(side) ? SpotTargets.Direction.DOWN : SpotTargets.Direction.UP;
        if (SpotTargets.reached(against, spot.price(), rounded)) {
            throw new IllegalArgumentException(String.format(java.util.Locale.ROOT, "%s is %.2f now, already %s %.2f: that "
                    + "stop would sell at once; use Exit", u, spot.price(), against == SpotTargets.Direction.DOWN
                    ? "at or below" : "at or above", rounded));
        }
        if (Math.abs(rounded / spot.price() - 1) > SpotTargets.MAX_AWAY) {
            throw new IllegalArgumentException(String.format(java.util.Locale.ROOT, "%.2f is more than %d %% from %s (%.2f): "
                    + "check the level", rounded, Math.round(SpotTargets.MAX_AWAY * 100), u, spot.price()));
        }
        java.util.Optional<SpotTargets.View> before = stops.view(positionId);
        // set_by stays the manual lines' (the sale is named as a manual buy's stop); who moved it is in the audit
        if (!stops.setStop(account.id(), positionId, u, side, rounded, null, LINES_ACTOR)) {
            throw new IllegalArgumentException("the index stop is selling this position now: wait for the sale");
        }
        kills.audit(account, actor, "MANUAL_INDEX_STOP", Map.of("position", positionId, "symbol", pos.get("symbol"),
                "level", rounded, "was", before.map(v -> (Object) v.level()).orElse("none"), "spot", spot.price()));
        return stops.view(positionId).orElseThrow();
    }

    /**
     * The open manual positions of {@code accounts} on {@code underlying} with their index stop and target (the
     * chart draws them, 10 Dec 2026). Only stops and targets still at work are given.
     */
    public List<Map<String, Object>> openLines(List<Long> accounts, String underlying) {
        if (accounts.isEmpty()) {
            return List.of();
        }
        String in = String.join(",", java.util.Collections.nCopies(accounts.size(), "?"));
        List<Object> args = new ArrayList<>(accounts);
        args.add(0, STRATEGY);
        args.add(1, checkUnderlying(underlying));
        return jdbc.queryForList("select p.id \"positionId\", p.broker_account_id \"accountId\", a.display_name account, "
                + "a.trade_mode mode, p.symbol, p.option_side side, p.quantity_open quantity, p.average_entry entry, "
                + "s.spot_level::float8 stop, s.status \"stopStatus\", t.spot_level::float8 target, t.status \"targetStatus\" "
                + "from exec.position p join acct.broker_account a on a.id = p.broker_account_id "
                + "left join exec.position_spot_stop s on s.position_id = p.id and s.status in ('WAITING', 'FIRING', 'SELLING') "
                + "left join exec.position_spot_target t on t.position_id = p.id and t.status in ('WAITING', 'FIRING', 'SELLING') "
                + "where p.strategy_id = ? and p.underlying = ? and p.status = 'OPEN' and p.quantity_open > 0 "
                + "and p.broker_account_id in (" + in + ") order by p.id", args.toArray());
    }

    /** The strike nearest {@code spot} (the lower one on a tie) and one either side of it, ascending. */
    static List<Double> aroundSpot(List<Double> strikes, double spot) {
        return aroundSpot(strikes, spot, 1);
    }

    /** The strike nearest {@code spot} and {@code width} either side of it, ascending. */
    static List<Double> aroundSpot(List<Double> strikes, double spot, int width) {
        List<Double> sorted = strikes.stream().sorted().toList();
        if (sorted.isEmpty()) {
            return List.of();
        }
        int atm = 0;
        for (int i = 1; i < sorted.size(); i++) {
            if (Math.abs(sorted.get(i) - spot) < Math.abs(sorted.get(atm) - spot)) {
                atm = i;
            }
        }
        return sorted.subList(Math.max(0, atm - width), Math.min(sorted.size(), atm + width + 1));
    }

    /** The buyable candidate with the tightest spread (the nearer to spot on a tie); null when none is buyable. */
    static Candidate best(List<Candidate> candidates, double spot) {
        return candidates.stream().filter(c -> c.refusal() == null)
                .min(Comparator.comparingDouble(Candidate::spreadPct).thenComparingDouble(c -> Math.abs(c.strike() - spot)))
                .orElse(null);
    }

    private Candidate candidate(String underlying, String side, LocalDate day, LocalDate expiry, double strike,
                                Timestamp quoteFrom, Timestamp listedFrom, int lots, Map<Long, String> held) {
        List<Map<String, Object>> rows = jdbc.queryForList("select instrument_token, symbol, lot_size, bid_px[1] bid, "
                + "ask_px[1] ask, (select coalesce(sum(q), 0) from unnest(ask_qty) q) ask_qty, recv_ts from md.option_tick "
                + "where underlying = ? and session_date = ? and option_type = ? and expiry = ? and strike = ? "
                + "and recv_ts > ? order by recv_ts desc limit 1", underlying, Date.valueOf(day), side, Date.valueOf(expiry),
                strike, listedFrom);
        Map<String, Object> r = rows.getFirst();                        // the strike was listed from these rows
        long token = ((Number) r.get("instrument_token")).longValue();
        String symbol = (String) r.get("symbol");
        int lotSize = r.get("lot_size") == null ? lotSizeOf(token) : ((Number) r.get("lot_size")).intValue();
        double bid = r.get("bid") == null ? 0 : ((Number) r.get("bid")).doubleValue();
        double ask = r.get("ask") == null ? 0 : ((Number) r.get("ask")).doubleValue();
        long askQty = ((Number) r.get("ask_qty")).longValue();
        Instant at = ((Timestamp) r.get("recv_ts")).toInstant();
        double spread = bid > 0 && ask >= bid ? 100 * (ask - bid) / ((ask + bid) / 2) : Double.NaN;   // locked book: 0
        String refusal = null;
        if (held.containsKey(token)) {
            refusal = "held by this account's " + held.get(token);
        } else if (at.isBefore(quoteFrom.toInstant())) {
            refusal = "last quote " + ist(at);
        } else if (!(bid > 0) || !(ask > 0) || ask < bid) {
            refusal = "no two-sided quote";
        } else if (lotSize <= 0) {
            refusal = "lot size unknown";
        } else if (askQty < (long) lots * lotSize) {
            refusal = "only " + askQty + " offered, " + (long) lots * lotSize + " needed";
        } else if (spread > MAX_SPREAD_PCT) {
            refusal = String.format(java.util.Locale.ROOT, "spread %.1f %% over %.0f %%", spread, MAX_SPREAD_PCT);
        }
        return new Candidate(token, symbol, strike, expiry, lotSize, bid, ask, askQty,
                Double.isNaN(spread) ? Double.NaN : round(spread), at, refusal);
    }

    /** The account's open positions' tokens and the strategy of each. */
    private Map<Long, String> held(long accountId) {
        Map<Long, String> held = new java.util.HashMap<>();
        jdbc.query("select instrument_token, strategy_id from exec.position where broker_account_id = ? and status <> "
                + "'CLOSED'", (org.springframework.jdbc.core.RowCallbackHandler) rs -> held.put(rs.getLong(1),
                rs.getString(2)), accountId);
        return held;
    }

    private int lotSizeOf(long token) {
        String key = InstrumentKeys.normalize(null, token);
        return jdbc.queryForList("select i.lot_size from ref.instrument i join ref.instrument_snapshot s on s.id = "
                + "i.snapshot_id where i.instrument_key = ? order by s.snapshot_date desc, s.id desc limit 1", Integer.class,
                key).stream().findFirst().orElse(0);
    }

    // ------------------------------------------------------------------------------------------------- the buy

    /**
     * Writes the buy for the account's turn; IllegalArgumentException when it is refused before anything is written.
     * {@code expectedSymbol} (the contract the trader confirmed; null = any): refused when the best ATM is now another.
     */
    public Placed buy(BrokerAccount account, long copyGroupId, String underlying, String side, String expectedSymbol,
                      String actor, LocalDate day) {
        return buy(account, copyGroupId, underlying, side, expectedSymbol, actor, day, LOTS);
    }

    /** {@code lots}: tests only (a partial fill needs more than one lot); the UI's buy is {@link #LOTS}. */
    Placed buy(BrokerAccount account, long copyGroupId, String underlying, String side, String expectedSymbol, String actor,
               LocalDate day, int lots) {
        String s = side == null ? "" : side.trim().toUpperCase(java.util.Locale.ROOT);
        return buy(account, copyGroupId, underlying, side, expectedSymbol, actor, day, lots, STOP_PCT,
                "manual BUY " + s + " by " + actor, "MANUAL:" + account.id() + ":" + UUID.randomUUID());
    }

    /**
     * The buy, as the panel's buy and a chart order's entry ({@link ChartOrderEngine}, 14 Nov 2026) write it: {@code lots}
     * lots ({@link #MAX_LOTS} at most), the broker stop {@code stopPct} % below the price paid, {@code reason} on the
     * decision (the position's entry note), {@code idempotencyKey} the decision's key (a chart order's entry is written
     * once: a second write of the same key fails and writes nothing).
     */
    public Placed buy(BrokerAccount account, long copyGroupId, String underlying, String side, String expectedSymbol,
                      String actor, LocalDate day, int lots, double stopPct, String reason, String idempotencyKey) {
        return buy(account, copyGroupId, underlying, side, expectedSymbol, actor, day, lots, stopPct, reason, idempotencyKey,
                null, Map.of());
    }

    /**
     * As above; {@code chosen} (non-null): the automatic choice's pick ({@link #buyAuto}), not the spread's; {@code extra}:
     * more of the decision's context (the index lines).
     */
    private Placed buy(BrokerAccount account, long copyGroupId, String underlying, String side, String expectedSymbol,
                       String actor, LocalDate day, int lots, double stopPct, String reason, String idempotencyKey,
                       Pick chosen, Map<String, Double> extra) {
        if (lots < 1 || lots > MAX_LOTS) {
            throw new IllegalArgumentException("lots: 1 to " + MAX_LOTS);
        }
        if (!(stopPct > 0) || stopPct >= 100) {
            throw new IllegalArgumentException("the broker stop must be between 0 and 100 % below the price paid");
        }
        String u = checkUnderlying(underlying);
        String s = checkSide(side);
        if (account.role() != AccountRole.FOLLOWER_TRADE) {
            throw new IllegalArgumentException(account.displayName() + " is a signal source: manual orders are for "
                    + "follower accounts");
        }
        if (!account.enabled()) {
            throw new IllegalArgumentException(account.displayName() + " is disabled");
        }
        refuseMirror(jdbc, account);
        if (account.tradeMode() == TradeMode.LIVE && !account.liveTradingEnabled()) {
            throw new IllegalArgumentException(account.displayName() + " is LIVE without its live switch: nothing sent");
        }
        LocalTime time = LocalTime.ofInstant(clock.instant(), IST);
        if (day.equals(LocalDate.ofInstant(clock.instant(), IST))
                && (time.isBefore(FIRST_BUY) || !time.isBefore(LAST_BUY))) {
            throw new IllegalArgumentException("manual buys only from " + FIRST_BUY + " to " + LAST_BUY
                    + " IST (square-off 15:20)");
        }
        String notTarget = notEntryTarget(account, day);
        if (notTarget != null) {
            throw new IllegalArgumentException(notTarget);
        }
        if (expectedSymbol == null || expectedSymbol.isBlank()) {
            // review 9 Nov 2026: never "whatever is best now" unseen; the trader confirms the contract
            throw new IllegalArgumentException("confirm the contract to buy (symbol) first");
        }
        refuseIfBusy(account, u, day);
        Pick pick = chosen != null ? chosen : pick(u, s, day, lots, held(account.id()));
        Candidate c = pick.chosen();
        if (!expectedSymbol.equals(c.symbol())) {
            throw new IllegalArgumentException("the best contract is now " + c.symbol() + " (you confirmed " + expectedSymbol
                    + "): confirm again");
        }
        String key = InstrumentKeys.normalize(null, c.token());
        String killed = kills.engaged(account, STRATEGY, key);
        if (killed != null) {
            kills.audit(account, actor, "MANUAL_BUY_REFUSED", Map.of("symbol", c.symbol(), "kill_switch", killed));
            throw new IllegalArgumentException("kill switch engaged (" + killed + "): nothing sent");
        }
        long quantity = (long) lots * c.lotSize();
        String idempotency = idempotencyKey;
        Instant now = clock.instant();
        Map<String, Double> context = new LinkedHashMap<>();
        context.put("fixed_lots", (double) lots);
        context.put("strategy_lots", (double) lots);
        context.put("intended_lots", (double) lots);
        context.put("stop_pct", stopPct);
        if (chosen != null) {
            context.put("lots_up_to", 1.0);           // the one-click buy: fewer lots when the stop-risk room is less
        }
        context.putAll(extra);
        long[] ids = transactions.execute(tx -> {
            // review 9 Nov 2026: two clicks (two tabs) both passed the checks above and wrote two buys; one account's buys
            // are written one at a time and checked again under the lock
            jdbc.query("select pg_advisory_xact_lock(?, ?)", (org.springframework.jdbc.core.RowCallbackHandler) rs -> { },
                    BUY_LOCK_CLASS, (int) account.id());
            refuseIfBusy(account, u, day);
            // the decision's notification is delivered at commit, with its batch and intent already there
            new SignalDecisionStore(dataSource).insert(new SignalDecision(copyGroupId, 0, day, now, STRATEGY, 0, u,
                    SignalDecision.Action.ENTER, s, null, "MANUAL", reason, c.token(), key,
                    c.symbol(), c.lotSize(), c.ask(), quantity * c.ask(), Double.NaN, lots, idempotency, context));
            long decision = jdbc.queryForObject("select id from exec.signal_decision where idempotency_key = ?", Long.class,
                    idempotency);
            long batch = jdbc.queryForObject("insert into exec.trade_batch (tenant_id, copy_group_id, signal_decision_id, "
                    + "source, idempotency_key, status) values (?, ?, ?, 'MANUAL', ?, 'FANNED_OUT') returning id", Long.class,
                    account.tenantId(), copyGroupId, decision, idempotency);
            long intent = jdbc.queryForObject("insert into exec.trade_intent (tenant_id, trade_batch_id, broker_account_id, "
                    + "broker_type, execution_mode, strategy_id, priority, underlying, action, option_side, instrument_token, "
                    + "symbol, quantity, state, idempotency_key) values (?, ?, ?, ?, ?, ?, 0, ?, 'ENTER', ?, ?, ?, ?, "
                    + "'CREATED', ?) returning id", Long.class, account.tenantId(), batch, account.id(),
                    account.brokerType().name(), account.tradeMode().name(), STRATEGY, u, s, c.token(), c.symbol(), quantity,
                    idempotency + ":" + account.id());
            return new long[] {decision, intent};
        });
        Map<String, Object> audit = new LinkedHashMap<>();
        audit.put("intent", ids[1]);
        audit.put("symbol", c.symbol());
        audit.put("quantity", quantity);
        audit.put("mode", account.tradeMode().name());
        audit.put("bid", c.bid());
        audit.put("ask", c.ask());
        audit.put("spread_pct", c.spreadPct());
        audit.put("spot", round(pick.spot()));
        kills.audit(account, actor, "MANUAL_BUY", audit);
        return new Placed(ids[0], ids[1], pick, quantity, account.tradeMode().name());
    }

    /**
     * A DAILY_SWITCH workspace takes entries only on its entry target now (the chosen paper account, or the chosen
     * broker's paper twin unless the day is LIVE there): any other of its accounts is refused here, before anything is
     * written (code review 9 Nov 2026: {@code idle} let a twin on a LIVE day, or a real account still holding a position
     * on a PAPER day, through, and the turn then rejected the written buy as TARGET_CHANGED). Null = may take a buy.
     * Replayed days (another date than today) are left alone, as {@link FollowerSimulator} does.
     */
    /**
     * A mirror account (V49) shows another account's trades and takes none of its own: a manual buy or a chart order on
     * it would be a position its own views never show, so it is refused before anything is written.
     */
    public static void refuseMirror(org.springframework.jdbc.core.JdbcTemplate jdbc, BrokerAccount account) {
        String mirrorOf = jdbc.queryForList("select mirror_of from acct.broker_account where id = ?", String.class,
                account.id()).stream().filter(java.util.Objects::nonNull).findFirst().orElse(null);
        if (mirrorOf != null) {
            throw new IllegalArgumentException(account.displayName() + " mirrors " + mirrorOf
                    + " and takes no trades of its own: nothing sent");
        }
    }

    public String notEntryTarget(BrokerAccount account, LocalDate day) {
        if (!day.equals(TradingDay.today()) || !tradingDay.dailySwitch(account.tenantId())) {
            return null;
        }
        Long target = tradingDay.entryTargetNow(account.tenantId());
        if (Long.valueOf(account.id()).equals(target)) {
            return null;
        }
        String name = target == null ? null : jdbc.queryForList("select display_name from acct.broker_account where id = ?",
                String.class, target).stream().findFirst().orElse(String.valueOf(target));
        return account.displayName() + " is not its workspace's entry account now (" + (name == null
                ? "trading is Off today" : "entries go to " + name) + "): nothing sent";
    }

    /**
     * Refused while the account holds a manual position of the index or has today's manual buy of it not run to its end
     * (CREATED: not yet taken, or its broker orders waiting for a session). A buy whose outcome is unknown at the broker
     * engages the account's kill switch, which refuses the next one by itself.
     */
    private void refuseIfBusy(BrokerAccount account, String underlying, LocalDate day) {
        List<String> held = jdbc.queryForList("select symbol from exec.position where broker_account_id = ? and strategy_id = ? "
                + "and underlying = ? and status <> 'CLOSED'", String.class, account.id(), STRATEGY, underlying);
        if (!held.isEmpty()) {
            throw new IllegalArgumentException(account.displayName() + " already holds manual " + held.getFirst()
                    + ": EXIT it first");
        }
        List<String> working = jdbc.queryForList("select symbol from exec.trade_intent where broker_account_id = ? "
                + "and strategy_id = ? and underlying = ? and action = 'ENTER' and state = 'CREATED' "
                + "and (created_at at time zone 'Asia/Kolkata')::date = ?", String.class, account.id(), STRATEGY, underlying,
                Date.valueOf(day));
        if (!working.isEmpty()) {
            throw new IllegalArgumentException("a manual " + underlying + " buy is still working (" + working.getFirst()
                    + ")");
        }
    }

    // ------------------------------------------------------------------------------------------------- EXIT

    /**
     * Manual buys of the account that sent nothing yet (CREATED without an order: the turn has not taken them) are
     * cancelled; {@code underlying} null = every index. Run on the account's lane, so no turn is taking them at the same
     * moment. Review 9 Nov 2026: an intent stays CREATED while its orders wait at the broker for a session (or after a
     * worker stopped mid-entry); it is never cancelled here (its broker order would live on, untracked): it is reported,
     * and the next turn resumes it by its tag, books what filled with its stop, and EXIT then sells that. Returns the lines.
     */
    public List<String> cancelNotRun(BrokerAccount account, String underlying, String actor) {
        return cancelNotRun(account, underlying, actor, null);
    }

    /** As {@link #cancelNotRun}, of the one buy {@code entryIntent} when given (a chart order's own; second review). */
    public List<String> cancelNotRun(BrokerAccount account, String underlying, String actor, Long entryIntent) {
        List<String> cancelled = jdbc.queryForList("update exec.trade_intent i set state = 'CANCELLED', reject_code = "
                + "'MANUAL_EXIT', reject_reason = 'EXIT before the buy ran', updated_at = now() where i.broker_account_id = ? "
                + "and i.strategy_id = ? and i.action = 'ENTER' and i.state = 'CREATED' and (? or i.underlying = ?) "
                + "and (?::bigint is null or i.id = ?) "
                + "and not exists (select 1 from exec.order_execution e where e.trade_intent_id = i.id) returning i.symbol",
                String.class, account.id(), STRATEGY, underlying == null, underlying == null ? "" : underlying, entryIntent,
                entryIntent);
        if (!cancelled.isEmpty()) {
            kills.audit(account, actor, "MANUAL_BUY_CANCELLED", Map.of("symbols", cancelled));
        }
        List<String> lines = new ArrayList<>();
        cancelled.forEach(symbol -> lines.add(symbol + ": buy cancelled before it was sent"));
        jdbc.queryForList("select i.symbol from exec.trade_intent i where i.broker_account_id = ? and i.strategy_id = ? "
                + "and i.action = 'ENTER' and i.state = 'CREATED' and (? or i.underlying = ?) and (?::bigint is null or "
                + "i.id = ?) and exists (select 1 from exec.order_execution e where e.trade_intent_id = i.id)", String.class,
                account.id(), STRATEGY, underlying == null, underlying == null ? "" : underlying, entryIntent, entryIntent)
                .forEach(symbol -> lines.add(symbol + ": the buy is at the broker and its outcome is not known yet (no "
                        + "broker session?); once it shows filled, EXIT again, or cancel it in the broker's app"));
        return lines;
    }

    /** The account's open manual positions ({@code underlying} null = every index), oldest first. */
    public List<Long> openPositions(long accountId, String underlying) {
        return openPositions(accountId, underlying, null);
    }

    /** As {@link #openPositions}, of the one buy {@code entryIntent} when given (a chart order's own; second review). */
    public List<Long> openPositions(long accountId, String underlying, Long entryIntent) {
        return jdbc.queryForList("select id from exec.position where broker_account_id = ? and strategy_id = ? "
                + "and status <> 'CLOSED' and quantity_open > 0 and (? or underlying = ?) and (?::bigint is null or "
                + "entry_trade_intent_id = ?) order by opened_at, id", Long.class, accountId, STRATEGY, underlying == null,
                underlying == null ? "" : underlying, entryIntent, entryIntent);
    }

    /**
     * A chart order's exit (14 Nov 2026): one EXIT decision of {@link #STRATEGY} and one EXIT intent for this account only,
     * for its open manual position of {@code underlying}, written in one transaction and announced like any decision. The
     * account's turn sells it as it sells any strategy's exit: the broker stop released first (what it sold is booked,
     * never sold twice), then a limit at the bid, chased and retried. {@code reason} becomes the position's exit reason.
     * The decision's price is the contract's latest bid in our capture (a PAPER account fills at it); IllegalArgumentException
     * when the account holds no manual position of the index. Returns the intent id.
     */
    public long exit(BrokerAccount account, long copyGroupId, String underlying, String actor, LocalDate day, String reason,
                     String idempotencyKey) {
        return exit(account, copyGroupId, underlying, actor, day, reason, idempotencyKey, null);
    }

    /**
     * As {@link #exit}, selling exactly {@code positionId} when given (a chart order's own position; review 16 Nov 2026,
     * D9: the oldest manual position of the index was sold, which a panel buy opened in the second after the chart
     * order's position closed could be); refused when that position is not open.
     */
    public long exit(BrokerAccount account, long copyGroupId, String underlying, String actor, LocalDate day, String reason,
                     String idempotencyKey, Long positionId) {
        String u = checkUnderlying(underlying);
        List<Map<String, Object>> held = jdbc.queryForList("select p.id, p.option_side, p.instrument_token, p.instrument_key, "
                + "p.symbol, p.quantity_open, d.lot_size from exec.position p join exec.trade_intent i on i.id = "
                + "p.entry_trade_intent_id join exec.trade_batch b on b.id = i.trade_batch_id join exec.signal_decision d on "
                + "d.id = b.signal_decision_id where p.broker_account_id = ? and p.strategy_id = ? and p.underlying = ? "
                + "and p.status <> 'CLOSED' and p.quantity_open > 0 and (?::bigint is null or p.id = ?) "
                + "order by p.opened_at, p.id limit 1", account.id(), STRATEGY, u, positionId, positionId);
        if (held.isEmpty()) {
            throw new IllegalArgumentException(account.displayName() + (positionId == null ? " holds no manual " + u
                    + " position" : "'s position #" + positionId + " is not open"));
        }
        Map<String, Object> p = held.getFirst();
        long token = ((Number) p.get("instrument_token")).longValue();
        String key = InstrumentKeys.normalize((String) p.get("instrument_key"), token);
        String symbol = (String) p.get("symbol");
        String side = (String) p.get("option_side");
        long quantity = ((Number) p.get("quantity_open")).longValue();
        int lotSize = p.get("lot_size") == null ? lotSizeOf(token) : ((Number) p.get("lot_size")).intValue();
        Instant now = clock.instant();
        double bid = jdbc.queryForList("select bid_px[1] from md.option_tick where instrument_token = ? and session_date = ? "
                + "and recv_ts > ? and recv_ts <= ? order by recv_ts desc limit 1", Double.class, token, Date.valueOf(day),
                Timestamp.from(now.minus(QUOTE_MAX_AGE)), Timestamp.from(now.plusSeconds(5))).stream()
                .filter(java.util.Objects::nonNull).findFirst().orElse(Double.NaN);
        if (Double.isNaN(bid) && account.tradeMode() == TradeMode.PAPER) {
            // code review 15 Nov 2026: a PAPER account fills at the decision's price; without one the turn rejects the exit
            // (NO_EXIT_PRICE), so nothing is written and the caller tries again
            throw new IllegalArgumentException("no bid for " + symbol + " in the last " + QUOTE_MAX_AGE.toSeconds()
                    + " s: a PAPER exit needs one");
        }
        int lots = lotSize > 0 ? (int) Math.max(1, quantity / lotSize) : 1;
        Map<String, Double> context = new LinkedHashMap<>();
        context.put("quantity", (double) quantity);
        long intent = transactions.execute(tx -> {
            new SignalDecisionStore(dataSource).insert(new SignalDecision(copyGroupId, 0, day, now, STRATEGY, 0, u,
                    SignalDecision.Action.EXIT, side, null, "MANUAL", reason, token, key, symbol, lotSize, bid,
                    Double.NaN, Double.NaN, lots, idempotencyKey, context));
            long decision = jdbc.queryForObject("select id from exec.signal_decision where idempotency_key = ?", Long.class,
                    idempotencyKey);
            long batch = jdbc.queryForObject("insert into exec.trade_batch (tenant_id, copy_group_id, signal_decision_id, "
                    + "source, idempotency_key, status) values (?, ?, ?, 'MANUAL', ?, 'FANNED_OUT') returning id", Long.class,
                    account.tenantId(), copyGroupId, decision, idempotencyKey);
            return jdbc.queryForObject("insert into exec.trade_intent (tenant_id, trade_batch_id, broker_account_id, "
                    + "broker_type, execution_mode, strategy_id, priority, underlying, action, option_side, instrument_token, "
                    + "symbol, quantity, state, idempotency_key) values (?, ?, ?, ?, ?, ?, 0, ?, 'EXIT', ?, ?, ?, ?, "
                    + "'CREATED', ?) returning id", Long.class, account.tenantId(), batch, account.id(),
                    account.brokerType().name(), account.tradeMode().name(), STRATEGY, u, side, token, symbol, quantity,
                    idempotencyKey + ":" + account.id());
        });
        Map<String, Object> audit = new LinkedHashMap<>();
        audit.put("intent", intent);
        audit.put("symbol", symbol);
        audit.put("quantity", quantity);
        audit.put("bid", Double.isNaN(bid) ? null : bid);
        audit.put("reason", reason);
        kills.audit(account, actor, "MANUAL_EXIT", audit);
        return intent;
    }

    // ------------------------------------------------------------------------------------------------- the panel

    /**
     * Today's manual buys of the account, newest first: the intent's state (and why it was refused), its orders (role,
     * state, filled of requested, average price) and its position (open quantity, entry, exit reason).
     */
    public List<Map<String, Object>> today(long accountId, LocalDate day) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> i : jdbc.queryForList("select i.id, i.underlying, i.option_side, i.symbol, i.quantity, "
                + "i.execution_mode, i.state, i.reject_code, i.reject_reason, i.created_at, d.reason from exec.trade_intent i "
                + "join exec.trade_batch b on b.id = i.trade_batch_id join exec.signal_decision d on d.id = "
                + "b.signal_decision_id where i.broker_account_id = ? and i.strategy_id = ? and d.session_date = ? "
                + "order by i.id desc limit 20", accountId, STRATEGY, Date.valueOf(day))) {
            long intent = ((Number) i.get("id")).longValue();
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("intentId", intent);
            row.put("underlying", i.get("underlying"));
            row.put("side", i.get("option_side"));
            row.put("symbol", i.get("symbol"));
            row.put("quantity", i.get("quantity"));
            row.put("mode", i.get("execution_mode"));
            row.put("state", i.get("state"));
            row.put("rejectCode", i.get("reject_code"));
            row.put("rejectReason", i.get("reject_reason"));
            row.put("requested", ist(((Timestamp) i.get("created_at")).toInstant()));
            row.put("by", i.get("reason"));
            List<Map<String, Object>> orders = new ArrayList<>();
            for (Map<String, Object> o : jdbc.queryForList("select role, order_side, status, quantity_requested, "
                    + "quantity_filled, limit_price, trigger_price, average_fill_price, raw_error, updated_at from "
                    + "exec.order_execution where trade_intent_id = ? and broker_account_id = ? order by id", intent,
                    accountId)) {
                Map<String, Object> order = new LinkedHashMap<>();
                order.put("role", o.get("role"));
                order.put("side", o.get("order_side"));
                order.put("status", o.get("status"));
                order.put("requested", o.get("quantity_requested"));
                order.put("filled", o.get("quantity_filled"));
                order.put("limit", o.get("limit_price"));
                order.put("trigger", o.get("trigger_price"));
                order.put("average", o.get("average_fill_price"));
                order.put("error", o.get("raw_error"));
                order.put("at", ist(((Timestamp) o.get("updated_at")).toInstant()));
                orders.add(order);
            }
            row.put("orders", orders);
            jdbc.queryForList("select id, quantity_open, average_entry, status, exit_reason, realised_gross, charges "
                    + "from exec.position where entry_trade_intent_id = ? and broker_account_id = ?", intent, accountId)
                    .stream().findFirst().ifPresent(p -> {
                        Map<String, Object> position = new LinkedHashMap<>();
                        position.put("id", p.get("id"));
                        position.put("open", p.get("quantity_open"));
                        position.put("entry", p.get("average_entry"));
                        position.put("status", p.get("status"));
                        position.put("exitReason", p.get("exit_reason"));
                        position.put("gross", p.get("realised_gross"));
                        position.put("charges", p.get("charges"));
                        row.put("position", position);
                    });
            out.add(row);
        }
        return out;
    }

    // ------------------------------------------------------------------------------------------------- helpers

    private static String checkUnderlying(String underlying) {
        String u = underlying == null ? "" : underlying.trim().toUpperCase(java.util.Locale.ROOT);
        if (!UNDERLYINGS.contains(u)) {
            throw new IllegalArgumentException("index: NIFTY or SENSEX");
        }
        return u;
    }

    private static String checkSide(String side) {
        String s = side == null ? "" : side.trim().toUpperCase(java.util.Locale.ROOT);
        if (!s.equals("CE") && !s.equals("PE")) {
            throw new IllegalArgumentException("side: CE or PE");
        }
        return s;
    }

    private static String hhmm(Instant at) {
        return LocalTime.ofInstant(at, IST).format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"));
    }

    private static String ist(Instant at) {
        return at.atZone(IST).toLocalDateTime().toString();
    }

    private static double round(double v) {
        return Math.round(v * 100) / 100.0;
    }
}
