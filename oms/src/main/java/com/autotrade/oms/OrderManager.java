package com.autotrade.oms;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;

import com.autotrade.broker.BrokerGateway;
import com.autotrade.broker.BrokerPosition;
import com.autotrade.broker.ExpirySettlement;
import com.autotrade.broker.OrderRequest;
import com.autotrade.broker.OrderSide;
import com.autotrade.broker.OrderType;
import com.autotrade.broker.OrderUpdate;
import com.autotrade.core.event.OptionTick;
import com.autotrade.core.time.MarketTime;
import com.autotrade.risk.RiskCheck;
import com.autotrade.risk.RiskDecision;
import com.autotrade.risk.RiskEngine;
import com.autotrade.risk.RiskLimits;
import com.autotrade.sim.CostModel;
import com.autotrade.sim.Side;
import com.autotrade.strategy.OptionSide;
import com.autotrade.strategy.PositionView;

/**
 * Runs one account's positions (one per strategy and underlying, or a call and a put for a
 * straddle) on a broker.
 *
 * <ul>
 *   <li>Entries and adds are risk-checked, priced as marketable limits (ask + buffer ticks), sliced
 *       to the freeze quantity, and cancelled if unfilled after the entry timeout.</li>
 *   <li>Every filled quantity is covered by a resting stop-limit sell at the premium stop below
 *       the average cost; it is resized after each add.</li>
 *   <li>An exit first cancels the stop and any working entries, and sells only after those cancels
 *       are confirmed, so a stop and an exit can never both sell. Unfilled exits are re-priced at
 *       the new bid and finally priced well through it.</li>
 *   <li>{@link #reconcile()} compares positions with the broker; a mismatch engages the global
 *       kill switch.</li>
 *   <li>A straddle's two legs carry no resting stops; on every quote their combined bid is compared
 *       with the combined premium paid, and both legs are closed at the target or the stop. A leg
 *       whose entry does not fill is re-priced at the new ask every exit-chase interval (up to the
 *       exit-chase limit); a leg that never fills closes the other leg, so no naked leg is kept.</li>
 *   <li>A-358 (PAPER only): {@link #enterShortStraddle} sells a call and a put to open. Every short branch keys on
 *       {@link ManagedPosition#direction} == SHORT: the entry is a SELL limit at the bid minus the entry buffer, the
 *       risk file's short margin is the capital in use, the pair is bought back when its combined ask reaches the stop
 *       above the combined credit, exits are BUY limits at the ask plus the exit buffer, and settlement buys back at
 *       intrinsic value. The long path is unchanged.</li>
 * </ul>
 */
public final class OrderManager implements Consumer<OrderUpdate> {

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyMMdd");
    private static final double FINAL_EXIT_DISCOUNT = 0.95;
    private static final Map<String, String> ROLE_CODES = Map.of("ENTRY", "B", "STOP", "S", "EXIT", "X");

    private record Role(ManagedPosition position, String role) {
    }

    /**
     * A straddle's combined exit: fractions above / below the combined premium paid. {@code shortLegs} (A-358): the legs
     * were sold, so the stop is the combined ask {@code stop} above the credit and the target (if any) the ask
     * {@code target} below it.
     */
    private record Bracket(double target, double stop, boolean shortLegs) {
        Bracket(double target, double stop) {
            this(target, stop, false);
        }
    }

    private final String account;
    private final String orderPrefix;
    private final String strategy;
    private final String dayCode;
    private final LocalDate session;
    private final BrokerGateway broker;
    private final RiskEngine risk;
    private final RiskLimits limits;
    private final CostModel costs;
    private final double stopFraction;
    private final Supplier<Instant> clock;
    private final OmsListener listener;
    private final Map<String, ManagedPosition> live = new LinkedHashMap<>();
    private final List<ManagedPosition> closed = new ArrayList<>();
    private final Map<String, Role> roles = new HashMap<>();
    private final Deque<Instant> recentOrders = new ArrayDeque<>();
    private final Set<String> terminal = new HashSet<>();
    private static final System.Logger log = System.getLogger(OrderManager.class.getName());
    private final Map<Long, double[]> lastQuotes = new HashMap<>();
    /** risk v12: the latest ask ladder of every option seen (prices, quantities). */
    private final Map<Long, OptionTick> lastBooks = new HashMap<>();
    /** risk v12: cumulative traded quantity samples of every option seen, for the last-minute traded premium. */
    private final Map<Long, java.util.ArrayDeque<double[]>> volumeSamples = new HashMap<>();
    private final Map<Long, Double> lastDeltas = new HashMap<>();
    private final Map<String, Bracket> brackets = new HashMap<>();
    private int sequence;

    /**
     * @param orderPrefix unique per trading session (e.g. account and session id), so client order
     *                    ids never repeat across runs; the broker treats a repeated id as a duplicate
     */
    public OrderManager(String account, String orderPrefix, String strategy, LocalDate session, BrokerGateway broker,
                        RiskEngine risk, CostModel costs, double stopPct, Supplier<Instant> clock, OmsListener listener) {
        this.account = account;
        this.orderPrefix = orderPrefix;
        this.strategy = strategy;
        this.session = session;
        this.dayCode = session.format(DAY);
        this.broker = broker;
        this.risk = risk;
        this.limits = risk.limits();
        this.costs = costs;
        this.stopFraction = stopPct / 100.0;
        this.clock = clock;
        this.listener = listener;
        broker.onUpdate(this);
    }

    // ---------------------------------------------------------------- strategy-facing

    /** The default strategy's position (single-strategy callers). */
    public synchronized PositionView view(String underlying) {
        return view(strategy, underlying);
    }

    /** What {@code strategyId} holds in {@code underlying} (never another strategy's position). */
    public synchronized PositionView view(String strategyId, String underlying) {
        List<ManagedPosition> held = positionsOf(strategyId, underlying);
        int closedToday = 0;
        for (ManagedPosition position : closed) {
            if (position.strategy.equals(strategyId) && position.underlying.equals(underlying) && position.boughtQuantity > 0) {
                closedToday++;
            }
        }
        if (held.isEmpty()) {
            return PositionView.flat(closedToday);
        }
        ManagedPosition position = held.getFirst();
        double[] quote = lastQuotes.get(position.contract.token());
        double bid = quote == null || !(quote[0] > 0) ? Double.NaN : quote[0];
        List<PositionView.Leg> legs = new ArrayList<>();
        for (ManagedPosition leg : held) {
            double[] legQuote = lastQuotes.get(leg.contract.token());
            legs.add(new PositionView.Leg(leg.side, leg.contract.strike(), leg.quantity, leg.averageCost,
                    legQuote == null || !(legQuote[0] > 0) ? Double.NaN : legQuote[0],
                    legQuote == null || !(legQuote[1] > 0) ? Double.NaN : legQuote[1]));
        }
        return new PositionView(true, position.side, position.lots(), position.averageCost, position.openedAt, bid,
                closedToday, valueRatio(held), List.copyOf(legs));
    }

    /**
     * Exchange cash settlement of an option expiring today at {@code price} (its intrinsic value) for every live position
     * in it, when the broker settles itself (the paper broker; a real broker's are settled by the exchange): the
     * position's working sells (a short's working buys, A-358) fill at that price, or one is placed first, and it closes
     * as {@code EXPIRY_SETTLEMENT}.
     */
    public synchronized void settleAtExpiry(long token, double price) {
        if (!(broker instanceof ExpirySettlement settlement)) {
            return;
        }
        boolean held = false;
        for (ManagedPosition position : List.copyOf(live.values())) {
            if (position.contract.token() != token) {
                continue;
            }
            held = true;
            exit(position, "EXPIRY_SETTLEMENT");             // places the sell unless an exit already works
            position.exitReason = "EXPIRY_SETTLEMENT";
        }
        // a second round fills the sell an exit places only once settlement cancelled its working entry orders
        for (int round = 0; round < 2 && held; round++) {
            settlement.settle(token, price);
            held = live.values().stream().anyMatch(p -> p.contract.token() == token);
        }
    }

    /**
     * What {@code legs} are worth at their bids over what they cost (short legs, A-358: what buying them back at the
     * asks costs over the credit received); NaN while any leg is not fully open or unquoted.
     */
    private double valueRatio(List<ManagedPosition> legs) {
        double paid = 0;
        double value = 0;
        for (ManagedPosition leg : legs) {
            if (leg.state != ManagedPosition.State.OPEN || !working(leg.entryOrders).isEmpty()
                    || leg.pendingEntryQuantity > 0) {
                return Double.NaN;
            }
            double[] quote = lastQuotes.get(leg.contract.token());
            double mark = leg.isShort() ? (quote != null ? quote[1] : leg.lastAsk) : (quote != null ? quote[0] : leg.lastBid);
            paid += leg.averageCost * leg.quantity;
            value += mark * leg.quantity;
        }
        return paid > 0 && value >= 0 ? value / paid : Double.NaN;
    }

    /** Buys {@code lots} to open a position with the default premium stop; returns the risk decision. */
    public synchronized RiskDecision enter(String underlying, OptionSide side, Contract contract, int lots, String stage,
                                           MarketContext market) {
        return enter(strategy, underlying, side, contract, lots, stage, market, Double.NaN);
    }

    public synchronized RiskDecision enter(String underlying, OptionSide side, Contract contract, int lots, String stage,
                                           MarketContext market, double stopPct) {
        return enter(strategy, underlying, side, contract, lots, stage, market, stopPct);
    }

    /**
     * Buys {@code lots} for {@code strategyId} to open a position; {@code stopPct} is this position's
     * resting premium stop (percent below average cost), NaN for the default. Risk limits (open
     * positions, lots per underlying, order rate, daily loss) count every strategy's positions.
     */
    public synchronized RiskDecision enter(String strategyId, String underlying, OptionSide side, Contract contract,
                                           int lots, String stage, MarketContext market, double stopPct) {
        if (!positionsOf(strategyId, underlying).isEmpty()) {
            return reject(strategyId, underlying, "ENTER", strategyId + " already holds a position in " + underlying);
        }
        RiskDecision decision = riskCheck(strategyId, underlying, false, lots, lotsHeld(underlying), contract, market, null,
                lots * contract.lotSize() * askOf(contract), live.size());
        if (!decision.approved()) {
            return reject(strategyId, underlying, "ENTER " + side, decision.reason());
        }
        ManagedPosition position = new ManagedPosition(strategyId, underlying, side, contract, clock.get());
        position.stopFraction = Double.isNaN(stopPct) ? stopFraction : stopPct / 100.0;
        live.put(position.key(), position);
        buy(position, lots, stage);
        return decision;
    }

    /**
     * A-283: closes {@code strategyId}'s position in {@code underlying} when its bid reaches {@code targetPct} above or
     * {@code stopPct} below its average cost, checked on every quote (the straddle bracket, one leg).
     */
    public synchronized void bracket(String strategyId, String underlying, double targetPct, double stopPct) {
        brackets.put(key(strategyId, underlying), new Bracket(targetPct / 100.0, stopPct / 100.0));
    }

    /**
     * Buys a call and a put together for {@code strategyId}: as many lots of each as {@code premiumBudget}
     * pays for at the current asks, capped by the capital not already in use. Neither leg gets a
     * resting stop; the pair is closed when its combined bid reaches {@code targetPct} above or
     * {@code stopPct} below the combined premium paid (checked on every quote).
     */
    public synchronized RiskDecision enterStraddle(String strategyId, String underlying, Contract call, Contract put,
                                                   double premiumBudget, String stage, MarketContext market,
                                                   double targetPct, double stopPct) {
        if (!positionsOf(strategyId, underlying).isEmpty()) {
            return reject(strategyId, underlying, "ENTER STRADDLE", strategyId + " already holds a position in "
                    + underlying);
        }
        double callAsk = askOf(call);
        double putAsk = askOf(put);
        if (!(callAsk > 0) || !(putAsk > 0)) {
            return reject(strategyId, underlying, "ENTER STRADDLE", "no ask for " + call.symbol() + " / " + put.symbol());
        }
        double perLot = (callAsk + putAsk) * call.lotSize();
        double free = limits.capital() - premiumInUse();
        int lots = (int) Math.floor(Math.min(premiumBudget, free) / perLot);
        if (lots < 1) {
            return reject(strategyId, underlying, "ENTER STRADDLE", String.format(
                    "capital: %.0f free, one lot of each leg costs %.0f", free, perLot));
        }
        int held = lotsHeld(underlying);
        RiskDecision decision = riskCheck(strategyId, underlying, false, lots, held, call, market, null,
                lots * perLot, live.size());
        if (decision.approved()) {
            decision = riskCheck(strategyId, underlying, false, lots, held + lots, put, market, null, 0, live.size() + 1);
        }
        if (!decision.approved()) {
            return reject(strategyId, underlying, "ENTER STRADDLE", decision.reason());
        }
        for (Contract contract : List.of(call, put)) {
            OptionSide side = contract == call ? OptionSide.CE : OptionSide.PE;
            ManagedPosition leg = new ManagedPosition(strategyId, underlying, side, contract, clock.get(), side.name());
            leg.stopFraction = 0;
            live.put(leg.key(), leg);
            buy(leg, lots, stage);
        }
        brackets.put(key(strategyId, underlying), new Bracket(targetPct / 100.0, stopPct / 100.0));
        return decision;
    }

    /**
     * A-358 (PAPER only): sells {@code lots} of a call and a put together for {@code strategyId}, each as a SELL limit at
     * the bid minus the entry buffer. The risk file must allow shorts ({@code shorts.margin_per_lot}, {@code shorts.max_lots});
     * {@code lots} x the margin per lot is the capital this position ties up (the capital check and every later entry's
     * free capital count it). Neither leg gets a resting stop; the pair is bought back when its combined ask reaches
     * {@code stopPct} above the combined credit (checked on every quote). No target: the strategy exits it, or it settles.
     */
    public synchronized RiskDecision enterShortStraddle(String strategyId, String underlying, Contract call, Contract put,
                                                        int lots, String stage, MarketContext market, double stopPct) {
        if (!positionsOf(strategyId, underlying).isEmpty()) {
            return reject(strategyId, underlying, "SELL STRADDLE", strategyId + " already holds a position in "
                    + underlying);
        }
        if (!limits.shortsAllowed()) {
            return reject(strategyId, underlying, "SELL STRADDLE",
                    "short selling is not enabled: the risk file has no shorts.margin_per_lot / shorts.max_lots");
        }
        if (lots < 1 || lots > limits.maxShortLots()) {
            return reject(strategyId, underlying, "SELL STRADDLE", String.format(
                    "%d lots short is over the risk file's shorts.max_lots %d", lots, limits.maxShortLots()));
        }
        if (!(stopPct > 0)) {
            return reject(strategyId, underlying, "SELL STRADDLE", "a short straddle needs a stop above its credit");
        }
        double callBid = bidOf(call);
        double putBid = bidOf(put);
        if (!(callBid > 0) || !(putBid > 0)) {
            return reject(strategyId, underlying, "SELL STRADDLE", "no bid for " + call.symbol() + " / " + put.symbol());
        }
        double margin = lots * limits.shortMarginPerLot();
        Instant openedAt = clock.get();                     // one instant for both legs: risk v13 counts the pair as one trade
        int held = lotsHeld(underlying);
        RiskDecision decision = riskCheck(strategyId, underlying, false, lots, held, call, market, null, margin, live.size());
        if (decision.approved()) {
            decision = riskCheck(strategyId, underlying, false, lots, held + lots, put, market, null, 0, live.size() + 1);
        }
        if (!decision.approved()) {
            return reject(strategyId, underlying, "SELL STRADDLE", decision.reason());
        }
        for (Contract contract : List.of(call, put)) {
            OptionSide side = contract == call ? OptionSide.CE : OptionSide.PE;
            ManagedPosition leg = new ManagedPosition(strategyId, underlying, side, contract, openedAt, side.name());
            leg.direction = ManagedPosition.Direction.SHORT;
            leg.margin = margin / 2;                       // the pair ties up the margin; each leg carries half
            leg.stopFraction = 0;
            live.put(leg.key(), leg);
            sell(leg, lots, stage);
        }
        brackets.put(key(strategyId, underlying), new Bracket(Double.NaN, stopPct / 100.0, true));
        return decision;
    }

    public synchronized RiskDecision add(String underlying, int lots, String stage, MarketContext market) {
        return add(strategy, underlying, lots, stage, market);
    }

    public synchronized RiskDecision add(String strategyId, String underlying, int lots, String stage,
                                         MarketContext market) {
        ManagedPosition position = live.get(key(strategyId, underlying) + "|");
        if (position == null || (position.state != ManagedPosition.State.OPEN
                && position.state != ManagedPosition.State.OPENING)) {
            return reject(strategyId, underlying, "ADD", "no open position to add to");
        }
        RiskDecision decision = riskCheck(strategyId, underlying, true, lots, lotsHeld(underlying), position.contract, market,
                position, lots * position.contract.lotSize() * askOf(position.contract), live.size());
        if (!decision.approved()) {
            return reject(strategyId, underlying, "ADD", decision.reason());
        }
        buy(position, lots, stage);
        return decision;
    }

    /**
     * Pyramid protection: fixes, before the first add, the rupees {@code strategyId}'s position may lose at its
     * stop to what it risks now (held quantity × average cost × stop fraction). Every later stop is placed so
     * the whole position still loses no more than that: average cost − cap ÷ quantity, never lower than the
     * plain stop. Later calls keep the first cap.
     */
    public synchronized void capRiskAtFirstEntry(String strategyId, String underlying) {
        ManagedPosition position = live.get(key(strategyId, underlying) + "|");
        if (position == null || position.riskCap > 0 || position.stopFraction <= 0 || position.quantity <= 0) {
            return;
        }
        position.riskCap = position.quantity * position.averageCost * position.stopFraction;
    }

    /** Closes the default strategy's position; always allowed. */
    public synchronized void exit(String underlying, String reason) {
        exit(strategy, underlying, reason);
    }

    /** Closes {@code strategyId}'s position in {@code underlying} (both legs of a straddle); always allowed. */
    public synchronized void exit(String strategyId, String underlying, String reason) {
        for (ManagedPosition position : positionsOf(strategyId, underlying)) {
            exit(position, reason);
        }
    }

    private void exit(ManagedPosition position, String reason) {
        position.pendingEntryQuantity = 0;     // risk v12: no further entry slices once an exit starts
        if (position.state == ManagedPosition.State.CANCELLING_FOR_EXIT
                || position.state == ManagedPosition.State.EXITING || position.state == ManagedPosition.State.CLOSED) {
            return;
        }
        position.exitReason = reason;
        position.state = ManagedPosition.State.CANCELLING_FOR_EXIT;
        for (String id : working(position.stopOrders)) {
            broker.cancel(id);
        }
        for (String id : working(position.entryOrders)) {
            broker.cancel(id);
        }
        maybeSellAfterCancels(position);
    }

    /**
     * True when {@code strategyId} holds (or is still entering) a position in {@code underlying} that no exit has started
     * on (the admin exit desk's engine exit, 23 Nov 2026: an exit already under way, or none, is answered, not repeated).
     */
    public synchronized boolean holds(String strategyId, String underlying) {
        for (ManagedPosition position : positionsOf(strategyId, underlying)) {
            if (position.state == ManagedPosition.State.OPENING || position.state == ManagedPosition.State.OPEN) {
                return true;
            }
        }
        return false;
    }

    public synchronized void exitAll(String reason) {
        for (ManagedPosition position : List.copyOf(live.values())) {
            exit(position.strategy, position.underlying, reason);
        }
    }

    /** The strategy-and-underlying part of a position key (a straddle's legs share it). */
    private static String key(String strategyId, String underlying) {
        return strategyId + "|" + underlying;
    }

    /** Every live position of {@code strategyId} in {@code underlying}: one, or a straddle's two legs. */
    private List<ManagedPosition> positionsOf(String strategyId, String underlying) {
        List<ManagedPosition> held = new ArrayList<>();
        for (ManagedPosition position : live.values()) {
            if (position.strategy.equals(strategyId) && position.underlying.equals(underlying)) {
                held.add(position);
            }
        }
        return held;
    }

    /** Capital tied up by every live position (the capital check counts all strategies). */
    private double premiumInUse() {
        return premiumInUse(null);
    }

    /** Capital tied up by {@code strategyId}'s live positions across underlyings (null = every strategy). */
    public synchronized double premiumInUse(String strategyId) {
        double total = 0;
        for (ManagedPosition position : live.values()) {
            if (strategyId != null && !strategyId.equals(position.strategy)) {
                continue;
            }
            // while entries work, what they asked for; afterwards what was actually paid; a short: its margin
            total += position.isShort() || !working(position.entryOrders).isEmpty() ? position.premiumInUse()
                    : position.averageCost * position.quantity;
        }
        return total;
    }

    /** Risk v14: capital tied up by live positions on the underlyings {@code underlying} accepts. */
    public synchronized double premiumInUseOn(java.util.function.Predicate<String> underlying) {
        double total = 0;
        for (ManagedPosition position : live.values()) {
            if (underlying.test(position.underlying)) {
                total += position.isShort() || !working(position.entryOrders).isEmpty() ? position.premiumInUse()
                        : position.averageCost * position.quantity;
            }
        }
        return total;
    }

    /**
     * A live bracket's exit as percentages {target, stop} of the premium paid (a straddle's combined, or a single
     * leg's, A-283); null without one, once it has fired or once its positions are closed.
     */
    public synchronized double[] bracket(String strategyId, String underlying) {
        Bracket bracket = brackets.get(key(strategyId, underlying));
        return bracket == null ? null : new double[] {bracket.target() * 100, bracket.stop() * 100};
    }

    /** The contract's last ask seen (NaN before any quote). */
    public synchronized double ask(Contract contract) {
        return askOf(contract);
    }

    /** The contract's last non-zero feed delta (NaN before any). */
    public synchronized double delta(Contract contract) {
        Double delta = lastDeltas.get(contract.token());
        return delta != null ? delta : Double.NaN;
    }

    private double askOf(Contract contract) {
        double[] quote = lastQuotes.get(contract.token());
        return quote != null ? quote[1] : Double.NaN;
    }

    private double bidOf(Contract contract) {
        double[] quote = lastQuotes.get(contract.token());
        return quote != null ? quote[0] : Double.NaN;
    }

    /** Lots every strategy holds in {@code underlying} (the per-underlying risk limit is shared). */
    private int lotsHeld(String underlying) {
        int lots = 0;
        for (ManagedPosition position : live.values()) {
            if (position.underlying.equals(underlying)) {
                lots += position.lots();
            }
        }
        return lots;
    }

    // ---------------------------------------------------------------- market and time

    /** Latest quotes for held contracts, entry timeouts and exit chasing. */
    public synchronized void onQuote(OptionTick tick) {
        for (ManagedPosition position : List.copyOf(live.values())) {
            if (position.contract.token() == tick.instrumentToken() && position.pendingEntryQuantity > 0
                    && working(position.entryOrders).isEmpty()) {
                sendSlice(position);     // risk v12: the previous slice is done; buy the next on this quote
            } else if ((limits.entrySliceReprice() || repriceEntryStrategies.contains(position.strategy))
                    && position.contract.token() == tick.instrumentToken()
                    && position.leg.isEmpty() && position.sliceStartedAt != null && !position.midEntry) {
                repriceSlice(position, tick);   // A-615: a fast option ran above the working slice
            }
        }
        for (ManagedPosition position : live.values()) {
            if (position.contract.token() == tick.instrumentToken()) {
                if (!tick.bids().isEmpty()) {
                    position.lastBid = tick.bids().price(0);
                }
                if (!tick.asks().isEmpty()) {
                    position.lastAsk = tick.asks().price(0);
                }
                position.lastPrice = tick.lastPrice();
            }
        }
        checkBrackets();
        onTimer(tick.receivedAt());
    }

    /**
     * Closes a straddle once its legs' combined bid reaches the target or the stop against the
     * combined premium paid. Checked only when no entry order is still working and no entry slice is still to be
     * sent (the size is final).
     */
    private void checkBrackets() {
        for (Map.Entry<String, Bracket> entry : List.copyOf(brackets.entrySet())) {
            String[] parts = entry.getKey().split("\\|", 2);
            List<ManagedPosition> legs = positionsOf(parts[0], parts[1]);
            if (legs.isEmpty()) {
                brackets.remove(entry.getKey());
                continue;
            }
            double ratio = valueRatio(legs);
            if (Double.isNaN(ratio)) {
                continue;
            }
            Bracket bracket = entry.getValue();
            String reason;
            if (bracket.shortLegs()) {                       // A-358: the asks rose against the credit (stop) or fell (target)
                reason = ratio >= 1 + bracket.stop() ? "STOP_" + Math.round(bracket.stop() * 100)
                        : Double.isFinite(bracket.target()) && ratio <= 1 - bracket.target()
                        ? "TARGET_" + Math.round(bracket.target() * 100) : null;
            } else {
                reason = ratio >= 1 + bracket.target() ? "TARGET_" + Math.round(bracket.target() * 100)
                        : ratio <= 1 - bracket.stop() ? "STOP_" + Math.round(bracket.stop() * 100) : null;
            }
            if (reason != null) {
                brackets.remove(entry.getKey());
                for (ManagedPosition leg : legs) {
                    exit(leg, reason);
                }
            }
        }
    }

    public synchronized void onTimer(Instant now) {
        for (ManagedPosition position : List.copyOf(live.values())) {
            if (!position.leg.isEmpty()) {
                chaseLegEntry(position, now);
            } else {
                chaseEntry(position, now);
                int timeout = position.midEntry ? limits.entryMidWaitSec() : limits.entryTimeoutSec();   // A-612
                for (String id : working(position.entryOrders)) {
                    Instant sent = position.orderSentAt.get(id);
                    if (sent != null && Duration.between(sent, now).toSeconds() >= timeout) {
                        broker.cancel(id);
                        position.orderSentAt.remove(id);
                    }
                }
            }
            if (position.state == ManagedPosition.State.EXITING && position.exitPricedAt != null
                    && Duration.between(position.exitPricedAt, now).toSeconds() >= limits.exitChaseSec()) {
                chaseExit(position);
            }
        }
    }

    /**
     * risk v11: a single-leg entry still unfilled {@code entry_chase_sec} after it was priced is re-priced once (up to
     * {@code entry_chase_max} times) at the current ask plus the entry buffer, if that is higher than its limit; the
     * entry timeout still counts from the first send. A breakout's option often moves a rupee in the order's latency.
     */
    private void chaseEntry(ManagedPosition position, Instant now) {
        if (position.midEntry || limits.entryChaseMax() <= 0 || position.entryChases >= limits.entryChaseMax() || position.entryPricedAt == null
                || Duration.between(position.entryPricedAt, now).toSeconds() < limits.entryChaseSec()) {
            return;
        }
        List<String> entries = working(position.entryOrders);
        if (entries.isEmpty()) {
            return;
        }
        double ask = askOf(position.contract);
        if (!(ask > 0)) {
            return;
        }
        double limit = position.contract.roundUp(ask + limits.entryBuffer(ask, position.contract.tickSize()));
        if (limit <= position.entryLimit) {
            return;
        }
        position.entryChases++;
        position.entryLimit = limit;
        position.entryPricedAt = now;
        for (String id : entries) {
            broker.modify(id, position.orderQuantity.getOrDefault(id, 0L), limit, 0);
        }
    }

    /**
     * A straddle leg must fill or the pair is not a straddle: its unfilled entries are re-priced at
     * the current ask (the last attempt 2 % through it) every exit-chase interval, and cancelled after
     * the exit-chase limit; a leg left with nothing bought then closes its partner (see close()).
     */
    private void chaseLegEntry(ManagedPosition position, Instant now) {
        if (position.state != ManagedPosition.State.OPENING && position.state != ManagedPosition.State.OPEN) {
            return;
        }
        List<String> entries = working(position.entryOrders);
        if (entries.isEmpty()) {
            return;
        }
        Instant sent = null;
        for (String id : entries) {
            Instant at = position.orderSentAt.get(id);
            sent = sent == null || (at != null && at.isAfter(sent)) ? at : sent;
        }
        if (sent == null || Duration.between(sent, now).toSeconds() < limits.exitChaseSec()) {
            return;
        }
        if (position.entryChases >= limits.exitChaseMax()) {
            for (String id : entries) {
                broker.cancel(id);
                position.orderSentAt.remove(id);
            }
            return;
        }
        double limit;
        if (position.isShort()) {                            // A-358: a sold leg chases the bid downwards
            double bid = bidOf(position.contract);
            if (!(bid > 0)) {
                return;
            }
            position.entryChases++;
            limit = position.contract.roundDown(position.entryChases == limits.exitChaseMax() ? bid * 0.98
                    : bid - limits.entryBufferTicks() * position.contract.tickSize());
        } else {
            double ask = askOf(position.contract);
            if (!(ask > 0)) {
                return;
            }
            position.entryChases++;
            limit = position.contract.roundUp(position.entryChases == limits.exitChaseMax() ? ask * 1.02
                    : ask + limits.entryBufferTicks() * position.contract.tickSize());
        }
        for (String id : entries) {
            broker.modify(id, position.orderQuantity.getOrDefault(id, 0L), limit, 0);
            position.orderSentAt.put(id, now);
        }
    }

    // ---------------------------------------------------------------- broker updates

    @Override
    public synchronized void accept(OrderUpdate update) {
        Role role = roles.get(update.clientOrderId());
        if (role == null) {
            return;
        }
        ManagedPosition position = role.position();
        if (update.status().isTerminal()) {
            terminal.add(update.clientOrderId());
        }
        listener.orderUpdated(position, role.role(), update);
        long previous = position.orderFilled.getOrDefault(update.clientOrderId(), 0L);
        long delta = update.filledQuantity() - previous;
        if (delta > 0) {
            position.orderFilled.put(update.clientOrderId(), update.filledQuantity());
            double price = update.lastFillPrice();
            boolean shortLeg = position.isShort();           // A-358: an entry sells and an exit buys back
            if (role.role().equals("ENTRY")) {
                position.averageCost = (position.averageCost * position.quantity + price * delta)
                        / (position.quantity + delta);
                position.quantity += delta;
                position.boughtQuantity += delta;
                position.costs += costs.costs(session, position.contract.exchange(), shortLeg ? Side.SELL : Side.BUY,
                        price, delta).total();
                if (position.state == ManagedPosition.State.OPENING) {
                    position.state = ManagedPosition.State.OPEN;
                }
                if (position.state == ManagedPosition.State.OPEN) {
                    protect(position);
                }
            } else {
                position.realised += shortLeg ? (position.averageCost - price) * delta : (price - position.averageCost) * delta;
                position.quantity -= delta;
                position.costs += costs.costs(session, position.contract.exchange(), shortLeg ? Side.BUY : Side.SELL,
                        price, delta).total();
                if (role.role().equals("STOP")) {
                    if (position.exitReason == null) {
                        position.exitReason = "PREMIUM_STOP";
                    }
                    if (position.quantity == 0) {
                        for (String id : working(position.entryOrders)) {
                            broker.cancel(id); // stopped out: do not let a late entry reopen it
                        }
                    }
                }
            }
        }
        if (role.role().equals("ENTRY")) {
            maybeEntryComplete(position);
        }
        if (position.quantity == 0 && position.boughtQuantity > 0 && !anyWorking(position)
                && position.state != ManagedPosition.State.OPENING) {
            close(position);
            return;
        }
        if (position.state == ManagedPosition.State.CANCELLING_FOR_EXIT) {
            maybeSellAfterCancels(position);
        }
        if (position.boughtQuantity == 0 && !anyWorking(position) && position.pendingEntryQuantity <= 0) {
            position.exitReason = position.exitReason == null ? "ENTRY_NOT_FILLED" : position.exitReason;
            close(position);
        }
    }

    // ---------------------------------------------------------------- reconciliation and P&L

    /** Compares held quantities with the broker's positions; engages the global kill switch on a mismatch. */
    public synchronized boolean reconcile() {
        Map<Long, Long> expected = new HashMap<>();
        for (ManagedPosition position : live.values()) {
            expected.merge(position.contract.token(), position.isShort() ? -position.quantity : position.quantity, Long::sum);
        }
        Map<Long, Long> actual = new HashMap<>();
        for (BrokerPosition position : broker.positions()) {
            if (position.netQuantity() != 0) {
                actual.put(position.instrumentToken(), position.netQuantity());
            }
        }
        expected.values().removeIf(quantity -> quantity == 0);
        if (!expected.equals(actual)) {
            String message = "reconciliation mismatch: OMS " + expected + " broker " + actual;
            listener.alert(message);
            risk.killSwitch().engage("GLOBAL", message, clock.get(), "oms");
            return false;
        }
        return true;
    }

    /** Realised + marked-to-bid − costs, over every position today. */
    public synchronized double dayPnl() {
        double total = 0;
        for (ManagedPosition position : live.values()) {
            total += position.net();
        }
        for (ManagedPosition position : closed) {
            total += position.net();
        }
        return total;
    }

    public synchronized List<ManagedPosition> livePositions() {
        return List.copyOf(live.values());
    }

    public synchronized List<ManagedPosition> closedPositions() {
        return List.copyOf(closed);
    }

    // ---------------------------------------------------------------- internals

    private RiskDecision riskCheck(String strategyId, String underlying, boolean add, int lots, int held,
                                   Contract contract, MarketContext market, ManagedPosition existing, double premium,
                                   int openPositions) {
        Instant now = clock.get();
        while (!recentOrders.isEmpty() && Duration.between(recentOrders.peekFirst(), now).toSeconds() >= 60) {
            recentOrders.removeFirst();
        }
        double spreadPct = Double.NaN;
        double bid = existing == null ? Double.NaN : existing.lastBid;
        double ask = existing == null ? Double.NaN : existing.lastAsk;
        if (existing == null || !(bid > 0 && ask > 0)) {
            double[] quote = lastQuotes.get(contract.token());
            if (quote != null) {
                bid = quote[0];
                ask = quote[1];
            }
        }
        if (bid > 0 && ask > 0) {
            spreadPct = (ask - bid) / ((ask + bid) / 2) * 100;
        }
        RiskLimits.StrategyGroupLoss group = limits.strategyGroupLoss();
        if (group != null && group.strategies().contains(strategyId)) {   // A-638: the group's own daily loss limit
            double groupPnl = 0;
            for (ManagedPosition position : live.values()) {
                groupPnl += group.strategies().contains(position.strategy) ? position.net() : 0;
            }
            for (ManagedPosition position : closed) {
                groupPnl += group.strategies().contains(position.strategy) ? position.net() : 0;
            }
            double cap = limits.capital() * group.pct() / 100.0;
            if (groupPnl <= -cap) {
                return RiskDecision.rejected(String.format("strategy group daily loss %.0f reached (limit %.0f)", groupPnl, cap));
            }
        }
        return risk.checkEntry(new RiskCheck(account, strategyId, underlying, add, lots, held, openPositions, dayPnl(),
                market.secondsSinceSpot(), market.secondsSinceOption(), spreadPct, market.time(), recentOrders.size(),
                Double.isNaN(premium) ? 0 : premium, premiumInUse()), now);
    }


    /** Remembers the touch of every option seen, so entries can be priced before a position exists. */
    public synchronized void observe(OptionTick tick) {
        if (!tick.bids().isEmpty() && !tick.asks().isEmpty()) {
            lastQuotes.put(tick.instrumentToken(), new double[] {tick.bids().price(0), tick.asks().price(0)});
        }
        if (!tick.asks().isEmpty()) {
            lastBooks.put(tick.instrumentToken(), tick);
        }
        if (tick.cumulativeVolume() != null && tick.lastPrice() > 0) {
            java.util.ArrayDeque<double[]> samples = volumeSamples.computeIfAbsent(tick.instrumentToken(), k -> new java.util.ArrayDeque<>());
            double now = tick.receivedAt().toEpochMilli();
            samples.addLast(new double[] {now, tick.cumulativeVolume(), tick.lastPrice()});
            while (samples.size() > 2 && samples.peekFirst()[0] < now - 75_000) {
                samples.removeFirst();
            }
        }
        if (tick.delta() != null && tick.delta() != 0 && Double.isFinite(tick.delta())) {
            lastDeltas.put(tick.instrumentToken(), tick.delta());
        }
        onQuote(tick);
    }

    /**
     * Strategies whose working entry is re-priced as the option runs (A-615's rule: to the current ask's slice ceiling,
     * while the ask is within entry_slice_max_drift_pct of the first ask and the entry timeout has not passed), whatever
     * the risk file's entry_slice_reprice says (user, 29 Nov 2026: chart-line's hand-drawn breakouts did not fill when the
     * option ran ₹2 above the first slice in a second; the automatic strategies keep the risk file's rule, A-615 FAIL).
     */
    private final java.util.Set<String> repriceEntryStrategies = new java.util.HashSet<>();

    /** {@code strategyId}'s entries are re-priced as the option runs (see {@link #repriceEntryStrategies}). */
    public synchronized void repriceEntriesOf(String strategyId) {
        repriceEntryStrategies.add(strategyId);
    }

    private void buy(ManagedPosition position, int lots, String stage) {
        position.stages.add(stage);
        double[] quote = lastQuotes.get(position.contract.token());
        double ask = quote != null ? quote[1] : position.lastAsk;
        if (!(ask > 0)) {
            listener.rejected(position.strategy, position.underlying, "BUY", "no ask for " + position.contract.symbol());
            return;
        }
        double limit = position.contract.roundUp(ask + limits.entryBuffer(ask, position.contract.tickSize()));
        position.entryLimit = limit;
        position.entryPricedAt = clock.get();
        if (position.leg.isEmpty()) {
            position.entryChases = 0;        // risk v11: every entry or add gets its own re-price
        }
        long remaining = (long) lots * position.contract.lotSize();
        if (position.leg.isEmpty() && limits.maxParticipationPct() > 0) {
            // risk v12: at most max_participation_pct of the premium traded in this option over the last minute
            double traded = tradedPremiumLastMinute(position.contract.token());
            if (traded > 0) {
                long lot = position.contract.lotSize();
                long cap = Math.max(lot, (long) (traded * limits.maxParticipationPct() / 100.0 / ask) / lot * lot);
                if (cap < remaining) {
                    log.log(System.Logger.Level.INFO, "{0} {1} entry capped by participation: {2} of {3} (last minute traded Rs {4})",
                            position.strategy, position.contract.symbol(), cap, remaining, Math.round(traded));
                    remaining = cap;
                }
            }
        }
        position.committedPremium += remaining * ask;
        double bid = quote != null ? quote[0] : Double.NaN;
        position.midEntry = position.leg.isEmpty() && limits.entryAtMid() && bid > 0 && bid < ask;
        if (position.midEntry) {
            // A-612: one limit at the mid for the whole quantity, never above the ask; what is unfilled after
            // entry_mid_wait_sec is cancelled (onTimer). No slicing, no re-price.
            double mid = Math.min(ask, position.contract.roundUp((bid + ask) / 2.0));
            position.entryLimit = mid;
            long piece = (long) position.contract.maxLotsPerOrder() * position.contract.lotSize();
            while (remaining > 0) {
                long quantity = Math.min(remaining, piece);
                send(position, "ENTRY", OrderSide.BUY, OrderType.LIMIT, quantity, mid, 0, position.entryOrders);
                remaining -= quantity;
            }
            return;
        }
        if (position.leg.isEmpty() && limits.entrySliceDepthPct() > 0) {
            // risk v12: buy in slices no larger than the ask within entry_slice_depth_pct; the rest on the next quotes
            position.pendingEntryQuantity = remaining;
            position.sliceStartAsk = ask;
            position.sliceStartedAt = clock.get();
            sendSlice(position);
            return;
        }
        if (position.leg.isEmpty() && repriceEntryStrategies.contains(position.strategy)) {
            position.sliceStartAsk = ask;             // the re-price's drift and timeout count from here (no slicing)
            position.sliceStartedAt = clock.get();
        }
        long slice = (long) position.contract.maxLotsPerOrder() * position.contract.lotSize();
        while (remaining > 0) {
            long quantity = Math.min(remaining, slice);
            send(position, "ENTRY", OrderSide.BUY, OrderType.LIMIT, quantity, limit, 0, position.entryOrders);
            remaining -= quantity;
        }
    }

    /**
     * A-615 (risk v52, orders.entry_slice_reprice): a working entry slice whose limit is below the current best ask is
     * re-priced to that ask's slice ceiling (ask + entry_slice_depth_pct), as long as the ask is within
     * entry_slice_max_drift_pct of the first slice's ask and the entry timeout has not passed. Without it a slice priced
     * just before the option jumps never fills (19 Nov 2026 SENSEX 82200 CE: 221 -> 232 in 10 s, nothing bought).
     */
    private void repriceSlice(ManagedPosition position, OptionTick tick) {
        if (tick.asks().isEmpty() || !(tick.asks().price(0) > 0) || position.state == ManagedPosition.State.EXITING
                || position.state == ManagedPosition.State.CLOSED || position.state == ManagedPosition.State.CANCELLING_FOR_EXIT) {
            return;
        }
        double ask = tick.asks().price(0);
        if (ask > position.sliceStartAsk * (1 + limits.entrySliceMaxDriftPct() / 100.0)
                || Duration.between(position.sliceStartedAt, clock.get()).toSeconds() >= limits.entryTimeoutSec()) {
            return;
        }
        double limit = position.contract.roundUp(ask * (1 + limits.entrySliceDepthPct() / 100.0));
        if (!(position.entryLimit < ask)) {
            return;
        }
        for (String id : working(position.entryOrders)) {
            broker.modify(id, position.orderQuantity.getOrDefault(id, 0L), limit, 0);
        }
        position.entryLimit = limit;
        position.entryPricedAt = clock.get();
    }

    /**
     * risk v12: sends the next entry slice: the ask quantity within entry_slice_depth_pct of the best ask (whole lots, at
     * least one lot, at most the freeze quantity), priced at that depth. Stops when the entry timeout has passed since the
     * first slice or the ask has run entry_slice_max_drift_pct above the first slice's ask; the position keeps what it has.
     */
    private void sendSlice(ManagedPosition position) {
        if (position.pendingEntryQuantity <= 0 || position.state == ManagedPosition.State.EXITING
                || position.state == ManagedPosition.State.CLOSED || position.state == ManagedPosition.State.CANCELLING_FOR_EXIT) {
            position.pendingEntryQuantity = 0;
            return;
        }
        OptionTick book = lastBooks.get(position.contract.token());
        double ask = book == null || book.asks().isEmpty() ? Double.NaN : book.asks().price(0);
        boolean late = position.sliceStartedAt != null
                && Duration.between(position.sliceStartedAt, clock.get()).toSeconds() >= limits.entryTimeoutSec();
        if (!(ask > 0) || late || ask > position.sliceStartAsk * (1 + limits.entrySliceMaxDriftPct() / 100.0)) {
            if (position.pendingEntryQuantity > 0) {
                log.log(System.Logger.Level.INFO, "{0} {1} slicing stopped ({2}): {3} not bought", position.strategy,
                        position.contract.symbol(), !(ask > 0) ? "no ask" : late ? "timeout" : "price ran", position.pendingEntryQuantity);
            }
            position.committedPremium -= position.pendingEntryQuantity * position.sliceStartAsk;
            position.pendingEntryQuantity = 0;
            maybeEntryComplete(position);
            if (position.boughtQuantity == 0 && !anyWorking(position)) {
                position.exitReason = position.exitReason == null ? "ENTRY_NOT_FILLED" : position.exitReason;
                close(position);
            }
            return;
        }
        double ceiling = ask * (1 + limits.entrySliceDepthPct() / 100.0);
        long available = 0;
        for (int i = 0; i < book.asks().size(); i++) {
            if (book.asks().price(i) > 0 && book.asks().price(i) <= ceiling) {
                available += book.asks().quantity(i);
            }
        }
        long lot = position.contract.lotSize();
        long quantity = Math.min(position.pendingEntryQuantity, Math.max(lot, available / lot * lot));
        quantity = Math.min(quantity, (long) position.contract.maxLotsPerOrder() * lot);
        double limit = position.contract.roundUp(ceiling);
        position.entryLimit = limit;
        position.entryPricedAt = clock.get();
        position.pendingEntryQuantity -= quantity;
        send(position, "ENTRY", OrderSide.BUY, OrderType.LIMIT, quantity, limit, 0, position.entryOrders);
    }

    /** risk v12: the premium traded in this option over the last minute (0 without a minute of samples). */
    /**
     * Read only (live execution L1): the largest entry quantity risk v12's participation cap allows in {@code contract}
     * now, in units (whole lots, at least one); {@code Long.MAX_VALUE} when no cap applies. Changes nothing.
     */
    public synchronized long participationCapQuantity(Contract contract) {
        if (!(limits.maxParticipationPct() > 0)) {
            return Long.MAX_VALUE;
        }
        double[] quote = lastQuotes.get(contract.token());
        double ask = quote != null ? quote[1] : Double.NaN;
        double traded = tradedPremiumLastMinute(contract.token());
        if (!(ask > 0) || !(traded > 0)) {
            return Long.MAX_VALUE;
        }
        long lot = contract.lotSize();
        return Math.max(lot, (long) (traded * limits.maxParticipationPct() / 100.0 / ask) / lot * lot);
    }

    private double tradedPremiumLastMinute(long token) {
        java.util.ArrayDeque<double[]> samples = volumeSamples.get(token);
        if (samples == null || samples.size() < 2) {
            return 0;
        }
        double[] last = samples.peekLast();
        double[] first = null;
        for (double[] sample : samples) {
            if (sample[0] <= last[0] - 60_000) {
                first = sample;
            }
        }
        if (first == null) {
            return 0;
        }
        return Math.max(0, last[1] - first[1]) * last[2];
    }

    /**
     * Places or resizes the resting stop so it covers exactly the held quantity. A single stop is
     * modified in place (never two live stops); only above the freeze quantity is it replaced.
     */
    private void protect(ManagedPosition position) {
        if (position.stopFraction <= 0 || position.isShort()) {
            return; // a straddle leg: the pair's combined bracket protects it (a short leg never has a resting stop)
        }
        double plain = position.averageCost * (1 - position.stopFraction);
        // pyramid protection: after adds, the whole position loses at most what it risked before the first add
        double capped = position.riskCap > 0 && position.quantity > 0
                ? position.averageCost - position.riskCap / position.quantity : plain;
        double trigger = position.contract.roundDown(Math.max(plain, capped));
        double limit = position.contract.roundDown(trigger * (1 - limits.stopLimitOffsetPct() / 100));
        long slice = (long) position.contract.maxLotsPerOrder() * position.contract.lotSize();
        List<String> stops = working(position.stopOrders);
        if (stops.size() == 1 && position.quantity <= slice) {
            broker.modify(stops.getFirst(), position.quantity, limit, trigger);
            return;
        }
        for (String id : stops) {
            broker.cancel(id);
        }
        long remaining = position.quantity;
        while (remaining > 0) {
            long quantity = Math.min(remaining, slice);
            send(position, "STOP", OrderSide.SELL, OrderType.STOP_LIMIT, quantity, limit, trigger, position.stopOrders);
            remaining -= quantity;
        }
    }

    private void maybeSellAfterCancels(ManagedPosition position) {
        if (position.state != ManagedPosition.State.CANCELLING_FOR_EXIT || !working(position.stopOrders).isEmpty()
                || !working(position.entryOrders).isEmpty() || !working(position.exitOrders).isEmpty()) {
            return;
        }
        if (position.quantity == 0) {
            close(position);
            return;
        }
        position.state = ManagedPosition.State.EXITING;
        if (position.isShort()) {
            buyAll(position, buyPrice(position));             // A-358: a short closes by buying back
        } else {
            sellAll(position, sellPrice(position));
        }
    }

    private void chaseExit(ManagedPosition position) {
        for (String id : working(position.exitOrders)) {
            broker.cancel(id);
        }
        position.exitChases++;
        position.state = ManagedPosition.State.CANCELLING_FOR_EXIT;
        position.exitPricedAt = null;
    }

    private double sellPrice(ManagedPosition position) {
        double bid = position.lastBid;
        double[] quote = lastQuotes.get(position.contract.token());
        if (quote != null) {
            bid = quote[0];
        }
        if (!(bid > 0)) {
            bid = position.lastPrice > 0 ? position.lastPrice : position.averageCost;
        }
        double buffer = Math.max(limits.exitBufferTicks() * position.contract.tickSize(),
                bid * limits.exitBufferPct() / 100);
        double price = position.exitChases >= limits.exitChaseMax() ? bid * FINAL_EXIT_DISCOUNT : bid - buffer;
        return position.contract.roundDown(price);
    }

    private void sellAll(ManagedPosition position, double limit) {
        long remaining = position.quantity;
        long slice = (long) position.contract.maxLotsPerOrder() * position.contract.lotSize();
        while (remaining > 0) {
            long quantity = Math.min(remaining, slice);
            send(position, "EXIT", OrderSide.SELL, OrderType.LIMIT, quantity, limit, 0, position.exitOrders);
            remaining -= quantity;
        }
        position.exitPricedAt = clock.get();
    }

    /**
     * A-358: sells {@code lots} to open a short leg: a SELL limit at the bid minus the entry buffer, whole lots, split
     * at the freeze quantity. No participation cap or depth slicing (a short straddle is one lot).
     */
    private void sell(ManagedPosition position, int lots, String stage) {
        position.stages.add(stage);
        double bid = bidOf(position.contract);
        if (!(bid > 0)) {
            bid = position.lastBid;
        }
        if (!(bid > 0)) {
            listener.rejected(position.strategy, position.underlying, "SELL", "no bid for " + position.contract.symbol());
            return;
        }
        double limit = position.contract.roundDown(bid - limits.entryBuffer(bid, position.contract.tickSize()));
        position.entryLimit = limit;
        position.entryPricedAt = clock.get();
        long remaining = (long) lots * position.contract.lotSize();
        long slice = (long) position.contract.maxLotsPerOrder() * position.contract.lotSize();
        while (remaining > 0) {
            long quantity = Math.min(remaining, slice);
            send(position, "ENTRY", OrderSide.SELL, OrderType.LIMIT, quantity, limit, 0, position.entryOrders);
            remaining -= quantity;
        }
    }

    /** A-358: the mirror of {@link #sellPrice}: the ask plus the exit buffer, finally well through the ask. */
    private double buyPrice(ManagedPosition position) {
        double ask = position.lastAsk;
        double[] quote = lastQuotes.get(position.contract.token());
        if (quote != null && quote[1] > 0) {
            ask = quote[1];
        }
        if (!(ask > 0)) {
            ask = position.lastPrice > 0 ? position.lastPrice : position.averageCost;
        }
        double buffer = Math.max(limits.exitBufferTicks() * position.contract.tickSize(),
                ask * limits.exitBufferPct() / 100);
        double price = position.exitChases >= limits.exitChaseMax() ? ask / FINAL_EXIT_DISCOUNT : ask + buffer;
        return position.contract.roundUp(price);
    }

    /** A-358: buys back a short leg's whole quantity at {@code limit}, split at the freeze quantity. */
    private void buyAll(ManagedPosition position, double limit) {
        long remaining = position.quantity;
        long slice = (long) position.contract.maxLotsPerOrder() * position.contract.lotSize();
        while (remaining > 0) {
            long quantity = Math.min(remaining, slice);
            send(position, "EXIT", OrderSide.BUY, OrderType.LIMIT, quantity, limit, 0, position.exitOrders);
            remaining -= quantity;
        }
        position.exitPricedAt = clock.get();
    }

    private void send(ManagedPosition position, String role, OrderSide side, OrderType type, long quantity,
                      double limit, double trigger, Set<String> bucket) {
        String id = orderPrefix + "-" + dayCode + "-" + position.underlying + "-" + position.side + "-" + (++sequence)
                + ROLE_CODES.get(role);
        OrderRequest request = new OrderRequest(id, position.contract.token(), position.contract.instrumentKey(),
                position.contract.symbol(), position.contract.exchange(), side, type, quantity, limit, trigger,
                position.strategy);
        roles.put(id, new Role(position, role));
        bucket.add(id);
        position.orderQuantity.put(id, quantity);
        position.orderSentAt.put(id, clock.get());
        recentOrders.addLast(clock.get());
        listener.orderSent(position, role, request);
        broker.place(request);
    }

    /** Orders in {@code ids} that are not yet terminal (per the last update seen). */
    private List<String> working(Set<String> ids) {
        List<String> working = new ArrayList<>();
        for (String id : ids) {
            if (!terminal.contains(id)) {
                working.add(id);
            }
        }
        return working;
    }

    /**
     * Tells the listener once that an entry is complete: the position is open and holds what it bought, with no entry
     * order working and no slice pending. Not for a position already exiting (a stop that filled mid-entry cancels the
     * rest, which arrives as an entry update). A straddle tells once, when every leg is in. A listener cannot disturb
     * the OMS: what it throws is logged.
     */
    private void maybeEntryComplete(ManagedPosition position) {
        if (position.entryCompleteSignalled || !entryDone(position)) {
            return;
        }
        List<ManagedPosition> group = position.leg.isEmpty() ? List.of(position) : live.values().stream()
                .filter(p -> !p.leg.isEmpty() && p.strategy.equals(position.strategy) && p.underlying.equals(position.underlying))
                .toList();
        if (!group.stream().allMatch(this::entryDone)) {
            return;
        }
        group.forEach(p -> p.entryCompleteSignalled = true);
        try {
            listener.entryComplete(position);
        } catch (RuntimeException e) {
            log.log(System.Logger.Level.WARNING, "entry-complete listener failed: {0}", e.toString());
        }
    }

    private boolean entryDone(ManagedPosition p) {
        return p.state == ManagedPosition.State.OPEN && p.quantity > 0 && p.pendingEntryQuantity <= 0
                && working(p.entryOrders).isEmpty();
    }

    private boolean anyWorking(ManagedPosition position) {
        return !working(position.entryOrders).isEmpty() || !working(position.stopOrders).isEmpty()
                || !working(position.exitOrders).isEmpty();
    }

    private void close(ManagedPosition position) {
        if (position.state == ManagedPosition.State.CLOSED) {
            return;
        }
        for (String id : working(position.stopOrders)) {
            broker.cancel(id);
        }
        position.state = ManagedPosition.State.CLOSED;
        position.closedAt = clock.get();
        live.remove(position.key());
        closed.add(position);
        listener.closed(position);
        if (positionsOf(position.strategy, position.underlying).isEmpty()) {
            brackets.remove(key(position.strategy, position.underlying));   // never carried to a later position
        }
        if (!position.leg.isEmpty() && "ENTRY_NOT_FILLED".equals(position.exitReason)) {
            // one leg of a straddle never filled: never keep the other as a naked position
            brackets.remove(key(position.strategy, position.underlying));
            for (ManagedPosition partner : positionsOf(position.strategy, position.underlying)) {
                exit(partner, "LEG_NOT_FILLED");
            }
        }
    }

    private RiskDecision reject(String strategyId, String underlying, String intent, String reason) {
        listener.rejected(strategyId, underlying, intent, reason);
        return RiskDecision.rejected(reason);
    }

    /** Session date and time helpers for callers. */
    public LocalDate session() {
        return session;
    }

    public LocalTime marketTime() {
        return clock.get().atZone(MarketTime.IST).toLocalTime();
    }
}
